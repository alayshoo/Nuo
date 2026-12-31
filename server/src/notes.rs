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
//!
//! The user's skills work the same way: the prompt lists each one's name
//! and description, so a new, renamed or redescribed skill gets a note, and
//! one whose instructions changed gets a note only if the model loaded it
//! in this conversation.
//!
//! An update of Nuo itself is the exception to the frozen prompt: a
//! conversation may go on for good, so when the instructions this server
//! has aren't those its prompt was rendered from, the prompt is rendered
//! again on its next turn (the cache is lost once per update), and a note
//! says so, and which of Nuo's own skills it loaded read differently now
//! ([`Known::updated`]).
//!
//! So is a computer's chat when the user takes a memory or a skill back from
//! the computers, or words out of one ([`Known::outdated`]): its prompt is
//! rendered as they are now, so it can't be asked for what was there.

use std::collections::{BTreeMap, BTreeSet};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::{memory::Memory, proposals::Proposal, user_skills::UserSkill};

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
    /// Each of the user's skills as the model last saw it. Missing from
    /// conversations frozen before there were user skills: those are told
    /// about every skill once.
    #[serde(default)]
    pub skills: BTreeMap<i64, KnownSkill>,
    /// Proposals made before conversations were frozen: their call's result
    /// is shown with this status, the one it had when the conversation was
    /// frozen (earlier, it was shown as it stood at each turn). Results of
    /// later proposals are replayed as stored.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub proposal_results: BTreeMap<i64, String>,
    /// The newest note in Nuo's task list it has seen (see `tasks`): the
    /// user's changes after it are told in a note. The main chat's only.
    #[serde(default, skip_serializing_if = "is_zero")]
    pub task_note: i64,
    /// A digest of the instructions its system prompt was rendered from
    /// (`Agent::instructions_digest`). None in conversations from before it
    /// was kept: their prompt is rendered again.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub instructions: Option<String>,
    /// A digest of each of Nuo's own skills as the last server to have it
    /// had it: those the conversation loaded have been read, or told to have
    /// changed, up to this.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub own_skills: BTreeMap<String, String>,
    /// It changed or deleted, itself, something the system prompt may show as
    /// it was: the prompt is out of date without anything to tell it.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub stale: bool,
}

fn is_zero(n: &i64) -> bool {
    *n == 0
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct KnownMemory {
    pub summary: String,
    /// A digest of the text the model has seen: in the prompt if pinned, or
    /// read or written in the conversation. None: only the summary.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct KnownSkill {
    pub name: String,
    pub description: String,
    /// A digest of the instructions, once it has loaded or written them in
    /// the conversation. None: only the name and description.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub instructions: Option<String>,
}

/// What the model learned about a memory or a skill through its own tool
/// calls.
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
    /// It loaded one of the user's skills.
    SkillLoaded {
        id: i64,
        name: String,
        description: String,
        instructions: String,
    },
    /// It created or changed a skill; `instructions` when it sent them.
    SkillWrote {
        id: i64,
        name: String,
        description: String,
        instructions: Option<String>,
    },
    SkillDeleted {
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
    pub fn at_start(
        today: &str,
        memories: &[Memory],
        skills: &[UserSkill],
        proposals: &[Proposal],
    ) -> Self {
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
            skills: skills
                .iter()
                .map(|s| {
                    (
                        s.id,
                        KnownSkill {
                            name: s.name.clone(),
                            description: s.description.clone(),
                            instructions: None,
                        },
                    )
                })
                .collect(),
            proposal_results: statuses.clone(),
            proposals: statuses,
            task_note: 0,
            instructions: None,
            own_skills: BTreeMap::new(),
            stale: false,
        }
    }

    /// Bring it up to this server's `instructions` (their digest) and own
    /// `skills` (name and instructions): the note telling the model what an
    /// update changed under it, if anything. The caller renders the system
    /// prompt again when `instructions` changed.
    pub fn updated(
        &mut self,
        instructions: &str,
        skills: &[(String, String)],
        loaded: &BTreeSet<String>,
    ) -> Option<String> {
        let mut lines = Vec::new();
        if self.instructions.as_deref() != Some(instructions) {
            lines.push(
                "Your instructions (the system prompt) were updated. Follow them as they read \
                 now, even where you did things differently earlier in this conversation."
                    .to_string(),
            );
            self.instructions = Some(instructions.into());
        }
        let now: BTreeMap<String, String> = skills
            .iter()
            .map(|(name, text)| (name.clone(), digest(text)))
            .collect();
        for (name, d) in &now {
            if loaded.contains(name) && self.own_skills.get(name) != Some(d) {
                lines.push(format!(
                    "Skill {name} was updated since you loaded it: load it again before working in its area."
                ));
            }
        }
        // One this server doesn't have keeps its digest, for when it is back.
        self.own_skills.extend(now);
        (!lines.is_empty()).then(|| format!("[System: {}]", lines.join("\n")))
    }

    /// Whether its prompt may say what these no longer do: a memory or a
    /// skill that isn't among them, or that reads differently now.
    pub fn outdated(&self, memories: &[Memory], skills: &[UserSkill]) -> bool {
        self.stale
            || self.memories.iter().any(|(id, k)| {
                memories.iter().find(|m| m.id == *id).is_none_or(|m| {
                    k.summary != m.summary || k.text.as_ref().is_some_and(|t| *t != digest(&m.text))
                })
            })
            || self.skills.iter().any(|(id, k)| {
                skills
                    .iter()
                    .find(|s| s.id == *id)
                    .is_none_or(|s| k.name != s.name || k.description != s.description)
            })
    }

    /// The note to send before the next message, if anything the model
    /// believes is out of date, and what it knows once it has read it.
    pub fn note(
        &self,
        today: &str,
        memories: &[Memory],
        skills: &[UserSkill],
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
        // Deleted, or no longer this chat's to have, which it isn't told.
        let gone: Vec<i64> = next
            .memories
            .keys()
            .filter(|id| !memories.iter().any(|m| m.id == **id))
            .copied()
            .collect();
        for id in gone {
            let k = next.memories.remove(&id).unwrap_or_default();
            changes.push(format!(
                "- Memory {id} ({}) is gone: don't rely on it.",
                k.summary
            ));
        }
        // Deletions first: a skill deleted and made again under its name
        // is told as gone, then new.
        let gone: Vec<i64> = next
            .skills
            .keys()
            .filter(|id| !skills.iter().any(|s| s.id == **id))
            .copied()
            .collect();
        for id in gone {
            let k = next.skills.remove(&id).unwrap_or_default();
            changes.push(format!("- Skill {} is gone: don't follow it.", k.name));
        }
        for s in skills {
            match next.skills.get_mut(&s.id) {
                None => {
                    changes.push(format!("- New skill {}: {}", s.name, s.description));
                    next.skills.insert(
                        s.id,
                        KnownSkill {
                            name: s.name.clone(),
                            description: s.description.clone(),
                            instructions: None,
                        },
                    );
                }
                Some(k) => {
                    if k.name != s.name {
                        changes.push(format!(
                            "- Skill {} is now {}: {}",
                            k.name, s.name, s.description
                        ));
                    } else if k.description != s.description {
                        changes.push(format!("- Skill {} is now: {}", s.name, s.description));
                    }
                    k.name = s.name.clone();
                    k.description = s.description.clone();
                    if k.instructions
                        .as_ref()
                        .is_some_and(|t| *t != digest(&s.instructions))
                    {
                        changes.push(format!(
                            "- Skill {} changed since you loaded it: load it again before following it.",
                            s.name
                        ));
                        k.instructions = None;
                    }
                }
            }
        }
        for p in proposals {
            let told = next.proposals.insert(p.id, p.status.clone());
            // A proposal it has never been told about is one its own turn
            // made, still pending as its call's result said.
            if told.as_deref().unwrap_or("pending") == p.status {
                continue;
            }
            changes.push(format!(
                "- Your proposal {} \"{}\": {}",
                p.id,
                p.summary,
                crate::proposals::standing(p)
            ));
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
                    self.stale |= self.memories.contains_key(id);
                    let k = self.memories.entry(*id).or_default();
                    k.summary = summary.clone();
                    if text.is_some() {
                        k.text = text.clone();
                    }
                }
                Seen::Deleted { id } => {
                    self.stale |= self.memories.remove(id).is_some();
                }
                Seen::SkillLoaded {
                    id,
                    name,
                    description,
                    instructions,
                } => {
                    self.skills.insert(
                        *id,
                        KnownSkill {
                            name: name.clone(),
                            description: description.clone(),
                            instructions: Some(instructions.clone()),
                        },
                    );
                }
                Seen::SkillWrote {
                    id,
                    name,
                    description,
                    instructions,
                } => {
                    self.stale |= self.skills.contains_key(id);
                    let k = self.skills.entry(*id).or_default();
                    k.name = name.clone();
                    k.description = description.clone();
                    if instructions.is_some() {
                        k.instructions = instructions.clone();
                    }
                }
                Seen::SkillDeleted { id } => {
                    self.stale |= self.skills.remove(id).is_some();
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

    #[test]
    fn an_update_is_told_once_and_only_for_loaded_skills() {
        let skills = |finance: &str, web: &str| {
            vec![
                ("finance".to_string(), finance.to_string()),
                ("web".to_string(), web.to_string()),
            ]
        };
        let loaded = BTreeSet::from(["finance".to_string()]);
        // From before digests were kept: what it saw is unknown, so all is told.
        let mut k: Known = serde_json::from_str(r#"{"date": "Monday 2026-12-14"}"#).unwrap();
        let note = k.updated("a", &skills("1", "1"), &loaded).unwrap();
        assert!(note.contains("instructions (the system prompt) were updated"));
        assert!(note.contains("Skill finance was updated"));
        assert!(!note.contains("web"), "{note}");
        let mut k: Known = serde_json::from_str(&serde_json::to_string(&k).unwrap()).unwrap();
        assert_eq!(k.updated("a", &skills("1", "1"), &loaded), None);
        // A skill it never loaded is read as it is when loaded.
        assert_eq!(k.updated("a", &skills("1", "2"), &loaded), None);
        assert_eq!(
            k.updated("a", &skills("2", "2"), &loaded).unwrap(),
            "[System: Skill finance was updated since you loaded it: load it again before working in its area.]"
        );
        // Gone for a while and back as it was: nothing to tell.
        assert_eq!(k.updated("a", &[], &loaded), None);
        assert_eq!(k.updated("a", &skills("2", "2"), &loaded), None);
        let note = k.updated("b", &skills("2", "2"), &loaded).unwrap();
        assert!(!note.contains("Skill"), "{note}");
        assert_eq!(k.updated("b", &skills("2", "2"), &loaded), None);
    }

    fn mem(id: i64, summary: &str, text: &str, pinned: bool) -> Memory {
        Memory {
            computers: false,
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
            domain: "finance".into(),
            conversation_id: 1,
            turn_id: 1,
            call_id: "c".into(),
            summary: "Add rent".into(),
            status: status.into(),
            auto: false,
            note: note.map(str::to_owned),
            record_id: None,
            created_at: 0,
            decided_at: None,
            replaces: vec![],
            view: serde_json::Value::Null,
        }
    }

    fn skill(id: i64, name: &str, description: &str, instructions: &str) -> UserSkill {
        UserSkill {
            computers: false,
            id,
            name: name.into(),
            description: description.into(),
            instructions: instructions.into(),
            created_at: 0,
            updated_at: 0,
            deleted_at: None,
        }
    }

    const DAY: &str = "Monday 2026-12-14";

    #[test]
    fn nothing_changed_means_no_note() {
        let ms = [mem(1, "Pay day", "25th", false), mem(2, "Me", "Ana", true)];
        let k = Known::at_start(DAY, &ms, &[], &[]);
        let (note, next) = k.note(DAY, &ms, &[], &[]);
        assert_eq!(note, None);
        assert_eq!(next, k);
    }

    #[test]
    fn a_new_day_is_one_line() {
        let k = Known::at_start(DAY, &[], &[], &[]);
        let (note, next) = k.note("Tuesday 2026-12-15", &[], &[], &[]);
        assert_eq!(
            note.as_deref(),
            Some("[System: Today is now Tuesday 2026-12-15.]")
        );
        assert_eq!(next.date, "Tuesday 2026-12-15");
        // Told once.
        assert_eq!(next.note("Tuesday 2026-12-15", &[], &[], &[]).0, None);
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
        let mut k = Known::at_start(DAY, &before, &[], &[]);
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
        let (note, next) = k.note(DAY, &after, &[], &[]);
        assert_eq!(
            note.unwrap(),
            "[System: Changed since you last saw it:\n\
             - Pinned memory 2 now reads:\n  Ana, 34\n\
             - Memory 3 changed since you read it: read it again before relying on it.\n\
             - Memory 4 is now: Gym days\n\
             - New memory 6: Car\n\
             - Memory 5 (Old) is gone: don't rely on it.]"
        );
        assert_eq!(next.note(DAY, &after, &[], &[]).0, None);
        assert_eq!(next.memories[&3].text, None);
    }

    #[test]
    fn its_own_writes_need_no_note() {
        let mut k = Known::at_start(DAY, &[], &[], &[]);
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
        assert_eq!(k.note(DAY, &now, &[], &[]).0, None);
        // The user then edits it in the app.
        let edited = [mem(7, "Diet", "Less sugar", false)];
        assert!(
            k.note(DAY, &edited, &[], &[])
                .0
                .unwrap()
                .contains("Memory 7 changed")
        );
    }

    #[test]
    fn a_newly_pinned_memory_comes_in_full_once() {
        let k = Known::at_start(DAY, &[mem(1, "Me", "Ana", false)], &[], &[]);
        let (note, next) = k.note(DAY, &[mem(1, "Me", "Ana", true)], &[], &[]);
        assert!(note.unwrap().contains("Pinned memory 1 now reads:\n  Ana"));
        // Unpinned again: it still has the text, and it hasn't changed.
        assert_eq!(
            next.note(DAY, &[mem(1, "Me", "Ana", false)], &[], &[]).0,
            None
        );
    }

    #[test]
    fn decisions_on_proposals_are_told_once() {
        let k = Known::at_start(DAY, &[], &[], &[]);
        // Made in this conversation: its result said pending.
        let (note, k) = k.note(DAY, &[], &[], &[proposal(1, "pending", None)]);
        assert_eq!(note, None);
        let (note, k) = k.note(
            DAY,
            &[],
            &[],
            &[proposal(1, "rejected", Some("wrong month"))],
        );
        assert_eq!(
            note.unwrap(),
            format!(
                "[System: Changed since you last saw it:\n- Your proposal 1 \"Add rent\": {} Their note: wrong month]",
                crate::proposals::meaning("rejected", false)
            )
        );
        assert_eq!(
            k.note(
                DAY,
                &[],
                &[],
                &[proposal(1, "rejected", Some("wrong month"))]
            )
            .0,
            None
        );
    }

    #[test]
    fn stored_and_read_back() {
        let k = Known::at_start(
            DAY,
            &[mem(2, "Me", "Ana", true)],
            &[skill(3, "review", "Use when reviewing.", "Steps")],
            &[proposal(1, "applied", None)],
        );
        let json = serde_json::to_string(&k).unwrap();
        assert_eq!(serde_json::from_str::<Known>(&json).unwrap(), k);
    }

    #[test]
    fn skills_are_told_by_name_and_reloaded_only_if_loaded() {
        let before = [
            skill(1, "review", "Use when reviewing the month.", "A"),
            skill(2, "payslip", "Use when a payslip arrives.", "B"),
            skill(3, "trips", "Use when planning a trip.", "C"),
            skill(4, "old", "Use never.", "D"),
        ];
        let mut k = Known::at_start(DAY, &[], &before, &[]);
        k.learn(&[Seen::SkillLoaded {
            id: 2,
            name: "payslip".into(),
            description: "Use when a payslip arrives.".into(),
            instructions: digest("B"),
        }]);
        let after = [
            skill(1, "review", "Use when reviewing the month.", "A2"), // never loaded: nothing
            skill(2, "payslip", "Use when a payslip arrives.", "B2"),  // loaded: reload
            skill(3, "holidays", "Use when planning a trip.", "C"),    // renamed
            skill(5, "gym", "Use when logging a workout.", "E"),       // new
        ];
        let (note, next) = k.note(DAY, &[], &after, &[]);
        assert_eq!(
            note.unwrap(),
            "[System: Changed since you last saw it:\n\
             - Skill old is gone: don't follow it.\n\
             - Skill payslip changed since you loaded it: load it again before following it.\n\
             - Skill trips is now holidays: Use when planning a trip.\n\
             - New skill gym: Use when logging a workout.]"
        );
        assert_eq!(next.note(DAY, &[], &after, &[]).0, None);
    }

    #[test]
    fn its_own_skill_writes_need_no_note() {
        let mut k = Known::at_start(DAY, &[], &[], &[]);
        k.learn(&[Seen::SkillWrote {
            id: 1,
            name: "review".into(),
            description: "Use when reviewing.".into(),
            instructions: Some(digest("Steps")),
        }]);
        let now = [skill(1, "review", "Use when reviewing.", "Steps")];
        assert_eq!(k.note(DAY, &[], &now, &[]).0, None);
        let edited = [skill(1, "review", "Use when reviewing.", "New steps")];
        assert!(
            k.note(DAY, &[], &edited, &[])
                .0
                .unwrap()
                .contains("Skill review changed since you loaded it")
        );
    }

    #[test]
    fn a_conversation_frozen_before_skills_hears_of_them_once() {
        let mut k = Known::at_start(DAY, &[], &[], &[]);
        let json = serde_json::to_string(&k)
            .unwrap()
            .replace(",\"skills\":{}", "");
        assert!(!json.contains("skills"));
        k = serde_json::from_str(&json).unwrap();
        let now = [skill(1, "review", "Use when reviewing.", "Steps")];
        let (note, k) = k.note(DAY, &[], &now, &[]);
        assert!(note.unwrap().contains("New skill review"));
        assert_eq!(k.note(DAY, &[], &now, &[]).0, None);
    }

    #[test]
    fn a_skill_made_again_under_its_name_is_told_last_as_new() {
        let k = Known::at_start(
            DAY,
            &[],
            &[skill(1, "review", "Use when reviewing.", "A")],
            &[],
        );
        let now = [skill(2, "review", "Use when reviewing.", "B")];
        assert_eq!(
            k.note(DAY, &[], &now, &[]).0.unwrap(),
            "[System: Changed since you last saw it:\n\
             - Skill review is gone: don't follow it.\n\
             - New skill review: Use when reviewing.]"
        );
    }

    #[test]
    fn a_prompt_is_outdated_by_what_was_taken_out_of_it() {
        let m = |text: &str, pinned| mem(1, "Door", text, pinned);
        let known = Known::at_start("Monday", &[m("The code is 4471.", true)], &[], &[]);
        assert!(!known.outdated(&[m("The code is 4471.", true)], &[]));
        assert!(known.outdated(&[m("There is a code.", true)], &[]));
        assert!(known.outdated(&[], &[]));
        // Rewritten or deleted by itself, too, though it knows; not one it made.
        let wrote = |id| Seen::Wrote {
            id,
            summary: "Door".into(),
            text: Some(digest("There is a code.")),
        };
        let now = [m("There is a code.", true)];
        let mut told = known.clone();
        told.learn(&[wrote(1)]);
        assert!(told.outdated(&now, &[]));
        let mut told = known.clone();
        told.learn(&[Seen::Deleted { id: 1 }]);
        assert!(told.outdated(&[], &[]));
        let mut new = Known::default();
        new.learn(&[wrote(1)]);
        assert!(!new.outdated(&now, &[]));
        // One it only knows by its summary isn't in the prompt in full.
        let known = Known::at_start("Monday", &[m("The code is 4471.", false)], &[], &[]);
        assert!(!known.outdated(&[m("There is a code.", false)], &[]));
    }
}
