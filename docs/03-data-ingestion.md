# 03 - Data ingestion (health)

## Source

Android Health Connect is the single entry point (D5). Anything a wearable or app writes there is available to Nuo, so no per-vendor integrations are needed in v1.

## Record types to request

Everything the permission model allows, grouped:

- **Sleep:** sleep sessions and stages
- **Heart:** heart rate, resting heart rate, heart rate variability
- **Activity:** steps, distance, exercise sessions, calories, active time
- **Body:** weight, body fat, height
- **Vitals:** SpO2, respiratory rate, body temperature, blood pressure, blood glucose (if present)
- **Other:** nutrition, hydration, cycle data, etc. if present

Open question: whether to ingest categories you never plan to use. Default for v1 is "everything", since the cost is small, but each extra category widens the privacy surface.

## Health Connect specifics to verify when building

- Background reads need a dedicated background-read permission.
- By default only a limited window of history before the first grant is readable; reading older history needs a separate history permission. Plan a one-time backfill after granting it.
- Use the **changes API** (change tokens) for incremental sync instead of re-reading everything.
- Source/app provenance is available per record; keep it, it explains duplicates between devices.

## Pipeline

1. **App reads** new/changed records via change token (foreground sync plus periodic background work).
2. **App uploads** batches over the secure channel with an idempotency key per batch.
3. **Server writes** raw records to the vault (append-only, keyed by Health Connect record id).
4. **Server derives** daily aggregates (see below), recomputed when late data arrives.
5. **App cache** gets the latest daily stats for offline display.

If the vault is locked, the app queues uploads locally (encrypted) and retries after unlock.

## Storage model (sketch)

```
raw_record      id, type, source_app, start, end, zone_offset, payload_json, received_at
daily_metric    date, metric, value, unit, n_samples, source_hint     -- derived
baseline        metric, window, mean, sd, updated_at                  -- derived
alert           id, routine, metric, date, severity, detail, status
note            id, text, created_at                                  -- user/agent notes (staged)
```

## Derived daily metrics (v1)

- Sleep: total duration, time in bed, stage breakdown, bedtime, wake time, efficiency, night-to-night regularity
- Heart: resting HR, HRV (nightly), overnight HR
- Activity: steps, active minutes, workouts
- Body: weight trend (smoothed)

Time zones: store the offset with each record; define "night" and "day" in the user's local time, and handle travel and DST explicitly.

## Data quality

- De-duplicate overlapping records from multiple sources (priority by source).
- Flag gaps (watch not worn) so routines don't treat missing data as zero.
- Keep raw records so derived values can be recomputed when logic changes.
