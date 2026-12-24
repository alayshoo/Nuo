//! `run_python`: the agent's calculator and analysis bench (doc 04).

use std::sync::Arc;

use serde::Deserialize;
use serde_json::json;

use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};
use crate::python::{self, Sandbox};

pub struct RunPython {
    sandbox: Arc<Sandbox>,
}

impl RunPython {
    pub fn new(sandbox: Arc<Sandbox>) -> Self {
        Self { sandbox }
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Args {
    #[serde(alias = "script", alias = "source")]
    code: String,
}

/// Generous for analysis scripts, small enough that a runaway model can't
/// fill memory with code.
const MAX_CODE_BYTES: usize = 100 * 1024;

impl Tool for RunPython {
    fn name(&self) -> &'static str {
        "run_python"
    }

    fn description(&self) -> String {
        let cfg = self.sandbox.config();
        format!(
            "Run a Python 3 script in an isolated sandbox and get its stdout and stderr. \
             Use it for every calculation beyond the trivial, and for analysis and charts. \
             Libraries: the standard library plus {libs}; nothing else can be installed. \
             No network. Limits: {secs} s, {mem} MiB of memory. \
             /work/data (read-only) holds every file this conversation has produced so far, \
             from earlier turns and earlier steps of this one (the newest version of each name); \
             list it before writing so you don't replace a file by accident. \
             Write files you want to keep (CSV, JSON, PNG charts) to /work/out: they are \
             shown to the user, who can open, save or share them, and appear in /work/data for \
             later scripts. For a chart, prefer show_chart, which the app draws itself; use a \
             PNG only for what it can't draw (a scatter, a map). \
             Each run starts fresh: no variables survive between runs. \
             Print what you need to see; return values are not captured.",
            libs = python::libraries().join(", "),
            secs = cfg.timeout_secs,
            mem = cfg.memory_mib,
        )
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "code": {"type": "string", "description": "The complete Python script."}
            },
            "required": ["code"],
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let Args { code } = parse_args(args)?;
            if code.len() > MAX_CODE_BYTES {
                return Err(ToolError::InvalidArguments(format!(
                    "code is over {MAX_CODE_BYTES} bytes"
                )));
            }
            let r = self
                .sandbox
                .run(&code, ctx.workspace.files())
                .await
                .map_err(|e| {
                    tracing::error!(error = %e, "python sandbox");
                    ToolError::Failed("the sandbox could not run the script".into())
                })?;
            tracing::info!(
                exit_code = r.exit_code,
                timed_out = r.timed_out,
                duration_ms = r.duration_ms,
                files = r.files.len(),
                "run_python"
            );
            let mut written = Vec::new();
            let mut skipped = r.skipped_files.clone();
            for f in r.files.iter().cloned() {
                let name = f.name.clone();
                if ctx.workspace.put(f) {
                    written.push(name);
                } else {
                    skipped.push(name);
                }
            }
            let mut out = json!({
                "exit_code": r.exit_code,
                "stdout": r.stdout,
                "stderr": r.stderr,
            });
            if r.timed_out {
                out["timed_out"] = json!(true);
            }
            if r.truncated {
                out["output_truncated"] = json!(true);
            }
            if !written.is_empty() {
                out["files_written"] = json!(written);
            }
            if !skipped.is_empty() {
                out["files_not_kept"] = json!(skipped);
            }
            if !ctx.workspace.left_out().is_empty() {
                // Too much for one turn's memory: the oldest weren't loaded.
                out["earlier_files_not_in_work_data"] = json!(ctx.workspace.left_out());
            }
            Ok(out)
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn files_carry_over_between_runs() {
        let Some(sb) = crate::python::tests::sandbox().await else {
            return;
        };
        let tool = RunPython::new(Arc::new(sb));
        let mut ctx = TurnContext::default();
        let out = tool
            .call(
                &mut ctx,
                json!({"code": "open('/work/out/n.txt','w').write('21')"}),
            )
            .await
            .unwrap();
        assert_eq!(out["files_written"], json!(["n.txt"]));
        let out = tool
            .call(
                &mut ctx,
                json!({"code": "print(int(open('/work/data/n.txt').read()) * 2)"}),
            )
            .await
            .unwrap();
        assert_eq!(out["stdout"], "42\n");
        assert_eq!(out["exit_code"], 0);
        assert_eq!(ctx.workspace.files().len(), 1);
    }

    #[tokio::test]
    async fn errors_come_back_as_stderr() {
        let Some(sb) = crate::python::tests::sandbox().await else {
            return;
        };
        let tool = RunPython::new(Arc::new(sb));
        let out = tool
            .call(&mut TurnContext::default(), json!({"code": "1/0"}))
            .await
            .unwrap();
        assert_eq!(out["exit_code"], 1);
        assert!(
            out["stderr"]
                .as_str()
                .unwrap()
                .contains("ZeroDivisionError")
        );

        let err = tool
            .call(&mut TurnContext::default(), json!({"cod": "1"}))
            .await
            .unwrap_err();
        assert!(matches!(err, ToolError::InvalidArguments(_)));
    }
}
