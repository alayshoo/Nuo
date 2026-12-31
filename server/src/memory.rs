//! Memories: plain text the model keeps across conversations, each with a
//! one-line summary. The system prompt lists the summaries (pinned
//! memories in full); the model reads the rest when it needs them.
//!
//! The model changes memories without asking, but every change is a new
//! version, kept with the conversation and turn that made it, so the app
//! can show what changed and the user can edit, revert or delete any
//! memory. Stored in the chat vault; deleting a conversation keeps its
//! memories (the versions just lose their link to it).

use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;

/// Applied by the chat vault (see `chat::MIGRATIONS`).
pub const MIGRATION: &str = "
CREATE TABLE memories (
    id INTEGER PRIMARY KEY,
    text TEXT NOT NULL,
    summary TEXT NOT NULL,
    -- Shown in full in every conversation, not just its summary.
    pinned INTEGER NOT NULL DEFAULT 0 CHECK (pinned IN (0, 1)),
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    -- Deleted memories are kept, with their versions, until purged.
    deleted_at INTEGER
);

-- Every state a memory has been in, newest last: what each change left.
CREATE TABLE memory_versions (
    id INTEGER PRIMARY KEY,
    memory_id INTEGER NOT NULL REFERENCES memories(id) ON DELETE CASCADE,
    text TEXT NOT NULL,
    summary TEXT NOT NULL,
    pinned INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1)),
    author TEXT NOT NULL CHECK (author IN ('agent', 'user')),
    conversation_id INTEGER REFERENCES conversations(id) ON DELETE SET NULL,
    turn_id INTEGER REFERENCES turns(id) ON DELETE SET NULL,
    at INTEGER NOT NULL
);
CREATE INDEX memory_versions_memory ON memory_versions(memory_id, id);
CREATE INDEX memory_versions_turn ON memory_versions(turn_id);
";

/// Whether the chats started on a computer have it: the user's to say, on
/// the phone. The model is never told, and can't ask for it.
pub const COMPUTERS_MIGRATION: &str = "
ALTER TABLE memories ADD COLUMN computers INTEGER NOT NULL DEFAULT 0 CHECK (computers IN (0, 1));
ALTER TABLE user_skills ADD COLUMN computers INTEGER NOT NULL DEFAULT 0 CHECK (computers IN (0, 1));
";

/// Live memories at most: past this the model is told to merge.
pub const MAX_MEMORIES: usize = 50;
pub const MAX_TEXT_CHARS: usize = 4000;
pub const MAX_SUMMARY_CHARS: usize = 150;
/// Pinned memories are in every request in full, so they stay short.
pub const MAX_PINNED_CHARS: usize = 2000;

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Memory {
    pub id: i64,
    pub text: String,
    pub summary: String,
    pub pinned: bool,
    pub created_at: i64,
    pub updated_at: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub deleted_at: Option<i64>,
    /// The chats started on a computer have it too.
    pub computers: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Version {
    pub id: i64,
    pub memory_id: i64,
    pub text: String,
    pub summary: String,
    pub pinned: bool,
    pub deleted: bool,
    /// `agent` or `user`.
    pub author: String,
    pub conversation_id: Option<i64>,
    pub turn_id: Option<i64>,
    pub at: i64,
}

/// A change to a memory, as the chat shows it.
#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Change {
    pub memory_id: i64,
    pub version_id: i64,
    /// `created`, `updated` or `deleted`.
    pub action: String,
    pub summary: String,
    pub author: String,
    pub conversation_id: Option<i64>,
    pub turn_id: Option<i64>,
    pub at: i64,
    /// Whether computers' chats have it, as the switch is now.
    pub computers: bool,
}

#[derive(Debug, thiserror::Error)]
pub enum MemoryError {
    #[error("{0}")]
    Invalid(String),
    #[error("no such memory")]
    NotFound,
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

/// Who changed a memory, and from where.
#[derive(Debug, Clone, Copy)]
pub struct By {
    pub author: Author,
    pub conversation_id: Option<i64>,
    pub reach: Reach,
}

/// Which memories and user's skills there are, from where they're asked for.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Reach {
    All,
    /// In a chat started on a computer: those the user lets computers see,
    /// and those made in such a chat. The others are as if they didn't exist.
    Computers,
}

impl Reach {
    pub fn has(self, computers: bool) -> bool {
        self == Reach::All || computers
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Author {
    Agent,
    User,
}

impl By {
    pub fn user() -> Self {
        Self {
            author: Author::User,
            conversation_id: None,
            reach: Reach::All,
        }
    }
}

const SELECT: &str =
    "SELECT id, text, summary, pinned, created_at, updated_at, deleted_at, computers FROM memories";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Memory> {
    Ok(Memory {
        id: r.get(0)?,
        text: r.get(1)?,
        summary: r.get(2)?,
        pinned: r.get(3)?,
        created_at: r.get(4)?,
        updated_at: r.get(5)?,
        deleted_at: r.get(6)?,
        computers: r.get(7)?,
    })
}

/// Live memories, oldest first.
pub fn list(conn: &Connection) -> rusqlite::Result<Vec<Memory>> {
    conn.prepare(&format!("{SELECT} WHERE deleted_at IS NULL ORDER BY id"))?
        .query_map([], row)?
        .collect()
}

/// Live memories within `reach`, oldest first.
pub fn list_in(conn: &Connection, reach: Reach) -> rusqlite::Result<Vec<Memory>> {
    let mut all = list(conn)?;
    all.retain(|m| reach.has(m.computers));
    Ok(all)
}

/// Deleted memories not yet purged, most recently deleted first.
pub fn deleted(conn: &Connection) -> rusqlite::Result<Vec<Memory>> {
    conn.prepare(&format!(
        "{SELECT} WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC"
    ))?
    .query_map([], row)?
    .collect()
}

/// A memory, deleted or not.
pub fn get(conn: &Connection, id: i64) -> rusqlite::Result<Option<Memory>> {
    conn.query_row(&format!("{SELECT} WHERE id = ?1"), [id], row)
        .optional()
}

/// A live memory within `reach`.
pub fn get_live(conn: &Connection, id: i64, reach: Reach) -> rusqlite::Result<Option<Memory>> {
    Ok(get(conn, id)?.filter(|m| m.deleted_at.is_none() && reach.has(m.computers)))
}

pub fn versions(conn: &Connection, id: i64) -> rusqlite::Result<Vec<Version>> {
    conn.prepare(
        "SELECT id, memory_id, text, summary, pinned, deleted, author, conversation_id, turn_id, at
         FROM memory_versions WHERE memory_id = ?1 ORDER BY id",
    )?
    .query_map([id], |r| {
        Ok(Version {
            id: r.get(0)?,
            memory_id: r.get(1)?,
            text: r.get(2)?,
            summary: r.get(3)?,
            pinned: r.get(4)?,
            deleted: r.get(5)?,
            author: r.get(6)?,
            conversation_id: r.get(7)?,
            turn_id: r.get(8)?,
            at: r.get(9)?,
        })
    })?
    .collect()
}

fn check_text(text: &str) -> Result<String, MemoryError> {
    let t = text.trim();
    if t.is_empty() || t.chars().count() > MAX_TEXT_CHARS {
        return Err(MemoryError::Invalid(format!(
            "text must be 1 to {MAX_TEXT_CHARS} characters"
        )));
    }
    if t.chars().any(|c| c.is_control() && c != '\n' && c != '\t') {
        return Err(MemoryError::Invalid("text has control characters".into()));
    }
    Ok(t.to_string())
}

fn check_summary(summary: &str) -> Result<String, MemoryError> {
    let s = summary.trim();
    if s.is_empty() || s.chars().count() > MAX_SUMMARY_CHARS || s.chars().any(char::is_control) {
        return Err(MemoryError::Invalid(format!(
            "summary must be one line of 1 to {MAX_SUMMARY_CHARS} characters"
        )));
    }
    Ok(s.to_string())
}

/// What a memory should become; None keeps the current value.
#[derive(Debug, Default)]
pub struct Edit {
    pub text: Option<String>,
    pub summary: Option<String>,
    pub pinned: Option<bool>,
    /// Whether the chats started on a computer have it: the user's to say.
    pub computers: Option<bool>,
}

/// Create a memory (`id` None) or change a live one. Returns it as saved
/// and the id of the version this made; which chats have it isn't kept in
/// its versions, so a change to that alone makes none (the id is the last's).
pub fn write(
    conn: &Connection,
    id: Option<i64>,
    edit: Edit,
    by: By,
    now: i64,
) -> Result<(Memory, i64), MemoryError> {
    let tx = conn.unchecked_transaction()?;
    let current = match id {
        Some(id) => Some(get_live(conn, id, by.reach)?.ok_or(MemoryError::NotFound)?),
        None => None,
    };
    let text = match (&edit.text, &current) {
        (Some(t), _) => check_text(t)?,
        (None, Some(m)) => m.text.clone(),
        (None, None) => return Err(MemoryError::Invalid("text is required".into())),
    };
    let summary = match (&edit.summary, &current) {
        (Some(s), _) => check_summary(s)?,
        (None, Some(m)) => m.summary.clone(),
        (None, None) => return Err(MemoryError::Invalid("summary is required".into())),
    };
    let pinned = edit
        .pinned
        .or(current.as_ref().map(|m| m.pinned))
        .unwrap_or(false);
    if current.is_none() && list(conn)?.len() >= MAX_MEMORIES {
        // The count takes in memories a computer's chat isn't to know of.
        if by.reach == Reach::Computers {
            return Err(MemoryError::Invalid(
                "there is no room for another memory: change one that fits instead".into(),
            ));
        }
        return Err(MemoryError::Invalid(format!(
            "there are already {MAX_MEMORIES} memories: merge related ones or delete stale ones first"
        )));
    }
    if pinned {
        check_pinned(conn, id.unwrap_or(0), &text, by.reach)?;
    }
    let computers = edit.computers.unwrap_or(match &current {
        Some(m) => m.computers,
        None => by.reach == Reach::Computers,
    });
    if let Some(m) = &current
        && m.computers != computers
    {
        conn.execute(
            "UPDATE memories SET computers = ?2 WHERE id = ?1",
            params![m.id, computers],
        )?;
        if (&m.text, &m.summary, m.pinned) == (&text, &summary, pinned) {
            let version = versions(conn, m.id)?.last().map_or(0, |v| v.id);
            tx.commit()?;
            return Ok((get(conn, m.id)?.expect("just written"), version));
        }
    }
    let id = match current {
        Some(m) => {
            conn.execute(
                "UPDATE memories SET text = ?2, summary = ?3, pinned = ?4, updated_at = ?5 WHERE id = ?1",
                params![m.id, text, summary, pinned, now],
            )?;
            m.id
        }
        None => {
            conn.execute(
                "INSERT INTO memories (text, summary, pinned, created_at, updated_at, computers)
                 VALUES (?1, ?2, ?3, ?4, ?4, ?5)",
                params![text, summary, pinned, now, computers],
            )?;
            conn.last_insert_rowid()
        }
    };
    let version = add_version(conn, id, false, by, now)?;
    tx.commit()?;
    Ok((get(conn, id)?.expect("just written"), version))
}

/// Pinned memories go in full into every request, so together they stay short.
fn check_pinned(conn: &Connection, id: i64, text: &str, reach: Reach) -> Result<(), MemoryError> {
    let others: usize = list(conn)?
        .iter()
        .filter(|m| m.pinned && m.id != id)
        .map(|m| m.text.chars().count())
        .sum();
    if others + text.chars().count() > MAX_PINNED_CHARS {
        // It may be others it can't see that take up the room.
        if reach == Reach::Computers {
            return Err(MemoryError::Invalid(
                "this can't be pinned: save it unpinned".into(),
            ));
        }
        return Err(MemoryError::Invalid(format!(
            "pinned memories are shown in full every time, so together they stay under {MAX_PINNED_CHARS} characters: shorten or unpin one"
        )));
    }
    Ok(())
}

/// Delete a live memory (it can be restored from its versions). Returns
/// the id of the version this made.
pub fn delete(conn: &Connection, id: i64, by: By, now: i64) -> Result<i64, MemoryError> {
    let tx = conn.unchecked_transaction()?;
    if get_live(conn, id, by.reach)?.is_none() {
        return Err(MemoryError::NotFound);
    }
    if conn.execute(
        "UPDATE memories SET deleted_at = ?2, updated_at = ?2 WHERE id = ?1 AND deleted_at IS NULL",
        params![id, now],
    )? == 0
    {
        return Err(MemoryError::NotFound);
    }
    let version = add_version(conn, id, true, by, now)?;
    tx.commit()?;
    Ok(version)
}

/// Put a memory back as it was in one of its versions (deleted or not),
/// as a new version by the user.
pub fn restore(
    conn: &Connection,
    id: i64,
    version_id: i64,
    now: i64,
) -> Result<Memory, MemoryError> {
    let v = versions(conn, id)?
        .into_iter()
        .find(|v| v.id == version_id)
        .ok_or(MemoryError::NotFound)?;
    if v.deleted {
        // Already deleted: nothing to do.
        if get(conn, id)?.is_some_and(|m| m.deleted_at.is_some()) {
            return get(conn, id)?.ok_or(MemoryError::NotFound);
        }
        delete(conn, id, By::user(), now)?;
        return get(conn, id)?.ok_or(MemoryError::NotFound);
    }
    let tx = conn.unchecked_transaction()?;
    let was_deleted = get(conn, id)?
        .ok_or(MemoryError::NotFound)?
        .deleted_at
        .is_some();
    if was_deleted && list(conn)?.len() >= MAX_MEMORIES {
        return Err(MemoryError::Invalid(format!(
            "there are already {MAX_MEMORIES} memories"
        )));
    }
    if v.pinned {
        check_pinned(conn, id, &v.text, Reach::All)?;
    }
    conn.execute(
        "UPDATE memories SET text = ?2, summary = ?3, pinned = ?4, updated_at = ?5, deleted_at = NULL
         WHERE id = ?1",
        params![id, v.text, v.summary, v.pinned, now],
    )?;
    add_version(conn, id, false, By::user(), now)?;
    tx.commit()?;
    Ok(get(conn, id)?.expect("exists"))
}

/// Remove a memory and all its versions for good.
pub fn purge(conn: &Connection, id: i64) -> rusqlite::Result<bool> {
    Ok(conn.execute("DELETE FROM memories WHERE id = ?1", [id])? > 0)
}

fn add_version(
    conn: &Connection,
    id: i64,
    deleted: bool,
    by: By,
    now: i64,
) -> rusqlite::Result<i64> {
    conn.execute(
        "INSERT INTO memory_versions (memory_id, text, summary, pinned, deleted, author, conversation_id, at)
         SELECT id, text, summary, pinned, ?2, ?3, ?4, ?5 FROM memories WHERE id = ?1",
        params![
            id,
            deleted,
            match by.author {
                Author::Agent => "agent",
                Author::User => "user",
            },
            by.conversation_id,
            now
        ],
    )?;
    Ok(conn.last_insert_rowid())
}

/// Tie versions the model made during a turn to it, once the turn is saved
/// (a new conversation has no id until then).
pub fn attach_to_turn(
    conn: &Connection,
    version_ids: &[i64],
    conversation_id: i64,
    turn_id: i64,
) -> rusqlite::Result<()> {
    for v in version_ids {
        conn.execute(
            "UPDATE memory_versions SET conversation_id = ?2, turn_id = ?3 WHERE id = ?1",
            params![v, conversation_id, turn_id],
        )?;
    }
    Ok(())
}

const CHANGES: &str = "
SELECT v.memory_id, v.id,
       CASE WHEN v.deleted = 1 THEN 'deleted'
            WHEN v.id = (SELECT min(id) FROM memory_versions f WHERE f.memory_id = v.memory_id)
                 THEN 'created'
            ELSE 'updated' END,
       v.summary, v.author, v.conversation_id, v.turn_id, v.at,
       coalesce((SELECT computers FROM memories WHERE id = v.memory_id AND deleted_at IS NULL), 0)
FROM memory_versions v";

fn change(r: &rusqlite::Row<'_>) -> rusqlite::Result<Change> {
    Ok(Change {
        memory_id: r.get(0)?,
        version_id: r.get(1)?,
        action: r.get(2)?,
        summary: r.get(3)?,
        author: r.get(4)?,
        conversation_id: r.get(5)?,
        turn_id: r.get(6)?,
        at: r.get(7)?,
        computers: r.get(8)?,
    })
}

/// Changes the model made in a conversation, in order.
pub fn changes_in_conversation(conn: &Connection, id: i64) -> rusqlite::Result<Vec<Change>> {
    conn.prepare(&format!(
        "{CHANGES} WHERE v.conversation_id = ?1 ORDER BY v.id"
    ))?
    .query_map([id], change)?
    .collect()
}

/// Changes made in one turn.
pub fn changes_in_turn(conn: &Connection, turn_id: i64) -> rusqlite::Result<Vec<Change>> {
    conn.prepare(&format!("{CHANGES} WHERE v.turn_id = ?1 ORDER BY v.id"))?
        .query_map([turn_id], change)?
        .collect()
}

/// The latest changes to any memory, newest first: what the agent has
/// been doing with its memory, wherever it did it.
pub fn recent_changes(conn: &Connection, limit: u32) -> rusqlite::Result<Vec<Change>> {
    conn.prepare(&format!("{CHANGES} ORDER BY v.id DESC LIMIT ?1"))?
        .query_map([limit], change)?
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("PRAGMA foreign_keys = ON").unwrap();
        for m in crate::chat::MIGRATIONS {
            c.execute_batch(m).unwrap();
        }
        c
    }

    fn agent() -> By {
        By {
            author: Author::Agent,
            conversation_id: None,
            reach: Reach::All,
        }
    }

    fn new(text: &str, summary: &str) -> Edit {
        Edit {
            text: Some(text.into()),
            summary: Some(summary.into()),
            pinned: None,
            computers: None,
        }
    }

    #[test]
    fn every_change_is_a_version_and_any_can_be_restored() {
        let c = db();
        let (m, v1) = write(&c, None, new("Paid on the 25th.", "Pay day"), agent(), 1).unwrap();
        let (_, v2) = write(
            &c,
            Some(m.id),
            Edit {
                text: Some("Paid on the 24th.".into()),
                ..Edit::default()
            },
            agent(),
            2,
        )
        .unwrap();
        let v3 = delete(&c, m.id, agent(), 3).unwrap();
        assert!(list(&c).unwrap().is_empty());
        assert_eq!(deleted(&c).unwrap().len(), 1);
        assert!(matches!(
            write(&c, Some(m.id), new("x", "y"), agent(), 4),
            Err(MemoryError::NotFound)
        ));

        let actions: Vec<_> = recent_changes(&c, 10)
            .unwrap()
            .into_iter()
            .map(|c| (c.version_id, c.action))
            .collect();
        assert_eq!(
            actions,
            [
                (v3, "deleted".into()),
                (v2, "updated".into()),
                (v1, "created".into())
            ]
        );

        let back = restore(&c, m.id, v1, 5).unwrap();
        assert_eq!(back.text, "Paid on the 25th.");
        assert_eq!(back.deleted_at, None);
        let vs = versions(&c, m.id).unwrap();
        assert_eq!(vs.len(), 4);
        assert_eq!(vs[3].author, "user");
        assert!(purge(&c, m.id).unwrap());
        assert!(versions(&c, m.id).unwrap().is_empty());
    }

    #[test]
    fn limits_keep_the_index_small() {
        let c = db();
        assert!(matches!(
            write(&c, None, new("x", "line\nbreak"), agent(), 0),
            Err(MemoryError::Invalid(_))
        ));
        assert!(matches!(
            write(
                &c,
                None,
                new(&"x".repeat(MAX_TEXT_CHARS + 1), "s"),
                agent(),
                0
            ),
            Err(MemoryError::Invalid(_))
        ));
        for i in 0..MAX_MEMORIES {
            write(&c, None, new("x", &format!("m{i}")), agent(), 0).unwrap();
        }
        let e = write(&c, None, new("x", "one more"), agent(), 0).unwrap_err();
        assert!(e.to_string().contains("merge"), "{e}");

        let c = db();
        let pin = |text: &str| Edit {
            pinned: Some(true),
            ..new(text, "about me")
        };
        write(&c, None, pin(&"a".repeat(1500)), agent(), 0).unwrap();
        let e = write(&c, None, pin(&"b".repeat(600)), agent(), 0).unwrap_err();
        assert!(e.to_string().contains("pinned"), "{e}");
        // Restoring a pinned version is held to the same limit.
        let (m, v) = write(&c, None, pin(&"c".repeat(400)), agent(), 0).unwrap();
        write(
            &c,
            Some(m.id),
            Edit {
                pinned: Some(false),
                text: Some("short".into()),
                ..Edit::default()
            },
            agent(),
            0,
        )
        .unwrap();
        write(&c, None, pin(&"d".repeat(300)), agent(), 0).unwrap();
        assert!(matches!(
            restore(&c, m.id, v, 1),
            Err(MemoryError::Invalid(_))
        ));
    }

    #[test]
    fn versions_follow_their_turn() {
        let c = db();
        let (m, v) = write(&c, None, new("x", "s"), agent(), 0).unwrap();
        c.execute_batch(
            "INSERT INTO conversations (id, title, created_at, updated_at) VALUES (7, 't', 0, 0);
             INSERT INTO turns (id, conversation_id, model, stop, started_at, finished_at, model_calls,
                                prompt_tokens, completion_tokens, cost_usd, trace)
               VALUES (9, 7, 'm', 'done', 0, 0, 1, 0, 0, 0, '[]');",
        )
        .unwrap();
        attach_to_turn(&c, &[v], 7, 9).unwrap();
        assert_eq!(changes_in_turn(&c, 9).unwrap()[0].memory_id, m.id);
        assert_eq!(changes_in_conversation(&c, 7).unwrap().len(), 1);
        // Deleting the conversation keeps the memory.
        assert!(crate::chat::delete(&c, 7).unwrap());
        assert_eq!(list(&c).unwrap().len(), 1);
        assert_eq!(versions(&c, m.id).unwrap()[0].conversation_id, None);
    }

    /// From a computer's chat, what the user doesn't let computers see is as
    /// if it didn't exist, and what is made there they see.
    #[test]
    fn a_computers_chat_reaches_only_what_computers_may_see() {
        let c = db();
        let pc = By {
            reach: Reach::Computers,
            ..agent()
        };
        let (private, _) = write(&c, None, new("Earns 3 100.", "Pay"), agent(), 1).unwrap();
        let (own, _) = write(&c, None, new("No calls before 10.", "Calls"), pc, 2).unwrap();
        assert!(!private.computers && own.computers);
        let ids = |c: &Connection| -> Vec<i64> {
            let all = list_in(c, Reach::Computers).unwrap();
            all.iter().map(|m| m.id).collect()
        };
        assert_eq!(ids(&c), [own.id]);
        assert_eq!(list(&c).unwrap().len(), 2);
        let id = Some(private.id);
        assert!(matches!(
            write(&c, id, new("x", "y"), pc, 3),
            Err(MemoryError::NotFound)
        ));
        assert!(matches!(
            delete(&c, private.id, pc, 3),
            Err(MemoryError::NotFound)
        ));

        // The user's switch alone is no version, and no change to the memory.
        let on = |on| Edit {
            computers: Some(on),
            ..Edit::default()
        };
        let (m, v) = write(&c, id, on(true), By::user(), 4).unwrap();
        assert_eq!((m.computers, m.updated_at), (true, 1));
        assert_eq!(versions(&c, private.id).unwrap().len(), 1);
        assert_eq!(versions(&c, private.id).unwrap()[0].id, v);
        assert_eq!(ids(&c), [private.id, own.id]);
        // It stays as set through an edit from the phone's chats.
        let (m, _) = write(&c, id, new("Earns 3 200.", "Pay"), agent(), 5).unwrap();
        assert!(m.computers);
        write(&c, id, on(false), By::user(), 6).unwrap();
        assert_eq!(ids(&c), [own.id]);
    }

    /// Full of memories it can't see, a computer's chat isn't told how many.
    #[test]
    fn a_computers_chat_is_not_told_of_the_others_when_there_is_no_room() {
        let c = db();
        for i in 0..MAX_MEMORIES {
            write(&c, None, new("x", &format!("s{i}")), agent(), 1).unwrap();
        }
        let pc = By {
            reach: Reach::Computers,
            ..agent()
        };
        let e = write(&c, None, new("x", "y"), pc, 2)
            .unwrap_err()
            .to_string();
        assert!(e.contains("no room") && !e.contains("50"), "{e}");

        let c = db();
        let pinned = |n: usize| Edit {
            pinned: Some(true),
            ..new(&"x".repeat(n), "s")
        };
        write(&c, None, pinned(MAX_PINNED_CHARS), agent(), 1).unwrap();
        let e = write(&c, None, pinned(1), pc, 2).unwrap_err().to_string();
        assert!(e.contains("save it unpinned") && !e.contains("2000"), "{e}");
    }
}
