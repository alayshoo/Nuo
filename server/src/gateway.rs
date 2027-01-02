//! LLM gateway (decision D3): the only code that talks to OpenRouter.
//!
//! Every request, chat or transcription, carries
//! `provider: { zdr: true, data_collection: "deny" }`. Callers cannot change
//! it: `ChatRequest` and `TranscriptionRequest` have no provider field and the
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

use std::{
    borrow::Cow,
    time::{Duration, Instant},
};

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
    /// The model's reasoning in words (or a summary of it, for models that
    /// only give one), for the person to read. Stored with the turn, but
    /// never sent back to the model in later turns.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reasoning: Option<String>,
    /// Sources a server tool (web search) found, as OpenRouter returns
    /// them (`url_citation`). Read, never stored or sent.
    #[serde(default, skip_serializing)]
    pub annotations: Option<serde_json::Value>,
    /// Content in parts (text, an image, a file), sent in place of
    /// `content` when set: for the file reader's own requests. Never read
    /// back, stored or replayed.
    #[serde(
        rename = "content",
        skip_deserializing,
        skip_serializing_if = "Option::is_none"
    )]
    pub parts: Option<Vec<serde_json::Value>>,
}

impl Message {
    pub fn system(text: impl Into<String>) -> Self {
        Self::text("system", text)
    }
    pub fn user(text: impl Into<String>) -> Self {
        Self::text("user", text)
    }
    pub fn assistant(text: impl Into<String>) -> Self {
        Self::text("assistant", text)
    }
    pub fn tool_result(call_id: impl Into<String>, content: impl Into<String>) -> Self {
        Self {
            annotations: None,
            parts: None,
            role: "tool".into(),
            content: Some(content.into()),
            tool_calls: None,
            tool_call_id: Some(call_id.into()),
            reasoning_details: None,
            reasoning: None,
        }
    }
    fn text(role: &str, text: impl Into<String>) -> Self {
        Self {
            annotations: None,
            parts: None,
            role: role.into(),
            content: Some(text.into()),
            tool_calls: None,
            tool_call_id: None,
            reasoning_details: None,
            reasoning: None,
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

/// A tool the model may call: one of ours, in OpenAI function-calling
/// form, or one OpenRouter runs itself (`openrouter:web_search`), with its
/// parameters.
#[derive(Debug, Clone, Serialize)]
pub struct ToolSpec {
    #[serde(rename = "type")]
    pub kind: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub function: Option<FunctionSpec>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parameters: Option<serde_json::Value>,
}

impl ToolSpec {
    pub fn function(function: FunctionSpec) -> Self {
        Self {
            kind: "function",
            function: Some(function),
            parameters: None,
        }
    }

    pub fn server(kind: &'static str, parameters: serde_json::Value) -> Self {
        Self {
            kind,
            function: None,
            parameters: Some(parameters),
        }
    }

    /// The function's name, or the server tool's type.
    pub fn name(&self) -> &str {
        self.function.as_ref().map_or(self.kind, |f| &f.name)
    }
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
    /// OpenRouter plugins, such as `file-parser` for PDFs.
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub plugins: Vec<serde_json::Value>,
    /// Ask the provider to cache the request's prompt (see
    /// [`CacheControl::for_model`]).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cache_control: Option<CacheControl>,
    /// How long the whole call may take, in place of the gateway's own
    /// timeout: for answers known to take long. Never sent.
    #[serde(skip)]
    pub timeout: Option<Duration>,
    /// Smaller `max_tokens` to ask for, in turn, when this much is refused:
    /// OpenRouter leaves out providers that can't answer at that length, and
    /// wants credit for all of it. Never sent.
    #[serde(skip)]
    pub less_tokens: Vec<u32>,
}

impl ChatRequest {
    /// The same request with the next smaller `max_tokens`, if `e` may be
    /// about that and there is one.
    fn smaller(&self, e: &GatewayError) -> Option<Self> {
        let refused = match e {
            // 400: longer than the model answers, or than its context has
            // left. 402: more than the credit left pays for.
            GatewayError::Upstream {
                status: 400 | 402, ..
            } => true,
            GatewayError::Upstream { status: 404, .. } => e.is_retryable(),
            _ => false,
        };
        let (&less, rest) = self.less_tokens.split_first().filter(|_| refused)?;
        tracing::warn!(model = %self.model, error = %e, max_tokens = less, "asking for a shorter answer");
        Some(Self {
            max_tokens: Some(less),
            less_tokens: rest.to_vec(),
            ..self.clone()
        })
    }
}

/// OpenRouter's top-level `cache_control`: the provider caches the prompt
/// up to its last cacheable block, and the next request that starts the
/// same reads it back at a tenth of the price. The point moves forward as
/// the conversation grows. Cached for 5 minutes; a read renews it.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct CacheControl {
    #[serde(rename = "type")]
    pub kind: &'static str,
}

impl CacheControl {
    /// Anthropic's models cache only when asked; the other providers
    /// OpenRouter routes to cache a repeated prompt on their own.
    pub fn for_model(model: &str) -> Option<Self> {
        model
            .trim_start_matches('~')
            .starts_with("anthropic/")
            .then_some(Self { kind: "ephemeral" })
    }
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
    /// Server-sent events, a chunk at a time; usage comes in the last one.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    stream: bool,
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

impl ChatResponse {
    /// For the log: why the model stopped, `?` when it isn't said.
    fn finish_reason(&self) -> &str {
        let choice = self.choices.first();
        choice
            .and_then(|c| c.finish_reason.as_deref())
            .unwrap_or("?")
    }

    fn native_finish_reason(&self) -> &str {
        let choice = self.choices.first();
        choice
            .and_then(|c| c.native_finish_reason.as_deref())
            .unwrap_or("?")
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct Choice {
    pub message: Message,
    /// Why the model stopped, as OpenRouter puts it for every provider.
    #[serde(default)]
    pub finish_reason: Option<String>,
    /// The same in the provider's own words.
    #[serde(default)]
    pub native_finish_reason: Option<String>,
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
    #[serde(default)]
    pub prompt_tokens_details: Option<PromptTokensDetails>,
}

/// How much of the prompt the provider's cache served, or took in.
#[derive(Debug, Clone, Default, Deserialize)]
pub struct PromptTokensDetails {
    /// Read from the cache: billed at the provider's cache price.
    #[serde(default)]
    pub cached_tokens: u64,
    /// Written to it, for a later request to read.
    #[serde(default)]
    pub cache_write_tokens: u64,
}

impl Usage {
    pub fn cached_tokens(&self) -> u64 {
        self.prompt_tokens_details
            .as_ref()
            .map_or(0, |d| d.cached_tokens)
    }

    pub fn cache_write_tokens(&self) -> u64 {
        self.prompt_tokens_details
            .as_ref()
            .map_or(0, |d| d.cache_write_tokens)
    }
}

#[derive(Debug, thiserror::Error)]
pub enum GatewayError {
    #[error("request failed: {0}")]
    Transport(#[from] reqwest::Error),
    #[error("OpenRouter returned {status}: {message}")]
    Upstream {
        status: u16,
        message: String,
        /// The provider's name and own words. They may quote the request, so
        /// they are for the user and never in this error's text, which is
        /// logged: see [`GatewayError::in_full`].
        provider: Option<String>,
    },
    #[error("response had no choices")]
    Empty,
    /// A streamed answer went silent.
    #[error("the answer stopped arriving")]
    Stalled,
}

/// What a successful status comes with: an answer, or all the same an error.
#[derive(Deserialize)]
#[serde(untagged)]
enum Body {
    Failed {
        error: serde_json::Map<String, serde_json::Value>,
    },
    Answer(ChatResponse),
}

/// The most of a provider's own error that is kept.
const PROVIDER_ERROR_CHARS: usize = 300;

/// The error an OpenRouter `error` object describes. Its own message is
/// often only "Provider returned error": the provider's name and words are
/// in its metadata.
fn upstream(status: u16, error: &serde_json::Value) -> GatewayError {
    let message = error["message"].as_str().unwrap_or_default().to_owned();
    let metadata = &error["metadata"];
    let raw = match &metadata["raw"] {
        serde_json::Value::String(s) => serde_json::from_str(s)
            .ok()
            .filter(serde_json::Value::is_object)
            .unwrap_or_else(|| s.as_str().into()),
        other => other.clone(),
    };
    let said = [
        &raw["error"]["message"],
        &raw["message"],
        &raw["error"],
        &raw,
    ]
    .into_iter()
    .find_map(|v| v.as_str())
    .map(str::trim)
    .filter(|s| !s.is_empty() && *s != message);
    let provider = metadata["provider_name"].as_str();
    let provider = match (provider, said) {
        (None, None) => None,
        (Some(p), None) => Some(p.to_owned()),
        (p, Some(s)) => {
            let mut short: String = s.chars().take(PROVIDER_ERROR_CHARS).collect();
            if short.len() < s.len() {
                short.push('…');
            }
            Some(match p {
                Some(p) => format!("{p}: {short}"),
                None => short,
            })
        }
    };
    GatewayError::Upstream {
        status,
        message,
        provider,
    }
}

impl GatewayError {
    /// The error with the provider's own words: for the user, not for logs.
    pub fn in_full(&self) -> String {
        match self {
            Self::Upstream {
                provider: Some(p), ..
            } => format!("{self} ({p})"),
            _ => self.to_string(),
        }
    }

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
                ..
            } => message.to_ascii_lowercase().contains("endpoint"),
            GatewayError::Upstream { status, .. } => matches!(status, 408 | 429 | 500..=599),
            // The provider may already have billed for it, and a retry's
            // cost would not reach the turn's budget.
            GatewayError::Empty | GatewayError::Stalled => false,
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
    /// How long a call may take; a streamed one that has its own timeout,
    /// how long it may be silent.
    timeout: Duration,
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
            timeout,
        })
    }

    pub fn with_retry(mut self, retry: RetryPolicy) -> Self {
        self.retry = retry;
        self
    }

    /// Send a chat request, retrying temporary failures (see module docs).
    pub async fn chat(&self, request: &ChatRequest) -> Result<ChatResponse, GatewayError> {
        let mut retry = 0;
        let asked = request;
        let mut request = Cow::Borrowed(asked);
        loop {
            let result = self.chat_once(&request).await;
            if let Some(smaller) = result.as_ref().err().and_then(|e| request.smaller(e)) {
                request = Cow::Owned(smaller);
                continue;
            }
            match result {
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
                    // It wasn't the length, then: that is asked for again.
                    request = Cow::Borrowed(asked);
                }
                result => return result,
            }
        }
    }

    async fn chat_once(&self, request: &ChatRequest) -> Result<ChatResponse, GatewayError> {
        let started = Instant::now();
        let mut call = self
            .http
            .post(format!("{}/chat/completions", self.base_url))
            .bearer_auth(self.api_key.expose_secret())
            .header("X-Title", "Nuo")
            .json(&WireRequest {
                request,
                provider: POLICY,
                usage: UsageRequest { include: true },
                stream: false,
            });
        if let Some(t) = request.timeout {
            call = call.timeout(t);
        }
        let resp = call.send().await?;

        let status = resp.status();
        if !status.is_success() {
            let body: serde_json::Value = resp.json().await.unwrap_or_default();
            tracing::warn!(model = %request.model, status = status.as_u16(), "llm call failed");
            return Err(upstream(status.as_u16(), &body["error"]));
        }

        let body = match resp.json::<Body>().await? {
            Body::Answer(body) => body,
            // It answered 200, then the provider failed: as a failed status,
            // retried if that one would be, as in a stream.
            Body::Failed { error } => {
                let status = error
                    .get("code")
                    .and_then(serde_json::Value::as_u64)
                    .map_or(502, |c| c as u16);
                tracing::warn!(model = %request.model, status, "llm call failed");
                return Err(upstream(status, &error.into()));
            }
        };
        if body.choices.is_empty() {
            return Err(GatewayError::Empty);
        }
        let usage = body.usage.clone().unwrap_or_default();
        tracing::info!(
            model = %body.model,
            provider = body.provider.as_deref().unwrap_or("?"),
            prompt_tokens = usage.prompt_tokens,
            cached_tokens = usage.cached_tokens(),
            cache_write_tokens = usage.cache_write_tokens(),
            completion_tokens = usage.completion_tokens,
            finish_reason = body.finish_reason(),
            native_finish_reason = body.native_finish_reason(),
            cost = usage.cost.unwrap_or(0.0),
            latency_ms = started.elapsed().as_millis() as u64,
            "llm call"
        );
        Ok(body)
    }
}

/// Speech to text: a recording and the model that writes it out.
#[derive(Debug, Clone)]
pub struct TranscriptionRequest {
    pub model: String,
    /// The recording's bytes; sent in base64 and never kept.
    pub audio: Vec<u8>,
    /// Its container, as OpenRouter names it: `wav`, `mp3`, `m4a`, `ogg`...
    pub format: String,
}

/// What a recording said, and what writing it out cost.
#[derive(Debug, Clone, Deserialize)]
pub struct Transcript {
    #[serde(default)]
    pub text: String,
    #[serde(default)]
    pub usage: Option<TranscriptionUsage>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct TranscriptionUsage {
    /// Length of the recording, when the provider says.
    #[serde(default)]
    pub seconds: Option<f64>,
    #[serde(default)]
    pub cost: Option<f64>,
}

/// A transcription request as it goes to OpenRouter: the policy is added
/// here, as for chat, so no caller can leave it out.
#[derive(Serialize)]
struct WireTranscription<'a> {
    model: &'a str,
    input_audio: WireAudio<'a>,
    provider: ProviderPolicy,
}

#[derive(Serialize)]
struct WireAudio<'a> {
    data: String,
    format: &'a str,
}

impl Gateway {
    /// Write out what a recording says, retrying temporary failures as
    /// [`Gateway::chat`] does and with the same ZDR policy. The audio is
    /// sent once per attempt and kept nowhere; logs carry metadata only.
    pub async fn transcribe(
        &self,
        request: &TranscriptionRequest,
    ) -> Result<Transcript, GatewayError> {
        let mut retry = 0;
        loop {
            match self.transcribe_once(request).await {
                Err(e) if e.is_retryable() && retry < self.retry.max_retries => {
                    let delay = self.retry.delay(retry);
                    retry += 1;
                    tracing::warn!(
                        model = %request.model,
                        error = %e,
                        retry,
                        of = self.retry.max_retries,
                        delay_ms = delay.as_millis() as u64,
                        "transcription failed, retrying"
                    );
                    tokio::time::sleep(delay).await;
                }
                result => return result,
            }
        }
    }

    async fn transcribe_once(
        &self,
        request: &TranscriptionRequest,
    ) -> Result<Transcript, GatewayError> {
        use base64::Engine;
        let started = Instant::now();
        let resp = self
            .http
            .post(format!("{}/audio/transcriptions", self.base_url))
            .bearer_auth(self.api_key.expose_secret())
            .header("X-Title", "Nuo")
            .json(&WireTranscription {
                model: &request.model,
                input_audio: WireAudio {
                    data: base64::engine::general_purpose::STANDARD.encode(&request.audio),
                    format: &request.format,
                },
                provider: POLICY,
            })
            .send()
            .await?;

        let status = resp.status();
        if !status.is_success() {
            let body: serde_json::Value = resp.json().await.unwrap_or_default();
            tracing::warn!(model = %request.model, status = status.as_u16(), "transcription failed");
            return Err(upstream(status.as_u16(), &body["error"]));
        }
        let body: Transcript = resp.json().await?;
        let usage = body.usage.clone().unwrap_or_default();
        tracing::info!(
            model = %request.model,
            audio_bytes = request.audio.len(),
            seconds = usage.seconds.unwrap_or(0.0),
            cost = usage.cost.unwrap_or(0.0),
            latency_ms = started.elapsed().as_millis() as u64,
            "transcription"
        );
        Ok(body)
    }
}

/// A piece of what the model is writing, as it writes it.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Streamed<'a> {
    /// Its reasoning, or a summary of it.
    Reasoning(&'a str),
    /// The message itself.
    Text(&'a str),
}

/// Called with each piece as it arrives.
pub type OnText<'a> = &'a (dyn Fn(Streamed<'_>) + Send + Sync);

/// The readable part of OpenRouter's `reasoning_details`: reasoning text and
/// summaries, in order. Encrypted entries have nothing to read.
pub fn readable_reasoning(details: Option<&serde_json::Value>) -> Option<String> {
    let text: String = details?
        .as_array()?
        .iter()
        .filter_map(|d| d.get("text").or_else(|| d.get("summary"))?.as_str())
        .collect::<Vec<_>>()
        .join("\n\n");
    let text = text.trim();
    (!text.is_empty()).then(|| text.to_owned())
}

impl Gateway {
    /// Like [`Gateway::chat`], but streamed: `on_text` gets the answer's text
    /// as it arrives, and the assembled response comes back at the end.
    /// Temporary failures are retried only before any text went out, so what
    /// was shown is never shown twice.
    pub async fn chat_stream(
        &self,
        request: &ChatRequest,
        on_text: OnText<'_>,
    ) -> Result<ChatResponse, GatewayError> {
        let mut retry = 0;
        let asked = request;
        let mut request = Cow::Borrowed(asked);
        loop {
            let sent = std::sync::atomic::AtomicBool::new(false);
            let counted = |t: Streamed<'_>| {
                sent.store(true, std::sync::atomic::Ordering::Relaxed);
                on_text(t)
            };
            let result = self.chat_stream_once(&request, &counted).await;
            let sent = sent.load(std::sync::atomic::Ordering::Relaxed);
            if let Some(smaller) = result
                .as_ref()
                .err()
                .filter(|_| !sent)
                .and_then(|e| request.smaller(e))
            {
                request = Cow::Owned(smaller);
                continue;
            }
            match result {
                Err(e) if e.is_retryable() && retry < self.retry.max_retries && !sent => {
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
                    // It wasn't the length, then: that is asked for again.
                    request = Cow::Borrowed(asked);
                }
                result => return result,
            }
        }
    }

    /// The next part of a stream, unless nothing comes for too long
    /// (OpenRouter sends keep-alives while a model thinks).
    async fn in_time<T>(
        &self,
        part: impl Future<Output = reqwest::Result<T>>,
    ) -> Result<T, GatewayError> {
        match tokio::time::timeout(self.timeout, part).await {
            Ok(r) => Ok(r?),
            Err(_) => Err(GatewayError::Stalled),
        }
    }

    async fn chat_stream_once(
        &self,
        request: &ChatRequest,
        on_text: OnText<'_>,
    ) -> Result<ChatResponse, GatewayError> {
        let started = Instant::now();
        let mut call = self
            .http
            .post(format!("{}/chat/completions", self.base_url))
            .bearer_auth(self.api_key.expose_secret())
            .header("X-Title", "Nuo")
            .json(&WireRequest {
                request,
                provider: POLICY,
                usage: UsageRequest { include: true },
                stream: true,
            });
        if let Some(t) = request.timeout {
            call = call.timeout(t);
        }
        let mut resp = self.in_time(call.send()).await?;

        let status = resp.status();
        if !status.is_success() {
            let body: serde_json::Value = self.in_time(resp.json()).await.unwrap_or_default();
            tracing::warn!(model = %request.model, status = status.as_u16(), "llm call failed");
            return Err(upstream(status.as_u16(), &body["error"]));
        }

        let mut assembler = StreamAssembler::default();
        let mut pending: Vec<u8> = Vec::new();
        'read: while let Some(chunk) = self.in_time(resp.chunk()).await? {
            pending.extend_from_slice(&chunk);
            while let Some(end) = pending.iter().position(|&b| b == b'\n') {
                let line: Vec<u8> = pending.drain(..=end).collect();
                let line = String::from_utf8_lossy(&line);
                for piece in assembler.line(line.trim_end_matches(['\r', '\n']))? {
                    match piece {
                        Piece::Reasoning(t) => on_text(Streamed::Reasoning(&t)),
                        Piece::Text(t) => on_text(Streamed::Text(&t)),
                        Piece::Done => break 'read,
                    }
                }
            }
        }
        let body = assembler.finish()?;
        let usage = body.usage.clone().unwrap_or_default();
        tracing::info!(
            model = %body.model,
            provider = body.provider.as_deref().unwrap_or("?"),
            prompt_tokens = usage.prompt_tokens,
            cached_tokens = usage.cached_tokens(),
            cache_write_tokens = usage.cache_write_tokens(),
            completion_tokens = usage.completion_tokens,
            finish_reason = body.finish_reason(),
            native_finish_reason = body.native_finish_reason(),
            cost = usage.cost.unwrap_or(0.0),
            latency_ms = started.elapsed().as_millis() as u64,
            "llm call (streamed)"
        );
        Ok(body)
    }
}

/// What one line of a stream added.
#[derive(Debug, PartialEq)]
pub enum Piece {
    Reasoning(String),
    Text(String),
    Done,
}

/// Builds a [`ChatResponse`] from OpenRouter's server-sent events: text and
/// tool calls arrive in pieces (a tool call's arguments split across many
/// chunks, keyed by its index), usage in the last chunk.
#[derive(Debug, Default)]
pub struct StreamAssembler {
    id: Option<String>,
    model: String,
    provider: Option<String>,
    content: String,
    /// The reasoning in words, as it streamed.
    thinking: String,
    calls: std::collections::BTreeMap<u64, ToolCall>,
    /// Reasoning entries as they came, each with its index, rebuilt from
    /// their pieces. Two of different types can share an index.
    reasoning: Vec<(u64, serde_json::Map<String, serde_json::Value>)>,
    finish_reason: Option<String>,
    native_finish_reason: Option<String>,
    usage: Option<Usage>,
    chunks: usize,
}

#[derive(Deserialize)]
struct Chunk {
    #[serde(default)]
    id: Option<String>,
    #[serde(default)]
    model: Option<String>,
    #[serde(default)]
    provider: Option<String>,
    #[serde(default)]
    choices: Vec<ChunkChoice>,
    #[serde(default)]
    usage: Option<Usage>,
    #[serde(default)]
    error: Option<serde_json::Value>,
}

#[derive(Deserialize)]
struct ChunkChoice {
    #[serde(default)]
    delta: Option<Delta>,
    #[serde(default)]
    finish_reason: Option<String>,
    #[serde(default)]
    native_finish_reason: Option<String>,
}

#[derive(Deserialize)]
struct Delta {
    #[serde(default)]
    content: Option<String>,
    #[serde(default)]
    reasoning: Option<String>,
    #[serde(default)]
    tool_calls: Option<Vec<CallDelta>>,
    #[serde(default)]
    reasoning_details: Option<Vec<serde_json::Value>>,
}

#[derive(Deserialize)]
struct CallDelta {
    #[serde(default)]
    index: Option<u64>,
    #[serde(default)]
    id: Option<String>,
    #[serde(default)]
    function: Option<FunctionDelta>,
}

#[derive(Deserialize)]
struct FunctionDelta {
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    arguments: Option<String>,
}

impl StreamAssembler {
    /// Takes one line of the stream. Comments (OpenRouter's keep-alives)
    /// and blank lines add nothing; an error sent mid-stream ends it.
    pub fn line(&mut self, line: &str) -> Result<Vec<Piece>, GatewayError> {
        let Some(data) = line.strip_prefix("data:") else {
            return Ok(vec![]);
        };
        let data = data.trim();
        if data == "[DONE]" {
            return Ok(vec![Piece::Done]);
        }
        let Ok(chunk) = serde_json::from_str::<Chunk>(data) else {
            return Ok(vec![]);
        };
        if let Some(e) = chunk.error {
            return Err(upstream(e["code"].as_u64().map_or(502, |c| c as u16), &e));
        }
        self.chunks += 1;
        if self.id.is_none() {
            self.id = chunk.id;
        }
        if let Some(m) = chunk.model {
            self.model = m;
        }
        if chunk.provider.is_some() {
            self.provider = chunk.provider;
        }
        if chunk.usage.is_some() {
            self.usage = chunk.usage;
        }
        let mut text = String::new();
        let mut thinking = String::new();
        for choice in chunk.choices {
            if choice.finish_reason.is_some() {
                self.finish_reason = choice.finish_reason;
            }
            if choice.native_finish_reason.is_some() {
                self.native_finish_reason = choice.native_finish_reason;
            }
            let Some(delta) = choice.delta else { continue };
            // In words: `reasoning` when OpenRouter gives it, else the text
            // and summaries among the details (never the encrypted ones).
            let words = delta.reasoning.filter(|r| !r.is_empty()).or_else(|| {
                let t: String = delta
                    .reasoning_details
                    .iter()
                    .flatten()
                    .filter_map(|d| d.get("text").or_else(|| d.get("summary"))?.as_str())
                    .collect();
                (!t.is_empty()).then_some(t)
            });
            if let Some(r) = words {
                self.thinking.push_str(&r);
                thinking.push_str(&r);
            }
            if let Some(c) = delta.content.filter(|c| !c.is_empty()) {
                self.content.push_str(&c);
                text.push_str(&c);
            }
            for (n, d) in delta.reasoning_details.into_iter().flatten().enumerate() {
                let serde_json::Value::Object(piece) = d else {
                    continue;
                };
                let index = piece
                    .get("index")
                    .and_then(serde_json::Value::as_u64)
                    .unwrap_or(n as u64);
                // A piece that doesn't say its type goes on with the last one.
                let kind = piece.get("type").filter(|t| !t.is_null());
                let at = self.reasoning.iter().rposition(|(i, e)| {
                    *i == index && (kind.is_none() || e.get("type").is_none_or(|t| Some(t) == kind))
                });
                let at = at.unwrap_or_else(|| {
                    self.reasoning.push((index, serde_json::Map::new()));
                    self.reasoning.len() - 1
                });
                let entry = &mut self.reasoning[at].1;
                for (k, v) in piece {
                    // Text arrives in pieces; everything else (type, id,
                    // format, signature) whole, whenever it comes.
                    match (k.as_str(), &v, entry.get_mut(&k)) {
                        (
                            "text" | "summary" | "data",
                            serde_json::Value::String(more),
                            Some(serde_json::Value::String(so_far)),
                        ) => so_far.push_str(more),
                        _ if !v.is_null() => {
                            entry.insert(k, v);
                        }
                        _ => {}
                    }
                }
            }
            for (n, d) in delta.tool_calls.into_iter().flatten().enumerate() {
                let index = d.index.unwrap_or(n as u64);
                let call = self.calls.entry(index).or_insert_with(|| ToolCall {
                    id: String::new(),
                    kind: "function".into(),
                    function: FunctionCall {
                        name: String::new(),
                        arguments: String::new(),
                    },
                });
                if let Some(id) = d.id.filter(|i| !i.is_empty()) {
                    call.id = id;
                }
                if let Some(f) = d.function {
                    if let Some(name) = f.name {
                        call.function.name.push_str(&name);
                    }
                    if let Some(a) = f.arguments {
                        call.function.arguments.push_str(&a);
                    }
                }
            }
        }
        let mut pieces = Vec::new();
        if !thinking.is_empty() {
            pieces.push(Piece::Reasoning(thinking));
        }
        if !text.is_empty() {
            pieces.push(Piece::Text(text));
        }
        Ok(pieces)
    }

    /// The whole response, as a non-streamed call would have returned it.
    pub fn finish(self) -> Result<ChatResponse, GatewayError> {
        if self.chunks == 0 {
            return Err(GatewayError::Empty);
        }
        let calls: Vec<ToolCall> = self.calls.into_values().collect();
        Ok(ChatResponse {
            id: self.id,
            model: self.model,
            provider: self.provider,
            choices: vec![Choice {
                message: Message {
                    annotations: None,
                    parts: None,
                    role: "assistant".into(),
                    content: (!self.content.is_empty()).then_some(self.content),
                    tool_calls: (!calls.is_empty()).then_some(calls),
                    tool_call_id: None,
                    reasoning: {
                        let t = self.thinking.trim();
                        (!t.is_empty()).then(|| t.to_owned())
                    },
                    reasoning_details: (!self.reasoning.is_empty()).then(|| {
                        serde_json::Value::Array(
                            self.reasoning
                                .into_iter()
                                .map(|(_, e)| serde_json::Value::Object(e))
                                .collect(),
                        )
                    }),
                },
                finish_reason: self.finish_reason,
                native_finish_reason: self.native_finish_reason,
            }],
            usage: self.usage,
        })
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
        let answer = post(
            move |State(seen): State<Seen>, headers: HeaderMap, Json(body): Json<Value>| {
                let replies = replies.clone();
                async move {
                    let mut seen = seen.0.lock().unwrap();
                    seen.push((headers, body));
                    let (status, reply) = replies[(seen.len() - 1).min(replies.len() - 1)].clone();
                    (status, Json(reply))
                }
            },
        );
        let app = Router::new()
            .route("/api/v1/chat/completions", answer.clone())
            .route("/api/v1/audio/transcriptions", answer)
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

    #[tokio::test]
    async fn an_error_says_what_the_provider_said_even_with_status_200() {
        let error = json!({"error": {"code": 400, "message": "Provider returned error",
            "metadata": {"provider_name": "Acme",
                "raw": "{\"error\": {\"message\": \"max_tokens is too large\"}}"}}});
        for status in [StatusCode::OK, StatusCode::BAD_REQUEST] {
            let (base, _) = fake_openrouter(status, error.clone()).await;
            let e = gateway(&base).chat(&request()).await.unwrap_err();
            assert_eq!(
                e.in_full(),
                "OpenRouter returned 400: Provider returned error (Acme: max_tokens is too large)"
            );
            assert_eq!(
                e.to_string(),
                "OpenRouter returned 400: Provider returned error",
                "logged without the provider's words, which may quote the request"
            );
        }
        // Also next to an empty list of choices.
        let both = json!({"model": "m", "choices": [], "error": {"code": 400, "message": "No"}});
        let (base, _) = fake_openrouter(StatusCode::OK, both).await;
        let e = gateway(&base).chat(&request()).await.unwrap_err();
        assert_eq!(e.in_full(), "OpenRouter returned 400: No");
        let long = json!({"message": "No", "metadata": {"raw": "é".repeat(1000)}});
        assert!(upstream(400, &long).in_full().chars().count() < 350);
    }

    /// A call that takes long may say so, past the gateway's own timeout.
    #[tokio::test]
    async fn a_request_may_have_a_longer_timeout() {
        let app = Router::new().route(
            "/api/v1/chat/completions",
            post(|| async {
                tokio::time::sleep(Duration::from_millis(400)).await;
                Json(json!({"model": "m", "choices": [{"message": {"role": "assistant", "content": "ok"}}]}))
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}/api/v1", listener.local_addr().unwrap());
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let g = Gateway::new(&base, SecretString::from("k"), Duration::from_millis(100)).unwrap();
        assert!(g.chat(&request()).await.is_err());
        let patient = ChatRequest {
            timeout: Some(Duration::from_secs(10)),
            ..request()
        };
        assert!(g.chat(&patient).await.is_ok());
    }

    /// A stream that sends `pieces` chunks, one every 60 ms, then hangs or ends.
    async fn slow_stream(pieces: usize, hangs: bool) -> String {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}/api/v1", listener.local_addr().unwrap());
        tokio::spawn(async move {
            let (mut s, _) = listener.accept().await.unwrap();
            let _ = s.read(&mut [0; 4096]).await;
            let head = "HTTP/1.1 200 OK\r\ncontent-type: text/event-stream\r\n\r\n";
            s.write_all(head.as_bytes()).await.unwrap();
            let piece = r#"data: {"model":"m","choices":[{"delta":{"content":"a"}}]}"#;
            for _ in 0..pieces {
                tokio::time::sleep(Duration::from_millis(60)).await;
                s.write_all(format!("{piece}\n\n").as_bytes())
                    .await
                    .unwrap();
            }
            if hangs {
                std::future::pending::<()>().await;
            }
            s.write_all(b"data: [DONE]\n\n").await.unwrap();
        });
        base
    }

    /// With a timeout of its own, a stream may go on for as long as that,
    /// past the gateway's, but not go silent for longer than the gateway's.
    #[tokio::test]
    async fn a_long_stream_goes_on_while_it_isnt_silent() {
        let patient = ChatRequest {
            timeout: Some(Duration::from_secs(20)),
            ..request()
        };
        let g = |base: &str| {
            Gateway::new(base, SecretString::from("k"), Duration::from_millis(400)).unwrap()
        };
        let r = g(&slow_stream(10, false).await)
            .chat_stream(&patient, &|_| ())
            .await
            .unwrap();
        assert_eq!(r.choices[0].message.content.as_deref(), Some("aaaaaaaaaa"));
        let r = g(&slow_stream(2, true).await)
            .chat_stream(&patient, &|_| ())
            .await;
        assert!(matches!(r, Err(GatewayError::Stalled)), "{r:?}");
    }

    #[tokio::test]
    async fn a_refused_length_is_asked_for_shorter() {
        let ok = || {
            (
                StatusCode::OK,
                json!({"model": "m", "choices": [{"message": {"role": "assistant", "content": "ok"}}]}),
            )
        };
        let long = ChatRequest {
            max_tokens: Some(64),
            less_tokens: vec![32, 4],
            ..request()
        };
        let too_long = (
            StatusCode::BAD_REQUEST,
            json!({"error": {"code": 400, "message": "too long"}}),
        );
        let (base, seen) =
            fake_openrouter_seq(vec![no_zdr_endpoint(), too_long.clone(), ok()]).await;
        // With no retries to spend: this isn't one.
        let never = RetryPolicy {
            max_retries: 0,
            ..RetryPolicy::default()
        };
        gateway(&base).with_retry(never).chat(&long).await.unwrap();
        let asked: Vec<Value> = seen
            .0
            .lock()
            .unwrap()
            .iter()
            .map(|(_, b)| b["max_tokens"].clone())
            .collect();
        assert_eq!(asked, [64, 32, 4]);
        assert!(seen.0.lock().unwrap()[0].1.get("less_tokens").is_none());

        // Streamed too; and with nothing smaller left, it is the error it is.
        let broke = (
            StatusCode::PAYMENT_REQUIRED,
            json!({"error": {"code": 402, "message": "can only afford 40"}}),
        );
        let (base, seen) = fake_openrouter_seq(vec![broke, too_long]).await;
        let r = gateway(&base).chat_stream(&long, &|_| ()).await;
        assert!(matches!(r, Err(GatewayError::Upstream { status: 400, .. })));
        assert_eq!(seen.0.lock().unwrap().len(), 3);
    }

    /// No endpoint at any length is one that is away, not one that is too short.
    #[tokio::test]
    async fn after_an_outage_the_full_length_is_asked_for() {
        let ok = (
            StatusCode::OK,
            json!({"model": "m", "choices": [{"message": {"role": "assistant", "content": "ok"}}]}),
        );
        let (base, seen) =
            fake_openrouter_seq(vec![no_zdr_endpoint(), no_zdr_endpoint(), ok]).await;
        let long = ChatRequest {
            max_tokens: Some(64),
            less_tokens: vec![4],
            ..request()
        };
        gateway(&base).chat(&long).await.unwrap();
        let seen = seen.0.lock().unwrap();
        let asked: Vec<&Value> = seen.iter().map(|(_, b)| &b["max_tokens"]).collect();
        assert_eq!(asked, [64, 4, 64]);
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
            plugins: Vec::new(),
            cache_control: None,
            timeout: None,
            less_tokens: Vec::new(),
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

    fn recording() -> TranscriptionRequest {
        TranscriptionRequest {
            model: "some/stt".into(),
            audio: b"RIFF....WAVE".to_vec(),
            format: "wav".into(),
        }
    }

    #[tokio::test]
    async fn a_transcription_carries_zdr_policy() {
        let (base, seen) = fake_openrouter(
            StatusCode::OK,
            json!({"text": "Hello there.", "usage": {"seconds": 1.5, "cost": 0.0002}}),
        )
        .await;
        let t = gateway(&base).transcribe(&recording()).await.unwrap();
        assert_eq!(t.text, "Hello there.");
        assert_eq!(t.usage.unwrap().cost, Some(0.0002));

        let seen = seen.0.lock().unwrap();
        let (headers, body) = &seen[0];
        assert_eq!(
            body,
            &json!({
                "model": "some/stt",
                "input_audio": {"data": "UklGRi4uLi5XQVZF", "format": "wav"},
                "provider": {"zdr": true, "data_collection": "deny"},
            })
        );
        assert_eq!(headers["authorization"], "Bearer sk-test");
    }

    #[tokio::test]
    async fn a_transcription_with_no_zdr_endpoint_fails_closed() {
        let (base, seen) = fake_openrouter_seq(vec![no_zdr_endpoint()]).await;
        let err = gateway(&base).transcribe(&recording()).await.unwrap_err();
        assert!(matches!(err, GatewayError::Upstream { status: 404, .. }));
        let seen = seen.0.lock().unwrap();
        assert_eq!(seen.len(), 6);
        assert!(
            seen.iter()
                .all(|(_, b)| b["provider"] == json!({"zdr": true, "data_collection": "deny"}))
        );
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
                ..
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

    /// OpenRouter's stream for an answer that thinks aloud, then calls a
    /// tool with its arguments split across chunks, then reports usage.
    const STREAM: &str = ": OPENROUTER PROCESSING\n\n\
data: {\"id\":\"g1\",\"model\":\"m/x\",\"provider\":\"P\",\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"Let me \"}}]}\n\n\
data: {\"choices\":[{\"delta\":{\"content\":\"check.\"}}]}\n\n\
data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"run_python\",\"arguments\":\"{\\\"co\"}}]}}]}\n\n\
data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"de\\\": \\\"1\\\"}\"}}]},\"finish_reason\":\"tool_calls\",\"native_finish_reason\":\"tool_use\"}]}\n\n\
data: {\"choices\":[],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":5,\"cost\":0.002}}\n\n\
data: [DONE]\n\n";

    #[test]
    fn a_stream_assembles_into_the_response_it_stands_for() {
        let mut a = StreamAssembler::default();
        let mut text = Vec::new();
        for line in STREAM.lines() {
            for piece in a.line(line).unwrap() {
                match piece {
                    Piece::Text(t) => text.push(t),
                    Piece::Reasoning(_) => {}
                    Piece::Done => break,
                }
            }
        }
        assert_eq!(text, ["Let me ", "check."]);
        let r = a.finish().unwrap();
        assert_eq!(
            (r.model.as_str(), r.provider.as_deref()),
            ("m/x", Some("P"))
        );
        let m = &r.choices[0].message;
        assert_eq!(m.content.as_deref(), Some("Let me check."));
        let calls = m.tool_calls.as_ref().unwrap();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].id, "c1");
        assert_eq!(calls[0].function.name, "run_python");
        assert_eq!(calls[0].function.arguments, r#"{"code": "1"}"#);
        assert_eq!(r.choices[0].finish_reason.as_deref(), Some("tool_calls"));
        assert_eq!(
            r.choices[0].native_finish_reason.as_deref(),
            Some("tool_use")
        );
        let u = r.usage.unwrap();
        assert_eq!(
            (u.prompt_tokens, u.completion_tokens, u.cost),
            (7, 5, Some(0.002))
        );
    }

    #[test]
    fn reasoning_is_rebuilt_from_its_pieces() {
        let mut a = StreamAssembler::default();
        for line in [
            r#"data: {"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","index":0,"text":"First "}]}}]}"#,
            r#"data: {"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","index":0,"text":"think.","signature":null}]}}]}"#,
            r#"data: {"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","index":0,"signature":"sig"},{"type":"reasoning.encrypted","index":1,"data":"abc"}]}}]}"#,
            r#"data: {"choices":[{"delta":{"content":"Hi"}}]}"#,
        ] {
            a.line(line).unwrap();
        }
        let m = &a.finish().unwrap().choices[0].message;
        assert_eq!(
            m.reasoning_details,
            Some(json!([
                {"type": "reasoning.text", "index": 0, "text": "First think.", "signature": "sig"},
                {"type": "reasoning.encrypted", "index": 1, "data": "abc"}
            ]))
        );
        assert_eq!(m.content.as_deref(), Some("Hi"));
        // In words: the text pieces, never the encrypted data.
        assert_eq!(m.reasoning.as_deref(), Some("First think."));
    }

    /// Some models number a summary and its encrypted form the same: they
    /// stay two entries, or the model gets neither back as it sent it.
    #[test]
    fn reasoning_of_two_kinds_under_one_index_stays_apart() {
        let mut a = StreamAssembler::default();
        for line in [
            r#"data: {"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.summary","index":0,"summary":"Sum "}]}}]}"#,
            r#"data: {"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.summary","index":0,"summary":"the rows."}]}}]}"#,
            r#"data: {"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.summary","index":1,"summary":"Then more."}]}}]}"#,
            r#"data: {"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.encrypted","index":0,"id":"rs_1","data":"abc"}]}}]}"#,
        ] {
            a.line(line).unwrap();
        }
        assert_eq!(
            a.finish().unwrap().choices[0].message.reasoning_details,
            Some(json!([
                {"type": "reasoning.summary", "index": 0, "summary": "Sum the rows."},
                {"type": "reasoning.summary", "index": 1, "summary": "Then more."},
                {"type": "reasoning.encrypted", "index": 0, "id": "rs_1", "data": "abc"}
            ]))
        );
    }

    #[test]
    fn reasoning_in_words_streams_as_its_own_pieces() {
        let mut a = StreamAssembler::default();
        let first = a
            .line(r#"data: {"choices":[{"delta":{"reasoning":"Sum the ","reasoning_details":[{"type":"reasoning.text","index":0,"text":"Sum the "}]}}]}"#)
            .unwrap();
        assert_eq!(first, [Piece::Reasoning("Sum the ".into())]);
        let second = a
            .line(r#"data: {"choices":[{"delta":{"reasoning":"rows.","content":"It's 4."}}]}"#)
            .unwrap();
        assert_eq!(
            second,
            [
                Piece::Reasoning("rows.".into()),
                Piece::Text("It's 4.".into())
            ]
        );
        // Summary-only models: the summary is what there is to read.
        let summary = a
            .line(r#"data: {"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.summary","index":1,"summary":" Checked."}]}}]}"#)
            .unwrap();
        assert_eq!(summary, [Piece::Reasoning(" Checked.".into())]);
        let m = a.finish().unwrap().choices.remove(0).message;
        assert_eq!(m.reasoning.as_deref(), Some("Sum the rows. Checked."));
        assert_eq!(
            readable_reasoning(Some(
                &json!([{"type": "reasoning.summary", "summary": "A"}, {"type": "reasoning.encrypted", "data": "x"}, {"type": "reasoning.text", "text": "B"}])
            )),
            Some("A\n\nB".into())
        );
        assert_eq!(
            readable_reasoning(Some(&json!([{"type": "reasoning.encrypted", "data": "x"}]))),
            None
        );
    }

    #[test]
    fn an_error_mid_stream_ends_it_and_nothing_is_empty() {
        let mut a = StreamAssembler::default();
        let e = a
            .line(r#"data: {"error":{"code":502,"message":"provider went away"}}"#)
            .unwrap_err();
        assert!(matches!(e, GatewayError::Upstream { status: 502, .. }));
        assert!(matches!(
            StreamAssembler::default().finish(),
            Err(GatewayError::Empty)
        ));
    }

    #[tokio::test]
    async fn a_streamed_call_hands_over_text_as_it_comes() {
        let seen = Seen::default();
        let app = Router::new()
            .route(
                "/api/v1/chat/completions",
                post(
                    |State(seen): State<Seen>, headers: HeaderMap, Json(body): Json<Value>| async move {
                        seen.0.lock().unwrap().push((headers, body));
                        ([(axum::http::header::CONTENT_TYPE, "text/event-stream")], STREAM)
                    },
                ),
            )
            .with_state(seen.clone());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let g = Gateway::new(
            &format!("http://{addr}/api/v1"),
            SecretString::from("k"),
            Duration::from_secs(5),
        )
        .unwrap();
        let req = ChatRequest {
            model: "m/x".into(),
            messages: vec![Message::user("hi")],
            tools: vec![],
            max_tokens: None,
            temperature: None,
            reasoning: None,
            plugins: Vec::new(),
            cache_control: None,
            timeout: None,
            less_tokens: Vec::new(),
        };
        let got = Mutex::new(String::new());
        let r = g
            .chat_stream(&req, &|t: Streamed<'_>| {
                if let Streamed::Text(t) = t {
                    got.lock().unwrap().push_str(t)
                }
            })
            .await
            .unwrap();
        assert_eq!(got.into_inner().unwrap(), "Let me check.");
        assert_eq!(
            r.choices[0].message.content.as_deref(),
            Some("Let me check.")
        );
        let sent = seen.0.lock().unwrap()[0].1.clone();
        assert_eq!(sent["stream"], true);
        assert_eq!(sent["usage"]["include"], true);
    }
}
