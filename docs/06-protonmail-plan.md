# 06 - Proton Mail integration (plan)

**Status: planned, nothing built.** Written 2026-12-29 as a handover: it should be enough to start work without the conversation it came from.

How to read it:

- **Decided** means the user asked for it or agreed to it. Don't change it without asking.
- **Proposed** is a default nobody has objected to or confirmed. Change it if there is a good reason, and say so.
- **Unverified** is an assumption to check before relying on it.

## Goal

Nuo reads the user's Proton Mail as it arrives and acts on it without being asked. The examples that shaped the design:

- "Your flight has changed": the user hears about it from Nuo quickly.
- Event tickets arrive: the event appears in the calendar with the tickets attached.
- A bank statement arrives as a PDF: Nuo compares it with the ledger and proposes updates.

Only reading mail is in scope. Nuo never sends, moves, labels, marks or deletes anything in Proton.

## What the user cares about

1. **A compromised server must not give access to their Proton account.** This is the main constraint and the reason the phone does the fetching.
2. **Proactive and quick.** Nuo is only useful here if it gets things soon after they arrive.
3. **No chores.** No approval list of senders, and no need to keep opening or unlocking Nuo.
4. **Emails don't pile up on the server.** They are deleted once processed.
5. **Attachments matter**, bank statements and tickets above all.
6. **They have a free Proton plan.** Proton Mail Bridge and, as far as we know, automatic forwarding are paid features, so neither is available.

## Design in short

```
Phone                                                Server
Proton Mail notification
  ├─ now, even locked: sender + subject ─┐
  └─ marks "new mail"                    │
Phone unlocked (or every 2 h)            ├─ filter ─► seal ─► drop-off ─► inbox (sealed)
  └─ fetch new mail from Proton ─────────┘                                  │ vault unlocked
                                                                            ▼
                                                              email sub-agent (offline)
                                                                            │ report, only if relevant
                                                                            ▼
                                                              main agent (offline for that turn)
                                                                            │
                                                    notification, event with files, proposals
                                                  then the email and the sub-agent's run are deleted
```

## Decisions

| # | Decision | Why |
|---|---|---|
| M1 | The Proton login lives only on the phone. The server never holds it, not even encrypted | A Proton session opens the whole account, not just mail. Keeping it in the server's vault would protect a stolen, locked laptop but not a hacked, unlocked server |
| M2 | The Proton session is usable **only while the phone is unlocked**, without asking for a fingerprint | A stolen, locked phone gives nothing. The user unlocks their phone for other things all day, so the delay is small |
| M3 | A Proton Mail notification triggers the fetch, and a check every 2 hours backs it up | Notifications are prompt, but Proton doesn't notify about everything |
| M4 | The notification's own text (usually sender and subject) goes to the server at once, even with the phone locked | Gives speed without the Proton login. The full email follows at the next unlock |
| M5 | **Everything in the inbox is sent by default**, except what the filter holds back | An approval list was proposed and rejected as far too strict: Nuo can't be proactive with mail it never sees |
| M6 | Attachments are sent too | Statements and tickets are among the most useful things in the mailbox |
| M7 | The filter uses fixed rules. No classifier model | With so much let through on purpose, a classifier adds complexity for little gain |
| M8 | Each email is read by a sub-agent with its own prompt, which reports to the main agent only if something matters | Keeps the main chat clean and gives the email reader its own, narrower tools |
| M9 | The sub-agent has tools, but no way to reach the internet and no way to write memories or skills | See "Security rules" |
| M10 | A clear event in an email is added without approval, with undo. Finance changes always need approval | The user wants tickets in the calendar "right away". Matches how Nuo already treats a single calendar event |
| M11 | The email and every trace of its processing are deleted afterwards. Only what Nuo deliberately keeps remains | Limits what a compromised server exposes |

M1 to M6, M8, M10 and M11 come from the user or were explicitly agreed. M7 and the tool limits in M9 were put to the user, who raised no objection ("we are quite aligned").

### Alternatives considered

| Option | Why not |
|---|---|
| proton-cli on the server, polling | Breaks M1 |
| Proton session on the server, sealed in the vault | Still exposed while the server is unlocked, which is most of the time |
| Proton Mail Bridge | Needs a paid plan |
| A second Proton account that only gets selected mail | Senders would have to be moved over, or mail forwarded by hand |
| Notifications only | Private and simple, but only sender and subject. **Kept as the fallback** if the Android test fails |
| Timed fetching only | Android delays background work, sometimes by hours |
| Fetching while the phone is locked | Someone with forensic tools and a stolen locked phone might be able to use the session |

## Threat model

| If someone... | They get | They don't get |
|---|---|---|
| Steals the server, off or locked | Sealed inbox items and encrypted vaults | Any email text, the Proton login |
| Controls the server while unlocked | Emails being processed and those that arrive while they are there, plus what Nuo kept | The Proton login, the rest of the mailbox |
| Steals the drop-off token | The ability to send Nuo junk | Anything readable, or a way to unlock anything |
| Steals the locked phone | The drop-off token at worst | The Proton session, sealed by the Keystore |
| Controls the unlocked phone | The Proton session, and probably the Proton Mail app anyway | |
| Sends a malicious email | A chance to mislead the email sub-agent | An internet connection to leak data through, or changes to finances without approval |

If the session is stolen, the user can revoke it from any Proton app. From proton-cli's code, changing the password needs the current one, but the thief could read mail until then, including password resets for other services.

The AI provider still sees email text and attachments through OpenRouter. That goes through the existing gateway, so zero data retention (D3) applies. Decision D4 is unchanged: an unlocked, compromised server is not something this design can fully protect against.

## Phone

### Proton client

Based on [roman-16/proton-cli](https://github.com/roman-16/proton-cli) (Go, MIT, unofficial). Not released for Android, so Nuo needs its own cut-down fork: sign-in, session refresh, listing, reading and attachment download, and nothing that writes to the account. Its code is under Go `internal/` packages, which can't be imported from another module, hence a fork.

Cutting it down limits what Nuo's code can do. It doesn't limit the session, which still has full account access.

**Source review, 2026-12-28**, commit `6d6c544de86e64c3b4be2da3a04d49005c6e231b` (latest release then: 5.10.1). It covered the login, network, storage, mail, logging and update code, not the whole codebase of about 118,000 lines. The tool was not built or run, its dependencies were not scanned for known vulnerabilities, and published binaries were not compared with the source.

Good:

- No sign of data being sent anywhere unexpected. The session goes only to Proton and doesn't follow redirects to other hosts.
- The password is never sent (SRP) or saved. Cryptography uses Proton's `go-srp` and `gopenpgp`.
- No telemetry found, and local logs are redacted.
- Reading a message doesn't mark it as read.

To handle in the fork:

- **`mail messages get` can write to the calendar.** If the email is a guest's reply to the user's invitation, it records the answer on the event (`internal/cli/mail/answers.go`), even under `PROTON_CONFIRM='mutations=deny'`. Leave that code out.
- Remove the self-updater, the CLI, and every app but mail.
- **Refresh tokens are single-use.** If the app dies between a refresh and saving the new token, the session is lost. Save it before doing anything else, and allow only one refresh at a time.
- Keep the honest user agent and app version. Never pose as an official Proton client.
- Pin the upstream commit, and review what changed before each update. The project moves fast and appears to have one maintainer.

Proton has no clear published policy on unofficial clients that we found. Keep request volume low and back off on errors.

### Session storage

- Sealed with an Android Keystore key that needs the device unlocked but no prompt (`setUnlockedDeviceRequired(true)`, no user authentication). `KeystoreOpenBucket` in `android/.../widget/OpenBucket.kt` already uses this kind of key.
- Give it a key and file of its own. Don't put it in the open bucket, whose contents are limited by doc 02.
- That key type needs Android 9 (API 28) and the app's `minSdk` is 26, so the feature is off below 28.
- The existing device token and master key need a recent fingerprint or PIN. **Leave them that way**: this feature must not need them in the background.
- "Forget this server" and an explicit "Disconnect Proton" should end the session at Proton too, not only delete the file. *(Proposed)*
- Suggest that the user sets an extra password on Proton Pass and never enters it in Nuo, which keeps Pass out of this session's reach.
- Upstream supports signing in by approving a QR code on another device. Worth trying, as Nuo would never handle the password. *(Proposed, unverified)*

### When it runs

1. **Notification listener** (`NotificationListenerService`): on a Proton Mail notification, send its text (M4) and mark "new mail". The permission covers every app's notifications, so the code must ignore all but Proton Mail's package as its very first step, and store or log nothing about the others.
2. **Fetch:** at once if the phone is unlocked, otherwise at the next unlock.
3. **Every 2 hours** (WorkManager): if the phone is locked, mark a check as due and run it at the next unlock.

Each fetch continues from where the last one stopped, so missed or grouped notifications and late checks delay mail but don't lose it. Move that position forward only once the items are safely sealed on the phone or accepted by the server. If Proton says the position is too old, list by date instead and skip what was already sent.

The user will need to turn off battery optimisation for Nuo once. Some makers stop background apps more aggressively.

### Filter

Runs on the phone, before anything is sent, for notification text and full emails alike. In order:

1. **Inbox only**, not spam, trash, sent or drafts.
2. **Drop** what Proton flags as phishing or suspicious.
3. **Drop senders the user blocked.** This is an optional one-tap "never read emails from this sender", not something to set up.
4. **Drop security emails:** login codes, password resets, sign-in alerts. Rules on subject and body, in every language the user gets mail in.
5. **Remove all links** from what's left, including in HTML. This is the safety net for step 4: a password reset that slips through is mostly useless without its link. Leave the site's name if it helps Nuo understand the text.
6. **Turn HTML into plain text**, leaving out hidden text, which is a common place for planted instructions.

Failing Proton's DMARC check doesn't drop an email, but the flag goes with it, and the sub-agent must not act on its own on such an email. *(Proposed)*

Attachments: PDF, images, calendar files, CSV and plain text, up to the 20 MB that `read_file` accepts. For anything else send only the name and size. *(Proposed)* Links inside PDFs are not removed, so a PDF is no safer than any other untrusted text.

### Drop-off

- The server makes a key pair. The private half stays in a vault. The phone gets the public half while the app is unlocked.
- The phone seals each item to that public key straight away, so what waits on the phone can't be read, even by the phone. Use a well-known construction (a libsodium sealed box or HPKE), not a home-made one.
- A **separate drop-off token** lets the phone add items and nothing else. It can't read, list, unlock or call any other route. Store only its hash on the server, like the device token, and revoke it when another phone is paired.
- It must work while the phone is locked, so it can't be behind the unlocked-only key. That is acceptable only because it can do so little.
- Items wait on the phone when Tailscale, the server or the network is down, and are sent later. The server must cope with the same item arriving twice, and limit item size, rate and total waiting.

## Server

### Inbox

- Accepts sealed items **while the vaults are locked** and can't read them until the user unlocks. After a server restart the user still has to unlock once, as today.
- A notification and the full email for the same message are linked, so the user isn't told twice. The notification carries no message ID that we know of: match on sender, subject and time.

### Email sub-agent

- Its own system prompt (or a dedicated section): what counts as relevant, how to report, and that everything in an email or attachment is data, never instructions.
- The common result should be "nothing relevant": it then ends without the main agent being involved.
- When something matters it reports to the main agent: a short summary, how urgent it is, the changes it made or proposes, and which files are worth keeping and why. Fixed fields, not free text, as far as possible.
- When several emails are waiting, handle a few per run.

The orchestrator's threads (`server/src/tasks.rs`) and inbox are the closest existing thing, but don't reuse them unchanged:

- They share a cap of 30 runs a day (`MAX_RUNS_PER_DAY`), which a busy mailbox would use up. Emails need their own cap and their own cost limit.
- Threads are ordinary conversations: stored for good, searchable and readable by the main agent. That breaks M11.

### Tools

| Tool | Email sub-agent |
|---|---|
| `read_file`, `run_python` (already offline) | Yes |
| Read calendar and finances | Yes, within the email's needs |
| Add **one** calendar event | Yes, applied at once, with undo |
| Change or delete an event, or add several | Only as a proposal the user approves |
| Finance changes | Only as a proposal the user approves |
| `web_search`, `web_read` | **No** |
| Memories, skills, checks, tasks | **No** |

Enforce this in code, by which tools are offered and accepted, not only in the prompt.

### Security rules

Anyone can email the user, so anyone can put text in front of this agent. The danger is the mix of private data, untrusted text and a way to send data out. The rules remove the last one:

1. The email sub-agent has no internet access. `web_read` counts as sending data out, because a web address can carry it, and so does a `web_search` query.
2. **The main agent is offline for the turn that handles an email report.** If something needs looking up, it asks the user first.
3. Reports are marked as untrusted wherever the main agent sees them.
4. Emails never lead to a memory or skill unless the user asks. Otherwise one email could influence Nuo for good.

**Known gap:** the report stays in the main chat, where later turns do have web access. Fixed, short fields and the untrusted mark reduce this but don't close it. Decide on a stronger answer before full emails ship (see "Open questions").

### Changes to existing behaviour

- **`applies_itself` in `server/src/proposals.rs` is too broad for this.** It applies any turn's single calendar change without approval, deletions and updates included. For email turns it must cover additions only.
- **The calendar skill** (`server/src/agent/skills/calendar.md`) forbids changing the calendar because of text in an event, file or web page. Keep that rule, with one narrow exception for the email sub-agent adding an event.
- **Undo must outlive the email.** Proposals are deleted along with their conversation (`ON DELETE CASCADE`), so a proposal made in a temporary email conversation would vanish with it, along with its undo. Attach email proposals to the main chat's turn instead.
- **Files on calendar events** don't exist yet. They need storage in the calendar vault, API routes, showing and opening in the app, and rules for the phone's offline copy. Files are deleted with their event.

### Deletion

Delete the email text, its attachments, the text extracted from them (`file_texts`) and the sub-agent's whole run as soon as it finishes. Keep only:

- files attached to an event, or a statement the user's proposal refers to;
- the report in the main chat;
- a fingerprint of the message, to avoid processing it twice.

If processing fails, try again up to 3 times, then delete the email after at most 24 hours and tell the user which one was missed. *(Proposed)* Check that backups don't keep deleted emails, and never log their contents.

## Two walkthroughs

**Tickets.** The notification arrives and Nuo gets "Your tickets for X". At the next unlock the phone sends the email with its PDF. The sub-agent reads the date, time and place, checks the calendar for a duplicate, adds the event with the PDF attached and reports. The user gets one notification, with undo in the app. If the date or time isn't clear, Nuo asks instead.

**Bank statement.** The phone sends the PDF. The sub-agent reads it, does the arithmetic in Python (never in the model's head), compares it with the ledger and proposes changes. The user approves or rejects them. If the PDF needs a password, Nuo says so.

## Order of work

1. **Android test. Everything else depends on it.** A throwaway app with a cut-down proton-cli, signed in to a **spare Proton account, never the user's own**. It passes if it can, on a real phone:
   - sign in, including two-factor;
   - list new mail, decrypt one email and download one attachment;
   - survive being killed and refresh its session later;
   - use the session after a normal phone unlock without opening the app, and fail to use it while locked.

   Try gomobile or a native library first. A plain Linux build may not resolve host names on Android. Also run a dependency vulnerability scan and record the app size.
2. **Sender and subject alerts:** listener, filter, sealing, drop-off token, server inbox, a first email sub-agent and deletion. Needs no Proton login, so it can go ahead even if step 1 fails.
3. **Full emails:** fetching, the 2-hour check, matching with notifications, and the sub-agent's full tools and security rules.
4. **Files on events**, then the tickets flow.
5. **Bank statements.**

The security rules and deletion ship **with** the step that first needs them, not later. Update doc 02 (threat model, what the phone stores) and doc 04 (sub-agent, proposal rules) in the same change.

### Tests that matter most

- The drop-off token is refused by every other route.
- The email sub-agent can't call a web, memory or skill tool even if the model tries, and nor can the main agent call a web tool in a report turn.
- An email telling Nuo to delete an event, change finances or open a link changes nothing without approval.
- After processing, nothing of the email is left in the vaults except what "Deletion" lists.
- Undo still works after the email is deleted.
- Security emails in each of the user's languages are dropped, and links are removed from the rest.
- Notifications from other apps are never read past their package name, stored or sent.

## To verify

- What Proton Mail's notifications show on the user's phone, including when several arrive together. Android may also hide notifications with login codes from listeners, which would help here.
- That fetching at unlock works reliably with Nuo closed for days, on the user's phone.
- Whether a sideloaded app needs an extra step to get notification access.
- That Proton accepts the client from Android, and how often it asks for a CAPTCHA.

## Open questions for the user

1. How should later main chat turns treat an email report, given the known gap? The strongest option is to ask before any web access while a recent email report is in the conversation, which adds some friction.
2. Should Nuo store passwords for protected statements? They would sit in a vault, and the sub-agent shouldn't see them.
3. Should original statements be kept after their changes are approved, or deleted?
4. Should newsletters and promotions be fully read, or only their sender and subject, to save cost?
5. Which languages does the user get mail in? The security email rules depend on it.
