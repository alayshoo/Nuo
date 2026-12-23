//! Scheduled checks: what Nuo sets up to do later on its own.
//!
//! In the user's main chat, Nuo schedules a check ("tomorrow at 9, see if
//! the flight price dropped") with an instruction to itself, once or
//! repeating daily, weekly or monthly. When one is due, it runs as a turn
//! in the main chat: the turn starts with a note saying what the check is
//! instead of a user message, and Nuo's answer is there for the user to
//! read later. A check due while the vaults are locked (or the server is
//! down) runs once they are open again, and its note says it is late.
//!
//! Times are in the user's time zone (see `clock`), like the dates in the
//! prompt. A repeating check keeps its wall-clock time across clock
//! changes: it counts from the local date and time it was set for, and a
//! monthly one on the 31st runs on the last day of shorter months. When the
//! user's zone changes (they travel), waiting checks keep their local time
//! in the new zone, as a phone's alarms do ([`rezone`]).

use chrono::{Datelike, Duration, NaiveDateTime};

use crate::clock::Zone;
use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;

pub const MIGRATION: &str = "
CREATE TABLE checks (
    id INTEGER PRIMARY KEY,
    conversation_id INTEGER NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    -- Nuo's instruction to itself.
    what TEXT NOT NULL,
    -- The local date and time it was set for (YYYY-MM-DDTHH:MM): repeats count from it.
    local_time TEXT NOT NULL,
    repeat TEXT CHECK (repeat IN ('daily', 'weekly', 'monthly')),
    -- When it runs next, in Unix milliseconds.
    due_at INTEGER NOT NULL,
    created_at INTEGER NOT NULL,
    runs INTEGER NOT NULL DEFAULT 0,
    last_run_at INTEGER,
    -- Runs that failed in a row; a check stops after MAX_FAILURES.
    failures INTEGER NOT NULL DEFAULT 0,
    -- Set when it won't run again: a one-off that ran, cancelled, or failed.
    ended_at INTEGER,
    ended TEXT CHECK (ended IN ('done', 'cancelled', 'failed'))
);
CREATE INDEX checks_due ON checks(due_at) WHERE ended_at IS NULL;
ALTER TABLE turns ADD COLUMN check_id INTEGER;
ALTER TABLE conversations ADD COLUMN unread INTEGER NOT NULL DEFAULT 0;
";

/// Checks waiting at once.
pub const MAX_ACTIVE: i64 = 100;
pub const MAX_WHAT_CHARS: usize = 2000;
/// How soon and how late a check can be set for.
pub const MIN_AHEAD: Duration = Duration::minutes(5);
pub const MAX_AHEAD: Duration = Duration::days(366);
/// A check whose run fails this many times in a row stops.
pub const MAX_FAILURES: i64 = 3;

/// Check runs in a day, across all checks: a check that schedules another
/// each time it runs can't keep the model busy round the clock.
pub const MAX_RUNS_A_DAY: i64 = 48;
/// Running this much after it was due, its note says it is late.
const LATE: Duration = Duration::minutes(10);
/// How the model writes times, and how the app is shown them.
pub const TIME_FORMAT: &str = "%Y-%m-%d %H:%M";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Repeat {
    Daily,
    Weekly,
    Monthly,
}

impl Repeat {
    pub fn parse(s: &str) -> Option<Self> {
        match s.trim().to_ascii_lowercase().as_str() {
            "daily" => Some(Self::Daily),
            "weekly" => Some(Self::Weekly),
            "monthly" => Some(Self::Monthly),
            _ => None,
        }
    }

    fn as_str(self) -> &'static str {
        match self {
            Self::Daily => "daily",
            Self::Weekly => "weekly",
            Self::Monthly => "monthly",
        }
    }

    /// The `n`th occurrence after `start`; None past the calendar's end.
    fn nth(self, start: NaiveDateTime, n: u32) -> Option<NaiveDateTime> {
        match self {
            Self::Daily => start.checked_add_signed(Duration::days(n.into())),
            Self::Weekly => start.checked_add_signed(Duration::weeks(n.into())),
            Self::Monthly => {
                let months = start.month0() + n;
                let (year, month0) = (start.year() + (months / 12) as i32, months % 12);
                // The same day, or the month's last if it is shorter.
                let day = (1..=start.day())
                    .rev()
                    .find_map(|d| chrono::NaiveDate::from_ymd_opt(year, month0 + 1, d))?;
                Some(day.and_time(start.time()))
            }
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Check {
    pub id: i64,
    pub conversation_id: i64,
    pub what: String,
    /// The local date and time it was set for, as the model wrote it.
    pub local_time: String,
    pub repeat: Option<Repeat>,
    pub due_at: i64,
    pub created_at: i64,
    pub runs: i64,
    pub last_run_at: Option<i64>,
    /// The task on Nuo's list it is for, if any (see `tasks`).
    pub task_id: Option<i64>,
}

#[derive(Debug, thiserror::Error)]
pub enum CheckError {
    #[error("{0}")]
    Invalid(String),
    #[error("there is no waiting check with that id")]
    NotFound,
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

/// A local date and time (`YYYY-MM-DD HH:MM`; a `T` between works too).
pub fn parse_local(when: &str) -> Result<NaiveDateTime, CheckError> {
    let when = when.trim().replacen('T', " ", 1);
    NaiveDateTime::parse_from_str(&when, TIME_FORMAT)
        .or_else(|_| NaiveDateTime::parse_from_str(&when, "%Y-%m-%d %H:%M:%S"))
        .map_err(|_| {
            CheckError::Invalid(format!(
                "when must be a local date and time as YYYY-MM-DD HH:MM, not {when:?}"
            ))
        })
}

fn stored(local: NaiveDateTime) -> String {
    local.format("%Y-%m-%dT%H:%M").to_string()
}

/// Schedule a check in conversation `conversation_id` for `when`, a local
/// time in `zone`, once or repeating.
pub fn schedule(
    conn: &Connection,
    conversation_id: i64,
    when: &str,
    what: &str,
    repeat: Option<Repeat>,
    now: i64,
    zone: Zone,
) -> Result<Check, CheckError> {
    let what = what.trim();
    if what.is_empty() || what.chars().count() > MAX_WHAT_CHARS {
        return Err(CheckError::Invalid(format!(
            "what must be 1 to {MAX_WHAT_CHARS} characters"
        )));
    }
    let at = parse_local(when)?;
    let due_at = zone
        .instant(at)
        .ok_or_else(|| CheckError::Invalid("that time can't be scheduled".into()))?;
    if due_at < now + MIN_AHEAD.num_milliseconds() {
        return Err(CheckError::Invalid(format!(
            "when must be at least 5 minutes from now (it is now {}, {})",
            zone.show(now),
            zone.label(now)
        )));
    }
    if due_at > now + MAX_AHEAD.num_milliseconds() {
        return Err(CheckError::Invalid(
            "when must be within a year from now".into(),
        ));
    }
    let active: i64 = conn.query_row(
        "SELECT COUNT(*) FROM checks WHERE ended_at IS NULL",
        [],
        |r| r.get(0),
    )?;
    if active >= MAX_ACTIVE {
        return Err(CheckError::Invalid(format!(
            "there are already {MAX_ACTIVE} checks waiting: cancel some with cancel_check first"
        )));
    }
    conn.execute(
        "INSERT INTO checks (conversation_id, what, local_time, repeat, due_at, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
        params![
            conversation_id,
            what,
            stored(at),
            repeat.map(Repeat::as_str),
            due_at,
            now
        ],
    )?;
    Ok(get(conn, conn.last_insert_rowid())?.expect("just inserted"))
}

const SELECT: &str = "SELECT id, conversation_id, what, local_time, repeat, due_at, created_at,
                             runs, last_run_at, task_id FROM checks";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Check> {
    let repeat: Option<String> = r.get(4)?;
    Ok(Check {
        id: r.get(0)?,
        conversation_id: r.get(1)?,
        what: r.get(2)?,
        local_time: r.get::<_, String>(3)?.replacen('T', " ", 1),
        repeat: repeat.as_deref().and_then(Repeat::parse),
        due_at: r.get(5)?,
        created_at: r.get(6)?,
        runs: r.get(7)?,
        last_run_at: r.get(8)?,
        task_id: r.get(9)?,
    })
}

/// A waiting check.
pub fn get(conn: &Connection, id: i64) -> rusqlite::Result<Option<Check>> {
    conn.query_row(
        &format!("{SELECT} WHERE id = ?1 AND ended_at IS NULL"),
        [id],
        row,
    )
    .optional()
}

/// The checks waiting, soonest first.
pub fn active(conn: &Connection) -> rusqlite::Result<Vec<Check>> {
    conn.prepare(&format!(
        "{SELECT} WHERE ended_at IS NULL ORDER BY due_at, id"
    ))?
    .query_map([], row)?
    .collect()
}

/// The checks that ran turns in conversation `id`, finished ones included,
/// so the app can say what each turn was for.
pub fn ran_in(conn: &Connection, id: i64) -> rusqlite::Result<Vec<Check>> {
    conn.prepare(&format!(
        "{SELECT} WHERE id IN (SELECT check_id FROM turns WHERE conversation_id = ?1) ORDER BY id"
    ))?
    .query_map([id], row)?
    .collect()
}

/// Those due by `now`, soonest first.
pub fn due(conn: &Connection, now: i64) -> rusqlite::Result<Vec<Check>> {
    conn.prepare(&format!(
        "{SELECT} WHERE ended_at IS NULL AND due_at <= ?1 ORDER BY due_at, id"
    ))?
    .query_map([now], row)?
    .collect()
}

/// Tie check `id` to task `task` on Nuo's list, which must exist.
pub fn for_task(conn: &Connection, id: i64, task: i64) -> Result<Check, CheckError> {
    let exists: bool = conn.query_row(
        "SELECT EXISTS (SELECT 1 FROM tasks WHERE id = ?1)",
        [task],
        |r| r.get(0),
    )?;
    if !exists {
        return Err(CheckError::Invalid(format!("there is no task {task}")));
    }
    conn.execute(
        "UPDATE checks SET task_id = ?2 WHERE id = ?1",
        params![id, task],
    )?;
    get(conn, id)?.ok_or(CheckError::NotFound)
}

pub fn cancel(conn: &Connection, id: i64, now: i64) -> Result<(), CheckError> {
    let changed = conn.execute(
        "UPDATE checks SET ended_at = ?2, ended = 'cancelled' WHERE id = ?1 AND ended_at IS NULL",
        params![id, now],
    )?;
    if changed == 0 {
        return Err(CheckError::NotFound);
    }
    Ok(())
}

/// The note a check's turn starts with, in place of a user message.
pub fn note(check: &Check, now: i64, zone: Zone) -> String {
    let mut repeats = match check.repeat {
        Some(r) => format!(", repeating {}", r.as_str()),
        None => String::new(),
    };
    if let Some(t) = check.task_id {
        repeats.push_str(&format!(", for task {t} on your list"));
    }
    let late = if now - check.due_at > LATE.num_milliseconds() {
        format!(
            " It was due {}, so it runs late: judge whether it still makes sense.",
            zone.show(check.due_at)
        )
    } else {
        String::new()
    };
    format!(
        "[System: A check you scheduled on {} (check {}{repeats}) is due: \"{}\".{late} The user \
         isn't here: do what it says now, then write what they should know as a message they'll \
         read later; if it can't wait, also send them a notification. If nothing is worth telling \
         them, say so in one line.]",
        zone.show(check.created_at),
        check.id,
        check.what
    )
}

/// Record that check `id` ran in turn `turn_id`, inside the turn's
/// transaction: a one-off is done; a repeating one is due at its next
/// time after `now` (missed ones are skipped, not run in a row). The
/// conversation gets an unread mark.
pub fn ran(conn: &Connection, id: i64, turn_id: i64, now: i64, zone: Zone) -> rusqlite::Result<()> {
    let found: Option<(i64, String, Option<String>)> = conn
        .query_row(
            "SELECT conversation_id, local_time, repeat FROM checks WHERE id = ?1",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let Some((conversation_id, local_time, repeat)) = found else {
        return Ok(());
    };
    conn.execute(
        "UPDATE turns SET check_id = ?2 WHERE id = ?1",
        params![turn_id, id],
    )?;
    conn.execute(
        "UPDATE conversations SET unread = unread + 1 WHERE id = ?1",
        [conversation_id],
    )?;
    let next = repeat
        .as_deref()
        .and_then(Repeat::parse)
        .and_then(|r| next_after(r, &local_time, now, zone));
    match next {
        Some(due_at) => conn.execute(
            "UPDATE checks SET runs = runs + 1, last_run_at = ?2, failures = 0, due_at = ?3
             WHERE id = ?1 AND ended_at IS NULL",
            params![id, now, due_at],
        )?,
        None => conn.execute(
            "UPDATE checks SET runs = runs + 1, last_run_at = ?2, failures = 0,
                               ended_at = ?2, ended = 'done'
             WHERE id = ?1 AND ended_at IS NULL",
            params![id, now],
        )?,
    };
    Ok(())
}

/// The first time a check repeating `repeat` from `local_time` comes after `now`.
fn next_after(repeat: Repeat, local_time: &str, now: i64, zone: Zone) -> Option<i64> {
    let start = NaiveDateTime::parse_from_str(local_time, "%Y-%m-%dT%H:%M").ok()?;
    // Start near now rather than at the first time, however long it has run:
    // a little before, as clock changes and short months can put it later.
    let days = zone.local(now).map_or(0, |t| (t - start).num_days().max(0)) as u32;
    let from = match repeat {
        Repeat::Daily => days,
        Repeat::Weekly => days / 7,
        Repeat::Monthly => days / 31,
    }
    .saturating_sub(2)
    .max(1);
    (from..from + 400)
        .map_while(|n| repeat.nth(start, n))
        .filter_map(|t| zone.instant(t))
        .find(|&at| at > now)
}

/// The user's time zone changed from `old` to `new`: each waiting check
/// keeps the local time it was due at, now in `new`. Returns how many moved.
pub fn rezone(conn: &Connection, old: Zone, new: Zone) -> rusqlite::Result<usize> {
    let waiting: Vec<(i64, i64)> = conn
        .prepare("SELECT id, due_at FROM checks WHERE ended_at IS NULL")?
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<Result<_, _>>()?;
    let mut moved = 0;
    for (id, due_at) in waiting {
        let Some(due) = old.local(due_at).and_then(|t| new.instant(t)) else {
            continue;
        };
        if due != due_at {
            conn.execute(
                "UPDATE checks SET due_at = ?2 WHERE id = ?1",
                params![id, due],
            )?;
            moved += 1;
        }
    }
    Ok(moved)
}

/// A check's run failed (the model errored, the vaults locked): it is tried
/// again later, a little later each time. After [`MAX_FAILURES`] a one-off
/// stops; a repeating one gives up on this run and waits for its next time,
/// so an outage doesn't end it for good. Returns whether it stopped.
pub fn failed(conn: &Connection, id: i64, now: i64, zone: Zone) -> rusqlite::Result<bool> {
    conn.execute(
        "UPDATE checks SET failures = failures + 1,
                           due_at = ?2 + 600000 * (failures + 1)
         WHERE id = ?1 AND ended_at IS NULL",
        params![id, now],
    )?;
    let found: Option<(String, Option<String>, i64)> = conn
        .query_row(
            "SELECT local_time, repeat, failures FROM checks WHERE id = ?1 AND ended_at IS NULL",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    if let Some((local_time, Some(repeat), failures)) = found
        && failures >= MAX_FAILURES
        && let Some(next) =
            Repeat::parse(&repeat).and_then(|r| next_after(r, &local_time, now, zone))
    {
        conn.execute(
            "UPDATE checks SET failures = 0, due_at = ?2 WHERE id = ?1",
            params![id, next],
        )?;
        return Ok(false);
    }
    Ok(conn.execute(
        "UPDATE checks SET ended_at = ?2, ended = 'failed'
         WHERE id = ?1 AND ended_at IS NULL AND failures >= ?3",
        params![id, now, MAX_FAILURES],
    )? > 0)
}

/// How many check turns started since `since` (Unix ms), in all conversations.
pub fn runs_since(conn: &Connection, since: i64) -> rusqlite::Result<i64> {
    conn.query_row(
        "SELECT COUNT(*) FROM turns WHERE check_id IS NOT NULL AND started_at >= ?1",
        [since],
        |r| r.get(0),
    )
}

/// The user read the conversation: its checks' answers are no longer unread.
/// With `through`, the last turn the app showed, checks that wrote after it
/// stay unread: the app hasn't fetched them yet.
pub fn mark_read(
    conn: &Connection,
    conversation_id: i64,
    through: Option<i64>,
) -> rusqlite::Result<bool> {
    Ok(conn.execute(
        "UPDATE conversations SET unread = CASE WHEN ?2 IS NULL THEN 0 ELSE
             (SELECT COUNT(*) FROM turns
              WHERE conversation_id = ?1 AND (check_id IS NOT NULL OR wake IS NOT NULL) AND id > ?2) END
         WHERE id = ?1",
        params![conversation_id, through],
    )? > 0)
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
        c.execute(
            "INSERT INTO conversations (id, title, created_at, updated_at, main) VALUES (1, 'Nuo', 0, 0, 1)",
            [],
        )
        .unwrap();
        c
    }

    fn at(s: &str) -> i64 {
        Zone::default().instant(parse_local(s).unwrap()).unwrap()
    }

    fn turn(c: &Connection) -> i64 {
        c.execute(
            "INSERT INTO turns (conversation_id, model, stop, started_at, finished_at, model_calls,
                                prompt_tokens, completion_tokens, cost_usd, trace)
             VALUES (1, 'm', 'done', 0, 0, 1, 1, 1, 0, '[]')",
            [],
        )
        .unwrap();
        c.last_insert_rowid()
    }

    #[test]
    fn checks_are_scheduled_within_limits() {
        let c = db();
        let now = at("2026-12-22 10:00");
        let check = schedule(
            &c,
            1,
            "2026-12-23 09:00",
            " Check the flight price ",
            None,
            now,
            Zone::default(),
        )
        .unwrap();
        assert_eq!(check.what, "Check the flight price");
        assert_eq!(check.local_time, "2026-12-23 09:00");
        assert_eq!(check.due_at, at("2026-12-23 09:00"));
        // Also with a T, as ISO writes it.
        schedule(
            &c,
            1,
            "2026-12-23T09:00",
            "x",
            Some(Repeat::Weekly),
            now,
            Zone::default(),
        )
        .unwrap();
        for (when, why) in [
            ("2026-12-22 10:04", "at least 5 minutes"),
            ("2028-01-01 09:00", "within a year"),
            ("tomorrow", "YYYY-MM-DD HH:MM"),
            ("2026-13-01 09:00", "YYYY-MM-DD HH:MM"),
        ] {
            let e = schedule(&c, 1, when, "x", None, now, Zone::default())
                .unwrap_err()
                .to_string();
            assert!(e.contains(why), "{when}: {e}");
        }
        assert!(schedule(&c, 1, "2026-12-23 09:00", " ", None, now, Zone::default()).is_err());
        assert_eq!(active(&c).unwrap().len(), 2);
    }

    #[test]
    fn at_most_a_hundred_wait_at_once() {
        let c = db();
        let now = at("2026-12-22 10:00");
        for _ in 0..MAX_ACTIVE {
            schedule(&c, 1, "2026-12-23 09:00", "x", None, now, Zone::default()).unwrap();
        }
        let e = schedule(&c, 1, "2026-12-23 09:00", "x", None, now, Zone::default()).unwrap_err();
        assert!(e.to_string().contains("cancel"), "{e}");
        let first = active(&c).unwrap()[0].id;
        cancel(&c, first, now).unwrap();
        assert!(matches!(cancel(&c, first, now), Err(CheckError::NotFound)));
        schedule(&c, 1, "2026-12-23 09:00", "x", None, now, Zone::default()).unwrap();
    }

    #[test]
    fn a_one_off_is_done_after_it_runs_and_a_repeat_moves_on() {
        let c = db();
        let now = at("2026-12-22 10:00");
        let once = schedule(
            &c,
            1,
            "2026-12-23 09:00",
            "once",
            None,
            now,
            Zone::default(),
        )
        .unwrap();
        let weekly = schedule(
            &c,
            1,
            "2026-12-23 09:00",
            "weekly",
            Some(Repeat::Weekly),
            now,
            Zone::default(),
        )
        .unwrap();
        assert!(due(&c, now).unwrap().is_empty());
        let then = at("2026-12-23 09:00");
        assert_eq!(due(&c, then).unwrap().len(), 2);
        let t = turn(&c);
        ran(&c, once.id, t, then, Zone::default()).unwrap();
        ran(&c, weekly.id, turn(&c), then, Zone::default()).unwrap();
        assert_eq!(get(&c, once.id).unwrap(), None);
        let w = get(&c, weekly.id).unwrap().unwrap();
        assert_eq!(
            (w.due_at, w.runs, w.last_run_at),
            (at("2026-12-30 09:00"), 1, Some(then))
        );
        let (check_id, unread): (Option<i64>, i64) = c
            .query_row(
                "SELECT t.check_id, c.unread FROM turns t JOIN conversations c ON c.id = t.conversation_id WHERE t.id = ?1",
                [t],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert_eq!((check_id, unread), (Some(once.id), 2));
        // Read up to the turn before the last check's: that one stays unread.
        let last: i64 = c
            .query_row(
                "SELECT MAX(id) FROM turns WHERE check_id IS NOT NULL",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert!(mark_read(&c, 1, Some(last - 1)).unwrap());
        let unread = |c: &Connection| -> i64 {
            c.query_row("SELECT unread FROM conversations WHERE id = 1", [], |r| {
                r.get(0)
            })
            .unwrap()
        };
        assert_eq!(unread(&c), 1);
        assert!(mark_read(&c, 1, Some(last)).unwrap());
        assert_eq!(unread(&c), 0);
        // Missed weeks (the vaults were locked) are skipped, not run in a row.
        ran(
            &c,
            weekly.id,
            turn(&c),
            at("2027-01-20 12:00"),
            Zone::default(),
        )
        .unwrap();
        assert_eq!(
            get(&c, weekly.id).unwrap().unwrap().due_at,
            at("2027-01-27 09:00")
        );
    }

    #[test]
    fn monthly_checks_keep_their_day_or_the_months_last() {
        let start = parse_local("2027-01-31 08:30").unwrap();
        let months: Vec<String> = (1..=3)
            .map(|n| {
                Repeat::Monthly
                    .nth(start, n)
                    .unwrap()
                    .format("%Y-%m-%d %H:%M")
                    .to_string()
            })
            .collect();
        assert_eq!(
            months,
            ["2027-02-28 08:30", "2027-03-31 08:30", "2027-04-30 08:30"]
        );
        let dec = parse_local("2027-12-15 08:30").unwrap();
        assert_eq!(
            Repeat::Monthly.nth(dec, 1).unwrap().to_string(),
            "2028-01-15 08:30:00"
        );
    }

    #[test]
    fn checks_keep_their_local_time_in_the_users_zone_and_when_it_changes() {
        let c = db();
        let lisbon = Zone::parse("Europe/Lisbon").unwrap();
        let tokyo = Zone::parse("Asia/Tokyo").unwrap();
        let now = lisbon
            .instant(parse_local("2026-12-22 10:00").unwrap())
            .unwrap();
        let check = schedule(
            &c,
            1,
            "2026-12-23 09:00",
            "x",
            Some(Repeat::Daily),
            now,
            lisbon,
        )
        .unwrap();
        assert_eq!(lisbon.show(check.due_at), "Wed 2026-12-23 09:00");
        // The user flies to Tokyo: still 09:00, Tokyo's.
        assert_eq!(rezone(&c, lisbon, tokyo).unwrap(), 1);
        let due = get(&c, check.id).unwrap().unwrap().due_at;
        assert_eq!(tokyo.show(due), "Wed 2026-12-23 09:00");
        assert_eq!(rezone(&c, tokyo, tokyo).unwrap(), 0);
        // Repeats count on in the zone the run happens in.
        ran(&c, check.id, turn(&c), due, tokyo).unwrap();
        let next = get(&c, check.id).unwrap().unwrap().due_at;
        assert_eq!(tokyo.show(next), "Thu 2026-12-24 09:00");
    }

    #[test]
    fn failing_runs_back_off_then_stop() {
        let c = db();
        let now = at("2026-12-22 10:00");
        let check = schedule(&c, 1, "2026-12-22 11:00", "x", None, now, Zone::default()).unwrap();
        let then = at("2026-12-22 11:00");
        assert!(!failed(&c, check.id, then, Zone::default()).unwrap());
        assert_eq!(get(&c, check.id).unwrap().unwrap().due_at, then + 600_000);
        assert!(!failed(&c, check.id, then, Zone::default()).unwrap());
        assert_eq!(get(&c, check.id).unwrap().unwrap().due_at, then + 1_200_000);
        assert!(failed(&c, check.id, then, Zone::default()).unwrap());
        assert_eq!(get(&c, check.id).unwrap(), None);
    }

    #[test]
    fn a_repeating_check_that_keeps_failing_waits_for_its_next_time() {
        let c = db();
        let now = at("2026-12-22 10:00");
        let z = Zone::default();
        let check = schedule(&c, 1, "2026-12-22 11:00", "x", Some(Repeat::Daily), now, z).unwrap();
        let then = at("2026-12-22 11:00");
        assert!(!failed(&c, check.id, then, z).unwrap());
        assert!(!failed(&c, check.id, then, z).unwrap());
        // The third failure gives up on today's run, not on the check.
        assert!(!failed(&c, check.id, then, z).unwrap());
        let left = get(&c, check.id).unwrap().unwrap();
        assert_eq!(left.due_at, at("2026-12-23 11:00"));
    }

    #[test]
    fn a_daily_check_keeps_going_for_decades() {
        let z = Zone::default();
        let next = next_after(Repeat::Daily, "2026-12-22T09:00", at("2051-06-01 10:00"), z);
        assert_eq!(next, Some(at("2051-06-02 09:00")));
        let next = next_after(
            Repeat::Monthly,
            "2026-01-31T09:00",
            at("2051-02-10 10:00"),
            z,
        );
        assert_eq!(next, Some(at("2051-02-28 09:00")));
    }

    #[test]
    fn a_cancelled_check_that_ran_anyway_stays_cancelled() {
        let c = db();
        let now = at("2026-12-22 10:00");
        let check = schedule(&c, 1, "2026-12-22 11:00", "x", None, now, Zone::default()).unwrap();
        cancel(&c, check.id, now).unwrap();
        ran(
            &c,
            check.id,
            turn(&c),
            at("2026-12-22 11:00"),
            Zone::default(),
        )
        .unwrap();
        let ended: String = c
            .query_row("SELECT ended FROM checks WHERE id = ?1", [check.id], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(ended, "cancelled");
    }

    #[test]
    fn the_note_says_what_and_when_and_if_it_is_late() {
        let c = db();
        let now = at("2026-12-22 10:00");
        let check = schedule(
            &c,
            1,
            "2026-12-23 09:00",
            "See if AAPL fell below 180",
            Some(Repeat::Daily),
            now,
            Zone::default(),
        )
        .unwrap();
        let on_time = note(&check, check.due_at + 60_000, Zone::default());
        assert!(
            on_time.starts_with("[System: A check you scheduled on Tue 2026-12-22 10:00"),
            "{on_time}"
        );
        assert!(on_time.contains("repeating daily"));
        assert!(on_time.contains("\"See if AAPL fell below 180\""));
        assert!(!on_time.contains("runs late"), "{on_time}");
        let late = note(&check, check.due_at + 3_600_000, Zone::default());
        assert!(
            late.contains("It was due Wed 2026-12-23 09:00, so it runs late"),
            "{late}"
        );
    }
}
