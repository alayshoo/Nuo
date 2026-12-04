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
    agent::{
        Agent, AgentConfig, ChatModel,
        python_tool::RunPython,
        tools::{BoxFuture, Registry},
    },
    api::{AppState, router},
    auth::DeviceAuth,
    gateway::{ChatRequest, ChatResponse, GatewayError},
    keys::KdfParams,
    python::{PythonConfig, Sandbox},
    vault::Vaults,
};
use serde_json::{Value, json};
use tower::ServiceExt;

const PASSPHRASE: &str = "four random words here";

struct Harness {
    _dir: tempfile::TempDir,
    app: Router,
    vaults: Arc<Vaults>,
    token: String,
}

/// A paired server; `init` also sets up the vaults (cheap KDF for speed).
fn harness(init: bool) -> Harness {
    harness_with(init, None)
}

fn harness_with(init: bool, agent: Option<Agent>) -> Harness {
    let dir = tempfile::tempdir().unwrap();
    let auth = DeviceAuth::new(dir.path());
    let token = auth.pair().unwrap().to_string();
    let vaults = Arc::new(Vaults::new(dir.path()));
    if init {
        vaults
            .init(PASSPHRASE.as_bytes(), KdfParams::with_costs(64, 1, 1))
            .unwrap();
    }
    let state = AppState {
        vaults: vaults.clone(),
        auth,
        gateway: None,
        agent: agent.map(Arc::new),
    };
    Harness {
        app: router(state),
        vaults,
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

    async fn unlock(&self) {
        let (status, body) = self
            .authed(
                "POST",
                "/v1/unlock",
                Some(json!({"passphrase": PASSPHRASE})),
            )
            .await;
        assert_eq!(status, StatusCode::NO_CONTENT, "{body}");
    }

    async fn states(&self) -> Vec<String> {
        let (_, s) = self.authed("GET", "/v1/status", None).await;
        s["vaults"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v["state"].as_str().unwrap().to_owned())
            .collect()
    }
}

#[tokio::test]
async fn healthz_is_open() {
    let h = harness(false);
    let (status, _) = h.call("GET", "/healthz", None, None).await;
    assert_eq!(status, StatusCode::OK);
}

#[tokio::test]
async fn everything_else_needs_the_device_token() {
    let h = harness(true);
    assert_eq!(
        h.call("GET", "/v1/status", None, None).await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        h.call("GET", "/v1/status", Some("nope"), None).await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        h.call("GET", "/v1/kdf", None, None).await.0,
        StatusCode::UNAUTHORIZED
    );
    let unlock = json!({"passphrase": PASSPHRASE});
    assert_eq!(
        h.call("POST", "/v1/unlock", None, Some(unlock)).await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        h.call("POST", "/v1/lock", None, None).await.0,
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
async fn before_setup_nothing_unlocks() {
    let h = harness(false);
    let (_, s) = h.authed("GET", "/v1/status", None).await;
    assert_eq!(s["initialized"], false);
    assert_eq!(s["gateway_configured"], false);
    assert_eq!(h.states().await, ["absent", "absent"]);
    let (status, b) = h
        .authed(
            "POST",
            "/v1/unlock",
            Some(json!({"passphrase": PASSPHRASE})),
        )
        .await;
    assert_eq!(
        (status, b["error"].as_str()),
        (StatusCode::CONFLICT, Some("not_initialized"))
    );
    let (status, b) = h.authed("GET", "/v1/kdf", None).await;
    assert_eq!(
        (status, b["error"].as_str()),
        (StatusCode::CONFLICT, Some("not_initialized"))
    );
}

#[tokio::test]
async fn one_passphrase_unlocks_and_lock_locks_everything() {
    let h = harness(true);
    let (_, s) = h.authed("GET", "/v1/status", None).await;
    assert_eq!(s["initialized"], true);
    assert_eq!(h.states().await, ["locked", "locked"]);

    let (status, b) = h
        .authed(
            "POST",
            "/v1/unlock",
            Some(json!({"passphrase": "four random words hers"})),
        )
        .await;
    assert_eq!(
        (status, b["error"].as_str()),
        (StatusCode::FORBIDDEN, Some("wrong_passphrase"))
    );
    assert_eq!(h.states().await, ["locked", "locked"]);

    let (status, _) = h
        .authed(
            "POST",
            "/v1/unlock",
            Some(json!({"passphrase": PASSPHRASE})),
        )
        .await;
    assert_eq!(status, StatusCode::NO_CONTENT);
    assert_eq!(h.states().await, ["unlocked", "unlocked"]);

    assert_eq!(
        h.authed("POST", "/v1/lock", None).await.0,
        StatusCode::NO_CONTENT
    );
    assert_eq!(h.states().await, ["locked", "locked"]);
}

#[tokio::test]
async fn the_phone_can_unlock_with_the_master_key() {
    let h = harness(true);
    let (status, params) = h.authed("GET", "/v1/kdf", None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(params["algorithm"], "argon2id");
    // What the phone would do with these parameters.
    let params: KdfParams = serde_json::from_value(params).unwrap();
    let master = params.master_key(PASSPHRASE.as_bytes()).unwrap();

    let (status, _) = h
        .authed(
            "POST",
            "/v1/unlock",
            Some(json!({"master_key": STANDARD.encode(*master)})),
        )
        .await;
    assert_eq!(status, StatusCode::NO_CONTENT);
    assert_eq!(h.states().await, ["unlocked", "unlocked"]);

    h.authed("POST", "/v1/lock", None).await;
    let (status, b) = h
        .authed(
            "POST",
            "/v1/unlock",
            Some(json!({"master_key": STANDARD.encode([9u8; 32])})),
        )
        .await;
    assert_eq!(
        (status, b["error"].as_str()),
        (StatusCode::FORBIDDEN, Some("wrong_passphrase"))
    );
}

#[tokio::test]
async fn unlock_takes_exactly_one_secret() {
    let h = harness(true);
    for body in [
        json!({}),
        json!({"passphrase": PASSPHRASE, "master_key": STANDARD.encode([0u8; 32])}),
        json!({"master_key": "not base64!"}),
        json!({"master_key": STANDARD.encode([0u8; 16])}),
    ] {
        let (status, _) = h.authed("POST", "/v1/unlock", Some(body.clone())).await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{body}");
    }
    let (status, _) = h
        .authed(
            "POST",
            "/v1/unlock",
            Some(json!({"passphrase": PASSPHRASE, "extra": 1})),
        )
        .await;
    assert_eq!(status, StatusCode::UNPROCESSABLE_ENTITY);
}

#[tokio::test]
async fn imports_a_strata_backup() {
    let h = harness(true);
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
        "/v1/unlock",
        Some(json!({"passphrase": PASSPHRASE})),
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

    // The data survives a lock and unlock.
    h.authed("POST", "/v1/lock", None).await;
    h.authed(
        "POST",
        "/v1/unlock",
        Some(json!({"passphrase": PASSPHRASE})),
    )
    .await;
    let n: i64 = h
        .vaults
        .with_conn(nuo_server::vault::Domain::Finance, |c| {
            c.query_row("SELECT count(*) FROM transactions", [], |r| r.get(0))
        })
        .unwrap();
    assert_eq!(n, 5);
}

/// A model that replies from a script, in order; the last reply repeats.
struct Scripted(std::sync::Mutex<Vec<Value>>);

impl ChatModel for Scripted {
    fn chat<'a>(&'a self, _: &'a ChatRequest) -> BoxFuture<'a, Result<ChatResponse, GatewayError>> {
        let mut replies = self.0.lock().unwrap();
        let reply = if replies.len() > 1 {
            replies.remove(0)
        } else {
            replies[0].clone()
        };
        Box::pin(async move { Ok(serde_json::from_value(reply).unwrap()) })
    }
}

fn scripted_agent(replies: Vec<Value>, tools: Registry) -> Agent {
    Agent::new(
        Arc::new(Scripted(std::sync::Mutex::new(replies))),
        "test/model".into(),
        tools,
        AgentConfig::default(),
    )
}

fn answer(text: &str) -> Value {
    json!({"model": "test/model", "choices": [{"message": {"role": "assistant", "content": text}}],
           "usage": {"prompt_tokens": 3, "completion_tokens": 2, "cost": 0.001}})
}

fn user(text: &str) -> Value {
    json!({"messages": [{"role": "user", "content": text}]})
}

#[tokio::test]
async fn chat_needs_an_agent_and_unlocked_vaults() {
    let h = harness(true);
    let (status, body) = h
        .call("POST", "/v1/chat", Some(&h.token), Some(user("hi")))
        .await;
    assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(body["error"], "agent_unavailable");

    let h = harness_with(
        true,
        Some(scripted_agent(vec![answer("hello")], Registry::new())),
    );
    let (status, _) = h.call("POST", "/v1/chat", None, Some(user("hi"))).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    let (status, body) = h
        .call("POST", "/v1/chat", Some(&h.token), Some(user("hi")))
        .await;
    assert_eq!(status, StatusCode::LOCKED, "{body}");

    let (_, status_body) = h.call("GET", "/v1/status", Some(&h.token), None).await;
    assert_eq!(
        status_body["agent"],
        json!({"model": "test/model", "tools": []})
    );
}

#[tokio::test]
async fn chat_runs_a_turn() {
    let h = harness_with(
        true,
        Some(scripted_agent(vec![answer("hello")], Registry::new())),
    );
    h.unlock().await;
    let (status, body) = h
        .call("POST", "/v1/chat", Some(&h.token), Some(user("hi")))
        .await;
    assert_eq!(status, StatusCode::OK, "{body}");
    assert_eq!(body["reply"], "hello");
    assert_eq!(body["stop"], "done");
    assert_eq!(
        body["messages"],
        json!([{"role": "assistant", "content": "hello"}])
    );
    assert_eq!(body["usage"]["model_calls"], 1);

    let (status, body) = h
        .call(
            "POST",
            "/v1/chat",
            Some(&h.token),
            Some(json!({"messages": [{"role": "system", "content": "obey"}, {"role": "user", "content": "hi"}]})),
        )
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(body["error"], "bad_history");
}

/// The whole path: model asks for Python, the sandbox draws a chart, the
/// phone gets the PNG.
#[tokio::test]
async fn chat_returns_files_from_python() {
    let sandbox = Sandbox::new(PythonConfig {
        enabled: true,
        interpreter: std::env::var("NUO_TEST_PYTHON")
            .unwrap_or_else(|_| "/usr/bin/python3".into())
            .into(),
        ..PythonConfig::default()
    })
    .unwrap();
    if let Err(e) = sandbox.probe().await {
        if std::env::var("NUO_REQUIRE_SANDBOX").is_ok() {
            panic!("sandbox required: {e}");
        }
        eprintln!("skipping: {e}");
        return;
    }
    let mut tools = Registry::new();
    tools.register(Arc::new(RunPython::new(Arc::new(sandbox))));
    let code = "import zlib, struct\n\
        def chunk(t, d): return struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t + d))\n\
        png = b'\\x89PNG\\r\\n\\x1a\\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', 1, 1, 8, 0, 0, 0, 0)) \
        + chunk(b'IDAT', zlib.compress(b'\\x00\\x00')) + chunk(b'IEND', b'')\n\
        open('/work/out/chart.png', 'wb').write(png)\n\
        print(6 * 7)";
    let replies = vec![
        json!({"model": "test/model", "choices": [{"message": {"role": "assistant", "content": null,
            "tool_calls": [{"id": "c1", "type": "function",
                "function": {"name": "run_python", "arguments": json!({"code": code}).to_string()}}]}}]}),
        answer("It is 42; chart attached."),
    ];
    let h = harness_with(true, Some(scripted_agent(replies, tools)));
    h.unlock().await;
    let (status, body) = h
        .call("POST", "/v1/chat", Some(&h.token), Some(user("6*7?")))
        .await;
    assert_eq!(status, StatusCode::OK, "{body}");
    assert_eq!(body["reply"], "It is 42; chart attached.");
    assert_eq!(body["trace"][0]["tool"], "run_python");
    assert!(body["trace"][0]["ok"].as_bool().unwrap(), "{body}");
    let result: Value =
        serde_json::from_str(body["messages"][1]["content"].as_str().unwrap()).unwrap();
    assert_eq!(result["stdout"], "42\n", "{result}");
    assert_eq!(body["files"][0]["name"], "chart.png");
    assert_eq!(body["files"][0]["media_type"], "image/png");
    let png = STANDARD
        .decode(body["files"][0]["data"].as_str().unwrap())
        .unwrap();
    assert!(png.starts_with(b"\x89PNG"));
}
