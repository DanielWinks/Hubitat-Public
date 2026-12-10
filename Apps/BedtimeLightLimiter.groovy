/**
 * Bedtime Light Limiter
 *
 * MIT License
 * Copyright 2026 Daniel Winks (daniel.winks@gmail.com)
 */

import groovy.transform.CompileStatic
import groovy.transform.Field

@Field static final List<String> LOG_LEVELS = ['trace', 'debug', 'info', 'warn', 'error', 'off']
@Field static final Map<String, String> LOG_LEVEL_OPTIONS = [
  trace: 'Trace', debug: 'Debug', info: 'Info', warn: 'Warn', error: 'Error', off: 'Off'
]

definition(
  name: 'Bedtime Light Limiter',
  namespace: 'dwinks',
  author: 'Daniel Winks',
  description: 'Temporarily allows manual light adjustments during a nightly lockout, then restores the remotely-set brightness.',
  category: 'Convenience',
  iconUrl: '',
  iconX2Url: '',
  iconX3Url: '',
  singleThreaded: true,
  importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Apps/BedtimeLightLimiter.groovy'
)

preferences { page(name: 'mainPage') }

Map mainPage() {
  dynamicPage(name: 'mainPage', title: 'Bedtime Light Limiter', install: true, uninstall: true) {
    section('<b>Lights</b>') {
      input 'lights', 'capability.switch', title: 'Dimmer(s) or switch(es)', required: true, multiple: true
      input 'allowSeconds', 'number', title: 'How long to allow light on (seconds)', required: true,
        range: '10..3600', defaultValue: 300
      input 'fadeSeconds', 'number', title: 'How long to fade light to previous brightness (seconds)', required: true,
        range: '0..60', defaultValue: 10
      input 'resetTimer', 'bool', title: 'Reset timer with each manual adjustment', required: true, defaultValue: false
    }
    section('<b>Optional Speech</b>') {
      input 'speechDevice', 'capability.speechSynthesis', title: 'Speech device', required: false, submitOnChange: true
      if (settings.speechDevice) {
        input 'speechMessage', 'text', title: 'Speech message', required: false
      }
    }
    section('<b>Lockout mode</b>') {
      input 'startTime', 'time', title: 'Start time', required: true
      input 'endTime', 'time', title: 'End time', required: true
      paragraph 'Manual light changes are limited only during this daily time window. The window may cross midnight.'
    }
    section('<b>App</b>') {
      label title: 'Name this app instance', required: false
      input 'logLevel', 'enum', title: 'Log level', options: LOG_LEVEL_OPTIONS, required: true, defaultValue: 'info'
    }
  }
}

@CompileStatic
static boolean shouldLog(String configuredLevel, String messageLevel) {
  int configured = LOG_LEVELS.indexOf(configuredLevel)
  if (configured < 0) { configured = LOG_LEVELS.indexOf('info') }
  return LOG_LEVELS.indexOf(messageLevel) >= configured
}

private String prefix() { return "${app.label ?: 'Bedtime Light Limiter'}" }
private void logTrace(String message) { if (shouldLog(settings.logLevel as String, 'trace')) { log.trace("${prefix()}: ${message}") } }
private void logDebug(String message) { if (shouldLog(settings.logLevel as String, 'debug')) { log.debug("${prefix()}: ${message}") } }
private void logInfo(String message) { if (shouldLog(settings.logLevel as String, 'info')) { log.info("${prefix()}: ${message}") } }
private void logWarn(String message) { if (shouldLog(settings.logLevel as String, 'warn')) { log.warn("${prefix()}: ${message}") } }
private void logError(String message) { if (shouldLog(settings.logLevel as String, 'error')) { log.error("${prefix()}: ${message}") } }

void installed() { initialize() }
void updated() { configure() }
void initialize() { configure() }
void uninstalled() {
  unschedule()
  unsubscribe()
  logInfo('Uninstalled; subscriptions and pending restores cleared.')
}

void configure() {
  unschedule('restoreLight')
  unsubscribe()
  List<String> selectedIds = settings.lights ?
    settings.lights.collect { device -> device.id.toString() } : []
  Set<String> removedIds = new LinkedHashSet<String>()
  state.keySet().each { Object key ->
    String stateKey = key.toString()
    if (stateKey.startsWith('baseline_') || stateKey.startsWith('expiry_') || stateKey.startsWith('target_')) {
      String id = stateKey.substring(stateKey.indexOf('_') + 1)
      if (!selectedIds.contains(id)) { removedIds.add(id) }
    }
  }
  removedIds.each { String id ->
    state.remove("baseline_${id}".toString())
    state.remove("expiry_${id}".toString())
    state.remove("target_${id}".toString())
    logInfo("Removed tracking state for no-longer-selected light ${id}.")
  }
  if (!settings.lights) {
    logError('No lights are configured; select at least one dimmer or switch.')
    return
  }
  subscribe(settings.lights, 'switch', 'lightEvent')
  subscribe(settings.lights, 'level', 'lightEvent')
  logInfo("Configured ${settings.lights.size()} light(s); monitoring manual and remote changes.")
  settings.lights.each { device ->
    Integer currentLevel = safeLevel(device)
    if (currentLevel != null && state["baseline_${device.id}"] == null) {
      state["baseline_${device.id}"] = currentLevel
      logDebug("Initialized baseline for ${device.displayName} to ${currentLevel}%.")
    }
    String dni = device.id.toString()
    Long expiry = state["expiry_${dni}"] == null ? null : (state["expiry_${dni}"] as Long)
    if (expiry != null) {
      Integer remaining = Math.max(1, (int) Math.ceil((expiry - now()) / 1000.0d))
      runIn(remaining, 'restoreLight', [data: [deviceId: dni, expiry: expiry], overwrite: false])
      logDebug("Re-armed pending restore for ${device.displayName} in ${remaining}s.")
    }
  }
}

void lightEvent(com.hubitat.hub.domain.Event event) {
  String dni = event.deviceId?.toString()
  if (!dni) {
    logWarn('Received a light event without a device ID; ignoring it.')
    return
  }
  Object target = settings.lights?.find { it.id.toString() == dni }
  if (!target) {
    logWarn("Received event from unconfigured device ${dni}; ignoring it.")
    return
  }
  boolean physical = false
  try { physical = event.isPhysical() } catch (Exception ignored) {
    logWarn("Could not determine whether ${target.displayName} event was physical; treating it as remote.")
  }
  String attributeName = event.name?.toString()
  Integer value = event.value == null ? null : toInteger(event.value)
  logTrace("Event ${attributeName}=${event.value} from ${target.displayName}; physical=${physical}.")

  if (!physical) {
    if (attributeName != 'level') {
      logTrace("Ignoring remote ${attributeName} event for brightness baseline.")
      return
    }
    Integer remoteLevel = value
    if (remoteLevel != null && remoteLevel >= 0 && remoteLevel <= 100) {
      state["baseline_${dni}"] = remoteLevel
      logInfo("Recorded remote baseline ${remoteLevel}% for ${target.displayName}.")
    } else {
      logDebug("Remote ${attributeName} event did not provide a usable brightness baseline.")
    }
    return
  }

  String switchValue = attributeName == 'switch' ? event.value?.toString() : null
  if (switchValue == 'off') {
    state.remove("expiry_${dni}")
    state.remove("target_${dni}")
    logDebug("Manual off from ${target.displayName}; no on-timer is needed.")
    return
  }
  if (!isLockoutActive()) {
    logDebug("Manual change from ${target.displayName} is outside lockout hours; not starting a restore timer.")
    return
  }
  Long existingExpiry = state["expiry_${dni}"] == null ? null : (state["expiry_${dni}"] as Long)
  if (existingExpiry != null && existingExpiry > now() && !(settings.resetTimer as Boolean)) {
    logDebug("Manual adjustment from ${target.displayName}; retaining existing timer.")
    return
  }
  Integer baseline = state["baseline_${dni}"] == null ? null : (state["baseline_${dni}"] as Integer)
  if (baseline == null) {
    baseline = 0
    logWarn("No remote brightness baseline exists for ${target.displayName}; restoring to off.")
  }
  Long expiry = now() + ((settings.allowSeconds as Integer) * 1000L)
  state["expiry_${dni}"] = expiry
  state["target_${dni}"] = baseline
  Integer delay = Math.max(1, settings.allowSeconds as Integer)
  runIn(delay, 'restoreLight', [data: [deviceId: dni, expiry: expiry], overwrite: false])
  logInfo("Manual ${attributeName} change from ${target.displayName}; restore to ${baseline}% scheduled in ${delay}s.")
}

void restoreLight(Map data) {
  String dni = data.deviceId?.toString()
  if (!dni) {
    logError('Restore callback had no device ID.')
    return
  }
  Long expectedExpiry = data.expiry as Long
  Long currentExpiry = state["expiry_${dni}"] == null ? null : (state["expiry_${dni}"] as Long)
  if (currentExpiry == null || currentExpiry != expectedExpiry) {
    logDebug("Ignoring stale restore callback for ${dni}.")
    return
  }
  Object target = settings.lights?.find { it.id.toString() == dni }
  if (!target) {
    logWarn("Restore target ${dni} is no longer configured.")
    state.remove("expiry_${dni}")
    state.remove("target_${dni}")
    return
  }
  Integer level = state["target_${dni}"] as Integer
  try {
    if (level <= 0) {
      target.off()
    } else if ((settings.fadeSeconds as Integer) > 0) {
      target.setLevel(level, settings.fadeSeconds as Integer)
    } else {
      target.setLevel(level)
    }
    logInfo("Restoring ${target.displayName} to ${level}% over ${settings.fadeSeconds}s.")
    if (settings.speechDevice && settings.speechMessage) {
      settings.speechDevice.speak(settings.speechMessage as String)
      logDebug("Spoke restore message for ${target.displayName}.")
    }
  } catch (Exception e) {
    logError("Failed restoring ${target.displayName}: ${e.message}")
  } finally {
    state.remove("expiry_${dni}")
    state.remove("target_${dni}")
  }
}

private boolean isLockoutActive() {
  Date start = timeToday(settings.startTime as String)
  Date end = timeToday(settings.endTime as String)
  Date current = new Date()
  if (start.time == end.time) { return false }
  if (start.before(end)) { return !current.before(start) && current.before(end) }
  return !current.before(start) || current.before(end)
}

private Integer safeLevel(Object device) {
  try {
    Object value = device.currentValue('level')
    return value == null ? null : toInteger(value)
  } catch (Exception e) {
    logTrace("Unable to read current level: ${e.message}")
    return null
  }
}

private Integer toInteger(Object value) {
  try { return Integer.valueOf(value.toString()) } catch (Exception ignored) { return null }
}
