# Sonos Advanced: interrupted HPM updates

## Recovery

If an update times out, let HPM finish or fail its rollback. Don't launch a second
update while the first save may still be running. Don't uninstall the app, remove
players, or repeatedly initialize them. Preserve a known-good backup. If the hub
is unstable, follow Hubitat's backup restoration procedure. On a stable restored
installation, leave the matching app and drivers in place until a tested update
is available.

HPM's inventory alone can't prove a timed-out save failed. Before retrying, check
the installed app and driver source versions against the intended manifest, not
just the HPM package label. In particular, a call to `syncRcControlChildren` on a
Player offering `syncControlChildren` is consistent with a 0.20.7 Controller and
a 0.21.0 Player. Neither release has that mismatch internally. Updating only one
side does not repair the package. Don't use the in-app updater and HPM together.

## Release order

HPM's `performUpdates` walks the downloaded manifest's apps, then drivers.
After adding any new entries, the release workflow moves the primary Controller
to the end of `apps` and the Player to the start of `drivers`. All other
entries retain their relative order. When both are selected this leaves no
other SAC component between the two saves. It does not make the saves atomic.
The built-in updater still installs drivers first, then child apps and finally
itself; it will also see Player first among drivers.

Run `python3 -m unittest discover -s tests -p 'test_sonos_release_manifest.py'`
from the repository root. Before release, check a clean HPM install as well as
an upgrade: child app definitions now precede the parent on a fresh install.

### When playback and volume reports pause

The failed update triggered the reported burst. The logs do not show which
notifications multiplied or how long Hubitat continued limiting the app. To
avoid adding work during a split install, the safeguards operate on both sides:

- A Player with the guard checks the running Controller release on accepted
  AVTransport, RenderingControl and GroupRenderingControl notifications. On
  mismatch or an unavailable Controller it warns once per Player and drops
  those notifications. The next such notification after 15 seconds checks
  again. An app rollback does not need a Player restart to be detected.
- A paused Player also rechecks on its own after 1 minute, then at doubling
  intervals up to 15 minutes, so a speaker that sends nothing more still
  resumes. When versions match, it renews its AVTransport, RenderingControl and
  GroupRenderingControl subscriptions once, staggered by player. Each new
  subscription starts with a full report, which replaces the dropped values.
- A Controller with the guard also handles a Player that predates the check.
  If the Player type lacks `transportURI`, it skips playback and volume fan-out
  before scheduling it. A new driver epoch triggers a fresh metadata check.
  This detects the incompatible 0.20.7 schema, not every possible version skew.

Controls can show stale values until those fresh reports arrive. Dropped
notifications are not queued or replayed. The built-in updater saves the Player
first and the Controller last, so every such update goes through this pause.
Commands, subscription maintenance and topology still run. After a rollback to
a Player without the recheck, a job left by the newer one can log a single
missing `recheckControllerVersion` error; it is harmless. The guards do not
lift a Hubitat load restriction or change code already restored from a backup. A genuinely matched 0.20.7 installation has neither guard.

## What the December 26 report establishes

The 17 downloads finished before the first upgrade. The Controller took about
236 seconds; Player attempts ended after about 302 and 310 seconds. Rollback
also logged an app timeout. The log does not identify the specific HTTP call
that timed out or establish hub memory exhaustion.

In [HPM 1.9.18](https://github.com/HubitatCommunity/hubitatpackagemanager/blob/55743d6b67ca1a955ac3db8a1c74d73838a15c48/apps/Package_Manager.groovy),
check `performUpdates` (2408–2572), driver upgrade (4295–4360) and rollback
(4855–4929). Source reads request 300 seconds, saves request 420. The driver
path lacks the app's post-timeout metadata check. Only acknowledged upgrades
enter rollback history. A late driver save can therefore escape rollback.
The Controller cannot make these external HPM operations atomic.

Published UTF-8 bytes, **not** measurements of heap use or compilation time:

| Source | 0.20.7 | 0.21.0 |
| --- | ---: | ---: |
| Controller | 664,320 | 751,292 |
| Player | 606,673 | 631,052 |
| All required Groovy | 1,550,971 | 1,715,904 |

The two large scripts account for 80.6% of 0.21.0. HPM logged 1,715,828
downloaded characters plus 1,479,886 rollback characters at Player upgrade.
Reducing new source helps that buffer immediately; it doesn't shrink already
installed rollback source or reduce the number of executable statements.

## Update quiet mode — proposed, not implemented

**Goal:** reduce nonessential event and scheduler database writes during code
replacement, without interrupting playback, losing commands or accumulating
work to replay. Keep the existing incompatible-version guards independent.

### 1. Detect the update

- **Built-in updater:** enter immediately before the first `maintenanceInstallNext`
  after `driverList` succeeds, not during login, version checks or preflight.
  Bind the pause to the accepted maintenance job ID. Only that job's completion,
  failure or watchdog may release it. Cover loss of the Controller's own callback.
- **HPM early signal (prototype on C-7 first):** the examined HPM code provides
  no SAC-specific begin/end event. Discovery currently installs first. Give it
  a release marker stamped by the workflow. In a separate scheduled Controller
  execution, sample the installed Discovery child's running release at most
  once every 30 seconds while reports are active. Never call the gated child
  from a child entry point or under an app lock. Use an in-memory throttle,
  no job payload and no persistent write on an unchanged sample. Skip missing
  or unavailable children. Verify on the hub that code replacement changes the
  response without opening the child. Measure steady-state cost before adoption.
  A change from a known matching pair to differing versions suggests an
  update, not proof of HPM activity. Latch the observed pair once; a stuck
  mismatch must not keep rearming the pause.
- **Controller fallback:** compare `SAC_RELEASE` with the last observed
  Controller release on the first execution after a reload, including hot
  child entry points. Seed an absent marker without assuming an update.
  Detect downgrades too. Keep the marker distinct from
  `state.installedAppVersion` (update-check data) and `CODE_REVISION` (migrations).
  A reboot or same-version save alone must not silence the system. Do not rely
  on `updated()` being called on a code save.
- No user action is required. Detection cannot cover the first save, guarantee
  coverage on the first upgrade introducing the detector, or reliably identify
  same-version reinstalls. Player-only
  incompatibility still uses the existing report guard. Do not poll HPM, parse
  logs, or infer update completion from a matching Controller and Player alone.

### 2. Bound and coordinate the pause

- Keep a small recoverable record (generation, reason, owning job if any,
  observed release, start, deadline) in a registered atomic key through
  `mutateAppData`. Cache the current decision in app memory per app ID. Restore
  it on first access after code replacement. Avoid persistent writes per report.
  Serialize transitions, never call children under a lock, and reject stale
  callbacks by generation. A probe cannot supersede a running installer.
- Start with a 5-minute limit from the early signal and a 3-minute window
  from an observed Controller release change. Do not shorten an existing
  deadline or extend it on repeat observations of the same release. For built-in
  updates follow the existing per-step deadline while the job is progressing.
  Use a single guarded expiry check and check expiry on access if the schedule
  is lost. Repeated reports must never extend the window. Show reason and time
  remaining in the app; log transitions, not each dropped report.

### 3. Suppress writes, not control or cleanup

- Gate optional AVT/RC/GRC publication, redundant group recalculation, periodic
  catalog refreshes, discovery scans and diagnostic writes before scheduling.
  Recheck queued callbacks before publishing. Keep sequencing, necessary
  in-memory readings and command acknowledgements current. Audit each path
  for announcement restoration, volume safety and active group operations
  before suppressing it. Do not simply stop parsing notifications.
- Keep user commands, essential topology, subscription renewal, network
  recovery, watchdogs, installer callbacks and active-operation cleanup running.
  Defer nonessential migration work without marking it applied. Do not cancel
  all schedules, emit bridge events, queue dropped reports or replay deltas.

### 4. Resume and verify

- On success, failure, cancellation or expiry, release only the matching
  pause. A version mismatch must still block incompatible reports. Once safe,
  stagger one current-state refresh per affected player, accounting for Player
  deduplication so dropped values can be sent again. Coalesce with existing
  hub-load recovery, respect busy players and abort stale refreshes if another
  update begins. Perform child writes only from separate callbacks.
- Add Spock cases for first use, reboot, normal updates, rollback, stale
  callbacks, missed expiry, persistent mismatch, concurrent reports, probe
  overlap, active announcements and no replay burst. Compare scheduled jobs,
  payload sizes and emitted events with identical traffic. Run staged release
  tests and lint, then compare C-7 built-in and HPM upgrades with playback
  active. Confirm renewal, control, post-update convergence and bounded recovery
  after an interrupted install. Measure actual HPM duration separately from
  individual code-save timings.

## Local verification

From `tests/`, run `./gradlew testSonosRelease`. The release workflow runs
this **before** the version commit and tag. All five apps and twelve drivers
are compacted into a fresh `tests/build/sonos-assets/` directory. Generation
checks the source list against the manifest plus the two Presets files added
by the release workflow. Staging verifies that the functional suite's isolated
tree contains byte-for-byte copies of the files uploaded from that directory.
The original MIT license, line numbers, metadata and filenames stay intact.

The generator blanks whole Groovy comment lines without changing the syntax
tree. It preserves multiline strings, including CSS and JavaScript comments
inside Discovery's UI. It then removes `@Field static final` declarations,
because Groovy 2.4.21 walks the whole script twice for each one. Strings are
inlined, as are integers and longs used directly in arithmetic, ordering
comparisons or scheduler delays. Everything else moves to one `SAC_CONSTANTS`
map appended after the original last line, and reads become typed lookups in
place. There are no getters: about 80 extra methods measurably slowed every
Controller execution on the C-7.
Each value is still created once per class load, so locks and shared maps keep
their identity. Private final instance strings (including Player UPnP callback
names) are only inlined. Development sources keep their named fields. Any
reference the generator cannot account for keeps the field. List fully inlined
constants that tests read in `publishedFields()` in the generator.
The build compares the generated syntax tree to the original with only the
approved declarations removed and their identifier leaves replaced. Any other
change stops the build. Run `./gradlew testSonosReleaseSources` for just the
transformation fixtures, including shadowing and multiline literals.

Before removing a helper, run `./gradlew callInventory` from `tests/`.
`build/sonos-audit/parent-child.tsv` indexes literal parent and child receivers.
Always check `calls.tsv` **across all receivers** as well: a player, group,
child app or alias can call the same method. `aliases.tsv`, `declarations.tsv`
and `files.tsv` record assignments, definitions and file coverage. The parser
does not resolve runtime dispatch. Check dynamic sites, getter/setter property
names, strings, metadata, mappings, persisted jobs, subscriptions and tests
separately. Absence from the index alone is never grounds for deletion.

`SonosAdvancedAppSpec` exercises the following without a hub:

- With one Player missing the `transportURI` declaration, even a migration
  starting at revision 4 must make no changes. After a minute the next inbound
  call can claim one new check. A null attribute **value** is normal. This gate
  protects pending migrations; it does not replay revision 7 on installations
  that already recorded it or attempt to repair a mixed installation.
- A 24-group volume recalculation previously submitted 24 initial drain jobs
  and requeued 16 then 8 groups. Now it submits one initial job and two
  continuations. These are scheduler submissions, not measured database writes.
  The job has no payload. Overflow stays in memory so later changes win.
- Refusals after restoring 0.20.7 are a separate symptom. `trackDescription`
  identifies one rejected event, not the source of all load. Existing tests
  exercise continued publication, quiet periods and staggered recovery. Do not
  infer that fewer group jobs eliminate these refusals.

## Optional owner-hub comparison

Only with approval and a restorable backup, measure a 15-minute baseline, then
compare the same topology, playback and update path with each build. Capture
HPM step times, memory, job counts, subscriptions and refused publications
through the update and for 45 minutes afterwards. Verify source versions,
revision completion, player identities, mute, playback and group volume.
Stop on instability, restore the baseline and return playback to its prior
state. A clean run is comparative evidence, not reproduction of the report.
