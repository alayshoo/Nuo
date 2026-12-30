//! The user's notes, plain notes and lists, kept in the calendar
//! vault because a note can be linked to the calendar's events.
//!
//! A note is a title and either text or a list of lines, each ticked or not.
//! It can have a colour, be pinned, and live on one of three shelves: the
//! notes themselves, the archive, or the bin, where it stays for
//! [`BIN_DAYS`] days before it goes for good.
//!
//! A link goes both ways and binds neither side: the note lists the events
//! it's linked to, and each event shows the note. It names an event by its
//! id, a repeating one once for all its occurrences. Deleting the event
//! drops the link (a trigger on `events`); deleting the note drops its links.
//! Only events there are get linked: an id the server doesn't have (one the
//! app made offline and hasn't sent, or one deleted since) is left out. The
//! app waits for the calendar to send an event before a note linking to it.
//!
//! Two devices can change the same note without seeing each other's change.
//! So a change to its words says what they were where it was made ([`Was`]).
//! If the note says something else by now, nothing is lost: lists are merged
//! line by line, and of a title or text, the one arriving takes the note and
//! the one it would have replaced becomes a note of its own beside it.

use crate::parcels::{self, Parcel, ParcelInput};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Deserializer, Serialize};

/// Appended to the calendar vault's migrations (see `calendar::MIGRATIONS`).
pub const SCHEMA: &str = "
    -- AUTOINCREMENT: the app keeps the server's ids for notes made offline, so ids are never reused.
    CREATE TABLE notes (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        key TEXT UNIQUE,            -- the app's own name for a note it made, so one sent twice is made once
        title TEXT NOT NULL DEFAULT '',
        body TEXT NOT NULL DEFAULT '',
        items TEXT NOT NULL DEFAULT '[]',   -- JSON: [{text, done}]; a list when there are any
        tint TEXT,
        pinned INTEGER NOT NULL DEFAULT 0,
        shelf TEXT NOT NULL DEFAULT 'notes' CHECK (shelf IN ('notes', 'archive', 'trash')),
        by_nuo INTEGER NOT NULL DEFAULT 0,
        trashed_at INTEGER,         -- ms: when it went in the bin
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
    );
    CREATE TABLE note_links (
        note_id INTEGER NOT NULL REFERENCES notes(id) ON DELETE CASCADE,
        event_id INTEGER NOT NULL,  -- checked on writing; the trigger below drops links to deleted events
        PRIMARY KEY (note_id, event_id)
    );
    CREATE INDEX note_links_event ON note_links(event_id);
    -- An event deleted, its links go with it, however it went (a calendar deleted takes its events).
    CREATE TRIGGER note_links_event_gone AFTER DELETE ON events BEGIN
        DELETE FROM note_links WHERE event_id = OLD.id;
    END";

/// How long a note stays in the bin.
pub const BIN_DAYS: i64 = 7;
pub const MAX_TITLE_CHARS: usize = 1_000;
pub const MAX_BODY_CHARS: usize = 20_000;
pub const MAX_ITEMS: usize = 1_000;
pub const MAX_ITEM_CHARS: usize = 1_000;
pub const MAX_LINKS: usize = 100;

#[derive(Debug, thiserror::Error)]
pub enum NoteError {
    #[error("{0}")]
    Invalid(String),
    #[error("not found")]
    NotFound,
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

fn invalid(s: impl Into<String>) -> NoteError {
    NoteError::Invalid(s.into())
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Item {
    pub text: String,
    #[serde(default)]
    pub done: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Note {
    pub id: i64,
    pub title: String,
    pub body: String,
    pub items: Vec<Item>,
    pub tint: Option<String>,
    pub pinned: bool,
    pub shelf: String,
    pub by_nuo: bool,
    /// The events it's linked to, by id, in the order they were linked.
    pub events: Vec<i64>,
    /// The parcel it follows, if any.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parcel: Option<Parcel>,
    pub created_at: i64,
    pub updated_at: i64,
}

#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NoteInput {
    #[serde(default, deserialize_with = "title")]
    pub title: String,
    #[serde(default)]
    pub body: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub items: Vec<Item>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tint: Option<String>,
    #[serde(default)]
    pub pinned: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shelf: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub events: Vec<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parcel: Option<ParcelInput>,
}

/// What changes: a field left out stays as it is; `tint: null` takes the colour off, `parcel: null` stops tracking it.
#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NotePatch {
    #[serde(
        default,
        deserialize_with = "title_present",
        skip_serializing_if = "Option::is_none"
    )]
    pub title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub body: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub items: Option<Vec<Item>>,
    #[serde(
        default,
        deserialize_with = "present",
        skip_serializing_if = "Option::is_none"
    )]
    pub tint: Option<Option<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pinned: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shelf: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub events: Option<Vec<i64>>,
    #[serde(
        default,
        deserialize_with = "present",
        skip_serializing_if = "Option::is_none"
    )]
    pub parcel: Option<Option<ParcelInput>>,
    /// What the words it changes were before, on the device that changed
    /// them. Read by [`change`]; without it, the change just replaces them.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub was: Option<Was>,
}

/// A note's words as a device last had them, those a patch changes.
#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Was {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub body: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub items: Option<Vec<Item>>,
}

impl NotePatch {
    pub fn is_empty(&self) -> bool {
        *self == NotePatch::default()
    }
}

fn present<'de, T: Deserialize<'de>, D: Deserializer<'de>>(
    d: D,
) -> Result<Option<Option<T>>, D::Error> {
    Option::<T>::deserialize(d).map(Some)
}

/// A title is one line: any line breaks in it become spaces.
fn one_line(s: String) -> String {
    let breaks = |c: char| {
        matches!(
            c,
            '\n' | '\r' | '\u{b}' | '\u{c}' | '\u{85}' | '\u{2028}' | '\u{2029}'
        )
    };
    if !s.contains(breaks) {
        return s;
    }
    let lines: Vec<&str> = s
        .split(breaks)
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .collect();
    lines.join(" ")
}

fn title<'de, D: Deserializer<'de>>(d: D) -> Result<String, D::Error> {
    String::deserialize(d).map(one_line)
}

fn title_present<'de, D: Deserializer<'de>>(d: D) -> Result<Option<String>, D::Error> {
    Ok(Option::<String>::deserialize(d)?.map(one_line))
}

fn chars(s: &str) -> usize {
    s.chars().count()
}

fn check_text(s: &str, max: usize, what: &str) -> Result<(), NoteError> {
    if chars(s) > max {
        return Err(invalid(format!("{what}: up to {max} characters")));
    }
    Ok(())
}

fn check_items(items: &[Item]) -> Result<(), NoteError> {
    if items.len() > MAX_ITEMS {
        return Err(invalid(format!("items: up to {MAX_ITEMS}")));
    }
    for i in items {
        check_text(&i.text, MAX_ITEM_CHARS, "an item")?;
    }
    Ok(())
}

fn check_tint(t: &Option<String>) -> Result<(), NoteError> {
    match t {
        Some(t) if !crate::calendar::TINTS.contains(&t.as_str()) => Err(invalid(format!(
            "tint: one of {}",
            crate::calendar::TINTS.join(", ")
        ))),
        _ => Ok(()),
    }
}

fn check_shelf(s: &str) -> Result<(), NoteError> {
    match s {
        "notes" | "archive" | "trash" => Ok(()),
        _ => Err(invalid("shelf: notes, archive or trash")),
    }
}

/// Whether note `was` is pinned once changed by `p` onto `shelf`, and its parcel then.
///
/// Tracking a parcel pins a note on the wall, and stopping puts back how it
/// was. Once the user pins or unpins it meanwhile, the parcel leaves the pin
/// alone for good. One back on the wall with its parcel, from the archive or
/// the bin, is pinned for it again.
fn followed(was: &Note, p: &NotePatch, shelf: &str) -> Result<(bool, Option<Parcel>), NoteError> {
    let live = was.parcel.as_ref().and_then(|x| x.was_pinned);
    let (pinned, parcel) = match &p.parcel {
        Some(Some(i)) => {
            let mut i = i.check().map_err(invalid)?;
            // The note as it is here says how it was, not a device that may not have heard.
            i.was_pinned = None;
            let x = i.onto(was.parcel.as_ref(), was.pinned);
            // The same one again, as with its postcode added, leaves the pin as it is.
            let new = was.parcel.as_ref().is_none_or(|w| w.number != x.number);
            let pin = new && shelf == "notes";
            (p.pinned.unwrap_or(pin || was.pinned), Some(x))
        }
        Some(None) => {
            let before = live.filter(|_| shelf == "notes");
            (p.pinned.or(before).unwrap_or(was.pinned), None)
        }
        None => {
            let mut x = was.parcel.clone();
            // With a move (into the bin and back) it's not the user's own pinning. Pinned
            // already, for the parcel, it's still theirs: a device that hadn't heard sent it.
            if let (Some(_), Some(x), true) = (p.pinned, &mut x, shelf == was.shelf) {
                x.was_pinned = None;
            }
            let back = was.shelf != "notes" && shelf == "notes" && live.is_some();
            // Off the wall, it isn't pinned for its parcel.
            let left = was.shelf == "notes" && shelf != "notes" && live.is_some();
            (p.pinned.unwrap_or((was.pinned && !left) || back), x)
        }
    };
    Ok((pinned && shelf != "trash", parcel))
}

/// The links as kept: each once, in order.
fn check_events(events: &[i64]) -> Result<Vec<i64>, NoteError> {
    let mut out: Vec<i64> = Vec::new();
    for e in events {
        if !out.contains(e) {
            out.push(*e);
        }
    }
    if out.len() > MAX_LINKS {
        return Err(invalid(format!("events: up to {MAX_LINKS}")));
    }
    Ok(out)
}

fn check_key(key: &str) -> Result<&str, NoteError> {
    let sound = (8..=64).contains(&key.len())
        && key.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-');
    sound
        .then_some(key)
        .ok_or_else(|| invalid("key: 8 to 64 letters, digits and dashes"))
}

const SELECT: &str =
    "SELECT id, title, body, items, tint, pinned, shelf, by_nuo, created_at, updated_at FROM notes";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Note> {
    let items: String = r.get(3)?;
    Ok(Note {
        id: r.get(0)?,
        title: one_line(r.get(1)?),
        body: r.get(2)?,
        items: serde_json::from_str(&items).unwrap_or_default(),
        tint: r.get(4)?,
        pinned: r.get(5)?,
        shelf: r.get(6)?,
        by_nuo: r.get(7)?,
        events: Vec::new(),
        parcel: None,
        created_at: r.get(8)?,
        updated_at: r.get(9)?,
    })
}

fn links_of(c: &Connection, id: i64) -> rusqlite::Result<Vec<i64>> {
    let mut s =
        c.prepare_cached("SELECT event_id FROM note_links WHERE note_id = ?1 ORDER BY rowid")?;
    s.query_map([id], |r| r.get(0))?.collect()
}

/// Links the note to these events, those still there: a link asked for before
/// its event was deleted (an approval, an undo) doesn't bring it back.
fn set_links(c: &Connection, id: i64, events: &[i64]) -> rusqlite::Result<()> {
    c.execute("DELETE FROM note_links WHERE note_id = ?1", [id])?;
    let mut s = c.prepare_cached(
        "INSERT OR IGNORE INTO note_links (note_id, event_id) SELECT ?1, id FROM events WHERE id = ?2",
    )?;
    for e in events {
        s.execute(params![id, e])?;
    }
    Ok(())
}

pub fn note(c: &Connection, id: i64) -> Result<Note, NoteError> {
    let mut n = c
        .query_row(&format!("{SELECT} WHERE id = ?1"), [id], row)
        .optional()?
        .ok_or(NoteError::NotFound)?;
    n.events = links_of(c, id)?;
    n.parcel = parcels::of_note(c, id)?;
    Ok(n)
}

/// Empties the bin of what has been there [`BIN_DAYS`] days.
pub fn empty_old_bin(c: &Connection, now: i64) -> rusqlite::Result<usize> {
    c.execute(
        "DELETE FROM notes WHERE shelf = 'trash' AND trashed_at IS NOT NULL AND trashed_at <= ?1",
        [now - BIN_DAYS * 24 * 60 * 60 * 1000],
    )
}

/// Every note, the bin's too, the latest changed first.
pub fn notes(c: &Connection) -> rusqlite::Result<Vec<Note>> {
    let mut s = c.prepare_cached(&format!("{SELECT} ORDER BY updated_at DESC, id DESC"))?;
    let mut all: Vec<Note> = s.query_map([], row)?.collect::<Result<_, _>>()?;
    let mut links = c.prepare_cached("SELECT note_id, event_id FROM note_links ORDER BY rowid")?;
    let mut by: std::collections::HashMap<i64, Vec<i64>> = std::collections::HashMap::new();
    for r in links.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?)))? {
        let (n, e) = r?;
        by.entry(n).or_default().push(e);
    }
    let mut parcels = parcels::all(c)?;
    for n in &mut all {
        n.events = by.remove(&n.id).unwrap_or_default();
        n.parcel = parcels.remove(&n.id);
    }
    Ok(all)
}

/// Makes a note, only once for each `key`: asked again, as when the first
/// answer got lost on its way, it's the note made then, as it is now.
pub fn create_once(
    c: &Connection,
    i: NoteInput,
    key: Option<&str>,
    by_nuo: bool,
    now: i64,
) -> Result<Note, NoteError> {
    if let Some(key) = key {
        check_key(key)?;
        if let Some(id) = c
            .query_row("SELECT id FROM notes WHERE key = ?1", [key], |r| {
                r.get::<_, i64>(0)
            })
            .optional()?
        {
            return note(c, id);
        }
    }
    let tx = c.unchecked_transaction()?;
    let id = match insert(&tx, &i, key, by_nuo, now) {
        // The same key made by a call at the same moment: that note.
        Err(NoteError::Db(rusqlite::Error::SqliteFailure(f, _)))
            if key.is_some() && f.code == rusqlite::ErrorCode::ConstraintViolation =>
        {
            drop(tx);
            c.query_row("SELECT id FROM notes WHERE key = ?1", [key], |r| r.get(0))?
        }
        r => {
            let id = r?;
            tx.commit()?;
            id
        }
    };
    note(c, id)
}

/// Makes a note inside a transaction already open; its id.
pub fn insert(
    tx: &Connection,
    i: &NoteInput,
    key: Option<&str>,
    by_nuo: bool,
    now: i64,
) -> Result<i64, NoteError> {
    let (shelf, events) = check_input(i)?;
    let parcel = new_parcel(i)?;
    tx.execute(
        "INSERT INTO notes (key, title, body, items, tint, pinned, shelf, by_nuo, trashed_at, created_at, updated_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?10)",
        params![
            key,
            i.title,
            i.body,
            serde_json::to_string(&i.items).expect("items serialize"),
            i.tint,
            (i.pinned || (parcel.is_some() && shelf == "notes")) && shelf != "trash",
            shelf,
            by_nuo,
            (shelf == "trash").then_some(now),
            now,
        ],
    )?;
    let id = tx.last_insert_rowid();
    set_links(tx, id, &events)?;
    if parcel.is_some() {
        parcels::put(tx, id, parcel.as_ref(), now)?;
    }
    Ok(id)
}

/// The parcel a new note comes with, checked.
pub fn new_parcel(i: &NoteInput) -> Result<Option<Parcel>, NoteError> {
    let Some(p) = &i.parcel else { return Ok(None) };
    Ok(Some(p.check().map_err(invalid)?.onto(None, i.pinned)))
}

/// Checks a new note: where it goes, and its links as kept.
pub fn check_input(i: &NoteInput) -> Result<(String, Vec<i64>), NoteError> {
    check_text(&i.title, MAX_TITLE_CHARS, "title")?;
    check_text(&i.body, MAX_BODY_CHARS, "body")?;
    check_items(&i.items)?;
    check_tint(&i.tint)?;
    let shelf = i.shelf.clone().unwrap_or_else(|| "notes".into());
    check_shelf(&shelf)?;
    new_parcel(i)?;
    Ok((shelf, check_events(&i.events)?))
}

/// Note `n` as the patch would leave it, checked; its times as they are.
pub fn patched(n: &Note, p: &NotePatch) -> Result<Note, NoteError> {
    if let Some(t) = &p.title {
        check_text(t, MAX_TITLE_CHARS, "title")?;
    }
    if let Some(b) = &p.body {
        check_text(b, MAX_BODY_CHARS, "body")?;
    }
    if let Some(i) = &p.items {
        check_items(i)?;
    }
    if let Some(t) = &p.tint {
        check_tint(t)?;
    }
    if let Some(s) = &p.shelf {
        check_shelf(s)?;
    }
    let shelf = p.shelf.clone().unwrap_or_else(|| n.shelf.clone());
    let (pinned, parcel) = followed(n, p, &shelf)?;
    Ok(Note {
        title: p.title.clone().unwrap_or_else(|| n.title.clone()),
        body: p.body.clone().unwrap_or_else(|| n.body.clone()),
        items: p.items.clone().unwrap_or_else(|| n.items.clone()),
        tint: p.tint.clone().unwrap_or_else(|| n.tint.clone()),
        pinned,
        parcel,
        events: match &p.events {
            Some(e) => check_events(e)?,
            None => n.events.clone(),
        },
        shelf,
        ..n.clone()
    })
}

/// Puts a note back exactly as it was, links and all, as when a change is undone.
pub fn restore(c: &Connection, n: &Note, now: i64) -> rusqlite::Result<()> {
    c.execute(
        "INSERT INTO notes (id, title, body, items, tint, pinned, shelf, by_nuo, trashed_at, created_at, updated_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
         ON CONFLICT(id) DO UPDATE SET title = excluded.title, body = excluded.body, items = excluded.items,
            tint = excluded.tint, pinned = excluded.pinned, shelf = excluded.shelf, by_nuo = excluded.by_nuo,
            trashed_at = CASE WHEN excluded.shelf = 'trash' THEN COALESCE(notes.trashed_at, excluded.trashed_at) END,
            created_at = excluded.created_at, updated_at = excluded.updated_at",
        params![
            n.id,
            n.title,
            n.body,
            serde_json::to_string(&n.items).expect("items serialize"),
            n.tint,
            n.pinned,
            n.shelf,
            n.by_nuo,
            (n.shelf == "trash").then_some(now),
            n.created_at,
            now,
        ],
    )?;
    parcels::restore(c, n.id, n.parcel.as_ref(), now)?;
    set_links(c, n.id, &n.events)
}

/// Links note `id` to event `event` too, if it isn't already.
pub fn add_link(c: &Connection, id: i64, event: i64) -> rusqlite::Result<()> {
    c.execute(
        "INSERT OR IGNORE INTO note_links (note_id, event_id) SELECT ?1, id FROM events WHERE id = ?2",
        params![id, event],
    )?;
    Ok(())
}

/// The notes linked to event `event`, by id.
pub fn linked_to(c: &Connection, event: i64) -> rusqlite::Result<Vec<i64>> {
    let mut s =
        c.prepare_cached("SELECT note_id FROM note_links WHERE event_id = ?1 ORDER BY rowid")?;
    s.query_map([event], |r| r.get(0))?.collect()
}

/// Every link, as event → the notes linked to it (id and title), for reading the calendar.
pub fn links_by_event(
    c: &Connection,
) -> rusqlite::Result<std::collections::HashMap<i64, Vec<(i64, String)>>> {
    let mut s = c.prepare_cached(
        "SELECT l.event_id, n.id, n.title FROM note_links l JOIN notes n ON n.id = l.note_id
         WHERE n.shelf != 'trash' ORDER BY l.rowid",
    )?;
    let mut out: std::collections::HashMap<i64, Vec<(i64, String)>> = Default::default();
    for r in s.query_map([], |r| {
        Ok((
            r.get::<_, i64>(0)?,
            r.get::<_, i64>(1)?,
            r.get::<_, String>(2)?,
        ))
    })? {
        let (e, n, t) = r?;
        out.entry(e).or_default().push((n, one_line(t)));
    }
    Ok(out)
}

/// Lines by their text, a repeated one told apart by which it is.
fn lines(items: &[Item]) -> Vec<((&str, usize), bool)> {
    let mut seen: std::collections::HashMap<&str, usize> = Default::default();
    items
        .iter()
        .map(|i| {
            let nth = seen.entry(&i.text).or_default();
            *nth += 1;
            ((i.text.as_str(), *nth), i.done)
        })
        .collect()
}

/// `new`, a list changed from `was` on one device, with what changed since on
/// the server, where it's `now`: lines added there go at the end, lines
/// deleted there go, and ticks made there stay. A line reworded on both comes
/// out as both. None when it can't be merged: a list made from text or turned
/// into it, or too long.
fn merged(was: &[Item], now: &[Item], new: &[Item]) -> Option<Vec<Item>> {
    if was.is_empty() || now.is_empty() || new.is_empty() {
        return None;
    }
    let before: std::collections::HashMap<_, _> = lines(was).into_iter().collect();
    let there: std::collections::HashMap<_, _> = lines(now).into_iter().collect();
    let here = lines(new);
    let mut out: Vec<Item> = here
        .iter()
        .filter(|(line, done)| {
            // Gone there and untouched here: gone. Ticked or not here since, it stays.
            there.contains_key(line) || before.get(line) != Some(done)
        })
        .map(|(line, done)| Item {
            text: line.0.into(),
            done: match (before.get(line), there.get(line)) {
                (Some(was), Some(now)) if was == done => *now,
                _ => *done,
            },
        })
        .collect();
    let here: std::collections::HashSet<_> = here.into_iter().map(|(line, _)| line).collect();
    out.extend(
        lines(now)
            .into_iter()
            .filter(|(line, _)| !before.contains_key(line) && !here.contains(line))
            .map(|((text, _), done)| Item {
                text: text.into(),
                done,
            }),
    );
    (!out.is_empty() && out.len() <= MAX_ITEMS).then_some(out)
}

/// Fits the patch to the note as it is now, if its words changed since the
/// patch was made. True if the note's own version has to be kept beside it.
fn settle(n: &Note, p: &mut NotePatch) -> bool {
    let Some(was) = p.was.take() else {
        return false;
    };
    // Changed on both sides, and not to the same.
    fn clash<T: PartialEq>(was: &Option<T>, now: &T, new: &Option<T>) -> bool {
        matches!((was, new), (Some(was), Some(new)) if now != was && now != new)
    }
    let mut keep = clash(&was.title, &n.title, &p.title) || clash(&was.body, &n.body, &p.body);
    if clash(&was.items, &n.items, &p.items)
        && let (Some(before), Some(new)) = (&was.items, &p.items)
    {
        match merged(before, &n.items, new) {
            Some(items) => p.items = Some(items),
            None => keep = true,
        }
    }
    // Made a list on one device and given text on the other: with lines in it
    // a note's text doesn't show, so it takes what this patch brings, and what
    // it had goes in the note kept beside.
    let text = !p.body.as_ref().unwrap_or(&n.body).is_empty();
    let lines = !p.items.as_ref().unwrap_or(&n.items).is_empty();
    if text && lines && (n.body.is_empty() || n.items.is_empty()) {
        let brings_text = p.body.as_ref().is_some_and(|b| !b.is_empty());
        let brings_lines = p.items.as_ref().is_some_and(|i| !i.is_empty());
        match (brings_text, brings_lines) {
            (true, false) => p.items = Some(Vec::new()),
            (false, true) => p.body = Some(String::new()),
            _ => return keep,
        }
        keep = true;
    }
    keep
}

const OTHER: &str = " (other version)";

/// Puts the note as it is now in a note of its own, before a change replaces its words.
fn keep_beside(c: &Connection, n: &Note, now: i64) -> Result<(), NoteError> {
    let title: String = n
        .title
        .chars()
        .take(MAX_TITLE_CHARS - OTHER.len())
        .collect();
    let copy = NoteInput {
        title: format!("{title}{OTHER}").trim_start().into(),
        body: n.body.clone(),
        items: n.items.clone(),
        tint: n.tint.clone(),
        pinned: false,
        shelf: Some(n.shelf.clone()),
        events: n.events.clone(),
        // Its parcel stays with the note itself: it's followed once.
        parcel: None,
    };
    insert(c, &copy, None, n.by_nuo, now)?;
    Ok(())
}

/// Changes a note: only what the patch has. Into the bin, it's unpinned and its time there starts.
/// Words changed meanwhile by another device aren't lost (see [`NotePatch::was`]).
pub fn change(
    c: &Connection,
    id: i64,
    mut p: NotePatch,
    by_nuo: bool,
    now: i64,
) -> Result<Note, NoteError> {
    // Immediate: another device's change can't come between reading the note and writing it.
    let tx = rusqlite::Transaction::new_unchecked(c, rusqlite::TransactionBehavior::Immediate)?;
    if p.was.is_some() {
        let n = note(&tx, id)?;
        if settle(&n, &mut p) {
            keep_beside(&tx, &n, now)?;
        }
    }
    update(&tx, id, &p, by_nuo, now)?;
    tx.commit()?;
    note(c, id)
}

/// Changes a note inside a transaction already open.
pub fn update(
    c: &Connection,
    id: i64,
    p: &NotePatch,
    by_nuo: bool,
    now: i64,
) -> Result<(), NoteError> {
    let was = note(c, id)?;
    if let Some(t) = &p.title {
        check_text(t, MAX_TITLE_CHARS, "title")?;
    }
    if let Some(b) = &p.body {
        check_text(b, MAX_BODY_CHARS, "body")?;
    }
    if let Some(i) = &p.items {
        check_items(i)?;
    }
    if let Some(t) = &p.tint {
        check_tint(t)?;
    }
    if let Some(s) = &p.shelf {
        check_shelf(s)?;
    }
    let events = p.events.as_deref().map(check_events).transpose()?;
    let shelf = p.shelf.clone().unwrap_or_else(|| was.shelf.clone());
    let trashed = if shelf == "trash" && was.shelf != "trash" {
        Some(now)
    } else if shelf == "trash" {
        c.query_row("SELECT trashed_at FROM notes WHERE id = ?1", [id], |r| {
            r.get(0)
        })?
    } else {
        None
    };
    let (pinned, parcel) = followed(&was, p, &shelf)?;
    c.execute(
        "UPDATE notes SET title = ?2, body = ?3, items = ?4, tint = ?5, pinned = ?6, shelf = ?7, trashed_at = ?8,
            by_nuo = ?9, updated_at = ?10 WHERE id = ?1",
        params![
            id,
            p.title.as_ref().unwrap_or(&was.title),
            p.body.as_ref().unwrap_or(&was.body),
            serde_json::to_string(p.items.as_ref().unwrap_or(&was.items)).expect("items serialize"),
            p.tint.clone().unwrap_or(was.tint.clone()),
            pinned,
            shelf,
            trashed,
            if changes_words(&was, p) { by_nuo } else { was.by_nuo },
            now,
        ],
    )?;
    if let Some(e) = &events {
        set_links(c, id, e)?;
    }
    if parcel != was.parcel || p.parcel.is_some() {
        parcels::put(c, id, parcel.as_ref(), now)?;
    }
    Ok(())
}

/// Whether the user rewrote it: then it's no longer Nuo's words.
/// Whether the patch rewrites the note's words: then they're whoever wrote
/// them now. Pinning, colour, where it is, links or a tick leave them whose they were.
fn changes_words(was: &Note, p: &NotePatch) -> bool {
    let lines = |items: &[Item]| items.iter().map(|i| i.text.clone()).collect::<Vec<_>>();
    p.title.as_ref().is_some_and(|t| *t != was.title)
        || p.body.as_ref().is_some_and(|b| *b != was.body)
        || p.items
            .as_ref()
            .is_some_and(|i| lines(i) != lines(&was.items))
}

/// Deletes a note for good, and its links.
pub fn delete(c: &Connection, id: i64) -> Result<(), NoteError> {
    if c.execute("DELETE FROM notes WHERE id = ?1", [id])? == 0 {
        return Err(NoteError::NotFound);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn vault() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("PRAGMA foreign_keys = ON").unwrap();
        for m in crate::calendar::MIGRATIONS {
            c.execute_batch(m).unwrap();
        }
        c
    }

    fn input(title: &str) -> NoteInput {
        NoteInput {
            title: title.into(),
            ..Default::default()
        }
    }

    fn patch(json: &str) -> NotePatch {
        serde_json::from_str(json).unwrap()
    }

    #[test]
    fn made_once_per_key() {
        let c = vault();
        let a = create_once(&c, input("Groceries"), Some("note-key-0001"), false, 1).unwrap();
        let b = create_once(&c, input("Something else"), Some("note-key-0001"), false, 2).unwrap();
        assert_eq!(a.id, b.id);
        assert_eq!(b.title, "Groceries");
        assert_eq!(notes(&c).unwrap().len(), 1);
        assert!(create_once(&c, input("x"), Some("bad key!"), false, 3).is_err());
    }

    #[test]
    fn a_title_is_one_line() {
        let c = vault();
        let i = serde_json::from_str(r#"{"title":"Porto\nin spring ","body":"a\nb"}"#).unwrap();
        let n = create_once(&c, i, None, false, 1).unwrap();
        assert_eq!((&*n.title, &*n.body), ("Porto in spring", "a\nb"));
        let n = change(
            &c,
            n.id,
            patch(r#"{"title":"Porto\r\n\r\nin May"}"#),
            false,
            2,
        )
        .unwrap();
        assert_eq!(n.title, "Porto in May");
        // One kept from before titles were held to a line.
        c.execute("UPDATE notes SET title = 'Old' || char(10) || 'one'", [])
            .unwrap();
        assert_eq!(note(&c, n.id).unwrap().title, "Old one");
    }

    #[test]
    fn patch_changes_only_what_it_has() {
        let c = vault();
        let n = create_once(
            &c,
            NoteInput {
                title: "Groceries".into(),
                items: vec![Item {
                    text: "Eggs".into(),
                    done: false,
                }],
                tint: Some("sage".into()),
                pinned: true,
                ..Default::default()
            },
            None,
            false,
            1,
        )
        .unwrap();
        let n2 = change(
            &c,
            n.id,
            patch(r#"{"items":[{"text":"Eggs","done":true}]}"#),
            false,
            2,
        )
        .unwrap();
        assert_eq!(n2.title, "Groceries");
        assert_eq!(n2.tint.as_deref(), Some("sage"));
        assert!(n2.items[0].done);
        let n3 = change(&c, n.id, patch(r#"{"tint":null}"#), false, 3).unwrap();
        assert_eq!(n3.tint, None);
        assert!(change(&c, n.id, patch(r#"{"tint":"neon"}"#), false, 4).is_err());
        assert!(serde_json::from_str::<NotePatch>(r#"{"colour":"x"}"#).is_err());
    }

    #[test]
    fn the_bin_unpins_and_empties_after_a_week() {
        let c = vault();
        let n = create_once(
            &c,
            NoteInput {
                pinned: true,
                ..input("Old")
            },
            None,
            false,
            0,
        )
        .unwrap();
        let day = 24 * 60 * 60 * 1000;
        let binned = change(&c, n.id, patch(r#"{"shelf":"trash"}"#), false, day).unwrap();
        assert!(!binned.pinned);
        // Changed again in the bin, its week doesn't start over.
        change(&c, n.id, patch(r#"{"title":"Old!"}"#), false, 5 * day).unwrap();
        assert_eq!(empty_old_bin(&c, 7 * day).unwrap(), 0);
        assert_eq!(empty_old_bin(&c, 8 * day).unwrap(), 1);
        assert!(matches!(note(&c, n.id), Err(NoteError::NotFound)));
        // Put back before then, it stays.
        let m = create_once(&c, input("Kept"), None, false, 0).unwrap();
        change(&c, m.id, patch(r#"{"shelf":"trash"}"#), false, day).unwrap();
        change(&c, m.id, patch(r#"{"shelf":"notes"}"#), false, 2 * day).unwrap();
        assert_eq!(empty_old_bin(&c, 30 * day).unwrap(), 0);
    }

    #[test]
    fn links_go_when_the_event_goes() {
        let c = vault();
        let e = |title: &str| {
            crate::calendar::create_event(
                &c,
                serde_json::from_value(serde_json::json!({
                    "calendar": 1, "title": title, "all_day": true, "start": "2026-12-31", "end": "2026-12-31"
                }))
                .unwrap(),
                1,
            )
            .unwrap()
            .id
        };
        let (a, b) = (e("Porto trip"), e("Pack"));
        let n = create_once(
            &c,
            NoteInput {
                events: vec![a, b, a, -7],
                ..input("Porto")
            },
            None,
            false,
            1,
        )
        .unwrap();
        // Each once, and only to events there are.
        assert_eq!(n.events, vec![a, b]);
        crate::calendar::delete_event(&c, a, 2).unwrap();
        assert_eq!(note(&c, n.id).unwrap().events, vec![b]);
        let n2 = change(&c, n.id, patch(&format!(r#"{{"events":[{b}]}}"#)), false, 3).unwrap();
        assert_eq!(n2.events, vec![b]);
        // The calendar deleted, its events' links go too.
        crate::calendar::delete_calendar(&c, 1).unwrap();
        assert_eq!(note(&c, n.id).unwrap().events, Vec::<i64>::new());
        delete(&c, n.id).unwrap();
        assert!(matches!(delete(&c, n.id), Err(NoteError::NotFound)));
    }

    #[test]
    fn nuo_s_words_until_the_user_rewrites_them() {
        let c = vault();
        let n = create_once(&c, input("From Nuo"), None, true, 1).unwrap();
        assert!(n.by_nuo);
        assert!(
            change(&c, n.id, patch(r#"{"pinned":true}"#), false, 2)
                .unwrap()
                .by_nuo
        );
        assert!(
            !change(&c, n.id, patch(r#"{"title":"Mine now"}"#), false, 3)
                .unwrap()
                .by_nuo
        );
    }

    fn list(lines: &[&str]) -> Vec<Item> {
        // "x Eggs" is ticked.
        lines
            .iter()
            .map(|l| Item {
                text: l.trim_start_matches("x ").into(),
                done: l.starts_with("x "),
            })
            .collect()
    }

    #[test]
    fn text_changed_on_two_devices_is_kept_twice() {
        let c = vault();
        let n = create_once(&c, input("Trip"), None, false, 1).unwrap();
        let body = |was: &str, new: &str| {
            patch(&serde_json::json!({"body": new, "was": {"body": was}}).to_string())
        };
        change(&c, n.id, body("", "From the laptop"), false, 2).unwrap();
        // The phone had the empty one.
        let now = change(&c, n.id, body("", "From the phone"), false, 3).unwrap();
        assert_eq!(now.body, "From the phone");
        let kept = |c: &Connection| -> Vec<(String, String)> {
            let mut all: Vec<_> = notes(c)
                .unwrap()
                .into_iter()
                .filter(|m| m.id != n.id)
                .map(|m| (m.title, m.body))
                .collect();
            all.sort();
            all
        };
        let one = vec![("Trip (other version)".into(), "From the laptop".into())];
        assert_eq!(kept(&c), one);
        // Sent again, or changed further on the phone, nothing more is kept.
        change(&c, n.id, body("", "From the phone"), false, 4).unwrap();
        change(&c, n.id, body("From the phone", "And more"), false, 5).unwrap();
        assert_eq!(kept(&c), one);
        assert_eq!(note(&c, n.id).unwrap().body, "And more");
        // What the other device didn't touch is no clash: both changes stand.
        change(
            &c,
            n.id,
            patch(r#"{"title":"Porto","was":{"title":"Trip"}}"#),
            false,
            6,
        )
        .unwrap();
        change(&c, n.id, patch(r#"{"pinned":true}"#), false, 7).unwrap();
        assert_eq!(kept(&c), one);
        // A refused change keeps nothing beside.
        let long = body("x", &"y".repeat(MAX_BODY_CHARS + 1));
        assert!(change(&c, n.id, long, false, 8).is_err());
        assert_eq!(kept(&c), one);
    }

    #[test]
    fn lists_changed_on_two_devices_are_merged() {
        let was = list(&["Eggs", "Milk", "Bread", "Salt"]);
        // There: eggs ticked, milk deleted, tea added.
        let now = list(&["x Eggs", "Bread", "Salt", "Tea"]);
        // Here: bread ticked, salt deleted, jam added on top.
        let new = list(&["Jam", "Eggs", "Milk", "x Bread"]);
        assert_eq!(
            merged(&was, &now, &new).unwrap(),
            list(&["Jam", "x Eggs", "x Bread", "Tea"])
        );
        // Applied again, as when its answer was lost, it's the same.
        let once = merged(&was, &now, &new).unwrap();
        assert_eq!(merged(&was, &once, &new).unwrap(), once);
        // The same line reworded on both: both.
        assert_eq!(
            merged(&list(&["Milk"]), &list(&["Oat milk"]), &list(&["2 milk"])).unwrap(),
            list(&["2 milk", "Oat milk"])
        );
        // Lines that say the same are told apart.
        assert_eq!(
            merged(
                &list(&["Egg", "Egg"]),
                &list(&["Egg", "Egg", "Egg"]),
                &list(&["x Egg", "Egg"])
            )
            .unwrap(),
            list(&["x Egg", "Egg", "Egg"])
        );
    }

    #[test]
    fn text_changed_while_it_was_made_a_list_shows_and_the_list_is_kept_beside() {
        let c = vault();
        let n = create_once(&c, input("Trip"), None, false, 1).unwrap();
        change(&c, n.id, patch(r#"{"body":"Eggs"}"#), false, 2).unwrap();
        let eggs = serde_json::json!([{"text": "Eggs", "done": false}]);
        let list =
            serde_json::json!({"body": "", "items": eggs, "was": {"body": "Eggs", "items": []}});
        change(&c, n.id, patch(&list.to_string()), false, 3).unwrap();
        let text = r#"{"body":"Eggs and more","was":{"body":"Eggs"}}"#;
        let now = change(&c, n.id, patch(text), false, 4).unwrap();
        assert_eq!((now.body.as_str(), now.items.len()), ("Eggs and more", 0));
        let all = notes(&c).unwrap();
        let beside = all.iter().find(|m| m.id != n.id).unwrap();
        assert_eq!(beside.items[0].text, "Eggs");
    }

    #[test]
    fn an_empty_note_given_text_on_one_device_and_lines_on_another_keeps_both() {
        let text = r#"{"body":"Words","was":{"body":""}}"#;
        let list = r#"{"items":[{"text":"Eggs","done":false}],"was":{"items":[]}}"#;
        for (first, then) in [(text, list), (list, text)] {
            let c = vault();
            let n = create_once(&c, input("Trip"), None, false, 1).unwrap();
            change(&c, n.id, patch(first), false, 2).unwrap();
            change(&c, n.id, patch(then), false, 3).unwrap();
            // Sent again, it keeps nothing more.
            change(&c, n.id, patch(then), false, 4).unwrap();
            let all = notes(&c).unwrap();
            assert_eq!(all.len(), 2);
            assert!(all.iter().all(|m| m.body.is_empty() != m.items.is_empty()));
            let now = note(&c, n.id).unwrap();
            assert_eq!(now.body.is_empty(), then == list);
        }
    }

    #[test]
    fn a_list_turned_to_text_meanwhile_is_kept_beside() {
        let c = vault();
        let n = create_once(
            &c,
            NoteInput {
                items: list(&["Eggs"]),
                ..input("Shop")
            },
            None,
            false,
            1,
        )
        .unwrap();
        let eggs = serde_json::json!([{"text": "Eggs", "done": false}]);
        let more =
            serde_json::json!([{"text": "Eggs", "done": false}, {"text": "Tea", "done": false}]);
        let p = serde_json::json!({"items": more, "was": {"items": eggs}});
        change(&c, n.id, patch(&p.to_string()), false, 2).unwrap();
        let p =
            serde_json::json!({"items": [], "body": "Eggs", "was": {"items": eggs, "body": ""}});
        let now = change(&c, n.id, patch(&p.to_string()), false, 3).unwrap();
        assert_eq!((now.body.as_str(), now.items.len()), ("Eggs", 0));
        let other = notes(&c).unwrap().into_iter().find(|m| m.id != n.id);
        assert_eq!(other.unwrap().items, list(&["Eggs", "Tea"]));
    }

    #[test]
    fn limits() {
        let c = vault();
        let long = "x".repeat(MAX_TITLE_CHARS + 1);
        assert!(create_once(&c, input(&long), None, false, 1).is_err());
        let many = (0..=MAX_LINKS as i64).collect::<Vec<_>>();
        assert!(
            create_once(
                &c,
                NoteInput {
                    events: many,
                    ..input("x")
                },
                None,
                false,
                1
            )
            .is_err()
        );
        assert!(
            create_once(
                &c,
                NoteInput {
                    shelf: Some("drawer".into()),
                    ..input("x")
                },
                None,
                false,
                1
            )
            .is_err()
        );
    }
}
