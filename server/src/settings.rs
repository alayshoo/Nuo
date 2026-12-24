//! Settings the phone sets: the OpenRouter API key, the models the agent
//! uses and how hard each reasons, when long conversations are compacted,
//! and the user's main currency. They live in their own vault, so the key is encrypted at rest and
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
const FIREBASE_SERVICE_ACCOUNT: &str = "firebase_service_account";
const CHAT_MODEL: &str = "chat_model";
const TITLE_MODEL: &str = "title_model";
const CHAT_REASONING: &str = "chat_reasoning";
const TITLE_REASONING: &str = "title_reasoning";
const SEARCH_MODEL: &str = "search_model";
const SEARCH_REASONING: &str = "search_reasoning";
const READING_MODEL: &str = "reading_model";
const READING_REASONING: &str = "reading_reasoning";
const TRANSCRIPTION_MODEL: &str = "transcription_model";
const CURRENCY: &str = "currency";
const TIME_ZONE: &str = "time_zone";
const COMPACTION_MODEL: &str = "compaction_model";
const COMPACTION_REASONING: &str = "compaction_reasoning";
const COMPACTION_TOKENS: &str = "compaction_tokens";

/// Compaction's threshold when none is set (see `compaction`): high enough
/// that a compacted conversation (about 25 to 35K tokens) has room for many
/// turns before the next, low enough that models still recall it well and
/// each call stays cheap.
pub const DEFAULT_COMPACTION_TOKENS: u64 = 60_000;
/// The lowest threshold: below it, what compaction keeps (the fixed prompt,
/// the summary, recent turns) would come close to filling it again.
pub const MIN_COMPACTION_TOKENS: u64 = 16_000;
/// The highest: above the largest context windows models have.
pub const MAX_COMPACTION_TOKENS: u64 = 2_000_000;

/// The server's own time zone, from `TZ` or `/etc/localtime`; UTC if neither names one.
pub fn server_zone() -> chrono_tz::Tz {
    std::env::var("TZ")
        .ok()
        .and_then(|z| z.trim_start_matches(':').parse().ok())
        .or_else(|| {
            let link = std::fs::read_link("/etc/localtime").ok()?;
            let s = link.to_string_lossy();
            {
                let name = s.split("zoneinfo/").nth(1)?;
                // zoneinfo/posix/... and zoneinfo/right/... name the same zones.
                let name = name
                    .strip_prefix("posix/")
                    .or_else(|| name.strip_prefix("right/"))
                    .unwrap_or(name);
                name.parse().ok()
            }
        })
        .or_else(|| {
            std::fs::read_to_string("/etc/timezone")
                .ok()?
                .trim()
                .parse()
                .ok()
        })
        .unwrap_or(chrono_tz::UTC)
}

/// The main currency when none is set.
pub const DEFAULT_CURRENCY: &str = "EUR";

/// OpenRouter's reasoning effort levels, highest first. `none` turns
/// reasoning off where the model allows it. The app offers only the levels
/// the chosen model lists.
pub const REASONING_EFFORTS: &[&str] =
    &["max", "xhigh", "high", "medium", "low", "minimal", "none"];

/// Everything stored, the key included: for building the agent, never sent.
#[derive(Debug, Default, Clone)]
pub struct Settings {
    pub openrouter_api_key: Option<SecretString>,
    /// The Firebase service account key (its JSON file), to push
    /// notifications to the phone (see `push`). No push until set.
    pub firebase_service_account: Option<SecretString>,
    /// The model chat turns use. Chat is off until this and the key are set.
    pub chat_model: Option<String>,
    /// The model that names new conversations; the chat model if unset.
    pub title_model: Option<String>,
    /// The model that runs web searches for the agent; the title model if
    /// unset, then the chat model.
    pub search_model: Option<String>,
    /// The model that reads the files the person sends (photos, scanned
    /// PDFs) for the agent; the chat model if unset. It must take images.
    pub reading_model: Option<String>,
    /// The speech-to-text model that writes out what the person dictates.
    /// No fallback: chat models don't take audio. Dictation is off until set.
    pub transcription_model: Option<String>,
    /// Reasoning effort for each model (one of [`REASONING_EFFORTS`]); the
    /// model's own default if unset.
    pub chat_reasoning: Option<String>,
    pub title_reasoning: Option<String>,
    pub search_reasoning: Option<String>,
    pub reading_reasoning: Option<String>,
    /// The currency totals are shown and reported in; EUR if unset.
    pub currency: Option<String>,
    /// The model that summarizes long conversations; the title model if
    /// unset, then the chat model.
    pub compaction_model: Option<String>,
    pub compaction_reasoning: Option<String>,
    /// How long (in tokens) a conversation gets before its earlier messages
    /// are summarized: [`DEFAULT_COMPACTION_TOKENS`] if unset, 0 for never.
    pub compaction_tokens: Option<u64>,
    /// The user's time zone, as the phone reports it (IANA, e.g.
    /// `Europe/Lisbon`): days and times are theirs, not the server's.
    pub time_zone: Option<String>,
}

impl Settings {
    /// The Firebase key, read; None if unset (or, impossibly, unreadable:
    /// it was checked when set).
    pub fn firebase_service_account(&self) -> Option<crate::push::ServiceAccount> {
        use secrecy::ExposeSecret;
        crate::push::ServiceAccount::parse(self.firebase_service_account.as_ref()?.expose_secret())
            .ok()
    }

    /// The main currency: the one set, or EUR.
    pub fn currency(&self) -> &str {
        self.currency.as_deref().unwrap_or(DEFAULT_CURRENCY)
    }

    /// The user's time zone: the one the phone set, or the server's own
    /// (UTC if the server's can't be named).
    pub fn zone(&self) -> crate::clock::Zone {
        crate::clock::Zone(self.time_zone())
    }

    pub fn time_zone(&self) -> chrono_tz::Tz {
        self.time_zone
            .as_deref()
            .and_then(|z| z.parse().ok())
            .unwrap_or_else(server_zone)
    }

    /// The model web searches run on, falling back as [`Settings::search_model`] says.
    pub fn search_model_id(&self) -> Option<&str> {
        self.search_model
            .as_deref()
            .or(self.title_model.as_deref())
            .or(self.chat_model.as_deref())
    }

    /// The model conversations are summarized with, falling back as
    /// [`Settings::compaction_model`] says.
    pub fn compaction_model_id(&self) -> Option<&str> {
        self.compaction_model
            .as_deref()
            .or(self.title_model.as_deref())
            .or(self.chat_model.as_deref())
    }

    /// The compaction threshold in tokens; 0 when compaction is off.
    pub fn compaction_tokens(&self) -> u64 {
        self.compaction_tokens.unwrap_or(DEFAULT_COMPACTION_TOKENS)
    }

    /// The model files are read with, falling back as [`Settings::reading_model`] says.
    pub fn reading_model_id(&self) -> Option<&str> {
        self.reading_model.as_deref().or(self.chat_model.as_deref())
    }
}

/// What the phone sees: whether a key is set, never the key.
#[derive(Debug, Serialize, PartialEq)]
pub struct SettingsView {
    pub openrouter_api_key_set: bool,
    /// The Firebase project push goes through; null until its key is set.
    pub firebase_project_id: Option<String>,
    pub chat_model: Option<String>,
    pub title_model: Option<String>,
    pub search_model: Option<String>,
    pub reading_model: Option<String>,
    pub transcription_model: Option<String>,
    pub chat_reasoning: Option<String>,
    pub title_reasoning: Option<String>,
    pub search_reasoning: Option<String>,
    pub reading_reasoning: Option<String>,
    /// Always set: EUR unless the user chose another.
    pub currency: String,
    pub compaction_model: Option<String>,
    pub compaction_reasoning: Option<String>,
    /// Always set: the default unless the user chose another; 0 is off.
    pub compaction_tokens: u64,
    /// Always set: the phone's, or the server's own until the phone sends one.
    pub time_zone: String,
}

impl Settings {
    pub fn view(&self) -> SettingsView {
        SettingsView {
            openrouter_api_key_set: self.openrouter_api_key.is_some(),
            firebase_project_id: self.firebase_service_account().map(|a| a.project_id),
            chat_model: self.chat_model.clone(),
            title_model: self.title_model.clone(),
            search_model: self.search_model.clone(),
            reading_model: self.reading_model.clone(),
            transcription_model: self.transcription_model.clone(),
            chat_reasoning: self.chat_reasoning.clone(),
            title_reasoning: self.title_reasoning.clone(),
            search_reasoning: self.search_reasoning.clone(),
            reading_reasoning: self.reading_reasoning.clone(),
            currency: self.currency().to_string(),
            compaction_model: self.compaction_model.clone(),
            compaction_reasoning: self.compaction_reasoning.clone(),
            compaction_tokens: self.compaction_tokens(),
            time_zone: self.time_zone().name().to_string(),
        }
    }
}

/// A change from the phone. A field left out stays as it is; `null` clears it.
/// Changing a model also clears its reasoning level, unless the same change
/// sets one: a level the old model took may be one the new model refuses.
/// With no title model set, changing the chat model changes the title model
/// too, so it clears the title level as well; the same goes for the search
/// model, which falls back to the title model, then the chat model, and the
/// reading model, which falls back to the chat model, and the compaction
/// model, which falls back like the search model.
#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct SettingsChange {
    #[serde(default, deserialize_with = "present")]
    pub openrouter_api_key: Option<Option<SecretString>>,
    /// The key file's JSON, as text.
    #[serde(default, deserialize_with = "present")]
    pub firebase_service_account: Option<Option<SecretString>>,
    #[serde(default, deserialize_with = "present")]
    pub chat_model: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub title_model: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub chat_reasoning: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub title_reasoning: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub search_model: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub search_reasoning: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub reading_model: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub reading_reasoning: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub transcription_model: Option<Option<String>>,
    /// Three letters; `null` goes back to EUR.
    #[serde(default, deserialize_with = "present")]
    pub currency: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub compaction_model: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    pub compaction_reasoning: Option<Option<String>>,
    /// Tokens, from [`MIN_COMPACTION_TOKENS`] to [`MAX_COMPACTION_TOKENS`],
    /// or 0 for never; `null` goes back to the default.
    #[serde(default, deserialize_with = "present")]
    pub compaction_tokens: Option<Option<u64>>,
    /// An IANA name such as `Europe/Lisbon`; `null` goes back to the server's.
    #[serde(default, deserialize_with = "present")]
    pub time_zone: Option<Option<String>>,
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
        firebase_service_account: get(conn, FIREBASE_SERVICE_ACCOUNT)?.map(SecretString::from),
        chat_model: get(conn, CHAT_MODEL)?,
        title_model: get(conn, TITLE_MODEL)?,
        search_model: get(conn, SEARCH_MODEL)?,
        chat_reasoning: get(conn, CHAT_REASONING)?,
        title_reasoning: get(conn, TITLE_REASONING)?,
        search_reasoning: get(conn, SEARCH_REASONING)?,
        reading_model: get(conn, READING_MODEL)?,
        reading_reasoning: get(conn, READING_REASONING)?,
        transcription_model: get(conn, TRANSCRIPTION_MODEL)?,
        currency: get(conn, CURRENCY)?,
        compaction_model: get(conn, COMPACTION_MODEL)?,
        compaction_reasoning: get(conn, COMPACTION_REASONING)?,
        // Written only by `apply`, as a number; anything else is the default.
        compaction_tokens: get(conn, COMPACTION_TOKENS)?.and_then(|t| t.parse().ok()),
        time_zone: get(conn, TIME_ZONE)?,
    })
}

/// Check every field, then write them in one transaction: a refused change
/// changes nothing.
pub fn apply(
    conn: &Connection,
    mut change: SettingsChange,
    now: i64,
) -> Result<Settings, SettingsError> {
    use secrecy::ExposeSecret;
    // A model counts as changed only if it differs from the stored one, so
    // choosing the same model again keeps its level. Titles use the chat
    // model when no title model is set, so then a new chat model is a new
    // title model too.
    let trimmed = |v: &Option<Option<String>>| v.clone().map(|m| m.map(|m| m.trim().to_string()));
    let (chat_before, title_before, search_before) = (
        get(conn, CHAT_MODEL)?,
        get(conn, TITLE_MODEL)?,
        get(conn, SEARCH_MODEL)?,
    );
    let chat_after = trimmed(&change.chat_model).unwrap_or_else(|| chat_before.clone());
    let title_after = trimmed(&change.title_model).unwrap_or_else(|| title_before.clone());
    let search_after = trimmed(&change.search_model).unwrap_or_else(|| search_before.clone());
    let search_used = |s: &Option<String>, t: &Option<String>, c: &Option<String>| {
        s.clone().or_else(|| t.clone()).or_else(|| c.clone())
    };
    if search_used(&search_after, &title_after, &chat_after)
        != search_used(&search_before, &title_before, &chat_before)
        && change.search_reasoning.is_none()
    {
        change.search_reasoning = Some(None);
    }
    let compaction_before = get(conn, COMPACTION_MODEL)?;
    let compaction_after =
        trimmed(&change.compaction_model).unwrap_or_else(|| compaction_before.clone());
    if search_used(&compaction_after, &title_after, &chat_after)
        != search_used(&compaction_before, &title_before, &chat_before)
        && change.compaction_reasoning.is_none()
    {
        change.compaction_reasoning = Some(None);
    }
    let reading_before = get(conn, READING_MODEL)?;
    let reading_after = trimmed(&change.reading_model).unwrap_or_else(|| reading_before.clone());
    if reading_after.as_ref().or(chat_after.as_ref())
        != reading_before.as_ref().or(chat_before.as_ref())
        && change.reading_reasoning.is_none()
    {
        change.reading_reasoning = Some(None);
    }
    if chat_after != chat_before && change.chat_reasoning.is_none() {
        change.chat_reasoning = Some(None);
    }
    if title_after.as_ref().or(chat_after.as_ref())
        != title_before.as_ref().or(chat_before.as_ref())
        && change.title_reasoning.is_none()
    {
        change.title_reasoning = Some(None);
    }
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
    if let Some(key) = change.firebase_service_account {
        let key = key.map(|k| k.expose_secret().trim().to_string());
        if let Some(k) = &key {
            crate::push::ServiceAccount::parse(k).map_err(SettingsError::Invalid)?;
        }
        writes.push((FIREBASE_SERVICE_ACCOUNT, key));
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
        (
            SEARCH_MODEL,
            change.search_model,
            "search_model must be an OpenRouter model id",
        ),
        (
            READING_MODEL,
            change.reading_model,
            "reading_model must be an OpenRouter model id",
        ),
        (
            TRANSCRIPTION_MODEL,
            change.transcription_model,
            "transcription_model must be an OpenRouter model id",
        ),
        (
            COMPACTION_MODEL,
            change.compaction_model,
            "compaction_model must be an OpenRouter model id",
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
    for (name, value, what) in [
        (
            CHAT_REASONING,
            change.chat_reasoning,
            "chat_reasoning must be one of max, xhigh, high, medium, low, minimal, none",
        ),
        (
            TITLE_REASONING,
            change.title_reasoning,
            "title_reasoning must be one of max, xhigh, high, medium, low, minimal, none",
        ),
        (
            SEARCH_REASONING,
            change.search_reasoning,
            "search_reasoning must be one of max, xhigh, high, medium, low, minimal, none",
        ),
        (
            READING_REASONING,
            change.reading_reasoning,
            "reading_reasoning must be one of max, xhigh, high, medium, low, minimal, none",
        ),
        (
            COMPACTION_REASONING,
            change.compaction_reasoning,
            "compaction_reasoning must be one of max, xhigh, high, medium, low, minimal, none",
        ),
    ] {
        if let Some(v) = value {
            if v.as_deref()
                .is_some_and(|e| !REASONING_EFFORTS.contains(&e))
            {
                return Err(SettingsError::Invalid(what));
            }
            writes.push((name, v));
        }
    }
    if let Some(c) = change.currency {
        let c = c.map(|c| c.trim().to_ascii_uppercase());
        if c.as_deref()
            .is_some_and(|c| c.len() != 3 || !c.bytes().all(|b| b.is_ascii_uppercase()))
        {
            return Err(SettingsError::Invalid(
                "currency must be three letters, such as EUR",
            ));
        }
        writes.push((CURRENCY, c));
    }
    if let Some(z) = change.time_zone.take() {
        let z = z.map(|z| z.trim().to_string());
        if z.as_deref()
            .is_some_and(|z| z.parse::<chrono_tz::Tz>().is_err())
        {
            return Err(SettingsError::Invalid(
                "time_zone must be an IANA time zone, such as Europe/Lisbon",
            ));
        }
        writes.push((TIME_ZONE, z));
    }
    if let Some(t) = change.compaction_tokens {
        if t.is_some_and(|t| {
            t != 0 && !(MIN_COMPACTION_TOKENS..=MAX_COMPACTION_TOKENS).contains(&t)
        }) {
            return Err(SettingsError::Invalid(
                "compaction_tokens must be 0 (never) or from 16000 to 2000000",
            ));
        }
        writes.push((COMPACTION_TOKENS, t.map(|t| t.to_string())));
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
    fn compaction_has_a_default_threshold_that_can_be_changed_or_turned_off() {
        let c = db();
        assert_eq!(
            load(&c).unwrap().compaction_tokens(),
            DEFAULT_COMPACTION_TOKENS
        );
        let s = apply(
            &c,
            change(serde_json::json!({"compaction_tokens": 120_000})),
            1,
        )
        .unwrap();
        assert_eq!(s.view().compaction_tokens, 120_000);
        for bad in [
            serde_json::json!(15_999),
            serde_json::json!(2_000_001),
            serde_json::json!(-1),
            serde_json::json!("60000"),
        ] {
            assert!(
                serde_json::from_value::<SettingsChange>(
                    serde_json::json!({"compaction_tokens": bad.clone()})
                )
                .map_err(|_| ())
                .and_then(|ch| apply(&c, ch, 2).map_err(|_| ()))
                .is_err(),
                "{bad}"
            );
        }
        assert_eq!(load(&c).unwrap().compaction_tokens(), 120_000);
        let s = apply(&c, change(serde_json::json!({"compaction_tokens": 0})), 3).unwrap();
        assert_eq!(s.compaction_tokens(), 0);
        let s = apply(
            &c,
            change(serde_json::json!({"compaction_tokens": null})),
            4,
        )
        .unwrap();
        assert_eq!(s.compaction_tokens(), DEFAULT_COMPACTION_TOKENS);
    }

    #[test]
    fn the_compaction_model_falls_back_like_the_search_model() {
        let c = db();
        let s = apply(
            &c,
            change(serde_json::json!({"chat_model": "p/big", "compaction_reasoning": "low"})),
            1,
        )
        .unwrap();
        assert_eq!(s.compaction_model_id(), Some("p/big"));
        // A title model changes the model used, so its level goes.
        let s = apply(&c, change(serde_json::json!({"title_model": "p/small"})), 2).unwrap();
        assert_eq!(
            (s.compaction_model_id(), s.compaction_reasoning.as_deref()),
            (Some("p/small"), None)
        );
        let s = apply(
            &c,
            change(serde_json::json!({"compaction_model": "p/cheap", "compaction_reasoning": "minimal"})),
            3,
        )
        .unwrap();
        assert_eq!(s.compaction_model_id(), Some("p/cheap"));
        // Its own model set, the chat model changing leaves it be.
        let s = apply(&c, change(serde_json::json!({"chat_model": "p/other"})), 4).unwrap();
        assert_eq!(s.compaction_reasoning.as_deref(), Some("minimal"));
        assert!(
            apply(
                &c,
                change(serde_json::json!({"compaction_model": "no spaces"})),
                5
            )
            .is_err()
        );
    }

    #[test]
    fn the_time_zone_is_the_phones_once_set() {
        let c = db();
        assert_eq!(load(&c).unwrap().time_zone(), server_zone());
        let s = apply(
            &c,
            change(serde_json::json!({"time_zone": "Asia/Tokyo"})),
            1,
        )
        .unwrap();
        assert_eq!(s.time_zone(), chrono_tz::Asia::Tokyo);
        assert!(
            apply(
                &c,
                change(serde_json::json!({"time_zone": "Mars/Olympus"})),
                2
            )
            .is_err()
        );
        let s = apply(&c, change(serde_json::json!({"time_zone": null})), 3).unwrap();
        assert_eq!(s.time_zone(), server_zone());
    }

    #[test]
    fn the_main_currency_defaults_to_euros() {
        let c = db();
        assert_eq!(load(&c).unwrap().view().currency, "EUR");
        let s = apply(&c, change(serde_json::json!({"currency": " usd "})), 1).unwrap();
        assert_eq!(s.currency(), "USD");
        for bad in ["US", "U$D", "dollars"] {
            assert!(apply(&c, change(serde_json::json!({"currency": bad})), 2).is_err());
        }
        let s = apply(&c, change(serde_json::json!({"currency": null})), 3).unwrap();
        assert_eq!((s.currency.as_deref(), s.currency()), (None, "EUR"));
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
                firebase_project_id: None,
                chat_model: Some("provider/big".into()),
                title_model: None,
                search_model: None,
                reading_model: None,
                transcription_model: None,
                chat_reasoning: None,
                title_reasoning: None,
                search_reasoning: None,
                reading_reasoning: None,
                currency: "EUR".into(),
                compaction_model: None,
                compaction_reasoning: None,
                compaction_tokens: DEFAULT_COMPACTION_TOKENS,
                time_zone: server_zone().name().into(),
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
            serde_json::json!({"chat_model": "ok/model", "chat_reasoning": "High"}),
            serde_json::json!({"title_reasoning": "extreme"}),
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
    fn the_reading_model_falls_back_to_chat_and_its_level_follows_the_model_used() {
        let c = db();
        let s = apply(
            &c,
            change(serde_json::json!({"chat_model": "a/big", "reading_reasoning": "low"})),
            1,
        )
        .unwrap();
        assert_eq!(s.reading_model_id(), Some("a/big"));
        assert_eq!(s.reading_reasoning.as_deref(), Some("low"));
        // A title model doesn't touch reading.
        let s = apply(&c, change(serde_json::json!({"title_model": "a/small"})), 2).unwrap();
        assert_eq!(s.reading_reasoning.as_deref(), Some("low"));
        let s = apply(
            &c,
            change(serde_json::json!({"reading_model": "g/eyes"})),
            3,
        )
        .unwrap();
        assert_eq!(s.reading_model_id(), Some("g/eyes"));
        assert_eq!(s.reading_reasoning, None);
        assert_eq!(s.view().reading_model.as_deref(), Some("g/eyes"));
        let s = apply(&c, change(serde_json::json!({"chat_model": "b/other"})), 4).unwrap();
        assert_eq!(s.reading_model_id(), Some("g/eyes"));
        assert!(
            apply(
                &c,
                change(serde_json::json!({"reading_model": "has space"})),
                5
            )
            .is_err()
        );
    }

    #[test]
    fn the_transcription_model_has_no_fallback() {
        let c = db();
        let s = apply(&c, change(serde_json::json!({"chat_model": "a/big"})), 1).unwrap();
        assert_eq!(s.transcription_model, None);
        let s = apply(
            &c,
            change(serde_json::json!({"transcription_model": " openai/whisper-large-v3-turbo "})),
            2,
        )
        .unwrap();
        assert_eq!(
            s.view().transcription_model.as_deref(),
            Some("openai/whisper-large-v3-turbo")
        );
        // Changing the chat model leaves it.
        let s = apply(&c, change(serde_json::json!({"chat_model": "b/other"})), 3).unwrap();
        assert_eq!(
            s.transcription_model.as_deref(),
            Some("openai/whisper-large-v3-turbo")
        );
        assert!(
            apply(
                &c,
                change(serde_json::json!({"transcription_model": "no spaces please"})),
                4
            )
            .is_err()
        );
        let s = apply(
            &c,
            change(serde_json::json!({"transcription_model": null})),
            5,
        )
        .unwrap();
        assert_eq!(s.transcription_model, None);
    }

    #[test]
    fn the_search_model_falls_back_and_its_level_follows_the_model_used() {
        let c = db();
        let s = apply(
            &c,
            change(serde_json::json!({"chat_model": "a/big", "search_reasoning": "low"})),
            0,
        )
        .unwrap();
        assert_eq!(s.search_model_id(), Some("a/big"));
        assert_eq!(s.search_reasoning.as_deref(), Some("low"));
        // A title model is now what searches use: a new model, so the
        // level resets.
        let s = apply(&c, change(serde_json::json!({"title_model": "a/small"})), 1).unwrap();
        assert_eq!(s.search_model_id(), Some("a/small"));
        assert_eq!(s.search_reasoning, None);
        let s = apply(
            &c,
            change(
                serde_json::json!({"search_model": "b/searcher", "search_reasoning": "minimal"}),
            ),
            2,
        )
        .unwrap();
        assert_eq!(s.search_model_id(), Some("b/searcher"));
        // The chat model changing doesn't touch a search model of its own.
        let s = apply(&c, change(serde_json::json!({"chat_model": "c/new"})), 3).unwrap();
        assert_eq!(s.search_reasoning.as_deref(), Some("minimal"));
        assert!(matches!(
            apply(
                &c,
                change(serde_json::json!({"search_model": "has space"})),
                4
            ),
            Err(SettingsError::Invalid(_))
        ));
        assert!(matches!(
            apply(
                &c,
                change(serde_json::json!({"search_reasoning": "huge"})),
                4
            ),
            Err(SettingsError::Invalid(_))
        ));
    }

    #[test]
    fn a_new_model_starts_at_its_default_reasoning() {
        let c = db();
        apply(
            &c,
            change(serde_json::json!({
                "chat_model": "a/thinker", "chat_reasoning": "xhigh",
                "title_model": "a/small", "title_reasoning": "none",
            })),
            0,
        )
        .unwrap();
        // Changing the level alone keeps the model; changing the model
        // alone resets its level; both together keep the new level.
        let s = apply(&c, change(serde_json::json!({"chat_reasoning": "low"})), 1).unwrap();
        assert_eq!(s.chat_reasoning.as_deref(), Some("low"));
        // Choosing the same model again keeps it.
        let s = apply(
            &c,
            change(serde_json::json!({"chat_model": "a/thinker"})),
            1,
        )
        .unwrap();
        assert_eq!(s.chat_reasoning.as_deref(), Some("low"));
        let s = apply(&c, change(serde_json::json!({"chat_model": "b/other"})), 2).unwrap();
        assert_eq!(s.chat_reasoning, None);
        assert_eq!(s.title_reasoning.as_deref(), Some("none"));
        let s = apply(
            &c,
            change(serde_json::json!({"title_model": "b/tiny", "title_reasoning": "minimal"})),
            3,
        )
        .unwrap();
        assert_eq!(s.title_reasoning.as_deref(), Some("minimal"));
        // Clearing the title model (back to the chat model) clears its level.
        let s = apply(&c, change(serde_json::json!({"title_model": null})), 4).unwrap();
        assert_eq!(s.title_reasoning, None);
        // Titles now follow the chat model, so a new chat model resets both.
        let s = apply(&c, change(serde_json::json!({"title_reasoning": "low"})), 5).unwrap();
        assert_eq!(s.title_reasoning.as_deref(), Some("low"));
        let s = apply(&c, change(serde_json::json!({"chat_model": "c/new"})), 6).unwrap();
        assert_eq!(s.title_reasoning, None);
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
