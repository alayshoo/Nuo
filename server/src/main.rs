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
    }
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
