//! Conversations, stored in their own vault (`chat`).
//!
//! A conversation is a list of messages, grouped into turns. A turn stores
//! everything the agent loop added (the model's messages, tool calls and
//! their results), its trace and usage, and the files it produced. Replaying
//! the messages in order gives the model the exact history it saw.
//!
//! Nothing is written for a turn that fails (model error, vault locked
//! meanwhile): the user's message and the turn are saved together, in one
//! transaction, or not at all.

use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;

use crate::{
    agent::Turn,
    gateway::{Message, ToolCall},
    python::File,
};

/// Applied in order by the vault; never edit one that has shipped, add a new one.
pub const MIGRATIONS: &[&str] = &[
    "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    CONVERSATIONS,
    // The model's reasoning in words, for the app; never replayed to the model.
    "ALTER TABLE messages ADD COLUMN reasoning TEXT",
    // Skills each conversation loaded: their tools stay offered in it.
    "CREATE TABLE conversation_skills (
        conversation_id INTEGER NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
        skill TEXT NOT NULL,
        turn_id INTEGER NOT NULL REFERENCES turns(id) ON DELETE CASCADE,
        PRIMARY KEY (conversation_id, skill)
    )",
    crate::proposals::MIGRATION,
    crate::memory::MIGRATION,
];

const CONVERSATIONS: &str = "
CREATE TABLE conversations (
    id INTEGER PRIMARY KEY,
    title TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);

CREATE TABLE turns (
    id INTEGER PRIMARY KEY,
    conversation_id INTEGER NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    model TEXT NOT NULL,
    stop TEXT NOT NULL CHECK (stop IN ('done','empty','max_rounds','budget','timeout')),
    started_at INTEGER NOT NULL,
    finished_at INTEGER NOT NULL,
    model_calls INTEGER NOT NULL,
    prompt_tokens INTEGER NOT NULL,
    completion_tokens INTEGER NOT NULL,
    cost_usd REAL NOT NULL,
    -- JSON array of agent::TraceStep
    trace TEXT NOT NULL
);
CREATE INDEX turns_conversation ON turns(conversation_id);

CREATE TABLE messages (
    id INTEGER PRIMARY KEY,
    conversation_id INTEGER NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    turn_id INTEGER NOT NULL REFERENCES turns(id) ON DELETE CASCADE,
    role TEXT NOT NULL CHECK (role IN ('user','assistant','tool')),
    content TEXT,
    -- JSON array of gateway::ToolCall, for assistant messages that call tools
    tool_calls TEXT,
    tool_call_id TEXT,
    created_at INTEGER NOT NULL
);
CREATE INDEX messages_conversation ON messages(conversation_id, id);

CREATE TABLE files (
    id INTEGER PRIMARY KEY,
    conversation_id INTEGER NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    turn_id INTEGER NOT NULL REFERENCES turns(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    media_type TEXT NOT NULL,
    bytes BLOB NOT NULL,
    created_at INTEGER NOT NULL
);
CREATE INDEX files_conversation ON files(conversation_id, name, id);
";

pub fn media_type(name: &str) -> &'static str {
    match name
        .rsplit_once('.')
        .map(|(_, ext)| ext.to_ascii_lowercase())
        .as_deref()
    {
        Some("png") => "image/png",
        Some("svg") => "image/svg+xml",
        Some("jpg" | "jpeg") => "image/jpeg",
        Some("csv") => "text/csv",
        Some("json") => "application/json",
        Some("txt" | "md") => "text/plain",
        _ => "application/octet-stream",
    }
}

fn now_ms() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

/// The first line of the first message, cut to 80 characters.
fn title_from(message: &str) -> String {
    let line = message
        .lines()
        .find(|l| !l.trim().is_empty())
        .unwrap_or("")
        .trim();
    match line.char_indices().nth(80) {
        Some((cut, _)) => format!("{}…", &line[..cut]),
        None => line.to_string(),
    }
}

pub fn exists(conn: &Connection, id: i64) -> rusqlite::Result<bool> {
    conn.query_row(
        "SELECT 1 FROM conversations WHERE id = ?1",
        [id],
        |_| Ok(()),
    )
    .optional()
    .map(|r| r.is_some())
}

/// A stored `tool_calls` column. One that doesn't parse is an error: dropping
/// it would leave tool results without their call, a history no provider
/// accepts, with nothing to say why.
fn tool_calls_column(
    column: usize,
    raw: Option<String>,
) -> rusqlite::Result<Option<Vec<ToolCall>>> {
    raw.map(|t| serde_json::from_str(&t))
        .transpose()
        .map_err(|e| {
            rusqlite::Error::FromSqlConversionFailure(column, rusqlite::types::Type::Text, e.into())
        })
}

/// The history to give the agent: every stored message, in order. The
/// result of each `propose_changes` call is the proposal's status as it is
/// now, so the model knows whether the user approved it.
pub fn history(conn: &Connection, id: i64) -> rusqlite::Result<Vec<Message>> {
    // Keyed by turn too: some providers reuse call ids across turns.
    let proposals: std::collections::HashMap<(i64, String), String> =
        crate::proposals::of_conversation(conn, id)?
            .iter()
            .map(|p| {
                (
                    (p.turn_id, p.call_id.clone()),
                    crate::proposals::status_for_model(p),
                )
            })
            .collect();
    let mut stmt = conn.prepare(
        "SELECT role, content, tool_calls, tool_call_id, turn_id FROM messages
         WHERE conversation_id = ?1 ORDER BY id",
    )?;
    stmt.query_map([id], |r| {
        let tool_calls: Option<String> = r.get(2)?;
        let tool_call_id: Option<String> = r.get(3)?;
        let content: Option<String> = r.get(1)?;
        let turn_id: i64 = r.get(4)?;
        let content = match tool_call_id
            .as_ref()
            .and_then(|c| proposals.get(&(turn_id, c.clone())))
        {
            Some(status) => Some(status.clone()),
            None => content,
        };
        Ok(Message {
            annotations: None,
            role: r.get(0)?,
            content,
            tool_calls: tool_calls_column(2, tool_calls)?,
            tool_call_id,
            reasoning_details: None,
            // Only for reading: a later turn's model never sees it.
            reasoning: None,
        })
    })?
    .collect()
}

/// The skills a conversation has loaded.
pub fn loaded_skills(
    conn: &Connection,
    id: i64,
) -> rusqlite::Result<std::collections::BTreeSet<String>> {
    conn.prepare("SELECT skill FROM conversation_skills WHERE conversation_id = ?1")?
        .query_map([id], |r| r.get(0))?
        .collect()
}

/// The conversation's files for the next turn: the newest version of each
/// name, newest first, as many as fit in `budget` bytes, plus the names of
/// those that don't. Sizes are checked before any bytes are read, so a long
/// conversation costs no more memory than the budget.
pub fn earlier_files(
    conn: &Connection,
    id: i64,
    budget: usize,
) -> rusqlite::Result<(Vec<File>, Vec<String>)> {
    let mut stmt = conn.prepare(
        "SELECT id, name, length(bytes) FROM files WHERE id IN
           (SELECT max(id) FROM files WHERE conversation_id = ?1 GROUP BY name)
         ORDER BY id DESC",
    )?;
    let candidates: Vec<(i64, String, i64)> = stmt
        .query_map([id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
        .collect::<Result<_, _>>()?;
    let mut used = 0;
    let mut files = Vec::new();
    let mut left_out = Vec::new();
    for (file_id, name, size) in candidates {
        let size = size as usize;
        if used + size > budget {
            left_out.push(name);
            continue;
        }
        used += size;
        let bytes = conn.query_row("SELECT bytes FROM files WHERE id = ?1", [file_id], |r| {
            r.get(0)
        })?;
        files.push(File { name, bytes });
    }
    Ok((files, left_out))
}

#[derive(Debug, Serialize)]
pub struct SavedTurn {
    pub conversation_id: i64,
    pub turn_id: i64,
    /// Ids of the turn's files, in the order of `Turn::files`.
    pub file_ids: Vec<i64>,
    /// The changes it proposed, waiting for the user.
    pub proposals: Vec<crate::proposals::Proposal>,
    /// The changes it made to memories.
    pub memory_changes: Vec<crate::memory::Change>,
}

/// Save a finished turn and the user message that started it, creating the
/// conversation when `conversation_id` is None, named `title` or, without
/// one, the message's first line. One transaction.
pub fn save_turn(
    conn: &Connection,
    conversation_id: Option<i64>,
    user_message: &str,
    title: Option<&str>,
    model: &str,
    started_at: i64,
    turn: &Turn,
) -> rusqlite::Result<SavedTurn> {
    let tx = conn.unchecked_transaction()?;
    let now = now_ms();
    let conversation_id = match conversation_id {
        Some(id) => {
            tx.execute(
                "UPDATE conversations SET updated_at = ?2 WHERE id = ?1",
                params![id, now],
            )?;
            id
        }
        None => {
            tx.execute(
                "INSERT INTO conversations (title, created_at, updated_at) VALUES (?1, ?2, ?2)",
                params![
                    title.map_or_else(|| title_from(user_message), str::to_owned),
                    now
                ],
            )?;
            tx.last_insert_rowid()
        }
    };
    let stop = serde_json::to_value(turn.stop)
        .ok()
        .and_then(|v| v.as_str().map(str::to_owned))
        .unwrap_or_default();
    tx.execute(
        "INSERT INTO turns (conversation_id, model, stop, started_at, finished_at, model_calls,
                            prompt_tokens, completion_tokens, cost_usd, trace)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
        params![
            conversation_id,
            model,
            stop,
            started_at,
            now,
            turn.usage.model_calls,
            turn.usage.prompt_tokens as i64,
            turn.usage.completion_tokens as i64,
            turn.usage.cost_usd,
            serde_json::to_string(&turn.trace).unwrap_or_else(|_| "[]".into()),
        ],
    )?;
    let turn_id = tx.last_insert_rowid();

    let mut insert = tx.prepare(
        "INSERT INTO messages (conversation_id, turn_id, role, content, tool_calls, tool_call_id, created_at, reasoning)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
    )?;
    insert.execute(params![
        conversation_id,
        turn_id,
        "user",
        user_message,
        None::<String>,
        None::<String>,
        started_at,
        None::<String>
    ])?;
    for m in &turn.messages {
        let tool_calls = m
            .tool_calls
            .as_ref()
            .map(|c| serde_json::to_string(c).unwrap_or_else(|_| "[]".into()));
        insert.execute(params![
            conversation_id,
            turn_id,
            m.role,
            m.content,
            tool_calls,
            m.tool_call_id,
            now,
            m.reasoning
        ])?;
    }
    drop(insert);

    for skill in &turn.skills_loaded {
        tx.execute(
            "INSERT OR IGNORE INTO conversation_skills (conversation_id, skill, turn_id)
             VALUES (?1, ?2, ?3)",
            params![conversation_id, skill, turn_id],
        )?;
    }

    let proposals = crate::proposals::insert(&tx, conversation_id, turn_id, &turn.proposals, now)?;
    crate::memory::attach_to_turn(&tx, &turn.memory_versions, conversation_id, turn_id)?;
    let memory_changes = crate::memory::changes_in_turn(&tx, turn_id)?;

    let mut file_ids = Vec::with_capacity(turn.files.len());
    for f in &turn.files {
        tx.execute(
            "INSERT INTO files (conversation_id, turn_id, name, media_type, bytes, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![
                conversation_id,
                turn_id,
                f.name,
                media_type(&f.name),
                f.bytes,
                now
            ],
        )?;
        file_ids.push(tx.last_insert_rowid());
    }
    tx.commit()?;
    Ok(SavedTurn {
        conversation_id,
        turn_id,
        file_ids,
        proposals,
        memory_changes,
    })
}

#[derive(Debug, Serialize)]
pub struct ConversationSummary {
    pub id: i64,
    pub title: String,
    pub created_at: i64,
    pub updated_at: i64,
    pub turns: i64,
    pub cost_usd: f64,
}

/// Every conversation, most recently active first.
pub fn list(conn: &Connection) -> rusqlite::Result<Vec<ConversationSummary>> {
    let mut stmt = conn.prepare(
        "SELECT c.id, c.title, c.created_at, c.updated_at,
                COUNT(t.id), COALESCE(SUM(t.cost_usd), 0)
         FROM conversations c LEFT JOIN turns t ON t.conversation_id = c.id
         GROUP BY c.id ORDER BY c.updated_at DESC, c.id DESC",
    )?;
    stmt.query_map([], |r| {
        Ok(ConversationSummary {
            id: r.get(0)?,
            title: r.get(1)?,
            created_at: r.get(2)?,
            updated_at: r.get(3)?,
            turns: r.get(4)?,
            cost_usd: r.get(5)?,
        })
    })?
    .collect()
}

#[derive(Debug, Serialize)]
pub struct StoredMessage {
    pub id: i64,
    pub turn_id: i64,
    #[serde(flatten)]
    pub message: Message,
    pub created_at: i64,
}

#[derive(Debug, Serialize)]
pub struct StoredTurn {
    pub id: i64,
    pub model: String,
    pub stop: String,
    pub started_at: i64,
    pub finished_at: i64,
    pub model_calls: i64,
    pub prompt_tokens: i64,
    pub completion_tokens: i64,
    pub cost_usd: f64,
    pub trace: serde_json::Value,
}

#[derive(Debug, Serialize)]
pub struct StoredFile {
    pub id: i64,
    pub turn_id: i64,
    pub name: String,
    pub media_type: String,
    pub size: i64,
}

#[derive(Debug, Serialize)]
pub struct Conversation {
    pub id: i64,
    pub title: String,
    pub created_at: i64,
    pub updated_at: i64,
    pub messages: Vec<StoredMessage>,
    pub turns: Vec<StoredTurn>,
    /// Metadata only; fetch the bytes with the file route.
    pub files: Vec<StoredFile>,
    /// Changes the model proposed, with their status.
    pub proposals: Vec<crate::proposals::Proposal>,
    /// Changes the model made to memories in this conversation, each with its turn.
    pub memory_changes: Vec<crate::memory::Change>,
}

pub fn get(conn: &Connection, id: i64) -> rusqlite::Result<Option<Conversation>> {
    let Some((title, created_at, updated_at)) = conn
        .query_row(
            "SELECT title, created_at, updated_at FROM conversations WHERE id = ?1",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
    else {
        return Ok(None);
    };

    let messages = conn
        .prepare(
            "SELECT id, turn_id, role, content, tool_calls, tool_call_id, created_at, reasoning
             FROM messages WHERE conversation_id = ?1 ORDER BY id",
        )?
        .query_map([id], |r| {
            let tool_calls: Option<String> = r.get(4)?;
            Ok(StoredMessage {
                id: r.get(0)?,
                turn_id: r.get(1)?,
                message: Message {
                    annotations: None,
                    role: r.get(2)?,
                    content: r.get(3)?,
                    tool_calls: tool_calls_column(4, tool_calls)?,
                    tool_call_id: r.get(5)?,
                    reasoning_details: None,
                    reasoning: r.get(7)?,
                },
                created_at: r.get(6)?,
            })
        })?
        .collect::<Result<_, _>>()?;

    let turns = conn
        .prepare(
            "SELECT id, model, stop, started_at, finished_at, model_calls, prompt_tokens,
                    completion_tokens, cost_usd, trace
             FROM turns WHERE conversation_id = ?1 ORDER BY id",
        )?
        .query_map([id], |r| {
            let trace: String = r.get(9)?;
            Ok(StoredTurn {
                id: r.get(0)?,
                model: r.get(1)?,
                stop: r.get(2)?,
                started_at: r.get(3)?,
                finished_at: r.get(4)?,
                model_calls: r.get(5)?,
                prompt_tokens: r.get(6)?,
                completion_tokens: r.get(7)?,
                cost_usd: r.get(8)?,
                trace: serde_json::from_str(&trace).unwrap_or_default(),
            })
        })?
        .collect::<Result<_, _>>()?;

    let files = conn
        .prepare(
            "SELECT id, turn_id, name, media_type, length(bytes)
             FROM files WHERE conversation_id = ?1 ORDER BY id",
        )?
        .query_map([id], |r| {
            Ok(StoredFile {
                id: r.get(0)?,
                turn_id: r.get(1)?,
                name: r.get(2)?,
                media_type: r.get(3)?,
                size: r.get(4)?,
            })
        })?
        .collect::<Result<_, _>>()?;

    Ok(Some(Conversation {
        id,
        title,
        created_at,
        updated_at,
        messages,
        turns,
        files,
        proposals: crate::proposals::of_conversation(conn, id)?,
        memory_changes: crate::memory::changes_in_conversation(conn, id)?,
    }))
}

/// A file's media type and bytes.
pub fn file(
    conn: &Connection,
    conversation_id: i64,
    file_id: i64,
) -> rusqlite::Result<Option<(String, Vec<u8>)>> {
    conn.query_row(
        "SELECT media_type, bytes FROM files WHERE id = ?1 AND conversation_id = ?2",
        params![file_id, conversation_id],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )
    .optional()
}

pub fn rename(conn: &Connection, id: i64, title: &str) -> rusqlite::Result<bool> {
    Ok(conn.execute(
        "UPDATE conversations SET title = ?2 WHERE id = ?1",
        params![id, title],
    )? > 0)
}

/// Delete a conversation and everything in it. The vault runs with
/// `secure_delete`, so the freed pages are overwritten, not just unlinked;
/// a checkpoint then moves the change out of the write-ahead log, which
/// `secure_delete` doesn't reach, and truncates the log.
pub fn delete(conn: &Connection, id: i64) -> rusqlite::Result<bool> {
    let deleted = conn.execute("DELETE FROM conversations WHERE id = ?1", [id])? > 0;
    if deleted {
        // Best effort: (busy, log pages, checkpointed pages).
        let (busy, log, done): (i64, i64, i64) =
            conn.query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })?;
        if busy != 0 || log != done {
            tracing::warn!(busy, log, done, "checkpoint after delete was incomplete");
        }
    }
    Ok(deleted)
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;
    use crate::{
        agent::{StopReason, TraceStep, TurnUsage},
        gateway::{FunctionCall, ToolCall},
    };

    fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("PRAGMA foreign_keys = ON").unwrap();
        for m in MIGRATIONS {
            c.execute_batch(m).unwrap();
        }
        c
    }

    #[test]
    fn unreadable_tool_calls_are_an_error_not_a_silent_gap() {
        let c = db();
        let id = save_turn(&c, None, "hi", None, "m", 0, &turn("hello", vec![]))
            .unwrap()
            .conversation_id;
        c.execute(
            "UPDATE messages SET tool_calls = 'not json' WHERE role = 'assistant'",
            [],
        )
        .unwrap();
        assert!(matches!(
            history(&c, id),
            Err(rusqlite::Error::FromSqlConversionFailure(2, ..))
        ));
    }

    fn turn(reply: &str, files: Vec<File>) -> Turn {
        Turn {
            messages: vec![
                Message {
                    annotations: None,
                    reasoning: None,
                    role: "assistant".into(),
                    content: None,
                    tool_calls: Some(vec![ToolCall {
                        id: "c1".into(),
                        kind: "function".into(),
                        function: FunctionCall {
                            name: "run_python".into(),
                            arguments: "{}".into(),
                        },
                    }]),
                    tool_call_id: None,
                    reasoning_details: None,
                },
                Message::tool_result("c1", "{\"stdout\":\"42\"}"),
                Message {
                    annotations: None,
                    reasoning: None,
                    role: "assistant".into(),
                    content: Some(reply.into()),
                    tool_calls: None,
                    tool_call_id: None,
                    reasoning_details: None,
                },
            ],
            reply: Some(reply.into()),
            stop: StopReason::Done,
            trace: vec![TraceStep {
                round: 1,
                call_id: "c1".into(),
                tool: "run_python".into(),
                arguments: json!({}),
                ok: true,
                error: None,
                duration_ms: 5,
            }],
            usage: TurnUsage {
                model_calls: 2,
                prompt_tokens: 100,
                completion_tokens: 10,
                cost_usd: 0.01,
            },
            files,
            skills_loaded: vec![],
            proposals: vec![],
            memory_versions: vec![],
        }
    }

    fn file(name: &str, bytes: &[u8]) -> File {
        File {
            name: name.into(),
            bytes: bytes.to_vec(),
        }
    }

    #[test]
    fn loaded_skills_stay_with_their_conversation() {
        let c = db();
        let mut t = turn("ok", vec![]);
        t.skills_loaded = vec!["finance".into()];
        let id = save_turn(&c, None, "hi", None, "m", 0, &t)
            .unwrap()
            .conversation_id;
        // Loading it again later changes nothing.
        save_turn(&c, Some(id), "again", None, "m", 1, &t).unwrap();
        let other = save_turn(&c, None, "x", None, "m", 0, &turn("ok", vec![]))
            .unwrap()
            .conversation_id;
        assert_eq!(
            loaded_skills(&c, id).unwrap(),
            ["finance".to_string()].into()
        );
        assert!(loaded_skills(&c, other).unwrap().is_empty());
        assert!(delete(&c, id).unwrap());
        assert!(loaded_skills(&c, id).unwrap().is_empty());
    }

    #[test]
    fn a_proposals_status_replaces_only_its_own_call_result() {
        let c = db();
        let mut t = turn("ok", vec![]);
        t.proposals = vec![crate::proposals::Proposed {
            call_id: "c1".into(),
            summary: "s".into(),
            changes: vec![],
            view: serde_json::json!({}),
        }];
        let id = save_turn(&c, None, "a", None, "m", 0, &t)
            .unwrap()
            .conversation_id;
        // The next turn's call reuses the id "c1", for another tool.
        save_turn(&c, Some(id), "b", None, "m", 1, &turn("ok", vec![])).unwrap();
        let h = history(&c, id).unwrap();
        let results: Vec<_> = h
            .iter()
            .filter(|m| m.role == "tool")
            .map(|m| m.content.clone().unwrap())
            .collect();
        assert!(
            results[0].contains("\"status\":\"pending\""),
            "{}",
            results[0]
        );
        assert_eq!(results[1], "{\"stdout\":\"42\"}");
    }

    #[test]
    fn turns_round_trip_into_history() {
        let c = db();
        let first = save_turn(
            &c,
            None,
            "What is 6 × 7?\nThanks",
            None,
            "m",
            1,
            &turn("42", vec![]),
        )
        .unwrap();
        let id = first.conversation_id;
        let second = save_turn(
            &c,
            Some(id),
            "And doubled?",
            None,
            "m",
            2,
            &turn("84", vec![]),
        )
        .unwrap();
        assert_eq!(second.conversation_id, id);

        let h = history(&c, id).unwrap();
        assert_eq!(h.len(), 8);
        assert_eq!(h[0], Message::user("What is 6 × 7?\nThanks"));
        assert_eq!(
            h[1].tool_calls.as_ref().unwrap()[0].function.name,
            "run_python"
        );
        assert_eq!(h[2].tool_call_id.as_deref(), Some("c1"));
        assert_eq!(h[3].content.as_deref(), Some("42"));
        assert_eq!(h[4], Message::user("And doubled?"));

        let conv = get(&c, id).unwrap().unwrap();
        assert_eq!(conv.title, "What is 6 × 7?");
        assert_eq!(conv.turns.len(), 2);
        assert_eq!(conv.turns[0].stop, "done");
        assert_eq!(conv.turns[0].trace[0]["tool"], "run_python");
        assert_eq!(conv.messages[4].turn_id, second.turn_id);

        let all = list(&c).unwrap();
        assert_eq!(all.len(), 1);
        assert_eq!(all[0].turns, 2);
        assert!((all[0].cost_usd - 0.02).abs() < 1e-9);
    }

    #[test]
    fn files_keep_their_newest_version() {
        let c = db();
        let s1 = save_turn(
            &c,
            None,
            "a",
            None,
            "m",
            1,
            &turn("ok", vec![file("a.csv", b"1"), file("c.png", b"png")]),
        )
        .unwrap();
        let id = s1.conversation_id;
        save_turn(
            &c,
            Some(id),
            "b",
            None,
            "m",
            2,
            &turn("ok", vec![file("a.csv", b"2")]),
        )
        .unwrap();
        let (latest, left_out) = earlier_files(&c, id, usize::MAX).unwrap();
        assert!(left_out.is_empty());
        assert_eq!(latest, vec![file("a.csv", b"2"), file("c.png", b"png")]);
        save_turn(
            &c,
            Some(id),
            "c",
            None,
            "m",
            3,
            &turn("ok", vec![file("c.png", b"png2")]),
        )
        .unwrap();
        let names: Vec<_> = earlier_files(&c, id, usize::MAX)
            .unwrap()
            .0
            .into_iter()
            .map(|f| f.name)
            .collect();
        assert_eq!(names, ["c.png", "a.csv"], "newest first");
        // A budget that can't take the newest (4 bytes) still takes what fits.
        let (fit, left_out) = earlier_files(&c, id, 3).unwrap();
        assert_eq!(fit, vec![file("a.csv", b"2")]);
        assert_eq!(left_out, ["c.png"]);

        let (media, bytes) = super::file(&c, id, s1.file_ids[1]).unwrap().unwrap();
        assert_eq!(
            (media.as_str(), bytes.as_slice()),
            ("image/png", &b"png"[..])
        );
        assert!(super::file(&c, id + 1, s1.file_ids[1]).unwrap().is_none());
        assert_eq!(get(&c, id).unwrap().unwrap().files.len(), 4);
    }

    #[test]
    fn delete_removes_everything() {
        let c = db();
        let s = save_turn(
            &c,
            None,
            "a",
            None,
            "m",
            1,
            &turn("ok", vec![file("a.csv", b"1")]),
        )
        .unwrap();
        assert!(rename(&c, s.conversation_id, "Budget").unwrap());
        assert_eq!(list(&c).unwrap()[0].title, "Budget");
        assert!(delete(&c, s.conversation_id).unwrap());
        assert!(!delete(&c, s.conversation_id).unwrap());
        for table in ["conversations", "turns", "messages", "files"] {
            let n: i64 = c
                .query_row(&format!("SELECT COUNT(*) FROM {table}"), [], |r| r.get(0))
                .unwrap();
            assert_eq!(n, 0, "{table}");
        }
    }

    #[test]
    fn titles_are_one_short_line() {
        assert_eq!(title_from("\n  hello  \nworld"), "hello");
        let long = "x".repeat(100);
        assert_eq!(title_from(&long).chars().count(), 81);
    }
}
