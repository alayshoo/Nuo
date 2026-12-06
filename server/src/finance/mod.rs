//! The finance ledger, carried over from Strata-V2 with the changes the Nuo
//! app made (see `android/.../finance/Ledger.kt`): institutions instead of
//! sources, categories with one level of sub-categories, records instead of
//! imports, and the app's eight-hue chart palette.

pub mod goals;
pub mod ledger;
pub mod model;
pub mod schema;
pub mod strata;
