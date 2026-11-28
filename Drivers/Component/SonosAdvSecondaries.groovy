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
  if(settings.debugLogEnable == false) { return 'info' }
  return 'debug'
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
    name: 'Sonos Advanced Secondaries',
    version: '0.19.2',
    namespace: 'dwinks',
    author: 'Daniel Winks',
    component: true,
    singleThreaded: true,
    importUrl:'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Drivers/Component/SonosAdvSecondaries.groovy'
  ) {
      capability 'Initialize'
    }
  preferences {
    input name: 'logLevel', type: 'enum', title: 'Logging level', options: [diagnostic: 'Diagnostic', trace: 'Trace', debug: 'Debug', info: 'Info', warn: 'Warn', error: 'Error', off: 'Off'], defaultValue: 'info'
  }
}
// =============================================================================
// Fields
// =============================================================================
@Field static final Set<String> ACTIVE_SECONDARY_STATE_KEYS = Collections.unmodifiableSet(new HashSet<String>([
]))

@Field static final Set<String> ACTIVE_SECONDARY_DEVICE_DATA_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  'id',
  'deviceIp',
  'householdId',
]))

@Field static final Set<String> ACTIVE_SECONDARY_CURRENT_STATE_ATTRIBUTES = Collections.unmodifiableSet(new HashSet<String>([]))

@Field static final Set<String> ACTIVE_SECONDARY_SETTINGS_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  'logLevel',
  'logEnable',
  'debugLogEnable',
]))

// =============================================================================
// Migration-Prune Helpers — whitelist-driven for-each removal
// =============================================================================
Map<String, Object> pruneOrphanedSecondaryPersistence() {
  Map<String, Object> result = [
    stateRemoved: pruneOrphanStateKeys(state as Map, ACTIVE_SECONDARY_STATE_KEYS),
    deviceDataRemoved: pruneOrphanDeviceData(device, ACTIVE_SECONDARY_DEVICE_DATA_KEYS),
    currentStatesRemoved: pruneOrphanCurrentStates(device, ACTIVE_SECONDARY_CURRENT_STATE_ATTRIBUTES),
    settingsRemoved: pruneOrphanSettings(ACTIVE_SECONDARY_SETTINGS_KEYS),
  ]
  Integer total = ((List)result.stateRemoved).size() + ((List)result.deviceDataRemoved).size() +
    ((List)result.currentStatesRemoved).size() + ((List)result.settingsRemoved).size()
  if(total > 0) {
    logDebug("Secondary persistence prune: removed ${total} orphan value(s) (state=${result.stateRemoved}, deviceData=${result.deviceDataRemoved}, currentStates=${result.currentStatesRemoved}, settings=${result.settingsRemoved})")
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
// Initialize And Configure
// =============================================================================
void initialize() { configure() }
void configure() {
  pruneOrphanedSecondaryPersistence()
}
void installed() { configure() }
void updated() { configure() }
// =============================================================================
// End Initialize And Configure
// =============================================================================



// =============================================================================
// Websocket Connection and Initialization
// =============================================================================
// Getters and Setters
// =============================================================================
String getLocalApiUrl(){
  String deviceIp = this.device.getDataValue('deviceIp')
  if(!deviceIp) { return null }
  return "https://${deviceIp}:1443/api/v1/"
}
String getLocalUpnpHost(){
  String deviceIp = this.device.getDataValue('deviceIp')
  if(!deviceIp) { return null }
  return "${deviceIp}:1400"
}
String getLocalUpnpUrl(){
  String deviceIp = this.device.getDataValue('deviceIp')
  if(!deviceIp) { return null }
  return "http://${deviceIp}:1400"
}
String getHouseholdId(){
  return this.device.getDataValue('householdId')
}
void setHouseholdId(String householdId) {
  this.device.updateDataValue('householdId', householdId)
}

String getId() {
  return this.device.getDataValue('id')
}
void setId(String id) {
  this.device.updateDataValue('id', id)
}
// =============================================================================
// End Getters and Setters
// =============================================================================
// =============================================================================




// =============================================================================
