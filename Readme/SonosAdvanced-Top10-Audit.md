# Sonos Advanced — top 10 end-user issues (code audit)

**Audited 2026-12-18 · Sonos Advanced Controller 0.20.6 · HEAD `7aec6868`**

This began as a read-only code audit of HEAD `7aec6868`. On 2026-12-18 every
finding was then exercised on the owner's C-7 (`192.168.1.3`, firmware 2.5.3.146);
the result of each run is in an **On-device result** block inside its section and
in the *On-device* column below. The hub's player driver (1029), group driver
(1028), parent app (206), Discovery app (236) and alarm manager driver (1101) were
fetched from the hub and are byte-identical to HEAD. Where a run needed a condition
the hub could not produce on its own (an unreachable speaker, a speaker restart, an
alarm SOAP call), a temporary change was made on the hub only, never in the
repository, and reverted; each section says what was changed and how it was
restored. Sonos-side proof of sound came from Sonos's own websocket
`audioClipStatus` events and from the speakers' HTTP fetches of the test file, so no
human listening was needed. The procedures below are the original ones; they remain
valid for re-running on any hub.

It does not repeat the earlier trackers. Where a finding touches one, the prior ID
is cited:
[defect review SA-01–SA-30](SonosAdvanced-Defect-Review.md),
[diagnostic review 1–12](SonosAdvancedReviewFindings.md),
[C-7 test report](SonosAdvanced-C7-OnDevice-Test-Report.md).

## Summary

| # | Finding | Who is affected | Confidence | Test needs | On-device (C-7, 2026-12-18) |
|---|---|---|---|---|---|
| F-01 | A rejected Next/Previous blocks Play/Pause/Stop for about 30 s | Anyone who presses Next on radio, TV input or the last queue track | Confirmed in code | Device commands only | **CONFIRMED** — Pause held 25.7 s behind a rejected Next |
| F-02 | A saved group's `off()` pulls its speakers out of unrelated groups | Anyone with overlapping saved groups or an "all off" rule | Confirmed in code | Device commands only | **CONFIRMED** — an already-off group's `off()` detached Kids' Room from Kitchen's group |
| F-03 | Group `on()` with one speaker unreachable drops the play or announcement that follows | Saved groups containing a portable or switched-outlet speaker | Confirmed in code | Unplug one speaker | **CONFIRMED** (simulated unreachable member) — playback discarded, control plays |
| F-04 | After a speaker restarts, its Hubitat state is stale for up to about 52 minutes | Every player after a power blip or firmware update | Confirmed in code (one Sonos assumption) | Unplug one speaker for 30 s | **CONFIRMED** (full path). The speaker's subscriptions were dropped, the websocket was dropped and reopened, and Hubitat stayed stale (Sonos 9, Hubitat 10) for over 6 min with no recovery, 9+ min after the drop. A physical power cycle was not done; it is not needed to show the repair gap |
| F-05 | The in-app updater never updates the three child apps | Anyone who uses "Install update" or auto-install instead of HPM | Confirmed in code | A version gap, or static check | **CONFIRMED**. With a local mock manifest (4 apps) the real Install button ran to completion only after two defects were worked around (N-03, N-04). It then fetched and updated only the parent app; Discovery, Favorites and Playlists were never requested and code 236 did not change |
| F-06 | Crossfade, Shuffle and Repeat child switches never follow the speaker | Anyone who enabled those child devices | Confirmed in code | Enable two preferences | **CONFIRMED** — children never follow, only `refresh()` changes them |
| F-07 | Alarms that use the Sonos chime cannot be toggled or edited | Anyone using alarm switches with a chime alarm | Confirmed in code (alarm XML shape from SoCo) | Alarm switches enabled | **CONFIRMED** — live alarm record has no `ProgramMetaData`; `on()` warns and is ignored |
| F-08 | New alarm switches ignore every command until the parent app's Done is pressed | Anyone who enables alarm switches or adds an alarm later | Confirmed in code | Alarm switches enabled | **CONFIRMED** — manager and switch both unsubscribed until Done |
| F-09 | The Battery Status child device is never populated | Roam and Move owners | Confirmed in code | A portable speaker, or static check | **CONFIRMED** on-device with injected values: a battery child was created and stayed empty; only a manual call to the writer populated it |
| F-10 | `playTrack` on a grouped follower plays on the coordinator only | Anyone who sends a chime or sound to one room while it is grouped | Confirmed in code | Device commands and a short MP3 URL | **CONFIRMED** — `playTrack` sounded on A, `playTrackAndRestore` on B |

One new finding came out of the runs: [N-01](#n-01--no-alarm-feature-can-run-on-this-hub-computed-method-calls-in-sonosalarmsoapbody) (alarm SOAP can never run on this hub) and three more, [N-03](#n-03--the-in-app-update-job-stalls-at-its-first-request-after-the-download) and [N-04](#n-04--the-in-app-updaters-appajaxupdate-request-sends-the-wrong-body-so-the-parent-app-is-never-updated) (the in-app updater cannot complete on this hub) and the unisolated [N-02](#n-02--observation-a-player-lost-its-upnp-renewal-jobs-and-health-check-and-never-recovered).

Order is by likelihood × impact × how reliably the trigger can be produced.
Lower-ranked candidates and things checked and found correct are in the
[appendix](#appendix-a-other-candidates-not-in-the-top-10).

## How to run the tests

### Rules for the tester

> **Note for the 2026-12-18 run.** The owner's instruction for that run overrode
> rules 2 and 4 below (approval before state changes; no code edits, hooks or
> reboots): temporary hub-side code snippets, preference changes and Done presses
> were allowed and used, and each is listed in the finding it served. Rules 1, 3,
> 5, 6 and 7 were followed (C-7 only; no speaker above volume 10 — clip volume 8;
> Sebastian's Room was playing and was left alone; one finding at a time;
> attributes before logs).

1. **Use the owner's C-7 only** (`192.168.1.3`, firmware 2.5.3.146 at audit time).
   Never touch any other hub or installation.
2. **Ask the owner before the first state-changing command** in a session, and
   again before any step marked *owner action* (preference changes, unplugging a
   speaker, pressing Done in an app). Reading state and logs needs no approval.
3. **Volume cap: no speaker above 10.** Read every involved speaker's `volume`
   before any step that starts playback, and lower it first if needed. Do not use
   group-volume commands to raise volume.
4. **Do not edit code, add hooks, reboot the hub or delete devices.** If a finding
   cannot be decided without that, record INCONCLUSIVE and say what is missing.
5. **Never test on a speaker that is in use.** Before each finding read the
   `status` of every speaker involved (and `get_now_playing` on the Sonos
   connector). If one is `playing`, pick a different idle speaker. The devices
   suggested in each finding are examples; bedrooms are often playing at night.
6. **One finding at a time.** Record the starting state, run the steps, capture
   the evidence, run the cleanup, and confirm the end state matches the start.
7. **A missing log line is not proof.** Decide on attribute values first; logs
   are supporting evidence.

### Step 0 — confirm the hub runs the audited code

The C-7 is a development hub. At audit time it held a driver type that is not in
the repository ("Sonos Advanced Household", driver code 1216), so assume its code
may differ from HEAD until checked.

The sources are large (the app and player driver are about 13,000 lines each).
Do not read them whole. For each finding, fetch the file it names
(`hubitat_get_app_code` / `hubitat_get_driver_code` on `hubitat-c7`; app code IDs:
parent 206, Discovery 236; driver code IDs: player 1029, group 1028, alarm
manager 1101) and search for the short code snippet quoted under **Where**. If
the quoted lines are not present on the hub, record
**NOT APPLICABLE — code differs** for that finding and move on. Line numbers in
this document are for the repository at HEAD and will not match the hub exactly;
match on the quoted text.

### Tools

| Purpose | Tool |
|---|---|
| Device attributes, data values, commands | `hubitat-c7`: `get_device`, `get_device_state`, `run_device_command` |
| Logs, scheduled jobs, device details | `hubitat_logs-c7`: `hubitat_get_logs`, `hubitat_get_app_diagnostics`, `hubitat_get_device_details`, `hubitat_get_device_events` |
| Independent truth about the speakers | Sonos connector: `get_households_and_groups_and_players`, `get_now_playing`, `get_player_volume` |

### Devices on the C-7 at audit time

Confirm these with `hubitat_list_device_inventory` (query `Sonos`) before use.

| Device | ID | DNI |
|---|---:|---|
| Arc (soundbar, bonded Sub Mini) | 380 | `48A6B805F0AF` |
| Sebastian's Room | 383 | `542A1B5D6A70` |
| Kitchen | 384 | `542A1B66F5B2` |
| Cora's Room | 392 | `542A1B676EFE` |
| Bedroom | 393 | `542A1B5017F8` |
| Kids' Room (stereo pair) | 415 | `542A1B671954` |
| Group: Sebastian's Room + Cora's Room | 408 | |
| Group: Arc + Kids' Room | 409 | |
| Group: Arc + 2 others | 404 | |
| Group: Arc + Kitchen + Kids' Room | 406 | |
| Parent app "Sonos Advanced Controller" | app 126 | |
| Discovery & Management child app | app 134 | |

A saved group's configured coordinator is its `groupCoordinatorId` data value
(a `RINCON_…` ID). A player's RINCON is its `id` data value.

### Useful commands for setting up a topology

- On a player: `addPlayerToGroup('<player name>')` joins the named player to
  this player's group. `ungroupPlayer()` makes this player standalone.
- On a saved group: `on()` assembles it, `off()` dissolves it.
- Player attributes that show topology: `groupCoordinatorId`, `groupPlayerIds`,
  `isGrouped`, `isGroupCoordinator`.

### Log levels

Each device and the app have a `logLevel` preference (`info` by default). Lines
marked *debug* or *trace* below appear only after the owner raises that level
(*owner action*). Lines marked *warn* or *info* appear at the default level.
Return every level to `info` afterwards.

### Verdict vocabulary

- **CONFIRMED** — the buggy outcome described under Verdict was observed.
- **REFUTED** — the correct outcome was observed with the preconditions met.
- **INCONCLUSIVE** — preconditions could not be met, or the result was mixed.
  Say which.
- **NOT APPLICABLE** — the hub's code differs from HEAD for this finding.

## Platform facts the findings rely on

These were read from the linked pages during the audit.

| Fact | Source |
|---|---|
| `state` is written when the execution ends; `atomicState` commits immediately. Both hold JSON-serializable data only. | [App overview](https://docs2.hubitat.com/en/developer/app/overview), [Driver overview](https://docs2.hubitat.com/en/developer/driver/overview) |
| `@Field static` values are shared by all instances and are lost on hub reboot or code save. | [Best practices](https://docs2.hubitat.com/en/developer/best-practices) |
| An app's `updated()` runs only when the user presses Done. A driver's `updated()` runs only on Save Preferences. `initialize()` runs at hub start only for drivers with capability `Initialize`. | [App overview](https://docs2.hubitat.com/en/developer/app/overview), [Driver overview](https://docs2.hubitat.com/en/developer/driver/overview) |
| `subscribe(device, attribute, handler)` is per device. A device created later has no subscription until the app subscribes to it. | [App object](https://docs2.hubitat.com/en/developer/app/app-object) |
| `runIn` defaults to `overwrite: true`: a second call for the same handler replaces the first. | [Common methods](https://docs2.hubitat.com/en/developer/common-methods-object) |
| A button on an app page calls `appButtonHandler` and then re-renders the page. | [App preferences](https://docs2.hubitat.com/en/developer/app/preferences) |
| Inbound LAN traffic on port 39501 is routed to the device whose DNI matches the sender's IP or MAC. | [Building a LAN driver](https://docs2.hubitat.com/en/developer/driver/building-a-lan-driver) |
| The built-in Generic Component Switch never sets its own `switch`; `on()` only calls `parent.componentOn(device)` and the parent must send the event. | [componentSwitch.groovy](https://raw.githubusercontent.com/hubitat/HubitatPublic/master/examples/drivers/componentSwitch.groovy) |
| A UPnP SOAP fault is HTTP 500 with the error code in the body. AVTransport codes include 701 "Transition not available", 711 "Illegal seek target", 800 "not a coordinator". | [AVTransport service](https://sonos.svrooij.io/services/av-transport) |
| A UPnP renewal carries only the SID. A 412 reply means the SID is unknown or expired. | [UPnP Device Architecture 2.0 §4.1](https://openconnectivity.org/upnp-specs/UPnP-arch-DeviceArchitecture-v2.0-20200417.pdf) |

Not established from documentation during this audit: the 1024-character
attribute limit, whether `runIn` jobs survive a reboot, and the shape of an
`asynchttp` timeout in the callback. No finding depends on them.

---

## F-01 · A rejected Next/Previous blocks Play/Pause/Stop for about 30 seconds

**Confidence:** confirmed in code. **Prior ID:** side effect of the SA-19 fix; related to SA-28.

**User symptom.** After pressing Next (or Previous) where Sonos cannot skip — a
radio stream, TV or line-in input, or the last queue track with repeat off — the
player ignores Pause, Stop and Play for roughly 30 seconds, then applies them.

**Where.** `Drivers/Component/SonosAdvPlayer.groovy`
- `transportCommandSoapCallback`, lines 9735–9744
- `retryUnconfirmedTransportCommand`, lines 9785–9790
- `enqueueTransportCommand`, line 9630; `drainTransportCommandQueue`, line 9657
- `TRANSPORT_DEADLINE_SECONDS = 30`, line 1045

```groovy
Boolean definiteRejection = responseStatus != null && responseStatus >= 400 &&
    responseStatus < 500 && !(responseStatus in [408, 425, 429])
...
active.rejected = definiteRejection
```
```groovy
if(active.command in ['skipToNextTrack', 'skipToPreviousTrack'] && active.rejected != true) {
  logDebug("Not resending ${active.command} (${commandId}): no definite rejection; waiting for track confirmation")
  return
}
```

**Mechanism.**
1. `nextTrack()` queues `skipToNextTrack`. One second later it becomes the single
   active transport command and a 30 s deadline is armed.
2. Sonos rejects `Next` with a UPnP fault, which is HTTP **500**. The driver only
   treats 4xx as a definite rejection, so `active.rejected` stays false.
3. The retry routine returns at "Not resending…" without finishing the command.
   The 4 s watchdog cannot confirm a skip that never happened, so it lands in the
   same place.
4. Later `pause()`, `stop()` and `play()` calls are only queued, because the
   queue drains only when there is no active command.
5. The 30 s deadline finally clears the skip, and the queued command is sent.

The driver already reads the fault code (`upnpSoapErrorCode`) and uses it for
Stop on TV input (line 9715), but not for skips.

**Why this is wrong.** A 500 carrying fault 701, 711 or 800 is a definite "no".
Home Assistant's Sonos integration lists 701, 711 and 712 as errors to ignore for
play, pause, stop, next and previous and returns at once
([media_player.py](https://raw.githubusercontent.com/home-assistant/core/dev/homeassistant/components/sonos/media_player.py)).

**Test.**

*Preconditions*
- One ungrouped player (suggest Sebastian's Room, 383), volume ≤ 10.
- It is playing a radio station favorite. Find one with `getFavorites()` and the
  Favorites app, then `loadFavorite('<id>')`. Alternative: Arc (380) on TV input.
- Optional, *owner action*: player `logLevel` = `debug`.

*Steps*
1. Read `status`. It must be `playing`.
2. Run `nextTrack()`. Note the time as T0.
3. Within 5 s run `pause()`.
4. Read `status` at T0+8 s, T0+20 s and T0+40 s.
5. Control run: load a multi-track playlist, start it mid-queue, and repeat
   steps 2–4.

*Evidence in the player's log*
- warn: `Transport command skipToNextTrack (<id>) failed: UPnP Next failed (HTTP 500): …`
- debug: `Not resending skipToNextTrack (<id>): no definite rejection; waiting for track confirmation`
- debug: `Queued transport command pause (<id>); pending=1`
- warn at about T0+31 s: `Transport command skipToNextTrack (<id>) failed: deadline reached; …`
- debug right after: `Sending UPnP transport command pause as Pause, attempt 1 (<id>)`

*Verdict*
- CONFIRMED: `status` is still `playing` at T0+8 s and T0+20 s and becomes
  `paused` at about T0+31–35 s, and the control run pauses within about 5 s.
- REFUTED: the radio run pauses within about 8 s.
- INCONCLUSIVE: the first warn line shows a status other than 500, or the
  speaker actually skipped. Record the status and what happened.

*Cleanup.* `stop()` on the player. Restore `logLevel`.

**On-device result (C-7, 2026-12-18): CONFIRMED.** Kitchen (384, ungrouped,
volume 5, player `logLevel` already `debug`) playing Radio Swiss Jazz favorite
(`x-sonosapi-stream:tunein…`). Hub local time (EST):

| Time | Event |
|---|---|
| 07:46:52.383 | `nextTrack()` queued (`pending=1`) |
| 07:46:52.484 | `pause()` queued (`pending=2`), 0.1 s later |
| 07:46:53.796 | `Sending UPnP transport command skipToNextTrack as Next` |
| 07:46:54.053 | WARN `UPnP Next failed (HTTP 500): Internal Server Error` |
| 07:46:54.061, 07:46:59.349 | DEBUG `Not resending skipToNextTrack …: no definite rejection; waiting for track confirmation` (twice) |
| 07:47:16.922 | `skipToNextTrack … confirmed by playback status PLAYBACK_STATE_PLAYING` (the clearing path was the status watchdog, not the 30 s deadline) |
| 07:47:18.195 | `Sending UPnP transport command pause` finally goes out |
| 07:47:18.678 | `pause … confirmed by playback status PLAYBACK_STATE_IDLE` |

The Pause waited about **25.7 s** behind a skip that Sonos had rejected in 0.3 s.
The mechanism matches the audit exactly (500 is not treated as a definite
rejection, so the skip stays active). The hold ended at about 23 s rather than the
30 s deadline because a later status event cleared it; the user-visible effect is
the same. A plain `play` on the same player at 07:46:19 was queued and sent in
1.5 s, which shows the delay is specific to the stuck skip. A separate
multi-track control run was not performed. Cleanup: `stop()` sent; volume left at 5
(was 10).

**Spec coverage.** The hold is asserted, not prevented: `SonosAdvPlayerSpec`
"an unconfirmed skip is not resent after an ambiguous HTTP error but retries a
definite rejection" (line 7449).

---

## F-02 · A saved group's `off()` pulls its speakers out of unrelated groups

**Confidence:** confirmed in code. Whether an unconditional detach is intended
for the explicit `ungroupPlayers()` command is a product decision; for `off()` it
contradicts the code's own comment.

**User symptom.** Turning off a saved-group device that is already off — from an
"everything off" rule, a dashboard, or overlapping saved groups — makes one or
more of its speakers drop out of a different group that is playing.

**Where.** `Apps/SonosAdvancedApp.groovy`, `executeGroupCommandRequest`,
lines 7774–7818; `resolveGroupCommandCoordinator`, lines 11434–11441.
`Drivers/Component/SonosAdvPlayer.groovy`, `modifyGroupMembersWithTopologyRetry`,
lines 11090–11098.

```groovy
// Removal commands claim other groups' players only while their own group is on.
Boolean claimsPlayers = getGroupOperationChildValue(groupDevice, 'switch') == 'on'
cancelPendingGroupAssemblies(groupDni, claimsPlayers ? playerIds : [], ...)
...
case 'off': case 'removePlayersFromCoordinator': case 'ungroupPlayers':
  if(command == 'off' && args.stopCoordinatorOnOff == true && configuredCoordinator &&
      presetHasLiveCoordinator(groupDni, coordinatorId, playerIds)) { configuredCoordinator.stop() }
  if(coordinator && followerIds) {
    coordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], followerIds]]))
  }
```

**Mechanism.**
1. `followerIds` is every configured player except the resolved coordinator.
2. The stop is gated on the preset being live, and assembly cancellation is gated
   on `switch == 'on'`. The detach has no gate.
3. The driver sends `BecomeCoordinatorOfStandaloneGroup` to each listed speaker.
   That removes the speaker from whatever group it is in, not just this preset.

**Why this is wrong.** `BecomeCoordinatorOfStandaloneGroup` makes the target
leave its current group
([AVTransport service](https://sonos.svrooij.io/services/av-transport); SoCo
`unjoin` in [core.py](https://raw.githubusercontent.com/SoCo/SoCo/master/soco/core.py)).
The device's own `switch = off` says the preset is not in effect.

**Test.**

*Preconditions*
- Saved group G = "Sebastian's Room + Cora's Room" (408). Read its
  `groupCoordinatorId` data value to learn which room is the coordinator; call
  that room A and the other B.
- A third speaker C that is not in G (suggest Kitchen, 384).
- All three at volume ≤ 10.

*Steps*
1. Make A standalone: `ungroupPlayer()` on A.
2. Join B to C: `addPlayerToGroup('<B name>')` on C. Start something quiet on C.
3. Confirm: G `switch` = `off`; B `groupCoordinatorId` = C's RINCON;
   C `groupPlayerIds` contains B. Cross-check with the Sonos connector.
4. Run `off()` on G. Wait 5 s.
5. Read B `groupCoordinatorId` and `isGrouped`, and C `groupPlayerIds`.

*Evidence*
- App log, debug: `Processing group command off for <G DNI>`
- Log of the player the app called, debug:
  `Detaching <B RINCON> into a standalone Sonos group through AVTransport` and
  `UPnP group operation detachMember was accepted for <B RINCON>`

*Verdict*
- CONFIRMED: after step 4, B `groupCoordinatorId` is B's own RINCON, B
  `isGrouped` = `off`, and C `groupPlayerIds` no longer lists B.
- REFUTED: B is still in C's group.
- INCONCLUSIVE: step 3 could not be established.

*Cleanup.* `stop()` on C; `ungroupPlayer()` on B; restore the original topology.

**On-device result (C-7, 2026-12-18): CONFIRMED.** Sebastian's Room was playing
(nature sounds), so the suggested group 408 was not used. Substitute topology:
G = group 409 "Arc + Kids' Room" (`groupCoordinatorId` = Arc, `playerIds` = Kids'
Room, so A = Arc, B = Kids' Room); C = Kitchen (384).

1. Starting state: G `switch` = `off` (Kids' Room was coordinating, so the preset
   did not match). Arc + Kids' Room were grouped and paused.
2. `addPlayerToGroup("Kids' Room")` on Kitchen. Sonos connector: group
   `…:2727180067` contains Kids' Room + Kitchen (idle). G `switch` still `off`.
3. `off()` on G at 07:48:3x (hub EST), 6 s wait.
4. Sonos connector: Kids' Room is a standalone group
   (`RINCON_542A1B67195401400:2206843152`); Kitchen is alone again.
5. Arc's player log (debug), 07:48:40.443 and 07:48:41.015:
   `Detaching RINCON_542A1B67195401400 into a standalone Sonos group through AVTransport`
   then `UPnP group operation detachMember was accepted for RINCON_542A1B67195401400`.

A group device that was already `off` still removed one of its members from an
unrelated group. Cleanup: `addPlayerToGroup("Kids' Room")` on Arc to restore the
original Arc + Kids' Room grouping; Kitchen volume restored to 10. Side
observation: while the topology was changing, the Sonos connector briefly showed
Arc as `PLAYING` standalone; it was `PAUSED` again 15 s later.

**Spec coverage.** None for the detach. `SonosAdvancedAppSpec` "off only stops
the configured coordinator when the preset is active" (line 6671) asserts only
the stop.

---

## F-03 · Group `on()` with one speaker unreachable drops the play or announcement that follows

**Confidence:** confirmed in code. Discarding playback after a *failed* assembly
is deliberate and spec-asserted; the defect is that a partial roster (every
reachable speaker joined) is treated the same way.

**User symptom.** A rule that turns on a saved group and then speaks or plays
produces silence when one member is asleep, unplugged or on a switched outlet.
The other speakers do group, the group device stays `off`, and nothing is heard.

**Where.** `Apps/SonosAdvancedApp.groovy`
- `groupAssemblyConfirmed`, lines 8224–8232
- `awaitGroupAssemblyConfirmation`, lines 8234–8237
  (`GROUP_ASSEMBLY_CHECK_MS = 8000`, line 573)
- `updatePendingGroupAssembly`, lines 8340–8344
- `finishPendingGroupAssembly`, lines 8280–8295

```groovy
return isSonosCoordinator(coordinator) && ... &&
    members.containsAll(expectedPlayerIds) &&
    (mode == GROUPING_MODE_ADDITIVE || members.size() == expectedPlayerIds.size())
```
```groovy
logWarn("Group assembly for ${groupDni} was not confirmed; discarding deferred playback")
finishPendingGroupAssembly(groupDni, assembly, false)
```

**Mechanism.**
1. `on()` asks the coordinator to form the group. Reachable members join.
2. Confirmation needs the coordinator's `groupPlayerIds` to contain the full
   roster within one 8 s window. With a member missing it never does.
3. At 8 s the app warns and discards every playback command and queued
   announcement that arrived for that group while it waited.
4. The group `switch` stays `off` because it also needs an exact roster match.

The expected roster comes straight from the group's stored member list
(`getDeviceDataExactTarget`, lines 8167–8174); nothing removes a member that is
offline. Deferred transport commands (`play`, `playTrack`, `playHighPriorityTrack`
and others listed in `isPlaybackCommandThatWaitsForTopology`, line 7996) are
deleted, and queued speech is cleared by `queue.pending = []`.

**Why this is wrong.** Peer projects treat a vanished speaker as absent rather
than as a failed group, and wait longer for confirmation: Home Assistant waits
30 s for regrouping
([speaker.py](https://raw.githubusercontent.com/home-assistant/core/dev/homeassistant/components/sonos/speaker.py)).

**Test.**

*Preconditions*
- Saved group G with at least three members (suggest 406, Arc + Kitchen +
  Kids' Room). All members standalone, volume ≤ 10.
- *Owner action:* unplug one non-coordinator member (call it C) and wait
  2 minutes.

*Steps*
1. Run `on()` on G. Note T0.
2. Within 5 s run `playTrack('<url>', 8)` on G, using a short MP3 or WAV URL
   (see F-10 for where to get one). Do **not** use `speak`: speech adds the TTS
   volume boost and would exceed the volume cap.
3. Wait 15 s. Read G `switch` and `currentlyJoinedPlayers`, and the
   coordinator's `groupPlayerIds`.
4. Control: *owner action* plug C back in, wait until the Sonos connector lists
   it, run `off()` on G, then repeat steps 1–3.

*Evidence*
- App log, warn, about T0+8 s:
  `Group assembly for <G DNI> was not confirmed; discarding deferred playback`
- Coordinator player log, warn, one of:
  `UPnP group operation addMember failed for <C RINCON> (HTTP …)` or
  `Cannot add <C RINCON> to <coordinator RINCON>: its UPnP location is not in the topology cache`

*Verdict*
- CONFIRMED: in the test run the reachable members are grouped, the track is
  not heard, the app warn line appears and G `switch` stays `off`; in the
  control run the track plays and `switch` = `on`.
- REFUTED: the track plays on the reachable members in the test run.
- INCONCLUSIVE: the control run also fails. Record the app warn lines.

*Cleanup.* `off()` on G. Confirm all speakers are standalone.

**On-device result (C-7, 2026-12-18): CONFIRMED (with a simulated unreachable
member instead of an unplugged speaker).** No speaker was unplugged. A member that
is absent from Sonos's topology is what the code sees for an unplugged speaker
(the audit's own evidence line is `…its UPnP location is not in the topology
cache`), so the condition was created in software:

- A temporary `tmpSetData(key, value)` command was added to the group driver on
  the hub (code 1028, not in the repository). With it, the stored roster of group
  404 "Arc + 2 others" was changed (original data saved first) to coordinator
  Cora's Room, members Bedroom + Kitchen + `RINCON_00000000DEAD01400` (does not
  exist). All three real speakers were idle at volume ≤ 10.
- `playHighPriorityTrack` was used instead of `playTrack` because the group
  device only exposes the former (both are in the deferred-playback list);
  clip volume 8, file served from a temporary web server on the dev Mac so
  fetches are visible.

*Test run* — `on()` at 08:01:36.9 (hub EST), `playHighPriorityTrack(url, 8)` 0.2 s later:

| Time | Event |
|---|---|
| 08:01:37.344 | `on() exact target … required=[…676EFE…, …DEAD…, …5017F8…, …66F5B2…]` |
| 08:01:39.179–.206 | `Waiting for topology change to complete before processing group command playHighPriorityTrack` / `Deferring group command … queueDepth=1` |
| 08:01:37–44 (4 lines) | Coordinator (Cora's Room, 392) WARN `Cannot add RINCON_00000000DEAD01400 to RINCON_542A1B676EFE01400: its UPnP location is not in the topology cache` |
| 08:01:46.605 | App WARN `Group assembly for 126-SonosGroupDevice-Arc + 2 others was not confirmed; discarding deferred playback` (9.7 s after `on()`) |
| after | Sonos connector: Cora's Room, Bedroom and Kitchen **are grouped** (reachable members joined); group `switch` = `off` (unchanged since 12-13); `currentlyJoinedPlayers` = "Cora's Room, Bedroom, Kitchen". The dev-Mac web server log shows **no fetch** of the clip and the app logged no audioClip POST, so nothing played. |

*Control run* — the fake member removed (roster Bedroom + Kitchen), `off()`,
10 s, `on()` + `playHighPriorityTrack` at 08:02:2x:

- App INFO 08:02:35.717: `Sent 3 audioClip POST(s) … [Bedroom:HIGH:group-track, Kitchen:HIGH:group-track, Cora:HIGH:group-track]`.
- Web server log: the clip was fetched by all three speakers (192.168.1.31, .33, .32) at 08:02:31–32.
- Sonos websocket `audioClipStatus` ACTIVE then DONE for all three players
  (08:02:36.7–37.5) — Sonos's own confirmation that the sound played.
- Group `switch` = `on`.

*Caveat.* A real unplugged speaker also differs in that its UPnP endpoint is
stale rather than unknown; the app path that decides "not confirmed" is the same
(roster never matches). Optional owner follow-up if wanted: repeat the *Steps*
above with a real unplugged speaker, no code changes needed.

Cleanup: `off()`; group 404's data restored to its original values
(`groupCoordinatorId` = Arc, `playerIds` = Kids' Room, Kitchen) and read back; the
group driver restored to HEAD (hub copy compared byte for byte); all test
speakers standalone again.

**Spec coverage.** None for a missing member. `SonosAdvancedAppSpec` "an
unconfirmed forced group discards waiting playback" (line 1872) asserts the
discard itself.

---

## F-04 · After a speaker restarts, its Hubitat state is stale for up to about 52 minutes

**Confidence:** confirmed in code. One assumption: Sonos drops event
subscriptions when it restarts (Home Assistant treats this as fact).
**Prior ID:** residual of SA-02.

**User symptom.** After a power blip or a Sonos firmware update, that player's
`status`, `volume`, `mute` and track attributes ignore changes made outside
Hubitat (Sonos app, speaker buttons, alarms) for up to about 52 minutes. A
speaker that was playing keeps showing `playing`. Rules that trigger on those
attributes do not fire.

**Where.** `Drivers/Component/SonosAdvPlayer.groovy`
- `recoverableUpnpSidKeys`, lines 7940–7954
- `webSocketStatus` open branch, lines 9272–9277
- `repairMissingUpnpSubscriptions`, lines 7970–7979
- 412 handling, lines 7573–7584

```groovy
if(recovery.get(sidKey) == Boolean.TRUE || (hasSid(sidKey) && !subValid(sidKey))) {
  needed.add(sidKey)
}
```

**Mechanism.**
1. The speaker restarts and forgets its subscriptions. The driver still holds
   SIDs whose local lease has not expired, so nothing is marked for recovery.
2. The WebSocket reconnects within a minute or two. On open the driver repairs
   only subscriptions that are flagged or locally expired, so it does nothing.
   The 300 s health check reaches the same conclusion.
3. Nothing reads the speaker's boot sequence (`bootSeq` is parsed at line 6055
   and never used).
4. Recovery waits for the scheduled renewal at about 85% of the 3600 s lease.
   That renewal gets HTTP 412, and 60 s later a fresh SUBSCRIBE restores state.

Topology heals sooner through the app's owner probe. AVTransport,
RenderingControl and GroupRenderingControl have no equivalent.

**Why this is wrong.** UPnP says subscribers must assume their subscriptions are
cancelled when a device's boot ID increases
([UPnP DA 2.0 §4.1.1](https://openconnectivity.org/upnp-specs/UPnP-arch-DeviceArchitecture-v2.0-20200417.pdf)).
Home Assistant watches `X-RINCON-BOOTSEQ` and resubscribes everything on a
reboot
([\_\_init\_\_.py](https://raw.githubusercontent.com/home-assistant/core/dev/homeassistant/components/sonos/__init__.py),
[speaker.py](https://raw.githubusercontent.com/home-assistant/core/dev/homeassistant/components/sonos/speaker.py)).

**Test.**

*Preconditions*
- One player (suggest Kitchen, 384), ungrouped, volume ≤ 10.
- Read its data values `avTransport` (the SID) and `avTransport-expires`. Start
  only when more than 25 minutes of lease remain.
- Optional, *owner action*: player `logLevel` = `debug`.

*Steps*
1. Record `status`, `volume` and the `avTransport` SID.
2. *Owner action:* unplug the speaker for 30 s, plug it back in, wait 2 minutes.
3. Confirm with the Sonos connector that the speaker is back.
4. Change its volume by 1–2 points with the Sonos connector
   (`set_player_volume`, staying ≤ 10). Note T1.
5. Read the Hubitat `volume` attribute at T1+30 s and T1+5 min, and the
   `avTransport` SID each time.
6. Keep reading every 10 minutes until the attribute catches up. Note T2.

*Evidence in the player's log*
- No info line `Recovering N UPnP subscription(s): …` between step 2 and T2.
- debug at T2: `UPnP renewal rejected with 412 guid=… sidKey=… hadSid=true; scheduling fresh subscribe after 60s`

*Verdict*
- CONFIRMED: Hubitat `volume` still shows the old value at T1+5 min while the
  Sonos connector shows the new one, the SID is unchanged, and the attribute
  catches up only after a 412 line (or, without debug, only after the SID
  changes many minutes later).
- REFUTED: the attribute follows within about 2 minutes and the SID changed
  soon after the speaker returned.
- INCONCLUSIVE: the test was started too close to the renewal. Repeat with more
  lease remaining.

*Cleanup.* Restore the original volume. Restore `logLevel`.

**On-device result (C-7, 2026-12-18): CONFIRMED, both the stale-subscription
window (simulated restart) and the websocket-reconnect path (second table below).**
Nothing was unplugged. The condition a restart creates (the speaker forgets its
event subscriptions while the driver still holds valid-looking SIDs) was created
by sending UPnP `UNSUBSCRIBE` directly to the speaker for each of its three SIDs.
A follow-up `UNSUBSCRIBE` on a SID returned `412 Precondition Failed`, i.e. the
speaker no longer knew it. Player: Cora's Room (392, 192.168.1.32, idle, volume
10); its lease ran to 08:28:14 with renewals scheduled for 08:17:12–14 (the lease
was shorter than the 25 minutes the doc asks for, so the stale window below is
bounded at about 8.5 minutes instead of about 52; the mechanism is unchanged).

| Time (EST) | Observation |
|---|---|
| ~08:08 | `UNSUBSCRIBE` for `renderingControl` (`…sub0000000500`), `groupRenderingControl` (`…501`), `avTransport` (`…502`) sent to the speaker. Hubitat `subscriptionState` still lists all three SIDs. |
| 08:09:40 (T1) | `set_player_volume` 9 via the Sonos connector (Sonos then reports 9). |
| 08:10:00 (T1+20 s) | Hubitat `volume` = **10** (last event 08:08:33 earlier in the day). Control: Bedroom (healthy) set 7 → 6 at 08:10:07 was in Hubitat at 08:10:08, within about 2 s. |
| 08:15:00 (T1+5 min) | Hubitat `volume` still **10**; SIDs unchanged (`…0500/0501/0502`). No `Recovering N UPnP subscription(s)` info line. |
| 08:17:12.5 / :13.4 / :14.6 | Scheduled renewals each get `UPnP renewal rejected with 412 … hadSid=true; scheduling fresh subscribe after 60s` for `renderingControl`, `groupRenderingControl`, `avTransport`. |
| 08:18:12–14 (T2) | Fresh subscribes (`…0506/0507/0508`, lease to 09:18); Hubitat `volume` becomes **9** at 13:18:13 UTC. |

So the attribute was stale for **8 min 33 s** after the speaker's subscriptions
were gone, and caught up only because the renewal got a 412, exactly the path the
audit describes. Nothing repaired it on its own (no recovery log, the WebSocket
stayed open, the 300 s health check did not act). With a full-length lease the
window is the audit's ~52 minutes.

**Socket-reconnect half, run with temporary code (09:08-09:27). CONFIRMED.**
Two hub-only driver commands were added and later removed: `tmpForgetSids`
(asks the speaker to drop the driver's three held UPnP subscriptions through the
driver's own `unsubscribeOrphanedSid`) and `tmpWsDrop` (calls
`interfaces.webSocket.close()` without the expected-close flag, which looks like
an unplanned drop). Two earlier attempts today were invalid and are not used:
raw `curl UNSUBSCRIBE` calls came back `412`, and re-saving the driver right
before a run makes the player skip its reconnect (`playerSetUpThisLoad()` is
false) and the app's startup sequence re-initialises it. This run waited for a
full startup first (websocket `open`, three SIDs held).

| Time (EST) | Observation |
|---|---|
| 09:18:07 | `tmpForgetSids`: three `UNSUBSCRIBE` calls, each `status=200`, so the speaker really dropped them. `subscriptionState` became `{}`. |
| 09:18-09:19:30 | Baseline, socket still open: nothing resubscribes in 80 s. |
| 09:19:36 | `tmpWsDrop`: `open -> closing`, `WebSocket connection failed. Retry 1 in 30 seconds...`. |
| 09:20:07 | Socket reopened (`connecting -> open`, `audioClip` subscribed). `subscriptionState` still `{}` 38 s later. No `Recovering N UPnP subscription(s)` line. |
| 09:20:55 | `set_player_volume` 9 through Sonos (Sonos reports 9). |
| 09:21:14 | Hubitat `volume` = **10**. |
| 09:27:15 | Still `{}`, Hubitat `volume` still **10**; only the pending `resubscribeTo*` jobs (renewals at 85 % of the 1 h lease) and `websocketHealthCheck` exist. No recovery log in the whole window. |

So after a socket reconnect, a player whose speaker has forgotten its
subscriptions stays blind to speaker-side changes until a scheduled renewal gets a
`412`; here the lease was 1 h, so the window is up to about 50 minutes, as the
audit says. This is the code path `webSocketStatus` open -> `recoverableUpnpSidKeys()`
(empty while no recovery flag is set and no held SID has expired). It also shows
the driver treats its own `sidRemoved` state as "nothing to repair". A physical
unplug was not performed: the observable difference (speaker forgets
subscriptions, socket reconnects) was reproduced directly, so no human step is
needed.

Cleanup: Cora's Room volume set back to 10 through the connector and the player
driver restored to HEAD (byte-identical to the repository); the restore re-ran
the app's startup sequence, which re-subscribed everything.

**Related, same area, lower rank.** After an outage of hours, a returning speaker
waits for the next WebSocket retry, which backs off to as long as 60 minutes
(`WS_BACKOFF_INTERVALS_SECONDS`, `scheduleWebSocketReconnect` lines 9321–9350);
UPnP repair is gated on that socket.

**Spec coverage.** None for a socket reopening while leases look valid.
`SonosAdvPlayerSpec` "exhausted UPnP retries recover automatically on websocket
open and health check" (line 8264) covers only the flagged path.

---

## F-05 · The in-app updater never updates the three child apps

**Confidence:** confirmed in code.

**User symptom.** After "Install update" (or a scheduled auto-install) the parent
app and all drivers are on the new version, but Discovery & Management,
Favorites and Playlists stay on the old code. The app reports the update as
complete. Any release that changes a parent/child contract then misbehaves on
those hubs.

**Where.** `Apps/SonosAdvancedApp.groovy`
- `installUpdate`, line 12666
- `maintenanceHttpCallback`, `appList` stage, lines 12735–12741
- `maintenanceStartDrivers`, lines 12829–12834
- `/app/ajax/update` appears once in the file (line 12774)

```groovy
Map apps = job.manifest.apps instanceof Collection ? (Map)job.manifest.apps.find { it instanceof Map } : null
```

**Mechanism.** The manifest lists four apps. `.find` takes only the first (the
parent). No stage downloads or saves the other three; the flow goes from the
parent's save straight to the drivers. The post-update version check looks only
at drivers, so the mismatch is never reported.

**Why this is wrong.** `AGENTS.md` ("App/Driver Version Sync") assumes all files
are always on the same version. Hubitat Package Manager updates every entry of
`manifest.apps`
([Package_Manager.groovy](https://raw.githubusercontent.com/HubitatCommunity/hubitatpackagemanager/main/apps/Package_Manager.groovy)).

**Related, same code, hypothesis.** The `appList` request in the install path
(line 12722) omits `headers: hubSessionHeaders()`, unlike every other request.
With Hub Security enabled this likely fails the parent-app stage while the
drivers still update.

**Test.** A full run needs the hub to be one release behind the published
manifest. Do not downgrade the hub to create that. Use the static check now and
the live check at the next release.

*Static check (no state change)*
1. Read the deployed parent app source and find `void installUpdate()`.
2. Confirm it selects one app with `.find { it instanceof Map }`.
3. Search the source for `/app/ajax/update`. Count the occurrences.
4. Read `PackageManifests/SonosAdvancedController/packageManifest.json` and
   count the entries under `apps`.

*Live check (only when an update is offered; owner action)*
1. Before: record the first 60 lines of each of the four app sources (they
   contain `version:`).
2. The owner clicks "Install update" in the parent app and waits for the page
   to refresh.
3. After: read the same four sources again.

*Evidence in the app log*
- info: `Starting asynchronous update to version <new>...`
- no error `Maintenance completed with errors: …`

*Verdict*
- CONFIRMED (static): one `/app/ajax/update` call, one app selected, four apps
  in the manifest.
- CONFIRMED (live): the parent shows the new `version:` and the three child
  apps still show the old one.
- REFUTED: all four apps show the new version after the live check.

**On-device result (C-7, 2026-12-18): CONFIRMED live.** The deployed parent app (code 206,
`version: '0.20.6'`) was fetched from the hub and is byte-identical to HEAD.

- `Map apps = job.manifest.apps instanceof Collection ? (Map)job.manifest.apps.find { it instanceof Map } : null`
  is present at line 12666 — one app selected.
- `/app/ajax/update` occurs exactly **1** time in the file.
- `PackageManifests/SonosAdvancedController/packageManifest.json` lists **4**
  apps (parent, Discovery & Management, Favorites, Playlists) and 11 drivers.
- Also confirmed for the related hypothesis: the install-path `appList` request
  at line 12722 (`path:'/hub2/userAppTypes'` after `downloadApp`) has no
  `headers:hubSessionHeaders()`, while the version-check requests at lines 12169
  and 12199 and the other install-path requests do. Whether it fails on this hub
  depends on Hub Security, which was not toggled.

**Live run with temporary code (08:34-08:58). CONFIRMED.** No newer release
exists, so a temporary hook in `checkCodeRevision()` (hub-only, reverted) injected
`state.latestManifest` = version 99.0.0 with the real four app entries (parent,
Discovery & Management, Favorites, Playlists, `drivers: []`) pointing at a local
web server that served byte-identical copies of the HEAD sources. The real
*Install update* button on the app page was then clicked. Reaching the end took
workarounds for two unrelated updater defects, N-03 and N-04 below (a `runInMillis`
hop before each maintenance request, and a hand-built form body for the
`/app/ajax/update` POST). With both in place:

- `08:57:56  GET /SonosAdvancedApp.groovy` is the only request the web server saw.
  The Discovery, Favorites and Playlists URLs were never requested.
- The job finished (`updateJustCompleted`, `updateAvailable` false) and parent
  code 206 went from the patched version to a new version with the HEAD source.
- Discovery code 236 stayed at version 80, byte-identical to HEAD, and the
  Favorites and Playlists apps were never touched.

The finding stands as written: the updater processes one app of four.

**Spec coverage.** None. No test references `installUpdate` or
`maintenanceHttpCallback`.

---

## F-06 · Crossfade, Shuffle and Repeat child switches never follow the speaker

**Confidence:** confirmed in code. Regression from commit `61c6c642` (first
shipped in 0.19.0).

**User symptom.** The optional child switches "Sonos Crossfade Control",
"Shuffle Control", "Repeat One Control" and "Repeat All Control" keep whatever
`switch` value they last had. Dashboards show the wrong state, and a tile that
toggles based on that state keeps sending the same command.

**Where.** `Drivers/Component/SonosAdvPlayer.groovy`
- `setPlayMode` (lines 8757–8782) and `setCrossfadeMode` (lines 8789–8794) are
  the only code that updates these children on a change. Neither has a caller.
- `syncRcControlChildren` (lines 5084–5089) updates only Mute, Night Mode and
  Speech Enhancement.
- `componentRefresh` (lines 5049–5077) is the only remaining writer.

`Apps/SonosAdvancedApp.groovy`, lines 10344–10359:
```groovy
if(name in ['mute', 'nightMode', 'speechEnhancement']) { controlValues[name] = event.value }
```

**Mechanism.** The children are Hubitat's Generic Component Switch, which never
sets its own state. The speaker's play-mode event reaches the app, which
publishes `currentShuffleMode`, `currentRepeatOneMode`, `currentRepeatAllMode`
and `currentCrossfadeMode` on the player only. Nothing forwards them to the
children.

**Test.**

*Preconditions*
- One ungrouped player with a queue loaded (play modes are rejected for some
  sources). Volume ≤ 10.
- *Owner action:* on that player set `createCrossfadeChildDevice` and
  `createShuffleChildDevice` to true and Save Preferences. Find the two new
  children with `hubitat_list_device_inventory` (query `Control`).

*Steps*
1. Read the player's `currentCrossfadeMode` and `currentShuffleMode`, and each
   child's `switch`.
2. On the player run `enableCrossfade()` then `shuffleOn()`. Wait 5 s.
3. Read the same four values.
4. Run `refresh()` on each child. Read the children's `switch`.
5. On the player run `disableCrossfade()` then `shuffleOff()`. Wait 5 s. Read
   the four values again.

*Verdict*
- CONFIRMED: after step 2 the player attributes are `on` but the children did
  not change; after step 4 the children are `on`; after step 5 the player
  attributes are `off` and the children are still `on`.
- REFUTED: the children change within a few seconds at steps 2 and 5 without a
  refresh.
- INCONCLUSIVE: the player attributes did not change at step 2. The player log
  (debug) will show `Sonos rejected a play mode for the current source (UPnP 712 play mode not supported)`.
  Load a normal queue and retry.

*Cleanup.* Restore the original play modes. *Owner action:* turn the two
preferences off again if they were off before.

**On-device result (C-7, 2026-12-18): CONFIRMED.** Player: Kitchen (384),
ungrouped, volume 5, loaded the "Peepers On Crane Pond" favorite (a real queue)
and stopped it. The preferences `createCrossfadeChildDevice` and
`createShuffleChildDevice` were turned on through the hub's device page and
saved; the hub created child 420 "Sonos Crossfade Control - Kitchen" and child
421 "Sonos Shuffle Control - Kitchen" (Generic Component Switch).

| Step | Player `currentCrossfadeMode` / `currentShuffleMode` | Child 420 / 421 `switch` |
|---|---|---|
| 1. Starting state (after loading the queue) | `on` / `off` | `off` / `off` |
| 2. `shuffleOn()` + `enableCrossfade()`, 6 s | `on` / **`on`** (shuffle changed at 12:51:44) | `off` / `off` (unchanged) |
| 4. `refresh()` on each child | `on` / `on` | **`on` / `on`** (updated 12:51:58) |
| 5. `shuffleOff()` + `disableCrossfade()`, 6 s | **`off` / `off`** (12:52:02–03) | `on` / `on` (still, last update 12:51:58) |

Row 1 is already a mismatch: the player reported crossfade `on` while the child
said `off`, with no command sent to the child. The children only change when
their own `refresh()` is called, exactly as described. No human involvement was
needed. Cleanup: both preferences turned back off and saved (settings read back
`false`; the children were deleted by the driver); play modes ended `off`/`off`;
Kitchen volume restored to 10.

**Spec coverage.** None for these four children. The mute child and
`syncRcControlChildren` are covered.

---

## F-07 · Alarms that use the Sonos chime cannot be toggled or edited

**Confidence:** confirmed in code. The empty-attribute shape of a chime alarm
comes from SoCo's test fixture, not from a live capture.

**User symptom.** For an alarm whose sound is "Sonos Chime", `on`, `off` and
every setter on its alarm switch do nothing. Only a warning is logged.

**Where.** `Apps/SonosAdvancedApp.groovy`
- `parseSonosAlarmList`, lines 3920–3924
- `updateSonosAlarm`, lines 4148–4156

```groovy
String value = xmlAttribute(node, key)
if(value) { attrs[key] = value }
```
```groovy
if(updateFields.any { String key -> bodyValues[key] == null }) {
  logWarn("Cannot update Sonos alarm ${alarm.ID}: required alarm settings are missing from the cached record")
  return
}
```

**Mechanism.**
1. `ListAlarms` returns `ProgramMetaData=""` for the chime
   (`ProgramURI="x-rincon-buzzer:0"`).
2. Groovy treats the empty string as false, so the key is dropped from the
   cached record.
3. `UpdateAlarm` needs every field, so the completeness check rejects the
   update. An empty string is a valid value here: the driver's own `createAlarm`
   sends `ProgramMetaData: ''`.

**Why this is wrong.** SoCo's alarm fixture shows
`ProgramURI="x-rincon-buzzer:0" ProgramMetaData=""`
([test_alarms.py](https://raw.githubusercontent.com/SoCo/SoCo/master/tests/test_alarms.py)),
and `UpdateAlarm` requires all parameters
([AlarmClock service](https://sonos.svrooij.io/services/alarm-clock)).

**Test.** Run F-08 first; the two share one test alarm.

*Preconditions*
- Alarm switches enabled in the app (*owner action* if not).
- An alarm that uses the Sonos Chime, in a room that has a Hubitat player. The
  F-08 test creates one.
- The parent app's Done has been pressed since the switch was created
  (otherwise F-08 masks this).

*Steps*
1. Read the alarm child's `switch` and its `alarmData` data value.
2. Run `on()` if it is `off`, otherwise `off()`. Wait 5 s.
3. Read `switch` again.

*Evidence*
- App log, warn:
  `Cannot update Sonos alarm <ID>: required alarm settings are missing from the cached record`
- The `alarmData` JSON has no `ProgramMetaData` key.

*Verdict*
- CONFIRMED: the warn line appears and `switch` does not change.
- REFUTED: `switch` flips and no warning is logged.
- INCONCLUSIVE: the app logs nothing at all. That is F-08; press Done in the
  parent app and repeat.

*Cleanup.* See F-08.

**On-device result (C-7, 2026-12-18): CONFIRMED** — with a prerequisite defect,
see [N-01](#n-01--no-alarm-feature-can-run-on-this-hub-computed-method-calls-in-sonosalarmsoapbody)
below. This run used a temporary patch to `sonosAlarmSoapBody` on the hub (not in
the repository) so alarm SOAP calls could run at all; it was reverted afterwards.

Run together with F-08 on alarm 59 (Bedroom, 07:00, ONCE, disabled, volume 5,
`ProgramURI="x-rincon-buzzer:0"`):

1. The cached alarm record was read from the switch's `alarmData` data value, as
   returned by the real speaker (live capture, not the SoCo fixture):
   `{"ID":"59","StartTime":"07:00:00","Duration":"00:10:00","Recurrence":"ONCE","Enabled":"0","RoomUUID":"RINCON_542A1B5017F801400","ProgramURI":"x-rincon-buzzer:0","PlayMode":"NORMAL","Volume":"5","IncludeLinkedZones":"0","StartLocalTime":"07:00:00"}`
   There is **no `ProgramMetaData` key** even though the alarm was created with
   `ProgramMetaData=''`, which confirms the dropped-empty-string mechanism.
2. After the subscription was in place (F-08 step 4), `on()` on switch 423 at
   07:58:19:
   - TRACE `Alarm child request received via sonosAlarmRequest event: channel=alarmSwitch, action=setEnabled, …`
   - WARN `Cannot update Sonos alarm 59: required alarm settings are missing from the cached record`
   - Switch `switch` stayed `off` (last event 12:57:05).

Cleanup: `destroyAlarm('59','RINCON_542A1B5017F801400')`; the switch was removed
and the cached alarm list is empty. See F-08 for the settings restore.

**Spec coverage.** None. `updateSonosAlarm` is only stubbed in the specs.

---

## F-08 · New alarm switches ignore every command until the parent app's Done is pressed

**Confidence:** confirmed in code. **Prior ID:** consequence of diagnostic
review item 6 (alarm children use an attribute event as their bridge).

**User symptom.** A newly created "Sonos Alarm: …" switch — after first enabling
the feature from the management page, or after adding an alarm in the Sonos app —
accepts `on`, `off` and `refresh` and nothing happens, with no warning, until
someone opens the parent app and presses Done.

**Where.** `Apps/SonosAdvancedApp.groovy`
- `subscribeToGroupCommandRequests`, lines 4324–4332, is the only place that
  subscribes to alarm children.
- It runs from `configure()` (line 2018) and after player or group provisioning.
- Alarm switches are created later, in `reconcileSonosAlarmChildren`
  (lines 4003–4008), from the asynchronous `ListAlarms` callback.

```groovy
if(dni?.contains(ALARM_MANAGER_DNI_MARKER) || dni?.contains(ALARM_SWITCH_DNI_MARKER)) {
  unsubscribe(child, ALARM_REQUEST_ATTRIBUTE, 'alarmRequestHandler')
  subscribe(child, ALARM_REQUEST_ATTRIBUTE, 'alarmRequestHandler')
}
```

**Mechanism.** Alarm children talk to the app only by raising a
`sonosAlarmRequest` attribute event. Hubitat subscriptions are per device, so a
child created after the subscribe loop has none. Even inside `configure()` the
order is: unsubscribe all, start the asynchronous alarm list, then subscribe —
so switches created by the callback miss the loop.

**Why this is wrong.** `subscribe(device, …)` applies to one existing device
([App object](https://docs2.hubitat.com/en/developer/app/app-object)), and
`updated()` runs only on Done
([App overview](https://docs2.hubitat.com/en/developer/app/overview)).

**Test.**

*Preconditions*
- Alarm management and alarm switches enabled. At audit time the C-7 had **no**
  Alarm Manager device, so the owner must enable both in the Discovery &
  Management app first (*owner action*). Then find the "Sonos Alarm Manager"
  device with `hubitat_list_device_inventory` (query `Alarm`).
- If step 1 below produces no new alarm within 30 s and the app logs no
  `Alarm child request received…` trace line, the Alarm Manager itself is not
  subscribed. That is this same defect, one level up: record it as
  **CONFIRMED (manager variant)**, have the owner press Done in the parent app,
  and start again from step 1.
- The alarm is created for 07:00, **disabled**, volume 5, in the room you pick.
  Choose a room where an accidental alarm would do no harm, and do the cleanup
  the same day.
- `<RINCON>` = the `id` data value of a player (suggest Sebastian's Room).
- *Owner action:* app `logLevel` = `trace`.

*Steps*
1. On the Alarm Manager run
   `createAlarm('07:00:00','00:10:00','ONCE','<RINCON>','x-rincon-buzzer:0','','NORMAL',5,'false','false')`.
   Argument order: start time, duration, recurrence, room RINCON, program URI,
   program metadata (empty string), play mode, volume, include grouped rooms,
   enabled. The last `'false'` creates it disabled.
2. Wait up to 30 s for a new child "Sonos Alarm: … 07:00:00". Record its
   `alarmId` data value.
3. Run `on()` on the new child. Wait 5 s. Read `switch`.
4. *Owner action:* open the parent app and press Done.
5. Run `on()` on the child again. Wait 5 s. Read `switch`.

*Evidence in the app log*
- trace, expected only after step 5:
  `Alarm child request received via sonosAlarmRequest event: channel=alarmSwitch, action=setEnabled, …`

*Verdict*
- CONFIRMED: no trace line and no change at step 3; the trace line appears at
  step 5. (At step 5 the F-07 warning will follow, because this is a chime
  alarm. That confirms F-07 as well.)
- REFUTED: the trace line appears at step 3.

*Cleanup.* On the Alarm Manager run `destroyAlarm('<alarmId>','<RINCON>')` and
confirm in the Sonos app that the 07:00 test alarm is gone. Restore `logLevel`.

**On-device result (C-7, 2026-12-18): CONFIRMED, both the manager variant and
the switch variant.** Alarm management and switches were enabled from the
Discovery & Management page (browser); app `logLevel` was already `trace`. The
test needed the temporary SOAP patch described in
[N-01](#n-01--no-alarm-feature-can-run-on-this-hub-computed-method-calls-in-sonosalarmsoapbody).
Subscriptions were read from the parent app's `statusJson`
(`eventSubscriptions`), which is stronger evidence than a missing log line.

| Time (EST) | Event |
|---|---|
| 07:53:18 | Alarm Manager device 422 created (`Created Sonos Alarm Manager for household …`) |
| ~07:55:50 | `createAlarm(...)` on 422, 25 s wait: **no** `Alarm child request received…` trace, no new child, **0** `sonosAlarmRequest` subscriptions on the app. **CONFIRMED (manager variant).** |
| ~07:56:40 | Owner step performed: **Done** pressed in the parent app. Subscriptions: 1 (device 422). |
| 07:57:04.593 | Same `createAlarm(...)` again: TRACE `Alarm child request received via sonosAlarmRequest event: channel=alarmManager, action=create, …` |
| 07:57:05–06 | Alarm 59 listed; switch 423 "Sonos Alarm: Sonos Advanced - Bedroom 07:00:00" created |
| 07:57:2x | Step 3: `on()` on 423. 6 s later: **no trace line, no warning, `switch` = `off`.** Subscriptions: only 422 — switch 423 has none. **CONFIRMED (switch variant).** |
| ~07:58:00 | Step 4: **Done** pressed again. Subscriptions: 422 and 423. |
| 07:58:19.426 | Step 5: `on()` on 423: trace line appears (`channel=alarmSwitch, action=setEnabled`) followed by the F-07 warning. |

Both children missed the subscription loop exactly as predicted: each was created
after `subscribeToGroupCommandRequests` ran, and only Done re-ran it. The step 5
warning is the F-07 confirmation.

Cleanup: alarm 59 destroyed, switch removed; `enableAlarmSwitches` and
`enableAlarmManagement` set back to `false` (read back from the Discovery app's
settings); the Alarm Manager device was removed; app code restored to HEAD (hub
copy compared byte for byte). Side observation: every setting toggle re-renders
the Discovery page and starts a new "Searching for Sonos speakers" scan, which
matches the appendix item about `discoveryPage()` starting discovery on each
render.

**Spec coverage.** None for alarm-child subscriptions.

---

## F-09 · The Battery Status child device is never populated

**Confidence:** confirmed in code. Regression from commit `61c6c642` (0.19.0).

**User symptom.** On a Roam or Move with "Create child device for battery
status?" enabled, the child shows no `battery`, `powerSource` or `temperature`,
so low-battery rules never fire.

**Where.** `Drivers/Component/SonosAdvPlayer.groovy`
- `updateChildBatteryStatus`, lines 5160–5171, is the only writer and has no
  caller in the repository.
- Lines 6905–6921 still parse `BattPct`, `BattChg` and `BattTmp` into
  `batteryData`; nothing reads it.

**Mechanism.** The refactor removed the call that passed parsed battery values to
the child. Nothing replaced it, and `SonosAdvBatteryStats` has no polling of its
own.

**Why this is wrong.** Comparable integrations keep battery values fresh:
Home Assistant uses device events plus a 15-minute poll
([const.py](https://raw.githubusercontent.com/home-assistant/core/dev/homeassistant/components/sonos/const.py),
[speaker.py](https://raw.githubusercontent.com/home-assistant/core/dev/homeassistant/components/sonos/speaker.py)).

**Test.** The C-7 household had no portable speaker at audit time, so use the
static check unless one is available.

*Static check*
1. In the deployed player driver source, search for `updateChildBatteryStatus`.
2. Search for `batteryData`.

*Live check (needs a player whose `hasBattery` data value is `true`)*
1. *Owner action:* enable `createBatteryStatusChildDevice` and Save Preferences.
2. *Owner action:* take the speaker off its charger, wait 15 minutes.
3. Read the child "Sonos Battery Status - <name>" attributes and events.
4. Compare with `http://<speaker ip>:1400/status/batterystatus`.

*Verdict*
- CONFIRMED (static): `updateChildBatteryStatus` appears only at its
  definition, and `batteryData` is written but never read.
- CONFIRMED (live): the child has no `battery` value and no events while the
  speaker's status page shows a level.
- REFUTED: the child shows current values.

**On-device result (C-7, 2026-12-18): CONFIRMED (static); live check NOT
POSSIBLE — no portable speaker.** The C-7 household is Arc (+ Sub Mini), Kitchen,
Kids' Room, Bedroom, Sebastian's and Cora's Room; none has a battery. Static
check on the deployed player driver (code 1029, byte-identical to HEAD):

- `updateChildBatteryStatus` appears once, at its definition (line 5160). No
  caller in the player driver or the app.
- `batteryData` appears at lines 6905, 6911 and 6921 only: built from `MoreInfo`
  `BattPct`/`BattChg`/`BattTmp`, returned in the topology map, and never read by
  any code in the driver or the app.

**Live run with injected values (08:24–08:27).** A temporary driver build (hub-only,
reverted) added a `tmpSetData` command and forced the parsed `MoreInfo` for Kitchen
(384) to `BattTmp:28,BattPct:55,BattChg:BATTERY`.

1. `tmpSetData hasBattery true` on Kitchen. The *Create child device for battery
   status?* preference then appeared on the device page (it is hidden unless
   `hasBattery` is true), confirming the gate.
2. Enabled it and saved: `Creating Battery Status device` was logged and child
   424 ("Sonos Battery Status - Kitchen") was created with capabilities
   PowerSource, TemperatureMeasurement, Battery and **no attributes**.
3. Forced a topology change (Bedroom grouped into Kitchen at 08:25:45) so the
   patched parse had a chance to run. The child still had no attributes
   afterwards. Topology notifications were disrupted by the preference save
   (`Ignoring UPnP ZoneGroupTopology NOTIFY from an orphaned subscription`), so
   this step alone does not prove the parse ran; the grep below does.
4. `tmpBatteryChild` (calls `updateChildBatteryStatus(55, 'battery', 28.0)`
   directly) populated the child at once: `battery` 55 %, `powerSource` battery,
   `temperature` 82.4 F. So the writer works; nothing calls it.

`grep -rn "batteryData\|updateChildBatteryStatus" Apps Drivers` shows no caller or
reader. Cleanup: preference off (child removed), Kitchen `hasBattery` back to
false, Bedroom ungrouped, driver restored to HEAD.

**Spec coverage.** None for the child update.

---

## F-10 · `playTrack` on a grouped follower plays on the coordinator only

**Confidence:** confirmed in code. Present before 0.20.6 and still at HEAD.

**User symptom.** With default settings, `playTrack(url)` sent to a speaker that
is currently a follower in a Sonos group plays the sound on the group
coordinator — possibly a different room — and nothing on the speaker that was
commanded. `playTrackAndRestore`, `playTrackAndResume`, `speak` and
`playHighPriorityTrack` on the same follower play on that follower.

**Where.** `Drivers/Component/SonosAdvPlayer.groovy`, `playTrack`,
lines 2758–2767; `Apps/SonosAdvancedApp.groovy`, `processPlayerCommandRequest`,
lines 11647–11652.

```groovy
if(routeGroupedPlaybackCommandToCoordinator('playTrack', [uri, normalizedVolume])) { return }
if(hasAudioClipCapability() == true && shouldUseAnnouncementAudioClip('playTrack')) {
  playerLoadAudioClip(uri, normalizedVolume, 0, null, false, false)
```
```groovy
case 'playTrack':
  coordinator.playTrack(...)
```

**Mechanism.**
1. The follower routes `playTrack` to its coordinator *before* deciding between
   an audio clip and a standard stream.
2. The app replays it as `coordinator.playTrack(...)`.
3. The coordinator is not a follower, so it takes its own clip branch. The
   default method for `playTrack` is the non-interrupting audio clip.
4. An audio clip plays on one player only, so the coordinator plays it and the
   commanded follower stays silent.

Routing to the coordinator is right for a standard stream, because the whole
group hears it. It is wrong for a clip. The sibling commands decide clip-or-stream
on the commanded player first (`devicePlayTrackWithRestore`, lines 2779–2790),
and the app's own `playHighPriorityTrack` and `loadAudioClip` cases use `source`,
not `coordinator`.

**Why this is wrong.** Sonos audio clips are player-targeted
([loadAudioClip](https://docs.sonos.com/reference/audioclip-loadaudioclip-playerid)).
Home Assistant plays an announcement clip on the entity's own speaker before any
coordinator routing
([media_player.py](https://raw.githubusercontent.com/home-assistant/core/dev/homeassistant/components/sonos/media_player.py)).

**Test.**

*Preconditions*
- Two players A and B whose `capabilities` data value lists `AUDIO_CLIP`
  (suggest A = Sebastian's Room 383, B = Cora's Room 392). Neither muted.
- The "playTrack" announcement method is unset or "Always non-interrupting"
  (the default). Check the player preferences page; do not change it.
- A short MP3 or WAV reachable from the speakers. Ask the owner for a URL
  (*owner action*); a file in the hub's File Manager is served at
  `http://192.168.1.3/local/<file name>`.
- App `logLevel` at `info` (the default) is enough.

*Steps*
1. Group them with A as coordinator: `addPlayerToGroup('<B name>')` on A.
   Confirm B `groupCoordinatorId` = A's RINCON.
2. On **B** run `playTrack('<url>', 8)`. Wait 10 s. Note which room sounded.
3. Control: on **B** run `playTrackAndRestore('<url>', 8)`. Wait 10 s. Note
   which room sounded.

*Evidence in the app log (info)*
- `Sent 1 audioClip POST(s): … [<RINCON>:REGULAR:player-track@+0ms]`
  The `<RINCON>` in step 2 versus step 3 is the decisive value. Compare it with
  the `id` data values of A and B.

*Verdict*
- CONFIRMED: the step 2 line names A's RINCON (sound in A's room only) and the
  step 3 line names B's RINCON.
- REFUTED: both lines name B's RINCON.
- INCONCLUSIVE: no `Sent … audioClip POST(s)` line for step 2. The method is
  probably set to standard stream; record the setting.

*Cleanup.* `ungroupPlayer()` on B.

**On-device result (C-7, 2026-12-18): CONFIRMED.** A = Cora's Room (392,
RINCON `…676EFE01400`, 192.168.1.32), B = Bedroom (393, RINCON
`…5017F801400`, 192.168.1.31). Both idle, `playTrack` mode
`alwaysNonInterrupting` (default, read from `announcementCommandModes`). The
test clip was a 3 KB MP3 generated on the dev Mac and served over the LAN by a
temporary `python3 -m http.server`, so the speakers' own HTTP fetches are logged.

1. `addPlayerToGroup('Bedroom')` on A, wait 5 s (B became a follower).
2. `playTrack('http://<mac>:8765/t.mp3', 8)` on **B**, 07:49:2x.
   - App INFO 07:49:29.902: `Sent 1 audioClip POST(s): … [RINCON_542A1B676EFE01400:REGULAR:player-track@+0ms]` — **A's RINCON**.
   - Web server log: the file was fetched by 192.168.1.32 (**A**), not .31.
   - Sonos websocket `audioClipStatus` for A's player: `ACTIVE` (07:49:31.049,
     `postToActiveMs=1173`) then `DONE` (07:49:31.474). This is Sonos's own report
     that the clip played, on A.
3. Control: `playTrackAndRestore(same url, 8)` on **B**, 07:49:4x.
   - App INFO 07:49:50.862: `… [RINCON_542A1B5017F801400:REGULAR:player-track@+0ms]` — **B's RINCON**.
   - Fetched by 192.168.1.31 (**B**); `audioClipStatus` for B's player `ACTIVE`
     07:49:51.895, `DONE` 07:49:52.418.

Same file, same follower, two commands, two different rooms. No human listening
was needed. Cleanup: `ungroupPlayer()` on B.

**Spec coverage.** None. `SonosAdvPlayerSpec` "grouped follower routes direct
TTS to its coordinator without touching local transport" (line 7791) has no
`playTrack` case.

---

## N-01 · No alarm feature can run on this hub: computed method calls in `sonosAlarmSoapBody`

**Found during the F-08 on-device run (2026-12-18). Not in the original audit.
Confidence: confirmed on the C-7 (firmware 2.5.3.146).**

**User symptom.** Turning on "Sonos Alarm Manager" creates the manager device, but
turning on "Sonos alarm switches" logs an error and no alarm switch is ever
created. Every alarm operation (list, create, update, destroy) needs the same
SOAP builder, so none of them can work.

**Where.** `Apps/SonosAdvancedApp.groovy`, `sonosAlarmSoapBody`, lines 3888–3900:

```groovy
"u:${action}"('xmlns:u': SONOS_ALARM_SERVICE_TYPE) {
  values.each { Object key, Object value -> "${key}"(value == null ? '' : value.toString()) }
}
```

**Evidence.** App log, 07:53:35, after turning on alarm switches:
`ERROR … Alarm management settings update failed: Computed method calls are not
allowed on user_app_dwinks_Sonos_Advanced_Controller_206 from app or driver code`.
The message comes from `applyChildManagedSettings` (line 1464), which wraps
`configureAlarmManagement()` → `refreshSonosAlarms()` → `sonosAlarmSoapBody('ListAlarms', …)`.
After deploying a temporary copy of the app that builds the same SOAP text with
string concatenation (and `StringEscapeUtils.escapeXml10` on values), the error
disappeared, `ListAlarms` returned, `createAlarm` created alarm 59 on the speaker,
and the alarm switch was created (see F-07 and F-08). The patch was reverted; the
hub's app code is byte-identical to HEAD again.

**Why this was missed.** The Hubitat sandbox rejects a method name built at
runtime from a GString; the Spock harness runs plain Groovy and does not enforce
that rule, so specs that stub `sonosAlarmSoapBody` or run it unsandboxed pass.

**Suggested fix (not applied).** Build the envelope as a string (escape each
value) or use a `MarkupBuilder` with a fixed element name, for example
`xml.'u:Action'` is not possible for a variable action, so string building is the
straightforward route. Add a lint rule that flags `"${...}"(...)` call syntax in
app and driver code.

**Re-test.** After a fix: enable alarm switches, press Done in the parent app,
and confirm no `Computed method calls` error and a `Found N Sonos alarm(s)` debug
line.

---

## N-02 · Observation: a player lost its UPnP renewal jobs and health check and never recovered

**Found incidentally during the F-06 and F-04 runs (2026-12-18). Cause not
isolated; recorded so it is not lost.**

After the F-06 run, Kitchen (384) had **no** `resubscribeTo*` jobs and no
`websocketHealthCheck`; only `refreshDiagnosticState` remained. The four other
players kept their full set. Kitchen's UPnP lease ran out at 08:14:41 and nothing
re-subscribed: at 08:19 the three SIDs were unchanged and already expired, with
the WebSocket still `open`. `initialize()` on Kitchen restored everything
(new SIDs and jobs; as a side effect Kitchen also took the ZGT and AlarmClock
subscriptions).

What was done to Kitchen only, between 07:46 and 07:53: loaded and stopped two
favorites, `nextTrack`/`pause`, joined it to Kids' Room and dissolved that group
through a group `off()` (F-02), toggled two child-device preferences on and back
off (two Save Preferences, which created and removed children and logged
`Driver persistence prune: removed 8 orphan value(s)`), and sent
`shuffleOn`/`enableCrossfade`/`shuffleOff`/`disableCrossfade`.

Ruled out: a plain Save Preferences with no change on Bedroom (393) at 08:19 left
its five jobs and all three SIDs intact. Not yet ruled out: creating then
removing a child device, or the group join/dissolve.

*To isolate (no human needed).* On an idle player record `scheduledJobs` from
`/device/fullJson/<id>`; then do one candidate action at a time (create and delete
a child-device preference; join and dissolve a group) and re-read the jobs after
each. If jobs disappear, search the driver for `unschedule` in the called path.

---

## N-03 · The in-app update job stalls at its first request after the download

**Confirmed on-device (C-7, 2026-12-18), 4 of 4 runs without the workaround, 3 of
3 with the real Install button; the cause is demonstrated by a fix that works.**
After `Starting asynchronous update to version 99.0.0...` the job stopped at stage
`appList`, logging `Ignoring stale maintenance callback request=... stage=appCode`
(or `stage=login`), and the stored `state.maintenanceJob` kept the previous
stage and request id. Because there is no timeout and `installUpdate()` refuses to
start while a job exists (`A maintenance operation is already in progress`), one
stalled job blocks every later install until the state key is removed.

Cause: `maintenanceHttpCallback` mutates the job it read from `state` and then
dispatches the next local HTTP request in the same execution. The local response
comes back in milliseconds and its callback runs in another execution before the
first execution's `state` write is committed, so it reads the old stage and is
discarded as stale. This is the read-modify-write hazard described under
"Data layer" in AGENTS.md (the app is `singleThreaded: false`).

Proof: dispatching each maintenance request from a 600 ms `runInMillis` hop
(`tmpDispatch`, temporary, hub-only) let the job advance through every stage
(`downloadApp` -> `appList` -> `appCode` -> `appUpdate`) on the first try. A real
fix should store the job in `atomicState` under a lock or carry the stage in the
request data and not rely on the previous execution's commit.

## N-04 · The in-app updater's `/app/ajax/update` request sends the wrong body, so the parent app is never updated

**Confirmed on-device (C-7, firmware 2.5.3.146, 2026-12-18), 3 of 3 runs after the
N-03 workaround.** `maintenanceHttpCallback` stage `appCode` posts
`body:[id:job.appId, version:payload.version, source:job.source]` with
`requestContentType:'application/x-www-form-urlencoded'`. The hub answered
`{"id":0,"version":0,"status":"error","errorMessage":"App 0 not found"}` and the
job ended with `Failed to update app`, although `job.appId` was `206`.

Why: the same request mirrored to a local echo server showed the body sent as
JSON (`{"id":206,"source":"..."}`, 678,889 bytes) under a form `Content-Type`,
so the hub parsed no form fields. Posting the same fields as a hand-built
form string (`"id=...&version=...&source=" + URLEncoder.encode(source, 'UTF-8')`)
succeeded, and a plain `curl --data-urlencode` of the same source also succeeds.
The driver update path (`driverUpdate`) uses the same Map body and is expected to
fail the same way; it was not run because `drivers` was empty in the mock
manifest.

Impact: on this firmware the in-app updater cannot update any app or driver at
all, independently of F-05. Fix: send a pre-encoded string body (or use the
hub's supported form encoding) and cover the `appCode` and `driverCode` stages
with a test that asserts the encoded body.

Cleanup for N-03 and N-04: the stuck job and mock update state were removed with
temporary methods, the label was reset, and the app is back to HEAD.

---

## Post-fix verification on the C-7 (2026-12-18)

The fixes were deployed to the C-7 (192.168.1.3, fw 2.5.3.146): app 206 and driver 1029 at the working-tree code (uncommitted), the other files unchanged. Hub code was compared with the repo (`cmp`/string equality) at the end: all 15 files identical. Temporary builds (a driver with test hooks, an app pointing the manifest URL at a Mac helper server) were used only on the hub and are gone. Preferences, groups, volumes and helper servers were restored as listed under "Left behind".

| Finding | Result | Evidence |
| --- | --- | --- |
| N-01 | PASS | Alarm management enabled: no `Computed method calls` error; `ListAlarms` parsed (`Found N Sonos alarm(s)`); `CreateAlarm` and `DestroyAlarm` worked (alarm list version advanced 60 -> 65). |
| F-08 | PASS | Manager and new alarm child were in `eventSubscriptions` without pressing Done; `createAlarm` from the manager device reached the app (`channel=alarmManager, action=create`); the second created alarm (03:19) was subscribed immediately. |
| F-07 | PASS | Alarm with `ProgramMetaData=""` (x-rincon-buzzer:0): `alarmData` kept `"ProgramMetaData":""`; `on()` sent `setEnabled`, no warning, switch went on, re-listed alarm enabled. First successful `UpdateAlarm` on any hub. |
| F-06 | PASS | Kitchen shuffle child created and seeded `off`; shuffle on/off through the child moved `currentShuffleMode` and the switch within the same second both ways. |
| F-10 | PASS | Cora's Room (coordinator) + Bedroom (follower): `playTrack(url, 8)` on Bedroom was fetched only by Bedroom's IP, not the coordinator's. |
| F-02 | PASS | Kids' Room moved into Kitchen's group; `off()` on the saved group "Arc + Kids' Room" no longer detached it. Control: `on()` formed the group, `off()` detached as designed. |
| F-04 | PASS (run 2) / unit only (run 1) | Socket drop with no SID held: after the reopen the driver renewed avTransport, renderingControl and groupRenderingControl; all three SUBSCRIBEs returned 200. The "stale SID still held, 412" variant could not be forced (the speaker rejected a raw UNSUBSCRIBE with 412 even for a valid SID); it is covered by a unit spec only. |
| F-09 | PASS | With a temporary `MoreInfo` injection (`BattPct:55`, `NOT_CHARGING`, 23 C) and `hasBattery=true`, the Battery Status child showed battery 55, powerSource battery, temperature 73.4 F after a topology report. The "change to 54" step was not run. |
| F-01 | PASS for the hold; fault code observed | On Radio Swiss Jazz, `nextTrack()` was rejected with UPnP error 701 (`Sonos rejected Next (UPnP 701); no retry`); the queued `pause()` was sent about 1.5 s later and confirmed (it used to wait for the 30 s deadline). This is the first real fault code seen for a rejected skip. |
| F-03 | NOT run on device | Needs a speaker absent from the topology. The planned injection hook was removed when the driver was restored. Covered by unit specs only. |
| N-02 | NOT investigated | No code change was made. No lost-job event was seen during this verification. |
| N-04 / N-03 / F-05 | PASS with one intermittent stall (see below) | Verify phase downloaded all 15 manifest URLs before anything was installed; with Playlists app missing (404) nothing was installed, an error was logged and `updateAvailable` stayed true. A full run installed all 15 files, the primary app last, cleared the work record and logged `Update to 99.0.0 installed`. Hub files then equal the repo. An expired work record was discarded on the next Install (`Discarding an expired maintenance operation`). |

### Updater stalled once in two full runs (recovery added, cause unknown)

Run 1 stalled at file 9 of 15 (Sleep Timer driver). The driver itself was updated (code version 69 -> 70) but its install callback was logged as `Ignoring stale maintenance callback`, because the stored work record had reverted to the state saved at the previous dispatch (stage `download`, older request id). Nothing recovered it: the watchdog carries the newest request id, which no longer matched the reverted record, so the job only ended when its deadline passed and the next Install discarded it. A startup sequence for the app (`firstSinceLoad`, about 40 s) was running at the same time. Run 2 (same files, with read-back logging added to every write of the work record) finished cleanly and every write read back correctly, so the cause of the revert was not captured. The watchdog was then hardened: it now also claims a record of the same job whose own deadline has passed, even when the request id no longer matches, so a stall ends at the watchdog (about 7 minutes) instead of waiting for another Install click. This recovery is covered by a unit spec and deployed to the C-7, but the race itself was not reproduced afterwards. Treat the updater as verified for the normal path and the revert as unexplained. Hubs on 0.20.6 cannot self-update to this release (their updater has N-03/N-04); use HPM or a manual update once.

### Updater re-test after the review fixes (2026-12-18)

Run on the C-7 with the final repo code (commit `93602980`). The Mac served the 15 files stamped `99.0.0` plus a manifest on `http://192.168.1.254:8767`; the hub's copy of the app was patched (hub only) to read that server.

| Check | Result |
| --- | --- |
| Verify phase | 15 GETs, one per manifest location, before any install |
| Install order | Drivers first, then the other apps, parent app last (`Updating ... (n/15)`, 1/15 to 15/15) |
| End state | `Update to 99.0.0 installed`; `updateAvailable` false; work record gone; no ERROR logs; no `Ignoring stale` line |
| Hub code | All 15 files equal to the served 99.0.0 copies byte for byte |
| Restore | All 15 redeployed from the repo; app, the three child apps and drivers 1028 and 1029 compared equal to the repo (the other nine drivers reported success but were not compared) |

Single run: the stall seen earlier did not recur, but one clean run does not prove it is gone. The 404 abort, expired-record and three-run repeat checks were not repeated.

Test notes: three hub-only patches were needed, so a helper-server test cannot run against the repo app as is. (1) `PACKAGE_MANIFEST_URL` and (2) `UPDATE_LOCATION_PREFIX` are literals and the prefix check rejects any location outside the GitHub release URL, so both must point at the helper. (3) Automatic checks run once a day (`state.lastUpdateCheck`) and only when the app page is rendered in a browser, with "Check for updates automatically" on; the limit was bypassed on the hub. The real GitHub prefix path is covered by unit specs only.

### Left behind on the C-7

- Players 380, 383, 392, 393, 415 still carry an unused data value `tmpBatt`; Kitchen (384) has data value `hasBattery=true` (was `false`) and the Kitchen shuffle and battery child preferences were switched back off (children removed). The repo driver ignores `tmpBatt`; `hasBattery` has no effect without the battery child.
- Kitchen was left paused with the Radio Swiss Jazz favorite loaded (it was idle).
- Not tested: Hub Security login for the updater (needs the owner's credentials).

## Appendix A: other candidates, not in the top 10

Each was traced in the code but ranks lower on likelihood, impact or testability.

| Candidate | Where | Status |
|---|---|---|
| `trackData` is never populated: `setTrackDataEvents` has no caller, so "Disable track data events" and "Include metaData and trackMetaData in trackData JSON" do nothing. `queueTrackTotal` and `queueTrackPosition` also have no producer. | Player lines 8886–8892, 963, 965 | Confirmed in code. Hidden by default because the preference defaults to disabled. Test: turn the preference off, change tracks, and check whether `trackData` changes. |
| A group device's standard-stream TTS with no volume argument uses the coordinator's own volume as the base, then writes the result as group volume. With members at different levels the announcement can be quieter or louder than intended. | Player `playerPlayGroupAnnouncementStream` lines 3671–3681, `getAnnouncementVolume` lines 10886–10893 | Confirmed in code. Test raises volume, so it conflicts with the volume cap; inspect the debug line `Announcement volume: requested=null, current=…, boost=…, resolved=…` at low levels only. |
| Standard-stream volume restore works on the group average only. If a member clamps at 0 or 100 the restore can be skipped or leave members at different levels than before. | Player `restoreTemporaryAnnouncementVolume` lines 3907–3940 | Hypothesis. Overlaps SA-27. Do not test above the volume cap. |
| "Maximum TTS retention" is applied only to the group queue. A TTS sent to an individual speaker behind a long clip plays late however old it is. | App `prepareNextPlayerAudioClipPost` lines 6431–6437, `startNextGroupAnnouncement` lines 6811–6827 | Confirmed in code. |
| Saving a group device's preferences deletes `groupCoordinatorId`, `groupCoordinatorName` and `groupId`, then re-emits them as new events. The whitelist `ACTIVE_GROUP_CURRENT_STATE_ATTRIBUTES` omits the three declared attributes. | `SonosAdvGroup.groovy` lines 133–183, 275–277, 377–390 | Confirmed in code. Test: Save Preferences on a group device and watch Current States and the debug line `Group persistence prune: removed 3 orphan value(s)`. |
| "Cancel discovery" immediately starts a new scan; any button press after a scan ends clears the not-yet-added speakers. `discoveryPage()` calls `startDiscoverySession()` on every render. | `SonosAdvancedDiscoveryApp.groovy` lines 232–248, 1972–1992, 2712–2715 | Confirmed in code. UI test only. |
| A second "Add speaker" click while the first is being created can be lost. The provisioning queue is a read-modify-write of one `state` key in a multi-threaded app. | `SonosAdvancedApp.groovy` lines 1829–1867, 1939–1970 | Mechanism confirmed; outcome depends on timing. |
| Group `on()` while the saved coordinator is following an outside speaker takes over and dismantles that outside group. | `SonosAdvancedApp.groovy` lines 8414–8427; player lines 11080–11088 | Confirmed in code; may be intended. |
| `joinPlayersToCoordinator()` never turns the group device `on` when extra members are present, because the additive grouping context is no longer stored. | `SonosAdvancedApp.groovy` lines 10111–10116, 8063–8077 | Confirmed in code. |
| Radio streams publish the raw stream title as `currentTrackName`; the station name appears in no attribute. | Player `buildAvtEvents`, lines 6223–6228 | Code path confirmed; exact metadata per station not verified. |
| Group volume is set without `SnapshotGroupVolume`, so a per-room trim made between two group-volume changes may be undone. | Player lines 12518–12539 | Hypothesis. Overlaps SA-27. |
| Container favorites that are not `x-rincon-cpcontainer:` are sent as a transport URI instead of being queued. | Player `isQueueOnlyUri`, lines 10673–10675 | Hypothesis; needs a music-library favorite. |
| A hub IP change without a reboot leaves player events going to the old address, because renewals carry only the SID. | Player `dispatchUpnpRequest`, lines 7392–7400 | Code path confirmed; whether Sonos eventually drops the subscription is not verified. |
| Sleep Timer child shows only timers it set itself and stays `unknown` after the player was a follower. | Player lines 5403–5486 | Confirmed in code. |
| An alarm in a room with no Hubitat player gets a switch that can never work. | App lines 4009–4014, 4136–4137 | Confirmed in code; already logs a warning. |
| One mDNS entry with no IPv4 address aborts mDNS processing for all entries. | Discovery app lines 2155–2156 | Abort confirmed; how often it occurs is unknown. |
| `selectLineIn()` with no argument on a follower uses the coordinator, contradicting the command description. | App lines 5167–5176 | Confirmed in code; matches Home Assistant's routing. |

## Appendix B: evidence limits

- The *Confidence* lines in each section describe the original code audit. The
  on-device blocks add reproduction evidence; where a block says *simulated* or
  *static*, read its caveat.
- External pages were read during the audit, some through a fetch tool that
  returns a summary of the page. Re-open the link before relying on an exact
  quotation.
- The Sonos developer site documents the cloud and local control API, not the
  UPnP services this package mostly uses. UPnP behaviour is cited from the
  svrooij service documentation, the UPnP specification and peer projects.

## Appendix C: checked and found correct

- Favorites, playlists and queue browsing paginate; SOAP arguments are escaped
  once; play-mode mapping is correct for all six modes.
- Bonded and invisible members (stereo-pair partner, Sub, surrounds) are
  excluded from group membership; both topology XML roots parse.
- Speaker IP changes are repaired through topology location, a stored-endpoint
  probe and a windowed SSDP scan.
- SA-01, SA-04 and SA-05 fixes are present. SA-03 (silent topology owner) is now
  bounded by a 5-minute owner health probe that survives a code save.
- A hub reboot with stale speaker-side subscriptions re-initializes the player
  on the first unplaceable NOTIFY.
- Alarm XML round-trips metadata containing `&`; deleted alarms' switches are
  removed; alarm request events use `isStateChange: true`.
- Manifest names match every `addChildDevice` and `addChildApp` string; no
  Sonos Advanced file uses `#include`.
- `LimitExceededException` from child events is caught and rate-limited.
- Announcement restore handles stopped, paused, TV, line-in, radio and empty
  transport; the restore order matches SoCo's snapshot; clip and group
  watchdogs exist; a group containing a speaker without audio-clip support
  falls back to the coordinator stream.
- The per-command announcement-method settings carry over from the two legacy
  settings as the release notes describe.

## Sources opened during the audit

Hubitat:
[developer docs](https://docs2.hubitat.com/en/developer),
[componentSwitch.groovy](https://raw.githubusercontent.com/hubitat/HubitatPublic/master/examples/drivers/componentSwitch.groovy),
[Hubitat Package Manager source](https://raw.githubusercontent.com/HubitatCommunity/hubitatpackagemanager/main/apps/Package_Manager.groovy).

Sonos and UPnP:
[svrooij service docs](https://sonos.svrooij.io/services/av-transport)
(AVTransport, AlarmClock, GroupRenderingControl),
[Sonos volume docs](https://docs.sonos.com/docs/volume),
[Sonos loadAudioClip](https://docs.sonos.com/reference/audioclip-loadaudioclip-playerid),
[UPnP Device Architecture 2.0](https://openconnectivity.org/upnp-specs/UPnP-arch-DeviceArchitecture-v2.0-20200417.pdf).

Peer projects:
SoCo ([core.py](https://raw.githubusercontent.com/SoCo/SoCo/master/soco/core.py),
[alarms.py](https://raw.githubusercontent.com/SoCo/SoCo/master/soco/alarms.py),
[groups.py](https://raw.githubusercontent.com/SoCo/SoCo/master/soco/groups.py),
[events_base.py](https://raw.githubusercontent.com/SoCo/SoCo/master/soco/events_base.py)),
Home Assistant's Sonos integration
([speaker.py](https://raw.githubusercontent.com/home-assistant/core/dev/homeassistant/components/sonos/speaker.py),
[media_player.py](https://raw.githubusercontent.com/home-assistant/core/dev/homeassistant/components/sonos/media_player.py)),
[node-sonos-discovery](https://raw.githubusercontent.com/jishi/node-sonos-discovery/master/lib/prototypes/Player/replaceWithFavorite.js).

A peer project's behaviour is a comparison, not a Sonos requirement.
