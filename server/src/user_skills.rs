//! The user's skills: procedures the model writes down so it does a task the
//! way this user wants it done next time, in any conversation.
//!
//! Nuo's own skills (`agent::skills`) are compiled in and say how to reach
//! the user's data. These are the user's: the model writes one once it and
//! the user have worked out how a task they'll ask for again should go, or
//! when the user corrects how it did one. Memories are the knowledge base
//! (facts about the user); skills hold how-to and the user's preferences for
//! a task.
//!
//! Like memories, the model changes skills without asking, and every change
//! is a version kept with the conversation and turn that made it, so the
//! user can see, edit, revert or delete any of them. The system prompt lists
//! each skill's name and description; the model loads the instructions with
//! `load_skill` when the task comes up. Stored in the chat vault.

use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;

use crate::memory::{Author, By, Reach};

/// Applied by the chat vault (see `chat::MIGRATIONS`).
pub const MIGRATION: &str = "
CREATE TABLE user_skills (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    description TEXT NOT NULL,
    instructions TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    -- Deleted skills are kept, with their versions, until purged.
    deleted_at INTEGER
);
-- A name the model loads a skill by: one live skill each.
CREATE UNIQUE INDEX user_skills_name ON user_skills(name) WHERE deleted_at IS NULL;

-- Every state a skill has been in, newest last.
CREATE TABLE user_skill_versions (
    id INTEGER PRIMARY KEY,
    skill_id INTEGER NOT NULL REFERENCES user_skills(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    description TEXT NOT NULL,
    instructions TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1)),
    author TEXT NOT NULL CHECK (author IN ('agent', 'user')),
    conversation_id INTEGER REFERENCES conversations(id) ON DELETE SET NULL,
    turn_id INTEGER REFERENCES turns(id) ON DELETE SET NULL,
    at INTEGER NOT NULL
);
CREATE INDEX user_skill_versions_skill ON user_skill_versions(skill_id, id);
CREATE INDEX user_skill_versions_turn ON user_skill_versions(turn_id);
";

/// Live skills at most: every one is listed in each new conversation.
pub const MAX_SKILLS: usize = 30;
pub const MAX_NAME_CHARS: usize = 40;
pub const MAX_DESCRIPTION_CHARS: usize = 200;
pub const MAX_INSTRUCTIONS_CHARS: usize = 6000;

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct UserSkill {
    pub id: i64,
    pub name: String,
    pub description: String,
    pub instructions: String,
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
    pub skill_id: i64,
    pub name: String,
    pub description: String,
    pub instructions: String,
    pub deleted: bool,
    /// `agent` or `user`.
    pub author: String,
    pub conversation_id: Option<i64>,
    pub turn_id: Option<i64>,
    pub at: i64,
}

/// A change to a skill, as the chat shows it.
#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Change {
    pub skill_id: i64,
    pub version_id: i64,
    /// `created`, `updated` or `deleted`.
    pub action: String,
    pub name: String,
    pub description: String,
    pub author: String,
    pub conversation_id: Option<i64>,
    pub turn_id: Option<i64>,
    pub at: i64,
    /// Whether computers' chats have it, as the switch is now.
    pub computers: bool,
}

#[derive(Debug, thiserror::Error)]
pub enum SkillError {
    #[error("{0}")]
    Invalid(String),
    #[error("no such skill")]
    NotFound,
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

const SELECT: &str = "SELECT id, name, description, instructions, created_at, updated_at, deleted_at, computers FROM user_skills";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<UserSkill> {
    Ok(UserSkill {
        id: r.get(0)?,
        name: r.get(1)?,
        description: r.get(2)?,
        instructions: r.get(3)?,
        created_at: r.get(4)?,
        updated_at: r.get(5)?,
        deleted_at: r.get(6)?,
        computers: r.get(7)?,
    })
}

/// Live skills, oldest first.
pub fn list(conn: &Connection) -> rusqlite::Result<Vec<UserSkill>> {
    conn.prepare(&format!("{SELECT} WHERE deleted_at IS NULL ORDER BY id"))?
        .query_map([], row)?
        .collect()
}

/// Live skills within `reach`, oldest first.
pub fn list_in(conn: &Connection, reach: Reach) -> rusqlite::Result<Vec<UserSkill>> {
    let mut all = list(conn)?;
    all.retain(|s| reach.has(s.computers));
    Ok(all)
}

/// Deleted skills not yet purged, most recently deleted first.
pub fn deleted(conn: &Connection) -> rusqlite::Result<Vec<UserSkill>> {
    conn.prepare(&format!(
        "{SELECT} WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC"
    ))?
    .query_map([], row)?
    .collect()
}

/// A skill, deleted or not.
pub fn get(conn: &Connection, id: i64) -> rusqlite::Result<Option<UserSkill>> {
    conn.query_row(&format!("{SELECT} WHERE id = ?1"), [id], row)
        .optional()
}

/// The live skill with this name.
pub fn by_name(conn: &Connection, name: &str) -> rusqlite::Result<Option<UserSkill>> {
    conn.query_row(
        &format!("{SELECT} WHERE name = ?1 AND deleted_at IS NULL"),
        [name],
        row,
    )
    .optional()
}

pub fn versions(conn: &Connection, id: i64) -> rusqlite::Result<Vec<Version>> {
    conn.prepare(
        "SELECT id, skill_id, name, description, instructions, deleted, author, conversation_id, turn_id, at
         FROM user_skill_versions WHERE skill_id = ?1 ORDER BY id",
    )?
    .query_map([id], |r| {
        Ok(Version {
            id: r.get(0)?,
            skill_id: r.get(1)?,
            name: r.get(2)?,
            description: r.get(3)?,
            instructions: r.get(4)?,
            deleted: r.get(5)?,
            author: r.get(6)?,
            conversation_id: r.get(7)?,
            turn_id: r.get(8)?,
            at: r.get(9)?,
        })
    })?
    .collect()
}

/// A skill name: lowercase letters, digits and `_`, and not one of Nuo's
/// own skills (`reserved`), which would make loading by name ambiguous.
pub fn check_name(name: &str, reserved: &[&str]) -> Result<String, SkillError> {
    let n = name.trim();
    if n.is_empty()
        || n.chars().count() > MAX_NAME_CHARS
        || !n
            .chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_')
    {
        return Err(SkillError::Invalid(format!(
            "name must be 1 to {MAX_NAME_CHARS} lowercase letters, digits or _"
        )));
    }
    if reserved.contains(&n) {
        return Err(SkillError::Invalid(format!(
            "{n:?} is one of Nuo's own skills: choose another name"
        )));
    }
    Ok(n.to_string())
}

fn check_description(d: &str) -> Result<String, SkillError> {
    let d = d.trim();
    if d.is_empty() || d.chars().count() > MAX_DESCRIPTION_CHARS || d.chars().any(char::is_control)
    {
        return Err(SkillError::Invalid(format!(
            "description must be one line of 1 to {MAX_DESCRIPTION_CHARS} characters"
        )));
    }
    Ok(d.to_string())
}

fn check_instructions(t: &str) -> Result<String, SkillError> {
    let t = t.trim();
    if t.is_empty() || t.chars().count() > MAX_INSTRUCTIONS_CHARS {
        return Err(SkillError::Invalid(format!(
            "instructions must be 1 to {MAX_INSTRUCTIONS_CHARS} characters"
        )));
    }
    if t.chars().any(|c| c.is_control() && c != '\n' && c != '\t') {
        return Err(SkillError::Invalid(
            "instructions have control characters".into(),
        ));
    }
    Ok(t.to_string())
}

/// What a skill should become; None keeps the current value.
#[derive(Debug, Default)]
pub struct Edit {
    pub name: Option<String>,
    pub description: Option<String>,
    pub instructions: Option<String>,
    /// Whether the chats started on a computer have it: the user's to say.
    pub computers: Option<bool>,
}

/// Create a skill (`id` None) or change a live one. `reserved`: the names
/// of Nuo's own skills. Returns it as saved and the id of the version this
/// made (or its last, as for `memory::write`).
pub fn write(
    conn: &Connection,
    id: Option<i64>,
    edit: Edit,
    reserved: &[&str],
    by: By,
    now: i64,
) -> Result<(UserSkill, i64), SkillError> {
    let tx = conn.unchecked_transaction()?;
    let current = match id {
        Some(id) => Some(
            get(conn, id)?
                .filter(|s| s.deleted_at.is_none() && by.reach.has(s.computers))
                .ok_or(SkillError::NotFound)?,
        ),
        None => None,
    };
    let name = match (&edit.name, &current) {
        // Unchanged: a name Nuo has since taken for its own skill stays.
        (Some(n), Some(s)) if n.trim() == s.name => s.name.clone(),
        (Some(n), _) => check_name(n, reserved)?,
        (None, Some(s)) => s.name.clone(),
        (None, None) => return Err(SkillError::Invalid("name is required".into())),
    };
    let description = match (&edit.description, &current) {
        (Some(d), _) => check_description(d)?,
        (None, Some(s)) => s.description.clone(),
        (None, None) => return Err(SkillError::Invalid("description is required".into())),
    };
    let instructions = match (&edit.instructions, &current) {
        (Some(t), _) => check_instructions(t)?,
        (None, Some(s)) => s.instructions.clone(),
        (None, None) => return Err(SkillError::Invalid("instructions are required".into())),
    };
    let computers = edit.computers.unwrap_or(match &current {
        Some(s) => s.computers,
        None => by.reach == Reach::Computers,
    });
    if let Some(s) = &current
        && s.computers != computers
    {
        conn.execute(
            "UPDATE user_skills SET computers = ?2 WHERE id = ?1",
            params![s.id, computers],
        )?;
        if (&s.name, &s.description, &s.instructions) == (&name, &description, &instructions) {
            let version = versions(conn, s.id)?.last().map_or(0, |v| v.id);
            tx.commit()?;
            return Ok((get(conn, s.id)?.expect("just written"), version));
        }
    }
    // A change that changes nothing would only add a version to the history.
    if current.as_ref().is_some_and(|s| {
        s.name == name && s.description == description && s.instructions == instructions
    }) {
        return Err(SkillError::Invalid(
            "nothing to change: the skill already says this".into(),
        ));
    }
    if let Some(other) = by_name(conn, &name)?.filter(|other| Some(other.id) != id) {
        // Without saying whose name it is.
        if !by.reach.has(other.computers) {
            return Err(SkillError::Invalid(format!(
                "{name:?} can't be used: choose another name"
            )));
        }
        return Err(SkillError::Invalid(format!(
            "there is already a skill named {name:?}"
        )));
    }
    if current.is_none() && list(conn)?.len() >= MAX_SKILLS {
        if by.reach == Reach::Computers {
            return Err(SkillError::Invalid(
                "there is no room for another skill: change one that fits instead".into(),
            ));
        }
        return Err(SkillError::Invalid(format!(
            "there are already {MAX_SKILLS} skills: merge related ones or delete stale ones first"
        )));
    }
    let id = match current {
        Some(s) => {
            conn.execute(
                "UPDATE user_skills SET name = ?2, description = ?3, instructions = ?4, updated_at = ?5
                 WHERE id = ?1",
                params![s.id, name, description, instructions, now],
            )?;
            s.id
        }
        None => {
            conn.execute(
                "INSERT INTO user_skills (name, description, instructions, created_at, updated_at, computers)
                 VALUES (?1, ?2, ?3, ?4, ?4, ?5)",
                params![name, description, instructions, now, computers],
            )?;
            conn.last_insert_rowid()
        }
    };
    let version = add_version(conn, id, false, by, now)?;
    tx.commit()?;
    Ok((get(conn, id)?.expect("just written"), version))
}

/// Delete a live skill (it can be restored from its versions). Returns the
/// id of the version this made.
pub fn delete(conn: &Connection, id: i64, by: By, now: i64) -> Result<i64, SkillError> {
    let tx = conn.unchecked_transaction()?;
    if get(conn, id)?.is_none_or(|s| !by.reach.has(s.computers)) {
        return Err(SkillError::NotFound);
    }
    if conn.execute(
        "UPDATE user_skills SET deleted_at = ?2, updated_at = ?2 WHERE id = ?1 AND deleted_at IS NULL",
        params![id, now],
    )? == 0
    {
        return Err(SkillError::NotFound);
    }
    let version = add_version(conn, id, true, by, now)?;
    tx.commit()?;
    Ok(version)
}

/// Put a skill back as it was in one of its versions (deleted or not), as a
/// new version by the user.
pub fn restore(
    conn: &Connection,
    id: i64,
    version_id: i64,
    reserved: &[&str],
    now: i64,
) -> Result<UserSkill, SkillError> {
    let v = versions(conn, id)?
        .into_iter()
        .find(|v| v.id == version_id)
        .ok_or(SkillError::NotFound)?;
    let current = get(conn, id)?.ok_or(SkillError::NotFound)?;
    if v.deleted {
        if current.deleted_at.is_none() {
            delete(conn, id, By::user(), now)?;
        }
        return get(conn, id)?.ok_or(SkillError::NotFound);
    }
    let tx = conn.unchecked_transaction()?;
    if current.deleted_at.is_some() && list(conn)?.len() >= MAX_SKILLS {
        return Err(SkillError::Invalid(format!(
            "there are already {MAX_SKILLS} skills"
        )));
    }
    let name = if v.name == current.name {
        v.name
    } else {
        check_name(&v.name, reserved)?
    };
    if by_name(conn, &name)?.is_some_and(|other| other.id != id) {
        return Err(SkillError::Invalid(format!(
            "there is already a skill named {name:?}: rename or delete it first"
        )));
    }
    conn.execute(
        "UPDATE user_skills SET name = ?2, description = ?3, instructions = ?4, updated_at = ?5,
                deleted_at = NULL
         WHERE id = ?1",
        params![id, name, v.description, v.instructions, now],
    )?;
    add_version(conn, id, false, By::user(), now)?;
    tx.commit()?;
    Ok(get(conn, id)?.expect("exists"))
}

/// Remove a skill and all its versions for good.
pub fn purge(conn: &Connection, id: i64) -> rusqlite::Result<bool> {
    Ok(conn.execute("DELETE FROM user_skills WHERE id = ?1", [id])? > 0)
}

fn add_version(
    conn: &Connection,
    id: i64,
    deleted: bool,
    by: By,
    now: i64,
) -> rusqlite::Result<i64> {
    conn.execute(
        "INSERT INTO user_skill_versions
             (skill_id, name, description, instructions, deleted, author, conversation_id, at)
         SELECT id, name, description, instructions, ?2, ?3, ?4, ?5 FROM user_skills WHERE id = ?1",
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

/// Tie versions the model made during a turn to it, once the turn is saved.
pub fn attach_to_turn(
    conn: &Connection,
    version_ids: &[i64],
    conversation_id: i64,
    turn_id: i64,
) -> rusqlite::Result<()> {
    for v in version_ids {
        conn.execute(
            "UPDATE user_skill_versions SET conversation_id = ?2, turn_id = ?3 WHERE id = ?1",
            params![v, conversation_id, turn_id],
        )?;
    }
    Ok(())
}

const CHANGES: &str = "
SELECT v.skill_id, v.id,
       CASE WHEN v.deleted = 1 THEN 'deleted'
            WHEN v.id = (SELECT min(id) FROM user_skill_versions f WHERE f.skill_id = v.skill_id)
                 THEN 'created'
            ELSE 'updated' END,
       v.name, v.description, v.author, v.conversation_id, v.turn_id, v.at,
       coalesce((SELECT computers FROM user_skills WHERE id = v.skill_id AND deleted_at IS NULL), 0)
FROM user_skill_versions v";

fn change(r: &rusqlite::Row<'_>) -> rusqlite::Result<Change> {
    Ok(Change {
        skill_id: r.get(0)?,
        version_id: r.get(1)?,
        action: r.get(2)?,
        name: r.get(3)?,
        description: r.get(4)?,
        author: r.get(5)?,
        conversation_id: r.get(6)?,
        turn_id: r.get(7)?,
        at: r.get(8)?,
        computers: r.get(9)?,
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

    fn new(name: &str) -> Edit {
        Edit {
            name: Some(name.into()),
            description: Some("Use when reviewing the month.".into()),
            instructions: Some("1. Totals by category.\n2. Compare with budget.".into()),
            computers: None,
        }
    }

    const RESERVED: &[&str] = &["finance", "web"];

    #[test]
    fn every_change_is_a_version_and_any_can_be_restored() {
        let c = db();
        let (s, v1) = write(&c, None, new("monthly_review"), RESERVED, agent(), 1).unwrap();
        assert_eq!(by_name(&c, "monthly_review").unwrap().unwrap().id, s.id);
        let (s2, _) = write(
            &c,
            Some(s.id),
            Edit {
                instructions: Some("Only totals.".into()),
                ..Edit::default()
            },
            RESERVED,
            agent(),
            2,
        )
        .unwrap();
        assert_eq!(s2.instructions, "Only totals.");
        assert_eq!(s2.description, s.description);
        delete(&c, s.id, agent(), 3).unwrap();
        assert!(list(&c).unwrap().is_empty());
        assert!(by_name(&c, "monthly_review").unwrap().is_none());
        let back = restore(&c, s.id, v1, RESERVED, 4).unwrap();
        assert_eq!(back.instructions, s.instructions);
        assert!(back.deleted_at.is_none());
        let actions: Vec<_> = versions(&c, s.id)
            .unwrap()
            .iter()
            .map(|v| (v.deleted, v.author.clone()))
            .collect();
        assert_eq!(
            actions,
            [
                (false, "agent".to_string()),
                (false, "agent".into()),
                (true, "agent".into()),
                (false, "user".into())
            ]
        );
    }

    #[test]
    fn names_are_unique_and_not_nuos_own() {
        let c = db();
        write(&c, None, new("monthly_review"), RESERVED, agent(), 1).unwrap();
        for bad in ["monthly_review", "finance", "Monthly", "", "a b"] {
            assert!(
                matches!(
                    write(&c, None, new(bad), RESERVED, agent(), 2),
                    Err(SkillError::Invalid(_))
                ),
                "{bad:?}"
            );
        }
        // A deleted skill frees its name.
        let s = by_name(&c, "monthly_review").unwrap().unwrap();
        delete(&c, s.id, agent(), 3).unwrap();
        let (again, _) = write(&c, None, new("monthly_review"), RESERVED, agent(), 4).unwrap();
        assert_ne!(again.id, s.id);
        // The first can't come back under the same name while the second lives.
        let v = versions(&c, s.id).unwrap()[0].id;
        assert!(matches!(
            restore(&c, s.id, v, RESERVED, 5),
            Err(SkillError::Invalid(_))
        ));
    }

    #[test]
    fn a_name_nuo_takes_later_can_still_be_edited_and_restored() {
        let c = db();
        let (s, v1) = write(&c, None, new("trips"), RESERVED, agent(), 1).unwrap();
        let later = &["finance", "web", "trips"];
        let edit = Edit {
            name: Some("trips".into()),
            instructions: Some("New.".into()),
            ..Edit::default()
        };
        write(&c, Some(s.id), edit, later, agent(), 2).unwrap();
        assert_eq!(
            restore(&c, s.id, v1, later, 3).unwrap().instructions,
            s.instructions
        );
        // Restoring a deleted version deletes it; once more does nothing.
        let deleted = delete(&c, s.id, agent(), 4).unwrap();
        let again = restore(&c, s.id, deleted, later, 5).unwrap();
        assert!(again.deleted_at.is_some());
        // But no new skill takes the name.
        assert!(matches!(
            write(&c, None, new("trips"), later, agent(), 6),
            Err(SkillError::Invalid(_))
        ));
    }

    #[test]
    fn limits_keep_the_index_small() {
        let c = db();
        for i in 0..MAX_SKILLS {
            write(&c, None, new(&format!("s{i}")), RESERVED, agent(), 1).unwrap();
        }
        assert!(matches!(
            write(&c, None, new("one_more"), RESERVED, agent(), 2),
            Err(SkillError::Invalid(_))
        ));
        let mut long = new("long");
        long.instructions = Some("x".repeat(MAX_INSTRUCTIONS_CHARS + 1));
        let s = list(&c).unwrap()[0].id;
        assert!(matches!(
            write(&c, Some(s), long, RESERVED, agent(), 3),
            Err(SkillError::Invalid(_))
        ));
    }

    #[test]
    fn a_computers_chat_reaches_only_what_computers_may_see() {
        let c = db();
        let pc = By {
            reach: Reach::Computers,
            ..agent()
        };
        let edit = |name: &str| Edit {
            name: Some(name.into()),
            description: Some("Use when asked".into()),
            instructions: Some("Do it.".into()),
            computers: None,
        };
        let (private, _) = write(&c, None, edit("budget"), &[], agent(), 1).unwrap();
        let (own, _) = write(&c, None, edit("packing"), &[], pc, 1).unwrap();
        assert!(!private.computers && own.computers);
        assert_eq!(list_in(&c, Reach::Computers).unwrap(), [own]);
        assert!(matches!(
            delete(&c, private.id, pc, 2),
            Err(SkillError::NotFound)
        ));
        // The name is taken, but not by what.
        let e = write(&c, None, edit("budget"), &[], pc, 2).unwrap_err();
        assert_eq!(
            e.to_string(),
            "\"budget\" can't be used: choose another name"
        );

        let on = Edit {
            computers: Some(true),
            ..Edit::default()
        };
        let (s, _) = write(&c, Some(private.id), on, &[], By::user(), 3).unwrap();
        assert!(s.computers);
        assert_eq!(versions(&c, s.id).unwrap().len(), 1);
        assert_eq!(list_in(&c, Reach::Computers).unwrap().len(), 2);
    }
}
