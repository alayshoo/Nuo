//! Calendar reminders, pushed to the phone (see `push`) when they fall due.
//!
//! Events and tasks carry reminders: minutes before they start. The
//! background loop looks, each tick, for reminders whose time has just come
//! (within [`LATE_MS`]: a server down for longer skips them rather than
//! sending stale ones), queues each once (an occurrence of a repeating event
//! has its own), and pushes them in the phone's Calendar channel. Done tasks
//! and hidden calendars stay quiet. Tapping one opens that day.

use chrono::{Duration, NaiveDateTime, TimeZone};
use rusqlite::{Connection, params};

use crate::{
    calendar::{self, CalendarError, parse_day, parse_local},
    push::{Key, MAX_ATTEMPTS, Outgoing},
};

/// Kept with the notifications and phones, in the chat vault.
pub const MIGRATION: &str = "
-- AUTOINCREMENT: an id is a push's tag on the phone, so it's never reused.
CREATE TABLE calendar_reminders (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    event_id INTEGER NOT NULL,
    occurrence TEXT NOT NULL,   -- the occurrence's start, as the event has it
    minutes INTEGER NOT NULL,   -- how long before it
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    day TEXT NOT NULL,          -- YYYY-MM-DD in the user's time zone: what a tap opens
    fire_at INTEGER NOT NULL,   -- ms
    created_at INTEGER NOT NULL,
    pushed_at INTEGER,
    push_attempts INTEGER NOT NULL DEFAULT 0,
    push_next_at INTEGER,
    UNIQUE (event_id, occurrence, minutes)
);
CREATE TABLE calendar_reminder_deliveries (
    reminder_id INTEGER NOT NULL REFERENCES calendar_reminders(id) ON DELETE CASCADE,
    token TEXT NOT NULL,
    PRIMARY KEY (reminder_id, token)
);
";

/// The event's colour, to show the reminder in; none on those queued before.
pub const TINT_MIGRATION: &str = "ALTER TABLE calendar_reminders ADD COLUMN tint TEXT";

/// A reminder found this late is still sent (the server was busy or briefly
/// down); later than this, it's skipped.
pub const LATE_MS: i64 = 15 * 60_000;
/// Pushed this long after its time at most, retries included.
pub const PUSH_WITHIN_MS: i64 = 30 * 60_000;
/// Sent reminders are kept this long, so one isn't queued twice, then dropped.
const KEEP_MS: i64 = 2 * 24 * 3_600_000;
/// The furthest ahead a reminder can be (see `calendar::check`), in days.
const AHEAD_DAYS: i64 = 41;

/// A reminder whose time has come.
#[derive(Debug, Clone, PartialEq)]
pub struct Due {
    pub event_id: i64,
    pub occurrence: String,
    pub minutes: i64,
    pub title: String,
    pub body: String,
    pub day: String,
    /// The event's colour: its own, or its calendar's.
    pub tint: String,
    pub fire_at: i64,
}

/// Reminders due in `(now - LATE_MS, now]`, from the calendar vault; `home`
/// is the user's time zone.
pub fn due(cal: &Connection, home: chrono_tz::Tz, now: i64) -> Result<Vec<Due>, CalendarError> {
    let Some(now_utc) = chrono::DateTime::from_timestamp_millis(now) else {
        return Ok(Vec::new());
    };
    let here = now_utc.with_timezone(&home).naive_local();
    // Hidden calendars stay quiet, and aren't read at all.
    let tints: std::collections::HashMap<i64, String> = cal
        .prepare_cached("SELECT id, tint FROM calendars WHERE hidden = 0")?
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<Result<_, _>>()?;
    let shown: Vec<i64> = tints.keys().copied().collect();
    if shown.is_empty() {
        return Ok(Vec::new());
    }
    let occurrences = calendar::occurrences_with_reminders(
        cal,
        here.date() - Duration::days(1),
        here.date() + Duration::days(AHEAD_DAYS),
        home,
        &shown,
    )?;
    let mut out = Vec::new();
    for o in occurrences {
        if o.reminders.is_empty() || (o.task && o.done) {
            continue;
        }
        let Some(calendars) = tints.get(&o.calendar) else {
            continue;
        };
        let span = if o.all_day {
            parse_day(&o.start).map(|d| (calendar::recur::midnight(d), None))
        } else {
            parse_local(&o.start)
                .zip(parse_local(&o.end))
                .map(|(a, b)| {
                    (
                        calendar::at_home(a, o.zone.as_deref(), home),
                        Some(calendar::at_home(b, o.zone.as_deref(), home)),
                    )
                })
        };
        let Some((start, end)) = span else { continue };
        // Counted back in real time: a change of clocks between, here or there, doesn't move it.
        let Some(starts_at) = starts_at(&o.start, o.all_day, o.zone.as_deref(), home) else {
            continue;
        };
        for &m in &o.reminders {
            let fire_at = starts_at - m * 60_000;
            if fire_at <= now - LATE_MS || fire_at > now {
                continue;
            }
            out.push(Due {
                event_id: o.id,
                occurrence: o.start.clone(),
                minutes: m,
                title: o.title.clone(),
                body: body(
                    lead(m, fire_at, starts_at, now),
                    o.task,
                    start,
                    end,
                    here,
                    o.place.as_deref(),
                ),
                day: calendar::fmt_day(start.date()),
                tint: o.tint.clone().unwrap_or_else(|| calendars.clone()),
                fire_at,
            });
        }
    }
    Ok(out)
}

/// How long before the start the reminder says it is: its own minutes, or,
/// sent late (the server was busy, or the event was just added), the time
/// actually left.
fn lead(minutes: i64, fire_at: i64, starts_at: i64, now: i64) -> i64 {
    if now - fire_at <= 60_000 {
        return minutes;
    }
    ((starts_at - now) as f64 / 60_000.0).round().max(0.0) as i64
}

/// An event's start as an instant: in its own zone, the user's if it has none;
/// an all-day one's midnight is always the user's.
fn starts_at(start: &str, all_day: bool, zone: Option<&str>, home: chrono_tz::Tz) -> Option<i64> {
    if all_day {
        return millis(home, calendar::recur::midnight(parse_day(start)?));
    }
    let own = zone.and_then(|z| z.parse().ok()).unwrap_or(home);
    millis(own, parse_local(start)?)
}

/// Whether an event has reminders and the time of every one has passed, so none
/// would come: of a repeating one, those of every occurrence.
pub fn all_past(e: &calendar::EventInput, home: chrono_tz::Tz, now: i64) -> bool {
    let Some(last) = e.reminders.iter().min() else {
        return false;
    };
    // Before something still to come, one a little late is sent all the same, saying
    // how long is left: with time for the turn that sets it to end.
    let passed = |start: &str| {
        starts_at(start, e.all_day, e.zone.as_deref(), home).is_some_and(|s| {
            let late = if s > now {
                LATE_MS - 2 * 60_000
            } else {
                60_000
            };
            s - last * 60_000 < now - late
        })
    };
    if !passed(&e.start) {
        return false;
    }
    let Some(rule) = &e.rule else { return true };
    // Only one that ends can have no more.
    if rule.count.is_none() && rule.until.is_none() {
        return false;
    }
    let first = parse_day(&e.start)
        .map(calendar::recur::midnight)
        .or_else(|| parse_local(&e.start));
    let Some((first, here)) = first.zip(chrono::DateTime::from_timestamp_millis(now)) else {
        return false;
    };
    // A day before now, whatever the zone, to long after any end.
    let (from, mut budget) = (here.naive_utc() - Duration::days(2), usize::MAX);
    let to = from + Duration::days(366 * 200);
    rule.starts(first, from, to, &|_| false, &mut budget)
        .iter()
        .all(|t| {
            passed(&if e.all_day {
                calendar::fmt_day(t.date())
            } else {
                calendar::fmt_local(*t)
            })
        })
}

/// A local time in `home`, in ms; one skipped by a change of clocks is read an hour on.
fn millis(home: chrono_tz::Tz, t: NaiveDateTime) -> Option<i64> {
    home.from_local_datetime(&t)
        .earliest()
        .or_else(|| {
            home.from_local_datetime(&(t + Duration::hours(1)))
                .earliest()
        })
        .map(|d| d.timestamp_millis())
}

/// "In 30 minutes · 14:00–15:00 · Café" and the like.
fn body(
    minutes: i64,
    task: bool,
    start: NaiveDateTime,
    end: Option<NaiveDateTime>,
    now: NaiveDateTime,
    place: Option<&str>,
) -> String {
    let when = match minutes {
        0 if end.is_none() => "Today".to_string(),
        0 => "Now".to_string(),
        m => format!("In {}", span(m)),
    };
    let mut time = match end {
        None => "All day".to_string(),
        Some(_) if task => format!("Due {}", start.format("%-H:%M")),
        Some(e) if e > start => format!("{}–{}", start.format("%-H:%M"), e.format("%-H:%M")),
        Some(_) => start.format("%-H:%M").to_string(),
    };
    if start.date() != now.date() {
        time = format!("{}, {time}", start.format("%a %-d %b"));
    }
    let mut parts = vec![when, time];
    if let Some(p) = place.map(str::trim).filter(|p| !p.is_empty()) {
        parts.push(p.to_string());
    }
    parts.join(" · ")
}

/// 90 → "1 hour 30 minutes".
fn span(minutes: i64) -> String {
    let unit = |n: i64, one: &str| {
        if n == 1 {
            format!("1 {one}")
        } else {
            format!("{n} {one}s")
        }
    };
    let (d, h, m) = (minutes / 1440, minutes % 1440 / 60, minutes % 60);
    let mut parts = Vec::new();
    if d > 0 {
        parts.push(unit(d, "day"));
    }
    if h > 0 {
        parts.push(unit(h, "hour"));
    }
    if m > 0 {
        parts.push(unit(m, "minute"));
    }
    parts.join(" ")
}

/// Queue what's due, each reminder once; drop those long past. Returns how
/// many were new.
pub fn queue(chat: &Connection, due: &[Due], now: i64) -> rusqlite::Result<usize> {
    let tx = chat.unchecked_transaction()?;
    let mut added = 0;
    for d in due {
        added += tx.execute(
            "INSERT OR IGNORE INTO calendar_reminders
                (event_id, occurrence, minutes, title, body, day, tint, fire_at, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
            params![
                d.event_id,
                d.occurrence,
                d.minutes,
                d.title,
                d.body,
                d.day,
                d.tint,
                d.fire_at,
                now
            ],
        )?;
    }
    tx.execute(
        "DELETE FROM calendar_reminders WHERE fire_at < ?1",
        [now - KEEP_MS],
    )?;
    tx.commit()?;
    Ok(added)
}

/// Reminders still to push: not pushed, tried fewer than [`MAX_ATTEMPTS`]
/// times, due within [`PUSH_WITHIN_MS`].
pub fn pending(chat: &Connection, now: i64) -> rusqlite::Result<Vec<Outgoing>> {
    chat.prepare(
        "SELECT id, event_id, title, body, day, tint FROM calendar_reminders
         WHERE pushed_at IS NULL AND push_attempts < ?1 AND fire_at > ?2
           AND (push_next_at IS NULL OR push_next_at <= ?3)
         ORDER BY fire_at, id",
    )?
    .query_map(params![MAX_ATTEMPTS, now - PUSH_WITHIN_MS, now], |r| {
        let id: i64 = r.get(0)?;
        let event: i64 = r.get(1)?;
        let mut data = vec![
            ("reminder_id", id.to_string()),
            ("event_id", event.to_string()),
            ("calendar_day", r.get(4)?),
        ];
        if let Some(tint) = r.get::<_, Option<String>>(5)? {
            data.push(("tint", tint));
        }
        Ok(Outgoing {
            key: Key::calendar(id),
            title: r.get(2)?,
            body: r.get(3)?,
            data,
        })
    })?
    .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::calendar::EventInput;

    const T0: &str = "2026-03-10T14:00";

    fn vaults() -> (Connection, Connection) {
        let cal = Connection::open_in_memory().unwrap();
        for m in calendar::MIGRATIONS {
            cal.execute_batch(m).unwrap();
        }
        let chat = Connection::open_in_memory().unwrap();
        chat.execute_batch(MIGRATION).unwrap();
        chat.execute_batch(TINT_MIGRATION).unwrap();
        (cal, chat)
    }

    fn at(home: chrono_tz::Tz, local: &str) -> i64 {
        millis(home, parse_local(local).unwrap()).unwrap()
    }

    fn event(cal: &Connection, i: EventInput) -> i64 {
        calendar::create_event(cal, i, 0).unwrap().id
    }

    #[test]
    fn one_occurrence_ticked_off_leaves_the_others_reminding() {
        let (cal, _) = vaults();
        let home = chrono_tz::Europe::Lisbon;
        let id = event(
            &cal,
            EventInput {
                calendar: 1,
                title: "Bins".into(),
                start: T0.into(),
                task: true,
                reminders: vec![0],
                rule: Some(serde_json::from_str(r#"{"freq": "weekly"}"#).unwrap()),
                ..Default::default()
            },
        );
        let tick = serde_json::from_value(
            serde_json::json!({"done": true, "occurrences": ["2026-03-17T14:00"]}),
        )
        .unwrap();
        calendar::change_event(&cal, id, tick, 1).unwrap();
        let on = |t| due(&cal, home, at(home, t)).unwrap().len();
        assert_eq!(on("2026-03-10T14:00"), 1);
        assert_eq!(on("2026-03-17T14:00"), 0, "ticked off ahead");
        assert_eq!(on("2026-03-24T14:00"), 1);
    }

    #[test]
    fn reminders_all_past_are_told_apart() {
        let home = chrono_tz::Europe::Lisbon;
        let e = |reminders: Vec<i64>| EventInput {
            calendar: 1,
            title: "Call".into(),
            start: T0.into(),
            reminders,
            ..Default::default()
        };
        let now = at(home, "2026-03-10T13:45");
        assert!(!all_past(&e(vec![]), home, now), "none to miss");
        assert!(!all_past(&e(vec![0]), home, now));
        assert!(all_past(&e(vec![30]), home, now));
        assert!(
            !all_past(&e(vec![25]), home, now),
            "a little late, still sent"
        );
        assert!(!all_past(&e(vec![0, 30]), home, now), "one still comes");
        let tokyo = EventInput {
            zone: Some("Asia/Tokyo".into()),
            ..e(vec![0])
        };
        assert!(all_past(&tokyo, home, now));
        let weekly = EventInput {
            rule: Some(serde_json::from_str(r#"{"freq": "weekly"}"#).unwrap()),
            ..e(vec![30])
        };
        assert!(!all_past(&weekly, home, now));
        let ends = |rule: &str| EventInput {
            rule: Some(serde_json::from_str(rule).unwrap()),
            ..weekly.clone()
        };
        assert!(all_past(
            &ends(r#"{"freq": "daily", "count": 1}"#),
            home,
            now
        ));
        assert!(!all_past(
            &ends(r#"{"freq": "daily", "count": 2}"#),
            home,
            now
        ));
        let today = EventInput {
            start: "2026-03-10".into(),
            all_day: true,
            ..e(vec![0])
        };
        assert!(all_past(&today, home, now), "midnight has gone");
    }

    #[test]
    fn a_reminder_falls_due_once_at_its_time() {
        let (cal, chat) = vaults();
        let home = chrono_tz::Europe::Lisbon;
        let id = event(
            &cal,
            EventInput {
                calendar: 1,
                title: "Dentist".into(),
                start: T0.into(),
                end: Some("2026-03-10T15:00".into()),
                place: Some("Rua Augusta".into()),
                reminders: vec![30, 0],
                ..Default::default()
            },
        );
        let early = at(home, "2026-03-10T13:29");
        assert!(due(&cal, home, early).unwrap().is_empty(), "not yet");
        let now = at(home, "2026-03-10T13:31");
        let d = due(&cal, home, now).unwrap();
        assert_eq!(d.len(), 1);
        assert_eq!(d[0].event_id, id);
        assert_eq!(d[0].title, "Dentist");
        assert_eq!(d[0].body, "In 30 minutes · 14:00–15:00 · Rua Augusta");
        assert_eq!(d[0].day, "2026-03-10");
        assert_eq!(queue(&chat, &d, now).unwrap(), 1);
        assert_eq!(queue(&chat, &d, now).unwrap(), 0, "queued once");
        let p = pending(&chat, now).unwrap();
        assert_eq!(p.len(), 1);
        assert_eq!(p[0].key.queue, crate::push::Queue::Calendar);
        assert!(p[0].data.contains(&("calendar_day", "2026-03-10".into())));
        let calendars: String = cal
            .query_row("SELECT tint FROM calendars WHERE id = 1", [], |r| r.get(0))
            .unwrap();
        assert!(
            p[0].data.contains(&("tint", calendars)),
            "with no colour of its own, its calendar's"
        );
        let behind = due(&cal, home, at(home, "2026-03-10T13:40")).unwrap();
        assert_eq!(
            behind[0].body, "In 20 minutes · 14:00–15:00 · Rua Augusta",
            "the time actually left"
        );
        let late = at(home, "2026-03-10T13:50");
        assert!(
            due(&cal, home, late).unwrap().is_empty(),
            "too late to send"
        );
        assert_eq!(
            due(&cal, home, at(home, T0)).unwrap()[0].body,
            "Now · 14:00–15:00 · Rua Augusta"
        );
    }

    #[test]
    fn repeating_events_remind_each_time_and_quiet_ones_dont() {
        let (cal, chat) = vaults();
        let home = chrono_tz::Europe::Lisbon;
        let rule: calendar::recur::Rule =
            serde_json::from_value(serde_json::json!({"freq": "daily"})).unwrap();
        event(
            &cal,
            EventInput {
                calendar: 1,
                title: "Stand-up".into(),
                start: "2026-03-01T09:00".into(),
                reminders: vec![10],
                rule: Some(rule),
                ..Default::default()
            },
        );
        event(
            &cal,
            EventInput {
                calendar: 1,
                title: "Done already".into(),
                start: "2026-03-10T09:00".into(),
                task: true,
                done: true,
                reminders: vec![10],
                ..Default::default()
            },
        );
        for day in ["2026-03-10", "2026-03-11"] {
            let now = at(home, &format!("{day}T08:51"));
            let d = due(&cal, home, now).unwrap();
            assert_eq!(d.len(), 1, "the done task stays quiet");
            assert_eq!(d[0].occurrence, format!("{day}T09:00"));
            assert_eq!(queue(&chat, &d, now).unwrap(), 1, "each day's is its own");
        }
        // Hidden: quiet.
        cal.execute("UPDATE calendars SET hidden = 1", []).unwrap();
        assert!(
            due(&cal, home, at(home, "2026-03-12T08:51"))
                .unwrap()
                .is_empty()
        );
    }

    #[test]
    fn days_ahead_all_day_and_times_elsewhere() {
        let (cal, _) = vaults();
        let home = chrono_tz::Europe::Lisbon;
        event(
            &cal,
            EventInput {
                calendar: 1,
                title: "Flight".into(),
                start: "2026-03-12T10:00".into(),
                end: Some("2026-03-12T12:00".into()),
                zone: Some("Europe/Berlin".into()),
                reminders: vec![2 * 1440 + 90],
                ..Default::default()
            },
        );
        event(
            &cal,
            EventInput {
                calendar: 1,
                title: "Birthday".into(),
                all_day: true,
                start: "2026-03-11".into(),
                reminders: vec![15 * 60],
                ..Default::default()
            },
        );
        // 10:00 in Berlin is 09:00 in Lisbon; two days and 90 minutes before.
        let d = due(&cal, home, at(home, "2026-03-10T07:30")).unwrap();
        assert_eq!(d.len(), 1);
        assert_eq!(
            d[0].body,
            "In 2 days 1 hour 30 minutes · Thu 12 Mar, 9:00–11:00"
        );
        assert_eq!(d[0].day, "2026-03-12");
        // An all-day event's reminder counts back from its midnight: 9:00 the day before.
        let d = due(&cal, home, at(home, "2026-03-10T09:00")).unwrap();
        assert_eq!(d.len(), 1);
        assert_eq!(d[0].body, "In 15 hours · Wed 11 Mar, All day");
    }

    #[test]
    fn a_change_of_clocks_between_doesnt_move_a_reminder() {
        let (cal, _) = vaults();
        let home = chrono_tz::Europe::Lisbon;
        // Clocks go from 01:00 to 02:00 on 29 March: two hours before 03:30
        // is 00:30, not the 01:30 that doesn't exist.
        event(
            &cal,
            EventInput {
                calendar: 1,
                title: "Early train".into(),
                start: "2026-03-29T03:30".into(),
                reminders: vec![120],
                ..Default::default()
            },
        );
        assert_eq!(
            due(&cal, home, at(home, "2026-03-29T00:31")).unwrap().len(),
            1
        );
        assert!(
            due(&cal, home, at(home, "2026-03-29T00:29"))
                .unwrap()
                .is_empty()
        );
    }

    #[test]
    fn retries_give_up_and_old_reminders_are_dropped() {
        let (_, chat) = vaults();
        let push_devices = "CREATE TABLE push_devices (token TEXT PRIMARY KEY, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)";
        chat.execute_batch(push_devices).unwrap();
        let d = Due {
            event_id: 1,
            occurrence: T0.into(),
            minutes: 0,
            title: "t".into(),
            body: "b".into(),
            day: "2026-03-10".into(),
            tint: "sky".into(),
            fire_at: 1_000,
        };
        queue(&chat, &[d], 1_000).unwrap();
        assert_eq!(pending(&chat, 1_000).unwrap().len(), 1);
        assert!(
            pending(&chat, 1_000 + PUSH_WITHIN_MS).unwrap().is_empty(),
            "too late"
        );
        queue(&chat, &[], 1_000 + KEEP_MS + 1).unwrap();
        let left: i64 = chat
            .query_row("SELECT COUNT(*) FROM calendar_reminders", [], |r| r.get(0))
            .unwrap();
        assert_eq!(left, 0);
    }
}
