//! LLM gateway (decision D3): the only code that talks to OpenRouter.
//!
//! Every request carries `provider: { zdr: true, data_collection: "deny" }`.
//! Callers cannot change it: `ChatRequest` has no provider field and the
//! policy is added when the request is serialized. With `zdr: true`,
//! OpenRouter routes only to zero-data-retention endpoints and returns an
//! error when there is none, so the gateway fails closed.
//!
//! Logs carry metadata only (model, provider, tokens, cost, latency), never
//! prompt or response text.

use std::time::{Duration, Instant};

use secrecy::{ExposeSecret, SecretString};
use serde::{Deserialize, Serialize};

use crate::config::OpenRouterConfig;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Message {
    pub role: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub content: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tool_calls: Option<Vec<ToolCall>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tool_call_id: Option<String>,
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
        }
    }
    fn text(role: &str, text: impl Into<String>) -> Self {
        Self {
            role: role.into(),
            content: Some(text.into()),
            tool_calls: None,
            tool_call_id: None,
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
}

#[derive(Serialize)]
struct WireRequest<'a> {
    #[serde(flatten)]
    request: &'a ChatRequest,
    provider: ProviderPolicy,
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
    #[error("OpenRouter API key not set (env {0})")]
    NoApiKey(String),
    #[error("request failed: {0}")]
    Transport(#[from] reqwest::Error),
    #[error("OpenRouter returned {status}: {message}")]
    Upstream { status: u16, message: String },
    #[error("response had no choices")]
    Empty,
}

pub struct Gateway {
    http: reqwest::Client,
    base_url: String,
    api_key: SecretString,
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
        })
    }

    pub fn from_config(cfg: &OpenRouterConfig) -> Result<Self, GatewayError> {
        let key = std::env::var(&cfg.api_key_env)
            .ok()
            .filter(|k| !k.is_empty())
            .ok_or_else(|| GatewayError::NoApiKey(cfg.api_key_env.clone()))?;
        Self::new(
            &cfg.base_url,
            SecretString::from(key),
            Duration::from_secs(cfg.timeout_secs),
        )
    }

    pub async fn chat(&self, request: &ChatRequest) -> Result<ChatResponse, GatewayError> {
        let started = Instant::now();
        let resp = self
            .http
            .post(format!("{}/chat/completions", self.base_url))
            .bearer_auth(self.api_key.expose_secret())
            .header("X-Title", "Nuo")
            .json(&WireRequest {
                request,
                provider: POLICY,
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
        let seen = Seen::default();
        let app = Router::new()
            .route(
                "/api/v1/chat/completions",
                post(
                    move |State(seen): State<Seen>, headers: HeaderMap, Json(body): Json<Value>| {
                        let reply = reply.clone();
                        async move {
                            seen.0.lock().unwrap().push((headers, body));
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
        Gateway::new(base, SecretString::from("sk-test"), Duration::from_secs(5)).unwrap()
    }

    fn request() -> ChatRequest {
        ChatRequest {
            model: "some/model".into(),
            messages: vec![Message::system("be brief"), Message::user("hi")],
            tools: vec![],
            max_tokens: Some(50),
            temperature: None,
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
        assert_eq!(body["model"], "some/model");
        assert_eq!(
            body["messages"][1],
            json!({"role": "user", "content": "hi"})
        );
        assert!(body.get("tools").is_none());
        assert_eq!(headers["authorization"], "Bearer sk-test");
    }

    #[tokio::test]
    async fn no_zdr_endpoint_is_an_error() {
        let (base, _) = fake_openrouter(
            StatusCode::NOT_FOUND,
            json!({"error": {"code": 404, "message": "No endpoints found matching your data policy"}}),
        )
        .await;
        match gateway(&base).chat(&request()).await {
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
}
