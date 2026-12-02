# Sonos Advanced Review Findings

Each finding was re-checked against the source. Diagnostic logging was added so an on-device MCP session can confirm or refute it. This pass changed logging only. No behavior was changed and nothing was run on a hub.

Verification run: `./gradlew lint` gave 0 errors and 0 warnings. The Sonos specs passed (861 tests, 0 failures).

## How to use this document

1. On the C-7, set the named device or app to the log level shown in each **Evidence** row.
2. Run the **Reproduce** steps.
3. Read logs with `hubitat_get_logs`, filtering on the **Log markers**. Each verdict says what proves or refutes the finding.
4. The `Diagnostic` level (components) and `Trace` level (app) are very noisy. Return the level to `Info` afterwards.

## Verdict summary

| # | Finding | Code verdict | Severity if real |
|---|---------|--------------|------------------|
| 1 | Discovered primary speakers may not persist | Likely not a defect, and needs on-device refutation | High (if true) |
| 2 | `componentOn` null handling | Confirmed in code, with a narrow trigger | Low |
| 3 | Unlocked `runtimeState` updates in the player driver | Confirmed contract violation. Impact is unproven. | Low–Med |
| 4 | Snapshot driver `on()`/`off()` call missing methods | Confirmed, dormant | Low |
| 5 | Driver version metadata drift | Confirmed. Impact is limited to the version-check log and state. | Low |
| 6 | Alarm children use an attribute event bridge | Confirmed conformance deviation. It works. | Low |
| 7 | Batch drivers use a last-sent cache and `state` | Cache is a conformance issue. The cross-thread race is mostly ruled out. | Low |
| 8 | Group announcement restore has no watchdog | Confirmed absence of a watchdog. A real trigger needs a dropped callback. | Medium |
| 9 | Group operations may use stale topology | Mostly mitigated in code. Needs confirmation. | Low |
| 10 | Discovery status renderers read a map as a device | Confirmed dead code | None today |
| 11 | Favorite tile `imageUrl` unescaped | Confirmed in code. Trigger is rare. | Low |
| 12 | AlarmClock household state has an unlocked read-modify-write | Confirmed in code. The race window is narrow. | Low |

Items dropped after code analysis:

- `loadFavoriteFull` on a group ignores `startTrack`/`startTime`. It logs a warning and is documented, so it is not a defect.
- `alarmRequestHandler` `toInteger()` cannot fail from the driver path. `setAlarmVolume` sends an integer.
- `setAlarmVolume` has no 0–100 check in the driver. The app validates it at `SonosAdvancedApp.groovy:4050`.
- `updateSetting('managedGroupFollowers', [type:'enum', value:<List>])` is a list value for a multi-select setting. No evidence of a problem.

---

## 1. Discovered primary speakers may not persist

**Location:** `Apps/SonosAdvancedDiscoveryApp.groovy`, `applyTopologyPlayers` and `getDiscoveredSonoses`.

**Analysis:**
- Primaries are written with `discoveredSonoses[key] = ...`. That is an in-place mutation of the map returned by `state.discoveredSonoses`.
- Secondaries get an explicit `persistDiscoveredSonosSecondaries()` that reassigns the state key. Primaries have no equivalent.
- Hubitat serializes the whole `state` key value at the end of an execution, and `AGENTS.md` itself says `state` commits per changed key. In-place nested mutation is therefore normally persisted.
- The secondaries helper exists because it also copies and filters entries, not because in-place writes fail.
- The code shows no defect. The review claim rests on the test harness, which cannot settle the question either way.

**Logging added (Discovery app, `debug`):**
- `Topology applied: primaries=…, inMemoryPrimaryKeys=…`, logged at the end of `applyTopologyPlayers`.
- `Persisted discovery state read in a later execution: primaryKeys=…`, logged from `sendFoundSonosEvents`, which runs in a separate execution.
- `Speaker table rows built: … persistedDiscoveredPrimaries=…, addable=…`, logged from `buildNewUiSpeakerRows`.

**Reproduce:** Start a discovery scan with at least one uncreated speaker. Open the Discovery app UI.

**Verdict:**
- **Refuted** if `persistedDiscoveredPrimaries`/`primaryKeys` match `inMemoryPrimaryKeys` and the table has `addable ≥ 1`.
- **Confirmed** if the later lines show empty primaries after a populated `Topology applied` line.
- The fix would be to reassign the key, as the secondaries helper does.

---

## 2. `componentOn` null handling

**Location:** `Drivers/Component/SonosAdvPlayer.groovy`, `componentOn`.

**Analysis:**
- `String command = child.getDataValue('command').toString()` is followed by `if(command == null) { … getChildCommandFromDNI(child) }`.
- The null fallback can never run. Under `@CompileStatic` a null data value either throws a NullPointerException, or becomes the string `"null"` and the switch silently does nothing. Which of those happens needs one on-device check.
- `componentOff` and `componentRefresh` read the value without `.toString()`, so they do fall back.
- Every child creator sets the `command` data value, so only a child that has lost its data triggers this.

**Logging added (player, `trace`):**
- `componentOn child=…, dni=…, commandData=…`, logged before the `.toString()` line so it appears even if the line throws.
- `componentOff child=…, commandData=…, resolved=…`.

**Reproduce:**
1. Pick a control child, for example Crossfade.
2. Clear its `command` data value. This is not possible through the UI, so use a device-data edit or a throwaway child.
3. Invoke `on()` and `off()`.

**Verdict:**
- **Confirmed** if `componentOn` logs `commandData=null` and then no `Child:` debug line appears, plus an error or a no-op, while `componentOff` resolves the command.
- On a healthy child both calls work. The finding is real but low impact.

---

## 3. Unlocked `runtimeState` read-modify-write in the player driver

**Locations:** `SonosAdvPlayer.groovy`, `sendAvtToParent` (`avtMatchKeys`), `recordTransportPlaybackSnapshot` (`lastTransportPlaybackSnapshot`), `queueRandomMediaLoad` and `completePendingRandomMediaLoads` (`pendingRandomMediaLoads`).

**Analysis:**
- The driver is `singleThreaded: false`, so `parse` and callbacks can overlap.
- The peers `avtSentValues` and `claimChangedAvtEvents` use `synchronized(runtimeState)`. These three paths do not.
- Each path copies a map, merges, and writes it back, so overlapping executions can drop a field. This is the proven part.
- `pendingRandomMediaLoads` mutates a shared `ArrayList` in place and iterates it elsewhere, so a ConcurrentModificationException is also possible.
- Whether this shows up for users is unknown. It is rare.

**Logging added (player, `diagnostic`):**
- `avtMatchKeys RMW added=…, stored=…, readAt=…, wroteAt=…`.
- `lastTransportPlaybackSnapshot RMW delta=…, stored=…, readAt=…, wroteAt=…`.
- `pendingRandomMediaLoads queued type=…, sizeBefore=…, sizeAfter=…, contents=…` and `… completing …`.

**Reproduce:** Flood AVT NOTIFYs by playing and skipping a track on a Sonos while the player is a group coordinator. Trigger random favorite/playlist loads quickly. Use `Diagnostic` logging.

**Verdict:**
- **Confirmed** if two lines have overlapping `readAt`–`wroteAt` windows and the later `stored` set lacks keys the earlier `added`/`delta` set added.
- **Confirmed** for the list case if `sizeAfter` fails to grow by one, or a ConcurrentModificationException is logged.
- Otherwise it stays a contract violation with no observed symptom. Fix: lock with `synchronized(runtimeState)` as the peers do.

---

## 4. Snapshot driver commands call methods that do not exist

**Location:** `Drivers/Component/SonosAdvSnapshot.groovy`, `on()` and `off()`.

**Analysis:**
- `on()` calls `joinPlayersToCoordinator()` and `off()` calls `removePlayersFromCoordinator()`. Neither exists in this driver, the app, or the player.
- A repo-wide search finds no code that creates this driver. It is only shipped in the HPM manifest as a required driver, so users get a dead driver.
- The driver defines no logging helpers. Hubitat itself logs the failed command.

**Logging added:** None. Hubitat logs the uncaught `MissingMethodException`, which is authoritative.

**Reproduce:** Add a virtual device with the "Sonos Advanced Snapshot" driver, then call `on` or `off` through `hubitat_invoke_device_command`.

**Verdict:** **Confirmed** if the hub logs a `MissingMethodException` for the device. Fix: remove the driver from the manifest or implement the commands.

---

## 5. Driver version metadata drift

**Status: fixed.** Queue is now `0.19.5`, and Alarm Manager, Alarm Switch and Sleep Timer declare `version: '0.19.5'`. Both release workflows now update all four, so they stay in step. The next on-device version check should show every driver as `OK`.

**Locations:** `SonosAdvQueue.groovy` (`version: '0.14.2'`), and `SonosAdvAlarmManager`, `SonosAdvAlarmSwitch` and `SonosAdvSleepTimer`, which have no `version:`. Everything else is `0.19.5`.

**Analysis:**
- `.github/workflows/release-sonos-advanced.yml` runs `sed` only on the files that already track the version. These four are not in the list, so they will never match.
- The app's version check compares each driver's source `version:` to the manifest/app version.
- Queue is always reported as `Mismatch`. The other three are always `Not Installed` with status `Not Found`.
- The results are only written to `state` and logged. Nothing in the UI consumes them. The visible effect is that the "All installed files are up to date" message can never appear.

**Logging added (app, `debug`):** `Version check <name>: installed=…, expected=…, manifestVersion=…, error=…`, logged once per driver.

**Reproduce:** Run the app's version check, then read the log lines.

**Verdict:**
- **Confirmed** if those four drivers show `installed=none found` or `0.14.2` against `expected=0.19.5`.
- Fix: add the missing `version:` fields and the matching `sed` lines to the workflow.

---

## 6. Alarm children use an attribute event as the parent bridge

**Locations:** `SonosAdvAlarmSwitch.sendParentAppRequest`, `SonosAdvAlarmManager.sendParentAppRequest`, `SonosAdvancedApp.alarmRequestHandler`.

**Analysis:**
- Children publish the `sonosAlarmRequest` attribute event, and the app subscribes to it.
- This breaks the family contract that bridge data never becomes an attribute or location event and that children call `parent.*` directly.
- It works. The cost is a JSON blob per request in event history and in front of user automations.
- The handler also returned silently for a malformed event or an unowned child.

**Logging added:**
- Alarm Switch and Alarm Manager (`diagnostic`): `Emitting sonosAlarmRequest event action=…, requestId=…`.
- App (`trace`): `Alarm child request received via <event> event: channel=…, action=…, requestId=…, sourceOwned=…`, plus a trace for events without a request id.

**Reproduce:** Toggle an alarm switch and refresh the Alarm Manager. Compare the driver and app lines by `requestId`.

**Verdict:**
- **Confirmed** as a deviation if every request appears as a device event and each driver `requestId` is matched in the app.
- A driver line without a matching app line shows a lost request.

---

## 7. Batch drivers cache last-sent values in `state`

**Locations:** `SonosAdvAlarmSwitch`, `SonosAdvSleepTimer`, `SonosAdvBatteryStats`, `applyStateBatch` and `drainBatchEvents`.

**Analysis:**
- All three keep `pendingBatchEvents`, `batchEventsScheduled` and `lastSentBatchEvents` in `state`. The last-sent cache suppresses repeat values, which `AGENTS.md` says to leave to `sendEvent`.
- The cross-thread race raised in review is largely ruled out. The player, which is `singleThreaded: false`, calls `child.applyStateBatch(...)`, and these children are `singleThreaded: true`. Hubitat serializes calls into a gated device.
- What remains is cache staleness: a suppressed value can differ from the live attribute.

**Logging added (`diagnostic`):**
- `Batch suppressed <name>=<value>; cached=…, liveAttribute=…`.
- `applyStateBatch received=…, pendingAfter=…, scheduled=…`.

**Reproduce:** Change the sleep timer or an alarm repeatedly, and let battery values update. Use `Diagnostic` logging.

**Verdict:**
- **Confirmed** (stale cache) if a `Batch suppressed` line with `cacheSource=lastSent` shows `liveAttribute` different from the suppressed value. A `cacheSource=pending` line is only a duplicate that has not been flushed yet.
- **Refuted** (races) if `pendingAfter` always contains what was received.
- Fix: send events directly and drop the cache.

---

## 8. Group announcement restore has no watchdog

**Status: fixed.** `finishGroupAnnouncement` now schedules `groupAnnouncementRestoreTimeout` 60 seconds after it asks the coordinator to restore playback. If `PLAYBACK_RESTORED` has not arrived by then, the handler logs a warning (`did not report within 60s; releasing the group announcement queue`) and completes the restore as `restored: false, skipped: 'restore-timeout'`. That lets queued announcements run. A newer announcement or an already completed restore is left alone. The path that waits for a terminal callback (`DONE`, `FAILED`, `DISMISSED`) is now covered too. Starting an announcement schedules `groupAnnouncementWatchdog`. Its deadline is the announced duration plus 90 seconds, or one hour (3600 seconds) when the duration is unknown, so long generated podcasts finish. When it fires on an announcement that is still active and not already restoring, it logs `reported no completion within <n>s`, then finishes the announcement as `WATCHDOG_TIMEOUT`. A stream announcement then goes through the normal playback restore. A high priority clip held in the sidecar is simply released. The watchdog calls the coordinator only after releasing the work lock. The analysis below describes the problem as it was.

**Locations:** `SonosAdvancedApp.groovy`, `finishGroupAnnouncement`, `completeGroupAnnouncementPlaybackRestore`, `startNextGroupAnnouncement`. Player: `restoreGroupAnnouncementPlayback` and its restore callbacks.

**Analysis:**
- `finishGroupAnnouncement` marks `playbackRestorePending` and calls the coordinator. The queue only advances in `completeGroupAnnouncementPlaybackRestore`, on a `PLAYBACK_RESTORED` callback.
- `startNextGroupAnnouncement` returns while `queue.active` or `queue.priorityActive` exists. No timer clears either, in the restore path or the coordinator-stream path.
- The player always ends its own flow with `PLAYBACK_RESTORED`, because SOAP dispatches use a 5 second timeout and error responses still call back. That narrows the real trigger.
- The remaining hole: the restore callbacks `return` silently when `getCurrentAnnouncementRestore` returns null or the attempt number differs. A newer announcement, an `initialize`, or a retry overlap can cause that. The group queue then blocks until app memory clears at a reboot or code save.

**Logging added:**
- Player (`debug`): `Group announcement restore requested …` and `Ignoring announcement restore callback correlation=…, stage=…, callbackAttempt=…, activeAttempt=…`. This covers all five callbacks.
- App (`trace`): `Group announcement queue <dni> blocked by active <id>: mode=…, restorePending=…, ageMs=…, pending=…`.

**Reproduce:**
1. Queue a group announcement while music plays on the coordinator.
2. Interrupt the coordinator during the restore, for example by changing the source or re-initializing the player.
3. Queue another announcement for the same group.

**Verdict:**
- **Confirmed** if you see `Ignoring announcement restore callback …`, no `Coordinator playback restore completed`, and repeated `blocked by active …` lines with growing `ageMs`.
- **Refuted** if every `restore requested` line is followed by a completed line.
- Fix: add a bounded restore timeout that calls `completeGroupAnnouncementPlaybackRestore`.

---

## 9. Group operations may use stale topology

**Locations:** `SonosAdvancedApp.groovy`, `readGroupOperationTopology`, `getCurrentReceivedZgtTopology`, `updateGroupTopologyStability`.

**Analysis:**
- `getCurrentReceivedZgtTopology` stamps `observedAt` from the last ZGT report time. `readGroupTopologyFromObservations` marks an observation `fresh` whenever it exists, with no comparison to the operation start.
- That is the weakness the review named.
- Strong mitigations exist:
  - `updateGroupTopologyStability` needs the fingerprint to hold across strictly newer `observedAt` values before a topology counts as satisfied.
  - A stale snapshot therefore cannot satisfy the operation on its own. The expected outcome is a timeout, not a wrong action.
  - A corrective join sent from stale data is idempotent.
- This finding likely reduces to diagnosability.

**Logging added (app, `trace`):** `Group operation <id> topology read: fresh=…, consistent=…, zgtReportAgeMs=…, operationAgeMs=…, observationAgesMs=[…], reportedBefore=…`, logged on every advance.

**Reproduce:** Run a group operation. Repeat it with the ZGT subscriber offline, for example a powered-off holder, and with the topology changed externally just before the operation.

**Verdict:**
- **Confirmed** if an operation takes a mutation decision while `reportedBefore` equals the number of observations and `zgtReportAgeMs` is large.
- **Refuted** if stale reads only end in a timeout.

---

## 10. Discovery status renderers treat a map as a device

**Location:** `Apps/SonosAdvancedDiscoveryApp.groovy`, `renderNewUiUpnpStatus` and `renderNewUiWebSocketStatus`.

**Analysis:**
- `row.player` is built as `[id: …]` in `buildNewUiSpeakerRows`. It is a plain map, so `currentValue`, `subValid` and `getWebSocketStatus` would throw and the badge would read "Unknown".
- A repo-wide search finds no callers of either method. They are dead code.

**Logging added:** None. Dead code cannot run.

**Verdict:** **Confirmed** dead code. Delete both methods. If they are ever wired in, change the row to carry the real device wrapper.

---

## 11. Favorite tile `imageUrl` is not escaped

**Location:** `SonosAdvPlayer.groovy`, `cacheUpnpFavorites`.

**Analysis:**
- The favorite name is HTML-escaped, but `imageUrl` is concatenated into `src="…"` unchanged.
- The URL comes from the speaker's own browse response. A quote or angle bracket in it would break the tile markup.
- Sonos usually URL-encodes these values, so this is rare.

**Logging added (player, `debug`):** `Favorite <id> imageUrl needs escaping or has an unexpected scheme: <url>`, logged only for URLs that contain `"`, `'`, `<` or `>` or do not start with `http://` or `https://`.

**Reproduce:** Refresh favorites on a player and scan the log. Include a favorite whose artwork comes from a streaming service.

**Verdict:**
- **Confirmed** if any line appears.
- **Refuted** if none does across your favorites. The finding then drops to a hardening item.
- Fix: escape the attribute with `StringEscapeUtils` and require an http(s) scheme.

---

## 12. AlarmClock household state has an unlocked read-modify-write

**Location:** `SonosAdvancedApp.groovy`, `updateAlarmClockHouseholdState`.

**Analysis:**
- The method reads `state.alarmClockByHousehold`, merges one household, and writes the whole map back. It takes no lock.
- AlarmClock notifications run as `runInMillis(1, …)` callbacks. The ListAlarms response callback also calls this method. The app is multi-threaded.
- Overlap could lose `requestedVersion` or `values`. A lost `requestedVersion` risks a duplicate or skipped alarm refresh.
- The window is small, and a household normally has one subscribing player.

**Logging added (app, `diagnostic`):** `AlarmClock household <id> state RMW: changed=…, requestedVersion=…, lastFetchedVersion=…, readAt=…, wroteAt=…`.

**Reproduce:** Edit several alarms in the Sonos app in quick succession while alarm switches are enabled, and watch the refreshes.

**Verdict:**
- **Confirmed** if two lines have overlapping `readAt`–`wroteAt` windows and the later line's `requestedVersion`/`lastFetchedVersion` does not reflect the earlier `changed` set.
- **Refuted** if lines always serialize. Fix: use `mutateAppData` with `atomicState`.

---

## Suggested fix order after on-device confirmation

1. Findings 8 and 3: the announcement restore timeout and the `runtimeState` locks.
2. Findings 2, 5 and 12: small and mechanical.
3. Findings 4 and 10: remove dead code and the unused driver.
4. Findings 6, 7 and 11: conformance and hardening.
5. Findings 1 and 9 only if the logs confirm them.

## Files with logging added

- `Apps/SonosAdvancedApp.groovy`
- `Apps/SonosAdvancedDiscoveryApp.groovy`
- `Drivers/Component/SonosAdvPlayer.groovy`
- `Drivers/Component/SonosAdvAlarmSwitch.groovy`
- `Drivers/Component/SonosAdvAlarmManager.groovy`
- `Drivers/Component/SonosAdvSleepTimer.groovy`
- `Drivers/Component/SonosAdvBatteryStats.groovy`
