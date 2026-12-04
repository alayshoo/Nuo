//! HTTP API. Everything except `/healthz` needs the paired device's token.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Path, Request, State},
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
    vault::{Domain, VaultError, VaultState, Vaults},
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
        .route("/v1/vaults/{domain}/unlock", post(unlock))
        .route("/v1/vaults/{domain}/lock", post(lock))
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

#[derive(Deserialize)]
struct UnlockBody {
    /// The domain's 32-byte vault key, base64.
    key: SecretString,
    /// Create the vault if it does not exist. Must be set explicitly so a
    /// typo in a domain or a missing file never silently starts a new vault.
    #[serde(default)]
    create: bool,
}

async fn unlock(
    State(state): State<AppState>,
    Path(domain): Path<Domain>,
    Json(body): Json<UnlockBody>,
) -> Result<StatusCode, ApiError> {
    let create = body.create;
    let key = Zeroizing::new(
        STANDARD
            .decode(body.key.expose_secret().as_bytes())
            .map_err(|_| ApiError::Vault(VaultError::BadKey))?,
    );
    drop(body); // wipes the base64 copy
    let vaults = state.vaults.clone();
    tokio::task::spawn_blocking(move || vaults.unlock(domain, &key, create))
        .await
        .map_err(|_| ApiError::Internal)??;
    Ok(StatusCode::NO_CONTENT)
}

async fn lock(State(state): State<AppState>, Path(domain): Path<Domain>) -> StatusCode {
    state.vaults.lock(domain);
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
        VaultError::WrongKey => (StatusCode::FORBIDDEN, "wrong_key"),
        VaultError::BadKey => (StatusCode::BAD_REQUEST, "bad_key"),
        VaultError::Locked => (StatusCode::LOCKED, "locked"),
        VaultError::Db(_) | VaultError::Io(_) => {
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
