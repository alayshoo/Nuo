use std::{path::PathBuf, sync::Arc, time::Duration};

use anyhow::Context;
use base64::{Engine, engine::general_purpose::STANDARD};
use clap::{Parser, Subcommand};
use nuo_server::{
    agent::{Agent, AgentConfig, python_tool::RunPython, tools::Registry},
    api::{self, AgentBuilder, AppState},
    auth::DeviceAuth,
    config::Config,
    gateway::{Gateway, RetryPolicy},
    hardening,
    keys::KdfParams,
    python::Sandbox,
    settings::Settings,
    vault::Vaults,
};
use tracing_subscriber::EnvFilter;
use zeroize::Zeroizing;

#[derive(Parser)]
#[command(version, about = "Nuo server")]
struct Cli {
    /// Path to the TOML config file.
    #[arg(long, env = "NUO_CONFIG", default_value = "nuo.toml")]
    config: PathBuf,
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Run the API server.
    Serve,
    /// First-time setup: choose the passphrase and create the vaults.
    Init,
    /// Unlock every vault on the running server with the passphrase.
    /// Reads the device token from NUO_DEVICE_TOKEN or asks for it.
    Unlock {
        /// Server URL. Defaults to http://<bind from the config>.
        #[arg(long)]
        url: Option<String>,
    },
    /// Lock every vault on the running server.
    Lock {
        /// Server URL. Defaults to http://<bind from the config>.
        #[arg(long)]
        url: Option<String>,
    },
    /// Pair a phone: print a new device token and revoke the previous one.
    Pair,
    /// Send a Strata-V2 backup to the running server, which decrypts it and
    /// loads it into the finance vault. The finance vault must be unlocked.
    /// Reads the device token from NUO_DEVICE_TOKEN or asks for it, and
    /// always asks for the backup passphrase.
    ImportStrata {
        /// The backup file exported from Strata's Setup screen.
        file: PathBuf,
        /// Server URL. Defaults to http://<bind from the config>.
        #[arg(long)]
        url: Option<String>,
        /// Replace finance data already in the vault.
        #[arg(long)]
        replace: bool,
    },
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    hardening::harden_process();
    let cli = Cli::parse();
    // The server logs its activity; one-off commands only warnings.
    let default_level = if matches!(cli.command, Command::Serve) {
        "info"
    } else {
        "warn"
    };
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::try_from_default_env().unwrap_or_else(|_| default_level.into()))
        .init();
    let config = Config::load(&cli.config)?;
    let auth = DeviceAuth::new(&config.data_dir);

    match cli.command {
        Command::Pair => {
            let token = auth.pair()?;
            println!(
                "Device token (shown once; enter it in the Nuo app):\n\n{}\n",
                *token
            );
            println!("Any previously paired device can no longer connect.");
            Ok(())
        }
        Command::Serve => serve(config, auth).await,
        Command::Init => init(&config),
        Command::Unlock { url } => {
            let client = Client::new(url, &config)?;
            let passphrase = Zeroizing::new(rpassword::prompt_password("Passphrase: ")?);
            client
                .post(
                    "/v1/unlock",
                    serde_json::json!({ "passphrase": passphrase.as_str() }),
                )
                .await?;
            println!("Unlocked.");
            Ok(())
        }
        Command::Lock { url } => {
            Client::new(url, &config)?
                .post("/v1/lock", serde_json::json!({}))
                .await?;
            println!("Locked.");
            Ok(())
        }
        Command::ImportStrata { file, url, replace } => {
            let backup =
                std::fs::read(&file).with_context(|| format!("reading {}", file.display()))?;
            let client = Client::new(url, &config)?;
            let passphrase =
                Zeroizing::new(rpassword::prompt_password("Strata backup passphrase: ")?);
            let summary = client
                .post(
                    "/v1/finance/import/strata",
                    serde_json::json!({
                        "backup": STANDARD.encode(&backup),
                        "passphrase": passphrase.as_str(),
                        "replace": replace,
                    }),
                )
                .await?;
            println!("{}", serde_json::to_string_pretty(&summary)?);
            Ok(())
        }
    }
}

const MIN_PASSPHRASE_CHARS: usize = 12;

fn init(config: &Config) -> anyhow::Result<()> {
    let vaults = Vaults::new(&config.data_dir);
    if vaults.is_initialized() {
        anyhow::bail!("already set up ({})", config.data_dir.display());
    }
    println!("Choose the passphrase that unlocks Nuo. Four or five random words is a good shape.");
    println!("It is the only way into your data: there is no reset.\n");
    let passphrase = Zeroizing::new(rpassword::prompt_password("Passphrase: ")?);
    if passphrase.chars().count() < MIN_PASSPHRASE_CHARS {
        anyhow::bail!("use at least {MIN_PASSPHRASE_CHARS} characters");
    }
    let again = Zeroizing::new(rpassword::prompt_password("Again: ")?);
    if *passphrase != *again {
        anyhow::bail!("the two passphrases differ");
    }
    vaults.init(passphrase.as_bytes(), KdfParams::generate())?;
    println!("Vaults created and locked. Start the server, then `nuo-server unlock`.");
    Ok(())
}

/// Talks to the running server as the paired device.
struct Client {
    http: reqwest::Client,
    url: String,
    token: Zeroizing<String>,
}

impl Client {
    fn new(url: Option<String>, config: &Config) -> anyhow::Result<Self> {
        let url = url.unwrap_or_else(|| format!("http://{}", config.bind));
        let token = match std::env::var("NUO_DEVICE_TOKEN") {
            Ok(t) if !t.is_empty() => Zeroizing::new(t),
            _ => Zeroizing::new(rpassword::prompt_password("Device token: ")?),
        };
        Ok(Self {
            http: reqwest::Client::new(),
            url: url.trim_end_matches('/').into(),
            token,
        })
    }

    async fn post(&self, path: &str, body: serde_json::Value) -> anyhow::Result<serde_json::Value> {
        let body = Zeroizing::new(body.to_string());
        let resp = self
            .http
            .post(format!("{}{path}", self.url))
            .bearer_auth(self.token.as_str())
            .header("content-type", "application/json")
            .body(body.as_str().to_owned())
            .timeout(std::time::Duration::from_secs(300))
            .send()
            .await
            .with_context(|| format!("connecting to {}", self.url))?;
        let status = resp.status();
        let json: serde_json::Value = resp.json().await.unwrap_or_default();
        if status.is_success() {
            return Ok(json);
        }
        let hint = match json["error"].as_str().unwrap_or("") {
            "locked" => "unlock first: `nuo-server unlock`",
            "not_initialized" => "set up first: `nuo-server init`",
            "finance_not_empty" => {
                "the finance vault already has data; run again with --replace to overwrite it"
            }
            "wrong_passphrase" => "the passphrase is wrong",
            "not_a_strata_backup" => "that file is not a Strata backup",
            "unauthorized" => "the device token is wrong; `nuo-server pair` makes a new one",
            _ => "",
        };
        if hint.is_empty() {
            anyhow::bail!("{status}: {json}");
        }
        anyhow::bail!("{status}: {json}\n{hint}")
    }
}

async fn serve(config: Config, auth: DeviceAuth) -> anyhow::Result<()> {
    let build = agent_builder(&config).await;
    let vaults = Arc::new(Vaults::new(&config.data_dir));
    let app = api::router(AppState::new(vaults.clone(), auth, build));

    let listener = tokio::net::TcpListener::bind(config.bind)
        .await
        .with_context(|| format!("binding {}", config.bind))?;
    tracing::info!(addr = %config.bind, "listening");
    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal())
        .await?;

    vaults.lock_all();
    tracing::info!("stopped; all vaults locked");
    Ok(())
}

/// How to build the agent once the phone has set an API key and a chat
/// model. The tools are checked once, here: a missing piece turns its tool
/// off with a warning rather than stopping the server.
async fn agent_builder(config: &Config) -> AgentBuilder {
    let mut tools = Registry::new();
    match Sandbox::new(config.python.clone()) {
        Err(e) => tracing::warn!("run_python disabled: {e}"),
        Ok(sandbox) => match sandbox.probe().await {
            Ok(()) => tools.register(Arc::new(RunPython::new(Arc::new(sandbox)))),
            Err(e) => tracing::warn!("run_python disabled: {e}"),
        },
    }
    let openrouter = config.openrouter.clone();
    let agent_config = config.agent.clone();
    Arc::new(move |settings: &Settings| {
        let key = settings.openrouter_api_key.clone()?;
        let model = settings.chat_model.clone()?;
        let gateway = match Gateway::new(
            &openrouter.base_url,
            key,
            Duration::from_secs(openrouter.timeout_secs),
        ) {
            Ok(g) => g.with_retry(RetryPolicy {
                max_retries: openrouter.max_retries,
                ..RetryPolicy::default()
            }),
            Err(e) => {
                tracing::error!(error = %e, "LLM gateway could not start");
                return None;
            }
        };
        Some(Arc::new(Agent::new(
            Arc::new(gateway),
            model,
            tools.clone(),
            AgentConfig {
                title_model: settings.title_model.clone(),
                ..agent_config.clone()
            },
        )))
    })
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let term = async {
        if let Ok(mut s) = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            s.recv().await;
        }
    };
    #[cfg(not(unix))]
    let term = std::future::pending::<()>();
    tokio::select! { _ = ctrl_c => {}, _ = term => {} }
}
