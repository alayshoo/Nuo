//! Finance vault schema.
//!
//! Conventions: amounts, values, quantities and rates are exact decimals
//! stored as TEXT (never floats); dates are TEXT `YYYY-MM-DD`; timestamps are
//! INTEGER milliseconds since the epoch; enums are lowercase TEXT.

/// Applied in order by the vault; never edit one that has shipped, add a new one.
pub const MIGRATIONS: &[&str] = &[
    "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    LEDGER,
    GOALS,
];

const LEDGER: &str = "
CREATE TABLE institutions (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    type TEXT NOT NULL CHECK (type IN ('bank','broker','exchange','wallet','employer','pension','insurance','other')),
    notes TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL
);

CREATE TABLE asset_classes (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    series TEXT NOT NULL CHECK (series IN ('teal','saffron','magenta','violet','jade','cobalt','lime','coral')),
    is_liability INTEGER NOT NULL DEFAULT 0 CHECK (is_liability IN (0, 1)),
    sort_order INTEGER NOT NULL DEFAULT 0
);

-- Top-level categories carry a colour; sub-categories (one level deep) share
-- their parent's colour and kind.
CREATE TABLE categories (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('expense','income')),
    series TEXT CHECK (series IN ('teal','saffron','magenta','violet','jade','cobalt','lime','coral')),
    parent_id INTEGER REFERENCES categories (id) ON DELETE RESTRICT,
    CHECK ((parent_id IS NULL) = (series IS NOT NULL))
);
CREATE UNIQUE INDEX categories_name ON categories (ifnull(parent_id, 0), name);
CREATE INDEX categories_parent ON categories (parent_id);

CREATE TRIGGER categories_sub_check_insert BEFORE INSERT ON categories
WHEN NEW.parent_id IS NOT NULL BEGIN
    SELECT RAISE(ABORT, 'parent must be a top-level category of the same kind')
    WHERE NOT EXISTS (SELECT 1 FROM categories
                      WHERE id = NEW.parent_id AND parent_id IS NULL AND kind = NEW.kind);
END;
CREATE TRIGGER categories_sub_check_update BEFORE UPDATE OF parent_id, kind ON categories
WHEN NEW.parent_id IS NOT NULL BEGIN
    SELECT RAISE(ABORT, 'parent must be a top-level category of the same kind')
    WHERE NOT EXISTS (SELECT 1 FROM categories
                      WHERE id = NEW.parent_id AND parent_id IS NULL AND kind = NEW.kind);
END;
CREATE TRIGGER categories_parent_keeps_subs BEFORE UPDATE OF parent_id, kind ON categories
WHEN EXISTS (SELECT 1 FROM categories WHERE parent_id = NEW.id)
     AND (NEW.parent_id IS NOT NULL OR NEW.kind IS NOT OLD.kind) BEGIN
    SELECT RAISE(ABORT, 'a category with sub-categories must stay top-level and keep its kind');
END;

-- Every change the model made, so it can be reviewed and reverted as a unit.
CREATE TABLE records (
    id INTEGER PRIMARY KEY,
    at INTEGER NOT NULL,
    summary TEXT NOT NULL,
    -- The chat or the documents it worked from.
    source TEXT NOT NULL DEFAULT '',
    chat_id INTEGER,
    reverted_at INTEGER,
    -- Recorded rows it edited or removed, as they were before (RecordRevert JSON).
    revert_json TEXT
);

CREATE TABLE products (
    id INTEGER PRIMARY KEY,
    institution_id INTEGER NOT NULL REFERENCES institutions (id) ON DELETE RESTRICT,
    asset_class_id INTEGER NOT NULL REFERENCES asset_classes (id) ON DELETE RESTRICT,
    name TEXT NOT NULL,
    currency TEXT NOT NULL CHECK (length(currency) = 3 AND currency = upper(currency)),
    identifier TEXT NOT NULL DEFAULT '',
    archived INTEGER NOT NULL DEFAULT 0 CHECK (archived IN (0, 1)),
    record_id INTEGER REFERENCES records (id) ON DELETE SET NULL,
    created_at INTEGER NOT NULL
);
CREATE INDEX products_institution ON products (institution_id);
CREATE INDEX products_asset_class ON products (asset_class_id);
CREATE INDEX products_record ON products (record_id);

-- A product's value on a date: exact on that date. Liabilities store what is owed as a positive number.
CREATE TABLE snapshots (
    id INTEGER PRIMARY KEY,
    product_id INTEGER NOT NULL REFERENCES products (id) ON DELETE CASCADE,
    date TEXT NOT NULL,
    value TEXT NOT NULL,
    quantity TEXT,
    unit_price TEXT,
    note TEXT NOT NULL DEFAULT '',
    record_id INTEGER REFERENCES records (id) ON DELETE SET NULL,
    UNIQUE (product_id, date)
);
CREATE INDEX snapshots_record ON snapshots (record_id);

CREATE TABLE transactions (
    id INTEGER PRIMARY KEY,
    product_id INTEGER NOT NULL REFERENCES products (id) ON DELETE CASCADE,
    date TEXT NOT NULL,
    -- Signed, in the product's currency, from the product's point of view.
    amount TEXT NOT NULL,
    description TEXT NOT NULL,
    counterparty TEXT NOT NULL DEFAULT '',
    kind TEXT NOT NULL CHECK (kind IN ('expense','income','transfer','trade','dividend','interest','fee')),
    -- The most specific category: a sub-category where one fits.
    category_id INTEGER REFERENCES categories (id) ON DELETE SET NULL,
    -- Shared by the legs of one transfer or trade.
    transfer_group TEXT,
    -- Units bought (+) or sold (-) on the security leg of a trade.
    quantity TEXT,
    -- Rate the institution applied, units of this currency per 1 EUR.
    fx_rate TEXT,
    record_id INTEGER REFERENCES records (id) ON DELETE SET NULL,
    created_at INTEGER NOT NULL,
    CHECK (category_id IS NULL OR kind IN ('expense','income'))
);
CREATE INDEX transactions_product ON transactions (product_id);
CREATE INDEX transactions_date ON transactions (date);
CREATE INDEX transactions_category ON transactions (category_id);
CREATE INDEX transactions_transfer_group ON transactions (transfer_group);
CREATE INDEX transactions_record ON transactions (record_id);
";

/// What the user is saving towards: a price and what is put aside so far.
/// Not part of the ledger proper: a Strata import (replace included) leaves
/// goals alone.
const GOALS: &str = "
CREATE TABLE goals (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL CHECK (length(name) > 0),
    -- Decimals, like every amount; target > 0 and saved >= 0 are checked on write.
    target TEXT NOT NULL,
    saved TEXT NOT NULL DEFAULT '0',
    currency TEXT NOT NULL DEFAULT 'EUR' CHECK (length(currency) = 3 AND currency = upper(currency)),
    series TEXT NOT NULL CHECK (series IN ('teal','saffron','magenta','violet','jade','cobalt','lime','coral')),
    created_at INTEGER NOT NULL
);
";

/// Ledger tables in an order that respects foreign keys when inserting
/// (reverse it to delete).
pub const LEDGER_TABLES: &[&str] = &[
    "institutions",
    "asset_classes",
    "categories",
    "records",
    "products",
    "snapshots",
    "transactions",
];
