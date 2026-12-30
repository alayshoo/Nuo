//! The finance skill's tools (doc 04): reading the ledger with SQL, and
//! proposing changes for the user to review.

use std::sync::Arc;

use serde::Deserialize;
use serde_json::json;

use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};
use super::{lenient, replaces};
use crate::{
    finance::changes::{self, ApplyError, ChangeInput},
    proposals::Proposed,
    python::{self, File},
    readonly::{self, Limits, QueryError, Rows},
    vault::{Domain, VaultError, Vaults},
};

/// Rows returned in full; past this the model is asked to save them.
const MAX_INLINE_ROWS: usize = 200;
/// Rows shown when there are too many, or when they were saved to a file.
const PREVIEW_ROWS: usize = 20;
const MAX_SQL_BYTES: usize = 20 * 1024;

/// `finance_query`: one read-only SQL query over the finance vault.
pub struct FinanceQuery;

impl FinanceQuery {
    pub const NAME: &'static str = "finance_query";
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Args {
    #[serde(alias = "query")]
    sql: String,
    #[serde(default, deserialize_with = "lenient::opt_text")]
    save_as: Option<String>,
}

impl Tool for FinanceQuery {
    fn name(&self) -> &'static str {
        Self::NAME
    }

    fn description(&self) -> String {
        format!(
            "Run one read-only SQLite query (SELECT or WITH ... SELECT) on the user's finance \
             ledger and get the rows back. Up to {MAX_INLINE_ROWS} rows come back in full; with \
             save_as, every row is saved as a CSV in /work/data for run_python and only a \
             preview comes back. Nothing can be changed with this tool."
        )
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "sql": {"type": "string", "description": "One SELECT statement."},
                "save_as": {
                    "type": "string",
                    "description": "Optional file name ending in .csv (letters, digits, . _ -): save every row there."
                }
            },
            "required": ["sql"],
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let Args { sql, save_as } = parse_args(args)?;
            let save_as = save_as
                .map(|n| n.trim().trim_start_matches("/work/data/").to_string())
                .filter(|n| !n.is_empty());
            if sql.len() > MAX_SQL_BYTES {
                return Err(ToolError::InvalidArguments(format!(
                    "sql is over {MAX_SQL_BYTES} bytes"
                )));
            }
            if let Some(name) = &save_as
                && (!name.ends_with(".csv") || !python::valid_file_name(name))
            {
                return Err(ToolError::InvalidArguments(
                    "save_as: a plain file name ending in .csv (letters, digits, . _ -)".into(),
                ));
            }
            let vaults = ctx.vaults.clone().ok_or_else(unavailable)?;
            let rows = run(vaults, sql).await?;
            let count = rows.rows.len();
            match save_as {
                Some(name) => {
                    let csv = readonly::to_csv(&rows);
                    if !ctx.workspace.put(File {
                        name: name.clone(),
                        bytes: csv.into_bytes(),
                    }) {
                        return Err(ToolError::Failed(
                            "no room left for this turn's files; save fewer rows".into(),
                        ));
                    }
                    Ok(json!({
                        "columns": rows.columns,
                        "row_count": count,
                        "file": format!("/work/data/{name}"),
                        "preview": &rows.rows[..count.min(PREVIEW_ROWS)],
                    }))
                }
                None if count > MAX_INLINE_ROWS => Ok(json!({
                    "columns": rows.columns,
                    "row_count": count,
                    "rows": &rows.rows[..PREVIEW_ROWS],
                    "note": format!(
                        "only the first {PREVIEW_ROWS} of {count} rows are shown: aggregate in SQL, \
                         or run it again with save_as to work on every row in run_python"
                    ),
                })),
                None => Ok(json!({
                    "columns": rows.columns,
                    "row_count": count,
                    "rows": rows.rows,
                })),
            }
        })
    }
}

/// `propose_changes`: a batch of changes to the ledger, checked against the
/// data and stored for the user to approve or reject.
pub struct ProposeChanges;

impl ProposeChanges {
    pub const NAME: &'static str = "propose_changes";
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ProposeArgs {
    #[serde(deserialize_with = "lenient::text")]
    summary: String,
    #[serde(default)]
    changes: Option<serde_json::Value>,
    #[serde(default, deserialize_with = "lenient::opt_text")]
    file: Option<String>,
    #[serde(default, deserialize_with = "lenient::ints")]
    replaces: Vec<i64>,
}

impl Tool for ProposeChanges {
    fn name(&self) -> &'static str {
        Self::NAME
    }

    fn description(&self) -> String {
        "Propose changes to the finance ledger. Nothing is applied: the user sees them as a card \
         and approves or rejects the whole batch. The changes are checked against the data first; \
         if anything is wrong you get an error to fix and nothing is proposed. Give the changes \
         inline, or for many of them write a JSON file to /work/out with run_python and pass its \
         name as file (the file holds the same array). To correct a proposal still waiting for \
         the user, propose it again in full with replaces, never as a second one."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        let entities: Vec<&str> = changes::Entity::ALL.iter().map(|e| e.as_str()).collect();
        json!({
            "type": "object",
            "properties": {
                "summary": {
                    "type": "string",
                    "description": "One line saying what the batch does, shown as the card's title."
                },
                "changes": {
                    "type": "array",
                    "description": "Applied in order.",
                    "items": {
                        "type": "object",
                        "properties": {
                            "op": {"type": "string", "enum": ["create", "update", "delete"]},
                            "entity": {"type": "string", "enum": entities},
                            "id": {"type": "integer", "description": "The row to update or delete."},
                            "ref": {"type": "string", "description": "A name for a row this batch creates, so later changes can use it in place of an id."},
                            "fields": {"type": "object", "description": "Field values: for update only those that change."}
                        },
                        "required": ["op", "entity"],
                        "additionalProperties": false
                    }
                },
                "file": {
                    "type": "string",
                    "description": "Instead of changes: the name of a JSON file you wrote to /work/out (it is then in /work/data) holding the array."
                },
                "replaces": replaces::schema()
            },
            "required": ["summary"],
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let ProposeArgs {
                summary,
                changes: inline,
                file,
                replaces: corrected,
            } = parse_args(args)?;
            // One line: line breaks and tabs become spaces.
            let summary = summary
                .split(|c: char| c.is_control())
                .map(str::trim)
                .filter(|p| !p.is_empty())
                .collect::<Vec<_>>()
                .join(" ");
            if summary.is_empty()
                || summary.chars().count() > changes::MAX_SUMMARY_CHARS
                || summary.chars().any(char::is_control)
            {
                return Err(ToolError::InvalidArguments(format!(
                    "summary: one line of 1 to {} characters",
                    changes::MAX_SUMMARY_CHARS
                )));
            }
            let file = file.filter(|f| !f.trim().is_empty());
            let raw = match (inline, file) {
                (Some(_), Some(_)) => {
                    return Err(ToolError::InvalidArguments(
                        "give either changes or file, not both".into(),
                    ));
                }
                (Some(c), None) => c,
                (None, Some(name)) => {
                    let name = name
                        .trim_start_matches("/work/data/")
                        .trim_start_matches("/work/out/");
                    let f = ctx
                        .workspace
                        .open(ctx.vaults.as_ref(), name)
                        .await?
                        .ok_or_else(|| {
                            ToolError::InvalidArguments(format!("no file {name:?} in /work/data"))
                        })?;
                    serde_json::from_slice(&f.bytes).map_err(|e| {
                        ToolError::InvalidArguments(format!("{name} is not valid JSON: {e}"))
                    })?
                }
                _ => {
                    return Err(ToolError::InvalidArguments(
                        "give either changes or file".into(),
                    ));
                }
            };
            let input = ChangeInput::list(raw).map_err(ToolError::InvalidArguments)?;
            let parsed = changes::parse(input).map_err(ToolError::InvalidArguments)?;
            let vaults = ctx.vaults.clone().ok_or_else(unavailable)?;
            let replaces = replaces::find(ctx, "finance", corrected).await?;
            let title = summary.clone();
            let previewed = tokio::task::spawn_blocking(move || {
                vaults.with_conn_try(Domain::Finance, |c| {
                    Ok::<_, VaultError>(changes::preview(c, &title, parsed))
                })
            })
            .await
            .map_err(|_| ToolError::Failed("checking the changes failed".into()))?
            .map_err(|e| match e {
                VaultError::Locked => unavailable(),
                e => {
                    tracing::error!(error = %e, "previewing changes");
                    ToolError::Failed("checking the changes failed".into())
                }
            })?;
            let (checked, view) = match previewed {
                Ok(v) => v,
                Err(ApplyError::Db(e)) => {
                    tracing::error!(error = %e, "previewing changes");
                    return Err(ToolError::Failed("checking the changes failed".into()));
                }
                Err(e) => return Err(ToolError::Failed(e.to_string())),
            };
            let counts = view["counts"].clone();
            let id = replaces::reserve_id(ctx).await?;
            let replaced = replaces.settle(ctx);
            ctx.proposals.push(Proposed {
                id,
                call_id: ctx.call_id.clone(),
                summary: summary.clone(),
                changes: crate::proposals::Batch::Finance(checked),
                view,
                replaces: replaced,
            });
            let mut out = json!({
                "proposal": id,
                "status": "pending",
                "summary": summary,
                "counts": counts,
                "meaning": "Checked and waiting for the user's review: nothing is applied yet. \
                            Tell the user what you proposed; don't assume it was applied.",
            });
            replaces.tell(id, &mut out);
            Ok(out)
        })
    }
}

fn unavailable() -> ToolError {
    ToolError::Failed("the finance data isn't available right now".into())
}

async fn run(vaults: Arc<Vaults>, sql: String) -> Result<Rows, ToolError> {
    tokio::task::spawn_blocking(move || {
        vaults.with_conn_mut(Domain::Finance, |c| {
            Ok::<_, VaultError>(readonly::query(c, &sql, Limits::default()))
        })
    })
    .await
    .map_err(|_| ToolError::Failed("the query failed".into()))?
    .map_err(|e| match e {
        VaultError::Locked => unavailable(),
        e => {
            tracing::error!(error = %e, "finance query");
            ToolError::Failed("the query failed".into())
        }
    })?
    .map_err(|e: QueryError| ToolError::Failed(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        finance::strata,
        keys::KdfParams,
        vault::{Secret, Vaults},
    };

    /// Vaults with the Strata fixture imported into finance.
    pub(crate) fn vaults() -> (tempfile::TempDir, Arc<Vaults>) {
        let dir = tempfile::tempdir().unwrap();
        let vaults = Arc::new(Vaults::new(dir.path()));
        vaults
            .init(b"pass", KdfParams::with_costs(64, 1, 1))
            .unwrap();
        vaults.unlock_all(Secret::Passphrase(b"pass")).unwrap();
        let json = std::fs::read(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/tests/fixtures/strata-backup.json"
        ))
        .unwrap();
        let (created_at, ledger) = strata::parse(&json).unwrap();
        vaults
            .with_conn_try(Domain::Finance, |c| {
                strata::write(c, &ledger, created_at, false)
            })
            .unwrap();
        (dir, vaults)
    }

    fn ctx(vaults: &Arc<Vaults>) -> TurnContext {
        TurnContext {
            vaults: Some(vaults.clone()),
            ..TurnContext::default()
        }
    }

    #[tokio::test]
    async fn reads_the_ledger_and_its_views() {
        let (_dir, vaults) = vaults();
        let mut ctx = ctx(&vaults);
        for view in [
            "v_transactions",
            "v_products",
            "v_latest_snapshots",
            "v_categories",
        ] {
            let r = FinanceQuery
                .call(
                    &mut ctx,
                    json!({"sql": format!("SELECT count(*) AS n FROM {view}")}),
                )
                .await
                .unwrap();
            assert!(r["rows"][0][0].as_i64().unwrap() > 0, "{view}: {r}");
        }
        let r = FinanceQuery
            .call(
                &mut ctx,
                json!({"sql": "SELECT count(*) FROM v_transactions WHERE top_category IS NOT NULL"}),
            )
            .await
            .unwrap();
        assert_eq!(r["columns"], json!(["count(*)"]));
    }

    #[tokio::test]
    async fn liabilities_are_negative_in_latest_snapshots() {
        let (_dir, vaults) = vaults();
        vaults
            .with_conn(Domain::Finance, |c| {
                c.execute_batch(
                    "INSERT INTO institutions (id, name, type, created_at) VALUES (900, 'B', 'bank', 0);
                     INSERT INTO asset_classes (id, name, series, is_liability) VALUES (900, 'Loan', 'teal', 1);
                     INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
                       VALUES (900, 900, 900, 'Mortgage', 'EUR', 0);
                     INSERT INTO snapshots (product_id, date, value) VALUES (900, '2026-01-01', '1000.00'),
                                                                           (900, '2026-02-01', '990.50');",
                )
            })
            .unwrap();
        let r = FinanceQuery
            .call(
                &mut ctx(&vaults),
                json!({"sql": "SELECT date, value, signed_value FROM v_latest_snapshots WHERE product_id = 900"}),
            )
            .await
            .unwrap();
        assert_eq!(r["rows"], json!([["2026-02-01", "990.50", "-990.50"]]));
    }

    #[tokio::test]
    async fn the_model_sees_what_a_holding_holds_after_a_sale() {
        let (_dir, vaults) = vaults();
        vaults
            .with_conn(Domain::Finance, |c| {
                c.execute_batch(
                    "INSERT INTO institutions (id, name, type, created_at) VALUES (901, 'Test broker 901', 'broker', 0);
                     INSERT INTO asset_classes (id, name, series) VALUES (901, 'Test ETFs 901', 'jade');
                     INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
                       VALUES (901, 901, 901, 'ETF', 'EUR', 0);
                     INSERT INTO snapshots (product_id, date, value, quantity) VALUES (901, '2026-01-01', '300', '3');
                     INSERT INTO transactions (product_id, date, amount, description, kind, quantity, created_at)
                       VALUES (901, '2026-01-15', '-46.20', 'Sell', 'trade', '-0.44', 0);
                     INSERT INTO goals (id, name, target, currency, series, created_at)
                       VALUES (901, 'House', '10000', 'EUR', 'teal', 0);
                     INSERT INTO goal_sources (goal_id, product_id, amount, currency, units)
                       VALUES (901, 901, '315', 'EUR', '3');",
                )
            })
            .unwrap();
        let mut ctx = ctx(&vaults);
        let r = FinanceQuery
            .call(&mut ctx, json!({"sql": "SELECT value, round(units, 2), value_date FROM v_held WHERE product_id = 901"}))
            .await
            .unwrap();
        assert_eq!(r["rows"], json!([[268.8, 2.56, "2026-01-15"]]), "{r}");
        let r = FinanceQuery
            .call(
                &mut ctx,
                json!({"sql": "SELECT price FROM v_unit_prices WHERE product_id = 901"}),
            )
            .await
            .unwrap();
        assert_eq!(r["rows"], json!([[105.0]]), "{r}");
        // Three units promised, 2.56 left.
        let r = FinanceQuery
            .call(&mut ctx, json!({"sql": "SELECT committed, value, over_committed FROM v_commitments WHERE product_id = 901"}))
            .await
            .unwrap();
        assert_eq!(r["rows"], json!([[315.0, 268.8, 1]]), "{r}");
    }

    #[tokio::test]
    async fn many_rows_are_previewed_or_saved() {
        let (_dir, vaults) = vaults();
        let mut ctx = ctx(&vaults);
        let sql = "WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x < 500) SELECT x FROM n";
        let r = FinanceQuery
            .call(&mut ctx, json!({"sql": sql}))
            .await
            .unwrap();
        assert_eq!(r["row_count"], 500);
        assert_eq!(r["rows"].as_array().unwrap().len(), PREVIEW_ROWS);
        assert!(r["note"].as_str().unwrap().contains("save_as"));

        let r = FinanceQuery
            .call(&mut ctx, json!({"sql": sql, "save_as": "n.csv"}))
            .await
            .unwrap();
        assert_eq!(r["file"], "/work/data/n.csv");
        let file = &ctx.workspace.files()[0];
        assert_eq!(file.name, "n.csv");
        assert!(String::from_utf8_lossy(&file.bytes).starts_with("x\n1\n2\n"));

        assert!(matches!(
            FinanceQuery
                .call(&mut ctx, json!({"sql": sql, "save_as": "../x.csv"}))
                .await,
            Err(ToolError::InvalidArguments(_))
        ));
    }

    #[tokio::test]
    async fn writes_and_other_vaults_are_refused() {
        let (_dir, vaults) = vaults();
        let mut ctx = ctx(&vaults);
        for sql in [
            "DELETE FROM transactions",
            "ATTACH 'x' AS x",
            "PRAGMA key = 'x'",
        ] {
            let e = FinanceQuery
                .call(&mut ctx, json!({"sql": sql}))
                .await
                .unwrap_err();
            assert!(e.to_string().contains("only reading"), "{sql}: {e}");
        }
        let left: i64 = vaults
            .with_conn(Domain::Finance, |c| {
                c.query_row("SELECT count(*) FROM transactions", [], |r| r.get(0))
            })
            .unwrap();
        assert!(left > 0);
    }

    #[tokio::test]
    async fn a_locked_vault_is_said_plainly() {
        let (_dir, vaults) = vaults();
        vaults.lock(Domain::Finance);
        let e = FinanceQuery
            .call(&mut ctx(&vaults), json!({"sql": "SELECT 1"}))
            .await
            .unwrap_err();
        assert_eq!(e.to_string(), "the finance data isn't available right now");
        let e = FinanceQuery
            .call(&mut TurnContext::default(), json!({"sql": "SELECT 1"}))
            .await
            .unwrap_err();
        assert_eq!(e.to_string(), "the finance data isn't available right now");
    }

    #[tokio::test]
    async fn changes_can_come_from_a_file() {
        let (_dir, vaults) = vaults();
        let mut ctx = ctx(&vaults);
        ctx.call_id = "c9".into();
        let batch = json!([{"op": "create", "entity": "goal", "fields": {"name": "Bike", "target": "500", "series": "jade"}}]);
        ctx.workspace.put(File {
            name: "changes.json".into(),
            bytes: batch.to_string().into_bytes(),
        });
        let r = ProposeChanges
            .call(
                &mut ctx,
                json!({"summary": "A goal", "file": "/work/out/changes.json"}),
            )
            .await
            .unwrap();
        assert_eq!(r["status"], "pending");
        assert_eq!(ctx.proposals.len(), 1);
        assert_eq!(ctx.proposals[0].call_id, "c9");
        assert_eq!(ctx.proposals[0].view["changes"][0]["after"]["name"], "Bike");
        for bad in [
            json!({"summary": "x", "file": "missing.json"}),
            json!({"summary": "x"}),
            json!({"summary": "x", "changes": [], "file": "changes.json"}),
            json!({"summary": "", "changes": batch}),
            json!({"summary": "x", "changes": [{"op": "create", "entity": "goal", "fields": {"name": "B"}}]}),
        ] {
            assert!(
                matches!(
                    ProposeChanges.call(&mut ctx, bad.clone()).await,
                    Err(ToolError::InvalidArguments(_))
                ),
                "{bad}"
            );
        }
        assert_eq!(ctx.proposals.len(), 1);
    }

    /// The skill's instructions list every field the code accepts.
    #[test]
    fn the_skill_lists_every_field() {
        let skill = crate::agent::skills::catalog()
            .iter()
            .find(|s| s.name == "finance")
            .unwrap();
        for e in changes::Entity::ALL {
            let line = skill
                .instructions
                .lines()
                .find(|l| l.starts_with(&format!("- **{}**:", e.as_str())))
                .unwrap_or_else(|| panic!("no line for {}", e.as_str()));
            for f in e.field_names() {
                assert!(line.contains(f), "{}: {f}", e.as_str());
            }
        }
    }
}
