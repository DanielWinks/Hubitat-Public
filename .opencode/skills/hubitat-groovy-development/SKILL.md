---
name: hubitat-groovy-development
description: Design or refactor Hubitat Groovy apps and drivers, including lifecycle, device contracts, persistence, and platform API choices.
---

Read the repository-root `AGENTS.md` and `skills/hubitat-groovy-development/SKILL.md` for the canonical platform and project conventions.

Start at the real entry points: preferences and lifecycle hooks for apps, capabilities and commands for drivers, and subscriptions, schedules, HTTP callbacks, and parent/child calls for both. Read the closest existing implementation and verify uncertain API behavior against Hubitat developer documentation or the repository test stubs. Record the public and persisted contracts the change must preserve, and identify behavior that needs on-hub verification. Use `hubitat-implementation` when asked to make the change.
