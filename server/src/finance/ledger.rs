//! The whole ledger at once, as the app holds it (`Ledger.kt`).
//!
//! Field names follow the schema; amounts, values and quantities stay exact
//! decimal strings, dates `YYYY-MM-DD`, timestamps milliseconds since the
//! epoch. Years of transactions are a few MB of JSON, so there is no paging
//! and no sync of changes yet.

use std::collections::{BTreeMap, HashMap};

use rusqlite::Connection;
use serde::Serialize;

use super::fx::{self, Latest};
use super::goals::{self, Commitment, Goal};

#[derive(Debug, Serialize)]
pub struct Ledger {
    pub institutions: Vec<Institution>,
    pub asset_classes: Vec<AssetClass>,
    pub categories: Vec<Category>,
    pub products: Vec<Product>,
    pub snapshots: Vec<Snapshot>,
    pub transactions: Vec<Transaction>,
    pub records: Vec<Record>,
    pub goals: Vec<Goal>,
    /// Products that feed goals: what they commit against their value.
    pub commitments: Vec<Commitment>,
    pub fx: Fx,
}

/// Exchange rates: units of each currency per 1 EUR. To convert, divide by
/// the rate of the currency converted from and multiply by the one
/// converted to; a date takes the latest rate on or before it.
#[derive(Debug, Serialize)]
pub struct Fx {
    /// Always EUR.
    pub base: &'static str,
    /// The newest rate's date; None before any rates are fetched.
    pub as_of: Option<String>,
    /// The latest rate of every currency there is one for (EUR at 1): the
    /// currencies that can be converted.
    pub latest: BTreeMap<String, String>,
    /// Currency → date → rate, for the currencies the ledger uses (and any
    /// asked for), from the rate in force on the first snapshot's or
    /// transaction's date.
    pub history: BTreeMap<String, BTreeMap<String, String>>,
}

impl Fx {
    pub fn read(conn: &Connection, extra: &[String]) -> rusqlite::Result<Fx> {
        let latest = Latest::load(conn)?;
        let mut currencies: Vec<String> = conn
            .prepare("SELECT currency FROM products UNION SELECT currency FROM goals")?
            .query_map([], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        currencies.extend(extra.iter().cloned());
        let from: Option<String> = conn.query_row(
            "SELECT min(d) FROM (SELECT min(date) AS d FROM snapshots
                                 UNION ALL SELECT min(date) FROM transactions)",
            [],
            |r| r.get(0),
        )?;
        Ok(Fx {
            base: fx::BASE,
            as_of: latest.as_of.clone(),
            latest: latest.all(),
            history: fx::history(conn, &currencies, from.as_deref())?,
        })
    }
}

#[derive(Debug, PartialEq, Serialize)]
pub struct Institution {
    pub id: i64,
    pub name: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub notes: String,
}

#[derive(Debug, PartialEq, Serialize)]
pub struct AssetClass {
    pub id: i64,
    pub name: String,
    pub series: String,
    pub is_liability: bool,
    pub sort_order: i64,
}

#[derive(Debug, Serialize)]
pub struct Category {
    pub id: i64,
    pub name: String,
    pub kind: String,
    /// A sub-category's is its parent's: colours belong to top-level ones.
    pub series: String,
    pub parent_id: Option<i64>,
}

#[derive(Debug, PartialEq, Serialize)]
pub struct Product {
    pub id: i64,
    pub institution_id: i64,
    pub asset_class_id: i64,
    pub name: String,
    pub currency: String,
    pub identifier: String,
    pub archived: bool,
    pub record_id: Option<i64>,
}

#[derive(Debug, PartialEq, Serialize)]
pub struct Snapshot {
    pub id: i64,
    pub product_id: i64,
    pub date: String,
    pub value: String,
    pub quantity: Option<String>,
    pub unit_price: Option<String>,
    pub note: String,
    pub record_id: Option<i64>,
}

#[derive(Debug, PartialEq, Serialize)]
pub struct Transaction {
    pub id: i64,
    pub product_id: i64,
    pub date: String,
    pub amount: String,
    pub description: String,
    pub counterparty: String,
    pub kind: String,
    pub category_id: Option<i64>,
    pub transfer_group: Option<String>,
    pub quantity: Option<String>,
    pub fx_rate: Option<String>,
    pub record_id: Option<i64>,
}

#[derive(Debug, Serialize)]
pub struct Record {
    pub id: i64,
    pub at: i64,
    pub summary: String,
    pub source: String,
    pub chat_id: Option<i64>,
    pub reverted_at: Option<i64>,
    /// Rows that still carry this record: products, snapshots, transactions.
    pub added: u64,
    /// Snapshots it changed, and removed, as kept for reverting.
    pub edited: u64,
    pub removed: u64,
}

/// Read everything, in one read transaction so the parts agree.
/// `currencies`: more currencies to give the rate history of (the user's
/// main currency).
pub fn read(conn: &Connection, currencies: &[String]) -> rusqlite::Result<Ledger> {
    // Rolled back when dropped: it only reads.
    let tx = conn.unchecked_transaction()?;
    let conn = &*tx;
    let institutions = rows(
        conn,
        "SELECT id, name, type, notes FROM institutions ORDER BY name, id",
        |r| {
            Ok(Institution {
                id: r.get(0)?,
                name: r.get(1)?,
                kind: r.get(2)?,
                notes: r.get(3)?,
            })
        },
    )?;
    let asset_classes = rows(
        conn,
        "SELECT id, name, series, is_liability, sort_order FROM asset_classes
         ORDER BY sort_order, id",
        |r| {
            Ok(AssetClass {
                id: r.get(0)?,
                name: r.get(1)?,
                series: r.get(2)?,
                is_liability: r.get(3)?,
                sort_order: r.get(4)?,
            })
        },
    )?;
    let categories = rows(
        conn,
        "SELECT c.id, c.name, c.kind, coalesce(c.series, p.series), c.parent_id
         FROM categories c LEFT JOIN categories p ON p.id = c.parent_id
         ORDER BY c.kind, c.name, c.id",
        |r| {
            Ok(Category {
                id: r.get(0)?,
                name: r.get(1)?,
                kind: r.get(2)?,
                series: r.get(3)?,
                parent_id: r.get(4)?,
            })
        },
    )?;
    let products = rows(
        conn,
        "SELECT id, institution_id, asset_class_id, name, currency, identifier, archived, record_id
         FROM products ORDER BY id",
        |r| {
            Ok(Product {
                id: r.get(0)?,
                institution_id: r.get(1)?,
                asset_class_id: r.get(2)?,
                name: r.get(3)?,
                currency: r.get(4)?,
                identifier: r.get(5)?,
                archived: r.get(6)?,
                record_id: r.get(7)?,
            })
        },
    )?;
    let snapshots = rows(
        conn,
        "SELECT id, product_id, date, value, quantity, unit_price, note, record_id
         FROM snapshots ORDER BY date, product_id",
        |r| {
            Ok(Snapshot {
                id: r.get(0)?,
                product_id: r.get(1)?,
                date: r.get(2)?,
                value: r.get(3)?,
                quantity: r.get(4)?,
                unit_price: r.get(5)?,
                note: r.get(6)?,
                record_id: r.get(7)?,
            })
        },
    )?;
    // Read in the order they are stored and sorted here: by the date index,
    // SQLite would go back and forth between pages, each decrypted again
    // once it has left the page cache.
    let mut transactions = rows(
        conn,
        "SELECT id, product_id, date, amount, description, counterparty, kind, category_id,
                transfer_group, quantity, fx_rate, record_id
         FROM transactions",
        |r| {
            Ok(Transaction {
                id: r.get(0)?,
                product_id: r.get(1)?,
                date: r.get(2)?,
                amount: r.get(3)?,
                description: r.get(4)?,
                counterparty: r.get(5)?,
                kind: r.get(6)?,
                category_id: r.get(7)?,
                transfer_group: r.get(8)?,
                quantity: r.get(9)?,
                fx_rate: r.get(10)?,
                record_id: r.get(11)?,
            })
        },
    )?;
    transactions.sort_unstable_by(|a, b| a.date.cmp(&b.date).then(a.id.cmp(&b.id)));

    let mut added: HashMap<i64, u64> = HashMap::new();
    for id in products
        .iter()
        .filter_map(|p| p.record_id)
        .chain(snapshots.iter().filter_map(|s| s.record_id))
        .chain(transactions.iter().filter_map(|t| t.record_id))
    {
        *added.entry(id).or_default() += 1;
    }
    // Sorted here too: SQLite would carry the revert data through its sort.
    let mut records = rows(
        conn,
        "SELECT id, at, summary, source, chat_id, reverted_at, revert_json FROM records",
        |r| {
            let id: i64 = r.get(0)?;
            let revert = r.get_ref(6)?.as_str_or_null()?;
            // Only counts are needed. A row that doesn't parse costs its
            // counts, not the whole ledger.
            let revert = match revert.map(|j| serde_json::from_str::<RevertCounts>(j)) {
                Some(Ok(c)) => c,
                Some(Err(e)) => {
                    tracing::warn!(record = id, error = %e, "record's revert data unreadable");
                    RevertCounts::default()
                }
                None => RevertCounts::default(),
            };
            Ok(Record {
                id,
                at: r.get(1)?,
                summary: r.get(2)?,
                source: r.get(3)?,
                chat_id: r.get(4)?,
                reverted_at: r.get(5)?,
                added: added.get(&id).copied().unwrap_or(0).max(revert.created()),
                edited: (revert.edited_snapshots.len() + revert.updated()) as u64,
                removed: (revert.deleted_snapshots.len() + revert.deleted()) as u64,
            })
        },
    )?;

    records.sort_unstable_by_key(|r| std::cmp::Reverse((r.at, r.id)));

    let (goals, commitments) = goals::list_all(conn)?;
    Ok(Ledger {
        institutions,
        asset_classes,
        categories,
        products,
        snapshots,
        transactions,
        records,
        goals,
        commitments,
        fx: Fx::read(conn, currencies)?,
    })
}

/// The shape of `RecordRevert`, counted rather than parsed row by row.
#[derive(Default, serde::Deserialize)]
struct RevertCounts {
    #[serde(default)]
    edited_snapshots: Vec<serde::de::IgnoredAny>,
    #[serde(default)]
    deleted_snapshots: Vec<serde::de::IgnoredAny>,
    /// A record made from a proposal: every row it touched.
    #[serde(default)]
    changes: Vec<ChangeShape>,
}

/// Whether a row was there before and after (`changes::RowChange`).
#[derive(serde::Deserialize)]
struct ChangeShape {
    before: Option<serde::de::IgnoredAny>,
    after: Option<serde::de::IgnoredAny>,
}

impl RevertCounts {
    fn count(&self, before: bool, after: bool) -> usize {
        self.changes
            .iter()
            .filter(|c| c.before.is_some() == before && c.after.is_some() == after)
            .count()
    }
    /// Every row the record created, whether or not it carries the record's id.
    fn created(&self) -> u64 {
        self.count(false, true) as u64
    }
    fn updated(&self) -> usize {
        self.count(true, true)
    }
    fn deleted(&self) -> usize {
        self.count(true, false)
    }
}

fn rows<T>(
    conn: &Connection,
    sql: &str,
    f: impl FnMut(&rusqlite::Row<'_>) -> rusqlite::Result<T>,
) -> rusqlite::Result<Vec<T>> {
    conn.prepare(sql)?.query_map([], f)?.collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::finance::strata;

    use crate::finance::test_db as db;

    #[test]
    fn reads_back_an_imported_strata_backup() {
        let c = db();
        let json = std::fs::read(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/tests/fixtures/strata-backup.json"
        ))
        .unwrap();
        let (created_at, ledger) = strata::parse(&json).unwrap();
        strata::write(&c, &ledger, created_at, false).unwrap();

        let l = read(&c, &[]).unwrap();
        assert_eq!(l.institutions.len(), 2);
        assert_eq!(l.asset_classes.len(), 4);
        assert_eq!(l.products.len(), 3);
        assert_eq!(l.snapshots.len(), 3);
        assert_eq!(l.transactions.len(), 5);
        assert_eq!(l.records.len(), 2);
        assert!(l.goals.is_empty());
        // Every record's rows are accounted for.
        let carried = l.products.iter().filter(|p| p.record_id.is_some()).count()
            + l.snapshots.iter().filter(|s| s.record_id.is_some()).count()
            + l.transactions
                .iter()
                .filter(|t| t.record_id.is_some())
                .count();
        assert_eq!(
            l.records.iter().map(|r| r.added).sum::<u64>(),
            carried as u64
        );
        // Ordered for the app: snapshots and transactions oldest first.
        assert!(l.transactions.windows(2).all(|w| w[0].date <= w[1].date));
    }

    #[test]
    fn an_unreadable_record_costs_its_counts_not_the_ledger() {
        let c = db();
        c.execute(
            "INSERT INTO records (id, at, summary, revert_json) VALUES (1, 0, 'x', 'not json')",
            [],
        )
        .unwrap();
        let l = read(&c, &[]).unwrap();
        assert_eq!((l.records[0].edited, l.records[0].removed), (0, 0));
    }

    #[test]
    fn sub_categories_carry_their_parents_colour() {
        let c = db();
        c.execute_batch(
            "INSERT INTO categories (id, name, kind, series) VALUES (1, 'Food', 'expense', 'saffron');
             INSERT INTO categories (id, name, kind, parent_id) VALUES (2, 'Groceries', 'expense', 1);",
        )
        .unwrap();
        let l = read(&c, &[]).unwrap();
        let groceries = l.categories.iter().find(|c| c.id == 2).unwrap();
        assert_eq!(
            (groceries.series.as_str(), groceries.parent_id),
            ("saffron", Some(1))
        );
    }
}
