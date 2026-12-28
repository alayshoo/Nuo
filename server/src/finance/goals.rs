//! Goals: what the user is saving towards (`Goal` in `Ledger.kt`), and the
//! products that feed them.
//!
//! A goal's sources say how much of each product is put towards it, as it
//! stands now: a fixed amount in the product's currency, not a share of its
//! value. Setting a source's amount to 0 removes it. What a goal has saved is
//! the sum of its sources, each converted to the goal's currency at the
//! latest exchange rate. A product that holds less than its sources commit,
//! across all goals, is over-committed: the user should lower some of them.
//! What it holds is valued as the app does (see `valuation`): its latest
//! snapshot rolled on by the transactions since, so a sale after the
//! snapshot counts.

use std::{collections::HashMap, str::FromStr};

use rusqlite::{Connection, OptionalExtension, params};
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};

use chrono::NaiveDate;

use super::fx::{self, Latest};
use super::model::Series;
use super::valuation::Valuer;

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
    /// The product holds less than all its sources commit.
    pub over_committed: bool,
}

/// What a product commits to goals, against what it holds.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Commitment {
    pub product_id: i64,
    /// The product's currency, which every amount here is in.
    pub currency: String,
    /// The sum of its sources' amounts, across goals.
    pub committed: String,
    /// What it holds today (its latest snapshot rolled on by the
    /// transactions since), to the cent, and the last day on record behind
    /// that; None when nothing values it.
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
    list_all_on(conn, today())
}

/// [`list_all`] with products valued on `today`.
pub fn list_all_on(
    conn: &Connection,
    today: NaiveDate,
) -> rusqlite::Result<(Vec<Goal>, Vec<Commitment>)> {
    list_valued(conn, &mut Valuer::new(conn), today)
}

fn list_valued(
    conn: &Connection,
    valuer: &mut Valuer,
    today: NaiveDate,
) -> rusqlite::Result<(Vec<Goal>, Vec<Commitment>)> {
    let latest = Latest::load(conn)?;
    let mut rows = source_rows(conn, valuer, today)?;
    let commitments = commitments(&mut rows, valuer, today)?;
    // By source again, as they were read.
    rows.sort_by_key(|r| r.id);
    let over: HashMap<i64, bool> = commitments
        .iter()
        .map(|c| (c.product_id, c.over_by.is_some()))
        .collect();
    let mut sources: HashMap<i64, Vec<(Source, Decimal)>> = HashMap::new();
    for r in rows {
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
    get_valued(conn, &mut Valuer::new(conn), id)
}

fn get_valued(conn: &Connection, valuer: &mut Valuer, id: i64) -> rusqlite::Result<Option<Goal>> {
    let (goals, _) = list_valued(conn, valuer, today())?;
    Ok(goals.into_iter().find(|g| g.id == id))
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

/// Products that feed goals: the sum of their sources against what each
/// holds on `today`, compared exactly.
fn commitments(
    rows: &mut [SourceRow],
    valuer: &mut Valuer,
    today: NaiveDate,
) -> rusqlite::Result<Vec<Commitment>> {
    rows.sort_by_key(|r| (r.product_id, r.id));
    let mut out: Vec<(Commitment, Decimal)> = Vec::new();
    for r in rows {
        // Exactly, rounded once per product: units split between goals add up to what it holds.
        let (product_id, currency, amount) = (r.product_id, r.currency.clone(), r.exact);
        match out.last_mut() {
            // Saturating: a sum that large is over any value anyway.
            Some((c, sum)) if c.product_id == product_id => {
                *sum = sum.checked_add(amount).unwrap_or(Decimal::MAX)
            }
            _ => {
                let (value, value_date) = match valuer.held(product_id, today)? {
                    Some(h) => (
                        Some(h.value.normalize().to_string()),
                        Some(h.date.format("%Y-%m-%d").to_string()),
                    ),
                    None => (None, None),
                };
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
            let sum = fx::cents(sum);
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
    /// [`Self::amount`] before rounding to the cent: units shared between
    /// goals add up to what the product holds, rounded once.
    exact: Decimal,
}

fn source_rows(
    conn: &Connection,
    valuer: &mut Valuer,
    today: NaiveDate,
) -> rusqlite::Result<Vec<SourceRow>> {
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
    // Priced once per product, not per source.
    let mut prices: HashMap<i64, Option<Decimal>> = HashMap::new();
    let mut out = Vec::with_capacity(rows.len());
    for (id, goal_id, product_id, amount, currency, units) in rows {
        let stored = decimal(&amount).unwrap_or_default();
        let exact = match units.as_deref().and_then(decimal) {
            Some(u) => {
                if let std::collections::hash_map::Entry::Vacant(e) = prices.entry(product_id) {
                    e.insert(valuer.unit_price(product_id, today)?);
                }
                prices[&product_id]
                    .and_then(|p| p.checked_mul(u))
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
            amount: fx::cents(exact),
            exact,
        });
    }
    Ok(out)
}

/// `units` at `price` each, to the cent; None if it overflows.
fn worth(units: Decimal, price: Decimal) -> Option<Decimal> {
    Some(fx::cents(price.checked_mul(units)?))
}

/// The day goals are valued on.
fn today() -> NaiveDate {
    chrono::Local::now().date_naive()
}

/// [`room_refusal`] for a goal source just written as row `id`, which was
/// `before` (None: new). For a change the model proposes.
pub(crate) fn source_row_refusal(
    conn: &Connection,
    id: i64,
    before: Option<&serde_json::Map<String, serde_json::Value>>,
) -> rusqlite::Result<Option<String>> {
    let row: Option<(i64, String, Option<String>)> = conn
        .query_row(
            "SELECT product_id, amount, units FROM goal_sources WHERE id = ?1",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let Some((product_id, amount, units)) = row else {
        return Ok(None);
    };
    let mut valuer = Valuer::new(conn);
    let mut worth_of = |amount: &str, units: Option<&str>| {
        source_worth(
            &mut valuer,
            product_id,
            decimal(amount).unwrap_or_default(),
            units.and_then(decimal),
        )
    };
    let now = worth_of(&amount, units.as_deref())?;
    // What this row took from the same product before, if anything.
    let was = match before {
        Some(b) if b.get("product_id").and_then(|v| v.as_i64()) == Some(product_id) => worth_of(
            b.get("amount").and_then(|v| v.as_str()).unwrap_or("0"),
            b.get("units").and_then(|v| v.as_str()),
        )?,
        _ => Decimal::ZERO,
    };
    let others = committed_total(conn, &mut valuer, product_id, None)?.saturating_sub(now);
    room_refusal(conn, &mut valuer, product_id, others, was, now)
}

/// What a source of `product_id` is worth now, before rounding to the cent:
/// `units` at its unit price, or the fixed `amount` (also for units nothing
/// prices).
fn source_worth(
    valuer: &mut Valuer,
    product_id: i64,
    amount: Decimal,
    units: Option<Decimal>,
) -> rusqlite::Result<Decimal> {
    Ok(match units {
        Some(u) => valuer
            .unit_price(product_id, today())?
            .and_then(|p| p.checked_mul(u))
            .unwrap_or(amount),
        None => amount,
    })
}

/// What `product_id`'s sources commit across goals, each at its worth now
/// and not yet rounded, leaving out the one that feeds `except_goal`.
fn committed_total(
    conn: &Connection,
    valuer: &mut Valuer,
    product_id: i64,
    except_goal: Option<i64>,
) -> rusqlite::Result<Decimal> {
    Ok(source_rows(conn, valuer, today())?
        .into_iter()
        .filter(|r| r.product_id == product_id && Some(r.goal_id) != except_goal)
        .fold(Decimal::ZERO, |a, r| a.saturating_add(r.exact)))
}

/// Why changing one source of `product_id` from `old` to `new` (worth now,
/// in its currency, not yet rounded), while its other sources take `others`, is refused: it
/// raises what goals ask of the product above what it holds today.
/// Lowering is always fine, even while still above (a sale since can leave
/// goals asking too much: the user lowers them in steps), and so is
/// anything against a product nothing values.
fn room_refusal(
    conn: &Connection,
    valuer: &mut Valuer,
    product_id: i64,
    others: Decimal,
    old: Decimal,
    new: Decimal,
) -> rusqlite::Result<Option<String>> {
    if new <= old {
        return Ok(None);
    }
    let Some(held) = valuer.held(product_id, today())? else {
        return Ok(None);
    };
    // Rounded once, as the product's own value is: units split between
    // goals that add up to all it holds fit, whatever each rounds to.
    if fx::cents(others.saturating_add(new)) <= held.value {
        return Ok(None);
    }
    let (name, currency): (String, String) = conn.query_row(
        "SELECT name, currency FROM products WHERE id = ?1",
        [product_id],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )?;
    let most = held
        .value
        .saturating_sub(others)
        .max(Decimal::ZERO)
        .round_dp_with_strategy(2, rust_decimal::RoundingStrategy::ToZero);
    let taken = if others.is_zero() {
        String::new()
    } else {
        format!(
            ", {} of it already for other goals",
            fx::cents(others).normalize()
        )
    };
    Ok(Some(format!(
        "more than {name} holds: {} {currency} today{taken}, so at most {} {currency} can go to this goal",
        held.value.normalize(),
        most.normalize(),
    )))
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
/// for a product nothing prices (no snapshot or trade with a quantity; it may be 0 when the
/// product has one). Units of 0 remove the source.
///
/// Debts can't feed goals, and an archived product can't start to (one that
/// already does can still be changed or removed). A change that raises what
/// goals take from a product above what it holds today is refused (see
/// [`room_refusal`]); one that lowers it is fine, even while still above.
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
    // Only goal sources are written below: what products hold stays the same.
    let mut valuer = Valuer::new(conn);
    // What it's worth before rounding, to check against what the product holds.
    let mut exact = amount;
    if let Some(u) = units {
        if let Some(p) = valuer
            .unit_price(product_id, today())?
            .filter(|_| !u.is_zero())
        {
            exact = p.checked_mul(u).unwrap_or(Decimal::MAX);
        }
        amount = if u.is_zero() {
            Decimal::ZERO
        } else {
            match valuer.unit_price(product_id, today())? {
                Some(p) => worth(u, p)
                    .ok_or_else(|| GoalError::Invalid("units are too many to price".into()))?,
                None if amount.is_zero() => {
                    return Err(GoalError::Invalid(
                        "nothing prices this product's units (no snapshot or trade with a quantity): give an amount too".into(),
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
        return get_valued(conn, &mut valuer, goal_id).map_err(Into::into);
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
    let others = committed_total(conn, &mut valuer, product_id, Some(goal_id))?;
    let old = committed_total(conn, &mut valuer, product_id, None)?.saturating_sub(others);
    if let Some(msg) = room_refusal(conn, &mut valuer, product_id, others, old, exact)? {
        return Err(GoalError::Invalid(msg));
    }
    conn.execute(
        "INSERT INTO goal_sources (goal_id, product_id, amount, units) VALUES (?1, ?2, ?3, ?4)
         ON CONFLICT (goal_id, product_id) DO UPDATE SET amount = excluded.amount, units = excluded.units",
        params![goal_id, product_id, amount.to_string(), units.map(|u| u.to_string())],
    )?;
    get_valued(conn, &mut valuer, goal_id).map_err(Into::into)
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
    fn sums_too_large_to_hold_are_refused_not_a_panic() {
        let c = db();
        c.execute_batch(
            "INSERT INTO institutions (id, name, type, created_at) VALUES (1, 'Bank', 'bank', 0);
             INSERT INTO asset_classes (id, name, series) VALUES (1, 'Cash', 'teal');
             INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (1, 1, 1, 'Current', 'EUR', 0);",
        )
        .unwrap();
        // Nothing values the product yet, so goals may ask anything of it.
        for i in 0..9 {
            let g = create(&c, new(&format!("g{i}"), "1"), i).unwrap();
            set_source(&c, g.id, 1, "9999999999999999999999999999").unwrap();
        }
        c.execute_batch(
            "INSERT INTO snapshots (product_id, date, value)
               VALUES (1, '2026-01-01', '-9999999999999999999999999999')",
        )
        .unwrap();
        let g = create(&c, new("last", "1"), 9).unwrap();
        assert!(matches!(
            set_source(&c, g.id, 1, "1"),
            Err(GoalError::Invalid(_))
        ));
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
        // A snapshot without a quantity values the 12 units held then: 2000 / 12 each.
        c.execute(
            "INSERT INTO snapshots (product_id, date, value) VALUES (5, '2026-12-05', '2000')",
            [],
        )
        .unwrap();
        assert_eq!(get(&c, g.id).unwrap().unwrap().saved, "666.67");
        // More units than held is over-committed.
        set_source_units(&c, g.id, 5, "0", Some("12")).unwrap();
        assert!(list_all(&c).unwrap().1[0].over_by.is_none());
        assert!(set_source_units(&c, g.id, 5, "0", Some("12.01")).is_err());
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
        // An account worth -50 can't take a new commitment; one already there stays.
        assert!(set_source_units(&c, g.id, 5, "70", Some("2")).is_err());
        c.execute(
            "INSERT INTO goal_sources (goal_id, product_id, amount, units) VALUES (?1, 5, '70', '2')",
            [g.id],
        )
        .unwrap();
        let g = get(&c, g.id).unwrap().unwrap();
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
        // Asking it is refused, without overflowing on the way.
        assert!(set_source(&c, a.id, 2, huge).is_err());
        // Rows put there anyway (an older server let them be):
        // converted, a dollar source is beyond what a decimal holds.
        let feed = |goal: i64, product: i64| {
            c.execute(
                "INSERT INTO goal_sources (goal_id, product_id, amount) VALUES (?1, ?2, ?3)",
                params![goal, product, huge],
            )
            .unwrap();
        };
        feed(a.id, 2);
        let g = get(&c, a.id).unwrap().unwrap();
        assert!(g.missing_rates);
        // Nine goals' worth of one product is past what a decimal holds.
        for _ in 0..9 {
            let g = create(&c, new("B", "1"), 0).unwrap();
            feed(g.id, 1);
        }
        // And lowering one still works.
        assert!(set_source(&c, a.id, 2, "1").is_ok());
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

    /// A day `n` days before the real today, which the views value on.
    fn ago(n: i64) -> String {
        (chrono::Local::now().date_naive() - chrono::Duration::days(n))
            .format("%Y-%m-%d")
            .to_string()
    }

    /// Product 5, an ETF: 3 units on a snapshot, then 0.44 sold at 105, so 2.56 are left, worth 268.80.
    fn etf(c: &Connection) {
        holdings(c);
        c.execute_batch(&format!(
            "INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (5, 1, 1, 'ETF', 'EUR', 0);
             INSERT INTO snapshots (product_id, date, value, quantity) VALUES (5, '{}', '300', '3');
             INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at)
               VALUES (5, '{}', '-46.20', 'Sell', 'trade', '-0.44', 0);",
            ago(30),
            ago(10),
        ))
        .unwrap();
    }

    /// Over-commitment per product, from the API and from the model's view, which must agree.
    fn over(c: &Connection) -> Vec<(i64, Option<String>)> {
        let (goals, commitments) = list_all(c).unwrap();
        let flags: HashMap<i64, bool> = commitments
            .iter()
            .map(|x| (x.product_id, x.over_by.is_some()))
            .collect();
        for s in goals.iter().flat_map(|g| &g.sources) {
            assert_eq!(
                s.over_committed, flags[&s.product_id],
                "source of {}",
                s.product_id
            );
        }
        let view: Vec<(i64, bool)> = c
            .prepare("SELECT product_id, over_committed FROM v_commitments ORDER BY product_id")
            .unwrap()
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))
            .unwrap()
            .collect::<rusqlite::Result<_>>()
            .unwrap();
        let mut api: Vec<(i64, bool)> = flags.into_iter().collect();
        api.sort();
        assert_eq!(view, api, "v_commitments disagrees with the API");
        commitments
            .into_iter()
            .map(|x| (x.product_id, x.over_by))
            .collect()
    }

    #[test]
    fn a_sale_after_the_snapshot_leaves_nothing_to_commit() {
        let c = db();
        holdings(&c);
        c.execute_batch(&format!(
            "INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (6, 1, 1, 'Fund', 'EUR', 0);
             INSERT INTO snapshots (product_id, date, value, quantity) VALUES (6, '{}', '343.64', '4');",
            ago(30)
        ))
        .unwrap();
        let g = create(&c, new("Trip", "1000"), 0).unwrap();
        set_source(&c, g.id, 6, "343.64").unwrap();
        assert_eq!(over(&c), [(6, None)]);
        // Sold in full: what it held is gone.
        c.execute(
            "INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at)
             VALUES (6, ?1, '-350', 'Sell', 'trade', '-4', 0)",
            [ago(5)],
        )
        .unwrap();
        assert_eq!(over(&c), [(6, Some("343.64".into()))]);
        let (_, commitments) = list_all(&c).unwrap();
        assert_eq!(
            (
                commitments[0].value.as_deref(),
                commitments[0].value_date.clone()
            ),
            (Some("0"), Some(ago(5)))
        );
    }

    #[test]
    fn committing_more_units_than_are_left_is_over() {
        let c = db();
        etf(&c);
        let g = create(&c, new("House", "10000"), 0).unwrap();
        // Priced at the sale's 105, not the snapshot's 100.
        let got = set_source_units(&c, g.id, 5, "0", Some("2.56"))
            .unwrap()
            .unwrap();
        assert_eq!(got.sources[0].amount, "268.8");
        assert_eq!(over(&c), [(5, None)]);
        // Three units are more than are left: refused, saying how much can go.
        let err = set_source_units(&c, g.id, 5, "0", Some("3"))
            .unwrap_err()
            .to_string();
        assert_eq!(
            err,
            "more than ETF holds: 268.8 EUR today, so at most 268.8 EUR can go to this goal"
        );
        assert_eq!(
            get(&c, g.id).unwrap().unwrap().sources[0].units.as_deref(),
            Some("2.56")
        );
        // As amounts, to the cent.
        set_source(&c, g.id, 5, "268.80").unwrap();
        assert_eq!(over(&c), [(5, None)]);
        assert!(set_source(&c, g.id, 5, "268.81").is_err());
        assert_eq!(over(&c), [(5, None)]);
    }

    #[test]
    fn goals_sharing_a_product_are_over_together() {
        let c = db();
        etf(&c);
        let a = create(&c, new("A", "1000"), 0).unwrap();
        let b = create(&c, new("B", "1000"), 0).unwrap();
        set_source_units(&c, a.id, 5, "0", Some("1.56")).unwrap();
        set_source_units(&c, b.id, 5, "0", Some("1")).unwrap();
        assert_eq!(over(&c), [(5, None)]);
        // A's 1.56 units leave B at most 105.
        let err = set_source_units(&c, b.id, 5, "0", Some("1.01"))
            .unwrap_err()
            .to_string();
        assert!(
            err.ends_with(
                "163.8 of it already for other goals, so at most 105 EUR can go to this goal"
            ),
            "{err}"
        );
        // Sold since: both goals are over together, and either can come down.
        c.execute(
            "INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at)
             VALUES (5, ?1, '-105', 'Sell', 'trade', '-1', 0)",
            [ago(2)],
        )
        .unwrap();
        assert_eq!(over(&c), [(5, Some("105".into()))]);
        set_source_units(&c, b.id, 5, "0", Some("0.5")).unwrap();
        assert_eq!(over(&c), [(5, Some("52.5".into()))]);
        // Still over, but lower: fine. Raising it while over isn't.
        assert!(set_source_units(&c, a.id, 5, "0", Some("1.6")).is_err());
        set_source_units(&c, b.id, 5, "0", Some("0")).unwrap();
        assert_eq!(over(&c), [(5, None)]);
    }

    #[test]
    fn a_deposit_after_the_snapshot_makes_room() {
        let c = db();
        holdings(&c);
        let g = create(&c, new("Car", "10000"), 0).unwrap();
        // Savings: 3000 by its latest snapshot.
        assert!(set_source(&c, g.id, 1, "3500").is_err());
        c.execute(
            "INSERT INTO transactions (product_id, date, amount, description, kind, created_at)
             VALUES (1, ?1, '600', 'Salary', 'income', 0)",
            [ago(1)],
        )
        .unwrap();
        set_source(&c, g.id, 1, "3500").unwrap();
        assert_eq!(over(&c), [(1, None)]);
        // A transaction still to come doesn't count yet.
        c.execute(
            "INSERT INTO transactions (product_id, date, amount, description, kind, created_at)
             VALUES (1, ?1, '-2000', 'Rent', 'expense', 0)",
            [
                (chrono::Local::now().date_naive() + chrono::Duration::days(3))
                    .format("%Y-%m-%d")
                    .to_string(),
            ],
        )
        .unwrap();
        assert_eq!(over(&c), [(1, None)]);
        // Spent since: over, and the goal has to come down.
        c.execute(
            "INSERT INTO transactions (product_id, date, amount, description, kind, created_at)
             VALUES (1, ?1, '-1000', 'Repair', 'expense', 0)",
            [ago(0)],
        )
        .unwrap();
        assert_eq!(over(&c), [(1, Some("900".into()))]);
    }

    #[test]
    fn a_holding_with_only_trades_can_be_committed_in_units() {
        let c = db();
        holdings(&c);
        c.execute_batch(&format!(
            "INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (7, 1, 1, 'Shares', 'EUR', 0);
             INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at)
               VALUES (7, '{}', '200', 'Buy', 'trade', '2', 0), (7, '{}', '330', 'Buy', 'trade', '3', 0);",
            ago(60),
            ago(20)
        ))
        .unwrap();
        let g = create(&c, new("Bike", "1000"), 0).unwrap();
        let got = set_source_units(&c, g.id, 7, "0", Some("5"))
            .unwrap()
            .unwrap();
        assert_eq!(got.sources[0].amount, "550");
        assert_eq!(over(&c), [(7, None)]);
        assert!(set_source_units(&c, g.id, 7, "0", Some("5.5")).is_err());
        // A product nothing prices still needs an amount.
        assert!(set_source_units(&c, g.id, 1, "0", Some("1")).is_err());
    }

    #[test]
    fn a_product_with_nothing_on_record_is_never_over() {
        let c = db();
        holdings(&c);
        c.execute(
            "INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
             VALUES (8, 1, 1, 'New', 'EUR', 0)",
            [],
        )
        .unwrap();
        let g = create(&c, new("Later", "1000"), 0).unwrap();
        set_source(&c, g.id, 8, "100").unwrap();
        assert_eq!(over(&c), [(8, None)]);
        let (_, commitments) = list_all(&c).unwrap();
        assert_eq!(
            (
                commitments[0].value.clone(),
                commitments[0].value_date.clone()
            ),
            (None, None)
        );
    }

    #[test]
    fn units_split_between_goals_add_up_to_what_is_held() {
        let c = db();
        holdings(&c);
        // 3 units worth 100.01: 33.3367 each, so each unit alone rounds to 33.34.
        c.execute_batch(&format!(
            "INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (9, 1, 1, 'Shares', 'EUR', 0);
             INSERT INTO snapshots (product_id, date, value, quantity) VALUES (9, '{}', '100.01', '3');",
            ago(3)
        ))
        .unwrap();
        let goals: Vec<i64> = (0..3)
            .map(|i| create(&c, new(&format!("G{i}"), "1000"), 0).unwrap().id)
            .collect();
        for g in &goals {
            set_source_units(&c, *g, 9, "0", Some("1")).unwrap();
        }
        assert_eq!(over(&c), [(9, None)]);
        let (_, commitments) = list_all(&c).unwrap();
        assert_eq!(commitments[0].committed, "100.01");
        // But a hundredth of a unit more is more than there is.
        assert!(set_source_units(&c, goals[0], 9, "0", Some("1.01")).is_err());
    }

    #[test]
    fn seven_shares_split_one_one_five_fit() {
        let c = db();
        holdings(&c);
        // Bought for 100.00: 14.2857 a share; 1 + 1 + 5 round to 14.29 + 14.29 + 71.43.
        c.execute_batch(&format!(
            "INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (9, 1, 1, 'Shares', 'EUR', 0);
             INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at)
               VALUES (9, '{}', '100.00', 'Buy', 'trade', '7', 0);",
            ago(3)
        ))
        .unwrap();
        for (i, u) in ["1", "1", "5"].iter().enumerate() {
            let g = create(&c, new(&format!("G{i}"), "1000"), 0).unwrap();
            set_source_units(&c, g.id, 9, "0", Some(u)).unwrap();
        }
        assert_eq!(over(&c), [(9, None)]);
    }
}
