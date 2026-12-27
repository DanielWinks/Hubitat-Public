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

import com.hubitat.app.ChildDeviceWrapper
import com.hubitat.app.DeviceWrapper
import com.hubitat.app.exception.UnknownDeviceTypeException
import com.hubitat.hub.domain.Event
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.CompileStatic
import groovy.transform.Field
import groovy.util.XmlSlurper
import groovy.util.slurpersupport.GPathResult
import hubitat.scheduling.AsyncResponse
import hubitat.device.HubResponse
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.Duration
import java.time.format.DateTimeFormatter
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.net.URLDecoder
import java.util.Collections
import java.util.TreeSet
import java.util.UUID
import java.time.Clock
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.time.Instant
import org.apache.commons.lang3.StringEscapeUtils
import org.apache.commons.lang3.StringUtils
import org.apache.commons.lang3.math.NumberUtils
import java.util.Locale

@Field static final List<Integer> ANNOUNCEMENT_RESTORE_RETRY_DELAYS = [1, 2].asImmutable()
@Field static final DateTimeFormatter SID_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern('yyyy-MMM-dd h:mm:ss a', Locale.ENGLISH)

// =============================================================================
// General Helpers
// =============================================================================
// The shared utilities library is intentionally not included in this driver.
// Keep the small timestamp formatter needed by the legacy SID visibility path
// local so the standalone driver has the same behavior after publication.
String formatEpoch(Long epochSeconds) {
  ZoneId zoneId = location?.timeZone ? ZoneId.of(location.timeZone.ID) : ZoneId.systemDefault()
  return Instant.ofEpochSecond(epochSeconds).atZone(zoneId).format(SID_TIMESTAMP_FORMATTER)
}

// Disabled attributes need clearing only when stale. A hub load refusal must not
// prevent subscription setup, and a preference reset is not a real track change.
void clearDisabledAttribute(String name, Object resetValue) {
  Object current = device.currentValue(name)
  if(current == null || current == resetValue || current.toString() == resetValue.toString()) { return }
  try {
    device.sendEvent(name: name, value: resetValue)
  } catch(Exception e) {
    if(!e.toString().contains('LimitExceededException') && !e.message?.contains('excessive hub load')) { throw e }
    logDebug("Hub refused to clear disabled attribute ${name} during player setup")
  }
}

void clearDisabledTrackAttributes() {
  if(getDisableTrackDataEvents()) { clearDisabledAttribute('trackData', '{}') }
  if(getDisableArtistAlbumTrackEvents()) {
    ['currentArtistName', 'currentAlbumName', 'currentTrackName', 'nextArtistName', 'nextAlbumName', 'nextTrackName'].each { String name ->
      clearDisabledAttribute(name, 'Not Available')
    }
    clearDisabledAttribute('currentTrackNumber', 0)
  }
}

/** Split using the same character-delimiter and empty-token rules as Groovy tokenize(). */
List<String> splitTokens(String value, String delimiters) {
  if(value == null || value.isEmpty()) { return [] }
  String[] parts = StringUtils.split(value, delimiters)
  return parts == null ? [] : parts.toList()
}

// textToSpeech() returns duration as a String on some TTS providers, so a raw
// `duration > 0` on the Map value invokes String.compareTo(Integer) and throws
// "Integer cannot be cast to String". Always coerce via coerceClipDuration() first.
private Integer coerceClipDuration(Object raw) {
  if(raw == null) { return null }
  if(raw instanceof Number) { return ((Number) raw).intValue() }
  try { return new BigDecimal(raw.toString().trim()).intValue() }
  catch(NumberFormatException ignored) { return null }
  catch(ArithmeticException ignored) { return null }
}

private Integer parseSonosDurationSeconds(String rawDuration) {
  if(!rawDuration || !(rawDuration ==~ /\d{1,}:\d{2}:\d{2}/)) { return null }
  try {
    List<String> parts = rawDuration.split(':') as List<String>
    return (NumberUtils.toInt(parts[0]) * 3600) + (NumberUtils.toInt(parts[1]) * 60) + NumberUtils.toInt(parts[2])
  } catch(Exception ignored) { return null }
}

// =============================================================================
// End General Helpers
// =============================================================================

// =============================================================================
// Hubitat Helpers
// =============================================================================
ZoneId hubZoneId() {
  return location?.timeZone ? ZoneId.of(location.timeZone.ID) : ZoneId.systemDefault()
}

Clock hubClock() {
  return Clock.system(hubZoneId())
}

Instant hubNowInstant() {
  return hubClock().instant()
}

JsonSlurper getSharedJsonSlurper() {
  String dni = device?.getDeviceNetworkId()?.toString()
  if(dni) {
    return jsonSlurpers.computeIfAbsent(dni, { String ignored -> new JsonSlurper() } as java.util.function.Function<String, JsonSlurper>)
  }
  return jsonSlurpers.computeIfAbsent('__shared__', { String ignored -> new JsonSlurper() } as java.util.function.Function<String, JsonSlurper>)
}
// Hubitat exposes asynchttpPost and state as script bindings rather than
// statically declared methods/properties. Keep that dynamic boundary narrow so
// callers can retain CompileStatic checking for their data transformations.
void postAsyncHttp(String callback, Map params, Map data = null) {
  if(data == null) {
    asynchttpPost(callback, params)
  } else {
    asynchttpPost(callback, params, data)
  }
}

void setDriverStateValue(String key, Object value) {
  runtimeState[key] = value
}

Object getDriverStateValue(String key) {
  return runtimeState[key]
}

Object removeDriverStateValue(String key) {
  return runtimeState.remove(key)
}
// =============================================================================
// Preference Getters And Passthrough Renames For Clarity
// =============================================================================
Boolean getDisableTrackDataEvents() { return settings.disableTrackDataEvents != null ? settings.disableTrackDataEvents : true }
Boolean getEnableTrackPositionUpdates() { return settings.enableTrackPositionUpdates != null ? settings.enableTrackPositionUpdates : false }
Boolean getIncludeTrackDataMetaData() { return settings.includeTrackDataMetaData != null ? settings.includeTrackDataMetaData : false }
Integer getVolumeAdjustAmountLow() { return settings.volumeAdjustAmountLow != null ? settings.volumeAdjustAmountLow as Integer : 5 }
Integer getVolumeAdjustAmountMid() { return settings.volumeAdjustAmountMid != null ? settings.volumeAdjustAmountMid as Integer : 5 }
Integer getVolumeAdjustAmount() { return settings.volumeAdjustAmount != null ? settings.volumeAdjustAmount as Integer : 5 }
Integer getTTSBoostAmount() { return settings.ttsBoostAmount != null ? settings.ttsBoostAmount as Integer : 10 }
Boolean getDisableArtistAlbumTrackEvents() { return settings.disableArtistAlbumTrackEvents != null ? settings.disableArtistAlbumTrackEvents : false }
Boolean getDisableAlbumArtEvents() { return settings.disableAlbumArtEvents != null ? settings.disableAlbumArtEvents : true }
Boolean getCreateCrossfadeChildDevice() { return settings.createCrossfadeChildDevice != null ? settings.createCrossfadeChildDevice : false }
Boolean getCreateShuffleChildDevice() { return settings.createShuffleChildDevice != null ? settings.createShuffleChildDevice : false }
Boolean getCreateRepeatOneChildDevice() { return settings.createRepeatOneChildDevice != null ? settings.createRepeatOneChildDevice : false }
Boolean getCreateRepeatAllChildDevice() { return settings.createRepeatAllChildDevice != null ? settings.createRepeatAllChildDevice : false }
Boolean getCreateMuteChildDevice() { return settings.createMuteChildDevice != null ? settings.createMuteChildDevice : false }
Boolean getCreateBatteryStatusChildDevice() { return settings.createBatteryStatusChildDevice != null ? settings.createBatteryStatusChildDevice : false }
Boolean getCreateFavoritesChildDevice() { return settings.createFavoritesChildDevice != null ? settings.createFavoritesChildDevice : false }
Boolean getCreatePlaylistChildDevice() { return settings.createPlaylistChildDevice != null ? settings.createPlaylistChildDevice : false }
Boolean getCreateQueueChildDevice() { return settings.createQueueChildDevice != null ? settings.createQueueChildDevice : false }
Boolean getCreateSleepTimerChildDevice() { return settings.createSleepTimerChildDevice != null ? settings.createSleepTimerChildDevice : false }
Boolean getCreateRightChannelChildDevice() { return settings.createRightChannelChildDevice != null ? settings.createRightChannelChildDevice : false }
Boolean getCreateNightModeChildDevice() { return settings.createNightModeChildDevice != null ? settings.createNightModeChildDevice : false }
Boolean getCreateSpeechEnhancementChildDevice() { return settings.createSpeechEnhancementChildDevice != null ? settings.createSpeechEnhancementChildDevice : false }
Boolean getChimeBeforeStandardPriorityTTS() {
  if(settings.chimeBeforeStandardPriorityTTS != null) { return settings.chimeBeforeStandardPriorityTTS }
  return settings.chimeBeforeTTS != null ? settings.chimeBeforeTTS : false
}
Boolean getChimeBeforeHighPriorityTTS() { return settings.chimeBeforeHighPriorityTTS != null ? settings.chimeBeforeHighPriorityTTS : false }
// Retain the legacy setting for existing direct-player commands. Group
// announcements use the parent app's single group policy instead.
Boolean getEnableAirPlayUnmuteVolumeFix() { return settings.enableAirPlayUnmuteVolumeFix != null ? settings.enableAirPlayUnmuteVolumeFix : true }

@CompileStatic
Boolean processBatteryStatusChildDeviceMessages() {return getCreateBatteryStatusChildDevice()}
@CompileStatic
Boolean loadAudioClipOnRightChannel() {return getCreateRightChannelChildDevice()}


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

@CompileStatic
Boolean hasHTPlaybackCapability() {
  if(device != null) {
    String caps = getDeviceDataValue('capabilities')
    return caps != null && caps.contains('HT_PLAYBACK')
  } else {return false}
}

@CompileStatic
Boolean hasAudioClipCapability() {
  if(device != null) {
    String caps = getDeviceDataValue('capabilities')
    return caps != null && caps.contains('AUDIO_CLIP')
  } else {return false}
}

@CompileStatic
Boolean hasLineInCapability() {
  if(device != null) {
    String caps = getDeviceDataValue('capabilities')
    return caps != null && caps.contains('LINE_IN')
  } else { return false }
}
// =============================================================================
// End Preference Getters And Passthrough Renames For Clarity
// =============================================================================

DeviceWrapper getDevice() { return this.device }

LinkedHashMap getDeviceSettings() { return this.settings }

String getDeviceDataValue(String name) {
  if(this.device != null) {
    return this.device.getDataValue(name)
  }
}
void setDeviceDataValue(String name, String value) {
  if(this.device != null) {
    this.device.updateDataValue(name, value)
  }
}

Object getDeviceCurrentStateValue(String name, Boolean skipCache = false) {
  if(this.device != null) {
    return this.device.currentValue(name, skipCache)
  }
}

// =============================================================================
// End Hubitat Helpers
// =============================================================================

// =============================================================================
// Logging
// =============================================================================
// Levels from most to least detailed. Diagnostic logs everything: trace, execution timers and payloads.
@Field static final List<String> LOG_LEVELS = ['diagnostic', 'trace', 'debug', 'info', 'warn', 'error', 'off']
@Field static final Map<String, String> LOG_LEVEL_OPTIONS = [diagnostic: 'Diagnostic', trace: 'Trace', debug: 'Debug',
  info: 'Info', warn: 'Warn', error: 'Error', off: 'Off']
// The parent app's "Override child logging preference", held in memory per device: [level:, executionTimers:,
// upnpPayloads:], or NO_LOGGING_OVERRIDE when the override is off. The app pushes changes; a device that has none
// yet (a reboot or code save emptied the map) asks its parent once.
@Field static final ConcurrentHashMap<String, Map> LOGGING_OVERRIDE_BY_DNI = new ConcurrentHashMap<String, Map>()
@Field static final Map NO_LOGGING_OVERRIDE = Collections.unmodifiableMap([:])

String logPrefix() { return device ? (device.label ?: device.name).toString() : (app ? (app.label ?: app.name).toString() : '') }
// Messages are taken as Object so a GString is only rendered when its level is enabled.
void logError(Object message) { if(loggingEnabled('error')) { log.error("${logPrefix()}: ${message}") } }
void logWarn(Object message) { if(loggingEnabled('warn')) { log.warn("${logPrefix()}: ${message}") } }
void logInfo(Object message) { if(loggingEnabled('info')) { log.info("${logPrefix()}: ${message}") } }
void logDebug(Object message) { if(loggingEnabled('debug')) { log.debug("${logPrefix()}: ${message}") } }
void logTrace(Object message) { if(loggingEnabled('trace')) { log.trace("${logPrefix()}: ${message}") } }
/** The finest detail: per-step breadcrumbs that only Diagnostic shows. */
void logDiagnostic(Object message) { if(loggingEnabled('diagnostic')) { log.trace("${logPrefix()}: [diagnostic] ${message}") } }
void logException(Object message) {
  logError(message)
}
void logException(String context, Exception exception) {
  if(exception == null) {
    logError("${context}: unknown exception")
    return
  }
  List<String> stackFrames = exception.stackTrace?.take(20)?.collect { Object frame -> frame.toString() } ?: []
  String details = "${context}: ${exception.class.name}: ${exception.message ?: '(no message)'}"
  if(!stackFrames.isEmpty()) { details += " | stack=${stackFrames.join(' <- ')}" }
  logException(details)
}

/** Log the payload when payload logging is on; otherwise the short message at debug. */
void logPayloadAtTrace(Object debugMessage, Object payloadMessage) {
  if(upnpPayloadsEnabled()) {
    log.trace("${logPrefix()}: ${payloadMessage}")
  } else {
    logDebug(debugMessage)
  }
}

void logUpnpXmlAtTrace(String serviceType, String dni, String xmlBody) {
  String label = serviceType ?: 'unknown'
  if(!upnpPayloadsEnabled()) {
    logTrace("Received ${label} NOTIFY for ${dni}; XML body omitted; bodyLength=${xmlBody.length()}")
    return
  }
  // Escaped so the Hubitat log page shows the XML instead of rendering it. Hubitat stores a long message whole,
  // so the payload is one entry.
  String escapedXml = StringEscapeUtils.escapeHtml4(xmlBody ?: '')
  log.trace("${logPrefix()}: UPnP ${label} NOTIFY XML; dni=${dni}; length=${xmlBody.length()}; data=${escapedXml}")
}

void logWebSocketSubscriptionPayload(String json) {
  logPayloadAtTrace('Sending Sonos audioClip status subscription; payload omitted', json)
}

/** This device's own logging level preference (the override does not change it). */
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

/** Execution timers log every timed step's duration, at any level. */
Boolean executionTimersEnabled() {
  Map override = loggingOverride()
  if(override != null) { return override.executionTimers == true || override.level == 'diagnostic' }
  return settings.logExecutionTimers == true || getConfiguredLogLevel() == 'diagnostic'
}

/** UPnP and WebSocket payloads are logged whole, at any level. */
Boolean upnpPayloadsEnabled() {
  Map override = loggingOverride()
  if(override != null) { return override.upnpPayloads == true || override.level == 'diagnostic' }
  return settings.logUpnpPayloads == true || getConfiguredLogLevel() == 'diagnostic'
}

/** The active override, or null when the parent's override is off. */
Map loggingOverride() {
  String dni = device?.getDeviceNetworkId()?.toString()
  if(!dni) { return null }
  Map cached = LOGGING_OVERRIDE_BY_DNI.get(dni)
  if(cached == null) {
    cached = fetchLoggingOverride()
    LOGGING_OVERRIDE_BY_DNI.put(dni, cached)
  }
  return cached.isEmpty() ? null : cached
}

/** Ask the parent once per load; any failure means no override, never a retry on every log line. */
Map fetchLoggingOverride() {
  try {
    Object override = parent?.childLoggingOverride()
    return normalizeLoggingOverride(override instanceof Map ? (Map)override : null)
  } catch(Exception ignored) {
    return NO_LOGGING_OVERRIDE
  }
}

Map normalizeLoggingOverride(Map override) {
  if(override == null || override.level == null) { return NO_LOGGING_OVERRIDE }
  return Collections.unmodifiableMap([level: normalizeLogLevel(override.level.toString()),
    executionTimers: override.executionTimers == true, upnpPayloads: override.upnpPayloads == true])
}

/**
 * The parent app sets or clears the logging override. It is held only in memory and never changes this device's
 * own preference. The player passes it on to its own Sonos Advanced child devices.
 */
void setLoggingOverride(Map override) {
  String dni = device?.getDeviceNetworkId()?.toString()
  if(!dni) { return }
  LOGGING_OVERRIDE_BY_DNI.put(dni, normalizeLoggingOverride(override))
  syncDiagnosticState()
  getChildDevices()?.each { child ->
    if(child?.getTypeName()?.toString()?.startsWith('Sonos Advanced')) {
      try { child.setLoggingOverride(override) }
      catch(Exception e) { logDebug("Could not pass the logging override to ${child.getDeviceNetworkId()}: ${e.message}") }
    }
  }
}

/** This player's own children ask here for the override after a reload. Reads memory only. */
Map childLoggingOverride() {
  return loggingOverride() ?: [:]
}

/** Log one timed step's duration when execution timers are on. */
void logExecutionTimer(String name, Long elapsedMs) {
  if(executionTimersEnabled()) { log.debug("${logPrefix()}: [timer] ${name} took ${elapsedMs} ms") }
}

// True at debug and finer: the levels at which the player publishes its live subscription state.
Boolean isDebugLoggingEnabled() {
  return loggingEnabled('debug')
}

String getFormattedLocalTimestamp() {
  return ZonedDateTime.now(hubClock()).format(SID_TIMESTAMP_FORMATTER)
}

// =============================================================================
// Live state published to State Variables at debug and trace
// =============================================================================
@Field static final Integer DIAGNOSTIC_STATE_REFRESH_SECONDS = 60
@Field static final List<String> DIAGNOSTIC_STATE_KEYS = ['subscriptionState', 'lastEventTimes', 'websocketConnection'].asImmutable()
@Field static final List<String> DIAGNOSTIC_EVENT_KEYS = ['lastMrRcEvent', 'lastMrGrcEvent', 'lastZgtEvent', 'lastHtControlEvent', 'lastWebsocketEvent'].asImmutable()

/**
 * The player keeps its subscription and event state in memory. At debug and trace it copies that to State Variables
 * once a minute so it can be read on the device page, from one scheduled execution that nothing else writes those
 * keys from. At info and above it removes them and stops the loop. Call this whenever the log level may have changed.
 */
void syncDiagnosticState() {
  if(isDebugLoggingEnabled()) {
    publishDiagnosticState()
    runIn(DIAGNOSTIC_STATE_REFRESH_SECONDS, 'refreshDiagnosticState', [overwrite: true])
  } else {
    DIAGNOSTIC_STATE_KEYS.each { String key -> state.remove(key) }
    unschedule('refreshDiagnosticState')
  }
}

/** The scheduled tick: publish again and re-arm, or clear and stop if the level has dropped to info or above. */
void refreshDiagnosticState() {
  syncDiagnosticState()
}

void publishDiagnosticState() {
  timedExecution('publishDiagnosticState') { publishDiagnosticStateTimed() }
}

void publishDiagnosticStateTimed() {
  Map<String, Map<String, String>> subscriptions = [:]
  UPNP_SUBSCRIPTION_KEYS.each { String key ->
    String sid = getSid(key)
    if(sid == null) { return }
    Long expiresEpoch = getSubscriptionExpiry(key)
    subscriptions[key] = [sid: sid, expires: expiresEpoch != null ? formatEpoch(expiresEpoch) : 'unknown']
  }
  Map<String, String> lastEvents = [:]
  DIAGNOSTIC_EVENT_KEYS.each { String key ->
    Long epoch = eventTimestamps.get("${getDeviceDNI()}-${key}".toString())
    if(epoch != null && epoch > 0L) { lastEvents[key] = formatEpoch(epoch) }
  }
  state.subscriptionState = subscriptions
  state.lastEventTimes = lastEvents
  state.websocketConnection = [status: getWebSocketStatus()]
}

// =============================================================================
// End Logging
// =============================================================================

// =============================================================================
// UPnP service definitions and SOAP/XML helpers
// =============================================================================
// These local definitions replace the former SMAPILibrary dependency. Service
// action defaults are copied before overrides are applied in each SOAP request.
@Field private final Map AVTransport = [
  service: 'AVTransport',
  serviceType: 'urn:schemas-upnp-org:service:AVTransport:1',
  serviceId: 'urn:upnp-org:serviceId:AVTransport',
  controlURL: '/MediaRenderer/AVTransport/Control',
  eventSubURL: '/MediaRenderer/AVTransport/Event',
  actions: [
    SetAVTransportURI: [
      arguments: [InstanceID: 0, CurrentURI: '', CurrentURIMetaData: '']
    ],
    SetNextAVTransportURI: [
      arguments: [InstanceID: 0, NextURI: '', NextURIMetaData: '']
    ],
    AddURIToQueue: [
      arguments: [InstanceID: 0, EnqueuedURI: '', EnqueuedURIMetaData: '', DesiredFirstTrackNumberEnqueued:0, EnqueueAsNext:true],
      outputs: [NumTracksAdded: '', NewQueueLength: '']
    ],
    AddMultipleURIsToQueue: [
      arguments: [InstanceID: 0, UpdateID: '', NumberOfURIs: '', EnqueuedURIs: '', EnqueuedURIsMetaData: '', ContainerURI: '', ContainerMetaData: '', DesiredFirstTrackNumberEnqueued:0, EnqueueAsNext:false],
      outputs: [NumTracksAdded: '', NewQueueLength: '', NewUpdateID: '']
    ],
    ReorderTracksInQueue: [
      arguments: [InstanceID: 0, StartingIndex: '', NumberOfTracks: '', InsertBefore: '', UpdateID: '']
    ],
    RemoveTrackFromQueue: [
      arguments: [InstanceID: 0, ObjectID: '', UpdateID: '']
    ],
    RemoveTrackRangeFromQueue: [
      arguments: [InstanceID: 0, ObjectID: '', UpdateID: ''],
      outputs: [NewUpdateID: '']
    ],
    RemoveAllTracksFromQueue: [
      arguments: [InstanceID: 0]
    ],
    SaveQueue: [
      arguments: [InstanceID: 0, Title: '', ObjectID: ''],
      outputs: [AssignedObjectID: '']
    ],
    BackupQueue: [
      arguments: [InstanceID: 0]
    ],
    CreateSavedQueue: [
      arguments: [InstanceID: 0, Title: '', EnqueuedURI: '', EnqueuedURIMetaData: ''],
      outputs: [NumTracksAdded: '', NewQueueLength: '', AssignedObjectID: '', NewUpdateID: '']
    ],
    AddURIToSavedQueue: [
      arguments: [InstanceID: 0, ObjectID: '', UpdateID: '', EnqueuedURI: '', EnqueuedURIMetaData: '', AddAtIndex: ''],
      outputs: [NumTracksAdded: '', NewQueueLength: '', NewUpdateID: '']
    ],
    ReorderTracksInSavedQueue: [
      arguments: [InstanceID: 0, ObjectID: '', UpdateID: '', TrackList: '', NewPositionList: ''],
      outputs: [QueueLengthChange: '', NewQueueLength: '', NewUpdateID: '']
    ],
    GetMediaInfo: [
      arguments: [InstanceID: 0],
      outputs: [NrTracks: '', MediaDuration: '', CurrentURI: '', CurrentURIMetaData: '', NextURI: '', NextURIMetaData: '', PlayMedium: '', RecordMedium: '', WriteStatus: '']
    ],
    GetTransportInfo: [
      arguments: [InstanceID: 0],
      outputs: [CurrentTransportState: '', CurrentTransportStatus: '', CurrentSpeed: '']
    ],
    GetPositionInfo: [
      arguments: [InstanceID: 0],
      outputs: [Track: '', TrackDuration: '', TrackMetaData: '', TrackURI: '', RelTime: '', AbsTime: '', RelCount: '', AbsCount: '']
    ],
    GetDeviceCapabilities: [
      arguments: [InstanceID: 0],
      outputs: [PlayMedia: '', RecMedia: '', RecQualityModes: '']
    ],
    GetTransportSettings: [
      arguments: [InstanceID: 0],
      outputs: [PlayMode: '', RecQualityMode: '', CurrentSpeed: '']
    ],
    GetCrossfadeMode: [
      arguments: [InstanceID: 0],
      outputs: [CrossfadeMode: '']
    ],
    Stop: [
      arguments: [InstanceID: 0]
    ],
    Play: [
      arguments: [InstanceID: 0, Speed: 1]
    ],
    Pause: [
      arguments: [InstanceID: 0]
    ],
    Seek: [
      arguments: [InstanceID: 0, Unit: '', Target: '']
    ],
    Next: [
      arguments: [InstanceID: 0]
    ],
    Previous: [
      arguments: [InstanceID: 0]
    ],
    SetPlayMode: [
      arguments: [InstanceID: 0, NewPlayMode: '']
    ],
    SetCrossfadeMode: [
      arguments: [InstanceID: 0, CrossfadeMode: '']
    ],
    GetCurrentTransportActions: [
      arguments: [InstanceID: 0],
      outputs: [Actions: '']
    ],
    BecomeCoordinatorOfStandaloneGroup: [
      arguments: [InstanceID: 0],
      outputs: [DelegatedGroupCoordinatorID: '', NewGroupID: '']
    ],
    DelegateGroupCoordinationTo: [
      arguments: [InstanceID: 0, NewCoordinator: '', RejoinGroup: ''] // RejoinGroup: BOOL
    ],
    BecomeGroupCoordinator: [
      arguments: [
        InstanceID: 0,
        CurrentCoordinator: '',
        CurrentGroupID: '',
        OtherMembers: '',
        TransportSettings: '',
        CurrentURI: '',
        CurrentURIMetaData: '',
        SleepTimerState: '',
        AlarmState: '',
        StreamRestartState: '',
        CurrentQueueTrackList: '',
        CurrentVLIState: ''
      ]
    ],
    BecomeGroupCoordinatorAndSource: [
      arguments: [
        InstanceID: 0,
        CurrentCoordinator: '',
        CurrentGroupID: '',
        OtherMembers: '',
        TransportSettings: '',
        CurrentURI: '',
        CurrentURIMetaData: '',
        SleepTimerState: '',
        AlarmState: '',
        StreamRestartState: '',
        CurrentAVTTrackList: '',
        CurrentQueueTrackList: '',
        CurrentSourceState: '',
        ResumePlayback: ''
      ]
    ],
    ChangeCoordinator: [
      arguments: [InstanceID: 0, CurrentCoordinator: '', NewCoordinator: '', NewTransportSettings: '', CurrentAVTransportURI: '']
    ],
    ChangeTransportSettings: [
      arguments: [InstanceID: 0, NewTransportSettings: '', CurrentAVTransportURI: '']
    ],
    ConfigureSleepTimer: [
      arguments: [InstanceID: 0, NewSleepTimerDuration: '']
    ],
    GetRemainingSleepTimerDuration: [
      arguments: [InstanceID: 0],
      outputs: [RemainingSleepTimerDuration: '', CurrentSleepTimerGeneration: '']
    ],
    RunAlarm: [
      arguments: [InstanceID: 0, AlarmID: '', LoggedStartTime: '', Duration: '', ProgramURI: '', ProgramMetaData: '', PlayMode: '', Volume: '', IncludeLinkedZones: '']
    ],
    StartAutoplay: [
      arguments: [InstanceID: 0, ProgramURI: '', ProgramMetaData: '', Volume: '', IncludeLinkedZones: '', ResetVolumeAfter: '']
    ],
    GetRunningAlarmProperties: [
      arguments: [InstanceID: 0, AlarmID: ''],
      outputs: [GroupID: '', LoggedStartTime: '']
    ],
    SnoozeAlarm: [
      arguments: [InstanceID: 0, Duration: '']
    ],
    EndDirectControlSession: [
      arguments: [InstanceID: 0]
    ]
  ],
  stateVariables: [
    TransportState: ['STOPPED', 'PLAYING', 'PAUSED_PLAYBACK', 'TRANSITIONING'],
    CurrentPlayMode: ['NORMAL', 'REPEAT_ALL', 'REPEAT_ONE', 'SHUFFLE_NOREPEAT', 'SHUFFLE', 'SHUFFLE_REPEAT_ONE'],
    NewPlayMode: ['NORMAL', 'REPEAT_ALL', 'REPEAT_ONE', 'SHUFFLE_NOREPEAT', 'SHUFFLE', 'SHUFFLE_REPEAT_ONE'],
    CurrentCrossfadeMode: [true, false],
    A_ARG_TYPE_SeekMode: [ allowedValueList: [ TRACK_NR: '', REL_TIME: '', TIME_DELTA: '' ]] // <- Seek "Unit": Position in queue (1 indexed), hh:mm:ss for REL_TIME, +/-hh:mm:ss for TIME_DELTA
  ]
]

@Field private final Map ContentDirectory = [
  service: 'ContentDirectory',
  serviceType: 'urn:schemas-upnp-org:service:ContentDirectory:1',
  serviceId: 'urn:upnp-org:serviceId:ContentDirectory',
  controlURL: '/MediaServer/ContentDirectory/Control',
  eventSubURL: '/MediaServer/ContentDirectory/Event',
  actions: [
    Browse: [ arguments: [
        ObjectID: '',
        BrowseFlag: "BrowseDirectChildren",
        Filter: '*',
        StartingIndex: 0,
        RequestedCount: 100,
        SortCriteria: ''
      ]
    ]
  ]
]

@Field private final Map ZoneGroupTopology = [
  service: 'ZoneGroupTopology',
  serviceType: 'urn:schemas-upnp-org:service:ZoneGroupTopology:1',
  serviceId: 'urn:upnp-org:serviceId:ZoneGroupTopology',
  controlURL: '/ZoneGroupTopology/Control',
  eventSubURL: '/ZoneGroupTopology/Event',
  actions: [
    GetZoneGroupState: [arguments: [:], outputs: [ZoneGroupState: '']]
  ]
]

@Field private final Map RenderingControl = [
  service: 'RenderingControl',
  serviceType: 'urn:schemas-upnp-org:service:RenderingControl:1',
  controlURL: '/MediaRenderer/RenderingControl/Control',
  eventSubURL: '/MediaRenderer/RenderingControl/Event',
  actions: [
    GetVolume: [arguments: [InstanceID: 0, Channel: "Master"]],
    GetMute: [arguments: [InstanceID: 0, Channel: "Master"]],
    SetVolume: [arguments: [InstanceID: 0, Channel: "Master", DesiredVolume: 0]],
    SetMute: [arguments: [InstanceID: 0, Channel: "Master", DesiredMute: true]],
    SetRelativeVolume: [arguments: [InstanceID: 0, Channel: "Master", Adjustment: 0]],
    GetBass: [arguments: [InstanceID: 0]],
    GetTreble: [arguments: [InstanceID: 0]],
    SetBass: [arguments: [InstanceID: 0, DesiredBass: 0]],
    SetTreble: [arguments: [InstanceID: 0, DesiredTreble: 0]],
    GetLoudness: [arguments: [InstanceID: 0, Channel: "Master"]],
    SetLoudness: [arguments: [InstanceID: 0, Channel: "Master", DesiredLoudness: true]],
    GetEQ: [arguments: [InstanceID: 0, EQType: "NightMode"]],
    SetEQ: [arguments: [InstanceID: 0, EQType: "DialogLevel", DesiredValue: 0]]
  ]
]

@Field private final Map GroupRenderingControl = [
  service: 'GroupRenderingControl',
  serviceType: 'urn:schemas-upnp-org:service:GroupRenderingControl:1',
  controlURL: '/MediaRenderer/GroupRenderingControl/Control',
  eventSubURL: '/MediaRenderer/GroupRenderingControl/Event',
  actions: [
      GetGroupVolume: [arguments: [InstanceID: 0]],
      GetGroupMute: [arguments: [InstanceID: 0]],
      SetGroupVolume: [arguments: [InstanceID: 0, DesiredVolume: 0]],
      SetGroupMute: [arguments: [InstanceID: 0, DesiredMute: true]],
      SetRelativeGroupVolume: [arguments: [InstanceID: 0, Adjustment: 0]] //For whatever reason this doesn't adjust volume properly...
  ]
]


@CompileStatic
GPathResult parseSonosMessageXML(String xml) {
  return new XmlSlurper().parseText(xml)
}

String getBaseControlXML(Map service, String action, Map controlValues = null) {
  Map actionArgs = service.actions[action] as Map
  Map args = new LinkedHashMap(actionArgs.arguments as Map)
  if(controlValues) { controlValues.each { entry -> args[entry.key] = entry.value } }
  StringBuilder xml = new StringBuilder(256)
  xml.append("<?xml version='1.0'?>")
  xml.append('<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">')
  xml.append('<s:Body><u:').append(action).append(' xmlns:u="')
      .append(StringEscapeUtils.escapeXml10(service.serviceType.toString())).append('">')
  args.each { entry ->
    xml.append('<').append(entry.key).append('>')
        .append(StringEscapeUtils.escapeXml10(entry.value == null ? '' : entry.value.toString()))
        .append('</').append(entry.key).append('>')
  }
  xml.append('</u:').append(action).append('></s:Body></s:Envelope>')
  return xml.toString()
}

@CompileStatic
Map getSoapActionParams(String deviceIp, Map service, String action, Map controlValues = null) {
  if(upnpPayloadsEnabled()) {
    logTrace("Get SOAP action params: IP=${deviceIp} Service=${service} Action=${action} ControlValues=${controlValues}")
  } else {
    logDebug("Preparing SOAP action ${action} for ${deviceIp}; control payload omitted")
  }
  String body = getBaseControlXML(service, action, controlValues)
  String uri
  try {
    uri = new URI('http', deviceIp, service.controlURL?.toString(), null).toString()
  } catch(Exception ignored) {
    uri = "http://${deviceIp}${service.controlURL}"
  }
  String soapAction = "${service.serviceType}#${action}"
  return [uri: uri, headers: [SOAPAction: soapAction], contentType: 'text/xml', body: body]
}


metadata {
  definition(
    name: 'Sonos Advanced Player',
    version: '0.21.0',
    namespace: 'dwinks',
    author: 'Daniel Winks',
    singleThreaded: false,
    importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Drivers/Component/SonosAdvPlayer.groovy'
  ) {
  // Capabilities (alphabetical)
  capability 'AudioNotification'
  capability 'AudioVolume' // mute - ENUM ["unmuted", "muted"], volume - NUMBER (%); volumeDown()/volumeUp()
  capability 'Initialize'
  capability 'MediaTransport' // transportStatus - ENUM ["playing", "paused", "stopped"]
  capability 'MusicPlayer' // level - NUMBER, mute - ENUM, status - STRING, trackData - JSON_OBJECT, trackDescription - STRING
  capability 'SpeechSynthesis'
  capability 'SwitchLevel' // Explicitly declare for WebCore compatibility - setLevel() command

  // Attributes: playback metadata and sources
  attribute 'albumArtLarge', 'string'
  attribute 'albumArtMedium', 'string'
  attribute 'albumArtSmall', 'string'
  attribute 'albumArtURI', 'string'
  attribute 'audioInputFormat', 'string'
  attribute 'audioSource', 'string'
  attribute 'audioSourceSignalStatus', 'enum', ['not-ht', 'unknown', 'signal', 'no-signal']
  attribute 'currentAlbumName', 'string'
  attribute 'currentArtistName', 'string'
  attribute 'currentFavorite', 'string'
  attribute 'currentPlaylist', 'string'
  attribute 'currentStationName', 'string'
  attribute 'currentTrackDuration', 'string'
  attribute 'currentTrackName', 'string'
  attribute 'currentTrackNumber', 'number'
  attribute 'nextAlbumName', 'string'
  attribute 'nextArtistName', 'string'
  attribute 'nextTrackAlbumArtURI', 'string'
  attribute 'nextTrackName', 'string'
  attribute 'transportURI', 'string'

  // Playback state and modes
  attribute 'currentCrossfadeMode', 'enum', ['on', 'off']
  attribute 'currentRepeatAllMode', 'enum', ['on', 'off']
  attribute 'currentRepeatOneMode', 'enum', ['on', 'off']
  attribute 'currentShuffleMode', 'enum', ['on', 'off']
  attribute 'status', 'enum', ['playing', 'paused', 'stopped']
  attribute 'transportStatus', 'enum', ['playing', 'paused', 'stopped']

  // Group identity and membership
  attribute 'groupCoordinatorId', 'string'
  attribute 'groupCoordinatorName', 'string'
  attribute 'groupId', 'string'
  attribute 'groupMemberCount', 'number'
  attribute 'groupMemberNames', 'JSON_OBJECT'
  attribute 'groupName', 'string'
  attribute 'groupPlayerIds', 'string'
  attribute 'isGroupCoordinator', 'enum', ['on', 'off']
  attribute 'isGrouped', 'enum', ['on', 'off']

  // Group controls
  attribute 'groupMute', 'string'
  attribute 'groupVolume', 'number'

  // Queue and position
  attribute 'queueTrackPosition', 'string'
  attribute 'queueTrackTotal', 'string'
  attribute 'trackPosition', 'number'
  attribute 'trackPositionUpdated', 'number'

  // Equalizer and home theater controls
  attribute 'balance', 'number'
  attribute 'bass', 'number'
  attribute 'htControlTosLinkConnected', 'enum', ['0', '1']
  attribute 'loudness', 'enum', ['on', 'off']
  attribute 'nightMode', 'enum', ['on', 'off']
  attribute 'speechEnhancement', 'enum', ['on', 'off']
  attribute 'treble', 'number'

  // Commands: favorites and playlists
  command 'getFavorites'
  command 'getPlaylists'
  command 'loadFavorite', [[ name: 'favoriteId', type: 'STRING']]
  command 'loadFavoriteFull', [
    [ name: 'favoriteId', type: 'STRING'],
    [ name: 'repeatMode', type: 'ENUM', constraints: [ 'repeat all', 'repeat one', 'off', 'unchanged' ]],
    [ name: 'queueMode', type: 'ENUM', constraints: [ 'replace', 'append', 'insert', 'insert_next' ]],
    [ name: 'shuffleMode', type: 'ENUM', constraints: ['off', 'on', 'unchanged']],
    [ name: 'autoPlay', type: 'ENUM', constraints: [ 'true', 'false' ]],
    [ name: 'crossfadeMode', type: 'ENUM', constraints: ['on', 'off']]
  ]
  command 'loadPlaylist', [[ name: 'playlistId', type: 'STRING']]
  command 'loadPlaylistFull', [
    [ name: 'playlistId', type: 'STRING'],
    [ name: 'repeatMode', type: 'ENUM', constraints: [ 'repeat all', 'repeat one', 'off', 'unchanged' ]],
    [ name: 'queueMode', type: 'ENUM', constraints: [ 'replace', 'append', 'insert', 'insert_next' ]],
    [ name: 'shuffleMode', type: 'ENUM', constraints: ['off', 'on', 'unchanged']],
    [ name: 'autoPlay', type: 'ENUM', constraints: [ 'true', 'false' ]],
    [ name: 'crossfadeMode', type: 'ENUM', constraints: ['on', 'off']]
  ]

  // Group membership and topology
  command 'addPlayerToGroup', [[name: 'Player', type: 'STRING', description: 'RINCON ID, player name, IP address, MAC address, or Device Network ID']]
  // App-to-player topology operations must be declared commands so Hubitat permits calls through a child device wrapper.
  command 'playerCreateGroupRequest', [[name: 'Request JSON', type: 'STRING']]
  command 'playerCreateNewGroup'
  command 'playerModifyGroupMembersRequest', [[name: 'Request JSON', type: 'STRING']]
  command 'ungroupPlayer'

  // Group volume and mute
  command 'groupVolumeDown'
  command 'groupVolumeUp'
  command 'muteGroup'
  command 'setGroupMute', [[ name: 'state', type: 'ENUM', constraints: ['muted', 'unmuted']]]
  command 'setGroupVolume', [[name: 'Group Volume*', type: 'NUMBER', description: 'Volume level (0-100)'], [name: 'Fade Duration', type: 'NUMBER', description: 'Fade duration in seconds (optional)']]
  command 'setVolumeZero'
  command 'unmuteGroup'

  // Playback modes
  command 'disableCrossfade'
  command 'enableCrossfade'
  command 'repeatAll'
  command 'repeatNone'
  command 'repeatOne'
  command 'setCrossfade', [[ name: 'Crossfade Mode', type: 'ENUM', constraints: ['on', 'off']]]
  command 'setRepeatMode', [[ name: 'Repeat Mode', type: 'ENUM', constraints: [ 'off', 'repeat one', 'repeat all' ]]]
  command 'setShuffle', [[ name: 'Shuffle Mode', type: 'ENUM', constraints: ['on', 'off']]]
  command 'shuffleOff'
  command 'shuffleOn'

  // Source selection
  command 'selectLineIn', [[name: 'Source Player', type: 'STRING', description: 'RINCON ID, IP address, or player name of source device (optional, defaults to this player)']]
  command 'selectTV'

  // Equalizer and home theater controls
  command 'setBalance', [[name:'Left/Right Balance*', type:"NUMBER", description:"Left/Right Balance (-20..20)", constraints:["NUMBER"]]]
  command 'setBass', [[name:'Bass Level*', type:"NUMBER", description:"Bass level (-10..10)", constraints:["NUMBER"]]]
  command 'setLoudness', [[ name: 'Loudness Mode', type: 'ENUM', constraints: ['on', 'off']]]
  command 'setNightMode', [[ name: 'Night Mode (Soundbar only)*', type: 'ENUM', description: 'Toggle Night Mode on soundbar speakers (Arc, Beam, Ray, Playbar, Playbase)', constraints: ['on', 'off']]]
  command 'setSpeechEnhancement', [[ name: 'Speech Enhancement (Soundbar only)*', type: 'ENUM', description: 'Toggle Speech Enhancement on soundbar speakers (Arc, Beam, Ray, Playbar, Playbase)', constraints: ['on', 'off']]]
  command 'setTreble', [[name:'Treble Level*', type:"NUMBER", description:"Treble level (-10..10)", constraints:["NUMBER"]]]

  // Announcements
  command 'playHighPriorityTrack', [
    [name:'Track URI*', type:"STRING", description:"URI/URL of track to play", constraints:["STRING"]],
    [name:'Volume Level', type:"NUMBER", description:"0 uses the current/default level; -1 explicitly requests zero; 1-100 sets the level", constraints:["NUMBER"]]
  ]
  command 'playHighPriorityTTS', [
    [name:'Text*', type:"STRING", description:"Text to play", constraints:["STRING"]],
    [name:'Volume Level', type:"NUMBER", description:"0 uses the current/default level; -1 explicitly requests zero; 1-100 sets the level", constraints:["NUMBER"]],
    [name: 'Voice name', type: "ENUM", constraints: getCachedTTSVoiceNames(), defaultValue: getCurrentTTSVoice()]
  ]
  command 'stopAnnouncement'
  command 'stopHighPriorityAnnouncement'
  }

  preferences {
    section('Device Settings') {
      // Child device creation
      if(hasBatteryCapability()) {
        input 'createBatteryStatusChildDevice', 'bool', title: 'Create child device for battery status? (portable speakers only)', required: false, defaultValue: false
      }
      input 'createCrossfadeChildDevice', 'bool', title: 'Create child device for crossfade control?', required: false, defaultValue: false
      input 'createFavoritesChildDevice', 'bool', title: 'Create child device for favorites?', required: false, defaultValue: false
      input 'createMuteChildDevice', 'bool', title: 'Create child device for mute control?', required: false, defaultValue: false
      if(hasHTPlaybackCapability() == true) {
        input 'createNightModeChildDevice', 'bool', title: 'Create child device for Night Mode control', required: false, defaultValue: false
      }
      input 'createPlaylistChildDevice', 'bool', title: 'Create child device for playlists?', required: false, defaultValue: false
      input 'createQueueChildDevice', 'bool', title: 'Create child device for queue management?', required: false, defaultValue: false
      input 'createRepeatAllChildDevice', 'bool', title: 'Create child device for "repeat all" control?', required: false, defaultValue: false
      input 'createRepeatOneChildDevice', 'bool', title: 'Create child device for "repeat one" control?', required: false, defaultValue: false
      if(getRightChannelRincon() != null && getRightChannelRincon() != '') {
        input 'createRightChannelChildDevice', 'bool', title: 'Create child device right channel? (stereo pair only)', required: false, defaultValue: false
      }
      input 'createShuffleChildDevice', 'bool', title: 'Create child device for shuffle control?', required: false, defaultValue: false
      input 'createSleepTimerChildDevice', 'bool', title: 'Add sleep timer child device', required: false, defaultValue: false
      if(hasHTPlaybackCapability() == true) {
        input 'createSpeechEnhancementChildDevice', 'bool', title: 'Create child device for Speech Enhancement control', required: false, defaultValue: false
      }

      // Event and track metadata behavior
      input 'disableAlbumArtEvents', 'bool', title: 'Disable album art URL events (albumArtSmall, albumArtMedium, albumArtLarge)', required: false, defaultValue: true
      input 'disableArtistAlbumTrackEvents', 'bool', title: 'Disable artist, album, and track events', required: false, defaultValue: false
      input 'disableTrackDataEvents', 'bool', title: 'Disable track data events', required: false, defaultValue: true
      input 'enableTrackPositionUpdates', 'bool', title: 'Enable track position updates', required: false, defaultValue: false
      input 'includeTrackDataMetaData', 'bool', title: 'Include metaData and trackMetaData in trackData JSON', required: false, defaultValue: false

      // Playback and announcement behavior
      if(hasAudioClipCapability() == true) {
        input 'chimeBeforeHighPriorityTTS', 'bool', title: 'Play chime before high priority non-interrupting (audioClip) TTS messages', required: false, defaultValue: false
        input 'chimeBeforeStandardPriorityTTS', 'bool', title: 'Play chime before standard priority non-interrupting (audioClip) TTS messages', required: false, defaultValue: false
      }
      input 'enableAirPlayUnmuteVolumeFix', 'bool', title: 'Enable volume restore fix for AirPlay unmute (fixes unmute issues with AirPlay streams)', required: false, defaultValue: true
      input name: 'ttsBoostAmount', title: 'TTS Volume boost/cut default:(+10%)', type: 'enum', required: false, defaultValue: 10,
      options: [(-10):'-10%', (-5):'-5%', 0:'No Change', 5:'+5%', 10:'+10%', 15:'+15%', 20:'+20%']

      // Volume adjustment
      input name: 'volumeAdjustAmount', title: 'Volume up/down Adjust (Speaker Levels 21+)', type: 'enum', required: false, defaultValue: 5,
      options: [1:'+/- 1%', 2:'+/- 2%', 3:'+/- 3%', 4:'+/- 4%', 5:'+/- 5%', 10:'+/- 10%', 20:'+/- 20%']
      input name: 'volumeAdjustAmountLow', title: 'Volume up/down Adjust (Speaker Levels 0-10)', type: 'enum', required: false, defaultValue: 5,
      options: [1:'+/- 1%', 2:'+/- 2%', 3:'+/- 3%', 4:'+/- 4%', 5:'+/- 5%', 10:'+/- 10%', 20:'+/- 20%']
      input name: 'volumeAdjustAmountMid', title: 'Volume up/down Adjust (Speaker Levels 11-20)', type: 'enum', required: false, defaultValue: 5,
      options: [1:'+/- 1%', 2:'+/- 2%', 3:'+/- 3%', 4:'+/- 4%', 5:'+/- 5%', 10:'+/- 10%', 20:'+/- 20%']

    }
    section('Logging Settings') {
      input name: 'logLevel', type: 'enum', title: 'Logging level', options: [diagnostic: 'Diagnostic', trace: 'Trace', debug: 'Debug', info: 'Info', warn: 'Warn', error: 'Error', off: 'Off'], defaultValue: 'info', submitOnChange: true
      input name: 'logExecutionTimers', type: 'bool', title: 'Log execution timers', defaultValue: false
      input name: 'logUpnpPayloads', type: 'bool', title: 'Log UPnP and WebSocket payloads', defaultValue: false
    }
  }
}

// =============================================================================
// Fields
// =============================================================================
@Field static ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> runtimeStateByDni = new ConcurrentHashMap<String, ConcurrentHashMap<String, Object>>()
// Expected topology is stored as a device data value on each affected player,
// so driver instances can coordinate without exposing it in Current States.
// The app owns ZGT/AVT/GRC/RC storage and publication; the driver keeps no snapshot copies.
// Transient member host cache for group SOAP targeting (playerId -> host); newest-wins.
// Group add/detach must address the target player's UPnP host, which exists only in ZGT member data and
// has no device attribute to store app-side. Not a snapshot: only the host string is kept, never membership.
@Field static ConcurrentHashMap<String, String> zgtMemberHostByPlayerId = new ConcurrentHashMap<String, String>()
// Parent-bound payloads carry [epoch, sequence]: epoch identifies this driver load (a hub reboot or code
// save starts a new one) and sequence is a per-DNI counter stamped when the payload is first observed.
// The app orders every stream from these numbers; there is no driver-side outbox.
@Field static final Long DRIVER_EPOCH = Instant.now().toEpochMilli()
@Field static final String SAC_RELEASE = '0.21.0'
@Field static final Long CONTROLLER_RECHECK_MS = 15000L
@Field static final ConcurrentHashMap<String, Long> PARENT_SEQUENCE_BY_DNI = new ConcurrentHashMap<String, Long>()
@Field static final Integer TOPOLOGY_CHANGE_SUPPRESSION_SECONDS = 15
// Keys that older releases kept in state/atomicState and that now live in runtimeState.
// Everything else (for example lastError*) stays in state.
@Field static final String RUNTIME_MIGRATION_MARKER_KEY = 'runtimeStateMigrationVersion'
@Field static final String RUNTIME_MIGRATION_VERSION = '1'
@Field static final List<String> LEGACY_RUNTIME_STATE_KEYS = [
  'wsRetryCount', 'parentCommandSequence', 'playbackState', 'playbackStateObservedAt',
  'htControlTosLinkConnected', 'htControlObservedAt', 'favoriteLoadRequestId', 'playlistLoadRequestId',
  'playlistAddRequestId', 'queueBrowseRequestId', 'groupAnnouncementStream', 'announcementPlaybackRestore',
  'directStreamTtsRestore', 'directStreamTrackVolumeRestore', 'directStreamTtsVolumeRestore',
  'streamTransportIntentGuid', 'pendingGroupAnnouncementTakeover', 'lastTransportPlaybackSnapshot',
  'groupTopologyOperationId', 'groupTopologyOperationRequestId', 'avtMatchKeys', 'pendingRandomMediaLoads',
  'websocketOpenedAt', 'lastAnnouncementPlaybackRestoreFailure', 'websocketConnectPending', 'wsDisconnectedSince',
  'wsRetryScheduled', 'transportCommandQueue', 'activeTransportCommand', 'transportStatusSnapshot',
  'trackPositionSnapshot', 'announcementPlaybackSnapshot', 'websocketStatus', 'websocketShutdown',
  'websocketExpectedCloseUntil'
].asImmutable()
@Field static final String WS_CONNECT_PENDING_STATE_KEY = 'websocketConnectPending'
@Field static final Integer WS_PING_INTERVAL_SECONDS = 15
@Field static final Long ANNOUNCEMENT_POSITION_FRESH_MILLIS = 2000L
@Field static final Integer ANNOUNCEMENT_POSITION_MAX_ATTEMPTS = 2
@Field static final Integer WS_CONNECT_TIMEOUT_SECONDS = 20
@Field static final Integer WS_HEALTH_CHECK_SECONDS = 300
@Field static final String WS_DISCONNECTED_SINCE_KEY = 'wsDisconnectedSince'
@Field static final String WS_RETRY_SCHEDULED_KEY = 'wsRetryScheduled'
@Field static final String TRANSPORT_QUEUE_KEY = 'transportCommandQueue'
@Field static final String TRANSPORT_ACTIVE_KEY = 'activeTransportCommand'
@Field static final String TRANSPORT_DRAIN_SCHEDULED_KEY = 'transportCommandDrainScheduled'
@Field static final String TRANSPORT_STATUS_SNAPSHOT_KEY = 'transportStatusSnapshot'
// The playback source this coordinator last classified from its own AVTransport (runtime key and internal AVT event
// name). Announcement policy reads it instead of the published audioSource attribute; the app keeps the event in its
// AVT memory and never publishes it.
@Field static final String PLAYBACK_SOURCE_RUNTIME_KEY = 'playbackSourceUri'
@Field static final String PLAYBACK_SOURCE_AVT_EVENT = 'playbackSourceUri'
// The transport URI the published currentStationName belongs to: [uri, name]. Lets a URI that Sonos repeats without its
// metadata keep its station, while a new URI never inherits the previous station's metadata.
@Field static final String STATION_BINDING_RUNTIME_KEY = 'stationBinding'
// Snapshot fields the public source attributes (audioSource, transportURI, currentStationName) are derived from.
@Field static final List<String> SOURCE_SNAPSHOT_FIELDS = ['currentUri', 'trackUri', 'currentUriClass', 'currentUriMetaData',
  'enqueuedUri', 'enqueuedUriMetaData'].asImmutable()
// Snapshot fields the internal trackData fields are derived from (the source fields plus track and transport state).
// Groovy 2.4 cannot refer to another @Field in a @Field initializer, so the source fields are repeated here.
@Field static final List<String> TRACK_DATA_SNAPSHOT_FIELDS = ['currentUri', 'trackUri', 'currentUriClass',
  'currentUriMetaData', 'enqueuedUri', 'enqueuedUriMetaData', 'trackMetaData', 'track', 'transportState'].asImmutable()
// The 0.11.7 trackData fields, derived from the merged snapshot. Internal AVT data: the app formats the trackData JSON
// for each destination from it (its own disable and include-metadata preferences) and never publishes it as is.
@Field static final String TRACK_DATA_FIELDS_AVT_EVENT = 'trackDataFields'
// The track identity (track URI, else transport URI) the current track metadata belongs to: [identity].
@Field static final String TRACK_METADATA_BINDING_RUNTIME_KEY = 'trackMetadataBinding'
// Last parsed DIDL per snapshot field ([raw, parsed]); derived values re-read unchanged metadata on every notification.
@Field static final String METADATA_PARSE_CACHE_RUNTIME_KEY = 'metadataParseCache'
// The last transport state other than TRANSITIONING. trackData.status keeps it during a track change, as 0.11.7 did by
// ignoring TRANSITIONING notifications, so a track change does not publish trackData twice.
@Field static final String TRACK_DATA_STABLE_STATE_RUNTIME_KEY = 'trackDataStableState'
// Transport URI schemes of radio streams; their transport metadata title is the station name.
@Field static final List<String> RADIO_SOURCE_URI_PREFIXES = ['x-sonosapi-stream:', 'x-sonosapi-radio:', 'x-sonosapi-hls:',
  'x-rincon-mp3radio:', 'aac:', 'hls-radio:'].asImmutable()
@Field static final Integer TRACK_POSITION_POLL_INTERVAL_SECONDS = 5
@Field static final String TRACK_POSITION_POLL_TOKEN_KEY = 'trackPositionPollToken'
@Field static final Integer POSITION_WATCHDOG_SECONDS = 15
@Field static final String ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY = 'announcementPlaybackSnapshot'
// Work a full setup clears. While any of these is set, the player is busy and a hub load recovery waits for it.
@Field static final List<String> PLAYER_WORK_RUNTIME_KEYS = ['activeTransportCommand', 'pendingAnnouncement',
  'pendingAnnouncementRequest', 'groupAnnouncementStream', 'announcementPlaybackRestore', 'directStreamTtsRestore',
  'announcementPlaybackSnapshot'].asImmutable()
@Field static final Integer DIRECT_STREAM_UNKNOWN_DURATION_TIMEOUT_SECONDS = 300
@Field static final Integer TRANSPORT_WATCHDOG_SECONDS = 4
@Field static final Integer TRANSPORT_MAX_ATTEMPTS = 3
@Field static final Integer TRANSPORT_DEADLINE_SECONDS = 30
@Field static final List<Long> WS_BACKOFF_STAGE_SECONDS = [600L, 600L, 600L, 7200L, 14400L, 21600L]
@Field static final List<Integer> WS_BACKOFF_INTERVALS_SECONDS = [30, 60, 120, 300, 900, 1800, 3600]
@Field static final String WS_STATUS_KEY = 'websocketStatus'
@Field static final String WS_SHUTDOWN_KEY = 'websocketShutdown'
// Set while a close this driver asked for is still reporting back, so its callbacks are not mistaken for a failure.
// Every subscription carries this per-initialization token in its callback path (/avt/<token>), so a NOTIFY
// can be told from one that belongs to a subscription this player no longer owns.
// ContentDirectory reports an update token per catalog. The last one seen decides whether a notification is news,
// and the time of the last load request tells an initial notification apart from a change.
@Field static final String FAVORITES_UPDATE_TOKEN_KEY = 'favoritesUpdateToken'
@Field static final String PLAYLISTS_UPDATE_TOKEN_KEY = 'playlistsUpdateToken'
@Field static final List<String> UPNP_SUBSCRIPTION_KEYS = ['avTransport', 'renderingControl', 'zgt', 'groupRenderingControl', 'htControl', 'contentDirectory', 'alarmClock'].asImmutable()
@Field static final String ORPHAN_UNSUBSCRIBED_RUNTIME_KEY = 'orphanUnsubscribedSids'
@Field static final String HELD_SIDS_RUNTIME_KEY = 'heldSids'
// Set once this load has initialized the player; a NOTIFY nothing explains before that makes it initialize.
@Field static final String INITIALIZED_RUNTIME_KEY = 'playerInitialized'
@Field static final String INIT_SEEN_RUNTIME_PREFIX = 'initSeen:'
@Field static final String LOCAL_PREP_RUNTIME_KEY = 'localInitializationPrepared'
@Field static final String STARTUP_TOKEN_RUNTIME_KEY = 'startupToken'
@Field static final String STARTUP_PHASES_RUNTIME_KEY = 'startupPhases'
@Field static final String STARTUP_PREPARING_RUNTIME_KEY = 'startupPreparing'
@Field static final String RETIRED_STARTUP_TOKENS_RUNTIME_KEY = 'retiredStartupTokens'
@Field static final Long STARTUP_FALLBACK_SECONDS = 120L
// The longest a player waits on an app session that still lists it as queued or active before setting up locally.
@Field static final Long STARTUP_FALLBACK_MAX_WAIT_SECONDS = 600L
// Set when an unplaced NOTIFY has scheduled the reload check-in, so a boot burst queues one job per load.
@Field static final String RELOAD_INIT_SCHEDULED_RUNTIME_KEY = 'reloadInitScheduled'
// NOTIFY counts go to the app only inside this window after a startup request or phase, never in steady state.
@Field static final String STARTUP_NOTIFY_REPORT_UNTIL_RUNTIME_KEY = 'startupNotifyReportUntil'
@Field static final Long STARTUP_NOTIFY_REPORT_WINDOW_MS = 300000L
// A phase from an earlier token still running after this long was abandoned and no longer blocks a new token.
@Field static final Long STARTUP_PHASE_ABANDON_MS = 120000L
@Field static final String PROFILE_INIT_TOKEN_RUNTIME_KEY = 'profileInitToken'
@Field static final String PENDING_SUBSCRIBE_TOKENS_RUNTIME_KEY = 'pendingSubscribeTokens'
@Field static final String UPNP_RECOVERY_NEEDED_RUNTIME_KEY = 'upnpRecoveryNeeded'
@Field static final String UPNP_RETRY_PENDING_RUNTIME_KEY = 'upnpRetryPending'
@Field static final String UPNP_UNSUPPORTED_RUNTIME_KEY = 'upnpUnsupportedServices'
@Field static final Long ORPHAN_UNSUBSCRIBE_SUPPRESS_MILLIS = 600000L
@Field static final String WS_EXPECTED_CLOSE_UNTIL_KEY = 'websocketExpectedCloseUntil'
@Field static final Long WS_EXPECTED_CLOSE_WINDOW_MILLIS = 5000L
// UPnP subscriptions share one per-player socket, so all service requests
// pass through a single in-memory queue for this device.
@Field static ConcurrentHashMap<String, Map> upnpRequestQueues = new ConcurrentHashMap<String, Map>()
@Field static final Integer UPNP_REQUEST_TIMEOUT_SECONDS = 60
@Field static final Integer UPNP_REQUEST_MAX_ATTEMPTS = 3
@Field static final Integer UPNP_RETRY_BASE_DELAY_SECONDS = 60
@Field static final Integer UPNP_RETRY_MAX_DELAY_SECONDS = 900
@Field static final Integer UPNP_MAX_HEADER_BYTES = 16384
// Treat a lease as valid until shortly before its real expiry. Using half of
// the requested lease here made Sonos grants shorter than one hour appear
// invalid almost immediately, so an ordinary repeated subscribe replaced the
// live SID and caused the scheduled renewal to fail with 412.
@Field static final Integer UPNP_SUBSCRIPTION_EXPIRY_SAFETY_SECONDS = 60
@Field static final Integer UPNP_RENEWAL_PERCENT = 85
@Field static final Integer SUBSCRIBE_RETRY_MAX_ATTEMPTS = 3
@Field static ConcurrentHashMap<String, Integer> subscribeRetryAttempts = new ConcurrentHashMap<String, Integer>()
@Field static ConcurrentHashMap<String, ArrayList<DeviceWrapper>> groupsRegistry = new ConcurrentHashMap<String, ArrayList<DeviceWrapper>>()
@Field static ConcurrentHashMap<String, LinkedHashMap<String,LinkedHashMap>> statesRegistry = new ConcurrentHashMap<String, LinkedHashMap<String,LinkedHashMap>>()
// Favorite and playlist catalogs are household-wide, keyed by catalogKey() (the household ID).
@Field static ConcurrentHashMap<String, ConcurrentHashMap<String, LinkedHashMap>> favoritesMap = new ConcurrentHashMap<String, ConcurrentHashMap<String, LinkedHashMap>>()
@Field static ConcurrentHashMap<String, ConcurrentHashMap<String, LinkedHashMap>> playlistsMap = new ConcurrentHashMap<String, ConcurrentHashMap<String, LinkedHashMap>>()
// Household catalog state, keyed "<catalogKey>:<favorites|playlists>" and changed only under
// synchronized(catalogStates) through withCatalogState():
//   generation       bumped by every invalidation; a browse stores its result only if the generation is unchanged
//   loadedGeneration the generation the stored catalog was loaded at (loaded means it equals generation), so a
//                    household with no favorites or playlists stays loaded with an empty catalog
//   token            the newest ContentDirectory update token any player of the household reported
//   claim            [requestId, generation, startedAt] of the one shared browse in flight for the household
@Field static final ConcurrentHashMap<String, Map> catalogStates = new ConcurrentHashMap<String, Map>()
// After a failed browse, transport updates on that player wait this long before loading the catalog again.
@Field static final Long CATALOG_BROWSE_RETRY_MILLIS = 300000L
// A claimed browse that has not finished in this time no longer blocks other players.
@Field static final Long CATALOG_BROWSE_CLAIM_TIMEOUT_MILLIS = 120000L
@Field static ConcurrentHashMap<String, String> favPlaylistDelegate = new ConcurrentHashMap<String, String>()
@Field static ConcurrentHashMap<String, Long> eventTimestamps = new ConcurrentHashMap<String, Long>()
// UPnP subscription lease expiry (epoch seconds) keyed "<dni>-<subscriptionKey>". In-memory only: after a reboot or
// code save a missing entry is deliberately treated as "renew now" (see subValid).
@Field static ConcurrentHashMap<String, Long> subscriptionExpiryEpochs = new ConcurrentHashMap<String, Long>()
@Field static ConcurrentHashMap<String, String> wsSubscriptionStatus = new ConcurrentHashMap<String, String>()
@Field static ConcurrentHashMap<String, groovy.json.JsonSlurper> jsonSlurpers = new ConcurrentHashMap<String, groovy.json.JsonSlurper>()
@Field static java.util.Random rand = new java.util.Random()
// trackData.audioSource labels by transport URI, first match wins. 0.11.7 looked these up by the text before the first
// ':' against keys that included the ':' (or were patterns), so most sources came out null.
@Field static final List<List<String>> TRACK_DATA_SOURCE_LABELS = [
  ['^$', 'None'],
  ['^x-file-cifs:', 'Library'],
  ['^x-sonos-http:sonos', 'Radio'],
  ['^(x-rincon-mp3radio|x-sonosapi-stream|x-sonosapi-radio|x-sonosapi-hls|aac|hls-radio):', 'Radio'],
  ['^https?:', 'File'],
  ['^x-rincon-stream:', 'LineIn'],
  ['^x-sonos-htastream:', 'TV'],
  ['^x-sonos-vli:.*,airplay:', 'Airplay'],
  ['^x-sonos-vli:.*,spotify:', 'Spotify'],
  ['^x-rincon-queue', 'Sonos Q']
].asImmutable()
@Field static final Integer RESUB_INTERVAL = 3600
@Field static final List<String> MEDIA_SOURCE_URI_PREFIXES = [
    'x-rincon-queue:', 'http:', 'https:', 'x-rincon-mp3radio:', 'x-sonos-http:',
    'x-sonosapi-stream:', 'x-sonosapi-radio:', 'x-sonosapi-hls:', 'aac:', 'hls-radio:'
].asImmutable()

@Field private final String MRAVT_EVENTS =  '/MediaRenderer/AVTransport/Event'
@Field private final String MRAVT_EVENTS_CALLBACK =  'subscribeResubscribeToMrAvTCallback'
@Field private final String MRAVT_EVENTS_UNSUB_CALLBACK =  'unsubscribeToMrAvTCallback'
@Field private final String MRAVT_EVENTS_DOMAIN =  'MediaRenderer/AVTransport'
@Field private final String CONTENT_DIRECTORY_EVENTS = '/MediaServer/ContentDirectory/Event'
@Field private final String CONTENT_DIRECTORY_CALLBACK = 'subscribeResubscribeToContentDirectoryCallback'
@Field private final String CONTENT_DIRECTORY_UNSUB_CALLBACK = 'unsubscribeContentDirectoryCallback'

@Field private final String MRRC_EVENTS  =  '/MediaRenderer/RenderingControl/Event'
@Field private final String MRRC_EVENTS_CALLBACK  =  'subscribeResubscribeMrRcCallback'
@Field private final String MRRC_EVENTS_UNSUB_CALLBACK =  'unsubscribeFromMrRcEventsCallback'
@Field private final String MRRC_EVENTS_DOMAIN  =  'MediaRenderer/RenderingControl'

@Field private final String MRGRC_EVENTS = '/MediaRenderer/GroupRenderingControl/Event'
@Field private final String MRGRC_EVENTS_CALLBACK = 'subscribeResubscribeToMrGrcCallback'
@Field private final String MRGRC_EVENTS_UNSUB_CALLBACK = 'unsubscribeFromMrGrcEventsCallback'
@Field private final String MRGRC_EVENTS_DOMAIN = 'MediaRenderer/GroupRenderingControl'


@Field private final String ZGT_EVENTS   =  '/ZoneGroupTopology/Event'
@Field private final String ZGT_EVENTS_CALLBACK  =  'subscribeResubscribeToZgtCallback'
@Field private final String ZGT_EVENTS_UNSUB_CALLBACK =  'unsubscribeFromZgtEventsCallback'
@Field private final String ZGT_EVENTS_DOMAIN  =  'ZoneGroupTopology'


@Field private final String ALARM_CLOCK_EVENTS = '/AlarmClock/Event'
@Field private final String ALARM_CLOCK_EVENTS_CALLBACK = 'subscribeResubscribeToAlarmClockCallback'
@Field private final String ALARM_CLOCK_EVENTS_UNSUB_CALLBACK = 'unsubscribeFromAlarmClockEventsCallback'
@Field private final String ALARM_CLOCK_EVENTS_DOMAIN = 'AlarmClock'
@Field static final List<String> ALARM_CLOCK_EVENT_FIELDS = Collections.unmodifiableList(new ArrayList<String>([
  'AlarmListVersion', 'DailyIndexRefreshTime', 'DateFormat', 'TimeFormat', 'TimeGeneration', 'TimeServer', 'TimeZone']))

@Field private final String HTCONTROL_EVENTS = '/HTControl/Event'
@Field private final String HTCONTROL_EVENTS_CALLBACK = 'subscribeResubscribeToHtControlCallback'
@Field private final String HTCONTROL_EVENTS_UNSUB_CALLBACK = 'unsubscribeFromHtControlEventsCallback'

@Field static final List<String> PLAYLIST_QUEUE_ACTIONS = ['REPLACE', 'APPEND', 'INSERT', 'INSERT_NEXT']

// One monitor per player so fade steps, immediate volume commands, cancellation and the grouped-volume flush
// serialize for that player only; unrelated players in a multi-room fade stay independent.
@Field static ConcurrentHashMap<String, Object> announcementLocks = new ConcurrentHashMap<String, Object>()
@Field static ConcurrentHashMap<String, Object> volumeLocks = new ConcurrentHashMap<String, Object>()
@Field static ConcurrentHashMap<String, Map> volumeFadeState = new ConcurrentHashMap<String, Map>()
// Sonos recommends avoiding a burst of individual player-volume commands when
// a group is active. Keep the individual-player semantics, but serialize a
// grouped multi-player update by the order Sonos reports the group members.
@Field static ConcurrentHashMap<String, Integer> pendingGroupedPlayerVolumes = new ConcurrentHashMap<String, Integer>()
@Field static final Integer GROUPED_PLAYER_VOLUME_STAGGER_MS = 250
// Token of the preset volume request whose success unmutes the player, by player ID; a newer mute or volume 0 drops it.
@Field static ConcurrentHashMap<String, String> pendingPresetUnmutes = new ConcurrentHashMap<String, String>()

@Field static ConcurrentHashMap<String, Map> groupVolumeFadeState = new ConcurrentHashMap<String, Map>()
@Field static ConcurrentHashMap<String, Long> lastGroupVolumeFadeCallTime = new ConcurrentHashMap<String, Long>()
@Field static final String CONTENT_DIRECTORY_SUBSCRIPTION_KEY = 'contentDirectory'
@Field static final String ZGT_ELIGIBLE_RUNTIME_KEY = 'zgtElectionEligible'
@Field static final String ZGT_OFFLINE_REPORTED_RUNTIME_KEY = 'zgtOfflineReported'
@Field static final String CATALOG_REFRESH_OWNER_RUNTIME_KEY = 'catalogRefreshOwner'
// Highest ZGT election revision this player has acted on; an answer or release carrying a lower one is stale.
@Field static final String ZGT_REVISION_RUNTIME_KEY = 'zgtElectionRevision'
@Field static final List<String> ZGT_OWNED_SID_KEYS = ['zgt', 'alarmClock', 'contentDirectory'].asImmutable()
@Field static final String HAS_BATTERY_DEVICE_KEY = 'hasBattery'
@Field static ConcurrentHashMap<String, String> lastWsEventLog = new ConcurrentHashMap<String, String>()
@Field static volatile List<String> cachedTTSVoiceNames = null
@Field static volatile String cachedTTSDefaultVoice = null

// =============================================================================
// Whitelisted persistence — pruning helper surfaces (standalone copy, no #include)
// =============================================================================
@Field static final Set<String> ACTIVE_PLAYER_STATE_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  'lastError',
  'lastErrorReason',
  'lastErrorObservedAt',
  // Live subscription state, published to State Variables at debug and trace only (see syncDiagnosticState).
  'subscriptionState',
  'lastEventTimes',
  'websocketConnection',
]))

@Field static final Set<String> ACTIVE_PLAYER_DEVICE_DATA_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  'id',
  'name',
  'capabilities',
  'householdId',
  'modelDisplayName',
  'hostId',
  'upnpPort',
  'zoneKind',
  'eventTransport',
  'hasBattery',
  'deviceIp',
  'secondaryIds',
  'secondaryDeviceIps',
  'rightChannelId',
  'rightChannelDeviceIp',
  'runtimeStateMigrationVersion', // literal value of RUNTIME_MIGRATION_MARKER_KEY: Hubitat rejects constant refs in static Set initializers
  'announcementCommandModes',
  // Subscription SIDs and lease expiries, mirrored from memory on every inbound NOTIFY.
  'avTransport',
  'avTransport-expires',
  'renderingControl',
  'renderingControl-expires',
  'groupRenderingControl',
  'groupRenderingControl-expires',
  'htControl',
  'htControl-expires',
  'zgtSub',
  'zgtSubExpires',
  'contentDirectorySubscriptionId',
  'contentDirectorySubscriptionExpires',
  'alarmClock',
  'alarmClock-expires',
]))

@Field static final Set<String> ACTIVE_PLAYER_CURRENT_STATE_ATTRIBUTES = Collections.unmodifiableSet(new HashSet<String>([
  'currentRepeatOneMode',
  'currentRepeatAllMode',
  'currentCrossfadeMode',
  'currentShuffleMode',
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
  'audioInputFormat',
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
  'treble',
  'bass',
  'loudness',
  'balance',
  'nightMode',
  'speechEnhancement',
  'groupVolume',
  'groupMute',
  'groupName',
  'groupCoordinatorName',
  'isGroupCoordinator',
  'groupId',
  'groupCoordinatorId',
  'isGrouped',
  'groupMemberCount',
  'groupPlayerIds',
  'groupMemberNames',
  'status',
  'transportStatus',
  'audioSourceSignalStatus',
  // Standard capability attributes (AudioVolume, MusicPlayer, SwitchLevel) and the HT control state.
  'volume',
  'mute',
  'level',
  'trackData',
  'trackDescription',
  'htControlTosLinkConnected',
]))

@Field static final Set<String> ACTIVE_PLAYER_SETTINGS_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  'logLevel',
  'logExecutionTimers',
  'logUpnpPayloads',
  'enableTrackPositionUpdates',
  'disableTrackDataEvents',
  'includeTrackDataMetaData',
  'volumeAdjustAmountLow',
  'volumeAdjustAmountMid',
  'volumeAdjustAmount',
  'ttsBoostAmount',
  'disableArtistAlbumTrackEvents',
  'disableAlbumArtEvents',
  'createCrossfadeChildDevice',
  'createShuffleChildDevice',
  'createRepeatOneChildDevice',
  'createRepeatAllChildDevice',
  'createMuteChildDevice',
  'createBatteryStatusChildDevice',
  'createFavoritesChildDevice',
  'createPlaylistChildDevice',
  'createQueueChildDevice',
  'createSleepTimerChildDevice',
  'createRightChannelChildDevice',
  'createNightModeChildDevice',
  'createSpeechEnhancementChildDevice',
  'chimeBeforeStandardPriorityTTS',
  'chimeBeforeHighPriorityTTS',
  'enableAirPlayUnmuteVolumeFix',
]))

// =============================================================================
// Migration-Prune Helpers — whitelist-driven for-each removal
// =============================================================================
/** Called by the parent app once per code revision (app and drivers always ship together). */
void applyCodeRevisionMigration() {
  pruneOrphanedDriverPersistence()
  seedTransportUriFromAudioSource()
}

/**
 * Before transportURI existed, audioSource carried the transport source. Copy it once so announcement policy keeps a
 * persisted source after the upgrade, but only while audioSource still holds the old meaning: once this code load has
 * observed a transport URI, audioSource is the track URI and transportURI arrives on its own.
 */
void seedTransportUriFromAudioSource() {
  if(device.currentValue('transportURI') != null) { return }
  Map snapshot = getLastTransportPlaybackSnapshot()
  if(snapshot != null && (snapshot.containsKey('currentUri') || snapshot.containsKey('trackUri'))) { return }
  String legacy = device.currentValue('audioSource')?.toString()
  if(legacy && legacy != 'Not Available') { device.sendEvent(name: 'transportURI', value: legacy) }
}

Map<String, Object> pruneOrphanedDriverPersistence() {
  Map<String, Object> result = [
    stateRemoved: pruneOrphanStateKeys(state as Map, ACTIVE_PLAYER_STATE_KEYS),
    atomicStateRemoved: pruneOrphanStateKeys(atomicState as Map, Collections.emptySet()),
    deviceDataRemoved: pruneOrphanDeviceData(device, ACTIVE_PLAYER_DEVICE_DATA_KEYS),
    currentStatesRemoved: pruneOrphanCurrentStates(device, ACTIVE_PLAYER_CURRENT_STATE_ATTRIBUTES),
    settingsRemoved: pruneOrphanSettings(ACTIVE_PLAYER_SETTINGS_KEYS),
  ]
  Integer total = ((List)result.stateRemoved).size() + ((List)result.atomicStateRemoved).size() +
    ((List)result.deviceDataRemoved).size() + ((List)result.currentStatesRemoved).size() +
    ((List)result.settingsRemoved).size()
  if(total > 0) {
    logDebug("Driver persistence prune: removed ${total} orphan value(s) (state=${result.stateRemoved}, deviceData=${result.deviceDataRemoved}, currentStates=${result.currentStatesRemoved}, settings=${result.settingsRemoved})")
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

// =============================================================================
// End Fields
// =============================================================================



// =============================================================================
// Initialize and Configure
// =============================================================================
void uninstalled() {
  unschedule('refreshUpnpMediaCatalogs')
  unschedule('drainTransportCommandQueue')
  unschedule('watchTransportCommand')
  unschedule('retryUnconfirmedTransportCommand')
  unschedule('transportCommandDeadline')
  unschedule('verifyAnnouncementVolumeRestore')
  unsubscribeHeldSidsOnUninstall()
  clearStaticDriverStateForCurrentDevice()
  shutdownWebSocket()
}

/**
 * Release every subscription this player holds before it is deleted; otherwise the speaker keeps sending
 * events for them until their lease runs out. This is best effort: the request queue is retired as the device
 * goes away, so each UNSUBSCRIBE is a short send on its own connection that does not wait for a reply.
 */
void unsubscribeHeldSidsOnUninstall() {
  try {
    invalidateUpnpRequestsForDevice()
    Map<String, String> held = [:]
    UPNP_SUBSCRIPTION_KEYS.each { String key ->
      String sid = getSid(key)
      if(sid) { held[key] = sid }
    }
    if(held.isEmpty()) { return }
    Map endpoint = getUpnpEndpoint()
    String host = endpoint.host as String
    String port = (endpoint.port ?: '1400').toString()
    if(!host) { return }
    logDebug("Releasing ${held.size()} UPnP subscription(s) before removal")
    held.each { String key, String sid ->
      try {
        String message = "UNSUBSCRIBE ${upnpEventUrlForSidKey(key)} HTTP/1.1\r\nHOST: ${host}:${port}\r\nSID: ${sid}\r\nConnection: close\r\n\r\n"
        interfaces.rawSocket.connect([timeout: 3000, inputReader: { InputStream input, Closure parseCallback -> input.read(new byte[256]) }], host, Integer.parseInt(port))
        interfaces.rawSocket.sendMessage(message)
        pauseExecution(100)
        interfaces.rawSocket.close()
      } catch(Exception e) {
        logDebug("Could not release the ${key} subscription: ${e.message}")
      }
    }
  } catch(Exception e) {
    logDebug("Could not release UPnP subscriptions before removal: ${e.message}")
  }
}
void installed() {
  // installed() runs inside addChildDevice before the hub commits this device. Keep network setup in the app's
  // post-creation sequencer, after the device can receive events.
  sendPlayerPreferencesToParent()
}
void updated() {
  // The app formats the republish requested by handleSettingsUpdate with the stored preferences, from a callback that
  // can run before this execution ends, so it must hold the new preferences first.
  sendPlayerPreferencesToParent()
  handleSettingsUpdate()
}

void initialize() {
  timedExecution('initialize') { initializeTimed() }
}

void initializeTimed() {
  String dni = device?.getDeviceNetworkId()?.toString()
  if(!dni) {
    logWarn('Cannot initialize this player because its device network ID is missing')
    return
  }
  synchronizeTrackPositionPreference()
  Boolean firstSinceLoad = claimFirstLoadStartup(dni)
  if(firstSinceLoad) { preparePlayerInitialization(false) }
  requestPlayerStartup(firstSinceLoad ? 'firstSinceLoad' : 'manual', firstSinceLoad)
}

/**
 * Called by the app after it changed this player's provisioned data. An address change reconnects the
 * player; a change to its secondaries only reconciles its child devices.
 */
void provisioningDataChanged(Boolean endpointChanged) {
  if(endpointChanged == true) {
    preparePlayerInitialization(false)
  } else {
    reconcileChildDevices()
  }
}

/** The driver keeps the boot decision in the app; a missing app falls back to local setup. */
void requestPlayerStartup(String reason, Boolean firstSinceLoad) {
  String dni = device?.getDeviceNetworkId()?.toString()
  openStartupNotifyReportWindow()
  try {
    if(parent == null) { throw new IllegalStateException('parent app is unavailable') }
    parent.playerInitRequested(dni, reason)
    if(firstSinceLoad) {
      runIn(STARTUP_FALLBACK_SECONDS, 'startupFallbackCheck', [overwrite: true, data: [dni: dni]])
    }
  } catch(Exception e) {
    logWarn("Could not request startup through the parent app (${reason}): ${e.message}; setting up locally")
    if(!firstSinceLoad) { preparePlayerInitialization(isCatalogRefreshOwner()) }
    performNetworkInitialization()
    reevaluateZgtElection()
  }
}

/**
 * A lost or stalled app session must not leave a player permanently uninitialized. A player the app still lists as
 * queued or active keeps waiting, but only up to STARTUP_FALLBACK_MAX_WAIT_SECONDS from its first check.
 */
void startupFallbackCheck(Map data = [:]) {
  String dni = data?.dni?.toString() ?: device?.getDeviceNetworkId()?.toString()
  if(playerSetUpThisLoad()) { return }
  Long waitingSince = data?.waitingSince instanceof Number ? ((Number)data.waitingSince).longValue() : now()
  String status = 'unknown'
  try {
    if(parent != null) { status = parent.playerStartupStatus(dni)?.toString() ?: 'unknown' }
  } catch(Exception e) {
    logWarn("Could not read parent startup status for ${dni}: ${e.message}")
  }
  if(status in ['queued', 'active'] && now() - waitingSince < STARTUP_FALLBACK_MAX_WAIT_SECONDS * 1000L) {
    runIn(STARTUP_FALLBACK_SECONDS, 'startupFallbackCheck', [overwrite: true, data: [dni: dni, waitingSince: waitingSince]])
    return
  }
  if(status == 'done') { return }
  logWarn("Parent startup session is ${status} for ${dni} after ${(now() - waitingSince).intdiv(1000L)} s; falling back to direct player setup")
  performNetworkInitialization()
  reevaluateZgtElection()
}

// =============================================================================
// Player profile: capabilities and household, read from the speaker's local API
// =============================================================================
@Field static final Integer PLAYER_PROFILE_MAX_ATTEMPTS = 3
@Field static final Integer PLAYER_PROFILE_RETRY_SECONDS = 20

/**
 * The app creates a player from household topology alone, which has neither the player's capabilities nor
 * its household ID. The player reads them itself, off the creation path, and finishes the capability-dependent
 * setup when they arrive.
 */
void requestPlayerProfile(Integer attempt, String initToken = null) {
  if(initToken == null) {
    // A new initialization: responses and retries from an earlier one carry a different token and are dropped.
    initToken = UUID.randomUUID().toString()
    runtimeState[PROFILE_INIT_TOKEN_RUNTIME_KEY] = initToken
  } else if(!isCurrentProfileInitToken(initToken)) {
    logDebug('Dropping a player profile request from an earlier initialization')
    return
  }
  String deviceIp = getDeviceIpForUrl()
  if(!deviceIp) {
    logDebug('Player profile request skipped; deviceIp is not set yet')
    settleStartupWork('full', initToken, 'profile', true)
    return
  }
  Map params = [uri: "https://${deviceIp}:1443/api/v1/players/local/info",
    headers: ['X-Sonos-Api-Key': '123e4567-e89b-12d3-a456-426655440000'],
    requestContentType: 'application/json', contentType: 'application/json', ignoreSSLIssues: true, timeout: 10]
  try {
    logDebug("Requesting player profile (attempt ${attempt})")
    asynchttpGet('playerProfileCallback', params, [attempt: attempt, requestedAt: now(), initToken: initToken])
  } catch(Exception e) {
    logDebug("Could not dispatch the player profile request: ${e.message}")
    schedulePlayerProfileRetry(attempt, initToken, "dispatch failed: ${e.message}")
  }
}

Boolean isCurrentProfileInitToken(String initToken) {
  return initToken != null && initToken == runtimeState[PROFILE_INIT_TOKEN_RUNTIME_KEY]?.toString()
}

void playerProfileCallback(AsyncResponse response, Map data) {
  String initToken = data?.initToken?.toString()
  if(!isCurrentProfileInitToken(initToken)) {
    logDebug('Ignoring a player profile response from an earlier initialization')
    return
  }
  Integer attempt = (data?.attempt ?: 1) as Integer
  Long elapsed = data?.requestedAt != null ? now() - (data.requestedAt as Long) : null
  if(response == null || response.hasError()) {
    schedulePlayerProfileRetry(attempt, initToken, "status=${response?.status}, error=${response?.getErrorMessage()}")
    return
  }
  try {
    Map info = response.getJson() as Map
    Map profileDevice = info?.device instanceof Map ? (Map)info.device : [:]
    String householdId = info?.householdId?.toString()
    if(!householdId || !(profileDevice.capabilities instanceof Collection)) {
      schedulePlayerProfileRetry(attempt, initToken, 'the response had no household ID or capabilities')
      return
    }
    Boolean hadHtPlayback = hasHTPlaybackCapability()
    setDeviceDataValue('capabilities', new ArrayList((Collection)profileDevice.capabilities).toString())
    setHouseholdId(householdId)
    String modelDisplayName = profileDevice.modelDisplayName?.toString()
    if(modelDisplayName) { setDeviceDataValue('modelDisplayName', modelDisplayName) }
    logDebug("Player profile read in ${elapsed ?: 'unknown'} ms: capabilities=${profileDevice.capabilities}")
    if(!hadHtPlayback && hasHTPlaybackCapability()) {
      if(isStartupPhaseRunning('full', initToken)) {
        addStartupWork('full', initToken, 'subscribe:htControl')
        subscribeToHtControlEvents(initToken, 'full')
      } else {
        subscribeToHtControlEvents()
      }
    }
    settleStartupWork('full', initToken, 'profile', false)
  } catch(Exception e) {
    schedulePlayerProfileRetry(attempt, initToken, "could not parse the response: ${e.message}")
  }
}

void schedulePlayerProfileRetry(Integer attempt, String initToken, String reason) {
  if(attempt >= PLAYER_PROFILE_MAX_ATTEMPTS) {
    logWarn("Could not read the player profile after ${attempt} attempts (${reason}); capability-dependent features stay unavailable until the player is initialized again")
    settleStartupWork('full', initToken, 'profile', true)
    return
  }
  logDebug("Player profile attempt ${attempt} failed (${reason}); retrying in ${PLAYER_PROFILE_RETRY_SECONDS}s")
  runIn(PLAYER_PROFILE_RETRY_SECONDS, 'retryPlayerProfile', [data: [attempt: attempt + 1, initToken: initToken], overwrite: true])
}

void retryPlayerProfile(Map data) {
  requestPlayerProfile((data?.attempt ?: 1) as Integer, data?.initToken?.toString())
}

/**
 * Any player whose power source is known may ask for the household ZGT subscription. The app grants it to a battery
 * player only when no mains-powered player is available.
 */
Boolean isZgtElectionEligible() {
  String hasBattery = device.getDataValue(HAS_BATTERY_DEVICE_KEY)
  return hasBattery != null && (hasBattery.equalsIgnoreCase('false') || hasBattery.equalsIgnoreCase('true'))
}

void handleSettingsUpdate() {
  // Pure settings-save path — no purge, no ZGT clear, no parent turn, no UPnP invalidate
  reconcileChildDevices()
  synchronizeTrackPositionPreference()
  migrationCleanup()
  pruneOrphanedDriverPersistence()
  // As 0.11.7 did on every save: a newly disabled trackData or artist/album/track attribute is cleared now, not at
  // the next initialization.
  clearDisabledTrackAttributes()
  if(getId()) {
    groupsRegistryInitialization()
    favoritesMapInitialization()
  }
  sendParentAppRequest('needCurrentlyPlayingStates')
  syncDiagnosticState()
}

/** Send the app-required settings to the parent after updated() finishes. */
void sendPlayerPreferencesToParent() {
  String dni = device?.getDeviceNetworkId()?.toString()
  if(!dni) { return }
  Map<String, Object> preferences = [
    disableAlbumArtEvents: getDisableAlbumArtEvents(),
    disableArtistAlbumTrackEvents: getDisableArtistAlbumTrackEvents(),
    disableTrackDataEvents: getDisableTrackDataEvents(),
    enableTrackPositionUpdates: getEnableTrackPositionUpdates(),
    includeTrackDataMetaData: getIncludeTrackDataMetaData(),
    chimeBeforeHighPriorityTTS: getChimeBeforeHighPriorityTTS(),
    chimeBeforeStandardPriorityTTS: getChimeBeforeStandardPriorityTTS(),
    ttsBoostAmount: getTTSBoostAmount(),
    enableAirPlayUnmuteVolumeFix: getEnableAirPlayUnmuteVolumeFix()
  ]
  try {
    timedParentCall('playerPreferencesUpdated') { parent.playerPreferencesUpdated([deviceDni: dni, preferences: preferences]) }
  } catch(Exception e) {
    logWarn("Could not send player preference snapshot to parent for ${dni}: ${e.message}")
  }
}





/** Clear obsolete bridge attributes before local initialization. */
void clearLegacyBridgeAttributesForInitialization() {
  timedExecution('clearLegacyBridgeAttributesForInitialization') { clearLegacyBridgeAttributesForInitializationTimed() }
}

void clearLegacyBridgeAttributesForInitializationTimed() {
  String dni = device.getDeviceNetworkId()
  clearLegacyBridgeCurrentStates()
  logDebug("Cleared stale bridge attributes for ${dni} before fresh initialization snapshot")
}

/** Local preparation is kept separate so the app can pace every player's network setup. */
void preparePlayerInitialization(Boolean preserveZgtOwned) {
  timedExecution('preparePlayerInitialization') { preparePlayerInitializationTimed(preserveZgtOwned) }
}

void preparePlayerInitializationTimed(Boolean preserveZgtOwned) {
  synchronized(runtimeState) {
    cancelPositionPoll()
    runtimeState.remove('lastTransportPlaybackSnapshot')
    runtimeState.remove(PLAYBACK_SOURCE_RUNTIME_KEY)
    runtimeState.remove(STATION_BINDING_RUNTIME_KEY)
    runtimeState.remove(TRACK_METADATA_BINDING_RUNTIME_KEY)
    runtimeState.remove(METADATA_PARSE_CACHE_RUNTIME_KEY)
    runtimeState.remove(TRACK_DATA_STABLE_STATE_RUNTIME_KEY)
    runtimeState.remove(TRANSPORT_STATUS_SNAPSHOT_KEY)
    runtimeState.remove('avtMatchKeys')
    runtimeState.remove('latestMatchSeq')
    runtimeState.remove('avtFieldMarks')
    runtimeState.remove('modeWrites')
    runtimeState.remove('observedModes')
    runtimeState.remove('pendingAnnouncement')
    runtimeState.remove('pendingAnnouncementRequest')
    runtimeState.avtFloor = stampParentPayload([:]).sequence
  }
  runtimeState.remove(INITIALIZED_RUNTIME_KEY)
  // Each step is timed so execution timers show which one costs the seconds this takes at boot.
  if(isWebsocketConnected() || runtimeState[WS_CONNECT_PENDING_STATE_KEY] == true) {
    try { timedExecution('prepare.wsClose') { wsClose() } }
    catch(Exception e) { logDebug("Could not close WebSocket before player initialization: ${e.message}") }
  }
  timedExecution('prepare.resetWebSocketRecoveryState') { resetWebSocketRecoveryState() }
  runtimeState.remove(WS_CONNECT_PENDING_STATE_KEY)
  timedExecution('prepare.setWebSocketStatus') { setWebSocketStatus('closed') }
  timedExecution('prepare.clearPendingCommands') { clearPendingCommandsForInitialization() }
  timedExecution('prepare.clearPlayerSubscriptions') { clearPlayerSubscriptionsForInitialization(preserveZgtOwned) }
  synchronized(runtimeState) { runtimeState.remove(AVT_SENT_RUNTIME_KEY) }
  timedExecution('prepare.migrateLegacyRuntimeState') { migrateLegacyRuntimeState() }
  clearLegacyBridgeAttributesForInitialization()
  reconcileChildDevices()
  runtimeState[LOCAL_PREP_RUNTIME_KEY] = true
}

/** Network setup used by the sequencer and the lost-session fallback. */
void performNetworkInitialization() {
  timedExecution('performNetworkInitialization') { performNetworkInitializationTimed() }
}

void performNetworkInitializationTimed() {
  runtimeState[ZGT_ELIGIBLE_RUNTIME_KEY] = isZgtElectionEligible()
  if(runtimeState[CATALOG_REFRESH_OWNER_RUNTIME_KEY] != true) {
    runtimeState[CATALOG_REFRESH_OWNER_RUNTIME_KEY] = false
  }
  subscribeToMrRcEvents()
  subscribeToMrGrcEvents()
  if(hasHTPlaybackCapability()) { subscribeToHtControlEvents() }
  subscribeToAVTransport()
  wsConnect()
  scheduleWebsocketHealthCheck()
  requestPlayerProfile(1)
  runtimeState[INITIALIZED_RUNTIME_KEY] = true
  syncDiagnosticState()
}

/** Subscribe to the household-only services after the app has elected this player. */
void startupSubscribeZgt(String token) {
  timedExecution('startupSubscribeZgt') { startupSubscribeZgtTimed(token) }
}

void startupSubscribeZgtTimed(String token) {
  if(!timedExecution('zgt.beginStartupPhase') { beginStartupPhase('zgt', token, ['subscribe:zgt', 'subscribe:alarmClock']) }) { return }
  runtimeState[ZGT_ELIGIBLE_RUNTIME_KEY] = timedExecution('zgt.isZgtElectionEligible') { isZgtElectionEligible() }
  runtimeState[CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true
  // The app waits for a topology report for this election. A lease that is still live would send none.
  timedExecution('zgt.releaseHeldSids') { releaseHeldSidsForFreshSubscribe(['zgt', 'alarmClock']) }
  timedExecution('zgt.subscribeToZgtEvents') { subscribeToZgtEvents(token, 'zgt') }
  timedExecution('zgt.subscribeToAlarmClockEvents') { subscribeToAlarmClockEvents(token, 'zgt') }
}

/**
 * Release any lease this player still holds for these services, so the SUBSCRIBE that follows is a new one and
 * the speaker sends its full initial NOTIFY. The UNSUBSCRIBE carries the SID captured now and runs first in this
 * player's request queue; its completion deletes only that SID, never the new one.
 */
void releaseHeldSidsForFreshSubscribe(List<String> sidKeys) {
  sidKeys.each { String sidKey ->
    if(getSid(sidKey) == null) { return }
    enqueueUnsubscribeForHeldSid(sidKey)
    deleteSid(sidKey)
  }
}

/**
 * Start the per-player network setup after the app has paced this player. With onlyIfIdle (a hub load recovery),
 * a player that is busy sets nothing up and acknowledges 'busy', so the app asks again once the work has finished.
 */
void startupFullInit(String token, Boolean onlyIfIdle = false) {
  timedExecution('startupFullInit') { startupFullInitTimed(token, onlyIfIdle) }
}

void startupFullInitTimed(String token, Boolean onlyIfIdle = false) {
  if(token && onlyIfIdle == true && !playerWorkIdle()) {
    sendStartupPhaseAck('busy', token, false)
    return
  }
  if(!token || !beginStartupPhase('full', token, ['subscribe:renderingControl', 'subscribe:groupRenderingControl',
      'subscribe:avTransport', 'websocket', 'profile'])) { return }
  try {
    startFullPlayerServices(token)
  } catch(Exception e) {
    // The parent polls running phases for up to 90 seconds. Release this one
    // before reporting the error, even if some callbacks are still in flight.
    completeStartupPhase('full', token, true)
    logError("Player startup failed during full initialization: ${e}")
  }
}

void startFullPlayerServices(String token) {
  Boolean preserveZgtOwned = isCatalogRefreshOwner()
  if(runtimeState[LOCAL_PREP_RUNTIME_KEY] != true || runtimeState[INITIALIZED_RUNTIME_KEY] == true) {
    runtimeState[STARTUP_PREPARING_RUNTIME_KEY] = true
    try { preparePlayerInitialization(preserveZgtOwned) }
    finally { runtimeState.remove(STARTUP_PREPARING_RUNTIME_KEY) }
  }
  runtimeState[PROFILE_INIT_TOKEN_RUNTIME_KEY] = token
  runtimeState[ZGT_ELIGIBLE_RUNTIME_KEY] = timedExecution('full.isZgtElectionEligible') { isZgtElectionEligible() }
  timedExecution('full.subscribeToMrRcEvents') { subscribeToMrRcEvents(token, 'full') }
  timedExecution('full.subscribeToMrGrcEvents') { subscribeToMrGrcEvents(token, 'full') }
  if(hasHTPlaybackCapability()) {
    addStartupWork('full', token, 'subscribe:htControl')
    timedExecution('full.subscribeToHtControlEvents') { subscribeToHtControlEvents(token, 'full') }
  }
  timedExecution('full.subscribeToAVTransport') { subscribeToAVTransport(token, 'full') }
  timedExecution('full.wsConnect') { wsConnect() }
  settleStartupWebSocketIfOpen(token)
  timedExecution('full.scheduleWebsocketHealthCheck') { scheduleWebsocketHealthCheck() }
  timedExecution('full.requestPlayerProfile') { requestPlayerProfile(1, token) }
  runtimeState[INITIALIZED_RUNTIME_KEY] = true
  timedExecution('full.syncDiagnosticState') { syncDiagnosticState() }
}

/**
 * A socket that opened before the full phase began reported its open status while no phase was running, so that
 * report counted for nothing, and wsConnect() returns early for an open socket. Count it here. A connect still in
 * flight is settled by its own status callback, because the phase is running by then.
 */
void settleStartupWebSocketIfOpen(String token) {
  if(isWebsocketConnected()) { settleStartupWork('full', token, 'websocket', false) }
}

/**
 * No-op the app times during startup: after a hub start, a call into a player can wait seconds before it runs, and
 * startup holds until such calls return promptly.
 */
Boolean startupResponsive() { return true }

/** Only the elected owner reads the notification service and refreshes shared catalogs. */
void startupRefreshCatalogs(String token) {
  timedExecution('startupRefreshCatalogs') { startupRefreshCatalogsTimed(token) }
}

void startupRefreshCatalogsTimed(String token) {
  if(!beginStartupPhase('catalogs', token, ['subscribe:contentDirectory', 'browse:favorites', 'browse:playlists'])) { return }
  if(!isCatalogRefreshOwner()) {
    completeStartupPhase('catalogs', token, true)
    return
  }
  subscribeToContentDirectory(token, 'catalogs')
  refreshUpnpMediaCatalogs()
}

/**
 * Whether a hub load recovery may set this player up now. A full setup clears queued and active transport commands,
 * announcement and restore state, and volume fades, so the recovery waits until none is in progress.
 */
Boolean playerWorkIdle() {
  String deviceId = getId()
  if(deviceId && (volumeFadeState.containsKey(deviceId) || pendingGroupedPlayerVolumes.containsKey(deviceId))) { return false }
  synchronized(runtimeState) {
    Object queued = runtimeState[TRANSPORT_QUEUE_KEY]
    if(queued instanceof Collection && !((Collection)queued).isEmpty()) { return false }
    return PLAYER_WORK_RUNTIME_KEYS.every { String key -> runtimeState[key] == null }
  }
}

/** Read-only status used by the app's hard timeout and by the driver's recovery timer. */
Boolean startupBusy() {
  synchronized(runtimeState) {
    String token = runtimeState[STARTUP_TOKEN_RUNTIME_KEY]?.toString()
    Map<String, Map> phases = runtimeState[STARTUP_PHASES_RUNTIME_KEY] instanceof Map
        ? (Map<String, Map>)runtimeState[STARTUP_PHASES_RUNTIME_KEY] : [:]
    return phases.values().any { Map phase -> phase?.token?.toString() == token && phase?.status == 'running' }
  }
}

/**
 * Read-only check the app makes before reusing a persisted election: a driver reload clears the owner flag and
 * the held SIDs, so only a player that still owns the role and holds a live ZGT lease counts.
 */
Boolean startupOwnsZgt() {
  return timedExecution('startupOwnsZgt') { startupOwnsZgtTimed() } as Boolean
}

Boolean startupOwnsZgtTimed() {
  return isCatalogRefreshOwner() && subValid('zgt')
}

/** Allow NOTIFY counts to reach the app for a bounded window after this player takes part in startup. */
void openStartupNotifyReportWindow() {
  runtimeState[STARTUP_NOTIFY_REPORT_UNTIL_RUNTIME_KEY] = now() + STARTUP_NOTIFY_REPORT_WINDOW_MS
}

Boolean startupNotifyReportWindowOpen() {
  Object until = runtimeState[STARTUP_NOTIFY_REPORT_UNTIL_RUNTIME_KEY]
  return until instanceof Number && now() < ((Number)until).longValue()
}

/** Ownership release cancels the owner-only work, so a phase waiting on it can never finish: retire it. */
void retireZgtOwnedStartupPhases() {
  synchronized(runtimeState) {
    if(!(runtimeState[STARTUP_PHASES_RUNTIME_KEY] instanceof Map)) { return }
    Map<String, Map> phases = (Map<String, Map>)runtimeState[STARTUP_PHASES_RUNTIME_KEY]
    ['zgt', 'catalogs'].each { String phaseName ->
      Map phase = phases[phaseName]
      if(phase?.status == 'running') {
        phase.status = 'cancelled'
        phase.finishedAt = now()
      }
    }
  }
}

Boolean beginStartupPhase(String phaseName, String token, Collection<String> initialWork) {
  if(!phaseName || !token) { return false }
  openStartupNotifyReportWindow()
  synchronized(runtimeState) {
    String previousToken = runtimeState[STARTUP_TOKEN_RUNTIME_KEY]?.toString()
    if(previousToken != token) {
      Set<String> retiredTokens = runtimeState[RETIRED_STARTUP_TOKENS_RUNTIME_KEY] instanceof Set
          ? (Set<String>)runtimeState[RETIRED_STARTUP_TOKENS_RUNTIME_KEY] : new HashSet<String>()
      if(retiredTokens.contains(token)) { return false }
      Map<String, Map> previousPhases = runtimeState[STARTUP_PHASES_RUNTIME_KEY] instanceof Map
          ? (Map<String, Map>)runtimeState[STARTUP_PHASES_RUNTIME_KEY] : [:]
      Long abandonBefore = now() - STARTUP_PHASE_ABANDON_MS
      if(previousToken && previousPhases.values().any { Map phase ->
        phase?.status == 'running' && ((phase.startedAt ?: 0L) as Long) > abandonBefore
      }) { return false }
      if(previousToken) { retiredTokens.add(previousToken) }
      runtimeState[RETIRED_STARTUP_TOKENS_RUNTIME_KEY] = retiredTokens
      runtimeState[STARTUP_TOKEN_RUNTIME_KEY] = token
      runtimeState[STARTUP_PHASES_RUNTIME_KEY] = new LinkedHashMap<String, Map>()
    }
    Map<String, Map> phases = (Map<String, Map>)runtimeState[STARTUP_PHASES_RUNTIME_KEY]
    Map existing = phases[phaseName]
    if(existing?.token?.toString() == token && existing.status in ['running', 'done']) { return false }
    phases[phaseName] = [token: token, status: 'running', pending: new LinkedHashSet<String>(initialWork ?: []),
      degraded: false, startedAt: now()]
    return true
  }
}

void addStartupWork(String phaseName, String token, String workName) {
  synchronized(runtimeState) {
    if(runtimeState[STARTUP_TOKEN_RUNTIME_KEY]?.toString() != token) { return }
    if(!(runtimeState[STARTUP_PHASES_RUNTIME_KEY] instanceof Map)) { return }
    Map<String, Map> phases = (Map<String, Map>)runtimeState[STARTUP_PHASES_RUNTIME_KEY]
    Map phase = phases[phaseName]
    if(phase?.token?.toString() == token && phase.status == 'running') {
      ((Set<String>)phase.pending).add(workName)
    }
  }
}

void settleStartupWork(String phaseName, String token, String workName, Boolean degraded) {
  Boolean complete = false
  Boolean phaseDegraded = false
  synchronized(runtimeState) {
    if(runtimeState[STARTUP_TOKEN_RUNTIME_KEY]?.toString() != token) { return }
    if(!(runtimeState[STARTUP_PHASES_RUNTIME_KEY] instanceof Map)) { return }
    Map<String, Map> phases = (Map<String, Map>)runtimeState[STARTUP_PHASES_RUNTIME_KEY]
    Map phase = phases[phaseName]
    if(phase?.token?.toString() != token || phase.status != 'running') { return }
    ((Set<String>)phase.pending).remove(workName)
    if(degraded == true) { phase.degraded = true }
    if(((Set<String>)phase.pending).isEmpty()) {
      phase.status = 'done'
      phase.finishedAt = now()
      phaseDegraded = phase.degraded == true
      complete = true
    }
  }
  if(complete) { sendStartupPhaseAck(phaseName, token, phaseDegraded) }
}

void completeStartupPhase(String phaseName, String token, Boolean degraded) {
  Boolean complete = false
  synchronized(runtimeState) {
    if(runtimeState[STARTUP_TOKEN_RUNTIME_KEY]?.toString() != token) { return }
    if(!(runtimeState[STARTUP_PHASES_RUNTIME_KEY] instanceof Map)) { return }
    Map<String, Map> phases = (Map<String, Map>)runtimeState[STARTUP_PHASES_RUNTIME_KEY]
    Map phase = phases[phaseName]
    if(phase?.token?.toString() != token || phase.status != 'running') { return }
    phase.status = 'done'
    phase.degraded = degraded == true || phase.degraded == true
    phase.finishedAt = now()
    complete = true
  }
  if(complete) { sendStartupPhaseAck(phaseName, token, degraded == true) }
}

void sendStartupPhaseAck(String phaseName, String token, Boolean degraded) {
  String dni = device?.getDeviceNetworkId()?.toString()
  try {
    if(parent == null) { throw new IllegalStateException('parent app is unavailable') }
    parent.playerStartupPhaseComplete(dni, phaseName, token, degraded == true)
  } catch(Exception e) {
    logWarn("Could not acknowledge startup phase ${phaseName} for ${dni}: ${e.message}")
  }
}

Boolean isStartupPhaseRunning(String phaseName, String token) {
  synchronized(runtimeState) {
    if(runtimeState[STARTUP_TOKEN_RUNTIME_KEY]?.toString() != token) { return false }
    if(!(runtimeState[STARTUP_PHASES_RUNTIME_KEY] instanceof Map)) { return false }
    Map<String, Map> phases = (Map<String, Map>)runtimeState[STARTUP_PHASES_RUNTIME_KEY]
    return phases[phaseName]?.token?.toString() == token && phases[phaseName]?.status == 'running'
  }
}

void completeStartupSubscription(Map request, Boolean success, Boolean terminal) {
  String token = request?.startupToken?.toString()
  String phaseName = request?.startupPhase?.toString()
  String sidKey = request?.sidKey?.toString()
  if(!token || !phaseName || !sidKey || !terminal) { return }
  settleStartupWork(phaseName, token, "subscribe:${sidKey}".toString(), success != true)
}

/** Current startup browse context, if a mediated catalog phase is still waiting for results. */
Map currentStartupBrowseContext() {
  synchronized(runtimeState) {
    String token = runtimeState[STARTUP_TOKEN_RUNTIME_KEY]?.toString()
    Map<String, Map> phases = runtimeState[STARTUP_PHASES_RUNTIME_KEY] instanceof Map
        ? (Map<String, Map>)runtimeState[STARTUP_PHASES_RUNTIME_KEY] : [:]
    Map phase = phases.catalogs
    if(token && phase?.token?.toString() == token && phase.status == 'running') {
      return [startupToken: token, startupPhase: 'catalogs']
    }
    return [:]
  }
}

/** Complete one asynchronous startup catalog browse on success or terminal failure. */
void settleStartupCatalogBrowse(Map data, String catalogType, Boolean degraded) {
  String token = data?.startupToken?.toString()
  if(!token || data?.startupPhase?.toString() != 'catalogs') { return }
  settleStartupWork('catalogs', token, "browse:${catalogType}".toString(), degraded == true)
}

/** Startup work waiting on a browse that was already in flight when the catalog phase asked for one. */
void rememberStartupBrowseWaiter(String catalogType, Map startupContext) {
  if(!catalogType || !(startupContext?.startupToken)) { return }
  runtimeState["catalogStartupWaiter:${catalogType}".toString()] = new LinkedHashMap(startupContext)
}

void settleStartupBrowseWaiter(String catalogType, Boolean degraded) {
  Object waiter = runtimeState.remove("catalogStartupWaiter:${catalogType}".toString())
  if(waiter instanceof Map) { settleStartupCatalogBrowse((Map)waiter, catalogType, degraded == true) }
}

/** A browse finished: settle its own startup work and any work that waited on it. */
void finishStartupCatalogBrowse(Map data, String catalogType, Boolean degraded) {
  settleStartupCatalogBrowse(data, catalogType, degraded == true)
  settleStartupBrowseWaiter(catalogType, degraded == true)
}







void clearPlayerSubscriptionsForInitialization(Boolean preserveZgtOwned = false) {
  String dni = device.getDeviceNetworkId()
  if(!dni) { return }
  List<String> keysToClear = UPNP_SUBSCRIPTION_KEYS.findAll { String key ->
    !preserveZgtOwned || !ZGT_OWNED_SID_KEYS.contains(key)
  }
  List<String> held = keysToClear.findAll { String key -> subValid(key) || getSid(key) != null }
  unschedule('repairMissingUpnpSubscriptions')
  unschedule('resubscribeReportServices')
  invalidateUpnpRequestsForDevice()
  // Release every subscription this player holds. Each request captures its SID now, so the local deletes
  // below cannot starve it.
  held.each { String key -> enqueueUnsubscribeForHeldSid(key) }
  // Forgetting the pending tokens makes any NOTIFY from the subscriptions being released recognizable as orphaned.
  getPendingSubscribeTokens().clear()
  // Synchronous local delete after generation bump — stale callbacks are guarded by generation
  keysToClear.each { String key -> deleteSid(key) }
}

void enqueueUnsubscribeForHeldSid(String sidKey) {
  switch(sidKey) {
    case 'avTransport': unsubscribeFromAVTransport(); break
    case 'renderingControl': unsubscribeFromMrRcEvents(); break
    case 'groupRenderingControl': unsubscribeFromMrGrcEvents(); break
    case 'htControl': unsubscribeFromHtControlEvents(); break
    case 'zgt': unsubscribeFromZgtEvents(); break
    case 'contentDirectory': unsubscribeFromContentDirectory(); break
    case 'alarmClock': unsubscribeFromAlarmClockEvents(); break
    default: break
  }
}

String newSubscriptionToken() {
  return UUID.randomUUID().toString().replace('-', '').substring(0, 12)
}

ConcurrentHashMap<String, String> getPendingSubscribeTokens() {
  return (ConcurrentHashMap<String, String>)runtimeState.computeIfAbsent(PENDING_SUBSCRIBE_TOKENS_RUNTIME_KEY) { String key -> new ConcurrentHashMap<String, String>() }
}

/**
 * Every fresh SUBSCRIBE carries its own callback token, so a lease whose response was lost and that a retry
 * replaced can be told from the replacement. The token only counts while its SID is still pending.
 */
String issueSubscribeToken(String sidKey) {
  String token = newSubscriptionToken()
  getPendingSubscribeTokens().put(sidKey, token)
  return token
}

void clearPendingSubscribeToken(String sidKey) {
  getPendingSubscribeTokens().remove(sidKey)
}

String upnpEventUrlForSidKey(String sidKey) {
  return [avTransport: MRAVT_EVENTS, renderingControl: MRRC_EVENTS, groupRenderingControl: MRGRC_EVENTS, zgt: ZGT_EVENTS, htControl: HTCONTROL_EVENTS,
    contentDirectory: CONTENT_DIRECTORY_EVENTS, alarmClock: ALARM_CLOCK_EVENTS][sidKey]
}

/** The token in the callback path of a NOTIFY request line ("NOTIFY /avt/<token> HTTP/1.1"), or null. */
String notifyPathToken(Map headers) {
  String requestLine = headers?.keySet()?.find { Object key -> key?.toString()?.startsWith('NOTIFY ') }?.toString()
  if(!requestLine) { return null }
  List<String> parts = requestLine.tokenize(' ')
  if(parts.size() < 2) { return null }
  List<String> segments = parts[1].tokenize('/')
  return segments.size() >= 2 ? segments[1] : null
}

/**
 * True when a NOTIFY belongs to a subscription this player holds: its SID is the stored one, or its callback
 * path carries the token of the SUBSCRIBE still waiting for its response (which settles a NOTIFY that arrives
 * before that response is processed). Anything else is an orphan left on the speaker by an earlier player or initialization; it is
 * dropped and released with an UNSUBSCRIBE for its own SID.
 */
Boolean acceptNotifySubscription(String serviceType, Map headers) {
  String sidKey = NOTIFY_SERVICE_SID_KEYS[serviceType]
  if(sidKey == null) { return true }
  String notifySid = headers['SID']?.toString()?.trim()
  String storedSid = getSid(sidKey)
  if(notifySid && storedSid && notifySid == storedSid) { return true }
  String pathToken = notifyPathToken(headers)
  String pendingToken = getPendingSubscribeTokens().get(sidKey)
  if(pathToken && pendingToken && pathToken == pendingToken) { return true }
  if(runtimeState[INITIALIZED_RUNTIME_KEY] != true) {
    // Held SIDs live in memory, so after a driver reload this player knows none of its subscriptions: the NOTIFY
    // may well be a live one. Do not release it; set the player up again, which subscribes afresh.
    countDiagnostic("notifyRejectedBeforeSetup:${serviceType}".toString())
    if(scheduleInitializeAfterReloadOnce()) {
      logDebug("Ignoring a UPnP ${serviceType} NOTIFY the driver cannot place after a reload; initializing the player")
    }
    return false
  }
  countDiagnostic("notifyRejectedOrphan:${serviceType}".toString())
  logDebug("Ignoring UPnP ${serviceType} NOTIFY from an orphaned subscription; sid=${notifySid ?: 'none'}, pathToken=${pathToken ?: 'none'}")
  if(notifySid) { unsubscribeOrphanedSid(sidKey, notifySid) }
  return false
}

/** The first thing after a driver reload that shows subscriptions are out there: set the player up again. */
void initializeAfterReload() {
  if(runtimeState[INITIALIZED_RUNTIME_KEY] == true) { return }
  String dni = device?.getDeviceNetworkId()?.toString()
  if(!dni) { return }
  if(!claimFirstLoadStartup(dni)) { return }
  if(runtimeState[LOCAL_PREP_RUNTIME_KEY] != true) { preparePlayerInitialization(false) }
  requestPlayerStartup('firstSinceLoad', true)
}

/**
 * Claim this load's single first-since-load request. initialize() and the reload path share the flag, so
 * whichever runs first sends the check-in and the other does nothing.
 */
Boolean claimFirstLoadStartup(String dni) {
  synchronized(runtimeState) {
    String seenKey = "${INIT_SEEN_RUNTIME_PREFIX}${dni}".toString()
    if(runtimeState[seenKey] == true) { return false }
    runtimeState[seenKey] = true
    return true
  }
}

/** Queue at most one reload check-in per load, and none once initialize() has claimed the first request. */
Boolean scheduleInitializeAfterReloadOnce() {
  String dni = device?.getDeviceNetworkId()?.toString()
  if(!dni) { return false }
  synchronized(runtimeState) {
    if(runtimeState["${INIT_SEEN_RUNTIME_PREFIX}${dni}".toString()] == true) { return false }
    if(runtimeState[RELOAD_INIT_SCHEDULED_RUNTIME_KEY] == true) { return false }
    runtimeState[RELOAD_INIT_SCHEDULED_RUNTIME_KEY] = true
  }
  runIn(2, 'initializeAfterReload', [overwrite: true])
  return true
}

void unsubscribeOrphanedSid(String sidKey, String sid) {
  Long nowMillis = now()
  ConcurrentHashMap<String, Long> seen = (ConcurrentHashMap<String, Long>)runtimeState.computeIfAbsent(ORPHAN_UNSUBSCRIBED_RUNTIME_KEY) { String key -> new ConcurrentHashMap<String, Long>() }
  Long previous = seen.get(sid)
  if(previous != null && nowMillis - previous < ORPHAN_UNSUBSCRIBE_SUPPRESS_MILLIS) { return }
  if(seen.size() >= 64) { seen.clear() }
  seen.put(sid, nowMillis)
  logDebug("Releasing an orphaned ${sidKey} subscription (${sid}) left on the speaker by an earlier player")
  enqueueUpnpRequest('unsubscribe', null, null, sidKey, null, null, upnpEventUrlForSidKey(sidKey), [orphanSid: sid])
}

/** Clear work owned by this player only at an explicit device initialization. */
void clearPendingCommandsForInitialization() {
  String playerId = getId()
  String dni = device.getDeviceNetworkId()
  if(playerId) {
    pendingGroupedPlayerVolumes.remove(playerId)
  }
  cancelVolumeFade()

  // Every unschedule and atomicState write costs a database round trip (about 170 ms each on a C-7 at boot), so
  // cleanup of what older releases left behind runs only until the runtime migration has been recorded.
  Boolean legacyCleanupDone = device.getDataValue(RUNTIME_MIGRATION_MARKER_KEY) == RUNTIME_MIGRATION_VERSION
  // Older releases persisted command queues, request tokens and playback readings in state/atomicState.
  // Remove them before migrateLegacyRuntimeState() can copy them back into runtimeState.
  ['pendingParentAppTtsRequests', 'pendingParentCoordinatorCommands',
   'activeParentCoordinatorCommand', 'parentCommandSequence',
   'favoriteLoadRequestId', 'playlistLoadRequestId', 'playlistAddRequestId', 'queueBrowseRequestId',
   'playbackState', 'playbackStateObservedAt', 'htControlTosLinkConnected', 'htControlObservedAt',
    TRANSPORT_QUEUE_KEY, TRANSPORT_ACTIVE_KEY, TRANSPORT_DRAIN_SCHEDULED_KEY,
   'groupAnnouncementStream', 'announcementPlaybackRestore', 'directStreamTtsRestore',
   ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY, 'streamTransportIntentGuid',
   'announcementVolumeRestoreSent', 'announcementVolumeRestoreVerify',
   'transportSnapshotVersion', 'transportSnapshotFieldVersions', 'pendingAnnouncementAvtEvents',
   'consumedAnnouncementAvtSeqs'].each { String key ->
    if(!legacyCleanupDone) {
      state.remove(key)
      atomicState.remove(key)
    }
    runtimeState.remove(key)
  }
  if(!legacyCleanupDone) {
    ['drainParentCoordinatorCommandQueue', 'retryParentCoordinatorCommand', 'flushParentAppRequests',
     'flushPendingGroupTopologyOperationEvents', 'relayZgtToParent', 'relayParsedUpnpToParent', 'relayAvtToParent',
     'relayCoordinatorEventsRequest', 'relayCatalogSnapshotsToParent', 'publishPlayerPreferenceSnapshot',
     'relayPlayerReadingToParent'].each { String retired ->
      unschedule(retired)
    }
    device.deleteCurrentState('sonosPlayerStateUpdate')
    device.deleteCurrentState('sonosPlayerAppRequest')
  }
  unschedule('drainTransportCommandQueue')
  unschedule('watchTransportCommand')
  unschedule('retryUnconfirmedTransportCommand')
  unschedule('transportCommandDeadline')
  unschedule('verifyAnnouncementVolumeRestore')
  // clearPlayerSubscriptionsForInitialization(), which preparation runs next, invalidates the UPnP queue.
  logDebug("Cleared pending player commands for initialization (${dni})")
}



void configure() {
  invalidateUpnpRequestsForDevice()
  migrateLegacyRuntimeState()
  pruneOrphanedDriverPersistence()
  migrationCleanup()
  synchronizeTrackPositionPreference()
  reconcileChildDevices()
}

void clearLegacyBridgeCurrentStates() {
  try { device.deleteCurrentState('zgtCurrentTopology') } catch(Exception ignored) { }
  try { device.deleteCurrentState('avtTransport') } catch(Exception ignored) { }
  try { device.deleteCurrentState('grcGroupControl') } catch(Exception ignored) { }
  try { device.deleteCurrentState('rcDeviceControl') } catch(Exception ignored) { }
}

void reconcileChildDevices() {
  timedExecution('reconcileChildDevices') { reconcileChildDevicesTimed() }
}

void reconcileChildDevicesTimed() {
  // Remove transient parent-app bridge attributes from existing devices.
  device.deleteCurrentState('sonosPlayerStateUpdate')
  device.deleteCurrentState('sonosPlayerAppRequest')
  clearLegacyBridgeCurrentStates()
  // Remove the retired audio clip progress state from devices upgraded from
  // versions that exposed it as a current state.
  // These diagnostics are stored in State Variables and are not exposed as
  // device Current States. Remove values created by earlier development builds.
  ['playbackState', 'playbackStateObservedAt', 'lastError'].each { String name ->
    device.deleteCurrentState(name)
  }
  // Apply child device preferences synchronously (no-ops when devices already exist)
  createRemoveCrossfadeChildDevice(getCreateCrossfadeChildDevice())
  createRemoveShuffleChildDevice(getCreateShuffleChildDevice())
  createRemoveRepeatOneChildDevice(getCreateRepeatOneChildDevice())
  createRemoveRepeatAllChildDevice(getCreateRepeatAllChildDevice())
  createRemoveMuteChildDevice(getCreateMuteChildDevice())
  createRemoveBatteryStatusChildDevice(getCreateBatteryStatusChildDevice())
  createRemoveFavoritesChildDevice(getCreateFavoritesChildDevice())
  createRemovePlaylistChildDevice(getCreatePlaylistChildDevice())
  createRemoveQueueChildDevice(getCreateQueueChildDevice())
  createRemoveSleepTimerChildDevice(getCreateSleepTimerChildDevice())
  createRemoveRightChannelChildDevice(getCreateRightChannelChildDevice())
  createRemoveNightModeChildDevice(getCreateNightModeChildDevice())
  createRemoveSpeechEnhancementChildDevice(getCreateSpeechEnhancementChildDevice())
  clearDisabledTrackAttributes()
  // Re-initialize in-memory data structures (static fields cleared on JVM restart)
  // Guard: these methods use getId() as a ConcurrentHashMap key, which throws NPE if null.
  if(getId()) {
    groupsRegistryInitialization()
    favoritesMapInitialization()
    if(getCreateSleepTimerChildDevice()) { getSleepTimer() }
  }
}

void synchronizeTrackPositionPreference() {
  synchronized(runtimeState) { cancelPositionPoll() }
  if(!getEnableTrackPositionUpdates()) {
    clearDisabledAttribute('trackPosition', 0L)
    clearDisabledAttribute('trackPositionUpdated', 0L)
  } else {
    Map snapshot = runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY] instanceof Map
        ? (Map)runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY] : null
    if(snapshot?.playbackState?.toString() == 'PLAYBACK_STATE_PLAYING') {
      scheduleTrackPositionQuery()
    } else if(device.currentValue('status')?.toString() == 'playing') {
      getPlaybackStatus()
    }
  }
}

// One job per player: either the next sample or a lease timeout for the current request.
// Called with the runtime monitor held.
private void cancelPositionPoll() {
  if(runtimeState.remove(TRACK_POSITION_POLL_TOKEN_KEY) != null) { unschedule('queryTrackPosition') }
}

void scheduleTrackPositionQuery() {
  synchronized(runtimeState) {
    if(!getEnableTrackPositionUpdates() ||
        runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY]?.playbackState != 'PLAYBACK_STATE_PLAYING') {
      cancelPositionPoll()
    } else if(!runtimeState.containsKey(TRACK_POSITION_POLL_TOKEN_KEY)) {
      armPositionPoll(TRACK_POSITION_POLL_INTERVAL_SECONDS)
    }
  }
}

private String armPositionPoll(Integer seconds) {
  String token = UUID.randomUUID().toString()
  runIn(seconds, 'queryTrackPosition', [overwrite: true, data: [token: token]])
  runtimeState[TRACK_POSITION_POLL_TOKEN_KEY] = token
  return token
}

@CompileStatic
private static List<String> positionIdentity(Map transport) {
  return [transport?.currentUri?.toString(), transport?.trackUri?.toString(), transport?.track?.toString()]
}

void queryTrackPosition(Map data = [:]) {
  Map request
  synchronized(runtimeState) {
    if(data.token != runtimeState[TRACK_POSITION_POLL_TOKEN_KEY]) { return }
    runtimeState.remove(TRACK_POSITION_POLL_TOKEN_KEY)
    if(!getEnableTrackPositionUpdates() ||
        runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY]?.playbackState != 'PLAYBACK_STATE_PLAYING') { return }
    Map transport = runtimeState.lastTransportPlaybackSnapshot as Map
    if(!transport?.trackUri && !transport?.currentUri) { scheduleTrackPositionQuery(); return }
    request = [requestToken: armPositionPoll(POSITION_WATCHDOG_SECONDS), identity: positionIdentity(transport),
        sequence: stampParentPayload([:]).sequence]
  }
  try {
    String host = getLocalUpnpHostForGroupOperation()
    if(!host) { finishPositionPoll(request); return }
    postAsyncHttp('trackPositionSoapCallback', getSoapActionParams(host, AVTransport, 'GetPositionInfo'), request)
  } catch(Exception e) {
    finishPositionPoll(request)
    logWarn("Could not dispatch position poll: ${e.message}")
  }
}

private void finishPositionPoll(Map request) {
  synchronized(runtimeState) {
    if(request?.requestToken && request.requestToken == runtimeState[TRACK_POSITION_POLL_TOKEN_KEY]) {
      runtimeState.remove(TRACK_POSITION_POLL_TOKEN_KEY)
      scheduleTrackPositionQuery()
    }
  }
}

void trackPositionSoapCallback(AsyncResponse response, Map data = null) {
  if(!data?.requestToken || data.requestToken != runtimeState[TRACK_POSITION_POLL_TOKEN_KEY]) { return }
  try {
    GPathResult reply = transportSoapReply(response, 'GetPositionInfo')
    if(reply == null) { return }
    Long millis = parseSonosTimeMillis(findDirectXmlChild(reply, 'RelTime')?.text()?.trim())
    String number = findDirectXmlChild(reply, 'Track')?.text()?.trim()
    String uri = normalizeAvtUri(findDirectXmlChild(reply, 'TrackURI')?.text()?.trim())
    if(millis == null) { return }
    synchronized(runtimeState) {
      Map transport = runtimeState.lastTransportPlaybackSnapshot as Map
      if(data.requestToken != runtimeState[TRACK_POSITION_POLL_TOKEN_KEY] || !getEnableTrackPositionUpdates() ||
          runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY]?.playbackState != 'PLAYBACK_STATE_PLAYING' ||
          positionIdentity(transport) != data.identity ||
          (transport.trackUri && uri && transport.trackUri != uri) ||
          (transport.track && number && transport.track.toString() != number)) { return }
      Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
          ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
      if(active != null && data.sequence != null && active.avtBoundary != null &&
          (data.sequence as Long) <= (active.avtBoundary as Long)) { return }
      observeTransportPlaybackStatus([itemId: uri ?: transport.trackUri ?: number, positionMillis: millis,
          sequence: data.sequence])
      runtimeState.lastTransportPlaybackSnapshot = transport + [positionMillis: millis, positionObservedAt: now()]
      setTrackPosition(millis.intdiv(1000L), now())
    }
  } finally {
    finishPositionPoll(data)
  }
}

@CompileStatic
Long parseSonosTimeMillis(String value) {
  if(!value || value == 'NOT_IMPLEMENTED') { return null }
  String[] parts = value.split(':')
  if(parts.length != 3) { return null }
  try {
    long hours = Long.parseLong(parts[0])
    long minutes = Long.parseLong(parts[1])
    BigDecimal seconds = new BigDecimal(parts[2])
    if(hours < 0L || minutes < 0L || minutes >= 60L || seconds < 0G || seconds >= 60G) { return null }
    double millis = (((double)hours * 3600.0d) + ((double)minutes * 60.0d) + seconds.doubleValue()) * 1000.0d
    return Math.round(millis)
  } catch(Exception ignored) {
    return null
  }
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
  if(device.getDataValue(RUNTIME_MIGRATION_MARKER_KEY) == RUNTIME_MIGRATION_VERSION) { return }
  try {
    ConcurrentHashMap<String, Object> runtime = getRuntimeState()
    Map<String, Object> legacyState = state as Map<String, Object>
    Map<String, Object> legacyAtomic = atomicState as Map<String, Object>
    LEGACY_RUNTIME_STATE_KEYS.each { String key ->
      Object value = legacyState[key] != null ? legacyState[key] : legacyAtomic[key]
      if(value != null) { runtime.putIfAbsent(key, value) }
      state.remove(key)
      atomicState.remove(key)
    }
  } catch(Exception e) {
    logWarn("Could not migrate legacy device state: ${e.message}")
    return
  }
  device.updateDataValue(RUNTIME_MIGRATION_MARKER_KEY, RUNTIME_MIGRATION_VERSION)
}

void setHiddenJsonRuntimeState(String name, Object value) {
  if(value == null) {
    runtimeState.remove(name)
    state.remove(name)
    return
  }
  runtimeState[name] = value
  state.remove(name)
}

void removeHiddenJsonRuntimeState(String name) {
  runtimeState.remove(name)
  state.remove(name)
}



void registerRinconId() {
  unschedule('registerRinconId')
}



/**
 * True once this load has set the player up (the app's full startup phase or the local fallback). Read-only;
 * the app also reads it to find players a topology report shows that have not been started.
 */
@CompileStatic
Boolean playerSetUpThisLoad() {
  return getRuntimeState().get(INITIALIZED_RUNTIME_KEY) == true
}

void scheduleWebsocketHealthCheck() {
  runIn(WS_HEALTH_CHECK_SECONDS, 'websocketHealthCheck', [overwrite: true])
}

void websocketHealthCheck() {
  try {
    if(runtimeState[WS_SHUTDOWN_KEY] == true) { return }
    if(!playerSetUpThisLoad()) {
      // Schedules survive a reboot or code save, but this load has not set the player up yet. Connecting here
      // would open the socket outside the app's startup sequence and report a not-yet-started player offline.
      // After a reboot initialize() has already asked the app; after a code save this asks it once. A speaker
      // that was unreachable is started by the app when a topology report lists it again.
      logDebug('WebSocket health check skipped; the app has not started this player since it loaded')
      scheduleInitializeAfterReloadOnce()
      return
    }
    if(runtimeState[WS_CONNECT_PENDING_STATE_KEY] == true) {
      // The connect watchdog normally handles this; this is the backstop if that job was lost.
      if(applyWebSocketStatus('closed', 'connecting')) {
        logWarn('WebSocket connection attempt exceeded timeout; retrying.')
        scheduleWebSocketReconnect()
      }
      return
    }

    if(!isWebsocketConnected()) {
      logDebug('WebSocket health check found the connection closed; reconnecting.')
      // Let the parent drop this player as ZGT subscriber so another eligible player takes over.
      runtimeState[ZGT_OFFLINE_REPORTED_RUNTIME_KEY] = true
      sendParentAppRequest('reportPlayerOffline')
      scheduleWebSocketReconnect()
      return
    }
    if(runtimeState.remove(ZGT_OFFLINE_REPORTED_RUNTIME_KEY) != null) { reevaluateZgtElection() }

    // Open but not subscribed means the subscribe request or its response was lost.
    if(getWsSubscriptionValue('audioClip') != 'Subscribed') {
      logWarn('WebSocket is open but the audioClip subscription is not confirmed; subscribing again.')
      subscribeToAudioClip()
    }
    repairMissingUpnpSubscriptions()
  } finally {
    if(runtimeState[WS_SHUTDOWN_KEY] != true) { scheduleWebsocketHealthCheck() }
    // Re-arm the state loop if its job was lost (a code save does not stop schedules, but a missed run would).
    syncDiagnosticState()
  }
}



void migrationCleanup() {
  unschedule('resubscribeToGMEvents')
  unschedule('registerRinconId')
  unschedule('checkSubscriptions')
  if(settings.disableTrackDataEvents == null) { settings.disableTrackDataEvents = true }
  if(settings.enableTrackPositionUpdates == null) { settings.enableTrackPositionUpdates = false }
  if(settings.includeTrackDataMetaData == null) { settings.includeTrackDataMetaData = false }
  if(settings.volumeAdjustAmountLow == null) { settings.volumeAdjustAmountLow = 5 }
  if(settings.volumeAdjustAmountMid == null) { settings.volumeAdjustAmountMid = 5 }
  if(settings.volumeAdjustAmount == null) { settings.volumeAdjustAmount = 5 }
  if(settings.ttsBoostAmount == null) { settings.ttsBoostAmount = 10 }
  if(settings.disableArtistAlbumTrackEvents == null) { settings.disableArtistAlbumTrackEvents = false }
  if(settings.disableAlbumArtEvents == null) { settings.disableAlbumArtEvents = true }
  if(settings.createCrossfadeChildDevice == null) { settings.createCrossfadeChildDevice = false }
  if(settings.createShuffleChildDevice == null) { settings.createShuffleChildDevice = false }
  if(settings.createRepeatOneChildDevice == null) { settings.createRepeatOneChildDevice = false }
  if(settings.createRepeatAllChildDevice == null) { settings.createRepeatAllChildDevice = false }
  if(settings.createBatteryStatusChildDevice == null) { settings.createBatteryStatusChildDevice = false }
  if(settings.createFavoritesChildDevice == null) { settings.createFavoritesChildDevice = false }
  if(settings.createPlaylistChildDevice == null) { settings.createPlaylistChildDevice = false }
  if(settings.createQueueChildDevice == null) { settings.createQueueChildDevice = false }
  if(settings.createRightChannelChildDevice == null) { settings.createRightChannelChildDevice = false }
  if(settings.createNightModeChildDevice == null) { settings.createNightModeChildDevice = false }
  if(settings.createSpeechEnhancementChildDevice == null) { settings.createSpeechEnhancementChildDevice = false }
  if(settings.chimeBeforeStandardPriorityTTS == null) {
    settings.chimeBeforeStandardPriorityTTS = settings.chimeBeforeTTS != null ? settings.chimeBeforeTTS : false
  }
  if(settings.chimeBeforeHighPriorityTTS == null) { settings.chimeBeforeHighPriorityTTS = false }
  if(settings.enableAirPlayUnmuteVolumeFix == null) { settings.enableAirPlayUnmuteVolumeFix = true }
  if(settings.createMuteChildDevice == null) { settings.createMuteChildDevice = false }
  // Whitelist prune now handles WS-* keys, endpoint URLs, event timestamps,
  // and stale sid-expiresFormatted keys (see pruneOrphanDeviceData).
  // Kept here only for explicit log-level transitions that need immediate cleanup.
}

void clearStaticDriverStateForCurrentDevice() {
  // Stop this device's in-flight UPnP work first so callbacks and queued
  // requests cannot keep using state that is about to be removed.
  retireUpnpRequestsForDevice()

  String playerId = getId()
  String dni = getDeviceDNI()

  // These registries are keyed by Hubitat's device ID and contain cached
  // catalogs, group membership, and volume-ramp bookkeeping for this player.
  if(playerId != null && playerId != '') {
    groupsRegistry?.remove(playerId)
    statesRegistry?.remove(playerId)
    volumeFadeState?.remove(playerId)
    pendingGroupedPlayerVolumes?.remove(playerId)
    groupVolumeFadeState?.remove(playerId)
    lastGroupVolumeFadeCallTime?.remove(playerId)
    zgtMemberHostByPlayerId?.remove(playerId)
  }

  // Runtime caches and retry/timestamp entries use this device's DNI as
  // their key or prefix; remove only entries owned by this device.
  if(dni != null && dni != '') {
    runtimeStateByDni?.remove(dni)
    PARENT_SEQUENCE_BY_DNI?.remove(dni)
    lastWsEventLog?.remove(dni)
    jsonSlurpers?.remove(dni)
    wsSubscriptionStatus?.keySet()?.removeAll { String key -> key.startsWith("${dni}-WS-") }
    eventTimestamps?.keySet()?.removeAll { String key -> key.startsWith("${dni}-") }
    subscriptionExpiryEpochs?.keySet()?.removeAll { String key -> key.startsWith("${dni}-") }
    Map upnpEntry = upnpRequestQueues?.get(dni)
    if(upnpEntry != null) {
      synchronized(upnpEntry.lock) {
        if(upnpEntry.active == null && (upnpEntry.queue as List<Map>).isEmpty()) { upnpRequestQueues.remove(dni, upnpEntry) }
      }
    }
    subscribeRetryAttempts?.keySet()?.removeAll { String key -> key.startsWith("${dni}-") }
  }

  // Release this player's household-level favorites/playlist delegate claim.
  releaseFavPlaylistDelegate()
}

void onUninstalled() {
  clearStaticDriverStateForCurrentDevice()
}




void groupsRegistryInitialization() {
  if(!(groupsRegistry instanceof ConcurrentHashMap)) {groupsRegistry = new ConcurrentHashMap<String, ArrayList<DeviceWrapper>>()}
  if(!groupsRegistry.containsKey(getId())) {groupsRegistry[getId()] = new ArrayList<DeviceWrapper>()}
}

void favoritesMapInitialization() {
  // Favorite and playlist catalogs are populated through UPnP ContentDirectory Browse.
  if(!(favoritesMap instanceof ConcurrentHashMap)) { favoritesMap = new ConcurrentHashMap<String, ConcurrentHashMap<String, LinkedHashMap>>() }
  if(!(playlistsMap instanceof ConcurrentHashMap)) { playlistsMap = new ConcurrentHashMap<String, ConcurrentHashMap<String, LinkedHashMap>>() }
}

// =============================================================================
// End Initialize and Configure
// =============================================================================



// =============================================================================
// Device Methods
// =============================================================================
@CompileStatic
void setRepeatMode(String mode) {
  logDebug("Setting repeat mode to ${mode}")
  if(routeGroupedPlaybackCommandToCoordinator('setRepeatMode', [mode])) { return }
  Map playModes = [
    'repeat': false,
    'repeatOne': false
  ]
  if(mode == 'repeat one') { playModes.repeatOne = true }
  if(mode == 'repeat all') { playModes.repeat = true }
  playerSetPlayModes(playModes)
}
@CompileStatic
void repeatOne() { setRepeatMode('repeat one') }
@CompileStatic
void repeatAll() { setRepeatMode('repeat all') }
@CompileStatic
void repeatNone() { setRepeatMode('off') }

@CompileStatic
void setCrossfade(String mode) {
  logDebug("Setting crossfade mode to ${mode}")
  if(routeGroupedPlaybackCommandToCoordinator('setCrossfade', [mode])) { return }
  Map playModes = mode == 'on' ? [ 'crossfade': true ] : [ 'crossfade': false ]
  playerSetPlayModes(playModes)
}
@CompileStatic
void enableCrossfade() { setCrossfade('on') }
@CompileStatic
void disableCrossfade() { setCrossfade('off') }

@CompileStatic
void setShuffle(String mode) {
  logDebug("Setting shuffle mode to ${mode}")
  if(routeGroupedPlaybackCommandToCoordinator('setShuffle', [mode])) { return }
  Map playModes = mode == 'on' ? [ 'shuffle': true ] : [ 'shuffle': false ]
  playerSetPlayModes(playModes)
}
@CompileStatic
void shuffleOn() { setShuffle('on') }
@CompileStatic
void shuffleOff() { setShuffle('off') }

@CompileStatic
void ungroupPlayer() { requestParentCoordinatorCommand('ungroupPlayer') }

/** Add one resolved player to this player's current Sonos group. */
void addPlayerToGroup(String playerIdentifier) {
  String identifier = playerIdentifier?.trim()
  if(!identifier) {
    logWarn('Cannot add player to group without a player identifier')
    return
  }
  requestParentCoordinatorCommand('addPlayerToGroup', [identifier])
}

void playText(String text, Object volume = null) {
  devicePlayText(text, normalizePublicPlaybackVolume(volume), null, 'playText')
}
// Public speech entry points. Volume is typed as Object to tolerate callers
// that pass Integer/Long/String (Rule Machine, webCoRE, user apps). Without
// this the @CompileStatic signature throws ClassCastException on any caller
// that doesn't hand us a literal BigDecimal.
void playTextAndRestore(String text, Object volume = null) {
  devicePlayText(text, normalizePublicPlaybackVolume(volume), null, 'playTextAndRestore')
}
void playTextAndResume(String text, Object volume = null) {
  devicePlayText(text, normalizePublicPlaybackVolume(volume), null, 'playTextAndResume')
}
void speak(String text, Object volume = null, String voice = null) {
  devicePlayText(text, normalizePublicPlaybackVolume(volume), voice, 'speak')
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

/** Optional playback volume compatibility: zero means omitted; -1 is retained as an explicit-zero sentinel. */
@CompileStatic
BigDecimal normalizePublicPlaybackVolume(Object volume) {
  BigDecimal normalized = coerceVolume(volume)
  if(normalized == null) { return null }
  if(normalized.compareTo(BigDecimal.ZERO) == 0) { return null }
  return normalized
}

@CompileStatic
void setTrack(String uri) {
  if(deferCommandToParentDuringGroupOperation('setTrack', [uri])) { return }
  if(routeGroupedPlaybackCommandToCoordinator('setTrack', [uri])) { return }
  componentSetStreamUrlLocal(uri)
}
void playTrack(String uri, Object volume = null) {
  BigDecimal normalizedVolume = normalizePublicPlaybackVolume(volume)
  // A clip plays on this speaker only, so it is decided here before any routing. Only the stream path follows the group
  // coordinator; the app's playTrackStream case calls devicePlayTrack there, which never decides again.
  if(hasAudioClipCapability() == true && shouldUseAnnouncementAudioClip('playTrack')) {
    playerLoadAudioClip(uri, normalizedVolume, 0, null, false, false)
    return
  }
  List args = [uri, normalizedVolume]
  if(deferCommandToParentDuringGroupOperation('playTrackStream', args) ||
      routeGroupedPlaybackCommandToCoordinator('playTrackStream', args)) { return }
  componentLoadStreamUrlLocal(uri, normalizedVolume)
}

@CompileStatic
void playTrackAndRestore(String uri, Object volume = null) {
  devicePlayTrackWithRestore(uri, normalizePublicPlaybackVolume(volume), 'playTrackAndRestore')
}

@CompileStatic
void playTrackAndResume(String uri, Object volume = null) {
  devicePlayTrackWithRestore(uri, normalizePublicPlaybackVolume(volume), 'playTrackAndResume')
}

void devicePlayTrackWithRestore(String uri, BigDecimal volume = null, String commandKey = 'playTrackAndRestore') {
  if(!uri) {
    logWarn('No URI provided to play')
    return
  }
  if(deferCommandToParentDuringGroupOperation(commandKey, [uri, volume])) { return }
  if(hasAudioClipCapability() == true && (isCurrentAirPlayAudioSource() || shouldUseAnnouncementAudioClip(commandKey))) {
    playerLoadAudioClip(uri, volume, 0, null, false, false)
  } else {
    playAnnouncementStream(uri, 0, volume, false)
  }
}

void devicePlayText(String text, BigDecimal volume = null, String voice = null, String commandKey = 'speak') {
  logDebug("Speak request entered; command=${commandKey}, hasText=${text != null && text.toString().trim() != ''}, requestedVolume=${volume}, voiceSpecified=${voice != null && voice != ''}, audioClipCapability=${hasAudioClipCapability()}")
  if(!text) {
    logWarn('No text provided to play')
    return
  }
  if(deferCommandToParentDuringGroupOperation(commandKey, [text, volume, voice])) {
    logDebug('Speak request deferred to the parent app during an active group operation')
    return
  }
  LinkedHashMap tts = textToSpeech(text, voice)
  String streamUrl = tts?.uri?.toString()
  Integer ttsDuration = coerceClipDuration(tts?.duration) ?: 30
  Boolean useAudioClip = hasAudioClipCapability() == true &&
      (isCurrentAirPlayAudioSource() || shouldUseAnnouncementAudioClip(commandKey))
  logDebug("Speak TTS generated; command=${commandKey}, route=${useAudioClip ? 'local-audioClip' : 'stream-restore'}, hasUri=${streamUrl != null && streamUrl != ''}, duration=${ttsDuration}")
  if(!streamUrl) {
    componentPlayTextWithRestoreLocal(text, volume, voice)
    return
  }
  if(useAudioClip) {
    playerLoadAudioClip(streamUrl, volume, ttsDuration, UUID.randomUUID().toString(), getChimeBeforeStandardPriorityTTS(), true)
  } else {
    playAnnouncementStream(streamUrl, ttsDuration, volume)
  }
}

Boolean isAirPlayAudioSource(String audioSource) {
  String normalized = audioSource?.toLowerCase(Locale.ROOT)
  return normalized?.contains('airplay:') == true || normalized?.contains('linein.airplay') == true
}

/** A stream replaces an AirPlay session and UPnP cannot restore it, so announcements overlay AirPlay in every mode. */
Boolean isCurrentAirPlayAudioSource() {
  return isAirPlayAudioSource(getPlaybackSourceUri())
}

/**
 * The playback source internal decisions use (AirPlay overlay, HDMI signal policy, takeover fallback, diagnostics):
 * the source this player last classified from its own AVTransport, whatever the published audioSource attribute
 * shows. Before this code load has observed a transport (after a code save or hub restart), or while the player is a
 * follower, it is the persisted attribute that carries the transport source.
 */
String getPlaybackSourceUri() {
  Object observed = runtimeState[PLAYBACK_SOURCE_RUNTIME_KEY]
  if(observed != null) { return observed.toString() }
  return getPersistedPlaybackSourceUri()
}

/** The published attribute holding the transport source; the only place internal policy reads it. */
String getPersistedPlaybackSourceUri() {
  // Until the first transport report after the upgrade sets transportURI, audioSource still holds the transport URI
  // the previous version published (the revision 7 seed can run before this driver is installed).
  return (device.currentValue('transportURI') ?: device.currentValue('audioSource'))?.toString()
}

String getAnnouncementModeForCommand(String commandKey = 'speak') {
  String raw = device?.getDataValue('announcementCommandModes')?.toString()
  if(raw) {
    try {
      Object parsed = getSharedJsonSlurper().parseText(raw)
      if(parsed instanceof Map) {
        String mode = ((Map)parsed)[commandKey]?.toString()?.trim()
        if(mode in ['automatic', 'alwaysNonInterrupting', 'alwaysCoordinatorStream']) { return mode }
      }
    } catch(Exception ignored) { }
  }
  return 'alwaysNonInterrupting'
}

/** Ask the controller app for the shared group/player announcement policy. */
Boolean shouldUseAnnouncementAudioClip(String commandKey = 'speak') {
  String mode = getAnnouncementModeForCommand(commandKey)
  if(mode == 'alwaysNonInterrupting') { return true }
  if(mode == 'alwaysCoordinatorStream') { return false }
  String audioSource = getPlaybackSourceUri()
  if(isAirPlayAudioSource(audioSource)) { return true }
  String status = device.currentValue('status')?.toString()?.toLowerCase(Locale.ROOT)
  String transportStatus = device.currentValue('transportStatus')?.toString()?.toLowerCase(Locale.ROOT)
  Boolean hdmiSource = audioSource?.startsWith('x-sonos-htastream:') == true
  String signalStatus = hdmiSource ? device.currentValue('audioSourceSignalStatus')?.toString() : null
  if(signalStatus in ['signal', 'no-signal']) { return signalStatus == 'signal' }
  return status in ['playing', 'buffering'] || transportStatus == 'playing'
}



// =============================================================================
// Slow-execution diagnostics
// A parent.* call, UPnP socket callback or election callback that takes over SLOW_EXECUTION_THRESHOLD_MS logs a WARN
// naming it. Counters aggregate every player of this driver and log once a minute at debug.
// =============================================================================
@Field static final Long SLOW_EXECUTION_THRESHOLD_MS = 1000L
@Field static final Long DIAGNOSTIC_COUNTER_WINDOW_MS = 60000L
@Field static final String DIAGNOSTIC_WINDOW_START_KEY = '@windowStart'
@Field static final ConcurrentHashMap<String, Long> DIAGNOSTIC_COUNTERS = new ConcurrentHashMap<String, Long>()

/** True when an execution took longer than the threshold. */
@CompileStatic
Boolean isSlowExecution(Long elapsedMs, Long thresholdMs = SLOW_EXECUTION_THRESHOLD_MS) {
  return elapsedMs != null && elapsedMs > thresholdMs
}

/** Log a WARN when `name` ran longer than the threshold; returns true when it did. */
Boolean reportSlowExecution(String name, Long startedAt, Long thresholdMs = SLOW_EXECUTION_THRESHOLD_MS) {
  Long elapsed = now() - startedAt
  logExecutionTimer(name, elapsed)
  if(!isSlowExecution(elapsed, thresholdMs)) { return false }
  if(executionTimersEnabled()) { logWarn("Slow execution: ${name} took ${elapsed} ms (threshold ${thresholdMs} ms)") }
  return true
}

/** Run body and report it when it was slow. Whatever the body returns is returned. */
Object timedExecution(String name, Closure body) {
  Long startedAt = now()
  try { return body.call() }
  finally { reportSlowExecution(name, startedAt) }
}

/** Test and diagnostics hook: forget every counter and start a new window. */
void resetDiagnosticCounters() {
  synchronized(DIAGNOSTIC_COUNTERS) { DIAGNOSTIC_COUNTERS.clear() }
}

/** Finish the counter window when it is over and return its counts; null while it is still open. */
Map<String, Long> rollDiagnosticCounters(Long nowMs) {
  Map<String, Long> finished = null
  synchronized(DIAGNOSTIC_COUNTERS) {
    Long windowStart = DIAGNOSTIC_COUNTERS.get(DIAGNOSTIC_WINDOW_START_KEY)
    if(windowStart == null) {
      DIAGNOSTIC_COUNTERS.put(DIAGNOSTIC_WINDOW_START_KEY, nowMs)
      return null
    }
    if(nowMs - windowStart < DIAGNOSTIC_COUNTER_WINDOW_MS) { return null }
    finished = new TreeMap<String, Long>()
    List<String> keys = new ArrayList<String>(DIAGNOSTIC_COUNTERS.keySet())
    keys.each { String key ->
      if(key != DIAGNOSTIC_WINDOW_START_KEY) { finished.put(key, DIAGNOSTIC_COUNTERS.remove(key)) }
    }
    DIAGNOSTIC_COUNTERS.put(DIAGNOSTIC_WINDOW_START_KEY, nowMs)
  }
  return finished
}

/** Count one occurrence of `name` in the current one-minute window; the previous window is logged at debug when it ends. */
void countDiagnostic(String name, Long nowMs = now()) {
  Map<String, Long> finished = rollDiagnosticCounters(nowMs)
  if(finished != null && !finished.isEmpty()) {
    logDebug("Counts for the last minute (all players): ${finished.collect { String key, Long count -> "${key}=${count}" }.join(', ')}")
  }
  synchronized(DIAGNOSTIC_COUNTERS) {
    DIAGNOSTIC_COUNTERS.put(name, (DIAGNOSTIC_COUNTERS.get(name) ?: 0L) + 1L)
  }
}

/** Time one call into the parent app. */
Object timedParentCall(String method, Closure call) {
  return timedExecution("parent.${method}".toString(), call)
}

/** Stamp a parent-bound payload with this driver load's epoch and the next per-DNI sequence. */
Map stampParentPayload(Map payload, Long minSequence = 0L) {
  String dni = device?.getDeviceNetworkId()
  Long next
  synchronized(PARENT_SEQUENCE_BY_DNI) {
    Long candidate = (PARENT_SEQUENCE_BY_DNI.get(dni) ?: 0L) + 1L
    next = Math.max(candidate, minSequence)
    PARENT_SEQUENCE_BY_DNI.put(dni, next)
  }
  payload.put('epoch', DRIVER_EPOCH)
  payload.put('sequence', next)
  return payload
}

/**
 * Send a request to the parent app. The call is direct: the app's entry point only stores data and returns
 * (or schedules its own callback), so nothing here waits on another device.
 */
Boolean sendParentAppRequest(String action, Map args = [:], Map observedStamp = null) {
  String dni = device?.getDeviceNetworkId()
  if(!dni || parent == null) { return false }
  Map payload = [version: 1, channel: 'playerAppRequest', sourceDni: dni, action: action,
    args: args ?: [:], requestId: UUID.randomUUID().toString()]
  if(observedStamp != null) {
    payload.put('epoch', observedStamp.epoch)
    payload.put('sequence', observedStamp.sequence)
  } else {
    stampParentPayload(payload)
  }
  logTrace("Sending parent app request action=${action}, eventRequestId=${payload.requestId}, ttsRequestId=${args?.requestId ?: 'none'}, sourceDni=${dni}")
  try { return timedParentCall('playerAppRequest') { parent.playerAppRequest(payload) } as Boolean }
  catch(Exception e) {
    logWarn("parent.playerAppRequest failed for ${action}: ${e.message}")
    return false
  }
}

/** Parent asks eligible players to repeat their election request after the subscriber was evicted. */
void reevaluateZgtElection() {
  if(runtimeState[ZGT_ELIGIBLE_RUNTIME_KEY] != true) { return }
  countDiagnostic('zgtElectionRequested')
  sendParentAppRequest('requestZgtElection')
}

/**
 * Record the election revision an answer carries. Returns false for one older than a revision already acted on,
 * so a delayed answer or release from an earlier election cannot undo a later one.
 */
Boolean acceptZgtRevision(Long revision) {
  Long incoming = revision ?: 0L
  synchronized(runtimeState) {
    Long seen = (runtimeState[ZGT_REVISION_RUNTIME_KEY] ?: 0L) as Long
    if(incoming < seen) {
      logDebug("Ignoring a ZGT election answer for revision ${incoming}; revision ${seen} was already acted on")
      return false
    }
    runtimeState[ZGT_REVISION_RUNTIME_KEY] = incoming
    return true
  }
}

/**
 * Give up the household ZGT, AlarmClock and ContentDirectory subscriptions; only the elected subscriber may hold them. Work that
 * would restore them is cancelled too: queued subscribe/renew requests, retries and renewal timers. A SUBSCRIBE
 * already in flight is released when its response arrives (see completeUpnpCurrent).
 */
void releaseZgtOwnership(Long revision) {
  Long startedAt = now()
  try { releaseZgtOwnershipTimed(revision) }
  finally { reportSlowExecution('releaseZgtOwnership', startedAt) }
}

void releaseZgtOwnershipTimed(Long revision) {
  countDiagnostic('zgtRelease')
  if(!acceptZgtRevision(revision)) { return }
  retireZgtOwnedStartupPhases()
  // A player that holds nothing has nothing to cancel: skip the scheduler calls (six unschedules) and queue scan.
  if(!holdsZgtOwnedWork()) {
    logDebug('Nothing to release; this player holds no ZGT or AlarmClock subscription or work')
    return
  }
  runtimeState[CATALOG_REFRESH_OWNER_RUNTIME_KEY] = false
  cancelZgtOwnedSubscriptionWork()
  if(getSid('zgt')) {
    logDebug('Releasing the ZoneGroupTopology subscription; this player is not the elected subscriber')
    unsubscribeFromZgtEvents()
  }
  if(getSid('alarmClock')) { unsubscribeFromAlarmClockEvents() }
  if(getSid(CONTENT_DIRECTORY_SUBSCRIPTION_KEY)) { unsubscribeFromContentDirectory() }
}

/**
 * True when this player owns the catalog/ZGT role, holds an owned SID, or has such a request queued or
 * in flight. Retries and renewals of these subscriptions are only issued by an owner or a holder, so a player that
 * answers false has no timer to cancel.
 */
Boolean holdsZgtOwnedWork() {
  if(isCatalogRefreshOwner()) { return true }
  if(ZGT_OWNED_SID_KEYS.any { String key -> getSid(key) != null }) { return true }
  Map entry = upnpRequestQueues.get(getDNI())
  if(entry == null) { return false }
  synchronized(entry.lock) {
    Map active = entry.active as Map
    if(active != null && ZGT_OWNED_SID_KEYS.contains(active.sidKey as String)) { return true }
    return ((List<Map>)entry.queue).any { Map queued -> ZGT_OWNED_SID_KEYS.contains(queued.sidKey as String) }
  }
}

void cancelZgtOwnedSubscriptionWork() {
  ['retryUpnpZgt', 'retryUpnpAlarmClock', 'subscribeToZgtEvents', 'resubscribeToZgtEvents',
   'subscribeToAlarmClockEvents', 'resubscribeToAlarmClockEvents', 'retryContentDirectorySubscription',
   'subscribeToContentDirectory', 'resubscribeToContentDirectory'].each { String method -> unschedule(method) }
  Map entry = upnpRequestQueues.get(getDNI())
  if(entry == null) { return }
  synchronized(entry.lock) {
    ((List<Map>)entry.queue).removeAll { Map queued ->
      ZGT_OWNED_SID_KEYS.contains(queued.sidKey as String) && queued.operation != 'unsubscribe'
    }
  }
}

/** Parent's answer to requestZgtElection, delivered from an app-side scheduled execution. */
void zgtElectionResult(String result, Long revision) {
  Long startedAt = now()
  try { zgtElectionResultTimed(result, revision) }
  finally { reportSlowExecution('zgtElectionResult', startedAt) }
}

void zgtElectionResultTimed(String result, Long revision) {
  countDiagnostic("zgtElectionResult:${result ?: 'none'}".toString())
  logDebug("Parent ZGT readiness response for ${getDeviceDNI()}: ${result ?: 'none'} (revision ${revision})")
  if(!acceptZgtRevision(revision)) { return }
  if(result != 'proceed' || runtimeState[ZGT_ELIGIBLE_RUNTIME_KEY] != true) {
    // Lost or never won the election: a ZGT or AlarmClock subscription still held here is a duplicate.
    releaseZgtOwnership(revision)
    return
  }
  // A repeated proceed for a player that already owns the catalog and holds a live ZGT subscription changes nothing.
  Boolean alreadyOwner = isCatalogRefreshOwner() && subValid('zgt')
  runtimeState[CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true
  subscribeToZgtEvents()
  // The ZGT election winner also owns the single AlarmClock subscription; no second election.
  subscribeToAlarmClockEvents()
  subscribeToContentDirectory()
  if(alreadyOwner) {
    logDebug('Already the catalog owner with an accepted ZGT subscription; not browsing the catalogs again')
    return
  }
  // Startup's refresh ran before ownership was known, so browse now that this player owns it.
  refreshUpnpMediaCatalogs()
}


void playHighPriorityTTS(String text, Object volume = null, String voice = null) {
  BigDecimal normalizedVolume = normalizePublicPlaybackVolume(volume)
  if(deferCommandToParentDuringGroupOperation('playHighPriorityTTS', [text, normalizedVolume, voice])) { return }
  if(hasAudioClipCapability() == true && shouldUseAnnouncementAudioClip('playHighPriorityTTS')) {
    LinkedHashMap tts = textToSpeech(text, voice)
    Integer ttsDuration = coerceClipDuration(tts?.duration) ?: 0
    playerLoadAudioClipHighPriority(tts.uri as String, normalizedVolume, UUID.randomUUID().toString(),
        ttsDuration, getChimeBeforeHighPriorityTTS(), true)
  } else {
    componentPlayTextWithRestoreLocal(text, normalizedVolume, voice)
  }
}

@CompileStatic
void playHighPriorityTrack(String uri, Object volume = null) {
  BigDecimal normalizedVolume = normalizePublicPlaybackVolume(volume)
  if(hasAudioClipCapability() == true && shouldUseAnnouncementAudioClip('playHighPriorityTrack')) {
    playerLoadAudioClipHighPriority(uri, normalizedVolume, null, 0, false, false)
  } else {
    List args = [uri, normalizedVolume]
    if(deferCommandToParentDuringGroupOperation('playHighPriorityTrackStream', args) ||
        routeGroupedPlaybackCommandToCoordinator('playHighPriorityTrackStream', args)) { return }
    componentPlayHighPriorityTrackLocal(uri, normalizedVolume)
  }
}

/** Cancel this player's active regular-priority audioClip announcement, if one is playing. */
void stopAnnouncement() {
  requestAnnouncementStop(false)
}

/** Cancel this player's active high-priority audioClip announcement, if one is playing. */
void stopHighPriorityAnnouncement() {
  requestAnnouncementStop(true)
}

/** The app owns the audioClip queue, so it decides whether a matching clip is active and answers with cancelAudioClip. */
void requestAnnouncementStop(Boolean highPriority) {
  sendParentAppRequest('stopAudioClip', [highPriority: highPriority == true])
}

/** Parent app callback: ask Sonos to cancel one audioClip over this player's WebSocket. */
void cancelAudioClip(String sonosClipId, String correlationId = null) {
  if(!sonosClipId) { return }
  Map command = [namespace: 'audioClip:1', command: 'cancelAudioClip', playerId: getId()]
  String json = JsonOutput.toJson([command, [id: sonosClipId]])
  try {
    interfaces.webSocket.sendMessage(json)
    logDebug("Requested cancelAudioClip for announcement ${correlationId ?: sonosClipId}")
  } catch(Exception e) {
    logWarn("Could not cancel audioClip ${sonosClipId}: ${e.message}")
  }
}

void devicePlayTextNoRestore(String text, BigDecimal volume = null, String voice = null) {
  volume = normalizePublicPlaybackVolume(volume)
  if(deferCommandToParentDuringGroupOperation('speakNoRestore', [text, volume, voice])) { return }
  if(routeGroupedPlaybackCommandToCoordinator('playAnnouncementTextNoRestore', [text, volume, voice])) { return }
  componentPlayTextNoRestoreLocal(text, getAnnouncementVolume(volume, true) as BigDecimal, voice)
}

// -----------------------------------------------------------------------------
// Announcement state and its lock
//
// announcementLock() guards compound reads and writes of the announcement and
// snapshot keys in runtimeState (groupAnnouncementStream, announcementPlaybackSnapshot,
// announcementPlaybackRestore, directStreamTtsRestore, pendingGroupAnnouncementTakeover).
// It is deliberately not the runtimeState monitor, which the hot parse() queues use.
// Under the lock, code only reads and writes that data and records what to do next
// in a plan Map. After the lock is released, executeAnnouncementPlan() logs, restores
// volume, dispatches SOAP and publishes progress to the parent.
// Lock order: announcementLock, then (briefly) the runtimeState monitor. Never the reverse.
// -----------------------------------------------------------------------------
Object announcementLock() {
  String key = device?.getDeviceNetworkId() ?: ''
  Object lock = announcementLocks.get(key)
  if(lock == null) {
    Object created = new Object()
    lock = announcementLocks.putIfAbsent(key, created) ?: created
  }
  return lock
}

Map newAnnouncementPlan() {
  return [logs: [], volumeRestore: null, soap: null, progress: [], play: false]
}

void planAnnouncementLog(Map plan, String level, String message) {
  ((List)plan.logs) << [level, message]
}

void executeAnnouncementPlan(Map plan) {
  if(plan == null) { return }
  ((List)plan.logs).each { Object entry ->
    List item = (List)entry
    String message = item[1]?.toString()
    switch(item[0]) {
      case 'warn': logWarn(message); break
      case 'info': logInfo(message); break
      default: logDebug(message)
    }
  }
  Map volumeRestore = plan.volumeRestore as Map
  if(volumeRestore != null) {
    if(volumeRestore.forceRestore == true) {
      restoreTemporaryAnnouncementVolume(volumeRestore.correlationId?.toString(),
          volumeRestore.previousVolume as Integer, volumeRestore.announcementVolume as Integer, true)
    } else {
      restoreTemporaryAnnouncementVolume(volumeRestore.correlationId?.toString(),
          volumeRestore.previousVolume as Integer, volumeRestore.announcementVolume as Integer)
    }
  }
  Map soap = plan.soap as Map
  if(soap != null) {
    Map data = soap.data as Map
    String restoreId = data?.correlationId?.toString()
    Map failure = null
    // Ownership check and non-blocking asynchttp submission are one critical section with the code that
    // starts a new announcement (which clears the restore), so a stale plan cannot touch the speaker after a
    // newer announcement took ownership. Parent calls (progress) stay outside the lock.
    synchronized(announcementLock()) {
      Map active = runtimeState.announcementPlaybackRestore instanceof Map
          ? (Map)runtimeState.announcementPlaybackRestore : null
      if(restoreId != null && active?.correlationId?.toString() != restoreId) {
        logDebug("Dropping stale announcement restore request ${restoreId}; ownership changed")
      } else {
        try {
          postSonosSoapAsync(soap.callback?.toString(), soap.params as Map, data)
        } catch(Exception e) {
          failure = newAnnouncementPlan()
          planCompleteAnnouncementRestore(failure, restoreId, false, "${data?.stage}-dispatch-failed".toString())
        }
      }
    }
    if(failure != null) { executeAnnouncementPlan(failure) }
  }
  ((List)plan.progress).each { Object entry ->
    Map progress = (Map)entry
    publishGroupAnnouncementProgress(progress.correlationId?.toString(), progress.phase?.toString(), progress.details as Map)
  }
}

/**
 * Announcement interruption readiness. A usable snapshot describes the transport:
 * a URI plus a real state. Position is validated separately: a seekable source
 * needs a captured position so restoration resumes where the interruption
 * began, and that capture must not depend on the opt-in position-polling
 * preference (CR-13).
 */
private Boolean announcementSnapshotUsable(Map snapshot) {
  return snapshot?.transportState == 'NO_MEDIA_PRESENT' ||
      (snapshot?.transportState == 'STOPPED' && snapshot.containsKey('currentUri')) ||
      (snapshot?.currentUri && snapshot.transportState in ['PLAYING', 'PAUSED_PLAYBACK'])
}

@CompileStatic
private static Boolean isQueueAnnouncementSource(String uri) {
  return uri != null && uri.startsWith('x-rincon-queue:')
}

@CompileStatic
private static Boolean isHomeTheaterSource(String uri) {
  return uri != null && uri.startsWith('x-sonos-htastream:')
}

@CompileStatic
private static Boolean isLiveOrInputAnnouncementSource(String uri) {
  if(uri == null) { return false }
  return uri.startsWith('x-rincon-mp3radio:') || uri.startsWith('x-sonosapi-stream:') ||
      uri.startsWith('x-sonosapi-radio:') || uri.startsWith('x-sonosapi-hls:') ||
      uri.startsWith('hls-radio:') || uri.startsWith('aac:') ||
      uri.startsWith('x-sonos-htastream:') || uri.startsWith('x-rincon-stream:')
}

private Boolean isUnrestorableAnnouncementSource(Map snapshot) {
  String currentUri = snapshot?.currentUri?.toString()
  String currentUriClass = snapshot?.currentUriClass?.toString()
  if(isAirPlayAudioSource(currentUri)) { return true }
  // AVTransport can retain an earlier input's metadata, so a media URI outranks the metadata class.
  if(currentUri && MEDIA_SOURCE_URI_PREFIXES.any { String prefix -> currentUri.startsWith(prefix) }) { return false }
  if(currentUriClass?.contains('linein.airplay') == true) { return true }
  return currentUri?.startsWith('x-rincon:RINCON_') == true
}

@CompileStatic
private static Boolean isSeekableAnnouncementSource(String uri) {
  if(uri == null) { return false }
  if(isLiveOrInputAnnouncementSource(uri) || uri.startsWith('x-rincon:RINCON_')) { return false }
  String lower = uri.toLowerCase(Locale.ROOT)
  if(lower.contains('airplay:') || lower.contains('linein.airplay')) { return false }
  return true
}

@CompileStatic
private static Boolean isDirectlyPlayableRestoreTrackUri(String uri) {
  if(!uri) { return false }
  return uri.startsWith('http:') || uri.startsWith('https:') || uri.startsWith('x-sonos-http:') ||
      uri.startsWith('x-sonos-spotify:') || uri.startsWith('x-sonosapi-hls-static:') ||
      uri.startsWith('x-file-cifs:') || uri.startsWith('x-rincon-mp3radio:') ||
      uri.startsWith('x-sonosapi-stream:') || uri.startsWith('x-sonosapi-radio:') ||
      uri.startsWith('x-sonosapi-hls:') || uri.startsWith('hls-radio:') || uri.startsWith('aac:')
}

private List<Map<String, String>> buildRestoreUriCandidates(Map snapshot) {
  List<Map<String, String>> candidates = []
  Set<String> seen = new LinkedHashSet<String>()
  Closure addCandidate = { String candidateUri, String metaData, Boolean allowEmptyMetaFallback ->
    String trimmed = candidateUri?.trim()
    if(!trimmed || trimmed.startsWith('x-rincon:RINCON_') || isAirPlayAudioSource(trimmed)) { return }
    String resolvedMeta = metaData ?: ''
    String key = "${trimmed}|${resolvedMeta}".toString()
    if(seen.add(key)) { candidates << [uri: trimmed, metaData: resolvedMeta] }
    if(allowEmptyMetaFallback && resolvedMeta) {
      String bareKey = "${trimmed}|".toString()
      if(seen.add(bareKey)) { candidates << [uri: trimmed, metaData: ''] }
    }
  }
  String currentUri = snapshot?.currentUri?.toString()
  String currentMeta = snapshot?.currentUriMetaData?.toString()
  String enqueuedUri = snapshot?.enqueuedUri?.toString()
  String enqueuedMeta = snapshot?.enqueuedUriMetaData?.toString()
  String trackUri = snapshot?.trackUri?.toString()
  String trackMeta = snapshot?.trackMetaData?.toString()
  addCandidate(currentUri, currentMeta ?: enqueuedMeta, true)
  if(enqueuedUri && !enqueuedUri.startsWith('x-sonos-vli:')) {
    addCandidate(enqueuedUri, enqueuedMeta ?: currentMeta, true)
  }
  if(isDirectlyPlayableRestoreTrackUri(trackUri)) {
    addCandidate(trackUri, trackMeta, true)
  }
  return candidates
}

/**
 * A playing or paused seekable source needs a position that was read just now. A cached position is only as
 * fresh as its last poll (or an earlier pause), so it is trusted for a moment only. Stopped and empty
 * transports have no position to resume.
 */
private Boolean needsPositionCapture(Map snapshot) {
  if(!(snapshot?.transportState in ['PLAYING', 'PAUSED_PLAYBACK'])) { return false }
  if(!isSeekableAnnouncementSource(snapshot?.currentUri?.toString())) { return false }
  Long observedAt = toLongValue(snapshot?.positionObservedAt)
  Boolean fresh = toLongValue(snapshot?.positionMillis) != null && observedAt != null &&
      now() - observedAt <= ANNOUNCEMENT_POSITION_FRESH_MILLIS
  return !fresh
}

/**
 * Reserve the stream-transport intent and the pending token for a deferred
 * announcement start. Recording the intent here means a newer user transport
 * command between the request and the deferred dispatch invalidates this
 * announcement instead of being overwritten by it (CR-14). Under the runtime
 * monitor; only the first deferral may reserve.
 */
private String reserveDeferredAnnouncement(Map request, Boolean scheduleRetry = true) {
  String intentGuid = recordStreamTransportIntent('deferredAnnouncementStream', false)
  String token = UUID.randomUUID().toString()
  runtimeState.pendingAnnouncement = token
  runtimeState.pendingAnnouncementRequest = request + [token: token, intentGuid: intentGuid,
      positionReady: false, positionAttempts: 0, retryGeneration: 1, snapshotRetryClaimed: false]
  if(scheduleRetry) {
    runIn(3, 'retryAnnouncementStart', [overwrite: false, data: [token: token, retryGeneration: 1]])
  }
  return token
}

private Boolean announcementCaptureReadyToRetry(Map snapshot, Map stored, Long captureVersion,
    Integer callbackGeneration = null) {
  if(stored?.snapshotRetryClaimed == true) { return false }
  if(((stored?.positionAttempts ?: 0) as Integer) > 0) { return false }
  if(callbackGeneration != null && stored?.retryGeneration instanceof Number &&
      callbackGeneration != ((Number)stored.retryGeneration).intValue()) {
    return false
  }
  Boolean mediaReady = stored?.snapshotMediaReady == true || transportSnapshotFieldVersion('currentUri') > captureVersion
  Boolean transportReady = stored?.snapshotTransportReady == true || transportSnapshotFieldVersion('transportState') > captureVersion
  Boolean needsSettings = isQueueAnnouncementSource(snapshot?.currentUri?.toString())
  Boolean settingsReady = !needsSettings || stored?.snapshotSettingsReady == true ||
      transportSnapshotFieldVersion('playMode') > captureVersion
  return announcementSnapshotUsable(snapshot) && mediaReady && transportReady && settingsReady
}

private Long transportSnapshotFieldVersion(String field) {
  Map versions = runtimeState.transportSnapshotFieldVersions instanceof Map
      ? (Map)runtimeState.transportSnapshotFieldVersions : null
  Object raw = versions != null ? versions[field] : null
  return raw instanceof Number ? ((Number)raw).longValue() : 0L
}

/** The observation sequence of the notification that last set a transport field (-1 when none has). */
private Long transportFieldObservedSequence(String field) {
  Object raw = runtimeState.avtFieldMarks instanceof Map ? ((Map)runtimeState.avtFieldMarks)["transport:${field}".toString()] : null
  return raw instanceof Number ? ((Number)raw).longValue() : -1L
}

private void dispatchAnnouncementSnapshotCapture(String token) {
  if(!token) { return }
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) {
    logDebug("Skipping announcement snapshot capture for ${token}; local UPnP host is unavailable")
    return
  }
  Long captureVersion = 0L
  Integer captureGeneration = 1
  synchronized(runtimeState) {
    captureVersion = runtimeState.transportSnapshotVersion instanceof Number
        ? ((Number)runtimeState.transportSnapshotVersion).longValue() : 0L
    captureGeneration = runtimeState.pendingAnnouncementRequest?.retryGeneration instanceof Number
        ? ((Number)runtimeState.pendingAnnouncementRequest.retryGeneration).intValue() : 1
  }
  try {
    postAsyncHttp('announcementMediaInfoCaptureCallback', getSoapActionParams(host, AVTransport, 'GetMediaInfo'),
        [token: token, captureVersion: captureVersion, retryGeneration: captureGeneration])
    postAsyncHttp('announcementTransportInfoCaptureCallback', getSoapActionParams(host, AVTransport, 'GetTransportInfo'),
        [token: token, captureVersion: captureVersion, retryGeneration: captureGeneration])
    postAsyncHttp('announcementTransportSettingsCaptureCallback', getSoapActionParams(host, AVTransport, 'GetTransportSettings'),
        [token: token, captureVersion: captureVersion, retryGeneration: captureGeneration])
  } catch(Exception e) {
    logWarn("Could not dispatch announcement snapshot capture: ${e.message}")
  }
}

void announcementMediaInfoCaptureCallback(AsyncResponse response, Map data) {
  GPathResult reply = transportSoapReply(response, 'GetMediaInfo')
  if(reply == null) { return }
  String currentUri = normalizeAvtUri(findDirectXmlChild(reply, 'CurrentURI')?.text()?.trim()) ?: ''
  String currentUriMetaData = findDirectXmlChild(reply, 'CurrentURIMetaData')?.text() ?: ''
  Long captureVersion = data?.captureVersion instanceof Number ? ((Number)data.captureVersion).longValue() : 0L
  Integer callbackGeneration = data?.retryGeneration instanceof Number ? ((Number)data.retryGeneration).intValue() : null
  Boolean readyToRetry = false
  synchronized(runtimeState) {
    String token = data?.token?.toString()
    if(!token || runtimeState.pendingAnnouncement != token) { return }
    Map snapshot = runtimeState.lastTransportPlaybackSnapshot instanceof Map
        ? new LinkedHashMap((Map)runtimeState.lastTransportPlaybackSnapshot) : [:]
    Boolean newerUri = transportSnapshotFieldVersion('currentUri') > captureVersion
    Boolean newerMeta = transportSnapshotFieldVersion('currentUriMetaData') > captureVersion
    Map stored = runtimeState.pendingAnnouncementRequest instanceof Map
        ? new LinkedHashMap((Map)runtimeState.pendingAnnouncementRequest) : [:]
    if(!newerUri) {
      String previousUri = snapshot.currentUri?.toString()
      snapshot.currentUri = currentUri
      if(previousUri != currentUri) {
        ['trackUri', 'track', 'trackMetaData', 'enqueuedUri', 'enqueuedUriMetaData',
         'currentUriClass', 'positionMillis', 'positionObservedAt', 'trackDuration'].each { String staleField ->
          if(transportSnapshotFieldVersion(staleField) <= captureVersion) {
            snapshot.remove(staleField)
          }
        }
        if(stored.snapshotSettingsReady != true && transportSnapshotFieldVersion('playMode') <= captureVersion) {
          snapshot.remove('playMode')
        }
      }
      if(!newerMeta) { snapshot.currentUriMetaData = currentUriMetaData }
    } else if(!newerMeta && !snapshot.currentUriMetaData && currentUriMetaData &&
        snapshot.currentUri?.toString() == currentUri) {
      snapshot.currentUriMetaData = currentUriMetaData
    }
    snapshot.observedAt = snapshot.observedAt ?: now()
    runtimeState.lastTransportPlaybackSnapshot = snapshot
    stored.snapshotMediaReady = true
    readyToRetry = announcementCaptureReadyToRetry(snapshot, stored, captureVersion, callbackGeneration)
    if(readyToRetry) { stored.snapshotRetryClaimed = true }
    runtimeState.pendingAnnouncementRequest = stored
  }
  if(readyToRetry) { retryAnnouncementStart(data) }
}

void announcementTransportInfoCaptureCallback(AsyncResponse response, Map data) {
  GPathResult reply = transportSoapReply(response, 'GetTransportInfo')
  if(reply == null) { return }
  String transportState = findDirectXmlChild(reply, 'CurrentTransportState')?.text()?.trim()
  if(!transportState) { return }
  Long captureVersion = data?.captureVersion instanceof Number ? ((Number)data.captureVersion).longValue() : 0L
  Integer callbackGeneration = data?.retryGeneration instanceof Number ? ((Number)data.retryGeneration).intValue() : null
  Boolean readyToRetry = false
  synchronized(runtimeState) {
    String token = data?.token?.toString()
    if(!token || runtimeState.pendingAnnouncement != token) { return }
    Map snapshot = runtimeState.lastTransportPlaybackSnapshot instanceof Map
        ? new LinkedHashMap((Map)runtimeState.lastTransportPlaybackSnapshot) : [:]
    if(transportSnapshotFieldVersion('transportState') <= captureVersion) {
      snapshot.transportState = transportState
    }
    snapshot.observedAt = snapshot.observedAt ?: now()
    runtimeState.lastTransportPlaybackSnapshot = snapshot
    Map stored = runtimeState.pendingAnnouncementRequest instanceof Map
        ? new LinkedHashMap((Map)runtimeState.pendingAnnouncementRequest) : [:]
    stored.snapshotTransportReady = true
    readyToRetry = announcementCaptureReadyToRetry(snapshot, stored, captureVersion, callbackGeneration)
    if(readyToRetry) { stored.snapshotRetryClaimed = true }
    runtimeState.pendingAnnouncementRequest = stored
  }
  if(readyToRetry) { retryAnnouncementStart(data) }
}

void announcementTransportSettingsCaptureCallback(AsyncResponse response, Map data) {
  GPathResult reply = transportSoapReply(response, 'GetTransportSettings')
  if(reply == null) { return }
  String playMode = findDirectXmlChild(reply, 'PlayMode')?.text()?.trim()
  Long captureVersion = data?.captureVersion instanceof Number ? ((Number)data.captureVersion).longValue() : 0L
  Integer callbackGeneration = data?.retryGeneration instanceof Number ? ((Number)data.retryGeneration).intValue() : null
  Boolean readyToRetry = false
  synchronized(runtimeState) {
    String token = data?.token?.toString()
    if(!token || runtimeState.pendingAnnouncement != token) { return }
    Map snapshot = runtimeState.lastTransportPlaybackSnapshot instanceof Map
        ? new LinkedHashMap((Map)runtimeState.lastTransportPlaybackSnapshot) : [:]
    if(playMode && transportSnapshotFieldVersion('playMode') <= captureVersion) {
      snapshot.playMode = playMode
      snapshot.observedAt = snapshot.observedAt ?: now()
      runtimeState.lastTransportPlaybackSnapshot = snapshot
    }
    Map stored = runtimeState.pendingAnnouncementRequest instanceof Map
        ? new LinkedHashMap((Map)runtimeState.pendingAnnouncementRequest) : [:]
    stored.snapshotSettingsReady = true
    readyToRetry = announcementCaptureReadyToRetry(snapshot, stored, captureVersion, callbackGeneration)
    if(readyToRetry) { stored.snapshotRetryClaimed = true }
    runtimeState.pendingAnnouncementRequest = stored
  }
  if(readyToRetry) { retryAnnouncementStart(data) }
}

/** One bounded GetPositionInfo capture for a deferred announcement; false when nothing was sent. */
private Boolean dispatchAnnouncementPositionCapture(String token, Map snapshot, Integer attempt = null) {
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) {
    logDebug("Skipping announcement position capture for ${token}; local UPnP host is unavailable")
    return false
  }
  Long captureVersion = runtimeState.transportSnapshotVersion instanceof Number
      ? ((Number)runtimeState.transportSnapshotVersion).longValue() : 0L
  try {
    postAsyncHttp('announcementPositionCaptureCallback', getSoapActionParams(host, AVTransport, 'GetPositionInfo'),
        [token: token, attempt: attempt, identity: positionIdentity(snapshot), captureVersion: captureVersion])
    return true
  } catch(Exception e) {
    logWarn("Could not dispatch announcement position capture: ${e.message}")
    return false
  }
}

/**
 * Under the runtime monitor: count a capture attempt, send one bounded GetPositionInfo and arm the 3-second
 * fallback that retries or gives up. A dispatch that could not be sent still consumes the attempt.
 */
private void armAnnouncementPositionCapture(String token, Map snapshot) {
  Map stored = runtimeState.pendingAnnouncementRequest instanceof Map
      ? new LinkedHashMap((Map)runtimeState.pendingAnnouncementRequest) : [:]
  Integer attempt = ((stored.positionAttempts ?: 0) as Integer) + 1
  Integer nextGen = ((stored.retryGeneration ?: 0) as Integer) + 1
  stored.positionAttempts = attempt
  stored.retryGeneration = nextGen
  runtimeState.pendingAnnouncementRequest = stored
  runtimeState.pendingAnnouncement = token
  dispatchAnnouncementPositionCapture(token, snapshot, attempt)
  runIn(3, 'retryAnnouncementStart', [overwrite: false, data: [token: token, retryGeneration: nextGen]])
}

/**
 * Merge a freshly read position into the transport snapshot and continue the deferred start immediately. The
 * reply must describe the track the snapshot describes; otherwise it is discarded and the bounded retry decides.
 * A reply without a usable RelTime (NOT_IMPLEMENTED) marks a source that cannot be positioned: the stale
 * position is dropped and the interruption may proceed without one.
 */
void announcementPositionCaptureCallback(AsyncResponse response, Map data) {
  GPathResult reply = transportSoapReply(response, 'GetPositionInfo')
  if(reply == null) { return }
  String relTime = findDirectXmlChild(reply, 'RelTime')?.text()?.trim()
  Boolean positionable = relTime && relTime != 'NOT_IMPLEMENTED'
  Long millis = positionable ? parseSonosTimeMillis(relTime) : null
  if(positionable && millis == null) { return }
  String number = findDirectXmlChild(reply, 'Track')?.text()?.trim()
  String uri = normalizeAvtUri(findDirectXmlChild(reply, 'TrackURI')?.text()?.trim())
  String trackMetaData = findDirectXmlChild(reply, 'TrackMetaData')?.text() ?: ''
  Long captureVersion = data?.captureVersion instanceof Number ? ((Number)data.captureVersion).longValue() : Long.MAX_VALUE
  synchronized(runtimeState) {
    String token = data?.token?.toString()
    if(!token || runtimeState.pendingAnnouncement != token) { return }
    Integer attempt = data?.attempt instanceof Number ? ((Number)data.attempt).intValue() : null
    Integer currentAttempt = runtimeState.pendingAnnouncementRequest?.positionAttempts instanceof Number
        ? ((Number)runtimeState.pendingAnnouncementRequest.positionAttempts).intValue() : null
    if(attempt != null && currentAttempt != null && attempt != currentAttempt) {
      logDebug("Ignoring stale announcement position capture attempt ${attempt} for ${token} (expected ${currentAttempt})")
      return
    }
    Map transport = runtimeState.lastTransportPlaybackSnapshot instanceof Map
        ? new LinkedHashMap((Map)runtimeState.lastTransportPlaybackSnapshot) : null
    if(transport == null || positionIdentity(transport) != data.identity) { return }
    if((transport.trackUri && uri && transport.trackUri != uri) ||
        (transport.track && number && transport.track.toString() != number)) {
      logDebug("Discarding announcement position for ${token}; it describes track ${number} (${uri}), not the captured transport")
      return
    }
    Integer parsedTrack = null
    if(number) {
      try { parsedTrack = number.toInteger() } catch(Exception ignored) { parsedTrack = null }
    }
    if(!transport.track && parsedTrack != null && parsedTrack > 0 &&
        transportSnapshotFieldVersion('track') <= captureVersion) {
      transport.track = parsedTrack.toString()
    }
    if(!transport.trackUri && uri && transportSnapshotFieldVersion('trackUri') <= captureVersion) {
      transport.trackUri = uri
    }
    if(!transport.trackMetaData && trackMetaData && transportSnapshotFieldVersion('trackMetaData') <= captureVersion) {
      transport.trackMetaData = trackMetaData
    }
    if(millis != null) {
      transport.positionMillis = millis
      transport.positionObservedAt = now()
    } else {
      transport.remove('positionMillis')
      transport.remove('positionObservedAt')
    }
    runtimeState.lastTransportPlaybackSnapshot = transport
    Map stored = runtimeState.pendingAnnouncementRequest instanceof Map
        ? new LinkedHashMap((Map)runtimeState.pendingAnnouncementRequest) : [:]
    stored.positionReady = true
    runtimeState.pendingAnnouncementRequest = stored
    logDebug("Captured announcement restore position for ${token}: ${millis != null ? millis + 'ms' : 'none (source cannot be positioned)'}")
  }
  retryAnnouncementStart(data)
}

private Boolean consumePendingAnnouncementRetry(String retry, Map pending) {
  if(!retry) { return true }
  if(runtimeState.pendingAnnouncement != retry) { return false }
  Map liveRequest = runtimeState.pendingAnnouncementRequest instanceof Map
      ? (Map)runtimeState.pendingAnnouncementRequest : null
  Integer expectedGen = pending?.requestedRetryGeneration instanceof Number
      ? ((Number)pending.requestedRetryGeneration).intValue()
      : (pending?.retryGeneration instanceof Number ? ((Number)pending.retryGeneration).intValue() : null)
  Integer liveGen = liveRequest?.retryGeneration instanceof Number
      ? ((Number)liveRequest.retryGeneration).intValue() : null
  if(expectedGen != null && liveGen != null && expectedGen != liveGen) {
    logDebug("Ignoring stale announcement retry execution for ${retry} (generation=${expectedGen}, current=${liveGen})")
    return false
  }
  return runtimeState.remove('pendingAnnouncement', retry)
}

void retryAnnouncementStart(Map data) {
  if(!data.token) { return }
  Map request = null
  String cancelledId = null
  synchronized(runtimeState) {
    if(runtimeState.pendingAnnouncement != data.token) {
      Map ids = runtimeState.cancelledGroupAnnouncements instanceof Map
          ? new LinkedHashMap((Map)runtimeState.cancelledGroupAnnouncements) : null
      cancelledId = ids?.remove(data.token.toString())
      if(ids != null) { runtimeState.cancelledGroupAnnouncements = ids }
    }
  }
  if(cancelledId) {
    logWarn("Skipping announcement ${cancelledId}: superseded-by-newer-transport-intent")
    publishGroupAnnouncementProgress(cancelledId, 'FAILED')
    return
  }
  Integer validatedGen = null
  synchronized(runtimeState) {
    if(runtimeState.pendingAnnouncement != data.token) { return }
    request = runtimeState.pendingAnnouncementRequest instanceof Map
        ? new LinkedHashMap((Map)runtimeState.pendingAnnouncementRequest) : null
    if(data?.retryGeneration instanceof Number && request?.retryGeneration instanceof Number &&
        ((Number)data.retryGeneration).intValue() != ((Number)request.retryGeneration).intValue()) {
      logDebug("Ignoring stale announcement retry timer for ${data.token} (generation=${data.retryGeneration}, current=${request.retryGeneration})")
      return
    }
    validatedGen = data?.retryGeneration instanceof Number
        ? ((Number)data.retryGeneration).intValue()
        : (request?.retryGeneration instanceof Number ? ((Number)request.retryGeneration).intValue() : null)
  }
  if(request == null) { request = data }
  request.token = data.token
  if(validatedGen != null) { request.requestedRetryGeneration = validatedGen }
  if(request.group == true) {
    playerPlayGroupAnnouncementStream(request.uri as String, request.volume as BigDecimal, request.id as String,
        request.applyTtsBoost != false, data.token as String, request)
  } else {
    componentPlayStreamWithRestoreLocal(request.uri as String, request.duration as Integer, request.volume as BigDecimal,
        data.token as String, request)
  }
}

void playerPlayGroupAnnouncementStream(String uri, BigDecimal volume, String correlationId,
    Boolean applyTtsBoost = true, String retry = null, Map pending = null) {
  if(!uri || !correlationId) {
    logWarn('Cannot start group announcement stream without a URI and correlation ID')
    return
  }
  Integer targetVolume = null
  if(applyTtsBoost != false) {
    targetVolume = getAnnouncementVolume(volume)
  } else {
    BigDecimal explicitVolume = resolveExplicitVolumeSentinel(volume)
    if(explicitVolume != null) {
      targetVolume = Math.max(0, Math.min(explicitVolume.setScale(0, RoundingMode.HALF_UP).intValue(), 100))
    }
  }
  Integer previousGroupVolume = getGroupVolumeState()
  if(previousGroupVolume == null) { previousGroupVolume = getPlayerVolume() }
  Map captured = null
  Boolean deferred = false
  String snapshotCaptureToken = null
  Long startSeq = null
  String abortReason = null
  Boolean inheritedVolume = false
  synchronized(announcementLock()) {
    Map existingSnapshot = runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] instanceof Map
        ? (Map)runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] : null
    Map previousAnnouncement = runtimeState.groupAnnouncementStream instanceof Map
        ? (Map)runtimeState.groupAnnouncementStream : null
    Boolean reusedExistingSnapshot = existingSnapshot != null && previousAnnouncement != null
    synchronized(runtimeState) {
      if(!consumePendingAnnouncementRetry(retry, pending)) { return }
      Map savedPlayback = reusedExistingSnapshot
          ? new LinkedHashMap(existingSnapshot)
          : getLastTransportPlaybackSnapshot()
      Map activePending = retry && runtimeState.pendingAnnouncementRequest instanceof Map
          ? (Map)runtimeState.pendingAnnouncementRequest : pending
      Boolean positionReady = activePending?.positionReady == true
      if(retry && activePending?.intentGuid?.toString() &&
          runtimeState.streamTransportIntentGuid?.toString() != activePending.intentGuid.toString()) {
        runtimeState.remove('pendingAnnouncementRequest')
        abortReason = 'superseded-by-newer-transport-intent'
      } else if(retry && savedPlayback == null) {
        runtimeState.remove('pendingAnnouncementRequest')
        abortReason = 'no-usable-transport-snapshot'
      } else if(savedPlayback == null) {
        snapshotCaptureToken = reserveDeferredAnnouncement([group: true, uri: uri, volume: volume, id: correlationId, applyTtsBoost: applyTtsBoost != false])
        deferred = true
      } else if(!announcementSnapshotUsable(savedPlayback)) {
        if(retry) {
          runtimeState.remove('pendingAnnouncementRequest')
          abortReason = 'no-usable-transport-snapshot'
        } else {
          snapshotCaptureToken = reserveDeferredAnnouncement([group: true, uri: uri, volume: volume, id: correlationId, applyTtsBoost: applyTtsBoost != false])
          deferred = true
        }
      } else if(!reusedExistingSnapshot && needsPositionCapture(savedPlayback) && !positionReady) {
        Integer attempts = (activePending?.positionAttempts ?: 0) as Integer
        if(retry && attempts >= ANNOUNCEMENT_POSITION_MAX_ATTEMPTS) {
          // Interrupting without a position would restart the track on restore; leave playback alone instead.
          runtimeState.remove('pendingAnnouncementRequest')
          abortReason = 'position-capture-failed'
        } else {
          String token = retry ?: reserveDeferredAnnouncement([group: true, uri: uri, volume: volume, id: correlationId, applyTtsBoost: applyTtsBoost != false], false)
          armAnnouncementPositionCapture(token, savedPlayback)
          deferred = true
        }
      }
      if(!deferred && abortReason == null) {
        if(reusedExistingSnapshot && existingSnapshot.previousGroupVolume != null) {
          previousGroupVolume = existingSnapshot.previousGroupVolume as Integer
        }
        Integer effectiveAnnouncementVolume = targetVolume
        if(reusedExistingSnapshot && effectiveAnnouncementVolume == null && existingSnapshot.announcementVolume != null) {
          effectiveAnnouncementVolume = existingSnapshot.announcementVolume as Integer
          inheritedVolume = true
        }
        savedPlayback.correlationId = correlationId
        savedPlayback.captureAt = now()
        savedPlayback.announcementUri = uri
        savedPlayback.previousGroupVolume = previousGroupVolume
        savedPlayback.announcementVolume = effectiveAnnouncementVolume
        savedPlayback.playModeSequence = currentPlayModeSequence()
        startSeq = currentTransportIntentSeq()
        Long startExternalSeq = currentExternalTransportIntentSeq()
        Long startAvtSeq = stampParentPayload([:]).sequence as Long
        savedPlayback.startExternalIntentSeq = startExternalSeq
        runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] = savedPlayback
        captured = new LinkedHashMap(savedPlayback)
        runtimeState.remove('announcementPlaybackRestore')
        runtimeState.remove('pendingAnnouncementRequest')
        runtimeState.remove('announcementVolumeRestoreVerify')
        runtimeState.groupAnnouncementStream = [correlationId: correlationId, uri: uri,
            phase: 'LOADING', activeObserved: false, previousGroupVolume: previousGroupVolume,
            announcementVolume: effectiveAnnouncementVolume, startExternalIntentSeq: startExternalSeq,
            startAvtSeq: startAvtSeq]
        targetVolume = effectiveAnnouncementVolume
      }
    }
  }
  if(abortReason != null) {
    logWarn("Skipping announcement ${correlationId}: ${abortReason}")
    publishGroupAnnouncementProgress(correlationId, 'FAILED')
    return
  }
  if(snapshotCaptureToken != null) { dispatchAnnouncementSnapshotCapture(snapshotCaptureToken) }
  if(deferred) { return }
  logDebug("Captured pre-announcement transport for ${correlationId}: track=${captured.track}, positionMillis=${captured.positionMillis}, transportState=${captured.transportState}")
  logDebug("Starting group announcement stream ${correlationId} on coordinator ${getId()} at volume=${targetVolume}")
  if(currentTransportIntentSeq() != startSeq) {
    abortSupersededAnnouncementStart(correlationId, true, false, previousGroupVolume, targetVolume, inheritedVolume)
    return
  }
  Boolean volumeWritten = !inheritedVolume && targetVolume != null
  if(volumeWritten) { componentSetGroupLevelLocal(new BigDecimal(targetVolume)) }
  if(!setAVTransportURIAndPlay(uri, null, [groupAnnouncementCorrelationId: correlationId], startSeq)) {
    abortSupersededAnnouncementStart(correlationId, true, volumeWritten, previousGroupVolume, targetVolume, inheritedVolume)
  }
}

/** Restore the coordinator's captured transport after its group announcement. */
void restoreGroupAnnouncementPlayback(String correlationId) {
  Map plan = newAnnouncementPlan()
  synchronized(announcementLock()) { planGroupAnnouncementPlaybackRestore(plan, correlationId) }
  executeAnnouncementPlan(plan)
}

/**
 * True when a different source has displaced the announcement on this player.
 * Sonos has no explicit "external playback" flag, so infer takeover from the
 * current track identity (the AVT snapshot): the moment the track identity
 * leaves the announcement stream, someone else owns the transport — even while
 * the new source is still loading (STOPPED/TRANSITIONING). The transport URI
 * itself stays the queue during announcements, so the track URI is the
 * discriminating identity. The pre-announcement source being restored is never
 * a takeover. An empty identity (transport cleared) is not a takeover; the
 * attribute-based check is a weaker fallback for actively playing sources only.
 */
Boolean isExternalPlaybackActive(String ownedUri, Object original = null, Map observedSnapshot = null) {
  // The pre-announcement source is identified by both its transport URI and its track URI: a queued source
  // plays a track whose URI never equals the queue's transport URI.
  Set<String> originals = new LinkedHashSet<String>()
  if(original instanceof Map) {
    [((Map)original).currentUri, ((Map)original).trackUri].each { Object value ->
      if(value) { originals << value.toString() }
    }
  } else if(original) {
    originals << original.toString()
  }
  Map snapshot = observedSnapshot instanceof Map ? observedSnapshot : getLastTransportPlaybackSnapshot()
  String trackUri = snapshot?.trackUri?.toString()
  String currentUri = snapshot?.currentUri?.toString()
  String identity = trackUri ?: currentUri
  if(identity) {
    // A follower's x-rincon: transport carries no playable content of its own.
    if(identity.startsWith('x-rincon:RINCON_')) { return false }
    // A playlist or redirect resolves to a different track URI while the transport still holds the owned URI.
    if(ownedUri && (identity == ownedUri || currentUri == ownedUri)) { return false }
    if(originals.contains(identity)) { return false }
    return true
  }
  // The transport was observed and carries no identity (cleared); the persisted playback source lags the
  // transport, so it is consulted only when no transport has been observed at all.
  if(snapshot != null && (snapshot.containsKey('trackUri') || snapshot.containsKey('currentUri'))) { return false }
  String playing = runtimeState.playbackState?.toString()
  if(!(playing in ['PLAYBACK_STATE_PLAYING', 'PLAYBACK_STATE_BUFFERING'])) { return false }
  String audioSource = getPlaybackSourceUri()
  return audioSource != null && audioSource != 'Not Available' && ownedUri != null && audioSource != ownedUri
}

void planGroupAnnouncementPlaybackRestore(Map plan, String correlationId) {
  Map snapshot = runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] instanceof Map
      ? (Map)runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] : null
  Map announcement = runtimeState.groupAnnouncementStream instanceof Map
      ? (Map)runtimeState.groupAnnouncementStream : null
  Boolean matchingAnnouncement = announcement?.correlationId?.toString() == correlationId
  Boolean matchingSnapshot = snapshot?.correlationId?.toString() == correlationId
  logDebug("Group announcement restore requested correlation=${correlationId}, matchingSnapshot=${matchingSnapshot}, matchingAnnouncement=${matchingAnnouncement}, restoreInFlight=${runtimeState.announcementPlaybackRestore?.correlationId}")
  if(!matchingSnapshot && (!matchingAnnouncement || snapshot != null)) {
    planAnnouncementLog(plan, 'debug', "No matching playback snapshot to restore for ${correlationId}".toString())
    ((List)plan.progress) << [correlationId: correlationId, phase: 'PLAYBACK_RESTORED', details: [restored: false]]
    return
  }
  if(runtimeState.announcementPlaybackRestore?.correlationId == correlationId) { return }
  String uri = matchingSnapshot ? snapshot.currentUri?.toString() : null
  String announcementUri = matchingSnapshot ? snapshot.announcementUri?.toString() : announcement?.uri?.toString()
  Boolean externalPlayback = isExternalPlaybackActive(announcementUri, matchingSnapshot ? snapshot : null)
  Boolean externalIntent = !externalPlayback && isAnnouncementSupersededByExternalIntent(
      matchingSnapshot ? snapshot : (matchingAnnouncement ? announcement : null))
  if(externalPlayback || externalIntent) {
    Integer previousGroupVolume = matchingAnnouncement
        ? (announcement.previousGroupVolume as Integer)
        : (matchingSnapshot ? snapshot.previousGroupVolume as Integer : null)
    Integer announcementVolume = matchingAnnouncement
        ? (announcement.announcementVolume as Integer)
        : (matchingSnapshot ? snapshot.announcementVolume as Integer : null)
    if(externalIntent) {
      planAnnouncementLog(plan, 'info', "Skipping playback restore for ${correlationId}; a newer transport command took over".toString())
      plan.volumeRestore = [correlationId: correlationId, previousVolume: previousGroupVolume,
          announcementVolume: announcementVolume,
          forceRestore: shouldAllowLaggedVolumeRestore(previousGroupVolume, announcementVolume)]
    } else {
      planAnnouncementLog(plan, 'info', "Skipping playback and volume restore for ${correlationId}; another source is active".toString())
    }
    runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
    runtimeState.remove('groupAnnouncementStream')
    ((List)plan.progress) << [correlationId: correlationId, phase: 'PLAYBACK_RESTORED',
        details: [restored: false, skipped: 'external-playback']]
    return
  }
  Integer previousGroupVolume = matchingAnnouncement
      ? (announcement.previousGroupVolume as Integer)
      : (matchingSnapshot ? snapshot.previousGroupVolume as Integer : null)
  Integer announcementVolume = matchingAnnouncement
      ? (announcement.announcementVolume as Integer)
      : (matchingSnapshot ? snapshot.announcementVolume as Integer : null)
  plan.volumeRestore = [correlationId: correlationId, previousVolume: previousGroupVolume,
      announcementVolume: announcementVolume]
  if(matchingSnapshot && isUnrestorableAnnouncementSource(snapshot)) {
    planAnnouncementLog(plan, 'info', "Skipping playback restore for ${correlationId}; source ${snapshot.currentUri ?: snapshot.currentUriClass} cannot be restored via UPnP".toString())
    runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
    runtimeState.remove('groupAnnouncementStream')
    ((List)plan.progress) << [correlationId: correlationId, phase: 'PLAYBACK_RESTORED',
        details: [restored: false, skipped: 'unrestorable-source']]
    return
  }
  List<Map<String, String>> candidates = matchingSnapshot ? buildRestoreUriCandidates(snapshot) : []
  if(candidates.isEmpty()) {
    planAnnouncementLog(plan, 'warn', "Captured transport for ${correlationId} has no URI; skipping playback restore".toString())
    runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
    runtimeState.remove('groupAnnouncementStream')
    ((List)plan.progress) << [correlationId: correlationId, phase: 'PLAYBACK_RESTORED', details: [restored: false]]
    return
  }
  Map<String, String> firstCandidate = candidates[0]
  runtimeState.announcementPlaybackRestore = [correlationId: correlationId, snapshot: snapshot, attempt: 1,
      candidates: candidates, candidateIndex: 0, restoredUri: firstCandidate.uri,
      intentSeq: currentTransportIntentSeq()]
  planAnnouncementLog(plan, 'info', "Restoring pre-announcement transport for ${correlationId}: ${firstCandidate.uri}".toString())
  planSetAnnouncementRestoreUri(plan, firstCandidate.uri, firstCandidate.metaData, correlationId)
}

/** Restore the prior group level if the reading still matches the announcement or has yet to catch up. */
void restoreTemporaryAnnouncementVolume(String correlationId, Integer previousVolume, Integer announcementVolume,
    Boolean forceRestore = false) {
  if(!correlationId || previousVolume == null || announcementVolume == null || previousVolume == announcementVolume) { return }
  Boolean verifyRestore = forceRestore
  if(!forceRestore) {
    Integer currentVolume = getGroupVolumeState()
    if(currentVolume == null) { currentVolume = getPlayerVolume() }
    // Short streams can finish before the group volume event arrives.
    verifyRestore = currentVolume == previousVolume
    if(!verifyRestore && !matchesAnnouncementVolume(currentVolume, announcementVolume)) {
      logDebug("Skipping volume restore for ${correlationId}; volume changed to ${currentVolume} during the announcement")
      return
    }
  }
  // Volume attributes lag the write, so the guard above cannot stop a second path from restoring again.
  synchronized(runtimeState) {
    if(runtimeState.announcementVolumeRestoreSent?.toString() == correlationId) {
      logDebug("Group volume restore for ${correlationId} was already sent")
      return
    }
    runtimeState.announcementVolumeRestoreSent = correlationId
    if(verifyRestore) {
      runtimeState.announcementVolumeRestoreVerify = correlationId
    } else {
      runtimeState.remove('announcementVolumeRestoreVerify')
    }
  }
  logDebug("Restoring group volume after announcement ${correlationId} to ${previousVolume}")
  componentSetGroupLevelLocal(new BigDecimal(previousVolume))
  if(verifyRestore) {
    runIn(2, 'verifyAnnouncementVolumeRestore', [overwrite: true,
        data: [correlationId: correlationId, previousVolume: previousVolume, announcementVolume: announcementVolume]])
  }
}

/** Sonos can report a group average one point away from the requested announcement level. */
@CompileStatic
private static Boolean matchesAnnouncementVolume(Integer currentVolume, Integer announcementVolume) {
  return currentVolume != null && Math.abs(currentVolume.intValue() - announcementVolume.intValue()) <= 1
}

/** Clear pending post-abort volume verification when a user volume command or newer announcement takes over. */
@CompileStatic
void invalidateAnnouncementVolumeRestoreVerification() {
  ConcurrentHashMap<String, Object> stateMap = getRuntimeState()
  synchronized(stateMap) {
    stateMap.remove('announcementVolumeRestoreVerify')
  }
}

/** Retry the restore once if the group still reports the temporary announcement volume. */
void verifyAnnouncementVolumeRestore(Map data = null) {
  String correlationId = data?.correlationId?.toString()
  Integer previousVolume = data?.previousVolume instanceof Number
      ? ((Number)data.previousVolume).intValue() : null
  Integer announcementVolume = data?.announcementVolume instanceof Number
      ? ((Number)data.announcementVolume).intValue() : null
  if(!correlationId || previousVolume == null || announcementVolume == null ||
      previousVolume == announcementVolume) { return }
  Boolean shouldCheck = false
  synchronized(announcementLock()) {
    synchronized(runtimeState) {
      if(runtimeState.announcementVolumeRestoreVerify?.toString() == correlationId &&
          runtimeState.groupAnnouncementStream == null &&
          runtimeState.directStreamTtsRestore == null &&
          runtimeState.directStreamTtsVolumeRestore == null &&
          runtimeState.directStreamTrackVolumeRestore == null) {
        runtimeState.remove('announcementVolumeRestoreVerify')
        shouldCheck = true
      }
    }
  }
  if(!shouldCheck) { return }
  Integer currentVolume = getGroupVolumeState()
  if(currentVolume == null) { currentVolume = getPlayerVolume() }
  if(currentVolume == previousVolume || !matchesAnnouncementVolume(currentVolume, announcementVolume)) { return }
  logWarn("Retrying lagged group volume restore for ${correlationId}; level remained at ${currentVolume} instead of ${previousVolume}")
  componentSetGroupLevelLocal(new BigDecimal(previousVolume))
}

Map getCurrentAnnouncementRestore(String correlationId, String stage = null) {
  Map active = runtimeState.announcementPlaybackRestore as Map
  if(!correlationId || active?.correlationId != correlationId ||
      runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.correlationId != correlationId ||
      (stage && active.stage != stage)) { return null }
  return active
}

void retryAnnouncementPlaybackUri(Map data = null) {
  Map plan = newAnnouncementPlan()
  synchronized(announcementLock()) {
    String correlationId = data?.correlationId?.toString()
    Map active = getCurrentAnnouncementRestore(correlationId, 'uri-retry')
    if(active == null || active.attempt != data?.attempt) {
      // A dropped callback never reports PLAYBACK_RESTORED, and the parent group queue has no watchdog for it.
      logDebug("Ignoring announcement restore callback correlation=${correlationId}, stage=${data?.stage}, callbackAttempt=${data?.attempt}, activeAttempt=${active?.attempt}, restoreActive=${active != null}")
      return
    }
    Map snapshot = active.snapshot as Map
    List<Map<String, String>> candidates = active.candidates instanceof List
        ? (List<Map<String, String>>)active.candidates : []
    Integer candidateIndex = active.candidateIndex instanceof Number
        ? ((Number)active.candidateIndex).intValue() : 0
    Map<String, String> candidate = (candidateIndex >= 0 && candidateIndex < candidates.size())
        ? candidates[candidateIndex]
        : [uri: snapshot.currentUri?.toString(), metaData: snapshot.currentUriMetaData?.toString() ?: '']
    if(isExternalPlaybackActive(snapshot.announcementUri?.toString(), snapshot)) {
      planCompleteAnnouncementRestore(plan, correlationId, false, 'external-playback')
    } else {
      planSetAnnouncementRestoreUri(plan, candidate.uri, candidate.metaData, correlationId)
    }
  }
  executeAnnouncementPlan(plan)
}

void planAnnouncementRestoreDispatch(Map plan, String correlationId, String stage, String callback, Map params) {
  Map active = getCurrentAnnouncementRestore(correlationId)
  if(active == null) { return }
  Map snapshot = active.snapshot instanceof Map ? (Map)active.snapshot : null
  if(announcementRestoreSuperseded(active) || isExternalTakeoverDuringRestore(active, snapshot)) {
    planAnnouncementLog(plan, 'info', "Stopping playback restore ${correlationId} before ${stage}; external playback or a newer transport command took over".toString())
    planCompleteAnnouncementRestore(plan, correlationId, false, 'external-playback')
    return
  }
  active.stage = stage
  params.timeout = 5
  plan.soap = [callback: callback, params: params,
      data: [correlationId: correlationId, attempt: active.attempt, stage: stage]]
}

void planSetAnnouncementRestoreUri(Map plan, String uri, String metadata, String correlationId) {
  String ip = getLocalUpnpHostForGroupOperation()
  if(!ip) { planFinishAnnouncementRestore(plan, correlationId, false, 'coordinator-unavailable'); return }
  // The MarkupBuilder SOAP builder XML-escapes values; pass raw values here
  // to avoid double-escaping.
  Map restoreService = AVTransport + [actions: [SetAVTransportURI: [arguments: [InstanceID: 0]]]]
  Map values = [CurrentURI: uri, CurrentURIMetaData: metadata]
  Map params = getSoapActionParams(ip, restoreService, 'SetAVTransportURI', values)
  planAnnouncementRestoreDispatch(plan, correlationId, 'uri', 'announcementPlaybackUriRestored', params)
}

void announcementPlaybackUriRestored(AsyncResponse response, Map data = null) {
  Map plan = newAnnouncementPlan()
  synchronized(announcementLock()) {
    String correlationId = data?.correlationId?.toString()
    Map active = getCurrentAnnouncementRestore(correlationId, 'uri')
    if(active == null || active.attempt != data?.attempt) {
      // A dropped callback never reports PLAYBACK_RESTORED, and the parent group queue has no watchdog for it.
      logDebug("Ignoring announcement restore callback correlation=${correlationId}, stage=${data?.stage}, callbackAttempt=${data?.attempt}, activeAttempt=${active?.attempt}, restoreActive=${active != null}")
      return
    }
    Integer status = response?.status
    if(status != 200 || response.hasError()) {
      active.status = status
      Integer attempt = active.attempt as Integer
      if(status != null && status >= 500 && status < 600 && attempt <= ANNOUNCEMENT_RESTORE_RETRY_DELAYS.size()) {
        active.stage = 'uri-retry'
        active.attempt = attempt + 1
        planAnnouncementLog(plan, 'debug', "Scheduling playback restore attempt ${active.attempt} for ${correlationId} after HTTP ${status}".toString())
        runIn(ANNOUNCEMENT_RESTORE_RETRY_DELAYS[attempt - 1], 'retryAnnouncementPlaybackUri',
            [overwrite: false, data: [correlationId: correlationId, attempt: active.attempt]])
      } else {
        List<Map<String, String>> candidates = active.candidates instanceof List
            ? (List<Map<String, String>>)active.candidates : []
        Integer nextIndex = (active.candidateIndex instanceof Number
            ? ((Number)active.candidateIndex).intValue() : 0) + 1
        if(nextIndex < candidates.size()) {
          Map<String, String> nextCandidate = candidates[nextIndex]
          active.candidateIndex = nextIndex
          active.attempt = 1
          active.restoredUri = nextCandidate.uri
          planAnnouncementLog(plan, 'debug', "Playback restore URI attempt failed (HTTP ${status}) for ${correlationId}; trying fallback candidate ${nextCandidate.uri}".toString())
          planSetAnnouncementRestoreUri(plan, nextCandidate.uri, nextCandidate.metaData, correlationId)
        } else {
          planFinishAnnouncementRestore(plan, correlationId, false, "set-uri-failed-${status}".toString())
        }
      }
    } else {
      active.remove('status')
      active.uriRestored = true
      planAdvanceAnnouncementRestore(plan, correlationId, active.snapshot as Map, active)
    }
  }
  executeAnnouncementPlan(plan)
}

void planAdvanceAnnouncementRestore(Map plan, String correlationId, Map snapshot, Map active = null) {
  String uri = active?.restoredUri?.toString() ?: snapshot.currentUri?.toString()
  // Live radio, HLS streams, TV/HDMI, and Line-In cannot be seeked or restored with track/playmode.
  if(isLiveOrInputAnnouncementSource(uri)) {
    planFinishAnnouncementRestore(plan, correlationId, true, null)
    return
  }
  Integer track = null
  try { track = snapshot.track?.toString()?.toInteger() } catch(Exception ignored) { track = null }
  Long positionMillis = null
  try { positionMillis = snapshot.positionMillis?.toString()?.toLong() } catch(Exception ignored) { positionMillis = null }
  if(isQueueAnnouncementSource(uri) && track != null && track > 0) {
    planAnnouncementRestoreSeek(plan, correlationId, 'TRACK_NR', track.toString(), 'track')
  } else if(positionMillis != null && positionMillis > 0L) {
    planAnnouncementRestoreSeek(plan, correlationId, 'REL_TIME', formatSonosTime(positionMillis), 'position')
  } else if(isQueueAnnouncementSource(uri)) {
    planAnnouncementRestorePlayMode(plan, correlationId)
  } else {
    planFinishAnnouncementRestore(plan, correlationId, true, null)
  }
}

void planAnnouncementRestoreSeek(Map plan, String correlationId, String unit, String target, String stage) {
  String ip = getLocalUpnpHostForGroupOperation()
  if(!ip) { planFinishAnnouncementRestore(plan, correlationId, false, 'coordinator-unavailable'); return }
  Map params = getSoapActionParams(ip, AVTransport, 'Seek', [Unit: unit, Target: target])
  planAnnouncementRestoreDispatch(plan, correlationId, stage, 'announcementPlaybackSeekRestored', params)
}

void announcementPlaybackSeekRestored(AsyncResponse response, Map data = null) {
  Map plan = newAnnouncementPlan()
  synchronized(announcementLock()) {
    String correlationId = data?.correlationId?.toString()
    String stage = data?.stage?.toString()
    if(!(stage in ['track', 'position'])) { return }
    Map active = getCurrentAnnouncementRestore(correlationId, stage)
    if(active == null || active.attempt != data?.attempt) {
      // A dropped callback never reports PLAYBACK_RESTORED, and the parent group queue has no watchdog for it.
      logDebug("Ignoring announcement restore callback correlation=${correlationId}, stage=${data?.stage}, callbackAttempt=${data?.attempt}, activeAttempt=${active?.attempt}, restoreActive=${active != null}")
      return
    }
    Map snapshot = active.snapshot instanceof Map ? (Map)active.snapshot : [:]
    String restoredUri = active.restoredUri?.toString() ?: snapshot.currentUri?.toString()
    if(response?.status != 200 || response.hasError()) {
      active.stepFailure = [stage: data?.stage, status: response?.status, reason: "${data?.stage}-restore-failed-${response?.status}".toString()]
      planAnnouncementLog(plan, 'warn', "Could not restore ${data?.stage} for announcement ${correlationId}: status=${response?.status}".toString())
      // The saved position belongs to the saved track, so it is not applied after a failed track seek.
      if(isQueueAnnouncementSource(restoredUri)) {
        planAnnouncementRestorePlayMode(plan, correlationId)
      } else {
        planFinishAnnouncementRestore(plan, correlationId, true, null)
      }
    } else {
      Long positionMillis = null
      if(data?.stage == 'track') {
        try { positionMillis = snapshot.positionMillis?.toString()?.toLong() } catch(Exception ignored) { positionMillis = null }
      }
      if(positionMillis != null && positionMillis > 0L) {
        planAnnouncementRestoreSeek(plan, correlationId, 'REL_TIME', formatSonosTime(positionMillis), 'position')
      } else if(isQueueAnnouncementSource(restoredUri)) {
        planAnnouncementRestorePlayMode(plan, correlationId)
      } else {
        planFinishAnnouncementRestore(plan, correlationId, true, null)
      }
    }
  }
  executeAnnouncementPlan(plan)
}

void planAnnouncementRestorePlayMode(Map plan, String correlationId) {
  Map active = getCurrentAnnouncementRestore(correlationId)
  Map snapshot = active?.snapshot instanceof Map ? (Map)active.snapshot : [:]
  if(announcementRestoreSuperseded(active) || isExternalTakeoverDuringRestore(active, snapshot)) {
    planAnnouncementLog(plan, 'info', "Stopping playback restore ${correlationId} before play mode; external playback or a newer transport command took over".toString())
    planCompleteAnnouncementRestore(plan, correlationId, false, 'external-playback')
    return
  }
  String playMode = snapshot.playMode?.toString()
  if(!playMode) { planFinishAnnouncementRestore(plan, correlationId, true, null); return }
  Map<String, Boolean> fields = playModeFieldsForRestore(playMode)
  if(fields.isEmpty()) { planFinishAnnouncementRestore(plan, correlationId, true, null); return }
  // The restore writes through the serialized mode lane with the sequence
  // captured at announcement time, so a newer explicit mode command is never
  // overwritten by a stale restore (CR-15). Crossfade is not part of the
  // Sonos play-mode state and stays untouched.
  Long requestedAt = snapshot.playModeSequence instanceof Number
      ? ((Number)snapshot.playModeSequence).longValue() : null
  playerSetPlayModes(fields, requestedAt)
  planFinishAnnouncementRestore(plan, correlationId, true, 'play-mode-queued')
}

@CompileStatic
private static Map<String, Boolean> playModeFieldsForRestore(String playMode) {
  Map<String, List<String>> modes = [
    NORMAL: ['off', 'off', 'off'], REPEAT_ALL: ['off', 'on', 'off'], REPEAT_ONE: ['on', 'off', 'off'],
    SHUFFLE_NOREPEAT: ['off', 'off', 'on'], SHUFFLE: ['off', 'on', 'on'], SHUFFLE_REPEAT_ONE: ['on', 'off', 'on']
  ]
  List<String> values = playMode ? modes[playMode] : null
  if(values == null) { return [:] }
  return [repeatOne: values[0] == 'on', repeat: values[1] == 'on', shuffle: values[2] == 'on']
}

String formatSonosTime(Long positionMillis) {
  Duration duration = Duration.ofMillis(Math.max(0L, positionMillis))
  Long hours = duration.toHours()
  Duration afterHours = duration.minusHours(hours)
  Long minutes = afterHours.toMinutes()
  Long seconds = afterHours.minusMinutes(minutes).seconds
  return String.format(Locale.ROOT, '%02d:%02d:%02d', hours, minutes, seconds)
}

void planFinishAnnouncementRestore(Map plan, String correlationId, Boolean success, String reason) {
  Map active = getCurrentAnnouncementRestore(correlationId)
  if(active?.correlationId?.toString() != correlationId) { return }
  Map snapshot = active.snapshot instanceof Map ? (Map)active.snapshot : [:]
  String restoredUri = active.restoredUri?.toString() ?: snapshot.currentUri?.toString()
  String transportState = snapshot.transportState?.toString()
  Boolean shouldResumeTransport = isHomeTheaterSource(restoredUri)
      ? transportState in ['PLAYING', 'TRANSITIONING']
      : transportState in ['PLAYING', 'TRANSITIONING', 'PAUSED_PLAYBACK']
  // Someone who paused the announcement wants silence, so its source is reloaded but not started.
  if(success && shouldResumeTransport && snapshot.pausedByUser != true) {
    String ip = getLocalUpnpHostForGroupOperation()
    if(ip) {
      String action = transportState == 'PAUSED_PLAYBACK' ? 'Pause' : 'Play'
      Map params = getSoapActionParams(ip, AVTransport, action)
      planAnnouncementRestoreDispatch(plan, correlationId, 'transport', 'announcementPlaybackTransportRestored', params)
      return
    }
    success = false
    reason = 'coordinator-unavailable'
  }
  planCompleteAnnouncementRestore(plan, correlationId, success, reason)
}

void announcementPlaybackTransportRestored(AsyncResponse response, Map data = null) {
  Map plan = newAnnouncementPlan()
  synchronized(announcementLock()) {
    String correlationId = data?.correlationId?.toString()
    Map active = getCurrentAnnouncementRestore(correlationId, 'transport')
    if(active == null || active.attempt != data?.attempt) {
      // A dropped callback never reports PLAYBACK_RESTORED, and the parent group queue has no watchdog for it.
      logDebug("Ignoring announcement restore callback correlation=${correlationId}, stage=${data?.stage}, callbackAttempt=${data?.attempt}, activeAttempt=${active?.attempt}, restoreActive=${active != null}")
      return
    }
    Boolean success = response?.status == 200 && response.hasError() == false
    // A reloaded source is STOPPED at its restored position, and Sonos rejects Pause from STOPPED (HTTP 500).
    // Soundbar TV inputs can also reject Play with HTTP 500 once SetAVTransportURI has restored TV input.
    Map restoredSnapshot = active.snapshot instanceof Map ? (Map)active.snapshot : [:]
    String restoredUri = active.restoredUri?.toString() ?: restoredSnapshot.currentUri?.toString()
    if(!success && response?.status == 500 &&
        (restoredSnapshot.transportState?.toString() == 'PAUSED_PLAYBACK' || isHomeTheaterSource(restoredUri))) {
      logDebug("Transport command was rejected for ${correlationId}; the restored transport is already in place")
      success = true
    }
    if(!success) { active.status = response?.status }
    planCompleteAnnouncementRestore(plan, correlationId, success,
        success ? null : "transport-resume-failed-${response?.status}".toString())
  }
  executeAnnouncementPlan(plan)
}

void planCompleteAnnouncementRestore(Map plan, String correlationId, Boolean success, String reason) {
  Map active = getCurrentAnnouncementRestore(correlationId)
  if(active?.correlationId?.toString() != correlationId) { return }
  Map failure = active.stepFailure as Map
  if(success && failure != null) {
    success = false
    reason = failure.reason?.toString()
  }
  Map result = [restored: success, reason: reason]
  if(reason == 'external-playback') {
    result.skipped = reason
  } else if(!success) {
    runtimeState.lastAnnouncementPlaybackRestoreFailure = [correlationId: correlationId,
        snapshot: active.snapshot, stage: failure?.reason == reason ? failure?.stage : active.stage,
        status: failure?.reason == reason ? failure?.status : active.status,
        attempt: active.attempt, reason: reason, timestamp: now()]
  }
  runtimeState.remove('announcementPlaybackRestore')
  runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
  if(runtimeState.groupAnnouncementStream?.correlationId == correlationId) {
    runtimeState.remove('groupAnnouncementStream')
  }
  if(!success) { planAnnouncementLog(plan, 'warn', "Playback restore for ${correlationId} was incomplete: ${reason}".toString()) }
  plan.soap = null
  ((List)plan.progress) << [correlationId: correlationId, phase: 'PLAYBACK_RESTORED', details: result]
}



@CompileStatic
void devicePlayTrack(String uri, BigDecimal volume = null) {
  volume = normalizePublicPlaybackVolume(volume)
  componentLoadStreamUrlLocal(uri, volume)
}

@CompileStatic
void mute(){ playerSetPlayerMute(true) }
@CompileStatic
void unmute(){ playerSetPlayerMute(false) }

/**
 * Preset activation: send the volume now, bypassing the grouped-volume stagger. With unmute, the speaker is unmuted
 * only once Sonos accepts the volume, so it never becomes audible at its previous level. confirm is returned to the
 * parent with the outcome; the parent holds the preset's playback until Sonos accepts the volume.
 */
void setPresetLevel(BigDecimal level, Boolean unmute, Map confirm = null) {
  if(confirm != null && !getLocalUpnpHost()) {
    reportPresetVolume(confirm, 'the volume was not sent because this player has no known IP address')
    return
  }
  String playerId = getId()
  synchronized(volumeLock(playerId)) {
    cancelVolumeFade()
    cancelPendingUnmutes([playerId])
    String unmuteToken = unmute ? UUID.randomUUID().toString() : null
    if(unmuteToken) { pendingPresetUnmutes.put(playerId ?: '', unmuteToken) }
    playerSetPlayerVolume(Math.max(0, Math.min(100, roundVolume(level))), [unmuteToken: unmuteToken, confirm: confirm])
  }
}

/**
 * The preset volume was accepted: unmute, unless a newer command replaced the request. A failure leaves the speaker
 * muted. Either way the parent gets the outcome; it repeats a volume that is not confirmed in time.
 */
void presetVolumeCallback(AsyncResponse response, Map data) {
  localControlCallback(response, data)
  Boolean accepted = response?.status == 200 && !response.hasError()
  String playerId = getId()
  // Claim and send under the player's lock, so a newer mute is always sent after this unmute or cancels it.
  synchronized(volumeLock(playerId)) {
    Boolean current = pendingPresetUnmutes.remove(playerId ?: '', data?.unmuteToken?.toString() ?: '')
    if(current && accepted) { playerSetPlayerMute(false) }
  }
  // Outside the player's lock: the parent app is never called under a driver lock.
  if(data?.confirm instanceof Map) { reportPresetVolume((Map)data.confirm, accepted ? null : describeSoapFailure(response)) }
}

/** Tell the parent whether Sonos accepted a preset volume; error says why not, null means it did. */
void reportPresetVolume(Map confirm, String error) {
  timedParentCall('presetVolumeResult') { parent?.presetVolumeResult(confirm + [error: error]) }
}

void cancelPendingUnmutes(List<String> playerIds) {
  playerIds.each { String id -> synchronized(volumeLock(id)) { pendingPresetUnmutes.remove(id ?: '') } }
}

Object volumeLock(String deviceId) {
  String key = deviceId ?: ''
  Object lock = volumeLocks.get(key)
  if(lock == null) {
    Object created = new Object()
    lock = volumeLocks.putIfAbsent(key, created) ?: created
  }
  return lock
}

void setLevel(BigDecimal level, BigDecimal duration = null) {
  // Command selection, fade cancellation and dispatch are one critical section per player, so a newer fade
  // cannot start between an immediate command's cancel and its send.
  synchronized(volumeLock(getId())) { setLevelLocked(level, duration) }
}

private void setLevelLocked(BigDecimal level, BigDecimal duration) {
  Integer targetVolume = Math.max(0, Math.min(100, roundVolume(level)))
  if(targetVolume == 0) { cancelPendingUnmutes([getId()]) }
  if(duration == null || duration <= 0) {
    cancelVolumeFade()
    dispatchPlayerVolume(targetVolume)
    return
  }
  String deviceId = getId()
  if(!deviceId) {
    dispatchPlayerVolume(targetVolume)
    return
  }
  // A new fade always replaces the running one and ramps from the last volume that fade sent, because the
  // cached volume attribute lags the commands in flight. With no fade running the live attribute is the start.
  Map runningFade = volumeFadeState.get(deviceId)
  Integer currentVolume = runningFade != null && runningFade.lastSentVolume != null ?
    (runningFade.lastSentVolume as Integer) : getPlayerVolume()
  Integer delta = Math.abs(targetVolume - currentVolume)
  if(delta == 0) {
    // For a grouped player lastSentVolume can be a queued step that never reached the speaker; cancelling
    // would drop it, so send the target when a step is still waiting for its staggered flush.
    Boolean unsent = pendingGroupedPlayerVolumes.containsKey(deviceId)
    cancelVolumeFade()
    if(unsent) { dispatchPlayerVolume(targetVolume) }
    return
  }
  Integer durationSeconds = duration as Integer
  // If the duration is too short for the delta, just send a single command
  if(durationSeconds < 2 || delta <= 1) {
    cancelVolumeFade()
    dispatchPlayerVolume(targetVolume)
    return
  }
  // Calculate step interval: at least 1 second between commands
  Integer steps = Math.min(delta, durationSeconds)
  Integer intervalMs = (Integer)((durationSeconds * 1000) / steps)
  if(intervalMs < 1000) { intervalMs = 1000 }
  // Recalculate steps based on actual interval
  steps = (Integer)(durationSeconds * 1000 / intervalMs)
  if(steps < 1) { steps = 1 }
  BigDecimal volumeStep = (BigDecimal)(targetVolume - currentVolume) / steps
  // Cancel any existing fade and start new one. The device runs unlocked (singleThreaded: false), so fade
  // transitions are serialized on the fade map and every step carries the generation it was scheduled for.
  // setLevel() already holds the per-player lock.
  cancelVolumeFade()
  // Hubitat's sandbox rejects System.nanoTime(); a UUID is unique per fade and needs no clock.
  String generation = UUID.randomUUID().toString()
  Map fadeState = [
    targetVolume: targetVolume,
    startVolume: currentVolume,
    lastSentVolume: currentVolume,
    volumeStep: volumeStep,
    currentStep: 0,
    totalSteps: steps,
    intervalMs: intervalMs,
    generation: generation
  ]
  volumeFadeState.put(deviceId, fadeState)
  logDebug("Starting volume fade from ${currentVolume} to ${targetVolume} over ${durationSeconds}s (${steps} steps, ${intervalMs}ms interval)")
  runInMillis(intervalMs, 'volumeFadeStep', [overwrite: true, data: [generation: generation]])
}

void volumeFadeStep(Map data = [:]) {
  String deviceId = getId()
  if(!deviceId) { return }
  // The generation check, the volume dispatch and the reschedule are one critical section with cancel and
  // start, so a step that was already running when a fade was cancelled can neither send a volume nor put
  // the fade back.
  synchronized(volumeLock(deviceId)) {
    Map fadeState = volumeFadeState.get(deviceId)
    if(fadeState == null || fadeState.generation != data?.generation) { return }
    Integer currentStep = (fadeState.currentStep as Integer) + 1
    Integer totalSteps = fadeState.totalSteps as Integer
    Integer targetVolume = fadeState.targetVolume as Integer
    if(currentStep >= totalSteps) {
      // Final step: set exact target volume and clean up
      volumeFadeState.remove(deviceId)
      dispatchPlayerVolume(targetVolume)
      logDebug("Volume fade complete: volume set to ${targetVolume}")
      return
    }
    Integer startVolume = fadeState.startVolume as Integer
    BigDecimal volumeStep = fadeState.volumeStep as BigDecimal
    Integer newVolume = Math.round(startVolume + (volumeStep * currentStep)) as Integer
    newVolume = Math.max(0, Math.min(100, newVolume))
    Map updated = new LinkedHashMap(fadeState)
    updated.currentStep = currentStep
    // Intended ramp position; for a grouped player the dispatch below may only queue it.
    updated.lastSentVolume = newVolume
    if(!volumeFadeState.replace(deviceId, fadeState, updated)) { return }
    dispatchPlayerVolume(newVolume)
    Integer intervalMs = fadeState.intervalMs as Integer
    runInMillis(intervalMs, 'volumeFadeStep', [overwrite: true, data: [generation: fadeState.generation]])
  }
}

void cancelVolumeFade() {
  String deviceId = getId()
  synchronized(volumeLock(deviceId)) {
    if(deviceId) {
      volumeFadeState.remove(deviceId)
      pendingGroupedPlayerVolumes.remove(deviceId)
    }
    unschedule('volumeFadeStep')
    unschedule('flushPendingGroupedPlayerVolume')
  }
}

/**
 * Send a player-volume command without flooding a currently grouped household.
 * A direct player-volume command remains the correct operation for the public
 * player device; only its timing changes when the player is in a multi-player
 * Sonos group. Group devices that use proportional volume still use the
 * dedicated groupVolume API through setGroupVolume().
 */
void dispatchPlayerVolume(Integer volume) {
  String playerId = getId()
  synchronized(volumeLock(playerId)) { dispatchPlayerVolumeLocked(playerId, volume) }
}

private void dispatchPlayerVolumeLocked(String playerId, Integer volume) {
  if(playerId == null || playerId == '') {
    playerSetPlayerVolume(volume)
    return
  }

  if(!getIsGrouped()) {
    pendingGroupedPlayerVolumes.remove(playerId)
    unschedule('flushPendingGroupedPlayerVolume')
    playerSetPlayerVolume(volume)
    return
  }

  pendingGroupedPlayerVolumes.put(playerId, volume)
  Integer memberIndex = getGroupPlayerIds().indexOf(playerId)
  Integer delayMs = memberIndex >= 0 ? (memberIndex + 1) * GROUPED_PLAYER_VOLUME_STAGGER_MS : GROUPED_PLAYER_VOLUME_STAGGER_MS
  logDebug("Queueing grouped player volume ${volume} for ${delayMs}ms to avoid a command burst")
  runInMillis(delayMs, 'flushPendingGroupedPlayerVolume', [overwrite: true])
}

void flushPendingGroupedPlayerVolume() {
  String playerId = getId()
  if(playerId == null || playerId == '') {
    return
  }
  // Claim and send under the per-player lock so a cancel cannot clear the queue between the two.
  synchronized(volumeLock(playerId)) {
    Integer volume = pendingGroupedPlayerVolumes.remove(playerId)
    if(volume != null) {
      playerSetPlayerVolume(volume)
    }
  }
}

@CompileStatic
Boolean isVolumeFadeInProgress() {
  String deviceId = getId()
  return deviceId ? volumeFadeState.containsKey(deviceId) : false
}

@CompileStatic
void setVolume(BigDecimal level) { setLevel(level) }
void setVolumeZero() { setLevel(0G) }
@CompileStatic
void setTreble(BigDecimal level) { componentSetTrebleLocal(level)}
@CompileStatic
void setBass(BigDecimal level) { componentSetBassLocal(level)}
@CompileStatic
void setLoudness(String mode) { componentSetLoudnessLocal(mode == 'on')}
@CompileStatic
void setBalance(BigDecimal level) { componentSetBalanceLocal(level)}
void setBalance(Integer level) { setBalance(level as BigDecimal) }
void setNightMode(String mode) {
  if(!hasHTPlaybackCapability()) {
    logWarn("Night Mode is only supported on Sonos soundbar speakers (Arc, Beam, Ray, Playbar, Playbase)")
    return
  }
  String ip = getLocalUpnpHost()
  Map controlValues = [EQType: 'NightMode', DesiredValue: mode == 'on' ? 1 : 0]
  Map params = getSoapActionParams(ip, RenderingControl, 'SetEQ', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}
void setSpeechEnhancement(String mode) {
  if(!hasHTPlaybackCapability()) {
    logWarn("Speech Enhancement is only supported on Sonos soundbar speakers (Arc, Beam, Ray, Playbar, Playbase)")
    return
  }
  String ip = getLocalUpnpHost()
  Map controlValues = [EQType: 'DialogLevel', DesiredValue: mode == 'on' ? 1 : 0]
  Map params = getSoapActionParams(ip, RenderingControl, 'SetEQ', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}

void selectLineIn(String sourceIdentifier = null) {
  if(deferCommandToParentDuringGroupOperation('selectLineIn', [sourceIdentifier])) { return }
  if(routeGroupedPlaybackCommandToCoordinator('selectLineIn', [sourceIdentifier])) { return }
  requestParentCoordinatorCommand('selectLineIn', [sourceIdentifier])
}

/** Select a Line-In source after the controller has resolved and validated its RINCON. */
void selectLineInRincon(String rinconId) {
  if(rinconId == null || !rinconId.startsWith('RINCON_')) {
    logWarn("Cannot select Line-In without a valid RINCON ID")
    return
  }
  String lineInURI = "x-rincon-stream:${rinconId}"
  logDebug("Switching to Line-In source: ${lineInURI}")
  String ip = getLocalUpnpHost()
  Map controlValues = [CurrentURI: lineInURI]
  Map params = getSoapActionParams(ip, AVTransport, 'SetAVTransportURI', controlValues)
  postSonosSoapAsync('localControlCallback', params)
  play()
}

void selectTV() {
  if(deferCommandToParentDuringGroupOperation('selectTV')) { return }
  if(routeGroupedPlaybackCommandToCoordinator('selectTV')) { return }
  if(!hasHTPlaybackCapability()) {
    logWarn("TV input is only supported on Sonos home theater speakers")
    return
  }
  String rinconId = getId()
  String tvURI = "x-sonos-htastream:${rinconId}:spdif"
  logDebug("Switching to TV source: ${tvURI}")
  String ip = getLocalUpnpHost()
  Map controlValues = [CurrentURI: tvURI]
  Map params = getSoapActionParams(ip, AVTransport, 'SetAVTransportURI', controlValues)
  postSonosSoapAsync('localControlCallback', params)
  play()
}

/** Ask the parent app to run a command on this player's coordinator; the boolean return is the acknowledgement. */
void requestParentCoordinatorCommand(String command, List args = []) {
  if(!command || parent == null) {
    return
  }
  Map payload = stampParentPayload([
    playerDni: device.getDeviceNetworkId(),
    requestId: UUID.randomUUID().toString(),
    createdAt: now(),
    command: command,
    args: args ?: []
  ])
  try {
    Boolean accepted = timedParentCall('playerCommandRequest') { parent.playerCommandRequest(payload) } as Boolean
    if(accepted) {
      logDebug("Parent accepted command ${command} (${payload.requestId})")
    } else {
      logWarn("Parent rejected command ${command} (${payload.requestId})")
    }
  } catch(Exception e) {
    logWarn("Parent command ${command} (${payload.requestId}) failed: ${e.message}")
  }
}

/** Route group-wide playback changes from a follower to its current coordinator. */
Boolean routeGroupedPlaybackCommandToCoordinator(String command, List args = []) {
  if(!isGroupedAndNotCoordinator()) { return false }
  requestParentCoordinatorCommand(command, args)
  return true
}

/** Route media commands through the app while this player is registered with
 * an active topology-only operation, allowing deferral by the operation roster. */
Boolean deferCommandToParentDuringGroupOperation(String command, List args = []) {
  if(!runtimeState.groupTopologyOperationId) { return false }
  requestParentCoordinatorCommand(command, args)
  return true
}

void muteGroup(){
  if(isGroupedAndCoordinator()) {
    playerSetGroupMute(true)
  } else if(isGroupedAndNotCoordinator()) {
    requestParentCoordinatorCommand('muteGroup')
  }
  else { playerSetPlayerMute(true) }
}
void unmuteGroup(){
  if(isGroupedAndCoordinator()) {
    playerSetGroupMute(false)
  } else if(isGroupedAndNotCoordinator()) {
    requestParentCoordinatorCommand('unmuteGroup')
  }
  else { playerSetPlayerMute(false) }
}
void setGroupVolume(BigDecimal level, BigDecimal duration = null) {
  Boolean isCoord = isGroupedAndCoordinator()
  Boolean isFollower = isGroupedAndNotCoordinator()
  if(isFollower) {
    // Delegation holds no player lock: it calls the parent app, which must never be reached under a driver lock.
    logDebug("setGroupVolume: Delegating to coordinator")
    requestParentCoordinatorCommand('setGroupVolume', [level, duration])
    return
  }
  // Before taking this player's lock: cancelling takes each member's lock, and two are never held at once.
  if(roundVolume(level) <= 0) { cancelPendingUnmutes([getId()] + getGroupPlayerIds()) }
  synchronized(volumeLock(getId())) { setGroupVolumeLocked(level, duration, isCoord) }
}

private void setGroupVolumeLocked(BigDecimal level, BigDecimal duration, Boolean isCoord) {
  logDebug("setGroupVolume(${level}) - isGroupedAndCoordinator: ${isCoord}, isGrouped: ${this.device.currentValue('isGrouped', true)}, isGroupCoordinator: ${getIsGroupCoordinator()}")
  String deviceId = getId()
  Integer targetVolume = Math.max(0, Math.min(100, roundVolume(level)))
  Boolean useGroupApi = isCoord
  if(duration == null || duration <= 0) {
    cancelGroupVolumeFade()
    if(useGroupApi) {
      logDebug("setGroupVolume: Using playerSetGroupVolume (Sonos group API)")
      playerSetGroupVolume(targetVolume)
    } else {
      logDebug("setGroupVolume: Falling back to playerSetPlayerVolume (individual)")
      playerSetPlayerVolume(targetVolume)
    }
    return
  }
  if(!deviceId) {
    if(useGroupApi) { playerSetGroupVolume(targetVolume) }
    else { playerSetPlayerVolume(targetVolume) }
    return
  }
  // Rapid-call detection: if an external app is managing the fade by calling setGroupVolume in a loop
  Long now = now()
  Long lastCall = lastGroupVolumeFadeCallTime.put(deviceId, now)
  if(lastCall != null && (now - lastCall) < 2000) {
    logDebug("Rapid setGroupVolume calls detected (${now - lastCall}ms apart) — setting group volume directly to ${targetVolume}")
    cancelGroupVolumeFade()
    if(useGroupApi) { playerSetGroupVolume(targetVolume) }
    else { playerSetPlayerVolume(targetVolume) }
    return
  }
  Integer currentVolume = useGroupApi ? (this.device.currentValue('groupVolume', true) as Integer ?: 0) : getPlayerVolume()
  Integer delta = Math.abs(targetVolume - currentVolume)
  if(delta == 0) {
    cancelGroupVolumeFade()
    return
  }
  Integer durationSeconds = duration as Integer
  if(durationSeconds < 2 || delta <= 1) {
    cancelGroupVolumeFade()
    if(useGroupApi) { playerSetGroupVolume(targetVolume) }
    else { playerSetPlayerVolume(targetVolume) }
    return
  }
  Integer steps = Math.min(delta, durationSeconds)
  Integer intervalMs = (Integer)((durationSeconds * 1000) / steps)
  if(intervalMs < 1000) { intervalMs = 1000 }
  steps = (Integer)(durationSeconds * 1000 / intervalMs)
  if(steps < 1) { steps = 1 }
  BigDecimal volumeStep = (BigDecimal)(targetVolume - currentVolume) / steps
  synchronized(volumeLock(deviceId)) {
    cancelGroupVolumeFade()
    String generation = UUID.randomUUID().toString()
    Map fadeState = [
      targetVolume: targetVolume,
      startVolume: currentVolume,
      volumeStep: volumeStep,
      currentStep: 0,
      totalSteps: steps,
      intervalMs: intervalMs,
      useGroupApi: useGroupApi,
      generation: generation
    ]
    groupVolumeFadeState.put(deviceId, fadeState)
    logDebug("Starting group volume fade from ${currentVolume} to ${targetVolume} over ${durationSeconds}s (${steps} steps, ${intervalMs}ms interval)")
    runInMillis(intervalMs, 'groupVolumeFadeStep', [overwrite: true, data: [generation: generation]])
  }
}

void groupVolumeFadeStep(Map data = [:]) {
  String deviceId = getId()
  if(!deviceId) { return }
  synchronized(volumeLock(deviceId)) {
    Map fadeState = groupVolumeFadeState.get(deviceId)
    if(fadeState == null || fadeState.generation != data?.generation) { return }
    Integer currentStep = (fadeState.currentStep as Integer) + 1
    Integer totalSteps = fadeState.totalSteps as Integer
    Integer targetVolume = fadeState.targetVolume as Integer
    Boolean useGroupApi = fadeState.useGroupApi as Boolean
    if(currentStep >= totalSteps) {
      groupVolumeFadeState.remove(deviceId)
      lastGroupVolumeFadeCallTime.remove(deviceId)
      if(useGroupApi) { playerSetGroupVolume(targetVolume) }
      else { playerSetPlayerVolume(targetVolume) }
      logDebug("Group volume fade complete: volume set to ${targetVolume}")
      return
    }
    Integer startVolume = fadeState.startVolume as Integer
    BigDecimal volumeStep = fadeState.volumeStep as BigDecimal
    Integer newVolume = Math.round(startVolume + (volumeStep * currentStep)) as Integer
    newVolume = Math.max(0, Math.min(100, newVolume))
    Map updated = new LinkedHashMap(fadeState)
    updated.currentStep = currentStep
    if(!groupVolumeFadeState.replace(deviceId, fadeState, updated)) { return }
    if(useGroupApi) { playerSetGroupVolume(newVolume) }
    else { playerSetPlayerVolume(newVolume) }
    Integer intervalMs = fadeState.intervalMs as Integer
    runInMillis(intervalMs, 'groupVolumeFadeStep', [overwrite: true, data: [generation: fadeState.generation]])
  }
}

void cancelGroupVolumeFade() {
  String deviceId = getId()
  synchronized(volumeLock(deviceId)) {
    if(deviceId) { groupVolumeFadeState.remove(deviceId) }
    unschedule('groupVolumeFadeStep')
  }
}

@CompileStatic
Boolean isGroupVolumeFadeInProgress() {
  String deviceId = getId()
  return deviceId ? groupVolumeFadeState.containsKey(deviceId) : false
}

@CompileStatic
void setGroupLevel(BigDecimal level, BigDecimal duration = null) { setGroupVolume(level, duration) }
@CompileStatic
void setGroupMute(String mode) {
  logDebug("Setting group mute to ${mode}")
  if(mode == 'muted') { muteGroup() }
  else { unmuteGroup() }
}
void groupVolumeUp() {
  if(isGroupedAndCoordinator()) {
    playerSetGroupRelativeVolume(getGroupVolumeAdjAmount())
  } else if(isGroupedAndNotCoordinator()) {
    requestParentCoordinatorCommand('groupVolumeUp')
  }
  else { playerSetPlayerRelativeVolume(getPlayerVolumeAdjAmount()) }
}
void groupVolumeDown() {
  if(isGroupedAndCoordinator()) {
    playerSetGroupRelativeVolume(-getGroupVolumeAdjAmount())
  } else if(isGroupedAndNotCoordinator()) {
    requestParentCoordinatorCommand('groupVolumeDown')
  }
  else { playerSetPlayerRelativeVolume(-getPlayerVolumeAdjAmount()) }
}

@CompileStatic
void volumeUp() { playerSetPlayerRelativeVolume(getPlayerVolumeAdjAmount()) }
@CompileStatic
void volumeDown() { playerSetPlayerRelativeVolume(-getPlayerVolumeAdjAmount()) }

@CompileStatic
Integer getPlayerVolumeAdjAmount() {
  Integer currentVolume = (this.device.currentValue('volume', true) as Integer) ?: 0
  if(currentVolume < 11) {
    return getVolumeAdjustAmountLow()
  } else if(currentVolume >= 11 && currentVolume < 21) {
    return getVolumeAdjustAmountMid()
  } else {
    return getVolumeAdjustAmount()
  }
}

@CompileStatic
Integer getGroupVolumeAdjAmount() {
  Integer currentVolume = (this.device.currentValue('groupVolume', true) as Integer) ?: 0
  if(currentVolume < 11) {
    return getVolumeAdjustAmountLow()
  } else if(currentVolume >= 11 && currentVolume < 21) {
    return getVolumeAdjustAmountMid()
  } else {
    return getVolumeAdjustAmount()
  }
}

@CompileStatic
void play() {
  if(deferCommandToParentDuringGroupOperation('play')) { return }
  if(routeGroupedPlaybackCommandToCoordinator('play')) { return }
  playerPlay()
}
@CompileStatic
void stop() {
  if(deferCommandToParentDuringGroupOperation('stop')) { return }
  if(routeGroupedPlaybackCommandToCoordinator('stop')) { return }
  cancelPendingAmazonMusicAutoPlay()
  playerStop()
}

@CompileStatic
void pause() {
  if(deferCommandToParentDuringGroupOperation('pause')) { return }
  if(routeGroupedPlaybackCommandToCoordinator('pause')) { return }
  cancelPendingAmazonMusicAutoPlay()
  playerPause()
}
@CompileStatic
void nextTrack() {
  if(deferCommandToParentDuringGroupOperation('nextTrack')) { return }
  if(routeGroupedPlaybackCommandToCoordinator('nextTrack')) { return }
  playerSkipToNextTrack()
}
@CompileStatic
void previousTrack() {
  if(deferCommandToParentDuringGroupOperation('previousTrack')) { return }
  if(routeGroupedPlaybackCommandToCoordinator('previousTrack')) { return }
  playerSkipToPreviousTrack()
}





@CompileStatic
void loadFavorite(String favoriteId = null) {
  if(StringUtils.isBlank(favoriteId)) {
    String randomFavoriteId = selectRandomAvailableId(getFavoriteIds())
    if(randomFavoriteId == null) {
      queueRandomMediaLoad('favorite')
      getFavorites()
      return
    }
    favoriteId = randomFavoriteId
  }
  String queueMode = "REPLACE"
  String autoPlay = 'true'
  String repeatMode = 'repeat all'
  String shuffleMode = 'false'
  String crossfadeMode = 'on'
  loadFavoriteFull(favoriteId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadFavoriteFull(String favoriteId) {
  String queueMode = "REPLACE"
  String autoPlay = 'true'
  String repeatMode = 'repeat all'
  String shuffleMode = 'false'
  String crossfadeMode = 'on'
  loadFavoriteFull(favoriteId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadFavoriteFull(String favoriteId, String repeatMode) {
  String queueMode = "REPLACE"
  String autoPlay = 'true'
  String shuffleMode = 'false'
  String crossfadeMode = 'on'
  loadFavoriteFull(favoriteId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadFavoriteFull(String favoriteId, String repeatMode, String queueMode) {
  String autoPlay = 'true'
  String shuffleMode = 'false'
  String crossfadeMode = 'on'
  loadFavoriteFull(favoriteId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadFavoriteFull(String favoriteId, String repeatMode, String queueMode, String shuffleMode) {
  String autoPlay = 'true'
  String crossfadeMode = 'on'
  loadFavoriteFull(favoriteId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadFavoriteFull(String favoriteId, String repeatMode, String queueMode, String shuffleMode, String autoPlay) {
  String crossfadeMode = 'on'
  loadFavoriteFull(favoriteId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

void loadFavoriteFull(String favoriteId, String repeatMode, String queueMode, String shuffleMode, String autoPlay, String crossfadeMode) {
  String action = queueMode?.toUpperCase() ?: 'REPLACE'
  Boolean playOnCompletion = autoPlay == 'true'
  Boolean repeat = repeatMode == 'unchanged' ? null : repeatMode == 'repeat all'
  Boolean repeatOne = repeatMode == 'unchanged' ? null : repeatMode == 'repeat one'
  Boolean shuffle = shuffleMode == 'unchanged' ? null : shuffleMode == 'on'
  Boolean crossfade = crossfadeMode == 'on'
  if(getIsGroupCoordinator() == true) {
    cancelPendingAmazonMusicAutoPlay()
    playerLoadFavorite(favoriteId, action, repeat, repeatOne, shuffle, crossfade, playOnCompletion)
  } else if(isGroupedAndNotCoordinator() == true) {
    requestParentCoordinatorCommand('loadFavoriteFull', [favoriteId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode])
  }
}

/** Register the player with a parent app topology operation. */
void registerGroupTopologyOperation(String operationId, String requestId = null) {
  if(!operationId) { return }
  runtimeState.groupTopologyOperationId = operationId
  runtimeState.groupTopologyOperationRequestId = requestId ?: operationId
}

void clearGroupTopologyOperation(String operationId = null) {
  String currentOperationId = runtimeState.groupTopologyOperationId as String
  if(!currentOperationId || (operationId && currentOperationId != operationId)) { return }
  runtimeState.remove('groupTopologyOperationId')
  runtimeState.remove('groupTopologyOperationRequestId')
}

void emitGroupTopologyOperationEvent(String eventName, Map data = [:]) {
  String operationId = runtimeState.groupTopologyOperationId as String
  if(!operationId || !eventName || parent == null) { return }
  Map payload = stampParentPayload([
    operationId: operationId,
    requestId: data?.requestId?.toString() ?: runtimeState.groupTopologyOperationRequestId as String,
    event: eventName,
    playerId: getId(),
    observedAt: now(),
    data: data ?: [:]
  ])
  try { timedParentCall('playerGroupTopologyOperationUpdate') { parent.playerGroupTopologyOperationUpdate(payload) } }
  catch(Exception e) { logWarn("Group topology update failed: ${e.message}") }
}

// Playlist Methods
@CompileStatic
void loadPlaylist(String playlistId = null) {
  if(StringUtils.isBlank(playlistId)) {
    String randomPlaylistId = selectRandomAvailableId(getPlaylistIds())
    if(randomPlaylistId == null) {
      queueRandomMediaLoad('playlist')
      getPlaylists()
      return
    }
    playlistId = randomPlaylistId
  }
  String queueMode = "REPLACE"
  String autoPlay = 'true'
  String repeatMode = 'repeat all'
  String shuffleMode = 'false'
  String crossfadeMode = 'on'
  loadPlaylistFull(playlistId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadPlaylistFull(String playlistId) {
  String queueMode = "REPLACE"
  String autoPlay = 'true'
  String repeatMode = 'repeat all'
  String shuffleMode = 'false'
  String crossfadeMode = 'on'
  loadPlaylistFull(playlistId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadPlaylistFull(String playlistId, String repeatMode) {
  String queueMode = "REPLACE"
  String autoPlay = 'true'
  String shuffleMode = 'false'
  String crossfadeMode = 'on'
  loadPlaylistFull(playlistId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadPlaylistFull(String playlistId, String repeatMode, String queueMode) {
  String autoPlay = 'true'
  String shuffleMode = 'false'
  String crossfadeMode = 'on'
  loadPlaylistFull(playlistId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadPlaylistFull(String playlistId, String repeatMode, String queueMode, String shuffleMode) {
  String autoPlay = 'true'
  String crossfadeMode = 'on'
  loadPlaylistFull(playlistId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

@CompileStatic
void loadPlaylistFull(String playlistId, String repeatMode, String queueMode, String shuffleMode, String autoPlay) {
  String crossfadeMode = 'on'
  loadPlaylistFull(playlistId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode)
}

void loadPlaylistFull(String playlistId, String repeatMode, String queueMode, String shuffleMode, String autoPlay, String crossfadeMode) {
  if(StringUtils.isBlank(playlistId)) {
    reportPlaylistLoadError(playlistId, 'ERROR_MISSING_PARAMETERS', 'A Sonos playlist ID is required.')
    return
  }
  String action = normalizePlaylistQueueAction(queueMode)
  if(action == null) {
    reportPlaylistLoadError(playlistId, 'ERROR_INVALID_PARAMETER', "Unsupported playlist queue mode '${queueMode}'.")
    return
  }
  Boolean playOnCompletion = autoPlay == 'true'
  Boolean repeat = repeatMode == 'unchanged' ? null : repeatMode == 'repeat all'
  Boolean repeatOne = repeatMode == 'unchanged' ? null : repeatMode == 'repeat one'
  Boolean shuffle = shuffleMode == 'unchanged' ? null : shuffleMode == 'on'
  Boolean crossfade = crossfadeMode == 'on'
  if(getIsGroupCoordinator() == true) {
    cancelPendingAmazonMusicAutoPlay()
    playerLoadPlaylist(playlistId, action, repeat, repeatOne, shuffle, crossfade, playOnCompletion)
  } else if(isGroupedAndNotCoordinator() == true) {
    requestParentCoordinatorCommand('loadPlaylistFull', [playlistId, repeatMode, queueMode, shuffleMode, autoPlay, crossfadeMode])
  }
}

@CompileStatic
String normalizePlaylistQueueAction(String queueMode) {
  if(StringUtils.isBlank(queueMode)) { return null }
  String action = queueMode.trim().toUpperCase()
  return PLAYLIST_QUEUE_ACTIONS.contains(action) ? action : null
}

// =============================================================================
// End Device Methods
// =============================================================================



void reportPlaylistLoadError(String playlistId, String errorCode, String reason) {
  String safePlaylistId = playlistId ?: '(unknown)'
  String safeErrorCode = errorCode ?: 'UNKNOWN'
  String safeReason = reason ?: 'Sonos rejected the playlist load request.'
  String message = "Playlist '${safePlaylistId}' failed to load: ${safeErrorCode}"
  logError("${message}. ${safeReason}")
  recordLastError(message, safeReason)
}

void recordLastError(String message, String reason = null) {
  state.lastError = message
  state.lastErrorReason = reason
  state.lastErrorObservedAt = now()
}



// =============================================================================
// Child device methods
// =============================================================================
String getChildCommandFromDNI(DeviceWrapper dev) {
  if(dev.getDeviceNetworkId() == getCrossfadeControlChildDNI()) {return 'Crossfade'}
  if(dev.getDeviceNetworkId() == getShuffleControlChildDNI()) {return 'Shuffle'}
  if(dev.getDeviceNetworkId() == getRepeatOneControlChildDNI()) {return 'RepeatOne'}
  if(dev.getDeviceNetworkId() == getRepeatAllControlChildDNI()) {return 'RepeatAll'}
  if(dev.getDeviceNetworkId() == getMuteControlChildDNI()) {return 'Mute'}
  if(dev.getDeviceNetworkId() == getBatteryStatusChildDNI()) {return 'BatteryStatus'}
  if(dev.getDeviceNetworkId() == getFavoritesChildDNI()) {return 'Favorites'}
  if(dev.getDeviceNetworkId() == getPlaylistChildDNI()) {return 'Playlist'}
  if(dev.getDeviceNetworkId() == getRightChannelChildDNI()) {return 'RightChannel'}
  if(dev.getDeviceNetworkId() == getNightModeChildDNI()) {return 'NightMode'}
  if(dev.getDeviceNetworkId() == getSpeechEnhancementChildDNI()) {return 'SpeechEnhancement'}
}

@CompileStatic
void componentRefresh(DeviceWrapper child) {
  String command = getChildDeviceDataValue(child, 'command')
  if(command == null) {command = getChildCommandFromDNI(child) }
  logDebug("Child: ${child} command: ${command}")
  switch(command) {
    case 'Crossfade':
      sendChildEvent(getCrossfadeControlChild(), 'switch', getDeviceCurrentStateValue('currentCrossfadeMode'))
    break
    case 'Shuffle':
      sendChildEvent(getShuffleControlChild(), 'switch', getDeviceCurrentStateValue('currentShuffleMode'))
    break
    case 'RepeatOne':
      sendChildEvent(getRepeatOneControlChild(), 'switch', getDeviceCurrentStateValue('currentRepeatOneMode'))
    break
    case 'RepeatAll':
      sendChildEvent(getRepeatAllControlChild(), 'switch', getDeviceCurrentStateValue('currentRepeatAllMode'))
    break
    case 'Mute':
      String muteValue = getDeviceCurrentStateValue('mute') == 'muted' ? 'on' : 'off'
      sendChildEvent(getMuteControlChild(), 'switch', muteValue)
    break
    case 'NightMode':
      sendChildEvent(getNightModeChild(), 'switch', getDeviceCurrentStateValue('nightMode'))
    break
    case 'SpeechEnhancement':
      sendChildEvent(getSpeechEnhancementChild(), 'switch', getDeviceCurrentStateValue('speechEnhancement'))
    break
  }
}

/**
 * Mirror the app-published mute, night-mode, speech-enhancement and play-mode values onto their component
 * switches. The app calls this right after it publishes those attributes to this player, so the switches follow
 * the same ordered values. It only writes child events and never calls back into the parent.
 */
void syncControlChildren(Map values) {
  if(values == null) { return }
  if(values.currentCrossfadeMode != null) { sendChildEvent(getCrossfadeControlChild(), 'switch', values.currentCrossfadeMode) }
  if(values.currentShuffleMode != null) { sendChildEvent(getShuffleControlChild(), 'switch', values.currentShuffleMode) }
  if(values.currentRepeatOneMode != null) { sendChildEvent(getRepeatOneControlChild(), 'switch', values.currentRepeatOneMode) }
  if(values.currentRepeatAllMode != null) { sendChildEvent(getRepeatAllControlChild(), 'switch', values.currentRepeatAllMode) }
  if(values.mute != null) { sendChildEvent(getMuteControlChild(), 'switch', values.mute == 'muted' ? 'on' : 'off') }
  if(values.nightMode != null) { sendChildEvent(getNightModeChild(), 'switch', values.nightMode) }
  if(values.speechEnhancement != null) { sendChildEvent(getSpeechEnhancementChild(), 'switch', values.speechEnhancement) }
}

@CompileStatic
void componentOn(DeviceWrapper child) {
  // Logged before the .toString() so a missing 'command' data value is visible even if the next line throws.
  logTrace("componentOn child=${child}, dni=${child.getDeviceNetworkId()}, commandData=${child.getDataValue('command')}")
  String command = child.getDataValue('command').toString()
  if(command == null) {command = getChildCommandFromDNI(child) }
  logDebug("Child: ${child} command: ${command}")
  switch(command) {
    case 'Crossfade':
      enableCrossfade()
    break
    case 'Shuffle':
      shuffleOn()
    break
    case 'RepeatOne':
      repeatOne()
    break
    case 'RepeatAll':
      repeatAll()
    break
    case 'Mute':
      mute()
    break
    case 'NightMode':
      setNightMode(true)
    break
    case 'SpeechEnhancement':
      setDialogMode(true)
    break
  }
}

@CompileStatic
void componentOff(DeviceWrapper child) {
  String command = child.getDataValue('command')
  if(command == null) {command = getChildCommandFromDNI(child) }
  logTrace("componentOff child=${child}, dni=${child.getDeviceNetworkId()}, commandData=${child.getDataValue('command')}, resolved=${command}")
  switch(command) {
    case 'Crossfade':
      disableCrossfade()
    break
    case 'Shuffle':
      shuffleOff()
    break
    case 'RepeatOne':
      repeatNone()
    break
    case 'RepeatAll':
      repeatNone()
    break
    case 'Mute':
      unmute()
    break
    case 'NightMode':
      setNightMode(false)
    break
    case 'SpeechEnhancement':
      setDialogMode(false)
    break
  }
}

void setNextArtistAlbumTrack(String nextArtistName, String nextAlbumName, String nextTrackName) {
  if(getDisableArtistAlbumTrackEvents()) {return}
  device.sendEvent(name: 'nextArtistName', value: nextArtistName ?: 'Not Available')
  device.sendEvent(name: 'nextAlbumName', value: nextAlbumName ?: 'Not Available')
  device.sendEvent(name: 'nextTrackName', value: nextTrackName ?: 'Not Available')
}

/**
 * Apply battery fields reported in the household topology (BattPct, BattChg, BattTmp) to the Battery Status
 * child. Only fields present are written, and a speaker that is not charging reads as on battery.
 */
void updateBatteryStatus(Map raw) {
  if(raw == null || !getCreateBatteryStatusChildDevice()) { return }
  ChildDeviceWrapper child = getBatteryStatusChild()
  if(child == null) { return }
  Map attributes = [:]
  String pct = raw.BattPct?.toString()
  if(pct?.isInteger()) { attributes.battery = [value: pct.toInteger(), unit: '%'] }
  String charge = raw.BattChg?.toString()
  if(charge) { attributes.powerSource = [value: charge == 'NOT_CHARGING' ? 'battery' : 'mains'] }
  String temp = raw.BattTmp?.toString()
  if(temp?.isNumber()) {
    BigDecimal celsius = new BigDecimal(temp)
    String scale = getTemperatureScale()
    attributes.temperature = [value: scale == 'F' ? celsiusToFahrenheit(celsius) : celsius, unit: scale]
  }
  if(!attributes.isEmpty()) { child.applyStateBatch(JsonOutput.toJson(attributes)) }
}
// =============================================================================
// End Child device methods
// =============================================================================


// =============================================================================
// Child Device Helpers
// =============================================================================

String getCrossfadeControlChildDNI() { return "${device.getDeviceNetworkId()}-CrossfadeControl" }
String getShuffleControlChildDNI() { return "${device.getDeviceNetworkId()}-ShuffleControl" }
String getRepeatOneControlChildDNI() { return "${device.getDeviceNetworkId()}-RepeatOneControl" }
String getRepeatAllControlChildDNI() { return "${device.getDeviceNetworkId()}-RepeatAllControl" }
String getMuteControlChildDNI() { return "${device.getDeviceNetworkId()}-MuteControl" }
String getBatteryStatusChildDNI() { return "${device.getDeviceNetworkId()}-BatteryStatus" }
String getFavoritesChildDNI() { return "${device.getDeviceNetworkId()}-Favorites" }
String getPlaylistChildDNI() { return "${device.getDeviceNetworkId()}-Playlist" }
String getQueueChildDNI() { return "${device.getDeviceNetworkId()}-Queue" }
String getSleepTimerChildDNI() { return "${device.getDeviceNetworkId()}-SleepTimer" }
String getRightChannelChildDNI() { return "${device.getDeviceNetworkId()}-RightChannel" }
String getNightModeChildDNI() { return "${device.getDeviceNetworkId()}-NightMode" }
String getSpeechEnhancementChildDNI() { return "${device.getDeviceNetworkId()}-SpeechEnhancement" }
ChildDeviceWrapper getCrossfadeControlChild() { return getChildDevice(getCrossfadeControlChildDNI()) }
ChildDeviceWrapper getShuffleControlChild() { return getChildDevice(getShuffleControlChildDNI()) }
ChildDeviceWrapper getRepeatOneControlChild() { return getChildDevice(getRepeatOneControlChildDNI()) }
ChildDeviceWrapper getRepeatAllControlChild() { return getChildDevice(getRepeatAllControlChildDNI()) }
ChildDeviceWrapper getMuteControlChild() { return getChildDevice(getMuteControlChildDNI()) }
ChildDeviceWrapper getBatteryStatusChild() { return getChildDevice(getBatteryStatusChildDNI()) }
ChildDeviceWrapper getFavoritesChild() { return getChildDevice(getFavoritesChildDNI()) }
ChildDeviceWrapper getPlaylistChild() { return getChildDevice(getPlaylistChildDNI()) }
ChildDeviceWrapper getQueueChild() { return getChildDevice(getQueueChildDNI()) }
ChildDeviceWrapper getSleepTimerChild() { return getChildDevice(getSleepTimerChildDNI()) }
ChildDeviceWrapper getRightChannelChild() { return getChildDevice(getRightChannelChildDNI()) }
ChildDeviceWrapper getNightModeChild() { return getChildDevice(getNightModeChildDNI()) }
ChildDeviceWrapper getSpeechEnhancementChild() { return getChildDevice(getSpeechEnhancementChildDNI()) }
// =============================================================================
// End Child Device Helpers
// =============================================================================

// =============================================================================
// Create Child Devices
// =============================================================================
void createRemoveCrossfadeChildDevice(Boolean create) {
  String dni = getCrossfadeControlChildDNI()
  ChildDeviceWrapper child = getCrossfadeControlChild()
  if(!child && create) {
    try {
      logDebug("Creating CrossfadeControl device")
      child = addChildDevice('hubitat', 'Generic Component Switch', dni,
        [ name: 'Sonos Crossfade Control',
          label: "Sonos Crossfade Control - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
      child.updateDataValue('command', 'Crossfade')
      // The driver forwards only changes, so a new switch starts from the speaker's current value.
      sendChildEvent(child, 'switch', getDeviceCurrentStateValue('currentCrossfadeMode'))
    } catch (UnknownDeviceTypeException e) {
      logException('createRemoveCrossfadeChildDevice', e)
    }
  } else if(!create && child){ deleteChildDevice(dni) }
}

void createRemoveShuffleChildDevice(Boolean create) {
  String dni = getShuffleControlChildDNI()
  ChildDeviceWrapper child = getShuffleControlChild()
  if(!child && create) {
    try {
      logDebug("Creating Shuffle Control device")
      child = addChildDevice('hubitat', 'Generic Component Switch', dni,
        [ name: 'Sonos Shuffle Control',
          label: "Sonos Shuffle Control - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
      child.updateDataValue('command', 'Shuffle')
      // The driver forwards only changes, so a new switch starts from the speaker's current value.
      sendChildEvent(child, 'switch', getDeviceCurrentStateValue('currentShuffleMode'))
    } catch (UnknownDeviceTypeException e) {
      logException('createRemoveShuffleChildDevice', e)
    }
  } else if(!create && child){ deleteChildDevice(dni) }
}

void createRemoveRepeatOneChildDevice(Boolean create) {
  String dni = getRepeatOneControlChildDNI()
  ChildDeviceWrapper child = getRepeatOneControlChild()
  if(!child && create) {
    try {
      logDebug("Creating RepeatOne Control device")
      child = addChildDevice('hubitat', 'Generic Component Switch', dni,
        [ name: 'Sonos RepeatOne Control',
          label: "Sonos RepeatOne Control - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
      child.updateDataValue('command', 'RepeatOne')
      // The driver forwards only changes, so a new switch starts from the speaker's current value.
      sendChildEvent(child, 'switch', getDeviceCurrentStateValue('currentRepeatOneMode'))
      logDebug("ChildDNI = ${child.getDeviceNetworkId()}")
    } catch (UnknownDeviceTypeException e) {
      logException('createRemoveRepeatOneChildDevice', e)
    }
  } else if(!create && child){ deleteChildDevice(dni) }
}

void createRemoveRepeatAllChildDevice(Boolean create) {
  String dni = getRepeatAllControlChildDNI()
  ChildDeviceWrapper child = getRepeatAllControlChild()
  if(!child && create) {
    try {
      logDebug("Creating RepeatAll Control device")
      child = addChildDevice('hubitat', 'Generic Component Switch', dni,
        [ name: 'Sonos RepeatAll Control',
          label: "Sonos RepeatAll Control - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
      child.updateDataValue('command', 'RepeatAll')
      // The driver forwards only changes, so a new switch starts from the speaker's current value.
      sendChildEvent(child, 'switch', getDeviceCurrentStateValue('currentRepeatAllMode'))
    } catch (UnknownDeviceTypeException e) {
      logException('createRemoveRepeatAllChildDevice', e)
    }
  } else if(!create && child){ deleteChildDevice(dni) }
}

void createRemoveMuteChildDevice(Boolean create) {
  String dni = getMuteControlChildDNI()
  ChildDeviceWrapper child = getMuteControlChild()
  if(!child && create) {
    try {
      logDebug("Creating Mute Control device")
      child = addChildDevice('hubitat', 'Generic Component Switch', dni,
        [ name: 'Sonos Mute Control',
          label: "Sonos Mute Control - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
      child.updateDataValue('command', 'Mute')
    } catch (UnknownDeviceTypeException e) {
      logException('createRemoveMuteChildDevice', e)
    } catch (Exception e) {
      logException('createRemoveMuteChildDevice', e)
    }
  } else if(!create && child){ deleteChildDevice(dni) }
}

void createRemoveBatteryStatusChildDevice(Boolean create) {
  String dni = getBatteryStatusChildDNI()
  ChildDeviceWrapper child = getBatteryStatusChild()
  Boolean hasBattery = hasBatteryCapability()
  if(!hasBattery) {
    if(child) { deleteChildDevice(dni) }
    if(create) {
      logWarn('Not creating child battery device. No battery capability was detected.')
      device.updateSetting('createBatteryStatusChildDevice', false)
    }
    return
  }
  if(!child && create && hasBattery) {
    try {
      logDebug("Creating Battery Status device")
      child = addChildDevice('dwinks', 'Sonos Advanced Battery Status', dni,
        [ name: 'Sonos Battery Status',
          label: "Sonos Battery Status - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
    } catch (UnknownDeviceTypeException e) {
      logException('createRemoveBatteryStatusChildDevice', e)
    }
  }
  else if(!create && child){ deleteChildDevice(dni) }
}

Boolean hasBatteryCapability() {
  return device?.getDataValue(HAS_BATTERY_DEVICE_KEY)?.toString()?.trim()?.toLowerCase(Locale.ROOT) == 'true'
}

void createRemoveFavoritesChildDevice(Boolean create) {
  String dni = getFavoritesChildDNI()
  ChildDeviceWrapper child = getFavoritesChild()
  if(!child && create) {
    try {
      logDebug("Creating Favorites device")
      child = addChildDevice('dwinks', 'Sonos Advanced Favorites', dni,
        [ name: 'Sonos Favorites',
          label: "Sonos Favorites - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
    } catch (UnknownDeviceTypeException e) {
      logException('createRemoveFavoritesChildDevice', e)
    }
  } else if(!create && child){ deleteChildDevice(dni) }
}

void createRemovePlaylistChildDevice(Boolean create) {
  String dni = getPlaylistChildDNI()
  ChildDeviceWrapper child = getPlaylistChild()
  if(!child && create) {
    try {
      logDebug("Creating Playlist device")
      child = addChildDevice('dwinks', 'Sonos Advanced Playlist', dni,
        [ name: 'Sonos Playlist',
          label: "Sonos Playlist - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
    } catch (UnknownDeviceTypeException e) {
      logException('createRemovePlaylistChildDevice', e)
    }
  } else if(!create && child){ deleteChildDevice(dni) }
}

void createRemoveQueueChildDevice(Boolean create) {
  String dni = getQueueChildDNI()
  ChildDeviceWrapper child = getQueueChild()
  if(!child && create) {
    try {
      logDebug("Creating Queue device")
      child = addChildDevice('dwinks', 'Sonos Advanced Queue', dni,
        [name: 'Sonos Queue', label: "Sonos Queue - ${(device.getDataValue('name') ?: device.displayName)}"])
    } catch (UnknownDeviceTypeException e) {
      logException("createRemoveQueueChildDevice: ${e.message}")
    } catch (Exception e) {
      logException("createRemoveQueueChildDevice: ${e.message}")
    }
  } else if(!create && child) {
    deleteChildDevice(dni)
  }
}

void createRemoveSleepTimerChildDevice(Boolean create) {
  String dni = getSleepTimerChildDNI()
  ChildDeviceWrapper child = getSleepTimerChild()
  if(!child && create) {
    try {
      child = addChildDevice('dwinks', 'Sonos Advanced Sleep Timer', dni,
        [name: 'Sonos Sleep Timer', label: "Sonos Sleep Timer - ${device.getDataValue('name') ?: device.displayName}"])
      child.updateDataValue('playerDni', device.getDeviceNetworkId())
      child.applyStateBatch(JsonOutput.toJson([
        remainingDuration: '00:00:00',
        sleepTimerState: 'unknown'
      ]))
    } catch(Exception e) {
      logException("createRemoveSleepTimerChildDevice: ${e.message}")
    }
  } else if(!create) {
    unschedule('getSleepTimer')
    if(child) { deleteChildDevice(dni) }
  }
}

void setSleepTimer(String duration) {
  if(!requireSleepTimerCoordinator()) { return }
  if(!(duration ==~ /\d{2,}:\d{2}:\d{2}/)) {
    logWarn("setSleepTimer: invalid duration '${duration}'; expected hh:mm:ss")
    return
  }
  List<String> parts = duration.split(':') as List<String>
  if(parts[1].toInteger() > 59 || parts[2].toInteger() > 59) {
    logWarn("setSleepTimer: invalid duration '${duration}'; minutes and seconds must be 00-59")
    return
  }
  String host = getLocalUpnpHost()
  Map params = getSoapActionParams(host, AVTransport, 'ConfigureSleepTimer',
    [NewSleepTimerDuration: duration])
  postSonosSoapAsync('sleepTimerSetCallback', params,
    [sleepTimerChildDni: getSleepTimerChildDNI()])
}

void cancelSleepTimer() {
  if(!requireSleepTimerCoordinator()) { return }
  String host = getLocalUpnpHost()
  Map params = getSoapActionParams(host, AVTransport, 'ConfigureSleepTimer',
    [NewSleepTimerDuration: ''])
  postSonosSoapAsync('sleepTimerSetCallback', params,
    [sleepTimerChildDni: getSleepTimerChildDNI()])
}

void getSleepTimer() {
  if(!requireSleepTimerCoordinator()) { return }
  String host = getLocalUpnpHost()
  Map params = getSoapActionParams(host, AVTransport, 'GetRemainingSleepTimerDuration')
  asynchttpPost('sleepTimerGetCallback', params,
    [sleepTimerChildDni: getSleepTimerChildDNI()])
}

Boolean requireSleepTimerCoordinator() {
  if(getIsGroupCoordinator()) { return true }
  unschedule('getSleepTimer')
  ChildDeviceWrapper child = getSleepTimerChild()
  if(child) { child.applyStateBatch(JsonOutput.toJson([sleepTimerState: 'unknown'])) }
  logWarn('Sleep timer actions are available only on the current Sonos group coordinator')
  return false
}

void sleepTimerSetCallback(AsyncResponse response, Map data = null) {
  if(response?.status != 200 || response.hasError()) {
    logWarn("Sleep timer command failed: ${response?.getErrorMessage() ?: response?.status}")
    return
  }
  getSleepTimer()
}

void sleepTimerGetCallback(AsyncResponse response, Map data = null) {
  if(response?.status != 200 || response.hasError()) {
    ChildDeviceWrapper child = getSleepTimerChild()
    if(child) { child.applyStateBatch(JsonOutput.toJson([sleepTimerState: 'unknown'])) }
    logWarn("Sleep timer query failed: ${response?.getErrorMessage() ?: response?.status}")
    return
  }
  try {
    String body = response.getData()?.toString() ?: ''
    GPathResult xml = new XmlSlurper().parseText(body)
    String remaining = findSleepTimerXmlText(xml, 'RemainingSleepTimerDuration')
    String generation = findSleepTimerXmlText(xml, 'CurrentSleepTimerGeneration')
    ChildDeviceWrapper child = getSleepTimerChild()
    if(child) {
      Boolean active = remaining && remaining != '00:00:00'
      child.applyStateBatch(JsonOutput.toJson([
        remainingDuration: remaining ?: '00:00:00',
        sleepTimerState: active ? 'active' : 'inactive',
        generation: generation
      ]))
      if(active && getCreateSleepTimerChildDevice()) {
        runIn(60, 'getSleepTimer', [overwrite: true])
      } else {
        unschedule('getSleepTimer')
      }
    }
  } catch(Exception e) {
    ChildDeviceWrapper child = getSleepTimerChild()
    if(child) { child.applyStateBatch(JsonOutput.toJson([sleepTimerState: 'unknown'])) }
    logWarn("Could not parse sleep timer response: ${e.message}")
  }
}

GPathResult findXmlDescendantByLocalName(GPathResult node, String localName) {
  if(node == null || !localName) { return null }
  for(Object child : node.children()) {
    if(child instanceof GPathResult) {
      GPathResult current = (GPathResult)child
      if(xmlLocalName(current) == localName) { return current }
      GPathResult hit = findXmlDescendantByLocalName(current, localName)
      if(hit != null) { return hit }
    }
  }
  return null
}

String findSleepTimerXmlText(GPathResult node, String elementName) {
  if(node == null || !elementName) { return null }
  return findXmlDescendantByLocalName(node, elementName)?.text()
}

void createRemoveRightChannelChildDevice(Boolean create) {
  String dni = getRightChannelChildDNI()
  ChildDeviceWrapper child = getRightChannelChild()
  if(!create) {
    if(child != null) { deleteChildDevice(dni) }
    return
  }

  // Older discovery stored RF even when this player was itself the RF member.
  // Resolve that value to the companion before creating or repairing the child.
  setRightChannelRincon(getRightChannelRincon())
  String companionId = getRightChannelRincon()
  String companionIp = getRightChannelDeviceIp()
  if(!companionId || companionId == getId() || !companionIp) {
    logWarn('Cannot configure stereo companion child until its ID and IP are discovered.')
    return
  }

  try {
    Boolean created = child == null
    if(created) {
      logDebug('Creating Right Channel device')
      child = addChildDevice('dwinks', 'Sonos Advanced Secondaries', dni,
        [name: 'Sonos Secondaries', label: "Sonos Right Channel - ${getDeviceDataValue('name')}"])
    }
    Boolean changed = child.getDataValue('deviceIp') != companionIp ||
      child.getDataValue('id') != companionId
    child.updateDataValue('deviceIp', companionIp)
    child.updateDataValue('id', companionId)
    if(created || changed) { child.initialize() }
  } catch (UnknownDeviceTypeException e) {
    logException('createRemoveRightChannelChildDevice', e)
  }
}

void createRemoveNightModeChildDevice(Boolean create) {
  String dni = getNightModeChildDNI()
  ChildDeviceWrapper child = getNightModeChild()
  if(!child && create) {
    try {
      logDebug("Creating NightMode device")
      child = addChildDevice('hubitat', 'Generic Component Switch', dni,
        [ name: 'Sonos NightMode Control',
          label: "Sonos NightMode - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
      child.updateDataValue('command', 'NightMode')
    } catch (UnknownDeviceTypeException e) {
      logException('createRemoveNightModeChildDevice', e)
    }
  }
  else if(!create && child){ deleteChildDevice(dni) }
}

void createRemoveSpeechEnhancementChildDevice(Boolean create) {
  String dni = getSpeechEnhancementChildDNI()
  ChildDeviceWrapper child = getSpeechEnhancementChild()
  if(!child && create) {
    try {
      logDebug("Creating SpeechEnhancement device")
      child = addChildDevice('hubitat', 'Generic Component Switch', dni,
        [ name: 'Sonos SpeechEnhancement Control',
          label: "Sonos SpeechEnhancement - ${(device.getDataValue('name') ?: device.displayName)}"]
      )
      child.updateDataValue('command', 'SpeechEnhancement')
    } catch (UnknownDeviceTypeException e) {
      logException('createRemoveSpeechEnhancementChildDevice', e)
    }
  }
  else if(!create && child){ deleteChildDevice(dni) }
}
// =============================================================================
// Create Child Devices
// =============================================================================



// =============================================================================
// Parse
// =============================================================================
Long getHubitatCurrentTime() { return now() }

/** A timed-out Player save may finish after HPM rolled back the app. Never cache a
 * successful match across notifications: an app save does not reload this driver.
 * Reports dropped while versions disagree are not queued. One slow recheck covers a speaker that
 * sends nothing more, and the caller that ends the pause schedules one fresh set of reports. */
Boolean controllerAcceptsReports(Boolean checkNow = false) {
  ConcurrentHashMap<String, Object> runtime = getRuntimeState()
  Long pausedUntil = (Long)runtime.get('controllerRecheckAt')
  if(!checkNow && pausedUntil != null && now() < pausedUntil) { return false }
  String version = null
  try { version = parent?.getCurrentVersion()?.toString() }
  catch(Exception ignored) { /* An unavailable Controller cannot safely consume reports. */ }
  if(version == SAC_RELEASE) {
    if(pausedUntil != null && runtime.remove('controllerRecheckAt', pausedUntil)) {
      logInfo("Controller and Player ${SAC_RELEASE} match; resuming playback and volume reports")
      unschedule('recheckControllerVersion')
      // Speakers resume at about the same time after a Controller save, so spread their requests.
      runIn(1 + getDeviceResubJitterSeconds() % 10, 'resubscribeReportServices', [overwrite: true])
    }
    return true
  }
  Long deadline = now() + CONTROLLER_RECHECK_MS
  if(pausedUntil == null) {
    if(runtime.putIfAbsent('controllerRecheckAt', deadline) == null) {
      // The Controller's answer is not in the warning: 0.21.0 reports 0.7.10.
      logWarn("Pausing playback and volume reports until the Controller matches Player ${SAC_RELEASE}. They resume on their own when an update finishes. If it has ended, check the installed versions.")
      logDebug("Controller reported version ${version ?: 'unavailable'}")
      runIn(60, 'recheckControllerVersion', [overwrite: true, data: [delaySeconds: 60]])
    }
  } else {
    runtime.replace('controllerRecheckAt', pausedUntil, deadline)
  }
  return false
}

/** End a pause without waiting for the speaker to report again. The wait doubles up to 15 minutes. */
void recheckControllerVersion(Map data = null) {
  // Nothing to do after a reload, which starts with fresh subscriptions, or once a report ended the pause.
  if(!getRuntimeState().containsKey('controllerRecheckAt')) { return }
  controllerAcceptsReports(true)
  if(!getRuntimeState().containsKey('controllerRecheckAt')) { return }
  Integer delaySeconds = Math.min(900, ((data?.delaySeconds ?: 60) as Integer) * 2)
  runIn(delaySeconds, 'recheckControllerVersion', [overwrite: true, data: [delaySeconds: delaySeconds]])
}

/**
 * Get the values a pause dropped. Later notifications carry only what changed, but a new subscription starts with
 * a full report. Player setup would also do this, but it clears queued commands and volume fades.
 */
void resubscribeReportServices(Map data = null) {
  // Setup that has not finished subscribes these services itself.
  if(runtimeState[WS_SHUTDOWN_KEY] == true || !playerSetUpThisLoad()) { return }
  List<String> sidKeys = (data?.sidKeys ?: ['renderingControl', 'groupRenderingControl', 'avTransport']) as List<String>
  List<String> waiting = []
  for(String sidKey : sidKeys) {
    if(getSid(sidKey) == null) {
      // The pending retry sends a new SUBSCRIBE, and its report will be accepted.
      if(getUpnpRetryPending().get(sidKey) == Boolean.TRUE) { continue }
      // This SUBSCRIBE may have had its report dropped already, and another would be merged into it.
      if(hasUpnpWorkForSidKey(sidKey)) { waiting.add(sidKey); continue }
    }
    if(sidKey == 'avTransport') {
      // A Controller save empties its AVT cache, so send the full set even where nothing changed.
      synchronized(runtimeState) { clearAvtSentValues(new ArrayList<String>(avtSentValues().keySet())) }
    }
    releaseHeldSidsForFreshSubscribe([sidKey])
    subscribeToUpnpSidKey(sidKey)
  }
  if(!waiting.isEmpty()) { runIn(10, 'resubscribeReportServices', [overwrite: true, data: [sidKeys: waiting]]) }
}

@CompileStatic
void parse(String raw) {
  if(raw == null || raw == '') {return}
  if(raw.startsWith('UPNP_RESPONSE|')) {
    logDiagnostic("UPnP response parse entered; payloadLength=${raw.length()}")
    timedExecution('handleUpnpRawResponse') { handleUpnpRawResponse(raw) }
    return
  }
  if(!raw.startsWith('mac:')) {
    logDiagnostic("WebSocket parse entered; dni=${device?.getDeviceNetworkId() ?: 'unknown'}, payloadLength=${raw.length()}")
    try {
      setLastWebsocketEvent()
      logDiagnostic('WebSocket last-event timestamp updated')
    } catch(Exception e) {
      logException('WebSocket last-event timestamp update failed', e)
    }
    try {
      logDiagnostic('WebSocket message dispatch beginning')
      processWebsocketMessage(raw)
      logDiagnostic('WebSocket message dispatch completed')
    } catch(Exception e) {
      logException('WebSocket message processing failed after JSON dispatch', e)
      logWarn("WebSocket payload processing failed; payloadLength=${raw.length()}")
    }
    return
  }
  try {
    logDiagnostic("UPnP NOTIFY parse entered; dni=${device?.getDeviceNetworkId() ?: 'unknown'}, payloadLength=${raw.length()}")
    LinkedHashMap message = getMapForRaw(raw)
    LinkedHashMap messageHeaders = (LinkedHashMap)message?.headers
    String xmlBody = (String)message?.body
    if(messageHeaders == null || messageHeaders.size() < 1) {
      logDebug('Ignoring UPnP NOTIFY without parsed headers')
      return
    }
    if(xmlBody == null || xmlBody == '') {
      logDebug('Ignoring UPnP NOTIFY with an empty body')
      return
    }
    String serviceType = messageHeaders["X-SONOS-SERVICETYPE"]?.toString()
    logDiagnostic("UPnP NOTIFY parsed; serviceType=${serviceType ?: 'header-unset'}, bodyLength=${xmlBody.length()}, headerNames=${messageHeaders.keySet().join(',')}")
    if(serviceType == 'ZoneGroupTopology' || serviceType == 'AVTransport' || serviceType == 'ContentDirectory') {
      logDiagnostic("UPnP NOTIFY header values; serviceType=${serviceType}, headerValues=${renderHeaderValues(messageHeaders)}")
    }
    if(serviceType == null || !NOTIFY_SERVICE_LABELS.containsKey(serviceType)) {
      logPayloadAtTrace('UPnP NOTIFY message had an unrecognized service type; payload omitted',
          "Could not determine service type for message: ${message}")
      return
    }
    if(!acceptNotifySubscription(serviceType, messageHeaders)) { return }
    // Stamp once the notification is accepted (known service, headers and body present) but before the device-data
    // mirror and any XML parsing, so a stalled older notification can never receive a higher sequence than a newer
    // one, and ignored notifications do not burn sequence numbers.
    Map notifyStamp = stampParentPayload([:])
    if(serviceType in ['AVTransport', 'RenderingControl', 'GroupRenderingControl'] && !controllerAcceptsReports()) {
      markNotifyInbound(serviceType)
      return
    }
    mirrorSubscriptionToDeviceData(NOTIFY_SERVICE_SID_KEYS[serviceType])
    handleNotifyService(serviceType, xmlBody, notifyStamp)
  } catch (Exception e) { logException('UPnP NOTIFY parse failed', e) }
}

/** Subscription key per UPnP service type, used to match a NOTIFY to the subscription that produced it. */
@Field static final Map<String, String> NOTIFY_SERVICE_SID_KEYS = [
  ZoneGroupTopology: 'zgt', AVTransport: 'avTransport', RenderingControl: 'renderingControl', GroupRenderingControl: 'groupRenderingControl',
  HTControl: 'htControl', ContentDirectory: 'contentDirectory', AlarmClock: 'alarmClock'
].asImmutable()

/** Display label per UPnP service type handled by {@link #handleNotifyService}. */
@Field static final Map<String, String> NOTIFY_SERVICE_LABELS = [
  ZoneGroupTopology: 'ZGT', AVTransport: 'AVT', RenderingControl: 'RC', GroupRenderingControl: 'GRC',
  HTControl: 'HTControl', AlarmClock: 'AlarmClock', ContentDirectory: 'ContentDirectory'
].asImmutable()

/**
 * Common NOTIFY handler wrapper: inbound-event bookkeeping, plausibility check, trace log, dispatch, and one
 * consistent failure log that keeps the stack trace.
 */
@CompileStatic
void handleNotifyService(String serviceType, String xmlBody, Map stamp) {
  String label = NOTIFY_SERVICE_LABELS[serviceType] ?: serviceType
  try {
    markNotifyInbound(serviceType)
    reportStartupNotify(serviceType, stamp)
    if(!isPlausibleXmlPayload(xmlBody)) { logDebug("Ignoring blank or non-XML ${label} event payload"); return }
    logUpnpXmlAtTrace(serviceType, device.getDeviceNetworkId()?.toString() ?: 'unknown', xmlBody)
    dispatchNotifyService(serviceType, xmlBody, stamp)
  } catch(Exception e) { logException("UPnP ${label} NOTIFY processing failed", e) }
}

/** Send one diagnostic count to the parent, only inside this player's startup measurement window. */
void reportStartupNotify(String serviceType, Map stamp) {
  if(!startupNotifyReportWindowOpen()) { return }
  String dni = device?.getDeviceNetworkId()?.toString()
  if(!dni || !serviceType || parent == null) { return }
  try { parent.playerNotifyObserved(dni, serviceType, stamp?.epoch, stamp?.sequence) }
  catch(Exception e) { logDebug("Could not report ${serviceType} NOTIFY to the startup sequencer: ${e.message}") }
}

@CompileStatic
void markNotifyInbound(String serviceType) {
  switch(serviceType) {
    case 'RenderingControl': setLastInboundMrRcEvent(); break
    case 'GroupRenderingControl': setLastInboundMrGrcEvent(); break
    case 'HTControl': setLastInboundHtControlEvent(); break
    default: break
  }
}

/** Route a plausible NOTIFY body to its service handler. Every handler that forwards to the parent gets the stamp. */
@CompileStatic
void dispatchNotifyService(String serviceType, String xmlBody, Map stamp) {
  switch(serviceType) {
    case 'ZoneGroupTopology':
      Map<String, Object> payload = zgtParse(xmlBody)
      if(payload != null) { sendZgtToParent(payload, stamp) }
      break
    case 'AVTransport':
      handleAvtNotification(xmlBody, stamp)
      break
    case 'RenderingControl':
      processRenderingControlPayload(xmlBody, stamp)
      break
    case 'GroupRenderingControl':
      handleGrcNotification(xmlBody, stamp)
      break
    case 'HTControl':
      handleHtControlPayload(xmlBody)
      break
    case 'AlarmClock':
      Map<String, String> alarmClockValues = parseAlarmClockPayload(xmlBody)
      if(alarmClockValues.isEmpty()) { logDebug('Ignoring AlarmClock event without documented fields'); break }
      sendUpnpEventsToParent([service: 'AlarmClock', sourceDni: device.getDeviceNetworkId()?.toString(),
          values: alarmClockValues], stamp)
      break
    case 'ContentDirectory':
      handleContentDirectoryPayload(xmlBody)
      break
    default:
      break
  }
}

/**
 * Parse an AlarmClock NOTIFY property set into the documented fields only. Matches by XML local name so
 * namespace prefixes do not matter, tolerates partial notifications, and returns an empty map for malformed XML.
 */
Map<String, String> parseAlarmClockPayload(String xmlBody) {
  Map<String, String> values = new LinkedHashMap<String, String>()
  if(!isPlausibleXmlPayload(xmlBody)) { return values }
  GPathResult root
  try { root = new XmlSlurper().parseText(xmlBody) }
  catch(Exception e) {
    logDebug("Ignoring malformed AlarmClock XML: ${e.message}")
    return values
  }
  for(Object property : root.children()) {
    if(!(property instanceof GPathResult)) { continue }
    for(Object value : ((GPathResult)property).children()) {
      if(!(value instanceof GPathResult)) { continue }
      GPathResult node = (GPathResult)value
      String name = xmlLocalName(node)
      if(name != null && ALARM_CLOCK_EVENT_FIELDS.contains(name)) {
        values.put(name, node.text()?.toString()?.trim() ?: '')
      }
    }
  }
  return values
}

/** Parse a complete ZGT snapshot into coordinator followers and group names. */
Map<String, Object> zgtParse(String xmlBody) {
  if(!isPlausibleXmlPayload(xmlBody)) { return null }
  Map snapshot = parseZgtFullSnapshot(xmlBody, getId())
  if(!(snapshot?.groups instanceof List)) { return null }
  return zgtPayloadFromGroups((List<Map>)snapshot.groups)
}

Map<String, Object> zgtPayloadFromGroups(List<Map> groups) {
  if(!(groups instanceof List)) { return null }
  cacheZgtMemberHosts(groups)
  Map<String, List<String>> followersByCoordinator = [:]
  Map<String, String> groupNamesById = [:]
  // Sonos keeps a group's ID when its coordinator changes, so the ID need not start with the coordinator's RINCON.
  Map<String, String> groupIdsByCoordinator = [:]
  List<Map> endpoints = []
  Map<String, Map<String, String>> batteryByRincon = [:]
  for(Map group : groups) {
    String coordinator = group?.coordinatorId?.toString()
    String groupId = group?.groupId?.toString()
    if(!coordinator || !groupId) { continue }
    List<String> followers = []
    if(group.members instanceof List) {
      for(Map member : (List<Map>)group.members) {
        String rincon = member?.playerId?.toString()
        if(rincon && member.location) { endpoints << [id: rincon, location: member.location.toString()] }
        if(rincon && member.moreInfo) {
          Map<String, String> battery = parseBatteryMoreInfo(member.moreInfo.toString())
          if(battery.containsKey('BattPct')) { batteryByRincon[rincon] = battery }
        }
        for(Map satellite : member.secondaries) {
          if(satellite.playerId && satellite.location) { endpoints << [id: satellite.playerId, location: satellite.location] }
        }
        Boolean invisible = member?.invisible == true || member?.invisible?.toString() == '1'
        if(rincon && rincon != coordinator && !invisible) { followers.add(rincon) }
      }
    }
    followersByCoordinator[coordinator] = followers.unique()
    groupIdsByCoordinator[coordinator] = groupId
    String groupName = group?.groupName?.toString() ?: group?.coordinatorName?.toString() ?: coordinator
    groupNamesById[groupId] = groupName
  }
  return [followersByCoordinator: followersByCoordinator, groupNamesById: groupNamesById,
    groupIdsByCoordinator: groupIdsByCoordinator, endpoints: endpoints, batteryByRincon: batteryByRincon]
}

/** Send the parsed ZGT snapshot straight to the parent app. */
void sendZgtToParent(Map<String, Object> payload, Map observedStamp = null) {
  if(payload == null || parent == null) { return }
  Map<String, Object> stamped = new LinkedHashMap<String, Object>(payload)
  stamped.put('sourceDni', device.getDeviceNetworkId()?.toString())
  if(observedStamp != null) {
    stamped.put('epoch', observedStamp.epoch)
    stamped.put('sequence', observedStamp.sequence)
  } else {
    stampParentPayload(stamped)
  }
  try {
    timedParentCall('setZgtPayload') { parent.setZgtPayload(stamped) }
  } catch(Exception e) {
    logWarn("Could not send ZGT data to parent: ${e.message}")
  }
}

/** Send parsed AlarmClock/AlarmRunning data straight to the parent app. */
void sendUpnpEventsToParent(Map payload, Map observedStamp = null) {
  if(payload == null || parent == null) { return }
  Map stamped = new LinkedHashMap(payload)
  if(observedStamp != null) {
    stamped.put('epoch', observedStamp.epoch)
    stamped.put('sequence', observedStamp.sequence)
  } else {
    stampParentPayload(stamped)
  }
  try {
    timedParentCall('putPlayerUpnpEvents') { parent.putPlayerUpnpEvents(stamped) }
  } catch(Exception e) {
    logWarn("Could not send parsed UPnP ${payload.service ?: 'unknown'} data to parent: ${e.message}")
  }
}

/**
 * The values last sent to the parent per AVT attribute: name -> [value, sequence]. The parent's cache merges deltas by
 * name, so only a changed attribute needs sending. Entries carry the sequence they were sent under, so a slower older
 * notification cannot overwrite a newer value and make a later change look unchanged. Cleared on initialize and when
 * the player becomes a follower, so the first snapshot after either is the full set.
 */
@Field static final String AVT_SENT_RUNTIME_KEY = 'avtSentValues'

Map<String, Map> avtSentValues() {
  synchronized(runtimeState) {
    Object existing = runtimeState[AVT_SENT_RUNTIME_KEY]
    if(existing instanceof Map) { return (Map<String, Map>)existing }
    Map<String, Map> created = new LinkedHashMap<String, Map>()
    runtimeState[AVT_SENT_RUNTIME_KEY] = created
    return created
  }
}

/**
 * Keep only events whose value differs from what was last sent, and record them under this stamp. floorSequence is the
 * notification the events came from (default: the stamp itself); events from a notification at or below the follower
 * floor are dropped, so values derived from coordinator-era state never follow a follower transition.
 */
List<Map> claimChangedAvtEvents(List<Map> outgoing, Long sequence, Long floorSequence = null) {
  List<Map> changed = []
  synchronized(runtimeState) {
    if((floorSequence ?: sequence) <= ((runtimeState.avtFloor ?: -1L) as Long)) { return changed }
    Map<String, Map> sent = avtSentValues()
    for(Map event : outgoing) {
      String name = event?.name?.toString()
      if(!name || !event.containsKey('value')) { continue }
      Map last = sent[name]
      if(last != null && (last.sequence as Long) > sequence) { continue }
      if(last != null && last.value == event.value && last.republish != true) {
        // Even an unchanged value is a newer observation. Advance its sequence
        // so an older, delayed notification cannot publish a conflicting value.
        if((last.sequence as Long) < sequence) { sent[name] = [value: event.value, sequence: sequence] }
        continue
      }
      changed << event
      sent[name] = [value: event.value, sequence: sequence]
    }
  }
  return changed
}

/** Retry on a natural observation without losing the ordering watermark. */
void clearAvtSentValues(List<String> names) {
  if(names == null || names.isEmpty()) { return }
  synchronized(runtimeState) {
    Object existing = runtimeState[AVT_SENT_RUNTIME_KEY]
    if(existing instanceof Map) {
      Map<String, Map> sent = (Map<String, Map>)existing
      for(String name : names) {
        if(sent[name] != null) { sent[name].republish = true }
      }
    }
  }
}

/**
 * Send AVT events to the parent in one call. derivedEvents (values derived from the merged snapshot) carry their own
 * sequence, derivedStamp, taken under the lock that merged the snapshot; the app gates each event by its own sequence,
 * so one notification makes one parent call and one scheduled job.
 */
void sendAvtToParent(List<Map> events, Map matchKeys, Boolean rematch = false, Map observedStamp = null,
    List<Map> derivedEvents = null, Map derivedStamp = null) {
  if(parent == null) { return }
  Map stamp = observedStamp ?: stampParentPayload([:])
  Long seq = (stamp.sequence as Long) ?: 0L
  List<Map> outgoing = events != null ? new ArrayList<Map>(events) : []
  Map newKeys = matchKeys != null ? new LinkedHashMap(matchKeys) : [:]
  Map<String, String> allMatchKeys = null
  Long requiredMatchSeq = 0L
  Boolean staleMatchOrder = false
  if(!newKeys.isEmpty()) {
    Map<String, String> merged = [:]
    Long readAt = 0L
    Long wroteAt = 0L
    synchronized(runtimeState) {
      newKeys = orderedAvtFields('match', newKeys, seq)
      merged = runtimeState.avtMatchKeys instanceof Map
          ? new LinkedHashMap<String, String>((Map<String, String>)runtimeState.avtMatchKeys) : [:]
      readAt = now()
      merged.putAll(newKeys as Map<String, String>)
      runtimeState.avtMatchKeys = merged
      wroteAt = now()
      allMatchKeys = new LinkedHashMap<String, String>(merged)
      if(!newKeys.isEmpty()) {
        Long priorMatchSeq = (runtimeState.latestMatchSeq ?: -1L) as Long
        staleMatchOrder = priorMatchSeq > seq
        if(staleMatchOrder) { requiredMatchSeq = priorMatchSeq + 1L }
        runtimeState.latestMatchSeq = Math.max(priorMatchSeq, seq)
      }
    }
    logDiagnostic("avtMatchKeys merged under runtime lock added=${newKeys.keySet()}, stored=${merged.keySet()}, readAt=${readAt}, wroteAt=${wroteAt}")
  } else if(rematch) {
    synchronized(runtimeState) {
      if(runtimeState.avtMatchKeys instanceof Map) {
        allMatchKeys = new LinkedHashMap<String, String>((Map<String, String>)runtimeState.avtMatchKeys)
      }
    }
  }
  List<Map> deferredMatchEvents = null
  if((!newKeys.isEmpty() || rematch) && allMatchKeys != null) {
    // A rematch follows a finished catalog browse, so it never starts another one.
    if(!rematch) { ensureFavoritesAndPlaylistsLoaded() }
    List<Map> matchEvents = buildFavoriteMatchEvents(allMatchKeys)
    if(staleMatchOrder) {
      deferredMatchEvents = matchEvents
    } else {
      outgoing.addAll(matchEvents)
    }
  }
  if(!outgoing.isEmpty() || derivedEvents) {
    // Sonos repeats unchanged state in every NOTIFY; resending it only makes the app publish events that change nothing.
    outgoing = outgoing.isEmpty() ? outgoing : claimChangedAvtEvents(outgoing, seq)
    if(derivedEvents && derivedStamp != null) {
      Long derivedSeq = (derivedStamp.sequence as Long) ?: 0L
      for(Map event : claimChangedAvtEvents(derivedEvents, derivedSeq, seq)) {
        Map tagged = new LinkedHashMap(event)
        tagged.sequence = derivedSeq
        outgoing << tagged
      }
    }
    if(!outgoing.isEmpty()) {
      postAvtToParent(outgoing, stamp)
    } else {
      logDebug('AVT notification changed nothing; nothing sent to the parent')
    }
  }
  if(deferredMatchEvents != null && !deferredMatchEvents.isEmpty()) {
    // Disjoint match keys merged across an older out-of-order notification describe the combined state now,
    // so stamp the resulting match events after the newest prior match to pass driver and parent sequence gates.
    Map matchStamp = stampParentPayload([:], requiredMatchSeq)
    List<Map> changedMatches = claimChangedAvtEvents(deferredMatchEvents, (matchStamp.sequence as Long) ?: 0L)
    if(!changedMatches.isEmpty()) {
      postAvtToParent(changedMatches, matchStamp)
    }
  }
}

void postAvtToParent(List<Map> outgoing, Map stamp) {
  try {
    timedParentCall('putAvtEvents') { parent.putAvtEvents(device.getDeviceNetworkId(), outgoing, stamp.epoch, stamp.sequence) }
  } catch(Exception e) {
    // The parent may not have the claimed values, so the next notification sends the full set.
    List<String> names = []
    for(Map event : outgoing) { names.add(event.name.toString()) }
    clearAvtSentValues(names)
    logWarn("Could not send AVT events to parent: ${e.message}")
  }
}

/**
 * The parent has no cached AVT for this coordinator (its memory was cleared) and unchanged values are no longer
 * resent, so it asks for the last full set. Sent under a new stamp; the values equal what this player last parsed.
 */
void resendAvtSnapshot() {
  if(parent == null || !controllerAcceptsReports()) { return }
  List<Map> snapshot = []
  synchronized(runtimeState) {
    for(Map.Entry<String, Map> entry : avtSentValues().entrySet()) {
      snapshot << [name: entry.key, value: entry.value.value]
    }
  }
  if(snapshot.isEmpty()) { return }
  postAvtToParent(snapshot, stampParentPayload([:]))
}

void requestCoordinatorEventsFromParent(String coordinatorRincon) {
  if(parent == null || !coordinatorRincon) { return }
  try {
    timedParentCall('requestCoordinatorEvents') { parent.requestCoordinatorEvents(coordinatorRincon, device.getDeviceNetworkId()) }
  } catch(Exception e) {
    logWarn("Could not request coordinator AVT events from parent: ${e.message}")
  }
}

// Refresh the transient host cache (see field comment); parse is otherwise store-free.
void cacheZgtMemberHosts(List<Map> groups) {
  if(!(groups instanceof List)) { return }
  for(Map g : groups) {
    if(g?.members instanceof List) {
      for(Map mm : (List<Map>)g.members) {
        String pid = mm?.playerId?.toString()
        String location = mm?.location?.toString()
        if(pid && location) {
          Integer schemeEnd = location.indexOf('://')
          Integer hostStart = schemeEnd >= 0 ? schemeEnd + 3 : 0
          Integer hostEnd = location.indexOf('/', hostStart)
          String host = hostEnd >= 0 ? location.substring(hostStart, hostEnd) : location.substring(hostStart)
          if(host) { zgtMemberHostByPlayerId.put(pid, host) }
        }
      }
    }
  }
}

Map<String, List<String>> parseChannelMap(String raw) {
  Map<String, List<String>> out = [:]
  if(!raw) { return out }
  for(String pair : raw.split(';')) {
    if(!pair.contains(':')) { continue }
    List<String> ab = pair.split(':', 2)
    String rid = ab[0].trim()
    if(!rid) { continue }
    List<String> channels = []
    for(String part : ab[1].split(',')) {
      String channel = part.trim()
      if(channel) { channels.add(channel) }
    }
    out[rid] = channels
  }
  return out
}

@CompileStatic
Map parseZgtFullSnapshot(String xmlString, String reporterId = null) {
  if(!isPlausibleXmlPayload(xmlString)) { return null }
  try {
    XmlSlurper parser = new XmlSlurper()
    GPathResult propertyset = parser.parseText(xmlString)
    String stateXml = ((GPathResult)propertyset['property']['ZoneGroupState']).text()
    if(!isPlausibleXmlPayload(stateXml)) { return null }
    GPathResult stateXmlParsed = parser.parseText(stateXml)
    GPathResult wrapped = (GPathResult)stateXmlParsed['ZoneGroups']
    GPathResult zoneGroups = wrapped.size() > 0 ? wrapped : stateXmlParsed
    String outerName = ((GPathResult)propertyset['property']['ZoneGroupName']).text().toString()
    List<Map> groups = []
    for(GPathResult group : (GPathResult)zoneGroups.children()) {
      String coordId = group['@Coordinator'].toString()
      String gid = group['@ID'].toString() ?: coordId
      List<Map> members = []
      List<Map> secondariesFlat = []
      for(GPathResult member : (GPathResult)group.children()) {
        String memberId = member['@UUID'].toString()
        String memberName = member['@ZoneName'].toString()
        String invisible = member['@Invisible'].toString()
        List<Map> secs = []
        for(GPathResult sat : (GPathResult)member.children()) {
          if(sat.name().toString() != 'Satellite') { continue }
          secs << [ playerId: sat['@UUID'].toString(), zoneName: sat['@ZoneName'].toString(),
            invisible: sat['@Invisible'].toString() == '1',
            location: sat['@Location'].toString(), configuration: sat['@Configuration'].toString(),
            swGen: sat['@SWGen'].toString(), channelMap: parseChannelMap(sat['@ChannelMapSet'].toString()),
            channelMapSet: sat['@ChannelMapSet'].toString(), htSatChannelMapSet: sat['@HTSatChanMapSet'].toString() ]
          secondariesFlat.addAll(secs)
        }
        members << [ playerId: memberId, zoneName: memberName, invisible: invisible == '1',
          location: member['@Location'].toString(), configuration: member['@Configuration'].toString(),
          swGen: member['@SWGen'].toString(), bootSeq: member['@BootSeq'].toString(),
          channelMap: parseChannelMap(member['@ChannelMapSet'].toString()),
          channelMapSet: member['@ChannelMapSet'].toString(),
          htSatChannelMapSet: member['@HTSatChanMapSet'].toString(),
          moreInfo: member['@MoreInfo'].toString(), secondaries: secs ]
      }
      String coordinatorName = members.find { Map it -> it.playerId == coordId }?.zoneName
      // The notification-level ZoneGroupName is the reporting player's own group name. It names only the group
      // that contains the reporter; every other group is named by its own attribute or its coordinator.
      Boolean reporterGroup = reporterId && members.any { Map it -> it.playerId == reporterId }
      String gname = group['@ZoneGroupName'].toString() ?: (outerName && reporterGroup ? outerName : coordinatorName)
      if(!gname) { gname = coordinatorName }
      groups << [ groupId: gid, coordinatorId: coordId, coordinatorName: coordinatorName, groupName: gname, members: members ]
    }
    List<Map> vanished = []
    try {
      GPathResult vanEl = (GPathResult)stateXmlParsed['VanishedDevices']
      if(vanEl.size() > 0) {
        for(Object childObject : vanEl.children()) {
          GPathResult child = (GPathResult)childObject
          Map vanishedDevice = new LinkedHashMap()
          vanishedDevice.put('uuid', child['@UUID'].toString())
          vanishedDevice.put('zoneName', child['@ZoneName'].toString())
          vanishedDevice.put('lastKnownIp', child['@LastKnownIP'].toString())
          vanishedDevice.put('mac', child['@Mac'].toString())
          vanishedDevice.put('modelInfo', child['@ModelInfo'].toString())
          vanishedDevice.put('reason', child['@Reason'].toString())
          vanishedDevice.put('lastSeenUtc', child['@LastSeenUTC'].toString())
          vanished.add(vanishedDevice)
        }
      }
    } catch(Exception ignored) { vanished.clear() }
    return [observedAt: hubNowInstant().toEpochMilli(), groups: groups, vanishedDevices: vanished]
  } catch(Exception e) {
    logDebug("Could not inspect ZGT topology: ${e.message}")
    return null
  }
}

// =============================================================================
// AVT parsing
// parseAvt turns one AVTransport NOTIFY body into sendEvent-ready maps. A player
// that is following a coordinator receives a tiny AVT whose transport URI is
// x-rincon:<coordinator RINCON>; that carries nothing worth relaying, so it is
// reported as a follower pointer instead.
// =============================================================================
@Field private static final String AVT_FOLLOWER_URI_PREFIX = 'x-rincon:RINCON_'

/** Returns [kind: 'coordinator'|'follower', events, matchKeys, transport, coordinatorRincon], or null for an unusable payload. */
Map<String, Object> parseAvt(String xmlBody) {
  Map<String, String> attrs = extractAvtInstanceAttributes(xmlBody)
  if(attrs == null) { return null }
  String coordinatorRincon = findFollowedCoordinatorRincon(attrs)
  Map<String, String> alarmRunning = buildAlarmRunningValues(attrs)
  if(coordinatorRincon) {
    return [kind: 'follower', events: [], matchKeys: [:], transport: [:], coordinatorRincon: coordinatorRincon,
      alarmRunning: alarmRunning]
  }
  Map<String, Map<String, Object>> metadata = [
    CurrentTrackMetaData: parseAvtMetaData(attrs['CurrentTrackMetaData']),
    NextTrackMetaData: parseAvtMetaData(attrs['NextTrackMetaData']),
    EnqueuedTransportURIMetaData: parseAvtMetaData(attrs['EnqueuedTransportURIMetaData']),
    AVTransportURIMetaData: parseAvtMetaData(attrs['AVTransportURIMetaData'])
  ]
  List<Map> events = absolutizeAvtArtUrls(buildAvtEvents(attrs, metadata))
  return [kind: 'coordinator', events: events, matchKeys: buildAvtMatchKeys(attrs, metadata),
    transport: buildTransportSnapshotDelta(attrs, metadata), coordinatorRincon: null, alarmRunning: alarmRunning]
}

/** Live alarm variables present in this (possibly partial) AVT LastChange; kept apart from AlarmClock list data. */
Map<String, String> buildAlarmRunningValues(Map<String, String> attrs) {
  Map<String, String> values = new LinkedHashMap<String, String>()
  for(String name : ['AlarmRunning', 'AlarmIDRunning', 'AlarmLoggedStartTime']) {
    if(attrs.containsKey(name)) { values.put(name, attrs[name]?.trim() ?: '') }
  }
  return values
}

/** Flatten InstanceID children to local-name -> val (or element text when there is no val attribute). */
Map<String, String> extractAvtInstanceAttributes(String xmlString) {
  if(!isPlausibleXmlPayload(xmlString)) { return null }
  try {
    XmlSlurper parser = new XmlSlurper()
    String lastChange = ((GPathResult)parser.parseText(xmlString)['property']['LastChange']).text().toString()
    if(!isPlausibleXmlPayload(lastChange)) { return null }
    GPathResult instance = (GPathResult)parser.parseText(lastChange)['InstanceID']
    if(instance.size() == 0) { return null }
    Map<String, String> attrs = [:]
    for(Object child : instance.children()) {
      if(!(child instanceof GPathResult)) { continue }
      GPathResult node = (GPathResult)child
      String name = xmlLocalName(node)
      if(!name) { continue }
      attrs[name] = node.getAt('@val').size() > 0 ? xmlAttribute(node, 'val') : node.text().toString().trim()
    }
    return attrs
  } catch(Exception e) {
    logDebug("Could not parse AVT payload: ${e.message}")
    return null
  }
}

String findFollowedCoordinatorRincon(Map<String, String> attrs) {
  String uri = (attrs['AVTransportURI'] ?: attrs['CurrentTrackURI'])?.trim()
  if(!uri || !uri.startsWith(AVT_FOLLOWER_URI_PREFIX)) { return null }
  String rincon = uri.substring('x-rincon:'.length())
  return rincon == getId() ? null : rincon
}

Map<String, Object> parseAvtMetaData(String rawDidl) {
  if(!rawDidl) { return [:] }
  String candidate = rawDidl.trim()
  if(!isPlausibleXmlPayload(candidate)) {
    try { candidate = unEscapeMetaData(rawDidl) } catch(Exception ignored) { return [:] }
  }
  if(!isPlausibleXmlPayload(candidate)) { return [:] }
  try {
    GPathResult meta = new XmlSlurper().parseText(candidate)
    // Sonos DIDL-Lite uses a default namespace for <item> and prefixes fields
    // such as dc:title, dc:creator, and upnp:album. Unqualified GPath lookups
    // miss those elements, so inspect only the direct item children by local
    // name rather than recursively walking the DIDL tree.
    GPathResult item = findDirectXmlChild(meta, 'item')
    if(item == null) { return [:] }
    String audioStreamInfo = findDirectXmlChild(item, 'streamInfo')?.text()?.toString()?.trim()
    String albumArt = findDirectXmlChild(item, 'albumArtURI')?.text()?.toString() ?: ''
    while(albumArt.contains('&amp;')) { albumArt = StringEscapeUtils.unescapeXml(albumArt) }
    String creator = findDirectXmlChild(item, 'creator')?.text()?.toString()
    if(!creator) { creator = findDirectXmlChild(item, 'artist')?.text()?.toString() }
    return [
      id: xmlAttribute(item, 'id'),
      title: findDirectXmlChild(item, 'title')?.text()?.toString(),
      creator: creator,
      album: findDirectXmlChild(item, 'album')?.text()?.toString(),
      albumArtURI: albumArt,
      class: findDirectXmlChild(item, 'class')?.text()?.toString(),
      audioStreamInfo: audioStreamInfo,
      streamContent: findDirectXmlChild(item, 'streamContent')?.text()?.toString()
    ]
  } catch(Exception e) {
    logDebug("Could not parse AVT DIDL: ${e.message}")
    return [:]
  }
}

/** Unescape a transport URI attribute; blank becomes null. */
@CompileStatic
String normalizeAvtUri(String raw) {
  return raw ? StringEscapeUtils.unescapeXml(raw) : null
}

/** Build sendEvent maps only for the variables present in this (possibly partial) LastChange. */
List<Map> buildAvtEvents(Map<String, String> attrs, Map<String, Map<String, Object>> metadataByField) {
  List<Map> events = []
  String status = normalizeTransportStatus(attrs['TransportState'])
  if(status) {
    events << [name: 'status', value: status]
    events << [name: 'transportStatus', value: status]
  }
  Map<String, Object> current = metadataByField['CurrentTrackMetaData'] ?: [:]
  Boolean trackCleared = attrs.containsKey('CurrentTrackURI') && !normalizeAvtUri(attrs['CurrentTrackURI'])
  Boolean metadataPresent = attrs.containsKey('CurrentTrackMetaData')
  Boolean metadataEmpty = metadataPresent && !attrs['CurrentTrackMetaData']
  if(trackCleared || metadataEmpty) {
    for(String name : ['currentTrackName', 'currentArtistName', 'currentAlbumName', 'albumArtURI', 'trackDescription']) {
      events << [name: name, value: 'Not Available']
    }
  } else if(metadataPresent && !current.isEmpty()) {
    String title = current.title?.toString() ?: 'Not Available'
    events << [name: 'currentTrackName', value: title]
    events << [name: 'currentArtistName', value: current.creator?.toString() ?: 'Not Available']
    events << [name: 'currentAlbumName', value: current.album?.toString() ?: 'Not Available']
    events << [name: 'trackDescription', value: current.title && current.creator
        ? "${current.title} by ${current.creator}" : (current.streamContent?.toString() ?: title)]
    events << [name: 'albumArtURI', value: current.albumArtURI?.toString() ?: 'Not Available']
  }
  if(attrs.containsKey('CurrentTrack')) {
    String track = attrs['CurrentTrack']
    events << [name: 'currentTrackNumber', value: track?.isInteger() ? Integer.parseInt(track) : 0]
  } else if(trackCleared) {
    events << [name: 'currentTrackNumber', value: 0]
  }
  if(attrs.containsKey('CurrentTrackDuration')) {
    events << [name: 'currentTrackDuration', value: attrs['CurrentTrackDuration'] ?: '']
  }
  events.addAll(buildPlayModeEvents(attrs['CurrentPlayMode']))
  if(attrs['CurrentCrossfadeMode']?.trim()) {
    events << [name: 'currentCrossfadeMode', value: attrs['CurrentCrossfadeMode'].trim() == '1' ? 'on' : 'off']
  }
  String streamInfo = attrs['streamInfo'] ?: current.audioStreamInfo?.toString()
  if(attrs.containsKey('streamInfo') || streamInfo) {
    events << [name: 'audioInputFormat', value: formatSonosAudioInput(streamInfo)]
  }
  Boolean hasNextMetadata = attrs.containsKey('NextTrackMetaData')
  if(hasNextMetadata || (attrs.containsKey('NextTrackURI') && !normalizeAvtUri(attrs['NextTrackURI']))) {
    Map<String, Object> next = hasNextMetadata && attrs['NextTrackMetaData'] ? (metadataByField['NextTrackMetaData'] ?: [:]) : [:]
    events << [name: 'nextTrackName', value: next.title?.toString() ?: 'Not Available']
    events << [name: 'nextArtistName', value: next.creator?.toString() ?: 'Not Available']
    events << [name: 'nextAlbumName', value: next.album?.toString() ?: 'Not Available']
    events << [name: 'nextTrackAlbumArtURI', value: next.albumArtURI?.toString() ?: 'Not Available']
  }
  return events
}

/** Play-mode reaches the app as its three device attributes. */
@CompileStatic
List<Map> buildPlayModeEvents(String playMode) {
  Map<String, List<String>> modes = [
    NORMAL: ['off', 'off', 'off'], REPEAT_ALL: ['off', 'on', 'off'], REPEAT_ONE: ['on', 'off', 'off'],
    SHUFFLE_NOREPEAT: ['off', 'off', 'on'], SHUFFLE: ['off', 'on', 'on'], SHUFFLE_REPEAT_ONE: ['on', 'off', 'on']
  ]
  List<String> values = playMode ? modes[playMode] : null
  if(values == null) { return [] }
  return [[name: 'currentRepeatOneMode', value: values[0]], [name: 'currentRepeatAllMode', value: values[1]],
    [name: 'currentShuffleMode', value: values[2]]] as List<Map>
}

/** Artwork lives on the coordinator's host, so resolve relative paths here where that host is known. */
List<Map> absolutizeAvtArtUrls(List<Map> events) {
  String ip = getDeviceIpForUrl()
  if(!ip) { return events }
  return events.collect { Map event ->
    String value = event.value?.toString()
    (event.name in ['albumArtURI', 'nextTrackAlbumArtURI'] && value?.startsWith('/'))
        ? [name: event.name, value: "http://${ip}:1400${value}".toString()] : event
  }
}

/** Identifiers used to match the playing content against favorites and playlists; only present keys are returned. */
Map<String, String> buildAvtMatchKeys(Map<String, String> attrs, Map<String, Map<String, Object>> metadataByField) {
  Map<String, String> keys = [:]
  if(attrs.containsKey('CurrentTrackURI')) { keys.currentUri = normalizeFavoriteUri(normalizeAvtUri(attrs['CurrentTrackURI'])) ?: '' }
  if(attrs.containsKey('EnqueuedTransportURI')) { keys.enqueuedUri = normalizeFavoriteUri(normalizeAvtUri(attrs['EnqueuedTransportURI'])) ?: '' }
  if(attrs.containsKey('CurrentTrackMetaData')) {
    keys.currentResourceId = normalizeFavoriteResourceId(metadataByField['CurrentTrackMetaData']?.id?.toString()) ?: ''
  }
  if(attrs.containsKey('EnqueuedTransportURIMetaData')) {
    keys.enqueuedResourceId = normalizeFavoriteResourceId(metadataByField['EnqueuedTransportURIMetaData']?.id?.toString()) ?: ''
  }
  return keys
}

/**
 * Transport fields captured for announcement restore, queue actions and source detection.
 * Only variables present in this (possibly partial) LastChange are returned.
 */
Map<String, Object> buildTransportSnapshotDelta(Map<String, String> attrs, Map<String, Map<String, Object>> metadataByField) {
  Map<String, Object> delta = [:]
  if(attrs.containsKey('AVTransportURI')) { delta.currentUri = normalizeAvtUri(attrs['AVTransportURI']) ?: '' }
  if(attrs.containsKey('EnqueuedTransportURI')) { delta.enqueuedUri = normalizeAvtUri(attrs['EnqueuedTransportURI']) ?: '' }
  if(attrs.containsKey('CurrentTrackURI')) { delta.trackUri = normalizeAvtUri(attrs['CurrentTrackURI']) ?: '' }
  if(attrs.containsKey('AVTransportURIMetaData')) {
    delta.currentUriMetaData = attrs['AVTransportURIMetaData']
    delta.currentUriClass = metadataByField['AVTransportURIMetaData']?.class?.toString() ?: ''
  }
  if(attrs.containsKey('EnqueuedTransportURIMetaData')) {
    delta.enqueuedUriMetaData = attrs['EnqueuedTransportURIMetaData']
  }
  [CurrentTrackMetaData: 'trackMetaData', CurrentTrack: 'track', CurrentTrackDuration: 'trackDuration',
    CurrentPlayMode: 'playMode', TransportState: 'transportState'].each { String source, String target ->
    if(attrs.containsKey(source)) { delta[target] = attrs[source] }
  }
  return delta
}

/** Merge a coordinator's AVT delta into the transient transport snapshot and return the merged copy. */
// Per-DNI runtime monitor held by callers. LastChange is a delta: an older
// report may still be the newest observation of a different field.
private Map orderedAvtFields(String kind, Map delta, Long sequence) {
  if(sequence <= ((runtimeState.avtFloor ?: -1L) as Long)) { return [:] }
  Map marks = runtimeState.avtFieldMarks as Map
  if(marks == null) { marks = [:]; runtimeState.avtFieldMarks = marks }
  return delta.findAll { Object key, Object value ->
    String field = "${kind}:${key}".toString()
    if(marks[field] != null && (marks[field] as Long) >= sequence) { return false }
    marks[field] = sequence
    // Source identity: the sequence at which the URI last changed value. A repeat of the same URI keeps it, so
    // metadata observed between the change and the repeat still belongs to the source.
    if(kind == 'transport' && key in ['currentUri', 'trackUri'] &&
        (!marks.containsKey("${field}:value".toString()) || marks["${field}:value".toString()] != value?.toString())) {
      marks["${field}:value".toString()] = value?.toString()
      marks["${field}:changed".toString()] = sequence
    }
    return true
  }
}

Map<String, Object> recordTransportPlaybackSnapshot(Map<String, Object> delta) {
  Map<String, Object> merged = [:]
  Long readAt = 0L
  Long wroteAt = 0L
  synchronized(runtimeState) {
    merged = runtimeState.lastTransportPlaybackSnapshot instanceof Map
        ? new LinkedHashMap<String, Object>((Map<String, Object>)runtimeState.lastTransportPlaybackSnapshot) : [:]
    if(!delta.isEmpty()) {
      readAt = now()
      List<String> previous = positionIdentity(merged)
      // A new transport URI without its own track/enqueued URI must not keep the old source's identity.
      if(delta.containsKey('currentUri') && delta.currentUri?.toString() != merged.currentUri?.toString()) {
        if(!delta.containsKey('trackUri')) { merged.remove('trackUri') }
        if(!delta.containsKey('enqueuedUri')) {
          merged.remove('enqueuedUri')
          merged.remove('enqueuedUriMetaData')
        }
      }
      merged.putAll(delta)
      if(previous != positionIdentity(merged)) {
        merged.remove('positionMillis')
        merged.remove('positionObservedAt')
        Map status = new LinkedHashMap((Map)(runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY] ?: [:]))
        status.remove('positionMillis')
        status.remove('itemId')
        runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY] = status
        cancelPositionPoll()
        if(getEnableTrackPositionUpdates()) { setTrackPosition(0L, 0L) }
      }
      merged.observedAt = now()
      runtimeState.lastTransportPlaybackSnapshot = merged
      Long version = (runtimeState.transportSnapshotVersion instanceof Number
          ? ((Number)runtimeState.transportSnapshotVersion).longValue() : 0L) + 1L
      runtimeState.transportSnapshotVersion = version
      Map fieldVersions = runtimeState.transportSnapshotFieldVersions instanceof Map
          ? new LinkedHashMap((Map)runtimeState.transportSnapshotFieldVersions) : [:]
      for(Object fieldKey : delta.keySet()) {
        if(fieldKey != null) { fieldVersions[fieldKey.toString()] = version }
      }
      runtimeState.transportSnapshotFieldVersions = fieldVersions
      wroteAt = now()
    }
  }
  if(!delta.isEmpty()) {
    logDiagnostic("lastTransportPlaybackSnapshot merged under runtime lock delta=${delta.keySet()}, stored=${merged.keySet()}, readAt=${readAt}, wroteAt=${wroteAt}")
  }
  return new LinkedHashMap<String, Object>(merged)
}

/** Position belongs to this exact transport, never to an independent status sample. */
Map<String, Object> getLastTransportPlaybackSnapshot() {
  synchronized(runtimeState) {
    return runtimeState.lastTransportPlaybackSnapshot instanceof Map ?
        new LinkedHashMap<String, Object>((Map<String, Object>)runtimeState.lastTransportPlaybackSnapshot) : null
  }
}

/** Parse the GRC fields present in this event; absent values remain absent so partial updates are safe. */
@CompileStatic
Map<String, Object> parseGrcFullSnapshot(String xmlString) {
  if(!isPlausibleXmlPayload(xmlString)) { return null }
  try {
    GPathResult propertyset = new XmlSlurper().parseText(xmlString)
    Map<String, String> values = [:]
    for(Object property : propertyset.children()) {
      if(!(property instanceof GPathResult)) { continue }
      for(Object child : ((GPathResult)property).children()) {
        if(!(child instanceof GPathResult)) { continue }
        GPathResult node = (GPathResult)child
        String name = xmlLocalName(node)
        if(!name) { continue }
        String raw = node.getAt('@val')?.toString()
        if(!raw) { raw = node.text()?.toString() }
        if(raw != null) { values[name] = raw.trim() }
      }
    }

    Map<String, Object> snapshot = [:]
    String volumeText = values['GroupVolume']
    if(volumeText) {
      try {
        Integer volume = Integer.parseInt(volumeText)
        if(volume >= 0 && volume <= 100) { snapshot.groupVolume = volume }
        else { logDebug("Ignoring out-of-range GRC GroupVolume value=${volumeText}") }
      } catch(Exception ignored) { logDebug("Ignoring non-numeric GRC GroupVolume value=${volumeText}") }
    }
    String muteText = values['GroupMute']
    if(muteText == '1') { snapshot.groupMute = 'muted' }
    else if(muteText == '0') { snapshot.groupMute = 'unmuted' }
    else if(muteText) { logDebug("Ignoring unexpected GRC GroupMute value=${muteText}") }

    String changeableText = values['GroupVolumeChangeable']
    if(changeableText == '1') { snapshot.groupVolumeChangeable = true }
    else if(changeableText == '0') { snapshot.groupVolumeChangeable = false }
    else if(changeableText) { logDebug("Ignoring unexpected GRC GroupVolumeChangeable value=${changeableText}") }
    return snapshot.isEmpty() ? null : snapshot
  } catch(Exception e) {
    logDebug("Could not parse GRC snapshot: ${e.message}")
    return null
  }
}

@CompileStatic
List<Map> buildGrcEvents(Map<String, Object> snapshot) {
  List<Map> events = []
  if(snapshot?.groupVolume != null) { events << [name: 'groupVolume', value: snapshot.groupVolume] }
  if(snapshot?.groupMute != null) { events << [name: 'groupMute', value: snapshot.groupMute] }
  return events
}

void handleGrcNotification(String xmlBody, Map observedStamp = null) {
  Map<String, Object> snapshot = parseGrcFullSnapshot(xmlBody)
  if(snapshot == null) { return }
  Map args = [:]
  for(Map event : buildGrcEvents(snapshot)) {
    if(event?.name && event.containsKey('value')) { args[event.name.toString()] = event.value }
  }
  if(!args.isEmpty()) { sendParentAppRequest('groupRendering', args, observedStamp) }
}

@CompileStatic
private static String mapTransportStateToPlaybackState(String stateValue) {
  if(stateValue == 'PLAYING') { return 'PLAYBACK_STATE_PLAYING' }
  if(stateValue == 'PAUSED_PLAYBACK') { return 'PLAYBACK_STATE_PAUSED' }
  if(stateValue in ['STOPPED', 'NO_MEDIA_PRESENT']) { return 'PLAYBACK_STATE_IDLE' }
  if(stateValue == 'TRANSITIONING') { return 'PLAYBACK_STATE_BUFFERING' }
  return null
}

void handleAvtNotification(String xmlBody, Map observedStamp = null) {
  // The sequence is stamped where the notification is first observed. Parsing and favorite matching take
  // different amounts of time per notification, so stamping at publication could give an older
  // notification the higher number.
  Map stamp = observedStamp ?: stampParentPayload([:])
  Map<String, Object> avt = parseAvt(xmlBody)
  if(avt == null) { return }
  Long seq = stamp.sequence as Long
  Boolean enqueuedAnnouncementAvt = false
  Map sourceStamp = null
  List<Map> sourceEvents = null
  synchronized(runtimeState) {
    if(seq <= ((runtimeState.avtFloor ?: -1L) as Long)) { return }
    Long latest = (runtimeState.latestAvt ?: -1L) as Long
    if(avt.kind == 'follower' && seq < latest) { return }
    runtimeState.latestAvt = Math.max(latest, seq)
    if(avt.kind == 'follower') {
      runtimeState.avtFloor = seq
      runtimeState.remove('avtMatchKeys')
      runtimeState.remove('latestMatchSeq')
      runtimeState.remove('avtFieldMarks')
      runtimeState.remove('lastTransportPlaybackSnapshot')
      runtimeState.remove(PLAYBACK_SOURCE_RUNTIME_KEY)
      runtimeState.remove(STATION_BINDING_RUNTIME_KEY)
      runtimeState.remove(TRACK_METADATA_BINDING_RUNTIME_KEY)
      runtimeState.remove(METADATA_PARSE_CACHE_RUNTIME_KEY)
      runtimeState.remove(TRACK_DATA_STABLE_STATE_RUNTIME_KEY)
      runtimeState.remove('transportSnapshotFieldVersions')
      runtimeState.remove('pendingAnnouncementAvtEvents')
      runtimeState.remove(AVT_SENT_RUNTIME_KEY)
      runtimeState.remove(TRANSPORT_STATUS_SNAPSHOT_KEY)
      runtimeState.remove('observedModes')
      runtimeState.remove('modeWrites')
      runtimeState.remove('favoriteLoadRequestId')
      runtimeState.remove('playlistLoadRequestId')
      stashCancelledGroupAnnouncement(runtimeState.pendingAnnouncementRequest instanceof Map
          ? (Map)runtimeState.pendingAnnouncementRequest : null)
      cancelPositionPoll()
    } else {
      Map delta = orderedAvtFields('transport', (Map)avt.transport, seq)
      // As in the snapshot: a new transport URI without its own track or enqueued identifiers must not keep the old
      // source's favorite match, or a preset would stay On (and its Off stop the new source).
      if(delta.containsKey('currentUri') && transportFieldObservedSequence('currentUri:changed') == seq) {
        Map keys = (Map)avt.matchKeys
        for(String key : ['currentUri', 'enqueuedUri', 'currentResourceId', 'enqueuedResourceId']) {
          if(!keys.containsKey(key)) { keys[key] = '' }
        }
      }
      if(!delta.isEmpty()) {
        Map snapshot = recordTransportPlaybackSnapshot(delta)
        String observedTrackDuration = delta.trackDuration?.toString()
        if(delta.keySet().any { Object key -> key in TRACK_DATA_SNAPSHOT_FIELDS }) {
          List<Map> derived = buildSnapshotDerivedEvents(snapshot)
          if(delta.keySet().any { Object key -> key in ['currentUri', 'trackUri', 'currentUriClass'] }) {
            String classified = observeUpnpPlaybackSource(snapshot)
            if(classified != null) {
              runtimeState[PLAYBACK_SOURCE_RUNTIME_KEY] = classified
              derived << [name: PLAYBACK_SOURCE_AVT_EVENT, value: classified]
            }
          }
          if(!derived.isEmpty()) {
            // Derived from the merged snapshot, so stamped here, under the lock that merged it: the app orders these
            // values by merge order even when an older notification completed the snapshot after a newer one.
            sourceStamp = stampParentPayload([:])
            sourceEvents = derived
          }
        }
        if(delta.playMode) { observePlayMode(delta.playMode.toString()) }
        String playbackState = mapTransportStateToPlaybackState(delta.transportState?.toString())
        if(playbackState) {
          observeTransportPlaybackStatus([playbackState: playbackState, sequence: seq])
        }
        if(playbackState || delta.keySet().any { Object key -> key in ['currentUri', 'trackUri', 'track'] }) {
          scheduleTrackPositionQuery()
        }
        Map marks = runtimeState.avtFieldMarks instanceof Map ? (Map)runtimeState.avtFieldMarks : [:]
        Long stateSeq = marks['transport:transportState'] instanceof Number ? ((Number)marks['transport:transportState']).longValue() : -1L
        Long curUriSeq = marks['transport:currentUri'] instanceof Number ? ((Number)marks['transport:currentUri']).longValue() : -1L
        Long trkUriSeq = marks['transport:trackUri'] instanceof Number ? ((Number)marks['transport:trackUri']).longValue() : -1L
        Long durationSeq = marks['transport:trackDuration'] instanceof Number ? ((Number)marks['transport:trackDuration']).longValue() : -1L
        String groupOwnerId = runtimeState.groupAnnouncementStream instanceof Map
            ? ((Map)runtimeState.groupAnnouncementStream).correlationId?.toString() : null
        String directOwnerId = runtimeState.directStreamTtsRestore instanceof Map
            ? ((Map)runtimeState.directStreamTtsRestore).correlationId?.toString() : null
        Map observedAvtEvent = [
          seq: seq,
          snapshot: new LinkedHashMap(snapshot),
          playbackState: playbackState,
          trackDuration: observedTrackDuration,
          stateSeq: stateSeq,
          uriSeq: Math.max(curUriSeq, trkUriSeq),
          durationSeq: durationSeq,
          groupOwnerId: groupOwnerId,
          directOwnerId: directOwnerId
        ]
        if(groupOwnerId != null || directOwnerId != null) {
          List<Map> pendingEvents = runtimeState.pendingAnnouncementAvtEvents instanceof List
              ? new ArrayList<Map>((List<Map>)runtimeState.pendingAnnouncementAvtEvents) : []
          pendingEvents.add(observedAvtEvent)
          if(pendingEvents.size() > 32) {
            pendingEvents = new ArrayList<Map>(pendingEvents.subList(pendingEvents.size() - 32, pendingEvents.size()))
          }
          runtimeState.pendingAnnouncementAvtEvents = pendingEvents
          enqueuedAnnouncementAvt = true
        }
      }
    }
  }
  if(avt.kind != 'follower' && enqueuedAnnouncementAvt) {
    observeAnnouncementStreamAvt()
  }
  Map<String, String> alarmRunning = avt.alarmRunning instanceof Map ? (Map<String, String>)avt.alarmRunning : [:]
  if(!alarmRunning.isEmpty()) {
    // The app maps this to the matching alarm switch.
    sendUpnpEventsToParent([service: 'AlarmRunning', sourceDni: device.getDeviceNetworkId()?.toString(),
        values: new LinkedHashMap<String, String>(alarmRunning)], stamp)
  }
  if(avt.kind == 'follower') {
    // A follower's own transport describes its stream from the coordinator, not playable content.
    requestCoordinatorEventsFromParent(avt.coordinatorRincon.toString())
    return
  }
  // Only values that changed reach the app (claimChangedAvtEvents). The app publishes the source attributes to the
  // coordinator, its followers and group devices, formats trackData per destination from trackDataFields, and keeps
  // playbackSourceUri in its AVT memory without publishing it.
  sendAvtToParent((List<Map>)avt.events, (Map)avt.matchKeys, false, stamp, sourceEvents, sourceStamp)
}

/**
 * The public source attributes and the internal trackData fields, derived from the merged transport snapshot. Each is
 * emitted only once its inputs have been observed in this code load, so a partial snapshot after a code save never
 * overwrites a value with a guess. Call under the runtimeState lock that merged the snapshot.
 */
List<Map> buildSnapshotDerivedEvents(Map snapshot) {
  List<Map> events = []
  String localUpnpUrl = getLocalUpnpUrl()
  String audioSource = deriveAudioSource(snapshot, localUpnpUrl)
  if(audioSource != null) { events << [name: 'audioSource', value: audioSource] }
  String transportUri = deriveTransportUri(snapshot)
  if(transportUri != null) { events << [name: 'transportURI', value: transportUri] }
  String station = resolveCurrentStationName(snapshot)
  if(station != null) { events << [name: 'currentStationName', value: station] }
  // trackData describes a source, so it waits for the transport URI as well as the track metadata: after a code save a
  // metadata-only notification (a radio title update) must not publish a source of 'None'.
  if(snapshot?.containsKey('trackMetaData') && snapshot.containsKey('currentUri')) {
    Map trackSnapshot = snapshot
    String transportState = snapshot.transportState?.toString()
    if(transportState == 'TRANSITIONING') {
      trackSnapshot = new LinkedHashMap(snapshot)
      Object stable = runtimeState[TRACK_DATA_STABLE_STATE_RUNTIME_KEY]
      if(stable != null) { trackSnapshot.transportState = stable } else { trackSnapshot.remove('transportState') }
    } else if(transportState) {
      runtimeState[TRACK_DATA_STABLE_STATE_RUNTIME_KEY] = transportState
    }
    Map<String, Object> fields = buildTrackDataFields(trackSnapshot, resolveCurrentTrackMetadata(snapshot), localUpnpUrl,
        station == 'Not Available' ? null : station)
    events << [name: TRACK_DATA_FIELDS_AVT_EVENT, value: fields]
  }
  return events
}

/** Parse DIDL for a snapshot field, reusing the last parse while the raw text is unchanged. Call under the lock. */
Map<String, Object> parseSnapshotMetaData(String field, String raw) {
  if(!raw) { return [:] }
  Map cache = runtimeState[METADATA_PARSE_CACHE_RUNTIME_KEY] instanceof Map
      ? (Map)runtimeState[METADATA_PARSE_CACHE_RUNTIME_KEY] : new LinkedHashMap()
  Map entry = cache[field] instanceof Map ? (Map)cache[field] : null
  if(entry != null && entry.raw == raw) { return (Map<String, Object>)entry.parsed }
  Map<String, Object> parsed = parseAvtMetaData(raw)
  Map updated = new LinkedHashMap(cache)
  updated[field] = [raw: raw, parsed: parsed]
  runtimeState[METADATA_PARSE_CACHE_RUNTIME_KEY] = updated
  return parsed
}

/**
 * The current track's parsed metadata, or empty when the snapshot's track metadata belongs to an earlier track or
 * source. Metadata reported with or after the track and transport URIs is current; older metadata stays current only
 * while the track identity (track URI, else transport URI) is unchanged. Call under the runtimeState lock.
 */
Map<String, Object> resolveCurrentTrackMetadata(Map snapshot) {
  String identity = snapshot.trackUri?.toString() ?: snapshot.currentUri?.toString() ?: ''
  Long metadataSequence = transportFieldObservedSequence('trackMetaData')
  Boolean fresh = metadataSequence >= transportFieldObservedSequence('trackUri:changed') &&
      metadataSequence >= transportFieldObservedSequence('currentUri:changed')
  Map binding = runtimeState[TRACK_METADATA_BINDING_RUNTIME_KEY] instanceof Map
      ? (Map)runtimeState[TRACK_METADATA_BINDING_RUNTIME_KEY] : null
  if(fresh) {
    runtimeState[TRACK_METADATA_BINDING_RUNTIME_KEY] = [identity: identity]
  } else if(binding?.identity?.toString() != identity) {
    return [:]
  }
  return parseSnapshotMetaData('trackMetaData', snapshot.trackMetaData?.toString())
}

/**
 * The 0.11.7 trackData fields: an empty map when no track metadata is current. metaData and trackMetaData carry the raw
 * DIDL; the app keeps them only for destinations that include metadata.
 */
@CompileStatic
static Map<String, Object> buildTrackDataFields(Map snapshot, Map<String, Object> track, String localUpnpUrl, String station) {
  Map<String, Object> fields = new LinkedHashMap<String, Object>()
  if(snapshot == null || track == null || track.isEmpty()) { return fields }
  String transportUri = snapshot.get('currentUri')?.toString() ?: null
  String art = track.get('albumArtURI')?.toString()
  String transportState = snapshot.get('transportState')?.toString()
  fields.put('audioSource', classifyTrackDataSource(transportUri))
  fields.put('station', station)
  fields.put('name', track.get('title')?.toString() ?: '')
  fields.put('artist', track.get('creator')?.toString() ?: '')
  fields.put('album', track.get('album')?.toString() ?: '')
  fields.put('albumArtUrl', art ? (art.startsWith('/') && localUpnpUrl ? "${localUpnpUrl}${art}".toString() : art) : null)
  fields.put('trackNumber', snapshot.get('track')?.toString() ?: null)
  fields.put('status', transportState ? transportState.toLowerCase(Locale.ROOT).replace('_playback', '') : null)
  fields.put('uri', transportUri)
  fields.put('trackUri', snapshot.get('trackUri')?.toString() ?: null)
  fields.put('transportUri', transportUri)
  fields.put('enqueuedUri', snapshot.get('enqueuedUri')?.toString() ?: null)
  fields.put('metaData', snapshot.get('enqueuedUriMetaData')?.toString())
  fields.put('trackMetaData', stripTransientStreamContent(snapshot.get('trackMetaData')?.toString()) ?: null)
  return fields
}

/**
 * Remove Sonos connection-status tokens (ZPSTR_CONNECTING, ZPSTR_BUFFERING, ...) from r:streamContent. Sonos sets and
 * clears them while a track starts; left in, each would publish a trackData that differs only in the raw DIDL.
 */
@CompileStatic
static String stripTransientStreamContent(String didl) {
  if(!didl || !didl.contains('ZPSTR_')) { return didl }
  return didl.replaceAll('(<r:streamContent>)ZPSTR_[A-Z_]*(</r:streamContent>)', '$1$2')
}

/** The trackData.audioSource label for a transport URI ('None' when empty, null when unrecognised). */
@CompileStatic
static String classifyTrackDataSource(String transportUri) {
  String uri = transportUri ?: ''
  for(List<String> entry : TRACK_DATA_SOURCE_LABELS) {
    if(uri =~ entry[0]) { return entry[1] }
  }
  return null
}

/** audioSource: the current track URI (a relative path made absolute), else the transport URI. */
@CompileStatic
static String deriveAudioSource(Map snapshot, String localUpnpUrl) {
  if(snapshot == null || (!snapshot.containsKey('trackUri') && !snapshot.containsKey('currentUri'))) { return null }
  String track = snapshot.get('trackUri')?.toString()
  if(track) { return track.startsWith('/') && localUpnpUrl ? "${localUpnpUrl}${track}".toString() : track }
  return snapshot.get('currentUri')?.toString() ?: 'Not Available'
}

/** transportURI: the AVTransport URI (the queue, station, input or stream the transport holds). */
@CompileStatic
static String deriveTransportUri(Map snapshot) {
  if(snapshot == null || !snapshot.containsKey('currentUri')) { return null }
  return snapshot.get('currentUri')?.toString() ?: 'Not Available'
}

/**
 * currentStationName: the station title from transport metadata reported with or after the current transport URI.
 * Metadata older than the URI belongs to it only if the URI itself did not change. Call under the runtimeState lock.
 */
String resolveCurrentStationName(Map snapshot) {
  if(snapshot == null || !snapshot.containsKey('currentUri')) { return null }
  String transportUri = snapshot.currentUri?.toString() ?: null
  if(transportUri == null) {
    runtimeState.remove(STATION_BINDING_RUNTIME_KEY)
    return 'Not Available'
  }
  Long uriSequence = transportFieldObservedSequence('currentUri:changed')
  Boolean freshMetadata = false
  String station = null
  for(String field : ['currentUriMetaData', 'enqueuedUriMetaData']) {
    if(!snapshot.containsKey(field) || transportFieldObservedSequence(field) < uriSequence) { continue }
    freshMetadata = true
    station = stationTitleFromMetadata(parseSnapshotMetaData(field, snapshot[field]?.toString()), transportUri)
    if(station) { break }
  }
  if(!freshMetadata) {
    Map binding = runtimeState[STATION_BINDING_RUNTIME_KEY] instanceof Map ? (Map)runtimeState[STATION_BINDING_RUNTIME_KEY] : null
    station = binding?.uri?.toString() == transportUri ? binding.name?.toString() : null
  }
  runtimeState[STATION_BINDING_RUNTIME_KEY] = [uri: transportUri, name: station]
  return station ?: 'Not Available'
}

/** The station title of radio metadata; null for other content or a title that is only a URI. */
@CompileStatic
static String stationTitleFromMetadata(Map metadata, String transportUri) {
  String title = metadata?.get('title')?.toString()?.trim()
  if(!title || title == transportUri || title ==~ /^[A-Za-z][A-Za-z0-9+.\-]*:\S*$/) { return null }
  Boolean broadcast = metadata.get('class')?.toString()?.contains('audioBroadcast') == true
  Boolean radioTransport = transportUri != null &&
      RADIO_SOURCE_URI_PREFIXES.any { String prefix -> transportUri.startsWith(prefix) }
  return broadcast || radioTransport ? title : null
}

@CompileStatic
String formatSonosAudioInput(String rawCode) {
  String code = rawCode?.trim()
  if(!code) { return 'Unknown' }
  switch(code) {
    case '33554434': return 'Stereo PCM 2.0'
    case '33554490': return 'Dolby Digital Plus 2.0'
    case '84934713': return 'Dolby Digital 5.1'
    case '84934714': return 'Dolby Digital Plus 5.1'
    case '84934658': return 'Multichannel PCM 5.1'
    case '84934716': return 'Dolby TrueHD 5.1'
    case '84934721': return 'DTS 5.1'
    case '59': return 'Dolby Atmos (DD+)'
    case '61': return 'Dolby Atmos (TrueHD)'
    case '63': return 'Dolby Atmos (MAT 2.0)'
    default: return code
  }
}

String normalizeFavoriteUri(String uri) {
  if(!uri) { return null }
  String normalized = StringEscapeUtils.unescapeXml(uri.trim())
  if(normalized.contains('%')) {
    try { normalized = URLDecoder.decode(normalized, 'UTF-8') } catch(Exception ignored) { }
  }
  Integer query = normalized.indexOf('?')
  if(query >= 0) { normalized = normalized.substring(0, query) }
  normalized = normalized.replaceFirst(/(?i)\.mp4$/, '')
  try { new URI(normalized) } catch(Exception ignored) { }
  return normalized
}

/** Load each catalog once per household; an empty but loaded catalog is not loaded again. */
void ensureFavoritesAndPlaylistsLoaded() {
  if(catalogLoadNeeded('favorites')) { getFavorites() }
  if(catalogLoadNeeded('playlists')) { getPlaylists() }
}

/**
 * True when the household catalog is not loaded at its current generation, no player of the household is
 * already loading it, this player has no browse in flight and its last browse did not fail recently.
 */
Boolean catalogLoadNeeded(String catalogType) {
  if(getDriverStateValue("${catalogType}BrowseRequestId".toString())) { return false }
  Object failedAt = getDriverStateValue("${catalogType}BrowseFailedAt".toString())
  if(failedAt instanceof Long && now() - (Long)failedAt < CATALOG_BROWSE_RETRY_MILLIS) { return false }
  Long nowMillis = now()
  return (Boolean)withCatalogState(catalogType) { Map catalog ->
    !catalogStateLoaded(catalog) && !catalogClaimLive(catalog, nowMillis)
  }
}

/** Match the playing content against known favorites/playlists and return the resulting sendEvent maps. */
List<Map> buildFavoriteMatchEvents(Map<String, String> keys) {
  String currentUri = keys.currentUri
  String enqueuedUri = keys.enqueuedUri
  String currentResourceId = keys.currentResourceId
  String enqueuedResourceId = keys.enqueuedResourceId
  Map matchedFavorite = getFavoritesMap().values().find { Map favorite ->
    String favoriteUri = normalizeFavoriteUri(favorite?.upnpUri?.toString())
    String resourceId = normalizeFavoriteResourceId(favorite?.resourceObjectId?.toString())
    (favoriteUri && (favoriteUri == currentUri || favoriteUri == enqueuedUri)) ||
        (resourceId && (resourceId == currentResourceId || resourceId == enqueuedResourceId))
  }
  Map matchedPlaylist = getPlaylistsMap().values().find { Map playlist ->
    String playlistUri = normalizeFavoriteUri(playlist?.upnpUri?.toString())
    String playlistObjectId = normalizeFavoriteResourceId(playlist?.objectId?.toString())
    (playlistUri && (playlistUri == currentUri || playlistUri == enqueuedUri)) ||
        (playlistObjectId && (playlistObjectId == currentResourceId || playlistObjectId == enqueuedResourceId))
  }
  return [
    [name: 'currentFavorite', value: matchedFavorite != null
        ? formatCurrentFavorite(matchedFavorite) : 'No favorite playing'],
    [name: 'currentPlaylist', value: matchedPlaylist?.name
        ? "Playlist #${matchedPlaylist.id} ${matchedPlaylist.name}".toString() : 'No playlist playing'],
    // Typed IDs for the parent's preset switches. The parent keeps them in app memory and never publishes them.
    [name: 'presetFavoriteIds', value: presetMatchIds(getFavoritesMap().values(), keys, 'resourceObjectId')],
    [name: 'presetPlaylistIds', value: presetMatchIds(getPlaylistsMap().values(), keys, 'objectId')]
  ]
}

/**
 * Every catalog entry the playing content matches, as sorted comma-separated IDs ('' when none). The URI and
 * resource rules are the ones buildFavoriteMatchEvents uses for the display attributes, but all matches count, so
 * two entries that share content are both reported and a preset for either is On.
 */
String presetMatchIds(Collection<Map> entries, Map<String, String> keys, String resourceField) {
  String currentUri = keys.currentUri
  String enqueuedUri = keys.enqueuedUri
  String currentResourceId = keys.currentResourceId
  String enqueuedResourceId = keys.enqueuedResourceId
  Set<String> ids = new TreeSet<String>()
  entries.each { Map entry ->
    String id = entry?.id?.toString()
    if(!id) { return }
    String uri = normalizeFavoriteUri(entry?.upnpUri?.toString())
    String resourceId = normalizeFavoriteResourceId(entry?.get(resourceField)?.toString())
    if((uri && (uri == currentUri || uri == enqueuedUri)) ||
        (resourceId && (resourceId == currentResourceId || resourceId == enqueuedResourceId))) {
      ids.add(id)
    }
  }
  return ids.join(',')
}

/** Milliseconds a catalog browse claim stays live; the parent waits for an unloaded catalog for the same time. */
@CompileStatic
Long getCatalogBrowseClaimTimeoutMillis() { return CATALOG_BROWSE_CLAIM_TIMEOUT_MILLIS }

/**
 * Whether a preset source exists in this household's catalog: 'present', 'missing' (the catalog is loaded and the
 * ID is not in it) or 'unready' (the catalog is not loaded, so absence proves nothing).
 */
String getPresetSourceStatus(String sourceType, String sourceId) {
  String catalogType = sourceType == 'playlist' ? 'playlists' : 'favorites'
  if(!sourceId || !isCatalogLoaded(catalogType)) { return 'unready' }
  Collection<Map> entries = catalogType == 'playlists' ? getPlaylistsMap().values() : getFavoritesMap().values()
  return entries.any { Map entry -> entry?.id?.toString() == sourceId } ? 'present' : 'missing'
}

/** Join or start the household load of one catalog for a waiting preset. */
void requestPresetCatalog(String sourceType) {
  if(sourceType == 'playlist') { if(catalogLoadNeeded('playlists')) { getPlaylists() } }
  else if(catalogLoadNeeded('favorites')) { getFavorites() }
}

/** Label plus favorite artwork markup; relative artwork paths resolve against this player's UPnP host. */
String formatCurrentFavorite(Map favorite) {
  String label = "Favorite #${favorite.id} ${favorite.name}".toString()
  String image = favorite.imageUrl?.toString()
  if(!image) { return label }
  if(image.startsWith('/')) {
    String base = getLocalUpnpUrl()
    if(!base) { return label }
    image = "${base}${image}".toString()
  }
  return "${label} <br><img src=\"${StringEscapeUtils.escapeHtml4(image)}\" width=\"200\" height=\"200\" >".toString()
}

String normalizeFavoriteResourceId(String resourceId) {
  if(resourceId == null) { return null }
  String normalized = StringEscapeUtils.unescapeXml(resourceId.trim())
  if(normalized.contains('%')) {
    try { normalized = URLDecoder.decode(normalized, 'UTF-8') } catch(Exception ignored) { }
  }
  return normalized
}

/**
 * Parse a RenderingControl notification and hand the resulting events to the parent app, which orders
 * them by the stamp, publishes them to this player and folds volume and mute into group state.
 * The driver writes none of them itself.
 */
void processRenderingControlPayload(String xmlBody, Map stamp) {
  Map snapshot = parseRcFullSnapshot(xmlBody)
  if(snapshot == null) { return }
  sendRcToParent(buildRcEvents(snapshot), stamp)
}

/** Send parsed RenderingControl events straight to the parent app. */
void sendRcToParent(List<Map> events, Map stamp) {
  if(parent == null || !events) { return }
  try {
    timedParentCall('putRcEvents') { parent.putRcEvents(device.getDeviceNetworkId(), new ArrayList<Map>(events), stamp.epoch, stamp.sequence) }
  } catch(Exception e) {
    logWarn("Could not send RC events to parent: ${e.message}")
  }
}

/** Convert only values represented in this RC notification to the player's event names. */
List<Map> buildRcEvents(Map snap) {
  List<Map> events = []
  if(snap?.volumeMaster != null) {
    events << [name: 'volume', value: snap.volumeMaster]
    events << [name: 'level', value: snap.volumeMaster]
  }
  if(snap?.muteMaster != null) { events << [name: 'mute', value: snap.muteMaster] }
  if(snap?.bass != null) { events << [name: 'bass', value: snap.bass] }
  if(snap?.treble != null) { events << [name: 'treble', value: snap.treble] }
  if(snap?.loudness != null) { events << [name: 'loudness', value: snap.loudness] }
  if(snap?.nightMode != null) { events << [name: 'nightMode', value: snap.nightMode] }
  if(snap?.dialogLevel != null) { events << [name: 'speechEnhancement', value: snap.dialogLevel] }
  return events
}

@CompileStatic
Map parseRcFullSnapshot(String xmlString) {
  if(!isPlausibleXmlPayload(xmlString)) { return null }
  try {
    XmlSlurper parser = new XmlSlurper()
    GPathResult propertyset = parser.parseText(xmlString)
    String lastChange = ((GPathResult)propertyset['property']['LastChange']).text()?.toString()
    if(!lastChange) { return null }
    if(!isPlausibleXmlPayload(lastChange)) { return null }
    GPathResult event = parser.parseText(lastChange)
    GPathResult iid = (GPathResult)event['InstanceID']
    if(iid.size() == 0) { return null }
    String volumeMasterText = ''
    String volumeLFText = ''
    String volumeRFText = ''
    String muteMasterText = ''
    String muteLFText = ''
    String muteRFText = ''
    String loudnessText = ''
    for(Object childObject : iid.children()) {
      GPathResult child = (GPathResult)childObject
      String elementName = child.name()?.toString()
      if(elementName == 'Volume' || elementName == 'Mute' || elementName == 'Loudness') {
        String channel = child['@channel']?.toString()
        String value = child['@val']?.toString()
        if(elementName == 'Volume') {
          if(channel == 'Master') { volumeMasterText = value }
          else if(channel == 'LF') { volumeLFText = value }
          else if(channel == 'RF') { volumeRFText = value }
        } else if(elementName == 'Mute') {
          if(channel == 'Master') { muteMasterText = value }
          else if(channel == 'LF') { muteLFText = value }
          else if(channel == 'RF') { muteRFText = value }
        } else if(elementName == 'Loudness' && channel == 'Master') {
          loudnessText = value
        }
      }
    }
    String bassText = iid['Bass']['@val']?.toString()
    String trebleText = iid['Treble']['@val']?.toString()
    String nightModeText = iid['NightMode']['@val']?.toString()
    String dialogLevelText = iid['DialogLevel']['@val']?.toString()
    Integer volumeMaster = null
    if(volumeMasterText) {
      try {
        Integer parsed = Integer.parseInt(volumeMasterText.trim())
        if(parsed >= 0 && parsed <= 100) { volumeMaster = parsed }
        else { logDebug("Ignoring out-of-range RC Volume Master value=${volumeMasterText}") }
      } catch(Exception ignored) { logDebug("Ignoring non-numeric RC Volume Master value=${volumeMasterText}") }
    }
    Integer volumeLF = null
    if(volumeLFText) {
      try {
        Integer parsed = Integer.parseInt(volumeLFText.trim())
        if(parsed >= 0 && parsed <= 100) { volumeLF = parsed }
        else { logDebug("Ignoring out-of-range RC Volume LF value=${volumeLFText}") }
      } catch(Exception ignored) { logDebug("Ignoring non-numeric RC Volume LF value=${volumeLFText}") }
    }
    Integer volumeRF = null
    if(volumeRFText) {
      try {
        Integer parsed = Integer.parseInt(volumeRFText.trim())
        if(parsed >= 0 && parsed <= 100) { volumeRF = parsed }
        else { logDebug("Ignoring out-of-range RC Volume RF value=${volumeRFText}") }
      } catch(Exception ignored) { logDebug("Ignoring non-numeric RC Volume RF value=${volumeRFText}") }
    }
    String muteMaster = null
    if(muteMasterText) {
      if(muteMasterText == '1') { muteMaster = 'muted' }
      else if(muteMasterText == '0') { muteMaster = 'unmuted' }
      else { logDebug("Ignoring unexpected RC Mute Master value=${muteMasterText}") }
    }
    String muteLF = null
    if(muteLFText) {
      if(muteLFText == '1') { muteLF = 'muted' }
      else if(muteLFText == '0') { muteLF = 'unmuted' }
      else { logDebug("Ignoring unexpected RC Mute LF value=${muteLFText}") }
    }
    String muteRF = null
    if(muteRFText) {
      if(muteRFText == '1') { muteRF = 'muted' }
      else if(muteRFText == '0') { muteRF = 'unmuted' }
      else { logDebug("Ignoring unexpected RC Mute RF value=${muteRFText}") }
    }
    Integer bass = null
    if(bassText) {
      try { bass = Integer.parseInt(bassText.trim()) }
      catch(Exception ignored) { logDebug("Ignoring non-numeric RC Bass value=${bassText}") }
    }
    Integer treble = null
    if(trebleText) {
      try { treble = Integer.parseInt(trebleText.trim()) }
      catch(Exception ignored) { logDebug("Ignoring non-numeric RC Treble value=${trebleText}") }
    }
    String loudness = null
    if(loudnessText) {
      if(loudnessText == '1') { loudness = 'on' }
      else if(loudnessText == '0') { loudness = 'off' }
      else { logDebug("Ignoring unexpected RC Loudness value=${loudnessText}") }
    }
    String nightMode = null
    if(nightModeText) {
      if(nightModeText == '1') { nightMode = 'on' }
      else if(nightModeText == '0') { nightMode = 'off' }
      else { logDebug("Ignoring unexpected RC NightMode value=${nightModeText}") }
    }
    String dialogLevel = null
    if(dialogLevelText) {
      if(dialogLevelText == '1') { dialogLevel = 'on' }
      else if(dialogLevelText == '0') { dialogLevel = 'off' }
      else { logDebug("Ignoring unexpected RC DialogLevel value=${dialogLevelText}") }
    }
    String outputFixed = iid['OutputFixed']['@val']?.toString()?.trim() ?: null
    String speakerSize = iid['SpeakerSize']['@val']?.toString()?.trim() ?: null
    String subGain = iid['SubGain']['@val']?.toString()?.trim() ?: null
    String subCrossover = iid['SubCrossover']['@val']?.toString()?.trim() ?: null
    String subPolarity = iid['SubPolarity']['@val']?.toString()?.trim() ?: null
    String subEnabled = iid['SubEnabled']['@val']?.toString()?.trim() ?: null
    String sonarEnabled = iid['SonarEnabled']['@val']?.toString()?.trim() ?: null
    String sonarCalibrationAvailable = iid['SonarCalibrationAvailable']['@val']?.toString()?.trim() ?: null
    String presetNameList = iid['PresetNameList']['@val']?.toString()?.trim() ?: null
    if(volumeMaster == null && volumeLF == null && volumeRF == null && muteMaster == null &&
      muteLF == null && muteRF == null && bass == null && treble == null && loudness == null &&
      nightMode == null && dialogLevel == null && outputFixed == null && speakerSize == null &&
      subGain == null && subCrossover == null && subPolarity == null && subEnabled == null &&
      sonarEnabled == null && sonarCalibrationAvailable == null && presetNameList == null) { return null }
    return [volumeMaster: volumeMaster, volumeLF: volumeLF, volumeRF: volumeRF,
      muteMaster: muteMaster, muteLF: muteLF, muteRF: muteRF, bass: bass, treble: treble,
      loudness: loudness, nightMode: nightMode, dialogLevel: dialogLevel,
      outputFixed: outputFixed, speakerSize: speakerSize, subGain: subGain,
      subCrossover: subCrossover, subPolarity: subPolarity, subEnabled: subEnabled,
      sonarEnabled: sonarEnabled, sonarCalibrationAvailable: sonarCalibrationAvailable,
      presetNameList: presetNameList, observedAt: getHubitatCurrentTime()]
  } catch(Exception e) {
    logDebug("Could not parse RC snapshot: ${e.message}")
    return null
  }
}

/** Battery fields from a ZoneGroupMember MoreInfo attribute ("BattTmp:23,BattPct:80,BattChg:NOT_CHARGING"). */
@CompileStatic
static Map<String, String> parseBatteryMoreInfo(String moreInfo) {
  Map<String, String> battery = [:]
  if(!moreInfo) { return battery }
  moreInfo.split(',').each { String part ->
    String[] entry = part.trim().split(':')
    if(entry.length > 1 && (entry[0] == 'BattTmp' || entry[0] == 'BattPct' || entry[0] == 'BattChg')) {
      battery[entry[0]] = entry[1].trim()
    }
  }
  return battery
}

LinkedHashMap getMapForRaw(String raw) {
  return parseLanMessage(raw)
}
// =============================================================================
// End Parse
// =============================================================================



// =============================================================================
// Parse Helper Methods
// =============================================================================
@CompileStatic
String unEscapeMetaData(String text) {
  return StringEscapeUtils.unescapeXml(text.replace('&amp;lt;', '&lt;').replace('&amp;gt;', '&gt;').replace('&amp;quot;', '&quot;'))
}

@CompileStatic
String xmlLocalName(GPathResult node) {
  String qualifiedName = node?.name()?.toString()
  if(!qualifiedName) { return null }
  Integer namespaceEnd = qualifiedName.lastIndexOf('}')
  if(namespaceEnd >= 0) { qualifiedName = qualifiedName.substring(namespaceEnd + 1) }
  Integer prefixEnd = qualifiedName.lastIndexOf(':')
  if(prefixEnd >= 0) { qualifiedName = qualifiedName.substring(prefixEnd + 1) }
  return qualifiedName
}

String xmlAttribute(GPathResult node, String attributeName) {
  if(node == null || !attributeName) { return null }
  return node.getAt("@${attributeName}")?.toString()
}

GPathResult findDirectXmlChild(GPathResult node, String localName) {
  if(node == null || !localName) { return null }
  for(Object child : node.children()) {
    if(child instanceof GPathResult && xmlLocalName((GPathResult)child) == localName) { return (GPathResult)child }
  }
  return null
}

GPathResult findXmlChildContainer(GPathResult node, String localName) {
  if(node == null || !localName) { return null }
  for(Object child : node.children()) {
    if(child instanceof GPathResult) {
      GPathResult match = findDirectXmlChild((GPathResult)child, localName)
      if(match != null) { return match }
    }
  }
  return null
}

String findSoapBodyField(GPathResult envelope, String localName) {
  GPathResult body = findDirectXmlChild(envelope, 'Body')
  GPathResult container = body ?: envelope
  GPathResult field = findDirectXmlChild(container, localName)
  if(field == null) { field = findXmlChildContainer(container, localName) }
  return field?.text()?.toString()
}

@CompileStatic
String renderHeaderValues(Map headers) {
  if(headers == null || headers.isEmpty()) {
    return 'none'
  }
  List<String> names = new ArrayList<String>()
  for(Object key : headers.keySet()) {
    names.add(key == null ? 'null' : key.toString())
  }
  Collections.sort(names)
  List<String> pairs = new ArrayList<String>()
  for(String name : names) {
    Object rawValue = headers[name]
    String value = rawValue == null ? 'null' : rawValue.toString()
    if(value.length() > 200) {
      value = value.substring(0, 200) + '...'
    }
    pairs.add(name + '=' + value)
  }
  String rendered = pairs.join(',')
  if(rendered.length() > 1000) {
    rendered = rendered.substring(0, 1000) + '...'
  }
  return rendered
}

@CompileStatic
Boolean isPlausibleXmlPayload(String payload) {
  if(payload == null) { return false }
  String normalized = payload.trim()
  return normalized != '' && normalized.startsWith('<')
}

Boolean processZoneGroupTopologyMessages(String xmlString, LinkedHashSet oldGroupedRincons, Long requestedAt = null) {
  if(!isPlausibleXmlPayload(xmlString)) { return false }
  Map<String, Object> payload = zgtParse(xmlString)
  if(payload == null) { return false }
  payload.put('requested', true)
  if(requestedAt != null) { payload.put('requestedAt', requestedAt) }
  sendZgtToParent(payload)
  return true
}

Boolean processZoneGroupTopologySnapshot(Map topology, LinkedHashSet<String> oldGroupedRincons, Long requestedAt = null) {
  if(topology == null || !(topology.groups instanceof List)) { return false }
  Map<String, Object> payload = zgtPayloadFromGroups((List<Map>)topology.groups)
  if(payload == null) { return false }
  payload.put('requested', true)
  if(requestedAt != null) { payload.put('requestedAt', requestedAt) }
  sendZgtToParent(payload)
  return true
}

@CompileStatic
Integer getGroupVolumeState() {
  Object raw = getDevice().currentValue('groupVolume', true)
  return raw != null ? raw as Integer : null
}

@CompileStatic
String getGroupMuteState() {
  Object raw = getDevice().currentValue('groupMute', true)
  return raw != null ? raw.toString() : 'unmuted'
}



// =============================================================================
// Parse Helper Methods
// =============================================================================



// =============================================================================
// UPnP Subscriptions and Resubscriptions
// =============================================================================

String getDNI() {return device.getDeviceNetworkId()}
Boolean hasSid(String sid) {
  return getSid(sid) != null
}

DeviceWrapper getThisDevice() {
  return this.device as DeviceWrapper
}
/**
 * The SIDs this player holds, in memory for as long as the driver is loaded. Device data only mirrors them (see
 * SUBSCRIPTION_DATA_KEYS) and is never read back: after a reload nothing is held, and the first NOTIFY that no held
 * SID explains makes the player initialize again (see acceptNotifySubscription).
 */
ConcurrentHashMap<String, String> getHeldSids() {
  return (ConcurrentHashMap<String, String>)runtimeState.computeIfAbsent(HELD_SIDS_RUNTIME_KEY) { String key -> new ConcurrentHashMap<String, String>() }
}
String getSid(String sid) {
  return getHeldSids().get(sid)
}
void setSid(String sid, String value) {
  getHeldSids().put(sid, value)
}
void deleteSid(String sid) {
  if(getHeldSids().remove(sid) != null) { logDebug("Removing SID for ${sid}") }
  clearPendingSubscribeToken(sid)
  clearSubscriptionExpiry(sid)
  // Removing a data value writes to the database even when it is absent, so skip the ones that are not there.
  SUBSCRIPTION_DATA_KEYS[sid]?.each { String dataKey ->
    if(device.getDataValue(dataKey) != null) { device.removeDataValue(dataKey) }
  }
}

// Device data keys that show each subscription's SID and lease expiry. The in-memory values are the source of truth;
// the keys are rewritten from them on every inbound NOTIFY, so a write that went missing is put back by the next
// message for that service (see mirrorSubscriptionToDeviceData).
@Field static final Map<String, List<String>> SUBSCRIPTION_DATA_KEYS = [
  avTransport: ['avTransport', 'avTransport-expires'],
  renderingControl: ['renderingControl', 'renderingControl-expires'],
  groupRenderingControl: ['groupRenderingControl', 'groupRenderingControl-expires'],
  htControl: ['htControl', 'htControl-expires'],
  zgt: ['zgtSub', 'zgtSubExpires'],
  contentDirectory: ['contentDirectorySubscriptionId', 'contentDirectorySubscriptionExpires'],
  alarmClock: ['alarmClock', 'alarmClock-expires']
].asImmutable()

/**
 * Write the held SID and lease expiry of one subscription to device data when missing or different. Called for every inbound
 * NOTIFY of that service and when a subscription is accepted. Nothing is written for a subscription that holds no SID.
 */
void mirrorSubscriptionToDeviceData(String sidKey) {
  List<String> dataKeys = sidKey != null ? SUBSCRIPTION_DATA_KEYS[sidKey] : null
  String sid = dataKeys != null ? getSid(sidKey) : null
  if(sid == null) { return }
  if(device.getDataValue(dataKeys[0]) != sid) { setDeviceDataValue(dataKeys[0], sid) }
  Long expiresEpoch = getSubscriptionExpiry(sidKey)
  if(expiresEpoch != null) {
    String expires = formatEpoch(expiresEpoch)
    if(device.getDataValue(dataKeys[1]) != expires) { setDeviceDataValue(dataKeys[1], expires) }
  }
}
@CompileStatic
String subscriptionExpiryMapKey(String subscriptionKey) {
  return "${getDeviceDNI()}-${subscriptionKey}".toString()
}
@CompileStatic
Long getSubscriptionExpiry(String subscriptionKey) {
  return subscriptionExpiryEpochs.get(subscriptionExpiryMapKey(subscriptionKey))
}
@CompileStatic
void setSubscriptionExpiry(String subscriptionKey, Long expiresEpoch) {
  subscriptionExpiryEpochs.put(subscriptionExpiryMapKey(subscriptionKey), expiresEpoch)
}
@CompileStatic
void clearSubscriptionExpiry(String subscriptionKey) {
  subscriptionExpiryEpochs.remove(subscriptionExpiryMapKey(subscriptionKey))
}
@CompileStatic
Boolean subValid(String sid) {
  Long exp = getSubscriptionExpiry(sid)
  if(exp == null) {
    // A SID with no known lease is renewed now.
    if(hasSid(sid)) { logDebug("Subscription ${sid} has a SID but no known expiry; renewing") }
    return false
  }
  long nowEpoch = Instant.now().getEpochSecond()
  long renewalSafetyEpoch = nowEpoch + UPNP_SUBSCRIPTION_EXPIRY_SAFETY_SECONDS.longValue()
  return exp.longValue() > renewalSafetyEpoch && hasSid(sid)
}
@CompileStatic
void updateSid(String sid, Map headers, Long grantedTimeout = null) {
  long expiresEpochValue = Instant.now().getEpochSecond() + effectiveLeaseSeconds(grantedTimeout)
  setSubscriptionExpiry(sid, Long.valueOf(expiresEpochValue))
  if(headers["SID"]) {setSid(sid, headers["SID"].toString())}
  if(headers["sid"]) {setSid(sid, headers["sid"].toString())}
}

void scheduleResubscriptionToEvents(String eventsToResub, Long grantedTimeout = null) {
  // Renew at 85% of the actual granted lease, following common Sonos UPnP
  // clients. Sonos may grant a longer lease than requested; using the grant
  // avoids needlessly opening a new socket every hour. Stagger players so
  // their renewals do not all contend for the hub at once.
  Integer jitterSeconds = getDeviceResubJitterSeconds()
  Long leaseSeconds = effectiveLeaseSeconds(grantedTimeout)
  Integer renewalDelay = Math.max(30, (int)Math.floor(leaseSeconds.doubleValue() * UPNP_RENEWAL_PERCENT.doubleValue() / 100.0d) - jitterSeconds)
  runIn(renewalDelay, eventsToResub, [overwrite: true])
  clearSubscriptionRetryAttempts(eventsToResub)
}

Integer getDeviceResubJitterSeconds() {
  String dni = getDNI()
  if(dni == null || dni == '') { return 0 }
  return Math.abs(dni.hashCode() % 180)
}

Integer getRandomLockRetry(Integer low = 8, Integer high = 30) {
  return Math.abs(rand.nextInt() % (high - low)) + low
}

void removeResub(String resub) { unschedule(resub)}

// The registry value is never replaced while present: each player keeps one lock
// guarding the queue, active GUID, socket and lifecycle generation.
Map getUpnpRequestQueue(String dni = getDNI()) {
  if(!dni) { return null }
  Map existing = upnpRequestQueues.get(dni)
  if(existing != null) { return existing }
  Map created = [lock: new Object(), queue: new ArrayList<Map>(), active: null, socket: null, generation: 0L, retired: false]
  Map raced = upnpRequestQueues.putIfAbsent(dni, created)
  return raced ?: created
}

void resetSubscriptionMutexesForDevice() {
  invalidateUpnpRequestsForDevice()
}

Integer incrementSubscriptionRetryAttempts(String eventsToRetry) {
  String key = retryAttemptKey(eventsToRetry)
  Integer next = (subscribeRetryAttempts.get(key) ?: 0) + 1
  subscribeRetryAttempts.put(key, next)
  return next
}

String retryAttemptKey(String eventsToRetry) { return "${getDNI()}-${eventsToRetry}" }
void clearSubscriptionRetryAttempts(String eventsToRetry) { subscribeRetryAttempts.remove(retryAttemptKey(eventsToRetry)) }

void upnpSubscribeGeneric(String sub, String subId, String subPath, String callback, String evtSub,
    String startupToken = null, String startupPhase = null) {
  Map extras = [:]
  if(startupToken && startupPhase) {
    extras.startupToken = startupToken
    extras.startupPhase = startupPhase
  }
  enqueueUpnpRequest('subscribe', sub, null, subId, subPath, callback, evtSub, extras)
}
void upnpResubscribeGeneric(String resub, String subId, String subPath, String callback, String evtSub) {
  enqueueUpnpRequest('renew', null, resub, subId, subPath, callback, evtSub)
}
void upnpUnsubscribeGeneric(String unsub, String subId, String resub, String evtSub, String callback) {
  enqueueUpnpRequest('unsubscribe', unsub, resub, subId, null, callback, evtSub)
}

/**
 * Queue a subscription request. An unsubscribe carries the SID it was asked to release, captured now: the
 * stored SID is deleted locally right away when a player is re-initialized, so reading it at dispatch time
 * would find nothing and skip the request. {@code extras.orphanSid} releases a SID this player does not hold.
 */
void enqueueUpnpRequest(String operation, String method, String resub, String sidKey, String eventPath, String callbackPath, String eventUrl, Map extras = [:]) {
  Map entry = getUpnpRequestQueue()
  if(entry == null || !UPNP_SUBSCRIPTION_KEYS.contains(sidKey)) { return }
  String orphanSid = extras?.orphanSid?.toString()
  String subscribeMethod = defaultSubscribeMethod(sidKey)
  String resubscribeMethod = resub ?: defaultResubscribeMethod(sidKey)
  Map request = [guid: UUID.randomUUID().toString(), operation: operation, sidKey: sidKey,
    eventUrl: eventUrl, eventPath: eventPath, callbackPath: callbackPath, method: method, subscribeMethod: subscribeMethod, resub: resubscribeMethod,
    sid: null, phase: 'queued', attempts: 0, dispatchedAt: null, deadlineAt: null, lifecycleGeneration: entry.generation,
    capturedSid: operation == 'unsubscribe' ? (orphanSid ?: getSid(sidKey)) : null,
    orphan: orphanSid != null,
    token: null,
    startupToken: extras?.startupToken?.toString(),
    startupPhase: extras?.startupPhase?.toString()]
  Boolean added = false
  Integer pendingDepth = 0
  String activeGuid = null
  Long queueGeneration = null
  synchronized(entry.lock) {
    if(entry.retired == true) {
      logDebug("Ignoring UPnP ${operation} for ${sidKey}; request queue is retired generation=${entry.generation}")
      return
    }
    request.lifecycleGeneration = entry.generation
    Map active = entry.active as Map
    // Coalesce identical outcomes only. For unsubscribe, service identity is not
    // sufficient: an orphan SID and this player's current SID are distinct work.
    List<Map> sameServicePending = (entry.queue as List<Map>).findAll { Map queued -> queued.sidKey == sidKey }
    Map last = sameServicePending ? sameServicePending.last() : (active?.sidKey == sidKey ? active : null)
    Boolean duplicate = last?.operation == operation &&
        (operation != 'unsubscribe' || (last.capturedSid == request.capturedSid && last.orphan == request.orphan))
    if(!duplicate) {
      (entry.queue as List<Map>).add(request)
      added = true
      if(operation == 'subscribe' || operation == 'renew') { clearUpnpRecoveryNeeded(sidKey) }
    }
    pendingDepth = (entry.queue as List<Map>).size()
    activeGuid = entry.active?.guid as String
    queueGeneration = entry.generation as Long
    if(operation == 'unsubscribe' && orphanSid == null) {
      clearUpnpRecoveryNeeded(sidKey)
      setUpnpRetryPending(sidKey, false)
      if(resub) { removeResub(resub) }
      removeResub(subscribeMethod)
      switch(sidKey) {
        case 'avTransport': unschedule('retryUpnpAvTransport'); break
        case 'renderingControl': unschedule('retryUpnpRenderingControl'); break
        case 'zgt': unschedule('retryUpnpZgt'); break
        case 'groupRenderingControl': unschedule('retryUpnpGroupRenderingControl'); break
        case 'htControl': unschedule('retryUpnpHtControl'); break
        case CONTENT_DIRECTORY_SUBSCRIPTION_KEY: unschedule('retryContentDirectorySubscription'); break
        case 'alarmClock': unschedule('retryUpnpAlarmClock'); break
      }
    }
  }
  if(added) {
    logTrace("Queued UPnP ${operation} ${eventUrl} guid=${request.guid} generation=${queueGeneration} depth=${pendingDepth} activeGuid=${activeGuid ?: 'none'}")
    dispatchNextUpnpRequest(entry)
  } else {
    logDebug("Coalesced duplicate UPnP ${operation} ${eventUrl} sidKey=${sidKey} activeGuid=${activeGuid ?: 'none'} depth=${pendingDepth}")
  }
}

String defaultSubscribeMethod(String sidKey) {
  return [avTransport: 'subscribeToAVTransport', renderingControl: 'subscribeToMrRcEvents', zgt: 'subscribeToZgtEvents', groupRenderingControl: 'subscribeToMrGrcEvents', htControl: 'subscribeToHtControlEvents', contentDirectory: 'subscribeToContentDirectory', alarmClock: 'subscribeToAlarmClockEvents'][sidKey]
}
String defaultResubscribeMethod(String sidKey) {
  return [avTransport: 'resubscribeToAVTransport', renderingControl: 'resubscribeToMrRcEvents', zgt: 'resubscribeToZgtEvents', groupRenderingControl: 'resubscribeToMrGrcEvents', htControl: 'resubscribeToHtControlEvents', contentDirectory: 'resubscribeToContentDirectory', alarmClock: 'resubscribeToAlarmClockEvents'][sidKey]
}

void dispatchNextUpnpRequest(Map entry) {
  Map request = null
  Integer remaining = 0
  synchronized(entry.lock) {
    if(entry.active == null && !(entry.queue as List<Map>).isEmpty()) {
      request = (entry.queue as List<Map>).remove(0)
      entry.active = request
      request.phase = 'dispatching'
      request.dispatchedAt = now()
      request.deadlineAt = now() + (UPNP_REQUEST_TIMEOUT_SECONDS * 1000L)
    }
    remaining = (entry.queue as List<Map>).size()
  }
  if(request != null) {
    logDiagnostic("Claimed UPnP queue request guid=${request.guid} operation=${request.operation} sidKey=${request.sidKey} generation=${request.lifecycleGeneration} queuedRemaining=${remaining}")
    dispatchUpnpRequest(entry, request)
  }
}

Map getUpnpEndpoint() {
  String configuredHost = getLocalUpnpHost()
  String host = configuredHost ?: ''
  String port = '1400'
  if(configuredHost?.startsWith('[')) {
    Integer closingBracket = configuredHost.indexOf(']')
    if(closingBracket > 0) {
      host = configuredHost.substring(1, closingBracket)
      if(configuredHost.length() > closingBracket + 2 && configuredHost.charAt(closingBracket + 1) == ':') {
        port = configuredHost.substring(closingBracket + 2)
      }
    }
  } else {
    Integer separator = configuredHost != null ? configuredHost.lastIndexOf(':') : -1
    if(separator > 0 && configuredHost.indexOf(':') == separator) {
      String candidatePort = configuredHost.substring(separator + 1)
      if(candidatePort.isNumber()) { host = configuredHost.substring(0, separator); port = candidatePort }
    }
  }
  return [host: host, port: port]
}

void dispatchUpnpRequest(Map entry, Map request) {
  Boolean redundant = false
  Boolean missingUnsubscribeSid = false
  synchronized(entry.lock) {
    if(entry.active?.guid != request.guid || request.phase != 'dispatching') { return }
    String sid = getSid(request.sidKey as String)
    if(!request.containsKey('expectedCurrentSid')) { request.expectedCurrentSid = sid }
    // An unsubscribe releases the stored SID (a renewal may have replaced it since the request was queued). When
    // none is stored any more because the player was re-initialized, it releases the SID captured at queue time.
    // An orphan request always releases its own SID.
    if(request.operation == 'unsubscribe' && request.capturedSid && (request.orphan == true || !sid)) { sid = request.capturedSid as String }
    if(request.operation == 'subscribe' && subValid(request.sidKey as String)) { redundant = true }
    if(request.operation == 'renew' && (!subValid(request.sidKey as String) || !sid)) {
      request.operation = 'subscribe'
      sid = null
    }
    request.sid = sid
    if(request.operation == 'unsubscribe') {
      if(request.resub && request.orphan != true) { removeResub(request.resub as String) }
      missingUnsubscribeSid = !sid
    }
    if(!redundant && !missingUnsubscribeSid) { request.attempts = ((request.attempts ?: 0) as Integer) + 1 }
  }
  if(redundant) { completeUpnpWithoutResponse(entry, request, 'already-valid'); return }
  if(missingUnsubscribeSid) { completeUpnpWithoutResponse(entry, request, 'no-sid'); return }
  Map endpoint = getUpnpEndpoint()
  String host = endpoint.host as String
  String portValue = (endpoint.port ?: '1400').toString()
  String verb = request.operation == 'unsubscribe' ? 'UNSUBSCRIBE' : 'SUBSCRIBE'
  String target = request.eventUrl as String
  if(!host) {
    // No speaker address yet (the app has not written deviceIp). Skip the socket instead of dialing an
    // empty host, which would log a connection warning; the normal retry schedule still applies.
    logDebug("UPnP ${verb} ${target} guid=${request.guid} skipped; deviceIp is not set yet")
    completeUpnpFailure(entry, request, 'device-ip-not-set')
    return
  }
  Boolean sidHeaderSent = request.operation == 'unsubscribe' || (request.operation == 'renew' && request.sid != null)
  StringBuilder http = new StringBuilder()
  String callbackUrl = null
  String timeoutHeader = null
  http.append(verb).append(' ').append(target).append(' HTTP/1.1\r\n')
  http.append('HOST: ').append(host).append(':').append(portValue).append('\r\n')
  if(sidHeaderSent) {
    http.append('SID: ').append(request.sid).append('\r\n')
  } else {
    String callback = "${getLocation().getHub().localIP}:${getLocation().getHub().localSrvPortTCP}"
    request.token = issueSubscribeToken(request.sidKey as String)
    String callbackPath = "${request.eventPath}/${request.token}".toString()
    callbackUrl = "http://${callback}${callbackPath}"
    http.append("CALLBACK: <${callbackUrl}>\r\nNT: upnp:event\r\n")
  }
  if(request.operation != 'unsubscribe') {
    timeoutHeader = "Second-${RESUB_INTERVAL}"
    http.append("TIMEOUT: ${timeoutHeader}\r\n")
  }
  http.append('Connection: close\r\n\r\n')
  String guid = request.guid as String
  Integer port = Integer.parseInt(portValue)
  Integer requestBytes = http.toString().getBytes('UTF-8').length
  logTrace("UPnP outbound guid=${guid} operation=${request.operation} target=${target} endpoint=${host}:${portValue} callback=${callbackUrl ?: 'none'} sidHeader=${sidHeaderSent ? 'present' : 'none'} capturedSidPresent=${request.sid != null} timeout=${timeoutHeader ?: 'none'} bytes=${requestBytes}")
  StringBuilder responseBuffer = new StringBuilder()
  Boolean emitted = false
  Boolean trailingCallbackLogged = false
  Boolean dispatchOwned = false
  try {
    synchronized(entry.lock) {
      if(entry.active?.guid != guid || request.phase != 'dispatching') { return }
      request.endpointHost = host
      entry.socket = interfaces.rawSocket
      dispatchOwned = true
    }
    if(!dispatchOwned) { return }
    // Arm recovery before entering the platform socket API, which may block.
    synchronized(entry.lock) {
      if(entry.active?.guid != guid || request.phase != 'dispatching') { return }
      runIn(UPNP_REQUEST_TIMEOUT_SECONDS, 'upnpSubscriptionWatchdog', [data: [guid: guid], overwrite: true])
    }
    interfaces.rawSocket.connect([timeout: UPNP_REQUEST_TIMEOUT_SECONDS * 1000, inputReader: { InputStream input, Closure parseCallback ->
      synchronized(responseBuffer) {
        if(emitted) {
          if(!trailingCallbackLogged) {
            trailingCallbackLogged = true
            logDiagnostic("Ignoring additional raw socket callbacks after response completion guid=${guid}")
          }
          return
        }
        byte[] inputBytes = new byte[UPNP_MAX_HEADER_BYTES + 1]
        Integer bytesRead = input.read(inputBytes)
        if(bytesRead < 0) {
          logDebug("UPnP socket EOF guid=${guid} bufferedBytes=${responseBuffer.length()}")
          if(!emitted) { emitted = true; parseCallback.call("UPNP_RESPONSE|${guid}|ERROR|eof") }
          return
        }
        responseBuffer.append(new String(inputBytes, 0, bytesRead, 'UTF-8'))
        Integer headerEnd = responseBuffer.indexOf('\r\n\r\n')
        logDiagnostic("UPnP socket read guid=${guid} bytesRead=${bytesRead} bufferedBytes=${responseBuffer.length()} headersComplete=${headerEnd >= 0}")
        if(headerEnd >= 0) {
          emitted = true
          if((headerEnd + 4) > UPNP_MAX_HEADER_BYTES) {
            parseCallback.call("UPNP_RESPONSE|${guid}|ERROR|headers-too-large")
          } else {
            parseCallback.call("UPNP_RESPONSE|${guid}|${responseBuffer.toString()}")
          }
        } else if(responseBuffer.length() > UPNP_MAX_HEADER_BYTES) {
          emitted = true
          parseCallback.call("UPNP_RESPONSE|${guid}|ERROR|headers-too-large")
        }
      }
      }], host, port)
    synchronized(entry.lock) {
      if(entry.active?.guid == guid && request.phase == 'dispatching') { request.phase = 'waiting' }
      else { return }
    }
    interfaces.rawSocket.sendMessage(http.toString())
    synchronized(entry.lock) {
      if(entry.active?.guid == guid && request.phase == 'waiting') {
        logTrace("Dispatched ${verb} ${target} guid=${guid} sidKey=${request.sidKey} attempt=${request.attempts} watchdogSeconds=${UPNP_REQUEST_TIMEOUT_SECONDS}")
      }
    }
  } catch(Exception e) {
    logWarn("UPnP socket dispatch failed guid=${guid}: ${e.message}")
    completeUpnpFailure(entry, request, 'connection-error')
  }
}

void handleUpnpRawResponse(String raw) {
  String rest = raw.substring('UPNP_RESPONSE|'.length())
  Integer separator = rest.indexOf('|')
  if(separator < 1) { return }
  String guid = rest.substring(0, separator)
  String payload = rest.substring(separator + 1)
  logDiagnostic("UPnP response callback guid=${guid} payloadBytes=${payload.getBytes('UTF-8').length}")
  Map entry = upnpRequestQueues.get(getDNI())
  if(entry == null) { logDebug("Ignoring UPnP response guid=${guid}; no queue for dni=${getDNI()}"); return }
  Map request = null
  Map response = null
  String error = null
  synchronized(entry.lock) {
    request = entry.active as Map
    if(request == null || request.guid != guid || request.phase == 'complete' || request.phase == 'expired') {
      logDebug("Ignoring stale UPnP response guid=${guid} activeGuid=${request?.guid ?: 'none'} phase=${request?.phase ?: 'none'}")
      return
    }
    if(request.phase == 'complete' || request.phase == 'expired') {
      logDebug("Ignoring UPnP response guid=${guid} because owner phase=${request.phase}")
      return
    }
    if(payload.startsWith('ERROR|')) { error = payload }
    if(error == null) {
      Integer end = payload.indexOf('\r\n\r\n')
      if(end < 0) { return }
      String[] lines = payload.substring(0, end).split('\r\n')
      String[] statusParts = lines[0].split(' ')
      Integer status = null
      if(statusParts.length > 1) { try { status = Integer.valueOf(statusParts[1]) } catch(NumberFormatException ignored) { status = null } }
      Map<String, String> headers = [:]
      for(Integer i = 1; i < lines.length; i++) {
        Integer colon = lines[i].indexOf(':')
        if(colon > 0) { headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim()) }
      }
      response = [status: status, headers: headers]
      logDiagnostic("Parsed UPnP response guid=${guid} statusLine=${lines[0]} headerNames=${headers.keySet().join(',')}")
    }
  }
  completeUpnpCurrent(entry, request, response, error)
}

void completeUpnpCurrent(Map entry, Map request, Map response, String error) {
  Object socket = null
  Boolean completed = false
  Boolean startupSuccess = false
  Boolean retryScheduled = false
  Boolean reportZgtLoss = false
  String staleOwnerSid = null
  String sidKey = request.sidKey as String
  synchronized(entry.lock) {
    if(entry.active?.guid != request.guid || request.phase == 'complete' || request.phase == 'expired') { return }
    request.phase = 'complete'
    completed = true
    Integer status = response?.status as Integer
    logTrace("UPnP response guid=${request.guid} operation=${request.operation} status=${status ?: 'none'} error=${error ?: 'none'}")
    if(error) { logDebug("UPnP request failed guid=${request.guid} reason=${error}") }
    Map<String,String> headers = response?.headers as Map<String,String> ?: [:]
    String sidValue = headers['sid']
    if(request.operation == 'unsubscribe') {
      Boolean sidRemoved = false
      if((status == 200 || status == 412) && getSid(sidKey) == request.sid) {
        deleteSid(sidKey)
        sidRemoved = true
      }
      clearUpnpRecoveryNeeded(sidKey)
      setUpnpRetryPending(sidKey, false)
      logTrace("UPnP unsubscribe outcome guid=${request.guid} sidKey=${sidKey} status=${status ?: 'none'} sidRemoved=${sidRemoved}")
    } else if(status == 200 && (sidValue || request.operation == 'renew') &&
        ZGT_OWNED_SID_KEYS.contains(sidKey) && !isCatalogRefreshOwner()) {
      // Ownership was lost while this request was in flight: do not install the lease or schedule renewals.
      // A granted SID is released once the queue lock is dropped.
      staleOwnerSid = sidValue
      clearUpnpRecoveryNeeded(sidKey)
      setUpnpRetryPending(sidKey, false)
      logDebug("Discarding UPnP ${request.operation} response guid=${request.guid} sidKey=${sidKey}; this player is no longer the elected subscriber")
    } else if(status == 200 && (sidValue || request.operation == 'renew')) {
      clearUpnpRecoveryNeeded(sidKey)
      setUpnpRetryPending(sidKey, false)
      clearUpnpUnsupportedService(sidKey)
      if(getSid(sidKey) == request.expectedCurrentSid) {
        Long timeout = parseGrantedTimeout(headers['timeout'])
        if(sidValue) { updateSid(sidKey, [SID: sidValue], timeout) }
        else { updateSid(sidKey, [SID: request.sid], timeout) }
        clearPendingSubscribeToken(sidKey)
        mirrorSubscriptionToDeviceData(sidKey)
        logTrace("UPnP SID accepted guid=${request.guid} sidKey=${sidKey} sidPresent=${sidValue != null} grantedTimeoutSeconds=${timeout} resubscribe=${request.resub ?: 'none'}")
        if(sidKey == 'zgt') {
          logDebug("ZGT subscription ${request.operation} accepted with SID, device data zgtSub updated")
        }
        removeResub(request.subscribeMethod as String)
        if(request.resub) { scheduleResubscriptionToEvents(request.resub as String, timeout) }
        clearSubscriptionRetryAttempts(request.subscribeMethod as String)
        clearSubscriptionRetryAttempts(request.resub as String)
        startupSuccess = request.operation == 'subscribe'
      } else {
        logDebug("Ignoring UPnP SID update guid=${request.guid} sidKey=${sidKey}; current SID ownership changed before response")
      }
    } else if(status == 412 && request.operation != 'unsubscribe') {
      if(request.expectedCurrentSid && getSid(sidKey) == request.expectedCurrentSid) {
        deleteSid(sidKey)
        // The 412 invalidated this SID at Sonos and the local owner was just
        // cleared. The retry is a fresh SUBSCRIBE whose expected owner is now
        // null; retaining the rejected SID here would cause its replacement
        // response to be mistaken for a stale ownership change.
        request.expectedCurrentSid = null
      }
      logDebug("UPnP renewal rejected with 412 guid=${request.guid} sidKey=${sidKey} hadSid=${request.sid != null}; scheduling fresh subscribe after ${UPNP_RETRY_BASE_DELAY_SECONDS}s")
      retryScheduled = scheduleUpnpRetry(request, UPNP_RETRY_BASE_DELAY_SECONDS)
      setUpnpRetryPending(sidKey, retryScheduled)
      if(!retryScheduled) {
        markUpnpServiceNeedsRecovery(sidKey)
        if(sidKey == 'zgt' && isCatalogRefreshOwner()) { reportZgtLoss = true }
      }
    } else if(status != null && status >= 400 && status < 500 && !(status in [408, 425, 429])) {
      markUpnpServiceUnsupported(sidKey)
      setUpnpRetryPending(sidKey, false)
      clearUpnpRecoveryNeeded(sidKey)
      if(sidKey == 'zgt' && isCatalogRefreshOwner()) { reportZgtLoss = true }
      logWarn("UPnP ${request.operation} rejected for ${sidKey} with HTTP ${status}; not retrying this permanent client error (allow=${headers['allow'] ?: 'unspecified'})")
    } else {
      logDebug("UPnP response requires retry guid=${request.guid} operation=${request.operation} status=${status ?: 'none'} error=${error ?: 'none'}")
      retryScheduled = scheduleUpnpRetry(request)
      setUpnpRetryPending(sidKey, retryScheduled)
      if(!retryScheduled) {
        markUpnpServiceNeedsRecovery(sidKey)
        if(sidKey == 'zgt') {
          logWarn("ZGT subscription ${request.operation} exhausted retries (status=${status ?: 'none'}, error=${error ?: 'none'})")
          if(isCatalogRefreshOwner()) { reportZgtLoss = true }
        }
      }
    }
    socket = detachOwnedUpnpSocketLocked(entry, request)
  }
  if(completed) {
    closeDetachedUpnpSocket(socket, request)
    if(staleOwnerSid) { unsubscribeOrphanedSid(sidKey, staleOwnerSid) }
    completeStartupSubscription(request, startupSuccess, !retryScheduled)
    if(reportZgtLoss) { sendParentAppRequest('reportZgtSubscriptionLost') }
    // A 412 means the speaker answered and no longer knows the SID, so the endpoint is fine and needs no probe.
    if(response?.status != 200 && response?.status != 412) { reportSubscriptionEndpointFailure(request, "HTTP ${response?.status} ${error ?: ''}") }
    Boolean released = false
    synchronized(entry.lock) {
      if(entry.active?.guid == request.guid && request.phase == 'complete') {
        entry.active = null
        released = true
      }
    }
    if(released) { dispatchNextUpnpRequest(entry) }
  }
}

// The only lease a speaker is known to have granted is the one we requested
// (RESUB_INTERVAL); use it whenever the grant is missing or unusable.
@CompileStatic
static Long effectiveLeaseSeconds(Long grantedTimeout) {
  if(grantedTimeout != null && grantedTimeout.longValue() > 0L) { return grantedTimeout }
  return Long.valueOf(RESUB_INTERVAL.longValue())
}

Long parseGrantedTimeout(String value) {
  if(!value) { return effectiveLeaseSeconds(null) }
  // "Second-infinite" promises no expiry, but keep renewing on the requested
  // interval so a silently dead subscription is still noticed.
  if(value.trim().toLowerCase().contains('infinite')) { return effectiveLeaseSeconds(null) }
  java.util.regex.Matcher matcher = java.util.regex.Pattern.compile('(?i)second-(\\d+)').matcher(value)
  if(matcher.find()) { return Math.max(60L, Long.parseLong(matcher.group(1))) }
  return effectiveLeaseSeconds(null)
}

void completeUpnpWithoutResponse(Map entry, Map request, String reason) {
  Boolean completed = false
  synchronized(entry.lock) {
    if(entry.active?.guid != request.guid) { return }
    request.phase = 'complete'
    logDebug("Completed UPnP request guid=${request.guid} operation=${request.operation} sidKey=${request.sidKey} reason=${reason}")
    entry.active = null
    completed = true
  }
  // A startup subscribe that found the subscription already valid has what its work item waits for.
  if(completed && reason == 'already-valid') { completeStartupSubscription(request, true, true) }
  if(completed) { dispatchNextUpnpRequest(entry) }
}
void completeUpnpFailure(Map entry, Map request, String reason) {
  completeUpnpCurrent(entry, request, null, reason)
}
Boolean scheduleUpnpRetry(Map request, Integer delayOverride = null) {
  if((request.attempts as Integer) >= UPNP_REQUEST_MAX_ATTEMPTS) {
    logWarn("UPnP request retry limit reached guid=${request.guid} operation=${request.operation}")
    return false
  }
  Map retryRequest = new LinkedHashMap(request)
  retryRequest.remove('guid')
  retryRequest.remove('phase')
  retryRequest.remove('dispatchedAt')
  retryRequest.remove('deadlineAt')
  scheduleUpnpRetryCallback(request, retryRequest, delayOverride)
  return true
}
void scheduleUpnpRetryCallback(Map request, Map retryRequest, Integer delayOverride = null) {
  Integer exponent = Math.max(0, Math.min(4, ((request.attempts as Integer) - 1)))
  Integer backoffMultiplier = 1 << exponent
  Integer delay = delayOverride != null ? delayOverride : Math.min(UPNP_RETRY_MAX_DELAY_SECONDS,
      UPNP_RETRY_BASE_DELAY_SECONDS * backoffMultiplier)
  Map options = [data: [request: retryRequest], overwrite: true]
  logDebug("Scheduling UPnP retry guid=${request.guid} operation=${request.operation} sidKey=${request.sidKey} attempt=${request.attempts} delaySeconds=${delay} generation=${request.lifecycleGeneration}")
  switch(request.sidKey) {
    case 'avTransport': runIn(delay, 'retryUpnpAvTransport', options); break
    case 'renderingControl': runIn(delay, 'retryUpnpRenderingControl', options); break
    case 'zgt': runIn(delay, 'retryUpnpZgt', options); break
    case 'groupRenderingControl': runIn(delay, 'retryUpnpGroupRenderingControl', options); break
    case 'htControl': runIn(delay, 'retryUpnpHtControl', options); break
    case CONTENT_DIRECTORY_SUBSCRIPTION_KEY: runIn(delay, 'retryContentDirectorySubscription', options); break
    case 'alarmClock': runIn(delay, 'retryUpnpAlarmClock', options); break
  }
}
void retryUpnpAvTransport(Map data) { retryUpnpRequest(data) }
void retryUpnpRenderingControl(Map data) { retryUpnpRequest(data) }
void retryUpnpZgt(Map data) { retryUpnpRequest(data) }
void retryUpnpGroupRenderingControl(Map data) { retryUpnpRequest(data) }
void retryUpnpHtControl(Map data) { retryUpnpRequest(data) }
void retryContentDirectorySubscription(Map data) { retryUpnpRequest(data) }
void retryUpnpAlarmClock(Map data) { retryUpnpRequest(data) }

void retryUpnpRequest(Map data) {
  Map retry = data?.request as Map
  if(retry == null) { logDebug('Ignoring UPnP retry callback without request data'); return }
  Map entry = upnpRequestQueues.get(getDNI())
  if(entry == null) { logDebug("Ignoring UPnP retry guid=${retry.guid ?: 'none'}; no queue for dni=${getDNI()}"); return }
  synchronized(entry.lock) {
    if(entry.retired == true) {
      logDebug("Ignoring UPnP retry guid=${retry.guid ?: 'none'}; queue is retired generation=${entry.generation}")
      return
    }
    if((retry.lifecycleGeneration as Long) != (entry.generation as Long)) {
      logDebug("Ignoring stale UPnP retry after lifecycle change guid=${retry.guid}")
      return
    }
    setUpnpRetryPending(retry.sidKey as String, false)
    if(ZGT_OWNED_SID_KEYS.contains(retry.sidKey as String) && retry.operation != 'unsubscribe' && !isCatalogRefreshOwner()) {
      logDebug("Ignoring UPnP ${retry.operation} retry for ${retry.sidKey}; this player is not the elected subscriber")
      return
    }
    retry.guid = UUID.randomUUID().toString()
    retry.phase = 'queued'
    retry.dispatchedAt = null
    retry.deadlineAt = null
    (entry.queue as List<Map>).add(retry)
    logDebug("Accepted UPnP retry guid=${retry.guid} operation=${retry.operation} sidKey=${retry.sidKey} attempt=${retry.attempts} generation=${entry.generation} depth=${(entry.queue as List<Map>).size()}")
  }
  dispatchNextUpnpRequest(entry)
}

Object detachOwnedUpnpSocketLocked(Map entry, Map request) {
  if(entry.active?.guid != request.guid) { return null }
  Object socket = entry.socket
  entry.socket = null
  return socket
}
void closeDetachedUpnpSocket(Object socket, Map request) {
  if(socket != null) {
    try { socket.close() } catch(Exception e) { logDebug("Socket close failed guid=${request.guid}: ${e.message}") }
  }
}
void upnpSubscriptionWatchdog(Map data) {
  String guid = data?.guid as String
  Map entry = upnpRequestQueues.get(getDNI())
  if(entry == null) { return }
  Map request = null
  Object socket = null
  Boolean retryScheduled = false
  Boolean reportZgtLoss = false
  synchronized(entry.lock) {
    request = entry.active as Map
    if(request == null || request.guid != guid || request.phase == 'complete' || request.phase == 'expired') {
      logDebug("Ignoring stale UPnP watchdog guid=${guid} activeGuid=${request?.guid ?: 'none'} phase=${request?.phase ?: 'none'}")
      return
    }
    request.phase = 'expired'
    logDebug("UPnP watchdog expired guid=${guid} operation=${request.operation} sidKey=${request.sidKey} attempt=${request.attempts} generation=${request.lifecycleGeneration}")
    socket = detachOwnedUpnpSocketLocked(entry, request)
    if((request.attempts as Integer) < UPNP_REQUEST_MAX_ATTEMPTS) { retryScheduled = scheduleUpnpRetry(request) }
    if(request.operation != 'unsubscribe') {
      String sidKey = request.sidKey as String
      setUpnpRetryPending(sidKey, retryScheduled)
      if(!retryScheduled) {
        markUpnpServiceNeedsRecovery(sidKey)
        if(sidKey == 'zgt' && isCatalogRefreshOwner()) { reportZgtLoss = true }
      }
    }
  }
  closeDetachedUpnpSocket(socket, request)
  if(!retryScheduled) { completeStartupSubscription(request, false, true) }
  if(reportZgtLoss) { sendParentAppRequest('reportZgtSubscriptionLost') }
  reportSubscriptionEndpointFailure(request, 'timeout')
  synchronized(entry.lock) {
    if(entry.active?.guid == guid && request.phase == 'expired') { entry.active = null }
    else { return }
  }
  dispatchNextUpnpRequest(entry)
}

void reportSubscriptionEndpointFailure(Map request, String reason) {
  if(request.operation != 'unsubscribe') {
    reportEndpointFailure(request.endpointHost as String, "subscription ${request.sidKey} request=${request.guid} ${reason}")
  }
}

void reportEndpointFailure(String host, String reason) {
  if(!host) { logDebug("Endpoint failure not reported (no host): ${reason}"); return }
  logDebug("Reporting endpoint failure to the app: host=${host}, ${reason}")
  try {
    parent?.reportPlayerEndpointFailure(getDNI(), host, reason)
  } catch(Exception e) {
    logDebug("Could not report Sonos endpoint failure: ${e.message}")
  }
}

void reportTransportEndpointFailure(AsyncResponse response, Map data) {
  Integer status = response?.status
  if(status == null || status < 200 || status >= 300 || response.hasError()) {
    reportEndpointFailure(data?.endpointHost?.toString(), "transport ${data?.action ?: 'status'} HTTP ${status} request=${data?.transportCommandId}")
  }
}

GPathResult transportSoapReply(AsyncResponse response, String action) {
  if(response?.status != 200 || response.hasError() || !action) { return null }
  try {
    GPathResult envelope = new XmlSlurper().parseText(response.getData()?.toString() ?: '')
    GPathResult body = findDirectXmlChild(envelope, 'Body')
    return findDirectXmlChild(body, "${action}Response".toString())
  } catch(Exception e) {
    logDebug("Invalid UPnP ${action} response: ${e.message}")
    return null
  }
}

void socketStatus(String status) { logDebug("UPnP raw socket status (diagnostic only): ${status}") }

void invalidateUpnpRequestsForDevice() {
  String dni = getDNI()
  Map entry = getUpnpRequestQueue(dni)
  if(entry == null) { return }
  Object socket = null
  Map active = null
  synchronized(entry.lock) {
    Integer queuedCount = (entry.queue as List<Map>).size()
    String activeGuid = entry.active?.guid as String
    entry.generation = ((entry.generation ?: 0L) as Long) + 1L
    logDebug("Invalidated UPnP queue dni=${dni} generation=${entry.generation} previousActiveGuid=${activeGuid ?: 'none'} discardedQueued=${queuedCount}")
    unschedule('retryUpnpAvTransport')
    unschedule('retryUpnpRenderingControl')
    unschedule('retryUpnpZgt')
    unschedule('retryUpnpGroupRenderingControl')
    unschedule('retryUpnpHtControl')
    unschedule('retryContentDirectorySubscription')
    unschedule('retryUpnpAlarmClock')
    unschedule('repairMissingUpnpSubscriptions')
    getUpnpRetryPending().clear()
    getUpnpRecoveryNeeded().clear()
    active = entry.active as Map
    if(active != null) {
      active.phase = 'expired'
      socket = detachOwnedUpnpSocketLocked(entry, active)
      unschedule('upnpSubscriptionWatchdog')
    }
    (entry.queue as List<Map>).clear()
  }
  closeDetachedUpnpSocket(socket, active)
  synchronized(entry.lock) {
    if(active != null && entry.active?.guid == active.guid) { entry.active = null }
  }
}
void retireUpnpRequestsForDevice() {
  String dni = getDNI()
  Map entry = getUpnpRequestQueue(dni)
  if(entry == null) { return }
  Object socket = null
  Map active = null
  synchronized(entry.lock) {
    Integer queuedCount = (entry.queue as List<Map>).size()
    String activeGuid = entry.active?.guid as String
    entry.retired = true
    entry.generation = ((entry.generation ?: 0L) as Long) + 1L
    logDebug("Retired UPnP queue dni=${dni} generation=${entry.generation} previousActiveGuid=${activeGuid ?: 'none'} discardedQueued=${queuedCount}")
    unschedule('upnpSubscriptionWatchdog')
    unschedule('retryUpnpAvTransport')
    unschedule('retryUpnpRenderingControl')
    unschedule('retryUpnpZgt')
    unschedule('retryUpnpGroupRenderingControl')
    unschedule('retryUpnpHtControl')
    unschedule('retryContentDirectorySubscription')
    unschedule('retryUpnpAlarmClock')
    unschedule('repairMissingUpnpSubscriptions')
    getUpnpRetryPending().clear()
    active = entry.active as Map
    if(active != null) { active.phase = 'expired'; socket = detachOwnedUpnpSocketLocked(entry, active) }
    (entry.queue as List<Map>).clear()
  }
  closeDetachedUpnpSocket(socket, active)
  synchronized(entry.lock) {
    if(active != null && entry.active?.guid == active.guid) { entry.active = null }
  }
}

ConcurrentHashMap<String, Boolean> getUpnpStateFlagMap(String runtimeKey) {
  return (ConcurrentHashMap<String, Boolean>)runtimeState.computeIfAbsent(runtimeKey) {
    String key -> new ConcurrentHashMap<String, Boolean>()
  }
}

ConcurrentHashMap<String, Boolean> getUpnpRecoveryNeeded() {
  return getUpnpStateFlagMap(UPNP_RECOVERY_NEEDED_RUNTIME_KEY)
}

ConcurrentHashMap<String, Boolean> getUpnpRetryPending() {
  return getUpnpStateFlagMap(UPNP_RETRY_PENDING_RUNTIME_KEY)
}

ConcurrentHashMap<String, Boolean> getUpnpUnsupportedServices() {
  return getUpnpStateFlagMap(UPNP_UNSUPPORTED_RUNTIME_KEY)
}

void markUpnpServiceNeedsRecovery(String sidKey) {
  if(!sidKey) { return }
  getUpnpRecoveryNeeded().put(sidKey, Boolean.TRUE)
  // Clear expiry so any held SID fails subValid() and recovery issues a fresh SUBSCRIBE.
  clearSubscriptionExpiry(sidKey)
}

void clearUpnpRecoveryNeeded(String sidKey) {
  if(sidKey) { getUpnpRecoveryNeeded().remove(sidKey) }
}

void setUpnpRetryPending(String sidKey, Boolean pending) {
  if(!sidKey) { return }
  if(pending == true) { getUpnpRetryPending().put(sidKey, Boolean.TRUE) }
  else { getUpnpRetryPending().remove(sidKey) }
}

void markUpnpServiceUnsupported(String sidKey) {
  if(sidKey) { getUpnpUnsupportedServices().put(sidKey, Boolean.TRUE) }
}

void clearUpnpUnsupportedService(String sidKey) {
  if(sidKey) { getUpnpUnsupportedServices().remove(sidKey) }
}

List<String> expectedUpnpSidKeys() {
  List<String> expected = ['avTransport', 'renderingControl', 'groupRenderingControl']
  if(hasHTPlaybackCapability()) { expected.add('htControl') }
  if(isCatalogRefreshOwner()) {
    expected.addAll(['zgt', 'alarmClock', CONTENT_DIRECTORY_SUBSCRIPTION_KEY])
  }
  return expected
}

Boolean hasUpnpWorkForSidKey(String sidKey) {
  Map entry = getUpnpRequestQueue()
  if(entry == null || !sidKey) { return false }
  synchronized(entry.lock) {
    if((entry.active as Map)?.sidKey == sidKey) { return true }
    return (entry.queue as List<Map>).any { Map queued -> queued.sidKey == sidKey }
  }
}

List<String> recoverableUpnpSidKeys() {
  ConcurrentHashMap<String, Boolean> recovery = getUpnpRecoveryNeeded()
  ConcurrentHashMap<String, Boolean> retryPending = getUpnpRetryPending()
  ConcurrentHashMap<String, Boolean> unsupported = getUpnpUnsupportedServices()
  List<String> needed = []
  expectedUpnpSidKeys().each { String sidKey ->
    if(unsupported.get(sidKey) == Boolean.TRUE) { return }
    if(retryPending.get(sidKey) == Boolean.TRUE) { return }
    if(hasUpnpWorkForSidKey(sidKey)) { return }
    if(recovery.get(sidKey) == Boolean.TRUE || (hasSid(sidKey) && !subValid(sidKey))) {
      needed.add(sidKey)
    }
  }
  return needed
}

void subscribeToUpnpSidKey(String sidKey) {
  switch(sidKey) {
    case 'avTransport': subscribeToAVTransport(); break
    case 'renderingControl': subscribeToMrRcEvents(); break
    case 'groupRenderingControl': subscribeToMrGrcEvents(); break
    case 'htControl': subscribeToHtControlEvents(); break
    case 'zgt': subscribeToZgtEvents(); break
    case 'alarmClock': subscribeToAlarmClockEvents(); break
    case CONTENT_DIRECTORY_SUBSCRIPTION_KEY: subscribeToContentDirectory(); break
    default: break
  }
}

/** Recover UPnP subscriptions whose retry schedule exhausted or whose held lease expired without an active retry. */
void repairMissingUpnpSubscriptions() {
  if(runtimeState[WS_SHUTDOWN_KEY] == true || !playerSetUpThisLoad() ||
      !isWebsocketConnected() || runtimeState[ZGT_OFFLINE_REPORTED_RUNTIME_KEY] == true) {
    return
  }
  List<String> toRepair = recoverableUpnpSidKeys()
  if(toRepair.isEmpty()) { return }
  logInfo("Recovering ${toRepair.size()} UPnP subscription(s): ${toRepair.join(', ')}")
  toRepair.each { String sidKey -> subscribeToUpnpSidKey(sidKey) }
}

/**
 * After an unplanned WebSocket drop, renew every subscription this player should hold. A live lease is extended, a
 * forgotten one is answered 412 and re-subscribed by the existing recovery path, and a missing one is subscribed.
 */
void verifyUpnpLeasesAfterReconnect() {
  if(runtimeState[WS_SHUTDOWN_KEY] == true || !playerSetUpThisLoad() ||
      !isWebsocketConnected() || runtimeState[ZGT_OFFLINE_REPORTED_RUNTIME_KEY] == true) {
    return
  }
  ConcurrentHashMap<String, Boolean> retryPending = getUpnpRetryPending()
  ConcurrentHashMap<String, Boolean> unsupported = getUpnpUnsupportedServices()
  List<String> keys = expectedUpnpSidKeys().findAll { String sidKey ->
    unsupported.get(sidKey) != Boolean.TRUE && retryPending.get(sidKey) != Boolean.TRUE && !hasUpnpWorkForSidKey(sidKey)
  }
  if(keys.isEmpty()) { return }
  logInfo("Renewing ${keys.size()} UPnP subscription(s) after the WebSocket reconnected: ${keys.join(', ')}")
  keys.each { String sidKey -> renewUpnpSidKey(sidKey) }
}

/** Renew one subscription through its own resubscribe method, which keeps that service's ownership and startup gates. */
void renewUpnpSidKey(String sidKey) {
  switch(sidKey) {
    case 'avTransport': resubscribeToAVTransport(); break
    case 'renderingControl': resubscribeToMrRcEvents(); break
    case 'groupRenderingControl': resubscribeToMrGrcEvents(); break
    case 'htControl': resubscribeToHtControlEvents(); break
    case 'zgt': resubscribeToZgtEvents(); break
    case 'alarmClock': resubscribeToAlarmClockEvents(); break
    case CONTENT_DIRECTORY_SUBSCRIPTION_KEY: resubscribeToContentDirectory(); break
    default: break
  }
}

// Retained legacy schedule/callback names. Old HubAction responses carry no GUID
// and therefore cannot be allowed to mutate current subscription ownership.
void unlockSubscribeMutexAfterTimeout(String sid) { logDebug("Ignoring legacy UPnP fallback for ${sid}") }
void unlockAvTransportSubscribeMutexAfterTimeoutCallback() { logDebug('Ignoring legacy UPnP fallback callback') }
void unlockRenderingControlSubscribeMutexAfterTimeoutCallback() { logDebug('Ignoring legacy UPnP fallback callback') }
void unlockZgtSubscribeMutexAfterTimeoutCallback() { logDebug('Ignoring legacy UPnP fallback callback') }
void unlockSubscribeMutexAfterTimeoutCallback(Map data) { logDebug('Ignoring legacy UPnP fallback callback') }
void unlockUnsubscribeMutexAfterTimeout() { logDebug('Ignoring legacy UPnP fallback') }
void unlockUnsubscribeMutexAfterTimeoutCallback() { logDebug('Ignoring legacy UPnP fallback callback') }

@CompileStatic
void subscribeResubscribeGenericCallback(String sub, String resub, String subId, String domain, HubResponse response) {
  logDebug("Ignoring legacy HubAction subscription callback for ${domain}; no request GUID is available")
}

void upnpUnsubscribeCallbackGeneric(String subId, String domain, HubResponse response) {
  logDebug("Ignoring legacy HubAction unsubscribe callback for ${domain}; no request GUID is available")
}
// /////////////////////////////////////////////////////////////////////////////
// '/MediaRenderer/AVTransport/Event' //avTransport
// /////////////////////////////////////////////////////////////////////////////
@CompileStatic
void subscribeToAVTransport(String startupToken = null, String startupPhase = null) {
  String sub = 'subscribeToAVTransport'
  String subId = 'avTransport'
  String subPath = '/avt'
  String evtSub = MRAVT_EVENTS
  String callback = MRAVT_EVENTS_CALLBACK
  upnpSubscribeGeneric(sub, subId, subPath, callback, evtSub, startupToken, startupPhase)
}

@CompileStatic
void resubscribeToAVTransport() {
  // A renewal scheduled before this load has no SID to renew and would become a fresh SUBSCRIBE outside the
  // app's startup sequence. The full startup phase subscribes and schedules the next renewal itself.
  if(!playerSetUpThisLoad()) { return }
  String resub = 'resubscribeToAVTransport'
  String subId = 'avTransport'
  String subPath = '/avt'
  String evtSub = MRAVT_EVENTS
  String callback = MRAVT_EVENTS_CALLBACK
  upnpResubscribeGeneric(resub, subId, subPath, callback, evtSub)
}

@CompileStatic
void subscribeResubscribeToMrAvTCallback(HubResponse response) {
  String sub = 'subscribeToAVTransport'
  String resub = 'resubscribeToAVTransport'
  String subId = 'avTransport'
  String domain = MRAVT_EVENTS_DOMAIN
  subscribeResubscribeGenericCallback(sub, resub, subId, domain, response)
}

@CompileStatic
void unsubscribeFromAVTransport() {
  String unsub = 'unsubscribeFromAVTransport'
  String subId = 'avTransport'
  String resub = 'resubscribeToAVTransport'
  String evtSub = MRAVT_EVENTS
  String callback = MRAVT_EVENTS_UNSUB_CALLBACK
  upnpUnsubscribeGeneric(unsub, subId, resub, evtSub, callback)
}

@CompileStatic
void unsubscribeToMrAvTCallback(HubResponse response) {
  String subId = 'avTransport'
  String domain = MRAVT_EVENTS_DOMAIN
  upnpUnsubscribeCallbackGeneric(subId, domain, response)
}
// /////////////////////////////////////////////////////////////////////////////
// '/MediaRenderer/RenderingControl/Event' //renderingControl
// /////////////////////////////////////////////////////////////////////////////
@CompileStatic
void subscribeToMrRcEvents(String startupToken = null, String startupPhase = null) {
  String sub = 'subscribeToMrRcEvents'
  String subId = 'renderingControl'
  String subPath = '/mrc'
  String evtSub = MRRC_EVENTS
  String callback = MRRC_EVENTS_CALLBACK
  upnpSubscribeGeneric(sub, subId, subPath, callback, evtSub, startupToken, startupPhase)
}

@CompileStatic
void resubscribeToMrRcEvents() {
  if(!playerSetUpThisLoad()) { return }
  String resub = 'resubscribeToMrRcEvents'
  String subId = 'renderingControl'
  String subPath = '/mrc'
  String evtSub = MRRC_EVENTS
  String callback = MRRC_EVENTS_CALLBACK
  upnpResubscribeGeneric(resub, subId, subPath, callback, evtSub)
}

@CompileStatic
void subscribeResubscribeMrRcCallback(HubResponse response) {
  String sub = 'subscribeToMrRcEvents'
  String resub = 'resubscribeToMrRcEvents'
  String subId = 'renderingControl'
  String domain = MRRC_EVENTS_DOMAIN
  subscribeResubscribeGenericCallback(sub, resub, subId, domain, response)
}

@CompileStatic
void unsubscribeFromMrRcEvents() {
  String unsub = 'unsubscribeFromMrRcEvents'
  String subId = 'renderingControl'
  String resub = 'resubscribeToMrRcEvents'
  String evtSub = MRRC_EVENTS
  String callback = MRRC_EVENTS_UNSUB_CALLBACK
  upnpUnsubscribeGeneric(unsub, subId, resub, evtSub, callback)
}

@CompileStatic
void unsubscribeFromMrRcEventsCallback(HubResponse response) {
  String subId = 'renderingControl'
  String domain = MRRC_EVENTS_DOMAIN
  upnpUnsubscribeCallbackGeneric(subId, domain, response)
}

// /////////////////////////////////////////////////////////////////////////////
// '/MediaRenderer/GroupRenderingControl/Event' //groupRenderingControl
// /////////////////////////////////////////////////////////////////////////////
@CompileStatic
void subscribeToMrGrcEvents(String startupToken = null, String startupPhase = null) {
  upnpSubscribeGeneric('subscribeToMrGrcEvents', 'groupRenderingControl', '/mgrc', MRGRC_EVENTS_CALLBACK,
      MRGRC_EVENTS, startupToken, startupPhase)
}

@CompileStatic
void resubscribeToMrGrcEvents() {
  if(!playerSetUpThisLoad()) { return }
  upnpResubscribeGeneric('resubscribeToMrGrcEvents', 'groupRenderingControl', '/mgrc', MRGRC_EVENTS_CALLBACK, MRGRC_EVENTS)
}

@CompileStatic
void subscribeResubscribeToMrGrcCallback(HubResponse response) {
  subscribeResubscribeGenericCallback('subscribeToMrGrcEvents', 'resubscribeToMrGrcEvents',
      'groupRenderingControl', MRGRC_EVENTS_DOMAIN, response)
}

@CompileStatic
void unsubscribeFromMrGrcEvents() {
  upnpUnsubscribeGeneric('unsubscribeFromMrGrcEvents', 'groupRenderingControl', 'resubscribeToMrGrcEvents',
      MRGRC_EVENTS, MRGRC_EVENTS_UNSUB_CALLBACK)
}

@CompileStatic
void unsubscribeFromMrGrcEventsCallback(HubResponse response) {
  upnpUnsubscribeCallbackGeneric('groupRenderingControl', MRGRC_EVENTS_DOMAIN, response)
}

// /////////////////////////////////////////////////////////////////////////////
// '/ZoneGroupTopology/Event' //zgt
// /////////////////////////////////////////////////////////////////////////////
@CompileStatic
void subscribeToZgtEvents(String startupToken = null, String startupPhase = null) {
  if(subValid('zgt')) {
    if(startupToken && startupPhase) { settleStartupWork(startupPhase, startupToken, 'subscribe:zgt', false) }
    return
  }
  countDiagnostic('zgtSubscribe')
  String sub = 'subscribeToZgtEvents'
  String subId = 'zgt'
  String subPath = '/zgt'
  String evtSub = ZGT_EVENTS
  String callback = ZGT_EVENTS_CALLBACK
  upnpSubscribeGeneric(sub, subId, subPath, callback, evtSub, startupToken, startupPhase)
}

// Entry point used by the parent app when a GROUP_STATUS_MOVED 499 arrives.

@CompileStatic
void resubscribeToZgtEvents() {
  if(!isCatalogRefreshOwner()) { return }
  String resub = 'resubscribeToZgtEvents'
  String subId = 'zgt'
  String subPath = '/zgt'
  String evtSub = ZGT_EVENTS
  String callback = ZGT_EVENTS_CALLBACK
  upnpResubscribeGeneric(resub, subId, subPath, callback, evtSub)
}

@CompileStatic
void subscribeResubscribeToZgtCallback(HubResponse response) {
  String sub = 'subscribeToZgtEvents'
  String resub = 'resubscribeToZgtEvents'
  String subId = 'zgt'
  String domain = ZGT_EVENTS_DOMAIN
  subscribeResubscribeGenericCallback(sub, resub, subId, domain, response)
}

@CompileStatic
void unsubscribeFromZgtEvents() {
  String unsub = 'unsubscribeFromZgtEvents'
  String subId = 'zgt'
  String resub = 'resubscribeToZgtEvents'
  String evtSub = ZGT_EVENTS
  String callback = ZGT_EVENTS_UNSUB_CALLBACK
  upnpUnsubscribeGeneric(unsub, subId, resub, evtSub, callback)
}

@CompileStatic
void unsubscribeFromZgtEventsCallback(HubResponse response) {
  String subId = 'zgt'
  String domain = ZGT_EVENTS_DOMAIN
  upnpUnsubscribeCallbackGeneric(subId, domain, response)
}
// /////////////////////////////////////////////////////////////////////////////
// '/AlarmClock/Event' //alarmClock
// /////////////////////////////////////////////////////////////////////////////
@CompileStatic
void subscribeToAlarmClockEvents(String startupToken = null, String startupPhase = null) {
  if(subValid('alarmClock')) {
    if(startupToken && startupPhase) { settleStartupWork(startupPhase, startupToken, 'subscribe:alarmClock', false) }
    return
  }
  upnpSubscribeGeneric('subscribeToAlarmClockEvents', 'alarmClock', '/alarmclock',
      ALARM_CLOCK_EVENTS_CALLBACK, ALARM_CLOCK_EVENTS, startupToken, startupPhase)
}

@CompileStatic
void resubscribeToAlarmClockEvents() {
  if(!isCatalogRefreshOwner()) { return }
  upnpResubscribeGeneric('resubscribeToAlarmClockEvents', 'alarmClock', '/alarmclock',
      ALARM_CLOCK_EVENTS_CALLBACK, ALARM_CLOCK_EVENTS)
}

@CompileStatic
void subscribeResubscribeToAlarmClockCallback(HubResponse response) {
  subscribeResubscribeGenericCallback('subscribeToAlarmClockEvents', 'resubscribeToAlarmClockEvents',
      'alarmClock', ALARM_CLOCK_EVENTS_DOMAIN, response)
}

@CompileStatic
void unsubscribeFromAlarmClockEvents() {
  upnpUnsubscribeGeneric('unsubscribeFromAlarmClockEvents', 'alarmClock', 'resubscribeToAlarmClockEvents',
      ALARM_CLOCK_EVENTS, ALARM_CLOCK_EVENTS_UNSUB_CALLBACK)
}

@CompileStatic
void unsubscribeFromAlarmClockEventsCallback(HubResponse response) {
  upnpUnsubscribeCallbackGeneric('alarmClock', ALARM_CLOCK_EVENTS_DOMAIN, response)
}
// /////////////////////////////////////////////////////////////////////////////
// '/HTControl/Event' //htControl
// /////////////////////////////////////////////////////////////////////////////
@CompileStatic
void subscribeToHtControlEvents(String startupToken = null, String startupPhase = null) {
  upnpSubscribeGeneric('subscribeToHtControlEvents', 'htControl', '/htcontrol',
      HTCONTROL_EVENTS_CALLBACK, HTCONTROL_EVENTS, startupToken, startupPhase)
}

@CompileStatic
void resubscribeToHtControlEvents() {
  if(!playerSetUpThisLoad()) { return }
  upnpResubscribeGeneric('resubscribeToHtControlEvents', 'htControl', '/htcontrol',
      HTCONTROL_EVENTS_CALLBACK, HTCONTROL_EVENTS)
}

@CompileStatic
void subscribeResubscribeToHtControlCallback(HubResponse response) {
  subscribeResubscribeGenericCallback('subscribeToHtControlEvents', 'resubscribeToHtControlEvents',
      'htControl', 'MediaRenderer/HTControl', response)
}

@CompileStatic
void unsubscribeFromHtControlEvents() {
  upnpUnsubscribeGeneric('unsubscribeFromHtControlEvents', 'htControl', 'resubscribeToHtControlEvents',
      HTCONTROL_EVENTS, HTCONTROL_EVENTS_UNSUB_CALLBACK)
}

@CompileStatic
void unsubscribeFromHtControlEventsCallback(HubResponse response) {
  upnpUnsubscribeCallbackGeneric('htControl', 'MediaRenderer/HTControl', response)
}
// /////////////////////////////////////////////////////////////////////////////
// '/MediaServer/ContentDirectory/Event' //contentDirectory
// /////////////////////////////////////////////////////////////////////////////
@CompileStatic
void subscribeToContentDirectory(String startupToken = null, String startupPhase = null) {
  if(!isCatalogRefreshOwner()) { return }
  if(subValid(CONTENT_DIRECTORY_SUBSCRIPTION_KEY)) {
    if(startupToken && startupPhase) {
      settleStartupWork(startupPhase, startupToken, "subscribe:${CONTENT_DIRECTORY_SUBSCRIPTION_KEY}".toString(), false)
    }
    return
  }
  upnpSubscribeGeneric('subscribeToContentDirectory', CONTENT_DIRECTORY_SUBSCRIPTION_KEY, '/contentdirectory',
      CONTENT_DIRECTORY_CALLBACK, CONTENT_DIRECTORY_EVENTS, startupToken, startupPhase)
}

@CompileStatic
void resubscribeToContentDirectory() {
  if(!isCatalogRefreshOwner()) { return }
  upnpResubscribeGeneric('resubscribeToContentDirectory', CONTENT_DIRECTORY_SUBSCRIPTION_KEY, '/contentdirectory',
      CONTENT_DIRECTORY_CALLBACK, CONTENT_DIRECTORY_EVENTS)
}

@CompileStatic
void unsubscribeFromContentDirectory() {
  upnpUnsubscribeGeneric('unsubscribeFromContentDirectory', CONTENT_DIRECTORY_SUBSCRIPTION_KEY, 'resubscribeToContentDirectory',
      CONTENT_DIRECTORY_EVENTS, CONTENT_DIRECTORY_UNSUB_CALLBACK)
}

@CompileStatic
void subscribeResubscribeToContentDirectoryCallback(HubResponse response) {
  subscribeResubscribeGenericCallback('subscribeToContentDirectory', 'resubscribeToContentDirectory',
      CONTENT_DIRECTORY_SUBSCRIPTION_KEY, 'MediaServer/ContentDirectory', response)
}

@CompileStatic
void unsubscribeContentDirectoryCallback(HubResponse response) {
  upnpUnsubscribeCallbackGeneric(CONTENT_DIRECTORY_SUBSCRIPTION_KEY, 'MediaServer/ContentDirectory', response)
}
// =============================================================================
// End UPnP Subscriptions and Resubscriptions
// =============================================================================


// =============================================================================
// Getters and Setters
// =============================================================================
String getLocalApiUrl(){
  String deviceIp = getDeviceIpForUrl()
  if(!deviceIp) { return null }
  return "https://${deviceIp}:1443/api/v1/"
}
String getLocalUpnpHost(){
  String deviceIp = getDeviceIpForUrl()
  if(!deviceIp) { return null }
  return "${deviceIp}:1400"
}
String getLocalUpnpUrl(){
  String deviceIp = getDeviceIpForUrl()
  if(!deviceIp) { return null }
  return "http://${deviceIp}:1400"
}
String getLocalWsUrl(){
  String deviceIp = getDeviceIpForUrl()
  if(!deviceIp) { return null }
  return "wss://${deviceIp}:1443/websocket/api"
}
String getDeviceIpForUrl() {
  return formatDeviceIpForUrl(getDeviceIp())
}
String formatDeviceIpForUrl(String deviceIp) {
  String normalized = deviceIp?.trim()
  if(!normalized) { return null }
  if(normalized.startsWith('[') && normalized.endsWith(']')) { return normalized }
  return normalized.count(':') > 1 ? "[${normalized}]" : normalized
}

List<String> getLocalApiUrlSecondaries(){
  List<String> secondaryDeviceIps = getSecondaryDeviceIps()
  return secondaryDeviceIps.collect { String ip ->
    String host = formatDeviceIpForUrl(ip)
    return host ? "https://${host}:1443/api/v1/" : null
  }.findAll { String url -> url != null }
}
List<String> getLocalUpnpHostSecondaries(){
  List<String> secondaryDeviceIps = getSecondaryDeviceIps()
  return secondaryDeviceIps.collect { String ip ->
    String host = formatDeviceIpForUrl(ip)
    return host ? "${host}:1400" : null
  }.findAll { String host -> host != null }
}
List<String> getLocalUpnpUrlSecondaries(){
  List<String> secondaryDeviceIps = getSecondaryDeviceIps()
  return secondaryDeviceIps.collect { String ip ->
    String host = formatDeviceIpForUrl(ip)
    return host ? "http://${host}:1400" : null
  }.findAll { String url -> url != null }
}

String getRightChannelRincon() {
  return getDeviceDataValue('rightChannelId')
}
void setRightChannelRincon(String rincon) {
  List<String> secondaryIds = getSecondaryIds()
  String companionId = rincon
  if(companionId == getId()) {
    companionId = secondaryIds.size() == 1 ? secondaryIds[0] : null
  }
  Integer secondaryIndex = secondaryIds.indexOf(companionId)
  List<String> secondaryIps = getSecondaryDeviceIps()
  if(!companionId || secondaryIndex < 0 || secondaryIndex >= secondaryIps.size() || !secondaryIps[secondaryIndex]) {
    // Do not retain a stale endpoint when pairing information is incomplete.
    device.removeDataValue('rightChannelId')
    device.removeDataValue('rightChannelDeviceIp')
    return
  }
  setDeviceDataValue('rightChannelId', companionId)
  setRightChannelDeviceIp(secondaryIps[secondaryIndex])
}

/** Select the other front channel, regardless of which speaker owns the player. */
@CompileStatic
static String selectStereoCompanionId(List<Map> members, String playerId) {
  if(members == null || !playerId) { return null }
  Map ownMember = members.find { Map member -> member?.get('id') == playerId }
  List ownChannels = ownMember?.get('channelMap') instanceof List ? (List)ownMember.get('channelMap') : []
  String opposite = ownChannels.contains('LF') ? 'RF' : (ownChannels.contains('RF') ? 'LF' : null)
  if(opposite == null) { return null }
  Map companion = members.find { Map member ->
    Object channels = member?.get('channelMap')
    member?.get('id') != playerId && channels instanceof List && ((List)channels).contains(opposite)
  }
  return companion?.get('id')?.toString()
}

String getRightChannelDeviceIp() {
  return getDeviceDataValue('rightChannelDeviceIp')
}
void setRightChannelDeviceIp(String ipAddress) {
  setDeviceDataValue('rightChannelDeviceIp', ipAddress)
}

String getHouseholdId(){
  return getDeviceDataValue('householdId')
}
void setHouseholdId(String householdId) {
  setDeviceDataValue('householdId', householdId)
}

@CompileStatic
Long getLastInboundMrRcEventEpoch() {
  Long ts = eventTimestamps.get("${getDeviceDNI()}-lastMrRcEvent" as String)
  return ts != null ? ts : 0L
}
@CompileStatic
void setLastInboundMrRcEvent() {
  eventTimestamps.put("${getDeviceDNI()}-lastMrRcEvent" as String, Instant.now().getEpochSecond())
}
@CompileStatic
Boolean lastMrRcEventWithin(Long seconds) {
  Long now = Instant.now().getEpochSecond()
  Long last = getLastInboundMrRcEventEpoch()
  logDebug("lastMrRcEvent Now: ${now} - last message: ${last}, difference: ${now - last}")
  return (now - last) < seconds
}

@CompileStatic
Long getLastInboundMrGrcEventEpoch() {
  Long ts = eventTimestamps.get("${getDeviceDNI()}-lastMrGrcEvent" as String)
  return ts != null ? ts : 0L
}

@CompileStatic
void setLastInboundMrGrcEvent() {
  eventTimestamps.put("${getDeviceDNI()}-lastMrGrcEvent" as String, Instant.now().getEpochSecond())
}

@CompileStatic
Long getLastInboundZgtEventEpoch() {
  Long ts = eventTimestamps.get("${getDeviceDNI()}-lastZgtEvent" as String)
  return ts != null ? ts : 0L
}
@CompileStatic
void setLastInboundZgtEvent() {
  eventTimestamps.put("${getDeviceDNI()}-lastZgtEvent" as String, Instant.now().getEpochSecond())
}
@CompileStatic
Boolean lastZgtEventWithin(Integer seconds) {
  Long now = Instant.now().getEpochSecond()
  Long last = getLastInboundZgtEventEpoch()
  logDebug("lastZgtEvent Now: ${now} - last message: ${last}, difference: ${now - last}")
  return (now - last) < seconds
}

@CompileStatic
Long getLastInboundHtControlEventEpoch() {
  Long ts = eventTimestamps.get("${getDeviceDNI()}-lastHtControlEvent" as String)
  return ts != null ? ts : 0L
}
@CompileStatic
void setLastInboundHtControlEvent() {
  eventTimestamps.put("${getDeviceDNI()}-lastHtControlEvent" as String, Instant.now().getEpochSecond())
}
@CompileStatic
Boolean lastMrGrcEventWithin(Integer seconds) {
  Long now = Instant.now().getEpochSecond()
  Long last = getLastInboundMrGrcEventEpoch()
  logDebug("lastMrGrcEvent Now: ${now} - last message: ${last}, difference: ${now - last}")
  return (now - last) < seconds
}

@CompileStatic
Long getLastWebsocketEventEpoch() {
  Long ts = eventTimestamps.get("${getDeviceDNI()}-lastWebsocketEvent" as String)
  return ts != null ? ts : 0L
}
@CompileStatic
void setLastWebsocketEvent() {
  eventTimestamps.put("${getDeviceDNI()}-lastWebsocketEvent" as String, Instant.now().getEpochSecond())
}
@CompileStatic
Boolean lastWebsocketEventWithin(Integer seconds) {
  Long now = Instant.now().getEpochSecond()
  Long last = getLastWebsocketEventEpoch()
  logDebug("lastWebsocketEvent Now: ${now} - last message: ${last}, difference: ${now - last}")
  return (now - last) < seconds
}

// Favorites/playlists WS delegate helpers — only one player per household subscribes
// NOTE: checkIsFavPlaylistDelegate() has a side effect — claims the delegate slot on first call.
// For read-only checks use: favPlaylistDelegate.get(getHouseholdId()) == device.getDeviceNetworkId()
// IMPORTANT: This method must NOT be named isFavPlaylistDelegate() because Groovy's MOP treats
// isFoo() as the Boolean getter for property "foo", conflicting with the @Field static
// ConcurrentHashMap named "favPlaylistDelegate" and causing ClassCastException.
Boolean checkIsFavPlaylistDelegate() {
  String householdId = getHouseholdId()
  if(!householdId) {
    logWarn('checkIsFavPlaylistDelegate: householdId not yet set, acting as delegate (expected on fresh install only)')
    return true
  }
  String myDni = this.device?.getDeviceNetworkId()
  if(!myDni) { return false }
  // Fast path: already registered as delegate
  String current = favPlaylistDelegate.get(householdId)
  if(current == myDni) { return true }
  // Attempt to claim the delegate slot (atomic, only succeeds if unclaimed)
  String claimed = favPlaylistDelegate.putIfAbsent(householdId, myDni)
  return claimed == null
}

void releaseFavPlaylistDelegate() {
  String householdId = getHouseholdId()
  if(!householdId) { return }
  String myDni = this.device?.getDeviceNetworkId()
  if(myDni) { favPlaylistDelegate.remove(householdId, myDni) }
}

// Track whether the inbound audioClip status subscription is active.

String getWsSubscriptionValue(String namespace) {
  String key = "${this.device?.getDeviceNetworkId()}-WS-${namespace}".toString()
  return wsSubscriptionStatus.getOrDefault(key, 'Unsubscribed')
}
void setWsSubscriptionValue(String namespace, String value) {
  String key = "${this.device?.getDeviceNetworkId()}-WS-${namespace}".toString()
  wsSubscriptionStatus.put(key, value)
}
void clearWsSubscriptionStatus() {
  String prefix = "${this.device?.getDeviceNetworkId()}-WS-"
  wsSubscriptionStatus.keySet().removeAll { String k -> k.startsWith(prefix) }
}

void sendChildEvent(ChildDeviceWrapper child, String name, Object value) {
  if(child == null || !name || value == null) { return }
  child.sendEvent(name: name, value: value)
}

Object getChildCurrentStateValue(DeviceWrapper child, String name, Boolean skipCache = false) {
  if(child != null) {child.currentValue(name, skipCache)}
}

String getChildDeviceDataValue(DeviceWrapper child, String name) {
  if(child != null) { return child.getDataValue(name) }
}

String getDeviceDNI() { return this.device.getDeviceNetworkId() }

Object getAtomicStateValue(String name) {
  return runtimeState[name]
}

void setAtomicStateValue(String name, Object value) {
  if(value == null) { runtimeState.remove(name) }
  else { runtimeState[name] = value }
}

@CompileStatic
String getId() { return getDeviceDataValue('id')
}
@CompileStatic
void setId(String id) { setDeviceDataValue('id', id)
}
List<String> getSecondaryIds() {
  return splitTokens(getDeviceDataValue('secondaryIds')?.toString(), ',')
}
void setSecondaryIds(List<String> ids) {
  setDeviceDataValue('secondaryIds', ids.join(','))
}
Boolean hasSecondaries() {
  String ids = getDeviceDataValue('secondaryIds')
  return ids != null && ids.size() > 0
}
String getRightChannelId() {
  return getDeviceDataValue('rightChannelId')
}

String getDeviceIp() {
  return getDeviceDataValue('deviceIp')
}
void setDeviceIp(String ipAddress) {
  setDeviceDataValue('deviceIp', ipAddress)
}
List<String> getSecondaryDeviceIps() {
  String addresses = getDeviceDataValue('secondaryDeviceIps')?.toString()
  return addresses ? addresses.split(',', -1).toList() : []
}
void setSecondaryDeviceIps(List<String> ipAddresses) {
  setDeviceDataValue('secondaryDeviceIps', ipAddresses.join(','))
}

String getGroupId() {
  return this.device.currentValue('groupId', true)?.toString() ?: getDeviceDataValue('groupId')
}

Boolean getIsGrouped() {
  return this.device.currentValue('isGrouped') == 'on'
}

String getGroupCoordinatorId() {
  return this.device.currentValue('groupCoordinatorId', true)?.toString()
}

Boolean getIsGroupCoordinator() {
  return this.device.currentValue('isGroupCoordinator', true)?.toString() == 'on'
}

Boolean isGroupedAndCoordinator() {
  return this.device.currentValue('isGrouped', true) == 'on' && getIsGroupCoordinator()
}

Boolean isGroupedAndNotCoordinator() {
  return this.device.currentValue('isGrouped', true) == 'on' && getIsGroupCoordinator() == false
}

List<String> getGroupPlayerIds() {
  String currentIds = this.device.currentValue('groupPlayerIds', true)?.toString()
  return splitTokens(currentIds, ',')
}

List<String> getGroupFollowerRincons() {
  return getGroupPlayerIds() - [getId()]
}

List<String> getGroupFollowerDNIs() {
  return getGroupFollowerRincons().collect{ splitTokens(it, '_')[1][0..-6] }
}

@CompileStatic
String getDNIFromRincon(String rincon) {
  return splitTokens(rincon, '_')[1][0..-6]
}

@CompileStatic
String getAlbumArtURI() {
  return this.device.currentValue('albumArtURI',true)
}

@CompileStatic
String normalizeTransportStatus(String transportState) {
  if(transportState == null) { return null }
  String normalizedState = transportState.trim().toUpperCase(Locale.US)
  if(normalizedState == 'PLAYING') { return 'playing' }
  if(normalizedState == 'PAUSED_PLAYBACK') { return 'paused' }
  if(normalizedState == 'STOPPED' || normalizedState == 'NO_MEDIA_PRESENT') { return 'stopped' }
  return null
}

@CompileStatic
void setStatusTransportStatus(String transportState, String source = 'transport status update') {
  if(StringUtils.isBlank(transportState)) {
    logWarn("Ignoring empty Sonos TransportState from ${source}")
    return
  }
  String normalizedState = transportState.trim().toUpperCase(Locale.US)
  if(normalizedState == 'TRANSITIONING') {
    logDebug("Ignoring transient Sonos TransportState=TRANSITIONING from ${source}; preserving ${this.device.currentValue('transportStatus') ?: 'unknown'}")
    return
  }
  String status = normalizeTransportStatus(transportState)
  if(status == null) {
    logWarn("Ignoring unsupported Sonos TransportState='${transportState}' from ${source}")
    return
  }
  if(!(status != this.device.currentValue('status')) &&
      !(status != this.device.currentValue('transportStatus'))) { return }
  if(status != null) { device.sendEvent(name: 'status', value: status) }
  if(status != null) { device.sendEvent(name: 'transportStatus', value: status) }
  // Queue for batched group device update
}
Integer getPlayerVolume() {
  return (this.device.currentValue('volume') as Integer) ?: 0
}
Boolean getIsMuted() {
  return getMuteState() == 'muted'
}
String getMuteState() {
  return this.device.currentValue('mute')
}


String getCurrentRepeatOneMode() { return this.device.currentValue('currentRepeatOneMode') }
String getCurrentRepeatAllMode() { return this.device.currentValue('currentRepeatAllMode') }
String getCurrentShuffleMode() { return this.device.currentValue('currentShuffleMode') }

@CompileStatic
void setCurrentTrackDuration(String currentTrackDuration){
  if((currentTrackDuration != getCurrentTrackDuration())) {
    if(currentTrackDuration != null) { device.sendEvent(name: 'currentTrackDuration', value: currentTrackDuration) }
  }
  // Queue for batched group device update
}
String getCurrentTrackDuration() { return this.device.currentValue('currentTrackDuration') }

void setTrackPosition(Long positionSeconds, Long updatedAt) {
  if(positionSeconds == null || updatedAt == null) { return }
  if(getEnableTrackPositionUpdates()) {
    if(positionSeconds != null) { device.sendEvent(name: 'trackPosition', value: positionSeconds) }
    if(updatedAt != null) { device.sendEvent(name: 'trackPositionUpdated', value: updatedAt) }
  }
  // Keep group devices independent: their own preference decides whether they
  // apply these coordinator updates, even when this player suppresses its event.
}

Long getTrackPosition() { return this.device.currentValue('trackPosition') as Long }
Long getTrackPositionUpdated() { return this.device.currentValue('trackPositionUpdated') as Long }

@CompileStatic
void setCurrentArtistName(String currentArtistName) {
  String value = currentArtistName ?: 'Not Available'
  if((value != getCurrentArtistName())) {
    if(value != null) { device.sendEvent(name: 'currentArtistName', value: value) }
  }
  // Queue for batched group device update
}
String getCurrentArtistName() { return this.device.currentValue('currentArtistName') }

@CompileStatic
void setCurrentAlbumName(String currentAlbumName) {
  String value = currentAlbumName ?: 'Not Available'
  if((value != getCurrentAlbumName())) {
    if(value != null) { device.sendEvent(name: 'currentAlbumName', value: value) }
  }
  // Queue for batched group device update
}
String getCurrentAlbumName() { return this.device.currentValue('currentAlbumName') }

@CompileStatic
void setCurrentTrackName(String currentTrackName) {
  String value = currentTrackName ?: 'Not Available'
  if((value != getCurrentTrackName())) {
    if(value != null) { device.sendEvent(name: 'currentTrackName', value: value) }
  }
  // Queue for batched group device update
}
String getCurrentTrackName() { return this.device.currentValue('currentTrackName') }

@CompileStatic
void setCurrentTrackNumber(Integer currentTrackNumber) {
  Integer value = currentTrackNumber ?: 0
  if((value != getCurrentTrackNumber())) {
    if(value != null) { device.sendEvent(name: 'currentTrackNumber', value: value) }
  }
  // Queue for batched group device update
  observeTransportTrackNumber(value)
}
Integer getCurrentTrackNumber() { return this.device.currentValue('currentTrackNumber') }

void observeTransportTrackNumber(Integer currentTrackNumber) {
  synchronized(getRuntimeState()) {
    Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
        ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
    if(active == null || !(active.command in ['skipToNextTrack', 'skipToPreviousTrack'])) { return }
    Map baseline = active.baseline instanceof Map ? (Map)active.baseline : [:]
    Integer previous = baseline.trackNumber != null ? (baseline.trackNumber as Integer) : null
    if(previous != null && currentTrackNumber != null && previous != currentTrackNumber) {
      finishTransportCommand(active, true, "confirmed by track number ${previous} -> ${currentTrackNumber}")
    }
  }
}

@CompileStatic
void setTrackDescription(String trackDescription) {
  String prevTrackDescription = getTrackDescription()
  Boolean changed = (trackDescription != prevTrackDescription)
  if(changed) {
    if(trackDescription != null) { device.sendEvent(name: 'trackDescription', value: trackDescription) }
  }
  // Queue for batched group device update

}
String getTrackDescription() { return this.device.currentValue('trackDescription') }

@CompileStatic
void setNextArtistName(String nextArtistName) {
  String value = nextArtistName ?: 'Not Available'
  if(!(value != getNextArtistName())) { return }
  if(value != null) { device.sendEvent(name: 'nextArtistName', value: value) }
  // Queue for batched group device update
}
String getNextArtistName() { return this.device.currentValue('nextArtistName') }

@CompileStatic
void setNextAlbumName(String nextAlbumName) {
  String value = nextAlbumName ?: 'Not Available'
  if(!(value != getNextAlbumName())) { return }
  if(value != null) { device.sendEvent(name: 'nextAlbumName', value: value) }
  // Queue for batched group device update
}
String getNextAlbumName() { return this.device.currentValue('nextAlbumName') }

@CompileStatic
void setNextTrackName(String nextTrackName) {
  String value = nextTrackName ?: 'Not Available'
  if(!(value != getNextTrackName())) { return }
  if(value != null) { device.sendEvent(name: 'nextTrackName', value: value) }
  // Queue for batched group device update
}
String getNextTrackName() { return this.device.currentValue('nextTrackName') }

@CompileStatic
void setNextTrackAlbumArtURI(String nextTrackAlbumArtURI, Boolean isPlayingLocalTrack) {
  String rawUri = isPlayingLocalTrack || !nextTrackAlbumArtURI ? 'Not Available' : nextTrackAlbumArtURI
  if(!(rawUri != getNextTrackAlbumArtURI())) { return }
  if(rawUri != null) { device.sendEvent(name: 'nextTrackAlbumArtURI', value: rawUri) }
  // Queue for batched group device update
}
String getNextTrackAlbumArtURI() { return this.device.currentValue('nextTrackAlbumArtURI') }

/** The in-memory status is authoritative so a value persisted before a reboot can never look open. */
@CompileStatic
Boolean isWebsocketConnected() { return getWebSocketStatus() == 'open' }

@CompileStatic
String getWebSocketStatus() {
  Object status = getRuntimeState().get(WS_STATUS_KEY)
  return status != null ? status.toString() : 'closed'
}

/**
 * Record a status transition atomically. The device data value is only a display mirror for the app.
 * 'connecting' keeps the connect-pending flag set; every other status clears it.
 */
void setWebSocketStatus(String status) { applyWebSocketStatus(status, null) }

/**
 * Apply a status transition only while the current status equals requiredCurrent (null means always).
 * Timeout paths pass 'connecting' so they cannot overwrite an open callback that won the race.
 */
Boolean applyWebSocketStatus(String status, String requiredCurrent) {
  String previousStatus
  synchronized(getRuntimeState()) {
    previousStatus = getWebSocketStatus()
    if(requiredCurrent != null && previousStatus != requiredCurrent) { return false }
    runtimeState[WS_STATUS_KEY] = status
    if(status == 'connecting') { runtimeState[WS_CONNECT_PENDING_STATE_KEY] = true }
    else { runtimeState.remove(WS_CONNECT_PENDING_STATE_KEY) }
  }
  logDebug("Primary WebSocket status transition: previous=${previousStatus}, next=${status}")
  if(status == 'open') {
    // Re-establish the audioClip status subscription after reconnecting.
    subscribeToAudioClip()
  }
  else if(status != 'connecting') {
    releaseFavPlaylistDelegate()
    clearWsSubscriptionStatus()
  }
  if(runtimeState[STARTUP_PREPARING_RUNTIME_KEY] != true) {
    String startupToken = runtimeState[STARTUP_TOKEN_RUNTIME_KEY]?.toString()
    if(status == 'open') {
      settleStartupWork('full', startupToken, 'websocket', false)
    } else if(status in ['closed', 'connect timed out', 'unknown']) {
      settleStartupWork('full', startupToken, 'websocket', true)
    }
  }
  return true
}

/** Atomically claim the right to open a connection; false when one is open or in flight. */
Boolean claimWebSocketConnect() {
  Boolean claimed = false
  synchronized(getRuntimeState()) {
    // Only initialization clears the shutdown flag, so a retry that raced uninstall can never reopen the socket.
    if(runtimeState[WS_SHUTDOWN_KEY] != true && !isWebsocketConnected() &&
        runtimeState[WS_CONNECT_PENDING_STATE_KEY] != true) {
      runtimeState[WS_STATUS_KEY] = 'connecting'
      runtimeState[WS_CONNECT_PENDING_STATE_KEY] = true
      claimed = true
    }
  }
  return claimed
}


/** Queue latest group-facing values behind a fixed maximum-wait drain. */
@CompileStatic
Boolean isGroupedFollowerForPlayback() {
  return getGroupPlayerIds().size() > 1 && !getIsGroupCoordinator()
}

void publishGroupAnnouncementProgressToParent(Map payload) {
  if(payload == null || payload.isEmpty() || parent == null) { return }
  Map stamped = stampParentPayload(new LinkedHashMap(payload))
  String dni = device.getDeviceNetworkId()
  stamped.put('playerDni', dni)
  try {
    timedParentCall('groupAnnouncementProgress') { parent.groupAnnouncementProgress(stamped.correlationId?.toString(), stamped.phase?.toString(), stamped, dni) }
  } catch(Exception e) {
    logWarn("Could not send announcement progress to parent: ${e.message}")
  }
}



ConcurrentHashMap<String, LinkedHashMap> getFavoritesMap() {
  return catalogEntries(favoritesMap)
}

/** Catalogs are shared by a household; a player without a household ID yet keeps its own. */
String catalogKey() {
  String householdId = getHouseholdId()
  return householdId ? householdId : "player:${getDeviceDNI()}".toString()
}

ConcurrentHashMap<String, LinkedHashMap> catalogEntries(ConcurrentHashMap<String, ConcurrentHashMap<String, LinkedHashMap>> catalogs) {
  String key = catalogKey()
  ConcurrentHashMap<String, LinkedHashMap> entries = catalogs.get(key)
  if(entries == null) {
    catalogs.putIfAbsent(key, new ConcurrentHashMap<String, LinkedHashMap>())
    entries = catalogs.get(key)
  }
  return entries
}

/** Run one change to a household catalog's state under the catalog lock and return its result. */
Object withCatalogState(String catalogType, Closure change) {
  String key = "${catalogKey()}:${catalogType}".toString()
  synchronized(catalogStates) {
    Map catalog = catalogStates.get(key)
    if(catalog == null) {
      catalog = [generation: 0L]
      catalogStates.put(key, catalog)
    }
    return change.call(catalog)
  }
}

@CompileStatic
static Boolean catalogStateLoaded(Map catalog) {
  return catalog.loadedGeneration != null && (Long)catalog.loadedGeneration == (Long)catalog.generation
}

@CompileStatic
static Boolean catalogClaimLive(Map catalog, Long nowMillis) {
  Map claim = (Map)catalog.claim
  return claim != null && (Long)claim.generation == (Long)catalog.generation &&
      nowMillis - (Long)claim.startedAt < CATALOG_BROWSE_CLAIM_TIMEOUT_MILLIS
}

/** Whether ContentDirectory update token candidate is older than current ("<RINCON>,<counter>" from one source). */
@CompileStatic
static Boolean isOlderCatalogToken(String candidate, String current) {
  if(candidate == null || current == null) { return false }
  Integer candidateComma = candidate.lastIndexOf(',')
  Integer currentComma = current.lastIndexOf(',')
  if(candidateComma < 0 || currentComma < 0) { return false }
  if(candidate.substring(0, candidateComma) != current.substring(0, currentComma)) { return false }
  String candidateCount = candidate.substring(candidateComma + 1)
  String currentCount = current.substring(currentComma + 1)
  if(!candidateCount.isLong() || !currentCount.isLong()) { return false }
  return Long.parseLong(candidateCount) < Long.parseLong(currentCount)
}

Boolean isCatalogLoaded(String catalogType) {
  return (Boolean)withCatalogState(catalogType) { Map catalog -> catalogStateLoaded(catalog) }
}

/**
 * Start a browse at the catalog's current generation. A shared browse claims the household's one load and
 * returns null while another player's load for this generation is still live; an unshared browse (a player
 * refreshing its own catalog child device) never claims.
 */
Long claimCatalogBrowse(String catalogType, String requestId, Boolean shared) {
  Long nowMillis = now()
  return (Long)withCatalogState(catalogType) { Map catalog ->
    if(!shared) { return (Long)catalog.generation }
    if(catalogClaimLive(catalog, nowMillis)) { return null }
    catalog.claim = [requestId: requestId, generation: catalog.generation, startedAt: nowMillis]
    return (Long)catalog.generation
  }
}

/**
 * Swap in a finished catalog in one step and mark it loaded, so readers never see a half-built catalog. A browse
 * started before the catalog was invalidated stores nothing: a late response cannot undo a newer refresh.
 */
Boolean storeCatalog(String catalogType, ConcurrentHashMap<String, LinkedHashMap> entries, Long generation,
    String requestId, String replacementId = null, List<String> orderedIds = null) {
  String key = catalogKey()
  Boolean stored = (Boolean)withCatalogState(catalogType) { Map catalog ->
    Map claim = (Map)catalog.claim
    if(claim != null && claim.requestId == requestId) { catalog.remove('claim') }
    if(generation == null || generation != (Long)catalog.generation) { return false }
    householdCatalogs(catalogType).put(key, entries)
    catalog.loadedGeneration = generation
    catalog.replacementId = replacementId ?: UUID.randomUUID().toString()
    if(orderedIds != null) { catalog.orderedIds = new ArrayList<String>(orderedIds) }
    catalog.remove('artRequestId')
    return true
  }
  if(stored) { removeDriverStateValue("${catalogType}BrowseFailedAt".toString()) }
  return stored
}

/** Drop a stale household catalog and advance its generation so the next transport update loads it again. */
void invalidateCatalog(String catalogType) {
  String key = catalogKey()
  withCatalogState(catalogType) { Map catalog -> invalidateCatalogState(catalogType, key, catalog) }
}

void invalidateCatalogState(String catalogType, String key, Map catalog) {
  catalog.generation = (Long)catalog.generation + 1L
  householdCatalogs(catalogType).put(key, new ConcurrentHashMap<String, LinkedHashMap>())
  catalog.replacementId = UUID.randomUUID().toString()
  catalog.remove('artRequestId')
}

/**
 * The household catalog map for one type. Closures must reach the static maps through this method: inside a
 * closure, favoritesMap and playlistsMap resolve to getFavoritesMap()/getPlaylistsMap(), one household's entries.
 */
ConcurrentHashMap<String, ConcurrentHashMap<String, LinkedHashMap>> householdCatalogs(String catalogType) {
  return catalogType == 'favorites' ? favoritesMap : playlistsMap
}

/**
 * Record a household's ContentDirectory update token. Only the first report of a newer token invalidates the
 * catalog; a repeated or older token (for example a late notification from another player) leaves it alone.
 */
Boolean advanceCatalogToken(String catalogType, String token) {
  String key = catalogKey()
  return (Boolean)withCatalogState(catalogType) { Map catalog ->
    String current = catalog.token?.toString()
    if(token == current || isOlderCatalogToken(token, current)) { return false }
    catalog.token = token
    invalidateCatalogState(catalogType, key, catalog)
    return true
  }
}

/** End a browse that could not finish; transport updates on this player wait CATALOG_BROWSE_RETRY_MILLIS. */
void recordCatalogBrowseFailure(String catalogType, String requestId) {
  removeDriverStateValue("${catalogType}BrowseRequestId".toString())
  removeDriverStateValue("${catalogType}BrowseItems".toString())
  setDriverStateValue("${catalogType}BrowseFailedAt".toString(), now())
  if(requestId == null) { return }
  withCatalogState(catalogType) { Map catalog ->
    Map claim = (Map)catalog.claim
    if(claim != null && claim.requestId == requestId) { catalog.remove('claim') }
  }
}

@CompileStatic
Map findFavoriteById(String favoriteId) {
  if(favoriteId == null || favoriteId == '') { return null }
  for(Map favorite : getFavoritesMap().values()) {
    if(favorite?.get('id')?.toString() == favoriteId) { return favorite }
  }
  return null
}

@CompileStatic
Boolean isAmazonMusicService(String serviceName) {
  return serviceName != null && serviceName.toLowerCase(Locale.ROOT).contains('amazon')
}

ConcurrentHashMap<String, LinkedHashMap> getPlaylistsMap() {
  return catalogEntries(playlistsMap)
}

@CompileStatic
List<String> getFavoriteIds() {
  List<String> ids = []
  for(Map favorite : getFavoritesMap().values()) {
    String id = favorite?.get('id')?.toString()
    if(id != null && id.trim() != '') { ids.add(id) }
  }
  return ids
}

@CompileStatic
List<String> getPlaylistIds() {
  List<String> ids = []
  for(Map playlist : getPlaylistsMap().values()) {
    String id = playlist?.get('id')?.toString()
    if(id != null && id.trim() != '') { ids.add(id) }
  }
  return ids
}

@CompileStatic
String selectRandomAvailableId(List<String> ids) {
  if(ids == null || ids.isEmpty()) { return null }
  return ids.get(rand.nextInt(ids.size()))
}

void queueRandomMediaLoad(String type) {
  List<String> pending = (List<String>)runtimeState.get('pendingRandomMediaLoads')
  if(pending == null) { pending = [] }
  Integer before = pending.size()
  pending.add(type)
  runtimeState.pendingRandomMediaLoads = pending
  // The list is shared and mutated in place without a lock; sizes that do not add up across lines show a lost or racing update.
  logDiagnostic("pendingRandomMediaLoads queued type=${type}, sizeBefore=${before}, sizeAfter=${pending.size()}, contents=${pending}")
}

void completePendingRandomMediaLoads(String type) {
  List<String> pending = (List<String>)runtimeState.get('pendingRandomMediaLoads')
  if(pending == null || !pending.contains(type)) { return }
  logDiagnostic("pendingRandomMediaLoads completing type=${type}, contents=${pending}")
  List<String> remaining = []
  pending.each { String pendingType ->
    if(pendingType == type) {
      String selectedId = selectRandomAvailableId(type == 'favorite' ? getFavoriteIds() : getPlaylistIds())
      if(selectedId != null) {
        if(type == 'favorite') { loadFavorite(selectedId) }
        else { loadPlaylist(selectedId) }
      } else {
        logWarn("Cannot randomly load ${type}: no available IDs were returned")
      }
    } else { remaining.add(pendingType) }
  }
  runtimeState.pendingRandomMediaLoads = remaining
}

void failPendingRandomMediaLoads(String type) {
  List<String> pending = (List<String>)runtimeState.get('pendingRandomMediaLoads')
  if(pending == null) { return }
  runtimeState.pendingRandomMediaLoads = pending.findAll { String pendingType -> pendingType != type }
  logWarn("Cannot randomly load ${type}: the available ID query failed")
}

// =============================================================================
// End Getters and Setters
// =============================================================================



// =============================================================================
// Websocket Connection and Initialization
// =============================================================================
void webSocketStatus(String message) {
  String text = message ?: ''
  logDebug("Primary WebSocket status callback received: message=${text}, currentStatus=${getWebSocketStatus()}")
  if(runtimeState[WS_SHUTDOWN_KEY] == true) {
    logDebug('Ignoring primary WebSocket callback after shutdown')
    return
  }
  if(text == 'status: open') {
    if(isWebsocketConnected() && runtimeState[WS_CONNECT_PENDING_STATE_KEY] != true) {
      logTrace('Ignoring duplicate primary WebSocket open callback')
      return
    }
    unschedule('websocketConnectWatchdog')
    unschedule('retryWebSocketConnection')
    runtimeState.websocketOpenedAt = (now() / 1000L) as Long
    // Only an unplanned drop sets this marker; startup and deliberate closes never do.
    Object droppedAt = runtimeState.remove(WS_DISCONNECTED_SINCE_KEY)
    runtimeState.remove(WS_RETRY_SCHEDULED_KEY)
    runtimeState.wsRetryCount = 0 // Reset retry counter on successful connection
    setWebSocketStatus('open')
    if(playerSetUpThisLoad()) {
      if(runtimeState.remove(ZGT_OFFLINE_REPORTED_RUNTIME_KEY) != null) { reevaluateZgtElection() }
      if(droppedAt != null) {
        // The speaker may have restarted while the socket was down and forgotten every subscription, so a held lease
        // that still looks valid proves nothing. Renew each one; the speaker answers 412 for a forgotten SID. The
        // delay is spread per device so six players reconnecting together do not renew in the same second.
        runIn(2 + Math.abs(device.deviceNetworkId.hashCode() % 8), 'verifyUpnpLeasesAfterReconnect', [overwrite: true])
      } else if(!recoverableUpnpSidKeys().isEmpty()) {
        runIn(2, 'repairMissingUpnpSubscriptions', [overwrite: true])
      }
    }
  }
  else if(text == 'status: closing') {
    if(isExpectedWebSocketClose()) {
      logDebug('Ignoring primary WebSocket closing callback after a deliberate close')
      return
    }
    if(runtimeState[WS_CONNECT_PENDING_STATE_KEY] == true) {
      // connect() replaces the prior transport. A closing callback can belong to that
      // transport while the replacement attempt is already in flight.
      logDebug('Ignoring primary WebSocket closing callback while replacement connection is pending')
      return
    }
    if(getWebSocketStatus() == 'closing') {
      logTrace('Ignoring duplicate primary WebSocket closing callback')
      return
    }
    setWebSocketStatus('closing')
    // The transport is going away; recover now instead of waiting for the health check.
    scheduleWebSocketReconnect()
  }
  else if(text.startsWith('failure:')) {
    if(isExpectedWebSocketClose()) {
      logDebug("Ignoring primary WebSocket failure callback after a deliberate close: ${text}")
      return
    }
    if(runtimeState[WS_CONNECT_PENDING_STATE_KEY] == true) {
      // Hubitat gives no socket identity, so a late failure from the replaced transport cannot be told
      // apart from this attempt's. The connect watchdog settles a genuine failure within seconds.
      logDebug("Ignoring primary WebSocket failure callback while connection is pending: ${text}")
      return
    }
    String detail = text.substring('failure:'.length()).trim()
    if(detail && detail != 'null') { logWarn("WebSocket failure: ${detail}") }
    setWebSocketStatus(detail == 'connect timed out' ? 'connect timed out' : 'closed')
    scheduleWebSocketReconnect()
  }
  else {
    setWebSocketStatus('unknown')
    logWarn("Websocket status: ${text}")
    scheduleWebSocketReconnect()
  }
}

void scheduleWebSocketReconnect() {
  Integer delaySeconds
  Integer retryCount
  // Callbacks run concurrently; the check-and-set of the scheduled flag and the retry counter must be atomic.
  synchronized(getRuntimeState()) {
    if(runtimeState[WS_SHUTDOWN_KEY] == true || isWebsocketConnected()) { return }
    if(runtimeState[WS_RETRY_SCHEDULED_KEY] == true) { return }
    if(runtimeState[WS_DISCONNECTED_SINCE_KEY] == null) { runtimeState[WS_DISCONNECTED_SINCE_KEY] = now() }

    Long disconnectedSince = runtimeState[WS_DISCONNECTED_SINCE_KEY] as Long
    Long elapsedSeconds = Math.max(0L, (now() - disconnectedSince).intdiv(1000L))
    delaySeconds = webSocketRetryIntervalSeconds(elapsedSeconds)
    retryCount = (runtimeState.wsRetryCount ?: 0) as Integer
    runtimeState.wsRetryCount = retryCount + 1
    runtimeState[WS_RETRY_SCHEDULED_KEY] = true
  }

  logDebug("WebSocket connection failed. Retry ${retryCount + 1} in ${delaySeconds} seconds...")
  runIn(delaySeconds, 'retryWebSocketConnection', [overwrite: true])
}

Integer webSocketRetryIntervalSeconds(Long elapsedSeconds) {
  Long elapsed = Math.max(0L, elapsedSeconds)
  Long stageEnd = 0L
  for(Integer index = 0; index < WS_BACKOFF_STAGE_SECONDS.size(); index++) {
    stageEnd += WS_BACKOFF_STAGE_SECONDS[index]
    if(elapsed < stageEnd) { return WS_BACKOFF_INTERVALS_SECONDS[index] }
  }
  return WS_BACKOFF_INTERVALS_SECONDS[WS_BACKOFF_INTERVALS_SECONDS.size() - 1]
}

void retryWebSocketConnection() {
  runtimeState.remove(WS_RETRY_SCHEDULED_KEY)
  if(runtimeState[WS_SHUTDOWN_KEY] == true) { return }
  if(!playerSetUpThisLoad()) {
    // A retry queued before this load (or by a close during preparation) waits for the app's startup sequence.
    logDebug('Skipping WebSocket reconnection; the app has not started this player since it loaded')
    return
  }
  logDebug("Attempting WebSocket reconnection...")
  wsConnect()
}

void wsConnect() {
  if(!claimWebSocketConnect()) {
    logTrace("Skipping primary WebSocket connect; status=${getWebSocketStatus()}, connectPending=${runtimeState[WS_CONNECT_PENDING_STATE_KEY] == true}")
    return
  }
  // From here the connect-pending guard covers a late callback from the closed transport.
  runtimeState.remove(WS_EXPECTED_CLOSE_UNTIL_KEY)
  String websocketUrl = getLocalWsUrl()
  if(!websocketUrl) {
    setWebSocketStatus('closed')
    logDebug('WebSocket URL is not configured; waiting for player configuration before connecting')
    return
  }
  Map headers = ['X-Sonos-Api-Key':'123e4567-e89b-12d3-a456-426655440000']
  try {
    logDebug("Requesting primary WebSocket connection; retryCount=${runtimeState.wsRetryCount ?: 0}")
    // Hubitat's native ping detects a half-open transport independently of application events.
    interfaces.webSocket.connect(websocketUrl, headers: headers,
        ignoreSSLIssues: true, pingInterval: WS_PING_INTERVAL_SECONDS)
    if(runtimeState[WS_SHUTDOWN_KEY] == true) {
      // Uninstall ran while this connect was in flight; close the socket it just opened.
      try { interfaces.webSocket.close() } catch(Exception ignored) { }
      return
    }
    runIn(WS_CONNECT_TIMEOUT_SECONDS, 'websocketConnectWatchdog', [overwrite: true])
    unschedule('retryWebSocketConnection')
    runtimeState.remove(WS_RETRY_SCHEDULED_KEY)
  } catch(Exception e) {
    setWebSocketStatus('closed')
    logWarn("WebSocket connect failed: ${e.message}")
    scheduleWebSocketReconnect()
  }
}

void websocketConnectWatchdog() {
  if(runtimeState[WS_CONNECT_PENDING_STATE_KEY] == true && !isWebsocketConnected()) {
    if(!applyWebSocketStatus('closed', 'connecting')) { return }
    logWarn('WebSocket connection attempt timed out; retrying.')
    scheduleWebSocketReconnect()
  }
}

void wsClose() {
  logDebug("Closing primary WebSocket; status=${getWebSocketStatus()}, connectPending=${runtimeState[WS_CONNECT_PENDING_STATE_KEY] == true}")
  runtimeState[WS_EXPECTED_CLOSE_UNTIL_KEY] = now() + WS_EXPECTED_CLOSE_WINDOW_MILLIS
  interfaces.webSocket.close()
}

/** True while the callbacks of a close this driver requested (initialization, shutdown) may still arrive. */
Boolean isExpectedWebSocketClose() {
  Long until = runtimeState[WS_EXPECTED_CLOSE_UNTIL_KEY] as Long
  return until != null && now() < until
}

/** Stop all reconnect work and close the socket; used when the device is removed. */
void shutdownWebSocket() {
  synchronized(getRuntimeState()) { runtimeState[WS_SHUTDOWN_KEY] = true }
  ['websocketHealthCheck', 'retryWebSocketConnection', 'websocketConnectWatchdog',
   'renewWebsocketConnection', 'repairMissingUpnpSubscriptions'].each { String job -> unschedule(job) }
  try { wsClose() }
  catch(Exception e) { logDebug("Could not close WebSocket during shutdown: ${e.message}") }
}

/** Forget backoff and obsolete jobs so a fresh initialization starts from a clean connection state. */
void resetWebSocketRecoveryState() {
  runtimeState.remove(WS_SHUTDOWN_KEY)
  runtimeState.remove(WS_DISCONNECTED_SINCE_KEY)
  runtimeState.remove(WS_RETRY_SCHEDULED_KEY)
  runtimeState.wsRetryCount = 0
  ['retryWebSocketConnection', 'websocketConnectWatchdog', 'renewWebsocketConnection'].each { String job ->
    unschedule(job)
  }
}

// =============================================================================
// End Websocket Connection and Initialization
// =============================================================================



// =============================================================================
// Websocket Subscriptions and polling
// =============================================================================

/** Only the elected (ZGT) player browses on startup or on a household catalog notification. */
Boolean isCatalogRefreshOwner() { return runtimeState[CATALOG_REFRESH_OWNER_RUNTIME_KEY] == true }

void refreshUpnpMediaCatalogs() {
  if(!isCatalogRefreshOwner()) { return }
  getFavorites()
  getPlaylists()
}

void handleContentDirectoryPayload(String xmlBody) {
  GPathResult root = new XmlSlurper().parseText(xmlBody)
  List<Map> events = []
  for(Object property : root.children()) {
    if(!(property instanceof GPathResult)) { continue }
    for(Object value : ((GPathResult)property).children()) {
      if(!(value instanceof GPathResult)) { continue }
      GPathResult node = (GPathResult)value
      String name = xmlLocalName(node)
      String valueText = node.text()?.toString()?.trim()
      if(name && valueText != null) { events << [name: name, value: valueText] }
    }
  }
  refreshCatalogOnNotification('favorites', events, 'FavoritesUpdateID', FAVORITES_UPDATE_TOKEN_KEY)
  refreshCatalogOnNotification('playlists', events, 'SavedQueuesUpdateID', PLAYLISTS_UPDATE_TOKEN_KEY)
}

/**
 * The household token decides whether the shared catalog is stale, so a late notification from one player
 * cannot erase a catalog another player already refreshed. Each player also tracks its own token: the elected
 * player loads the shared catalog, and a non-elected player with its own catalog child device refreshes that
 * device. Other players rely on the lazy load from the next transport update.
 */
void refreshCatalogOnNotification(String catalogType, List<Map> events, String eventName, String tokenKey) {
  String token = events.find { Map candidate -> candidate.name == eventName }?.value?.toString()
  if(token == null) { return }
  if(advanceCatalogToken(catalogType, token)) {
    logDebug("${eventName} is now ${token}; the household ${catalogType} catalog is stale")
  }
  if(!catalogUpdateNeeded(events, eventName, tokenKey)) { return }
  Boolean favorites = catalogType == 'favorites'
  if(isCatalogRefreshOwner()) {
    if(favorites) { getFavorites() } else { getPlaylists() }
    return
  }
  if(favorites && getCreateFavoritesChildDevice() && getFavoritesChild() != null) { browseFavorites(false) }
  if(!favorites && getCreatePlaylistChildDevice() && getPlaylistChild() != null) { browsePlaylists(false) }
}

/**
 * Whether a ContentDirectory notification means a catalog has to be loaded again. A notification repeating the
 * last token is not news. The first one after this player started tracking is loaded too: a browse that is in
 * flight or recent cannot be tied to the catalog version the token names, so it may predate an edit.
 */
Boolean catalogUpdateNeeded(List<Map> events, String eventName, String tokenKey) {
  Map event = events.find { Map candidate -> candidate.name == eventName }
  if(event == null) { return false }
  String token = event.value?.toString()
  String previous = runtimeState[tokenKey]?.toString()
  if(token == previous) {
    logDebug("${eventName} is unchanged (${token}); not loading the catalog again")
    return false
  }
  runtimeState[tokenKey] = token
  return true
}

void subscribeToAudioClip() {
  Map command = [namespace: 'audioClip', command: 'subscribe', playerId: getId()]
  String json = JsonOutput.toJson([command, [:]])
  logWebSocketSubscriptionPayload(json)
  try {
    interfaces.webSocket.sendMessage(json)
  } catch(Exception e) {
    setWsSubscriptionValue('audioClip', 'Unsubscribed')
    logWarn("Could not subscribe to audioClip status events: ${e.message}")
  }
}

@CompileStatic
void getPlaybackStatus() {
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) { logWarn('Cannot query playback status: local UPnP host is unavailable'); return }
  Map params = getSoapActionParams(host, AVTransport, 'GetTransportInfo')
  Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
      ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
  postAsyncHttp('transportStatusSoapCallback', params,
      [endpointHost: getDeviceIp(), transportCommandId: active?.statusQueryPending == true ? active.id : null,
       sequence: stampParentPayload([:]).sequence])
}

void transportStatusSoapCallback(AsyncResponse response, Map data = null) {
  reportTransportEndpointFailure(response, data)
  GPathResult reply = transportSoapReply(response, 'GetTransportInfo')
  String transportState = findDirectXmlChild(reply, 'CurrentTransportState')?.text()?.trim()
  if(response?.status == 200 && !response.hasError() && !transportState) {
    reportEndpointFailure(data?.endpointHost?.toString(), 'transport GetTransportInfo HTTP 200 without a valid SOAP reply')
  }
  String commandId = data?.transportCommandId?.toString()
  synchronized(getRuntimeState()) {
    Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
        ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
    if(commandId && (active == null || active.id?.toString() != commandId)) { return }
    if(data?.sequence != null && (data.sequence <= (runtimeState.avtFloor ?: -1L) ||
        data.sequence <= (runtimeState.avtFieldMarks?.get('transport:transportState') ?: -1L))) { return }
    if(response?.status != 200 || response.hasError()) {
      logWarn("UPnP playback-status query failed (HTTP ${response?.status}): ${response?.getErrorMessage()}")
      if(active != null && (!commandId || active.id?.toString() == commandId)) {
        active.statusQueryPending = false
        active.lastFailureReason = 'UPnP GetTransportInfo failed'
        scheduleTransportRetry(active.id?.toString())
      }
      return
    }
    try {
      if(!transportState) { throw new IllegalArgumentException('Missing GetTransportInfo response or CurrentTransportState') }
      String playbackState = transportState == 'PLAYING' ? 'PLAYBACK_STATE_PLAYING' :
          (transportState == 'PAUSED_PLAYBACK' ? 'PLAYBACK_STATE_PAUSED' :
          (transportState == 'STOPPED' ? 'PLAYBACK_STATE_IDLE' : 'PLAYBACK_STATE_BUFFERING'))
      runtimeState.playbackState = playbackState
      runtimeState.playbackStateObservedAt = now()
      if(data?.sequence != null) {
        recordTransportPlaybackSnapshot(orderedAvtFields('transport', [transportState: transportState], data.sequence as Long))
      }
      observeTransportPlaybackStatus([playbackState: playbackState, sequence: data?.sequence])
      scheduleTrackPositionQuery()
    } catch(Exception e) {
      logWarn("Could not parse UPnP playback-status response: ${e.message}")
      if(active != null && active.statusQueryPending == true) {
        active.statusQueryPending = false
        active.lastFailureReason = 'UPnP GetTransportInfo response could not be parsed'
        scheduleTransportRetry(active.id?.toString())
      }
    }
  }
}

// =============================================================================
// End Websocket Subscriptions and polling
// =============================================================================



// =============================================================================
// Websocket Commands
// =============================================================================
void enqueueTransportCommand(String command, Boolean announcementAutoPlay = false) {
  synchronized(getRuntimeState()) {
    if(!(command in ['play', 'pause', 'stop', 'skipToNextTrack', 'skipToPreviousTrack'])) { return }
    String intentGuid = recordStreamTransportIntent(command, !announcementAutoPlay)
    List<Map> queued = runtimeState[TRANSPORT_QUEUE_KEY] instanceof List
        ? new ArrayList<Map>((List<Map>)runtimeState[TRANSPORT_QUEUE_KEY])
        : new ArrayList<Map>()
    if(command in ['play', 'pause', 'stop']) {
      List<Map> retained = queued.findAll { Map item -> !(item.command in ['play', 'pause', 'stop']) }
      Integer replaced = queued.size() - retained.size()
      queued = new ArrayList<Map>(retained)
      if(replaced > 0) {
        logDebug("Transport command ${command} replaced ${replaced} queued play/pause/stop command(s)")
      }
    }
    if(queued.size() >= 32) {
      logWarn("Dropping transport command ${command}: command queue is full")
      return
    }
    Map item = [id: intentGuid, command: command]
    if(command in ['skipToNextTrack', 'skipToPreviousTrack']) {
      Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
          ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
      Map lastQueued = queued ? queued[queued.size() - 1] : null
      String replayId = null
      if(active != null && active.command in ['skipToNextTrack', 'skipToPreviousTrack']) {
        replayId = active.replayId?.toString()
      } else if(lastQueued != null && lastQueued.command in ['skipToNextTrack', 'skipToPreviousTrack']) {
        replayId = lastQueued.replayId?.toString()
      }
      item.replayId = replayId ?: UUID.randomUUID().toString()
    }
    queued.add(item)
    runtimeState[TRANSPORT_QUEUE_KEY] = queued
    logDebug("Queued transport command ${command} (${item.id}); pending=${queued.size()}")
    // Schedule the first drain once. Replacing this job for each subsequent
    // additive command lets a sustained skip stream postpone its own start.
    if(runtimeState[TRANSPORT_ACTIVE_KEY] == null && runtimeState[TRANSPORT_DRAIN_SCHEDULED_KEY] != true) {
      runtimeState[TRANSPORT_DRAIN_SCHEDULED_KEY] = true
      runIn(1, 'drainTransportCommandQueue', [overwrite: true])
    }
  }
}

void drainTransportCommandQueue() {
  Map active = null
  synchronized(getRuntimeState()) {
    runtimeState.remove(TRANSPORT_DRAIN_SCHEDULED_KEY)
    if(runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map) { return }
    List<Map> queued = runtimeState[TRANSPORT_QUEUE_KEY] instanceof List
        ? new ArrayList<Map>((List<Map>)runtimeState[TRANSPORT_QUEUE_KEY])
        : new ArrayList<Map>()
    if(queued.isEmpty()) { return }
    Map item = queued.remove(0)
    runtimeState[TRANSPORT_QUEUE_KEY] = queued
    Map baseline = runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY] instanceof Map
        ? new LinkedHashMap((Map)runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY])
        : [:]
    baseline.trackNumber = getCurrentTrackNumber()
    active = [id: item.id, command: item.command, replayId: item.replayId,
        attempts: 0, baseline: baseline,
        statusQueryPending: false]
    runtimeState[TRANSPORT_ACTIVE_KEY] = active
    // Hard deadline: whatever happens, the active slot is cleared so the queue cannot stay blocked.
    runIn(TRANSPORT_DEADLINE_SECONDS, 'transportCommandDeadline', [overwrite: true,
        data: [commandId: active.id]])
  }
  sendTransportCommandAttempt(active)
}

void transportCommandDeadline(Map data = [:]) {
  synchronized(getRuntimeState()) {
    Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
        ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
    if(active == null || active.id?.toString() != data?.commandId?.toString()) { return }
    String reason = active.lastFailureReason?.toString() ?:
        "no confirmation within ${TRANSPORT_DEADLINE_SECONDS} seconds"
    finishTransportCommand(active, false, "deadline reached; ${reason}")
  }
}

void scheduleTransportRetry(String commandId) {
  if(!commandId) { return }
  runIn(1, 'retryUnconfirmedTransportCommand', [overwrite: true, data: [commandId: commandId]])
}

void sendTransportCommandAttempt(Map active) {
  synchronized(getRuntimeState()) {
    if(active == null || runtimeState[TRANSPORT_ACTIVE_KEY]?.id != active.id) { return }
    String commandName = active.command as String
    String action = commandName == 'skipToNextTrack' ? 'Next' :
        (commandName == 'skipToPreviousTrack' ? 'Previous' : commandName.capitalize())
    String host = getLocalUpnpHostForGroupOperation()
    if(!host) {
      active.lastFailureReason = 'local UPnP host is unavailable'
      finishTransportCommand(active, false, active.lastFailureReason as String)
      return
    }
    Map params = getSoapActionParams(host, AVTransport, action)
    active.attempts = ((active.attempts ?: 0) as Integer) + 1
    active.statusQueryPending = false
    active.rejected = false
    active.sentAt = now()
    active.avtBoundary = stampParentPayload([:]).sequence
    String source = commandName == 'stop' ? getLastTransportPlaybackSnapshot()?.currentUri?.toString() : null
    Boolean tvStop = source?.startsWith('x-sonos-htastream:') == true
    logDebug("Sending UPnP transport command ${commandName} as ${action}, attempt ${active.attempts} (${active.id})")
    try {
      postSonosSoapAsync('transportCommandSoapCallback', params,
          [transportCommandId: active.id, action: action, command: commandName, endpointHost: getDeviceIp(),
           tvStop: tvStop])
      runIn(TRANSPORT_WATCHDOG_SECONDS, 'watchTransportCommand', [overwrite: true,
          data: [commandId: active.id]])
    } catch(Exception e) {
      active.lastFailureReason = "UPnP ${action} request could not be sent: ${e.message}"
      active.rejected = true
      retryUnconfirmedTransportCommand([commandId: active.id])
    }
  }
}

void transportCommandSoapCallback(AsyncResponse response, Map data = null) {
  String faultCode = response?.status == 500 ? upnpSoapErrorCode(response) : null
  Boolean unsupportedTvStop = data?.tvStop == true && faultCode == '701'
  // A permanent UPnP fault on a skip (701 transition not available, 711) means the speaker answered and refused it,
  // for example no next track on a stream. Other fault codes keep the normal retry path.
  Boolean skipFault = faultCode in ['701', '711'] && data?.command in ['skipToNextTrack', 'skipToPreviousTrack']
  if(!unsupportedTvStop && !skipFault) { reportTransportEndpointFailure(response, data) }
  Boolean successStatus = response?.status == 200 && !response.hasError()
  Boolean confirmed = successStatus && transportSoapReply(response, data?.action?.toString()) != null
  if(successStatus && !confirmed) {
    reportEndpointFailure(data?.endpointHost?.toString(), "transport ${data?.action} HTTP 200 without a valid SOAP reply")
  }
  synchronized(getRuntimeState()) {
    String commandId = data?.transportCommandId?.toString()
    Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
        ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
    if(active == null || !commandId || active.id?.toString() != commandId) { return }
    if(confirmed) {
      transportCommandSoapAcknowledged(commandId, "UPnP ${data?.action}")
      return
    }
    if(unsupportedTvStop) {
      finishTransportCommand(active, false, 'Sonos rejected Stop on TV input (UPnP 701); no retry')
      return
    }
    if(skipFault) {
      // A fault proves the skip did not happen, so there is nothing to wait for or resend; free the slot so a
      // queued Pause/Stop is not held until the transport deadline.
      finishTransportCommand(active, false, "Sonos rejected ${data?.action} (UPnP ${faultCode}); no retry")
      return
    }
    Integer responseStatus = response?.status as Integer
    Boolean definiteRejection = responseStatus != null && responseStatus >= 400 &&
        responseStatus < 500 && !(responseStatus in [408, 425, 429])
    active.lastFailureReason = successStatus ? "UPnP ${data?.action} returned an invalid SOAP reply" :
        "UPnP ${data?.action} failed (${describeSoapFailure(response)})"
    // A skip may have taken effect even when its response failed. Only retry when a
    // permanent client-error status proves the speaker rejected the request.
    active.rejected = definiteRejection
    logWarn("Transport command ${data?.command} (${commandId}) failed: ${active.lastFailureReason}")
    retryUnconfirmedTransportCommand([commandId: commandId])
  }
}

void transportCommandSoapAcknowledged(String commandId, String response) {
  synchronized(getRuntimeState()) {
    Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
        ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
    if(active == null || !commandId || active.id?.toString() != commandId) { return }
    active.soapAcknowledged = true
    active.acknowledgedResponse = response
    active.acknowledgedAt = now()
    logDebug("Transport command ${active.command} (${commandId}) received successful UPnP response=${response}; a scheduled retry will finish it without resending")
  }
}

void watchTransportCommand(Map data = [:]) {
  synchronized(getRuntimeState()) {
    Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
        ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
    String commandId = data?.commandId?.toString()
    if(active == null || active.id?.toString() != commandId) { return }
    active.statusQueryPending = true
    logDebug("Watchdog querying playback status for ${active.command} (${commandId})")
    getPlaybackStatus()
  }
}

void retryUnconfirmedTransportCommand(Map data = [:]) {
  synchronized(getRuntimeState()) {
    Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
        ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
    String commandId = data?.commandId?.toString()
    if(active == null || active.id?.toString() != commandId) { return }
    if(active.soapAcknowledged == true) {
      String reason = active.lastFailureReason?.toString() ?:
          'no confirming playback status arrived after the successful UPnP response'
      finishTransportCommand(active, false,
          "Sonos acknowledged ${active.acknowledgedResponse ?: active.command}; ${reason}; not retrying")
      return
    }
    if(active.command in ['skipToNextTrack', 'skipToPreviousTrack'] && active.rejected != true) {
      // Delivery is uncertain (GetTransportInfo cannot confirm a skip); resending could skip twice.
      // Keep waiting for the track-change event; the hard deadline releases the slot.
      logDebug("Not resending ${active.command} (${commandId}): no definite rejection; waiting for track confirmation")
      return
    }
    Integer attempts = (active.attempts ?: 0) as Integer
    String reason = active.lastFailureReason?.toString() ?:
        "no confirming playback status after ${TRANSPORT_WATCHDOG_SECONDS} seconds"
    if(attempts >= TRANSPORT_MAX_ATTEMPTS) {
      logWarn("Transport command ${active.command} (${commandId}) was not confirmed after ${attempts} attempts; last reason: ${reason}")
      finishTransportCommand(active, false, reason)
      return
    }
    unschedule('watchTransportCommand')
    unschedule('retryUnconfirmedTransportCommand')
    logDebug("Retrying transport command ${active.command} (${commandId}), attempt ${attempts + 1}; reason: ${reason}")
    sendTransportCommandAttempt(active)
  }
}

void observeTransportPlaybackStatus(Map eventData) {
  synchronized(getRuntimeState()) {
    if(!(eventData instanceof Map)) { return }
    Map active = runtimeState[TRANSPORT_ACTIVE_KEY] instanceof Map
        ? (Map)runtimeState[TRANSPORT_ACTIVE_KEY] : null
    if(active != null && eventData.sequence != null && active.avtBoundary != null &&
        (eventData.sequence as Long) <= (active.avtBoundary as Long) && !eventData.containsKey('playbackState')) {
      return
    }
    Map snapshot = runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY] instanceof Map
        ? new LinkedHashMap((Map)runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY]) : [:]
    if(eventData.containsKey('playbackState')) {
      snapshot.playbackState = eventData.playbackState?.toString()
      runtimeState.playbackState = eventData.playbackState?.toString()
    }
    if(eventData.containsKey('itemId')) { snapshot.itemId = eventData.itemId?.toString() }
    if(eventData.containsKey('positionMillis')) { snapshot.positionMillis = eventData.positionMillis }
    snapshot.observedAt = now()
    runtimeState[TRANSPORT_STATUS_SNAPSHOT_KEY] = snapshot
    if(active == null) { return }
    String command = active.command as String
    if(eventData.sequence != null && active.avtBoundary != null && (eventData.sequence as Long) <= (active.avtBoundary as Long)) { return }
    if(!eventData.containsKey('playbackState') && !(command in ['skipToNextTrack', 'skipToPreviousTrack'])) { return }
    String playbackState = snapshot.playbackState as String
    if(command == 'play' && playbackState == 'PLAYBACK_STATE_BUFFERING') {
      active.statusQueryPending = false
      logDebug("Transport command play (${active.id}) is buffering; extending the confirmation window")
      runIn(TRANSPORT_WATCHDOG_SECONDS, 'watchTransportCommand',
          [overwrite: true, data: [commandId: active.id]])
      return
    }
    Boolean confirmed = false
    if(command == 'play') { confirmed = playbackState == 'PLAYBACK_STATE_PLAYING' }
    else if(command == 'pause') { confirmed = playbackState in ['PLAYBACK_STATE_PAUSED', 'PLAYBACK_STATE_IDLE'] }
    else if(command == 'stop') { confirmed = playbackState in ['PLAYBACK_STATE_IDLE', 'PLAYBACK_STATE_STOPPED'] }
    else if(command in ['skipToNextTrack', 'skipToPreviousTrack']) {
      Map baseline = active.baseline instanceof Map ? (Map)active.baseline : [:]
      String priorItem = baseline.itemId?.toString()
      String currentItem = snapshot.itemId?.toString()
      Long priorPosition = toLongValue(baseline.positionMillis)
      Long currentPosition = toLongValue(snapshot.positionMillis)
      Integer priorTrackNumber = baseline.trackNumber != null ? (baseline.trackNumber as Integer) : null
      Integer currentTrackNumber = getCurrentTrackNumber()
      confirmed = (priorItem && currentItem && priorItem != currentItem) ||
          (priorTrackNumber != null && currentTrackNumber != null && priorTrackNumber != currentTrackNumber) ||
          (priorPosition != null && currentPosition != null && priorPosition - currentPosition >= 3000L)
    }
    if(confirmed) {
      finishTransportCommand(active, true, "confirmed by playback status ${playbackState}")
    } else if(active.statusQueryPending == true) {
      active.statusQueryPending = false
      active.lastFailureReason = "status query returned ${playbackState ?: 'no playback state'} without confirming ${command}"
      logDebug("Watchdog did not confirm ${command} (${active.id}); state=${playbackState}, itemId=${snapshot.itemId}, position=${snapshot.positionMillis}")
      scheduleTransportRetry(active.id?.toString())
    }
  }
}

Long toLongValue(Object value) {
  if(value == null) { return null }
  try { return value.toString().toLong() }
  catch(Exception ignored) { return null }
}

void finishTransportCommand(Map active, Boolean succeeded, String detail) {
  synchronized(getRuntimeState()) {
    if(active == null || runtimeState[TRANSPORT_ACTIVE_KEY]?.id != active.id) { return }
    if(!succeeded && active.soapAcknowledged != true &&
        active.command in ['skipToNextTrack', 'skipToPreviousTrack'] && active.replayId) {
      List<Map> queued = runtimeState[TRANSPORT_QUEUE_KEY] instanceof List
          ? (List<Map>)runtimeState[TRANSPORT_QUEUE_KEY]
          : []
      Integer discarded = queued.count { Map item -> item.replayId?.toString() == active.replayId?.toString() }
      if(discarded > 0) {
        queued = queued.findAll { Map item -> item.replayId?.toString() != active.replayId?.toString() }
        runtimeState[TRANSPORT_QUEUE_KEY] = queued
        logWarn("Discarded ${discarded} queued skip command(s) from replay ${active.replayId} because ${active.command} was not confirmed")
      }
    }
    unschedule('watchTransportCommand')
    unschedule('retryUnconfirmedTransportCommand')
    unschedule('transportCommandDeadline')
    runtimeState.remove(TRANSPORT_ACTIVE_KEY)
    if(succeeded) { logDebug("Transport command ${active.command} (${active.id}) confirmed: ${detail}") }
    else if(active.soapAcknowledged == true) {
      logWarn("Transport command ${active.command} (${active.id}) received a successful UPnP response but was not confirmed by playback status; no retry: ${detail}")
    }
    else { logWarn("Transport command ${active.command} (${active.id}) failed: ${detail}") }
    if(runtimeState[TRANSPORT_DRAIN_SCHEDULED_KEY] != true) {
      runtimeState[TRANSPORT_DRAIN_SCHEDULED_KEY] = true
      runIn(1, 'drainTransportCommandQueue', [overwrite: true])
    }
  }
}

@CompileStatic
void playerPlay() {
  enqueueTransportCommand('play')
}

@CompileStatic
void playerPause() {
  enqueueTransportCommand('pause')
}

@CompileStatic
void playerStop() {
  enqueueTransportCommand('stop')
}

@CompileStatic
void playerSkipToNextTrack() {
  enqueueTransportCommand('skipToNextTrack')
}

@CompileStatic
void playerSkipToPreviousTrack() {
  enqueueTransportCommand('skipToPreviousTrack')
}

/** Monotonic play-mode command counter; deferred loads capture it so a newer explicit command wins. */
@CompileStatic
Long currentPlayModeSequence() {
  synchronized(getRuntimeState()) {
    Object value = getRuntimeState().get('playModeSequence')
    return value instanceof Number ? ((Number)value).longValue() : 0L
  }
}

/**
 * Explicit commands (requestedAt == null) stamp their fields with a new sequence. A deferred write carries the
 * sequence captured when it was requested and drops any field an explicit command stamped afterwards.
 */
@CompileStatic
private Map<String, Boolean> resolvePlayModeOrdering(Map<String, Boolean> playModes, Long requestedAt) {
  Map<String, Boolean> effective = new LinkedHashMap<String, Boolean>(playModes)
  synchronized(getRuntimeState()) {
    Object existing = getRuntimeState().get('playModeStamps')
    Map<String, Long> stamps = existing instanceof Map
        ? new LinkedHashMap<String, Long>((Map<String, Long>)existing) : new LinkedHashMap<String, Long>()
    if(requestedAt == null) {
      Long next = currentPlayModeSequence() + 1L
      getRuntimeState().put('playModeSequence', next)
      effective.keySet().each { String field -> stamps.put(field, next) }
      getRuntimeState().put('playModeStamps', stamps)
    } else {
      new ArrayList<String>(effective.keySet()).each { String field ->
        Long stamp = stamps.get(field)
        if(stamp != null && stamp > requestedAt) { effective.remove(field) }
      }
    }
  }
  return effective
}

// Called under the per-player runtime monitor. An authoritative AVT observation
// supersedes the optimistic SOAP result, including when it beats the callback.
private void observePlayMode(String mode) {
  List<Map> events = buildPlayModeEvents(mode)
  if(!events) { return }
  runtimeState.observedModes = [repeatOne: events[0].value == 'on',
      repeat: events[1].value == 'on', shuffle: events[2].value == 'on']
  Map lane = runtimeState.modeWrites?.combined as Map
  if(lane != null) {
    lane.remove('accepted')
    if(lane.active) { lane.active.observed = true }
  }
}

// Crossfade is a separate SOAP action. Each action has at most one request
// outstanding and one coalesced delta; neither can overwrite the other's job.
void playerSetPlayModes(Map playModes, Long requestedAt = null) {
  if(!(playModes instanceof Map) || playModes.isEmpty()) { return }
  synchronized(runtimeState) {
    Map fields = resolvePlayModeOrdering((Map<String, Boolean>)playModes, requestedAt)
    if(fields.containsKey('crossfade')) {
      queueModeWrite('crossfade', [crossfade: fields.remove('crossfade')])
    }
    if(fields) { queueModeWrite('combined', fields) }
  }
}

private void queueModeWrite(String kind, Map fields) {
  if(runtimeState.modeWrites == null) { runtimeState.modeWrites = [:] }
  Map lanes = runtimeState.modeWrites as Map
  if(lanes[kind] == null) { lanes[kind] = [pending: [:]] }
  Map lane = lanes[kind] as Map
  lane.pending.putAll(fields)
  if(!lane.active) { dispatchModeWrite(kind, lane) }
}

private void dispatchModeWrite(String kind, Map lane) {
  String host = getLocalUpnpHostForGroupOperation()
  Map fields = lane.pending as Map
  lane.pending = [:]
  if(!host) { logWarn('Cannot set Sonos play modes: local UPnP host is unavailable'); return }
  Map target = fields
  Map params
  if(kind == 'crossfade') {
    params = getSoapActionParams(host, AVTransport, 'SetCrossfadeMode', [CrossfadeMode: fields.crossfade ? 1 : 0])
  } else {
    Map base = lane.accepted?.target ?: runtimeState.observedModes ?:
        [repeat: getCurrentRepeatAllMode() == 'on', repeatOne: getCurrentRepeatOneMode() == 'on',
         shuffle: getCurrentShuffleMode() == 'on']
    target = base + fields
    String mode = target.shuffle ? (target.repeatOne ? 'SHUFFLE_REPEAT_ONE' : (target.repeat ? 'SHUFFLE' : 'SHUFFLE_NOREPEAT')) :
        (target.repeatOne ? 'REPEAT_ONE' : (target.repeat ? 'REPEAT_ALL' : 'NORMAL'))
    params = getSoapActionParams(host, AVTransport, 'SetPlayMode', [NewPlayMode: mode])
  }
  Map data = [kind: kind, token: UUID.randomUUID().toString()]
  lane.active = [token: data.token, target: target]
  try {
    runIn(10, 'expireModeWrite', [overwrite: false, data: data])
    postSonosSoapAsync('modeWriteCallback', params, data)
  } catch(Exception e) {
    lane.remove('active')
    logWarn("Could not dispatch ${kind} mode: ${e.message}")
  }
}

void modeWriteCallback(AsyncResponse response, Map data) {
  synchronized(runtimeState) {
    Map lane = runtimeState.modeWrites?.get(data.kind) as Map
    if(!data.token || lane?.active?.token != data.token) { return }
    Map active = lane.remove('active') as Map
    if(data.kind == 'combined' && !active.observed && response?.status == 200 && !response.hasError()) {
      lane.accepted = active
    }
    if(lane.pending) { dispatchModeWrite(data.kind.toString(), lane) }
  }
  if(response != null) { localControlCallback(response, data) }
}

void expireModeWrite(Map data) {
  synchronized(runtimeState) {
    Map lane = runtimeState.modeWrites?.get(data.kind) as Map
    if(!data.token || lane == null) { return }
    if(lane.accepted?.token == data.token) { lane.remove('accepted') }
    if(lane.active?.token != data.token) { return }
    lane.remove('active')
    logWarn("Timed out waiting for ${data.kind} mode write")
    if(lane.pending) { dispatchModeWrite(data.kind.toString(), lane) }
  }
}

@CompileStatic
void playerSetPlayerVolume(Integer volume, Map presetRequest = null) {
  invalidateAnnouncementVolumeRestoreVerification()
  String host = getLocalUpnpHost()
  if(!host) { logWarn('Cannot set player volume: local UPnP host is unavailable'); return }
  Map params = getSoapActionParams(host, RenderingControl, 'SetVolume', [DesiredVolume: volume])
  if(presetRequest != null) { postSonosSoapAsync('presetVolumeCallback', params, presetRequest) }
  else { postSonosSoapAsync('localControlCallback', params) }
}

@CompileStatic
void playerSetPlayerMute(Boolean muted) {
  cancelPendingUnmutes([getId()])
  String host = getLocalUpnpHost()
  if(!host) { logWarn('Cannot set player mute: local UPnP host is unavailable'); return }
  Map params = getSoapActionParams(host, RenderingControl, 'SetMute', [DesiredMute: muted])
  postSonosSoapAsync('localControlCallback', params)
}

@CompileStatic
void playerSetPlayerRelativeVolume(Integer volumeDelta) {
  invalidateAnnouncementVolumeRestoreVerification()
  String host = getLocalUpnpHost()
  if(!host) { logWarn('Cannot adjust player volume: local UPnP host is unavailable'); return }
  Map params = getSoapActionParams(host, RenderingControl, 'SetRelativeVolume', [Adjustment: volumeDelta])
  postSonosSoapAsync('localControlCallback', params)
}

@CompileStatic
void playerSetGroupVolume(Integer volume) {
  invalidateAnnouncementVolumeRestoreVerification()
  componentSetGroupLevelLocal(new BigDecimal(volume))
}

@CompileStatic
void playerSetGroupMute(Boolean muted) {
  cancelPendingUnmutes(getGroupPlayerIds())
  componentMuteGroupLocal(muted)
}

@CompileStatic
void playerSetGroupRelativeVolume(Integer volumeDelta) {
  componentSetGroupRelativeLevelLocal(volumeDelta)
}

@CompileStatic
void getFavorites() {
  browseFavorites(true)
}

/** Browse favorites; a shared browse is the household's one load, an unshared one refreshes this player's child. */
void browseFavorites(Boolean shared) {
  Map startupContext = currentStartupBrowseContext()
  if(getDriverStateValue('favoritesBrowseRequestId')) {
    // The browse in flight answers this request too, and settles any startup work waiting on it.
    rememberStartupBrowseWaiter('favorites', startupContext)
    return
  }
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) {
    recordCatalogBrowseFailure('favorites', null)
    logWarn('Cannot retrieve Sonos favorites: local UPnP host is unavailable')
    settleStartupCatalogBrowse(startupContext, 'favorites', true)
    return
  }
  String requestId = UUID.randomUUID().toString()
  Long generation = claimCatalogBrowse('favorites', requestId, shared)
  if(generation == null) {
    logDebug('Sonos favorites are already loading for this household')
    settleStartupCatalogBrowse(startupContext, 'favorites', true)
    return
  }
  Map params = getSoapActionParams(host, ContentDirectory, 'Browse', [ObjectID: 'FV:2',
      BrowseFlag: 'BrowseDirectChildren', Filter: '*', StartingIndex: 0, RequestedCount: 100,
      SortCriteria: ''])
  setDriverStateValue('favoritesBrowseRequestId', requestId)
  setDriverStateValue('favoritesBrowseItems', [])
  logDebug("Requesting Sonos favorites through ContentDirectory Browse; requestId=${requestId}")
  try {
    Map requestData = [requestId: requestId, host: host, startingIndex: 0, generation: generation]
    requestData.putAll(startupContext)
    postAsyncHttp('favoritesBrowseCallback', params, requestData)
  } catch(Exception e) {
    recordCatalogBrowseFailure('favorites', requestId)
    logWarn("Could not request Sonos favorites through UPnP: ${e.message}")
    settleStartupCatalogBrowse(startupContext, 'favorites', true)
  }
}

void favoritesBrowseCallback(AsyncResponse response, Map data = null) {
  if(data?.requestId?.toString() != getDriverStateValue('favoritesBrowseRequestId')?.toString()) { return }
  if(response?.status != 200 || response.hasError()) {
    recordCatalogBrowseFailure('favorites', data.requestId?.toString())
    logWarn("Sonos favorites UPnP Browse failed (HTTP ${response?.status}): ${response?.getErrorMessage()}")
    finishStartupCatalogBrowse(data, 'favorites', true)
    return
  }
  try {
    GPathResult envelope = new XmlSlurper().parseText(response.getData()?.toString() ?: '')
    String resultXml = findSoapBodyField(envelope, 'Result')
    String totalText = findSoapBodyField(envelope, 'TotalMatches')
    Integer total = totalText?.isInteger() ? Integer.parseInt(totalText) : 0
    String returnedText = findSoapBodyField(envelope, 'NumberReturned')
    Integer returned = returnedText?.isInteger() ? Integer.parseInt(returnedText) : 0
    GPathResult didl = resultXml ? new XmlSlurper().parseText(resultXml) : null
    List<Map> favorites = []
    if(didl != null) {
      for(GPathResult item : (GPathResult)didl.children()) {
        if(item.name()?.toString() != 'item') { continue }
        String favoriteObjectId = xmlAttribute(item, 'id')
        String favoriteId = favoriteObjectId?.startsWith('FV:2/')
            ? favoriteObjectId.substring('FV:2/'.length()) : null
        String uri = findQueueXmlText(item, 'res')
        String resMetadata = findQueueXmlText(item, 'resMD')
        String title = findQueueXmlText(item, 'title')
        String description = findQueueXmlText(item, 'description')
        String imageUrl = findQueueXmlText(item, 'albumArtURI')
        String resourceObjectId = null
        if(resMetadata) {
          try {
            GPathResult inner = new XmlSlurper().parseText(resMetadata)
            GPathResult innerItem = findDirectXmlChild(inner, 'item')
            resourceObjectId = xmlAttribute(innerItem, 'id')
          } catch(Exception ignored) {
            logDebug("Favorite ${favoriteId ?: '(unknown)'} has unparseable embedded UPnP metadata")
          }
        }
        String serviceId = uri?.contains('?sid=') ? uri.substring(uri.indexOf('?sid=') + 5).split('&')[0] : null
        String accountId = uri?.contains('&sn=') ? "sn_${uri.substring(uri.indexOf('&sn=') + 4).split('&')[0]}" : null
        String matchObjectId = uri?.contains(':') ? uri.substring(uri.indexOf(':') + 1).split('\\?')[0] : resourceObjectId
        matchObjectId = matchObjectId?.replaceFirst(/(?i)\\.mp4$/, '')
        matchObjectId = matchObjectId?.replace('%3a', ':')?.replace('%3A', ':')
        if(matchObjectId?.contains(':')) { matchObjectId = matchObjectId.substring(matchObjectId.indexOf(':') + 1) }
        favorites.add([id: favoriteId, name: title, imageUrl: imageUrl, description: description,
            service: description, upnpFavoriteObjectId: favoriteObjectId, upnpUri: uri,
            upnpMetadata: resMetadata, resourceObjectId: resourceObjectId,
            serviceId: serviceId, accountId: accountId, matchObjectId: matchObjectId,
            type: findQueueXmlText(item, 'type'), details: [id: favoriteId, name: title,
              imageUrl: imageUrl, description: description, resource: [id: [objectId: matchObjectId,
                serviceId: serviceId, accountId: accountId]], upnpFavoriteObjectId: favoriteObjectId,
              upnpUri: uri, upnpMetadata: resMetadata]])
      }
    }
    List<Map> accumulated = getDriverStateValue('favoritesBrowseItems') instanceof List
        ? (List<Map>)getDriverStateValue('favoritesBrowseItems') : []
    accumulated.addAll(favorites)
    setDriverStateValue('favoritesBrowseItems', accumulated)
    Integer startingIndex = data?.startingIndex != null ? (data.startingIndex as Integer) : 0
    if(returned > 0 && total > startingIndex + returned) {
      Integer nextIndex = startingIndex + returned
      Map nextParams = getSoapActionParams(data.host?.toString(), ContentDirectory, 'Browse',
          [ObjectID: 'FV:2', BrowseFlag: 'BrowseDirectChildren', Filter: '*',
           StartingIndex: nextIndex, RequestedCount: 100, SortCriteria: ''])
      asynchttpPost('favoritesBrowseCallback', nextParams,
          [requestId: data.requestId, host: data.host, startingIndex: nextIndex, generation: data.generation,
           startupToken: data.startupToken, startupPhase: data.startupPhase])
      return
    }
    // Store and mark the catalog loaded first, end the request, then publish. The rematch never starts a browse.
    Boolean stored = cacheUpnpFavorites(accumulated, data.generation != null ? (data.generation as Long) : null,
        data.requestId?.toString())
    removeDriverStateValue('favoritesBrowseRequestId')
    removeDriverStateValue('favoritesBrowseItems')
    if(!stored) {
      logDebug('Discarded a Sonos favorites browse that started before the catalog changed')
      if(isCatalogRefreshOwner()) {
        // The owner loads the shared catalog: browse again for the new version. That browse carries the running
        // startup context, so the startup work settles when it answers.
        browseFavorites(true)
        return
      }
      finishStartupCatalogBrowse(data, 'favorites', true)
      return
    }
    logDebug("Loaded ${accumulated.size()} Sonos favorites through UPnP (total=${total}, updateId=${findSoapBodyField(envelope, 'UpdateID') ?: 'unknown'})")
    sendCatalogSnapshotToParent('favorites', accumulated)
    rematchLatestUpnpPlaybackSnapshot()
    completePendingRandomMediaLoads('favorite')
    finishStartupCatalogBrowse(data, 'favorites', false)
  } catch(Exception e) {
    recordCatalogBrowseFailure('favorites', data?.requestId?.toString())
    logWarn("Could not parse Sonos favorites UPnP Browse response: ${e.message}")
    finishStartupCatalogBrowse(data, 'favorites', true)
  }
}

/** Store the favorites catalog (marking it loaded), then render the favorites child device; false when superseded. */
Boolean cacheUpnpFavorites(List<Map> favorites, Long generation, String requestId) {
  ConcurrentHashMap<String, LinkedHashMap> entries = new ConcurrentHashMap<String, LinkedHashMap>()
  favorites?.each { Map favorite ->
    String favoriteId = favorite?.id?.toString()
    String matchObjectId = favorite?.matchObjectId?.toString()
    String serviceId = favorite?.serviceId?.toString()
    String accountId = favorite?.accountId?.toString()
    if(favoriteId && matchObjectId) {
      entries["${matchObjectId}${serviceId ?: ''}${accountId ?: ''}".toString()] = (LinkedHashMap)favorite
    }
  }
  if(!storeCatalog('favorites', entries, generation, requestId)) { return false }
  String html = '<html><body><div class="favorites-container">'
  favorites?.each { Map favorite ->
    String favoriteId = favorite?.id?.toString()
    if(favoriteId) {
      String onclick = buildHubitatRunMethodOnclick(device.getIdAsLong(), 'loadFavorite', [favoriteId])
      String name = StringEscapeUtils.escapeHtml4(favorite?.name?.toString() ?: "Favorite ${favoriteId}")
      html += renderCatalogCard(onclick, "Favorite #${favoriteId}".toString(), favorite?.imageUrl?.toString(), name)
    }
  }
  html += '</div></body></html>'
  setChildFavs(html)
  return true
}

void getPlaylists() {
  browsePlaylists(true)
}

/** Browse playlists; a shared browse is the household's one load, an unshared one refreshes this player's child. */
@CompileStatic
void browsePlaylists(Boolean shared) {
  Map startupContext = currentStartupBrowseContext()
  if(getDriverStateValue('playlistsBrowseRequestId')) {
    // The browse in flight answers this request too, and settles any startup work waiting on it.
    rememberStartupBrowseWaiter('playlists', startupContext)
    return
  }
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) {
    recordCatalogBrowseFailure('playlists', null)
    logWarn('Cannot retrieve Sonos Playlists: local UPnP host is unavailable')
    settleStartupCatalogBrowse(startupContext, 'playlists', true)
    return
  }
  String requestId = UUID.randomUUID().toString()
  Long generation = claimCatalogBrowse('playlists', requestId, shared)
  if(generation == null) {
    logDebug('Sonos Playlists are already loading for this household')
    settleStartupCatalogBrowse(startupContext, 'playlists', true)
    return
  }
  Map params = getSoapActionParams(host, ContentDirectory, 'Browse', [ObjectID: 'SQ:',
      BrowseFlag: 'BrowseDirectChildren', Filter: '*', StartingIndex: 0, RequestedCount: 100,
      SortCriteria: ''])
  setDriverStateValue('playlistsBrowseRequestId', requestId)
  setDriverStateValue('playlistsBrowseItems', [])
  try {
    Map requestData = [requestId: requestId, host: host, startingIndex: 0, generation: generation]
    requestData.putAll(startupContext)
    postAsyncHttp('playlistsBrowseCallback', params, requestData)
  } catch(Exception e) {
    recordCatalogBrowseFailure('playlists', requestId)
    logWarn("Could not request Sonos Playlists through UPnP: ${e.message}")
    settleStartupCatalogBrowse(startupContext, 'playlists', true)
  }
}

void playlistsBrowseCallback(AsyncResponse response, Map data = null) {
  if(data?.requestId?.toString() != getDriverStateValue('playlistsBrowseRequestId')?.toString()) { return }
  if(response?.status != 200 || response.hasError()) {
    recordCatalogBrowseFailure('playlists', data.requestId?.toString())
    logWarn("Sonos Playlists UPnP Browse failed (HTTP ${response?.status}): ${response?.getErrorMessage()}")
    finishStartupCatalogBrowse(data, 'playlists', true)
    return
  }
  try {
    GPathResult envelope = new XmlSlurper().parseText(response.getData()?.toString() ?: '')
    String resultXml = findSoapBodyField(envelope, 'Result')
    String totalText = findSoapBodyField(envelope, 'TotalMatches')
    Integer total = totalText?.isInteger() ? Integer.parseInt(totalText) : 0
    String returnedText = findSoapBodyField(envelope, 'NumberReturned')
    Integer returned = returnedText?.isInteger() ? Integer.parseInt(returnedText) : 0
    GPathResult didl = resultXml ? new XmlSlurper().parseText(resultXml) : null
    List<Map> page = []
    if(didl != null) {
      for(GPathResult item : (GPathResult)didl.children()) {
        if(item.name()?.toString() != 'container' && item.name()?.toString() != 'item') { continue }
        String objectId = xmlAttribute(item, 'id')
        String playlistId = objectId?.startsWith('SQ:') ? objectId.substring(3) : objectId
        if(!playlistId) { continue }
        String uri = findQueueXmlText(item, 'res')
        String metadata = findQueueXmlText(item, 'resMD')
        String name = findQueueXmlText(item, 'title')
        String imageUrl = resolvePlaylistArtUrl(findQueueXmlText(item, 'albumArtURI'), getLocalUpnpUrl())
        page.add([id: playlistId, objectId: objectId, name: name,
            imageUrl: imageUrl, upnpUri: uri, upnpMetadata: metadata,
            details: [id: playlistId, name: name, imageUrl: imageUrl, objectId: objectId,
              upnpUri: uri, upnpMetadata: metadata]])
      }
    }
    List<Map> accumulated = getDriverStateValue('playlistsBrowseItems') instanceof List
        ? (List<Map>)getDriverStateValue('playlistsBrowseItems') : []
    accumulated.addAll(page)
    setDriverStateValue('playlistsBrowseItems', accumulated)
    Integer startingIndex = data?.startingIndex != null ? (data.startingIndex as Integer) : 0
    if(returned > 0 && total > startingIndex + returned) {
      Integer nextIndex = startingIndex + returned
      Map nextParams = getSoapActionParams(data.host?.toString(), ContentDirectory, 'Browse',
          [ObjectID: 'SQ:', BrowseFlag: 'BrowseDirectChildren', Filter: '*',
           StartingIndex: nextIndex, RequestedCount: 100, SortCriteria: ''])
      asynchttpPost('playlistsBrowseCallback', nextParams,
          [requestId: data.requestId, host: data.host, startingIndex: nextIndex, generation: data.generation,
           startupToken: data.startupToken, startupPhase: data.startupPhase])
      return
    }
    // Store and mark the catalog loaded first, end the request, then publish. The rematch never starts a browse.
    ConcurrentHashMap<String, LinkedHashMap> entries = new ConcurrentHashMap<String, LinkedHashMap>()
    accumulated.each { Map playlist -> entries[playlist.id.toString()] = (LinkedHashMap)playlist }
    String replacementId = UUID.randomUUID().toString()
    List<String> orderedIds = accumulated.collect { Map playlist -> playlist.id.toString() }
    Boolean stored = storeCatalog('playlists', entries, data.generation != null ? (data.generation as Long) : null,
        data.requestId?.toString(), replacementId, orderedIds)
    if(!stored) {
      removeDriverStateValue('playlistsBrowseRequestId')
      removeDriverStateValue('playlistsBrowseItems')
      logDebug('Discarded a Sonos Playlists browse that started before the catalog changed')
      if(isCatalogRefreshOwner()) {
        browsePlaylists(true)
        return
      }
      finishStartupCatalogBrowse(data, 'playlists', true)
      return
    }
    setChildPlaylists(renderPlaylistsHtml(accumulated))
    removeDriverStateValue('playlistsBrowseRequestId')
    removeDriverStateValue('playlistsBrowseItems')
    logDebug("Loaded ${accumulated.size()} Sonos Playlists through UPnP (total=${total}, updateId=${findSoapBodyField(envelope, 'UpdateID') ?: 'unknown'})")
    sendCatalogSnapshotToParent('playlists', accumulated)
    rematchLatestUpnpPlaybackSnapshot()
    completePendingRandomMediaLoads('playlist')
    finishStartupCatalogBrowse(data, 'playlists', false)
    startPlaylistArtPass(data.host?.toString(), data.generation as Long, accumulated, replacementId)
  } catch(Exception e) {
    recordCatalogBrowseFailure('playlists', data?.requestId?.toString())
    logWarn("Could not parse Sonos Playlists UPnP Browse response: ${e.message}")
    finishStartupCatalogBrowse(data, 'playlists', true)
  }
}

/** Absolute http(s) artwork passes through, a player-relative path resolves against upnpBase, anything else is null. */
@CompileStatic
static String resolvePlaylistArtUrl(String raw, String upnpBase) {
  String url = raw?.trim()
  if(!url) { return null }
  while(url.contains('&amp;')) { url = url.replace('&amp;', '&') }
  String lower = url.toLowerCase(Locale.ROOT)
  if(lower.startsWith('http://') || lower.startsWith('https://')) { return url }
  if(url.startsWith('/') && !url.startsWith('//') && upnpBase) { return "${upnpBase}${url}".toString() }
  return null
}

/** One favorite or playlist tile, stacked: number, artwork, name. */
@CompileStatic
static String renderCatalogCard(String onclick, String label, String image, String escapedName) {
  String imageTag = image ? "<img src=\"${StringEscapeUtils.escapeHtml4(image)}\" width=\"120\" style=\"display:block\" />".toString() : ''
  return "<div onclick=\"${onclick}\" style=\"margin-bottom:12px\"><div>${StringEscapeUtils.escapeHtml4(label ?: '')}</div>${imageTag}<div>${escapedName}</div></div>".toString()
}

String renderPlaylistsHtml(List<Map> playlists) {
  StringBuilder html = new StringBuilder('<html><body><div class="playlists-container">')
  playlists?.each { Map playlist ->
    String playlistId = playlist.id?.toString()
    String onclick = buildHubitatRunMethodOnclick(device.getIdAsLong(), 'loadPlaylist', [playlistId])
    String name = StringEscapeUtils.escapeHtml4(playlist.name?.toString() ?: "Playlist ${playlistId}".toString())
    html.append(renderCatalogCard(onclick, "Playlist #${playlistId}".toString(), playlist.imageUrl?.toString(), name))
  }
  html.append('</div></body></html>')
  return html.toString()
}

/**
 * Saved playlists carry no usable artwork of their own, so borrow the first track's. One Browse at a time, after
 * the catalog is already published; a newer pass or catalog generation makes an older pass drop out.
 */
void startPlaylistArtPass(String host, Long generation, List<Map> playlists, String replacementId) {
  List<String> ids = []
  Boolean needsArtwork = false
  playlists?.each { Map playlist ->
    if(playlist?.id) {
      ids.add(playlist.id.toString())
      if(!playlist.imageUrl) { needsArtwork = true }
    }
  }
  if(!needsArtwork) {
    return
  }
  if(!host || generation == null || ids.isEmpty()) {
    return
  }
  String artRequestId = UUID.randomUUID().toString()
  Boolean claimed = (Boolean)withCatalogState('playlists') { Map catalog ->
    if(generation != (Long)catalog.generation ||
        replacementId != catalog.replacementId?.toString()) { return false }
    catalog.artRequestId = artRequestId
    return true
  }
  if(!claimed) { return }
  requestPlaylistFirstTrack([artRequestId: artRequestId, replacementId: replacementId,
      host: host, generation: generation, ids: ids, index: 0])
}

void requestPlaylistFirstTrack(Map data) {
  String playlistId = ((List)data.ids)[data.index as Integer]?.toString()
  Map playlist = (Map)getPlaylistsMap().get(playlistId)
  if(playlist?.imageUrl) {
    advancePlaylistArtPass(data)
    return
  }
  String objectId = playlist?.objectId?.toString() ?: "SQ:${playlistId}".toString()
  try {
    Map params = getSoapActionParams(data.host.toString(), ContentDirectory, 'Browse', [ObjectID: objectId,
        BrowseFlag: 'BrowseDirectChildren', Filter: '*', StartingIndex: 0, RequestedCount: 1, SortCriteria: ''])
    postAsyncHttp('playlistArtBrowseCallback', params, data)
  } catch(Exception e) {
    logDebug("Could not request artwork for Sonos Playlist ${playlistId}: ${e.message}")
    advancePlaylistArtPass(data)
  }
}

void playlistArtBrowseCallback(AsyncResponse response, Map data = null) {
  if(!isCurrentPlaylistArtPass(data)) { return }
  List ids = (List)data.ids
  Integer index = data.index as Integer
  String playlistId = ids[index]?.toString()
  try {
    if(response?.status != 200 || response.hasError()) {
      logDebug("Artwork Browse for Sonos Playlist ${playlistId} failed (HTTP ${response?.status})")
    } else {
      GPathResult envelope = new XmlSlurper().parseText(response.getData()?.toString() ?: '')
      String resultXml = findSoapBodyField(envelope, 'Result')
      GPathResult didl = resultXml ? new XmlSlurper().parseText(resultXml) : null
      if(didl != null) {
        for(GPathResult item : (GPathResult)didl.children()) {
          if(item.name()?.toString() != 'item') { continue }
          String art = resolvePlaylistArtUrl(findQueueXmlText(item, 'albumArtURI'), getLocalUpnpUrl())
          if(art) { storePlaylistArt(playlistId, art, data.generation as Long,
              data.artRequestId?.toString(), data.replacementId?.toString()) }
          break
        }
      }
    }
  } catch(Exception e) {
    logDebug("Could not parse artwork for Sonos Playlist ${playlistId}: ${e.message}")
  }
  advancePlaylistArtPass(data)
}

void advancePlaylistArtPass(Map data) {
  if(!isCurrentPlaylistArtPass(data)) { return }
  List ids = (List)data.ids
  Integer index = data.index as Integer
  if(index + 1 < ids.size()) { requestPlaylistFirstTrack(data + [index: index + 1]) }
  else { publishPlaylistArt(data.artRequestId?.toString(), data.replacementId?.toString(), data.generation as Long) }
}

Boolean isCurrentPlaylistArtPass(Map data) {
  if(!data?.artRequestId || !data?.replacementId) { return false }
  return (Boolean)withCatalogState('playlists') { Map catalog ->
    data.artRequestId.toString() == catalog.artRequestId?.toString() &&
        data.replacementId.toString() == catalog.replacementId?.toString() &&
        (Long)data.generation == (Long)catalog.generation
  }
}

/** Replace one catalog entry with a copy carrying the artwork; shared maps are never edited in place. */
void storePlaylistArt(String playlistId, String imageUrl, Long generation, String artRequestId, String replacementId) {
  String key = catalogKey()
  withCatalogState('playlists') { Map catalog ->
    if(generation != (Long)catalog.generation || replacementId != catalog.replacementId?.toString() ||
        artRequestId != catalog.artRequestId?.toString()) { return }
    ConcurrentHashMap<String, LinkedHashMap> entries = householdCatalogs('playlists').get(key)
    LinkedHashMap entry = entries?.get(playlistId)
    if(entry == null) { return }
    LinkedHashMap updated = new LinkedHashMap(entry)
    updated.imageUrl = imageUrl
    if(updated.details instanceof Map) { updated.details = new LinkedHashMap((Map)updated.details) + [imageUrl: imageUrl] }
    entries.put(playlistId, updated)
  }
}

void publishPlaylistArt(String artRequestId, String replacementId, Long generation) {
  synchronized(catalogStates) {
    Map catalog = catalogStates.get("${catalogKey()}:playlists".toString())
    if(catalog == null || artRequestId != catalog.artRequestId?.toString() ||
        replacementId != catalog.replacementId?.toString() || generation != (Long)catalog.generation) { return }
    catalog.remove('artRequestId')
    Map<String, LinkedHashMap> currentEntries = getPlaylistsMap()
    List<String> orderedIds = catalog.orderedIds instanceof List
        ? new ArrayList<String>((List<String>)catalog.orderedIds) : new ArrayList<String>(currentEntries.keySet())
    List<Map> playlists = []
    orderedIds.each { String id ->
      LinkedHashMap entry = currentEntries.get(id)
      if(entry != null) { playlists.add(entry) }
    }
    if(playlists.isEmpty()) { return }
    setChildPlaylists(renderPlaylistsHtml(playlists))
    sendCatalogSnapshotToParent('playlists', playlists)
  }
}

/** Send the normalized catalog snapshot straight to the parent app (latest wins there). */
void sendCatalogSnapshotToParent(String catalogType, List<Map> records) {
  if(parent == null || !catalogType) { return }
  List<Map> normalized = []
  records?.each { Map record ->
    String id = record?.id?.toString()
    if(!id) { return }
    normalized.add([id: id, name: record?.name?.toString(), imageUrl: record?.imageUrl?.toString()])
  }
  try {
    timedParentCall('putCatalogSnapshot') { parent.putCatalogSnapshot(device.getDeviceNetworkId(), catalogType, normalized) }
  } catch(Exception e) {
    logWarn("Could not send ${catalogType} catalog snapshot to parent: ${e.message}")
  }
}

void rematchLatestUpnpPlaybackSnapshot() {
  if(runtimeState.avtMatchKeys instanceof Map && controllerAcceptsReports()) { sendAvtToParent([], [:], true) }
}

@CompileStatic
void playerLoadFavorite(String favoriteId, String action, Boolean repeat, Boolean repeatOne, Boolean shuffle, Boolean crossfade, Boolean playOnCompletion) {
  playerLoadFavoriteCommand(favoriteId, action, repeat, repeatOne, shuffle, crossfade, playOnCompletion, getGroupId())
}

/** Build only the play-mode fields requested by the caller; null means preserve. */
@CompileStatic
private Map<String, Boolean> buildRequestedPlayModes(Boolean repeat, Boolean repeatOne,
    Boolean shuffle, Boolean crossfade) {
  Map<String, Boolean> playModes = new LinkedHashMap<String, Boolean>()
  if(repeat != null) { playModes.put('repeat', repeat) }
  if(repeatOne != null) { playModes.put('repeatOne', repeatOne) }
  if(shuffle != null) { playModes.put('shuffle', shuffle) }
  if(crossfade != null) { playModes.put('crossfade', crossfade) }
  return playModes
}

@CompileStatic
private void playerLoadFavoriteCommand(String favoriteId, String action, Boolean repeat, Boolean repeatOne,
    Boolean shuffle, Boolean crossfade, Boolean playOnCompletion, String groupId) {
  if(playOnCompletion == true) { invalidateGroupAnnouncementStream('FAVORITE_LOAD_REQUESTED') }
  Map<String, Boolean> playModes = buildRequestedPlayModes(repeat, repeatOne, shuffle, crossfade)
  Map request = [favoriteId: favoriteId, action: action, playModes: playModes,
      playOnCompletion: playOnCompletion, groupId: groupId, attempts: 0,
      playModeRequestedAt: currentPlayModeSequence()]
  loadFavoriteOverUpnp(request)

  // UPnP SetAVTransportURI is followed by Play only after the SOAP action succeeds.
}

void loadFavoriteOverUpnp(Map request) {
  if(!(request instanceof Map)) { return }
  String favoriteId = request.favoriteId?.toString()
  Map favorite = findFavoriteById(favoriteId)
  if(favorite == null) {
    Integer attempts = (request.attempts ?: 0) as Integer
    if(attempts < 2) {
      request.attempts = attempts + 1
      logDebug("Favorite ${favoriteId ?: '(unset)'} is not cached; refreshing the UPnP favorites list before retry ${request.attempts}")
      getFavorites()
      runIn(3, 'loadFavoriteOverUpnp', [overwrite: true, data: new LinkedHashMap(request)])
    } else {
      logWarn("Cannot load favorite ${favoriteId ?: '(unset)'}: it was not found in the UPnP favorites list")
    }
    return
  }
  String uri = favorite.upnpUri?.toString()
  String metadata = favorite.upnpMetadata?.toString()
  if(!uri || !metadata) {
    logWarn("Cannot load favorite ${favoriteId}: its UPnP Browse entry has no usable resource URI or metadata")
    return
  }
  String action = request.action?.toString()?.toUpperCase(Locale.ROOT) ?: 'REPLACE'
  if(action == 'INSERT') { action = 'INSERT_NEXT' }
  if(!(action in ['REPLACE', 'APPEND', 'INSERT_NEXT'])) {
    logWarn("UPnP favorite loading does not yet support queue action ${action}; favorite ${favoriteId} was not sent")
    return
  }
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) { logWarn("Cannot load favorite ${favoriteId}: local UPnP host is unavailable"); return }
  Map<String, Boolean> playModes = request.playModes instanceof Map
      ? (Map<String, Boolean>)request.playModes : [:]
  Boolean queueLoad = action == 'REPLACE' && isQueueOnlyUri(uri)
  String queueId = getId()
  if(queueLoad && !queueId) {
    logWarn("Cannot load favorite ${favoriteId}: this player's Sonos ID is unknown, so its queue cannot be selected")
    return
  }
  Map params
  String callback = 'favoriteLoadSoapCallback'
  if(queueLoad) {
    // Sonos rejects a container (playlist/album) as the transport URI with HTTP 500; it must be queued.
    params = getSoapActionParams(host, AVTransport, 'RemoveAllTracksFromQueue')
    callback = 'mediaQueueLoadSoapCallback'
  } else if(action == 'REPLACE') {
    params = getSoapActionParams(host, AVTransport, 'SetAVTransportURI',
        [CurrentURI: uri, CurrentURIMetaData: metadata])
  } else {
    params = getSoapActionParams(host, AVTransport, 'AddURIToQueue', [EnqueuedURI: uri,
        EnqueuedURIMetaData: metadata, DesiredFirstTrackNumberEnqueued: 0,
        EnqueueAsNext: action == 'INSERT_NEXT'])
  }
  if(action == 'REPLACE' || request.playOnCompletion == true) {
    recordStreamTransportIntent(action == 'REPLACE' ? 'loadFavorite' : 'loadFavoriteAppend')
  }
  String requestId = UUID.randomUUID().toString()
  runtimeState.favoriteLoadRequestId = requestId
  logDebug("Loading Sonos favorite ${favoriteId} (${favorite.name ?: 'unnamed'}) through UPnP; action=${action}, queueLoad=${queueLoad}")
  Map data = [requestId: requestId,
      favoriteId: favoriteId, action: action, playModes: playModes,
      playModeRequestedAt: request.playModeRequestedAt,
      playOnCompletion: request.playOnCompletion == true]
  if(queueLoad) {
    data.putAll([kind: 'favorite', mediaId: favoriteId, stage: 'clear', host: host, uri: uri,
        metadata: metadata, queueId: queueId])
  }
  try {
    postSonosSoapAsync(callback, params, data)
  } catch(Exception e) {
    runtimeState.remove('favoriteLoadRequestId')
    logWarn("Could not send UPnP load for favorite ${favoriteId}: ${e.message}")
  }
}

/** Container URIs (service playlists/albums, Sonos saved queues) can only be played from the queue. */
@CompileStatic
static Boolean isQueueOnlyUri(String uri) {
  return uri != null && (uri.startsWith('x-rincon-cpcontainer:') || uri.startsWith('file:///jffs/settings/savedqueues.rsq'))
}

/** Describe a failed SOAP response, including the UPnP errorCode from the fault body when present. */
String describeSoapFailure(AsyncResponse response) {
  String code = upnpSoapErrorCode(response)
  return "HTTP ${response?.status}: ${response?.getErrorMessage()}${code ? ", UPnP error ${code}" : ''}".toString()
}

@CompileStatic
String upnpSoapErrorCode(AsyncResponse response) {
  String detail = null
  try { detail = response?.getErrorData()?.toString() } catch(Exception ignored) { detail = null }
  String code = null
  Integer start = detail != null ? detail.indexOf('errorCode>') : -1
  if(start >= 0) {
    Integer end = detail.indexOf('<', start)
    if(end > start) { code = detail.substring(start + 'errorCode>'.length(), end).trim() }
  }
  return code
}

/** REPLACE of a container: RemoveAllTracksFromQueue -> AddURIToQueue -> SetAVTransportURI(queue) -> final callback. */
void mediaQueueLoadSoapCallback(AsyncResponse response, Map data = null) {
  String kind = data?.kind?.toString()
  String requestKey = kind == 'playlist' ? 'playlistLoadRequestId' : 'favoriteLoadRequestId'
  if(!kind || data?.requestId?.toString() != runtimeState[requestKey]?.toString()) { return }
  if(isGroupedAndNotCoordinator()) {
    runtimeState.remove(requestKey)
    logDebug("Aborting queued ${kind} load step after becoming a group follower")
    return
  }
  String stage = data.stage?.toString()
  if(response?.status != 200 || response.hasError()) {
    runtimeState.remove(requestKey)
    failMediaQueueLoad(data, "UPnP ${stage == 'clear' ? 'queue clear' : 'enqueue'} failed (${describeSoapFailure(response)})")
    return
  }
  String host = data.host?.toString()
  Map next = new LinkedHashMap(data)
  Map params
  String callback = 'mediaQueueLoadSoapCallback'
  if(stage == 'clear') {
    next.stage = 'enqueue'
    params = getSoapActionParams(host, AVTransport, 'AddURIToQueue', [EnqueuedURI: data.uri?.toString(),
        EnqueuedURIMetaData: data.metadata?.toString(), DesiredFirstTrackNumberEnqueued: 0,
        EnqueueAsNext: false])
  } else if(stage == 'enqueue') {
    next.stage = 'select'
    params = getSoapActionParams(host, AVTransport, 'SetAVTransportURI',
        [CurrentURI: "x-rincon-queue:${data.queueId}#0".toString(), CurrentURIMetaData: ''])
    callback = kind == 'playlist' ? 'playlistLoadSoapCallback' : 'favoriteLoadSoapCallback'
  } else {
    return
  }
  try {
    postSonosSoapAsync(callback, params, next)
  } catch(Exception e) {
    runtimeState.remove(requestKey)
    failMediaQueueLoad(data, "could not send the next UPnP queue step: ${e.message}")
  }
}

void failMediaQueueLoad(Map data, String message) {
  if(data?.kind == 'playlist') {
    reportPlaylistLoadError(data.mediaId?.toString(), 'UPNP_LOAD_FAILED', message)
  } else {
    logWarn("UPnP load of favorite ${data?.mediaId} failed: ${message}")
  }
}

void favoriteLoadSoapCallback(AsyncResponse response, Map data = null) {
  if(data?.requestId?.toString() != runtimeState.favoriteLoadRequestId?.toString()) { return }
  runtimeState.remove('favoriteLoadRequestId')
  if(isGroupedAndNotCoordinator()) {
    logDebug("Ignoring UPnP favorite load completion for ${data?.favoriteId} after becoming a group follower")
    return
  }
  if(response?.status != 200 || response.hasError()) {
    logWarn("UPnP load of favorite ${data?.favoriteId} failed (${describeSoapFailure(response)})")
    return
  }
  logDebug("Sonos accepted UPnP load of favorite ${data?.favoriteId}")
  // Apply play modes only after the new source loads; radio and similar sources reject them (UPnP 712).
  if(data?.playModes instanceof Map && !((Map)data.playModes).isEmpty()) {
    playerSetPlayModes((Map)data.playModes, data.playModeRequestedAt as Long)
  }
  if(data?.playOnCompletion == true) { playerPlay() }
}

void scheduleAmazonMusicAutoPlay() {
  runIn(3, 'playerPlay', [overwrite: true])
}

void cancelPendingAmazonMusicAutoPlay() {
  unschedule('playerPlay')
}

void playerLoadPlaylist(String playlistId, String action, Boolean repeat, Boolean repeatOne, Boolean shuffle, Boolean crossfade, Boolean playOnCompletion) {
  if(playOnCompletion == true) { invalidateGroupAnnouncementStream('PLAYLIST_LOAD_REQUESTED') }
  Map<String, Boolean> playModes = buildRequestedPlayModes(repeat, repeatOne, shuffle, crossfade)
  loadPlaylistOverUpnp([playlistId: playlistId, action: action, playModes: playModes,
      playOnCompletion: playOnCompletion, attempts: 0,
      playModeRequestedAt: currentPlayModeSequence()])

}

void loadPlaylistOverUpnp(Map request) {
  if(!(request instanceof Map)) { return }
  String playlistId = request.playlistId?.toString()
  Map playlist = getPlaylistsMap().get(playlistId)
  if(playlist == null) {
    Integer attempts = (request.attempts ?: 0) as Integer
    if(attempts < 2) {
      request.attempts = attempts + 1
      getPlaylists()
      runIn(3, 'loadPlaylistOverUpnp', [overwrite: true, data: new LinkedHashMap(request)])
    } else {
      reportPlaylistLoadError(playlistId, 'ERROR_NOT_FOUND', 'The playlist was not found in the UPnP saved-playlist list.')
    }
    return
  }
  String uri = playlist.upnpUri?.toString()
  // Saved playlists (SQ:) carry no r:resMD; Sonos is sent empty metadata for them.
  String metadata = playlist.upnpMetadata?.toString() ?: ''
  if(!uri) {
    reportPlaylistLoadError(playlistId, 'ERROR_UNSUPPORTED', 'The UPnP playlist entry did not include a usable resource URI.')
    return
  }
  String action = request.action?.toString()?.toUpperCase(Locale.ROOT) ?: 'REPLACE'
  if(action == 'INSERT') { action = 'INSERT_NEXT' }
  if(!(action in ['REPLACE', 'APPEND', 'INSERT_NEXT'])) {
    reportPlaylistLoadError(playlistId, 'ERROR_UNSUPPORTED', "UPnP playlist loading does not yet support queue action ${action}.")
    return
  }
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) { reportPlaylistLoadError(playlistId, 'ERROR_OFFLINE', 'Local UPnP host is unavailable.'); return }
  Map<String, Boolean> playModes = request.playModes instanceof Map
      ? (Map<String, Boolean>)request.playModes : [:]
  Boolean queueLoad = action == 'REPLACE' && isQueueOnlyUri(uri)
  String queueId = getId()
  if(queueLoad && !queueId) {
    reportPlaylistLoadError(playlistId, 'ERROR_UNSUPPORTED', "This player's Sonos ID is unknown, so its queue cannot be selected.")
    return
  }
  Map params
  String callback = 'playlistLoadSoapCallback'
  if(queueLoad) {
    params = getSoapActionParams(host, AVTransport, 'RemoveAllTracksFromQueue')
    callback = 'mediaQueueLoadSoapCallback'
  } else if(action == 'REPLACE') {
    params = getSoapActionParams(host, AVTransport, 'SetAVTransportURI', [CurrentURI: uri, CurrentURIMetaData: metadata])
  } else {
    params = getSoapActionParams(host, AVTransport, 'AddURIToQueue', [EnqueuedURI: uri,
        EnqueuedURIMetaData: metadata, DesiredFirstTrackNumberEnqueued: 0,
        EnqueueAsNext: action == 'INSERT_NEXT'])
  }
  if(action == 'REPLACE' || request.playOnCompletion == true) {
    recordStreamTransportIntent(action == 'REPLACE' ? 'loadPlaylist' : 'loadPlaylistAppend')
  }
  String requestId = UUID.randomUUID().toString()
  runtimeState.playlistLoadRequestId = requestId
  Map data = [requestId: requestId,
      playlistId: playlistId, action: action, playModes: playModes,
      playModeRequestedAt: request.playModeRequestedAt,
      playOnCompletion: request.playOnCompletion == true]
  if(queueLoad) {
    data.putAll([kind: 'playlist', mediaId: playlistId, stage: 'clear', host: host, uri: uri,
        metadata: metadata, queueId: queueId])
  }
  postSonosSoapAsync(callback, params, data)
}

void playlistLoadSoapCallback(AsyncResponse response, Map data = null) {
  if(data?.requestId?.toString() != runtimeState.playlistLoadRequestId?.toString()) { return }
  runtimeState.remove('playlistLoadRequestId')
  if(isGroupedAndNotCoordinator()) {
    logDebug("Ignoring UPnP playlist load completion for ${data?.playlistId} after becoming a group follower")
    return
  }
  if(response?.status != 200 || response.hasError()) {
    reportPlaylistLoadError(data?.playlistId?.toString(), 'UPNP_LOAD_FAILED',
        "UPnP load failed (${describeSoapFailure(response)})")
    return
  }
  if(data?.playModes instanceof Map && !((Map)data.playModes).isEmpty()) {
    playerSetPlayModes((Map)data.playModes, data.playModeRequestedAt as Long)
  }
  if(data?.playOnCompletion == true) { playerPlay() }
}

/** Explicit zero (including the -1 public-command sentinel) stays silent despite a TTS boost. */
@CompileStatic
static Integer calculateAnnouncementVolume(BigDecimal requestedVolume, Integer currentVolume, Integer boost) {
  if(requestedVolume != null && requestedVolume.compareTo(BigDecimal.valueOf(-1L)) == 0) { return 0 }
  if(requestedVolume != null && requestedVolume.compareTo(BigDecimal.ZERO) == 0) { return 0 }
  BigDecimal baseVolume = requestedVolume != null ? requestedVolume : new BigDecimal(currentVolume)
  return Math.max(0, Math.min(roundVolume(baseVolume + boost), 100))
}

@CompileStatic
static Integer roundVolume(BigDecimal volume) {
  return volume.setScale(0, RoundingMode.HALF_UP).intValue()
}

@CompileStatic
static BigDecimal resolveExplicitVolumeSentinel(BigDecimal volume) {
  if(volume != null && volume.compareTo(BigDecimal.valueOf(-1L)) == 0) { return BigDecimal.ZERO }
  return volume
}

@CompileStatic
Integer getAnnouncementVolume(BigDecimal requestedVolume, Boolean useGroupVolume = false) {
  Integer currentVolume = useGroupVolume && isGroupedAndCoordinator() ? getGroupVolumeState() : null
  if(currentVolume == null) { currentVolume = getPlayerVolume() }
  Integer boost = getTTSBoostAmount()
  Integer resolvedVolume = calculateAnnouncementVolume(requestedVolume, currentVolume, boost)
  logDebug("Announcement volume: requested=${requestedVolume}, current=${currentVolume}, boost=${boost}, resolved=${resolvedVolume}")
  return resolvedVolume
}

@CompileStatic
void playerLoadAudioClipHighPriority(String uri = null, BigDecimal volume = null, String correlationId = null,
    Integer duration = 0, Boolean chimeBeforeTTS = false, Boolean applyTtsBoost = false) {
  if(deferCommandToParentDuringGroupOperation('loadHighPriorityAudioClip',
      [uri, volume, correlationId, duration, chimeBeforeTTS == true, applyTtsBoost == true])) { return }
  if(!uri || getIsMuted()) { return }
  Boolean isTts = applyTtsBoost == true
  sendParentAppRequest('enqueueAudioClip', [uri: uri, volume: volume, duration: duration ?: 0,
    correlationId: correlationId ?: UUID.randomUUID().toString(), priority: 'HIGH',
    chimeBeforeTTS: isTts && chimeBeforeTTS == true, applyTtsBoost: isTts, isTts: isTts,
    origin: isTts ? 'player-high-priority-tts' : 'player-high-priority-track'])
}

@CompileStatic
void playerLoadAudioClip(String uri = null, BigDecimal volume = null, Integer duration = 0, String correlationId = null,
    Boolean chimeBeforeTTS = false, Boolean applyTtsBoost = false) {
  if(deferCommandToParentDuringGroupOperation('loadAudioClip',
      [uri, volume, duration, correlationId, chimeBeforeTTS == true, applyTtsBoost == true])) { return }
  if(!uri || getIsMuted()) { return }
  Boolean isTts = applyTtsBoost == true
  sendParentAppRequest('enqueueAudioClip', [uri: uri, volume: volume, duration: duration ?: 0,
    correlationId: correlationId ?: UUID.randomUUID().toString(), priority: 'REGULAR',
    chimeBeforeTTS: isTts && chimeBeforeTTS == true, applyTtsBoost: isTts, isTts: isTts,
    origin: isTts ? 'player-tts' : 'player-track'])
}

void playerGetGroupsFull() {
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) { logWarn('Cannot query Sonos groups: local UPnP host is unavailable'); return }
  Map params = getSoapActionParams(host, ZoneGroupTopology, 'GetZoneGroupState')
  Long requestedAt = now()
  logDebug('Querying Sonos group topology through ZoneGroupTopology.GetZoneGroupState')
  postAsyncHttp('zoneGroupTopologySoapCallback', params, [requestedAt: requestedAt])
}

void zoneGroupTopologySoapCallback(AsyncResponse response, Map data = null) {
  if(response?.status != 200 || response.hasError()) {
    logWarn("UPnP group topology query failed (HTTP ${response?.status}): ${response?.getErrorMessage()}")
    return
  }
  try {
    GPathResult envelope = new XmlSlurper().parseText(response.getData()?.toString() ?: '')
    String zoneGroupState = findSoapBodyField(envelope, 'ZoneGroupState')
    if(!isPlausibleXmlPayload(zoneGroupState)) {
      logWarn('UPnP group topology response did not contain ZoneGroupState XML')
      return
    }
    String propertyset = '<propertyset><property><ZoneGroupState>' +
        StringEscapeUtils.escapeXml10(zoneGroupState) + '</ZoneGroupState></property></propertyset>'
    Map topology = parseZgtFullSnapshot(propertyset)
    if(!(topology?.groups instanceof List)) {
      logWarn('Could not parse groups from UPnP ZoneGroupState response')
      return
    }
    Long requestedAt = data?.requestedAt instanceof Number ? ((Number)data.requestedAt).longValue() : null
    processZoneGroupTopologyMessages(propertyset, new LinkedHashSet<String>(), requestedAt)
    List<Map> groups = (List<Map>)topology.groups
    List<Map> ledgerGroups = groups.collect { Map group ->
      List<Map> members = group.members instanceof List ? (List<Map>)group.members : []
      [id: group.groupId, name: group.groupName, coordinatorId: group.coordinatorId,
       playerIds: members.findAll { Map member -> member.invisible != true }.collect { Map member -> member.playerId?.toString() }]
    }
    Map current = ledgerGroups.find { Map group -> (group.playerIds as List).contains(getId()) }
    if(current != null) {
      emitGroupTopologyOperationEvent('groups', [groupId: current.id, coordinatorId: current.coordinatorId,
        playerIds: current.playerIds ?: []])
    }
    logDebug("Loaded ${groups.size()} Sonos groups through UPnP ZoneGroupTopology")
  } catch(Exception e) {
    logWarn("Could not parse UPnP group topology response: ${e.message}")
  }
}

@CompileStatic
void playerCreateNewGroup() {
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) { logWarn('Cannot create a standalone Sonos group: local UPnP host is unavailable'); return }
  Map params = getSoapActionParams(host, AVTransport, 'BecomeCoordinatorOfStandaloneGroup')
  logDebug("Creating a standalone Sonos group for ${getId()} through AVTransport")
  postSonosSoapAsync('groupControlSoapCallback', params, [operation: 'createStandalone', playerId: getId()])
}

@CompileStatic
void playerCreateGroup(List<String> playerIds, String musicContextGroupId = null) {
  List<String> requestedPlayers = (playerIds ?: []).findAll { String id -> id }.unique()
  String coordinatorId = requestedPlayers ? requestedPlayers[0] : getId()
  if(coordinatorId != getId()) {
    logWarn("Cannot create group with coordinator ${coordinatorId} from player ${getId()}; invoke the selected coordinator")
    return
  }
  if(requestedPlayers.size() <= 1) {
    playerCreateNewGroup()
    return
  }
  if(musicContextGroupId) {
    logDebug("UPnP group formation uses the selected coordinator playback context; musicContextGroupId=${musicContextGroupId}")
  }
  List<String> currentMembers = getGroupPlayerIds()
  List<String> toRemove = currentMembers.findAll { String id -> !requestedPlayers.contains(id) }
  List<String> toAdd = requestedPlayers.findAll { String id -> id != coordinatorId && !currentMembers.contains(id) }
  playerModifyGroupMembers(toAdd, toRemove)
}

/** Hubitat command wrapper for app-originated topology calls. */
void playerCreateGroupRequest(String requestJson) {
  Map request = parseTopologyCommandRequest(requestJson)
  List args = request.args instanceof List ? (List)request.args : []
  List<String> playerIds = args && args[0] instanceof List
      ? ((List)args[0]).collect { Object id -> id?.toString() }.findAll { String id -> id } : []
  String musicContextGroupId = args.size() > 1 ? args[1]?.toString() : null
  playerCreateGroup(playerIds, musicContextGroupId)
}

/** Hubitat command wrapper for app-originated topology calls. */
void playerModifyGroupMembersRequest(String requestJson) {
  Map request = parseTopologyCommandRequest(requestJson)
  List args = request.args instanceof List ? (List)request.args : []
  List<String> playerIdsToAdd = args && args[0] instanceof List
      ? ((List)args[0]).collect { Object id -> id?.toString() }.findAll { String id -> id } : []
  List<String> playerIdsToRemove = args.size() > 1 && args[1] instanceof List
      ? ((List)args[1]).collect { Object id -> id?.toString() }.findAll { String id -> id } : []
  Map<String, Map> expectedTopology = args.size() > 2 && args[2] instanceof Map
      ? (Map<String, Map>)args[2] : null
  playerModifyGroupMembers(playerIdsToAdd, playerIdsToRemove, expectedTopology)
}

Map parseTopologyCommandRequest(String requestJson) {
  if(!requestJson) { return [:] }
  try {
    Object parsed = new JsonSlurper().parseText(requestJson)
    return parsed instanceof Map ? (Map)parsed : [:]
  } catch(Exception e) {
    logWarn("Ignoring invalid topology command request: ${e.message}")
    return [:]
  }
}

@CompileStatic
void sendCreateGroupRequest(List<String> playerIds, String musicContextGroupId = null) {
  playerCreateGroup(playerIds, musicContextGroupId)
}

@CompileStatic
void playerModifyGroupMembers(List<String> playerIdsToAdd = [], List<String> playerIdsToRemove = [],
    Map<String, Map> expectedTopology = null) {
  modifyGroupMembersWithTopologyRetry(playerIdsToAdd, playerIdsToRemove, expectedTopology, 0)
}

@CompileStatic
private void modifyGroupMembersWithTopologyRetry(List<String> playerIdsToAdd, List<String> playerIdsToRemove,
    Map<String, Map> expectedTopology, Integer retryAttempt) {
  List<String> playersToAdd = playerIdsToAdd != null ? playerIdsToAdd : new ArrayList<String>()
  List<String> playersToRemove = playerIdsToRemove != null ? playerIdsToRemove : new ArrayList<String>()
  String coordinatorId = getGroupCoordinatorId() ?: getId()
  String coordinatorHost = getLocalUpnpHostForGroupOperation()
  if(!coordinatorHost) { logWarn('Cannot modify Sonos group: local UPnP host is unavailable'); return }

  playersToRemove.each { String playerId ->
    if(playerId == coordinatorId) {
      String delegatedCoordinator = expectedTopology?.values()?.find { Map expected ->
        expected?.coordinatorId?.toString() && expected.coordinatorId.toString() != coordinatorId
      }?.coordinatorId?.toString()
      if(!delegatedCoordinator) {
        delegatedCoordinator = playersToAdd.find { String id -> id != coordinatorId }
      }
      if(!delegatedCoordinator) {
        logWarn("Cannot remove current group coordinator ${coordinatorId} without a target coordinator")
        return
      }
      Map expectedGroup = expectedTopology?.get(delegatedCoordinator) instanceof Map
          ? (Map)expectedTopology[delegatedCoordinator]
          : (expectedTopology?.values()?.find { Map expected -> expected?.coordinatorId?.toString() == delegatedCoordinator } as Map ?: [:])
      List<String> expectedMembers = expectedGroup.memberIds instanceof List
          ? ((List)expectedGroup.memberIds).collect { Object id -> id?.toString() } : []
      Boolean rejoin = expectedMembers.contains(coordinatorId)
      Map params = getSoapActionParams(coordinatorHost, AVTransport, 'DelegateGroupCoordinationTo',
          [NewCoordinator: delegatedCoordinator, RejoinGroup: rejoin])
      logDebug("Delegating Sonos group coordination from ${coordinatorId} to ${delegatedCoordinator}; rejoin=${rejoin}")
      postSonosSoapAsync('groupControlSoapCallback', params, [operation: 'delegateCoordinator',
          playerId: coordinatorId, coordinatorId: delegatedCoordinator, rejoinGroup: rejoin])
      return
    }
    Map expectedGroup = expectedTopology?.get(playerId) instanceof Map
        ? (Map)expectedTopology[playerId]
        : (expectedTopology?.values()?.find { Map expected -> expected?.coordinatorId?.toString() == playerId } as Map ?: [:])
    if(expectedGroup.coordinatorId?.toString() == playerId && playerId != coordinatorId) {
      List<String> expectedMembers = expectedGroup.memberIds instanceof List
          ? ((List)expectedGroup.memberIds).collect { Object id -> id?.toString() } : []
      Boolean rejoin = expectedMembers.contains(coordinatorId)
      Map params = getSoapActionParams(coordinatorHost, AVTransport, 'DelegateGroupCoordinationTo',
          [NewCoordinator: playerId, RejoinGroup: rejoin])
      postSonosSoapAsync('groupControlSoapCallback', params, [operation: 'delegateCoordinator',
          playerId: coordinatorId, coordinatorId: playerId, rejoinGroup: rejoin])
      return
    }
    String targetHost = getTopologyMemberHost(playerId)
    if(!targetHost) {
      logWarn("Cannot detach ${playerId} from the Sonos group because its UPnP location is not in the topology cache")
      queueGroupMemberTopologyRetry(playersToAdd, playersToRemove, expectedTopology, retryAttempt)
      reportGroupRequest(playerId, 'the request was not sent because Sonos has not reported an address for this speaker')
      return
    }
    Map params = getSoapActionParams(targetHost, AVTransport, 'BecomeCoordinatorOfStandaloneGroup')
    logDebug("Detaching ${playerId} into a standalone Sonos group through AVTransport")
    postSonosSoapAsync('groupControlSoapCallback', params, [operation: 'detachMember', playerId: playerId])
  }

  playersToAdd.findAll { String playerId -> playerId != coordinatorId }.each { String playerId ->
    String targetHost = getTopologyMemberHost(playerId)
    if(!targetHost) {
      logWarn("Cannot add ${playerId} to ${coordinatorId}: its UPnP location is not in the topology cache")
      queueGroupMemberTopologyRetry(playersToAdd, playersToRemove, expectedTopology, retryAttempt)
      reportGroupRequest(playerId, 'the request was not sent because Sonos has not reported an address for this speaker')
      return
    }
    Map params = getSoapActionParams(targetHost, AVTransport, 'SetAVTransportURI',
        [CurrentURI: "x-rincon:${coordinatorId}", CurrentURIMetaData: ''])
    logDebug("Adding ${playerId} to Sonos group ${getGroupId()} through UPnP SetAVTransportURI")
    postSonosSoapAsync('groupControlSoapCallback', params, [operation: 'addMember',
        playerId: playerId, coordinatorId: coordinatorId])
  }
}

/** Re-fetch topology, then retry a group mutation whose sibling host was not cached yet. */
private void queueGroupMemberTopologyRetry(List<String> playersToAdd, List<String> playersToRemove,
    Map<String, Map> expectedTopology, Integer retryAttempt) {
  if(retryAttempt >= 3) {
    logError('Could not resolve a Sonos group member host after 3 topology refresh attempts')
    return
  }
  playerGetGroupsFull()
  Map data = [
    playerIdsToAdd: new ArrayList<String>(playersToAdd ?: []),
    playerIdsToRemove: new ArrayList<String>(playersToRemove ?: []),
    expectedTopology: expectedTopology ?: [:],
    retryAttempt: retryAttempt + 1
  ]
  runIn(2, 'retryGroupMemberTopologyMutation', [overwrite: true, data: data])
}

void retryGroupMemberTopologyMutation(Map data) {
  List<String> playersToAdd = data?.playerIdsToAdd instanceof List
      ? ((List)data.playerIdsToAdd).collect { Object id -> id?.toString() } : []
  List<String> playersToRemove = data?.playerIdsToRemove instanceof List
      ? ((List)data.playerIdsToRemove).collect { Object id -> id?.toString() } : []
  Map<String, Map> expectedTopology = data?.expectedTopology instanceof Map
      ? (Map<String, Map>)data.expectedTopology : [:]
  Integer retryAttempt = data?.retryAttempt instanceof Number ? ((Number)data.retryAttempt).intValue() : 1
  modifyGroupMembersWithTopologyRetry(playersToAdd, playersToRemove, expectedTopology, retryAttempt)
}

@CompileStatic
String getTopologyMemberHost(String playerId) {
  // Sibling hosts come from the transient cache (see field comment); self is always local.
  if(!playerId) { return null }
  if(playerId == getId()) { return getLocalUpnpHostForGroupOperation() }
  return zgtMemberHostByPlayerId.get(playerId)
}

@CompileStatic
void groupControlSoapCallback(AsyncResponse response, Map data = null) {
  if(response?.status != 200 || response.hasError()) {
    logWarn("UPnP group operation ${data?.operation ?: 'unknown'} failed for ${data?.playerId ?: 'unknown player'} (HTTP ${response?.status}): ${response?.getErrorMessage()}")
    reportGroupRequest(data?.playerId?.toString(), describeSoapFailure(response))
    return
  }
  logDebug("UPnP group operation ${data?.operation ?: 'unknown'} was accepted for ${data?.playerId ?: 'unknown player'}")
  reportGroupRequest(data?.playerId?.toString(), null)
}

/** Tell the parent whether a speaker accepted a request to join or leave a group, so its warnings can say why not. */
void reportGroupRequest(String playerId, String error) {
  if(!playerId) { return }
  timedParentCall('playerGroupRequestResult') { parent?.playerGroupRequestResult([playerId: playerId, error: error]) }
}

// =============================================================================
// End Grouping and Ungrouping
// =============================================================================



// =============================================================================
// SOAP Commands
// =============================================================================
@CompileStatic
void setNightMode(Boolean desiredValue) {
  String ip = getLocalUpnpHost()
  Map controlValues = [EQType: 'NightMode', DesiredValue: desiredValue ? 1 : 0]
  Map params = getSoapActionParams(ip, RenderingControl, 'SetEQ', controlValues)
  httpPostAsync(params)
}

@CompileStatic
void setDialogMode(Boolean desiredValue) {
  logDebug('setDialogMode')
  String ip = getLocalUpnpHost()
  Map controlValues = [EQType: 'DialogLevel', DesiredValue: desiredValue ? 1 : 0]
  Map params = getSoapActionParams(ip, RenderingControl, 'SetEQ', controlValues)
  httpPostAsync(params)
}

@CompileStatic
void componentSetBassLocal(DeviceWrapper device, BigDecimal level) {
  String ip = getLocalUpnpHost()
  Map controlValues = [DesiredBass: level]
  Map params = getSoapActionParams(ip, RenderingControl, 'SetBass', controlValues)
  httpPostAsync(params)
}

void localControlCallback(AsyncResponse response, Map data) {
  if (response?.status != 200 || response.hasError()) {
    String upnpErrorData = ''
    try { upnpErrorData = response.getErrorData()?.toString() ?: '' } catch(Exception ignored) { upnpErrorData = '' }
    if(response?.status == 500 && upnpErrorData.contains('712')) {
      logDebug('Sonos rejected a play mode for the current source (UPnP 712 play mode not supported)')
      return
    }
    logError("Request returned HTTP status ${response.status}")
    logError("Request error message: ${response.getErrorMessage()}")
    try{logError("Request ErrorData: ${response.getErrorData()}")} catch(Exception e){}
    try{logErrorJson("Request ErrorJson: ${response.getErrorJson()}")} catch(Exception e){}
    try{logErrorXml("Request ErrorXml: ${response.getErrorXml()}")} catch(Exception e){}
  }
  if(response?.status == 200 && response && response.hasError() == false) {
    logPayloadAtTrace('Successful local HTTP response received; body omitted', "localControlCallback: ${response.getData()}")
  }
}

void postSonosSoapAsync(String callback, Map params) {
  asynchttpPost(callback, params)
}

void postSonosSoapAsync(String callback, Map params, Map data) {
  asynchttpPost(callback, params, data)
}

void httpPostAsync(Map params, String callback = 'localControlCallback') {
  postSonosSoapAsync(callback, params)
}
// =============================================================================
// End SOAP Commands
// =============================================================================



// =============================================================================
// Local Control Component Methods
// =============================================================================
String getLocalUpnpHostForGroupOperation() {
  String localHost = getLocalUpnpHost()
  if(getIsGrouped() && !getIsGroupCoordinator()) {
    // A follower can still be invoked directly by an external automation. Use
    // its local endpoint rather than synchronously looking up the coordinator
    // through the parent app; the parent-mediated group command path resolves
    // the actual coordinator before invoking this operation.
    logDebug("Using local endpoint for grouped follower ${device.displayName}")
  }
  return localHost
}

void componentPlayTextNoRestoreLocal(String text, BigDecimal volume = null, String voice = null) {
  if(isGroupedAndNotCoordinator()) {
    logWarn('Skipping direct stream TTS because this player is now a follower')
    return
  }
  logDebug("${device} play text ${text} (volume ${volume != null ? volume : 'not set'})")
  Map tts = textToSpeech(text, voice)
  String streamUrl = tts?.uri?.toString()
  if(!streamUrl) { logWarn('TTS did not return a stream URI'); return }
  Integer duration = coerceClipDuration(tts?.duration) ?: 30
  Integer previousGroupVolume = getGroupVolumeState()
  if(previousGroupVolume == null) { previousGroupVolume = getPlayerVolume() }
  volume = resolveExplicitVolumeSentinel(volume)
  if(volume != null) {componentSetGroupLevelLocal(volume)}
  String correlationId = UUID.randomUUID().toString()
  runtimeState.directStreamTtsVolumeRestore = [correlationId: correlationId, streamUri: streamUrl,
      duration: duration, previousGroupVolume: previousGroupVolume, announcementVolume: volume as Integer]
  setAVTransportURIAndPlay(streamUrl)
  runIn(Math.max(duration + 2, 5), 'restoreDirectStreamTtsVolume', [overwrite: true,
      data: [correlationId: correlationId]])
}

void restoreDirectStreamTtsVolume(Map data = null) {
  String correlationId = data?.correlationId?.toString()
  Map active = runtimeState.directStreamTtsVolumeRestore instanceof Map
      ? (Map)runtimeState.directStreamTtsVolumeRestore : null
  if(!correlationId || active?.correlationId?.toString() != correlationId) { return }
  if(isExternalPlaybackActive(active.streamUri?.toString())) {
    logDebug("Skipping direct TTS volume restore ${correlationId}; another source is active")
    runtimeState.remove('directStreamTtsVolumeRestore')
    return
  }
  restoreTemporaryAnnouncementVolume(correlationId, active.previousGroupVolume as Integer,
      active.announcementVolume as Integer)
  runtimeState.remove('directStreamTtsVolumeRestore')
}

void scheduleDirectStreamTrackVolumeRestore(Map data = null) {
  String correlationId = data?.correlationId?.toString()
  Map active = runtimeState.directStreamTrackVolumeRestore instanceof Map
      ? (Map)runtimeState.directStreamTrackVolumeRestore : null
  if(!correlationId || active?.correlationId?.toString() != correlationId) { return }
  if(isExternalPlaybackActive(active.streamUri?.toString())) {
    logDebug("Skipping high priority track volume restore ${correlationId}; another source is active")
    runtimeState.remove('directStreamTrackVolumeRestore')
    return
  }
  Integer duration = parseSonosDurationSeconds(getCurrentTrackDuration())
  Long startedAt = active.startedAt instanceof Number ? (active.startedAt as Long) : now()
  if(duration == null || duration <= 0) {
    Integer attempts = (active.durationLookupAttempts ?: 0) as Integer
    if(attempts < 10) {
      active.durationLookupAttempts = attempts + 1
      runtimeState.directStreamTrackVolumeRestore = active
      runIn(2, 'scheduleDirectStreamTrackVolumeRestore', [overwrite: true,
          data: [correlationId: correlationId]])
    } else {
      logWarn("Could not determine the duration of high priority track ${correlationId}; volume will remain at its requested level")
      runtimeState.remove('directStreamTrackVolumeRestore')
    }
    return
  }
  Integer remainingSeconds = Math.max(1, duration - ((now() - startedAt).intdiv(1000L) as Integer) + 2)
  runIn(remainingSeconds, 'restoreDirectStreamTrackVolume', [overwrite: true,
      data: [correlationId: correlationId]])
}

void restoreDirectStreamTrackVolume(Map data = null) {
  String correlationId = data?.correlationId?.toString()
  Map active = runtimeState.directStreamTrackVolumeRestore instanceof Map
      ? (Map)runtimeState.directStreamTrackVolumeRestore : null
  if(!correlationId || active?.correlationId?.toString() != correlationId) { return }
  if(isExternalPlaybackActive(active.streamUri?.toString())) {
    logDebug("Skipping high priority track volume restore ${correlationId}; another source is active")
    runtimeState.remove('directStreamTrackVolumeRestore')
    return
  }
  restoreTemporaryAnnouncementVolume(correlationId, active.previousGroupVolume as Integer,
      active.announcementVolume as Integer)
  runtimeState.remove('directStreamTrackVolumeRestore')
}

/** Stream TTS, then restore the previous transport if this stream still owns playback. */
void componentPlayTextWithRestoreLocal(String text, BigDecimal volume = null, String voice = null) {
  if(!text) { logWarn('No text provided to play'); return }
  Map tts = textToSpeech(text, voice)
  String streamUrl = tts?.uri?.toString()
  if(!streamUrl) { logWarn('TTS did not return a stream URI'); return }
  Integer duration = coerceClipDuration(tts?.duration) ?: 30
  playAnnouncementStream(streamUrl, duration, volume)
}

void playAnnouncementStream(String streamUrl, Integer duration, BigDecimal volume, Boolean applyTtsBoost = true) {
  if(routeGroupedPlaybackCommandToCoordinator('playAnnouncementStream', [streamUrl, duration, volume, applyTtsBoost])) { return }
  BigDecimal resolvedVolume = applyTtsBoost ? (getAnnouncementVolume(volume, true) as BigDecimal) : volume
  componentPlayStreamWithRestoreLocal(streamUrl, duration, resolvedVolume)
}

/** Stream a high priority track. It plays even when the current source cannot be captured for a restore. */
void componentPlayHighPriorityTrackLocal(String uri, BigDecimal volume = null) {
  componentPlayStreamWithRestoreLocal(uri, 0, volume, null, [mustPlay: true])
}

void componentPlayStreamWithRestoreLocal(String streamUrl, Integer duration, BigDecimal volume = null, String retry = null, Map pending = null) {
  if(!streamUrl) { logWarn('TTS did not return a stream URI'); return }
  Boolean mustPlay = pending?.mustPlay == true
  String correlationId = UUID.randomUUID().toString()
  Integer previousGroupVolume = getGroupVolumeState()
  if(previousGroupVolume == null) { previousGroupVolume = getPlayerVolume() }
  volume = resolveExplicitVolumeSentinel(volume)
  Integer announcementVolume = volume as Integer
  Boolean deferred = false
  String snapshotCaptureToken = null
  Long startSeq = null
  String abortReason = null
  Boolean inheritedVolume = false
  synchronized(announcementLock()) {
    Map existingSnapshot = runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] instanceof Map
        ? (Map)runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] : null
    Map previousDirect = runtimeState.directStreamTtsRestore instanceof Map
        ? (Map)runtimeState.directStreamTtsRestore : null
    Boolean reusedExistingSnapshot = existingSnapshot != null && previousDirect != null
    synchronized(runtimeState) {
      if(!consumePendingAnnouncementRetry(retry, pending)) { return }
      Map snapshot = reusedExistingSnapshot
          ? new LinkedHashMap(existingSnapshot)
          : getLastTransportPlaybackSnapshot()
      Map activePending = retry && runtimeState.pendingAnnouncementRequest instanceof Map
          ? (Map)runtimeState.pendingAnnouncementRequest : pending
      Boolean positionReady = activePending?.positionReady == true
      if(retry && activePending?.intentGuid?.toString() &&
          runtimeState.streamTransportIntentGuid?.toString() != activePending.intentGuid.toString()) {
        runtimeState.remove('pendingAnnouncementRequest')
        abortReason = 'superseded-by-newer-transport-intent'
      } else if(isGroupedAndNotCoordinator()) {
        if(retry) { runtimeState.remove('pendingAnnouncementRequest') }
        abortReason = 'player-is-group-follower'
      } else if(retry && snapshot == null) {
        runtimeState.remove('pendingAnnouncementRequest')
        abortReason = 'no-usable-transport-snapshot'
      } else if(snapshot == null) {
        snapshotCaptureToken = reserveDeferredAnnouncement([uri: streamUrl, duration: duration, volume: volume, mustPlay: mustPlay])
        deferred = true
      } else if(!announcementSnapshotUsable(snapshot)) {
        if(retry) {
          runtimeState.remove('pendingAnnouncementRequest')
          abortReason = 'no-usable-transport-snapshot'
        } else {
          snapshotCaptureToken = reserveDeferredAnnouncement([uri: streamUrl, duration: duration, volume: volume, mustPlay: mustPlay])
          deferred = true
        }
      } else if(!reusedExistingSnapshot && needsPositionCapture(snapshot) && !positionReady) {
        Integer attempts = (activePending?.positionAttempts ?: 0) as Integer
        if(retry && attempts >= ANNOUNCEMENT_POSITION_MAX_ATTEMPTS) {
          runtimeState.remove('pendingAnnouncementRequest')
          abortReason = 'position-capture-failed'
        } else {
          String token = retry ?: reserveDeferredAnnouncement([uri: streamUrl, duration: duration, volume: volume, mustPlay: mustPlay], false)
          armAnnouncementPositionCapture(token, snapshot)
          deferred = true
        }
      }
      if(!deferred && abortReason == null) {
        if(reusedExistingSnapshot && existingSnapshot.previousGroupVolume != null) {
          previousGroupVolume = existingSnapshot.previousGroupVolume as Integer
        }
        if(reusedExistingSnapshot && announcementVolume == null && existingSnapshot.announcementVolume != null) {
          announcementVolume = existingSnapshot.announcementVolume as Integer
          inheritedVolume = true
        }
        runtimeState.remove('announcementPlaybackRestore')
        runtimeState.remove('pendingAnnouncementRequest')
        runtimeState.remove('announcementVolumeRestoreVerify')
        snapshot.correlationId = correlationId
        snapshot.announcementUri = streamUrl
        snapshot.previousGroupVolume = previousGroupVolume
        snapshot.announcementVolume = announcementVolume
        snapshot.playModeSequence = currentPlayModeSequence()
        startSeq = currentTransportIntentSeq()
        Long startExternalSeq = currentExternalTransportIntentSeq()
        Long startAvtSeq = stampParentPayload([:]).sequence as Long
        snapshot.startExternalIntentSeq = startExternalSeq
        runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] = snapshot
        runtimeState.directStreamTtsRestore = [correlationId: correlationId, streamUri: streamUrl,
          duration: duration ?: 0, activeObserved: false, previousGroupVolume: previousGroupVolume,
          announcementVolume: announcementVolume, startExternalIntentSeq: startExternalSeq,
          startAvtSeq: startAvtSeq, fallbackGeneration: 1]
      }
    }
  }
  if(abortReason != null) {
    if(mustPlay && abortReason in ['no-usable-transport-snapshot', 'position-capture-failed']) {
      logWarn("Playing high priority track without restoring the current source: ${abortReason}")
      componentLoadStreamUrlLocal(streamUrl, volume, true)
      return
    }
    logWarn("Skipping direct stream TTS: ${abortReason}")
    return
  }
  if(snapshotCaptureToken != null) { dispatchAnnouncementSnapshotCapture(snapshotCaptureToken) }
  if(deferred) { return }
  if(currentTransportIntentSeq() != startSeq) {
    abortSupersededAnnouncementStart(correlationId, false, false, previousGroupVolume, announcementVolume, inheritedVolume)
    return
  }
  Boolean volumeWritten = (volume != null)
  if(volumeWritten) { componentSetGroupLevelLocal(volume) }
  if(!setAVTransportURIAndPlay(streamUrl, null, [directTtsCorrelationId: correlationId], startSeq)) {
    abortSupersededAnnouncementStart(correlationId, false, volumeWritten, previousGroupVolume, announcementVolume, inheritedVolume)
    return
  }
  // Every start schedules its own timer (overwrite: false) carrying its correlation ID. A start that paused
  // after releasing the lock can then neither replace a newer start's timer nor schedule one it no longer
  // owns; a stale timer fails the correlation check in restoreDirectStreamTts.
  Boolean owner
  synchronized(announcementLock()) {
    owner = runtimeState.directStreamTtsRestore instanceof Map &&
        ((Map)runtimeState.directStreamTtsRestore).correlationId?.toString() == correlationId
  }
  if(owner) {
    Integer resolvedDuration = duration instanceof Number ? ((Number)duration).intValue() : 0
    Integer fallbackSeconds = resolvedDuration > 0
        ? Math.max(resolvedDuration + 10, 15)
        : DIRECT_STREAM_UNKNOWN_DURATION_TIMEOUT_SECONDS
    runIn(fallbackSeconds, 'restoreDirectStreamTts', [overwrite: false,
      data: [correlationId: correlationId, fallbackGeneration: 1]])
  }
}

private static Boolean snapshotMatchesAnnouncementUri(Map snapshot, String announcementUri) {
  if(!announcementUri || !(snapshot instanceof Map)) { return false }
  return snapshot.currentUri?.toString() == announcementUri || snapshot.trackUri?.toString() == announcementUri
}

/** Under announcementLock(): remember on the saved source that the announcement ended by a pause. */
private static void markAnnouncementPaused(Map original, String playbackState) {
  if(original != null && playbackState == 'PLAYBACK_STATE_PAUSED') { original.pausedByUser = true }
}

void observeAnnouncementStreamAvt(Map event = null) {
  Map plan = newAnnouncementPlan()
  List<String> triggerDirectRestoreIds = []
  Map rescheduleDirectFallback = null
  synchronized(announcementLock()) {
    List<Map> drained = []
    Map latestSnapshot = null
    synchronized(runtimeState) {
      Object rawPending = runtimeState.remove('pendingAnnouncementAvtEvents')
      if(rawPending instanceof List) { drained.addAll((List<Map>)rawPending) }
      if(runtimeState.lastTransportPlaybackSnapshot instanceof Map) {
        latestSnapshot = new LinkedHashMap((Map)runtimeState.lastTransportPlaybackSnapshot)
      }
    }
    if(event instanceof Map && !drained.any { Map e -> e.is(event) || (e.seq != null && e.seq == event.seq) }) {
      drained.add(event)
    }
    drained.sort { Map a, Map b ->
      Long seqA = a?.seq instanceof Number ? ((Number)a.seq).longValue() : Long.MAX_VALUE
      Long seqB = b?.seq instanceof Number ? ((Number)b.seq).longValue() : Long.MAX_VALUE
      return seqA <=> seqB
    }
    LinkedHashSet<Long> consumedSeqs = runtimeState.consumedAnnouncementAvtSeqs instanceof Set
        ? new LinkedHashSet<Long>((Collection<Long>)runtimeState.consumedAnnouncementAvtSeqs) : new LinkedHashSet<Long>()
    drained.each { Map obs ->
      Map effectiveSnapshot = obs.snapshot instanceof Map ? (Map)obs.snapshot : latestSnapshot
      Long obsSeq = obs.seq instanceof Number ? ((Number)obs.seq).longValue() : null
      if(obsSeq != null) {
        if(consumedSeqs.contains(obsSeq)) { return }
        consumedSeqs.add(obsSeq)
        if(consumedSeqs.size() > 64) {
          List<Long> kept = new ArrayList<Long>(consumedSeqs)
          consumedSeqs = new LinkedHashSet<Long>(kept.subList(kept.size() - 64, kept.size()))
        }
        runtimeState.consumedAnnouncementAvtSeqs = consumedSeqs
      }
      Long stateSeq = obs.stateSeq instanceof Number ? ((Number)obs.stateSeq).longValue() : (obs.playbackState != null ? obsSeq : -1L)
      Long durationSeq = obs.durationSeq instanceof Number ? ((Number)obs.durationSeq).longValue() : (obs.trackDuration != null ? obsSeq : -1L)
      Map storedOriginal = runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] instanceof Map
          ? (Map)runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] : null

      Map announcement = runtimeState.groupAnnouncementStream instanceof Map
          ? (Map)runtimeState.groupAnnouncementStream : null
      if(announcement != null) {
        String correlationId = announcement.correlationId?.toString()
        String ownedUri = announcement.uri?.toString()
        Long startSeq = announcement.startAvtSeq instanceof Number ? ((Number)announcement.startAvtSeq).longValue() : -1L
        Boolean ownedByEvent = (obsSeq == null || startSeq < 0L || obsSeq > startSeq) &&
            (obs.groupOwnerId == null || obs.groupOwnerId.toString() == correlationId)
        if(ownedByEvent) {
          Map original = storedOriginal?.correlationId?.toString() == correlationId ? storedOriginal : null
          String effectivePlaybackState = obs.playbackState?.toString() ?:
              ((stateSeq != null && stateSeq > startSeq) ? mapTransportStateToPlaybackState(effectiveSnapshot?.transportState?.toString()) : null)
          Long effectiveStateSeq = (obs.playbackState != null && obsSeq != null) ? obsSeq : (stateSeq != null ? stateSeq : -1L)
          Boolean matches = snapshotMatchesAnnouncementUri(effectiveSnapshot, ownedUri)
          if(announcement.activeObserved == true && isExternalPlaybackActive(ownedUri, original, effectiveSnapshot)) {
            String replacement = effectiveSnapshot?.trackUri?.toString() ?: effectiveSnapshot?.currentUri?.toString()
            runtimeState.remove('groupAnnouncementStream')
            if(storedOriginal?.correlationId?.toString() == correlationId) {
              runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
            }
            ((List)plan.progress) << [correlationId: correlationId, phase: 'INTERRUPTED', details: [
              externalPlayback: true,
              replacementUri: replacement,
              playbackState: effectivePlaybackState,
              sourceUri: getPlaybackSourceUri()
            ]]
          } else if(matches && effectivePlaybackState in ['PLAYBACK_STATE_PLAYING', 'PLAYBACK_STATE_BUFFERING']) {
            if(announcement.activeObserved != true) {
              announcement.activeObserved = true
              announcement.phase = 'ACTIVE'
              ((List)plan.progress) << [correlationId: correlationId, phase: 'ACTIVE', details: null]
            }
            Long pendingSeq = announcement.pendingTerminalSeq instanceof Number
                ? ((Number)announcement.pendingTerminalSeq).longValue() : null
            if(pendingSeq != null && pendingSeq > effectiveStateSeq) {
              String terminalState = announcement.pendingTerminalState?.toString() ?: 'PLAYBACK_STATE_IDLE'
              markAnnouncementPaused(original, terminalState)
              announcement.phase = 'DONE'
              runtimeState.remove('groupAnnouncementStream')
              ((List)plan.progress) << [correlationId: correlationId, phase: 'DONE', details: [
                playbackState: terminalState,
                termination: terminalState == 'PLAYBACK_STATE_PAUSED' ? 'paused' : 'idle'
              ]]
            } else {
              announcement.remove('pendingTerminalSeq')
              announcement.remove('pendingTerminalState')
            }
          } else if(announcement.activeObserved == true &&
              effectivePlaybackState in ['PLAYBACK_STATE_IDLE', 'PLAYBACK_STATE_PAUSED']) {
            markAnnouncementPaused(original, effectivePlaybackState)
            announcement.phase = 'DONE'
            runtimeState.remove('groupAnnouncementStream')
            ((List)plan.progress) << [correlationId: correlationId, phase: 'DONE', details: [
              playbackState: effectivePlaybackState,
              termination: effectivePlaybackState == 'PLAYBACK_STATE_PAUSED' ? 'paused' : 'idle'
            ]]
          } else if(announcement.activeObserved != true && matches &&
              obs.playbackState in ['PLAYBACK_STATE_IDLE', 'PLAYBACK_STATE_PAUSED']) {
            Long prevPending = announcement.pendingTerminalSeq instanceof Number
                ? ((Number)announcement.pendingTerminalSeq).longValue() : -1L
            if(effectiveStateSeq > prevPending) {
              announcement.pendingTerminalSeq = effectiveStateSeq
              announcement.pendingTerminalState = obs.playbackState.toString()
            }
          }
        }
      }

      storedOriginal = runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] instanceof Map
          ? (Map)runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] : null
      Map direct = runtimeState.directStreamTtsRestore instanceof Map
          ? (Map)runtimeState.directStreamTtsRestore : null
      if(direct != null) {
        String directId = direct.correlationId?.toString()
        String directUri = direct.streamUri?.toString()
        Long startSeq = direct.startAvtSeq instanceof Number ? ((Number)direct.startAvtSeq).longValue() : -1L
        Boolean ownedByEvent = (obsSeq == null || startSeq < 0L || obsSeq > startSeq) &&
            (obs.directOwnerId == null || obs.directOwnerId.toString() == directId)
        if(ownedByEvent) {
          Map original = storedOriginal?.correlationId?.toString() == directId ? storedOriginal : null
          String effectivePlaybackState = obs.playbackState?.toString() ?:
              ((stateSeq != null && stateSeq > startSeq) ? mapTransportStateToPlaybackState(effectiveSnapshot?.transportState?.toString()) : null)
          Long effectiveStateSeq = (obs.playbackState != null && obsSeq != null) ? obsSeq : (stateSeq != null ? stateSeq : -1L)
          String effectiveTrackDuration = obs.trackDuration?.toString() ?:
              ((durationSeq != null && durationSeq > startSeq) ? effectiveSnapshot?.trackDuration?.toString() : null)
          Boolean matchesDirect = snapshotMatchesAnnouncementUri(effectiveSnapshot, directUri)
          if(direct.activeObserved == true && isExternalPlaybackActive(directUri, original, effectiveSnapshot)) {
            runtimeState.remove('directStreamTtsRestore')
            if(storedOriginal?.correlationId?.toString() == directId) {
              runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
            }
          } else if(matchesDirect && effectivePlaybackState in ['PLAYBACK_STATE_PLAYING', 'PLAYBACK_STATE_BUFFERING']) {
            direct.activeObserved = true
            Integer existingDuration = direct.duration instanceof Number ? ((Number)direct.duration).intValue() : 0
            if(existingDuration <= 0 && effectiveTrackDuration) {
              Integer parsedSeconds = parseSonosDurationSeconds(effectiveTrackDuration)
              if(parsedSeconds != null && parsedSeconds > 0) {
                direct.duration = parsedSeconds
                Integer nextGeneration = (direct.fallbackGeneration instanceof Number
                    ? ((Number)direct.fallbackGeneration).intValue() : 1) + 1
                direct.fallbackGeneration = nextGeneration
                rescheduleDirectFallback = [correlationId: directId, fallbackGeneration: nextGeneration,
                    seconds: Math.max(parsedSeconds + 10, 15)]
              }
            }
            Long pendingSeq = direct.pendingTerminalSeq instanceof Number
                ? ((Number)direct.pendingTerminalSeq).longValue() : null
            if(pendingSeq != null && pendingSeq > effectiveStateSeq) {
              markAnnouncementPaused(original, direct.pendingTerminalState?.toString())
              direct.remove('pendingTerminalSeq')
              direct.remove('pendingTerminalState')
              if(!(directId in triggerDirectRestoreIds)) { triggerDirectRestoreIds << directId }
            } else {
              direct.remove('pendingTerminalSeq')
              direct.remove('pendingTerminalState')
            }
          } else if(direct.activeObserved == true &&
              effectivePlaybackState in ['PLAYBACK_STATE_IDLE', 'PLAYBACK_STATE_PAUSED']) {
            markAnnouncementPaused(original, effectivePlaybackState)
            if(!(directId in triggerDirectRestoreIds)) { triggerDirectRestoreIds << directId }
          } else if(direct.activeObserved == true && matchesDirect && effectiveTrackDuration) {
            Integer existingDuration = direct.duration instanceof Number ? ((Number)direct.duration).intValue() : 0
            if(existingDuration <= 0) {
              Integer parsedSeconds = parseSonosDurationSeconds(effectiveTrackDuration)
              if(parsedSeconds != null && parsedSeconds > 0) {
                direct.duration = parsedSeconds
                Integer nextGeneration = (direct.fallbackGeneration instanceof Number
                    ? ((Number)direct.fallbackGeneration).intValue() : 1) + 1
                direct.fallbackGeneration = nextGeneration
                rescheduleDirectFallback = [correlationId: directId, fallbackGeneration: nextGeneration,
                    seconds: Math.max(parsedSeconds + 10, 15)]
              }
            }
          } else if(direct.activeObserved != true && matchesDirect &&
              obs.playbackState in ['PLAYBACK_STATE_IDLE', 'PLAYBACK_STATE_PAUSED']) {
            Long prevPending = direct.pendingTerminalSeq instanceof Number
                ? ((Number)direct.pendingTerminalSeq).longValue() : -1L
            if(effectiveStateSeq > prevPending) {
              direct.pendingTerminalSeq = effectiveStateSeq
              direct.pendingTerminalState = obs.playbackState.toString()
            }
          }
        }
      }
    }
  }
  executeAnnouncementPlan(plan)
  if(rescheduleDirectFallback != null && !(rescheduleDirectFallback.correlationId in triggerDirectRestoreIds)) {
    runIn(rescheduleDirectFallback.seconds as Integer, 'restoreDirectStreamTts',
        [overwrite: false, data: [correlationId: rescheduleDirectFallback.correlationId,
            fallbackGeneration: rescheduleDirectFallback.fallbackGeneration]])
  }
  triggerDirectRestoreIds.each { String id ->
    restoreDirectStreamTts([correlationId: id])
  }
}

void restoreDirectStreamTts(Map data = null) {
  String correlationId = data?.correlationId?.toString()
  Map volumeRestore = null
  Boolean restorePlayback = false
  Boolean tookOver = false
  Boolean externalIntent = false
  synchronized(announcementLock()) {
    Map active = runtimeState.directStreamTtsRestore instanceof Map
        ? (Map)runtimeState.directStreamTtsRestore : null
    if(!correlationId || active?.correlationId?.toString() != correlationId) { return }
    Integer expectedGen = data?.fallbackGeneration instanceof Number ? ((Number)data.fallbackGeneration).intValue() : null
    Integer currentGen = active.fallbackGeneration instanceof Number ? ((Number)active.fallbackGeneration).intValue() : null
    if(expectedGen != null && currentGen != null && expectedGen != currentGen) {
      logDebug("Ignoring obsolete direct stream restore timer ${correlationId} (generation=${expectedGen}, current=${currentGen})")
      return
    }
    Map snapshot = runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] instanceof Map
        ? (Map)runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] : null
    Map original = snapshot?.correlationId?.toString() == correlationId ? snapshot : null
    Boolean otherSourcePlaying = isExternalPlaybackActive(active.streamUri?.toString(), original)
    Boolean supersededByIntent = !otherSourcePlaying && isAnnouncementSupersededByExternalIntent(original ?: active)
    Boolean unknownDuration = !(active.duration instanceof Number) || ((Number)active.duration).intValue() <= 0
    Map transport = getLastTransportPlaybackSnapshot()
    if(expectedGen != null && unknownDuration && !otherSourcePlaying && !supersededByIntent &&
        transport?.transportState == 'PLAYING' && snapshotMatchesAnnouncementUri(transport, active.streamUri?.toString())) {
      logDebug("Direct stream ${correlationId} has no known duration and is still playing; checking again later")
      runIn(DIRECT_STREAM_UNKNOWN_DURATION_TIMEOUT_SECONDS, 'restoreDirectStreamTts', [overwrite: false, data: data])
      return
    }
    runtimeState.remove('directStreamTtsRestore')
    if(otherSourcePlaying) {
      tookOver = true
      if(runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.correlationId == correlationId) {
        runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
      }
    } else if(supersededByIntent) {
      externalIntent = true
      if(runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.correlationId == correlationId) {
        runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
      }
      Integer prevVol = active.previousGroupVolume as Integer
      Integer annVol = active.announcementVolume as Integer
      volumeRestore = [previousVolume: prevVol, announcementVolume: annVol,
          forceRestore: shouldAllowLaggedVolumeRestore(prevVol, annVol)]
    } else {
      restorePlayback = true
      volumeRestore = [previousVolume: active.previousGroupVolume as Integer,
          announcementVolume: active.announcementVolume as Integer, forceRestore: false]
    }
  }
  if(tookOver) {
    logDebug("Skipping direct TTS playback restore ${correlationId}; another source took over")
    return
  }
  if(externalIntent) {
    logDebug("Skipping direct TTS playback restore ${correlationId}; a newer transport command superseded it")
    restoreTemporaryAnnouncementVolume(correlationId, volumeRestore.previousVolume as Integer,
        volumeRestore.announcementVolume as Integer, volumeRestore.forceRestore == true)
    return
  }
  if(restorePlayback) {
    restoreTemporaryAnnouncementVolume(correlationId, volumeRestore.previousVolume as Integer,
        volumeRestore.announcementVolume as Integer, volumeRestore.forceRestore == true)
    restoreGroupAnnouncementPlayback(correlationId)
  }
}

void removeAllTracksFromQueue(String callbackMethod = 'localControlCallback') {
  String ip = getLocalUpnpHostForGroupOperation()
  if(ip == null || ip.isEmpty()) {
    logWarn("removeAllTracksFromQueue: could not determine group coordinator UPnP host for ${device.displayName}; skipping")
    return
  }
  Map params = getSoapActionParams(ip, AVTransport, 'RemoveAllTracksFromQueue')
  postSonosSoapAsync(callbackMethod, params)
}

/** Monotonic count of recorded transport intents; unlike the intent GUID it is never consumed. */
Long currentTransportIntentSeq() {
  synchronized(getRuntimeState()) {
    Object value = runtimeState.streamTransportIntentSeq
    return value instanceof Number ? ((Number)value).longValue() : 0L
  }
}

/** Monotonic count of external/user transport commands (excludes an active announcement's own load/play). */
Long currentExternalTransportIntentSeq() {
  synchronized(getRuntimeState()) {
    Object value = runtimeState.externalStreamTransportIntentSeq
    return value instanceof Number ? ((Number)value).longValue() : 0L
  }
}

private Boolean isAnnouncementSupersededByExternalIntent(Map state) {
  Long seq = state?.startExternalIntentSeq instanceof Number
      ? ((Number)state.startExternalIntentSeq).longValue() : null
  return seq != null && currentExternalTransportIntentSeq() > seq
}

private Boolean shouldAllowLaggedVolumeRestore(Integer previousVolume, Integer announcementVolume) {
  if(previousVolume == null || announcementVolume == null || previousVolume == announcementVolume) { return false }
  Integer currentVolume = getGroupVolumeState()
  if(currentVolume == null) {
    Object raw = this.device.currentValue('volume')
    currentVolume = raw instanceof Number ? ((Number)raw).intValue() : null
  }
  return currentVolume == null || currentVolume == previousVolume || currentVolume == announcementVolume
}

private Boolean isExternalTakeoverDuringRestore(Map active, Map snapshot) {
  String announcementUri = snapshot?.announcementUri?.toString()
  if(active?.uriRestored != true) {
    return isExternalPlaybackActive(announcementUri, snapshot)
  }
  Map current = getLastTransportPlaybackSnapshot()
  String currentUri = current?.currentUri?.toString()
  if(!currentUri || currentUri.startsWith('x-rincon:RINCON_')) { return false }
  String originalUri = snapshot?.currentUri?.toString()
  String restoredUri = active?.restoredUri?.toString()
  return currentUri != originalUri && currentUri != restoredUri && currentUri != announcementUri
}

private void stashCancelledGroupAnnouncement(Map cancelled) {
  if(cancelled?.group == true && cancelled.id && cancelled.token) {
    Map ids = runtimeState.cancelledGroupAnnouncements instanceof Map
        ? new LinkedHashMap((Map)runtimeState.cancelledGroupAnnouncements) : [:]
    ids[cancelled.token.toString()] = cancelled.id.toString()
    runtimeState.cancelledGroupAnnouncements = ids
  }
  runtimeState.remove('pendingAnnouncement')
  runtimeState.remove('pendingAnnouncementRequest')
}

/** A transport command issued after the restore began owns the transport; the restore must not overwrite it. */
private Boolean announcementRestoreSuperseded(Map active) {
  Long seq = active?.intentSeq instanceof Number ? ((Number)active.intentSeq).longValue() : null
  return seq != null && currentTransportIntentSeq() > seq
}

// Keep the latest intent separate from HTTP completion order. A GUID identifies
// one intent; equality, rather than GUID sorting, determines callback ownership.
String recordStreamTransportIntent(String command, Boolean countAsExternalIntent = true) {
  synchronized(getRuntimeState()) {
    // A group announcement cancelled while deferred must still tell the parent; its retry timer reports it.
    stashCancelledGroupAnnouncement(runtimeState.pendingAnnouncementRequest instanceof Map
        ? (Map)runtimeState.pendingAnnouncementRequest : null)
    String guid = UUID.randomUUID().toString()
    runtimeState.streamTransportIntentGuid = guid
    Long nextSeq = currentTransportIntentSeq() + 1L
    runtimeState.streamTransportIntentSeq = nextSeq
    if(countAsExternalIntent) {
      runtimeState.externalStreamTransportIntentSeq = currentExternalTransportIntentSeq() + 1L
      runtimeState.lastExternalTransportCommand = command
    }
    logDebug("Stream transport intent command=${command} guid=${guid}")
    return guid
  }
}

/**
 * Load a stream and play it. An announcement passes the intent sequence it validated: the check and the new
 * intent are one critical section, so a command issued after validation is never overwritten. Returns false
 * (nothing sent) when a newer transport intent exists.
 */
Boolean setAVTransportURIAndPlay(String currentURI, String currentURIMetaData = null, Map callbackData = null,
    Long expectedIntentSeq = null) {
  String guid
  synchronized(getRuntimeState()) {
    if(expectedIntentSeq != null && currentTransportIntentSeq() != expectedIntentSeq) {
      logDebug("Not loading ${currentURI}; a newer transport command superseded the announcement")
      return false
    }
    guid = recordStreamTransportIntent('setAVTransportURIAndPlay', expectedIntentSeq == null)
  }
  logDebug("setAVTransportURIAndPlay request player=${getId()}, uri=${currentURI}, announcementCorrelation=${callbackData?.groupAnnouncementCorrelationId ?: 'none'}, replacingGroupAnnouncement=${runtimeState.groupAnnouncementStream?.correlationId ?: 'none'}")
  if(!(callbackData?.groupAnnouncementCorrelationId) && runtimeState.groupAnnouncementStream instanceof Map) {
    Map announcement = (Map)runtimeState.groupAnnouncementStream
    runtimeState.pendingGroupAnnouncementTakeover = [transportGuid: guid,
      correlationId: announcement.correlationId?.toString(), replacementUri: currentURI]
    logDebug("Staged group announcement takeover player=${getId()}, correlation=${announcement.correlationId}, transportGuid=${guid}, replacementUri=${currentURI}; waiting for Sonos SetAVTransportURI acceptance")
  }
  String ip = getLocalUpnpHostForGroupOperation()
  if(ip == null || ip.isEmpty()) {
    logWarn("setAVTransportURIAndPlay: could not determine group coordinator UPnP host for ${device.displayName}; skipping")
    clearPendingGroupAnnouncementTakeover(guid, 'COORDINATOR_HOST_UNAVAILABLE')
    String announcementGuid = callbackData?.groupAnnouncementCorrelationId?.toString()
    if(announcementGuid) { invalidateGroupAnnouncementStream('COORDINATOR_HOST_UNAVAILABLE') }
    return true
  }
  Map controlValues = [CurrentURI: currentURI]
  if(currentURIMetaData) {controlValues.CurrentURIMetaData = currentURIMetaData}
  Map params = getSoapActionParams(ip, AVTransport, 'SetAVTransportURI', controlValues)
  Map data = [streamTransportIntentGuid: guid, streamUri: currentURI]
  if(callbackData instanceof Map) { data.putAll(callbackData) }
  postSonosSoapAsync('setAVTransportURIAndPlayCallback', params, data)
  return true
}

/** Undo an announcement start that a newer transport command pre-empted before anything was loaded. */
private void abortSupersededAnnouncementStart(String correlationId, Boolean group, Boolean volumeWrittenByThisStart,
    Integer previousVolume, Integer announcementVolume, Boolean restoreInheritedVolume = false) {
  synchronized(announcementLock()) {
    if(runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.correlationId?.toString() == correlationId) {
      runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
    }
    if(group) {
      if(runtimeState.groupAnnouncementStream?.correlationId?.toString() == correlationId) {
        runtimeState.remove('groupAnnouncementStream')
      }
    } else if(runtimeState.directStreamTtsRestore?.correlationId?.toString() == correlationId) {
      runtimeState.remove('directStreamTtsRestore')
    }
  }
  logWarn("Skipping announcement ${correlationId}: superseded-by-newer-transport-intent")
  if(volumeWrittenByThisStart) {
    restoreTemporaryAnnouncementVolume(correlationId, previousVolume, announcementVolume, true)
  } else if(restoreInheritedVolume && announcementVolume != null) {
    restoreTemporaryAnnouncementVolume(correlationId, previousVolume, announcementVolume, false)
  }
  if(group) { publishGroupAnnouncementProgress(correlationId, 'FAILED') }
}

void setAVTransportURIAndPlayCallback(AsyncResponse response, Map data = null) {
  localControlCallback(response, data)
  Map plan = newAnnouncementPlan()
  Boolean ownedAnnouncementPlay = false
  synchronized(announcementLock()) {
    String guid = data?.streamTransportIntentGuid?.toString()
    String latestGuid
    Boolean current
    String lastExternalCommand = null
    // Consume the intent even on failure, so duplicate callbacks cannot replay it.
    synchronized(getRuntimeState()) {
      latestGuid = runtimeState.streamTransportIntentGuid?.toString()
      current = guid != null && guid == latestGuid
      if(current) { runtimeState.remove('streamTransportIntentGuid') }
      lastExternalCommand = runtimeState.lastExternalTransportCommand?.toString()
    }
    logDebug("Stream load callback guid=${guid} latestGuid=${latestGuid} status=${response?.status} current=${current}")
    String announcementGuid = data?.groupAnnouncementCorrelationId?.toString()
    String directGuid = data?.directTtsCorrelationId?.toString()
    if(!current) {
      if(announcementGuid && runtimeState.groupAnnouncementStream?.correlationId?.toString() == announcementGuid) {
        Map supersededAnnouncement = (Map)runtimeState.groupAnnouncementStream
        runtimeState.remove('groupAnnouncementStream')
        if(runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.correlationId?.toString() == announcementGuid) {
          runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
        }
        if(lastExternalCommand in ['stop', 'pause', 'play', 'skipToNextTrack', 'skipToPreviousTrack']) {
          Integer prevVol = supersededAnnouncement.previousGroupVolume as Integer
          Integer annVol = supersededAnnouncement.announcementVolume as Integer
          plan.volumeRestore = [correlationId: announcementGuid, previousVolume: prevVol,
              announcementVolume: annVol, forceRestore: shouldAllowLaggedVolumeRestore(prevVol, annVol)]
        }
        ((List)plan.progress) << [correlationId: announcementGuid, phase: 'FAILED', details: null]
      } else if(directGuid && runtimeState.directStreamTtsRestore?.correlationId?.toString() == directGuid) {
        Map supersededDirect = (Map)runtimeState.directStreamTtsRestore
        runtimeState.remove('directStreamTtsRestore')
        if(runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.correlationId?.toString() == directGuid) {
          runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
        }
        if(lastExternalCommand in ['stop', 'pause', 'play', 'skipToNextTrack', 'skipToPreviousTrack']) {
          Integer prevVol = supersededDirect.previousGroupVolume as Integer
          Integer annVol = supersededDirect.announcementVolume as Integer
          plan.volumeRestore = [correlationId: directGuid, previousVolume: prevVol,
              announcementVolume: annVol, forceRestore: shouldAllowLaggedVolumeRestore(prevVol, annVol)]
        }
      }
      logDebug("Ignoring superseded stream load callback guid=${guid}")
    } else {
      Map announcement = runtimeState.groupAnnouncementStream instanceof Map
          ? (Map)runtimeState.groupAnnouncementStream : null
      if(announcementGuid && announcement?.correlationId?.toString() != announcementGuid) {
        logDebug("Ignoring stale group announcement stream callback ${announcementGuid}")
      } else if(response?.status == 200 && response.hasError() == false) {
        Map restore = runtimeState.announcementPlaybackRestore as Map
        if(restore != null && !announcementGuid && data?.streamUri &&
            data.streamUri != restore.snapshot?.announcementUri &&
            getCurrentAnnouncementRestore(restore.correlationId?.toString()) != null) {
          planCompleteAnnouncementRestore(plan, restore.correlationId?.toString(), false, 'external-playback')
        }
        planCommitPendingGroupAnnouncementTakeover(plan, guid)
        if(announcementGuid) { announcement.phase = 'STARTING' }
        ownedAnnouncementPlay = announcementGuid != null ||
            (directGuid != null && runtimeState.directStreamTtsRestore?.correlationId?.toString() == directGuid)
        plan.play = true
      } else if(announcementGuid) {
        announcement.phase = 'FAILED'
        ((List)plan.progress) << [correlationId: announcementGuid, phase: 'FAILED', details: null]
        if(runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.correlationId?.toString() == announcementGuid) {
          runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
        }
        runtimeState.remove('groupAnnouncementStream')
        Integer prevVol = announcement.previousGroupVolume as Integer
        Integer annVol = announcement.announcementVolume as Integer
        plan.volumeRestore = [correlationId: announcementGuid, previousVolume: prevVol,
            announcementVolume: annVol, forceRestore: shouldAllowLaggedVolumeRestore(prevVol, annVol)]
      } else if(directGuid && runtimeState.directStreamTtsRestore?.correlationId?.toString() == directGuid) {
        Map failedDirect = (Map)runtimeState.directStreamTtsRestore
        runtimeState.remove('directStreamTtsRestore')
        if(runtimeState[ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.correlationId?.toString() == directGuid) {
          runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
        }
        Integer prevVol = failedDirect.previousGroupVolume as Integer
        Integer annVol = failedDirect.announcementVolume as Integer
        plan.volumeRestore = [correlationId: directGuid, previousVolume: prevVol,
            announcementVolume: annVol, forceRestore: shouldAllowLaggedVolumeRestore(prevVol, annVol)]
      } else {
        clearPendingGroupAnnouncementTakeover(guid, "SET_AV_TRANSPORT_URI_REJECTED status=${response?.status}".toString())
      }
    }
  }
  executeAnnouncementPlan(plan)
  if(plan.play == true) { enqueuePlayIfIntentCurrent(data?.streamTransportIntentGuid?.toString(), ownedAnnouncementPlay) }
}

/**
 * Queue the post-load Play only while no newer transport command exists. The check and the local enqueue are
 * one critical section on the runtime lock, so a Stop enqueued in between cannot be removed by this Play.
 * Parent calls (grouped routing) stay outside the lock.
 */
void enqueuePlayIfIntentCurrent(String loadGuid, Boolean fromAnnouncement = false) {
  if(!isStreamTransportIntentUnclaimed()) { return }
  // Parent routing is outside the lock; only the local enqueue needs to be atomic with the intent check.
  if(deferCommandToParentDuringGroupOperation('play')) { return }
  if(routeGroupedPlaybackCommandToCoordinator('play')) { return }
  synchronized(getRuntimeState()) {
    if(runtimeState.streamTransportIntentGuid == null) { enqueueTransportCommand('play', fromAnnouncement) }
  }
}

Boolean isStreamTransportIntentUnclaimed() {
  synchronized(getRuntimeState()) { return runtimeState.streamTransportIntentGuid == null }
}

/** Under the announcement lock: drop the staged takeover and queue its INTERRUPTED progress for the parent. */
void planCommitPendingGroupAnnouncementTakeover(Map plan, String transportGuid) {
  Map pending = runtimeState.pendingGroupAnnouncementTakeover instanceof Map
      ? (Map)runtimeState.pendingGroupAnnouncementTakeover : null
  if(pending == null || pending.transportGuid?.toString() != transportGuid) { return }
  runtimeState.remove('pendingGroupAnnouncementTakeover')
  Map announcement = runtimeState.groupAnnouncementStream instanceof Map
      ? (Map)runtimeState.groupAnnouncementStream : null
  if(announcement?.correlationId?.toString() != pending.correlationId?.toString()) {
    planAnnouncementLog(plan, 'debug', "Ignoring transport takeover ${transportGuid}; announcement ownership changed before Sonos accepted the URI".toString())
    return
  }
  String correlationId = pending.correlationId?.toString()
  planAnnouncementLog(plan, 'debug', "Sonos accepted replacement stream for group announcement ${correlationId}; notifying parent app".toString())
  // A restore-complete in the same plan already owns the progress slot; INTERRUPTED takes precedence.
  ((List)plan.progress) << [correlationId: correlationId, phase: 'INTERRUPTED', details: [
    externalPlayback: true,
    replacementUri: pending.replacementUri?.toString(),
    playbackState: runtimeState.playbackState?.toString(),
    sourceUri: getPlaybackSourceUri()
  ]]
  runtimeState.remove('groupAnnouncementStream')
  runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
}

void clearPendingGroupAnnouncementTakeover(String transportGuid, String reason) {
  Map pending = runtimeState.pendingGroupAnnouncementTakeover instanceof Map
      ? (Map)runtimeState.pendingGroupAnnouncementTakeover : null
  if(pending?.transportGuid?.toString() == transportGuid) {
    logDebug("Clearing unaccepted group announcement takeover ${transportGuid}: ${reason}")
    runtimeState.remove('pendingGroupAnnouncementTakeover')
  }
}

void setAVTransportURI(String currentURI, String currentURIMetaData = null) {
  invalidateGroupAnnouncementStream('SUPERSEDED_BY_TRANSPORT_REQUEST')
  recordStreamTransportIntent('setAVTransportURI')
  String ip = getLocalUpnpHostForGroupOperation()
  if(ip == null || ip.isEmpty()) {
    logWarn("setAVTransportURI: could not determine group coordinator UPnP host for ${device.displayName}; skipping")
    return
  }
  Map controlValues = [CurrentURI: currentURI]
  if(currentURIMetaData) {controlValues.CurrentURIMetaData = currentURIMetaData}
  Map params = getSoapActionParams(ip, AVTransport, 'SetAVTransportURI', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}

// =============================================================================
// Queue management
// =============================================================================
/** Append the current track to an existing Sonos saved playlist. */
void addCurrentlyPlayingToPlaylist(String playlistIdOrName) {
  String requested = playlistIdOrName?.trim()
  if(!requested) { logInfo('Cannot add the currently playing track to a Sonos Playlist: provide a playlist name or ID'); return }
  Map playlist = getPlaylistsMap()?.get(requested)
  if(!playlist) {
    List<Map> matches = (getPlaylistsMap()?.values() ?: []).findAll { Map item -> item.name?.toString()?.equalsIgnoreCase(requested) }
    if(matches.size() == 1) { playlist = matches[0] }
  }
  String objectId = playlist?.id?.toString() ?: requested
  if(objectId && objectId != 'null' && objectId.isNumber() && !objectId.startsWith('SQ:')) {
    objectId = "SQ:${objectId}"
  }
  if(!objectId || !objectId.startsWith('SQ:')) {
    logInfo("Cannot add the currently playing track to '${requested}': only an existing Sonos Playlist (saved queue) is editable; refresh Playlists and pass its name or SQ: ID")
    return
  }
  Map track = getReusableCurrentTrack(getLastTransportPlaybackSnapshot() ?: [:])
  if(!track) { return }
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) { logWarn("addCurrentlyPlayingToPlaylist: coordinator UPnP host unavailable for ${device.displayName}"); return }
  String requestId = UUID.randomUUID().toString()
  runtimeState.playlistAddRequestId = requestId
  Map params = getSoapActionParams(host, ContentDirectory, 'Browse', [ObjectID: objectId,
    BrowseFlag: 'BrowseMetadata', Filter: '*', StartingIndex: 0, RequestedCount: 0, SortCriteria: ''])
  postSonosSoapAsync('playlistAddBrowseCallback', params, [requestId: requestId, host: host,
    objectId: objectId, playlistName: playlist?.name?.toString() ?: requested, track: track])
}

void playlistAddBrowseCallback(AsyncResponse response, Map data = null) {
  if(data?.requestId?.toString() != runtimeState.playlistAddRequestId?.toString()) { return }
  if(response?.status != 200 || response.hasError()) {
    runtimeState.remove('playlistAddRequestId')
    logWarn("Could not read Sonos Playlist '${data?.playlistName}' before adding the track (HTTP ${response?.status})")
    return
  }
  try {
    GPathResult envelope = new XmlSlurper().parseText(response.getData()?.toString() ?: '')
    String updateId = findSoapBodyField(envelope, 'UpdateID') ?: '0'
    Map track = (Map)data.track
    Map params = getSoapActionParams(data.host.toString(), AVTransport, 'AddURIToSavedQueue', [
      ObjectID: data.objectId.toString(), UpdateID: updateId, EnqueuedURI: track.uri.toString(),
      EnqueuedURIMetaData: track.metadata.toString(), AddAtIndex: '4294967295'])
    postSonosSoapAsync('playlistAddTrackCallback', params, [requestId: data.requestId,
      playlistName: data.playlistName])
  } catch(Exception e) {
    runtimeState.remove('playlistAddRequestId')
    logWarn("Could not prepare the track for Sonos Playlist '${data?.playlistName}': ${e.message}")
  }
}

void playlistAddTrackCallback(AsyncResponse response, Map data = null) {
  if(data?.requestId?.toString() != runtimeState.playlistAddRequestId?.toString()) { return }
  runtimeState.remove('playlistAddRequestId')
  if(response?.status == 200 && !response.hasError()) {
    logInfo("Added currently playing track to Sonos Playlist '${data?.playlistName}'")
    return
  }
  String xml = response?.getData()?.toString() ?: ''
  if(xml.contains('errorCode>800<') || xml.contains('errorCode>701<')) {
    logInfo("Could not add the currently playing track to '${data?.playlistName}': this playlist or audio source does not support adding tracks through Sonos")
  } else {
    logWarn("Adding currently playing track to Sonos Playlist '${data?.playlistName}' failed (HTTP ${response?.status}): ${response?.getErrorMessage()}")
  }
}

Map getReusableCurrentTrack(Map snapshot) {
  String currentUri = normalizeQueueTrackUri(snapshot?.trackUri?.toString())
  String metadata = snapshot?.trackMetaData?.toString()
  if(!currentUri || !metadata || currentUri.startsWith('x-rincon-stream:') || currentUri.startsWith('x-sonos-htastream:')) {
    logInfo("Cannot save the currently playing item for ${device.displayName}: the source is a radio station or live input, not a reusable track Sonos exposes to Favorites and Playlists")
    return null
  }
  try {
    GPathResult parsed = null
    try { parsed = new XmlSlurper().parseText(metadata) }
    catch(Exception ignored) { parsed = new XmlSlurper().parseText(unEscapeMetaData(metadata)) }
    GPathResult item = findDirectXmlChild(parsed, 'item')
    String title = findQueueXmlText(item, 'title')
    String resource = findQueueXmlText(item, 'res')
    String protocolInfo = item != null ? item['res']['@protocolInfo']?.toString() : null
    String uri = normalizeQueueTrackUri(resource)
    if(!title || !uri || uri.startsWith('x-sonosapi-stream:') || uri.startsWith('x-rincon-mp3radio:') || uri.startsWith('x-sonosapi-radio:')) {
      logInfo("Cannot save the currently playing item for ${device.displayName}: the music service did not provide track metadata that Sonos can add to a Favorite or Playlist")
      return null
    }
    return [uri: uri, metadata: metadata, title: title, creator: findQueueXmlText(item, 'creator') ?: findQueueXmlText(item, 'artist') ?: '',
      album: findQueueXmlText(item, 'album') ?: '',
      art: findQueueXmlText(item, 'albumArtURI') ?: '', protocolInfo: protocolInfo ?: '*:*:*:*']
  } catch(Exception e) {
    logInfo("Cannot save the currently playing item for ${device.displayName}: Sonos did not provide reusable track metadata (${e.message})")
    return null
  }
}

String escapeSoapXmlText(String value) { return StringEscapeUtils.escapeXml10(StringUtils.defaultString(value)) }

void getQueue() {
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) {
    runtimeState.remove('queueBrowseRequestId')
    logWarn("getQueue: could not determine coordinator UPnP host for ${device.displayName}")
    setChildQueue('<p>Queue unavailable: player network address is missing.</p>')
    return
  }
  String requestId = UUID.randomUUID().toString()
  runtimeState.queueBrowseRequestId = requestId
  requestQueuePage(host, 0, [], requestId)
}

void removeCurrentlyPlayingItemFromQueue() {
  Map snapshot = getLastTransportPlaybackSnapshot() ?: [:]
  String currentTrackUri = normalizeQueueTrackUri(snapshot.trackUri?.toString())
  String currentTrackPosition = snapshot.track?.toString()
  String transportState = snapshot.transportState?.toString()?.toUpperCase()
  if(!currentTrackUri || (transportState && !(transportState in ['PLAYING', 'PAUSED_PLAYBACK']))) {
    logInfo("Currently playing item is not in the Sonos queue for ${device.displayName}: no active track URI is available")
    return
  }
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) {
    logWarn("removeCurrentlyPlayingItemFromQueue: coordinator UPnP host unavailable for ${device.displayName}")
    return
  }
  String requestId = UUID.randomUUID().toString()
  runtimeState.queueBrowseRequestId = requestId
  requestQueuePage(host, 0, [], requestId, 'remove-current', currentTrackUri, currentTrackPosition)
}

void requestQueuePage(String host, Integer startingIndex, List<Map> entries, String requestId, String action = 'display', String currentTrackUri = null, String currentTrackPosition = null) {
  Map params = getSoapActionParams(host, ContentDirectory, 'Browse', [
    ObjectID: 'Q:0', BrowseFlag: 'BrowseDirectChildren', Filter: '*',
    StartingIndex: startingIndex, RequestedCount: 100, SortCriteria: ''
  ])
  postSonosSoapAsync('queueBrowseCallback', params, [host: host, startingIndex: startingIndex,
    entries: entries, requestId: requestId, action: action, currentTrackUri: currentTrackUri,
    currentTrackPosition: currentTrackPosition])
}

void queueBrowseCallback(AsyncResponse response, Map data) {
  if(data?.requestId?.toString() != runtimeState.queueBrowseRequestId?.toString()) { return }
  if(response?.status != 200 || response.hasError()) {
    runtimeState.remove('queueBrowseRequestId')
    logWarn("Queue Browse failed (HTTP ${response?.status}): ${response?.getErrorMessage()}")
    setChildQueue('<p>Could not retrieve the Sonos queue. Tap Refresh to try again.</p>')
    return
  }
  try {
    String soap = response.getData()?.toString()
    if(!soap) { throw new IllegalArgumentException('Browse response was empty') }
    GPathResult envelope = new XmlSlurper().parseText(soap)
    GPathResult body = findDirectXmlChild(envelope, 'Body')
    GPathResult browseResponse = findDirectXmlChild(body, 'BrowseResponse')
    if(browseResponse == null && body != null && body.children().size() > 0) { browseResponse = (GPathResult)body.children()[0] }
    String resultXml = findQueueXmlText(browseResponse, 'Result')
    Integer returned = findQueueXmlText(browseResponse, 'NumberReturned')?.toInteger() ?: 0
    Integer total = findQueueXmlText(browseResponse, 'TotalMatches')?.toInteger() ?: 0
    String updateId = findQueueXmlText(browseResponse, 'UpdateID') ?: '0'
    List<Map> entries = (List<Map>)(data.entries ?: [])
    if(resultXml) {
      GPathResult didl = new XmlSlurper().parseText(resultXml)
      for(Object itemObject : didl.children()) {
        if(!(itemObject instanceof GPathResult) || xmlLocalName((GPathResult)itemObject) != 'item') { continue }
        GPathResult item = (GPathResult)itemObject
        String objectId = xmlAttribute(item, 'id')
        String title = findQueueXmlText(item, 'title')
        String artist = findQueueXmlText(item, 'creator') ?: findQueueXmlText(item, 'artist')
        String album = findQueueXmlText(item, 'album')
        String albumArtURI = findQueueXmlText(item, 'albumArtURI')
        String trackUri = findQueueXmlText(item, 'res')
        if(albumArtURI?.startsWith('/')) { albumArtURI = "${getLocalUpnpUrl()}${albumArtURI}" }
        entries.add([objectId: objectId, updateId: updateId, title: title ?: 'Unknown track', artist: artist ?: '', album: album ?: '', albumArtURI: albumArtURI ?: '', trackUri: normalizeQueueTrackUri(trackUri)])
      }
    }
    Integer nextIndex = (data.startingIndex as Integer) + returned
    if(returned > 0 && nextIndex < total && entries.size() < 2000) {
      requestQueuePage(data.host.toString(), nextIndex, entries, data.requestId.toString(), data.action?.toString() ?: 'display',
        data.currentTrackUri?.toString(), data.currentTrackPosition?.toString())
    } else {
      runtimeState.remove('queueBrowseRequestId')
      if(data.action == 'remove-current') {
        Integer currentTrackPosition = null
        try { currentTrackPosition = data.currentTrackPosition?.toString()?.toInteger() } catch(Exception ignored) { }
        Map currentEntry = null
        if(currentTrackPosition != null && currentTrackPosition > 0 && currentTrackPosition <= entries.size()) {
          Map positionedEntry = entries[currentTrackPosition - 1] as Map
          if(positionedEntry.trackUri && positionedEntry.trackUri == data.currentTrackUri) {
            currentEntry = positionedEntry
          } else {
            logInfo("Cannot remove currently playing queue item for ${device.displayName}: CurrentTrack position ${currentTrackPosition} does not match the current track URI")
            setChildQueue(renderQueueHtml(entries))
            return
          }
        } else if(currentTrackPosition != null && currentTrackPosition > 0) {
          logInfo("Cannot remove currently playing queue item for ${device.displayName}: CurrentTrack position ${currentTrackPosition} is outside the ${entries.size}-item queue")
          setChildQueue(renderQueueHtml(entries))
          return
        } else {
          List<Map> matchingEntries = entries.findAll { Map entry -> entry.trackUri && entry.trackUri == data.currentTrackUri }
          if(matchingEntries.size() == 1) {
            currentEntry = matchingEntries[0]
          } else if(matchingEntries.size() > 1) {
            logWarn("Cannot remove currently playing queue item for ${device.displayName}: URI matches ${matchingEntries.size()} queue entries and CurrentTrack position is unavailable")
            setChildQueue(renderQueueHtml(entries))
            return
          }
        }
        if(currentEntry) {
          logDebug("Removing currently playing queue item '${currentEntry.title}' (${currentEntry.objectId}) from ${device.displayName}")
          removeQueueItem(currentEntry.objectId?.toString(), currentEntry.updateId?.toString())
        } else {
          logInfo("Currently playing item is not in the Sonos queue for ${device.displayName}: ${snapshotTrackDescription(data.currentTrackUri?.toString())}")
          setChildQueue(renderQueueHtml(entries))
        }
      } else {
        setChildQueue(renderQueueHtml(entries))
      }
    }
  } catch(Exception e) {
    runtimeState.remove('queueBrowseRequestId')
    logWarn("Could not parse Sonos queue response: ${e.message}")
    setChildQueue('<p>Could not read the Sonos queue response. Tap Refresh to try again.</p>')
  }
}

String normalizeQueueTrackUri(String uri) {
  String normalized = uri?.trim()
  while(normalized?.contains('&amp;')) { normalized = StringEscapeUtils.unescapeXml(normalized) }
  return normalized
}

String snapshotTrackDescription(String trackUri) {
  String title = device.currentValue('currentTrackName')?.toString()
  return title ? "'${title}' (${trackUri ?: 'track URI unavailable'})" : (trackUri ?: 'track URI unavailable')
}

String findQueueXmlText(GPathResult node, String targetName) {
  if(node == null || !targetName) { return null }
  return findXmlDescendantByLocalName(node, targetName)?.text()
}

String escapeQueueHtml(String value) {
  return StringEscapeUtils.escapeHtml4(StringUtils.defaultString(value)).replace("'", '&#39;')
}

String renderQueueHtml(List<Map> entries) {
  Long queueDeviceId = getQueueChild()?.getIdAsLong() ?: device.getIdAsLong()
  StringBuilder html = new StringBuilder("<div class=\"sonos-queue\" style='max-width:400px;margin:0 auto;display:flex;flex-direction:column;gap:20px;'><div style='display:flex;gap:8px;'><button style='flex:1;' onclick=\"${buildHubitatRunMethodOnclick(queueDeviceId, 'getQueue', [])}\">Refresh</button><button style='flex:1;' onclick=\"${buildHubitatRunMethodOnclick(queueDeviceId, 'removeCurrentlyPlayingItemFromQueue', [])}\">Remove Currently Playing</button></div>")
  if(!entries) { return html.append('<p>The Sonos queue is empty.</p></div>').toString() }
  Integer position = 0
  entries.each { Map entry ->
    position++
    html.append("<div class='queue-row' style='background:white;border-radius:12px;box-shadow:0 2px 8px rgba(0,0,0,0.1);padding:15px;text-align:center;'>")
    String artistLabel = entry.artist ? "# ${position} — ${entry.artist}" : "# ${position}"
    html.append("<div class='queue-artist' style='font-size:14px;color:#666;margin-bottom:5px;font-weight:500;'>${escapeQueueHtml(artistLabel)}</div>")
    if(entry.albumArtURI) {
      html.append("<img class='queue-image' src='${escapeQueueHtml(entry.albumArtURI.toString())}' alt='Album art' style='width:100%;aspect-ratio:1;object-fit:cover;border-radius:8px;'/>")
    }
    html.append("<div class='queue-title' style='font-size:18px;color:#333;margin-top:10px;font-weight:600;line-height:1.3;'>${escapeQueueHtml(entry.title?.toString())}</div>")
    if(entry.album) { html.append("<div class='queue-album' style='font-size:13px;color:#666;margin-top:4px;'>${escapeQueueHtml(entry.album.toString())}</div>") }
    html.append("<div class='queue-actions' style='display:flex;justify-content:center;gap:8px;margin-top:12px;'><button style='flex:1;' onclick=\"${buildHubitatRunMethodOnclick(queueDeviceId, 'playQueuePosition', [position.toString()])}\">Play</button>")
    html.append("<button style='flex:1;' onclick=\"${buildHubitatRunMethodOnclick(queueDeviceId, 'removeQueueItem', [entry.objectId?.toString() ?: '', entry.updateId?.toString() ?: '0'])}\">Remove</button></div></div>")
  }
  html.append('</div>')
  return html.toString()
}

String buildHubitatRunMethodOnclick(Long deviceId, String method, List<String> values) {
  List<Map> args = (values ?: []).collect { String value -> [type: 'STRING', value: value ?: ''] }
  String payload = JsonOutput.toJson([id: deviceId, method: method, args: args])
  String handler = "(function(){fetch('http://${device.hub.localIP}/device/runmethod',{method:'POST',headers:{'Content-Type':'application/json'},body:${JsonOutput.toJson(payload)}})})()"
  return StringEscapeUtils.escapeHtml4(handler)
}

void setChildQueue(String html) {
  if(getCreateQueueChildDevice()) {
    ChildDeviceWrapper child = getQueueChild()
    if(child) { child.setQueue(html) }
  }
}

void playQueuePosition(String position) {
  Integer trackNumber = null
  try { trackNumber = position?.toInteger() } catch(Exception ignored) { }
  if(trackNumber == null || trackNumber < 1) { logWarn("Invalid queue position: ${position}"); return }
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) { logWarn('playQueuePosition: coordinator UPnP host unavailable'); return }
  Map params = getSoapActionParams(host, AVTransport, 'Seek', [Unit: 'TRACK_NR', Target: trackNumber.toString()])
  postSonosSoapAsync('queueMutationCallback', params, [refresh: true])
}

void removeQueueItem(String objectId, String updateId) {
  if(!objectId || !objectId.startsWith('Q:0/')) { logWarn("Invalid queue item id: ${objectId}"); return }
  Integer queueUpdateId = null
  try { queueUpdateId = updateId?.toInteger() } catch(Exception ignored) { }
  if(queueUpdateId == null || queueUpdateId < 0) { logWarn("Invalid queue update ID: ${updateId}"); return }
  String host = getLocalUpnpHostForGroupOperation()
  if(!host) { logWarn('removeQueueItem: coordinator UPnP host unavailable'); return }
  Map params = getSoapActionParams(host, AVTransport, 'RemoveTrackFromQueue', [ObjectID: objectId, UpdateID: queueUpdateId])
  postSonosSoapAsync('queueMutationCallback', params, [refresh: true])
}

void queueMutationCallback(AsyncResponse response, Map data) {
  if(response?.status == 200 && !response.hasError()) { getQueue() }
  else { logWarn("Queue command failed (HTTP ${response?.status}): ${response?.getErrorMessage()}"); getQueue() }
}

void invalidateGroupAnnouncementStream(String reason, String replacementUri = null) {
  Map announcement = runtimeState.groupAnnouncementStream instanceof Map
      ? (Map)runtimeState.groupAnnouncementStream : null
  if(announcement == null) { return }
  String correlationId = announcement.correlationId?.toString()
  logDebug("Group announcement interruption candidate player=${getId()}, correlation=${correlationId}, phase=${announcement.phase}, activeObserved=${announcement.activeObserved}, reason=${reason}, replacementUri=${replacementUri}, playbackState=${runtimeState.playbackState}, playbackSource=${getPlaybackSourceUri()}")
  logDebug("Interrupting group announcement stream ${correlationId} (${reason}); replacement=${replacementUri ?: 'unknown'}")
  if(correlationId && announcement.activeObserved == true) {
    publishGroupAnnouncementProgress(correlationId, 'INTERRUPTED', [
      externalPlayback: true,
      replacementUri: replacementUri,
      playbackState: runtimeState.playbackState?.toString(),
      sourceUri: getPlaybackSourceUri()
    ])
  } else if(correlationId) {
    publishGroupAnnouncementProgress(correlationId, 'FAILED')
  }
  runtimeState.remove(ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY)
  runtimeState.remove('groupAnnouncementStream')
}

void addURIToQueue(String enqueuedURI, String enqueuedURIMetaData = null) {
  String ip = getLocalUpnpHostForGroupOperation()
  if(ip == null || ip.isEmpty()) {
    logWarn("addURIToQueue: could not determine group coordinator UPnP host for ${device.displayName}; skipping")
    return
  }
  Map controlValues = [EnqueuedURI: enqueuedURI]
  if(enqueuedURIMetaData) {controlValues.EnqueuedURIMetaData = enqueuedURIMetaData}
  Map params = getSoapActionParams(ip, AVTransport, 'AddURIToQueue', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}

void componentLoadStreamUrlLocal(String streamUrl, BigDecimal volume = null, Boolean restoreVolumeAfterTrack = false) {
  if(restoreVolumeAfterTrack == true && isGroupedAndNotCoordinator()) {
    logWarn('Skipping direct stream track because this player is now a follower')
    return
  }
  logDebug("${device} play track ${streamUrl} (volume ${volume != null ? volume : 'not set'})")
  volume = resolveExplicitVolumeSentinel(volume)
  if(volume != null && restoreVolumeAfterTrack == true) {
    Integer previousGroupVolume = getGroupVolumeState()
    if(previousGroupVolume == null) { previousGroupVolume = getPlayerVolume() }
    String correlationId = UUID.randomUUID().toString()
    runtimeState.directStreamTrackVolumeRestore = [correlationId: correlationId, streamUri: streamUrl,
        startedAt: now(), previousGroupVolume: previousGroupVolume, announcementVolume: volume as Integer]
    componentSetGroupLevelLocal(volume)
    setAVTransportURIAndPlay(streamUrl)
    runIn(2, 'scheduleDirectStreamTrackVolumeRestore', [overwrite: true,
        data: [correlationId: correlationId]])
    return
  }
  if(volume != null) { componentSetGroupLevelLocal(volume) }
  setAVTransportURIAndPlay(streamUrl)
}

void componentSetStreamUrlLocal(String streamUrl, BigDecimal volume = null) {
  logDebug("${device} play track ${streamUrl} (volume ${volume != null ? volume : 'not set'})")
  volume = resolveExplicitVolumeSentinel(volume)
  if(volume != null) {componentSetGroupLevelLocal(volume)}
  setAVTransportURI(streamUrl)
}

void getDeviceStateAsync(String callbackMethod = 'localControlCallback', Map service, String action, Map data = null, Map controlValues = null) {
  String ip = getLocalUpnpHost()
  Map params = getSoapActionParams(ip, service, action, controlValues)
  postSonosSoapAsync(callbackMethod, params, data)
}

void componentSetPlayerLevelLocal(BigDecimal level) {
  String ip = getLocalUpnpHost()
  Map controlValues = [DesiredVolume: level]
  Map params = getSoapActionParams(ip, RenderingControl, 'SetVolume', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}

void componentSetTrebleLocal(BigDecimal level) {
  String ip = getLocalUpnpHost()
  Map controlValues = [DesiredTreble: level]
  Map params = getSoapActionParams(ip, RenderingControl, 'SetTreble', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}

void componentSetBassLocal(BigDecimal level) {
  String ip = getLocalUpnpHost()
  Map controlValues = [DesiredBass: level]
  Map params = getSoapActionParams(ip, RenderingControl, 'SetBass', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}

void componentSetBalanceLocal(BigDecimal level) {
  if(!getRightChannelRincon()) {
    logWarn("Can not set balance on non-stereo pair.")
    return
  }
  String ip = getLocalUpnpHost()
  level *= 5
  if(level < 0) {
    level = level < -100 ? -100 : level
    Map controlValues = [DesiredVolume: 100 + level, Channel: "RF"]
    Map params = getSoapActionParams(ip, RenderingControl, 'SetVolume', controlValues)
    postSonosSoapAsync('localControlCallback', params)
    controlValues = [DesiredVolume: 100, Channel: "LF"]
    params = getSoapActionParams(ip, RenderingControl, 'SetVolume', controlValues)
    postSonosSoapAsync('localControlCallback', params)
  } else if(level > 0) {
    level = level > 100 ? 100 : level
    Map controlValues = [DesiredVolume: 100 - level, Channel: "LF"]
    Map params = getSoapActionParams(ip, RenderingControl, 'SetVolume', controlValues)
    postSonosSoapAsync('localControlCallback', params)
    controlValues = [DesiredVolume: 100, Channel: "RF"]
    params = getSoapActionParams(ip, RenderingControl, 'SetVolume', controlValues)
    postSonosSoapAsync('localControlCallback', params)
  } else {
    Map controlValues = [DesiredVolume: 100, Channel: "LF"]
    Map params = getSoapActionParams(ip, RenderingControl, 'SetVolume', controlValues)
    postSonosSoapAsync('localControlCallback', params)
    controlValues = [DesiredVolume: 100, Channel: "RF"]
    params = getSoapActionParams(ip, RenderingControl, 'SetVolume', controlValues)
    postSonosSoapAsync('localControlCallback', params)
  }
}

void componentSetLoudnessLocal(Boolean desiredLoudness) {
  String ip = getLocalUpnpHost()
  Map controlValues = [DesiredLoudness: desiredLoudness]
  Map params = getSoapActionParams(ip, RenderingControl, 'SetLoudness', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}

void componentMuteGroupLocal(Boolean desiredMute) {
  String ip = getLocalUpnpHostForGroupOperation()
  if(ip == null || ip.isEmpty()) {
    logWarn("Could not determine local endpoint for ${device.displayName}; skipping local group mute")
    return
  }
  Map controlValues = [DesiredMute: desiredMute]
  Map params = getSoapActionParams(ip, GroupRenderingControl, 'SetGroupMute', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}

void componentSetGroupRelativeLevelLocal(Integer adjustment) {
  invalidateAnnouncementVolumeRestoreVerification()
  String ip = getLocalUpnpHostForGroupOperation()
  if(ip == null || ip.isEmpty()) {
    logWarn("Could not determine local endpoint for ${device.displayName}; skipping local group volume adjustment")
    return
  }
  Map controlValues = [Adjustment: adjustment]
  Map params = getSoapActionParams(ip, GroupRenderingControl, 'SetRelativeGroupVolume', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}

void componentSetGroupLevelLocal(BigDecimal level) {
  String ip = getLocalUpnpHostForGroupOperation()
  if(ip == null || ip.isEmpty()) {
    logWarn("Could not determine local endpoint for ${device.displayName}; skipping local group volume set")
    return
  }
  Map controlValues = [DesiredVolume: level]
  Map params = getSoapActionParams(ip, GroupRenderingControl, 'SetGroupVolume', controlValues)
  postSonosSoapAsync('localControlCallback', params)
}
// =============================================================================
// Local Control Component Methods
// =============================================================================



// =============================================================================
// Websocket Incoming Data Processing
// =============================================================================
void processWebsocketMessage(String message) {
  if(message == null || message == '') {return}
  String dni
  ArrayList json
  LinkedHashMap deviceSettings
  Map eventType
  Map eventData
  try {
    dni = device.getDeviceNetworkId()
    logDiagnostic("WebSocket JSON decoding started; dni=${dni ?: 'unknown'}, payloadLength=${message.length()}")
    groovy.json.JsonSlurper deviceSlurper = jsonSlurpers.computeIfAbsent(dni, { String ignored ->
      new groovy.json.JsonSlurper()
    } as java.util.function.Function<String, groovy.json.JsonSlurper>)
    json = (ArrayList)deviceSlurper.parseText(message)
    if(json.size() < 2) {
      logDebug("Ignoring WebSocket JSON envelope with ${json.size()} entries")
      return
    }
    deviceSettings = getDeviceSettings()
    eventType = (json as List)[0] as Map
    eventData = (json as List)[1] as Map
    if(eventType == null || eventData == null) {
      logDebug('Ignoring WebSocket JSON envelope with a null event type or event body')
      return
    }
    logDiagnostic("WebSocket JSON envelope decoded; entryCount=${json.size()}, typeKeys=${eventType.keySet().join(',')}, dataKeys=${eventData.keySet().join(',')}")
  } catch(Exception e) {
    logDebug("WebSocket JSON decoding/envelope extraction failed; type=${e.class.name}, message=${e.message ?: '(no message)'}")
    throw e
  }
  logDiagnostic("WebSocket message dispatched; type=${eventType.type ?: 'unset'}, namespace=${eventType.namespace ?: 'unset'}, name=${eventType.name ?: 'unset'}, response=${eventType.response ?: 'unset'}")
  if(loggingEnabled('trace')) {
    // Suppress consecutive duplicate WS event log messages to reduce logging load
    String eventSig = eventType.toString()
    String lastSig = lastWsEventLog.put(dni, eventSig)
    if(eventSig != lastSig) {
      logTrace("WS event: ${eventType}")
    }
  }
  if(upnpPayloadsEnabled()) {
    log.trace("${logPrefix()}: WS raw: ${message}")
  }

  //Process subscriptions
  if(eventType?.type == 'none' && eventType?.response == 'subscribe') {
    logDiagnostic("WebSocket subscription response processing beginning; namespace=${eventType?.namespace}, success=${eventType?.success}")
    logDebug("Subscription to ${eventType?.namespace} ${eventType?.success ? 'was successful' : 'failed'}")
    if(eventType?.namespace == 'audioClip') {
      if(eventType?.success == true) {
        setWsSubscriptionValue('audioClip', 'Subscribed')
      } else {
        setWsSubscriptionValue('audioClip', 'Unsubscribed')
      }
    }
    logDiagnostic('WebSocket subscription response processing completed')
  }


  if(eventType?.type == 'audioClipStatus' && eventType?.name == 'audioClipStatus') {
    Object rawAudioClips = eventData?.audioClips
    if(rawAudioClips instanceof Collection) {
      ((Collection)rawAudioClips).each { Object rawClip ->
        if(rawClip instanceof Map) {
          Map clip = (Map)rawClip
          Map statusEvent = [appId: clip.appId, name: clip.name, id: clip.id,
            priority: clip.priority, clipType: clip.clipType, status: clip.status]
          sendAudioClipStatusToParent(statusEvent)
        }
      }
    }
    return
  }

  logDiagnostic('WebSocket status message processing completed')
}

/** Send one audioClip status straight to the parent app; the app orders it by the stamp. */
void sendAudioClipStatusToParent(Map statusEvent) {
  if(parent == null) { return }
  Map stamp = stampParentPayload([:])
  try {
    timedParentCall('putAudioClipStatus') { parent.putAudioClipStatus(device.getDeviceNetworkId(), statusEvent, stamp.epoch, stamp.sequence) }
  } catch(Exception e) {
    logWarn("Could not send audioClip status to parent: ${e.message}")
  }
}

/**
 * Classify the transport source (media, home theater, AirPlay) and publish this player's input signal status locally.
 * Returns the classified source URI (transport URI first) for announcement policy, or null when none. The public
 * audioSource and transportURI attributes travel through the app with the other AVT attributes.
 */
String observeUpnpPlaybackSource(Map snapshot) {
  if(!(snapshot instanceof Map)) { return null }
  String uri = snapshot.currentUri?.toString() ?: snapshot.trackUri?.toString()
  String itemClass = snapshot.currentUriClass?.toString()
  // Media URIs identify the source even when AVTransport retains an earlier input's metadata.
  Boolean isMediaUri = uri != null && MEDIA_SOURCE_URI_PREFIXES.any { String prefix -> uri.startsWith(prefix) }
  Boolean isHomeTheater = !isMediaUri && (uri?.startsWith('x-sonos-htastream:') == true ||
      itemClass?.contains('linein.homeTheater') == true)
  Boolean isAirPlay = !isMediaUri && (isAirPlayAudioSource(uri) || itemClass?.contains('linein.airplay') == true)
  if(!isMediaUri && !isHomeTheater && !isAirPlay && !itemClass) { return null }
  String signalStatus = 'not-ht'
  if(isHomeTheater) {
    Object connected = runtimeState.htControlTosLinkConnected
    signalStatus = connected == null ? 'unknown' : (connected.toString() == '1' ? 'signal' : 'no-signal')
  }
  sendEvent(name: 'audioSourceSignalStatus', value: signalStatus)
  logTrace("UPnP playback-source observation player=${getId()}, uri=${uri}, itemClass=${itemClass}, signalStatus=${signalStatus}")
  return uri ?: null
}

void handleHtControlPayload(String xmlBody) {
  if(!isPlausibleXmlPayload(xmlBody)) { return }
  GPathResult propertyset = new XmlSlurper().parseText(xmlBody)
  GPathResult connectedNode = null
  for(Object child : propertyset.children()) {
    if(child instanceof GPathResult) {
      connectedNode = findDirectXmlChild((GPathResult)child, 'TOSLinkConnected')
      if(connectedNode != null) { break }
    }
  }
  if(connectedNode == null) { return }
  String connected = connectedNode.text()?.toString()?.trim()
  if(!(connected in ['0', '1'])) { return }
  List<Map> events = [[name: 'htControlTosLinkConnected', value: connected]]
  events.each { Map event -> device.sendEvent(name: event.name.toString(), value: event.value) }
  runtimeState.htControlTosLinkConnected = connected
  runtimeState.htControlObservedAt = now()
  observeUpnpPlaybackSource(getLastTransportPlaybackSnapshot() ?: [:])
  logDebug("UPnP HTControl TOSLinkConnected=${connected} player=${getId()}")
}

void setChildFavs(String html) {
  if(getCreateFavoritesChildDevice()) {
    ChildDeviceWrapper favDev = getFavoritesChild()
    if(favDev) { favDev.setFavorites(html) }
  }
}

void setChildPlaylists(String html) {
  if(getCreatePlaylistChildDevice()) {
    ChildDeviceWrapper playlistDev = getPlaylistChild()
    if(playlistDev) { playlistDev.setPlaylists(html) }
  }
}

void publishGroupAnnouncementProgress(String correlationId, String phase, Map details = null) {
  if(!correlationId || !phase) { return }
  Map payload = [kind: 'groupAnnouncementProgress', correlationId: correlationId,
    phase: phase, playerId: getId()]
  if(details instanceof Map) { payload.putAll(details) }
  publishGroupAnnouncementProgressToParent(payload)
}

// =============================================================================
// End Websocket Incoming Data Processing
// =============================================================================
