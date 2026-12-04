//! HTTP API. Everything except `/healthz` needs the paired device's token.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Request, State},
    http::{StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use secrecy::{ExposeSecret, SecretString};
use serde::{Deserialize, Serialize};
use serde_json::json;
use zeroize::Zeroizing;

use crate::{
    auth::DeviceAuth,
    finance::strata::{self, ImportError, ImportSummary},
    gateway::Gateway,
    keys::KdfParams,
    vault::{Domain, KEY_LEN, Secret, VaultError, VaultState, Vaults},
};

#[derive(Clone)]
pub struct AppState {
    pub vaults: Arc<Vaults>,
    pub auth: DeviceAuth,
    pub gateway: Option<Arc<Gateway>>,
}

/// Backups are JSON; even years of transactions stay far below this.
const IMPORT_BODY_LIMIT: usize = 64 * 1024 * 1024;

pub fn router(state: AppState) -> Router {
    let protected = Router::new()
        .route("/v1/status", get(status))
        .route("/v1/kdf", get(kdf))
        .route("/v1/unlock", post(unlock))
        .route("/v1/lock", post(lock))
        .route(
            "/v1/finance/import/strata",
            post(import_strata).layer(DefaultBodyLimit::max(IMPORT_BODY_LIMIT)),
        )
        .route_layer(middleware::from_fn_with_state(
            state.clone(),
            require_device,
        ));

    Router::new()
        .route("/healthz", get(|| async { "ok" }))
        .merge(protected)
        .with_state(state)
}

async fn require_device(State(state): State<AppState>, req: Request, next: Next) -> Response {
    let token = req
        .headers()
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.strip_prefix("Bearer "));
    match token {
        Some(t) if state.auth.verify(t) => next.run(req).await,
        _ => ApiError::Unauthorized.into_response(),
    }
}

#[derive(Serialize)]
struct Status {
    /// False until `nuo-server init` has run.
    initialized: bool,
    vaults: Vec<VaultStatus>,
    gateway_configured: bool,
}

#[derive(Serialize)]
struct VaultStatus {
    domain: Domain,
    state: VaultState,
}

async fn status(State(state): State<AppState>) -> Json<Status> {
    Json(Status {
        initialized: state.vaults.is_initialized(),
        vaults: Domain::ALL
            .into_iter()
            .map(|domain| VaultStatus {
                domain,
                state: state.vaults.state(domain),
            })
            .collect(),
        gateway_configured: state.gateway.is_some(),
    })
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
        (None, Some(k)) => {
            let bytes = Zeroizing::new(
                STANDARD
                    .decode(k.expose_secret().as_bytes())
                    .map_err(|_| ApiError::BadRequest)?,
            );
            let key: [u8; KEY_LEN] = bytes
                .as_slice()
                .try_into()
                .map_err(|_| ApiError::BadRequest)?;
            Owned::MasterKey(Zeroizing::new(key))
        }
        _ => return Err(ApiError::BadRequest),
    };
    let vaults = state.vaults.clone();
    tokio::task::spawn_blocking(move || match &secret {
        Owned::Passphrase(p) => vaults.unlock_all(Secret::Passphrase(p.expose_secret().as_bytes())),
        Owned::MasterKey(k) => vaults.unlock_all(Secret::MasterKey(k)),
    })
    .await
    .map_err(|_| ApiError::Internal)??;
    Ok(StatusCode::NO_CONTENT)
}

/// Lock every vault: keys leave memory until the next unlock.
async fn lock(State(state): State<AppState>) -> StatusCode {
    state.vaults.lock_all();
    StatusCode::NO_CONTENT
}

#[derive(Deserialize)]
struct ImportBody {
    /// The Strata backup file, base64.
    backup: String,
    passphrase: SecretString,
    /// Replace the finance ledger if it already has data.
    #[serde(default)]
    replace: bool,
}

async fn import_strata(
    State(state): State<AppState>,
    Json(body): Json<ImportBody>,
) -> Result<Json<ImportSummary>, ApiError> {
    // Fail fast, before spending a second on key derivation.
    if state.vaults.state(Domain::Finance) != VaultState::Unlocked {
        return Err(ApiError::Vault(VaultError::Locked));
    }
    let file = STANDARD
        .decode(body.backup.as_bytes())
        .map_err(|_| ApiError::Import(ImportError::NotABackup))?;
    let vaults = state.vaults.clone();
    let summary = tokio::task::spawn_blocking(move || {
        vaults.with_conn_try(Domain::Finance, |conn| {
            strata::import(conn, &file, body.passphrase.expose_secret(), body.replace)
        })
    })
    .await
    .map_err(|_| ApiError::Internal)?
    .map_err(ApiError::Import)?;
    tracing::info!(
        products = summary.products,
        transactions = summary.transactions,
        replaced = summary.replaced,
        "imported Strata backup"
    );
    Ok(Json(summary))
}

#[derive(Debug)]
pub enum ApiError {
    Unauthorized,
    BadRequest,
    Vault(VaultError),
    Import(ImportError),
    Internal,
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
        VaultError::BadKey => (StatusCode::BAD_REQUEST, "bad_key"),
        VaultError::Locked => (StatusCode::LOCKED, "locked"),
        VaultError::Db(_) | VaultError::Io(_) | VaultError::Kdf(_) => {
            tracing::error!(error = %e, "vault error");
            (StatusCode::INTERNAL_SERVER_ERROR, "internal")
        }
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        let mut detail = None;
        let (status, code) = match &self {
            ApiError::Unauthorized => (StatusCode::UNAUTHORIZED, "unauthorized"),
            ApiError::BadRequest => (StatusCode::BAD_REQUEST, "bad_request"),
            ApiError::Vault(e) => vault_error(e),
            ApiError::Import(e) => match e {
                ImportError::NotABackup => (StatusCode::BAD_REQUEST, "not_a_strata_backup"),
                ImportError::WrongPassphrase => (StatusCode::FORBIDDEN, "wrong_passphrase"),
                ImportError::UnsupportedVersion(_) => {
                    detail = Some(e.to_string());
                    (
                        StatusCode::UNPROCESSABLE_ENTITY,
                        "unsupported_backup_version",
                    )
                }
                ImportError::Invalid(what) => {
                    // Names the row and field, never values: safe to return, not logged.
                    detail = Some(what.clone());
                    (StatusCode::UNPROCESSABLE_ENTITY, "invalid_backup")
                }
                ImportError::NotEmpty => (StatusCode::CONFLICT, "finance_not_empty"),
                ImportError::Vault(v) => vault_error(v),
            },
            ApiError::Internal => (StatusCode::INTERNAL_SERVER_ERROR, "internal"),
        };
        let body = match detail {
            Some(d) => json!({ "error": code, "detail": d }),
            None => json!({ "error": code }),
        };
        (status, Json(body)).into_response()
    }
}
