//! Server configuration, read from a TOML file. Holds no secrets: the
//! OpenRouter key and the models are set from the phone (`settings`), and
//! vault keys come from the phone too.

use std::{net::SocketAddr, path::Path, path::PathBuf};

use anyhow::Context;
use serde::Deserialize;

use crate::{agent::AgentConfig, python::PythonConfig};

#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Config {
    /// Address to listen on. Use the machine's Tailscale IP so the API is
    /// only reachable through the tailnet.
    #[serde(default = "default_bind")]
    pub bind: SocketAddr,
    /// Also answer plain HTTP on that port, for apps from before the server
    /// had post-quantum encryption (see `secure`).
    #[serde(default = "yes")]
    pub plain_http: bool,
    /// Where vault files and the paired device's token hash live.
    pub data_dir: PathBuf,
    #[serde(default)]
    pub openrouter: OpenRouterConfig,
    #[serde(default)]
    pub agent: AgentConfig,
    #[serde(default)]
    pub python: PythonConfig,
    #[serde(default)]
    pub fx: FxConfig,
    #[serde(default)]
    pub holidays: HolidaysConfig,
    #[serde(default)]
    pub parcels: ParcelsConfig,
}

/// The parcel tracking service, a program of its own (docs/05-home-server.md).
#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields, default)]
pub struct ParcelsConfig {
    pub enabled: bool,
    /// Where it listens: this machine, or one only the server can reach.
    pub url: String,
}

impl Default for ParcelsConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            url: "http://127.0.0.1:8741".into(),
        }
    }
}

/// Public holidays newer than the server's built-in table.
#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields, default)]
pub struct HolidaysConfig {
    /// The table the `nuo-holidays` timer writes; it needn't be there.
    pub table: PathBuf,
}

impl Default for HolidaysConfig {
    fn default() -> Self {
        Self {
            table: "/var/lib/nuo-holidays/holidays.tsv".into(),
        }
    }
}

/// Exchange rates, from Frankfurter (the European Central Bank's daily
/// reference rates). Requests name only the dates wanted.
#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields, default)]
pub struct FxConfig {
    pub enabled: bool,
    /// Frankfurter's v1 API.
    pub url: String,
}

impl Default for FxConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            url: "https://api.frankfurter.dev/v1".into(),
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields, default)]
pub struct OpenRouterConfig {
    pub base_url: String,
    pub timeout_secs: u64,
    /// Retries for temporary failures, after the first attempt.
    pub max_retries: u32,
}

impl Default for OpenRouterConfig {
    fn default() -> Self {
        Self {
            base_url: "https://openrouter.ai/api/v1".into(),
            timeout_secs: 120,
            max_retries: 5,
        }
    }
}

fn yes() -> bool {
    true
}

fn default_bind() -> SocketAddr {
    ([127, 0, 0, 1], 8740).into()
}

impl Config {
    pub fn load(path: &Path) -> anyhow::Result<Self> {
        let text = std::fs::read_to_string(path)
            .with_context(|| format!("reading config {}", path.display()))?;
        // Keys an older config may still have: say what to do about them
        // rather than only "unknown field".
        if let Ok(raw) = text.parse::<toml::Table>() {
            let removed: Vec<&str> = [
                ("openrouter", "api_key_env"),
                ("agent", "model"),
                ("agent", "title_model"),
            ]
            .into_iter()
            .filter(|(section, key)| {
                raw.get(*section)
                    .and_then(|s| s.as_table())
                    .is_some_and(|s| s.contains_key(*key))
            })
            .map(|(_, key)| key)
            .collect();
            if !removed.is_empty() {
                anyhow::bail!(
                    "{}: remove {} — the OpenRouter key and the models are now set from the app \
                     (see the upgrade notes in docs/05-home-server.md)",
                    path.display(),
                    removed.join(", ")
                );
            }
        }
        toml::from_str(&text).with_context(|| format!("parsing config {}", path.display()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_old_config_says_which_keys_to_remove() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("nuo.toml");
        std::fs::write(
            &path,
            "data_dir = \"/x\"\n[openrouter]\napi_key_env = \"K\"\n[agent]\nmodel = \"a/b\"\n",
        )
        .unwrap();
        let err = Config::load(&path).unwrap_err().to_string();
        assert!(err.contains("remove api_key_env, model"), "{err}");

        std::fs::write(&path, "data_dir = \"/x\"\n[agent]\nmax_rounds = 3\n").unwrap();
        assert_eq!(Config::load(&path).unwrap().agent.max_rounds, 3);
    }
}
