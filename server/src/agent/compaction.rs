//! The summary a compaction keeps of a long conversation's start (see
//! `crate::compaction`), written by the compaction model under fixed
//! headings. A summary that is cut off, empty or not under headings is
//! refused: the conversation stays as it is, the app can say why
//! ([`CompactionError::reason`]), and the next turn tries again.

use std::time::Duration;

use super::Agent;
use crate::{
    compaction::Summary,
    gateway::{ChatRequest, GatewayError, Message, Reasoning},
};

/// The system prompt of every summary request (`prompts/compactionPrompt.md`).
pub const COMPACTION_INSTRUCTIONS: &str = include_str!("prompts/compactionPrompt.md");

/// The title of the heading the summary starts with.
const FIRST_HEADING: &str = "What the user wants";
/// Without that heading, this many others (of the prompt's eight) make it
/// a summary: models translate them along with the rest, or start a little
/// differently. Fewer could be any answer with headings, and one taken for
/// a summary would stand in for the messages.
const MIN_HEADINGS: usize = 6;
/// Room for a long summary (the prompt asks for 3,000 words at most, which
/// take more tokens in most languages than in English), and more to think
/// first with a reasoning level set. Without one a model may think too, by
/// default: the smaller one has some room for that.
const MAX_TOKENS: u32 = 16_000;
const MAX_TOKENS_REASONING: u32 = 32_000;
/// For the call and its retries. It replaces the gateway's own timeout,
/// which is set for shorter answers.
const TIMEOUT: Duration = Duration::from_secs(240);
/// How much of an answer that is no summary the user is shown.
const ANSWER_START_CHARS: usize = 200;

#[derive(Debug, thiserror::Error)]
pub enum CompactionError {
    #[error(transparent)]
    Model(#[from] GatewayError),
    #[error("timed out")]
    Timeout,
    // From here on it answered, but not with a usable summary: its cost
    // still counts.
    #[error("cut off at the limit of {0} tokens")]
    CutOff(u32),
    /// Nothing, or only a part: why it finished.
    #[error("stopped without a whole answer (finish reason: {0})")]
    Stopped(String),
    /// How its answer starts: the user's to read, so not in the message,
    /// which is logged.
    #[error("not under the headings")]
    NotASummary(String),
}

impl CompactionError {
    /// Why there is no summary, as a sentence for the user.
    pub fn reason(&self) -> String {
        match self {
            Self::Model(GatewayError::Transport(e)) if e.is_timeout() => Self::Timeout.reason(),
            Self::Model(GatewayError::Transport(_)) => {
                format!("The connection to OpenRouter failed ({self}).")
            }
            Self::Model(e) => format!("{}.", e.in_full()),
            Self::Timeout => format!(
                "The model took longer than {} minutes. A faster one, or a lower reasoning level, may \
                 help.",
                TIMEOUT.as_secs() / 60
            ),
            Self::CutOff(max) => format!(
                "The model reached the limit of {max} tokens before it finished. A lower \
                 reasoning level may help."
            ),
            Self::Stopped(finish) => {
                format!("The model stopped without a whole answer (finish reason: {finish}).")
            }
            Self::NotASummary(start) => {
                format!("The model didn't answer with a summary. It wrote: \u{201c}{start}\u{201d}")
            }
        }
    }
}

/// The summary in `text`, without what comes before its first heading
/// ("Here is the summary:"); None when it isn't one (a refusal).
fn under_headings(text: &str) -> Option<&str> {
    let mut first = None;
    let mut headings = 0;
    let mut at = 0;
    let mut code = false;
    for line in text.split_inclusive('\n') {
        let title = line
            .trim()
            .trim_matches(|c: char| matches!(c, '#' | '*' | ':') || c.is_whitespace());
        if title.eq_ignore_ascii_case(FIRST_HEADING) {
            return Some(text[at..].trim());
        }
        if line.trim_start().starts_with("```") {
            code = !code;
        }
        // Not a #tag, nor a comment in a block of code.
        if !code && line.starts_with('#') && line.trim_start_matches('#').starts_with(' ') {
            first.get_or_insert(at);
            headings += 1;
        }
        at += line.len();
    }
    first
        .filter(|_| headings >= MIN_HEADINGS)
        .map(|at| text[at..].trim())
}

impl Agent {
    /// The skills this agent's model can load, with their instructions as
    /// `load_skill` gives them.
    pub fn skill_instructions(&self) -> Vec<(String, String)> {
        self.skills
            .iter()
            .map(|s| {
                (
                    s.name.to_string(),
                    s.instructions.replace("{{currency}}", &self.cfg.currency),
                )
            })
            .collect()
    }

    /// A summary of `transcript` (the messages to fold in), updating
    /// `previous` when there is one.
    pub async fn summarize(
        &self,
        previous: Option<&str>,
        transcript: &str,
    ) -> Result<Summary, CompactionError> {
        let thinking = self.cfg.compaction_reasoning.as_deref() != Some("none");
        let max_tokens = match self.cfg.compaction_reasoning.as_deref() {
            None | Some("none") => MAX_TOKENS,
            Some(_) => MAX_TOKENS_REASONING,
        };
        let input = match previous {
            Some(p) => format!(
                "PREVIOUS SUMMARY:\n\n{}\n\nMESSAGES SINCE:\n\n{transcript}",
                p.trim()
            ),
            None => format!("MESSAGES:\n\n{transcript}"),
        };
        let model = self.compaction_model_id().to_string();
        let request = ChatRequest {
            model: model.clone(),
            messages: vec![
                Message::system(COMPACTION_INSTRUCTIONS),
                Message::user(input),
            ],
            tools: vec![],
            max_tokens: Some(max_tokens),
            // Some providers refuse a temperature while the model thinks.
            temperature: (!thinking).then_some(0.2),
            reasoning: Reasoning::effort(self.cfg.compaction_reasoning.as_deref()),
            plugins: Vec::new(),
            cache_control: None,
            timeout: Some(TIMEOUT),
            less_tokens: Vec::new(),
        };
        let response = tokio::time::timeout(TIMEOUT, self.model.chat(&request))
            .await
            .map_err(|_| CompactionError::Timeout)??;
        let usage = response.usage.clone().unwrap_or_default();
        let (finish, text) = response
            .choices
            .into_iter()
            .next()
            .map(|c| (c.finish_reason, c.message.content))
            .unwrap_or_default();
        let text = text.unwrap_or_default();
        let summary = if finish
            .as_deref()
            .is_some_and(|r| r.eq_ignore_ascii_case("length"))
        {
            Err(CompactionError::CutOff(max_tokens))
        } else if text.trim().is_empty()
            || matches!(finish.as_deref(), Some("error" | "content_filter"))
        {
            let finish = finish.unwrap_or_else(|| "none given".into());
            Err(CompactionError::Stopped(finish))
        } else {
            under_headings(&text).ok_or_else(|| {
                let text = text.trim();
                let mut start: String = text.chars().take(ANSWER_START_CHARS).collect();
                if start.len() < text.len() {
                    start.push('…');
                }
                CompactionError::NotASummary(start)
            })
        };
        let text = summary.inspect_err(|_| log_cost(&usage))?;
        Ok(Summary {
            text: text.to_string(),
            model,
            prompt_tokens: usage.prompt_tokens,
            completion_tokens: usage.completion_tokens,
            cost_usd: usage.cost.unwrap_or(0.0),
        })
    }
}

fn log_cost(usage: &crate::gateway::Usage) {
    tracing::warn!(
        prompt_tokens = usage.prompt_tokens,
        completion_tokens = usage.completion_tokens,
        cost = usage.cost,
        "compaction summary refused; its usage is not stored"
    );
}

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Mutex};

    use super::*;
    use crate::{
        agent::{AgentConfig, ChatModel, tools::BoxFuture, tools::Registry},
        gateway::ChatResponse,
    };

    struct Once {
        reply: serde_json::Value,
        seen: Mutex<Vec<ChatRequest>>,
    }

    impl ChatModel for Once {
        fn chat<'a>(
            &'a self,
            req: &'a ChatRequest,
        ) -> BoxFuture<'a, Result<ChatResponse, GatewayError>> {
            self.seen.lock().unwrap().push(req.clone());
            let reply = self.reply.clone();
            Box::pin(async move { Ok(serde_json::from_value(reply).unwrap()) })
        }
    }

    fn agent(content: &str, finish: &str, cfg: AgentConfig) -> (Agent, Arc<Once>) {
        let model = Arc::new(Once {
            reply: serde_json::json!({"model": "m", "choices": [{"message": {"role": "assistant",
                "content": content}, "finish_reason": finish}],
                "usage": {"prompt_tokens": 100, "completion_tokens": 20, "cost": 0.002}}),
            seen: Mutex::new(Vec::new()),
        });
        (
            Agent::new(model.clone(), "p/chat".into(), Registry::new(), cfg),
            model,
        )
    }

    #[tokio::test]
    async fn a_summary_starts_at_its_first_heading_on_the_compaction_model() {
        let (a, model) = agent(
            "Here is the summary:\n\n## What the user wants\n- A trip.\n",
            "stop",
            AgentConfig {
                compaction_model: Some("p/cheap".into()),
                compaction_reasoning: Some("low".into()),
                ..AgentConfig::default()
            },
        );
        let s = a
            .summarize(Some("## What the user wants\n- Old."), "USER:\nhi")
            .await
            .unwrap();
        assert_eq!(s.text, "## What the user wants\n- A trip.");
        assert_eq!(
            (s.model.as_str(), s.prompt_tokens, s.cost_usd),
            ("p/cheap", 100, 0.002)
        );
        let seen = model.seen.lock().unwrap();
        assert_eq!(seen[0].model, "p/cheap");
        assert_eq!(seen[0].temperature, None, "no temperature while thinking");
        assert_eq!(seen[0].max_tokens, Some(MAX_TOKENS_REASONING));
        assert_eq!(seen[0].timeout, Some(TIMEOUT));
        let input = seen[0].messages[1].content.as_deref().unwrap();
        assert!(
            input.starts_with("PREVIOUS SUMMARY:\n\n## What the user wants\n- Old."),
            "{input}"
        );
        assert!(input.ends_with("MESSAGES SINCE:\n\nUSER:\nhi"), "{input}");
    }

    #[tokio::test]
    async fn cut_off_or_headless_answers_are_refused() {
        let (a, _) = agent(
            "## What the user wants\n- A tr",
            "length",
            AgentConfig::default(),
        );
        let e = a.summarize(None, "x").await.unwrap_err();
        assert!(matches!(e, CompactionError::CutOff(MAX_TOKENS)));
        assert!(e.reason().contains("16000 tokens"), "{}", e.reason());
        let (a, _) = agent("I can't help with that.", "stop", AgentConfig::default());
        let e = a.summarize(None, "x").await.unwrap_err();
        assert!(e.reason().contains("I can't help with that."));
        assert!(!e.to_string().contains("help"), "logged without its words");
        let (a, _) = agent(
            "## What the user wants\n- A tr",
            "content_filter",
            AgentConfig::default(),
        );
        let e = a.summarize(None, "x").await.unwrap_err();
        assert!(e.reason().contains("content_filter"), "{}", e.reason());
        // Without a compaction or title model, the chat model summarizes.
        let (a, model) = agent(
            "## What the user wants\nNone.",
            "stop",
            AgentConfig::default(),
        );
        a.summarize(None, "x").await.unwrap();
        let seen = model.seen.lock().unwrap();
        assert_eq!(seen[0].model, "p/chat");
        assert_eq!(seen[0].max_tokens, Some(MAX_TOKENS));
        // No level set is the model's default, which may be to think.
        assert_eq!(seen[0].temperature, None);
    }

    #[test]
    fn headings_written_another_way_still_make_a_summary() {
        for (text, kept) in [
            (
                "Sure:\n# What the User Wants:\n- x",
                "# What the User Wants:\n- x",
            ),
            (
                "**What the user wants**\n- x\n",
                "**What the user wants**\n- x",
            ),
            (
                "Aqui está:\n## O que quer\n- x\n## Preferências\n## Feito\n## Decisões\n## Factos\n## Em aberto",
                "## O que quer\n- x\n## Preferências\n## Feito\n## Decisões\n## Factos\n## Em aberto",
            ),
        ] {
            assert_eq!(under_headings(text), Some(kept));
        }
        assert_eq!(under_headings("## Sorry\nI can't do that."), None);
        // An answer that goes on with the chat instead, and code in one.
        assert_eq!(under_headings("## Day 1\n## Day 2\n## Day 3\n"), None);
        let code = format!("## Code\n```\n{}```\n", "# step\n".repeat(8));
        assert_eq!(under_headings(&code), None);
        assert_eq!(under_headings(&"#tag\n".repeat(8)), None);
        assert_eq!(under_headings("I don't know What the user wants"), None);
    }
}
