//! Read-only SQL for the model: one `SELECT` (or `WITH … SELECT`) against
//! an open vault, with nothing else allowed.
//!
//! The checks are SQLite's own, not a parse of the text: an authorizer
//! that allows reading and nothing else (no writes, no `ATTACH`, no
//! `PRAGMA`, no transactions, no extension loading, nothing in another
//! database), then `sqlite3_stmt_readonly` on the prepared statement as a
//! second lock. A progress handler stops a query that runs too long, and
//! length limits stop one that builds huge strings, blobs or patterns. All are
//! set for the query only and cleared before the connection goes back (but
//! for `trim(X, Y)`, which stays replaced: see [`TRIMS`]).

use std::{
    collections::HashSet,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use rusqlite::{
    Connection,
    functions::{Context, FunctionFlags},
    hooks::{AuthAction, AuthContext, Authorization},
    limits::Limit,
    types::ValueRef,
};
use serde::Serialize;
use serde_json::Value;

/// How much one query may do.
#[derive(Debug, Clone, Copy)]
pub struct Limits {
    pub timeout: Duration,
    pub max_rows: usize,
    /// Longest string or blob a query may read or build, in bytes. The cost of a
    /// single step (a search, a JSON merge) can grow with its square.
    pub max_value_bytes: i32,
    /// Most bytes a whole result may take: its text and blobs, and each value itself.
    pub max_total_bytes: usize,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            timeout: Duration::from_secs(5),
            max_rows: 100_000,
            max_value_bytes: 250_000,
            max_total_bytes: 50_000_000,
        }
    }
}

#[derive(Debug, Serialize, PartialEq)]
pub struct Rows {
    pub columns: Vec<String>,
    pub rows: Vec<Vec<Value>>,
}

/// Why a query didn't run; every message is meant for the model to act on.
#[derive(Debug, thiserror::Error, PartialEq)]
pub enum QueryError {
    #[error("only reading is allowed: {0}")]
    Refused(String),
    #[error("the query took longer than {0} ms; narrow it or aggregate in SQL")]
    Timeout(u128),
    #[error("more than {0} rows; narrow the query or aggregate in SQL")]
    TooManyRows(usize),
    #[error("the result is over {0} bytes; select fewer or shorter columns")]
    TooLarge(usize),
    #[error("{0}")]
    Sql(String),
}

/// How many of SQLite's steps pass between looks at the clock. One step can
/// search a string as long as the limits allow, so only a few: the vault is
/// held, and can't be locked, while a query runs. SQLite looks only between
/// rows, so a row that is much work, or a large sort, can overrun the limit.
const CLOCK_STEPS: i32 = 10;

/// Longest `LIKE` or `GLOB` pattern, in bytes: matching a long one against a
/// long string is a single step that takes minutes.
const MAX_PATTERN_BYTES: i32 = 1_000;

/// SQLite's own `trim(X, Y)` compares every character of X with every one of
/// Y, all in one step: minutes for two long strings. These take their place,
/// and cost the sum of the two instead.
const TRIMS: [(&str, bool, bool); 3] = [
    ("trim", true, true),
    ("ltrim", true, false),
    ("rtrim", false, true),
];

fn trim(ctx: &Context<'_>, left: bool, right: bool) -> rusqlite::Result<Option<String>> {
    let text = |i: usize| match ctx.get_raw(i) {
        ValueRef::Null => Ok(None),
        ValueRef::Integer(n) => Ok(Some(n.to_string())),
        ValueRef::Text(b) => Ok(Some(String::from_utf8_lossy(b).into_owned())),
        ValueRef::Real(_) | ValueRef::Blob(_) => Err(rusqlite::Error::UserFunctionError(
            "trim(X, Y) takes text: CAST it AS TEXT first".into(),
        )),
    };
    let (Some(s), Some(set)) = (text(0)?, text(1)?) else {
        return Ok(None);
    };
    let set: HashSet<char> = set.chars().collect();
    let mut s = s.as_str();
    if left {
        s = s.trim_start_matches(|c| set.contains(&c));
    }
    if right {
        s = s.trim_end_matches(|c| set.contains(&c));
    }
    Ok(Some(s.to_owned()))
}

/// Puts [`TRIMS`] on a connection, for good: SQLite doesn't go back to its own
/// once they are removed. Only when they aren't there yet, as adding them makes
/// every kept statement be prepared again.
fn replace_trims(conn: &Connection) -> rusqlite::Result<()> {
    // SQLite's own trims a number; these refuse to.
    let own = conn.query_row("SELECT trim(0.5, '')", [], |_| Ok(()));
    if own.is_err() {
        return Ok(());
    }
    let flags = FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC;
    TRIMS.iter().try_for_each(|&(name, left, right)| {
        conn.create_scalar_function(name, 2, flags, move |ctx| trim(ctx, left, right))
    })
}

/// Run `sql` and return every row, or an error saying why not.
pub fn query(conn: &mut Connection, sql: &str, limits: Limits) -> Result<Rows, QueryError> {
    replace_trims(conn).map_err(sql_error)?;
    let refused: Arc<Mutex<Option<String>>> = Arc::default();
    {
        let refused = refused.clone();
        conn.authorizer(Some(move |ctx: AuthContext<'_>| match allowed(&ctx) {
            Ok(()) => Authorization::Allow,
            Err(why) => {
                refused.lock().unwrap().get_or_insert(why);
                Authorization::Deny
            }
        }))
        .map_err(sql_error)?;
    }
    let deadline = Instant::now() + limits.timeout;
    let timed_out = Arc::new(std::sync::atomic::AtomicBool::new(false));
    {
        let timed_out = timed_out.clone();
        conn.progress_handler(
            CLOCK_STEPS,
            Some(move || {
                let over = Instant::now() >= deadline;
                if over {
                    timed_out.store(true, std::sync::atomic::Ordering::Relaxed);
                }
                over
            }),
        )
        .map_err(sql_error)?;
    }
    let old_length = conn
        .set_limit(Limit::SQLITE_LIMIT_LENGTH, limits.max_value_bytes)
        .map_err(sql_error)?;
    let old_pattern = conn
        .set_limit(Limit::SQLITE_LIMIT_LIKE_PATTERN_LENGTH, MAX_PATTERN_BYTES)
        .map_err(sql_error)?;

    let result = run(conn, sql, limits);

    // Cleared whatever happened: the connection is shared with everything else.
    let _ = conn.set_limit(Limit::SQLITE_LIMIT_LENGTH, old_length);
    let _ = conn.set_limit(Limit::SQLITE_LIMIT_LIKE_PATTERN_LENGTH, old_pattern);
    let _ = conn.progress_handler(0, None::<fn() -> bool>);
    let _ = conn.authorizer(None::<fn(AuthContext<'_>) -> Authorization>);

    result.map_err(|e| {
        if let Some(why) = refused.lock().unwrap().take() {
            QueryError::Refused(why)
        } else if timed_out.load(std::sync::atomic::Ordering::Relaxed) {
            QueryError::Timeout(limits.timeout.as_millis())
        } else {
            e
        }
    })
}

fn run(conn: &Connection, sql: &str, limits: Limits) -> Result<Rows, QueryError> {
    let mut stmt = conn.prepare(sql).map_err(sql_error)?;
    if !stmt.readonly() {
        return Err(QueryError::Refused(
            "the statement would change something".into(),
        ));
    }
    let columns: Vec<String> = stmt.column_names().map(str::to_owned).collect();
    if columns.is_empty() {
        return Err(QueryError::Refused("only a query that returns rows".into()));
    }
    let n = columns.len();
    let mut out = Vec::new();
    let mut bytes = 0usize;
    let mut rows = stmt.query([]).map_err(sql_error)?;
    while let Some(row) = rows.next().map_err(sql_error)? {
        if out.len() == limits.max_rows {
            return Err(QueryError::TooManyRows(limits.max_rows));
        }
        let mut values = Vec::with_capacity(n);
        for i in 0..n {
            let v = row.get_ref(i).map_err(sql_error)?;
            bytes += size_of::<Value>();
            if let ValueRef::Text(b) | ValueRef::Blob(b) = v {
                bytes += b.len();
            }
            if bytes > limits.max_total_bytes {
                return Err(QueryError::TooLarge(limits.max_total_bytes));
            }
            values.push(match v {
                ValueRef::Null => Value::Null,
                ValueRef::Integer(v) => v.into(),
                ValueRef::Real(v) => {
                    serde_json::Number::from_f64(v).map_or(Value::Null, Value::Number)
                }
                ValueRef::Text(t) => String::from_utf8_lossy(t).into_owned().into(),
                ValueRef::Blob(b) => format!("<{} bytes>", b.len()).into(),
            });
        }
        out.push(values);
    }
    Ok(Rows { columns, rows: out })
}

fn sql_error(e: rusqlite::Error) -> QueryError {
    QueryError::Sql(match e {
        rusqlite::Error::SqliteFailure(e, _) if e.code == rusqlite::ErrorCode::TooBig => {
            "a value is too long to read or build: leave out long columns, such as \
             records.revert_json"
                .into()
        }
        rusqlite::Error::SqliteFailure(_, Some(msg)) => msg,
        e => e.to_string(),
    })
}

/// What a read-only query may do. Reading any table or view in the vault
/// itself is fine (SQLite's own `sqlite_schema` included, so the model can
/// look the schema up); everything else is refused, with a reason.
fn allowed(ctx: &AuthContext<'_>) -> Result<(), String> {
    match ctx.action {
        AuthAction::Select | AuthAction::Recursive => Ok(()),
        AuthAction::Read { table_name, .. } => match ctx.database_name {
            Some("main") | None => {
                if table_name.starts_with("sqlite_")
                    && !matches!(table_name, "sqlite_schema" | "sqlite_master")
                {
                    Err(format!("{table_name} is internal"))
                } else {
                    Ok(())
                }
            }
            Some(db) => Err(format!("database {db}")),
        },
        AuthAction::Function { function_name } => {
            let f = function_name.to_ascii_lowercase();
            // `unhex(X, Y)` costs X times Y in one step, as `trim` did, and isn't worth
            // replacing; nor are the JSON ones, which can also take gigabytes.
            if matches!(
                f.as_str(),
                "load_extension" | "unhex" | "json_patch" | "jsonb_patch" | "json_pretty"
            ) || f.starts_with("sqlcipher")
                || f.starts_with("sqlite_")
            {
                Err(format!("function {function_name}"))
            } else {
                Ok(())
            }
        }
        AuthAction::Pragma { pragma_name, .. } => Err(format!("PRAGMA {pragma_name}")),
        AuthAction::Attach { .. } | AuthAction::Detach { .. } => Err("ATTACH/DETACH".into()),
        AuthAction::Transaction { .. } | AuthAction::Savepoint { .. } => Err("transactions".into()),
        AuthAction::Insert { .. } | AuthAction::Update { .. } | AuthAction::Delete { .. } => {
            Err("changing rows".into())
        }
        other => Err(format!("{other:?}")),
    }
}

/// Rows as CSV: a header, then one line per row; fields quoted when they
/// need it, nulls left empty.
pub fn to_csv(rows: &Rows) -> String {
    fn field(out: &mut String, v: &str) {
        if v.contains([',', '"', '\n', '\r']) {
            out.push('"');
            out.push_str(&v.replace('"', "\"\""));
            out.push('"');
        } else {
            out.push_str(v);
        }
    }
    let mut out = String::new();
    for (i, c) in rows.columns.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        field(&mut out, c);
    }
    out.push('\n');
    for row in &rows.rows {
        for (i, v) in row.iter().enumerate() {
            if i > 0 {
                out.push(',');
            }
            match v {
                Value::Null => {}
                Value::String(s) => field(&mut out, s),
                other => field(&mut out, &other.to_string()),
            }
        }
        out.push('\n');
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch(
            "CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, amount TEXT, r REAL, b BLOB);
             INSERT INTO t VALUES (1, 'a', '1.50', 0.5, x'0102'), (2, 'b,\"c\"', '-2', NULL, NULL);
             CREATE VIEW v AS SELECT name FROM t;",
        )
        .unwrap();
        c
    }

    fn q(c: &mut Connection, sql: &str) -> Result<Rows, QueryError> {
        query(c, sql, Limits::default())
    }

    #[test]
    fn wide_results_of_numbers_and_nulls_count_too() {
        let mut c = Connection::open_in_memory().unwrap();
        let limits = Limits {
            max_total_bytes: 100_000,
            ..Limits::default()
        };
        for cell in ["1", "NULL", "0.5"] {
            let sql = format!(
                "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 1000) \
                 SELECT {} FROM n",
                vec![cell; 1000].join(", ")
            );
            assert_eq!(
                query(&mut c, &sql, limits).unwrap_err(),
                QueryError::TooLarge(100_000),
                "{cell}"
            );
        }
    }

    #[test]
    fn reads_tables_views_and_the_schema() {
        let mut c = db();
        let r = q(&mut c, "SELECT id, name, amount, r, b FROM t ORDER BY id").unwrap();
        assert_eq!(r.columns, ["id", "name", "amount", "r", "b"]);
        assert_eq!(
            r.rows[0],
            vec![
                Value::from(1),
                "a".into(),
                "1.50".into(),
                Value::from(0.5),
                "<2 bytes>".into()
            ]
        );
        assert_eq!(q(&mut c, "SELECT * FROM v").unwrap().rows.len(), 2);
        assert!(q(&mut c, "SELECT sql FROM sqlite_schema").is_ok());
        assert!(
            q(
                &mut c,
                "WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<5) SELECT sum(x) FROM n"
            )
            .is_ok()
        );
    }

    #[test]
    fn a_query_of_slow_steps_is_stopped_in_time() {
        // Few steps, each one searching a long string: the clock has to be
        // looked at between them, not every so many thousand steps.
        let mut c = db();
        let trims = ["trim", "ltrim", "rtrim"].map(|f| {
            format!(
                "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 900)
                 SELECT sum(length({f}(replace(hex(zeroblob(100000 + i % 2)), '0', 'a'),
                                       replace(hex(zeroblob(40000)), '0', 'b') || 'a'))) FROM n"
            )
        });
        for sql in trims.iter().map(String::as_str).chain([
            "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 900)
             SELECT sum(instr(replace(hex(zeroblob(50000 + i % 2)), '0', 'a'),
                              replace(hex(zeroblob(25000)), '0', 'a') || 'b')) FROM n",
            "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 900)
             SELECT sum(replace(hex(zeroblob(50000 + i % 2)), '0', 'a')
                        LIKE '%' || replace(hex(zeroblob(10000)), '0', 'a') || 'b') FROM n",
        ]) {
            let started = Instant::now();
            let limits = Limits {
                timeout: Duration::from_millis(100),
                ..Limits::default()
            };
            assert!(query(&mut c, sql, limits).is_err(), "{sql}");
            assert!(started.elapsed() < Duration::from_secs(5), "{sql}");
        }
    }

    #[test]
    fn trimming_is_as_sqlite_does_it() {
        let (mut c, plain) = (db(), db());
        for args in [
            "'xxhixx', 'x'",
            "'  hi ', ' '",
            "'abcba', 'ab'",
            "'éèaé', 'éè'",
            "'aaa', 'a'",
            "'aaa', ''",
            "'', 'a'",
            "NULL, 'a'",
            "'a', NULL",
            "1001, 1",
        ] {
            for f in ["trim", "ltrim", "rtrim"] {
                let sql = format!("SELECT {f}({args}), typeof({f}({args})), {f}('  a ')");
                let theirs: (Option<String>, String, String) = plain
                    .query_row(&sql, [], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
                    .unwrap();
                let ours = q(&mut c, &sql).unwrap().rows.remove(0);
                let theirs = [
                    theirs.0.map_or(Value::Null, Value::from),
                    theirs.1.into(),
                    theirs.2.into(),
                ];
                assert_eq!(ours, theirs, "{sql}");
            }
        }
        assert!(q(&mut c, "SELECT trim(1.5, '5')").is_err());
        // There for whatever else uses the connection too.
        let after: String = c
            .query_row("SELECT rtrim('1.50', '0')", [], |r| r.get(0))
            .unwrap();
        assert_eq!(after, "1.5");
    }

    #[test]
    fn refuses_anything_but_reading() {
        let mut c = db();
        for sql in [
            "DELETE FROM t",
            "UPDATE t SET name = 'x'",
            "INSERT INTO t (name) VALUES ('x')",
            "DROP TABLE t",
            "CREATE TABLE u (x)",
            "PRAGMA table_info(t)",
            "SELECT * FROM pragma_table_info('t')",
            "ATTACH 'x.db' AS x",
            "BEGIN",
            "SELECT load_extension('x')",
            "SELECT unhex('00', 'x')",
            "SELECT json_patch('{}', '{}')",
            "SELECT json_pretty('{}', ' ')",
            "SELECT sqlcipher_export('x')",
        ] {
            let e = q(&mut c, sql).unwrap_err();
            assert!(
                matches!(e, QueryError::Refused(_) | QueryError::Sql(_)),
                "{sql}: {e:?}"
            );
        }
        assert!(matches!(
            q(&mut c, "DELETE FROM t").unwrap_err(),
            QueryError::Refused(_)
        ));
        assert!(q(&mut c, "SELECT 1; DELETE FROM t").is_err());
        assert_eq!(q(&mut c, "SELECT count(*) FROM t").unwrap().rows[0][0], 2);
    }

    #[test]
    fn hooks_are_cleared_afterwards() {
        let mut c = db();
        q(&mut c, "SELECT 1").unwrap();
        let _ = q(&mut c, "DELETE FROM t");
        c.execute("DELETE FROM t WHERE id = 1", []).unwrap();
        c.execute_batch("PRAGMA user_version = 3").unwrap();
        c.query_row("SELECT length(zeroblob(2000000))", [], |_| Ok(()))
            .unwrap();
    }

    #[test]
    fn stops_long_and_large_queries() {
        let mut c = db();
        let slow =
            "WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n) SELECT count(*) FROM n";
        let limits = Limits {
            timeout: Duration::from_millis(200),
            ..Limits::default()
        };
        assert_eq!(query(&mut c, slow, limits), Err(QueryError::Timeout(200)));
        let small = Limits {
            max_rows: 1,
            ..Limits::default()
        };
        assert_eq!(
            query(&mut c, "SELECT * FROM t", small),
            Err(QueryError::TooManyRows(1))
        );
        assert!(matches!(
            q(&mut c, "SELECT zeroblob(5000000)"),
            Err(QueryError::Sql(why)) if why.contains("leave out long columns")
        ));
        let tight = Limits {
            max_total_bytes: 1000,
            ..Limits::default()
        };
        assert_eq!(
            query(
                &mut c,
                "WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<10) SELECT printf('%.*c', 200, 'x') FROM n",
                tight
            ),
            Err(QueryError::TooLarge(1000))
        );
    }

    #[test]
    fn csv_quotes_what_needs_it() {
        let mut c = db();
        let r = q(&mut c, "SELECT id, name, r FROM t ORDER BY id").unwrap();
        assert_eq!(to_csv(&r), "id,name,r\n1,a,0.5\n2,\"b,\"\"c\"\"\",\n");
    }
}
