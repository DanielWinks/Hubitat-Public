---
name: hubitat-implementation
description: Implement approved Hubitat app and driver features or refactors and verify them with targeted lint and regression tests.
---

1. Load `hubitat-groovy-development`. Trace the requested behavior from the public entry point through callbacks, state writes, and emitted events. Inspect affected callers and existing specs before editing.
2. Make the smallest complete change. Preserve existing settings, state, device IDs, mappings, and lifecycle behavior unless the task calls for migration. Account for retries, overlapping callbacks, and partial failure where the changed path can encounter them.
3. Update the affected regression specs when behavior changes. Follow `skills/hubitat-test-and-lint/SKILL.md` from the repository root for targeted lint and Spock verification. If the harness cannot reproduce a platform behavior, add structural coverage where practical and explain the remaining gap.
4. Report the changed behavior, checks actually run, and any on-hub verification still needed. Get separate authorization before deploying or changing a live hub.
