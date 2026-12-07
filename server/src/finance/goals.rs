//! Goals: what the user is saving towards (`Goal` in `Ledger.kt`).

use std::str::FromStr;

use rusqlite::{Connection, OptionalExtension, params};
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};

use super::model::Series;

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Goal {
    pub id: i64,
    pub name: String,
    /// Exact decimals, in `currency`.
    pub target: String,
    pub saved: String,
    pub currency: String,
    pub series: Series,
    pub created_at: i64,
}

/// A new goal. `saved` defaults to 0 and `currency` to EUR.
#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewGoal {
    pub name: String,
    pub target: String,
    #[serde(default)]
    pub saved: Option<String>,
    #[serde(default)]
    pub currency: Option<String>,
    pub series: Series,
}

/// Fields to change; the others stay.
#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct GoalChange {
    pub name: Option<String>,
    pub target: Option<String>,
    pub saved: Option<String>,
    pub currency: Option<String>,
    pub series: Option<Series>,
}

/// Why a goal was refused; safe to show (names the field, not the value).
#[derive(Debug, thiserror::Error)]
pub enum GoalError {
    #[error("{0}")]
    Invalid(String),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

pub const MAX_NAME_CHARS: usize = 100;

pub fn list(conn: &Connection) -> rusqlite::Result<Vec<Goal>> {
    conn.prepare(&format!("{SELECT} ORDER BY created_at, id"))?
        .query_map([], row)?
        .collect()
}

pub fn get(conn: &Connection, id: i64) -> rusqlite::Result<Option<Goal>> {
    conn.query_row(&format!("{SELECT} WHERE id = ?1"), [id], row)
        .optional()
}

pub fn create(conn: &Connection, new: NewGoal, now: i64) -> Result<Goal, GoalError> {
    let name = name(&new.name)?;
    let target = target(&new.target)?;
    let saved = new.saved.as_deref().map(saved).transpose()?;
    let currency = new.currency.as_deref().map(currency).transpose()?;
    conn.execute(
        "INSERT INTO goals (name, target, saved, currency, series, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
        params![
            name,
            target,
            saved.unwrap_or_else(|| "0".into()),
            currency.unwrap_or_else(|| "EUR".into()),
            new.series.as_str(),
            now
        ],
    )?;
    Ok(get(conn, conn.last_insert_rowid())?.expect("just inserted"))
}

/// The goal as changed, or None if there is no such goal.
pub fn update(conn: &Connection, id: i64, change: GoalChange) -> Result<Option<Goal>, GoalError> {
    let Some(mut goal) = get(conn, id)? else {
        return Ok(None);
    };
    if let Some(n) = &change.name {
        goal.name = name(n)?;
    }
    if let Some(t) = &change.target {
        goal.target = target(t)?;
    }
    if let Some(s) = &change.saved {
        goal.saved = saved(s)?;
    }
    if let Some(c) = &change.currency {
        goal.currency = currency(c)?;
    }
    if let Some(s) = change.series {
        goal.series = s;
    }
    conn.execute(
        "UPDATE goals SET name = ?2, target = ?3, saved = ?4, currency = ?5, series = ?6
         WHERE id = ?1",
        params![
            id,
            goal.name,
            goal.target,
            goal.saved,
            goal.currency,
            goal.series.as_str()
        ],
    )?;
    Ok(Some(goal))
}

pub fn delete(conn: &Connection, id: i64) -> rusqlite::Result<bool> {
    Ok(conn.execute("DELETE FROM goals WHERE id = ?1", [id])? > 0)
}

const SELECT: &str = "SELECT id, name, target, saved, currency, series, created_at FROM goals";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Goal> {
    let series: String = r.get(5)?;
    Ok(Goal {
        id: r.get(0)?,
        name: r.get(1)?,
        target: r.get(2)?,
        saved: r.get(3)?,
        currency: r.get(4)?,
        // The table's CHECK allows only palette names.
        series: Series::parse(&series).ok_or_else(|| {
            rusqlite::Error::FromSqlConversionFailure(
                5,
                rusqlite::types::Type::Text,
                format!("unknown series {series:?}").into(),
            )
        })?,
        created_at: r.get(6)?,
    })
}

fn name(raw: &str) -> Result<String, GoalError> {
    let n = raw.trim();
    if n.is_empty() || n.chars().count() > MAX_NAME_CHARS {
        return Err(GoalError::Invalid(format!(
            "name must be 1 to {MAX_NAME_CHARS} characters"
        )));
    }
    // One line of plain text: no newlines, tabs or other control characters.
    if n.chars().any(char::is_control) {
        return Err(GoalError::Invalid(
            "name must not contain control characters".into(),
        ));
    }
    Ok(n.to_string())
}

/// A plain decimal, exactly: digits with an optional sign and point, no
/// exponents, separators or spaces, and few enough digits that nothing is
/// rounded away.
pub(crate) fn decimal(raw: &str) -> Option<Decimal> {
    let digits = raw.strip_prefix('-').unwrap_or(raw);
    let (int, frac) = digits.split_once('.').unwrap_or((digits, ""));
    if int.is_empty()
        || !int.bytes().all(|b| b.is_ascii_digit())
        || !frac.bytes().all(|b| b.is_ascii_digit())
        || (digits.contains('.') && frac.is_empty())
    {
        return None;
    }
    let significant = int.trim_start_matches('0').len() + frac.trim_end_matches('0').len();
    if significant > 28 {
        return None;
    }
    Decimal::from_str(raw).ok()
}

fn target(raw: &str) -> Result<String, GoalError> {
    match decimal(raw) {
        Some(d) if d > Decimal::ZERO => Ok(d.normalize().to_string()),
        _ => Err(GoalError::Invalid(
            "target must be a decimal above 0".into(),
        )),
    }
}

fn saved(raw: &str) -> Result<String, GoalError> {
    match decimal(raw) {
        Some(d) if d >= Decimal::ZERO => Ok(d.normalize().to_string()),
        _ => Err(GoalError::Invalid(
            "saved must be a decimal of 0 or more".into(),
        )),
    }
}

fn currency(raw: &str) -> Result<String, GoalError> {
    if raw.len() == 3 && raw.bytes().all(|b| b.is_ascii_uppercase()) {
        Ok(raw.to_string())
    } else {
        Err(GoalError::Invalid(
            "currency must be three capital letters, such as EUR".into(),
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    use crate::finance::test_db as db;

    fn new(name: &str, target: &str) -> NewGoal {
        NewGoal {
            name: name.into(),
            target: target.into(),
            saved: None,
            currency: None,
            series: Series::Jade,
        }
    }

    #[test]
    fn goals_are_created_listed_changed_and_deleted() {
        let c = db();
        let g = create(&c, new("  Jacket ", "180.00"), 1).unwrap();
        assert_eq!(
            (
                g.name.as_str(),
                g.target.as_str(),
                g.saved.as_str(),
                g.currency.as_str()
            ),
            ("Jacket", "180", "0", "EUR")
        );
        create(&c, new("Retirement", "500000"), 2).unwrap();
        let names: Vec<_> = list(&c).unwrap().into_iter().map(|g| g.name).collect();
        assert_eq!(names, ["Jacket", "Retirement"]);

        let g = update(
            &c,
            g.id,
            GoalChange {
                saved: Some("45.5".into()),
                series: Some(Series::Coral),
                ..GoalChange::default()
            },
        )
        .unwrap()
        .unwrap();
        assert_eq!((g.saved.as_str(), g.series), ("45.5", Series::Coral));
        assert_eq!(get(&c, g.id).unwrap().unwrap(), g);
        assert_eq!(update(&c, 99, GoalChange::default()).unwrap(), None);

        assert!(delete(&c, g.id).unwrap());
        assert!(!delete(&c, g.id).unwrap());
        assert_eq!(list(&c).unwrap().len(), 1);
    }

    #[test]
    fn plain_decimals_are_kept_exactly() {
        assert_eq!(target("0.10").unwrap(), "0.1");
        assert_eq!(target("007.50").unwrap(), "7.5");
        assert_eq!(saved("-0").unwrap(), "0");
        // 28 significant digits fit; leading and trailing zeros don't count.
        assert_eq!(
            target("0001234567890123456789012345678.000").unwrap(),
            "1234567890123456789012345678"
        );
    }

    #[test]
    fn bad_values_are_refused_and_change_nothing() {
        let c = db();
        for (name, target) in [
            ("", "10"),
            ("x", "0"),
            ("x", "-5"),
            ("x", "1e3"),
            ("x", "ten"),
            ("x", "1_000"),
            ("x", "+5"),
            ("x", " 5"),
            ("x", "5."),
            ("x", ".5"),
            ("x", "1.00000000000000000000000000001"),
        ] {
            assert!(
                matches!(create(&c, new(name, target), 0), Err(GoalError::Invalid(_))),
                "{name:?} {target:?}"
            );
        }
        let g = create(&c, new("Bike", "900"), 0).unwrap();
        let bad = GoalChange {
            name: Some("Bicycle".into()),
            saved: Some("-1".into()),
            ..GoalChange::default()
        };
        assert!(matches!(update(&c, g.id, bad), Err(GoalError::Invalid(_))));
        assert_eq!(get(&c, g.id).unwrap().unwrap().name, "Bike");
        let bad = GoalChange {
            currency: Some("eur".into()),
            ..GoalChange::default()
        };
        assert!(matches!(update(&c, g.id, bad), Err(GoalError::Invalid(_))));
    }
}
