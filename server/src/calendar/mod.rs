//! Calendars and their events, in the calendar vault.
//!
//! A calendar is Nuo's own (made in the app, or filled from an .ics file),
//! whose events the user and Nuo change, or a link's: an .ics address the
//! server fetches every hour (`links`), whose events are only read.
//!
//! An event keeps its times as the user wrote them: a day for an all-day
//! event (`2026-12-24`, the last day inclusive), a local time otherwise
//! (`2026-12-24T19:30`) in its own time zone, or in the user's when it has
//! none. Repeats are a rule (`recur`) expanded when events are read, minus
//! the occurrences skipped (`exdates`) or moved (a row that overrides one).
//! A task is an event that can be ticked off; its start is when it's due.

pub mod changes;
pub mod holidays;
pub mod ics;
pub mod links;
pub mod recur;

use std::collections::{HashMap, HashSet};
use std::sync::Arc;

use chrono::{Datelike, Duration, NaiveDate, NaiveDateTime, TimeZone, Timelike};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Deserializer, Serialize};

pub use recur::Rule;

/// Applied in order by the vault; never edit one that has shipped, add a new one.
pub const MIGRATIONS: &[&str] = &[
    "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    // AUTOINCREMENT: a record names the calendar its events were in, so ids are never reused.
    "CREATE TABLE calendars (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        name TEXT NOT NULL,
        tint TEXT NOT NULL,
        kind TEXT NOT NULL CHECK (kind IN ('own', 'link')),
        url TEXT,                   -- a link's address
        etag TEXT,                  -- what the address answered last, to ask whether it changed
        refreshed_at INTEGER,       -- ms: when a link was last fetched
        error TEXT,                 -- why the last fetch failed
        hidden INTEGER NOT NULL DEFAULT 0,
        position INTEGER NOT NULL DEFAULT 0,
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
    );
    -- AUTOINCREMENT: a record names the events it changed, so ids are never reused.
    CREATE TABLE events (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        calendar_id INTEGER NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
        uid TEXT NOT NULL,          -- the iCalendar UID: from the file or link, or made here
        title TEXT NOT NULL,
        all_day INTEGER NOT NULL,
        start TEXT NOT NULL,        -- YYYY-MM-DD, or YYYY-MM-DDTHH:MM in zone
        end TEXT NOT NULL,          -- the same form; an all-day event's last day
        zone TEXT,                  -- IANA; none: the user's own
        task INTEGER NOT NULL DEFAULT 0,
        done INTEGER NOT NULL DEFAULT 0,
        tint TEXT,                  -- none: the calendar's
        place TEXT,
        notes TEXT,
        reminders TEXT NOT NULL DEFAULT '[]',   -- JSON: minutes before
        rule TEXT,                  -- JSON: recur::Rule
        exdates TEXT NOT NULL DEFAULT '[]',     -- JSON: starts of skipped occurrences
        recurrence_of INTEGER REFERENCES events(id) ON DELETE CASCADE,
        recurrence_id TEXT,         -- the start of the occurrence this row replaces
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
    );
    CREATE INDEX events_calendar ON events(calendar_id);
    CREATE INDEX events_uid ON events(calendar_id, uid);
    CREATE INDEX events_start ON events(start);
    -- Changes Nuo proposed and the user approved, to undo them.
    CREATE TABLE records (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        proposal_id INTEGER,
        conversation_id INTEGER,
        summary TEXT NOT NULL,
        ops TEXT NOT NULL,          -- JSON: each event before and after
        created_at INTEGER NOT NULL,
        reverted_at INTEGER
    );
    CREATE INDEX records_proposal ON records(proposal_id)",
    // A calendar to start with, so the first event, the user's or Nuo's, has somewhere to go.
    // Records count from a billion, so their ids never meet the finance vault's: an app from
    // before calendars sends every undo there.
    "INSERT INTO calendars (name, tint, kind, position, created_at, updated_at)
        VALUES ('Personal', 'pink', 'own', 1, CAST(strftime('%s', 'now') AS INTEGER) * 1000, CAST(strftime('%s', 'now') AS INTEGER) * 1000);
    INSERT INTO sqlite_sequence (name, seq) VALUES ('records', 1000000000)",
    // An event's moved occurrences. Without it, removing or changing an event
    // reads every other one to find them, and so does its foreign key.
    "CREATE INDEX events_recurrence ON events (recurrence_of, recurrence_id)
        WHERE recurrence_of IS NOT NULL",
    // The app's own name for a calendar it made, so one asked for twice is made once (see `create_calendar_once`).
    "ALTER TABLE calendars ADD COLUMN key TEXT",
    // The user's notes, here so they can be linked to events (see `notepad`).
    crate::notepad::SCHEMA,
    // Links are read better than when these were last fetched: read every one again, changed or not.
    "UPDATE calendars SET etag = NULL WHERE kind = 'link'",
    // A repeating task is ticked off one occurrence at a time. One ticked before then was
    // done for good, silencing every later one: only its first occurrence stays ticked.
    "ALTER TABLE events ADD COLUMN done_on TEXT NOT NULL DEFAULT '[]';   -- JSON: starts of the ticked occurrences
    UPDATE events SET done = 0, done_on = json_array(start) WHERE done = 1 AND rule IS NOT NULL",
    // Where a merged calendar's events went: what still names it (a change made on a phone
    // that was away, Nuo's proposals and their undoing) goes there too.
    "CREATE TABLE merged (
        id INTEGER PRIMARY KEY,     -- the calendar that's gone; ids are never reused
        into_id INTEGER NOT NULL REFERENCES calendars(id) ON DELETE CASCADE
    );
    CREATE INDEX merged_into ON merged (into_id)",
    // The parcels linked to notes (see `parcels`).
    crate::parcels::SCHEMA,
];

/// The colours an event or calendar can be, as the app names them.
pub const TINTS: &[&str] = &[
    "pink", "teal", "lavender", "sage", "amber", "sky", "coral", "stone",
];

pub const MAX_NAME_CHARS: usize = 60;
pub const MAX_TITLE_CHARS: usize = 300;
pub const MAX_PLACE_CHARS: usize = 300;
pub const MAX_NOTES_CHARS: usize = 8_000;
pub const MAX_REMINDERS: usize = 10;
/// Events read at once, however long the range.
pub const MAX_OCCURRENCES: usize = 10_000;
/// Work done on one calendar's repeats in one read (see [`Rule::starts`]). Real calendars need far
/// fewer; without it, a link full of rules that began centuries ago would hold
/// the vault for minutes on every read.
const MAX_STEPS_PER_CALENDAR: usize = 2_000_000;

#[derive(Debug, thiserror::Error)]
pub enum CalendarError {
    #[error("{0}")]
    Invalid(String),
    #[error("not found")]
    NotFound,
    /// The calendar is a link's: its events change where they come from.
    #[error("{0}")]
    ReadOnly(String),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

fn invalid(s: impl Into<String>) -> CalendarError {
    CalendarError::Invalid(s.into())
}

/// Years of four digits. The parser also takes `+262142`, so near the end of
/// what dates can hold that the next sum with one panics.
fn plain_year(d: NaiveDate) -> bool {
    (0..=9999).contains(&d.year())
}

/// A local time as stored: `2026-12-24T19:30`, seconds allowed.
pub fn parse_local(s: &str) -> Option<NaiveDateTime> {
    plain_local(s).or_else(|| {
        NaiveDateTime::parse_from_str(s, "%Y-%m-%dT%H:%M")
            .or_else(|_| NaiveDateTime::parse_from_str(s, "%Y-%m-%dT%H:%M:%S"))
            .ok()
            .filter(|t| plain_year(t.date()))
    })
}

pub fn parse_day(s: &str) -> Option<NaiveDate> {
    plain_day(s.as_bytes()).or_else(|| {
        NaiveDate::parse_from_str(s, "%Y-%m-%d")
            .ok()
            .filter(|d| plain_year(*d) && d.format("%Y-%m-%d").to_string() == s)
    })
}

// Reading a range of days parses and writes thousands of these, which
// chrono's formats are slow at: the form they are stored in is read and
// written directly, and anything else left to chrono.

/// `2026-12-24`, exactly.
pub(crate) fn plain_day(s: &[u8]) -> Option<NaiveDate> {
    let &[y1, y2, y3, y4, b'-', m1, m2, b'-', d1, d2] = s else {
        return None;
    };
    let year = two(y1, y2)? * 100 + two(y3, y4)?;
    NaiveDate::from_ymd_opt(year as i32, two(m1, m2)?, two(d1, d2)?)
}

/// `2026-12-24T19:30`, exactly.
fn plain_local(s: &str) -> Option<NaiveDateTime> {
    let (day, time) = s.as_bytes().split_at_checked(10)?;
    let &[b'T', h1, h2, b':', m1, m2] = time else {
        return None;
    };
    plain_day(day)?.and_hms_opt(two(h1, h2)?, two(m1, m2)?, 0)
}

fn two(a: u8, b: u8) -> Option<u32> {
    (a.is_ascii_digit() && b.is_ascii_digit())
        .then(|| u32::from(a - b'0') * 10 + u32::from(b - b'0'))
}

fn push_two(out: &mut String, n: u32) {
    out.push(char::from(b'0' + (n / 10) as u8));
    out.push(char::from(b'0' + (n % 10) as u8));
}

pub fn fmt_local(t: NaiveDateTime) -> String {
    let mut out = fmt_day(t.date());
    out.push('T');
    push_two(&mut out, t.hour());
    out.push(':');
    push_two(&mut out, t.minute());
    out
}

pub fn fmt_day(d: NaiveDate) -> String {
    let Some(year) = u32::try_from(d.year()).ok().filter(|y| *y <= 9999) else {
        return d.format("%Y-%m-%d").to_string();
    };
    let mut out = String::with_capacity(16);
    push_two(&mut out, year / 100);
    push_two(&mut out, year % 100);
    out.push('-');
    push_two(&mut out, d.month());
    out.push('-');
    push_two(&mut out, d.day());
    out
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Calendar {
    pub id: i64,
    pub name: String,
    pub tint: String,
    /// `own` or `link`.
    pub kind: String,
    pub url: Option<String>,
    pub refreshed_at: Option<i64>,
    pub error: Option<String>,
    pub hidden: bool,
    /// How many events it holds (a repeating one counts once).
    pub count: i64,
    pub read_only: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Event {
    pub id: i64,
    pub calendar: i64,
    pub uid: String,
    pub title: String,
    pub all_day: bool,
    pub start: String,
    pub end: String,
    pub zone: Option<String>,
    pub task: bool,
    /// Never on a repeating one: see `done_on`.
    pub done: bool,
    pub tint: Option<String>,
    pub place: Option<String>,
    pub notes: Option<String>,
    pub reminders: Vec<i64>,
    pub rule: Option<Rule>,
    /// The starts of a repeating task's occurrences that are ticked off, in order.
    #[serde(default)]
    pub done_on: Vec<String>,
    #[serde(default)]
    pub exdates: Vec<String>,
    #[serde(default)]
    pub recurrence_of: Option<i64>,
    #[serde(default)]
    pub recurrence_id: Option<String>,
    pub updated_at: i64,
}

impl Event {
    /// A repeating task done as a whole (a record or a file from before
    /// occurrences had ticks of their own): only its first occurrence is.
    pub(crate) fn settled(mut self) -> Event {
        if self.rule.is_some() && self.done {
            self.done = false;
            if !self.done_on.contains(&self.start) {
                self.done_on.push(self.start.clone());
                self.done_on.sort_unstable();
            }
        }
        self
    }

    /// `s`, a start, as it's stored, if an occurrence of this event starts then.
    fn occurrence_at(&self, s: &str) -> Option<String> {
        let read = |s: &str| {
            if self.all_day {
                parse_day(s).map(recur::midnight)
            } else {
                parse_local(s)
            }
        };
        let (rule, first, t) = (self.rule.as_ref()?, read(&self.start)?, read(s)?);
        let s = if self.all_day {
            fmt_day(t.date())
        } else {
            fmt_local(t)
        };
        let mut budget = MAX_STEPS_PER_CALENDAR;
        let there = rule.starts(first, t, t + Duration::minutes(1), &|_| false, &mut budget);
        (!there.is_empty() && !self.exdates.contains(&s)).then_some(s)
    }
}

/// What an event is made from, by the app, an import, or Nuo.
#[derive(Debug, Clone, Default, Deserialize, Serialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct EventInput {
    pub calendar: i64,
    pub title: String,
    #[serde(default)]
    pub all_day: bool,
    pub start: String,
    /// Left out: an hour after the start (a task: its start); an all-day event's start day.
    #[serde(default)]
    pub end: Option<String>,
    #[serde(default)]
    pub zone: Option<String>,
    #[serde(default)]
    pub task: bool,
    #[serde(default)]
    pub done: bool,
    #[serde(default)]
    pub tint: Option<String>,
    #[serde(default)]
    pub place: Option<String>,
    /// The event's description; Nuo's tools call it that, beside the user's notes.
    #[serde(default, alias = "description")]
    pub notes: Option<String>,
    #[serde(default)]
    pub reminders: Vec<i64>,
    #[serde(default)]
    pub rule: Option<Rule>,
    /// Worked out from a patch, never sent: see `Event::done_on`.
    #[serde(skip)]
    pub done_on: Vec<String>,
}

/// A change to an event: a field left out stays as it is; `null` clears it.
#[derive(Debug, Clone, Default, Deserialize, Serialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct EventPatch {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub calendar: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub all_day: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub start: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub end: Option<String>,
    #[serde(
        default,
        deserialize_with = "present",
        skip_serializing_if = "Option::is_none"
    )]
    pub zone: Option<Option<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub task: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub done: Option<bool>,
    /// The starts of a repeating task's occurrences that `done` is about.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub occurrences: Vec<String>,
    #[serde(
        default,
        deserialize_with = "present",
        skip_serializing_if = "Option::is_none"
    )]
    pub tint: Option<Option<String>>,
    #[serde(
        default,
        deserialize_with = "present",
        skip_serializing_if = "Option::is_none"
    )]
    pub place: Option<Option<String>>,
    #[serde(
        default,
        alias = "description",
        deserialize_with = "present",
        skip_serializing_if = "Option::is_none"
    )]
    pub notes: Option<Option<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reminders: Option<Vec<i64>>,
    #[serde(
        default,
        deserialize_with = "present",
        skip_serializing_if = "Option::is_none"
    )]
    pub rule: Option<Option<Rule>>,
}

/// Tells a field set to `null` (Some(None)) from one left out (None).
fn present<'de, T: Deserialize<'de>, D: Deserializer<'de>>(
    d: D,
) -> Result<Option<Option<T>>, D::Error> {
    Option::<T>::deserialize(d).map(Some)
}

impl EventPatch {
    pub fn is_empty(&self) -> bool {
        *self == EventPatch::default()
    }

    /// Whether what's ticked can be: a repeating task's `done` says which
    /// occurrences it's about, and each is one of them.
    pub fn check_ticks(&self, c: &Connection, e: &Event) -> Result<(), CalendarError> {
        let repeats = e.rule.is_some() && !matches!(self.rule, Some(None));
        if !self.task.unwrap_or(e.task) {
            if !self.occurrences.is_empty() {
                return Err(invalid(
                    "occurrences: this is an event, and only a task is ticked off",
                ));
            }
            return Ok(());
        }
        if !repeats {
            // Its only occurrence is its own.
            let same =
                |s: &str| s == e.start || parse_local(s).is_some_and(|t| fmt_local(t) == e.start);
            return match self.occurrences.iter().find(|s| !same(s)) {
                Some(s) => Err(invalid(format!(
                    "occurrences: {} doesn't repeat, and nothing of it starts at {s:?}",
                    e.title
                ))),
                None => Ok(()),
            };
        }
        if self.done.is_some() && self.occurrences.is_empty() {
            return Err(invalid(
                "done: a repeating task is ticked off one occurrence at a time: say which in \
                 occurrences, by their start",
            ));
        }
        if self.done.is_none() && !self.occurrences.is_empty() {
            return Err(invalid("occurrences: goes with done, true or false"));
        }
        for s in &self.occurrences {
            let Some(at) = e.occurrence_at(s) else {
                return Err(invalid(format!(
                    "occurrences: no occurrence of {} starts at {s:?}",
                    e.title
                )));
            };
            // One moved on its own has its own tick.
            let moved: Option<i64> = c
                .query_row(
                    "SELECT id FROM events WHERE recurrence_of = ?1 AND recurrence_id = ?2",
                    params![e.id, at],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(id) = moved {
                return Err(invalid(format!(
                    "occurrences: the one at {s} was moved on its own: tick off event {id} instead, \
                     with done alone"
                )));
            }
        }
        Ok(())
    }

    /// The occurrences ticked off once the patch is made, by their starts as they are before it.
    fn ticked(&self, e: &Event) -> Vec<String> {
        let mut on = e.done_on.clone();
        if let Some(done) = self.done {
            for s in self.occurrences.iter().filter_map(|s| e.occurrence_at(s)) {
                on.retain(|o| *o != s);
                if done {
                    on.push(s);
                }
            }
            on.sort_unstable();
        }
        on
    }

    /// The event as it would be with the patch, as input for checking.
    pub fn onto(&self, e: &Event) -> EventInput {
        let all_day = self.all_day.unwrap_or(e.all_day);
        let switched = all_day != e.all_day;
        let start = self
            .start
            .clone()
            .unwrap_or_else(|| reshape(&e.start, all_day, switched, true));
        // The ticks move with the series, as its skipped days do, but never past the last
        // day ticked: one still to come would then count as done, and never remind.
        let ticked = self.ticked(e);
        let day = |s: &str| s.get(..10).unwrap_or(s).to_string();
        let last = ticked.iter().map(|s| day(s)).max().unwrap_or_default();
        let done_on = if matches!(self.rule, Some(None)) && self.done == Some(false) {
            Vec::new()
        } else {
            ticked
                .iter()
                .map(|s| shifted(s, &e.start, &start))
                .filter(|s| day(s) <= last)
                .collect()
        };
        EventInput {
            calendar: self.calendar.unwrap_or(e.calendar),
            title: self.title.clone().unwrap_or_else(|| e.title.clone()),
            all_day,
            start,
            done_on,
            // A new start without an end keeps the length.
            end: match (&self.end, &self.start) {
                (Some(end), _) => Some(end.clone()),
                (None, Some(start)) if !switched => keep_length(e, start),
                (None, Some(start)) => keep_days(e, start, all_day),
                // One at midnight with no length still has its own day.
                _ => Some(
                    reshape(&e.end, all_day, switched, false)
                        .max(reshape(&e.start, all_day, switched, true)),
                ),
            },
            // An all-day event has no zone.
            zone: match &self.zone {
                Some(zone) => zone.clone(),
                None if all_day => None,
                None => e.zone.clone(),
            },
            task: self.task.unwrap_or(e.task),
            // A repeating one's is in `done_on`, unless it stops repeating.
            done: match (&e.rule, &self.rule) {
                (Some(_), None | Some(Some(_))) => false,
                _ => self.done.unwrap_or(e.done),
            },
            tint: self.tint.clone().unwrap_or_else(|| e.tint.clone()),
            place: self.place.clone().unwrap_or_else(|| e.place.clone()),
            notes: self.notes.clone().unwrap_or_else(|| e.notes.clone()),
            reminders: self
                .reminders
                .clone()
                .unwrap_or_else(|| e.reminders.clone()),
            rule: self.rule.clone().unwrap_or_else(|| e.rule.clone()),
        }
    }
}

/// A stored start or end in the other form when an event turns all-day or timed.
fn reshape(s: &str, all_day: bool, switched: bool, start: bool) -> String {
    if !switched {
        return s.to_string();
    }
    if all_day {
        // An end at midnight is the end of the day before.
        match parse_local(s) {
            Some(t) if !start && t.time() == chrono::NaiveTime::MIN => {
                fmt_day(t.date() - Duration::days(1))
            }
            _ => s.get(..10).unwrap_or(s).to_string(),
        }
    } else {
        format!("{s}T{}", if start { "09:00" } else { "10:00" })
    }
}

fn keep_length(e: &Event, start: &str) -> Option<String> {
    if e.all_day {
        let (a, b, s) = (parse_day(&e.start)?, parse_day(&e.end)?, parse_day(start)?);
        Some(fmt_day(s + (b - a)))
    } else {
        let (a, b, s) = (
            parse_local(&e.start)?,
            parse_local(&e.end)?,
            parse_local(start)?,
        );
        Some(fmt_local(s + (b - a)))
    }
}

/// The end of an event turned all-day or timed at a new `start`: as many days
/// as it had. None: as long as a new event.
fn keep_days(e: &Event, start: &str, all_day: bool) -> Option<String> {
    let first = parse_day(&reshape(&e.start, true, !e.all_day, true))?;
    let last = parse_day(&reshape(&e.end, true, !e.all_day, false))?;
    let days = (last - first).max(Duration::zero());
    if all_day {
        Some(fmt_day(parse_day(start)? + days))
    } else if days.is_zero() {
        None
    } else {
        Some(fmt_local(parse_local(start)? + days + Duration::hours(1)))
    }
}

fn clean(s: Option<String>, max: usize, what: &str) -> Result<Option<String>, CalendarError> {
    let s = s.map(|s| s.trim().to_string()).filter(|s| !s.is_empty());
    if s.as_ref().is_some_and(|s| s.chars().count() > max) {
        return Err(invalid(format!("{what}: up to {max} characters")));
    }
    Ok(s)
}

/// A calendar's colour: a country's holidays have their own, which nothing else can be.
fn check_calendar_tint(t: &str, url: Option<&str>) -> Result<(), CalendarError> {
    match (url.and_then(holidays::country), t == holidays::TINT) {
        (Some(_), true) => Ok(()),
        (Some(_), false) => Err(invalid(format!(
            "a holiday calendar's tint is {:?}",
            holidays::TINT
        ))),
        (None, _) => check_tint(t),
    }
}

pub fn check_tint(t: &str) -> Result<(), CalendarError> {
    if TINTS.contains(&t) {
        Ok(())
    } else {
        Err(invalid(format!("tint {t:?}: one of {}", TINTS.join(", "))))
    }
}

pub fn check_zone(z: &str) -> Result<(), CalendarError> {
    z.parse::<chrono_tz::Tz>().map(|_| ()).map_err(|_| {
        invalid(format!(
            "zone {z:?}: an IANA time zone, such as Europe/Lisbon"
        ))
    })
}

/// Checked and tidied: what's stored.
#[derive(Debug, Clone, PartialEq)]
pub struct Checked {
    pub calendar: i64,
    pub title: String,
    pub all_day: bool,
    pub start: String,
    pub end: String,
    pub zone: Option<String>,
    pub task: bool,
    pub done: bool,
    pub done_on: Vec<String>,
    pub tint: Option<String>,
    pub place: Option<String>,
    pub notes: Option<String>,
    pub reminders: Vec<i64>,
    pub rule: Option<Rule>,
}

pub fn check(i: EventInput) -> Result<Checked, CalendarError> {
    let title = clean(Some(i.title), MAX_TITLE_CHARS, "title")?
        .ok_or_else(|| invalid("title: required"))?;
    let (start, end) = if i.all_day {
        let s = parse_day(&i.start).ok_or_else(|| {
            invalid(format!(
                "start {:?}: YYYY-MM-DD for an all-day event",
                i.start
            ))
        })?;
        let e = match &i.end {
            Some(e) => parse_day(e)
                .ok_or_else(|| invalid(format!("end {e:?}: YYYY-MM-DD, the last day")))?,
            None => s,
        };
        if e < s {
            return Err(invalid("end: on or after the start"));
        }
        if (e - s).num_days() > 366 * 5 {
            return Err(invalid("an all-day event lasts up to five years"));
        }
        (fmt_day(s), fmt_day(e))
    } else {
        let s = parse_local(&i.start)
            .ok_or_else(|| invalid(format!("start {:?}: YYYY-MM-DDTHH:MM", i.start)))?;
        let e = match &i.end {
            Some(e) => {
                parse_local(e).ok_or_else(|| invalid(format!("end {e:?}: YYYY-MM-DDTHH:MM")))?
            }
            None if i.task => s,
            None => s + Duration::hours(1),
        };
        if e < s {
            return Err(invalid("end: on or after the start"));
        }
        if (e - s).num_days() > 366 {
            return Err(invalid("an event lasts up to a year"));
        }
        (fmt_local(s), fmt_local(e))
    };
    let zone = clean(i.zone, 64, "zone")?;
    if let Some(z) = &zone {
        if i.all_day {
            return Err(invalid("zone: an all-day event has none"));
        }
        check_zone(z)?;
    }
    if let Some(t) = &i.tint {
        check_tint(t)?;
    }
    if i.reminders.len() > MAX_REMINDERS
        || i.reminders.iter().any(|m| !(0..=40 * 24 * 60).contains(m))
    {
        return Err(invalid(format!(
            "reminders: up to {MAX_REMINDERS}, each 0 to 57600 minutes before"
        )));
    }
    let mut reminders = i.reminders;
    reminders.sort_unstable();
    reminders.dedup();
    if let Some(r) = &i.rule {
        r.check().map_err(|e| invalid(format!("rule: {e}")))?;
    }
    // A repeating task has a tick for each occurrence, one that doesn't has its own.
    let (done, done_on) = match (i.task, &i.rule) {
        (false, _) => (false, Vec::new()),
        (true, None) => (i.done || i.done_on.contains(&start), Vec::new()),
        (true, Some(_)) => {
            let mut on = i.done_on;
            if i.done && !on.contains(&start) {
                on.push(start.clone());
                on.sort_unstable();
            }
            (false, on)
        }
    };
    Ok(Checked {
        calendar: i.calendar,
        title,
        all_day: i.all_day,
        start,
        end,
        zone,
        task: i.task,
        done,
        done_on,
        tint: i.tint,
        place: clean(i.place, MAX_PLACE_CHARS, "place")?,
        notes: clean(i.notes, MAX_NOTES_CHARS, "notes")?,
        reminders,
        rule: i.rule,
    })
}

// --- Calendars --------------------------------------------------------------

const CAL_SELECT: &str =
    "SELECT c.id, c.name, c.tint, c.kind, c.url, c.refreshed_at, c.error, c.hidden,
        (SELECT COUNT(*) FROM events e WHERE e.calendar_id = c.id AND e.recurrence_of IS NULL)
     FROM calendars c";

fn cal_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Calendar> {
    let kind: String = r.get(3)?;
    Ok(Calendar {
        id: r.get(0)?,
        name: r.get(1)?,
        tint: r.get(2)?,
        read_only: kind == "link",
        kind,
        url: r.get(4)?,
        refreshed_at: r.get(5)?,
        error: r.get(6)?,
        hidden: r.get(7)?,
        count: r.get(8)?,
    })
}

pub fn calendars(c: &Connection) -> rusqlite::Result<Vec<Calendar>> {
    c.prepare(&format!(
        "{CAL_SELECT} ORDER BY c.kind = 'link', c.position, c.id"
    ))?
    .query_map([], cal_row)?
    .collect()
}

pub fn calendar(c: &Connection, id: i64) -> Result<Calendar, CalendarError> {
    c.query_row(&format!("{CAL_SELECT} WHERE c.id = ?1"), [id], cal_row)
        .optional()?
        .ok_or(CalendarError::NotFound)
}

fn check_name(name: &str) -> Result<String, CalendarError> {
    clean(Some(name.to_string()), MAX_NAME_CHARS, "name")?.ok_or_else(|| invalid("name: required"))
}

/// A new calendar of Nuo's own.
#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewCalendar {
    pub name: String,
    pub tint: String,
}

pub fn create_calendar(
    c: &Connection,
    n: NewCalendar,
    now: i64,
) -> Result<Calendar, CalendarError> {
    let name = check_name(&n.name)?;
    check_tint(&n.tint)?;
    let position: i64 = c.query_row(
        "SELECT COALESCE(MAX(position), 0) + 1 FROM calendars",
        [],
        |r| r.get(0),
    )?;
    c.execute(
        "INSERT INTO calendars (name, tint, kind, position, created_at, updated_at) VALUES (?1, ?2, 'own', ?3, ?4, ?4)",
        params![name, n.tint, position, now],
    )?;
    calendar(c, c.last_insert_rowid())
}

/// The app's own name for something it makes, sent again with every retry.
fn check_key(key: &str) -> Result<&str, CalendarError> {
    let sound = (8..=64).contains(&key.len())
        && key.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-');
    sound
        .then_some(key)
        .ok_or_else(|| invalid("key: 8 to 64 letters, digits and dashes"))
}

/// As `create_calendar`, but only once for each `key`: asked again, as when
/// the first answer got lost on its way, it's the calendar made then.
pub fn create_calendar_once(
    c: &Connection,
    n: NewCalendar,
    key: Option<&str>,
    now: i64,
) -> Result<Calendar, CalendarError> {
    let Some(key) = key.map(check_key).transpose()? else {
        return create_calendar(c, n, now);
    };
    let there: Option<i64> = c
        .query_row("SELECT id FROM calendars WHERE key = ?1", [key], |r| {
            r.get(0)
        })
        .optional()?;
    if let Some(id) = there {
        return calendar(c, id);
    }
    let tx = c.unchecked_transaction()?;
    let cal = create_calendar(&tx, n, now)?;
    tx.execute(
        "UPDATE calendars SET key = ?2 WHERE id = ?1",
        params![cal.id, key],
    )?;
    tx.commit()?;
    Ok(cal)
}

/// A link's calendar, before its first fetch.
pub fn create_link(
    c: &Connection,
    name: &str,
    tint: &str,
    url: &str,
    now: i64,
) -> Result<Calendar, CalendarError> {
    let name = check_name(name)?;
    check_calendar_tint(tint, Some(url))?;
    let position: i64 = c.query_row(
        "SELECT COALESCE(MAX(position), 0) + 1 FROM calendars",
        [],
        |r| r.get(0),
    )?;
    c.execute(
        "INSERT INTO calendars (name, tint, kind, url, position, created_at, updated_at) VALUES (?1, ?2, 'link', ?3, ?4, ?5, ?5)",
        params![name, tint, url, position, now],
    )?;
    calendar(c, c.last_insert_rowid())
}

/// A country's holidays if they're already added: two calendars of them would only repeat each other.
pub fn holiday_calendar(c: &Connection, url: &str) -> Result<Option<Calendar>, CalendarError> {
    if holidays::country(url).is_none() {
        return Ok(None);
    }
    let id: Option<i64> = c
        .query_row("SELECT id FROM calendars WHERE url = ?1", [url], |r| {
            r.get(0)
        })
        .optional()?;
    id.map(|id| calendar(c, id)).transpose()
}

/// A calendar's name, colour, or whether it's shown.
#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct CalendarPatch {
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub tint: Option<String>,
    #[serde(default)]
    pub hidden: Option<bool>,
}

pub fn change_calendar(
    c: &Connection,
    id: i64,
    p: CalendarPatch,
    now: i64,
) -> Result<Calendar, CalendarError> {
    let cal = calendar(c, id)?;
    let name = p.name.as_deref().map(check_name).transpose()?;
    if let Some(t) = &p.tint {
        check_calendar_tint(t, cal.url.as_deref())?;
    }
    c.execute(
        "UPDATE calendars SET name = COALESCE(?2, name), tint = COALESCE(?3, tint), hidden = COALESCE(?4, hidden), updated_at = ?5 WHERE id = ?1",
        params![id, name, p.tint, p.hidden, now],
    )?;
    calendar(c, id)
}

/// Removes a calendar and its events.
pub fn delete_calendar(c: &Connection, id: i64) -> Result<(), CalendarError> {
    calendar(c, id)?;
    let tx = c.unchecked_transaction()?;
    // Overrides first: they point at the events they override.
    tx.execute(
        "DELETE FROM events WHERE calendar_id = ?1 AND recurrence_of IS NOT NULL",
        [id],
    )?;
    tx.execute("DELETE FROM events WHERE calendar_id = ?1", [id])?;
    tx.execute("DELETE FROM calendars WHERE id = ?1", [id])?;
    tx.commit()?;
    Ok(())
}

/// Moves every event of `from` into `into`, one of Nuo's own, and removes
/// `from`. The events keep their ids, so notes stay linked to them, and when
/// they last changed, so what Nuo proposed or did to them still stands; what
/// names `from` later means `into` (see [`merged_into`]). A
/// link's calendar can be merged too: its events are Nuo's own from then on,
/// and its address is fetched no more. Returns `into`.
pub fn merge_calendar(
    c: &Connection,
    from: i64,
    into: i64,
    now: i64,
) -> Result<Calendar, CalendarError> {
    let gone = calendar(c, from)?;
    if from == into {
        return Err(invalid("into: another calendar than the one merged"));
    }
    if gone.tint == holidays::TINT {
        return Err(invalid(
            "a country's holidays can't be merged into another calendar",
        ));
    }
    own_calendar(c, into)?;
    let tx = c.unchecked_transaction()?;
    tx.execute(
        "UPDATE events SET calendar_id = ?2 WHERE calendar_id = ?1",
        [from, into],
    )?;
    // Those merged into it before went here too.
    tx.execute(
        "UPDATE merged SET into_id = ?2 WHERE into_id = ?1",
        [from, into],
    )?;
    tx.execute(
        "INSERT INTO merged (id, into_id) VALUES (?1, ?2)",
        [from, into],
    )?;
    tx.execute("DELETE FROM calendars WHERE id = ?1", [from])?;
    tx.execute(
        "UPDATE calendars SET updated_at = ?2 WHERE id = ?1",
        [into, now],
    )?;
    tx.commit()?;
    calendar(c, into)
}

/// The calendar `id` was merged into, or `id` itself.
pub fn merged_into(c: &Connection, id: i64) -> rusqlite::Result<i64> {
    let into = c
        .prepare_cached("SELECT into_id FROM merged WHERE id = ?1")?
        .query_row([id], |r| r.get(0))
        .optional()?;
    Ok(into.unwrap_or(id))
}

/// The calendar `id`, or the one it was merged into, which must be Nuo's own
/// for its events to change. Callers write to the id of the one returned.
pub fn own_calendar(c: &Connection, id: i64) -> Result<Calendar, CalendarError> {
    let id = merged_into(c, id)?;
    let cal = calendar(c, id).map_err(|e| match e {
        CalendarError::NotFound => invalid(format!("calendar {id}: no such calendar")),
        e => e,
    })?;
    if cal.read_only {
        return Err(CalendarError::ReadOnly(format!(
            "{} is a link's calendar: its events can only be changed where they come from",
            cal.name
        )));
    }
    Ok(cal)
}

// --- Events -----------------------------------------------------------------

const EVENT_SELECT: &str = "SELECT id, calendar_id, uid, title, all_day, start, end, zone, task, done, tint,
        place, notes, reminders, rule, exdates, recurrence_of, recurrence_id, updated_at, done_on FROM events";

fn json_col<T: serde::de::DeserializeOwned + Default>(s: Option<String>) -> T {
    s.and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn event_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Event> {
    Ok(Event {
        id: r.get(0)?,
        calendar: r.get(1)?,
        uid: r.get(2)?,
        title: r.get(3)?,
        all_day: r.get(4)?,
        start: r.get(5)?,
        end: r.get(6)?,
        zone: r.get(7)?,
        task: r.get(8)?,
        done: r.get(9)?,
        tint: r.get(10)?,
        place: r.get(11)?,
        notes: r.get(12)?,
        reminders: json_col(r.get(13)?),
        rule: r
            .get::<_, Option<String>>(14)?
            .and_then(|s| serde_json::from_str(&s).ok())
            .map(Rule::stored),
        exdates: json_col(r.get(15)?),
        recurrence_of: r.get(16)?,
        recurrence_id: r.get(17)?,
        updated_at: r.get(18)?,
        done_on: json_col(r.get(19)?),
    })
}

pub fn event(c: &Connection, id: i64) -> Result<Event, CalendarError> {
    c.query_row(&format!("{EVENT_SELECT} WHERE id = ?1"), [id], event_row)
        .optional()?
        .ok_or(CalendarError::NotFound)
}

pub fn events_of(c: &Connection, calendar: i64) -> rusqlite::Result<Vec<Event>> {
    c.prepare(&format!(
        "{EVENT_SELECT} WHERE calendar_id = ?1 ORDER BY id"
    ))?
    .query_map([calendar], event_row)?
    .collect()
}

/// A fresh UID for an event made here.
pub fn new_uid() -> String {
    let mut b = [0u8; 16];
    getrandom::fill(&mut b).expect("random bytes");
    format!("{}@nuo", hex::encode(b))
}

/// Stores a checked event; `id` to put one back as it was (undoing a delete).
pub fn insert(
    c: &Connection,
    e: &Checked,
    uid: &str,
    id: Option<i64>,
    now: i64,
) -> rusqlite::Result<i64> {
    c.execute(
        "INSERT INTO events (id, calendar_id, uid, title, all_day, start, end, zone, task, done, tint, place, notes,
                             reminders, rule, created_at, updated_at, done_on)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?16, ?17)",
        params![
            id,
            e.calendar,
            uid,
            e.title,
            e.all_day,
            e.start,
            e.end,
            e.zone,
            e.task,
            e.done,
            e.tint,
            e.place,
            e.notes,
            serde_json::to_string(&e.reminders).expect("serializable"),
            e.rule.as_ref().map(|r| serde_json::to_string(r).expect("serializable")),
            now,
            serde_json::to_string(&e.done_on).expect("serializable")
        ],
    )?;
    Ok(c.last_insert_rowid())
}

/// A start (or skipped day, or replaced occurrence) moved by as much as `from` to `to`,
/// which may have turned from a time to a whole day or back.
pub(crate) fn shifted(s: &str, from: &str, to: &str) -> String {
    let moved = match (parse_day(from), parse_day(to)) {
        (Some(a), Some(b)) => parse_day(s).map(|s| fmt_day(s + (b - a))),
        (None, None) => match (parse_local(s), parse_local(from), parse_local(to)) {
            (Some(s), Some(a), Some(b)) => Some(fmt_local(s + (b - a))),
            _ => None,
        },
        // One at another time than the start's isn't an occurrence.
        (None, Some(b)) => match (parse_local(s), parse_local(from)) {
            (Some(s), Some(a)) if s.time() == a.time() => Some(fmt_day(s.date() + (b - a.date()))),
            _ => None,
        },
        (Some(a), None) => match (parse_day(s), parse_local(to)) {
            (Some(s), Some(b)) => Some(fmt_local((s + (b.date() - a)).and_time(b.time()))),
            _ => None,
        },
    };
    moved.unwrap_or_else(|| s.to_string())
}

/// A repeating event's start moved from `from` to `to`: the occurrences its
/// moved ones replace move with it, so they still replace the same ones.
pub(crate) fn shift_overrides(
    c: &Connection,
    id: i64,
    from: &str,
    to: &str,
) -> rusqlite::Result<()> {
    let rows: Vec<(i64, String)> = c
        .prepare("SELECT id, recurrence_id FROM events WHERE recurrence_of = ?1 AND recurrence_id IS NOT NULL")?
        .query_map([id], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<rusqlite::Result<_>>()?;
    for (o, rid) in rows {
        c.execute(
            "UPDATE events SET recurrence_id = ?2 WHERE id = ?1",
            params![o, shifted(&rid, from, to)],
        )?;
    }
    Ok(())
}

/// Changes an event in place. A repeating one whose start moves takes its
/// skipped days and moved occurrences with it.
pub fn update(c: &Connection, id: i64, e: &Checked, now: i64) -> rusqlite::Result<()> {
    let was: Option<(String, bool, String)> = c
        .query_row(
            "SELECT start, rule IS NOT NULL, exdates FROM events WHERE id = ?1",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    if let Some((from, repeats, exdates)) = was
        && repeats
        && from != e.start
    {
        let days: Vec<String> = serde_json::from_str(&exdates).unwrap_or_default();
        let days: Vec<String> = days.iter().map(|d| shifted(d, &from, &e.start)).collect();
        c.execute(
            "UPDATE events SET exdates = ?2 WHERE id = ?1",
            params![id, serde_json::to_string(&days).expect("serializable")],
        )?;
        shift_overrides(c, id, &from, &e.start)?;
    }
    // Its moved occurrences go where it goes.
    c.execute(
        "UPDATE events SET calendar_id = ?2 WHERE recurrence_of = ?1 AND calendar_id != ?2",
        params![id, e.calendar],
    )?;
    c.execute(
        "UPDATE events SET calendar_id = ?2, title = ?3, all_day = ?4, start = ?5, end = ?6, zone = ?7, task = ?8,
                done = ?9, tint = ?10, place = ?11, notes = ?12, reminders = ?13, rule = ?14, updated_at = ?15,
                done_on = ?16
         WHERE id = ?1",
        params![
            id,
            e.calendar,
            e.title,
            e.all_day,
            e.start,
            e.end,
            e.zone,
            e.task,
            e.done,
            e.tint,
            e.place,
            e.notes,
            serde_json::to_string(&e.reminders).expect("serializable"),
            e.rule.as_ref().map(|r| serde_json::to_string(r).expect("serializable")),
            now,
            serde_json::to_string(&e.done_on).expect("serializable")
        ],
    )?;
    Ok(())
}

/// Puts an event back exactly as it was, overrides' links and skipped days
/// included: changed in place if it's there (so its overrides stay), made
/// again with its id if it isn't (a new one if its id is 0).
pub fn restore(c: &Connection, e: &Event) -> rusqlite::Result<()> {
    let e = &e.clone().settled();
    let done_on = serde_json::to_string(&e.done_on).expect("serializable");
    let reminders = serde_json::to_string(&e.reminders).expect("serializable");
    let rule = e
        .rule
        .as_ref()
        .map(|r| serde_json::to_string(r).expect("serializable"));
    let exdates = serde_json::to_string(&e.exdates).expect("serializable");
    // Id 0: a new event, given the next id.
    let id = (e.id != 0).then_some(e.id);
    let values = params![
        id,
        e.calendar,
        e.uid,
        e.title,
        e.all_day,
        e.start,
        e.end,
        e.zone,
        e.task,
        e.done,
        e.tint,
        e.place,
        e.notes,
        reminders,
        rule,
        exdates,
        e.recurrence_of,
        e.recurrence_id,
        e.updated_at,
        done_on
    ];
    let changed = c
        .prepare_cached(
        "UPDATE events SET calendar_id = ?2, uid = ?3, title = ?4, all_day = ?5, start = ?6, end = ?7, zone = ?8,
                task = ?9, done = ?10, tint = ?11, place = ?12, notes = ?13, reminders = ?14, rule = ?15,
                exdates = ?16, recurrence_of = ?17, recurrence_id = ?18, updated_at = ?19, done_on = ?20
         WHERE id = ?1",
        )?
        .execute(values)?;
    // A series put back takes its moved occurrences back to its calendar.
    if changed > 0 && e.recurrence_of.is_none() {
        c.prepare_cached(
            "UPDATE events SET calendar_id = ?2 WHERE recurrence_of = ?1 AND calendar_id != ?2",
        )?
        .execute(params![e.id, e.calendar])?;
    }
    if changed == 0 {
        c.prepare_cached(
            "INSERT INTO events (id, calendar_id, uid, title, all_day, start, end, zone, task, done, tint, place,
                    notes, reminders, rule, exdates, recurrence_of, recurrence_id, created_at, updated_at, done_on)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19, ?19, ?20)",
        )?
        .execute(values)?;
    }
    Ok(())
}

/// An event from the app, into one of Nuo's own calendars.
pub fn create_event(c: &Connection, i: EventInput, now: i64) -> Result<Event, CalendarError> {
    create_event_once(c, i, None, now)
}

/// As `create_event`, but only once for each `key`: asked again, as when the
/// first answer got lost on its way, it's the event made then, as it is now.
pub fn create_event_once(
    c: &Connection,
    i: EventInput,
    key: Option<&str>,
    now: i64,
) -> Result<Event, CalendarError> {
    let uid = match key {
        Some(key) => format!("{}@nuo", check_key(key)?),
        None => new_uid(),
    };
    if key.is_some() {
        let there = c
            .query_row(
                &format!("{EVENT_SELECT} WHERE uid = ?1 AND recurrence_of IS NULL"),
                [&uid],
                event_row,
            )
            .optional()?;
        if let Some(e) = there {
            return Ok(e);
        }
    }
    let mut e = check(i)?;
    e.calendar = own_calendar(c, e.calendar)?.id;
    let id = insert(c, &e, &uid, None, now)?;
    event(c, id)
}

/// The event to change, which must be in one of Nuo's own calendars.
pub fn own_event(c: &Connection, id: i64) -> Result<Event, CalendarError> {
    let e = event(c, id)?;
    own_calendar(c, e.calendar)?;
    Ok(e)
}

pub fn change_event(
    c: &Connection,
    id: i64,
    p: EventPatch,
    now: i64,
) -> Result<Event, CalendarError> {
    let before = own_event(c, id)?;
    p.check_ticks(c, &before)?;
    let mut after = check(p.onto(&before))?;
    if after.calendar != before.calendar {
        after.calendar = own_calendar(c, after.calendar)?.id;
    }
    update(c, id, &after, now)?;
    event(c, id)
}

/// A moved occurrence is going: its slot in the series becomes a skipped
/// day, so the original doesn't come back. The series as it was and is now.
pub(crate) fn skip_slot_of(
    c: &Connection,
    e: &Event,
    now: i64,
) -> rusqlite::Result<Option<(Event, Event)>> {
    let (Some(of), Some(rid)) = (e.recurrence_of, &e.recurrence_id) else {
        return Ok(None);
    };
    let Ok(master) = event(c, of) else {
        return Ok(None);
    };
    if master.exdates.contains(rid) {
        return Ok(None);
    }
    let mut after = master.clone();
    after.exdates.push(rid.clone());
    after.updated_at = now;
    c.execute(
        "UPDATE events SET exdates = ?2, updated_at = ?3 WHERE id = ?1",
        params![
            of,
            serde_json::to_string(&after.exdates).expect("serializable"),
            now
        ],
    )?;
    Ok(Some((master, after)))
}

/// Removes an event, every occurrence of it. A moved occurrence removed
/// stays gone: its slot in the series becomes a skipped day.
pub fn delete_event(c: &Connection, id: i64, now: i64) -> Result<(), CalendarError> {
    let e = own_event(c, id)?;
    let tx = c.unchecked_transaction()?;
    skip_slot_of(&tx, &e, now)?;
    tx.execute("DELETE FROM events WHERE recurrence_of = ?1", [id])?;
    tx.execute("DELETE FROM events WHERE id = ?1", [id])?;
    tx.commit()?;
    Ok(())
}

// --- Reading a range ----------------------------------------------------------

/// One occurrence of an event, in its own time zone: the app places it.
#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Occurrence {
    /// The event: changing or deleting it changes every occurrence.
    pub id: i64,
    pub calendar: i64,
    pub title: String,
    pub all_day: bool,
    pub start: String,
    pub end: String,
    pub zone: Option<String>,
    pub task: bool,
    pub done: bool,
    pub tint: Option<String>,
    pub place: Option<String>,
    pub notes: Option<String>,
    pub reminders: Vec<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rule: Option<Rule>,
    /// The event's first start, when this is a later occurrence of it.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub first_start: Option<String>,
    pub read_only: bool,
    /// The starts its event skips; for Nuo, not the app. Shared by the
    /// event's occurrences: a link's can be as long as its file.
    #[serde(skip)]
    pub exdates: Arc<Vec<String>>,
    /// For a moved occurrence: the event it belongs to, and the start it had. For Nuo, not the app.
    #[serde(skip)]
    pub recurrence_of: Option<i64>,
    #[serde(skip)]
    pub recurrence_id: Option<String>,
}

/// A local time in `zone` (none: the user's), in the user's time zone.
pub fn at_home(t: NaiveDateTime, zone: Option<&str>, home: chrono_tz::Tz) -> NaiveDateTime {
    let Some(z) = zone.and_then(|z| z.parse::<chrono_tz::Tz>().ok()) else {
        return t;
    };
    if z == home {
        return t;
    }
    // A time skipped by a change of clocks is read an hour on.
    let here = z
        .from_local_datetime(&t)
        .earliest()
        .or_else(|| z.from_local_datetime(&(t + Duration::hours(1))).earliest());
    here.map_or(t, |d| d.with_timezone(&home).naive_local())
}

/// Every occurrence that overlaps `from..=to` (days in the user's time zone,
/// `home`), from the calendars in `only` (all if empty), soonest first.
pub fn occurrences(
    c: &Connection,
    from: NaiveDate,
    to: NaiveDate,
    home: chrono_tz::Tz,
    only: &[i64],
) -> Result<Vec<Occurrence>, CalendarError> {
    occurrences_where(c, from, to, home, only, "")
}

/// [`occurrences`], of the events with reminders only.
pub fn occurrences_with_reminders(
    c: &Connection,
    from: NaiveDate,
    to: NaiveDate,
    home: chrono_tz::Tz,
    only: &[i64],
) -> Result<Vec<Occurrence>, CalendarError> {
    occurrences_where(c, from, to, home, only, "reminders != '[]' AND")
}

/// `and`: a condition on the events, as SQL.
fn occurrences_where(
    c: &Connection,
    from: NaiveDate,
    to: NaiveDate,
    home: chrono_tz::Tz,
    only: &[i64],
    and: &'static str,
) -> Result<Vec<Occurrence>, CalendarError> {
    if to < from {
        return Err(invalid("to: on or after from"));
    }
    if (to - from).num_days() > 3 * 366 {
        return Err(invalid("a range of up to three years"));
    }
    // Not `calendars`, which counts every event of each.
    let read_only: HashMap<i64, bool> = c
        .prepare_cached("SELECT id, kind = 'link' FROM calendars")?
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<Result<_, _>>()?;
    let (lo, hi) = (
        recur::midnight(from),
        recur::midnight(to + Duration::days(1)),
    );
    // Padded by two days for time zones; the exact test is below.
    let (pad_lo, pad_hi) = (
        fmt_day(from - Duration::days(2)),
        fmt_day(to + Duration::days(2)),
    );
    let mut stmt = c.prepare_cached(&format!(
        "{EVENT_SELECT} WHERE {and} ((rule IS NOT NULL AND start < ?2 || 'Z') OR (start < ?2 || 'Z' AND end >= ?1))"
    ))?;
    let rows: Vec<Event> = stmt
        .query_map(params![pad_lo, pad_hi], event_row)?
        .collect::<Result<_, _>>()?;
    // Occurrences moved elsewhere, by the event they belong to.
    let mut moved: HashMap<i64, HashSet<String>> = HashMap::new();
    let all_overrides: Vec<(i64, String)> = c
        .prepare_cached(
            "SELECT recurrence_of, recurrence_id FROM events WHERE recurrence_of IS NOT NULL",
        )?
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<Result<_, _>>()?;
    for (of, rid) in all_overrides {
        moved.entry(of).or_default().insert(rid);
    }
    let mut out = Vec::new();
    let mut steps: HashMap<i64, usize> = HashMap::new();
    for e in rows {
        let exdates = Arc::new(e.exdates.clone());
        if !only.is_empty() && !only.contains(&e.calendar) {
            continue;
        }
        let Some(&read_only) = read_only.get(&e.calendar) else {
            continue;
        };
        let span = |s: &str, en: &str| -> Option<(NaiveDateTime, NaiveDateTime)> {
            if e.all_day {
                Some((
                    recur::midnight(parse_day(s)?),
                    recur::midnight(parse_day(en)? + Duration::days(1)),
                ))
            } else {
                let (a, b) = (parse_local(s)?, parse_local(en)?);
                Some((
                    at_home(a, e.zone.as_deref(), home),
                    at_home(b, e.zone.as_deref(), home),
                ))
            }
        };
        let overlaps =
            |(a, b): (NaiveDateTime, NaiveDateTime)| a < hi && (b > lo || (a == b && a >= lo));
        let ticked: HashSet<&str> = e.done_on.iter().map(String::as_str).collect();
        let base = |start: String, end: String, first: Option<String>| Occurrence {
            id: e.id,
            done: e.done || ticked.contains(start.as_str()),
            calendar: e.calendar,
            title: e.title.clone(),
            all_day: e.all_day,
            start,
            end,
            zone: e.zone.clone(),
            task: e.task,
            tint: e.tint.clone(),
            place: e.place.clone(),
            notes: e.notes.clone(),
            reminders: e.reminders.clone(),
            rule: e.rule.clone(),
            first_start: first,
            read_only,
            exdates: exdates.clone(),
            recurrence_of: e.recurrence_of,
            recurrence_id: e.recurrence_id.clone(),
        };
        match &e.rule {
            None => {
                if span(&e.start, &e.end).is_some_and(overlaps) {
                    out.push(base(e.start.clone(), e.end.clone(), None));
                }
            }
            Some(rule) => {
                let (first, last) = if e.all_day {
                    match (parse_day(&e.start), parse_day(&e.end)) {
                        (Some(a), Some(b)) => (recur::midnight(a), recur::midnight(b)),
                        _ => continue,
                    }
                } else {
                    match (parse_local(&e.start), parse_local(&e.end)) {
                        (Some(a), Some(b)) => (a, b),
                        _ => continue,
                    }
                };
                let length = last - first;
                let skipped: HashSet<&str> = e.exdates.iter().map(String::as_str).collect();
                let gone = moved.get(&e.id);
                let fmt = |t: NaiveDateTime| {
                    if e.all_day {
                        fmt_day(t.date())
                    } else {
                        fmt_local(t)
                    }
                };
                let skip = |t: NaiveDateTime| {
                    let s = fmt(t);
                    skipped.contains(s.as_str()) || gone.is_some_and(|g| g.contains(&s))
                };
                // Up to two days past the range, for time zones.
                // From two days before the range, less the event's length, so one already under way shows.
                let after = lo - length - Duration::days(2);
                let left = steps.entry(e.calendar).or_insert(MAX_STEPS_PER_CALENDAR);
                for t in rule.starts(first, after, hi + Duration::days(2), &skip, left) {
                    let (s, en) = (fmt(t), fmt(t + length));
                    if span(&s, &en).is_some_and(overlaps) {
                        let later = (t != first).then(|| e.start.clone());
                        out.push(base(s, en, later));
                        if out.len() > MAX_OCCURRENCES {
                            return Err(invalid(
                                "too many events in that range: ask for a shorter one",
                            ));
                        }
                    }
                }
            }
        }
    }
    for (id, _) in steps.iter().filter(|(_, left)| **left == 0) {
        tracing::warn!(calendar = id, "too many repeats: some of them are left out");
    }
    out.sort_by_cached_key(|o| {
        let start = if o.all_day {
            parse_day(&o.start).map(recur::midnight)
        } else {
            parse_local(&o.start).map(|t| at_home(t, o.zone.as_deref(), home))
        };
        (start, !o.all_day, o.id)
    });
    Ok(out)
}

/// An event as the phone keeps it: what changing and repeating it take, and
/// nothing that's empty.
#[derive(Debug, Serialize)]
pub struct Kept {
    pub id: i64,
    pub calendar: i64,
    pub title: String,
    pub all_day: bool,
    pub start: String,
    pub end: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub zone: Option<String>,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub task: bool,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub done: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tint: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub place: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub notes: Option<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub reminders: Vec<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rule: Option<Rule>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub done_on: Vec<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub exdates: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub recurrence_of: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub recurrence_id: Option<String>,
}

/// The events themselves, repeats not expanded, that may show between two
/// days: the copy the phone keeps to work without the server. Moved
/// occurrences come wherever they are, as each hides a slot of its series.
pub fn copy(c: &Connection, from: NaiveDate, to: NaiveDate) -> Result<Vec<Kept>, CalendarError> {
    if to < from {
        return Err(invalid("to: on or after from"));
    }
    // Padded by two days for time zones, as in `occurrences`.
    let (lo, hi) = (
        fmt_day(from - Duration::days(2)),
        fmt_day(to + Duration::days(2)),
    );
    let events = c
        .prepare(&format!(
            "{EVENT_SELECT} WHERE recurrence_of IS NOT NULL OR (rule IS NOT NULL AND start < ?2 || 'Z')
                OR (start < ?2 || 'Z' AND end >= ?1) ORDER BY id"
        ))?
        .query_map(params![lo, hi], event_row)?
        .map(|e| {
            e.map(|e| Kept {
                id: e.id,
                calendar: e.calendar,
                title: e.title,
                all_day: e.all_day,
                start: e.start,
                end: e.end,
                zone: e.zone,
                task: e.task,
                done: e.done,
                tint: e.tint,
                place: e.place,
                notes: e.notes,
                reminders: e.reminders,
                rule: e.rule,
                done_on: e.done_on,
                exdates: e.exdates,
                recurrence_of: e.recurrence_of,
                recurrence_id: e.recurrence_id,
            })
        })
        .collect::<Result<_, _>>()?;
    Ok(events)
}

/// Events whose title, place or notes hold `text`, newest first. Public
/// holidays, which each have a row for every year, come after all the rest,
/// so they never crowd the user's own out.
pub fn search(c: &Connection, text: &str, limit: usize) -> rusqlite::Result<Vec<Event>> {
    let like = format!(
        "%{}%",
        text.replace('\\', "\\\\")
            .replace('%', "\\%")
            .replace('_', "\\_")
    );
    c.prepare(&format!(
        "{EVENT_SELECT} WHERE title LIKE ?1 ESCAPE '\\' OR place LIKE ?1 ESCAPE '\\' OR notes LIKE ?1 ESCAPE '\\'
         ORDER BY calendar_id IN (SELECT id FROM calendars WHERE tint = '{}'), start DESC LIMIT ?2",
        holidays::TINT
    ))?
    .query_map(params![like, limit as i64], event_row)?
    .collect()
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    pub fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("PRAGMA foreign_keys = ON").unwrap();
        for m in MIGRATIONS {
            c.execute_batch(m).unwrap();
        }
        c
    }

    pub fn own(c: &Connection, name: &str) -> i64 {
        create_calendar(
            c,
            NewCalendar {
                name: name.into(),
                tint: "pink".into(),
            },
            1,
        )
        .unwrap()
        .id
    }

    pub fn input(cal: i64, title: &str, start: &str) -> EventInput {
        EventInput {
            calendar: cal,
            title: title.into(),
            start: start.into(),
            ..Default::default()
        }
    }

    fn day(s: &str) -> NaiveDate {
        parse_day(s).unwrap()
    }

    #[test]
    fn years_past_four_digits_are_refused() {
        assert_eq!(parse_day("+262142-12-31"), None);
        assert_eq!(parse_day("-262143-01-01"), None);
        assert_eq!(parse_local("+262142-12-31T23:59"), None);
        assert!(parse_day("9999-12-31").is_some());
        let c = db();
        let cal = own(&c, "Personal");
        assert!(create_event(&c, input(cal, "End", "+262142-12-31T23:30"), 1).is_err());
        let last = day("9999-12-31");
        assert!(occurrences(&c, last, last, chrono_tz::Asia::Tokyo, &[]).is_ok());
    }

    #[test]
    fn events_are_checked_and_get_sensible_ends() {
        let c = db();
        let cal = own(&c, "Personal");
        let e = create_event(&c, input(cal, " Dentist ", "2026-12-15T13:30"), 5).unwrap();
        assert_eq!(
            (e.title.as_str(), e.end.as_str()),
            ("Dentist", "2026-12-15T14:30")
        );
        let t = create_event(
            &c,
            EventInput {
                task: true,
                ..input(cal, "Call the bank", "2026-12-15T11:00")
            },
            5,
        )
        .unwrap();
        assert_eq!(t.end, t.start);
        let d = create_event(
            &c,
            EventInput {
                all_day: true,
                ..input(cal, "Holiday", "2026-12-24")
            },
            5,
        )
        .unwrap();
        assert_eq!(d.end, "2026-12-24");
        for bad in [
            input(cal, "", "2026-12-15T10:00"),
            input(cal, "x", "15/12/2026"),
            EventInput {
                end: Some("2026-12-15T09:00".into()),
                ..input(cal, "x", "2026-12-15T10:00")
            },
            EventInput {
                zone: Some("Mars/Base".into()),
                ..input(cal, "x", "2026-12-15T10:00")
            },
            EventInput {
                tint: Some("red".into()),
                ..input(cal, "x", "2026-12-15T10:00")
            },
            EventInput {
                all_day: true,
                ..input(cal, "x", "2026-12-15T10:00")
            },
            input(99, "x", "2026-12-15T10:00"),
        ] {
            assert!(create_event(&c, bad, 5).is_err());
        }
    }

    #[test]
    fn a_change_keeps_what_it_leaves_out_and_the_length_of_a_moved_event() {
        let c = db();
        let cal = own(&c, "Personal");
        let e = create_event(
            &c,
            EventInput {
                end: Some("2026-12-15T15:00".into()),
                place: Some("Clínica".into()),
                ..input(cal, "Dentist", "2026-12-15T13:30")
            },
            5,
        )
        .unwrap();
        let p: EventPatch =
            serde_json::from_value(serde_json::json!({"start": "2026-12-16T09:00", "place": null}))
                .unwrap();
        let moved = change_event(&c, e.id, p, 6).unwrap();
        assert_eq!(
            (
                moved.start.as_str(),
                moved.end.as_str(),
                moved.place.as_deref()
            ),
            ("2026-12-16T09:00", "2026-12-16T10:30", None)
        );
        let p: EventPatch = serde_json::from_value(serde_json::json!({"all_day": true})).unwrap();
        let whole = change_event(&c, e.id, p, 7).unwrap();
        assert_eq!(
            (whole.start.as_str(), whole.end.as_str()),
            ("2026-12-16", "2026-12-16")
        );
    }

    #[test]
    fn turning_all_day_or_timed_keeps_to_the_new_start() {
        let c = db();
        let cal = own(&c, "Personal");
        let changed = |e: EventInput, patch: serde_json::Value| {
            let e = create_event(&c, e, 5).unwrap();
            let e = change_event(&c, e.id, serde_json::from_value(patch).unwrap(), 6).unwrap();
            (e.start, e.end, e.zone)
        };
        let party = || EventInput {
            end: Some("2026-12-25T00:00".into()),
            zone: Some("Europe/Berlin".into()),
            ..input(cal, "Party", "2026-12-24T20:00")
        };
        let day = |s: &str, e: &str| (s.to_string(), e.to_string(), None);
        // All day has no zone, and an end at midnight isn't another day.
        assert_eq!(
            changed(party(), serde_json::json!({"all_day": true})),
            day("2026-12-24", "2026-12-24")
        );
        let midnight = EventInput {
            end: Some("2026-12-24T00:00".into()),
            ..input(cal, "Pay the rent", "2026-12-24T00:00")
        };
        assert_eq!(
            changed(midnight, serde_json::json!({"all_day": true})),
            day("2026-12-24", "2026-12-24")
        );
        // Moved as well: not still ending on the old day.
        for start in ["2026-12-20", "2026-12-28"] {
            assert_eq!(
                changed(
                    party(),
                    serde_json::json!({"all_day": true, "start": start})
                ),
                day(start, start)
            );
        }
        let trip = EventInput {
            all_day: true,
            end: Some("2026-12-18".into()),
            ..input(cal, "Porto", "2026-12-14")
        };
        assert_eq!(
            changed(
                trip,
                serde_json::json!({"all_day": false, "start": "2026-12-20T15:00"})
            ),
            day("2026-12-20T15:00", "2026-12-24T16:00")
        );
    }

    #[test]
    fn an_events_moved_occurrences_are_found_by_index() {
        let c = db();
        for sql in [
            "SELECT recurrence_of, recurrence_id FROM events WHERE recurrence_of IS NOT NULL",
            "DELETE FROM events WHERE recurrence_of = 1",
            "UPDATE events SET calendar_id = 2 WHERE recurrence_of = 1 AND calendar_id != 2",
        ] {
            let plan: String = c
                .query_row(&format!("EXPLAIN QUERY PLAN {sql}"), [], |r| r.get(3))
                .unwrap();
            assert!(plan.contains("events_recurrence"), "{sql}: {plan}");
        }
        // The foreign key's own look, on deleting an event, counts as steps of the statement.
        let cal = own(&c, "Personal");
        for i in 0..500 {
            create_event(&c, input(cal, &format!("Event {i}"), "2026-12-15T10:00"), 5).unwrap();
        }
        let mut delete = c.prepare("DELETE FROM events WHERE id = ?1").unwrap();
        delete.execute([1]).unwrap();
        let steps = delete.get_status(rusqlite::StatementStatus::VmStep);
        assert!(steps < 200, "{steps} steps to delete one event");
    }

    #[test]
    fn days_and_times_read_and_write_as_chrono_does() {
        let days = (-800_000..3_400_000).step_by(997).chain(-3..3);
        let days = days.filter_map(NaiveDate::from_num_days_from_ce_opt);
        for (i, d) in days.enumerate() {
            // Only years of four digits are read.
            let read = plain_year(d);
            let text = d.format("%Y-%m-%d").to_string();
            assert_eq!(fmt_day(d), text);
            assert_eq!(
                parse_day(&text),
                NaiveDate::parse_from_str(&text, "%Y-%m-%d")
                    .ok()
                    .filter(|_| read)
            );
            let t = d.and_hms_opt(i as u32 % 24, i as u32 % 60, 0).unwrap();
            let text = t.format("%Y-%m-%dT%H:%M").to_string();
            assert_eq!(fmt_local(t), text);
            assert_eq!(
                parse_local(&text),
                NaiveDateTime::parse_from_str(&text, "%Y-%m-%dT%H:%M")
                    .ok()
                    .filter(|_| read)
            );
        }
        for odd in [
            "2026-02-29",
            "2026-13-01",
            "2026-1-5",
            " 2026-01-05",
            "2026-01-05 ",
            "20260105",
            "é026-01-0",
            "",
        ] {
            assert_eq!(parse_day(odd), None, "{odd:?}");
        }
        for odd in [
            "2026-01-05T24:00",
            "2026-01-05T10:60",
            "2026-01-05 10:00",
            "2026-01-05",
            "2026-01-0é10:00",
        ] {
            assert_eq!(parse_local(odd), None, "{odd:?}");
        }
        // Forms only chrono reads.
        let t = parse_day("2026-01-05")
            .unwrap()
            .and_hms_opt(9, 5, 7)
            .unwrap();
        assert_eq!(parse_local("2026-01-05T09:05:07"), Some(t));
        assert_eq!(parse_local("2026-1-5T9:5"), t.with_second(0));
    }

    #[test]
    fn a_links_calendar_is_read_only() {
        let c = db();
        let link = create_link(&c, "Proton", "sky", "https://example.com/a.ics", 1).unwrap();
        assert!(link.read_only);
        assert!(matches!(
            create_event(&c, input(link.id, "x", "2026-12-15T10:00"), 2),
            Err(CalendarError::ReadOnly(_))
        ));
    }

    #[test]
    fn a_range_holds_repeats_moved_and_skipped_occurrences_and_other_zones() {
        let c = db();
        let cal = own(&c, "Personal");
        let gym = create_event(
            &c,
            EventInput {
                rule: Some(
                    serde_json::from_value(
                        serde_json::json!({"freq": "weekly", "by_day": ["TU", "TH"]}),
                    )
                    .unwrap(),
                ),
                ..input(cal, "Gym", "2026-12-01T07:30")
            },
            1,
        )
        .unwrap();
        c.execute(
            "UPDATE events SET exdates = '[\"2026-12-17T07:30\"]' WHERE id = ?1",
            [gym.id],
        )
        .unwrap();
        // Tuesday the 22nd moved to the evening.
        let moved = create_event(&c, input(cal, "Gym", "2026-12-22T19:00"), 1).unwrap();
        c.execute(
            "UPDATE events SET recurrence_of = ?1, recurrence_id = '2026-12-22T07:30' WHERE id = ?2",
            params![gym.id, moved.id],
        )
        .unwrap();
        // 17:00 in Tokyo is 8:00 in Lisbon.
        create_event(
            &c,
            EventInput {
                zone: Some("Asia/Tokyo".into()),
                ..input(cal, "Tokyo call", "2026-12-16T17:00")
            },
            1,
        )
        .unwrap();
        create_event(
            &c,
            EventInput {
                all_day: true,
                end: Some("2026-12-18".into()),
                ..input(cal, "Porto", "2026-12-14")
            },
            1,
        )
        .unwrap();
        let got = occurrences(
            &c,
            day("2026-12-15"),
            day("2026-12-22"),
            chrono_tz::Europe::Lisbon,
            &[],
        )
        .unwrap();
        let seen: Vec<(String, String)> = got
            .iter()
            .map(|o| (o.title.clone(), o.start.clone()))
            .collect();
        assert_eq!(
            seen,
            [
                ("Porto".into(), "2026-12-14".into()),
                ("Gym".into(), "2026-12-15T07:30".into()),
                ("Tokyo call".into(), "2026-12-16T17:00".into()),
                ("Gym".into(), "2026-12-22T19:00".into()),
            ]
        );
        assert_eq!(got[1].first_start.as_deref(), Some("2026-12-01T07:30"));
        // Seen from Tokyo, the call is on the 16th but Lisbon's Tuesday gym at 7:30 is 16:30 there.
        let tokyo = occurrences(
            &c,
            day("2026-12-16"),
            day("2026-12-16"),
            chrono_tz::Asia::Tokyo,
            &[],
        )
        .unwrap();
        assert!(tokyo.iter().any(|o| o.title == "Tokyo call"));

        // The series moved half an hour later: the skipped Thursday stays skipped, the moved Tuesday moved.
        let p: EventPatch =
            serde_json::from_value(serde_json::json!({"start": "2026-12-01T08:00"})).unwrap();
        change_event(&c, gym.id, p, 2).unwrap();
        let later: Vec<String> = occurrences(
            &c,
            day("2026-12-15"),
            day("2026-12-22"),
            chrono_tz::Europe::Lisbon,
            &[],
        )
        .unwrap()
        .into_iter()
        .filter(|o| o.title == "Gym")
        .map(|o| o.start)
        .collect();
        assert_eq!(later, ["2026-12-15T08:00", "2026-12-22T19:00"]);
        // The moved Tuesday deleted stays gone: its slot doesn't come back.
        delete_event(&c, moved.id, 3).unwrap();
        let after: Vec<String> = occurrences(
            &c,
            day("2026-12-22"),
            day("2026-12-22"),
            chrono_tz::Europe::Lisbon,
            &[],
        )
        .unwrap()
        .into_iter()
        .map(|o| o.start)
        .collect();
        assert!(after.is_empty(), "{after:?}");
    }

    #[test]
    fn deleting_a_calendar_takes_its_events() {
        let c = db();
        let cal = own(&c, "Work");
        create_event(&c, input(cal, "Standup", "2026-12-15T09:30"), 1).unwrap();
        assert_eq!(calendar(&c, cal).unwrap().count, 1);
        delete_calendar(&c, cal).unwrap();
        assert_eq!(
            c.query_row("SELECT COUNT(*) FROM events", [], |r| r.get::<_, i64>(0))
                .unwrap(),
            0
        );
    }

    #[test]
    fn merging_moves_every_event_and_removes_the_calendar() {
        let c = db();
        let (club, mine) = (own(&c, "Climbing club"), own(&c, "Mine"));
        create_event(&c, input(mine, "Dentist", "2026-12-15T09:30"), 1).unwrap();
        let mut weekly = input(club, "Session", "2026-12-15T18:00");
        weekly.rule = Some(serde_json::from_str(r#"{"freq": "weekly"}"#).unwrap());
        let series = create_event(&c, weekly, 1).unwrap().id;
        let moved = create_event(&c, input(club, "Session", "2026-12-23T18:00"), 1)
            .unwrap()
            .id;
        c.execute(
            "UPDATE events SET recurrence_of = ?1, recurrence_id = '2026-12-22T18:00' WHERE id = ?2",
            [series, moved],
        )
        .unwrap();

        let into = merge_calendar(&c, club, mine, 5).unwrap();
        // The moved occurrence is part of its series.
        assert_eq!((into.id, into.count), (mine, 2));
        assert!(matches!(calendar(&c, club), Err(CalendarError::NotFound)));
        for id in [series, moved] {
            let e = event(&c, id).unwrap();
            assert_eq!((e.calendar, e.updated_at), (mine, 1));
        }
        assert_eq!(event(&c, moved).unwrap().recurrence_of, Some(series));
    }

    /// A phone that was away still names the calendar that's gone: what it made goes where the rest did.
    #[test]
    fn what_names_a_merged_calendar_goes_where_its_events_went() {
        let c = db();
        let (a, b, last) = (own(&c, "A"), own(&c, "B"), own(&c, "Last"));
        let e = create_event(&c, input(last, "Lunch", "2026-12-15T13:00"), 1)
            .unwrap()
            .id;
        merge_calendar(&c, a, b, 2).unwrap();
        merge_calendar(&c, b, last, 3).unwrap();
        for gone in [a, b] {
            let made = create_event(&c, input(gone, "Dentist", "2026-12-15T09:30"), 4).unwrap();
            assert_eq!(made.calendar, last);
            let p = serde_json::from_value(serde_json::json!({"calendar": gone})).unwrap();
            assert_eq!(change_event(&c, e, p, 4).unwrap().calendar, last);
        }
        // That one removed too, there's nowhere left for them.
        delete_calendar(&c, last).unwrap();
        assert!(create_event(&c, input(a, "Dentist", "2026-12-15T09:30"), 5).is_err());
    }

    #[test]
    fn a_link_merges_into_nuos_own_and_nothing_into_a_link() {
        let c = db();
        let mine = own(&c, "Mine");
        let link = |url: &str, tint: &str| create_link(&c, "Link", tint, url, 1).unwrap().id;
        let feed = link("https://example.com/a.ics", "sky");
        let portugal = link("holidays:PT", holidays::TINT);
        let e = create_event(&c, input(mine, "Match", "2026-12-15T18:00"), 1)
            .unwrap()
            .id;
        c.execute(
            "UPDATE events SET calendar_id = ?2 WHERE id = ?1",
            [e, feed],
        )
        .unwrap();

        assert!(matches!(
            merge_calendar(&c, mine, feed, 2),
            Err(CalendarError::ReadOnly(_))
        ));
        for (from, into) in [(mine, mine), (portugal, mine), (mine, 999)] {
            assert!(matches!(
                merge_calendar(&c, from, into, 2),
                Err(CalendarError::Invalid(_))
            ));
        }
        assert!(matches!(
            merge_calendar(&c, 999, mine, 2),
            Err(CalendarError::NotFound)
        ));
        // Refused, nothing moved.
        assert_eq!(event(&c, e).unwrap().calendar, feed);

        merge_calendar(&c, feed, mine, 2).unwrap();
        // Read-only before, the user's to change now.
        assert_eq!(own_event(&c, e).unwrap().calendar, mine);
    }

    #[test]
    fn a_repeating_task_is_ticked_off_one_occurrence_at_a_time() {
        let c = db();
        let cal = own(&c, "Personal");
        let patch = |v: serde_json::Value| serde_json::from_value::<EventPatch>(v).unwrap();
        let bins = create_event(
            &c,
            EventInput {
                task: true,
                rule: Some(serde_json::from_str(r#"{"freq": "weekly"}"#).unwrap()),
                ..input(cal, "Bins", "2027-01-04T09:00")
            },
            1,
        )
        .unwrap();
        let done = || -> Vec<(String, bool)> {
            occurrences(
                &c,
                day("2027-01-01"),
                day("2027-01-20"),
                chrono_tz::Europe::Lisbon,
                &[],
            )
            .unwrap()
            .into_iter()
            .map(|o| (o.start, o.done))
            .collect()
        };
        let tick = |v| change_event(&c, bins.id, patch(v), 2);
        let e = tick(serde_json::json!({"done": true, "occurrences": ["2027-01-11T09:00:00"]}))
            .unwrap();
        assert!(!e.done && e.done_on == ["2027-01-11T09:00"]);
        assert_eq!(
            done().iter().map(|(_, d)| *d).collect::<Vec<_>>(),
            [false, true, false]
        );
        // Which one has to be said, and has to be one.
        for bad in [
            serde_json::json!({"done": true}),
            serde_json::json!({"done": true, "occurrences": ["2027-01-12T09:00"]}),
            serde_json::json!({"occurrences": ["2027-01-11T09:00"]}),
        ] {
            assert!(
                matches!(tick(bad.clone()), Err(CalendarError::Invalid(_))),
                "{bad}"
            );
        }
        // The ticks move with the series, and turn with it.
        tick(serde_json::json!({"done": true, "occurrences": ["2027-01-18T09:00"]})).unwrap();
        tick(serde_json::json!({"start": "2027-01-05T10:00"})).unwrap();
        assert_eq!(done()[1], ("2027-01-12T10:00".into(), true));
        assert_eq!(
            done()[2],
            ("2027-01-19T10:00".into(), false),
            "not past the last ticked"
        );
        tick(serde_json::json!({"all_day": true})).unwrap();
        assert_eq!(done()[1], ("2027-01-12".into(), true));
        // Back on.
        tick(serde_json::json!({"done": false, "occurrences": ["2027-01-12"]})).unwrap();
        assert!(done().iter().all(|(_, d)| !d));
        // It stops repeating: its own tick is its first occurrence's; repeating again, back.
        tick(serde_json::json!({"done": true, "occurrences": ["2027-01-05"]})).unwrap();
        let e = tick(serde_json::json!({"rule": null})).unwrap();
        assert!(e.done && e.done_on.is_empty());
        // The only one left is its own.
        let other = serde_json::json!({"done": true, "occurrences": ["2027-01-06"]});
        assert!(tick(other).is_err());
        tick(serde_json::json!({"done": true, "occurrences": ["2027-01-05"]})).unwrap();
        let e = tick(serde_json::json!({"rule": {"freq": "daily"}})).unwrap();
        assert!(!e.done && e.done_on == ["2027-01-05"]);
        // Said not to be done as it stops repeating, it isn't.
        let e = tick(serde_json::json!({"rule": null, "done": false})).unwrap();
        assert!(!e.done);
        tick(serde_json::json!({"rule": {"freq": "daily"}})).unwrap();
        // As an event it has none, and can't.
        assert!(
            tick(serde_json::json!({"task": false, "done": true, "occurrences": ["2027-01-05"]}))
                .is_err()
        );
        let e = tick(serde_json::json!({"task": false, "done": false})).unwrap();
        assert!(e.done_on.is_empty());
    }

    /// A daily one done up to today and moved to tomorrow at another time still has all its days to do.
    #[test]
    fn moving_a_repeating_task_forward_leaves_what_is_to_come_undone() {
        let c = db();
        let cal = own(&c, "Personal");
        let patch = |v: serde_json::Value| serde_json::from_value::<EventPatch>(v).unwrap();
        let meds = create_event(
            &c,
            EventInput {
                task: true,
                rule: Some(serde_json::from_str(r#"{"freq": "daily"}"#).unwrap()),
                ..input(cal, "Meds", "2027-03-01T08:00")
            },
            1,
        )
        .unwrap();
        let days: Vec<String> = (1..=10).map(|d| format!("2027-03-{d:02}T08:00")).collect();
        let p = serde_json::json!({"done": true, "occurrences": days});
        change_event(&c, meds.id, patch(p), 2).unwrap();
        // Later the same day: the ones done stay done.
        let p = serde_json::json!({"start": "2027-03-01T09:00"});
        assert_eq!(
            change_event(&c, meds.id, patch(p), 3)
                .unwrap()
                .done_on
                .len(),
            10
        );
        let p = serde_json::json!({"start": "2027-03-11T09:00"});
        assert!(
            change_event(&c, meds.id, patch(p), 4)
                .unwrap()
                .done_on
                .is_empty()
        );
    }

    #[test]
    fn an_occurrence_moved_on_its_own_is_ticked_off_by_its_own_id() {
        let c = db();
        let cal = own(&c, "Personal");
        let bins = create_event(
            &c,
            EventInput {
                task: true,
                rule: Some(serde_json::from_str(r#"{"freq": "weekly"}"#).unwrap()),
                ..input(cal, "Bins", "2027-01-04T09:00")
            },
            1,
        )
        .unwrap();
        let moved = Event {
            id: bins.id + 1,
            uid: "moved@nuo".into(),
            start: "2027-01-12T09:00".into(),
            end: "2027-01-12T09:00".into(),
            rule: None,
            recurrence_of: Some(bins.id),
            recurrence_id: Some("2027-01-11T09:00".into()),
            ..bins.clone()
        };
        restore(&c, &moved).unwrap();
        let p = |v| serde_json::from_value::<EventPatch>(v).unwrap();
        let tick = serde_json::json!({"done": true, "occurrences": ["2027-01-11T09:00"]});
        let err = change_event(&c, bins.id, p(tick), 2)
            .unwrap_err()
            .to_string();
        assert!(err.contains(&format!("event {}", moved.id)), "{err}");
        let e = change_event(&c, moved.id, p(serde_json::json!({"done": true})), 2).unwrap();
        assert!(e.done);
    }

    #[test]
    fn a_repeating_task_ticked_off_whole_before_comes_back() {
        let c = Connection::open_in_memory().unwrap();
        let ticks = MIGRATIONS
            .iter()
            .position(|m| m.contains("ADD COLUMN done_on"))
            .unwrap();
        for m in &MIGRATIONS[..ticks] {
            c.execute_batch(m).unwrap();
        }
        for (id, rule) in [(1, "'{\"freq\":\"weekly\"}'"), (2, "NULL")] {
            c.execute_batch(&format!(
                "INSERT INTO events (id, calendar_id, uid, title, all_day, start, end, task, done, rule, created_at, updated_at)
                 VALUES ({id}, 1, 'u{id}', 'Bins', 0, '2027-01-04T09:00', '2027-01-04T09:00', 1, 1, {rule}, 1, 1)"
            ))
            .unwrap();
        }
        for m in &MIGRATIONS[ticks..] {
            c.execute_batch(m).unwrap();
        }
        let (weekly, once) = (event(&c, 1).unwrap(), event(&c, 2).unwrap());
        assert!(!weekly.done && weekly.done_on == ["2027-01-04T09:00"]);
        assert!(once.done && once.done_on.is_empty());
    }

    /// The app expands repeats and applies changes itself while the server is
    /// away: both are held to this fixture (the app in `CalendarCopyTest`).
    #[test]
    fn the_phones_fixture() {
        let path = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/calendar.json");
        let mut f: serde_json::Value =
            serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap();
        let c = db();
        let (one, two) = (own(&c, "One"), own(&c, "Two"));
        let ours = |id: i64| if id == 1 { one } else { two };
        for e in f["events"].as_array().unwrap() {
            let mut e = e.clone();
            e["calendar"] = ours(e["calendar"].as_i64().unwrap()).into();
            e["uid"] = format!("{}@nuo", e["id"]).into();
            e["updated_at"] = 0.into();
            for (k, v) in [
                ("task", false.into()),
                ("done", false.into()),
                ("reminders", serde_json::json!([])),
            ] {
                if e.get(k).is_none() {
                    e[k] = v;
                }
            }
            restore(&c, &serde_json::from_value(e).unwrap()).unwrap();
        }
        let home: chrono_tz::Tz = f["home"].as_str().unwrap().parse().unwrap();
        let ranges = f["ranges"].clone();
        let write = std::env::var_os("NUO_WRITE_FIXTURE").is_some();
        for step in f["steps"].as_array_mut().unwrap() {
            let id = step["change"]["id"].as_i64().unwrap_or(0);
            match step["change"]["op"].as_str() {
                Some("change") => {
                    let mut p: EventPatch =
                        serde_json::from_value(step["change"]["patch"].clone()).unwrap();
                    p.calendar = p.calendar.map(ours);
                    change_event(&c, id, p, 1).unwrap();
                }
                Some("delete") => delete_event(&c, id, 1).unwrap(),
                _ => {}
            }
            let shows: Vec<Vec<String>> = ranges
                .as_array()
                .unwrap()
                .iter()
                .map(|r| {
                    let d = |i: usize| day(r[i].as_str().unwrap());
                    occurrences(&c, d(0), d(1), home, &[])
                        .unwrap()
                        .into_iter()
                        .map(|o| {
                            format!(
                                "{} c{} {}..{} first {}{}",
                                o.id,
                                if o.calendar == one { 1 } else { 2 },
                                o.start,
                                o.end,
                                o.first_start.as_deref().unwrap_or("-"),
                                if o.done { " done" } else { "" }
                            )
                        })
                        .collect()
                })
                .collect();
            let shows = serde_json::to_value(shows).unwrap();
            if write {
                step["shows"] = shows;
            } else {
                assert_eq!(step["shows"], shows, "after {}", step["change"]);
            }
        }
        if write {
            std::fs::write(path, serde_json::to_string_pretty(&f).unwrap() + "\n").unwrap();
        }
    }
}
