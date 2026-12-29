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

use std::collections::HashSet;

use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

use super::{CalendarError, Event, EventInput, EventPatch};

/// Changes in one proposal.
pub const MAX_CHANGES: usize = 200;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "op", rename_all = "lowercase")]
pub enum Change {
    Create {
        event: EventInput,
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
}

impl Change {
    /// The event it changes or removes; none for a new one.
    pub fn event_id(&self) -> Option<i64> {
        match self {
            Change::Create { .. } => None,
            Change::Update { id, .. } | Change::Delete { id, .. } => Some(*id),
        }
    }
}

/// One event before and after a change applied: what undoing puts back.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
struct Op {
    before: Option<Event>,
    after: Option<Event>,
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
            Change::Create { event } => {
                let checked = super::check(event.clone()).map_err(at)?;
                super::own_calendar(c, checked.calendar).map_err(at)?;
                creates += 1;
                rows.push(
                    json!({"op": "create", "entity": "event", "id": null, "before": null,
                    "after": readable(&checked_view(&checked), &names), "changed": []}),
                );
                out.push(Change::Create { event });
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
                let checked = super::check(set.onto(&before)).map_err(at)?;
                if checked.calendar != before.calendar {
                    super::own_calendar(c, checked.calendar).map_err(at)?;
                }
                let (b, a) = (
                    readable(&event_view(&before), &names),
                    readable(&checked_view(&checked), &names),
                );
                let changed: Vec<&String> = a.keys().filter(|k| a.get(*k) != b.get(*k)).collect();
                if changed.is_empty() {
                    return Err(format!(
                        "change {}: that's how event {id} already is",
                        n + 1
                    ));
                }
                updates += 1;
                rows.push(json!({"op": "update", "entity": "event", "id": id, "before": b, "after": a, "changed": changed}));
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
    let Change::Update { id, set, .. } = change else {
        return false;
    };
    let names = Default::default();
    super::own_event(c, *id).is_ok_and(|before| {
        super::check(set.onto(&before)).is_ok_and(|e| {
            e.calendar == before.calendar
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
    if v.task {
        m.insert("done".into(), v.done.into());
    }
    // None: the calendar's own.
    m.insert("colour".into(), v.tint.map_or(Value::Null, Value::from));
    m.insert("place".into(), v.place.map_or(Value::Null, Value::from));
    m.insert("notes".into(), v.notes.map_or(Value::Null, Value::from));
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
            Change::Create { event } => {
                let e = super::check(event.clone()).map_err(|e| stale(n, e))?;
                super::own_calendar(&tx, e.calendar).map_err(|e| stale(n, e))?;
                let id = super::insert(&tx, &e, &super::new_uid(), None, now)?;
                ops.push(Op {
                    before: None,
                    after: Some(super::event(&tx, id).map_err(|e| stale(n, e))?),
                });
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
                let e = super::check(set.onto(&before)).map_err(|e| stale(n, e))?;
                if e.calendar != before.calendar {
                    super::own_calendar(&tx, e.calendar).map_err(|e| stale(n, e))?;
                }
                super::update(&tx, *id, &e, now)?;
                first_seen.entry(*id).or_insert(before.updated_at);
                ops.push(Op {
                    before: Some(before),
                    after: Some(super::event(&tx, *id).map_err(|e| stale(n, e))?),
                });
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
                tx.execute("DELETE FROM events WHERE recurrence_of = ?1", [id])?;
                tx.execute("DELETE FROM events WHERE id = ?1", [id])?;
                ops.push(Op {
                    before: Some(before),
                    after: None,
                });
                if let Some((was, is)) = series {
                    ops.push(Op {
                        before: Some(was),
                        after: Some(is),
                    });
                }
                ops.extend(moved.into_iter().map(|m| Op {
                    before: Some(m),
                    after: None,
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
    for op in ops.iter().rev() {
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
                    && before.all_day == after.all_day
                    && before.start != after.start
                {
                    super::shift_overrides(
                        &tx,
                        after.id,
                        &after.start,
                        &before.start,
                        before.all_day,
                    )?;
                    // And those already waiting to come back, deleted by this same proposal.
                    for r in restores
                        .iter_mut()
                        .filter(|r: &&mut Event| r.recurrence_of == Some(after.id))
                    {
                        if let Some(rid) = &r.recurrence_id {
                            r.recurrence_id = Some(super::shifted(
                                rid,
                                &after.start,
                                &before.start,
                                before.all_day,
                            ));
                        }
                    }
                }
                // Its calendar may have gone since, or been made again as a link's.
                if super::calendar(&tx, before.calendar).map_or(true, |c| c.read_only) {
                    return Err(RevertError::Conflict(format!(
                        "the calendar {} was in was removed since",
                        before.title
                    )));
                }
                restores.push(before.clone())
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
}
