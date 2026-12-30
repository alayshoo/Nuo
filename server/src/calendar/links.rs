//! Calendars from elsewhere: an .ics file copied into one of Nuo's own
//! calendars once, and calendar links (an .ics address from Google, Apple,
//! Outlook or Proton) fetched now and every hour while the vault is open.
//!
//! A link's events are matched to those already stored by their UID (and,
//! for a moved occurrence, the start it replaces), so they keep their ids
//! across refreshes.

use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use rusqlite::{Connection, params};
use serde::Serialize;

use super::ics::{self, Item};
use super::{Calendar, CalendarError, Event, holidays};
use crate::vault::{Domain, VaultError, Vaults};
use crate::web_fetch::public;

/// How often a link is fetched.
pub const REFRESH_EVERY: Duration = Duration::from_secs(3600);
/// After a failed fetch, the wait before the next try.
const RETRY_AFTER: Duration = Duration::from_secs(15 * 60);
/// How often the loop looks for links that are due.
const TICK: Duration = Duration::from_secs(5 * 60);

/// What an import or refresh did.
#[derive(Debug, Default, Clone, Serialize, PartialEq)]
pub struct Stored {
    pub added: usize,
    pub changed: usize,
    pub removed: usize,
    /// Events in the file that couldn't be read (no start, say).
    pub skipped: usize,
}

/// The event an item becomes, with `id` 0 until it's given one.
fn to_event(item: &Item, calendar: i64, now: i64) -> Event {
    Event {
        id: 0,
        calendar,
        uid: item.uid.clone(),
        title: item.title.clone(),
        all_day: item.all_day,
        start: item.start.clone(),
        end: item.end.clone(),
        zone: item.zone.clone(),
        task: item.task,
        done: item.done,
        tint: None,
        place: item.place.clone(),
        notes: item.notes.clone(),
        reminders: item.reminders.clone(),
        rule: item.rule.clone(),
        done_on: Vec::new(),
        exdates: item.exdates.clone(),
        recurrence_of: None,
        recurrence_id: item.recurrence_id.clone(),
        updated_at: now,
    }
    .settled()
}

/// Writes `items` into `calendar`. `replace`: the calendar is the link they
/// come from, so events no longer in it go, and those still there keep
/// their ids; otherwise they're added as new events.
pub fn store(
    c: &Connection,
    calendar: i64,
    parsed: &ics::Parsed,
    replace: bool,
    now: i64,
) -> Result<Stored, CalendarError> {
    let tx = c.unchecked_transaction()?;
    let mut done = Stored {
        skipped: parsed.skipped,
        ..Default::default()
    };
    let existing: HashMap<(String, String), Event> = if replace {
        super::events_of(&tx, calendar)?
            .into_iter()
            .map(|e| {
                (
                    (e.uid.clone(), e.recurrence_id.clone().unwrap_or_default()),
                    e,
                )
            })
            .collect()
    } else {
        HashMap::new()
    };
    let mut kept = HashSet::new();
    // The first of a repeating event, by UID, for its moved and cancelled occurrences.
    let mut masters: HashMap<String, Event> = HashMap::new();
    let mut put = |tx: &Connection, mut e: Event, done: &mut Stored| -> rusqlite::Result<Event> {
        let key = (e.uid.clone(), e.recurrence_id.clone().unwrap_or_default());
        match existing.get(&key) {
            Some(old) => {
                e.id = old.id;
                // Nuo's own colour for it, if the user gave one, stays.
                e.tint = old.tint.clone();
                // The same but for when it last changed: nothing to write.
                let now = std::mem::replace(&mut e.updated_at, old.updated_at);
                if e != *old {
                    e.updated_at = now;
                    super::restore(tx, &e)?;
                    done.changed += 1;
                }
            }
            None => {
                super::restore(tx, &e)?;
                e.id = tx.last_insert_rowid();
                done.added += 1;
            }
        }
        kept.insert(e.id);
        Ok(e)
    };
    // Masters first, then what changes their occurrences.
    let (moves, firsts): (Vec<&Item>, Vec<&Item>) =
        parsed.items.iter().partition(|i| i.recurrence_id.is_some());
    // By UID, not looked for in every one of `moves` for each event: a file can hold thousands of both.
    let mut cancelled: HashMap<&str, Vec<&str>> = HashMap::new();
    let mut slots: HashSet<(&str, &str)> = HashSet::new();
    for m in &moves {
        if let Some(rid) = &m.recurrence_id {
            slots.insert((&m.uid, rid));
        }
    }
    for m in moves.iter().filter(|m| m.cancelled) {
        if let Some(rid) = &m.recurrence_id {
            cancelled.entry(&m.uid).or_default().push(rid);
        }
    }
    for item in firsts {
        if item.cancelled || masters.contains_key(&item.uid) {
            continue;
        }
        // One that shows only its first occurrence (a rule that isn't followed), and that
        // one was moved, cancelled or skipped: nothing of its own is left.
        if item.rule.is_none()
            && (item.exdates.contains(&item.start)
                || slots.contains(&(item.uid.as_str(), item.start.as_str())))
        {
            continue;
        }
        let mut e = to_event(item, calendar, now);
        // Cancelled occurrences are skipped days.
        if let Some(rids) = cancelled.get(item.uid.as_str()) {
            let mut there: HashSet<&str> = item.exdates.iter().map(String::as_str).collect();
            e.exdates.extend(
                rids.iter()
                    .filter(|r| there.insert(r))
                    .map(|r| r.to_string()),
            );
        }
        let e = put(&tx, e, &mut done)?;
        masters.insert(item.uid.clone(), e);
    }
    for item in moves {
        if item.cancelled {
            continue;
        }
        let Some(master) = masters.get(&item.uid) else {
            // A moved occurrence of nothing: an event of its own, still keyed by the
            // occurrence it moved, so two of one UID stay two from one fetch to the next.
            put(&tx, to_event(item, calendar, now), &mut done)?;
            continue;
        };
        let e = Event {
            recurrence_of: Some(master.id),
            ..to_event(item, calendar, now)
        };
        put(&tx, e, &mut done)?;
    }
    if replace {
        // Every row not kept, read afresh: two rows of one key would be one in `existing`.
        // Overrides first: they point at the events they override.
        let mut gone: Vec<(i64, bool)> = tx
            .prepare("SELECT id, recurrence_of IS NULL FROM events WHERE calendar_id = ?1")?
            .query_map([calendar], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<rusqlite::Result<Vec<_>>>()?
            .into_iter()
            .filter(|(id, _)| !kept.contains(id))
            .collect();
        gone.sort_by_key(|(_, master)| *master);
        let mut delete = tx.prepare("DELETE FROM events WHERE id = ?1")?;
        for (id, _) in gone {
            delete.execute([id])?;
            done.removed += 1;
        }
    }
    tx.commit()?;
    Ok(done)
}

/// An .ics file's events, into one of Nuo's own calendars.
pub fn import(
    c: &Connection,
    calendar: i64,
    parsed: ics::Parsed,
    now: i64,
) -> Result<Stored, CalendarError> {
    super::own_calendar(c, calendar)?;
    if parsed.items.is_empty() {
        return Err(CalendarError::Invalid(
            "there are no events in that file".into(),
        ));
    }
    // UIDs made unique here: the same file imported twice is two copies, not one.
    let tag = super::new_uid();
    let parsed = ics::Parsed {
        items: parsed
            .items
            .into_iter()
            .map(|i| Item {
                uid: format!("{}#{tag}", i.uid),
                ..i
            })
            .collect(),
        ..parsed
    };
    store(c, calendar, &parsed, false, now)
}

/// An address as fetched: `webcal://` is https, and `holidays:PT` a country's
/// holidays, read from the server's own table.
pub fn fetchable(url: &str) -> Result<String, CalendarError> {
    let u = url.trim();
    let lower = u.to_ascii_lowercase();
    if lower.starts_with(holidays::SCHEME) {
        return holidays::country(u)
            .map(|c| format!("{}{}", holidays::SCHEME, c.code))
            .ok_or_else(|| {
                CalendarError::Invalid("there are no holidays for that country".into())
            });
    }
    let fixed = if let Some(rest) = lower
        .strip_prefix("webcals://")
        .or_else(|| lower.strip_prefix("webcal://"))
    {
        format!("https://{}", &u[u.len() - rest.len()..])
    } else if lower.starts_with("https://") || lower.starts_with("http://") {
        u.to_string()
    } else {
        return Err(CalendarError::Invalid(
            "the address starts with https://, http:// or webcal://".into(),
        ));
    };
    if fixed.len() > 2_000 || fixed.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err(CalendarError::Invalid(
            "that address can't be fetched".into(),
        ));
    }
    Ok(fixed)
}

/// A link led somewhere only this server can reach.
#[derive(Debug, thiserror::Error)]
#[error(
    "the address leads to a private network or this server: if it's yours, use its IP address \
     instead of its name"
)]
struct Private;

/// Looks names up, refusing those that lead to anything but the public
/// internet: whoever runs a link's host could point its name at this server
/// or its network. The connection goes to the addresses checked here.
struct PublicOnly;

impl reqwest::dns::Resolve for PublicOnly {
    fn resolve(&self, name: reqwest::dns::Name) -> reqwest::dns::Resolving {
        Box::pin(async move {
            let found: Vec<_> = tokio::net::lookup_host((name.as_str(), 0)).await?.collect();
            if found.iter().any(|a| !public(a.ip())) {
                return Err(Private.into());
            }
            Ok(Box::new(found.into_iter()) as reqwest::dns::Addrs)
        })
    }
}

/// Up to five redirects, never to a private IP address other than the
/// link's own, which may move to https (names are checked by [`PublicOnly`], but IP addresses aren't looked up).
fn redirects() -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(|to| {
        let private = match to.url().host() {
            Some(url::Host::Ipv4(ip)) => !public(ip.into()),
            Some(url::Host::Ipv6(ip)) => !public(ip.into()),
            _ => false,
        };
        let own = to.previous().first().is_some_and(|f| {
            f.origin() == to.url().origin()
                || (f.host() == to.url().host() && to.url().scheme() == "https")
        });
        if private && !own {
            to.error(Private)
        } else if to.previous().len() > 5 {
            to.error("too many redirects")
        } else {
            to.follow()
        }
    })
}

/// Fetches calendar links and keeps them current while the vault is open.
pub struct Links {
    http: reqwest::Client,
    /// Failed fetches, by calendar: when, so they're tried again later rather than every tick.
    failed: Mutex<HashMap<i64, tokio::time::Instant>>,
    wake: tokio::sync::Notify,
    /// One refresh of a calendar at a time.
    running: tokio::sync::Mutex<()>,
}

#[derive(Debug, thiserror::Error)]
pub enum RefreshError {
    #[error("the calendar vault is locked")]
    Locked,
    #[error(transparent)]
    Calendar(#[from] CalendarError),
    #[error("{0}")]
    Vault(VaultError),
}

impl From<rusqlite::Error> for RefreshError {
    fn from(e: rusqlite::Error) -> Self {
        RefreshError::Calendar(CalendarError::Db(e))
    }
}

impl From<VaultError> for RefreshError {
    fn from(e: VaultError) -> Self {
        match e {
            VaultError::Locked | VaultError::NotFound | VaultError::NotInitialized => {
                RefreshError::Locked
            }
            e => RefreshError::Vault(e),
        }
    }
}

impl Links {
    pub fn new() -> Result<Arc<Links>, reqwest::Error> {
        Ok(Arc::new(Links {
            http: reqwest::Client::builder()
                .timeout(Duration::from_secs(60))
                .connect_timeout(Duration::from_secs(15))
                .redirect(redirects())
                .dns_resolver(PublicOnly)
                // A proxy would look names up itself, unchecked.
                .no_proxy()
                // A link's address can work like a password: not for the host it redirects to.
                .referer(false)
                .user_agent("Nuo calendar")
                .build()?,
            failed: Mutex::default(),
            wake: tokio::sync::Notify::new(),
            running: tokio::sync::Mutex::new(()),
        }))
    }

    /// Ask the loop to look now (after an unlock).
    pub fn wake(&self) {
        self.wake.notify_one();
    }

    /// Every few minutes, refresh the links that are due.
    pub async fn run(self: Arc<Self>, vaults: Arc<Vaults>) {
        loop {
            tokio::select! {
                _ = tokio::time::sleep(TICK) => {}
                _ = self.wake.notified() => tokio::time::sleep(Duration::from_secs(20)).await,
            }
            let v = vaults.clone();
            let due = tokio::task::spawn_blocking(move || {
                v.with_conn_try(Domain::Calendar, |c| {
                    Ok::<_, VaultError>(super::calendars(c)?)
                })
            })
            .await;
            let Ok(Ok(cals)) = due else { continue };
            let now = chrono::Utc::now().timestamp_millis();
            for cal in cals.into_iter().filter(|c| c.read_only) {
                let fresh = cal
                    .refreshed_at
                    .is_some_and(|t| now - t < REFRESH_EVERY.as_millis() as i64);
                let resting = self
                    .failed
                    .lock()
                    .unwrap()
                    .get(&cal.id)
                    .is_some_and(|t| t.elapsed() < RETRY_AFTER);
                if fresh || resting {
                    continue;
                }
                match self.refresh(&vaults, cal.id).await {
                    Ok(_) | Err(RefreshError::Calendar(_)) => {}
                    Err(RefreshError::Locked) => break,
                    Err(e) => tracing::warn!(error = %e, "calendar link not refreshed"),
                }
            }
        }
    }

    /// Fetch one link and store what it holds. The link's own trouble (it
    /// can't be reached, it isn't a calendar) is kept on the calendar, and
    /// returned as `Calendar(Invalid)`. `rename`: take the calendar's own
    /// name, for a link added without one.
    pub async fn refresh(
        &self,
        vaults: &Arc<Vaults>,
        id: i64,
    ) -> Result<(Calendar, Stored), RefreshError> {
        let _one = self.running.lock().await;
        let v = vaults.clone();
        let (cal, etag, home) = tokio::task::spawn_blocking(move || -> Result<_, RefreshError> {
            let cal = v.with_conn_try(Domain::Calendar, |c| {
                Ok::<_, RefreshError>(super::calendar(c, id)?)
            })?;
            let etag: Option<String> = v.with_conn_try(Domain::Calendar, |c| {
                Ok::<_, RefreshError>(c.query_row(
                    "SELECT etag FROM calendars WHERE id = ?1",
                    [id],
                    |r| r.get(0),
                )?)
            })?;
            let home = v
                .with_conn_try(Domain::Settings, |c| {
                    Ok::<_, VaultError>(crate::settings::load(c)?)
                })
                .map(|s| s.time_zone())
                .unwrap_or_else(|_| crate::settings::server_zone());
            Ok((cal, etag, home))
        })
        .await
        .map_err(|_| RefreshError::Vault(VaultError::Locked))??;
        let Some(url) = cal.url.clone() else {
            return Err(CalendarError::Invalid("that calendar isn't a link's".into()).into());
        };
        let fetched = self.fetch(&url, etag.as_deref()).await;
        let now = chrono::Utc::now().timestamp_millis();
        let rename = cal.name == PLACEHOLDER;
        let v = vaults.clone();
        let result = tokio::task::spawn_blocking(move || {
            // Read before the vault is taken: a long file, or one that trips the reader up, doesn't hold it.
            let fetched = fetched.and_then(|got| {
                got.map(|(text, etag)| {
                    ics::parse(&text, home)
                        .map(|p| (p, etag))
                        .map_err(|e| e.to_string())
                })
                .transpose()
            });
            v.with_conn_try(Domain::Calendar, |c| -> Result<_, RefreshError> {
                let outcome = match fetched {
                    Ok(None) => Ok((Stored::default(), None, etag)),
                    Ok(Some((p, etag))) => store(c, id, &p, true, now)
                        .map(|s| (s, p.name, etag))
                        .map_err(|e| e.to_string()),
                    Err(why) => Err(why),
                };
                match outcome {
                    Ok((stored, name, etag)) => {
                        c.execute(
                            "UPDATE calendars SET refreshed_at = ?2, error = NULL, etag = ?3, updated_at = ?2 WHERE id = ?1",
                            params![id, now, etag],
                        )?;
                        if rename {
                            let name: String = name.unwrap_or_else(|| "Calendar".into()).chars().take(super::MAX_NAME_CHARS).collect();
                            c.execute("UPDATE calendars SET name = ?2 WHERE id = ?1", params![id, name])?;
                        }
                        Ok(Ok((super::calendar(c, id)?, stored)))
                    }
                    Err(why) => {
                        c.execute("UPDATE calendars SET error = ?2, updated_at = ?3 WHERE id = ?1", params![id, why, now])?;
                        Ok(Err(why))
                    }
                }
            })
        })
        .await
        .map_err(|_| RefreshError::Vault(VaultError::Locked))??;
        match result {
            Ok(done) => {
                self.failed.lock().unwrap().remove(&id);
                Ok(done)
            }
            Err(why) => {
                self.failed
                    .lock()
                    .unwrap()
                    .insert(id, tokio::time::Instant::now());
                Err(CalendarError::Invalid(why).into())
            }
        }
    }

    /// The address's text and ETag; None if it hasn't changed since `etag`.
    /// Errors are why, in words for the app.
    async fn fetch(
        &self,
        url: &str,
        etag: Option<&str>,
    ) -> Result<Option<(String, Option<String>)>, String> {
        if url.starts_with(holidays::SCHEME) {
            let table = holidays::Table::current();
            let version = table.version();
            if etag == Some(version.as_str()) {
                return Ok(None);
            }
            let country = table
                .country(url)
                .ok_or("there are no holidays for that country")?;
            return Ok(Some((table.ics(&country), Some(version))));
        }
        let mut req = self
            .http
            .get(url)
            .header("Accept", "text/calendar, */*;q=0.5");
        if let Some(t) = etag {
            req = req.header("If-None-Match", t);
        }
        let mut res = req.send().await.map_err(|e| {
            let mut why: Option<&(dyn std::error::Error + 'static)> = Some(&e);
            while let Some(w) = why {
                if let Some(p) = w.downcast_ref::<Private>() {
                    return p.to_string();
                }
                why = w.source();
            }
            if e.is_timeout() {
                "the address took too long to answer".to_string()
            } else {
                "the address couldn't be reached".to_string()
            }
        })?;
        let status = res.status();
        if status == reqwest::StatusCode::NOT_MODIFIED {
            return Ok(None);
        }
        if !status.is_success() {
            return Err(match status.as_u16() {
                401 | 403 => "the address refused: it may be private or no longer shared".into(),
                404 | 410 => {
                    "the address answered that there's nothing there: it may have changed".into()
                }
                n => format!("the address answered {n}"),
            });
        }
        let etag = res
            .headers()
            .get("etag")
            .and_then(|v| v.to_str().ok())
            .map(str::to_string);
        let mut body = Vec::new();
        while let Some(chunk) = res
            .chunk()
            .await
            .map_err(|_| "the download was cut off".to_string())?
        {
            body.extend_from_slice(&chunk);
            if body.len() > ics::MAX_BYTES {
                return Err("the calendar is over 10 MB".into());
            }
        }
        Ok(Some((ics::decode(&body), etag)))
    }
}

/// The name of a link added without one, until its first fetch names it.
pub const PLACEHOLDER: &str = "\u{0}new link";

#[cfg(test)]
mod tests {
    use super::*;
    use crate::calendar::tests::{db, own};

    const LISBON: chrono_tz::Tz = chrono_tz::Europe::Lisbon;

    fn file(events: &str) -> String {
        format!("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n{events}END:VCALENDAR\r\n")
    }

    fn ev(uid: &str, title: &str, start: &str) -> String {
        format!("BEGIN:VEVENT\r\nUID:{uid}\r\nSUMMARY:{title}\r\nDTSTART:{start}\r\nEND:VEVENT\r\n")
    }

    #[test]
    fn a_refresh_keeps_ids_and_removes_what_went() {
        let c = db();
        let link =
            super::super::create_link(&c, "Proton", "sky", "https://example.com/a.ics", 1).unwrap();
        let first = ics::parse(
            &file(&(ev("a", "Lunch", "20261215T130000") + &ev("b", "Dinner", "20261215T200000"))),
            LISBON,
        )
        .unwrap();
        assert_eq!(
            store(&c, link.id, &first, true, 1).unwrap(),
            Stored {
                added: 2,
                ..Default::default()
            }
        );
        let lunch = super::super::events_of(&c, link.id)
            .unwrap()
            .into_iter()
            .find(|e| e.uid == "a")
            .unwrap();
        let second = ics::parse(
            &file(
                &(ev("a", "Lunch with Marta", "20261215T130000")
                    + &ev("c", "Film", "20261216T210000")),
            ),
            LISBON,
        )
        .unwrap();
        assert_eq!(
            store(&c, link.id, &second, true, 2).unwrap(),
            Stored {
                added: 1,
                changed: 1,
                removed: 1,
                skipped: 0
            }
        );
        let after = super::super::events_of(&c, link.id).unwrap();
        let again = after.iter().find(|e| e.uid == "a").unwrap();
        assert_eq!(
            (again.id, again.title.as_str()),
            (lunch.id, "Lunch with Marta")
        );
        assert!(after.iter().all(|e| e.uid != "b"));
        // Nothing new: nothing changes.
        assert_eq!(
            store(&c, link.id, &second, true, 3).unwrap(),
            Stored::default()
        );
    }

    #[test]
    fn moved_and_cancelled_occurrences_attach_to_their_event() {
        let c = db();
        let cal = own(&c, "Imported");
        let text = file(concat!(
            "BEGIN:VEVENT\r\nUID:gym\r\nSUMMARY:Gym\r\nDTSTART:20261201T073000\r\nRRULE:FREQ=WEEKLY\r\nEND:VEVENT\r\n",
            "BEGIN:VEVENT\r\nUID:gym\r\nRECURRENCE-ID:20261208T073000\r\nSUMMARY:Gym\r\nDTSTART:20261208T190000\r\nEND:VEVENT\r\n",
            "BEGIN:VEVENT\r\nUID:gym\r\nRECURRENCE-ID:20261215T073000\r\nSTATUS:CANCELLED\r\nDTSTART:20261215T073000\r\nEND:VEVENT\r\n",
        ));
        let done = import(&c, cal, ics::parse(&text, LISBON).unwrap(), 1).unwrap();
        assert_eq!(done.added, 2);
        let got = super::super::occurrences(
            &c,
            super::super::parse_day("2026-12-01").unwrap(),
            super::super::parse_day("2026-12-22").unwrap(),
            LISBON,
            &[],
        )
        .unwrap();
        let starts: Vec<&str> = got.iter().map(|o| o.start.as_str()).collect();
        assert_eq!(
            starts,
            ["2026-12-01T07:30", "2026-12-08T19:00", "2026-12-22T07:30"]
        );
        // Imported twice: two copies.
        import(&c, cal, ics::parse(&text, LISBON).unwrap(), 2).unwrap();
        assert_eq!(super::super::calendar(&c, cal).unwrap().count, 2);
    }

    /// Every start there is in December 2026 of what `events` import as.
    fn december(events: &str) -> Vec<String> {
        const BERLIN: chrono_tz::Tz = chrono_tz::Europe::Berlin;
        let c = db();
        let cal = own(&c, "Imported");
        import(&c, cal, ics::parse(&file(events), BERLIN).unwrap(), 1).unwrap();
        super::super::occurrences(
            &c,
            super::super::parse_day("2026-12-01").unwrap(),
            super::super::parse_day("2026-12-31").unwrap(),
            BERLIN,
            &[],
        )
        .unwrap()
        .into_iter()
        .map(|o| o.start)
        .collect()
    }

    #[test]
    fn an_occurrence_moved_to_another_zone_or_all_day_replaces_its_own() {
        let series = "BEGIN:VEVENT\r\nUID:a\r\nDTSTART;TZID=America/New_York:20261215T090000\r\n\
                      RRULE:FREQ=WEEKLY;COUNT=2\r\nEND:VEVENT\r\n";
        for (moved, to) in [
            (
                "DTSTART;TZID=Europe/Berlin:20261223T100000",
                "2026-12-23T10:00",
            ),
            ("DTSTART:20261223T100000Z", "2026-12-23T11:00"),
            ("DTSTART;VALUE=DATE:20261223", "2026-12-23"),
        ] {
            for slot in [
                "RECURRENCE-ID;TZID=America/New_York:20261222T090000",
                "RECURRENCE-ID:20261222T140000Z",
            ] {
                let one = format!("BEGIN:VEVENT\r\nUID:a\r\n{slot}\r\n{moved}\r\nEND:VEVENT\r\n");
                // In either order: some files have the moved one first.
                for events in [format!("{series}{one}"), format!("{one}{series}")] {
                    assert_eq!(
                        december(&events),
                        ["2026-12-15T09:00", to],
                        "{slot} {moved}"
                    );
                }
            }
        }
    }

    #[test]
    fn a_first_occurrence_moved_or_skipped_stays_so_when_the_rule_isnt_followed() {
        let series = |more: &str| {
            format!(
                "BEGIN:VEVENT\r\nUID:a\r\nDTSTART:20261201T090000Z\r\n\
                 RRULE:FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=1\r\n{more}END:VEVENT\r\n"
            )
        };
        assert_eq!(december(&series("")), ["2026-12-01T10:00"]);
        assert!(december(&series("EXDATE:20261201T090000Z\r\n")).is_empty());
        let moved = "BEGIN:VEVENT\r\nUID:a\r\nRECURRENCE-ID:20261201T090000Z\r\n\
                     DTSTART:20261203T090000Z\r\nEND:VEVENT\r\n";
        assert_eq!(december(&(series("") + moved)), ["2026-12-03T10:00"]);
    }

    #[test]
    fn addresses() {
        assert_eq!(
            fetchable("webcal://p01.icloud.com/x.ics").unwrap(),
            "https://p01.icloud.com/x.ics"
        );
        assert_eq!(
            fetchable(" https://a.b/c.ics ").unwrap(),
            "https://a.b/c.ics"
        );
        assert!(fetchable("file:///etc/passwd").is_err());
        assert!(fetchable("ftp://a.b").is_err());
    }

    #[test]
    fn a_link_of_ancient_repeats_is_read_quickly_and_hides_nothing_of_the_users() {
        let c = db();
        let mine = own(&c, "Mine");
        super::super::create_event(
            &c,
            crate::calendar::EventInput {
                calendar: mine,
                title: "Stand-up".into(),
                start: "2016-01-04T09:30".into(),
                rule: serde_json::from_value(serde_json::json!({"freq": "daily"})).unwrap(),
                ..Default::default()
            },
            1,
        )
        .unwrap();
        let link =
            super::super::create_link(&c, "Link", "sky", "https://example.com/a.ics", 1).unwrap();
        let days = (1..=31)
            .map(|d| d.to_string())
            .collect::<Vec<_>>()
            .join(",");
        // The same weekdays over and over, and every numbered one.
        let weekdays = ["MO"; 100].join(",");
        let numbered = ["MO", "TU", "WE", "TH", "FR", "SA", "SU"]
            .iter()
            .flat_map(|d| (1..=5).flat_map(move |n| [format!("{n}{d}"), format!("-{n}{d}")]))
            .collect::<Vec<_>>()
            .join(",");
        let rules = [
            format!("BYMONTHDAY={days}"),
            format!("BYDAY={weekdays}"),
            format!("BYDAY={numbered};BYMONTHDAY={days}"),
        ];
        let events: String = (0..2_000)
            .map(|i| {
                format!(
                    "BEGIN:VEVENT\r\nUID:{i}\r\nDTSTART:00010101T130000\r\n\
                     RRULE:FREQ=MONTHLY;{}\r\nEND:VEVENT\r\n",
                    rules[i % rules.len()]
                )
            })
            .collect();
        store(
            &c,
            link.id,
            &ics::parse(&file(&events), LISBON).unwrap(),
            true,
            1,
        )
        .unwrap();
        let day = super::super::parse_day("2026-12-15").unwrap();
        let started = std::time::Instant::now();
        let got = super::super::occurrences(&c, day, day, LISBON, &[]).unwrap();
        // Without the cap, 48 million months: many minutes.
        assert!(started.elapsed().as_secs() < 20, "{:?}", started.elapsed());
        assert!(got.iter().any(|o| o.calendar == mine));
    }

    #[test]
    fn many_skipped_days_are_shared_not_copied() {
        let c = db();
        let link =
            super::super::create_link(&c, "Link", "sky", "https://example.com/a.ics", 1).unwrap();
        let skipped: String = ",19000101T130000".repeat(50_000);
        let text = file(&format!(
            "BEGIN:VEVENT\r\nUID:a\r\nDTSTART:20260101T130000\r\nRRULE:FREQ=DAILY\r\n\
             EXDATE:20260102T130000{skipped}\r\nEND:VEVENT\r\n"
        ));
        store(&c, link.id, &ics::parse(&text, LISBON).unwrap(), true, 1).unwrap();
        let got = super::super::occurrences(
            &c,
            super::super::parse_day("2026-01-01").unwrap(),
            super::super::parse_day("2026-12-31").unwrap(),
            LISBON,
            &[],
        )
        .unwrap();
        assert_eq!(got.len(), 364);
        assert!(std::sync::Arc::ptr_eq(&got[0].exdates, &got[363].exdates));
    }

    /// Answers every request on this machine with `answer`, handing back what was asked.
    async fn serve(answer: String) -> (u16, tokio::sync::mpsc::UnboundedReceiver<String>) {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
        tokio::spawn(async move {
            loop {
                let (mut s, _) = listener.accept().await.unwrap();
                let mut buf = vec![0; 4096];
                let n = s.read(&mut buf).await.unwrap();
                let _ = tx.send(String::from_utf8_lossy(&buf[..n]).into_owned());
                let _ = s.write_all(answer.as_bytes()).await;
            }
        });
        (port, rx)
    }

    #[tokio::test]
    async fn links_dont_lead_to_this_server_or_its_network() {
        let body = file("");
        let (inside, mut asked) = serve(format!(
            "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        ))
        .await;
        let links = Links::new().unwrap();
        // A name that leads here, as one could be made to after it was added.
        let why = links
            .fetch(&format!("http://localhost:{inside}/a.ics"), None)
            .await
            .unwrap_err();
        assert!(why.contains("private network"), "{why}");
        // A redirect here, by address or by name.
        for host in ["127.0.0.1", "localhost", "[::1]", "[::ffff:127.0.0.1]"] {
            let (outside, _) = serve(format!(
                "HTTP/1.1 302 Found\r\nLocation: http://{host}:{inside}/a.ics\r\n\
                 Content-Length: 0\r\nConnection: close\r\n\r\n"
            ))
            .await;
            let why = links
                .fetch(&format!("http://127.0.0.1:{outside}/secret.ics"), None)
                .await
                .unwrap_err();
            assert!(why.contains("private network"), "{host}: {why}");
        }
        assert!(asked.try_recv().is_err());
        // The user's own server, by the address they gave.
        let (text, _) = links
            .fetch(&format!("http://127.0.0.1:{inside}/a.ics"), None)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(text, body);
    }

    #[tokio::test]
    async fn a_redirect_doesnt_pass_the_links_address_on() {
        let (port, mut asked) = serve(
            "HTTP/1.1 302 Found\r\nLocation: /next.ics\r\nContent-Length: 0\r\n\
             Connection: close\r\n\r\n"
                .into(),
        )
        .await;
        let links = Links::new().unwrap();
        links
            .fetch(&format!("http://127.0.0.1:{port}/secret.ics"), None)
            .await
            .unwrap_err();
        let mut requests = Vec::new();
        while let Ok(r) = asked.try_recv() {
            requests.push(r);
        }
        // The first, and five redirects.
        assert_eq!(requests.len(), 6);
        assert!(requests[1..].iter().all(|r| !r.contains("secret")));
    }
}
