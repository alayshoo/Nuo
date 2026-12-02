# 02 - Security and privacy

## Threat model

| Threat | Covered? |
|---|---|
| Stolen disk, provider snapshot, leaked offsite backup | Yes: data is encrypted at rest, key not on disk |
| Network eavesdropping | Yes: everything in flight is encrypted |
| Lost or stolen phone | Yes: Keystore-wrapped key, biometric gate, encrypted local DB |
| Compromise of the running server (root access while key is in RAM) | **No.** Accepted trade-off of decision D4 |
| Hypervisor-level memory access by the hosting provider | **No.** Same reason |
| LLM provider seeing prompt content | Reduced, not eliminated: ZDR plus minimal prompts |
| Metadata (push notifications, traffic timing) | Minimized: content-free pings |

## Key handling (D4)

- A master secret lives on the phone, wrapped by the Android Keystore and released only after biometric or device credential (same approach as Strata `KeyVault`).
- Vault keys are derived from the master secret per domain.
- Unlock flow: after a server (re)boot, the phone sends the vault key over the encrypted channel; the server keeps it **in RAM only**, never written to disk or logs.
- Consequence: routines run unattended until the next reboot, then the vault is locked until the user unlocks again.
- Recovery: a printed recovery phrase for the master secret. Losing both phone and phrase means the data is gone, by design.
- Open: should the server drop the key after N days of no phone contact?

## LLM gateway (D3)

- All inference goes through one module; nothing else may call OpenRouter.
- Every request carries the zero-data-retention routing option and denies data collection (verify exact parameter names against current OpenRouter docs when implementing).
- **Fail closed:** if no ZDR-eligible provider is available for the chosen model, the request errors out rather than falling back.
- Prompts are built from query results and aggregates, not raw record dumps.
- Log request metadata (model, tokens, cost, latency) but never prompt or response bodies on the server.

## In-flight encryption

Two candidate designs (decide in doc 05):

1. **Private tunnel** (WireGuard or Tailscale): server has no public API port; phone must be on the tunnel.
2. **Public HTTPS** with certificate pinning in the app plus mTLS (device certificate), small attack surface behind a reverse proxy.

Either way, add an application-layer layer of device authentication so a leaked URL is useless.

## Notifications

- Push (FCM or self-hosted ntfy/UnifiedPush) carries no health content: just "Nuo has something for you".
- The app fetches the alert text over the secure channel when opened.

## Backups

- Server produces encrypted backup archives on a schedule.
- Copies go to the phone (encrypted local storage) and to an offsite location (for example a Hetzner Storage Box via restic or age).
- Backups are encrypted with a key the server does not keep, or that is wrapped to the master secret, so offsite copies stay unreadable even if the server is lost.
- Test restores regularly.

## Hygiene

- No plaintext vault data in logs, crash reports or analytics. No analytics SDKs.
- Server: SSH keys only, firewall default-deny, unattended security updates, minimal packages.
- App: `FLAG_SECURE`, no cloud backup of app data, re-lock after short background time (as in Strata).

## Legal note

Health data is special-category data under GDPR. Personal-use processing is generally covered by the household exemption, but if Nuo ever serves anyone other than you, revisit this.
