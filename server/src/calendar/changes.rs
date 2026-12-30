//! Changes to the calendar that Nuo proposes: checked and shown to the user
//! as a proposal, applied (all or none) when they approve it (or without
//! asking, when a turn changes a single event), and kept as a record so
//! they can be undone.
//!
//! A change is `{"op": "create", "event": {...}}`, `{"op": "update", "id":
//! 12, "set": {...}}` (only the fields that change) or `{"op": "delete",
//! "id": 12}`. When proposed, an update or delete notes when the event last
//! changed; if it has changed since, approving fails rather than undoing
//! what the user did meanwhile.
//!
//! Notes live here too, as they link to events: `{"op": "create_note",
//! "note": {...}, "task": {...}}` (the task, if any, made with it and
//! linked), `{"op": "update_note", "id": 3, "set": {...}, "link": [12],
//! "unlink": [9], "task": {...}}` (the task made and linked too) and `{"op":
//! "delete_note", "id": 3}`, which puts it in the bin. A new event can bring a linked note: `{"op": "create", "event":
//! {...}, "note": {...}}`. What's made alongside counts as one change.

use std::collections::HashSet;

use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

use super::{CalendarError, Event, EventInput, EventPatch};
use crate::notepad::{self, Note, NoteError, NoteInput, NotePatch};

/// Changes in one proposal.
pub const MAX_CHANGES: usize = 200;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "op", rename_all = "lowercase")]
pub enum Change {
    Create {
        event: EventInput,
        /// A note made with it, linked to it.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        note: Option<NoteInput>,
    },
    Update {
        id: i64,
        set: EventPatch,
        /// When the event last changed, as it was proposed.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        seen: Option<i64>,
    },
    Delete {
        id: i64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        seen: Option<i64>,
    },
    #[serde(rename = "create_note")]
    CreateNote {
        note: NoteInput,
        /// A task made with it, linked to it.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        task: Option<EventInput>,
    },
    #[serde(rename = "update_note")]
    UpdateNote {
        id: i64,
        #[serde(default)]
        set: NotePatch,
        /// Events to link it to, and to unlink it from: kept as asked and worked out against
        /// the note's links when applied. Not together with `set.events`.
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        link: Vec<i64>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        unlink: Vec<i64>,
        /// A task made with the change, linked to the note.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        task: Option<EventInput>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        seen: Option<i64>,
    },
    /// Into the bin, from which the user can take it back for a week.
    #[serde(rename = "delete_note")]
    DeleteNote {
        id: i64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        seen: Option<i64>,
    },
}

impl Change {
    /// The event it changes or removes; none for a new one.
    pub fn event_id(&self) -> Option<i64> {
        match self {
            Change::Update { id, .. } | Change::Delete { id, .. } => Some(*id),
            _ => None,
        }
    }

    /// What it changes or removes, an event or a note; none for something new.
    pub fn target(&self) -> Option<(bool, i64)> {
        match self {
            Change::Update { id, .. } | Change::Delete { id, .. } => Some((false, *id)),
            Change::UpdateNote { id, .. } | Change::DeleteNote { id, .. } => Some((true, *id)),
            _ => None,
        }
    }
}

/// One event, or one note, before and after a change applied: what undoing puts back.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
struct Op {
    #[serde(default)]
    before: Option<Event>,
    #[serde(default)]
    after: Option<Event>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    note: Option<NoteOp>,
    /// The notes linked to a deleted event, linked again when it comes back.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    links: Vec<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
struct NoteOp {
    before: Option<Note>,
    after: Option<Note>,
}

impl Op {
    fn event(before: Option<Event>, after: Option<Event>) -> Op {
        Op {
            before,
            after,
            note: None,
            links: Vec::new(),
        }
    }

    fn note(before: Option<Note>, after: Option<Note>) -> Op {
        Op {
            before: None,
            after: None,
            note: Some(NoteOp { before, after }),
            links: Vec::new(),
        }
    }
}

/// What differs between two versions of a note, by the card's names for its
/// fields, in their order there. Read from the whole note: the card's text is
/// cut short, and a change past where it's cut is still a change.
fn note_changes(b: &Note, a: &Note) -> Vec<&'static str> {
    let links = |n: &Note| n.events.iter().copied().collect::<HashSet<i64>>();
    // By what was asked for, not by what the carrier says of it.
    let parcel = |n: &Note| {
        n.parcel
            .as_ref()
            .map(|p| (p.number.clone(), p.details.clone(), p.url.clone()))
    };
    let mut out = Vec::new();
    for (field, differs) in [
        ("colour", b.tint != a.tint),
        ("linked", links(b) != links(a)),
        ("list", b.items != a.items),
        ("parcel", parcel(b) != parcel(a)),
        ("pinned", b.pinned != a.pinned),
        ("text", b.body != a.body),
        ("title", b.title != a.title),
        ("where", b.shelf != a.shelf),
    ] {
        if differs {
            out.push(field);
        }
    }
    out
}

/// A note as the card reads it: event titles, not ids.
fn note_readable(n: &Note, title_of: &dyn Fn(i64) -> Option<String>) -> Map<String, Value> {
    let mut m = Map::new();
    m.insert("title".into(), n.title.clone().into());
    let mut text: String = n.body.chars().take(600).collect();
    if text.len() < n.body.len() {
        text.push('…');
    }
    m.insert(
        "text".into(),
        if text.is_empty() {
            Value::Null
        } else {
            text.into()
        },
    );
    m.insert(
        "list".into(),
        if n.items.is_empty() {
            Value::Null
        } else {
            n.items
                .iter()
                .map(|i| format!("{}{}", if i.done { "✓ " } else { "" }, i.text))
                .collect::<Vec<_>>()
                .join("\n")
                .into()
        },
    );
    m.insert(
        "colour".into(),
        n.tint.clone().map_or(Value::Null, Value::from),
    );
    m.insert("pinned".into(), n.pinned.into());
    m.insert(
        "parcel".into(),
        n.parcel.as_ref().map_or(Value::Null, |p| {
            let more = p.details.values().map(String::as_str);
            let more = more.chain(p.url.as_ref().map(|_| "with its link"));
            std::iter::once(p.number.as_str())
                .chain(more)
                .collect::<Vec<_>>()
                .join(", ")
                .into()
        }),
    );
    m.insert(
        "where".into(),
        match n.shelf.as_str() {
            "archive" => "Archive",
            "trash" => "Bin",
            _ => "Notes",
        }
        .into(),
    );
    let linked: Vec<String> = n
        .events
        .iter()
        .map(|e| title_of(*e).unwrap_or_else(|| format!("event {e}")))
        .collect();
    m.insert(
        "linked".into(),
        if linked.is_empty() {
            Value::Null
        } else {
            linked.join(", ").into()
        },
    );
    m
}

/// A new note as it will be.
fn new_note(i: &NoteInput, shelf: String, events: Vec<i64>) -> Note {
    // Checked by now; one that isn't sound isn't shown.
    let parcel = notepad::new_parcel(i).ok().flatten();
    Note {
        id: 0,
        title: i.title.clone(),
        body: i.body.clone(),
        items: i.items.clone(),
        tint: i.tint.clone(),
        pinned: (i.pinned || (parcel.is_some() && shelf == "notes")) && shelf != "trash",
        shelf,
        by_nuo: true,
        events,
        parcel,
        created_at: 0,
        updated_at: 0,
    }
}

fn note_err(n: usize, e: NoteError) -> String {
    match e {
        NoteError::NotFound => format!("change {}: no note with that id", n + 1),
        e => format!("change {}: {e}", n + 1),
    }
}

fn note_name(n: &Note) -> String {
    let words = if n.title.is_empty() {
        n.body.lines().next().unwrap_or("")
    } else {
        &n.title
    };
    let words: String = words.chars().take(40).collect();
    if words.is_empty() {
        "a note".into()
    } else {
        format!("“{words}”")
    }
}

fn event_title(c: &Connection, id: i64) -> Option<String> {
    super::event(c, id).ok().map(|e| e.title)
}

/// A note Nuo makes: on the wall or in the archive, with room for the event or
/// task made with it.
fn check_new_note(n: usize, shelf: &str, events: &[i64], with: bool) -> Result<(), String> {
    if shelf == "trash" {
        return Err(format!(
            "change {}: a new note goes on the wall or in the archive",
            n + 1
        ));
    }
    if with && !events.contains(&0) && events.len() >= notepad::MAX_LINKS {
        return Err(format!(
            "change {}: a note links to up to {} events",
            n + 1,
            notepad::MAX_LINKS
        ));
    }
    Ok(())
}

/// Each event there is, to link to.
fn check_links(c: &Connection, n: usize, events: &[i64]) -> Result<(), String> {
    for e in events {
        if super::event(c, *e).is_err() {
            return Err(format!("change {}: no event with id {e} to link", n + 1));
        }
    }
    Ok(())
}

/// A note's update with its links worked out: the note, the patch as it applies, and the note after.
fn note_update(
    c: &Connection,
    n: usize,
    id: i64,
    set: &NotePatch,
    link: &[i64],
    unlink: &[i64],
) -> Result<(Note, NotePatch, Note), String> {
    let before = notepad::note(c, id).map_err(|e| note_err(n, e))?;
    if set.shelf.as_deref() == Some("trash") {
        return Err(format!(
            "change {}: to put a note in the bin, delete it",
            n + 1
        ));
    }
    let mut set = set.clone();
    // Said as it is already, that's not the user taking the pin over from a parcel.
    if set.pinned == Some(before.pinned) && set.parcel.is_none() && set.shelf.is_none() {
        set.pinned = None;
    }
    if (!link.is_empty() || !unlink.is_empty()) && set.events.is_some() {
        return Err(format!(
            "change {}: links change with link and unlink, not set.events",
            n + 1
        ));
    }
    if !link.is_empty() || !unlink.is_empty() {
        let mut events = set.events.clone().unwrap_or_else(|| before.events.clone());
        events.extend(
            link.iter()
                .filter(|e| !events.contains(e))
                .copied()
                .collect::<Vec<_>>(),
        );
        events.retain(|e| !unlink.contains(e));
        set.events = Some(events);
    }
    if let Some(events) = &set.events {
        check_links(
            c,
            n,
            events
                .iter()
                .filter(|e| !before.events.contains(e))
                .copied()
                .collect::<Vec<_>>()
                .as_slice(),
        )?;
    }
    let after = notepad::patched(&before, &set).map_err(|e| note_err(n, e))?;
    Ok((before, set, after))
}

/// The changes, checked against the calendar as it is, with what each one
/// will see noted; and the view the proposal card shows. Errors say which
/// change and why, for the model to fix.
pub fn preview(c: &Connection, changes: Vec<Change>) -> Result<(Vec<Change>, Value), String> {
    if changes.is_empty() {
        return Err("changes: at least one".into());
    }
    if changes.len() > MAX_CHANGES {
        return Err(format!("changes: up to {MAX_CHANGES} at a time"));
    }
    let names: std::collections::HashMap<i64, String> = super::calendars(c)
        .map_err(|e| e.to_string())?
        .into_iter()
        .map(|k| (k.id, k.name))
        .collect();
    let mut touched = HashSet::new();
    let mut touched_notes = HashSet::new();
    let deleted: HashSet<i64> = changes
        .iter()
        .filter_map(|ch| match ch {
            Change::Delete { id, .. } => Some(*id),
            _ => None,
        })
        .collect();
    let mut out = Vec::with_capacity(changes.len());
    let mut rows = Vec::with_capacity(changes.len());
    let (mut creates, mut updates, mut deletes) = (0, 0, 0);
    for (n, ch) in changes.into_iter().enumerate() {
        let at = |e: CalendarError| match e {
            CalendarError::NotFound => format!("change {}: no event with that id", n + 1),
            e => format!("change {}: {e}", n + 1),
        };
        match ch {
            Change::Create { event, note } => {
                let checked = super::check(event.clone()).map_err(at)?;
                super::own_calendar(c, checked.calendar).map_err(at)?;
                creates += 1;
                rows.push(
                    json!({"op": "create", "entity": "event", "id": null, "before": null,
                    "after": readable(&checked_view(&checked), &names), "changed": []}),
                );
                if let Some(i) = &note {
                    let (shelf, mut events) =
                        notepad::check_input(i).map_err(|e| note_err(n, e))?;
                    check_new_note(n, &shelf, &events, true)?;
                    check_links(c, n, &events)?;
                    events.push(0);
                    let title = checked.title.clone();
                    let view = note_readable(&new_note(i, shelf, events), &|e| {
                        if e == 0 {
                            Some(title.clone())
                        } else {
                            event_title(c, e)
                        }
                    });
                    creates += 1;
                    rows.push(
                        json!({"op": "create", "entity": "note", "id": null, "before": null,
                        "after": view, "changed": [], "linked": true}),
                    );
                }
                out.push(Change::Create { event, note });
            }
            Change::CreateNote { note, task } => {
                let (shelf, mut events) =
                    notepad::check_input(&note).map_err(|e| note_err(n, e))?;
                check_new_note(n, &shelf, &events, task.is_some())?;
                check_links(c, n, &events)?;
                let task = task.map(|t| EventInput { task: true, ..t });
                let mut task_title = None;
                let mut task_row = None;
                if let Some(t) = &task {
                    let checked = super::check(t.clone()).map_err(at)?;
                    super::own_calendar(c, checked.calendar).map_err(at)?;
                    task_title = Some(checked.title.clone());
                    events.push(0);
                    task_row = Some(
                        json!({"op": "create", "entity": "event", "id": null, "before": null,
                        "after": readable(&checked_view(&checked), &names), "changed": [], "linked": true}),
                    );
                }
                let view = note_readable(&new_note(&note, shelf, events), &|e| {
                    if e == 0 {
                        task_title.clone()
                    } else {
                        event_title(c, e)
                    }
                });
                creates += 1;
                rows.push(
                    json!({"op": "create", "entity": "note", "id": null, "before": null,
                    "after": view, "changed": []}),
                );
                if let Some(row) = task_row {
                    creates += 1;
                    rows.push(row);
                }
                out.push(Change::CreateNote { note, task });
            }
            Change::UpdateNote {
                id,
                set,
                link,
                unlink,
                task,
                ..
            } => {
                if !touched_notes.insert(id) {
                    return Err(format!(
                        "change {}: note {id} is changed twice; put it in one change",
                        n + 1
                    ));
                }
                if set.is_empty() && link.is_empty() && unlink.is_empty() && task.is_none() {
                    return Err(format!("change {}: set holds nothing to change", n + 1));
                }
                let (before, set, mut after) = note_update(c, n, id, &set, &link, &unlink)?;
                let task = task.map(|t| EventInput { task: true, ..t });
                let mut task_title = None;
                let mut task_row = None;
                if let Some(t) = &task {
                    if before.shelf == "trash" {
                        return Err(format!(
                            "change {}: note {id} is in the bin: take it out before giving it a task",
                            n + 1
                        ));
                    }
                    let checked = super::check(t.clone()).map_err(at)?;
                    super::own_calendar(c, checked.calendar).map_err(at)?;
                    check_new_note(n, &after.shelf, &after.events, true)?;
                    task_title = Some(checked.title.clone());
                    after.events.push(0);
                    task_row = Some(
                        json!({"op": "create", "entity": "event", "id": null, "before": null,
                        "after": readable(&checked_view(&checked), &names), "changed": [], "linked": true}),
                    );
                }
                let title_of = |e| {
                    if e == 0 {
                        task_title.clone()
                    } else {
                        event_title(c, e)
                    }
                };
                let (b, a) = (
                    note_readable(&before, &title_of),
                    note_readable(&after, &title_of),
                );
                let changed = note_changes(&before, &after);
                if changed.is_empty() {
                    return Err(format!("change {}: that's how note {id} already is", n + 1));
                }
                updates += 1;
                rows.push(json!({"op": "update", "entity": "note", "id": id, "before": b, "after": a, "changed": changed}));
                if let Some(row) = task_row {
                    creates += 1;
                    rows.push(row);
                }
                // Links kept as asked, worked out again when applied: a link made or
                // put back meanwhile (as by an undo) isn't dropped.
                let asked = !link.is_empty() || !unlink.is_empty();
                out.push(Change::UpdateNote {
                    id,
                    set: NotePatch {
                        events: if asked { None } else { set.events },
                        ..set
                    },
                    link,
                    unlink,
                    task,
                    seen: Some(before.updated_at),
                });
            }
            Change::DeleteNote { id, .. } => {
                if !touched_notes.insert(id) {
                    return Err(format!("change {}: note {id} is changed twice", n + 1));
                }
                let before = notepad::note(c, id).map_err(|e| note_err(n, e))?;
                if before.shelf == "trash" {
                    return Err(format!("change {}: note {id} is in the bin already", n + 1));
                }
                deletes += 1;
                rows.push(json!({"op": "delete", "entity": "note", "id": id,
                    "before": note_readable(&before, &|e| event_title(c, e)), "after": null, "changed": []}));
                out.push(Change::DeleteNote {
                    id,
                    seen: Some(before.updated_at),
                });
            }
            Change::Update { id, set, .. } => {
                if !touched.insert(id) {
                    return Err(format!(
                        "change {}: event {id} is changed twice; put it in one change",
                        n + 1
                    ));
                }
                if set.is_empty() {
                    return Err(format!("change {}: set holds nothing to change", n + 1));
                }
                let before = super::own_event(c, id).map_err(at)?;
                set.check_ticks(c, &before).map_err(at)?;
                let checked = super::check(set.onto(&before)).map_err(at)?;
                if checked.calendar != before.calendar {
                    super::own_calendar(c, checked.calendar).map_err(at)?;
                }
                let (b, a) = (
                    readable(&event_view(&before), &names),
                    readable(&checked_view(&checked), &names),
                );
                // A row for each occurrence ticked, the first with whatever else changes.
                let mut sides = vec![(b.clone(), a.clone())];
                if let Some(done) = set.done.filter(|_| before.rule.is_some()) {
                    let on: std::collections::BTreeSet<String> = set
                        .occurrences
                        .iter()
                        .filter_map(|s| before.occurrence_at(s))
                        .collect();
                    for (i, s) in on.into_iter().enumerate() {
                        let (mut was, mut is) =
                            (b.clone(), if i == 0 { a.clone() } else { b.clone() });
                        was.insert("done".into(), before.done_on.contains(&s).into());
                        is.insert("done".into(), done.into());
                        // Which one: where it is, unless the series moves too.
                        if set.start.is_none() && set.end.is_none() && set.all_day.is_none() {
                            let end = super::keep_length(&before, &s).unwrap_or_else(|| s.clone());
                            for side in [&mut was, &mut is] {
                                side.insert("start".into(), s.clone().into());
                                side.insert("end".into(), end.clone().into());
                            }
                        }
                        if i == 0 {
                            sides.clear();
                        }
                        sides.push((was, is));
                    }
                }
                let mut same = true;
                for (b, a) in sides {
                    let changed: Vec<&String> =
                        a.keys().filter(|k| a.get(*k) != b.get(*k)).collect();
                    if changed.is_empty() {
                        continue;
                    }
                    same = false;
                    updates += 1;
                    rows.push(json!({"op": "update", "entity": "event", "id": id, "before": b, "after": a, "changed": changed}));
                }
                if same {
                    return Err(format!(
                        "change {}: that's how event {id} already is",
                        n + 1
                    ));
                }
                out.push(Change::Update {
                    id,
                    set,
                    seen: Some(before.updated_at),
                });
            }
            Change::Delete { id, .. } => {
                if !touched.insert(id) {
                    return Err(format!("change {}: event {id} is changed twice", n + 1));
                }
                let before = super::own_event(c, id).map_err(at)?;
                deletes += 1;
                rows.push(json!({"op": "delete", "entity": "event", "id": id,
                    "before": readable(&event_view(&before), &names), "after": null, "changed": []}));
                // Its moved occurrences go with it: shown, unless deleted here by name too.
                for m in moved_of(c, id).map_err(|e| e.to_string())? {
                    if !deleted.contains(&m.id) {
                        deletes += 1;
                        rows.push(json!({"op": "delete", "entity": "event", "id": m.id,
                            "before": readable(&event_view(&m), &names), "after": null, "changed": []}));
                    }
                }
                out.push(Change::Delete {
                    id,
                    seen: Some(before.updated_at),
                });
            }
        }
    }
    let view = json!({
        "domain": "calendar",
        "counts": {"create": creates, "update": updates, "delete": deletes},
        "new_transactions": {"by_product": [], "by_category": []},
        "changes": rows,
    });
    Ok((out, view))
}

/// The occurrences of event `id` moved or changed on their own.
fn moved_of(c: &Connection, id: i64) -> rusqlite::Result<Vec<Event>> {
    c.prepare(&format!(
        "{} WHERE recurrence_of = ?1 ORDER BY id",
        super::EVENT_SELECT
    ))?
    .query_map([id], super::event_row)?
    .collect()
}

/// Whether `change` is an update that leaves its event as it already is.
pub fn changes_nothing(c: &Connection, change: &Change) -> bool {
    if let Change::UpdateNote {
        id,
        set,
        link,
        unlink,
        task,
        ..
    } = change
    {
        return task.is_none()
            && note_update(c, 0, *id, set, link, unlink)
                .is_ok_and(|(b, _, a)| note_changes(&b, &a).is_empty());
    }
    let Change::Update { id, set, .. } = change else {
        return false;
    };
    let names = Default::default();
    super::own_event(c, *id).is_ok_and(|before| {
        set.check_ticks(c, &before).is_ok()
            && super::check(set.onto(&before)).is_ok_and(|e| {
                e.calendar == before.calendar
                    && e.done_on == before.done_on
                    && readable(&checked_view(&e), &names) == readable(&event_view(&before), &names)
            })
    })
}

/// The fields a card shows, from what's stored.
struct View<'a> {
    calendar: i64,
    title: &'a str,
    all_day: bool,
    start: &'a str,
    end: &'a str,
    zone: Option<&'a str>,
    task: bool,
    done: bool,
    tint: Option<&'a str>,
    place: Option<&'a str>,
    notes: Option<&'a str>,
    reminders: &'a [i64],
    rule: Option<&'a super::Rule>,
}

fn event_view(e: &Event) -> View<'_> {
    View {
        calendar: e.calendar,
        title: &e.title,
        all_day: e.all_day,
        start: &e.start,
        end: &e.end,
        zone: e.zone.as_deref(),
        task: e.task,
        done: e.done,
        tint: e.tint.as_deref(),
        place: e.place.as_deref(),
        notes: e.notes.as_deref(),
        reminders: &e.reminders,
        rule: e.rule.as_ref(),
    }
}

fn checked_view(e: &super::Checked) -> View<'_> {
    View {
        calendar: e.calendar,
        title: &e.title,
        all_day: e.all_day,
        start: &e.start,
        end: &e.end,
        zone: e.zone.as_deref(),
        task: e.task,
        done: e.done,
        tint: e.tint.as_deref(),
        place: e.place.as_deref(),
        notes: e.notes.as_deref(),
        reminders: &e.reminders,
        rule: e.rule.as_ref(),
    }
}

/// An event as the card reads it: names, not ids.
fn readable(v: &View<'_>, names: &std::collections::HashMap<i64, String>) -> Map<String, Value> {
    let mut m = Map::new();
    m.insert("title".into(), v.title.into());
    m.insert(
        "calendar".into(),
        names.get(&v.calendar).cloned().unwrap_or_default().into(),
    );
    m.insert("kind".into(), if v.task { "task" } else { "event" }.into());
    m.insert("all_day".into(), v.all_day.into());
    m.insert("start".into(), v.start.into());
    m.insert("end".into(), v.end.into());
    m.insert("zone".into(), v.zone.map_or(Value::Null, Value::from));
    // A repeating one has a tick for each occurrence, shown where one is ticked.
    if v.task && v.rule.is_none() {
        m.insert("done".into(), v.done.into());
    }
    // None: the calendar's own.
    m.insert("colour".into(), v.tint.map_or(Value::Null, Value::from));
    m.insert("place".into(), v.place.map_or(Value::Null, Value::from));
    m.insert(
        "description".into(),
        v.notes.map_or(Value::Null, Value::from),
    );
    m.insert(
        "repeat".into(),
        v.rule.map_or(Value::Null, |r| r.describe().into()),
    );
    m.insert(
        "reminders".into(),
        if v.reminders.is_empty() {
            Value::Null
        } else {
            v.reminders
                .iter()
                .map(|r| minutes(*r))
                .collect::<Vec<_>>()
                .join(", ")
                .into()
        },
    );
    m
}

/// "at the start", "15 min before", "2 h before", "1 day before".
fn minutes(m: i64) -> String {
    match m {
        0 => "at the start".into(),
        m if m % 1440 == 0 => format!(
            "{} day{} before",
            m / 1440,
            if m == 1440 { "" } else { "s" }
        ),
        m if m % 60 == 0 => format!("{} h before", m / 60),
        m => format!("{m} min before"),
    }
}

#[derive(Debug, thiserror::Error)]
pub enum ApplyError {
    /// The calendar changed since it was proposed, or a change no longer
    /// makes sense: why, for the user and the model.
    #[error("{0}")]
    Stale(String),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

/// Applies a proposal's changes, all or none, and keeps a record. Returns the record's id.
pub fn apply(
    c: &Connection,
    proposal: i64,
    conversation: Option<i64>,
    summary: &str,
    changes: &[Change],
    now: i64,
) -> Result<i64, ApplyError> {
    let tx = c.unchecked_transaction()?;
    let gone_note = |n: usize, e: NoteError| match e {
        NoteError::Db(e) => ApplyError::Db(e),
        NoteError::NotFound => ApplyError::Stale(format!("change {}: the note is gone", n + 1)),
        e => ApplyError::Stale(format!("change {}: {e}", n + 1)),
    };
    let stale = |n: usize, e: CalendarError| match e {
        CalendarError::Db(e) => ApplyError::Db(e),
        CalendarError::NotFound => {
            ApplyError::Stale(format!("change {}: the event is gone", n + 1))
        }
        e => ApplyError::Stale(format!("change {}: {e}", n + 1)),
    };
    let mut ops = Vec::with_capacity(changes.len());
    // What each event read as before this batch touched it: a change later in the
    // batch was seen against that, not against what an earlier change made of it.
    let mut first_seen: std::collections::HashMap<i64, i64> = std::collections::HashMap::new();
    // Moved occurrences deleted with their series.
    let mut swept: std::collections::HashSet<i64> = std::collections::HashSet::new();
    for (n, ch) in changes.iter().enumerate() {
        match ch {
            Change::Create { event, note } => {
                let mut e = super::check(event.clone()).map_err(|e| stale(n, e))?;
                e.calendar = super::own_calendar(&tx, e.calendar)
                    .map_err(|e| stale(n, e))?
                    .id;
                let id = super::insert(&tx, &e, &super::new_uid(), None, now)?;
                ops.push(Op::event(
                    None,
                    Some(super::event(&tx, id).map_err(|e| stale(n, e))?),
                ));
                if let Some(i) = note {
                    let mut i = i.clone();
                    if !i.events.contains(&id) {
                        i.events.push(id);
                    }
                    let nid =
                        notepad::insert(&tx, &i, None, true, now).map_err(|e| gone_note(n, e))?;
                    ops.push(Op::note(
                        None,
                        Some(notepad::note(&tx, nid).map_err(|e| gone_note(n, e))?),
                    ));
                }
            }
            Change::CreateNote { note, task } => {
                let nid =
                    notepad::insert(&tx, note, None, true, now).map_err(|e| gone_note(n, e))?;
                if let Some(t) = task {
                    let mut e = super::check(EventInput {
                        task: true,
                        ..t.clone()
                    })
                    .map_err(|e| stale(n, e))?;
                    e.calendar = super::own_calendar(&tx, e.calendar)
                        .map_err(|e| stale(n, e))?
                        .id;
                    let id = super::insert(&tx, &e, &super::new_uid(), None, now)?;
                    ops.push(Op::event(
                        None,
                        Some(super::event(&tx, id).map_err(|e| stale(n, e))?),
                    ));
                    notepad::add_link(&tx, nid, id)?;
                }
                ops.push(Op::note(
                    None,
                    Some(notepad::note(&tx, nid).map_err(|e| gone_note(n, e))?),
                ));
            }
            Change::UpdateNote { id, seen, .. } | Change::DeleteNote { id, seen } => {
                let before = notepad::note(&tx, *id).map_err(|e| gone_note(n, e))?;
                if seen.is_some_and(|s| s != before.updated_at) {
                    return Err(ApplyError::Stale(format!(
                        "change {}: the note {} was changed since",
                        n + 1,
                        note_name(&before)
                    )));
                }
                let mut set = match ch {
                    Change::UpdateNote {
                        set, link, unlink, ..
                    } if !link.is_empty() || !unlink.is_empty() => {
                        let mut gone = None;
                        for e in link {
                            match super::event(&tx, *e) {
                                Err(CalendarError::NotFound) => gone = gone.or(Some(*e)),
                                r => {
                                    r.map_err(|e| stale(n, e))?;
                                }
                            }
                        }
                        if let Some(e) = gone {
                            return Err(ApplyError::Stale(format!(
                                "change {}: the event {e} to link {} to was deleted since",
                                n + 1,
                                note_name(&before)
                            )));
                        }
                        let mut events = before.events.clone();
                        events.extend(link.iter().filter(|e| !before.events.contains(e)));
                        events.retain(|e| !unlink.contains(e));
                        NotePatch {
                            events: Some(events),
                            ..set.clone()
                        }
                    }
                    Change::UpdateNote { set, .. } => set.clone(),
                    _ => NotePatch {
                        shelf: Some("trash".into()),
                        ..Default::default()
                    },
                };
                // Before the note in the record, so undoing looks at the note while the task is there.
                if let Change::UpdateNote { task: Some(t), .. } = ch {
                    let mut e = super::check(EventInput {
                        task: true,
                        ..t.clone()
                    })
                    .map_err(|e| stale(n, e))?;
                    e.calendar = super::own_calendar(&tx, e.calendar)
                        .map_err(|e| stale(n, e))?
                        .id;
                    let event = super::insert(&tx, &e, &super::new_uid(), None, now)?;
                    ops.push(Op::event(
                        None,
                        Some(super::event(&tx, event).map_err(|e| stale(n, e))?),
                    ));
                    set.events
                        .get_or_insert_with(|| before.events.clone())
                        .push(event);
                }
                notepad::update(&tx, *id, &set, true, now).map_err(|e| gone_note(n, e))?;
                ops.push(Op::note(
                    Some(before),
                    Some(notepad::note(&tx, *id).map_err(|e| gone_note(n, e))?),
                ));
            }
            Change::Update { id, set, seen } => {
                // A moved occurrence gone with its series earlier in this batch has nothing to change.
                if swept.contains(id) {
                    continue;
                }
                let before = super::own_event(&tx, *id).map_err(|e| stale(n, e))?;
                if seen.is_some_and(|s| s != *first_seen.get(id).unwrap_or(&before.updated_at)) {
                    return Err(ApplyError::Stale(format!(
                        "change {}: {} was changed since",
                        n + 1,
                        before.title
                    )));
                }
                set.check_ticks(c, &before).map_err(|e| stale(n, e))?;
                let mut e = super::check(set.onto(&before)).map_err(|e| stale(n, e))?;
                if e.calendar != before.calendar {
                    e.calendar = super::own_calendar(&tx, e.calendar)
                        .map_err(|e| stale(n, e))?
                        .id;
                }
                super::update(&tx, *id, &e, now)?;
                first_seen.entry(*id).or_insert(before.updated_at);
                ops.push(Op::event(
                    Some(before),
                    Some(super::event(&tx, *id).map_err(|e| stale(n, e))?),
                ));
            }
            Change::Delete { id, seen } => {
                // Gone already with its series, earlier in this batch: nothing left to do.
                if swept.contains(id) {
                    continue;
                }
                let before = super::own_event(&tx, *id).map_err(|e| stale(n, e))?;
                if seen.is_some_and(|s| s != *first_seen.get(id).unwrap_or(&before.updated_at)) {
                    return Err(ApplyError::Stale(format!(
                        "change {}: {} was changed since",
                        n + 1,
                        before.title
                    )));
                }
                // Its moved occurrences go with it, and come back with it.
                let moved = moved_of(&tx, *id)?;
                // A moved occurrence going leaves its slot skipped, and the series says so.
                let series = super::skip_slot_of(&tx, &before, now)?;
                if let Some((was, _)) = &series {
                    first_seen.entry(was.id).or_insert(was.updated_at);
                }
                swept.extend(moved.iter().map(|m| m.id));
                // The notes linked to them, linked again if the deletion is undone.
                let links = notepad::linked_to(&tx, *id)?;
                let moved_links = moved
                    .iter()
                    .map(|m| notepad::linked_to(&tx, m.id))
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                tx.execute("DELETE FROM events WHERE recurrence_of = ?1", [id])?;
                tx.execute("DELETE FROM events WHERE id = ?1", [id])?;
                ops.push(Op {
                    links,
                    ..Op::event(Some(before), None)
                });
                if let Some((was, is)) = series {
                    ops.push(Op::event(Some(was), Some(is)));
                }
                ops.extend(moved.into_iter().zip(moved_links).map(|(m, links)| Op {
                    links,
                    ..Op::event(Some(m), None)
                }));
            }
        }
    }
    tx.execute(
        "INSERT INTO records (proposal_id, conversation_id, summary, ops, created_at) VALUES (?1, ?2, ?3, ?4, ?5)",
        params![proposal, conversation, summary, serde_json::to_string(&ops).expect("serializable"), now],
    )?;
    let record = tx.last_insert_rowid();
    tx.commit()?;
    Ok(record)
}

/// The record a proposal was applied as, if it was, and whether it was undone since.
/// Matched on its conversation and summary too: a chat vault made anew counts its proposals from 1 again.
pub fn record_of_proposal(
    c: &Connection,
    proposal: i64,
    conversation: i64,
    summary: &str,
) -> rusqlite::Result<Option<(i64, bool)>> {
    c.query_row(
        "SELECT id, reverted_at IS NOT NULL FROM records
         WHERE proposal_id = ?1 AND conversation_id = ?2 AND summary = ?3 ORDER BY id DESC LIMIT 1",
        params![proposal, conversation, summary],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )
    .optional()
}

/// The proposal a record was made from, its conversation and summary.
pub fn proposal_of_record(
    c: &Connection,
    record: i64,
) -> rusqlite::Result<Option<(i64, i64, String)>> {
    c.query_row(
        "SELECT proposal_id, conversation_id, summary FROM records WHERE id = ?1 AND proposal_id IS NOT NULL AND conversation_id IS NOT NULL",
        [record],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )
    .optional()
}

#[derive(Debug, thiserror::Error)]
pub enum RevertError {
    #[error("no such record")]
    NotFound,
    #[error("already undone")]
    AlreadyReverted,
    /// An event changed after the record: undoing would lose that.
    #[error("{0}")]
    Conflict(String),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

/// Undoes a record: every event back as it was. Returns the proposal it came from.
pub fn revert(c: &Connection, record: i64, now: i64) -> Result<Option<i64>, RevertError> {
    let found: Option<(String, Option<i64>, Option<i64>)> = c
        .query_row(
            "SELECT ops, reverted_at, proposal_id FROM records WHERE id = ?1",
            [record],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let (ops, reverted, proposal) = found.ok_or(RevertError::NotFound)?;
    if reverted.is_some() {
        return Err(RevertError::AlreadyReverted);
    }
    let ops: Vec<Op> = serde_json::from_str(&ops)
        .map_err(|_| RevertError::Conflict("the record can't be read".into()))?;
    let tx = c.unchecked_transaction()?;
    // Last first: a deleted event's moved occurrences come back after it.
    let mut restores = Vec::new();
    // Only an event's last change in the record says how it should be now:
    // one changed and then deleted by the same proposal is meant to be gone.
    let mut last_seen = std::collections::HashSet::new();
    let mut notes_seen = std::collections::HashSet::new();
    let mut note_restores: Vec<Note> = Vec::new();
    for op in ops.iter().rev() {
        if let Some(n) = &op.note {
            let id = n.after.as_ref().or(n.before.as_ref()).map(|n| n.id);
            let last = id.is_some_and(|id| notes_seen.insert(id));
            if let Some(after) = n.after.as_ref().filter(|_| last) {
                match notepad::note(&tx, after.id) {
                    Ok(now_is)
                        if now_is.updated_at == after.updated_at
                            && now_is.events.iter().copied().collect::<HashSet<_>>()
                                == after
                                    .events
                                    .iter()
                                    .copied()
                                    .filter(|e| super::event(&tx, *e).is_ok())
                                    .collect::<HashSet<_>>() => {}
                    Ok(now_is) => {
                        return Err(RevertError::Conflict(format!(
                            "{} was changed since",
                            note_name(&now_is)
                        )));
                    }
                    Err(_) => {
                        return Err(RevertError::Conflict(format!(
                            "{} was deleted since",
                            note_name(after)
                        )));
                    }
                }
            }
            match (&n.before, &n.after) {
                (None, Some(after)) => {
                    tx.execute("DELETE FROM notes WHERE id = ?1", [after.id])?;
                }
                (Some(before), _) => note_restores.push(before.clone()),
                (None, None) => {}
            }
            continue;
        }
        let id = op.after.as_ref().or(op.before.as_ref()).map(|e| e.id);
        let last = id.is_some_and(|id| last_seen.insert(id));
        if let Some(after) = op.after.as_ref().filter(|_| last) {
            let now_is = super::event(&tx, after.id).ok();
            match now_is {
                Some(e) if e.updated_at == after.updated_at => {}
                Some(e) => {
                    return Err(RevertError::Conflict(format!(
                        "{} was changed since",
                        e.title
                    )));
                }
                None => {
                    return Err(RevertError::Conflict(format!(
                        "{} was deleted since",
                        after.title
                    )));
                }
            }
        }
        match (&op.before, &op.after) {
            (None, Some(after)) => {
                tx.execute("DELETE FROM events WHERE recurrence_of = ?1", [after.id])?;
                tx.execute("DELETE FROM events WHERE id = ?1", [after.id])?;
            }
            (Some(before), after) => {
                // A series moved back takes its moved occurrences back with it.
                if let Some(after) = after
                    && before.rule.is_some()
                    && before.start != after.start
                {
                    super::shift_overrides(&tx, after.id, &after.start, &before.start)?;
                    // And those already waiting to come back, deleted by this same proposal.
                    for r in restores
                        .iter_mut()
                        .filter(|r: &&mut Event| r.recurrence_of == Some(after.id))
                    {
                        if let Some(rid) = &r.recurrence_id {
                            r.recurrence_id =
                                Some(super::shifted(rid, &after.start, &before.start));
                        }
                    }
                }
                // Its calendar may have gone since, or been made again as a link's.
                let calendar = super::merged_into(&tx, before.calendar)?;
                if super::calendar(&tx, calendar).map_or(true, |c| c.read_only) {
                    return Err(RevertError::Conflict(format!(
                        "the calendar {} was in was removed since",
                        before.title
                    )));
                }
                restores.push(Event {
                    calendar,
                    ..before.clone()
                })
            }
            (None, None) => {}
        }
    }
    // Events before the occurrences that point at them.
    restores.sort_by_key(|e| e.recurrence_of.is_some());
    for e in &restores {
        if e.recurrence_of
            .is_some_and(|of| super::event(&tx, of).is_err())
        {
            continue;
        }
        super::restore(
            &tx,
            &Event {
                updated_at: now,
                ..e.clone()
            },
        )?;
    }
    for n in &note_restores {
        notepad::restore(&tx, n, now)?;
    }
    // A deleted event back, the notes that were linked to it are again, if they're still there.
    for op in &ops {
        let Some(e) = op
            .before
            .as_ref()
            .filter(|_| op.after.is_none() && !op.links.is_empty())
        else {
            continue;
        };
        if super::event(&tx, e.id).is_err() {
            continue;
        }
        for n in &op.links {
            if notepad::note(&tx, *n).is_ok() {
                notepad::add_link(&tx, *n, e.id)?;
            }
        }
    }
    tx.execute(
        "UPDATE records SET reverted_at = ?2 WHERE id = ?1",
        params![record, now],
    )?;
    tx.commit()?;
    Ok(proposal)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::calendar::tests::{db, input, own};

    fn changes(v: Value) -> Vec<Change> {
        serde_json::from_value(v).unwrap()
    }

    #[test]
    fn a_colour_alone_is_a_change_the_card_shows() {
        let c = db();
        let cal = own(&c, "Personal");
        let gym = super::super::create_event(&c, input(cal, "Gym", "2026-12-15T07:30"), 1).unwrap();
        let recolour =
            |tint: Value| changes(json!([{"op": "update", "id": gym.id, "set": {"tint": tint}}]));
        let (batch, view) = preview(&c, recolour("teal".into())).unwrap();
        let row = &view["changes"][0];
        assert_eq!(row["changed"], json!(["colour"]));
        assert_eq!(
            (&row["before"]["colour"], &row["after"]["colour"]),
            (&Value::Null, &json!("teal"))
        );
        let record = apply(&c, 7, None, "Gym in teal", &batch, 2).unwrap();
        let tint = || super::super::event(&c, gym.id).unwrap().tint;
        assert_eq!(tint().as_deref(), Some("teal"));
        assert!(preview(&c, recolour("teal".into())).is_err());
        assert!(preview(&c, recolour("red".into())).is_err());
        // Null goes back to the calendar's.
        let (_, view) = preview(&c, recolour(Value::Null)).unwrap();
        assert_eq!(view["changes"][0]["after"]["colour"], Value::Null);
        revert(&c, record, 3).unwrap();
        assert_eq!(tint(), None);
    }

    /// Undone or approved after its calendar was merged, a change goes where the events went.
    #[test]
    fn changes_outlive_a_merge() {
        let c = db();
        let (club, mine) = (own(&c, "Club"), own(&c, "Mine"));
        let e = super::super::create_event(&c, input(club, "Session", "2026-12-15T18:00"), 1)
            .unwrap()
            .id;
        let (gone, _) = preview(&c, changes(json!([{"op": "delete", "id": e}]))).unwrap();
        let record = apply(&c, 1, None, "No session", &gone, 2).unwrap();
        let (new, _) = preview(
            &c,
            changes(json!([{"op": "create",
                "event": {"calendar": club, "title": "Belay", "start": "2026-12-16T18:00"}}])),
        )
        .unwrap();
        super::super::merge_calendar(&c, club, mine, 3).unwrap();
        revert(&c, record, 4).unwrap();
        apply(&c, 2, None, "Belay", &new, 5).unwrap();
        let there = super::super::events_of(&c, mine).unwrap();
        let mut titles: Vec<&str> = there.iter().map(|e| e.title.as_str()).collect();
        titles.sort_unstable();
        assert_eq!(titles, ["Belay", "Session"]);
        assert!(there.iter().any(|t| t.id == e));
    }

    #[test]
    fn a_proposal_is_checked_shown_applied_and_undone() {
        let c = db();
        let cal = own(&c, "Personal");
        let dentist =
            super::super::create_event(&c, input(cal, "Dentist", "2026-12-15T13:30"), 1).unwrap();
        let haircut =
            super::super::create_event(&c, input(cal, "Haircut", "2026-12-16T16:00"), 1).unwrap();
        let (batch, view) = preview(
            &c,
            changes(json!([
                {"op": "create", "event": {"calendar": cal, "title": "Gym", "start": "2026-12-17T07:30",
                    "rule": {"freq": "weekly", "by_day": ["TU", "TH"]}}},
                {"op": "update", "id": dentist.id, "set": {"start": "2026-12-18T10:00"}},
                {"op": "delete", "id": haircut.id},
            ])),
        )
        .unwrap();
        assert_eq!(
            view["counts"],
            json!({"create": 1, "update": 1, "delete": 1})
        );
        assert_eq!(
            view["changes"][0]["after"]["repeat"],
            "every week on Tue, Thu"
        );
        assert_eq!(view["changes"][1]["changed"], json!(["end", "start"]));
        let record = apply(&c, 7, Some(3), "Gym, dentist moved, no haircut", &batch, 2).unwrap();
        assert_eq!(
            super::super::event(&c, dentist.id).unwrap().start,
            "2026-12-18T10:00"
        );
        assert!(super::super::event(&c, haircut.id).is_err());
        assert_eq!(
            record_of_proposal(&c, 7, 3, "Gym, dentist moved, no haircut").unwrap(),
            Some((record, false))
        );
        // A proposal 7 of a chat vault made anew isn't this one.
        assert_eq!(
            record_of_proposal(&c, 7, 1, "Something else").unwrap(),
            None
        );
        assert_eq!(revert(&c, record, 3).unwrap(), Some(7));
        assert_eq!(
            super::super::event(&c, dentist.id).unwrap().start,
            "2026-12-15T13:30"
        );
        assert_eq!(
            super::super::event(&c, haircut.id).unwrap().title,
            "Haircut"
        );
        assert_eq!(super::super::calendar(&c, cal).unwrap().count, 2);
        assert!(matches!(
            revert(&c, record, 4),
            Err(RevertError::AlreadyReverted)
        ));
    }

    #[test]
    fn an_event_changed_since_stops_the_proposal() {
        let c = db();
        let cal = own(&c, "Personal");
        let e =
            super::super::create_event(&c, input(cal, "Dentist", "2026-12-15T13:30"), 1).unwrap();
        let (batch, _) = preview(&c, changes(json!([{"op": "delete", "id": e.id}]))).unwrap();
        let p: EventPatch = serde_json::from_value(json!({"title": "Dentist, Dr Sousa"})).unwrap();
        super::super::change_event(&c, e.id, p, 5).unwrap();
        assert!(matches!(
            apply(&c, 1, None, "x", &batch, 6),
            Err(ApplyError::Stale(_))
        ));
        assert!(super::super::event(&c, e.id).is_ok());
    }

    #[test]
    fn nuo_moving_a_series_and_deleting_a_moved_occurrence_is_undone_whole() {
        let c = db();
        let cal = own(&c, "Personal");
        let gym = super::super::create_event(
            &c,
            crate::calendar::EventInput {
                rule: Some(serde_json::from_value(json!({"freq": "weekly"})).unwrap()),
                ..input(cal, "Gym", "2026-12-01T07:30")
            },
            1,
        )
        .unwrap();
        // Tuesday the 15th moved to the evening.
        let moved =
            super::super::create_event(&c, input(cal, "Gym", "2026-12-15T19:00"), 1).unwrap();
        c.execute(
            "UPDATE events SET recurrence_of = ?1, recurrence_id = '2026-12-15T07:30' WHERE id = ?2",
            params![gym.id, moved.id],
        )
        .unwrap();
        let shown = |c: &Connection| -> Vec<String> {
            crate::calendar::occurrences(
                c,
                chrono::NaiveDate::from_ymd_opt(2026, 12, 15).unwrap(),
                chrono::NaiveDate::from_ymd_opt(2026, 12, 15).unwrap(),
                chrono_tz::Europe::Lisbon,
                &[],
            )
            .unwrap()
            .into_iter()
            .map(|o| o.start)
            .collect()
        };
        // The series an hour later, then the moved Tuesday deleted: nothing that Tuesday.
        let (batch, _) = preview(
            &c,
            changes(json!([
                {"op": "update", "id": gym.id, "set": {"start": "2026-12-01T08:30"}},
                {"op": "delete", "id": moved.id},
            ])),
        )
        .unwrap();
        let record = apply(&c, 1, Some(1), "x", &batch, 2).unwrap();
        assert!(shown(&c).is_empty(), "{:?}", shown(&c));
        // Undone: the series at 7:30 again, and the moved Tuesday back in its place.
        revert(&c, record, 3).unwrap();
        assert_eq!(shown(&c), ["2026-12-15T19:00"]);
        assert!(super::super::event(&c, gym.id).unwrap().exdates.is_empty());
    }

    #[test]
    fn a_series_made_all_day_keeps_its_skipped_and_moved_days_and_is_undone_whole() {
        let c = db();
        let cal = own(&c, "Personal");
        let gym = super::super::create_event(
            &c,
            crate::calendar::EventInput {
                rule: Some(serde_json::from_value(json!({"freq": "daily", "count": 4})).unwrap()),
                ..input(cal, "Gym", "2026-12-14T07:30")
            },
            1,
        )
        .unwrap();
        let moved =
            super::super::create_event(&c, input(cal, "Gym", "2026-12-16T19:00"), 1).unwrap();
        c.execute(
            "UPDATE events SET recurrence_of = ?1, recurrence_id = '2026-12-16T07:30' WHERE id = ?2",
            params![gym.id, moved.id],
        )
        .unwrap();
        c.execute(
            "UPDATE events SET exdates = '[\"2026-12-15T07:30\"]' WHERE id = ?1",
            [gym.id],
        )
        .unwrap();
        let shown = || -> Vec<String> {
            let day = |d| chrono::NaiveDate::from_ymd_opt(2026, 12, d).unwrap();
            crate::calendar::occurrences(&c, day(1), day(31), chrono_tz::Europe::Lisbon, &[])
                .unwrap()
                .into_iter()
                .map(|o| o.start)
                .collect()
        };
        let before = ["2026-12-14T07:30", "2026-12-16T19:00", "2026-12-17T07:30"];
        assert_eq!(shown(), before);
        // A day later too: the skipped and the moved one go with it.
        let (batch, _) = preview(
            &c,
            changes(json!([{"op": "update", "id": gym.id,
                "set": {"all_day": true, "start": "2026-12-15", "end": "2026-12-15"}}])),
        )
        .unwrap();
        let record = apply(&c, 1, Some(1), "x", &batch, 2).unwrap();
        assert_eq!(shown(), ["2026-12-15", "2026-12-16T19:00", "2026-12-18"]);
        revert(&c, record, 3).unwrap();
        assert_eq!(shown(), before);
    }

    #[test]
    fn deleting_a_series_shows_the_moved_occurrences_that_go_with_it() {
        let c = db();
        let cal = own(&c, "Personal");
        let gym = super::super::create_event(&c, input(cal, "Gym", "2026-12-15T07:30"), 1).unwrap();
        let moved =
            super::super::create_event(&c, input(cal, "Gym with Ana", "2026-12-16T19:00"), 1)
                .unwrap();
        c.execute(
            "UPDATE events SET recurrence_of = ?1, recurrence_id = '2026-12-16T07:30' WHERE id = ?2",
            [gym.id, moved.id],
        )
        .unwrap();
        let shown = |v: Value| {
            let (_, view) = preview(&c, changes(v)).unwrap();
            assert_eq!(view["counts"]["delete"], 2);
            let mut ids: Vec<i64> = view["changes"]
                .as_array()
                .unwrap()
                .iter()
                .map(|r| r["id"].as_i64().unwrap())
                .collect();
            ids.sort_unstable();
            ids
        };
        assert_eq!(
            shown(json!([{"op": "delete", "id": gym.id}])),
            [gym.id, moved.id]
        );
        // Named too: once each.
        assert_eq!(
            shown(json!([{"op": "delete", "id": gym.id}, {"op": "delete", "id": moved.id}])),
            [gym.id, moved.id]
        );
    }

    #[test]
    fn a_moved_occurrence_and_its_series_go_together_in_either_order() {
        for series_first in [false, true] {
            let c = db();
            let cal = own(&c, "Personal");
            let gym = super::super::create_event(
                &c,
                crate::calendar::EventInput {
                    rule: Some(serde_json::from_value(json!({"freq": "weekly"})).unwrap()),
                    ..input(cal, "Gym", "2026-12-01T07:30")
                },
                1,
            )
            .unwrap();
            let moved =
                super::super::create_event(&c, input(cal, "Gym", "2026-12-15T19:00"), 1).unwrap();
            c.execute(
                "UPDATE events SET recurrence_of = ?1, recurrence_id = '2026-12-15T07:30' WHERE id = ?2",
                params![gym.id, moved.id],
            )
            .unwrap();
            let (a, b) = (
                json!({"op": "delete", "id": gym.id}),
                json!({"op": "delete", "id": moved.id}),
            );
            let list = if series_first {
                json!([a, b])
            } else {
                json!([b, a])
            };
            let (batch, _) = preview(&c, changes(list)).unwrap();
            let record = apply(&c, 1, Some(1), "x", &batch, 2).unwrap();
            assert!(super::super::event(&c, gym.id).is_err());
            assert!(super::super::event(&c, moved.id).is_err());
            revert(&c, record, 3).unwrap();
            let back = super::super::event(&c, gym.id).unwrap();
            assert!(
                back.exdates.is_empty(),
                "{series_first}: {:?}",
                back.exdates
            );
            assert_eq!(
                super::super::event(&c, moved.id).unwrap().recurrence_of,
                Some(gym.id)
            );
            // A rename after the moved one went is seen against the series as it was.
            let (batch, _) = preview(
                &c,
                changes(json!([
                    {"op": "delete", "id": moved.id},
                    {"op": "update", "id": gym.id, "set": {"title": "Run"}},
                ])),
            )
            .unwrap();
            apply(&c, 2, Some(1), "y", &batch, 4).unwrap();
            assert_eq!(super::super::event(&c, gym.id).unwrap().title, "Run");
        }
    }

    #[test]
    fn nonsense_and_links_are_refused_with_which_change() {
        let c = db();
        let cal = own(&c, "Personal");
        let link = super::super::create_link(&c, "Proton", "sky", "https://a.b/c.ics", 1).unwrap();
        let e =
            super::super::create_event(&c, input(cal, "Dentist", "2026-12-15T13:30"), 1).unwrap();
        for (bad, says) in [
            (json!([]), "at least one"),
            (
                json!([{"op": "update", "id": 999, "set": {"title": "x"}}]),
                "change 1: no event",
            ),
            (
                json!([{"op": "update", "id": e.id, "set": {}}]),
                "nothing to change",
            ),
            (
                json!([{"op": "update", "id": e.id, "set": {"title": "Dentist"}}]),
                "already is",
            ),
            (
                json!([{"op": "delete", "id": e.id}, {"op": "delete", "id": e.id}]),
                "change 2",
            ),
            (
                json!([{"op": "create", "event": {"calendar": link.id, "title": "x", "start": "2026-12-15T10:00"}}]),
                "link's calendar",
            ),
        ] {
            let err = preview(&c, changes(bad)).unwrap_err();
            assert!(err.contains(says), "{err}");
        }
    }

    fn notes_now(c: &Connection) -> Vec<Note> {
        notepad::notes(c).unwrap()
    }

    #[test]
    fn a_note_with_its_task_is_one_change_and_undoes_as_one() {
        let c = db();
        let cal = own(&c, "Personal");
        let batch = changes(json!([{"op": "create_note",
            "note": {"title": "Before the review", "items": [{"text": "Numbers for Q4"}]},
            "task": {"calendar": cal, "title": "Prepare the review", "start": "2026-12-18", "all_day": true}}]));
        let (checked, view) = preview(&c, batch).unwrap();
        let rows = view["changes"].as_array().unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(
            (rows[0]["entity"].as_str(), rows[1]["entity"].as_str()),
            (Some("note"), Some("event"))
        );
        assert_eq!(rows[1]["linked"], true);
        assert_eq!(rows[0]["after"]["linked"], "Prepare the review");
        assert_eq!(rows[1]["after"]["kind"], "task");
        // One change as the turn counts them: it applies itself.
        let proposed = crate::proposals::Proposed {
            id: 1,
            call_id: "c".into(),
            summary: "s".into(),
            changes: crate::proposals::Batch::Calendar(checked.clone()),
            replaces: vec![],
            view: view.clone(),
        };
        assert!(crate::proposals::applies_itself(&[proposed]));
        let record = apply(&c, 1, None, "Review prep", &checked, 5).unwrap();
        let note = notes_now(&c).pop().unwrap();
        assert!(note.by_nuo);
        assert_eq!(note.events.len(), 1);
        assert!(super::super::event(&c, note.events[0]).unwrap().task);
        revert(&c, record, 6).unwrap();
        assert!(notes_now(&c).is_empty());
        assert!(super::super::event(&c, note.events[0]).is_err());
    }

    #[test]
    fn a_task_for_a_note_there_already_is_one_change_and_undoes_as_one() {
        let c = db();
        let cal = own(&c, "Personal");
        let gym = super::super::create_event(&c, input(cal, "Gym", "2026-12-15T07:30"), 1).unwrap();
        let n = notepad::create_once(
            &c,
            NoteInput {
                title: "Packing".into(),
                body: "Charger".into(),
                events: vec![gym.id],
                ..Default::default()
            },
            None,
            false,
            1,
        )
        .unwrap();
        let task = json!({"calendar": cal, "title": "Pack", "start": "2026-12-18T19:00", "reminders": [0]});
        let batch = changes(json!([{"op": "update_note", "id": n.id, "task": task}]));
        // Never taken for a change that changes nothing.
        assert!(!changes_nothing(&c, &batch[0]));
        let (checked, view) = preview(&c, batch).unwrap();
        let rows = view["changes"].as_array().unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0]["changed"], json!(["linked"]));
        assert_eq!(rows[0]["after"]["linked"], "Gym, Pack");
        assert_eq!(
            (&rows[1]["linked"], &rows[1]["after"]["kind"]),
            (&json!(true), &json!("task"))
        );
        // Kept as JSON until it's applied, and one change as the turn counts them.
        let checked: Vec<Change> = changes(serde_json::to_value(&checked).unwrap());
        assert!(crate::proposals::applies_itself(&[
            crate::proposals::Proposed {
                id: 1,
                call_id: "c".into(),
                summary: "s".into(),
                changes: crate::proposals::Batch::Calendar(checked.clone()),
                replaces: vec![],
                view: view.clone(),
            }
        ]));
        let record = apply(&c, 1, None, "Pack", &checked, 5).unwrap();
        let now = notepad::note(&c, n.id).unwrap();
        assert_eq!((now.events.len(), now.events[0]), (2, gym.id));
        let made = super::super::event(&c, now.events[1]).unwrap();
        assert!(made.task && made.reminders == [0]);
        revert(&c, record, 6).unwrap();
        assert_eq!(notepad::note(&c, n.id).unwrap().events, [gym.id]);
        assert!(super::super::event(&c, made.id).is_err());

        // Along with a change to the note and its links.
        let (checked, _) = preview(
            &c,
            changes(
                json!([{"op": "update_note", "id": n.id, "set": {"body": "Charger, socks"},
                "unlink": [gym.id], "task": task}]),
            ),
        )
        .unwrap();
        apply(&c, 2, None, "Pack", &checked, 7).unwrap();
        let now = notepad::note(&c, n.id).unwrap();
        assert_eq!((now.body.as_str(), now.events.len()), ("Charger, socks", 1));
        assert_ne!(now.events[0], gym.id);

        // It can repeat, and is a task all the same.
        let weekly = json!({"calendar": cal, "title": "Repack", "start": "2026-12-18T19:00",
            "reminders": [0], "rule": {"freq": "weekly"}});
        let (checked, view) = preview(
            &c,
            changes(json!([{"op": "update_note", "id": n.id, "task": weekly}])),
        )
        .unwrap();
        assert_eq!(view["changes"][1]["after"]["kind"], "task");
        apply(&c, 4, None, "Repack", &checked, 8).unwrap();
        let events = notepad::note(&c, n.id).unwrap().events;
        let made = super::super::event(&c, *events.last().unwrap()).unwrap();
        assert!(made.task && made.rule.is_some());

        // Not for a note in the bin.
        let (checked, _) =
            preview(&c, changes(json!([{"op": "delete_note", "id": n.id}]))).unwrap();
        apply(&c, 3, None, "Bin it", &checked, 9).unwrap();
        let err = preview(
            &c,
            changes(json!([{"op": "update_note", "id": n.id, "task": task}])),
        )
        .unwrap_err();
        assert!(err.contains("in the bin"), "{err}");
    }

    #[test]
    fn an_occurrence_ticked_shows_which_and_is_undone() {
        let c = db();
        let cal = own(&c, "Personal");
        let bins = super::super::create_event(
            &c,
            crate::calendar::EventInput {
                task: true,
                reminders: vec![0],
                rule: Some(serde_json::from_value(json!({"freq": "weekly"})).unwrap()),
                ..input(cal, "Bins", "2027-01-04T09:00")
            },
            1,
        )
        .unwrap();
        let tick = |on: Value| json!([{"op": "update", "id": bins.id, "set": {"done": true, "occurrences": on}}]);
        let (checked, view) = preview(&c, changes(tick(json!(["2027-01-11T09:00"])))).unwrap();
        let rows = view["changes"].as_array().unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0]["changed"], json!(["done"]));
        assert_eq!(rows[0]["after"]["start"], "2027-01-11T09:00");
        let record = apply(&c, 1, None, "Bins", &checked, 5).unwrap();
        let now = || super::super::event(&c, bins.id).unwrap();
        assert_eq!(now().done_on, ["2027-01-11T09:00"]);
        // Ticked already; and a tick that doesn't say which is refused.
        assert!(preview(&c, changes(tick(json!(["2027-01-11T09:00"])))).is_err());
        let err = preview(&c, changes(tick(json!([])))).unwrap_err();
        assert!(err.contains("occurrences"), "{err}");
        // Two at once are shown each.
        let two = tick(json!([
            "2027-01-18T09:00",
            "2027-01-25T09:00",
            "2027-01-25T09:00:00"
        ]));
        let (checked, view) = preview(&c, changes(two)).unwrap();
        assert_eq!(view["counts"]["update"], 2);
        // It's one event all the same, so it waits for nobody.
        assert!(crate::proposals::applies_itself(&[
            crate::proposals::Proposed {
                id: 1,
                call_id: "c".into(),
                summary: "s".into(),
                changes: crate::proposals::Batch::Calendar(checked),
                view,
                replaces: vec![],
            }
        ]));
        revert(&c, record, 6).unwrap();
        assert!(now().done_on.is_empty());
    }

    #[test]
    fn an_event_with_its_note() {
        let c = db();
        let cal = own(&c, "Personal");
        let (checked, view) = preview(
            &c,
            changes(json!([{"op": "create",
            "event": {"calendar": cal, "title": "Porto", "start": "2026-12-30", "all_day": true},
            "note": {"title": "Porto", "body": "Bridge at sunset"}}])),
        )
        .unwrap();
        assert_eq!(view["changes"][1]["after"]["linked"], "Porto");
        apply(&c, 1, None, "Porto", &checked, 5).unwrap();
        let note = notes_now(&c).pop().unwrap();
        assert_eq!(
            super::super::event(&c, note.events[0]).unwrap().title,
            "Porto"
        );
    }

    #[test]
    fn a_parcel_tracked_and_stopped_undoes_with_the_pin() {
        let c = db();
        let make = json!([{"op": "create_note",
            "note": {"title": "Shoes", "parcel": {"number": "rr123456785pt"}}}]);
        let (checked, view) = preview(&c, changes(make)).unwrap();
        let after = &view["changes"][0]["after"];
        assert_eq!(
            (&after["parcel"], &after["pinned"]),
            (&json!("RR123456785PT"), &json!(true))
        );
        let made = apply(&c, 1, None, "Shoes", &checked, 5).unwrap();
        let n = notes_now(&c).pop().unwrap();
        assert!(n.pinned && n.parcel.is_some());

        // The same one with its link is a change; without, it's none.
        let link = |set: Value| changes(json!([{"op": "update_note", "id": n.id, "set": set}]));
        let (_, view) = preview(
            &c,
            link(json!({"parcel": {"number": "RR123456785PT", "url": "https://x.example/1"}})),
        )
        .unwrap();
        assert_eq!(view["changes"][0]["changed"], json!(["parcel"]));
        assert_eq!(
            view["changes"][0]["after"]["parcel"],
            "RR123456785PT, with its link"
        );
        assert!(preview(&c, link(json!({"parcel": {"number": "RR123456785PT"}}))).is_err());

        let stop = json!([{"op": "update_note", "id": n.id, "set": {"parcel": null}}]);
        let (checked, view) = preview(&c, changes(stop.clone())).unwrap();
        assert_eq!(view["changes"][0]["changed"], json!(["parcel", "pinned"]));
        let stopped = apply(&c, 2, None, "Stop", &checked, 6).unwrap();
        let now = notepad::note(&c, n.id).unwrap();
        assert_eq!((now.pinned, now.parcel), (false, None));
        assert!(preview(&c, changes(stop)).is_err(), "nothing to stop");
        revert(&c, stopped, 7).unwrap();
        let back = notepad::note(&c, n.id).unwrap();
        assert!(back.pinned);
        assert_eq!(back.parcel.unwrap().was_pinned, Some(false));
        assert!(revert(&c, made, 8).is_err(), "changed since");

        let bad = json!([{"op": "create_note", "note": {"parcel": {"number": "soon"}}}]);
        assert!(
            preview(&c, changes(bad))
                .unwrap_err()
                .contains("tracking number")
        );
    }

    #[test]
    fn notes_change_link_bin_and_come_back() {
        let c = db();
        let cal = own(&c, "Personal");
        let gym = super::super::create_event(&c, input(cal, "Gym", "2026-12-15T07:30"), 1).unwrap();
        let trip =
            super::super::create_event(&c, input(cal, "Trip", "2026-12-20T07:30"), 1).unwrap();
        let n = notepad::create_once(
            &c,
            NoteInput {
                title: "Groceries".into(),
                items: vec![notepad::Item {
                    text: "Eggs".into(),
                    done: false,
                }],
                events: vec![gym.id],
                ..Default::default()
            },
            None,
            false,
            1,
        )
        .unwrap();
        let (checked, view) = preview(
            &c,
            changes(json!([{"op": "update_note", "id": n.id,
            "set": {"items": [{"text": "Eggs", "done": true}, {"text": "Milk"}], "pinned": true},
            "link": [trip.id], "unlink": [gym.id]}])),
        )
        .unwrap();
        let row = &view["changes"][0];
        assert_eq!(row["changed"], json!(["linked", "list", "pinned"]));
        assert_eq!(row["after"]["list"], "✓ Eggs\nMilk");
        assert_eq!(row["after"]["linked"], "Trip");
        let record = apply(&c, 1, None, "Groceries", &checked, 5).unwrap();
        let now = notepad::note(&c, n.id).unwrap();
        assert_eq!(now.events, vec![trip.id]);
        assert!(now.pinned && now.by_nuo && now.items[0].done);
        // Asked again, it's how the note already is.
        assert!(
            preview(
                &c,
                changes(json!([{"op": "update_note", "id": n.id, "set": {"pinned": true}}]))
            )
            .is_err()
        );
        revert(&c, record, 6).unwrap();
        let back = notepad::note(&c, n.id).unwrap();
        assert_eq!(
            (back.events.clone(), back.pinned, back.items.len()),
            (vec![gym.id], false, 1)
        );

        // Into the bin, and back out.
        let (checked, view) =
            preview(&c, changes(json!([{"op": "delete_note", "id": n.id}]))).unwrap();
        assert_eq!(view["changes"][0]["op"], "delete");
        let record = apply(&c, 2, None, "Bin it", &checked, 7).unwrap();
        assert_eq!(notepad::note(&c, n.id).unwrap().shelf, "trash");
        assert!(preview(&c, changes(json!([{"op": "delete_note", "id": n.id}]))).is_err());
        revert(&c, record, 8).unwrap();
        assert_eq!(notepad::note(&c, n.id).unwrap().shelf, "notes");

        // Changed by the user since it was proposed: approving fails.
        let (checked, _) = preview(
            &c,
            changes(json!([{"op": "update_note", "id": n.id, "set": {"title": "Shop"}}])),
        )
        .unwrap();
        notepad::change(
            &c,
            n.id,
            serde_json::from_value(json!({"title": "Mine"})).unwrap(),
            false,
            9,
        )
        .unwrap();
        assert!(matches!(
            apply(&c, 3, None, "x", &checked, 10),
            Err(ApplyError::Stale(_))
        ));
        // Linking to an event that isn't there is said at once.
        let err = preview(
            &c,
            changes(json!([{"op": "update_note", "id": n.id, "link": [999]}])),
        )
        .unwrap_err();
        assert!(err.contains("no event with id 999"), "{err}");
    }

    #[test]
    fn an_event_deleted_and_undone_keeps_its_notes() {
        let c = db();
        let cal = own(&c, "Personal");
        let gym = super::super::create_event(&c, input(cal, "Gym", "2026-12-15T07:30"), 1).unwrap();
        let n = notepad::create_once(
            &c,
            NoteInput {
                title: "Routine".into(),
                events: vec![gym.id],
                ..Default::default()
            },
            None,
            false,
            1,
        )
        .unwrap();
        let (checked, _) = preview(&c, changes(json!([{"op": "delete", "id": gym.id}]))).unwrap();
        let record = apply(&c, 1, None, "No gym", &checked, 5).unwrap();
        assert!(notepad::note(&c, n.id).unwrap().events.is_empty());
        revert(&c, record, 6).unwrap();
        assert_eq!(notepad::note(&c, n.id).unwrap().events, vec![gym.id]);
    }

    #[test]
    fn approving_later_doesnt_bring_back_a_link_to_a_deleted_event() {
        let c = db();
        let cal = own(&c, "Personal");
        let trip =
            super::super::create_event(&c, input(cal, "Porto", "2026-12-20T07:30"), 1).unwrap();
        let dentist =
            super::super::create_event(&c, input(cal, "Dentist", "2026-12-21T09:00"), 1).unwrap();
        let n = notepad::create_once(
            &c,
            NoteInput {
                title: "Trip".into(),
                events: vec![trip.id],
                ..Default::default()
            },
            Some("key-abcdefgh"),
            false,
            1,
        )
        .unwrap();
        let (checked, _) = preview(&c, changes(json!([{"op": "update_note", "id": n.id, "link": [dentist.id], "set": {"pinned": true}}]))).unwrap();
        // The user deletes Porto before approving.
        super::super::delete_event(&c, trip.id, 2).unwrap();
        let record = apply(&c, 1, None, "x", &checked, 5).unwrap();
        let now = notepad::note(&c, n.id).unwrap();
        assert_eq!(now.events, vec![dentist.id]);
        // A tick or a pin is still the user's note; and undone, it keeps its key.
        assert!(!now.by_nuo);
        revert(&c, record, 6).unwrap();
        let again = notepad::create_once(
            &c,
            NoteInput {
                title: "Trip".into(),
                ..Default::default()
            },
            Some("key-abcdefgh"),
            false,
            7,
        )
        .unwrap();
        assert_eq!(again.id, n.id);
        // New words are Nuo's.
        let (checked, _) = preview(
            &c,
            changes(json!([{"op": "update_note", "id": n.id, "set": {"title": "Porto trip"}}])),
        )
        .unwrap();
        apply(&c, 2, None, "x", &checked, 8).unwrap();
        assert!(notepad::note(&c, n.id).unwrap().by_nuo);
    }

    #[test]
    fn nuo_bins_notes_only_by_deleting_them() {
        let c = db();
        let cal = own(&c, "Personal");
        let n = notepad::create_once(
            &c,
            NoteInput {
                title: "x".into(),
                ..Default::default()
            },
            None,
            false,
            1,
        )
        .unwrap();
        for bad in [
            json!([{"op": "create_note", "note": {"title": "x", "shelf": "trash"}}]),
            json!([{"op": "update_note", "id": n.id, "set": {"shelf": "trash"}}]),
            json!([{"op": "create", "event": {"calendar": cal, "title": "x", "start": "2026-12-30"}, "note": {"title": "x", "shelf": "trash"}}]),
            json!([{"op": "update_note", "id": n.id, "link": [], "set": {"events": [999]}}]),
        ] {
            assert!(preview(&c, changes(bad.clone())).is_err(), "{bad}");
        }
    }

    #[test]
    fn a_change_past_where_the_card_cuts_a_long_note_is_still_a_change() {
        let c = db();
        let long = "a".repeat(900);
        let n = notepad::create_once(
            &c,
            NoteInput {
                title: "House".into(),
                body: long.clone(),
                ..Default::default()
            },
            None,
            false,
            1,
        )
        .unwrap();
        let more = format!("{long}\n- call the plumber");
        let (checked, view) = preview(
            &c,
            changes(json!([{"op": "update_note", "id": n.id, "set": {"body": more}}])),
        )
        .unwrap();
        assert_eq!(view["changes"][0]["changed"], json!(["text"]));
        assert!(
            view["changes"][0]["after"]["text"]
                .as_str()
                .unwrap()
                .ends_with('…')
        );
        assert!(!changes_nothing(&c, &checked[0]));
        apply(&c, 1, None, "x", &checked, 5).unwrap();
        assert!(notepad::note(&c, n.id).unwrap().body.ends_with("plumber"));
    }

    #[test]
    fn undo_isnt_refused_over_links_put_back_in_another_order() {
        let c = db();
        let cal = own(&c, "Personal");
        let a = super::super::create_event(&c, input(cal, "A", "2026-12-20T07:30"), 1).unwrap();
        let b = super::super::create_event(&c, input(cal, "B", "2026-12-21T07:30"), 1).unwrap();
        let n = notepad::create_once(
            &c,
            NoteInput {
                title: "x".into(),
                events: vec![a.id, b.id],
                ..Default::default()
            },
            None,
            false,
            1,
        )
        .unwrap();
        let (checked, _) = preview(
            &c,
            changes(json!([{"op": "update_note", "id": n.id, "set": {"pinned": true}}])),
        )
        .unwrap();
        let first = apply(&c, 1, None, "pin", &checked, 5).unwrap();
        let (checked, _) = preview(&c, changes(json!([{"op": "delete", "id": a.id}]))).unwrap();
        let second = apply(&c, 2, None, "delete A", &checked, 6).unwrap();
        revert(&c, second, 7).unwrap();
        assert_eq!(notepad::note(&c, n.id).unwrap().events, vec![b.id, a.id]);
        revert(&c, first, 8).unwrap();
        assert!(!notepad::note(&c, n.id).unwrap().pinned);
    }

    #[test]
    fn links_are_worked_out_when_approved() {
        let c = db();
        let cal = own(&c, "Personal");
        let e = super::super::create_event(&c, input(cal, "E", "2026-12-20T07:30"), 1).unwrap();
        let f = super::super::create_event(&c, input(cal, "F", "2026-12-21T07:30"), 1).unwrap();
        let n = notepad::create_once(
            &c,
            NoteInput {
                title: "x".into(),
                events: vec![e.id],
                ..Default::default()
            },
            None,
            false,
            1,
        )
        .unwrap();
        // Nuo deletes E, then proposes linking the note to F; the delete is undone before approving.
        let (checked, _) = preview(&c, changes(json!([{"op": "delete", "id": e.id}]))).unwrap();
        let deleted = apply(&c, 1, None, "x", &checked, 5).unwrap();
        let (link, _) = preview(
            &c,
            changes(json!([{"op": "update_note", "id": n.id, "link": [f.id]}])),
        )
        .unwrap();
        revert(&c, deleted, 6).unwrap();
        apply(&c, 2, None, "x", &link, 7).unwrap();
        let mut got = notepad::note(&c, n.id).unwrap().events;
        got.sort();
        assert_eq!(got, vec![e.id, f.id]);
        // Links change one way or the other, not both.
        assert!(preview(&c, changes(json!([{"op": "update_note", "id": n.id, "link": [f.id], "set": {"events": []}}]))).is_err());
    }
}
