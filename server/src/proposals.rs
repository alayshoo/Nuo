//! Proposals: changes to the user's data that the model asked for, waiting
//! for the user to approve or reject them. Stored in the chat vault, with
//! the turn that made them; applied on approval to the finance vault
//! (`finance::changes`) or the calendar vault (`calendar::changes`), as the
//! proposal's domain says.
//!
//! One kind doesn't wait: when a turn changes a single calendar event and
//! nothing else in the calendar ([`applies_itself`]), it is applied as the
//! turn is stored, and the user can undo it like any other.
//!
//! The model learns the outcome in a note before the user's next message
//! (`notes`); the result of its `propose_changes` call is replayed as it
//! was sent ([`status_for_model`] wrote it), except in conversations from
//! before prompts were frozen, whose proposals show their status then.

use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;
use serde_json::{Value, json};

use crate::finance::changes::Change;

/// Applied by the chat vault (see `chat::MIGRATIONS`).
pub const MIGRATION: &str = "
CREATE TABLE proposals (
    -- AUTOINCREMENT: a finance record names its proposal, so ids are never reused.
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    conversation_id INTEGER NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    turn_id INTEGER NOT NULL REFERENCES turns(id) ON DELETE CASCADE,
    -- The propose_changes call that made it.
    call_id TEXT NOT NULL,
    summary TEXT NOT NULL,
    -- JSON array of finance::changes::Change: what approval applies.
    changes TEXT NOT NULL,
    -- JSON: the readable view for the review card.
    view TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('pending','applying','applied','rejected','failed','reverted')),
    -- The user's note when rejecting, or why applying failed.
    note TEXT,
    -- The finance record it was applied as.
    record_id INTEGER,
    created_at INTEGER NOT NULL,
    decided_at INTEGER
);
CREATE INDEX proposals_conversation ON proposals(conversation_id);
CREATE INDEX proposals_status ON proposals(status);
";

/// Applied by the chat vault after [`MIGRATION`]: proposals for the calendar too.
pub const DOMAIN_MIGRATION: &str =
    "ALTER TABLE proposals ADD COLUMN domain TEXT NOT NULL DEFAULT 'finance'";

/// Applied by the chat vault: whether a proposal was applied without the user's approval.
pub const AUTO_MIGRATION: &str = "ALTER TABLE proposals ADD COLUMN auto INTEGER NOT NULL DEFAULT 0";

/// Applied by the chat vault: the newer proposal that took a waiting one's
/// place. Its `status` is stored as `rejected`: that column's CHECK is from
/// before proposals could be replaced.
pub const REPLACED_MIGRATION: &str = "
ALTER TABLE proposals ADD COLUMN replaced_by INTEGER;
CREATE INDEX proposals_replaced ON proposals(replaced_by) WHERE replaced_by IS NOT NULL";

/// What approving a proposal applies, and to which vault.
#[derive(Debug, Clone, PartialEq)]
pub enum Batch {
    Finance(Vec<Change>),
    Calendar(Vec<crate::calendar::changes::Change>),
}

impl Batch {
    pub fn domain(&self) -> &'static str {
        match self {
            Batch::Finance(_) => "finance",
            Batch::Calendar(_) => "calendar",
        }
    }

    fn to_json(&self) -> String {
        match self {
            Batch::Finance(c) => serde_json::to_string(c),
            Batch::Calendar(c) => serde_json::to_string(c),
        }
        .expect("serializable")
    }
}

/// A proposal made during a turn, stored with it.
#[derive(Debug, Clone)]
pub struct Proposed {
    /// Its own already, so the model can name it (see [`reserve_id`]).
    pub id: i64,
    pub call_id: String,
    pub summary: String,
    pub changes: Batch,
    pub view: Value,
    /// Waiting proposals of earlier turns whose place it takes, by id.
    pub replaces: Vec<i64>,
}

/// Whether a turn's calendar proposal is applied without asking: it is the
/// turn's only one and changes a single event or note. With more than one event
/// changed in the turn, all of them wait for the user. Counted as the card
/// shows them: a series deleted with its moved occurrences is more than one.
/// One that corrects a proposal the user is reviewing waits as that did.
pub fn applies_itself(proposed: &[Proposed]) -> bool {
    changes_one_event(proposed)
        && !proposed
            .iter()
            .any(|p| p.changes.domain() == "calendar" && !p.replaces.is_empty())
}

/// Whether a turn has one calendar proposal, for a single event or note.
pub fn changes_one_event(proposed: &[Proposed]) -> bool {
    let mut events = proposed.iter().filter_map(|p| match &p.changes {
        Batch::Calendar(c) => Some(
            // What's made alongside another, as a note with its event, is part of it.
            c.len().max(p.view["changes"].as_array().map_or(0, |rows| {
                // Occurrences of one event ticked off are a row each.
                let mut seen = std::collections::HashSet::new();
                rows.iter()
                    .filter(|r| r["linked"] != true)
                    .filter(|r| {
                        r["id"].is_null() || seen.insert((r["entity"].as_str(), r["id"].as_i64()))
                    })
                    .count()
            })),
        ),
        Batch::Finance(_) => None,
    });
    events.next() == Some(1) && events.next().is_none()
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Proposal {
    pub id: i64,
    /// `finance` or `calendar`: the data it changes.
    pub domain: String,
    pub conversation_id: i64,
    pub turn_id: i64,
    pub call_id: String,
    pub summary: String,
    /// `pending`, `applying` (approved, being applied), `applied`,
    /// `rejected`, `failed`, `reverted` (applied, then undone) or `replaced`
    /// (by a newer proposal, before it was decided; not shown in the chat).
    pub status: String,
    /// Applied without the user's approval (see [`applies_itself`]).
    pub auto: bool,
    pub note: Option<String>,
    pub record_id: Option<i64>,
    pub created_at: i64,
    pub decided_at: Option<i64>,
    /// The proposals whose place it took, by id.
    pub replaces: Vec<i64>,
    /// What the card shows: counts, totals, each change before and after.
    pub view: Value,
}

pub const MAX_NOTE_CHARS: usize = 2000;

/// Why a correction isn't left waiting: approving it too would apply both.
const APPROVED_FIRST: &str =
    "The version it corrects was approved first, while this one was being made.";

/// An id no proposal has or will be given, for one made before its turn is stored.
pub fn reserve_id(conn: &Connection) -> rusqlite::Result<i64> {
    let tx = conn.unchecked_transaction()?;
    // Where AUTOINCREMENT keeps the last id given; no row until the first.
    let raised = tx.execute(
        "UPDATE sqlite_sequence SET seq = seq + 1 WHERE name = 'proposals'",
        [],
    )?;
    if raised == 0 {
        tx.execute(
            "INSERT INTO sqlite_sequence (name, seq) VALUES ('proposals', 1)",
            [],
        )?;
    }
    let id = tx.query_row(
        "SELECT seq FROM sqlite_sequence WHERE name = 'proposals'",
        [],
        |r| r.get(0),
    )?;
    tx.commit()?;
    Ok(id)
}

/// Store a turn's proposals, inside the turn's transaction. Those they
/// replace stop waiting; if the user approved one of them meanwhile, the new
/// one is stored as failed instead.
pub fn insert(
    conn: &Connection,
    conversation_id: i64,
    turn_id: i64,
    proposed: &[Proposed],
    now: i64,
) -> rusqlite::Result<Vec<Proposal>> {
    let mut out = Vec::with_capacity(proposed.len());
    for p in proposed {
        let mut approved = false;
        for id in &p.replaces {
            approved |= get(conn, *id)?
                .is_some_and(|old| matches!(old.status.as_str(), "applying" | "applied"));
        }
        let (status, note) = if approved {
            ("failed", Some(APPROVED_FIRST))
        } else {
            ("pending", None)
        };
        let decided_at = approved.then_some(now);
        conn.execute(
            "INSERT INTO proposals (conversation_id, turn_id, call_id, summary, changes, view, status, created_at, domain, note, decided_at, id)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?9, ?7, ?8, ?10, ?11, ?12)",
            params![
                conversation_id,
                turn_id,
                p.call_id,
                p.summary,
                p.changes.to_json(),
                p.view.to_string(),
                now,
                p.changes.domain(),
                status,
                note,
                decided_at,
                p.id
            ],
        )?;
        let id = p.id;
        let mut replaces = Vec::new();
        for old in p.replaces.iter().filter(|_| !approved) {
            // Only if it still waits: one rejected meanwhile stays so.
            let replaced = conn.execute(
                "UPDATE proposals SET status = 'rejected', replaced_by = ?2, decided_at = ?3
                 WHERE id = ?1 AND conversation_id = ?4 AND status = 'pending'",
                params![old, id, now, conversation_id],
            )?;
            if replaced == 1 {
                replaces.push(*old);
            }
        }
        out.push(Proposal {
            id,
            domain: p.changes.domain().into(),
            conversation_id,
            turn_id,
            call_id: p.call_id.clone(),
            summary: p.summary.clone(),
            status: status.into(),
            auto: false,
            note: note.map(Into::into),
            record_id: None,
            created_at: now,
            decided_at,
            replaces,
            view: p.view.clone(),
        });
    }
    Ok(out)
}

const SELECT: &str =
    "SELECT id, conversation_id, turn_id, call_id, summary, status, note, record_id,
                             created_at, decided_at, view, domain, auto, replaced_by,
                             (SELECT json_group_array(id) FROM proposals old
                              WHERE old.replaced_by = proposals.id) FROM proposals";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Proposal> {
    let view: String = r.get(10)?;
    let replaced_by: Option<i64> = r.get(13)?;
    let replaces: String = r.get(14)?;
    Ok(Proposal {
        id: r.get(0)?,
        domain: r.get(11)?,
        conversation_id: r.get(1)?,
        turn_id: r.get(2)?,
        call_id: r.get(3)?,
        summary: r.get(4)?,
        status: match replaced_by {
            Some(_) => "replaced".into(),
            None => r.get(5)?,
        },
        auto: r.get(12)?,
        note: r.get(6)?,
        record_id: r.get(7)?,
        created_at: r.get(8)?,
        decided_at: r.get(9)?,
        replaces: serde_json::from_str(&replaces).unwrap_or_default(),
        view: serde_json::from_str(&view).unwrap_or(Value::Null),
    })
}

pub fn get(conn: &Connection, id: i64) -> rusqlite::Result<Option<Proposal>> {
    conn.query_row(&format!("{SELECT} WHERE id = ?1"), [id], row)
        .optional()
}

/// The changes approval would apply.
pub fn changes(conn: &Connection, id: i64) -> rusqlite::Result<Option<Batch>> {
    let raw: Option<(String, String)> = conn
        .query_row(
            "SELECT changes, domain FROM proposals WHERE id = ?1",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let bad = |e: serde_json::Error| {
        rusqlite::Error::FromSqlConversionFailure(0, rusqlite::types::Type::Text, e.into())
    };
    raw.map(|(j, domain)| match domain.as_str() {
        "calendar" => serde_json::from_str(&j).map(Batch::Calendar).map_err(bad),
        _ => serde_json::from_str(&j).map(Batch::Finance).map_err(bad),
    })
    .transpose()
}

pub fn of_conversation(conn: &Connection, conversation_id: i64) -> rusqlite::Result<Vec<Proposal>> {
    conn.prepare(&format!("{SELECT} WHERE conversation_id = ?1 ORDER BY id"))?
        .query_map([conversation_id], row)?
        .collect()
}

/// Those the model knows of: made since the conversation was last reset.
pub fn since_reset(conn: &Connection, conversation_id: i64) -> rusqlite::Result<Vec<Proposal>> {
    let after = crate::compaction::reset_turn(conn, conversation_id)?;
    let mut proposals = of_conversation(conn, conversation_id)?;
    proposals.retain(|p| p.turn_id > after);
    Ok(proposals)
}

/// Every proposal not yet settled, oldest first.
pub fn pending(conn: &Connection) -> rusqlite::Result<Vec<Proposal>> {
    conn.prepare(&format!(
        "{SELECT} WHERE status IN ('pending', 'applying') ORDER BY id"
    ))?
    .query_map([], row)?
    .collect()
}

/// Proposal `id`, applied as finance record `record_id`, which has now been
/// reverted. Matched on the conversation and summary too, as the record
/// names them, in case ids were ever reused.
pub fn mark_reverted(
    conn: &Connection,
    id: i64,
    conversation_id: i64,
    summary: &str,
    record_id: i64,
    now: i64,
) -> rusqlite::Result<()> {
    conn.execute(
        "UPDATE proposals SET status = 'reverted', decided_at = ?5
         WHERE id = ?1 AND conversation_id = ?2 AND summary = ?3 AND record_id = ?4
           AND status = 'applied'",
        params![id, conversation_id, summary, record_id, now],
    )?;
    Ok(())
}

/// Mark a proposal as being applied, so a rejection can't land while it
/// is. True if it was pending (or a lost earlier approval left it
/// `applying`): the caller then applies it. `auto`: without the user's approval.
pub fn claim(conn: &Connection, id: i64, auto: bool) -> rusqlite::Result<bool> {
    Ok(conn.execute(
        "UPDATE proposals SET status = 'applying', auto = ?2 WHERE id = ?1 AND status IN ('pending', 'applying')",
        params![id, auto],
    )? == 1)
}

/// A proposal being applied without approval that couldn't be: it waits for
/// the user like any other.
pub fn put_back(conn: &Connection, id: i64) -> rusqlite::Result<()> {
    conn.execute(
        "UPDATE proposals SET status = 'pending', auto = 0 WHERE id = ?1 AND status = 'applying'",
        [id],
    )?;
    Ok(())
}

/// Settle a proposal that is in status `from`. False if it isn't (or
/// doesn't exist).
pub fn decide(
    conn: &Connection,
    id: i64,
    from: &str,
    status: &str,
    note: Option<&str>,
    record_id: Option<i64>,
    now: i64,
) -> rusqlite::Result<bool> {
    Ok(conn.execute(
        "UPDATE proposals SET status = ?3, note = ?4, record_id = ?5, decided_at = ?6
         WHERE id = ?1 AND status = ?2",
        params![id, from, status, note, record_id, now],
    )? == 1)
}

/// What a proposal's status means, for the model. `auto`: it was applied without approval.
pub fn meaning(status: &str, auto: bool) -> &'static str {
    match status {
        "applying" if auto => "It is being applied. Don't propose it again.",
        "applied" if auto => "It is applied; as a single calendar change it needed no approval.",
        "reverted" if auto => {
            "It was applied without approval, then the user undid it: none of it is in the data any more."
        }
        "failed" if auto => {
            "It could not be applied (the data changed since): nothing was applied. Propose it again if it still makes sense."
        }
        "pending" => "Waiting for the user's review: nothing is applied yet.",
        "applying" => "The user approved it and it is being applied. Don't propose it again.",
        "applied" => "The user approved it and it is applied.",
        "reverted" => "The user approved it, then undid it: none of it is in the data any more.",
        "rejected" => "The user rejected it: nothing was applied. Their note, if any, says why.",
        "failed" => {
            "It could not be applied (the data changed since): nothing was applied. Propose it again if it still makes sense."
        }
        "replaced" => "You replaced it with a newer proposal: nothing of it was applied.",
        _ => "",
    }
}

/// How `p` stands, as a note or a checkpoint tells the model: what its
/// status means, why, and its record.
pub fn standing(p: &Proposal) -> String {
    let mut line = meaning(&p.status, p.auto).to_string();
    if let Some(n) = &p.note {
        line.push_str(&if p.status == "rejected" {
            format!(" Their note: {n}")
        } else {
            format!(" Reason: {n}")
        });
    }
    if let Some(r) = p.record_id {
        line.push_str(&format!(" Record {r}."));
    }
    line
}

/// What the model sees as the result of the call that made `p`.
pub fn status_for_model(p: &Proposal) -> String {
    let mut v = json!({ "proposal": p.id, "summary": p.summary });
    v["status"] = p.status.clone().into();
    v["meaning"] = meaning(&p.status, p.auto).into();
    if let Some(n) = &p.note {
        v[if p.status == "rejected" {
            "user_note"
        } else {
            "reason"
        }] = n.clone().into();
    }
    if let Some(r) = p.record_id {
        v["record"] = r.into();
    }
    v.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_status_has_its_own_meaning_for_the_model() {
        for status in [
            "pending", "applying", "applied", "rejected", "failed", "reverted", "replaced",
        ] {
            let p = Proposal {
                id: 1,
                domain: "finance".into(),
                conversation_id: 1,
                turn_id: 1,
                call_id: "c".into(),
                summary: "s".into(),
                status: status.into(),
                auto: false,
                note: None,
                record_id: None,
                created_at: 0,
                decided_at: None,
                replaces: vec![],
                view: Value::Null,
            };
            let v: Value = serde_json::from_str(&status_for_model(&p)).unwrap();
            assert_eq!(v["status"], status);
            assert!(!v["meaning"].as_str().unwrap().is_empty(), "{status}");
        }
        // Nothing says the user approved what they weren't asked about.
        for status in ["applying", "applied", "failed", "reverted"] {
            assert!(!meaning(status, true).contains("pproved"), "{status}");
        }
    }

    #[test]
    fn only_a_turns_single_calendar_change_applies_itself() {
        use crate::calendar::changes::Change as Cal;
        let calendar = |n: i64| Proposed {
            id: n,
            call_id: "c".into(),
            summary: "s".into(),
            changes: Batch::Calendar((1..=n).map(|id| Cal::Delete { id, seen: None }).collect()),
            view: Value::Null,
            replaces: vec![],
        };
        let finance = Proposed {
            changes: Batch::Finance(vec![]),
            ..calendar(0)
        };
        assert!(applies_itself(&[calendar(1)]));
        assert!(applies_itself(&[finance.clone(), calendar(1)]));
        assert!(!applies_itself(&[calendar(2)]));
        assert!(!applies_itself(&[calendar(1), calendar(1)]));
        assert!(!applies_itself(&[finance]));
        // One change that takes another event with it.
        let sweeping = Proposed {
            view: json!({"changes": [{}, {}]}),
            ..calendar(1)
        };
        assert!(!applies_itself(&[sweeping]));
        assert!(!applies_itself(&[]));
        // A correction of one the user is reviewing waits too.
        let correction = Proposed {
            replaces: vec![3],
            ..calendar(1)
        };
        assert!(!applies_itself(&[correction]));
    }
}
