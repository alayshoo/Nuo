//! Compaction: the start of a long conversation, summarized.
//!
//! Every turn sends the whole conversation again, so a long one costs more
//! on each turn and models recall its middle less well. Once a turn ends
//! with the conversation at the user's threshold (in tokens, set in the
//! app), its earlier messages are folded into a checkpoint, and later turns
//! send the checkpoint in their place. The messages stay stored: the app
//! shows them all, search finds them, and `read_conversation` reads them.
//!
//! What the model sees after a compaction, in order:
//!
//! 1. The system prompt, rendered again: a conversation's is otherwise
//!    frozen (until an update changes its instructions, see `notes`), so
//!    this is how today's date and the current lists of memories and skills
//!    get into it. A compaction resets most of what is
//!    sent anyway, so this costs the cache little; the new prompt is then
//!    frozen again.
//! 2. The checkpoint, before the first message kept:
//!    - a summary under fixed headings, written by a model ([`plan`] gives
//!      it the messages to fold in, and the previous summary to update);
//!    - the conversation's files, from the database;
//!    - the status of the proposals made in it;
//!    - the skills loaded, Nuo's own word for word, and the memories read
//!      and the user's skills loaded, word for word as they read now, most
//!      recently used first while they fit in a budget; the rest by name,
//!      to read or load again (they are stored, so nothing is lost).
//! 3. The last turns, word for word: at least the last, up to
//!    [`MIN_TAIL_TURNS`] while they fit in half the threshold, more while
//!    they fit in a quarter. The cut is always before a user message, so a
//!    tool call is never parted from its result.
//!
//! What the model knows (`notes::Known`) becomes what the new prompt and
//! the checkpoint told it, so the notes of later turns say what changed
//! since.
//!
//! The user can also [`reset`] the main chat: as a compaction, but with
//! nothing in the messages' place. The next turn is then sent what a new
//! conversation's first one is, while the app still shows every message.

use std::collections::HashMap;

use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;

use crate::{
    agent::tools::Kind,
    gateway::Message,
    memory::Memory,
    notes::{KnownMemory, KnownSkill, digest},
    user_skills::UserSkill,
};

pub const MIGRATION: &str = "
CREATE TABLE compactions (
    id INTEGER PRIMARY KEY,
    conversation_id INTEGER NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    -- The last message it summarizes; later turns send the messages after it.
    through_message_id INTEGER NOT NULL,
    -- The model's summary, which the next compaction updates.
    summary TEXT NOT NULL,
    -- What the model is sent in place of the messages: the summary and the rest.
    checkpoint TEXT NOT NULL,
    model TEXT NOT NULL,
    prompt_tokens INTEGER NOT NULL,
    completion_tokens INTEGER NOT NULL,
    cost_usd REAL NOT NULL,
    created_at INTEGER NOT NULL
);
CREATE INDEX compactions_conversation ON compactions(conversation_id, id);
";

/// A reset is stored as a compaction with no summary and no checkpoint.
pub const RESET_MIGRATION: &str =
    "ALTER TABLE compactions ADD COLUMN reset INTEGER NOT NULL DEFAULT 0";

/// Turns kept word for word if they fit in half the threshold.
pub const MIN_TAIL_TURNS: usize = 3;
/// A rough count, for sizes no provider has reported: about four
/// characters to a token in English, fewer in most other languages, so
/// this errs towards keeping less.
const CHARS_PER_TOKEN: u64 = 4;
/// What the summarizer reads of each message: a long one is cut in the
/// middle. Tool results are cut harder, as the answer that used them says
/// what mattered.
const MESSAGE_CHARS: usize = 6_000;
const TOOL_RESULT_CHARS: usize = 1_500;
const TOOL_ARGUMENTS_CHARS: usize = 500;
/// At most this much transcript in one summary request (about 100K
/// tokens, which cheap models take): past it, the oldest messages after
/// the first part are left out.
const TRANSCRIPT_CHARS: usize = 400_000;

/// The latest compaction of a conversation; its texts are empty if it was
/// reset since.
#[derive(Debug, Clone, PartialEq)]
pub struct Checkpoint {
    pub through_message_id: i64,
    pub summary: String,
    pub checkpoint: String,
}

pub fn latest(conn: &Connection, conversation_id: i64) -> rusqlite::Result<Option<Checkpoint>> {
    conn.query_row(
        "SELECT through_message_id, summary, checkpoint FROM compactions
         WHERE conversation_id = ?1 ORDER BY id DESC LIMIT 1",
        [conversation_id],
        |r| {
            Ok(Checkpoint {
                through_message_id: r.get(0)?,
                summary: r.get(1)?,
                checkpoint: r.get(2)?,
            })
        },
    )
    .optional()
}

/// A compaction, for the app.
#[derive(Debug, Serialize)]
pub struct Compaction {
    pub id: i64,
    /// Messages up to this one were summarized: the model no longer sees
    /// them (the app shows a divider after it).
    pub through_message_id: i64,
    pub summary: String,
    pub model: String,
    pub cost_usd: f64,
    pub created_at: i64,
}

/// A conversation's compactions, oldest first.
pub fn of_conversation(
    conn: &Connection,
    conversation_id: i64,
) -> rusqlite::Result<Vec<Compaction>> {
    conn.prepare(
        "SELECT id, through_message_id, summary, model, cost_usd, created_at FROM compactions
         WHERE conversation_id = ?1 AND NOT reset ORDER BY id",
    )?
    .query_map([conversation_id], |r| {
        Ok(Compaction {
            id: r.get(0)?,
            through_message_id: r.get(1)?,
            summary: r.get(2)?,
            model: r.get(3)?,
            cost_usd: r.get(4)?,
            created_at: r.get(5)?,
        })
    })?
    .collect()
}

/// A time the user reset a conversation, for the app.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Reset {
    /// Numbered with the compactions: one with a lower id came before it.
    pub id: i64,
    /// The model no longer sees this turn or those before it (the app shows
    /// a divider after it).
    pub after_turn_id: i64,
    pub created_at: i64,
}

/// A conversation's resets, oldest first.
pub fn resets(conn: &Connection, conversation_id: i64) -> rusqlite::Result<Vec<Reset>> {
    conn.prepare(
        "SELECT r.id, m.turn_id, r.created_at
         FROM compactions r JOIN messages m ON m.id = r.through_message_id
         WHERE r.conversation_id = ?1 AND r.reset ORDER BY r.id",
    )?
    .query_map([conversation_id], |r| {
        Ok(Reset {
            id: r.get(0)?,
            after_turn_id: r.get(1)?,
            created_at: r.get(2)?,
        })
    })?
    .collect()
}

/// The last turn before the conversation's latest reset; 0 if it never was.
/// Nothing from that turn or earlier ones reaches the model.
pub fn reset_turn(conn: &Connection, conversation_id: i64) -> rusqlite::Result<i64> {
    Ok(resets(conn, conversation_id)?
        .last()
        .map_or(0, |r| r.after_turn_id))
}

/// Have the model start over in a conversation, as if it were new: the
/// messages so far, with their files, proposals and loaded skills, are no
/// longer sent to it, and its next turn renders a new system prompt. All of
/// it stays stored, and shown. None if there is nothing since the last reset.
pub fn reset(conn: &Connection, conversation_id: i64) -> rusqlite::Result<Option<Reset>> {
    let tx = conn.unchecked_transaction()?;
    let through = latest(&tx, conversation_id)?.map_or(0, |c| c.through_message_id);
    let last: Option<i64> = tx.query_row(
        "SELECT MAX(id) FROM messages WHERE conversation_id = ?1 AND id > ?2",
        [conversation_id, through],
        |r| r.get(0),
    )?;
    let Some(last) = last else {
        return Ok(None);
    };
    tx.execute(
        "INSERT INTO compactions (conversation_id, through_message_id, summary, checkpoint, model,
                                  prompt_tokens, completion_tokens, cost_usd, created_at, reset)
         VALUES (?1, ?2, '', '', '', 0, 0, 0, ?3, 1)",
        params![conversation_id, last, chrono::Utc::now().timestamp_millis()],
    )?;
    tx.execute(
        "DELETE FROM conversation_skills WHERE conversation_id = ?1",
        [conversation_id],
    )?;
    tx.execute(
        "UPDATE conversations SET system_prompt = NULL, known = NULL WHERE id = ?1",
        [conversation_id],
    )?;
    let reset = resets(&tx, conversation_id)?.pop();
    tx.commit()?;
    Ok(reset)
}

/// What a compaction folds in, for the summarizer.
#[derive(Debug, Clone, PartialEq)]
pub struct Plan {
    pub conversation_id: i64,
    /// The summary to update; None for the first compaction.
    pub previous_summary: Option<String>,
    /// The last message the previous compaction summarized; 0 for none.
    pub previous_through: i64,
    /// The messages to fold in, written out for the summarizer.
    pub transcript: String,
    /// The last of them: later turns start after it.
    pub through_message_id: i64,
}

/// What to fold in, now that the conversation is `threshold` tokens long;
/// None when there is nothing to fold (its turns since the last compaction
/// all have to be kept).
pub fn plan(
    conn: &Connection,
    conversation_id: i64,
    threshold: u64,
    zone: crate::clock::Zone,
) -> rusqlite::Result<Option<Plan>> {
    let previous = latest(conn, conversation_id)?;
    let previous_through = previous.as_ref().map_or(0, |c| c.through_message_id);
    let messages = crate::chat::history_from(conn, conversation_id, previous_through)?;
    let sizes: Vec<(bool, u64)> = messages
        .iter()
        .map(|(_, m)| (m.role == "user", tokens(m)))
        .collect();
    let Some(cut) = cut(&sizes, threshold) else {
        return Ok(None);
    };
    let times: HashMap<i64, i64> = conn
        .prepare("SELECT id, created_at FROM messages WHERE conversation_id = ?1 AND id > ?2")?
        .query_map(params![conversation_id, previous_through], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })?
        .collect::<Result<_, _>>()?;
    let folded = &messages[..cut];
    Ok(Some(Plan {
        conversation_id,
        // A reset left none.
        previous_summary: previous.map(|c| c.summary).filter(|s| !s.is_empty()),
        previous_through,
        transcript: transcript(folded, &times, zone),
        through_message_id: folded.last().map_or(previous_through, |(id, _)| *id),
    }))
}

/// A message's size in tokens, roughly.
fn tokens(m: &Message) -> u64 {
    let chars = m.content.as_deref().map_or(0, str::len)
        + m.tool_calls.as_ref().map_or(0, |calls| {
            calls
                .iter()
                .map(|c| c.function.name.len() + c.function.arguments.len())
                .sum()
        });
    chars as u64 / CHARS_PER_TOKEN + 4
}

/// Where the kept turns start, given each message's (is a user message,
/// tokens): at least the last turn, up to [`MIN_TAIL_TURNS`] while they fit
/// in half the threshold, more while they fit in a quarter. None if that
/// keeps everything.
pub fn cut(sizes: &[(bool, u64)], threshold: u64) -> Option<usize> {
    let starts: Vec<usize> = (0..sizes.len()).filter(|&i| sizes[i].0).collect();
    let mut start = *starts.last()?;
    let size_from = |i: usize| sizes[i..].iter().map(|(_, t)| t).sum::<u64>();
    for (turns, &earlier) in starts.iter().rev().enumerate().skip(1) {
        let size = size_from(earlier);
        if size <= threshold / 4 || (turns < MIN_TAIL_TURNS && size <= threshold / 2) {
            start = earlier;
        } else {
            break;
        }
    }
    (start > 0).then_some(start)
}

/// The messages to fold in, as the summarizer reads them.
fn transcript(
    messages: &[(i64, Message)],
    times: &HashMap<i64, i64>,
    zone: crate::clock::Zone,
) -> String {
    let mut out = String::new();
    for (id, m) in messages {
        let text = m.content.as_deref().unwrap_or("").trim();
        match m.role.as_str() {
            "user" => {
                let when = times
                    .get(id)
                    .map(|t| format!(" ({})", zone.show(*t)))
                    .unwrap_or_default();
                out.push_str(&format!(
                    "USER{when}:\n{}\n\n",
                    shorten(text, MESSAGE_CHARS)
                ));
            }
            "assistant" => {
                if !text.is_empty() {
                    out.push_str(&format!("NUO:\n{}\n\n", shorten(text, MESSAGE_CHARS)));
                }
                for c in m.tool_calls.iter().flatten() {
                    out.push_str(&format!(
                        "NUO CALLED {}: {}\n\n",
                        c.function.name,
                        shorten(&c.function.arguments, TOOL_ARGUMENTS_CHARS)
                    ));
                }
            }
            _ => out.push_str(&format!(
                "RESULT:\n{}\n\n",
                shorten(text, TOOL_RESULT_CHARS)
            )),
        }
    }
    if out.len() > TRANSCRIPT_CHARS {
        let head = floor(&out, TRANSCRIPT_CHARS / 8);
        let tail = ceil(&out, out.len() - (TRANSCRIPT_CHARS - head.len()));
        out = format!(
            "{head}\n[… messages left out: too long to summarize at once …]\n\n{}",
            &out[tail..]
        );
    }
    out
}

/// `text`, its middle cut out if longer than `max` bytes.
fn shorten(text: &str, max: usize) -> String {
    if text.len() <= max {
        return text.to_string();
    }
    let head = floor(text, max * 2 / 3);
    let tail = ceil(text, text.len() - max / 3);
    format!("{head} […] {}", &text[tail..])
}

/// The longest start of `text` at most `max` bytes, on a character boundary.
fn floor(text: &str, max: usize) -> &str {
    let mut i = max.min(text.len());
    while !text.is_char_boundary(i) {
        i -= 1;
    }
    &text[..i]
}

/// The first character boundary at or after `i`.
fn ceil(text: &str, mut i: usize) -> usize {
    while i < text.len() && !text.is_char_boundary(i) {
        i += 1;
    }
    i
}

/// What a finished summary is stored with.
#[derive(Debug, Clone)]
pub struct Summary {
    pub text: String,
    pub model: String,
    pub prompt_tokens: u64,
    pub completion_tokens: u64,
    pub cost_usd: f64,
}

/// Renders a system prompt from these memories and user's skills, for this
/// kind of conversation.
pub type Render<'a> = dyn Fn(&[Memory], &[UserSkill], Kind) -> String + 'a;

/// What [`finish`] needs besides the summary.
#[derive(Clone)]
pub struct Context<'a> {
    /// Today, as the system prompt writes it.
    pub today: &'a str,
    /// The user's time zone, which the files' times are shown in.
    pub zone: crate::clock::Zone,
    /// Nuo's own skills, by name, with their instructions as `load_skill`
    /// gives them: those the conversation loaded are kept word for word.
    pub skills: &'a [(String, String)],
    /// Characters of memories and the user's skills kept word for word.
    pub keep_chars: usize,
    /// The system prompt rendered now, from today's memories and user's
    /// skills, for its kind of conversation: it replaces the
    /// conversation's, so the instructions and lists in it are current.
    pub render: &'a Render<'a>,
}

/// Store the compaction `plan` was for, with its `summary`, and what the
/// model knows after it; false (nothing stored) if the conversation
/// changed since the plan was made: it was compacted already, or deleted.
pub fn finish(
    conn: &Connection,
    plan: &Plan,
    summary: &Summary,
    cx: &Context<'_>,
) -> rusqlite::Result<bool> {
    let tx = conn.unchecked_transaction()?;
    let id = plan.conversation_id;
    let still = latest(&tx, id)?.map_or(0, |c| c.through_message_id) == plan.previous_through
        && crate::chat::exists(&tx, id)?;
    if !still {
        return Ok(false);
    }
    let kind = crate::chat::kind(&tx, id)?;
    let memories = crate::memory::list_in(&tx, kind.reach())?;
    let user_skills = crate::user_skills::list_in(&tx, kind.reach())?;
    let proposals = crate::proposals::since_reset(&tx, id)?;
    let known = crate::chat::frozen(&tx, id)?
        .map(|(_, k)| k)
        .unwrap_or_default();
    let loaded = crate::chat::loaded_skills(&tx, id)?;
    let uses = uses(&tx, id)?;
    let in_tail = |u: &Use| uses.get(u).is_some_and(|at| *at > plan.through_message_id);

    // Memories it read and user's skills it loaded that still read as it
    // saw them, most recently used first, word for word while they fit.
    // Pinned memories are written out in full anyway.
    let mut candidates: Vec<(i64, Use, usize, Kept)> = Vec::new();
    for m in &memories {
        let seen = known.memories.get(&m.id).and_then(|k| k.text.as_deref());
        let u = Use::Memory(m.id);
        if !m.pinned && seen == Some(digest(&m.text).as_str()) && !in_tail(&u) {
            let at = uses.get(&u).copied().unwrap_or(0);
            candidates.push((at, u, m.text.len(), Kept::Memory(m)));
        }
    }
    for s in &user_skills {
        let seen = known
            .skills
            .get(&s.id)
            .and_then(|k| k.instructions.as_deref());
        let u = Use::Skill(s.name.clone());
        if seen == Some(digest(&s.instructions).as_str()) && !in_tail(&u) {
            let at = uses.get(&u).copied().unwrap_or(0);
            candidates.push((at, u, s.instructions.len(), Kept::Skill(s)));
        }
    }
    candidates.sort_by_key(|c| std::cmp::Reverse(c.0));
    let mut used = 0;
    let (mut kept, mut dropped) = (Vec::new(), Vec::new());
    for (_, _, size, k) in candidates {
        if used + size <= cx.keep_chars {
            used += size;
            kept.push(k);
        } else {
            dropped.push(k);
        }
    }

    let mut text = format!(
        "[System: The start of this conversation was summarized to keep it short. This \
         summary replaces those messages for you; the user still sees them all.{} Notes in the \
         messages after this one are older than this summary.]\n\n{}",
        // Other conversations, and so that tool, aren't in a computer's chat.
        match kind {
            Kind::Computer => String::new(),
            _ => format!(
                " To read them word for word, use read_conversation with conversation_id {id} \
                 (they end at message {}).",
                plan.through_message_id
            ),
        },
        summary.text.trim()
    );
    let files = files(&tx, id, cx.zone)?;
    if !files.is_empty() {
        text.push_str(
            // A computer's chat has no Python.
            match kind {
                Kind::Computer => "\n\n## Files in this conversation\nOpen one with read_file.\n",
                _ => {
                    "\n\n## Files in this conversation\nPython finds them in /work/data; open one \
                     with read_file.\n"
                }
            },
        );
        for f in &files {
            text.push_str(&format!("- {f}\n"));
        }
    }
    text.push_str(&proposals_section(&proposals));
    // The main chat's task list, as it stands. It doesn't say what the user
    // closed or wrote there meanwhile: the next turn's note still does.
    if kind == Kind::Main
        && let Some(tasks) = crate::tasks::checkpoint_section(&tx)?
    {
        text.push_str(&format!("\n\n{tasks}"));
    }
    let system: Vec<&(String, String)> = cx
        .skills
        .iter()
        .filter(|(name, _)| loaded.contains(name) && !in_tail(&Use::Skill(name.clone())))
        .collect();
    let kept_skills: Vec<&UserSkill> = kept
        .iter()
        .filter_map(|k| match k {
            Kept::Skill(s) => Some(*s),
            Kept::Memory(_) => None,
        })
        .collect();
    if !system.is_empty() || !kept_skills.is_empty() {
        text.push_str("\n\n## Skills you loaded (still loaded: follow them)");
        for (name, instructions) in &system {
            text.push_str(&format!("\n\n### {name}\n{}", instructions.trim()));
        }
        for s in &kept_skills {
            text.push_str(&format!(
                "\n\n### {} (the user's skill, which you wrote with them)\n{}",
                s.name,
                s.instructions.trim()
            ));
        }
    }
    let kept_memories: Vec<&Memory> = kept
        .iter()
        .filter_map(|k| match k {
            Kept::Memory(m) => Some(*m),
            Kept::Skill(_) => None,
        })
        .collect();
    if !kept_memories.is_empty() {
        text.push_str("\n\n## Memories you read");
        for m in &kept_memories {
            text.push_str(&format!(
                "\n\n### Memory {} ({})\n{}",
                m.id,
                m.summary,
                m.text.trim()
            ));
        }
    }
    if !dropped.is_empty() {
        text.push_str(
            "\n\n## Read again when needed\nYou used these earlier; they are too long to keep \
             here. Read or load one again before relying on it.\n",
        );
        for k in &dropped {
            text.push_str(&match k {
                Kept::Memory(m) => format!("- Memory {} ({}): read_memory\n", m.id, m.summary),
                Kept::Skill(s) => format!("- Skill {}: load_skill\n", s.name),
            });
        }
    }
    let checkpoint = format!("{}\n\n[End of summary]", text.trim_end());

    // The system prompt, rendered again: the instructions, the date and
    // the lists of memories and skills in it are current from here on.
    let system_prompt = (cx.render)(&memories, &user_skills, kind);

    // What it knows now is what the new prompt and the checkpoint say,
    // plus what it read in the turns kept: notes from here on say what
    // changed since.
    let mut next = known.clone();
    next.stale = false;
    next.date = cx.today.to_string();
    next.memories = memories
        .iter()
        .map(|m| {
            let text = if m.pinned || kept_memories.iter().any(|k| k.id == m.id) {
                Some(digest(&m.text))
            } else if in_tail(&Use::Memory(m.id)) {
                known.memories.get(&m.id).and_then(|k| k.text.clone())
            } else {
                None
            };
            (
                m.id,
                KnownMemory {
                    summary: m.summary.clone(),
                    text,
                },
            )
        })
        .collect();
    next.skills = user_skills
        .iter()
        .map(|s| {
            let instructions = if kept_skills.iter().any(|k| k.id == s.id) {
                Some(digest(&s.instructions))
            } else if in_tail(&Use::Skill(s.name.clone())) {
                known.skills.get(&s.id).and_then(|k| k.instructions.clone())
            } else {
                None
            };
            (
                s.id,
                KnownSkill {
                    name: s.name.clone(),
                    description: s.description.clone(),
                    instructions,
                },
            )
        })
        .collect();
    for p in &proposals {
        next.proposals.insert(p.id, p.status.clone());
    }

    tx.execute(
        "INSERT INTO compactions (conversation_id, through_message_id, summary, checkpoint, model,
                                  prompt_tokens, completion_tokens, cost_usd, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
        params![
            id,
            plan.through_message_id,
            summary.text.trim(),
            checkpoint,
            summary.model,
            summary.prompt_tokens as i64,
            summary.completion_tokens as i64,
            summary.cost_usd,
            chrono::Utc::now().timestamp_millis(),
        ],
    )?;
    tx.execute(
        "UPDATE conversations SET known = ?2, system_prompt = ?3 WHERE id = ?1",
        params![
            id,
            serde_json::to_string(&next).expect("plain data"),
            system_prompt
        ],
    )?;
    tx.commit()?;
    Ok(true)
}

/// A memory or a skill, as tool calls name it.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
enum Use {
    Memory(i64),
    Skill(String),
}

enum Kept<'a> {
    Memory(&'a Memory),
    Skill(&'a UserSkill),
}

/// The last message in which the model read or wrote each memory's text, or
/// loaded or wrote each skill's instructions. A write of only the other
/// fields doesn't repeat the text, so it doesn't count.
fn uses(conn: &Connection, id: i64) -> rusqlite::Result<HashMap<Use, i64>> {
    let mut out = HashMap::new();
    for (message_id, m) in crate::chat::history_from(conn, id, 0)? {
        for c in m.tool_calls.iter().flatten() {
            let args: serde_json::Value =
                serde_json::from_str(&c.function.arguments).unwrap_or_default();
            let wrote = |field: &str| args[field].as_str().is_some_and(|t| !t.trim().is_empty());
            let u = match c.function.name.as_str() {
                "write_memory" if !wrote("text") => None,
                "write_skill" if !wrote("instructions") => None,
                "read_memory" | "write_memory" => args["id"]
                    .as_i64()
                    .or_else(|| args["id"].as_str().and_then(|s| s.trim().parse().ok()))
                    .map(Use::Memory),
                "load_skill" | "write_skill" => args["name"]
                    .as_str()
                    .map(|n| Use::Skill(n.trim().to_lowercase())),
                _ => None,
            };
            if let Some(u) = u {
                out.insert(u, message_id);
            }
        }
    }
    Ok(out)
}

/// The newest version of each of the conversation's files (since it was last
/// reset), oldest first, as the checkpoint lists them.
fn files(conn: &Connection, id: i64, zone: crate::clock::Zone) -> rusqlite::Result<Vec<String>> {
    conn.prepare(
        "SELECT name, length(bytes), uploaded, created_at FROM files WHERE id IN
           (SELECT max(id) FROM files WHERE conversation_id = ?1 AND turn_id > ?2 GROUP BY name)
         ORDER BY id",
    )?
    .query_map([id, reset_turn(conn, id)?], |r| {
        let (name, size, uploaded, at): (String, i64, bool, i64) =
            (r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?);
        Ok(format!(
            "{name} ({}), {} {}",
            crate::chat::human_size(size as usize),
            if uploaded {
                "sent by the user"
            } else {
                "made by you"
            },
            zone.show(at)
        ))
    })?
    .collect()
}

/// The status of the proposals made in the conversation, which the
/// system prompt doesn't list.
fn proposals_section(proposals: &[crate::proposals::Proposal]) -> String {
    let mut out = String::new();
    // Those it replaced are only older versions of others here.
    let mut proposals = proposals
        .iter()
        .filter(|p| p.status != "replaced")
        .peekable();
    if proposals.peek().is_some() {
        out.push_str("\n\n## Your proposals in this conversation, as they stand now");
        for p in proposals {
            out.push_str(&format!(
                "\n- {} \"{}\": {}",
                p.id,
                p.summary,
                crate::proposals::standing(p)
            ));
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_cut_keeps_the_last_turn_and_more_while_they_fit() {
        let turn = |user: u64, rest: &[u64]| {
            let mut v = vec![(true, user)];
            v.extend(rest.iter().map(|t| (false, *t)));
            v
        };
        // Five turns of 10 tokens each (user 2, answer 8), threshold 100:
        // a quarter (25) holds two turns, half (50) up to three.
        let sizes: Vec<_> = (0..5).flat_map(|_| turn(2, &[8])).collect();
        assert_eq!(cut(&sizes, 100), Some(4));
        // A bigger threshold keeps more, but never everything.
        assert_eq!(cut(&sizes, 1000), None);
        assert_eq!(cut(&sizes, 160), Some(2));
        // A huge last turn is kept alone; one before it that doesn't fit is folded.
        let mut sizes: Vec<_> = (0..3).flat_map(|_| turn(2, &[8])).collect();
        sizes.extend(turn(2, &[500]));
        assert_eq!(cut(&sizes, 100), Some(6));
        // Only one turn: nothing to fold.
        assert_eq!(cut(&turn(2, &[500, 500]), 100), None);
        assert_eq!(cut(&[], 100), None);
    }

    #[test]
    fn long_text_is_cut_in_the_middle_on_character_boundaries() {
        let text = "é".repeat(100);
        let short = shorten(&text, 50);
        assert!(short.starts_with('é') && short.ends_with('é'), "{short}");
        assert!(short.contains(" […] "));
        assert!(short.len() < 60);
        assert_eq!(shorten("short", 50), "short");
    }

    use crate::{
        agent::{StopReason, Turn},
        chat::{Frozen, history, save_turn},
        gateway::{FunctionCall, ToolCall},
        memory::By,
        notes::{Known, Seen},
    };

    fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("PRAGMA foreign_keys = ON").unwrap();
        for m in crate::chat::MIGRATIONS {
            c.execute_batch(m).unwrap();
        }
        c
    }

    fn call(id: &str, name: &str, args: serde_json::Value) -> Message {
        Message {
            annotations: None,
            parts: None,
            reasoning: None,
            role: "assistant".into(),
            content: None,
            tool_calls: Some(vec![ToolCall {
                id: id.into(),
                kind: "function".into(),
                function: FunctionCall {
                    name: name.into(),
                    arguments: args.to_string(),
                },
            }]),
            tool_call_id: None,
            reasoning_details: None,
        }
    }

    fn said(text: &str) -> Message {
        Message {
            content: Some(text.into()),
            tool_calls: None,
            ..call("", "", serde_json::Value::Null)
        }
    }

    fn turn(messages: Vec<Message>, seen: Vec<Seen>, skills_loaded: &[&str]) -> Turn {
        Turn {
            reply: messages.last().and_then(|m| m.content.clone()),
            messages,
            stop: StopReason::Done,
            empty: None,
            trace: vec![],
            usage: Default::default(),
            files: vec![],
            skills_loaded: skills_loaded.iter().map(|s| s.to_string()).collect(),
            proposals: vec![],
            memory_versions: vec![],
            skill_versions: vec![],
            seen,
            file_texts: vec![],
        }
    }

    /// One turn of conversation `id` (None: a new one), saved as `start_turn` does.
    fn chat(c: &Connection, id: Option<i64>, message: &str, t: Turn) -> i64 {
        let today = "Monday 2026-12-14";
        let (prompt, known) = match id.and_then(|id| crate::chat::frozen(c, id).unwrap()) {
            Some(f) => f,
            None => (
                "prompt".to_string(),
                Known::at_start(
                    today,
                    &crate::memory::list(c).unwrap(),
                    &crate::user_skills::list(c).unwrap(),
                    &[],
                ),
            ),
        };
        let (note, known) = known.note(
            today,
            &crate::memory::list(c).unwrap(),
            &crate::user_skills::list(c).unwrap(),
            &[],
        );
        let frozen = Frozen {
            system_prompt: prompt,
            known,
            note,
            kind: Kind::Side,
        };
        save_turn(c, id, message, false, &[], None, "m", 0, &t, &frozen, None)
            .unwrap()
            .conversation_id
    }

    fn summary(text: &str) -> Summary {
        Summary {
            text: text.into(),
            model: "p/cheap".into(),
            prompt_tokens: 1000,
            completion_tokens: 100,
            cost_usd: 0.01,
        }
    }

    fn memory(c: &Connection, text: &str, summary: &str, pinned: bool) -> Memory {
        crate::memory::write(
            c,
            None,
            crate::memory::Edit {
                computers: None,
                text: Some(text.into()),
                summary: Some(summary.into()),
                pinned: Some(pinned),
            },
            By::user(),
            0,
        )
        .unwrap()
        .0
    }

    /// A conversation that pinned, read, loaded and deleted things, then
    /// chatted on: returns its id and the read memory and loaded skill.
    fn long_conversation(c: &Connection) -> (i64, Memory, UserSkill) {
        memory(c, "Ana, 34, lives in Lisbon.", "Who the user is", true);
        let payslip = memory(
            c,
            "Gross on line 3, net on line 9.",
            "Payslip layout",
            false,
        );
        let old = memory(c, "Likes trains.", "Travel", false);
        let (skill, _) = crate::user_skills::write(
            c,
            None,
            crate::user_skills::Edit {
                computers: None,
                name: Some("budget_review".into()),
                description: Some("The monthly budget review".into()),
                instructions: Some("Start with the biggest category.".into()),
            },
            &["finance"],
            By::user(),
            0,
        )
        .unwrap();
        let id = chat(
            c,
            None,
            "Plan my Lisbon trip",
            turn(
                vec![
                    call("c1", "read_memory", serde_json::json!({"id": payslip.id})),
                    Message::tool_result("c1", "{\"text\":\"Gross on line 3, net on line 9.\"}"),
                    said("Trains or flights?"),
                ],
                vec![Seen::Read {
                    id: payslip.id,
                    summary: payslip.summary.clone(),
                    text: digest(&payslip.text),
                }],
                &[],
            ),
        );
        chat(
            c,
            Some(id),
            "Flights, and review my budget",
            turn(
                vec![
                    call(
                        "c2",
                        "load_skill",
                        serde_json::json!({"name": "budget_review"}),
                    ),
                    Message::tool_result("c2", "The user's skill budget_review"),
                    call("c3", "load_skill", serde_json::json!({"name": "finance"})),
                    Message::tool_result("c3", "Finance instructions"),
                    said("Flights it is. Your budget: food is the biggest."),
                ],
                vec![Seen::SkillLoaded {
                    id: skill.id,
                    name: skill.name.clone(),
                    description: skill.description.clone(),
                    instructions: digest(&skill.instructions),
                }],
                &["finance"],
            ),
        );
        crate::memory::delete(c, old.id, By::user(), 0).unwrap();
        for (ask, answer) in [
            ("Which dates?", "The 3rd to the 9th of May."),
            ("Budget for it?", "About 800 EUR."),
            ("Book it", "I can't book, but here are the links."),
        ] {
            chat(c, Some(id), ask, turn(vec![said(answer)], vec![], &[]));
        }
        (id, payslip, skill)
    }

    /// A stand-in for the agent's system prompt: what it was rendered from.
    fn render(memories: &[Memory], skills: &[UserSkill], kind: Kind) -> String {
        let main = kind == Kind::Main;
        let memories: Vec<i64> = memories.iter().map(|m| m.id).collect();
        let skills: Vec<&str> = skills.iter().map(|s| s.name.as_str()).collect();
        format!("prompt: main {main}, memories {memories:?}, skills {skills:?}")
    }

    fn cx<'a>(skills: &'a [(String, String)], keep_chars: usize) -> Context<'a> {
        Context {
            today: "Tuesday 2026-12-15",
            zone: Default::default(),
            skills,
            keep_chars,
            render: &render,
        }
    }

    /// Even if some had got in: its summary brings back no memories, no
    /// user's skills, and no word of the other conversations.
    #[test]
    fn a_computers_chat_is_compacted_without_what_it_cannot_see() {
        let c = db();
        let (id, _, _) = long_conversation(&c);
        c.execute("UPDATE conversations SET computer = 1", [])
            .unwrap();
        let plan = plan(&c, id, 40, Default::default()).unwrap().unwrap();
        assert!(finish(&c, &plan, &summary("A trip."), &cx(&[], 10_000)).unwrap());
        let (prompt, known) = crate::chat::frozen(&c, id).unwrap().unwrap();
        assert_eq!(prompt, "prompt: main false, memories [], skills []");
        assert!(known.memories.is_empty() && known.skills.is_empty());
        let after = history(&c, id).unwrap();
        let first = after[0].content.as_deref().unwrap();
        for absent in ["read_conversation", "Payslip layout", "budget_review"] {
            assert!(!first.contains(absent), "{first}");
        }
    }

    #[test]
    fn a_compacted_conversation_starts_from_its_checkpoint() {
        let c = db();
        let (id, payslip, skill) = long_conversation(&c);
        let before = history(&c, id).unwrap();
        // Tiny turns: a threshold of 40 tokens keeps the last one or two.
        let plan = plan(&c, id, 40, Default::default()).unwrap().unwrap();
        assert_eq!(
            (plan.previous_summary.as_deref(), plan.previous_through),
            (None, 0)
        );
        assert!(plan.transcript.starts_with("USER ("), "{}", plan.transcript);
        assert!(plan.transcript.contains("Plan my Lisbon trip"));
        assert!(plan.transcript.contains("NUO CALLED read_memory"));
        assert!(plan.transcript.contains("RESULT:\n{\"text\""));
        assert!(
            !plan.transcript.contains("Book it"),
            "the last turn is kept"
        );

        let skills = vec![("finance".to_string(), "Finance instructions.".to_string())];
        assert!(
            finish(
                &c,
                &plan,
                &summary("## What the user wants\n- A trip."),
                &cx(&skills, 10_000)
            )
            .unwrap()
        );

        let after = history(&c, id).unwrap();
        assert!(after.len() < before.len());
        assert_eq!(
            after.last(),
            before.last(),
            "the kept turns are as they were"
        );
        let first = after[0].content.as_deref().unwrap();
        assert_eq!(after[0].role, "user");
        assert!(
            first.starts_with("[System: The start of this conversation was summarized"),
            "{first}"
        );
        assert!(first.contains(&format!("read_conversation with conversation_id {id}")));
        assert!(first.contains("## What the user wants\n- A trip."));
        // The system prompt is rendered again, from what is current: the
        // deleted memory is gone. The checkpoint doesn't list them again.
        let (prompt, _) = crate::chat::frozen(&c, id).unwrap().unwrap();
        assert_eq!(
            prompt,
            "prompt: main false, memories [1, 2], skills [\"budget_review\"]"
        );
        assert!(!first.contains("Pinned memories"), "{first}");
        assert!(!first.contains("Travel"), "{first}");
        assert!(first.contains("### finance\nFinance instructions."));
        assert!(first.contains("### budget_review (the user's skill, which you wrote with them)\nStart with the biggest category."));
        assert!(first.contains("### Memory 2 (Payslip layout)\nGross on line 3, net on line 9."));
        assert!(!first.contains("Read again"), "{first}");
        assert!(!first.contains("## Files"), "no files: {first}");
        // The kept user message follows the checkpoint, as sent before.
        let kept = before
            .iter()
            .find(|m| m.role == "user" && first.ends_with(m.content.as_deref().unwrap()));
        assert!(kept.is_some(), "{first}");
        assert!(first.contains("[End of summary]\n\n"));

        // What it knows is what it was told: nothing to note on the next turn.
        let (_, known) = crate::chat::frozen(&c, id).unwrap().unwrap();
        assert_eq!(known.date, "Tuesday 2026-12-15");
        assert_eq!(
            known.memories[&payslip.id].text,
            Some(digest(&payslip.text))
        );
        assert_eq!(
            known.skills[&skill.id].instructions,
            Some(digest(&skill.instructions))
        );
        let (note, _) = known.note(
            "Tuesday 2026-12-15",
            &crate::memory::list(&c).unwrap(),
            &crate::user_skills::list(&c).unwrap(),
            &[],
        );
        assert_eq!(note, None);

        // The app sees it, with its cost.
        let listed = of_conversation(&c, id).unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].through_message_id, plan.through_message_id);
        assert_eq!(listed[0].summary, "## What the user wants\n- A trip.");
        let all = crate::chat::list(&c).unwrap();
        assert!((all[0].cost_usd - 0.01).abs() < 1e-9, "{}", all[0].cost_usd);

        // A plan made before this compaction is stale now.
        assert!(
            !finish(
                &c,
                &plan,
                &summary("## What the user wants\n- Again."),
                &cx(&skills, 10_000)
            )
            .unwrap()
        );

        // The next compaction updates this summary with what came since.
        for (ask, answer) in [
            ("Hotel?", "Near the river."),
            ("Price?", "90 EUR a night."),
            ("Thanks", "Enjoy!"),
        ] {
            chat(&c, Some(id), ask, turn(vec![said(answer)], vec![], &[]));
        }
        let next = super::plan(&c, id, 40, Default::default())
            .unwrap()
            .unwrap();
        assert_eq!(
            next.previous_summary.as_deref(),
            Some("## What the user wants\n- A trip.")
        );
        assert_eq!(next.previous_through, plan.through_message_id);
        assert!(
            !next.transcript.contains("Plan my Lisbon trip"),
            "{}",
            next.transcript
        );
        assert!(next.transcript.contains("Hotel?"));
        assert!(
            finish(
                &c,
                &next,
                &summary("## What the user wants\n- A trip, hotel too."),
                &cx(&skills, 10_000)
            )
            .unwrap()
        );
        let first = history(&c, id).unwrap()[0].content.clone().unwrap();
        assert!(first.contains("hotel too"), "{first}");
        assert!(
            !first.contains("- A trip.\n"),
            "only the latest checkpoint: {first}"
        );
    }

    #[test]
    fn memories_and_skills_past_the_budget_are_listed_to_read_again() {
        let c = db();
        let (id, payslip, skill) = long_conversation(&c);
        let plan = plan(&c, id, 40, Default::default()).unwrap().unwrap();
        // Room for the skill's instructions (used last) but not the memory too.
        let skills = vec![];
        assert!(
            finish(
                &c,
                &plan,
                &summary("## What the user wants\n- A trip."),
                &cx(&skills, skill.instructions.len())
            )
            .unwrap()
        );
        let first = history(&c, id).unwrap()[0].content.clone().unwrap();
        assert!(
            first.contains("### budget_review (the user's skill"),
            "{first}"
        );
        assert!(!first.contains("### Memory 2"), "{first}");
        assert!(first.contains("## Read again when needed"), "{first}");
        assert!(
            first.contains("- Memory 2 (Payslip layout): read_memory"),
            "{first}"
        );
        let (_, known) = crate::chat::frozen(&c, id).unwrap().unwrap();
        assert_eq!(
            known.memories[&payslip.id].text, None,
            "it must read it again"
        );
        assert!(known.skills[&skill.id].instructions.is_some());
        // Nothing kept at all: both listed.
        let c = db();
        let (id, _, _) = long_conversation(&c);
        let plan = super::plan(&c, id, 40, Default::default())
            .unwrap()
            .unwrap();
        assert!(
            finish(
                &c,
                &plan,
                &summary("## What the user wants\nNone."),
                &cx(&skills, 0)
            )
            .unwrap()
        );
        let first = history(&c, id).unwrap()[0].content.clone().unwrap();
        assert!(
            first.contains("- Skill budget_review: load_skill"),
            "{first}"
        );
        assert!(
            first.contains("- Memory 2 (Payslip layout): read_memory"),
            "{first}"
        );
        assert!(!first.contains("## Skills you loaded"), "{first}");
    }

    #[test]
    fn a_memory_changed_since_it_was_read_is_not_kept_as_it_was() {
        let c = db();
        let (id, payslip, _) = long_conversation(&c);
        crate::memory::write(
            &c,
            Some(payslip.id),
            crate::memory::Edit {
                computers: None,
                text: Some("Net on line 10 now.".into()),
                summary: None,
                pinned: None,
            },
            By::user(),
            1,
        )
        .unwrap();
        // The next turn is told it changed, which is what it knows then.
        chat(
            &c,
            Some(id),
            "Anything else?",
            turn(vec![said("No.")], vec![], &[]),
        );
        let plan = plan(&c, id, 40, Default::default()).unwrap().unwrap();
        assert!(
            finish(
                &c,
                &plan,
                &summary("## What the user wants\nNone."),
                &cx(&[], 10_000)
            )
            .unwrap()
        );
        let first = history(&c, id).unwrap()[0].content.clone().unwrap();
        assert!(!first.contains("line 9"), "{first}");
        assert!(!first.contains("### Memory 2"), "{first}");
    }

    /// After a reset the model gets what it would in a new conversation,
    /// though all of it stays stored; a later compaction starts from there.
    #[test]
    fn a_reset_leaves_the_model_nothing_from_before() {
        let c = db();
        let (id, _, _) = long_conversation(&c);
        let last_turn = |c: &Connection| -> i64 {
            c.query_row("SELECT MAX(id) FROM turns", [], |r| r.get(0))
                .unwrap()
        };
        let before = last_turn(&c);
        let stored = crate::chat::get(&c, id).unwrap().unwrap().messages.len();
        let plan1 = plan(&c, id, 40, Default::default()).unwrap().unwrap();
        let made = summary("## What the user wants\nA budget.");
        assert!(finish(&c, &plan1, &made, &cx(&[], 10_000)).unwrap());
        c.execute("UPDATE turns SET interrupted = 1 WHERE id = ?1", [before])
            .unwrap();
        c.execute(
            "INSERT INTO files (conversation_id, turn_id, name, media_type, bytes, created_at)
             VALUES (?1, ?2, 'old.csv', 'text/csv', X'61', 0)",
            [id, before],
        )
        .unwrap();
        c.execute(
            "INSERT INTO proposals (conversation_id, turn_id, call_id, summary, changes, view, status, created_at)
             VALUES (?1, ?2, 'c', 'Add rent', '[]', '{}', 'pending', 0)",
            [id, before],
        )
        .unwrap();
        assert!(crate::chat::cut_short(&c, id).unwrap().is_some());

        let r = reset(&c, id).unwrap().unwrap();
        assert_eq!(r.after_turn_id, before);
        assert!(history(&c, id).unwrap().is_empty());
        assert!(crate::chat::frozen(&c, id).unwrap().is_none());
        assert!(crate::chat::loaded_skills(&c, id).unwrap().is_empty());
        assert!(crate::chat::cut_short(&c, id).unwrap().is_none());
        assert_eq!(
            crate::chat::earlier_file_ids(&c, id, usize::MAX).unwrap(),
            (vec![], vec![])
        );
        assert!(crate::proposals::since_reset(&c, id).unwrap().is_empty());
        // Nothing said since: once is enough.
        assert_eq!(reset(&c, id).unwrap(), None);
        // The app still has it all, the summary from before included.
        let all = crate::chat::get(&c, id).unwrap().unwrap();
        assert_eq!(all.messages.len(), stored);
        assert_eq!(all.resets, [r]);
        assert_eq!(all.compactions.len(), 1);
        assert_eq!((all.files.len(), all.proposals.len()), (1, 1));

        for m in ["Hello", "How are you?"] {
            chat(&c, Some(id), m, turn(vec![said("Fine.")], vec![], &[]));
        }
        let sent = history(&c, id).unwrap();
        assert_eq!(sent.len(), 4);
        assert_eq!(sent[0].content.as_deref(), Some("Hello"));

        let plan2 = plan(&c, id, 0, Default::default()).unwrap().unwrap();
        assert_eq!(plan2.previous_summary, None);
        assert!(!plan2.transcript.contains("budget"), "{}", plan2.transcript);
        let made = summary("## What the user wants\nA chat.");
        assert!(finish(&c, &plan2, &made, &cx(&[], 10_000)).unwrap());
        let first = history(&c, id).unwrap()[0].content.clone().unwrap();
        assert!(first.contains("A chat."), "{first}");
        for gone in ["old.csv", "Add rent", "A budget.", "biggest category"] {
            assert!(!first.contains(gone), "{gone}: {first}");
        }
        assert!(reset(&c, id).unwrap().is_some());
    }

    /// Decided while the summary was being written: the checkpoint is where
    /// the model hears of it, so it says all a note would.
    #[test]
    fn a_checkpoint_gives_the_reason_a_proposal_was_rejected() {
        let c = db();
        let (id, _, _) = long_conversation(&c);
        let plan = plan(&c, id, 40, Default::default()).unwrap().unwrap();
        c.execute(
            "INSERT INTO proposals (conversation_id, turn_id, call_id, summary, changes, view, status, note, created_at)
             VALUES (?1, 1, 'c', 'Add rent', '[]', '{}', 'rejected', 'wrong month', 0)",
            [id],
        )
        .unwrap();
        let cx = cx(&[], 10_000);
        assert!(finish(&c, &plan, &summary("## What the user wants\nNone."), &cx).unwrap());
        let first = history(&c, id).unwrap()[0].content.clone().unwrap();
        assert!(
            first.contains(" \"Add rent\": The user rejected it"),
            "{first}"
        );
        assert!(first.contains(" Their note: wrong month"), "{first}");
    }

    /// The checkpoint lists the tasks still open, not what the user said or
    /// closed: the next turn's note still has to tell the model that.
    #[test]
    fn what_the_user_changed_in_the_task_list_is_told_after_a_compaction() {
        let c = db();
        let (id, _, _) = long_conversation(&c);
        c.execute("UPDATE conversations SET main = 1 WHERE id = ?1", [id])
            .unwrap();
        let task = crate::tasks::add(&c, "Book the flights", None, None, 0).unwrap();
        let plan = plan(&c, id, 40, Default::default()).unwrap().unwrap();
        crate::tasks::update(
            &c,
            task.id,
            crate::tasks::Change {
                status: Some("done".into()),
                note: Some("Booked with my miles".into()),
                ..Default::default()
            },
            crate::tasks::Author::User,
            1,
        )
        .unwrap();
        let cx = cx(&[], 10_000);
        assert!(finish(&c, &plan, &summary("## What the user wants\nNone."), &cx).unwrap());
        let first = history(&c, id).unwrap()[0].content.clone().unwrap();
        assert!(!first.contains("miles"), "{first}");
        let (_, known) = crate::chat::frozen(&c, id).unwrap().unwrap();
        let changes = crate::tasks::user_notes_after(&c, known.task_note).unwrap();
        assert_eq!(changes.len(), 1, "the next turn's note tells it");
        assert_eq!(changes[0].0.text, "Marked done. Booked with my miles");
    }

    /// Changing only a skill's description, or a memory's summary, doesn't
    /// put its text in the turns kept.
    #[test]
    fn a_change_that_repeats_no_text_keeps_the_text_in_the_checkpoint() {
        let c = db();
        let (id, payslip, skill) = long_conversation(&c);
        let (skill, _) = crate::user_skills::write(
            &c,
            Some(skill.id),
            crate::user_skills::Edit {
                computers: None,
                name: None,
                description: Some("Use when reviewing the budget".into()),
                instructions: None,
            },
            &["finance"],
            By::user(),
            1,
        )
        .unwrap();
        chat(
            &c,
            Some(id),
            "Tidy up",
            turn(
                vec![
                    call(
                        "c8",
                        "write_skill",
                        serde_json::json!({"name": "budget_review", "description": skill.description}),
                    ),
                    Message::tool_result("c8", "{}"),
                    call(
                        "c9",
                        "write_memory",
                        serde_json::json!({"id": payslip.id, "pinned": false}),
                    ),
                    Message::tool_result("c9", "{}"),
                    said("Done."),
                ],
                vec![Seen::SkillWrote {
                    id: skill.id,
                    name: skill.name.clone(),
                    description: skill.description.clone(),
                    instructions: None,
                }],
                &[],
            ),
        );
        let plan = plan(&c, id, 40, Default::default()).unwrap().unwrap();
        assert!(
            !plan.transcript.contains("Tidy up"),
            "the last turn is kept"
        );
        let cx = cx(&[], 10_000);
        assert!(finish(&c, &plan, &summary("## What the user wants\nNone."), &cx).unwrap());
        let first = history(&c, id).unwrap()[0].content.clone().unwrap();
        assert!(
            first.contains("Start with the biggest category."),
            "{first}"
        );
        assert!(first.contains("Gross on line 3, net on line 9."), "{first}");
    }

    #[test]
    fn files_are_listed_once_each_newest_version() {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch(&crate::chat::MIGRATIONS.join(";\n"))
            .unwrap();
        c.execute_batch(
            "INSERT INTO conversations (id, title, created_at, updated_at) VALUES (1, 't', 0, 0);
             INSERT INTO turns (id, conversation_id, model, stop, started_at, finished_at, model_calls,
                                prompt_tokens, completion_tokens, cost_usd, trace)
             VALUES (1, 1, 'm', 'done', 0, 0, 1, 1, 1, 0, '[]');
             INSERT INTO files (conversation_id, turn_id, name, media_type, bytes, created_at, uploaded)
             VALUES (1, 1, 'receipt.jpg', 'image/jpeg', x'0102', 0, 1),
                    (1, 1, 'budget.csv', 'text/csv', x'01', 0, 0),
                    (1, 1, 'budget.csv', 'text/csv', x'010203', 0, 0);",
        )
        .unwrap();
        let lines = files(&c, 1, Default::default()).unwrap();
        assert_eq!(lines.len(), 2, "{lines:?}");
        assert!(
            lines[0].starts_with("receipt.jpg (2 bytes), sent by the user"),
            "{lines:?}"
        );
        assert!(
            lines[1].starts_with("budget.csv (3 bytes), made by you"),
            "{lines:?}"
        );
    }
}
