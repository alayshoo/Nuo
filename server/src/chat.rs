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
    agent::{StopReason, Turn, tools::Kind},
    gateway::{Message, ToolCall},
    notes::Known,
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
    // Files the person sent with their message, as opposed to files a turn wrote.
    "ALTER TABLE files ADD COLUMN uploaded INTEGER NOT NULL DEFAULT 0",
    // What the file reader found in a sent file, so it is read (and paid for) once.
    "CREATE TABLE file_texts (
        conversation_id INTEGER NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
        digest TEXT NOT NULL,
        how TEXT NOT NULL,
        text TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        PRIMARY KEY (conversation_id, digest)
    )",
    // A conversation's system prompt is rendered once and replayed as it was
    // (see `notes`): with it, what the model knows, and the note sent before
    // each user message. Cache reads and writes are counted per turn.
    "ALTER TABLE conversations ADD COLUMN system_prompt TEXT;
     ALTER TABLE conversations ADD COLUMN known TEXT;
     ALTER TABLE messages ADD COLUMN note TEXT;
     ALTER TABLE turns ADD COLUMN cached_tokens INTEGER NOT NULL DEFAULT 0;
     ALTER TABLE turns ADD COLUMN cache_write_tokens INTEGER NOT NULL DEFAULT 0",
    // The user's skills: procedures the model writes down (see `user_skills`).
    crate::user_skills::MIGRATION,
    // A user message the person spoke: transcribed on the way in, the
    // recording itself never kept.
    "ALTER TABLE messages ADD COLUMN dictated INTEGER NOT NULL DEFAULT 0",
    // Full-text search over what was said in past conversations (see `search`).
    crate::search::MIGRATION,
    // Summaries of the start of long conversations (see `compaction`).
    crate::compaction::MIGRATION,
    // Proposals for the calendar as well as the ledger.
    crate::proposals::DOMAIN_MIGRATION,
    // The user's main chat: one conversation that goes on for good, where
    // Nuo acts on its own; the rest are side chats. At most one.
    "ALTER TABLE conversations ADD COLUMN main INTEGER NOT NULL DEFAULT 0;
     CREATE UNIQUE INDEX conversations_main ON conversations(main) WHERE main = 1",
    // Checks Nuo schedules for itself in the main chat (see `checks`).
    crate::checks::MIGRATION,
    // Notifications Nuo sends to the user's phone (see `notifications`).
    crate::notifications::MIGRATION,
    // Nuo's own task list, its threads and their reports (see `tasks`).
    crate::tasks::MIGRATION,
    // Notifications pushed to the phone through Firebase (see `push`).
    crate::push::MIGRATION,
    // Calendar reminders as they fall due, to push (see `reminders`).
    crate::reminders::MIGRATION,
    // Deleting a conversation deletes its turns, and each turn what points
    // to it: found by index rather than by reading the whole table each time.
    "CREATE INDEX messages_turn ON messages(turn_id);
     CREATE INDEX files_turn ON files(turn_id);
     CREATE INDEX conversation_skills_turn ON conversation_skills(turn_id);
     CREATE INDEX proposals_turn ON proposals(turn_id)",
    // The list of conversations adds up every turn's cost: from the index
    // alone, as a turn's row is large (its trace).
    "DROP INDEX turns_conversation;
     CREATE INDEX turns_conversation ON turns(conversation_id, id, cost_usd)",
    // A turn's single calendar change is applied without approval.
    crate::proposals::AUTO_MIGRATION,
    // A turn that ended early for the user's next message. Its `stop` is
    // stored as `done`: that column's CHECK is from before there were any.
    "ALTER TABLE turns ADD COLUMN interrupted INTEGER NOT NULL DEFAULT 0",
    // A proposal corrected before the user decided on it.
    crate::proposals::REPLACED_MIGRATION,
    // What happened to the user's parcels, to push.
    crate::parcels::PUSH_MIGRATION,
    // Side chats started on a computer: the ones computers see, with the
    // calendar, the notes and the docs only (see `Kind::Computer`).
    "ALTER TABLE conversations ADD COLUMN computer INTEGER NOT NULL DEFAULT 0",
    // The memories and skills those chats have.
    crate::memory::COMPUTERS_MIGRATION,
    // Why a turn that ended `empty` did: JSON of agent::EmptyAnswer.
    "ALTER TABLE turns ADD COLUMN empty TEXT",
    // The main chat started over by the user (see `compaction::reset`).
    crate::compaction::RESET_MIGRATION,
    // Calendar reminders in their event's colour, drawn by the phones that can.
    crate::reminders::TINT_MIGRATION,
    crate::push::DRAWS_MIGRATION,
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
        Some("webp") => "image/webp",
        Some("gif") => "image/gif",
        Some("pdf") => "application/pdf",
        Some("csv") => "text/csv",
        Some("json") => "application/json",
        Some("txt" | "md") => "text/plain",
        _ => "application/octet-stream",
    }
}

/// The extension a sent file's type calls for, for the types the app sends
/// and the reader knows: `media_type` reads the type back from it.
fn extension_for(media_type: &str) -> Option<&'static str> {
    Some(match media_type {
        "application/pdf" => "pdf",
        "image/png" => "png",
        "image/jpeg" => "jpg",
        "image/webp" => "webp",
        "image/gif" => "gif",
        "text/csv" => "csv",
        "text/plain" => "txt",
        "application/json" => "json",
        _ => return None,
    })
}

/// A name for a file the person sent, safe for the Python sandbox
/// (`python::valid_file_name`) and not in `taken` (which it joins):
/// accents dropped, other characters as `_`, the extension its type calls
/// for, and `-2`, `-3`... before the extension when the name is in use.
pub fn upload_name(raw: &str, ty: &str, taken: &mut std::collections::BTreeSet<String>) -> String {
    let base = raw.rsplit(['/', '\\']).next().unwrap_or("");
    let clean = |part: &str| {
        let mut out = String::new();
        for c in part.chars() {
            let c = fold(c);
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '-') {
                out.push(c);
            } else if !out.ends_with('_') {
                out.push('_');
            }
        }
        out.trim_matches(['.', '_', '-']).to_string()
    };
    let (mut stem, mut ext) = match base.rsplit_once('.') {
        Some((s, e))
            if !e.is_empty() && e.len() <= 8 && e.chars().all(|c| c.is_ascii_alphanumeric()) =>
        {
            (clean(s), e.to_ascii_lowercase())
        }
        _ => (clean(base), String::new()),
    };
    if let Some(want) = extension_for(ty)
        && media_type(&format!("x.{ext}")) != ty
    {
        // No extension, or one that says another type: keep it in the name.
        if !ext.is_empty() {
            stem = format!("{stem}_{ext}");
        }
        ext = want.to_string();
    }
    if stem.is_empty() {
        stem = "file".into();
    }
    let with = |stem: &str, n: usize| {
        let suffix = if n > 1 {
            format!("-{n}")
        } else {
            String::new()
        };
        let tail = if ext.is_empty() {
            suffix
        } else {
            format!("{suffix}.{ext}")
        };
        // Within the sandbox's 100 bytes: the stem gives way (it is ASCII by now).
        let room = 100usize.saturating_sub(tail.len()).max(1);
        format!("{}{tail}", &stem[..stem.len().min(room)])
    };
    let mut n = 1;
    let mut name = with(&stem, n);
    while taken.contains(&name) {
        n += 1;
        name = with(&stem, n);
    }
    taken.insert(name.clone());
    name
}

/// A Latin letter without its accent; anything else as it is.
fn fold(c: char) -> char {
    match c {
        'á' | 'à' | 'â' | 'ã' | 'ä' | 'å' => 'a',
        'Á' | 'À' | 'Â' | 'Ã' | 'Ä' | 'Å' => 'A',
        'é' | 'è' | 'ê' | 'ë' => 'e',
        'É' | 'È' | 'Ê' | 'Ë' => 'E',
        'í' | 'ì' | 'î' | 'ï' => 'i',
        'Í' | 'Ì' | 'Î' | 'Ï' => 'I',
        'ó' | 'ò' | 'ô' | 'õ' | 'ö' | 'ø' => 'o',
        'Ó' | 'Ò' | 'Ô' | 'Õ' | 'Ö' | 'Ø' => 'O',
        'ú' | 'ù' | 'û' | 'ü' => 'u',
        'Ú' | 'Ù' | 'Û' | 'Ü' => 'U',
        'ç' => 'c',
        'Ç' => 'C',
        'ñ' => 'n',
        'Ñ' => 'N',
        'ß' => 's',
        c => c,
    }
}

/// Names of files in the conversation, of every version: a sent file
/// takes none of them.
pub fn file_names(
    conn: &Connection,
    id: i64,
) -> rusqlite::Result<std::collections::BTreeSet<String>> {
    conn.prepare("SELECT DISTINCT name FROM files WHERE conversation_id = ?1")?
        .query_map([id], |r| r.get(0))?
        .collect()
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

/// When a conversation started, in Unix milliseconds.
pub fn created_at(conn: &Connection, id: i64) -> rusqlite::Result<i64> {
    conn.query_row(
        "SELECT created_at FROM conversations WHERE id = ?1",
        [id],
        |r| r.get(0),
    )
}

/// The main chat's title until the user renames it.
pub const MAIN_TITLE: &str = "Nuo";

/// The user's main chat, if it has been opened.
pub fn main_id(conn: &Connection) -> rusqlite::Result<Option<i64>> {
    conn.query_row("SELECT id FROM conversations WHERE main = 1", [], |r| {
        r.get(0)
    })
    .optional()
}

/// The main chat, created (with no messages) the first time it's asked for.
pub fn open_main(conn: &Connection) -> rusqlite::Result<i64> {
    if let Some(id) = main_id(conn)? {
        return Ok(id);
    }
    let now = now_ms();
    conn.execute(
        "INSERT INTO conversations (title, created_at, updated_at, main) VALUES (?1, ?2, ?2, 1)",
        params![MAIN_TITLE, now],
    )?;
    Ok(conn.last_insert_rowid())
}

pub fn is_main(conn: &Connection, id: i64) -> rusqlite::Result<bool> {
    Ok(main_id(conn)? == Some(id))
}

/// What kind of conversation `id` is; a side chat if there's no such one.
pub fn kind(conn: &Connection, id: i64) -> rusqlite::Result<Kind> {
    conn.query_row(
        "SELECT main, task_id IS NOT NULL, computer FROM conversations WHERE id = ?1",
        [id],
        |r| {
            Ok(match (r.get(0)?, r.get(1)?, r.get(2)?) {
                (_, _, true) => Kind::Computer,
                (true, _, _) => Kind::Main,
                (_, true, _) => Kind::Thread,
                _ => Kind::Side,
            })
        },
    )
    .optional()
    .map(Option::unwrap_or_default)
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

/// The history to give the agent: every stored message, in order, as it
/// was sent (see `notes`). The result of a `propose_changes` call made
/// before the conversation was frozen is the proposal's status then; later
/// decisions reach the model in notes.
///
/// A compacted conversation starts at its latest checkpoint instead: the
/// messages it summarizes are left out, and its text goes before the first
/// message kept (a user message), so roles still alternate as they did.
/// One the user reset has only the messages since.
pub fn history(conn: &Connection, id: i64) -> rusqlite::Result<Vec<Message>> {
    let checkpoint = crate::compaction::latest(conn, id)?;
    let after = checkpoint.as_ref().map_or(0, |c| c.through_message_id);
    let mut messages: Vec<Message> = history_from(conn, id, after)?
        .into_iter()
        .map(|(_, m)| m)
        .collect();
    if let Some(c) = checkpoint.filter(|c| !c.checkpoint.is_empty()) {
        match messages.first_mut() {
            Some(first) if first.role == "user" => {
                let rest = first.content.take().unwrap_or_default();
                first.content = Some(format!("{}\n\n{rest}", c.checkpoint));
            }
            _ => messages.insert(0, Message::user(c.checkpoint)),
        }
    }
    Ok(messages)
}

/// The messages after message `after` (0: all), each with its id, as
/// [`history`] gives them to the model.
pub fn history_from(
    conn: &Connection,
    id: i64,
    after: i64,
) -> rusqlite::Result<Vec<(i64, Message)>> {
    // The files sent with each message, so the model knows they are there.
    let mut sent: std::collections::HashMap<i64, Vec<(String, usize)>> = Default::default();
    for row in conn
        .prepare(
            "SELECT turn_id, name, length(bytes) FROM files
             WHERE conversation_id = ?1 AND uploaded = 1 ORDER BY id",
        )?
        .query_map([id], |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
            ))
        })?
    {
        let (turn, name, size) = row?;
        sent.entry(turn).or_default().push((name, size as usize));
    }
    // Proposals made before the conversation was frozen show the status
    // they had then; until it is frozen (its next turn does it), the status
    // they have now, which is what freezing keeps. Later ones show the
    // result their call returned, as stored: what changed since reaches the
    // model in notes. Keyed by turn too: some providers reuse call ids.
    let known = frozen(conn, id)?.map(|(_, k)| k);
    let proposals: std::collections::HashMap<(i64, String), String> =
        crate::proposals::of_conversation(conn, id)?
            .into_iter()
            .filter_map(|mut p| {
                let shown = match &known {
                    Some(k) => k.proposal_results.get(&p.id)?.clone(),
                    None => p.status.clone(),
                };
                if shown != p.status {
                    // Pending when frozen: what came with the decision since
                    // isn't shown. Applied then (and reverted since): its
                    // note and record were sent with it, and still are.
                    if matches!(shown.as_str(), "pending" | "applying") {
                        p.note = None;
                        p.record_id = None;
                    }
                    p.status = shown;
                }
                Some((
                    (p.turn_id, p.call_id.clone()),
                    crate::proposals::status_for_model(&p),
                ))
            })
            .collect();
    let mut stmt = conn.prepare(
        "SELECT role, content, tool_calls, tool_call_id, turn_id, note, dictated, id FROM messages
         WHERE conversation_id = ?1 AND id > ?2 ORDER BY id",
    )?;
    stmt.query_map(params![id, after], |r| {
        let tool_calls: Option<String> = r.get(2)?;
        let tool_call_id: Option<String> = r.get(3)?;
        let content: Option<String> = r.get(1)?;
        let turn_id: i64 = r.get(4)?;
        let note: Option<String> = r.get(5)?;
        let dictated: bool = r.get(6)?;
        let role: String = r.get(0)?;
        let content = match tool_call_id
            .as_ref()
            .and_then(|c| proposals.get(&(turn_id, c.clone())))
        {
            Some(status) => Some(status.clone()),
            None if role == "user" => Some(user_content(
                note.as_deref(),
                content.as_deref().unwrap_or(""),
                dictated,
                sent.get(&turn_id).map_or(&[], Vec::as_slice),
            )),
            None => content,
        };
        Ok((
            r.get(7)?,
            Message {
                annotations: None,
                parts: None,
                role,
                content,
                tool_calls: tool_calls_column(2, tool_calls)?,
                tool_call_id,
                reasoning_details: None,
                // Only for reading: a later turn's model never sees it.
                reasoning: None,
            },
        ))
    })?
    .collect()
}

/// Told to the model before the message its last turn ended early for.
pub const INTERRUPTED: &str = "[This message came while you were still working on the one before it. What you had done so far is above. Read this first, then carry on with that work as well, unless this message changes or replaces it.]";

/// Told to the model before the message after one the user stopped it on.
pub const STOPPED: &str = "[The user stopped you while you were working on the message before this one. What you had done and written so far is above; it may break off midway. Don't pick that work up again unless this message asks for it.]";

/// The note for a message whose last turn ended early, for it or because
/// the user stopped it; None if that turn ran to its end, or the chat was
/// reset after it. A check or a report may have come between.
pub fn cut_short(conn: &Connection, id: i64) -> rusqlite::Result<Option<&'static str>> {
    let how: Option<i64> = conn
        .query_row(
            "SELECT interrupted FROM turns
             WHERE conversation_id = ?1 AND id > ?2 AND check_id IS NULL AND wake IS NULL
             ORDER BY id DESC LIMIT 1",
            [id, crate::compaction::reset_turn(conn, id)?],
            |r| r.get(0),
        )
        .optional()?;
    Ok(match how {
        Some(1) => Some(INTERRUPTED),
        Some(2) => Some(STOPPED),
        _ => None,
    })
}

/// Told to the model before a dictated message.
pub const DICTATED: &str =
    "[Dictated: spoken and transcribed, so a word may be misheard. Read it for what was meant.]";

/// A user message as the model sees it: Nuo's note, if one went with it,
/// then what was typed (or dictated, which it is told) and the files sent
/// with it (`(name, bytes)`). The same bytes when a turn sends it and when
/// later turns replay it.
pub fn user_content(
    note: Option<&str>,
    typed: &str,
    dictated: bool,
    files: &[(String, usize)],
) -> String {
    let typed = if dictated && !typed.trim().is_empty() {
        format!("{DICTATED}\n{typed}")
    } else {
        typed.to_string()
    };
    let message = if files.is_empty() {
        typed
    } else {
        with_uploads(&typed, files)
    };
    match note {
        Some(n) if message.is_empty() => n.to_string(),
        Some(n) => format!("{n}\n\n{message}"),
        None => message,
    }
}

/// What was typed, then the files sent with it, so the model knows to open them.
fn with_uploads(message: &str, files: &[(String, usize)]) -> String {
    let list = files
        .iter()
        .map(|(name, size)| format!("{name} ({})", human_size(*size)))
        .collect::<Vec<_>>()
        .join(", ");
    let note = format!(
        "[Files sent with this message: {list}. Open them with read_file; Python sees them in /work/data.]"
    );
    if message.trim().is_empty() {
        note
    } else {
        format!("{message}\n\n{note}")
    }
}

pub fn human_size(bytes: usize) -> String {
    match bytes {
        b if b >= 1_000_000 => format!("{:.1} MB", b as f64 / 1_000_000.0),
        b if b >= 1_000 => format!("{} KB", b / 1_000),
        b => format!("{b} bytes"),
    }
}

/// What the file reader already found in this conversation's files, by
/// digest: `(how, text)`.
pub fn file_texts(
    conn: &Connection,
    id: i64,
) -> rusqlite::Result<std::collections::HashMap<String, (String, String)>> {
    conn.prepare("SELECT digest, how, text FROM file_texts WHERE conversation_id = ?1")?
        .query_map([id], |r| Ok((r.get(0)?, (r.get(1)?, r.get(2)?))))?
        .collect()
}

/// A conversation's system prompt, as its last turn was sent it, and what
/// the model knows (see `notes`). None for a conversation from before
/// prompts were kept: its next turn freezes it.
pub fn frozen(conn: &Connection, id: i64) -> rusqlite::Result<Option<(String, Known)>> {
    let row: Option<(Option<String>, Option<String>)> = conn
        .query_row(
            "SELECT system_prompt, known FROM conversations WHERE id = ?1",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    Ok(match row {
        Some((Some(prompt), Some(known))) => {
            // Unreadable (it never should be): the model is told everything
            // again rather than the conversation failing every turn.
            let known = serde_json::from_str(&known).unwrap_or_else(|e| {
                tracing::error!(conversation = id, error = %e, "unreadable known state");
                Known::default()
            });
            Some((prompt, known))
        }
        _ => None,
    })
}

/// The system prompt a turn runs with, what the model knew as it started
/// (the note included), and the note sent before the user's message.
#[derive(Debug, Clone)]
pub struct Frozen {
    pub system_prompt: String,
    pub known: Known,
    pub note: Option<String>,
    /// What kind of conversation it was rendered for: a new one is stored as it.
    pub kind: Kind,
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
/// those that don't. Those from before it was last reset aren't among them.
/// Sizes are checked before any bytes are read, so a long conversation costs
/// no more memory than the budget.
pub fn earlier_files(
    conn: &Connection,
    id: i64,
    budget: usize,
) -> rusqlite::Result<(Vec<File>, Vec<String>)> {
    let (stored, left_out) = earlier_file_ids(conn, id, budget)?;
    let files = stored
        .into_iter()
        .map(|(name, file_id)| {
            let bytes = file_bytes(conn, file_id)?;
            Ok(File { name, bytes })
        })
        .collect::<rusqlite::Result<_>>()?;
    Ok((files, left_out))
}

/// A stored file's bytes.
pub fn file_bytes(conn: &Connection, file_id: i64) -> rusqlite::Result<Vec<u8>> {
    conn.query_row("SELECT bytes FROM files WHERE id = ?1", [file_id], |r| {
        r.get(0)
    })
}

/// The files [`earlier_files`] gives, as names and ids, none of them read.
#[allow(clippy::type_complexity)]
pub fn earlier_file_ids(
    conn: &Connection,
    id: i64,
    budget: usize,
) -> rusqlite::Result<(Vec<(String, i64)>, Vec<String>)> {
    let mut stmt = conn.prepare(
        "SELECT id, name, length(bytes) FROM files WHERE id IN
           (SELECT max(id) FROM files WHERE conversation_id = ?1 AND turn_id > ?2 GROUP BY name)
         ORDER BY id DESC",
    )?;
    let candidates: Vec<(i64, String, i64)> = stmt
        .query_map([id, crate::compaction::reset_turn(conn, id)?], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?))
        })?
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
        files.push((name, file_id));
    }
    Ok((files, left_out))
}

#[derive(Debug, Serialize)]
pub struct SavedTurn {
    pub conversation_id: i64,
    pub turn_id: i64,
    /// Ids of the turn's files, in the order of `Turn::files`.
    pub file_ids: Vec<i64>,
    /// The files sent with the message, as stored, in the order given.
    pub uploads: Vec<StoredFile>,
    /// The changes it proposed, waiting for the user.
    pub proposals: Vec<crate::proposals::Proposal>,
    /// The changes it made to memories.
    pub memory_changes: Vec<crate::memory::Change>,
    /// The changes it made to the user's skills.
    pub skill_changes: Vec<crate::user_skills::Change>,
}

/// What started a turn other than a message from the user. Its user
/// message is empty; the turn started with a note saying this instead.
#[derive(Debug, Clone)]
pub enum Woken {
    /// A check due (see `checks`), its run in the user's time zone.
    Check {
        id: i64,
        zone: crate::clock::Zone,
        what: String,
    },
    /// Threads' reports, in the main chat (see `tasks`).
    Reports { ids: Vec<i64>, text: String },
    /// The main chat's request, in a task's thread.
    Thread { run: i64, text: String },
}

impl Woken {
    pub fn kind(&self) -> &'static str {
        match self {
            Self::Check { .. } => "check",
            Self::Reports { .. } => "report",
            Self::Thread { .. } => "thread",
        }
    }

    /// What the app shows for it: the check's instruction, the reports, the request.
    pub fn text(&self) -> &str {
        match self {
            Self::Check { what, .. } => what,
            Self::Reports { text, .. } | Self::Thread { text, .. } => text,
        }
    }
}

/// Save a finished turn and the user message that started it, creating the
/// conversation when `conversation_id` is None, named `title` or, without
/// one, the message's first line. With it, the conversation's system prompt
/// (as the turn was sent it) and what the model knows now: what it knew
/// as the turn started, its own reads and writes, the proposals it made.
/// With `wake`, the turn was started by that rather than the user.
/// One transaction.
#[allow(clippy::too_many_arguments)]
pub fn save_turn(
    conn: &Connection,
    conversation_id: Option<i64>,
    user_message: &str,
    dictated: bool,
    uploads: &[File],
    title: Option<&str>,
    model: &str,
    started_at: i64,
    turn: &Turn,
    frozen: &Frozen,
    wake: Option<&Woken>,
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
                "INSERT INTO conversations (title, created_at, updated_at, computer)
                 VALUES (?1, ?2, ?2, ?3)",
                params![
                    title.map_or_else(
                        || match uploads.first() {
                            Some(f) if user_message.trim().is_empty() => f.name.clone(),
                            _ => title_from(user_message),
                        },
                        str::to_owned
                    ),
                    now,
                    frozen.kind == Kind::Computer
                ],
            )?;
            tx.last_insert_rowid()
        }
    };
    // The one it ran with: kept from the first turn, or rendered again after an update.
    tx.execute(
        "UPDATE conversations SET system_prompt = ?2 WHERE id = ?1 AND system_prompt IS NOT ?2",
        params![conversation_id, frozen.system_prompt],
    )?;
    // 1: for the user's next message; 2: the user stopped it.
    let interrupted = match turn.stop {
        StopReason::Interrupted => 1,
        StopReason::Stopped => 2,
        _ => 0,
    };
    let stop = if interrupted > 0 {
        StopReason::Done
    } else {
        turn.stop
    };
    let stop = serde_json::to_value(stop)
        .ok()
        .and_then(|v| v.as_str().map(str::to_owned))
        .unwrap_or_default();
    tx.execute(
        "INSERT INTO turns (conversation_id, model, stop, started_at, finished_at, model_calls,
                            prompt_tokens, completion_tokens, cost_usd, trace,
                            cached_tokens, cache_write_tokens, interrupted, empty)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14)",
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
            turn.usage.cached_tokens as i64,
            turn.usage.cache_write_tokens as i64,
            interrupted,
            turn.empty
                .as_ref()
                .map(|e| serde_json::to_string(e).expect("plain data")),
        ],
    )?;
    let turn_id = tx.last_insert_rowid();
    if let Some(w) = wake {
        tx.execute(
            "UPDATE turns SET wake = ?2, wake_text = ?3 WHERE id = ?1",
            params![turn_id, w.kind(), w.text()],
        )?;
        match w {
            Woken::Check { id, zone, .. } => crate::checks::ran(&tx, *id, turn_id, now, *zone)?,
            Woken::Reports { ids, .. } => crate::tasks::handled(&tx, ids, now)?,
            Woken::Thread { run, .. } => crate::tasks::thread_saved(&tx, *run, conversation_id)?,
        }
        // Written on Nuo's own, like a check's answer: unread until the app shows it.
        if !matches!(w, Woken::Check { .. }) {
            tx.execute(
                "UPDATE conversations SET unread = unread + 1 WHERE id = ?1",
                [conversation_id],
            )?;
        }
    }

    let mut insert = tx.prepare(
        "INSERT INTO messages (conversation_id, turn_id, role, content, tool_calls, tool_call_id, created_at, reasoning, note, dictated)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
    )?;
    insert.execute(params![
        conversation_id,
        turn_id,
        "user",
        user_message,
        None::<String>,
        None::<String>,
        started_at,
        None::<String>,
        frozen.note,
        dictated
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
            m.reasoning,
            None::<String>,
            false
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
    let mut known = frozen.known.clone();
    known.learn(&turn.seen);
    // One that is applied as soon as this is stored was said to be: only
    // its not being so is news to the model.
    let applies = crate::proposals::applies_itself(&turn.proposals);
    for p in &proposals {
        let told = match p.domain.as_str() {
            "calendar" if applies => "applied".into(),
            // What its call's result said, even if it was settled as it was stored.
            _ => "pending".into(),
        };
        known.proposals.insert(p.id, told);
        for old in &p.replaces {
            known.proposals.insert(*old, "replaced".into());
        }
    }
    tx.execute(
        "UPDATE conversations SET known = ?2 WHERE id = ?1",
        params![
            conversation_id,
            serde_json::to_string(&known).expect("plain data")
        ],
    )?;
    crate::memory::attach_to_turn(&tx, &turn.memory_versions, conversation_id, turn_id)?;
    let memory_changes = crate::memory::changes_in_turn(&tx, turn_id)?;
    crate::user_skills::attach_to_turn(&tx, &turn.skill_versions, conversation_id, turn_id)?;
    let skill_changes = crate::user_skills::changes_in_turn(&tx, turn_id)?;

    // Sent files first: a file a turn wrote under the same name is newer.
    let insert_file = |f: &File, uploaded: bool| -> rusqlite::Result<i64> {
        tx.execute(
            "INSERT INTO files (conversation_id, turn_id, name, media_type, bytes, created_at, uploaded)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
            params![
                conversation_id,
                turn_id,
                f.name,
                media_type(&f.name),
                f.bytes,
                now,
                uploaded
            ],
        )?;
        Ok(tx.last_insert_rowid())
    };
    let uploads = uploads
        .iter()
        .map(|f| {
            Ok(StoredFile {
                id: insert_file(f, true)?,
                turn_id,
                name: f.name.clone(),
                media_type: media_type(&f.name).to_string(),
                size: f.bytes.len() as i64,
                uploaded: true,
            })
        })
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let file_ids = turn
        .files
        .iter()
        .map(|f| insert_file(f, false))
        .collect::<rusqlite::Result<Vec<_>>>()?;
    for t in &turn.file_texts {
        tx.execute(
            "INSERT OR REPLACE INTO file_texts (conversation_id, digest, how, text, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![conversation_id, t.digest, t.how, t.text, now],
        )?;
    }
    tx.commit()?;
    Ok(SavedTurn {
        conversation_id,
        turn_id,
        file_ids,
        uploads,
        proposals,
        memory_changes,
        skill_changes,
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
    /// The user's main chat (see [`main_id`]); the rest are side chats.
    pub main: bool,
    /// Turns that scheduled checks ran since the user last read it.
    pub unread: i64,
    /// A thread: the task on Nuo's list it works on (see `tasks`).
    pub task_id: Option<i64>,
    /// Started on a computer: it has the calendar, the notes and the docs only.
    pub computer: bool,
}

const LIST: &str = "SELECT c.id, c.title, c.created_at, c.updated_at,
        COUNT(t.id), COALESCE(SUM(t.cost_usd), 0)
          + (SELECT COALESCE(SUM(cost_usd), 0) FROM compactions WHERE conversation_id = c.id),
        c.main, c.unread, c.task_id, c.computer
     FROM conversations c LEFT JOIN turns t ON t.conversation_id = c.id
     GROUP BY c.id ORDER BY c.updated_at DESC, c.id DESC";

/// Every conversation, most recently active first.
pub fn list(conn: &Connection) -> rusqlite::Result<Vec<ConversationSummary>> {
    let mut stmt = conn.prepare(LIST)?;
    stmt.query_map([], |r| {
        Ok(ConversationSummary {
            id: r.get(0)?,
            title: r.get(1)?,
            created_at: r.get(2)?,
            updated_at: r.get(3)?,
            turns: r.get(4)?,
            cost_usd: r.get(5)?,
            main: r.get(6)?,
            unread: r.get(7)?,
            task_id: r.get(8)?,
            computer: r.get(9)?,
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
    /// A user message the person spoke rather than typed.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub dictated: bool,
}

#[derive(Debug, Serialize)]
pub struct StoredTurn {
    pub id: i64,
    pub model: String,
    pub stop: String,
    /// Why, when `stop` is `empty`; not known for turns from before it was kept.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub empty: Option<crate::agent::EmptyAnswer>,
    pub started_at: i64,
    pub finished_at: i64,
    pub model_calls: i64,
    pub prompt_tokens: i64,
    pub completion_tokens: i64,
    pub cost_usd: f64,
    /// Prompt tokens read from the provider's cache, and written to it.
    pub cached_tokens: i64,
    pub cache_write_tokens: i64,
    pub trace: serde_json::Value,
    /// The scheduled check this turn ran (see `checks`): it started with the
    /// check's note, not a message from the user, whose message is empty.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub check_id: Option<i64>,
    /// What started it, if not the user: `check`, `report` (threads'
    /// reports, in the main chat) or `thread` (the main chat's request, in a
    /// task's thread); and that, as text.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub wake: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub wake_text: Option<String>,
}

#[derive(Debug, Serialize)]
pub struct StoredFile {
    pub id: i64,
    pub turn_id: i64,
    pub name: String,
    pub media_type: String,
    pub size: i64,
    /// Sent by the person with their message, rather than written by a turn.
    pub uploaded: bool,
}

#[derive(Debug, Serialize)]
pub struct Conversation {
    pub id: i64,
    pub title: String,
    /// The user's main chat (see [`main_id`]).
    pub main: bool,
    /// Turns that scheduled checks ran since the user last read it.
    pub unread: i64,
    /// A thread: the task on Nuo's list it works on (see `tasks`).
    pub task_id: Option<i64>,
    /// Started on a computer: it has the calendar, the notes and the docs only.
    pub computer: bool,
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
    /// Changes the model made to the user's skills in this conversation, each with its turn.
    pub skill_changes: Vec<crate::user_skills::Change>,
    /// Times its start was summarized, oldest first: the model sees the
    /// latest summary and the messages after its `through_message_id`.
    pub compactions: Vec<crate::compaction::Compaction>,
    /// Times the user reset it, oldest first: the model sees only the turns
    /// after the latest.
    pub resets: Vec<crate::compaction::Reset>,
    /// The scheduled checks its turns ran (each turn's `check_id`), finished
    /// ones included: what each was for.
    pub checks: Vec<crate::checks::Check>,
}

pub fn get(conn: &Connection, id: i64) -> rusqlite::Result<Option<Conversation>> {
    let Some((title, created_at, updated_at, main, unread, task_id, computer)) = conn
        .query_row(
            "SELECT title, created_at, updated_at, main, unread, task_id, computer FROM conversations
             WHERE id = ?1",
            [id],
            |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                    r.get(6)?,
                ))
            },
        )
        .optional()?
    else {
        return Ok(None);
    };

    let messages = conn
        .prepare(
            "SELECT id, turn_id, role, content, tool_calls, tool_call_id, created_at, reasoning, dictated
             FROM messages WHERE conversation_id = ?1 ORDER BY id",
        )?
        .query_map([id], |r| {
            let tool_calls: Option<String> = r.get(4)?;
            Ok(StoredMessage {
                id: r.get(0)?,
                turn_id: r.get(1)?,
                message: Message {
                    annotations: None,
                    parts: None,
                    role: r.get(2)?,
                    content: r.get(3)?,
                    tool_calls: tool_calls_column(4, tool_calls)?,
                    tool_call_id: r.get(5)?,
                    reasoning_details: None,
                    reasoning: r.get(7)?,
                },
                created_at: r.get(6)?,
                dictated: r.get(8)?,
            })
        })?
        .collect::<Result<_, _>>()?;

    let turns = conn
        .prepare(
            "SELECT id, model, CASE interrupted WHEN 1 THEN 'interrupted' WHEN 2 THEN 'stopped' ELSE stop END, started_at, finished_at, model_calls, prompt_tokens,
                    completion_tokens, cost_usd, trace, cached_tokens, cache_write_tokens, check_id,
                    wake, wake_text, empty
             FROM turns WHERE conversation_id = ?1 ORDER BY id",
        )?
        .query_map([id], |r| {
            let trace: String = r.get(9)?;
            let empty: Option<String> = r.get(15)?;
            Ok(StoredTurn {
                id: r.get(0)?,
                model: r.get(1)?,
                stop: r.get(2)?,
                empty: empty.and_then(|e| serde_json::from_str(&e).ok()),
                started_at: r.get(3)?,
                finished_at: r.get(4)?,
                model_calls: r.get(5)?,
                prompt_tokens: r.get(6)?,
                completion_tokens: r.get(7)?,
                cost_usd: r.get(8)?,
                cached_tokens: r.get(10)?,
                cache_write_tokens: r.get(11)?,
                trace: serde_json::from_str(&trace).unwrap_or_default(),
                check_id: r.get(12)?,
                wake: r.get(13)?,
                wake_text: r.get(14)?,
            })
        })?
        .collect::<Result<_, _>>()?;

    let files = conn
        .prepare(
            "SELECT id, turn_id, name, media_type, length(bytes), uploaded
             FROM files WHERE conversation_id = ?1 ORDER BY id",
        )?
        .query_map([id], |r| {
            Ok(StoredFile {
                id: r.get(0)?,
                turn_id: r.get(1)?,
                name: r.get(2)?,
                media_type: r.get(3)?,
                size: r.get(4)?,
                uploaded: r.get(5)?,
            })
        })?
        .collect::<Result<_, _>>()?;

    Ok(Some(Conversation {
        id,
        title,
        main,
        unread,
        task_id,
        computer,
        created_at,
        updated_at,
        messages,
        turns,
        files,
        // The one that took a replaced one's place is shown instead.
        proposals: crate::proposals::of_conversation(conn, id)?
            .into_iter()
            .filter(|p| p.status != "replaced")
            .collect(),
        memory_changes: crate::memory::changes_in_conversation(conn, id)?,
        skill_changes: crate::user_skills::changes_in_conversation(conn, id)?,
        checks: crate::checks::ran_in(conn, id)?,
        compactions: crate::compaction::of_conversation(conn, id)?,
        resets: crate::compaction::resets(conn, id)?,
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
/// `secure_delete` doesn't reach, and truncates the log. The main chat
/// isn't deleted (false).
pub fn delete(conn: &Connection, id: i64) -> rusqlite::Result<bool> {
    let deleted = conn.execute("DELETE FROM conversations WHERE id = ?1 AND main = 0", [id])? > 0;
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
        agent::{TraceStep, TurnUsage},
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

    /// Without one, deleting a conversation reads the whole table per turn.
    #[test]
    fn whatever_points_to_a_turn_is_indexed_by_it() {
        let c = db();
        let columns: Vec<(String, String)> = c
            .prepare(
                "SELECT m.name, f.\"from\" FROM sqlite_schema m, pragma_foreign_key_list(m.name) f
                 WHERE m.type = 'table' AND f.\"table\" = 'turns'",
            )
            .unwrap()
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert!(columns.len() >= 6, "{columns:?}");
        for (table, column) in columns {
            let indexed: bool = c
                .query_row(
                    "SELECT EXISTS (SELECT 1 FROM pragma_index_list(?1) l, pragma_index_info(l.name) i
                     WHERE i.seqno = 0 AND i.name = ?2 AND l.partial = 0)",
                    [&table, &column],
                    |r| r.get(0),
                )
                .unwrap();
            assert!(indexed, "{table}.{column} has no index");
        }
    }

    #[test]
    fn the_list_adds_up_turns_from_the_index() {
        let c = db();
        let plan: Vec<String> = c
            .prepare(&format!("EXPLAIN QUERY PLAN {LIST}"))
            .unwrap()
            .query_map([], |r| r.get(3))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert!(
            plan.iter()
                .any(|step| step.contains("t USING COVERING INDEX turns_conversation")),
            "{plan:?}"
        );
    }

    #[test]
    fn there_is_one_main_chat_and_it_isnt_deleted() {
        let c = db();
        assert_eq!(main_id(&c).unwrap(), None);
        let side = save_turn(
            &c,
            None,
            "hi",
            false,
            &[],
            None,
            "m",
            0,
            &turn("hello", vec![]),
            &plain(),
            None,
        )
        .unwrap()
        .conversation_id;
        let main = open_main(&c).unwrap();
        assert_eq!(open_main(&c).unwrap(), main, "opened once");
        assert!(is_main(&c, main).unwrap() && !is_main(&c, side).unwrap());
        // The database itself allows one.
        assert!(
            c.execute(
                "INSERT INTO conversations (title, created_at, updated_at, main) VALUES ('x', 0, 0, 1)",
                [],
            )
            .is_err()
        );
        let listed = list(&c).unwrap();
        assert_eq!(
            listed.iter().map(|s| (s.id, s.main)).collect::<Vec<_>>(),
            [(main, true), (side, false)]
        );
        let shown = get(&c, main).unwrap().unwrap();
        assert!(shown.main && shown.messages.is_empty());
        assert_eq!(shown.title, MAIN_TITLE);
        assert!(!delete(&c, main).unwrap());
        assert!(exists(&c, main).unwrap());
        assert!(delete(&c, side).unwrap());
    }

    #[test]
    fn unreadable_tool_calls_are_an_error_not_a_silent_gap() {
        let c = db();
        let id = save_turn(
            &c,
            None,
            "hi",
            false,
            &[],
            None,
            "m",
            0,
            &turn("hello", vec![]),
            &plain(),
            None,
        )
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

    /// A turn's frozen state, for tests that don't look at it.
    fn plain() -> Frozen {
        Frozen {
            system_prompt: "prompt".into(),
            known: Known::default(),
            note: None,
            kind: Kind::Side,
        }
    }

    fn turn(reply: &str, files: Vec<File>) -> Turn {
        Turn {
            messages: vec![
                Message {
                    annotations: None,
                    parts: None,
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
                    parts: None,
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
            empty: None,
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
                ..TurnUsage::default()
            },
            files,
            skills_loaded: vec![],
            proposals: vec![],
            memory_versions: vec![],
            skill_versions: vec![],
            seen: vec![],
            file_texts: vec![],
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
        let id = save_turn(&c, None, "hi", false, &[], None, "m", 0, &t, &plain(), None)
            .unwrap()
            .conversation_id;
        // Loading it again later changes nothing.
        save_turn(
            &c,
            Some(id),
            "again",
            false,
            &[],
            None,
            "m",
            1,
            &t,
            &plain(),
            None,
        )
        .unwrap();
        let other = save_turn(
            &c,
            None,
            "x",
            false,
            &[],
            None,
            "m",
            0,
            &turn("ok", vec![]),
            &plain(),
            None,
        )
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

    /// Approving the old version while the new one is being made must not
    /// leave the new one waiting: approving it too would apply both.
    #[test]
    fn a_correction_of_what_was_approved_meanwhile_is_dropped() {
        for (meanwhile, status) in [("applied", "failed"), ("rejected", "pending")] {
            let c = db();
            let mut t = turn("ok", vec![]);
            let save = |id, t: &Turn| {
                save_turn(&c, id, "hi", false, &[], None, "m", 0, t, &plain(), None).unwrap()
            };
            let proposed = |replaces| crate::proposals::Proposed {
                id: crate::proposals::reserve_id(&c).unwrap(),
                call_id: "c1".into(),
                summary: "Add rent".into(),
                changes: crate::proposals::Batch::Finance(vec![]),
                view: serde_json::json!({}),
                replaces,
            };
            t.proposals = vec![proposed(vec![])];
            let first = save(None, &t);
            let old = first.proposals[0].id;
            c.execute("UPDATE proposals SET status = ?1", [meanwhile])
                .unwrap();
            t.proposals = vec![proposed(vec![old])];
            let id = first.conversation_id;
            let new = save(Some(id), &t).proposals.remove(0);
            assert_eq!((new.status.as_str(), &new.replaces[..]), (status, &[][..]));
            assert_eq!(new, crate::proposals::get(&c, new.id).unwrap().unwrap());
            let was = crate::proposals::get(&c, old).unwrap().unwrap();
            assert_eq!(was.status, meanwhile);
            // Its call said it waits: that it doesn't is still to be told.
            let (_, known) = frozen(&c, id).unwrap().unwrap();
            assert_eq!(known.proposals[&new.id], "pending");
        }
    }

    #[test]
    fn a_proposals_status_replaces_only_its_own_call_result() {
        let c = db();
        let mut t = turn("ok", vec![]);
        t.proposals = vec![crate::proposals::Proposed {
            id: crate::proposals::reserve_id(&c).unwrap(),
            call_id: "c1".into(),
            summary: "s".into(),
            changes: crate::proposals::Batch::Finance(vec![]),
            view: serde_json::json!({}),
            replaces: vec![],
        }];
        let id = save_turn(&c, None, "a", false, &[], None, "m", 0, &t, &plain(), None)
            .unwrap()
            .conversation_id;
        // The next turn's call reuses the id "c1", for another tool.
        save_turn(
            &c,
            Some(id),
            "b",
            false,
            &[],
            None,
            "m",
            1,
            &turn("ok", vec![]),
            &plain(),
            None,
        )
        .unwrap();
        // As a conversation from before prompts were frozen: its proposals
        // show their status as it is.
        c.execute(
            "UPDATE conversations SET system_prompt = NULL, known = NULL",
            [],
        )
        .unwrap();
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

    /// A frozen conversation replays what was sent: its notes before the
    /// user's messages, and its calls' results as they were, however the
    /// user decides on a proposal since (a note tells the model that).
    #[test]
    fn a_frozen_conversation_replays_what_was_sent() {
        let c = db();
        let mut t = turn("ok", vec![]);
        t.proposals = vec![crate::proposals::Proposed {
            id: crate::proposals::reserve_id(&c).unwrap(),
            call_id: "c1".into(),
            summary: "s".into(),
            changes: crate::proposals::Batch::Finance(vec![]),
            view: serde_json::json!({}),
            replaces: vec![],
        }];
        t.seen = vec![crate::notes::Seen::Wrote {
            id: 3,
            summary: "Rent".into(),
            text: Some(crate::notes::digest("800")),
        }];
        let first = Frozen {
            system_prompt: "The prompt.".into(),
            known: Known::at_start("Monday 2026-12-14", &[], &[], &[]),
            note: None,
            kind: Kind::Side,
        };
        let saved = save_turn(&c, None, "a", false, &[], None, "m", 0, &t, &first, None).unwrap();
        let id = saved.conversation_id;
        let pid = saved.proposals[0].id;
        let (prompt, known) = frozen(&c, id).unwrap().unwrap();
        assert_eq!(prompt, "The prompt.");
        assert_eq!(known.proposals[&pid], "pending");
        assert_eq!(known.memories[&3].summary, "Rent");

        c.execute("UPDATE proposals SET status = 'applied'", [])
            .unwrap();
        let second = Frozen {
            system_prompt: "The prompt, updated.".into(),
            note: Some("[System: Today is now Tuesday 2026-12-15.]".into()),
            ..first
        };
        save_turn(
            &c,
            Some(id),
            "b",
            false,
            &[],
            None,
            "m",
            1,
            &turn("ok", vec![]),
            &second,
            None,
        )
        .unwrap();
        // The prompt kept is the one the last turn ran with.
        assert_eq!(frozen(&c, id).unwrap().unwrap().0, "The prompt, updated.");

        let h = history(&c, id).unwrap();
        let users: Vec<_> = h
            .iter()
            .filter(|m| m.role == "user")
            .map(|m| m.content.clone().unwrap())
            .collect();
        assert_eq!(
            users,
            ["a", "[System: Today is now Tuesday 2026-12-15.]\n\nb"]
        );
        let first_result = h.iter().find(|m| m.role == "tool").unwrap();
        assert_eq!(first_result.content.as_deref(), Some("{\"stdout\":\"42\"}"));
        // The app shows what the user typed, not the note.
        let shown = get(&c, id).unwrap().unwrap();
        assert!(
            serde_json::to_string(&shown)
                .unwrap()
                .contains("\"content\":\"b\"")
        );
        assert!(!serde_json::to_string(&shown).unwrap().contains("System:"));
    }

    /// A conversation from before prompts were frozen keeps showing its
    /// proposals as they stood when it was frozen.
    #[test]
    fn an_older_conversation_is_frozen_as_it_stands() {
        let c = db();
        let mut t = turn("ok", vec![]);
        t.proposals = vec![crate::proposals::Proposed {
            id: crate::proposals::reserve_id(&c).unwrap(),
            call_id: "c1".into(),
            summary: "s".into(),
            changes: crate::proposals::Batch::Finance(vec![]),
            view: serde_json::json!({}),
            replaces: vec![],
        }];
        let id = save_turn(&c, None, "a", false, &[], None, "m", 0, &t, &plain(), None)
            .unwrap()
            .conversation_id;
        c.execute_batch(
            "UPDATE conversations SET system_prompt = NULL, known = NULL;
             UPDATE proposals SET status = 'applied', record_id = 7;",
        )
        .unwrap();
        let before = history(&c, id).unwrap();
        assert!(
            before[2]
                .content
                .as_deref()
                .unwrap()
                .contains("\"record\":7")
        );
        let proposals = crate::proposals::of_conversation(&c, id).unwrap();
        let freeze = Frozen {
            system_prompt: "p".into(),
            known: Known::at_start("Monday 2026-12-14", &[], &[], &proposals),
            note: None,
            kind: Kind::Side,
        };
        save_turn(
            &c,
            Some(id),
            "b",
            false,
            &[],
            None,
            "m",
            1,
            &turn("ok", vec![]),
            &freeze,
            None,
        )
        .unwrap();
        c.execute("UPDATE proposals SET status = 'reverted'", [])
            .unwrap();
        let after = history(&c, id).unwrap();
        // The same bytes for what was there before, reverted or not.
        assert_eq!(
            serde_json::to_string(&before[..before.len()]).unwrap(),
            serde_json::to_string(&after[..before.len()]).unwrap()
        );
        assert!(
            after[2]
                .content
                .as_deref()
                .unwrap()
                .contains("\"status\":\"applied\""),
            "{:?}",
            after[2].content
        );
    }

    #[test]
    fn turns_round_trip_into_history() {
        let c = db();
        let first = save_turn(
            &c,
            None,
            "What is 6 × 7?\nThanks",
            false,
            &[],
            None,
            "m",
            1,
            &turn("42", vec![]),
            &plain(),
            None,
        )
        .unwrap();
        let id = first.conversation_id;
        let second = save_turn(
            &c,
            Some(id),
            "And doubled?",
            false,
            &[],
            None,
            "m",
            2,
            &turn("84", vec![]),
            &plain(),
            None,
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
    fn an_empty_turn_keeps_why_and_its_reasoning() {
        let c = db();
        let why = crate::agent::EmptyAnswer {
            why: crate::agent::EmptyWhy::Blocked,
            finish_reason: Some("content_filter".into()),
            native_finish_reason: Some("refusal".into()),
            reasoning: Some("Should I?".into()),
        };
        let t = Turn {
            messages: vec![],
            reply: None,
            stop: StopReason::Empty,
            empty: Some(why.clone()),
            ..turn("", vec![])
        };
        let saved = save_turn(
            &c,
            None,
            "Hello?",
            false,
            &[],
            None,
            "m",
            1,
            &t,
            &plain(),
            None,
        )
        .unwrap();
        let conv = get(&c, saved.conversation_id).unwrap().unwrap();
        assert_eq!(conv.turns[0].stop, "empty");
        assert_eq!(conv.turns[0].empty.as_ref(), Some(&why));
        // The model never sees it: only the user's message is in the history.
        let sent = history(&c, saved.conversation_id).unwrap();
        assert_eq!(sent.len(), 1);
        assert_eq!(sent[0].role, "user");
    }

    #[test]
    fn files_keep_their_newest_version() {
        let c = db();
        let s1 = save_turn(
            &c,
            None,
            "a",
            false,
            &[],
            None,
            "m",
            1,
            &turn("ok", vec![file("a.csv", b"1"), file("c.png", b"png")]),
            &plain(),
            None,
        )
        .unwrap();
        let id = s1.conversation_id;
        save_turn(
            &c,
            Some(id),
            "b",
            false,
            &[],
            None,
            "m",
            2,
            &turn("ok", vec![file("a.csv", b"2")]),
            &plain(),
            None,
        )
        .unwrap();
        let (latest, left_out) = earlier_files(&c, id, usize::MAX).unwrap();
        assert!(left_out.is_empty());
        assert_eq!(latest, vec![file("a.csv", b"2"), file("c.png", b"png")]);
        save_turn(
            &c,
            Some(id),
            "c",
            false,
            &[],
            None,
            "m",
            3,
            &turn("ok", vec![file("c.png", b"png2")]),
            &plain(),
            None,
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
            false,
            &[],
            None,
            "m",
            1,
            &turn("ok", vec![file("a.csv", b"1")]),
            &plain(),
            None,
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
    fn sent_files_get_safe_unique_names_that_say_their_type() {
        let mut taken = std::collections::BTreeSet::from(["payslip.pdf".to_string()]);
        let mut name = |raw: &str, ty: &str| upload_name(raw, ty, &mut taken);
        assert_eq!(name("payslip.pdf", "application/pdf"), "payslip-2.pdf");
        assert_eq!(name("payslip.pdf", "application/pdf"), "payslip-3.pdf");
        assert_eq!(
            name("Receita Farmácia.JPEG", "image/jpeg"),
            "Receita_Farmacia.jpeg"
        );
        assert_eq!(name("scan", "application/pdf"), "scan.pdf");
        assert_eq!(
            name("statement.bin", "application/pdf"),
            "statement_bin.pdf"
        );
        assert_eq!(name("../../etc/passwd", "text/plain"), "passwd.txt");
        assert_eq!(name(".hidden.csv", "text/csv"), "hidden.csv");
        assert_eq!(name("日本.png", "image/png"), "file.png");
        assert_eq!(name("", "image/png"), "file-2.png");
        assert_eq!(name("notes.xlsx", "application/vnd.ms-excel"), "notes.xlsx");
        let long = name(&format!("{}.pdf", "a".repeat(300)), "application/pdf");
        assert_eq!(long.len(), 100);
        for n in &taken {
            assert!(crate::python::valid_file_name(n), "{n}");
        }
        assert_eq!(media_type("Receita_Farmacia.jpeg"), "image/jpeg");
    }

    #[test]
    fn sent_files_are_listed_for_the_model_and_kept_apart() {
        let c = db();
        let uploads = vec![file("receipt.jpg", &[1, 2, 3])];
        let mut t = turn("ok", vec![file("chart.png", &[9])]);
        t.file_texts = vec![crate::agent::read_file::FileText {
            digest: "d1".into(),
            how: "vision".into(),
            text: "Total 27.15".into(),
        }];
        let saved = save_turn(
            &c,
            None,
            "",
            false,
            &uploads,
            None,
            "m",
            0,
            &t,
            &plain(),
            None,
        )
        .unwrap();
        assert_eq!(saved.uploads.len(), 1);
        assert!(saved.uploads[0].uploaded);
        // Named from its file when nothing was typed and no title came.
        assert_eq!(list(&c).unwrap()[0].title, "receipt.jpg");
        let id = saved.conversation_id;
        let h = history(&c, id).unwrap();
        assert_eq!(
            h[0].content.as_deref(),
            Some(
                "[Files sent with this message: receipt.jpg (3 bytes). Open them with read_file; Python sees them in /work/data.]"
            )
        );
        let conv = get(&c, id).unwrap().unwrap();
        let sent: Vec<_> = conv
            .files
            .iter()
            .map(|f| (f.name.as_str(), f.uploaded))
            .collect();
        assert_eq!(sent, [("receipt.jpg", true), ("chart.png", false)]);
        assert_eq!(
            file_texts(&c, id).unwrap()["d1"],
            ("vision".to_string(), "Total 27.15".to_string())
        );
        assert_eq!(
            file_names(&c, id).unwrap().into_iter().collect::<Vec<_>>(),
            ["chart.png", "receipt.jpg"]
        );
        // Gone with the conversation.
        delete(&c, id).unwrap();
        assert!(file_texts(&c, id).unwrap().is_empty());
    }

    #[test]
    fn titles_are_one_short_line() {
        assert_eq!(title_from("\n  hello  \nworld"), "hello");
        let long = "x".repeat(100);
        assert_eq!(title_from(&long).chars().count(), 81);
    }
}
