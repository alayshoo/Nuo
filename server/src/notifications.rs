//! Notifications Nuo sends to the user's phone (`notify_user`), for what
//! they'd want to know while away: what a check found, a thread's result,
//! something time-sensitive. Nuo's replies stay in the chat; a notification
//! only points the user to them.
//!
//! The phone fetches them (`GET /v1/notifications`, which can wait for the
//! next one) and shows them as system notifications; tapping one opens the
//! conversation it came from. A few an hour at most, so a confused model
//! can't flood the phone.

use rusqlite::{Connection, params};
use serde::Serialize;

pub const MIGRATION: &str = "
CREATE TABLE notifications (
    id INTEGER PRIMARY KEY,
    conversation_id INTEGER REFERENCES conversations(id) ON DELETE SET NULL,
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    read_at INTEGER
);
";

pub const MAX_TITLE_CHARS: usize = 80;
pub const MAX_BODY_CHARS: usize = 500;
/// Notifications in any hour, and in any day.
pub const MAX_PER_HOUR: i64 = 5;
pub const MAX_PER_DAY: i64 = 20;
/// Returned at once at most.
pub const MAX_LISTED: i64 = 100;

const HOUR: i64 = 3_600_000;

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Notification {
    pub id: i64,
    /// Where it came from, to open when tapped; None if it was deleted.
    pub conversation_id: Option<i64>,
    pub title: String,
    pub body: String,
    pub created_at: i64,
    pub read_at: Option<i64>,
}

#[derive(Debug, thiserror::Error)]
pub enum NotifyError {
    #[error("{0}")]
    Invalid(String),
    #[error("{0}")]
    TooMany(String),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

/// Store a notification for the phone to fetch.
pub fn send(
    conn: &Connection,
    conversation_id: Option<i64>,
    title: &str,
    body: &str,
    now: i64,
) -> Result<Notification, NotifyError> {
    let (title, body) = (title.trim(), body.trim());
    if title.is_empty() || title.chars().count() > MAX_TITLE_CHARS {
        return Err(NotifyError::Invalid(format!(
            "title must be 1 to {MAX_TITLE_CHARS} characters"
        )));
    }
    if body.chars().count() > MAX_BODY_CHARS {
        return Err(NotifyError::Invalid(format!(
            "body must be at most {MAX_BODY_CHARS} characters: the details belong in your reply"
        )));
    }
    let since = |ms: i64| -> rusqlite::Result<i64> {
        conn.query_row(
            "SELECT COUNT(*) FROM notifications WHERE created_at > ?1",
            [now - ms],
            |r| r.get(0),
        )
    };
    if since(HOUR)? >= MAX_PER_HOUR || since(24 * HOUR)? >= MAX_PER_DAY {
        return Err(NotifyError::TooMany(format!(
            "you've sent the most notifications allowed ({MAX_PER_HOUR} an hour, {MAX_PER_DAY} a \
             day): put it in your reply instead"
        )));
    }
    conn.execute(
        "INSERT INTO notifications (conversation_id, title, body, created_at)
         VALUES (?1, ?2, ?3, ?4)",
        params![conversation_id, title, body, now],
    )?;
    Ok(Notification {
        id: conn.last_insert_rowid(),
        conversation_id,
        title: title.into(),
        body: body.into(),
        created_at: now,
        read_at: None,
    })
}

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Notification> {
    Ok(Notification {
        id: r.get(0)?,
        conversation_id: r.get(1)?,
        title: r.get(2)?,
        body: r.get(3)?,
        created_at: r.get(4)?,
        read_at: r.get(5)?,
    })
}

/// Oldest first: those after id `after`, or with none, the latest.
pub fn list(conn: &Connection, after: Option<i64>) -> rusqlite::Result<Vec<Notification>> {
    const COLUMNS: &str = "id, conversation_id, title, body, created_at, read_at";
    match after {
        Some(after) => conn
            .prepare(&format!(
                "SELECT {COLUMNS} FROM notifications WHERE id > ?1 ORDER BY id LIMIT ?2"
            ))?
            .query_map(params![after, MAX_LISTED], row)?
            .collect(),
        None => {
            let mut latest: Vec<Notification> = conn
                .prepare(&format!(
                    "SELECT {COLUMNS} FROM notifications ORDER BY id DESC LIMIT ?1"
                ))?
                .query_map([MAX_LISTED], row)?
                .collect::<Result<_, _>>()?;
            latest.reverse();
            Ok(latest)
        }
    }
}

pub fn unread(conn: &Connection) -> rusqlite::Result<i64> {
    conn.query_row(
        "SELECT COUNT(*) FROM notifications WHERE read_at IS NULL",
        [],
        |r| r.get(0),
    )
}

/// The user saw every notification up to id `up_to`.
pub fn mark_read(conn: &Connection, up_to: i64, now: i64) -> rusqlite::Result<usize> {
    conn.execute(
        "UPDATE notifications SET read_at = ?2 WHERE id <= ?1 AND read_at IS NULL",
        params![up_to, now],
    )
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
    fn notifications_are_sent_listed_and_read() {
        let c = db();
        assert!(send(&c, None, " ", "x", 0).is_err());
        assert!(send(&c, None, &"t".repeat(81), "x", 0).is_err());
        assert!(send(&c, None, "t", &"b".repeat(501), 0).is_err());
        let a = send(&c, None, " AAPL fell below 180 ", "It's at 175.", 1).unwrap();
        assert_eq!(
            (a.title.as_str(), a.body.as_str()),
            ("AAPL fell below 180", "It's at 175.")
        );
        let b = send(&c, None, "Passport", "", 2).unwrap();
        assert_eq!(list(&c, None).unwrap(), [a.clone(), b.clone()]);
        assert_eq!(list(&c, Some(a.id)).unwrap(), std::slice::from_ref(&b));
        assert_eq!(list(&c, Some(b.id)).unwrap(), []);
        assert_eq!(unread(&c).unwrap(), 2);
        assert_eq!(mark_read(&c, a.id, 3).unwrap(), 1);
        assert_eq!(unread(&c).unwrap(), 1);
        assert_eq!(list(&c, None).unwrap()[0].read_at, Some(3));
    }

    #[test]
    fn at_most_a_few_an_hour_and_a_day() {
        let c = db();
        for i in 0..MAX_PER_HOUR {
            send(&c, None, "t", "", i).unwrap();
        }
        let e = send(&c, None, "t", "", 10).unwrap_err();
        assert!(matches!(e, NotifyError::TooMany(_)), "{e}");
        // An hour on, more can go, until the day's are used.
        let mut now = HOUR + 10;
        for _ in MAX_PER_HOUR..MAX_PER_DAY {
            send(&c, None, "t", "", now).unwrap();
            now += HOUR / MAX_PER_HOUR + 1;
        }
        assert!(matches!(
            send(&c, None, "t", "", now + HOUR),
            Err(NotifyError::TooMany(_))
        ));
        assert!(send(&c, None, "t", "", 25 * HOUR + now).is_ok());
    }
}
