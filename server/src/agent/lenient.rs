//! Reading what the model sends as generously as it can be read.
//!
//! Models get the shape of tool arguments slightly wrong all the time:
//! `null` for "no arguments", numbers in quotes, `"true"` for true, the
//! arguments JSON-encoded twice, a code fence around them, a stray key.
//! Refusing those makes the model retry, often the same way. So anything
//! with one sensible reading is read that way, and only what is truly
//! ambiguous or missing is refused, with an error that says what to send.

use serde::{Deserialize, Deserializer};
use serde_json::{Map, Value};

/// The raw `arguments` string of a tool call, as a JSON value. Empty,
/// `null`, fenced, followed by stray text or encoded twice: all read.
pub fn raw_arguments(raw: &str) -> Result<Value, String> {
    let mut s = raw.trim();
    // ```json … ```
    if let Some(rest) = s.strip_prefix("```") {
        let rest = rest.trim_start_matches(|c: char| c.is_ascii_alphanumeric());
        s = rest.strip_suffix("```").unwrap_or(rest).trim();
    }
    if s.is_empty() {
        return Ok(Value::Object(Map::new()));
    }
    let v = match serde_json::from_str::<Value>(s) {
        Ok(v) => v,
        // A valid value followed by stray text: take the value. Not when
        // what follows is more JSON: which one was meant isn't clear.
        Err(e) => {
            let mut values = serde_json::Deserializer::from_str(s).into_iter::<Value>();
            let first = values
                .next()
                .and_then(Result::ok)
                .ok_or_else(|| e.to_string())?;
            let rest = s[values.byte_offset()..].trim_start();
            if rest.starts_with(['{', '[', '"']) {
                return Err("more than one JSON value; send exactly one object".into());
            }
            first
        }
    };
    Ok(arguments(v))
}

/// Arguments as a tool reads them: `null` is no arguments, a string that
/// holds a JSON object is that object, and a key set to `null` is a key
/// left out (so optional arguments take their default). Keys a tool
/// doesn't know are still refused, as a misspelt key would otherwise be
/// dropped silently: serde's error names the keys it takes.
pub fn arguments(v: Value) -> Value {
    match v {
        Value::Null => Value::Object(Map::new()),
        Value::String(s) => match serde_json::from_str::<Value>(s.trim()) {
            Ok(inner @ (Value::Object(_) | Value::Null)) => arguments(inner),
            _ => Value::String(s),
        },
        Value::Object(m) => Value::Object(m.into_iter().filter(|(_, v)| !v.is_null()).collect()),
        other => other,
    }
}

/// A whole number, or one written as text (`"12"`, `"12.0"`). Nothing
/// rounded, nothing out of range, no exponents.
pub fn int_of(v: &Value) -> Option<i64> {
    match v {
        Value::Number(n) => n.as_i64().or_else(|| {
            n.as_f64()
                .filter(|f| f.fract() == 0.0 && f.abs() < 9_007_199_254_740_992.0)
                .map(|f| f as i64)
        }),
        Value::String(s) => {
            let s = s.trim();
            let whole = match s.split_once('.') {
                Some((w, zeros)) if !zeros.is_empty() && zeros.bytes().all(|b| b == b'0') => w,
                Some(_) => return None,
                None => s,
            };
            whole.parse::<i64>().ok()
        }
        _ => None,
    }
}

/// True or false, also as text (`"true"`, `"no"`) or 1 and 0.
pub fn bool_of(v: &Value) -> Option<bool> {
    match v {
        Value::Bool(b) => Some(*b),
        Value::Number(_) => match int_of(v) {
            Some(1) => Some(true),
            Some(0) => Some(false),
            _ => None,
        },
        Value::String(s) => match s.trim().to_ascii_lowercase().as_str() {
            "true" | "yes" | "1" => Some(true),
            "false" | "no" | "0" => Some(false),
            _ => None,
        },
        _ => None,
    }
}

/// Text; a number or true/false is taken as its text.
pub fn text_of(v: &Value) -> Option<String> {
    match v {
        Value::String(s) => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        Value::Bool(b) => Some(b.to_string()),
        _ => None,
    }
}

// For `#[serde(deserialize_with = …)]`.

pub fn int<'de, D: Deserializer<'de>>(d: D) -> Result<i64, D::Error> {
    let v = Value::deserialize(d)?;
    int_of(&v).ok_or_else(|| serde::de::Error::custom(format!("expected a whole number, not {v}")))
}

pub fn opt_int<'de, D: Deserializer<'de>>(d: D) -> Result<Option<i64>, D::Error> {
    match Value::deserialize(d)? {
        Value::Null => Ok(None),
        Value::String(s) if s.trim().is_empty() => Ok(None),
        v => int_of(&v)
            .map(Some)
            .ok_or_else(|| serde::de::Error::custom(format!("expected a whole number, not {v}"))),
    }
}

pub fn opt_bool<'de, D: Deserializer<'de>>(d: D) -> Result<Option<bool>, D::Error> {
    match Value::deserialize(d)? {
        Value::Null => Ok(None),
        v => bool_of(&v)
            .map(Some)
            .ok_or_else(|| serde::de::Error::custom(format!("expected true or false, not {v}"))),
    }
}

pub fn text<'de, D: Deserializer<'de>>(d: D) -> Result<String, D::Error> {
    let v = Value::deserialize(d)?;
    text_of(&v).ok_or_else(|| serde::de::Error::custom(format!("expected text, not {v}")))
}

pub fn opt_text<'de, D: Deserializer<'de>>(d: D) -> Result<Option<String>, D::Error> {
    match Value::deserialize(d)? {
        Value::Null => Ok(None),
        v => text_of(&v)
            .map(Some)
            .ok_or_else(|| serde::de::Error::custom(format!("expected text, not {v}"))),
    }
}

/// A list of whole numbers; a single one, or a list written as text, is read too.
pub fn ints<'de, D: Deserializer<'de>>(d: D) -> Result<Vec<i64>, D::Error> {
    let v = match Value::deserialize(d)? {
        Value::String(s) if s.trim().is_empty() => Value::Null,
        Value::String(s) => serde_json::from_str(&s).unwrap_or(Value::String(s)),
        v => v,
    };
    let list = match v {
        Value::Null => Vec::new(),
        Value::Array(list) => list,
        one => vec![one],
    };
    list.iter()
        .map(|v| {
            int_of(v).ok_or_else(|| {
                serde::de::Error::custom(format!("expected a whole number, not {v}"))
            })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_list_of_numbers_is_read_however_it_is_written() {
        #[derive(serde::Deserialize)]
        struct Args {
            #[serde(default, deserialize_with = "super::ints")]
            ids: Vec<i64>,
        }
        let read = |v| serde_json::from_value::<Args>(v).map(|a| a.ids);
        assert!(read(json!({})).unwrap().is_empty());
        assert!(read(json!({"ids": ""})).unwrap().is_empty());
        for v in [
            json!([12]),
            json!(12),
            json!("12"),
            json!("[12]"),
            json!(["12"]),
        ] {
            assert_eq!(read(json!({"ids": v})).unwrap(), [12]);
        }
        assert!(read(json!({"ids": ["Rent"]})).is_err());
    }

    use super::*;
    use serde_json::json;

    #[test]
    fn reads_arguments_however_they_come() {
        for raw in ["", "  ", "null", "{}", "\"null\"", "\"{}\""] {
            assert_eq!(raw_arguments(raw).unwrap(), json!({}), "{raw:?}");
        }
        let want = json!({"sql": "SELECT 1"});
        for raw in [
            r#"{"sql": "SELECT 1"}"#,
            r#"{"sql": "SELECT 1", "save_as": null}"#,
            r#""{\"sql\": \"SELECT 1\"}""#,
            "```json\n{\"sql\": \"SELECT 1\"}\n```",
            "```\n{\"sql\": \"SELECT 1\"}```",
            r#"{"sql": "SELECT 1"} trailing"#,
        ] {
            assert_eq!(raw_arguments(raw).unwrap(), want, "{raw:?}");
        }
        assert!(raw_arguments(r#"{"sql": "SELECT 1"}{"sql": "again"}"#).is_err());
        assert!(raw_arguments("{\"sql\": ").is_err());
        assert!(raw_arguments("not json").is_err());
    }

    #[test]
    fn reads_values_however_they_come() {
        assert_eq!(int_of(&json!("12")), Some(12));
        assert_eq!(int_of(&json!(" 12 ")), Some(12));
        assert_eq!(int_of(&json!(12.0)), Some(12));
        assert_eq!(int_of(&json!("12.0")), Some(12));
        assert_eq!(int_of(&json!("12.5")), None);
        assert_eq!(int_of(&json!("twelve")), None);
        assert_eq!(int_of(&json!("1e3")), None);
        assert_eq!(int_of(&json!(1e30)), None);
        assert_eq!(int_of(&json!("99999999999999999999")), None);
        assert_eq!(int_of(&json!("12.")), None);
        assert_eq!(bool_of(&json!("True")), Some(true));
        assert_eq!(bool_of(&json!(0)), Some(false));
        assert_eq!(bool_of(&json!("maybe")), None);
        assert_eq!(text_of(&json!(5)), Some("5".into()));
        assert_eq!(text_of(&json!([1])), None);
    }
}
