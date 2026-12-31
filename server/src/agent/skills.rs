//! Skills: instructions and tools the model loads only when it needs them.
//!
//! Each skill is a Markdown file in `skills/`, compiled in. A header names
//! it, says in one line when it is useful (that line is all the system
//! prompt carries) and lists the tools it adds; the rest is what the model
//! reads when it loads the skill:
//!
//! ```text
//! ---
//! name: finance
//! description: The user's accounts, transactions, balances and goals.
//! tools: finance_query
//! ---
//! Instructions...
//! ```
//!
//! `{{currency}}` in a skill's instructions is the user's main currency.
//!
//! Loading is per conversation and stays: the skills a conversation loaded
//! are stored with it (`chat::loaded_skills`), and their tools are sent with
//! every later model call.
//!
//! `load_skill` also loads the user's own skills (`user_skills`), which
//! the model writes: instructions only, read from the chat vault.

use std::sync::LazyLock;

use serde::Deserialize;
use serde_json::json;

use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};

#[derive(Debug, PartialEq)]
pub struct Skill {
    pub name: &'static str,
    pub description: &'static str,
    pub tools: Vec<&'static str>,
    pub instructions: &'static str,
}

const SOURCES: &[(&str, &str)] = &[
    ("finance.md", include_str!("skills/finance.md")),
    ("calendar.md", include_str!("skills/calendar.md")),
    ("notes.md", include_str!("skills/notes.md")),
    ("web.md", include_str!("skills/web.md")),
];

static CATALOG: LazyLock<Vec<Skill>> = LazyLock::new(|| {
    SOURCES
        .iter()
        .map(|(file, src)| parse(src).unwrap_or_else(|e| panic!("skills/{file}: {e}")))
        .collect()
});

/// Every skill there is, whether or not its tools are available here.
pub fn catalog() -> &'static [Skill] {
    &CATALOG
}

fn parse(src: &'static str) -> Result<Skill, String> {
    let rest = src
        .strip_prefix("---\n")
        .ok_or("must start with a --- header")?;
    let (header, body) = rest
        .split_once("\n---\n")
        .ok_or("header not closed by ---")?;
    let (mut name, mut description, mut tools) = (None, None, None);
    for line in header.lines().filter(|l| !l.trim().is_empty()) {
        let (key, value) = line
            .split_once(':')
            .ok_or_else(|| format!("bad header line {line:?}"))?;
        let value = value.trim();
        match key.trim() {
            "name" => name = Some(value),
            "description" => description = Some(value),
            "tools" => {
                tools = Some(
                    value
                        .split(',')
                        .map(str::trim)
                        .filter(|t| !t.is_empty())
                        .collect(),
                )
            }
            k => return Err(format!("unknown header key {k:?}")),
        }
    }
    let skill = Skill {
        name: name.filter(|n| !n.is_empty()).ok_or("no name")?,
        description: description
            .filter(|d| !d.is_empty())
            .ok_or("no description")?,
        tools: tools.unwrap_or_default(),
        instructions: body.trim(),
    };
    if !skill
        .name
        .chars()
        .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_')
    {
        return Err(format!(
            "name {:?}: lowercase letters, digits, _",
            skill.name
        ));
    }
    Ok(skill)
}

/// `load_skill`: gives the model a skill's instructions and, from its next
/// call on, the skill's tools.
pub struct LoadSkill {
    skills: Vec<&'static Skill>,
    currency: String,
    /// Whether the user's skills can be loaded too.
    user_skills: bool,
}

impl LoadSkill {
    pub const NAME: &'static str = "load_skill";

    pub fn new(skills: Vec<&'static Skill>) -> Self {
        Self {
            skills,
            currency: crate::settings::DEFAULT_CURRENCY.into(),
            user_skills: false,
        }
    }

    /// Load the user's skills too, from the chat vault.
    pub fn with_user_skills(mut self, on: bool) -> Self {
        self.user_skills = on;
        self
    }

    /// The main currency the instructions name.
    pub fn with_currency(mut self, currency: &str) -> Self {
        self.currency = currency.to_string();
        self
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Args {
    #[serde(alias = "skill")]
    name: String,
}

impl Tool for LoadSkill {
    fn name(&self) -> &'static str {
        Self::NAME
    }

    fn description(&self) -> String {
        if self.user_skills {
            "Load a skill listed in the system prompt or in a [System: ...] note: returns its \
             instructions. A skill of Nuo's also makes its tools available from your next step, \
             for the rest of the conversation. Load a skill before working in its area or on its task. \
             To remind the user of something, in any chat, load the calendar skill."
                .into()
        } else {
            "Load one of the skills listed in the system prompt: returns its instructions, \
             and its tools are available from your next step for the rest of the conversation. \
             Load a skill before working in its area; a skill stays loaded for the rest of the conversation."
                .into()
        }
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                // No enum: the user's skills change during a conversation,
                // and the tools sent must stay the same for the cache.
                "name": {
                    "type": "string",
                    "description": "The skill's name."
                }
            },
            "required": ["name"],
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let Args { name } = parse_args(args)?;
            let name = name.trim();
            let kind = ctx.kind;
            let here = |s: &&&'static Skill| kind.has_skill(s.name);
            let ours = self.skills.iter().filter(here).map(|s| s.name.to_string());
            let Some(skill) = self
                .skills
                .iter()
                .filter(here)
                .find(|s| s.name.eq_ignore_ascii_case(name))
            else {
                if !self.user_skills {
                    return Err(ToolError::InvalidArguments(format!(
                        "no skill {name:?}; there are: {}",
                        ours.collect::<Vec<_>>().join(", ")
                    )));
                }
                let (found, theirs) =
                    super::skill_tools::find(ctx.vaults.clone(), name.to_lowercase(), kind.reach())
                        .await?;
                let Some(s) = found else {
                    return Err(ToolError::InvalidArguments(format!(
                        "no skill {name:?}; there are: {}",
                        ours.chain(theirs).collect::<Vec<_>>().join(", ")
                    )));
                };
                ctx.seen.push(crate::notes::Seen::SkillLoaded {
                    id: s.id,
                    name: s.name.clone(),
                    description: s.description.clone(),
                    instructions: crate::notes::digest(&s.instructions),
                });
                return Ok(format!(
                    "The user's skill {}, which you wrote with them:\n\n{}",
                    s.name, s.instructions
                )
                .into());
            };
            // Loading again returns the instructions again: the earlier
            // copy may no longer be in what the model sees.
            if ctx.skills.insert(skill.name.to_owned()) {
                ctx.skills_loaded.push(skill.name.to_owned());
            }
            let tools = if skill.tools.is_empty() {
                String::new()
            } else {
                format!("\n\nTools now available: {}.", skill.tools.join(", "))
            };
            let instructions = skill.instructions.replace("{{currency}}", &self.currency);
            Ok(format!("{instructions}{tools}").into())
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_skill_file_parses_with_a_unique_name() {
        let names: std::collections::BTreeSet<_> = catalog().iter().map(|s| s.name).collect();
        assert_eq!(names.len(), catalog().len());
        assert!(catalog().iter().all(|s| !s.instructions.is_empty()));
    }

    /// A tool is loaded by the first skill naming it, so none names one another does.
    #[test]
    fn no_tool_is_in_two_skills() {
        let mut seen = std::collections::HashSet::new();
        for t in catalog().iter().flat_map(|s| &s.tools) {
            assert!(seen.insert(*t), "{t} is in two skills");
        }
        let notes = catalog().iter().find(|s| s.name == "notes").unwrap();
        assert_eq!(
            notes.tools,
            ["notes_query", "propose_note_changes", "docs_query"]
        );
    }

    #[test]
    fn parses_the_header() {
        let s =
            parse("---\nname: x_1\ndescription: When.\ntools: a, b\n---\n\nDo this.\n").unwrap();
        assert_eq!(
            s,
            Skill {
                name: "x_1",
                description: "When.",
                tools: vec!["a", "b"],
                instructions: "Do this.",
            }
        );
        assert!(parse("name: x\n---\nbody").is_err());
        assert!(parse("---\nname: X\ndescription: d\n---\nb").is_err());
        assert!(parse("---\nname: x\n---\nb").is_err());
        assert!(parse("---\nname: x\ndescription: d\nfoo: 1\n---\nb").is_err());
    }

    #[tokio::test]
    async fn the_main_currency_is_filled_in() {
        let skill: &'static Skill = Box::leak(Box::new(
            parse("---\nname: s\ndescription: d\n---\nIn {{currency}}.").unwrap(),
        ));
        let mut ctx = TurnContext::default();
        let tool = LoadSkill::new(vec![skill]);
        assert_eq!(
            tool.call(&mut ctx, json!({"name": "s"})).await.unwrap(),
            "In EUR."
        );
        let tool = LoadSkill::new(vec![skill]).with_currency("GBP");
        assert_eq!(
            tool.call(&mut ctx, json!({"name": "s"})).await.unwrap(),
            "In GBP."
        );
    }

    #[tokio::test]
    async fn loading_twice_is_stored_once() {
        let skill: &'static Skill = Box::leak(Box::new(
            parse("---\nname: s\ndescription: d\ntools: t\n---\nRead me.").unwrap(),
        ));
        let tool = LoadSkill::new(vec![skill]);
        let mut ctx = TurnContext::default();
        let first = tool.call(&mut ctx, json!({"name": "s"})).await.unwrap();
        assert_eq!(first, "Read me.\n\nTools now available: t.");
        let again = tool.call(&mut ctx, json!({"name": "s"})).await.unwrap();
        assert_eq!(again, first);
        assert_eq!(ctx.skills_loaded, ["s"]);
        assert!(matches!(
            tool.call(&mut ctx, json!({"name": "nope"})).await,
            Err(ToolError::InvalidArguments(_))
        ));
    }
}
