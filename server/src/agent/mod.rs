//! The agent loop (doc 04): one chat turn is model call, tool calls, results
//! back to the model, until it answers or a limit stops it.
//!
//! Limits per turn: rounds (model calls), wall-clock time and cost. When one
//! is hit the turn ends cleanly: every tool call the model made gets a
//! result (possibly "not run"), so the returned messages are always a valid
//! history for the next turn.
//!
//! Logs carry tool names, timings and counts, never arguments or results.

pub mod ask_tool;
pub mod calendar_tools;
pub mod chart_tool;
pub mod check_tools;
pub mod compaction;
mod doc_sections;
pub mod document_tools;
pub mod finance_tools;
pub mod lenient;
pub mod memory_tools;
pub mod notes_tools;
pub mod notify_tool;
pub mod prompt;
pub mod python_tool;
pub mod read_file;
pub mod replaces;
pub mod search_tools;
pub mod skill_tools;
pub mod skills;
pub mod task_tools;
pub mod time_tool;
pub mod title;
pub mod tools;
pub mod web_read;
pub mod web_search;

use std::{sync::Arc, time::Duration};

use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::time::Instant;

use crate::{
    gateway::{
        CacheControl, ChatRequest, ChatResponse, Gateway, GatewayError, Message, OnText, Reasoning,
        Streamed, ToolCall, Transcript, TranscriptionRequest, Usage,
    },
    python::File,
};
use tools::{BoxFuture, Kind, Registry, ToolError, TurnContext};

/// Anything that answers chat requests: the gateway, or a fake in tests.
pub trait ChatModel: Send + Sync {
    fn chat<'a>(
        &'a self,
        request: &'a ChatRequest,
    ) -> BoxFuture<'a, Result<ChatResponse, GatewayError>>;

    /// The same call, with the answer's text handed to `on_text` as it is
    /// written. Without streaming, the whole text arrives at once.
    fn chat_stream<'a>(
        &'a self,
        request: &'a ChatRequest,
        on_text: OnText<'a>,
    ) -> BoxFuture<'a, Result<ChatResponse, GatewayError>> {
        Box::pin(async move {
            let response = self.chat(request).await?;
            if let Some(m) = response.choices.first().map(|c| &c.message) {
                if let Some(r) = m.reasoning.as_deref().filter(|t| !t.is_empty()) {
                    on_text(Streamed::Reasoning(r));
                }
                if let Some(t) = m.content.as_deref().filter(|t| !t.is_empty()) {
                    on_text(Streamed::Text(t));
                }
            }
            Ok(response)
        })
    }
}

impl ChatModel for Gateway {
    fn chat<'a>(
        &'a self,
        request: &'a ChatRequest,
    ) -> BoxFuture<'a, Result<ChatResponse, GatewayError>> {
        Box::pin(Gateway::chat(self, request))
    }

    fn chat_stream<'a>(
        &'a self,
        request: &'a ChatRequest,
        on_text: OnText<'a>,
    ) -> BoxFuture<'a, Result<ChatResponse, GatewayError>> {
        Box::pin(Gateway::chat_stream(self, request, on_text))
    }
}

/// Anything that writes out recordings: the gateway, or a fake in tests.
pub trait SpeechModel: Send + Sync {
    fn transcribe<'a>(
        &'a self,
        request: &'a TranscriptionRequest,
    ) -> BoxFuture<'a, Result<Transcript, GatewayError>>;
}

impl SpeechModel for Gateway {
    fn transcribe<'a>(
        &'a self,
        request: &'a TranscriptionRequest,
    ) -> BoxFuture<'a, Result<Transcript, GatewayError>> {
        Box::pin(Gateway::transcribe(self, request))
    }
}

/// What a turn is doing, as it does it, for a phone that watches it live.
/// The finished [`Turn`] is the record; these only show the way there.
#[derive(Debug, Clone, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum TurnEvent {
    /// A model call starts: text from here on belongs to this round.
    Round {
        round: u32,
        /// Names the turn to a phone with another message for it (see
        /// [`tools::MakeWay`]); None when nothing can cut it short.
        #[serde(skip_serializing_if = "Option::is_none")]
        turn: Option<i64>,
        /// Whether that turn can be stopped outright (see [`tools::MakeWay::stop`]):
        /// a phone offers it only then, as a server from before it can't.
        #[serde(skip_serializing_if = "std::ops::Not::not")]
        stoppable: bool,
    },
    /// The model's reasoning (or a summary of it), as it reasons.
    Reasoning { round: u32, text: String },
    /// Text the model wrote. If the round goes on to call tools, it was
    /// thinking out loud; otherwise it is the answer.
    Text { round: u32, text: String },
    /// A tool call is about to run.
    ToolStart {
        round: u32,
        call_id: String,
        tool: String,
        arguments: serde_json::Value,
    },
    /// A tool call finished; `result` is what went back to the model.
    ToolEnd {
        #[serde(flatten)]
        step: TraceStep,
        result: String,
    },
}

/// Where a turn's events go.
pub type EventSink = Arc<dyn Fn(TurnEvent) + Send + Sync>;

#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields, default)]
pub struct AgentConfig {
    /// Model that names new conversations; the chat model if None. Set
    /// from the phone's settings, not the config file.
    #[serde(skip)]
    pub title_model: Option<String>,
    /// Reasoning effort for chat turns and for titles; each model's own
    /// default if None. Set from the phone, like the models.
    #[serde(skip)]
    pub chat_reasoning: Option<String>,
    #[serde(skip)]
    pub title_reasoning: Option<String>,
    /// Model that runs web searches; the title model if None (then the
    /// chat model). Set from the phone.
    #[serde(skip)]
    pub search_model: Option<String>,
    /// Model that summarizes long conversations; the title model if None
    /// (then the chat model). Set from the phone, like its level.
    #[serde(skip)]
    pub compaction_model: Option<String>,
    #[serde(skip)]
    pub compaction_reasoning: Option<String>,
    /// Conversations longer than this many tokens are compacted; 0 never.
    /// Set from the phone.
    #[serde(skip, default = "default_compaction_tokens")]
    pub compaction_tokens: u64,
    /// The user's main currency, for the finance skill. Set from the phone.
    #[serde(skip, default = "default_currency")]
    pub currency: String,
    /// The user's time zone, which the dates and times the model sees are
    /// in. Set from the phone.
    #[serde(skip)]
    pub zone: crate::clock::Zone,
    /// The engine OpenRouter's web search uses: `exa` (default), `auto`,
    /// `native`, `parallel` or `perplexity`.
    pub search_engine: String,
    /// Results per search (1 to 15).
    pub search_max_results: u32,
    /// Model calls per turn.
    pub max_rounds: u32,
    /// After this many model calls the model is told how many are left and
    /// asked to wrap up. 0, or `max_rounds` or more: never.
    pub note_rounds: u32,
    /// The app watches for a lost answer a little longer than the default
    /// (`WatchTries` in Chats.kt): raise the two together.
    pub max_turn_secs: u64,
    /// Stop once a turn has cost this much (USD, as OpenRouter reports it).
    pub max_cost_usd: f64,
    /// Stop once a turn has used this many tokens (prompt + completion,
    /// all calls): the budget that still works when cost isn't reported.
    pub max_turn_tokens: u64,
    /// Per model call.
    pub max_tokens: u32,
    pub temperature: Option<f32>,
    /// Longer tool results are cut before they reach the model.
    pub max_tool_result_chars: usize,
}

fn default_compaction_tokens() -> u64 {
    crate::settings::DEFAULT_COMPACTION_TOKENS
}

fn default_currency() -> String {
    crate::settings::DEFAULT_CURRENCY.into()
}

impl Default for AgentConfig {
    fn default() -> Self {
        Self {
            zone: Default::default(),
            title_model: None,
            chat_reasoning: None,
            title_reasoning: None,
            search_model: None,
            compaction_model: None,
            compaction_reasoning: None,
            compaction_tokens: default_compaction_tokens(),
            currency: default_currency(),
            search_engine: "exa".into(),
            search_max_results: 5,
            max_rounds: 50,
            note_rounds: 30,
            max_turn_secs: 900,
            max_cost_usd: 0.50,
            max_turn_tokens: 1_500_000,
            max_tokens: 4096,
            temperature: None,
            max_tool_result_chars: 20_000,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum StopReason {
    /// The model answered.
    Done,
    /// The model answered with nothing (no text, no tool calls), e.g. a
    /// reasoning model that ran out of tokens. Not stored: an empty
    /// assistant message would make providers reject the next turn.
    Empty,
    MaxRounds,
    Budget,
    Timeout,
    /// The user wrote meanwhile: the turn ended after the round it was on,
    /// so their message goes in now (see [`tools::TurnContext::make_way`]).
    Interrupted,
    /// The user pressed stop: the turn ended there, keeping what it had
    /// done and written. A tool that was running finished first.
    Stopped,
}

/// Why an answer came back empty, as far as the provider says.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EmptyWhy {
    /// The model refused, or the provider's filter stopped it.
    Blocked,
    /// It used all its tokens before answering, usually on reasoning.
    Length,
    /// Nothing that explains it.
    Unclear,
}

/// An answer with nothing in it: stored with its turn and shown to the
/// user, never sent to the model.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct EmptyAnswer {
    pub why: EmptyWhy,
    /// As OpenRouter and the provider gave them.
    pub finish_reason: Option<String>,
    pub native_finish_reason: Option<String>,
    /// What the model reasoned before it stopped.
    pub reasoning: Option<String>,
}

impl EmptyAnswer {
    fn new(finish: Option<String>, native: Option<String>, reasoning: Option<String>) -> Self {
        // Providers differ in case and wording: `SAFETY`, `refusal`, `max_tokens`.
        let said = |words: &[&str]| {
            [&finish, &native].into_iter().flatten().any(|r| {
                let r = r.to_ascii_lowercase();
                words.iter().any(|w| r.contains(w))
            })
        };
        let why = if said(&[
            "content_filter",
            "refusal",
            "safety",
            "prohibited",
            "blocklist",
            "recitation",
            "spii",
        ]) {
            EmptyWhy::Blocked
        } else if said(&["length", "max_tokens", "max_output_tokens"]) {
            EmptyWhy::Length
        } else {
            EmptyWhy::Unclear
        };
        Self {
            why,
            finish_reason: finish,
            native_finish_reason: native,
            reasoning,
        }
    }
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct TurnUsage {
    pub model_calls: u32,
    pub prompt_tokens: u64,
    pub completion_tokens: u64,
    pub cost_usd: f64,
    /// Of `prompt_tokens`, those read from the provider's cache, and those
    /// written to it.
    pub cached_tokens: u64,
    pub cache_write_tokens: u64,
    /// How long the conversation was on the turn's last chat call: its
    /// prompt plus its answer, which the next turn sends again. What
    /// compaction is measured against.
    pub context_tokens: u64,
}

impl TurnUsage {
    /// Count one model call.
    pub fn add(&mut self, u: Option<&Usage>) {
        self.model_calls += 1;
        if let Some(u) = u {
            self.prompt_tokens += u.prompt_tokens;
            self.cached_tokens += u.cached_tokens();
            self.cache_write_tokens += u.cache_write_tokens();
            self.completion_tokens += u.completion_tokens;
            self.cost_usd += u.cost.unwrap_or(0.0);
        }
    }
}

/// One tool call, for the app's trace view.
#[derive(Debug, Clone, Serialize)]
pub struct TraceStep {
    pub round: u32,
    pub call_id: String,
    pub tool: String,
    pub arguments: serde_json::Value,
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    pub duration_ms: u64,
}

#[derive(Debug, Serialize)]
pub struct Turn {
    /// Messages this turn added after the caller's history: the model's
    /// messages and the tool results. Append them to continue the
    /// conversation.
    pub messages: Vec<Message>,
    /// The final answer, when the model gave one.
    pub reply: Option<String>,
    pub stop: StopReason,
    /// With [`StopReason::Empty`]: what is known about it.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub empty: Option<EmptyAnswer>,
    pub trace: Vec<TraceStep>,
    pub usage: TurnUsage,
    /// Files written during this turn.
    #[serde(skip)]
    pub files: Vec<File>,
    /// Skills loaded during this turn, stored with the conversation.
    #[serde(skip)]
    pub skills_loaded: Vec<String>,
    /// Changes proposed during this turn, stored for the user to review.
    #[serde(skip)]
    pub proposals: Vec<crate::proposals::Proposed>,
    /// Versions of memories this turn wrote.
    #[serde(skip)]
    pub memory_versions: Vec<i64>,
    /// Versions of the user's skills this turn wrote.
    #[serde(skip)]
    pub skill_versions: Vec<i64>,
    /// What the model read and wrote of its memories and skills, for what it knows.
    #[serde(skip)]
    pub seen: Vec<crate::notes::Seen>,
    /// What the file reader found during this turn, kept with the conversation.
    #[serde(skip)]
    pub file_texts: Vec<read_file::FileText>,
}

#[derive(Debug, thiserror::Error)]
pub enum AgentError {
    #[error("bad history: {0}")]
    BadHistory(&'static str),
    #[error(transparent)]
    Model(#[from] GatewayError),
}

pub struct Agent {
    model: Arc<dyn ChatModel>,
    model_id: String,
    tools: Registry,
    cfg: AgentConfig,
    /// Skills whose tools are all here, so the model can load them.
    skills: Vec<&'static skills::Skill>,
    /// Writes out dictated messages, with its model id; None until the
    /// phone picks a transcription model.
    speech: Option<(Arc<dyn SpeechModel>, String)>,
}

impl Agent {
    pub fn new(
        model: Arc<dyn ChatModel>,
        model_id: String,
        mut tools: Registry,
        cfg: AgentConfig,
    ) -> Self {
        let skills: Vec<&'static skills::Skill> = skills::catalog()
            .iter()
            .filter(|s| {
                let missing: Vec<_> = s.tools.iter().filter(|t| tools.get(t).is_none()).collect();
                if !missing.is_empty() {
                    tracing::warn!(
                        skill = s.name,
                        ?missing,
                        "skill disabled: its tools aren't here"
                    );
                }
                missing.is_empty()
            })
            .collect();
        // The user's skills load like Nuo's own, so load_skill is here too
        // when the model can write them.
        if !skills.is_empty() || tools.get(skill_tools::WRITE).is_some() {
            tools.register(Arc::new(
                skills::LoadSkill::new(skills.clone())
                    .with_currency(&cfg.currency)
                    .with_user_skills(tools.get(skill_tools::WRITE).is_some()),
            ));
        }
        Self {
            model,
            model_id,
            tools,
            cfg,
            skills,
            speech: None,
        }
    }

    /// Dictation, through `speech` with the model `model_id`.
    pub fn with_speech(mut self, speech: Arc<dyn SpeechModel>, model_id: String) -> Self {
        self.speech = Some((speech, model_id));
        self
    }

    /// The model dictation uses, if one is chosen.
    pub fn transcription_model_id(&self) -> Option<&str> {
        self.speech.as_ref().map(|(_, id)| id.as_str())
    }

    /// Write out a recording; None when no transcription model is chosen.
    pub async fn transcribe(
        &self,
        audio: Vec<u8>,
        format: &str,
    ) -> Option<Result<Transcript, GatewayError>> {
        let (speech, model) = self.speech.as_ref()?;
        let request = TranscriptionRequest {
            model: model.clone(),
            audio,
            format: format.to_string(),
        };
        Some(speech.transcribe(&request).await)
    }

    /// The skill a tool belongs to, if any: such a tool is offered only
    /// once its skill is loaded.
    fn skill_of(tool: &str) -> Option<&'static str> {
        skills::catalog()
            .iter()
            .find(|s| s.tools.contains(&tool))
            .map(|s| s.name)
    }

    /// Whether the model may call `tool` now, with `loaded` skills, in
    /// this kind of conversation.
    fn offered(&self, tool: &str, loaded: &std::collections::BTreeSet<String>, kind: Kind) -> bool {
        if !self.placed(tool, kind) {
            return false;
        }
        match Self::skill_of(tool) {
            None => true,
            Some(skill) => loaded.contains(skill),
        }
    }

    /// Whether `tool` belongs in this kind of conversation.
    fn placed(&self, tool: &str, kind: Kind) -> bool {
        kind.has_tool(tool, Self::skill_of(tool))
            && self.tools.get(tool).is_none_or(|t| {
                (kind == Kind::Main || !t.main_only()) && !(kind == Kind::Thread && t.needs_user())
            })
    }

    /// The longest a turn may run.
    pub fn max_turn(&self) -> std::time::Duration {
        std::time::Duration::from_secs(self.cfg.max_turn_secs)
    }

    /// The user's time zone (see `clock`).
    pub fn zone(&self) -> crate::clock::Zone {
        self.cfg.zone
    }

    pub fn model_id(&self) -> &str {
        &self.model_id
    }

    /// `max_tokens` for a chat call, and the smaller ones to ask for if that
    /// is refused. Reasoning counts against it, and many models reason with
    /// no level set, so there is room for it unless the level is "none". For
    /// models that take a thinking budget, OpenRouter makes the level a share
    /// of this (high is about 80%). `more`: that wasn't enough.
    fn max_tokens(&self, more: bool) -> (u32, Vec<u32>) {
        let least = self.cfg.max_tokens;
        let sizes = match (self.cfg.chat_reasoning.as_deref(), more) {
            (Some("none"), false) => vec![],
            (Some("none"), true) | (None, false) => vec![MAX_TOKENS_ROOM],
            (None, true) => vec![MAX_TOKENS_MORE, MAX_TOKENS_ROOM],
            (Some(_), false) => vec![MAX_TOKENS_ROOM, MAX_TOKENS_REASONING],
            (Some(_), true) => vec![MAX_TOKENS_MORE, MAX_TOKENS_ROOM, MAX_TOKENS_REASONING],
        };
        let mut sizes: Vec<u32> = sizes.into_iter().filter(|s| *s > least).collect();
        sizes.push(least);
        let first = sizes.remove(0);
        (first, sizes)
    }

    /// The model that names conversations.
    pub fn title_model_id(&self) -> &str {
        self.cfg.title_model.as_deref().unwrap_or(&self.model_id)
    }

    /// The model that runs web searches.
    pub fn search_model_id(&self) -> &str {
        self.cfg
            .search_model
            .as_deref()
            .unwrap_or_else(|| self.title_model_id())
    }

    /// The model that summarizes long conversations.
    pub fn compaction_model_id(&self) -> &str {
        self.cfg
            .compaction_model
            .as_deref()
            .unwrap_or_else(|| self.title_model_id())
    }

    /// Conversations at least this long (in tokens) are compacted; 0 never.
    pub fn compaction_tokens(&self) -> u64 {
        self.cfg.compaction_tokens
    }

    pub fn tool_names(&self) -> Vec<&'static str> {
        self.tools.names()
    }

    /// The system prompt a conversation starting `today` gets, with these
    /// memories and user's skills, in this kind of conversation:
    /// rendered on its first turn and replayed as it was (see `notes`)
    /// until an update of its instructions or a compaction renders it again.
    pub fn system_prompt(
        &self,
        today: &str,
        memories: &[crate::memory::Memory],
        user_skills: &[crate::user_skills::UserSkill],
        kind: Kind,
    ) -> String {
        let base = self.base_tools(kind);
        let skills = self.skills_in(kind);
        prompt::system_prompt(today, &base, &skills, memories, user_skills, kind)
    }

    /// Changes when the instructions [`Agent::system_prompt`] renders do,
    /// not with the date, the memories or the user's skills.
    pub fn instructions_digest(&self, kind: Kind) -> String {
        prompt::instructions_digest(&self.base_tools(kind), &self.skills_in(kind), kind)
    }

    /// Nuo's own skills the model can load in this kind of conversation.
    fn skills_in(&self, kind: Kind) -> Vec<&'static skills::Skill> {
        let here = |s: &&&'static skills::Skill| kind.has_skill(s.name);
        self.skills.iter().filter(here).copied().collect()
    }

    /// The tools offered from the start, without loading a skill.
    fn base_tools(&self, kind: Kind) -> Vec<&'static str> {
        self.tools
            .names()
            .into_iter()
            .filter(|t| Self::skill_of(t).is_none())
            .filter(|t| self.placed(t, kind))
            .collect()
    }

    /// The skills the model can load here.
    pub fn skill_names(&self) -> Vec<&'static str> {
        self.skills.iter().map(|s| s.name).collect()
    }

    /// Run one turn. `history` is the conversation so far, ending with the
    /// user's new message; the system prompt is the server's, never the
    /// caller's. `workspace` holds the conversation's files so far, which
    /// scripts can read; the turn returns only files it wrote.
    pub async fn run_turn(
        &self,
        history: Vec<Message>,
        ctx: impl Into<TurnContext>,
    ) -> Result<Turn, AgentError> {
        self.run_turn_live(history, ctx, None).await
    }

    /// [`Agent::run_turn`], telling `events` what happens as it happens:
    /// the model's text as it is written, and each tool call.
    pub async fn run_turn_live(
        &self,
        history: Vec<Message>,
        ctx: impl Into<TurnContext>,
        events: Option<EventSink>,
    ) -> Result<Turn, AgentError> {
        let mut ctx: TurnContext = ctx.into();
        // Skills stored with the conversation that this server no longer
        // has are dropped: their tools can't be offered.
        let kind = ctx.kind;
        ctx.skills
            .retain(|s| kind.has_skill(s) && self.skills.iter().any(|k| k.name == s));
        let emit = |e: TurnEvent| {
            if let Some(sink) = &events {
                sink(e)
            }
        };
        validate_history(&history)?;
        let deadline = Instant::now() + Duration::from_secs(self.cfg.max_turn_secs);
        let mut messages = Vec::with_capacity(history.len() + 8);
        let system = match ctx.system_prompt.take() {
            Some(p) => p,
            None => self.system_prompt(
                &prompt::today(ctx.zone),
                &ctx.memories,
                &ctx.user_skills,
                ctx.kind,
            ),
        };
        messages.push(Message::system(system));
        messages.extend(self.replayable(history, &ctx.skills, ctx.kind));
        let first_new = messages.len();

        let mut trace = Vec::new();
        let mut usage = TurnUsage::default();
        let mut round = 0;
        let mut note_at = None;
        // The first empty answer of the turn that asking again may mend: done once.
        let mut retried: Option<EmptyAnswer> = None;
        // The call under way is that second try.
        let mut asking_again = false;
        // An answer ran out of tokens: the rest of the turn gets more.
        let mut more_room = false;
        let mut empty = None;
        // Cost when the provider reports it; tokens as a backstop when
        // it doesn't (a missing cost counts as 0).
        let over_budget = |u: &TurnUsage| {
            u.cost_usd >= self.cfg.max_cost_usd
                || u.prompt_tokens + u.completion_tokens >= self.cfg.max_turn_tokens
        };

        let stop = loop {
            if round >= self.cfg.max_rounds {
                break StopReason::MaxRounds;
            }
            if round > 0 && round == self.cfg.note_rounds {
                note_at = Some(messages.len());
                messages.push(Message::user(rounds_note(round, self.cfg.max_rounds)));
            }
            round += 1;
            let (max_tokens, mut less_tokens) = self.max_tokens(more_room);
            if asking_again && more_room {
                // Less than this has just run out.
                less_tokens.clear();
            }
            let request = ChatRequest {
                model: self.model_id.clone(),
                messages: messages.clone(),
                // Again each round: a skill loaded in the last one adds its tools.
                tools: self.tools.specs(|t| self.offered(t, &ctx.skills, ctx.kind)),
                max_tokens: Some(max_tokens),
                temperature: self.cfg.temperature,
                reasoning: Reasoning::effort(self.cfg.chat_reasoning.as_deref()),
                plugins: Vec::new(),
                cache_control: CacheControl::for_model(&self.model_id),
                // The turn's own limit: a long answer streams for minutes.
                timeout: Some(self.max_turn()),
                less_tokens,
            };
            emit(TurnEvent::Round {
                round,
                turn: ctx.make_way.as_ref().map(|w| w.turn),
                stoppable: ctx.make_way.is_some(),
            });
            // What it has written so far, kept if the user stops it midway.
            let written = std::sync::Mutex::new((String::new(), String::new()));
            let on_text = |piece: Streamed<'_>| {
                {
                    let mut w = written.lock().unwrap();
                    match piece {
                        Streamed::Reasoning(t) => w.0.push_str(t),
                        Streamed::Text(t) => w.1.push_str(t),
                    }
                }
                emit(match piece {
                    Streamed::Reasoning(t) => TurnEvent::Reasoning {
                        round,
                        text: t.to_owned(),
                    },
                    Streamed::Text(t) => TurnEvent::Text {
                        round,
                        text: t.to_owned(),
                    },
                })
            };
            let stop = async {
                match &ctx.make_way {
                    Some(w) => w.until_stopped().await,
                    None => std::future::pending().await,
                }
            };
            let answered = tokio::select! {
                biased;
                () = stop => None,
                r = tokio::time::timeout_at(deadline, self.model.chat_stream(&request, &on_text)) => Some(r),
            };
            let response = match answered {
                Some(Ok(Ok(r))) => r,
                // A second try that fails leaves the turn as it was without
                // one: empty, and stored with all it had done.
                Some(failure) if asking_again => {
                    match failure {
                        Ok(Err(e)) => tracing::warn!(error = %e, "asking again failed"),
                        _ => tracing::warn!("asking again ran out of time"),
                    }
                    empty = retried.take();
                    break StopReason::Empty;
                }
                Some(Ok(Err(e))) => return Err(failed(e, &usage)),
                // The cut-off call may still be billed; it can't be counted.
                Some(Err(_)) => break StopReason::Timeout,
                // Nor here. What it had written stays, as far as it got.
                None => {
                    let (reasoning, text) = written.into_inner().unwrap();
                    if !text.trim().is_empty() {
                        let mut message = Message::assistant(text);
                        message.reasoning =
                            Some(reasoning.trim().to_owned()).filter(|r| !r.is_empty());
                        messages.push(message);
                    }
                    break StopReason::Stopped;
                }
            };
            let second_try = std::mem::take(&mut asking_again);
            usage.add(response.usage.as_ref());
            if let Some(u) = &response.usage {
                usage.context_tokens = u.prompt_tokens + u.completion_tokens;
            }
            let Some(choice) = response.choices.into_iter().next() else {
                return Err(failed(GatewayError::Empty, &usage));
            };
            let mut message = choice.message;
            message.role = "assistant".into();
            // Reasoning in words for the person: as given, or read out of the details.
            message.reasoning = message
                .reasoning
                .take()
                .map(|r| r.trim().to_owned())
                .filter(|r| !r.is_empty())
                .or_else(|| crate::gateway::readable_reasoning(message.reasoning_details.as_ref()));
            // `tool_calls: []` is stored and sent back next turn, and some
            // providers reject an empty list.
            if message.tool_calls.as_ref().is_some_and(Vec::is_empty) {
                message.tool_calls = None;
            }
            let calls = message.tool_calls.clone().unwrap_or_default();
            if calls.is_empty()
                && message
                    .content
                    .as_deref()
                    .is_none_or(|c| c.trim().is_empty())
            {
                let mut e = EmptyAnswer::new(
                    choice.finish_reason,
                    choice.native_finish_reason,
                    message.reasoning,
                );
                let may_help = match e.why {
                    EmptyWhy::Blocked => false,
                    EmptyWhy::Length => self.max_tokens(true).0 > max_tokens,
                    EmptyWhy::Unclear => true,
                };
                let again = may_help
                    && retried.is_none()
                    && round < self.cfg.max_rounds
                    && !over_budget(&usage)
                    // The user wrote meanwhile: their message goes first.
                    && !ctx
                        .make_way
                        .as_ref()
                        .is_some_and(|w| w.asked(std::time::Instant::now()));
                tracing::warn!(
                    why = ?e.why,
                    finish_reason = e.finish_reason.as_deref().unwrap_or("?"),
                    native_finish_reason = e.native_finish_reason.as_deref().unwrap_or("?"),
                    reasoned = e.reasoning.is_some(),
                    retrying = again,
                    "empty answer"
                );
                if again {
                    more_room = e.why == EmptyWhy::Length;
                    retried = Some(e);
                    asking_again = true;
                    continue;
                }
                // Only the two tries at one answer share their reasoning.
                if second_try {
                    e.reasoning = e.reasoning.or(retried.and_then(|r| r.reasoning));
                }
                empty = Some(e);
                break StopReason::Empty;
            }
            messages.push(message);
            if calls.is_empty() {
                break StopReason::Done;
            }

            // Checked again before each tool, as some (a web search) cost
            // money themselves.
            if over_budget(&usage) {
                self.answer_unrun(&mut messages, &calls, "turn budget spent");
                break StopReason::Budget;
            }
            let (mut timed_out, mut spent) = (false, false);
            for call in &calls {
                if timed_out {
                    self.answer_unrun(&mut messages, std::slice::from_ref(call), "turn time limit");
                    continue;
                }
                if spent || over_budget(&usage) {
                    spent = true;
                    self.answer_unrun(
                        &mut messages,
                        std::slice::from_ref(call),
                        "turn budget spent",
                    );
                    continue;
                }
                if ctx.make_way.as_ref().is_some_and(|w| w.is_stopped()) {
                    self.answer_unrun(
                        &mut messages,
                        std::slice::from_ref(call),
                        "the user stopped you",
                    );
                    continue;
                }
                emit(TurnEvent::ToolStart {
                    round,
                    call_id: call.id.clone(),
                    tool: call.function.name.clone(),
                    arguments: serde_json::from_str(&call.function.arguments)
                        .unwrap_or_else(|_| json!(call.function.arguments)),
                });
                let (step, result) = self.run_tool(&mut ctx, round, call, deadline).await;
                for u in ctx.model_calls.drain(..) {
                    usage.add(Some(&u));
                }
                timed_out = step.error.as_deref() == Some(TOOL_TIMEOUT);
                emit(TurnEvent::ToolEnd {
                    step: step.clone(),
                    result: result.clone(),
                });
                trace.push(step);
                messages.push(Message::tool_result(&call.id, result));
            }
            if ctx.make_way.as_ref().is_some_and(|w| w.is_stopped()) {
                break StopReason::Stopped;
            }
            if timed_out {
                break StopReason::Timeout;
            }
            if spent {
                break StopReason::Budget;
            }
            if ctx
                .make_way
                .as_ref()
                .is_some_and(|w| w.asked(std::time::Instant::now()))
            {
                break StopReason::Interrupted;
            }
        };

        // The note was about this turn only: it isn't stored or replayed.
        if let Some(i) = note_at {
            messages.remove(i);
        }
        let mut new: Vec<Message> = messages.split_off(first_new);
        // Reasoning is sent back only within the turn that produced it.
        for m in &mut new {
            m.reasoning_details = None;
        }
        let reply = match stop {
            StopReason::Done => new.last().and_then(|m| m.content.clone()),
            StopReason::Stopped => new
                .last()
                .filter(|m| m.role == "assistant" && m.tool_calls.is_none())
                .and_then(|m| m.content.clone()),
            _ => None,
        };
        tracing::info!(
            stop = ?stop,
            rounds = round,
            tool_calls = trace.len(),
            prompt_tokens = usage.prompt_tokens,
            completion_tokens = usage.completion_tokens,
            cost = usage.cost_usd,
            "agent turn"
        );
        Ok(Turn {
            messages: new,
            reply,
            stop,
            empty,
            trace,
            usage,
            files: ctx.workspace.into_changed(),
            skills_loaded: ctx.skills_loaded,
            proposals: ctx.proposals,
            memory_versions: ctx.memory_versions,
            skill_versions: ctx.skill_versions,
            seen: ctx.seen,
            file_texts: ctx.read_files,
        })
    }

    /// The stored history, made sendable. If it calls a tool this server no
    /// longer offers (the Python sandbox failed its startup check), some
    /// providers reject the request outright when it carries tool calls but
    /// no definitions, so every exchange between the user's messages is
    /// folded into one plain assistant message instead.
    fn replayable(
        &self,
        history: Vec<Message>,
        loaded: &std::collections::BTreeSet<String>,
        kind: Kind,
    ) -> Vec<Message> {
        let missing = history
            .iter()
            .flat_map(|m| m.tool_calls.iter().flatten())
            .any(|c| {
                self.tools.get(&c.function.name).is_none()
                    || !self.offered(&c.function.name, loaded, kind)
            });
        if !missing {
            return history;
        }
        let mut out: Vec<Message> = Vec::with_capacity(history.len());
        let mut parts: Vec<String> = Vec::new();
        let flush = |out: &mut Vec<Message>, parts: &mut Vec<String>| {
            if !parts.is_empty() {
                out.push(Message {
                    annotations: None,
                    parts: None,
                    reasoning: None,
                    role: "assistant".into(),
                    content: Some(parts.join("\n\n")),
                    tool_calls: None,
                    tool_call_id: None,
                    reasoning_details: None,
                });
                parts.clear();
            }
        };
        for m in history {
            match m.role.as_str() {
                "assistant" | "tool" => {
                    if let Some(c) = m.content.filter(|c| !c.trim().is_empty()) {
                        parts.push(if m.role == "tool" {
                            format!("[Result: {c}]")
                        } else {
                            c
                        });
                    }
                    for call in m.tool_calls.into_iter().flatten() {
                        parts.push(format!(
                            "[Called {}: {}]",
                            call.function.name, call.function.arguments
                        ));
                    }
                }
                _ => {
                    flush(&mut out, &mut parts);
                    out.push(m);
                }
            }
        }
        flush(&mut out, &mut parts);
        out
    }

    async fn run_tool(
        &self,
        ctx: &mut TurnContext,
        round: u32,
        call: &ToolCall,
        deadline: Instant,
    ) -> (TraceStep, String) {
        let started = std::time::Instant::now();
        let raw = call.function.arguments.trim();
        let parsed = lenient::raw_arguments(raw);
        let name = call.function.name.as_str();
        let outcome = match (self.tools.get(name), &parsed) {
            (Some(_), _) if !ctx.kind.has_tool(name, Self::skill_of(name)) => {
                Err(ToolError::Failed(format!(
                    "{name} isn't in this chat, which covers the calendar, the notes and the docs only"
                )))
            }
            (Some(t), _) if t.main_only() && ctx.kind != Kind::Main => Err(ToolError::Failed(
                format!("{name} works only in the user's main chat with you"),
            )),
            (Some(t), _) if t.needs_user() && ctx.kind == Kind::Thread => {
                Err(ToolError::Failed(format!(
                    "{name} needs the user, who isn't in this thread: put what you need to know in your report"
                )))
            }
            (Some(_), _) if !self.offered(name, &ctx.skills, ctx.kind) => {
                Err(ToolError::Failed(format!(
                    "{name} belongs to the {} skill: call load_skill first",
                    Self::skill_of(name).unwrap_or_default()
                )))
            }
            (None, _) => Err(ToolError::Failed(format!(
                "unknown tool {name:?}; available: {}",
                self.tools
                    .names()
                    .into_iter()
                    .filter(|t| self.offered(t, &ctx.skills, ctx.kind))
                    .collect::<Vec<_>>()
                    .join(", ")
            ))),
            (Some(tool), Err(e)) => Err(ToolError::InvalidArguments(format!(
                "the arguments aren't valid JSON ({e}); send one JSON object{}",
                tool.parameters()["properties"]
                    .as_object()
                    .filter(|p| !p.is_empty())
                    .map(|p| format!(" with {}", p.keys().cloned().collect::<Vec<_>>().join(", ")))
                    .unwrap_or_default()
            ))),
            (Some(tool), Ok(args)) => {
                ctx.call_id = call.id.clone();
                match tokio::time::timeout_at(deadline, tool.call(ctx, args.clone())).await {
                    Ok(r) => r,
                    Err(_) => Err(ToolError::Failed(TOOL_TIMEOUT.into())),
                }
            }
        };
        let duration_ms = started.elapsed().as_millis() as u64;
        tracing::info!(
            tool = %call.function.name,
            ok = outcome.is_ok(),
            duration_ms,
            "tool call"
        );
        let (ok, error, body) = match outcome {
            // Text (a skill's instructions) goes to the model as it is,
            // not as a JSON string full of escapes.
            Ok(serde_json::Value::String(text)) => (true, None, text),
            Ok(v) => (true, None, v.to_string()),
            Err(e) => {
                let msg = e.to_string();
                (
                    false,
                    Some(msg.clone()),
                    json!({ "error": msg }).to_string(),
                )
            }
        };
        let step = TraceStep {
            round,
            call_id: call.id.clone(),
            tool: call.function.name.clone(),
            arguments: parsed.unwrap_or_else(|_| json!(call.function.arguments)),
            ok,
            error,
            duration_ms,
        };
        (step, truncate(body, self.cfg.max_tool_result_chars))
    }

    fn answer_unrun(&self, messages: &mut Vec<Message>, calls: &[ToolCall], why: &str) {
        for call in calls {
            messages.push(Message::tool_result(
                &call.id,
                json!({ "error": format!("not run: {why}") }).to_string(),
            ));
        }
    }
}

const TOOL_TIMEOUT: &str = "stopped: turn time limit";

/// A failed turn stores nothing, so what it spent is only logged.
fn failed(e: GatewayError, usage: &TurnUsage) -> AgentError {
    if usage.model_calls > 0 {
        tracing::warn!(
            model_calls = usage.model_calls,
            prompt_tokens = usage.prompt_tokens,
            completion_tokens = usage.completion_tokens,
            cost = usage.cost_usd,
            "turn failed; its usage is not stored"
        );
    }
    AgentError::Model(e)
}

fn validate_history(history: &[Message]) -> Result<(), AgentError> {
    let last = history.last().ok_or(AgentError::BadHistory("empty"))?;
    if last.role != "user" || last.content.as_deref().is_none_or(str::is_empty) {
        return Err(AgentError::BadHistory("must end with a user message"));
    }
    for m in history {
        match m.role.as_str() {
            "user" | "assistant" => {}
            "tool" if m.tool_call_id.is_some() => {}
            "tool" => return Err(AgentError::BadHistory("tool message without tool_call_id")),
            "system" => return Err(AgentError::BadHistory("system messages are the server's")),
            _ => return Err(AgentError::BadHistory("unknown role")),
        }
    }
    Ok(())
}

/// Tells the model, mid-turn, that it has used many of its steps.
fn rounds_note(used: u32, max: u32) -> String {
    format!(
        "[System: You have used {used} of the {max} steps you may take for this answer \
         (a step is one reply of yours, with any tool calls in it); {} are left. At {max} \
         the turn is cut off and the user gets no answer. Start wrapping up: make only the \
         tool calls you still need, several in one step where you can, then answer the user. \
         If something is left undone, say what. Don't mention this note.]",
        max - used
    )
}

/// Cut `s` to at most `max` characters, saying so.
fn truncate(s: String, max: usize) -> String {
    match s.char_indices().nth(max) {
        None => s,
        Some((cut, _)) => {
            let total = s.chars().count();
            format!(
                "{}… [truncated: {max} of {total} characters shown; print less or write a file]",
                &s[..cut]
            )
        }
    }
}

/// The `max_tokens` of a chat call to a model that may reason, and of the
/// one after an answer that used it all up before saying anything.
const MAX_TOKENS_ROOM: u32 = 32_000;
const MAX_TOKENS_MORE: u32 = 64_000;
/// What a call with a reasoning level set gets where that is refused.
pub const MAX_TOKENS_REASONING: u32 = 16_000;

#[cfg(test)]
mod tests {
    use std::{collections::VecDeque, sync::Mutex};

    use serde_json::Value;

    use super::*;
    use crate::agent::tools::{Tool, Workspace};

    /// Replies from a script, recording what it was asked.
    struct Scripted {
        replies: Mutex<VecDeque<Value>>,
        seen: Mutex<Vec<ChatRequest>>,
        delay: Duration,
    }

    impl Scripted {
        fn new(replies: Vec<Value>) -> Arc<Self> {
            Arc::new(Self {
                replies: Mutex::new(replies.into()),
                seen: Mutex::default(),
                delay: Duration::ZERO,
            })
        }
    }

    impl ChatModel for Scripted {
        fn chat<'a>(
            &'a self,
            request: &'a ChatRequest,
        ) -> BoxFuture<'a, Result<ChatResponse, GatewayError>> {
            Box::pin(async move {
                tokio::time::sleep(self.delay).await;
                self.seen.lock().unwrap().push(request.clone());
                let mut replies = self.replies.lock().unwrap();
                // The last reply repeats.
                let reply = if replies.len() > 1 {
                    replies.pop_front().unwrap()
                } else {
                    replies.front().cloned().unwrap()
                };
                // {"fail": status} is a call that fails.
                if let Some(status) = reply["fail"].as_u64() {
                    return Err(GatewayError::Upstream {
                        status: status as u16,
                        message: String::new(),
                        provider: None,
                    });
                }
                Ok(serde_json::from_value(reply).unwrap())
            })
        }
    }

    fn answer(text: &str) -> Value {
        json!({"model": "m", "choices": [{"message": {"role": "assistant", "content": text}}],
               "usage": {"prompt_tokens": 10, "completion_tokens": 5, "cost": 0.01}})
    }

    fn calls(calls: &[(&str, &str, &str)]) -> Value {
        let calls: Vec<Value> = calls
            .iter()
            .map(|(id, name, args)| {
                json!({"id": id, "type": "function", "function": {"name": name, "arguments": args}})
            })
            .collect();
        json!({"model": "m", "choices": [{"message": {"role": "assistant", "content": null, "tool_calls": calls}}],
               "usage": {"prompt_tokens": 10, "completion_tokens": 5, "cost": 0.01}})
    }

    /// Adds two integers; sleeps when asked to.
    struct Add;

    #[derive(Deserialize)]
    #[serde(deny_unknown_fields)]
    struct AddArgs {
        a: i64,
        b: i64,
        #[serde(default)]
        sleep_ms: u64,
    }

    impl Tool for Add {
        fn name(&self) -> &'static str {
            "add"
        }
        fn description(&self) -> String {
            "Add two integers.".into()
        }
        fn parameters(&self) -> Value {
            json!({"type": "object", "properties": {"a": {"type": "integer"}, "b": {"type": "integer"}}})
        }
        fn call<'a>(
            &'a self,
            ctx: &'a mut TurnContext,
            args: Value,
        ) -> BoxFuture<'a, Result<Value, ToolError>> {
            Box::pin(async move {
                let a: AddArgs = tools::parse_args(args)?;
                tokio::time::sleep(Duration::from_millis(a.sleep_ms)).await;
                ctx.workspace.put(File {
                    name: "sum.txt".into(),
                    bytes: (a.a + a.b).to_string().into_bytes(),
                });
                Ok(json!({"sum": a.a + a.b}))
            })
        }
    }

    #[tokio::test]
    async fn a_history_calling_a_tool_that_is_gone_is_sent_as_text() {
        let model = Scripted::new(vec![answer("ok")]);
        let agent = agent(model.clone(), AgentConfig::default());
        let call: Message = serde_json::from_value(
            calls(&[("c1", "run_python", r#"{"code":"print(6*7)"}"#)])["choices"][0]["message"]
                .clone(),
        )
        .unwrap();
        let history = vec![
            Message::user("q1"),
            call,
            Message::tool_result("c1", r#"{"stdout":"42"}"#),
            Message {
                annotations: None,
                parts: None,
                reasoning: None,
                role: "assistant".into(),
                content: Some("It's 42.".into()),
                tool_calls: None,
                tool_call_id: None,
                reasoning_details: None,
            },
            Message::user("q2"),
        ];
        agent.run_turn(history, Workspace::default()).await.unwrap();
        let seen = model.seen.lock().unwrap();
        let sent: Vec<_> = seen[0].messages[1..]
            .iter()
            .map(|m| {
                (
                    m.role.as_str(),
                    m.content.as_deref().unwrap(),
                    m.tool_calls.is_some(),
                )
            })
            .collect();
        assert_eq!(
            sent,
            [
                ("user", "q1", false),
                (
                    "assistant",
                    "[Called run_python: {\"code\":\"print(6*7)\"}]\n\n[Result: {\"stdout\":\"42\"}]\n\nIt's 42.",
                    false
                ),
                ("user", "q2", false),
            ]
        );
    }

    #[tokio::test]
    async fn a_failed_turn_is_an_error_even_after_spending() {
        struct FailSecond(Mutex<u32>);
        impl ChatModel for FailSecond {
            fn chat<'a>(
                &'a self,
                _: &'a ChatRequest,
            ) -> BoxFuture<'a, Result<ChatResponse, GatewayError>> {
                Box::pin(async move {
                    let mut n = self.0.lock().unwrap();
                    *n += 1;
                    if *n == 1 {
                        Ok(
                            serde_json::from_value(calls(&[("c1", "add", r#"{"a":1,"b":2}"#)]))
                                .unwrap(),
                        )
                    } else {
                        Err(GatewayError::Empty)
                    }
                })
            }
        }
        let mut tools = Registry::new();
        tools.register(Arc::new(Add));
        let agent = Agent::new(
            Arc::new(FailSecond(Mutex::new(0))),
            "m".into(),
            tools,
            AgentConfig::default(),
        );
        let r = agent
            .run_turn(vec![Message::user("1+2?")], Workspace::default())
            .await;
        assert!(matches!(r, Err(AgentError::Model(GatewayError::Empty))));
    }

    fn agent(model: Arc<Scripted>, cfg: AgentConfig) -> Agent {
        let mut tools = Registry::new();
        tools.register(Arc::new(Add));
        Agent::new(model, "m".into(), tools, cfg)
    }

    fn tool_names(r: &ChatRequest) -> Vec<String> {
        r.tools.iter().map(|t| t.name().to_string()).collect()
    }

    fn finance_agent(model: Arc<Scripted>) -> Agent {
        let mut tools = Registry::new();
        tools.register(Arc::new(Add));
        tools.register(Arc::new(finance_tools::FinanceQuery));
        tools.register(Arc::new(finance_tools::ProposeChanges));
        Agent::new(model, "m".into(), tools, AgentConfig::default())
    }

    /// A tool offered only in the main chat.
    struct FollowUp;

    impl Tool for FollowUp {
        fn name(&self) -> &'static str {
            "follow_up"
        }
        fn description(&self) -> String {
            "Follow up later.".into()
        }
        fn parameters(&self) -> Value {
            json!({"type": "object", "properties": {}})
        }
        fn call<'a>(
            &'a self,
            _: &'a mut TurnContext,
            _: Value,
        ) -> BoxFuture<'a, Result<Value, ToolError>> {
            Box::pin(async { Ok(json!({"scheduled": true})) })
        }
        fn main_only(&self) -> bool {
            true
        }
    }

    #[tokio::test]
    async fn ask_user_is_not_offered_in_a_thread() {
        let model = Scripted::new(vec![
            calls(&[(
                "c1",
                "ask_user",
                r#"{"questions": [{"question": "Which?", "choices": ["A", "B"]}]}"#,
            )]),
            answer("done"),
        ]);
        let mut tools = Registry::new();
        super::ask_tool::register(&mut tools);
        let agent = Agent::new(model.clone(), "m".into(), tools, AgentConfig::default());
        let none = Default::default();
        assert!(agent.offered("ask_user", &none, Kind::Side));
        assert!(!agent.offered("ask_user", &none, Kind::Thread));
        assert!(
            agent
                .system_prompt("Monday", &[], &[], Kind::Side)
                .contains("ask_user")
        );
        assert!(
            !agent
                .system_prompt("Monday", &[], &[], Kind::Thread)
                .contains("ask_user")
        );
        let done = agent
            .run_turn(
                vec![Message::user("work on it")],
                TurnContext {
                    kind: Kind::Thread,
                    ..TurnContext::default()
                },
            )
            .await
            .unwrap();
        let step = &done.trace[0];
        assert!(
            !step.ok
                && step
                    .error
                    .as_deref()
                    .is_some_and(|e| e.contains("isn't in this thread")),
            "{step:?}"
        );
        assert!(!tool_names(&model.seen.lock().unwrap()[0]).contains(&"ask_user".to_string()));
    }

    #[tokio::test]
    async fn main_only_tools_are_offered_and_run_only_in_the_main_chat() {
        for kind in [Kind::Side, Kind::Main] {
            let main = kind == Kind::Main;
            let model = Scripted::new(vec![calls(&[("c1", "follow_up", "{}")]), answer("done")]);
            let mut tools = Registry::new();
            tools.register(Arc::new(Add));
            tools.register(Arc::new(FollowUp));
            let agent = Agent::new(model.clone(), "m".into(), tools, AgentConfig::default());
            let prompt = agent.system_prompt("Monday", &[], &[], kind);
            assert_eq!(prompt.contains("main chat with the user"), main, "{prompt}");
            agent
                .run_turn(
                    vec![Message::user("remind me")],
                    TurnContext {
                        kind,
                        ..TurnContext::default()
                    },
                )
                .await
                .unwrap();
            let seen = model.seen.lock().unwrap();
            let offered = tool_names(&seen[0]);
            assert_eq!(
                offered.contains(&"follow_up".to_string()),
                main,
                "{offered:?}"
            );
            let result = seen[1].messages.last().unwrap().content.clone().unwrap();
            if main {
                assert!(result.contains("scheduled"), "{result}");
            } else {
                assert!(result.contains("only in the user's main chat"), "{result}");
            }
        }
    }

    #[tokio::test]
    async fn a_skill_adds_its_tools_once_loaded() {
        let model = Scripted::new(vec![
            calls(&[("c1", "finance_query", r#"{"sql":"SELECT 1"}"#)]),
            calls(&[("c2", "load_skill", r#"{"name":"finance"}"#)]),
            calls(&[("c3", "finance_query", r#"{"sql":"SELECT 1"}"#)]),
            answer("done"),
        ]);
        let agent = finance_agent(model.clone());
        let turn = agent
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.skills_loaded, ["finance"]);
        let seen = model.seen.lock().unwrap();
        assert_eq!(tool_names(&seen[0]), ["add", "load_skill"]);
        assert_eq!(
            tool_names(&seen[2]),
            ["add", "finance_query", "load_skill", "propose_changes"]
        );
        assert!(
            seen[0].messages[0]
                .content
                .as_deref()
                .unwrap()
                .contains("- finance: ")
        );
        // Called before loading: refused, with what to do.
        assert!(
            turn.trace[0]
                .error
                .as_deref()
                .unwrap()
                .contains("load_skill first")
        );
        // The instructions come back as plain text.
        assert!(
            turn.messages[3]
                .content
                .as_deref()
                .unwrap()
                .starts_with("# Finance")
        );
        // Loaded: it runs (and says the data isn't there, in this test).
        assert_eq!(
            turn.trace[2].error.as_deref(),
            Some("the finance data isn't available right now")
        );
    }

    #[tokio::test]
    async fn a_web_search_costs_the_turn() {
        // One script for both: the agent's call, the search, the answer.
        let model = Scripted::new(vec![
            calls(&[("c1", "web_search", r#"{"query": "ECB rate"}"#)]),
            json!({"model": "s", "choices": [{"message": {"role": "assistant", "content": "2%"}}],
                   "usage": {"prompt_tokens": 500, "completion_tokens": 20, "cost": 0.02}}),
            answer("It's 2%."),
        ]);
        let mut tools = Registry::new();
        tools.register(Arc::new(web_read::WebRead::new(
            crate::web_fetch::Fetcher::new(),
            None,
        )));
        tools.register(Arc::new(web_search::WebSearch::new(
            model.clone(),
            web_search::SearchConfig {
                model: "s".into(),
                reasoning: None,
                engine: "exa".into(),
                max_results: 5,
            },
        )));
        let agent = Agent::new(model.clone(), "m".into(), tools, AgentConfig::default());
        let ctx = TurnContext {
            skills: ["web".to_string()].into(),
            ..TurnContext::default()
        };
        let turn = agent.run_turn(history(), ctx).await.unwrap();
        assert_eq!(turn.reply.as_deref(), Some("It's 2%."));
        assert!(turn.trace[0].ok);
        assert_eq!(turn.usage.model_calls, 3);
        assert!((turn.usage.cost_usd - 0.04).abs() < 1e-9);
        assert_eq!(turn.usage.prompt_tokens, 520);
    }

    #[tokio::test]
    async fn a_search_that_spends_the_budget_stops_the_next_one() {
        let model = Scripted::new(vec![
            calls(&[
                ("c1", "web_search", r#"{"query": "one"}"#),
                ("c2", "web_search", r#"{"query": "two"}"#),
            ]),
            json!({"model": "s", "choices": [{"message": {"role": "assistant", "content": "x"}}],
                   "usage": {"prompt_tokens": 500, "completion_tokens": 20, "cost": 0.05}}),
        ]);
        let mut tools = Registry::new();
        tools.register(Arc::new(web_read::WebRead::new(
            crate::web_fetch::Fetcher::new(),
            None,
        )));
        tools.register(Arc::new(web_search::WebSearch::new(
            model.clone(),
            web_search::SearchConfig {
                model: "s".into(),
                reasoning: None,
                engine: "exa".into(),
                max_results: 5,
            },
        )));
        let agent = Agent::new(
            model.clone(),
            "m".into(),
            tools,
            AgentConfig {
                max_cost_usd: 0.05,
                ..AgentConfig::default()
            },
        );
        let ctx = TurnContext {
            skills: ["web".to_string()].into(),
            ..TurnContext::default()
        };
        let turn = agent.run_turn(history(), ctx).await.unwrap();
        assert_eq!(turn.stop, StopReason::Budget);
        // One search ran; the second was answered without running.
        assert_eq!(turn.trace.len(), 1);
        assert_eq!(model.seen.lock().unwrap().len(), 2);
        assert_valid_history(&turn.messages);
        let last = turn.messages.last().unwrap();
        assert_eq!(last.tool_call_id.as_deref(), Some("c2"));
        assert!(
            last.content
                .as_deref()
                .unwrap()
                .contains("turn budget spent")
        );
    }

    #[tokio::test]
    async fn skills_loaded_earlier_are_offered_from_the_start() {
        let model = Scripted::new(vec![answer("ok")]);
        let agent = finance_agent(model.clone());
        let ctx = TurnContext {
            skills: ["finance".to_string(), "gone".to_string()].into(),
            ..TurnContext::default()
        };
        let turn = agent.run_turn(history(), ctx).await.unwrap();
        assert!(turn.skills_loaded.is_empty());
        let seen = model.seen.lock().unwrap();
        assert_eq!(
            tool_names(&seen[0]),
            ["add", "finance_query", "load_skill", "propose_changes"]
        );
    }

    #[tokio::test]
    async fn no_skills_without_their_tools() {
        let model = Scripted::new(vec![answer("ok")]);
        let agent = agent(model.clone(), AgentConfig::default());
        assert!(agent.skill_names().is_empty());
        agent
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        let seen = model.seen.lock().unwrap();
        assert_eq!(tool_names(&seen[0]), ["add"]);
        assert!(
            !seen[0].messages[0]
                .content
                .as_deref()
                .unwrap()
                .contains("load_skill")
        );
    }

    fn history() -> Vec<Message> {
        vec![Message::user("what is 2 + 40?")]
    }

    /// A conversation's stored prompt goes out as it was, on every round,
    /// and Claude is asked to cache it; what the cache served is counted.
    #[tokio::test]
    async fn sends_the_stored_prompt_and_counts_the_cache() {
        let reply = |v: Value| {
            let mut v = v;
            v["usage"]["prompt_tokens_details"] =
                json!({"cached_tokens": 8, "cache_write_tokens": 2});
            v
        };
        let model = Scripted::new(vec![
            reply(calls(&[("c1", "add", r#"{"a":2,"b":40}"#)])),
            reply(answer("42")),
        ]);
        let mut tools = Registry::new();
        tools.register(Arc::new(Add));
        let agent = Agent::new(
            model.clone(),
            "anthropic/claude-sonnet-5.5".into(),
            tools,
            AgentConfig::default(),
        );
        let ctx = TurnContext {
            system_prompt: Some("Kept from the first turn.".into()),
            ..TurnContext::default()
        };
        let turn = agent.run_turn(history(), ctx).await.unwrap();
        let seen = model.seen.lock().unwrap();
        assert_eq!(seen.len(), 2);
        for r in seen.iter() {
            assert_eq!(
                r.messages[0].content.as_deref(),
                Some("Kept from the first turn.")
            );
            assert_eq!(r.cache_control, Some(CacheControl { kind: "ephemeral" }));
        }
        assert_eq!(
            serde_json::to_value(&seen[0]).unwrap()["cache_control"],
            json!({"type": "ephemeral"})
        );
        assert_eq!(
            (turn.usage.cached_tokens, turn.usage.cache_write_tokens),
            (16, 4)
        );
    }

    /// Other providers cache on their own: nothing to ask for.
    #[tokio::test]
    async fn asks_only_anthropic_to_cache() {
        assert!(CacheControl::for_model("~anthropic/claude-opus-latest").is_some());
        for m in [
            "openai/gpt-5.5",
            "deepseek/deepseek-v4",
            "google/gemini-3-pro",
        ] {
            assert_eq!(CacheControl::for_model(m), None, "{m}");
        }
        let model = Scripted::new(vec![answer("ok")]);
        agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        let sent = serde_json::to_value(&model.seen.lock().unwrap()[0]).unwrap();
        assert!(sent.get("cache_control").is_none(), "{sent}");
    }

    /// Every tool call in `messages` has exactly one result after it.
    fn assert_valid_history(messages: &[Message]) {
        let mut pending: Vec<String> = Vec::new();
        for m in messages {
            if m.role == "tool" {
                let id = m.tool_call_id.clone().unwrap();
                let i = pending
                    .iter()
                    .position(|p| *p == id)
                    .expect("result without call");
                pending.remove(i);
            } else {
                assert!(pending.is_empty(), "calls left unanswered: {pending:?}");
                if let Some(calls) = &m.tool_calls {
                    pending.extend(calls.iter().map(|c| c.id.clone()));
                }
            }
        }
        assert!(pending.is_empty(), "calls left unanswered: {pending:?}");
    }

    #[tokio::test]
    async fn reasoning_is_asked_for_and_sent_back_only_within_the_turn() {
        let mut call = calls(&[("c1", "add", r#"{"a":2,"b":40}"#)]);
        let details = json!([{"type": "reasoning.encrypted", "data": "opaque"}]);
        call["choices"][0]["message"]["reasoning_details"] = details.clone();
        call["choices"][0]["message"]["reasoning"] = json!("Adding.");
        let model = Scripted::new(vec![call, answer("42")]);
        let turn = agent(
            model.clone(),
            AgentConfig {
                chat_reasoning: Some("high".into()),
                ..AgentConfig::default()
            },
        )
        .run_turn(history(), Workspace::default())
        .await
        .unwrap();
        assert_eq!(turn.reply.as_deref(), Some("42"));
        let seen = model.seen.lock().unwrap();
        let body = serde_json::to_value(&seen[1]).unwrap();
        assert_eq!(body["reasoning"], json!({"effort": "high"}));
        assert_eq!(body["max_tokens"], MAX_TOKENS_ROOM);
        // The tool-calling message goes back with its reasoning, as is.
        assert_eq!(body["messages"][2]["reasoning_details"], details);
        // The turn's messages, stored and sent to the app, carry none.
        assert!(turn.messages.iter().all(|m| m.reasoning_details.is_none()));
    }

    #[tokio::test]
    async fn no_reasoning_level_leaves_the_model_default() {
        let model = Scripted::new(vec![answer("42")]);
        agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        let body = serde_json::to_value(&model.seen.lock().unwrap()[0]).unwrap();
        assert!(body.get("reasoning").is_none(), "{body}");
        // It may well be to reason: there is room for that.
        assert_eq!(body["max_tokens"], MAX_TOKENS_ROOM);
    }

    #[test]
    fn room_to_reason_steps_down_to_what_any_model_gives() {
        let room = |level: Option<&str>, max_tokens, more| {
            let cfg = AgentConfig {
                chat_reasoning: level.map(str::to_string),
                max_tokens,
                ..AgentConfig::default()
            };
            agent(Scripted::new(vec![]), cfg).max_tokens(more)
        };
        assert_eq!(room(None, 4096, false), (32_000, vec![4096]));
        assert_eq!(room(None, 4096, true), (64_000, vec![32_000, 4096]));
        assert_eq!(room(Some("low"), 4096, false), (32_000, vec![16_000, 4096]));
        assert_eq!(room(Some("none"), 4096, false), (4096, vec![]));
        assert_eq!(room(Some("none"), 4096, true), (32_000, vec![4096]));
        // A higher limit in the config stands.
        assert_eq!(room(None, 50_000, false), (50_000, vec![]));
        assert_eq!(room(None, 50_000, true), (64_000, vec![50_000]));
    }

    #[tokio::test]
    async fn an_answer_out_of_tokens_is_asked_again_with_more() {
        let used_up = nothing(json!("length"), json!("max_tokens"), Value::Null);
        let model = Scripted::new(vec![
            used_up,
            calls(&[("c1", "add", r#"{"a":1,"b":2}"#)]),
            answer("3"),
        ]);
        let turn = agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.reply.as_deref(), Some("3"));
        {
            let seen = model.seen.lock().unwrap();
            // And keeps it for the rest of the turn.
            let asked: Vec<_> = seen.iter().map(|r| r.max_tokens.unwrap()).collect();
            assert_eq!(asked, [MAX_TOKENS_ROOM, MAX_TOKENS_MORE, MAX_TOKENS_MORE]);
            // The second try is for more or nothing; what follows takes what it can get.
            assert!(seen[1].less_tokens.is_empty());
            assert!(!seen[2].less_tokens.is_empty());
        }

        // With no more to give, it would only run out again.
        let model = Scripted::new(vec![nothing(json!("length"), Value::Null, Value::Null)]);
        let cfg = AgentConfig {
            max_tokens: MAX_TOKENS_MORE,
            ..AgentConfig::default()
        };
        let turn = agent(model.clone(), cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.empty.unwrap().why, EmptyWhy::Length);
        assert_eq!(model.seen.lock().unwrap().len(), 1);
    }

    #[tokio::test]
    async fn plain_answer() {
        let model = Scripted::new(vec![answer("42")]);
        let turn = agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Done);
        assert_eq!(turn.reply.as_deref(), Some("42"));
        assert_eq!(turn.messages.len(), 1);
        let seen = model.seen.lock().unwrap();
        assert_eq!(seen[0].messages[0].role, "system");
        assert_eq!(seen[0].tools[0].name(), "add");
        assert_eq!(seen[0].model, "m");
    }

    #[tokio::test]
    async fn tool_results_go_back_to_the_model() {
        let model = Scripted::new(vec![
            calls(&[("c1", "add", r#"{"a": 2, "b": 40}"#)]),
            answer("It is 42."),
        ]);
        let turn = agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Done);
        assert_eq!(turn.reply.as_deref(), Some("It is 42."));
        assert_eq!(turn.messages.len(), 3);
        assert_valid_history(&turn.messages);
        assert_eq!(turn.trace.len(), 1);
        assert!(turn.trace[0].ok);
        assert_eq!(turn.trace[0].arguments, json!({"a": 2, "b": 40}));
        assert_eq!(turn.usage.model_calls, 2);
        assert!((turn.usage.cost_usd - 0.02).abs() < 1e-9);
        assert_eq!(turn.files[0].bytes, b"42");

        let seen = model.seen.lock().unwrap();
        let tool_msg = seen[1].messages.last().unwrap();
        assert_eq!(tool_msg.role, "tool");
        assert_eq!(tool_msg.tool_call_id.as_deref(), Some("c1"));
        assert_eq!(tool_msg.content.as_deref(), Some(r#"{"sum":42}"#));
    }

    #[tokio::test]
    async fn sloppy_arguments_still_reach_the_tool() {
        let model = Scripted::new(vec![
            calls(&[
                ("c1", "add", "```json\n{\"a\": 1, \"b\": 2}\n```"),
                ("c2", "add", r#""{\"a\": 1, \"b\": 2, \"sleep_ms\": null}""#),
                ("c3", "add", r#"{"a": 1, "b": 2} and then some"#),
                ("c4", "add", "null"),
            ]),
            answer("done"),
        ]);
        let turn = agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        let ok: Vec<bool> = turn.trace.iter().map(|s| s.ok).collect();
        assert_eq!(ok, [true, true, true, false]);
        // No arguments at all is read as {}, and the error names what's missing.
        assert!(
            turn.trace[3]
                .error
                .as_deref()
                .unwrap()
                .contains("missing field `a`")
        );
    }

    #[tokio::test]
    async fn bad_calls_become_errors_the_model_can_fix() {
        let model = Scripted::new(vec![
            calls(&[
                ("c1", "nope", "{}"),
                ("c2", "add", "{not json"),
                ("c3", "add", r#"{"a": 1, "c": 2}"#),
            ]),
            answer("sorry"),
        ]);
        let turn = agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Done);
        assert_valid_history(&turn.messages);
        assert!(turn.trace.iter().all(|s| !s.ok));
        let results: Vec<Value> = turn.messages[1..4]
            .iter()
            .map(|m| serde_json::from_str(m.content.as_deref().unwrap()).unwrap())
            .collect();
        assert!(
            results[0]["error"]
                .as_str()
                .unwrap()
                .contains("unknown tool")
        );
        assert!(results[1]["error"].as_str().unwrap().contains("valid JSON"));
        assert!(
            results[2]["error"]
                .as_str()
                .unwrap()
                .contains("unknown field")
        );
        assert_eq!(turn.trace[1].arguments, json!("{not json"));
    }

    #[tokio::test]
    async fn an_empty_answer_is_not_stored() {
        for msg in [
            json!({"role": "assistant", "content": null}),
            json!({"role": "assistant", "content": "  "}),
        ] {
            let model = Scripted::new(vec![
                json!({"model": "m", "choices": [{"message": msg, "finish_reason": "length"}]}),
            ]);
            let turn = agent(model.clone(), AgentConfig::default())
                .run_turn(history(), Workspace::default())
                .await
                .unwrap();
            assert_eq!(turn.stop, StopReason::Empty);
            assert!(turn.messages.is_empty());
            assert_eq!(turn.reply, None);
            assert_eq!(turn.empty.unwrap().why, EmptyWhy::Length);
            // Asked again with more room, and only once.
            assert_eq!(model.seen.lock().unwrap().len(), 2);
        }
    }

    fn nothing(finish: Value, native: Value, reasoning: Value) -> Value {
        json!({"model": "m", "choices": [{
            "message": {"role": "assistant", "content": null, "reasoning": reasoning},
            "finish_reason": finish, "native_finish_reason": native}],
            "usage": {"prompt_tokens": 10, "completion_tokens": 0, "cost": 0.01}})
    }

    #[tokio::test]
    async fn an_unexplained_empty_answer_is_asked_again_once() {
        let blank = || nothing(json!("stop"), Value::Null, json!("Let me see."));
        let model = Scripted::new(vec![blank(), answer("42")]);
        let turn = agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Done);
        assert_eq!(turn.reply.as_deref(), Some("42"));
        assert_eq!(turn.empty, None);
        assert_eq!(turn.messages.len(), 1);
        // Both calls are paid for, and both were asked the same.
        assert_eq!(turn.usage.model_calls, 2);
        {
            let seen = model.seen.lock().unwrap();
            assert_eq!(seen[0].messages.len(), seen[1].messages.len());
        }

        // Empty again: that's it, with the reasoning there was.
        let model = Scripted::new(vec![
            blank(),
            nothing(json!("stop"), Value::Null, Value::Null),
        ]);
        let turn = agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Empty);
        assert_eq!(model.seen.lock().unwrap().len(), 2);
        let empty = turn.empty.unwrap();
        assert_eq!(empty.why, EmptyWhy::Unclear);
        assert_eq!(empty.finish_reason.as_deref(), Some("stop"));
        assert_eq!(empty.reasoning.as_deref(), Some("Let me see."));

        // Nor is it asked again with the budget spent.
        let model = Scripted::new(vec![blank()]);
        let cfg = AgentConfig {
            max_cost_usd: 0.01,
            ..AgentConfig::default()
        };
        let turn = agent(model.clone(), cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Empty);
        assert_eq!(model.seen.lock().unwrap().len(), 1);
    }

    #[tokio::test]
    async fn a_failed_second_try_keeps_the_turn() {
        let blank = || nothing(json!("stop"), Value::Null, json!("Let me see."));
        let add = || calls(&[("c1", "add", r#"{"a":1,"b":2}"#)]);
        let model = Scripted::new(vec![add(), blank(), json!({"fail": 502})]);
        let turn = agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(model.seen.lock().unwrap().len(), 3);
        assert_eq!(turn.stop, StopReason::Empty);
        assert_eq!(turn.trace.len(), 1);
        assert_valid_history(&turn.messages);
        let empty = turn.empty.unwrap();
        assert_eq!(empty.finish_reason.as_deref(), Some("stop"));
        assert_eq!(empty.reasoning.as_deref(), Some("Let me see."));

        // Empty again after the second try worked: that reasoning was for another answer.
        let gone = nothing(json!("stop"), Value::Null, Value::Null);
        let model = Scripted::new(vec![blank(), add(), gone]);
        let turn = agent(model.clone(), AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(model.seen.lock().unwrap().len(), 3);
        assert_eq!(turn.empty.unwrap().reasoning, None);

        // A failure later in the turn is an error, as ever.
        let model = Scripted::new(vec![blank(), add(), json!({"fail": 502})]);
        assert!(
            agent(model, AgentConfig::default())
                .run_turn(history(), Workspace::default())
                .await
                .is_err()
        );
    }

    #[tokio::test]
    async fn a_second_try_out_of_time_is_still_an_empty_answer() {
        let model = Arc::new(Scripted {
            replies: Mutex::new(vec![nothing(json!("stop"), Value::Null, Value::Null)].into()),
            seen: Mutex::default(),
            delay: Duration::from_millis(600),
        });
        let cfg = AgentConfig {
            max_turn_secs: 1,
            ..AgentConfig::default()
        };
        let turn = agent(model, cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Empty);
        assert_eq!(turn.empty.unwrap().why, EmptyWhy::Unclear);
    }

    #[tokio::test]
    async fn a_blocked_answer_says_so_and_is_not_asked_again() {
        for (finish, native) in [
            (json!("content_filter"), Value::Null),
            (json!("stop"), json!("refusal")),
            (json!("stop"), json!("SAFETY")),
        ] {
            let model = Scripted::new(vec![nothing(finish, native, Value::Null)]);
            let turn = agent(model.clone(), AgentConfig::default())
                .run_turn(history(), Workspace::default())
                .await
                .unwrap();
            assert_eq!(turn.stop, StopReason::Empty);
            assert_eq!(turn.empty.unwrap().why, EmptyWhy::Blocked);
            assert_eq!(model.seen.lock().unwrap().len(), 1);
        }
    }

    #[tokio::test]
    async fn token_budget_stops_when_cost_is_not_reported() {
        let reply = json!({"model": "m", "choices": [{"message": {"role": "assistant", "content": null,
            "tool_calls": [{"id": "c", "type": "function", "function": {"name": "add", "arguments": "{\"a\":1,\"b\":1}"}}]}}],
            "usage": {"prompt_tokens": 600, "completion_tokens": 10}});
        let model = Scripted::new(vec![reply]);
        let cfg = AgentConfig {
            max_turn_tokens: 1000,
            ..AgentConfig::default()
        };
        let turn = agent(model.clone(), cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Budget);
        assert_eq!(model.seen.lock().unwrap().len(), 2);
        assert_valid_history(&turn.messages);
    }

    #[tokio::test]
    async fn an_empty_tool_call_list_is_dropped() {
        let reply = json!({"model": "m", "choices": [{"message":
            {"role": "assistant", "content": "42", "tool_calls": []}}]});
        let model = Scripted::new(vec![reply]);
        let turn = agent(model, AgentConfig::default())
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Done);
        assert_eq!(turn.messages[0].tool_calls, None);
    }

    #[tokio::test]
    async fn round_limit_stops_a_looping_model() {
        let model = Scripted::new(vec![calls(&[("c", "add", r#"{"a":1,"b":1}"#)])]);
        let cfg = AgentConfig {
            max_rounds: 3,
            ..AgentConfig::default()
        };
        let turn = agent(model.clone(), cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::MaxRounds);
        assert_eq!(turn.reply, None);
        assert_eq!(model.seen.lock().unwrap().len(), 3);
        assert_valid_history(&turn.messages);
    }

    #[tokio::test]
    async fn a_long_turn_is_told_to_wrap_up_once() {
        let model = Scripted::new(vec![calls(&[("c", "add", r#"{"a":1,"b":1}"#)])]);
        let cfg = AgentConfig {
            max_rounds: 4,
            note_rounds: 2,
            ..AgentConfig::default()
        };
        let turn = agent(model.clone(), cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        let seen = model.seen.lock().unwrap();
        let notes = |i: usize| {
            seen[i]
                .messages
                .iter()
                .filter_map(|m| m.content.as_deref())
                .filter(|c| c.starts_with("[System: You have used 2 of the 4 steps"))
                .count()
        };
        assert_eq!([0, 1, 2, 3].map(notes), [0, 0, 1, 1]);
        // Right after the results of the second step.
        assert_eq!(seen[2].messages.last().unwrap().role, "user");
        // Not part of what the turn stores.
        assert!(turn.messages.iter().all(|m| m.role != "user"));
        assert_eq!(turn.messages.len(), 8);
        assert_valid_history(&turn.messages);
    }

    #[tokio::test]
    async fn a_turn_that_wraps_up_after_the_note_answers_without_it() {
        let call = || calls(&[("c", "add", r#"{"a":1,"b":1}"#)]);
        let model = Scripted::new(vec![call(), call(), answer("2")]);
        let cfg = AgentConfig {
            max_rounds: 4,
            note_rounds: 2,
            ..AgentConfig::default()
        };
        let turn = agent(model.clone(), cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Done);
        assert_eq!(turn.reply.as_deref(), Some("2"));
        assert_eq!(turn.messages.len(), 5);
        assert!(turn.messages.iter().all(|m| m.role != "user"));
        assert_valid_history(&turn.messages);
    }

    #[tokio::test]
    async fn no_note_when_it_is_off_or_past_the_limit() {
        for note_rounds in [0, 3, 9] {
            let model = Scripted::new(vec![calls(&[("c", "add", r#"{"a":1,"b":1}"#)])]);
            let cfg = AgentConfig {
                max_rounds: 3,
                note_rounds,
                ..AgentConfig::default()
            };
            agent(model.clone(), cfg)
                .run_turn(history(), Workspace::default())
                .await
                .unwrap();
            let seen = model.seen.lock().unwrap();
            assert_eq!(seen.len(), 3);
            assert_eq!(seen[2].messages.last().unwrap().role, "tool");
        }
    }

    #[tokio::test]
    async fn budget_stops_before_running_more_tools() {
        let model = Scripted::new(vec![calls(&[("c1", "add", r#"{"a":1,"b":1}"#)])]);
        let cfg = AgentConfig {
            max_cost_usd: 0.005,
            ..AgentConfig::default()
        };
        let turn = agent(model.clone(), cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Budget);
        assert!(turn.trace.is_empty(), "no tool ran");
        assert_valid_history(&turn.messages);
        assert!(
            turn.messages[1]
                .content
                .as_deref()
                .unwrap()
                .contains("budget")
        );
    }

    #[tokio::test]
    async fn time_limit_stops_slow_tools_and_answers_every_call() {
        let model = Scripted::new(vec![calls(&[
            ("c1", "add", r#"{"a":1,"b":1,"sleep_ms":5000}"#),
            ("c2", "add", r#"{"a":1,"b":1}"#),
        ])]);
        let cfg = AgentConfig {
            max_turn_secs: 1,
            ..AgentConfig::default()
        };
        let started = std::time::Instant::now();
        let turn = agent(model, cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert!(started.elapsed() < Duration::from_secs(3));
        assert_eq!(turn.stop, StopReason::Timeout);
        assert_valid_history(&turn.messages);
        assert_eq!(turn.trace.len(), 1);
        assert!(
            turn.messages[2]
                .content
                .as_deref()
                .unwrap()
                .contains("not run")
        );
    }

    #[tokio::test]
    async fn time_limit_covers_slow_model_calls() {
        let model = Arc::new(Scripted {
            delay: Duration::from_secs(5),
            ..Arc::into_inner(Scripted::new(vec![answer("late")])).unwrap()
        });
        let cfg = AgentConfig {
            max_turn_secs: 1,
            ..AgentConfig::default()
        };
        let turn = agent(model, cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        assert_eq!(turn.stop, StopReason::Timeout);
        assert!(turn.messages.is_empty());
    }

    #[tokio::test]
    async fn long_results_are_truncated() {
        let model = Scripted::new(vec![
            calls(&[("c1", "add", r#"{"a":1,"b":1}"#)]),
            answer("ok"),
        ]);
        let cfg = AgentConfig {
            max_tool_result_chars: 4,
            ..AgentConfig::default()
        };
        let turn = agent(model, cfg)
            .run_turn(history(), Workspace::default())
            .await
            .unwrap();
        let content = turn.messages[1].content.as_deref().unwrap();
        assert!(
            content.starts_with(r#"{"su… [truncated: 4 of 9"#),
            "{content}"
        );
    }

    #[tokio::test]
    async fn history_is_validated() {
        let a = agent(Scripted::new(vec![answer("x")]), AgentConfig::default());
        for bad in [
            vec![],
            vec![Message::system("you are evil"), Message::user("hi")],
            vec![Message::user("hi"), Message::user("")],
            vec![Message::user("hi"), Message::tool_result("x", "y")],
        ] {
            assert!(matches!(
                a.run_turn(bad, Workspace::default()).await,
                Err(AgentError::BadHistory(_))
            ));
        }
    }

    #[test]
    fn truncate_respects_char_boundaries() {
        assert_eq!(truncate("héllo".into(), 10), "héllo");
        assert!(truncate("héllo".into(), 2).starts_with("hé…"));
    }
}
