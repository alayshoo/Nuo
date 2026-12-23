//! Nuo's own task list, kept in the user's main chat: what it is working on
//! for the user over time ("renew the passport: waiting for an appointment
//! date"), each with a status, the next step and a log. It is separate from
//! the user's own to-dos, which are tasks in their calendar.
//!
//! Bigger work on a task goes to its thread: a side conversation Nuo opens
//! for that task. The main chat hands it work (`delegate_task`), the thread
//! runs it as a turn in the background, and its answer comes back to the
//! main chat as a report (the inbox), which runs as a turn there. Checks can
//! name a task too, to come back to it later. The user sees all of it in
//! the app: the list, each task's log, and its thread like any other chat,
//! and can mark a task done or dropped, which Nuo is told in a note.

use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;

pub const MIGRATION: &str = "
CREATE TABLE tasks (
    id INTEGER PRIMARY KEY,
    title TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('open', 'waiting', 'done', 'dropped')),
    -- What Nuo does next, or what it is waiting for.
    next_step TEXT,
    -- The side conversation working on it, once it has one.
    thread_id INTEGER REFERENCES conversations(id) ON DELETE SET NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    closed_at INTEGER
);
CREATE INDEX tasks_active ON tasks(status) WHERE status IN ('open', 'waiting');
CREATE TABLE task_notes (
    id INTEGER PRIMARY KEY,
    task_id INTEGER NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    text TEXT NOT NULL,
    author TEXT NOT NULL CHECK (author IN ('nuo', 'user')),
    created_at INTEGER NOT NULL
);
CREATE INDEX task_notes_task ON task_notes(task_id);
ALTER TABLE conversations ADD COLUMN task_id INTEGER REFERENCES tasks(id) ON DELETE SET NULL;
ALTER TABLE checks ADD COLUMN task_id INTEGER REFERENCES tasks(id) ON DELETE SET NULL;
-- Work the main chat handed a task's thread: each runs as a turn there.
CREATE TABLE thread_runs (
    id INTEGER PRIMARY KEY,
    task_id INTEGER NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    message TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    started_at INTEGER,
    finished_at INTEGER
);
-- What the main chat hears back (threads' reports), run as its next turn.
CREATE TABLE inbox (
    id INTEGER PRIMARY KEY,
    task_id INTEGER REFERENCES tasks(id) ON DELETE SET NULL,
    note TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    -- Main chat turns that failed to run it.
    attempts INTEGER NOT NULL DEFAULT 0,
    handled_at INTEGER
);
-- What started a turn other than the user: a check or a report in the main
-- chat, the main chat's request in a thread; and its text, for the app.
ALTER TABLE turns ADD COLUMN wake TEXT;
ALTER TABLE turns ADD COLUMN wake_text TEXT;
";

/// Tasks open or waiting at once.
pub const MAX_ACTIVE: i64 = 100;
pub const MAX_TITLE_CHARS: usize = 200;
pub const MAX_STEP_CHARS: usize = 500;
pub const MAX_NOTE_CHARS: usize = 2000;
pub const MAX_MESSAGE_CHARS: usize = 8000;
/// Thread turns started in any day: each costs a turn, and a main chat and
/// its threads could otherwise answer each other for good.
pub const MAX_RUNS_PER_DAY: i64 = 30;
/// Of a thread's answer, what its report to the main chat quotes.
pub const REPORT_CHARS: usize = 4000;
/// Notes a task shows in `list_tasks`.
const RECENT_NOTES: usize = 3;

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Task {
    pub id: i64,
    pub title: String,
    pub status: String,
    pub next_step: Option<String>,
    /// Its thread: a side conversation the user can open.
    pub thread_id: Option<i64>,
    pub created_at: i64,
    pub updated_at: i64,
    pub closed_at: Option<i64>,
    /// Its log, oldest first.
    pub notes: Vec<TaskNote>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct TaskNote {
    pub id: i64,
    pub task_id: i64,
    pub text: String,
    /// `nuo` or `user`.
    pub author: String,
    pub created_at: i64,
}

#[derive(Debug, thiserror::Error)]
pub enum TaskError {
    #[error("{0}")]
    Invalid(String),
    #[error("there is no task with that id")]
    NotFound,
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Author {
    Nuo,
    User,
}

impl Author {
    fn as_str(self) -> &'static str {
        match self {
            Self::Nuo => "nuo",
            Self::User => "user",
        }
    }
}

/// A change to a task; fields left None stay.
#[derive(Debug, Default, Clone)]
pub struct Change {
    pub title: Option<String>,
    pub status: Option<String>,
    /// Some("") clears it.
    pub next_step: Option<String>,
    pub note: Option<String>,
}

fn text(field: &str, value: &str, max: usize, empty_ok: bool) -> Result<String, TaskError> {
    let value = value.trim();
    if (!empty_ok && value.is_empty()) || value.chars().count() > max {
        let least = if empty_ok { 0 } else { 1 };
        return Err(TaskError::Invalid(format!(
            "{field} must be {least} to {max} characters"
        )));
    }
    Ok(value.to_string())
}

fn status(s: &str) -> Result<String, TaskError> {
    let s = s.trim().to_ascii_lowercase();
    match s.as_str() {
        "open" | "waiting" | "done" | "dropped" => Ok(s),
        _ => Err(TaskError::Invalid(
            "status must be open, waiting, done or dropped".into(),
        )),
    }
}

fn active_count(conn: &Connection) -> rusqlite::Result<i64> {
    conn.query_row(
        "SELECT COUNT(*) FROM tasks WHERE status IN ('open', 'waiting')",
        [],
        |r| r.get(0),
    )
}

fn too_many() -> TaskError {
    TaskError::Invalid(format!(
        "there are already {MAX_ACTIVE} tasks open or waiting: close some first"
    ))
}

/// Add an open task.
pub fn add(
    conn: &Connection,
    title: &str,
    next_step: Option<&str>,
    note: Option<&str>,
    now: i64,
) -> Result<Task, TaskError> {
    let title = text("title", title, MAX_TITLE_CHARS, false)?;
    let next_step = next_step
        .map(|s| text("next_step", s, MAX_STEP_CHARS, true))
        .transpose()?
        .filter(|s| !s.is_empty());
    let note = note
        .map(|n| text("note", n, MAX_NOTE_CHARS, true))
        .transpose()?
        .filter(|n| !n.is_empty());
    if active_count(conn)? >= MAX_ACTIVE {
        return Err(too_many());
    }
    conn.execute(
        "INSERT INTO tasks (title, status, next_step, created_at, updated_at)
         VALUES (?1, 'open', ?2, ?3, ?3)",
        params![title, next_step, now],
    )?;
    let id = conn.last_insert_rowid();
    if let Some(n) = note {
        add_note(conn, id, &n, Author::Nuo, now)?;
    }
    Ok(get(conn, id)?.expect("just inserted"))
}

fn add_note(
    conn: &Connection,
    task: i64,
    text: &str,
    by: Author,
    now: i64,
) -> rusqlite::Result<()> {
    conn.execute(
        "INSERT INTO task_notes (task_id, text, author, created_at) VALUES (?1, ?2, ?3, ?4)",
        params![task, text, by.as_str(), now],
    )?;
    Ok(())
}

/// Change a task, Nuo's change or the user's. A new status is logged; the
/// user's changes are logged as theirs, which is how Nuo hears of them.
pub fn update(
    conn: &Connection,
    id: i64,
    change: Change,
    by: Author,
    now: i64,
) -> Result<Task, TaskError> {
    let Some(task) = get(conn, id)? else {
        return Err(TaskError::NotFound);
    };
    let title = change
        .title
        .map(|t| text("title", &t, MAX_TITLE_CHARS, false))
        .transpose()?;
    let new_status = change.status.map(|s| status(&s)).transpose()?;
    let next_step = change
        .next_step
        .map(|s| text("next_step", &s, MAX_STEP_CHARS, true))
        .transpose()?;
    let note = change
        .note
        .map(|n| text("note", &n, MAX_NOTE_CHARS, true))
        .transpose()?
        .filter(|n| !n.is_empty());
    let reopening = new_status
        .as_deref()
        .is_some_and(|s| matches!(s, "open" | "waiting"))
        && matches!(task.status.as_str(), "done" | "dropped");
    if reopening && active_count(conn)? >= MAX_ACTIVE {
        return Err(too_many());
    }
    let mut log = Vec::new();
    if let Some(t) = &title
        && *t != task.title
    {
        log.push(format!("Renamed to \"{t}\"."));
    }
    if let Some(s) = &new_status
        && *s != task.status
    {
        log.push(format!("Marked {s}."));
    }
    if let Some(n) = note {
        log.push(n);
    }
    let status = new_status.unwrap_or(task.status.clone());
    let closed_at = match status.as_str() {
        "done" | "dropped" => task.closed_at.or(Some(now)),
        _ => None,
    };
    conn.execute(
        "UPDATE tasks SET title = ?2, status = ?3, next_step = ?4, closed_at = ?5, updated_at = ?6
         WHERE id = ?1",
        params![
            id,
            title.unwrap_or(task.title),
            status,
            match next_step {
                Some(s) if s.is_empty() => None,
                Some(s) => Some(s),
                None => task.next_step,
            },
            closed_at,
            now
        ],
    )?;
    if !log.is_empty() {
        add_note(conn, id, &log.join(" "), by, now)?;
    }
    Ok(get(conn, id)?.expect("it exists"))
}

const SELECT: &str = "SELECT id, title, status, next_step, thread_id, created_at, updated_at,
                             closed_at FROM tasks";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Task> {
    Ok(Task {
        id: r.get(0)?,
        title: r.get(1)?,
        status: r.get(2)?,
        next_step: r.get(3)?,
        thread_id: r.get(4)?,
        created_at: r.get(5)?,
        updated_at: r.get(6)?,
        closed_at: r.get(7)?,
        notes: Vec::new(),
    })
}

fn notes(conn: &Connection, task: i64) -> rusqlite::Result<Vec<TaskNote>> {
    conn.prepare(
        "SELECT id, task_id, text, author, created_at FROM task_notes WHERE task_id = ?1 ORDER BY id",
    )?
    .query_map([task], note_row)?
    .collect()
}

fn note_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<TaskNote> {
    Ok(TaskNote {
        id: r.get(0)?,
        task_id: r.get(1)?,
        text: r.get(2)?,
        author: r.get(3)?,
        created_at: r.get(4)?,
    })
}

/// A task with its whole log.
pub fn get(conn: &Connection, id: i64) -> rusqlite::Result<Option<Task>> {
    let Some(mut task) = conn
        .query_row(&format!("{SELECT} WHERE id = ?1"), [id], row)
        .optional()?
    else {
        return Ok(None);
    };
    task.notes = notes(conn, id)?;
    Ok(Some(task))
}

/// Tasks open or waiting (with `closed`, every task), most recently changed
/// first, each with its log (only its last few with `recent`).
pub fn list(conn: &Connection, closed: bool, recent: bool) -> rusqlite::Result<Vec<Task>> {
    let filter = if closed {
        ""
    } else {
        " WHERE status IN ('open', 'waiting')"
    };
    let mut tasks: Vec<Task> = conn
        .prepare(&format!(
            "{SELECT}{filter} ORDER BY updated_at DESC, id DESC"
        ))?
        .query_map([], row)?
        .collect::<Result<_, _>>()?;
    for t in &mut tasks {
        let mut all = notes(conn, t.id)?;
        if recent && all.len() > RECENT_NOTES {
            all.drain(..all.len() - RECENT_NOTES);
        }
        t.notes = all;
    }
    Ok(tasks)
}

/// The user's changes logged after note `after`, with each task's title.
pub fn user_notes_after(
    conn: &Connection,
    after: i64,
) -> rusqlite::Result<Vec<(TaskNote, String)>> {
    conn.prepare(
        "SELECT n.id, n.task_id, n.text, n.author, n.created_at, t.title
         FROM task_notes n JOIN tasks t ON t.id = n.task_id
         WHERE n.id > ?1 AND n.author = 'user' ORDER BY n.id",
    )?
    .query_map([after], |r| Ok((note_row(r)?, r.get(5)?)))?
    .collect()
}

/// The newest note's id: a conversation starting now has seen them all.
pub fn last_note_id(conn: &Connection) -> rusqlite::Result<i64> {
    conn.query_row("SELECT COALESCE(MAX(id), 0) FROM task_notes", [], |r| {
        r.get(0)
    })
}

/// What the main chat is told of the user's changes to its task list.
pub fn user_changes_note(changes: &[(TaskNote, String)]) -> Option<String> {
    (!changes.is_empty()).then(|| {
        let lines: Vec<String> = changes
            .iter()
            .map(|(n, title)| format!("- Task {} \"{title}\": {}", n.task_id, n.text))
            .collect();
        format!(
            "[System: The user changed your task list in the app:\n{}]",
            lines.join("\n")
        )
    })
}

/// The task list as a compaction checkpoint states it; None when empty.
pub fn checkpoint_section(conn: &Connection) -> rusqlite::Result<Option<String>> {
    let tasks = list(conn, false, true)?;
    if tasks.is_empty() {
        return Ok(None);
    }
    let lines: Vec<String> = tasks.iter().map(summary_line).collect();
    Ok(Some(format!(
        "## Your task list, as it stands now\n{}",
        lines.join("\n")
    )))
}

fn summary_line(t: &Task) -> String {
    let mut line = format!("- Task {} ({}): {}", t.id, t.status, t.title);
    if let Some(s) = &t.next_step {
        line.push_str(&format!(". Next: {s}"));
    }
    if let Some(c) = t.thread_id {
        line.push_str(&format!(". Thread: conversation {c}"));
    }
    line
}

/// A turn of work queued for a task's thread.
#[derive(Debug, Clone, PartialEq)]
pub struct Run {
    pub id: i64,
    pub task_id: i64,
    pub title: String,
    pub message: String,
    /// The thread, if the task has one yet; else the run starts it.
    pub thread_id: Option<i64>,
}

/// Queue `message` for task `task`'s thread.
pub fn delegate(conn: &Connection, task: i64, message: &str, now: i64) -> Result<i64, TaskError> {
    let message = text("instructions", message, MAX_MESSAGE_CHARS, false)?;
    let Some(t) = get(conn, task)? else {
        return Err(TaskError::NotFound);
    };
    if !matches!(t.status.as_str(), "open" | "waiting") {
        return Err(TaskError::Invalid(format!(
            "task {task} is {}: reopen it first",
            t.status
        )));
    }
    let busy: bool = conn.query_row(
        "SELECT EXISTS (SELECT 1 FROM thread_runs WHERE task_id = ?1 AND finished_at IS NULL)",
        [task],
        |r| r.get(0),
    )?;
    if busy {
        return Err(TaskError::Invalid(
            "its thread is still working on what you sent: wait for its report".into(),
        ));
    }
    let today: i64 = conn.query_row(
        "SELECT COUNT(*) FROM thread_runs WHERE created_at > ?1",
        [now - 86_400_000],
        |r| r.get(0),
    )?;
    if today >= MAX_RUNS_PER_DAY {
        return Err(TaskError::Invalid(format!(
            "threads have run {MAX_RUNS_PER_DAY} times in the last day, the most allowed: do it \
             here, or later"
        )));
    }
    conn.execute(
        "INSERT INTO thread_runs (task_id, message, created_at) VALUES (?1, ?2, ?3)",
        params![task, message, now],
    )?;
    Ok(conn.last_insert_rowid())
}

/// Take up to `limit` queued runs to start, oldest first.
pub fn claim_runs(conn: &Connection, limit: usize, now: i64) -> rusqlite::Result<Vec<Run>> {
    let runs: Vec<Run> = conn
        .prepare(
            "SELECT r.id, r.task_id, t.title, r.message, t.thread_id
             FROM thread_runs r JOIN tasks t ON t.id = r.task_id
             WHERE r.started_at IS NULL ORDER BY r.id LIMIT ?1",
        )?
        .query_map([limit as i64], |r| {
            Ok(Run {
                id: r.get(0)?,
                task_id: r.get(1)?,
                title: r.get(2)?,
                message: r.get(3)?,
                thread_id: r.get(4)?,
            })
        })?
        .collect::<Result<_, _>>()?;
    for r in &runs {
        conn.execute(
            "UPDATE thread_runs SET started_at = ?2 WHERE id = ?1",
            params![r.id, now],
        )?;
    }
    Ok(runs)
}

/// Put a run back in the queue: it couldn't start now (the thread is busy,
/// the vaults locked), or the server stopped while it ran.
pub fn unclaim(conn: &Connection, run: i64) -> rusqlite::Result<()> {
    conn.execute(
        "UPDATE thread_runs SET started_at = NULL WHERE id = ?1 AND finished_at IS NULL",
        [run],
    )?;
    Ok(())
}

/// At start, runs that were going when the server stopped go back in the queue.
pub fn unclaim_all(conn: &Connection) -> rusqlite::Result<usize> {
    conn.execute(
        "UPDATE thread_runs SET started_at = NULL WHERE finished_at IS NULL",
        [],
    )
}

/// The note a thread's turn starts with: the main chat's request.
pub fn thread_note(run: &Run) -> String {
    format!(
        "[System: Your main chat with the user handed you this, for its task {} \"{}\". Work on \
         it now, then end with a report for the main chat: what you did, what you found, and \
         what is left or needs the user. The user may read this conversation.]\n\n{}",
        run.task_id, run.title, run.message
    )
}

/// Inside the thread turn's save: the turn was run `run`'s, in
/// `conversation`, now the task's thread.
pub fn thread_saved(conn: &Connection, run: i64, conversation: i64) -> rusqlite::Result<()> {
    let task: Option<i64> = conn
        .query_row(
            "SELECT task_id FROM thread_runs WHERE id = ?1",
            [run],
            |r| r.get(0),
        )
        .optional()?;
    if let Some(task) = task {
        conn.execute(
            "UPDATE tasks SET thread_id = ?2 WHERE id = ?1 AND thread_id IS NULL",
            params![task, conversation],
        )?;
        conn.execute(
            "UPDATE conversations SET task_id = ?2 WHERE id = ?1",
            params![conversation, task],
        )?;
    }
    Ok(())
}

/// Run `run` ended: with the thread's answer, or why it failed. Its report
/// goes to the main chat's inbox.
pub fn run_finished(
    conn: &Connection,
    run: &Run,
    thread: Option<i64>,
    outcome: Result<&str, &str>,
    now: i64,
) -> rusqlite::Result<()> {
    conn.execute(
        "UPDATE thread_runs SET finished_at = ?2 WHERE id = ?1",
        params![run.id, now],
    )?;
    let place = thread.map_or(String::new(), |c| format!(" (conversation {c})"));
    let note = match outcome {
        Ok(answer) => {
            let answer = answer.trim();
            let quoted: String = answer.chars().take(REPORT_CHARS).collect();
            let cut = if quoted.len() < answer.len() {
                " [cut short: read the thread for the rest]"
            } else {
                ""
            };
            format!(
                "[System: The thread for task {} \"{}\"{place} reports:\n\n{quoted}{cut}\n\nUpdate \
                 the task (update_task), and tell the user what matters; if it can't wait and \
                 they may be away, notify them.]",
                run.task_id, run.title
            )
        }
        Err(why) => format!(
            "[System: The thread for task {} \"{}\"{place} failed to answer ({why}). Decide \
             whether to try again, do it here, or tell the user.]",
            run.task_id, run.title
        ),
    };
    conn.execute(
        "INSERT INTO inbox (task_id, note, created_at) VALUES (?1, ?2, ?3)",
        params![run.task_id, note, now],
    )?;
    Ok(())
}

/// A report waiting for the main chat.
#[derive(Debug, Clone, PartialEq)]
pub struct Report {
    pub id: i64,
    pub note: String,
}

pub fn inbox(conn: &Connection) -> rusqlite::Result<Vec<Report>> {
    conn.prepare("SELECT id, note FROM inbox WHERE handled_at IS NULL ORDER BY id")?
        .query_map([], |r| {
            Ok(Report {
                id: r.get(0)?,
                note: r.get(1)?,
            })
        })?
        .collect()
}

/// Inside the main chat turn's save: these reports were its start.
pub fn handled(conn: &Connection, reports: &[i64], now: i64) -> rusqlite::Result<()> {
    for id in reports {
        conn.execute(
            "UPDATE inbox SET handled_at = ?2 WHERE id = ?1",
            params![id, now],
        )?;
    }
    Ok(())
}

/// Main chat turns a report may fail to run in before it is dropped.
pub const MAX_REPORT_ATTEMPTS: i64 = 3;

/// A main chat turn for these reports failed: they are tried again, and
/// dropped after [`MAX_REPORT_ATTEMPTS`]. Returns how many were dropped.
pub fn reports_failed(conn: &Connection, reports: &[i64], now: i64) -> rusqlite::Result<usize> {
    let mut dropped = 0;
    for id in reports {
        conn.execute(
            "UPDATE inbox SET attempts = attempts + 1 WHERE id = ?1",
            [id],
        )?;
        dropped += conn.execute(
            "UPDATE inbox SET handled_at = ?2 WHERE id = ?1 AND attempts >= ?3",
            params![id, now, MAX_REPORT_ATTEMPTS],
        )?;
    }
    Ok(dropped)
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

    #[test]
    fn tasks_are_added_changed_and_logged() {
        let c = db();
        assert!(add(&c, " ", None, None, 0).is_err());
        let t = add(
            &c,
            " Renew the passport ",
            Some("Book an appointment"),
            Some("Expires in March"),
            1,
        )
        .unwrap();
        assert_eq!(
            (t.title.as_str(), t.status.as_str(), t.next_step.as_deref()),
            ("Renew the passport", "open", Some("Book an appointment"))
        );
        assert_eq!(t.notes[0].text, "Expires in March");
        let t = update(
            &c,
            t.id,
            Change {
                status: Some("Waiting".into()),
                next_step: Some("Wait for the date by email".into()),
                note: Some("Booked online".into()),
                ..Change::default()
            },
            Author::Nuo,
            2,
        )
        .unwrap();
        assert_eq!(t.status, "waiting");
        assert_eq!(t.notes[1].text, "Marked waiting. Booked online");
        assert!(
            update(
                &c,
                t.id,
                Change {
                    status: Some("finished".into()),
                    ..Change::default()
                },
                Author::Nuo,
                3
            )
            .is_err()
        );
        assert!(matches!(
            update(&c, 99, Change::default(), Author::Nuo, 3),
            Err(TaskError::NotFound)
        ));
        // The user closes it: logged as theirs, and told to the main chat.
        let seen = last_note_id(&c).unwrap();
        let t = update(
            &c,
            t.id,
            Change {
                status: Some("done".into()),
                next_step: Some(String::new()),
                ..Change::default()
            },
            Author::User,
            4,
        )
        .unwrap();
        assert_eq!((t.closed_at, t.next_step), (Some(4), None));
        let changes = user_notes_after(&c, seen).unwrap();
        assert_eq!(changes.len(), 1);
        assert_eq!(
            user_changes_note(&changes).unwrap(),
            format!(
                "[System: The user changed your task list in the app:\n- Task {} \"Renew the passport\": Marked done.]",
                t.id
            )
        );
        assert!(list(&c, false, true).unwrap().is_empty());
        assert_eq!(list(&c, true, true).unwrap().len(), 1);
        assert_eq!(checkpoint_section(&c).unwrap(), None);
    }

    #[test]
    fn at_most_a_hundred_active() {
        let c = db();
        for i in 0..MAX_ACTIVE {
            add(&c, &format!("t{i}"), None, None, 0).unwrap();
        }
        assert!(add(&c, "one more", None, None, 0).is_err());
        update(
            &c,
            1,
            Change {
                status: Some("dropped".into()),
                ..Change::default()
            },
            Author::Nuo,
            1,
        )
        .unwrap();
        add(&c, "one more", None, None, 0).unwrap();
        // Reopening counts too.
        assert!(
            update(
                &c,
                1,
                Change {
                    status: Some("open".into()),
                    ..Change::default()
                },
                Author::Nuo,
                2
            )
            .is_err()
        );
    }

    #[test]
    fn a_thread_runs_what_it_was_handed_and_reports_back() {
        let c = db();
        let t = add(&c, "Find a cheaper energy plan", None, None, 0).unwrap();
        let run = delegate(&c, t.id, "Compare three suppliers' plans", 1).unwrap();
        assert!(
            delegate(&c, t.id, "again", 2)
                .unwrap_err()
                .to_string()
                .contains("still working")
        );
        let runs = claim_runs(&c, 3, 2).unwrap();
        assert_eq!(runs.len(), 1);
        assert_eq!((runs[0].id, runs[0].thread_id), (run, None));
        assert!(claim_runs(&c, 3, 2).unwrap().is_empty(), "claimed once");
        let note = thread_note(&runs[0]);
        assert!(
            note.contains("task 1 \"Find a cheaper energy plan\""),
            "{note}"
        );
        assert!(
            note.ends_with("\n\nCompare three suppliers' plans"),
            "{note}"
        );
        // The thread turn is saved in a new conversation, now the task's thread.
        c.execute(
            "INSERT INTO conversations (id, title, created_at, updated_at) VALUES (7, 'x', 0, 0)",
            [],
        )
        .unwrap();
        thread_saved(&c, run, 7).unwrap();
        assert_eq!(get(&c, t.id).unwrap().unwrap().thread_id, Some(7));
        run_finished(&c, &runs[0], Some(7), Ok("Supplier B is 12% cheaper."), 3).unwrap();
        let inbox = inbox(&c).unwrap();
        assert_eq!(inbox.len(), 1);
        assert!(
            inbox[0]
                .note
                .contains("(conversation 7) reports:\n\nSupplier B is 12% cheaper."),
            "{}",
            inbox[0].note
        );
        assert_eq!(reports_failed(&c, &[inbox[0].id], 4).unwrap(), 0);
        assert_eq!(super::inbox(&c).unwrap().len(), 1, "tried again");
        handled(&c, &[inbox[0].id], 4).unwrap();
        assert!(super::inbox(&c).unwrap().is_empty());
        // Free again; a failed run reports why.
        delegate(&c, t.id, "Switch to B", 5).unwrap();
        let runs = claim_runs(&c, 3, 5).unwrap();
        assert_eq!(runs[0].thread_id, Some(7));
        unclaim(&c, runs[0].id).unwrap();
        let runs = claim_runs(&c, 3, 6).unwrap();
        run_finished(&c, &runs[0], Some(7), Err("llm_error"), 6).unwrap();
        assert!(
            super::inbox(&c).unwrap()[0]
                .note
                .contains("failed to answer (llm_error)")
        );
        // A closed task takes no work.
        update(
            &c,
            t.id,
            Change {
                status: Some("done".into()),
                ..Change::default()
            },
            Author::Nuo,
            7,
        )
        .unwrap();
        assert!(
            delegate(&c, t.id, "x", 8)
                .unwrap_err()
                .to_string()
                .contains("reopen")
        );
    }

    #[test]
    fn threads_run_at_most_thirty_times_a_day() {
        let c = db();
        for i in 0..MAX_RUNS_PER_DAY {
            let t = add(&c, &format!("t{i}"), None, None, 0).unwrap();
            delegate(&c, t.id, "x", i).unwrap();
        }
        let t = add(&c, "more", None, None, 0).unwrap();
        assert!(
            delegate(&c, t.id, "x", 100)
                .unwrap_err()
                .to_string()
                .contains("most allowed")
        );
        assert!(delegate(&c, t.id, "x", 86_400_000 + 100).is_ok());
    }
}
