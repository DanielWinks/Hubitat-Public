/**
 *  MIT License
 *  Copyright 2026 Daniel Winks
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
import groovy.json.JsonOutput
import java.math.BigDecimal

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

metadata {
  definition(
    name: 'Sonos Advanced Alarm Manager',
    version: '0.19.5',
    namespace: 'dwinks',
    author: 'Daniel Winks',
    component: true,
    singleThreaded: true,
    importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Drivers/Component/SonosAdvAlarmManager.groovy'
  ) {
    attribute 'sonosAlarmRequest', 'string'
    // Values below are reported by Sonos AlarmClock events; they are not the hub's own settings.
    attribute 'alarmListVersion', 'string'
    attribute 'sonosTimeZone', 'string'
    attribute 'sonosTimeGeneration', 'string'
    attribute 'sonosTimeServer', 'string'
    attribute 'sonosDateFormat', 'string'
    attribute 'sonosTimeFormat', 'string'
    attribute 'sonosDailyIndexRefreshTime', 'string'
    capability 'Refresh'
    capability 'Actuator'

    command 'createAlarm', [
      [name: 'Start Time (HH:mm:ss)', type: 'STRING'],
      [name: 'Duration (HH:mm:ss)', type: 'STRING'],
      [name: 'Recurrence', type: 'ENUM', constraints: ['ONCE', 'DAILY', 'WEEKDAYS', 'WEEKENDS']],
      [name: 'Room UUID (RINCON)', type: 'STRING'],
      [name: 'Program URI', type: 'STRING'],
      [name: 'Program Metadata', type: 'STRING'],
      [name: 'Play Mode', type: 'ENUM', constraints: ['NORMAL', 'REPEAT_ALL', 'SHUFFLE_NOREPEAT', 'SHUFFLE']],
      [name: 'Volume (0-100)', type: 'NUMBER'],
      [name: 'Include rooms currently grouped with this room?', description: 'When enabled, the alarm also plays in other rooms grouped with the alarm room when it sounds.', type: 'ENUM', constraints: ['true', 'false']],
      [name: 'Enabled', type: 'ENUM', constraints: ['true', 'false']]
    ]
    command 'createAlarmFromFavorite', [
      [name: 'Favorite ID', type: 'STRING'],
      [name: 'Start Time (HH:mm:ss)', type: 'STRING'],
      [name: 'Duration (HH:mm:ss)', type: 'STRING'],
      [name: 'Recurrence', type: 'ENUM', constraints: ['ONCE', 'DAILY', 'WEEKDAYS', 'WEEKENDS']],
      [name: 'Room UUID (RINCON)', type: 'STRING'],
      [name: 'Play Mode', type: 'ENUM', constraints: ['NORMAL', 'REPEAT_ALL', 'SHUFFLE_NOREPEAT', 'SHUFFLE']],
      [name: 'Volume (0-100)', type: 'NUMBER'],
      [name: 'Include rooms currently grouped with this room?', description: 'When enabled, the alarm also plays in other rooms grouped with the alarm room when it sounds.', type: 'ENUM', constraints: ['true', 'false']],
      [name: 'Enabled', type: 'ENUM', constraints: ['true', 'false']]
    ]
    command 'createAlarmFromPlaylist', [
      [name: 'Playlist ID', type: 'STRING'],
      [name: 'Start Time (HH:mm:ss)', type: 'STRING'],
      [name: 'Duration (HH:mm:ss)', type: 'STRING'],
      [name: 'Recurrence', type: 'ENUM', constraints: ['ONCE', 'DAILY', 'WEEKDAYS', 'WEEKENDS']],
      [name: 'Room UUID (RINCON)', type: 'STRING'],
      [name: 'Play Mode', type: 'ENUM', constraints: ['NORMAL', 'REPEAT_ALL', 'SHUFFLE_NOREPEAT', 'SHUFFLE']],
      [name: 'Volume (0-100)', type: 'NUMBER'],
      [name: 'Include rooms currently grouped with this room?', description: 'When enabled, the alarm also plays in other rooms grouped with the alarm room when it sounds.', type: 'ENUM', constraints: ['true', 'false']],
      [name: 'Enabled', type: 'ENUM', constraints: ['true', 'false']]
    ]
    command 'destroyAlarm', [
      [name: 'Alarm ID', type: 'STRING'],
      [name: 'Room UUID (RINCON)', type: 'STRING']
    ]
  }
  preferences {
    input name: 'logLevel', type: 'enum', title: 'Logging level', options: [diagnostic: 'Diagnostic', trace: 'Trace', debug: 'Debug', info: 'Info', warn: 'Warn', error: 'Error', off: 'Off'], defaultValue: 'info'
  }
}

@Field static final String SONOS_ALARM_REQUEST_ATTRIBUTE = 'sonosAlarmRequest'


void sendParentAppRequest(String action, Map args = [:]) {
  Map payload = [version: 1, channel: 'alarmManager', action: action,
    sourceDni: device.getDeviceNetworkId(), householdId: device.getDataValue('householdId')?.toString(),
    requestId: UUID.randomUUID().toString(), args: args ?: [:]]
  logDiagnostic("Emitting ${SONOS_ALARM_REQUEST_ATTRIBUTE} event action=${action}, requestId=${payload.requestId}")
  sendEvent(name: SONOS_ALARM_REQUEST_ATTRIBUTE, value: JsonOutput.toJson(payload), isStateChange: true)
}

void refresh() { sendParentAppRequest('refresh') }
void createAlarm(String startTime, String duration, String recurrence, String roomUuid,
    String programUri, String programMetadata, String playMode, BigDecimal volume,
    String includeGroupedRooms, String enabled) {
  Integer alarmVolume = volume?.intValue()
  if(alarmVolume == null || alarmVolume < 0 || alarmVolume > 100) { return }
  if(!roomUuid || !programUri) { return }
  sendParentAppRequest('create', [
    StartLocalTime: startTime, Duration: duration, Recurrence: recurrence,
    Enabled: enabled == 'true' ? '1' : '0', RoomUUID: roomUuid,
    ProgramURI: programUri, ProgramMetaData: programMetadata ?: '',
    PlayMode: playMode, Volume: alarmVolume.toString(),
    IncludeLinkedZones: includeGroupedRooms == 'true' ? '1' : '0'
  ])
}
void createAlarmFromFavorite(String favoriteId, String startTime, String duration, String recurrence,
    String roomUuid, String playMode, BigDecimal volume, String includeGroupedRooms, String enabled) {
  createAlarmFromCatalogSource('favorite', favoriteId, startTime, duration, recurrence, roomUuid, playMode, volume, includeGroupedRooms, enabled)
}
void createAlarmFromPlaylist(String playlistId, String startTime, String duration, String recurrence,
    String roomUuid, String playMode, BigDecimal volume, String includeGroupedRooms, String enabled) {
  createAlarmFromCatalogSource('playlist', playlistId, startTime, duration, recurrence, roomUuid, playMode, volume, includeGroupedRooms, enabled)
}
private void createAlarmFromCatalogSource(String sourceType, String sourceId, String startTime, String duration,
    String recurrence, String roomUuid, String playMode, BigDecimal volume, String includeGroupedRooms, String enabled) {
  Integer alarmVolume = volume?.intValue()
  if(!sourceId || !roomUuid || alarmVolume == null || alarmVolume < 0 || alarmVolume > 100) { return }
  sendParentAppRequest('createFromCatalogSource', [sourceType: sourceType, sourceId: sourceId,
    StartLocalTime: startTime, Duration: duration, Recurrence: recurrence,
    Enabled: enabled == 'true' ? '1' : '0', RoomUUID: roomUuid,
    PlayMode: playMode, Volume: alarmVolume.toString(),
    IncludeLinkedZones: includeGroupedRooms == 'true' ? '1' : '0'
  ])
}
void destroyAlarm(String alarmId, String roomUuid) {
  if(!alarmId || !roomUuid) { return }
  sendParentAppRequest('destroy', [alarmId: alarmId, roomUuid: roomUuid])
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

@Field static volatile List<String> cachedTTSVoiceNames = null
@Field static volatile String cachedTTSDefaultVoice = null
