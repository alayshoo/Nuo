use std::{path::PathBuf, sync::Arc};

use anyhow::Context;
use clap::{Parser, Subcommand};
use nuo_server::{
    api::{self, AppState},
    auth::DeviceAuth,
    config::Config,
    gateway::Gateway,
    hardening,
    vault::Vaults,
};
use tracing_subscriber::EnvFilter;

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
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::try_from_default_env().unwrap_or_else(|_| "info".into()))
        .init();

    let cli = Cli::parse();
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
        Command::ImportStrata { file, url, replace } => {
            let url = url.unwrap_or_else(|| format!("http://{}", config.bind));
            import_strata(&file, url.trim_end_matches('/'), replace).await
        }
    }
}

async fn import_strata(file: &std::path::Path, url: &str, replace: bool) -> anyhow::Result<()> {
    use base64::{Engine, engine::general_purpose::STANDARD};
    use zeroize::Zeroizing;

    let backup = std::fs::read(file).with_context(|| format!("reading {}", file.display()))?;
    let token = match std::env::var("NUO_DEVICE_TOKEN") {
        Ok(t) if !t.is_empty() => Zeroizing::new(t),
        _ => Zeroizing::new(rpassword::prompt_password("Device token: ")?),
    };
    let passphrase = Zeroizing::new(rpassword::prompt_password("Strata backup passphrase: ")?);
    let body = Zeroizing::new(
        serde_json::json!({
            "backup": STANDARD.encode(&backup),
            "passphrase": passphrase.as_str(),
            "replace": replace,
        })
        .to_string(),
    );

    let resp = reqwest::Client::new()
        .post(format!("{url}/v1/finance/import/strata"))
        .bearer_auth(token.as_str())
        .header("content-type", "application/json")
        .body(body.as_str().to_owned())
        .timeout(std::time::Duration::from_secs(300))
        .send()
        .await
        .with_context(|| format!("connecting to {url}"))?;
    let status = resp.status();
    let json: serde_json::Value = resp.json().await.unwrap_or_default();
    if status.is_success() {
        println!("{}", serde_json::to_string_pretty(&json)?);
        return Ok(());
    }
    let hint = match json["error"].as_str().unwrap_or("") {
        "locked" => "unlock the finance vault first",
        "finance_not_empty" => {
            "the finance vault already has data; run again with --replace to overwrite it"
        }
        "wrong_passphrase" => "the backup passphrase is wrong",
        "not_a_strata_backup" => "that file is not a Strata backup",
        "unauthorized" => "the device token is wrong; `nuo-server pair` makes a new one",
        _ => "",
    };
    anyhow::bail!(
        "import failed ({status}): {json}{}",
        if hint.is_empty() {
            String::new()
        } else {
            format!("\n{hint}")
        }
    )
}

async fn serve(config: Config, auth: DeviceAuth) -> anyhow::Result<()> {
    let gateway = match Gateway::from_config(&config.openrouter) {
        Ok(g) => Some(Arc::new(g)),
        Err(e) => {
            tracing::warn!("LLM gateway disabled: {e}");
            None
        }
    };
    let vaults = Arc::new(Vaults::new(&config.data_dir));
    let app = api::router(AppState {
        vaults: vaults.clone(),
        auth,
        gateway,
    });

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
