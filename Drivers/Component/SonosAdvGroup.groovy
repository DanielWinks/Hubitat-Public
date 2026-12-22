/**
 *  MIT License
 *  Copyright 2023 Daniel Winks (daniel.winks@gmail.com)
 *
 *  Permission is hereby granted, free of charge, to any person obtaining a copy
 *  of this software and associated documentation files (the "Software"), to deal
 *  in the Software without restriction, including without limitation the rights
 *  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 *  copies of the Software, and to permit persons to whom the Software is
 *  furnished to do so, subject to the following conditions:
 *
 *  The above copyright notice and this permission notice shall be included in all
 *  copies or substantial portions of the Software.
 *
 *  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 *  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 *  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 *  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 *  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 *  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 *  SOFTWARE.
 */

import groovy.transform.Field
import groovy.transform.CompileStatic
import groovy.json.JsonOutput
import java.util.concurrent.ConcurrentHashMap
import java.time.Instant
import org.apache.commons.lang3.StringUtils
import java.util.Locale
import java.math.BigDecimal
import java.util.Collections

// =============================================================================
// Logging
// Levels from most to least detailed; Diagnostic logs everything. The parent app's "Override child logging
// preference" is held in memory per device and never changes this device's own preference.
// =============================================================================
@Field static final List<String> LOG_LEVELS = ['diagnostic', 'trace', 'debug', 'info', 'warn', 'error', 'off']
@Field static final java.util.concurrent.ConcurrentHashMap<String, Map> LOGGING_OVERRIDE_BY_DNI = new java.util.concurrent.ConcurrentHashMap<String, Map>()
@Field static final Map NO_LOGGING_OVERRIDE = Collections.unmodifiableMap([:])

String logPrefix() { return device ? (device.label ?: device.name).toString() : (app ? (app.label ?: app.name).toString() : '') }
// Messages are taken as Object so a GString is only rendered when its level is enabled.
void logError(Object message) { if(loggingEnabled('error')) { log.error("${logPrefix()}: ${message}") } }
void logWarn(Object message) { if(loggingEnabled('warn')) { log.warn("${logPrefix()}: ${message}") } }
void logInfo(Object message) { if(loggingEnabled('info')) { log.info("${logPrefix()}: ${message}") } }
void logDebug(Object message) { if(loggingEnabled('debug')) { log.debug("${logPrefix()}: ${message}") } }
void logTrace(Object message) { if(loggingEnabled('trace')) { log.trace("${logPrefix()}: ${message}") } }
void logDiagnostic(Object message) { if(loggingEnabled('diagnostic')) { log.trace("${logPrefix()}: [diagnostic] ${message}") } }

/** This device's own logging level preference. */
String getConfiguredLogLevel() {
  if(settings.logLevel != null) { return normalizeLogLevel(settings.logLevel.toString()) }
  if(settings.logEnable == false) { return 'off' }
  if(settings.traceLogEnable == true) { return 'trace' }
  if(settings.debugLogEnable == true) { return 'debug' }
  return 'info'
}

/** The level logging uses now: the parent's override while it is on, otherwise this device's preference. */
String getEffectiveLogLevel() {
  Map override = loggingOverride()
  return override != null ? override.level.toString() : getConfiguredLogLevel()
}

String normalizeLogLevel(String level) {
  String normalized = level?.toLowerCase(Locale.ROOT)
  return LOG_LEVELS.contains(normalized) ? normalized : 'info'
}

Boolean loggingEnabled(String messageLevel) {
  Integer configuredIndex = LOG_LEVELS.indexOf(getEffectiveLogLevel())
  Integer messageIndex = LOG_LEVELS.indexOf(messageLevel)
  return configuredIndex >= 0 && messageIndex >= configuredIndex && messageIndex < LOG_LEVELS.indexOf('off')
}

/** The active override, or null when it is off. A device with none in memory asks its parent once per load. */
Map loggingOverride() {
  String dni = device?.getDeviceNetworkId()?.toString()
  if(!dni) { return null }
  Map cached = LOGGING_OVERRIDE_BY_DNI.get(dni)
  if(cached == null) {
    try {
      Object fetched = parent?.childLoggingOverride()
      cached = normalizeLoggingOverride(fetched instanceof Map ? (Map)fetched : null)
    } catch(Exception ignored) {
      cached = NO_LOGGING_OVERRIDE
    }
    LOGGING_OVERRIDE_BY_DNI.put(dni, cached)
  }
  return cached.isEmpty() ? null : cached
}

Map normalizeLoggingOverride(Map override) {
  if(override == null || override.level == null) { return NO_LOGGING_OVERRIDE }
  return Collections.unmodifiableMap([level: normalizeLogLevel(override.level.toString()),
    executionTimers: override.executionTimers == true, upnpPayloads: override.upnpPayloads == true])
}

/** The parent sets or clears the logging override; it lives only in memory. */
void setLoggingOverride(Map override) {
  String dni = device?.getDeviceNetworkId()?.toString()
  if(dni) { LOGGING_OVERRIDE_BY_DNI.put(dni, normalizeLoggingOverride(override)) }
}

@Field static ConcurrentHashMap<String, Map> groupDeviceVolumeFadeState = new ConcurrentHashMap<String, Map>()
@Field static ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> runtimeStateByDni = new ConcurrentHashMap<String, ConcurrentHashMap<String, Object>>()
@Field static ConcurrentHashMap<String, Long> lastGroupDeviceVolumeFadeCallTime = new ConcurrentHashMap<String, Long>()
@Field static volatile List<String> cachedTTSVoiceNames = null
@Field static volatile String cachedTTSDefaultVoice = null
@Field static final String GROUPING_MODE_EXPLICIT = 'EXPLICIT'
@Field static final String GROUPING_MODE_ADDITIVE = 'ADDITIVE'
@Field static final List<String> DEPRECATED_GROUP_STATE_ATTRIBUTES = [
  'groupCommandRequest',
  'sonosGroupCommandRequest',
  'groupingMode',
  'groupOperationStatus'
]
// Parent-bound requests carry [epoch, sequence]: epoch identifies this driver load, sequence is a per-DNI counter.
@Field static final Long DRIVER_EPOCH = Instant.now().toEpochMilli()
@Field static final ConcurrentHashMap<String, Long> PARENT_SEQUENCE_BY_DNI = new ConcurrentHashMap<String, Long>()
@Field static final ConcurrentHashMap<String, Map> ANNOUNCEMENT_SUBMISSION_BY_DNI = new ConcurrentHashMap<String, Map>()

@Field static final Set<String> ACTIVE_GROUP_STATE_KEYS = Collections.unmodifiableSet(new HashSet<String>([]))

@Field static final Set<String> ACTIVE_GROUP_DEVICE_DATA_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  'groupCoordinatorId',
  'playerIds',
  'householdTopology',
]))

@Field static final Set<String> ACTIVE_GROUP_CURRENT_STATE_ATTRIBUTES = Collections.unmodifiableSet(new HashSet<String>([
  'coordinatorActive',
  'followers',
  'currentlyJoinedPlayers',
  'zgtInProgress',
  'parentAppRequest',
  'currentTrackDuration',
  'trackPosition',
  'trackPositionUpdated',
  'currentArtistName',
  'albumArtURI',
  'albumArtSmall',
  'albumArtMedium',
  'albumArtLarge',
  'audioSource',
  'transportURI',
  'currentStationName',
  'currentAlbumName',
  'currentTrackName',
  'currentFavorite',
  'currentPlaylist',
  'currentTrackNumber',
  'nextArtistName',
  'nextAlbumName',
  'nextTrackName',
  'nextTrackAlbumArtURI',
  'queueTrackTotal',
  'queueTrackPosition',
  'transportStatus',
  'groupVolume',
  'groupMute',
  'currentRepeatOneMode',
  'currentRepeatAllMode',
  'currentCrossfadeMode',
  'currentShuffleMode',
  'lastUpdated',
  'switch',
  'volume',
  'mute',
  'playbackStatus',
  'status',
  'trackData',
  'trackMetaData',
  'dataSource',
  'sleepTimer',
  'sleepTimerName',
  'sleepTimerRunning',
  'sleepTimerDuration',
  'sleepTimerTime',
  'playbackState',
]))

@Field static final Set<String> ACTIVE_GROUP_SETTINGS_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  'logLevel',
  'chimeBeforeStandardPriorityTTS',
  'chimeBeforeHighPriorityTTS',
  'controlUngroupedIndividually',
  'stopCoordinatorOnOff',
  'useProportionalVolume',
  'enableTrackPositionUpdates',
  'disableAlbumArtEvents',
  'onlyUpdateWhenActive',
  'resetAttributesWhenInactive',
]))

metadata {
  definition(
    name: 'Sonos Advanced Group',
    version: '0.20.7',
    namespace: 'dwinks',
    author: 'Daniel Winks',
    component: true,
    singleThreaded: false,
    importUrl:'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Drivers/Component/SonosAdvGroup.groovy',
    dashboardTypes: [
      "MusicPlayer"
    ]
  ) {
    capability 'MusicPlayer'
    capability 'AudioNotification'
    capability 'AudioVolume'
    capability 'SpeechSynthesis'
    capability 'Actuator'
    capability 'Switch'
    capability 'SwitchLevel'

    command 'groupPlayers'
    command 'joinPlayersToCoordinator'
    command 'addPlayerToGroup', [[name: 'Player', type: 'STRING', description: 'RINCON ID, player name, IP address, MAC address, or Device Network ID']]
    command 'removePlayersFromCoordinator'
    command 'ungroupPlayers'
    command 'evictUnlistedPlayers'
    command 'refresh'
    command 'setVolumeZero'
    command 'playHighPriorityTTS', [
      [name:'Text*', type:"STRING", description:"Text to play", constraints:["STRING"]],
      [name:'Volume Level', type:"NUMBER", description:"0 uses the current/default level; -1 explicitly requests zero; 1-100 sets the level", constraints:["NUMBER"]],
      [name: 'Voice name', type: "ENUM", constraints: getCachedTTSVoiceNames(), defaultValue: getCurrentTTSVoice()]
    ]

    command 'playHighPriorityTrack', [
      [name:'Track URI*', type:"STRING", description:"URI/URL of track to play", constraints:["STRING"]],
      [name:'Volume Level', type:"NUMBER", description:"0 uses the current/default level; -1 explicitly requests zero; 1-100 sets the level", constraints:["NUMBER"]]
    ]

    command 'enqueueLowPriorityTrack', [
      [name:'Track URI*', type:"STRING", description:"URI/URL of track to play", constraints:["STRING"]],
      [name:'Volume Level', type:"NUMBER", description:"0 uses the current/default level; -1 explicitly requests zero; 1-100 sets the level", constraints:["NUMBER"]]
    ]

    // Playback control commands
    command 'setRepeatMode', [[ name: 'Repeat Mode', type: 'ENUM', constraints: [ 'off', 'repeat one', 'repeat all' ]]]
    command 'repeatOne'
    command 'repeatAll'
    command 'repeatNone'
    command 'setShuffle', [[ name: 'Shuffle Mode', type: 'ENUM', constraints: ['on', 'off']]]
    command 'shuffleOn'
    command 'shuffleOff'
    command 'setCrossfade', [[ name: 'Crossfade Mode', type: 'ENUM', constraints: ['on', 'off']]]
    command 'enableCrossfade'
    command 'disableCrossfade'
    command 'getFavorites'
    command 'loadFavorite', [[ name: 'favoriteId', type: 'STRING']]
    command 'loadFavoriteFull', [
      [name: 'favoriteId', type: 'STRING'],
      [name: 'playMode', type: 'ENUM', constraints: ['NORMAL', 'REPEAT_ALL', 'REPEAT_ONE', 'SHUFFLE_NOREPEAT', 'SHUFFLE', 'SHUFFLE_REPEAT_ONE']],
      [name: 'startTrack', type: 'NUMBER'],
      [name: 'startTime', type: 'NUMBER']
    ]

    command 'getPlaylists'
    command 'loadPlaylist', [[ name: 'playlistId', type: 'STRING']]
    command 'loadPlaylistFull', [
      [ name: 'playlistId', type: 'STRING'],
      [ name: 'repeatMode', type: 'ENUM', constraints: [ 'repeat all', 'repeat one', 'off', 'unchanged' ]],
      [ name: 'queueMode', type: 'ENUM', constraints: [ 'replace', 'append', 'insert', 'insert_next' ]],
      [ name: 'shuffleMode', type: 'ENUM', constraints: ['off', 'on', 'unchanged']],
      [ name: 'autoPlay', type: 'ENUM', constraints: [ 'true', 'false' ]],
      [ name: 'crossfadeMode', type: 'ENUM', constraints: ['on', 'off']]
    ]

    attribute 'coordinatorActive', 'string'
    attribute 'followers', 'string'
    attribute 'currentlyJoinedPlayers', 'string'
    attribute 'groupCoordinatorId', 'string'
    attribute 'groupCoordinatorName', 'string'
    attribute 'groupId', 'string'

    // Extended playback attributes forwarded from coordinator
    attribute 'currentTrackDuration', 'string'
    attribute 'trackPosition', 'number'
    attribute 'trackPositionUpdated', 'number'
    attribute 'currentArtistName', 'string'
    attribute 'albumArtURI', 'string'
    attribute 'albumArtSmall', 'string'
    attribute 'albumArtMedium', 'string'
    attribute 'albumArtLarge', 'string'
    attribute 'audioSource', 'string'
    attribute 'transportURI', 'string'
    attribute 'currentStationName', 'string'
    attribute 'currentAlbumName', 'string'
    attribute 'currentTrackName', 'string'
    attribute 'currentFavorite', 'string'
    attribute 'currentPlaylist', 'string'
    attribute 'currentTrackNumber', 'number'
    attribute 'nextArtistName', 'string'
    attribute 'nextAlbumName', 'string'
    attribute 'nextTrackName', 'string'
    attribute 'nextTrackAlbumArtURI', 'string'
    attribute 'queueTrackTotal', 'string'
    attribute 'queueTrackPosition', 'string'
    attribute 'transportStatus', 'enum', ['playing', 'paused', 'stopped']
    attribute 'groupVolume', 'number'
    attribute 'groupMute', 'string'
    attribute 'currentRepeatOneMode', 'enum', ['on', 'off']
    attribute 'currentRepeatAllMode', 'enum', ['on', 'off']
    attribute 'currentCrossfadeMode', 'enum', ['on', 'off']
    attribute 'currentShuffleMode', 'enum', ['on', 'off']
    attribute 'lastUpdated', 'number'
  }
  preferences {
    section('Device Settings') {
      input 'chimeBeforeStandardPriorityTTS', 'bool', title: 'Play chime before standard priority non-interrupting (audioClip) TTS messages', required: false, defaultValue: false
      input 'chimeBeforeHighPriorityTTS', 'bool', title: 'Play chime before high priority non-interrupting (audioClip) TTS messages', required: false, defaultValue: false
    }
    section('Group Off Settings') {
      input 'stopCoordinatorOnOff', 'bool',
        title: 'Stop coordinator when group is turned off',
        description: 'When enabled, calling off() on this device also stops playback on the coordinator. Groups that break up because another group was turned on, or because grouping changed outside Hubitat, never stop playback.',
        required: false, defaultValue: false
    }
    section('Volume Control Settings') {
      input 'controlUngroupedIndividually', 'bool',
        title: 'Control ungrouped speakers individually',
        description: 'When speakers are not grouped in Sonos, control each speaker\'s volume instead of just the coordinator',
        required: false, defaultValue: false
      input 'useProportionalVolume', 'bool',
        title: 'Use proportional volume control (Sonos group volume API)',
        description: 'When speakers are grouped, use Sonos native group volume API which maintains relative volume ratios between speakers. When disabled, sets the same volume on each speaker directly.',
        required: false, defaultValue: true
    }
    section('State Update Settings') {
      input 'enableTrackPositionUpdates', 'bool',
        title: 'Enable track position updates',
        required: false, defaultValue: false
      input 'disableAlbumArtEvents', 'bool',
        title: 'Disable album art URL events (albumArtSmall, albumArtMedium, albumArtLarge)',
        required: false, defaultValue: true
      input 'onlyUpdateWhenActive', 'bool',
        title: 'Only update state when group is active',
        description: 'When enabled, playback state updates are skipped when the group\'s configured speakers are not all grouped together in Sonos. Reduces hub load when many groups share a coordinator.',
        required: false, defaultValue: true
      input 'resetAttributesWhenInactive', 'bool',
        title: 'Reset attributes when group becomes inactive',
        description: 'When enabled, playback attributes (track name, artist, album art, etc.) are cleared when the group\'s speakers are no longer grouped together. Shows a clean state on dashboards.',
        required: false, defaultValue: true
    }
    section('Logging Settings') {
      input 'logLevel', 'enum',
        title: 'Logging level',
        options: [diagnostic: 'Diagnostic', trace: 'Trace', debug: 'Debug', info: 'Info', warn: 'Warn', error: 'Error', off: 'Off'],
        required: false,
        defaultValue: 'info',
        submitOnChange: true
    }
  }
}

Boolean getChimeBeforeStandardPriorityTTSSetting() {
  if(settings.chimeBeforeStandardPriorityTTS != null) { return settings.chimeBeforeStandardPriorityTTS }
  return settings.chimeBeforeTTS != null ? settings.chimeBeforeTTS : false
}
Boolean getChimeBeforeHighPriorityTTSSetting() { return settings.chimeBeforeHighPriorityTTS != null ? settings.chimeBeforeHighPriorityTTS : false }
Boolean getStopCoordinatorOnOffSetting() { return settings.stopCoordinatorOnOff != null ? settings.stopCoordinatorOnOff : false }
Boolean getControlUngroupedIndividuallySetting() { return settings.controlUngroupedIndividually != null ? settings.controlUngroupedIndividually : false }
Boolean getUseProportionalVolumeSetting() { return settings.useProportionalVolume != null ? settings.useProportionalVolume : true }
Boolean getEnableTrackPositionUpdates() { return settings.enableTrackPositionUpdates != null ? settings.enableTrackPositionUpdates : false }
Boolean getDisableAlbumArtEvents() { return settings.disableAlbumArtEvents != null ? settings.disableAlbumArtEvents : true }
Boolean getOnlyUpdateWhenActiveSetting() { return settings.onlyUpdateWhenActive != null ? settings.onlyUpdateWhenActive : true }
Boolean getResetAttributesWhenInactiveSetting() { return settings.resetAttributesWhenInactive != null ? settings.resetAttributesWhenInactive : true }

// =============================================================================
// Migration-Prune Helpers — whitelist-driven for-each removal
// =============================================================================
/** Called by the parent app once per code revision (app and drivers always ship together). */
void applyCodeRevisionMigration() {
  pruneOrphanedGroupPersistence()
}

Map<String, Object> pruneOrphanedGroupPersistence() {
  Map<String, Object> result = [
    stateRemoved: pruneOrphanStateKeys(state as Map, ACTIVE_GROUP_STATE_KEYS),
    deviceDataRemoved: pruneOrphanDeviceData(device, ACTIVE_GROUP_DEVICE_DATA_KEYS),
    currentStatesRemoved: pruneOrphanCurrentStates(device, ACTIVE_GROUP_CURRENT_STATE_ATTRIBUTES),
    settingsRemoved: pruneOrphanSettings(ACTIVE_GROUP_SETTINGS_KEYS),
  ]
  Integer total = ((List)result.stateRemoved).size() + ((List)result.deviceDataRemoved).size() +
    ((List)result.currentStatesRemoved).size() + ((List)result.settingsRemoved).size()
  if(total > 0) {
    logDebug("Group persistence prune: removed ${total} orphan value(s) (state=${result.stateRemoved}, deviceData=${result.deviceDataRemoved}, currentStates=${result.currentStatesRemoved}, settings=${result.settingsRemoved})")
  }
  return result
}

List<String> pruneOrphanStateKeys(Map persisted, Set<String> active) {
  if(persisted == null || active == null) { return [] }
  List<String> toRemove = new ArrayList<String>(persisted.keySet())
    .findAll { String k -> !active.contains(k.toString()) }
  toRemove.each { String k -> persisted.remove(k) }
  return toRemove
}

List<String> pruneOrphanDeviceData(Object dev, Set<String> active) {
  if(dev == null || active == null) { return [] }
  try {
    Map data = dev.getData()
    if(data == null) { return [] }
    List<String> toRemove = new ArrayList<String>(data.keySet())
      .findAll { String k -> !active.contains(k) }
    toRemove.each { String k -> dev.removeDataValue(k) }
    return toRemove
  } catch(Exception e) {
    logDebug("Could not enumerate device data for prune: ${e.message}")
    return []
  }
}

List<String> pruneOrphanCurrentStates(Object dev, Set<String> active) {
  if(dev == null || active == null) { return [] }
  try {
    List removed = []
    dev.getCurrentStates().each { Object st ->
      String name = null
      try { name = st?.name?.toString() } catch(Exception ignored) { name = null }
      if(name && !active.contains(name)) {
        try { dev.deleteCurrentState(name); removed << name } catch(Exception ignored) { }
      }
    }
    return removed
  } catch(Exception e) {
    logDebug("Could not enumerate current states for prune: ${e.message}")
    return []
  }
}

List<String> pruneOrphanSettings(Set<String> active) {
  if(active == null) { return [] }
  List<String> toRemove = new ArrayList<String>(settings.keySet())
    .findAll { String k -> !active.contains(k) }
  toRemove.each { String k ->
    try { settings.remove(k) } catch(Exception ignored) { }
    try { device.clearSetting(k) } catch(Exception ignored) { }
    try { device.updatedSettings?.remove(k) } catch(Exception ignored) { }
  }
  return toRemove
}

void removeStaleGroupStates() {
  DEPRECATED_GROUP_STATE_ATTRIBUTES.each { String attributeName ->
    try {
      device.deleteCurrentState(attributeName)
    } catch(Exception e) {
      logDebug("Could not remove stale group state ${attributeName}: ${e.message}")
    }
  }
}

Map getGroupCommandSettings() {
  return [
    useProportionalVolume: getUseProportionalVolumeSetting(),
    controlUngroupedIndividually: getControlUngroupedIndividuallySetting()
  ]
}

void requestGroupCommand(String command, Map args = [:]) {
  if(!command) {
    return
  }
  String dni = device.getDeviceNetworkId()
  Long nextSequence
  Long createdAt
  Map announcement = [:]
  synchronized(PARENT_SEQUENCE_BY_DNI) {
    nextSequence = (PARENT_SEQUENCE_BY_DNI.get(dni) ?: 0L) + 1L
    PARENT_SEQUENCE_BY_DNI.put(dni, nextSequence)
    createdAt = now()
    if(command in ['playAudioClip', 'playHighPriorityTrack', 'enqueueLowPriorityTrack']) {
      String priority = command == 'playHighPriorityTrack' ? 'high' : 'normal'
      Map submissions = ANNOUNCEMENT_SUBMISSION_BY_DNI.get(dni) ?: [:]
      Map previous = (Map)submissions[priority]
      Long sequence = ((previous?.sequence ?: 0L) as Long) + 1L
      announcement = [announcementSequence: sequence, previousAnnouncementAt: previous?.at]
      submissions[priority] = [sequence: sequence, at: createdAt]
      ANNOUNCEMENT_SUBMISSION_BY_DNI.put(dni, submissions)
    }
  }
  Map payload = [
    version: 1,
    channel: 'groupAppRequest',
    groupDni: dni,
    requestId: UUID.randomUUID().toString(),
    epoch: DRIVER_EPOCH,
    sequence: nextSequence,
    createdAt: createdAt,
    command: command,
    args: args ?: [:]
  ]
  payload.putAll(announcement)
  logDebug("Sending parent app request action=${command}, requestId=${payload.requestId}, sourceDni=${payload.groupDni}")
  sendGroupAppRequest(payload)
}

/** Direct call: the app's entry point validates, schedules its own callback and returns. */
void sendGroupAppRequest(Map payload) {
  if(payload == null || parent == null) { return }
  try { parent.groupAppRequest(new LinkedHashMap(payload)) } catch(Exception e) { logWarn("parent.groupAppRequest failed: ${e.message}") }
}

private Map getFavoriteLoadOptionsFromPlayMode(String playMode) {
  String normalizedPlayMode = playMode != null ? playMode.toUpperCase() : 'NORMAL'
  String repeatMode = 'off'
  String shuffleMode = 'off'

  switch(normalizedPlayMode) {
    case 'REPEAT_ALL':
      repeatMode = 'repeat all'
      break
    case 'REPEAT_ONE':
      repeatMode = 'repeat one'
      break
    case 'SHUFFLE_NOREPEAT':
      shuffleMode = 'on'
      break
    case 'SHUFFLE':
      repeatMode = 'repeat all'
      shuffleMode = 'on'
      break
    case 'SHUFFLE_REPEAT_ONE':
      repeatMode = 'repeat one'
      shuffleMode = 'on'
      break
    case 'NORMAL':
      break
    default:
      logWarn("Unknown favorite play mode '${playMode}', defaulting to NORMAL")
  }

  return [
    repeatMode: repeatMode,
    queueMode: 'replace',
    shuffleMode: shuffleMode,
    autoPlay: 'true',
    crossfadeMode: 'on'
  ]
}


String getCurrentTTSVoice() {
  return cachedTTSDefaultVoice != null ? cachedTTSDefaultVoice : 'Matthew'
}

List<String> getCachedTTSVoiceNames() {
  if(cachedTTSVoiceNames != null && cachedTTSVoiceNames.size() > 0) { return cachedTTSVoiceNames }
  return ['Matthew']
}

void updateTTSVoiceCache(List<String> voiceNames, String defaultVoice) {
  cachedTTSVoiceNames = voiceNames
  cachedTTSDefaultVoice = defaultVoice
  logDebug("TTS voice cache updated: ${voiceNames?.size()} voices, default: ${defaultVoice}")
}


void initialize() {
  clearPendingCommandsForInitialization()
  migrateLegacyRuntimeState()
  pruneOrphanedGroupPersistence()
  resetPendingStatePublicationForInitialization()
  removeStaleGroupStates()
  applyInitializationDefaults()
  // Initialize volume/mute state from coordinator
  runIn(5, 'refresh')
}

/** Clear stale group-device publication work; refresh repopulates authoritative state. */
void resetPendingStatePublicationForInitialization() {
  logDebug("Cleared stale group state-publication state for ${device.getDeviceNetworkId()}")
}

void applyInitializationDefaults() {
  if(settings.chimeBeforeStandardPriorityTTS == null) {
    settings.chimeBeforeStandardPriorityTTS = settings.chimeBeforeTTS != null ? settings.chimeBeforeTTS : false
  }
  if(settings.chimeBeforeHighPriorityTTS == null) { settings.chimeBeforeHighPriorityTTS = false }
  if(settings.onlyUpdateWhenActive == null) { settings.onlyUpdateWhenActive = true }
  if(settings.resetAttributesWhenInactive == null) { settings.resetAttributesWhenInactive = true }
  if(settings.enableTrackPositionUpdates == null) { settings.enableTrackPositionUpdates = false }
}

/** Clear work owned by this group only at an explicit device initialization. */
void clearPendingCommandsForInitialization() {
  // The command queue used to live in state. Clear that persisted form before
  // migrateLegacyRuntimeState() copies old keys into runtimeState.
  ['pendingGroupCommands', 'activeGroupCommandRequest', 'groupCommandSequence'].each { String key ->
    state.remove(key)
    runtimeState.remove(key)
  }
  unschedule('drainGroupCommandQueue')
  unschedule('publishGroupPreferenceSnapshot')
  unschedule('retryActiveGroupCommandRequest')
  unschedule('groupDeviceVolumeFadeStep')
  String dni = device.getDeviceNetworkId()
  groupDeviceVolumeFadeState.remove(dni)
  lastGroupDeviceVolumeFadeCallTime.remove(dni)
  unschedule('purgeParentGroupCommandsAfterInitialization')
  purgeParentGroupCommandsAfterInitialization(dni)
  logDebug("Cleared pending group commands for initialization (${dni})")
}

/** Tell the parent to drop this group's pending work; the app clears it and returns. */
void purgeParentGroupCommandsAfterInitialization(String dni) {
  if(!dni || dni != device.getDeviceNetworkId()?.toString() || parent == null) { return }
  try {
    Map payload = [version: 1, channel: 'groupAppRequest', action: 'initializationPurge',
      groupDni: dni, createdAt: now(), requestId: UUID.randomUUID().toString()]
    parent.groupAppRequest(payload)
    logDebug("Parent app initialization purge delivered, sourceDni=${dni}, requestId=${payload.requestId}")
  } catch(Exception e) {
    logWarn("Parent app initialization purge event failed for ${dni}: ${e.message}")
  }
}

void installed() {
  initialize()
  sendGroupPreferencesToParent()
}

void updated() {
  initialize()
  configure()
  runInMillis(1, 'refresh', [overwrite: true])
  sendGroupPreferencesToParent()
}

/** Send the app-required settings to the parent. */
void sendGroupPreferencesToParent() {
  String dni = device?.getDeviceNetworkId()?.toString()
  if(!dni) { return }
  Map<String, Object> preferences = [
    chimeBeforeStandardPriorityTTS: getChimeBeforeStandardPriorityTTSSetting(),
    chimeBeforeHighPriorityTTS: getChimeBeforeHighPriorityTTSSetting(),
    disableAlbumArtEvents: getDisableAlbumArtEvents(),
    enableTrackPositionUpdates: getEnableTrackPositionUpdates(),
    onlyUpdateWhenActive: getOnlyUpdateWhenActiveSetting(),
    resetAttributesWhenInactive: getResetAttributesWhenInactiveSetting(),
    useProportionalVolume: getUseProportionalVolumeSetting(),
    controlUngroupedIndividually: getControlUngroupedIndividuallySetting()
  ]
  try {
    parent.groupPreferencesUpdated([deviceDni: dni, preferences: preferences])
  } catch(Exception e) {
    logWarn("Could not send group preference snapshot to parent for ${dni}: ${e.message}")
  }
}

void uninstalled() {
  unschedule()
  String dni = device.getDeviceNetworkId()
  runtimeStateByDni.remove(dni)
  groupDeviceVolumeFadeState.remove(dni)
  lastGroupDeviceVolumeFadeCallTime.remove(dni)
}

void configure() {
  migrateLegacyRuntimeState()
  pruneOrphanedGroupPersistence()
  removeStaleGroupStates()
}

ConcurrentHashMap<String, Object> getRuntimeState() {
  String dni = device?.getDeviceNetworkId()
  if(!dni) { return new ConcurrentHashMap<String, Object>() }
  ConcurrentHashMap<String, Object> runtime = runtimeStateByDni.get(dni)
  if(runtime != null) { return runtime }
  ConcurrentHashMap<String, Object> created = new ConcurrentHashMap<String, Object>()
  ConcurrentHashMap<String, Object> existing = runtimeStateByDni.putIfAbsent(dni, created)
  return existing ?: created
}

void migrateLegacyRuntimeState() {
  Map<String, Object> legacy = [:]
  try {
    legacy.putAll(state as Map<String, Object>)
  } catch(Exception e) {
    logWarn("Could not read legacy group device state for migration: ${e.message}")
    return
  }
  ConcurrentHashMap<String, Object> runtime = getRuntimeState()
  legacy.each { String key, Object value ->
    if(value != null) { runtime.putIfAbsent(key, value) }
  }
  state.clear()
}
void on() {
  Map args = getGroupCommandSettings()
  args.groupingMode = GROUPING_MODE_EXPLICIT
  requestGroupCommand('on', args)
}
void off() {
  Map args = getGroupCommandSettings()
  args.stopCoordinatorOnOff = getStopCoordinatorOnOffSetting()
  requestGroupCommand('off', args)
}
void setState(String stateName, String stateValue) {
  if(stateValue == null) { runtimeState.remove(stateName) }
  else { runtimeState[stateName] = stateValue }
}
void clearState() { runtimeState.clear() }
void playText(String text, Object volume = null) {
  devicePlayText(text, normalizeLegacyOptionalPlaybackVolume(volume), null, 'playText')
}

void playTextAndRestore(String text, Object volume = null) {
  devicePlayText(text, normalizeLegacyOptionalPlaybackVolume(volume), null, 'playTextAndRestore')
}

void playTextAndResume(String text, Object volume = null) {
  devicePlayText(text, normalizeLegacyOptionalPlaybackVolume(volume), null, 'playTextAndResume')
}

void speak(String text, Object volume = null, String voice = null) {
  devicePlayText(text, normalizeLegacyOptionalPlaybackVolume(volume), voice, 'speak')
}

void speakNoRestore(String text, Object volume = null, String voice = null) {
  devicePlayTextNoRestore(text, normalizeLegacyOptionalPlaybackVolume(volume), voice)
}

@CompileStatic
BigDecimal coerceVolume(Object volume) {
  if(volume == null) { return null }
  if(volume instanceof BigDecimal) { return (BigDecimal) volume }
  if(volume instanceof Number) { return new BigDecimal(((Number) volume).toString()) }
  if(volume instanceof CharSequence) {
    String asString = volume.toString().trim()
    if(asString == '') { return null }
    try { return new BigDecimal(asString) }
    catch(NumberFormatException e) {
      logWarn("Could not parse volume '${asString}'; ignoring.")
      return null
    }
  }
  logWarn("Unsupported volume value '${volume}'; ignoring.")
  return null
}

/** Optional group playback volume compatibility: zero means omitted; -1 is passed through for explicit zero. */
@CompileStatic
BigDecimal normalizeLegacyOptionalPlaybackVolume(Object volume) {
  BigDecimal normalized = coerceVolume(volume)
  if(normalized != null && normalized.compareTo(BigDecimal.ZERO) == 0) { return null }
  return normalized
}

void devicePlayText(String text, BigDecimal volume = null, String voice = null, String sourceCommand = 'speak') {
  if(!text) {
    logWarn('No text provided to play')
    return
  }
  try {
    Map ttsMap = (Map)textToSpeech(text, voice)
    if(!ttsMap || !ttsMap.uri) {
      logWarn('Failed to generate TTS URI')
      return
    }
    String correlationId = UUID.randomUUID().toString()
    requestGroupCommand('playAudioClip', [uri: ttsMap.uri as String, volume: volume?.toString(),
      correlationId: correlationId, duration: ttsMap.duration,
      sourceCommand: sourceCommand ?: 'speak',
      isTts: true,
      chimeBeforeStandardPriorityTTS: getChimeBeforeStandardPriorityTTSSetting()])
  } catch (Exception e) {
    logError("Error playing text: ${e.message}")
  }
}

// Group announcements use the same synchronized clip path regardless of the
// AudioNotification command variant, so every member starts together.
void devicePlayTextNoRestore(String text, BigDecimal volume = null, String voice = null) {
  devicePlayText(text, volume, voice, 'speak')
}

void playHighPriorityTTS(String text, Object volume = null, String voice = null) {
  if(!text) {
    logWarn('No text provided to play')
    return
  }
  try {
    Map ttsMap = (Map)textToSpeech(text, voice)
    if(!ttsMap || !ttsMap.uri) {
      logWarn('Failed to generate TTS URI')
      return
    }
    String correlationId = UUID.randomUUID().toString()
    BigDecimal normalizedVolume = normalizeLegacyOptionalPlaybackVolume(volume)
    requestGroupCommand('playHighPriorityTrack', [uri: ttsMap.uri as String, volume: normalizedVolume?.toString(),
      correlationId: correlationId, duration: ttsMap.duration,
      sourceCommand: 'playHighPriorityTTS',
      isTts: true,
      chimeBeforeHighPriorityTTS: getChimeBeforeHighPriorityTTSSetting()])
  } catch (Exception e) {
    logError("Error playing high priority TTS: ${e.message}")
  }
}

void playHighPriorityTrack(String uri, Object volume = null) {
  if(!uri) {
    logWarn('No URI provided to play')
    return
  }
  requestGroupCommand('playHighPriorityTrack', [uri: uri,
    volume: normalizeLegacyOptionalPlaybackVolume(volume)?.toString(),
    sourceCommand: 'playHighPriorityTrack'])
}

void playTrackAndRestore(String uri, Object volume = null) {
  playTrackWithSynchronizedClip(uri, volume, 'playTrackAndRestore')
}

void playTrackAndResume(String uri, Object volume = null) {
  playTrackWithSynchronizedClip(uri, volume, 'playTrackAndResume')
}

private void playTrackWithSynchronizedClip(String uri, Object volume, String sourceCommand = 'playTrackAndRestore') {
  if(!uri) {
    logWarn('No URI provided to play')
    return
  }
  requestGroupCommand('playAudioClip', [uri: uri, volume: normalizeLegacyOptionalPlaybackVolume(volume)?.toString(),
    correlationId: UUID.randomUUID().toString(), sourceCommand: sourceCommand])
}

void enqueueLowPriorityTrack(String uri, Object volume = null) {
  if(!uri) {
    logWarn('No URI provided to enqueue')
    return
  }
  requestGroupCommand('enqueueLowPriorityTrack', [uri: uri,
    volume: normalizeLegacyOptionalPlaybackVolume(volume)?.toString(),
    sourceCommand: 'enqueueLowPriorityTrack'])
}

void joinPlayersToCoordinator() {
  List<String> followers = getAllFollowersInGroupDevice()
  if(!followers) {
    logWarn('No followers found to join to coordinator')
    return
  }
  requestGroupCommand('joinPlayersToCoordinator', [groupingMode: GROUPING_MODE_ADDITIVE])
}

/** Add one player to this group's coordinator without regrouping its roster. */
void addPlayerToGroup(String playerIdentifier) {
  String identifier = playerIdentifier?.trim()
  if(!identifier) {
    logWarn('Cannot add player to group without a player identifier')
    return
  }
  requestGroupCommand('addPlayerToGroup', [playerIdentifier: identifier])
}

void removePlayersFromCoordinator() {
  List<String> allFollowerIds = getAllFollowersInGroupDevice()
  if(!allFollowerIds) {
    logDebug('No followers to remove from coordinator')
    return
  }
  requestGroupCommand('removePlayersFromCoordinator')
}

void groupPlayers() {
  List<String> allPlayers = getAllPlayersInGroupDevice()
  if(!allPlayers) {
    logWarn('No players found to group')
    return
  }
  // Exact grouping is owned by the parent app's operation coordinator. Keeping
  // the mode in the request means this command cannot accidentally take the
  // additive join path when the current group contains extra players.
  requestGroupCommand('groupPlayers', [groupingMode: GROUPING_MODE_EXPLICIT])
}

void ungroupPlayers() {
  List<String> allFollowerIds = getAllFollowersInGroupDevice()
  if(!allFollowerIds) {
    logDebug('No followers to ungroup')
    return
  }
  requestGroupCommand('ungroupPlayers')
}

void evictUnlistedPlayers() {
  List<String> allPlayers = getAllPlayersInGroupDevice()
  if(!allPlayers) {
    logWarn('No players found to manage')
    return
  }
  requestGroupCommand('evictUnlistedPlayers', [
    groupingMode: GROUPING_MODE_EXPLICIT,
    evictUnlistedOnly: true
  ])
}

// =============================================================================
// Getters and Setters
// =============================================================================
String getCoordinatorId() {
  return this.device.getDataValue('groupCoordinatorId')
}

List<String> getAllPlayersInGroupDevice() {
  String coordinatorId = this.device.getDataValue('groupCoordinatorId')
  String playerIdsStr = this.device.getDataValue('playerIds')

  List<String> players = []
  if(coordinatorId) {
    players.add(coordinatorId)
  }
  if(playerIdsStr) {
    players.addAll(splitTokens(playerIdsStr, ','))
  }
  return players
}

List<String> getAllFollowersInGroupDevice() {
  String playerIdsStr = this.device.getDataValue('playerIds')
  if(!playerIdsStr) {
    return []
  }
  return splitTokens(playerIdsStr, ',')
}

// Player lookup and command dispatch are owned by the parent app. The group
// driver only publishes asynchronous requests and applies local state.

// =============================================================================
// AudioVolume Capability Implementation
// =============================================================================

/**
 * Set volume level (0-100)
 * Behavior depends on settings and whether speakers are grouped in Sonos:
 *
 * When GROUPED in Sonos:
 *   - useProportionalVolume ON: Uses Sonos group volume API (maintains relative ratios)
 *   - useProportionalVolume OFF: Sets same volume on each speaker directly
 *
 * When NOT GROUPED in Sonos:
 *   - controlUngroupedIndividually ON: Sets volume on each speaker
 *   - controlUngroupedIndividually OFF: Only controls the coordinator
 */
void setVolume(BigDecimal level, BigDecimal duration = null) {
  if(level == null) {
    logWarn('No volume level provided')
    return
  }
  String deviceId = device.getDeviceNetworkId()
  Integer targetVolume = Math.max(0, Math.min(100, level.intValue()))

  // If no fade duration, use immediate volume set
  if(duration == null || duration <= 0) {
    cancelGroupDeviceVolumeFade()
    setVolumeImmediate(targetVolume)
    return
  }

  // Rapid-call detection: if an external app is managing the fade by calling setVolume in a loop
  Long now = now()
  Long lastCall = lastGroupDeviceVolumeFadeCallTime.put(deviceId, now)
  if(lastCall != null && (now - lastCall) < 2000) {
    logDebug("Rapid setVolume calls detected (${now - lastCall}ms apart) — setting volume directly to ${targetVolume}")
    cancelGroupDeviceVolumeFade()
    setVolumeImmediate(targetVolume)
    return
  }

  Integer currentVolume = (this.device.currentValue('volume', true) as Integer) ?: 0
  Integer delta = Math.abs(targetVolume - currentVolume)
  if(delta == 0) {
    cancelGroupDeviceVolumeFade()
    return
  }
  Integer durationSeconds = duration as Integer

  // If duration too short or delta too small, just send a single command
  if(durationSeconds < 2 || delta <= 1) {
    cancelGroupDeviceVolumeFade()
    setVolumeImmediate(targetVolume)
    return
  }

  // Calculate step interval: at least 1 second between commands
  Integer steps = Math.min(delta, durationSeconds)
  Integer intervalMs = (Integer)((durationSeconds * 1000) / steps)
  if(intervalMs < 1000) { intervalMs = 1000 }
  steps = (Integer)(durationSeconds * 1000 / intervalMs)
  if(steps < 1) { steps = 1 }
  BigDecimal volumeStep = (BigDecimal)(targetVolume - currentVolume) / steps

  // Cancel any existing fade and start new one. The device runs unlocked (singleThreaded: false), so fade
  // transitions are serialized on the fade map and every step carries the generation it was scheduled for.
  synchronized(groupDeviceVolumeFadeState) {
    cancelGroupDeviceVolumeFade()
    // Hubitat's sandbox rejects System.nanoTime(); a UUID is unique per fade and needs no clock.
    String generation = UUID.randomUUID().toString()
    Map fadeState = [
      targetVolume: targetVolume,
      startVolume: currentVolume,
      volumeStep: volumeStep,
      currentStep: 0,
      totalSteps: steps,
      intervalMs: intervalMs,
      generation: generation
    ]
    groupDeviceVolumeFadeState.put(deviceId, fadeState)
    logDebug("Starting volume fade from ${currentVolume} to ${targetVolume} over ${durationSeconds}s (${steps} steps, ${intervalMs}ms interval)")
    runInMillis(intervalMs, 'groupDeviceVolumeFadeStep', [overwrite: true, data: [generation: generation]])
  }
}

/**
 * Internal: set volume immediately without fade (original setVolume logic)
 */
private void setVolumeImmediate(Integer volumeLevel) {
  logDebug("setVolumeImmediate(${volumeLevel}) - useProportional: ${getUseProportionalVolumeSetting()}, controlIndividually: ${getControlUngroupedIndividuallySetting()}")
  requestGroupCommand('setVolume', [
    level: volumeLevel,
    useProportionalVolume: getUseProportionalVolumeSetting(),
    controlUngroupedIndividually: getControlUngroupedIndividuallySetting()
  ])
}

void groupDeviceVolumeFadeStep(Map data = [:]) {
  String deviceId = device.getDeviceNetworkId()
  // The generation check, the volume dispatch and the reschedule are one critical section with cancel and
  // start, so a step that was already running when a fade was cancelled can neither send a volume nor put
  // the fade back.
  synchronized(groupDeviceVolumeFadeState) {
    Map fadeState = groupDeviceVolumeFadeState.get(deviceId)
    if(fadeState == null || fadeState.generation != data?.generation) { return }
    Integer currentStep = (fadeState.currentStep as Integer) + 1
    Integer totalSteps = fadeState.totalSteps as Integer
    Integer targetVolume = fadeState.targetVolume as Integer
    if(currentStep >= totalSteps) {
      groupDeviceVolumeFadeState.remove(deviceId)
      lastGroupDeviceVolumeFadeCallTime.remove(deviceId)
      setVolumeImmediate(targetVolume)
      logDebug("Volume fade complete: volume set to ${targetVolume}")
      return
    }
    Integer startVolume = fadeState.startVolume as Integer
    BigDecimal volumeStep = fadeState.volumeStep as BigDecimal
    Integer newVolume = Math.round(startVolume + (volumeStep * currentStep)) as Integer
    newVolume = Math.max(0, Math.min(100, newVolume))
    fadeState.currentStep = currentStep
    groupDeviceVolumeFadeState.put(deviceId, fadeState)
    setVolumeImmediate(newVolume)
    Integer intervalMs = fadeState.intervalMs as Integer
    runInMillis(intervalMs, 'groupDeviceVolumeFadeStep', [overwrite: true, data: [generation: fadeState.generation]])
  }
}

void cancelGroupDeviceVolumeFade() {
  String deviceId = device.getDeviceNetworkId()
  synchronized(groupDeviceVolumeFadeState) {
    groupDeviceVolumeFadeState.remove(deviceId)
    unschedule('groupDeviceVolumeFadeStep')
  }
}

/**
 * Increase volume
 */
void volumeUp() {
  requestGroupCommand('volumeUp', getGroupCommandSettings())
}

/**
 * Decrease volume
 */
void volumeDown() {
  requestGroupCommand('volumeDown', getGroupCommandSettings())
}

/**
 * Mute all players in the group
 */
void mute() {
  requestGroupCommand('mute', getGroupCommandSettings())
}

/**
 * Unmute all players in the group
 */
void unmute() {
  requestGroupCommand('unmute', getGroupCommandSettings())
}

// =============================================================================
// State Management
// =============================================================================

/**
 * Refresh volume/mute state
 * Uses Sonos group volume when speakers are grouped AND proportional volume is enabled,
 * otherwise calculates average from individual player volumes
 */
void refresh() {
  migrateLegacyRuntimeState()
  requestGroupCommand('refresh', getGroupCommandSettings())
}

// =============================================================================
// MusicPlayer Capability Implementation
// =============================================================================

/**
 * Play - forwards to coordinator
 */
void play() {
  requestGroupCommand('play')
}

/**
 * Pause - forwards to coordinator
 */
void pause() {
  requestGroupCommand('pause')
}

/**
 * Stop - forwards to coordinator
 */
void stop() {
  requestGroupCommand('stop')
}

/**
 * Next track - forwards to coordinator
 */
void nextTrack() {
  requestGroupCommand('nextTrack')
}

/**
 * Previous track - forwards to coordinator
 */
void previousTrack() {
  requestGroupCommand('previousTrack')
}

/**
 * Set level (same as setVolume for MusicPlayer compatibility)
 * Supports optional duration parameter for volume fade (seconds)
 */
void setLevel(BigDecimal level, BigDecimal duration = null) {
  setVolume(level, duration)
}

/**
 * Set the group volume to zero without requiring a numeric command argument.
 * Hubitat's built-in AudioVolume control may reject zero in its UI even though
 * the capability range is 0-100.
 */
void setVolumeZero() {
  setVolume(0G)
}

/**
 * Play track - forwards to coordinator
 */
void playTrack(String uri, Object volume = null) {
  if(!uri) {
    logWarn('No URI provided to play')
    return
  }
  requestGroupCommand('playTrack', [uri: uri,
    volume: normalizeLegacyOptionalPlaybackVolume(volume)?.toString(),
    sourceCommand: 'playTrack'])
}

/**
 * Set track - forwards to coordinator
 */
void setTrack(String uri) {
  if(!uri) {
    logWarn('No URI provided to set')
    return
  }
  requestGroupCommand('setTrack', [uri: uri])
}

// =============================================================================
// Playback Control Commands
// =============================================================================

/**
 * Set repeat mode
 */
void setRepeatMode(String mode) {
  requestGroupCommand('setRepeatMode', [mode: mode])
}

/**
 * Repeat one track
 */
void repeatOne() {
  requestGroupCommand('repeatOne')
}

/**
 * Repeat all tracks
 */
void repeatAll() {
  requestGroupCommand('repeatAll')
}

/**
 * Disable repeat
 */
void repeatNone() {
  requestGroupCommand('repeatNone')
}

/**
 * Set shuffle mode
 */
void setShuffle(String mode) {
  requestGroupCommand('setShuffle', [mode: mode])
}

/**
 * Enable shuffle
 */
void shuffleOn() {
  requestGroupCommand('shuffleOn')
}

/**
 * Disable shuffle
 */
void shuffleOff() {
  requestGroupCommand('shuffleOff')
}

/**
 * Set crossfade mode
 */
void setCrossfade(String mode) {
  requestGroupCommand('setCrossfade', [mode: mode])
}

/**
 * Enable crossfade
 */
void enableCrossfade() {
  requestGroupCommand('enableCrossfade')
}

/**
 * Disable crossfade
 */
void disableCrossfade() {
  requestGroupCommand('disableCrossfade')
}

/**
 * Get list of favorites
 */
void getFavorites() {
  requestGroupCommand('getFavorites')
}

/**
 * Load a favorite by ID
 */
void loadFavorite(String favoriteId = null) {
  requestGroupCommand('loadFavorite', [favoriteId: favoriteId])
}

/**
 * Load a favorite with full options
 */
void loadFavoriteFull(String favoriteId, String playMode = 'NORMAL', BigDecimal startTrack = 1, BigDecimal startTime = 0) {
  if(!favoriteId) {
    logWarn('No favorite ID provided')
    return
  }
  if((startTrack != null && startTrack.compareTo(BigDecimal.ONE) != 0) || (startTime != null && startTime.compareTo(BigDecimal.ZERO) != 0)) {
    logWarn("Group favorite load ignores startTrack/startTime; using play mode '${playMode}' only")
  }
  Map options = getFavoriteLoadOptionsFromPlayMode(playMode)
  requestGroupCommand('loadFavoriteFull', [
    favoriteId: favoriteId,
    repeatMode: options.repeatMode as String,
    queueMode: options.queueMode as String,
    shuffleMode: options.shuffleMode as String,
    autoPlay: options.autoPlay as String,
    crossfadeMode: options.crossfadeMode as String
  ])
}

/**
 * Get playlists
 */
void getPlaylists() {
  requestGroupCommand('getPlaylists')
}

/**
 * Load a playlist by ID
 */
void loadPlaylist(String playlistId = null) {
  requestGroupCommand('loadPlaylist', [playlistId: playlistId])
}

/**
 * Load a playlist with full options
 */
void loadPlaylistFull(String playlistId, String repeatMode = 'repeat all', String queueMode = 'replace', String shuffleMode = 'off', String autoPlay = 'true', String crossfadeMode = 'on') {
  if(!playlistId) {
    logWarn('No playlist ID provided')
    return
  }
  requestGroupCommand('loadPlaylistFull', [
    playlistId: playlistId,
    repeatMode: repeatMode,
    queueMode: queueMode,
    shuffleMode: shuffleMode,
    autoPlay: autoPlay,
    crossfadeMode: crossfadeMode
  ])
}

/** Split using the same character-delimiter and empty-token rules as Groovy tokenize(). */
List<String> splitTokens(String value, String delimiters) {
  if(value == null || value.isEmpty()) { return [] }
  String[] parts = StringUtils.split(value, delimiters)
  return parts == null ? [] : parts.toList()
}
