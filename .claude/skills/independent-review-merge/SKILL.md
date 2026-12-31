---
name: independent-review-merge
description: Workflow for autonomously merging a PR
---

When the user activates this skill you should kick off an independent opus subagent to review the PR. Address all findings that you consider to be relevant.

If the reviewer found no major bugs you can set the version (below) and merge, otherwise run consecutive independent reviewer subagents addressing their findings until one finds nothing major.

## Set the version before merging

Versions are MAJOR.MINOR.PATCH. The Android app and the server each have their own; raise the one whose shipped code the PR changes, or both:

- **App:** `versionName` in `android/app/build.gradle.kts`. Leave `versionCode` alone: CI sets it from the run number.
- **Server:** `version` in `server/Cargo.toml`, and the same number for `nuo-server` in `server/Cargo.lock` (CI builds with `--locked`, so it fails if they differ).
- **Windows app:** nothing to do. CI numbers it (`packageVersion` in `desktop/build.gradle.kts`), as its installer only replaces a lower version. A PR that changes only `desktop/` raises nothing.

Devices update themselves by these numbers: a change merged without raising its own doesn't reach the phone or the server.

Raise one number, once per PR, by the biggest change in it, and set the numbers after it to 0:

| Number | When | Example |
|---|---|---|
| PATCH | Only fixes, or changes the user wouldn't notice (refactors, speed, dependencies) | 0.2.3 → 0.2.4 |
| MINOR | Something new or changed that the user can see or use | 0.2.3 → 0.3.0 |
| MAJOR | It breaks what is already installed: the app and server must be updated together, or existing data or settings stop working | 1.4.2 → 2.0.0 |

- While MAJOR is 0, a breaking change raises MINOR instead. Going to 1.0.0 is the user's decision: never do it unasked.
- Numbers aren't decimals: after 0.9.0 comes 0.10.0, and after 0.2.9 comes 0.2.10.
- A PR that ships nothing (docs, CI, skills, tests only) raises nothing.

Do it last, once the reviews are done. Bring the branch up to date with `main` and count from the version `main` has then, not from the one the branch started with, as another PR may have raised it since. If the branch already raised it, check that it is still the right step from `main`. Commit it to the PR's branch, wait for CI to pass, and say the new version when you report the merge.
