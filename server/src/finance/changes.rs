//! Changes the model proposes to the ledger, and applying or reverting them.
//!
//! The model never writes SQL to change data. It sends a list of changes to
//! ledger items (create, update or delete an institution, asset class,
//! category, product, snapshot, transaction, goal or goal source), and nothing happens
//! until the user approves them:
//!
//! 1. [`parse`] checks each change on its own: known fields, the right types,
//!    exact decimals, dates, references to items created earlier in the batch.
//! 2. [`preview`] applies the batch inside a transaction that is rolled back,
//!    so the schema's own rules run against the real data. It returns the
//!    changes with each touched row as it was just before (`before`), and a
//!    readable view for the review card: names instead of ids, what changed
//!    in each update, totals.
//! 3. [`apply`], once approved, does the same for real, refusing if any row
//!    it updates or deletes no longer matches its `before`, and stores a
//!    record with every row before and after, so [`revert`] can undo it.
//!
//! One rule keeps the card honest: every row that changes is in the list.
//! Deleting an item that others still point to (a product with
//! transactions, a category in use) is refused rather than cascading.

use std::collections::{BTreeMap, HashMap};

use rusqlite::{Connection, OptionalExtension, params_from_iter, types::Value as SqlValue};
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

use crate::agent::lenient;

use super::{
    goals::decimal,
    model::{FlowKind, InstitutionType, Series, TxKind},
};

/// Most changes in one proposal: a few years of a bank statement.
pub const MAX_CHANGES: usize = 5000;
pub const MAX_SUMMARY_CHARS: usize = 200;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Op {
    Create,
    Update,
    Delete,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Entity {
    Institution,
    AssetClass,
    Category,
    Product,
    Snapshot,
    Transaction,
    Goal,
    GoalSource,
}

#[derive(Clone, Copy)]
enum Kind {
    /// One line of text, up to this many characters.
    Line(usize),
    /// Free text, up to this many characters.
    Text(usize),
    Decimal,
    Positive,
    Date,
    Currency,
    Bool,
    Int,
    Enum(fn(&str) -> bool),
    Ref(Entity),
}

struct Field {
    /// As the model writes it.
    name: &'static str,
    column: &'static str,
    kind: Kind,
    required: bool,
    /// Can be null (or cleared with null).
    nullable: bool,
}

const fn f(name: &'static str, column: &'static str, kind: Kind, required: bool) -> Field {
    Field {
        name,
        column,
        kind,
        required,
        nullable: false,
    }
}

const fn opt(name: &'static str, column: &'static str, kind: Kind) -> Field {
    Field {
        name,
        column,
        kind,
        required: false,
        nullable: true,
    }
}

fn institution_type(s: &str) -> bool {
    InstitutionType::ALL.iter().any(|t| t.as_str() == s)
}
fn series(s: &str) -> bool {
    Series::ALL.iter().any(|t| t.as_str() == s)
}
fn flow_kind(s: &str) -> bool {
    FlowKind::ALL.iter().any(|t| t.as_str() == s)
}
fn tx_kind(s: &str) -> bool {
    TxKind::ALL.iter().any(|t| t.as_str() == s)
}

const NAME: Kind = Kind::Line(100);

const INSTITUTION: &[Field] = &[
    f("name", "name", NAME, true),
    f("type", "type", Kind::Enum(institution_type), true),
    f("notes", "notes", Kind::Text(2000), false),
];
const ASSET_CLASS: &[Field] = &[
    f("name", "name", NAME, true),
    f("series", "series", Kind::Enum(series), true),
    f("is_liability", "is_liability", Kind::Bool, false),
    f("sort_order", "sort_order", Kind::Int, false),
];
const CATEGORY: &[Field] = &[
    f("name", "name", NAME, true),
    f("kind", "kind", Kind::Enum(flow_kind), true),
    opt("series", "series", Kind::Enum(series)),
    opt("parent", "parent_id", Kind::Ref(Entity::Category)),
];
const PRODUCT: &[Field] = &[
    f(
        "institution",
        "institution_id",
        Kind::Ref(Entity::Institution),
        true,
    ),
    f(
        "asset_class",
        "asset_class_id",
        Kind::Ref(Entity::AssetClass),
        true,
    ),
    f("name", "name", NAME, true),
    f("currency", "currency", Kind::Currency, true),
    f("identifier", "identifier", Kind::Line(100), false),
    f("archived", "archived", Kind::Bool, false),
];
const SNAPSHOT: &[Field] = &[
    f("product", "product_id", Kind::Ref(Entity::Product), true),
    f("date", "date", Kind::Date, true),
    f("value", "value", Kind::Decimal, true),
    opt("quantity", "quantity", Kind::Decimal),
    opt("unit_price", "unit_price", Kind::Decimal),
    f("note", "note", Kind::Text(500), false),
];
const TRANSACTION: &[Field] = &[
    f("product", "product_id", Kind::Ref(Entity::Product), true),
    f("date", "date", Kind::Date, true),
    f("amount", "amount", Kind::Decimal, true),
    f("description", "description", Kind::Line(300), true),
    f("counterparty", "counterparty", Kind::Line(200), false),
    f("kind", "kind", Kind::Enum(tx_kind), true),
    opt("category", "category_id", Kind::Ref(Entity::Category)),
    opt("transfer_group", "transfer_group", Kind::Line(100)),
    opt("quantity", "quantity", Kind::Decimal),
    opt("fx_rate", "fx_rate", Kind::Positive),
];
const GOAL: &[Field] = &[
    f("name", "name", NAME, true),
    f("target", "target", Kind::Positive, true),
    f("currency", "currency", Kind::Currency, false),
    f("series", "series", Kind::Enum(series), true),
];
const GOAL_SOURCE: &[Field] = &[
    f("goal", "goal_id", Kind::Ref(Entity::Goal), true),
    f("product", "product_id", Kind::Ref(Entity::Product), true),
    f("amount", "amount", Kind::Positive, true),
    opt("units", "units", Kind::Positive),
];

impl Entity {
    pub const ALL: [Entity; 8] = [
        Entity::Institution,
        Entity::AssetClass,
        Entity::Category,
        Entity::Product,
        Entity::Snapshot,
        Entity::Transaction,
        Entity::Goal,
        Entity::GoalSource,
    ];

    pub fn as_str(self) -> &'static str {
        match self {
            Entity::Institution => "institution",
            Entity::AssetClass => "asset_class",
            Entity::Category => "category",
            Entity::Product => "product",
            Entity::Snapshot => "snapshot",
            Entity::Transaction => "transaction",
            Entity::Goal => "goal",
            Entity::GoalSource => "goal_source",
        }
    }

    /// The entity a name means, in any case, singular or plural.
    pub fn named(name: &str) -> Option<Entity> {
        let k = key(name);
        let singular = k
            .strip_suffix("ies")
            .map(|s| format!("{s}y"))
            .or_else(|| k.strip_suffix("ses").map(|s| format!("{s}s")))
            .or_else(|| k.strip_suffix('s').map(str::to_owned));
        Entity::ALL.into_iter().find(|e| {
            let n = e.as_str();
            let plain = n.replace('_', "");
            n == k
                || Some(n) == singular.as_deref()
                || plain == k
                || Some(plain.as_str()) == singular.as_deref()
        })
    }

    /// The fields the model can set, as it writes them.
    pub fn field_names(self) -> Vec<&'static str> {
        self.fields().iter().map(|f| f.name).collect()
    }

    fn table(self) -> &'static str {
        match self {
            Entity::Institution => "institutions",
            Entity::AssetClass => "asset_classes",
            Entity::Category => "categories",
            Entity::Product => "products",
            Entity::Snapshot => "snapshots",
            Entity::Transaction => "transactions",
            Entity::Goal => "goals",
            Entity::GoalSource => "goal_sources",
        }
    }

    fn fields(self) -> &'static [Field] {
        match self {
            Entity::Institution => INSTITUTION,
            Entity::AssetClass => ASSET_CLASS,
            Entity::Category => CATEGORY,
            Entity::Product => PRODUCT,
            Entity::Snapshot => SNAPSHOT,
            Entity::Transaction => TRANSACTION,
            Entity::Goal => GOAL,
            Entity::GoalSource => GOAL_SOURCE,
        }
    }

    fn has_created_at(self) -> bool {
        matches!(
            self,
            Entity::Institution | Entity::Product | Entity::Transaction | Entity::Goal
        )
    }

    fn has_record_id(self) -> bool {
        matches!(
            self,
            Entity::Product | Entity::Snapshot | Entity::Transaction
        )
    }

    /// Rows that point at this one: (table, column, what they are).
    fn dependents(self) -> &'static [(&'static str, &'static str, &'static str)] {
        match self {
            Entity::Institution => &[("products", "institution_id", "products")],
            Entity::AssetClass => &[("products", "asset_class_id", "products")],
            Entity::Category => &[
                ("categories", "parent_id", "sub-categories"),
                ("transactions", "category_id", "transactions"),
            ],
            Entity::Product => &[
                ("transactions", "product_id", "transactions"),
                ("snapshots", "product_id", "snapshots"),
                ("goal_sources", "product_id", "goal sources"),
            ],
            Entity::Goal => &[("goal_sources", "goal_id", "goal sources")],
            Entity::Snapshot | Entity::Transaction | Entity::GoalSource => &[],
        }
    }

    /// The row as a person reads it: names instead of ids. `?1` is the id.
    fn display_sql(self) -> &'static str {
        match self {
            Entity::Institution => "SELECT id, name, type, notes FROM institutions WHERE id = ?1",
            Entity::AssetClass => {
                "SELECT id, name, series, is_liability FROM asset_classes WHERE id = ?1"
            }
            Entity::Category => {
                "SELECT id, name, kind, series, parent_name AS parent, full_name
                 FROM v_categories WHERE id = ?1"
            }
            Entity::Product => {
                "SELECT id, name, institution, asset_class, is_liability, currency, identifier, archived
                 FROM v_products WHERE id = ?1"
            }
            Entity::Snapshot => {
                "SELECT s.id, p.name AS product, p.institution, p.currency, s.date, s.value,
                        s.quantity, s.unit_price, s.note
                 FROM snapshots s JOIN v_products p ON p.id = s.product_id WHERE s.id = ?1"
            }
            Entity::Transaction => {
                "SELECT id, date, amount, currency, description, counterparty, kind, product,
                        institution, category, parent_category, transfer_group, quantity, fx_rate
                 FROM v_transactions WHERE id = ?1"
            }
            Entity::Goal => "SELECT id, name, target, currency, series FROM goals WHERE id = ?1",
            Entity::GoalSource => {
                "SELECT id, goal, goal_currency, product, institution, currency, amount, units,
                        current_amount
                 FROM v_goal_sources WHERE id = ?1"
            }
        }
    }
}

/// One change as the model writes it.
#[derive(Debug)]
pub struct ChangeInput {
    pub op: Op,
    pub entity: Entity,
    /// The existing row, for update and delete.
    pub id: Option<i64>,
    /// A name for a row this batch creates, so later changes can point at it.
    pub reference: Option<String>,
    pub fields: Map<String, Value>,
}

impl<'de> Deserialize<'de> for ChangeInput {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        ChangeInput::read(Value::deserialize(d)?).map_err(serde::de::Error::custom)
    }
}

/// Lower case, `_` for spaces and dashes: how keys and names are compared.
fn key(s: &str) -> String {
    s.trim().to_ascii_lowercase().replace([' ', '-'], "_")
}

impl ChangeInput {
    /// The list of changes, read generously: a JSON string holding it, an
    /// object holding it under `changes`, or one change on its own.
    pub fn list(raw: Value) -> Result<Vec<ChangeInput>, String> {
        let raw = match raw {
            Value::String(s) => serde_json::from_str(s.trim()).map_err(|e| {
                if s.trim().ends_with(".json") {
                    format!("changes: {s:?} looks like a file name; pass it as file instead")
                } else {
                    format!("changes: not a JSON list of changes ({e})")
                }
            })?,
            v => v,
        };
        let items = match raw {
            Value::Array(items) => items,
            Value::Object(mut m) if m.contains_key("changes") => {
                return Self::list(m.remove("changes").unwrap_or_default());
            }
            v @ Value::Object(_) => vec![v],
            Value::Null => vec![],
            v => return Err(format!("changes: expected a list of changes, not {v}")),
        };
        items
            .into_iter()
            .enumerate()
            .map(|(i, v)| Self::read(v).map_err(|e| format!("change {}: {e}", i + 1)))
            .collect()
    }

    /// One change, read generously: names in any case, `op` and `entity`
    /// under a few common names and spellings ("add", "Transactions"), the
    /// id as text, and the item's fields beside `op` instead of inside
    /// `fields`.
    pub fn read(v: Value) -> Result<ChangeInput, String> {
        const SHAPE: &str =
            r#"each change is an object: {"op", "entity", "id" or "ref", "fields": {...}}"#;
        let v = match v {
            Value::String(s) => serde_json::from_str(s.trim()).map_err(|_| SHAPE.to_string())?,
            v => v,
        };
        let Value::Object(m) = v else {
            return Err(SHAPE.into());
        };
        let mut m: Map<String, Value> = m.into_iter().map(|(k, v)| (key(&k), v)).collect();
        // Every spelling is taken out (so none is left to look like a
        // field); the first one given counts.
        let mut take = |names: &[&str]| {
            names
                .iter()
                .filter_map(|n| m.remove(*n))
                .collect::<Vec<_>>()
                .into_iter()
                .next()
        };

        let op = take(&["op", "operation", "action"])
            .ok_or("op is missing: create, update or delete")?;
        let op = match lenient::text_of(&op).map(|s| key(&s)).as_deref() {
            Some("create" | "add" | "insert" | "new") => Op::Create,
            Some("update" | "edit" | "modify" | "change" | "set") => Op::Update,
            Some("delete") => Op::Delete,
            _ => return Err(format!("op {op}: must be create, update or delete")),
        };
        let entity = take(&["entity", "table"]).ok_or_else(|| {
            format!(
                "entity is missing: one of {}",
                Entity::ALL.map(Entity::as_str).join(", ")
            )
        })?;
        let entity = lenient::text_of(&entity)
            .and_then(|s| Entity::named(&s))
            .ok_or_else(|| {
                format!(
                    "entity {entity}: must be one of {}",
                    Entity::ALL.map(Entity::as_str).join(", ")
                )
            })?;
        let id = match take(&["id"]) {
            None | Some(Value::Null) => None,
            Some(v) => Some(lenient::int_of(&v).ok_or(format!("id {v}: must be a whole number"))?),
        };
        // Text only, and never a number: a field's number is an id.
        let reference = match take(&["ref", "reference"]) {
            None | Some(Value::Null) => None,
            Some(Value::String(r)) if lenient::int_of(&Value::String(r.clone())).is_none() => {
                Some(r)
            }
            Some(v) => {
                return Err(format!(
                    "ref {v}: must be a name, not a number (numbers are ids), such as \"new_account\""
                ));
            }
        };
        let written = match take(&["fields", "values"]) {
            None | Some(Value::Null) => Map::new(),
            Some(Value::Object(f)) => f,
            Some(Value::String(s)) => match serde_json::from_str(s.trim()) {
                Ok(Value::Object(f)) => f,
                _ => return Err("fields must be an object of field: value".into()),
            },
            Some(_) => return Err("fields must be an object of field: value".into()),
        };
        // Fields written beside op and entity count as fields; a field
        // written both ways must say the same thing.
        let mut fields: Map<String, Value> = Map::new();
        for (k, v) in fields_in(written)?.into_iter().chain(m) {
            match fields.get(&k) {
                Some(old) if *old != v => {
                    return Err(format!("{k} is given twice, as {old} and {v}"));
                }
                _ => {
                    fields.insert(k, v);
                }
            }
        }
        // The row's id written among the fields of an update or delete.
        let id = match (id, op) {
            (None, Op::Update | Op::Delete) => match fields.remove("id") {
                Some(v) => {
                    Some(lenient::int_of(&v).ok_or(format!("id {v}: must be a whole number"))?)
                }
                None => None,
            },
            (id, _) => id,
        };
        Ok(ChangeInput {
            op,
            entity,
            id,
            reference,
            fields,
        })
    }
}

/// A change's `fields` with their keys as compared, refusing two keys that
/// mean one field but say different things.
fn fields_in(fields: Map<String, Value>) -> Result<Map<String, Value>, String> {
    let mut out = Map::new();
    for (k, v) in fields {
        let k = key(&k);
        match out.get(&k) {
            Some(old) if *old != v => return Err(format!("{k} is given twice, as {old} and {v}")),
            _ => {
                out.insert(k, v);
            }
        }
    }
    Ok(out)
}

/// A checked change, as stored with its proposal and applied on approval.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Change {
    pub op: Op,
    pub entity: Entity,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<i64>,
    #[serde(default, rename = "ref", skip_serializing_if = "Option::is_none")]
    pub reference: Option<String>,
    /// Column → value. A reference to a row created earlier in the batch is
    /// `{"ref": name}`.
    #[serde(default)]
    pub values: BTreeMap<String, Value>,
    /// The whole row just before this change, as the preview found it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub before: Option<Map<String, Value>>,
    /// The existing rows it points to (column → row), as the preview found
    /// them: approval refuses if one changed, as its id may now be another's.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub targets: BTreeMap<String, Map<String, Value>>,
}

/// A row as a record keeps it: before and after one change (None: absent).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct RowChange {
    pub table: String,
    pub id: i64,
    pub before: Option<Map<String, Value>>,
    pub after: Option<Map<String, Value>>,
}

/// `records.revert_json` for a record made from a proposal.
#[derive(Debug, Default, Serialize, Deserialize)]
pub struct ChangesRevert {
    pub changes: Vec<RowChange>,
}

#[derive(Debug, thiserror::Error)]
pub enum ApplyError {
    /// The batch is wrong as it stands; the message says how.
    #[error("{0}")]
    Invalid(String),
    /// A row changed since the preview.
    #[error("{0}")]
    Stale(String),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

/// Check each change on its own. Errors name the change (counted from 1)
/// and the field, so the model can fix them.
pub fn parse(input: Vec<ChangeInput>) -> Result<Vec<Change>, String> {
    if input.is_empty() {
        return Err("no changes".into());
    }
    if input.len() > MAX_CHANGES {
        return Err(format!("more than {MAX_CHANGES} changes; split them"));
    }
    let mut refs: HashMap<String, Entity> = HashMap::new();
    let mut out = Vec::with_capacity(input.len());
    for (i, c) in input.into_iter().enumerate() {
        let at = |msg: String| {
            format!(
                "change {} ({} {}): {msg}",
                i + 1,
                op_name(c.op),
                c.entity.as_str()
            )
        };
        match (c.op, c.id, &c.reference) {
            (Op::Create, Some(_), _) => {
                return Err(at("a new row has no id; use ref to name it".into()));
            }
            (Op::Update | Op::Delete, None, _) => return Err(at("needs the row's id".into())),
            (Op::Update | Op::Delete, _, Some(_)) => {
                return Err(at("ref is only for rows this batch creates".into()));
            }
            _ => {}
        }
        if let Some(r) = &c.reference {
            if r.is_empty() || r.len() > 50 {
                return Err(at("ref must be 1 to 50 characters".into()));
            }
            if refs.insert(r.clone(), c.entity).is_some() {
                return Err(at(format!("ref {r:?} is used twice")));
            }
        }
        let fields = c.entity.fields();
        // A field by its name, its column or its name with _id; and null
        // for a field that can't be null is the field left out.
        if c.op == Op::Delete && !c.fields.is_empty() {
            return Err(at(
                "a delete takes only the row's id, no fields; to clear a field, update it".into(),
            ));
        }
        let mut given: Map<String, Value> = Map::new();
        for (k, v) in &c.fields {
            let Some(field) = fields
                .iter()
                .find(|f| f.name == k || f.column == k || k.strip_suffix("_id") == Some(f.name))
            else {
                if v.is_null() {
                    continue;
                }
                if c.entity == Entity::Goal && k == "saved" {
                    return Err(at(
                        "a goal has no saved field: what it has saved comes from its goal_source rows (how much each product feeds it)".into(),
                    ));
                }
                return Err(at(format!(
                    "no field {k:?}; {} has {}",
                    c.entity.as_str(),
                    fields.iter().map(|f| f.name).collect::<Vec<_>>().join(", ")
                )));
            };
            // null for a field that can't be null: on a new row, the field
            // left out; on a text field that may be blank, cleared.
            let v = match (v, field.kind) {
                (Value::Null, _) if field.nullable => v.clone(),
                (Value::Null, Kind::Line(_) | Kind::Text(_)) if !field.required => "".into(),
                (Value::Null, _) if c.op == Op::Create => continue,
                (v, _) => v.clone(),
            };
            if let Some(old) = given.get(field.name)
                && *old != v
            {
                return Err(at(format!(
                    "{} is given twice, as {old} and {v}",
                    field.name
                )));
            }
            given.insert(field.name.to_string(), v);
        }
        if c.op == Op::Update && given.is_empty() {
            return Err(at("nothing to change".into()));
        }
        if c.entity == Entity::GoalSource
            && c.op == Op::Update
            && (given.contains_key("goal") || given.contains_key("product"))
        {
            return Err(at(
                "a goal source keeps its goal and product: only its amount or units change; to move it, delete it and create another".into(),
            ));
        }
        // A goal source set to 0 no longer feeds the goal: it is removed.
        let mut op = c.op;
        if c.entity == Entity::GoalSource
            && op == Op::Update
            && given.get("amount").is_some_and(|v| {
                let text = match v {
                    Value::Number(n) => n.to_string(),
                    v => lenient::text_of(v).unwrap_or_default(),
                };
                decimal(text.trim()).is_some_and(|d| d.is_zero())
            })
        {
            op = Op::Delete;
            given.clear();
        }
        // A goal source given only an amount goes back to a fixed amount.
        if c.entity == Entity::GoalSource
            && op == Op::Update
            && given.contains_key("amount")
            && !given.contains_key("units")
        {
            given.insert("units".into(), Value::Null);
        }
        let mut values = BTreeMap::new();
        for field in fields {
            match given.get(field.name) {
                None if op == Op::Create && field.required => {
                    return Err(at(format!("{} is required", field.name)));
                }
                None => {}
                Some(v) => {
                    let v =
                        value(field, v, &refs).map_err(|e| at(format!("{}: {e}", field.name)))?;
                    values.insert(field.column.to_string(), v);
                }
            }
        }
        out.push(Change {
            op,
            entity: c.entity,
            id: c.id,
            reference: c.reference,
            values,
            before: None,
            targets: BTreeMap::new(),
        });
    }
    Ok(out)
}

fn op_name(op: Op) -> &'static str {
    match op {
        Op::Create => "create",
        Op::Update => "update",
        Op::Delete => "delete",
    }
}

/// A field's value, checked and made ready to store.
fn value(field: &Field, v: &Value, refs: &HashMap<String, Entity>) -> Result<Value, String> {
    if v.is_null() {
        return if field.nullable {
            Ok(Value::Null)
        } else {
            Err("can't be null".into())
        };
    }
    let text = || {
        v.as_str()
            .map(str::trim)
            .ok_or_else(|| "must be a string".to_string())
    };
    Ok(match field.kind {
        Kind::Line(max) | Kind::Text(max) => {
            let s = lenient::text_of(v).ok_or("must be a string")?;
            let s = s.trim();
            if field.nullable && s.is_empty() {
                return Ok(Value::Null);
            }
            if field.required && s.is_empty() {
                return Err("can't be empty".into());
            }
            if s.chars().count() > max {
                return Err(format!("at most {max} characters"));
            }
            let line = matches!(field.kind, Kind::Line(_));
            if s.chars().any(|c| c.is_control() && !(c == '\n' && !line)) {
                return Err("no control characters".into());
            }
            s.into()
        }
        Kind::Decimal | Kind::Positive => {
            // A number is accepted too, but only as written, never via floats.
            let s = match v {
                Value::Number(n) => n.to_string(),
                _ => {
                    let s = text()?;
                    match s.strip_prefix('+') {
                        Some(rest)
                            if rest.starts_with(|c: char| c.is_ascii_digit() || c == '.') =>
                        {
                            rest.to_string()
                        }
                        _ => s.to_string(),
                    }
                }
            };
            let d = decimal(&s).ok_or("must be a plain decimal, like \"-12.50\"")?;
            match field.kind {
                Kind::Positive if d <= Decimal::ZERO => return Err("must be above 0".into()),
                _ => {}
            }
            s.into()
        }
        Kind::Date => {
            let s = text()?;
            // A date and time: the date.
            let s = match s.get(..10) {
                Some(d) if s.len() > 10 && s[10..].starts_with(['T', ' ']) => d,
                _ => s,
            };
            if s.len() != 10 || chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d").is_err() {
                return Err("must be a date, YYYY-MM-DD".into());
            }
            s.into()
        }
        Kind::Currency => {
            let s = text()?.to_ascii_uppercase();
            if s.len() != 3 || !s.bytes().all(|b| b.is_ascii_uppercase()) {
                return Err("must be three letters, such as EUR".into());
            }
            s.into()
        }
        Kind::Bool => i64::from(lenient::bool_of(v).ok_or("must be true or false")?).into(),
        Kind::Int => lenient::int_of(v).ok_or("must be a whole number")?.into(),
        Kind::Enum(valid) => {
            let s = text()?;
            let s = if valid(s) { s.to_string() } else { key(s) };
            if !valid(&s) {
                return Err(format!("{s:?} isn't one of the allowed values"));
            }
            s.into()
        }
        Kind::Ref(entity) => match v {
            Value::Number(_) => lenient::int_of(v).ok_or("must be an id or a ref")?.into(),
            // Written as {"ref": name}, as the stored form is: a ref only.
            Value::Object(o) if o.len() == 1 && o.get("ref").is_some_and(Value::is_string) => {
                let r = o["ref"].as_str().unwrap_or_default();
                if !refs.contains_key(r) {
                    return Err(format!(
                        "no {} with ref {r:?} earlier in this batch",
                        entity.as_str()
                    ));
                }
                return value(field, &o["ref"], refs);
            }
            // An id as text (refs are never numbers).
            Value::String(_) if lenient::int_of(v).is_some() => {
                lenient::int_of(v).unwrap_or_default().into()
            }
            Value::String(r) => match refs.get(r) {
                Some(e) if *e == entity => json!({ "ref": r }),
                Some(e) => {
                    return Err(format!(
                        "ref {r:?} is a {}, not a {}",
                        e.as_str(),
                        entity.as_str()
                    ));
                }
                None => {
                    return Err(format!(
                        "no {} with ref {r:?} earlier in this batch",
                        entity.as_str()
                    ));
                }
            },
            _ => return Err(format!("must be a {} id or a ref", entity.as_str())),
        },
    })
}

#[derive(Clone, Copy, PartialEq)]
enum Mode {
    /// Record each row's state as found.
    Preview,
    /// Check each row's state against what the preview found.
    Apply,
}

/// What running a batch did.
struct Ran {
    rows: Vec<RowChange>,
    /// For the card: each change with its row before and after, readable.
    items: Vec<Value>,
}

/// Apply `changes` (with a fresh `records` row) inside a transaction that
/// is always rolled back. Returns the changes with their `before` rows
/// filled in, and the readable view for the review card.
pub fn preview(
    conn: &Connection,
    summary: &str,
    mut changes: Vec<Change>,
) -> Result<(Vec<Change>, Value), ApplyError> {
    let tx = conn.unchecked_transaction()?;
    conn.execute(
        "INSERT INTO records (at, summary, source) VALUES (0, ?1, 'chat')",
        [summary],
    )?;
    let record_id = conn.last_insert_rowid();
    let ran = run(conn, &mut changes, Mode::Preview, record_id, 0)?;
    let view = view(summary, &changes, ran.items);
    drop(tx);
    Ok((changes, view))
}

/// Apply an approved proposal for real, in one transaction, and store its
/// record. Refused, with nothing changed, if a row it touches changed
/// since the preview or the batch no longer fits the data.
pub fn apply(
    conn: &Connection,
    proposal_id: i64,
    chat_id: Option<i64>,
    summary: &str,
    changes: &[Change],
    now: i64,
) -> Result<i64, ApplyError> {
    let tx = conn.unchecked_transaction()?;
    conn.execute(
        "INSERT INTO records (at, summary, source, chat_id, proposal_id) VALUES (?1, ?2, 'chat', ?3, ?4)",
        rusqlite::params![now, summary, chat_id, proposal_id],
    )?;
    let record_id = conn.last_insert_rowid();
    let mut changes = changes.to_vec();
    let ran = run(conn, &mut changes, Mode::Apply, record_id, now)?;
    conn.execute(
        "UPDATE records SET revert_json = ?2 WHERE id = ?1",
        rusqlite::params![
            record_id,
            serde_json::to_string(&ChangesRevert { changes: ran.rows }).expect("serializable")
        ],
    )?;
    tx.commit()?;
    Ok(record_id)
}

/// The record already made from this proposal, if any (an approval whose
/// answer was lost, tried again), and whether it has been reverted since.
/// Matched on the conversation and summary too, in case proposal ids ever
/// start again (a chat vault made anew beside an old finance vault).
pub fn record_of_proposal(
    conn: &Connection,
    proposal_id: i64,
    chat_id: i64,
    summary: &str,
) -> rusqlite::Result<Option<(i64, bool)>> {
    conn.query_row(
        "SELECT id, reverted_at IS NOT NULL FROM records
         WHERE proposal_id = ?1 AND chat_id = ?2 AND summary = ?3
         ORDER BY id DESC LIMIT 1",
        rusqlite::params![proposal_id, chat_id, summary],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )
    .optional()
}

/// The proposal a record was made from: its id, conversation and summary.
pub fn proposal_of_record(
    conn: &Connection,
    record_id: i64,
) -> rusqlite::Result<Option<(i64, i64, String)>> {
    Ok(conn
        .query_row(
            "SELECT proposal_id, chat_id, summary FROM records WHERE id = ?1",
            [record_id],
            |r| {
                Ok(match (r.get(0)?, r.get(1)?) {
                    (Some(p), Some(c)) => Some((p, c, r.get(2)?)),
                    _ => None,
                })
            },
        )
        .optional()?
        .flatten())
}

fn run(
    conn: &Connection,
    changes: &mut [Change],
    mode: Mode,
    record_id: i64,
    now: i64,
) -> Result<Ran, ApplyError> {
    let mut refs: HashMap<String, i64> = HashMap::new();
    let mut ran = Ran {
        rows: Vec::with_capacity(changes.len()),
        items: Vec::with_capacity(changes.len()),
    };
    for (i, change) in changes.iter_mut().enumerate() {
        let entity = change.entity;
        let at = |msg: String| {
            ApplyError::Invalid(format!(
                "change {} ({} {}): {msg}",
                i + 1,
                op_name(change.op),
                entity.as_str()
            ))
        };
        let table = entity.table();
        let values: Vec<(String, SqlValue)> = change
            .values
            .iter()
            .map(|(col, v)| Ok((col.clone(), sql_value(v, &refs).map_err(at)?)))
            .collect::<Result<_, ApplyError>>()?;
        // Rows pointed at must exist (SQLite would only say "FOREIGN KEY
        // constraint failed").
        for field in entity.fields() {
            // Only ids given as numbers: rows this batch creates are its own.
            let Kind::Ref(target) = field.kind else {
                continue;
            };
            if !change
                .values
                .get(field.column)
                .is_some_and(Value::is_number)
            {
                continue;
            }
            let Some((_, SqlValue::Integer(id))) = values.iter().find(|(c, _)| c == field.column)
            else {
                continue;
            };
            let Some(found) = row(conn, target.table(), *id)? else {
                return Err(at(format!(
                    "{}: there is no {} {id}",
                    field.name,
                    target.as_str()
                )));
            };
            match mode {
                Mode::Preview => {
                    change.targets.insert(field.column.to_string(), found);
                }
                Mode::Apply => {
                    if change.targets.get(field.column) != Some(&found) {
                        return Err(ApplyError::Stale(format!(
                            "the {} {id} it points to changed since this was proposed",
                            target.as_str()
                        )));
                    }
                }
            }
        }

        let (id, before, shown_before) = match change.op {
            Op::Create => {
                let mut cols: Vec<String> = values.iter().map(|(c, _)| c.clone()).collect();
                let mut vals: Vec<SqlValue> = values.iter().map(|(_, v)| v.clone()).collect();
                if entity.has_created_at() {
                    cols.push("created_at".into());
                    vals.push(SqlValue::Integer(now));
                }
                if entity.has_record_id() {
                    cols.push("record_id".into());
                    vals.push(SqlValue::Integer(record_id));
                }
                let sql = format!(
                    "INSERT INTO {table} ({}) VALUES ({})",
                    cols.join(", "),
                    (1..=cols.len())
                        .map(|n| format!("?{n}"))
                        .collect::<Vec<_>>()
                        .join(", ")
                );
                conn.prepare_cached(&sql)
                    .and_then(|mut s| s.execute(params_from_iter(vals)))
                    .map_err(|e| constraint(e, at))?;
                let id = conn.last_insert_rowid();
                if let Some(r) = &change.reference {
                    refs.insert(r.clone(), id);
                }
                (id, None, None)
            }
            Op::Update | Op::Delete => {
                let id = change.id.expect("parse checked");
                let current = row(conn, table, id)?
                    .ok_or_else(|| at(format!("there is no {} {id}", entity.as_str())))?;
                match mode {
                    Mode::Preview => change.before = Some(current.clone()),
                    Mode::Apply => {
                        if change.before.as_ref() != Some(&current) {
                            return Err(ApplyError::Stale(format!(
                                "{} {id} changed since this was proposed",
                                entity.as_str()
                            )));
                        }
                    }
                }
                // How it reads before the change, for the card.
                let shown = match mode {
                    Mode::Preview => display(conn, entity, id)?,
                    Mode::Apply => None,
                };
                if change.op == Op::Update {
                    let sets: Vec<String> = values
                        .iter()
                        .enumerate()
                        .map(|(n, (c, _))| format!("{c} = ?{}", n + 2))
                        .collect();
                    let sql = format!("UPDATE {table} SET {} WHERE id = ?1", sets.join(", "));
                    let params = std::iter::once(SqlValue::Integer(id))
                        .chain(values.iter().map(|(_, v)| v.clone()));
                    conn.prepare_cached(&sql)
                        .and_then(|mut s| s.execute(params_from_iter(params)))
                        .map_err(|e| constraint(e, at))?;
                } else {
                    if let Some(msg) = still_used(conn, entity, id)? {
                        return Err(at(msg));
                    }
                    conn.prepare_cached(&format!("DELETE FROM {table} WHERE id = ?1"))
                        .and_then(|mut s| s.execute([id]))
                        .map_err(|e| constraint(e, at))?;
                }
                (id, Some(current), shown)
            }
        };
        if let Some(msg) = semantic_check(conn, entity, change.op, id)? {
            return Err(at(msg));
        }
        // A goal may not be promised more than a product holds; lowering one is fine.
        if entity == Entity::GoalSource
            && change.op != Op::Delete
            && let Some(msg) = super::goals::source_row_refusal(conn, id, before.as_ref())?
        {
            return Err(at(msg));
        }
        let after = row(conn, table, id)?;
        if mode == Mode::Preview {
            ran.items.push(item(conn, change, id, shown_before)?);
        }
        ran.rows.push(RowChange {
            table: table.into(),
            id,
            before,
            after,
        });
    }
    Ok(ran)
}

fn item(
    conn: &Connection,
    change: &Change,
    id: i64,
    before: Option<Map<String, Value>>,
) -> Result<Value, ApplyError> {
    let after = display(conn, change.entity, id)?;
    let mut item = Map::new();
    item.insert("op".into(), json!(change.op));
    item.insert("entity".into(), json!(change.entity));
    if change.op != Op::Create {
        item.insert("id".into(), json!(id));
    }
    if let Some(r) = &change.reference {
        item.insert("ref".into(), json!(r));
    }
    item.insert("before".into(), before.map_or(Value::Null, Value::Object));
    item.insert(
        "after".into(),
        after.map_or(Value::Null, |mut a| {
            if change.op == Op::Create {
                a.remove("id");
            }
            Value::Object(a)
        }),
    );
    Ok(Value::Object(item))
}

/// The readable view of a batch for the review card.
fn view(summary: &str, changes: &[Change], mut items: Vec<Value>) -> Value {
    let mut counts = BTreeMap::from([("create", 0), ("update", 0), ("delete", 0)]);
    for c in changes {
        *counts.entry(op_name(c.op)).or_default() += 1;
    }
    // Totals of new transactions, per product and per top-level category.
    let mut by_product: BTreeMap<(String, String), (u64, Decimal)> = BTreeMap::new();
    let mut by_category: BTreeMap<(String, String), (u64, Decimal)> = BTreeMap::new();
    for item in &items {
        if item["op"] != "create" || item["entity"] != "transaction" {
            continue;
        }
        let a = &item["after"];
        let s = |k: &str| a[k].as_str().unwrap_or("").to_string();
        let amount = a["amount"].as_str().and_then(decimal).unwrap_or_default();
        let currency = s("currency");
        let p = by_product
            .entry((s("product"), currency.clone()))
            .or_default();
        p.0 += 1;
        // Saturating: a sum too large to hold must not panic.
        p.1 = p.1.saturating_add(amount);
        let top = a["parent_category"]
            .as_str()
            .or(a["category"].as_str())
            .unwrap_or("Uncategorised")
            .to_string();
        let c = by_category.entry((top, currency)).or_default();
        c.0 += 1;
        c.1 = c.1.saturating_add(amount);
    }
    let totals = |m: BTreeMap<(String, String), (u64, Decimal)>, key: &str| -> Vec<Value> {
        m.into_iter()
            .map(|((name, currency), (count, sum))| {
                json!({ key: name, "currency": currency, "count": count, "amount": sum.normalize().to_string() })
            })
            .collect()
    };
    // Updates say which fields change.
    for item in &mut items {
        if item["op"] == "update"
            && let (Some(b), Some(a)) = (item["before"].as_object(), item["after"].as_object())
        {
            let changed: Vec<&String> = a.keys().filter(|k| b.get(*k) != a.get(*k)).collect();
            let changed = json!(changed);
            item["changed"] = changed;
        }
    }
    json!({
        "summary": summary,
        "counts": counts,
        "new_transactions": {
            "by_product": totals(by_product, "product"),
            "by_category": totals(by_category, "category"),
        },
        "changes": items,
    })
}

fn sql_value(v: &Value, refs: &HashMap<String, i64>) -> Result<SqlValue, String> {
    Ok(match v {
        Value::Null => SqlValue::Null,
        Value::Bool(b) => SqlValue::Integer(i64::from(*b)),
        Value::Number(n) => match n.as_i64() {
            Some(i) => SqlValue::Integer(i),
            None => SqlValue::Real(n.as_f64().ok_or("bad number")?),
        },
        Value::String(s) => SqlValue::Text(s.clone()),
        Value::Object(o) => {
            let r = o.get("ref").and_then(Value::as_str).ok_or("bad value")?;
            SqlValue::Integer(
                *refs
                    .get(r)
                    .ok_or_else(|| format!("ref {r:?} isn't created yet"))?,
            )
        }
        Value::Array(_) => return Err("bad value".into()),
    })
}

/// A whole row, column → value, or None if there is no such row.
fn row(conn: &Connection, table: &str, id: i64) -> rusqlite::Result<Option<Map<String, Value>>> {
    read_one(conn, &format!("SELECT * FROM {table} WHERE id = ?1"), id)
}

fn display(
    conn: &Connection,
    entity: Entity,
    id: i64,
) -> rusqlite::Result<Option<Map<String, Value>>> {
    read_one(conn, entity.display_sql(), id)
}

fn read_one(conn: &Connection, sql: &str, id: i64) -> rusqlite::Result<Option<Map<String, Value>>> {
    let mut stmt = conn.prepare_cached(sql)?;
    let names: Vec<String> = stmt.column_names().map(str::to_owned).collect();
    stmt.query_row([id], |r| {
        let mut m = Map::new();
        for (i, name) in names.iter().enumerate() {
            let v = match r.get_ref(i)? {
                rusqlite::types::ValueRef::Null => Value::Null,
                rusqlite::types::ValueRef::Integer(n) => n.into(),
                rusqlite::types::ValueRef::Real(f) => json!(f),
                rusqlite::types::ValueRef::Text(t) => {
                    String::from_utf8_lossy(t).into_owned().into()
                }
                rusqlite::types::ValueRef::Blob(b) => format!("<{} bytes>", b.len()).into(),
            };
            m.insert(name.clone(), v);
        }
        Ok(m)
    })
    .optional()
}

/// Whether a product feeds any goal.
pub(crate) fn feeds_goals(conn: &Connection, product_id: i64) -> rusqlite::Result<bool> {
    conn.query_row(
        "SELECT EXISTS (SELECT 1 FROM goal_sources WHERE product_id = ?1)",
        [product_id],
        |r| r.get(0),
    )
}

/// A table's column names.
fn columns(conn: &Connection, table: &str) -> rusqlite::Result<Vec<String>> {
    conn.prepare(&format!("SELECT name FROM pragma_table_info('{table}')"))?
        .query_map([], |r| r.get(0))?
        .collect()
}

/// Why `id` can't be deleted yet: rows that still point at it.
fn still_used(conn: &Connection, entity: Entity, id: i64) -> rusqlite::Result<Option<String>> {
    for (table, column, what) in entity.dependents() {
        let n: i64 = conn
            .prepare_cached(&format!("SELECT count(*) FROM {table} WHERE {column} = ?1"))?
            .query_row([id], |r| r.get(0))?;
        if n > 0 {
            return Ok(Some(format!(
                "{n} {what} still belong to {} {id}; delete or move them first, earlier in this batch",
                entity.as_str()
            )));
        }
    }
    Ok(None)
}

/// Rules the schema doesn't enforce, checked on the row as it now is.
fn semantic_check(
    conn: &Connection,
    entity: Entity,
    op: Op,
    id: i64,
) -> rusqlite::Result<Option<String>> {
    // Debts can't feed goals, however a product becomes one.
    if op == Op::Update && matches!(entity, Entity::Product | Entity::AssetClass) {
        let column = if entity == Entity::Product {
            "p.id"
        } else {
            "p.asset_class_id"
        };
        let n: i64 = conn.query_row(
            &format!(
                "SELECT count(*) FROM goal_sources gs JOIN products p ON p.id = gs.product_id
                 JOIN asset_classes a ON a.id = p.asset_class_id
                 WHERE {column} = ?1 AND a.is_liability = 1"
            ),
            [id],
            |r| r.get(0),
        )?;
        return Ok((n > 0)
            .then(|| format!("this would make a debt feed {n} goal sources: delete them first")));
    }
    if entity == Entity::GoalSource && op != Op::Delete {
        let product: Option<(bool, bool)> = conn
            .query_row(
                "SELECT p.archived, a.is_liability
                 FROM goal_sources gs JOIN products p ON p.id = gs.product_id
                 JOIN asset_classes a ON a.id = p.asset_class_id WHERE gs.id = ?1",
                [id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        return Ok(match product {
            Some((_, true)) => Some("a debt (a liability product) can't feed a goal".into()),
            Some((true, _)) if op == Op::Create => {
                Some("an archived product can't start feeding a goal".into())
            }
            _ => None,
        });
    }
    if entity == Entity::Category {
        let n: i64 = conn.query_row(
            "SELECT count(*) FROM transactions t JOIN categories c ON c.id = t.category_id
             WHERE c.id = ?1 AND t.kind != c.kind",
            [id],
            |r| r.get(0),
        )?;
        return Ok((n > 0).then(|| {
            format!("{n} transactions of the other kind use category {id}; move them first")
        }));
    }
    if entity != Entity::Transaction {
        return Ok(None);
    }
    let kinds: Option<(String, Option<String>)> = conn
        .prepare_cached(
            "SELECT t.kind, c.kind FROM transactions t LEFT JOIN categories c ON c.id = t.category_id
             WHERE t.id = ?1",
        )?
        .query_row([id], |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?;
    Ok(match kinds {
        Some((tx, Some(cat))) if tx != cat => Some(format!(
            "a transaction of kind {tx} needs a category of kind {tx}, not {cat}"
        )),
        _ => None,
    })
}

/// A constraint SQLite caught, said for the model; other errors pass.
fn constraint(e: rusqlite::Error, at: impl Fn(String) -> ApplyError) -> ApplyError {
    match e {
        rusqlite::Error::SqliteFailure(f, msg)
            if f.code == rusqlite::ErrorCode::ConstraintViolation =>
        {
            let msg = msg.unwrap_or_else(|| "a ledger rule was broken".into());
            at(if msg.contains("UNIQUE constraint failed: goal_sources") {
                "that product already feeds that goal: update its goal_source (see v_goal_sources) instead".into()
            } else if msg.contains("UNIQUE") {
                format!("one with that name already exists ({msg})")
            } else if msg.contains("categories_name") {
                "a category with that name and parent already exists".into()
            } else if msg.contains("CHECK") && msg.contains("parent_id") {
                "a top-level category needs a series; a sub-category has none (it takes its parent's)".into()
            } else {
                msg
            })
        }
        // A proposal stored before the schema changed (a goal's `saved`):
        // it fails like a stale one rather than as a server error.
        rusqlite::Error::SqliteFailure(f, Some(msg))
            if f.code == rusqlite::ErrorCode::Unknown
                && (msg.contains("no column named") || msg.contains("no such column")) =>
        {
            at(format!(
                "it was proposed for an older version of the ledger ({msg}); propose it again"
            ))
        }
        e => ApplyError::Db(e),
    }
}

#[derive(Debug, thiserror::Error)]
pub enum RevertError {
    #[error("no such record")]
    NotFound,
    #[error("already reverted")]
    AlreadyReverted,
    #[error("this record can't be reverted here")]
    NotRevertable,
    /// A row it touched changed since; the message says which.
    #[error("{0}")]
    Conflict(String),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

/// Undo a record made from a proposal, as one transaction: rows it created
/// are deleted, rows it changed or deleted put back. Refused if any of
/// them changed since (a later edit would be lost), or if a row it created
/// is now used by rows it didn't create.
pub fn revert(conn: &Connection, record_id: i64, now: i64) -> Result<(), RevertError> {
    let (reverted, json): (Option<i64>, Option<String>) = conn
        .query_row(
            "SELECT reverted_at, revert_json FROM records WHERE id = ?1",
            [record_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
        .ok_or(RevertError::NotFound)?;
    if reverted.is_some() {
        return Err(RevertError::AlreadyReverted);
    }
    let changes = json
        .and_then(|j| serde_json::from_str::<ChangesRevert>(&j).ok())
        .filter(|c| !c.changes.is_empty())
        .ok_or(RevertError::NotRevertable)?
        .changes;
    let tx = conn.unchecked_transaction()?;
    let mut restored = Vec::new();
    for c in changes.iter().rev() {
        let entity = Entity::ALL
            .into_iter()
            .find(|e| e.table() == c.table)
            .ok_or(RevertError::NotRevertable)?;
        let what = format!("{} {}", entity.as_str(), c.id);
        // Rows as kept, less columns a later version dropped (a goal's `saved`),
        // and with columns a later version added (a goal source's `units`) as null.
        let columns = columns(conn, &c.table)?;
        let current_only = |m: &Option<Map<String, Value>>| {
            m.clone().map(|m| {
                let mut m = m
                    .into_iter()
                    .filter(|(k, _)| columns.contains(k))
                    .collect::<Map<_, _>>();
                for k in &columns {
                    m.entry(k.clone()).or_insert(Value::Null);
                }
                m
            })
        };
        let (before, after) = (current_only(&c.before), current_only(&c.after));
        let current = row(conn, &c.table, c.id)?;
        if current != after {
            return Err(RevertError::Conflict(format!("{what} changed since")));
        }
        match (&before, &after) {
            (None, Some(_)) => {
                if let Some(msg) = still_used(conn, entity, c.id)? {
                    return Err(RevertError::Conflict(msg));
                }
                conn.execute(&format!("DELETE FROM {} WHERE id = ?1", c.table), [c.id])?;
            }
            (Some(b), _) => {
                let cols: Vec<&String> = b.keys().collect();
                let vals: Vec<SqlValue> = b
                    .values()
                    .map(|v| sql_value(v, &HashMap::new()).unwrap_or(SqlValue::Null))
                    .collect();
                let sql = if c.after.is_some() {
                    format!(
                        "UPDATE {} SET {} WHERE id = ?{}",
                        c.table,
                        cols.iter()
                            .enumerate()
                            .map(|(n, col)| format!("{col} = ?{}", n + 1))
                            .collect::<Vec<_>>()
                            .join(", "),
                        cols.len() + 1
                    )
                } else {
                    format!(
                        "INSERT INTO {} ({}) VALUES ({})",
                        c.table,
                        cols.iter()
                            .map(|c| c.as_str())
                            .collect::<Vec<_>>()
                            .join(", "),
                        (1..=cols.len())
                            .map(|n| format!("?{n}"))
                            .collect::<Vec<_>>()
                            .join(", ")
                    )
                };
                let mut params = vals;
                if c.after.is_some() {
                    params.push(SqlValue::Integer(c.id));
                }
                conn.execute(&sql, params_from_iter(params))
                    .map_err(|e| RevertError::Conflict(format!("{what} can't be put back: {e}")))?;
                restored.push((entity, c.id));
            }
            (None, None) => {}
        }
    }
    // The ledger may have moved on since: each row put back must still fit
    // it (a category's kind, say). Checked once all are back.
    for (entity, id) in restored {
        // Put back as it was: an archived product's source may stay.
        if let Some(msg) = semantic_check(conn, entity, Op::Update, id)? {
            return Err(RevertError::Conflict(format!(
                "{} {id} can't be put back: {msg}",
                entity.as_str()
            )));
        }
    }
    conn.execute(
        "UPDATE records SET reverted_at = ?2 WHERE id = ?1",
        rusqlite::params![record_id, now],
    )?;
    tx.commit()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::finance::test_db;

    fn db() -> Connection {
        let c = test_db();
        c.execute_batch(
            "INSERT INTO institutions (id, name, type, created_at) VALUES (1, 'Bank', 'bank', 0);
             INSERT INTO asset_classes (id, name, series) VALUES (1, 'Cash', 'teal');
             INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (1, 1, 1, 'Current', 'EUR', 0);
             INSERT INTO categories (id, name, kind, series) VALUES (1, 'Food', 'expense', 'saffron'),
                                                                    (3, 'Salary', 'income', 'jade');
             INSERT INTO categories (id, name, kind, parent_id) VALUES (2, 'Groceries', 'expense', 1);
             INSERT INTO transactions (id, product_id, date, amount, description, kind, category_id, created_at)
               VALUES (10, 1, '2026-11-02', '-20.00', 'Shop', 'expense', 1, 0);",
        )
        .unwrap();
        c
    }

    fn changes(v: Value) -> Vec<Change> {
        parse(serde_json::from_value(v).unwrap()).unwrap()
    }

    fn parse_err(v: Value) -> String {
        parse(serde_json::from_value(v).unwrap()).unwrap_err()
    }

    fn count(c: &Connection, table: &str) -> i64 {
        c.query_row(&format!("SELECT count(*) FROM {table}"), [], |r| r.get(0))
            .unwrap()
    }

    #[test]
    fn totals_too_large_to_hold_dont_panic() {
        let row = json!({"op": "create", "entity": "transaction", "fields":
            {"product": 1, "date": "2026-11-05", "amount": "9999999999999999999999999999",
             "description": "x", "kind": "income"}});
        let batch = changes(Value::Array(vec![row; 9]));
        assert!(preview(&db(), "Big", batch).is_ok());
    }

    #[test]
    fn reads_changes_however_the_model_writes_them() {
        let want = changes(json!([
            {"op": "update", "entity": "transaction", "id": 10, "fields":
                {"amount": "-5", "category": 3, "kind": "income", "date": "2026-11-05"}},
        ]));
        let read = |v: Value| ChangeInput::list(v).and_then(parse);
        for sloppy in [
            // Names in other cases and spellings, the id as text, fields
            // beside op, columns for names, a date with a time.
            json!([{"Op": "Edit", "Entity": "Transactions", "id": "10",
                    "Amount": "-5", "category_id": "3", "kind": "Income", "date": "2026-11-05T00:00:00"}]),
            // The id among the fields; a number for a decimal; null for a
            // field it doesn't have; the same value written two ways.
            json!([{"action": "update", "table": "transaction", "fields":
                {"id": 10, "amount": -5, "category": 3, "kind": "income", "date": "2026-11-05", "note": null},
                "Category": 3}]),
            // As a JSON string, under "changes", or one change on its own.
            json!(
                "[{\"op\": \"update\", \"entity\": \"transaction\", \"id\": 10, \"fields\": {\"amount\": \"-5\", \"category\": 3, \"kind\": \"income\", \"date\": \"2026-11-05\"}}]"
            ),
            json!({"changes": [{"op": "update", "entity": "transaction", "id": 10, "values":
                {"amount": "-5", "category": 3.0, "kind": "income", "date": "2026-11-05"}}]}),
            json!({"op": "update", "entity": "transaction", "id": 10, "fields":
                {"amount": "-5", "category": "3", "kind": "income", "date": "2026-11-05"}}),
        ] {
            assert_eq!(read(sloppy.clone()).unwrap(), want, "{sloppy}");
        }
        assert_eq!(
            read(json!([{"op": "update", "entity": "transaction", "id": 10, "fields": {"amount": "+5"}}]))
                .unwrap()[0]
                .values["amount"],
            "5"
        );
        // null on a new row leaves the field out; on a text field that may
        // be blank, it clears it.
        let c = changes(json!([
            {"op": "add", "entity": "asset classes", "fields":
                {"name": "Gold", "series": "lime", "is_liability": "false", "sort_order": null}},
            {"op": "update", "entity": "institution", "id": 1, "fields": {"notes": null}},
        ]));
        assert_eq!(c[0].entity, Entity::AssetClass);
        assert_eq!(c[0].values["is_liability"], 0);
        assert!(!c[0].values.contains_key("sort_order"));
        assert_eq!(c[1].values["notes"], "");
        assert_eq!(Entity::named("AssetClasses"), Some(Entity::AssetClass));

        // Nothing is read in a way that could change what a change does.
        for (sloppy, says) in [
            (
                json!([{"op": "remove", "entity": "goal", "id": 1}]),
                "create, update or delete",
            ),
            (
                json!([{"op": "delete", "entity": "transaction", "id": 1, "fields": {"category": null}}]),
                "a delete takes only the row's id",
            ),
            (
                json!([{"op": "delete", "entity": "transaction", "id": 1, "reason": "dup"}]),
                "a delete takes only the row's id",
            ),
            (
                json!([{"op": "create", "entity": "product", "ref": 1}]),
                "not a number",
            ),
            (
                json!([{"op": "create", "entity": "product", "ref": "2"}]),
                "not a number",
            ),
            (
                json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"product": {"ref": "2"}}}]),
                "no product with ref \"2\"",
            ),
            (
                json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"Amount": "-5"}, "amount": "-500"}]),
                "amount is given twice",
            ),
            (
                json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"category": 5, "category_id": 7}}]),
                "category is given twice",
            ),
            (
                json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"amount": "+-5"}}]),
                "plain decimal",
            ),
            (
                json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"amount": null}}]),
                "can't be null",
            ),
            (
                json!([{"op": "update", "entity": "goal", "id": "1e3", "fields": {"name": "x"}}]),
                "whole number",
            ),
            (json!("/work/data/batch.json"), "pass it as file"),
            (
                json!([{"op": "frobnicate", "entity": "goal"}]),
                "create, update or delete",
            ),
            (
                json!([{"op": "create", "entity": "pet"}]),
                "one of institution",
            ),
            (json!([5]), "each change is an object"),
        ] {
            let e = read(sloppy.clone()).unwrap_err();
            assert!(e.contains(says), "{sloppy}: {e}");
        }
    }

    #[test]
    fn parse_checks_each_change() {
        assert!(
            parse_err(json!([{"op": "create", "entity": "transaction", "fields": {"product": 1}}]))
                .contains("date is required")
        );
        assert!(
            parse_err(
                json!([{"op": "update", "entity": "transaction", "fields": {"amount": "1"}}])
            )
            .contains("needs the row's id")
        );
        assert!(parse_err(json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"amount": "1e5"}}]))
            .contains("plain decimal"));
        assert!(parse_err(json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"date": "2026-13-01"}}]))
            .contains("YYYY-MM-DD"));
        assert!(parse_err(json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"colour": "x"}}]))
            .contains("no field \"colour\""));
        assert!(parse_err(json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"product": "p1"}}]))
            .contains("no product with ref \"p1\""));
        assert!(parse_err(json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"amount": null}}]))
            .contains("can't be null"));
        assert!(parse_err(json!([])).contains("no changes"));
        // Numbers are taken as written.
        let c = changes(
            json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"amount": -12.5, "category": null}}]),
        );
        assert_eq!(c[0].values["amount"], "-12.5");
        assert_eq!(c[0].values["category_id"], Value::Null);
    }

    #[test]
    fn preview_shows_the_batch_and_changes_nothing() {
        let c = db();
        let batch = changes(json!([
            {"op": "create", "entity": "product", "ref": "p", "fields":
                {"institution": 1, "asset_class": 1, "name": "Savings", "currency": "EUR"}},
            {"op": "create", "entity": "transaction", "fields":
                {"product": "p", "date": "2026-11-03", "amount": "-42.10", "description": "Pingo Doce",
                 "kind": "expense", "category": 2}},
            {"op": "create", "entity": "transaction", "fields":
                {"product": "p", "date": "2026-11-04", "amount": "-7.90", "description": "Bakery",
                 "kind": "expense", "category": 2}},
            {"op": "update", "entity": "transaction", "id": 10, "fields": {"category": 2}},
        ]));
        let (with_before, view) = preview(&c, "November", batch).unwrap();
        assert_eq!(count(&c, "products"), 1);
        assert_eq!(count(&c, "transactions"), 1);
        assert_eq!(count(&c, "records"), 0);
        assert_eq!(with_before[3].before.as_ref().unwrap()["category_id"], 1);

        assert_eq!(
            view["counts"],
            json!({"create": 3, "update": 1, "delete": 0})
        );
        assert_eq!(
            view["new_transactions"]["by_product"],
            json!([{"product": "Savings", "currency": "EUR", "count": 2, "amount": "-50"}])
        );
        assert_eq!(
            view["new_transactions"]["by_category"][0]["category"],
            "Food"
        );
        let tx = &view["changes"][1];
        assert_eq!(tx["after"]["product"], "Savings");
        assert_eq!(tx["after"]["category"], "Groceries");
        assert!(tx["after"].get("id").is_none());
        let up = &view["changes"][3];
        assert_eq!(up["id"], 10);
        assert_eq!(up["before"]["category"], "Food");
        assert_eq!(up["after"]["category"], "Groceries");
        assert_eq!(up["changed"], json!(["category", "parent_category"]));
    }

    #[test]
    fn the_ledger_rules_are_checked_in_the_preview() {
        let c = db();
        let err = |v: Value| preview(&c, "x", changes(v)).unwrap_err().to_string();
        assert!(err(json!([{"op": "update", "entity": "transaction", "id": 10, "fields": {"category": 3}}]))
            .contains("kind expense needs a category of kind expense, not income"));
        assert!(
            err(json!([{"op": "delete", "entity": "product", "id": 1}]))
                .contains("1 transactions still belong to product 1")
        );
        assert!(
            err(json!([{"op": "delete", "entity": "category", "id": 1}]))
                .contains("sub-categories")
        );
        assert!(err(json!([{"op": "update", "entity": "transaction", "id": 99, "fields": {"amount": "1"}}]))
            .contains("there is no transaction 99"));
        assert!(err(json!([{"op": "create", "entity": "transaction", "fields":
            {"product": 7, "date": "2026-11-03", "amount": "1", "description": "x", "kind": "income"}}]))
            .contains("there is no product 7"));
        assert!(err(json!([{"op": "create", "entity": "institution", "fields": {"name": "Bank", "type": "bank"}}]))
            .contains("already exists"));
        assert!(err(json!([{"op": "create", "entity": "category", "fields": {"name": "Top", "kind": "expense"}}]))
            .contains("needs a series"));
        // Deleting the transactions first, in the same batch, is fine.
        preview(
            &c,
            "x",
            changes(json!([
                {"op": "delete", "entity": "transaction", "id": 10},
                {"op": "delete", "entity": "product", "id": 1},
            ])),
        )
        .unwrap();
    }

    #[test]
    fn apply_stores_a_record_and_revert_undoes_it() {
        let c = db();
        let batch = changes(json!([
            {"op": "create", "entity": "institution", "ref": "i", "fields": {"name": "Broker", "type": "broker"}},
            {"op": "create", "entity": "product", "ref": "p", "fields":
                {"institution": "i", "asset_class": 1, "name": "Shares", "currency": "USD"}},
            {"op": "create", "entity": "snapshot", "fields": {"product": "p", "date": "2026-11-30", "value": "100"}},
            {"op": "update", "entity": "transaction", "id": 10, "fields": {"amount": "-21.00", "description": "Shop!"}},
            {"op": "create", "entity": "goal", "fields": {"name": "Trip", "target": "900", "series": "lime"}},
        ]));
        let (batch, _) = preview(&c, "Broker", batch).unwrap();
        let record = apply(&c, 7, Some(3), "Broker", &batch, 1000).unwrap();
        assert_eq!(
            record_of_proposal(&c, 7, 3, "Broker")
                .unwrap()
                .map(|(r, _)| r),
            Some(record)
        );
        assert_eq!(record_of_proposal(&c, 7, 4, "Broker").unwrap(), None);
        assert_eq!(count(&c, "products"), 2);
        let amount: String = c
            .query_row("SELECT amount FROM transactions WHERE id = 10", [], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(amount, "-21.00");
        let tagged: i64 = c
            .query_row(
                "SELECT count(*) FROM snapshots WHERE record_id = ?1",
                [record],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(tagged, 1);
        // The ledger reads the record's counts.
        let l = crate::finance::ledger::read(&c, &[]).unwrap();
        let r = l.records.iter().find(|r| r.id == record).unwrap();
        assert_eq!((r.added, r.edited, r.removed), (4, 1, 0));

        revert(&c, record, 2000).unwrap();
        assert_eq!(count(&c, "products"), 1);
        assert_eq!(count(&c, "institutions"), 1);
        assert_eq!(count(&c, "goals"), 0);
        let (amount, desc): (String, String) = c
            .query_row(
                "SELECT amount, description FROM transactions WHERE id = 10",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert_eq!((amount.as_str(), desc.as_str()), ("-20.00", "Shop"));
        assert!(matches!(
            revert(&c, record, 3000),
            Err(RevertError::AlreadyReverted)
        ));
    }

    #[test]
    fn applied_rows_get_the_real_time_not_the_previews() {
        let c = db();
        let (batch, _) = preview(
            &c,
            "x",
            changes(json!([
                {"op": "create", "entity": "transaction", "ref": "t", "fields":
                    {"product": 1, "date": "2026-11-05", "amount": "-1", "description": "a", "kind": "expense"}},
            ])),
        )
        .unwrap();
        apply(&c, 1, None, "x", &batch, 5000).unwrap();
        let at: i64 = c
            .query_row(
                "SELECT created_at FROM transactions WHERE description = 'a'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(at, 5000);
    }

    #[test]
    fn goal_sources_are_proposed_changed_removed_and_reverted() {
        let c = db();
        // 5000, less the 20 spent since: 4980.
        c.execute(
            "INSERT INTO snapshots (product_id, date, value) VALUES (1, '2026-11-01', '5000')",
            [],
        )
        .unwrap();
        let (batch, view) = preview(
            &c,
            "Holiday",
            changes(json!([
                {"op": "create", "entity": "goal", "ref": "g", "fields": {"name": "Holiday", "target": "3000", "series": "lime"}},
                {"op": "create", "entity": "goal_source", "fields": {"goal": "g", "product": 1, "amount": "1500"}},
            ])),
        )
        .unwrap();
        let after = &view["changes"][1]["after"];
        assert_eq!(
            (&after["goal"], &after["product"], &after["amount"]),
            (&json!("Holiday"), &json!("Current"), &json!("1500"))
        );
        let record = apply(&c, 1, None, "Holiday", &batch, 0).unwrap();
        let source: i64 = c
            .query_row("SELECT id FROM goal_sources", [], |r| r.get(0))
            .unwrap();

        // More than the account holds is refused, saying how much can go.
        let err = preview(
            &c,
            "x",
            changes(json!([{"op": "update", "entity": "goal_source", "id": source, "fields": {"amount": "4980.01"}}])),
        )
        .unwrap_err()
        .to_string();
        assert!(
            err.contains("more than Current holds: 4980 EUR today, so at most 4980 EUR"),
            "{err}"
        );
        preview(&c, "x", changes(json!([{"op": "update", "entity": "goal_source", "id": source, "fields": {"amount": "4980"}}]))).unwrap();
        // The same pair again is refused, pointing at the update.
        preview(&c, "x", changes(json!([{"op": "update", "entity": "goal_source", "id": source, "fields": {"amount": "1000"}}]))).unwrap();
        let err = preview(
            &c,
            "x",
            changes(json!([{"op": "create", "entity": "goal_source", "fields": {"goal": 1, "product": 1, "amount": "5"}}])),
        )
        .unwrap_err()
        .to_string();
        assert!(err.contains("already feeds"), "{err}");
        // A goal can't be deleted from under its sources, nor a product.
        let err = preview(
            &c,
            "x",
            changes(json!([{"op": "delete", "entity": "goal", "id": 1}])),
        )
        .unwrap_err()
        .to_string();
        assert!(err.contains("goal sources"), "{err}");
        // saved isn't a goal's field any more, and says where it went.
        let err = parse_err(
            json!([{"op": "update", "entity": "goal", "id": 1, "fields": {"saved": "5"}}]),
        );
        assert!(err.contains("goal_source"), "{err}");

        // Set to 0, it goes.
        let zero = changes(
            json!([{"op": "update", "entity": "goal_source", "id": source, "fields": {"amount": 0}}]),
        );
        assert_eq!(zero[0].op, Op::Delete);
        let (zero, _) = preview(&c, "x", zero).unwrap();
        apply(&c, 2, None, "x", &zero, 0).unwrap();
        assert_eq!(count(&c, "goal_sources"), 0);

        // A debt can't feed a goal; an archived product can't start to.
        c.execute_batch(
            "INSERT INTO asset_classes (id, name, series, is_liability) VALUES (2, 'Debt', 'coral', 1);
             INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (2, 1, 2, 'Loan', 'EUR', 0);
             INSERT INTO products (id, institution_id, asset_class_id, name, currency, archived, created_at)
               VALUES (3, 1, 1, 'Closed', 'EUR', 1, 0);",
        )
        .unwrap();
        for product in [2, 3] {
            let err = preview(
                &c,
                "x",
                changes(json!([{"op": "create", "entity": "goal_source", "fields": {"goal": 1, "product": product, "amount": "5"}}])),
            )
            .unwrap_err()
            .to_string();
            assert!(err.contains("can't"), "{err}");
        }

        // The first record can't be reverted: a later one removed its source.
        assert!(matches!(
            revert(&c, record, 0),
            Err(RevertError::Conflict(_))
        ));
    }

    #[test]
    fn changes_from_before_goals_lost_saved_fail_cleanly_and_still_revert() {
        let c = db();
        // A proposal stored before the migration: a goal with `saved`.
        let old: Vec<Change> = serde_json::from_value(json!([
            {"op": "create", "entity": "goal", "values": {"name": "Old", "target": "10", "saved": "5", "series": "lime"}}
        ]))
        .unwrap();
        assert!(matches!(
            apply(&c, 1, None, "x", &old, 0),
            Err(ApplyError::Invalid(m)) if m.contains("older version")
        ));
        // A record from then, whose rows still carry `saved`: reverting
        // ignores the column that is gone.
        c.execute_batch(
            "INSERT INTO goals (id, name, target, series, created_at) VALUES (7, 'Kept', '10', 'lime', 0);
             INSERT INTO records (id, at, summary, revert_json) VALUES (50, 0, 'old', '{\"changes\": [
               {\"table\": \"goals\", \"id\": 7, \"before\": null,
                \"after\": {\"id\": 7, \"name\": \"Kept\", \"target\": \"10\", \"saved\": \"3\",
                            \"currency\": \"EUR\", \"series\": \"lime\", \"created_at\": 0}}]}');",
        )
        .unwrap();
        revert(&c, 50, 1).unwrap();
        assert_eq!(count(&c, "goals"), 0);
    }

    #[test]
    fn changes_from_before_goal_source_units_still_revert() {
        let c = db();
        // A record from before goal sources had `units`: the column it lacks counts as null.
        c.execute_batch(
            "INSERT INTO goals (id, name, target, series, created_at) VALUES (1, 'G', '10', 'lime', 0);
             INSERT INTO goal_sources (id, goal_id, product_id, amount, currency) VALUES (4, 1, 1, '5', 'EUR');
             INSERT INTO records (id, at, summary, revert_json) VALUES (51, 0, 'old', '{\"changes\": [
               {\"table\": \"goal_sources\", \"id\": 4,
                \"before\": {\"id\": 4, \"goal_id\": 1, \"product_id\": 1, \"amount\": \"2\", \"currency\": \"EUR\"},
                \"after\": {\"id\": 4, \"goal_id\": 1, \"product_id\": 1, \"amount\": \"5\", \"currency\": \"EUR\"}}]}');",
        )
        .unwrap();
        revert(&c, 51, 1).unwrap();
        let amount: String = c
            .query_row("SELECT amount FROM goal_sources WHERE id = 4", [], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(amount, "2");
    }

    #[test]
    fn an_amount_alone_makes_a_unit_source_fixed_again() {
        let c = db();
        c.execute_batch(
            "INSERT INTO goals (id, name, target, series, created_at) VALUES (1, 'G', '10', 'lime', 0);
             INSERT INTO goal_sources (id, goal_id, product_id, amount, units) VALUES (4, 1, 1, '5', '2');",
        )
        .unwrap();
        let (batch, _) = preview(&c, "x", changes(json!([{"op": "update", "entity": "goal_source", "id": 4, "fields": {"amount": "3"}}]))).unwrap();
        apply(&c, 1, None, "x", &batch, 0).unwrap();
        let units: Option<String> = c
            .query_row("SELECT units FROM goal_sources WHERE id = 4", [], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(units, None);
        let (batch, _) = preview(&c, "x", changes(json!([{"op": "update", "entity": "goal_source", "id": 4, "fields": {"amount": "3", "units": "1.5"}}]))).unwrap();
        apply(&c, 1, None, "x", &batch, 0).unwrap();
        let units: Option<String> = c
            .query_row("SELECT units FROM goal_sources WHERE id = 4", [], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(units.as_deref(), Some("1.5"));
    }

    #[test]
    fn a_product_feeding_goals_keeps_its_currency_and_stays_an_asset() {
        let c = db();
        c.execute_batch(
            "INSERT INTO goals (id, name, target, series, created_at) VALUES (1, 'G', '10', 'lime', 0);
             INSERT INTO goal_sources (goal_id, product_id, amount) VALUES (1, 1, '5');
             INSERT INTO asset_classes (id, name, series, is_liability) VALUES (2, 'Debt', 'coral', 1);",
        )
        .unwrap();
        for change in [
            json!({"op": "update", "entity": "product", "id": 1, "fields": {"currency": "USD"}}),
            json!({"op": "update", "entity": "product", "id": 1, "fields": {"asset_class": 2}}),
            json!({"op": "update", "entity": "asset_class", "id": 1, "fields": {"is_liability": true}}),
        ] {
            let err = preview(&c, "x", changes(json!([change.clone()])))
                .unwrap_err()
                .to_string();
            assert!(err.contains("goal sources"), "{change} -> {err}");
        }
        preview(&c, "x", changes(json!([{"op": "update", "entity": "product", "id": 1, "fields": {"currency": "EUR", "name": "Main"}}]))).unwrap();
    }

    #[test]
    fn a_revert_cant_put_a_source_on_a_product_in_another_currency() {
        let c = db();
        c.execute(
            "INSERT INTO goals (id, name, target, series, created_at) VALUES (1, 'G', '10', 'lime', 0)",
            [],
        )
        .unwrap();
        // A: the product's currency changed by a record, then a source added.
        let (b, _) = preview(&c, "x", changes(json!([{"op": "update", "entity": "product", "id": 1, "fields": {"currency": "USD"}}]))).unwrap();
        let usd = apply(&c, 1, None, "x", &b, 0).unwrap();
        c.execute(
            "INSERT INTO goal_sources (goal_id, product_id, amount) VALUES (1, 1, '1000')",
            [],
        )
        .unwrap();
        let currency: String = c
            .query_row("SELECT currency FROM goal_sources", [], |r| r.get(0))
            .unwrap();
        assert_eq!(currency, "USD");
        assert!(matches!(revert(&c, usd, 1), Err(RevertError::Conflict(_))));

        // B: a source deleted by a record, the currency changed, then the
        // record reverted.
        let (b, _) = preview(
            &c,
            "x",
            changes(json!([{"op": "delete", "entity": "goal_source", "id": 1}])),
        )
        .unwrap();
        let gone = apply(&c, 2, None, "x", &b, 0).unwrap();
        c.execute("UPDATE products SET currency = 'JPY' WHERE id = 1", [])
            .unwrap();
        assert!(matches!(revert(&c, gone, 1), Err(RevertError::Conflict(_))));
        assert_eq!(count(&c, "goal_sources"), 0);
        // In the same currency again, it comes back.
        c.execute("UPDATE products SET currency = 'USD' WHERE id = 1", [])
            .unwrap();
        revert(&c, gone, 2).unwrap();
        assert_eq!(count(&c, "goal_sources"), 1);
        // And the product's currency is held while it feeds the goal.
        assert!(
            c.execute("UPDATE products SET currency = 'EUR' WHERE id = 1", [])
                .is_err()
        );
    }

    #[test]
    fn a_goal_source_keeps_its_goal_and_product() {
        let err = parse_err(
            json!([{"op": "update", "entity": "goal_source", "id": 1, "fields": {"product": 3}}]),
        );
        assert!(err.contains("keeps its goal and product"), "{err}");
    }

    #[test]
    fn a_reused_id_is_not_mistaken_for_the_row_that_was_proposed() {
        let c = db();
        c.execute_batch(
            "INSERT INTO goals (id, name, target, series, created_at)
             VALUES (4, 'Kept', '10', 'lime', 0), (5, 'Old', '10', 'lime', 0)",
        )
        .unwrap();
        let (batch, _) = preview(
            &c,
            "x",
            changes(json!([
                {"op": "create", "entity": "goal", "fields": {"name": "Trip", "target": "900", "series": "lime"}},
                {"op": "update", "entity": "goal", "id": 5, "fields": {"target": "11"}},
            ])),
        )
        .unwrap();
        // Goal 5 goes away; the new goal will reuse its id.
        c.execute("DELETE FROM goals WHERE id = 5", []).unwrap();
        assert!(matches!(
            apply(&c, 1, None, "x", &batch, 0),
            Err(ApplyError::Stale(_))
        ));
        assert_eq!(count(&c, "goals"), 1);
    }

    #[test]
    fn a_row_pointed_to_must_not_change_either() {
        let c = db();
        let (batch, _) = preview(
            &c,
            "x",
            changes(json!([{"op": "update", "entity": "transaction", "id": 10, "fields": {"category": 2}}])),
        )
        .unwrap();
        // Category 2 is renamed meanwhile (or deleted and its id reused).
        c.execute("UPDATE categories SET name = 'Other' WHERE id = 2", [])
            .unwrap();
        let e = apply(&c, 1, None, "x", &batch, 0).unwrap_err();
        assert!(
            matches!(e, ApplyError::Stale(ref m) if m == "the category 2 it points to changed since this was proposed"),
            "{e}"
        );
    }

    #[test]
    fn a_category_keeps_the_kind_its_transactions_need() {
        let c = db();
        c.execute("UPDATE transactions SET category_id = 2 WHERE id = 10", [])
            .unwrap();
        let e = preview(
            &c,
            "x",
            changes(
                json!([{"op": "update", "entity": "category", "id": 3, "fields": {"kind": "expense"}},
                           {"op": "update", "entity": "transaction", "id": 10, "fields": {"category": 3}}]),
            ),
        );
        assert!(e.is_ok(), "moving them along with it is fine");
        // Sub-category 2, used by an expense, can't be made income on its own
        // (here the schema's trigger already refuses it, as its parent is an expense).
        let c = db();
        c.execute_batch(
            "INSERT INTO categories (id, name, kind, series) VALUES (4, 'Gifts', 'expense', 'coral');
             UPDATE transactions SET category_id = 4 WHERE id = 10;",
        )
        .unwrap();
        let e = preview(
            &c,
            "x",
            changes(json!([{"op": "update", "entity": "category", "id": 4, "fields": {"kind": "income"}}])),
        )
        .unwrap_err();
        assert!(e.to_string().contains("other kind use category 4"), "{e}");
    }

    #[test]
    fn an_empty_optional_line_is_null() {
        let c = changes(
            json!([{"op": "update", "entity": "transaction", "id": 1, "fields": {"transfer_group": " "}}]),
        );
        assert_eq!(c[0].values["transfer_group"], Value::Null);
    }

    #[test]
    fn a_row_changed_since_the_preview_stops_the_whole_batch() {
        let c = db();
        let (batch, _) = preview(
            &c,
            "x",
            changes(json!([
                {"op": "create", "entity": "goal", "fields": {"name": "Trip", "target": "900", "series": "lime"}},
                {"op": "delete", "entity": "transaction", "id": 10},
            ])),
        )
        .unwrap();
        c.execute(
            "UPDATE transactions SET description = 'edited' WHERE id = 10",
            [],
        )
        .unwrap();
        let e = apply(&c, 1, None, "x", &batch, 0).unwrap_err();
        assert!(
            matches!(e, ApplyError::Stale(ref m) if m == "transaction 10 changed since this was proposed")
        );
        assert_eq!(count(&c, "goals"), 0);
        assert_eq!(count(&c, "records"), 0);
    }

    #[test]
    fn revert_refuses_what_no_longer_fits_the_ledger() {
        let c = db();
        c.execute(
            "INSERT INTO categories (id, name, kind, series) VALUES (30, 'Gifts', 'expense', 'lime')",
            [],
        )
        .unwrap();
        let (batch, _) = preview(
            &c,
            "x",
            changes(json!([
                {"op": "update", "entity": "category", "id": 30, "fields": {"kind": "income"}},
            ])),
        )
        .unwrap();
        let record = apply(&c, 1, None, "x", &batch, 0).unwrap();
        c.execute(
            "INSERT INTO transactions (product_id, date, amount, description, kind, category_id, created_at)
             VALUES (1, '2026-11-05', '50', 'Present', 'income', 30, 0)",
            [],
        )
        .unwrap();
        let e = revert(&c, record, 1).unwrap_err();
        assert!(
            matches!(e, RevertError::Conflict(ref m) if m.contains("category 30 can't be put back")),
            "{e}"
        );
        let kind: String = c
            .query_row("SELECT kind FROM categories WHERE id = 30", [], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(kind, "income");
    }

    #[test]
    fn revert_refuses_to_lose_later_changes() {
        let c = db();
        let (batch, _) = preview(
            &c,
            "x",
            changes(json!([
                {"op": "create", "entity": "category", "ref": "c", "fields": {"name": "Pets", "kind": "expense", "series": "coral"}},
                {"op": "delete", "entity": "transaction", "id": 10},
            ])),
        )
        .unwrap();
        let record = apply(&c, 1, None, "x", &batch, 0).unwrap();
        let pets: i64 = c
            .query_row("SELECT id FROM categories WHERE name = 'Pets'", [], |r| {
                r.get(0)
            })
            .unwrap();
        c.execute(
            "INSERT INTO transactions (product_id, date, amount, description, kind, category_id, created_at)
             VALUES (1, '2026-11-05', '-5', 'Vet', 'expense', ?1, 0)",
            [pets],
        )
        .unwrap();
        let e = revert(&c, record, 1).unwrap_err();
        assert!(
            matches!(e, RevertError::Conflict(ref m) if m.contains("transactions still belong")),
            "{e}"
        );
        // Nothing was half undone: the deleted transaction is still gone.
        assert_eq!(count(&c, "transactions"), 1);
        // Strata-style records (no row-by-row data) aren't revertable here.
        c.execute(
            "INSERT INTO records (id, at, summary) VALUES (50, 0, 'import')",
            [],
        )
        .unwrap();
        assert!(matches!(revert(&c, 50, 1), Err(RevertError::NotRevertable)));
        assert!(matches!(revert(&c, 51, 1), Err(RevertError::NotFound)));
    }
}
