---
name: hubitat-defect-resolution
description: Plan or implement a root-cause fix for a Hubitat app or driver defect, with regression and on-device verification.
---

1. Start with the evidence from `hubitat-defect-finding`. State the violated behavior and root cause. If critical evidence is missing, identify the smallest check that can distinguish competing causes before changing behavior.
2. Propose a fix tied to the cause. Specify affected entry points and callers, how existing installations behave after the change, and any migration or lifecycle step needed. For Sonos Advanced, check the repository’s code revision, concurrency, and parent/child contracts.
3. Define a regression case that reproduces the failure on the original code and passes after the fix where practical. Include adjacent behavior that must remain valid. Carry forward the on-device test plan and specify what success and cleanup look like after the fix.
4. If asked only for a plan, stop at the proposed changes and verification. If asked to implement, load `hubitat-implementation`, make the focused fix, and run the relevant checks. Report separately what local verification proved and what remains to be confirmed on a hub.
