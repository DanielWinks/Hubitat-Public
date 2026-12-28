package dwinks.hubitat.functional

import com.hubitat.app.ChildDeviceWrapper
import com.hubitat.hub.domain.Event
import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.ScriptLoader
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.util.XmlSlurper
import hubitat.scheduling.AsyncResponse
import org.apache.commons.lang3.StringEscapeUtils
import spock.lang.Shared
import spock.lang.Specification

class SonosAppPlayerDouble extends ChildDeviceWrapper {
  Long id = 101L
  Map<String, Object> settings = [:]
  List<Map> commands = []

  List<String> reads = []
  List<String> zgtElectionResults = []
  List<Long> zgtElectionRevisions = []
  List<Long> zgtReleaseRevisions = []
  Integer zgtReelectionRequests = 0
  // Order in which the app told players about an election, across every player double.
  static List<String> zgtCallOrder = Collections.synchronizedList([])

  void zgtElectionResult(String result, Long revision) {
    zgtElectionResults << result
    zgtElectionRevisions << revision
    zgtCallOrder << "result:${deviceNetworkId}".toString()
  }
  Integer zgtReleases = 0
  void releaseZgtOwnership(Long revision) {
    zgtReleases++
    zgtReleaseRevisions << revision
    zgtCallOrder << "release:${deviceNetworkId}".toString()
  }
  void reevaluateZgtElection() { zgtReelectionRequests++ }
  void stop() { commands << [name: 'stop'] }
  Integer avtSnapshotResends = 0
  void resendAvtSnapshot() { avtSnapshotResends++ }
  List<List<String>> clearedAvtSentValues = []
  void clearAvtSentValues(List<String> names) { clearedAvtSentValues << new ArrayList<String>(names) }
  Boolean transportDeclared = true
  Integer schemaChecks = 0
  Boolean hasAttribute(String name) { schemaChecks++; return name == 'transportURI' && transportDeclared }
  Integer codeRevisionMigrations = 0
  void applyCodeRevisionMigration() { codeRevisionMigrations++ }

  Integer getAnnouncementVolume(BigDecimal requested, Boolean useGroupVolume) {
    assert useGroupVolume
    return requested == -1G ? 0 : ((requested ?: currentValues.groupVolume) as Integer) + 4
  }

  void componentLoadStreamUrlLocal(String uri, BigDecimal volume, Boolean restoreVolume) {
    commands << [name: 'trackStream', args: [uri, volume, restoreVolume]]
  }

  void componentPlayHighPriorityTrackLocal(String uri, BigDecimal volume) { commands << [name: 'highPriorityTrack', args: [uri, volume]] }
  void componentPlayStreamWithRestoreLocal(String uri, Integer duration, BigDecimal volume) {
    commands << [name: 'streamWithRestore', args: [uri, duration, volume]]
  }

  void componentPlayTextNoRestoreLocal(String text, BigDecimal volume, String voice) {
    commands << [name: 'textNoRestore', args: [text, volume, voice]]
  }

  void devicePlayText(String text, BigDecimal volume = null, String voice = null, String commandKey = 'speak') {
    commands << [name: 'devicePlayText', args: [text, volume, voice, commandKey]]
  }

  void devicePlayTrackWithRestore(String uri, BigDecimal volume = null, String commandKey = 'playTrackAndRestore') {
    commands << [name: 'devicePlayTrackWithRestore', args: [uri, volume, commandKey]]
  }

  Object getSetting(String name) { reads << "getSetting:${name}".toString(); return settings[name] }
  Object currentValue(String n, boolean skipCache = false) { reads << "currentValue:${n}".toString(); return currentValues[n] }
  void setGroupVolume(BigDecimal level, BigDecimal duration = null) { commands << [name: 'setGroupVolume', level: level] }
  void setLevel(BigDecimal level) { commands << [name: 'setLevel', level: level] }
  List<Map> controlSyncs = []
  Integer preferenceRefreshes = 0
  void sendPlayerPreferencesToParent() { preferenceRefreshes++ }
  void syncControlChildren(Map values) { controlSyncs << new LinkedHashMap(values) }
  List<Map> batteryUpdates = []
  void updateBatteryStatus(Map values) { batteryUpdates << new LinkedHashMap(values) }

  Map favoritesMap = [:]
  Map playlistsMap = [:]
  List<String> acknowledgedParentRequests = []
  List<String> refreshedPlaybackUpdates = []
  List<Map> startupCalls = []
  Boolean startupBusyValue = false
  Closure<Boolean> topologyApplyHook

  void startupSubscribeZgt(String token) { startupCalls << [phase: 'zgt', token: token] }
  void startupFullInit(String token, Boolean onlyIfIdle = false) { startupCalls << [phase: 'full', token: token, onlyIfIdle: onlyIfIdle] }
  void startupRefreshCatalogs(String token) { startupCalls << [phase: 'catalogs', token: token] }
  Boolean startupBusy() { return startupBusyValue }
  Boolean startupOwnsZgtValue = true
  Boolean startupOwnsZgt() { return startupOwnsZgtValue }
  Closure startupResponsiveHook = null
  Integer startupResponsiveCalls = 0
  Boolean startupResponsive() { startupResponsiveCalls++; startupResponsiveHook?.call(); return true }
  Boolean playerSetUpValue = true
  Boolean playerSetUpThisLoad() { return playerSetUpValue }
  List<Boolean> provisioningCalls = []
  void provisioningDataChanged(Boolean endpointChanged) { provisioningCalls << endpointChanged }
  List<Map> loggingOverrides = []
  void setLoggingOverride(Map override) { loggingOverrides << override }

  Map<String, Object> emittedAttributes() {
    return events.findAll { Map event -> event?.name != null }.collectEntries { Map event ->
      [(event.name.toString()): event.value]
    }
  }

  void mute() { commands << [name: 'mute'] }
  void unmute() { commands << [name: 'unmute'] }

  void acknowledgeParentCommand(String requestId) { acknowledgedParentRequests << requestId }
  void playerCreateGroup(List<String> playerIds, String musicContextGroupId = null) {
    commands << [name: 'playerCreateGroup', playerIds: playerIds, musicContextGroupId: musicContextGroupId]
  }

  void playerCreateGroupRequest(String requestJson) {
    Map request = (Map)new JsonSlurper().parseText(requestJson)
    List args = (List)request.args
    playerCreateGroup((List<String>)args[0], args.size() > 1 ? args[1]?.toString() : null)
  }

  void playerModifyGroupMembers(List<String> playerIdsToAdd = [], List<String> playerIdsToRemove = [],
      Map<String, Map> expectedTopology = null) {
    Map command = [name: 'playerModifyGroupMembers', add: playerIdsToAdd, remove: playerIdsToRemove]
    if(expectedTopology != null) { command.expectedTopology = expectedTopology }
    commands << command
  }

  void playerModifyGroupMembersRequest(String requestJson) {
    Map request = (Map)new JsonSlurper().parseText(requestJson)
    List args = (List)request.args
    playerModifyGroupMembers((List<String>)args[0], (List<String>)args[1],
        args.size() > 2 ? (Map<String, Map>)args[2] : null)
  }

  void playerGetGroupsFull() {
    commands << [name: 'playerGetGroupsFull']
  }

  void playerLoadAudioClip(String uri, BigDecimal volume, Integer duration, String correlationId,
      Boolean chimeBeforeTTS = false, Boolean applyTtsBoost = false) {
    commands << [name: 'playerLoadAudioClip', uri: uri, volume: volume,
      duration: duration, correlationId: correlationId, chimeBeforeTTS: chimeBeforeTTS,
      applyTtsBoost: applyTtsBoost]
  }

  void playerLoadAudioClipHighPriority(String uri, BigDecimal volume, String correlationId,
      Integer duration, Boolean chimeBeforeTTS = false, Boolean applyTtsBoost = false) {
    commands << [name: 'playerLoadAudioClipHighPriority', uri: uri, volume: volume,
      correlationId: correlationId, duration: duration, chimeBeforeTTS: chimeBeforeTTS,
      applyTtsBoost: applyTtsBoost]
  }

  void playerPlayGroupAnnouncementStream(String uri, BigDecimal volume, String correlationId,
      Boolean applyTtsBoost = true) {
    commands << [name: 'playerPlayGroupAnnouncementStream', uri: uri, volume: volume,
      correlationId: correlationId, applyTtsBoost: applyTtsBoost]
  }

  void restoreGroupAnnouncementPlayback(String correlationId) {
    commands << [name: 'restoreGroupAnnouncementPlayback', correlationId: correlationId]
  }

  void registerGroupTopologyOperation(String operationId, String requestId = null) {
    commands << [name: 'registerGroupTopologyOperation', operationId: operationId, requestId: requestId]
  }
  void clearGroupTopologyOperation(String operationId = null) {
    commands << [name: 'clearGroupTopologyOperation', operationId: operationId]
  }

  void getPlaybackStatus() { commands << [name: 'getPlaybackStatus'] }
  void getPlaybackMetadataStatus() { commands << [name: 'getPlaybackMetadataStatus'] }
  void applyRefreshedPlaybackState(String json) { refreshedPlaybackUpdates << json }
  void applyStateBatch(String json) { refreshedPlaybackUpdates << json }
  void updateBatchPlaybackState(String json) { refreshedPlaybackUpdates << json }
  void playerPlay() { commands << [name: 'playerPlay'] }
  void play() { commands << [name: 'play'] }
  void devicePlayTrack(String uri, BigDecimal volume) { commands << [name: 'devicePlayTrack', uri: uri] }
  void setTrack(String uri) { commands << [name: 'setTrack', uri: uri] }
  Map getFavoritesMap() { return favoritesMap }
  Map getPlaylistsMap() { return playlistsMap }
  void getFavorites() { commands << [name: 'getFavorites'] }
  void getPlaylists() { commands << [name: 'getPlaylists'] }
  void loadFavorite(String favoriteId = null) { commands << [name: 'loadFavorite', favoriteId: favoriteId] }
  void loadFavoriteFull(String favoriteId, String repeatMode, String queueMode,
      String shuffleMode, String autoPlay, String crossfadeMode) {
    commands << [name: 'loadFavoriteFull', favoriteId: favoriteId, repeatMode: repeatMode,
      queueMode: queueMode, shuffleMode: shuffleMode, autoPlay: autoPlay,
      crossfadeMode: crossfadeMode]
  }
  void loadPlaylist(String playlistId) { commands << [name: 'loadPlaylist', playlistId: playlistId] }
  void loadPlaylistFull(String playlistId, String repeatMode, String queueMode,
      String shuffleMode, String autoPlay, String crossfadeMode) {
    commands << [name: 'loadPlaylistFull', playlistId: playlistId, repeatMode: repeatMode,
      queueMode: queueMode, shuffleMode: shuffleMode, autoPlay: autoPlay, crossfadeMode: crossfadeMode]
  }
  Boolean applyAppHouseholdTopology(String json) {
    currentValues.householdTopology = json
    return topologyApplyHook == null || topologyApplyHook.call(json) == true
  }
}

class SonosAppGroupDouble extends ChildDeviceWrapper {
  Long id = 201L
  List<String> reads = []
  Object currentValue(String n, boolean skipCache = false) { reads << "currentValue:${n}".toString(); return currentValues[n] }
  Object getSetting(String name) { reads << "getSetting:${name}".toString(); return updatedSettings[name] }
  List<Map> pendingGroupRequestPoll = []

  List<Map> drainPendingGroupRequestsForPoll() {
    List<Map> batch = []
    batch.addAll(pendingGroupRequestPoll)
    pendingGroupRequestPoll.clear()
    return batch
  }
  List<String> refreshedPlaybackUpdates = []
  List<Map> voiceUpdates = []
  List<String> acknowledgedGroupRequests = []
  Integer codeRevisionMigrations = 0
  void applyCodeRevisionMigration() { codeRevisionMigrations++ }

  Map<String, Object> emittedAttributes() {
    return events.findAll { Map event -> event?.name != null }.collectEntries { Map event ->
      [(event.name.toString()): event.value]
    }
  }

  void acknowledgeGroupCommand(String requestId) { acknowledgedGroupRequests << requestId }

  void updateTTSVoiceCache(List<String> names, String defaultVoice) {
    voiceUpdates << [names: names, defaultVoice: defaultVoice]
  }

  void applyRefreshedPlaybackState(String json) {
    refreshedPlaybackUpdates << json
  }

  void applyStateBatch(String json) {
    refreshedPlaybackUpdates << json
  }

  void updateBatchPlaybackState(String json) {
    refreshedPlaybackUpdates << json
  }

  void applyAppHouseholdTopology(String json) { refreshedPlaybackUpdates << json }
}

/** An existing player device that records what the app tells the driver after changing its data. */
class RecordingDiscoveryApp extends dwinks.hubitat.stubs.MockInstalledApp {
  Integer endpointRefreshes = 0
  void endpointChecksChanged() { endpointRefreshes++ }
}

class RecordingPlayerDevice extends dwinks.hubitat.stubs.MockDevice {
  List<Boolean> provisioningCalls = []
  Integer initializeCalls = 0
  void initialize() { initializeCalls++ }
  void provisioningDataChanged(Boolean endpointChanged) { provisioningCalls << endpointChanged }
}

class SonosAdvancedAppSpec extends Specification {

  @Shared File appFile = new File('../Apps/SonosAdvancedApp.groovy')
  @Shared Class<? extends HubitatScriptHarness> appScriptClass

  HubitatScriptHarness appScript
  SonosAppGroupDouble group
  SonosAppPlayerDouble coordinator
  SonosAppPlayerDouble follower
  SonosAppPlayerDouble extra
  Long topologyObservationSequence = 0L
  Long rcObservationSequence = 0L

  def setupSpec() {
    assert appFile.exists(), "Could not find ${appFile.absolutePath}"
    appScriptClass = ScriptLoader.compile(appFile, new File('../Libraries'), true)
  }

  static final List<String> NEW_CALLBACKS = ['applyPlayerAttributeUpdateCallback', 'groupAnnouncementProgressCallback',
    'processUpnpNotificationCallback', 'groupTopologyOperationEventHandler', 'applyAvtCallback', 'applyRcCallback',
    'recalculateVolumeStateCallback', 'publishGroupRenderingCallback', 'deliverCatalogSnapshot',
    'deliverFavoritesCatalogSnapshot', 'deliverPlaylistsCatalogSnapshot',
    'processPlayerCommandRequest', 'processGroupCommandRequest', 'refreshPlayerPolicyCallback',
    'completePlayerAudioClipCallback', 'dispatchNextPlayerAudioClipsCallback',
    'startupSequencerCallback', 'startupLagProbe', 'startupZgtPayloadCallback', 'startupZgtTimeout',
    'startupZgtQuietTimeout', 'startupPlayerAckTimeout', 'startupCatalogTimeout', 'startupReleaseZgtOwnerCallback']

  /** Run the recorded runInMillis callbacks (and any they schedule) in submission order, as the hub would. */
  void runScheduledCallbacks(Collection<String> only = NEW_CALLBACKS) {
    int guard = 0
    while(guard++ < 200) {
      List job = appScript.scheduled.find { List j -> only.contains(j[1]) }
      if(job == null) { return }
      appScript.scheduled.remove(job)
      Map opts = job[2] instanceof Map ? (Map)job[2] : [:]
      if(opts.data != null) { appScript."${job[1]}"(opts.data) } else { appScript."${job[1]}"() }
    }
  }

  def setup() {
    appScript = ScriptLoader.instantiate(appScriptClass)
    appScript.settings = [logEnable: true, debugLogEnable: true, traceLogEnable: true]
    appScript.logs.clear()
    appScript.events.clear()
    appScript.scheduled.clear()
    appScript.pageHrefs.clear()
    appScript.state.clear()
    appScript.resetAppRuntimeMemory()
    // Existing specs run against an installation whose current code revision is already migrated.
    appScript.state.codeRevisionApplied = appScript.CODE_REVISION
    topologyObservationSequence = 0L
    rcObservationSequence = 0L
    SonosAppPlayerDouble.zgtCallOrder.clear()

    group = new SonosAppGroupDouble(deviceNetworkId: 'GROUP-DNI', displayName: 'Test Group', label: 'Test Group')
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW'
    coordinator = createPlayer('RINCON_COORD', 'GROUP-1', 'RINCON_COORD', 'RINCON_COORD,RINCON_FOLLOW', true)
    follower = createPlayer('RINCON_FOLLOW', 'GROUP-1', 'RINCON_COORD', 'RINCON_COORD,RINCON_FOLLOW', false)
    extra = createPlayer('RINCON_EXTRA', 'GROUP-1', 'RINCON_COORD', 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA', false)

    appScript.children = [group, coordinator, follower, extra]
    appScript.app.children = appScript.children
    // As on the hub, the app's sendEvent(dni, map) updates the child with that network ID.
    appScript.childEventSink = { Object dni, Map event ->
      appScript.children.find { Object child -> child.deviceNetworkId == dni }?.sendEvent(new LinkedHashMap(event))
    }
    // Topology tests assume the coordinator is the elected ZGT subscriber. Election tests start from an empty
    // election through clearZgtElection().
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: appScript.now(), deviceIp: null, lastPayloadAt: appScript.now()]
  }

  private void clearZgtElection() {
    appScript.atomicState.remove('readyForZgt')
    assert appScript.atomicState.readyForZgt == null
  }

  /**
   * Seed live topology the only way the hub delivers it: an accepted ZGT payload. groups maps each coordinator to
   * its comma-separated member ids (the coordinator may be listed or not). Returns after the publish callback.
   */
  private void reportZgt(Map<String, String> groups, Boolean publish = true) {
    Map<String, List<String>> followers = [:]
    Map<String, String> names = [:]
    groups.each { String coordinatorId, String members ->
      followers[coordinatorId] = (members ?: '').tokenize(',')*.trim().findAll { String id -> id && id != coordinatorId }
      names["${coordinatorId}:1".toString()] = coordinatorId
    }
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, followersByCoordinator: followers, groupNamesById: names])
    if(publish) { runScheduledCallbacks(['publishZgtPlayerAttributes']) }
  }

  def "children receive no logging override until the app's override is on"() {
    expect:
    appScript.childLoggingOverride() == [:]

    when:
    appScript.settings.logLevel = 'trace'
    appScript.settings.logExecutionTimers = true
    appScript.settings.overrideChildLogging = true

    then:
    appScript.childLoggingOverride() == [level: 'trace', executionTimers: true, upnpPayloads: false]
  }

  def "the logging override reaches every Sonos Advanced child device and never changes their settings"() {
    given:
    appScript.settings.logLevel = 'diagnostic'
    appScript.settings.overrideChildLogging = true
    coordinator.typeName = 'Sonos Advanced Player'
    follower.typeName = 'Sonos Advanced Player'
    extra.typeName = 'Generic Component Switch'
    coordinator.updatedSettings.logLevel = 'info'

    when:
    appScript.pushChildLoggingOverride()

    then:
    coordinator.loggingOverrides == [[level: 'diagnostic', executionTimers: false, upnpPayloads: false]]
    follower.loggingOverrides.size() == 1
    extra.loggingOverrides.isEmpty()
    coordinator.updatedSettings.logLevel == 'info'

    when: 'the override is switched off'
    appScript.settings.overrideChildLogging = false
    appScript.pushChildLoggingOverride()

    then:
    coordinator.loggingOverrides.last() == [:]
  }

  def "a level change while the override is on is pushed to the children"() {
    given:
    appScript.state.logLevel = 'info'
    appScript.settings.logLevel = 'debug'
    appScript.settings.overrideChildLogging = true
    appScript.scheduled.clear()

    when:
    appScript.applyLogLevelChange()

    then:
    appScript.scheduled.any { List job -> job[1] == 'pushChildLoggingOverride' }
  }

  def "app execution timers log only when enabled"() {
    given:
    appScript.settings.logLevel = 'info'

    when:
    appScript.timedExecution('appStepA') { 1 }
    appScript.settings.logExecutionTimers = true
    appScript.timedExecution('appStepB') { 1 }

    then:
    !appScript.logs.any { String line -> line.contains('[timer] appStepA') }
    appScript.logs.any { String line -> line.contains('[timer] appStepB took') }
  }

  def "orphan pruning removes the retired last sent child state cache"() {
    given:
    appScript.state.lastSentChildState = ['GROUP-DNI': [status: 'playing']]

    when:
    Map result = appScript.pruneOrphanedAppPersistence()

    then:
    result.stateRemoved.contains('lastSentChildState')
    !appScript.state.containsKey('lastSentChildState')
  }

  def "ZGT election request is answered from a scheduled delivery, never inline"() {
    given:
    clearZgtElection()

    when:
    appScript.playerAppRequestHandler([channel: 'playerAppRequest', action: 'requestZgtElection',
      sourceDni: coordinator.deviceNetworkId, requestId: 'zgt-1', args: [:]])

    then:
    coordinator.zgtElectionResults.isEmpty()
    appScript.scheduled.any { List job -> job[1] == 'deliverZgtElection' }

    when:
    Map data = appScript.scheduled.find { List job -> job[1] == 'deliverZgtElection' }[2].data
    appScript.deliverZgtElection(data)

    then:
    coordinator.zgtElectionResults == ['proceed']
    coordinator.zgtElectionRevisions == [appScript.atomicState.readyForZgt.electedAt]
  }

  def "first player reporting ready wins ZGT subscription and winner can retry"() {
    given:
    clearZgtElection()

    expect:
    appScript.readyForZgt(coordinator.deviceNetworkId) == 'proceed'
    appScript.readyForZgt(follower.deviceNetworkId) == 'wait'
    appScript.readyForZgt(coordinator.deviceNetworkId) == 'proceed'
    appScript.atomicState.readyForZgt.dni == coordinator.deviceNetworkId
    appScript.atomicState.readyForZgt.electedAt instanceof Long
  }

  def "ZGT subscriber is re-elected after the winner is deleted"() {
    given:
    appScript.readyForZgt(coordinator.deviceNetworkId)

    when:
    appScript.children.remove(coordinator)
    appScript.app.children = appScript.children
    Boolean evicted = appScript.evictZgtSubscriber(coordinator.deviceNetworkId, 'player deleted')
    runScheduledCallbacks(['requestZgtReelection'])

    then:
    evicted
    appScript.atomicState.readyForZgt == null
    follower.zgtReelectionRequests == 1
    appScript.readyForZgt(follower.deviceNetworkId) == 'proceed'
  }

  def "ZGT subscriber is evicted when the winner reports offline"() {
    given:
    appScript.readyForZgt(coordinator.deviceNetworkId)

    when:
    appScript.playerAppRequestHandler([channel: 'playerAppRequest', action: 'reportPlayerOffline',
      sourceDni: coordinator.deviceNetworkId, requestId: 'off-1', args: [:]])
    runScheduledCallbacks(['requestZgtReelection'])

    then:
    appScript.atomicState.readyForZgt == null
    coordinator.zgtReelectionRequests == 0
    follower.zgtReelectionRequests == 1
    appScript.readyForZgt(follower.deviceNetworkId) == 'proceed'
    appScript.readyForZgt(coordinator.deviceNetworkId) == 'wait'
  }

  def "ZGT winner that never sends a payload is replaced after the election window"() {
    given:
    appScript.atomicState.remove('readyForZgt')
    appScript.readyForZgt(coordinator.deviceNetworkId)
    appScript.atomicState.readyForZgt = appScript.atomicState.readyForZgt + [electedAt: appScript.now() - 400000L]

    when:
    appScript.checkZgtElectionPayload()
    runScheduledCallbacks(['requestZgtReelection'])

    then:
    appScript.atomicState.readyForZgt == null
    follower.zgtReelectionRequests == 1
    appScript.readyForZgt(follower.deviceNetworkId) == 'proceed'
  }

  def "ZGT winner that delivered a payload is not evicted by the election window"() {
    given:
    appScript.readyForZgt(coordinator.deviceNetworkId)
    appScript.recordZgtPayloadDelivery(coordinator.deviceNetworkId)
    appScript.atomicState.readyForZgt = appScript.atomicState.readyForZgt + [electedAt: appScript.now() - 400000L]

    when:
    appScript.checkZgtElectionPayload()

    then:
    appScript.readyForZgt(follower.deviceNetworkId) == 'wait'
    appScript.readyForZgt(coordinator.deviceNetworkId) == 'proceed'
  }

  def "ZGT winner whose IP changed is replaced by the next requester"() {
    given:
    appScript.atomicState.remove('readyForZgt')
    coordinator.dataValues.deviceIp = '192.168.1.10'
    appScript.readyForZgt(coordinator.deviceNetworkId)

    when:
    coordinator.dataValues.deviceIp = '192.168.1.99'

    then:
    appScript.readyForZgt(follower.deviceNetworkId) == 'proceed'
  }

  def "legacy list-shaped election keeps its first entry as winner"() {
    given:
    appScript.atomicState.readyForZgt = [coordinator.deviceNetworkId, follower.deviceNetworkId]
    appScript.appMemory().put('zgtElectionSession', true)

    expect:
    appScript.readyForZgt(follower.deviceNetworkId) == 'wait'
    appScript.readyForZgt(coordinator.deviceNetworkId) == 'proceed'
  }

  def "player and group preference snapshots are stored by child DNI and used by app operations"() {
    given:
    coordinator.settings.disableAlbumArtEvents = false
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [
      disableAlbumArtEvents: true,
      disableArtistAlbumTrackEvents: true,
      disableTrackDataEvents: true,
      enableTrackPositionUpdates: true,
      includeTrackDataMetaData: true,
      chimeBeforeHighPriorityTTS: true,
      chimeBeforeStandardPriorityTTS: false,
      ttsBoostAmount: 15
    ]])
    appScript.groupPreferencesUpdated([deviceDni: group.deviceNetworkId, preferences: [
      chimeBeforeStandardPriorityTTS: true,
      chimeBeforeHighPriorityTTS: false,
      disableAlbumArtEvents: false,
      enableTrackPositionUpdates: true
    ]])

    expect:
    appScript.atomicState.playerPreferencesByDni[coordinator.deviceNetworkId].ttsBoostAmount == 15
    appScript.atomicState.playerPreferencesByDni[coordinator.deviceNetworkId].includeTrackDataMetaData == true
    appScript.atomicState.groupPreferencesByDni[group.deviceNetworkId].chimeBeforeStandardPriorityTTS == true
    appScript.isAlbumArtEventsDisabled(coordinator)
    !appScript.isAlbumArtEventsDisabled(group)
    appScript.isPlayerTrackPositionUpdatesEnabled(coordinator)
    appScript.isGroupTrackPositionUpdatesEnabled(group)
    appScript.isPlayerAttributeDisabled(coordinator, 'trackData')
    appScript.isPlayerAttributeDisabled(coordinator, 'currentArtistName')
    !appScript.isPlayerAttributeDisabled(follower, 'currentTrackName')
  }

  // ---------------------------------------------------------------------------
  // Child -> app contract: direct calls, one deferred callback, order from [epoch, sequence]
  // ---------------------------------------------------------------------------

  def "accept gate drops an older sequence, accepts a new epoch, and starts empty after an app restart"() {
    expect: 'first arrival on a stream is accepted'
    appScript.acceptSequence('s:1', 100L, 5L)

    and: 'an equal or older sequence in the same epoch is dropped'
    !appScript.acceptSequence('s:1', 100L, 5L)
    !appScript.acceptSequence('s:1', 100L, 4L)
    appScript.acceptSequence('s:1', 100L, 6L)

    and: 'a new epoch (driver reload) resets the stream even with a lower sequence'
    appScript.acceptSequence('s:1', 101L, 1L)
    !appScript.acceptSequence('s:1', 101L, 1L)

    and: 'streams are independent and unstamped payloads always pass'
    appScript.acceptSequence('s:2', 100L, 1L)
    appScript.acceptSequence('s:1', null, null)

    when: 'the app restarts, so the marks are gone'
    appScript.resetAppRuntimeMemory()

    then:
    appScript.acceptSequence('s:1', 101L, 1L)
  }

  def "apply gate lets an equal sequence through but drops a callback older than the last applied one"() {
    expect:
    appScript.applySequence('a:1', 7L, 10L)
    appScript.applySequence('a:1', 7L, 10L)
    !appScript.applySequence('a:1', 7L, 9L)
    appScript.applySequence('a:1', 7L, 11L)
    appScript.applySequence('a:1', 8L, 1L)
  }

  def "partial attribute updates are ordered per attribute so a late delta cannot drop a name a newer one did not carry"() {
    given:
    appScript.playerAttributeUpdate([playerDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      attributes: [customOne: 'Old']])
    appScript.playerAttributeUpdate([playerDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 2L,
      attributes: [customTwo: 'Newer']])
    List<Map> jobs = appScript.scheduled.findAll { List job -> job[1] == 'applyPlayerAttributeUpdateCallback' }

    expect: 'entry points only schedule; nothing was written to the child'
    jobs.size() == 2
    coordinator.events.isEmpty()

    when: 'the callbacks run out of order'
    appScript.applyPlayerAttributeUpdateCallback(jobs[1][2].data)
    appScript.applyPlayerAttributeUpdateCallback(jobs[0][2].data)

    then: 'both attributes are applied because they are different names'
    coordinator.emittedAttributes().customTwo == 'Newer'
    coordinator.emittedAttributes().customOne == 'Old'

    when: 'an older value for an already-applied name arrives late'
    coordinator.events.clear()
    appScript.applyPlayerAttributeUpdateCallback([playerDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 0L,
      attributes: [customOne: 'Stale']])

    then:
    coordinator.events.isEmpty()
  }

  def "a stale attribute report is dropped at the entry point before anything is scheduled"() {
    given:
    appScript.playerAttributeUpdate([playerDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 5L, attributes: [customOne: 'New']])
    appScript.scheduled.clear()

    when:
    appScript.playerAttributeUpdate([playerDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 4L, attributes: [customOne: 'Old']])

    then:
    appScript.scheduled.isEmpty()
  }

  def "announcement phases are accepted once per stream and handled from a callback"() {
    when:
    appScript.groupAnnouncementProgress('corr-1', 'PLAYING', [epoch: 9L, sequence: 2L, correlationId: 'corr-1'], coordinator.deviceNetworkId)
    appScript.groupAnnouncementProgress('corr-1', 'PLAYING', [epoch: 9L, sequence: 1L, correlationId: 'corr-1'], coordinator.deviceNetworkId)

    then: 'the older phase from the same driver is dropped'
    appScript.scheduled.count { List job -> job[1] == 'groupAnnouncementProgressCallback' } == 1
    appScript.scheduled.find { List job -> job[1] == 'groupAnnouncementProgressCallback' }[2].overwrite == false
  }

  def "a late callback with an older sequence cannot apply after a newer one"() {
    given:
    List<Map> handled = []
    appScript.metaClass.handleGroupAnnouncementProgress = { ChildDeviceWrapper player, Map payload -> handled << payload }
    Map newer = [correlationId: 'c', phase: 'B', dni: coordinator.deviceNetworkId, payload: [phase: 'B'], epoch: 3L, sequence: 2L]
    Map older = [correlationId: 'c', phase: 'A', dni: coordinator.deviceNetworkId, payload: [phase: 'A'], epoch: 3L, sequence: 1L]

    when:
    appScript.groupAnnouncementProgressCallback(newer)
    appScript.groupAnnouncementProgressCallback(older)

    then:
    handled*.phase == ['B']
  }

  def "AlarmClock notifications are accepted once and processed from a callback"() {
    given:
    appScript.metaClass.processUpnpNotification = { Map notification -> }

    when:
    appScript.putPlayerUpnpEvents([service: 'AlarmClock', sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 3L, values: [TimeZone: 'x']])
    appScript.putPlayerUpnpEvents([service: 'AlarmClock', sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 2L, values: [TimeZone: 'y']])

    then:
    appScript.scheduled.count { List job -> job[1] == 'processUpnpNotificationCallback' } == 1
    !appScript.scheduled.any { List job -> job[1] == 'drainUpnpNotificationQueue' }
  }

  def "AVT deltas are cached and applied per event name with accept and apply gates"() {
    given:
    appScript.putAvtEvents('DNI-A', [[name: 'status', value: 'playing']], 1L, 1L)
    appScript.putAvtEvents('DNI-A', [[name: 'trackName', value: 'Song']], 1L, 2L)
    appScript.putAvtEvents('DNI-A', [[name: 'status', value: 'stale']], 1L, 0L)

    expect: 'the stale status delta never reached the cache or a callback'
    appScript.getStoredAvtEvents('DNI-A').collectEntries { [(it.name): it.value] } == [status: 'playing', trackName: 'Song']
    appScript.scheduled.count { List job -> job[1] == 'applyAvtCallback' } == 2
    appScript.state.avtEventsByDni == null
  }

  def "mixed report batches skip invalid and stale entries without dropping later values"() {
    given:
    String dni = coordinator.deviceNetworkId
    Map volume = [name: 'volume', value: 0]
    appScript.putAvtEvents(dni, [[name: 'status', value: 'playing']], 1L, 3L)
    appScript.putRcEvents(dni, [[name: 'mute', value: 'muted']], 1L, 3L)

    when:
    appScript.putAvtEvents(dni, [null, [name: 'status', value: 'old'], [name: 'missing'],
        [name: 'trackName', value: null], [name: 'artist', value: 'new']], 1L, 2L)
    appScript.putRcEvents(dni, [null, [name: 'mute', value: 'unmuted'], [name: 'bass', value: null],
        volume, [name: 'level', value: 0]], 1L, 2L)
    volume.value = 42

    then:
    appScript.scheduled.findAll { it[1] == 'applyAvtCallback' }*.getAt(2)*.data*.events.last() ==
        [[name: 'trackName', value: null], [name: 'artist', value: 'new']]
    appScript.scheduled.findAll { it[1] == 'applyRcCallback' }*.getAt(2)*.data*.events.last() ==
        [[name: 'volume', value: 0], [name: 'level', value: 0]]
  }

  def "group topology operation updates are accepted once and processed from a callback"() {
    when:
    appScript.playerGroupTopologyOperationUpdate([operationId: 'op', playerId: 'RINCON_COORD', event: 'groups', epoch: 2L, sequence: 4L])
    appScript.playerGroupTopologyOperationUpdate([operationId: 'op', playerId: 'RINCON_COORD', event: 'groups', epoch: 2L, sequence: 3L])

    then:
    appScript.scheduled.count { List job -> job[1] == 'groupTopologyOperationEventHandler' } == 1
    !appScript.scheduled.any { List job -> job[1] == 'drainPlayerGroupTopologyEvents' }
  }

  def "ZGT payloads from a stale sequence are ignored without storing them"() {
    given:
    Closure payload = { Long seq, String name -> [sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: seq,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': name]] }

    when:
    appScript.setZgtPayload(payload(2L, 'Newer'))
    appScript.setZgtPayload(payload(1L, 'Older'))

    then:
    appScript.atomicState.zgtPayload.groupNamesById == ['RINCON_COORD:1': 'Newer']
  }

  def "RC events are ordered per name, published by DNI from a callback, and never touch a child inline"() {
    when:
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'volume', value: 30], [name: 'level', value: 30]], 4L, 2L)
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'volume', value: 10], [name: 'level', value: 10]], 4L, 1L)
    appScript.playerAppRequest([version: 1, channel: 'playerAppRequest', action: 'groupRendering', sourceDni: coordinator.deviceNetworkId,
      requestId: 'g1', epoch: 4L, sequence: 3L, args: [groupVolume: 44]])

    then: 'the older report was dropped at the entry point and nothing was written inline'
    appScript.scheduled.count { List job -> job[1] == 'applyRcCallback' } == 1
    appScript.scheduled.count { List job -> job[1] == 'publishGroupRenderingCallback' } == 1
    coordinator.events.isEmpty()
    appScript.childEvents.isEmpty()

    when:
    runScheduledCallbacks(['applyRcCallback'])

    then:
    childEventsFor(coordinator.deviceNetworkId).findAll { Map event -> event.name == 'volume' }*.value == [30]
    childEventsFor(coordinator.deviceNetworkId).findAll { Map event -> event.name == 'level' }*.value == [30]
    appScript.getPlayerReadings()['RINCON_COORD'].volume == 30
  }

  def "an RC callback that was accepted first but runs late cannot overwrite a newer applied value"() {
    given:
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'volume', value: 10]], 4L, 1L)
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'volume', value: 30]], 4L, 2L)
    List<Map> jobs = appScript.scheduled.findAll { List job -> job[1] == 'applyRcCallback' }.collect { List job -> (Map)job[2].data }

    when: 'the callbacks run in reverse order'
    appScript.applyRcCallback(jobs[1])
    appScript.applyRcCallback(jobs[0])

    then:
    childEventsFor(coordinator.deviceNetworkId).findAll { Map event -> event.name == 'volume' }*.value == [30]
    appScript.getPlayerReadings()['RINCON_COORD'].volume == 30
  }

  def "a mute-only RC report does not block a later volume report and neither touches the other reading"() {
    when:
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'mute', value: 'muted']], 4L, 5L)
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'volume', value: 20]], 4L, 4L)
    runScheduledCallbacks(['applyRcCallback'])

    then:
    appScript.getPlayerReadings()['RINCON_COORD'] == [mute: 'muted', volume: 20]
  }

  private void rcReport(List<Map> events) {
    appScript.putRcEvents(coordinator.deviceNetworkId, events, 1L, ++rcObservationSequence)
    runScheduledCallbacks(['applyRcCallback'])
  }

  private void enableUnmuteFix(Boolean enabled = true) {
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId,
      preferences: [enableAirPlayUnmuteVolumeFix: enabled]])
  }

  private List<Map> setLevelCommands() {
    coordinator.commands.findAll { Map command -> command.name == 'setLevel' }
  }

  def "unmuting restores the last non-zero volume when AirPlay comes back from mute at zero"() {
    given:
    enableUnmuteFix()

    when:
    rcReport([[name: 'volume', value: 35], [name: 'mute', value: 'unmuted']])
    rcReport([[name: 'volume', value: 0], [name: 'mute', value: 'muted']])
    rcReport([[name: 'mute', value: 'unmuted']])

    then:
    setLevelCommands() == [[name: 'setLevel', level: 35G]]
  }

  def "an ordinary unmute at a non-zero volume leaves the player alone"() {
    given:
    enableUnmuteFix()

    when:
    rcReport([[name: 'volume', value: 35], [name: 'mute', value: 'muted']])
    rcReport([[name: 'mute', value: 'unmuted']])

    then:
    setLevelCommands().isEmpty()
  }

  def "the level restored is the last non-zero volume seen, including one set while muted"() {
    given:
    enableUnmuteFix()

    when:
    rcReport([[name: 'volume', value: 35], [name: 'mute', value: 'muted']])
    rcReport([[name: 'volume', value: 50]])
    rcReport([[name: 'volume', value: 0]])
    rcReport([[name: 'mute', value: 'unmuted']])

    then:
    setLevelCommands()*.level == [50G]
  }

  def "a restore is dropped when a newer volume or mute report was applied first"() {
    given:
    enableUnmuteFix()
    rcReport([[name: 'volume', value: 35], [name: 'mute', value: 'unmuted']])
    rcReport([[name: 'volume', value: 0], [name: 'mute', value: 'muted']])
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'mute', value: 'unmuted']], 1L, ++rcObservationSequence)
    Map unmute = (Map)appScript.scheduled.find { List job -> job[1] == 'applyRcCallback' }[2].data
    appScript.scheduled.clear()
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'mute', value: 'muted']], 1L, ++rcObservationSequence)
    Map newer = (Map)appScript.scheduled.find { List job -> job[1] == 'applyRcCallback' }[2].data

    expect: 'the newer mute is applied first, then the older unmute arrives'
    appScript.isLatestAppliedRc(coordinator.deviceNetworkId, 1L, unmute.sequence)
    appScript.applyRcCallback(newer)
    !appScript.isLatestAppliedRc(coordinator.deviceNetworkId, 1L, unmute.sequence)
  }

  def "the unmute restore needs a muted to unmuted transition"() {
    given:
    enableUnmuteFix()

    when: 'the first report is unmuted, a repeat unmute follows, and a mute arrives'
    rcReport([[name: 'volume', value: 0], [name: 'mute', value: 'unmuted']])
    rcReport([[name: 'mute', value: 'unmuted']])
    rcReport([[name: 'mute', value: 'muted']])

    then:
    setLevelCommands().isEmpty()
  }

  def "the unmute restore is skipped when the preference is off or no level is known"() {
    when: 'the preference is off'
    enableUnmuteFix(false)
    rcReport([[name: 'volume', value: 35], [name: 'mute', value: 'muted']])
    rcReport([[name: 'volume', value: 0]])
    rcReport([[name: 'mute', value: 'unmuted']])

    then:
    setLevelCommands().isEmpty()

    when: 'the preference is on but the player was muted before any non-zero volume was seen'
    appScript.playerPreferencesUpdated([deviceDni: follower.deviceNetworkId,
      preferences: [enableAirPlayUnmuteVolumeFix: true]])
    appScript.putRcEvents(follower.deviceNetworkId, [[name: 'volume', value: 0], [name: 'mute', value: 'muted']], 1L, 1L)
    appScript.putRcEvents(follower.deviceNetworkId, [[name: 'mute', value: 'unmuted']], 1L, 2L)
    runScheduledCallbacks(['applyRcCallback'])

    then:
    follower.commands.findAll { Map command -> command.name == 'setLevel' }.isEmpty()
    appScript.logs.any { it.toString().contains('no saved volume is known') }
  }

  def "a preference snapshot saved before the setting existed is refreshed instead of assumed enabled"() {
    given:
    appScript.atomicState['playerPreferencesByDni'] = [(coordinator.deviceNetworkId): [disableAlbumArtEvents: true]]

    when:
    rcReport([[name: 'volume', value: 35], [name: 'mute', value: 'muted']])
    rcReport([[name: 'volume', value: 0]])
    rcReport([[name: 'mute', value: 'unmuted']])

    then:
    setLevelCommands().isEmpty()
    coordinator.preferenceRefreshes == 1
  }

  def "a first partial RC report after an app reload keeps the player's known mute state"() {
    given:
    coordinator.currentValues.volume = 20
    coordinator.currentValues.mute = 'muted'
    appScript.appMemoryMap('playerReadingsByRincon').clear()

    when:
    rcReport([[name: 'volume', value: 40]])

    then:
    appScript.getPlayerReadings()['RINCON_COORD'] == [volume: 40, mute: 'muted']
  }

  def "RC mute, night mode and speech enhancement are mirrored to the control switches in order"() {
    when:
    rcReport([[name: 'mute', value: 'muted'], [name: 'nightMode', value: 'on'], [name: 'speechEnhancement', value: 'off'],
      [name: 'bass', value: 2]])
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'nightMode', value: 'off']], 1L, 1L)
    runScheduledCallbacks(['applyRcCallback'])

    then: 'the stale night-mode report was dropped and bass is not a control switch'
    coordinator.controlSyncs == [[mute: 'muted', nightMode: 'on', speechEnhancement: 'off']]
  }

  def "a ZGT report with battery data stores it outside the topology and delivers it only to battery players"() {
    given:
    coordinator.dataValues.hasBattery = 'false'
    follower.dataValues.hasBattery = 'true'
    Map base = [sourceDni: coordinator.deviceNetworkId, followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']],
      groupNamesById: ['RINCON_COORD:1': 'Group']]

    when:
    appScript.setZgtPayload(new LinkedHashMap(base))
    Object plain = appScript.atomicState.zgtPayload

    appScript.setZgtPayload(base + [epoch: 1L, sequence: 2L,
      batteryByRincon: ['RINCON_FOLLOW': [BattPct: '55', BattChg: 'NOT_CHARGING', BattTmp: '23'],
        'RINCON_COORD': [BattPct: '90']]])

    then: 'the stored topology is unchanged by battery data, and one delivery is pending'
    appScript.atomicState.zgtPayload == plain
    appScript.scheduled.count { List job -> job[1] == 'deliverBatteryStatus' } == 1

    when:
    runScheduledCallbacks(['deliverBatteryStatus'])

    then: 'only the player flagged as battery powered is updated'
    follower.batteryUpdates == [[BattPct: '55', BattChg: 'NOT_CHARGING', BattTmp: '23']]
    coordinator.batteryUpdates.isEmpty()
  }

  def "RC bass, treble, loudness and mode events are published without becoming readings"() {
    when:
    appScript.putRcEvents(coordinator.deviceNetworkId, [[name: 'bass', value: 2], [name: 'loudness', value: 'on']], 4L, 1L)
    runScheduledCallbacks(['applyRcCallback'])

    then:
    childEventsFor(coordinator.deviceNetworkId)*.name.toSet() == ['bass', 'loudness'] as Set
    appScript.getPlayerReadings()['RINCON_COORD'] == null
  }

  def "readyForZgt elects exactly one winner under concurrent election requests"() {
    given:
    clearZgtElection()
    List<String> dnis = [coordinator, follower, extra]*.deviceNetworkId

    when:
    List<String> results = Collections.synchronizedList([])
    List<Thread> threads = (1..8).collect { Integer index ->
      Thread.start { results << appScript.readyForZgt(dnis[index % 3]) }
    }
    threads*.join()

    then:
    appScript.atomicState.readyForZgt.dni in dnis
    results.count { it == 'proceed' } >= 1
    results.size() == 8
    results.every { it in ['proceed', 'wait'] }
  }

  def "app lock helpers do not lose updates across threads"() {
    given:
    appScript.atomicState.counter = 0
    int threadCount = 8
    int perThread = 200

    when:
    List<Thread> threads = (1..threadCount).collect {
      Thread.start {
        perThread.times {
          appScript.mutateAppData('counter') { Object current -> ((current ?: 0) as Integer) + 1 }
          appScript.withMemoryMap('tally') { Map<String, Map> live ->
            live['n'] = [count: (((live['n'] ?: [count: 0]) as Map).count as Integer) + 1]
          }
        }
      }
    }
    threads*.join()

    then:
    appScript.atomicState.counter == threadCount * perThread
    appScript.memoryMapCopy('tally')['n'].count == threadCount * perThread
  }

  def "accept gate admits exactly one of many concurrent arrivals with the same sequence"() {
    given:
    List<Boolean> results = Collections.synchronizedList([])

    when:
    (1..16).collect { Thread.start { results << appScript.acceptSequence('race', 1L, 1L) } }*.join()

    then:
    results.count { it } == 1
  }

  def "the app has no child-to-app queue, drain or acknowledgement left"() {
    given:
    String app = new File('../Apps/SonosAdvancedApp.groovy').text

    expect:
    !app.contains('PENDING_PLAYER_ATTRIBUTE_UPDATES')
    !app.contains('drainUpnpNotificationQueue')
    !app.contains('drainVolumeRecalculation')
    !app.contains('drainPlayerCommandRequests')
    !app.contains('drainGroupCommandRequests')
    !app.contains('drainQueuedPlayerStateUpdates')
    !app.contains('acknowledgePlayerCommandRequest')
    !app.contains('receivedGroupCommandRequestIds')
    !app.contains('PLAYER_COMMAND_RECEIVED_IDS')
  }

  def "empty DNI is not registered as ready for ZGT"() {
    setup:
    appScript.atomicState.remove('readyForZgt')

    expect:
    appScript.readyForZgt(null) == 'wait'
    appScript.atomicState.readyForZgt == null
  }

  def "SAC escaping helpers preserve the existing HTML and XML entity output"() {
    expect:
    appScript.escapeNewUiHtml("A&B <'\"") == 'A&amp;B &lt;&#39;&quot;'
    appScript.escapeSonosXml("A&B <'\"") == 'A&amp;B &lt;&apos;&quot;'
    appScript.normalizeLogLevel('INFO') == 'info'
    appScript.splitTokens('a,,b,', ',') == ['a', 'b']
  }

  def "Sonos endpoint helpers derive URLs from device IP"() {
    expect:
    appScript.getSonosLocalUpnpHost(coordinator) == '192.0.2.10:1400'
    appScript.getSonosLocalUpnpUrl(coordinator) == 'http://192.0.2.10:1400'
    appScript.getSonosLocalApiUrl(coordinator) == 'https://192.0.2.10:1443/api/v1/'
    appScript.getSonosWebsocketUrl(coordinator) == 'wss://192.0.2.10:1443/websocket/api'
  }

  SonosAppPlayerDouble createPlayer(String id, String groupId, String coordinatorId,
      String playerIds, Boolean isCoordinator) {
    SonosAppPlayerDouble player = new SonosAppPlayerDouble(
      deviceNetworkId: "DNI-${id}", displayName: id, label: id
    )
    player.dataValues.id = id
    player.dataValues.modelName = 'Sonos One'
    player.dataValues.name = id
    player.dataValues.capabilities = 'PLAYBACK,AUDIO_CLIP'
    player.currentValues.groupId = groupId
    player.currentValues.groupCoordinatorId = coordinatorId
    player.currentValues.groupPlayerIds = playerIds
    player.dataValues.deviceIp = id == 'RINCON_COORD' ? '192.0.2.10' : '192.0.2.11'
    player.dataValues.hasBattery = 'false'
    player.currentValues.transportStatus = 'stopped'
    player
  }

  Map installStartupClock(Long uptimeSeconds = 120L) {
    Map clock = [millis: appScript.now(), uptime: uptimeSeconds]
    appScript.metaClass.now = { -> clock.millis as Long }
    appScript.metaClass.getHubUptimeSeconds = { -> clock.uptime as Long }
    return clock
  }

  Map createStartupSession(String token, String stage, Collection<String> registeredDnis = []) {
    Map session = appScript.newPlayerStartupSession('test', stage == 'settle')
    Long startedAt = appScript.now()
    session.token = token
    session.stage = stage
    session.status = 'running'
    session.startedAt = startedAt
    session.stageStartedAt = startedAt
    session.stageTimings = [:]
    session.forceElectionReset = false
    session.electionResetDone = true
    session.registered = [:]
    session.participants = new ArrayList<String>(registeredDnis ?: [])
    session.expectedDnis = []
    session.collectStartedAt = stage == 'collect' ? startedAt : null
    session.collectQuietAt = stage == 'collect' ? startedAt : null
    session.collectCapAt = stage == 'collect' ? startedAt + appScript.STARTUP_COLLECT_CAP_MS : null
    session.collectCapJobAt = null
    session.lowLagCount = 0
    session.lowLagReady = false
    session.lagWaitStartedAt = startedAt
    session.lagSamples = []
    session.lagBackstops = 0
    session.backstops = 0
    session.registered = ((Collection<String>)(registeredDnis ?: [])).collectEntries { String dni ->
      [(dni): [reason: 'test', status: 'queued', requestedAt: startedAt, registeredAt: startedAt, acks: [:]]]
    }
    appScript.appMemory().put(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY, session)
    return session
  }

  Map request(String command, Map args = [:], Integer sequence = 1) {
    [groupDni: 'GROUP-DNI', requestId: "GROUP-DNI-${sequence}", command: command, args: args]
  }

  void makeAnnouncementRosterExact() {
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_FOLLOW'
    follower.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_FOLLOW'
  }


  def "initialization purge removes only the selected child's deferred commands and announcements"() {
    given:
    extra.currentValues.groupId = 'GROUP-OTHER'
    appScript.atomicState.deferredGroupPlayerCommands = [
      [playerDni: follower.deviceNetworkId, command: 'play'],
      [playerDni: extra.deviceNetworkId, command: 'pause']
    ]
    appScript.appMemory()['groupAnnouncementQueues'] = [
      'GROUP-DNI': [active: [correlationId: 'follower-active', playerIds: ['RINCON_FOLLOW']],
        pending: [[correlationId: 'follower-pending', playerIds: ['RINCON_FOLLOW']]]],
      'OTHER-GROUP': [active: [correlationId: 'extra-active', playerIds: ['RINCON_EXTRA']], pending: []]
    ]

    when:
    appScript.clearPendingCommandsForDevice(follower.deviceNetworkId)

    then:
    appScript.atomicState.deferredGroupPlayerCommands*.playerDni == [extra.deviceNetworkId]
    !appScript.appMemoryMap('groupAnnouncementQueues').containsKey('GROUP-DNI')
    appScript.appMemoryMap('groupAnnouncementQueues')['OTHER-GROUP'].active.correlationId == 'extra-active'
    appScript.appMemoryMap('deviceCommandClearTimes')[follower.deviceNetworkId] != null

    when: 'a command created before the purge arrives late'
    Boolean accepted = appScript.playerCommandRequest([playerDni: follower.deviceNetworkId,
      requestId: 'late-player-command', command: 'play',
      createdAt: appScript.appMemoryMap('deviceCommandClearTimes')[follower.deviceNetworkId].at])

    then: 'it is rejected and nothing is scheduled'
    !accepted
    !appScript.scheduled.any { List job -> job[1] == 'processPlayerCommandRequest' }
  }

  def "initialization purge removes all announcements for a group child and rejects late commands"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = [
      'GROUP-DNI': [active: [correlationId: 'active-tts', isTts: true],
        priorityActive: [correlationId: 'priority-tts', isTts: true],
        pending: [[correlationId: 'queued-tts', isTts: true]]],
      'OTHER-GROUP': [active: null, pending: []]
    ]

    when:
    appScript.acceptGroupCommandRequest([action: 'initializationPurge', groupDni: 'GROUP-DNI', createdAt: appScript.now()])

    then:
    !appScript.appMemoryMap('groupAnnouncementQueues').containsKey('GROUP-DNI')
    appScript.appMemoryMap('groupAnnouncementQueues').containsKey('OTHER-GROUP')

    when:
    Boolean accepted = appScript.acceptGroupCommandRequest([groupDni: 'GROUP-DNI', requestId: 'late-group-command',
      command: 'groupPlayers', createdAt: appScript.appMemoryMap('deviceCommandClearTimes')['GROUP-DNI'].at])

    then:
    !accepted
    !appScript.scheduled.any { List job -> job[1] == 'processGroupCommandRequest' }
  }

  def "each accepted ZGT report replaces the stored topology latest wins"() {
    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']])
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, requested: true,
      followersByCoordinator: ['RINCON_FOLLOW': []], groupNamesById: ['RINCON_FOLLOW:2': 'Kitchen']])

    then:
    appScript.getStoredZgtEventsMap().keySet() == ['RINCON_FOLLOW:2'] as Set
    appScript.state.zgtLastReport.sourcePlayerDni == coordinator.deviceNetworkId
  }




  def "update checks issue an asynchronous request and ignore stale responses"() {
    when:
    appScript.checkForUpdates(true)
    Map first = appScript.asyncCalls.last()
    appScript.checkForUpdates(true)
    Map second = appScript.asyncCalls.last()
    appScript.updateCheckCallback(new AsyncResponse(status: 503), first.data as Map)

    then:
    first.cb == 'updateCheckCallback'
    first.data.requestId != second.data.requestId
    appScript.state.updateCheckRequestId == second.data.requestId

    when:
    appScript.updateCheckCallback(new AsyncResponse(status: 503), second.data as Map)

    then:
    !appScript.state.containsKey('updateCheckRequestId')
    appScript.logs.any { it.contains('Update check failed') }
  }

  def "update check reads the installed version through asynchronous hub requests"() {
    given:
    appScript.checkForUpdates(true)
    Map manifestRequest = appScript.asyncCalls.last()

    when:
    appScript.updateCheckCallback(new AsyncResponse(data: '{"version":"99.0.0"}'), manifestRequest.data as Map)
    Map loginRequest = appScript.asyncCalls.last()
    appScript.updateCheckLoginCallback(new AsyncResponse(status: 302, headers: ['Set-Cookie': 'sid=abc; Path=/']), loginRequest.data as Map)
    Map listRequest = appScript.asyncCalls.last()
    appScript.updateCheckAppListCallback(new AsyncResponse(data: '[{"id":42,"name":"Sonos Advanced Controller","namespace":"dwinks"}]'), listRequest.data as Map)
    Map codeRequest = appScript.asyncCalls.last()
    appScript.updateCheckAppCodeCallback(new AsyncResponse(data: '{"source":"version: \'98.0.0\'"}'), codeRequest.data as Map)

    then:
    loginRequest.cb == 'updateCheckLoginCallback'
    listRequest.cb == 'updateCheckAppListCallback'
    listRequest.params.headers.Cookie == 'sid=abc'
    codeRequest.cb == 'updateCheckAppCodeCallback'
    appScript.state.updateAvailable == true
    appScript.state.latestVersion == '99.0.0'
    appScript.state.installedAppVersion == '98.0.0'
    !appScript.state.containsKey('updateCheckRequestId')
  }

  def "hub session cookie lives in app memory and never in state"() {
    when:
    appScript.checkForUpdates(true)
    appScript.updateCheckCallback(new AsyncResponse(data: '{"version":"99.0.0"}'), appScript.asyncCalls.last().data as Map)
    appScript.updateCheckLoginCallback(new AsyncResponse(status: 302, headers: ['Set-Cookie': 'sid=abc; Path=/']), appScript.asyncCalls.last().data as Map)
    appScript.updateCheckAppListCallback(new AsyncResponse(data: '[{"id":42,"name":"Sonos Advanced Controller","namespace":"dwinks"}]'), appScript.asyncCalls.last().data as Map)

    then:
    appScript.cachedHubCookie() == 'sid=abc'
    !appScript.state.containsKey('hubCookie')
    !appScript.state.containsKey('hubCookieTime')
    !appScript.state.containsKey('updateCheckCookie')
    !appScript.state.toString().contains('sid=abc')
  }

  def "a fresh cached hub cookie skips the login request"() {
    given:
    appScript.storeHubCookie('sid=fresh')

    when:
    appScript.checkForUpdates(true)
    appScript.updateCheckCallback(new AsyncResponse(data: '{"version":"99.0.0"}'), appScript.asyncCalls.last().data as Map)

    then:
    appScript.asyncCalls.last().cb == 'updateCheckAppListCallback'
    appScript.asyncCalls.last().params.headers.Cookie == 'sid=fresh'
  }

  def "an expired hub cookie is discarded and every path logs in again through the shared login request"() {
    given:
    appScript.appMemory().put('hubSession', [cookie: 'sid=old', at: appScript.now() - appScript.HUB_COOKIE_MAX_AGE_MS - 1000L])

    expect:
    appScript.cachedHubCookie() == null
    !appScript.appMemory().containsKey('hubSession')

    when: 'the update check needs a session'
    appScript.appMemory().put('hubSession', [cookie: 'sid=old', at: appScript.now() - appScript.HUB_COOKIE_MAX_AGE_MS - 1000L])
    appScript.checkForUpdates(true)
    appScript.updateCheckCallback(new AsyncResponse(data: '{"version":"99.0.0"}'), appScript.asyncCalls.last().data as Map)
    Map updateLogin = appScript.asyncCalls.last()

    then:
    updateLogin.cb == 'updateCheckLoginCallback'
    updateLogin.params == appScript.hubLoginParams()
    updateLogin.params.path == '/login'

    when: 'a failed app list clears the cached cookie'
    appScript.app.metaClass.getVersion = { -> '1.0.0' }
    appScript.storeHubCookie('sid=rejected')
    appScript.updateCheckAppListCallback(new AsyncResponse(status: 401), [requestId: appScript.state.updateCheckRequestId, cookie: 'sid=rejected'])

    then:
    appScript.cachedHubCookie() == null
  }

  def "upload multipart body uses CRLF and carries binary bytes unchanged"() {
    given:
    byte[] zip = [0x50, 0x4b, 0x03, 0x04, 0x0a, 0x0d, 0xff, 0x80, 0x00] as byte[]

    when:
    byte[] body = appScript.buildMultipartFileBody('BOUND', 'uploadFile', 'a.zip', 'application/zip', zip, [folder: ''])
    String text = new String(body, 'ISO-8859-1')

    then:
    text.startsWith('--BOUND\r\nContent-Disposition: form-data; name="uploadFile"; filename="a.zip"\r\nContent-Type: application/zip\r\n\r\n')
    text.endsWith('\r\n--BOUND\r\nContent-Disposition: form-data; name="folder"\r\n\r\n\r\n--BOUND--\r\n')
    !text.replace('\r\n', '').contains('\n--BOUND')
    text.contains(new String(zip, 'ISO-8859-1'))
  }

  def "child managed settings no longer start a second update check"() {
    when:
    appScript.applyChildManagedSettings()

    then:
    !appScript.asyncCalls.any { it.cb == 'updateCheckCallback' }
  }

  def "TTS voice refresh ignores stale responses and applies the current voice"() {
    given:
    appScript.state.ttsVoiceRefreshRequestId = 'new'

    when:
    appScript.refreshTTSVoiceCacheCallback(new AsyncResponse(data: '{"ttsCurrent":"Joanna"}'),
      [requestId: 'old', voiceNames: ['Joanna']])

    then:
    group.voiceUpdates.empty

    when:
    appScript.refreshTTSVoiceCacheCallback(new AsyncResponse(data: '{"ttsCurrent":"Joanna"}'),
      [requestId: 'new', voiceNames: ['Joanna']])

    then:
    group.voiceUpdates == [[names: ['Joanna'], defaultVoice: 'Joanna']]
    !appScript.state.containsKey('ttsVoiceRefreshRequestId')
  }

  def "local HTTP retries are isolated per request and retain their request parameters"() {
    when:
    appScript.sendLocalQueryAsync([params: [uri: 'http://sonos.local/first'], data: [player: 'first']])
    Map firstCall = appScript.asyncCalls.last()
    Map firstData = (Map)firstCall.data
    Map firstRetryData = (Map)firstData._localControlRetryRequest
    appScript.sendLocalQueryAsync([params: [uri: 'http://sonos.local/second'], data: [player: 'second']])
    Map secondCall = appScript.asyncCalls.last()
    Map secondData = (Map)secondCall.data
    Map secondRetryData = (Map)secondData._localControlRetryRequest

    appScript.localControlCallback(new AsyncResponse(status: 503, error: true, errorMessage: 'unavailable'), firstData)
    appScript.localControlCallback(null, secondData)
    List<List> retryJobs = appScript.scheduled.findAll { List job -> job[1] == 'executeLocalControlRetry' }

    then:
    UUID.fromString(firstRetryData.requestId).toString() == firstRetryData.requestId
    UUID.fromString(firstRetryData.attemptId).toString() == firstRetryData.attemptId
    UUID.fromString(secondRetryData.requestId).toString() == secondRetryData.requestId
    retryJobs.size() == 2
    retryJobs.every { List job -> job[2].overwrite == false }
    retryJobs.collect { List job -> job[2].data.requestId } as Set == [firstRetryData.requestId, secondRetryData.requestId] as Set
    retryJobs.collect { List job -> job[2].data.params.uri } as Set == ['http://sonos.local/first', 'http://sonos.local/second'] as Set
    retryJobs.every { List job -> job[2].data.attempt == 2 }
    !appScript.state.containsKey('lastLocalControlRetryRequest')
    !appScript.state.containsKey('localControlRetryAttemptCount')

    when:
    appScript.executeLocalControlRetry(retryJobs[0][2].data as Map)
    appScript.executeLocalControlRetry(retryJobs[1][2].data as Map)
    List<Map> retryCalls = appScript.asyncCalls.findAll { Map call ->
      ((Map)call.data)._localControlRetryRequest?.attempt == 2
    }
    Map firstRetryCall = retryCalls.find { Map call -> call.params.uri == 'http://sonos.local/first' }
    Map secondRetryCall = retryCalls.find { Map call -> call.params.uri == 'http://sonos.local/second' }
    Map firstRetryCallbackData = (Map)firstRetryCall.data
    Map firstRetryMetadata = (Map)firstRetryCallbackData._localControlRetryRequest
    appScript.localControlCallback(new AsyncResponse(status: 200), firstData)

    then:
    firstRetryMetadata.requestId == firstRetryData.requestId
    firstRetryMetadata.attemptId != firstRetryData.attemptId
    firstRetryMetadata.params.uri == 'http://sonos.local/first'
    ((Map)secondRetryCall.data)._localControlRetryRequest.requestId == secondRetryData.requestId
    appScript.scheduled.findAll { List job -> job[1] == 'executeLocalControlRetry' }.size() == 2

    when:
    appScript.localControlCallback(new AsyncResponse(status: 200), firstRetryCallbackData)

    then:
    !appScript.state.containsKey('lastLocalControlRetryRequest')
    !appScript.state.containsKey('localControlRetryAttemptCount')
  }

  def "local HTTP retries back off 60, 180 and 300 seconds and stop after the third retry"() {
    given:
    appScript.sendLocalQueryAsync([params: [uri: 'http://sonos.local/backoff'], data: [player: 'backoff']])
    Map callbackData = (Map)appScript.asyncCalls.last().data
    String requestId = ((Map)callbackData._localControlRetryRequest).requestId
    List<Number> delays = []

    when: 'the original request and each retry fail'
    (1..3).each { Integer attempt ->
      appScript.localControlCallback(new AsyncResponse(status: 503, error: true, errorMessage: 'unavailable'), callbackData)
      List<List> jobs = appScript.scheduled.findAll { List job -> job[1] == 'executeLocalControlRetry' }
      List lastJob = jobs.last()
      delays << lastJob[0]
      assert jobs.size() == attempt
      assert lastJob[2].data.requestId == requestId
      assert lastJob[2].data.attempt == attempt + 1
      appScript.executeLocalControlRetry(lastJob[2].data as Map)
      callbackData = (Map)appScript.asyncCalls.last().data
    }

    then:
    delays == [60, 180, 300]
    ((Map)callbackData._localControlRetryRequest).attempt == 4

    when: 'the fourth attempt fails'
    appScript.localControlCallback(new AsyncResponse(status: 503, error: true, errorMessage: 'unavailable'), callbackData)

    then:
    appScript.scheduled.findAll { List job -> job[1] == 'executeLocalControlRetry' }.size() == 3
  }

  def "local request builder copies parameters and preserves explicit SSL settings"() {
    given:
    Map params = [uri: 'https://sonos.local/test', ignoreSSLIssues: false, headers: ['X-Custom': 'kept']]
    Map originalParams = new LinkedHashMap(params)
    originalParams.headers = new LinkedHashMap(params.headers)

    when:
    appScript.sendLocalJsonAsync([params: params, data: [command: 'play'], retryable: true])
    Map request = appScript.asyncCalls.last().params

    then:
    params == originalParams
    request !== params
    request.headers !== params.headers
    request.ignoreSSLIssues == false
    request.headers == ['X-Custom': 'kept', 'X-Sonos-Api-Key': '123e4567-e89b-12d3-a456-426655440000']
    request.body == JsonOutput.toJson([command: 'play'])
  }

  void makeTopology(String groupId, String coordinatorId, String playerIds) {
    [coordinator, follower, extra].each { SonosAppPlayerDouble player ->
      player.currentValues.groupId = groupId
      player.currentValues.groupCoordinatorId = coordinatorId
      player.currentValues.groupPlayerIds = playerIds
    }
  }

  void emitTopologyObservation(String playerId, String groupId, String coordinatorId, String playerIds,
      Long observedAt = null) {
    Long eventObservedAt = observedAt ?: appScript.now() + (++topologyObservationSequence * 1000L)
    // The driver hands the app a plain Map with a `data` key; the scheduled callback receives it as is.
    appScript.groupTopologyOperationEventHandler([
      operationId: appScript.getActiveGroupOperation().operationId,
      playerId: playerId,
      observedAt: eventObservedAt,
      event: 'groups',
      data: [
        groupId: groupId,
        coordinatorId: coordinatorId,
        playerIds: playerIds.split(',') as List
      ]
    ])
  }

  void emitRequiredTopology(String groupId = 'GROUP-1', String coordinatorId = 'RINCON_COORD',
      String playerIds = 'RINCON_COORD,RINCON_FOLLOW') {
    emitTopologyObservation('RINCON_COORD', groupId, coordinatorId, playerIds)
    emitTopologyObservation('RINCON_FOLLOW', groupId, coordinatorId, playerIds)
  }



  def "explicit group refresh forwards coordinator playback values to the group driver"() {
    given:
    group.currentValues.switch = 'on'
    coordinator.currentValues.status = 'playing'
    coordinator.currentValues.currentTrackName = 'Only the Good Die Young'
    coordinator.currentValues.currentArtistName = 'Billy Joel'

    when:
    appScript.processGroupCommandRequest([request: request('refresh')])
    appScript.scheduled.findAll { List job -> job[1] == 'republishGroupPlaybackCallback' }.each { List job ->
      appScript.republishGroupPlaybackCallback((Map)job[2].data)
    }

    then:
    group.emittedAttributes().status == 'playing'
    group.emittedAttributes().currentTrackName == 'Only the Good Die Young'
    group.emittedAttributes().currentArtistName == 'Billy Joel'
  }

  def "unlisted-player eviction removes extras without rebuilding or changing coordinator"() {
    given:
    makeTopology('GROUP-1', 'RINCON_COORD', 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA')
    Map operation = [
      operationId: 'evict-op-1', evictUnlistedOnly: true,
      configuredCoordinatorId: 'RINCON_COORD', desiredCoordinatorId: 'RINCON_COORD',
      resolvedCoordinatorId: 'RINCON_COORD', requiredPlayerIds: ['RINCON_COORD', 'RINCON_FOLLOW'],
      topologyAttempt: 0
    ]
    Map topology = [
      fresh: true, consistent: true, groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
      playerIds: ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA']
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    coordinator.commands.find { it.name == 'playerModifyGroupMembers' } == [
      name: 'playerModifyGroupMembers', add: [], remove: ['RINCON_EXTRA']
    ]
    coordinator.commands.every { it.name != 'playerCreateGroup' }
    follower.commands.every { it.name != 'playerModifyGroupMembers' && it.name != 'playerCreateGroup' }
  }

  def "unlisted-player eviction waits for a stable snapshot instead of creating a group"() {
    given:
    Map operation = [
      operationId: 'evict-op-2', evictUnlistedOnly: true,
      configuredCoordinatorId: 'RINCON_COORD', desiredCoordinatorId: 'RINCON_COORD',
      resolvedCoordinatorId: 'RINCON_COORD', requiredPlayerIds: ['RINCON_COORD', 'RINCON_FOLLOW'],
      topologyAttempt: 0
    ]
    Map topology = [
      fresh: false, consistent: false, groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
      playerIds: ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA']
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    coordinator.commands.every { it.name != 'playerCreateGroup' && it.name != 'playerModifyGroupMembers' }
    coordinator.commands.find { it.name == 'playerGetGroupsFull' } != null
  }

  def "unlisted-player eviction read refresh does not reset the observation window"() {
    given:
    Map operation = [
      operationId: 'evict-op-read', evictUnlistedOnly: true,
      configuredCoordinatorId: 'RINCON_COORD', desiredCoordinatorId: 'RINCON_COORD',
      resolvedCoordinatorId: 'RINCON_COORD', requiredPlayerIds: ['RINCON_COORD', 'RINCON_FOLLOW'],
      topologyAttempt: 0
    ]
    Map topology = [
      fresh: false, consistent: false, groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
      playerIds: ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA']
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    coordinator.commands.find { it.name == 'playerGetGroupsFull' } != null
    operation.topologyMutationSent == null
    appScript.scheduled.find { List call -> call[1] == 'refreshGroupOperationTopology' } == null
  }

  def "unlisted-player eviction reads live membership from the configured coordinator"() {
    given:
    coordinator.currentValues.groupId = 'GROUP-1'
    coordinator.currentValues.groupCoordinatorId = 'RINCON_COORD'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_EXTRA,RINCON_FOLLOW'
    Map operation = [
      configuredCoordinatorId: 'RINCON_COORD', requiredPlayerIds: ['RINCON_COORD', 'RINCON_FOLLOW']
    ]

    when:
    Map topology = appScript.readEvictionCoordinatorTopology(operation)

    then:
    topology.fresh == true
    topology.coordinatorId == 'RINCON_COORD'
    topology.playerIds == ['RINCON_COORD', 'RINCON_EXTRA', 'RINCON_FOLLOW']
  }

  def "group operation target recovers missing group device data from its saved definition"() {
    given:
    group.deviceNetworkId = '42-SonosGroupDevice-Arc + Kitchen'
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW'

    expect:
    appScript.getAllPlayersForGroupDevice(group) == ['RINCON_COORD', 'RINCON_FOLLOW']
    appScript.buildGroupOperationTarget(group, 'EXPLICIT').configuredCoordinatorId == 'RINCON_COORD'
  }

  def "group definition lookup uses the group name encoded in the device DNI"() {
    given:
    group.deviceNetworkId = 'different-app-id-SonosGroupDevice-Arc + Kitchen'
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW'

    expect:
    appScript.getConfiguredGroupDefinition(group).groupCoordinatorId == 'RINCON_COORD'
  }

  def "eviction operation retains the recovered configured coordinator"() {
    given:
    group.deviceNetworkId = 'different-app-id-SonosGroupDevice-Arc + Kitchen'
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW'

    when:
    appScript.startGroupTopologyOperation(group, 'EXPLICIT', [evictUnlistedOnly: true])

    then:
    appScript.getActiveGroupOperation().configuredCoordinatorId == 'RINCON_COORD'
    appScript.getActiveGroupOperation().requiredPlayerIds == ['RINCON_COORD', 'RINCON_FOLLOW']
    appScript.getActiveGroupOperation().evictUnlistedOnly == true
  }

  /** The follower sits in the extra player's group; the coordinator is alone. */
  private Map arrangeFollowerInOldGroup() {
    Map clock = installStartupClock()
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW'
    coordinator.currentValues.groupId = 'GROUP-C'
    coordinator.currentValues.groupCoordinatorId = 'RINCON_COORD'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD'
    [follower, extra].each { SonosAppPlayerDouble player ->
      player.currentValues.groupId = 'GROUP-OLD'
      player.currentValues.groupCoordinatorId = 'RINCON_EXTRA'
      player.currentValues.groupPlayerIds = 'RINCON_EXTRA,RINCON_FOLLOW'
    }
    appScript.scheduled.clear()
    [coordinator, follower, extra].each { it.commands.clear() }
    return clock
  }

  private void makeFollowerSolo() {
    follower.currentValues.groupId = 'GROUP-F'
    follower.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
    follower.currentValues.groupPlayerIds = 'RINCON_FOLLOW'
  }

  private List<Map> detaches() { extra.commands.findAll { it.name == 'playerModifyGroupMembers' } }

  private List<Map> creates() { coordinator.commands.findAll { it.name == 'playerCreateGroup' } }

  private List assemblyChecks() { appScript.scheduled.findAll { List job -> job[1] == 'checkPendingGroupAssembly' } }

  /** Advance the clock and fire the oldest pending check-up. */
  private void checkAfter(Map clock, long millis) {
    clock.millis += millis
    List job = assemblyChecks().first()
    appScript.scheduled.remove(job)
    appScript.checkPendingGroupAssembly(job[2].data)
  }

  /** The coordinator sits in the extra player's group, so on() must detach it before assembling. */
  private Map arrangeCoordinatorInOldGroup() {
    Map clock = arrangeFollowerInOldGroup()
    [coordinator, extra].each { SonosAppPlayerDouble player ->
      player.currentValues.groupId = 'GROUP-OLD'
      player.currentValues.groupCoordinatorId = 'RINCON_EXTRA'
      player.currentValues.groupPlayerIds = 'RINCON_EXTRA,RINCON_COORD'
    }
    coordinator.currentValues.isGroupCoordinator = 'off'
    makeFollowerSolo()
    return clock
  }

  private void makeCoordinatorSolo() {
    coordinator.currentValues.groupId = 'GROUP-C'
    coordinator.currentValues.groupCoordinatorId = 'RINCON_COORD'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD'
    coordinator.currentValues.isGroupCoordinator = 'on'
  }

  def "on() joins followers straight out of another player's group without detaching them"() {
    given:
    arrangeFollowerInOldGroup()
    group.dataValues.playerIds = 'RINCON_FOLLOW,RINCON_SECOND'
    SonosAppPlayerDouble second = createPlayer('RINCON_SECOND', 'GROUP-OLD', 'RINCON_EXTRA',
        'RINCON_EXTRA,RINCON_FOLLOW,RINCON_SECOND', false)
    appScript.children << second
    [follower, extra].each { it.currentValues.groupPlayerIds = 'RINCON_EXTRA,RINCON_FOLLOW,RINCON_SECOND' }

    when:
    appScript.processGroupCommandRequest([request: request('on')])

    then:
    creates()*.playerIds == [['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_SECOND']]
    detaches().isEmpty()
    assemblyChecks().size() == 1
    appScript.appMemoryMap('pendingGroupAssemblies')['GROUP-DNI'].finalPlayerIds == creates()[0].playerIds
    appScript.logs.every { !it.toString().contains('Group command on failed') }
  }

  def "on() adds a follower from another group to a coordinator that already leads one"() {
    given:
    arrangeFollowerInOldGroup()
    group.dataValues.playerIds = 'RINCON_FOLLOW,RINCON_SECOND'
    SonosAppPlayerDouble second = createPlayer('RINCON_SECOND', 'GROUP-C', 'RINCON_COORD',
        'RINCON_COORD,RINCON_SECOND', false)
    appScript.children << second
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_SECOND'
    coordinator.currentValues.isGroupCoordinator = 'on'

    when:
    appScript.processGroupCommandRequest([request: request('on')])

    then:
    coordinator.commands.findAll { it.name == 'playerModifyGroupMembers' } ==
        [[name: 'playerModifyGroupMembers', add: ['RINCON_FOLLOW'], remove: []]]
    detaches().isEmpty()
    assemblyChecks().size() == 1
  }

  def "on() detaches its coordinator from another group and schedules one check-up at 8 seconds"() {
    given:
    arrangeCoordinatorInOldGroup()

    when:
    appScript.processGroupCommandRequest([request: request('on')])

    then:
    detaches()*.remove == [['RINCON_COORD']]
    assemblyChecks()*.get(0) == [8000L]
    assemblyChecks()[0][2].overwrite == false
    creates().isEmpty()
    appScript.logs.every { !it.toString().contains('Group command on failed') }
  }

  def "a topology publication completes a pending assembly after a single detach"() {
    given:
    Map clock = arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])

    when: 'an unrelated publication arrives before the detach is visible'
    clock.millis += 500L
    appScript.evaluatePendingGroupAssemblies()

    then:
    detaches().size() == 1
    creates().isEmpty()

    when: 'the detach shows up two seconds in'
    clock.millis += 1500L
    makeCoordinatorSolo()
    appScript.evaluatePendingGroupAssemblies()
    makeAnnouncementRosterExact()
    appScript.evaluatePendingGroupAssemblies()
    checkAfter(clock, 6000L)

    then: 'the group is created once and the late timer does nothing'
    detaches().size() == 1
    creates()*.playerIds == [['RINCON_COORD', 'RINCON_FOLLOW']]
    assemblyChecks().isEmpty()
  }

  def "#command waits for the final roster after #activation"() {
    given:
    arrangeCoordinatorInOldGroup()
    if(command == 'playTrack') { appScript.settings.announcementMode_playTrack = 'alwaysCoordinatorStream' }
    appScript.processGroupCommandRequest([request: request(activation)])
    Map playback = request(command, [uri: 'http://example.test/track.mp3', volume: '10'], 2)

    when:
    appScript.processGroupCommandRequest([request: playback])
    appScript.processPlayerCommandRequest([request: [playerDni: follower.deviceNetworkId, command: 'play']])
    makeCoordinatorSolo()
    appScript.evaluatePendingGroupAssemblies()
    appScript.drainDeferredGroupOperationCommands()
    appScript.drainDeferredGroupPlayerCommands()

    then:
    creates().size() == 1
    appScript.atomicState.deferredGroupOperationCommands*.requestId == [playback.requestId]
    appScript.atomicState.deferredGroupPlayerCommands*.command == ['play']
    [coordinator, follower, extra].every { player ->
      player.commands.every { !(it.name in [dispatch, 'playerPlay']) }
    }
    appScript.asyncCalls.every { it.cb != 'audioClipPostCallback' }

    when:
    String roster = creates()[0].playerIds.join(',')
    [coordinator, follower].each { player ->
      player.currentValues.groupPlayerIds = roster
      player.currentValues.groupCoordinatorId = 'RINCON_COORD'
      player.currentValues.groupId = 'GROUP-C'
    }
    appScript.evaluatePendingGroupAssemblies()
    appScript.drainDeferredGroupOperationCommands()
    appScript.drainDeferredGroupPlayerCommands()

    then:
    coordinator.commands.count { it.name == 'playerPlay' } == 1
    follower.commands.empty
    !appScript.atomicState.deferredGroupOperationCommands
    !appScript.atomicState.deferredGroupPlayerCommands
    if(dispatch) {
      assert coordinator.commands.count { it.name == dispatch } == 1
    } else {
      assert appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.coordinatorId == 'RINCON_COORD'
    }

    where:
    activation                 | command         | dispatch
    'on'                       | 'play'          | 'play'
    'groupPlayers'             | 'playTrack'     | 'devicePlayTrack'
    'joinPlayersToCoordinator' | 'setTrack'      | 'setTrack'
    'on'                       | 'playAudioClip' | null
  }

  def "an announcement already queued waits for one-step assembly and uses the confirmed coordinator"() {
    given:
    arrangeFollowerInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])
    Map item = [correlationId: 'queued-clip', command: 'playAudioClip', uri: 'http://example.test/clip.mp3',
        coordinatorId: 'RINCON_FOLLOW', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']]
    Map queue = [pending: [item]]
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'] = queue

    when:
    appScript.startNextGroupAnnouncement('GROUP-DNI')

    then:
    queue.pending == [item]
    queue.active == null
    appScript.asyncCalls.every { it.cb != 'audioClipPostCallback' }

    when:
    makeAnnouncementRosterExact()
    follower.currentValues.groupCoordinatorId = 'RINCON_COORD'
    follower.currentValues.groupId = 'GROUP-C'
    appScript.evaluatePendingGroupAssemblies()
    runScheduledCallbacks(['startNextGroupAnnouncementCallback'])

    then:
    queue.active.coordinatorId == 'RINCON_COORD'
    queue.pending.empty
  }

  def "repeated on() preserves queued and deferred announcements while waiting for #phase"() {
    given:
    arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])
    if(phase == 'final roster') {
      makeCoordinatorSolo()
      appScript.evaluatePendingGroupAssemblies()
    }
    Map item = [correlationId: 'queued-clip', command: 'playAudioClip', uri: 'http://example.test/queued.mp3',
        coordinatorId: 'RINCON_FOLLOW', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']]
    Map queue = [pending: [item]]
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'] = queue
    Map clip = request('playAudioClip', [uri: 'http://example.test/deferred.mp3'], 2)
    appScript.processGroupCommandRequest([request: clip])
    String token = appScript.pendingGroupAssembly('GROUP-DNI').token
    Integer createCount = creates().size()

    when:
    appScript.processGroupCommandRequest([request: request('on', [:], 3)])
    appScript.startNextGroupAnnouncement('GROUP-DNI')

    then:
    appScript.pendingGroupAssembly('GROUP-DNI').token == token
    appScript.atomicState.deferredGroupOperationCommands*.assemblyToken == [token]
    queue.pending == [item]
    queue.active == null
    detaches().size() == 1
    creates().size() == createCount
    assemblyChecks().size() == 1

    when:
    if(phase == 'detach') {
      makeCoordinatorSolo()
      appScript.evaluatePendingGroupAssemblies()
    }
    makeAnnouncementRosterExact()
    follower.currentValues.groupCoordinatorId = 'RINCON_COORD'
    follower.currentValues.groupId = 'GROUP-C'
    appScript.evaluatePendingGroupAssemblies()
    runScheduledCallbacks(['startNextGroupAnnouncementCallback'])
    appScript.drainDeferredGroupOperationCommands()

    then:
    queue.active.correlationId == 'queued-clip'
    queue.active.coordinatorId == 'RINCON_COORD'
    queue.pending*.uri == ['http://example.test/deferred.mp3']
    !appScript.atomicState.deferredGroupOperationCommands
    creates().size() == 1

    where:
    phase << ['detach', 'final roster']
  }

  def "an unconfirmed forced group discards waiting playback"() {
    given:
    Map clock = arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])
    appScript.processGroupCommandRequest([request: request('play', [:], 2)])

    when:
    3.times { checkAfter(clock, 8000L) }

    then:
    creates().size() == 1
    appScript.atomicState.deferredGroupOperationCommands*.command == ['play']

    when:
    checkAfter(clock, 8000L)
    appScript.drainDeferredGroupOperationCommands()

    then:
    !appScript.atomicState.deferredGroupOperationCommands
    appScript.appMemoryMap('pendingGroupAssemblies').isEmpty()
    [coordinator, follower, extra].every { it.commands.every { command -> command.name != 'play' } }
  }

  def "on() assembles without a speaker Sonos no longer lists and still releases the waiting playback"() {
    given:
    group.dataValues.playerIds = 'RINCON_FOLLOW,RINCON_SECOND'
    makeCoordinatorSolo()
    makeFollowerSolo()
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW', 'RINCON_EXTRA': 'RINCON_EXTRA'], false)

    when:
    appScript.processGroupCommandRequest([request: request('on')])
    appScript.processGroupCommandRequest([request: request('play', [:], 2)])

    then: 'the missing speaker is left out of the group that is created'
    creates()*.playerIds == [['RINCON_COORD', 'RINCON_FOLLOW']]
    appScript.pendingGroupAssembly('GROUP-DNI').absentPlayerIds == ['RINCON_SECOND']
    appScript.logs.any { it.toString().contains('RINCON_SECOND') && it.toString().contains('not listed') }

    when: 'the present follower joins'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_FOLLOW'
    follower.currentValues.groupCoordinatorId = 'RINCON_COORD'
    follower.currentValues.groupId = 'GROUP-C'
    follower.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_FOLLOW'
    appScript.evaluatePendingGroupAssemblies()
    appScript.drainDeferredGroupOperationCommands()

    then: 'the assembly is confirmed and the playback is not discarded'
    appScript.pendingGroupAssembly('GROUP-DNI') == null
    coordinator.commands.any { it.name == 'play' }
  }

  def "a speaker missing from the topology is not treated as absent before this load has seen a topology report"() {
    expect:
    appScript.absentGroupMembers(['RINCON_COORD', 'RINCON_FOLLOW'], 'RINCON_COORD', [followersByCoordinator: ['RINCON_COORD': []]]) == []

    when:
    appScript.appMemory().put('zgtLastUpdateAt', appScript.now())

    then:
    appScript.absentGroupMembers(['RINCON_COORD', 'RINCON_FOLLOW'], 'RINCON_COORD', [followersByCoordinator: ['RINCON_COORD': []]]) == ['RINCON_FOLLOW']
    appScript.absentGroupMembers(['RINCON_COORD', 'RINCON_FOLLOW'], 'RINCON_COORD', [followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']]]) == []
    appScript.absentGroupMembers(['RINCON_COORD', 'RINCON_FOLLOW'], 'RINCON_COORD', null) == []
  }

  def "off() detaches only the preset members that follow this group's coordinator"() {
    given:
    reportZgt(topology)

    when:
    appScript.processGroupCommandRequest([request: request('off')])

    then:
    [coordinator, follower, extra].collectMany { it.commands.findAll { c -> c.name == 'playerModifyGroupMembers' } }.size() == detaches

    where:
    topology                                                                       || detaches
    ['RINCON_EXTRA': 'RINCON_COORD,RINCON_EXTRA', 'RINCON_FOLLOW': 'RINCON_FOLLOW']  || 0
    ['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW']                                  || 1
  }

  def "a code reload cannot replay playback from an assembly that was never confirmed"() {
    given:
    arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])
    appScript.processGroupCommandRequest([request: request('play', [:], 2)])
    appScript.processPlayerCommandRequest([request: [playerDni: follower.deviceNetworkId, command: 'play']])

    when:
    appScript.resetAppRuntimeMemory()
    appScript.drainDeferredGroupOperationCommands()
    appScript.drainDeferredGroupPlayerCommands()

    then:
    !appScript.atomicState.deferredGroupOperationCommands
    !appScript.atomicState.deferredGroupPlayerCommands
    [coordinator, follower, extra].every { it.commands.every { command -> !(command.name in ['play', 'playerPlay']) } }
  }

  def "ZGT publication queues an evaluation only while an assembly is pending"() {
    when:
    appScript.publishZgtPlayerAttributes()

    then:
    appScript.scheduled.every { List job -> job[1] != 'evaluatePendingGroupAssemblies' }

    when:
    arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])
    appScript.publishZgtPlayerAttributes()

    then:
    appScript.scheduled.any { List job -> job[1] == 'evaluatePendingGroupAssemblies' }
  }

  def "an unanswered detach is resent at 8 and 16 seconds and the group is forced at 24"() {
    given:
    Map clock = arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])

    when:
    checkAfter(clock, 8000L)
    checkAfter(clock, 8000L)

    then:
    detaches().size() == 3
    creates().isEmpty()

    when:
    checkAfter(clock, 8000L)

    then:
    detaches().size() == 3
    creates()*.playerIds == [['RINCON_COORD', 'RINCON_FOLLOW']]
    assemblyChecks().size() == 1
    appScript.logs.any { it.toString().contains('assembly timed out after 24s') &&
        it.toString().contains('3 detach request(s)') && it.toString().contains('RINCON_EXTRA') }
  }

  def "off() cancels a pending assembly"() {
    given:
    Map clock = arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])

    when:
    appScript.processGroupCommandRequest([request: request('off', [:], 2)])
    makeCoordinatorSolo()
    appScript.evaluatePendingGroupAssemblies()
    checkAfter(clock, 8000L)

    then:
    creates().isEmpty()
    assemblyChecks().isEmpty()
  }

  def "eviction on the same group leaves its pending assembly to finish"() {
    given:
    arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])
    group.currentValues.switch = switchValue

    when:
    appScript.processGroupCommandRequest([request: request('evictUnlistedPlayers', [:], 2)])
    makeCoordinatorSolo()
    appScript.evaluatePendingGroupAssemblies()

    then:
    creates()*.playerIds == [['RINCON_COORD', 'RINCON_FOLLOW']]

    where:
    switchValue << ['off', 'on']
  }

  def "a removal command from another group cancels a pending assembly only while that group is on"() {
    given:
    arrangeCoordinatorInOldGroup()
    SonosAppGroupDouble other = new SonosAppGroupDouble(deviceNetworkId: 'GROUP-2-DNI', displayName: 'Other')
    other.dataValues.groupCoordinatorId = 'RINCON_COORD'
    other.dataValues.playerIds = 'RINCON_EXTRA'
    other.currentValues.switch = switchValue
    appScript.children << other
    appScript.processGroupCommandRequest([request: request('on')])

    when:
    appScript.processGroupCommandRequest([request: request(command, [:], 2) + [groupDni: 'GROUP-2-DNI']])

    then:
    appScript.appMemoryMap('pendingGroupAssemblies').containsKey('GROUP-DNI') == kept

    where:
    command                         | switchValue || kept
    'off'                           | 'off'       || true
    'off'                           | 'on'        || false
    'ungroupPlayers'                | 'off'       || true
    'removePlayersFromCoordinator'  | 'on'        || false
    'evictUnlistedPlayers'          | 'off'       || true
    'evictUnlistedPlayers'          | 'on'        || false
  }

  def "independent groups stay pending together and an overlapping group supersedes"() {
    given:
    Map clock = arrangeCoordinatorInOldGroup()
    SonosAppGroupDouble second = new SonosAppGroupDouble(deviceNetworkId: 'GROUP-2-DNI', displayName: 'Second')
    second.dataValues.groupCoordinatorId = secondCoordinator
    second.dataValues.playerIds = secondFollower
    appScript.children << second
    SonosAppPlayerDouble other = createPlayer('RINCON_OTHER', 'GROUP-X', 'RINCON_X', 'RINCON_X,RINCON_OTHER', false)
    SonosAppPlayerDouble otherLead = createPlayer('RINCON_X', 'GROUP-X', 'RINCON_X', 'RINCON_X,RINCON_OTHER', true)
    SonosAppPlayerDouble solo = createPlayer('RINCON_SOLO', 'GROUP-S', 'RINCON_SOLO', 'RINCON_SOLO', true)
    appScript.children.addAll([other, otherLead, solo])

    when:
    appScript.handleOnExactGroupImmediate(group)
    appScript.handleOnExactGroupImmediate(second)

    then:
    appScript.appMemoryMap('pendingGroupAssemblies').keySet() == pending as Set

    where:
    secondCoordinator | secondFollower  || pending
    'RINCON_OTHER'    | 'RINCON_SOLO'   || ['GROUP-DNI', 'GROUP-2-DNI']
    'RINCON_OTHER'    | 'RINCON_FOLLOW' || ['GROUP-2-DNI']
  }

  def "a join that times out keeps extra members"() {
    given:
    Map clock = installStartupClock()
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW'
    [coordinator, follower, extra].each { SonosAppPlayerDouble player ->
      player.currentValues.groupId = 'GROUP-2'
      player.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
      player.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA'
    }
    appScript.scheduled.clear()
    appScript.handleJoinAdditiveGroupImmediate(group)
    coordinator.commands.clear()

    when: 'the transfer never shows'
    checkAfter(clock, 8000L)
    checkAfter(clock, 8000L)
    if(coordinatorLeads) {
      coordinator.currentValues.groupCoordinatorId = 'RINCON_COORD'
      coordinator.currentValues.groupPlayerIds = members
    }
    checkAfter(clock, 8000L)

    then:
    creates()*.playerIds == created
    coordinator.commands.findAll { it.name == 'playerModifyGroupMembers' }*.add == added

    where:
    coordinatorLeads | members                                     || created | added
    false            | null                                        || [['RINCON_COORD', 'RINCON_EXTRA', 'RINCON_FOLLOW']] | []
    true             | 'RINCON_COORD,RINCON_EXTRA'                 || []      | [['RINCON_FOLLOW']]
    true             | 'RINCON_COORD,RINCON_EXTRA,RINCON_FOLLOW'   || []      | []
  }

  /** The required follower leads a group whose other member is not part of the target. */
  private void arrangeFollowerLeadingOutsideGroup() {
    arrangeFollowerInOldGroup()
    [follower, extra].each { SonosAppPlayerDouble player ->
      player.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
      player.currentValues.groupPlayerIds = 'RINCON_FOLLOW,RINCON_EXTRA'
    }
  }

  def "a required follower that leads an outside group passes coordination to an outside player"() {
    given:
    arrangeFollowerLeadingOutsideGroup()

    when:
    appScript.processGroupCommandRequest([request: request('on')])

    then: 'the leader is asked to hand over without rejoining, and the outsider is left alone'
    follower.commands.findAll { it.name == 'playerModifyGroupMembers' } == [[
      name: 'playerModifyGroupMembers', add: [], remove: ['RINCON_FOLLOW'],
      expectedTopology: [
        RINCON_FOLLOW: [coordinatorId: 'RINCON_FOLLOW', memberIds: ['RINCON_FOLLOW']],
        RINCON_EXTRA: [coordinatorId: 'RINCON_EXTRA', memberIds: ['RINCON_EXTRA']]
      ]
    ]]
    detaches().isEmpty()

    when:
    makeFollowerSolo()
    appScript.evaluatePendingGroupAssemblies()

    then:
    creates()*.playerIds == [['RINCON_COORD', 'RINCON_FOLLOW']]
  }

  def "a leading follower removes outsiders when none has a player device to take over"() {
    given:
    arrangeFollowerLeadingOutsideGroup()
    follower.currentValues.groupPlayerIds = 'RINCON_FOLLOW,RINCON_UNMANAGED'

    when:
    appScript.processGroupCommandRequest([request: request('on')])

    then:
    follower.commands.findAll { it.name == 'playerModifyGroupMembers' } ==
        [[name: 'playerModifyGroupMembers', add: [], remove: ['RINCON_UNMANAGED']]]
  }

  def "a newer command for an outsider being removed supersedes the pending assembly"() {
    given:
    arrangeFollowerLeadingOutsideGroup()
    follower.currentValues.groupPlayerIds = 'RINCON_FOLLOW,RINCON_UNMANAGED'
    appScript.processGroupCommandRequest([request: request('on')])

    when:
    appScript.cancelPendingGroupAssemblies('OTHER-GROUP', ['RINCON_UNMANAGED'])

    then:
    appScript.appMemoryMap('pendingGroupAssemblies').isEmpty()
  }

  def "late callbacks after off() do not leave ZGT publication queuing evaluations"() {
    given:
    Map clock = arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])
    appScript.processGroupCommandRequest([request: request('off', [:], 2)])
    appScript.evaluatePendingGroupAssemblies()
    checkAfter(clock, 8000L)
    appScript.scheduled.clear()

    when:
    appScript.publishZgtPlayerAttributes()

    then:
    appScript.scheduled.every { List job -> job[1] != 'evaluatePendingGroupAssemblies' }
  }

  def "a pending join follows the coordinator's current group when preserving extras"() {
    given:
    Map clock = installStartupClock()
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW'
    [coordinator, follower, extra].each { SonosAppPlayerDouble player ->
      player.currentValues.groupId = 'GROUP-A'
      player.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
      player.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA'
    }
    SonosAppPlayerDouble newLeader = createPlayer('RINCON_NEW', 'GROUP-B', 'RINCON_NEW', 'RINCON_NEW,RINCON_COORD', true)
    appScript.children << newLeader
    appScript.scheduled.clear()
    appScript.handleJoinAdditiveGroupImmediate(group)

    when: 'the coordinator is moved to another group while the transfer is pending'
    coordinator.currentValues.groupId = 'GROUP-B'
    coordinator.currentValues.groupCoordinatorId = 'RINCON_NEW'
    coordinator.currentValues.groupPlayerIds = 'RINCON_NEW,RINCON_COORD'
    appScript.evaluatePendingGroupAssemblies()

    then: 'the new leader is asked to hand over, keeping only its group and the configured players'
    newLeader.commands.find { it.name == 'playerModifyGroupMembers' }.expectedTopology.RINCON_COORD.memberIds ==
        ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_NEW']

    when:
    coordinator.commands.clear()
    3.times { checkAfter(clock, 8000L) }

    then:
    creates()*.playerIds == [['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_NEW']]
  }

  def "grouping decisions ignore stale group device data on a player and use its live attributes"() {
    given: 'Kids-room style leftovers: data says the follower is in the extra player\'s group, attributes say it is solo'
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW'
    follower.dataValues.groupId = 'GROUP-OLD'
    follower.dataValues.groupCoordinatorId = 'RINCON_EXTRA'
    follower.dataValues.groupPlayerIds = 'RINCON_EXTRA,RINCON_FOLLOW'
    coordinator.currentValues.groupId = 'GROUP-C'
    coordinator.currentValues.groupCoordinatorId = 'RINCON_COORD'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD'
    follower.currentValues.groupId = 'GROUP-F'
    follower.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
    follower.currentValues.groupPlayerIds = 'RINCON_FOLLOW'
    appScript.scheduled.clear()
    extra.commands.clear()
    coordinator.commands.clear()

    when:
    appScript.processGroupCommandRequest([request: request('on')])

    then: 'no detach from the stale group; the group is created directly'
    extra.commands.every { it.name != 'playerModifyGroupMembers' }
    assemblyChecks().size() == 1
    creates()*.playerIds == [['RINCON_COORD', 'RINCON_FOLLOW']]
    appScript.appMemoryMap('pendingGroupAssemblies')['GROUP-DNI'].finalPlayerIds == creates()[0].playerIds
  }

  def "the first inbound child call after a code load schedules the revision migration exactly once"() {
    given:
    appScript.state.remove('codeRevisionApplied')
    appScript.resetAppRuntimeMemory()
    appScript.scheduled.clear()

    when: 'the first hot entry point of the code load runs, then more of them'
    appScript.setZgtPayload([:])
    appScript.putAvtEvents('DNI-X', [], 1, 1)
    appScript.groupAppRequest([channel: 'other'])
    appScript.checkCodeRevision()

    then:
    appScript.scheduled.count { List job -> job[1] == 'runCodeRevisionMigration' } == 1
  }

  def "no revision migration is scheduled when the applied revision is current"() {
    given:
    appScript.state.codeRevisionApplied = appScript.CODE_REVISION
    appScript.resetAppRuntimeMemory()
    appScript.scheduled.clear()

    when:
    appScript.checkCodeRevision()

    then:
    appScript.scheduled.every { List job -> job[1] != 'runCodeRevisionMigration' }
  }

  def "a code load after the migration was applied does not schedule it again"() {
    given:
    appScript.state.remove('codeRevisionApplied')
    appScript.resetAppRuntimeMemory()
    appScript.runCodeRevisionMigration()
    appScript.resetAppRuntimeMemory()
    appScript.scheduled.clear()

    when:
    appScript.checkCodeRevision()

    then:
    appScript.state.codeRevisionApplied == appScript.CODE_REVISION
    appScript.scheduled.every { List job -> job[1] != 'runCodeRevisionMigration' }
  }

  def "the revision migration asks every player and group to migrate, records the revision, and runs once"() {
    given:
    appScript.state.remove('codeRevisionApplied')

    when:
    appScript.runCodeRevisionMigration()
    appScript.runCodeRevisionMigration()

    then:
    [coordinator, follower, extra].every { SonosAppPlayerDouble player -> player.codeRevisionMigrations == 1 }
    group.codeRevisionMigrations == 1
    appScript.state.codeRevisionApplied == appScript.CODE_REVISION
  }

  def "running Controller and Player checks use the releases declared in metadata"() {
    expect:
    ['../Apps/SonosAdvancedApp.groovy', '../Drivers/Component/SonosAdvPlayer.groovy'].every { String path ->
      String source = new File(path).getText('UTF-8')
      source.contains("version: '${appScript.getCurrentVersion()}'") &&
        // Release files hold the same literal in their constants map instead of a field.
        (source.contains("SAC_RELEASE = '${appScript.getCurrentVersion()}'") ||
          source.contains("SAC_RELEASE: (String) ('${appScript.getCurrentVersion()}')"))
    }
  }

  def "a follower asking for playback first after rollback cannot reuse prior Player readiness"() {
    given:
    appScript.putAvtEvents(coordinator.deviceNetworkId, [[name: 'status', value: 'playing']], 11L, 1L)
    appScript.scheduled.clear()
    follower.transportDeclared = false

    when:
    appScript.requestCoordinatorEvents('RINCON_COORD', follower.deviceNetworkId)

    then:
    appScript.scheduled.isEmpty()
    appScript.logs.any { it.contains('Pausing playback and volume reports') }
  }

  def "follower replay requests check the Players once each and never make the next report check again"() {
    given:
    String dni = coordinator.deviceNetworkId
    appScript.putAvtEvents(dni, [[name: 'status', value: 'playing']], 11L, 1L)
    coordinator.schemaChecks = 0

    when:
    3.times { int i ->
      appScript.requestCoordinatorEvents('RINCON_COORD', follower.deviceNetworkId)
      appScript.putRcEvents(dni, [[name: 'volume', value: 10 + i]], 11L, 2L + i)
    }

    then:
    coordinator.schemaChecks == 3

    when: 'a reloaded Player reports under a new epoch'
    appScript.putRcEvents(dni, [[name: 'volume', value: 20]], 12L, 1L)

    then:
    coordinator.schemaChecks == 4
  }

  def "an incompatible Player burst schedules no playback or volume work and a new driver epoch resumes"() {
    given:
    String dni = coordinator.deviceNetworkId
    coordinator.transportDeclared = false
    appScript.scheduled.clear()

    when: 'even if the migration had already finished before rollback'
    100.times { int i ->
      appScript.putRcEvents(dni, [[name: 'mute', value: 'muted']], 11L, i)
      appScript.putAvtEvents(dni, [[name: 'trackDescription', value: 'old']], 11L, i)
      appScript.playerAppRequest([version: 1, channel: 'playerAppRequest', action: 'groupRendering',
        sourceDni: dni, args: [groupVolume: 12], epoch: 11L, sequence: i])
      appScript.requestCoordinatorEvents('RINCON_COORD', follower.deviceNetworkId)
    }
    appScript.syncPlayerControlChildren(dni, [mute: 'muted'])

    then:
    appScript.scheduled.isEmpty()
    appScript.childEvents.isEmpty()
    coordinator.controlSyncs.isEmpty()
    appScript.getStoredAvtEvents(dni).isEmpty()
    appScript.logs.count { it.contains('Pausing playback and volume reports') } == 1

    when:
    coordinator.transportDeclared = true
    appScript.putRcEvents(dni, [[name: 'mute', value: 'unmuted']], 12L, 1L)
    runScheduledCallbacks(['applyRcCallback'])

    then:
    coordinator.controlSyncs == [[mute: 'unmuted']]
  }

  def "a partial Player install defers the entire migration until the driver declares transportURI"() {
    given:
    appScript.state.codeRevisionApplied = 4
    appScript.state.maintenanceJob = [stage: 'old']
    extra.transportDeclared = false
    Long clock = 1000000L
    appScript.metaClass.now = { -> clock }

    when:
    appScript.checkCodeRevision()
    runScheduledCallbacks(['runCodeRevisionMigration'])
    100.times { appScript.checkCodeRevision() }

    then:
    appScript.state.codeRevisionApplied == 4
    appScript.state.maintenanceJob == [stage: 'old']
    [coordinator, follower, extra].every { it.codeRevisionMigrations == 0 }
    !appScript.scheduled.any { it[1] == 'runCodeRevisionMigration' }

    when: 'a driver save alone does not reset parent memory'
    extra.transportDeclared = true
    clock += 61000L
    100.times { appScript.checkCodeRevision() }

    then:
    appScript.scheduled.count { it[1] == 'runCodeRevisionMigration' } == 1

    when:
    runScheduledCallbacks(['runCodeRevisionMigration'])

    then:
    appScript.state.codeRevisionApplied == appScript.CODE_REVISION
    !appScript.state.containsKey('maintenanceJob')
    [coordinator, follower, extra].every { it.codeRevisionMigrations == 1 }
  }

  def "the revision migration unschedules retired handlers without requiring the app to be re-saved"() {
    given:
    appScript.state.codeRevisionApplied = 1
    appScript.unschedules.clear()

    when:
    appScript.runCodeRevisionMigration()

    then:
    appScript.unschedules.containsAll([
      'refreshStaticDriverActivePlayerRoster',
      'drainAnnouncementPolicyRefreshQueue',
      'appGetFavoritesLocal',
      'refreshFavoritesAndPlaylists'
    ])
    appScript.state.codeRevisionApplied == appScript.CODE_REVISION
  }

  def "a failed child migration leaves the revision unrecorded so the next code load retries it"() {
    given:
    appScript.state.remove('codeRevisionApplied')
    extra.metaClass.applyCodeRevisionMigration = { -> throw new IllegalStateException('boom') }

    when:
    appScript.runCodeRevisionMigration()

    then:
    thrown(IllegalStateException)
    appScript.state.codeRevisionApplied == null
  }

  def "explicit grouping evicts extras without using the additive join operation"() {
    given:
    makeTopology('GROUP-1', 'RINCON_COORD', 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA')

    when:
    appScript.processGroupCommandRequest([request: request('on')])

    then:
    coordinator.commands.find { it.name == 'playerModifyGroupMembers' } == [
      name: 'playerModifyGroupMembers', add: [], remove: ['RINCON_EXTRA']
    ]
    coordinator.commands.every { it.name != 'playerCreateGroup' }
    appScript.getActiveGroupOperation() == null
  }

  def "explicit grouping transfers coordination before rebuilding an already joined group"() {
    given:
    coordinator.dataValues.id = 'RINCON_Z_COORD'
    follower.dataValues.id = 'RINCON_A_FOLLOW'
    Map operation = [
      operationId: 'explicit-coordinator-order', groupingMode: 'EXPLICIT',
      desiredCoordinatorId: 'RINCON_Z_COORD', resolvedCoordinatorId: 'RINCON_Z_COORD',
      requiredPlayerIds: ['RINCON_A_FOLLOW', 'RINCON_Z_COORD'], topologyAttempt: 0
    ]
    Map topology = [
      fresh: true, consistent: true, groupId: 'GROUP-OLD', coordinatorId: 'RINCON_A_FOLLOW',
      playerIds: ['RINCON_A_FOLLOW', 'RINCON_Z_COORD']
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    follower.commands.find { it.name == 'playerModifyGroupMembers' } == [
      name: 'playerModifyGroupMembers', add: [], remove: ['RINCON_Z_COORD'],
      expectedTopology: [
        'RINCON_A_FOLLOW': [coordinatorId: 'RINCON_Z_COORD', memberIds: ['RINCON_A_FOLLOW', 'RINCON_Z_COORD']],
        'RINCON_Z_COORD': [coordinatorId: 'RINCON_Z_COORD', memberIds: ['RINCON_A_FOLLOW', 'RINCON_Z_COORD']]
      ]
    ]
    coordinator.commands.every { it.name != 'playerCreateGroup' }
    operation.coordinatorTransferStarted == true
  }

  def "explicit grouping dissolves an existing target subgroup before creating around a solo coordinator"() {
    given:
    coordinator.dataValues.id = 'RINCON_Z_COORD'
    follower.dataValues.id = 'RINCON_A_FOLLOW'
    extra.dataValues.id = 'RINCON_B_EXTRA'
    Map operation = [
      operationId: 'explicit-split-subgroup', groupingMode: 'EXPLICIT',
      desiredCoordinatorId: 'RINCON_Z_COORD', resolvedCoordinatorId: 'RINCON_Z_COORD',
      requiredPlayerIds: ['RINCON_Z_COORD', 'RINCON_A_FOLLOW', 'RINCON_B_EXTRA'], topologyAttempt: 0
    ]
    Map topology = [
      fresh: true, consistent: true, groupId: 'GROUP-SOLO', coordinatorId: 'RINCON_Z_COORD',
      playerIds: ['RINCON_Z_COORD'], observations: [
        [playerId: 'RINCON_Z_COORD', fresh: true, groupId: 'GROUP-SOLO',
          coordinatorId: 'RINCON_Z_COORD', playerIds: ['RINCON_Z_COORD']],
        [playerId: 'RINCON_A_FOLLOW', fresh: true, groupId: 'GROUP-SUB',
          coordinatorId: 'RINCON_A_FOLLOW', playerIds: ['RINCON_A_FOLLOW', 'RINCON_B_EXTRA']],
        [playerId: 'RINCON_B_EXTRA', fresh: true, groupId: 'GROUP-SUB',
          coordinatorId: 'RINCON_A_FOLLOW', playerIds: ['RINCON_A_FOLLOW', 'RINCON_B_EXTRA']]
      ]
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    follower.commands.find { it.name == 'playerModifyGroupMembers' } == [
      name: 'playerModifyGroupMembers', add: [], remove: ['RINCON_B_EXTRA']
    ]
    coordinator.commands.every { it.name != 'playerCreateGroup' }
    operation.lastCommand == 'splitConflictingTargetGroup'
    operation.topologyMutationSent == true
  }

  def "explicit grouping expands a target subgroup already led by the configured coordinator"() {
    given:
    SonosAppPlayerDouble bedroom = createPlayer('RINCON_BEDROOM', 'GROUP-BEDROOM',
        'RINCON_BEDROOM', 'RINCON_BEDROOM', true)
    appScript.children = [group, coordinator, follower, extra, bedroom]
    appScript.app.children = appScript.children
    coordinator.dataValues.id = 'RINCON_COORD'
    Map operation = [
      operationId: 'explicit-preserve-coordinator', groupingMode: 'EXPLICIT',
      desiredCoordinatorId: 'RINCON_COORD', resolvedCoordinatorId: 'RINCON_COORD',
      requiredPlayerIds: ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA', 'RINCON_BEDROOM'],
      topologyAttempt: 0
    ]
    Map topology = [
      fresh: true, consistent: true, groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
      playerIds: ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA'], observations: [
        [playerId: 'RINCON_COORD', fresh: true, groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
          playerIds: ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA']],
        [playerId: 'RINCON_FOLLOW', fresh: true, groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
          playerIds: ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA']],
        [playerId: 'RINCON_EXTRA', fresh: true, groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
          playerIds: ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA']],
        [playerId: 'RINCON_BEDROOM', fresh: true, groupId: 'GROUP-BEDROOM', coordinatorId: 'RINCON_BEDROOM',
          playerIds: ['RINCON_BEDROOM']]
      ]
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    coordinator.commands.find { it.name == 'playerModifyGroupMembers' } == [
      name: 'playerModifyGroupMembers', add: ['RINCON_BEDROOM'], remove: []
    ]
    coordinator.commands.every { it.name != 'playerCreateGroup' }
    coordinator.commands.every { it.name != 'playerModifyGroupMembers' || it.add == ['RINCON_BEDROOM'] }
    follower.commands.every { it.name != 'playerModifyGroupMembers' }
    extra.commands.every { it.name != 'playerModifyGroupMembers' }
    operation.lastCommand == 'addMissingPlayers'
  }

  def "play after on() runs immediately without an operation"() {
    given:
    appScript.processGroupCommandRequest([request: request('on')])
    coordinator.commands.clear()

    when:
    appScript.processGroupCommandRequest([request: request('play', [:], 2)])

    then:
    appScript.getActiveGroupOperation() == null
    coordinator.commands.find { it.name == 'play' } != null
    !appScript.state.containsKey('deferredGroupOperationCommands')
  }

  def "explicit group creation puts the desired coordinator first after transfer"() {
    given:
    coordinator.dataValues.id = 'RINCON_Z_COORD'
    follower.dataValues.id = 'RINCON_A_FOLLOW'
    Map operation = [
      operationId: 'explicit-coordinator-order', groupingMode: 'EXPLICIT',
      desiredCoordinatorId: 'RINCON_Z_COORD', resolvedCoordinatorId: 'RINCON_Z_COORD',
      requiredPlayerIds: ['RINCON_A_FOLLOW', 'RINCON_Z_COORD'],
      coordinatorTransferStarted: true, topologyAttempt: 0
    ]
    Map topology = [
      fresh: true, consistent: true, groupId: 'GROUP-SPLIT', coordinatorId: 'RINCON_Z_COORD',
      playerIds: ['RINCON_Z_COORD']
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    coordinator.commands.find { it.name == 'playerCreateGroup' }?.playerIds ==
        ['RINCON_Z_COORD', 'RINCON_A_FOLLOW']
    operation.coordinatorTransferStarted == false
  }

  def "explicit coordinator transfer creates group from fresh conflicting singleton reports"() {
    given:
    coordinator.dataValues.id = 'RINCON_Z_COORD'
    follower.dataValues.id = 'RINCON_A_FOLLOW'
    Map operation = [
      operationId: 'explicit-transfer-conflicting-singletons', groupingMode: 'EXPLICIT',
      desiredCoordinatorId: 'RINCON_Z_COORD', resolvedCoordinatorId: 'RINCON_Z_COORD',
      requiredPlayerIds: ['RINCON_A_FOLLOW', 'RINCON_Z_COORD'],
      coordinatorTransferStarted: true, topologyAttempt: 0
    ]
    Map topology = [
      fresh: true, consistent: false, groupId: null, coordinatorId: null, playerIds: [],
      observations: [
        [playerId: 'RINCON_Z_COORD', fresh: true, groupId: 'GROUP-SOLO-Z',
          coordinatorId: 'RINCON_Z_COORD', playerIds: ['RINCON_Z_COORD']],
        [playerId: 'RINCON_A_FOLLOW', fresh: true, groupId: 'GROUP-SOLO-A',
          coordinatorId: 'RINCON_A_FOLLOW', playerIds: ['RINCON_A_FOLLOW']]
      ]
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    coordinator.commands.find { it.name == 'playerCreateGroup' }?.playerIds ==
        ['RINCON_Z_COORD', 'RINCON_A_FOLLOW']
    operation.coordinatorTransferStarted == false
    operation.lastCommand == 'createExactGroup'
  }

  def "explicit coordinator transfer detaches follower still grouped with outside speaker"() {
    given:
    coordinator.dataValues.id = 'RINCON_COORD'
    follower.dataValues.id = 'RINCON_A_FOLLOW'
    extra.dataValues.id = 'RINCON_BEDROOM'
    Map operation = [
      operationId: 'explicit-transfer-detach-follower', groupingMode: 'EXPLICIT',
      desiredCoordinatorId: 'RINCON_COORD', resolvedCoordinatorId: 'RINCON_COORD',
      requiredPlayerIds: ['RINCON_COORD', 'RINCON_A_FOLLOW'],
      coordinatorTransferStarted: true, topologyAttempt: 0,
      coordinatorTransferPreviousCoordinatorId: 'RINCON_BEDROOM'
    ]
    Map topology = [
      fresh: true, consistent: false, groupId: null, coordinatorId: null, playerIds: [],
      observations: [
        [playerId: 'RINCON_COORD', fresh: true, groupId: 'GROUP-SOLO-COORD',
          coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD']],
        [playerId: 'RINCON_A_FOLLOW', fresh: true, groupId: 'GROUP-OLD',
          coordinatorId: 'RINCON_BEDROOM', playerIds: ['RINCON_BEDROOM', 'RINCON_A_FOLLOW']]
      ]
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    extra.commands.find { it.name == 'playerModifyGroupMembers' } == [
      name: 'playerModifyGroupMembers', add: [], remove: ['RINCON_A_FOLLOW']
    ] || extra.commands.find { it.name == 'playerModifyGroupMembers' }?.remove == ['RINCON_A_FOLLOW']
    coordinator.commands.every { it.name != 'playerCreateGroup' }
    operation.coordinatorTransferStarted == true
    operation.lastCommand == 'detachFollowerFromOldGroup'
    operation.topologyMutationSent == true
  }

  def "sendGroupTopologyCommand does not mutate topology for legacy CURRENT operation"() {
    given:
    coordinator.dataValues.id = 'RINCON_COORD'
    follower.dataValues.id = 'RINCON_A_FOLLOW'
    Map operation = [
      operationId: 'legacy-current-no-mutate', groupingMode: 'CURRENT',
      desiredCoordinatorId: 'RINCON_COORD', resolvedCoordinatorId: 'RINCON_COORD',
      requiredPlayerIds: ['RINCON_COORD', 'RINCON_A_FOLLOW'],
      coordinatorTransferStarted: false, topologyAttempt: 0
    ]
    Map topology = [
      fresh: true, consistent: true, groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
      playerIds: ['RINCON_COORD', 'RINCON_A_FOLLOW'], observations: [
        [playerId: 'RINCON_COORD', fresh: true, groupId: 'GROUP-1',
          coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_A_FOLLOW']],
        [playerId: 'RINCON_A_FOLLOW', fresh: true, groupId: 'GROUP-1',
          coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_A_FOLLOW']]
      ]
    ]

    when:
    appScript.sendGroupTopologyCommand(operation, topology)

    then:
    coordinator.commands.every { it.name != 'playerCreateGroup' && it.name != 'playerModifyGroupMembers' }
    follower.commands.every { it.name != 'playerCreateGroup' && it.name != 'playerModifyGroupMembers' }
    extra.commands.every { it.name != 'playerCreateGroup' && it.name != 'playerModifyGroupMembers' }
  }

  def "additive grouping transfers coordination to the configured coordinator and preserves extras"() {
    given:
    coordinator.currentValues.groupId = 'GROUP-2'
    coordinator.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA'
    follower.currentValues.groupId = 'GROUP-2'
    follower.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
    follower.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA'
    coordinator.commands.clear()
    follower.commands.clear()

    when:
    appScript.processGroupCommandRequest([request: request('joinPlayersToCoordinator')])

    then:
    follower.commands.find { it.name == 'playerModifyGroupMembers' } == [
      name: 'playerModifyGroupMembers', add: [], remove: ['RINCON_COORD'],
      expectedTopology: [
        RINCON_COORD: [coordinatorId: 'RINCON_COORD', memberIds: ['RINCON_COORD', 'RINCON_EXTRA', 'RINCON_FOLLOW']],
        RINCON_FOLLOW: [coordinatorId: 'RINCON_COORD', memberIds: ['RINCON_COORD', 'RINCON_EXTRA', 'RINCON_FOLLOW']],
        RINCON_EXTRA: [coordinatorId: 'RINCON_COORD', memberIds: ['RINCON_COORD', 'RINCON_EXTRA', 'RINCON_FOLLOW']]
      ]
    ]
    follower.commands.every { it.name != 'playerCreateGroup' }
    appScript.getActiveGroupOperation() == null
    appScript.scheduled.any { List job -> job[1] == 'checkPendingGroupAssembly' }
  }

  def "additive coordinator transfer recreates the preserved roster with configured coordinator first"() {
    given:
    group.dataValues.playerIds = 'RINCON_FOLLOW,RINCON_EXTRA'
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    coordinator.currentValues.groupId = 'GROUP-COORD'
    coordinator.currentValues.groupCoordinatorId = 'RINCON_COORD'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD'
    coordinator.commands.clear()
    follower.commands.clear()
    extra.commands.clear()

    when:
    appScript.handleJoinAdditiveGroupImmediate(group)

    then:
    coordinator.commands.find { it.name == 'playerCreateGroup' }?.playerIds ==
        ['RINCON_COORD', 'RINCON_EXTRA', 'RINCON_FOLLOW']
  }

  def "additive grouping sends the join when fresh topology responses are unavailable"() {
    given:
    coordinator.currentValues.groupId = 'GROUP-COORD'
    coordinator.currentValues.groupCoordinatorId = 'RINCON_COORD'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD'
    follower.currentValues.groupId = 'GROUP-FOLLOW'
    follower.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
    follower.currentValues.groupPlayerIds = 'RINCON_FOLLOW'

    when:
    appScript.processGroupCommandRequest([request: request('joinPlayersToCoordinator')])

    then:
    def joined = coordinator.commands.find { it.name == 'playerCreateGroup' }?.playerIds == ['RINCON_COORD', 'RINCON_FOLLOW'] ||
      coordinator.commands.find { it.name == 'playerModifyGroupMembers' }?.add == ['RINCON_FOLLOW']
    joined
    appScript.getActiveGroupOperation() == null
  }

  def "addPlayerToGroup resolves a case-insensitive player name and adds only that player through the configured coordinator"() {
    given:
    extra.dataValues.name = 'Bedroom'
    extra.dataValues.deviceIp = '192.168.1.33'
    extra.deviceNetworkId = 'AABBCCDDEEFF'
    extra.currentValues.groupId = 'GROUP-EXTRA'
    extra.currentValues.groupCoordinatorId = 'RINCON_EXTRA'
    extra.currentValues.groupPlayerIds = 'RINCON_EXTRA'
    appScript.processGroupCommandRequest([request: request('addPlayerToGroup', [playerIdentifier: 'bedroom'])])

    expect:
    coordinator.commands.find { it.name == 'playerModifyGroupMembers' } == [
      name: 'playerModifyGroupMembers', add: ['RINCON_EXTRA'], remove: []
    ]
    coordinator.commands.every { it.name != 'playerCreateGroup' }
    follower.commands.empty
    extra.commands.empty
  }

  def "inactive group add targets only the requested player on its coordinator"() {
    given:
    extra.currentValues.groupId = 'GROUP-EXTRA'
    extra.currentValues.groupCoordinatorId = 'RINCON_EXTRA'
    extra.currentValues.groupPlayerIds = 'RINCON_EXTRA'
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW,RINCON_EXTRA'
    group.currentValues.switch = 'off'

    when:
    appScript.processGroupCommandRequest([request: request('addPlayerToGroup', [playerIdentifier: 'RINCON_EXTRA'])])

    then:
    coordinator.commands.find { it.name == 'playerModifyGroupMembers' }?.add == ['RINCON_EXTRA']
    coordinator.commands.every { it.name != 'playerCreateGroup' && it.name != 'playerPlay' }
    follower.commands.empty
    extra.commands.empty
  }

  def "player add request from a follower is dispatched through its current coordinator"() {
    given:
    extra.currentValues.groupId = 'GROUP-EXTRA'
    extra.currentValues.groupCoordinatorId = 'RINCON_EXTRA'
    extra.currentValues.groupPlayerIds = 'RINCON_EXTRA'

    when:
    appScript.processPlayerCommandRequest([request: [
      playerDni: follower.deviceNetworkId, command: 'addPlayerToGroup', args: ['RINCON_EXTRA']
    ]])

    then:
    coordinator.commands.find { it.name == 'playerModifyGroupMembers' }?.add == ['RINCON_EXTRA']
    follower.commands.empty
  }

  def "follower direct audio is dispatched to the current coordinator in the parent callback"() {
    given:
    coordinator.currentValues.groupVolume = 7
    Map playerRequest = [playerDni: follower.deviceNetworkId, command: command,
      requestId: 'follower-audio', args: args]

    when:
    Boolean accepted = appScript.playerCommandRequest(playerRequest)

    then:
    accepted
    coordinator.commands.empty
    follower.commands.empty

    when:
    runScheduledCallbacks()

    then:
    coordinator.commands == expected
    follower.commands.empty

    where:
    command                         | args                                                | expected
    'playAnnouncementStream'        | ['http://example.test/speech.mp3', 2, -1G]          | [[name: 'streamWithRestore', args: ['http://example.test/speech.mp3', 2, 0G]]]
    'playAnnouncementStream'        | ['http://example.test/speech.mp3']                  | [[name: 'streamWithRestore', args: ['http://example.test/speech.mp3', 30, 11G]]]
    'playAnnouncementStream'        | ['http://example.test/track.mp3', 0, 35G, false]    | [[name: 'streamWithRestore', args: ['http://example.test/track.mp3', 0, 35G]]]
    'playAnnouncementStream'        | ['http://example.test/track.mp3', 0, null, false]   | [[name: 'streamWithRestore', args: ['http://example.test/track.mp3', 0, null]]]
    'playAnnouncementStream'        | ['http://example.test/track.mp3', 0, -1G, false]    | [[name: 'streamWithRestore', args: ['http://example.test/track.mp3', 0, -1G]]]
    'playAnnouncementTextNoRestore' | ['test', null, 'voice']                             | [[name: 'textNoRestore', args: ['test', 11G, 'voice']]]
    'playAnnouncementTextNoRestore' | ['test']                                            | [[name: 'textNoRestore', args: ['test', 11G, null]]]
    'playAnnouncementTextNoRestore' | []                                                  | []
    'playAnnouncementStream'        | []                                                  | []
    'playHighPriorityTrackStream'   | ['http://example.test/track.mp3', 10G]              | [[name: 'highPriorityTrack', args: ['http://example.test/track.mp3', 10G]]]
    'playHighPriorityTrackStream'   | ['http://example.test/track.mp3']                   | [[name: 'highPriorityTrack', args: ['http://example.test/track.mp3', null]]]
    'playHighPriorityTrackStream'   | ['http://example.test/track.mp3', -1G]              | [[name: 'highPriorityTrack', args: ['http://example.test/track.mp3', -1G]]]
    'playTrackStream'               | ['http://example.test/track.mp3', 10G]              | [[name: 'devicePlayTrack', uri: 'http://example.test/track.mp3']]
    'playTrackStream'               | []                                                  | []
  }

  def "player parent requests are acknowledged by the return value and processed from a new execution"() {
    given:
    extra.currentValues.groupId = 'GROUP-OTHER'
    extra.currentValues.groupCoordinatorId = 'RINCON_EXTRA'
    extra.currentValues.groupPlayerIds = 'RINCON_EXTRA'
    Map playerRequest = [playerDni: follower.deviceNetworkId, requestId: "${follower.deviceNetworkId}-1",
      command: 'addPlayerToGroup', args: ['RINCON_EXTRA']]

    when:
    Boolean accepted = appScript.playerCommandRequest(playerRequest)

    then: 'the entry point only validates and schedules; nothing is written to a child'
    accepted
    appScript.scheduled.count { List job -> job[1] == 'processPlayerCommandRequest' } == 1
    coordinator.commands.empty
    follower.commands.empty

    when:
    runScheduledCallbacks()

    then:
    coordinator.commands.find { it.name == 'playerModifyGroupMembers' }?.add == ['RINCON_EXTRA']
  }

  def "absolute commands are latest-wins per target while additive commands keep arrival order"() {
    given:
    Map newer = [playerDni: follower.deviceNetworkId, command: 'setGroupVolume', args: [40, null], epoch: 1L, sequence: 5L]
    Map older = [playerDni: follower.deviceNetworkId, command: 'setGroupVolume', args: [10, null], epoch: 1L, sequence: 4L]
    Map addA = [playerDni: follower.deviceNetworkId, command: 'addPlayerToGroup', args: ['A'], epoch: 1L, sequence: 7L]
    Map addB = [playerDni: follower.deviceNetworkId, command: 'addPlayerToGroup', args: ['B'], epoch: 1L, sequence: 6L]

    expect: 'an older absolute command that arrives after a newer one is acknowledged but dropped'
    appScript.playerCommandRequest(newer)
    appScript.playerCommandRequest(older)
    appScript.scheduled.count { List job -> job[1] == 'processPlayerCommandRequest' } == 1

    and: 'additive commands are never dropped, even with a lower sequence than the previous one'
    appScript.playerCommandRequest(addA)
    appScript.playerCommandRequest(addB)
    appScript.scheduled.count { List job -> job[1] == 'processPlayerCommandRequest' } == 3

    and: 'a new driver epoch resets the stream'
    appScript.playerCommandRequest(older + [epoch: 2L, sequence: 1L])
    appScript.scheduled.count { List job -> job[1] == 'processPlayerCommandRequest' } == 4
  }

  def "a superseded absolute command is skipped when its callback runs out of order"() {
    given: 'the older command is accepted first, then the newer one; both schedule a callback'
    Map older = [playerDni: follower.deviceNetworkId, command: 'setGroupVolume', args: [10, null], epoch: 1L, sequence: 8L]
    Map newer = [playerDni: follower.deviceNetworkId, command: 'setGroupVolume', args: [40, null], epoch: 1L, sequence: 9L]
    appScript.playerCommandRequest(older)
    appScript.playerCommandRequest(newer)
    List<List> jobs = appScript.scheduled.findAll { List job -> job[1] == 'processPlayerCommandRequest' }
    assert jobs.size() == 2

    when: 'the newer callback runs first, then the older one'
    appScript.processPlayerCommandRequest(jobs[1][2].data)
    appScript.processPlayerCommandRequest(jobs[0][2].data)

    then: 'the coordinator receives only the newer command'
    coordinator.commands.findAll { it.name == 'setGroupVolume' }*.level == [40G]
  }

  def "a callback from an older driver epoch cannot apply after one from the new epoch"() {
    expect:
    appScript.applySequence('stream', 2L, 5L)
    !appScript.applySequence('stream', 1L, 99L)
    appScript.applySequence('stream', 2L, 6L)
    appScript.acceptSequence('other', 2L, 1L)
    !appScript.acceptSequence('other', 1L, 50L)
  }

  def "group commands are processed in arrival order even when callbacks run in reverse"() {
    given:
    Map first = request('on', [:], 1)
    Map second = request('play', [:], 2)
    appScript.acceptGroupCommandRequest(first)
    appScript.acceptGroupCommandRequest(second)
    List<List> jobs = appScript.scheduled.findAll { List job -> job[1] == 'processGroupCommandRequest' }
    assert jobs.size() == 2

    when: 'the second callback is delivered first'
    appScript.processGroupCommandRequest(jobs[1][2].data)
    appScript.processGroupCommandRequest(jobs[0][2].data)

    then: 'the activation is still processed before Play'
    List<String> processing = appScript.logs.findAll { String line -> line.contains('Processing group command') }
    processing.size() == 2
    processing[0].contains('command on ')
    processing[1].contains('command play ')
  }

  def "a dropped group command callback does not leave later TTS commands permanently one behind"() {
    given: 'two TTS commands are enqueued and the first callback is lost'
    Map first = request('playAudioClip', [uri: 'http://hub.local/tts/first.mp3', correlationId: 'corr-first'], 1)
    Map second = request('playHighPriorityTrack', [uri: 'http://hub.local/tts/second.mp3', correlationId: 'corr-second'], 2)
    appScript.acceptGroupCommandRequest(first)
    appScript.acceptGroupCommandRequest(second)
    List<List> jobs = appScript.scheduled.findAll { List job -> job[1] == 'processGroupCommandRequest' }
    assert jobs.size() == 2
    assert jobs[0][2].data.inboxKey == first.requestId
    assert jobs[1][2].data.inboxKey == second.requestId

    when: 'only the second callback fires, followed later by a third TTS command'
    appScript.processGroupCommandRequest(jobs[1][2].data)
    Map third = request('playAudioClip', [uri: 'http://hub.local/tts/third.mp3', correlationId: 'corr-third'], 3)
    appScript.acceptGroupCommandRequest(third)
    List thirdJob = appScript.scheduled.findAll { List job -> job[1] == 'processGroupCommandRequest' }.last()
    appScript.processGroupCommandRequest(thirdJob[2].data)

    then: 'all three commands run in order and the third command runs immediately instead of replaying the second'
    List<String> processing = appScript.logs.findAll { String line -> line.contains('Processing group command') }
    processing.size() == 3
    processing[0].contains("(${first.requestId})")
    processing[1].contains("(${second.requestId})")
    processing[2].contains("(${third.requestId})")
    appScript.appMemoryMap(appScript.GROUP_COMMAND_INBOX_MEMORY_KEY).isEmpty()
  }

  def "group announcements wait for a lower driver submission number even when their callbacks run first"() {
    given:
    makeAnnouncementRosterExact()
    Long submittedAt = appScript.GROUP_ANNOUNCEMENT_APP_LOADED_AT + 100L
    List<Map> submissions = commands.withIndex().collect { String command, int index ->
      request(command, [uri: "http://hub.local/tts/${index}.mp3"], index + 1) +
        [epoch: 1L, announcementSequence: index + 1L, createdAt: submittedAt + index,
          previousAnnouncementAt: index == 0 ? null : submittedAt + index - 1L]
    }

    when:
    [2, 1].each { int index ->
      appScript.acceptGroupCommandRequest(submissions[index])
      runScheduledCallbacks(['processGroupCommandRequest'])
    }

    then:
    !appScript.logs.any { it.contains('Processing group command') }
    appScript.scheduled.count { it[1] == 'groupAnnouncementSubmissionGap' } == 1

    when:
    appScript.acceptGroupCommandRequest(submissions[0])
    runScheduledCallbacks(['processGroupCommandRequest'])
    runScheduledCallbacks(['groupAnnouncementSubmissionGap'])

    then:
    appScript.logs.findAll { it.contains('Processing group command') }.collect { it.split('\\(').last() } ==
      submissions.collect { "${it.requestId})".toString() }

    where:
    commands << [
      ['playAudioClip', 'playAudioClip', 'playAudioClip'],
      ['playHighPriorityTrack', 'playHighPriorityTrack', 'playHighPriorityTrack']
    ]
  }

  def "high priority group announcements waiting behind a chime keep their submission order"() {
    given:
    makeAnnouncementRosterExact()
    Map queues = appScript.appMemoryMap('groupAnnouncementQueues')
    queues[group.deviceNetworkId] = [active: [correlationId: 'regular-active'],
      priorityActive: [correlationId: 'high-active'], pending: [[command: 'playAudioClip', correlationId: 'regular-waiting']]]

    when:
    ['high-first', 'high-second'].each { String id ->
      appScript.enqueueGroupAnnouncement(group, coordinator, [coordinator, follower],
        'playHighPriorityTrack', [uri: 'http://hub.local/tts/test.mp3', correlationId: id], id)
    }
    queues[group.deviceNetworkId].remove('priorityActive')
    appScript.enqueueGroupAnnouncement(group, coordinator, [coordinator, follower],
      'playHighPriorityTrack', [uri: 'http://hub.local/tts/test.mp3', correlationId: 'high-third'], 'high-third')

    then:
    queues[group.deviceNetworkId].pending*.correlationId == ['high-first', 'high-second', 'high-third', 'regular-waiting']
  }

  def "an absent group announcement submission is skipped after the gap timeout"() {
    given:
    Long submittedAt = appScript.GROUP_ANNOUNCEMENT_APP_LOADED_AT + 100L
    Map first = request('playAudioClip', [uri: 'http://hub.local/tts/first.mp3'], 1) +
      [epoch: 1L, announcementSequence: 1L, createdAt: submittedAt]
    Map second = request('playAudioClip', [uri: 'http://hub.local/tts/second.mp3'], 2) +
      [epoch: 1L, announcementSequence: 2L, createdAt: submittedAt + 1L, previousAnnouncementAt: submittedAt]

    when:
    appScript.acceptGroupCommandRequest(second)
    runScheduledCallbacks(['processGroupCommandRequest', 'groupAnnouncementSubmissionGap'])
    appScript.acceptGroupCommandRequest(first)
    runScheduledCallbacks(['processGroupCommandRequest'])

    then:
    List<String> processing = appScript.logs.findAll { it.contains('Processing group command') }
    processing.size() == 1
    processing[0].contains(second.requestId)
  }

  def "an urgent announcement proceeds while the normal priority has a missing predecessor"() {
    given:
    Long submittedAt = appScript.GROUP_ANNOUNCEMENT_APP_LOADED_AT + 100L
    Map normal = request('playAudioClip', [uri: 'http://hub.local/tts/normal.mp3'], 2) +
      [epoch: 1L, announcementSequence: 2L, createdAt: submittedAt + 1L, previousAnnouncementAt: submittedAt]
    Map high = request('playHighPriorityTrack', [uri: 'http://hub.local/tts/high.mp3'], 3) +
      [epoch: 1L, announcementSequence: 1L, createdAt: submittedAt + 2L]

    when:
    appScript.acceptGroupCommandRequest(normal)
    appScript.acceptGroupCommandRequest(high)
    runScheduledCallbacks(['processGroupCommandRequest'])

    then:
    List<String> processed = appScript.logs.findAll { it.contains('Processing group command') }
    processed.size() == 1
    processed.first().contains(high.requestId)
  }

  def "a post-boundary predecessor releases an out-of-order burst without waiting for the gap timer"() {
    given:
    Long boundary = appScript.GROUP_ANNOUNCEMENT_APP_LOADED_AT
    if(initialized) {
      appScript.clearPendingCommandsForDevice(group.deviceNetworkId)
      boundary = appScript.appMemoryMap('deviceCommandClearTimes')[group.deviceNetworkId].at as Long
    }
    Map first = request('playAudioClip', [uri: 'http://hub.local/tts/first.mp3'], 51) +
      [epoch: 1L, announcementSequence: 51L, createdAt: boundary + 1L, previousAnnouncementAt: boundary - 1L]
    Map second = request('playAudioClip', [uri: 'http://hub.local/tts/second.mp3'], 52) +
      [epoch: 1L, announcementSequence: 52L, createdAt: boundary + 2L, previousAnnouncementAt: boundary + 1L]

    when:
    appScript.acceptGroupCommandRequest(second)
    runScheduledCallbacks(['processGroupCommandRequest'])
    appScript.acceptGroupCommandRequest(first)
    runScheduledCallbacks(['processGroupCommandRequest'])

    then:
    appScript.logs.findAll { it.contains('Processing group command') }.collect { it.split('\\(').last() } ==
      [first, second].collect { "${it.requestId})".toString() }

    where:
    initialized << [false, true]
  }

  def "submissions already in flight when the app loads still drain in order"() {
    given:
    Long loadedAt = appScript.GROUP_ANNOUNCEMENT_APP_LOADED_AT
    Map first = request('playAudioClip', [uri: 'http://hub.local/tts/first.mp3'], 1) +
      [epoch: 1L, announcementSequence: 1L, createdAt: loadedAt - 2L]
    Map second = request('playAudioClip', [uri: 'http://hub.local/tts/second.mp3'], 2) +
      [epoch: 1L, announcementSequence: 2L, createdAt: loadedAt - 1L, previousAnnouncementAt: loadedAt - 2L]

    when:
    appScript.acceptGroupCommandRequest(second)
    runScheduledCallbacks(['processGroupCommandRequest'])
    appScript.acceptGroupCommandRequest(first)
    runScheduledCallbacks(['processGroupCommandRequest'])

    then:
    appScript.logs.findAll { it.contains('Processing group command') }.collect { it.split('\\(').last() } ==
      [first, second].collect { "${it.requestId})".toString() }
  }

  def "malformed submission metadata and an empty gap callback leave no work behind"() {
    given:
    Long submittedAt = appScript.GROUP_ANNOUNCEMENT_APP_LOADED_AT + 100L
    Map request = request('playAudioClip', [uri: 'http://hub.local/tts/clip.mp3']) +
      [announcementSequence: 1L, epoch: 1L, createdAt: submittedAt]

    when:
    appScript.receiveOrderedGroupAnnouncement(group.deviceNetworkId, request + [epoch: null])
    appScript.receiveOrderedGroupAnnouncement(group.deviceNetworkId, request + [createdAt: null])

    then:
    appScript.appMemoryMap(appScript.GROUP_ANNOUNCEMENT_SUBMISSIONS_KEY).isEmpty()

    when:
    Map stream = [epoch: 1L, next: 1L, pending: [:], gap: 'empty-gap']
    appScript.appMemoryMap(appScript.GROUP_ANNOUNCEMENT_SUBMISSIONS_KEY)[group.deviceNetworkId] = [normal: stream]
    appScript.groupAnnouncementSubmissionGap([groupDni: group.deviceNetworkId, priority: 'normal', gap: 'empty-gap'])

    then:
    !stream.containsKey('gap')
    !appScript.logs.any { it.contains('Processing group command') }
  }

  def "stale orphaned group inbox entries are discarded instead of replayed when a newer command runs"() {
    given: 'an orphaned command whose callback never fired ages past the inbox stale threshold'
    Long submittedAt = appScript.GROUP_ANNOUNCEMENT_APP_LOADED_AT + 100L
    Map orphaned = request('playAudioClip', [uri: 'http://hub.local/tts/old.mp3', correlationId: 'corr-old'], 1) +
      [epoch: 1L, announcementSequence: 1L, createdAt: submittedAt]
    Map fresh = request('playAudioClip', [uri: 'http://hub.local/tts/new.mp3', correlationId: 'corr-new'], 2) +
      [epoch: 1L, announcementSequence: 2L, createdAt: submittedAt + 1L, previousAnnouncementAt: submittedAt]
    appScript.acceptGroupCommandRequest(orphaned)
    Map entries = (Map)appScript.appMemoryMap(appScript.GROUP_COMMAND_INBOX_MEMORY_KEY)[group.deviceNetworkId]
    ((Map)entries[orphaned.requestId]).enqueuedAt = System.currentTimeMillis() - (appScript.GROUP_COMMAND_INBOX_STALE_MS + 5_000L)
    appScript.acceptGroupCommandRequest(fresh)
    List freshJob = appScript.scheduled.findAll { List job -> job[1] == 'processGroupCommandRequest' }.last()

    when: 'the fresh command callback runs'
    appScript.processGroupCommandRequest(freshJob[2].data)

    then: 'the stale orphaned entry is discarded and only the fresh command executes'
    List<String> processing = appScript.logs.findAll { String line -> line.contains('Processing group command') }
    processing.size() == 1
    processing[0].contains("(${fresh.requestId})")
    appScript.logs.any { String line -> line.contains('Discarding orphaned group command') && line.contains(orphaned.requestId as String) }
    appScript.appMemoryMap(appScript.GROUP_COMMAND_INBOX_MEMORY_KEY).isEmpty()
  }

  def "a late callback for an already-drained inbox key does not pop a newer unrelated command"() {
    given: 'three commands are enqueued'
    Map first = request('play', [:], 1)
    Map second = request('pause', [:], 2)
    Map third = request('stop', [:], 3)
    appScript.acceptGroupCommandRequest(first)
    appScript.acceptGroupCommandRequest(second)
    appScript.acceptGroupCommandRequest(third)
    List<List> jobs = appScript.scheduled.findAll { List job -> job[1] == 'processGroupCommandRequest' }
    assert jobs.size() == 3

    when: 'the second callback drains first and second, then the late first callback arrives before the third'
    appScript.processGroupCommandRequest(jobs[1][2].data)
    appScript.processGroupCommandRequest(jobs[0][2].data)

    then: 'the third command remains queued for its own callback'
    List<String> processingBeforeThird = appScript.logs.findAll { String line -> line.contains('Processing group command') }
    processingBeforeThird.size() == 2
    processingBeforeThird[0].contains("(${first.requestId})")
    processingBeforeThird[1].contains("(${second.requestId})")
    ((Map)appScript.appMemoryMap(appScript.GROUP_COMMAND_INBOX_MEMORY_KEY)[group.deviceNetworkId]).keySet() as List == [third.requestId]

    when: 'the third callback runs'
    appScript.processGroupCommandRequest(jobs[2][2].data)

    then: 'the third command executes and the inbox is empty'
    List<String> processingAfterThird = appScript.logs.findAll { String line -> line.contains('Processing group command') }
    processingAfterThird.size() == 3
    processingAfterThird[2].contains("(${third.requestId})")
    appScript.appMemoryMap(appScript.GROUP_COMMAND_INBOX_MEMORY_KEY).isEmpty()
  }

  def "player identifier resolver accepts MAC DNI and IP forms"() {
    given:
    extra.dataValues.deviceIp = '192.168.1.33'
    extra.deviceNetworkId = 'AA:BB:CC:DD:EE:FF'

    expect:
    appScript.resolvePlayerIdentifier('rincon_extra') == extra
    appScript.resolvePlayerIdentifier('AA-BB-CC-DD-EE-FF') == extra
    appScript.resolvePlayerIdentifier('AABBCCDDEEFF') == extra
    appScript.resolvePlayerIdentifier('192.168.1.33:1400') == extra
  }

  def "ambiguous player names do not change group membership"() {
    given:
    follower.dataValues.name = 'Bedroom'
    extra.dataValues.name = 'Bedroom'

    when:
    appScript.processGroupCommandRequest([request: request('addPlayerToGroup', [playerIdentifier: 'bedroom'])])

    then:
    coordinator.commands.empty
    appScript.logs.any { String entry -> entry.contains('ambiguous') }
  }

  def "standalone coordinator creates a group with itself first when group ID is unavailable"() {
    given:
    coordinator.currentValues.groupId = ''
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD'
    coordinator.currentValues.isGrouped = 'off'
    extra.currentValues.groupId = 'GROUP-EXTRA'

    when:
    appScript.processGroupCommandRequest([request: request('addPlayerToGroup', [playerIdentifier: 'RINCON_EXTRA'])])

    then:
    coordinator.commands.find { it.name == 'playerCreateGroup' }?.playerIds == ['RINCON_COORD', 'RINCON_EXTRA']
    coordinator.commands.every { it.name != 'playerModifyGroupMembers' }
  }

  def "topology satisfaction uses exact equality for explicit mode and subset matching for additive mode"() {
    given:
    Map exactOperation = [
      groupingMode: 'EXPLICIT', requiredPlayerIds: ['RINCON_COORD', 'RINCON_FOLLOW'],
      desiredCoordinatorId: 'RINCON_COORD'
    ]
    Map additiveOperation = [
      groupingMode: 'ADDITIVE', requiredPlayerIds: ['RINCON_COORD', 'RINCON_FOLLOW'],
      desiredCoordinatorId: 'RINCON_COORD'
    ]
    Map topology = [
      consistent: true, groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
      playerIds: ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA']
    ]

    expect:
    !appScript.isGroupTopologySatisfied(exactOperation, topology)
    appScript.isGroupTopologySatisfied(additiveOperation, topology)
    !appScript.isGroupTopologySatisfied(additiveOperation, topology + [coordinatorId: 'RINCON_FOLLOW'])
    appScript.isGroupTopologySatisfied(exactOperation, topology + [playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']])
  }

  def "explicit group accepts a fresh exact coordinator roster without a fresh follower report"() {
    given:
    appScript.startGroupTopologyOperation(group, 'EXPLICIT')
    Map operation = appScript.getActiveGroupOperation()
    operation.topologyMutationSent = true
    operation.lastCommand = 'createExactGroup'
    operation.lastCommandAt = appScript.now() - 11000L
    operation.topologyAttempt = 1
    appScript.saveActiveGroupOperation(operation)
    emitTopologyObservation('RINCON_COORD', 'GROUP-1', 'RINCON_COORD', 'RINCON_COORD,RINCON_FOLLOW')

    when:
    Map topology = appScript.readGroupOperationTopology(operation)
    appScript.advanceGroupTopologyOperation([operationId: operation.operationId])

    then:
    topology.fresh == true
    topology.consistent == true
    topology.authorityPlayerId == 'RINCON_COORD'
    topology.playerIds == ['RINCON_COORD', 'RINCON_FOLLOW']
    appScript.getActiveGroupOperation() == null
    appScript.getFreshGroupingContext('GROUP-DNI').mode == 'EXPLICIT'
    coordinator.commands.findAll { it.name == 'playerCreateGroup' }.empty
  }

  def "explicit group refreshes missing topology confirmation without repeating createGroup"() {
    given:
    appScript.startGroupTopologyOperation(group, 'EXPLICIT')
    Map operation = appScript.getActiveGroupOperation()
    operation.topologyMutationSent = true
    operation.lastCommand = 'createExactGroup'
    operation.lastCommandAt = appScript.now() - 11000L
    operation.topologyAttempt = 1
    appScript.saveActiveGroupOperation(operation)
    coordinator.commands.clear()

    when:
    appScript.advanceGroupTopologyOperation([operationId: operation.operationId])

    then:
    appScript.getActiveGroupOperation().lastCommand == 'refreshGroupTopology'
    coordinator.commands.find { it.name == 'playerGetGroupsFull' } != null
    coordinator.commands.find { it.name == 'playerCreateGroup' } == null
  }

  def "explicit group retries createGroup when every fresh follower still reports standalone"() {
    given:
    appScript.startGroupTopologyOperation(group, 'EXPLICIT')
    Map operation = appScript.getActiveGroupOperation()
    operation.topologyMutationSent = true
    operation.lastCommand = 'createExactGroup'
    operation.lastCommandAt = appScript.now() - 11000L
    operation.topologyAttempt = 1
    appScript.saveActiveGroupOperation(operation)
    coordinator.commands.clear()
    follower.commands.clear()
    emitTopologyObservation('RINCON_FOLLOW', 'GROUP-FOLLOW', 'RINCON_FOLLOW', 'RINCON_FOLLOW')

    when:
    appScript.advanceGroupTopologyOperation([operationId: operation.operationId])

    then:
    appScript.getActiveGroupOperation().lastCommand == 'createExactGroup'
    appScript.getActiveGroupOperation().topologyMutationSent == true
    appScript.getActiveGroupOperation().topologyAttempt == 2
    coordinator.commands.find { it.name == 'playerCreateGroup' }?.playerIds ==
        ['RINCON_COORD', 'RINCON_FOLLOW']
  }

  def "explicit group accepts an exact fresh follower roster when coordinator report is missing"() {
    given:
    appScript.startGroupTopologyOperation(group, 'EXPLICIT')
    Map operation = appScript.getActiveGroupOperation()
    emitTopologyObservation('RINCON_FOLLOW', 'GROUP-1', 'RINCON_COORD', 'RINCON_COORD,RINCON_FOLLOW')

    when:
    Map topology = appScript.readGroupOperationTopology(operation)

    then:
    topology.fresh == true
    topology.consistent == true
    topology.authorityPlayerId == 'RINCON_FOLLOW'
    topology.coordinatorId == 'RINCON_COORD'
    topology.playerIds == ['RINCON_COORD', 'RINCON_FOLLOW']
  }

  def "Favorite ID loads directly without topology queries or group mutations"() {
    when:
    appScript.processGroupCommandRequest([request: request('loadFavorite', [favoriteId: '42'], 1)])

    then:
    coordinator.commands.find { it.name == 'loadFavorite' } == [name: 'loadFavorite', favoriteId: '42']
    appScript.getActiveGroupOperation() == null
    [coordinator, follower, extra].every { SonosAppPlayerDouble player ->
      !player.commands.any { it.name in ['playerGetGroupsFull', 'playerCreateGroup', 'playerModifyGroupMembers'] }
    }
  }

  def "group favorite without an ID forwards null once to the current coordinator"() {
    when:
    appScript.processGroupCommandRequest([request: request('loadFavorite', [:], 1)])

    then:
    coordinator.commands.findAll { it.name == 'loadFavorite' } == [[name: 'loadFavorite', favoriteId: null]]
    appScript.getActiveGroupOperation() == null
  }

  def "group playlist without an ID forwards null once to the current coordinator"() {
    when:
    appScript.processGroupCommandRequest([request: request('loadPlaylist', [:], 1)])

    then:
    coordinator.commands.findAll { it.name == 'loadPlaylist' } == [[name: 'loadPlaylist', playlistId: null]]
  }

  def "group Favorite relay uses the currently reported coordinator"() {
    given:
    coordinator.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
    follower.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'

    when:
    appScript.processGroupCommandRequest([request: request('loadFavorite', [favoriteId: '42'], 1)])

    then:
    follower.commands.find { it.name == 'loadFavorite' } == [name: 'loadFavorite', favoriteId: '42']
    !coordinator.commands.any { it.name == 'loadFavorite' }
  }

  def "a negative group observation prevents stale cached topology from satisfying the operation"() {
    given:
    appScript.startGroupTopologyOperation(group, 'EXPLICIT')
    Map operation = appScript.getActiveGroupOperation()
    emitTopologyObservation('RINCON_COORD', 'GROUP-1', 'RINCON_COORD', 'RINCON_COORD,RINCON_FOLLOW')
    emitTopologyObservation('RINCON_FOLLOW', 'GROUP-1', 'RINCON_COORD', 'RINCON_COORD,RINCON_FOLLOW')
    emitTopologyObservation('RINCON_FOLLOW', null, null, '')

    when:
    Map topology = appScript.readGroupOperationTopology(operation)

    then:
    topology.fresh == true
    topology.consistent == false
    topology.observations.find { it.playerId == 'RINCON_FOLLOW' }.groupId == null
    appScript.getActiveGroupOperation() != null
  }

  def "queued group requests preserve order while Favorite loads stay one-shot"() {
    given:
    coordinator.currentValues.groupId = 'GROUP-COORD'
    coordinator.currentValues.groupCoordinatorId = 'RINCON_COORD'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD'
    follower.currentValues.groupId = 'GROUP-FOLLOW'
    follower.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
    follower.currentValues.groupPlayerIds = 'RINCON_FOLLOW'

    when:
    appScript.acceptGroupCommandRequest(request('loadFavorite', [favoriteId: '42'], 2))
    appScript.acceptGroupCommandRequest(request('on', [:], 1))
    runScheduledCallbacks()

    then:
    appScript.getActiveGroupOperation() == null
    // on() starts the topology operation, but Favorite still goes directly to the current coordinator.
    coordinator.commands.find { it.name == 'loadFavorite' }?.favoriteId == '42'
    coordinator.commands.find { it.name == 'playerCreateGroup' }?.playerIds == ['RINCON_COORD', 'RINCON_FOLLOW'] ||
      coordinator.commands.find { it.name == 'playerModifyGroupMembers' }?.add == ['RINCON_FOLLOW']
    !appScript.atomicState.containsKey('deferredGroupOperationCommands')
  }

  def "direct group requests from another app instance are rejected"() {
    when:
    appScript.groupAppRequest([channel: 'groupAppRequest', groupDni: 'OTHER-GROUP', requestId: 'OTHER-GROUP-1', command: 'on', args: [:]])

    then:
    !appScript.scheduled.any { it[1] == 'processGroupCommandRequest' }
  }

  def "direct group requests are accepted and each schedules its own processing callback"() {
    given:
    Map groupRequest = request('refresh', [:], 1)
    groupRequest.requestId = '6b684b7d-8f6c-4b18-9cf1-2eaad384bf5a'
    groupRequest.channel = 'groupAppRequest'

    when:
    Boolean accepted = appScript.groupAppRequest(groupRequest)

    then:
    accepted
    appScript.scheduled.count { List job -> job[1] == 'processGroupCommandRequest' && job[2].data.request.requestId == groupRequest.requestId } == 1
    group.events.empty
  }

  def "child attribute events are sent once without queueing or retrying"() {
    given:
    follower.metaClass.sendEvent = { Map event -> throw new RuntimeException('simulated failure') }

    when:
    appScript.sendChildAttributeEvents(follower, [transportStatus: 'playing'])
    appScript.sendChildAttributeEvents(extra, [transportStatus: 'paused'])

    then:
    extra.emittedAttributes().transportStatus == 'paused'
    !appScript.state.containsKey('pendingChildEvents')
    !appScript.state.containsKey('childStateDrainScheduled')
    !appScript.scheduled.any { List call -> call[1] == 'drainQueuedChildEvents' }
    appScript.logs.any { String line -> line.contains('Could not emit transportStatus') }
  }

  def "refused follower AVT publication is dropped without asking the coordinator to resend"() {
    given:
    appScript.childEventSink = { Object dni, Map event ->
      if(dni == follower.deviceNetworkId) {
        throw new RuntimeException('LimitExceededException: simulated load refusal')
      }
      appScript.children.find { Object child -> child.deviceNetworkId == dni }?.sendEvent(new LinkedHashMap(event))
    }

    when:
    appScript.sendAvtEventsToDni(follower.deviceNetworkId,
      [[name: 'currentShuffleMode', value: 'on']], false, coordinator.deviceNetworkId)

    then:
    coordinator.clearedAvtSentValues.isEmpty()
    follower.clearedAvtSentValues.isEmpty()
    appScript.scheduled.collect { List job -> job[1] } == ['hubLoadRecoveryCheck']
  }

  def "a follower AVT publication that fails for another reason still asks the coordinator to resend"() {
    given:
    appScript.childEventSink = { Object dni, Map event ->
      if(dni == follower.deviceNetworkId) { throw new RuntimeException('simulated failure') }
    }

    when:
    appScript.sendAvtEventsToDni(follower.deviceNetworkId,
      [[name: 'currentShuffleMode', value: 'on']], false, coordinator.deviceNetworkId)

    then:
    coordinator.clearedAvtSentValues == [['currentShuffleMode']]
    appScript.scheduled.isEmpty()
  }

  def "a refused derived artwork size is dropped without requesting republication"() {
    given:
    group.currentValues.switch = 'on'
    appScript.childEventSink = { Object dni, Map event ->
      if(event.name == 'albumArtMedium') { throw new RuntimeException('LimitExceededException') }
    }

    when:
    appScript.sendAvtEventsToDni(group.deviceNetworkId,
      [[name: 'albumArtURI', value: 'http://example.test/art.jpg']], true, coordinator.deviceNetworkId)

    then:
    coordinator.clearedAvtSentValues.isEmpty()
  }

  def "refused active group-device AVT publication is dropped without asking the coordinator to resend"() {
    given:
    group.currentValues.switch = 'on'
    appScript.childEventSink = { Object dni, Map event ->
      if(dni == group.deviceNetworkId) {
        throw new RuntimeException('LimitExceededException: simulated group load refusal')
      }
      appScript.children.find { Object child -> child.deviceNetworkId == dni }?.sendEvent(new LinkedHashMap(event))
    }

    when:
    appScript.sendAvtEventsToDni(group.deviceNetworkId,
      [[name: 'currentShuffleMode', value: 'on']], true, coordinator.deviceNetworkId)

    then:
    coordinator.clearedAvtSentValues.isEmpty()
    appScript.scheduled.collect { List job -> job[1] } == ['hubLoadRecoveryCheck']
  }

  def "child attribute events use the app's sendEvent by DNI and keep the unit"() {
    when:
    appScript.sendChildAttributeEvents(follower, [volume: [value: 12, unit: '%']])

    then:
    appScript.childEvents == [[device: follower.deviceNetworkId, name: 'volume', value: 12, unit: '%']]
  }

  def "hub load refusals are all attempted but warn once per interval"() {
    given:
    Integer attempts = 0
    appScript.childEventSink = { Object dni, Map event ->
      attempts++
      throw new RuntimeException('App 1814 generates excessive hub load')
    }

    when:
    appScript.sendChildAttributeEvents(follower, [groupName: 'A', groupId: 'B'])
    appScript.sendChildAttributeEvents(extra, [groupName: 'A', groupId: 'B'])

    then:
    attempts == 4
    appScript.logs.count { String line -> line.contains('Hub is refusing events') } == 1
    !appScript.logs.any { String line -> line.contains('Could not emit groupId') }
  }

  def "a refusal episode schedules one recovery check five minutes out"() {
    given:
    appScript.childEventSink = { Object dni, Map event -> throw new RuntimeException('App 1814 generates excessive hub load') }

    when:
    appScript.sendChildAttributeEvents(follower, [status: 'playing', mute: 'muted'])
    appScript.sendChildAttributeEvents(extra, [status: 'playing'])

    then:
    appScript.scheduled == [[appScript.HUB_LOAD_RECOVERY_QUIET_MS, 'hubLoadRecoveryCheck', [overwrite: true]]]
  }

  def "the recovery waits until refusals have stopped for five minutes"() {
    given:
    Long refusedAt = appScript.now() - 60000L
    appScript.withMemoryMap(appScript.HUB_LOAD_WARNING_MEMORY_KEY) { Map marks ->
      marks.lastRefusedAt = refusedAt
      marks.recoveryScheduled = true
    }

    when:
    appScript.hubLoadRecoveryCheck()

    then:
    appScript.scheduled.size() == 1
    appScript.scheduled[0][1] == 'hubLoadRecoveryCheck'
    (appScript.scheduled[0][0] as Long) > appScript.HUB_LOAD_RECOVERY_QUIET_MS - 61000L
    (appScript.scheduled[0][0] as Long) <= appScript.HUB_LOAD_RECOVERY_QUIET_MS - 60000L
    appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY) == null
  }

  def "a settled hub queues every enabled player once for a recovery session"() {
    given:
    extra.metaClass.isDisabled = { -> true }
    appScript.withMemoryMap(appScript.HUB_LOAD_WARNING_MEMORY_KEY) { Map marks ->
      marks.lastRefusedAt = appScript.now() - appScript.HUB_LOAD_RECOVERY_QUIET_MS - 1000L
      marks.recoveryScheduled = true
    }

    when:
    appScript.hubLoadRecoveryCheck()
    appScript.hubLoadRecoveryCheck()

    then:
    Map session = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    session.reason == appScript.HUB_LOAD_RECOVERY_REASON
    ((Map)session.registered).keySet() == [coordinator.deviceNetworkId, follower.deviceNetworkId] as Set
    appScript.logs.count { String line -> line.contains('setting up 2 players again') } == 1
  }

  def "the recovery waits for a running startup session to finish"() {
    given:
    createStartupSession('busy', 'player', [coordinator.deviceNetworkId])
    appScript.withMemoryMap(appScript.HUB_LOAD_WARNING_MEMORY_KEY) { Map marks ->
      marks.lastRefusedAt = appScript.now() - appScript.HUB_LOAD_RECOVERY_QUIET_MS - 1000L
      marks.recoveryScheduled = true
    }

    when:
    appScript.hubLoadRecoveryCheck()

    then:
    appScript.scheduled == [[appScript.HUB_LOAD_RECOVERY_BUSY_RETRY_MS, 'hubLoadRecoveryCheck', [overwrite: true]]]
    ((Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)).token == 'busy'
  }

  def "a new refusal episode soon after a recovery waits for the minimum interval"() {
    given:
    Long nowMs = appScript.now()
    appScript.withMemoryMap(appScript.HUB_LOAD_WARNING_MEMORY_KEY) { Map marks ->
      marks.lastRefusedAt = nowMs - appScript.HUB_LOAD_RECOVERY_QUIET_MS - 1000L
      marks.lastRecoveryAt = nowMs - 600000L
      marks.recoveryScheduled = true
    }

    when:
    appScript.hubLoadRecoveryCheck()

    then:
    appScript.scheduled.size() == 1
    (appScript.scheduled[0][0] as Long) > appScript.HUB_LOAD_RECOVERY_MIN_INTERVAL_MS - 601000L
    appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY) == null
  }

  def "a recovery session waits out the gap and then judges the hub with a fresh lag probe"() {
    given:
    Map session = createStartupSession('paced', 'playerLag', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.reason = appScript.HUB_LOAD_RECOVERY_REASON
    session.playerQueue = [coordinator.deviceNetworkId, follower.deviceNetworkId]
    session.playerIndex = 1
    session.lowLagReady = true
    session.lowLagCount = 2
    session.lastPlayerFinishedAt = appScript.now() - 5000L
    List<String> started = []
    appScript.metaClass.startupStartCurrentPlayer = { String token -> started << token }

    when:
    appScript.startupSequencerCallback([token: 'paced', action: 'lagReady'])

    then:
    started.isEmpty()
    session.lowLagReady == false
    session.lowLagCount == 0
    appScript.scheduled.size() == 1
    appScript.scheduled[0][1] == 'startupLagProbe'
    (appScript.scheduled[0][0] as Long) > appScript.HUB_LOAD_RECOVERY_PLAYER_GAP_MS - 6000L
    (appScript.scheduled[0][0] as Long) <= appScript.HUB_LOAD_RECOVERY_PLAYER_GAP_MS - 5000L
    appScript.scheduled[0][2].data.scheduledAt == session.lagWaitStartedAt

    when: 'the fresh probe reports the hub ready after the gap'
    session.lastPlayerFinishedAt = appScript.now() - appScript.HUB_LOAD_RECOVERY_PLAYER_GAP_MS - 1L
    session.lowLagReady = true
    appScript.startupSequencerCallback([token: 'paced', action: 'lagReady'])

    then:
    started == ['paced']
  }

  def "other sessions start the next player without a gap or idle check"() {
    given:
    Map session = createStartupSession('manual', 'playerLag', [follower.deviceNetworkId])
    session.reason = 'manual'
    session.playerQueue = [follower.deviceNetworkId]
    session.lowLagReady = true
    session.lastPlayerFinishedAt = appScript.now()
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [active: [correlationId: 'a1', playerIds: ['RINCON_FOLLOW']]]]
    List<String> started = []
    appScript.metaClass.startupStartCurrentPlayer = { String token -> started << token }

    when:
    appScript.startupSequencerCallback([token: 'manual', action: 'lagReady'])

    then:
    started == ['manual']
  }

  def "a recovery asks the player to set up only if idle, and a busy player waits and is asked again"() {
    given:
    Map session = createStartupSession('paced', 'playerLag', [follower.deviceNetworkId])
    session.reason = appScript.HUB_LOAD_RECOVERY_REASON
    session.playerQueue = [follower.deviceNetworkId]
    session.lowLagReady = true

    when:
    appScript.startupSequencerCallback([token: 'paced', action: 'lagReady'])

    then:
    follower.startupCalls == [[phase: 'full', token: 'paced', onlyIfIdle: true]]
    session.stage == 'player'

    when: 'the player reports it is busy instead of setting up'
    appScript.scheduled.clear()
    appScript.playerStartupPhaseCompleteBody(follower.deviceNetworkId, 'busy', 'paced', false)
    appScript.startupSequencerCallback([token: 'paced', action: 'ack'])

    then:
    session.stage == 'playerLag'
    session.currentDni == null
    session.playerIndex == 0
    session.lowLagReady == false
    session.recoveryBusySince[follower.deviceNetworkId] != null
    !session.registered[follower.deviceNetworkId].acks.containsKey('busy')
    appScript.scheduled.find { List job -> job[1] == 'startupLagProbe' }[0] == appScript.HUB_LOAD_RECOVERY_IDLE_RECHECK_MS

    when: 'the fresh probe reports the hub ready'
    Long firstBusy = session.recoveryBusySince[follower.deviceNetworkId]
    session.lowLagReady = true
    appScript.startupSequencerCallback([token: 'paced', action: 'lagReady'])

    then:
    follower.startupCalls.size() == 2
    session.stage == 'player'
    session.recoveryBusySince[follower.deviceNetworkId] == firstBusy

    when: 'the player completes setup'
    appScript.playerStartupPhaseCompleteBody(follower.deviceNetworkId, 'full', 'paced', false)
    appScript.startupSequencerCallback([token: 'paced', action: 'ack'])

    then:
    session.playerIndex == 1
    !session.recoveryBusySince.containsKey(follower.deviceNetworkId)
  }

  def "other sessions start players without the idle condition"() {
    given:
    Map session = createStartupSession('manual', 'playerLag', [follower.deviceNetworkId])
    session.reason = 'manual'
    session.playerQueue = [follower.deviceNetworkId]
    session.lowLagReady = true

    when:
    appScript.startupSequencerCallback([token: 'manual', action: 'lagReady'])

    then:
    follower.startupCalls == [[phase: 'full', token: 'manual', onlyIfIdle: false]]
  }

  def "a recovery treats an announcement or deferred command involving the player as busy"() {
    given:
    Map session = createStartupSession('paced', 'playerLag', [follower.deviceNetworkId])
    session.reason = appScript.HUB_LOAD_RECOVERY_REASON
    session.playerQueue = [follower.deviceNetworkId]
    session.lowLagReady = true
    List<String> started = []
    appScript.metaClass.startupStartCurrentPlayer = { String token -> started << token }

    when:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [active: null,
      pending: [[correlationId: 'queued', playerIds: ['RINCON_FOLLOW']]]]]
    appScript.startupSequencerCallback([token: 'paced', action: 'lagReady'])

    then:
    started.isEmpty()

    when:
    appScript.appMemory()['groupAnnouncementQueues'] = [:]
    appScript.atomicState.deferredGroupPlayerCommands = [[playerDni: follower.deviceNetworkId, command: 'play']]
    session.lowLagReady = true
    appScript.startupSequencerCallback([token: 'paced', action: 'lagReady'])

    then:
    started.isEmpty()

    when:
    appScript.atomicState.remove('deferredGroupPlayerCommands')
    session.lowLagReady = true
    appScript.startupSequencerCallback([token: 'paced', action: 'lagReady'])

    then:
    started == ['paced']
  }

  def "a player still busy after the longest wait is left alone and the recovery moves on"() {
    given:
    Map session = createStartupSession('paced', 'playerLag', [follower.deviceNetworkId, extra.deviceNetworkId])
    session.reason = appScript.HUB_LOAD_RECOVERY_REASON
    session.playerQueue = [follower.deviceNetworkId, extra.deviceNetworkId]
    session.lowLagReady = true
    session.recoveryBusySince = [(follower.deviceNetworkId): appScript.now() - appScript.HUB_LOAD_RECOVERY_IDLE_WAIT_MAX_MS]
    appScript.atomicState.deferredGroupPlayerCommands = [[playerDni: follower.deviceNetworkId, command: 'play']]
    List<String> started = []
    appScript.metaClass.startupStartCurrentPlayer = { String token -> started << token }

    when:
    appScript.startupSequencerCallback([token: 'paced', action: 'lagReady'])

    then:
    started.isEmpty()
    Map latest = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    latest.playerIndex == 1
    latest.playerTimings[follower.deviceNetworkId].reason == 'busy during hub load recovery'
    !latest.recoveryBusySince.containsKey(follower.deviceNetworkId)
    latest.lastPlayerFinishedAt != null
    appScript.logs.any { String line -> line.contains('stayed busy for 10 minutes') }
  }

  def "direct child event calls do not cache or suppress unchanged values"() {
    when:
    appScript.sendChildAttributeEvents(follower, [transportStatus: 'playing'])
    appScript.sendChildAttributeEvents(follower, [transportStatus: 'playing'])

    then:
    follower.events.count { Map event -> event.name == 'transportStatus' && event.value == 'playing' } == 2
    !appScript.state.containsKey('lastSentChildState')
  }

  // ---- Updater -----------------------------------------------------------------------------------------------
  private static final String UPDATER_SOURCE = 'definition(name: "x") // ' + ('padding ' * 30)

  private Map updaterManifest() {
    [version: '9.9.9',
     drivers: [[name: 'Drv', namespace: 'dwinks', location: 'https://github.com/DanielWinks/Hubitat-Public/releases/download/Drv.groovy']],
     apps: [[name: 'Sonos Advanced Controller', namespace: 'dwinks', location: 'https://github.com/DanielWinks/Hubitat-Public/releases/download/App.groovy', primary: true],
            [name: 'Child App', namespace: 'dwinks', location: 'https://github.com/DanielWinks/Hubitat-Public/releases/download/Child.groovy']]]
  }

  /** Answers every queued async request the way the hub and file host would, recording the order of the installs. */
  private List<Map> pumpUpdater(Closure override = null) {
    List<Map> installs = []
    Integer guard = 0
    while(!appScript.asyncCalls.isEmpty() && guard++ < 200) {
      Map call = appScript.asyncCalls.remove(0)
      Map work = appScript.atomicState.maintenanceWork as Map
      // The record must already name this request before it leaves, or a fast response would be discarded as stale.
      assert work?.activeRequestId == call.data.requestId
      assert !appScript.state.containsKey('maintenanceJob')
      AsyncResponse response = override?.call(call) ?: updaterResponse(call, installs)
      appScript."${call.cb}"(response, call.data)
    }
    return installs
  }

  private AsyncResponse updaterResponse(Map call, List<Map> installs) {
    String stage = call.data.stage
    switch(stage) {
      case 'login': return new AsyncResponse(status: 200, headers: ['Set-Cookie': 'session=abc; Path=/'], data: '')
      case 'verify':
      case 'download': return new AsyncResponse(status: 200, data: UPDATER_SOURCE)
      case 'appList': return new AsyncResponse(status: 200, data: JsonOutput.toJson([[id: 5, name: 'Sonos Advanced Controller', namespace: 'dwinks']]))
      case 'driverList': return new AsyncResponse(status: 200, data: JsonOutput.toJson([drivers: [[id: 7, type: 'usr', name: 'Drv', namespace: 'dwinks']]]))
      case 'codeVersion': return new AsyncResponse(status: 200, data: JsonOutput.toJson([version: 3]))
      case 'install':
        installs << [path: call.params.path, body: call.params.body]
        return call.params.path.endsWith('/save') ? new AsyncResponse(status: 302, headers: [Location: '/app/editor/1'], data: '') :
          new AsyncResponse(status: 200, data: JsonOutput.toJson([status: 'success']))
    }
    return new AsyncResponse(status: 500, data: '')
  }

  def "update installs every driver and app, creates missing code and updates the primary app last"() {
    given:
    appScript.state.updateAvailable = true
    appScript.state.latestVersion = '9.9.9'
    appScript.state.latestManifest = updaterManifest()
    appScript.clearHubCookie()

    when:
    appScript.installUpdate()
    List<Map> installs = pumpUpdater()

    then:
    installs*.path == ['/driver/ajax/update', '/app/save', '/app/ajax/update']
    installs.every { it.body instanceof String }
    installs[2].body.startsWith('id=5&version=3&source=')
    java.net.URLDecoder.decode(installs[2].body.substring(installs[2].body.indexOf('source=') + 7), 'UTF-8') == UPDATER_SOURCE
    appScript.atomicState.maintenanceWork == null
    appScript.state.updateAvailable == false
  }

  def "update downloads every file before installing anything and installs nothing when one is missing"() {
    given:
    appScript.state.updateAvailable = true
    appScript.state.latestVersion = '9.9.9'
    appScript.state.latestManifest = updaterManifest()
    appScript.clearHubCookie()

    when:
    appScript.installUpdate()
    List<Map> installs = pumpUpdater { Map call ->
      call.data.stage == 'verify' && call.params.uri.contains('Child') ? new AsyncResponse(status: 404, data: 'Not Found') : null
    }

    then:
    installs.isEmpty()
    appScript.atomicState.maintenanceWork == null
    appScript.state.updateAvailable == true
  }

  def "a failed primary update keeps the update offered and clears the work record"() {
    given:
    appScript.state.updateAvailable = true
    appScript.state.latestVersion = '9.9.9'
    appScript.state.latestManifest = updaterManifest()
    appScript.clearHubCookie()

    when:
    appScript.installUpdate()
    List<Map> installs = pumpUpdater { Map call ->
      call.data.stage == 'install' && call.params.path == '/app/ajax/update' ? new AsyncResponse(status: 200, data: JsonOutput.toJson([status: 'error'])) : null
    }

    then:
    installs.size() == 2
    appScript.atomicState.maintenanceWork == null
    appScript.state.updateAvailable == true
  }

  def "a stale or duplicate maintenance callback is ignored"() {
    given:
    appScript.state.updateAvailable = true
    appScript.state.latestVersion = '9.9.9'
    appScript.state.latestManifest = updaterManifest()
    appScript.clearHubCookie()
    appScript.installUpdate()
    Map call = appScript.asyncCalls.remove(0)

    when:
    appScript.maintenanceHttpCallback(new AsyncResponse(status: 200, headers: ['Set-Cookie': 'a=b'], data: ''), call.data)
    Integer after = appScript.asyncCalls.size()
    appScript.maintenanceHttpCallback(new AsyncResponse(status: 200, headers: ['Set-Cookie': 'a=b'], data: ''), call.data)

    then:
    after == 1
    appScript.asyncCalls.size() == 1
  }

  def "an expired work record allows a new install and a live one blocks it"() {
    given:
    appScript.state.updateAvailable = true
    appScript.state.latestVersion = '9.9.9'
    appScript.state.latestManifest = updaterManifest()
    appScript.atomicState.maintenanceWork = [id: 'old', deadline: appScript.now() - 1L]

    when:
    appScript.installUpdate()

    then:
    appScript.atomicState.maintenanceWork.id != 'old'

    when:
    String liveId = appScript.atomicState.maintenanceWork.id
    appScript.installUpdate()

    then:
    appScript.atomicState.maintenanceWork.id == liveId
  }

  def "the watchdog finishes a primary update that was applied even though its callback never arrived"() {
    given:
    appScript.state.updateAvailable = true
    appScript.state.latestVersion = '9.9.9'
    appScript.state.latestManifest = updaterManifest()
    appScript.metaClass.getCurrentVersion = { -> '9.9.9' }
    appScript.atomicState.maintenanceWork = [id: 'job', phase: 'install', stage: 'install', activeRequestId: 'req', version: '9.9.9',
      errors: [], index: 2, updated: false, deadline: appScript.now() + 1000L,
      queue: [[kind: 'driver', name: 'Drv'], [kind: 'app', name: 'Child App'], [kind: 'app', name: 'Sonos Advanced Controller', primary: true]]]

    when:
    appScript.maintenanceWatchdog([jobId: 'job', requestId: 'req'])

    then:
    appScript.atomicState.maintenanceWork == null
    appScript.state.updateAvailable == false
  }

  def "the watchdog recovers a reverted record once its deadline has passed but leaves a live one alone"() {
    given:
    appScript.atomicState.maintenanceWork = [id: 'job', phase: 'install', stage: 'download', activeRequestId: 'older', version: '9.9.9',
      errors: [], index: 1, updated: false, deadline: appScript.now() + 60000L,
      queue: [[kind: 'driver', name: 'Drv', namespace: 'dwinks'], [kind: 'driver', name: 'Drv2', namespace: 'dwinks'],
        [kind: 'driver', name: 'Drv3', namespace: 'dwinks', location: 'https://github.com/DanielWinks/Hubitat-Public/releases/download/Drv3.groovy']]]

    when: 'the record is live and its request id differs'
    appScript.maintenanceWatchdog([jobId: 'job', requestId: 'newer'])

    then:
    appScript.atomicState.maintenanceWork.id == 'job'
    appScript.atomicState.maintenanceWork.activeRequestId == 'older'

    when: 'its deadline has passed'
    appScript.atomicState.maintenanceWork = appScript.atomicState.maintenanceWork + [deadline: appScript.now() - 1L]
    appScript.maintenanceWatchdog([jobId: 'job', requestId: 'newer'])

    then: 'the stuck step is failed and the job moves on to the next item'
    appScript.atomicState.maintenanceWork.errors.size() == 1
    appScript.atomicState.maintenanceWork.index == 2
    appScript.asyncCalls.size() == 1
    appScript.asyncCalls[0].params.uri.endsWith('Drv3.groovy')
  }

  def "a recovered stall re-reads the code version and does not fail a file that was installed"() {
    given:
    appScript.atomicState.maintenanceWork = [id: 'job', phase: 'install', stage: 'download', activeRequestId: 'req', version: '9.9.9',
      errors: [], index: 0, updated: false, codeId: 7, codeVersion: 5, appIds: [:], driverIds: [:], deadline: appScript.now() + 1000L,
      queue: [[kind: 'driver', name: 'Drv', namespace: 'dwinks']]]

    when:
    appScript.maintenanceWatchdog([jobId: 'job', requestId: 'req'])
    Map call = appScript.asyncCalls.remove(0)

    then:
    call.params.path == '/driver/ajax/code'
    appScript.atomicState.maintenanceWork.stage == 'recheck'

    when: 'the installed version moved on'
    appScript.maintenanceHttpCallback(new AsyncResponse(status: 200, data: '{"version":6}'), call.data)

    then:
    appScript.atomicState.maintenanceWork == null
    appScript.state.updateAvailable == false
  }

  def "a manifest entry outside the project's releases voids the whole queue"() {
    given:
    Map manifest = updaterManifest()
    manifest.apps[0].location = 'http://evil/App.groovy'

    expect:
    appScript.buildMaintenanceQueue(manifest).isEmpty()
    !appScript.buildMaintenanceQueue(updaterManifest()).isEmpty()
  }

  def "a manifest with a foreign or path-climbing location installs nothing and keeps the update offered"() {
    given:
    appScript.state.updateAvailable = true
    appScript.state.latestVersion = '9.9.9'
    Map manifest = updaterManifest()
    manifest.apps[0].location = locationValue
    appScript.state.latestManifest = manifest

    when:
    appScript.installUpdate()

    then:
    appScript.atomicState.maintenanceWork == null
    appScript.asyncCalls.isEmpty()
    appScript.state.updateAvailable == true
    appScript.state.updateError

    where:
    locationValue << ['http://evil/App.groovy',
      'https://github.com/DanielWinks/Hubitat-Public/releases/download/%2e%2e/%2E%2e/x/App.groovy',
      'https://github.com/DanielWinks/Hubitat-Public/releases/download/../../../evil/App.groovy']
  }

  def "form bodies are URL encoded strings that decode back exactly"() {
    given:
    String awkward = 'a+b&c=d%e\n"quote" caf\u00e9'

    when:
    String body = appScript.formUrlEncode([id: 5, source: awkward])

    then:
    body.startsWith('id=5&source=')
    java.net.URLDecoder.decode(body.substring('id=5&source='.length()), 'UTF-8') == awkward
    appScript.hubLoginParams().body instanceof String
  }

  def "code revision 6 removes the retired maintenance state"() {
    given:
    appScript.state.maintenanceJob = [id: 'stuck', source: 'x']
    appScript.state.versionCheckJob = [id: 'old']

    when:
    appScript.migrateCodeRevision6()

    then:
    !appScript.state.containsKey('maintenanceJob')
    !appScript.state.containsKey('versionCheckJob')
  }

  def "a newly created alarm manager is subscribed without waiting for configure"() {
    when:
    appScript.ensureAlarmManagerDevice('HOUSE-1')
    appScript.ensureAlarmManagerDevice('HOUSE-1')

    then:
    appScript.subscriptions.count { it[1] == 'sonosAlarmRequest' && it[2] == 'alarmRequestHandler' } == 1
  }

  def "code revision 5 subscribes the alarm children that already exist"() {
    given:
    SonosAppPlayerDouble alarmManager = new SonosAppPlayerDouble(deviceNetworkId: '259-SonosAlarmManager-HOUSE-1', displayName: 'Alarm Manager')
    SonosAppPlayerDouble alarmSwitch = new SonosAppPlayerDouble(deviceNetworkId: '259-SonosAlarm-HOUSE-1-7', displayName: 'Alarm')
    appScript.children << alarmManager
    appScript.children << alarmSwitch
    appScript.app.children = appScript.children

    when:
    appScript.migrateCodeRevision5()

    then:
    appScript.subscriptions.findAll { it[1] == 'sonosAlarmRequest' }*.getAt(0).toSet().size() == 2
  }

  def "alarm device request event dispatches through the parent app handler"() {
    given:
    SonosAppPlayerDouble alarmManager = new SonosAppPlayerDouble(
      deviceNetworkId: '259-SonosAlarmManager-HOUSE-1', displayName: 'Alarm Manager')
    appScript.children << alarmManager
    appScript.app.children = appScript.children
    List<String> refreshedHouseholds = []
    appScript.metaClass.refreshSonosAlarmsForHousehold = { String householdId ->
      refreshedHouseholds << householdId
    }

    when:
    appScript.alarmRequestHandler([value: JsonOutput.toJson([
      version: 1, channel: 'alarmManager', action: 'refresh', sourceDni: alarmManager.deviceNetworkId,
      householdId: 'HOUSE-1', requestId: 'alarm-request-1', args: [:]
    ])] as Event)

    then:
    refreshedHouseholds == ['HOUSE-1']
  }

  def "alarm manager and switch requests dispatch every action with decoded arguments"() {
    given:
    String managerDni = '259-SonosAlarmManager-HOUSE-1'
    String switchDni = '259-SonosAlarm-HOUSE-1-ALARM-1'
    SonosAppPlayerDouble alarmManager = new SonosAppPlayerDouble(deviceNetworkId: managerDni)
    SonosAppPlayerDouble alarmSwitch = new SonosAppPlayerDouble(deviceNetworkId: switchDni)
    appScript.children << alarmManager
    appScript.children << alarmSwitch
    appScript.app.children = appScript.children
    List<List> calls = []
    appScript.metaClass.refreshSonosAlarmsForHousehold = { String householdId -> calls << ['refresh', householdId] }
    appScript.metaClass.createSonosAlarm = { String householdId, Map args -> calls << ['create', householdId, args] }
    appScript.metaClass.createSonosAlarmFromCatalogSource = { String householdId, String type, String id, Map args -> calls << ['createFromCatalogSource', householdId, type, id, args] }
    appScript.metaClass.destroySonosAlarm = { String householdId, String id, String room -> calls << ['destroy', householdId, id, room] }
    appScript.metaClass.setSonosAlarmEnabled = { String dni, Boolean value -> calls << ['setEnabled', dni, value] }
    appScript.metaClass.setSonosAlarmTime = { String dni, String value -> calls << ['setTime', dni, value] }
    appScript.metaClass.setSonosAlarmVolume = { String dni, Integer value -> calls << ['setVolume', dni, value] }
    appScript.metaClass.setSonosAlarmRecurrence = { String dni, String value -> calls << ['setRecurrence', dni, value] }
    appScript.metaClass.setSonosAlarmDuration = { String dni, String value -> calls << ['setDuration', dni, value] }
    appScript.metaClass.setSonosAlarmRoom = { String dni, String value -> calls << ['setRoom', dni, value] }
    appScript.metaClass.setSonosAlarmSource = { String dni, String uri, String metadata -> calls << ['setSource', dni, uri, metadata] }
    appScript.metaClass.setSonosAlarmPlayMode = { String dni, String value -> calls << ['setPlayMode', dni, value] }
    appScript.metaClass.setSonosAlarmIncludeGroupedRooms = { String dni, Boolean value -> calls << ['setIncludeGroupedRooms', dni, value] }
    Closure sendRequest = { String channel, String action, String dni, Object value = null, Map args = [:] ->
      Map request = [version: 1, channel: channel, action: action, sourceDni: dni,
        requestId: "${channel}-${action}", args: args]
      if(channel == 'alarmManager') { request.householdId = 'HOUSE-1' }
      if(value != null) { request.value = value }
      appScript.alarmRequestHandler([value: JsonOutput.toJson(request)] as Event)
    }

    when:
    sendRequest('alarmManager', 'create', managerDni, null, [Volume: '5'])
    sendRequest('alarmManager', 'createFromCatalogSource', managerDni, null,
      [sourceType: 'favorite', sourceId: '42', Volume: '5'])
    sendRequest('alarmManager', 'destroy', managerDni, null, [alarmId: '42', roomUuid: 'RINCON-1'])
    sendRequest('alarmSwitch', 'setEnabled', switchDni, true)
    sendRequest('alarmSwitch', 'refresh', switchDni, 'HOUSE-1')
    sendRequest('alarmSwitch', 'setTime', switchDni, '07:30:00')
    sendRequest('alarmSwitch', 'setVolume', switchDni, 5)
    sendRequest('alarmSwitch', 'setRecurrence', switchDni, 'WEEKDAYS')
    sendRequest('alarmSwitch', 'setDuration', switchDni, '00:15:00')
    sendRequest('alarmSwitch', 'setRoom', switchDni, 'RINCON-1')
    sendRequest('alarmSwitch', 'setSource', switchDni, [programUri: 'uri', programMetadata: 'meta'])
    sendRequest('alarmSwitch', 'setPlayMode', switchDni, 'NORMAL')
    sendRequest('alarmSwitch', 'setIncludeGroupedRooms', switchDni, true)

    then:
    calls*.first() == ['create', 'createFromCatalogSource', 'destroy', 'setEnabled', 'refresh',
      'setTime', 'setVolume', 'setRecurrence', 'setDuration', 'setRoom', 'setSource',
      'setPlayMode', 'setIncludeGroupedRooms']
    calls[0][1..2] == ['HOUSE-1', [Volume: '5']]
    calls[1][1..3] == ['HOUSE-1', 'favorite', '42']
    calls[2] == ['destroy', 'HOUSE-1', '42', 'RINCON-1']
    calls[3..-1].every { List call -> call[1] == switchDni || call[0] == 'refresh' }
    calls.find { List call -> call[0] == 'setVolume' } == ['setVolume', switchDni, 5]
    calls.find { List call -> call[0] == 'setSource' } == ['setSource', switchDni, 'uri', 'meta']
  }

  def "Sonos alarm bounded XML parsing handles namespace prefixes in both XML layers"() {
    given:
    String alarmList = '<a:CurrentAlarmList xmlns:a="urn:sonos:alarms">' +
      '<a:Alarm ID="alarm-1" StartTime="07:15:00"/>' +
      '<a:Alarm ID="alarm-2" StartTime="08:30:00" StartLocalTime="08:30:00"/>' +
      '<a:Alarm StartTime="09:00:00"/></a:CurrentAlarmList>'
    String response = '<s:Envelope xmlns:s="urn:soap"><s:Body><u:GetZoneGroupAttributesResponse xmlns:u="urn:sonos:service">' +
      '<r:CurrentAlarmList xmlns:r="urn:sonos:response">' + StringEscapeUtils.escapeXml10(alarmList) +
      '</r:CurrentAlarmList></u:GetZoneGroupAttributesResponse></s:Body></s:Envelope>'

    when:
    List<Map> alarms = appScript.parseSonosAlarmList(response)

    then:
    alarms == [
      [ID: 'alarm-1', StartTime: '07:15:00', StartLocalTime: '07:15:00'],
      [ID: 'alarm-2', StartTime: '08:30:00', StartLocalTime: '08:30:00']
    ]
  }

  def "each AlarmClock notification is processed from its own execution and merges partial values"() {
    given:
    coordinator.dataValues.householdId = 'HOUSE-1'
    appScript.app.children = appScript.children
    appScript.settings.enableAlarmSwitches = true
    Closure refreshes = { -> appScript.asyncCalls.findAll { Map call -> call.cb == 'sonosAlarmListCallback' }*.data.householdId }

    when:
    appScript.putPlayerUpnpEvents([service: 'AlarmClock', sourceDni: coordinator.deviceNetworkId,
      values: [AlarmListVersion: 'V1', TimeZone: 'tz-1']])
    appScript.putPlayerUpnpEvents([service: 'AlarmClock', sourceDni: coordinator.deviceNetworkId,
      values: [AlarmListVersion: 'V2']])
    runScheduledCallbacks()

    then:
    refreshes() == ['HOUSE-1', 'HOUSE-1']
    appScript.getAlarmClockHouseholdState('HOUSE-1').values == [AlarmListVersion: 'V2', TimeZone: 'tz-1']
    appScript.getAlarmClockHouseholdState('HOUSE-1').requestedVersion == 'V2'

    when: 'the same version arrives again while its refresh is in flight'
    appScript.processAlarmClockNotification([sourceDni: coordinator.deviceNetworkId, values: [AlarmListVersion: 'V2']])

    then:
    refreshes() == ['HOUSE-1', 'HOUSE-1']

    when: 'the list response records the fetched version'
    appScript.updateAlarmClockHouseholdState('HOUSE-1', [lastFetchedVersion: 'V2', requestedVersion: null])
    appScript.processAlarmClockNotification([sourceDni: coordinator.deviceNetworkId, values: [AlarmListVersion: 'V2']])
    appScript.processAlarmClockNotification([sourceDni: coordinator.deviceNetworkId, values: [AlarmListVersion: 'V3']])

    then:
    refreshes() == ['HOUSE-1', 'HOUSE-1', 'HOUSE-1']
  }

  def "AlarmClock version change does not refresh switches when alarm switches are disabled"() {
    given:
    coordinator.dataValues.householdId = 'HOUSE-1'
    appScript.app.children = appScript.children
    appScript.settings.enableAlarmSwitches = false
    Closure refreshes = { -> appScript.asyncCalls.findAll { Map call -> call.cb == 'sonosAlarmListCallback' }*.data.householdId }

    when:
    appScript.processAlarmClockNotification([sourceDni: coordinator.deviceNetworkId, values: [AlarmListVersion: 'V1']])

    then:
    refreshes().isEmpty()
  }

  def "AlarmClock partial metadata updates the manager without clearing earlier values"() {
    given:
    coordinator.dataValues.householdId = 'HOUSE-1'
    appScript.settings.enableAlarmSwitches = false
    SonosAppPlayerDouble manager = new SonosAppPlayerDouble(deviceNetworkId: "${appScript.app.id}-SonosAlarmManager-HOUSE-1")
    appScript.children << manager
    appScript.app.children = appScript.children

    when:
    appScript.processAlarmClockNotification([sourceDni: coordinator.deviceNetworkId,
      values: [TimeZone: 'tz-1', TimeServer: 'time.example', Bogus: 'x']])
    appScript.processAlarmClockNotification([sourceDni: coordinator.deviceNetworkId, values: [DateFormat: 'DMY']])

    then:
    manager.emittedAttributes() == [sonosTimeZone: 'tz-1', sonosTimeServer: 'time.example', sonosDateFormat: 'DMY']
    manager.events.every { Map event -> event.name != 'sonosTimeGeneration' }
    appScript.getAlarmClockHouseholdState('HOUSE-1').values == [TimeZone: 'tz-1', TimeServer: 'time.example', DateFormat: 'DMY']
  }

  def "ListAlarms response updates switches, removes missing ones, and records the list version"() {
    given:
    coordinator.dataValues.householdId = 'HOUSE-1'
    appScript.settings.enableAlarmSwitches = true
    String keptDni = "${appScript.app.id}-SonosAlarm-HOUSE-1-A1"
    String goneDni = "${appScript.app.id}-SonosAlarm-HOUSE-1-A2"
    SonosAppPlayerDouble kept = new SonosAppPlayerDouble(deviceNetworkId: keptDni)
    SonosAppPlayerDouble gone = new SonosAppPlayerDouble(deviceNetworkId: goneDni)
    appScript.children << kept
    appScript.children << gone
    appScript.app.children = appScript.children
    appScript.state.sonosAlarmRefreshRequestIds = ['HOUSE-1': 'req-1']
    appScript.updateAlarmClockHouseholdState('HOUSE-1', [requestedVersion: 'V2'])
    String alarmList = '<Alarms><Alarm ID="A1" StartLocalTime="07:30:00" Enabled="1" Volume="12" RoomUUID="RINCON_COORD"/></Alarms>'
    String response = '<s:Envelope xmlns:s="urn:soap"><s:Body><u:ListAlarmsResponse xmlns:u="urn:sonos">' +
      '<CurrentAlarmList>' + StringEscapeUtils.escapeXml10(alarmList) + '</CurrentAlarmList>' +
      '<CurrentAlarmListVersion>V2</CurrentAlarmListVersion></u:ListAlarmsResponse></s:Body></s:Envelope>'

    expect:
    appScript.parseSonosAlarmListVersion(response) == 'V2'
    appScript.parseSonosAlarmListVersion('<broken') == null

    when:
    appScript.sonosAlarmListCallback(new hubitat.scheduling.AsyncResponse(status: 200, data: response),
      [householdId: 'HOUSE-1', requestId: 'req-1'])

    then:
    kept.emittedAttributes().alarmTime == '07:30:00'
    kept.emittedAttributes().alarmVolume == 12
    !appScript.children.any { it.deviceNetworkId == goneDni }
    appScript.getAlarmClockHouseholdState('HOUSE-1').lastFetchedVersion == 'V2'
    !appScript.getAlarmClockHouseholdState('HOUSE-1').containsKey('requestedVersion')
  }

  def "an alarm start time that arrives before running state is retained and cleared when the alarm ends"() {
    given:
    coordinator.dataValues.householdId = 'HOUSE-1'
    appScript.app.children = appScript.children
    SonosAppPlayerDouble alarmOne = new SonosAppPlayerDouble(deviceNetworkId: "${appScript.app.id}-SonosAlarm-HOUSE-1-1")
    appScript.children << alarmOne
    appScript.app.children = appScript.children

    when: 'only the start time arrives first'
    appScript.putPlayerUpnpEvents([service: 'AlarmRunning', sourceDni: coordinator.deviceNetworkId,
      values: [AlarmLoggedStartTime: 'T9']])
    runScheduledCallbacks()

    then:
    alarmOne.events.isEmpty()

    when: 'running state follows'
    appScript.putPlayerUpnpEvents([service: 'AlarmRunning', sourceDni: coordinator.deviceNetworkId,
      values: [AlarmRunning: '1', AlarmIDRunning: '1']])
    runScheduledCallbacks()

    then:
    alarmOne.emittedAttributes() == [alarmRunning: 'true', alarmLoggedStartTime: 'T9']

    when: 'the alarm ends'
    appScript.putPlayerUpnpEvents([service: 'AlarmRunning', sourceDni: coordinator.deviceNetworkId,
      values: [AlarmRunning: '0', AlarmIDRunning: '']])
    runScheduledCallbacks()

    then:
    !(appScript.state.alarmRunningByHousehold ?: [:]).containsKey('HOUSE-1')
  }

  def "AVT alarm-running state updates only the matching alarm switch and keeps enabled state separate"() {
    given:
    coordinator.dataValues.householdId = 'HOUSE-1'
    appScript.app.children = appScript.children
    SonosAppPlayerDouble alarmOne = new SonosAppPlayerDouble(deviceNetworkId: "${appScript.app.id}-SonosAlarm-HOUSE-1-1")
    SonosAppPlayerDouble alarmTwo = new SonosAppPlayerDouble(deviceNetworkId: "${appScript.app.id}-SonosAlarm-HOUSE-1-2")
    appScript.children << alarmOne
    appScript.children << alarmTwo
    appScript.app.children = appScript.children

    when: 'alarm 1 starts'
    appScript.putPlayerUpnpEvents([service: 'AlarmRunning', sourceDni: coordinator.deviceNetworkId,
      values: [AlarmRunning: '1', AlarmIDRunning: '1', AlarmLoggedStartTime: 'T1']])
    runScheduledCallbacks()

    then:
    alarmOne.emittedAttributes() == [alarmRunning: 'true', alarmLoggedStartTime: 'T1']
    alarmTwo.events.isEmpty()
    appScript.getRunningAlarmId('HOUSE-1') == '1'

    when: 'a partial event stops it, then alarm 2 starts'
    appScript.putPlayerUpnpEvents([service: 'AlarmRunning', sourceDni: coordinator.deviceNetworkId,
      values: [AlarmRunning: '0', AlarmIDRunning: '']])
    appScript.putPlayerUpnpEvents([service: 'AlarmRunning', sourceDni: coordinator.deviceNetworkId,
      values: [AlarmRunning: '1', AlarmIDRunning: '2']])
    runScheduledCallbacks()

    then:
    alarmOne.emittedAttributes().alarmRunning == 'false'
    alarmTwo.emittedAttributes().alarmRunning == 'true'
    !alarmOne.events.any { Map event -> event.name == 'switch' }
    !alarmTwo.events.any { Map event -> event.name == 'switch' }
    appScript.getRunningAlarmId('HOUSE-1') == '2'

    when: 'the alarm stops with no alarm ID reported'
    appScript.processAlarmRunningNotification([sourceDni: coordinator.deviceNetworkId, values: [AlarmRunning: '0']])

    then:
    alarmTwo.emittedAttributes().alarmRunning == 'false'
    appScript.getRunningAlarmId('HOUSE-1') == null
  }

  def "AVT alarm-running data from a player without a household is ignored"() {
    when:
    appScript.processAlarmRunningNotification([sourceDni: coordinator.deviceNetworkId, values: [AlarmRunning: '1', AlarmIDRunning: '1']])

    then:
    appScript.getRunningAlarmId('HOUSE-1') == null
    !appScript.state.containsKey('alarmRunningByHousehold')
  }

  def "Sonos alarm SOAP builder escapes values as XML text"() {
    when:
    String body = appScript.sonosAlarmSoapBody('CreateAlarm', [ProgramURI: 'x?a=1&b=<two>', Volume: 5, StartLocalTime: '07:30:00'])

    then:
    body.contains('<ProgramURI>x?a=1&amp;b=&lt;two&gt;</ProgramURI>')
    body.indexOf('<StartLocalTime>') < body.indexOf('<ProgramURI>')
    body.indexOf('<ProgramURI>') < body.indexOf('<Volume>')
  }

  def "Sonos alarm SOAP builder emits only the arguments an action defines, in Sonos order"() {
    expect:
    appScript.sonosAlarmSoapBody('ListAlarms', [sourceType: 'favorite']).contains('<u:ListAlarms xmlns:u="urn:schemas-upnp-org:service:AlarmClock:1"></u:ListAlarms>')
    appScript.sonosAlarmSoapBody('DestroyAlarm', [ID: '12', Volume: 3]).contains('<u:DestroyAlarm xmlns:u="urn:schemas-upnp-org:service:AlarmClock:1"><ID>12</ID></u:DestroyAlarm>')
    String update = appScript.sonosAlarmSoapBody('UpdateAlarm', [Enabled: '1', ID: '12', IncludeLinkedZones: '0', ProgramMetaData: ''])
    update.indexOf('<ID>') < update.indexOf('<Enabled>')
    update.contains('<ProgramMetaData></ProgramMetaData>')
    !update.contains('sourceType')
  }

  def "Sonos alarm SOAP builder escapes DIDL metadata once and round-trips"() {
    given:
    String didl = '<DIDL-Lite><item id="a&b"><dc:title>Caf\u00e9 "Mix"</dc:title></item></DIDL-Lite>'

    when:
    String body = appScript.sonosAlarmSoapBody('CreateAlarm', [ProgramMetaData: didl])
    String escaped = (body =~ /<ProgramMetaData>(.*)<\/ProgramMetaData>/)[0][1]
    String roundTripped = new XmlSlurper().parseText('<x>' + escaped + '</x>').text()

    then:
    roundTripped == didl
    !body.contains('&amp;amp;')
  }

  def "Sonos alarm list keeps an empty ProgramMetaData and drops absent attributes"() {
    given:
    String inner = '<Alarms><Alarm ID="9" StartTime="03:00:00" ProgramMetaData="" Enabled="1" RoomUUID="RINCON_X"/></Alarms>'
    String outer = '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:ListAlarmsResponse xmlns:u="urn:schemas-upnp-org:service:AlarmClock:1"><CurrentAlarmList>' +
      groovy.xml.XmlUtil.escapeXml(inner) + '</CurrentAlarmList></u:ListAlarmsResponse></s:Body></s:Envelope>'

    when:
    List<Map> alarms = appScript.parseSonosAlarmList(outer)

    then:
    alarms.size() == 1
    alarms[0].containsKey('ProgramMetaData')
    alarms[0].ProgramMetaData == ''
    !alarms[0].containsKey('ProgramURI')
  }

  def "player app policy refresh requests update policy snapshots from new executions"() {
    given:
    appScript.settings.groupAnnouncementMode = 'alwaysNonInterrupting'
    appScript.settings.highPriorityAnnouncementMode = 'alwaysCoordinatorStream'

    when:
    appScript.playerAppRequestHandler([value: JsonOutput.toJson([
      version: 1, channel: 'playerAppRequest', action: 'refreshPolicy',
      sourceDni: coordinator.deviceNetworkId, requestId: 'policy-request', args: [:]
    ])] as Event)

    then: 'the request is acknowledged and deferred; nothing is written to a child inline'
    coordinator.dataValues.announcementCommandModes == null

    when:
    runScheduledCallbacks(['refreshPlayerPolicyCallback'])

    then:
    Map modes = new groovy.json.JsonSlurper().parseText(coordinator.dataValues.announcementCommandModes as String) as Map
    modes.speak == 'alwaysNonInterrupting'
    modes.playTrack == 'alwaysNonInterrupting'
    modes.playTrackAndRestore == 'alwaysNonInterrupting'
    modes.playHighPriorityTTS == 'alwaysCoordinatorStream'
    modes.playHighPriorityTrack == 'alwaysCoordinatorStream'
    !coordinator.dataValues.containsKey('useAudioClipForAirPlay')
  }

  def "changing one per-command announcement setting refreshes its policy without changing others"() {
    given:
    appScript.settings.groupAnnouncementMode = 'alwaysNonInterrupting'
    appScript.settings.highPriorityAnnouncementMode = 'alwaysNonInterrupting'
    appScript.refreshPlayerAnnouncementPolicySnapshots(true)

    when:
    appScript.handleNewUiSettingChange('newUiSetting|announcementMode_playTrackAndRestore|alwaysCoordinatorStream')

    then:
    Map coordModes = new groovy.json.JsonSlurper().parseText(coordinator.dataValues.announcementCommandModes as String) as Map
    Map followerModes = new groovy.json.JsonSlurper().parseText(follower.dataValues.announcementCommandModes as String) as Map
    coordModes.speak == 'alwaysNonInterrupting'
    coordModes.playTrackAndRestore == 'alwaysCoordinatorStream'
    followerModes.speak == 'alwaysNonInterrupting'
    followerModes.playTrackAndRestore == 'alwaysCoordinatorStream'
  }

  def "duplicate enum setting selection is ignored without updating or firing an event"() {
    given:
    appScript.settings.announcementMode_playHighPriorityTTS = 'alwaysCoordinatorStream'

    when:
    appScript.handleNewUiSettingChange('newUiSetting|announcementMode_playHighPriorityTTS|alwaysCoordinatorStream')

    then:
    appScript.app.updatedSettings.isEmpty()
    appScript.app.events.isEmpty()
    appScript.logs.any { String message -> message.contains('Ignoring duplicate custom setting') }

    when:
    appScript.handleNewUiSettingChange('newUiSetting|announcementMode_playHighPriorityTTS|alwaysNonInterrupting')

    then:
    appScript.app.updatedSettings['announcementMode_playHighPriorityTTS'] == 'alwaysNonInterrupting'
    appScript.app.events.count { Map event -> event.name == 'newUiSettings' } == 1
  }

  def "ttsBoostAmount zero applies zero boost instead of falling back to ten"() {
    given:
    appScript.playerPreferencesUpdated([
      deviceDni: coordinator.deviceNetworkId,
      preferences: [ttsBoostAmount: 0]
    ])
    coordinator.currentValues.volume = 25

    when:
    appScript.enqueuePlayerAudioClip(coordinator, [uri: 'http://hub.local/tts/zero-boost.mp3', correlationId: 'zero-boost'])

    then:
    Map post = appScript.asyncCalls.find { Map call -> call.cb == 'audioClipPostCallback' }
    Map body = new groovy.json.JsonSlurper().parseText(post.params.body as String) as Map
    body.volume == 25
  }

  def "group playTrack and playTrackAndRestore respect their own announcement mode settings"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.isGrouped = 'on'
    coordinator.currentValues.isGroupCoordinator = 'on'
    coordinator.currentValues.status = 'playing'
    appScript.settings.announcementMode_playTrack = 'alwaysCoordinatorStream'
    appScript.settings.announcementMode_playTrackAndRestore = 'alwaysNonInterrupting'

    when: 'playTrack is called on the group with alwaysCoordinatorStream'
    appScript.processGroupCommandRequest([request: request('playTrack', [uri: 'http://hub.local/music.mp3', volume: '45', sourceCommand: 'playTrack'])])

    then: 'it routes straight to coordinator devicePlayTrack without queueing an audioClip'
    coordinator.commands.any { Map cmd -> cmd.name == 'devicePlayTrack' && cmd.uri == 'http://hub.local/music.mp3' }
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.isEmpty()

    when: 'playTrackAndRestore is called on the group with alwaysNonInterrupting'
    appScript.processGroupCommandRequest([request: request('playAudioClip', [uri: 'http://hub.local/alert.mp3', volume: '100', sourceCommand: 'playTrackAndRestore'])])
    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])

    then: 'it dispatches synchronized audioClips with volume 100'
    List<Map> posts = appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }
    posts.size() == 2
    posts.every { Map post ->
      Map body = new groovy.json.JsonSlurper().parseText(post.params.body as String) as Map
      body.volume == 100 && body.streamUrl == 'http://hub.local/alert.mp3'
    }
  }

  def "active group TTS sends POSTs to every player"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.isGrouped = 'on'
    coordinator.currentValues.isGroupCoordinator = 'on'
    coordinator.currentValues.status = 'playing'
    String correlationId = 'test-tts-correlation'

    when:
    appScript.processGroupCommandRequest([request: request('playAudioClip', [
      uri: 'http://example.test/tts.mp3', volume: '15', duration: 2,
      correlationId: correlationId
    ])])

    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])
    then:
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 2
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.every { Map call ->
      call.params.uri.endsWith('/api/v1/players/local/audioClip') &&
        new JsonSlurper().parseText(call.params.body as String).streamUrl == 'http://example.test/tts.mp3'
    }
    appScript.appMemoryMap('audioClipQueuesByPlayer').size() == 2
  }

  def "group TTS uses only the group chime setting"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.settings.chimeBeforeStandardPriorityTTS = true
    follower.settings.chimeBeforeStandardPriorityTTS = false
    coordinator.settings.chimeBeforeHighPriorityTTS = false
    follower.settings.chimeBeforeHighPriorityTTS = true
    Map item = [correlationId: 'group-chime-policy', uri: 'http://example.test/tts.mp3',
      volume: '10', duration: 5, isTts: true]

    when: 'no group preference is supplied'
    appScript.dispatchGroupAnnouncementClip(item, [coordinator, follower], false)
    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])

    then: 'individual player preferences are ignored'
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 2
    appScript.asyncCalls.every { Map call ->
      (new JsonSlurper().parseText(call.params.body as String) as Map).clipType != 'CHIME'
    }

    when: 'the group preference enables a standard TTS chime'
    appScript.appMemory()['audioClipQueuesByPlayer'] = [:]
    appScript.asyncCalls.clear()
    item.chimeBeforeStandardPriorityTTS = true
    appScript.dispatchGroupAnnouncementClip(item, [coordinator, follower], false)
    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])

    then: 'both group members receive the group-selected chime'
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 2
    appScript.asyncCalls.every { Map call ->
      (new JsonSlurper().parseText(call.params.body as String) as Map).clipType == 'CHIME'
    }
  }

  def "a group clip POSTs every player back to back and logs once after the send loop"() {
    given:
    makeAnnouncementRosterExact()
    appScript.logs.clear()
    Map item = [correlationId: 'tight-group', uri: 'http://example.test/tts.mp3', volume: '10', duration: 5]

    when:
    appScript.dispatchGroupAnnouncementClip(item, [coordinator, follower], false)
    Map queues = appScript.appMemoryMap('audioClipQueuesByPlayer')

    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])
    then: 'both POSTs left, each stamped with its send time'
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 2
    queues.RINCON_COORD.active.postSentAt instanceof Number
    queues.RINCON_FOLLOW.active.postSentAt instanceof Number

    and: 'one summary line replaces the per-player prepare logs'
    appScript.logs.count { it.toString().contains('Sent 2 audioClip POST(s)') } == 1
    appScript.logs.every { !it.toString().contains('Prepared audioClip POST') }
  }

  def "separate group chime phase holds each player's TTS until the chime release"() {
    given:
    makeAnnouncementRosterExact()
    appScript.settings.queueChimeSeparatelyFromTTS = true
    Map item = [correlationId: 'separate-chime', uri: 'http://example.test/tts.mp3',
      volume: '10', duration: 5, isTts: true, chimeBeforeStandardPriorityTTS: true]

    when:
    appScript.dispatchGroupAnnouncementClip(item, [coordinator, follower], false)

    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])
    then:
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 2
    appScript.asyncCalls.findAll { Map call ->
      (new JsonSlurper().parseText(call.params.body as String) as Map).clipType == 'CHIME'
    }.size() == 2
  }

  def "player requests POST to Sonos and correlate status events by app ID and name"() {
    given:
    coordinator.currentValues.volume = 20
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [ttsBoostAmount: 5]])
    Map request = [channel: 'playerAppRequest', action: 'enqueueAudioClip',
      sourceDni: coordinator.deviceNetworkId, requestId: 'request-1',
      args: [uri: 'http://example.test/clip.mp3', volume: 10, duration: 4,
        correlationId: 'clip-correlation', priority: 'HIGH']]

    when:
    appScript.playerAppRequestHandler(request)
    Map post = appScript.asyncCalls.find { Map call -> call.cb == 'audioClipPostCallback' }
    Map body = new JsonSlurper().parseText(post.params.body as String) as Map

    then:
    post.params.uri == 'https://192.0.2.10:1443/api/v1/players/local/audioClip'
    post.params.headers['X-Sonos-Api-Key'] == '123e4567-e89b-12d3-a456-426655440000'
    body.appId == 'com.dwinks.sonos.advanced'
    body.name
    body.streamUrl == 'http://example.test/clip.mp3'
    body.priority == 'HIGH'
    body.volume == 15

    when:
    appScript.audioClipStatusCallback([dni: coordinator.deviceNetworkId,
      status: [appId: body.appId, name: body.name, id: 'sonos-id-1',
        priority: 'HIGH', clipType: 'CUSTOM', status: 'ACTIVE']])

    then:
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.phase == 'ACTIVE'
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.sonosId == 'sonos-id-1'

    when:
    appScript.audioClipPostCallback(new AsyncResponse(status: 200,
      data: '{"_objectType":"audioClip","id":"sonos-id-1"}'), post.data as Map)
    appScript.audioClipStatusCallback([dni: coordinator.deviceNetworkId,
      status: [appId: body.appId, name: body.name, id: 'sonos-id-1',
        priority: 'HIGH', clipType: 'CUSTOM', status: 'DONE']])

    then:
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active == null
  }

  def "missing DONE releases a #priority player clip and stale callbacks leave the next clip active"() {
    given:
    makeAnnouncementRosterExact()
    Map clip = [uri: 'http://example.test/clip.mp3', duration: 4, priority: priority]
    appScript.enqueuePlayerAudioClip(coordinator, clip)
    Map firstPost = appScript.asyncCalls.find { it.cb == 'audioClipPostCallback' }
    appScript.audioClipPostCallback(new AsyncResponse(status: 200, data: '{"id":"first"}'), firstPost.data as Map)
    appScript.enqueuePlayerAudioClip(coordinator, clip + [priority: 'REGULAR'])
    List watchdog = appScript.scheduled.find { it[1] == 'playerAudioClipWatchdog' }

    expect:
    watchdog[0] == 94
    watchdog[2].overwrite == false
    appScript.asyncCalls.count { it.cb == 'audioClipPostCallback' } == 1

    when:
    runScheduledCallbacks(['playerAudioClipWatchdog'])
    runScheduledCallbacks(['dispatchNextPlayerAudioClipCallback'])
    Map secondPost = appScript.asyncCalls.findAll { it.cb == 'audioClipPostCallback' }.last()
    appScript.playerAudioClipWatchdog(watchdog[2].data as Map)
    appScript.audioClipStatusCallback([dni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      status: [name: firstPost.data.name, status: 'DONE']])
    appScript.audioClipPostCallback(new AsyncResponse(status: 503, data: '{}'), firstPost.data as Map)

    then:
    appScript.asyncCalls.count { it.cb == 'audioClipPostCallback' } == 2
    firstPost.data.name != secondPost.data.name
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.name == secondPost.data.name

    where:
    priority << ['HIGH', 'REGULAR']
  }

  def "a high priority group overlay times out on its players while the underlying stream continues"() {
    given:
    makeAnnouncementRosterExact()
    appScript.settings.queueChimeSeparatelyFromTTS = false
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'stream', mode: 'COORDINATOR_STREAM', coordinatorId: 'RINCON_COORD'],
      pending: []]]

    when:
    appScript.enqueueGroupAnnouncement(group, coordinator, [coordinator, follower], 'playHighPriorityTrack',
      [uri: 'http://example.test/overlay.mp3', duration: 5], 'overlay')
    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])

    then:
    appScript.asyncCalls.count { it.cb == 'audioClipPostCallback' } == 2
    appScript.scheduled.findAll { it[1] == 'playerAudioClipWatchdog' }*.getAt(0) == [95, 95]
    !appScript.scheduled.any { it[1] == 'groupAnnouncementWatchdog' }

    when:
    appScript.enqueuePlayerAudioClip(coordinator, [uri: 'http://example.test/next.mp3', duration: 3])
    runScheduledCallbacks(['playerAudioClipWatchdog'])
    runScheduledCallbacks(['dispatchNextPlayerAudioClipCallback'])

    then:
    appScript.asyncCalls.count { it.cb == 'audioClipPostCallback' } == 3
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.uri == 'http://example.test/next.mp3'
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.correlationId == 'stream'
  }

  def "failed group player POST counts complete while available players finish by status"() {
    given:
    makeAnnouncementRosterExact()
    String groupCorrelationId = 'offline-member-group-clip'
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: groupCorrelationId, mode: 'AUDIO_CLIP',
        playerIds: ['RINCON_COORD', 'RINCON_FOLLOW'], coordinatorId: 'RINCON_COORD'],
      pending: []]]
    appScript.enqueuePlayerAudioClipItem([correlationId: 'available-member',
      groupCorrelationId: groupCorrelationId, playerId: 'RINCON_COORD',
      uri: 'http://example.test/group.mp3', duration: 3, priority: 'REGULAR'])
    appScript.enqueuePlayerAudioClipItem([correlationId: 'offline-member',
      groupCorrelationId: groupCorrelationId, playerId: 'RINCON_FOLLOW',
      uri: 'http://example.test/group.mp3', duration: 3, priority: 'REGULAR'])
    Map coordinatorPost = appScript.asyncCalls.find { Map call -> call.data.playerId == 'RINCON_COORD' }
    Map followerPost = appScript.asyncCalls.find { Map call -> call.data.playerId == 'RINCON_FOLLOW' }
    Map coordinatorBody = new JsonSlurper().parseText(coordinatorPost.params.body as String) as Map

    when: 'the unavailable member times out or rejects its POST'
    appScript.audioClipPostCallback(new AsyncResponse(status: 503, data: '{}'), followerPost.data as Map)

    then: 'that member is terminal, but the group waits for the available player'
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.correlationId == groupCorrelationId
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.playerStatuses.RINCON_FOLLOW == 'DONE'
    !appScript.scheduled.any { List job -> job[1] == 'audioClipPlayerWatchdog' }

    when: 'the available member reports completion'
    appScript.audioClipStatusCallback([dni: coordinator.deviceNetworkId,
      status: [appId: coordinatorBody.appId, name: coordinatorBody.name,
        id: 'available-sonos-id', priority: 'REGULAR', clipType: 'CUSTOM', status: 'DONE']])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.correlationId == groupCorrelationId
    appScript.scheduled.any { List job -> job[1] == 'completeGroupAnnouncementAfterAudioClipGrace' && job[0] == 1000 }

    when:
    appScript.completeGroupAnnouncementAfterAudioClipGrace([groupDni: 'GROUP-DNI',
      correlationId: groupCorrelationId])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active == null
  }

  def "app HIGH priority clips preempt and then resume regular work with a fresh name"() {
    given:
    appScript.enqueuePlayerAudioClipItem([correlationId: 'regular-A', playerId: 'RINCON_COORD',
      uri: 'http://example.test/regular.mp3', volume: 10, duration: 5,
      priority: 'REGULAR', origin: 'test'])
    Map regularPost = appScript.asyncCalls.last()
    Map regularBody = new JsonSlurper().parseText(regularPost.params.body as String) as Map

    when:
    appScript.enqueuePlayerAudioClipItem([correlationId: 'high-H', playerId: 'RINCON_COORD',
      uri: 'http://example.test/high.mp3', volume: 20, duration: 2,
      priority: 'HIGH', origin: 'test'])
    Map highPost = appScript.asyncCalls.last()
    Map highBody = new JsonSlurper().parseText(highPost.params.body as String) as Map

    then:
    highBody.priority == 'HIGH'
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.suspended.correlationId == 'regular-A'
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.correlationId == 'high-H'

    when:
    appScript.audioClipStatusCallback([dni: coordinator.deviceNetworkId,
      status: [appId: highBody.appId, name: highBody.name, id: 'sonos-high',
        priority: 'HIGH', clipType: 'CUSTOM', status: 'DONE']])
    appScript.dispatchNextPlayerAudioClip('RINCON_COORD')
    Map resumedPost = appScript.asyncCalls.last()
    Map resumedBody = new JsonSlurper().parseText(resumedPost.params.body as String) as Map

    then:
    resumedBody.streamUrl == 'http://example.test/regular.mp3'
    resumedBody.name != regularBody.name
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.correlationId == 'regular-A'
  }

  def "a pending single-player dispatch cannot claim a clip reserved for a group batch"() {
    when: 'a group batch is queued and a stale single-player dispatch runs before it'
    appScript.enqueuePlayerAudioClipItems([[correlationId: 'batch-clip', playerId: 'RINCON_COORD',
      uri: 'http://example.test/group.mp3', duration: 3, priority: 'REGULAR', origin: 'test']], true)
    appScript.dispatchNextPlayerAudioClip('RINCON_COORD')

    then: 'the clip stays queued for its batch'
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.isEmpty()
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.regular.size() == 1

    when: 'the batch runs'
    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])

    then:
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 1
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.correlationId == 'batch-clip'
  }

  def "a clip is not preempted until its POST is submitted, and ACTIVE seen first still reports latency"() {
    given:
    Map regular = [correlationId: 'regular-A', playerId: 'RINCON_COORD', uri: 'http://example.test/regular.mp3',
      volume: 10, duration: 5, priority: 'REGULAR', origin: 'test']
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD = [regular: [regular], high: []]
    List<Map> notes = []
    List<Map> posts = appScript.prepareNextPlayerAudioClipPosts(['RINCON_COORD'], notes)
    Map regularBody = new JsonSlurper().parseText(posts[0].params.body as String) as Map

    when: 'a HIGH clip arrives before the regular POST has been submitted'
    appScript.enqueuePlayerAudioClipItem([correlationId: 'high-H', playerId: 'RINCON_COORD',
      uri: 'http://example.test/high.mp3', volume: 20, duration: 2, priority: 'HIGH', origin: 'test'])

    then: 'the regular clip stays active and nothing else is sent'
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.isEmpty()
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.correlationId == 'regular-A'

    when: 'ACTIVE arrives before the send time is recorded'
    appScript.audioClipStatusCallback([dni: coordinator.deviceNetworkId,
      status: [appId: regularBody.appId, name: regularBody.name, status: 'ACTIVE']])

    then:
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.activeAt instanceof Number

    when: 'the POST is submitted'
    appScript.finishAudioClipDispatch(posts, [appScript.now()], [null], notes, 0L, 0L)

    then: 'latency is reported and the HIGH clip preempts afterwards'
    notes.any { Map note -> note.message.toString().contains('postToActiveMs=') }
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.postSentAt instanceof Number
    runScheduledCallbacks(['dispatchNextPlayerAudioClipCallback'])
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active.correlationId == 'high-H'
  }

  def "clip sequence marks are per clip so another clip's callback cannot drop an active clip's DONE"() {
    given:
    appScript.enqueuePlayerAudioClipItem([correlationId: 'clip-A', playerId: 'RINCON_COORD',
      uri: 'http://example.test/a.mp3', volume: 10, duration: 5, priority: 'REGULAR', origin: 'test'])
    Map body = new JsonSlurper().parseText(appScript.asyncCalls.last().params.body as String) as Map
    Long epoch = 1000L

    when: 'a callback for a different clip is applied with a newer sequence first'
    appScript.audioClipStatusCallback([dni: coordinator.deviceNetworkId, epoch: epoch, sequence: 6L,
      status: [appId: body.appId, name: 'some-other-clip', status: 'ACTIVE']])
    appScript.audioClipStatusCallback([dni: coordinator.deviceNetworkId, epoch: epoch, sequence: 5L,
      status: [appId: body.appId, name: body.name, status: 'DONE']])

    then: 'the active clip still completes'
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD?.active == null
  }

  def "successive queued TTS skips its group chime when suppression is enabled"() {
    given:
    makeAnnouncementRosterExact()
    appScript.settings.suppressChimeOnSuccessiveTTS = true
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'active-tts', isTts: true], pending: []]]

    when:
    appScript.enqueueGroupAnnouncement(group, coordinator, [coordinator, follower],
      'playAudioClip', [uri: 'http://example.test/tts.mp3', isTts: true,
        chimeBeforeStandardPriorityTTS: true], 'successive-tts')

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].pending.last().chimeBeforeStandardPriorityTTS == false
    appScript.logs.any { it.contains('Suppressing chime for successive TTS announcement successive-tts') }
  }

  def "group audio requests are accepted then processed to every player"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.isGrouped = 'on'
    coordinator.currentValues.isGroupCoordinator = 'on'
    coordinator.currentValues.status = 'playing'
    Map groupRequest = request('playAudioClip', [uri: 'http://example.test/tts.mp3', volume: '15', duration: 2])

    when:
    appScript.acceptGroupCommandRequest(groupRequest)

    then:
    [coordinator, follower].every { SonosAppPlayerDouble player -> player.commands.empty }
    appScript.scheduled.any { it[1] == 'processGroupCommandRequest' }

    when:
    runScheduledCallbacks()

    then:
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 2
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.command == 'playAudioClip'
  }

  def "idle group announcement starts one stream on its coordinator"() {
    given:
    appScript.settings.groupAnnouncementMode = 'alwaysCoordinatorStream'
    makeAnnouncementRosterExact()
    coordinator.currentValues.status = 'stopped'
    coordinator.currentValues.transportStatus = 'stopped'
    Map groupRequest = request('playAudioClip', [uri: 'http://example.test/tts.mp3', volume: '15',
      duration: 42, correlationId: 'idle-announcement'])

    when:
    appScript.processGroupCommandRequest([request: groupRequest])

    then:
    coordinator.commands.find { it.name == 'playerPlayGroupAnnouncementStream' } == [
      name: 'playerPlayGroupAnnouncementStream', uri: 'http://example.test/tts.mp3',
      volume: 15G, correlationId: 'idle-announcement', applyTtsBoost: false]
    !follower.commands.any { it.name == 'playerLoadAudioClipHighPriority' }
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.mode == 'COORDINATOR_STREAM'
  }

  def "automatic announcements use current attributes and never regroup a mismatched target roster"() {
    given:
    makeAnnouncementRosterExact()
    appScript.settings.groupAnnouncementMode = 'automatic'
    coordinator.currentValues.status = 'playing'
    coordinator.currentValues.transportStatus = 'playing'
    coordinator.currentValues.transportURI = 'x-sonos-http:active-track'
    follower.currentValues.groupId = 'OTHER-GROUP'
    follower.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
    follower.currentValues.groupPlayerIds = 'RINCON_FOLLOW'
    Map item = [correlationId: 'no-regroup-auto', command: 'playAudioClip',
      uri: 'http://example.test/tts.mp3', volume: '10', duration: 20,
      coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']]
    Map queue = [active: item, pending: []]

    when:
    appScript.dispatchGroupAnnouncementByPolicy('GROUP-DNI', queue, item, [coordinator, follower], coordinator)

    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])
    then:
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 2
    ![coordinator, follower, extra].any { SonosAppPlayerDouble player ->
      player.commands.any { it.name in ['playerCreateGroup', 'playerModifyGroupMembers', 'playerGetGroupsFull'] }
    }
  }

  // ---------------------------------------------------------------------------
  // Internal playback source: group announcement policy follows the source the coordinator classified (AVT memory),
  // never what the published audioSource attribute shows.
  // ---------------------------------------------------------------------------

  void reportClassifiedSource(String uri, Long sequence = 1L) {
    appScript.putAvtEvents(coordinator.deviceNetworkId, [[name: 'playbackSourceUri', value: uri]], 1L, sequence)
  }

  def "automatic group policy follows the classified #kind source when the audioSource attribute disagrees"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.status = status
    coordinator.currentValues.transportStatus = status == 'playing' ? 'playing' : 'stopped'
    coordinator.currentValues.audioSourceSignalStatus = signal
    coordinator.currentValues.audioSource = conflictingAttribute
    coordinator.currentValues.transportURI = conflictingAttribute
    reportClassifiedSource(classified)

    when:
    Map delivery = appScript.resolveGroupAnnouncementDelivery('automatic', [coordinator, follower], coordinator)

    then:
    delivery.exactTopology == true
    delivery.currentAudioSource == classified
    delivery.playing == playing
    delivery.policyWantsClip == wantsClip

    where:
    kind               | classified                            | signal      | status    | conflictingAttribute                  || playing | wantsClip
    'AirPlay'          | 'x-sonos-vli:RINCON_COORD:1,airplay:x' | 'not-ht'    | 'paused'  | 'x-rincon-queue:RINCON_COORD#0'       || false   | true
    'queue'            | 'x-rincon-queue:RINCON_COORD#0'       | 'not-ht'    | 'paused'  | 'x-sonos-vli:RINCON_COORD:1,airplay:x' || false   | false
    'HDMI with signal' | 'x-sonos-htastream:RINCON_COORD:spdif' | 'signal'    | 'stopped' | 'x-rincon-queue:RINCON_COORD#0'       || true    | true
    'HDMI no signal'   | 'x-sonos-htastream:RINCON_COORD:spdif' | 'no-signal' | 'playing' | 'x-rincon-queue:RINCON_COORD#0'       || false   | false
    'queue, HDMI attr' | 'x-rincon-queue:RINCON_COORD#0'       | 'no-signal' | 'playing' | 'x-sonos-htastream:RINCON_COORD:spdif' || true    | true
  }

  def "the coordinator's own previous announcement stream is recognized from the classified source"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.status = 'playing'
    coordinator.currentValues.transportStatus = 'playing'
    Map queue = [ownStreamUri: 'http://example.test/first.mp3', pending: []]

    when: 'the classified source is the previous announcement but the attribute shows a track URI'
    coordinator.currentValues.transportURI = 'https://music.example.test/track.mp3'
    reportClassifiedSource('http://example.test/first.mp3', 1L)
    Map delivery = appScript.resolveGroupAnnouncementDelivery('automatic', [coordinator, follower], coordinator, queue)

    then: 'the coordinator is treated as idle, so the next announcement stays on the coordinator stream'
    !delivery.playing
    !delivery.policyWantsClip

    when: 'an external source replaced it while the attribute still shows the announcement'
    coordinator.currentValues.transportURI = 'http://example.test/first.mp3'
    reportClassifiedSource('https://music.example.test/external.mp3', 2L)
    delivery = appScript.resolveGroupAnnouncementDelivery('automatic', [coordinator, follower], coordinator, queue)

    then:
    delivery.playing
    delivery.policyWantsClip
  }

  def "before a classified source arrives, group policy falls back to the persisted transportURI attribute"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.status = 'paused'
    coordinator.currentValues.transportStatus = 'stopped'
    coordinator.currentValues.transportURI = 'x-sonos-vli:RINCON_COORD:1,airplay:x'

    expect:
    appScript.getStoredAvtEvents(coordinator.deviceNetworkId).isEmpty()
    appScript.getPlayerPlaybackSourceUri(coordinator) == 'x-sonos-vli:RINCON_COORD:1,airplay:x'
    appScript.resolveGroupAnnouncementDelivery('automatic', [coordinator, follower], coordinator).policyWantsClip
  }

  def "the classified source is kept in AVT memory and ordered, and nothing is scheduled for it alone"() {
    when:
    reportClassifiedSource('x-rincon-queue:RINCON_COORD#0', 5L)
    reportClassifiedSource('x-sonos-vli:RINCON_COORD:1,airplay:stale', 4L)

    then:
    appScript.getPlayerPlaybackSourceUri(coordinator) == 'x-rincon-queue:RINCON_COORD#0'
    !appScript.scheduled.any { List job -> job[1] == 'applyAvtCallback' }
    appScript.childEvents.isEmpty()
  }

  def "the classified source is never published to players, followers or group devices"() {
    given:
    seedAvtRegistry()
    group.currentValues.switch = 'on'

    when: 'it arrives with ordinary AVT events, live or replayed'
    appScript.applyAvtEvents('DNI-RINCON_COORD', [[name: 'playbackSourceUri', value: 'x-rincon-queue:RINCON_COORD#0'],
      [name: 'trackDescription', value: 'Song by Artist']])
    appScript.applyAvtEvents('DNI-RINCON_COORD', [[name: 'playbackSourceUri', value: 'x-rincon-queue:RINCON_COORD#0']],
      [follower.deviceNetworkId])

    then:
    !appScript.childEvents.any { Map event -> event.name == 'playbackSourceUri' }
    appScript.childEvents.any { Map event -> event.name == 'trackDescription' }
  }

  def "source attributes reach the coordinator, its followers and an active group device"() {
    given:
    seedAvtRegistry()
    group.currentValues.switch = 'on'
    Closure attrs = { String dni -> childEventsFor(dni).collectEntries { Map event -> [(event.name): event.value] } }
    Map expected = [audioSource: 'aac://jazz/live', transportURI: 'x-sonosapi-stream:s1', currentStationName: 'JAZZ.FM91']

    when:
    appScript.applyAvtEvents('DNI-RINCON_COORD', expected.collect { String name, Object value -> [name: name, value: value] } +
      [[name: 'playbackSourceUri', value: 'x-sonosapi-stream:s1']])

    then:
    ['DNI-RINCON_COORD', 'DNI-RINCON_FOLLOW', 'GROUP-DNI'].every { String dni ->
      attrs(dni).subMap(expected.keySet()) == expected && !attrs(dni).containsKey('playbackSourceUri')
    }
  }

  def "group devices treat the source attributes as coordinator playback"() {
    expect:
    appScript.GROUP_PLAYBACK_ATTRIBUTES.containsAll(['audioSource', 'transportURI', 'currentStationName'])
    appScript.SOAP_EVENT_OWNED_ATTRIBUTES.containsAll(['audioSource', 'transportURI', 'currentStationName'])
    appScript.GROUP_PLAYBACK_RESET_ATTRIBUTES.subMap(['audioSource', 'transportURI', 'currentStationName']) ==
      [audioSource: 'n/a', transportURI: 'n/a', currentStationName: 'n/a']
  }

  def "group reconstruction copies the coordinator's source attributes"() {
    given:
    coordinator.currentValues.putAll([audioSource: 'aac://jazz/live', transportURI: 'x-sonosapi-stream:s1',
      currentStationName: 'JAZZ.FM91'])

    when:
    Map attributes = appScript.buildGroupPlaybackAttributes(group, coordinator)

    then:
    attributes.audioSource == 'aac://jazz/live'
    attributes.transportURI == 'x-sonosapi-stream:s1'
    attributes.currentStationName == 'JAZZ.FM91'
  }

  def "revision 7 asks each player once to seed transportURI on a hub that already applied revision 6"() {
    given:
    appScript.state.codeRevisionApplied = 6

    when:
    appScript.runCodeRevisionMigration()

    then:
    [coordinator, follower, extra].every { SonosAppPlayerDouble player -> player.codeRevisionMigrations == 1 }
    group.codeRevisionMigrations == 0
    appScript.state.codeRevisionApplied == 7
  }

  // ---------------------------------------------------------------------------
  // trackData: formatted from the coordinator's trackDataFields with each destination's preferences.
  // ---------------------------------------------------------------------------

  Map<String, Object> sampleTrackDataFields() {
    Map<String, Object> fields = new LinkedHashMap<String, Object>()
    fields.audioSource = 'Radio'
    fields.station = 'JAZZ.FM91'
    fields.name = 'Take Five'
    fields.artist = 'Dave Brubeck Quartet'
    fields.album = 'Time Out'
    fields.albumArtUrl = 'http://192.0.2.10:1400/getaa?s=1'
    fields.trackNumber = '1'
    fields.status = 'playing'
    fields.uri = 'x-sonosapi-stream:s1'
    fields.trackUri = 'aac://jazz/live'
    fields.transportUri = 'x-sonosapi-stream:s1'
    fields.enqueuedUri = 'x-sonosapi-stream:s1'
    fields.metaData = '<DIDL-Lite>station</DIDL-Lite>'
    fields.trackMetaData = '<DIDL-Lite>track</DIDL-Lite>'
    return fields
  }

  List<Object> trackDataFor(String dni) {
    childEventsFor(dni).findAll { Map event -> event.name == 'trackData' }*.value
  }

  def "trackData JSON keeps the 0.11.7 field order and includes the raw DIDL only on request"() {
    when:
    Map withMeta = new groovy.json.JsonSlurper().parseText(appScript.formatTrackDataJson(sampleTrackDataFields(), true)) as Map
    Map withoutMeta = new groovy.json.JsonSlurper().parseText(appScript.formatTrackDataJson(sampleTrackDataFields(), false)) as Map

    then:
    withMeta.keySet() as List == ['audioSource', 'station', 'name', 'artist', 'album', 'albumArtUrl', 'trackNumber', 'status',
      'uri', 'trackUri', 'transportUri', 'enqueuedUri', 'metaData', 'trackMetaData']
    withMeta.trackMetaData == '<DIDL-Lite>track</DIDL-Lite>'
    withoutMeta.keySet() as List == (withMeta.keySet() as List) - ['metaData', 'trackMetaData']
    withoutMeta.station == 'JAZZ.FM91'
    appScript.formatTrackDataJson([:], true) == '{}'
    appScript.formatTrackDataJson(null, false) == '{}'
  }

  def "each player gets trackData with its own preferences and the fields are never published as is"() {
    given:
    seedAvtRegistry()
    appScript.atomicState['playerPreferencesByDni'] = [
      'DNI-RINCON_COORD': [disableTrackDataEvents: false, includeTrackDataMetaData: true],
      'DNI-RINCON_FOLLOW': [disableTrackDataEvents: false, includeTrackDataMetaData: false]
    ]

    when:
    appScript.applyAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: sampleTrackDataFields()]])
    Map coordinatorJson = new groovy.json.JsonSlurper().parseText(trackDataFor('DNI-RINCON_COORD').last().toString()) as Map
    Map followerJson = new groovy.json.JsonSlurper().parseText(trackDataFor('DNI-RINCON_FOLLOW').last().toString()) as Map

    then:
    coordinatorJson.metaData == '<DIDL-Lite>station</DIDL-Lite>'
    !followerJson.containsKey('metaData')
    followerJson.name == 'Take Five'
    !appScript.childEvents.any { Map event -> event.name == 'trackDataFields' }
  }

  def "a player that disables trackData receives none, which is the default"() {
    given:
    seedAvtRegistry()
    appScript.atomicState['playerPreferencesByDni'] = [
      'DNI-RINCON_COORD': [disableTrackDataEvents: true],
      'DNI-RINCON_FOLLOW': [:]
    ]

    when:
    appScript.applyAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: sampleTrackDataFields()],
      [name: 'currentTrackName', value: 'Take Five']])

    then:
    trackDataFor('DNI-RINCON_COORD').isEmpty()
    trackDataFor('DNI-RINCON_FOLLOW').isEmpty()
    childEventsFor('DNI-RINCON_FOLLOW').any { Map event -> event.name == 'currentTrackName' }
  }

  def "an active group device formats trackData with its coordinator's preferences; an inactive one gets none"() {
    given:
    seedAvtRegistry()
    group.currentValues.switch = groupSwitch
    appScript.atomicState['playerPreferencesByDni'] = [
      'DNI-RINCON_COORD': [disableTrackDataEvents: false, includeTrackDataMetaData: false],
      'DNI-RINCON_FOLLOW': [disableTrackDataEvents: true]
    ]

    when:
    appScript.applyAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: sampleTrackDataFields()]])

    then:
    trackDataFor('GROUP-DNI').size() == expectedCount
    trackDataFor('GROUP-DNI').every { Object json -> !json.toString().contains('metaData') && json.toString().contains('JAZZ.FM91') }

    where:
    groupSwitch || expectedCount
    'on'        || 1
    'off'       || 0
  }

  def "the playerPreferencesUpdated republish formats stored trackData fields again"() {
    given:
    seedAvtRegistry()
    appScript.atomicState['playerPreferencesByDni'] = ['DNI-RINCON_COORD': [disableTrackDataEvents: true]]
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: sampleTrackDataFields()]], 1L, 1L)
    appScript.applyAvtEvents('DNI-RINCON_COORD', appScript.getStoredAvtEvents('DNI-RINCON_COORD'))
    assert trackDataFor('DNI-RINCON_COORD').isEmpty()

    when: 'the user enables trackData and the driver asks for the current states'
    appScript.atomicState['playerPreferencesByDni'] = ['DNI-RINCON_COORD': [disableTrackDataEvents: false]]
    appScript.republishCurrentlyPlayingStates([playerDni: 'DNI-RINCON_COORD'])

    then:
    trackDataFor('DNI-RINCON_COORD').size() == 1
    trackDataFor('DNI-RINCON_COORD')[0].toString().contains('Take Five')
  }

  def "turning trackData off on a coordinator clears it on its group devices from a callback"() {
    given:
    appScript.state.groupDeviceCoordinatorsByDni = [(group.deviceNetworkId): coordinator.getDataValue('id')]
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [disableTrackDataEvents: false]])
    appScript.scheduled.clear()
    appScript.childEvents.clear()

    when:
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [disableTrackDataEvents: true]])

    then: 'the entry point only schedules the clear'
    appScript.scheduled*.getAt(1) == ['clearDisabledTrackDataCallback']
    appScript.childEvents.isEmpty()

    when:
    appScript.clearDisabledTrackDataCallback(appScript.scheduled[0][2].data)

    then: 'the player and its group device are cleared under the publish lock'
    childEventsFor(group.deviceNetworkId).collect { Map event -> [event.name, event.value] } == [['trackData', '{}']]
    childEventsFor(coordinator.deviceNetworkId).collect { Map event -> [event.name, event.value] } == [['trackData', '{}']]
  }

  def "trackData saves that do not turn it off schedule no group clear"() {
    given:
    appScript.state.groupDeviceCoordinatorsByDni = [(group.deviceNetworkId): coordinator.getDataValue('id')]
    if(before != null) {
      appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [disableTrackDataEvents: before]])
    }
    appScript.scheduled.clear()

    when:
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [disableTrackDataEvents: after]])

    then:
    !appScript.scheduled.any { List job -> job[1] == 'clearDisabledTrackDataCallback' }

    where:
    before | after
    null   | true
    true   | true
    true   | false
    false  | false
  }

  def "the group clear is skipped when trackData was turned back on before it ran"() {
    given:
    appScript.state.groupDeviceCoordinatorsByDni = [(group.deviceNetworkId): coordinator.getDataValue('id')]
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [disableTrackDataEvents: false]])
    appScript.childEvents.clear()

    when:
    appScript.clearDisabledTrackDataCallback([dni: coordinator.deviceNetworkId])

    then:
    childEventsFor(group.deviceNetworkId).isEmpty()
  }

  def "a group refresh just before trackData is turned off cannot restore the cleared trackData"() {
    given:
    appScript.state.groupDeviceCoordinatorsByDni = [(group.deviceNetworkId): coordinator.getDataValue('id')]
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [disableTrackDataEvents: false]])
    coordinator.currentValues.trackData = '{"name":"Take Five"}'
    group.currentValues.switch = 'on'

    when: 'a refresh runs, then trackData is turned off and cleared before the group drain'
    appScript.refreshGroupDeviceState(group, coordinator, [coordinator, follower], [:])
    Map republish = (Map)appScript.scheduled.find { List job -> job[1] == 'republishGroupPlaybackCallback' }[2].data
    if(republishFirst) { appScript.republishGroupPlaybackCallback(republish) }
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [disableTrackDataEvents: true]])
    appScript.clearDisabledTrackDataCallback([dni: coordinator.deviceNetworkId])
    if(!republishFirst) { appScript.republishGroupPlaybackCallback(republish) }
    appScript.drainGroupStateUpdates()

    then: 'the last trackData the group device receives is the clear'
    childEventsFor(group.deviceNetworkId).findAll { Map event -> event.name == 'trackData' }*.value == expected

    where:
    republishFirst || expected
    true           || ['{"name":"Take Five"}', '{}']
    false          || ['{}']
  }

  List<Map> avtJobData() {
    appScript.scheduled.findAll { List job -> job[1] == 'applyAvtCallback' }.collect { List job -> (Map)job[2].data }
  }

  def "scheduled AVT jobs never carry the trackData fields or the classified source"() {
    given:
    seedAvtRegistry()
    appScript.atomicState['playerPreferencesByDni'] = ['DNI-RINCON_COORD': [disableTrackDataEvents: trackDataDisabled]]
    appScript.scheduled.clear()

    when:
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: sampleTrackDataFields()],
      [name: 'playbackSourceUri', value: 'x-sonosapi-stream:s1'], [name: 'audioSource', value: 'aac://jazz/live']], 1L, 1L)

    then:
    avtJobData().size() == 1
    avtJobData()[0].events == [[name: 'audioSource', value: 'aac://jazz/live']]
    !groovy.json.JsonOutput.toJson(avtJobData()[0]).contains('DIDL')
    (avtJobData()[0].trackDataSequence != null) == !trackDataDisabled
    appScript.getStoredAvtEvents('DNI-RINCON_COORD')*.name.containsAll(['trackDataFields', 'playbackSourceUri', 'audioSource'])

    where:
    trackDataDisabled << [true, false]
  }

  def "a trackData-only change schedules nothing while every player has trackData disabled"() {
    given:
    seedAvtRegistry()
    appScript.atomicState['playerPreferencesByDni'] = ['DNI-RINCON_COORD': [disableTrackDataEvents: true],
      'DNI-RINCON_FOLLOW': [:]]
    appScript.scheduled.clear()

    when:
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: sampleTrackDataFields()]], 1L, 1L)

    then:
    appScript.scheduled.isEmpty()
    appScript.getStoredAvtEvents('DNI-RINCON_COORD').find { Map event -> event.name == 'trackDataFields' }.value.name == 'Take Five'
  }

  def "a follower with trackData enabled gets it from memory even when its coordinator has it disabled"() {
    given:
    seedAvtRegistry()
    appScript.atomicState['playerPreferencesByDni'] = ['DNI-RINCON_COORD': [disableTrackDataEvents: true],
      'DNI-RINCON_FOLLOW': [disableTrackDataEvents: false]]
    appScript.scheduled.clear()

    when:
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: sampleTrackDataFields()]], 1L, 1L)
    Map job = avtJobData()[0]
    appScript.applyAvtCallback(job)

    then:
    job.events == []
    job.trackDataSequence != null
    trackDataFor('DNI-RINCON_FOLLOW').size() == 1
    trackDataFor('DNI-RINCON_FOLLOW')[0].toString().contains('Take Five')
    trackDataFor('DNI-RINCON_COORD').isEmpty()
  }

  def "one AVT payload with derived values makes one job, and each event is gated by its own sequence"() {
    given:
    seedAvtRegistry()
    appScript.scheduled.clear()

    when: 'a notification at sequence 5 carries values derived at sequence 7'
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'status', value: 'playing'],
      [name: 'audioSource', value: 'aac://newer', sequence: 7L]], 1L, 5L)

    and: 'a notification at 6 arrives later, with values derived at 6'
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'status', value: 'paused'],
      [name: 'audioSource', value: 'aac://older', sequence: 6L]], 1L, 6L)

    then: 'one job per payload; the older derived value is not accepted, the newer status is'
    avtJobData().size() == 2
    avtJobData()[0].events*.name == ['status', 'audioSource']
    avtJobData()[1].events*.name == ['status']
    appScript.getStoredAvtEvents('DNI-RINCON_COORD').collectEntries { Map event -> [(event.name): event.value] } ==
      [status: 'paused', audioSource: 'aac://newer']
    !appScript.getStoredAvtEvents('DNI-RINCON_COORD').any { Map event -> event.containsKey('sequence') }

    when: 'the callbacks run newest first'
    appScript.applyAvtCallback(avtJobData()[1])
    appScript.applyAvtCallback(avtJobData()[0])

    then: 'the stale status from sequence 5 is skipped; the derived value from 7 is applied'
    childEventsFor('DNI-RINCON_COORD').collect { Map event -> [event.name, event.value] } ==
      [['status', 'paused'], ['audioSource', 'aac://newer']]
  }

  def "before transportURI is published, group policy reads the transport URI the previous version kept in audioSource"() {
    given:
    coordinator.currentValues.remove('transportURI')
    coordinator.currentValues.audioSource = 'x-sonos-vli:RINCON_COORD:1,airplay:x'

    expect:
    appScript.getPersistedPlayerPlaybackSourceUri(coordinator) == 'x-sonos-vli:RINCON_COORD:1,airplay:x'
  }

  def "an older trackData report that arrives late never replaces a newer one"() {
    given:
    seedAvtRegistry()
    appScript.atomicState['playerPreferencesByDni'] = ['DNI-RINCON_COORD': [disableTrackDataEvents: false]]
    Map newer = sampleTrackDataFields() + [name: 'Newer track']
    Map older = sampleTrackDataFields() + [name: 'Older track']

    when: 'the newer report is accepted first, then the older one arrives'
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: newer],
      [name: 'audioSource', value: 'aac://newer']], 1L, 5L)
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: older],
      [name: 'audioSource', value: 'aac://older']], 1L, 4L)
    runScheduledCallbacks()

    then:
    appScript.getStoredAvtEvents('DNI-RINCON_COORD').find { Map event -> event.name == 'trackDataFields' }.value.name == 'Newer track'
    trackDataFor('DNI-RINCON_COORD').every { Object json -> json.toString().contains('Newer track') }
    childEventsFor('DNI-RINCON_COORD').findAll { Map event -> event.name == 'audioSource' }*.value == ['aac://newer']
  }

  def "callbacks applied out of order leave the newest trackData published"() {
    given:
    seedAvtRegistry()
    appScript.atomicState['playerPreferencesByDni'] = ['DNI-RINCON_COORD': [disableTrackDataEvents: false]]
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: sampleTrackDataFields() + [name: 'First']]], 1L, 1L)
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'trackDataFields', value: sampleTrackDataFields() + [name: 'Second']]], 1L, 2L)
    List<Map> callbacks = appScript.scheduled.findAll { List job -> job[1] == 'applyAvtCallback' }.collect { List job -> job[2].data }

    when: 'the second callback runs before the first'
    appScript.applyAvtCallback(callbacks[1])
    appScript.applyAvtCallback(callbacks[0])

    then:
    trackDataFor('DNI-RINCON_COORD').size() == 1
    trackDataFor('DNI-RINCON_COORD')[0].toString().contains('"name":"Second"')
  }

  def "a joining follower's replay carries the source attributes and trackData with its own preferences"() {
    given:
    seedAvtRegistry()
    appScript.atomicState['playerPreferencesByDni'] = [
      'DNI-RINCON_COORD': [disableTrackDataEvents: true],
      'DNI-RINCON_EXTRA': [disableTrackDataEvents: false, includeTrackDataMetaData: false]
    ]
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'audioSource', value: 'aac://jazz/live'],
      [name: 'transportURI', value: 'x-sonosapi-stream:s1'], [name: 'currentStationName', value: 'JAZZ.FM91'],
      [name: 'playbackSourceUri', value: 'x-sonosapi-stream:s1'],
      [name: 'trackDataFields', value: sampleTrackDataFields()]], 1L, 1L)
    appScript.scheduled.clear()
    appScript.childEvents.clear()

    when:
    appScript.requestCoordinatorEvents('RINCON_COORD', 'DNI-RINCON_EXTRA')
    appScript.applyAvtCallback(appScript.scheduled[0][2].data)
    Map<String, Object> replayed = childEventsFor('DNI-RINCON_EXTRA').collectEntries { Map event -> [(event.name): event.value] }

    then:
    replayed.subMap(['audioSource', 'transportURI', 'currentStationName']) ==
      [audioSource: 'aac://jazz/live', transportURI: 'x-sonosapi-stream:s1', currentStationName: 'JAZZ.FM91']
    replayed.trackData.toString().contains('"station":"JAZZ.FM91"')
    !replayed.trackData.toString().contains('metaData')
    !replayed.containsKey('playbackSourceUri')
    !replayed.containsKey('trackDataFields')
    childEventsFor('DNI-RINCON_COORD').isEmpty()
  }

  def "always standard stream does not automatically change group membership"() {
    given:
    makeAnnouncementRosterExact()
    appScript.settings.groupAnnouncementMode = 'alwaysCoordinatorStream'
    coordinator.currentValues.status = 'stopped'
    coordinator.currentValues.transportStatus = 'stopped'
    follower.currentValues.groupId = 'OTHER-GROUP'
    follower.currentValues.groupCoordinatorId = 'RINCON_FOLLOW'
    follower.currentValues.groupPlayerIds = 'RINCON_FOLLOW'
    Map item = [correlationId: 'no-regroup-standard', command: 'playAudioClip',
      uri: 'http://example.test/tts.mp3', volume: '10', duration: 20,
      coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']]
    Map queue = [active: item, pending: []]

    when:
    appScript.dispatchGroupAnnouncementByPolicy('GROUP-DNI', queue, item, [coordinator, follower], coordinator)

    then:
    coordinator.commands.any { it.name == 'playerPlayGroupAnnouncementStream' }
    !follower.commands.any { it.name == 'playerPlayGroupAnnouncementStream' }
    ![coordinator, follower, extra].any { SonosAppPlayerDouble player ->
      player.commands.any { it.name in ['playerCreateGroup', 'playerModifyGroupMembers', 'playerGetGroupsFull'] }
    }
  }

  def "queued announcement stays on coordinator stream after the previous restore reports completion"() {
    given:
    appScript.settings.groupAnnouncementMode = 'alwaysCoordinatorStream'
    makeAnnouncementRosterExact()
    coordinator.currentValues.status = 'stopped'
    coordinator.currentValues.transportStatus = 'stopped'
    Map firstRequest = request('playAudioClip', [uri: 'http://example.test/first.mp3', volume: '15',
      duration: 42, correlationId: 'first-announcement'])
    appScript.processGroupCommandRequest([request: firstRequest])
    coordinator.currentValues.status = 'playing'
    coordinator.currentValues.transportStatus = 'playing'
    coordinator.currentValues.transportURI = 'http://example.test/first.mp3'
    Map queue = appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'] as Map
    queue.pending = [[correlationId: 'second-announcement', command: 'playAudioClip',
      uri: 'http://example.test/second.mp3', volume: '15', duration: 42,
      coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']]]

    when:
    appScript.handleGroupAnnouncementProgress(coordinator, [groupDni: 'GROUP-DNI',
      correlationId: 'first-announcement', phase: 'DONE'])
    appScript.handleGroupAnnouncementProgress(coordinator, [groupDni: 'GROUP-DNI',
      correlationId: 'first-announcement', phase: 'PLAYBACK_RESTORED', restored: restored,
      reason: restored ? null : 'set-uri-failed-500'])
    appScript.startNextGroupAnnouncement('GROUP-DNI')

    then:
    coordinator.commands.findAll { it.name == 'playerPlayGroupAnnouncementStream' }*.uri == [
      'http://example.test/first.mp3', 'http://example.test/second.mp3']
    [coordinator, follower].every { SonosAppPlayerDouble player ->
      !player.commands.any { it.name == 'playerLoadAudioClipHighPriority' }
    }
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.mode == 'COORDINATOR_STREAM'
    coordinator.commands.any { it.name == 'restoreGroupAnnouncementPlayback' && it.correlationId == 'first-announcement' }

    where:
    restored << [true, false]
  }

  def "coordinator playback restore runs after appLock('work') is released"() {
    given:
    Boolean lockHeldDuringDriverCall = null
    coordinator.metaClass.restoreGroupAnnouncementPlayback = { String correlationId ->
      lockHeldDuringDriverCall = Thread.holdsLock(appScript.appLock('work'))
    }
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'restore-me', mode: 'COORDINATOR_STREAM', coordinatorId: 'RINCON_COORD'],
      pending: []]]

    when:
    appScript.finishGroupAnnouncement('GROUP-DNI', 'restore-me', 'DONE')

    then:
    lockHeldDuringDriverCall == false
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.playbackRestorePending == true
  }

  def "a failing coordinator restore call completes the announcement instead of stalling the queue"() {
    given:
    coordinator.metaClass.restoreGroupAnnouncementPlayback = { String correlationId -> throw new IllegalStateException('driver down') }
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'restore-me', mode: 'COORDINATOR_STREAM', coordinatorId: 'RINCON_COORD'],
      pending: []]]

    when:
    appScript.finishGroupAnnouncement('GROUP-DNI', 'restore-me', 'DONE')

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active == null
    appScript.scheduled.any { List job -> job[1] == 'startNextGroupAnnouncementCallback' }
  }

  def "a coordinator restore that never reports is released by the restore timeout"() {
    given:
    coordinator.metaClass.restoreGroupAnnouncementPlayback = { String correlationId -> }
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'restore-me', mode: 'COORDINATOR_STREAM', coordinatorId: 'RINCON_COORD'],
      pending: []]]
    appScript.finishGroupAnnouncement('GROUP-DNI', 'restore-me', 'DONE')

    expect:
    appScript.scheduled.any { List job -> job[1] == 'groupAnnouncementRestoreTimeout' }
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.playbackRestorePending == true

    when:
    appScript.groupAnnouncementRestoreTimeout([groupDni: 'GROUP-DNI', correlationId: 'restore-me'])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active == null
    appScript.scheduled.any { List job -> job[1] == 'startNextGroupAnnouncementCallback' }
  }

  def "the restore timeout leaves a newer announcement and a completed restore alone"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'newer', mode: 'COORDINATOR_STREAM', coordinatorId: 'RINCON_COORD'],
      pending: []]]

    when:
    appScript.groupAnnouncementRestoreTimeout([groupDni: 'GROUP-DNI', correlationId: 'older'])
    appScript.groupAnnouncementRestoreTimeout([groupDni: 'GROUP-DNI', correlationId: 'newer'])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.correlationId == 'newer'
  }

  def "an announcement that never reports completion is released by the watchdog"() {
    given:
    coordinator.metaClass.restoreGroupAnnouncementPlayback = { String correlationId -> }
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'stuck', mode: 'COORDINATOR_STREAM', coordinatorId: 'RINCON_COORD'],
      pending: []]]

    when:
    appScript.groupAnnouncementWatchdog([groupDni: 'GROUP-DNI', correlationId: 'stuck', seconds: 130])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.playbackRestorePending == true
    appScript.scheduled.any { List job -> job[1] == 'groupAnnouncementRestoreTimeout' }
  }

  def "the watchdog releases a stuck audioClip announcement and starts the next one"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'stuck-clip', mode: 'AUDIO_CLIP', coordinatorId: 'RINCON_COORD'],
      pending: []]]

    when:
    appScript.groupAnnouncementWatchdog([groupDni: 'GROUP-DNI', correlationId: 'stuck-clip', seconds: 130])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active == null
    appScript.scheduled.any { List job -> job[1] == 'startNextGroupAnnouncementCallback' }
  }

  def "the watchdog retires a clip whose terminal status was dropped so the player queue moves on"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'stuck-clip', mode: 'AUDIO_CLIP', coordinatorId: 'RINCON_COORD',
        playerIds: ['RINCON_COORD']],
      pending: []]]
    appScript.appMemory()['audioClipQueuesByPlayer'] = ['RINCON_COORD': [
      active: [name: 'clip-1', groupCorrelationId: 'stuck-clip', playerId: 'RINCON_COORD'],
      regular: [[name: 'clip-2', playerId: 'RINCON_COORD']], high: []]]

    when:
    appScript.groupAnnouncementWatchdog([groupDni: 'GROUP-DNI', correlationId: 'stuck-clip', seconds: 130])

    then:
    appScript.appMemoryMap('audioClipQueuesByPlayer')['RINCON_COORD'].active == null
    appScript.scheduled.any { List job -> job[1] == 'dispatchNextPlayerAudioClipCallback' }
    appScript.scheduled.any { List job -> job[1] == 'completeGroupAnnouncementAfterAudioClipGrace' }
  }

  def "the watchdog releases the group even when the completion grace was already spent by a separate chime"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'chimed', mode: 'AUDIO_CLIP', coordinatorId: 'RINCON_COORD',
        playerIds: ['RINCON_COORD'], audioClipCompletionGraceStarted: true],
      pending: []]]
    appScript.appMemory()['audioClipQueuesByPlayer'] = ['RINCON_COORD': [
      active: [name: 'tts-1', groupCorrelationId: 'chimed', playerId: 'RINCON_COORD'],
      regular: [[name: 'next', playerId: 'RINCON_COORD']], high: []]]

    when:
    appScript.groupAnnouncementWatchdog([groupDni: 'GROUP-DNI', correlationId: 'chimed', seconds: 130])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active == null
    appScript.appMemoryMap('audioClipQueuesByPlayer')['RINCON_COORD'].active == null
    appScript.scheduled.any { List job -> job[1] == 'startNextGroupAnnouncementCallback' }
    appScript.scheduled.any { List job -> job[1] == 'dispatchNextPlayerAudioClipCallback' }
  }

  def "the watchdog retires a stuck chime and drops the announcement clips queued behind it"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'chime-stuck', mode: 'AUDIO_CLIP', coordinatorId: 'RINCON_COORD',
        playerIds: ['RINCON_COORD']],
      pending: []]]
    appScript.appMemory()['audioClipQueuesByPlayer'] = ['RINCON_COORD': [
      active: [name: 'chime-1', clipType: 'CHIME', groupCleanupId: 'chime-stuck', playerId: 'RINCON_COORD'],
      regular: [[name: 'tts-1', groupCorrelationId: 'chime-stuck', playerId: 'RINCON_COORD'],
        [name: 'unrelated', playerId: 'RINCON_COORD']], high: []]]

    when:
    appScript.groupAnnouncementWatchdog([groupDni: 'GROUP-DNI', correlationId: 'chime-stuck', seconds: 130])

    then:
    appScript.appMemoryMap('audioClipQueuesByPlayer')['RINCON_COORD'].active == null
    appScript.appMemoryMap('audioClipQueuesByPlayer')['RINCON_COORD'].regular*.name == ['unrelated']
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active == null
  }

  def "the watchdog drops a timed-out clip suspended behind a high-priority clip so it is not replayed"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'preempted', mode: 'AUDIO_CLIP', coordinatorId: 'RINCON_COORD',
        playerIds: ['RINCON_COORD']],
      pending: []]]
    appScript.appMemory()['audioClipQueuesByPlayer'] = ['RINCON_COORD': [
      active: [name: 'high-1', priority: 'HIGH', playerId: 'RINCON_COORD'],
      suspended: [name: 'regular-1', groupCorrelationId: 'preempted', playerId: 'RINCON_COORD'],
      regular: [], high: []]]

    when:
    appScript.groupAnnouncementWatchdog([groupDni: 'GROUP-DNI', correlationId: 'preempted', seconds: 130])
    appScript.completePlayerAudioClip('RINCON_COORD', [name: 'high-1', priority: 'HIGH'], 'DONE')

    then:
    appScript.appMemoryMap('audioClipQueuesByPlayer')['RINCON_COORD'].regular.isEmpty()
    appScript.appMemoryMap('audioClipQueuesByPlayer')['RINCON_COORD'].suspended == null
  }

  def "a separate chime does not spend the completion grace the TTS phase needs"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'cx', mode: 'AUDIO_CLIP', coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD'],
        chimePhase: true, audioClipCompletionGraceStarted: true, playerStatuses: ['RINCON_COORD': 'DONE']],
      pending: []]]

    when: 'the chime phase ends'
    appScript.completeGroupAnnouncementAfterAudioClipGrace([groupDni: 'GROUP-DNI', correlationId: 'cx'])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.audioClipCompletionGraceStarted != true
    appScript.scheduled.any { List job -> job[1] == 'releaseGroupAnnouncementTTSAfterChime' }

    when: 'a chime from another player finishes after the TTS phase began'
    appScript.scheduled.clear()
    appScript.handleGroupAnnouncementProgress(coordinator, [groupDni: 'GROUP-DNI', correlationId: 'cx',
      playerId: 'RINCON_FOLLOW', clipType: 'CHIME', phase: 'DONE'])

    then: 'it does not count toward the TTS completion'
    !appScript.scheduled.any { List job -> job[1] == 'completeGroupAnnouncementAfterAudioClipGrace' }

    when: 'the TTS clip then finishes'
    appScript.handleGroupAnnouncementProgress(coordinator, [groupDni: 'GROUP-DNI', correlationId: 'cx',
      playerId: 'RINCON_COORD', phase: 'DONE'])

    then: 'its completion starts the grace that advances the queue'
    appScript.scheduled.any { List job -> job[1] == 'completeGroupAnnouncementAfterAudioClipGrace' }

    when:
    appScript.completeGroupAnnouncementAfterAudioClipGrace([groupDni: 'GROUP-DNI', correlationId: 'cx'])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active == null
    appScript.scheduled.any { List job -> job[1] == 'startNextGroupAnnouncementCallback' }
  }

  def "the watchdog ignores a finished, replaced or restoring announcement"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [
      active: [correlationId: 'restoring', mode: 'COORDINATOR_STREAM', coordinatorId: 'RINCON_COORD',
        playbackRestorePending: true],
      pending: []]]

    when:
    appScript.groupAnnouncementWatchdog([groupDni: 'GROUP-DNI', correlationId: 'older', seconds: 130])
    appScript.groupAnnouncementWatchdog([groupDni: 'GROUP-DNI', correlationId: 'restoring', seconds: 130])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.correlationId == 'restoring'
    !appScript.scheduled.any { List job -> job[1] == 'startNextGroupAnnouncementCallback' }
  }

  def "a started announcement schedules a watchdog sized from its duration"() {
    when:
    appScript.scheduleGroupAnnouncementWatchdog('GROUP-DNI', [correlationId: 'timed', duration: 20])
    appScript.scheduleGroupAnnouncementWatchdog('GROUP-DNI', [correlationId: 'unknown', duration: 0])

    then:
    appScript.scheduled.findAll { List job -> job[1] == 'groupAnnouncementWatchdog' }*.getAt(0) == [110, 3600]
  }

  def "Line-In source resolution prefers exact names, rejects ambiguous partial names and ignores non-player devices"() {
    given:
    coordinator.dataValues.capabilities = 'LINE_IN'
    follower.dataValues.name = 'Kitchen'
    follower.label = 'Kitchen'
    follower.dataValues.capabilities = 'LINE_IN'
    extra.dataValues.name = 'Kitchen Sub'
    extra.label = 'Kitchen Sub'
    extra.dataValues.capabilities = 'LINE_IN'
    coordinator.dataValues.name = 'Living Room'
    coordinator.label = 'Living Room'

    expect:
    appScript.resolveLineInSourceRincon(coordinator, 'kitchen') == 'RINCON_FOLLOW'
    appScript.resolveLineInSourceRincon(coordinator, 'Kitchen Sub') == 'RINCON_EXTRA'
    appScript.resolveLineInSourceRincon(coordinator, 'RINCON_EXTRA') == 'RINCON_EXTRA'
    appScript.resolveLineInSourceRincon(coordinator, '192.0.2.10') == 'RINCON_COORD'
    appScript.resolveLineInSourceRincon(coordinator, 'Living') == 'RINCON_COORD'
    appScript.resolveLineInSourceRincon(coordinator, 'itchen S') == 'RINCON_EXTRA'

    when:
    extra.label = 'Kitchen Island'
    extra.dataValues.name = 'Kitchen Island'
    follower.label = 'Kitchen Bar'
    follower.dataValues.name = 'Kitchen Bar'

    then:
    appScript.resolveLineInSourceRincon(coordinator, 'Kitchen') == null
    appScript.resolveLineInSourceRincon(coordinator, 'Nowhere') == null
  }

  def "expired queued announcements are discarded before dispatch"() {
    given:
    makeAnnouncementRosterExact()
    appScript.settings.maximumTtsRetention = '60'
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [pending: [[
      correlationId: 'stale-announcement', command: 'playAudioClip',
      uri: 'http://example.test/stale.mp3', volume: '15', duration: 5,
      submittedAt: appScript.now() - (2L * 60L * 60L * 1000L),
      coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']
    ]]]]

    when:
    appScript.startNextGroupAnnouncement('GROUP-DNI')

    then:
    !coordinator.commands.any { it.name == 'playerPlayGroupAnnouncementStream' }
    !appScript.appMemoryMap('groupAnnouncementQueues').containsKey('GROUP-DNI')
    appScript.logs.any { it.contains('Discarding expired queued announcement stale-announcement') }
  }

  def "announcement dispatch does not depend on lastUpdated offline polling"() {
    given:
    appScript.settings.groupAnnouncementMode = 'alwaysCoordinatorStream'
    makeAnnouncementRosterExact()
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [pending: [[
      correlationId: 'announcement-without-offline-poll', command: 'playAudioClip',
      uri: 'http://example.test/announcement.mp3', volume: '15', duration: 5,
      submittedAt: appScript.now(), coordinatorId: 'RINCON_COORD',
      playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']
    ]]]]

    when:
    appScript.startNextGroupAnnouncement('GROUP-DNI')

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.correlationId == 'announcement-without-offline-poll'
    coordinator.commands.any { it.name == 'playerPlayGroupAnnouncementStream' }
  }

  def "unlimited TTS retention disables expiration"() {
    when:
    appScript.settings.maximumTtsRetention = 'unlimited'

    then:
    appScript.getMaximumTtsRetentionMs() == null

    when:
    appScript.settings.maximumTtsRetention = '60'

    then:
    appScript.getMaximumTtsRetentionMs() == 3600000L
  }

  def "queued announcement uses audioClip when an external source replaces prior TTS"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.status = 'playing'
    coordinator.currentValues.transportStatus = 'playing'
    coordinator.currentValues.transportURI = 'https://music.example.test/external.mp3'
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [ownStreamUri: 'http://example.test/first.mp3', pending: [[
      correlationId: 'external-source-announcement', command: 'playAudioClip',
      uri: 'http://example.test/next.mp3', volume: '15', duration: 42,
      coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']]]]]

    when:
    appScript.startNextGroupAnnouncement('GROUP-DNI')

    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])
    then:
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 2
    !coordinator.commands.any { it.name == 'playerPlayGroupAnnouncementStream' }
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.mode == 'AUDIO_CLIP'
  }

  def "interrupted coordinator stream routes queued Automatic announcement to audioClip despite stale source state"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.status = 'playing'
    coordinator.currentValues.transportStatus = 'playing'
    coordinator.currentValues.transportURI = 'http://example.test/first.mp3'
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [ownStreamUri: 'http://example.test/first.mp3',
      active: [correlationId: 'first', mode: 'COORDINATOR_STREAM', coordinatorId: 'RINCON_COORD',
        playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']], pending: [[
          correlationId: 'next', command: 'playAudioClip', uri: 'http://example.test/next.mp3',
          volume: '15', duration: 42, coordinatorId: 'RINCON_COORD',
          playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']]]]]

    when:
    appScript.handleGroupAnnouncementProgress(coordinator, [groupDni: 'GROUP-DNI',
      correlationId: 'first', phase: 'INTERRUPTED', externalPlayback: true,
      replacementUri: 'https://music.example.test/track.mp3'])
    appScript.startNextGroupAnnouncement('GROUP-DNI')

    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])
    then:
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.size() == 2
    !coordinator.commands.any { it.name == 'playerPlayGroupAnnouncementStream' }
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.mode == 'AUDIO_CLIP'
  }

  def "fresh topology reports satisfy group observations"() {
    given:
    appScript.startGroupTopologyOperation(group, 'EXPLICIT')
    Map operation = appScript.getActiveGroupOperation()
    Long observedAt = appScript.now() + 1000L

    when:
    appScript.processTopologyPayload(coordinator, [groupId: 'GROUP-1', coordinatorId: 'RINCON_COORD',
      playerIds: ['RINCON_COORD', 'RINCON_FOLLOW'], observedAt: observedAt,
      playerDni: coordinator.deviceNetworkId])
    Map topology = appScript.readGroupOperationTopology(appScript.getActiveGroupOperation())

    then:
    topology.fresh == true
    topology.consistent == true
    topology.authorityPlayerId == 'RINCON_COORD'
    topology.playerIds == ['RINCON_COORD', 'RINCON_FOLLOW']
  }

  def "repeated subscription setup keeps one device event subscription per player"() {
    when:
    appScript.subscribeToGroupCommandRequests()
    appScript.subscribeToGroupCommandRequests()

    then:
    !appScript.subscriptions.any { it[0] in [coordinator, follower] &&
      it[1] in ['playerCommandRequest', 'groupTopologyOperation'] }
    !appScript.subscriptions.any { it[0] == group && it[1] in ['zgtInProgress', 'parentAppRequest'] }
    !appScript.subscriptions.any { it[1] == 'sonosGroupCommandRequest' }
    !appScript.subscriptions.any { it[1] in ['sonosPlayerStateUpdate', 'sonosPlayerAppRequest'] }
  }

  def "player topology attributes subscribe once per player"() {
    when:
    appScript.subscribeToGroupCommandRequests()
    appScript.subscribeToGroupCommandRequests()

    then:
    ['groupCoordinatorId', 'groupMemberCount', 'isGroupCoordinator', 'groupPlayerIds'].every { String attr ->
      appScript.subscriptions.count { it == [coordinator, attr, 'topologyAttributeHandler'] } == 1 &&
      appScript.subscriptions.count { it == [follower, attr, 'topologyAttributeHandler'] } == 1
    }
  }

  def "topology attribute handler rebuilds topology from attributes once per change"() {
    given:
    coordinator.currentValues.groupCoordinatorId = 'RINCON_COORD'
    coordinator.currentValues.groupPlayerIds = 'RINCON_FOLLOW,RINCON_COORD'
    coordinator.currentValues.groupId = 'GROUP-1'

    when:
    appScript.topologyAttributeHandler([device: coordinator, name: 'groupPlayerIds',
      value: 'RINCON_FOLLOW,RINCON_COORD'] as Event)

    then:
    appScript.atomicState.lastProcessedTopologyByDni[coordinator.deviceNetworkId] ==
      [coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW']]
    !appScript.scheduled.any { List job -> job[1] == 'zgtTopologyWatchdog' }

    when:
    appScript.scheduled.clear()
    appScript.topologyAttributeHandler([device: coordinator, name: 'isGroupCoordinator',
      value: 'on'] as Event)

    then:
    !appScript.scheduled.any { List job -> job[1] == 'zgtTopologyWatchdog' }
  }

  def "Favorite with full options dispatches directly without topology checks"() {
    when:
    appScript.processGroupCommandRequest([request: request('loadFavoriteFull', [
      favoriteId: '42', repeatMode: 'repeat all', queueMode: 'replace',
      shuffleMode: 'off', autoPlay: 'true', crossfadeMode: 'on'
    ], 1)])

    then:
    coordinator.commands.find { it.name == 'loadFavoriteFull' } == [
      name: 'loadFavoriteFull', favoriteId: '42', repeatMode: 'repeat all',
      queueMode: 'replace', shuffleMode: 'off', autoPlay: 'true', crossfadeMode: 'on'
    ]
    appScript.getActiveGroupOperation() == null
    [coordinator, follower, extra].every { SonosAppPlayerDouble player ->
      !player.commands.any { it.name in ['playerGetGroupsFull', 'playerCreateGroup', 'playerModifyGroupMembers'] }
    }
  }

  def "Favorite and playlist loads go straight to the current coordinator during topology operations"() {
    given:
    appScript.processGroupCommandRequest([request: request('on', [:], 1)])

    when:
    appScript.processGroupCommandRequest([request: request('loadFavoriteFull', [
      favoriteId: '42', repeatMode: 'repeat all', queueMode: 'replace',
      shuffleMode: 'off', autoPlay: 'true', crossfadeMode: 'on'
    ], 2)])

    appScript.processGroupCommandRequest([request: request('loadPlaylistFull', [
      playlistId: '88', repeatMode: 'off', queueMode: 'replace',
      shuffleMode: 'off', autoPlay: 'true', crossfadeMode: 'on'
    ], 3)])

    then:
    coordinator.commands.find { it.name == 'loadFavoriteFull' }.favoriteId == '42'
    coordinator.commands.find { it.name == 'loadPlaylistFull' }.playlistId == '88'
    appScript.atomicState.deferredGroupOperationCommands == null
  }

  def "group device state is exact in explicit mode and subset-based in additive mode"() {
    given:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW', 'RINCON_EXTRA']],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs']])

    when:
    appScript.publishZgtPlayerAttributes()

    then:
    group.currentValues.switch == 'off'

    when:
    appScript.storeGroupingContext([groupDni: 'GROUP-DNI', groupingMode: 'ADDITIVE',
      requiredPlayerIds: ['RINCON_COORD', 'RINCON_FOLLOW'], resolvedCoordinatorId: 'RINCON_COORD'])
    appScript.publishZgtPlayerAttributes()

    then:
    group.currentValues.switch == 'on'
    group.currentValues.currentlyJoinedPlayers.contains('RINCON_EXTRA')
  }

  def "track position preference is read from the app preference snapshot instead of device data"() {
    given:
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [enableTrackPositionUpdates: true]])
    coordinator.dataValues.enableTrackPositionUpdates = 'false'

    expect:
    appScript.isPlayerTrackPositionUpdatesEnabled(coordinator)
  }

  def "a group device whose coordinator leads no reported group is off"() {
    given:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_EXTRA': ['RINCON_FOLLOW']],
      groupNamesById: ['RINCON_EXTRA:1': 'Office']])

    when:
    appScript.publishZgtPlayerAttributes()

    then:
    group.currentValues.switch == 'off'
    group.currentValues.currentlyJoinedPlayers == ''
  }

  def "player topology attribute events never write group device membership"() {
    given: 'the live group matches the group device'
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs']])
    appScript.publishZgtPlayerAttributes()
    assert group.currentValues.switch == 'on'
    group.events.clear()
    appScript.appMemoryMap('pendingGroupStateUpdates').clear()

    when: 'a player reports a half-updated topology through its attributes'
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD,RINCON_EXTRA'
    coordinator.currentValues.isGroupCoordinator = 'off'
    appScript.topologyAttributeHandler([device: coordinator, name: 'groupPlayerIds',
      value: 'RINCON_COORD,RINCON_EXTRA'] as Event)
    runScheduledCallbacks()

    then:
    group.events.isEmpty()
    !appScript.appMemoryMap('pendingGroupStateUpdates').values().any { Map pending ->
      pending.containsKey('switch') || pending.containsKey('currentlyJoinedPlayers')
    }
  }

  def "a ZGT report that only reorders the same members never turns a matching group device off"() {
    given:
    group.dataValues.playerIds = 'RINCON_FOLLOW,RINCON_EXTRA'
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_EXTRA', 'RINCON_FOLLOW']],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs']])
    appScript.publishZgtPlayerAttributes()
    assert group.currentValues.switch == 'on'
    group.events.clear()

    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW', 'RINCON_EXTRA']],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs']])
    appScript.publishZgtPlayerAttributes()

    then:
    !group.events.any { Map event -> event.name == 'switch' }
    group.currentValues.switch == 'on'
  }

  def "parent app emits player and group attributes by DNI"() {
    when:
    appScript.sendChildAttributeEvents(coordinator, [transportStatus: 'playing'])
    appScript.queueGroupDeviceState('GROUP-DNI', [
      switch: 'on', currentlyJoinedPlayers: 'Kitchen, Kids Room',
      currentTrackName: 'B.Y.O.B.', currentArtistName: 'System Of A Down',
      currentAlbumName: 'Mezmerize', trackDescription: 'No More Tears by Ozzy Osbourne',
      currentTrackDuration: '0:04:16', currentTrackNumber: 3, trackData: '{}'
    ])
    appScript.drainGroupStateUpdates()

    then:
    coordinator.emittedAttributes().transportStatus == 'playing'
    group.emittedAttributes().switch == 'on'
    group.emittedAttributes().currentlyJoinedPlayers == 'Kitchen, Kids Room'
    group.emittedAttributes().currentTrackName == 'B.Y.O.B.'
    group.emittedAttributes().currentArtistName == 'System Of A Down'
    group.emittedAttributes().trackDescription == 'No More Tears by Ozzy Osbourne'
    group.emittedAttributes().currentTrackNumber == 3
    group.emittedAttributes().trackData == '{}'
    coordinator.refreshedPlaybackUpdates.isEmpty()
    group.refreshedPlaybackUpdates.isEmpty()
  }

  def "group state drain schedules once per eight groups and retains newer overflow values"() {
    given:
    ungroupedTopology()
    reportStandardVolumes()
    runScheduledCallbacks()
    (1..<24).each { Integer index ->
      SonosAppGroupDouble child = new SonosAppGroupDouble(deviceNetworkId: "GROUP-${index}")
      child.dataValues.putAll(group.dataValues)
      appScript.children << child
    }
    appScript.scheduled.clear()
    List jobs = appScript.scheduled
    Map pending = appScript.appMemoryMap('pendingGroupStateUpdates')

    when:
    appScript.recalculateVolumeState([], [], true)

    then:
    pending.size() == 24
    jobs.count { it[1] == 'drainGroupStateUpdates' } == 1

    when:
    appScript.drainGroupStateUpdates()

    then:
    pending.size() == 16
    jobs.count { it[1] == 'drainGroupStateUpdates' } == 2

    when:
    appScript.queueGroupDeviceState('GROUP-23', [volume: 81])
    jobs.clear()
    appScript.drainGroupStateUpdates()

    then:
    pending.size() == 8
    pending['GROUP-23'].volume == 81
    jobs.findAll { it[1] == 'drainGroupStateUpdates' } == [[1000, 'drainGroupStateUpdates', [overwrite: true]]]

    when:
    jobs.clear()
    appScript.drainGroupStateUpdates()

    then:
    pending.isEmpty()
    appScript.children.last().currentValues.volume == 81
    !jobs.any { it[1] == 'drainGroupStateUpdates' }
    !appScript.state.containsKey('pendingGroupStateUpdates')
  }

  def "group state enqueue rearms drain when scheduled marker is stale"() {
    given:
    appScript.state.groupStateDrainScheduled = true
    appScript.appMemory()['pendingGroupStateUpdates'] = ['GROUP-DNI': [switch: 'on']]

    when:
    appScript.queueGroupDeviceState('GROUP-DNI', [currentlyJoinedPlayers: 'Kitchen, Kids Room'])

    then:
    appScript.scheduled.any { List job -> job[1] == 'drainGroupStateUpdates' }
  }

  private void storeZgtTopology(Map<String, List<String>> followersByCoordinator) {
    appScript.atomicState.zgtPayload = [
      followersByCoordinator: followersByCoordinator,
      groupNamesById: followersByCoordinator.keySet().collectEntries { String id -> ["${id}:1".toString(), id] },
      groupIdsByCoordinator: followersByCoordinator.keySet().collectEntries { String id -> [id, "${id}:1".toString()] }
    ]
  }

  def "a refreshed group device takes switch and currentlyJoinedPlayers from the stored topology"() {
    given:
    coordinator.dataValues.name = 'Arc'
    follower.dataValues.name = "Kids' Room"
    storeZgtTopology(['RINCON_COORD': ['RINCON_FOLLOW']])

    when:
    appScript.refreshGroupDeviceState(group, coordinator, [coordinator, follower], [:])

    then: 'seeding schedules the shared ZGT publication instead of writing from a captured snapshot'
    appScript.scheduled.any { List job -> job[1] == 'publishZgtPlayerAttributes' }

    when:
    appScript.publishZgtPlayerAttributes()

    then:
    group.emittedAttributes().switch == 'on'
    group.emittedAttributes().currentlyJoinedPlayers == "Arc, Kids' Room"
    group.emittedAttributes().groupCoordinatorId == 'RINCON_COORD'
    group.emittedAttributes().groupCoordinatorName == 'Arc'
    group.emittedAttributes().groupId == 'RINCON_COORD:1'
  }

  def "a refreshed group device is off when the stored topology is not its configured group"() {
    given:
    coordinator.dataValues.name = 'Arc'
    storeZgtTopology(['RINCON_COORD': []])

    when:
    appScript.refreshGroupDeviceState(group, coordinator, [coordinator, follower], [:])
    appScript.publishZgtPlayerAttributes()

    then:
    group.emittedAttributes().switch == 'off'
    group.emittedAttributes().currentlyJoinedPlayers == 'Arc'
  }

  def "a refreshed group device publishes no membership before any topology is stored"() {
    given:
    appScript.atomicState.remove('zgtPayload')

    when:
    appScript.refreshGroupDeviceState(group, coordinator, [coordinator, follower], [:])

    then:
    !group.emittedAttributes().containsKey('switch')
    !group.emittedAttributes().containsKey('currentlyJoinedPlayers')
  }

  def "group membership seeding waits while player startup is running"() {
    given:
    storeZgtTopology(['RINCON_COORD': ['RINCON_FOLLOW']])
    appScript.appMemory()[appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY] = [status: 'running', stage: 'zgt']

    when:
    appScript.seedGroupDeviceMembership(group)

    then:
    !group.emittedAttributes().containsKey('switch')
    appScript.scheduled.every { List job -> job[1] != 'publishZgtPlayerAttributes' }
  }

  def "ungrouped group refresh reflects only the coordinator when individual control is disabled"() {
    given:
    group.currentValues.switch = 'on'
    coordinator.currentValues.isGrouped = 'off'
    coordinator.currentValues.isGroupCoordinator = 'on'
    coordinator.currentValues.volume = 10
    coordinator.currentValues.mute = 'muted'
    follower.currentValues.volume = 30
    follower.currentValues.mute = 'unmuted'

    when:
    appScript.refreshGroupDeviceState(group, coordinator, [coordinator, follower], [
      useProportionalVolume: true, controlUngroupedIndividually: false
    ])
    appScript.drainGroupStateUpdates()
    Map attributes = group.emittedAttributes()

    then:
    attributes.volume == 10
    attributes.groupVolume == 10
    attributes.mute == 'muted'
    attributes.groupMute == 'muted'
  }

  // ---------------------------------------------------------------------------
  // Calculated group volume and mute
  // ---------------------------------------------------------------------------

  private void putTopology(Map<String, String> groups) {
    // groups: coordinatorId -> comma-separated member ids
    reportZgt(groups, false)
  }

  private void groupedTopology() {
    putTopology(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA'])
  }

  private void ungroupedTopology() {
    putTopology(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW', 'RINCON_EXTRA': 'RINCON_EXTRA'])
  }

  private void report(String rincon, Integer volume, String mute = null) {
    List<Map> events = []
    if(volume != null) { events << [name: 'volume', value: volume] << [name: 'level', value: volume] }
    if(mute != null) { events << [name: 'mute', value: mute] }
    appScript.putRcEvents("DNI-${rincon}".toString(), events, 1L, ++rcObservationSequence)
    runScheduledCallbacks(['applyRcCallback'])
  }

  /** A coordinator's GroupRenderingControl report relayed by its player driver. */
  private void reportGrc(String rincon, Integer volume, String mute = null) {
    Map args = [:]
    if(volume != null) { args.groupVolume = volume }
    if(mute != null) { args.groupMute = mute }
    appScript.playerAppRequest([version: 1, channel: 'playerAppRequest', action: 'groupRendering',
      sourceDni: "DNI-${rincon}".toString(), requestId: UUID.randomUUID().toString(), args: args])
    runScheduledCallbacks(['publishGroupRenderingCallback'])
    appScript.drainGroupStateUpdates()
  }

  private void publishPreferences(Boolean proportional, Boolean individually) {
    appScript.groupPreferencesUpdated([deviceDni: 'GROUP-DNI',
      preferences: [useProportionalVolume: proportional, controlUngroupedIndividually: individually]])
  }

  /** Apply queued recalculation and batched group state, returning what the group device emitted. */
  private Map settle() {
    group.events.clear()
    // The helper checks what a recalculation delivers, so the device must not already hold the values.
    ['volume', 'groupVolume', 'mute', 'groupMute'].each { String name -> group.currentValues.remove(name) }
    runScheduledCallbacks()
    appScript.drainGroupStateUpdates()
    return group.emittedAttributes()
  }

  private void reportStandardVolumes() {
    report('RINCON_COORD', 10, 'muted')
    report('RINCON_FOLLOW', 21, 'muted')
    report('RINCON_EXTRA', 40, 'unmuted')
  }

  def "group device uses #expectedPlayers when #topology and proportional=#proportional individually=#individually"() {
    given:
    if(topology == 'grouped') { groupedTopology() } else { ungroupedTopology() }
    publishPreferences(proportional, individually)
    reportStandardVolumes()
    if(topology == 'grouped') { reportGrc('RINCON_COORD', 24, 'unmuted') }

    when:
    Map attributes = settle()

    then:
    attributes.volume == expectedVolume
    attributes.groupVolume == expectedVolume
    attributes.mute == expectedMute
    attributes.groupMute == expectedMute

    where:
    topology    | proportional | individually || expectedPlayers                    | expectedVolume | expectedMute
    'grouped'   | true         | false        || 'live Sonos group members'         | 24             | 'unmuted'
    'grouped'   | true         | true         || 'live Sonos group members'         | 24             | 'unmuted'
    'grouped'   | false        | false        || 'configured players'              | 16             | 'muted'
    'grouped'   | false        | true         || 'configured players'              | 16             | 'muted'
    'ungrouped' | true         | true         || 'configured players'              | 16             | 'muted'
    'ungrouped' | false        | true         || 'configured players'              | 16             | 'muted'
    'ungrouped' | true         | false        || 'the coordinator only'            | 10             | 'muted'
    'ungrouped' | false        | false        || 'the coordinator only'            | 10             | 'muted'
  }

  def "player group attributes come from the coordinator's GRC and reach every member"() {
    given:
    groupedTopology()
    publishPreferences(false, false)
    coordinator.events.clear(); follower.events.clear(); extra.events.clear()

    when:
    reportGrc('RINCON_COORD', 24, 'unmuted')

    then:
    ['COORD', 'FOLLOW', 'EXTRA'].every { String id ->
      childEventsFor("DNI-RINCON_${id}".toString()).any { Map e -> e.name == 'groupVolume' && e.value == 24 } &&
      childEventsFor("DNI-RINCON_${id}".toString()).any { Map e -> e.name == 'groupMute' && e.value == 'unmuted' } }

    when: 'a follower reports GRC it should not receive'
    appScript.childEvents.clear()
    reportGrc('RINCON_FOLLOW', 99, 'muted')

    then: 'the coordinator remains authoritative'
    appScript.childEvents.isEmpty()
    appScript.appMemoryMap('groupRenderingByCoordinator').keySet() == ['RINCON_COORD'] as Set
  }

  def "a player that joins a group receives the coordinator's cached GRC"() {
    given:
    ungroupedTopology()
    reportGrc('RINCON_COORD', 35, 'unmuted')
    appScript.childEvents.clear()

    when:
    groupedTopology()
    settle()

    then:
    childEventsFor('DNI-RINCON_FOLLOW').any { Map e -> e.name == 'groupVolume' && e.value == 35 }
    childEventsFor('DNI-RINCON_FOLLOW').any { Map e -> e.name == 'groupMute' && e.value == 'unmuted' }
  }

  def "group devices on a live group with unmanaged speakers publish the coordinator's GRC"() {
    given:
    putTopology(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW,RINCON_UNMANAGED'])
    publishPreferences(true, false)
    report('RINCON_COORD', 20, 'muted')
    report('RINCON_FOLLOW', 20, 'muted')

    when: 'the unmanaged speaker raised the group volume to 40'
    reportGrc('RINCON_COORD', 40, 'unmuted')
    runScheduledCallbacks()
    appScript.drainGroupStateUpdates()

    then:
    group.emittedAttributes().groupVolume == 40
    group.emittedAttributes().groupMute == 'unmuted'
  }

  def "group volume commands carry settings that seed the cache without calling the group device"() {
    given:
    group.reads.clear()

    when:
    appScript.groupAppRequest([version: 1, channel: 'groupAppRequest', groupDni: 'GROUP-DNI',
      requestId: 'seed-1', sequence: 1, command: 'volumeUp',
      args: [useProportionalVolume: false, controlUngroupedIndividually: true]])

    then:
    appScript.atomicState.groupPreferencesByDni['GROUP-DNI'].useProportionalVolume == false
    appScript.atomicState.groupPreferencesByDni['GROUP-DNI'].controlUngroupedIndividually == true
    appScript.scheduled.any { List job -> job[1] == 'recalculateVolumeStateCallback' } &&
        appScript.appMemoryMap('pendingVolumeRecalculation').request.groups == ['GROUP-DNI'] as Set
    !appScript.metaClass.respondsTo(appScript, 'seedGroupPreferenceSnapshots')
    group.reads.isEmpty()
  }

  def "group volume rounds the member average half up"() {
    given:
    groupedTopology()
    publishPreferences(true, false)

    expect:
    appScript.calculateVolumeState(['A', 'B'], [A: [volume: 10], B: [volume: 11]]).volume == 11
    appScript.calculateVolumeState(['A', 'B'], [A: [volume: 10], B: [volume: 15]]).volume == 13
    appScript.calculateVolumeState(['A', 'B', 'C'], [A: [volume: 10], B: [volume: 10], C: [volume: 11]]).volume == 10
    appScript.calculateVolumeState(['A', 'B', 'C'], [A: [volume: 0], B: [volume: 0], C: [volume: 100]]).volume == 33
  }

  def "mute is reported only when every selected player is muted"() {
    expect:
    appScript.calculateVolumeState(['A', 'B'], [A: [mute: 'muted'], B: [mute: 'muted']]).mute == 'muted'
    appScript.calculateVolumeState(['A', 'B'], [A: [mute: 'muted'], B: [mute: 'unmuted']]).mute == 'unmuted'
    appScript.calculateVolumeState(['A', 'B'], [A: [mute: 'muted']]).mute == 'unmuted'
    appScript.calculateVolumeState(['A'], [A: [mute: 'unmuted']]).mute == 'unmuted'
  }

  def "players without valid readings are skipped and no volume is published without any"() {
    given:
    groupedTopology()
    publishPreferences(false, false)

    when: 'nothing has reported'
    Map attributes = settle()

    then:
    !attributes.containsKey('volume')
    !attributes.containsKey('groupVolume')
    !attributes.containsKey('mute')

    when: 'one player reports and the rest are missing or invalid'
    report('RINCON_COORD', 30, 'unmuted')
    report('RINCON_FOLLOW', 150)
    appScript.putRcEvents('DNI-RINCON_EXTRA', [[name: 'volume', value: 'loud'], [name: 'mute', value: 'maybe']], 1L,
      ++rcObservationSequence)
    runScheduledCallbacks(['applyRcCallback'])
    attributes = settle()

    then:
    attributes.volume == 30
    attributes.groupVolume == 30
    attributes.mute == 'unmuted'
    !appScript.appMemoryMap('playerReadingsByRincon').containsKey('RINCON_EXTRA')
    appScript.appMemoryMap('playerReadingsByRincon').RINCON_FOLLOW == null
  }

  def "changing a group setting recalculates the group device from cached readings"() {
    given:
    groupedTopology()
    publishPreferences(true, false)
    reportStandardVolumes()
    settle()

    when:
    publishPreferences(false, false)

    then:
    appScript.atomicState.groupPreferencesByDni['GROUP-DNI'].useProportionalVolume == false
    appScript.atomicState.groupPreferencesByDni['GROUP-DNI'].controlUngroupedIndividually == false
    appScript.scheduled.any { List job -> job[1] == 'recalculateVolumeStateCallback' } &&
        appScript.appMemoryMap('pendingVolumeRecalculation').request.groups == ['GROUP-DNI'] as Set

    when:
    Map attributes = settle()

    then:
    attributes.volume == 16
    attributes.mute == 'muted'
  }

  def "an unchanged group preference snapshot does not schedule a recalculation"() {
    given:
    publishPreferences(false, true)
    runScheduledCallbacks()
    appScript.scheduled.clear()

    when:
    publishPreferences(false, true)

    then:
    !appScript.scheduled.any { List job -> job[1] == 'recalculateVolumeStateCallback' }
  }

  def "group preference snapshots from unknown groups are ignored"() {
    when:
    appScript.groupPreferencesUpdated([deviceDni: 'OTHER-GROUP', preferences: [useProportionalVolume: false]])

    then:
    !(appScript.atomicState.groupPreferencesByDni ?: [:]).containsKey('OTHER-GROUP')
    !appScript.state.containsKey('pendingVolumeRecalculation')
  }

  def "a missing preference snapshot falls back to proportional grouped control"() {
    given:
    groupedTopology()
    reportStandardVolumes()
    reportGrc('RINCON_COORD', 24, 'unmuted')

    when:
    Map attributes = settle()

    then:
    !appScript.state.containsKey('groupPreferencesByDni')
    attributes.volume == 24
  }

  def "readings before topology are replaced once the group and its GRC are known"() {
    given:
    publishPreferences(true, false)

    when: 'readings arrive before topology'
    reportStandardVolumes()
    Map beforeTopology = settle()
    groupedTopology()
    reportGrc('RINCON_COORD', 24, 'unmuted')
    Map afterTopology = settle()

    then: 'ungrouped coordinator-only value is replaced by the live group value'
    beforeTopology.volume == 10
    afterTopology.volume == 24
    afterTopology.mute == 'unmuted'
  }

  def "GRC that arrives before topology is held and applied once the coordinator is known"() {
    given:
    publishPreferences(true, false)

    when: 'the initial snapshot beats topology'
    reportGrc('RINCON_COORD', 50, 'muted')

    then:
    !appScript.appMemoryMap('groupRenderingByCoordinator').containsKey('RINCON_COORD')
    appScript.appMemoryMap('pendingGroupRenderingBySource').RINCON_COORD == [groupVolume: 50, groupMute: 'muted']

    when:
    appScript.childEvents.clear()
    groupedTopology()
    settle()

    then:
    appScript.appMemoryMap('groupRenderingByCoordinator').RINCON_COORD == [groupVolume: 50, groupMute: 'muted']
    appScript.appMemoryMap('pendingGroupRenderingBySource').isEmpty()
    ['COORD', 'FOLLOW', 'EXTRA'].every { String id ->
      childEventsFor("DNI-RINCON_${id}".toString()).any { Map e -> e.name == 'groupVolume' && e.value == 50 } }
    group.emittedAttributes().groupVolume == 50
  }

  def "held GRC from a source that turns out to be a follower is dropped"() {
    when:
    reportGrc('RINCON_FOLLOW', 70, 'unmuted')
    groupedTopology()
    settle()

    then:
    appScript.appMemoryMap('pendingGroupRenderingBySource').isEmpty()
    appScript.appMemoryMap('groupRenderingByCoordinator').isEmpty()
  }

  def "regrouping replaces stale derived values and ZGT repeats with the same roster do nothing"() {
    given:
    publishPreferences(true, false)
    groupedTopology()
    reportStandardVolumes()
    settle()
    coordinator.events.clear()

    when: 'the same topology is reported again'
    groupedTopology()

    then:
    !appScript.scheduled.any { List job -> job[1] == 'recalculateVolumeStateCallback' }

    when: 'the extra player leaves the group'
    putTopology(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW', 'RINCON_EXTRA': 'RINCON_EXTRA'])

    then:
    appScript.scheduled.any { List job -> job[1] == 'recalculateVolumeStateCallback' } &&
        appScript.appMemoryMap('pendingVolumeRecalculation').request.all == true

    when: 'each coordinator reports its new group state'
    settle()
    reportGrc('RINCON_COORD', 16, 'muted')
    reportGrc('RINCON_EXTRA', 40, 'unmuted')

    then:
    group.emittedAttributes().volume == 16
    group.emittedAttributes().mute == 'muted'
    childEventsFor('DNI-RINCON_COORD').any { Map e -> e.name == 'groupVolume' && e.value == 16 }
    childEventsFor('DNI-RINCON_EXTRA').any { Map e -> e.name == 'groupVolume' && e.value == 40 }
  }

  def "a new coordinator's group volume that beats the regrouping topology is applied when the topology lands"() {
    given: 'the extra player is a follower of the coordinator'
    publishPreferences(true, false)
    putTopology(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA'])
    settle()
    reportGrc('RINCON_COORD', 9)
    assert childEventsFor('DNI-RINCON_EXTRA').any { Map e -> e.name == 'groupVolume' && e.value == 9 }
    appScript.childEvents.clear()

    when: 'it leaves the group and reports its own group volume before the new topology arrives'
    reportGrc('RINCON_EXTRA', 30)

    then: 'the report is held, not applied under the old topology'
    !childEventsFor('DNI-RINCON_EXTRA').any { Map e -> e.name == 'groupVolume' }
    appScript.appMemoryMap('pendingGroupRenderingBySource')['RINCON_EXTRA'].groupVolume == 30

    when: 'the regrouping topology arrives'
    putTopology(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW', 'RINCON_EXTRA': 'RINCON_EXTRA'])
    settle()

    then:
    childEventsFor('DNI-RINCON_EXTRA').any { Map e -> e.name == 'groupVolume' && e.value == 30 }
    !appScript.appMemoryMap('pendingGroupRenderingBySource').containsKey('RINCON_EXTRA')
  }

  def "a group volume report from a player that stays a follower expires instead of applying later"() {
    given:
    putTopology(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA'])
    settle()
    reportGrc('RINCON_EXTRA', 30)
    assert appScript.appMemoryMap('pendingGroupRenderingBySource').containsKey('RINCON_EXTRA')

    when:
    Long held = appScript.appMemoryMap('pendingGroupRenderingBySource')['RINCON_EXTRA'].heldAsFollowerAt as Long
    appScript.appMemoryMap('pendingGroupRenderingBySource')['RINCON_EXTRA'].heldAsFollowerAt = held - appScript.GRC_FOLLOWER_HOLD_MS
    appScript.applyPendingGroupRendering()

    then:
    !appScript.appMemoryMap('pendingGroupRenderingBySource').containsKey('RINCON_EXTRA')
    !childEventsFor('DNI-RINCON_EXTRA').any { Map e -> e.name == 'groupVolume' && e.value == 30 }
  }

  def "a group device takes the coordinator's group volume when its players are grouped"() {
    given: 'the coordinator plays alone at 15 and the group device is off'
    publishPreferences(false, false)
    putTopology(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW', 'RINCON_EXTRA': 'RINCON_EXTRA'])
    runScheduledCallbacks()
    reportGrc('RINCON_COORD', 15)
    reportGrc('RINCON_FOLLOW', 30)
    settle()
    group.currentValues.volume = 15
    group.currentValues.groupVolume = 15
    group.events.clear()

    when: 'Sonos groups the follower with the coordinator, then reports the group volume'
    reportZgt(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW', 'RINCON_EXTRA': 'RINCON_EXTRA'])
    reportGrc('RINCON_COORD', 22)
    runScheduledCallbacks()
    appScript.drainGroupStateUpdates()

    then:
    group.currentValues.switch == 'on'
    group.currentValues.groupVolume == 22
    group.currentValues.volume == 22
  }

  def "only affected group devices are republished when an unrelated player reports"() {
    given:
    publishPreferences(true, false)
    putTopology(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW', 'RINCON_EXTRA': 'RINCON_EXTRA'])
    report('RINCON_COORD', 10, 'unmuted')
    report('RINCON_FOLLOW', 20, 'unmuted')
    settle()

    when:
    reportGrc('RINCON_EXTRA', 80, 'muted')
    Map attributes = settle()

    then:
    attributes.isEmpty()
    childEventsFor('DNI-RINCON_EXTRA').any { Map e -> e.name == 'groupVolume' && e.value == 80 }
  }

  def "player volume reports do not read child devices or group settings on the event path"() {
    given:
    groupedTopology()
    publishPreferences(false, false)
    [coordinator, follower, extra].each { it.reads.clear() }
    group.reads.clear()

    when:
    report('RINCON_COORD', 10, 'unmuted')
    report('RINCON_FOLLOW', 20, 'unmuted')
    settle()

    then:
    [coordinator, follower, extra].every { it.reads.isEmpty() }
    // Delivering to the group device reads its switch (active-group guard) and the volume attributes it skips when unchanged.
    group.reads.every { String read -> read in ['currentValue:switch', 'currentValue:volume', 'currentValue:groupVolume', 'currentValue:mute', 'currentValue:groupMute'] }
    group.emittedAttributes().volume == 15
  }

  def "refresh seeds missing readings and uses the settings carried by the request"() {
    given:
    groupedTopology()
    coordinator.currentValues.volume = 10
    coordinator.currentValues.mute = 'unmuted'
    follower.currentValues.volume = 30
    follower.currentValues.mute = 'unmuted'
    extra.currentValues.volume = 50
    extra.currentValues.mute = 'unmuted'
    group.currentValues.switch = 'on'
    group.events.clear()

    when:
    appScript.refreshGroupDeviceState(group, coordinator, [coordinator, follower], [
      useProportionalVolume: false, controlUngroupedIndividually: false
    ])
    appScript.drainGroupStateUpdates()

    then:
    appScript.atomicState.groupPreferencesByDni['GROUP-DNI'].useProportionalVolume == false
    group.emittedAttributes().volume == 20
    group.emittedAttributes().groupVolume == 20
  }

  def "group volume commands still use the existing coordinator group API"() {
    given:
    groupedTopology()
    coordinator.currentValues.isGrouped = 'on'
    coordinator.currentValues.isGroupCoordinator = 'on'

    when:
    appScript.executeGroupVolumeCommand(coordinator, [coordinator, follower], [level: 35,
      useProportionalVolume: true, controlUngroupedIndividually: false])

    then:
    coordinator.commands.any { Map command -> command.name == 'setGroupVolume' }
    !follower.commands.any { Map command -> command.name == 'setLevel' }
  }

  def "parent page is a coordination shell without player or group tables"() {
    given:
    appScript.settings.putAll([autoCheckUpdates: false, autoInstallUpdates: false])
    appScript.binding.setVariable('autoCheckUpdates', false)
    appScript.binding.setVariable('autoInstallUpdates', false)

    when:
    Map page = appScript.mainPage()

    then:
    page.title == 'Sonos Advanced Controller'
    appScript.app.childApps.size() == 4
    appScript.pageHrefs.any { List args ->
      args[0] instanceof Map && args[0].url == '/installedapp/configure/134/discoveryPage'
    }
    !appScript.metaClass.respondsTo(appScript, 'renderNewUiSpeakerTableMarkup')
    !appScript.metaClass.respondsTo(appScript, 'renderNewUiGroupTableMarkup')
  }

  def "main page creates one child on first open and opens it directly thereafter"() {
    given:
    appScript.settings.putAll([autoCheckUpdates: false, autoInstallUpdates: false])
    appScript.binding.setVariable('autoCheckUpdates', false)
    appScript.binding.setVariable('autoInstallUpdates', false)

    when:
    Map page = appScript.mainPage()
    Map reopenedPage = appScript.mainPage()

    then:
    page.title == 'Sonos Advanced Controller'
    reopenedPage.title == 'Sonos Advanced Controller'
    appScript.app.childApps.size() == 4
    appScript.pageHrefs.count { List args -> args[0] instanceof Map && args[0].url == '/installedapp/configure/134/discoveryPage' } == 2
  }

  def "catalog child apps are created unconditionally with their exact names and linked from the main page"() {
    given:
    appScript.settings.putAll([autoCheckUpdates: false, autoInstallUpdates: false])
    appScript.binding.setVariable('autoCheckUpdates', false)
    appScript.binding.setVariable('autoInstallUpdates', false)

    when:
    appScript.mainPage()
    appScript.mainPage()

    then:
    appScript.app.childApps*.name.sort() == ['Sonos Advanced Controller - Discovery & Management',
      'Sonos Advanced Controller - Favorites', 'Sonos Advanced Controller - Playlists', 'Sonos Advanced Controller - Presets']
    appScript.app.childApps.findAll { it.name.endsWith(' - Favorites') || it.name.endsWith(' - Playlists') }.every { it.label == it.name }
    appScript.pageHrefs.any { List args -> args[0] instanceof Map && args[0].url?.endsWith('/mainPage') && args[0].title == 'Sonos Favorites' }
    appScript.pageHrefs.any { List args -> args[0] instanceof Map && args[0].url?.endsWith('/mainPage') && args[0].title == 'Sonos Playlists' }
  }

  def "existing catalog children with the old short labels are relabeled to their full names"() {
    given:
    appScript.app.childApps << new dwinks.hubitat.stubs.MockInstalledApp(id: 960L, name: 'Sonos Advanced Controller - Favorites', label: 'Sonos Favorites')

    when:
    appScript.ensureCatalogChild('Sonos Advanced Controller - Favorites')

    then:
    appScript.app.childApps.find { it.id == '960' || it.name.endsWith('- Favorites') }.label == 'Sonos Advanced Controller - Favorites'
  }

  def "configure clears the retired daily refresh instead of scheduling it"() {
    given:
    appScript.app.metaClass.getName = { -> 'Sonos Advanced Controller' }

    when:
    appScript.configure(false)

    then:
    appScript.unschedules.contains('refreshFavoritesAndPlaylists')
    !appScript.scheduled.any { List job -> job[1] == 'refreshFavoritesAndPlaylists' }
    !appScript.metaClass.respondsTo(appScript, 'refreshFavoritesAndPlaylists')
    appScript.app.childApps*.name.containsAll(['Sonos Advanced Controller - Favorites', 'Sonos Advanced Controller - Playlists'])
  }

  def "catalog snapshots are delivered to the matching child app from a new execution"() {
    given:
    List<Map> delivered = []
    Map namedChildren = [:]
    ['Sonos Advanced Controller - Favorites', 'Sonos Advanced Controller - Playlists'].each { String childName ->
      def child = new dwinks.hubitat.stubs.MockInstalledApp(id: 900L + namedChildren.size(), name: childName)
      child.metaClass.storeCatalogSnapshot = { List<Map> records, String dni = null -> delivered << [child: childName, records: records, dni: dni] }
      namedChildren[childName] = child
      appScript.app.childApps << child
    }

    when:
    appScript.putCatalogSnapshot('PLAYER-1', 'playlists', [[id: '7', name: 'Mix', imageUrl: '']])

    then:
    delivered.isEmpty()
    appScript.scheduled*.getAt(1) == ['deliverPlaylistsCatalogSnapshot']
    appScript.scheduled[0][2].overwrite == true

    when:
    runScheduledCallbacks(['deliverPlaylistsCatalogSnapshot'])

    then:
    delivered == [[child: 'Sonos Advanced Controller - Playlists', records: [[id: '7', name: 'Mix', imageUrl: '']], dni: 'PLAYER-1']]
  }

  def "repeated catalog snapshots keep one pending delivery per catalog and deliver only the latest"() {
    given:
    List<Map> delivered = []
    ['Sonos Advanced Controller - Favorites', 'Sonos Advanced Controller - Playlists'].eachWithIndex { String childName, int index ->
      def child = new dwinks.hubitat.stubs.MockInstalledApp(id: 960L + index, name: childName)
      child.metaClass.storeCatalogSnapshot = { List<Map> records, String dni = null -> delivered << [child: childName, ids: records*.id, dni: dni] }
      appScript.app.childApps << child
    }
    // Hubitat replaces a pending job for the same handler when overwrite is true.
    appScript.metaClass.runInMillis = { Number ms, String method, Map opts = [:] ->
      if(opts?.overwrite == true) { appScript.scheduled.removeAll { List job -> job[1] == method } }
      appScript.scheduled << [ms, method, opts]
    }

    when: 'three players report the same household catalogs many times before any delivery runs'
    50.times { int pass ->
      ['PLAYER-1', 'PLAYER-2', 'PLAYER-3'].each { String dni ->
        appScript.putCatalogSnapshot(dni, 'playlists', [])
        appScript.putCatalogSnapshot(dni, 'favorites', [[id: "${pass}".toString(), name: 'Fav', imageUrl: '']])
      }
    }

    then: 'the app holds one delivery job per catalog, not one per report'
    appScript.scheduled*.getAt(1).sort() == ['deliverFavoritesCatalogSnapshot', 'deliverPlaylistsCatalogSnapshot']

    when:
    runScheduledCallbacks(['deliverFavoritesCatalogSnapshot', 'deliverPlaylistsCatalogSnapshot'])

    then: 'each child receives the latest snapshot once'
    delivered.size() == 2
    delivered.find { Map row -> row.child.endsWith('Playlists') } == [child: 'Sonos Advanced Controller - Playlists', ids: [], dni: 'PLAYER-3']
    delivered.find { Map row -> row.child.endsWith('Favorites') } == [child: 'Sonos Advanced Controller - Favorites', ids: ['49'], dni: 'PLAYER-3']
  }

  def "a catalog delivery job queued by the previous release still delivers"() {
    given:
    List<Map> delivered = []
    def child = new dwinks.hubitat.stubs.MockInstalledApp(id: 970L, name: 'Sonos Advanced Controller - Favorites')
    child.metaClass.storeCatalogSnapshot = { List<Map> records, String dni = null -> delivered << [ids: records*.id] }
    appScript.app.childApps << child
    appScript.withMemoryMap('catalogSnapshots') { Map snapshots -> snapshots.favorites = [dni: 'PLAYER-1', records: [[id: '3', name: 'Fav', imageUrl: '']]] }

    when:
    appScript.deliverCatalogSnapshot([catalogType: 'favorites'])

    then:
    delivered == [[ids: ['3']]]
  }

  def "a catalog snapshot stays in memory when the child app cannot accept it and is re-delivered on demand"() {
    given:
    List<Map> delivered = []
    def child = new dwinks.hubitat.stubs.MockInstalledApp(id: 950L, name: 'Sonos Advanced Controller - Playlists')
    int attempts = 0
    child.metaClass.storeCatalogSnapshot = { List<Map> records, String dni = null ->
      attempts++
      if(attempts == 1) { throw new IllegalStateException('child busy') }
      delivered << [records: records]
    }
    appScript.app.childApps << child
    appScript.putCatalogSnapshot('PLAYER-1', 'playlists', [[id: '7', name: 'Mix', imageUrl: '']])

    when:
    runScheduledCallbacks(['deliverPlaylistsCatalogSnapshot'])

    then:
    appScript.memoryMapCopy('catalogSnapshots').playlists.records*.id == ['7']
    !appScript.scheduled.any { List job -> job[1] == 'deliverPlaylistsCatalogSnapshot' }

    when:
    appScript.deliverRetainedCatalogSnapshots()
    runScheduledCallbacks(['deliverPlaylistsCatalogSnapshot'])

    then:
    delivered*.records == [[[id: '7', name: 'Mix', imageUrl: '']]]
  }

  def "management snapshot exposes detached player and group rows without a parent table cache"() {
    given:
    coordinator.dataValues.secondaryIds = 'RINCON_SUB'
    coordinator.dataValues.secondaryDeviceIps = '192.0.2.12'
    group.deviceNetworkId = "${appScript.app.id}-SonosGroupDevice-Family"
    group.dataValues.groupCoordinatorId = 'RINCON_COORD'
    group.dataValues.playerIds = 'RINCON_FOLLOW'

    when:
    Map snapshot = appScript.getProvisioningSnapshot()

    then:
    snapshot.playerRows.any { Map row -> row.id == 'RINCON_COORD' && row.secondaries[0].id == 'RINCON_SUB' }
    snapshot.groups.any { Map row -> row.name == 'Family' && row.followerIds == ['RINCON_FOLLOW'] }
    !appScript.state.containsKey('playerTableRows')
    !appScript.state.containsKey('groupTableRows')
  }

  def "legacy group configurations are exposed for child migration and pruned after acknowledgement"() {
    given:
    appScript.state.userGroups = [Family: [groupCoordinatorId: 'RINCON_COORD', playerIds: ['RINCON_FOLLOW']]]

    when:
    Map migration = appScript.getLegacyDiscoveryState()
    appScript.acknowledgeLegacyDiscoveryState()

    then:
    migration.groupConfigurations.Family.groupCoordinatorId == 'RINCON_COORD'
    !appScript.state.containsKey('userGroups')
  }

  def "group configuration changes queue on the parent for deferred device coordination"() {
    when:
    Map result = appScript.submitGroupManagementRequest([schemaVersion: 1, requestId: 'group-1',
      action: 'upsert', name: 'Family', groupCoordinatorId: 'RINCON_COORD', playerIds: ['RINCON_FOLLOW']])

    then:
    result.accepted == true
    appScript.app.getChildDevice("${appScript.app.id}-SonosGroupDevice-Family") == null
    appScript.state.pendingGroupConfigurationRequests['group-1'].name == 'Family'
    appScript.scheduled.any { List item -> item[1] == 'drainGroupConfigurationRequests' }
  }

  def "main page renders cached installed version without changing the async update result"() {
    given:
    appScript.state.putAll([updateAvailable: true, latestVersion: '99.0.0',
      installedAppVersion: '98.0.0', latestReleaseDate: '2026-11-01', latestReleaseUrl: 'https://example.com/release'])
    appScript.settings.putAll([autoCheckUpdates: false, autoInstallUpdates: false, useOldUi: false])
    appScript.binding.setVariable('autoCheckUpdates', false)
    appScript.binding.setVariable('autoInstallUpdates', false)

    when:
    Map page = appScript.mainPage()
    String noticeMarkup = appScript.renderNewUiUpdateNoticeMarkup()

    then:
    page.title == 'Sonos Advanced Controller'
    appScript.state.updateAvailable == true
    appScript.state.installedAppVersion == '98.0.0'
    appScript.asyncCalls.empty
    noticeMarkup.contains('settings[btnInstallUpdate]')
    noticeMarkup.contains('settings[btnDismissUpdate]')
  }

  def "runtime app does not retain discovery cache keys"() {
    expect:
    !appScript.state.containsKey('discoveredSonoses')
    !appScript.state.containsKey('discoveredSonosSecondaries')
    !appScript.atomicState.containsKey('discoveryRunning')
    !appScript.atomicState.containsKey('discoveryProbeAttempts')
  }

  def "audio clip group completion waits one second after the first terminal player callback"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [pending: [], active: [
      correlationId: 'muted-member-announcement', mode: 'AUDIO_CLIP',
      coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW'],
      playerStatuses: [RINCON_COORD: 'DONE']
    ]]]

    when:
    appScript.handleGroupAnnouncementProgress(follower, [groupDni: 'GROUP-DNI',
      correlationId: 'muted-member-announcement', phase: 'DISMISSED', reason: 'muted'])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.correlationId == 'muted-member-announcement'
    appScript.scheduled.any { List job -> job[1] == 'completeGroupAnnouncementAfterAudioClipGrace' && job[0] == 1000 }
    !appScript.logs.any { String entry -> entry.contains('finished (DONE)') }

    when:
    appScript.completeGroupAnnouncementAfterAudioClipGrace([groupDni: 'GROUP-DNI',
      correlationId: 'muted-member-announcement'])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active == null
    appScript.logs.any { String entry -> entry.contains('finished (DONE)') }
    !appScript.logs.any { String entry -> entry.contains('timed out') }
  }

  def "audio clip group completion advances after grace when another player never reports done"() {
    given:
    appScript.appMemory()['groupAnnouncementQueues'] = ['GROUP-DNI': [pending: [], active: [
      correlationId: 'missing-callback-announcement', mode: 'AUDIO_CLIP',
      coordinatorId: 'RINCON_COORD', playerIds: ['RINCON_COORD', 'RINCON_FOLLOW'],
      playerStatuses: [:]
    ]]]

    when:
    appScript.handleGroupAnnouncementProgress(coordinator, [groupDni: 'GROUP-DNI',
      correlationId: 'missing-callback-announcement', phase: 'DONE'])
    appScript.completeGroupAnnouncementAfterAudioClipGrace([groupDni: 'GROUP-DNI',
      correlationId: 'missing-callback-announcement'])

    then:
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active == null
    appScript.logs.any { String entry -> entry.contains('completion grace expired') && entry.contains('RINCON_FOLLOW') }
    appScript.logs.any { String entry -> entry.contains('finished (DONE)') }
  }

  def "stereo companion is the single stereo-pair secondary, never a sub or surround"() {
    expect:
    appScript.selectStereoCompanionSecondary([[id: 'R', deviceIp: '10.0.0.2', zoneKind: 'stereoPair']]).id == 'R'
    appScript.selectStereoCompanionSecondary([[id: 'S', deviceIp: '10.0.0.3', zoneKind: 'satellite']]) == null
    appScript.selectStereoCompanionSecondary([[id: 'S', deviceIp: '10.0.0.3', zoneKind: 'satellite'],
        [id: 'R', deviceIp: '10.0.0.2', zoneKind: 'stereoPair']]).id == 'R'
    appScript.selectStereoCompanionSecondary([]) == null
    appScript.selectStereoCompanionSecondary(null) == null
    appScript.selectStereoCompanionSecondary([[id: 'R', deviceIp: '10.0.0.2', zoneKind: 'stereoPair'],
        [id: 'R2', deviceIp: '10.0.0.4', zoneKind: 'stereoPair']]) == null
  }

  def "player provisioning request is validated, queued, and deferred by the parent"() {
    given:
    Map player = [id: 'RINCON_NEW', name: 'Bedroom', modelName: 'One', deviceIp: '192.168.1.12',
      hostId: 'RINCON_NEW', upnpPort: 1400, zoneKind: 'primary', eventTransport: 'upnp', unexpected: 'dropped']

    when:
    Map result = appScript.submitPlayerProvisioningRequest([schemaVersion: 2, requestId: 'request-1',
      dni: 'AA:BB:CC:DD:EE:03', player: player, secondaries: [:]])

    then:
    result.accepted == true
    appScript.app.getChildDevice('AA:BB:CC:DD:EE:03') == null
    appScript.state.pendingPlayerProvisioningRequests['request-1'].dni == 'AA:BB:CC:DD:EE:03'
    appScript.state.pendingPlayerProvisioningRequests['request-1'].player.with {
      hostId == 'RINCON_NEW' && upnpPort == 1400 && zoneKind == 'primary' && eventTransport == 'upnp' && !containsKey('unexpected')
    }
    appScript.scheduled.any { List item -> item[1] == 'drainPlayerProvisioningRequests' }
  }

  def "a provisioning request names exactly one player in the current format"() {
    given:
    Map player = [id: 'RINCON_NEW', name: 'Bedroom', deviceIp: '192.168.1.12']

    expect:
    !appScript.submitPlayerProvisioningRequest([schemaVersion: 1, requestId: 'r', selected: ['A'], players: [A: player], secondaries: [:]]).accepted
    !appScript.submitPlayerProvisioningRequest([schemaVersion: 2, requestId: 'r', dni: ['A', 'B'], player: player, secondaries: [:]]).accepted
    !appScript.submitPlayerProvisioningRequest([schemaVersion: 2, requestId: 'r', dni: 'bad dni!', player: player, secondaries: [:]]).accepted
    appScript.submitPlayerProvisioningRequest([schemaVersion: 2, requestId: 'r', dni: 'A', player: [name: 'x'], secondaries: [:]]).error == 'invalid_player_data'
  }

  def "queued provisioning requests are drained one player at a time"() {
    given:
    ['AA:01', 'AA:02', 'AA:03'].eachWithIndex { String dni, Integer index ->
      appScript.submitPlayerProvisioningRequest([schemaVersion: 2, requestId: "r${index}".toString(), dni: dni,
        player: [id: "RINCON_${index}".toString(), name: "P${index}".toString(), deviceIp: "192.168.1.${index + 10}".toString()], secondaries: [:]])

    }
    appScript.addedChildProperties.clear()

    when:
    appScript.drainPlayerProvisioningRequests()

    then: 'only the first request ran, and the drain is rescheduled for the rest'
    appScript.addedChildProperties.size() == 1
    appScript.state.pendingPlayerProvisioningRequests.keySet() as List == ['r1', 'r2']
    appScript.scheduled.any { List item -> item[1] == 'drainPlayerProvisioningRequests' }
  }

  def "a new player is created with all of its data so the driver initializes once with a usable address"() {
    given:
    Map player = [id: 'RINCON_542A1B67195401400', name: "Kids' Room", deviceIp: '192.168.1.34',
      upnpPort: 1400, hostId: 'RINCON_542A1B67195401400', zoneKind: 'primary', eventTransport: 'upnp']
    Map<String, Map> secondaries = [
      '542A1B5EC37E': [id: 'RINCON_542A1B5EC37E01400', primaryDeviceId: 'RINCON_542A1B67195401400', deviceIp: '192.168.1.39', zoneKind: 'stereoPair'],
      'F0F6C10B791A': [id: 'RINCON_F0F6C10B791A01400', primaryDeviceId: 'RINCON_OTHER01400', deviceIp: '192.168.1.149', zoneKind: 'satellite']]

    when:
    Boolean created = appScript.provisionPlayerDevice('542A1B671954', player, secondaries)

    then:
    created
    Map props = appScript.addedChildProperties.last()
    props.data.deviceIp == '192.168.1.34'
    props.data.id == 'RINCON_542A1B67195401400'
    props.data.hostId == 'RINCON_542A1B67195401400'
    props.data.secondaryIds == 'RINCON_542A1B5EC37E01400'
    props.data.secondaryDeviceIps == '192.168.1.39'
    props.data.rightChannelId == 'RINCON_542A1B5EC37E01400'
    props.data.rightChannelDeviceIp == '192.168.1.39'
    appScript.app.getChildDevice('542A1B671954').dataValues.deviceIp == '192.168.1.34'
    !appScript.scheduled.any { List item -> item[1] in ['runSecondaryConfiguration', 'retryProvisionedDeviceConfiguration'] }
  }

  def "a new player is queued by the app after addChildDevice returns, not initialized inline"() {
    given:
    RecordingPlayerDevice created = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    appScript.metaClass.addChildDevice = { String ns, String type, String dni, Map props ->
      assert created.initializeCalls == 0
      appScript.children << created
      return created
    }
    Map player = [id: 'RINCON_542A1B67195401400', name: "Kids' Room", deviceIp: '192.168.1.34']

    when:
    appScript.provisionPlayerDevice('542A1B671954', player, [:])

    then:
    created.initializeCalls == 0
    appScript.appMemoryMap(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY).registered[created.deviceNetworkId].reason == 'newPlayer'
  }

  def "a player without an id or address is not created"() {
    when:
    Boolean created = appScript.provisionPlayerDevice('542A1B671954', [name: 'Kids'], [:])

    then:
    !created
    appScript.addedChildProperties.every { Map props -> props.label != 'Sonos Advanced - Kids' }
    appScript.logs.any { String line -> line.startsWith('ERROR') && line.contains('missing id, deviceIp') }
  }

  def "saving an unchanged selection does not tell existing players to reconnect"() {
    given:
    RecordingPlayerDevice existing = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    existing.dataValues.putAll(id: 'RINCON_542A1B67195401400', name: "Kids' Room", deviceIp: '192.168.1.34', upnpPort: '1400',
      hostId: 'RINCON_542A1B67195401400', zoneKind: 'primary', eventTransport: 'upnp')
    appScript.children << existing
    Map player = [id: 'RINCON_542A1B67195401400', name: "Kids' Room", deviceIp: '192.168.1.34', upnpPort: 1400,
      hostId: 'RINCON_542A1B67195401400', zoneKind: 'primary', eventTransport: 'upnp']

    when:
    appScript.provisionPlayerDevice('542A1B671954', player, [:])

    then:
    existing.provisioningCalls.isEmpty()
  }

  def "recording the default port on a player created by an older release does not reconnect it"() {
    given:
    RecordingPlayerDevice existing = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    existing.dataValues.putAll(id: 'RINCON_542A1B67195401400', name: "Kids' Room", deviceIp: '192.168.1.34')
    appScript.children << existing
    Map player = [id: 'RINCON_542A1B67195401400', name: "Kids' Room", deviceIp: '192.168.1.34', upnpPort: 1400,
      hostId: 'RINCON_542A1B67195401400', zoneKind: 'primary', eventTransport: 'upnp']

    when:
    appScript.provisionPlayerDevice('542A1B671954', player, [:])

    then:
    existing.dataValues.upnpPort == '1400'
    existing.dataValues.hostId == 'RINCON_542A1B67195401400'
    existing.provisioningCalls.isEmpty()
  }

  def "topology endpoint changes require a matching device description before repairing an installed player"() {
    given:
    String id = 'RINCON_542A1B67195401400'
    RecordingPlayerDevice player = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    player.dataValues.putAll(id: id, deviceIp: '192.0.2.10', rightChannelDeviceIp: '192.0.2.20')
    appScript.children << player

    when:
    appScript.setZgtPayload([requested: true, sourceDni: player.deviceNetworkId, followersByCoordinator: [:],
      groupNamesById: [:], endpoints: [[id: id, location: 'http://192.0.2.11:1400/xml/device_description.xml']]])
    Map probe = appScript.asyncCalls.find { it.cb == 'playerEndpointProbeCallback' }
    appScript.playerEndpointProbeCallback(
      new AsyncResponse(status: 200, data: '<root><device><UDN>uuid:other</UDN></device></root>'), probe.data as Map)

    then:
    probe.params.uri == 'http://192.0.2.11:1400/xml/device_description.xml'
    player.dataValues.deviceIp == '192.0.2.10'
    player.provisioningCalls.empty

    when:
    AsyncResponse verified = new AsyncResponse(status: 200, data: "<root xmlns='urn:schemas-upnp-org:device-1-0'><device><UDN>uuid:${id}</UDN></device></root>")
    appScript.observePlayerEndpoints([[id: id, ip: '192.0.2.11', port: 1400]])
    appScript.playerEndpointProbeCallback(verified, probe.data as Map)
    assert player.dataValues.deviceIp == '192.0.2.10'
    probe = appScript.asyncCalls.last()
    appScript.playerEndpointProbeCallback(verified, probe.data as Map)

    then:
    player.dataValues.deviceIp == '192.0.2.11'
    player.dataValues.rightChannelDeviceIp == '192.0.2.20'
    player.provisioningCalls == [true]
  }

  void "an unverified competitor cannot cancel an IPv6 repair of either installed reference"() {
    given:
    String id = 'RINCON_542A1B67195401400'
    RecordingPlayerDevice player = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    player.dataValues.putAll(id: id, deviceIp: '192.0.2.10')
    RecordingPlayerDevice owner = new RecordingPlayerDevice(deviceNetworkId: 'AABBCCDDEEFF')
    owner.dataValues.putAll(id: 'RINCON_AABBCCDDEEFF01400', secondaryIds: id, secondaryDeviceIps: '192.0.2.10')
    appScript.children.addAll([player, owner])

    when:
    appScript.observePlayerEndpoints([[id: id, location: 'http://[2001:db8::42]:1400/xml/device_description.xml']])
    appScript.observePlayerEndpoints([[id: id, ip: '192.0.2.99', port: 1400]])
    List<Map> probes = appScript.asyncCalls.findAll { it.cb == 'playerEndpointProbeCallback' }
    probes.each { Map call ->
      AsyncResponse response = call.params.uri.contains('2001:db8::42') ?
          new AsyncResponse(data: "<root><device><UDN>uuid:${id}</UDN></device></root>") : new AsyncResponse(status: 404)
      appScript.playerEndpointProbeCallback(response, call.data as Map)
    }
    appScript.asyncCalls.findAll { it.cb == 'currentEndpointPreferenceCallback' }.each { Map call ->
      appScript.currentEndpointPreferenceCallback(null, call.data as Map)
    }

    then:
    probes.size() == 4
    player.dataValues.deviceIp == '[2001:db8::42]'
    owner.dataValues.secondaryDeviceIps == '[2001:db8::42]'
    player.provisioningCalls == [true]
    owner.provisioningCalls == [false]
  }

  void "a verified dual-stack alternate does not displace a working address or leave a stale verification badge"() {
    given:
    String id = 'RINCON_542A1B67195401400'
    RecordingPlayerDevice player = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    player.dataValues.putAll(id: id, deviceIp: '192.0.2.10')
    appScript.children << player
    AsyncResponse identity = new AsyncResponse(data: "<root><device><UDN>uuid:${id}</UDN></device></root>")

    when:
    appScript.observePlayerEndpoints([[id: id, ip: '[2001:db8::42]', port: 1400]])
    appScript.playerEndpointProbeCallback(identity, appScript.asyncCalls.last().data as Map)
    Map check = appScript.asyncCalls.last()
    appScript.currentEndpointPreferenceCallback(identity, check.data as Map)

    then:
    check.params.uri == 'http://192.0.2.10:1400/xml/device_description.xml'
    player.dataValues.deviceIp == '192.0.2.10'
    player.provisioningCalls.empty
    appScript.getProvisioningSnapshot().playerRows.find { it.id == id }.endpointCheck == null

    when:
    appScript.observePlayerEndpoints([[id: id, ip: '192.0.2.11', port: 1400]])
    Map probe = appScript.asyncCalls.last().data as Map
    player.dataValues.deviceIp = '192.0.2.12'
    appScript.playerEndpointProbeCallback(identity, probe)

    then:
    player.dataValues.deviceIp == '192.0.2.12'
    appScript.getProvisioningSnapshot().playerRows.find { it.id == id }.endpointCheck == null
  }

  void "endpoint recovery schedules one follow-up scan only when the original address is still installed"() {
    given:
    String id = 'RINCON_542A1B67195401400'
    RecordingPlayerDevice player = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    player.dataValues.putAll(id: id, deviceIp: '192.0.2.10')
    appScript.children << player
    appScript.reportPlayerEndpointFailure(player.deviceNetworkId, '192.0.2.10', 'transport HTTP 500')
    Map clock = [millis: 1000L]
    appScript.metaClass.now = { -> clock.millis as Long }
    appScript.storedEndpointProbeCallback(null, appScript.asyncCalls.last().data as Map)

    expect:
    appScript.scheduled.any { it[1] == 'startEndpointDiscovery' }
    !appScript.scheduled.any { it[1] == 'retryEndpointDiscovery' }

    when:
    clock.millis = 31000L
    appScript.startEndpointDiscovery()
    clock.millis = 61000L
    appScript.retryEndpointDiscovery()

    then:
    appScript.hubCommands.size() == 2
    appScript.scheduled.any { it[0] == 30 && it[1] == 'retryEndpointDiscovery' }

    when:
    player.dataValues.deviceIp = currentIp
    clock.millis = 91000L
    appScript.retryEndpointDiscovery()
    clock.millis = 151000L
    appScript.retryEndpointDiscovery()

    then:
    appScript.hubCommands.size() == 2 + commands

    where:
    currentIp    | commands
    '192.0.2.10' | 2
    '192.0.2.11' | 0
  }

  void "the Discovery table is redrawn when an endpoint check starts and after a verified address is written"() {
    given:
    String id = 'RINCON_542A1B67195401400'
    RecordingPlayerDevice player = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    player.dataValues.putAll(id: id, deviceIp: '192.0.2.10')
    appScript.children << player
    RecordingDiscoveryApp discovery = new RecordingDiscoveryApp(id: 900L, name: 'Sonos Advanced Controller - Discovery & Management')
    appScript.app.childApps << discovery

    when: 'a check starts'
    appScript.observePlayerEndpoints([[id: id, ip: '192.0.2.11', port: 1400]], 'Discovery')
    List refresh = appScript.scheduled.find { it[1] == 'refreshDiscoveryEndpointChecks' }
    appScript.refreshDiscoveryEndpointChecks()

    then:
    refresh[0] == 1 && refresh[2].overwrite == true && refresh[2].data == null
    discovery.endpointRefreshes == 1
    appScript.getProvisioningSnapshot().playerRows.find { it.id == id }.endpointCheck.status == 'verifying'

    when: 'the check verifies the speaker'
    appScript.scheduled.clear()
    Map probe = appScript.asyncCalls.find { it.cb == 'playerEndpointProbeCallback' }.data as Map
    appScript.playerEndpointProbeCallback(new AsyncResponse(data: "<root><device><UDN>uuid:${id}</UDN></device></root>"), probe)
    appScript.refreshDiscoveryEndpointChecks()

    then:
    appScript.scheduled.count { it[1] == 'refreshDiscoveryEndpointChecks' } == 1
    discovery.endpointRefreshes == 2
    Map row = appScript.getProvisioningSnapshot().playerRows.find { it.id == id }
    row.ip == '192.0.2.11' && row.endpointCheck.status == 'verified'
  }

  void "failure at a stored address starts discovery only if identity cannot be confirmed"() {
    given:
    RecordingPlayerDevice player = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    String id = 'RINCON_542A1B67195401400'
    player.dataValues.putAll(deviceIp: '192.0.2.10', id: id)
    appScript.children << player

    when:
    appScript.reportPlayerEndpointFailure(player.deviceNetworkId, '192.0.2.9', 'stale failure')

    then:
    !appScript.scheduled.any { it[1] == 'startEndpointDiscovery' }

    when:
    appScript.reportPlayerEndpointFailure(player.deviceNetworkId, '192.0.2.10', 'transport HTTP 500')

    then:
    !appScript.scheduled.any { it[1] == 'startEndpointDiscovery' }

    when:
    appScript.reportPlayerEndpointFailure(player.deviceNetworkId, '192.0.2.10', 'subscription HTTP 404')
    List probes = appScript.asyncCalls.findAll { it.cb == 'storedEndpointProbeCallback' }
    appScript.storedEndpointProbeCallback(reply, probes.first().data as Map)

    then:
    probes.size() == 1
    appScript.scheduled.count { it[1] == 'startEndpointDiscovery' } == scans

    where:
    reply                                                                                                           | scans
    new AsyncResponse(status: 200, data: '<root><device><UDN>uuid:RINCON_542A1B67195401400</UDN></device></root>') | 0
    new AsyncResponse(status: 200, data: '<root><device><UDN>uuid:other</UDN></device></root>')                    | 1
    new AsyncResponse(status: 200, data: 'not XML')                                                                | 1
    new AsyncResponse(status: 500)                                                                                 | 1
    null                                                                                                            | 1
  }

  void "a verified companion with a missing address is repaired without shifting other addresses"() {
    given:
    String missing = 'RINCON_AABBCCDDEE0101400'
    String known = 'RINCON_AABBCCDDEE0201400'
    String id = 'RINCON_542A1B67195401400'
    RecordingPlayerDevice player = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    player.dataValues.putAll(id: id, deviceIp: '192.0.2.10', secondaryIds: "${missing},${known}".toString(),
        secondaryDeviceIps: ',192.0.2.12')
    appScript.children << player

    expect:
    appScript.getProvisioningSnapshot().playerRows.find { it.id == id }.secondaries*.deviceIp == [null, '192.0.2.12']

    when:
    appScript.observePlayerEndpoints([[id: missing, ip: '192.0.2.11', port: 1400]])
    appScript.playerEndpointProbeCallback(
        new AsyncResponse(data: "<root><device><UDN>uuid:${missing}</UDN></device></root>"), appScript.asyncCalls.last().data as Map)

    then:
    player.dataValues.secondaryDeviceIps == '192.0.2.11,192.0.2.12'
    player.provisioningCalls == [false]
  }

  void "verified companion moves repair only current membership including the stereo child address"() {
    given:
    String right = 'RINCON_AABBCCDDEE0101400'
    String sub = 'RINCON_AABBCCDDEE0201400'
    RecordingPlayerDevice player = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    player.dataValues.putAll(id: 'RINCON_542A1B67195401400', deviceIp: '192.0.2.10', secondaryIds: "${right},${sub}".toString(),
      secondaryDeviceIps: '192.0.2.11,192.0.2.12', rightChannelId: right, rightChannelDeviceIp: '192.0.2.11')
    appScript.children << player

    when:
    appScript.observePlayerEndpoints([[id: right, ip: '192.0.2.21', port: 1400], [id: sub, ip: '192.0.2.22', port: 1400]])
    appScript.asyncCalls.findAll { it.cb == 'playerEndpointProbeCallback' }.reverseEach { Map call ->
      appScript.playerEndpointProbeCallback(new AsyncResponse(data: "<root><device><UDN>uuid:${call.data.id}</UDN></device></root>"), call.data)
    }

    then:
    player.dataValues.secondaryDeviceIps == '192.0.2.21,192.0.2.22'
    player.dataValues.rightChannelDeviceIp == '192.0.2.21'
    player.provisioningCalls == [false, false]

    when:
    appScript.observePlayerEndpoints([[id: sub, ip: '192.0.2.30', port: 1400]])
    Map pending = appScript.asyncCalls.last().data
    player.dataValues.putAll(secondaryIds: right, secondaryDeviceIps: '192.0.2.21')
    appScript.playerEndpointProbeCallback(new AsyncResponse(data: "<root><device><UDN>uuid:${sub}</UDN></device></root>"), pending)

    then:
    player.dataValues.secondaryDeviceIps == '192.0.2.21'
    player.provisioningCalls == [false, false]
  }

  def "an SSDP root announcement verifies an installed zone at its own UPnP port"() {
    given:
    RecordingPlayerDevice player = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954:1401')
    player.dataValues.putAll(id: 'RINCON_542A1B67195401401', deviceIp: '192.0.2.10', upnpPort: '1401')
    appScript.children << player

    when:
    2.times {
      appScript.processEndpointSsdpReply([ssdpUSN: 'uuid:RINCON_542A1B67195401400::upnp:rootdevice', networkAddress: 'C000020B'])
    }

    then:
    appScript.asyncCalls.findAll { it.cb == 'playerEndpointProbeCallback' }*.params*.uri ==
      ['http://192.0.2.11:1401/xml/device_description.xml']
    player.dataValues.deviceIp == '192.0.2.10'
  }

  def "a changed speaker address queues sequenced setup and a changed companion only reconciles its children"() {
    given:
    RecordingPlayerDevice existing = new RecordingPlayerDevice(deviceNetworkId: '542A1B671954')
    existing.dataValues.putAll(id: 'RINCON_542A1B67195401400', name: "Kids' Room", deviceIp: '192.168.1.34', upnpPort: '1400',
      hostId: 'RINCON_542A1B67195401400', zoneKind: 'primary', eventTransport: 'upnp')
    appScript.children << existing
    Map player = [id: 'RINCON_542A1B67195401400', name: "Kids' Room", deviceIp: '192.168.1.34', upnpPort: 1400,
      hostId: 'RINCON_542A1B67195401400', zoneKind: 'primary', eventTransport: 'upnp']
    Map<String, Map> pair = ['542A1B5EC37E': [id: 'RINCON_542A1B5EC37E01400', primaryDeviceId: 'RINCON_542A1B67195401400',
      deviceIp: '192.168.1.39', zoneKind: 'stereoPair']]

    when: 'a stereo partner appears'
    appScript.provisionPlayerDevice('542A1B671954', player, pair)

    then:
    existing.provisioningCalls == [false]
    existing.dataValues.rightChannelId == 'RINCON_542A1B5EC37E01400'

    when: 'the speaker moves to a new address'
    existing.provisioningCalls.clear()
    appScript.provisionPlayerDevice('542A1B671954', player + [deviceIp: '192.168.1.50'], pair)

    then:
    existing.provisioningCalls == [true]
    existing.dataValues.deviceIp == '192.168.1.50'
    ((Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY))
      .registered[existing.deviceNetworkId].reason == 'endpointChanged'

    when: 'the partner leaves'
    existing.provisioningCalls.clear()
    appScript.provisionPlayerDevice('542A1B671954', player + [deviceIp: '192.168.1.50'], [:])

    then:
    existing.provisioningCalls == [false]
    existing.dataValues.rightChannelId == null
    existing.dataValues.secondaryIds == null
  }

  def "player arrived and departed stubs log without persisting state"() {
    given:
    Map stateBefore = new LinkedHashMap(appScript.state)

    when:
    appScript.playerArrived('RINCON_542A1B66F5B201400', '542A1B66F5B2', 'Kitchen')
    appScript.playerDeparted('RINCON_542A1B66F5B201400', '542A1B66F5B2', 'Kitchen')

    then:
    appScript.logs.any { String entry -> entry.contains('Sonos player arrived: Kitchen (RINCON_542A1B66F5B201400, 542A1B66F5B2)') }
    appScript.logs.any { String entry -> entry.contains('Sonos player departed: Kitchen (RINCON_542A1B66F5B201400, 542A1B66F5B2)') }
    appScript.state == stateBefore
    coordinator.events.isEmpty()
    follower.events.isEmpty()
  }

  def "the ZGT entry point stores topology without child calls"() {
    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']])

    then:
    appScript.getStoredZgtEventsMap().keySet() == ['RINCON_COORD:1'] as Set
    appScript.state.zgtLastReport.sourcePlayerDni == coordinator.deviceNetworkId
    appScript.state.zgtLastReport.observedAt > 0L
    coordinator.events.isEmpty()
    follower.events.isEmpty()
  }

  def "ZGT payload publishes all topology attributes to every player on the scheduled pass"() {
    given:
    coordinator.updateDataValue('name', 'Living Room')
    follower.updateDataValue('name', 'Kitchen')
    extra.updateDataValue('name', 'Office')
    [coordinator, follower, extra].each { SonosAppPlayerDouble player ->
      ['groupId', 'groupCoordinatorId', 'groupPlayerIds'].each { String name -> player.currentValues.remove(name) }
    }

    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, 
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']],
      groupNamesById: ['RINCON_COORD:123': 'Downstairs']
    ])

    then:
    appScript.atomicState.zgtPayload.followersByCoordinator.RINCON_COORD == ['RINCON_FOLLOW']
    appScript.scheduled.any { List job -> job[0] == 1 && job[1] == 'publishZgtPlayerAttributes' }
    coordinator.events.isEmpty()
    follower.events.isEmpty()
    extra.events.isEmpty()

    when:
    appScript.publishZgtPlayerAttributes()
    List<String> required = ['groupCoordinatorId', 'groupCoordinatorName', 'groupId',
      'groupMemberCount', 'groupMemberNames', 'groupPlayerIds', 'isGroupCoordinator', 'isGrouped']
    Map coordinatorAttrs = coordinator.emittedAttributes()
    Map followerAttrs = follower.emittedAttributes()
    Map extraAttrs = extra.emittedAttributes()

    then:
    required.every { String name -> coordinatorAttrs.containsKey(name) && followerAttrs.containsKey(name) && extraAttrs.containsKey(name) }
    coordinatorAttrs.groupCoordinatorId == 'RINCON_COORD'
    coordinatorAttrs.groupCoordinatorName == 'Living Room'
    coordinatorAttrs.groupId == 'RINCON_COORD:123'
    coordinatorAttrs.groupMemberCount == 2
    coordinatorAttrs.groupPlayerIds == 'RINCON_COORD,RINCON_FOLLOW'
    followerAttrs.isGroupCoordinator == 'off'
    followerAttrs.isGrouped == 'on'
    extraAttrs.groupCoordinatorId == 'RINCON_EXTRA'
    extraAttrs.groupCoordinatorName == 'Office'
    extraAttrs.groupId == ''
    extraAttrs.groupMemberCount == 1
    extraAttrs.groupPlayerIds == 'RINCON_EXTRA'
    extraAttrs.isGroupCoordinator == 'on'
    extraAttrs.isGrouped == 'off'
    group.emittedAttributes().currentlyJoinedPlayers == 'Living Room, Kitchen'
    group.emittedAttributes().switch == 'on'
    !appScript.state.containsKey('pendingChildEvents')
    !appScript.scheduled.any { List job -> job[1] == 'drainQueuedChildEvents' }
  }

  def "a ZGT report that only reorders followers changes no events"() {
    given:
    coordinator.updateDataValue('name', 'Living Room')
    follower.updateDataValue('name', 'Kitchen')
    extra.updateDataValue('name', 'Office')
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW', 'RINCON_EXTRA']],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs']])
    appScript.publishZgtPlayerAttributes()
    runScheduledCallbacks()
    [coordinator, follower, extra, group]*.events*.clear()
    appScript.scheduled.clear()

    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 2L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_EXTRA', 'RINCON_FOLLOW']],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs']])

    then:
    appScript.atomicState.zgtPayload.followersByCoordinator.RINCON_COORD == ['RINCON_EXTRA', 'RINCON_FOLLOW']
    appScript.scheduled*.getAt(1) == ['publishZgtPlayerAttributes']

    when:
    appScript.publishZgtPlayerAttributes()

    then:
    [coordinator, follower, extra, group].every { it.events.isEmpty() }
  }

  def "roster comparison ignores member order but still detects real membership changes"() {
    given:
    Map<String, List<Map>> before = ['G': [[name: 'groupCoordinatorId', value: 'A'], [name: 'groupPlayerIds', value: 'A,B,C']]]
    Map<String, List<Map>> reordered = ['G': [[name: 'groupCoordinatorId', value: 'A'], [name: 'groupPlayerIds', value: 'A,C,B']]]
    Map<String, List<Map>> changed = ['G': [[name: 'groupCoordinatorId', value: 'A'], [name: 'groupPlayerIds', value: 'A,B']]]

    expect:
    appScript.rosterMembershipByCoordinator(before) == appScript.rosterMembershipByCoordinator(reordered)
    appScript.rosterMembershipByCoordinator(before) != appScript.rosterMembershipByCoordinator(changed)
  }

  def "a topology publication emits only the attributes that differ from the device's current values"() {
    given:
    coordinator.updateDataValue('name', 'Living Room')
    follower.updateDataValue('name', 'Kitchen')
    extra.updateDataValue('name', 'Office')
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']])
    appScript.publishZgtPlayerAttributes()
    [coordinator, follower, extra, group]*.events*.clear()

    when: 'the extra player joins the group'
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 2L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW', 'RINCON_EXTRA']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']])
    appScript.publishZgtPlayerAttributes()

    then: 'the follower, whose view of the group did change in membership, gets only the membership attributes'
    follower.events*.name as Set == ['groupMemberCount', 'groupMemberNames', 'groupPlayerIds'] as Set
    coordinator.events*.name as Set == ['groupMemberCount', 'groupMemberNames', 'groupPlayerIds'] as Set
    extra.events*.name as Set == ['groupCoordinatorId', 'groupCoordinatorName', 'groupId', 'groupMemberCount',
      'groupMemberNames', 'groupName', 'groupPlayerIds', 'isGroupCoordinator', 'isGrouped'] as Set
    extra.currentValues.groupName == 'Downstairs'
    group.events*.name.containsAll(['currentlyJoinedPlayers', 'switch'])
    group.currentValues.currentlyJoinedPlayers == 'Living Room, Office, Kitchen'
  }

  def "an identical ZGT snapshot still publishes a renamed follower"() {
    given:
    coordinator.updateDataValue('name', 'Living Room')
    follower.updateDataValue('name', 'Kitchen')
    Map groups = [followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']]
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L] + groups)
    appScript.publishZgtPlayerAttributes()
    [coordinator, follower, extra, group]*.events*.clear()

    when: 'a follower is renamed and the same topology is reported again'
    follower.updateDataValue('name', 'Pantry')
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 2L] + groups)
    appScript.publishZgtPlayerAttributes()

    then:
    coordinator.currentValues.groupMemberNames.contains('Pantry')
    follower.currentValues.groupMemberNames.contains('Pantry')
  }

  def "ZGT from a player that is not the elected subscriber is dropped and that player is told to release it"() {
    given:
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: appScript.now(), deviceIp: null, lastPayloadAt: appScript.now()]
    Map stranger = [sourceDni: follower.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_FOLLOW': []], groupNamesById: ['RINCON_FOLLOW:1': 'Intruder']]

    when:
    appScript.setZgtPayload(stranger)
    appScript.setZgtPayload(stranger + [sequence: 2L])

    then: 'nothing was stored, published or written to a child inline'
    appScript.atomicState.zgtPayload == null
    !appScript.scheduled.any { List job -> job[1] == 'publishZgtPlayerAttributes' }
    follower.zgtReleases == 0
    appScript.atomicState.readyForZgt.dni == coordinator.deviceNetworkId

    and: 'one release instruction is queued inside the cooldown'
    appScript.scheduled.count { List job -> job[1] == 'deliverZgtRelease' } == 1

    when:
    runScheduledCallbacks(['deliverZgtRelease'])

    then:
    follower.zgtReleases == 1
    coordinator.zgtReleases == 0
  }

  def "ZGT from the elected subscriber is accepted"() {
    given:
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: appScript.now(), deviceIp: null, lastPayloadAt: null]

    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']])

    then:
    appScript.atomicState.zgtPayload.groupNamesById == ['RINCON_COORD:1': 'Downstairs']
    appScript.atomicState.readyForZgt.lastPayloadAt != null
    !appScript.scheduled.any { List job -> job[1] == 'deliverZgtRelease' }
  }

  def "a topology snapshot a non-elected player fetched on request is accepted without a release"() {
    given:
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: appScript.now(), deviceIp: null, lastPayloadAt: appScript.now()]

    when:
    appScript.setZgtPayload([sourceDni: follower.deviceNetworkId, requested: true, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']])

    then:
    appScript.atomicState.zgtPayload.groupNamesById == ['RINCON_COORD:1': 'Downstairs']
    !appScript.scheduled.any { List job -> job[1] == 'deliverZgtRelease' }
  }

  def "between an eviction and the next election a late ZGT payload is dropped and does not reinstate the evicted player"() {
    given:
    appScript.evictZgtSubscriber(coordinator.deviceNetworkId, 'test')
    appScript.scheduled.clear()

    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']])

    then: 'nothing is stored, nobody is elected, and no release is queued while an election is pending'
    appScript.atomicState.zgtPayload == null
    appScript.atomicState.readyForZgt == null
    !appScript.scheduled.any { List job -> job[1] == 'deliverZgtRelease' }

    and: 'the next player to ask is elected and its payloads are accepted'
    appScript.electZgt(follower.deviceNetworkId).result == 'proceed'
    appScript.setZgtPayload([sourceDni: follower.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']])
    appScript.atomicState.zgtPayload != null
  }

  def "a handoff queues one callback per player: the winner is answered and the displaced holder released, each calling only its player"() {
    given:
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: appScript.now() - 400000L, deviceIp: null, lastPayloadAt: null]
    appScript.scheduled.clear()

    when:
    appScript.playerAppRequestHandler([channel: 'playerAppRequest', action: 'requestZgtElection',
      sourceDni: follower.deviceNetworkId, requestId: 'zgt-2', args: [:]])

    then: 'the election is already written, so the old holder is rejected before anyone is informed'
    appScript.atomicState.readyForZgt.dni == follower.deviceNetworkId
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': []], groupNamesById: ['RINCON_COORD:1': 'Old']]) == null
    appScript.atomicState.zgtPayload == null

    and: 'the answer and the release are separate jobs'
    appScript.scheduled.count { List job -> job[1] == 'deliverZgtElection' } == 1
    appScript.scheduled.count { List job -> job[1] == 'deliverZgtRelease' } >= 1
    !appScript.scheduled.any { List job -> job[1] == 'deliverZgtElection' && job[2].data.containsKey('releaseDni') }

    when: 'each job runs on its own, in either order'
    Map answer = appScript.scheduled.find { List job -> job[1] == 'deliverZgtElection' }[2].data
    Map release = appScript.scheduled.find { List job -> job[1] == 'deliverZgtRelease' }[2].data
    Long revision = appScript.atomicState.readyForZgt.electedAt as Long
    appScript.deliverZgtRelease(release)

    then: 'the release touched only the old holder'
    coordinator.zgtReleaseRevisions == [revision]
    follower.zgtElectionResults.isEmpty()

    when:
    appScript.deliverZgtElection(answer)

    then: 'the answer touched only the winner, at the election revision'
    answer.revision == revision
    follower.zgtElectionResults == ['proceed']
    follower.zgtElectionRevisions == [revision]
    follower.zgtReleases == 0
    coordinator.zgtElectionResults.isEmpty()
  }

  def "a wait goes to the driver only for a player that was told to proceed"() {
    given:
    Long revision = appScript.now()
    seedElection(coordinator.deviceNetworkId, revision)

    when: 'the follower never held anything'
    appScript.deliverZgtElection([playerDni: follower.deviceNetworkId, result: 'wait', revision: revision])

    then:
    follower.zgtElectionResults.isEmpty()

    when: 'the coordinator is told to proceed and later loses the election'
    appScript.deliverZgtElection([playerDni: coordinator.deviceNetworkId, result: 'proceed', revision: revision])
    Long next = revision + 5000L
    seedElection(follower.deviceNetworkId, next)
    appScript.deliverZgtElection([playerDni: coordinator.deviceNetworkId, result: 'wait', revision: next])

    then:
    coordinator.zgtElectionResults == ['proceed', 'wait']
    coordinator.zgtElectionRevisions == [revision, next]
  }

  def "a release for a player that holds the election now is skipped, and a stale one carries the current revision"() {
    given:
    Long current = appScript.now()
    seedElection(follower.deviceNetworkId, current)

    when:
    appScript.deliverZgtRelease([playerDni: follower.deviceNetworkId, revision: current - 5000L])
    appScript.deliverZgtRelease([playerDni: coordinator.deviceNetworkId, revision: current - 5000L])

    then:
    follower.zgtReleases == 0
    coordinator.zgtReleaseRevisions == [current]
  }

  def "re-election asks players one at a time and stops once an election exists"() {
    given:
    clearZgtElection()
    appScript.scheduled.clear()

    when:
    appScript.requestZgtReelection([excludeDni: 'nobody'])

    then: 'only the first candidate was asked and the next ask is its own job'
    [coordinator, follower, extra].sum { it.zgtReelectionRequests } == 1
    appScript.scheduled.count { List job -> job[1] == 'askNextZgtReelectionCandidate' } == 1

    when: 'that player wins the election before the next ask runs'
    String asked = [coordinator, follower, extra].find { it.zgtReelectionRequests == 1 }.deviceNetworkId
    appScript.electZgt(asked)
    runScheduledCallbacks(['askNextZgtReelectionCandidate'])

    then: 'nobody else is asked'
    [coordinator, follower, extra].sum { it.zgtReelectionRequests } == 1
  }

  def "an evicted mains player cannot block battery takeover while it remains installed"() {
    given:
    coordinator.dataValues.hasBattery = 'false'
    follower.dataValues.hasBattery = 'true'
    appScript.children.remove(extra)

    when:
    appScript.evictZgtSubscriber(coordinator.deviceNetworkId, 'offline')
    runScheduledCallbacks(['requestZgtReelection'])

    then:
    follower.zgtReelectionRequests == 1
    appScript.electZgt(coordinator.deviceNetworkId).result == 'wait'

    when:
    Map answer = appScript.electZgt(follower.deviceNetworkId)
    appScript.setZgtPayload([sourceDni: follower.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_FOLLOW': []], groupNamesById: ['RINCON_FOLLOW:1': 'Battery']])

    then:
    answer.result == 'proceed'
    appScript.atomicState.readyForZgt.dni == follower.deviceNetworkId
    appScript.atomicState.readyForZgt.lastPayloadAt != null
    appScript.atomicState.zgtPayload.followersByCoordinator == ['RINCON_FOLLOW': []]
  }

  def "an unsolicited battery request gives mains the first turn, then retries after an unconfirmed owner expires"() {
    given:
    Map clock = installStartupClock()
    clearZgtElection()
    coordinator.dataValues.hasBattery = 'false'
    follower.dataValues.hasBattery = 'true'
    appScript.children = [group, follower, coordinator]
    appScript.app.children = appScript.children

    when:
    Map answer = appScript.electZgt(follower.deviceNetworkId)
    runScheduledCallbacks(['requestZgtReelection'])

    then:
    answer.result == 'wait'
    coordinator.zgtReelectionRequests == 1
    follower.zgtReelectionRequests == 0

    when:
    Map mains = appScript.electZgt(coordinator.deviceNetworkId)
    clock.millis += appScript.ZGT_ELECTION_PAYLOAD_TIMEOUT_MS + 1L
    appScript.checkZgtElectionPayload()
    runScheduledCallbacks(['requestZgtReelection'])
    Map battery = appScript.electZgt(follower.deviceNetworkId)

    then:
    mains.result == 'proceed'
    follower.zgtReelectionRequests == 1
    battery.result == 'proceed'
    battery.revision > mains.revision
  }

  def "off only stops the configured coordinator when the preset is active"() {
    given:
    reportZgt(topology)

    when:
    appScript.processGroupCommandRequest([request: request(command, [stopCoordinatorOnOff: enabled])])

    then:
    coordinator.commands.count { it.name == 'stop' } == stops
    !follower.commands.any { it.name == 'stop' }
    !extra.commands.any { it.name == 'stop' }

    where:
    topology                                                                        | command           | enabled || stops
    ['RINCON_EXTRA': 'RINCON_COORD,RINCON_EXTRA', 'RINCON_FOLLOW': 'RINCON_FOLLOW']   | 'off'             | true    || 0
    ['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW']                                   | 'off'             | true    || 1
    ['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW']                                   | 'off'             | false   || 0
    ['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW']                                   | 'ungroupPlayers'  | true    || 0
  }

  private Map seedElection(String dni, Long electedAt) {
    Map election = [dni: dni, electedAt: electedAt, deviceIp: null, lastPayloadAt: null]
    appScript.atomicState.readyForZgt = election
    appScript.appMemory().put('zgtElectionSession', true)
    return election
  }

  def "a stale proceed becomes wait carrying the current election revision"() {
    given:
    Long oldRevision = appScript.now() - 20000L
    Long currentRevision = appScript.now()
    seedElection(follower.deviceNetworkId, currentRevision)

    when: 'the coordinator is answered for an election it has since lost'
    appScript.deliverZgtElection([playerDni: coordinator.deviceNetworkId, result: 'proceed', revision: oldRevision])

    then: 'it was never told to proceed, so there is nothing to release and no driver call'
    coordinator.zgtElectionResults.isEmpty()

    when: 'the same stale answer reaches a player that was told to proceed earlier'
    appScript.withMemoryMap('zgtGrantedPlayers') { Map granted -> granted[coordinator.deviceNetworkId] = [revision: oldRevision] }
    appScript.deliverZgtElection([playerDni: coordinator.deviceNetworkId, result: 'proceed', revision: oldRevision])

    then: 'it hears wait at the current revision, which releases it'
    coordinator.zgtElectionResults == ['wait']
    coordinator.zgtElectionRevisions == [currentRevision]
  }

  def "a proceed for an election that was cleared is delivered as wait"() {
    given:
    Long oldRevision = appScript.now() - 20000L
    clearZgtElection()
    appScript.withMemoryMap('zgtGrantedPlayers') { Map granted -> granted[coordinator.deviceNetworkId] = [revision: oldRevision] }

    when:
    appScript.deliverZgtElection([playerDni: coordinator.deviceNetworkId, result: 'proceed', revision: oldRevision])

    then:
    coordinator.zgtElectionResults == ['wait']
  }

  def "a proceed for the current election is delivered as written"() {
    given:
    Long revision = appScript.now()
    seedElection(coordinator.deviceNetworkId, revision)

    when:
    appScript.deliverZgtElection([playerDni: coordinator.deviceNetworkId, result: 'proceed', revision: revision])

    then:
    coordinator.zgtElectionResults == ['proceed']
    coordinator.zgtElectionRevisions == [revision]
  }

  def "a late wait or older proceed never reaches the player that holds the election now"() {
    given:
    Long oldRevision = appScript.now() - 20000L
    Long currentRevision = appScript.now()
    seedElection(follower.deviceNetworkId, currentRevision)

    when:
    appScript.deliverZgtElection([playerDni: follower.deviceNetworkId, result: 'wait', revision: oldRevision])
    appScript.deliverZgtElection([playerDni: follower.deviceNetworkId, result: 'proceed', revision: oldRevision])

    then: 'the winner is neither told to wait (which would unsubscribe it) nor re-answered'
    follower.zgtElectionResults.isEmpty()
    follower.zgtReleases == 0
  }

  def "the displaced holder is released with the current revision, never the stale one, and the holder is never released"() {
    given:
    Long oldRevision = appScript.now() - 20000L
    Long currentRevision = appScript.now()
    seedElection(follower.deviceNetworkId, currentRevision)

    appScript.withMemoryMap('zgtGrantedPlayers') { Map granted -> granted[extra.deviceNetworkId] = [revision: oldRevision] }

    when:
    appScript.deliverZgtRelease([playerDni: coordinator.deviceNetworkId, revision: oldRevision])
    appScript.deliverZgtRelease([playerDni: follower.deviceNetworkId, revision: oldRevision])
    appScript.deliverZgtElection([playerDni: extra.deviceNetworkId, result: 'wait', revision: oldRevision])

    then:
    coordinator.zgtReleaseRevisions == [currentRevision]
    follower.zgtReleases == 0
    extra.zgtElectionResults == ['wait']
    extra.zgtElectionRevisions == [currentRevision]
  }

  def "a superseded election never leaves two players told to subscribe"() {
    given: 'the coordinator is elected, then evicted and the follower elected before either answer is delivered'
    clearZgtElection()
    appScript.playerAppRequestHandler([channel: 'playerAppRequest', action: 'requestZgtElection',
      sourceDni: coordinator.deviceNetworkId, requestId: 'a', args: [:]])
    appScript.evictZgtSubscriber(coordinator.deviceNetworkId, 'test')
    appScript.playerAppRequestHandler([channel: 'playerAppRequest', action: 'requestZgtElection',
      sourceDni: follower.deviceNetworkId, requestId: 'b', args: [:]])
    List<Map> deliveries = appScript.scheduled.findAll { List job -> job[1] == 'deliverZgtElection' }.collect { List job -> (Map)job[2].data }

    when: 'the answers are delivered late, in election order'
    deliveries.each { Map data -> appScript.deliverZgtElection(data) }

    then:
    deliveries.size() == 2
    coordinator.zgtElectionResults.isEmpty() // its answer was stale and it never held anything
    follower.zgtElectionResults == ['proceed']
    appScript.atomicState.readyForZgt.dni == follower.deviceNetworkId
  }

  def "an election stored before a hub reboot is cleared at startup so the first election is clean"() {
    given:
    Long staleAt = appScript.now() - 600000L
    appScript.resetAppRuntimeMemory()
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: staleAt, deviceIp: null, lastPayloadAt: staleAt + 1000L]
    appScript.scheduled.clear()

    when:
    appScript.systemStartHandler()
    Map startup = (Map)appScript.appMemoryMap(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    appScript.startupSequencerCallback([token: startup.token, action: 'start'])

    then:
    appScript.atomicState.readyForZgt == null

    when: 'the first player to ask after the reboot is elected with a new revision and payload window'
    Map outcome = appScript.electZgt(follower.deviceNetworkId)
    appScript.scheduled.clear()
    appScript.checkZgtElectionPayload()

    then: 'the pre-reboot electedAt no longer applies, so the fresh election is not evicted'
    outcome.result == 'proceed'
    (outcome.revision as Long) > staleAt
    appScript.atomicState.readyForZgt.dni == follower.deviceNetworkId
    appScript.atomicState.readyForZgt.lastPayloadAt == null
    !appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' }

    and: 'the election arms the payload timer for its own window'
    appScript.electZgt(extra.deviceNetworkId).result == 'wait'
  }

  def "startup does not clear an election a player already won since the hub started"() {
    given:
    appScript.resetAppRuntimeMemory()
    appScript.atomicState.remove('readyForZgt')
    appScript.electZgt(follower.deviceNetworkId)

    when:
    appScript.systemStartHandler()

    then:
    appScript.atomicState.readyForZgt.dni == follower.deviceNetworkId
  }

  def "an election from before the reboot is discarded even if a player asks before the startup handler runs"() {
    given:
    appScript.resetAppRuntimeMemory()
    Long staleAt = appScript.now() - 100000L
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: staleAt, deviceIp: null, lastPayloadAt: null]

    when:
    Map outcome = appScript.electZgt(follower.deviceNetworkId)

    then: 'the follower is elected and the old holder is released with the new revision'
    outcome.result == 'proceed'
    outcome.previousDni == coordinator.deviceNetworkId
    appScript.atomicState.readyForZgt.dni == follower.deviceNetworkId
    (appScript.atomicState.readyForZgt.electedAt as Long) > staleAt
  }

  def "startup child entries store requests and acknowledgements then defer progression"() {
    when:
    appScript.playerInitRequested(coordinator.deviceNetworkId, 'firstSinceLoad')
    Map session = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    String token = session.token.toString()

    then:
    appScript.playerStartupStatus(coordinator.deviceNetworkId) == 'queued'
    appScript.playerStartupStatus(extra.deviceNetworkId) == 'unknown'
    session.registered[coordinator.deviceNetworkId].reason == 'firstSinceLoad'
    appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' && job[2].overwrite == false }
    coordinator.events.isEmpty()

    when: 'an acknowledgement from an older session arrives'
    appScript.playerStartupPhaseComplete(coordinator.deviceNetworkId, 'full', 'stale-token', false)

    then:
    !session.registered[coordinator.deviceNetworkId].acks.containsKey('full')

    when: 'the current acknowledgement is stored and a repeated manual Initialize is dropped'
    appScript.scheduled.clear()
    appScript.playerStartupPhaseComplete(coordinator.deviceNetworkId, 'full', token, true)
    appScript.playerInitRequested(coordinator.deviceNetworkId, 'manual')

    then:
    session.registered[coordinator.deviceNetworkId].acks.full.degraded
    appScript.scheduled.count { List job -> job[1] == 'startupSequencerCallback' } == 1
    appScript.logs.any { String line -> line.startsWith('DEBUG') && line.contains('Dropping manual Initialize') }
    coordinator.events.isEmpty()

    when:
    session.registered[coordinator.deviceNetworkId].status = 'active'
    String active = appScript.playerStartupStatus(coordinator.deviceNetworkId)
    session.registered[coordinator.deviceNetworkId].status = 'done'
    String done = appScript.playerStartupStatus(coordinator.deviceNetworkId)

    then:
    active == 'active'
    done == 'done'
  }

  def "Settle waits for uptime and two low-lag probes, with a sixty-second backstop"() {
    given:
    Map clock = installStartupClock(59L)
    Map session = createStartupSession('settle-token', 'settle')
    session.lagWaitStartedAt = clock.millis

    when:
    appScript.startupLagProbe([token: 'settle-token', scheduledAt: clock.millis])
    clock.millis += 1000L
    appScript.startupLagProbe([token: 'settle-token', scheduledAt: clock.millis])

    then:
    session.lowLagCount == 2
    !session.lowLagReady
    session.lagSamples == [0L, 0L]

    when: 'the hub passes the minimum uptime'
    clock.uptime = 60L
    clock.millis += 1000L
    appScript.startupLagProbe([token: 'settle-token', scheduledAt: clock.millis])
    appScript.startupSequencerCallback([token: 'settle-token', action: 'lagReady'])

    then:
    session.stage == 'collect'
    !session.lowLagReady
    session.lagSamples == [0L, 0L, 0L]

    when: 'a later lag wait reaches its hard limit'
    session = createStartupSession('backstop-token', 'settle')
    session.lagWaitStartedAt = clock.millis - appScript.STARTUP_LAG_BACKSTOP_MS
    appScript.startupLagProbe([token: 'backstop-token', scheduledAt: clock.millis - 300L])
    appScript.startupSequencerCallback([token: 'backstop-token', action: 'lagReady'])

    then:
    session.lagBackstops == 1
    session.backstops == 1
    session.stage == 'collect'
  }

  def "Collect advances after all players register, the quiet window or the fifteen-second cap"() {
    given:
    Map clock = installStartupClock()
    appScript.playerInitRequested(coordinator.deviceNetworkId, 'firstSinceLoad')
    Map session = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    String token = session.token.toString()

    when: 'the first request arms both bounded windows'
    appScript.startupCollectPlayers(token, 'request')

    then:
    session.stage == 'collect'
    appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' && job[2].data.action == 'collectQuiet' }
    appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' && job[2].data.action == 'collectCap' }

    when: 'the quiet window expires without another check-in'
    clock.millis += appScript.STARTUP_SHORT_COLLECT_QUIET_MS
    appScript.startupCollectPlayers(token, 'collectQuiet')

    then:
    session.stage == 'elect'
    session.participants == [coordinator.deviceNetworkId]

    when: 'the hard cap advances a separate session and records the backstop'
    session = createStartupSession('collect-cap-token', 'collect', [coordinator.deviceNetworkId])
    session.collectStartedAt = clock.millis - appScript.STARTUP_COLLECT_CAP_MS
    session.collectCapAt = clock.millis
    session.collectQuietAt = clock.millis - appScript.STARTUP_COLLECT_CAP_MS
    session.collectCapJobAt = session.collectCapAt
    appScript.startupCollectPlayers('collect-cap-token', 'collectCap')

    then:
    session.stage == 'elect'
    session.backstops == 1
    session.participants == [coordinator.deviceNetworkId]
  }

  def "startup prefers checked-in mains players and keeps a live short-session owner"() {
    given:
    installStartupClock()
    clearZgtElection()
    follower.dataValues.hasBattery = 'true'
    Map session = createStartupSession('boot-election-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'boot'
    session.participants = [coordinator.deviceNetworkId, follower.deviceNetworkId]

    when:
    appScript.startupRunElection('boot-election-token')

    then:
    appScript.atomicState.readyForZgt.dni == coordinator.deviceNetworkId
    session.zgt.candidates == [coordinator.deviceNetworkId, follower.deviceNetworkId]
    session.zgt.candidateDni == coordinator.deviceNetworkId
    coordinator.startupCalls == [[phase: 'zgt', token: 'boot-election-token']]

    when: 'a short request arrives while that elected owner is still alive'
    Long existingRevision = appScript.atomicState.readyForZgt.electedAt as Long
    session = createStartupSession('short-election-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'short'
    session.participants = [coordinator.deviceNetworkId, follower.deviceNetworkId]
    appScript.startupRunElection('short-election-token')

    then:
    appScript.atomicState.readyForZgt.electedAt == existingRevision
    session.ownerDni == coordinator.deviceNetworkId
    coordinator.startupCalls == [[phase: 'zgt', token: 'boot-election-token']]
    session.zgt.skippedElection
    session.stage == 'playerLag'
    session.playerQueue == [coordinator.deviceNetworkId, follower.deviceNetworkId]
  }

  def "startup tries the battery player after both mains candidates time out"() {
    given:
    installStartupClock()
    clearZgtElection()
    coordinator.dataValues.hasBattery = 'false'
    extra.dataValues.hasBattery = 'false'
    follower.dataValues.hasBattery = 'true'
    Map session = createStartupSession('battery-fallback', 'elect',
        [coordinator.deviceNetworkId, extra.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'boot'

    when:
    appScript.startupRunElection('battery-fallback')
    appScript.startupZgtTimeout([token: 'battery-fallback', revision: session.zgt.revision])
    appScript.startupZgtTimeout([token: 'battery-fallback', revision: session.zgt.revision])
    appScript.setZgtPayload([sourceDni: follower.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_FOLLOW': []], groupNamesById: ['RINCON_FOLLOW:1': 'Battery']])

    then:
    session.zgt.tried == [coordinator.deviceNetworkId, extra.deviceNetworkId, follower.deviceNetworkId]
    session.zgt.candidateDni == follower.deviceNetworkId
    appScript.atomicState.readyForZgt.dni == follower.deviceNetworkId
    appScript.atomicState.readyForZgt.lastPayloadAt != null
  }

  def "ZGT quiet time debounces every payload and two failed owners let startup continue"() {
    given:
    Map clock = installStartupClock()
    Map session = createStartupSession('zgt-quiet-token', 'zgt', [coordinator.deviceNetworkId])
    session.ownerDni = coordinator.deviceNetworkId
    session.zgt.candidateDni = coordinator.deviceNetworkId
    session.zgt.revision = 100L
    session.zgt.payloadCount = 1
    session.zgt.lastPayloadAt = clock.millis

    when:
    appScript.startupZgtPayloadCallback([token: 'zgt-quiet-token', revision: 100L])
    clock.millis += 2000L
    session.zgt.payloadCount = 2
    session.zgt.lastPayloadAt = clock.millis
    appScript.startupZgtPayloadCallback([token: 'zgt-quiet-token', revision: 100L])
    appScript.startupZgtQuietTimeout([token: 'zgt-quiet-token', revision: 100L])

    then:
    appScript.scheduled.findAll { List job -> job[1] == 'startupZgtQuietTimeout' }.every { List job -> job[2].overwrite == true }
    session.stage == 'zgt'

    when:
    clock.millis += appScript.STARTUP_ZGT_QUIET_MS
    appScript.startupZgtQuietTimeout([token: 'zgt-quiet-token', revision: 100L])

    then:
    session.zgt.quiet
    session.zgt.available
    session.stage == 'playerLag'

    when: 'each of two candidates fails to deliver a ZGT payload'
    session = createStartupSession('zgt-failure-token', 'zgt', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.ownerDni = coordinator.deviceNetworkId
    session.zgt.candidateDni = coordinator.deviceNetworkId
    session.zgt.revision = 200L
    session.zgt.candidates = [coordinator.deviceNetworkId, follower.deviceNetworkId]
    session.zgt.tried = [coordinator.deviceNetworkId]
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: 200L, deviceIp: null, lastPayloadAt: null]
    appScript.startupFailZgtCandidate('zgt-failure-token', 200L, 'test timeout')
    Map afterFirst = appScript.playerStartupSessionSnapshot()
    appScript.startupFailZgtCandidate('zgt-failure-token', afterFirst.zgt.revision as Long, 'test timeout')

    then:
    session.zgt.failures == 2
    session.zgt.available == false
    session.stage == 'playerLag'
    appScript.logs.any { String line -> line.startsWith('WARN') && line.contains('Continuing deferred player startup without ZGT') }
  }

  def "players are sequenced owner then coordinators then followers and absent ZGT members are skipped"() {
    given:
    installStartupClock()
    extra.currentValues.groupCoordinatorId = 'RINCON_EXTRA'
    Map session = createStartupSession('order-token', 'zgt', [coordinator.deviceNetworkId, follower.deviceNetworkId, extra.deviceNetworkId])
    session.ownerDni = coordinator.deviceNetworkId
    session.zgt.available = true
    session.zgt.payloadCount = 1
    appScript.atomicState[appScript.ZGT_PAYLOAD_STATE_KEY] = [followersByCoordinator: [
      RINCON_COORD: ['RINCON_FOLLOW'], RINCON_EXTRA: []]]

    when:
    appScript.startupBeginPlayerSequence('order-token', true)

    then:
    session.playerQueue == [coordinator.deviceNetworkId, extra.deviceNetworkId, follower.deviceNetworkId]
    session.skippedPlayers.isEmpty()

    when: 'a fresh topology omits one checked-in player'
    session = createStartupSession('skip-token', 'zgt', [coordinator.deviceNetworkId, follower.deviceNetworkId, extra.deviceNetworkId])
    session.ownerDni = coordinator.deviceNetworkId
    session.zgt.available = true
    session.zgt.payloadCount = 1
    appScript.atomicState[appScript.ZGT_PAYLOAD_STATE_KEY] = [followersByCoordinator: [RINCON_COORD: ['RINCON_FOLLOW']]]
    appScript.startupBeginPlayerSequence('skip-token', true)

    then:
    session.playerQueue == [coordinator.deviceNetworkId, follower.deviceNetworkId]
    session.skippedPlayers == [extra.deviceNetworkId]
    session.registered[extra.deviceNetworkId].status == 'skipped'
  }

  def "a player remains current while busy until the ninety-second limit, then degrades without overlap"() {
    given:
    Map clock = installStartupClock()
    Map session = createStartupSession('busy-token', 'player', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.playerQueue = [coordinator.deviceNetworkId, follower.deviceNetworkId]
    session.playerIndex = 0
    session.currentDni = coordinator.deviceNetworkId
    session.registered[coordinator.deviceNetworkId].status = 'active'
    session.playerWaitStartedAt = clock.millis
    session.playerHardLimitAt = clock.millis + appScript.STARTUP_PLAYER_HARD_LIMIT_MS
    coordinator.startupBusyValue = true

    when:
    clock.millis += appScript.STARTUP_PLAYER_ACK_TIMEOUT_MS
    appScript.startupPlayerAckTimeout([token: 'busy-token', dni: coordinator.deviceNetworkId])

    then:
    session.stage == 'player'
    session.currentDni == coordinator.deviceNetworkId
    appScript.scheduled.any { List job -> job[1] == 'startupPlayerAckTimeout' && job[2].overwrite == true }
    !follower.startupCalls.any { Map call -> call.phase == 'full' }

    when: 'the hard deadline expires while the first player still reports busy'
    clock.millis += appScript.STARTUP_PLAYER_HARD_LIMIT_MS - appScript.STARTUP_PLAYER_ACK_TIMEOUT_MS
    appScript.startupPlayerAckTimeout([token: 'busy-token', dni: coordinator.deviceNetworkId])

    then:
    session.stage == 'playerLag'
    session.currentDni == null
    session.playerIndex == 1
    session.degradedPlayers == [coordinator.deviceNetworkId]
    !follower.startupCalls.any { Map call -> call.phase == 'full' }
  }

  def "catalog startup waits for the owner acknowledgement and has a thirty-second timeout"() {
    given:
    Map clock = installStartupClock()
    Map session = createStartupSession('catalog-ack-token', 'players', [coordinator.deviceNetworkId])
    session.ownerDni = coordinator.deviceNetworkId
    session.zgt.available = true

    when:
    appScript.startupStartCatalogs('catalog-ack-token')

    then:
    session.stage == 'catalogs'
    session.catalogRequestSent
    coordinator.startupCalls.last() == [phase: 'catalogs', token: 'catalog-ack-token']
    appScript.scheduled.any { List job -> job[1] == 'startupCatalogTimeout' }

    when: 'the owner reports that its asynchronous catalog work finished'
    appScript.playerStartupPhaseComplete(coordinator.deviceNetworkId, 'catalogs', 'catalog-ack-token', false)
    appScript.startupSequencerCallback([token: 'catalog-ack-token', action: 'ack'])

    then:
    session.stage == 'opening'
    appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' && job[2].data.action == 'open' }

    when: 'a separate owner never acknowledges and the timeout expires'
    session = createStartupSession('catalog-timeout-token', 'players', [coordinator.deviceNetworkId])
    session.ownerDni = coordinator.deviceNetworkId
    session.zgt.available = true
    appScript.startupStartCatalogs('catalog-timeout-token')
    clock.millis += appScript.STARTUP_CATALOG_TIMEOUT_MS
    appScript.startupCatalogTimeout([token: 'catalog-timeout-token'])

    then:
    session.stage == 'opening'
    appScript.logs.any { String line -> line.startsWith('WARN') && line.contains('Catalog startup timed out') }
  }

  def "startup Open runs one consolidated volume pass and releases group publishing and policies"() {
    given:
    installStartupClock()
    Map session = createStartupSession('open-token', 'players', [])
    List<Map> recalculations = []
    coordinator.dataValues.remove('normalAnnouncementMode')
    coordinator.dataValues.remove('highPriorityAnnouncementMode')
    follower.dataValues.remove('normalAnnouncementMode')
    follower.dataValues.remove('highPriorityAnnouncementMode')
    appScript.metaClass.recalculateVolumeState = { Collection<String> players, Collection<String> groups, Boolean all ->
      recalculations << [players: new ArrayList(players), groups: new ArrayList(groups), all: all]
      appScript.recordStartupRecalculation()
    }

    when:
    appScript.queueVolumeRecalculation([coordinator.deviceNetworkId], [group.deviceNetworkId], false)
    appScript.queueGroupDeviceState(group.deviceNetworkId, [volume: 44])
    appScript.refreshPlayerAnnouncementPolicySnapshots(true)
    appScript.recalculateVolumeStateCallback()

    then:
    appScript.isPlayerStartupMode()
    recalculations.isEmpty()
    coordinator.dataValues.announcementCommandModes == null
    follower.dataValues.announcementCommandModes == null
    appScript.appMemoryMap(appScript.PENDING_VOLUME_RECALC_MEMORY_KEY).containsKey('request')
    appScript.appMemoryMap(appScript.PENDING_GROUP_STATE_QUEUE_KEY)[group.deviceNetworkId].volume == 44
    !appScript.scheduled.any { List job -> job[1] in ['recalculateVolumeStateCallback', 'drainGroupStateUpdates'] }

    when:
    session.stage = 'opening'
    appScript.startupOpenSession('open-token')

    then:
    !appScript.isPlayerStartupMode()
    recalculations == [[players: [], groups: [], all: true]]
    coordinator.dataValues.announcementCommandModes != null
    follower.dataValues.announcementCommandModes != null
    appScript.appMemoryMap(appScript.PENDING_VOLUME_RECALC_MEMORY_KEY).isEmpty()
    appScript.scheduled.count { List job -> job[1] == 'drainGroupStateUpdates' } == 1
    appScript.logs.any { String line -> line.startsWith('DEBUG') && line.contains('Deferred startup summary') }
  }

  def "a session that opens without a ZGT subscriber asks the players to elect one"() {
    given:
    installStartupClock()
    clearZgtElection()
    Map session = createStartupSession('no-zgt-token', 'opening', [coordinator.deviceNetworkId])
    appScript.scheduled.clear()

    when:
    appScript.startupOpenSession('no-zgt-token')

    then:
    appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' }
    appScript.logs.any { String line -> line.contains('finished without a ZGT subscriber') }
  }

  def "a session that opens with a ZGT subscriber does not ask for another election"() {
    given:
    installStartupClock()
    Map session = createStartupSession('with-zgt-token', 'opening', [coordinator.deviceNetworkId])
    appScript.scheduled.clear()

    when:
    appScript.startupOpenSession('with-zgt-token')

    then:
    !appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' }
  }

  def "a player that checks in after Collect joins the running queue or a follow-up session"() {
    given:
    installStartupClock()
    Map session = createStartupSession('late-token', 'player', [coordinator.deviceNetworkId])
    session.playerQueue = [coordinator.deviceNetworkId]
    session.playerQueueBuilt = true
    session.playerIndex = 0
    session.currentDni = coordinator.deviceNetworkId

    when:
    appScript.playerInitRequested(follower.deviceNetworkId, 'firstSinceLoad')

    then:
    session.playerQueue == [coordinator.deviceNetworkId, follower.deviceNetworkId]
    session.participants.contains(follower.deviceNetworkId)
    appScript.playerStartupStatus(follower.deviceNetworkId) == 'queued'

    when: 'a check-in during Catalogs misses the queue and Open hands it on'
    appScript.scheduled.clear()
    appScript.metaClass.recalculateVolumeState = { Collection<String> p, Collection<String> g, Boolean all -> }
    session = createStartupSession('late-catalog-token', 'catalogs', [coordinator.deviceNetworkId])
    session.playerQueueBuilt = true
    session.registered[coordinator.deviceNetworkId].status = 'done'
    appScript.playerInitRequested(extra.deviceNetworkId, 'firstSinceLoad')
    session.stage = 'opening'
    appScript.startupOpenSession('late-catalog-token')
    Map followUp = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    then:
    session.status == 'done'
    followUp.token != 'late-catalog-token'
    followUp.status == 'running'
    followUp.stage == 'collect'
    followUp.registered.keySet() as List == [extra.deviceNetworkId]
    appScript.playerStartupStatus(extra.deviceNetworkId) == 'queued'
    appScript.playerStartupStatus(coordinator.deviceNetworkId) == 'unknown'
    appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' && job[2].data.token == followUp.token }
    appScript.logs.any { String line -> line.startsWith('DEBUG') && line.contains('Deferred startup summary') }
  }

  List<String> topologyListingAllPlayers() {
    return ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA']
  }

  def "a topology report queues startup for a listed player that has not been set up since it loaded"() {
    given:
    installStartupClock()
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    extra.playerSetUpValue = false

    when:
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())
    Map session = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    then:
    session.registered.keySet() as List == [extra.deviceNetworkId]
    session.registered[extra.deviceNetworkId].reason == 'zgtArrival'
    appScript.playerStartupStatus(extra.deviceNetworkId) == 'queued'
    appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' && job[2].data.token == session.token }
  }

  def "a topology report queues a player the running session skipped"() {
    given:
    installStartupClock()
    Map session = createStartupSession('skip-token', 'player', [coordinator.deviceNetworkId])
    session.playerQueue = [coordinator.deviceNetworkId]
    session.playerQueueBuilt = true
    session.playerIndex = 0
    session.currentDni = coordinator.deviceNetworkId
    session.registered[extra.deviceNetworkId] = [reason: 'firstSinceLoad', status: 'skipped',
      requestedAt: appScript.now(), registeredAt: appScript.now(), acks: [:]]
    extra.playerSetUpValue = false

    when:
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())

    then:
    session.registered[extra.deviceNetworkId].status == 'queued'
    session.playerQueue == [coordinator.deviceNetworkId, extra.deviceNetworkId]
    appScript.playerStartupStatus(extra.deviceNetworkId) == 'queued'
  }

  def "a topology report leaves alone a player the running session is already starting"() {
    given:
    installStartupClock()
    Map session = createStartupSession('busy-token', 'player', [coordinator.deviceNetworkId, extra.deviceNetworkId])
    session.playerQueue = [coordinator.deviceNetworkId, extra.deviceNetworkId]
    session.playerQueueBuilt = true
    session.playerIndex = 0
    session.currentDni = coordinator.deviceNetworkId
    coordinator.playerSetUpValue = false
    extra.playerSetUpValue = false
    appScript.scheduled.clear()

    when:
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())

    then:
    session.playerQueue == [coordinator.deviceNetworkId, extra.deviceNetworkId]
    session.registered.keySet() as List == [coordinator.deviceNetworkId, extra.deviceNetworkId]
    !appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' }
  }

  def "each published ZGT report checks every listed player for one that needs startup"() {
    given:
    List<List<String>> checked = []
    appScript.metaClass.startupQueueUnstartedPlayers = { Collection<String> rincons -> checked << (rincons as List) }
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW'], 'RINCON_EXTRA': []],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs', 'RINCON_EXTRA:2': 'Office']])

    when:
    appScript.publishZgtPlayerAttributes()

    then:
    checked.size() == 1
    checked[0] as Set == ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA'] as Set
  }

  def "a returning speaker in a published ZGT report is queued for startup end to end"() {
    given:
    installStartupClock()
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    extra.playerSetUpValue = false
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW'], 'RINCON_EXTRA': []],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs', 'RINCON_EXTRA:2': 'Office']])

    when:
    appScript.publishZgtPlayerAttributes()
    Map session = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    then:
    session.registered.keySet() as List == [extra.deviceNetworkId]
    session.registered[extra.deviceNetworkId].reason == 'zgtArrival'
    appScript.playerStartupStatus(extra.deviceNetworkId) == 'queued'
  }


  def "a player that stays unset up is retried with growing waits that stop at an hour"() {
    given:
    Map clock = installStartupClock()
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    extra.playerSetUpValue = false
    List<Long> waits = []

    when:
    8.times {
      appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())
      Long wait = appScript.startupRetryWaitMs(extra.deviceNetworkId)
      waits << wait
      appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
      clock.millis += wait
    }

    then:
    waits == [120000L, 240000L, 480000L, 960000L, 1920000L, 3600000L, 3600000L, 3600000L]
    appScript.logs.count { String line -> line.startsWith('WARN') && line.contains('keeps failing startup') } == 1
  }

  def "a report during a retry wait starts nothing and schedules a recheck that queues the player later"() {
    given:
    Map clock = installStartupClock()
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    extra.playerSetUpValue = false
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW'], 'RINCON_EXTRA': []],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs', 'RINCON_EXTRA:2': 'Office']])
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    appScript.scheduled.clear()
    clock.millis += 30000L

    when:
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())

    then:
    appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY) == null
    appScript.scheduled.find { List job -> job[1] == 'recheckUnstartedPlayers' }[0] == 90000L

    when:
    clock.millis += 90000L
    appScript.recheckUnstartedPlayers()

    then:
    ((Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)).registered.keySet() as List ==
        [extra.deviceNetworkId]
  }

  def "one player waiting to retry does not hold back another"() {
    given:
    installStartupClock()
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    extra.playerSetUpValue = false
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    when:
    coordinator.playerSetUpValue = false
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())

    then:
    ((Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)).registered.keySet() as List ==
        [coordinator.deviceNetworkId]
  }

  def "a retry wait is forgotten after #event"() {
    given:
    installStartupClock()
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    extra.playerSetUpValue = false
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())

    when:
    reset.call(appScript, extra)

    then:
    appScript.startupRetryWaitMs(extra.deviceNetworkId) == 0L

    where:
    event                        | reset
    'the player is set up'       | { app, player -> app.appMemory().remove(app.PLAYER_STARTUP_SESSION_MEMORY_KEY); player.playerSetUpValue = true; app.startupQueueUnstartedPlayers(['RINCON_EXTRA']) }
    'its endpoint changes'       | { app, player -> app.enqueuePlayerStartupRequest(player.deviceNetworkId, 'endpointChanged') }
    'its driver asks to start'   | { app, player -> app.playerInitRequested(player.deviceNetworkId, 'manual') }
    'it is seen disabled'        | { app, player -> player.disabled = true; app.startupQueueUnstartedPlayers(['RINCON_EXTRA']) }
  }

  def "a disabled player is never queued, and is queued by the first report after it is enabled"() {
    given:
    installStartupClock()
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    extra.playerSetUpValue = false
    extra.disabled = true
    appScript.scheduled.clear()

    when:
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())
    appScript.enqueuePlayerStartupRequest(extra.deviceNetworkId, 'endpointChanged')

    then:
    appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY) == null
    appScript.scheduled.isEmpty()

    when:
    extra.disabled = false
    appScript.startupQueueUnstartedPlayers(topologyListingAllPlayers())

    then:
    appScript.playerStartupStatus(extra.deviceNetworkId) == 'queued'
  }

  def "a player disabled after it was queued is retired by its session instead of carried into another"() {
    given:
    Map clock = installStartupClock()
    appScript.metaClass.recalculateVolumeState = { Collection<String> p, Collection<String> g, Boolean all -> }
    Map session = createStartupSession('disabled-queued-token', 'collect', [extra.deviceNetworkId])
    session.collectQuietAt = clock.millis
    extra.disabled = true

    when:
    clock.millis += appScript.STARTUP_SHORT_COLLECT_QUIET_MS
    appScript.startupCollectPlayers('disabled-queued-token', 'collectQuiet')
    appScript.startupBeginPlayerSequence('disabled-queued-token', false)
    appScript.startupStartCurrentPlayer('disabled-queued-token')
    session.stage = 'opening'
    appScript.startupOpenSession('disabled-queued-token')

    then:
    extra.startupCalls.isEmpty()
    session.status == 'done'
    ((Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)).token == 'disabled-queued-token'
  }

  def "the disabled check reconnects and queues a player only once after it is enabled again"() {
    given:
    installStartupClock()
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    extra.disabled = true

    when:
    appScript.checkPlayerDisabledChanges()

    then:
    appScript.state.disabledPlayers == [extra.deviceNetworkId]
    extra.provisioningCalls.isEmpty()

    when: 'a code save empties app memory before the player is enabled'
    appScript.resetAppRuntimeMemory()
    extra.disabled = false
    appScript.checkPlayerDisabledChanges()
    appScript.checkPlayerDisabledChanges()

    then:
    extra.provisioningCalls == [true]
    [coordinator, follower].every { SonosAppPlayerDouble player -> player.provisioningCalls.isEmpty() }
    appScript.playerStartupStatus(extra.deviceNetworkId) == 'queued'
    appScript.state.disabledPlayers == []
  }

  def "a player that fails to reconnect does not stop the disabled check and is tried again"() {
    given:
    installStartupClock()
    appScript.state.disabledPlayers = [coordinator.deviceNetworkId, extra.deviceNetworkId]
    coordinator.metaClass.provisioningDataChanged = { Boolean changed -> throw new IllegalStateException('boom') }

    when:
    appScript.checkPlayerDisabledChanges()

    then:
    extra.provisioningCalls == [true]
    appScript.state.disabledPlayers == [coordinator.deviceNetworkId]
  }

  def "the disabled check evicts a disabled ZGT owner and asks for another election"() {
    given:
    installStartupClock()
    appScript.startupWriteZgtElection(coordinator.deviceNetworkId)
    coordinator.disabled = true
    appScript.scheduled.clear()

    when:
    appScript.checkPlayerDisabledChanges()

    then:
    appScript.atomicState[appScript.READY_FOR_ZGT_STATE_KEY] == null
    appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' && job[2].data.excludeDni == coordinator.deviceNetworkId }
  }

  def "the disabled check leaves an enabled ZGT owner alone"() {
    given:
    installStartupClock()
    appScript.startupWriteZgtElection(coordinator.deviceNetworkId)
    extra.disabled = true
    appScript.scheduled.clear()

    when:
    appScript.checkPlayerDisabledChanges()

    then:
    appScript.atomicState[appScript.READY_FOR_ZGT_STATE_KEY].dni == coordinator.deviceNetworkId
    !appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' }
  }

  def "the revision migration starts the disabled check without the app being re-saved"() {
    given:
    appScript.state.codeRevisionApplied = 2
    appScript.recurring.clear()
    extra.disabled = true

    when:
    appScript.runCodeRevisionMigration()

    then:
    appScript.recurring == [['5m', 'checkPlayerDisabledChanges']]
    appScript.state.disabledPlayers == [extra.deviceNetworkId]
  }

  def "a disabled player is not asked to hold the ZGT subscription"() {
    given:
    installStartupClock()
    clearZgtElection()
    coordinator.disabled = true
    createStartupSession('disabled-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])

    when:
    appScript.startupRunElection('disabled-token')
    Map session = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    then:
    !session.zgt.candidates.contains(coordinator.deviceNetworkId)
    session.zgt.candidates.contains(follower.deviceNetworkId)
    !coordinator.startupCalls.any { Map call -> call.phase == 'zgt' }
  }

  def "a disabled ZGT owner is no longer treated as alive"() {
    given:
    installStartupClock()
    Map election = [dni: coordinator.deviceNetworkId, electedAt: appScript.now(), lastPayloadAt: appScript.now()]

    expect:
    appScript.zgtSubscriberAlive(election, appScript.now())

    when:
    coordinator.disabled = true

    then:
    !appScript.zgtSubscriberAlive(election, appScript.now())
  }

  def "entering the election stage arms a watchdog that continues without ZGT when the election never runs"() {
    given:
    installStartupClock()
    createStartupSession('stuck-token', 'collect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    appScript.scheduled.clear()

    when: 'collect completes but the election callback is lost'
    appScript.startupTransitionStage('stuck-token', 'elect')
    List watchdog = appScript.scheduled.find { List job -> job[1] == 'startupStageWatchdog' }

    then:
    watchdog[0] == appScript.STARTUP_STAGE_WATCHDOG_MS.elect
    watchdog[2].data.stage == 'elect'

    when:
    appScript.scheduled.clear()
    appScript.startupStageWatchdog(watchdog[2].data as Map)
    Map session = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    then:
    session.stage != 'elect'
    session.backstops >= 1
    appScript.logs.any { String line -> line.startsWith('WARN') && line.contains('made no progress in stage elect') }
  }

  @spock.lang.Unroll
  def "a group turned off while startup is stuck in #stage updates its switch and members"() {
    given: 'a group device that is on, and a startup session whose next callback was lost'
    Map clock = installStartupClock()
    coordinator.dataValues.name = 'Arc'
    follower.dataValues.name = 'Kitchen'
    group.currentValues.putAll([switch: 'on', currentlyJoinedPlayers: 'Arc, Kitchen'])
    Map session = createStartupSession('stalled-token', stage, [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.stageStartedAt = appScript.now()
    session.lagWaitStartedAt = appScript.now()
    storeZgtTopology(['RINCON_COORD': [], 'RINCON_FOLLOW': []])

    when: 'the speakers ungroup while the session could still be working'
    clock.millis += 300000L - 1L
    appScript.publishZgtPlayerAttributes()

    then: 'players update and the group waits'
    appScript.isPlayerStartupMode()
    coordinator.emittedAttributes().isGrouped == 'off'
    !group.emittedAttributes().containsKey('switch')

    when: 'the session has made no progress for the limit'
    clock.millis += 1L
    appScript.publishZgtPlayerAttributes()

    then:
    !appScript.isPlayerStartupMode()
    group.emittedAttributes().switch == 'off'
    group.emittedAttributes().currentlyJoinedPlayers == 'Arc'
    appScript.logs.count { String line -> line.startsWith('WARN') && line.contains("no progress in stage ${stage}") } == 1

    where:
    stage << ['settle', 'collect', 'playerLag', 'player', 'catalogs', 'opening']
  }

  def "the five-minute check ends a stuck startup and releases the work it held"() {
    given:
    Map clock = installStartupClock()
    storeZgtTopology(['RINCON_COORD': ['RINCON_FOLLOW']])
    Map session = createStartupSession('stalled-token', 'playerLag', [coordinator.deviceNetworkId])
    session.stageStartedAt = appScript.now()
    session.lagWaitStartedAt = appScript.now()
    clock.millis += 300000L
    appScript.queueVolumeRecalculation([], [group.deviceNetworkId], false)
    appScript.queueGroupDeviceState(group.deviceNetworkId, [volume: 44])
    appScript.scheduled.clear()

    when:
    appScript.checkPlayerDisabledChanges()

    then:
    !appScript.isPlayerStartupMode()
    ['recalculateVolumeStateCallback', 'drainGroupStateUpdates', 'publishZgtPlayerAttributes'].every { String handler ->
      appScript.scheduled.any { List job -> job[1] == handler }
    }
  }

  @spock.lang.Unroll
  def "ending a stuck startup asks a speaker for topology when the stored one is #storedCase"() {
    given: 'grouped speakers'
    Map clock = installStartupClock()
    coordinator.dataValues.putAll([name: 'Arc', deviceIp: '192.168.1.10'])
    follower.dataValues.name = 'Kitchen'
    group.currentValues.putAll([switch: 'on', currentlyJoinedPlayers: 'Arc, Kitchen'])
    follower.currentValues.putAll([isGrouped: 'on', groupMemberCount: 2])
    if(storedCase == 'missing') { appScript.atomicState.remove('zgtPayload') }
    else { storeZgtTopology(['RINCON_COORD': ['RINCON_FOLLOW']]) }
    Map session = createStartupSession('stalled-token', 'zgt', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.lagWaitStartedAt = appScript.now()
    clock.millis += 300000L
    List<Map> requests = []
    appScript.metaClass.asynchttpPost = { String callback, Map params, Map data ->
      requests << [callback: callback, params: params, data: data]
    }
    appScript.metaClass.parseZoneGroupStateForHealth = { String xml ->
      [followersByCoordinator: ['RINCON_COORD': [], 'RINCON_FOLLOW': []],
        groupNamesById: ['RINCON_COORD:2': 'Arc', 'RINCON_FOLLOW:3': 'Kitchen'],
        groupIdsByCoordinator: ['RINCON_COORD': 'RINCON_COORD:2', 'RINCON_FOLLOW': 'RINCON_FOLLOW:3'], endpoints: []]
    }

    when:
    appScript.scheduled.clear()
    appScript.checkPlayerDisabledChanges()
    List<Map> topologyRequests = requests.findAll { Map request -> request.params.uri.contains('ZoneGroupTopology') }

    then: 'the stored topology is published only when there is one'
    appScript.scheduled.any { List job -> job[1] == 'publishZgtPlayerAttributes' } == (storedCase == 'outdated')
    // The regular owner check, no longer held back, may add its own request after this one.
    topologyRequests[0].callback == 'zgtHealthProbeCallback'
    topologyRequests[0].data.fallbackAttempt
    !follower.emittedAttributes().containsKey('isGrouped')
    !group.emittedAttributes().containsKey('switch')

    when: 'the speaker answers that the group has been split'
    clock.millis += 100L
    appScript.zgtHealthProbeCallback(new AsyncResponse(status: 200, data: '<ZoneGroupState/>'), topologyRequests[0].data as Map)
    appScript.publishZgtPlayerAttributes()

    then:
    follower.emittedAttributes().isGrouped == 'off'
    group.emittedAttributes().switch == 'off'
    group.emittedAttributes().currentlyJoinedPlayers == 'Arc'

    where:
    storedCase << ['missing', 'outdated']
  }

  def "a hub load recovery that keeps waiting for a busy player is not treated as stuck"() {
    given:
    Map clock = installStartupClock()
    Map session = createStartupSession('busy-token', 'playerLag', [coordinator.deviceNetworkId])
    session.stageStartedAt = appScript.now()
    clock.millis += 300000L + 60000L
    session.lagWaitStartedAt = appScript.now()

    expect:
    !appScript.releaseStalledStartup()
    appScript.isPlayerStartupMode()
  }

  def "a stage watchdog does nothing once its stage has moved on"() {
    given:
    installStartupClock()
    createStartupSession('moving-token', 'collect', [coordinator.deviceNetworkId])
    appScript.startupTransitionStage('moving-token', 'elect')
    Map data = (Map)appScript.scheduled.find { List job -> job[1] == 'startupStageWatchdog' }[2].data
    appScript.startupTransitionStage('moving-token', 'zgt')
    appScript.scheduled.clear()

    when:
    appScript.startupStageWatchdog(data)

    then:
    ((Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)).stage == 'zgt'
    !appScript.logs.any { String line -> line.contains('made no progress') }
  }

  def "a finished session reports done only for players it actually finished"() {
    given:
    installStartupClock()
    Map session = createStartupSession('finished-token', 'open', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.status = 'done'
    session.registered[coordinator.deviceNetworkId].status = 'done'

    expect:
    appScript.playerStartupStatus(coordinator.deviceNetworkId) == 'done'
    appScript.playerStartupStatus(follower.deviceNetworkId) == 'unknown'
  }

  def "a short session with no check-ins still reaches the end of Collect"() {
    given:
    Map clock = installStartupClock(600L)
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    when:
    appScript.beginPlayerStartupSession('appInitialize', false)
    Map session = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)
    appScript.startupSequencerCallback([token: session.token, action: 'start'])

    then:
    session.stage == 'collect'
    session.registered.isEmpty()
    appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' && job[2].data.action == 'collectQuiet' }
    appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' && job[2].data.action == 'collectCap' }

    when:
    clock.millis += appScript.STARTUP_SHORT_COLLECT_QUIET_MS
    appScript.startupSequencerCallback([token: session.token, action: 'collectQuiet'])

    then:
    session.stage == 'elect'
  }

  def "a recurring lag probe that runs on time measures no lag"() {
    given:
    Map clock = installStartupClock()
    Map session = createStartupSession('lag-token', 'playerLag')

    when:
    appScript.startupLagProbe([token: 'lag-token', scheduledAt: clock.millis])
    Map next = (Map)appScript.scheduled.findAll { List job -> job[1] == 'startupLagProbe' }.last()[2].data

    then:
    next.scheduledAt == clock.millis + appScript.STARTUP_LAG_SAMPLE_INTERVAL_MS
    !session.lowLagReady

    when: 'the delayed probe fires 10 ms after it was due'
    clock.millis += appScript.STARTUP_LAG_SAMPLE_INTERVAL_MS + 10L
    appScript.startupLagProbe(next)

    then:
    session.lagSamples == [0L, 10L]
    session.lowLagReady
    session.lagBackstops == 0
  }

  def "the per-player wait holds until a call into the next player returns promptly"() {
    given:
    Map clock = installStartupClock()
    Map session = createStartupSession('call-token', 'playerLag')
    session.playerQueue = [coordinator.deviceNetworkId]
    session.playerIndex = 0
    coordinator.startupResponsiveHook = { -> clock.millis += 15000L }

    when: 'scheduler lag is low but the call into the player stalls, as after a hub start'
    appScript.startupLagProbe([token: 'call-token', scheduledAt: clock.millis])
    appScript.startupLagProbe([token: 'call-token', scheduledAt: clock.millis])

    then:
    session.callSamples == [15000L, 15000L]
    session.lowLagCount == 0
    !session.lowLagReady

    when: 'calls return promptly again'
    coordinator.startupResponsiveHook = null
    appScript.startupLagProbe([token: 'call-token', scheduledAt: clock.millis])
    appScript.startupLagProbe([token: 'call-token', scheduledAt: clock.millis])

    then:
    session.callSamples == [15000L, 15000L, 0L, 0L]
    session.lowLagReady
    coordinator.startupResponsiveCalls == 4
  }

  def "settle rotates the responsiveness call through the players"() {
    given:
    Map clock = installStartupClock(90L)
    Map session = createStartupSession('settle-call-token', 'settle')

    when:
    appScript.startupLagProbe([token: 'settle-call-token', scheduledAt: clock.millis])
    appScript.startupLagProbe([token: 'settle-call-token', scheduledAt: clock.millis])

    then:
    session.callSamples.size() == 2
    session.lowLagReady
  }

  def "a session that starts within three minutes of a hub start settles as a boot session"() {
    given:
    Map clock = installStartupClock(65L)
    Map session = createStartupSession('late-boot-token', 'collect')
    session.kind = 'short'

    when:
    appScript.startupSequencerCallback([token: 'late-boot-token', action: 'collect'])

    then:
    session.kind == 'boot'
    session.stage == 'settle'

    when: 'a later session is a short session'
    clock.uptime = appScript.STARTUP_BOOT_UPTIME_SECONDS
    Map later = createStartupSession('later-token', 'collect')
    later.kind = 'short'
    appScript.startupSequencerCallback([token: 'later-token', action: 'collect'])

    then:
    later.kind == 'short'
    later.stage != 'settle'
  }

  def "a persisted owner that lost its live subscription to a driver reload is elected again"() {
    given:
    installStartupClock()
    clearZgtElection()
    follower.dataValues.hasBattery = 'true'
    Map boot = createStartupSession('boot-owner-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    boot.kind = 'boot'
    appScript.startupRunElection('boot-owner-token')
    Long previousRevision = appScript.atomicState.readyForZgt.electedAt as Long

    when:
    coordinator.startupOwnsZgtValue = false
    Map session = createStartupSession('reload-owner-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'short'
    appScript.startupRunElection('reload-owner-token')

    then:
    !session.zgt.skippedElection
    (appScript.atomicState.readyForZgt.electedAt as Long) > previousRevision
    coordinator.startupCalls.last() == [phase: 'zgt', token: 'reload-owner-token']
    session.stage == 'zgt'
  }

  def "an election persisted from before this app load is replaced without asking its driver"() {
    given: 'a reboot left the old election in atomicState and app memory empty'
    installStartupClock()
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: appScript.now(),
      lastPayloadAt: appScript.now(), revision: appScript.now()]
    appScript.appMemory().remove('zgtElectionSession')
    follower.dataValues.hasBattery = 'true'
    Integer ownershipAsks = 0
    coordinator.metaClass.startupOwnsZgt = { -> ownershipAsks++; true }
    Map session = createStartupSession('reboot-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'short'

    when:
    appScript.startupRunElection('reboot-token')

    then:
    ownershipAsks == 0
    !session.zgt.skippedElection
    session.stage == 'zgt'
    coordinator.startupCalls.last() == [phase: 'zgt', token: 'reboot-token']
  }

  def "an election that returns after the stage watchdog moved the session on does nothing"() {
    given: 'the ownership call is slow and the watchdog gives up on the election meanwhile'
    installStartupClock()
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: appScript.now(),
      lastPayloadAt: appScript.now(), revision: appScript.now()]
    appScript.appMemory().put('zgtElectionSession', true)
    Map session = createStartupSession('slow-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'short'
    coordinator.metaClass.startupOwnsZgt = { -> session.stage = 'playerLag'; false }

    when:
    appScript.startupRunElection('slow-token')

    then:
    session.stage == 'playerLag'
    !coordinator.startupCalls.any { Map call -> call.phase == 'zgt' }
    appScript.logs.any { String line -> line.contains('Startup stage elect already moved on') }
  }

  def "a startup election releases the displaced owner from its own callback, not inline"() {
    given: 'the previous owner was elected earlier this app load and no longer holds the role'
    installStartupClock()
    appScript.atomicState.readyForZgt = [dni: follower.deviceNetworkId, electedAt: appScript.now(),
      lastPayloadAt: appScript.now(), revision: appScript.now()]
    appScript.appMemory().put('zgtElectionSession', true)
    follower.startupOwnsZgtValue = false
    follower.dataValues.hasBattery = 'true'
    Map session = createStartupSession('release-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'short'

    when:
    appScript.startupRunElection('release-token')

    then: 'the new owner was asked to subscribe without waiting on the displaced player'
    coordinator.startupCalls.last() == [phase: 'zgt', token: 'release-token']
    follower.zgtReleases == 0
    appScript.scheduled.any { List job -> job[1] == 'startupReleaseZgtOwnerCallback' && job[2].data.dni == follower.deviceNetworkId }

    when:
    runScheduledCallbacks(['startupReleaseZgtOwnerCallback'])

    then:
    follower.zgtReleases == 1
  }

  def "election reads a missing battery value before choosing candidates"() {
    given:
    installStartupClock()
    clearZgtElection()
    coordinator.dataValues.remove('hasBattery')
    follower.dataValues.hasBattery = 'true'
    List<String> probed = []
    appScript.metaClass.probePlayerHasBattery = { String ip, String port -> probed << ip; return false }
    Map session = createStartupSession('battery-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'boot'

    when:
    appScript.startupRunElection('battery-token')

    then:
    probed.size() == 1
    coordinator.dataValues.hasBattery == 'false'
    session.zgt.candidates == [coordinator.deviceNetworkId, follower.deviceNetworkId]
  }

  def "a new player is created with its battery capability already in its data"() {
    given:
    List<List<String>> probes = []
    appScript.metaClass.probePlayerHasBattery = { String ip, String port -> probes << [ip, port]; return result }
    Map player = [id: 'RINCON_542A1B67195401400', name: "Kids' Room", deviceIp: '192.168.1.34', upnpPort: 1400]

    when:
    appScript.provisionPlayerDevice('542A1B671954', player, [:])
    Map props = appScript.addedChildProperties.last()

    then:
    probes == [['192.168.1.34', '1400']]
    props.data.hasBattery == expected

    where:
    result | expected
    false  | 'false'
    true   | 'true'
    null   | null
  }

  def "battery status needs a numeric level and the probe reads the speaker's status page"() {
    expect:
    !appScript.hasBatteryStatusData(new XmlSlurper().parseText('<ZPSupportInfo><LocalBatteryStatus/></ZPSupportInfo>'))
    !appScript.hasBatteryStatusData(new XmlSlurper().parseText('<ZPSupportInfo><LocalBatteryStatus><Data name="Level">unknown</Data></LocalBatteryStatus></ZPSupportInfo>'))
    appScript.hasBatteryStatusData(new XmlSlurper().parseText('<ZPSupportInfo><LocalBatteryStatus><Data name="Level">87</Data></LocalBatteryStatus></ZPSupportInfo>'))
    !appScript.hasBatteryStatusData(new XmlSlurper().parseText('<ZPSupportInfo></ZPSupportInfo>'))

    when:
    Map requested = [:]
    appScript.metaClass.httpGet = { Map params, Closure callback ->
      requested.putAll(params)
      callback.call([status: 200, data: new XmlSlurper().parseText(
          '<ZPSupportInfo><LocalBatteryStatus><Data name="Level">100</Data></LocalBatteryStatus></ZPSupportInfo>')])
    }

    then:
    appScript.probePlayerHasBattery('192.168.1.50', null) == true
    requested.uri == 'http://192.168.1.50:1400/status/batterystatus'
    requested.timeout == appScript.BATTERY_PROBE_TIMEOUT_SECONDS

    when:
    appScript.metaClass.httpGet = { Map params, Closure callback -> throw new IOException('unreachable') }

    then:
    appScript.probePlayerHasBattery('192.168.1.50', '1400') == null
  }

  def "a ZGT timeout and a degraded ack for one candidate fail it once"() {
    given:
    installStartupClock()
    Map session = createStartupSession('zgt-race-token', 'zgt',
        [coordinator.deviceNetworkId, follower.deviceNetworkId, extra.deviceNetworkId])
    session.ownerDni = coordinator.deviceNetworkId
    session.zgt.candidateDni = coordinator.deviceNetworkId
    session.zgt.revision = 300L
    session.zgt.candidates = [coordinator.deviceNetworkId, follower.deviceNetworkId, extra.deviceNetworkId]
    session.zgt.tried = [coordinator.deviceNetworkId]
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: 300L, deviceIp: null, lastPayloadAt: null]

    when:
    appScript.startupFailZgtCandidate('zgt-race-token', 300L, 'no ZGT payload within 20 seconds')
    appScript.startupFailZgtCandidate('zgt-race-token', 300L, 'ZGT subscription phase failed')

    then:
    session.zgt.failures == 1
    session.zgt.candidateDni == follower.deviceNetworkId
    follower.startupCalls.count { Map call -> call.phase == 'zgt' } == 1
    !extra.startupCalls.any { Map call -> call.phase == 'zgt' }
    appScript.scheduled.any { List job -> job[1] == 'startupZgtTimeout' && job[2].data.revision == session.zgt.revision }
  }

  def "a full ack and its timeout finish one player once without skipping the next"() {
    given:
    installStartupClock()
    Map session = createStartupSession('finish-token', 'player', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.playerQueue = [coordinator.deviceNetworkId, follower.deviceNetworkId]
    session.playerQueueBuilt = true
    session.playerIndex = 0
    session.currentDni = coordinator.deviceNetworkId

    when:
    appScript.startupFinishCurrentPlayer('finish-token', coordinator.deviceNetworkId, false, 'full phase acknowledgement')
    appScript.startupFinishCurrentPlayer('finish-token', coordinator.deviceNetworkId, true, 'no phase acknowledgement')

    then:
    session.playerIndex == 1
    session.registered[coordinator.deviceNetworkId].status == 'done'
    session.degradedPlayers.isEmpty()
    session.stage == 'playerLag'
    session.registered[follower.deviceNetworkId].status == 'queued'
  }

  def "volume work queued during the consolidated pass is scheduled once Open completes"() {
    given:
    installStartupClock()
    createStartupSession('handoff-token', 'opening', [])
    List<Boolean> passes = []
    appScript.metaClass.recalculateVolumeState = { Collection<String> p, Collection<String> g, Boolean all ->
      passes << all
      if(passes.size() == 1) { appScript.queueVolumeRecalculation(['RINCON_COORD'], [], false) }
    }

    when:
    appScript.startupOpenSession('handoff-token')

    then:
    !appScript.isPlayerStartupMode()
    appScript.scheduled.count { List job -> job[1] == 'recalculateVolumeStateCallback' } == 1

    when:
    appScript.recalculateVolumeStateCallback()

    then:
    passes == [true, false]
    appScript.appMemoryMap(appScript.PENDING_VOLUME_RECALC_MEMORY_KEY).isEmpty()
  }

  def "startup entry points are counted in the session's timed methods"() {
    given:
    Map clock = installStartupClock()
    appScript.metaClass.now = { -> clock.millis = (clock.millis as Long) + 1L }
    appScript.appMemory().remove(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    when:
    appScript.playerInitRequested(coordinator.deviceNetworkId, 'firstSinceLoad')
    appScript.playerStartupStatus(coordinator.deviceNetworkId)
    Map session = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    then:
    session.counters.timedByMethod.playerInitRequested.count == 1
    session.counters.timedByMethod.playerStartupStatus.count == 1
    appScript.playerStartupStatus(coordinator.deviceNetworkId) == 'queued'
  }

  def "the startup summary reports timed methods with counts and no app-time total"() {
    given:
    Map clock = installStartupClock()
    createStartupSession('timed-token', 'player', [])

    when: 'sub-millisecond runs are skipped, so each body takes time'
    appScript.timedExecution('alpha') { clock.millis += 5L; 1 }
    appScript.timedExecution('alpha') { clock.millis += 5L; 2 }
    appScript.timedExecution('beta') { clock.millis += 5L; 3 }
    appScript.startupLogSummary('timed-token')
    String summary = appScript.logs.find { String line -> line.contains('Deferred startup summary') }

    then:
    summary.contains('"timedByMethod"')
    summary.contains('"alpha":{"count":2')
    summary.contains('"beta":{"count":1')
    !summary.contains('appExecution' + 'Ms')
  }

  def "systemStart keeps a session this boot already started"() {
    given:
    installStartupClock(120L)

    when: 'the session is past Collect'
    Map session = createStartupSession('boot-zgt-token', 'zgt', [coordinator.deviceNetworkId])
    appScript.scheduled.clear()
    appScript.systemStartHandler()

    then:
    appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY).token == 'boot-zgt-token'
    session.stage == 'zgt'
    !appScript.scheduled.any { List job -> job[1] == 'startupSequencerCallback' }

    when: 'the session is still in Collect'
    session = createStartupSession('boot-collect-token', 'collect', [coordinator.deviceNetworkId])
    session.kind = 'short'
    appScript.systemStartHandler()

    then:
    appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY).token == 'boot-collect-token'
    session.kind == 'boot'
    session.forceElectionReset
    session.stage == 'settle'
    appScript.scheduled.any { List job -> job[1] == 'startupLagProbe' }

    when: 'this boot\'s session already finished'
    session = createStartupSession('boot-done-token', 'open', [coordinator.deviceNetworkId])
    session.status = 'done'
    appScript.systemStartHandler()

    then:
    appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY).token == 'boot-done-token'

    when: 'a running session is older than this boot'
    session = createStartupSession('old-boot-token', 'zgt', [coordinator.deviceNetworkId])
    session.startedAt = appScript.now() - 200000L
    appScript.systemStartHandler()
    Map replaced = (Map)appScript.appMemory().get(appScript.PLAYER_STARTUP_SESSION_MEMORY_KEY)

    then:
    replaced.token != 'old-boot-token'
    replaced.kind == 'boot'
    replaced.stage == 'settle'
  }

  def "a catalog ack and its timeout schedule Open once and Open runs one consolidated pass"() {
    given:
    installStartupClock()
    createStartupSession('open-once-token', 'catalogs', [coordinator.deviceNetworkId])
    List<Boolean> passes = []
    appScript.metaClass.recalculateVolumeState = { Collection<String> p, Collection<String> g, Boolean all -> passes << all }

    when:
    appScript.startupOpenAfterCatalogs('open-once-token', false)
    appScript.startupOpenAfterCatalogs('open-once-token', true)

    then:
    appScript.scheduled.count { List job -> job[1] == 'startupSequencerCallback' && job[2].data.action == 'open' } == 1
    !appScript.logs.any { String line -> line.contains('Opening startup after degraded catalog refresh') }

    when:
    appScript.startupSequencerCallback([token: 'open-once-token', action: 'open'])
    appScript.startupSequencerCallback([token: 'open-once-token', action: 'open'])

    then:
    passes == [true]
  }

  def "two election runs in one session elect once and keep the election"() {
    given:
    installStartupClock()
    clearZgtElection()
    follower.dataValues.hasBattery = 'true'
    Map session = createStartupSession('race-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'boot'

    when:
    appScript.startupRunElection('race-token')
    session.stage = 'elect'
    appScript.startupRunElection('race-token')

    then:
    coordinator.startupCalls == [[phase: 'zgt', token: 'race-token']]
    appScript.atomicState.readyForZgt.dni == coordinator.deviceNetworkId
    session.electionClaimed == true
  }

  def "queued check-in callbacks in Elect do not run the election; the election runs once"() {
    given:
    installStartupClock()
    clearZgtElection()
    follower.dataValues.hasBattery = 'true'
    Map session = createStartupSession('gate-token', 'elect', [coordinator.deviceNetworkId, follower.deviceNetworkId])
    session.kind = 'boot'

    when: 'six check-in callbacks that were queued during Collect run after it closed'
    (0..<6).each { Integer index -> appScript.startupSequencerCallback([token: 'gate-token', action: 'request']) }

    then:
    coordinator.startupCalls.isEmpty()
    session.stage == 'elect'

    when: 'the collectComplete callback runs twice'
    appScript.startupSequencerCallback([token: 'gate-token', action: 'collectComplete'])
    appScript.startupSequencerCallback([token: 'gate-token', action: 'collectComplete'])

    then:
    coordinator.startupCalls == [[phase: 'zgt', token: 'gate-token']]
    appScript.atomicState.readyForZgt.dni == coordinator.deviceNetworkId
  }

  def "a one-time startup step can be claimed once per session"() {
    given:
    installStartupClock()
    createStartupSession('claim-token', 'elect', [coordinator.deviceNetworkId])

    expect:
    appScript.startupClaimOnce('claim-token', 'electionClaimed')
    !appScript.startupClaimOnce('claim-token', 'electionClaimed')
    !appScript.startupClaimOnce('other-token', 'openClaimed')
    appScript.startupClaimOnce('claim-token', 'openClaimed')
  }

  def "slow execution threshold is exclusive and logs a WARN naming the method"() {
    expect:
    !appScript.isSlowExecution(1000L)
    appScript.isSlowExecution(1001L)
    !appScript.isSlowExecution(null)
    appScript.isSlowExecution(51L, 50L)

    when:
    appScript.settings = [logExecutionTimers: true]
    appScript.logs.clear()
    Boolean fast = appScript.reportSlowExecution('fastMethod', appScript.now())
    Boolean slow = appScript.reportSlowExecution('slowMethod', appScript.now() - 1500L)

    then:
    !fast
    slow
    appScript.logs.count { String line -> line.startsWith('WARN') && line.contains('slowMethod') } == 1
    !appScript.logs.any { String line -> line.contains('fastMethod') }
  }

  def "timedExecution returns the body's value and reports a slow body"() {
    when:
    appScript.settings = [logExecutionTimers: true]
    appScript.logs.clear()
    Object value = appScript.timedExecution('quick') { 42 }

    then:
    value == 42
    !appScript.logs.any { String line -> line.startsWith('WARN') }

    when:
    Object slowValue = appScript.timedExecution('sleeper') { Thread.sleep(1100); 'done' }

    then:
    slowValue == 'done'
    appScript.logs.any { String line -> line.startsWith('WARN') && line.contains('sleeper') }
  }

  def "a lock wait over the threshold is logged separately, naming the lock"() {
    when:
    appScript.settings = [logExecutionTimers: true]
    appScript.logs.clear()
    appScript.noteLockWait('zgt', appScript.now())
    appScript.noteLockWait('zgt', appScript.now() - 2000L)

    then:
    appScript.logs.count { String line -> line.startsWith('WARN') && line.contains('Slow lock wait') && line.contains('zgt') } == 1
  }

  def "slow-execution and lock-wait warnings are hidden while Log execution timers is off"() {
    given:
    appScript.settings = [logLevel: 'info', logExecutionTimers: false]
    appScript.logs.clear()

    when:
    Boolean slow = appScript.reportSlowExecution('quietMethod', appScript.now() - 5000L)
    appScript.noteLockWait('zgt', appScript.now() - 5000L)

    then:
    slow
    appScript.logs.isEmpty()
  }

  def "slow-execution warnings follow the log level"() {
    given:
    appScript.settings = [logLevel: 'error', logExecutionTimers: true]
    appScript.logs.clear()

    when:
    appScript.reportSlowExecution('quietMethod', appScript.now() - 5000L)

    then:
    appScript.logs.isEmpty()
  }

  def "diagnostic counters are logged at debug once the minute ends and then start over"() {
    given:
    appScript.resetDiagnosticCounters()
    appScript.logs.clear()
    Long t0 = 9000000000000L + appScript.now()

    when:
    appScript.countDiagnostic('setZgtPayload:A:requested=false', t0)
    appScript.countDiagnostic('setZgtPayload:A:requested=false', t0 + 10000L)
    appScript.countDiagnostic('topologyAttributeHandler', t0 + 20000L)

    then: 'nothing is logged while the window is open'
    !appScript.logs.any { String line -> line.contains('Counts for the last minute') }

    when:
    appScript.countDiagnostic('topologyAttributeHandler', t0 + 61000L)

    then:
    appScript.logs.any { String line ->
      line.startsWith('DEBUG') && line.contains('setZgtPayload:A:requested=false=2') && line.contains('topologyAttributeHandler=1')
    }

    when:
    appScript.logs.clear()
    appScript.countDiagnostic('topologyAttributeHandler', t0 + 130000L)

    then: 'the next window holds only what was counted since'
    appScript.logs.any { String line -> line.contains('topologyAttributeHandler=1') && !line.contains('setZgtPayload') }
  }

  def "setZgtPayload counts reports by source and requested flag"() {
    given:
    Map payload = [sourceDni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L, requested: true,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']], groupNamesById: ['RINCON_COORD:1': 'Downstairs']]
    appScript.resetDiagnosticCounters()
    Long base = 8000000000000L + appScript.now()
    appScript.countDiagnostic('prime', base)

    when:
    appScript.setZgtPayload(payload)
    appScript.logs.clear()
    appScript.countDiagnostic('flush', base + 70000L)

    then:
    appScript.logs.any { String line -> line.contains("setZgtPayload:${coordinator.deviceNetworkId}:requested=true=1") }
  }

  def "a follower asking for a coordinator with no cached AVT makes the coordinator resend its last full set"() {
    given:
    appScript.resetAppRuntimeMemory()

    when:
    appScript.requestCoordinatorEvents('RINCON_COORD', follower.deviceNetworkId)
    runScheduledCallbacks(['requestAvtSnapshotCallback'])

    then:
    coordinator.avtSnapshotResends == 1
  }

  def "a burst of volume recalculation requests merges into one pending job covering every input"() {
    given:
    appScript.scheduled.clear()

    when:
    appScript.queueVolumeRecalculation(['RINCON_COORD'], [], false)
    appScript.queueVolumeRecalculation(['RINCON_FOLLOW'], ['GROUP-DNI'], false)
    appScript.queueVolumeRecalculation([], [], true)

    then:
    appScript.scheduled.count { List job -> job[1] == 'recalculateVolumeStateCallback' } == 1
    appScript.scheduled.find { List job -> job[1] == 'recalculateVolumeStateCallback' }[2].overwrite == true
    Map request = appScript.appMemoryMap('pendingVolumeRecalculation').request
    request.players == ['RINCON_COORD', 'RINCON_FOLLOW'] as Set
    request.groups == ['GROUP-DNI'] as Set
    request.all == true

    when: 'the job runs once and claims everything'
    List<List> calls = []
    appScript.metaClass.recalculateVolumeState = { Collection p, Collection g, Boolean a -> calls << [p, g, a] }
    appScript.recalculateVolumeStateCallback()
    appScript.recalculateVolumeStateCallback()

    then: 'a second run finds nothing to do'
    calls.size() == 1
    calls[0][0] as Set == ['RINCON_COORD', 'RINCON_FOLLOW'] as Set
    calls[0][2] == true
    !appScript.appMemoryMap('pendingVolumeRecalculation').containsKey('request')
  }

  def "a request queued after the job ran schedules a new job, and a lost job is rescheduled once stale"() {
    given:
    appScript.queueVolumeRecalculation(['RINCON_COORD'], [], false)
    runScheduledCallbacks(['recalculateVolumeStateCallback'])
    appScript.scheduled.clear()

    when:
    appScript.queueVolumeRecalculation(['RINCON_FOLLOW'], [], false)

    then:
    appScript.scheduled.count { List job -> job[1] == 'recalculateVolumeStateCallback' } == 1

    when: 'its job is lost and ten seconds pass'
    appScript.scheduled.clear()
    appScript.appMemoryMap('pendingVolumeRecalculation').request.queuedAt = appScript.now() - 11000L
    appScript.queueVolumeRecalculation(['RINCON_EXTRA'], [], false)

    then:
    appScript.scheduled.count { List job -> job[1] == 'recalculateVolumeStateCallback' } == 1
    appScript.appMemoryMap('pendingVolumeRecalculation').request.players.containsAll(['RINCON_FOLLOW', 'RINCON_EXTRA'])
  }

  def "a membership recalculation sends group volume and mute only to players that do not hold them"() {
    given:
    groupedTopology()
    publishPreferences(false, false)
    reportGrc('RINCON_COORD', 24, 'unmuted')
    [coordinator, follower, extra].each { it.currentValues.groupVolume = 24; it.currentValues.groupMute = 'unmuted' }
    extra.currentValues.groupVolume = 10
    appScript.childEvents.clear()

    when:
    appScript.recalculateVolumeState([], [], true)

    then: 'only the member whose value differs gets an event'
    appScript.childEvents.findAll { Map e -> e.name == 'groupVolume' }*.device == [extra.deviceNetworkId]
    !appScript.childEvents.any { Map e -> e.name == 'groupMute' }
  }

  def "an unchanged group device volume is not delivered again, a changed one is"() {
    given:
    groupedTopology()
    publishPreferences(false, false)
    group.currentValues.volume = 24
    group.currentValues.groupVolume = 24
    group.currentValues.mute = 'unmuted'
    group.currentValues.groupMute = 'unmuted'
    group.events.clear()

    when:
    appScript.queueGroupDeviceState('GROUP-DNI', [volume: 24, groupVolume: 24, mute: 'unmuted', groupMute: 'unmuted'])
    appScript.drainGroupStateUpdates()

    then:
    group.emittedAttributes().isEmpty()

    when:
    appScript.queueGroupDeviceState('GROUP-DNI', [volume: 30, groupVolume: 30, mute: 'unmuted', groupMute: 'unmuted'])
    appScript.drainGroupStateUpdates()

    then:
    group.emittedAttributes().volume == 30
    group.emittedAttributes().groupVolume == 30
    !group.emittedAttributes().containsKey('mute')
  }

  def "resolving members for a recalculation builds the RINCON lookup once"() {
    when:
    Map<String, ChildDeviceWrapper> byRincon = appScript.buildPlayersByRincon()

    then:
    byRincon.keySet() == ['RINCON_COORD', 'RINCON_FOLLOW', 'RINCON_EXTRA'] as Set
    byRincon['RINCON_FOLLOW'].is(follower)
  }

  def "a release for a non-owner's stray payload carries the current election revision"() {
    given:
    Long electedAt = appScript.now()
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: electedAt, deviceIp: null, lastPayloadAt: electedAt]

    when:
    appScript.setZgtPayload([sourceDni: follower.deviceNetworkId, epoch: 1L, sequence: 1L,
      followersByCoordinator: ['RINCON_FOLLOW': []], groupNamesById: ['RINCON_FOLLOW:1': 'Intruder']])
    runScheduledCallbacks(['deliverZgtRelease'])

    then:
    follower.zgtReleaseRevisions == [electedAt]
  }

  def "a topology report cannot be accepted across an election change: the owner check and the election share one lock"() {
    given:
    Object zgtLock = appScript.appLock('zgt')
    Boolean electionFinished = false
    Boolean unchangedWhileLocked = false
    Thread election
    appScript.atomicState.readyForZgt = [dni: coordinator.deviceNetworkId, electedAt: appScript.now() - 400000L, deviceIp: null, lastPayloadAt: null]

    when: 'the zgt lock is held, as it is while a report that passed the owner check writes topology'
    synchronized(zgtLock) {
      election = Thread.start {
        appScript.electZgt(follower.deviceNetworkId)
        electionFinished = true
      }
      Thread.sleep(300)
      unchangedWhileLocked = !electionFinished && appScript.atomicState.readyForZgt.dni == coordinator.deviceNetworkId
    }
    election.join(5000)

    then: 'the election waited for the lock and applied only after it was released'
    unchangedWhileLocked
    electionFinished
    appScript.atomicState.readyForZgt.dni == follower.deviceNetworkId
  }

  def "membership readers derive from the accepted ZGT payload, so a leftover state copy cannot make them stale"() {
    given: 'the retired state copy still holds an older roster on a running hub'
    appScript.state.zgtEventsByGroupId = ['RINCON_COORD:1': [[name: 'groupCoordinatorId', value: 'RINCON_COORD'],
      [name: 'groupPlayerIds', value: 'RINCON_COORD,RINCON_FOLLOW,RINCON_EXTRA']]]

    when: 'the speakers ungroup'
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_COORD': [], 'RINCON_EXTRA': []],
      groupNamesById: ['RINCON_COORD:1': 'Living Room', 'RINCON_EXTRA:2': 'Office']])
    Map<String, String> coordinators = appScript.buildPlayerCoordinatorMap(appScript.getStoredZgtEventsMap())

    then:
    coordinators['RINCON_EXTRA'] == 'RINCON_EXTRA'
    coordinators['RINCON_COORD'] == 'RINCON_COORD'
    appScript.scheduled.any { List job -> job[1] == 'recalculateVolumeStateCallback' }
  }

  def "orphan pruning removes the retired topology copy"() {
    given:
    appScript.state.zgtEventsByGroupId = ['G': []]
    appScript.state.groupMembershipApplyGenerations = ['RINCON_COORD': 3L]

    when:
    Map result = appScript.pruneOrphanedAppPersistence()

    then:
    result.stateRemoved.containsAll(['zgtEventsByGroupId', 'groupMembershipApplyGenerations'])
  }


  def "ZGT without a source player is dropped"() {
    when:
    appScript.setZgtPayload([followersByCoordinator: ['RINCON_COORD': []], groupNamesById: ['RINCON_COORD:1': 'X']])

    then:
    appScript.atomicState.zgtPayload == null
  }

  def "a later ZGT snapshot resets every player omitted from its groups"() {
    given:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, 
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']],
      groupNamesById: ['RINCON_COORD:old': 'Old Group']
    ])
    appScript.publishZgtPlayerAttributes()
    coordinator.events.clear()
    follower.events.clear()
    extra.events.clear()

    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, 
      followersByCoordinator: ['RINCON_EXTRA': []],
      groupNamesById: ['RINCON_EXTRA:new': 'Office']
    ])
    appScript.publishZgtPlayerAttributes()

    then:
    coordinator.currentValues.groupCoordinatorId == 'RINCON_COORD'
    coordinator.currentValues.groupId == ''
    coordinator.currentValues.isGrouped == 'off'
    follower.currentValues.groupCoordinatorId == 'RINCON_FOLLOW'
    follower.currentValues.groupId == ''
    follower.currentValues.isGrouped == 'off'
    extra.currentValues.groupId == 'RINCON_EXTRA:new'
    group.currentValues.currentlyJoinedPlayers == ''
    group.currentValues.switch == 'off'
  }

  def "ZGT publication names each player's group from its own group in the report"() {
    given:
    coordinator.updateDataValue('name', 'Living Room')
    follower.updateDataValue('name', 'Kitchen')
    extra.updateDataValue('name', 'Office')
    follower.currentValues.groupName = 'Kids Room'

    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_COORD': ['RINCON_EXTRA'], 'RINCON_FOLLOW': []],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs', 'RINCON_FOLLOW:2': 'Kitchen']])
    appScript.publishZgtPlayerAttributes()

    then:
    coordinator.currentValues.groupName == 'Downstairs'
    extra.currentValues.groupName == 'Downstairs'
    follower.currentValues.groupName == 'Kitchen'
  }

  def "a coordinator whose group ID names another player is still placed in its group"() {
    given: 'Sonos kept the group ID after the coordinator changed, so it starts with the other player\'s RINCON'
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId,
      followersByCoordinator: ['RINCON_FOLLOW': [], 'RINCON_COORD': ['RINCON_EXTRA']],
      groupNamesById: ['RINCON_COORD:43': 'Kids Room', 'RINCON_COORD:45': 'Living Room'],
      groupIdsByCoordinator: ['RINCON_FOLLOW': 'RINCON_COORD:43', 'RINCON_COORD': 'RINCON_COORD:45']])

    when:
    appScript.publishZgtPlayerAttributes()
    Map<String, String> coordinators = appScript.buildPlayerCoordinatorMap(appScript.getStoredZgtEventsMap())

    then:
    follower.currentValues.groupId == 'RINCON_COORD:43'
    follower.currentValues.groupName == 'Kids Room'
    follower.currentValues.isGroupCoordinator == 'on'
    coordinator.currentValues.groupId == 'RINCON_COORD:45'
    extra.currentValues.groupCoordinatorId == 'RINCON_COORD'
    coordinators['RINCON_FOLLOW'] == 'RINCON_FOLLOW'
    coordinators['RINCON_EXTRA'] == 'RINCON_COORD'
  }

  def "ZGT group switch requires the configured coordinator and exact follower roster"() {
    given:
    coordinator.updateDataValue('name', 'Living Room')
    follower.updateDataValue('name', 'Kitchen')
    extra.updateDataValue('name', 'Office')

    when: 'the configured coordinator and all configured followers match exactly'
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, 
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']],
      groupNamesById: ['RINCON_COORD:exact': 'Exact']
    ])
    appScript.publishZgtPlayerAttributes()

    then:
    group.currentValues.switch == 'on'
    group.currentValues.currentlyJoinedPlayers == 'Living Room, Kitchen'

    when: 'a configured follower is listed by Sonos but has not joined'
    group.events.clear()
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, 
      followersByCoordinator: ['RINCON_COORD': [], 'RINCON_FOLLOW': []],
      groupNamesById: ['RINCON_COORD:missing': 'Missing']
    ])
    appScript.publishZgtPlayerAttributes()

    then:
    group.currentValues.switch == 'off'
    group.currentValues.currentlyJoinedPlayers == 'Living Room'

    when: 'a configured follower is not listed by Sonos at all (powered off)'
    group.events.clear()
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, 
      followersByCoordinator: ['RINCON_COORD': []],
      groupNamesById: ['RINCON_COORD:absent': 'Absent']
    ])
    appScript.publishZgtPlayerAttributes()

    then: 'the group is as configured as it can be, so the switch is on'
    group.currentValues.switch == 'on'
    group.currentValues.currentlyJoinedPlayers == 'Living Room'

    when: 'an unconfigured extra follower is present'
    group.events.clear()
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, 
      followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW', 'RINCON_EXTRA']],
      groupNamesById: ['RINCON_COORD:extra': 'Extra']
    ])
    appScript.publishZgtPlayerAttributes()

    then:
    group.currentValues.switch == 'off'
    group.currentValues.currentlyJoinedPlayers == 'Living Room, Office, Kitchen'

    when: 'the configured coordinator is only a follower under a different active coordinator'
    group.events.clear()
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, 
      followersByCoordinator: ['RINCON_FOLLOW': ['RINCON_COORD']],
      groupNamesById: ['RINCON_FOLLOW:leader-changed': 'Leader Changed']
    ])
    appScript.publishZgtPlayerAttributes()

    then:
    group.currentValues.switch == 'off'
    group.currentValues.currentlyJoinedPlayers == 'Kitchen, Living Room'
  }

  def "every group child receives both ZGT states even when its coordinator is missing"() {
    given:
    SonosAppGroupDouble unconfigured = new SonosAppGroupDouble(
      deviceNetworkId: 'APP-ID-SonosGroupDevice-Unconfigured', displayName: 'Unconfigured', label: 'Unconfigured')
    appScript.children << unconfigured
    appScript.app.children = appScript.children

    when:
    appScript.setZgtPayload([sourceDni: coordinator.deviceNetworkId, followersByCoordinator: ['RINCON_COORD': []],
      groupNamesById: ['RINCON_COORD:solo': 'Solo']])
    appScript.publishZgtPlayerAttributes()

    then:
    unconfigured.emittedAttributes().containsKey('currentlyJoinedPlayers')
    unconfigured.emittedAttributes().currentlyJoinedPlayers == ''
    unconfigured.emittedAttributes().switch == 'off'
  }

  def "ZGT, GRC and AVT are not accepted by the parent UPnP notification queue"() {
    given:
    reportZgt(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW'])
    runScheduledCallbacks()
    appScript.scheduled.clear()
    appScript.putPlayerUpnpEvents([service: 'ZGT', sourceDni: coordinator.deviceNetworkId, eventsByGroupId: [
      'GROUP-X': [[name: 'groupCoordinatorId', value: 'RINCON_FOLLOW'], [name: 'groupPlayerIds', value: 'RINCON_FOLLOW']]]])
    assert appScript.scheduled.isEmpty()
    assert appScript.buildPlayerCoordinatorMap(appScript.getStoredZgtEventsMap())['RINCON_FOLLOW'] == 'RINCON_COORD'
    coordinator.events.clear()
    follower.events.clear()
    group.events.clear()

    when:
    appScript.putPlayerUpnpEvents([service: 'GRC', rincon: 'RINCON_COORD', events: [
      [name: 'groupVolume', value: 0], [name: 'groupMute', value: 'unmuted']
    ]])
    appScript.putPlayerUpnpEvents([service: 'AVT', rincon: 'RINCON_COORD', events: [[name: 'status', value: 'playing']]])

    then: 'only ZGT is accepted by the debounced notification queue'
    coordinator.events.isEmpty()
    follower.events.isEmpty()
    !appScript.state.containsKey('pendingUpnpNotifications') || appScript.state.pendingUpnpNotifications.isEmpty()

    when:
    runScheduledCallbacks()

    then:
    !group.events.any { Map event -> event.name in ['volume', 'mute', 'groupVolume', 'groupMute'] }
    !coordinator.events.any { Map event -> event.name in ['groupVolume', 'groupMute'] }
  }

  void seedAvtRegistry() {
    appScript.state.groupDeviceCoordinatorsByDni = ['GROUP-DNI': 'RINCON_COORD']
    appScript.atomicState.zgtPayload = [followersByCoordinator: ['RINCON_COORD': ['RINCON_FOLLOW']],
      groupNamesById: ['RINCON_COORD:1': 'Downstairs']]
    // The AVT path must never obtain a child device handle (handles deadlock the app gate).
    appScript.metaClass.getChildDevice = { Object dni -> throw new IllegalStateException("child handle requested for ${dni}") }
  }

  List<Map> childEventsFor(String dni) {
    appScript.childEvents.findAll { Map event -> event.device == dni }
  }

  def "putAvtEvents stores by DNI, schedules a 1 ms callback, and touches no device"() {
    given:
    seedAvtRegistry()

    when:
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'currentTrackName', value: 'Track A'], [name: 'status', value: 'playing']], 1L, 1L)
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'currentTrackName', value: 'Track B']], 1L, 2L)

    then:
    appScript.appMemoryMap('avtEventsByDni')['DNI-RINCON_COORD'] == [
      [name: 'currentTrackName', value: 'Track B'], [name: 'status', value: 'playing']]
    appScript.scheduled.findAll { List job -> job[1] == 'applyAvtCallback' }.size() == 2
    appScript.scheduled.every { List job -> job[1] != 'applyAvtCallback' || job[0] == 1 }
    appScript.childEvents.isEmpty()
    coordinator.events.isEmpty()
  }

  def "the AVT callback applies the delta to the coordinator, every follower, and group devices by DNI"() {
    given:
    seedAvtRegistry()
    group.currentValues.switch = 'on'
    appScript.playerPreferencesUpdated([deviceDni: 'DNI-RINCON_COORD', preferences: [disableAlbumArtEvents: false]])

    when:
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'currentTrackName', value: 'Track A'],
      [name: 'albumArtURI', value: 'http://192.0.2.10:1400/getaa?s=1&u=x']], 1L, 1L)
    appScript.applyAvtCallback(appScript.scheduled.find { List job -> job[1] == 'applyAvtCallback' }[2].data)

    then:
    ['DNI-RINCON_COORD', 'DNI-RINCON_FOLLOW', 'GROUP-DNI'].every { String dni ->
      childEventsFor(dni).any { Map event -> event.name == 'currentTrackName' && event.value == 'Track A' } }
    childEventsFor('DNI-RINCON_EXTRA').isEmpty()
    childEventsFor('DNI-RINCON_COORD').find { Map event -> event.name == 'albumArtLarge' }.value.endsWith('&x=600&y=600')
    childEventsFor('DNI-RINCON_FOLLOW').find { Map event -> event.name == 'albumArtLarge' }.value == 'Disabled in Preferences'
  }

  def "requestCoordinatorEvents replays the cached coordinator events only to the requesting follower"() {
    given:
    seedAvtRegistry()
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'currentTrackName', value: 'Latest leader track']], 1L, 1L)
    appScript.scheduled.clear()
    appScript.childEvents.clear()

    when:
    appScript.requestCoordinatorEvents('RINCON_COORD', 'DNI-RINCON_EXTRA')

    then:
    appScript.scheduled.size() == 1
    appScript.scheduled[0][0] == 1
    appScript.childEvents.isEmpty()

    when:
    appScript.applyAvtCallback(appScript.scheduled[0][2].data)

    then:
    childEventsFor('DNI-RINCON_EXTRA').find { Map event -> event.name == 'currentTrackName' }.value == 'Latest leader track'
    childEventsFor('DNI-RINCON_COORD').isEmpty()
    childEventsFor('DNI-RINCON_FOLLOW').isEmpty()
    childEventsFor('GROUP-DNI').isEmpty()
  }

  def "requestCoordinatorEvents ignores unknown coordinators and coordinators with no cached events"() {
    given:
    seedAvtRegistry()

    when:
    appScript.requestCoordinatorEvents('RINCON_UNKNOWN', 'DNI-RINCON_FOLLOW')

    then:
    appScript.scheduled.isEmpty()

    when: 'a known coordinator has no cache, the player is asked for its last full set instead of replaying'
    appScript.requestCoordinatorEvents('RINCON_COORD', 'DNI-RINCON_FOLLOW')

    then:
    appScript.scheduled*.getAt(1) == ['requestAvtSnapshotCallback']
  }

  def "ZGT topology changes never replay AVT and the AVT cache is cleared at hub start"() {
    given:
    seedAvtRegistry()
    appScript.putAvtEvents('DNI-RINCON_COORD', [[name: 'currentTrackName', value: 'Track A']], 1L, 1L)
    appScript.scheduled.clear()
    appScript.childEvents.clear()

    when:
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    runScheduledCallbacks()
    reportZgt(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW'])
    runScheduledCallbacks()

    then:
    !follower.events.any { Map event -> event.name == 'currentTrackName' }
    !appScript.scheduled.any { List job -> job[1] in ['applyAvtCallback', 'applyCachedAvtForPromotedCoordinators', 'replayZgtFollowerAvt'] }

    when:
    appScript.systemStartHandler()

    then:
    !appScript.state.containsKey('avtEventsByDni')
  }

  def "group device registry follows each group device's configured coordinator"() {
    when:
    appScript.refreshGroupDeviceCoordinators()

    then:
    appScript.state.groupDeviceCoordinatorsByDni == ['GROUP-DNI': 'RINCON_COORD']
  }

  def "ZGT coordinator changes do not alter player AVT subscriptions"() {
    given:
    reportZgt(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW'])
    runScheduledCallbacks()

    when:
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    runScheduledCallbacks()

    then:
    !appScript.scheduled.any { List job -> job[1] == 'drainPlayerAvtSubscriptionUpdates' }
  }

  def "AVT play-mode changes are mirrored to the player's control switches and never to the group device"() {
    given:
    seedAvtRegistry()
    coordinator.controlSyncs.clear()

    when:
    appScript.applyAvtEvents('DNI-RINCON_COORD', [[name: 'currentShuffleMode', value: 'on'],
      [name: 'currentRepeatAllMode', value: 'off'], [name: 'trackName', value: 'Song']])

    then: 'only the play-mode attributes are synced, in one call'
    coordinator.controlSyncs == [[currentShuffleMode: 'on', currentRepeatAllMode: 'off']]

    when: 'a batch with no play-mode attribute'
    coordinator.controlSyncs.clear()
    appScript.applyAvtEvents('DNI-RINCON_COORD', [[name: 'trackName', value: 'Other']])

    then:
    coordinator.controlSyncs.isEmpty()
  }

  def "play-mode switch syncs always carry the newest recorded values"() {
    given:
    seedAvtRegistry()
    coordinator.controlSyncs.clear()

    when:
    appScript.applyAvtEvents('DNI-RINCON_COORD', [[name: 'currentShuffleMode', value: 'on']])
    appScript.applyAvtEvents('DNI-RINCON_COORD', [[name: 'currentShuffleMode', value: 'off']])

    then:
    coordinator.controlSyncs.last().currentShuffleMode == 'off'
    coordinator.controlSyncs.every { Map sync -> sync.currentShuffleMode in ['on', 'off'] }
  }

  def "AVT artwork is rendered and group preference controls only group size attributes"() {
    given:
    seedAvtRegistry()
    group.currentValues.switch = 'on'
    appScript.playerPreferencesUpdated([deviceDni: 'DNI-RINCON_COORD', preferences: [disableAlbumArtEvents: false]])
    appScript.groupPreferencesUpdated([deviceDni: 'GROUP-DNI', preferences: [disableAlbumArtEvents: true]])
    List<Map> events = [
      [name: 'albumArtURI', value: 'http://192.0.2.10:1400/getaa?s=1&u=x-sonos-http%3asong%253a123.mp4%3fsid%3d204%26flags%3d8232%26sn%3d9'],
      [name: 'nextTrackAlbumArtURI', value: 'http://192.0.2.10:1400/getaa?s=1&u=x-sonos-http%3asong%253a456.mp4%3fsid%3d204%26flags%3d73768%26sn%3d9'],
      [name: 'nextTrackName', value: 'Man in the Box']
    ]
    Closure attrs = { String dni -> childEventsFor(dni).collectEntries { Map event -> [(event.name): event.value] } }

    when:
    appScript.applyAvtEvents('DNI-RINCON_COORD', events)

    then:
    attrs('DNI-RINCON_COORD').albumArtURI.contains('<img')
    attrs('DNI-RINCON_COORD').albumArtURI.contains('http://192.0.2.10:1400/getaa?')
    attrs('DNI-RINCON_COORD').albumArtSmall.endsWith('&x=60&y=60')
    attrs('DNI-RINCON_COORD').albumArtLarge.endsWith('&x=600&y=600')
    attrs('GROUP-DNI').albumArtURI == attrs('DNI-RINCON_COORD').albumArtURI
    attrs('GROUP-DNI').albumArtSmall == 'Disabled in Preferences'
    attrs('GROUP-DNI').albumArtMedium == 'Disabled in Preferences'
    attrs('GROUP-DNI').albumArtLarge == 'Disabled in Preferences'
    attrs('GROUP-DNI').nextTrackAlbumArtURI.contains('<img')
    attrs('GROUP-DNI').nextTrackName == 'Man in the Box'
  }


  // ---------------------------------------------------------------------------
  // Group active-state guard (onlyUpdateWhenActive / resetAttributesWhenInactive)
  // ---------------------------------------------------------------------------

  def "group preference snapshot keeps the active-group guard settings with documented defaults"() {
    when:
    appScript.groupPreferencesUpdated([deviceDni: 'GROUP-DNI', preferences: [:]])
    Map defaults = appScript.getGroupPreferenceSnapshot(group)
    appScript.groupPreferencesUpdated([deviceDni: 'GROUP-DNI',
      preferences: [onlyUpdateWhenActive: 'false', resetAttributesWhenInactive: false]])
    Map saved = appScript.getGroupPreferenceSnapshot(group)

    then:
    defaults.onlyUpdateWhenActive == true
    defaults.resetAttributesWhenInactive == true
    saved.onlyUpdateWhenActive == false
    saved.resetAttributesWhenInactive == false
  }

  def "inactive group drops playback attributes but still publishes membership and volume"() {
    given:
    group.currentValues.switch = 'off'

    when:
    appScript.queueGroupDeviceState('GROUP-DNI', [currentTrackName: 'Hidden', status: 'playing',
      currentlyJoinedPlayers: 'Kitchen', groupVolume: 22, groupMute: 'unmuted'])
    appScript.drainGroupStateUpdates()
    Map attributes = group.emittedAttributes()

    then:
    !attributes.containsKey('currentTrackName')
    !attributes.containsKey('status')
    attributes.currentlyJoinedPlayers == 'Kitchen'
    attributes.groupVolume == 22
    attributes.groupMute == 'unmuted'
  }

  def "playback attributes pass through while the group is active or the guard is off"() {
    given:
    group.currentValues.switch = active
    appScript.groupPreferencesUpdated([deviceDni: 'GROUP-DNI', preferences: [onlyUpdateWhenActive: guarded]])

    when:
    appScript.queueGroupDeviceState('GROUP-DNI', [currentTrackName: 'Shown'])
    appScript.drainGroupStateUpdates()

    then:
    group.emittedAttributes().currentTrackName == 'Shown'

    where:
    active | guarded
    'on'   | true
    'off'  | false
  }

  def "group becoming inactive resets playback attributes unless reset is disabled"() {
    given:
    group.currentValues.switch = 'on'
    appScript.groupPreferencesUpdated([deviceDni: 'GROUP-DNI',
      preferences: [resetAttributesWhenInactive: reset]])
    group.events.clear()

    when:
    appScript.queueGroupDeviceState('GROUP-DNI', [switch: 'off', currentlyJoinedPlayers: 'Kitchen'])
    appScript.drainGroupStateUpdates()
    Map attributes = group.emittedAttributes()

    then:
    attributes.switch == 'off'
    attributes.currentTrackName == expectedTrack
    attributes.status == expectedStatus

    where:
    reset | expectedTrack | expectedStatus
    true  | 'n/a'         | 'inactive'
    false | null          | null
  }

  def "group becoming active republishes the coordinator playback state directly, not through the group drain"() {
    given:
    group.currentValues.switch = 'off'
    coordinator.currentValues.status = 'playing'
    coordinator.currentValues.currentTrackName = 'Only the Good Die Young'
    appScript.groupPreferencesUpdated([deviceDni: 'GROUP-DNI', preferences: [:]])

    when:
    appScript.queueGroupDeviceState('GROUP-DNI', [switch: 'on'])
    appScript.drainGroupStateUpdates()
    group.currentValues.switch = 'on'
    group.events.clear()
    appScript.scheduled.removeAll { List job -> job[1] == 'drainGroupStateUpdates' }
    runScheduledCallbacks(['republishGroupPlaybackCallback'])

    then:
    group.emittedAttributes().currentTrackName == 'Only the Good Die Young'
    group.emittedAttributes().status == 'playing'
    !appScript.scheduled.any { List job -> job[1] == 'drainGroupStateUpdates' }
  }

  def "turning the active-group guard off fills in playback attributes from the coordinator"() {
    given:
    group.currentValues.switch = 'off'
    coordinator.currentValues.currentTrackName = 'Only the Good Die Young'
    appScript.groupPreferencesUpdated([deviceDni: 'GROUP-DNI', preferences: [onlyUpdateWhenActive: true]])
    runScheduledCallbacks(['applyGroupGuardChangeCallback'])
    group.events.clear()

    when:
    appScript.groupPreferencesUpdated([deviceDni: 'GROUP-DNI', preferences: [onlyUpdateWhenActive: false]])
    runScheduledCallbacks(['applyGroupGuardChangeCallback'])
    appScript.drainGroupStateUpdates()

    then:
    group.emittedAttributes().currentTrackName == 'Only the Good Die Young'
  }

  def "inactive group AVT fanout does not format playback events"() {
    given:
    seedAvtRegistry()
    group.currentValues.switch = 'off'
    int formatted = 0
    appScript.metaClass.formatUpnpEventsForDni = { List<Map> events, String source, String dni, Boolean groupDevice ->
      formatted += events.size(); []
    }

    when:
    appScript.sendAvtEventsToDni('GROUP-DNI', [[name: 'albumArtURI', value: 'http://x/a'],
      [name: 'currentTrackName', value: 'Hidden']], true)

    then:
    formatted == 0
  }

  def "AVT fanout skips an inactive group's playback attributes"() {
    given:
    seedAvtRegistry()
    group.currentValues.switch = 'off'

    when:
    appScript.sendAvtEventsToDni('GROUP-DNI', [[name: 'currentTrackName', value: 'Hidden']], true)

    then:
    childEventsFor('GROUP-DNI').findAll { Map event -> event.name == 'currentTrackName' }.isEmpty()
  }

  def "a stop that arrives before the Sonos clip id is held and sent when the id arrives"() {
    given:
    appScript.saveAppMemoryMap('audioClipQueuesByPlayer', ['RINCON_COORD': [active: [
      name: 'clip-1', correlationId: 'corr-1', priority: 'REGULAR', phase: 'POST_PENDING', posting: true]]])
    List<List> cancels = []
    coordinator.metaClass.cancelAudioClip = { String id, String correlation -> cancels << [id, correlation] }

    when:
    appScript.stopPlayerAudioClipCallback([playerDni: coordinator.deviceNetworkId, highPriority: false])

    then:
    cancels.isEmpty()
    appScript.appMemoryMap('audioClipQueuesByPlayer')['RINCON_COORD'].active.stopRequested == true

    when:
    appScript.audioClipStatusCallback([dni: coordinator.deviceNetworkId, epoch: 1L, sequence: 1L,
      status: [name: 'clip-1', id: 'sonos-clip-9', status: 'ACTIVE']])
    runScheduledCallbacks(['stopPlayerAudioClipCallback'])

    then:
    cancels == [['sonos-clip-9', 'corr-1']]
  }

  def "a resumed clip does not keep its previous Sonos id or held stop"() {
    given:
    appScript.saveAppMemoryMap('audioClipQueuesByPlayer', ['RINCON_COORD': [
      active: [name: 'high-1', priority: 'HIGH', sonosId: 'high-id'],
      suspended: [name: 'regular-1', sonosId: 'old-id', stopRequested: true, priority: 'REGULAR', correlationId: 'c'],
      regular: [], high: []]])

    when:
    appScript.completePlayerAudioClip('RINCON_COORD',
      [name: 'high-1', priority: 'HIGH'], 'DONE')
    Map resumed = appScript.appMemoryMap('audioClipQueuesByPlayer')['RINCON_COORD'].regular[0]

    then:
    !resumed.containsKey('sonosId')
    !resumed.containsKey('stopRequested')
    !resumed.containsKey('name')
  }

  def "stop announcement cancels only an active clip of the matching priority"() {
    given:
    appScript.saveAppMemoryMap('audioClipQueuesByPlayer', ['RINCON_COORD': [active: [
      name: 'clip-1', sonosId: 'sonos-clip-9', correlationId: 'corr-1', priority: priority]]])
    List<List> cancels = []
    coordinator.metaClass.cancelAudioClip = { String id, String correlation -> cancels << [id, correlation] }

    when:
    appScript.playerAppRequest([version: 1, channel: 'playerAppRequest', action: 'stopAudioClip',
      sourceDni: coordinator.deviceNetworkId, requestId: 'req-1', args: [highPriority: highPriority]])
    runScheduledCallbacks(['stopPlayerAudioClipCallback'])

    then:
    cancels == expected

    where:
    priority | highPriority | expected
    'HIGH'   | true         | [['sonos-clip-9', 'corr-1']]
    'HIGH'   | false        | []
    'REGULAR' | false       | [['sonos-clip-9', 'corr-1']]
    'REGULAR' | true        | []
  }

  def "reportZgtSubscriptionLost evicts the ZGT owner and schedules re-election"() {
    given:
    installStartupClock()
    appScript.startupWriteZgtElection(coordinator.deviceNetworkId)
    appScript.scheduled.clear()

    when:
    Boolean ok = appScript.playerAppRequest([
      version: 1, channel: 'playerAppRequest', action: 'reportZgtSubscriptionLost',
      sourceDni: coordinator.deviceNetworkId, requestId: 'zgt-lost-1'
    ])

    then:
    ok
    appScript.atomicState[appScript.READY_FOR_ZGT_STATE_KEY] == null
    appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' && job[2].data.excludeDni == coordinator.deviceNetworkId }
  }

  def "disabled check evicts a ZGT owner that no longer holds a live ZGT subscription"() {
    given:
    installStartupClock()
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    coordinator.startupOwnsZgtValue = false
    appScript.scheduled.clear()
    appScript.asyncCalls.clear()

    when:
    appScript.checkPlayerDisabledChanges()

    then:
    appScript.atomicState[appScript.READY_FOR_ZGT_STATE_KEY] == null
    appScript.asyncCalls.isEmpty()
    appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' && job[2].data.excludeDni == coordinator.deviceNetworkId }
  }

  def "disabled check heals topology drift from GetZoneGroupState and evicts a silent ZGT owner"() {
    given:
    Map clock = installStartupClock()
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    appScript.scheduled.clear()
    appScript.asyncCalls.clear()
    String soapBody = '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetZoneGroupStateResponse xmlns:u="urn:schemas-upnp-org:service:ZoneGroupTopology:1"><ZoneGroupState>' +
      '&lt;ZoneGroups&gt;' +
      '&lt;ZoneGroup Coordinator="RINCON_COORD" ID="RINCON_COORD:2"&gt;' +
      '&lt;ZoneGroupMember UUID="RINCON_COORD" ZoneName="Living Room" Location="http://192.0.2.10:1400/xml/device_description.xml"/&gt;' +
      '&lt;ZoneGroupMember UUID="RINCON_SUB_INVISIBLE" ZoneName="Living Room (Sub)" Invisible="1" Location="http://192.0.2.99:1400/xml/device_description.xml"/&gt;' +
      '&lt;ZoneGroupMember UUID="RINCON_FOLLOW" ZoneName="Kitchen" Location="http://192.0.2.11:1400/xml/device_description.xml"/&gt;' +
      '&lt;/ZoneGroup&gt;' +
      '&lt;/ZoneGroups&gt;' +
      '</ZoneGroupState></u:GetZoneGroupStateResponse></s:Body></s:Envelope>'

    when: 'the probe interval has not yet elapsed'
    appScript.checkPlayerDisabledChanges()

    then: 'no unnecessary GetZoneGroupState poll runs'
    appScript.asyncCalls.isEmpty()

    when: 'the probe interval elapses and GetZoneGroupState returns changed membership plus a bonded invisible sub'
    clock.millis = (clock.millis as Long) + 250_000L
    appScript.checkPlayerDisabledChanges()

    then: 'one health probe is posted to the ZGT owner'
    appScript.asyncCalls.size() == 1
    appScript.asyncCalls[0].cb == 'zgtHealthProbeCallback'

    when:
    Map probeData = appScript.asyncCalls[0].data as Map
    appScript.zgtHealthProbeCallback(new hubitat.scheduling.AsyncResponse(status: 200, data: soapBody), probeData)
    runScheduledCallbacks(['publishZgtPlayerAttributes'])

    then: 'Hubitat topology heals immediately without counting invisible bonded members, and silent-owner confirmation is scheduled'
    follower.currentValue('isGrouped') == 'on'
    follower.currentValue('groupCoordinatorId') == 'RINCON_COORD'
    appScript.atomicState[appScript.ZGT_PAYLOAD_STATE_KEY].followersByCoordinator['RINCON_COORD'] == ['RINCON_FOLLOW']
    appScript.scheduled.any { List job -> job[1] == 'confirmSilentZgtOwner' }

    when: 'confirmSilentZgtOwner runs without any NOTIFY advancing lastPayloadAt'
    Map confirmData = appScript.scheduled.find { List job -> job[1] == 'confirmSilentZgtOwner' }[2].data as Map
    appScript.scheduled.removeAll { List job -> job[1] == 'confirmSilentZgtOwner' }
    appScript.confirmSilentZgtOwner(confirmData)

    then: 'the silent owner is evicted and re-election is scheduled'
    appScript.atomicState[appScript.READY_FOR_ZGT_STATE_KEY] == null
    appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' && job[2].data.excludeDni == coordinator.deviceNetworkId }
  }

  def "confirmSilentZgtOwner spares an owner whose ZGT delivery arrived right after the probe"() {
    given:
    Map clock = installStartupClock()
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    Long probeStartedAt = (clock.millis as Long) + 10_000L
    Long revision = appScript.zgtElectionRevision(appScript.normalizeZgtElection(appScript.atomicState[appScript.READY_FOR_ZGT_STATE_KEY], probeStartedAt))
    clock.millis = probeStartedAt + 50L
    appScript.recordZgtPayloadDelivery(coordinator.deviceNetworkId)
    appScript.scheduled.clear()

    when:
    appScript.confirmSilentZgtOwner([ownerDni: coordinator.deviceNetworkId, electionRevision: revision, probeStartedAt: probeStartedAt])

    then:
    appScript.atomicState[appScript.READY_FOR_ZGT_STATE_KEY]?.dni == coordinator.deviceNetworkId
    !appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' }
  }

  def "disabled check evicts an unreachable ZGT owner and queries an alternate enabled player"() {
    given:
    Map clock = installStartupClock()
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    clock.millis = (clock.millis as Long) + 250_000L
    appScript.asyncCalls.clear()
    appScript.scheduled.clear()

    when:
    appScript.checkPlayerDisabledChanges()
    Map probeData = appScript.asyncCalls[0].data as Map
    appScript.asyncCalls.clear()
    appScript.zgtHealthProbeCallback(new hubitat.scheduling.AsyncResponse(status: 500, errorMessage: 'No route to host'), probeData)

    then: 'the unreachable owner is evicted and a fallback probe queries another enabled speaker'
    appScript.atomicState[appScript.READY_FOR_ZGT_STATE_KEY] == null
    appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' && job[2].data.excludeDni == coordinator.deviceNetworkId }
    appScript.asyncCalls.size() == 1
    appScript.asyncCalls[0].cb == 'zgtHealthProbeCallback'
    appScript.asyncCalls[0].data.fallbackAttempt == true
    appScript.asyncCalls[0].data.probedDni != coordinator.deviceNetworkId
  }

  def "disabled check starts ZGT re-election when no owner is stored despite enabled players"() {
    given:
    installStartupClock()
    clearZgtElection()
    List<String> reevaluated = []
    [coordinator, follower, extra].each { SonosAppPlayerDouble player ->
      String dni = player.deviceNetworkId
      player.metaClass.reevaluateZgtElection = { -> reevaluated << dni }
    }

    when:
    appScript.checkPlayerDisabledChanges()

    then:
    reevaluated.contains(coordinator.deviceNetworkId)
  }

  // ---------------------------------------------------------------------------
  // SA-12 / SA-13 / SA-16: Requested ZGT freshness & stale AVT replay protection
  // ---------------------------------------------------------------------------

  def "stale requested ZGT payload older than a newer live delivery is dropped without reverting topology or evicting owner"() {
    given:
    Map clock = installStartupClock()
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    runScheduledCallbacks(['publishZgtPlayerAttributes'])
    Long staleDispatchedAt = clock.millis as Long

    when: 'live grouping occurs and the ZGT owner delivers the updated topology'
    clock.millis = staleDispatchedAt + 2_000L
    reportZgt(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW'])
    runScheduledCallbacks(['publishZgtPlayerAttributes'])
    appScript.scheduled.clear()

    and: 'the pre-grouping GetZoneGroupState response finally lands with its earlier dispatch timestamp'
    clock.millis = staleDispatchedAt + 4_000L
    appScript.setZgtPayload([
      sourceDni: extra.deviceNetworkId,
      requested: true,
      requestedAt: staleDispatchedAt,
      followersByCoordinator: ['RINCON_COORD': [], 'RINCON_FOLLOW': []],
      groupNamesById: ['RINCON_COORD:1': 'Living Room', 'RINCON_FOLLOW:1': 'Kitchen']
    ])

    then: 'the stale requested topology is ignored and the healthy ZGT owner is not evicted'
    follower.currentValue('isGrouped') == 'on'
    follower.currentValue('groupCoordinatorId') == 'RINCON_COORD'
    appScript.atomicState[appScript.ZGT_PAYLOAD_STATE_KEY].followersByCoordinator['RINCON_COORD'] == ['RINCON_FOLLOW']
    !appScript.scheduled.any { List job -> job[1] == 'confirmSilentZgtOwner' }

    when: 'a fresh GetZoneGroupState dispatched after the live delivery reports genuine drift'
    clock.millis = staleDispatchedAt + 5_000L
    appScript.setZgtPayload([
      sourceDni: extra.deviceNetworkId,
      requested: true,
      requestedAt: staleDispatchedAt + 4_500L,
      followersByCoordinator: ['RINCON_COORD': [], 'RINCON_FOLLOW': []],
      groupNamesById: ['RINCON_COORD:1': 'Living Room', 'RINCON_FOLLOW:1': 'Kitchen']
    ])
    runScheduledCallbacks(['publishZgtPlayerAttributes'])

    then: 'the fresher requested ZGT heals topology as intended'
    follower.currentValue('isGrouped') == 'off'
    follower.currentValue('groupCoordinatorId') == 'RINCON_FOLLOW'
  }

  def "stale ZGT health probe from before a newer live delivery does not warn or overwrite topology"() {
    given:
    Map clock = installStartupClock()
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    clock.millis = (clock.millis as Long) + 250_000L
    appScript.asyncCalls.clear()
    appScript.checkPlayerDisabledChanges()
    Map probeData = appScript.asyncCalls[0].data as Map
    String staleSoap = '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetZoneGroupStateResponse xmlns:u="urn:schemas-upnp-org:service:ZoneGroupTopology:1"><ZoneGroupState>' +
      '&lt;ZoneGroups&gt;&lt;ZoneGroup Coordinator="RINCON_COORD" ID="RINCON_COORD:1"&gt;&lt;ZoneGroupMember UUID="RINCON_COORD" ZoneName="Living Room" Location="http://192.0.2.10:1400/xml/device_description.xml"/&gt;&lt;/ZoneGroup&gt;&lt;/ZoneGroups&gt;' +
      '</ZoneGroupState></u:GetZoneGroupStateResponse></s:Body></s:Envelope>'

    when: 'a newer live ZGT delivery updates topology while the health probe is still in flight'
    clock.millis = (clock.millis as Long) + 200L
    reportZgt(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW'])
    appScript.scheduled.clear()
    appScript.logs.clear()
    appScript.zgtHealthProbeCallback(new hubitat.scheduling.AsyncResponse(status: 200, data: staleSoap), probeData)

    then:
    appScript.atomicState[appScript.ZGT_PAYLOAD_STATE_KEY].followersByCoordinator['RINCON_COORD'] == ['RINCON_FOLLOW']
    !appScript.logs.any { String line -> line.contains('ZGT health check detected topology drift') }
    !appScript.scheduled.any { List job -> job[1] == 'confirmSilentZgtOwner' }
  }

  def "delayed requestCoordinatorEvents replay from a former coordinator is rejected after coordinator move or separation"() {
    given:
    reportZgt(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW', 'RINCON_EXTRA': 'RINCON_EXTRA'])
    runScheduledCallbacks(['publishZgtPlayerAttributes'])
    appScript.putAvtEvents(coordinator.deviceNetworkId, [
      [name: 'currentTrackName', value: 'Arc Track'],
      [name: 'currentRepeatAllMode', value: 'off']
    ], 1L, 1L)
    runScheduledCallbacks(['applyAvtCallback'])
    appScript.putAvtEvents(extra.deviceNetworkId, [
      [name: 'currentTrackName', value: 'Bedroom Track'],
      [name: 'currentRepeatAllMode', value: 'on']
    ], 1L, 1L)
    runScheduledCallbacks(['applyAvtCallback'])
    appScript.scheduled.clear()

    when: 'follower queues a replay from former coordinator Arc before moving to Bedroom'
    appScript.requestCoordinatorEvents('RINCON_COORD', follower.deviceNetworkId)
    Map heldArcReplay = appScript.scheduled.find { List job -> job[1] == 'applyAvtCallback' }[2].data as Map
    appScript.scheduled.clear()

    and: 'follower moves to Bedroom BEFORE ZGT updates from Arc to Bedroom, then ZGT catches up'
    appScript.requestCoordinatorEvents('RINCON_EXTRA', follower.deviceNetworkId)
    runScheduledCallbacks(['applyAvtCallback'])

    then: 'Bedroom replay succeeds immediately even while ZGT still lags behind AVT'
    follower.currentValue('currentTrackName') == 'Bedroom Track'
    follower.currentValue('currentRepeatAllMode') == 'on'

    when: 'ZGT catches up and delayed Arc replay + late non-replay Arc push arrive'
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_EXTRA': 'RINCON_EXTRA,RINCON_FOLLOW'])
    runScheduledCallbacks(['publishZgtPlayerAttributes'])
    appScript.applyAvtCallback(heldArcReplay)
    appScript.applyAvtEvents(coordinator.deviceNetworkId, [[name: 'currentTrackName', value: 'Late Arc Broadcast']], [follower.deviceNetworkId])

    then: 'neither overwrites the follower current coordinator state'
    follower.currentValue('currentTrackName') == 'Bedroom Track'
    follower.currentValue('currentRepeatAllMode') == 'on'

    when: 'follower queues a replay from Bedroom, ungroups, receives solo AVT, and the held Bedroom replay arrives late'
    appScript.scheduled.clear()
    appScript.requestCoordinatorEvents('RINCON_EXTRA', follower.deviceNetworkId)
    Map heldBedroomReplay = appScript.scheduled.find { List job -> job[1] == 'applyAvtCallback' }[2].data as Map
    appScript.scheduled.clear()
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_EXTRA': 'RINCON_EXTRA', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    runScheduledCallbacks(['publishZgtPlayerAttributes'])
    appScript.putAvtEvents(follower.deviceNetworkId, [[name: 'currentTrackName', value: 'Solo Track']], 1L, 2L)
    runScheduledCallbacks(['applyAvtCallback'])
    appScript.applyAvtCallback(heldBedroomReplay)

    then:
    follower.currentValue('currentTrackName') == 'Solo Track'
  }

  def "ZGT health probe HTTP failure does not evict an owner that delivered after probeStartedAt"() {
    given:
    Map clock = installStartupClock()
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_FOLLOW': 'RINCON_FOLLOW'])
    clock.millis = (clock.millis as Long) + 250_000L
    appScript.asyncCalls.clear()
    appScript.scheduled.clear()

    when: 'a probe starts, the owner delivers a live ZGT payload, and then the probe fails with HTTP 500'
    appScript.checkPlayerDisabledChanges()
    Map probeData = appScript.asyncCalls[0].data as Map
    appScript.asyncCalls.clear()
    clock.millis = (probeData.probeStartedAt as Long) + 50L
    appScript.recordZgtPayloadDelivery(coordinator.deviceNetworkId)
    appScript.zgtHealthProbeCallback(new hubitat.scheduling.AsyncResponse(status: 500, errorMessage: 'Transient error'), probeData)

    then: 'the live owner is spared and no fallback eviction runs'
    appScript.atomicState[appScript.READY_FOR_ZGT_STATE_KEY]?.dni == coordinator.deviceNetworkId
    !appScript.scheduled.any { List job -> job[1] == 'requestZgtReelection' }
    appScript.asyncCalls.isEmpty()
  }

  def "stale requested ZGT payload is still dropped after app memory reset and on equal-timestamp boundary"() {
    given:
    Map clock = installStartupClock()
    reportZgt(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW'])
    runScheduledCallbacks(['publishZgtPlayerAttributes'])
    Long observedAt = clock.millis as Long

    when: 'app memory is cleared (simulating code save or reboot) and an older or equal-timestamp requested ZGT arrives'
    appScript.resetAppRuntimeMemory()
    appScript.scheduled.clear()
    appScript.setZgtPayload([
      sourceDni: extra.deviceNetworkId,
      requested: true,
      requestedAt: observedAt - 1L,
      followersByCoordinator: ['RINCON_COORD': [], 'RINCON_FOLLOW': []],
      groupNamesById: ['RINCON_COORD:1': 'Living Room', 'RINCON_FOLLOW:1': 'Kitchen']
    ])
    appScript.setZgtPayload([
      sourceDni: extra.deviceNetworkId,
      requested: true,
      requestedAt: observedAt,
      followersByCoordinator: ['RINCON_COORD': [], 'RINCON_FOLLOW': []],
      groupNamesById: ['RINCON_COORD:1': 'Living Room', 'RINCON_FOLLOW:1': 'Kitchen']
    ])

    then: 'both stale and equal-timestamp requested payloads are dropped using the persisted observedAt watermark'
    appScript.atomicState[appScript.ZGT_PAYLOAD_STATE_KEY].followersByCoordinator['RINCON_COORD'] == ['RINCON_FOLLOW']
    !appScript.scheduled.any { List job -> job[1] == 'publishZgtPlayerAttributes' }
  }

  def "putAvtEvents entry path accepts a newer epoch after restart and still rejects a delayed prior-coordinator replay"() {
    given:
    reportZgt(['RINCON_COORD': 'RINCON_COORD,RINCON_FOLLOW', 'RINCON_EXTRA': 'RINCON_EXTRA'])
    runScheduledCallbacks(['publishZgtPlayerAttributes'])
    appScript.putAvtEvents(coordinator.deviceNetworkId, [[name: 'currentTrackName', value: 'Old Epoch Track']], 1L, 5L)
    runScheduledCallbacks(['applyAvtCallback'])
    appScript.putAvtEvents(extra.deviceNetworkId, [[name: 'currentTrackName', value: 'New Coord Track']], 1L, 1L)
    runScheduledCallbacks(['applyAvtCallback'])
    appScript.scheduled.clear()

    when: 'a replay from coordinator is queued, follower moves to extra, and coordinator later reports on a newer epoch'
    appScript.requestCoordinatorEvents('RINCON_COORD', follower.deviceNetworkId)
    Map heldReplay = appScript.scheduled.find { List job -> job[1] == 'applyAvtCallback' }[2].data as Map
    appScript.scheduled.clear()
    appScript.requestCoordinatorEvents('RINCON_EXTRA', follower.deviceNetworkId)
    runScheduledCallbacks(['applyAvtCallback'])
    reportZgt(['RINCON_COORD': 'RINCON_COORD', 'RINCON_EXTRA': 'RINCON_EXTRA,RINCON_FOLLOW'])
    runScheduledCallbacks(['publishZgtPlayerAttributes'])
    appScript.putAvtEvents(coordinator.deviceNetworkId, [[name: 'currentTrackName', value: 'Fresh Epoch Track']], 2L, 1L)
    runScheduledCallbacks(['applyAvtCallback'])
    appScript.applyAvtCallback(heldReplay)

  then: 'coordinator accepts the new epoch for itself while follower keeps New Coord Track'
    coordinator.currentValue('currentTrackName') == 'Fresh Epoch Track'
    follower.currentValue('currentTrackName') == 'New Coord Track'
  }

  def "player #command defers once during active group operation and replays once when finished"() {
    given:
    arrangeCoordinatorInOldGroup()
    appScript.processGroupCommandRequest([request: request('on')])

    when:
    Boolean accepted = appScript.playerCommandRequest([
      playerDni: follower.deviceNetworkId,
      requestId: "defer-${command}",
      command: command,
      args: args
    ])
    runScheduledCallbacks(['processPlayerCommandRequest'])

    then:
    accepted
    appScript.atomicState.deferredGroupPlayerCommands*.command == [command]
    coordinator.commands.every { Map c -> !(c.name in [expectedCommand, 'devicePlayText', 'devicePlayTrackWithRestore']) }
    follower.commands.every { Map c -> !(c.name in [expectedCommand, 'devicePlayText', 'devicePlayTrackWithRestore']) }

    when:
    makeCoordinatorSolo()
    appScript.evaluatePendingGroupAssemblies()
    String roster = creates()[0].playerIds.join(',')
    [coordinator, follower].each { player ->
      player.currentValues.groupPlayerIds = roster
      player.currentValues.groupCoordinatorId = 'RINCON_COORD'
      player.currentValues.groupId = 'GROUP-C'
    }
    appScript.evaluatePendingGroupAssemblies()
    appScript.drainDeferredGroupPlayerCommands()

    then:
    !appScript.atomicState.deferredGroupPlayerCommands
    follower.commands.count { Map c -> c.name == expectedCommand } == 1

    where:
    command               | args                                       | expectedCommand
    'playText'            | ['Hello world', 20G, null]                 | 'devicePlayText'
    'playTrackAndRestore' | ['http://example.test/chime.mp3', 35G]     | 'devicePlayTrackWithRestore'
    'playTrackAndResume'  | ['http://example.test/chime.mp3', 35G]     | 'devicePlayTrackWithRestore'
  }

  def "high priority overlay falls back to coordinator stream for mixed-capability groups"() {
    given:
    makeAnnouncementRosterExact()
    follower.dataValues.capabilities = followerCaps
    appScript.settings.announcementMode_speak = 'alwaysCoordinatorStream'
    appScript.settings.announcementMode_playHighPriorityTTS = 'alwaysNonInterrupting'
    appScript.settings.announcementMode_playHighPriorityTrack = 'alwaysNonInterrupting'
    appScript.settings.queueChimeSeparatelyFromTTS = separateChime

    when: 'a regular group announcement is active and a high priority announcement arrives'
    appScript.processGroupCommandRequest([request: request('speak', [text: 'First message'], 1)])
    appScript.processGroupCommandRequest([request: request('playHighPriorityTrack', [uri: 'http://hub.local/urgent.mp3', volume: '40', isTts: isTts, sourceCommand: sourceCmd], 2)])

    then: 'missing or non-AUDIO_CLIP followers prevent audioClip overlay and supersede into coordinator stream'
    appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.isEmpty()
    coordinator.commands.any { Map c -> c.name == 'restoreGroupAnnouncementPlayback' } == false
    coordinator.commands.any { Map c -> c.name == 'playerPlayGroupAnnouncementStream' && c.uri == 'http://hub.local/urgent.mp3' }

    where:
    followerCaps | separateChime | isTts | sourceCmd
    'PLAYBACK'   | false         | true  | 'playHighPriorityTTS'
    'PLAYBACK'   | true          | true  | 'playHighPriorityTTS'
    null         | false         | false | 'playHighPriorityTrack'
    null         | true          | true  | 'playHighPriorityTTS'
  }

  def "playerSupportsAudioClip returns false when capabilities metadata is missing"() {
    given:
    SonosAppPlayerDouble unknownPlayer = new SonosAppPlayerDouble(deviceNetworkId: 'DNI-UNKNOWN', displayName: 'Unknown')

    expect:
    !appScript.playerSupportsAudioClip(unknownPlayer)
    !appScript.playerSupportsAudioClip(null)
  }

  def "track audioClip requests do not receive ttsBoostAmount while TTS requests do"() {
    given:
    coordinator.currentValues.volume = 22
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [ttsBoostAmount: 10]])

    when: 'a track audioClip is queued with explicit, omitted, or -1 zero volume'
    appScript.playerAppRequestHandler([channel: 'playerAppRequest', action: 'enqueueAudioClip',
      sourceDni: coordinator.deviceNetworkId, requestId: 'trk-1',
      args: [uri: 'http://example.test/chime.mp3', volume: reqVolume, duration: 0,
        correlationId: "corr-${reqVolume}", priority: 'REGULAR', applyTtsBoost: applyBoost]])
    Map post = appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }.last()
    Map body = new groovy.json.JsonSlurper().parseText(post.params.body as String) as Map

    then:
    body.volume == expectedVolume

    where:
    reqVolume | applyBoost | expectedVolume
    35        | false      | 35
    null      | false      | 22
    -1        | false      | 0
    35        | true       | 45
    null      | true       | 32
  }

  def "group track commands do not receive ttsBoostAmount in audioClip or coordinator-stream mode"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.volume = 20
    follower.currentValues.volume = 20
    appScript.playerPreferencesUpdated([deviceDni: coordinator.deviceNetworkId, preferences: [ttsBoostAmount: 10]])
    appScript.playerPreferencesUpdated([deviceDni: follower.deviceNetworkId, preferences: [ttsBoostAmount: 10]])
    appScript.settings."announcementMode_${sourceCmd}" = mode

    when:
    appScript.processGroupCommandRequest([request: request(groupCmd, [uri: 'http://hub.local/sound.mp3', volume: '35', sourceCommand: sourceCmd])])
    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])

    then:
    if(mode == 'alwaysNonInterrupting') {
      List<Map> posts = appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }
      assert posts.size() == 2
      assert posts.every { Map p -> (new groovy.json.JsonSlurper().parseText(p.params.body as String) as Map).volume == 35 }
    } else {
      Map streamCmd = coordinator.commands.find { Map c -> c.name == 'playerPlayGroupAnnouncementStream' }
      assert streamCmd != null
      assert streamCmd.volume == 35G
      assert streamCmd.applyTtsBoost == false
    }

    where:
    groupCmd                  | sourceCmd                 | mode
    'playTrack'               | 'playTrack'               | 'alwaysNonInterrupting'
    'playAudioClip'           | 'playTrackAndRestore'     | 'alwaysNonInterrupting'
    'playHighPriorityTrack'   | 'playHighPriorityTrack'   | 'alwaysNonInterrupting'
    'enqueueLowPriorityTrack' | 'enqueueLowPriorityTrack' | 'alwaysNonInterrupting'
    'playAudioClip'           | 'playTrackAndRestore'     | 'alwaysCoordinatorStream'
    'playHighPriorityTrack'   | 'playHighPriorityTrack'   | 'alwaysCoordinatorStream'
    'enqueueLowPriorityTrack' | 'enqueueLowPriorityTrack' | 'alwaysCoordinatorStream'
  }

  def "player track audioClip requests never insert TTS chimes even when chime preferences are enabled"() {
    given:
    coordinator.currentValues.volume = 20
    appScript.playerPreferencesUpdated([
      deviceDni: coordinator.deviceNetworkId,
      preferences: [
        ttsBoostAmount: 10,
        chimeBeforeStandardPriorityTTS: true,
        chimeBeforeHighPriorityTTS: true
      ]
    ])

    when: 'a regular or high-priority track audioClip is queued'
    appScript.playerAppRequestHandler([channel: 'playerAppRequest', action: 'enqueueAudioClip',
      sourceDni: coordinator.deviceNetworkId, requestId: "req-${priority}",
      args: [uri: 'http://example.test/track.mp3', volume: 35, duration: 0,
        correlationId: "corr-${priority}", priority: priority,
        chimeBeforeTTS: false, applyTtsBoost: false, isTts: false]])
    List<Map> trackPosts = appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }

    then: 'only one unboosted audioClip POST is sent and no chime is queued'
    trackPosts.size() == 1
    (new groovy.json.JsonSlurper().parseText(trackPosts[0].params.body as String) as Map).volume == 35
    (new groovy.json.JsonSlurper().parseText(trackPosts[0].params.body as String) as Map).clipType == null

    when: 'a corresponding TTS audioClip is queued after the track completes'
    appScript.completePlayerAudioClip('RINCON_COORD', appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD.active as Map, 'DONE')
    appScript.asyncCalls.clear()
    appScript.playerAppRequestHandler([channel: 'playerAppRequest', action: 'enqueueAudioClip',
      sourceDni: coordinator.deviceNetworkId, requestId: "req-tts-${priority}",
      args: [uri: 'http://example.test/tts.mp3', volume: 35, duration: 2,
        correlationId: "corr-tts-${priority}", priority: priority,
        chimeBeforeTTS: true, applyTtsBoost: true, isTts: true]])
    List<Map> ttsPosts = appScript.asyncCalls.findAll { Map call -> call.cb == 'audioClipPostCallback' }

    then: 'the chime POST is sent at boosted volume followed by the TTS clip in queue'
    ttsPosts.size() == 1
    (new groovy.json.JsonSlurper().parseText(ttsPosts[0].params.body as String) as Map).clipType == 'CHIME'
    (new groovy.json.JsonSlurper().parseText(ttsPosts[0].params.body as String) as Map).volume == 45
    appScript.appMemoryMap('audioClipQueuesByPlayer').RINCON_COORD[priority == 'HIGH' ? 'high' : 'regular'].size() == 1

    where:
    priority << ['REGULAR', 'HIGH']
  }

  def "queued group playTrack dispatches directly without playback restore when source becomes idle"() {
    given:
    makeAnnouncementRosterExact()
    coordinator.currentValues.status = 'playing'
    coordinator.currentValues.transportStatus = 'playing'
    appScript.settings.announcementMode_speak = 'alwaysCoordinatorStream'
    appScript.settings.announcementMode_playTrack = 'automatic'

    when: 'a regular announcement holds the group queue and a group playTrack is queued behind it'
    appScript.processGroupCommandRequest([request: request('playAudioClip', [uri: 'http://hub.local/first.mp3', isTts: true, sourceCommand: 'speak'], 1)])
    appScript.processGroupCommandRequest([request: request('playTrack', [uri: 'http://hub.local/song.mp3', volume: '40', sourceCommand: 'playTrack'], 2)])
    String firstId = appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.correlationId as String
    coordinator.currentValues.status = 'stopped'
    coordinator.currentValues.transportStatus = 'stopped'
    appScript.finishGroupAnnouncement('GROUP-DNI', firstId, 'DONE')
    appScript.completeGroupAnnouncementPlaybackRestore('GROUP-DNI', firstId, [restored: true])
    appScript.startNextGroupAnnouncement('GROUP-DNI')

    then: 'playTrack calls devicePlayTrack rather than playerPlayGroupAnnouncementStream and releases the queue'
    coordinator.commands.any { Map c -> c.name == 'devicePlayTrack' && c.uri == 'http://hub.local/song.mp3' }
    !coordinator.commands.any { Map c -> c.name == 'playerPlayGroupAnnouncementStream' && c.uri == 'http://hub.local/song.mp3' }
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI']?.active == null
  }

  def "group playTrack loads on the coordinator until a method is chosen for it"() {
    given:
    makeAnnouncementRosterExact()
    if(chosen) { appScript.settings.announcementMode_playTrack = chosen }

    when:
    appScript.processGroupCommandRequest([request: request('playTrack', [uri: 'x-rincon-mp3radio://station', volume: '20'])])
    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])

    then:
    coordinator.commands.any { Map c -> c.name == 'devicePlayTrack' } == !clips
    appScript.asyncCalls.any { Map call -> call.cb == 'audioClipPostCallback' } == clips

    where:
    chosen                  | clips
    null                    | false
    'alwaysNonInterrupting' | true
  }

  def "unset restore and resume commands keep their earlier methods"() {
    given:
    appScript.settings.groupAnnouncementMode = 'alwaysCoordinatorStream'

    expect:
    Map modes = appScript.buildAnnouncementCommandModesMap()
    ['playTextAndRestore', 'playTextAndResume', 'playTrackAndRestore', 'playTrackAndResume'].every {
      modes[it] == 'alwaysNonInterrupting'
    }
    modes.speak == 'alwaysCoordinatorStream'
    appScript.getGroupAnnouncementModeForCommand('playTextAndRestore') == 'alwaysNonInterrupting'
    appScript.getGroupAnnouncementModeForCommand('playTrackAndRestore') == 'alwaysCoordinatorStream'
  }

  def "an ungrouped mixed-capability roster sends clips to every capable player"() {
    given:
    coordinator.currentValues.groupPlayerIds = 'RINCON_COORD'
    follower.currentValues.groupPlayerIds = 'RINCON_FOLLOW'
    coordinator.dataValues.capabilities = 'PLAYBACK'

    when:
    appScript.processGroupCommandRequest([request: request('playAudioClip', [uri: 'http://hub.local/tts.mp3', isTts: true, sourceCommand: 'speak'])])
    runScheduledCallbacks(['dispatchNextPlayerAudioClipsCallback'])

    then:
    appScript.asyncCalls.count { Map call -> call.cb == 'audioClipPostCallback' } == 1
    !coordinator.commands.any { Map c -> c.name == 'playerPlayGroupAnnouncementStream' }
    appScript.appMemoryMap('groupAnnouncementQueues')['GROUP-DNI'].active.playerIds == ['RINCON_FOLLOW']
  }
}
