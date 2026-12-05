/**
 *  Garage Door Left Open Alert
 *
 *  Sends a phone notification and/or plays a TTS announcement when a garage
 *  door has been left open, with optional repeat alerts and quiet modes.
 *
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

import com.hubitat.hub.domain.Event
import groovy.transform.CompileStatic
import groovy.transform.Field

// =============================================================================
// CONSTANTS
// =============================================================================

@Field static final Map<String, String> ALERT_DELAY_OPTIONS = [
  '5': '5 minutes', '10': '10 minutes', '15': '15 minutes', '20': '20 minutes', '30': '30 minutes',
  '45': '45 minutes', '60': '60 minutes', '90': '90 minutes', '120': '120 minutes'
]
@Field static final Map<String, String> REPEAT_OPTIONS = [
  '0': 'Never', '3': '3 minutes', '5': '5 minutes', '10': '10 minutes', '15': '15 minutes', '30': '30 minutes'
]
@Field static final Integer DEFAULT_ALERT_DELAY_MINUTES = 10
@Field static final Integer DEFAULT_REPEAT_MINUTES = 0

@Field static final Map<String, String> LOG_LEVEL_OPTIONS = [
  'trace': 'Trace', 'debug': 'Debug', 'info': 'Info', 'warn': 'Warn', 'error': 'Error', 'off': 'Off'
]
@Field static final List<String> LOG_LEVELS = ['trace', 'debug', 'info', 'warn', 'error', 'off']

// =============================================================================
// METADATA AND PREFERENCES
// =============================================================================

definition(
  name: 'Garage Door Left Open Alert',
  namespace: 'dwinks',
  author: 'Daniel Winks',
  description: 'Alerts phones and speakers when a garage door has been left open.',
  category: 'Safety & Security',
  iconUrl: '',
  iconX2Url: '',
  iconX3Url: '',
  singleThreaded: true,
  importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Apps/GarageDoorLeftOpenAlert.groovy'
)

preferences { page(name: 'mainPage') }

Map mainPage() {
  dynamicPage(name: 'mainPage', title: 'Garage Door Left Open Alert', install: true, uninstall: true) {
    section('<b>Garage Doors</b>') {
      input 'garageDoors', 'capability.garageDoorControl', title: 'Garage door(s) to monitor', required: true, multiple: true
    }

    section('<b>Notify</b>') {
      input 'notificationDevices', 'capability.notification', title: 'Phones to send a message to', required: false, multiple: true, submitOnChange: true
      input 'speakers', 'capability.speechSynthesis', title: 'Speakers to play a TTS announcement on', required: false, multiple: true, submitOnChange: true
      if (!settings.notificationDevices && !settings.speakers) {
        paragraph '<b>Select at least one phone or speaker, otherwise no alerts will be delivered.</b>'
      }
    }

    section('<b>Timing</b>') {
      input 'alertDelayMinutes', 'enum', title: 'How long after opening to alert', options: ALERT_DELAY_OPTIONS,
        required: true, defaultValue: DEFAULT_ALERT_DELAY_MINUTES.toString()
      input 'repeatMinutes', 'enum', title: 'How long between repeat alerts', options: REPEAT_OPTIONS,
        required: true, defaultValue: DEFAULT_REPEAT_MINUTES.toString()
    }

    section('<b>Quiet Modes</b>') {
      input 'quietModes', 'mode', title: 'Never alert while in these modes', required: false, multiple: true
      paragraph 'An alert that comes due during one of these modes is held, and is sent when the mode changes if the door is still open.'
    }

    section('<b>App</b>') {
      label title: 'Name this app instance', required: false
      input 'logLevel', 'enum', title: 'Log level', options: LOG_LEVEL_OPTIONS, required: true, defaultValue: 'info'
    }
  }
}

// =============================================================================
// LOGGING
// =============================================================================

@CompileStatic
static boolean shouldLog(String configuredLevel, String messageLevel) {
  int configured = LOG_LEVELS.indexOf(configuredLevel)
  if (configured < 0) { configured = LOG_LEVELS.indexOf('info') }
  return LOG_LEVELS.indexOf(messageLevel) >= configured
}

private String logPrefix() { return "${app.label ?: 'Garage Door Left Open Alert'}" }
private void logTrace(String message) { if (shouldLog(settings.logLevel as String, 'trace')) { log.trace("${logPrefix()}: ${message}") } }
private void logDebug(String message) { if (shouldLog(settings.logLevel as String, 'debug')) { log.debug("${logPrefix()}: ${message}") } }
private void logInfo(String message) { if (shouldLog(settings.logLevel as String, 'info')) { log.info("${logPrefix()}: ${message}") } }
private void logWarn(String message) { if (shouldLog(settings.logLevel as String, 'warn')) { log.warn("${logPrefix()}: ${message}") } }
private void logError(String message) { if (shouldLog(settings.logLevel as String, 'error')) { log.error("${logPrefix()}: ${message}") } }

// =============================================================================
// LIFECYCLE
// =============================================================================

void installed() { initialize() }

void updated() { configure() }

void initialize() { configure() }

void uninstalled() {
  unschedule()
  unsubscribe()
}

void configure() {
  unschedule()
  unsubscribe()
  subscribe(settings.garageDoors, 'door', 'doorHandler')
  subscribe(location, 'mode', 'modeHandler')
  subscribe(location, 'systemStart', 'systemStartHandler')
  reconcileDoors()
  checkDoors()
}

// =============================================================================
// EVENT HANDLERS
// =============================================================================

void doorHandler(Event event) {
  logDebug("Door event from device ${event.deviceId}: ${event.value}")
  Map openDoors = copyOpenDoors()
  applyDoorValue(openDoors, event.deviceId.toString(), event.value as String, now())
  state.openDoors = openDoors
  checkDoors()
}

void modeHandler(Event event) {
  logDebug("Mode changed to ${event.value}")
  checkDoors()
}

void systemStartHandler(Event event) {
  logDebug('Hub started; checking garage doors')
  reconcileDoors()
  checkDoors()
}

// =============================================================================
// ALERT LOGIC
// =============================================================================

/**
 * Brings tracked doors in line with their current values. Doors already being
 * tracked keep their original open time; doors no longer selected are dropped.
 */
void reconcileDoors() {
  Map previous = copyOpenDoors()
  Map openDoors = [:]
  Long timestamp = now()
  settings.garageDoors?.each { door ->
    String doorId = door.id.toString()
    if (previous.containsKey(doorId)) { openDoors[doorId] = previous[doorId] }
    applyDoorValue(openDoors, doorId, door.currentValue('door') as String, timestamp)
  }
  state.openDoors = openDoors
}

/**
 * Sends any alerts that are due and schedules the next check. A single
 * scheduled job covers all doors.
 */
void checkDoors() {
  unschedule('checkDoors')
  Map openDoors = copyOpenDoors()
  if (!openDoors) {
    state.openDoors = openDoors
    return
  }

  Long timestamp = now()
  boolean quiet = isQuietMode(location.mode as String, settings.quietModes as List)
  Integer delayMinutes = minutesSetting(settings.alertDelayMinutes, DEFAULT_ALERT_DELAY_MINUTES)
  Integer repeatMinutes = minutesSetting(settings.repeatMinutes, DEFAULT_REPEAT_MINUTES)
  List<String> messages = []
  Long nextDue = null

  settings.garageDoors?.each { door ->
    String doorId = door.id.toString()
    Map entry = openDoors[doorId] as Map
    if (entry == null) { return }
    // Guards against a missed "closed" event.
    if (door.currentValue('door') == 'closed') {
      openDoors.remove(doorId)
      return
    }

    Long due = nextAlertAt(entry.openedAt as Long, entry.lastAlertAt as Long, delayMinutes, repeatMinutes)
    if (due != null && due <= timestamp && !quiet) {
      messages << buildMessage(door.displayName as String, entry.openedAt as Long, timestamp)
      entry.lastAlertAt = timestamp
      due = nextAlertAt(entry.openedAt as Long, timestamp, delayMinutes, repeatMinutes)
    }
    // Overdue alerts held by a quiet mode are released by modeHandler.
    if (due != null && due > timestamp && (nextDue == null || due < nextDue)) { nextDue = due }
  }

  state.openDoors = openDoors
  if (nextDue != null) {
    Integer seconds = secondsUntil(nextDue, timestamp)
    logTrace("Next garage door check in ${seconds} seconds")
    runIn(seconds, 'checkDoors')
  }
  if (messages) { sendAlert(messages.join(' ')) }
}

void sendAlert(String message) {
  logInfo(message)
  settings.notificationDevices?.each { phone ->
    try {
      phone.deviceNotification(message)
    } catch (Exception e) {
      logError("Notification to ${phone.displayName} failed: ${e.message}")
    }
  }
  settings.speakers?.each { speaker ->
    try {
      speaker.speak(message)
    } catch (Exception e) {
      logError("Announcement on ${speaker.displayName} failed: ${e.message}")
    }
  }
  if (!settings.notificationDevices && !settings.speakers) {
    logWarn('No phones or speakers are selected; the alert was only logged')
  }
}

private Map copyOpenDoors() {
  Map copy = [:]
  (state.openDoors as Map)?.each { Object doorId, Object entry ->
    copy[doorId.toString()] = new LinkedHashMap(entry as Map)
  }
  return copy
}

// =============================================================================
// PURE HELPERS
// =============================================================================

/**
 * "closed" ends tracking. "closing", "unknown" and missing values leave it
 * unchanged, so a close that fails and reverses keeps the original open time.
 * Anything else ("open", "opening", partially open) starts tracking.
 */
@CompileStatic
static void applyDoorValue(Map openDoors, String doorId, String value, Long timestamp) {
  if (value == 'closed') {
    openDoors.remove(doorId)
  } else if (value && value != 'closing' && value != 'unknown' && !openDoors.containsKey(doorId)) {
    openDoors.put(doorId, [openedAt: timestamp])
  }
}

/** Epoch millis of the next alert, or null when no further alert is wanted. */
@CompileStatic
static Long nextAlertAt(Long openedAt, Long lastAlertAt, Integer delayMinutes, Integer repeatMinutes) {
  if (lastAlertAt == null) { return openedAt + delayMinutes * 60000L }
  if (repeatMinutes <= 0) { return null }
  return lastAlertAt + repeatMinutes * 60000L
}

@CompileStatic
static Integer minutesSetting(Object value, Integer fallback) {
  String text = value?.toString()
  return text?.isInteger() ? text.toInteger() : fallback
}

@CompileStatic
static boolean isQuietMode(String currentMode, List quietModes) {
  return quietModes != null && quietModes.contains(currentMode)
}

@CompileStatic
static Integer secondsUntil(Long due, Long timestamp) {
  long remaining = due - timestamp
  return Math.max(1L, (remaining + 999L).intdiv(1000L) as long) as Integer
}

@CompileStatic
static String buildMessage(String doorName, Long openedAt, Long timestamp) {
  double elapsed = (timestamp - openedAt) / 60000.0d
  long minutes = Math.max(1L, Math.round(elapsed))
  return "${doorName} has been left open for ${minutes} ${minutes == 1L ? 'minute' : 'minutes'}.".toString()
}
