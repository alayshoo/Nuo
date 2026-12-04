# 02 - Security and privacy

## Threat model

| Threat | Covered? |
|---|---|
| Stolen disk, provider snapshot, leaked offsite backup | Data is encrypted at rest, key not on disk |
| Network eavesdropping | Everything in flight is encrypted |
| Lost or stolen phone | Keystore-wrapped key, biometric gate, encrypted local DB |
| Compromise of the running server (root access while key is in RAM) | **No.** Accepted trade-off of decision D4 |
| Hypervisor-level memory access by the hosting provider | **No.** Same reason |
| LLM provider seeing prompt content | Reduced, not eliminated: ZDR plus minimal prompts |
| Metadata (push notifications, traffic timing) | Minimized: content-free pings |

## Key handling (D4)

- A master secret lives on the phone, wrapped by the Android Keystore and released only after biometric or device credential.
- Vault keys are derived from the master secret per domain.
- Unlock flow: after a server (re)boot, the phone sends the vault key over the encrypted channel; the server keeps it **in RAM only**, never written to disk or logs.
- Consequence: routines run unattended until the next reboot, then the vault is locked until the user unlocks again.
- Recovery: a printed recovery phrase for the master secret. Losing both phone and phrase means the data is gone, by design.
- Open: should the server drop the key after N days of no phone contact?
- Implemented: keys never touch disk; locking a vault closes its SQLCipher connection (with `cipher_memory_security` on, so freed memory is wiped); request buffers holding keys are zeroized; the process is marked non-dumpable and the systemd unit sets `LimitCORE=0`.

## LLM gateway (D3)

- All inference goes through one module; nothing else may call OpenRouter.
- Every request carries `provider: { zdr: true, data_collection: "deny" }` (checked against OpenRouter's provider-routing docs). The request type has no provider field, so callers cannot override it.
- **Fail closed:** if no ZDR-eligible provider is available for the chosen model, the request errors out rather than falling back.
- **Retries:** temporary failures (network errors, timeouts, 429, 5xx, and "no endpoint matches your data policy") are retried up to 5 times with backoff (0.5 s doubling to 8 s, about 15 s at most). Each retry carries the same ZDR policy; errors such as 400, 401 or 402 are not retried.
- Prompts are built from query results and aggregates, not raw record dumps.
- Log request metadata (model, tokens, cost, latency) but never prompt or response bodies on the server.

## In-flight encryption

- **Private tunnel** (WireGuard or Tailscale): server has no public API port; phone must be on the tunnel.

Either way, add an application-layer layer of device authentication so a leaked URL is useless.

- Implemented (v0): `nuo-server pair` creates a random 256-bit device token, shows it once and stores only its SHA-256. Pairing again revokes the old token. Every route except `/healthz` requires it. A signed-request scheme with a device key pair in the Android Keystore can replace it later.

## Notifications

- Push (FCM or self-hosted ntfy/UnifiedPush) carries no health content: just "Nuo has something for you".
- The app fetches the alert text over the secure channel when opened.

## Backups

- Server produces encrypted backup archives on a schedule.
- Copies go to the phone (encrypted local storage).
- Backups are encrypted with a key the server does not keep, or that is wrapped to the master secret, so offsite copies stay unreadable even if the server is lost.
- Test restores regularly.

## Hygiene

- No plaintext vault data in logs, crash reports or analytics. No analytics SDKs.
- Server: SSH keys only, firewall default-deny, unattended security updates, minimal packages.
- App: `FLAG_SECURE`, no cloud backup of app data, re-lock after short background time (as in Strata).
