//! The finance skill's tools (doc 04): reading the ledger with SQL.

use std::sync::Arc;

use serde::Deserialize;
use serde_json::json;

use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};
use crate::{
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
    sql: String,
    #[serde(default)]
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
}
