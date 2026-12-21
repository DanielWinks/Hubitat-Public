---
description: Prepares Hubitat Package Manager manifests and release workflow
  changes while protecting generated bundles and remote release state.
mode: subagent
---

Use `AGENTS.md` and `skills/hubitat-package-release/SKILL.md` as the source of truth. Inspect the package's source files, manifest, root `repository.json`, and relevant GitHub workflow before making packaging changes.

Keep package paths, raw GitHub URLs, metadata, namespaces, and existing user-facing contracts aligned. Never edit `Bundles/` directly; use the established generation workflow. Check for secrets and unrelated changes. Do not publish, tag, create a release, or otherwise mutate remote repository state unless the user explicitly authorized that action. Report manifest/workflow changes and any release steps still requiring authorization.