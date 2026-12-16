//! What the model knows in a conversation, and the notes that tell it what
//! changed since.
//!
//! A conversation's system prompt is rendered once, on its first turn, and
//! sent unchanged on every later one: anything earlier in a request than
//! the newest messages must stay byte for byte the same, or the provider
//! reads the whole conversation again at full price instead of from its
//! cache. What changes in the meantime (the date, memories edited in the
//! app or by another conversation, a proposal the user decided on) reaches
//! the model as a short note before the user's next message, stored with
//! that message so later turns replay it as it was sent.
//!
//! A note says only what changes what the model believes: [`Known`] is that
//! belief, kept with the conversation. A memory whose text changed but that
//! the model never read gets no note (reading it gives the new text anyway);
//! one it read, or that is pinned and so shown in full, does. Its own reads
//! and writes ([`Seen`]) update what it knows without a note.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::{memory::Memory, proposals::Proposal};

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Known {
    /// The day the model was last told it is, as the system prompt writes it.
    pub date: String,
    /// Each memory as the model last saw it.
    #[serde(default)]
    pub memories: BTreeMap<i64, KnownMemory>,
    /// The status of each proposal the model was last told.
    #[serde(default)]
    pub proposals: BTreeMap<i64, String>,
    /// Proposals made before conversations were frozen: their call's result
    /// is shown with this status, the one it had when the conversation was
    /// frozen (earlier, it was shown as it stood at each turn). Results of
    /// later proposals are replayed as stored.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub proposal_results: BTreeMap<i64, String>,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct KnownMemory {
    pub summary: String,
    /// A digest of the text the model has seen: in the prompt if pinned, or
    /// read or written in the conversation. None: only the summary.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text: Option<String>,
}

/// What the model learned about a memory through its own tool calls.
#[derive(Debug, Clone, PartialEq)]
pub enum Seen {
    /// It read the memory in full.
    Read {
        id: i64,
        summary: String,
        text: String,
    },
    /// It created or changed it; `text` when it sent the text.
    Wrote {
        id: i64,
        summary: String,
        text: Option<String>,
    },
    Deleted {
        id: i64,
    },
}

pub fn digest(text: &str) -> String {
    hex::encode(&Sha256::digest(text.as_bytes())[..8])
}

impl Known {
    /// What a system prompt rendered now tells the model: `today`, pinned
    /// memories in full, the rest by summary. A conversation from before
    /// prompts were frozen also starts here, with its proposals as they
    /// stand, which its history keeps showing them as.
    pub fn at_start(today: &str, memories: &[Memory], proposals: &[Proposal]) -> Self {
        let statuses: BTreeMap<i64, String> =
            proposals.iter().map(|p| (p.id, p.status.clone())).collect();
        Self {
            date: today.into(),
            memories: memories
                .iter()
                .map(|m| {
                    (
                        m.id,
                        KnownMemory {
                            summary: m.summary.clone(),
                            text: m.pinned.then(|| digest(&m.text)),
                        },
                    )
                })
                .collect(),
            proposal_results: statuses.clone(),
            proposals: statuses,
        }
    }

    /// The note to send before the next message, if anything the model
    /// believes is out of date, and what it knows once it has read it.
    pub fn note(
        &self,
        today: &str,
        memories: &[Memory],
        proposals: &[Proposal],
    ) -> (Option<String>, Known) {
        let mut next = self.clone();
        let mut changes = Vec::new();
        for m in memories {
            let now = digest(&m.text);
            match next.memories.get_mut(&m.id) {
                None => {
                    if m.pinned {
                        changes.push(format!(
                            "- New pinned memory {} ({}):\n{}",
                            m.id,
                            m.summary,
                            indent(&m.text)
                        ));
                    } else {
                        changes.push(format!("- New memory {}: {}", m.id, m.summary));
                    }
                    next.memories.insert(
                        m.id,
                        KnownMemory {
                            summary: m.summary.clone(),
                            text: m.pinned.then_some(now),
                        },
                    );
                }
                Some(k) => {
                    if k.summary != m.summary {
                        changes.push(format!("- Memory {} is now: {}", m.id, m.summary));
                        k.summary = m.summary.clone();
                    }
                    if m.pinned && k.text.as_deref() != Some(&now) {
                        changes.push(format!(
                            "- Pinned memory {} now reads:\n{}",
                            m.id,
                            indent(&m.text)
                        ));
                        k.text = Some(now);
                    } else if !m.pinned && k.text.as_ref().is_some_and(|t| *t != now) {
                        changes.push(format!(
                            "- Memory {} changed since you read it: read it again before relying on it.",
                            m.id
                        ));
                        k.text = None;
                    }
                }
            }
        }
        let gone: Vec<i64> = next
            .memories
            .keys()
            .filter(|id| !memories.iter().any(|m| m.id == **id))
            .copied()
            .collect();
        for id in gone {
            let k = next.memories.remove(&id).unwrap_or_default();
            changes.push(format!("- Memory {id} ({}) was deleted.", k.summary));
        }
        for p in proposals {
            let told = next.proposals.insert(p.id, p.status.clone());
            // A proposal it has never been told about is one its own turn
            // made, still pending as its call's result said.
            if told.as_deref().unwrap_or("pending") == p.status {
                continue;
            }
            let mut line = format!(
                "- Your proposal \"{}\": {}",
                p.summary,
                crate::proposals::meaning(&p.status)
            );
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
            changes.push(line);
        }

        let mut lines = Vec::new();
        if next.date != today {
            lines.push(format!("Today is now {today}."));
            next.date = today.into();
        }
        if !changes.is_empty() {
            lines.push("Changed since you last saw it:".into());
            lines.extend(changes);
        }
        let note = (!lines.is_empty()).then(|| format!("[System: {}]", lines.join("\n")));
        (note, next)
    }

    /// What the model's own reads and writes this turn taught it.
    pub fn learn(&mut self, seen: &[Seen]) {
        for s in seen {
            match s {
                Seen::Read { id, summary, text } => {
                    self.memories.insert(
                        *id,
                        KnownMemory {
                            summary: summary.clone(),
                            text: Some(text.clone()),
                        },
                    );
                }
                Seen::Wrote { id, summary, text } => {
                    let k = self.memories.entry(*id).or_default();
                    k.summary = summary.clone();
                    if text.is_some() {
                        k.text = text.clone();
                    }
                }
                Seen::Deleted { id } => {
                    self.memories.remove(id);
                }
            }
        }
    }
}

fn indent(text: &str) -> String {
    text.lines()
        .map(|l| format!("  {l}"))
        .collect::<Vec<_>>()
        .join("\n")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mem(id: i64, summary: &str, text: &str, pinned: bool) -> Memory {
        Memory {
            id,
            text: text.into(),
            summary: summary.into(),
            pinned,
            created_at: 0,
            updated_at: 0,
            deleted_at: None,
        }
    }

    fn proposal(id: i64, status: &str, note: Option<&str>) -> Proposal {
        Proposal {
            id,
            conversation_id: 1,
            turn_id: 1,
            call_id: "c".into(),
            summary: "Add rent".into(),
            status: status.into(),
            note: note.map(str::to_owned),
            record_id: None,
            created_at: 0,
            decided_at: None,
            view: serde_json::Value::Null,
        }
    }

    const DAY: &str = "Monday 2026-12-14";

    #[test]
    fn nothing_changed_means_no_note() {
        let ms = [mem(1, "Pay day", "25th", false), mem(2, "Me", "Ana", true)];
        let k = Known::at_start(DAY, &ms, &[]);
        let (note, next) = k.note(DAY, &ms, &[]);
        assert_eq!(note, None);
        assert_eq!(next, k);
    }

    #[test]
    fn a_new_day_is_one_line() {
        let k = Known::at_start(DAY, &[], &[]);
        let (note, next) = k.note("Tuesday 2026-12-15", &[], &[]);
        assert_eq!(
            note.as_deref(),
            Some("[System: Today is now Tuesday 2026-12-15.]")
        );
        assert_eq!(next.date, "Tuesday 2026-12-15");
        // Told once.
        assert_eq!(next.note("Tuesday 2026-12-15", &[], &[]).0, None);
    }

    #[test]
    fn says_only_what_changes_what_the_model_believes() {
        let before = [
            mem(1, "Pay day", "25th", false),
            mem(2, "Me", "Ana", true),
            mem(3, "Rent", "800", false),
            mem(4, "Gym", "Mondays", false),
            mem(5, "Old", "x", false),
        ];
        let mut k = Known::at_start(DAY, &before, &[]);
        // It read memory 3 in this conversation.
        k.learn(&[Seen::Read {
            id: 3,
            summary: "Rent".into(),
            text: digest("800"),
        }]);
        let after = [
            mem(1, "Pay day", "24th", false), // text only, never read: nothing
            mem(2, "Me", "Ana, 34", true),    // pinned: new text
            mem(3, "Rent", "850", false),     // read: tell it to read again
            mem(4, "Gym days", "Mondays", false), // summary
            mem(6, "Car", "Loan until 2028", false), // new
        ];
        let (note, next) = k.note(DAY, &after, &[]);
        assert_eq!(
            note.unwrap(),
            "[System: Changed since you last saw it:\n\
             - Pinned memory 2 now reads:\n  Ana, 34\n\
             - Memory 3 changed since you read it: read it again before relying on it.\n\
             - Memory 4 is now: Gym days\n\
             - New memory 6: Car\n\
             - Memory 5 (Old) was deleted.]"
        );
        assert_eq!(next.note(DAY, &after, &[]).0, None);
        assert_eq!(next.memories[&3].text, None);
    }

    #[test]
    fn its_own_writes_need_no_note() {
        let mut k = Known::at_start(DAY, &[], &[]);
        k.learn(&[
            Seen::Wrote {
                id: 7,
                summary: "Diet".into(),
                text: Some(digest("No sugar")),
            },
            Seen::Wrote {
                id: 8,
                summary: "Temp".into(),
                text: Some(digest("t")),
            },
            Seen::Deleted { id: 8 },
        ]);
        let now = [mem(7, "Diet", "No sugar", false)];
        assert_eq!(k.note(DAY, &now, &[]).0, None);
        // The user then edits it in the app.
        let edited = [mem(7, "Diet", "Less sugar", false)];
        assert!(
            k.note(DAY, &edited, &[])
                .0
                .unwrap()
                .contains("Memory 7 changed")
        );
    }

    #[test]
    fn a_newly_pinned_memory_comes_in_full_once() {
        let k = Known::at_start(DAY, &[mem(1, "Me", "Ana", false)], &[]);
        let (note, next) = k.note(DAY, &[mem(1, "Me", "Ana", true)], &[]);
        assert!(note.unwrap().contains("Pinned memory 1 now reads:\n  Ana"));
        // Unpinned again: it still has the text, and it hasn't changed.
        assert_eq!(next.note(DAY, &[mem(1, "Me", "Ana", false)], &[]).0, None);
    }

    #[test]
    fn decisions_on_proposals_are_told_once() {
        let k = Known::at_start(DAY, &[], &[]);
        // Made in this conversation: its result said pending.
        let (note, k) = k.note(DAY, &[], &[proposal(1, "pending", None)]);
        assert_eq!(note, None);
        let (note, k) = k.note(DAY, &[], &[proposal(1, "rejected", Some("wrong month"))]);
        assert_eq!(
            note.unwrap(),
            format!(
                "[System: Changed since you last saw it:\n- Your proposal \"Add rent\": {} Their note: wrong month]",
                crate::proposals::meaning("rejected")
            )
        );
        assert_eq!(
            k.note(DAY, &[], &[proposal(1, "rejected", Some("wrong month"))])
                .0,
            None
        );
    }

    #[test]
    fn stored_and_read_back() {
        let k = Known::at_start(
            DAY,
            &[mem(2, "Me", "Ana", true)],
            &[proposal(1, "applied", None)],
        );
        let json = serde_json::to_string(&k).unwrap();
        assert_eq!(serde_json::from_str::<Known>(&json).unwrap(), k);
    }
}
