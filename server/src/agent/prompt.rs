//! The system prompt (doc 04, "System prompt principles"). The text lives in
//! `prompts/systemPrompt.md`, compiled into the binary; it is filled in on a
//! conversation's first turn with the date, the tools actually available and
//! the memories, then kept with the conversation and replayed as it was:
//! later changes reach the model as notes (see `notes`). It is rendered again
//! when these instructions change (an update of the server) or by a compaction.
//!
//! The template knows these markers, the blocks and `{{skills}}` each on a
//! line of its own:
//!
//! - `{{today}}`: the date, e.g. `Saturday 2026-12-05`.
//! - `{{#if tool:NAME}}` … `{{/if}}`: kept only when tool NAME is available
//!   from the start (not one a skill adds).
//! - `{{#if no_tools}}` … `{{/if}}`: kept only when no tool is.
//! - `{{#if main}}`, `{{#if side}}`, `{{#if computer}}`: kept in the main
//!   chat, in any other, and in one started on a computer.
//! - `{{#if skills}}` … `{{/if}}`: kept only when there are skills to load.
//! - `{{skills}}`: one line per skill, `- name: description`.
//! - `{{#if memories}}` … `{{/if}}`: kept when there are memories that
//!   aren't pinned; `{{memories}}`: one line each, `- id: summary`.
//! - `{{#if pinned}}` … `{{/if}}`: kept when there are pinned memories;
//!   `{{pinned}}`: each in full, after its summary and id.
//! - `{{#if user_skills}}` … `{{/if}}`: kept when the user has skills and
//!   `write_skill` is there (so `load_skill` loads them);
//!   `{{user_skills}}`: one line each, `- name: description`.

use super::{skills::Skill, tools::Kind};
use crate::{memory::Memory, user_skills::UserSkill};

const SYSTEM_PROMPT: &str = include_str!("prompts/systemPrompt.md");

/// `tools`: the tools available from the start; `skills`: those the model
/// can load.
pub fn system_prompt(
    today: &str,
    tools: &[&str],
    skills: &[&Skill],
    memories: &[Memory],
    user_skills: &[UserSkill],
    kind: Kind,
) -> String {
    render(
        SYSTEM_PROMPT,
        today,
        tools,
        skills,
        memories,
        user_skills,
        kind,
    )
}

/// A digest of the instructions a prompt is rendered from: what the
/// template gives with these tools and skills. The date, the memories and
/// the user's skills don't count, as their changes come as notes: samples
/// stand in for them, so the text around them and how they are listed do.
pub fn instructions_digest(tools: &[&str], skills: &[&Skill], kind: Kind) -> String {
    let memory = |id, pinned| Memory {
        computers: false,
        id,
        text: "text".into(),
        summary: "summary".into(),
        pinned,
        created_at: 0,
        updated_at: 0,
        deleted_at: None,
    };
    let user_skill = UserSkill {
        computers: false,
        id: 1,
        name: "name".into(),
        description: "description".into(),
        instructions: String::new(),
        created_at: 0,
        updated_at: 0,
        deleted_at: None,
    };
    crate::notes::digest(&system_prompt(
        "",
        tools,
        skills,
        &[memory(1, true), memory(2, false)],
        &[user_skill],
        kind,
    ))
}

/// Today in the user's time zone, as the system prompt and Nuo's notes
/// write it: `Saturday 2026-12-05`.
pub fn today(zone: crate::clock::Zone) -> String {
    zone.today().format("%A %Y-%m-%d").to_string()
}

/// The day of a time in Unix milliseconds, written as [`today`] writes it.
pub fn day_of(ms: i64, zone: crate::clock::Zone) -> String {
    zone.local(ms)
        .map(|t| t.format("%A %Y-%m-%d").to_string())
        .unwrap_or_else(|| today(zone))
}

fn render(
    template: &str,
    today: &str,
    tools: &[&str],
    skills: &[&Skill],
    memories: &[Memory],
    user_skills: &[UserSkill],
    kind: Kind,
) -> String {
    let (pinned, listed): (Vec<&Memory>, Vec<&Memory>) = memories.iter().partition(|m| m.pinned);
    let mut out = String::with_capacity(template.len());
    // Whether the lines being read are kept: false inside a block whose
    // condition doesn't hold. Blocks don't nest.
    let mut keep = true;
    for line in template.lines() {
        let marker = line.trim();
        if let Some(cond) = marker
            .strip_prefix("{{#if ")
            .and_then(|m| m.strip_suffix("}}"))
        {
            keep = match cond.trim() {
                "no_tools" => tools.is_empty(),
                // The user's main chat with Nuo, or any other.
                "main" => kind == Kind::Main,
                "side" => kind != Kind::Main,
                // A side chat started on a computer: the calendar, the notes and the docs only.
                "computer" => kind == Kind::Computer,
                "skills" => !skills.is_empty(),
                "memories" => !listed.is_empty(),
                "pinned" => !pinned.is_empty(),
                // Listed only where they can be loaded.
                "user_skills" => !user_skills.is_empty() && tools.contains(&"write_skill"),
                c => match c.strip_prefix("tool:") {
                    Some(name) => tools.contains(&name.trim()),
                    None => panic!("systemPrompt.md: unknown condition {c:?}"),
                },
            };
            continue;
        }
        if marker == "{{/if}}" {
            keep = true;
            continue;
        }
        if !keep {
            continue;
        }
        if marker == "{{skills}}" {
            for s in skills {
                out.push_str(&format!("- {}: {}\n", s.name, s.description));
            }
            continue;
        }
        if marker == "{{user_skills}}" {
            for s in user_skills {
                out.push_str(&format!("- {}: {}\n", s.name, s.description));
            }
            continue;
        }
        if marker == "{{memories}}" {
            for m in &listed {
                out.push_str(&format!("- {}: {}\n", m.id, m.summary));
            }
            continue;
        }
        if marker == "{{pinned}}" {
            for m in &pinned {
                out.push_str(&format!("Memory {} ({}):\n{}\n\n", m.id, m.summary, m.text));
            }
            continue;
        }
        out.push_str(&line.replace("{{today}}", today));
        out.push('\n');
    }
    tidy(&out)
}

/// At most one blank line in a row, none at the end: blocks left out
/// leave the blank lines around them behind.
fn tidy(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut blank = 0;
    for line in text.trim().lines() {
        if line.trim().is_empty() {
            blank += 1;
            if blank > 1 {
                continue;
            }
        } else {
            blank = 0;
        }
        out.push_str(line.trim_end());
        out.push('\n');
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn skill() -> Skill {
        Skill {
            name: "finance",
            description: "Money.",
            tools: vec!["finance_query"],
            instructions: "",
        }
    }

    fn memory(id: i64, pinned: bool) -> Memory {
        Memory {
            computers: false,
            id,
            text: format!("Text {id}"),
            summary: format!("Summary {id}"),
            pinned,
            created_at: 0,
            updated_at: 0,
            deleted_at: None,
        }
    }

    fn user_skill() -> UserSkill {
        UserSkill {
            computers: false,
            id: 1,
            name: "monthly_review".into(),
            description: "Use when reviewing the month.".into(),
            instructions: "Steps.".into(),
            created_at: 0,
            updated_at: 0,
            deleted_at: None,
        }
    }

    #[test]
    fn a_day_is_written_as_today_is() {
        let now = chrono::Utc::now().timestamp_millis();
        assert_eq!(day_of(now, Default::default()), today(Default::default()));
        // 2026-12-05 12:00 UTC: a Saturday wherever the server is.
        assert_eq!(
            day_of(1_796_472_000_000, Default::default()),
            "Saturday 2026-12-05"
        );
    }

    #[test]
    fn mentions_the_date() {
        let p = system_prompt(&today(Default::default()), &[], &[], &[], &[], Kind::Side);
        assert!(p.contains(&chrono::Local::now().format("%Y-%m-%d").to_string()));
    }

    #[test]
    fn keeps_only_the_blocks_for_the_tools_there_are() {
        let none = render(
            SYSTEM_PROMPT,
            "Saturday 2026-12-05",
            &[],
            &[],
            &[],
            &[],
            Kind::Side,
        );
        assert!(none.contains("These instructions were written on Saturday 2026-12-05.\n"));
        assert!(
            !none.contains("This is your main chat"),
            "a side chat: {none}"
        );
        assert!(none.contains("ask in the main chat"), "a side chat: {none}");
        assert!(none.contains("no tools"));
        assert!(!none.contains("run_python"));
        assert!(!none.contains("{{"), "{none}");

        let s = skill();
        let with = render(
            SYSTEM_PROMPT,
            "Saturday 2026-12-05",
            &["run_python", "load_skill", "write_skill"],
            &[&s],
            &[memory(4, false), memory(5, true)],
            &[user_skill()],
            Kind::Side,
        );
        assert!(
            with.contains("- monthly_review: Use when reviewing the month.\n"),
            "{with}"
        );
        assert!(with.contains("- 4: Summary 4\n"), "{with}");
        assert!(with.contains("Memory 5 (Summary 5):\nText 5\n"), "{with}");
        assert!(with.contains("run_python"));
        assert!(with.contains("- finance: Money.\n"), "{with}");
        assert!(!with.contains("no tools"));
        assert!(!with.contains("{{"), "{with}");
    }

    /// The renderer's exact output, on a template of its own so that
    /// rewording systemPrompt.md never breaks this test.
    #[test]
    fn leaves_no_runs_of_blank_lines() {
        let template = "Today is {{today}}.\n\n{{#if skills}}\nSkills:\n{{skills}}\n{{/if}}\n\n{{#if memories}}\nM\n{{/if}}\n";
        assert_eq!(
            render(template, "Monday", &[], &[], &[], &[], Kind::Side),
            "Today is Monday.\n"
        );
        assert_eq!(
            render(template, "Monday", &[], &[&skill()], &[], &[], Kind::Side),
            "Today is Monday.\n\nSkills:\n- finance: Money.\n"
        );
        // The real prompt, with nothing to add.
        let text = render(SYSTEM_PROMPT, "Monday", &[], &[], &[], &[], Kind::Side);
        assert!(
            !text.contains("\n\n\n") && !text.ends_with("\n\n"),
            "{text}"
        );
    }

    #[test]
    fn renders_exactly() {
        let template = "Hello.\n\
                        Today is {{today}}.\n\
                        {{#if tool:run_python}}\n\
                        - Use run_python.\n\
                        {{/if}}\n\
                        {{#if tool:other}}\n\
                        - Use other.\n\
                        {{/if}}\n\
                        {{#if no_tools}}\n\
                        - No tools.\n\
                        {{/if}}\n\
                        {{#if skills}}\n\
                        Skills:\n\
                        {{skills}}\n\
                        {{/if}}\n\
                        Bye.\n";
        let s = skill();
        assert_eq!(
            render(
                template,
                "Saturday 2026-12-05",
                &["run_python"],
                &[&s],
                &[],
                &[],
                Kind::Side
            ),
            "Hello.\nToday is Saturday 2026-12-05.\n- Use run_python.\nSkills:\n- finance: Money.\nBye.\n"
        );
        assert_eq!(
            render(template, "x", &[], &[], &[], &[], Kind::Side),
            "Hello.\nToday is x.\n- No tools.\nBye.\n"
        );
    }

    /// The prompt the main chat gets with every tool and skill and a pinned
    /// and a listed memory, committed in `tests/fixtures/system_prompt.txt`
    /// so that a change to it shows up in review as the text the model
    /// reads. After changing the prompt or how it is rendered, regenerate
    /// it with `UPDATE_PROMPT_SNAPSHOT=1 cargo test system_prompt_snapshot`.
    #[test]
    fn system_prompt_snapshot() {
        let skills: Vec<&Skill> = super::super::skills::catalog().iter().collect();
        let rendered = system_prompt(
            "Monday 2026-12-14",
            &[
                "run_python",
                "read_file",
                "show_chart",
                "ask_user",
                "read_memory",
                "write_memory",
                "delete_memory",
                "search_conversations",
                "read_conversation",
                "write_skill",
                "delete_skill",
                "load_skill",
                "get_time",
                "schedule_check",
                "notify_user",
                "add_task",
                "update_task",
                "list_tasks",
                "delegate_task",
                "message_thread",
                "end_thread",
                "get_thread_files",
                "list_checks",
                "cancel_check",
            ],
            &skills,
            &[
                Memory {
                    computers: false,
                    text: "Ana, 34, lives in Lisbon. Paid on the 25th.".into(),
                    summary: "Who the user is".into(),
                    ..memory(1, true)
                },
                Memory {
                    computers: false,
                    summary: "How their payslip PDF is laid out".into(),
                    ..memory(2, false)
                },
            ],
            &[user_skill()],
            Kind::Main,
        );
        let path = concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/tests/fixtures/system_prompt.txt"
        );
        if std::env::var_os("UPDATE_PROMPT_SNAPSHOT").is_some() {
            std::fs::write(path, &rendered).unwrap();
        }
        let committed = std::fs::read_to_string(path).unwrap_or_default();
        assert!(
            committed == rendered,
            "the system prompt changed: regenerate tests/fixtures/system_prompt.txt with \
             UPDATE_PROMPT_SNAPSHOT=1 cargo test system_prompt_snapshot, and review its diff"
        );
    }

    /// Every condition in the file is one the renderer knows (it panics on
    /// others), and every block is closed.
    #[test]
    fn the_template_is_well_formed() {
        let opens = SYSTEM_PROMPT.matches("{{#if ").count();
        assert_eq!(opens, SYSTEM_PROMPT.matches("{{/if}}").count());
        render(
            SYSTEM_PROMPT,
            "x",
            &[],
            &[],
            &[memory(1, true), memory(2, false)],
            &[user_skill()],
            Kind::Side,
        );
    }
}
