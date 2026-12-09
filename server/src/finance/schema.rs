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
    VIEWS,
    // The proposal a record was made from (one record per proposal, kept so
    // by the approval itself: ids can restart if the chat vault is made anew).
    "ALTER TABLE records ADD COLUMN proposal_id INTEGER;
     CREATE INDEX records_proposal ON records (proposal_id);",
    GOAL_SOURCES_AND_FX,
    GOAL_SOURCE_UNITS,
    HELD,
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

/// Joins the model would otherwise write again and again (and sometimes
/// get wrong), for its read-only queries. Nothing in the server reads them.
const VIEWS: &str = "
CREATE VIEW v_categories AS
SELECT c.id, c.name, c.kind, coalesce(c.series, p.series) AS series,
       c.parent_id, p.name AS parent_name,
       CASE WHEN p.id IS NULL THEN c.name ELSE p.name || ' › ' || c.name END AS full_name
FROM categories c LEFT JOIN categories p ON p.id = c.parent_id;

CREATE VIEW v_products AS
SELECT p.id, p.name, p.institution_id, i.name AS institution, i.type AS institution_type,
       p.asset_class_id, a.name AS asset_class, a.is_liability,
       p.currency, p.identifier, p.archived, p.record_id
FROM products p
JOIN institutions i ON i.id = p.institution_id
JOIN asset_classes a ON a.id = p.asset_class_id;

CREATE VIEW v_transactions AS
SELECT t.id, t.date, t.amount, t.description, t.counterparty, t.kind,
       t.product_id, p.name AS product, i.name AS institution, p.currency,
       t.category_id, c.name AS category, pc.name AS parent_category,
       coalesce(pc.id, c.id) AS top_category_id, coalesce(pc.name, c.name) AS top_category,
       t.transfer_group, t.quantity, t.fx_rate, t.record_id
FROM transactions t
JOIN products p ON p.id = t.product_id
JOIN institutions i ON i.id = p.institution_id
LEFT JOIN categories c ON c.id = t.category_id
LEFT JOIN categories pc ON pc.id = c.parent_id;

CREATE VIEW v_latest_snapshots AS
SELECT s.product_id, vp.name AS product, vp.institution, vp.asset_class, vp.is_liability,
       vp.currency, vp.archived, s.date, s.value,
       CASE WHEN vp.is_liability = 0 OR CAST(s.value AS REAL) = 0 THEN s.value
            WHEN substr(s.value, 1, 1) = '-' THEN substr(s.value, 2)
            ELSE '-' || s.value END AS signed_value,
       s.quantity, s.unit_price
FROM snapshots s
JOIN v_products vp ON vp.id = s.product_id
WHERE s.date = (SELECT max(date) FROM snapshots s2 WHERE s2.product_id = s.product_id);
";

/// Goals fed by products instead of a typed-in `saved`, and the European
/// Central Bank's daily exchange rates. A source's `amount` is in its
/// product's currency; what a goal has saved is worked out on reading.
const GOAL_SOURCES_AND_FX: &str = "
ALTER TABLE goals DROP COLUMN saved;

-- How much of a product is put towards a goal, as it stands now (no
-- history): one row per goal and product, amount > 0 (checked on write).
CREATE TABLE goal_sources (
    id INTEGER PRIMARY KEY,
    goal_id INTEGER NOT NULL REFERENCES goals (id) ON DELETE CASCADE,
    product_id INTEGER NOT NULL REFERENCES products (id) ON DELETE CASCADE,
    amount TEXT NOT NULL,
    -- The product's currency, which `amount` is in: filled in when written,
    -- so a row put back (reverting a record) can't land on a product whose
    -- currency has changed since.
    currency TEXT,
    UNIQUE (goal_id, product_id)
);
CREATE INDEX goal_sources_product ON goal_sources (product_id);

CREATE TRIGGER goal_sources_currency_check BEFORE INSERT ON goal_sources
WHEN NEW.currency IS NOT NULL
     AND EXISTS (SELECT 1 FROM products WHERE id = NEW.product_id)
     AND NEW.currency IS NOT (SELECT currency FROM products WHERE id = NEW.product_id) BEGIN
    SELECT RAISE(ABORT, 'this goal source was in another currency than its product is now');
END;
CREATE TRIGGER goal_sources_currency_fill AFTER INSERT ON goal_sources
WHEN NEW.currency IS NULL BEGIN
    UPDATE goal_sources SET currency = (SELECT currency FROM products WHERE id = NEW.product_id)
    WHERE id = NEW.id;
END;
CREATE TRIGGER goal_sources_currency_fixed BEFORE UPDATE OF product_id, currency ON goal_sources
WHEN NEW.product_id IS NOT OLD.product_id
     OR (OLD.currency IS NOT NULL AND NEW.currency IS NOT OLD.currency) BEGIN
    SELECT RAISE(ABORT, 'a goal source keeps its product and currency');
END;
-- A source's amount is in its product's currency, so that can't change
-- under it.
CREATE TRIGGER products_currency_feeds_goals BEFORE UPDATE OF currency ON products
WHEN NEW.currency IS NOT OLD.currency
     AND EXISTS (SELECT 1 FROM goal_sources WHERE product_id = NEW.id) BEGIN
    SELECT RAISE(ABORT, 'a product that feeds goals keeps its currency: delete its goal sources first');
END;

-- Units of `currency` per 1 EUR on `date` (a working day; none on weekends
-- and holidays, when the last one before holds). From Frankfurter.
CREATE TABLE fx_rates (
    date TEXT NOT NULL,
    currency TEXT NOT NULL CHECK (length(currency) = 3 AND currency = upper(currency)),
    rate TEXT NOT NULL,
    PRIMARY KEY (currency, date)
) WITHOUT ROWID;

-- The latest rate for each currency, EUR included (1).
CREATE VIEW v_fx_latest AS
SELECT f.currency, f.rate, f.date FROM fx_rates f
WHERE f.date = (SELECT max(date) FROM fx_rates f2 WHERE f2.currency = f.currency)
UNION ALL
SELECT 'EUR', '1', (SELECT max(date) FROM fx_rates);

DROP VIEW v_latest_snapshots;
CREATE VIEW v_latest_snapshots AS
SELECT s.product_id, vp.name AS product, vp.institution, vp.asset_class, vp.is_liability,
       vp.currency, vp.archived, s.date, s.value,
       CASE WHEN vp.is_liability = 0 OR CAST(s.value AS REAL) = 0 THEN s.value
            WHEN substr(s.value, 1, 1) = '-' THEN substr(s.value, 2)
            ELSE '-' || s.value END AS signed_value,
       s.quantity, s.unit_price,
       fx.rate AS eur_rate,
       round((CASE WHEN vp.is_liability = 1 THEN -1 ELSE 1 END) * CAST(s.value AS REAL)
             / CAST(fx.rate AS REAL), 2) AS signed_value_eur
FROM snapshots s
JOIN v_products vp ON vp.id = s.product_id
LEFT JOIN v_fx_latest fx ON fx.currency = vp.currency
WHERE s.date = (SELECT max(date) FROM snapshots s2 WHERE s2.product_id = s.product_id);

CREATE VIEW v_goal_sources AS
SELECT gs.id, gs.goal_id, g.name AS goal, g.currency AS goal_currency,
       gs.product_id, vp.name AS product, vp.institution, vp.currency, gs.amount
FROM goal_sources gs
JOIN goals g ON g.id = gs.goal_id
JOIN v_products vp ON vp.id = gs.product_id;

-- Per product that feeds goals: what is committed against its latest value.
CREATE VIEW v_commitments AS
SELECT gs.product_id, vp.name AS product, vp.institution, vp.currency,
       count(*) AS goals, round(total(CAST(gs.amount AS REAL)), 2) AS committed,
       ls.value AS value, ls.date AS value_date,
       -- In cents, so floating-point sums don't flag an exact commitment.
       ls.value IS NOT NULL
         AND round(total(CAST(gs.amount AS REAL)) * 100) > round(CAST(ls.value AS REAL) * 100)
         AS over_committed
FROM goal_sources gs
JOIN v_products vp ON vp.id = gs.product_id
LEFT JOIN v_latest_snapshots ls ON ls.product_id = gs.product_id
GROUP BY gs.product_id;
";

/// A goal source can commit units of a product (shares, fund units) instead
/// of an amount: what it is worth then floats with the product's price.
const GOAL_SOURCE_UNITS: &str = "
-- Units of the product committed, or NULL for a fixed `amount`. With units,
-- the source is worth units × the latest unit price (see v_unit_prices), and
-- `amount` keeps what they were worth when last set, for a product with no
-- snapshot that has a quantity.
ALTER TABLE goal_sources ADD COLUMN units TEXT;

-- Each product's latest price per unit: the value over the quantity of its
-- latest snapshot that has a quantity, when that comes out above 0.
CREATE VIEW v_unit_prices AS
SELECT s.product_id, s.date, CAST(s.value AS REAL) / CAST(s.quantity AS REAL) AS price
FROM snapshots s
WHERE CAST(s.quantity AS REAL) <> 0
  AND s.date = (SELECT max(date) FROM snapshots s2
                WHERE s2.product_id = s.product_id AND CAST(s2.quantity AS REAL) <> 0)
  AND CAST(s.value AS REAL) / CAST(s.quantity AS REAL) > 0;

DROP VIEW v_goal_sources;
CREATE VIEW v_goal_sources AS
SELECT gs.id, gs.goal_id, g.name AS goal, g.currency AS goal_currency,
       gs.product_id, vp.name AS product, vp.institution, vp.currency, gs.amount, gs.units,
       CASE WHEN gs.units IS NOT NULL AND up.price IS NOT NULL
            THEN round(CAST(gs.units AS REAL) * up.price, 2)
            ELSE CAST(gs.amount AS REAL) END AS current_amount
FROM goal_sources gs
JOIN goals g ON g.id = gs.goal_id
JOIN v_products vp ON vp.id = gs.product_id
LEFT JOIN v_unit_prices up ON up.product_id = gs.product_id;

DROP VIEW v_commitments;
CREATE VIEW v_commitments AS
SELECT gs.product_id, vp.name AS product, vp.institution, vp.currency,
       count(*) AS goals, round(total(gs.current_amount), 2) AS committed,
       ls.value AS value, ls.date AS value_date,
       -- In cents, so floating-point sums don't flag an exact commitment.
       ls.value IS NOT NULL
         AND round(total(gs.current_amount) * 100) > round(CAST(ls.value AS REAL) * 100)
         AS over_committed
FROM v_goal_sources gs
JOIN v_products vp ON vp.id = gs.product_id
LEFT JOIN v_latest_snapshots ls ON ls.product_id = gs.product_id
GROUP BY gs.product_id;
";

/// What each product holds today, as the app values it (`valuation.rs`):
/// its latest snapshot rolled on by the transactions since, so a sale after
/// a snapshot counts; holdings roll on units at the latest known price, a
/// trade's included. Goals are checked against it instead of the latest
/// snapshot alone.
const HELD: &str = "
-- Products counted in units: a snapshot carries units, or there are no
-- snapshots and a trade does.
CREATE VIEW v_in_units AS
SELECT p.id AS product_id
FROM products p
WHERE EXISTS (SELECT 1 FROM snapshots s WHERE s.product_id = p.id AND s.quantity IS NOT NULL)
   OR (NOT EXISTS (SELECT 1 FROM snapshots s WHERE s.product_id = p.id)
       AND EXISTS (SELECT 1 FROM transactions t
                   WHERE t.product_id = p.id AND CAST(t.quantity AS REAL) <> 0));

-- Every price per unit on record for a holding: a snapshot's value over its
-- units (over the units held that day, for one without them), or a trade's
-- amount over its units. `ord` orders a day: units leaving, units arriving,
-- then the balance; `tx_id` orders trades alike on one day, as entered (as
-- the app and the server take the last of them).
CREATE INDEX transactions_product_date ON transactions (product_id, date);

CREATE VIEW v_price_points AS
SELECT s.product_id, s.date, 2 AS ord, NULL AS tx_id, CAST(s.value AS REAL) / CAST(s.quantity AS REAL) AS price
FROM snapshots s
WHERE CAST(s.quantity AS REAL) <> 0
UNION ALL
SELECT product_id, date, 2, NULL, value / units FROM (
    SELECT s.product_id, s.date, CAST(s.value AS REAL) AS value,
           coalesce(
               (SELECT CAST(q.quantity AS REAL)
                       + (SELECT total(CAST(t.quantity AS REAL)) FROM transactions t
                          WHERE t.product_id = q.product_id AND t.date > q.date AND t.date <= s.date)
                FROM snapshots q
                WHERE q.product_id = s.product_id AND q.quantity IS NOT NULL AND q.date < s.date
                ORDER BY q.date DESC LIMIT 1),
               (SELECT CAST(q.quantity AS REAL)
                       - (SELECT total(CAST(t.quantity AS REAL)) FROM transactions t
                          WHERE t.product_id = q.product_id AND t.date > s.date AND t.date <= q.date)
                FROM snapshots q
                WHERE q.product_id = s.product_id AND q.quantity IS NOT NULL AND q.date > s.date
                ORDER BY q.date LIMIT 1)) AS units
    FROM snapshots s
    WHERE s.quantity IS NULL AND s.product_id IN (SELECT product_id FROM v_in_units))
WHERE units <> 0
UNION ALL
SELECT t.product_id, t.date, CASE WHEN CAST(t.quantity AS REAL) < 0 THEN 0 ELSE 1 END, t.id,
       abs(CAST(t.amount AS REAL) / CAST(t.quantity AS REAL))
FROM transactions t
WHERE CAST(t.quantity AS REAL) <> 0 AND CAST(t.amount AS REAL) <> 0
  AND t.product_id IN (SELECT product_id FROM v_in_units);

-- Each holding's price per unit today, when above 0: the latest on record,
-- or the first one when every price is still to come.
DROP VIEW v_unit_prices;
CREATE VIEW v_unit_prices AS
SELECT product_id, date, price FROM (
    SELECT product_id, date, price,
           row_number() OVER (
               PARTITION BY product_id
               ORDER BY date <= today DESC,
                        CASE WHEN date <= today THEN date END DESC,
                        CASE WHEN date <= today THEN ord END DESC,
                        CASE WHEN date <= today THEN tx_id END DESC,
                        date, ord, tx_id) AS n
    FROM v_price_points, (SELECT date('now', 'localtime') AS today))
WHERE n = 1 AND price > 0;

-- What each product holds today, in its own currency, rounded to the cent;
-- `value_date` is the last day on record behind it. NULL before anything is
-- on record, or for a holding nothing prices.
CREATE VIEW v_held AS
WITH today AS (SELECT date('now', 'localtime') AS d),
base AS (
    SELECT p.id AS product_id, a.is_liability,
           p.id IN (SELECT product_id FROM v_in_units) AS in_units,
           (SELECT max(date) FROM (
                SELECT date FROM snapshots WHERE product_id = p.id AND date <= (SELECT d FROM today)
                UNION ALL
                SELECT date FROM transactions WHERE product_id = p.id AND date <= (SELECT d FROM today)))
               AS value_date
    FROM products p JOIN asset_classes a ON a.id = p.asset_class_id
),
measured AS (
    SELECT b.*,
        -- Money: the latest balance plus the flows since; else the next one
        -- less the flows before it; else the flows alone.
        coalesce(
            (SELECT CAST(s.value AS REAL)
                    + (SELECT total(CASE WHEN b.is_liability THEN -CAST(t.amount AS REAL) ELSE CAST(t.amount AS REAL) END)
                       FROM transactions t
                       WHERE t.product_id = b.product_id AND t.date > s.date AND t.date <= (SELECT d FROM today))
             FROM snapshots s WHERE s.product_id = b.product_id AND s.date <= (SELECT d FROM today)
             ORDER BY s.date DESC LIMIT 1),
            (SELECT CAST(s.value AS REAL)
                    - (SELECT total(CASE WHEN b.is_liability THEN -CAST(t.amount AS REAL) ELSE CAST(t.amount AS REAL) END)
                       FROM transactions t
                       WHERE t.product_id = b.product_id AND t.date > (SELECT d FROM today) AND t.date <= s.date)
             FROM snapshots s WHERE s.product_id = b.product_id AND s.date > (SELECT d FROM today)
             ORDER BY s.date LIMIT 1),
            (SELECT total(CASE WHEN b.is_liability THEN -CAST(t.amount AS REAL) ELSE CAST(t.amount AS REAL) END)
             FROM transactions t WHERE t.product_id = b.product_id AND t.date <= (SELECT d FROM today))
        ) AS money,
        -- Units the same way, from the snapshots that carry them.
        coalesce(
            (SELECT CAST(s.quantity AS REAL)
                    + (SELECT total(CAST(t.quantity AS REAL)) FROM transactions t
                       WHERE t.product_id = b.product_id AND t.date > s.date AND t.date <= (SELECT d FROM today))
             FROM snapshots s
             WHERE s.product_id = b.product_id AND s.quantity IS NOT NULL AND s.date <= (SELECT d FROM today)
             ORDER BY s.date DESC LIMIT 1),
            (SELECT CAST(s.quantity AS REAL)
                    - (SELECT total(CAST(t.quantity AS REAL)) FROM transactions t
                       WHERE t.product_id = b.product_id AND t.date > (SELECT d FROM today) AND t.date <= s.date)
             FROM snapshots s
             WHERE s.product_id = b.product_id AND s.quantity IS NOT NULL AND s.date > (SELECT d FROM today)
             ORDER BY s.date LIMIT 1),
            -- A holding sold before the ledger saw it bought opens with the
            -- least that keeps it at or above zero units at the end of each day.
            (SELECT total(CAST(t.quantity AS REAL)) FROM transactions t
             WHERE t.product_id = b.product_id AND t.date <= (SELECT d FROM today))
            - (SELECT min(0, coalesce(min(c), 0)) FROM (
                   SELECT sum(dq) OVER (ORDER BY date) AS c FROM (
                       SELECT date, total(CAST(quantity AS REAL)) AS dq FROM transactions
                       WHERE product_id = b.product_id GROUP BY date)))
        ) AS units
    FROM base b
)
SELECT m.product_id,
       CASE WHEN m.value_date IS NULL THEN NULL
            WHEN NOT m.in_units THEN round(m.money, 2)
            WHEN round(m.units, 9) = 0 THEN 0.0
            ELSE round(m.units * up.price, 2) END AS value,
       m.value_date,
       CASE WHEN m.in_units THEN m.units END AS units
FROM measured m
-- The latest price as it is, below 0 too (an account worth less than nothing
-- is valued so, as the app does); v_unit_prices keeps only prices above 0.
LEFT JOIN (
    SELECT product_id, price FROM (
        SELECT product_id, price,
               row_number() OVER (
                   PARTITION BY product_id
                   ORDER BY date <= today DESC,
                            CASE WHEN date <= today THEN date END DESC,
                            CASE WHEN date <= today THEN ord END DESC,
                            CASE WHEN date <= today THEN tx_id END DESC,
                            date, ord, tx_id) AS n
        FROM v_price_points, (SELECT date('now', 'localtime') AS today))
    WHERE n = 1) up ON up.product_id = m.product_id;

DROP VIEW v_commitments;
CREATE VIEW v_commitments AS
SELECT gs.product_id, vp.name AS product, vp.institution, vp.currency,
       count(*) AS goals, round(total(gs.worth), 2) AS committed,
       h.value AS value, h.value_date AS value_date,
       -- Summed before rounding, so units split between goals add up to what
       -- the product holds; in cents, so floating-point sums don't flag an
       -- exact commitment.
       h.value IS NOT NULL
         AND round(total(gs.worth) * 100) > round(h.value * 100)
         AS over_committed
FROM (SELECT g.product_id,
             CASE WHEN g.units IS NOT NULL AND up.price IS NOT NULL
                  THEN CAST(g.units AS REAL) * up.price
                  ELSE CAST(g.amount AS REAL) END AS worth
      FROM goal_sources g
      LEFT JOIN v_unit_prices up ON up.product_id = g.product_id) gs
JOIN v_products vp ON vp.id = gs.product_id
LEFT JOIN v_held h ON h.product_id = gs.product_id
GROUP BY gs.product_id;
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
