/**
 *  MIT License
 *  Copyright 2026 Daniel Winks (daniel.winks@gmail.com)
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
import java.time.Instant
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

// =============================================================================
// Sonos Advanced Preset
// One switch per Sonos preset. The parent app owns the preset configuration (kept in this device's data),
// evaluates the switch from live topology and playback, and runs activation. This driver only forwards
// on()/off() to the parent and never writes its own switch attribute: the parent app publishes it.
// =============================================================================

// =============================================================================
// Logging
// Levels from most to least detailed; Diagnostic logs everything. The parent app's "Override child logging
// preference" is held in memory per device and never changes this device's own preference.
// =============================================================================
@Field static final List<String> LOG_LEVELS = ['diagnostic', 'trace', 'debug', 'info', 'warn', 'error', 'off']
@Field static final ConcurrentHashMap<String, Map> LOGGING_OVERRIDE_BY_DNI = new ConcurrentHashMap<String, Map>()
@Field static final Map NO_LOGGING_OVERRIDE = Collections.unmodifiableMap([:])

String logPrefix() { return device ? (device.label ?: device.name).toString() : '' }
// Messages are taken as Object so a GString is only rendered when its level is enabled.
void logError(Object message) { if(loggingEnabled('error')) { log.error("${logPrefix()}: ${message}") } }
void logWarn(Object message) { if(loggingEnabled('warn')) { log.warn("${logPrefix()}: ${message}") } }
void logInfo(Object message) { if(loggingEnabled('info')) { log.info("${logPrefix()}: ${message}") } }
void logDebug(Object message) { if(loggingEnabled('debug')) { log.debug("${logPrefix()}: ${message}") } }
void logTrace(Object message) { if(loggingEnabled('trace')) { log.trace("${logPrefix()}: ${message}") } }

/** This device's own logging level preference. */
String getConfiguredLogLevel() {
  if(settings.logLevel != null) { return normalizeLogLevel(settings.logLevel.toString()) }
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

// =============================================================================
// Metadata
// =============================================================================
// Parent-bound requests carry [epoch, sequence]: epoch identifies this driver load, sequence is a per-DNI counter.
@Field static final Long DRIVER_EPOCH = Instant.now().toEpochMilli()
@Field static final ConcurrentHashMap<String, Long> PARENT_SEQUENCE_BY_DNI = new ConcurrentHashMap<String, Long>()

metadata {
  definition(
    name: 'Sonos Advanced Preset',
    version: '0.20.7',
    namespace: 'dwinks',
    author: 'Daniel Winks',
    component: true,
    singleThreaded: false,
    importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Drivers/Component/SonosAdvPreset.groovy'
  ) {
    capability 'Switch'
    capability 'Actuator'
  }
  preferences {
    input name: 'logLevel', type: 'enum', title: 'Logging level',
      options: [trace: 'Trace', debug: 'Debug', info: 'Info', warn: 'Warn', error: 'Error', off: 'Off'],
      defaultValue: 'info', required: false
  }
}

// =============================================================================
// Lifecycle
// =============================================================================
void installed() { logDebug('Installed') }
void updated() { logDebug('Preferences saved') }

// =============================================================================
// Commands
// =============================================================================
/** Activate the preset. The parent app answers by publishing the switch once the preset is observed playing. */
void on() { requestPreset('on') }

/** Stop the preset's playback when it is active; otherwise the parent only records the request. */
void off() { requestPreset('off') }

/** Direct call: the app's entry point validates, schedules its own callback and returns. */
void requestPreset(String command) {
  if(parent == null) { logWarn("${command}() ignored: this device has no parent app"); return }
  String dni = device.getDeviceNetworkId()
  Long nextSequence
  synchronized(PARENT_SEQUENCE_BY_DNI) {
    nextSequence = (PARENT_SEQUENCE_BY_DNI.get(dni) ?: 0L) + 1L
    PARENT_SEQUENCE_BY_DNI.put(dni, nextSequence)
  }
  Map payload = [
    version: 1,
    channel: 'presetRequest',
    presetDni: dni,
    requestId: UUID.randomUUID().toString(),
    epoch: DRIVER_EPOCH,
    sequence: nextSequence,
    createdAt: now(),
    command: command
  ]
  logDebug("Sending parent app request command=${command}, requestId=${payload.requestId}")
  try { parent.presetCommandRequest(payload) }
  catch(Exception e) { logWarn("parent.presetCommandRequest failed: ${e.message}") }
}
