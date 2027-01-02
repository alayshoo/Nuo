//! HTTP API. All but a few routes need a paired device's token: the phone's
//! for everything, or a computer's for the calendar, the notes and the docs.

use std::{
    collections::{HashMap, HashSet},
    net::{IpAddr, SocketAddr},
    sync::{Arc, Mutex},
};

use axum::{
    Json, Router,
    extract::{
        ConnectInfo, DefaultBodyLimit, Extension, Path, Query, Request, State,
        rejection::{JsonRejection, PathRejection},
    },
    http::{StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, patch, post, put},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use secrecy::{ExposeSecret, SecretString};
use serde::{Deserialize, Serialize};
use serde_json::json;
use zeroize::Zeroizing;

use crate::health::{self, HealthError};
use crate::{
    agent::{
        Agent, AgentError, EmptyAnswer, EmptyWhy, EventSink, StopReason, TraceStep, TurnUsage,
        tools::{Kind, MakeWay, TurnContext, Workspace},
    },
    auth::{self, Computer, Device as PairedDevice, DeviceAuth, PairError},
    chat,
    finance::{
        changes::{self, ApplyError, RevertError},
        fx::{self, FxSync, Latest, SyncError},
        goals::{self, Goal, GoalChange, GoalError, NewGoal},
        holdings::{
            self, AssetClassChange, CategoryChange, HoldingError, InstitutionChange, NewAssetClass,
            NewCategory, NewInstitution, NewProduct, NewSnapshot, NewTransaction, ProductChange,
            SnapshotChange, TransactionChange,
        },
        ledger::{self, AssetClass, Category, Institution, Ledger, Product, Snapshot, Transaction},
    },
    gateway::{GatewayError, Message},
    keys::KdfParams,
    memory::{self, Memory, MemoryError},
    proposals::{self, Proposal},
    search,
    settings::{self, Settings, SettingsChange, SettingsError, SettingsView},
    user_skills::{self, SkillError, UserSkill},
    vault::{Domain, KEY_LEN, Secret, VaultError, VaultState, Vaults},
};

/// Builds the agent from the phone's settings: None until they hold an API
/// key and a chat model.
pub type AgentBuilder = Arc<dyn Fn(&Settings) -> Option<Arc<Agent>> + Send + Sync>;

#[derive(Clone)]
pub struct AppState {
    pub vaults: Arc<Vaults>,
    pub auth: DeviceAuth,
    agents: Arc<Agents>,
    /// Pairing attempts, one at a time, with a wait after wrong keys, per
    /// caller address (None when the server isn't told it, as in tests).
    pairing: Arc<tokio::sync::Mutex<HashMap<Option<IpAddr>, PairingBackoff>>>,
    /// Conversations with a turn in flight, or being compacted.
    chat_busy: Arc<Mutex<HashSet<i64>>>,
    /// Of those, the ones being compacted: a turn waits for these.
    chat_compacting: Arc<Mutex<HashSet<i64>>>,
    /// Why the last compaction of a conversation failed, until another
    /// starts there: for the app to say. Forgotten at lock.
    compaction_errors: Arc<Mutex<HashMap<i64, CompactionFailure>>>,
    /// Of the busy ones, those running a check: a message waits for these too.
    chat_checking: Arc<Mutex<HashSet<i64>>>,
    /// Messages waiting for their conversation, by conversation: a check
    /// due there waits for them, so they don't queue behind every check.
    chat_waiting: Arc<Mutex<HashMap<i64, usize>>>,
    /// Turns answering the user, by conversation: asked to end after the
    /// round they are on while another message waits for them.
    chat_answering: Arc<Mutex<HashMap<i64, Arc<MakeWay>>>>,
    /// Keeps exchange rates current; None if the config turns it off.
    fx: Option<Arc<FxSync>>,
    /// Fetches calendar links; None where the client couldn't start (and in tests).
    links: Option<Arc<crate::calendar::links::Links>>,
    /// Follows parcels; None where it's turned off (and in most tests).
    parcels: Option<Arc<crate::parcels::Tracker>>,
    /// Pushes notifications to the phone (see `push`).
    pub push: Arc<crate::push::Pusher>,
    /// Wakes the background loop (see [`run_background`]) before its next
    /// look: work was handed to a thread, or a thread reported back.
    pub background: Arc<crate::tasks::Background>,
    /// Threads running at once.
    threads: Arc<tokio::sync::Semaphore>,
    /// What's under way, for a restart to wait for (see [`AppState::hold_quiet`]).
    work: Arc<Work>,
}

/// Turns, compactions and requests under way, and when one last came or ended.
#[derive(Default)]
struct Work {
    turns: std::sync::atomic::AtomicUsize,
    asked: Mutex<Option<std::time::Instant>>,
}

/// A turn or a request, counted in [`Work`] while this lives.
struct Turning(Arc<Work>);

impl Turning {
    fn new(state: &AppState) -> Self {
        state
            .work
            .turns
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        Self(state.work.clone())
    }
}

impl Drop for Turning {
    fn drop(&mut self) {
        *self.0.asked.lock().unwrap() = Some(std::time::Instant::now());
        self.0
            .turns
            .fetch_sub(1, std::sync::atomic::Ordering::SeqCst);
    }
}

/// How long no device has to have asked for anything before the server
/// moves to a newer version: it's away for a few seconds.
const QUIET: std::time::Duration = std::time::Duration::from_secs(20);

/// The agent of the moment. Built at unlock and after every settings
/// change, dropped at lock, so the API key is in memory only while the
/// vaults are open. A turn keeps the agent it started with.
struct Agents {
    build: AgentBuilder,
    current: std::sync::RwLock<Option<Arc<Agent>>>,
    /// Held across every unlock, lock, rebuild and clear, so they happen
    /// one at a time and in order: a slow rebuild can't put back an agent
    /// a later lock removed, a lock can't run while an unlock is still
    /// opening vaults, and chat (which takes it briefly) never sees vaults
    /// that are open while their agent is still being built.
    changing: tokio::sync::Mutex<()>,
}

impl AppState {
    pub fn new(vaults: Arc<Vaults>, auth: DeviceAuth, build: AgentBuilder) -> Self {
        Self {
            vaults,
            auth,
            agents: Arc::new(Agents {
                build,
                current: Default::default(),
                changing: Default::default(),
            }),
            pairing: Arc::default(),
            chat_busy: Arc::default(),
            chat_compacting: Arc::default(),
            compaction_errors: Arc::default(),
            chat_checking: Arc::default(),
            chat_waiting: Arc::default(),
            chat_answering: Arc::default(),
            fx: None,
            links: None,
            parcels: None,
            push: Arc::default(),
            background: Arc::default(),
            threads: Arc::new(tokio::sync::Semaphore::new(MAX_THREADS)),
            work: Arc::default(),
        }
    }

    /// If nothing is going on, a hold that keeps it so: no turn starts, and
    /// nothing is unlocked, locked or set, while it's kept.
    pub async fn hold_quiet(&self) -> Option<tokio::sync::MutexGuard<'_, ()>> {
        let hold = self.agents.changing.lock().await;
        let quiet = self.work.turns.load(std::sync::atomic::Ordering::SeqCst) == 0
            && self.chat_compacting.lock().unwrap().is_empty()
            && self
                .work
                .asked
                .lock()
                .unwrap()
                .is_none_or(|t| t.elapsed() >= QUIET);
        quiet.then_some(hold)
    }

    /// Open the vaults that were open in the version before this one, and
    /// go on as after an unlock (see `restart`).
    pub async fn resume(&self, keys: crate::restart::Keys) {
        if keys.is_empty() {
            return;
        }
        let _one = self.agents.changing.lock().await;
        let vaults = self.vaults.clone();
        let _ = tokio::task::spawn_blocking(move || {
            for (domain, key) in keys {
                // Left locked: the phone opens it with the rest.
                if let Err(e) = vaults.unlock(domain, &key, false) {
                    tracing::warn!(domain = domain.as_str(), error = %e, "not open after the update");
                }
            }
        })
        .await;
        self.rebuild_agent().await;
        self.wake_syncs();
    }

    /// The vaults are open: what waits for them can go on.
    fn wake_syncs(&self) {
        if let Some(fx) = &self.fx {
            fx.wake();
        }
        if let Some(links) = &self.links {
            links.wake();
        }
        if let Some(parcels) = &self.parcels {
            parcels.wake();
        }
    }

    /// Pushes go through `push` (a stand-in for Firebase, in tests).
    pub fn with_push(mut self, push: Arc<crate::push::Pusher>) -> Self {
        self.push = push;
        self
    }

    /// Calendar links are fetched by `links`, woken at every unlock.
    pub fn with_links(mut self, links: Arc<crate::calendar::links::Links>) -> Self {
        self.links = Some(links);
        self
    }

    /// Parcels are followed by `parcels`, woken at every unlock and when one is added.
    pub fn with_parcels(mut self, parcels: Arc<crate::parcels::Tracker>) -> Self {
        self.parcels = Some(parcels);
        self
    }

    /// Exchange rates are fetched by `fx`, woken at every unlock.
    pub fn with_fx(mut self, fx: Arc<FxSync>) -> Self {
        self.fx = Some(fx);
        self
    }

    pub fn agent(&self) -> Option<Arc<Agent>> {
        self.agents.current.read().unwrap().clone()
    }

    /// Build the agent again from the stored settings (none if the
    /// settings vault isn't open). The caller holds `agents.changing`.
    async fn rebuild_agent(&self) {
        let vaults = self.vaults.clone();
        let stored =
            tokio::task::spawn_blocking(move || vaults.with_conn(Domain::Settings, settings::load))
                .await;
        let agent = match stored {
            Ok(Ok(s)) => (self.agents.build)(&s),
            _ => None,
        };
        match &agent {
            Some(a) => tracing::info!(model = a.model_id(), tools = ?a.tool_names(), "agent ready"),
            None => tracing::info!("chat off: no API key or chat model set"),
        }
        *self.agents.current.write().unwrap() = agent;
    }
}

/// Chat carries one message (at most MAX_MESSAGE_CHARS) and the files sent
/// with it, in base64 (at most MAX_UPLOAD_TOTAL); the history is the server's.
const CHAT_BODY_LIMIT: usize = (MAX_UPLOAD_TOTAL / 3 + 1) * 4 + 1024 * 1024;

pub fn router(state: AppState) -> Router {
    let phone = Router::new()
        .route("/v1/status", get(status))
        .route("/v1/unlock", post(unlock))
        .route("/v1/lock", post(lock))
        .route("/v1/settings", get(get_settings).patch(update_settings))
        .route("/v1/finance/ledger", get(get_ledger))
        .route("/v1/finance/goals", get(list_goals).post(create_goal))
        .route(
            "/v1/finance/goals/{id}/sources/{product_id}",
            put(set_goal_source).delete(remove_goal_source),
        )
        .route("/v1/finance/fx", get(get_fx))
        .route("/v1/finance/fx/sync", post(sync_fx))
        .route(
            "/v1/finance/goals/{id}",
            patch(update_goal).delete(delete_goal),
        )
        .route("/v1/finance/institutions", post(create_institution))
        .route(
            "/v1/finance/institutions/{id}",
            patch(update_institution).delete(delete_institution),
        )
        .route("/v1/finance/asset_classes", post(create_asset_class))
        .route(
            "/v1/finance/asset_classes/{id}",
            patch(update_asset_class).delete(delete_asset_class),
        )
        .route("/v1/finance/categories", post(create_category))
        .route(
            "/v1/finance/categories/{id}",
            patch(update_category).delete(delete_category),
        )
        .route("/v1/finance/products", post(create_product))
        .route(
            "/v1/finance/products/{id}",
            patch(update_product).delete(delete_product),
        )
        .route("/v1/finance/snapshots", post(create_snapshot))
        .route(
            "/v1/finance/snapshots/{id}",
            patch(update_snapshot).delete(delete_snapshot),
        )
        .route("/v1/finance/transactions", post(create_transaction))
        .route(
            "/v1/finance/transactions/{id}",
            patch(update_transaction).delete(delete_transaction),
        )
        .route(
            "/v1/transcribe",
            post(transcribe).layer(DefaultBodyLimit::max(MAX_AUDIO_BYTES)),
        )
        .route("/v1/main", get(get_main))
        .route("/v1/conversations/{id}/reset", post(reset_now))
        .route("/v1/conversations/search", get(search_conversations))
        .route("/v1/conversations/{id}/files/{file_id}", get(get_file))
        .route("/v1/conversations/{id}/read", post(mark_read))
        .route("/v1/checks", get(list_checks))
        .route("/v1/tasks", get(list_tasks))
        .route("/v1/tasks/{id}", get(get_task).patch(update_task))
        .route("/v1/notifications", get(list_notifications))
        .route("/v1/notifications/read", post(read_notifications))
        .route(
            "/v1/push/devices",
            post(register_device).delete(forget_device),
        )
        .route("/v1/checks/{id}", axum::routing::delete(cancel_check))
        .route("/v1/proposals", get(pending_proposals))
        .route("/v1/finance/records/{id}/revert", post(revert_record))
        .route("/v1/computers", get(list_computers))
        .route("/v1/computers/code", post(computer_code))
        .route("/v1/computers/{id}", axum::routing::delete(remove_computer))
        .route(
            "/v1/health/upload",
            post(upload_health).layer(DefaultBodyLimit::max(HEALTH_BODY_LIMIT)),
        )
        .route("/v1/health/backup", get(health_backup))
        .route("/v1/health/rows", get(health_rows))
        .route("/v1/health/forget", post(forget_health))
        .route("/v1/memories", get(list_memories).post(create_memory))
        .route("/v1/memories/changes", get(memory_changes))
        .route(
            "/v1/memories/{id}",
            get(get_memory).patch(edit_memory).delete(delete_memory),
        )
        .route("/v1/memories/{id}/restore", post(restore_memory))
        .route("/v1/skills", get(list_skills).post(create_skill))
        .route(
            "/v1/skills/{id}",
            get(get_skill).patch(edit_skill).delete(delete_skill),
        )
        .route("/v1/skills/{id}/restore", post(restore_skill))
        .route_layer(middleware::from_fn_with_state(state.clone(), require_phone));

    // The chats started on a computer, which computers reach too, and what
    // was proposed in them. A computer asking for another chat, or for what
    // was proposed in one, is told there is no such one.
    let guard = |of: ChatOf| middleware::from_fn_with_state((state.clone(), of), require_chat);
    let chats = Router::new()
        .route(
            "/v1/conversations/{id}",
            get(get_conversation)
                .patch(rename_conversation)
                .delete(delete_conversation),
        )
        .route(
            "/v1/conversations/{id}/make_way",
            post(make_way).delete(keep_going),
        )
        .route("/v1/conversations/{id}/stop", post(stop_turn))
        .route("/v1/conversations/{id}/compact", post(compact_now))
        .route_layer(guard(ChatOf::Conversation));
    let proposed = Router::new()
        .route("/v1/proposals/{id}", get(get_proposal))
        .route("/v1/proposals/{id}/approve", post(approve_proposal))
        .route("/v1/proposals/{id}/reject", post(reject_proposal))
        .route_layer(guard(ChatOf::Proposal));
    let records = Router::new()
        .route("/v1/calendar/records/{id}/revert", post(cal_revert))
        .route_layer(guard(ChatOf::CalendarRecord));

    // What a computer reaches too: the calendar, the notes (with their
    // parcels), the docs and its chats, nothing else. A route added here is open to every paired computer.
    let shared = Router::new()
        // These two know which device asks: see `ChatBody::from` and the list.
        .route(
            "/v1/chat",
            post(chat).layer(DefaultBodyLimit::max(CHAT_BODY_LIMIT)),
        )
        .route(
            "/v1/chat/stream",
            post(chat_stream).layer(DefaultBodyLimit::max(CHAT_BODY_LIMIT)),
        )
        .route("/v1/conversations", get(list_conversations))
        .route("/v1/calendar/calendars", get(cal_list).post(cal_create))
        .route(
            "/v1/calendar/calendars/{id}",
            axum::routing::patch(cal_change).delete(cal_delete),
        )
        .route("/v1/calendar/calendars/{id}/refresh", post(cal_refresh))
        .route("/v1/calendar/calendars/{id}/merge", post(cal_merge))
        .route("/v1/calendar/links", post(cal_subscribe))
        .route("/v1/calendar/holidays", get(cal_holidays))
        .route(
            "/v1/calendar/import",
            post(cal_import).layer(DefaultBodyLimit::max(
                // JSON escapes each line break (\r\n → 4 bytes) and more: room for twice the file.
                crate::calendar::ics::MAX_BYTES * 2 + 64 * 1024,
            )),
        )
        .route(
            "/v1/calendar/events",
            get(cal_events).post(cal_event_create),
        )
        .route(
            "/v1/calendar/events/{id}",
            axum::routing::patch(cal_event_change).delete(cal_event_delete),
        )
        .route("/v1/calendar/copy", get(cal_copy))
        // A note at its limits (1000 lines of 1000 characters, each up to four bytes) is past the default.
        .route(
            "/v1/notes",
            get(notes_list)
                .post(note_create)
                .layer(DefaultBodyLimit::max(NOTE_BODY_LIMIT)),
        )
        .route(
            "/v1/notes/{id}",
            axum::routing::patch(note_change)
                .delete(note_delete)
                .layer(DefaultBodyLimit::max(NOTE_BODY_LIMIT)),
        )
        .route(
            "/v1/documents",
            get(documents_since)
                .post(document_create)
                .layer(DefaultBodyLimit::max(NOTE_BODY_LIMIT)),
        )
        .route(
            "/v1/documents/{id}",
            axum::routing::patch(document_change)
                .delete(document_delete)
                .layer(DefaultBodyLimit::max(NOTE_BODY_LIMIT)),
        )
        .route(
            "/v1/documents/files/{hash}",
            get(document_file)
                .put(document_file_put)
                .layer(DefaultBodyLimit::max(crate::documents::MAX_FILE_BYTES)),
        )
        .route("/v1/parcels/find", post(parcel_find))
        .route("/v1/parcels/look", post(parcel_look))
        .route_layer(middleware::from_fn_with_state(
            state.clone(),
            require_device,
        ));

    // Without a token: what a device needs before it has one.
    let open = Router::new()
        .route("/healthz", get(|| async { "ok" }))
        .route("/v1/kdf", get(kdf))
        .route("/v1/setup", post(setup))
        .route("/v1/pair", post(pair))
        .route("/v1/computers/pair", post(pair_computer));

    Router::new()
        .merge(open)
        .merge(shared)
        .merge(chats)
        .merge(proposed)
        .merge(records)
        .merge(phone)
        .with_state(state)
}

/// The token a request came with.
fn bearer(headers: &axum::http::HeaderMap) -> Option<&str> {
    let value = headers.get(header::AUTHORIZATION)?.to_str().ok()?;
    value.strip_prefix("Bearer ")
}

fn device(state: &AppState, req: &Request) -> Result<PairedDevice, ApiError> {
    let token = bearer(req.headers()).ok_or(ApiError::Unauthorized)?;
    match state.auth.device(token) {
        Ok(Some(PairedDevice::RemovedComputer)) => Err(ApiError::ComputerRemoved),
        Ok(d) => d.ok_or(ApiError::Unauthorized),
        Err(e) => {
            tracing::error!(error = %e, "reading the paired devices");
            Err(ApiError::Internal)
        }
    }
}

/// Lets the phone through, and no computer.
async fn require_phone(State(state): State<AppState>, req: Request, next: Next) -> Response {
    // Writing out a recording, say, can take minutes: it's waited for.
    let _under_way = Turning::new(&state);
    match device(&state, &req) {
        Ok(PairedDevice::Phone) => next.run(req).await,
        Ok(_) => ApiError::PhoneOnly.into_response(),
        Err(e) => e.into_response(),
    }
}

/// Lets any paired device through, and tells the handler which.
async fn require_device(State(state): State<AppState>, mut req: Request, next: Next) -> Response {
    let _under_way = Turning::new(&state);
    match device(&state, &req) {
        Ok(d) => {
            req.extensions_mut().insert(d);
            next.run(req).await
        }
        Err(e) => e.into_response(),
    }
}

/// What a route's `{id}` is of, to find the chat it belongs to.
#[derive(Clone, Copy)]
enum ChatOf {
    Conversation,
    Proposal,
    CalendarRecord,
}

impl ChatOf {
    /// What a computer is told of an `{id}` it may not see: as if there were none.
    fn not_found(self) -> ApiError {
        match self {
            ChatOf::Conversation => ApiError::ConversationNotFound,
            ChatOf::Proposal => ApiError::ProposalNotFound,
            ChatOf::CalendarRecord => ApiError::RecordNotFound,
        }
    }
}

/// Lets the phone through, and a computer only to a chat started on one.
async fn require_chat(
    State((state, of)): State<(AppState, ChatOf)>,
    id: Result<Path<i64>, PathRejection>,
    req: Request,
    next: Next,
) -> Response {
    let _under_way = Turning::new(&state);
    let allowed = match device(&state, &req) {
        Ok(PairedDevice::Phone) => Ok(()),
        Ok(_) => match id {
            Ok(Path(id)) => computer_reaches(&state, of, id).await,
            Err(_) => Err(of.not_found()),
        },
        Err(e) => Err(e),
    };
    match allowed {
        Ok(()) => next.run(req).await,
        Err(e) => e.into_response(),
    }
}

/// Fine if `id` is, or was proposed in, a chat started on a computer.
async fn computer_reaches(state: &AppState, of: ChatOf, id: i64) -> Result<(), ApiError> {
    let chat = match of {
        ChatOf::Conversation => Some(id),
        ChatOf::Proposal => chat_db(state, move |c| proposals::get(c, id))
            .await?
            .map(|p| p.conversation_id),
        ChatOf::CalendarRecord => calendar_db(state, move |c| {
            Ok(crate::calendar::changes::proposal_of_record(c, id)?)
        })
        .await?
        .map(|(_, chat, _)| chat),
    };
    let chat = chat.ok_or_else(|| of.not_found())?;
    match chat_db(state, move |c| chat::kind(c, chat)).await? {
        Kind::Computer => Ok(()),
        _ => Err(of.not_found()),
    }
}

#[derive(Serialize)]
struct Status {
    /// The server's own.
    version: &'static str,
    /// False until the server is set up (from the app, `/v1/setup`).
    initialized: bool,
    vaults: Vec<VaultStatus>,
    /// Null when chat is off: locked, or no API key or chat model set
    /// (`/v1/settings`).
    agent: Option<AgentStatus>,
}

#[derive(Serialize)]
struct AgentStatus {
    model: String,
    title_model: String,
    search_model: String,
    /// Summarizes long conversations; see `compaction_tokens` in settings.
    compaction_model: String,
    tools: Vec<&'static str>,
    /// Skills the model can load (their tools are in `tools` too).
    skills: Vec<&'static str>,
}

#[derive(Serialize)]
struct VaultStatus {
    domain: Domain,
    state: VaultState,
}

async fn status(State(state): State<AppState>) -> Json<Status> {
    Json(Status {
        version: env!("CARGO_PKG_VERSION"),
        initialized: state.vaults.is_initialized(),
        vaults: Domain::ALL
            .into_iter()
            .map(|domain| VaultStatus {
                domain,
                state: state.vaults.state(domain),
            })
            .collect(),
        agent: state.agent().map(|a| AgentStatus {
            model: a.model_id().into(),
            title_model: a.title_model_id().into(),
            search_model: a.search_model_id().into(),
            compaction_model: a.compaction_model_id().into(),
            tools: a.tool_names(),
            skills: a.skill_names(),
        }),
    })
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SetupBody {
    /// The Argon2id parameters the phone derived the master key with.
    kdf: KdfParams,
    /// The 32-byte master key, base64.
    master_key: SecretString,
}

#[derive(Serialize)]
struct Paired {
    /// Shown once: the phone keeps it; the server keeps only its hash.
    device_token: String,
}

/// First-time setup from the phone, which chose the passphrase and derived
/// the master key itself: the passphrase never leaves it. Open only until
/// the server is set up (`already_initialized` after). Creates the vaults,
/// leaves them locked, and pairs the phone.
async fn setup(
    State(state): State<AppState>,
    body: Result<Json<SetupBody>, JsonRejection>,
) -> Result<(StatusCode, Json<Paired>), ApiError> {
    if state.vaults.is_initialized() {
        return Err(VaultError::AlreadyInitialized.into());
    }
    let Json(body) = body.map_err(|_| ApiError::BadRequest)?;
    body.kdf
        .check_chosen()
        .map_err(|what| ApiError::InvalidKdf(what.into()))?;
    let key = master_key(&body.master_key)?;
    let vaults = state.vaults.clone();
    tokio::task::spawn_blocking(move || vaults.init_with_master_key(&key, body.kdf))
        .await
        .map_err(|_| ApiError::Internal)??;
    // Computers left from vaults that are gone don't get into the new ones.
    let token = state
        .auth
        .forget_computers()
        .and_then(|()| state.auth.pair())
        .map_err(|e| {
            tracing::error!(error = %e, "pairing after setup");
            ApiError::Internal
        })?;
    tracing::info!("set up from the phone, and paired it");
    Ok((
        StatusCode::CREATED,
        Json(Paired {
            device_token: token.to_string(),
        }),
    ))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct PairBody {
    /// The 32-byte master key, base64.
    master_key: SecretString,
}

/// Pair a phone that proves it knows the passphrase, by the master key
/// derived from it (`/v1/kdf` has the parameters). Revokes the previously
/// paired phone; computers stay paired. Attempts are taken one at a time, and each wrong key
/// doubles the wait before the next from the same address (1 s up to
/// 60 s): one device sending wrong keys can't keep another from pairing.
async fn pair(
    State(state): State<AppState>,
    peer: Option<Extension<ConnectInfo<SocketAddr>>>,
    body: Result<Json<PairBody>, JsonRejection>,
) -> Result<Json<Paired>, ApiError> {
    let Json(body) = body.map_err(|_| ApiError::BadRequest)?;
    let key = master_key(&body.master_key)?;
    let peer = peer.map(|Extension(ConnectInfo(addr))| addr.ip());
    let mut peers = state.pairing.lock().await;
    let now = std::time::Instant::now();
    // Forget an address an hour after its last wrong key, so the map stays
    // small; until then its wait keeps growing, up to the maximum.
    peers.retain(|_, b| b.next_attempt.is_some_and(|t| now < t + PAIR_FORGET_AFTER));
    let backoff = peers.entry(peer).or_default();
    if let Some(next) = backoff.next_attempt
        && now < next
    {
        return Err(ApiError::TooManyAttempts((next - now).as_secs() + 1));
    }
    let vaults = state.vaults.clone();
    let forget_key = key.clone();
    let checked = tokio::task::spawn_blocking(move || {
        vaults.verify(Secret::MasterKey(&key))?;
        // The phone being cut off gets no more pushes either. Before the new
        // token, so that one failing leaves nothing half done; the vaults may
        // well be locked.
        vaults.with_master_key(Domain::Chat, &key, crate::push::forget_all)
    })
    .await
    .map_err(|_| ApiError::Internal)?;
    match checked {
        Ok(_) => {
            peers.remove(&peer);
        }
        Err(e) => {
            if matches!(e, VaultError::WrongKey) {
                backoff.wait = (backoff.wait * 2).clamp(PAIR_FIRST_WAIT, PAIR_MAX_WAIT);
                backoff.next_attempt = Some(std::time::Instant::now() + backoff.wait);
                tracing::warn!(
                    peer = ?peer,
                    wait_secs = backoff.wait.as_secs(),
                    "pairing with a wrong key"
                );
            }
            return Err(e.into());
        }
    }
    let token = state.auth.pair().map_err(|e| {
        tracing::error!(error = %e, "pairing");
        ApiError::Internal
    })?;
    // Again, for a registration that got in before the old token stopped
    // working; any later one is refused (see `register_device`).
    let vaults = state.vaults.clone();
    let again = tokio::task::spawn_blocking(move || {
        vaults.with_master_key(Domain::Chat, &forget_key, crate::push::forget_all)
    })
    .await;
    if !matches!(again, Ok(Ok(_))) {
        tracing::error!("the old phone's pushes may not have been stopped: pair again");
    }
    tracing::info!("phone paired; the previous phone is revoked");
    Ok(Json(Paired {
        device_token: token.to_string(),
    }))
}

/// The computers paired, oldest first.
async fn list_computers(State(state): State<AppState>) -> Result<Json<Vec<Computer>>, ApiError> {
    state.auth.computers().map(Json).map_err(|e| {
        tracing::error!(error = %e, "listing computers");
        ApiError::Internal
    })
}

#[derive(Serialize)]
struct ComputerCode {
    code: String,
    /// Seconds.
    expires_in: u64,
}

/// A one-time code to type on a computer, which pairs it. Asking again
/// replaces the one before.
async fn computer_code(State(state): State<AppState>) -> Result<Json<ComputerCode>, ApiError> {
    let code = state.auth.new_code().map_err(|e| {
        tracing::error!(error = %e, "making a pairing code");
        ApiError::Internal
    })?;
    Ok(Json(ComputerCode {
        code: code.to_string(),
        expires_in: auth::CODE_LIFETIME.as_secs(),
    }))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct PairComputerBody {
    code: SecretString,
    /// What the phone lists it as.
    name: String,
}

#[derive(Serialize)]
struct PairedComputer {
    /// Shown once: the server keeps only its hash.
    device_token: String,
    computer: Computer,
}

/// Pair a computer that has the phone's code. It gets a token of its own,
/// for the calendar, the notes and the docs only; the phone stays paired.
async fn pair_computer(
    State(state): State<AppState>,
    body: Result<Json<PairComputerBody>, JsonRejection>,
) -> Result<(StatusCode, Json<PairedComputer>), ApiError> {
    let Json(body) = body.map_err(|_| ApiError::BadRequest)?;
    let now = chrono::Utc::now().timestamp_millis();
    let (computer, token) = state
        .auth
        .pair_computer(body.code.expose_secret(), &body.name, now)
        .map_err(|e| match e {
            PairError::WrongCode => {
                tracing::warn!("a computer tried to pair with a code that doesn't work");
                ApiError::WrongCode
            }
            PairError::Invalid(why) => ApiError::InvalidComputer(why.into()),
            PairError::Other(e) => {
                tracing::error!(error = %e, "pairing a computer");
                ApiError::Internal
            }
        })?;
    tracing::info!(id = computer.id, "computer paired");
    Ok((
        StatusCode::CREATED,
        Json(PairedComputer {
            device_token: token.to_string(),
            computer,
        }),
    ))
}

/// Remove a computer: its token stops working at once. 204 when done.
async fn remove_computer(
    State(state): State<AppState>,
    id: Result<Path<String>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let Path(id) = id.map_err(|_| ApiError::ComputerNotFound)?;
    match state.auth.remove_computer(&id) {
        Ok(true) => {
            tracing::info!(id, "computer removed");
            Ok(StatusCode::NO_CONTENT)
        }
        Ok(false) => Err(ApiError::ComputerNotFound),
        Err(e) => {
            tracing::error!(error = %e, "removing a computer");
            Err(ApiError::Internal)
        }
    }
}

const PAIR_FIRST_WAIT: std::time::Duration = std::time::Duration::from_secs(1);
const PAIR_MAX_WAIT: std::time::Duration = std::time::Duration::from_secs(60);
const PAIR_FORGET_AFTER: std::time::Duration = std::time::Duration::from_secs(3600);

#[derive(Default)]
struct PairingBackoff {
    wait: std::time::Duration,
    next_attempt: Option<std::time::Instant>,
}

/// A base64 master key, exactly 32 bytes.
fn master_key(b64: &SecretString) -> Result<Zeroizing<[u8; KEY_LEN]>, ApiError> {
    let bytes = Zeroizing::new(
        STANDARD
            .decode(b64.expose_secret().as_bytes())
            .map_err(|_| ApiError::BadRequest)?,
    );
    let key: [u8; KEY_LEN] = bytes
        .as_slice()
        .try_into()
        .map_err(|_| ApiError::BadRequest)?;
    Ok(Zeroizing::new(key))
}

/// Salt and Argon2 parameters, so the phone can derive the master key itself.
async fn kdf(State(state): State<AppState>) -> Result<Json<KdfParams>, ApiError> {
    Ok(Json(state.vaults.kdf_params()?))
}

/// Exactly one of the two.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct UnlockBody {
    passphrase: Option<SecretString>,
    /// The 32-byte master key, base64.
    master_key: Option<SecretString>,
}

/// Unlock every vault.
async fn unlock(
    State(state): State<AppState>,
    Json(body): Json<UnlockBody>,
) -> Result<StatusCode, ApiError> {
    enum Owned {
        Passphrase(SecretString),
        MasterKey(Zeroizing<[u8; KEY_LEN]>),
    }
    let secret = match (body.passphrase, body.master_key) {
        (Some(p), None) => Owned::Passphrase(p),
        (None, Some(k)) => Owned::MasterKey(master_key(&k)?),
        _ => return Err(ApiError::BadRequest),
    };
    let _one = state.agents.changing.lock().await;
    let vaults = state.vaults.clone();
    let unlocked = tokio::task::spawn_blocking(move || match &secret {
        Owned::Passphrase(p) => vaults.unlock_all(Secret::Passphrase(p.expose_secret().as_bytes())),
        Owned::MasterKey(k) => vaults.unlock_all(Secret::MasterKey(k)),
    })
    .await
    .map_err(|_| ApiError::Internal)?;
    // Even after a failure: an unlock can fail late (creating a vault this
    // version added) with the others already open, and the agent should
    // match what is open.
    state.rebuild_agent().await;
    unlocked?;
    state.wake_syncs();
    Ok(StatusCode::NO_CONTENT)
}

/// Lock every vault: keys leave memory until the next unlock, and so does
/// the agent with the API key.
async fn lock(State(state): State<AppState>) -> Result<StatusCode, ApiError> {
    let _one = state.agents.changing.lock().await;
    *state.agents.current.write().unwrap() = None;
    state.compaction_errors.lock().unwrap().clear();
    // Blocking: waits for work in progress in each vault to finish.
    let vaults = state.vaults.clone();
    tokio::task::spawn_blocking(move || vaults.lock_all())
        .await
        .map_err(|_| ApiError::Internal)?;
    Ok(StatusCode::NO_CONTENT)
}

/// What the phone has set; whether there is an API key, never the key.
async fn get_settings(State(state): State<AppState>) -> Result<Json<SettingsView>, ApiError> {
    let s = vault_db(&state, Domain::Settings, |c| Ok(settings::load(c)?)).await?;
    Ok(Json(s.view()))
}

/// Change settings: a field left out stays, `null` clears it. The agent is
/// rebuilt with the result.
async fn update_settings(
    State(state): State<AppState>,
    body: Result<Json<SettingsChange>, JsonRejection>,
) -> Result<Json<SettingsView>, ApiError> {
    // The rejection text could quote the body, and so the key: not returned.
    let Json(change) = body.map_err(|e| match e {
        JsonRejection::MissingJsonContentType(_) => ApiError::BadRequest,
        _ => ApiError::InvalidSettings("not a settings object".into()),
    })?;
    let now = chrono::Utc::now().timestamp_millis();
    let new_push_key = change.firebase_service_account.is_some();
    // Written and rebuilt in order with other changes and locks.
    let _one = state.agents.changing.lock().await;
    let (before, s) = vault_db(&state, Domain::Settings, move |c| {
        let before = settings::load(c)?.zone();
        let after = settings::apply(c, change, now).map_err(|e| match e {
            SettingsError::Invalid(what) => ApiError::InvalidSettings(what.into()),
            SettingsError::Db(e) => e.into(),
        })?;
        Ok((before, after))
    })
    .await?;
    // A new time zone (the user travelled): waiting checks keep their local time.
    let after = s.zone();
    if after != before {
        match chat_db(&state, move |c| crate::checks::rezone(c, before, after)).await {
            Ok(moved) => tracing::info!(moved, zone = ?after.name(), "time zone changed"),
            Err(e) => tracing::warn!(error = ?e, "checks not moved to the new time zone"),
        }
    }
    if new_push_key {
        state.push.key_changed();
        // Notifications waiting on a key that didn't work go out with this one.
        let (push, vaults) = (state.push.clone(), state.vaults.clone());
        tokio::spawn(async move { push.flush(&vaults).await });
    }
    state.rebuild_agent().await;
    Ok(Json(s.view()))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ChatBody {
    /// Omit to start a new conversation.
    conversation_id: Option<i64>,
    /// May be empty when files are sent.
    message: String,
    /// Files sent with the message (photos, PDFs, CSVs).
    #[serde(default)]
    attachments: Vec<UploadBody>,
    /// Sent from a computer (see [`ChatBody::from`]): a new conversation is a
    /// computer's.
    #[serde(skip)]
    computer: bool,
    /// The person spoke the message, and `/v1/transcribe` wrote it out.
    #[serde(default)]
    dictated: bool,
}

impl ChatBody {
    /// The request as `device` may make it: a computer writes only in chats
    /// started on one, and sends no files.
    async fn from(mut self, state: &AppState, device: PairedDevice) -> Result<Self, ApiError> {
        if device != PairedDevice::Phone {
            if !self.attachments.is_empty() {
                return Err(ApiError::BadRequest);
            }
            if let Some(id) = self.conversation_id {
                computer_reaches(state, ChatOf::Conversation, id).await?;
            }
            self.computer = true;
        }
        Ok(self)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct UploadBody {
    name: String,
    media_type: String,
    /// The bytes, in base64.
    data: String,
}

/// Files one message may carry, and how large each and all may be.
const MAX_UPLOADS: usize = 10;
const MAX_UPLOAD_BYTES: usize = crate::agent::read_file::MAX_READ_BYTES;
const MAX_UPLOAD_TOTAL: usize = 30 * 1024 * 1024;

/// The files sent with a message, checked and decoded, with names of their
/// own once the conversation's are known (`chat::upload_name`).
fn decode_uploads(uploads: Vec<UploadBody>) -> Result<Vec<(String, String, Vec<u8>)>, ApiError> {
    if uploads.len() > MAX_UPLOADS {
        return Err(ApiError::InvalidAttachment(format!(
            "at most {MAX_UPLOADS} files with one message"
        )));
    }
    let mut total = 0;
    uploads
        .into_iter()
        .map(|u| {
            let bytes = STANDARD
                .decode(u.data.as_bytes())
                .map_err(|_| ApiError::InvalidAttachment(format!("{} isn't base64", u.name)))?;
            if bytes.is_empty() {
                return Err(ApiError::InvalidAttachment(format!("{} is empty", u.name)));
            }
            if bytes.len() > MAX_UPLOAD_BYTES {
                return Err(ApiError::InvalidAttachment(format!(
                    "{} is larger than {} MB",
                    u.name,
                    MAX_UPLOAD_BYTES / (1024 * 1024)
                )));
            }
            total += bytes.len();
            if total > MAX_UPLOAD_TOTAL {
                return Err(ApiError::InvalidAttachment(format!(
                    "the files come to more than {} MB",
                    MAX_UPLOAD_TOTAL / (1024 * 1024)
                )));
            }
            Ok((u.name, u.media_type.trim().to_ascii_lowercase(), bytes))
        })
        .collect()
}

#[derive(Serialize)]
struct ChatResponse {
    conversation_id: i64,
    turn_id: i64,
    reply: Option<String>,
    stop: StopReason,
    /// Why, when `stop` is `empty`.
    #[serde(skip_serializing_if = "Option::is_none")]
    empty: Option<EmptyAnswer>,
    /// What the turn added after the user's message (model messages, tool
    /// calls and results), as stored.
    messages: Vec<Message>,
    trace: Vec<TraceStep>,
    usage: TurnUsage,
    /// Files the turn wrote (charts, CSVs), with their bytes in base64.
    files: Vec<ChatFile>,
    /// Changes the turn proposed, waiting for the user's review.
    proposals: Vec<Proposal>,
    /// Changes the turn made to memories.
    memory_changes: Vec<memory::Change>,
    /// Changes the turn made to the user's skills.
    skill_changes: Vec<user_skills::Change>,
    /// The files sent with the message, as stored (no bytes: the phone has them).
    uploads: Vec<chat::StoredFile>,
    /// The conversation reached its compaction threshold: its earlier
    /// messages are being summarized now. The next message waits for it.
    compacting: bool,
}

#[derive(Serialize)]
struct ChatFile {
    id: i64,
    name: String,
    media_type: &'static str,
    size: usize,
    data: String,
}

/// Longest user message accepted; far beyond anything typed.
const MAX_MESSAGE_CHARS: usize = 100_000;

/// Run blocking work against the chat vault.
async fn chat_db<R: Send + 'static>(
    state: &AppState,
    f: impl FnOnce(&rusqlite::Connection) -> rusqlite::Result<R> + Send + 'static,
) -> Result<R, ApiError> {
    vault_db(state, Domain::Chat, move |c| Ok(f(c)?)).await
}

/// Run blocking work against the finance vault.
async fn finance_db<R: Send + 'static>(
    state: &AppState,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, ApiError> + Send + 'static,
) -> Result<R, ApiError> {
    vault_db(state, Domain::Finance, f).await
}

async fn vault_db<R: Send + 'static>(
    state: &AppState,
    domain: Domain,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, ApiError> + Send + 'static,
) -> Result<R, ApiError> {
    let vaults = state.vaults.clone();
    tokio::task::spawn_blocking(move || vaults.with_conn_try(domain, f))
        .await
        .map_err(|_| ApiError::Internal)?
}

/// Everything in the finance ledger, plus goals and exchange rates (with
/// the main currency's history), in one response.
async fn get_ledger(State(state): State<AppState>) -> Result<Json<Ledger>, ApiError> {
    let currency = main_currency(&state).await?;
    finance_db(&state, move |c| Ok(Json(ledger::read(c, &[currency])?))).await
}

async fn main_currency(state: &AppState) -> Result<String, ApiError> {
    let s = vault_db(state, Domain::Settings, |c| Ok(settings::load(c)?)).await?;
    Ok(s.currency().to_string())
}

/// The latest exchange rates and how fetching them is going.
#[derive(Serialize)]
struct FxStatus {
    base: &'static str,
    as_of: Option<String>,
    latest: std::collections::BTreeMap<String, String>,
    /// Whether the server fetches rates at all.
    enabled: bool,
    synced_at: Option<i64>,
    error: Option<String>,
}

async fn fx_status(state: &AppState) -> Result<FxStatus, ApiError> {
    let latest = finance_db(state, |c| Ok(Latest::load(c)?)).await?;
    let sync = state.fx.as_ref().map(|f| f.status()).unwrap_or_default();
    Ok(FxStatus {
        base: fx::BASE,
        as_of: latest.as_of.clone(),
        latest: latest.all(),
        enabled: state.fx.is_some(),
        synced_at: sync.synced_at,
        error: sync.error,
    })
}

async fn get_fx(State(state): State<AppState>) -> Result<Json<FxStatus>, ApiError> {
    Ok(Json(fx_status(&state).await?))
}

/// Fetch new rates now rather than at the next scheduled time.
async fn sync_fx(State(state): State<AppState>) -> Result<Json<FxStatus>, ApiError> {
    let fx = state.fx.clone().ok_or(ApiError::FxUnavailable)?;
    match fx.sync(&state.vaults, true).await {
        Ok(_) => Ok(Json(fx_status(&state).await?)),
        Err(SyncError::Locked) => Err(ApiError::Vault(VaultError::Locked)),
        Err(SyncError::Failed(why)) => Err(ApiError::FxFailed(why)),
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SourceBody {
    /// In the product's currency; "0" removes the source.
    amount: String,
    /// Units of the product instead, so the amount floats with its price.
    #[serde(default)]
    units: Option<String>,
}

/// Set how much of a product feeds a goal (0 removes it); the goal as it now is.
async fn set_goal_source(
    State(state): State<AppState>,
    ids: Result<Path<(i64, i64)>, PathRejection>,
    body: Result<Json<SourceBody>, JsonRejection>,
) -> Result<Json<Goal>, ApiError> {
    let (id, product_id) = ids.map(|Path(p)| p).map_err(|_| ApiError::GoalNotFound)?;
    let body = goal_body(body)?;
    finance_db(&state, move |c| {
        Ok(goals::set_source_units(
            c,
            id,
            product_id,
            &body.amount,
            body.units.as_deref(),
        )?)
    })
    .await?
    .map(Json)
    .ok_or(ApiError::GoalNotFound)
}

/// Stop a product feeding a goal; the goal as it now is.
async fn remove_goal_source(
    State(state): State<AppState>,
    ids: Result<Path<(i64, i64)>, PathRejection>,
) -> Result<Json<Goal>, ApiError> {
    let (id, product_id) = ids.map(|Path(p)| p).map_err(|_| ApiError::GoalNotFound)?;
    finance_db(&state, move |c| {
        Ok(goals::set_source(c, id, product_id, "0")?)
    })
    .await?
    .map(Json)
    .ok_or(ApiError::GoalNotFound)
}

async fn list_goals(State(state): State<AppState>) -> Result<Json<Vec<Goal>>, ApiError> {
    finance_db(&state, |c| Ok(Json(goals::list(c)?))).await
}

/// A goal body axum couldn't read (not JSON, a wrong type such as a number
/// for an amount, an unknown field or colour) is `invalid_goal` too, in
/// the API's error shape rather than axum's plain text.
fn goal_body<T>(body: Result<Json<T>, JsonRejection>) -> Result<T, ApiError> {
    body.map(|Json(b)| b)
        .map_err(|e| ApiError::InvalidGoal(e.body_text()))
}

fn goal_id(id: Result<Path<i64>, PathRejection>) -> Result<i64, ApiError> {
    id.map(|Path(id)| id).map_err(|_| ApiError::GoalNotFound)
}

async fn create_goal(
    State(state): State<AppState>,
    body: Result<Json<NewGoal>, JsonRejection>,
) -> Result<(StatusCode, Json<Goal>), ApiError> {
    let mut body = goal_body(body)?;
    if body.currency.is_none() {
        body.currency = Some(main_currency(&state).await?);
    }
    let now = chrono::Utc::now().timestamp_millis();
    let goal = finance_db(&state, move |c| Ok(goals::create(c, body, now)?)).await?;
    Ok((StatusCode::CREATED, Json(goal)))
}

async fn update_goal(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<GoalChange>, JsonRejection>,
) -> Result<Json<Goal>, ApiError> {
    let id = goal_id(id)?;
    let body = goal_body(body)?;
    finance_db(&state, move |c| Ok(goals::update(c, id, body)?))
        .await?
        .map(Json)
        .ok_or(ApiError::GoalNotFound)
}

async fn delete_goal(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = goal_id(id)?;
    match finance_db(&state, move |c| Ok(goals::delete(c, id)?)).await? {
        true => Ok(StatusCode::NO_CONTENT),
        false => Err(ApiError::GoalNotFound),
    }
}

/// A holdings body axum couldn't read is `invalid_holding`, like a refused value.
fn holding_body<T>(body: Result<Json<T>, JsonRejection>) -> Result<T, ApiError> {
    body.map(|Json(b)| b)
        .map_err(|e| ApiError::InvalidHolding(e.body_text()))
}

fn holding_id(id: Result<Path<i64>, PathRejection>) -> Result<i64, ApiError> {
    id.map(|Path(id)| id).map_err(|_| ApiError::HoldingNotFound)
}

async fn create_institution(
    State(state): State<AppState>,
    body: Result<Json<NewInstitution>, JsonRejection>,
) -> Result<(StatusCode, Json<Institution>), ApiError> {
    let body = holding_body(body)?;
    let now = chrono::Utc::now().timestamp_millis();
    let row = finance_db(&state, move |c| {
        Ok(holdings::create_institution(c, body, now)?)
    })
    .await?;
    Ok((StatusCode::CREATED, Json(row)))
}

async fn update_institution(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<InstitutionChange>, JsonRejection>,
) -> Result<Json<Institution>, ApiError> {
    let id = holding_id(id)?;
    let body = holding_body(body)?;
    Ok(Json(
        finance_db(&state, move |c| {
            Ok(holdings::update_institution(c, id, body)?)
        })
        .await?,
    ))
}

async fn delete_institution(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = holding_id(id)?;
    finance_db(&state, move |c| Ok(holdings::delete_institution(c, id)?)).await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn create_asset_class(
    State(state): State<AppState>,
    body: Result<Json<NewAssetClass>, JsonRejection>,
) -> Result<(StatusCode, Json<AssetClass>), ApiError> {
    let body = holding_body(body)?;
    let row = finance_db(&state, move |c| Ok(holdings::create_asset_class(c, body)?)).await?;
    Ok((StatusCode::CREATED, Json(row)))
}

async fn update_asset_class(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<AssetClassChange>, JsonRejection>,
) -> Result<Json<AssetClass>, ApiError> {
    let id = holding_id(id)?;
    let body = holding_body(body)?;
    Ok(Json(
        finance_db(&state, move |c| {
            Ok(holdings::update_asset_class(c, id, body)?)
        })
        .await?,
    ))
}

async fn delete_asset_class(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = holding_id(id)?;
    finance_db(&state, move |c| Ok(holdings::delete_asset_class(c, id)?)).await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn create_category(
    State(state): State<AppState>,
    body: Result<Json<NewCategory>, JsonRejection>,
) -> Result<(StatusCode, Json<Category>), ApiError> {
    let body = holding_body(body)?;
    let row = finance_db(&state, move |c| Ok(holdings::create_category(c, body)?)).await?;
    Ok((StatusCode::CREATED, Json(row)))
}

async fn update_category(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<CategoryChange>, JsonRejection>,
) -> Result<Json<Category>, ApiError> {
    let id = holding_id(id)?;
    let body = holding_body(body)?;
    Ok(Json(
        finance_db(&state, move |c| Ok(holdings::update_category(c, id, body)?)).await?,
    ))
}

async fn delete_category(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = holding_id(id)?;
    finance_db(&state, move |c| Ok(holdings::delete_category(c, id)?)).await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn create_product(
    State(state): State<AppState>,
    body: Result<Json<NewProduct>, JsonRejection>,
) -> Result<(StatusCode, Json<Product>), ApiError> {
    let body = holding_body(body)?;
    let now = chrono::Utc::now().timestamp_millis();
    let row = finance_db(&state, move |c| Ok(holdings::create_product(c, body, now)?)).await?;
    Ok((StatusCode::CREATED, Json(row)))
}

async fn update_product(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<ProductChange>, JsonRejection>,
) -> Result<Json<Product>, ApiError> {
    let id = holding_id(id)?;
    let body = holding_body(body)?;
    Ok(Json(
        finance_db(&state, move |c| Ok(holdings::update_product(c, id, body)?)).await?,
    ))
}

async fn delete_product(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = holding_id(id)?;
    finance_db(&state, move |c| Ok(holdings::delete_product(c, id)?)).await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn create_snapshot(
    State(state): State<AppState>,
    body: Result<Json<NewSnapshot>, JsonRejection>,
) -> Result<(StatusCode, Json<Snapshot>), ApiError> {
    let body = holding_body(body)?;
    let row = finance_db(&state, move |c| Ok(holdings::create_snapshot(c, body)?)).await?;
    Ok((StatusCode::CREATED, Json(row)))
}

async fn update_snapshot(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<SnapshotChange>, JsonRejection>,
) -> Result<Json<Snapshot>, ApiError> {
    let id = holding_id(id)?;
    let body = holding_body(body)?;
    Ok(Json(
        finance_db(&state, move |c| Ok(holdings::update_snapshot(c, id, body)?)).await?,
    ))
}

async fn update_transaction(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<TransactionChange>, JsonRejection>,
) -> Result<Json<Transaction>, ApiError> {
    let id = holding_id(id)?;
    let body = holding_body(body)?;
    Ok(Json(
        finance_db(&state, move |c| {
            Ok(holdings::update_transaction(c, id, body)?)
        })
        .await?,
    ))
}

async fn create_transaction(
    State(state): State<AppState>,
    body: Result<Json<NewTransaction>, JsonRejection>,
) -> Result<(StatusCode, Json<Transaction>), ApiError> {
    let body = holding_body(body)?;
    let now = chrono::Utc::now().timestamp_millis();
    let row = finance_db(&state, move |c| {
        Ok(holdings::create_transaction(c, body, now)?)
    })
    .await?;
    Ok((StatusCode::CREATED, Json(row)))
}

async fn delete_transaction(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = holding_id(id)?;
    finance_db(&state, move |c| Ok(holdings::delete_transaction(c, id)?)).await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn delete_snapshot(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = holding_id(id)?;
    finance_db(&state, move |c| Ok(holdings::delete_snapshot(c, id)?)).await?;
    Ok(StatusCode::NO_CONTENT)
}

/// A dictated recording: about ten minutes of 16 kHz mono WAV.
const MAX_AUDIO_BYTES: usize = 20 * 1024 * 1024;

/// The format OpenRouter is told, from the recording's media type.
fn audio_format(media_type: &str) -> Option<&'static str> {
    let t = media_type.split(';').next()?.trim().to_ascii_lowercase();
    Some(match t.as_str() {
        "audio/wav" | "audio/wave" | "audio/x-wav" | "audio/vnd.wave" => "wav",
        "audio/mpeg" | "audio/mp3" => "mp3",
        "audio/mp4" | "audio/m4a" | "audio/x-m4a" => "m4a",
        "audio/aac" => "aac",
        "audio/ogg" | "audio/opus" => "ogg",
        "audio/webm" => "webm",
        "audio/flac" | "audio/x-flac" => "flac",
        _ => return None,
    })
}

#[derive(Serialize)]
struct TranscriptResponse {
    /// What was said; empty when nothing was heard.
    text: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    seconds: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    cost_usd: Option<f64>,
}

/// Write out a dictated message: the body is the recording itself, its
/// media type in Content-Type. It goes to the transcription model under the
/// same ZDR policy as chat, and is kept nowhere: not on disk, not in a
/// vault, not in logs. The phone sends the text on as a chat message.
async fn transcribe(
    State(state): State<AppState>,
    headers: axum::http::HeaderMap,
    audio: bytes::Bytes,
) -> Result<Json<TranscriptResponse>, ApiError> {
    if !state.vaults.is_initialized() {
        return Err(ApiError::Vault(VaultError::NotInitialized));
    }
    // As for chat: the vaults' state and the agent are read together.
    let agent = {
        let _settled = state.agents.changing.lock().await;
        if state.vaults.state(Domain::Settings) != VaultState::Unlocked {
            return Err(ApiError::Vault(VaultError::Locked));
        }
        state.agent()
    }
    .ok_or(ApiError::AgentUnavailable)?;
    if agent.transcription_model_id().is_none() {
        return Err(ApiError::TranscriptionUnavailable);
    }
    let media_type = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    let format = audio_format(media_type).ok_or_else(|| {
        ApiError::InvalidAudio("send wav, mp3, m4a, aac, ogg, webm or flac".into())
    })?;
    if audio.is_empty() {
        return Err(ApiError::InvalidAudio("the recording is empty".into()));
    }
    let transcript = agent
        .transcribe(audio.to_vec(), format)
        .await
        .ok_or(ApiError::TranscriptionUnavailable)?
        .map_err(ApiError::Transcription)?;
    let usage = transcript.usage.unwrap_or_default();
    Ok(Json(TranscriptResponse {
        text: transcript.text.trim().to_string(),
        seconds: usage.seconds,
        cost_usd: usage.cost,
    }))
}

/// Marks a conversation as having a turn in flight; one at a time each.
struct Busy {
    set: Arc<Mutex<HashSet<i64>>>,
    id: i64,
}

impl Busy {
    fn acquire(state: &AppState, id: i64) -> Result<Self, ApiError> {
        if !state.chat_busy.lock().unwrap().insert(id) {
            return Err(ApiError::ConversationBusy);
        }
        Ok(Self {
            set: state.chat_busy.clone(),
            id,
        })
    }
}

impl Drop for Busy {
    fn drop(&mut self) {
        self.set.lock().unwrap().remove(&self.id);
    }
}

/// How long a message waits for its conversation's compaction to end;
/// past it, the conversation is busy. Above the summary call's own limit.
const COMPACTION_WAIT: std::time::Duration = std::time::Duration::from_secs(300);

/// How long a message waits for a check running in its conversation: past
/// the longest a turn may run.
const CHECK_WAIT: std::time::Duration = std::time::Duration::from_secs(960);
const CHECK_MARGIN: std::time::Duration = std::time::Duration::from_secs(60);

impl Busy {
    /// As [`Busy::acquire`], but a conversation being compacted is waited
    /// for: it is busy only with a turn.
    /// So is one running a scheduled check: the person's message goes in
    /// after it rather than being refused.
    async fn acquire_after_compaction(state: &AppState, id: i64) -> Result<Self, ApiError> {
        let _waiting = Waiting::new(state, id);
        // Each reason to wait has its own limit, counted from when it began.
        let mut waited: Option<(bool, tokio::time::Instant)> = None;
        loop {
            match Self::acquire(state, id) {
                Err(ApiError::ConversationBusy) => {
                    let compacting = state.chat_compacting.lock().unwrap().contains(&id);
                    let checking = state.chat_checking.lock().unwrap().contains(&id);
                    if !compacting && !checking {
                        return Err(ApiError::ConversationBusy);
                    }
                    let since = match waited {
                        Some((c, since)) if c == compacting => since,
                        _ => tokio::time::Instant::now(),
                    };
                    waited = Some((compacting, since));
                    let limit = if compacting {
                        COMPACTION_WAIT
                    } else {
                        // Past the longest a turn may run, however that is set.
                        state.agent().map_or(CHECK_WAIT, |a| {
                            (a.max_turn() + CHECK_MARGIN).max(CHECK_WAIT)
                        })
                    };
                    if since.elapsed() >= limit {
                        return Err(ApiError::ConversationBusy);
                    }
                    tokio::time::sleep(std::time::Duration::from_millis(100)).await;
                }
                other => return other,
            }
        }
    }
}

/// A message waiting for its conversation, while it lives.
struct Waiting {
    map: Arc<Mutex<HashMap<i64, usize>>>,
    id: i64,
}

impl Waiting {
    fn new(state: &AppState, id: i64) -> Self {
        *state.chat_waiting.lock().unwrap().entry(id).or_default() += 1;
        Self {
            map: state.chat_waiting.clone(),
            id,
        }
    }
}

impl Drop for Waiting {
    fn drop(&mut self) {
        let mut map = self.map.lock().unwrap();
        if let Some(n) = map.get_mut(&self.id) {
            *n -= 1;
            if *n == 0 {
                map.remove(&self.id);
            }
        }
    }
}

/// A turn answering the user, which another message can end early while it lives.
struct Answering {
    map: Arc<Mutex<HashMap<i64, Arc<MakeWay>>>>,
    id: i64,
}

impl Answering {
    fn new(state: &AppState, id: i64) -> (Self, Arc<MakeWay>) {
        let flag = Arc::new(MakeWay::new(chrono::Utc::now().timestamp_micros()));
        let map = state.chat_answering.clone();
        map.lock().unwrap().insert(id, flag.clone());
        (Self { map, id }, flag)
    }
}

impl Drop for Answering {
    fn drop(&mut self) {
        self.map.lock().unwrap().remove(&self.id);
    }
}

#[derive(Deserialize)]
struct WhichTurn {
    /// As its rounds named it.
    turn: i64,
}

/// The user has another message for this conversation: the turn answering
/// them there ends after the round it is on, keeping what it did, and the
/// phone sends the message once it has. It lasts a few seconds, so the phone
/// asks again while the message waits. Nothing to do if that turn is over; a
/// check, or a thread's work, is left to finish.
async fn make_way(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    Query(which): Query<WhichTurn>,
) -> StatusCode {
    if let Some(w) = state.chat_answering.lock().unwrap().get(&id)
        && w.turn == which.turn
    {
        w.ask(std::time::Instant::now());
    }
    StatusCode::NO_CONTENT
}

/// The message that was waiting was taken back: the turn goes on, unless it
/// has ended already.
async fn keep_going(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    Query(which): Query<WhichTurn>,
) -> StatusCode {
    if let Some(w) = state.chat_answering.lock().unwrap().get(&id)
        && w.turn == which.turn
    {
        w.take_back();
    }
    StatusCode::NO_CONTENT
}

/// The user pressed stop: the turn answering them ends there, keeping what
/// it had done and written (see [`MakeWay::stop`]). Nothing to do if that
/// turn is over.
async fn stop_turn(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    Query(which): Query<WhichTurn>,
) -> StatusCode {
    if let Some(w) = state.chat_answering.lock().unwrap().get(&id)
        && w.turn == which.turn
    {
        w.stop();
    }
    StatusCode::NO_CONTENT
}

/// Marks a conversation as being compacted while it lives.
struct Compacting {
    set: Arc<Mutex<HashSet<i64>>>,
    id: i64,
}

impl Compacting {
    fn mark(state: &AppState, id: i64) -> Self {
        Self::mark_in(&state.chat_compacting, id)
    }

    /// Marks a conversation as running a check while it lives.
    fn checking(state: &AppState, id: i64) -> Self {
        Self::mark_in(&state.chat_checking, id)
    }

    fn mark_in(set: &Arc<Mutex<HashSet<i64>>>, id: i64) -> Self {
        set.lock().unwrap().insert(id);
        Self {
            set: set.clone(),
            id,
        }
    }
}

impl Drop for Compacting {
    fn drop(&mut self) {
        self.set.lock().unwrap().remove(&self.id);
    }
}

/// A turn under way: its task, which stores it when it ends, and says
/// whether a compaction of its conversation started after it.
type TurnTask =
    tokio::task::JoinHandle<Result<(Arc<crate::agent::Turn>, chat::SavedTurn, bool), ApiError>>;

/// What to fold into a summary of conversation `id`, now that it has
/// reached `threshold`; None when there is nothing to fold yet (a single
/// long turn) or it couldn't be read, so no compaction is said to start.
async fn compaction_plan(
    state: &AppState,
    id: i64,
    threshold: u64,
    zone: crate::clock::Zone,
) -> Option<crate::compaction::Plan> {
    match chat_db(state, move |c| {
        crate::compaction::plan(c, id, threshold, zone)
    })
    .await
    {
        Ok(Some(plan)) => Some(plan),
        Ok(None) => {
            tracing::info!(conversation = id, "compaction: nothing to fold yet");
            None
        }
        Err(e) => {
            tracing::warn!(conversation = id, error = ?e, "compaction: not planned");
            None
        }
    }
}

/// Why a compaction came to nothing, for the app.
#[derive(Debug, Clone, Serialize)]
struct CompactionFailure {
    /// The model that was to write the summary.
    model: String,
    /// A sentence or two for the user.
    reason: String,
    at: i64,
}

/// Summarize the start of conversation `id` as `plan` says (see
/// `compaction`), holding it busy throughout (a message sent meanwhile
/// waits). Failures are logged, and kept for the app to say why: the
/// conversation stays as it was, and the next turn tries again.
async fn compact(
    state: AppState,
    agent: Arc<Agent>,
    id: i64,
    plan: crate::compaction::Plan,
    busy: Busy,
) {
    let _busy = busy;
    state.compaction_errors.lock().unwrap().remove(&id);
    let errors = state.compaction_errors.clone();
    let agents = state.agents.clone();
    let model = agent.compaction_model_id().to_string();
    let failed = |reason: String| {
        let failure = CompactionFailure {
            model: model.clone(),
            reason,
            at: chrono::Utc::now().timestamp_millis(),
        };
        let mut errors = errors.lock().unwrap();
        // Not after a lock, which forgets them: it drops the agent first.
        if agents.current.read().unwrap().is_some() {
            errors.insert(id, failure);
        }
    };
    let threshold = match agent.compaction_tokens() {
        // Never by itself, but the user asked for this one.
        0 => crate::settings::DEFAULT_COMPACTION_TOKENS,
        n => n,
    };
    let summary = match agent
        .summarize(plan.previous_summary.as_deref(), &plan.transcript)
        .await
    {
        Ok(s) => s,
        Err(e) => {
            tracing::warn!(conversation = id, model, error = %e, "compaction: no summary");
            failed(e.reason());
            return;
        }
    };
    let skills = agent.skill_instructions();
    // A fifth of the threshold, in characters (about four to a token).
    let keep_chars = (threshold as usize).saturating_mul(4) / 5;
    let (prompt_tokens, cost) = (summary.prompt_tokens, summary.cost_usd);
    let zone = agent.zone();
    let stored = chat_db(&state, move |c| {
        let today = crate::agent::prompt::today(zone);
        let render =
            |memories: &[crate::memory::Memory],
             user_skills: &[crate::user_skills::UserSkill],
             kind: Kind| { agent.system_prompt(&today, memories, user_skills, kind) };
        crate::compaction::finish(
            c,
            &plan,
            &summary,
            &crate::compaction::Context {
                today: &today,
                zone,
                skills: &skills,
                keep_chars,
                render: &render,
            },
        )
    })
    .await;
    match stored {
        Ok(true) => tracing::info!(conversation = id, prompt_tokens, cost, "compacted"),
        Ok(false) => {
            tracing::info!(conversation = id, "compaction: conversation changed");
            failed("The chat changed while the summary was being written.".into());
        }
        Err(e) => {
            tracing::warn!(conversation = id, error = ?e, "compaction: not stored");
            failed("The summary was written, but the server couldn't store it.".into());
        }
    }
}

#[derive(Serialize)]
struct CompactResponse {
    /// Its start is being summarized now; false when there is nothing to
    /// fold in, as only its last turn isn't summarized yet.
    compacting: bool,
}

/// The user asked to summarize conversation `id` now, however long it is
/// (`/compact` in the app): all but its last turn. The answer doesn't wait
/// for the summary; `compacting` in the conversation says when it is done.
/// One already being compacted goes on as it was.
async fn compact_now(
    State(state): State<AppState>,
    Path(id): Path<i64>,
) -> Result<Json<CompactResponse>, ApiError> {
    let (agent, turning) = ready_agent(&state).await?;
    let busy = match Busy::acquire(&state, id) {
        Err(ApiError::ConversationBusy) if state.chat_compacting.lock().unwrap().contains(&id) => {
            return Ok(Json(CompactResponse { compacting: true }));
        }
        other => other?,
    };
    // Dropped in reverse if it stops here: free before unmarked, so a
    // message waiting on it goes.
    let marked = Compacting::mark(&state, id);
    let busy = busy;
    let zone = agent.zone();
    let plan = chat_db(&state, move |c| {
        if !chat::exists(c, id)? {
            return Ok(None);
        }
        // With no room for more, only the last turn is kept.
        crate::compaction::plan(c, id, 0, zone).map(Some)
    })
    .await?
    .ok_or(ApiError::ConversationNotFound)?;
    let Some(plan) = plan else {
        return Ok(Json(CompactResponse { compacting: false }));
    };
    tokio::spawn(async move {
        let _turning = turning;
        let _marked = marked;
        compact(state, agent, id, plan, busy).await;
    });
    Ok(Json(CompactResponse { compacting: true }))
}

#[derive(Serialize)]
struct ResetResponse {
    /// Null when nothing was said since the last one, or at all.
    reset: Option<crate::compaction::Reset>,
}

/// The user started the main chat over (`/reset` in the app): from the next
/// message on, Nuo sees nothing said before. Side chats have no need of it:
/// a new one is as fresh.
async fn reset_now(
    State(state): State<AppState>,
    Path(id): Path<i64>,
) -> Result<Json<ResetResponse>, ApiError> {
    // Marked, so a message sent right after it waits rather than being
    // refused. Not while one is being summarized, whose mark that is.
    let busy = Busy::acquire(&state, id)?;
    let marked = Compacting::mark(&state, id);
    let reset = chat_db(&state, move |c| {
        if !chat::exists(c, id)? {
            return Ok(Err(ApiError::ConversationNotFound));
        }
        if !chat::is_main(c, id)? {
            return Ok(Err(ApiError::BadRequest));
        }
        crate::compaction::reset(c, id).map(Ok)
    })
    .await;
    if matches!(reset, Ok(Ok(Some(_)))) {
        state.compaction_errors.lock().unwrap().remove(&id);
        tracing::info!(conversation = id, "reset");
    }
    // Free before unmarked, so a message waiting on it goes.
    drop(busy);
    drop(marked);
    Ok(Json(ResetResponse { reset: reset?? }))
}

/// One agent turn in a stored conversation. Needs every vault unlocked: the
/// conversation lives in the chat vault and the agent's tools read the rest.
async fn chat(
    State(state): State<AppState>,
    Extension(device): Extension<PairedDevice>,
    Json(body): Json<ChatBody>,
) -> Result<Json<ChatResponse>, ApiError> {
    let body = body.from(&state, device).await?;
    let task = start_turn(state, body, None).await?;
    finished(task).await.map(Json)
}

/// The same turn, streamed: one JSON object per line, as it happens.
/// `round`, `text`, `tool_start` and `tool_end` show the way; `ping` keeps
/// an idle connection open; the last line is `done`, with what `/v1/chat`
/// returns under `turn`, or `error`, with its `error` code and `detail`.
/// Anything refused before the turn starts (busy, locked, not set up) is a
/// plain error response, as from `/v1/chat`, except while the conversation
/// is being compacted: then the stream starts at once with a `compacting`
/// line and pings, and the turn starts once the compaction is done (or the
/// refusal comes as an `error` line).
async fn chat_stream(
    State(state): State<AppState>,
    Extension(device): Extension<PairedDevice>,
    Json(body): Json<ChatBody>,
) -> Result<Response, ApiError> {
    let body = body.from(&state, device).await?;
    let (tx, rx) = tokio::sync::mpsc::unbounded_channel::<bytes::Bytes>();
    let events: EventSink = {
        let tx = tx.clone();
        Arc::new(move |e| send_line(&tx, &serde_json::to_value(e).unwrap_or_default()))
    };
    let id = body.conversation_id;
    let compacting =
        |state: &AppState| id.is_some_and(|id| state.chat_compacting.lock().unwrap().contains(&id));
    let checking =
        |state: &AppState| id.is_some_and(|id| state.chat_checking.lock().unwrap().contains(&id));
    let waiting = compacting(&state) || checking(&state);
    let mut started = Box::pin(start_turn(state.clone(), body, Some(events)));
    // Not waiting when asked, the turn starts at once, or is refused. A check
    // may take the conversation in the meantime: then, as when it was
    // already waiting, the stream starts with why, and pings.
    if !waiting && let Ok(r) = tokio::time::timeout(START_WAIT, &mut started).await {
        tokio::spawn(stream_turn(tx, r?));
        return Ok(ndjson(rx));
    }
    let wait = if compacting(&state) {
        "compacting"
    } else {
        "check_running"
    };
    send_line(&tx, &json!({ "type": wait }));
    tokio::spawn(async move {
        let mut ping = tokio::time::interval(STREAM_PING);
        ping.tick().await;
        let started = loop {
            tokio::select! {
                r = &mut started => break r,
                _ = ping.tick() => send_line(&tx, &json!({ "type": "ping" })),
            }
        };
        match started {
            Ok(task) => stream_turn(tx, task).await,
            Err(e) => send_error(&tx, e),
        }
    });
    Ok(ndjson(rx))
}

/// How long a streamed message may take to start before the stream starts
/// anyway, saying it waits; well under the phone's read timeout.
const START_WAIT: std::time::Duration = std::time::Duration::from_secs(3);

/// A streamed body of JSON lines.
fn ndjson(rx: tokio::sync::mpsc::UnboundedReceiver<bytes::Bytes>) -> Response {
    (
        [
            (header::CONTENT_TYPE, "application/x-ndjson"),
            (header::CACHE_CONTROL, "no-store"),
        ],
        axum::body::Body::from_stream(Lines(rx)),
    )
        .into_response()
}

/// One line of a streamed turn. A phone that went away just stops reading;
/// the turn goes on.
fn send_line(tx: &tokio::sync::mpsc::UnboundedSender<bytes::Bytes>, v: &serde_json::Value) {
    let mut line = serde_json::to_vec(v).unwrap_or_default();
    line.push(b'\n');
    let _ = tx.send(line.into());
}

fn send_error(tx: &tokio::sync::mpsc::UnboundedSender<bytes::Bytes>, e: ApiError) {
    let (_, code, detail) = e.parts();
    send_line(
        tx,
        &json!({ "type": "error", "error": code, "detail": detail }),
    );
}

/// Waits for a streamed turn to end, pinging meanwhile, and sends its last line.
async fn stream_turn(tx: tokio::sync::mpsc::UnboundedSender<bytes::Bytes>, task: TurnTask) {
    let result = finished(task);
    tokio::pin!(result);
    let mut ping = tokio::time::interval(STREAM_PING);
    ping.tick().await;
    let last = loop {
        tokio::select! {
            r = &mut result => break r,
            _ = ping.tick() => send_line(&tx, &json!({ "type": "ping" })),
        }
    };
    match last {
        Ok(turn) => send_line(&tx, &json!({ "type": "done", "turn": turn })),
        Err(e) => send_error(&tx, e),
    }
}

/// Often enough that nothing between the phone and the server drops a
/// connection for being quiet while a tool runs.
const STREAM_PING: std::time::Duration = std::time::Duration::from_secs(15);

/// The lines of a streamed turn, as a response body.
struct Lines(tokio::sync::mpsc::UnboundedReceiver<bytes::Bytes>);

impl futures_core::Stream for Lines {
    type Item = Result<bytes::Bytes, std::convert::Infallible>;

    fn poll_next(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<Self::Item>> {
        self.0.poll_recv(cx).map(|line| line.map(Ok))
    }
}

/// Checks a chat request and starts its turn. Errors here mean nothing ran.
async fn start_turn(
    state: AppState,
    body: ChatBody,
    events: Option<EventSink>,
) -> Result<TurnTask, ApiError> {
    start_turn_for(state, body, events, None).await
}

/// The agent, with every vault unlocked, as anything that calls the model
/// about a conversation needs; and the count of it as work under way, to
/// keep until it's done.
async fn ready_agent(state: &AppState) -> Result<(Arc<Agent>, Turning), ApiError> {
    if !state.vaults.is_initialized() {
        return Err(ApiError::Vault(VaultError::NotInitialized));
    }
    // Waits out an unlock, lock or settings change in progress, so the
    // vaults' state and the agent are read together: a chat just after
    // unlocking finds the agent built, and one during a lock says locked.
    let _settled = state.agents.changing.lock().await;
    // Counted while that's held, so a restart sees it or it sees the restart.
    let turning = Turning::new(state);
    if !all_unlocked(&state.vaults) {
        return Err(ApiError::Vault(VaultError::Locked));
    }
    Ok((state.agent().ok_or(ApiError::AgentUnavailable)?, turning))
}

/// What starts a turn other than a message from the user.
enum Wake {
    /// A scheduled check is due (see `checks`).
    Check(crate::checks::Check),
    /// Threads reported back to the main chat (see `tasks`).
    Reports(Vec<crate::tasks::Report>),
    /// The main chat handed a task's thread work.
    Thread(crate::tasks::Run),
}

/// As [`start_turn`]; with `wake`, the turn was started by that: it starts
/// with a note saying so instead of a message from the user (`body.message`
/// is empty), and stores what it was.
async fn start_turn_for(
    state: AppState,
    body: ChatBody,
    events: Option<EventSink>,
    wake: Option<Wake>,
) -> Result<TurnTask, ApiError> {
    let (agent, turning) = ready_agent(&state).await?;
    let message = body.message.trim().to_string();
    if (message.is_empty() && body.attachments.is_empty() && wake.is_none())
        || message.chars().count() > MAX_MESSAGE_CHARS
    {
        return Err(ApiError::BadRequest);
    }
    let sent = decode_uploads(body.attachments)?;

    // A turn Nuo starts on its own (a check, a report, a thread's work)
    // marks itself first, so a message sent meanwhile waits for it rather
    // than being refused; it doesn't wait itself: a busy conversation leaves
    // it for later.
    let checking = wake
        .as_ref()
        .and(body.conversation_id)
        .map(|id| Compacting::checking(&state, id));
    let busy = match body.conversation_id {
        Some(id) if wake.is_some() => Some(Busy::acquire(&state, id)?),
        Some(id) => Some(Busy::acquire_after_compaction(&state, id).await?),
        None => None,
    };
    // The turn and its save run in their own task: if the phone disconnects,
    // the handler is dropped but the turn (already paid for) still finishes
    // and is stored, and the conversation stays busy until then.
    Ok(tokio::spawn(async move {
        let _turning = turning;
        // Dropped in reverse: free before unmarked, so a message waiting on it goes.
        let _checking = checking;
        let busy = busy;
        // Dropped before `busy`, so it is never the next turn's that goes.
        let answering = body
            .conversation_id
            .filter(|_| wake.is_none())
            .map(|id| Answering::new(&state, id));
        let mut cut_short = None;
        let (mut history, mut ctx, mut taken, frozen, proposals, started) =
            match body.conversation_id {
                None => (
                    Vec::new(),
                    TurnContext {
                        kind: match body.computer {
                            true => Kind::Computer,
                            false => Kind::Side,
                        },
                        ..TurnContext::default()
                    },
                    Default::default(),
                    None,
                    Vec::new(),
                    None,
                ),
                Some(id) => chat_db(&state, move |c| {
                    if !chat::exists(c, id)? {
                        return Ok(None);
                    }
                    let (files, left_out) =
                        chat::earlier_file_ids(c, id, crate::agent::tools::WORKSPACE_MAX_BYTES)?;
                    Ok(Some((
                        chat::history(c, id)?,
                        TurnContext {
                            workspace: Workspace::stored(files, left_out),
                            skills: chat::loaded_skills(c, id)?,
                            file_texts: chat::file_texts(c, id)?,
                            kind: chat::kind(c, id)?,
                            ..TurnContext::default()
                        },
                        chat::file_names(c, id)?,
                        chat::frozen(c, id)?,
                        crate::proposals::since_reset(c, id)?,
                        Some(chat::created_at(c, id)?),
                    )))
                })
                .await?
                .ok_or(ApiError::ConversationNotFound)?,
            };
        // Each sent file under a name no other file in the conversation has.
        let uploads: Vec<crate::python::File> = sent
            .into_iter()
            .map(|(name, ty, bytes)| crate::python::File {
                name: chat::upload_name(&name, &ty, &mut taken),
                bytes,
            })
            .collect();
        ctx.workspace.add_uploads(&uploads);
        let listed: Vec<(String, usize)> = uploads
            .iter()
            .map(|f| (f.name.clone(), f.bytes.len()))
            .collect();
        if let Some(id) = body.conversation_id {
            cut_short = chat_db(&state, move |c| chat::cut_short(c, id)).await?;
        }
        ctx.make_way = answering.as_ref().map(|(_, flag)| flag.clone());
        ctx.vaults = Some(state.vaults.clone());
        ctx.push = Some(state.push.clone());
        ctx.background = Some(state.background.clone());
        ctx.conversation_id = body.conversation_id;
        // A thread's replies go to the main chat as a report, not to the user.
        if matches!(wake, Some(Wake::Thread(_))) {
            ctx.kind = Kind::Thread;
        }
        let kind = ctx.kind;
        let (memories, user_skills) = chat_db(&state, move |c| {
            let reach = kind.reach();
            Ok((memory::list_in(c, reach)?, user_skills::list_in(c, reach)?))
        })
        .await?;
        // The system prompt its first turn rendered, and a note for what
        // changed since; a conversation without one is frozen here. After an
        // update of Nuo the prompt is rendered again, or a conversation that
        // goes on (the main chat never ends) would keep the old instructions.
        let zone = agent.zone();
        ctx.zone = zone;
        let today = crate::agent::prompt::today(zone);
        let fresh = frozen.is_none();
        let instructions = agent.instructions_digest(kind);
        let mut frozen = match frozen {
            Some((system_prompt, known)) => {
                // What the user took back from the computers, or out of a
                // memory they have, leaves the prompt too, or the chat could
                // still be asked for it.
                let taken_back = kind == Kind::Computer && known.outdated(&memories, &user_skills);
                let (note, mut known) = known.note(&today, &memories, &user_skills, &proposals);
                let system_prompt =
                    if known.instructions.as_ref() == Some(&instructions) && !taken_back {
                        system_prompt
                    } else {
                        known.stale = false;
                        agent.system_prompt(&today, &memories, &user_skills, kind)
                    };
                chat::Frozen {
                    system_prompt,
                    known,
                    note,
                    kind,
                }
            }
            // A conversation from before prompts were frozen says when it
            // started, and is told today's date in a note. One with no
            // messages yet (the main chat, made empty when the app first
            // asks for it) starts today, whenever it was made.
            None => {
                let start = started
                    .filter(|_| !history.is_empty())
                    .map_or_else(|| today.clone(), |t| crate::agent::prompt::day_of(t, zone));
                let (note, mut known) =
                    crate::notes::Known::at_start(&start, &memories, &user_skills, &proposals)
                        .note(&today, &memories, &user_skills, &proposals);
                known.instructions = Some(instructions.clone());
                chat::Frozen {
                    system_prompt: agent.system_prompt(&start, &memories, &user_skills, kind),
                    known,
                    note,
                    kind,
                }
            }
        };
        let updated = frozen
            .known
            .updated(&instructions, &agent.skill_instructions(), &ctx.skills);
        let mut add_note = |more: String| {
            frozen.note = Some(match frozen.note.take() {
                Some(n) => format!("{n}\n\n{more}"),
                None => more,
            });
        };
        if let Some(n) = updated {
            add_note(n);
        }
        // The main chat is told what the user changed in its task list (a
        // conversation starting now knows the list as it is).
        let mut task_note = None;
        if kind == Kind::Main {
            let after = frozen.known.task_note;
            let (changes, last) = chat_db(&state, move |c| {
                Ok((
                    crate::tasks::user_notes_after(c, after)?,
                    crate::tasks::last_note_id(c)?,
                ))
            })
            .await?;
            if !fresh && let Some(n) = crate::tasks::user_changes_note(&changes) {
                add_note(n);
            }
            task_note = Some(last);
        }
        if let Some(how) = cut_short
            && wake.is_none()
        {
            add_note(how.into());
        }
        // What woke the turn comes last, after any note of what changed.
        let woken = wake.as_ref().map(|w| match w {
            Wake::Check(check) => {
                add_note(crate::checks::note(
                    check,
                    chrono::Utc::now().timestamp_millis(),
                    zone,
                ));
                chat::Woken::Check {
                    id: check.id,
                    zone,
                    what: check.what.clone(),
                }
            }
            Wake::Reports(reports) => {
                let notes: Vec<&str> = reports.iter().map(|r| r.note.as_str()).collect();
                add_note(notes.join("\n\n"));
                // The app shows what came back, not the note's instructions to Nuo.
                let shown: Vec<&str> = reports.iter().map(|r| r.shown.as_str()).collect();
                let text = shown.join("\n\n");
                chat::Woken::Reports {
                    ids: reports.iter().map(|r| r.id).collect(),
                    text,
                }
            }
            Wake::Thread(run) => {
                add_note(crate::tasks::thread_note(run));
                chat::Woken::Thread {
                    run: run.id,
                    text: run.message.clone(),
                }
            }
        });
        if let Some(last) = task_note {
            frozen.known.task_note = last;
        }
        // A thread is named after its task.
        let thread_title = match &wake {
            Some(Wake::Thread(run)) if body.conversation_id.is_none() => Some(run.title.clone()),
            _ => None,
        };
        ctx.system_prompt = Some(frozen.system_prompt.clone());
        ctx.memories = memories;
        ctx.user_skills = user_skills;
        history.push(Message::user(chat::user_content(
            frozen.note.as_deref(),
            &message,
            body.dictated,
            &listed,
        )));

        let started_at = chrono::Utc::now().timestamp_millis();
        // A new conversation is named by a model, in parallel with its first turn.
        let (turn, title) = match body.conversation_id {
            None if thread_title.is_some() => {
                (agent.run_turn_live(history, ctx, events).await?, None)
            }
            None => {
                // A message that is only files is named from them.
                let about = if message.is_empty() {
                    let names: Vec<_> = listed.iter().map(|(n, _)| n.as_str()).collect();
                    format!("Files: {}", names.join(", "))
                } else {
                    message.clone()
                };
                let (turn, title) = tokio::join!(
                    agent.run_turn_live(history, ctx, events),
                    agent.title(&about)
                );
                if let (Err(_), Some(u)) = (&turn, title.as_ref().and_then(|t| t.usage.as_ref())) {
                    tracing::warn!(
                        prompt_tokens = u.prompt_tokens,
                        completion_tokens = u.completion_tokens,
                        cost = u.cost,
                        "turn failed; the title call's usage is not stored"
                    );
                }
                (turn?, title)
            }
            Some(_) => (agent.run_turn_live(history, ctx, events).await?, None),
        };
        let mut turn = turn;
        let title = title
            .and_then(|t| {
                // Billed whether or not the answer was usable.
                turn.usage.add(t.usage.as_ref());
                t.text
            })
            .or(thread_title);
        let turn = Arc::new(turn);
        drop(answering);

        let model = agent.model_id().to_string();
        let mut saved = {
            let turn = turn.clone();
            chat_db(&state, move |c| {
                chat::save_turn(
                    c,
                    body.conversation_id,
                    &message,
                    body.dictated,
                    &uploads,
                    title.as_deref(),
                    &model,
                    started_at,
                    &turn,
                    &frozen,
                    woken.as_ref(),
                )
            })
            .await?
        };
        // Stored first, so the change is never made without its card.
        // One cut short may have had more to propose, so its change waits for the user.
        if !matches!(turn.stop, StopReason::Interrupted | StopReason::Stopped)
            && proposals::applies_itself(&turn.proposals)
            && let Some(p) = saved.proposals.iter_mut().find(|p| p.domain == "calendar")
        {
            *p = apply_unasked(&state, p.clone()).await;
        }
        // Long enough now: the start is summarized after the reply, which
        // doesn't wait for it. The conversation stays busy until it's done.
        let threshold = agent.compaction_tokens();
        let compacting = threshold > 0 && turn.usage.context_tokens >= threshold && {
            let id = saved.conversation_id;
            // A new conversation isn't held busy by its first turn.
            match busy.or_else(|| Busy::acquire(&state, id).ok()) {
                Some(busy) => {
                    // Marked before the reply goes, so a message sent next waits.
                    let marked = Compacting::mark(&state, id);
                    match compaction_plan(&state, id, threshold, agent.zone()).await {
                        Some(plan) => {
                            let state = state.clone();
                            tokio::spawn(async move {
                                let _marked = marked;
                                compact(state, agent, id, plan, busy).await;
                            });
                            true
                        }
                        None => {
                            // Free before unmarked, so a message waiting on it goes.
                            drop(busy);
                            drop(marked);
                            false
                        }
                    }
                }
                None => false,
            }
        };
        Ok::<_, ApiError>((turn, saved, compacting))
    }))
}

/// Waits for a turn to end and be stored, and says what it was.
async fn finished(task: TurnTask) -> Result<ChatResponse, ApiError> {
    let (turn, saved, compacting) = task.await.map_err(|_| ApiError::Internal)??;
    let turn = Arc::into_inner(turn).ok_or(ApiError::Internal)?;
    Ok(ChatResponse {
        conversation_id: saved.conversation_id,
        turn_id: saved.turn_id,
        reply: turn.reply,
        stop: turn.stop,
        empty: turn.empty,
        messages: turn.messages,
        trace: turn.trace,
        usage: turn.usage,
        files: turn
            .files
            .into_iter()
            .zip(saved.file_ids)
            .map(|(f, id)| ChatFile {
                id,
                media_type: chat::media_type(&f.name),
                size: f.bytes.len(),
                data: STANDARD.encode(&f.bytes),
                name: f.name,
            })
            .collect(),
        proposals: saved.proposals,
        memory_changes: saved.memory_changes,
        skill_changes: saved.skill_changes,
        uploads: saved.uploads,
        compacting,
    })
}

async fn list_conversations(
    State(state): State<AppState>,
    Extension(device): Extension<PairedDevice>,
) -> Result<Json<Vec<chat::ConversationSummary>>, ApiError> {
    let mut all = chat_db(&state, chat::list).await?;
    if device != PairedDevice::Phone {
        all.retain(|c| c.computer);
    }
    Ok(Json(all))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SearchQuery {
    #[serde(default)]
    q: String,
    since: Option<String>,
    until: Option<String>,
    limit: Option<usize>,
}

/// Past conversations matching `q` (see `search`), matched words between
/// U+E000 and U+E001 (private-use characters, which text doesn't hold,
/// unlike Markdown's `**`); with only `since`/`until` (YYYY-MM-DD), those active then.
/// The threads Nuo works in on its own are left out.
async fn search_conversations(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<SearchQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<Json<Vec<search::Found>>, ApiError> {
    let axum::extract::Query(q) = q.map_err(|e| ApiError::InvalidSearch(e.body_text()))?;
    let day = |field: &str, v: Option<String>| {
        v.map(|t| {
            chrono::NaiveDate::parse_from_str(&t, "%Y-%m-%d")
                .map_err(|_| ApiError::InvalidSearch(format!("{field} must be YYYY-MM-DD")))
        })
        .transpose()
    };
    let (since, until) = (day("since", q.since)?, day("until", q.until)?);
    if let (Some(s), Some(u)) = (since, until)
        && s > u
    {
        return Err(ApiError::InvalidSearch("since is after until".into()));
    }
    let zone = state.agent().map(|a| a.zone()).unwrap_or_default();
    let filter = search::Filter {
        exclude: None,
        no_threads: true,
        zone,
        since,
        until,
        limit: q.limit.unwrap_or(search::MAX_CONVERSATIONS),
    };
    if q.q.len() > 500 {
        return Err(ApiError::InvalidSearch("q is too long".into()));
    }
    Ok(Json(
        chat_db(&state, move |c| {
            search::search(c, &q.q, &filter, ("\u{E000}", "\u{E001}"))
        })
        .await?,
    ))
}

/// A stored conversation, and whether its start is being summarized now.
#[derive(Serialize)]
struct ConversationView {
    #[serde(flatten)]
    conversation: chat::Conversation,
    compacting: bool,
    /// Why the last compaction failed; null if it didn't, or another started.
    compaction_error: Option<CompactionFailure>,
}

impl ConversationView {
    /// `compacting`: those being compacted before `conversation` was read.
    /// Looked at after, one that ended in between would seem to have left
    /// neither a summary nor an error.
    fn of(state: &AppState, conversation: chat::Conversation, compacting: &HashSet<i64>) -> Self {
        let id = conversation.id;
        let compacting = compacting.contains(&id);
        let compaction_error = state.compaction_errors.lock().unwrap().get(&id).cloned();
        Self {
            conversation,
            compacting,
            compaction_error,
        }
    }
}

async fn get_conversation(
    State(state): State<AppState>,
    Path(id): Path<i64>,
) -> Result<Json<ConversationView>, ApiError> {
    let compacting = state.chat_compacting.lock().unwrap().clone();
    let conversation = chat_db(&state, move |c| chat::get(c, id))
        .await?
        .ok_or(ApiError::ConversationNotFound)?;
    Ok(Json(ConversationView::of(
        &state,
        conversation,
        &compacting,
    )))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RenameBody {
    title: String,
}

async fn rename_conversation(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    Json(body): Json<RenameBody>,
) -> Result<StatusCode, ApiError> {
    let title = body.title.trim().to_string();
    if title.is_empty() || title.chars().count() > 200 {
        return Err(ApiError::BadRequest);
    }
    match chat_db(&state, move |c| chat::rename(c, id, &title)).await? {
        true => Ok(StatusCode::NO_CONTENT),
        false => Err(ApiError::ConversationNotFound),
    }
}

async fn delete_conversation(
    State(state): State<AppState>,
    Path(id): Path<i64>,
) -> Result<StatusCode, ApiError> {
    // A compaction under way is waited for, as a message is.
    let _busy = Busy::acquire_after_compaction(&state, id).await?;
    let (main, deleted) = chat_db(&state, move |c| {
        if chat::is_main(c, id)? {
            return Ok((true, false));
        }
        Ok((false, chat::delete(c, id)?))
    })
    .await?;
    match (main, deleted) {
        (true, _) => Err(ApiError::MainConversation),
        (_, true) => {
            // A new conversation can get its id.
            state.compaction_errors.lock().unwrap().remove(&id);
            Ok(StatusCode::NO_CONTENT)
        }
        _ => Err(ApiError::ConversationNotFound),
    }
}

/// How often due checks, queued thread work and reports are looked for.
const CHECK_TICK: std::time::Duration = std::time::Duration::from_secs(30);
/// Threads (see `tasks`) running at once.
const MAX_THREADS: usize = 3;

/// What Nuo does on its own, for as long as the server runs: scheduled
/// checks as they fall due (see `checks`), work the main chat handed its
/// tasks' threads, and the threads' reports back to the main chat (see
/// `tasks`). Nothing runs while the vaults are locked: what falls due
/// meanwhile runs once they are open again.
pub async fn run_background(state: AppState) {
    let mut tick = tokio::time::interval(CHECK_TICK);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        tokio::select! {
            _ = tick.tick() => {}
            _ = state.background.wake.notified() => {}
        }
        if !open(&state) {
            continue;
        }
        // Thread work left claimed with nothing running it (the server
        // stopped, or the vaults locked mid-turn) goes back in the queue.
        // Only with every place free: a claimed run always holds one, so
        // none is running, and none can be claimed meanwhile.
        if let Ok(all) = state
            .threads
            .clone()
            .try_acquire_many_owned(MAX_THREADS as u32)
        {
            let now = chrono::Utc::now().timestamp_millis();
            let _ = chat_db(&state, move |c| crate::tasks::unclaim_all(c, now)).await;
            drop(all);
        }
        run_due_checks(&state).await;
        // Pushes that failed, tried again, without holding up the checks;
        // not while a round (Firebase slow to answer) is still going.
        if !state.push.busy() {
            let (push, vaults) = (state.push.clone(), state.vaults.clone());
            tokio::spawn(async move { push.flush(&vaults).await });
        }
        let threads = state.clone();
        tokio::spawn(async move { run_threads(&threads).await });
        run_reports(&state).await;
    }
}

/// Every vault is open. The docs' may still be to come: a server updated
/// on its own is handed the keys of the vaults there were, and makes that one
/// the next time the phone unlocks it. Until then the rest goes on without it.
fn all_unlocked(vaults: &Vaults) -> bool {
    Domain::ALL.into_iter().all(|d| match vaults.state(d) {
        VaultState::Unlocked => true,
        VaultState::Absent => d == Domain::Documents,
        VaultState::Locked => false,
    })
}

/// The vaults are open and chat is on.
fn open(state: &AppState) -> bool {
    state.vaults.is_initialized() && all_unlocked(&state.vaults) && state.agent().is_some()
}

/// Start the thread work queued, as many as may run at once, each as a turn
/// in its task's thread (started by this run if the task has none yet);
/// returns how many ran, once all have. Each one's answer goes back to the
/// main chat as a report; work that can't start now (the user is chatting
/// in the thread, the vaults locked) waits for the next look.
pub async fn run_threads(state: &AppState) -> usize {
    if !open(state) {
        return 0;
    }
    // Places first, then as many runs as there are places: a run is never
    // claimed (shown working) while it waits for one.
    let mut permits = Vec::new();
    while let Ok(p) = state.threads.clone().try_acquire_owned() {
        permits.push(p);
    }
    if permits.is_empty() {
        return 0;
    }
    let free = permits.len();
    let now = chrono::Utc::now().timestamp_millis();
    let Ok(runs) = chat_db(state, move |c| crate::tasks::claim_runs(c, free, now)).await else {
        return 0;
    };
    let mut running = Vec::new();
    for (run, permit) in runs.into_iter().zip(permits) {
        let state = state.clone();
        running.push(tokio::spawn(async move {
            let _permit = permit;
            run_thread(&state, run).await
        }));
    }
    let n = running.len();
    for r in running {
        let _ = r.await;
    }
    n
}

async fn run_thread(state: &AppState, run: crate::tasks::Run) {
    let body = ChatBody {
        conversation_id: run.thread_id,
        message: String::new(),
        attachments: Vec::new(),
        computer: false,
        dictated: false,
    };
    let task_id = run.task_id;
    // The user is waiting to send a message in the thread: they go first.
    let waiting = run
        .thread_id
        .is_some_and(|id| state.chat_waiting.lock().unwrap().contains_key(&id));
    // Called off (end_thread, the task closed) since it was claimed: nothing to run.
    let id = run.id;
    if !chat_db(state, move |c| crate::tasks::run_live(c, id))
        .await
        .unwrap_or(true)
    {
        return;
    }
    let started = if waiting {
        Err(ApiError::ConversationBusy)
    } else {
        start_turn_for(state.clone(), body, None, Some(Wake::Thread(run.clone()))).await
    };
    let outcome = match started {
        Ok(task) => {
            // end_thread can stop it from here on.
            state
                .background
                .started(task_id, run.id, task.abort_handle());
            let done = finished(task).await;
            state.background.finished(task_id, run.id);
            done
        }
        Err(e) => Err(e),
    };
    let now = chrono::Utc::now().timestamp_millis();
    let stored = match outcome {
        Ok(done) => {
            let mut tools: Vec<(String, usize)> = Vec::new();
            for step in &done.trace {
                match tools.iter_mut().find(|(t, _)| *t == step.tool) {
                    Some((_, n)) => *n += 1,
                    None => tools.push((step.tool.clone(), 1)),
                }
            }
            let outcome = crate::tasks::Outcome {
                answer: done.reply,
                stopped: stopped_short(&done.stop, done.empty.as_ref()).map(str::to_string),
                error: None,
                tools,
                changes: done
                    .proposals
                    .iter()
                    .map(|p| {
                        let why = p.note.as_ref().map(|n| format!(" Reason: {n}"));
                        format!(
                            "\"{}\": {}{}",
                            p.summary,
                            proposals::meaning(&p.status, p.auto),
                            why.unwrap_or_default()
                        )
                    })
                    .collect(),
                cost_usd: done.usage.cost_usd,
            };
            let thread = done.conversation_id;
            chat_db(state, move |c| {
                crate::tasks::run_finished(c, &run, Some(thread), &outcome, now)
            })
            .await
        }
        Err(ApiError::ConversationBusy | ApiError::Vault(_) | ApiError::AgentUnavailable) => {
            let id = run.id;
            return chat_db(state, move |c| {
                crate::tasks::unclaim(c, id, chrono::Utc::now().timestamp_millis())
            })
            .await
            .unwrap_or_else(|e| tracing::warn!(error = ?e, "thread work not requeued"));
        }
        // Stopped by end_thread (or the server failed): an ended thread's
        // run reports nothing, as run_finished sees.
        Err(e) => {
            let (_, code, detail) = e.parts();
            tracing::warn!(task = run.task_id, code, "thread run failed");
            let outcome = crate::tasks::Outcome {
                error: Some(match detail {
                    Some(d) => format!("{code} ({d})"),
                    None => code.to_string(),
                }),
                ..Default::default()
            };
            chat_db(state, move |c| {
                crate::tasks::run_finished(c, &run, run.thread_id, &outcome, now)
            })
            .await
        }
    };
    if let Err(e) = stored {
        tracing::warn!(error = ?e, "thread report not stored");
    }
    // The report goes to the main chat now, not at the next look.
    state.background.wake.notify_one();
}

/// Why a turn stopped short, in words for the main chat; None if it finished.
fn stopped_short(stop: &StopReason, empty: Option<&EmptyAnswer>) -> Option<&'static str> {
    match stop {
        StopReason::Done => None,
        StopReason::Empty => Some(match empty.map(|e| e.why) {
            Some(EmptyWhy::Blocked) => "the model or its provider refused to answer",
            Some(EmptyWhy::Length) => "it ran out of tokens before it answered",
            Some(EmptyWhy::Unclear) | None => "it answered with nothing",
        }),
        StopReason::MaxRounds => Some("it reached the most model calls one turn may make"),
        StopReason::Budget => Some("it reached the cost or token budget of one turn"),
        StopReason::Timeout => Some("it ran out of time for one turn"),
        StopReason::Interrupted => Some("the user wrote meanwhile"),
        StopReason::Stopped => Some("the user stopped it"),
    }
}

/// Run the threads' reports waiting for the main chat as one turn there;
/// returns whether one ran. Reports wait while the user is chatting there,
/// and are dropped after a few failed turns.
pub async fn run_reports(state: &AppState) -> bool {
    if !open(state) {
        return false;
    }
    let Ok((reports, main)) = chat_db(state, |c| {
        Ok((crate::tasks::inbox(c)?, chat::open_main(c)?))
    })
    .await
    else {
        return false;
    };
    // Nor while the user waits to send a message there: they go first.
    if reports.is_empty() || state.chat_waiting.lock().unwrap().contains_key(&main) {
        return false;
    }
    let ids: Vec<i64> = reports.iter().map(|r| r.id).collect();
    let body = ChatBody {
        conversation_id: Some(main),
        message: String::new(),
        attachments: Vec::new(),
        computer: false,
        dictated: false,
    };
    let outcome =
        match start_turn_for(state.clone(), body, None, Some(Wake::Reports(reports))).await {
            Ok(task) => finished(task).await.map(|_| ()),
            Err(e) => Err(e),
        };
    match outcome {
        Ok(()) => true,
        Err(ApiError::ConversationBusy | ApiError::Vault(_) | ApiError::AgentUnavailable) => false,
        Err(e) => {
            let (_, code, _) = e.parts();
            let now = chrono::Utc::now().timestamp_millis();
            let dropped = chat_db(state, move |c| crate::tasks::reports_failed(c, &ids, now))
                .await
                .unwrap_or(0);
            tracing::warn!(code, dropped, "main chat turn for reports failed");
            false
        }
    }
}

/// Calendar reminders, for as long as the server runs: each tick, those
/// whose time has come are queued and pushed. Apart from [`run_background`],
/// so a long agent turn there doesn't hold them up, and with or without
/// chat set up: only the vaults need to be open.
pub async fn run_reminders(state: AppState) {
    let mut tick = tokio::time::interval(CHECK_TICK);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        tick.tick().await;
        let unlocked = state.vaults.is_initialized()
            && [Domain::Settings, Domain::Calendar, Domain::Chat]
                .into_iter()
                .all(|d| state.vaults.state(d) == VaultState::Unlocked);
        if !unlocked {
            continue;
        }
        queue_reminders(&state).await;
        // What's new, and retries (with chat off, nothing else sends them).
        if !state.push.busy() {
            let (push, vaults) = (state.push.clone(), state.vaults.clone());
            tokio::spawn(async move { push.flush(&vaults).await });
        }
    }
}

/// Calendar reminders whose time has come, queued to push (see `reminders`).
/// Without a Firebase key there's nothing to push them with: none is queued.
pub async fn queue_reminders(state: &AppState) -> usize {
    let now = chrono::Utc::now().timestamp_millis();
    let v = state.vaults.clone();
    let found = tokio::task::spawn_blocking(move || -> Result<usize, ApiError> {
        let settings = v.with_conn(Domain::Settings, settings::load)?;
        if settings.firebase_service_account().is_none() {
            return Ok(0);
        }
        let home = settings.time_zone();
        let due = v.with_conn_try(Domain::Calendar, |c| {
            crate::reminders::due(c, home, now).map_err(ApiError::from)
        })?;
        if due.is_empty() {
            return Ok(0);
        }
        Ok(v.with_conn(Domain::Chat, |c| crate::reminders::queue(c, &due, now))?)
    })
    .await;
    match found {
        Ok(Ok(n)) => n,
        Ok(Err(e)) => {
            tracing::warn!(error = ?e, "calendar reminders not queued");
            0
        }
        Err(_) => 0,
    }
}

/// Run the checks due now, one at a time, each as a turn in its
/// conversation (the main chat); returns how many ran. One whose
/// conversation is busy (the user is chatting there) waits for the next
/// look. One whose run fails is tried again later and stops after a few
/// failures; a lock in the middle isn't a failure, the check just runs
/// again once the vaults are open.
pub async fn run_due_checks(state: &AppState) -> usize {
    if !open(state) {
        return 0;
    }
    let now = chrono::Utc::now().timestamp_millis();
    let Ok(due) = chat_db(state, move |c| crate::checks::due(c, now)).await else {
        return 0;
    };
    let mut ran = 0;
    for check in due {
        let id = check.id;
        // Cancelled, or moved, while the ones before it ran.
        let Ok(Some(check)) = chat_db(state, move |c| crate::checks::get(c, id)).await else {
            continue;
        };
        if check.due_at > chrono::Utc::now().timestamp_millis() {
            continue;
        }
        // The user is waiting to chat there: they go first.
        if state
            .chat_waiting
            .lock()
            .unwrap()
            .contains_key(&check.conversation_id)
        {
            continue;
        }
        // However checks keep scheduling checks, they run a bounded number
        // of times a day; the rest wait.
        let day_ago = chrono::Utc::now().timestamp_millis() - 86_400_000;
        if chat_db(state, move |c| crate::checks::runs_since(c, day_ago))
            .await
            .is_ok_and(|n| n >= crate::checks::MAX_RUNS_A_DAY)
        {
            tracing::warn!(
                "check runs paused: {} in the last day",
                crate::checks::MAX_RUNS_A_DAY
            );
            break;
        }
        let body = ChatBody {
            conversation_id: Some(check.conversation_id),
            message: String::new(),
            attachments: Vec::new(),
            computer: false,
            dictated: false,
        };
        let outcome =
            match start_turn_for(state.clone(), body, None, Some(Wake::Check(check))).await {
                Ok(task) => finished(task).await.map(|_| ()),
                Err(e) => Err(e),
            };
        match outcome {
            Ok(()) => ran += 1,
            Err(ApiError::ConversationBusy) => {}
            Err(ApiError::Vault(_) | ApiError::AgentUnavailable) => break,
            Err(e) => {
                let (_, code, detail) = e.parts();
                let now = chrono::Utc::now().timestamp_millis();
                let zone = state.agent().map(|a| a.zone()).unwrap_or_default();
                let stopped = chat_db(state, move |c| crate::checks::failed(c, id, now, zone))
                    .await
                    .unwrap_or(false);
                tracing::warn!(check = id, code, ?detail, stopped, "check run failed");
            }
        }
    }
    ran
}

/// Longest a phone can wait for the next notification.
// Under the phone's 60 s read timeout (and a proxy's idle one), so an empty
// poll answers rather than times out.
const MAX_NOTIFICATION_WAIT_SECS: u64 = 50;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct NotificationsQuery {
    /// Only those after this id (the last the phone has).
    after: Option<i64>,
    /// With none after `after` yet, wait this many seconds for one.
    #[serde(default)]
    wait: u64,
}

#[derive(Serialize)]
struct NotificationsView {
    notifications: Vec<crate::notifications::Notification>,
    unread: i64,
}

/// Notifications, oldest first: those after `after`, or the latest. With
/// `wait`, an empty answer waits (up to a minute) for the next one, so the
/// phone can keep asking without a busy loop.
async fn list_notifications(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<NotificationsQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<Json<NotificationsView>, ApiError> {
    let axum::extract::Query(q) = q.map_err(|_| ApiError::BadRequest)?;
    if q.wait > MAX_NOTIFICATION_WAIT_SECS {
        return Err(ApiError::BadRequest);
    }
    let until = tokio::time::Instant::now() + std::time::Duration::from_secs(q.wait);
    loop {
        let after = q.after;
        let (notifications, unread) = chat_db(&state, move |c| {
            Ok((
                crate::notifications::list(c, after)?,
                crate::notifications::unread(c)?,
            ))
        })
        .await?;
        if !notifications.is_empty() || tokio::time::Instant::now() >= until {
            return Ok(Json(NotificationsView {
                notifications,
                unread,
            }));
        }
        // A local read every second is cheap, and simpler than a signal
        // from every place a notification is sent.
        tokio::time::sleep_until(
            until.min(tokio::time::Instant::now() + std::time::Duration::from_secs(1)),
        )
        .await;
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ReadNotifications {
    up_to: i64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Device {
    /// The phone's FCM registration token.
    token: String,
}

#[derive(Deserialize)]
struct DeviceCan {
    /// Its app draws calendar reminders itself (see `push::DRAWS_MIGRATION`).
    /// In the query, which a server from before it ignores.
    #[serde(default)]
    draws_reminders: bool,
}

/// The phone wants notifications pushed to it: each time the app opens, as
/// Firebase may have given it a new token. Notifications still being pushed
/// (from the last hour, not yet on every phone) go to it at once.
async fn register_device(
    State(state): State<AppState>,
    headers: axum::http::HeaderMap,
    Query(DeviceCan { draws_reminders }): Query<DeviceCan>,
    body: Result<Json<Device>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    let Json(Device { token }) = body.map_err(|_| ApiError::BadRequest)?;
    let now = chrono::Utc::now().timestamp_millis();
    // Checked again in the transaction that saves it: another phone may have been
    // paired while this waited. If it is paired after the check, forgetting this
    // one's pushes waits for the transaction, and finds what it saved.
    let auth = state.auth.clone();
    chat_db(&state, move |c| {
        let tx = rusqlite::Transaction::new_unchecked(c, rusqlite::TransactionBehavior::Immediate)?;
        let paired = bearer(&headers).is_some_and(|t| auth.verify(t));
        let saved = paired.then(|| crate::push::register(&tx, &token, draws_reminders, now));
        tx.commit()?;
        Ok(saved)
    })
    .await?
    .ok_or(ApiError::Unauthorized)?
    .map_err(|why| ApiError::InvalidDevice(why.into()))?;
    let (push, vaults) = (state.push.clone(), state.vaults.clone());
    tokio::spawn(async move { push.flush(&vaults).await });
    Ok(StatusCode::NO_CONTENT)
}

/// The phone wants no more pushes (the user turned them off, or signed out).
async fn forget_device(
    State(state): State<AppState>,
    body: Result<Json<Device>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    let Json(Device { token }) = body.map_err(|_| ApiError::BadRequest)?;
    chat_db(&state, move |c| crate::push::forget(c, &token)).await?;
    Ok(StatusCode::NO_CONTENT)
}

/// The user has seen every notification up to `up_to`.
async fn read_notifications(
    State(state): State<AppState>,
    body: Result<Json<ReadNotifications>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    let Json(ReadNotifications { up_to }) = body.map_err(|_| ApiError::BadRequest)?;
    let now = chrono::Utc::now().timestamp_millis();
    chat_db(&state, move |c| {
        crate::notifications::mark_read(c, up_to, now)
    })
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct TasksQuery {
    #[serde(default)]
    closed: bool,
}

/// Nuo's task list: open and waiting tasks (with `closed`, all), most
/// recently changed first, each with its whole log.
async fn list_tasks(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<TasksQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<Json<Vec<crate::tasks::Task>>, ApiError> {
    let axum::extract::Query(q) = q.map_err(|_| ApiError::BadRequest)?;
    chat_db(&state, move |c| crate::tasks::list(c, q.closed, false))
        .await
        .map(Json)
}

async fn get_task(
    State(state): State<AppState>,
    Path(id): Path<i64>,
) -> Result<Json<crate::tasks::Task>, ApiError> {
    chat_db(&state, move |c| crate::tasks::get(c, id))
        .await?
        .map(Json)
        .ok_or(ApiError::TaskNotFound)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct TaskChange {
    title: Option<String>,
    status: Option<String>,
    next_step: Option<String>,
    note: Option<String>,
}

/// The user changes a task on Nuo's list (marks it done or dropped, adds a
/// note): logged as theirs, and told to the main chat before its next turn.
async fn update_task(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    body: Result<Json<TaskChange>, JsonRejection>,
) -> Result<Json<crate::tasks::Task>, ApiError> {
    let Json(b) = body.map_err(|_| ApiError::BadRequest)?;
    let change = crate::tasks::Change {
        title: b.title,
        status: b.status,
        next_step: b.next_step,
        note: b.note,
    };
    let now = chrono::Utc::now().timestamp_millis();
    vault_db(&state, Domain::Chat, move |c| {
        crate::tasks::update(c, id, change, crate::tasks::Author::User, now).map_err(|e| match e {
            crate::tasks::TaskError::Invalid(why) => ApiError::InvalidTask(why),
            crate::tasks::TaskError::NotFound => ApiError::TaskNotFound,
            crate::tasks::TaskError::Db(e) => e.into(),
        })
    })
    .await
    .map(Json)
}

/// The checks waiting, soonest first.
async fn list_checks(
    State(state): State<AppState>,
) -> Result<Json<Vec<crate::checks::Check>>, ApiError> {
    chat_db(&state, crate::checks::active).await.map(Json)
}

/// Cancel a waiting check.
async fn cancel_check(
    State(state): State<AppState>,
    Path(id): Path<i64>,
) -> Result<StatusCode, ApiError> {
    let now = chrono::Utc::now().timestamp_millis();
    let cancelled = chat_db(&state, move |c| match crate::checks::cancel(c, id, now) {
        Ok(()) => Ok(true),
        Err(crate::checks::CheckError::Db(e)) => Err(e),
        Err(_) => Ok(false),
    })
    .await?;
    if cancelled {
        Ok(StatusCode::NO_CONTENT)
    } else {
        Err(ApiError::CheckNotFound)
    }
}

#[derive(Deserialize)]
struct ReadQuery {
    /// The last turn the app has shown; checks that wrote after it stay unread.
    through: Option<i64>,
}

/// The user has read the conversation: what checks ran in it is no longer unread.
async fn mark_read(
    State(state): State<AppState>,
    Path(id): Path<i64>,
    axum::extract::Query(q): axum::extract::Query<ReadQuery>,
) -> Result<StatusCode, ApiError> {
    match chat_db(&state, move |c| crate::checks::mark_read(c, id, q.through)).await? {
        true => Ok(StatusCode::NO_CONTENT),
        false => Err(ApiError::ConversationNotFound),
    }
}

/// The user's main chat, created (empty) the first time it's asked for.
/// Chat in it with `/v1/chat` and its id, as in any conversation.
async fn get_main(State(state): State<AppState>) -> Result<Json<ConversationView>, ApiError> {
    let compacting = state.chat_compacting.lock().unwrap().clone();
    let conversation = chat_db(&state, |c| {
        let id = chat::open_main(c)?;
        chat::get(c, id)
    })
    .await?
    .ok_or(ApiError::Internal)?;
    Ok(Json(ConversationView::of(
        &state,
        conversation,
        &compacting,
    )))
}

async fn get_file(
    State(state): State<AppState>,
    Path((id, file_id)): Path<(i64, i64)>,
) -> Result<Response, ApiError> {
    let (media_type, bytes) = chat_db(&state, move |c| chat::file(c, id, file_id))
        .await?
        .ok_or(ApiError::FileNotFound)?;
    Ok((
        [
            (header::CONTENT_TYPE, media_type),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff".to_string()),
            // Files are model-written: if one (an SVG, say) is ever opened
            // in a web view, it runs no scripts and is offered as a download.
            (
                header::CONTENT_SECURITY_POLICY,
                "default-src 'none'; style-src 'unsafe-inline'; img-src data:; sandbox".to_string(),
            ),
            (header::CONTENT_DISPOSITION, "attachment".to_string()),
        ],
        bytes,
    )
        .into_response())
}

/// Every proposal waiting for the user, oldest first.
async fn pending_proposals(State(state): State<AppState>) -> Result<Json<Vec<Proposal>>, ApiError> {
    Ok(Json(chat_db(&state, proposals::pending).await?))
}

fn proposal_id(id: Result<Path<i64>, PathRejection>) -> Result<i64, ApiError> {
    id.map(|Path(id)| id)
        .map_err(|_| ApiError::ProposalNotFound)
}

async fn get_proposal(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<Json<Proposal>, ApiError> {
    let id = proposal_id(id)?;
    chat_db(&state, move |c| proposals::get(c, id))
        .await?
        .map(Json)
        .ok_or(ApiError::ProposalNotFound)
}

async fn approve_proposal(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<Json<Proposal>, ApiError> {
    Ok(Json(apply_proposal(&state, proposal_id(id)?, false).await?))
}

/// Apply a turn's single calendar change, which needs no approval. The
/// proposal as it then stands: if it couldn't be tried, waiting for the user.
async fn apply_unasked(state: &AppState, proposal: Proposal) -> Proposal {
    let id = proposal.id;
    let mut tried = apply_proposal(state, id, true).await;
    if !matches!(
        tried,
        Ok(_) | Err(ApiError::ProposalStale(_) | ApiError::ProposalDecided(_))
    ) {
        // Once more: it may be in the calendar and only marking it failed, which this finds.
        tried = apply_proposal(state, id, true).await;
    }
    let undecided = match tried {
        Ok(applied) => return applied,
        // Settled all the same: failed, or decided by the user just now.
        Err(ApiError::ProposalStale(_) | ApiError::ProposalDecided(_)) => false,
        Err(_) => {
            tracing::warn!("a calendar change couldn't be applied; it waits for the user");
            true
        }
    };
    chat_db(state, move |c| {
        if undecided {
            proposals::put_back(c, id)?;
        }
        proposals::get(c, id)
    })
    .await
    .ok()
    .flatten()
    .unwrap_or(proposal)
}

/// Apply a pending proposal to its vault, as one record. `auto`: without
/// the user's approval. If a row it touches changed since it was proposed,
/// nothing is applied and the proposal is marked failed (`proposal_stale`),
/// so the model proposes it again from the data as it is.
async fn apply_proposal(state: &AppState, id: i64, auto: bool) -> Result<Proposal, ApiError> {
    // Claimed first (`applying`), so a rejection can't land in between.
    let (claimed, proposal, batch) = chat_db(state, move |c| {
        // Read (and parsed) before claiming, so a proposal that can't be
        // read isn't left `applying`.
        let batch = proposals::changes(c, id)?;
        let claimed = batch.is_some() && proposals::claim(c, id, auto)?;
        Ok((claimed, proposals::get(c, id)?, batch))
    })
    .await?;
    let (proposal, batch) = proposal.zip(batch).ok_or(ApiError::ProposalNotFound)?;
    if !claimed {
        return Err(ApiError::ProposalDecided(proposal.status));
    }
    let now = chrono::Utc::now().timestamp_millis();
    let summary = proposal.summary.clone();
    let chat_id = proposal.conversation_id;
    let applied = match batch {
        proposals::Batch::Finance(batch) => {
            finance_db(state, move |c| {
                // Applied already, but the answer (or marking it) was lost.
                if let Some(found) = changes::record_of_proposal(c, id, chat_id, &summary)? {
                    return Ok(Ok(found));
                }
                match changes::apply(c, id, Some(chat_id), &summary, &batch, now) {
                    Ok(record) => Ok(Ok((record, false))),
                    Err(ApplyError::Db(e)) => Err(e.into()),
                    Err(e) => Ok(Err(e.to_string())),
                }
            })
            .await?
        }
        proposals::Batch::Calendar(batch) => {
            use crate::calendar::changes as cal;
            vault_db(state, Domain::Calendar, move |c| {
                if let Some(found) = cal::record_of_proposal(c, id, chat_id, &summary)? {
                    return Ok(Ok(found));
                }
                match cal::apply(c, id, Some(chat_id), &summary, &batch, now) {
                    Ok(record) => Ok(Ok((record, false))),
                    Err(cal::ApplyError::Db(e)) => Err(e.into()),
                    Err(e) => Ok(Err(e.to_string())),
                }
            })
            .await?
        }
    };
    let (status, note, record) = match &applied {
        // Applied, then reverted from the ledger before this was marked.
        Ok((record, true)) => ("reverted", None, Some(*record)),
        Ok((record, false)) => ("applied", None, Some(*record)),
        Err(why) => ("failed", Some(why.clone()), None),
    };
    let decided = chat_db(state, move |c| {
        proposals::decide(c, id, "applying", status, note.as_deref(), record, now)?;
        proposals::get(c, id)
    })
    .await?
    // Its conversation was deleted meanwhile: say what happened all the same.
    .unwrap_or(Proposal {
        status: status.into(),
        auto,
        note: applied.as_ref().err().cloned(),
        record_id: applied.as_ref().ok().map(|(r, _)| *r),
        decided_at: Some(now),
        ..proposal
    });
    match applied {
        Ok(_) => Ok(decided),
        Err(why) => Err(ApiError::ProposalStale(why)),
    }
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields)]
struct RejectBody {
    #[serde(default)]
    note: Option<String>,
}

/// Reject a pending proposal, with an optional note the model will see.
async fn reject_proposal(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Option<Json<RejectBody>>,
) -> Result<Json<Proposal>, ApiError> {
    let id = proposal_id(id)?;
    let note = body
        .map(|Json(b)| b.note)
        .unwrap_or_default()
        .map(|n| n.trim().to_string())
        .filter(|n| !n.is_empty());
    if note
        .as_ref()
        .is_some_and(|n| n.chars().count() > proposals::MAX_NOTE_CHARS)
    {
        return Err(ApiError::BadRequest);
    }
    let now = chrono::Utc::now().timestamp_millis();
    let (decided, proposal) = chat_db(&state, move |c| {
        let decided = proposals::decide(c, id, "pending", "rejected", note.as_deref(), None, now)?;
        Ok((decided, proposals::get(c, id)?))
    })
    .await?;
    let proposal = proposal.ok_or(ApiError::ProposalNotFound)?;
    if !decided {
        return Err(ApiError::ProposalDecided(proposal.status));
    }
    Ok(Json(proposal))
}

/// Undo a record made from a proposal. 204 when done.
async fn revert_record(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = id
        .map(|Path(id)| id)
        .map_err(|_| ApiError::RecordNotFound)?;
    let now = chrono::Utc::now().timestamp_millis();
    let (reverted, proposal) = finance_db(&state, move |c| {
        let reverted = changes::revert(c, id, now).map_err(|e| match e {
            RevertError::NotFound => ApiError::RecordNotFound,
            RevertError::AlreadyReverted => ApiError::AlreadyReverted,
            RevertError::NotRevertable => ApiError::NotRevertable,
            RevertError::Conflict(why) => ApiError::RevertConflict(why),
            RevertError::Db(e) => e.into(),
        });
        let proposal = match &reverted {
            Ok(()) | Err(ApiError::AlreadyReverted) => changes::proposal_of_record(c, id)?,
            Err(_) => None,
        };
        Ok((reverted, proposal))
    })
    .await?;
    // The proposal it came from says so, for the app and the model; again
    // on a repeat, in case marking it was lost the first time.
    if let Some((proposal, chat_id, summary)) = proposal {
        chat_db(&state, move |c| {
            proposals::mark_reverted(c, proposal, chat_id, &summary, id, now)
        })
        .await?;
    }
    reverted.map(|()| StatusCode::NO_CONTENT)
}

// --- Calendar ------------------------------------------------------------------

impl From<crate::calendar::CalendarError> for ApiError {
    fn from(e: crate::calendar::CalendarError) -> Self {
        use crate::calendar::CalendarError as E;
        match e {
            E::Invalid(why) => ApiError::InvalidCalendar(why),
            E::ReadOnly(why) => ApiError::CalendarReadOnly(why),
            E::NotFound => ApiError::CalendarNotFound,
            E::Db(e) => e.into(),
        }
    }
}

impl From<crate::notepad::NoteError> for ApiError {
    fn from(e: crate::notepad::NoteError) -> Self {
        use crate::notepad::NoteError as E;
        match e {
            E::Invalid(why) => ApiError::InvalidNote(why),
            E::NotFound => ApiError::NoteNotFound,
            E::Db(e) => e.into(),
        }
    }
}

/// Room for a note at every limit, written out as JSON.
const NOTE_BODY_LIMIT: usize = 8 * 1024 * 1024;

fn note_id(id: Result<Path<i64>, PathRejection>) -> Result<i64, ApiError> {
    id.map(|Path(id)| id).map_err(|_| ApiError::NoteNotFound)
}

fn note_body<T>(body: Result<Json<T>, JsonRejection>) -> Result<T, ApiError> {
    body.map(|Json(b)| b)
        .map_err(|e| ApiError::InvalidNote(e.body_text()))
}

/// Every note, the bin's too, once what has been in the bin a week is gone.
async fn notes_list(State(state): State<AppState>) -> Result<Json<serde_json::Value>, ApiError> {
    let now = chrono::Utc::now().timestamp_millis();
    calendar_db(&state, move |c| {
        crate::notepad::empty_old_bin(c, now)?;
        Ok(serde_json::json!({ "notes": crate::notepad::notes(c)? }))
    })
    .await
    .map(Json)
}

/// Makes a note; sent again with the same `key`, it's the one made then.
async fn note_create(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<KeyQuery>, axum::extract::rejection::QueryRejection>,
    body: Result<Json<crate::notepad::NoteInput>, JsonRejection>,
) -> Result<Json<crate::notepad::Note>, ApiError> {
    let key = q
        .map(|axum::extract::Query(q)| q.key)
        .map_err(|e| ApiError::InvalidNote(e.body_text()))?;
    let i = note_body(body)?;
    let now = chrono::Utc::now().timestamp_millis();
    let parcel = i.parcel.is_some();
    let made = calendar_db(&state, move |c| {
        Ok(crate::notepad::create_once(
            c,
            i,
            key.as_deref(),
            false,
            now,
        )?)
    })
    .await?;
    if parcel {
        ask_about_parcels(&state);
    }
    Ok(Json(made))
}

/// Changes a note: a field left out stays as it is.
async fn note_change(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<crate::notepad::NotePatch>, JsonRejection>,
) -> Result<Json<crate::notepad::Note>, ApiError> {
    let (id, p) = (note_id(id)?, note_body(body)?);
    let now = chrono::Utc::now().timestamp_millis();
    let parcel = matches!(p.parcel, Some(Some(_)));
    let changed = calendar_db(&state, move |c| {
        Ok(crate::notepad::change(c, id, p, false, now)?)
    })
    .await?;
    if parcel {
        ask_about_parcels(&state);
    }
    Ok(Json(changed))
}

/// A parcel was just added: its carrier is asked now, not at the next look.
fn ask_about_parcels(state: &AppState) {
    if let Some(p) = &state.parcels {
        p.wake();
    }
}

fn parcels(state: &AppState) -> Result<Arc<crate::parcels::Tracker>, ApiError> {
    // Only for an unlocked Nuo, as everything about the user's things.
    if state.vaults.state(Domain::Calendar) != VaultState::Unlocked {
        return Err(VaultError::Locked.into());
    }
    state.parcels.clone().ok_or(ApiError::ParcelsAway)
}

fn parcel_body<T>(body: Result<Json<T>, JsonRejection>) -> Result<T, ApiError> {
    body.map(|Json(b)| b)
        .map_err(|e| ApiError::InvalidParcel(e.body_text()))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct FindBody {
    text: String,
}

/// The tracking number in what was pasted (a number, a link, a whole message), and its carrier.
async fn parcel_find(
    State(state): State<AppState>,
    body: Result<Json<FindBody>, JsonRejection>,
) -> Result<Json<crate::parcels::Found>, ApiError> {
    let b = parcel_body(body)?;
    match parcels(&state)?.find(&b.text).await {
        Ok(f) => Ok(Json(f)),
        Err(e @ crate::parcels::TrackError::NoNumber) => {
            Err(ApiError::InvalidParcel(e.to_string()))
        }
        Err(_) => Err(ApiError::ParcelsAway),
    }
}

/// Where a parcel is, before it's linked to a note. Nothing is kept.
async fn parcel_look(
    State(state): State<AppState>,
    body: Result<Json<crate::parcels::ParcelInput>, JsonRejection>,
) -> Result<Json<crate::parcels::Parcel>, ApiError> {
    use crate::parcels::{Answer, State as Said};
    let p = parcel_body(body)?
        .check()
        .map_err(ApiError::InvalidParcel)?;
    let now = chrono::Utc::now().timestamp_millis();
    let answer = parcels(&state)?.look(&p, &Said::default(), now).await;
    let mut out = p.onto(None, false);
    out.was_pinned = None;
    match answer {
        Answer::Said {
            carrier,
            carrier_name,
            state,
        } => {
            out.carrier = carrier;
            out.carrier_name = carrier_name;
            out.state = state;
        }
        Answer::Nothing {
            why,
            needs,
            carrier,
            carrier_name,
            ..
        } => {
            out.carrier = carrier.or(out.carrier);
            out.carrier_name = carrier_name.or(out.carrier_name);
            out.state.problem = Some(why);
            out.state.needs = needs;
        }
        Answer::Away | Answer::Busy => return Err(ApiError::ParcelsAway),
    }
    Ok(Json(out))
}

/// Deletes a note for good. 204 when done.
async fn note_delete(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = note_id(id)?;
    calendar_db(&state, move |c| Ok(crate::notepad::delete(c, id)?)).await?;
    Ok(StatusCode::NO_CONTENT)
}

// --- Docs ----------------------------------------------------------------

impl From<crate::documents::DocumentError> for ApiError {
    fn from(e: crate::documents::DocumentError) -> Self {
        use crate::documents::DocumentError as E;
        match e {
            E::Invalid(why) => ApiError::InvalidDocument(why),
            E::NotFound => ApiError::DocumentNotFound,
            E::FileMissing(hash) => ApiError::DocumentFileMissing(hash),
            E::Db(e) => e.into(),
        }
    }
}

async fn documents_db<R: Send + 'static>(
    state: &AppState,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, crate::documents::DocumentError> + Send + 'static,
) -> Result<R, ApiError> {
    vault_db(state, Domain::Documents, move |c| Ok(f(c)?)).await
}

fn document_id(id: Result<Path<i64>, PathRejection>) -> Result<i64, ApiError> {
    id.map(|Path(id)| id)
        .map_err(|_| ApiError::DocumentNotFound)
}

fn document_body<T>(body: Result<Json<T>, JsonRejection>) -> Result<T, ApiError> {
    body.map(|Json(b)| b)
        .map_err(|e| ApiError::InvalidDocument(e.body_text()))
}

fn file_hash(hash: Result<Path<String>, PathRejection>) -> Result<String, ApiError> {
    hash.ok()
        .map(|Path(h)| h)
        .filter(|h| crate::documents::is_hash(h))
        .ok_or(ApiError::FileNotFound)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SinceQuery {
    #[serde(default)]
    since: i64,
    #[serde(default)]
    epoch: Option<String>,
}

/// The docs changed after what a device has, the bin's too.
async fn documents_since(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<SinceQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<Json<crate::documents::Changes>, ApiError> {
    let q = q
        .map(|axum::extract::Query(q)| q)
        .map_err(|e| ApiError::InvalidDocument(e.body_text()))?;
    let now = chrono::Utc::now().timestamp_millis();
    documents_db(&state, move |c| {
        crate::documents::tidy(c, now)?;
        Ok(crate::documents::since(c, q.epoch.as_deref(), q.since)?)
    })
    .await
    .map(Json)
}

/// Makes a doc; sent again with the same `key`, it's the one made then.
async fn document_create(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<KeyQuery>, axum::extract::rejection::QueryRejection>,
    body: Result<Json<crate::documents::DocumentInput>, JsonRejection>,
) -> Result<Json<crate::documents::Document>, ApiError> {
    let key = q
        .map(|axum::extract::Query(q)| q.key)
        .map_err(|e| ApiError::InvalidDocument(e.body_text()))?;
    let i = document_body(body)?;
    let now = chrono::Utc::now().timestamp_millis();
    documents_db(&state, move |c| {
        crate::documents::create_once(c, &i, key.as_deref(), now)
    })
    .await
    .map(Json)
}

/// Changes a doc: a field left out stays as it is.
async fn document_change(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<crate::documents::DocumentPatch>, JsonRejection>,
) -> Result<Json<crate::documents::Document>, ApiError> {
    let (id, p) = (document_id(id)?, document_body(body)?);
    let now = chrono::Utc::now().timestamp_millis();
    documents_db(&state, move |c| crate::documents::change(c, id, &p, now))
        .await
        .map(Json)
}

/// Deletes a doc for good. 204 when done.
async fn document_delete(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = document_id(id)?;
    let now = chrono::Utc::now().timestamp_millis();
    documents_db(&state, move |c| crate::documents::delete(c, id, now)).await?;
    Ok(StatusCode::NO_CONTENT)
}

/// Takes a file a doc is about to show, as its bytes. 204 when kept.
async fn document_file_put(
    State(state): State<AppState>,
    hash: Result<Path<String>, PathRejection>,
    bytes: Result<axum::body::Bytes, axum::extract::rejection::BytesRejection>,
) -> Result<StatusCode, ApiError> {
    let hash = file_hash(hash)?;
    let bytes = bytes.map_err(|e| ApiError::InvalidDocument(e.body_text()))?;
    let now = chrono::Utc::now().timestamp_millis();
    documents_db(&state, move |c| {
        crate::documents::put_file(c, &hash, &bytes, now)
    })
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn document_file(
    State(state): State<AppState>,
    hash: Result<Path<String>, PathRejection>,
) -> Result<Response, ApiError> {
    let hash = file_hash(hash)?;
    let bytes = documents_db(&state, move |c| crate::documents::file(c, &hash))
        .await
        .map_err(|e| match e {
            ApiError::DocumentNotFound => ApiError::FileNotFound,
            e => e,
        })?;
    Ok((
        [
            (header::CONTENT_TYPE, "application/octet-stream"),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
            (header::CONTENT_DISPOSITION, "attachment"),
        ],
        bytes,
    )
        .into_response())
}

async fn calendar_db<R: Send + 'static>(
    state: &AppState,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, ApiError> + Send + 'static,
) -> Result<R, ApiError> {
    vault_db(state, Domain::Calendar, f).await
}

/// The user's time zone, which their days are in.
async fn home_zone(state: &AppState) -> Result<chrono_tz::Tz, ApiError> {
    Ok(
        vault_db(state, Domain::Settings, |c| Ok(settings::load(c)?))
            .await?
            .time_zone(),
    )
}

fn cal_id(id: Result<Path<i64>, PathRejection>) -> Result<i64, ApiError> {
    id.map(|Path(id)| id)
        .map_err(|_| ApiError::CalendarNotFound)
}

fn cal_body<T>(body: Result<Json<T>, JsonRejection>) -> Result<T, ApiError> {
    body.map(|Json(b)| b)
        .map_err(|e| ApiError::InvalidCalendar(e.body_text()))
}

/// Every calendar, Nuo's own first, then the links'.
async fn cal_list(
    State(state): State<AppState>,
) -> Result<Json<Vec<crate::calendar::Calendar>>, ApiError> {
    calendar_db(&state, |c| Ok(crate::calendar::calendars(c)?))
        .await
        .map(Json)
}

/// The app's own name for what it makes: sent again with the same one, as
/// when the first answer got lost, nothing is made twice.
#[derive(Deserialize)]
struct KeyQuery {
    #[serde(default)]
    key: Option<String>,
}

fn cal_query<T>(
    q: Result<axum::extract::Query<T>, axum::extract::rejection::QueryRejection>,
) -> Result<T, ApiError> {
    q.map(|axum::extract::Query(q)| q)
        .map_err(|e| ApiError::InvalidCalendar(e.body_text()))
}

fn cal_day(s: &str) -> Result<chrono::NaiveDate, ApiError> {
    crate::calendar::parse_day(s)
        .ok_or_else(|| ApiError::InvalidCalendar(format!("{s:?}: YYYY-MM-DD")))
}

async fn cal_create(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<KeyQuery>, axum::extract::rejection::QueryRejection>,
    body: Result<Json<crate::calendar::NewCalendar>, JsonRejection>,
) -> Result<Json<crate::calendar::Calendar>, ApiError> {
    let (key, n) = (cal_query(q)?.key, cal_body(body)?);
    let now = chrono::Utc::now().timestamp_millis();
    calendar_db(&state, move |c| {
        Ok(crate::calendar::create_calendar_once(
            c,
            n,
            key.as_deref(),
            now,
        )?)
    })
    .await
    .map(Json)
}

/// A calendar's name, colour, or whether it's shown.
async fn cal_change(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<crate::calendar::CalendarPatch>, JsonRejection>,
) -> Result<Json<crate::calendar::Calendar>, ApiError> {
    let (id, p) = (cal_id(id)?, cal_body(body)?);
    let now = chrono::Utc::now().timestamp_millis();
    calendar_db(&state, move |c| {
        Ok(crate::calendar::change_calendar(c, id, p, now)?)
    })
    .await
    .map(Json)
}

/// Removes a calendar and its events. 204 when done.
async fn cal_delete(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = cal_id(id)?;
    calendar_db(&state, move |c| {
        Ok(crate::calendar::delete_calendar(c, id)?)
    })
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct MergeBody {
    /// The calendar its events go to: one of Nuo's own.
    into: i64,
}

/// Moves a calendar's events into another and removes it. The one they went to.
async fn cal_merge(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<MergeBody>, JsonRejection>,
) -> Result<Json<crate::calendar::Calendar>, ApiError> {
    let (id, b) = (cal_id(id)?, cal_body(body)?);
    let now = chrono::Utc::now().timestamp_millis();
    calendar_db(&state, move |c| {
        Ok(crate::calendar::merge_calendar(c, id, b.into, now)?)
    })
    .await
    .map(Json)
}

/// A calendar and what fetching or importing into it did.
#[derive(Serialize)]
struct CalStored {
    calendar: crate::calendar::Calendar,
    stored: crate::calendar::links::Stored,
}

fn links(state: &AppState) -> Result<Arc<crate::calendar::links::Links>, ApiError> {
    state
        .links
        .clone()
        .ok_or_else(|| ApiError::InvalidCalendar("the server can't fetch calendar links".into()))
}

async fn refresh_link(state: &AppState, id: i64) -> Result<CalStored, ApiError> {
    use crate::calendar::links::RefreshError;
    match links(state)?.refresh(&state.vaults, id).await {
        Ok((calendar, stored)) => Ok(CalStored { calendar, stored }),
        Err(RefreshError::Locked) => Err(ApiError::Vault(VaultError::Locked)),
        Err(RefreshError::Calendar(e)) => Err(e.into()),
        Err(RefreshError::Vault(e)) => Err(e.into()),
    }
}

/// Fetch a link's calendar now.
async fn cal_refresh(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<Json<CalStored>, ApiError> {
    let id = cal_id(id)?;
    let cal = calendar_db(&state, move |c| Ok(crate::calendar::calendar(c, id)?)).await?;
    if !cal.read_only {
        return Err(ApiError::InvalidCalendar(
            "only a link's calendar is refreshed".into(),
        ));
    }
    refresh_link(&state, id).await.map(Json)
}

/// The countries whose public holidays can be added, as links to `holidays:<code>`.
async fn cal_holidays() -> Json<Vec<crate::calendar::holidays::Country>> {
    Json(crate::calendar::holidays::Table::current().countries())
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SubscribeBody {
    url: String,
    /// Left out or empty: the calendar's own name.
    #[serde(default)]
    name: Option<String>,
    tint: String,
}

/// Adds a calendar link and fetches it. If the first fetch fails, the
/// calendar isn't kept, and the answer says why. A country's holidays added
/// again are the calendar there already is.
async fn cal_subscribe(
    State(state): State<AppState>,
    body: Result<Json<SubscribeBody>, JsonRejection>,
) -> Result<Json<CalStored>, ApiError> {
    let b = cal_body(body)?;
    links(&state)?;
    let url = crate::calendar::links::fetchable(&b.url)?;
    let name = b
        .name
        .map(|n| n.trim().to_string())
        .filter(|n| !n.is_empty());
    let now = chrono::Utc::now().timestamp_millis();
    let (cal, new) = calendar_db(&state, move |c| {
        if let Some(there) = crate::calendar::holiday_calendar(c, &url)? {
            return Ok((there, false));
        }
        let n = name
            .as_deref()
            .unwrap_or(crate::calendar::links::PLACEHOLDER);
        Ok((
            crate::calendar::create_link(c, n, &b.tint, &url, now)?,
            true,
        ))
    })
    .await?;
    let id = cal.id;
    match refresh_link(&state, id).await {
        Ok(done) => Ok(Json(done)),
        Err(e) if !new => Err(e),
        Err(e) => {
            calendar_db(&state, move |c| {
                Ok(crate::calendar::delete_calendar(c, id)?)
            })
            .await
            .ok();
            Err(e)
        }
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ImportBody {
    /// The .ics file's text.
    text: String,
    /// One of Nuo's own calendars to add the events to; left out, a new one.
    #[serde(default)]
    calendar: Option<i64>,
    /// A new calendar's name and colour.
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    tint: Option<String>,
}

/// An .ics file's events, copied into one of Nuo's own calendars, or a new one.
async fn cal_import(
    State(state): State<AppState>,
    body: Result<Json<ImportBody>, JsonRejection>,
) -> Result<Json<CalStored>, ApiError> {
    let b = cal_body(body)?;
    let home = home_zone(&state).await?;
    let now = chrono::Utc::now().timestamp_millis();
    // Read before the vault is taken, so a slow file doesn't hold it, and one
    // that isn't a calendar leaves no empty one behind.
    let text = b.text;
    let parsed = tokio::task::spawn_blocking(move || crate::calendar::ics::parse(&text, home))
        .await
        .map_err(|_| ApiError::Internal)?
        .map_err(|e| ApiError::InvalidCalendar(e.to_string()))?;
    calendar_db(&state, move |c| {
        let (id, made) = match b.calendar {
            Some(id) => (crate::calendar::merged_into(c, id)?, false),
            None => {
                let name = b
                    .name
                    .filter(|n| !n.trim().is_empty())
                    .or(parsed.name.clone())
                    .unwrap_or_else(|| "Imported".into());
                let name: String = name.chars().take(crate::calendar::MAX_NAME_CHARS).collect();
                let n = crate::calendar::NewCalendar {
                    name,
                    tint: b.tint.unwrap_or_else(|| "sky".into()),
                };
                (crate::calendar::create_calendar(c, n, now)?.id, true)
            }
        };
        let stored = match crate::calendar::links::import(c, id, parsed, now) {
            Ok(s) => s,
            Err(e) => {
                if made {
                    crate::calendar::delete_calendar(c, id).ok();
                }
                return Err(e.into());
            }
        };
        let calendar = crate::calendar::calendar(c, id)?;
        Ok(CalStored { calendar, stored })
    })
    .await
    .map(Json)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RangeQuery {
    from: String,
    to: String,
    /// Calendar ids, comma-separated; left out, every one.
    #[serde(default)]
    calendars: Option<String>,
}

#[derive(Serialize)]
struct CalEvents {
    events: Vec<crate::calendar::Occurrence>,
    time_zone: &'static str,
}

/// Every occurrence between two days (inclusive, in the user's time zone),
/// repeats expanded, each in its own time zone.
async fn cal_events(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<RangeQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<Json<CalEvents>, ApiError> {
    let q = cal_query(q)?;
    let (from, to) = (cal_day(&q.from)?, cal_day(&q.to)?);
    let only: Vec<i64> = match q.calendars.as_deref().filter(|s| !s.is_empty()) {
        Some(s) => s
            .split(',')
            .map(|i| i.trim().parse())
            .collect::<Result<_, _>>()
            .map_err(|_| ApiError::InvalidCalendar("calendars: ids, comma-separated".into()))?,
        None => vec![],
    };
    let home = home_zone(&state).await?;
    let events = calendar_db(&state, move |c| {
        Ok(crate::calendar::occurrences(c, from, to, home, &only)?)
    })
    .await?;
    Ok(Json(CalEvents {
        events,
        time_zone: home.name(),
    }))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct CopyQuery {
    from: String,
    to: String,
    /// The `version` the phone has.
    #[serde(default)]
    have: Option<String>,
}

/// The calendars, and the events themselves between two days, for the phone
/// to keep and work from without the server. The events are null when they
/// are still the ones it has.
async fn cal_copy(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<CopyQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<Json<serde_json::Value>, ApiError> {
    use sha2::{Digest, Sha256};
    let q = cal_query(q)?;
    let (from, to) = (cal_day(&q.from)?, cal_day(&q.to)?);
    let (calendars, events) = calendar_db(&state, move |c| {
        // Read together, so no event is in a calendar the phone doesn't get.
        let tx = c.unchecked_transaction().map_err(ApiError::from)?;
        Ok((
            crate::calendar::calendars(&tx)?,
            crate::calendar::copy(&tx, from, to)?,
        ))
    })
    .await?;
    let text = serde_json::to_vec(&events).expect("serializable");
    let version = hex::encode(&Sha256::digest(&text)[..16]);
    let same = q.have.as_deref() == Some(version.as_str());
    Ok(Json(json!({
        "version": version,
        "calendars": calendars,
        "events": if same { None } else { Some(events) },
    })))
}

async fn cal_event_create(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<KeyQuery>, axum::extract::rejection::QueryRejection>,
    body: Result<Json<crate::calendar::EventInput>, JsonRejection>,
) -> Result<Json<crate::calendar::Event>, ApiError> {
    let (key, i) = (cal_query(q)?.key, cal_body(body)?);
    let now = chrono::Utc::now().timestamp_millis();
    calendar_db(&state, move |c| {
        Ok(crate::calendar::create_event_once(
            c,
            i,
            key.as_deref(),
            now,
        )?)
    })
    .await
    .map(Json)
}

fn event_id(id: Result<Path<i64>, PathRejection>) -> Result<i64, ApiError> {
    id.map(|Path(id)| id)
        .map_err(|_| ApiError::CalendarNotFound)
}

/// Changes an event, every occurrence of it: a field left out stays as it is.
async fn cal_event_change(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<crate::calendar::EventPatch>, JsonRejection>,
) -> Result<Json<crate::calendar::Event>, ApiError> {
    let (id, p) = (event_id(id)?, cal_body(body)?);
    let now = chrono::Utc::now().timestamp_millis();
    calendar_db(&state, move |c| {
        Ok(crate::calendar::change_event(c, id, p, now)?)
    })
    .await
    .map(Json)
}

async fn cal_event_delete(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    let id = event_id(id)?;
    let now = chrono::Utc::now().timestamp_millis();
    calendar_db(&state, move |c| {
        Ok(crate::calendar::delete_event(c, id, now)?)
    })
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

/// Undo what an approved calendar proposal did. 204 when done.
async fn cal_revert(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<StatusCode, ApiError> {
    use crate::calendar::changes::{self as cal, RevertError};
    let id = id
        .map(|Path(id)| id)
        .map_err(|_| ApiError::RecordNotFound)?;
    let now = chrono::Utc::now().timestamp_millis();
    let (reverted, proposal) = calendar_db(&state, move |c| {
        let reverted = cal::revert(c, id, now).map(|_| ()).map_err(|e| match e {
            RevertError::NotFound => ApiError::RecordNotFound,
            RevertError::AlreadyReverted => ApiError::AlreadyReverted,
            RevertError::Conflict(why) => ApiError::RevertConflict(why),
            RevertError::Db(e) => e.into(),
        });
        let proposal = match &reverted {
            Ok(()) | Err(ApiError::AlreadyReverted) => cal::proposal_of_record(c, id)?,
            Err(_) => None,
        };
        Ok((reverted, proposal))
    })
    .await?;
    if let Some((proposal, chat_id, summary)) = proposal {
        chat_db(&state, move |c| {
            proposals::mark_reverted(c, proposal, chat_id, &summary, id, now)
        })
        .await?;
    }
    reverted.map(|()| StatusCode::NO_CONTENT)
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields)]
struct MemoryListQuery {
    #[serde(default)]
    deleted: bool,
}

/// Live memories, oldest first; with `?deleted=true`, the deleted ones.
async fn list_memories(
    State(state): State<AppState>,
    axum::extract::Query(q): axum::extract::Query<MemoryListQuery>,
) -> Result<Json<Vec<Memory>>, ApiError> {
    Ok(Json(
        chat_db(&state, move |c| {
            if q.deleted {
                memory::deleted(c)
            } else {
                memory::list(c)
            }
        })
        .await?,
    ))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct MemoryBody {
    #[serde(default)]
    text: Option<String>,
    #[serde(default)]
    summary: Option<String>,
    #[serde(default)]
    pinned: Option<bool>,
    /// Whether the chats started on a computer have it.
    #[serde(default)]
    computers: Option<bool>,
}

impl From<MemoryBody> for memory::Edit {
    fn from(b: MemoryBody) -> Self {
        Self {
            text: b.text,
            summary: b.summary,
            pinned: b.pinned,
            computers: b.computers,
        }
    }
}

fn memory_body(body: Result<Json<MemoryBody>, JsonRejection>) -> Result<MemoryBody, ApiError> {
    body.map(|Json(b)| b)
        .map_err(|e| ApiError::InvalidMemory(e.body_text()))
}

fn memory_id(id: Result<Path<i64>, PathRejection>) -> Result<i64, ApiError> {
    id.map(|Path(id)| id).map_err(|_| ApiError::MemoryNotFound)
}

impl From<MemoryError> for ApiError {
    fn from(e: MemoryError) -> Self {
        match e {
            MemoryError::Invalid(why) => ApiError::InvalidMemory(why),
            MemoryError::NotFound => ApiError::MemoryNotFound,
            MemoryError::Db(e) => e.into(),
        }
    }
}

/// A year of rows comes in a few batches of up to `health::MAX_ROWS`; a night with its stages is the biggest.
const HEALTH_BODY_LIMIT: usize = 16 * 1024 * 1024;

impl From<HealthError> for ApiError {
    fn from(e: HealthError) -> Self {
        match e {
            HealthError::Invalid(why) => ApiError::InvalidHealth(why),
            HealthError::Db(e) => e.into(),
        }
    }
}

/// Rows the phone read from Health Connect, written to the health vault.
async fn upload_health(
    State(state): State<AppState>,
    body: Result<Json<health::Upload>, JsonRejection>,
) -> Result<Json<health::Stored>, ApiError> {
    let Json(upload) = body.map_err(|e| ApiError::InvalidHealth(e.body_text()))?;
    let now = chrono::Utc::now().timestamp_millis();
    vault_db(&state, Domain::Health, move |c| {
        Ok(health::store(c, upload, now)?)
    })
    .await
    .map(Json)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct BackupQuery {
    from: String,
    to: String,
}

/// What the health vault holds between two days, by kind: each key and its digest.
async fn health_backup(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<BackupQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<Json<health::Backup>, ApiError> {
    let axum::extract::Query(q) = q.map_err(|e| ApiError::InvalidHealth(e.body_text()))?;
    let (from, to) = (health::parse_date(&q.from)?, health::parse_date(&q.to)?);
    vault_db(&state, Domain::Health, move |c| {
        Ok(health::backup(c, from, to)?)
    })
    .await
    .map(Json)
}

/// Rows the phone found gone from Health Connect, in a stretch it just read in full.
async fn forget_health(
    State(state): State<AppState>,
    body: Result<Json<health::Forget>, JsonRejection>,
) -> Result<Json<health::Forgotten>, ApiError> {
    let Json(f) = body.map_err(|e| ApiError::InvalidHealth(e.body_text()))?;
    vault_db(&state, Domain::Health, move |c| Ok(health::forget(c, f)?))
        .await
        .map(Json)
}

/// The rows the health vault holds between two days, data and all: the phone rebuilds its year from these.
async fn health_rows(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<BackupQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<Json<health::Rows>, ApiError> {
    let axum::extract::Query(q) = q.map_err(|e| ApiError::InvalidHealth(e.body_text()))?;
    let (from, to) = (health::parse_date(&q.from)?, health::parse_date(&q.to)?);
    vault_db(&state, Domain::Health, move |c| {
        Ok(health::rows(c, from, to)?)
    })
    .await
    .map(Json)
}

async fn memory_db<R: Send + 'static>(
    state: &AppState,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, MemoryError> + Send + 'static,
) -> Result<R, ApiError> {
    vault_db(state, Domain::Chat, move |c| Ok(f(c)?)).await
}

async fn create_memory(
    State(state): State<AppState>,
    body: Result<Json<MemoryBody>, JsonRejection>,
) -> Result<(StatusCode, Json<Memory>), ApiError> {
    let edit = memory_body(body)?.into();
    let now = chrono::Utc::now().timestamp_millis();
    let (m, _) = memory_db(&state, move |c| {
        memory::write(c, None, edit, memory::By::user(), now)
    })
    .await?;
    Ok((StatusCode::CREATED, Json(m)))
}

#[derive(Serialize)]
struct MemoryWithVersions {
    #[serde(flatten)]
    memory: Memory,
    /// Every state it has been in, oldest first, with who made each change.
    versions: Vec<memory::Version>,
}

/// A memory (deleted or not) and its versions.
async fn get_memory(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<Json<MemoryWithVersions>, ApiError> {
    let id = memory_id(id)?;
    memory_db(&state, move |c| {
        let memory = memory::get(c, id)?.ok_or(MemoryError::NotFound)?;
        Ok(MemoryWithVersions {
            memory,
            versions: memory::versions(c, id)?,
        })
    })
    .await
    .map(Json)
}

async fn edit_memory(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<MemoryBody>, JsonRejection>,
) -> Result<Json<Memory>, ApiError> {
    let id = memory_id(id)?;
    let edit = memory_body(body)?.into();
    let now = chrono::Utc::now().timestamp_millis();
    let (m, _) = memory_db(&state, move |c| {
        memory::write(c, Some(id), edit, memory::By::user(), now)
    })
    .await?;
    Ok(Json(m))
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields)]
struct DeleteMemoryQuery {
    #[serde(default)]
    forever: bool,
}

/// Delete a memory (restorable), or with `?forever=true` remove it and its
/// versions for good. 204.
async fn delete_memory(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    axum::extract::Query(q): axum::extract::Query<DeleteMemoryQuery>,
) -> Result<StatusCode, ApiError> {
    let id = memory_id(id)?;
    let now = chrono::Utc::now().timestamp_millis();
    memory_db(&state, move |c| {
        if q.forever {
            if memory::purge(c, id)? {
                Ok(())
            } else {
                Err(MemoryError::NotFound)
            }
        } else {
            memory::delete(c, id, memory::By::user(), now).map(|_| ())
        }
    })
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RestoreBody {
    version_id: i64,
}

/// Put a memory back as one of its versions left it.
async fn restore_memory(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<RestoreBody>, JsonRejection>,
) -> Result<Json<Memory>, ApiError> {
    let id = memory_id(id)?;
    let RestoreBody { version_id } = body
        .map(|Json(b)| b)
        .map_err(|e| ApiError::InvalidMemory(e.body_text()))?;
    let now = chrono::Utc::now().timestamp_millis();
    memory_db(&state, move |c| memory::restore(c, id, version_id, now))
        .await
        .map(Json)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ChangesQuery {
    #[serde(default = "default_changes")]
    limit: u32,
}

fn default_changes() -> u32 {
    50
}

/// The latest changes to any memory, newest first (`?limit=`, up to 500).
async fn memory_changes(
    State(state): State<AppState>,
    axum::extract::Query(q): axum::extract::Query<ChangesQuery>,
) -> Result<Json<Vec<memory::Change>>, ApiError> {
    let limit = q.limit.clamp(1, 500);
    Ok(Json(
        chat_db(&state, move |c| memory::recent_changes(c, limit)).await?,
    ))
}

#[derive(Debug)]
pub enum ApiError {
    Unauthorized,
    /// A computer asked for something only the phone gets.
    PhoneOnly,
    /// The phone removed this computer, which deletes what it keeps.
    ComputerRemoved,
    /// The code to pair a computer is wrong, used or has run out.
    WrongCode,
    /// A computer that can't be paired: why.
    InvalidComputer(String),
    ComputerNotFound,
    BadRequest,
    Vault(VaultError),
    AgentUnavailable,
    Agent(AgentError),
    ConversationNotFound,
    ConversationBusy,
    /// The main chat can't be deleted.
    MainConversation,
    FileNotFound,
    CheckNotFound,
    TaskNotFound,
    InvalidTask(String),
    GoalNotFound,
    ProposalNotFound,
    /// The proposal was already decided: its status.
    ProposalDecided(String),
    /// Approved, but couldn't be applied: why.
    ProposalStale(String),
    RecordNotFound,
    AlreadyReverted,
    NotRevertable,
    RevertConflict(String),
    MemoryNotFound,
    InvalidMemory(String),
    SkillNotFound,
    InvalidSkill(String),
    InvalidGoal(String),
    HoldingNotFound,
    InvalidHolding(String),
    HoldingConflict(String),
    InvalidSettings(String),
    InvalidKdf(String),
    /// A health upload or query that doesn't make sense: why.
    InvalidHealth(String),
    /// A push registration that isn't one: why.
    InvalidDevice(String),
    /// A conversation search that can't be run: why.
    InvalidSearch(String),
    /// A file sent with a chat message that can't be taken: why.
    InvalidAttachment(String),
    /// No transcription model is chosen, so dictation is off.
    TranscriptionUnavailable,
    /// A recording that can't be taken: why.
    InvalidAudio(String),
    /// The transcription model failed.
    Transcription(GatewayError),
    /// The server doesn't fetch exchange rates (turned off in its config).
    FxUnavailable,
    /// Fetching exchange rates failed: why.
    FxFailed(String),
    /// Seconds until the next attempt.
    TooManyAttempts(u64),
    /// No such calendar or event.
    CalendarNotFound,
    /// A calendar or event change that doesn't make sense: why.
    InvalidCalendar(String),
    /// A link's calendar, whose events change where they come from.
    CalendarReadOnly(String),
    /// No such note.
    NoteNotFound,
    /// A note that doesn't make sense: why.
    InvalidNote(String),
    /// No such doc.
    DocumentNotFound,
    /// A doc that doesn't make sense: why.
    InvalidDocument(String),
    /// A doc shows a file that was never sent: its hash.
    DocumentFileMissing(String),
    /// No tracking number, or not a sound one: why.
    InvalidParcel(String),
    /// The tracking service is off or can't be reached.
    ParcelsAway,
    Internal,
}

impl From<rusqlite::Error> for ApiError {
    fn from(e: rusqlite::Error) -> Self {
        ApiError::Vault(VaultError::Db(e))
    }
}

impl From<GoalError> for ApiError {
    fn from(e: GoalError) -> Self {
        match e {
            GoalError::Invalid(what) => ApiError::InvalidGoal(what),
            GoalError::Db(e) => e.into(),
        }
    }
}

impl From<HoldingError> for ApiError {
    fn from(e: HoldingError) -> Self {
        match e {
            HoldingError::Invalid(what) => ApiError::InvalidHolding(what),
            HoldingError::Conflict(what) => ApiError::HoldingConflict(what),
            HoldingError::NotFound => ApiError::HoldingNotFound,
            HoldingError::Db(e) => e.into(),
        }
    }
}

impl From<AgentError> for ApiError {
    fn from(e: AgentError) -> Self {
        ApiError::Agent(e)
    }
}

impl From<VaultError> for ApiError {
    fn from(e: VaultError) -> Self {
        ApiError::Vault(e)
    }
}

fn vault_error(e: &VaultError) -> (StatusCode, &'static str) {
    match e {
        VaultError::NotFound => (StatusCode::NOT_FOUND, "vault_not_found"),
        VaultError::AlreadyExists => (StatusCode::CONFLICT, "vault_exists"),
        VaultError::WrongKey => (StatusCode::FORBIDDEN, "wrong_passphrase"),
        VaultError::NotInitialized => (StatusCode::CONFLICT, "not_initialized"),
        VaultError::AlreadyInitialized => (StatusCode::CONFLICT, "already_initialized"),
        VaultError::IncompleteSetup => (StatusCode::CONFLICT, "incomplete_setup"),
        VaultError::TooNew { .. } => {
            tracing::error!(error = %e, "vault too new");
            (StatusCode::CONFLICT, "vault_too_new")
        }
        VaultError::BadKey => (StatusCode::BAD_REQUEST, "bad_key"),
        VaultError::Locked => (StatusCode::LOCKED, "locked"),
        VaultError::Db(_)
        | VaultError::Io(_)
        | VaultError::Kdf(_)
        | VaultError::OtherVersion { .. } => {
            tracing::error!(error = %e, "vault error");
            (StatusCode::INTERNAL_SERVER_ERROR, "internal")
        }
    }
}

impl ApiError {
    /// Status, code and detail, as the error is sent: in a response, or as
    /// the last line of a streamed turn.
    fn parts(&self) -> (StatusCode, &'static str, Option<String>) {
        let mut detail = None;
        let (status, code) = match &self {
            ApiError::Unauthorized => (StatusCode::UNAUTHORIZED, "unauthorized"),
            ApiError::BadRequest => (StatusCode::BAD_REQUEST, "bad_request"),
            ApiError::Vault(e) => vault_error(e),
            ApiError::AgentUnavailable => (StatusCode::SERVICE_UNAVAILABLE, "agent_unavailable"),
            ApiError::ConversationNotFound => (StatusCode::NOT_FOUND, "conversation_not_found"),
            ApiError::ConversationBusy => (StatusCode::CONFLICT, "conversation_busy"),
            ApiError::MainConversation => (StatusCode::CONFLICT, "main_conversation"),
            ApiError::FileNotFound => (StatusCode::NOT_FOUND, "file_not_found"),
            ApiError::CheckNotFound => (StatusCode::NOT_FOUND, "check_not_found"),
            ApiError::TaskNotFound => (StatusCode::NOT_FOUND, "task_not_found"),
            ApiError::InvalidTask(what) => {
                detail = Some(what.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_task")
            }
            ApiError::GoalNotFound => (StatusCode::NOT_FOUND, "goal_not_found"),
            ApiError::ProposalNotFound => (StatusCode::NOT_FOUND, "proposal_not_found"),
            ApiError::ProposalDecided(status) => {
                detail = Some(status.clone());
                (StatusCode::CONFLICT, "proposal_decided")
            }
            ApiError::ProposalStale(why) => {
                detail = Some(why.clone());
                (StatusCode::CONFLICT, "proposal_stale")
            }
            ApiError::RecordNotFound => (StatusCode::NOT_FOUND, "record_not_found"),
            ApiError::MemoryNotFound => (StatusCode::NOT_FOUND, "memory_not_found"),
            ApiError::SkillNotFound => (StatusCode::NOT_FOUND, "skill_not_found"),
            ApiError::InvalidSkill(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_skill")
            }
            ApiError::InvalidMemory(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_memory")
            }
            ApiError::InvalidHealth(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_health")
            }
            ApiError::InvalidDevice(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_device")
            }
            ApiError::CalendarNotFound => (StatusCode::NOT_FOUND, "calendar_not_found"),
            ApiError::NoteNotFound => (StatusCode::NOT_FOUND, "note_not_found"),
            ApiError::DocumentNotFound => (StatusCode::NOT_FOUND, "document_not_found"),
            ApiError::InvalidDocument(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_document")
            }
            ApiError::DocumentFileMissing(hash) => {
                detail = Some(hash.clone());
                (StatusCode::CONFLICT, "document_file_missing")
            }
            ApiError::PhoneOnly => (StatusCode::FORBIDDEN, "phone_only"),
            ApiError::ComputerRemoved => (StatusCode::UNAUTHORIZED, "computer_removed"),
            ApiError::WrongCode => (StatusCode::FORBIDDEN, "wrong_code"),
            ApiError::InvalidComputer(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_computer")
            }
            ApiError::ComputerNotFound => (StatusCode::NOT_FOUND, "computer_not_found"),
            ApiError::InvalidNote(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_note")
            }
            ApiError::InvalidParcel(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_parcel")
            }
            ApiError::ParcelsAway => {
                detail = Some(crate::parcels::AWAY.into());
                (StatusCode::SERVICE_UNAVAILABLE, "parcels_away")
            }
            ApiError::InvalidCalendar(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_calendar")
            }
            ApiError::CalendarReadOnly(why) => {
                detail = Some(why.clone());
                (StatusCode::CONFLICT, "calendar_read_only")
            }
            ApiError::InvalidSearch(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_search")
            }
            ApiError::InvalidAttachment(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_attachment")
            }
            ApiError::TranscriptionUnavailable => {
                (StatusCode::CONFLICT, "transcription_unavailable")
            }
            ApiError::InvalidAudio(why) => {
                detail = Some(why.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_audio")
            }
            ApiError::Transcription(e) => {
                tracing::warn!(error = %e, "transcription failed");
                detail = Some(match e {
                    GatewayError::Upstream {
                        status, message, ..
                    } => format!("{status}: {message}"),
                    other => other.to_string(),
                });
                (StatusCode::BAD_GATEWAY, "transcription_error")
            }
            ApiError::AlreadyReverted => (StatusCode::CONFLICT, "already_reverted"),
            ApiError::NotRevertable => (StatusCode::UNPROCESSABLE_ENTITY, "not_revertable"),
            ApiError::RevertConflict(why) => {
                detail = Some(why.clone());
                (StatusCode::CONFLICT, "revert_conflict")
            }
            ApiError::HoldingNotFound => (StatusCode::NOT_FOUND, "holding_not_found"),
            ApiError::InvalidHolding(what) => {
                detail = Some(what.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_holding")
            }
            ApiError::HoldingConflict(what) => {
                detail = Some(what.clone());
                (StatusCode::CONFLICT, "holding_conflict")
            }
            ApiError::InvalidKdf(what) => {
                detail = Some(what.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_kdf")
            }
            ApiError::TooManyAttempts(secs) => {
                detail = Some(format!("try again in {secs} s"));
                (StatusCode::TOO_MANY_REQUESTS, "too_many_attempts")
            }
            ApiError::InvalidSettings(what) => {
                detail = Some(what.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_settings")
            }
            ApiError::InvalidGoal(what) => {
                detail = Some(what.clone());
                (StatusCode::UNPROCESSABLE_ENTITY, "invalid_goal")
            }
            ApiError::Agent(AgentError::BadHistory(what)) => {
                detail = Some((*what).to_string());
                (StatusCode::BAD_REQUEST, "bad_history")
            }
            ApiError::Agent(AgentError::Model(e)) => {
                tracing::warn!(error = %e, "agent turn failed");
                detail = Some(match e {
                    GatewayError::Upstream {
                        status, message, ..
                    } => format!("{status}: {message}"),
                    other => other.to_string(),
                });
                (StatusCode::BAD_GATEWAY, "llm_error")
            }
            ApiError::FxUnavailable => (StatusCode::SERVICE_UNAVAILABLE, "fx_unavailable"),
            ApiError::FxFailed(why) => {
                detail = Some(why.clone());
                (StatusCode::BAD_GATEWAY, "fx_failed")
            }
            ApiError::Internal => (StatusCode::INTERNAL_SERVER_ERROR, "internal"),
        };
        (status, code, detail)
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        let (status, code, detail) = self.parts();
        let body = match detail {
            Some(d) => json!({ "error": code, "detail": d }),
            None => json!({ "error": code }),
        };
        (status, Json(body)).into_response()
    }
}

// The user's skills (`user_skills`): the model writes them; the user can see,
// edit, revert and delete every one, as with memories.

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SkillListQuery {
    #[serde(default)]
    deleted: bool,
}

/// Live skills, oldest first; with `?deleted=true`, the deleted ones.
async fn list_skills(
    State(state): State<AppState>,
    q: Result<axum::extract::Query<SkillListQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<Json<Vec<UserSkill>>, ApiError> {
    let axum::extract::Query(q) = q.map_err(|e| ApiError::InvalidSkill(e.body_text()))?;
    Ok(Json(
        chat_db(&state, move |c| {
            if q.deleted {
                user_skills::deleted(c)
            } else {
                user_skills::list(c)
            }
        })
        .await?,
    ))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SkillBody {
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    description: Option<String>,
    #[serde(default)]
    instructions: Option<String>,
    /// Whether the chats started on a computer have it.
    #[serde(default)]
    computers: Option<bool>,
}

fn skill_body(body: Result<Json<SkillBody>, JsonRejection>) -> Result<user_skills::Edit, ApiError> {
    let Json(b) = body.map_err(|e| ApiError::InvalidSkill(e.body_text()))?;
    Ok(user_skills::Edit {
        name: b.name,
        description: b.description,
        instructions: b.instructions,
        computers: b.computers,
    })
}

fn skill_id(id: Result<Path<i64>, PathRejection>) -> Result<i64, ApiError> {
    id.map(|Path(id)| id).map_err(|_| ApiError::SkillNotFound)
}

impl From<SkillError> for ApiError {
    fn from(e: SkillError) -> Self {
        match e {
            SkillError::Invalid(why) => ApiError::InvalidSkill(why),
            SkillError::NotFound => ApiError::SkillNotFound,
            SkillError::Db(e) => e.into(),
        }
    }
}

async fn skill_db<R: Send + 'static>(
    state: &AppState,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, SkillError> + Send + 'static,
) -> Result<R, ApiError> {
    vault_db(state, Domain::Chat, move |c| Ok(f(c)?)).await
}

async fn create_skill(
    State(state): State<AppState>,
    body: Result<Json<SkillBody>, JsonRejection>,
) -> Result<(StatusCode, Json<UserSkill>), ApiError> {
    let edit = skill_body(body)?;
    let now = chrono::Utc::now().timestamp_millis();
    let (s, _) = skill_db(&state, move |c| {
        user_skills::write(
            c,
            None,
            edit,
            &crate::agent::skill_tools::reserved(),
            memory::By::user(),
            now,
        )
    })
    .await?;
    Ok((StatusCode::CREATED, Json(s)))
}

#[derive(Serialize)]
struct SkillWithVersions {
    #[serde(flatten)]
    skill: UserSkill,
    /// Every state it has been in, oldest first, with who made each change.
    versions: Vec<user_skills::Version>,
}

/// A skill (deleted or not) and its versions.
async fn get_skill(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
) -> Result<Json<SkillWithVersions>, ApiError> {
    let id = skill_id(id)?;
    skill_db(&state, move |c| {
        let skill = user_skills::get(c, id)?.ok_or(SkillError::NotFound)?;
        Ok(SkillWithVersions {
            skill,
            versions: user_skills::versions(c, id)?,
        })
    })
    .await
    .map(Json)
}

async fn edit_skill(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<SkillBody>, JsonRejection>,
) -> Result<Json<UserSkill>, ApiError> {
    let id = skill_id(id)?;
    let edit = skill_body(body)?;
    let now = chrono::Utc::now().timestamp_millis();
    let (s, _) = skill_db(&state, move |c| {
        user_skills::write(
            c,
            Some(id),
            edit,
            &crate::agent::skill_tools::reserved(),
            memory::By::user(),
            now,
        )
    })
    .await?;
    Ok(Json(s))
}

/// Delete a skill (restorable), or with `?forever=true` remove it and its
/// versions for good. 204.
async fn delete_skill(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    q: Result<axum::extract::Query<DeleteMemoryQuery>, axum::extract::rejection::QueryRejection>,
) -> Result<StatusCode, ApiError> {
    let id = skill_id(id)?;
    let axum::extract::Query(q) = q.map_err(|e| ApiError::InvalidSkill(e.body_text()))?;
    let now = chrono::Utc::now().timestamp_millis();
    skill_db(&state, move |c| {
        if q.forever {
            if user_skills::purge(c, id)? {
                Ok(())
            } else {
                Err(SkillError::NotFound)
            }
        } else {
            user_skills::delete(c, id, memory::By::user(), now).map(|_| ())
        }
    })
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

/// Put a skill back as one of its versions left it.
async fn restore_skill(
    State(state): State<AppState>,
    id: Result<Path<i64>, PathRejection>,
    body: Result<Json<RestoreBody>, JsonRejection>,
) -> Result<Json<UserSkill>, ApiError> {
    let id = skill_id(id)?;
    let RestoreBody { version_id } = body
        .map(|Json(b)| b)
        .map_err(|e| ApiError::InvalidSkill(e.body_text()))?;
    let now = chrono::Utc::now().timestamp_millis();
    skill_db(&state, move |c| {
        user_skills::restore(
            c,
            id,
            version_id,
            &crate::agent::skill_tools::reserved(),
            now,
        )
    })
    .await
    .map(Json)
}
