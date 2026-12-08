//! Goals: what the user is saving towards (`Goal` in `Ledger.kt`), and the
//! products that feed them.
//!
//! A goal's sources say how much of each product is put towards it, as it
//! stands now: a fixed amount in the product's currency, not a share of its
//! value. Setting a source's amount to 0 removes it. What a goal has saved is
//! the sum of its sources, each converted to the goal's currency at the
//! latest exchange rate. A product whose latest value is below what its
//! sources commit, across all goals, is over-committed: the user should
//! lower some of them.

use std::{collections::HashMap, str::FromStr};

use rusqlite::{Connection, OptionalExtension, params};
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};

use super::fx::{self, Latest};
use super::model::Series;

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Goal {
    pub id: i64,
    pub name: String,
    /// Exact decimals, in `currency`.
    pub target: String,
    /// The sources' amounts in `currency`, at the latest rates, to the cent.
    /// Sources without a rate are left out (see `missing_rates`).
    pub saved: String,
    pub currency: String,
    pub series: Series,
    pub created_at: i64,
    pub sources: Vec<Source>,
    /// Some source's currency (or the goal's) has no exchange rate yet, so
    /// `saved` leaves it out.
    pub missing_rates: bool,
}

/// A product feeding a goal.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Source {
    pub id: i64,
    pub product_id: i64,
    /// In the product's currency, `currency`.
    pub amount: String,
    pub currency: String,
    /// `amount` in the goal's currency, to the cent; None without a rate.
    pub amount_in_goal_currency: Option<String>,
    /// The product's latest value is below what all its sources commit.
    pub over_committed: bool,
}

/// What a product commits to goals, against its latest value.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Commitment {
    pub product_id: i64,
    /// The product's currency, which every amount here is in.
    pub currency: String,
    /// The sum of its sources' amounts, across goals.
    pub committed: String,
    /// Its latest snapshot's value and date; None if it has none.
    pub value: Option<String>,
    pub value_date: Option<String>,
    /// How far `committed` is above `value`; None when it isn't.
    pub over_by: Option<String>,
}

/// A new goal. `currency` defaults to EUR. Nothing is saved until products
/// feed it.
#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewGoal {
    pub name: String,
    pub target: String,
    /// Refused: saved comes from the sources now.
    #[serde(default)]
    pub saved: Option<serde::de::IgnoredAny>,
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
    /// Refused, as in [`NewGoal`].
    #[serde(default)]
    pub saved: Option<serde::de::IgnoredAny>,
    pub currency: Option<String>,
    pub series: Option<Series>,
}

/// Why a goal or source was refused; safe to show (names the field, not the value).
#[derive(Debug, thiserror::Error)]
pub enum GoalError {
    #[error("{0}")]
    Invalid(String),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

pub const MAX_NAME_CHARS: usize = 100;

const NO_SAVED: &str =
    "saved comes from the products that feed the goal: set each one's amount in its sources";

/// Every goal with its sources, oldest first, and what each product feeding
/// them commits.
pub fn list_all(conn: &Connection) -> rusqlite::Result<(Vec<Goal>, Vec<Commitment>)> {
    let latest = Latest::load(conn)?;
    let commitments = commitments(conn)?;
    let over: HashMap<i64, bool> = commitments
        .iter()
        .map(|c| (c.product_id, c.over_by.is_some()))
        .collect();
    let mut sources: HashMap<i64, Vec<(Source, Decimal)>> = HashMap::new();
    let mut stmt = conn.prepare(
        "SELECT gs.id, gs.goal_id, gs.product_id, gs.amount, p.currency
         FROM goal_sources gs JOIN products p ON p.id = gs.product_id ORDER BY gs.id",
    )?;
    let rows = stmt.query_map([], |r| {
        Ok((
            r.get::<_, i64>(0)?,
            r.get::<_, i64>(1)?,
            r.get::<_, i64>(2)?,
            r.get::<_, String>(3)?,
            r.get::<_, String>(4)?,
        ))
    })?;
    for row in rows {
        let (id, goal_id, product_id, amount, currency) = row?;
        let exact = decimal(&amount).unwrap_or_default();
        sources.entry(goal_id).or_default().push((
            Source {
                id,
                product_id,
                amount,
                currency,
                amount_in_goal_currency: None,
                over_committed: over.get(&product_id).copied().unwrap_or(false),
            },
            exact,
        ));
    }
    let goals = conn
        .prepare(&format!("{SELECT} ORDER BY created_at, id"))?
        .query_map([], row)?
        .map(|g| {
            g.map(|g| {
                let feeding = sources.remove(&g.id).unwrap_or_default();
                with_sources(g, feeding, &latest)
            })
        })
        .collect::<rusqlite::Result<_>>()?;
    Ok((goals, commitments))
}

pub fn list(conn: &Connection) -> rusqlite::Result<Vec<Goal>> {
    Ok(list_all(conn)?.0)
}

pub fn get(conn: &Connection, id: i64) -> rusqlite::Result<Option<Goal>> {
    Ok(list(conn)?.into_iter().find(|g| g.id == id))
}

fn with_sources(mut goal: Goal, sources: Vec<(Source, Decimal)>, latest: &Latest) -> Goal {
    let mut saved = Decimal::ZERO;
    for (mut s, amount) in sources {
        // Too large to add up counts as unconverted, rather than a panic.
        match latest
            .convert(amount, &s.currency, &goal.currency)
            .and_then(|v| Some((v, saved.checked_add(v)?)))
        {
            Some((v, sum)) => {
                saved = sum;
                s.amount_in_goal_currency = Some(v.normalize().to_string());
            }
            None => goal.missing_rates = true,
        }
        goal.sources.push(s);
    }
    goal.saved = fx::cents(saved).to_string();
    goal
}

/// Products that feed goals: the sum of their sources against their latest
/// value, compared exactly.
pub fn commitments(conn: &Connection) -> rusqlite::Result<Vec<Commitment>> {
    let mut stmt = conn.prepare(
        "SELECT gs.product_id, p.currency, gs.amount,
                (SELECT value FROM snapshots s WHERE s.product_id = gs.product_id ORDER BY date DESC LIMIT 1),
                (SELECT max(date) FROM snapshots s WHERE s.product_id = gs.product_id)
         FROM goal_sources gs JOIN products p ON p.id = gs.product_id
         ORDER BY gs.product_id",
    )?;
    let rows = stmt.query_map([], |r| {
        Ok((
            r.get::<_, i64>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, Option<String>>(3)?,
            r.get::<_, Option<String>>(4)?,
        ))
    })?;
    let mut out: Vec<(Commitment, Decimal)> = Vec::new();
    for row in rows {
        let (product_id, currency, amount, value, value_date) = row?;
        let amount = decimal(&amount).unwrap_or_default();
        match out.last_mut() {
            // Saturating: a sum that large is over any value anyway.
            Some((c, sum)) if c.product_id == product_id => {
                *sum = sum.checked_add(amount).unwrap_or(Decimal::MAX)
            }
            _ => out.push((
                Commitment {
                    product_id,
                    currency,
                    committed: String::new(),
                    value,
                    value_date,
                    over_by: None,
                },
                amount,
            )),
        }
    }
    Ok(out
        .into_iter()
        .map(|(mut c, sum)| {
            c.committed = sum.normalize().to_string();
            c.over_by = c
                .value
                .as_deref()
                .and_then(decimal)
                .filter(|v| sum > *v)
                .map(|v| {
                    sum.checked_sub(v)
                        .unwrap_or(Decimal::MAX)
                        .normalize()
                        .to_string()
                });
            c
        })
        .collect())
}

pub fn create(conn: &Connection, new: NewGoal, now: i64) -> Result<Goal, GoalError> {
    if new.saved.is_some() {
        return Err(GoalError::Invalid(NO_SAVED.into()));
    }
    let name = name(&new.name)?;
    let target = target(&new.target)?;
    let currency = new.currency.as_deref().map(currency).transpose()?;
    conn.execute(
        "INSERT INTO goals (name, target, currency, series, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5)",
        params![
            name,
            target,
            currency.unwrap_or_else(|| "EUR".into()),
            new.series.as_str(),
            now
        ],
    )?;
    Ok(get(conn, conn.last_insert_rowid())?.expect("just inserted"))
}

/// The goal as changed, or None if there is no such goal.
pub fn update(conn: &Connection, id: i64, change: GoalChange) -> Result<Option<Goal>, GoalError> {
    if change.saved.is_some() {
        return Err(GoalError::Invalid(NO_SAVED.into()));
    }
    let Some(mut goal) = get(conn, id)? else {
        return Ok(None);
    };
    if let Some(n) = &change.name {
        goal.name = name(n)?;
    }
    if let Some(t) = &change.target {
        goal.target = target(t)?;
    }
    if let Some(c) = &change.currency {
        goal.currency = currency(c)?;
    }
    if let Some(s) = change.series {
        goal.series = s;
    }
    conn.execute(
        "UPDATE goals SET name = ?2, target = ?3, currency = ?4, series = ?5 WHERE id = ?1",
        params![
            id,
            goal.name,
            goal.target,
            goal.currency,
            goal.series.as_str()
        ],
    )?;
    get(conn, id).map_err(Into::into)
}

/// Removes the goal and its sources; the products are untouched.
pub fn delete(conn: &Connection, id: i64) -> rusqlite::Result<bool> {
    Ok(conn.execute("DELETE FROM goals WHERE id = ?1", [id])? > 0)
}

/// How much of a product feeds a goal: a decimal of 0 or more, in the
/// product's currency. 0 removes the source. The goal as it now is, or None
/// if there is no such goal.
///
/// Debts can't feed goals, and an archived product can't start to (one that
/// already does can still be changed or removed). An amount above the
/// product's value is allowed: the product shows as over-committed.
pub fn set_source(
    conn: &Connection,
    goal_id: i64,
    product_id: i64,
    amount: &str,
) -> Result<Option<Goal>, GoalError> {
    let amount = match decimal(amount.trim()) {
        Some(d) if d >= Decimal::ZERO => d.normalize(),
        _ => {
            return Err(GoalError::Invalid(
                "amount must be a decimal of 0 or more (0 removes the source)".into(),
            ));
        }
    };
    let exists: bool = conn
        .query_row("SELECT 1 FROM goals WHERE id = ?1", [goal_id], |_| Ok(()))
        .optional()?
        .is_some();
    if !exists {
        return Ok(None);
    }
    if amount.is_zero() {
        conn.execute(
            "DELETE FROM goal_sources WHERE goal_id = ?1 AND product_id = ?2",
            [goal_id, product_id],
        )?;
        return get(conn, goal_id).map_err(Into::into);
    }
    let product: Option<(bool, bool)> = conn
        .query_row(
            "SELECT p.archived, a.is_liability FROM products p
             JOIN asset_classes a ON a.id = p.asset_class_id WHERE p.id = ?1",
            [product_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let Some((archived, liability)) = product else {
        return Err(GoalError::Invalid("there is no such product".into()));
    };
    if liability {
        return Err(GoalError::Invalid("a debt can't feed a goal".into()));
    }
    let feeds: bool = conn
        .query_row(
            "SELECT 1 FROM goal_sources WHERE goal_id = ?1 AND product_id = ?2",
            [goal_id, product_id],
            |_| Ok(()),
        )
        .optional()?
        .is_some();
    if archived && !feeds {
        return Err(GoalError::Invalid(
            "an archived product can't start feeding a goal".into(),
        ));
    }
    conn.execute(
        "INSERT INTO goal_sources (goal_id, product_id, amount) VALUES (?1, ?2, ?3)
         ON CONFLICT (goal_id, product_id) DO UPDATE SET amount = excluded.amount",
        params![goal_id, product_id, amount.to_string()],
    )?;
    get(conn, goal_id).map_err(Into::into)
}

const SELECT: &str = "SELECT id, name, target, currency, series, created_at FROM goals";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Goal> {
    let series: String = r.get(4)?;
    Ok(Goal {
        id: r.get(0)?,
        name: r.get(1)?,
        target: r.get(2)?,
        saved: "0".into(),
        currency: r.get(3)?,
        // The table's CHECK allows only palette names.
        series: Series::parse(&series).ok_or_else(|| {
            rusqlite::Error::FromSqlConversionFailure(
                4,
                rusqlite::types::Type::Text,
                format!("unknown series {series:?}").into(),
            )
        })?,
        created_at: r.get(5)?,
        sources: Vec::new(),
        missing_rates: false,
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

    use crate::finance::{fx, test_db as db};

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
                target: Some("200".into()),
                series: Some(Series::Coral),
                ..GoalChange::default()
            },
        )
        .unwrap()
        .unwrap();
        assert_eq!((g.target.as_str(), g.series), ("200", Series::Coral));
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
            target: Some("-1".into()),
            ..GoalChange::default()
        };
        assert!(matches!(update(&c, g.id, bad), Err(GoalError::Invalid(_))));
        assert_eq!(get(&c, g.id).unwrap().unwrap().name, "Bike");
        let bad = GoalChange {
            currency: Some("eur".into()),
            ..GoalChange::default()
        };
        assert!(matches!(update(&c, g.id, bad), Err(GoalError::Invalid(_))));
        // Saved isn't typed in any more.
        let bad: GoalChange = serde_json::from_str(r#"{"saved": "5"}"#).unwrap();
        assert!(
            matches!(update(&c, g.id, bad), Err(GoalError::Invalid(m)) if m.contains("sources"))
        );
    }

    /// Products: 1 EUR savings, 2 USD brokerage, 3 a mortgage, 4 archived.
    fn holdings(c: &Connection) {
        c.execute_batch(
            "INSERT INTO institutions (id, name, type, created_at) VALUES (1, 'B', 'bank', 0);
             INSERT INTO asset_classes (id, name, series) VALUES (1, 'Cash', 'teal');
             INSERT INTO asset_classes (id, name, series, is_liability) VALUES (2, 'Debt', 'coral', 1);
             INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (1, 1, 1, 'Savings', 'EUR', 0), (2, 1, 1, 'Brokerage', 'USD', 0),
                      (3, 1, 2, 'Mortgage', 'EUR', 0);
             INSERT INTO products (id, institution_id, asset_class_id, name, currency, archived, created_at)
               VALUES (4, 1, 1, 'Old', 'EUR', 1, 0);
             INSERT INTO snapshots (product_id, date, value) VALUES
               (1, '2026-11-01', '5000'), (1, '2026-12-01', '3000'), (2, '2026-12-01', '1200');",
        )
        .unwrap();
        fx::store(
            c,
            &[fx::Rate {
                date: "2026-12-07".into(),
                currency: "USD".into(),
                rate: "1.2".into(),
            }],
        )
        .unwrap();
    }

    #[test]
    fn sources_feed_a_goal_in_its_currency() {
        let c = db();
        holdings(&c);
        let g = create(&c, new("Holiday", "5000"), 0).unwrap();
        let g = set_source(&c, g.id, 1, "2000").unwrap().unwrap();
        let g = set_source(&c, g.id, 2, "600.00").unwrap().unwrap();
        assert_eq!(g.saved, "2500");
        assert!(!g.missing_rates);
        let usd = &g.sources[1];
        assert_eq!(
            (
                usd.amount.as_str(),
                usd.currency.as_str(),
                usd.amount_in_goal_currency.as_deref()
            ),
            ("600", "USD", Some("500"))
        );
        // Changed, then removed with 0.
        let g = set_source(&c, g.id, 1, "2500").unwrap().unwrap();
        assert_eq!((g.sources.len(), g.saved.as_str()), (2, "3000"));
        let g = set_source(&c, g.id, 1, "0").unwrap().unwrap();
        assert_eq!((g.sources.len(), g.saved.as_str()), (1, "500"));
        // In dollars, the dollars are as they are.
        let g = update(
            &c,
            g.id,
            GoalChange {
                currency: Some("USD".into()),
                ..GoalChange::default()
            },
        )
        .unwrap()
        .unwrap();
        assert_eq!(g.saved, "600");
        // A currency without a rate is left out, and said to be.
        let g = update(
            &c,
            g.id,
            GoalChange {
                currency: Some("JPY".into()),
                ..GoalChange::default()
            },
        )
        .unwrap()
        .unwrap();
        assert_eq!((g.saved.as_str(), g.missing_rates), ("0", true));
        assert_eq!(g.sources[0].amount_in_goal_currency, None);
        // Deleting the goal takes its sources; deleting a product takes its.
        assert!(delete(&c, g.id).unwrap());
        let n: i64 = c
            .query_row("SELECT count(*) FROM goal_sources", [], |r| r.get(0))
            .unwrap();
        assert_eq!(n, 0);
    }

    #[test]
    fn sources_are_checked() {
        let c = db();
        holdings(&c);
        let g = create(&c, new("Car", "10000"), 0).unwrap();
        for (product, amount) in [
            (1, "-1"),
            (1, "ten"),
            (1, "1e3"),
            (9, "10"),
            (3, "10"),
            (4, "10"),
        ] {
            assert!(
                matches!(
                    set_source(&c, g.id, product, amount),
                    Err(GoalError::Invalid(_))
                ),
                "{product} {amount}"
            );
        }
        assert_eq!(set_source(&c, 99, 1, "10").unwrap(), None);
        // Removing what isn't there is fine.
        assert!(
            set_source(&c, g.id, 4, "0")
                .unwrap()
                .unwrap()
                .sources
                .is_empty()
        );
        // An archived product that already feeds a goal can still be changed.
        set_source(&c, g.id, 1, "100").unwrap();
        c.execute("UPDATE products SET archived = 1 WHERE id = 1", [])
            .unwrap();
        assert_eq!(
            set_source(&c, g.id, 1, "50").unwrap().unwrap().sources[0].amount,
            "50"
        );
    }

    #[test]
    fn a_feeding_product_keeps_its_currency_and_stays_an_asset() {
        use crate::finance::holdings::{self, AssetClassChange, HoldingError, ProductChange};
        let c = db();
        holdings(&c);
        let g = create(&c, new("Car", "10"), 0).unwrap();
        set_source(&c, g.id, 1, "1").unwrap();
        let usd = ProductChange {
            currency: Some("USD".into()),
            ..ProductChange::default()
        };
        assert!(matches!(
            holdings::update_product(&c, 1, usd),
            Err(HoldingError::Conflict(_))
        ));
        let to_debt = ProductChange {
            asset_class_id: Some(2),
            ..ProductChange::default()
        };
        assert!(matches!(
            holdings::update_product(&c, 1, to_debt),
            Err(HoldingError::Conflict(_))
        ));
        let debt = AssetClassChange {
            is_liability: Some(true),
            ..AssetClassChange::default()
        };
        assert!(matches!(
            holdings::update_asset_class(&c, 1, debt),
            Err(HoldingError::Conflict(_))
        ));
        // The same currency again is no change.
        let eur = ProductChange {
            currency: Some("EUR".into()),
            ..ProductChange::default()
        };
        holdings::update_product(&c, 1, eur).unwrap();
        // The view counts in cents: 0.1 + 0.2 is exactly 0.3.
        let g2 = create(&c, new("Tiny", "1"), 0).unwrap();
        set_source(&c, g.id, 1, "0.1").unwrap();
        set_source(&c, g2.id, 1, "0.2").unwrap();
        c.execute(
            "INSERT INTO snapshots (product_id, date, value) VALUES (1, '2026-12-07', '0.3')",
            [],
        )
        .unwrap();
        let over: bool = c
            .query_row(
                "SELECT over_committed FROM v_commitments WHERE product_id = 1",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert!(!over);
        assert_eq!(list_all(&c).unwrap().1[0].over_by, None);
    }

    #[test]
    fn amounts_too_large_to_add_up_do_not_panic() {
        let c = db();
        holdings(&c);
        fx::store(
            &c,
            &[fx::Rate {
                date: "2026-12-07".into(),
                currency: "IDR".into(),
                rate: "20000".into(),
            }],
        )
        .unwrap();
        let mut goal = new("A", "1");
        goal.currency = Some("IDR".into());
        let a = create(&c, goal, 0).unwrap();
        let huge = "9000000000000000000000000000";
        // Converted, a dollar source is beyond what a decimal holds.
        let g = set_source(&c, a.id, 2, huge).unwrap().unwrap();
        assert!(g.missing_rates);
        // Nine goals' worth of one product is past what a decimal holds.
        for _ in 0..9 {
            let g = create(&c, new("B", "1"), 0).unwrap();
            set_source(&c, g.id, 1, huge).unwrap();
        }
        let (_, commitments) = list_all(&c).unwrap();
        assert!(commitments[0].over_by.is_some());
        // And with the account overdrawn, the shortfall can't be subtracted.
        c.execute(
            "INSERT INTO snapshots (product_id, date, value) VALUES (1, '2026-12-06', '-5')",
            [],
        )
        .unwrap();
        let (_, commitments) = list_all(&c).unwrap();
        assert!(commitments[0].over_by.is_some());
    }

    #[test]
    fn a_product_below_what_it_commits_is_over_committed() {
        let c = db();
        holdings(&c);
        let holiday = create(&c, new("Holiday", "5000"), 0).unwrap();
        let car = create(&c, new("Car", "5000"), 0).unwrap();
        set_source(&c, holiday.id, 1, "2000").unwrap();
        set_source(&c, car.id, 1, "1000").unwrap();
        set_source(&c, car.id, 2, "100").unwrap();
        // 3000 committed against the latest 3000: fine.
        let (goals, commitments) = list_all(&c).unwrap();
        assert!(
            goals
                .iter()
                .flat_map(|g| &g.sources)
                .all(|s| !s.over_committed)
        );
        assert_eq!(
            commitments[0],
            Commitment {
                product_id: 1,
                currency: "EUR".into(),
                committed: "3000".into(),
                value: Some("3000".into()),
                value_date: Some("2026-12-01".into()),
                over_by: None,
            }
        );
        // The value falls: both goals' sources from it warn.
        c.execute(
            "INSERT INTO snapshots (product_id, date, value) VALUES (1, '2026-12-05', '2500.50')",
            [],
        )
        .unwrap();
        let (goals, commitments) = list_all(&c).unwrap();
        assert_eq!(commitments[0].over_by.as_deref(), Some("499.5"));
        assert_eq!(commitments[1].over_by, None);
        let flags: Vec<(i64, bool)> = goals
            .iter()
            .flat_map(|g| &g.sources)
            .map(|s| (s.product_id, s.over_committed))
            .collect();
        assert_eq!(flags, [(1, true), (1, true), (2, false)]);

        // The views the model reads say the same.
        let over: Vec<(i64, f64, bool)> = c
            .prepare("SELECT product_id, committed, over_committed FROM v_commitments ORDER BY product_id")
            .unwrap()
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
            .unwrap()
            .collect::<rusqlite::Result<_>>()
            .unwrap();
        assert_eq!(over, [(1, 3000.0, true), (2, 100.0, false)]);
        let eur: Vec<(String, Option<String>, Option<f64>)> = c
            .prepare("SELECT product, eur_rate, signed_value_eur FROM v_latest_snapshots ORDER BY product_id")
            .unwrap()
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
            .unwrap()
            .collect::<rusqlite::Result<_>>()
            .unwrap();
        assert_eq!(
            eur,
            [
                ("Savings".into(), Some("1".into()), Some(2500.5)),
                ("Brokerage".into(), Some("1.2".into()), Some(1000.0)),
            ]
        );
        let n: i64 = c
            .query_row("SELECT count(*) FROM v_goal_sources", [], |r| r.get(0))
            .unwrap();
        assert_eq!(n, 3);
    }
}
