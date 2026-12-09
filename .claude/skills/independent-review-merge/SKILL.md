---
name: independent-review-merge
description: Workflow for autonomously merging a PR
---

When the user activates this skill you should kick off an independent opus subagent to review the PR. Address all findings that you consider to be relevant.

If the reviewer found no major bugs you can merge, otherwise run consecutive independent reviewer subagents addressing their findings until one finds nothing major.