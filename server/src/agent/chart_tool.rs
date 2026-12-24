//! `show_chart`: a chart the app draws itself. The model sends the numbers,
//! not a picture; the phone draws them in its own style and colours, and the
//! user can read each point with a finger. The call is stored with the turn
//! like any other, and that is all the app needs to draw it again.

use std::sync::Arc;

use serde_json::{Value, json};

use super::tools::{BoxFuture, Tool, ToolError, TurnContext};

pub const NAME: &str = "show_chart";

/// Most series on one chart, points along a line or bars, parts of a donut or ranking.
pub const MAX_SERIES: usize = 6;
pub const MAX_POINTS: usize = 120;
pub const MAX_PARTS: usize = 12;
const MAX_LABEL_CHARS: usize = 40;
const MAX_TITLE_CHARS: usize = 80;
const MAX_NOTE_CHARS: usize = 200;
const MAX_UNIT_CHARS: usize = 12;

const KINDS: [&str; 5] = ["line", "bars", "stacked", "donut", "ranked"];
const COLORS: [&str; 8] = [
    "teal",
    "saffron",
    "magenta",
    "violet",
    "jade",
    "cobalt",
    "turquoise",
    "coral",
];

pub struct ShowChart;

pub fn register(tools: &mut super::tools::Registry) {
    tools.register(Arc::new(ShowChart));
}

impl Tool for ShowChart {
    fn name(&self) -> &'static str {
        NAME
    }

    fn description(&self) -> String {
        format!(
            "Show the user a chart, drawn by their app in its own style: points they can read \
             with a finger, in the app's colours. Prefer it to a chart drawn with Python. \
             Kinds: line (values over time), bars (compare a few series side by side), \
             stacked (parts adding up to a total, over time), donut (parts of one whole, up to \
             {MAX_PARTS}), ranked (largest first, up to {MAX_PARTS}). Every series has \
             exactly one value per label, in the labels' order; donut and ranked take a \
             single series. Give finished numbers (compute them first), at most {MAX_SERIES} \
             series and {MAX_POINTS} points; null marks a missing value. For example, \
             spending and income over three months: {{\"kind\": \"line\", \"title\": \
             \"Money in and out, 2026\", \"unit\": \"EUR\", \"labels\": [\"Jan\", \"Feb\", \
             \"Mar\"], \"series\": [{{\"name\": \"Spent\", \"values\": [2140, 1980, null]}}, \
             {{\"name\": \"Income\", \"values\": [2600, 2600, 2750]}}]}}. \
             It answers with the chart's number: write [chart N] on a line of its own in your \
             reply where it should appear, or it shows under your reply. Don't repeat its \
             numbers in a table as well."
        )
    }

    fn parameters(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "kind": {"type": "string", "enum": KINDS},
                "title": {"type": "string", "description": "What it shows, in a few words: \"Spending by month, 2026\"."},
                "unit": {"type": "string", "description": "A currency code (EUR), %, or a short unit (kg, h, bpm, steps). Leave out for plain counts."},
                "labels": {
                    "type": "array", "items": {"type": "string"},
                    "description": "The points along the bottom (\"Jan\", \"3 Dec\"), or the parts of a donut or ranking."
                },
                "series": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "name": {"type": "string"},
                            "values": {"type": "array", "items": {"type": ["number", "null"]}, "description": "One per label, in the same order; null where there is no value."},
                            "color": {"type": "string", "enum": COLORS, "description": "Only to keep a colour the user knows for this thing."}
                        },
                        "required": ["values"]
                    }
                },
                "note": {"type": "string", "description": "A short line under the chart: where the numbers come from, or what is left out."}
            },
            "required": ["kind", "labels", "series"]
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: Value,
    ) -> BoxFuture<'a, Result<Value, ToolError>> {
        Box::pin(async move {
            check(&args).map_err(ToolError::InvalidArguments)?;
            ctx.charts += 1;
            let n = ctx.charts;
            Ok(json!({
                "chart": n,
                "shown": format!("Write [chart {n}] on a line of its own where it goes in your reply; otherwise it shows after it."),
            }))
        })
    }
}

/// Whether the app can draw `args`; why not, when it can't.
pub fn check(args: &Value) -> Result<(), String> {
    let o = args.as_object().ok_or("arguments must be an object")?;
    let text = |key: &str, max: usize| -> Result<(), String> {
        match o.get(key) {
            None | Some(Value::Null) => Ok(()),
            Some(Value::String(s)) if s.chars().count() <= max => Ok(()),
            Some(Value::String(_)) => Err(format!("{key} is over {max} characters")),
            Some(_) => Err(format!("{key} must be a string")),
        }
    };
    let kind = o
        .get("kind")
        .and_then(Value::as_str)
        .map(str::to_lowercase)
        .ok_or("kind is required: one of line, bars, stacked, donut, ranked")?;
    if !KINDS.contains(&kind.as_str()) {
        return Err(format!(
            "kind must be one of line, bars, stacked, donut, ranked, not {kind:?}"
        ));
    }
    text("title", MAX_TITLE_CHARS)?;
    text("note", MAX_NOTE_CHARS)?;
    text("unit", MAX_UNIT_CHARS)?;
    let labels = o
        .get("labels")
        .and_then(Value::as_array)
        .ok_or("labels must be a list of strings")?;
    if labels.is_empty() {
        return Err("labels is empty".into());
    }
    if kind == "line" && labels.len() < 2 {
        return Err("a line needs at least two labels: use bars for one".into());
    }
    for l in labels {
        let l = l.as_str().ok_or("each label must be a string")?;
        if l.chars().count() > MAX_LABEL_CHARS {
            return Err(format!("label {l:?} is over {MAX_LABEL_CHARS} characters"));
        }
    }
    let series = o
        .get("series")
        .and_then(Value::as_array)
        .ok_or("series must be a list of {name, values}")?;
    if series.is_empty() || series.len() > MAX_SERIES {
        return Err(format!("give 1 to {MAX_SERIES} series"));
    }
    let single = kind == "donut" || kind == "ranked";
    if single && series.len() != 1 {
        return Err(format!("a {kind} chart takes exactly one series"));
    }
    if single && labels.len() > MAX_PARTS {
        return Err(format!(
            "a {kind} chart shows at most {MAX_PARTS} parts: group the smallest as \"Other\""
        ));
    }
    if !single && labels.len() > MAX_POINTS {
        return Err(format!(
            "at most {MAX_POINTS} points: group them (by week or month)"
        ));
    }
    let mut any = false;
    let mut above_zero = false;
    for (i, s) in series.iter().enumerate() {
        let s = s
            .as_object()
            .ok_or("each series must be an object with values")?;
        if let Some(name) = s.get("name").filter(|v| !v.is_null()) {
            let name = name.as_str().ok_or("a series name must be a string")?;
            if name.chars().count() > MAX_LABEL_CHARS {
                return Err(format!("series name {name:?} is too long"));
            }
        }
        if let Some(c) = s.get("color").and_then(Value::as_str)
            && !COLORS.contains(&c.to_lowercase().as_str())
        {
            return Err(format!("color must be one of {}", COLORS.join(", ")));
        }
        let values = s
            .get("values")
            .and_then(Value::as_array)
            .ok_or_else(|| format!("series {} has no values list", i + 1))?;
        if values.len() != labels.len() {
            return Err(format!(
                "series {} has {} values for {} labels",
                i + 1,
                values.len(),
                labels.len()
            ));
        }
        if values.iter().all(Value::is_null) {
            return Err(format!("series {} has no values: leave it out", i + 1));
        }
        for v in values {
            match v {
                Value::Null => {}
                Value::Number(n) => {
                    let n = n
                        .as_f64()
                        .filter(|n| n.is_finite())
                        .ok_or("a value is not a number")?;
                    if (single || kind == "stacked") && n < 0.0 {
                        return Err(format!("a {kind} chart can't show values below zero"));
                    }
                    any = true;
                    above_zero |= n > 0.0;
                }
                _ => return Err("values must be numbers, or null for a missing one".into()),
            }
        }
    }
    if !any {
        return Err("every value is missing".into());
    }
    if single && !above_zero {
        return Err(format!("a {kind} chart needs a value above zero"));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ok(v: Value) {
        assert_eq!(check(&v), Ok(()), "{v}");
    }

    fn bad(v: Value, why: &str) {
        let e = check(&v).unwrap_err();
        assert!(e.contains(why), "{e}");
    }

    #[test]
    fn draws_what_the_app_can_draw() {
        ok(
            json!({"kind": "line", "title": "Spending", "unit": "EUR", "labels": ["Jan", "Feb"],
            "series": [{"name": "Spending", "values": [2410, null]}, {"name": "Income", "values": [3480.5, 3480]}]}),
        );
        ok(
            json!({"kind": "donut", "labels": ["Rent", "Food"], "series": [{"values": [950, 413]}]}),
        );
        ok(
            json!({"kind": "ranked", "labels": ["A"], "series": [{"values": [3], "color": "Coral"}]}),
        );
    }

    #[test]
    fn says_what_is_wrong() {
        bad(
            json!({"kind": "line", "labels": ["Jan"], "series": [{"values": [1]}]}),
            "at least two labels",
        );
        bad(
            json!({"kind": "donut", "labels": ["a", "b"], "series": [{"values": [0, 0]}]}),
            "above zero",
        );
        ok(json!({"kind": "bars", "labels": ["a"], "series": [{"name": null, "values": [1]}]}));
        bad(
            json!({"kind": "pie3d", "labels": ["a"], "series": [{"values": [1]}]}),
            "kind must be one of",
        );
        bad(
            json!({"kind": "line", "labels": ["a", "b"], "series": [{"values": [1]}]}),
            "1 values for 2 labels",
        );
        bad(
            json!({"kind": "donut", "labels": ["a", "b"], "series": [{"values": [1, 2]}, {"values": [1, 2]}]}),
            "exactly one series",
        );
        bad(
            json!({"kind": "stacked", "labels": ["a"], "series": [{"values": [-1]}]}),
            "below zero",
        );
        bad(
            json!({"kind": "bars", "labels": ["a"], "series": [{"values": [null]}]}),
            "has no values",
        );
        bad(
            json!({"kind": "bars", "labels": ["a"], "series": [{"values": ["12"]}]}),
            "must be numbers",
        );
        let many: Vec<String> = (0..13).map(|i| i.to_string()).collect();
        let vals: Vec<i32> = (0..13).collect();
        bad(
            json!({"kind": "ranked", "labels": many, "series": [{"values": vals}]}),
            "group the smallest",
        );
        bad(
            json!({"kind": "bars", "labels": ["a"], "series": [{"values": [1], "color": "pink"}]}),
            "color must be one of",
        );
    }

    #[tokio::test]
    async fn charts_are_numbered_in_order_within_a_turn() {
        let mut ctx = TurnContext::default();
        let args = json!({"kind": "bars", "labels": ["a"], "series": [{"values": [1]}]});
        let first = ShowChart.call(&mut ctx, args.clone()).await.unwrap();
        let second = ShowChart.call(&mut ctx, args).await.unwrap();
        assert_eq!(first["chart"], 1);
        assert_eq!(second["chart"], 2);
        assert!(second["shown"].as_str().unwrap().contains("[chart 2]"));
        // One that can't be drawn takes no number.
        assert!(
            ShowChart
                .call(&mut ctx, json!({"kind": "line"}))
                .await
                .is_err()
        );
        assert_eq!(ctx.charts, 2);
    }

    #[test]
    fn the_example_in_the_description_is_a_chart() {
        let d = ShowChart.description();
        let start = d.find("{\"kind\"").unwrap();
        let mut depth = 0;
        let end = start
            + d[start..]
                .char_indices()
                .find(|&(_, c)| {
                    depth += match c {
                        '{' => 1,
                        '}' => -1,
                        _ => 0,
                    };
                    depth == 0
                })
                .unwrap()
                .0;
        let example: Value = serde_json::from_str(&d[start..=end]).unwrap();
        assert_eq!(check(&example), Ok(()));
    }
}
