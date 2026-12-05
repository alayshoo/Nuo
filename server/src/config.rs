//! Server configuration, read from a TOML file. Holds no secrets: the
//! OpenRouter key comes from the environment and vault keys from the phone.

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
    /// Where vault files and the paired device's token hash live.
    pub data_dir: PathBuf,
    #[serde(default)]
    pub openrouter: OpenRouterConfig,
    #[serde(default)]
    pub agent: AgentConfig,
    #[serde(default)]
    pub python: PythonConfig,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields, default)]
pub struct OpenRouterConfig {
    pub base_url: String,
    /// Name of the environment variable that holds the API key.
    pub api_key_env: String,
    pub timeout_secs: u64,
    /// Retries for temporary failures, after the first attempt.
    pub max_retries: u32,
}

impl Default for OpenRouterConfig {
    fn default() -> Self {
        Self {
            base_url: "https://openrouter.ai/api/v1".into(),
            api_key_env: "OPENROUTER_API_KEY".into(),
            timeout_secs: 120,
            max_retries: 5,
        }
    }
}

fn default_bind() -> SocketAddr {
    ([127, 0, 0, 1], 8740).into()
}

impl Config {
    pub fn load(path: &Path) -> anyhow::Result<Self> {
        let text = std::fs::read_to_string(path)
            .with_context(|| format!("reading config {}", path.display()))?;
        toml::from_str(&text).with_context(|| format!("parsing config {}", path.display()))
    }
}
