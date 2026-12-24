//! What a product holds on a day, as the app values it (`Valuator` in
//! `android/.../finance/Valuation.kt`): recorded balances are anchors, exact
//! on their own dates, and transactions fill the gaps, so a sale or a deposit
//! after the latest snapshot counts.
//!
//! - after a balance: that balance plus the flows since;
//! - before the first balance: the next balance minus the flows in between;
//! - with no balance at all: the flows alone;
//! - before a product's first record of any kind: nothing.
//!
//! Holdings (a snapshot carries units, or there are no snapshots and a trade
//! does) roll on units and are valued at the latest known price per unit: a
//! snapshot's value over its units, or a trade's amount over its units. A
//! liability's value is what is owed, so its flows count against it.

use std::collections::{HashMap, hash_map::Entry};

use chrono::NaiveDate;
use rusqlite::{Connection, OptionalExtension};
use rust_decimal::{Decimal, RoundingStrategy};

use super::goals::decimal;
use crate::calendar::plain_day;

/// What a product holds: its value to the cent, in its own currency, and the
/// last day on record behind it (its latest snapshot or a later transaction).
#[derive(Debug, Clone, PartialEq)]
pub struct Held {
    pub value: Decimal,
    pub date: NaiveDate,
}

struct Snap {
    date: NaiveDate,
    value: Decimal,
    quantity: Option<Decimal>,
}

struct Flow {
    date: NaiveDate,
    /// Its effect on the product's value: negated on a liability.
    effect: Decimal,
    units: Decimal,
    amount: Decimal,
}

/// A product's records, oldest first.
struct Records {
    snaps: Vec<Snap>,
    flows: Vec<Flow>,
}

impl Records {
    fn load(conn: &Connection, product_id: i64) -> rusqlite::Result<Option<Records>> {
        let liability: Option<bool> = conn
            .query_row(
                "SELECT ac.is_liability FROM products p JOIN asset_classes ac ON ac.id = p.asset_class_id
                 WHERE p.id = ?1",
                [product_id],
                |r| r.get(0),
            )
            .optional()?;
        let Some(liability) = liability else {
            return Ok(None);
        };
        let date = |s: String| {
            // The stored form directly, any other as chrono reads it.
            plain_day(s.as_bytes()).or_else(|| NaiveDate::parse_from_str(&s, "%Y-%m-%d").ok())
        };
        let mut snaps = Vec::new();
        let mut stmt = conn.prepare(
            "SELECT date, value, quantity FROM snapshots WHERE product_id = ?1 ORDER BY date",
        )?;
        let mut rows = stmt.query([product_id])?;
        while let Some(r) = rows.next()? {
            let (d, v, q): (String, String, Option<String>) = (r.get(0)?, r.get(1)?, r.get(2)?);
            if let (Some(date), Some(value)) = (date(d), decimal(&v)) {
                snaps.push(Snap {
                    date,
                    value,
                    quantity: q.as_deref().and_then(decimal),
                });
            }
        }
        let mut flows = Vec::new();
        let mut stmt = conn
            .prepare("SELECT date, amount, quantity FROM transactions WHERE product_id = ?1 ORDER BY date, id")?;
        let mut rows = stmt.query([product_id])?;
        while let Some(r) = rows.next()? {
            let (d, a, q): (String, String, Option<String>) = (r.get(0)?, r.get(1)?, r.get(2)?);
            if let (Some(date), Some(amount)) = (date(d), decimal(&a)) {
                flows.push(Flow {
                    date,
                    effect: if liability { -amount } else { amount },
                    units: q.as_deref().and_then(decimal).unwrap_or_default(),
                    amount,
                });
            }
        }
        Ok(Some(Records { snaps, flows }))
    }

    /// A holding: a snapshot carries units, or there are none and a trade does.
    fn unit_based(&self) -> bool {
        self.snaps.iter().any(|s| s.quantity.is_some())
            || (self.snaps.is_empty() && self.flows.iter().any(|f| !f.units.is_zero()))
    }

    /// Units held before the first flow by a holding whose balances never
    /// carry units, sold before the ledger saw it bought: the least that
    /// keeps it at or above zero.
    fn opening_units(&self) -> Option<Decimal> {
        if self.snaps.iter().any(|s| s.quantity.is_some()) {
            return Some(Decimal::ZERO);
        }
        let mut lowest = Decimal::ZERO;
        let mut sum = Decimal::ZERO;
        for (i, f) in self.flows.iter().enumerate() {
            sum = sum.checked_add(f.units)?;
            // At the end of each day only.
            if self.flows.get(i + 1).is_none_or(|n| n.date != f.date) {
                lowest = lowest.min(sum);
            }
        }
        Some(-lowest)
    }

    fn units_on(&self, day: NaiveDate) -> Option<Decimal> {
        anchored(
            &self.snaps,
            &self.flows,
            day,
            |s| s.quantity,
            |f| f.units,
            self.opening_units()?,
        )
    }

    fn held(&self, day: NaiveDate) -> Option<Held> {
        let value = self.value_on(day)?;
        let last = self
            .snaps
            .iter()
            .map(|s| s.date)
            .chain(self.flows.iter().map(|f| f.date))
            .filter(|d| *d <= day)
            .max()
            .unwrap_or(day);
        Some(Held {
            value: value.round_dp_with_strategy(2, RoundingStrategy::MidpointAwayFromZero),
            date: last,
        })
    }

    fn value_on(&self, day: NaiveDate) -> Option<Decimal> {
        let first = self
            .snaps
            .iter()
            .map(|s| s.date)
            .chain(self.flows.iter().map(|f| f.date))
            .min()?;
        if day < first {
            return None;
        }
        if !self.unit_based() {
            return anchored(
                &self.snaps,
                &self.flows,
                day,
                |s| Some(s.value),
                |f| f.effect,
                Decimal::ZERO,
            );
        }
        let units = self.units_on(day)?;
        if units.is_zero() {
            return Some(Decimal::ZERO);
        }
        units.checked_mul(self.price_on(day)?)
    }

    /// The latest price per unit known on `day`: a snapshot's value over its
    /// units (or over the units held then, for one without units), or a
    /// trade's amount over its units. Within a day, units leaving come first,
    /// then units arriving, then the balance. Before any, the first known.
    fn price_on(&self, day: NaiveDate) -> Option<Decimal> {
        let mut prices: Vec<(NaiveDate, u8, Decimal)> = self
            .snaps
            .iter()
            .filter_map(|s| {
                let q = match s.quantity {
                    Some(q) => q,
                    None => self.units_on(s.date)?,
                };
                if q.is_zero() {
                    return None;
                }
                Some((s.date, 2, s.value.checked_div(q)?))
            })
            .chain(self.flows.iter().filter_map(|f| {
                if f.units.is_zero() || f.amount.is_zero() {
                    return None;
                }
                let order = if f.units.is_sign_negative() { 0 } else { 1 };
                Some((f.date, order, f.amount.checked_div(f.units)?.abs()))
            }))
            .collect();
        prices.sort_by_key(|p| (p.0, p.1));
        prices
            .iter()
            .rfind(|p| p.0 <= day)
            .or(prices.first())
            .map(|p| p.2)
    }
}

/// Values products from their records, read once each however often they're
/// asked for: for one look at the ledger, as it doesn't see later changes.
pub struct Valuer<'c> {
    conn: &'c Connection,
    products: HashMap<i64, Option<Records>>,
}

impl<'c> Valuer<'c> {
    pub fn new(conn: &'c Connection) -> Self {
        Self {
            conn,
            products: HashMap::new(),
        }
    }

    fn records(&mut self, product_id: i64) -> rusqlite::Result<Option<&Records>> {
        Ok(match self.products.entry(product_id) {
            Entry::Occupied(e) => e.into_mut(),
            Entry::Vacant(e) => e.insert(Records::load(self.conn, product_id)?),
        }
        .as_ref())
    }

    /// What `product_id` holds on `day`; None when nothing on record values it
    /// then (no records yet, a holding with no price, or a sum too large).
    pub fn held(&mut self, product_id: i64, day: NaiveDate) -> rusqlite::Result<Option<Held>> {
        Ok(self.records(product_id)?.and_then(|r| r.held(day)))
    }

    /// What one unit of a holding is worth on `day`, as [`Self::held`] prices it;
    /// None for a product that isn't counted in units or has no price above 0.
    pub fn unit_price(
        &mut self,
        product_id: i64,
        day: NaiveDate,
    ) -> rusqlite::Result<Option<Decimal>> {
        Ok(self
            .records(product_id)?
            .filter(|r| r.unit_based())
            .and_then(|r| r.price_on(day))
            .filter(|p| *p > Decimal::ZERO))
    }
}

/// The balance or units on `day`, from the nearest snapshot that measures
/// them, rolled on (or back) by the flows in between.
fn anchored(
    snaps: &[Snap],
    flows: &[Flow],
    day: NaiveDate,
    measure: impl Fn(&Snap) -> Option<Decimal>,
    step: impl Fn(&Flow) -> Decimal,
    opening: Decimal,
) -> Option<Decimal> {
    let through = |d: NaiveDate| -> Option<Decimal> {
        flows
            .iter()
            .filter(|f| f.date <= d)
            .try_fold(Decimal::ZERO, |a, f| a.checked_add(step(f)))
    };
    if let Some((prev, m)) = snaps
        .iter()
        .rev()
        .filter(|s| s.date <= day)
        .find_map(|s| Some((s, measure(s)?)))
    {
        return m
            .checked_add(through(day)?)?
            .checked_sub(through(prev.date)?);
    }
    if let Some((next, m)) = snaps
        .iter()
        .filter(|s| s.date > day)
        .find_map(|s| Some((s, measure(s)?)))
    {
        return m.checked_sub(through(next.date)?.checked_sub(through(day)?)?);
    }
    if flows.is_empty() {
        return None;
    }
    through(day)?.checked_add(opening)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::finance::test_db;

    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    fn dec(s: &str) -> Decimal {
        s.parse().unwrap()
    }

    fn db() -> Connection {
        let c = test_db();
        c.execute_batch(
            "INSERT INTO institutions (id, name, type, created_at) VALUES (1, 'Bank', 'bank', 0);
             INSERT INTO asset_classes (id, name, series, is_liability) VALUES
                (1, 'Cash', 'teal', 0), (2, 'Stocks', 'jade', 0), (3, 'Card', 'coral', 1);
             INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at) VALUES
                (1, 1, 1, 'Savings', 'EUR', 0), (2, 1, 2, 'Fund', 'EUR', 0), (3, 1, 3, 'Card', 'EUR', 0),
                (4, 1, 2, 'Shares', 'EUR', 0);",
        )
        .unwrap();
        c
    }

    fn held_on(c: &Connection, id: i64, day: &str) -> Option<Held> {
        Valuer::new(c).held(id, d(day)).unwrap()
    }

    #[test]
    fn cash_rolls_on_from_its_latest_snapshot() {
        let c = db();
        assert_eq!(held_on(&c, 1, "2026-12-09"), None);
        c.execute_batch(
            "INSERT INTO snapshots (product_id, date, value) VALUES (1, '2026-11-01', '1000');
             INSERT INTO transactions (product_id, date, amount, description, kind, created_at) VALUES
                (1, '2026-10-01', '50', '', 'income', 0),
                (1, '2026-11-10', '-200.5', '', 'expense', 0),
                (1, '2026-12-20', '-100', '', 'expense', 0);",
        )
        .unwrap();
        // Before the snapshot: it, less the flows in between.
        assert_eq!(held_on(&c, 1, "2026-10-15").unwrap().value, dec("1000"));
        // Before its first record: nothing.
        assert_eq!(held_on(&c, 1, "2026-09-30"), None);
        assert_eq!(
            held_on(&c, 1, "2026-12-09"),
            Some(Held {
                value: dec("799.5"),
                date: d("2026-11-10")
            })
        );
    }

    #[test]
    fn a_holding_sold_after_its_snapshot_holds_nothing() {
        let c = db();
        c.execute_batch(
            "INSERT INTO snapshots (product_id, date, value, quantity) VALUES (2, '2026-11-01', '343.64', '4');
             INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at) VALUES
                (2, '2026-11-20', '-350', 'Sell', 'trade', '-4', 0);",
        )
        .unwrap();
        assert_eq!(held_on(&c, 2, "2026-11-19").unwrap().value, dec("343.64"));
        assert_eq!(
            held_on(&c, 2, "2026-12-09"),
            Some(Held {
                value: dec("0"),
                date: d("2026-11-20")
            })
        );
    }

    #[test]
    fn a_partial_sale_values_what_is_left_at_the_latest_price() {
        let c = db();
        c.execute_batch(
            "INSERT INTO snapshots (product_id, date, value, quantity) VALUES (2, '2026-11-01', '400', '4');
             INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at) VALUES
                (2, '2026-11-20', '-330', 'Sell', 'trade', '-3', 0);",
        )
        .unwrap();
        // One unit left, at the sale's 110.
        assert_eq!(held_on(&c, 2, "2026-12-09").unwrap().value, dec("110"));
    }

    #[test]
    fn trades_alone_value_a_holding() {
        let c = db();
        c.execute_batch(
            "INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at) VALUES
                (4, '2026-10-01', '-200', 'Buy', 'trade', '2', 0),
                (4, '2026-11-01', '-330', 'Buy', 'trade', '3', 0);",
        )
        .unwrap();
        assert_eq!(held_on(&c, 4, "2026-12-09").unwrap().value, dec("550"));
    }

    #[test]
    fn a_liability_is_paid_down_by_money_in() {
        let c = db();
        c.execute_batch(
            "INSERT INTO snapshots (product_id, date, value) VALUES (3, '2026-11-01', '500');
             INSERT INTO transactions (product_id, date, amount, description, kind, created_at) VALUES
                (3, '2026-11-05', '-40', '', 'expense', 0),
                (3, '2026-11-25', '300', '', 'transfer', 0);",
        )
        .unwrap();
        assert_eq!(held_on(&c, 3, "2026-12-09").unwrap().value, dec("240"));
    }

    /// The cases in `tests/fixtures/valuation.json`, which the app's tests read too.
    struct Case {
        name: String,
        liability: bool,
        snapshots: Vec<(String, String, Option<String>)>,
        transactions: Vec<(String, String, Option<String>)>,
        held: Option<Decimal>,
        date: Option<String>,
        unit_price: Option<Decimal>,
    }

    fn cases() -> (NaiveDate, Vec<Case>) {
        let v: serde_json::Value =
            serde_json::from_str(include_str!("../../tests/fixtures/valuation.json")).unwrap();
        let rows = |c: &serde_json::Value, key: &str| -> Vec<(String, String, Option<String>)> {
            c[key]
                .as_array()
                .map(|a| {
                    a.iter()
                        .map(|r| {
                            (
                                r[0].as_str().unwrap().to_string(),
                                r[1].as_str().unwrap().to_string(),
                                r[2].as_str().map(String::from),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default()
        };
        let cases = v["cases"]
            .as_array()
            .unwrap()
            .iter()
            .map(|c| Case {
                name: c["name"].as_str().unwrap().into(),
                liability: c["liability"].as_bool().unwrap_or(false),
                snapshots: rows(c, "snapshots"),
                transactions: rows(c, "transactions"),
                held: c["held"].as_str().map(dec),
                date: c["date"].as_str().map(String::from),
                unit_price: c["unit_price"].as_str().map(dec),
            })
            .collect();
        (d(v["today"].as_str().unwrap()), cases)
    }

    /// Every case as a product of its own (id = 100 + its index), its dates moved by `shift` days.
    fn load(c: &Connection, cases: &[Case], shift: i64) {
        let moved = |s: &str| {
            (d(s) + chrono::Duration::days(shift))
                .format("%Y-%m-%d")
                .to_string()
        };
        for (i, case) in cases.iter().enumerate() {
            let id = 100 + i as i64;
            let class = if case.liability { 3 } else { 1 };
            c.execute(
                "INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
                 VALUES (?1, 1, ?2, ?3, 'EUR', 0)",
                rusqlite::params![id, class, case.name],
            )
            .unwrap();
            for (date, value, q) in &case.snapshots {
                c.execute(
                    "INSERT INTO snapshots (product_id, date, value, quantity) VALUES (?1, ?2, ?3, ?4)",
                    rusqlite::params![id, moved(date), value, q],
                )
                .unwrap();
            }
            for (date, amount, q) in &case.transactions {
                c.execute(
                    "INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at)
                     VALUES (?1, ?2, ?3, '', ?4, ?5, 0)",
                    rusqlite::params![id, moved(date), amount, if q.is_some() { "trade" } else { "transfer" }, q],
                )
                .unwrap();
            }
        }
    }

    fn close(a: Decimal, b: Decimal) -> bool {
        (a - b).abs() <= b.abs() * dec("0.000000000001")
    }

    #[test]
    fn every_fixture_case_is_valued_as_worked_out_by_hand() {
        let (today, cases) = cases();
        let c = db();
        load(&c, &cases, 0);
        for (i, case) in cases.iter().enumerate() {
            let id = 100 + i as i64;
            let h = Valuer::new(&c).held(id, today).unwrap();
            assert_eq!(
                h.as_ref().map(|h| h.value),
                case.held,
                "{}: held",
                case.name
            );
            assert_eq!(
                h.map(|h| h.date.format("%Y-%m-%d").to_string()),
                case.date,
                "{}: date",
                case.name
            );
            let p = Valuer::new(&c).unit_price(id, today).unwrap();
            match (p, case.unit_price) {
                (Some(p), Some(want)) => {
                    assert!(close(p, want), "{}: unit price {p}, not {want}", case.name)
                }
                (p, want) => assert_eq!(p, want, "{}: unit price", case.name),
            }
        }
    }

    #[test]
    fn the_models_views_value_every_fixture_case_the_same() {
        // The views value on the real today: move every case there.
        let (fixed, cases) = cases();
        let today = chrono::Local::now().date_naive();
        let shift = (today - fixed).num_days();
        let c = db();
        load(&c, &cases, shift);
        for (i, case) in cases.iter().enumerate() {
            let id = 100 + i as i64;
            let (value, date): (Option<f64>, Option<String>) = c
                .query_row(
                    "SELECT value, value_date FROM v_held WHERE product_id = ?1",
                    [id],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .unwrap();
            let want = case.held.map(|v| v.to_string().parse::<f64>().unwrap());
            match (value, want) {
                (Some(v), Some(w)) => {
                    // In floating point: a half cent may round either way.
                    assert!((v - w).abs() < 0.0101, "{}: v_held {v}, not {w}", case.name)
                }
                (v, w) => assert_eq!(v, w, "{}: v_held", case.name),
            }
            let moved = case.date.as_deref().map(|s| {
                (d(s) + chrono::Duration::days(shift))
                    .format("%Y-%m-%d")
                    .to_string()
            });
            assert_eq!(date, moved, "{}: v_held date", case.name);
            let price: Option<f64> = c
                .query_row(
                    "SELECT price FROM v_unit_prices WHERE product_id = ?1",
                    [id],
                    |r| r.get(0),
                )
                .optional()
                .unwrap();
            let want = case
                .unit_price
                .map(|v| v.to_string().parse::<f64>().unwrap());
            match (price, want) {
                (Some(p), Some(w)) => assert!(
                    (p - w).abs() <= w * 1e-9,
                    "{}: v_unit_prices {p}, not {w}",
                    case.name
                ),
                (p, w) => assert_eq!(p, w, "{}: v_unit_prices", case.name),
            }
        }
    }
}
