package dwinks.hubitat.functional

import com.hubitat.app.ChildDeviceWrapper
import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.ScriptLoader
import groovy.json.JsonOutput
import spock.lang.Shared
import spock.lang.Specification

/** Preset handling in the Sonos Advanced Controller app: validation, matching, commands and Off. */
class SonosAdvancedPresetsParentSpec extends Specification {

  static class PlayerDouble extends ChildDeviceWrapper {
    String dni
    String rincon
    Map<String, Object> attrs = [:]
    List<String> calls = []
    String getDeviceNetworkId() { return dni }
    String getDataValue(String key) { return key == 'id' ? rincon : null }
    Object currentValue(String name, Boolean skipCache = false) { return attrs[name] }
    void setLevel(BigDecimal level) { calls << "setLevel:${level}".toString() }
    void unmute() { calls << 'unmute' }
    Map confirm
    void setPresetLevel(BigDecimal level, Boolean unmute, Map confirm = null) {
      calls << "presetLevel:${level}${unmute ? ':unmute' : ''}".toString()
      this.confirm = confirm
    }
    String sourceStatus = 'present'
    Closure onSourceStatus
    String getPresetSourceStatus(String type, String id) {
      String status = sourceStatus
      Closure hook = onSourceStatus
      onSourceStatus = null
      hook?.call()
      return status
    }
    void requestPresetCatalog(String type) { calls << "requestCatalog:${type}".toString() }
    void rematchLatestUpnpPlaybackSnapshot() { calls << 'rematch' }
    void loadFavoriteFull(String id, String repeat, String queueMode, String shuffle, String autoPlay, String crossfade) {
      calls << "loadFavorite:${id}:${repeat}:${queueMode}:${shuffle}:${autoPlay}:${crossfade}".toString()
    }
    void loadPlaylistFull(String id, String repeat, String queueMode, String shuffle, String autoPlay, String crossfade) {
      calls << "loadPlaylist:${id}:${repeat}:${queueMode}:${shuffle}:${autoPlay}:${crossfade}".toString()
    }
    void stop() { calls << 'stop' }
    void setRepeatMode(String mode) { calls << "repeat:${mode}".toString() }
    void setShuffle(String mode) { calls << "shuffle:${mode}".toString() }
    void setCrossfade(String mode) { calls << "crossfade:${mode}".toString() }
  }

  static class PresetDouble extends ChildDeviceWrapper {
    String dni
    String label
    Map<String, String> data = [:]
    List<String> labels = []
    String getDeviceNetworkId() { return dni }
    String getLabel() { return label }
    Long getId() { return 430L }
    void setLabel(String value) { label = value; labels << value }
    void updateDataValue(String key, String value) { data[key] = value }
    String getDataValue(String key) { return data[key] }
  }

  @Shared Class scriptClass
  HubitatScriptHarness app
  PlayerDouble kitchen
  PlayerDouble den
  PresetDouble preset

  def setupSpec() {
    scriptClass = ScriptLoader.compile(new File('../Apps/SonosAdvancedApp.groovy'), new File('../Libraries'), true)
  }

  def setup() {
    app = ScriptLoader.instantiate(scriptClass)
    app.settings = [:]
    app.state.clear()
    app.resetAppRuntimeMemory()
    app.state.codeRevisionApplied = app.CODE_REVISION
    kitchen = new PlayerDouble(dni: 'APP-K', rincon: 'RINCON_K', attrs: [groupCoordinatorId: 'RINCON_K', groupPlayerIds: 'RINCON_K', transportStatus: 'playing', mute: 'unmuted'])
    den = new PlayerDouble(dni: 'APP-D', rincon: 'RINCON_D', attrs: [groupCoordinatorId: 'RINCON_K', groupPlayerIds: 'RINCON_K,RINCON_D', mute: 'muted'])
    preset = new PresetDouble(dni: '1-SonosPreset-abc', label: 'Sonos Preset - Morning')
    Map rincons = [RINCON_K: kitchen, RINCON_D: den]
    app.metaClass.buildRinconMap = { -> rincons }
    app.metaClass.getChildDevice = { String dni -> dni == preset.dni ? preset : null }
  }

  private void store(Map config) {
    preset.data[app.PRESET_CONFIG_DATA_KEY] = JsonOutput.toJson(config)
  }

  private Map config(Map overrides = [:]) {
    return [v: 1, name: 'Morning', coordinatorId: 'RINCON_K', followerIds: [], sourceType: 'favorite', sourceId: '7',
      crossfade: true, repeatAll: true, repeatOne: false, shuffle: false, volumes: [:]] + overrides
  }

  def "validation applies the defaults, keeps zero, drops blanks and sorts followers"() {
    when:
    Map result = app.validatePresetConfig([name: ' Morning ', coordinatorId: 'RINCON_K', followerIds: ['RINCON_D', 'RINCON_A'],
      sourceType: 'Favorites', sourceId: 7, volumes: [RINCON_K: '0', RINCON_D: '', RINCON_A: ' 55 ', OTHER: '10']], null)

    then:
    result.valid
    result.config.name == 'Morning'
    result.config.followerIds == ['RINCON_A', 'RINCON_D']
    result.config.sourceType == 'favorite'
    result.config.sourceId == '7'
    result.config.crossfade == true
    result.config.repeatAll == true
    result.config.repeatOne == false
    result.config.shuffle == false
    result.config.volumes == [RINCON_K: 0, RINCON_A: 55]
  }

  def "validation rejects bad input"() {
    expect:
    !app.validatePresetConfig(raw, ['RINCON_K', 'RINCON_D']).valid

    where:
    raw << [
      [name: '', coordinatorId: 'RINCON_K', sourceType: 'favorite', sourceId: '1'],
      [name: 'x', coordinatorId: '', sourceType: 'favorite', sourceId: '1'],
      [name: 'x', coordinatorId: 'RINCON_K', followerIds: ['RINCON_K'], sourceType: 'favorite', sourceId: '1'],
      [name: 'x', coordinatorId: 'RINCON_K', sourceType: 'radio', sourceId: '1'],
      [name: 'x', coordinatorId: 'RINCON_K', sourceType: 'favorite', sourceId: ''],
      [name: 'x', coordinatorId: 'RINCON_K', sourceType: 'favorite', sourceId: '1', repeatAll: true, repeatOne: true],
      [name: 'x', coordinatorId: 'RINCON_K', sourceType: 'favorite', sourceId: '1', volumes: [RINCON_K: '101']],
      [name: 'x', coordinatorId: 'RINCON_K', sourceType: 'favorite', sourceId: '1', volumes: [RINCON_K: '-1']],
      [name: 'x', coordinatorId: 'RINCON_K', sourceType: 'favorite', sourceId: '1', volumes: [RINCON_K: '5.5']],
      [name: 'x', coordinatorId: 'RINCON_GONE', sourceType: 'favorite', sourceId: '1'],
      [name: 'n' * 65, coordinatorId: 'RINCON_K', sourceType: 'favorite', sourceId: '1']
    ]
  }

  def "the display name drops one standard prefix and keeps custom labels"() {
    expect:
    app.presetDisplayName('Sonos Preset - Morning', 'x') == 'Morning'
    app.presetDisplayName('Sonos Preset - Sonos Preset - Morning', 'x') == 'Sonos Preset - Morning'
    app.presetDisplayName('Kitchen Wake', 'x') == 'Kitchen Wake'
    app.presetDisplayName(null, 'Fallback') == 'Fallback'
  }

  def "a solo preset is on only when the coordinator is standalone, plays the source and is playing"() {
    given:
    kitchen.attrs.groupPlayerIds = 'RINCON_K'
    app.capturePresetMatchEvents('APP-K', [[name: 'presetFavoriteIds', value: '7,9'], [name: 'presetPlaylistIds', value: '']])

    expect:
    app.presetMatchState(config(), app.buildRinconMap()).on

    when: 'another speaker joins the group'
    kitchen.attrs.groupPlayerIds = 'RINCON_K,RINCON_D'

    then:
    !app.presetMatchState(config(), app.buildRinconMap()).on
  }

  def "a different source, a paused transport or an unknown playback record turns the switch off"() {
    given:
    kitchen.attrs.groupPlayerIds = 'RINCON_K'

    expect: 'no playback record yet'
    !app.presetMatchState(config(), app.buildRinconMap()).on
    !app.presetMatchState(config(), app.buildRinconMap()).playbackKnown

    when:
    app.capturePresetMatchEvents('APP-K', [[name: 'presetFavoriteIds', value: '8']])

    then:
    !app.presetMatchState(config(), app.buildRinconMap()).on

    when:
    app.capturePresetMatchEvents('APP-K', [[name: 'presetFavoriteIds', value: '7']])
    kitchen.attrs.transportStatus = 'paused'

    then:
    !app.presetMatchState(config(), app.buildRinconMap()).on

    when:
    kitchen.attrs.transportStatus = 'playing'

    then: 'volume, mute and play modes are not part of the match'
    app.presetMatchState(config(volumes: [RINCON_K: 5], shuffle: true), app.buildRinconMap()).on
  }

  def "the match events are removed before publishing and never become attributes"() {
    when:
    List<Map> remaining = app.capturePresetMatchEvents('APP-K', [[name: 'status', value: 'playing'],
      [name: 'presetFavoriteIds', value: '7'], [name: 'presetPlaylistIds', value: '3']])

    then:
    remaining*.name == ['status']
  }

  def "presetCommandRequest accepts only known stamped requests and schedules the work in its own execution"() {
    given:
    Map ok = [channel: 'presetRequest', presetDni: preset.dni, command: 'on', requestId: 'r1', epoch: 1L, sequence: 1L]
    app.scheduled.clear()

    expect:
    !app.presetCommandRequest(ok + [channel: 'other'])
    !app.presetCommandRequest(ok + [presetDni: 'nope'])
    !app.presetCommandRequest(ok + [command: 'toggle'])

    when:
    Boolean accepted = app.presetCommandRequest(ok)

    then:
    accepted
    app.scheduled.any { it.toString().contains('processPresetCommand') }
    app.presetCommandRequest(ok) // a duplicate is acknowledged but dropped
    app.scheduled.count { it.toString().contains('processPresetCommand') } == 1
  }

  def "Off stops the coordinator only while the preset matches exactly"() {
    given:
    kitchen.attrs.groupPlayerIds = 'RINCON_K'
    store(config())
    app.capturePresetMatchEvents('APP-K', [[name: 'presetFavoriteIds', value: '7']])

    when:
    app.handlePresetOff(preset.dni)

    then:
    kitchen.calls == ['stop']

    when: 'the source changed, so the preset is no longer active'
    kitchen.calls.clear()
    app.capturePresetMatchEvents('APP-K', [[name: 'presetFavoriteIds', value: '99']])
    app.handlePresetOff(preset.dni)

    then:
    kitchen.calls.isEmpty()
  }

  def "Off during an activation is queued and runs only when playback is observed and still matches"() {
    given:
    kitchen.attrs.groupPlayerIds = 'RINCON_K'
    store(config())
    app.presetWorkMap()[preset.dni] = [token: 't1', dni: preset.dni, phase: 'confirming', queuedOff: false, playerIds: ['RINCON_K']]

    when:
    app.handlePresetOff(preset.dni)

    then:
    app.presetWorkMap()[preset.dni].queuedOff == true
    kitchen.calls.isEmpty()

    when:
    app.capturePresetMatchEvents('APP-K', [[name: 'presetFavoriteIds', value: '7']])
    app.finishPresetActivation(preset.dni, 't1')

    then:
    kitchen.calls == ['stop']
    app.presetWorkMap()[preset.dni] == null
  }

  def "Off while a preset waits for its #waiting cancels it before anything is grouped or played"() {
    given:
    kitchen.attrs.transportStatus = 'stopped'
    kitchen.sourceStatus = sourceStatus
    store(config(followerIds: ['RINCON_D'], volumes: [RINCON_K: 10, RINCON_D: 5]))
    app.startPresetActivation(preset.dni, null)
    String token = app.presetWorkMap()[preset.dni].token
    String phase = app.presetWorkMap()[preset.dni].phase
    Map late = [presetDni: preset.dni, token: token, attempt: 1]
    kitchen.calls.clear(); den.calls.clear()

    when: 'Off arrives, then everything the preset was waiting for'
    app.handlePresetOff(preset.dni)
    kitchen.sourceStatus = 'present'
    app.advancePresetActivation([dni: preset.dni, token: token])
    ['RINCON_K', 'RINCON_D'].each { String id -> app.presetVolumeResult(late + [playerId: id]) }
    app.checkPresetVolumes([dni: preset.dni, token: token])
    app.groupPresetSpeakers([dni: preset.dni, token: token])

    then:
    phase == expectedPhase
    app.presetWorkMap()[preset.dni] == null
    !groupingScheduled()
    kitchen.calls.isEmpty()
    den.calls.isEmpty()
    app.logs.any { String line -> line.contains('turned off before its speakers were grouped') }

    where:
    waiting   | sourceStatus || expectedPhase
    'catalog' | 'unready'    || 'catalog'
    'volumes' | 'present'    || 'volumes'
  }

  def "Off right after a repeated On still stops a preset that is already playing"() {
    given:
    kitchen.attrs.groupPlayerIds = 'RINCON_K'
    store(config())
    app.capturePresetMatchEvents('APP-K', [[name: 'presetFavoriteIds', value: '7']])
    app.presetWorkMap()[preset.dni] = [token: 't1', dni: preset.dni, phase: 'volumes', queuedOff: false, playerIds: ['RINCON_K']]

    when:
    app.handlePresetOff(preset.dni)

    then:
    app.presetWorkMap()[preset.dni] == null
    kitchen.calls == ['stop']
  }

  def "a late finish for a superseded token does nothing"() {
    given:
    app.presetWorkMap()[preset.dni] = [token: 'new', dni: preset.dni, phase: 'confirming', queuedOff: true, playerIds: []]

    when:
    app.finishPresetActivation(preset.dni, 'old')

    then:
    app.presetWorkMap()[preset.dni].token == 'new'
    kitchen.calls.isEmpty()
  }

  def "settings set the volume before unmuting a muted speaker, treat zero as a value and skip blanks"() {
    when:
    String failure = app.applyPresetSettings(config(followerIds: ['RINCON_D'], volumes: [RINCON_K: 0, RINCON_D: 30]),
        app.buildRinconMap())

    then:
    failure == null
    kitchen.calls == ['presetLevel:0', 'repeat:repeat all', 'shuffle:off', 'crossfade:on']
    den.calls == ['presetLevel:30:unmute']

    when: 'a muted speaker is set to 0: unmuting it would let the AirPlay unmute fix restore its last volume'
    kitchen.calls.clear(); den.calls.clear()
    app.applyPresetSettings(config(followerIds: ['RINCON_D'], volumes: [RINCON_D: 0]), app.buildRinconMap())

    then: 'it stays muted at 0'
    den.calls == ['presetLevel:0']

    when: 'no volumes are configured'
    kitchen.calls.clear(); den.calls.clear()
    app.applyPresetSettings(config(followerIds: ['RINCON_D']), app.buildRinconMap())

    then:
    kitchen.calls.every { String call -> !call.startsWith('presetLevel') }
    den.calls.isEmpty()
  }

  def "a speaker with a volume above 0 is unmuted even when Hubitat last saw it unmuted"() {
    given: 'a restarted speaker does not report a mute until its event subscriptions are renewed'
    den.attrs.mute = reportedMute

    when:
    app.applyPresetVolumes(config(volumes: [RINCON_D: level]), app.buildRinconMap(), ['RINCON_D'])

    then:
    den.calls == [expected]

    where:
    reportedMute | level || expected
    'unmuted'    | 5     || 'presetLevel:5:unmute'
    null         | 5     || 'presetLevel:5:unmute'
    'muted'      | 5     || 'presetLevel:5:unmute'
    'unmuted'    | 0     || 'presetLevel:0'
  }

  def "the first settings failure stops the remaining steps"() {
    given:
    kitchen.metaClass.setPresetLevel = { BigDecimal level, Boolean unmute, Map confirm -> throw new IllegalStateException('boom') }

    when:
    String failure = app.applyPresetSettings(config(followerIds: ['RINCON_D'], volumes: [RINCON_K: 10, RINCON_D: 20]),
        app.buildRinconMap())

    then:
    failure.contains('could not be set')
    kitchen.calls.every { String call -> !call.startsWith('repeat') && !call.startsWith('crossfade') }
  }

  def "a #type preset waits for its catalog and volumes, groups, loads once and runs a queued Off"() {
    given: 'the speakers are apart and the catalog is not loaded'
    kitchen.attrs.transportStatus = 'stopped'
    den.attrs.putAll([groupCoordinatorId: 'RINCON_D', groupPlayerIds: 'RINCON_D'])
    kitchen.sourceStatus = 'unready'
    store(config(followerIds: ['RINCON_D'], sourceType: type, volumes: [RINCON_K: 10, RINCON_D: 5]))
    app.metaClass.getPresetDevices = { -> [preset] }
    app.metaClass.advanceGroupAssembly = { ChildDeviceWrapper device, Map assembly, Boolean resend ->
      app.awaitGroupAssemblyConfirmation(assembly, (List<String>)assembly.requiredPlayerIds)
      return false
    }

    when:
    app.startPresetActivation(preset.dni, null)
    String token = app.presetWorkMap()[preset.dni].token

    then:
    app.presetWorkMap()[preset.dni].phase == 'catalog'
    kitchen.calls == ["requestCatalog:${type}".toString()]

    when: 'the catalog loads while a poll that still saw it unloaded is running'
    kitchen.onSourceStatus = {
      kitchen.sourceStatus = 'present'
      app.advancePresetActivation([dni: preset.dni, token: token])
    }
    app.advancePresetActivation([dni: preset.dni, token: token])

    then: 'the slower poll does not rewind the activation, and the volumes go out first'
    app.presetWorkMap()[preset.dni].phase == 'volumes'
    kitchen.calls.tail() == ['presetLevel:10:unmute']
    den.calls == ['presetLevel:5:unmute']

    when: 'one speaker has confirmed its volume'
    app.presetVolumeResult(kitchen.confirm)

    then: 'nothing else happens yet'
    !groupingScheduled()

    when: 'the last one confirms'
    app.presetVolumeResult(den.confirm)
    Boolean scheduled = groupingScheduled()
    app.groupPresetSpeakers([dni: preset.dni, token: token])

    then:
    scheduled
    app.presetWorkMap()[preset.dni].phase == 'topology'

    when: 'Off arrives while the speakers are being grouped, and the grouping completes'
    app.handlePresetOff(preset.dni)
    [kitchen, den].each { PlayerDouble player -> player.attrs.putAll([groupCoordinatorId: 'RINCON_K', groupPlayerIds: 'RINCON_K,RINCON_D']) }
    app.presetAssemblyFinished([dni: preset.dni, token: token, confirmed: true])

    then:
    app.presetWorkMap()[preset.dni].phase == 'confirming'
    kitchen.calls.tail() == ['presetLevel:10:unmute', "${load}:7:repeat all:replace:off:true:on".toString()]

    when: 'playback is observed'
    kitchen.attrs.transportStatus = 'playing'
    app.capturePresetMatchEvents('APP-K', [[name: matchEvent, value: '7']])
    app.evaluatePresetSwitches()

    then: 'the work ends and the queued Off stops it'
    app.presetWorkMap()[preset.dni] == null
    kitchen.calls.last() == 'stop'
    kitchen.calls.count { String call -> call.startsWith(load) } == 1

    where:
    type       | load           | matchEvent
    'favorite' | 'loadFavorite' | 'presetFavoriteIds'
    'playlist' | 'loadPlaylist' | 'presetPlaylistIds'
  }

  private Boolean groupingScheduled() {
    return app.scheduled.any { List job -> job[1] == 'groupPresetSpeakers' }
  }

  def "a preset never groups or plays while a speaker has not confirmed its volume"() {
    given:
    den.attrs.volume = 45
    store(config(followerIds: ['RINCON_D'], volumes: [RINCON_K: 10, RINCON_D: 5]))
    app.startPresetActivation(preset.dni, null)
    String token = app.presetWorkMap()[preset.dni].token
    app.presetVolumeResult(kitchen.confirm)

    when: 'a confirmation of an older activation and a check in time'
    app.presetVolumeResult(den.confirm + [token: 'older'])
    kitchen.calls.clear(); den.calls.clear()
    app.presetVolumeResult(den.confirm + [error: 'HTTP 408: connect timed out'])
    app.checkPresetVolumes([dni: preset.dni, token: token])

    then: 'only the silent speaker gets its volume again, with a warning'
    kitchen.calls.isEmpty()
    den.calls == ['presetLevel:5:unmute']
    app.logs.any { String line -> line.contains('sending the volume once more') && line.contains('HTTP 408') }

    when: 'it stays silent'
    app.checkPresetVolumes([dni: preset.dni, token: token, repeated: true])

    then: 'the preset ends without playback'
    app.presetWorkMap()[preset.dni] == null
    !groupingScheduled()
    kitchen.calls.isEmpty()
    String warning = app.logs.find { String line -> line.contains('was not completed') }
    warning.toLowerCase().contains('warn')

    and: 'the warning says which speaker, what was wanted, what it last reported and why each attempt failed'
    warning.contains("Preset 'Morning' was not completed: playback was not started")
    warning.contains('did not confirm volume 5; it last reported volume 45, muted')
    warning.contains('attempt 1: HTTP 408: connect timed out; attempt 2: no answer within 15 seconds')
    warning.contains('Confirmed: ')
  }

  def "the volume warning reports a last volume of #volume as #expected"() {
    given:
    den.attrs.volume = volume

    expect:
    app.describeUnconfirmedVolumes([volumesPending: ['RINCON_D']], config(volumes: [RINCON_D: 5]), app.buildRinconMap(), 1)
        .contains("it last reported volume ${expected}, muted")

    where:
    volume || expected
    0      || '0'
    0.0G   || '0.0'
    45     || '45'
    null   || 'unknown'
  }

  private String completionWarning() {
    return app.logs.find { String line -> line.contains('was not completed') }
  }

  def "the grouping warning names the speaker that is still grouped and why (#answer)"() {
    given: 'a solo preset, but the den is still grouped with the kitchen'
    store(config())
    app.presetWorkMap()[preset.dni] = [token: 't1', dni: preset.dni, phase: 'topology', startedAt: 1000L, playerIds: ['RINCON_K']]
    kitchen.attrs.groupPlayerIds = 'RINCON_K,RINCON_D'
    if(result != null) { app.playerGroupRequestResult([playerId: 'RINCON_D', error: result.error]) }
    if(result?.at != null) { app.appMemoryMap(app.GROUP_REQUEST_RESULTS_MEMORY_KEY)['RINCON_D'].at = result.at }

    when:
    app.presetAssemblyFinished([dni: preset.dni, token: 't1', confirmed: false])

    then:
    completionWarning().contains("Preset 'Morning' was not completed: playback was not started, because its speakers could not be grouped as configured. " +
        "RINCON_D (IP address unknown) should not be in this group but is still grouped with RINCON_K: ${answer}. Check that")

    where:
    result                                || answer
    [error: 'HTTP 408: No route to host'] || 'the request failed (HTTP 408: No route to host)'
    [error: null]                         || 'the speaker accepted the request, but Sonos did not report the change in time'
    [error: 'an older failure', at: 999L] || 'no answer to a grouping request was received from it'
    null                                  || 'no answer to a grouping request was received from it'
  }

  def "the grouping warning names a follower that did not join and a coordinator still led by another speaker"() {
    given:
    store(config(followerIds: ['RINCON_D']))
    app.playerGroupRequestResult([playerId: 'RINCON_D', error: 'HTTP 500: null, UPnP error 701'])
    kitchen.attrs.groupPlayerIds = 'RINCON_K'

    expect:
    app.describeGroupingFailure(preset, 'EXPLICIT', 0L).contains('RINCON_D (IP address unknown) did not join RINCON_K: the request failed (HTTP 500: null, UPnP error 701).')

    when:
    kitchen.attrs.groupCoordinatorId = 'RINCON_D'

    then:
    app.describeGroupingFailure(preset, 'EXPLICIT', 0L).startsWith('RINCON_K (IP address unknown) is still in the group led by RINCON_D: ')
  }

  def "a preset replaced by a newer grouping command says so instead of blaming a speaker"() {
    given:
    store(config())
    app.presetWorkMap()[preset.dni] = [token: 't1', dni: preset.dni, phase: 'topology', startedAt: 1L, playerIds: ['RINCON_K']]
    app.appMemoryMap(app.PENDING_GROUP_ASSEMBLIES_MEMORY_KEY)[preset.dni] = [token: 'a', presetToken: 't1', requiredPlayerIds: ['RINCON_K'], preservedPlayerIds: []]

    when:
    app.cancelPendingGroupAssemblies('another-group', ['RINCON_K'])
    List job = app.scheduled.find { List job -> job[1] == 'presetAssemblyFinished' }
    app.presetAssemblyFinished(job[2].data)

    then:
    completionWarning().contains('a newer grouping command for one of its speakers replaced it')
  }

  def "a preset that does not start playing in time says what was missing"() {
    given:
    store(config())
    app.presetWorkMap()[preset.dni] = [token: 't1', dni: preset.dni, phase: 'confirming', startedAt: 1L, playerIds: ['RINCON_K']]
    kitchen.attrs.putAll([groupPlayerIds: 'RINCON_K', transportStatus: 'stopped'])

    when:
    app.presetConfirmDeadline([dni: preset.dni, token: 't1'])

    then:
    completionWarning().contains("the favorite was sent to RINCON_K (IP address unknown), but it was not playing as configured within 24 seconds. " +
        "RINCON_K (IP address unknown) has not reported the preset's favorite (7) as its source. RINCON_K (IP address unknown) reports 'stopped' instead of playing.")
  }

  def "a delivered catalog rematches the preset coordinators only"() {
    given:
    store(config(followerIds: ['RINCON_D']))
    app.metaClass.getPresetDevices = { -> [preset] }

    when:
    app.resumePresetCatalogWaiters()

    then:
    kitchen.calls == ['rematch']
    den.calls.isEmpty()
  }

  def "preflight names a speaker without a player device"() {
    when:
    String reason = app.presetPreflightFailure(config(followerIds: ['RINCON_GONE']), app.buildRinconMap())

    then:
    reason.contains('no Sonos Advanced Player device')
  }

  def "the work of an edited preset is cancelled and a failure leaves no rollback"() {
    given:
    app.presetWorkMap()[preset.dni] = [token: 't1', dni: preset.dni, phase: 'catalog', queuedOff: true, playerIds: ['RINCON_K']]

    when:
    app.failPresetWork(preset.dni, 'stale', 'Morning', 'x')

    then: 'a stale token changes nothing'
    app.presetWorkMap()[preset.dni] != null

    when:
    app.failPresetWork(preset.dni, 't1', 'Morning', 'the catalog never loaded')

    then:
    app.presetWorkMap()[preset.dni] == null
    kitchen.calls.isEmpty()
    app.logs.any { String line -> line.contains('was not completed') }
  }

  def "an invalid stored preset is reported and never activated"() {
    given:
    preset.data[app.PRESET_CONFIG_DATA_KEY] = '{broken'

    when:
    app.startPresetActivation(preset.dni, 1L)

    then:
    app.presetWorkMap()[preset.dni] == null
    app.logs.any { String line -> line.contains('was not activated') }
  }

  def "a preset from a newer schema is reported instead of guessed at"() {
    given:
    store(config(v: 99))

    expect:
    app.loadPresetConfig(preset).valid == false
    app.loadPresetConfig(preset).errors[0].contains('newer version')
  }

  def "a preset Stop is remembered so a stale playing attribute is not trusted right after it"() {
    given:
    kitchen.attrs.groupPlayerIds = 'RINCON_K'
    store(config())
    app.capturePresetMatchEvents('APP-K', [[name: 'presetFavoriteIds', value: '7']])

    expect:
    !app.presetRecentlyStopped(kitchen)

    when:
    app.handlePresetOff(preset.dni)

    then:
    kitchen.calls == ['stop']
    app.presetRecentlyStopped(kitchen)
  }

  def "saving without a name change keeps a custom label, and a rename updates the label on the same device"() {
    given:
    preset.label = 'Kitchen Wake'
    store(config())
    preset.labels.clear()
    app.metaClass.presetCatalog = { String type -> [ready: true, records: [[id: '7', name: 'Jazz', imageUrl: '']]] }

    when:
    // The editor shows a custom label as the name, so an unrelated save submits that same name.
    Map same = app.savePreset([dni: preset.dni, name: 'Kitchen Wake', coordinatorId: 'RINCON_K', followerIds: [], sourceType: 'favorite', sourceId: '7'])

    then:
    same.ok
    same.dni == preset.dni
    preset.label == 'Kitchen Wake'
    preset.labels.isEmpty()

    when:
    Map renamed = app.savePreset([dni: preset.dni, name: 'Evening', coordinatorId: 'RINCON_K', followerIds: [], sourceType: 'favorite', sourceId: '7'])

    then:
    renamed.ok
    renamed.dni == preset.dni
    preset.labels == ['Sonos Preset - Evening']
  }

  private Integer evaluationJobs() {
    return app.scheduled.count { List job -> job[1] == 'evaluatePresetSwitches' }
  }

  def "a hub without presets schedules no preset evaluation per playback or topology change"() {
    given:
    List presetDevices = []
    app.metaClass.getPresetDevices = { -> presetDevices }
    app.metaClass.presetCatalog = { String type -> [ready: true, records: [[id: '7', name: 'Jazz', imageUrl: '']]] }
    app.scheduled.clear()

    when: 'nothing is known yet after a restart'
    app.capturePresetMatchEvents('APP-K', [[name: 'status', value: 'playing']])

    then:
    evaluationJobs() == 1

    when: 'an evaluation finds no presets'
    app.evaluatePresetSwitches()
    app.scheduled.clear()
    app.capturePresetMatchEvents('APP-K', [[name: 'status', value: 'paused']])
    app.capturePresetMatchEvents('APP-K', [[name: 'presetFavoriteIds', value: '7']])
    app.scheduleEvaluatePresets()

    then:
    evaluationJobs() == 0

    when: 'a preset is saved'
    Map saved = app.savePreset([dni: preset.dni, name: 'Morning', coordinatorId: 'RINCON_K', followerIds: [], sourceType: 'favorite', sourceId: '7'])
    presetDevices << preset
    app.scheduled.clear()
    app.capturePresetMatchEvents('APP-K', [[name: 'status', value: 'playing']])

    then: 'playback changes are evaluated again'
    saved.ok
    evaluationJobs() == 1
  }

  def "an evaluation that read the device list before a save does not record that no preset exists"() {
    given:
    app.metaClass.presetCatalog = { String type -> [ready: true, records: [[id: '7', name: 'Jazz', imageUrl: '']]] }
    // The save lands while the evaluation is between reading the (still empty) device list and recording the result.
    app.metaClass.getPresetDevices = { ->
      app.savePreset([dni: preset.dni, name: 'Morning', coordinatorId: 'RINCON_K', followerIds: [], sourceType: 'favorite', sourceId: '7'])
      return []
    }

    when:
    app.evaluatePresetSwitches()
    app.scheduled.clear()
    app.scheduleEvaluatePresets()

    then:
    evaluationJobs() == 1
  }

  def "saving a preset that was deleted directly never recreates it"() {
    given:
    app.metaClass.presetCatalog = { String type -> [ready: true, records: [[id: '7', name: 'Jazz', imageUrl: '']]] }

    when:
    Map result = app.savePreset([dni: '1-SonosPreset-gone', name: 'Morning', coordinatorId: 'RINCON_K', followerIds: [], sourceType: 'favorite', sourceId: '7'])

    then:
    !result.ok
    result.deleted
    app.addedChildProperties.isEmpty()
  }

  def "a source missing from a loaded catalog is rejected while an unready catalog is accepted"() {
    given:
    Boolean ready = true
    app.metaClass.presetCatalog = { String type -> [ready: ready, records: ready ? [[id: '7', name: 'Jazz', imageUrl: '']] : []] }
    Map request = [dni: preset.dni, name: 'Morning', coordinatorId: 'RINCON_K', followerIds: [], sourceType: 'favorite', sourceId: '99']
    store(config())

    expect:
    !app.savePreset(request).ok
    app.savePreset(request).errors[0].contains('no longer exists')

    when:
    ready = false

    then:
    app.savePreset(request).ok
  }

  def "an older On that lost the race to a newer command does not register work"() {
    given:
    store(config())
    // Off with sequence 2 has already been applied when On with sequence 1 reaches the work lock.
    app.applySequence("${preset.dni}:preset".toString(), 1L, 2L)

    when:
    app.startPresetActivation(preset.dni, 1L, 1L, 1L)

    then:
    app.presetWorkMap()[preset.dni] == null
  }

  def "an On older than an overlapping preset's work does not supersede it"() {
    given:
    store(config())
    app.appMemoryMap('presetArrival')['RINCON_K'] = 9L
    app.presetWorkMap()['other-preset'] = [token: 'newer', dni: 'other-preset', startedAt: 5000L, arrival: 9L, phase: 'preflight', queuedOff: false, playerIds: ['RINCON_K']]

    when:
    app.startPresetActivation(preset.dni, 1000L, null, null, 4L)

    then:
    app.presetWorkMap()['other-preset'].token == 'newer'
    app.presetWorkMap()[preset.dni] == null
  }

  def "a superseded activation does not start an assembly or cancel the newer one's"() {
    given:
    store(config())
    app.presetWorkMap()[preset.dni] = [token: 'newer', dni: preset.dni, phase: 'topology', queuedOff: false, playerIds: ['RINCON_K']]

    expect:
    app.startPresetAssembly(preset, 'older') == 'superseded'
  }

  def "finishing a preset assembly releases the player commands deferred behind it"() {
    given:
    app.atomicState[app.DEFERRED_PLAYER_COMMANDS_STATE_KEY] = [[command: 'play', playerDni: 'APP-K', assemblyToken: 'tok']]

    when:
    app.finishPendingGroupAssembly(preset.dni, [token: 'tok', presetToken: 't1'], true)

    then:
    app.atomicState[app.DEFERRED_PLAYER_COMMANDS_STATE_KEY]*.assemblyToken == [null]
    app.scheduled.any { it.toString().contains('presetAssemblyFinished') }
  }

  def "an Off that lost the race to a newer command does not queue onto the newer work"() {
    given:
    store(config())
    app.applySequence("${preset.dni}:preset".toString(), 1L, 5L)
    app.presetWorkMap()[preset.dni] = [token: 'newer', dni: preset.dni, phase: 'preflight', queuedOff: false, playerIds: ['RINCON_K']]

    when:
    app.handlePresetOff(preset.dni, 1L, 3L)

    then:
    app.presetWorkMap()[preset.dni].queuedOff == false
  }

  def "an On that arrived earlier than overlapping work by arrival order does not supersede it"() {
    given:
    store(config())
    app.appMemoryMap('presetArrival')['RINCON_K'] = 9L
    app.presetWorkMap()['other-preset'] = [token: 'newer', dni: 'other-preset', startedAt: 1L, arrival: 9L, phase: 'preflight', queuedOff: false, playerIds: ['RINCON_K']]

    when:
    app.startPresetActivation(preset.dni, 1000L, null, null, 4L)

    then:
    app.presetWorkMap()['other-preset'].token == 'newer'
    app.presetWorkMap()[preset.dni] == null
  }

  def "an older On does not replace a newer overlapping activation that already completed"() {
    given:
    store(config())
    app.appMemoryMap('presetArrival')['RINCON_K'] = 9L

    when:
    app.startPresetActivation(preset.dni, 1000L, null, null, 4L)

    then:
    app.presetWorkMap()[preset.dni] == null
  }
}
