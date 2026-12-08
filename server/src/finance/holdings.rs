//! Editing what the user holds: institutions, the products at them, the
//! snapshots that value those products over time, the categories, and the
//! transactions. Rows come back in the
//! ledger's shape (`ledger.rs`), so the app can put them straight in place.
//!
//! These are the user's own edits: they carry no record. A row a record added
//! keeps its `record_id` when edited.

use chrono::NaiveDate;
use rusqlite::{Connection, OptionalExtension, params};
use rust_decimal::Decimal;
use serde::{Deserialize, Deserializer};

use super::goals::decimal;
use super::ledger::{AssetClass, Category, Institution, Product, Snapshot, Transaction};
use super::model::{FlowKind, InstitutionType, Series};

/// Why an edit was refused; safe to show (names the field, not the value).
#[derive(Debug, thiserror::Error)]
pub enum HoldingError {
    #[error("{0}")]
    Invalid(String),
    /// It clashes with what is there: a name or a date already taken, or an
    /// institution that still holds products.
    #[error("{0}")]
    Conflict(String),
    #[error("not found")]
    NotFound,
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

type Result<T> = std::result::Result<T, HoldingError>;

pub const MAX_NAME_CHARS: usize = 100;
pub const MAX_TEXT_CHARS: usize = 2000;
/// As Nuo's own changes allow (`changes.rs`).
pub const MAX_DESCRIPTION_CHARS: usize = 300;
pub const MAX_COUNTERPARTY_CHARS: usize = 200;

const DEBT_FEEDS: &str = "a debt can't feed goals: remove the goal sources of its products first";

/// A field that may be sent as `null` to clear it: absent is `None`, `null`
/// is `Some(None)`.
fn nullable<'de, D: Deserializer<'de>, T: Deserialize<'de>>(
    d: D,
) -> std::result::Result<Option<Option<T>>, D::Error> {
    Option::<T>::deserialize(d).map(Some)
}

// Institutions

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewInstitution {
    pub name: String,
    #[serde(rename = "type")]
    pub kind: InstitutionType,
    #[serde(default)]
    pub notes: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct InstitutionChange {
    pub name: Option<String>,
    #[serde(rename = "type")]
    pub kind: Option<InstitutionType>,
    pub notes: Option<String>,
}

pub fn institution(conn: &Connection, id: i64) -> rusqlite::Result<Option<Institution>> {
    conn.query_row(
        "SELECT id, name, type, notes FROM institutions WHERE id = ?1",
        [id],
        |r| {
            Ok(Institution {
                id: r.get(0)?,
                name: r.get(1)?,
                kind: r.get(2)?,
                notes: r.get(3)?,
            })
        },
    )
    .optional()
}

pub fn create_institution(conn: &Connection, new: NewInstitution, now: i64) -> Result<Institution> {
    let name = name(&new.name)?;
    let notes = text("notes", new.notes.as_deref().unwrap_or(""))?;
    conn.execute(
        "INSERT INTO institutions (name, type, notes, created_at) VALUES (?1, ?2, ?3, ?4)",
        params![name, new.kind.as_str(), notes, now],
    )
    .map_err(taken("an institution with that name already exists"))?;
    Ok(institution(conn, conn.last_insert_rowid())?.expect("just inserted"))
}

pub fn update_institution(
    conn: &Connection,
    id: i64,
    change: InstitutionChange,
) -> Result<Institution> {
    let mut i = institution(conn, id)?.ok_or(HoldingError::NotFound)?;
    if let Some(n) = &change.name {
        i.name = name(n)?;
    }
    if let Some(k) = change.kind {
        i.kind = k.as_str().to_string();
    }
    if let Some(n) = &change.notes {
        i.notes = text("notes", n)?;
    }
    conn.execute(
        "UPDATE institutions SET name = ?2, type = ?3, notes = ?4 WHERE id = ?1",
        params![id, i.name, i.kind, i.notes],
    )
    .map_err(taken("an institution with that name already exists"))?;
    Ok(i)
}

/// Only an institution that holds nothing: its products, and their history,
/// are never removed along with it.
pub fn delete_institution(conn: &Connection, id: i64) -> Result<()> {
    institution(conn, id)?.ok_or(HoldingError::NotFound)?;
    let held: i64 = conn.query_row(
        "SELECT count(*) FROM products WHERE institution_id = ?1",
        [id],
        |r| r.get(0),
    )?;
    if held > 0 {
        return Err(HoldingError::Conflict(
            "it still holds products: move or delete them first".into(),
        ));
    }
    conn.execute("DELETE FROM institutions WHERE id = ?1", [id])?;
    Ok(())
}

// Asset classes

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewAssetClass {
    pub name: String,
    pub series: Series,
    #[serde(default)]
    pub is_liability: bool,
    /// Defaults to after the last one.
    #[serde(default)]
    pub sort_order: Option<i64>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct AssetClassChange {
    pub name: Option<String>,
    pub series: Option<Series>,
    pub is_liability: Option<bool>,
    pub sort_order: Option<i64>,
}

pub fn asset_class(conn: &Connection, id: i64) -> rusqlite::Result<Option<AssetClass>> {
    conn.query_row(
        "SELECT id, name, series, is_liability, sort_order FROM asset_classes WHERE id = ?1",
        [id],
        |r| {
            Ok(AssetClass {
                id: r.get(0)?,
                name: r.get(1)?,
                series: r.get(2)?,
                is_liability: r.get(3)?,
                sort_order: r.get(4)?,
            })
        },
    )
    .optional()
}

const CLASS_TAKEN: &str = "an asset class with that name already exists";

pub fn create_asset_class(conn: &Connection, new: NewAssetClass) -> Result<AssetClass> {
    let name = name(&new.name)?;
    let order = match new.sort_order {
        Some(o) => o,
        None => conn.query_row(
            "SELECT coalesce(max(sort_order) + 1, 0) FROM asset_classes",
            [],
            |r| r.get(0),
        )?,
    };
    conn.execute(
        "INSERT INTO asset_classes (name, series, is_liability, sort_order) VALUES (?1, ?2, ?3, ?4)",
        params![name, new.series.as_str(), new.is_liability, order],
    )
    .map_err(taken(CLASS_TAKEN))?;
    Ok(asset_class(conn, conn.last_insert_rowid())?.expect("just inserted"))
}

pub fn update_asset_class(
    conn: &Connection,
    id: i64,
    change: AssetClassChange,
) -> Result<AssetClass> {
    let mut a = asset_class(conn, id)?.ok_or(HoldingError::NotFound)?;
    if let Some(n) = &change.name {
        a.name = name(n)?;
    }
    if let Some(s) = change.series {
        a.series = s.as_str().to_string();
    }
    if let Some(l) = change.is_liability {
        let feeding: bool = conn.query_row(
            "SELECT EXISTS (SELECT 1 FROM goal_sources gs JOIN products p ON p.id = gs.product_id
                            WHERE p.asset_class_id = ?1)",
            [id],
            |r| r.get(0),
        )?;
        if l && !a.is_liability && feeding {
            return Err(HoldingError::Conflict(DEBT_FEEDS.into()));
        }
        a.is_liability = l;
    }
    if let Some(o) = change.sort_order {
        a.sort_order = o;
    }
    conn.execute(
        "UPDATE asset_classes SET name = ?2, series = ?3, is_liability = ?4, sort_order = ?5
         WHERE id = ?1",
        params![id, a.name, a.series, a.is_liability, a.sort_order],
    )
    .map_err(taken(CLASS_TAKEN))?;
    Ok(a)
}

/// Only a class no product is in.
pub fn delete_asset_class(conn: &Connection, id: i64) -> Result<()> {
    asset_class(conn, id)?.ok_or(HoldingError::NotFound)?;
    let used: i64 = conn.query_row(
        "SELECT count(*) FROM products WHERE asset_class_id = ?1",
        [id],
        |r| r.get(0),
    )?;
    if used > 0 {
        return Err(HoldingError::Conflict(
            "products are still in it: move them to another class first".into(),
        ));
    }
    conn.execute("DELETE FROM asset_classes WHERE id = ?1", [id])?;
    Ok(())
}

// Categories

/// A top-level category takes a kind and a colour; a sub-category takes its
/// parent's, so it sends neither.
#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewCategory {
    pub name: String,
    #[serde(default)]
    pub kind: Option<FlowKind>,
    #[serde(default)]
    pub series: Option<Series>,
    #[serde(default)]
    pub parent_id: Option<i64>,
}

/// A colour only for a top-level category; a new parent only for a
/// sub-category, and one of the same kind.
#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct CategoryChange {
    pub name: Option<String>,
    pub series: Option<Series>,
    pub parent_id: Option<i64>,
}

pub fn category(conn: &Connection, id: i64) -> rusqlite::Result<Option<Category>> {
    conn.query_row(
        "SELECT c.id, c.name, c.kind, coalesce(c.series, p.series), c.parent_id
         FROM categories c LEFT JOIN categories p ON p.id = c.parent_id WHERE c.id = ?1",
        [id],
        |r| {
            Ok(Category {
                id: r.get(0)?,
                name: r.get(1)?,
                kind: r.get(2)?,
                series: r.get(3)?,
                parent_id: r.get(4)?,
            })
        },
    )
    .optional()
}

const CATEGORY_TAKEN: &str = "a category with that name already exists";

/// The top-level category a sub-category goes under.
fn parent(conn: &Connection, id: i64) -> Result<Category> {
    match category(conn, id)? {
        Some(p) if p.parent_id.is_none() => Ok(p),
        Some(_) => Err(HoldingError::Invalid(
            "sub-categories go one level deep: pick a top-level category".into(),
        )),
        // Gone since the app last looked: not found, so it fetches the ledger again.
        None => Err(HoldingError::NotFound),
    }
}

pub fn create_category(conn: &Connection, new: NewCategory) -> Result<Category> {
    let name = name(&new.name)?;
    let (kind, series) = match new.parent_id {
        Some(pid) => {
            let p = parent(conn, pid)?;
            if new.kind.is_some_and(|k| k.as_str() != p.kind) {
                return Err(HoldingError::Invalid(
                    "a sub-category has its parent's kind".into(),
                ));
            }
            if new.series.is_some() {
                return Err(HoldingError::Invalid(
                    "a sub-category takes its parent's colour".into(),
                ));
            }
            (p.kind, None)
        }
        None => {
            let kind = new
                .kind
                .ok_or_else(|| HoldingError::Invalid("a top-level category needs a kind".into()))?;
            let series = new.series.ok_or_else(|| {
                HoldingError::Invalid("a top-level category needs a colour".into())
            })?;
            (kind.as_str().to_string(), Some(series.as_str()))
        }
    };
    conn.execute(
        "INSERT INTO categories (name, kind, series, parent_id) VALUES (?1, ?2, ?3, ?4)",
        params![name, kind, series, new.parent_id],
    )
    .map_err(taken(CATEGORY_TAKEN))?;
    Ok(category(conn, conn.last_insert_rowid())?.expect("just inserted"))
}

pub fn update_category(conn: &Connection, id: i64, change: CategoryChange) -> Result<Category> {
    let mut c = category(conn, id)?.ok_or(HoldingError::NotFound)?;
    if let Some(n) = &change.name {
        c.name = name(n)?;
    }
    let mut own_series: Option<String> = None;
    match c.parent_id {
        None => {
            if change.parent_id.is_some() {
                return Err(HoldingError::Invalid(
                    "a top-level category stays top-level".into(),
                ));
            }
            if let Some(s) = change.series {
                c.series = s.as_str().to_string();
            }
            own_series = Some(c.series.clone());
        }
        Some(_) => {
            if change.series.is_some() {
                return Err(HoldingError::Invalid(
                    "a sub-category takes its parent's colour".into(),
                ));
            }
            if let Some(pid) = change.parent_id {
                let p = parent(conn, pid)?;
                if p.kind != c.kind {
                    return Err(HoldingError::Invalid(
                        "a sub-category moves only under a category of its kind".into(),
                    ));
                }
                c.parent_id = Some(pid);
                c.series = p.series;
            }
        }
    }
    conn.execute(
        "UPDATE categories SET name = ?2, series = ?3, parent_id = ?4 WHERE id = ?1",
        params![id, c.name, own_series, c.parent_id],
    )
    .map_err(taken(CATEGORY_TAKEN))?;
    Ok(c)
}

/// A category with sub-categories is refused. A sub-category's transactions
/// move up to its parent; a top-level one's are left uncategorised.
pub fn delete_category(conn: &Connection, id: i64) -> Result<()> {
    // The checks and the delete in one transaction, so a sub-category added meanwhile is a conflict, not a failure.
    let tx = rusqlite::Transaction::new_unchecked(conn, rusqlite::TransactionBehavior::Immediate)?;
    let c = category(&tx, id)?.ok_or(HoldingError::NotFound)?;
    let subs: i64 = tx.query_row(
        "SELECT count(*) FROM categories WHERE parent_id = ?1",
        [id],
        |r| r.get(0),
    )?;
    if subs > 0 {
        return Err(HoldingError::Conflict(
            "it has sub-categories: delete them first".into(),
        ));
    }
    if let Some(pid) = c.parent_id {
        tx.execute(
            "UPDATE transactions SET category_id = ?2 WHERE category_id = ?1",
            params![id, pid],
        )?;
    }
    tx.execute("DELETE FROM categories WHERE id = ?1", [id])?;
    tx.commit()?;
    Ok(())
}

// Products

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewProduct {
    pub institution_id: i64,
    pub asset_class_id: i64,
    pub name: String,
    #[serde(default)]
    pub currency: Option<String>,
    #[serde(default)]
    pub identifier: Option<String>,
    #[serde(default)]
    pub archived: Option<bool>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ProductChange {
    pub institution_id: Option<i64>,
    pub asset_class_id: Option<i64>,
    pub name: Option<String>,
    pub currency: Option<String>,
    pub identifier: Option<String>,
    pub archived: Option<bool>,
}

pub fn product(conn: &Connection, id: i64) -> rusqlite::Result<Option<Product>> {
    conn.query_row(
        "SELECT id, institution_id, asset_class_id, name, currency, identifier, archived, record_id
         FROM products WHERE id = ?1",
        [id],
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
    )
    .optional()
}

pub fn create_product(conn: &Connection, new: NewProduct, now: i64) -> Result<Product> {
    let name = name(&new.name)?;
    let currency = currency(new.currency.as_deref().unwrap_or("EUR"))?;
    let identifier = text("identifier", new.identifier.as_deref().unwrap_or(""))?;
    exists(conn, "institutions", new.institution_id, "institution")?;
    exists(conn, "asset_classes", new.asset_class_id, "asset class")?;
    conn.execute(
        "INSERT INTO products (institution_id, asset_class_id, name, currency, identifier, archived, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
        params![
            new.institution_id,
            new.asset_class_id,
            name,
            currency,
            identifier,
            new.archived.unwrap_or(false),
            now
        ],
    )?;
    Ok(product(conn, conn.last_insert_rowid())?.expect("just inserted"))
}

pub fn update_product(conn: &Connection, id: i64, change: ProductChange) -> Result<Product> {
    let mut p = product(conn, id)?.ok_or(HoldingError::NotFound)?;
    if let Some(i) = change.institution_id {
        exists(conn, "institutions", i, "institution")?;
        p.institution_id = i;
    }
    if let Some(a) = change.asset_class_id {
        exists(conn, "asset_classes", a, "asset class")?;
        let debt: bool = conn.query_row(
            "SELECT is_liability FROM asset_classes WHERE id = ?1",
            [a],
            |r| r.get(0),
        )?;
        if debt && super::changes::feeds_goals(conn, id)? {
            return Err(HoldingError::Conflict(DEBT_FEEDS.into()));
        }
        p.asset_class_id = a;
    }
    if let Some(n) = &change.name {
        p.name = name(n)?;
    }
    if let Some(c) = &change.currency {
        let c = currency(c)?;
        if c != p.currency && super::changes::feeds_goals(conn, id)? {
            return Err(HoldingError::Conflict(
                "it feeds goals in its currency: remove those goal sources first".into(),
            ));
        }
        p.currency = c;
    }
    if let Some(i) = &change.identifier {
        p.identifier = text("identifier", i)?;
    }
    if let Some(a) = change.archived {
        p.archived = a;
    }
    conn.execute(
        "UPDATE products SET institution_id = ?2, asset_class_id = ?3, name = ?4, currency = ?5,
         identifier = ?6, archived = ?7 WHERE id = ?1",
        params![
            id,
            p.institution_id,
            p.asset_class_id,
            p.name,
            p.currency,
            p.identifier,
            p.archived
        ],
    )?;
    Ok(p)
}

/// Removes the product with its snapshots and transactions.
pub fn delete_product(conn: &Connection, id: i64) -> Result<()> {
    match conn.execute("DELETE FROM products WHERE id = ?1", [id])? {
        0 => Err(HoldingError::NotFound),
        _ => Ok(()),
    }
}

// Snapshots

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewSnapshot {
    pub product_id: i64,
    pub date: String,
    pub value: String,
    #[serde(default)]
    pub quantity: Option<String>,
    #[serde(default)]
    pub note: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct SnapshotChange {
    pub date: Option<String>,
    pub value: Option<String>,
    /// `null` clears it.
    #[serde(default, deserialize_with = "nullable")]
    pub quantity: Option<Option<String>>,
    pub note: Option<String>,
}

pub fn snapshot(conn: &Connection, id: i64) -> rusqlite::Result<Option<Snapshot>> {
    conn.query_row(
        "SELECT id, product_id, date, value, quantity, unit_price, note, record_id
         FROM snapshots WHERE id = ?1",
        [id],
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
    )
    .optional()
}

const SNAPSHOT_TAKEN: &str = "this product already has a snapshot on that date";

pub fn create_snapshot(conn: &Connection, new: NewSnapshot) -> Result<Snapshot> {
    exists(conn, "products", new.product_id, "product")?;
    let date = date(&new.date)?;
    let value = amount_field("value", &new.value)?;
    let quantity = new
        .quantity
        .as_deref()
        .map(|q| amount_field("quantity", q))
        .transpose()?;
    let note = text("note", new.note.as_deref().unwrap_or(""))?;
    conn.execute(
        "INSERT INTO snapshots (product_id, date, value, quantity, note) VALUES (?1, ?2, ?3, ?4, ?5)",
        params![new.product_id, date, value, quantity, note],
    )
    .map_err(taken(SNAPSHOT_TAKEN))?;
    Ok(snapshot(conn, conn.last_insert_rowid())?.expect("just inserted"))
}

/// A unit price that no longer matches the value or quantity is dropped
/// rather than left wrong.
pub fn update_snapshot(conn: &Connection, id: i64, change: SnapshotChange) -> Result<Snapshot> {
    let mut s = snapshot(conn, id)?.ok_or(HoldingError::NotFound)?;
    if let Some(d) = &change.date {
        s.date = date(d)?;
    }
    // Compared as numbers: an import keeps "1250.50" as written, and the app
    // sends it back as "1250.5". The same number keeps its stored text.
    if let Some(v) = &change.value {
        let v = amount_field("value", v)?;
        if !same(Some(&v), Some(&s.value)) {
            s.unit_price = None;
            s.value = v;
        }
    }
    if let Some(q) = &change.quantity {
        let q = q
            .as_deref()
            .map(|q| amount_field("quantity", q))
            .transpose()?;
        if !same(q.as_deref(), s.quantity.as_deref()) {
            s.unit_price = None;
            s.quantity = q;
        }
    }
    if let Some(n) = &change.note {
        s.note = text("note", n)?;
    }
    conn.execute(
        "UPDATE snapshots SET date = ?2, value = ?3, quantity = ?4, unit_price = ?5, note = ?6
         WHERE id = ?1",
        params![id, s.date, s.value, s.quantity, s.unit_price, s.note],
    )
    .map_err(taken(SNAPSHOT_TAKEN))?;
    Ok(s)
}

pub fn delete_snapshot(conn: &Connection, id: i64) -> Result<()> {
    match conn.execute("DELETE FROM snapshots WHERE id = ?1", [id])? {
        0 => Err(HoldingError::NotFound),
        _ => Ok(()),
    }
}

// Transactions

/// The kinds a transaction can be, as the schema has them.
const TX_KINDS: [&str; 7] = [
    "expense", "income", "transfer", "trade", "dividend", "interest", "fee",
];

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewTransaction {
    pub product_id: i64,
    pub date: String,
    /// Signed, from the product's point of view: money out is negative.
    pub amount: String,
    pub description: String,
    pub kind: String,
    #[serde(default)]
    pub counterparty: Option<String>,
    #[serde(default)]
    pub category_id: Option<i64>,
    #[serde(default)]
    pub quantity: Option<String>,
}

/// What the user may change on a transaction; what is left out stays.
#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct TransactionChange {
    pub product_id: Option<i64>,
    pub date: Option<String>,
    pub amount: Option<String>,
    pub description: Option<String>,
    pub counterparty: Option<String>,
    pub kind: Option<String>,
    /// `null` leaves it uncategorised. Left out, it stays where it still
    /// fits the kind, and is cleared where it no longer does.
    #[serde(default, deserialize_with = "nullable")]
    pub category_id: Option<Option<i64>>,
    /// `null` clears it.
    #[serde(default, deserialize_with = "nullable")]
    pub quantity: Option<Option<String>>,
}

pub fn transaction(conn: &Connection, id: i64) -> rusqlite::Result<Option<Transaction>> {
    conn.query_row(
        "SELECT id, product_id, date, amount, description, counterparty, kind, category_id,
                transfer_group, quantity, fx_rate, record_id
         FROM transactions WHERE id = ?1",
        [id],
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
    )
    .optional()
}

pub fn create_transaction(conn: &Connection, new: NewTransaction, now: i64) -> Result<Transaction> {
    let tx = rusqlite::Transaction::new_unchecked(conn, rusqlite::TransactionBehavior::Immediate)?;
    exists(&tx, "products", new.product_id, "product")?;
    let date = date(&new.date)?;
    let amount = tx_amount(&new.amount)?;
    let description = line("description", &new.description, MAX_DESCRIPTION_CHARS, true)?;
    let counterparty = line(
        "counterparty",
        new.counterparty.as_deref().unwrap_or(""),
        MAX_COUNTERPARTY_CHARS,
        false,
    )?;
    let kind = tx_kind(&new.kind)?;
    if let Some(c) = new.category_id {
        fits(&tx, &kind, c).map_err(|e| match e {
            HoldingError::NotFound => HoldingError::Invalid("there is no such category".into()),
            e => e,
        })?;
    }
    let quantity = new
        .quantity
        .as_deref()
        .map(|q| amount_field("quantity", q))
        .transpose()?;
    tx.execute(
        "INSERT INTO transactions (product_id, date, amount, description, counterparty, kind,
                                   category_id, quantity, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
        params![
            new.product_id,
            date,
            amount,
            description,
            counterparty,
            kind,
            new.category_id,
            quantity,
            now
        ],
    )?;
    let id = tx.last_insert_rowid();
    tx.commit()?;
    Ok(transaction(conn, id)?.expect("just inserted"))
}

/// Spending takes a spending category and income an income one, top-level
/// or sub; transfers, trades and investment flows take none. Moving it to a
/// product in another currency drops the exchange rate, which was for the
/// old one. The other side of a transfer or trade is a row of its own, and
/// stays as it is.
pub fn update_transaction(
    conn: &Connection,
    id: i64,
    change: TransactionChange,
) -> Result<Transaction> {
    // The checks and the update in one transaction: another writer (an import) can't slip between them.
    let tx = rusqlite::Transaction::new_unchecked(conn, rusqlite::TransactionBehavior::Immediate)?;
    let mut t = transaction(&tx, id)?.ok_or(HoldingError::NotFound)?;
    if let Some(p) = change.product_id
        && p != t.product_id
    {
        exists(&tx, "products", p, "product")?;
        let currencies: (String, String) = tx.query_row(
            "SELECT (SELECT currency FROM products WHERE id = ?1),
                    (SELECT currency FROM products WHERE id = ?2)",
            params![t.product_id, p],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        if currencies.0 != currencies.1 {
            t.fx_rate = None;
        }
        t.product_id = p;
    }
    if let Some(d) = &change.date {
        t.date = date(d)?;
    }
    // Compared as numbers, as snapshots are: the same number keeps its stored text.
    if let Some(a) = &change.amount {
        let a = tx_amount(a)?;
        if !same(Some(&a), Some(&t.amount)) {
            t.amount = a;
        }
    }
    // Checked only when changed: an import may have stored text these checks would refuse.
    if let Some(d) = &change.description
        && d.trim() != t.description
    {
        t.description = line("description", d, MAX_DESCRIPTION_CHARS, true)?;
    }
    if let Some(c) = &change.counterparty
        && c.trim() != t.counterparty
    {
        t.counterparty = line("counterparty", c, MAX_COUNTERPARTY_CHARS, false)?;
    }
    let was = t.kind.clone();
    if let Some(k) = &change.kind {
        t.kind = tx_kind(k)?;
    }
    // Units bought or sold belong to a trade: no longer one, and none sent, they go.
    if was == "trade" && t.kind != "trade" && change.quantity.is_none() {
        t.quantity = None;
    }
    if let Some(q) = &change.quantity {
        let q = q
            .as_deref()
            .map(|q| amount_field("quantity", q))
            .transpose()?;
        if !same(q.as_deref(), t.quantity.as_deref()) {
            t.quantity = q;
        }
    }
    match change.category_id {
        Some(Some(c)) => {
            fits(&tx, &t.kind, c)?;
            t.category_id = Some(c);
        }
        Some(None) => t.category_id = None,
        None => {
            if let Some(c) = t.category_id {
                match fits(&tx, &t.kind, c) {
                    Ok(()) => {}
                    Err(HoldingError::Invalid(_) | HoldingError::NotFound) => t.category_id = None,
                    Err(e) => return Err(e),
                }
            }
        }
    }
    tx.execute(
        "UPDATE transactions SET product_id = ?2, date = ?3, amount = ?4, description = ?5,
         counterparty = ?6, kind = ?7, category_id = ?8, quantity = ?9, fx_rate = ?10
         WHERE id = ?1",
        params![
            id,
            t.product_id,
            t.date,
            t.amount,
            t.description,
            t.counterparty,
            t.kind,
            t.category_id,
            t.quantity,
            t.fx_rate
        ],
    )?;
    tx.commit()?;
    Ok(t)
}

/// Only this row: the other side of a transfer or trade stays.
pub fn delete_transaction(conn: &Connection, id: i64) -> Result<()> {
    match conn.execute("DELETE FROM transactions WHERE id = ?1", [id])? {
        0 => Err(HoldingError::NotFound),
        _ => Ok(()),
    }
}

/// Whether category [id] can hold a transaction of [kind]; a missing one is not found.
fn fits(conn: &Connection, kind: &str, id: i64) -> Result<()> {
    if kind != "expense" && kind != "income" {
        return Err(HoldingError::Invalid(
            "only spending and income can have a category".into(),
        ));
    }
    let of: String = conn
        .query_row("SELECT kind FROM categories WHERE id = ?1", [id], |r| {
            r.get(0)
        })
        .optional()?
        .ok_or(HoldingError::NotFound)?;
    if of != kind {
        return Err(HoldingError::Invalid(if kind == "expense" {
            "spending needs a spending category".into()
        } else {
            "income needs an income category".into()
        }));
    }
    Ok(())
}

fn tx_kind(raw: &str) -> Result<String> {
    TX_KINDS
        .iter()
        .find(|k| **k == raw)
        .map(|k| k.to_string())
        .ok_or_else(|| {
            HoldingError::Invalid(format!("kind must be one of {}", TX_KINDS.join(", ")))
        })
}

fn tx_amount(raw: &str) -> Result<String> {
    let a = amount_field("amount", raw)?;
    if decimal(&a).is_some_and(|d: Decimal| d.is_zero()) {
        return Err(HoldingError::Invalid("amount can't be zero".into()));
    }
    Ok(a)
}

/// One line of text, as the bank or the user writes it; [required] refuses an empty one.
fn line(field: &str, raw: &str, max: usize, required: bool) -> Result<String> {
    let d = raw.trim();
    if (required && d.is_empty()) || d.chars().count() > max {
        let least = if required { 1 } else { 0 };
        return Err(HoldingError::Invalid(format!(
            "{field} must be {least} to {max} characters"
        )));
    }
    if d.chars().any(char::is_control) {
        return Err(HoldingError::Invalid(format!(
            "{field} must not contain control characters"
        )));
    }
    Ok(d.to_string())
}

// Checks

/// Whether two stored decimals are the same number; absent only matches absent.
fn same(a: Option<&str>, b: Option<&str>) -> bool {
    match (a, b) {
        (None, None) => true,
        (Some(a), Some(b)) => {
            a == b || matches!((decimal(a), decimal(b)), (Some(x), Some(y)) if x == y)
        }
        _ => false,
    }
}

fn exists(conn: &Connection, table: &str, id: i64, what: &str) -> Result<()> {
    let found = conn
        .query_row(
            &format!("SELECT 1 FROM {table} WHERE id = ?1"),
            [id],
            |_| Ok(()),
        )
        .optional()?;
    found.ok_or_else(|| HoldingError::Invalid(format!("there is no such {what}")))
}

/// A unique constraint broken is a conflict worth explaining; anything else,
/// another constraint included, stays a database error.
fn taken(what: &'static str) -> impl Fn(rusqlite::Error) -> HoldingError {
    move |e| match &e {
        rusqlite::Error::SqliteFailure(f, _)
            if f.extended_code == rusqlite::ffi::SQLITE_CONSTRAINT_UNIQUE =>
        {
            HoldingError::Conflict(what.into())
        }
        _ => HoldingError::Db(e),
    }
}

fn name(raw: &str) -> Result<String> {
    let n = raw.trim();
    if n.is_empty() || n.chars().count() > MAX_NAME_CHARS {
        return Err(HoldingError::Invalid(format!(
            "name must be 1 to {MAX_NAME_CHARS} characters"
        )));
    }
    if n.chars().any(char::is_control) {
        return Err(HoldingError::Invalid(
            "name must not contain control characters".into(),
        ));
    }
    Ok(n.to_string())
}

/// Free text such as notes: trimmed, any length up to a limit, line breaks allowed.
fn text(field: &str, raw: &str) -> Result<String> {
    let t = raw.trim();
    if t.chars().count() > MAX_TEXT_CHARS {
        return Err(HoldingError::Invalid(format!(
            "{field} must be at most {MAX_TEXT_CHARS} characters"
        )));
    }
    if t.chars().any(|c| c.is_control() && c != '\n') {
        return Err(HoldingError::Invalid(format!(
            "{field} must not contain control characters"
        )));
    }
    Ok(t.to_string())
}

fn currency(raw: &str) -> Result<String> {
    if raw.len() == 3 && raw.bytes().all(|b| b.is_ascii_uppercase()) {
        Ok(raw.to_string())
    } else {
        Err(HoldingError::Invalid(
            "currency must be three capital letters, such as EUR".into(),
        ))
    }
}

/// Any plain decimal, negative included (an overdrawn account, a short position).
fn amount_field(field: &str, raw: &str) -> Result<String> {
    decimal(raw)
        .map(|d: Decimal| d.normalize().to_string())
        .ok_or_else(|| HoldingError::Invalid(format!("{field} must be a plain decimal")))
}

fn date(raw: &str) -> Result<String> {
    match NaiveDate::parse_from_str(raw, "%Y-%m-%d") {
        Ok(d) if raw.len() == 10 => Ok(d.format("%Y-%m-%d").to_string()),
        _ => Err(HoldingError::Invalid("date must be YYYY-MM-DD".into())),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::finance::test_db as db;

    fn setup(c: &Connection) -> (Institution, i64) {
        c.execute(
            "INSERT INTO asset_classes (name, series) VALUES ('Cash', 'teal')",
            [],
        )
        .unwrap();
        let bank = create_institution(
            c,
            NewInstitution {
                name: " Millennium ".into(),
                kind: InstitutionType::Bank,
                notes: None,
            },
            1,
        )
        .unwrap();
        (bank, c.last_insert_rowid())
    }

    fn new_product(institution_id: i64) -> NewProduct {
        NewProduct {
            institution_id,
            asset_class_id: 1,
            name: "Current account".into(),
            currency: None,
            identifier: Some("PT50 …1234".into()),
            archived: None,
        }
    }

    fn new_snapshot(product_id: i64, date: &str, value: &str) -> NewSnapshot {
        NewSnapshot {
            product_id,
            date: date.into(),
            value: value.into(),
            quantity: None,
            note: None,
        }
    }

    #[test]
    fn institutions_are_added_renamed_and_removed_only_when_empty() {
        let c = db();
        let (bank, _) = setup(&c);
        assert_eq!(
            (bank.name.as_str(), bank.kind.as_str()),
            ("Millennium", "bank")
        );
        let dup = NewInstitution {
            name: "Millennium".into(),
            kind: InstitutionType::Broker,
            notes: None,
        };
        assert!(matches!(
            create_institution(&c, dup, 2),
            Err(HoldingError::Conflict(_))
        ));

        let b = update_institution(
            &c,
            bank.id,
            InstitutionChange {
                name: Some("Millennium BCP".into()),
                notes: Some("Salary goes here".into()),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(
            (b.name.as_str(), b.notes.as_str()),
            ("Millennium BCP", "Salary goes here")
        );

        let p = create_product(&c, new_product(bank.id), 3).unwrap();
        assert!(matches!(
            delete_institution(&c, bank.id),
            Err(HoldingError::Conflict(_))
        ));
        delete_product(&c, p.id).unwrap();
        delete_institution(&c, bank.id).unwrap();
        assert!(matches!(
            delete_institution(&c, bank.id),
            Err(HoldingError::NotFound)
        ));
    }

    #[test]
    fn asset_classes_go_last_by_default_and_only_when_unused() {
        let c = db();
        let (bank, _) = setup(&c);
        let new = |name: &str| NewAssetClass {
            name: name.into(),
            series: Series::Coral,
            is_liability: true,
            sort_order: None,
        };
        let card = create_asset_class(&c, new("Credit card")).unwrap();
        assert_eq!((card.sort_order, card.is_liability), (1, true));
        assert!(matches!(
            create_asset_class(&c, new("Credit card")),
            Err(HoldingError::Conflict(_))
        ));
        let card = update_asset_class(
            &c,
            card.id,
            AssetClassChange {
                name: Some("Credit".into()),
                series: Some(Series::Violet),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(
            (card.name.as_str(), card.series.as_str()),
            ("Credit", "violet")
        );
        let mut p = new_product(bank.id);
        p.asset_class_id = card.id;
        let p = create_product(&c, p, 1).unwrap();
        assert!(matches!(
            delete_asset_class(&c, card.id),
            Err(HoldingError::Conflict(_))
        ));
        delete_product(&c, p.id).unwrap();
        delete_asset_class(&c, card.id).unwrap();
    }

    #[test]
    fn products_are_checked_against_what_they_point_at() {
        let c = db();
        let (bank, _) = setup(&c);
        let p = create_product(&c, new_product(bank.id), 1).unwrap();
        assert_eq!((p.currency.as_str(), p.archived), ("EUR", false));
        assert!(matches!(
            create_product(&c, new_product(99), 1),
            Err(HoldingError::Invalid(_))
        ));
        let bad = ProductChange {
            asset_class_id: Some(42),
            ..Default::default()
        };
        assert!(matches!(
            update_product(&c, p.id, bad),
            Err(HoldingError::Invalid(_))
        ));
        let p = update_product(
            &c,
            p.id,
            ProductChange {
                name: Some("Savings".into()),
                archived: Some(true),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!((p.name.as_str(), p.archived), ("Savings", true));
        assert_eq!(product(&c, p.id).unwrap().unwrap().name, "Savings");
    }

    #[test]
    fn snapshots_take_one_date_each_and_go_with_their_product() {
        let c = db();
        let (bank, _) = setup(&c);
        let p = create_product(&c, new_product(bank.id), 1).unwrap();
        let s = create_snapshot(&c, new_snapshot(p.id, "2026-11-30", "1250.50")).unwrap();
        assert_eq!(s.value, "1250.5");
        assert!(matches!(
            create_snapshot(&c, new_snapshot(p.id, "2026-11-30", "1")),
            Err(HoldingError::Conflict(_))
        ));
        let s2 = create_snapshot(&c, new_snapshot(p.id, "2026-10-31", "-20")).unwrap();
        assert!(matches!(
            update_snapshot(
                &c,
                s2.id,
                SnapshotChange {
                    date: Some("2026-11-30".into()),
                    ..Default::default()
                }
            ),
            Err(HoldingError::Conflict(_))
        ));
        for bad in ["2026-13-01", "2026-1-1", "30/11/2026"] {
            assert!(matches!(
                create_snapshot(&c, new_snapshot(p.id, bad, "1")),
                Err(HoldingError::Invalid(_))
            ));
        }
        assert!(matches!(
            create_snapshot(&c, new_snapshot(p.id, "2026-09-30", "1e3")),
            Err(HoldingError::Invalid(_))
        ));

        // A quantity is set, then cleared with null.
        let s = update_snapshot(
            &c,
            s.id,
            SnapshotChange {
                quantity: Some(Some("3".into())),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(s.quantity.as_deref(), Some("3"));
        let change: SnapshotChange = serde_json::from_str(r#"{"quantity": null}"#).unwrap();
        let s = update_snapshot(&c, s.id, change).unwrap();
        assert_eq!(s.quantity, None);
        let change: SnapshotChange = serde_json::from_str(r#"{"note": "From the app"}"#).unwrap();
        assert_eq!(change.quantity, None);

        delete_snapshot(&c, s2.id).unwrap();
        assert!(matches!(
            delete_snapshot(&c, s2.id),
            Err(HoldingError::NotFound)
        ));
        delete_product(&c, p.id).unwrap();
        assert_eq!(snapshot(&c, s.id).unwrap(), None);
    }

    #[test]
    fn an_edited_value_drops_a_unit_price_it_no_longer_matches() {
        let c = db();
        let (bank, _) = setup(&c);
        let p = create_product(&c, new_product(bank.id), 1).unwrap();
        let s = create_snapshot(&c, new_snapshot(p.id, "2026-11-30", "100")).unwrap();
        c.execute(
            "UPDATE snapshots SET unit_price = '10', quantity = '10' WHERE id = ?1",
            [s.id],
        )
        .unwrap();
        let same = update_snapshot(
            &c,
            s.id,
            SnapshotChange {
                value: Some("100.00".into()),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(same.unit_price.as_deref(), Some("10"));
        // As an import stores it, with its trailing zeros: the app sends the same number back.
        c.execute(
            "UPDATE snapshots SET value = '100.00', quantity = '10.000' WHERE id = ?1",
            [s.id],
        )
        .unwrap();
        let kept = update_snapshot(
            &c,
            s.id,
            SnapshotChange {
                value: Some("100".into()),
                quantity: Some(Some("10".into())),
                note: Some("Checked".into()),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(
            (
                kept.value.as_str(),
                kept.quantity.as_deref(),
                kept.unit_price.as_deref()
            ),
            ("100.00", Some("10.000"), Some("10"))
        );
        let moved = update_snapshot(
            &c,
            s.id,
            SnapshotChange {
                value: Some("120".into()),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(moved.unit_price, None);
    }

    fn top(c: &Connection, name: &str) -> Category {
        create_category(
            c,
            NewCategory {
                name: name.into(),
                kind: Some(FlowKind::Expense),
                series: Some(Series::Saffron),
                parent_id: None,
            },
        )
        .unwrap()
    }

    fn sub(c: &Connection, name: &str, parent_id: i64) -> Category {
        create_category(
            c,
            NewCategory {
                name: name.into(),
                kind: None,
                series: None,
                parent_id: Some(parent_id),
            },
        )
        .unwrap()
    }

    #[test]
    fn categories_nest_one_level_and_share_their_parents_colour() {
        let c = db();
        let food = top(&c, " Food ");
        assert_eq!(
            (food.name.as_str(), food.series.as_str(), food.kind.as_str()),
            ("Food", "saffron", "expense")
        );
        let groceries = sub(&c, "Groceries", food.id);
        assert_eq!(
            (groceries.series.as_str(), groceries.parent_id),
            ("saffron", Some(food.id))
        );

        // Not two levels deep, no colour of its own, no clashing names under one parent.
        let deeper = NewCategory {
            name: "Fruit".into(),
            kind: None,
            series: None,
            parent_id: Some(groceries.id),
        };
        assert!(matches!(
            create_category(&c, deeper),
            Err(HoldingError::Invalid(_))
        ));
        let coloured = NewCategory {
            name: "Fruit".into(),
            kind: None,
            series: Some(Series::Teal),
            parent_id: Some(food.id),
        };
        assert!(matches!(
            create_category(&c, coloured),
            Err(HoldingError::Invalid(_))
        ));
        let again = NewCategory {
            name: "Groceries".into(),
            kind: None,
            series: None,
            parent_id: Some(food.id),
        };
        assert!(matches!(
            create_category(&c, again),
            Err(HoldingError::Conflict(_))
        ));
        let bare = NewCategory {
            name: "Health".into(),
            kind: Some(FlowKind::Expense),
            series: None,
            parent_id: None,
        };
        assert!(matches!(
            create_category(&c, bare),
            Err(HoldingError::Invalid(_))
        ));

        // A new colour on the parent is the sub-category's too.
        let food = update_category(
            &c,
            food.id,
            CategoryChange {
                name: Some("Food & drink".into()),
                series: Some(Series::Coral),
                parent_id: None,
            },
        )
        .unwrap();
        assert_eq!(
            (food.name.as_str(), food.series.as_str()),
            ("Food & drink", "coral")
        );
        assert_eq!(category(&c, groceries.id).unwrap().unwrap().series, "coral");
        let recoloured = CategoryChange {
            series: Some(Series::Teal),
            ..Default::default()
        };
        assert!(matches!(
            update_category(&c, groceries.id, recoloured),
            Err(HoldingError::Invalid(_))
        ));

        // A sub-category moves under another parent and takes its colour.
        let home = top(&c, "Home");
        let moved = update_category(
            &c,
            groceries.id,
            CategoryChange {
                parent_id: Some(home.id),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(
            (moved.parent_id, moved.series.as_str()),
            (Some(home.id), "saffron")
        );
        let promoted = CategoryChange {
            parent_id: Some(food.id),
            ..Default::default()
        };
        assert!(matches!(
            update_category(&c, home.id, promoted),
            Err(HoldingError::Invalid(_))
        ));
    }

    #[test]
    fn deleting_a_sub_category_moves_its_transactions_up() {
        let c = db();
        let (bank, _) = setup(&c);
        let product = create_product(&c, new_product(bank.id), 1).unwrap();
        let food = top(&c, "Food");
        let groceries = sub(&c, "Groceries", food.id);
        c.execute(
            "INSERT INTO transactions (product_id, date, amount, description, kind, category_id, created_at)
             VALUES (?1, '2026-11-03', '-42.10', 'Pingo Doce', 'expense', ?2, 1)",
            params![product.id, groceries.id],
        )
        .unwrap();

        assert!(matches!(
            delete_category(&c, food.id),
            Err(HoldingError::Conflict(_))
        ));
        delete_category(&c, groceries.id).unwrap();
        let cat: Option<i64> = c
            .query_row("SELECT category_id FROM transactions", [], |r| r.get(0))
            .unwrap();
        assert_eq!(cat, Some(food.id));

        delete_category(&c, food.id).unwrap();
        let cat: Option<i64> = c
            .query_row("SELECT category_id FROM transactions", [], |r| r.get(0))
            .unwrap();
        assert_eq!(cat, None);
        assert!(matches!(
            delete_category(&c, food.id),
            Err(HoldingError::NotFound)
        ));
    }

    #[test]
    fn a_transaction_takes_a_category_of_its_own_kind() {
        let c = db();
        let (bank, _) = setup(&c);
        let product = create_product(&c, new_product(bank.id), 1).unwrap();
        let food = top(&c, "Food");
        let groceries = sub(&c, "Groceries", food.id);
        let salary = create_category(
            &c,
            NewCategory {
                name: "Salary".into(),
                kind: Some(FlowKind::Income),
                series: Some(Series::Saffron),
                parent_id: None,
            },
        )
        .unwrap();
        c.execute(
            "INSERT INTO transactions (product_id, date, amount, description, kind, created_at)
             VALUES (?1, '2026-11-03', '-42.10', 'Pingo Doce', 'expense', 1),
                    (?1, '2026-11-04', '-500', 'To savings', 'transfer', 1)",
            params![product.id],
        )
        .unwrap();
        let to = |id| TransactionChange {
            category_id: Some(id),
            ..Default::default()
        };

        let t = update_transaction(&c, 1, to(Some(groceries.id))).unwrap();
        assert_eq!(t.category_id, Some(groceries.id));
        assert_eq!(
            transaction(&c, 1).unwrap().unwrap().category_id,
            Some(groceries.id)
        );
        // Income categories don't fit spending; transfers take none.
        assert!(matches!(
            update_transaction(&c, 1, to(Some(salary.id))),
            Err(HoldingError::Invalid(_))
        ));
        assert!(matches!(
            update_transaction(&c, 2, to(Some(food.id))),
            Err(HoldingError::Invalid(_))
        ));
        assert!(matches!(
            update_transaction(&c, 1, to(Some(999))),
            Err(HoldingError::NotFound)
        ));
        assert!(matches!(
            update_transaction(&c, 9, to(None)),
            Err(HoldingError::NotFound)
        ));
        // Left out, it stays; null clears it.
        let same = update_transaction(&c, 1, TransactionChange::default()).unwrap();
        assert_eq!(same.category_id, Some(groceries.id));
        assert_eq!(
            update_transaction(&c, 1, to(None)).unwrap().category_id,
            None
        );
        // A transfer may be cleared, as it has nothing to clear.
        assert_eq!(
            update_transaction(&c, 2, to(None)).unwrap().category_id,
            None
        );
    }

    #[test]
    fn a_transaction_is_made_edited_and_deleted() {
        let c = db();
        let (bank, _) = setup(&c);
        let current = create_product(&c, new_product(bank.id), 1).unwrap();
        let mut usd = new_product(bank.id);
        usd.name = "Dollar account".into();
        usd.currency = Some("USD".into());
        let usd = create_product(&c, usd, 1).unwrap();
        let food = top(&c, "Food");
        let new = |amount: &str, kind: &str, category_id| NewTransaction {
            product_id: current.id,
            date: "2026-11-03".into(),
            amount: amount.into(),
            description: " Pingo Doce ".into(),
            kind: kind.into(),
            counterparty: None,
            category_id,
            quantity: None,
        };

        let t = create_transaction(&c, new("-42.10", "expense", Some(food.id)), 7).unwrap();
        assert_eq!(
            (t.description.as_str(), t.amount.as_str(), t.category_id),
            ("Pingo Doce", "-42.1", Some(food.id))
        );
        // A category of another kind, a zero amount, an unknown kind or product: refused.
        for bad in [
            new("-1", "transfer", Some(food.id)),
            new("0", "expense", None),
            new("-1", "spending", None),
            NewTransaction {
                product_id: 99,
                ..new("-1", "expense", None)
            },
            NewTransaction {
                description: "  ".into(),
                ..new("-1", "expense", None)
            },
        ] {
            assert!(matches!(
                create_transaction(&c, bad, 7),
                Err(HoldingError::Invalid(_))
            ));
        }

        // Every field at once; the same number keeps its stored text.
        // As an import writes it: "-42.10".
        c.execute(
            "UPDATE transactions SET amount = '-42.10', fx_rate = '1.08' WHERE id = ?1",
            [t.id],
        )
        .unwrap();
        let edited = update_transaction(
            &c,
            t.id,
            TransactionChange {
                date: Some("2026-11-05".into()),
                amount: Some("-42.1".into()),
                description: Some("Continente".into()),
                counterparty: Some("Continente Hipermercados".into()),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(edited.amount, "-42.10");
        assert_eq!(edited.date, "2026-11-05");
        assert_eq!(edited.counterparty, "Continente Hipermercados");
        assert_eq!(edited.fx_rate.as_deref(), Some("1.08"));
        assert_eq!(transaction(&c, t.id).unwrap().unwrap(), edited);

        // Made a transfer, its category goes: it no longer fits.
        let moved = update_transaction(
            &c,
            t.id,
            TransactionChange {
                kind: Some("transfer".into()),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!((moved.kind.as_str(), moved.category_id), ("transfer", None));
        // Named with the kind, a category that doesn't fit is refused.
        assert!(matches!(
            update_transaction(
                &c,
                t.id,
                TransactionChange {
                    kind: Some("income".into()),
                    category_id: Some(Some(food.id)),
                    ..Default::default()
                },
            ),
            Err(HoldingError::Invalid(_))
        ));
        // Back to spending, with a category, in one go.
        let back = update_transaction(
            &c,
            t.id,
            TransactionChange {
                kind: Some("expense".into()),
                category_id: Some(Some(food.id)),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(back.category_id, Some(food.id));
        // To an account in another currency: the rate was for the old one.
        let abroad = update_transaction(
            &c,
            t.id,
            TransactionChange {
                product_id: Some(usd.id),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!((abroad.product_id, abroad.fx_rate), (usd.id, None));
        assert!(matches!(
            update_transaction(
                &c,
                t.id,
                TransactionChange {
                    amount: Some("0.00".into()),
                    ..Default::default()
                },
            ),
            Err(HoldingError::Invalid(_))
        ));

        // A trade turned into something else loses its units, unless they're sent.
        let units = create_transaction(
            &c,
            NewTransaction {
                quantity: Some("3".into()),
                ..new("-300", "trade", None)
            },
            7,
        )
        .unwrap();
        let changed = update_transaction(
            &c,
            units.id,
            TransactionChange {
                kind: Some("transfer".into()),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(changed.quantity, None);
        // An imported description these checks would refuse stays editable, untouched.
        c.execute(
            "UPDATE transactions SET description = 'Line one\nline two' WHERE id = ?1",
            [units.id],
        )
        .unwrap();
        let kept = update_transaction(
            &c,
            units.id,
            TransactionChange {
                description: Some("Line one\nline two".into()),
                date: Some("2026-11-06".into()),
                ..Default::default()
            },
        )
        .unwrap();
        assert_eq!(kept.description, "Line one\nline two");
        // A missing category on a new one is a bad body, as a missing product is.
        assert!(matches!(
            create_transaction(&c, new("-1", "expense", Some(999)), 7),
            Err(HoldingError::Invalid(_))
        ));

        delete_transaction(&c, t.id).unwrap();
        assert!(transaction(&c, t.id).unwrap().is_none());
        assert!(matches!(
            delete_transaction(&c, t.id),
            Err(HoldingError::NotFound)
        ));
    }
}
