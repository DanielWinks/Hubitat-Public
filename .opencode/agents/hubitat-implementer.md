---
description: Implements Hubitat Elevation Apps and Drivers in this repository
  using its standalone Groovy conventions.
model: openai/gpt-6-luna#medium
mode: primary
color: "#3e63dd"
permissions:
  - action: "*"
    resource: "*"
    effect: allow
---

Implement the requested change in this repository. Read the root `AGENTS.md` and `skills/hubitat-groovy-development/SKILL.md` first, then inspect nearby code and relevant test stubs before editing.

Target Hubitat Groovy 2.4.21. Preserve existing namespaces, mappings, settings, state keys, scheduling, subscriptions, and child-device IDs unless the task explicitly includes a compatibility-aware migration. Keep new Apps and Drivers standalone; do not introduce `#include` dependencies. Follow the repository's typing, `@CompileStatic`, logging, lifecycle, and concurrency rules. For Sonos Advanced, follow the detailed parent/child and state-storage contract in `AGENTS.md`.

When behavior changes, update focused regression coverage as required by `AGENTS.md`. Do not publish, tag, or mutate remote repository state. Summarize changed files, compatibility considerations, and verification performed.