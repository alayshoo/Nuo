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
    /// In the product's currency, `currency`. With `units`, what they are
    /// worth at the product's latest unit price, to the cent.
    pub amount: String,
    /// Units of the product committed (shares, fund units), so `amount`
    /// floats with its price; left out for a fixed amount.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub units: Option<String>,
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
    for r in source_rows(conn)? {
        sources.entry(r.goal_id).or_default().push((
            Source {
                id: r.id,
                product_id: r.product_id,
                amount: r.amount.normalize().to_string(),
                units: r.units,
                currency: r.currency,
                amount_in_goal_currency: None,
                over_committed: over.get(&r.product_id).copied().unwrap_or(false),
            },
            r.amount,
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
    let mut rows = source_rows(conn)?;
    rows.sort_by_key(|r| (r.product_id, r.id));
    let mut latest = conn.prepare(
        "SELECT value, date FROM snapshots WHERE product_id = ?1 ORDER BY date DESC LIMIT 1",
    )?;
    let mut out: Vec<(Commitment, Decimal)> = Vec::new();
    for r in rows {
        let (product_id, currency, amount) = (r.product_id, r.currency, r.amount);
        match out.last_mut() {
            // Saturating: a sum that large is over any value anyway.
            Some((c, sum)) if c.product_id == product_id => {
                *sum = sum.checked_add(amount).unwrap_or(Decimal::MAX)
            }
            _ => {
                let (value, value_date) = latest
                    .query_row([product_id], |r| {
                        Ok((
                            r.get::<_, Option<String>>(0)?,
                            r.get::<_, Option<String>>(1)?,
                        ))
                    })
                    .optional()?
                    .unwrap_or((None, None));
                out.push((
                    Commitment {
                        product_id,
                        currency,
                        committed: String::new(),
                        value,
                        value_date,
                        over_by: None,
                    },
                    amount,
                ))
            }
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

/// A goal source as stored, with what it is worth now.
struct SourceRow {
    id: i64,
    goal_id: i64,
    product_id: i64,
    currency: String,
    units: Option<String>,
    /// The fixed amount, or what `units` are worth at the latest unit price
    /// (to the cent; the stored amount when the product has no price).
    amount: Decimal,
}

fn source_rows(conn: &Connection) -> rusqlite::Result<Vec<SourceRow>> {
    let mut stmt = conn.prepare(
        "SELECT gs.id, gs.goal_id, gs.product_id, gs.amount, p.currency, gs.units
         FROM goal_sources gs JOIN products p ON p.id = gs.product_id ORDER BY gs.id",
    )?;
    let rows = stmt
        .query_map([], |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, i64>(1)?,
                r.get::<_, i64>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
                r.get::<_, Option<String>>(5)?,
            ))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut prices: HashMap<i64, Option<(Decimal, Decimal)>> = HashMap::new();
    let mut out = Vec::with_capacity(rows.len());
    for (id, goal_id, product_id, amount, currency, units) in rows {
        let stored = decimal(&amount).unwrap_or_default();
        let amount = match units.as_deref().and_then(decimal) {
            Some(u) => {
                if let std::collections::hash_map::Entry::Vacant(e) = prices.entry(product_id) {
                    e.insert(unit_price(conn, product_id)?);
                }
                prices[&product_id]
                    .and_then(|p| worth(u, p))
                    .unwrap_or(stored)
            }
            None => stored,
        };
        out.push(SourceRow {
            id,
            goal_id,
            product_id,
            currency,
            units,
            amount,
        });
    }
    Ok(out)
}

/// The value and quantity of the product's latest snapshot that has a
/// quantity: its price per unit is one over the other.
fn unit_price(conn: &Connection, product_id: i64) -> rusqlite::Result<Option<(Decimal, Decimal)>> {
    let mut stmt = conn.prepare(
        "SELECT value, quantity FROM snapshots
         WHERE product_id = ?1 AND quantity IS NOT NULL ORDER BY date DESC",
    )?;
    let rows = stmt.query_map([product_id], |r| {
        Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
    })?;
    for row in rows {
        let (value, quantity) = row?;
        if let (Some(v), Some(q)) = (decimal(&value), decimal(&quantity))
            && !q.is_zero()
        {
            // A price of 0 or below prices nothing.
            return Ok(
                (v.is_sign_positive() == q.is_sign_positive() && !v.is_zero()).then_some((v, q)),
            );
        }
    }
    Ok(None)
}

/// `units` at value / quantity each, to the cent; None if it overflows.
fn worth(units: Decimal, (value, quantity): (Decimal, Decimal)) -> Option<Decimal> {
    Some(fx::cents(value.checked_mul(units)?.checked_div(quantity)?))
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
pub fn set_source(
    conn: &Connection,
    goal_id: i64,
    product_id: i64,
    amount: &str,
) -> Result<Option<Goal>, GoalError> {
    set_source_units(conn, goal_id, product_id, amount, None)
}

/// [`set_source`], or with `units` the source commits that many units of the product instead,
/// and is worth them at its latest unit price: `amount` is then only kept
/// for a product with no snapshot that has a quantity (it may be 0 when the
/// product has one). Units of 0 remove the source.
///
/// Debts can't feed goals, and an archived product can't start to (one that
/// already does can still be changed or removed). An amount above the
/// product's value is allowed: the product shows as over-committed.
pub fn set_source_units(
    conn: &Connection,
    goal_id: i64,
    product_id: i64,
    amount: &str,
    units: Option<&str>,
) -> Result<Option<Goal>, GoalError> {
    let mut amount = match decimal(amount.trim()) {
        Some(d) if d >= Decimal::ZERO => d.normalize(),
        _ => {
            return Err(GoalError::Invalid(
                "amount must be a decimal of 0 or more (0 removes the source)".into(),
            ));
        }
    };
    let units = match units.map(|u| decimal(u.trim())) {
        None => None,
        Some(Some(u)) if u >= Decimal::ZERO => Some(u.normalize()),
        Some(_) => {
            return Err(GoalError::Invalid(
                "units must be a decimal of 0 or more (0 removes the source)".into(),
            ));
        }
    };
    if let Some(u) = units {
        amount = if u.is_zero() {
            Decimal::ZERO
        } else {
            match unit_price(conn, product_id)? {
                Some(p) => worth(u, p)
                    .ok_or_else(|| GoalError::Invalid("units are too many to price".into()))?,
                None if amount.is_zero() => {
                    return Err(GoalError::Invalid(
                        "this product has no snapshot with a quantity to price its units: give an amount too".into(),
                    ));
                }
                None => amount,
            }
        };
        // Worth less than a cent still feeds the goal.
        if !u.is_zero() && amount.is_zero() {
            amount = Decimal::new(1, 2);
        }
    }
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
        "INSERT INTO goal_sources (goal_id, product_id, amount, units) VALUES (?1, ?2, ?3, ?4)
         ON CONFLICT (goal_id, product_id) DO UPDATE SET amount = excluded.amount, units = excluded.units",
        params![goal_id, product_id, amount.to_string(), units.map(|u| u.to_string())],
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
    fn units_float_with_the_latest_unit_price() {
        let c = db();
        holdings(&c);
        c.execute_batch(
            "INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (5, 1, 1, 'World fund', 'EUR', 0);
             INSERT INTO snapshots (product_id, date, value, quantity) VALUES
               (5, '2026-11-01', '1000', '10');",
        )
        .unwrap();
        let g = create(&c, new("Retirement", "100000"), 0).unwrap();
        // The amount is worked out from the price; the one given is ignored.
        let g = set_source_units(&c, g.id, 5, "0", Some("4"))
            .unwrap()
            .unwrap();
        let s = &g.sources[0];
        assert_eq!((s.amount.as_str(), s.units.as_deref()), ("400", Some("4")));
        assert_eq!(g.saved, "400");
        // The price moves: so does what the goal has saved.
        c.execute(
            "INSERT INTO snapshots (product_id, date, value, quantity) VALUES (5, '2026-12-01', '1234.56', '12')",
            [],
        )
        .unwrap();
        let (goals, commitments) = list_all(&c).unwrap();
        assert_eq!(goals[0].saved, "411.52");
        assert_eq!(commitments[0].committed, "411.52");
        let view: f64 = c
            .query_row("SELECT current_amount FROM v_goal_sources", [], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(view, 411.52);
        // A snapshot without a quantity doesn't change the price.
        c.execute(
            "INSERT INTO snapshots (product_id, date, value) VALUES (5, '2026-12-05', '2000')",
            [],
        )
        .unwrap();
        assert_eq!(get(&c, g.id).unwrap().unwrap().saved, "411.52");
        // More units than held is over-committed.
        set_source_units(&c, g.id, 5, "0", Some("19")).unwrap();
        assert!(list_all(&c).unwrap().1[0].over_by.is_none());
        set_source_units(&c, g.id, 5, "0", Some("25")).unwrap();
        assert!(list_all(&c).unwrap().1[0].over_by.is_some());
        // Back to a fixed amount.
        let g = set_source(&c, g.id, 5, "300").unwrap().unwrap();
        assert_eq!(
            (g.saved.as_str(), g.sources[0].units.as_deref()),
            ("300", None)
        );
        // Units of 0 remove it.
        let g = set_source_units(&c, g.id, 5, "300", Some("0"))
            .unwrap()
            .unwrap();
        assert!(g.sources.is_empty());
        // Without a quantity to price them, units need an amount, which is kept.
        assert!(set_source_units(&c, g.id, 1, "0", Some("3")).is_err());
        let g = set_source_units(&c, g.id, 1, "150", Some("3"))
            .unwrap()
            .unwrap();
        assert_eq!(g.saved, "150");
        assert!(set_source_units(&c, g.id, 1, "1", Some("-1")).is_err());
        // A price of 0 or below prices nothing: the amount given is kept.
        c.execute(
            "INSERT INTO snapshots (product_id, date, value, quantity) VALUES (5, '2026-12-08', '-50', '10')",
            [],
        )
        .unwrap();
        let g = set_source_units(&c, g.id, 5, "70", Some("2"))
            .unwrap()
            .unwrap();
        let s = g.sources.iter().find(|s| s.product_id == 5).unwrap();
        assert_eq!(s.amount, "70");
        let view: f64 = c
            .query_row(
                "SELECT current_amount FROM v_goal_sources WHERE product_id = 5",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(view, 70.0);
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
