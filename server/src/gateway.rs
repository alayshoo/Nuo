//! LLM gateway (decision D3): the only code that talks to OpenRouter.
//!
//! Every request carries `provider: { zdr: true, data_collection: "deny" }`.
//! Callers cannot change it: `ChatRequest` has no provider field and the
//! policy is added when the request is serialized. With `zdr: true`,
//! OpenRouter routes only to zero-data-retention endpoints and returns an
//! error when there is none, so the gateway fails closed.
//!
//! Failures that can be temporary (failed connections, rate limits, 5xx,
//! and "no endpoint matches your data policy", which happens while the only
//! ZDR provider for a model is down) are retried with exponential
//! backoff, up to `RetryPolicy::max_retries` times. Every retry carries the
//! same policy: retrying never relaxes ZDR.
//!
//! Logs carry metadata only (model, provider, tokens, cost, latency), never
//! prompt or response text.

use std::time::{Duration, Instant};

use secrecy::{ExposeSecret, SecretString};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Message {
    pub role: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub content: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tool_calls: Option<Vec<ToolCall>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tool_call_id: Option<String>,
    /// The model's reasoning as OpenRouter returns it (some of it signed or
    /// encrypted), sent back unchanged with the rest of a turn: providers
    /// such as Gemini reject a tool-calling continuation without it. It is
    /// dropped once the turn ends, so it is never stored or sent to the app.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reasoning_details: Option<serde_json::Value>,
}

impl Message {
    pub fn system(text: impl Into<String>) -> Self {
        Self::text("system", text)
    }
    pub fn user(text: impl Into<String>) -> Self {
        Self::text("user", text)
    }
    pub fn tool_result(call_id: impl Into<String>, content: impl Into<String>) -> Self {
        Self {
            role: "tool".into(),
            content: Some(content.into()),
            tool_calls: None,
            tool_call_id: Some(call_id.into()),
            reasoning_details: None,
        }
    }
    fn text(role: &str, text: impl Into<String>) -> Self {
        Self {
            role: role.into(),
            content: Some(text.into()),
            tool_calls: None,
            tool_call_id: None,
            reasoning_details: None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct ToolCall {
    pub id: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub function: FunctionCall,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct FunctionCall {
    pub name: String,
    /// JSON-encoded arguments, exactly as the model produced them.
    pub arguments: String,
}

/// A tool the model may call, in OpenAI function-calling form.
#[derive(Debug, Clone, Serialize)]
pub struct ToolSpec {
    #[serde(rename = "type")]
    pub kind: &'static str,
    pub function: FunctionSpec,
}

#[derive(Debug, Clone, Serialize)]
pub struct FunctionSpec {
    pub name: String,
    pub description: String,
    pub parameters: serde_json::Value,
}

#[derive(Debug, Clone, Serialize)]
pub struct ChatRequest {
    pub model: String,
    pub messages: Vec<Message>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub tools: Vec<ToolSpec>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_tokens: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub temperature: Option<f32>,
    /// How hard a reasoning model thinks; the model's default if None.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reasoning: Option<Reasoning>,
}

/// OpenRouter's `reasoning` parameter, effort only: it maps the level to a
/// token budget for models that take one.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Reasoning {
    pub effort: String,
}

impl Reasoning {
    pub fn effort(effort: Option<&str>) -> Option<Self> {
        effort.map(|e| Self { effort: e.into() })
    }
}

#[derive(Serialize)]
struct WireRequest<'a> {
    #[serde(flatten)]
    request: &'a ChatRequest,
    provider: ProviderPolicy,
    usage: UsageRequest,
}

/// Ask OpenRouter to report cost, for the agent's per-turn budget.
#[derive(Serialize)]
struct UsageRequest {
    include: bool,
}

/// The routing policy sent with every request. Not configurable on purpose.
#[derive(Serialize)]
struct ProviderPolicy {
    zdr: bool,
    data_collection: &'static str,
}

const POLICY: ProviderPolicy = ProviderPolicy {
    zdr: true,
    data_collection: "deny",
};

#[derive(Debug, Clone, Deserialize)]
pub struct ChatResponse {
    #[serde(default)]
    pub id: Option<String>,
    pub model: String,
    /// The provider OpenRouter routed to.
    #[serde(default)]
    pub provider: Option<String>,
    pub choices: Vec<Choice>,
    #[serde(default)]
    pub usage: Option<Usage>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Choice {
    pub message: Message,
    #[serde(default)]
    pub finish_reason: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct Usage {
    #[serde(default)]
    pub prompt_tokens: u64,
    #[serde(default)]
    pub completion_tokens: u64,
    /// Cost in credits (USD), when OpenRouter reports it.
    #[serde(default)]
    pub cost: Option<f64>,
}

#[derive(Debug, thiserror::Error)]
pub enum GatewayError {
    #[error("request failed: {0}")]
    Transport(#[from] reqwest::Error),
    #[error("OpenRouter returned {status}: {message}")]
    Upstream { status: u16, message: String },
    #[error("response had no choices")]
    Empty,
}

impl GatewayError {
    /// Whether trying the same request again could succeed.
    pub fn is_retryable(&self) -> bool {
        match self {
            // Only when the request never reached the provider. After a
            // timeout or a dropped response it may have been processed and
            // billed, and a retry's cost would not reach the turn's budget.
            GatewayError::Transport(e) => e.is_connect(),
            // A 404 about endpoints is OpenRouter saying none currently
            // matches the data policy, which can pass. Any other 404 (a
            // mistyped model id, say) won't.
            GatewayError::Upstream {
                status: 404,
                message,
            } => message.to_ascii_lowercase().contains("endpoint"),
            GatewayError::Upstream { status, .. } => matches!(status, 408 | 429 | 500..=599),
            // The provider may already have billed for it, and a retry's
            // cost would not reach the turn's budget.
            GatewayError::Empty => false,
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct RetryPolicy {
    /// Retries after the first attempt, so at most `max_retries + 1` calls.
    pub max_retries: u32,
    /// Wait before the first retry; doubles each time, up to `max_delay`.
    pub base_delay: Duration,
    pub max_delay: Duration,
}

impl Default for RetryPolicy {
    /// 0.5 s, 1 s, 2 s, 4 s, 8 s: about 15 s of waiting at most.
    fn default() -> Self {
        Self {
            max_retries: 5,
            base_delay: Duration::from_millis(500),
            max_delay: Duration::from_secs(8),
        }
    }
}

impl RetryPolicy {
    fn delay(&self, retry: u32) -> Duration {
        self.base_delay
            .saturating_mul(2u32.saturating_pow(retry))
            .min(self.max_delay)
    }
}

pub struct Gateway {
    http: reqwest::Client,
    base_url: String,
    api_key: SecretString,
    retry: RetryPolicy,
}

impl Gateway {
    pub fn new(
        base_url: &str,
        api_key: SecretString,
        timeout: Duration,
    ) -> Result<Self, GatewayError> {
        let http = reqwest::Client::builder().timeout(timeout).build()?;
        Ok(Self {
            http,
            base_url: base_url.trim_end_matches('/').to_string(),
            api_key,
            retry: RetryPolicy::default(),
        })
    }

    pub fn with_retry(mut self, retry: RetryPolicy) -> Self {
        self.retry = retry;
        self
    }

    /// Send a chat request, retrying temporary failures (see module docs).
    pub async fn chat(&self, request: &ChatRequest) -> Result<ChatResponse, GatewayError> {
        let mut retry = 0;
        loop {
            match self.chat_once(request).await {
                Err(e) if e.is_retryable() && retry < self.retry.max_retries => {
                    let delay = self.retry.delay(retry);
                    retry += 1;
                    tracing::warn!(
                        model = %request.model,
                        error = %e,
                        retry,
                        of = self.retry.max_retries,
                        delay_ms = delay.as_millis() as u64,
                        "llm call failed, retrying"
                    );
                    tokio::time::sleep(delay).await;
                }
                result => return result,
            }
        }
    }

    async fn chat_once(&self, request: &ChatRequest) -> Result<ChatResponse, GatewayError> {
        let started = Instant::now();
        let resp = self
            .http
            .post(format!("{}/chat/completions", self.base_url))
            .bearer_auth(self.api_key.expose_secret())
            .header("X-Title", "Nuo")
            .json(&WireRequest {
                request,
                provider: POLICY,
                usage: UsageRequest { include: true },
            })
            .send()
            .await?;

        let status = resp.status();
        if !status.is_success() {
            let message = resp
                .json::<serde_json::Value>()
                .await
                .ok()
                .and_then(|v| v["error"]["message"].as_str().map(str::to_owned))
                .unwrap_or_default();
            tracing::warn!(model = %request.model, status = status.as_u16(), "llm call failed");
            return Err(GatewayError::Upstream {
                status: status.as_u16(),
                message,
            });
        }

        let body: ChatResponse = resp.json().await?;
        if body.choices.is_empty() {
            return Err(GatewayError::Empty);
        }
        let usage = body.usage.clone().unwrap_or_default();
        tracing::info!(
            model = %body.model,
            provider = body.provider.as_deref().unwrap_or("?"),
            prompt_tokens = usage.prompt_tokens,
            completion_tokens = usage.completion_tokens,
            cost = usage.cost.unwrap_or(0.0),
            latency_ms = started.elapsed().as_millis() as u64,
            "llm call"
        );
        Ok(body)
    }
}

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Mutex};

    use axum::{Json, Router, extract::State, http::HeaderMap, http::StatusCode, routing::post};
    use serde_json::{Value, json};

    use super::*;

    #[derive(Clone, Default)]
    struct Seen(Arc<Mutex<Vec<(HeaderMap, Value)>>>);

    async fn fake_openrouter(status: StatusCode, reply: Value) -> (String, Seen) {
        fake_openrouter_seq(vec![(status, reply)]).await
    }

    /// Answers with `replies` in order; the last one repeats.
    async fn fake_openrouter_seq(replies: Vec<(StatusCode, Value)>) -> (String, Seen) {
        let seen = Seen::default();
        let app = Router::new()
            .route(
                "/api/v1/chat/completions",
                post(
                    move |State(seen): State<Seen>, headers: HeaderMap, Json(body): Json<Value>| {
                        let replies = replies.clone();
                        async move {
                            let mut seen = seen.0.lock().unwrap();
                            seen.push((headers, body));
                            let (status, reply) =
                                replies[(seen.len() - 1).min(replies.len() - 1)].clone();
                            (status, Json(reply))
                        }
                    },
                ),
            )
            .with_state(seen.clone());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        (format!("http://{addr}/api/v1"), seen)
    }

    fn gateway(base: &str) -> Gateway {
        Gateway::new(base, SecretString::from("sk-test"), Duration::from_secs(5))
            .unwrap()
            .with_retry(RetryPolicy {
                base_delay: Duration::from_millis(1),
                ..RetryPolicy::default()
            })
    }

    fn ok_reply() -> Value {
        json!({
            "model": "some/model",
            "choices": [{"message": {"role": "assistant", "content": "hello"}, "finish_reason": "stop"}]
        })
    }

    fn no_zdr_endpoint() -> (StatusCode, Value) {
        (
            StatusCode::NOT_FOUND,
            json!({"error": {"code": 404, "message": "No endpoints found matching your data policy"}}),
        )
    }

    fn request() -> ChatRequest {
        ChatRequest {
            model: "some/model".into(),
            messages: vec![Message::system("be brief"), Message::user("hi")],
            tools: vec![],
            max_tokens: Some(50),
            temperature: None,
            reasoning: None,
        }
    }

    #[tokio::test]
    async fn every_request_carries_zdr_policy() {
        let (base, seen) = fake_openrouter(
            StatusCode::OK,
            json!({
                "id": "gen-1", "model": "some/model", "provider": "SomeHost",
                "choices": [{"message": {"role": "assistant", "content": "hello"}, "finish_reason": "stop"}],
                "usage": {"prompt_tokens": 10, "completion_tokens": 2, "cost": 0.0001}
            }),
        )
        .await;

        let resp = gateway(&base).chat(&request()).await.unwrap();
        assert_eq!(resp.choices[0].message.content.as_deref(), Some("hello"));
        assert_eq!(resp.provider.as_deref(), Some("SomeHost"));

        let seen = seen.0.lock().unwrap();
        let (headers, body) = &seen[0];
        assert_eq!(
            body["provider"],
            json!({"zdr": true, "data_collection": "deny"})
        );
        assert_eq!(body["usage"], json!({"include": true}));
        assert_eq!(body["model"], "some/model");
        assert_eq!(
            body["messages"][1],
            json!({"role": "user", "content": "hi"})
        );
        assert!(body.get("tools").is_none());
        assert_eq!(headers["authorization"], "Bearer sk-test");
    }

    #[tokio::test]
    async fn no_zdr_endpoint_is_an_error_after_five_retries() {
        let (base, seen) = fake_openrouter_seq(vec![no_zdr_endpoint()]).await;
        let result = gateway(&base).chat(&request()).await;
        assert_eq!(seen.0.lock().unwrap().len(), 6, "1 attempt + 5 retries");
        match result {
            Err(GatewayError::Upstream {
                status: 404,
                message,
            }) => {
                assert!(message.contains("data policy"))
            }
            other => panic!("expected upstream error, got {other:?}"),
        }
    }

    #[tokio::test]
    async fn tool_calls_round_trip() {
        let (base, _) = fake_openrouter(
            StatusCode::OK,
            json!({
                "model": "some/model",
                "choices": [{"message": {"role": "assistant", "content": null, "tool_calls": [
                    {"id": "call_1", "type": "function",
                     "function": {"name": "get_trend", "arguments": "{\"metric\":\"steps\"}"}}
                ]}, "finish_reason": "tool_calls"}]
            }),
        )
        .await;
        let resp = gateway(&base).chat(&request()).await.unwrap();
        let calls = resp.choices[0].message.tool_calls.as_ref().unwrap();
        assert_eq!(calls[0].function.name, "get_trend");
    }

    #[tokio::test]
    async fn temporary_failures_are_retried_with_the_same_policy() {
        let (base, seen) = fake_openrouter_seq(vec![
            (
                StatusCode::SERVICE_UNAVAILABLE,
                json!({"error": {"message": "overloaded"}}),
            ),
            no_zdr_endpoint(),
            (
                StatusCode::TOO_MANY_REQUESTS,
                json!({"error": {"message": "slow down"}}),
            ),
            (StatusCode::OK, ok_reply()),
        ])
        .await;
        let resp = gateway(&base).chat(&request()).await.unwrap();
        assert_eq!(resp.choices[0].message.content.as_deref(), Some("hello"));

        let seen = seen.0.lock().unwrap();
        assert_eq!(seen.len(), 4);
        for (_, body) in seen.iter() {
            assert_eq!(
                body["provider"],
                json!({"zdr": true, "data_collection": "deny"})
            );
        }
    }

    #[tokio::test]
    async fn permanent_failures_are_not_retried() {
        for status in [
            StatusCode::BAD_REQUEST,
            StatusCode::UNAUTHORIZED,
            StatusCode::PAYMENT_REQUIRED,
        ] {
            let (base, seen) = fake_openrouter(status, json!({"error": {"message": "no"}})).await;
            assert!(gateway(&base).chat(&request()).await.is_err());
            assert_eq!(seen.0.lock().unwrap().len(), 1, "{status} retried");
        }
    }

    #[tokio::test]
    async fn other_404s_and_empty_replies_are_not_retried() {
        let (base, seen) = fake_openrouter(
            StatusCode::NOT_FOUND,
            json!({"error": {"code": 404, "message": "Model some/typo not found"}}),
        )
        .await;
        assert!(gateway(&base).chat(&request()).await.is_err());
        assert_eq!(seen.0.lock().unwrap().len(), 1);

        let (base, seen) = fake_openrouter(
            StatusCode::OK,
            json!({"model": "some/model", "choices": []}),
        )
        .await;
        assert!(matches!(
            gateway(&base).chat(&request()).await,
            Err(GatewayError::Empty)
        ));
        assert_eq!(seen.0.lock().unwrap().len(), 1);
    }

    /// The provider may have run (and billed) a request that timed out.
    #[tokio::test]
    async fn timeouts_are_not_retried() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let accepted = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let count = accepted.clone();
        tokio::spawn(async move {
            let mut held = Vec::new();
            while let Ok((conn, _)) = listener.accept().await {
                count.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                held.push(conn); // never answers
            }
        });
        let gw = Gateway::new(
            &base,
            SecretString::from("sk-test"),
            Duration::from_millis(200),
        )
        .unwrap()
        .with_retry(RetryPolicy {
            base_delay: Duration::from_millis(1),
            ..RetryPolicy::default()
        });
        let err = gw.chat(&request()).await.unwrap_err();
        assert!(
            matches!(&err, GatewayError::Transport(e) if e.is_timeout()),
            "{err}"
        );
        assert_eq!(accepted.load(std::sync::atomic::Ordering::SeqCst), 1);
    }

    #[test]
    fn backoff_doubles_up_to_the_cap() {
        let p = RetryPolicy::default();
        let delays: Vec<u64> = (0..7).map(|r| p.delay(r).as_millis() as u64).collect();
        assert_eq!(delays, [500, 1000, 2000, 4000, 8000, 8000, 8000]);
    }
}
