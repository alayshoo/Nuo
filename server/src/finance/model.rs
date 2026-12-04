//! Value types shared by the schema, the Strata import and (later) the tools.
//! Each enum is stored as its lowercase name.

use serde::{Deserialize, Serialize};

macro_rules! text_enum {
    ($(#[$meta:meta])* $name:ident { $($variant:ident = $text:literal),+ $(,)? }) => {
        $(#[$meta])*
        #[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
        #[serde(rename_all = "lowercase")]
        pub enum $name { $($variant),+ }

        impl $name {
            pub const ALL: &'static [$name] = &[$($name::$variant),+];

            pub fn as_str(self) -> &'static str {
                match self { $($name::$variant => $text),+ }
            }

            /// Parse a name in any letter case (Strata stores `BANK`, Nuo `bank`).
            pub fn parse(name: &str) -> Option<$name> {
                $name::ALL.iter().copied().find(|v| v.as_str().eq_ignore_ascii_case(name))
            }
        }
    };
}

text_enum!(
    /// What kind of place holds products.
    InstitutionType {
        Bank = "bank",
        Broker = "broker",
        Exchange = "exchange",
        Wallet = "wallet",
        Employer = "employer",
        Pension = "pension",
        Insurance = "insurance",
        Other = "other",
    }
);

text_enum!(
    /// Whether a category is for money going out or coming in.
    FlowKind {
        Expense = "expense",
        Income = "income",
    }
);

text_enum!(
    /// What a transaction means. Only expenses and income take a category.
    TxKind {
        Expense = "expense",
        Income = "income",
        Transfer = "transfer",
        Trade = "trade",
        Dividend = "dividend",
        Interest = "interest",
        Fee = "fee",
    }
);

text_enum!(
    /// The app's chart palette, in its colour-blind-safe order (`Series.kt`).
    Series {
        Teal = "teal",
        Saffron = "saffron",
        Magenta = "magenta",
        Violet = "violet",
        Jade = "jade",
        Cobalt = "cobalt",
        Lime = "lime",
        Coral = "coral",
    }
);

/// A snapshot row as stored, also the shape kept in `records.revert_json`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct SnapshotRow {
    pub id: i64,
    pub product_id: i64,
    pub date: String,
    pub value: String,
    pub quantity: Option<String>,
    pub unit_price: Option<String>,
    pub note: String,
    pub record_id: Option<i64>,
}

/// What reverting a record puts back besides removing the rows it added.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct RecordRevert {
    #[serde(default)]
    pub edited_snapshots: Vec<SnapshotRow>,
    #[serde(default)]
    pub deleted_snapshots: Vec<SnapshotRow>,
}
