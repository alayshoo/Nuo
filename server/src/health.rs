//! What the phone backs up from Health Connect, in the health vault.
//!
//! Each row is one kind of data on one day (steps on 3 December), or one
//! night or workout keyed by when it started, with the phone's own summary of
//! it as JSON. The phone also sends a digest of each row, computed its own
//! way, and asks for them back to see what the server is missing or has an
//! older version of: the server never has to agree with the phone on how
//! numbers are written.

use chrono::NaiveDate;
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use serde_json::value::RawValue;
use std::collections::BTreeMap;

/// Rows in one upload: the phone sends a year in a few batches.
pub const MAX_ROWS: usize = 2_000;

/// One row's data, as JSON: a day's figure is a few dozen bytes, a night with
/// its stages a few kilobytes.
const MAX_DATA_BYTES: usize = 64 * 1024;

/// Applied by the health vault after its first schema (see `vault::HEALTH_MIGRATIONS`).
pub const MIGRATION: &str = "CREATE TABLE backup_row (
        kind TEXT NOT NULL,             -- a metric key (steps), or nights, workouts, cycle
        key TEXT NOT NULL,              -- the day, or a night's or workout's start
        date TEXT NOT NULL,             -- the local day it belongs to, YYYY-MM-DD
        digest TEXT NOT NULL,           -- the phone's fingerprint of data
        data TEXT NOT NULL,             -- the phone's summary, JSON
        received_at INTEGER NOT NULL,   -- ms
        PRIMARY KEY (kind, key)
    );
    CREATE INDEX backup_row_date ON backup_row (date)";

#[derive(Debug)]
pub enum HealthError {
    Invalid(String),
    Db(rusqlite::Error),
}

impl From<rusqlite::Error> for HealthError {
    fn from(e: rusqlite::Error) -> Self {
        HealthError::Db(e)
    }
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Row {
    pub kind: String,
    pub key: String,
    pub date: String,
    pub digest: String,
    pub data: serde_json::Value,
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Upload {
    pub rows: Vec<Row>,
}

#[derive(Debug, Serialize, PartialEq)]
pub struct Stored {
    /// Rows written: new, or changed since the last upload.
    pub stored: usize,
    /// Rows the server already had exactly as sent.
    pub unchanged: usize,
}

/// What the server holds between two days: each kind's keys and their digests.
#[derive(Debug, Serialize, PartialEq)]
pub struct Backup {
    pub kinds: BTreeMap<String, BTreeMap<String, String>>,
    pub rows: usize,
    /// When the newest row in the range arrived (ms), if any did.
    pub last_received_at: Option<i64>,
}

/// Rows gone from Health Connect: by kind and key, and only if their day is within `from..=to`,
/// the stretch the phone just read in full.
#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Forget {
    pub from: String,
    pub to: String,
    pub rows: Vec<Gone>,
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Gone {
    pub kind: String,
    pub key: String,
}

#[derive(Debug, Serialize, PartialEq)]
pub struct Forgotten {
    pub forgotten: usize,
}

/// One row as kept, for the phone to rebuild what it read without reading it again.
#[derive(Debug, Serialize)]
pub struct Kept {
    pub kind: String,
    pub key: String,
    pub date: String,
    pub digest: String,
    /// As stored: checked, but not built up only to be written out again.
    pub data: Box<RawValue>,
}

/// Everything the server holds between two days, data and all.
#[derive(Debug, Serialize)]
pub struct Rows {
    pub rows: Vec<Kept>,
}

fn invalid(what: impl Into<String>) -> HealthError {
    HealthError::Invalid(what.into())
}

/// A kind is a short lower-case name: `steps`, `resting-heart-rate`, `nights`.
fn check_kind(kind: &str) -> Result<(), HealthError> {
    let ok = !kind.is_empty()
        && kind.len() <= 40
        && kind.starts_with(|c: char| c.is_ascii_lowercase())
        && kind
            .chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-');
    if ok {
        Ok(())
    } else {
        Err(invalid(format!(
            "kind {kind:?}: lower-case letters, digits and dashes, up to 40"
        )))
    }
}

pub fn parse_date(date: &str) -> Result<NaiveDate, HealthError> {
    // Only the plain form: dates are stored and compared as text, so "2026-1-5" or " 2026-01-05"
    // (which chrono's parser lets through) would sort into the wrong days.
    NaiveDate::parse_from_str(date, "%Y-%m-%d")
        .ok()
        .filter(|d| d.format("%Y-%m-%d").to_string() == date)
        .ok_or_else(|| invalid(format!("date {date:?}: YYYY-MM-DD")))
}

fn check(row: &Row) -> Result<String, HealthError> {
    check_kind(&row.kind)?;
    if row.key.is_empty() || row.key.len() > 64 || row.key.chars().any(char::is_control) {
        return Err(invalid(format!(
            "{} key: 1 to 64 bytes, no control characters",
            row.kind
        )));
    }
    parse_date(&row.date)?;
    if row.digest.is_empty()
        || row.digest.len() > 64
        || !row.digest.chars().all(|c| c.is_ascii_alphanumeric())
    {
        return Err(invalid(format!(
            "{} {}: digest is 1 to 64 letters and digits",
            row.kind, row.key
        )));
    }
    if !row.data.is_object() {
        return Err(invalid(format!(
            "{} {}: data is a JSON object",
            row.kind, row.key
        )));
    }
    let data = row.data.to_string();
    if data.len() > MAX_DATA_BYTES {
        return Err(invalid(format!(
            "{} {}: data over {} KiB",
            row.kind,
            row.key,
            MAX_DATA_BYTES / 1024
        )));
    }
    Ok(data)
}

/// Writes the rows, replacing any with the same kind and key, all or none.
pub fn store(c: &Connection, upload: Upload, now: i64) -> Result<Stored, HealthError> {
    if upload.rows.len() > MAX_ROWS {
        return Err(invalid(format!(
            "{} rows: up to {MAX_ROWS} at a time",
            upload.rows.len()
        )));
    }
    let rows = upload
        .rows
        .into_iter()
        .map(|r| check(&r).map(|data| (r, data)))
        .collect::<Result<Vec<_>, _>>()?;
    let tx = c.unchecked_transaction()?;
    let mut stored = 0;
    let mut unchanged = 0;
    {
        let mut same = tx.prepare(
            "SELECT 1 FROM backup_row WHERE kind = ?1 AND key = ?2 AND digest = ?3 AND date = ?4",
        )?;
        let mut put = tx.prepare(
            "INSERT INTO backup_row (kind, key, date, digest, data, received_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT (kind, key) DO UPDATE SET date = excluded.date, digest = excluded.digest,
                 data = excluded.data, received_at = excluded.received_at",
        )?;
        for (r, data) in &rows {
            if same.exists(params![r.kind, r.key, r.digest, r.date])? {
                unchanged += 1;
            } else {
                put.execute(params![r.kind, r.key, r.date, r.digest, data, now])?;
                stored += 1;
            }
        }
    }
    tx.commit()?;
    Ok(Stored { stored, unchanged })
}

/// Every row whose day is from `from` to `to`, both included.
pub fn backup(c: &Connection, from: NaiveDate, to: NaiveDate) -> Result<Backup, HealthError> {
    if from > to {
        return Err(invalid("from is after to"));
    }
    let mut q = c.prepare(
        "SELECT kind, key, digest, received_at FROM backup_row WHERE date >= ?1 AND date <= ?2",
    )?;
    let mut kinds: BTreeMap<String, BTreeMap<String, String>> = BTreeMap::new();
    let mut rows = 0;
    let mut last: Option<i64> = None;
    let mut it = q.query(params![from.to_string(), to.to_string()])?;
    while let Some(r) = it.next()? {
        let (kind, key, digest, at): (String, String, String, i64) =
            (r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?);
        kinds.entry(kind).or_default().insert(key, digest);
        rows += 1;
        last = Some(last.map_or(at, |l| l.max(at)));
    }
    Ok(Backup {
        kinds,
        rows,
        last_received_at: last,
    })
}

/// Deletes the rows named, all or none, but only those dated inside the range: a row outside
/// it wasn't part of the read that found it gone.
pub fn forget(c: &Connection, f: Forget) -> Result<Forgotten, HealthError> {
    let (from, to) = (parse_date(&f.from)?, parse_date(&f.to)?);
    if from > to {
        return Err(invalid("from is after to"));
    }
    if f.rows.len() > MAX_ROWS {
        return Err(invalid(format!(
            "{} rows: up to {MAX_ROWS} at a time",
            f.rows.len()
        )));
    }
    for g in &f.rows {
        check_kind(&g.kind)?;
        if g.key.is_empty() || g.key.len() > 64 {
            return Err(invalid(format!("{} key: 1 to 64 bytes", g.kind)));
        }
    }
    let tx = c.unchecked_transaction()?;
    let mut forgotten = 0;
    {
        let mut del = tx.prepare(
            "DELETE FROM backup_row WHERE kind = ?1 AND key = ?2 AND date >= ?3 AND date <= ?4",
        )?;
        for g in &f.rows {
            forgotten += del.execute(params![g.kind, g.key, from.to_string(), to.to_string()])?;
        }
    }
    tx.commit()?;
    Ok(Forgotten { forgotten })
}

/// The rows themselves between two days, oldest day first.
pub fn rows(c: &Connection, from: NaiveDate, to: NaiveDate) -> Result<Rows, HealthError> {
    if from > to {
        return Err(invalid("from is after to"));
    }
    let mut q = c.prepare(
        "SELECT kind, key, date, digest, data FROM backup_row WHERE date >= ?1 AND date <= ?2 ORDER BY date, kind, key",
    )?;
    let mut rows = Vec::new();
    let mut it = q.query(params![from.to_string(), to.to_string()])?;
    while let Some(r) = it.next()? {
        let data: String = r.get(4)?;
        rows.push(Kept {
            kind: r.get(0)?,
            key: r.get(1)?,
            date: r.get(2)?,
            digest: r.get(3)?,
            // Written by `store` from a JSON object: a row that no longer parses is left out, not fatal.
            data: match RawValue::from_string(data) {
                Ok(v) => v,
                Err(_) => continue,
            },
        });
    }
    Ok(Rows { rows })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch(MIGRATION).unwrap();
        c
    }

    fn row(kind: &str, key: &str, date: &str, digest: &str) -> Row {
        Row {
            kind: kind.into(),
            key: key.into(),
            date: date.into(),
            digest: digest.into(),
            data: json!({"value": 1}),
        }
    }

    #[test]
    fn stores_replaces_and_skips_unchanged() {
        let c = db();
        let up = |rows| store(&c, Upload { rows }, 10).unwrap();
        assert_eq!(
            up(vec![
                row("steps", "2026-12-01", "2026-12-01", "a1"),
                row("nights", "2026-12-01T23:00:00Z", "2026-12-02", "b2")
            ]),
            Stored {
                stored: 2,
                unchanged: 0
            }
        );
        assert_eq!(
            up(vec![
                row("steps", "2026-12-01", "2026-12-01", "a1"),
                row("steps", "2026-12-02", "2026-12-02", "c3")
            ]),
            Stored {
                stored: 1,
                unchanged: 1
            }
        );
        assert_eq!(
            up(vec![row("steps", "2026-12-01", "2026-12-01", "a9")]),
            Stored {
                stored: 1,
                unchanged: 0
            }
        );
        let b = backup(
            &c,
            parse_date("2026-12-01").unwrap(),
            parse_date("2026-12-31").unwrap(),
        )
        .unwrap();
        assert_eq!(b.rows, 3);
        assert_eq!(b.kinds["steps"]["2026-12-01"], "a9");
        assert_eq!(b.kinds["nights"]["2026-12-01T23:00:00Z"], "b2");
        assert_eq!(b.last_received_at, Some(10));
        let all = rows(
            &c,
            parse_date("2026-12-01").unwrap(),
            parse_date("2026-12-31").unwrap(),
        )
        .unwrap();
        assert_eq!(all.rows.len(), 3);
        assert_eq!(all.rows[0].kind, "steps");
        assert_eq!(all.rows[0].digest, "a9");
        assert!(
            rows(
                &c,
                parse_date("2026-12-31").unwrap(),
                parse_date("2026-12-01").unwrap()
            )
            .is_err()
        );
    }

    #[test]
    fn forgets_only_inside_the_range() {
        let c = db();
        store(
            &c,
            Upload {
                rows: vec![
                    row("steps", "2026-11-01", "2026-11-01", "a"),
                    row("steps", "2026-12-01", "2026-12-01", "b"),
                ],
            },
            1,
        )
        .unwrap();
        let gone = |k: &str| Gone {
            kind: "steps".into(),
            key: k.into(),
        };
        let f = forget(
            &c,
            Forget {
                from: "2026-11-15".into(),
                to: "2026-12-31".into(),
                rows: vec![gone("2026-11-01"), gone("2026-12-01"), gone("nope")],
            },
        )
        .unwrap();
        assert_eq!(f, Forgotten { forgotten: 1 });
        let left = rows(
            &c,
            parse_date("2026-01-01").unwrap(),
            parse_date("2026-12-31").unwrap(),
        )
        .unwrap();
        assert_eq!(left.rows.len(), 1);
        assert_eq!(left.rows[0].key, "2026-11-01");
        assert!(
            forget(
                &c,
                Forget {
                    from: "2026-12-31".into(),
                    to: "2026-01-01".into(),
                    rows: vec![]
                }
            )
            .is_err()
        );
    }

    #[test]
    fn numbers_come_back_exactly() {
        // The phone fingerprints what it rebuilds from these: a number off by its last digit would
        // look changed and be sent again on every open.
        let c = db();
        let text = r#"{"rows":[{"kind":"distance","key":"2026-12-01","date":"2026-12-01","digest":"a","data":{"value":7.234567891234567,"low":0.1,"high":1.0E-7}}]}"#;
        store(&c, serde_json::from_str(text).unwrap(), 1).unwrap();
        let back = rows(
            &c,
            parse_date("2026-12-01").unwrap(),
            parse_date("2026-12-01").unwrap(),
        )
        .unwrap();
        // As the phone reads it: the answer's own text.
        let back: serde_json::Value =
            serde_json::from_str(&serde_json::to_string(&back).unwrap()).unwrap();
        let data = &back["rows"][0]["data"];
        assert_eq!(data["value"].as_f64(), Some(7.234567891234567));
        assert_eq!(data["low"].as_f64(), Some(0.1));
        assert_eq!(data["high"].as_f64(), Some(1.0e-7));
        // A row that no longer reads as JSON is left out, and nothing of it gets into the answer.
        c.execute("UPDATE backup_row SET data = '{\"a\": 1}, {'", [])
            .unwrap();
        let day = parse_date("2026-12-01").unwrap();
        assert!(rows(&c, day, day).unwrap().rows.is_empty());
    }

    #[test]
    fn backup_is_by_day_range() {
        let c = db();
        store(
            &c,
            Upload {
                rows: vec![
                    row("steps", "2025-01-01", "2025-01-01", "a"),
                    row("steps", "2026-06-01", "2026-06-01", "b"),
                ],
            },
            1,
        )
        .unwrap();
        let b = backup(
            &c,
            parse_date("2026-01-01").unwrap(),
            parse_date("2026-12-31").unwrap(),
        )
        .unwrap();
        assert_eq!(b.rows, 1);
        assert!(
            backup(
                &c,
                parse_date("2026-02-01").unwrap(),
                parse_date("2026-01-01").unwrap()
            )
            .is_err()
        );
    }

    #[test]
    fn refuses_bad_rows_whole() {
        let c = db();
        for bad in [
            row("Steps", "2026-12-01", "2026-12-01", "a"),
            row("steps", "", "2026-12-01", "a"),
            row("steps", "2026-12-01", "1 Dec", "a"),
            row("steps", "2026-12-01", "2026-1-5", "a"),
            row("steps", "2026-12-01", " 2026-01-05", "a"),
            row("steps", "2026-12-01", "+2026-01-05", "a"),
            row("steps", "2026-12-01", "2026-12-01", "not hex!"),
        ] {
            let r = store(
                &c,
                Upload {
                    rows: vec![row("steps", "2026-11-30", "2026-11-30", "ok"), bad],
                },
                1,
            );
            assert!(matches!(r, Err(HealthError::Invalid(_))));
        }
        let mut list = row("steps", "2026-12-01", "2026-12-01", "a");
        list.data = json!([1, 2]);
        assert!(store(&c, Upload { rows: vec![list] }, 1).is_err());
        let b = backup(
            &c,
            parse_date("2026-01-01").unwrap(),
            parse_date("2026-12-31").unwrap(),
        )
        .unwrap();
        assert_eq!(b.rows, 0, "nothing from a refused upload is kept");
        let many = (0..=MAX_ROWS)
            .map(|i| row("steps", &format!("k{i}"), "2026-12-01", "a"))
            .collect();
        assert!(store(&c, Upload { rows: many }, 1).is_err());
    }
}
