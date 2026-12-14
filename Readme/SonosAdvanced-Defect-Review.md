# Sonos Advanced — defect review and C-7 investigation tracker

**Reviewed 2026-12-14 · Original baseline: 0.20.4, `38c07c10` · Scope: SA-01–SA-30**

This is the updated disposition of the original proactive review. Keep
[Luna's C-7 test record](SonosAdvanced-C7-OnDevice-Test-Report.md) as the
experiment log. Its later, more specific observations supersede earlier progress
summaries. The [older diagnostic review](SonosAdvancedReviewFindings.md) is a
separate investigation.

I checked the reported mechanisms against the baseline and the **uncommitted
working tree**, including the changed app, player driver and Spock specs. The
C-7 observations below are Luna's; I did not independently repeat them, inspect
raw packet captures, compare deployed source hashes or rerun the suite. A hub
record revision is neither a package release nor proof that a fix shipped.

## Decision summary

| Disposition | Count | Original IDs |
|---|---:|---|
| Closed — corrected path verified on C-7 | 5 | 01, 05, 07, 17, 18 |
| Closed — no cross-group fade failure in the exercised scenarios | 1 | 30 |
| Open — correction present, coverage incomplete | 4 | 09, 10, 11, 21 |
| Open — behavior measured, defect or recovery boundary unresolved | 3 | 02, 03, 24 |
| Open — hypothesis not established | 17 | 04, 06, 08, 12–16, 19, 20, 22, 23, 25–29 |

**Six closed, 24 open.** Open does not mean 24 confirmed bugs. Close a
specific mechanism when the corrected path was exercised, or retire a
performance hypothesis when representative pressure and cancellation tests
show no actionable failure. A successful steady state cannot rule out a race
whose ordering was never observed. New observations below stay under their
original IDs and do not inflate the totals.

**Next priorities:** reproduce SA-21's startup interruption; test SA-19's
actual error callback and SA-11's follower/group recovery; establish whether
SA-02 and SA-03 self-heal without incidental jobs or later topology changes.
Measure SA-22/25/26 before changing lock granularity or publication policy.
No semaphore deadlock or notification-specific CPU defect has been established.

## Environment and evidence boundaries

- Hubitat C-7 firmware 2.5.3.146, parent instance 126. Last reported app
  type revision 226; player record 1029 reached revision 202 after the SA-08
  probes. Revision 194 was an earlier checkpoint. Luna reports removing
  temporary hooks. Different tests ran on different builds.
- Six logical rooms: Arc with Sub Mini, Bedroom, Sebastian's Room, Kitchen,
  Kids' Room stereo pair and Cora's Room. Baseline: all six completed startup,
  no degraded players, maximum sampled scheduler lag 329 ms and parent call
  103 ms (13 samples each). Last reported topology: six singletons, only
  Sebastian's Room playing at 10. Treat this as historical, not live state.
- Luna reports 419 player and 417 app cases passing, lint clean and
  `git diff --check` clean at a checkpoint. These are not six-room concurrency
  tests or proof of the final deployed revision. No physical network outage,
  hub reboot, battery-specific exercise or 24-hour soak is included.
- **Volume constraint:** maximum 10 per playing speaker, not group average.
  SA-30 reached **11** on Sebastian's Room. This supersedes any blanket claim
  that the cap held. Later Kitchen 30/38 and Arc 42 readings have no established
  cause. Recheck every member before playback, including idle rooms and TV
  input. Do not repeat the upward proportional group test. Use downward-only
  stimuli with headroom; stop if activity or levels change unexpectedly.

### How to interpret the traces

The raw-socket SUBSCRIBE response and inbound NOTIFY are separate paths.
[Hubitat port 39501](https://docs2.hubitat.com/en/developer/driver/building-a-lan-driver#port-39501)
routes by source IP/MAC and DNI. The callback token helps the selected
driver recognize an early notification; it does not route it. A lease, a
device-data mirror and a working event stream are three different observations.
Hubitat app subscriptions are not a count of Sonos ZGT leases.

The parent, player and group can execute concurrently. A local sequence
orders work **after** stamping. Compare wire SEQ only within one SID, accounting
for rollover. [Scheduler overwrite](https://docs2.hubitat.com/en/developer/common-methods-object)
replaces pending work, not a running callback. Distinguish time waiting for
a Groovy monitor, a [single-threaded execution gate](https://docs2.hubitat.com/en/developer/driver/definition),
scheduler delay, and actual computation. A slow callback is not a semaphore
timeout. For independent local protocol comparisons see SoCo's
[event handling](https://github.com/SoCo/SoCo/blob/master/soco/events_base.py),
[topology](https://github.com/SoCo/SoCo/blob/master/soco/zonegroupstate.py)
and [group volume](https://github.com/SoCo/SoCo/blob/master/soco/groups.py).
Another client's implementation is a comparison, not a Sonos requirement.

### Source key

Line numbers refer to the reviewed working tree unless marked baseline.
Use method names as anchors after edits. Priorities are from the original review.

- **P** — [SonosAdvPlayer](../Drivers/Component/SonosAdvPlayer.groovy)
- **A** — [SonosAdvancedApp](../Apps/SonosAdvancedApp.groovy)
- **G** — [SonosAdvGroup](../Drivers/Component/SonosAdvGroup.groovy)
- **D/F/L** — [Discovery](../Apps/SonosAdvancedDiscoveryApp.groovy),
  [Favorites](../Apps/SonosAdvancedFavoritesApp.groovy),
  [Playlists](../Apps/SonosAdvancedPlaylistsApp.groovy)
- **PS/AS** — [player spec](../tests/src/test/groovy/dwinks/hubitat/functional/SonosAdvPlayerSpec.groovy)
  and [app spec](../tests/src/test/groovy/dwinks/hubitat/functional/SonosAdvancedAppSpec.groovy)

## 1. Subscription lifecycle

### SA-01 · P1 · Closed — replacement SID after HTTP 412

**P:6486, 6677–6702; PS:4222.** The original retry retained the rejected
owner. The correction clears the expected owner only when deleting that
matching SID. A deliberately invalid AVTransport SID produced a real 412 at
12:54:51 and a new 3,600-second lease at 12:55:52. The spec checks replacement
acceptance. This tests the exact rejection branch; natural expiry is neither
necessary nor equivalent. No pre-fix C-7 failure was documented. Close as a
corrected code path, not a false alarm.

### SA-02 · P1 · Open — recovery after retry exhaustion

**P: `scheduleUpnpRetry`, `resubscribeToAVTransport`.** Attempts at 14:34:08,
14:35:08 and 14:37:08 exhausted the budget. A pre-existing job recovered at
15:06:56, **29m48s after exhaustion**; NOTIFY followed 35 ms later. This
refutes permanent loss in that run, but the surviving job was the rescue.

**Decide:** start with no prior renewal job, or exhaust the renewal that consumed
the last job. Record pending jobs before and after. Restore reachability and
stimulate AVT without initializing. Identify the next automatic repair and
measure the gap. If no repair is armed, verify through the expected renewal
window before proposing bounded recovery.

### SA-03 · P1 · Open — silent topology owner

**A:5623, 5672, `setZgtPayload`.** Suppressing accepted Arc notifications
left Cora and Kids grouped in Sonos but separate in Hubitat. Removing Cora
after lifting suppression delivered a new snapshot. This confirms stale state
while updates were withheld, **not** permanent failure, a dead lease, or a
failure of port 39501. The initial-payload timeout does not check ongoing
freshness after first delivery.

**Decide:** drop one change, restore delivery without undoing the group, and
observe through renewal. Separately lose the elected lease while keeping SOAP
healthy. Compare independent topology, owner, renewal and recovery times.
Do not use silence in an unchanged household as evidence of failure.

### SA-04 · P2 · Open — early NOTIFY classified as orphan

**P: `notifyPathToken`, `acceptNotifySubscription`, `parse`.** Captured SIDs
were installed first, including ZGT 74 ms before NOTIFY. Concurrent Initialize
calls did not reverse that order. Delay only response processing after the
speaker grants the lease. Verify actual parsed request line, pending token,
SID, initial state publication and absence of an unsubscribe for the new SID.

### SA-05 · P2 · Closed — unsubscribe deduplication

**P:6398; PS:3732.** Different orphan/current SIDs were coalesced before
the fix. The queue now compares operation, service and captured SID. Retest
dispatched the second unsubscribe separately after the first returned 412.
Synthetic IDs suffice to test queue identity; release of a real replacement
lease was not demonstrated.

### SA-06 · P2 · Open — quiet reload bootstrap

**P: `initializeAfterReload`, `playerSetUpThisLoad`, `resubscribeToAVTransport`.**
Six players recovered after an update; explicit Arc initialization also worked.
Neither isolates an idle driver through lease expiry. Save driver code only,
record what initiated startup, and leave one player quiet through its old
grant. Verify a fresh lease and external state change without manual setup.
Distinguish automatic initialization from an incoming event triggering recovery.

## 2. Event ordering and publication

### SA-07 · P1 · Closed — unchanged newer AVT observation

**P:5123–5141; PS:3556.** Strongest before/after evidence. Delaying a stamped
pause for 30 seconds left the baseline paused while Sonos played. With the
same delay the corrected driver advanced the per-name mark on unchanged
PLAYING and rejected the older pause. This closes post-stamp attribute
deduplication, not pre-stamp order or every internal playback cache.

### SA-08 · P2 · Open — inversion before local stamping

**P: `parse`, `stampParentPayload`.** The later probes did reach the delay
at 19:34:08 and 19:35:11, correcting the earlier table. Two SEQ=0 records
on different SIDs cannot establish order. Capture two conflicting deltas
on one SID with wire SEQ, entry time, local stamp, publication and Sonos
truth. Require proof that the newer event crossed the delayed older one.

### SA-09 · P2 · Open — transport snapshot merge

**P:5562, 5670–5687; PS:4702.** The original unlocked merge is now locked;
the two-thread harness checks disjoint fields. No live lost update was
shown. Test overlapping disjoint deltas, then delay an older conflicting
delta. Inspect the internal restore snapshot as well as published attributes:
the merge precedes SA-07 filtering. Also check a transition to follower,
which clears the snapshot outside that merge.

### SA-10 · P2 · Open — favorite/playlist matching

**P:5167–5180, 5670, 9488.** The working tree also locks match-key merging
and copying. During catalog refresh the old favorite briefly remained, then
the correct playlist and track appeared. That is not persistent corruption.
Force overlapping URI/metadata updates and a catalog rematch; compare keys
before and after, including a follower transition. Check for lost fields or a
stable wrong match, not ordinary refresh latency.

### SA-11 · P2 · Open — direct-player fix verified; fan-out unresolved

**A:5284, 9764–9805; P: `clearAvtSentValues`; AS:2819.** One injected
shuffle refusal left the player stale. After correction, Pause carried the
unchanged shuffle value and repaired it. Repeating the setter alone generated
no NOTIFY, so the pre-fix trial did not demonstrate suppression of a second
matching inbound value. The harness supports mark invalidation.

**Decide:** refuse only a follower event, then only an active group-device
event. The app clears marks on the destination player, while the coordinator
owns the AVT deduplication cache; group publication ignores the return value.
Prove a later coordinator notification contains the unchanged field and check
all three destinations. Also test a late refusal against a newer watermark.
Do not deliberately overload the hub.

## 3. Topology and grouping

### SA-12 · P1 · Open — stale requested topology

**P: `zoneGroupTopologySoapCallback`, `processZoneGroupTopologyMessages`;
A:9099–9128.** Initialization plus grouping converged. No older query was
shown landing last. Hold an actual old SOAP result, accept a newer unsolicited
ZGT change, then release the result. Compare stored and published membership
before another event can repair it. Exercise same- and different-source DNIs.

### SA-13 · P2 · Open — overlapping topology publications

**A: `publishZgtPlayerAttributes`.** Three-room churn converged despite
1.1–2.2 s publications. Duration does not prove overlap. Pause publication
A midway, finish B, then resume A. Record snapshot hashes and every player's
coordinator, IDs and count. Check for a mixed final roster after both finish.

### SA-14 · P2 · Open — wrong operation receives query result

**P: `registerGroupTopologyOperation`, `emitGroupTopologyOperationEvent`;
A: `groupTopologyOperationEventHandler`.** External churn does not establish
two distinct app operations. Start overlapping saved-group operations A and B;
release A's delayed response after B registers. Compare request-time and
callback IDs. A result credited to B is a failure even if later ZGT heals it.

### SA-15 · P2 · Open — held group volume overwrites fresh state

**A:10150–10214.** Arc settled at 5 and Sebastian at 9 after ungrouping.
No evidence placed a new GRC report between pending-map copy and removal.
Force that interval within the 15-second hold, use distinct lower levels and
mute deltas, and check both the pending cache and final singleton readings.

### SA-16 · P2 · Open — former coordinator replay

**A: `requestCoordinatorEvents`, `applyAvtCallback`, `applyAvtEvents`.**
Cora correctly followed Sebastian's track after leaving Arc. Hold the explicit
target replay from Arc until the new coordinator has published, then release
it. Verify the destination still belongs to the source at delivery and watch
for stale track/status events even if later corrected.

## 4. Transport and playback

### SA-17 · P1 · Closed — watchdog-only confirmation

**P:5676–5687, 8808; PS:6233.** Original Play waited 4.204 s after SOAP
acknowledgement. Corrected Pause confirmed in 467 ms after acknowledgement,
352 ms after NOTIFY. Different commands preclude a general speedup estimate,
but the trace and spec demonstrate the new confirmation path. As a regression
check, ensure a metadata-only delta using cached state cannot falsely confirm
a pending command.

### SA-18 · P3 · Closed — postponed initial queue drain

**P:8642–8657, 8889; PS:6249.** The later eight-Next run at 286–402 ms
spacing supersedes earlier two-second attempts. The first drain is now
reserved once; dispatch began around 1.3 s after first enqueue during the
burst. All eight confirmed FIFO. Subsequent 3.3–5.9 s spacing is separate
from initial starvation; do not infer rapid skip confirmation.

### SA-19 · P2 · Open — ambiguous error can resend Next

**P: `transportCommandSoapCallback` at 8744, `retryUnconfirmedTransportCommand`.**
Dropping a successful callback produced one skip confirmed by track change.
Close that subcase. **No callback is not an error callback.** A non-success
callback sets `rejected`, bypassing the uncertain-delivery guard. After a
real Next takes effect, deliver a timeout/error before track confirmation.
Count SOAP sends per command ID and actual tracks advanced. Contrast a
definite SOAP rejection. A second send after ambiguous execution confirms it.

### SA-20 · P2 · Open — simultaneous mode setters

**P:8955, `resolvePlayModeOrdering`.** Sequential operations passed. The
parallel repeat mismatch was sampled immediately during AVT failure. Repeat
with healthy subscriptions and a known queue, rotating setter order. Record
each combined `NewPlayMode` and crossfade write, then read Sonos and Hubitat
after callbacks settle and again 10 seconds later. Check whether crossfade
alone rewrites a newer shuffle/repeat setting.

### SA-21 · P1 · Open — opt-in position works; startup restoration failed

**P:2306–2398, `getLastTransportPlaybackSnapshot`; PS:102.** Enabled
`GetPositionInfo` polling produced roughly five-second events and 31 seconds
after a seek near 30. Forced stream TTS restored the playlist with position
68→83 seconds. This rules out a persistent reset in that trial, not proof of
exact seek accuracy or default behavior. Disabled state cleared jobs/values.

**Observed failure:** immediately after initialization, before initial AVT,
the driver logged no snapshot and did not restore playback. Reproduce with
a seekable track, comparing before/after first AVT and real preference
off/on via Save Preferences. Verify item, elapsed position, mode, volume and
poll cancellation. Record whether the default route interrupts playback
without a restorable snapshot. If confirmed, evaluate deferring interruption
or acquiring state first. Do not treat forced routing as normal UI coverage.

## 5. Concurrency, semaphore and CPU

### SA-22 · P1 · Open — shared work lock

**A: `processPlayerCommandRequest`, `processGroupCommandRequest`, `appLock('work')`.**
A group request arrived aged 16 ms. Kitchen's independent level command can
bypass the work lock. Topology publication took 1.066–2.229 s and volume
recalculation 1.478–2.149 s; neither measurement attributes time to that lock.
Overlap two verified work-lock users plus an unrelated command. Record
enqueue, entry, acquisition, release and dispatch by ID. Compare to solo runs.

### SA-23 · P2 · Open — gated children

**D:51; F/L:42; A:1290, 4658.** Catalog refreshes during playback and
initialization completed without sampled timeout. Retire the ordinary catalog
failure subcase. Discovery UI and genuine gate contention remain untested.
Overlap authenticated Discovery refresh with endpoint callbacks and catalog
page renders. Trace both sides and hub/system logs for at least 130 seconds.
Require a blocked chain or actual timeout before claiming deadlock.

### SA-24 · P2 · Open — serialized queue delay confirmed

**P: `dispatchNextUpnpRequest`, `upnpSubscriptionWatchdog`; A:454–462.**
Withholding dispatch after watchdog arming blocked three RC/GRC requests
for 60 seconds; they then succeeded. This proves head-of-line delay by
design, not a stuck socket or permanent service loss. Test real no-response
behavior with approval. Correlate socket close, next dispatch, 20-second
ZGT window, 30-second acknowledgement and 90-second player limit. Require
missed recovery, false degradation or measured unacceptable outage before
changing serialization.

### SA-25 · P3 · Open — unchanged topology cost

**A: `setZgtPayload`, `publishZgtPlayerAttributes`.** One unchanged startup
snapshot took 157 ms to ingest and 443 ms to publish, with eight unchanged
endpoint mappings. Count natural identical snapshots separately from startup,
measure their share of app runtime, and compare matched runs preserving
rename, returning-player and new-child publication. One sample cannot justify
skipping all equal snapshots.

### SA-26 · P3 · Open — NOTIFY processing cost

**P: `parse`, `mirrorSubscriptionToDeviceData`; A: `applyRcCallback`.**
Selected driver deltas from Luna, not CPU time per notification:

| Level calls | Executions | Events | Cumulative runtime delta |
|---:|---:|---:|---:|
| 8 | 24 | 6 | 1,569 ms |
| 20 | 29 | 14 | 2,376 ms |
| 100 | 261 | 63 | 14,356 ms |
| 20 | 98 | 30 | 7,278 ms |
| 20 | 55 | 12 | 3,179 ms |

Calls, wire notifications, executions and changed attributes have different
denominators. Hub load 0.12→0.34 in one batch and a later 0.14 sample do
not isolate Sonos CPU. Compare external RC stimuli with Hubitat-originated
commands, using equal durations, idle controls and logging levels. Count
accepted NOTIFYs, XML time, mirror reads/writes, app fan-out and queue lag.
Report runtime per 100 accepted notifications separately from hub CPU.

## 6. Physical configurations

### SA-27 · P3 · Open — native group-volume balance

**P: `componentSetGroupLevelLocal`, `componentSetGroupRelativeLevelLocal`.**
Levels 4/10 became 3/9 at group target 6. The mean is 6 and the difference
remains 6; **the ratio changed from 1:2.5 to 1:3**. This neither proves
proportional preservation nor establishes a Sonos defect. Compare the same
downward adjustment from identical levels after an individual trim, using
Sonos native controls, Hubitat and a snapshot-first control. Include relative
adjustment. Do not infer required semantics from SoCo alone.

### SA-28 · P3 · Open — Arc TV signal transitions

**P: `handleHtControlPayload`, `observeUpnpPlaybackSource`.** Actual Dolby
Digital Plus 5.1 with signal and selected TV URI without signal both agree
with observations. Close the claim that the field is always wrong over HDMI.
Have the owner operate TV power/input while capturing HTControl, AVT, audio
format and actual audio in both directions. Separately, Stop returned HTTP
500 three times on the no-signal URI. Capture the SOAP fault and available
actions before deciding whether unsupported Stop should be retried.

### SA-29 · P3 · Open — bonded endpoint recovery

**A:4331–4358, 4482, 4850; P: `setRightChannelRincon`.** Close static
misclassification for this installation: reinitializing Arc and Kids retained
two logical rooms, not four. With owner assistance, cycle one secondary at
a time without unbonding. Compare IDs, address mapping and stereo balance
before/after. A return at the same address does not test address repair.

### SA-30 · P3 · Closed — no demonstrated cross-group fade interference

**G:940–1048.** Independent active fades completed; canceling/retargeting
one left the other unaffected. During a real membership change both group
callbacks finished about 130 ms apart. These cover the proposed user-visible
failure sufficiently to retire it. Completion timestamps do not prove zero
lock contention. Reopen for correlated step stalls, missed cancellation or
incorrect final targets, not just a shared monitor.

**Separate test incident:** a playing member reached 11 at group target 8.
Lowering the group to 6 produced 8/4. This violates the experiment's cap,
not evidence of cross-group locking or a product promise to cap individual
members. Verify per-room levels rather than relying on the group target.

## Handoff and completion criteria

1. **Before each run:** confirm permission for live changes, record build
   hashes/revisions, firmware, topology, playback, levels, settings, jobs and
   subscriptions. Prefer the C-7; compare on C-8 only if needed. Use Sonos
   MCP for independent truth, Hubitat MCP for state/events and dedicated logs
   MCP for logs, app jobs, runtime deltas and health. Preserve timestamps and
   anonymized correlation IDs. A missing log alone does not prove packet loss.
2. **Isolate one stimulus:** record a control, then the forced ordering or
   failure, then a clean repeat. For races, capture both sides of the crossing.
   For CPU, repeat matched windows at least three times, with ten minutes idle,
   five minutes ordinary playback and a bounded externally driven RC workload.
   Report sample sizes, median/tail latency and background activity. Avoid
   verbose payload logging in benchmark windows.
3. **Resolve:** preserve a failing trace, add focused regression coverage,
   correct the demonstrated mechanism and rerun relevant specs, lint and the
   same C-7 stimulus. Record deployment separately from repository status.
   Remove probes, verify source and jobs, restore safe playback/settings and
   topology, and compare independent end-state reads.
4. **Update this tracker:** append date, ID, build, stimulus, evidence link,
   verdict and residual scope. Reconcile totals when changing a disposition.
   Keep UI/physical tests pending until the owner can assist. No battery or
   24-hour soak work is required for this handoff.
