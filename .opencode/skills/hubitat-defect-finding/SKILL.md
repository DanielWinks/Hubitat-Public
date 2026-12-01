---
name: hubitat-defect-finding
description: Investigate reported or suspected Hubitat app and driver defects,
  trace root-cause hypotheses, and design on-device MCP validation.
---

1. Read `AGENTS.md`. Establish the affected versions, setup, trigger, expected behavior, and actual symptom. Treat reported versions as working facts unless contradicted. For a proactive audit, derive realistic trigger scenarios from the code and its contracts.
2. Trace inputs through Hubitat entry points, async callbacks, stored state, and observable outputs. Check initialization, duplicate and out-of-order delivery, retry exhaustion, stale jobs, and existing installation data where relevant. Identify plausible alternative causes and what evidence would rule them out.
3. Cite file and line references and classify each finding as confirmed by code, reproduced on-device, or still a hypothesis. State which evidence supports the classification and what remains unknown.
4. For runtime-dependent findings, specify the test setup and baseline, exact stimulus, expected and failure observations, time window, and cleanup. Name available MCP tools and filters: general Hubitat MCP for inventory, attributes, and events; dedicated logs MCP for logs, diagnostics, and scheduled jobs. Correlate event and log timestamps; explain what MCP cannot observe and how to distinguish a clean pass from insufficient evidence.
5. Run diagnostics only on a user-owned hub identified for testing. Prefer C-7 for timing or resource issues and C-8 for comparison. Never access a reporter’s hub. Label state-changing steps and obtain explicit approval before executing them. Keep the source review read-only.