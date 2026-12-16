# Sonos Advanced C-7 On-Device Test Report

Separate investigation report for the plan in OpenChamber session
`ses_d90095688ffeU3Y9LJiZmZDu11`. The original plan/report is unchanged.

## Scope and constraints

- Hub: Hubitat C-7, firmware 2.5.3.146, IP 192.168.1.3.
- Sonos Advanced app instance: 126. Initial source was from the 0.20.4 lineage;
   current C-7 app type revision is 226 and player driver record 1029 is version
   202 after the latest temporary probe was removed.
- Excluded: all 24-hour soak tests.
- Allowed speaker volume during testing: no more than 10.
- C-7 Sonos Advanced Player driver record 1029 was version 169 with no test
  hooks before this run. Version 170 temporarily added a DNI-scoped SA-02
  failure injector. After automatic recovery was observed, that hook and its
  command were removed; clean version 171 was installed and Sebastian’s Room
  was explicitly initialized.

## Baseline captured

Sonos MCP household scan found one household and six logical players:
Arc (bonded Sub Mini), Bedroom, Sebastian’s Room, Kitchen, Kids’ Room (two
Bookshelf devices bonded as one player), and Cora’s Room. Sebastian’s Room was
playing “Marine Layer (Nature)” at the time of capture; Arc was idle. Sonos
MCP reported Arc volume 16 and Hubitat attributes also reported 16, so no
volume-changing action was taken. Sebastian’s Hubitat current level was 15.

Hubitat inventory has six player devices and several saved group devices.
Parent app 126 is `singleThreaded:false`; its Discovery child is
`singleThreaded:true`. Parent app reports topology subscriptions for all six
players and scheduled recurring disabled-player checks. Player runtime state
for Arc includes active SIDs for AVTransport, HTControl, GroupRenderingControl,
and RenderingControl, each expiring at 11:34 on the hub clock; last associated
events were around 10:34. Those leases were healthy at baseline.

Hub load average was 0.24 over four processors. Historical parent logs showed
one ~1.0s startup callback and two topology publications around 1.25–1.36s;
no semaphore timeout, refusal, or recurring issue was present in the summary.
Startup diagnostics reported all six players completed startup, no degraded
players, 13 lag samples (max 329ms), and 13 parent-call samples (max 103ms).

## Issue-by-issue results

Status vocabulary: **Not yet exercised**, **Pass in observed window**,
**Confirmed**, **Not reproduced**, **Inconclusive**, or **Not applicable**.
Passive snapshots do not confirm race candidates.

| ID | Status | Observation / evidence |
|---|---|---|
| SA-01 | Pass in controlled renewal-rejection check | A temporary command deliberately replaced Sebastian’s Room’s held AVTransport SID, then invoked the normal renewal path. Sonos returned HTTP 412; the driver removed the invalid local SID and scheduled a fresh SUBSCRIBE. At 60 seconds the new SUBSCRIBE was accepted with a fresh SID and a 3600-second lease. The test-only command was then removed; neither a real lease expiration nor speaker/network outage was tested. |
| SA-02 | Retry exhaustion observed; automatic recovery succeeded at the delayed resubscribe | A temporary C-7 hook injected failures into one AVTransport SUBSCRIBE retry series for Sebastian’s Room. Logs show attempts 1–3 at 14:34:08, 14:35:08 and 14:37:08, followed by `UPnP request retry limit reached`; state had no AVTransport SID while other service SIDs remained valid. The startup summary marked this player degraded after 90 seconds busy while five others completed. Without manual initialization, the previously scheduled `resubscribeToAVTransport` ran at 15:06:56; a fresh SID was accepted with a 3600-second lease and an AVTransport NOTIFY arrived 35ms later. Thus the tested failure series did not disable event delivery permanently; recovery was delayed until the scheduled renewal. The injection command and hook were removed from C-7 source v170; clean v171 was installed, and all six service subscriptions were accepted following explicit initialization. |
| SA-03 | Confirmed under controlled notification-suppression test | App logs identified Arc (`48A6B805F0AF`) as the elected ZGT owner. A temporary C-7-only hook suppressed accepted ZGT NOTIFY delivery from Arc while leaving Sonos’s subscription itself active. With Arc as elected owner and two idle rooms (Cora’s Room and Kids’ Room), a real group add changed Sonos topology to a two-player group, but Hubitat retained both singleton snapshots and no `setZgtPayload` reached the parent. This matches the candidate: the app did not detect owner silence while the player remained present with its IP. After suppression was disabled, removing Cora caused a ZGT payload to reach the parent and Hubitat converged to singletons. The temporary hook was removed, clean C-7 source v173 was installed, and Arc was initialized; no test command or suppression hook remains. This emulates a lost NOTIFY at the driver-to-app boundary, not a physical network interruption. |
| SA-04 | Not reproduced in captured initialization | Reinitialized Arc while idle; AVTransport, HTControl and GRC SUBSCRIBE responses returned 200 and new SIDs were accepted. The captured AVTransport/HTControl/GRC initial notifications arrived after SID acceptance; no orphan rejection was logged. The initial-NOTIFY-before-response window was not forced. A later Arc reinitialization likewise accepted the ZGT SID at 17:09:47.337 before its initial NOTIFY at 17:09:47.411; it produced one initial topology publication, not an early-notify race. |
| SA-05 | Confirmed and corrected; C-7 regression scenario verified | On idle Arc, a temporary command queued an orphan AVTransport UNSUBSCRIBE with a fabricated SID, then enqueued the current service unsubscribe while the orphan request was active. On the pre-fix source, the second request logged `Coalesced duplicate UPnP unsubscribe` despite referring to a different SID. The queue dedupe now compares captured SID identity for unsubscribe requests. Repeating on the corrected source logged a second queued UNSUBSCRIBE behind the orphan; the first returned 412 and the second was separately dispatched. This exercised the queue ordering at the live driver boundary; the current SID in the second pass was synthetic, so successful speaker-side release of a real held SID was not asserted. Temporary test command removed; clean C-7 source v178 installed and Arc initialized afterward. |
| SA-06 | Pass for driver reload and idle-player bootstrap; lease-expiry scenario untested | The earlier C-7 driver update reinitialized all six players. Later an explicit Arc `initialize` while idle reaccepted AVTransport, HTControl, GRC and RC subscriptions with fresh 60-minute leases; diagnostic state subsequently showed all seven UPnP service subscriptions, including still-valid AlarmClock, ZGT and ContentDirectory leases. No quiet-through-expiry test was performed. |
| SA-07 | Confirmed and corrected; controlled C-7 replay passed | The bounded natural pause/resume test did not reproduce the race. A later one-shot driver hook held an accepted `PAUSED_PLAYBACK` AVT event for 30 seconds after it received local sequence 14. With the pre-fix sent-value logic temporarily installed on C-7, Sonos resumed and remained `PLAYING`; when the delayed event was released, Hubitat changed to `paused` and stayed stale. The corrected sequence-aware deduplication was then reinstalled with the same delay hook. A second delayed pause (sequence 21) was held while Sonos resumed; later unchanged `PLAYING` observations advanced the player's sequence mark, and after the delayed callback Hubitat still reported `playing`, matching Sonos. The temporary hook and baseline code were removed; clean player v190 was installed and initialized. All checks were at volume 10. |
| SA-08 | Partial capture; race not induced | A temporary trace at the accepted-NOTIFY boundary captured two AVTransport initial notifications after reinitialization: each carried UPnP `SEQ=0`, but they had different SIDs and local per-DNI stamps 4 and 9. They are independent subscription streams, so no ordering comparison is valid. The current driver stamps immediately after service/header/SID validation and before subscription mirroring and XML parsing. No delayed parse was induced; the race remains unverified. Instrumentation was removed and player reinitialized. |
| SA-09 | Runtime race not induced; concurrent regression passes | Current player code merges `lastTransportPlaybackSnapshot` under `synchronized(runtimeState)`. A new Spock test releases two threads together with disjoint transport-state and track deltas and asserts both survive. Live C-7 traffic was not instrumented with delayed XML parsing, so the original runtime race was not independently induced on-device. |
| SA-10 | Not reproduced in bounded catalog/metadata transition | Started the 280-track Bedtime Music playlist while Favorites and Playlists child refreshes ran concurrently. Hubitat briefly retained the prior favorite metadata, then updated to `currentPlaylist=Playlist #5 Bedtime Music`, `currentFavorite=No favorite playing`, and the correct `Warm Piano Mood` track; it matched Sonos after settling. No stale match persisted, but deterministic overlapping XML parsing was not induced. |
| SA-11 | Confirmed and corrected; C-7 retest passed | A one-shot app hook refused Sebastian’s Room’s `currentShuffleMode=on` event. Sonos reported shuffle on while Hubitat remained off, and a repeated `setShuffle(on)` produced no new NOTIFY, leaving the attribute stale. The fix returns event-publication success from the app emitter and clears only the affected AVT sent-value marks in the player when publication fails; it does not enqueue or retry the refused event. With the fix deployed, the same refusal was injected. A later Pause generated a normal AVTransport observation carrying the unchanged shuffle state, and Hubitat recovered to `on` while Sonos remained on. Temporary hook removed; shuffle was restored off, repeat-one/crossfade-on retained, playback resumed at volume 10. Focused app regression verifies refusal-driven mark invalidation. |
| SA-12 | Not reproduced in bounded init/membership overlap | Started Arc initialization and immediately added Arc to Sebastian’s playing group. Sonos and Hubitat converged on the two-player group with the expected coordinator and member count; Arc was then ungrouped, stopped, and restored to its original volume. No delayed topology response was injected, so stale-query overwrite remains untested. |
| SA-13 | Not reproduced in bounded three-player topology churn | Formed a three-player Arc/Cora/Sebastian group, then issued concurrent ungroup requests and repeated regroup/ungroup activity. Sonos and Hubitat converged to the expected six individual logical groups; player member counts returned to 1. No mixed snapshot persisted. Parent logs showed topology publications of 1.1–2.2s during churn, but no evidence the final state was stale. |
| SA-14 | Not reproduced in overlapping group changes; delayed response not injected | Concurrent add/un-group operations around the Arc/Cora/Sebastian group churn ultimately converged to the requested stable singleton topology. Initialization/membership overlap also converged correctly. No request-specific delayed topology response or operation-ID misattribution was injected. |
| SA-15 | Not reproduced in bounded follower-volume transition | Added Arc as a follower to Sebastian’s Room, issued native group volume 6, then concurrently ungrouped Arc and requested Arc level 5. After convergence Sonos reported Arc 5 and Sebastian’s Room 9; Hubitat reported singleton membership for both. No stale held GRC report overwrote Arc’s new value. One transition does not exclude a narrow timing race. |
| SA-16 | Not reproduced in bounded coordinator transfer | Arc played “Peepers On Crane Pond” at 4 while Sebastian’s Room played “Marine Layer (Nature)” at 10. Cora was moved from Arc’s group to Sebastian’s; after convergence Cora and Sebastian both showed the latter track, Arc retained its own track, and no stale Arc metadata remained on Cora. Cora was ungrouped and Arc stopped afterward. No artificial callback delay was used, so delayed-callback race remains possible. |
| SA-17 | Confirmed; fix deployed and retested | Before fix, Play queued at 10:39:15.192, sent at 10:39:16.513 and SOAP-acknowledged at 10:39:16.643, but did not clear until the status watchdog confirmed playback at 10:39:20.847 (about 4.2s after successful acknowledgement). After driver update 147, Pause at volume 10 was sent at 10:46:08.377, acknowledged at 10:46:08.447, followed by the AVTransport PAUSED notify at 10:46:08.562 and command confirmation at 10:46:08.914. |
| SA-18 | Confirmed; fix deployed and retested | A temporary DNI-scoped cadence command sent eight Next requests at a nominal 250ms interval; observed enqueue gaps were 286–402ms. Before the fix, the overwriteable drain was postponed and seven commands remained queued after the stimulus. The corrected driver retained the first drain deadline: first SOAP Next was sent about 1.3s after the first enqueue, then all eight distinct commands were dispatched in order and confirmed; dispatch spacing reflected normal active-command confirmation (~3.3–5.9s), not request postponement. Regression coverage verifies a single initial drain schedule and FIFO queue contents. Temporary code was removed; the cadence hook was absent in the subsequent temporary SA-26 build and remains absent from C-7 record 1029 version 167. |
| SA-19 | Not reproduced with controlled callback loss | Loaded the 280-track Bedtime Music playlist at volume 10, then armed a temporary player hook to drop the successful Next SOAP callback after the request had already been dispatched. Sonos moved exactly one track (`Warm Piano Mood` → `No Sign of Emotion`); the driver confirmed the active command from the playback-status event, logged one attempt, and did not resend. The original Marine Layer favorite and repeat-one/shuffle-off/crossfade-on modes were restored at volume 10. The callback-drop hook was removed; clean C-7 driver v180 was installed and Sebastian’s Room initialized. This simulates a lost response at the callback boundary rather than a physical network disconnect. |
| SA-20 | Sequential setters pass; concurrent setters inconclusive | On the 280-track Bedtime Music playlist, individual Hubitat `setShuffle(on)`, `setRepeatMode(repeat all)`, and `setCrossfade(off/on)` operations were each checked against Sonos MCP; each took effect when issued and observed sequentially. A new parallel setter batch returned success for all three, but the immediate independent Sonos read showed shuffle on and crossfade off while repeat remained repeat-one. The value could have been an in-flight observation; no stable wrong-state interval was established. Importantly, this batch overlapped the deliberate AVTransport subscription failure test, so the missing event stream could leave the driver's cached mode attributes stale and confounds the result. A later isolated sequential Hubitat check again applied shuffle on, repeat-all and crossfade off independently; Sonos MCP confirmed each requested value before moving to the next setter. Modes were restored to repeat-one on, shuffle off, crossfade on and Hubitat attributes subsequently matched Sonos. |
| SA-21 | Position acquisition and stream-restoration pass under scoped diagnostic override; preference UI path untested | C-7 driver v150/v153/v155 temporarily forced the opt-in getter for only Sebastian’s Room, and v153/v155 additionally routed that player’s TTS through the local stream-restore path. A 280-track seekable playlist reported `trackPosition`/`trackPositionUpdated` repeatedly at about five-second intervals; a seek near 30 seconds produced a subsequent report at 31 seconds. A zero-volume (`-1` sentinel resolves to 0) TTS stream logged `matchingSnapshot=true`, restored the playlist, and playback position advanced from about 68 to 83 seconds across the announcement interval. The playlist later looped from 110 to 5 seconds under repeat-one, consistent with a natural track restart rather than a restoration reset. All test-only overrides were removed by v156; preference remains false, poll job is absent, and initialization reset both position attributes to 0. |
| SA-22 | Inconclusive under bounded grouping churn and cross-room activity | Three-player regroup/ungroup activity overlapped group-state and topology callbacks. Parent logs recorded `publishZgtPlayerAttributes` at 1.1–2.2s and `recalculateVolumeState` at 1.5–2.1s. A later concurrent three-second fade on saved group 408 and independent Kitchen level change were accepted; the group request reached the parent at age 16ms and was processed, and no `Slow lock wait: work` warning was logged. This did not expose an unrelated player command specifically waiting for the same lock, and the diagnostics do not provide full lock hold attribution; no starvation was established. |
| SA-23 | Not reproduced in concurrent catalog refresh/playback workload | Favorites and Playlists refreshes completed alongside starting a multi-track playlist. In a second bounded check, simultaneous Arc and Kids’ Room reinitialization overlapped Sebastian’s 22-favorite/5-playlist ContentDirectory refresh; both catalog browses completed, with no semaphore/timeout warning in the sampled parent logs. Discovery UI remains untested. |
| SA-24 | Queue head-of-line blocking confirmed with driver-boundary no-response injection | A temporary one-shot hook let an AVTransport SUBSCRIBE enter the normal queue, armed its 60-second watchdog, then withheld the socket connection/response. Three different RenderingControl/GroupRenderingControl requests queued behind the active AVTransport GUID; no later service request dispatched during the wait. At 60 seconds the watchdog expired the AVTransport request, scheduled its retry for 60 seconds later, and queued RC/GRC requests dispatched and were accepted at 16:58:07–16:58:08. Subsequent clean driver initialization yielded fresh AVTransport, ContentDirectory, ZGT and AlarmClock acceptance by 17:00:40. The temporary hook was removed; clean driver v190 is installed, player initialized, volume 10. This proves per-player queue head-of-line delay under a no-response simulation, not a physical stalled TCP socket. |
| SA-25 | Inconclusive; one unchanged-topology initialization measured | A later Arc reinitialization received a ZGT payload containing the same six-room topology. The parent ran `setZgtPayload` in 157ms and `publishZgtPlayerAttributes` in 443ms; endpoint checks logged eight unchanged mappings. No error or work-lock warning accompanied this single sample. It is not a count of naturally recurring identical notifications and does not establish the CPU share or safe suppression opportunity. |
| SA-26 | Inconclusive; short measured workloads | Eight active-player level changes between 8 and 10 produced a player-device stats delta of +24 executions, +6 reported events and +6 states; cumulative driver runtime increased 1.569s (reported average ~65ms/execution). A separate 20-call alternating 9/10 workload completed in about 3 seconds; player 383 runtime diagnostics changed by +29 executions, +2,376ms cumulative runtime, +14 events and +14 states. A further 100 sequential alternating 9/10 `setLevel` calls were all accepted; device diagnostics changed by +261 executions, +14,356ms cumulative runtime, +63 events and +63 states. In this run, 20 additional alternating 8/10 Hubitat setLevel calls were accepted and ended at 10; player 383 stats changed +98 executions, +7,278ms cumulative runtime, +30 events and +30 states. Hub load was 0.27 before the additional workload series and 0.58 afterward, but intervening initialization and background activity confound attribution. A fresh 20-call alternating 8/10 Hubitat workload on Sebastian’s Room ended at 10 and remained playing; device stats increased by 55 executions, 3,179ms cumulative runtime, 12 reported events and 12 states. Hub load changed from 0.12 immediately before the batch to 0.34 afterward. That small-sample observation is likewise confounded and is not CPU attribution per notification or a controlled logging comparison. Temporary per-DNI logging suppression was removed afterward. |
| SA-27 | Not reproduced in bounded group-volume test | Temporarily joined Arc (4) to Sebastian’s Room (10), sent native Hubitat group volume 6, and Sonos reported player levels 3 and 9 (preserving the 1:2.5 balance; mean/group volume 6). Arc was ungrouped, both original volumes were restored (Arc 16, Sebastian’s Room 10), and the original six-room topology was verified. No volume exceeded 10 during grouped playback. |
| SA-28 | Partial; physical signal transition not tested | With Arc volume reduced to 4, invoked Hubitat `selectTV`. Arc switched to `x-sonos-htastream:...:spdif`; the driver logged `signalStatus=no-signal` and Sonos reported no playable audio. Hubitat Stop on this no-signal URI returned HTTP 500 after retries; loading the original favorite at volume 4 and then stopping succeeded. Arc was restored idle at its original volume 16. An earlier C-7 snapshot found Arc playing TV Audio; Sonos MCP confirmed the source, Hubitat reported `audioSourceSignalStatus=signal`, and the driver logged `signalStatus=signal` with Dolby Digital Plus 5.1. This is a positive steady-state signal observation, not an off/on HDMI ARC/eARC transition; that transition remains unverified. |
| SA-29 | Pass in observed topology and player reinitialization; secondary recovery untested | Sonos MCP identifies Arc + Sub Mini as bonded devices, and Kids’ Room as a two-device bonded logical player. Hubitat has corresponding logical player entries. Explicit Arc and Kids’ Room initialization completed without exposing bonded components as additional logical players; a satellite power-cycle and secondary endpoint recovery were not tested. |
| SA-30 | Concurrent fades and grouping-pressure check completed; one over-cap transient observed | Earlier simultaneous fades and cancellation checks completed as recorded. Additional check: with Arc/Kids, Sebastian/Cora, and Kitchen at level 6, started concurrent six-second group-device fades to 8 on device 404 (Arc group) and 408 (Sebastian/Cora group), while adding Kitchen to the Arc group. Both fade callbacks logged completion at target 8 about 0.13s apart; Sonos and Hubitat converged to Arc+Kids+Kitchen, Sebastian+Cora, and the other two singleton groups. However, Sonos reported the playing Sebastian speaker at volume 11 after the proportional group-volume update. The group was immediately lowered to average 6 (Sebastian 8, Cora 4), then groups were dissolved and original levels restored. This is a real over-cap transient from the test and invalidates any blanket claim that every playing volume remained <=10; no further volume-raising group test was performed. |

## Actions / changes made

Sebastian’s Room was briefly lowered from 15 to 10 while audio played, paused
for testing, then restored to volume 10 for the active test sequence. The
temporary group-volume test was ungrouped and verified restored. Playback modes
and the original “Marine Layer (Nature)” favorite were restored after the
playlist/skip tests. No network, firmware or hub restart changes were made.
During the additional SA-30 grouping-pressure test, the playing Sebastian
speaker briefly reported volume 11 after a proportional group-volume command;
the group average was immediately reduced to 6, and subsequent active playback
was verified at volume 10. This unexpected transient is recorded explicitly.
When this test session resumed, the separate Sonos Kitchen room was found
playing at volume 30 and was lowered to 10 without changing its playback
source; Sonos MCP and the refreshed Hubitat level confirmed volume 10. A later
observation found Kitchen at volume 38 while still playing, so it was lowered
again to 10 and both Sonos MCP and Hubitat confirmed the new level. Sebastian’s
Room remained at volume 10. The Kitchen level change appears to have been
external to this test sequence; its playback was not stopped or otherwise
altered.
At the start of this continuation, Arc was playing TV Audio at volume 42
(external state; not caused by the test run). It was lowered to 10 before any
further Arc interaction. A later final-state read found Arc at 42 again while
on TV Audio; the cause was not established, and it was immediately lowered to
10 again. No further Arc interaction is planned in this run. Sebastian’s Room
remains on Marine Layer at 10. A controlled 8/10 slider workload and cross-room
fade check restored Sebastian and Kitchen to their pre-workload level 10. The
latest Sonos read after the second correction reported Arc 10. This repeated
external change means volume should be rechecked before any future test.

## Latest C-7 / Sonos state verification

At the prior verification, Hubitat app type revision 226 and player driver
record 1029 version 194 were installed. The driver source contained no temporary
test-hook marker. Sonos MCP and Hubitat agreed on the six logical-room topology.
Only Sebastian’s Room was playing, at volume 10; Arc was idle at volume 10.
Kids’ Room was idle at volume 14, so no sound was being played above the cap.
The other idle players were at volumes 10, 7 and 7. Hubitat showed Arc on its
TV-audio source with transport stopped, `audioInputFormat` zeroed,
`htControlTosLinkConnected=0`, and `audioSourceSignalStatus=no-signal`;
Sonos MCP reported Arc idle. This does not establish a physical TV transition.
A current C-7 device search for “TV television remote” returned no matching
devices, so no TV power/input control is available through the connected hub
tools. The current Arc state differs from the earlier positive TV-signal
snapshot noted in SA-28; both were retained as time-bounded observations.

## SA-08 parse-order probe attempts

The first temporary hook placement and pause/resume probes did not produce a
matching delay log, so those attempts were inconclusive. A later temporary
one-shot hook was placed after AVTransport subscription/header validation and
before the local sequence stamp. Its `TEST ONLY: SA08 delayed accepted
AVTransport before sequence stamp` log was observed twice (19:34:08 and
19:35:11 hub-local time), proving that accepted AVTransport work entered the
delayed boundary. Pause/resume and shuffle on/off stimuli succeeded; Sonos
remained playing at volume 10, and Sonos MCP and Hubitat ultimately agreed on
shuffle off. However, no sufficiently correlated captured old/new event pair
demonstrates whether a stale delayed callback was rejected or whether a race
was exposed. Therefore SA-08 remains **inconclusive**, not passed. All
temporary commands and hook code were removed; a fresh C-7 read confirmed
player driver record 1029 version 202 contains no SA-08 test-hook markers.

## Latest continuation verification

After the SA-08 probe, Sonos MCP showed the six logical rooms as singletons;
only Sebastian’s Room was playing, at volume 10. Hubitat showed that player as
playing at level 10 with shuffle off, matching Sonos. Arc was idle at level 10.
No further sound was played above volume 10. The current installed player
driver is record 1029 version 202 and is free of the temporary SA-08 hook.

The investigation remains open for the physical TV transition (SA-28),
secondary-device power-cycle (SA-29), authenticated Discovery/preferences UI
paths (SA-21/SA-23), and the other explicitly inconclusive or unforced race,
physical-fault, and CPU-attribution scenarios recorded in the issue table.
These are not counted as achieved merely because the source-level or bounded
checks passed. The 24-hour soak tests remain excluded by scope.

On this continuation, a fresh C-7 code read confirmed player driver record
1029 version 202 without test-hook markers. Sonos MCP again showed six
singleton rooms, only Sebastian’s Room playing (volume 10), and all other
players idle; the complete per-player volume read was Sebastian 10, Arc 10,
Kitchen 10, Cora 7, Bedroom 7, and Kids’ Room 14. Hubitat agreed that
Sebastian’s Room was playing at level 10 with shuffle off. Hub CPU load average
was 0.14 across four processors; this is a point-in-time reading, not CPU
attribution. C-7 device searches for TV/television/remote/power and outlet/plug
returned no devices, so these tools expose neither television control nor a
safe power-cycling endpoint for physical equipment. The SA-21 preference and
SA-23 Discovery interface require authenticated UI interaction not exposed by
the available C-7 MCP calls.

## SA-07 deterministic ordering recheck

The SA-07 result above used the actual C-7 driver's accepted AVT path rather
than a harness-only simulation. On the first pass, a temporary baseline build
restored the original behavior where an unchanged newer `PLAYING` observation
does not advance the per-attribute sequence watermark. The delayed older
`PAUSED_PLAYBACK` was then allowed through to the app; independent Sonos MCP
reported `PLAYBACK_STATE_PLAYING` while Hubitat reported `paused`. The corrected
build was deployed and subjected to the same pause/resume ordering with the
same 30-second delay. The older callback completed without changing the
Hubitat `playing` status. Test-only driver methods, metadata and scheduling
hooks were removed before installing v190.

## SA-17 correction

An accepted AVTransport notification updated attributes and the parent but
never informed the transport-command confirmation tracker. Successful
Play/Pause/Stop commands therefore waited for a status-watchdog query even when
the speaker had already sent the authoritative state notification. The player
now feeds recognized AVTransport `TransportState` values into command
confirmation as soon as they are parsed. Partial status observations preserve
previously observed item/position fields so a status-only notification does
not erase position data received over the WebSocket path.

Changed working-tree files:

- `Apps/SonosAdvancedApp.groovy`
- `Drivers/Component/SonosAdvPlayer.groovy`
- `tests/src/test/groovy/dwinks/hubitat/functional/SonosAdvancedAppSpec.groovy`
- `tests/src/test/groovy/dwinks/hubitat/functional/SonosAdvPlayerSpec.groovy`
- This report

C-7 driver record 1029 was updated from version 146 to 147 through the
user-authorized Hubitat code update interface. The fix is active on the test
hub; app code was not changed. The focused spec passed after the partial-status
merge correction: 410 tests, zero failures. The first run revealed that a
status-only observation could overwrite an existing position snapshot; that
was corrected before the successful rerun.

## SA-21 position polling and restoration

The local opt-in polling implementation was deployed to C-7 in player driver
record 1029. Because the installed preference was false and the connected MCP
does not expose device-preference writes, the test used temporary getter
overrides scoped to DNI `542A1B5D6A70`; those overrides were removed before the
run ended. The test also forced that player's TTS route to local
stream-and-restore and passed the `-1` sentinel so calculated announcement
volume was exactly 0. Sonos reported volume 0 during the TTS request and was
restored to 10 afterward. No audible output was generated above volume 10.

Hubitat recorded position events about every five seconds while the seekable
playlist played. The restoration attempt logged `matchingSnapshot=true` for
its announcement correlation. After the short TTS stream, the playlist was
playing again; position advanced from roughly 68 to 83 seconds between
pre-announcement and post-announcement observations. It later reached roughly
110 seconds and returned to 5 seconds while repeat-one was enabled, consistent
with a natural loop rather than an announcement-induced reset. This is a
bounded positive observation, not a long-duration seek-accuracy test.

An earlier attempt immediately after a driver reinitialization logged
`No AVTransport snapshot is available to restore` and did not restore the
previous transport. At that point the new AVTransport subscription had not
yet delivered its initial notification. After that notification and subsequent
track-state events arrived, the repeated announcement test logged a matching
snapshot and restored successfully. This leaves startup-before-first-AVT
announcement behavior as a specific timing gap rather than counting it as a
stable-playback restoration failure.

Test-only overrides were removed by C-7 driver version 156. The normal
`settings.enableTrackPositionUpdates` getter is restored and remains false;
`initialize()` clears stale position attributes to zero when disabled. A final
device check showed no `queryTrackPosition` scheduled job. No user preference
was permanently changed.

## Remaining test gaps (excluding the 24-hour soak)

The present run did **not** complete the full plan. The following require
physical faults, temporary targeted timing instrumentation beyond direct MCP
actions, or UI/hardware setup not available through the connected tools:

- **Network/subscription faults:** SA-03's test used accepted-NOTIFY suppression
   at the driver/app boundary, not a physical lost-notification path. SA-24 used
   a driver-boundary no-response simulation, not a physical socket stall. SA-19
   used callback-boundary response loss, not a physical network disconnect.
  SA-01's controlled 412 response/recovery path was exercised, but natural
  lease expiry was not.
- **Forced ordering/concurrency races:** SA-08 through SA-10, SA-12 through
  SA-16, SA-22 and SA-25 (delayed parse/query callbacks, parallel topology
  publication, announcement/follower hold races, and lock attribution).
- **UI / special source / workload:** SA-21's normal preference-save UI path
  and SA-23's Discovery UI remain untested; SA-26's sustained notification CPU
  attribution and SA-28's actual HDMI ARC/eARC TV transitions are incomplete.
  SA-30 grouping pressure was exercised, but exposed the brief volume-11
  transient recorded above; safe bounded validation needs follow-up.

SA-01 through SA-06, SA-10 through SA-17, SA-20, SA-22, SA-23, SA-27,
SA-29 and SA-30 have bounded observations as described above, but their full
criteria were not completed. SA-18's defect is now confirmed with a controlled
cadence stimulus and the deployed fix was verified. SA-25/SA-26 remain
inconclusive. SA-07 was subsequently reproduced with an intentionally delayed
older AVTransport callback, corrected and retested successfully on C-7 as
described above.
SA-03 was exercised with application-boundary fault injection, and SA-05's
coalescing defect and SA-11's refused-publication stale-state defect were
reproduced and corrected, but neither substitutes for network-level failure
testing.
Therefore the “entire list except soak tests” completion criterion is not met.
No hub reboot or destructive fault was used to force coverage. The SA-30
grouping-pressure test briefly exceeded the requested playback-volume cap, as
documented above.

The present autonomous run added a real multi-track playlist transport test,
sequential playback-mode checks, a bounded coordinator transfer, and concurrent
two-group fade/cancellation checks, and restored the original favorite and
settings. It still does **not** satisfy the
requested entire-list criterion: SA-08–10,
SA-12–16 (race windows), SA-22, SA-25–26, SA-28 and the grouping-
pressure part of SA-30 remain unverified or inconclusive. SA-03 has only
simulated application-boundary suppression; SA-21's UI preference path and
SA-23's Discovery UI remain untested. No uncertain case is counted as passed.

## Additional bounded observations

- Repeated external Sonos pause/resume cycles at volume 10 generated a burst
  of AVTransport NOTIFYs; Hubitat converged to `playing`, matching Sonos. A
  later deterministic delayed-callback replay reproduced the SA-07 stale-state
  defect on the baseline and verified the sequence-aware fix on C-7.
- Four rapid app commands (pause, play, pause, play) left only the newest
  absolute command queued, consistent with the documented latest-wins policy.
- A seven-step level workload while paused stayed within 1–10. The C-7 CPU
  sample changed from 0.24 to 0.31, while device runtime increased by roughly
  1.8 seconds; these cumulative/single samples cannot establish SA-26.
- After active tests, Sebastian’s Room was restored to playback at level 10.
  Sonos and Hubitat both report active playback, with no sound above 10.
- The temporary Arc/Sebastian group used native Hubitat `addPlayerToGroup`,
  `setGroupVolume`, and `ungroupPlayer` commands. The initial Sonos MCP
  `add_players_to_group` request did not change membership; the Hubitat path did.
  After ungrouping, Sonos returned to the original six logical rooms and the
  two changed volumes were restored.
- SA-18 fix recheck on C-7: eight Next commands were enqueued 286–402ms apart.
  The first SOAP dispatch began about 1.3 seconds after the first enqueue;
  all eight were subsequently sent and confirmed in FIFO order. The command
  cadence no longer replaces/postpones the initial drain. The temporary
  stimulus was removed and source v164 contains neither temporary command nor
  diagnostic step handler.
- The track-position feature now queries AVTransport `GetPositionInfo` while
  enabled, parses `RelTime`, rejects stale-track responses, and stops polling
  when disabled or playback stops. C-7 position acquisition and stream
  restoration were observed under a temporary per-player test override; the
  actual user preference was not changed and its UI-save path remains untested.
- Final restore: Sebastian’s Room is playing the original “Marine Layer
  (Nature)” favorite at volume 10, with repeat-one on, shuffle off and
  crossfade on.
- For an earlier SA-30 check, simultaneous three-second `setLevel` fades ran through saved group
  device IDs 404 (Arc + 2 others; current membership Arc only) and 408
  (Sebastian’s Room + Cora’s Room; current membership Sebastian only). Both
  reached their requested levels with 0.3 seconds difference in logged
  completion. Arc was idle throughout; Sebastian’s playback remained at or
  below 10. Both volumes were restored after the test. A later grouping-pressure
  run did produce the explicitly documented brief volume-11 transient.
- A second six-second two-group fade was started; Arc’s fade toward 8 was
  canceled by an immediate setLevel(5), while Sebastian’s fade completed at 6.
  Later Sonos MCP reads showed Arc 5 (not continuing to 8) and Sebastian 6.
  Arc was idle before restoring its original level 16; Sebastian returned to
  10. This covered cancellation without simultaneous grouping operations.
- For SA-13/SA-22, a temporary three-player Arc/Cora/Sebastian group was
  created, then removed with concurrent ungroup commands; a serial regroup
  followed by concurrent ungroup also converged to six standalone rooms. Sonos
  and Hubitat agreed after settling. The parent emitted slow-callback warnings
  during this topology churn (publication 1.066s and 2.229s; volume
  recalculation 1.478s and 2.149s), but no persistent topology mismatch or
  semaphore timeout was observed.
- For the SA-18 burst, four parallel Hubitat `nextTrack` invocations produced
  four distinct queued GUIDs within 125ms. All four SOAP requests were sent
  once and confirmed in order; first dispatch occurred ~1.5s after first
  enqueue. The 280-track playlist advanced, and the original favorite was
  restored afterward.
- A second SA-18 attempt loaded the same long playlist and issued four
  individually paced `nextTrack` calls. The hub recorded distinct command
  GUIDs and confirmed all four in order; the measured enqueue spacing was
  roughly 2 seconds, not the plan's 300–500ms cadence. This confirms the
  sustained cadence condition was still not achieved. The original favorite
  was restored afterward.
- During SA-03 testing, a temporary suppression hook was scoped to Arc, the
  elected ZGT owner. With that hook active, Hubitat retained singleton Cora/Kids
  topology while Sonos had grouped them; after unsuppression, a later topology
  notification reached the app and Hubitat converged. The hook was removed and
  the original six-singleton topology was restored.
- During SA-05 testing, the original C-7 queue coalesced a normal AVTransport
  unsubscribe behind an active orphan unsubscribe. The fix now deduplicates
  unsubscribe work by captured SID. Repeating with a synthetic current SID
  dispatched the normal unsubscribe separately after the orphan request. The
  test command was removed and Arc reinitialized.
- During SA-19 testing, a dropped successful callback after a real Next request
  did not cause a duplicate SOAP send: the actual track change confirmed the
  command. The test-only callback dropper was removed; the original Marine
  Layer favorite and repeat-one/shuffle-off/crossfade-on modes were restored.
  Sebastian’s Room is playing at volume 10.
- The SA-05 regression is in `SonosAdvPlayerSpec`: an orphan SID request must
  not suppress a queued unsubscribe for the current SID. Targeted player lint
  reported no violations; all 417 player-driver spec cases passed; full repo
  lint reported no violations. The SA-11 app/player change was then deployed
  and verified on C-7 as app v226/player v181. Both sources are clean with no
  temporary injection hooks.
- For SA-15, Arc (4) joined Sebastian’s Room (10); native group volume 6 ran,
  and Arc was ungrouped while its new standalone level 5 was requested. Once
  settled, Sonos and Hubitat agreed on Arc volume 5, Sebastian’s Room volume 9,
  and singleton membership. Both values were restored afterward.
- For SA-16, Arc and Sebastian’s Room played distinct tracks at volumes 4 and
  10. Cora joined Arc and was then moved to Sebastian’s group. After the
  topology settled, Sonos MCP showed Cora with Sebastian’s track while Arc
  retained its own track; no stale former-coordinator metadata was observed.
  Cora was ungrouped, Arc was stopped, and the baseline state restored. This
  did not inject a delayed callback.
- For SA-28, Arc volume was first reduced to 4 before `selectTV`. The player
  entered the TV URI but the driver observed `no-signal`; a Stop against that
  no-signal URI received HTTP 500 on three attempts. Restoring a supported
  favorite URI at volume 4 allowed Stop to complete. The room was left idle
  and its original level 16 restored. No TV power/input transition was
  available to test.
- For SA-12, Arc `initialize` was started immediately before joining it to the
  playing Sebastian group. Sonos MCP and Hubitat settled on Arc + Sebastian
  with the correct coordinator and member count. Arc was then ungrouped and
  stopped, restoring its idle state and original volume. Because no artificial
  callback delay was used, this is only a bounded convergence observation.
- For SA-26, eight active volume changes between 8 and 10 were bracketed by
  Hubitat runtime-stat snapshots for Sebastian’s Room. The delta was 24 device
  executions, 6 events, 6 states and 1.569 seconds of cumulative driver
  runtime; the post-workload hub CPU load sample was 0.29. The snapshot has no
  notification-level CPU attribution and no matched logging-level control, so
  the candidate remains inconclusive.
- For SA-10/SA-23, the Bedtime Music playlist was started while the Favorites
  and Playlists child refresh commands ran concurrently. An immediate read
  briefly showed the previous favorite metadata; a subsequent read showed
  Sonos and Hubitat both on `Warm Piano Mood`, with the playlist title and no
  favorite match. The catalog children completed without a timeout.
- Follow-up regression work after the bounded C-7 run added focused harness
  coverage for a rejected UPnP renewal followed by a fresh SUBSCRIBE, stale
  AVT observations arriving after a newer unchanged observation, and serialized
  merges of the driver's shared AVT runtime snapshots. The SA-09 test starts
  concurrent threads with disjoint partial snapshots and asserts neither delta
  is lost. These are unit-test results, not additional on-device fault/race
  injections, so they do not upgrade the corresponding on-device issue statuses
  above.
- Additional SA-01 renewal check: a temporary command injected an invalid local
  AVTransport SID and called the ordinary renewal handler. The Sonos HTTP 412
  was observed at 12:54:51 hub-local time; the fresh SUBSCRIBE was accepted at
  12:55:52 with a new SID and 3600-second lease. The temporary command was
  removed immediately afterward. A subsequent clean code save caused normal
  driver reinitialization; the deployed driver later reached code version 164, and a
  source read confirmed no test hook remains. The final check found the original
  favorite playing at volume 10, repeat-one and crossfade on, shuffle off, and
  all six logical rooms ungrouped. AVTransport notifications and catalog
  refreshes were flowing after reinitialization. This validates the response/
  recovery path, not a naturally expired or lost lease.
- Additional SA-04/SA-05/SA-06 check: three Arc `initialize` commands were
  issued concurrently while Arc was idle. The driver completed a new startup;
  HTControl, RenderingControl, GroupRenderingControl and AVTransport received
  HTTP 200 and accepted new SIDs, with initial NOTIFYs subsequently processed.
  No orphan log was found in the captured window and the Arc remained idle.
  This does not force an initial NOTIFY-before-response race, an orphan SID
  overlap, or a quiet-through-expiry scenario.
- Additional SA-23 check: Favorites and Playlists refresh commands were issued
  concurrently against the playing Sebastian’s Room player. Both returned
  successfully; parent logs during the observed window contained no semaphore
  or timeout error. This short check does not establish worst-case child-app
  behavior or deadlock absence.
- Additional SA-30 check: Both independent groups were actively playing at
  volume 10, then Hubitat group devices 404 (Arc) and 408 (Sebastian’s Room)
  started concurrent ten-second fades to 6. Both reached 6; their fade-start
  logs were 50ms apart. A second concurrent pair ramped from 6 toward 10;
  Arc was immediately retargeted to 7 while Sebastian’s fade continued.
  Sebastian reached 10 while Arc remained at 7, confirming cancellation of
  the Arc fade without disrupting the other group. Arc was stopped before its
  idle volume was restored to 16. No speaker exceeded volume 10 while playing.

## Next test sequence / open work

1. Further distinguish physical network loss from the bounded simulations for
   SA-03/19/24; SA-01 natural lease expiry is also not observed.
2. The reproduced SA-07 defect is fixed and C-7 retested. Race windows for
   SA-08–10 and SA-12–16 were not deterministically forced; the bounded
   observations and Spock coverage do not establish absence.
3. Instrument lock wait/hold attribution and isolate unchanged-topology CPU
   cost (SA-22/25); current SA-26 measurements are short and confounded.
4. Test SA-21's ordinary preference-save path and SA-23's Discovery UI through
   Hubitat's authenticated app UI; the connected MCP exposes no UI interaction.
5. Exercise SA-28's actual TV on/off/input transition and SA-29's secondary
   endpoint power-cycle recovery. No TV/remote appeared in current C-7 device
   search; the satellite power cycle is physical.
6. Do not repeat the SA-30 group-volume increase: prior run produced a volume-11
   transient while playing, contrary to the hard <=10 sound constraint.
7. Omit the 24-hour soak tests as requested.

## Verification in this continuation

- Focused Sonos regression specs rerun with `--rerun-tasks`: 419 player tests
  and 417 app tests passed, with zero failures, errors or skips.
- Full repository `./gradlew lint`: passed with no violations.
- `git diff --check`: passed.
- Rechecked C-7 source: app type revision 226, player driver record 1029
  version 194, with no temporary test-hook marker.
- Rechecked live Sonos volumes/topology against Hubitat: only Sebastian’s Room
  was playing, at volume 10; all other logical rooms were idle. No additional
  sound was played during this continuation.

These checks do not close the hardware/UI and deterministic race gaps above.
The report remains an investigation record; the entire-list completion
criterion is still unproven.


## Per-player audioClip watchdog validation (2026-12-16)

The instrumented app (`206 v253`, instance `126`) sent silent clips to
Bedroom (device `393`), whose speaker volume was 7. Arc and Kids’ Room
were excluded. The probe dropped one real WebSocket `DONE` from each
test clip after Sonos accepted its POST. Each clip had a 3-second declared
duration and a 90-second watchdog margin.

| Path | C-7 local time (EST) | Result |
|---|---|---|
| Direct high-priority player clip | 13:59:05.405–14:00:40.276 | Sonos returned HTTP 200. The probe dropped `DONE` at 13:59:07.355. The watchdog expired at 14:00:38.073 and released the player queue. The queued follow-up received HTTP 200 at 14:00:38.449 and `DONE` at 14:00:40.276. |
| Unchimed high-priority group overlay | 14:00:40.818–14:02:15.906 | Sonos returned HTTP 200. The probe dropped `DONE` at 14:00:43.156. The player watchdog expired at 14:02:13.671. The queued follow-up received HTTP 200 at 14:02:13.982 and `DONE` at 14:02:15.815. The seeded active group announcement record was still present at 14:02:15.906. |

The overlay test seeded the active coordinator announcement record and
exercised the real overlay dispatch and WebSocket status handling with
Bedroom as the sole target. It did not start a live coordinator stream.
Bedroom still reported stopped, unmuted, and at volume 7 after both tests.

Deployed the watchdog patch alone on top of the C-7 pre-test app source.
Readback of `206 v255` matched the submitted source exactly and contained
no test probe. Deployment verification used source readback only.

### Clean v255 playback smoke test

| Path | C-7 local time (EST) | Result |
|---|---|---|
| Direct high-priority player clip | 15:53:17.959–15:53:21.576 | Passed on Bedroom (device `393`), which reported volume 7. `playHighPriorityTTS` requested explicit zero clip volume. The app logged one POST at 15:53:17.959, `ACTIVE` at 15:53:19.468, and `DONE` at 15:53:21.576 for the same clip. |
| Unchimed high-priority group overlay | 15:55:30.450–15:55:56.171 | Passed with Bedroom as coordinator and Cora’s Room as its only follower. The standard announcement started at 15:55:30.450. While it was active, the app dispatched two high-priority TTS clip POSTs at 15:55:34.912. Bedroom reported `ACTIVE` at 15:55:35.296 and `DONE` at 15:55:37.270. Cora’s Room reported `ACTIVE` at 15:55:35.414 and `DONE` at 15:55:37.341. The regular clips were re-posted after the overlay and the group announcement finished with `DONE` at 15:55:56.171. |

The overlay used a temporary Hubitat group device (`416`) for the existing
Bedroom and Cora’s Room speaker group. Both speakers reported volume 7
before and after the test, and the clips requested explicit zero volume.
The temporary group was removed and its absence verified in the group
table and device inventory. Both speakers remained stopped with their
original Sonos grouping. Arc and Kids’ Room received no test commands.
The dropped-`DONE` recovery result is recorded above under app `206 v253`.
