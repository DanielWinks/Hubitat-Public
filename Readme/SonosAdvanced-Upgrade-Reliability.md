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

### When playback and volume reports pause

The failed update triggered the reported burst. The logs do not show which
notifications multiplied or how long Hubitat continued limiting the app. To
avoid adding work during a split install, the safeguards operate on both sides:

- A Player with the guard checks the running Controller release on accepted
  AVTransport, RenderingControl and GroupRenderingControl notifications. On
  mismatch or an unavailable Controller it warns once per Player and drops
  those notifications. The next such notification after 15 seconds checks
  again. An app rollback does not need a Player restart to be detected.
- A Controller with the guard also handles a Player that predates the check.
  If the Player type lacks `transportURI`, it skips playback and volume fan-out
  before scheduling it. A new driver epoch triggers a fresh metadata check.
  This detects the incompatible 0.20.7 schema, not every possible version skew.

Controls can show stale values until fresh reports arrive. There is no backlog
to replay. Commands, subscription maintenance and topology still run. The guards
do not lift a Hubitat load restriction or change code already restored from a
backup. A genuinely matched 0.20.7 installation has neither guard.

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

## Local verification

From `tests/`, run `./gradlew testSonosRelease`. The release workflow runs
this **before** the version commit and tag. Only Controller and Player upload
copies in `tests/build/sonos-assets/` are compacted. The original MIT license,
line numbers, metadata and filenames stay intact. A Groovy 2.4.21 parser
compares the original and candidate syntax trees. A mismatch stops the build;
inspect multiline literals rather than bypassing the check. The functional
suite runs against an isolated tree with those two assets substituted.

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
