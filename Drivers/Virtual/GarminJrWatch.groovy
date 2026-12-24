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

// Virtual device for a Garmin Jr. watch. It never contacts the watch: an
// external service calls the set* commands (for example through Maker API) with
// what the watch's notifications reported.
//
// Garmin only sends notifications, so two values are coarser than they look:
//   battery - 100 after "fully charged", or just under a low battery alert's
//             threshold. lastBatteryReport says how old it is.
//   steps   - the last step milestone reached today, not a live count.

import groovy.transform.CompileStatic
import groovy.transform.Field

// =============================================================================
// Constants
// =============================================================================

@Field static final List<String> CHARGING_STATES = ['charging', 'charged', 'not charging']
@Field static final List<String> POWER_STATES = ['on', 'off']
@Field static final List<String> LOG_LEVELS = ['trace', 'debug', 'info', 'warn', 'error', 'off']
@Field static final String DEFAULT_HOME_ZONE = 'Home'
@Field static final String DEFAULT_LOG_LEVEL = 'info'

// =============================================================================
// Metadata & Preferences
// =============================================================================

metadata {
  definition(name: 'Garmin Jr Watch', namespace: 'dwinks', author: 'Daniel Winks', singleThreaded: true, importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Drivers/Virtual/GarminJrWatch.groovy') {
    capability 'Sensor'
    capability 'PresenceSensor'
    capability 'Battery'
    capability 'StepSensor'

    command 'setZone', [[name: 'Zone*', type: 'STRING', description: 'Place the watch is at, or Away']]
    command 'setChargingState', [[name: 'State*', type: 'ENUM', constraints: ['charging', 'charged', 'not charging']]]
    command 'setWatchPower', [[name: 'Power*', type: 'ENUM', constraints: ['on', 'off']]]
    command 'setBattery', [[name: 'Percent*', type: 'NUMBER'], [name: 'Reported at', type: 'STRING']]
    command 'setSteps', [[name: 'Steps*', type: 'NUMBER']]

    attribute 'zone', 'STRING'
    attribute 'chargingState', 'ENUM', ['charging', 'charged', 'not charging']
    attribute 'watchPower', 'ENUM', ['on', 'off']
    attribute 'lastBatteryReport', 'STRING'
  }
  preferences {
    input(name: 'homeZone', type: 'text', title: 'Home zone name', description: 'Presence is "present" while the watch is in this zone', defaultValue: 'Home', required: true)
    input(name: 'logLevel', type: 'enum', title: 'Logging level', options: ['trace': 'Trace', 'debug': 'Debug', 'info': 'Info', 'warn': 'Warn', 'error': 'Error', 'off': 'Off'], defaultValue: 'info', required: true)
  }
}

// =============================================================================
// Lifecycle
// =============================================================================

void installed() { initialize() }
void updated() { configure() }
void initialize() { configure() }

void configure() {
  // The home zone's name may have changed.
  String zone = device.currentValue('zone') as String
  if (zone) { updatePresence(zone) }
}

// =============================================================================
// Commands
// =============================================================================

void setZone(String zone) {
  String name = zone?.trim()
  if (!name) {
    logWarn('Ignored an empty zone')
    return
  }
  updateAttribute('zone', name)
  updatePresence(name)
}

void setChargingState(String chargingState) {
  setEnumAttribute('chargingState', chargingState, CHARGING_STATES)
}

void setWatchPower(String power) {
  setEnumAttribute('watchPower', power, POWER_STATES)
}

void setBattery(Object percent, String reportedAt = null) {
  Integer level = toWholeNumber(percent)
  if (level == null || level < 0 || level > 100) {
    logWarn("Ignored battery level '${percent}'")
    return
  }
  updateAttribute('battery', level, '%')
  if (reportedAt?.trim()) { updateAttribute('lastBatteryReport', reportedAt.trim()) }
}

void setSteps(Object steps) {
  Integer count = toWholeNumber(steps)
  if (count == null || count < 0) {
    logWarn("Ignored step count '${steps}'")
    return
  }
  updateAttribute('steps', count, 'steps')
}

// =============================================================================
// Attribute Updates
// =============================================================================

private void updatePresence(String zone) {
  updateAttribute('presence', presenceFor(zone, settings.homeZone as String))
}

private void setEnumAttribute(String name, String value, List<String> allowed) {
  String normalized = value?.trim()?.toLowerCase()
  if (!allowed.contains(normalized)) {
    logWarn("Ignored ${name} '${value}'; expected one of ${allowed.join(', ')}")
    return
  }
  updateAttribute(name, normalized)
}

private void updateAttribute(String name, Object value, String unit = null) {
  if (device.currentValue(name)?.toString() == value.toString()) {
    logDebug("${name} is already ${value}")
    return
  }
  String text = "${device.displayName} ${name} is ${value}${unit == '%' ? '%' : ''}"
  Map event = [name: name, value: value, descriptionText: text]
  if (unit) { event.unit = unit }
  sendEvent(event)
  logInfo(text)
}

// =============================================================================
// Pure Helpers
// =============================================================================

@CompileStatic
String presenceFor(String zone, String homeZone) {
  String home = homeZone?.trim() ?: DEFAULT_HOME_ZONE
  return zone.trim().equalsIgnoreCase(home) ? 'present' : 'not present'
}

@CompileStatic
Integer toWholeNumber(Object value) {
  if (value == null) { return null }
  try {
    return new BigDecimal(value.toString().trim()).intValue()
  } catch (NumberFormatException ignored) {
    return null
  }
}

// =============================================================================
// Logging
// =============================================================================

@CompileStatic
Boolean isLogged(String level, String configured) {
  String threshold = LOG_LEVELS.contains(configured) ? configured : DEFAULT_LOG_LEVEL
  return threshold != 'off' && LOG_LEVELS.indexOf(level) >= LOG_LEVELS.indexOf(threshold)
}

private void logDebug(String message) { if (isLogged('debug', settings.logLevel as String)) { log.debug(message) } }
private void logInfo(String message) { if (isLogged('info', settings.logLevel as String)) { log.info(message) } }
private void logWarn(String message) { if (isLogged('warn', settings.logLevel as String)) { log.warn("${device.displayName}: ${message}") } }
