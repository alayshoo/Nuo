use std::{path::PathBuf, sync::Arc, time::Duration};

use anyhow::Context;
use clap::{Parser, Subcommand};
use nuo_server::{
    agent::{
        Agent, AgentConfig, ChatModel, SpeechModel, check_tools,
        finance_tools::{FinanceQuery, ProposeChanges},
        memory_tools,
        python_tool::RunPython,
        read_file::{ReadConfig, ReadFile},
        search_tools, skill_tools, time_tool,
        tools::Registry,
        web_search::{SearchConfig, WebSearch},
    },
    api::{self, AgentBuilder, AppState},
    auth::DeviceAuth,
    config::Config,
    finance::{
        fx::FxSync,
        strata::{self, ImportError},
    },
    gateway::{Gateway, RetryPolicy},
    hardening,
    python::Sandbox,
    restart,
    settings::Settings,
    update,
    vault::{Domain, Secret, VaultError, Vaults},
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
    /// Run the API server. Setting up, pairing, unlocking and settings are
    /// all done from the app.
    Serve {
        /// Internal: where the version before this one left the open
        /// vaults' keys, as it moved over to this one (see `restart`).
        #[arg(long, hide = true)]
        keys_fd: Option<i32>,
    },
    /// Install the newest release over this binary, if it's newer: run as
    /// root by the nuo-update timer. The running server moves over to it by
    /// itself, at a quiet moment.
    Update,
    /// Read the config and say whether it's right.
    Check,
    /// Load a Strata-V2 backup into the finance vault. Run it as the
    /// server's user, with the server set up (from the app); it may be
    /// running. Asks for the Nuo passphrase, which opens the vault here
    /// directly, and the backup's passphrase.
    ImportStrata {
        /// The backup file exported from Strata's Setup screen.
        file: PathBuf,
        /// Replace finance data already in the vault.
        #[arg(long)]
        replace: bool,
    },
    /// Internal: a web page's HTML on stdin, its text on stdout. The server
    /// runs itself this way, with limits, to read pages (see `web_read`).
    #[command(name = "html-to-text", hide = true)]
    HtmlToText { url: String },
}

fn main() -> anyhow::Result<()> {
    let cli = Cli::parse();
    // The page converter child: no runtime, no threads, so its memory
    // limit is all the converter's (see `web_read`). It holds no keys.
    if let Command::HtmlToText { url } = &cli.command {
        nuo_server::agent::web_read::child_main(url)?;
        return Ok(());
    }
    hardening::harden_process();
    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()?
        .block_on(run(cli))
}

async fn run(cli: Cli) -> anyhow::Result<()> {
    // The server logs its activity; one-off commands only warnings.
    let default_level = if matches!(cli.command, Command::Serve { .. } | Command::Update) {
        "info"
    } else {
        "warn"
    };
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::try_from_default_env().unwrap_or_else(|_| default_level.into()))
        .init();
    if let Command::Update = cli.command {
        // Not the config itself: the new version is the one to read it.
        return update_installed(&cli.config).await;
    }
    let config = Config::load(&cli.config)?;

    match cli.command {
        Command::Serve { keys_fd } => {
            let keys = keys_fd.map(restart::handed_over).unwrap_or_default();
            let auth = DeviceAuth::new(&config.data_dir);
            serve(config, auth, keys).await
        }
        Command::Check => {
            println!("{} is fine", cli.config.display());
            Ok(())
        }
        Command::ImportStrata { file, replace } => import_strata(&config, &file, replace),
        Command::Update | Command::HtmlToText { .. } => unreachable!("handled before config"),
    }
}

async fn update_installed(config: &std::path::Path) -> anyhow::Result<()> {
    let installed = std::env::current_exe()?;
    let current = env!("CARGO_PKG_VERSION");
    match update::update(&update::Source::default(), current, &installed, config).await? {
        Some(new) => {
            tracing::info!(from = current, to = %new, "installed; the server moves over when nothing is going on")
        }
        None => tracing::info!(version = current, "up to date"),
    }
    Ok(())
}

/// Decrypt a Strata backup and write it into the finance vault, opened
/// here with the Nuo passphrase; no other vault is touched. SQLite's
/// locking keeps this safe while the server has the same vault open (each
/// side waits for the other's writes), and the server sees the data at once.
fn import_strata(config: &Config, file: &std::path::Path, replace: bool) -> anyhow::Result<()> {
    let backup = std::fs::read(file).with_context(|| format!("reading {}", file.display()))?;
    let vaults = Vaults::new(&config.data_dir);
    if !vaults.is_initialized() {
        anyhow::bail!(
            "Nuo isn't set up in {} yet: set it up from the app first \
             (or run this as the server's user, with its config)",
            config.data_dir.display()
        );
    }
    // As another user, the vault's journal files would end up owned by
    // that user, and the server couldn't write its own vault.
    let owner = std::os::unix::fs::MetadataExt::uid(&std::fs::metadata(&config.data_dir)?);
    // SAFETY: geteuid has no preconditions.
    if owner != unsafe { libc::geteuid() } {
        anyhow::bail!(
            "run this as the user that owns {} (the server's), e.g. `sudo -u nuo nuo-server import-strata ...`",
            config.data_dir.display()
        );
    }
    let passphrase = Zeroizing::new(rpassword::prompt_password("Nuo passphrase: ")?);
    vaults
        .open_beside_server(Domain::Finance, Secret::Passphrase(passphrase.as_bytes()))
        .map_err(|e| match e {
            VaultError::WrongKey => anyhow::anyhow!("the Nuo passphrase is wrong"),
            e => e.into(),
        })?;
    let strata_passphrase =
        Zeroizing::new(rpassword::prompt_password("Strata backup passphrase: ")?);
    let result = (|| {
        let json = strata::decrypt(&backup, &strata_passphrase)?;
        let (created_at, ledger) = strata::parse(&json)?;
        vaults.with_conn_try(Domain::Finance, |conn| {
            strata::write(conn, &ledger, created_at, replace)
        })
    })();
    vaults.lock_all();
    let summary = result.map_err(|e| match e {
        ImportError::NotEmpty => anyhow::anyhow!(
            "the finance vault already has data; run again with --replace to overwrite it"
        ),
        ImportError::WrongPassphrase => anyhow::anyhow!("the Strata backup passphrase is wrong"),
        ImportError::NotABackup => anyhow::anyhow!("that file is not a Strata backup"),
        e => e.into(),
    })?;
    println!("{}", serde_json::to_string_pretty(&summary)?);
    Ok(())
}

async fn serve(config: Config, auth: DeviceAuth, keys: restart::Keys) -> anyhow::Result<()> {
    let installed = restart::Installed::new();
    nuo_server::calendar::holidays::use_file(config.holidays.table.clone());
    let build = agent_builder(&config).await;
    let vaults = Arc::new(Vaults::new(&config.data_dir));
    let mut state = AppState::new(vaults.clone(), auth, build);
    if config.fx.enabled {
        match FxSync::new(&config.fx.url) {
            Ok(fx) => {
                tokio::spawn(fx.clone().run(vaults.clone()));
                state = state.with_fx(fx);
            }
            Err(e) => tracing::warn!(error = %e, "exchange rates off: client could not start"),
        }
    }
    match nuo_server::calendar::links::Links::new() {
        Ok(links) => {
            tokio::spawn(links.clone().run(vaults.clone()));
            state = state.with_links(links);
        }
        Err(e) => tracing::warn!(error = %e, "calendar links off: client could not start"),
    }
    if config.parcels.enabled {
        match nuo_server::parcels::Tracker::new(&config.parcels.url) {
            Ok(parcels) => {
                tokio::spawn(parcels.clone().run(vaults.clone()));
                state = state.with_parcels(parcels);
            }
            Err(e) => tracing::warn!(error = %e, "parcel tracking off: client could not start"),
        }
    }
    state.resume(keys).await;
    tokio::spawn(api::run_background(state.clone()));
    tokio::spawn(api::run_reminders(state.clone()));
    let app = api::router(state.clone());

    let listener = tokio::net::TcpListener::bind(config.bind)
        .await
        .with_context(|| format!("binding {}", config.bind))?;
    tracing::info!(addr = %config.bind, "listening");
    // Kept through a move: the signal must still stop the server then.
    let (stop, stopping) = tokio::sync::watch::channel(false);
    tokio::spawn(async move {
        shutdown_signal().await;
        let _ = stop.send(true);
    });
    let mut stopped = stopping.clone();
    let (moving, moved) = tokio::sync::oneshot::channel::<()>();
    // Callers' addresses: pairing waits are kept per address.
    let server = axum::serve(
        listener,
        app.into_make_service_with_connect_info::<std::net::SocketAddr>(),
    )
    .with_graceful_shutdown(async move {
        tokio::select! { _ = stopped.wait_for(|s| *s) => {}, Ok(()) = moved => {} }
    })
    .into_future();
    let mut server = std::pin::pin!(server);
    tokio::select! {
        stopped = &mut server => stopped?,
        (path, _quiet) = new_version(installed, &state) => {
            let _ = moving.send(());
            // Answers on their way get to finish; a stream left open doesn't hold it up.
            let _ = tokio::time::timeout(Duration::from_secs(10), server).await;
            let keys = {
                let vaults = vaults.clone();
                tokio::task::spawn_blocking(move || vaults.lock_keeping_keys()).await?
            };
            if *stopping.borrow() {
                tracing::info!("stopped; all vaults locked");
                return Ok(());
            }
            tracing::info!("moving over to the new version");
            // An error, so systemd starts the server again: on the new version, locked.
            return Err(restart::become_new(&path, keys));
        }
    }

    vaults.lock_all();
    tracing::info!("stopped; all vaults locked");
    Ok(())
}

/// How to build the agent once the phone has set an API key and a chat
/// model. The tools are checked once, here: a missing piece turns its tool
/// off with a warning rather than stopping the server.
async fn agent_builder(config: &Config) -> AgentBuilder {
    let mut tools = Registry::new();
    tools.register(Arc::new(FinanceQuery));
    tools.register(Arc::new(ProposeChanges));
    memory_tools::register(&mut tools);
    nuo_server::agent::calendar_tools::register(&mut tools);
    search_tools::register(&mut tools);
    check_tools::register(&mut tools);
    time_tool::register(&mut tools);
    nuo_server::agent::chart_tool::register(&mut tools);
    nuo_server::agent::ask_tool::register(&mut tools);
    nuo_server::agent::notify_tool::register(&mut tools);
    nuo_server::agent::task_tools::register(&mut tools);
    skill_tools::register(&mut tools);
    match Sandbox::new(config.python.clone()) {
        Err(e) => tracing::warn!("run_python disabled: {e}"),
        Ok(sandbox) => match sandbox.probe().await {
            Ok(()) => tools.register(Arc::new(RunPython::new(Arc::new(sandbox)))),
            Err(e) => tracing::warn!("run_python disabled: {e}"),
        },
    }
    let openrouter = config.openrouter.clone();
    let mut agent_config = config.agent.clone();
    // Not firecrawl: OpenRouter refuses it under ZDR, and it costs the most.
    const ENGINES: &[&str] = &["exa", "auto", "native", "parallel", "perplexity"];
    if !ENGINES.contains(&agent_config.search_engine.as_str()) {
        tracing::warn!(
            engine = %agent_config.search_engine,
            "search_engine must be one of {}; using exa",
            ENGINES.join(", ")
        );
        agent_config.search_engine = "exa".into();
    }
    agent_config.search_max_results = agent_config
        .search_max_results
        .clamp(1, nuo_server::agent::web_search::MAX_TOTAL_RESULTS);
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
        let gateway = Arc::new(gateway);
        let speech: Arc<dyn SpeechModel> = gateway.clone();
        let gateway: Arc<dyn ChatModel> = gateway;
        let mut tools = tools.clone();
        tools.register(Arc::new(WebSearch::new(
            gateway.clone(),
            SearchConfig {
                model: settings.search_model_id().unwrap_or(&model).to_string(),
                reasoning: settings.search_reasoning.clone(),
                engine: agent_config.search_engine.clone(),
                max_results: agent_config.search_max_results,
            },
        )));
        let reader = Arc::new(ReadFile::new(
            gateway.clone(),
            ReadConfig {
                model: settings.reading_model_id().unwrap_or(&model).to_string(),
                reasoning: settings.reading_reasoning.clone(),
            },
        ));
        tools.register(reader.clone());
        // Web pages: PDFs and pictures at a link are read like a sent file.
        let web_read = nuo_server::agent::web_read::WebRead::new(
            nuo_server::web_fetch::Fetcher::new(),
            Some(reader),
        );
        // Pages are turned into text by this same binary, in a child with limits.
        let web_read =
            web_read.with_converter(nuo_server::agent::web_read::Converter::for_server());
        tools.register(Arc::new(web_read));
        let agent = Agent::new(
            gateway,
            model,
            tools,
            AgentConfig {
                title_model: settings.title_model.clone(),
                search_model: settings.search_model.clone(),
                chat_reasoning: settings.chat_reasoning.clone(),
                title_reasoning: settings.title_reasoning.clone(),
                currency: settings.currency().to_string(),
                zone: settings.zone(),
                compaction_model: settings.compaction_model.clone(),
                compaction_reasoning: settings.compaction_reasoning.clone(),
                compaction_tokens: settings.compaction_tokens(),
                ..agent_config.clone()
            },
        );
        Some(Arc::new(match settings.transcription_model.clone() {
            Some(m) => agent.with_speech(speech, m),
            None => agent,
        }))
    })
}

/// Waits until a newer binary is installed and nothing is going on; what it
/// returns keeps it so.
async fn new_version(
    installed: Option<restart::Installed>,
    state: &AppState,
) -> (PathBuf, tokio::sync::MutexGuard<'_, ()>) {
    let Some(mut installed) = installed else {
        return std::future::pending().await;
    };
    loop {
        tokio::time::sleep(LOOK_FOR_UPDATE).await;
        let (back, replaced) = match tokio::task::spawn_blocking(move || {
            let replaced = installed.replaced();
            (installed, replaced)
        })
        .await
        {
            Ok(r) => r,
            Err(_) => return std::future::pending().await,
        };
        installed = back;
        if replaced && let Some(quiet) = state.hold_quiet().await {
            return (installed.path().to_path_buf(), quiet);
        }
    }
}

/// How often the server looks for a newer binary in its place.
const LOOK_FOR_UPDATE: Duration = Duration::from_secs(15);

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
