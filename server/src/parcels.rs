//! Parcels: a note can have one parcel linked to it, whose journey Nuo
//! follows until it's delivered.
//!
//! The parcel is kept with its note, in the calendar vault. While it's
//! tracked the note is pinned; how it was before is remembered, and put back
//! when tracking stops or a day after the parcel arrives. What the carrier
//! says changes the parcel, never the note's own time: a new scan doesn't
//! make the note newly edited.
//!
//! Carriers are asked through a tracking service that runs beside the server
//! (Universal Parcel Scraper, `[parcels]` in the config): it's given a
//! number, and asks the carrier's own site. The [`Tracker`] asks it about
//! each parcel every few hours while the vault is open, sooner on the day it
//! arrives, and tells the phone when something happens, without saying what
//! the parcel is.

use std::collections::{BTreeMap, HashMap};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use chrono::{DateTime, NaiveDate, NaiveDateTime};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::push::{Key, MAX_ATTEMPTS, Outgoing};
use crate::settings;
use crate::vault::{Domain, VaultError, Vaults};

/// Appended to the calendar vault's migrations, beside the notes.
pub const SCHEMA: &str = "
    CREATE TABLE parcels (
        note_id INTEGER PRIMARY KEY REFERENCES notes(id) ON DELETE CASCADE,
        number TEXT NOT NULL,
        carrier TEXT,               -- the tracking service's id for it; NULL until it's known
        carrier_name TEXT,
        url TEXT,                   -- the tracking link it came from, for carriers that ask for it
        details TEXT NOT NULL DEFAULT '{}',     -- JSON: what some carriers ask for, such as the postcode
        was_pinned INTEGER,         -- the note before it was tracked; NULL once that's put back, or it's pinned or unpinned by hand
        state TEXT NOT NULL DEFAULT '{}',       -- JSON: what the carrier last said (State)
        next_at INTEGER,            -- ms: when to ask again; NULL once there's nothing more to ask
        failures INTEGER NOT NULL DEFAULT 0,
        delivered_at INTEGER,       -- ms: when it was first seen delivered (or back with its sender)
        created_at INTEGER NOT NULL
    )";

/// What to tell the phone about, in the chat vault with the other pushes.
pub const PUSH_MIGRATION: &str = "
-- AUTOINCREMENT: an id is a push's tag on the phone, so it's never reused.
CREATE TABLE parcel_news (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    note_id INTEGER NOT NULL,
    title TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    pushed_at INTEGER,
    push_attempts INTEGER NOT NULL DEFAULT 0,
    push_next_at INTEGER
);
CREATE TABLE parcel_news_deliveries (
    news_id INTEGER NOT NULL REFERENCES parcel_news(id) ON DELETE CASCADE,
    token TEXT NOT NULL,
    PRIMARY KEY (news_id, token)
);
";

const MINUTE: i64 = 60_000;
const HOUR: i64 = 60 * MINUTE;
const DAY: i64 = 24 * HOUR;

/// How long a delivered parcel's note stays pinned.
pub const PINNED_AFTER_MS: i64 = DAY;
/// Without news for this long, a parcel is asked about once a day...
const QUIET_MS: i64 = 30 * DAY;
/// ...and after this long, no more.
const GIVE_UP_MS: i64 = 120 * DAY;
/// News older than this isn't pushed.
const PUSH_WITHIN_MS: i64 = 6 * HOUR;
/// News kept, so a push isn't repeated, then dropped.
const KEEP_MS: i64 = 2 * DAY;

const MAX_EVENTS: usize = 60;
const MAX_WORDS: usize = 300;
const MAX_URL: usize = 2_000;
/// What a carrier may ask for besides the number, as the service names it.
const DETAILS: &[&str] = &["postcode", "phoneDigits", "houseNumber"];

/// A parcel to follow, as the app or Nuo gives it.
#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ParcelInput {
    pub number: String,
    /// The carrier's id with the tracking service; worked out from the number if left out.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub carrier: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub carrier_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub details: BTreeMap<String, String>,
    /// How the note was before, from an app that pinned it on its own copy first.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub was_pinned: Option<bool>,
}

/// One thing that happened to it, in the carrier's words.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Scan {
    /// An instant with its offset, or the carrier's own clock (or only a day) without one.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub at: Option<String>,
    pub what: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub place: Option<String>,
}

/// What the carrier last said.
#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct State {
    /// `pending`, `registered`, `accepted`, `in_transit`, `customs`, `out_for_delivery`,
    /// `failed_attempt`, `ready_for_pickup`, `delivered`, `returned` or `exception`;
    /// none until the carrier has answered.
    pub stage: Option<String>,
    /// The day it should arrive.
    pub expected: Option<String>,
    /// The last day to collect it, and where.
    pub collect_by: Option<String>,
    pub collect_at: Option<String>,
    /// Newest first.
    pub events: Vec<Scan>,
    /// What the carrier asks for before it answers: one of [`DETAILS`].
    pub needs: Option<String>,
    /// Why there's no answer, in words for the user.
    pub problem: Option<String>,
    /// When the carrier last answered (ms).
    pub checked_at: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Parcel {
    pub number: String,
    pub carrier: Option<String>,
    pub carrier_name: Option<String>,
    #[serde(default)]
    pub url: Option<String>,
    #[serde(default)]
    pub details: BTreeMap<String, String>,
    /// Whether the note was pinned before; none once that has been put back, or
    /// the user has pinned or unpinned it: from then on the pin is theirs.
    #[serde(default)]
    pub was_pinned: Option<bool>,
    #[serde(default)]
    pub delivered_at: Option<i64>,
    #[serde(flatten)]
    pub state: State,
}

/// Cut to `max` characters, without control characters; none if nothing is left.
fn words(s: &str, max: usize) -> Option<String> {
    let s: String = s
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect();
    let s = s.split_whitespace().collect::<Vec<_>>().join(" ");
    let s: String = s.chars().take(max).collect();
    (!s.is_empty()).then_some(s)
}

/// The number as carriers write it: capitals, no spaces.
pub fn tidy(number: &str) -> String {
    number
        .chars()
        .filter(|c| !c.is_whitespace())
        .collect::<String>()
        .to_uppercase()
}

impl ParcelInput {
    /// The parcel as kept, or why it can't be.
    pub fn check(&self) -> Result<ParcelInput, String> {
        let number = tidy(&self.number);
        let sound = (4..=80).contains(&number.len())
            && number
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"-_./".contains(&b))
            && number.bytes().any(|b| b.is_ascii_digit());
        if !sound {
            return Err("parcel: that isn't a tracking number".into());
        }
        let carrier = match &self.carrier {
            Some(c)
                if c.is_empty()
                    || c.len() > 80
                    || !c.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') =>
            {
                return Err("parcel: carrier is the tracking service's id for it".into());
            }
            c => c.clone(),
        };
        let url = match &self.url {
            Some(u)
                if u.len() > MAX_URL
                    || !u.starts_with("https://")
                    || u.chars().any(|c| c.is_whitespace() || c.is_control()) =>
            {
                return Err("parcel: url is an https:// tracking link".into());
            }
            u => u.clone(),
        };
        let mut details = BTreeMap::new();
        for (k, v) in &self.details {
            if !DETAILS.contains(&k.as_str()) {
                return Err(format!("parcel: details takes {}", DETAILS.join(", ")));
            }
            if v.chars().count() > 20 {
                return Err(format!("parcel: {k} is too long"));
            }
            if let Some(v) = words(v, 20) {
                details.insert(k.clone(), v);
            }
        }
        Ok(ParcelInput {
            number,
            carrier_name: self.carrier_name.as_deref().and_then(|n| words(n, 60)),
            carrier,
            url,
            details,
            was_pinned: self.was_pinned,
        })
    }

    /// The parcel this makes of a note that was `pinned`, taking the place of `was` if there's one.
    pub fn onto(&self, was: Option<&Parcel>, pinned: bool) -> Parcel {
        let same = was.filter(|p| p.number == self.number);
        // The same number again, as when a postcode is added: what's known stays.
        let keeps_carrier = same
            .filter(|p| self.carrier.is_none() || self.carrier == p.carrier || p.carrier.is_none());
        let mut details = same.map(|p| p.details.clone()).unwrap_or_default();
        details.extend(self.details.clone());
        Parcel {
            number: self.number.clone(),
            carrier: self
                .carrier
                .clone()
                .or_else(|| same.and_then(|p| p.carrier.clone())),
            carrier_name: self
                .carrier_name
                .clone()
                .or_else(|| keeps_carrier.and_then(|p| p.carrier_name.clone())),
            url: self
                .url
                .clone()
                .or_else(|| same.and_then(|p| p.url.clone())),
            // Another parcel on a note already pinned for one: how it was before the first.
            was_pinned: match same {
                Some(p) => p.was_pinned,
                None => was
                    .and_then(|p| p.was_pinned)
                    .or(self.was_pinned)
                    .or(Some(pinned)),
            },
            delivered_at: keeps_carrier.and_then(|p| p.delivered_at),
            state: keeps_carrier
                .map(|p| {
                    let mut s = p.state.clone();
                    // Given something more to go by, it's asked again: what it said was missing no longer stands.
                    if details != p.details
                        || self.url.as_ref().is_some_and(|u| Some(u) != p.url.as_ref())
                    {
                        (s.needs, s.problem) = (None, None);
                    }
                    s
                })
                .unwrap_or_default(),
            details,
        }
    }
}

const SELECT: &str = "SELECT note_id, number, carrier, carrier_name, url, details, was_pinned, state, delivered_at FROM parcels";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<(i64, Parcel)> {
    let details: String = r.get(5)?;
    let state: String = r.get(7)?;
    Ok((
        r.get(0)?,
        Parcel {
            number: r.get(1)?,
            carrier: r.get(2)?,
            carrier_name: r.get(3)?,
            url: r.get(4)?,
            details: serde_json::from_str(&details).unwrap_or_default(),
            was_pinned: r.get(6)?,
            delivered_at: r.get(8)?,
            state: serde_json::from_str(&state).unwrap_or_default(),
        },
    ))
}

pub fn of_note(c: &Connection, note: i64) -> rusqlite::Result<Option<Parcel>> {
    c.query_row(&format!("{SELECT} WHERE note_id = ?1"), [note], row)
        .optional()
        .map(|p| p.map(|(_, p)| p))
}

/// Every note's parcel, by the note's id.
pub fn all(c: &Connection) -> rusqlite::Result<HashMap<i64, Parcel>> {
    c.prepare_cached(SELECT)?.query_map([], row)?.collect()
}

/// Writes note `note`'s parcel as given, or takes it off. One that is to be
/// asked about is asked about next, unless nothing about the asking changed.
pub fn put(c: &Connection, note: i64, p: Option<&Parcel>, now: i64) -> rusqlite::Result<()> {
    let Some(p) = p else {
        c.execute("DELETE FROM parcels WHERE note_id = ?1", [note])?;
        return Ok(());
    };
    let next = p.delivered_at.is_none().then_some(now);
    c.execute(
        "INSERT INTO parcels (note_id, number, carrier, carrier_name, url, details, was_pinned, state, next_at, delivered_at, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
         ON CONFLICT(note_id) DO UPDATE SET
            next_at = CASE WHEN number = excluded.number AND carrier IS excluded.carrier AND url IS excluded.url
                AND details = excluded.details THEN next_at ELSE excluded.next_at END,
            failures = CASE WHEN number = excluded.number THEN failures ELSE 0 END,
            created_at = CASE WHEN number = excluded.number THEN created_at ELSE excluded.created_at END,
            number = excluded.number, carrier = excluded.carrier, carrier_name = excluded.carrier_name,
            url = excluded.url, details = excluded.details, was_pinned = excluded.was_pinned,
            state = excluded.state, delivered_at = excluded.delivered_at",
        params![
            note,
            p.number,
            p.carrier,
            p.carrier_name,
            p.url,
            serde_json::to_string(&p.details).expect("details serialize"),
            p.was_pinned,
            serde_json::to_string(&p.state).expect("state serializes"),
            next,
            p.delivered_at,
            now,
        ],
    )?;
    Ok(())
}

/// The note as it was before a change is undone: its parcel back as it was
/// then, or, still tracked, with what the carrier has said since.
pub fn restore(c: &Connection, note: i64, was: Option<&Parcel>, now: i64) -> rusqlite::Result<()> {
    let is = of_note(c, note)?;
    let back = was.map(|w| match &is {
        Some(is) if is.number == w.number => Parcel {
            was_pinned: w.was_pinned,
            details: w.details.clone(),
            ..is.clone()
        },
        _ => w.clone(),
    });
    put(c, note, back.as_ref(), now)
}

/// Unpins the notes whose parcel arrived a day ago, if they weren't pinned
/// before; the parcel stays on them, delivered. How many.
pub fn release(c: &Connection, now: i64) -> rusqlite::Result<usize> {
    let tx = c.unchecked_transaction()?;
    let old = now - PINNED_AFTER_MS;
    tx.execute(
        "UPDATE notes SET pinned = 0 WHERE id IN
            (SELECT note_id FROM parcels WHERE was_pinned = 0 AND delivered_at <= ?1)",
        [old],
    )?;
    let n = tx.execute(
        "UPDATE parcels SET was_pinned = NULL WHERE was_pinned IS NOT NULL AND delivered_at <= ?1",
        [old],
    )?;
    tx.commit()?;
    Ok(n)
}

/// A parcel to ask about now.
#[derive(Debug, Clone)]
struct Due {
    note: i64,
    parcel: Parcel,
    failures: i64,
    created_at: i64,
}

/// The next parcels to ask about, at most [`AT_ONCE`]: just added ones, then the
/// longest waiting; the bin's rest.
fn due(c: &Connection, now: i64) -> rusqlite::Result<Vec<Due>> {
    let mut s = c.prepare_cached(
        "SELECT p.note_id, p.number, p.carrier, p.carrier_name, p.url, p.details, p.was_pinned, p.state,
            p.delivered_at, p.failures, p.created_at
         FROM parcels p JOIN notes n ON n.id = p.note_id
         WHERE p.next_at <= ?1 AND n.shelf != 'trash'
         ORDER BY p.failures = 0 AND json_extract(p.state, '$.checked_at') IS NULL DESC, p.next_at LIMIT ?2",
    )?;
    s.query_map(params![now, AT_ONCE as i64], |r| {
        let (note, parcel) = row(r)?;
        Ok(Due {
            note,
            parcel,
            failures: r.get(9)?,
            created_at: r.get(10)?,
        })
    })?
    .collect()
}

/// Nothing more happens to it: it was delivered, or its sender has it back.
fn over(stage: Option<&str>) -> bool {
    matches!(stage, Some("delivered" | "returned"))
}

/// How long until a parcel is asked about again, from what's known of it.
fn wait(state: &State, today: NaiveDate) -> i64 {
    let arrives_today = state
        .expected
        .as_deref()
        .and_then(day)
        .is_some_and(|d| d <= today);
    match state.stage.as_deref() {
        Some("out_for_delivery") => HOUR,
        Some("accepted" | "in_transit" | "customs" | "failed_attempt") if arrives_today => HOUR,
        Some("accepted" | "in_transit" | "customs" | "failed_attempt") => 3 * HOUR,
        _ => 6 * HOUR,
    }
}

/// The day of a date, or of an instant or clock where it was written.
fn day(s: &str) -> Option<NaiveDate> {
    s.get(..10)
        .and_then(|d| NaiveDate::parse_from_str(d, "%Y-%m-%d").ok())
}

/// When a scan happened, near enough to say how long ago (ms).
fn when(s: &Scan) -> Option<i64> {
    let at = s.at.as_deref()?;
    DateTime::parse_from_rfc3339(at)
        .map(|t| t.timestamp_millis())
        .ok()
        .or_else(|| {
            NaiveDateTime::parse_from_str(at.get(..16)?, "%Y-%m-%dT%H:%M")
                .ok()
                .map(|t| t.and_utc().timestamp_millis())
        })
        .or_else(|| Some(day(at)?.and_hms_opt(12, 0, 0)?.and_utc().timestamp_millis()))
}

/// How one question to the tracking service ended.
#[derive(Debug, Clone, PartialEq)]
pub enum Answer {
    /// What the carrier says, and which carrier it is.
    Said {
        carrier: Option<String>,
        carrier_name: Option<String>,
        state: State,
    },
    /// The carrier gave no answer: why, and what it asks for, if that's it.
    /// `after`: how long it wants to be left alone (ms). `lasting`: asking
    /// again soon won't help.
    Nothing {
        why: String,
        needs: Option<String>,
        after: i64,
        lasting: bool,
        carrier: Option<String>,
        carrier_name: Option<String>,
    },
    /// The tracking service itself can't be reached.
    Away,
    /// It has too much to do now to say anything of this one.
    Busy,
}

pub const AWAY: &str = "The parcel tracking service isn't running on the server.";
const BUSY: &str = "The parcel tracking service is busy. Nuo tries again shortly.";

/// Keeps what came back for a parcel, unless it changed meanwhile. The
/// stage it has just reached, if that's news.
fn keep(
    c: &Connection,
    d: &Due,
    a: Answer,
    min_wait: i64,
    now: i64,
) -> rusqlite::Result<Option<String>> {
    let was = &d.parcel;
    let mut p = was.clone();
    let mut failures = 0;
    let today = DateTime::from_timestamp_millis(now)
        .map(|t| t.date_naive())
        .unwrap_or_default();
    let mut next;
    match a {
        Answer::Said {
            carrier,
            carrier_name,
            state,
        } => {
            p.carrier = carrier.or(p.carrier);
            p.carrier_name = carrier_name.or(p.carrier_name);
            p.state = state;
            next = wait(&p.state, today);
        }
        Answer::Nothing {
            why,
            needs,
            after,
            lasting,
            carrier,
            carrier_name,
        } => {
            p.carrier = carrier.or(p.carrier);
            p.carrier_name = carrier_name.or(p.carrier_name);
            failures = d.failures + 1;
            // One that has answered before is only said to be silent once it's been so for a while.
            if lasting || p.state.checked_at.is_none() || failures >= 4 {
                p.state.problem = Some(why);
            }
            p.state.needs = needs;
            next = if lasting {
                6 * HOUR
            } else {
                HOUR << failures.clamp(1, 4).saturating_sub(1)
            }
            .max(after.min(DAY));
        }
        Answer::Away | Answer::Busy => {
            if p.state.checked_at.is_none() {
                p.state.problem = Some(if a == Answer::Busy { BUSY } else { AWAY }.into());
            }
            failures = d.failures;
            next = 5 * MINUTE;
        }
    }
    next = next.max(min_wait.min(DAY));
    let news = p
        .state
        .events
        .iter()
        .filter_map(when)
        .max()
        .unwrap_or(0)
        .max(d.created_at);
    let mut next_at = Some(
        now + if now - news > QUIET_MS {
            next.max(DAY)
        } else {
            next
        },
    );
    if over(p.state.stage.as_deref()) {
        p.delivered_at = p.delivered_at.or(Some(now));
        next_at = None;
    } else if now - news > GIVE_UP_MS {
        p.state.problem = Some("There's been no news for months, so Nuo stopped asking.".into());
        next_at = None;
    }
    let n = c.execute(
        "UPDATE parcels SET carrier = ?3, carrier_name = ?4, state = ?5, next_at = ?6, failures = ?7, delivered_at = ?8
         WHERE note_id = ?1 AND number = ?2 AND details = ?9 AND carrier IS ?10 AND url IS ?11",
        params![
            d.note,
            was.number,
            p.carrier,
            p.carrier_name,
            serde_json::to_string(&p.state).expect("state serializes"),
            next_at,
            failures,
            p.delivered_at,
            serde_json::to_string(&was.details).expect("details serialize"),
            was.carrier,
            was.url,
        ],
    )?;
    // The first answer is what the user just asked for, not news.
    let moved = n > 0 && was.state.checked_at.is_some() && was.state.stage != p.state.stage;
    Ok(p.state.stage.filter(|_| moved))
}

/// What a push says of a stage: nothing about which parcel, or whose. None
/// for the steps nobody waits for.
fn news(stage: &str) -> Option<&'static str> {
    Some(match stage {
        "out_for_delivery" => "A parcel is out for delivery",
        "ready_for_pickup" => "A parcel is ready to collect",
        "delivered" => "A parcel was delivered",
        "failed_attempt" => "A parcel couldn't be delivered",
        "customs" => "A parcel is at customs",
        "exception" => "Something is holding a parcel up",
        "returned" => "A parcel went back to its sender",
        _ => return None,
    })
}

/// Queue a push about note `note`'s parcel; long past ones go.
fn tell(chat: &Connection, note: i64, title: &str, now: i64) -> rusqlite::Result<()> {
    chat.execute(
        "INSERT INTO parcel_news (note_id, title, created_at) VALUES (?1, ?2, ?3)",
        params![note, title, now],
    )?;
    chat.execute(
        "DELETE FROM parcel_news WHERE created_at < ?1",
        [now - KEEP_MS],
    )?;
    Ok(())
}

/// News still to push (see `push::pending`).
pub fn pending(chat: &Connection, now: i64) -> rusqlite::Result<Vec<Outgoing>> {
    chat.prepare(
        "SELECT id, note_id, title FROM parcel_news
         WHERE pushed_at IS NULL AND push_attempts < ?1 AND created_at > ?2
           AND (push_next_at IS NULL OR push_next_at <= ?3)
         ORDER BY id",
    )?
    .query_map(params![MAX_ATTEMPTS, now - PUSH_WITHIN_MS, now], |r| {
        let id: i64 = r.get(0)?;
        let note: i64 = r.get(1)?;
        Ok(Outgoing {
            key: Key::parcel(id),
            title: r.get(2)?,
            body: String::new(),
            data: vec![("news_id", id.to_string()), ("note_id", note.to_string())],
        })
    })?
    .collect()
}

// --- The tracking service ---------------------------------------------------

/// A carrier, by the service's id and its name.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Carrier {
    pub id: String,
    pub name: String,
}

/// What a pasted number, link or message turned out to hold.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Found {
    pub number: String,
    /// The carrier, when the number says it.
    pub carrier: Option<Carrier>,
    /// The ones it could be, when it doesn't.
    pub candidates: Vec<Carrier>,
    pub url: Option<String>,
}

#[derive(Debug, thiserror::Error)]
pub enum TrackError {
    #[error("{AWAY}")]
    Away,
    #[error("{BUSY}")]
    Busy,
    #[error("There's no tracking number in that.")]
    NoNumber,
}

/// Whose a number is, as far as can be told.
enum Whose {
    Carrier(String),
    Several,
    /// Some that might know it didn't answer.
    Unsaid,
    Nobody,
}

#[derive(Debug, Clone)]
struct Known {
    name: String,
    /// How often it may be asked, at most (ms).
    min_wait: i64,
    /// The same, once it hasn't answered.
    after_failure: i64,
}

type Carriers = Arc<HashMap<String, Known>>;

/// Asks the tracking service, and keeps the parcels current while the vault is open.
pub struct Tracker {
    http: reqwest::Client,
    base: String,
    /// The service's carriers, and when they were fetched.
    carriers: tokio::sync::Mutex<Option<(Instant, Carriers)>>,
    wake: tokio::sync::Notify,
    /// Whether the service was away last time, so it's logged once.
    away: Mutex<bool>,
}

/// How many parcels are asked about at once: a slow carrier takes a minute or more.
const AT_ONCE: usize = 4;
/// How often the loop looks for parcels that are due.
const TICK: Duration = Duration::from_secs(60);
/// How long the carriers' names and pace are kept: an updated service has new ones.
const CARRIERS_KEPT: Duration = Duration::from_secs(24 * 60 * 60);
/// The most text to look for a number in, as sent (bytes): the service takes 16 KB.
const MAX_TEXT: usize = 12_000;
/// What one lookup may take, at the service and here.
const LOOK_MS: i64 = 60_000;

impl Tracker {
    pub fn new(base: &str) -> Result<Arc<Tracker>, reqwest::Error> {
        Ok(Arc::new(Tracker {
            http: reqwest::Client::builder()
                .timeout(Duration::from_millis(LOOK_MS as u64 + 15_000))
                .connect_timeout(Duration::from_secs(5))
                // It's on this machine, or near it.
                .no_proxy()
                .redirect(reqwest::redirect::Policy::none())
                .build()?,
            base: base.trim_end_matches('/').into(),
            carriers: Default::default(),
            wake: tokio::sync::Notify::new(),
            away: Mutex::new(false),
        }))
    }

    /// Ask the loop to look now: after an unlock, or a parcel added.
    pub fn wake(&self) {
        self.wake.notify_one();
    }

    /// Sends one question: the answer's status and JSON, or none when the service is away.
    async fn ask(&self, path: &str, body: &Value) -> Option<(reqwest::StatusCode, Value)> {
        let r = self
            .http
            .post(format!("{}{path}", self.base))
            .json(body)
            .send()
            .await;
        match r {
            Ok(r) => {
                let status = r.status();
                Some((status, r.json().await.unwrap_or(Value::Null)))
            }
            // It answers, slowly: the carrier's fault, not the service's.
            Err(e) if e.is_timeout() && !e.is_connect() => {
                Some((reqwest::StatusCode::GATEWAY_TIMEOUT, Value::Null))
            }
            Err(_) => None,
        }
    }

    async fn known(&self) -> Option<Carriers> {
        let mut held = self.carriers.lock().await;
        if let Some((at, k)) = &*held
            && at.elapsed() < CARRIERS_KEPT
        {
            return Some(k.clone());
        }
        let got = async {
            self.http
                .get(format!("{}/v1/carriers", self.base))
                .send()
                .await?
                .error_for_status()?
                .json::<HashMap<String, Value>>()
                .await
        };
        let Ok(all) = got.await else {
            // Old ones will do.
            return held.as_ref().map(|(_, k)| k.clone());
        };
        let known: HashMap<String, Known> = all
            .into_iter()
            .filter_map(|(id, v)| {
                let name = words(v["displayName"].as_str()?, 60)?;
                let min_wait =
                    v["tracking"]["refresh"]["minMinutes"].as_i64().unwrap_or(0) * MINUTE;
                let after_failure = v["tracking"]["refresh"]["afterFailureMinutes"]
                    .as_i64()
                    .unwrap_or(0)
                    * MINUTE;
                Some((
                    id,
                    Known {
                        name,
                        min_wait,
                        after_failure,
                    },
                ))
            })
            .collect();
        let known = Arc::new(known);
        *held = Some((Instant::now(), known.clone()));
        Some(known)
    }

    async fn named(&self, id: &str) -> Carrier {
        let name = self
            .known()
            .await
            .and_then(|k| k.get(id).map(|c| c.name.clone()))
            .unwrap_or_else(|| id.to_string());
        Carrier {
            id: id.into(),
            name,
        }
    }

    /// What the service makes of a number: its answer, null for one it doesn't take.
    async fn recognized(&self, path: &str, body: &Value) -> Result<Value, TrackError> {
        let (status, v) = self.ask(path, body).await.ok_or(TrackError::Away)?;
        match status.as_u16() {
            200..=299 => Ok(v),
            400 => Ok(Value::Null),
            // Its limit reached, or no room for more: that says nothing of the number.
            _ => Err(TrackError::Busy),
        }
    }

    /// The number in what was pasted, and whose it looks like. Asks no carrier.
    pub async fn find(&self, text: &str) -> Result<Found, TrackError> {
        let mut size = 0;
        let text: String = text
            .chars()
            .take_while(|c| {
                size += match c {
                    '"' | '\\' | '\n' | '\r' | '\t' => 2,
                    c if c.is_control() => 6,
                    c => c.len_utf8(),
                };
                size <= MAX_TEXT
            })
            .collect();
        let v = self
            .recognized("/v1/detect", &json!({ "text": text }))
            .await?;
        let number = ParcelInput {
            number: v["trackingNumber"].as_str().unwrap_or_default().into(),
            ..Default::default()
        }
        .check()
        .map_err(|_| TrackError::NoNumber)?
        .number;
        let carrier = v["carrier"]
            .as_str()
            .filter(|c| *c != "unknown" && v["confidence"] == "high");
        let mut candidates = Vec::new();
        if carrier.is_none() {
            for c in v["candidates"].as_array().into_iter().flatten().take(6) {
                if let Some(id) = c.as_str() {
                    candidates.push(self.named(id).await);
                }
            }
        }
        Ok(Found {
            number,
            carrier: match carrier {
                Some(c) => Some(self.named(c).await),
                None => None,
            },
            candidates,
            url: v["trackingUrl"]
                .as_str()
                .filter(|u| u.starts_with("https://") && u.len() <= MAX_URL)
                .map(String::from),
        })
    }

    /// Whose number it is: what the number says, or which of the possible carriers knows it.
    async fn whose(&self, number: &str, url: Option<&str>) -> Result<Whose, TrackError> {
        // Its link says it best, if it's a link to this one.
        if let Some(u) = url
            && let Ok(f) = self.find(u).await
            && f.number == number
            && let Some(c) = f.carrier
        {
            return Ok(Whose::Carrier(c.id));
        }
        let v = self
            .recognized("/v1/detect", &json!({ "text": number }))
            .await?;
        let named = |v: &Value| {
            v["carrier"]
                .as_str()
                .filter(|c| *c != "unknown")
                .map(String::from)
        };
        if v["confidence"] == "high"
            && let Some(c) = named(&v)
        {
            return Ok(Whose::Carrier(c));
        }
        if v["candidates"].as_array().is_none_or(|c| c.is_empty()) {
            return Ok(Whose::Nobody);
        }
        let v = self
            .recognized(
                "/v1/recognize",
                &json!({ "number": number, "budgetMs": 30_000 }),
            )
            .await?;
        let some = |k: &str| v[k].as_array().is_some_and(|a| !a.is_empty());
        Ok(match named(&v) {
            Some(c) => Whose::Carrier(c),
            None if some("choices") => Whose::Several,
            None if some("unanswered") => Whose::Unsaid,
            None => Whose::Nobody,
        })
    }

    /// Asks the carrier about a parcel; `before` is what it said last time.
    pub async fn look(&self, p: &ParcelInput, before: &State, now: i64) -> Answer {
        let carrier = match &p.carrier {
            Some(c) => c.clone(),
            None => {
                let (why, lasting) = match self.whose(&p.number, p.url.as_deref()).await {
                    Ok(Whose::Carrier(c)) => (c, None),
                    Ok(Whose::Several) => (
                        "More than one carrier has a parcel with this number. Track it with the carrier's link instead."
                            .into(),
                        Some(true),
                    ),
                    Ok(Whose::Unsaid) => (
                        "Nuo couldn't find out whose number this is yet. It keeps trying.".into(),
                        Some(false),
                    ),
                    Ok(Whose::Nobody) => (
                        "No carrier knows this number yet. It can take a day after it's sent.".into(),
                        Some(true),
                    ),
                    Err(TrackError::Busy) => return Answer::Busy,
                    Err(_) => return Answer::Away,
                };
                let Some(lasting) = lasting else {
                    return Box::pin(self.look(
                        &ParcelInput {
                            carrier: Some(why),
                            ..p.clone()
                        },
                        before,
                        now,
                    ))
                    .await;
                };
                return Answer::Nothing {
                    why,
                    needs: None,
                    after: 0,
                    lasting,
                    carrier: None,
                    carrier_name: None,
                };
            }
        };
        let name = self.named(&carrier).await.name;
        let mut body = json!({"number": p.number, "carrier": carrier, "budgetMs": LOOK_MS});
        if let Some(u) = &p.url {
            body["trackingUrl"] = json!(u);
        }
        for (k, v) in &p.details {
            body[k.as_str()] = json!(v);
        }
        let Some((mut status, mut v)) = self.ask("/v1/track", &body).await else {
            return Answer::Away;
        };
        // Refused without saying what's wrong: a carrier that finds the parcel by its number won't
        // take a link or a postcode, nor one that does a mistyped one. So it's asked with less.
        let extras: [Vec<&str>; 2] = [
            p.url.iter().map(|_| "trackingUrl").collect(),
            p.details.keys().map(String::as_str).collect(),
        ];
        for extra in extras.iter().filter(|e| !e.is_empty()) {
            if !refused(status, &v) {
                break;
            }
            for k in extra {
                body.as_object_mut().expect("an object").remove(*k);
            }
            let Some(again) = self.ask("/v1/track", &body).await else {
                return Answer::Away;
            };
            (status, v) = again;
        }
        if status.is_success() && v["result"].is_object() {
            return Answer::Said {
                state: read(&v["result"], before, now),
                carrier: Some(carrier),
                carrier_name: Some(name),
            };
        }
        let hint = &v["hint"];
        if status == reqwest::StatusCode::TOO_MANY_REQUESTS && hint.is_null() {
            return Answer::Busy;
        }
        let field = v["field"].as_str().or(hint["field"].as_str());
        let needs = field.and_then(detail).map(String::from);
        let (why, lasting) = match (needs.as_deref(), hint["kind"].as_str()) {
            // What was given isn't it.
            (Some(f), _) if p.details.contains_key(f) => (
                format!(
                    "{name} didn't take {}.",
                    match f {
                        "postcode" => "that postcode",
                        "phoneDigits" => "those digits of the phone number",
                        _ => "that house number",
                    }
                ),
                true,
            ),
            (Some(f), _) => (
                format!(
                    "{name} needs {} to say where it is.",
                    match f {
                        "postcode" => "the delivery postcode",
                        "phoneDigits" => "the last digits of the phone number",
                        _ => "the house number",
                    }
                ),
                true,
            ),
            _ if field == Some("trackingUrl") => (
                format!(
                    "{name} shows it only through the tracking link it sent. Track it with that link instead."
                ),
                true,
            ),
            _ if field.is_some() => (
                format!("{name} asks for more than Nuo can give, so it's only on its own site."),
                true,
            ),
            _ if refused(status, &v) => (format!("That isn't a number {name} uses."), true),
            (_, Some("invalid_input")) => (format!("That isn't a number {name} uses."), true),
            (_, Some("not_found")) => (
                format!("{name} doesn't know this number yet. It can take a day after it's sent."),
                true,
            ),
            _ => (format!("{name} isn't answering. Nuo keeps trying."), false),
        };
        Answer::Nothing {
            why,
            needs,
            after: hint["retryAfterMs"].as_i64().unwrap_or(0).max(0),
            lasting,
            carrier: Some(carrier),
            carrier_name: Some(name),
        }
    }

    /// Every minute, ask about the parcels that are due.
    pub async fn run(self: Arc<Self>, vaults: Arc<Vaults>) {
        loop {
            tokio::select! {
                _ = tokio::time::sleep(TICK) => {}
                _ = self.wake.notified() => {}
            }
            // As long as there's more due, up to a point: what can't be kept would come back for ever.
            for _ in 0..50 {
                let now = chrono::Utc::now().timestamp_millis();
                if self.round(&vaults, now).await < AT_ONCE {
                    break;
                }
            }
        }
    }

    /// One look at the next few due; how many were asked about, and answered for.
    pub async fn round(self: &Arc<Self>, vaults: &Arc<Vaults>, now: i64) -> usize {
        let v = vaults.clone();
        let found = tokio::task::spawn_blocking(move || {
            v.with_conn(Domain::Calendar, |c| {
                release(c, now)?;
                due(c, now)
            })
        })
        .await;
        let list = match found {
            Ok(Ok(l)) => l,
            Ok(Err(VaultError::Locked | VaultError::NotFound | VaultError::NotInitialized))
            | Err(_) => return 0,
            Ok(Err(e)) => {
                tracing::warn!(error = %e, "parcels not checked");
                return 0;
            }
        };
        let mut asked = 0;
        let mut looks = tokio::task::JoinSet::new();
        for d in list {
            let p = ParcelInput {
                number: d.parcel.number.clone(),
                carrier: d.parcel.carrier.clone(),
                carrier_name: None,
                url: d.parcel.url.clone(),
                details: d.parcel.details.clone(),
                was_pinned: None,
            };
            let me = self.clone();
            looks.spawn(async move {
                let answer = me.look(&p, &d.parcel.state, now).await;
                (d, answer)
            });
        }
        while let Some(done) = looks.join_next().await {
            let Ok((d, answer)) = done else { continue };
            let away = answer == Answer::Away;
            let busy = answer == Answer::Busy;
            if std::mem::replace(&mut *self.away.lock().unwrap(), away) != away {
                if away {
                    tracing::warn!(url = %self.base, "parcels: the tracking service can't be reached");
                } else {
                    tracing::info!("parcels: the tracking service answers again");
                }
            }
            let min_wait = match (&d.parcel.carrier, self.known().await) {
                (Some(c), Some(k)) if !away && !busy => k.get(c).map_or(0, |c| {
                    if matches!(answer, Answer::Nothing { needs: None, .. }) {
                        c.min_wait.max(c.after_failure)
                    } else {
                        c.min_wait
                    }
                }),
                _ => 0,
            };
            let v = vaults.clone();
            let kept = tokio::task::spawn_blocking(move || {
                let stage =
                    v.with_conn(Domain::Calendar, |c| keep(c, &d, answer, min_wait, now))?;
                let Some(title) = stage.as_deref().and_then(news) else {
                    return Ok(());
                };
                // Without a Firebase key there's nothing to push it with.
                if v.with_conn(Domain::Settings, settings::load)?
                    .firebase_service_account()
                    .is_some()
                {
                    v.with_conn(Domain::Chat, |c| tell(c, d.note, title, now))?;
                }
                Ok::<_, VaultError>(())
            })
            .await;
            match kept {
                Ok(Ok(())) => {}
                // Locked meanwhile: asked again once it's open.
                Ok(Err(VaultError::Locked)) => return asked,
                Ok(Err(e)) => tracing::warn!(error = %e, "a parcel's news wasn't kept"),
                Err(_) => {}
            }
            if !busy {
                asked += 1;
            }
        }
        asked
    }
}

/// Whether the service turned down what it was asked without saying what is wrong with it.
fn refused(status: reqwest::StatusCode, v: &Value) -> bool {
    status == reqwest::StatusCode::BAD_REQUEST && v["hint"].is_null() && v["field"].is_null()
}

/// Which of [`DETAILS`] a carrier means: some name it in words, as "the recipient postcode".
fn detail(field: &str) -> Option<&'static str> {
    DETAILS.iter().copied().find(|d| *d == field).or_else(|| {
        let f = field.to_lowercase();
        (f.contains("postcode") || f.contains("zip code")).then_some("postcode")
    })
}

/// The service's `result` as Nuo keeps it: only where the parcel is and when
/// it comes. Names, addresses and codes in it are left out.
fn read(r: &Value, before: &State, now: i64) -> State {
    let date = |k: &str| r[k].as_str().and_then(day).map(|d| d.to_string());
    let mut events: Vec<Scan> = r["events"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|e| {
            Some(Scan {
                at: e["instant"]
                    .as_str()
                    .or(e["time"].as_str())
                    .and_then(|t| words(t, 40)),
                what: words(e["description"].as_str()?, MAX_WORDS)?,
                place: e["location"].as_str().and_then(|p| words(p, 100)),
            })
        })
        .collect();
    // Newest first, as carriers don't agree on it; untimed, the order they gave.
    let times: Option<Vec<i64>> = events.iter().map(when).collect();
    if let Some(t) = times
        && let (Some(first), Some(last)) = (t.first(), t.last())
    {
        if first < last {
            events.reverse();
        }
        events.sort_by_key(|e| std::cmp::Reverse(when(e)));
    }
    events.truncate(MAX_EVENTS);
    let stage = r["current_stage"].as_str().and_then(|s| words(s, 40));
    let still = !over(stage.as_deref());
    // An answer without a day says nothing of one given earlier, unless it takes it back.
    let expected = date("expected_delivery").or_else(|| {
        (r["expected_delivery_withdrawn"] != true)
            .then(|| before.expected.clone())
            .flatten()
    });
    let waits = stage.as_deref() == Some("ready_for_pickup");
    State {
        expected: expected.filter(|_| still),
        collect_by: date("pickup_deadline").filter(|_| waits),
        collect_at: r["pickup_point"]
            .as_str()
            .and_then(|p| words(&p.replace('\n', ", "), 200))
            .filter(|_| waits),
        // An answer that names no stage: it's known to the carrier, and that's all.
        stage: stage.or_else(|| Some("pending".into())),
        events,
        needs: None,
        problem: None,
        checked_at: Some(now),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::notepad::{self, NoteInput, NotePatch};

    const NOW: i64 = 1_798_600_000_000; // 2026-12-30

    fn vault() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("PRAGMA foreign_keys = ON").unwrap();
        for m in crate::calendar::MIGRATIONS {
            c.execute_batch(m).unwrap();
        }
        c
    }

    fn note(c: &Connection, json: &str) -> notepad::Note {
        let i: NoteInput = serde_json::from_str(json).unwrap();
        notepad::create_once(c, i, None, false, NOW).unwrap()
    }

    fn change(c: &Connection, id: i64, json: &str) -> notepad::Note {
        let p: NotePatch = serde_json::from_str(json).unwrap();
        notepad::change(c, id, p, false, NOW + 1).unwrap()
    }

    fn said(result: Value) -> Answer {
        Answer::Said {
            carrier: Some("ctt".into()),
            carrier_name: Some("CTT Portugal".into()),
            state: read(&result, &State::default(), NOW),
        }
    }

    fn answer(c: &Connection, a: Answer, now: i64) -> Option<String> {
        let d = due(c, now).unwrap().remove(0);
        keep(c, &d, a, 0, now).unwrap()
    }

    const TRACK: &str = r#"{"parcel":{"number":"rr 123456785 pt"}}"#;

    #[test]
    fn a_tracked_note_is_pinned_and_goes_back_to_how_it_was() {
        let c = vault();
        for pinned in [false, true] {
            let n = note(&c, &format!(r#"{{"title":"Shoes","pinned":{pinned}}}"#));
            let t = change(&c, n.id, TRACK);
            assert!(t.pinned);
            let p = t.parcel.unwrap();
            assert_eq!(p.number, "RR123456785PT");
            assert_eq!(p.was_pinned, Some(pinned));
            let stopped = change(&c, n.id, r#"{"parcel":null}"#);
            assert_eq!((stopped.pinned, stopped.parcel), (pinned, None));
        }
    }

    #[test]
    fn pinning_by_hand_while_tracked_is_kept() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes","pinned":true}"#);
        change(&c, n.id, TRACK);
        assert!(!change(&c, n.id, r#"{"pinned":false}"#).pinned);
        assert!(!change(&c, n.id, r#"{"parcel":null}"#).pinned);
        change(&c, n.id, TRACK);
        change(&c, n.id, r#"{"pinned":false}"#);
        change(&c, n.id, r#"{"pinned":true}"#);
        assert!(change(&c, n.id, r#"{"parcel":null}"#).pinned);
    }

    #[test]
    fn a_pin_changed_by_hand_is_left_alone_from_then_on() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes"}"#);
        change(&c, n.id, TRACK);
        change(&c, n.id, r#"{"pinned":false}"#);
        // Not by its postcode, nor by a trip to the archive and back.
        let more = r#"{"parcel":{"number":"RR123456785PT","details":{"postcode":"1000-001"}}}"#;
        assert!(!change(&c, n.id, more).pinned);
        change(&c, n.id, r#"{"shelf":"archive"}"#);
        assert!(!change(&c, n.id, r#"{"shelf":"notes"}"#).pinned);
        // Pinned again on one device, stopped on another that hasn't heard.
        change(&c, n.id, r#"{"pinned":true}"#);
        assert!(change(&c, n.id, r#"{"parcel":null}"#).pinned);
        // Another parcel starts afresh.
        change(&c, n.id, r#"{"pinned":false}"#);
        assert!(change(&c, n.id, TRACK).pinned);
        assert!(!change(&c, n.id, r#"{"parcel":null}"#).pinned);
    }

    #[test]
    fn pins_that_cross_with_tracking_on_another_device_are_kept() {
        let c = vault();
        // Pinned by hand on one that hadn't heard of the parcel.
        let n = note(&c, r#"{"title":"Shoes"}"#);
        change(&c, n.id, TRACK);
        change(&c, n.id, r#"{"pinned":true}"#);
        assert!(change(&c, n.id, r#"{"parcel":null}"#).pinned);
        // Tracked on one that hadn't heard of the pin.
        let n = note(&c, r#"{"title":"Hat"}"#);
        change(&c, n.id, r#"{"pinned":true}"#);
        let late = r#"{"pinned":true,"parcel":{"number":"RR123456785PT","was_pinned":false}}"#;
        change(&c, n.id, late);
        assert!(change(&c, n.id, r#"{"parcel":null}"#).pinned);
    }

    #[test]
    fn archived_without_a_word_on_the_pin_it_isnt_left_pinned() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes"}"#);
        change(&c, n.id, TRACK);
        assert!(!change(&c, n.id, r#"{"shelf":"archive"}"#).pinned);
        change(&c, n.id, r#"{"parcel":null}"#);
        assert!(!change(&c, n.id, r#"{"shelf":"notes"}"#).pinned);
    }

    #[test]
    fn given_what_was_missing_it_no_longer_asks_for_it() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes"}"#);
        change(&c, n.id, TRACK);
        let needs = || Answer::Nothing {
            why: "GLS needs the delivery postcode.".into(),
            needs: Some("postcode".into()),
            after: 0,
            lasting: true,
            carrier: None,
            carrier_name: None,
        };
        answer(&c, needs(), NOW + 1);
        let same = change(&c, n.id, TRACK).parcel.unwrap();
        assert!(same.state.needs.is_some());
        let more = r#"{"parcel":{"number":"RR123456785PT","details":{"postcode":"1000-001"}}}"#;
        let p = change(&c, n.id, more).parcel.unwrap();
        assert_eq!((p.state.needs, p.state.problem), (None, None));
        // Its link given while it was being asked: that answer is late.
        let d = due(&c, NOW + 1).unwrap().remove(0);
        let link = r#"{"parcel":{"number":"RR123456785PT","url":"https://x.example/1"}}"#;
        change(&c, n.id, link);
        keep(&c, &d, needs(), 0, NOW + 2).unwrap();
        assert_eq!(due(&c, NOW + 2).unwrap().len(), 1);
        assert_eq!(of_note(&c, n.id).unwrap().unwrap().state.problem, None);
    }

    #[test]
    fn a_parcel_just_added_is_asked_about_first() {
        let c = vault();
        let old: Vec<i64> = (0..AT_ONCE + 1)
            .map(|_| {
                let n = note(&c, r#"{"title":"Old"}"#);
                change(&c, n.id, TRACK);
                n.id
            })
            .collect();
        c.execute(
            "UPDATE parcels SET state = json_set(state, '$.checked_at', 1), next_at = 1",
            [],
        )
        .unwrap();
        let n = note(&c, r#"{"title":"New"}"#);
        change(&c, n.id, TRACK);
        let next = due(&c, NOW + 1).unwrap();
        assert_eq!((next.len(), next[0].note), (AT_ONCE, n.id));
        assert!(old.contains(&next[1].note));
    }

    #[test]
    fn only_a_note_on_the_wall_is_pinned_for_its_parcel() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes","shelf":"archive"}"#);
        assert!(!change(&c, n.id, TRACK).pinned);
        assert!(change(&c, n.id, r#"{"shelf":"notes"}"#).pinned);
        assert!(!change(&c, n.id, r#"{"parcel":null}"#).pinned);
        let made = note(
            &c,
            r#"{"title":"Hat","shelf":"archive","parcel":{"number":"RR123456785PT"}}"#,
        );
        assert!(!made.pinned && made.parcel.is_some());
    }

    #[test]
    fn a_carrier_s_words_for_what_it_needs() {
        for (f, is) in [
            ("postcode", Some("postcode")),
            ("the recipient postcode", Some("postcode")),
            ("the delivery ZIP code", Some("postcode")),
            ("phoneDigits", Some("phoneDigits")),
            ("trackingUrl", None),
            ("recipient verification", None),
        ] {
            assert_eq!(detail(f), is, "{f}");
        }
    }

    #[test]
    fn another_number_starts_over_but_remembers_the_pin() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes"}"#);
        change(&c, n.id, TRACK);
        answer(
            &c,
            said(json!({"current_stage": "in_transit", "events": []})),
            NOW + 1,
        );
        let same = change(
            &c,
            n.id,
            r#"{"parcel":{"number":"RR123456785PT","details":{"postcode":"1000-001"}}}"#,
        );
        let p = same.parcel.unwrap();
        assert_eq!(p.state.stage.as_deref(), Some("in_transit"));
        assert_eq!(p.details["postcode"], "1000-001");
        assert_eq!(due(&c, NOW + 1).unwrap().len(), 1, "asked again with it");
        let other = change(&c, n.id, r#"{"parcel":{"number":"1Z999AA10123456784"}}"#);
        let p = other.parcel.unwrap();
        assert_eq!((p.state, p.carrier), (State::default(), None));
        assert_eq!(p.was_pinned, Some(false));
    }

    #[test]
    fn news_is_a_change_after_the_first_answer_and_leaves_the_note_alone() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes"}"#);
        let edited = change(&c, n.id, TRACK).updated_at;
        let way =
            json!({"current_stage": "in_transit", "expected_delivery": "2026-12-31", "events": []});
        assert_eq!(answer(&c, said(way.clone()), NOW + 1), None);
        assert!(due(&c, NOW + 2).unwrap().is_empty());
        let later = NOW + 4 * HOUR;
        assert_eq!(answer(&c, said(way), later), None, "nothing moved");
        let later = later + 4 * HOUR;
        let out = json!({"current_stage": "out_for_delivery", "events": []});
        assert_eq!(
            answer(&c, said(out), later).as_deref(),
            Some("out_for_delivery")
        );
        assert_eq!(notepad::note(&c, n.id).unwrap().updated_at, edited);
    }

    #[test]
    fn delivered_it_stays_pinned_a_day_then_goes_back() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes"}"#);
        change(&c, n.id, TRACK);
        answer(
            &c,
            said(json!({"current_stage": "delivered", "events": []})),
            NOW + 1,
        );
        assert!(due(&c, NOW + 90 * DAY).unwrap().is_empty(), "asked no more");
        assert_eq!(release(&c, NOW + DAY - 1).unwrap(), 0);
        assert!(notepad::note(&c, n.id).unwrap().pinned);
        assert_eq!(release(&c, NOW + DAY + 1).unwrap(), 1);
        let is = notepad::note(&c, n.id).unwrap();
        assert!(!is.pinned);
        assert_eq!(is.parcel.unwrap().state.stage.as_deref(), Some("delivered"));
        // Pinned by hand after that, taking the parcel off leaves it be.
        change(&c, n.id, r#"{"pinned":true}"#);
        assert!(change(&c, n.id, r#"{"parcel":null}"#).pinned);
    }

    #[test]
    fn a_silent_carrier_is_asked_less_and_less_and_keeps_its_last_answer() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes"}"#);
        change(&c, n.id, TRACK);
        answer(
            &c,
            said(json!({"current_stage": "in_transit", "events": []})),
            NOW + 1,
        );
        let mut now = NOW + 4 * HOUR;
        for i in 1..=4 {
            let quiet = Answer::Nothing {
                why: "CTT isn't answering.".into(),
                needs: None,
                after: 0,
                lasting: false,
                carrier: None,
                carrier_name: None,
            };
            answer(&c, quiet, now);
            let p = of_note(&c, n.id).unwrap().unwrap();
            assert_eq!(p.state.stage.as_deref(), Some("in_transit"));
            assert_eq!(p.state.problem.is_some(), i == 4);
            assert!(due(&c, now + (HOUR << (i - 1)) - 1).unwrap().is_empty());
            now += HOUR << (i - 1);
            assert_eq!(due(&c, now).unwrap().len(), 1);
        }
    }

    #[test]
    fn a_parcel_without_news_for_months_is_let_go() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes"}"#);
        change(&c, n.id, TRACK);
        answer(
            &c,
            said(json!({"current_stage": "registered", "events": []})),
            NOW + GIVE_UP_MS + 2,
        );
        let p = of_note(&c, n.id).unwrap().unwrap();
        assert!(p.state.problem.unwrap().contains("stopped"));
        assert!(due(&c, i64::MAX).unwrap().is_empty());
    }

    #[test]
    fn the_bin_s_parcels_rest_and_go_with_their_note() {
        let c = vault();
        let n = note(&c, r#"{"title":"Shoes"}"#);
        change(&c, n.id, TRACK);
        assert!(!change(&c, n.id, r#"{"shelf":"trash"}"#).pinned);
        assert!(due(&c, NOW + DAY).unwrap().is_empty());
        assert!(change(&c, n.id, r#"{"shelf":"notes"}"#).pinned);
        change(&c, n.id, r#"{"shelf":"archive","pinned":false}"#);
        let back = change(&c, n.id, r#"{"shelf":"notes"}"#);
        assert!(back.pinned, "still on its way");
        assert_eq!(back.parcel.unwrap().was_pinned, Some(false));
        assert_eq!(due(&c, NOW + DAY).unwrap().len(), 1);
        notepad::delete(&c, n.id).unwrap();
        assert!(all(&c).unwrap().is_empty());
    }

    #[test]
    fn an_answer_is_read_without_what_it_says_of_people() {
        let r = json!({
            "current_stage": "ready_for_pickup",
            "pickup_deadline": "2027-01-02T18:00:00+00:00",
            "pickup_point": "Papelaria Central\nRua A 1",
            "pickup_code": "1234", "receiver_name": "Someone",
            "events": [
                {"instant": "2026-12-28T11:30:00Z", "time": "x", "description": "Accepted", "location": "Madrid", "stage": "accepted"},
                {"instant": null, "time": "2026-12-29T05:40:00", "description": "Arrived\n at  the centre"},
                {"instant": "2026-12-30T08:12:00Z", "description": "Ready to collect", "location": ""}
            ]
        });
        let s = read(&r, &State::default(), NOW);
        let what: Vec<&str> = s.events.iter().map(|e| e.what.as_str()).collect();
        assert_eq!(
            what,
            ["Ready to collect", "Arrived at the centre", "Accepted"]
        );
        assert_eq!(s.events[2].place.as_deref(), Some("Madrid"));
        assert_eq!(s.collect_by.as_deref(), Some("2027-01-02"));
        assert_eq!(s.collect_at.as_deref(), Some("Papelaria Central, Rua A 1"));
        let kept = serde_json::to_string(&s).unwrap();
        assert!(!kept.contains("1234") && !kept.contains("Someone"));
    }

    #[test]
    fn an_arrival_day_holds_until_it_is_taken_back() {
        let before = State {
            expected: Some("2027-01-02".into()),
            ..Default::default()
        };
        let way = json!({"current_stage": "in_transit"});
        assert_eq!(read(&way, &before, NOW).expected, before.expected);
        let gone = json!({"current_stage": "in_transit", "expected_delivery_withdrawn": true});
        assert_eq!(read(&gone, &before, NOW).expected, None);
        let there = json!({"current_stage": "delivered"});
        assert_eq!(read(&there, &before, NOW).expected, None);
    }

    #[test]
    fn what_isnt_a_parcel_is_refused() {
        for bad in [
            r#"{"number":"abc"}"#,
            r#"{"number":"hello there"}"#,
            r#"{"number":"RR123456785PT","carrier":"a b"}"#,
            r#"{"number":"RR123456785PT","url":"http://x"}"#,
            r#"{"number":"RR123456785PT","details":{"name":"x"}}"#,
        ] {
            let i: ParcelInput = serde_json::from_str(bad).unwrap();
            assert!(i.check().is_err(), "{bad}");
        }
    }

    #[test]
    fn a_push_says_nothing_of_which_parcel() {
        let chat = Connection::open_in_memory().unwrap();
        chat.execute_batch(PUSH_MIGRATION).unwrap();
        tell(&chat, 7, news("delivered").unwrap(), NOW).unwrap();
        let p = pending(&chat, NOW + 1).unwrap();
        assert_eq!(
            (p[0].title.as_str(), p[0].body.as_str()),
            ("A parcel was delivered", "")
        );
        assert_eq!(p[0].data[1], ("note_id", "7".into()));
        assert!(pending(&chat, NOW + PUSH_WITHIN_MS).unwrap().is_empty());
        assert_eq!(news("in_transit"), None);
    }

    /// Against the real service (docs/05): `parcel-scraper serve` on port 8741.
    /// `NUO_PARCEL=<number> cargo test --lib real_service -- --ignored --nocapture` follows a real one.
    #[tokio::test]
    #[ignore = "needs the tracking service"]
    async fn the_real_service_answers() {
        let t = Tracker::new("http://127.0.0.1:8741").unwrap();
        let f = t
            .find("Your parcel RR 123 456 785 PT is on its way")
            .await
            .unwrap();
        assert_eq!(f.number, "RR123456785PT");
        let f = t
            .find("https://www.ups.com/track?tracknum=1Z999AA10123456784")
            .await
            .unwrap();
        assert_eq!(
            (f.number.as_str(), f.carrier.unwrap().name.as_str()),
            ("1Z999AA10123456784", "UPS")
        );
        assert!(matches!(
            t.find("see you at eight").await,
            Err(TrackError::NoNumber)
        ));
        let number = std::env::var("NUO_PARCEL").unwrap_or("RR123456785PT".into());
        let f = t.find(&number).await.unwrap();
        let p = ParcelInput {
            number: f.number,
            carrier: f.carrier.as_ref().map(|c| c.id.clone()),
            carrier_name: f.carrier.map(|c| c.name),
            url: f.url,
            ..Default::default()
        };
        let a = t
            .look(&p, &State::default(), chrono::Utc::now().timestamp_millis())
            .await;
        println!("{p:#?}\n{a:#?}");
    }
}
