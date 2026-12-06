//! Settings the phone sets: the OpenRouter API key and the models the agent
//! uses. They live in their own vault, so the key is encrypted at rest and
//! in memory only while the vaults are unlocked. The server's config file
//! sets neither.

use rusqlite::{Connection, OptionalExtension, params};
use secrecy::SecretString;
use serde::{Deserialize, Deserializer, Serialize};

pub const MIGRATIONS: &[&str] = &["CREATE TABLE settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL,
    updated_at INTEGER NOT NULL
)"];

const OPENROUTER_API_KEY: &str = "openrouter_api_key";
const CHAT_MODEL: &str = "chat_model";
const TITLE_MODEL: &str = "title_model";

/// Everything stored, the key included: for building the agent, never sent.
#[derive(Debug, Default, Clone)]
pub struct Settings {
    pub openrouter_api_key: Option<SecretString>,
    /// The model chat turns use. Chat is off until this and the key are set.
    pub chat_model: Option<String>,
    /// The model that names new conversations; the chat model if unset.
    pub title_model: Option<String>,
}

/// What the phone sees: whether a key is set, never the key.
#[derive(Debug, Serialize, PartialEq)]
pub struct SettingsView {
    pub openrouter_api_key_set: bool,
    pub chat_model: Option<String>,
    pub title_model: Option<String>,
}

impl Settings {
    pub fn view(&self) -> SettingsView {
        SettingsView {
            openrouter_api_key_set: self.openrouter_api_key.is_some(),
            chat_model: self.chat_model.clone(),
            title_model: self.title_model.clone(),
        }
    }
}

/// A change from the phone. A field left out stays as it is; `null` clears it.
#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct SettingsChange {
    #[serde(default, deserialize_with = "present")]
    pub openrouter_api_key: Option<Option<SecretString>>,
    #[serde(default, deserialize_with = "present")]
    pub chat_model: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub title_model: Option<Option<String>>,
}

/// Tells a field set to `null` (Some(None)) from one left out (None).
fn present<'de, T: Deserialize<'de>, D: Deserializer<'de>>(
    d: D,
) -> Result<Option<Option<T>>, D::Error> {
    Option::<T>::deserialize(d).map(Some)
}

/// Why a change was refused; names the field, never echoes the key.
#[derive(Debug, thiserror::Error)]
pub enum SettingsError {
    #[error("{0}")]
    Invalid(&'static str),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

pub fn load(conn: &Connection) -> rusqlite::Result<Settings> {
    Ok(Settings {
        openrouter_api_key: get(conn, OPENROUTER_API_KEY)?.map(SecretString::from),
        chat_model: get(conn, CHAT_MODEL)?,
        title_model: get(conn, TITLE_MODEL)?,
    })
}

/// Check every field, then write them in one transaction: a refused change
/// changes nothing.
pub fn apply(
    conn: &Connection,
    change: SettingsChange,
    now: i64,
) -> Result<Settings, SettingsError> {
    use secrecy::ExposeSecret;
    let mut writes: Vec<(&str, Option<String>)> = Vec::new();
    if let Some(key) = change.openrouter_api_key {
        let key = key.map(|k| k.expose_secret().trim().to_string());
        if let Some(k) = &key
            && (k.is_empty() || k.len() > 500 || !k.bytes().all(|b| b.is_ascii_graphic()))
        {
            return Err(SettingsError::Invalid(
                "openrouter_api_key must be the key as OpenRouter shows it",
            ));
        }
        writes.push((OPENROUTER_API_KEY, key));
    }
    for (name, value, what) in [
        (
            CHAT_MODEL,
            change.chat_model,
            "chat_model must be an OpenRouter model id",
        ),
        (
            TITLE_MODEL,
            change.title_model,
            "title_model must be an OpenRouter model id",
        ),
    ] {
        if let Some(v) = value {
            let v = v.map(|m| m.trim().to_string());
            if v.as_deref().is_some_and(|m| !valid_model_id(m)) {
                return Err(SettingsError::Invalid(what));
            }
            writes.push((name, v));
        }
    }
    let tx = conn.unchecked_transaction()?;
    for (name, value) in writes {
        match value {
            Some(v) => tx.execute(
                "INSERT INTO settings (key, value, updated_at) VALUES (?1, ?2, ?3)
                 ON CONFLICT (key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at",
                params![name, v, now],
            )?,
            None => tx.execute("DELETE FROM settings WHERE key = ?1", [name])?,
        };
    }
    tx.commit()?;
    Ok(load(conn)?)
}

/// OpenRouter ids look like `provider/model-name`, sometimes with a
/// `:variant` suffix.
fn valid_model_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 200
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"/._:-~@".contains(&b))
}

fn get(conn: &Connection, key: &str) -> rusqlite::Result<Option<String>> {
    conn.query_row("SELECT value FROM settings WHERE key = ?1", [key], |r| {
        r.get(0)
    })
    .optional()
}

#[cfg(test)]
mod tests {
    use secrecy::ExposeSecret;

    use super::*;

    fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        for m in MIGRATIONS {
            c.execute_batch(m).unwrap();
        }
        c
    }

    fn change(json: serde_json::Value) -> SettingsChange {
        serde_json::from_value(json).unwrap()
    }

    #[test]
    fn fields_left_out_stay_and_null_clears() {
        let c = db();
        let s = apply(
            &c,
            change(serde_json::json!({
                "openrouter_api_key": " sk-or-v1-abc ",
                "chat_model": "provider/big",
                "title_model": "provider/small:free",
            })),
            1,
        )
        .unwrap();
        assert_eq!(
            s.openrouter_api_key.as_ref().unwrap().expose_secret(),
            "sk-or-v1-abc"
        );
        let s = apply(&c, change(serde_json::json!({"title_model": null})), 2).unwrap();
        assert_eq!(
            s.view(),
            SettingsView {
                openrouter_api_key_set: true,
                chat_model: Some("provider/big".into()),
                title_model: None,
            }
        );
        let s = apply(
            &c,
            change(serde_json::json!({"openrouter_api_key": null})),
            3,
        )
        .unwrap();
        assert!(s.openrouter_api_key.is_none());
        assert_eq!(
            load(&c).unwrap().chat_model.as_deref(),
            Some("provider/big")
        );
    }

    #[test]
    fn a_bad_field_refuses_the_whole_change() {
        let c = db();
        for bad in [
            serde_json::json!({"chat_model": "ok/model", "openrouter_api_key": "has space"}),
            serde_json::json!({"chat_model": "ok/model", "openrouter_api_key": ""}),
            serde_json::json!({"chat_model": "ok/model", "title_model": "no spaces/allowed here"}),
            serde_json::json!({"chat_model": ""}),
        ] {
            assert!(
                matches!(
                    apply(&c, change(bad.clone()), 0),
                    Err(SettingsError::Invalid(_))
                ),
                "{bad}"
            );
        }
        assert!(load(&c).unwrap().chat_model.is_none());
        assert!(
            serde_json::from_value::<SettingsChange>(serde_json::json!({"model": "x"})).is_err()
        );
    }

    #[test]
    fn the_key_is_never_in_the_view_or_debug_output() {
        let c = db();
        let s = apply(
            &c,
            change(serde_json::json!({"openrouter_api_key": "sk-or-v1-secret"})),
            0,
        )
        .unwrap();
        let shown = format!("{} {:?}", serde_json::to_string(&s.view()).unwrap(), s);
        assert!(!shown.contains("sk-or-v1-secret"), "{shown}");
    }
}
