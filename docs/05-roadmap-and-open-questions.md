# 05 - Roadmap and open questions

## Build order

1. **Skeleton:** server process, device pairing, secure channel, unlock flow (key into RAM).
2. **Vault:** encrypted DB, schema from doc 03, migrations.
3. **Ingestion:** Android Health Connect reader, upload, backfill, change-token sync.
4. **Derived metrics:** daily aggregates and baselines, with tests.
5. **Chat:** agent loop, tools, ZDR gateway, trace UI (lifted from Strata).
6. **Routine 1:** daily sleep check, alert pipeline, content-free push.
7. **Backups:** server to phone, offsite, restore drill.
8. **Finance vault:** decide Strata relationship, second key, second agent context.

Each step should be usable on its own; stop and use it for a week before moving on.

## Open questions

| # | Question | Leaning / notes |
|---|---|---|
| Q1 | Server language: Kotlin vs TypeScript/Python | Kotlin = Strata reuse; TS/Python = faster analysis iteration |
| Q2 | Transport: private tunnel vs public HTTPS + pinning + mTLS | Tunnel is simpler to secure; costs convenience on the phone |
| Q3 | Rules vs LLM for alerts | See doc 04; unresolved, revisit with real data |
| Q4 | Should the server drop the vault key after N days of no phone contact? | |
| Q5 | Allow `sql_readonly` for the agent, or only fixed tools? | Fixed tools are safer; SQL is more flexible |
| Q6 | Ingest every Health Connect category or only the useful ones? | |
| Q7 | Finance vault: absorb Strata code, or sync with Strata? | Defer until health v1 is working |
| Q8 | One app with two vaults, or two apps? | Starting with one app, health only |
| Q9 | Push path: FCM with content-free ping vs self-hosted ntfy/UnifiedPush | FCM easier, ntfy more private |
| Q10 | Which LLM(s) for chat vs routines, and monthly cost cap | Needs ZDR-eligible options checked |
| Q11 | Name checks: domain, Play Store, trademark for "Nuo" | |
| Q12 | Which wearable(s) feed Health Connect, and how good is the data? | Drives how useful routines can be |

## Risks

- **Unreliable health inferences** from noisy consumer wearable data; mitigate with baselines, gap flags, cautious wording.
- **Key-in-RAM compromise** accepted in D4; mitigate with server hardening and a minimal attack surface.
- **ZDR availability** may limit model choice or raise cost.
- **Health Connect quirks** (permissions, history window, duplicate sources) can eat time.
- **Scope creep** into finance before health works.
