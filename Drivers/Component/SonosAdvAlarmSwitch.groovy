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

@Field static final String PENDING_BATCH_EVENTS_KEY = 'pendingBatchEvents'
@Field static final String BATCH_EVENTS_SCHEDULED_KEY = 'batchEventsScheduled'
@Field static final String LAST_SENT_BATCH_EVENTS_KEY = 'lastSentBatchEvents'
@Field static final Integer BATCH_EVENTS_PER_DRAIN = 8
@Field static final Integer BATCH_EVENTS_INTERVAL_MS = 200


metadata {
  definition(
    name: 'Sonos Advanced Alarm Switch',
    version: '0.19.5',
    namespace: 'dwinks',
    author: 'Daniel Winks',
    component: true,
    singleThreaded: true,
    importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Drivers/Component/SonosAdvAlarmSwitch.groovy'
  ) {
    attribute 'sonosAlarmRequest', 'string'
    capability 'Switch'
    capability 'Refresh'
    capability 'Actuator'

    command 'setAlarmTime', [[name: 'Time (HH:mm:ss)', type: 'STRING']]
    command 'setAlarmVolume', [[name: 'Volume (0-100)', type: 'NUMBER']]
    command 'setRecurrence', [[name: 'Recurrence', type: 'ENUM', constraints: ['ONCE', 'DAILY', 'WEEKDAYS', 'WEEKENDS']]]
    command 'setDuration', [[name: 'Duration (HH:mm:ss)', type: 'STRING']]
    command 'setAlarmRoom', [[name: 'Player ID (RINCON)', type: 'STRING']]
    command 'setAlarmSource', [[name: 'Program URI', type: 'STRING'], [name: 'Program Metadata', type: 'STRING']]
    command 'setPlayMode', [[name: 'Play Mode', type: 'ENUM', constraints: ['NORMAL', 'REPEAT_ALL', 'SHUFFLE_NOREPEAT', 'SHUFFLE']]]
    command 'setIncludeGroupedRooms', [[name: 'Include rooms currently grouped with this room?', description: 'When enabled, the alarm also plays in other rooms grouped with the alarm room when it sounds.', type: 'ENUM', constraints: ['true', 'false']]]

    attribute 'alarmTime', 'string'
    attribute 'alarmVolume', 'number'
    attribute 'recurrence', 'string'
    attribute 'room', 'string'
    attribute 'duration', 'string'
    attribute 'alarmSource', 'string'
    attribute 'playMode', 'string'
    attribute 'includeGroupedRooms', 'string'
    // Live state from the AVTransport alarm variables; separate from the enabled (switch) state.
    attribute 'alarmRunning', 'enum', ['true', 'false']
    attribute 'alarmLoggedStartTime', 'string'
  }
  preferences {
    input name: 'logLevel', type: 'enum', title: 'Logging level', options: [diagnostic: 'Diagnostic', trace: 'Trace', debug: 'Debug', info: 'Info', warn: 'Warn', error: 'Error', off: 'Off'], defaultValue: 'info'
  }
}

@Field static final String SONOS_ALARM_REQUEST_ATTRIBUTE = 'sonosAlarmRequest'

void sendParentAppRequest(String action, Object value = null) {
  Map payload = [version: 1, channel: 'alarmSwitch', action: action,
    sourceDni: device.getDeviceNetworkId(), requestId: UUID.randomUUID().toString()]
  if(value != null) { payload.value = value }
  logDiagnostic("Emitting ${SONOS_ALARM_REQUEST_ATTRIBUTE} event action=${action}, requestId=${payload.requestId}")
  sendEvent(name: SONOS_ALARM_REQUEST_ATTRIBUTE, value: JsonOutput.toJson(payload), isStateChange: true)
}

void on() { sendParentAppRequest('setEnabled', true) }
void off() { sendParentAppRequest('setEnabled', false) }
void installed() { initialize() }
void updated() { initialize() }
void initialize() { configure() }
void configure() {
  unschedule()
  state.remove(BATCH_EVENTS_SCHEDULED_KEY)
  schedulePendingBatchEvents()
}
void refresh() {
  String householdId = device.getDataValue('householdId')
  if(householdId) { sendParentAppRequest('refresh', householdId) }
}
void setAlarmTime(String time) { sendParentAppRequest('setTime', time) }
void setAlarmVolume(BigDecimal volume) { sendParentAppRequest('setVolume', volume?.intValue()) }
void setRecurrence(String recurrence) { sendParentAppRequest('setRecurrence', recurrence) }
void setDuration(String duration) { sendParentAppRequest('setDuration', duration) }
void setAlarmRoom(String playerId) { sendParentAppRequest('setRoom', playerId) }
void setAlarmSource(String programUri, String programMetadata) { sendParentAppRequest('setSource', [programUri: programUri, programMetadata: programMetadata]) }
void setPlayMode(String playMode) { sendParentAppRequest('setPlayMode', playMode) }
void setIncludeGroupedRooms(String include) { sendParentAppRequest('setIncludeGroupedRooms', include == 'true') }

void applyStateBatch(String jsonAttributes) {
  Map attributes
  try { attributes = (Map)parseJson(jsonAttributes) }
  catch(Exception e) { logWarn("Ignoring malformed alarm batch: ${e.message}"); return }
  if(!(attributes instanceof Map) || attributes.isEmpty()) { return }
  Map<String, Map> pending = state[PENDING_BATCH_EVENTS_KEY] instanceof Map
      ? (Map<String, Map>)state[PENDING_BATCH_EVENTS_KEY] : [:]
  Map<String, Map> lastSent = state[LAST_SENT_BATCH_EVENTS_KEY] instanceof Map
      ? (Map<String, Map>)state[LAST_SENT_BATCH_EVENTS_KEY] : [:]
  attributes.each { Object rawName, Object rawValue ->
    String name = rawName?.toString()
    Map event = rawValue instanceof Map && ((Map)rawValue).containsKey('value') ? (Map)rawValue : [value: rawValue]
    Map previous = pending[name] instanceof Map ? pending[name] : lastSent[name]
    if(name && event.value != null && (!previous || previous.value != event.value || previous.unit != event.unit)) {
      pending[name] = event
    } else if(name && event.value != null) {
      // Only a cacheSource=lastSent line whose value differs from the live attribute proves the last-sent cache is stale; a pending duplicate has not been flushed yet.
      logDiagnostic("Batch suppressed ${name}=${event.value}; cacheSource=${pending[name] instanceof Map ? 'pending' : 'lastSent'}, cached=${previous?.value}, liveAttribute=${device.currentValue(name)}")
    }
  }
  logDiagnostic("applyStateBatch received=${attributes.keySet()}, pendingAfter=${pending.keySet()}, scheduled=${state[BATCH_EVENTS_SCHEDULED_KEY]}")
  if(!pending.isEmpty()) {
    state[PENDING_BATCH_EVENTS_KEY] = pending
    schedulePendingBatchEvents()
  }
}

private void schedulePendingBatchEvents() {
  if(state[PENDING_BATCH_EVENTS_KEY] instanceof Map && !((Map)state[PENDING_BATCH_EVENTS_KEY]).isEmpty()
      && state[BATCH_EVENTS_SCHEDULED_KEY] != true) {
    state[BATCH_EVENTS_SCHEDULED_KEY] = true
    runInMillis(100, 'drainBatchEvents', [overwrite: true])
  }
}

void drainBatchEvents() {
  state.remove(BATCH_EVENTS_SCHEDULED_KEY)
  Map<String, Map> pending = state[PENDING_BATCH_EVENTS_KEY] instanceof Map
      ? (Map<String, Map>)state[PENDING_BATCH_EVENTS_KEY] : [:]
  if(pending.isEmpty()) { state.remove(PENDING_BATCH_EVENTS_KEY); return }
  Map<String, Map> lastSent = state[LAST_SENT_BATCH_EVENTS_KEY] instanceof Map
      ? (Map<String, Map>)state[LAST_SENT_BATCH_EVENTS_KEY] : [:]
  List<String> names = new ArrayList<String>(pending.keySet()).take(BATCH_EVENTS_PER_DRAIN)
  names.each { String name ->
    Map event = pending.remove(name) as Map
    try {
      if(event.unit) { sendEvent(name: name, value: event.value, unit: event.unit) }
      else { sendEvent(name: name, value: event.value) }
      lastSent[name] = event
    } catch(Exception e) {
      pending.put(name, event)
      logWarn("Could not emit ${name}; retaining it for retry: ${e.message}")
    }
  }
  if(!lastSent.isEmpty()) { state[LAST_SENT_BATCH_EVENTS_KEY] = lastSent }
  if(pending.isEmpty()) {
    state.remove(PENDING_BATCH_EVENTS_KEY)
  } else {
    state[PENDING_BATCH_EVENTS_KEY] = pending
    state[BATCH_EVENTS_SCHEDULED_KEY] = true
    runInMillis(BATCH_EVENTS_INTERVAL_MS, 'drainBatchEvents', [overwrite: true])
  }
}
