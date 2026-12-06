//! Import a Strata-V2 encrypted backup into the finance vault.
//!
//! File format (Strata's `BackupManager.kt`):
//! `"STRATA1" | salt (16) | iv (12) | AES-256-GCM(JSON) with the 16-byte tag
//! appended`, key = PBKDF2-HMAC-SHA256(passphrase as UTF-8, salt, 310 000, 32).
//!
//! The JSON is kotlinx.serialization output of `BackupPayload`, which omits
//! fields equal to their default, so every field with a default in Strata is
//! optional here. Chats and the OpenRouter key are not in a backup.
//!
//! Mapping to Nuo's model: sources become institutions, spending categories
//! become top-level categories, imports become records (their chat link is
//! dropped, since chats don't come across), and Strata colour keys are mapped
//! onto the app's palette (`sky` → teal; `graphite` or anything unknown → the
//! next hue not yet used in that group). Ids are kept.

use std::collections::HashSet;
use std::str::FromStr;

use aes_gcm::{Aes256Gcm, KeyInit, aead::Aead};
use chrono::NaiveDate;
use rusqlite::{Connection, params};
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use zeroize::Zeroizing;

use super::model::{FlowKind, InstitutionType, RecordRevert, Series, SnapshotRow, TxKind};
use super::schema::LEDGER_TABLES;
use crate::vault::VaultError;

pub const MAGIC: &[u8] = b"STRATA1";
const SALT_LEN: usize = 16;
const IV_LEN: usize = 12;
const TAG_LEN: usize = 16;
const ITERATIONS: u32 = 310_000;
const SUPPORTED_VERSION: u32 = 1;

#[derive(Debug, thiserror::Error)]
pub enum ImportError {
    #[error("not a Strata backup")]
    NotABackup,
    #[error("wrong passphrase")]
    WrongPassphrase,
    #[error("unsupported backup version {0}")]
    UnsupportedVersion(u32),
    /// The detail names the table, row and field, never amounts.
    #[error("invalid backup: {0}")]
    Invalid(String),
    #[error("the finance vault already has data")]
    NotEmpty,
    #[error(transparent)]
    Vault(#[from] VaultError),
}

impl From<rusqlite::Error> for ImportError {
    fn from(e: rusqlite::Error) -> Self {
        match e {
            // The ledger's own rules (unique names, sub-category kinds, ...)
            // caught something parse didn't. SQLite's message names the
            // table and column or the rule, never the values.
            rusqlite::Error::SqliteFailure(f, msg)
                if f.code == rusqlite::ErrorCode::ConstraintViolation =>
            {
                let msg = msg.unwrap_or_else(|| "a ledger rule was broken".into());
                ImportError::Invalid(if msg.contains("categories_name") {
                    "two categories with the same name and parent".into()
                } else {
                    msg
                })
            }
            e => ImportError::Vault(VaultError::Db(e)),
        }
    }
}

/// Decrypt a backup file. The plaintext is wiped when dropped.
pub fn decrypt(file: &[u8], passphrase: &str) -> Result<Zeroizing<Vec<u8>>, ImportError> {
    let header = MAGIC.len() + SALT_LEN + IV_LEN;
    if file.len() < header + TAG_LEN || !file.starts_with(MAGIC) {
        return Err(ImportError::NotABackup);
    }
    let salt = &file[MAGIC.len()..MAGIC.len() + SALT_LEN];
    let iv = &file[MAGIC.len() + SALT_LEN..header];

    let mut key = Zeroizing::new([0u8; 32]);
    pbkdf2::pbkdf2_hmac::<Sha256>(passphrase.as_bytes(), salt, ITERATIONS, key.as_mut());
    let cipher = Aes256Gcm::new_from_slice(key.as_ref()).expect("32-byte key");
    let nonce = iv.try_into().expect("12-byte nonce");
    cipher
        .decrypt(nonce, &file[header..])
        .map(Zeroizing::new)
        .map_err(|_| ImportError::WrongPassphrase)
}

// ---- Strata's JSON, as kotlinx.serialization writes it ----

fn default_version() -> u32 {
    1
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Payload {
    #[serde(default = "default_version")]
    version: u32,
    created_at: i64,
    #[serde(default)]
    sources: Vec<Source>,
    #[serde(default)]
    asset_classes: Vec<AssetClass>,
    #[serde(default)]
    spending_categories: Vec<SpendingCategory>,
    #[serde(default)]
    products: Vec<Product>,
    #[serde(default)]
    snapshots: Vec<Snapshot>,
    #[serde(default)]
    transactions: Vec<Transaction>,
    #[serde(default)]
    imports: Vec<Import>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Source {
    #[serde(default)]
    id: i64,
    name: String,
    #[serde(rename = "type")]
    kind: String,
    #[serde(default)]
    notes: String,
    created_at: Option<i64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AssetClass {
    #[serde(default)]
    id: i64,
    name: String,
    color_key: String,
    #[serde(default)]
    is_liability: bool,
    #[serde(default)]
    sort_order: i64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SpendingCategory {
    #[serde(default)]
    id: i64,
    name: String,
    kind: String,
    color_key: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Product {
    #[serde(default)]
    id: i64,
    source_id: i64,
    asset_class_id: i64,
    name: String,
    currency: String,
    #[serde(default)]
    identifier: String,
    #[serde(default)]
    archived: bool,
    import_id: Option<i64>,
    created_at: Option<i64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Snapshot {
    #[serde(default)]
    id: i64,
    product_id: i64,
    date: String,
    value: String,
    quantity: Option<String>,
    unit_price: Option<String>,
    #[serde(default)]
    note: String,
    import_id: Option<i64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Transaction {
    #[serde(default)]
    id: i64,
    product_id: i64,
    date: String,
    amount: String,
    description: String,
    #[serde(default)]
    counterparty: String,
    kind: String,
    spending_category_id: Option<i64>,
    transfer_group: Option<String>,
    quantity: Option<String>,
    fx_rate: Option<String>,
    import_id: Option<i64>,
    created_at: Option<i64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Import {
    #[serde(default)]
    id: i64,
    #[serde(default)]
    file_names: String,
    #[serde(default)]
    summary: String,
    created_at: Option<i64>,
    undone_at: Option<i64>,
    revert_json: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ImportRevert {
    #[serde(default)]
    edited_snapshots: Vec<Snapshot>,
    #[serde(default)]
    deleted_snapshots: Vec<Snapshot>,
}

// ---- Validated rows in Nuo's model ----

/// A backup checked and converted to Nuo's model, ready to write.
pub struct Ledger {
    institutions: Vec<(i64, String, InstitutionType, String, i64)>,
    asset_classes: Vec<(i64, String, Series, bool, i64)>,
    categories: Vec<(i64, String, FlowKind, Series)>,
    records: Vec<RecordRow>,
    products: Vec<ProductRow>,
    snapshots: Vec<SnapshotRow>,
    transactions: Vec<TxRow>,
    recolored: Vec<Recolor>,
}

/// id, at, summary, source, reverted_at, revert_json
type RecordRow = (i64, i64, String, String, Option<i64>, Option<String>);

struct ProductRow {
    id: i64,
    institution_id: i64,
    asset_class_id: i64,
    name: String,
    currency: String,
    identifier: String,
    archived: bool,
    record_id: Option<i64>,
    created_at: i64,
}

struct TxRow {
    id: i64,
    product_id: i64,
    date: String,
    amount: String,
    description: String,
    counterparty: String,
    kind: TxKind,
    category_id: Option<i64>,
    transfer_group: Option<String>,
    quantity: Option<String>,
    fx_rate: Option<String>,
    record_id: Option<i64>,
    created_at: i64,
}

/// A colour that had no equal in the app's palette.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Recolor {
    pub table: &'static str,
    pub name: String,
    pub from: String,
    pub to: Series,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct ImportSummary {
    pub backup_created_at: i64,
    pub institutions: usize,
    pub asset_classes: usize,
    pub categories: usize,
    pub products: usize,
    pub snapshots: usize,
    pub transactions: usize,
    pub records: usize,
    pub recolored: Vec<Recolor>,
    /// Whether existing ledger data was replaced.
    pub replaced: bool,
}

/// Parse and validate decrypted backup JSON.
pub fn parse(json: &[u8]) -> Result<(i64, Ledger), ImportError> {
    let p: Payload = serde_json::from_slice(json)
        .map_err(|e| ImportError::Invalid(format!("not valid backup JSON ({e})")))?;
    if p.version != SUPPORTED_VERSION {
        return Err(ImportError::UnsupportedVersion(p.version));
    }
    let fallback_time = p.created_at;
    let bad = |what: String| ImportError::Invalid(what);

    let mut institutions = Vec::new();
    for (i, s) in p.sources.iter().enumerate() {
        let kind = InstitutionType::parse(&s.kind)
            .ok_or_else(|| bad(format!("sources[{i}]: unknown type {:?}", s.kind)))?;
        institutions.push((
            s.id,
            s.name.clone(),
            kind,
            s.notes.clone(),
            s.created_at.unwrap_or(fallback_time),
        ));
    }

    let mut recolored = Vec::new();
    let classes: Vec<(&str, &str)> = p
        .asset_classes
        .iter()
        .map(|a| (a.name.as_str(), a.color_key.as_str()))
        .collect();
    let class_colors = map_colors("asset_classes", &classes, &mut recolored);
    let asset_classes = p
        .asset_classes
        .iter()
        .zip(class_colors)
        .map(|(a, series)| (a.id, a.name.clone(), series, a.is_liability, a.sort_order))
        .collect();

    // Colours are handed out per kind, as the app's charts show them.
    let mut categories = Vec::new();
    for kind in FlowKind::ALL {
        let of_kind: Vec<(usize, &SpendingCategory)> = p
            .spending_categories
            .iter()
            .enumerate()
            .filter(|(_, c)| FlowKind::parse(&c.kind) == Some(*kind))
            .collect();
        let named: Vec<(&str, &str)> = of_kind
            .iter()
            .map(|(_, c)| (c.name.as_str(), c.color_key.as_str()))
            .collect();
        for ((_, c), series) in of_kind
            .iter()
            .zip(map_colors("categories", &named, &mut recolored))
        {
            categories.push((c.id, c.name.clone(), *kind, series));
        }
    }
    if let Some((i, c)) = p
        .spending_categories
        .iter()
        .enumerate()
        .find(|(_, c)| FlowKind::parse(&c.kind).is_none())
    {
        return Err(bad(format!(
            "spendingCategories[{i}]: unknown kind {:?}",
            c.kind
        )));
    }
    categories.sort_by_key(|c| c.0);

    let ids = |v: &[i64]| v.iter().copied().collect::<HashSet<i64>>();
    let source_ids = ids(&p.sources.iter().map(|s| s.id).collect::<Vec<_>>());
    let class_ids = ids(&p.asset_classes.iter().map(|a| a.id).collect::<Vec<_>>());
    let category_ids = ids(&p
        .spending_categories
        .iter()
        .map(|c| c.id)
        .collect::<Vec<_>>());
    let import_ids = ids(&p.imports.iter().map(|i| i.id).collect::<Vec<_>>());
    let product_ids = ids(&p.products.iter().map(|p| p.id).collect::<Vec<_>>());
    // Strata doesn't enforce import ids as foreign keys; one that points nowhere is dropped.
    let record = |id: Option<i64>| id.filter(|id| import_ids.contains(id));

    let mut records = Vec::new();
    for (i, imp) in p.imports.iter().enumerate() {
        let revert = match &imp.revert_json {
            None => None,
            Some(text) => {
                let r: ImportRevert = serde_json::from_str(text)
                    .map_err(|e| bad(format!("imports[{i}]: revertJson is not valid ({e})")))?;
                let convert =
                    |list: &[Snapshot], field: &str| -> Result<Vec<SnapshotRow>, ImportError> {
                        list.iter()
                            .enumerate()
                            .map(|(j, s)| {
                                snapshot_row(s, &format!("imports[{i}].{field}[{j}]"), &record)
                            })
                            .collect()
                    };
                let revert = RecordRevert {
                    edited_snapshots: convert(&r.edited_snapshots, "editedSnapshots")?,
                    deleted_snapshots: convert(&r.deleted_snapshots, "deletedSnapshots")?,
                };
                Some(serde_json::to_string(&revert).expect("serializable"))
            }
        };
        records.push((
            imp.id,
            imp.created_at.unwrap_or(fallback_time),
            imp.summary.clone(),
            imp.file_names.clone(),
            imp.undone_at,
            revert,
        ));
    }

    let mut products = Vec::new();
    for (i, pr) in p.products.iter().enumerate() {
        let at = format!("products[{i}] (id {})", pr.id);
        if !source_ids.contains(&pr.source_id) {
            return Err(bad(format!("{at}: unknown source {}", pr.source_id)));
        }
        if !class_ids.contains(&pr.asset_class_id) {
            return Err(bad(format!(
                "{at}: unknown asset class {}",
                pr.asset_class_id
            )));
        }
        if pr.currency.len() != 3 || !pr.currency.bytes().all(|b| b.is_ascii_uppercase()) {
            return Err(bad(format!(
                "{at}: currency {:?} is not an ISO 4217 code",
                pr.currency
            )));
        }
        products.push(ProductRow {
            id: pr.id,
            institution_id: pr.source_id,
            asset_class_id: pr.asset_class_id,
            name: pr.name.clone(),
            currency: pr.currency.clone(),
            identifier: pr.identifier.clone(),
            archived: pr.archived,
            record_id: record(pr.import_id),
            created_at: pr.created_at.unwrap_or(fallback_time),
        });
    }

    let mut snapshots = Vec::new();
    for (i, s) in p.snapshots.iter().enumerate() {
        let at = format!("snapshots[{i}] (id {})", s.id);
        if !product_ids.contains(&s.product_id) {
            return Err(bad(format!("{at}: unknown product {}", s.product_id)));
        }
        snapshots.push(snapshot_row(s, &at, &record)?);
    }

    let mut transactions = Vec::new();
    for (i, t) in p.transactions.iter().enumerate() {
        let at = format!("transactions[{i}] (id {})", t.id);
        if !product_ids.contains(&t.product_id) {
            return Err(bad(format!("{at}: unknown product {}", t.product_id)));
        }
        let kind = TxKind::parse(&t.kind)
            .ok_or_else(|| bad(format!("{at}: unknown kind {:?}", t.kind)))?;
        if let Some(c) = t.spending_category_id {
            if !category_ids.contains(&c) {
                return Err(bad(format!("{at}: unknown spending category {c}")));
            }
            if !matches!(kind, TxKind::Expense | TxKind::Income) {
                return Err(bad(format!(
                    "{at}: a {} can't have a spending category",
                    kind.as_str()
                )));
            }
        }
        transactions.push(TxRow {
            id: t.id,
            product_id: t.product_id,
            date: date(&t.date, &format!("{at}.date"))?,
            amount: decimal(&t.amount, &format!("{at}.amount"))?,
            description: t.description.clone(),
            counterparty: t.counterparty.clone(),
            kind,
            category_id: t.spending_category_id,
            transfer_group: t.transfer_group.clone(),
            quantity: opt_decimal(&t.quantity, &format!("{at}.quantity"))?,
            fx_rate: opt_decimal(&t.fx_rate, &format!("{at}.fxRate"))?,
            record_id: record(t.import_id),
            created_at: t.created_at.unwrap_or(fallback_time),
        });
    }

    Ok((
        p.created_at,
        Ledger {
            institutions,
            asset_classes,
            categories,
            records,
            products,
            snapshots,
            transactions,
            recolored,
        },
    ))
}

fn snapshot_row(
    s: &Snapshot,
    at: &str,
    record: &impl Fn(Option<i64>) -> Option<i64>,
) -> Result<SnapshotRow, ImportError> {
    Ok(SnapshotRow {
        id: s.id,
        product_id: s.product_id,
        date: date(&s.date, &format!("{at}.date"))?,
        value: decimal(&s.value, &format!("{at}.value"))?,
        quantity: opt_decimal(&s.quantity, &format!("{at}.quantity"))?,
        unit_price: opt_decimal(&s.unit_price, &format!("{at}.unitPrice"))?,
        note: s.note.clone(),
        record_id: record(s.import_id),
    })
}

fn date(text: &str, at: &str) -> Result<String, ImportError> {
    NaiveDate::parse_from_str(text, "%Y-%m-%d")
        .map(|d| d.format("%Y-%m-%d").to_string())
        .map_err(|_| ImportError::Invalid(format!("{at}: not a date")))
}

fn decimal(text: &str, at: &str) -> Result<String, ImportError> {
    Decimal::from_str(text)
        .map(|d| d.to_string())
        .map_err(|_| ImportError::Invalid(format!("{at}: not a decimal")))
}

fn opt_decimal(text: &Option<String>, at: &str) -> Result<Option<String>, ImportError> {
    text.as_deref().map(|t| decimal(t, at)).transpose()
}

/// Map Strata colour keys onto the app's palette within one group (asset
/// classes, or the categories of one kind). Keys the palette shares keep
/// their hue; `sky` becomes teal, its nearest hue; anything else takes the
/// next hue not yet used in the group, in the palette's order.
fn map_colors(
    table: &'static str,
    items: &[(&str, &str)],
    recolored: &mut Vec<Recolor>,
) -> Vec<Series> {
    let direct: Vec<Option<Series>> = items.iter().map(|(_, key)| Series::parse(key)).collect();
    let mut used: HashSet<Series> = direct.iter().flatten().copied().collect();
    items
        .iter()
        .zip(direct)
        .map(|((name, key), direct)| {
            direct.unwrap_or_else(|| {
                let wanted = (key.eq_ignore_ascii_case("sky") && !used.contains(&Series::Teal))
                    .then_some(Series::Teal);
                let to = wanted
                    .or_else(|| Series::ALL.iter().copied().find(|s| !used.contains(s)))
                    .unwrap_or(Series::Teal);
                used.insert(to);
                recolored.push(Recolor {
                    table,
                    name: name.to_string(),
                    from: key.to_string(),
                    to,
                });
                to
            })
        })
        .collect()
}

/// Write a parsed backup into the finance vault in one transaction.
/// Without `replace`, refuses if the ledger already has data.
pub fn write(
    conn: &Connection,
    ledger: &Ledger,
    backup_created_at: i64,
    replace: bool,
) -> Result<ImportSummary, ImportError> {
    // Immediate: take the write lock before the first read, so a write by
    // the running server can't slip in between and fail this one (in WAL
    // mode a read transaction that later writes gets BUSY at once).
    let tx = rusqlite::Transaction::new_unchecked(conn, rusqlite::TransactionBehavior::Immediate)?;

    let mut has_data = false;
    for table in LEDGER_TABLES {
        has_data |= tx.query_row(&format!("SELECT EXISTS (SELECT 1 FROM {table})"), [], |r| {
            r.get::<_, bool>(0)
        })?;
    }
    if has_data {
        if !replace {
            return Err(ImportError::NotEmpty);
        }
        // Sub-categories first: parents are ON DELETE RESTRICT.
        tx.execute_batch("DELETE FROM categories WHERE parent_id IS NOT NULL;")?;
        for table in LEDGER_TABLES.iter().rev() {
            tx.execute(&format!("DELETE FROM {table}"), [])?;
        }
    }

    {
        let mut st = tx.prepare("INSERT INTO institutions (id, name, type, notes, created_at) VALUES (?1, ?2, ?3, ?4, ?5)")?;
        for (id, name, kind, notes, at) in &ledger.institutions {
            st.execute(params![id, name, kind.as_str(), notes, at])?;
        }
        let mut st = tx.prepare("INSERT INTO asset_classes (id, name, series, is_liability, sort_order) VALUES (?1, ?2, ?3, ?4, ?5)")?;
        for (id, name, series, liability, order) in &ledger.asset_classes {
            st.execute(params![id, name, series.as_str(), liability, order])?;
        }
        let mut st = tx.prepare("INSERT INTO categories (id, name, kind, series, parent_id) VALUES (?1, ?2, ?3, ?4, NULL)")?;
        for (id, name, kind, series) in &ledger.categories {
            st.execute(params![id, name, kind.as_str(), series.as_str()])?;
        }
        let mut st = tx.prepare(
            "INSERT INTO records (id, at, summary, source, chat_id, reverted_at, revert_json) VALUES (?1, ?2, ?3, ?4, NULL, ?5, ?6)",
        )?;
        for (id, at, summary, source, reverted_at, revert) in &ledger.records {
            st.execute(params![id, at, summary, source, reverted_at, revert])?;
        }
        let mut st = tx.prepare(
            "INSERT INTO products (id, institution_id, asset_class_id, name, currency, identifier, archived, record_id, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
        )?;
        for p in &ledger.products {
            st.execute(params![
                p.id,
                p.institution_id,
                p.asset_class_id,
                p.name,
                p.currency,
                p.identifier,
                p.archived,
                p.record_id,
                p.created_at
            ])?;
        }
        let mut st = tx.prepare(
            "INSERT INTO snapshots (id, product_id, date, value, quantity, unit_price, note, record_id)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
        )?;
        for s in &ledger.snapshots {
            st.execute(params![
                s.id,
                s.product_id,
                s.date,
                s.value,
                s.quantity,
                s.unit_price,
                s.note,
                s.record_id
            ])?;
        }
        let mut st = tx.prepare(
            "INSERT INTO transactions (id, product_id, date, amount, description, counterparty, kind, category_id,
                                       transfer_group, quantity, fx_rate, record_id, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)",
        )?;
        for t in &ledger.transactions {
            st.execute(params![
                t.id,
                t.product_id,
                t.date,
                t.amount,
                t.description,
                t.counterparty,
                t.kind.as_str(),
                t.category_id,
                t.transfer_group,
                t.quantity,
                t.fx_rate,
                t.record_id,
                t.created_at
            ])?;
        }
    }
    tx.commit()?;

    Ok(ImportSummary {
        backup_created_at,
        institutions: ledger.institutions.len(),
        asset_classes: ledger.asset_classes.len(),
        categories: ledger.categories.len(),
        products: ledger.products.len(),
        snapshots: ledger.snapshots.len(),
        transactions: ledger.transactions.len(),
        records: ledger.records.len(),
        recolored: ledger.recolored.clone(),
        replaced: has_data,
    })
}

/// The whole import: decrypt, validate, write. Blocking (PBKDF2 and SQLite):
/// call from `spawn_blocking`.
pub fn import(
    conn: &Connection,
    file: &[u8],
    passphrase: &str,
    replace: bool,
) -> Result<ImportSummary, ImportError> {
    let json = decrypt(file, passphrase)?;
    let (created_at, ledger) = parse(&json)?;
    write(conn, &ledger, created_at, replace)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vault::{Domain, Vaults};

    const FIXTURE_JSON: &[u8] = include_bytes!("../../tests/fixtures/strata-backup.json");
    /// FIXTURE_JSON encrypted by the JVM, as Strata does (MakeStrataBackup.java).
    const FIXTURE_BIN: &[u8] = include_bytes!("../../tests/fixtures/strata-backup.bin");
    const PASSPHRASE: &str = "correct horse ünïcode";

    fn finance_vault() -> (tempfile::TempDir, Vaults) {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        v.unlock(Domain::Finance, &[3; 32], true).unwrap();
        (dir, v)
    }

    fn import_json(v: &Vaults, json: &[u8], replace: bool) -> Result<ImportSummary, ImportError> {
        v.with_conn_try(Domain::Finance, |c| {
            let (at, ledger) = parse(json)?;
            write(c, &ledger, at, replace)
        })
    }

    fn query<T: rusqlite::types::FromSql>(v: &Vaults, sql: &str) -> T {
        v.with_conn(Domain::Finance, |c| c.query_row(sql, [], |r| r.get(0)))
            .unwrap()
    }

    #[test]
    fn decrypts_a_backup_made_by_the_jvm() {
        assert_eq!(
            decrypt(FIXTURE_BIN, PASSPHRASE).unwrap().as_slice(),
            FIXTURE_JSON
        );
    }

    #[test]
    fn rejects_wrong_passphrase_and_other_files() {
        assert!(matches!(
            decrypt(FIXTURE_BIN, "correct horse"),
            Err(ImportError::WrongPassphrase)
        ));
        let mut tampered = FIXTURE_BIN.to_vec();
        *tampered.last_mut().unwrap() ^= 1;
        assert!(matches!(
            decrypt(&tampered, PASSPHRASE),
            Err(ImportError::WrongPassphrase)
        ));
        assert!(matches!(
            decrypt(b"SQLite format 3\0", PASSPHRASE),
            Err(ImportError::NotABackup)
        ));
        assert!(matches!(
            decrypt(&FIXTURE_BIN[..30], PASSPHRASE),
            Err(ImportError::NotABackup)
        ));
    }

    #[test]
    fn imports_everything_in_nuos_model() {
        let (_dir, v) = finance_vault();
        let s = v
            .with_conn_try(Domain::Finance, |c| {
                import(c, FIXTURE_BIN, PASSPHRASE, false)
            })
            .unwrap();
        assert_eq!(
            (
                s.institutions,
                s.asset_classes,
                s.categories,
                s.products,
                s.snapshots,
                s.transactions,
                s.records
            ),
            (2, 4, 3, 3, 3, 5, 2)
        );
        assert!(!s.replaced);

        assert_eq!(
            query::<String>(&v, "SELECT type FROM institutions WHERE id = 2"),
            "broker"
        );
        assert_eq!(
            query::<String>(&v, "SELECT notes FROM institutions WHERE id = 2"),
            "Invest account"
        );
        assert!(query::<bool>(
            &v,
            "SELECT archived FROM products WHERE id = 3"
        ));
        assert_eq!(
            query::<i64>(&v, "SELECT institution_id FROM products WHERE id = 3"),
            1
        );
        assert!(query::<bool>(
            &v,
            "SELECT is_liability FROM asset_classes WHERE id = 3"
        ));
        // Spending categories become top-level categories.
        assert_eq!(
            query::<i64>(
                &v,
                "SELECT count(*) FROM categories WHERE parent_id IS NULL"
            ),
            3
        );
        assert_eq!(
            query::<String>(&v, "SELECT kind FROM categories WHERE id = 3"),
            "income"
        );
        assert_eq!(
            query::<i64>(&v, "SELECT category_id FROM transactions WHERE id = 1"),
            1
        );
        // Exact decimals, as written.
        assert_eq!(
            query::<String>(&v, "SELECT amount FROM transactions WHERE id = 1"),
            "-54.20"
        );
        assert_eq!(
            query::<String>(&v, "SELECT amount FROM transactions WHERE id = 2"),
            "2100"
        );
        assert_eq!(
            query::<String>(&v, "SELECT quantity FROM snapshots WHERE id = 2"),
            "40.5"
        );
        assert_eq!(
            query::<String>(&v, "SELECT fx_rate FROM transactions WHERE id = 5"),
            "1"
        );
        assert_eq!(
            query::<String>(&v, "SELECT transfer_group FROM transactions WHERE id = 4"),
            "g-1"
        );
        // Imports become records; links to imports that don't exist and to chats are dropped.
        assert_eq!(
            query::<i64>(&v, "SELECT record_id FROM transactions WHERE id = 2"),
            1
        );
        assert_eq!(
            query::<Option<i64>>(&v, "SELECT record_id FROM snapshots WHERE id = 3"),
            None
        );
        assert_eq!(
            query::<Option<i64>>(&v, "SELECT chat_id FROM records WHERE id = 1"),
            None
        );
        assert_eq!(
            query::<String>(&v, "SELECT source FROM records WHERE id = 1"),
            "statement-jan.pdf"
        );
        assert_eq!(
            query::<Option<i64>>(&v, "SELECT reverted_at FROM records WHERE id = 2"),
            Some(1700000000070)
        );
        let revert: RecordRevert = serde_json::from_str(&query::<String>(
            &v,
            "SELECT revert_json FROM records WHERE id = 1",
        ))
        .unwrap();
        assert_eq!(revert.edited_snapshots[0].value, "2400.10");
        assert_eq!(revert.edited_snapshots[0].product_id, 1);
        assert!(revert.deleted_snapshots.is_empty());
    }

    #[test]
    fn maps_colours_onto_the_apps_palette() {
        let (_dir, v) = finance_vault();
        let s = import_json(&v, FIXTURE_JSON, false).unwrap();
        let color = |sql: &str| query::<String>(&v, sql);
        assert_eq!(
            color("SELECT series FROM asset_classes WHERE name = 'Cash'"),
            "teal"
        ); // sky
        assert_eq!(
            color("SELECT series FROM asset_classes WHERE name = 'ETFs'"),
            "saffron"
        );
        assert_eq!(
            color("SELECT series FROM asset_classes WHERE name = 'Other'"),
            "magenta"
        ); // graphite: next free
        assert_eq!(
            color("SELECT series FROM categories WHERE name = 'Groceries'"),
            "cobalt"
        );
        assert_eq!(
            color("SELECT series FROM categories WHERE name = 'Rent'"),
            "teal"
        ); // graphite: next free
        assert_eq!(
            color("SELECT series FROM categories WHERE name = 'Salary'"),
            "jade"
        );
        let changed: Vec<(&str, &str, Series)> = s
            .recolored
            .iter()
            .map(|r| (r.name.as_str(), r.from.as_str(), r.to))
            .collect();
        assert_eq!(
            changed,
            [
                ("Cash", "sky", Series::Teal),
                ("Other", "graphite", Series::Magenta),
                ("Rent", "graphite", Series::Teal)
            ]
        );
    }

    #[test]
    fn refuses_to_overwrite_unless_asked() {
        let (_dir, v) = finance_vault();
        import_json(&v, FIXTURE_JSON, false).unwrap();
        assert!(matches!(
            import_json(&v, FIXTURE_JSON, false),
            Err(ImportError::NotEmpty)
        ));
        // Replace also clears sub-categories, which a plain DELETE would trip over.
        v.with_conn(Domain::Finance, |c| {
            c.execute("INSERT INTO categories (id, name, kind, parent_id) VALUES (10, 'Supermarket', 'expense', 1)", [])
        })
        .unwrap();
        let s = import_json(&v, FIXTURE_JSON, true).unwrap();
        assert!(s.replaced);
        assert_eq!(query::<i64>(&v, "SELECT count(*) FROM categories"), 3);
        assert_eq!(query::<i64>(&v, "SELECT count(*) FROM transactions"), 5);
    }

    #[test]
    fn rejects_inconsistent_backups_without_writing() {
        let (_dir, v) = finance_vault();
        let base: serde_json::Value = serde_json::from_slice(FIXTURE_JSON).unwrap();
        let cases: &[(&str, usize, &str, serde_json::Value, &str)] = &[
            (
                "transactions",
                0,
                "productId",
                99.into(),
                "unknown product 99",
            ),
            (
                "transactions",
                2,
                "spendingCategoryId",
                1.into(),
                "a transfer can't have a spending category",
            ),
            (
                "snapshots",
                0,
                "date",
                "31/01/2026".into(),
                "snapshots[0] (id 1).date: not a date",
            ),
            (
                "transactions",
                0,
                "amount",
                "12,50".into(),
                "amount: not a decimal",
            ),
            (
                "products",
                0,
                "currency",
                "eur".into(),
                "not an ISO 4217 code",
            ),
            ("sources", 0, "type", "CASTLE".into(), "unknown type"),
            // Caught by the schema, not parse: still a 422 with a detail.
            (
                "spendingCategories",
                1,
                "name",
                "Groceries".into(),
                "two categories with the same name",
            ),
        ];
        for (table, i, field, value, expected) in cases {
            let mut json = base.clone();
            json[table][i][field] = value.clone();
            match import_json(&v, json.to_string().as_bytes(), false) {
                Err(ImportError::Invalid(msg)) => {
                    assert!(msg.contains(expected), "{table}.{field}: {msg}")
                }
                other => panic!("{table}.{field}: expected invalid, got {other:?}"),
            }
        }
        let mut json = base.clone();
        json["version"] = 2.into();
        assert!(matches!(
            import_json(&v, json.to_string().as_bytes(), false),
            Err(ImportError::UnsupportedVersion(2))
        ));
        assert_eq!(query::<i64>(&v, "SELECT count(*) FROM products"), 0);
    }

    #[test]
    fn schema_keeps_sub_categories_one_level_deep() {
        let (_dir, v) = finance_vault();
        import_json(&v, FIXTURE_JSON, false).unwrap();
        let run = |sql: &str| v.with_conn(Domain::Finance, |c| c.execute(sql, []).map(|_| ()));
        // A sub-category takes no colour of its own and its parent's kind.
        run("INSERT INTO categories (id, name, kind, parent_id) VALUES (10, 'Supermarket', 'expense', 1)").unwrap();
        // Two parents may each have their own "Other".
        run(
            "INSERT INTO categories (id, name, kind, parent_id) VALUES (11, 'Other', 'expense', 1)",
        )
        .unwrap();
        run(
            "INSERT INTO categories (id, name, kind, parent_id) VALUES (12, 'Other', 'expense', 2)",
        )
        .unwrap();
        assert!(run("INSERT INTO categories (id, name, kind, parent_id) VALUES (13, 'Other', 'expense', 1)").is_err());
        assert!(run("INSERT INTO categories (id, name, kind, parent_id) VALUES (14, 'Bonus', 'income', 1)").is_err());
        assert!(run("INSERT INTO categories (id, name, kind, parent_id) VALUES (15, 'Deeper', 'expense', 10)").is_err());
        assert!(run("INSERT INTO categories (id, name, kind, series, parent_id) VALUES (16, 'X', 'expense', 'lime', 1)").is_err());
        assert!(
            run("INSERT INTO categories (id, name, kind) VALUES (17, 'No colour', 'expense')")
                .is_err()
        );
        assert!(run("UPDATE categories SET parent_id = 3 WHERE id = 1").is_err());
        assert!(run("UPDATE categories SET kind = 'income' WHERE id = 1").is_err());
        // A transaction can point at a sub-category.
        run("UPDATE transactions SET category_id = 10 WHERE id = 1").unwrap();
    }
}
