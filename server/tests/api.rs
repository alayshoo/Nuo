//! End-to-end tests of the HTTP API against the real router and vaults.

use std::sync::Arc;

use axum::{
    Router,
    body::Body,
    http::{Request, StatusCode, header},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use http_body_util::BodyExt;
use nuo_server::{
    api::{AppState, router},
    auth::DeviceAuth,
    vault::Vaults,
};
use serde_json::{Value, json};
use tower::ServiceExt;

struct Harness {
    _dir: tempfile::TempDir,
    app: Router,
    token: String,
}

fn harness() -> Harness {
    let dir = tempfile::tempdir().unwrap();
    let auth = DeviceAuth::new(dir.path());
    let token = auth.pair().unwrap().to_string();
    let state = AppState {
        vaults: Arc::new(Vaults::new(dir.path())),
        auth,
        gateway: None,
    };
    Harness {
        app: router(state),
        token,
        _dir: dir,
    }
}

impl Harness {
    async fn call(
        &self,
        method: &str,
        uri: &str,
        token: Option<&str>,
        body: Option<Value>,
    ) -> (StatusCode, Value) {
        let mut req = Request::builder().method(method).uri(uri);
        if let Some(t) = token {
            req = req.header(header::AUTHORIZATION, format!("Bearer {t}"));
        }
        let req = match body {
            Some(b) => req
                .header(header::CONTENT_TYPE, "application/json")
                .body(Body::from(b.to_string())),
            None => req.body(Body::empty()),
        }
        .unwrap();
        let resp = self.app.clone().oneshot(req).await.unwrap();
        let status = resp.status();
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        (
            status,
            serde_json::from_slice(&bytes).unwrap_or(Value::Null),
        )
    }

    async fn authed(&self, method: &str, uri: &str, body: Option<Value>) -> (StatusCode, Value) {
        self.call(method, uri, Some(&self.token.clone()), body)
            .await
    }
}

fn key(b: u8) -> String {
    STANDARD.encode([b; 32])
}

#[tokio::test]
async fn healthz_is_open() {
    let h = harness();
    let (status, _) = h.call("GET", "/healthz", None, None).await;
    assert_eq!(status, StatusCode::OK);
}

#[tokio::test]
async fn everything_else_needs_the_device_token() {
    let h = harness();
    assert_eq!(
        h.call("GET", "/v1/status", None, None).await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        h.call("GET", "/v1/status", Some("nope"), None).await.0,
        StatusCode::UNAUTHORIZED
    );
    let unlock = json!({"key": key(1), "create": true});
    assert_eq!(
        h.call("POST", "/v1/vaults/health/unlock", None, Some(unlock))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(h.authed("GET", "/v1/status", None).await.0, StatusCode::OK);
}

#[tokio::test]
async fn re_pairing_revokes_the_old_token() {
    let dir = tempfile::tempdir().unwrap();
    let auth = DeviceAuth::new(dir.path());
    let old = auth.pair().unwrap().to_string();
    let new = auth.pair().unwrap().to_string();
    assert!(!auth.verify(&old));
    assert!(auth.verify(&new));
}

#[tokio::test]
async fn vault_lifecycle() {
    let h = harness();
    let (_, s) = h.authed("GET", "/v1/status", None).await;
    assert_eq!(
        s["vaults"],
        json!([{"domain": "finance", "state": "absent"}, {"domain": "health", "state": "absent"}])
    );
    assert_eq!(s["gateway_configured"], false);

    // Unlocking a vault that doesn't exist needs an explicit create.
    let (status, body) = h
        .authed(
            "POST",
            "/v1/vaults/health/unlock",
            Some(json!({"key": key(1)})),
        )
        .await;
    assert_eq!(
        (status, body["error"].as_str()),
        (StatusCode::NOT_FOUND, Some("vault_not_found"))
    );

    let (status, _) = h
        .authed(
            "POST",
            "/v1/vaults/health/unlock",
            Some(json!({"key": key(1), "create": true})),
        )
        .await;
    assert_eq!(status, StatusCode::NO_CONTENT);
    let (_, s) = h.authed("GET", "/v1/status", None).await;
    assert_eq!(s["vaults"][1]["state"], "unlocked");

    assert_eq!(
        h.authed("POST", "/v1/vaults/health/lock", None).await.0,
        StatusCode::NO_CONTENT
    );
    let (_, s) = h.authed("GET", "/v1/status", None).await;
    assert_eq!(s["vaults"][1]["state"], "locked");

    let (status, body) = h
        .authed(
            "POST",
            "/v1/vaults/health/unlock",
            Some(json!({"key": key(2)})),
        )
        .await;
    assert_eq!(
        (status, body["error"].as_str()),
        (StatusCode::FORBIDDEN, Some("wrong_key"))
    );

    let (status, _) = h
        .authed(
            "POST",
            "/v1/vaults/health/unlock",
            Some(json!({"key": key(1)})),
        )
        .await;
    assert_eq!(status, StatusCode::NO_CONTENT);
}

#[tokio::test]
async fn bad_input_is_rejected() {
    let h = harness();
    let (status, body) = h
        .authed(
            "POST",
            "/v1/vaults/health/unlock",
            Some(json!({"key": "not base64!", "create": true})),
        )
        .await;
    assert_eq!(
        (status, body["error"].as_str()),
        (StatusCode::BAD_REQUEST, Some("bad_key"))
    );
    let short = STANDARD.encode([0u8; 16]);
    let (status, _) = h
        .authed(
            "POST",
            "/v1/vaults/health/unlock",
            Some(json!({"key": short, "create": true})),
        )
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let (status, _) = h
        .authed(
            "POST",
            "/v1/vaults/movies/unlock",
            Some(json!({"key": key(1), "create": true})),
        )
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
}

#[tokio::test]
async fn imports_a_strata_backup() {
    let h = harness();
    let backup = STANDARD.encode(include_bytes!("fixtures/strata-backup.bin"));
    let body = || json!({"backup": backup, "passphrase": "correct horse ünïcode"});

    let (status, b) = h
        .authed("POST", "/v1/finance/import/strata", Some(body()))
        .await;
    assert_eq!(
        (status, b["error"].as_str()),
        (StatusCode::LOCKED, Some("locked"))
    );

    h.authed(
        "POST",
        "/v1/vaults/finance/unlock",
        Some(json!({"key": key(1), "create": true})),
    )
    .await;
    let (status, b) = h
        .authed(
            "POST",
            "/v1/finance/import/strata",
            Some(json!({"backup": backup, "passphrase": "nope"})),
        )
        .await;
    assert_eq!(
        (status, b["error"].as_str()),
        (StatusCode::FORBIDDEN, Some("wrong_passphrase"))
    );

    let (status, b) = h
        .authed("POST", "/v1/finance/import/strata", Some(body()))
        .await;
    assert_eq!(status, StatusCode::OK, "{b}");
    assert_eq!(b["transactions"], 5);
    assert_eq!(
        b["recolored"][0],
        json!({"table": "asset_classes", "name": "Cash", "from": "sky", "to": "teal"})
    );

    let (status, b) = h
        .authed("POST", "/v1/finance/import/strata", Some(body()))
        .await;
    assert_eq!(
        (status, b["error"].as_str()),
        (StatusCode::CONFLICT, Some("finance_not_empty"))
    );
    let mut again = body();
    again["replace"] = true.into();
    let (status, b) = h
        .authed("POST", "/v1/finance/import/strata", Some(again))
        .await;
    assert_eq!(
        (status, b["replaced"].as_bool()),
        (StatusCode::OK, Some(true))
    );

    let (status, b) = h
        .authed(
            "POST",
            "/v1/finance/import/strata",
            Some(json!({"backup": STANDARD.encode(b"hello"), "passphrase": "x"})),
        )
        .await;
    assert_eq!(
        (status, b["error"].as_str()),
        (StatusCode::BAD_REQUEST, Some("not_a_strata_backup"))
    );
}
