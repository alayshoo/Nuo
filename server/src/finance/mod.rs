//! The finance ledger, carried over from Strata-V2 with the changes the Nuo
//! app made (see `android/.../finance/Ledger.kt`): institutions instead of
//! sources, categories with one level of sub-categories, records instead of
//! imports, and the app's eight-hue chart palette.

pub mod changes;
pub mod fx;
pub mod goals;
pub mod holdings;
pub mod ledger;
pub mod model;
pub mod schema;
pub mod strata;
pub mod valuation;

/// An empty finance database with every migration, for tests.
#[cfg(test)]
pub(crate) fn test_db() -> rusqlite::Connection {
    let c = rusqlite::Connection::open_in_memory().unwrap();
    c.execute_batch("PRAGMA foreign_keys = ON").unwrap();
    for m in schema::MIGRATIONS {
        c.execute_batch(m).unwrap();
    }
    c
}
