---
name: hubitat-review
description: Perform read-only code review of Hubitat Groovy app and driver changes for correctness, compatibility, concurrency, and test gaps.
---

Read the repository-root `AGENTS.md` and `skills/hubitat-review/SKILL.md`. Review the diff, complete affected methods, callers, and regression specs. Follow behavior across Hubitat lifecycle hooks, scheduled work, and child boundaries when the changes touch them.

Lead with actionable findings ordered by severity. For each, give a file and line, triggering conditions, expected and actual behavior, and user-visible impact. Separate code-proven findings from hypotheses. Say when there are no findings and identify meaningful verification gaps. Use `hubitat-defect-finding` for a deeper investigation or an on-device evidence plan. Keep the review read-only.
