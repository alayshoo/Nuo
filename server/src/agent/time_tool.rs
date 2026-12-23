//! `get_time`: the date and time now, in the user's time zone. The prompt
//! gives only the date it was written, and a conversation can run for days.

use std::sync::Arc;

use serde_json::json;

use super::tools::{BoxFuture, Tool, ToolError, TurnContext};

pub const NAME: &str = "get_time";

pub struct GetTime;

pub fn register(tools: &mut super::tools::Registry) {
    tools.register(Arc::new(GetTime));
}

/// What `get_time` answers at `now` (Unix milliseconds) in `zone`.
pub fn answer(zone: crate::clock::Zone, now: i64) -> serde_json::Value {
    let mut out = json!({
        "now": zone.show(now),
        "time_zone": zone.label(now),
    });
    if zone.name().is_none() {
        out["note"] = json!("The user's time zone isn't set: this is the server's.");
    }
    out
}

impl Tool for GetTime {
    fn name(&self) -> &'static str {
        NAME
    }

    fn description(&self) -> String {
        "The date and time now, in the user's time zone. Call it whenever the time of day \
         matters: before scheduling something relative to now, or to tell how long ago \
         something was."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({"type": "object", "properties": {}})
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        _args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move { Ok(answer(ctx.zone, chrono::Utc::now().timestamp_millis())) })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clock::Zone;

    #[test]
    fn the_time_is_the_users_with_its_zone() {
        let lisbon = Zone::parse("Europe/Lisbon").unwrap();
        // 2026-12-23 14:05 UTC.
        let now = 1_798_034_700_000;
        assert_eq!(
            answer(lisbon, now),
            json!({"now": "Wed 2026-12-23 14:05", "time_zone": "Europe/Lisbon (UTC+00:00)"})
        );
        let tokyo = answer(Zone::parse("Asia/Tokyo").unwrap(), now);
        assert_eq!(tokyo["now"], "Wed 2026-12-23 23:05");
        assert!(
            answer(Zone::Server, now)["note"]
                .as_str()
                .unwrap()
                .contains("isn't set")
        );
    }
}
