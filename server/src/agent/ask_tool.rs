//! `ask_user`: questions the user answers with a tap. The app shows each
//! question's choices as buttons under the reply, plus "Other" for an answer
//! of their own; what they pick comes back as their next message. Nothing
//! waits on the server: the call is stored with the turn, and the turn ends
//! as any other.

use std::sync::Arc;

use serde_json::{Value, json};

use super::tools::{BoxFuture, Tool, ToolError, TurnContext};

pub const NAME: &str = "ask_user";

pub const MAX_QUESTIONS: usize = 5;
pub const MAX_CHOICES: usize = 4;
const MAX_QUESTION_CHARS: usize = 200;
const MAX_CHOICE_CHARS: usize = 60;

pub struct AskUser;

pub fn register(tools: &mut super::tools::Registry) {
    tools.register(Arc::new(AskUser));
}

impl Tool for AskUser {
    fn name(&self) -> &'static str {
        NAME
    }

    fn needs_user(&self) -> bool {
        true
    }

    fn description(&self) -> String {
        format!(
            "Ask the user something they can answer with a tap. Each question shows its choices \
             as buttons under your reply, with \"Other\" added for an answer of their own; what \
             they pick arrives as their next message. Use it instead of listing options in your \
             text. Up to {MAX_QUESTIONS} questions, each with 2 to {MAX_CHOICES} short, distinct \
             choices; name the one you recommend in `recommended` (it is shown first). Set \
             `multiple` when more than one choice can apply. Call it once, as your last step, \
             then end your turn with a short reply that doesn't repeat the choices."
        )
    }

    fn parameters(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "questions": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "question": {"type": "string", "description": "Short and plain: \"How tight?\"."},
                            "choices": {"type": "array", "items": {"type": "string"}, "description": "A few words each."},
                            "recommended": {"type": "string", "description": "The choice you recommend, exactly as written in choices."},
                            "multiple": {"type": "boolean", "description": "More than one choice can be picked."}
                        },
                        "required": ["question", "choices"]
                    }
                }
            },
            "required": ["questions"]
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: Value,
    ) -> BoxFuture<'a, Result<Value, ToolError>> {
        Box::pin(async move {
            if ctx.asked {
                return Err(ToolError::InvalidArguments(
                    "you already asked in this turn: put every question in one call".into(),
                ));
            }
            let n = check(&args).map_err(ToolError::InvalidArguments)?;
            ctx.asked = true;
            Ok(json!({
                "asked": n,
                "shown": "The user sees your questions as buttons under your reply. End your turn now with a short reply; their answer comes as their next message.",
            }))
        })
    }
}

/// How many questions `args` asks, when the app can show them; why not, when it can't.
pub fn check(args: &Value) -> Result<usize, String> {
    let questions = args
        .get("questions")
        .and_then(Value::as_array)
        .ok_or("questions must be a list of {question, choices}")?;
    if questions.is_empty() || questions.len() > MAX_QUESTIONS {
        return Err(format!("ask 1 to {MAX_QUESTIONS} questions"));
    }
    for q in questions {
        let text = q
            .get("question")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|t| !t.is_empty())
            .ok_or("each question needs its text in question")?;
        if text.contains('\n') {
            return Err(format!("question {text:?} must be on one line"));
        }
        if text.chars().count() > MAX_QUESTION_CHARS {
            return Err(format!(
                "question {text:?} is over {MAX_QUESTION_CHARS} characters"
            ));
        }
        let choices = q
            .get("choices")
            .and_then(Value::as_array)
            .ok_or_else(|| format!("question {text:?} needs a list of choices"))?;
        let mut seen = Vec::new();
        for c in choices {
            let c = c
                .as_str()
                .map(str::trim)
                .filter(|c| !c.is_empty())
                .ok_or("each choice must be a non-empty string")?;
            if c.chars().count() > MAX_CHOICE_CHARS {
                return Err(format!(
                    "choice {c:?} is over {MAX_CHOICE_CHARS} characters: keep it to a few words"
                ));
            }
            if c.contains(", ") || c.contains('\n') {
                return Err(format!("choice {c:?} can't hold a comma or a line break"));
            }
            if seen.contains(&c) {
                return Err(format!("choice {c:?} is given twice"));
            }
            seen.push(c);
        }
        if seen.len() < 2 || seen.len() > MAX_CHOICES {
            return Err(format!(
                "question {text:?} needs 2 to {MAX_CHOICES} choices"
            ));
        }
        if let Some(r) = q.get("recommended").filter(|r| !r.is_null()) {
            let r = r
                .as_str()
                .map(str::trim)
                .ok_or("recommended must be a string")?;
            if !seen.contains(&r) {
                return Err(format!("recommended {r:?} isn't one of the choices"));
            }
        }
        if q.get("multiple")
            .is_some_and(|m| !m.is_boolean() && !m.is_null())
        {
            return Err("multiple must be true or false".into());
        }
    }
    Ok(questions.len())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bad(v: Value, why: &str) {
        let e = check(&v).unwrap_err();
        assert!(e.contains(why), "{e}");
    }

    #[test]
    fn takes_what_the_app_can_show() {
        let v = json!({"questions": [
            {"question": "How tight?", "choices": ["Same", "10% less"], "recommended": "10% less"},
            {"question": "Which?", "choices": ["A", "B", "C"], "multiple": true}
        ]});
        assert_eq!(check(&v), Ok(2));
    }

    #[test]
    fn says_what_is_wrong() {
        bad(json!({"questions": []}), "ask 1 to 5");
        bad(
            json!({"questions": [{"question": "Which\nmonth?", "choices": ["A", "B"]}]}),
            "one line",
        );
        bad(
            json!({"questions": [{"question": "Q", "choices": ["only"]}]}),
            "2 to 4 choices",
        );
        bad(
            json!({"questions": [{"question": "Q", "choices": ["a", "b", "c", "d", "e"]}]}),
            "2 to 4 choices",
        );
        bad(
            json!({"questions": [{"question": "Q", "choices": ["a", "a"]}]}),
            "given twice",
        );
        bad(
            json!({"questions": [{"question": "Q", "choices": ["a", "b"], "recommended": "c"}]}),
            "isn't one of",
        );
        bad(
            json!({"questions": [{"question": "Q", "choices": ["a, b", "c"]}]}),
            "comma",
        );
        bad(
            json!({"questions": [{"choices": ["a", "b"]}]}),
            "needs its text",
        );
    }

    #[tokio::test]
    async fn asks_once_a_turn() {
        let mut ctx = TurnContext::default();
        let args = json!({"questions": [{"question": "Q", "choices": ["a", "b"]}]});
        let first = AskUser.call(&mut ctx, args.clone()).await.unwrap();
        assert_eq!(first["asked"], 1);
        assert!(AskUser.call(&mut ctx, args).await.is_err());
    }
}
