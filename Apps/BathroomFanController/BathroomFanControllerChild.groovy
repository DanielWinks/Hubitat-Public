/**
 *  ============================================================================
 *  BATHROOM FAN CONTROLLER CHILD - SMART HUMIDITY-BASED FAN AUTOMATION
 *  ============================================================================
 *
 *  PURPOSE:
 *  This app automatically controls a bathroom exhaust fan based on humidity levels.
 *  It monitors humidity sensors and turns the fan on when humidity rises rapidly
 *  (like when someone takes a shower), then turns it off when humidity returns to
 *  normal levels. This helps prevent mold/mildew while saving energy.
 *
 *  HOW IT WORKS (THE BIG PICTURE):
 *  1. The app constantly monitors humidity sensor(s) in your bathroom
 *  2. It tracks the "normal" humidity levels over time using statistical averages
 *  3. When humidity suddenly spikes above the stable baseline with a rapid rise,
 *     it turns on the fan
 *  4. The fan stays on until humidity drops back to normal levels
 *  5. Safety features prevent the fan from running too long or when door is open
 *
 *  KEY CONCEPTS FOR NON-PROGRAMMERS:
 *  - "Event": A notification from a device that something changed (like humidity went up)
 *  - "Subscribe": Telling Hubitat "let me know when this device does something"
 *  - "State": Information the app remembers between events (like current humidity)
 *  - "Child Device": A virtual device this app creates to track humidity statistics
 *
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
 **/

// ============================================================================
// IMPORTS - External code libraries this app needs to function
// ============================================================================

// ChildDeviceWrapper: Represents virtual/child devices created by this app
import com.hubitat.app.ChildDeviceWrapper

// DeviceWrapper: Represents any Hubitat device (sensor, switch, etc.)
import com.hubitat.app.DeviceWrapper

// UnknownDeviceTypeException: Error that occurs when trying to create a device type that doesn't exist
import com.hubitat.app.exception.UnknownDeviceTypeException

// Event: Represents something that happened with a device (humidity changed, switch turned on, etc.)
import com.hubitat.hub.domain.Event

// Field: Annotation that creates a static constant shared across all instances
import groovy.transform.Field

// CompileStatic: Annotation that enables compile-time type checking for safer code
import groovy.transform.CompileStatic

// ============================================================================
// STANDALONE HELPER FUNCTIONS
// ============================================================================

// Logging helpers
void logInfo(String message) {
  if (settings.logEnable != false) {
    if(device) log.info "${device.label ?: device.name }: ${message}"
    if(app) log.info "${app.label ?: app.name }: ${message}"
  }
}
void logDebug(String message) {
  if (settings.logEnable != false && settings.debugLogEnable != false) {
    if(device) log.debug "${device.label ?: device.name }: ${message}"
    if(app) log.debug "${app.label ?: app.name }: ${message}"
  }
}
void logWarn(String message) {
  if (settings.logEnable != false) {
    if(device) log.warn "${device.label ?: device.name }: ${message}"
    if(app) log.warn "${app.label ?: app.name }: ${message}"
  }
}
void logError(String message) {
  if (settings.logEnable != false) {
    if(device) log.error "${device.label ?: device.name }: ${message}"
    if(app) log.error "${app.label ?: app.name }: ${message}"
  }
}

// Exception logging helpers
void logException(String message) {
  if (settings.logEnable != false) {
    if(device) log.exception "${device.label ?: device.name }: ${message}"
    if(app) log.exception "${app.label ?: app.name }: ${message}"
  }
}
void logExceptionWithDetails(String message, Exception exception) {
  logException("${message}: ${exception.message}")
}

// State and settings helpers
Object getStateVar(String key) { return state[key] }
void setStateVar(String key, Object value) { state[key] = value }
void removeStateVar(String key) {
  state.remove(key)
}
Object getSetting(String key) { return settings[key] }
Long getCurrentTime() { return now() }

// Scheduling helper
void scheduleIn(Integer seconds, String methodName) { runIn(seconds, methodName) }
void unscheduleMethod(String methodName) { unschedule(methodName) }

// App label helper
String getAppLabel() { return app.label }

DeviceWrapper getAppChildDevice(String dni) { return getChildDevice(dni) }
DeviceWrapper createAppChildDevice(String namespace, String typeName, String dni, Map properties) {
  return addChildDevice(namespace, typeName, dni, properties)
}

// ============================================================================
// APP DEFINITION - Metadata that tells Hubitat about this app
// ============================================================================
definition(
  name: "Bathroom Fan Controller Child",
  namespace: "dwinks",
  author: "Daniel Winks",
  description: "Bathroom Fan Controller",
  category: "Convenience",
  parent: "dwinks:Bathroom Fan Controllers",
  iconUrl: "",
  iconX2Url: "",
  iconX3Url: ""
)

// ============================================================================
// USER PREFERENCES - Define the configuration page users see
// ============================================================================

preferences {
  page(name: "mainPage", title: "New Bathroom Fan Controller")
}

// =============================================================================
// APP CONFIGURATION PAGES
// =============================================================================



Map mainPage() {
  dynamicPage(name: "mainPage", title: "New Bathroom Fan Controller", install: true, uninstall: true, refreshInterval: 0) {

    // -------------------------------------------------------------------------
    // Device Selection
    // -------------------------------------------------------------------------
    section("<b>Device Instructions</b>", hideable: true, hidden: false) {
      paragraph "The humidity sensor(s) you select will control the fan switch you select."

      input "humiditySensors", "capability.relativeHumidityMeasurement", title: "Humidity Sensor(s)", multiple: true, required: true

      input "householdHumiditySensor", "capability.relativeHumidityMeasurement", title: "Optional Household Humidity Sensor for diagnostics", multiple: false, required: false

      input "fanSwitch", "capability.switch", title: "Fan Switch", required: true

    }

    // -------------------------------------------------------------------------
    // Maximum Runtime Configuration
    // -------------------------------------------------------------------------
    section("<b>Fan Run Limits:</b>", hideable: true, hidden: false) {
      paragraph "Maximum time fan may run under any circumstances."

      input "maxRuntime", "number", title: "Max run time (minutes, 0 to disable, max 720)", required: true, defaultValue: 60, range: '0..720'
      input "minRuntime", "number", title: "Minimum fan run time (minutes, 0 to disable, max 30)", required: false, defaultValue: 5, range: '0..30'
      input "cooldownPeriod", "number", title: "Re-trigger delay after fan turns off (minutes, 0 to disable, max 30)", required: false, defaultValue: 3, range: '0..30'
      input "rearmTimeout", "number", title: "Re-arm timeout (minutes, 0 to disable, max 720)", required: false, defaultValue: 60, range: '0..720'

      input "doorSensor", "capability.contactSensor", title: "Door Sensor (optional)", required: false, submitOnChange: true
      if (settings.doorSensor) {
        input "doorOpenTime", "number", title: "Max run time after door opening (minutes, 0 to disable, max 60)", required: true, defaultValue: 10, range: '0..60'
      }
    }

    // -------------------------------------------------------------------------
    // Absolute Ceiling
    // -------------------------------------------------------------------------
    section("<b>Safety Override:</b>", hideable: true, hidden: false) {
      paragraph 'If humidity reaches this emergency ceiling, the fan may start even without a valid rise-rate signal. Mode restrictions still prevent automatic starts.'

      input "absoluteCeiling", "number", title: "Absolute humidity ceiling (%, 0 to disable, max 95)", required: false, defaultValue: 95, range: '0..95'
    }

    // -------------------------------------------------------------------------
    // Fan Dimmer / Speed Control
    // -------------------------------------------------------------------------
    section("<b>Fan Speed Control:</b>", hideable: true, hidden: false) {
      paragraph 'Optional: Use a dimmer-capable fan switch to set low/high speed based on humidity delta.'

      input "fanDimmer", "capability.switchLevel", title: "Fan Dimmer (optional)", required: false, submitOnChange: true

      if (settings.fanDimmer) {
        input "lowSpeedLevel", "number", title: "Low speed level (%)", required: false, defaultValue: 50, range: '1..100'
        input "highSpeedLevel", "number", title: "High speed level (%)", required: false, defaultValue: 100, range: '1..100'
        input "highSpeedThreshold", "number", title: "Humidity delta above baseline to trigger high speed", required: false, defaultValue: 10, range: '1..50'
      }
    }

    // -------------------------------------------------------------------------
    // Notification Device
    // -------------------------------------------------------------------------
    section("<b>Notifications:</b>", hideable: true, hidden: false) {
      paragraph 'Optional: Send push notifications when the fan turns on/off.'

      input "notificationDevice", "capability.notification", title: "Notification Device (optional)", required: false
    }

    // -------------------------------------------------------------------------
    // Mode Policies
    // -------------------------------------------------------------------------
    section("<b>Mode Restriction:</b>", hideable: true, hidden: false) {
      paragraph 'Automatic fan starts are blocked in the modes selected below. Leave empty to allow automatic starts in every mode.'
      input "disallowedModes", "mode", title: "Modes that disallow automatic fan starts", required: false, multiple: true
    }

    section("<b>High-Certainty Modes:</b>", hideable: true, hidden: false) {
      paragraph 'Automatic starts require a stronger humidity rise and rise rate in the modes selected below. This is useful for preventing false starts overnight without disabling shower detection.'
      input "highCertaintyModes", "mode", title: "Modes requiring high-certainty starts", required: false, multiple: true
    }

    // -------------------------------------------------------------------------
    // General
    // -------------------------------------------------------------------------
    section("General") {
      label title: "Enter a name for this fan controller instance (e.g. Master Bathroom Fan)", required: true
    }

    // -------------------------------------------------------------------------
    // Logging Configuration
    // -------------------------------------------------------------------------
    section("Statistics", hideable: true, hidden: true) {
      paragraph 'Clears every calculated humidity statistic, including the learned baseline.'
      input "resetStatisticsButton", "button", title: "Reset humidity statistics"
    }

    section("Logging", hideable: true, hidden: false) {
      input "logEnable", "bool", title: "Enable Logging", required: false, defaultValue: true

      input "debugLogEnable", "bool", title: "Enable debug logging", required: false, defaultValue: false
    }
  }
}

// =============================================================================
// STATIC CONSTANTS AND HELPER FUNCTIONS
// =============================================================================

@Field static final String humidityStaticSensor = 'humidity-stats'
@Field static final String TRIGGERED_BY_APP = 'triggeredByApp'
@Field static final String FAN_ON_SINCE = 'fanOnSince'
@Field static final String FAN_OFF_SINCE = 'fanOffSince'
@Field static final String FAN_START_HUMIDITY = 'fanStartHumidity'
@Field static final String HOUSEHOLD_HUMIDITY = 'householdHumidity'
@Field static final String HOUSEHOLD_HUMIDITY_AT = 'householdHumidityAt'
@Field static final String LAST_HUMIDITY_AT = 'lastHumidityAt'
@Field static final String SENSOR_READINGS = 'sensorReadings'
@Field static final String RISE_CANDIDATE_COUNT = 'riseCandidateCount'
@Field static final String DECLINE_SAMPLE_COUNT = 'declineSampleCount'
@Field static final String REARM_REQUIRED = 'rearmRequired'
@Field static final String PEAK_HUMIDITY = 'peakHumidity'
@Field static final String FAN_START_BASELINE = 'fanStartBaseline'
@Field static final String HOUSEHOLD_WINDOW_START = 'householdWindowStart'
@Field static final String HOUSEHOLD_WINDOW_SUM = 'householdWindowSum'
@Field static final String HOUSEHOLD_WINDOW_COUNT = 'householdWindowCount'
@Field static final String CONTROL_BASELINE = 'controlBaseline'
@Field static final String CONTROL_BASELINE_AT = 'controlBaselineAt'

// Fixed control tuning. These values intentionally are not user preferences:
// the slow EMA provides the weather-resistant baseline, the rate gate filters
// gradual environmental drift, and the confirmation/hysteresis prevents
// short-lived spikes from causing fan chatter.
@Field static final BigDecimal STOP_DELTA = new BigDecimal('1.0')
@Field static final BigDecimal MIN_RISE_RATE = new BigDecimal('0.20')
@Field static final BigDecimal STRONG_RISE_RATE = new BigDecimal('0.60')
@Field static final BigDecimal MIN_RISE_ACCELERATION = new BigDecimal('0.05')
@Field static final BigDecimal MIN_FALL_RATE = new BigDecimal('0.05')
@Field static final BigDecimal HIGH_CERTAINTY_MULTIPLIER = new BigDecimal('1.5')
// Re-arm is measured as the fraction of the run's excursion (peak minus the
// pre-shower baseline captured at fan start) that humidity has recovered.
// Automatic starts re-arm once at least REARM_RELEASE_RECOVERY has recovered.
@Field static final BigDecimal REARM_RELEASE_RECOVERY = new BigDecimal('0.60')
// An automatic run that ends having recovered less than this fraction of its
// excursion did not actually dry the room, so it must not lock out the next
// automatic start (for example a shower that continues after an early stop).
@Field static final BigDecimal REARM_MIN_RECOVERY_AT_STOP = new BigDecimal('0.20')
@Field static final Integer RISE_CONFIRMATION_SAMPLES = 2
@Field static final Integer DECLINE_CONFIRMATION_SAMPLES = 2
// The household sensor flaps by a point or two every few seconds, so only the
// average of each window is used as the external reference.
@Field static final Long HOUSEHOLD_WINDOW_MILLISECONDS = 10L * 60L * 1000L
@Field static final Long HOUSEHOLD_FRESHNESS_MILLISECONDS = 6L * 60L * 60L * 1000L
@Field static final Long CONTROL_BASELINE_TAU_MILLISECONDS = 360L * 60L * 1000L
@Field static final double CONTROL_BASELINE_MAX_ALPHA = 0.25d
@Field static final Integer CONTROL_BASELINE_SCALE = 2
@Field static final Integer CONTROL_BASELINE_PARSE_SCALE = 4

String getHumidityStatSensor() {
  return "${app.id}-${humidityStaticSensor}"
}

// =============================================================================
// LIFECYCLE METHODS
// =============================================================================

void installed() {
  configure()
}

void updated() {
  configure()
}

void uninstalled() {
  unsubscribe()
  unschedule()

  try {
    deleteChildDevice(getHumidityStatSensor())
  } catch (Exception e) {
    logWarn("Unable to remove humidity statistics child device: ${e.message}")
  }
}

void configure() {
  unsubscribe()

  ChildDeviceWrapper child = getOrCreateChildDevices(getHumidityStatSensor())

  if (child == null) {
    logError('Humidity Statistics driver is not installed; automation is disabled')
    return
  }

  initializeApp()
}

void initializeApp() {
  humiditySensors.each { sensor ->
    subscribe(sensor, "humidity", humidityEvent)
  }

  subscribe(fanSwitch, "switch", switchEvent)

  if (doorSensor) {
    subscribe(doorSensor, "contact", contactEvent)
  }

  // Subscribe to household humidity sensor if configured (Bug #3 fix)
  if (householdHumiditySensor) {
    subscribe(householdHumiditySensor, "humidity", householdHumidityEvent)
  }

  // Subscribe to location mode changes (Feature 7)
  subscribe(location, "mode", modeChangeEvent)

  String fanState = fanSwitch.currentValue('switch') as String
  setBaselineFrozen(fanState == 'on')

  // Seed the app-owned control baseline from existing statistics and the most
  // recent household reading. This avoids waiting for a new bathroom event
  // after an app update before the external humidity reference is used.
  updateControlBaseline(getSlowRollingAverage(), getCurrentTime())
}

// =============================================================================
// CHILD DEVICE MANAGEMENT
// =============================================================================

@CompileStatic
ChildDeviceWrapper getOrCreateChildDevices(String childDNI) {
  DeviceWrapper device = getAppChildDevice(childDNI)

  if (device == null) {
    try {
      logInfo("Creating child device for tracking humidity statistics")

      device = createAppChildDevice(
        'dwinks',
        'Humidity Statistics',
        childDNI,
        [
          name: 'Humidity Statistics',
          label: "${getAppLabel()}: Humidity Statistics"
        ]
      )
    } catch (UnknownDeviceTypeException e) {
      logExceptionWithDetails('Humidity Statistics driver not found', e)
    }
  }

  return device as ChildDeviceWrapper
}

// =============================================================================
// STATISTICS DEVICE EVENTS
// =============================================================================

/**
 * Publishes an attribute on the humidity statistics child directly with the
 * app-level sendEvent(dni, ...). The child device only stores attributes; all
 * calculation happens in this app.
 */
void sendStatEvent(String name, Object value) {
  sendEvent(getHumidityStatSensor(), [name: name, value: value])
}

/** Freezes (fan running) or unfreezes the rolling-average baselines. */
void setBaselineFrozen(Boolean frozen) {
  String value = frozen ? 'true' : 'false'
  setStateVar(BASELINE_FROZEN_KEY, value)
  sendStatEvent('baselineFrozen', value)
}

/** Writes a state key only when its value changed, avoiding needless commits. */
void setStateVarIfChanged(String key, Object value) {
  Object stored = getStateVar(key)
  String newValue = value == null ? null : value.toString()
  if (stored == null ? newValue != null : stored.toString() != newValue) {
    setStateVar(key, newValue)
  }
}

// =============================================================================
// HELPER METHODS
// =============================================================================

/**
 * Averages the household sensor over fixed 10 minute windows. Each completed
 * window's average becomes the external humidity reference; individual
 * readings (which flap by a point or two every few seconds) never do. The
 * very first reading is used immediately so a reference exists at once.
 */
void householdHumidityEvent(Event event) {
  logDebug("Received household humidity event: ${event.value}")
  BigDecimal humidity = normalizeHumidityState(event.value)
  if (humidity == null || humidity <= BigDecimal.ZERO || humidity >= 100G) {
    logWarn("Ignoring invalid household humidity value: ${event.value}")
    return
  }

  Long currentTime = getCurrentTime()
  Long windowStart = normalizeLongState(getStateVar(HOUSEHOLD_WINDOW_START))
  BigDecimal windowSum = normalizeHumidityState(getStateVar(HOUSEHOLD_WINDOW_SUM)) ?: BigDecimal.ZERO
  Integer windowCount = (getStateVar(HOUSEHOLD_WINDOW_COUNT) ?: 0) as Integer

  if (windowStart == null || windowStart > currentTime) {
    windowStart = currentTime
    windowSum = BigDecimal.ZERO
    windowCount = 0
  }
  windowSum += humidity
  windowCount += 1

  Boolean firstReading = getStateVar(HOUSEHOLD_HUMIDITY) == null
  if (firstReading || isHouseholdWindowComplete(windowStart, currentTime)) {
    BigDecimal average = calculateWindowAverage(windowSum, windowCount)
    removeStateVar(HOUSEHOLD_WINDOW_START)
    removeStateVar(HOUSEHOLD_WINDOW_SUM)
    removeStateVar(HOUSEHOLD_WINDOW_COUNT)
    commitHouseholdHumidity(average, currentTime)
  } else {
    setStateVar(HOUSEHOLD_WINDOW_START, windowStart.toString())
    setStateVar(HOUSEHOLD_WINDOW_SUM, windowSum.toString())
    setStateVar(HOUSEHOLD_WINDOW_COUNT, windowCount)
  }
}

@CompileStatic
Boolean isHouseholdWindowComplete(Long windowStart, Long currentTime) {
  return windowStart != null && currentTime - windowStart >= HOUSEHOLD_WINDOW_MILLISECONDS
}

@CompileStatic
BigDecimal calculateWindowAverage(BigDecimal sum, Integer count) {
  if (sum == null || count == null || count <= 0) {
    return null
  }
  return sum.divide(new BigDecimal(count), 1, BigDecimal.ROUND_HALF_UP)
}

/**
 * Stores a windowed household average, publishes it (and the bathroom
 * differential) on the statistics device, and refreshes the control baseline.
 */
void commitHouseholdHumidity(BigDecimal average, Long currentTime) {
  if (average == null) {
    return
  }
  setStateVar(HOUSEHOLD_HUMIDITY, average.toString())
  setStateVar(HOUSEHOLD_HUMIDITY_AT, currentTime.toString())

  ChildDeviceWrapper child = getOrCreateChildDevices(getHumidityStatSensor())
  if (child != null) {
    sendStatEvent('householdHumidity', average)
    BigDecimal bathroom = normalizeHumidityState(getStateVar('currentHumidity'))
    if (bathroom != null) {
      sendStatEvent('bathroomDifferential', (bathroom - average).setScale(1, BigDecimal.ROUND_HALF_UP))
    }
    updateControlBaseline(getSlowRollingAverage(), currentTime)
  } else {
    updateControlBaseline(null, currentTime)
  }
}

/**
 * Logs hub mode changes for debugging.
 */
void modeChangeEvent(Event event) {
  logDebug("Hub mode changed to: ${event.value}")
}

/**
 * Normalizes a Hubitat single- or multi-select mode preference to a list.
 */
List<String> getConfiguredModes(Object configuredModes) {
  if (configuredModes == null) {
    return []
  }
  if (configuredModes instanceof Collection) {
    return configuredModes.collect { Object mode -> mode.toString() }
  }
  return [configuredModes.toString()]
}

/**
 * Returns true when automatic fan starts are allowed in the current mode.
 */
Boolean isModeAllowed() {
  String currentMode = location.mode as String
  List<String> disallowedModes = getConfiguredModes(settings.disallowedModes)
  return !disallowedModes.any { String mode -> mode.equalsIgnoreCase(currentMode) }
}

/**
 * Returns true when the current mode requires stronger evidence before an
 * automatic fan start.
 */
Boolean isHighCertaintyMode() {
  String currentMode = location.mode as String
  List<String> highCertaintyModes = getConfiguredModes(settings.highCertaintyModes)
  return highCertaintyModes.any { String mode -> mode.equalsIgnoreCase(currentMode) }
}

/**
 * Checks if the fan is in cooldown period after turning off (Feature 2).
 */
@CompileStatic
Boolean isInCooldown() {
  Integer cooldown = getSetting('cooldownPeriod') as Integer
  if (cooldown == null || cooldown <= 0) { return false }

  String fanOffSinceStr = getStateVar(FAN_OFF_SINCE) as String
  if (fanOffSinceStr == null) { return false }

  Long fanOffSince = fanOffSinceStr as Long
  Long elapsed = (getCurrentTime() as Long) - fanOffSince
  Long cooldownMs = cooldown * 60000L
  return elapsed < cooldownMs
}

/**
 * Sends a push notification if a notification device is configured (Feature 6).
 */
void sendNotification(String message) {
  DeviceWrapper notifDevice = getSetting('notificationDevice') as DeviceWrapper
  if (notifDevice != null) {
    notifDevice.deviceNotification(message)
  }
}

/**
 * Sets fan dimmer level based on humidity delta above baseline (Feature 5).
 */
void setFanSpeed(BigDecimal currentHumidity, BigDecimal baseline) {
  DeviceWrapper dimmer = getSetting('fanDimmer') as DeviceWrapper
  if (dimmer == null) { return }

  Integer lowSpeed = (getSetting('lowSpeedLevel') ?: 50) as Integer
  Integer highSpeed = (getSetting('highSpeedLevel') ?: 100) as Integer
  Integer threshold = (getSetting('highSpeedThreshold') ?: 10) as Integer

  BigDecimal delta = (currentHumidity - baseline).setScale(CONTROL_BASELINE_SCALE, BigDecimal.ROUND_HALF_UP)
  Integer level = delta >= threshold ? highSpeed : lowSpeed

  logDebug("Setting fan speed to ${level}% (delta: ${delta}, threshold: ${threshold})")
  dimmer.setLevel(level)
}

// =============================================================================
// HUMIDITY STATISTICS ENGINE
// =============================================================================
// All statistics are calculated here. The "Humidity Statistics" child device
// only stores the resulting attributes (published with sendEvent(dni, ...)).
// The working copy of every published value lives in atomicState under
// HUMIDITY_STATS, so calculations never read from the child.

@Field static final Object STATS_LOCK = new Object()
@Field static final String HUMIDITY_STATS = 'humidityStats'
@Field static final String BASELINE_FROZEN_KEY = 'baselineFrozen'
@Field static final Long RATE_WINDOW_MILLISECONDS = 300000L
@Field static final Long GAP_THRESHOLD_MILLISECONDS = 900000L
@Field static final Long REPORTING_GAP_WARNING_MILLISECONDS = 4500000L
@Field static final Integer MAX_RATE_HISTORY_ENTRIES = 32
@Field static final Long TAU_FAST_MILLISECONDS = 1800000L
@Field static final Long TAU_SLOW_MILLISECONDS = 7200000L
@Field static final Long TAU_RATE_MILLISECONDS = 300000L
@Field static final BigDecimal HUMIDITY_THRESHOLD = new BigDecimal('60')
@Field static final BigDecimal MILLISECONDS_PER_MINUTE = new BigDecimal('60000')
@Field static final Integer DIVISION_SCALE = 10

// Attributes the engine publishes; deleted on a statistics reset.
@Field static final List<String> STATISTIC_ATTRIBUTES = [
  'timeWeightedAverage', 'slowRollingAverage', 'fastRollingAverage',
  'totalElapsedTime', 'elapsedTimeSinceLastUpdate', 'totalTimeWeightedHumidity',
  'unixTimeFirst', 'unixTimePrevious', 'unixTimeCurrent',
  'humidityPrevious', 'humidityCurrent',
  'dailyTimeWeightedAverage', 'weeklyTimeWeightedAverage',
  'dailyTimeWeightedAverageStartTime', 'weeklyTimeWeightedAverageStartTime',
  'isIncreasing', 'rateOfChange', 'shortTermRateOfChange', 'measurementGap', 'measurementGapMinutes',
  'smoothedRateOfChange', 'humidityStdDev', 'emaVariance',
  'dailyMinHumidity', 'dailyMaxHumidity', 'rateOfChangeAcceleration', 'dailyMinutesAboveThreshold'
]

// Attributes copied from an existing child device the first time the engine
// runs, so installed hubs keep their learned baseline.
@Field static final List<String> STATISTIC_SEED_ATTRIBUTES = [
  'unixTimeCurrent', 'unixTimeFirst', 'humidityCurrent', 'totalTimeWeightedHumidity',
  'fastRollingAverage', 'slowRollingAverage', 'smoothedRateOfChange', 'emaVariance',
  'shortTermRateOfChange', 'rateOfChangeAcceleration', 'measurementGap',
  'dailyMinHumidity', 'dailyMaxHumidity', 'dailyMinutesAboveThreshold'
]

@CompileStatic
Long getDayStartMillis(Long timestamp) {
  Calendar calendar = Calendar.getInstance()
  calendar.setTimeInMillis(timestamp)
  calendar.set(Calendar.HOUR_OF_DAY, 0)
  calendar.set(Calendar.MINUTE, 0)
  calendar.set(Calendar.SECOND, 0)
  calendar.set(Calendar.MILLISECOND, 0)
  return calendar.getTimeInMillis()
}

@CompileStatic
Long getWeekStartMillis(Long timestamp) {
  Calendar calendar = Calendar.getInstance()
  calendar.setTimeInMillis(timestamp)
  calendar.set(Calendar.HOUR_OF_DAY, 0)
  calendar.set(Calendar.MINUTE, 0)
  calendar.set(Calendar.SECOND, 0)
  calendar.set(Calendar.MILLISECOND, 0)
  calendar.add(Calendar.DATE, -(calendar.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY))
  return calendar.getTimeInMillis()
}

/** Smoothing factor for a time-weighted exponential moving average. */
@CompileStatic
BigDecimal calculateTimeAlpha(Long elapsedMilliseconds, Long tauMilliseconds) {
  return BigDecimal.valueOf(1.0d - Math.exp(-elapsedMilliseconds.doubleValue() / tauMilliseconds.doubleValue()))
}

@CompileStatic
BigDecimal blendAverage(BigDecimal previous, BigDecimal current, BigDecimal alpha) {
  return previous.multiply(BigDecimal.ONE.subtract(alpha)).add(current.multiply(alpha))
}

/** Records a calculated attribute both in the working stats and the event list. */
@CompileStatic
void putStat(Map<String, Object> stats, Map<String, Object> events, String name, Object value) {
  events.put(name, value)
  stats.put(name, value instanceof BigDecimal ? ((BigDecimal) value).toString() : value)
}

/**
 * Returns the time-weighted derivative over the short control window.
 *
 * Each adjacent pair of readings contributes its slope multiplied by the
 * amount of that interval that overlaps the window. This makes the result
 * independent of sensor reporting frequency while still reacting quickly
 * when the sensor begins reporting frequently during a shower. A sleeping
 * interval (longer than the gap threshold) is excluded so it cannot dilute
 * the first local derivative once frequent readings resume.
 */
@CompileStatic
BigDecimal calculateShortTermRate(List<Map<String, Object>> history, Long currentTime) {
  if (history == null || history.size() < 2) {
    return null
  }

  Long windowStart = currentTime - RATE_WINDOW_MILLISECONDS
  BigDecimal weightedRate = BigDecimal.ZERO
  Long weightedMilliseconds = 0L

  for (Integer index = 1; index < history.size(); index += 1) {
    Map<String, Object> previous = history.get(index - 1)
    Map<String, Object> current = history.get(index)
    Long previousTime = normalizeLongState(previous.get('time'))
    Long readingTime = normalizeLongState(current.get('time'))
    BigDecimal previousHumidity = normalizeHumidityState(previous.get('humidity'))
    BigDecimal currentHumidity = normalizeHumidityState(current.get('humidity'))
    if (previousTime == null || readingTime == null || previousHumidity == null || currentHumidity == null) {
      continue
    }
    if (readingTime <= previousTime || readingTime - previousTime > GAP_THRESHOLD_MILLISECONDS) {
      continue
    }

    Long overlapStart = Math.max(previousTime, windowStart)
    Long overlapEnd = Math.min(readingTime, currentTime)
    if (overlapEnd <= overlapStart) {
      continue
    }

    BigDecimal elapsedMinutes = new BigDecimal(readingTime - previousTime).divide(MILLISECONDS_PER_MINUTE, DIVISION_SCALE, BigDecimal.ROUND_HALF_UP)
    BigDecimal intervalRate = (currentHumidity - previousHumidity).divide(elapsedMinutes, DIVISION_SCALE, BigDecimal.ROUND_HALF_UP)
    Long overlapMilliseconds = overlapEnd - overlapStart
    weightedRate = weightedRate.add(intervalRate.multiply(new BigDecimal(overlapMilliseconds)))
    weightedMilliseconds += overlapMilliseconds
  }

  if (weightedMilliseconds <= 0L) {
    return null
  }
  return weightedRate.divide(new BigDecimal(weightedMilliseconds), DIVISION_SCALE, BigDecimal.ROUND_HALF_UP)
}

/**
 * Maintains the daily and weekly time-weighted averages. Periods roll over
 * lazily on the first reading after midnight (or Sunday midnight), and only
 * the part of each interval inside the current period is counted.
 */
@CompileStatic
void updatePeriodicStatistics(
  Map<String, Object> stats,
  Map<String, Object> events,
  List<String> removals,
  Long previousTime,
  Long now,
  BigDecimal humidityPrevious
) {
  Long currentDayStart = getDayStartMillis(now)
  Long currentWeekStart = getWeekStartMillis(now)

  Long storedDayStart = normalizeLongState(stats.get('dailyPeriodStart'))
  if (storedDayStart == null || storedDayStart.longValue() != currentDayStart.longValue()) {
    stats.put('dailyPeriodStart', currentDayStart)
    stats.put('dailyTimeWeightedHumidity', '0')
    stats.put('dailyElapsedTime', 0L)
    for (String name : ['dailyMinHumidity', 'dailyMaxHumidity', 'dailyMinutesAboveThreshold']) {
      stats.remove(name)
      removals.add(name)
    }
    events.put('dailyTimeWeightedAverageStartTime', currentDayStart)
  }

  Long storedWeekStart = normalizeLongState(stats.get('weeklyPeriodStart'))
  if (storedWeekStart == null || storedWeekStart.longValue() != currentWeekStart.longValue()) {
    stats.put('weeklyPeriodStart', currentWeekStart)
    stats.put('weeklyTimeWeightedHumidity', '0')
    stats.put('weeklyElapsedTime', 0L)
    events.put('weeklyTimeWeightedAverageStartTime', currentWeekStart)
  }

  Long intervalStart = Math.min(previousTime, now)
  Long intervalEnd = Math.max(previousTime, now)
  if (intervalEnd > intervalStart) {
    Long dayOverlap = intervalEnd - Math.max(intervalStart, currentDayStart)
    if (dayOverlap > 0L) {
      BigDecimal dailyHumidity = normalizeHumidityState(stats.get('dailyTimeWeightedHumidity')) ?: BigDecimal.ZERO
      Long dailyElapsed = normalizeLongState(stats.get('dailyElapsedTime')) ?: 0L
      stats.put('dailyTimeWeightedHumidity', dailyHumidity.add(humidityPrevious.multiply(new BigDecimal(dayOverlap))).toString())
      stats.put('dailyElapsedTime', dailyElapsed + dayOverlap)
    }

    Long weekOverlap = intervalEnd - Math.max(intervalStart, currentWeekStart)
    if (weekOverlap > 0L) {
      BigDecimal weeklyHumidity = normalizeHumidityState(stats.get('weeklyTimeWeightedHumidity')) ?: BigDecimal.ZERO
      Long weeklyElapsed = normalizeLongState(stats.get('weeklyElapsedTime')) ?: 0L
      stats.put('weeklyTimeWeightedHumidity', weeklyHumidity.add(humidityPrevious.multiply(new BigDecimal(weekOverlap))).toString())
      stats.put('weeklyElapsedTime', weeklyElapsed + weekOverlap)
    }
  }

  BigDecimal dailyNumerator = normalizeHumidityState(stats.get('dailyTimeWeightedHumidity')) ?: BigDecimal.ZERO
  Long dailyDuration = normalizeLongState(stats.get('dailyElapsedTime')) ?: 0L
  BigDecimal dailyAverage = dailyDuration > 0L ?
    dailyNumerator.divide(new BigDecimal(dailyDuration), DIVISION_SCALE, BigDecimal.ROUND_HALF_UP) : humidityPrevious
  putStat(stats, events, 'dailyTimeWeightedAverage', dailyAverage.setScale(1, BigDecimal.ROUND_HALF_UP))

  BigDecimal weeklyNumerator = normalizeHumidityState(stats.get('weeklyTimeWeightedHumidity')) ?: BigDecimal.ZERO
  Long weeklyDuration = normalizeLongState(stats.get('weeklyElapsedTime')) ?: 0L
  BigDecimal weeklyAverage = weeklyDuration > 0L ?
    weeklyNumerator.divide(new BigDecimal(weeklyDuration), DIVISION_SCALE, BigDecimal.ROUND_HALF_UP) : humidityPrevious
  putStat(stats, events, 'weeklyTimeWeightedAverage', weeklyAverage.setScale(1, BigDecimal.ROUND_HALF_UP))
}

/**
 * Pure calculation of every humidity statistic for one reading.
 *
 * The stats map holds the last published value of each attribute (decimals as
 * strings) plus a few working values. Returns a map with:
 *   stats    - the updated working copy to persist
 *   events   - attribute name to value, to publish on the child device
 *   removals - attributes to delete from the child device
 *
 * @param previous The persisted stats from the previous reading
 * @param humidity The new aggregate bathroom humidity (0-100)
 * @param now The reading time in epoch milliseconds
 * @param baselineFrozen True while the fan runs, so spikes do not move baselines
 */
@CompileStatic
Map<String, Object> calculateHumidityStatistics(
  Map<String, Object> previous,
  BigDecimal humidity,
  Long now,
  Boolean baselineFrozen
) {
  Map<String, Object> stats = new LinkedHashMap<String, Object>(previous)
  Map<String, Object> events = new LinkedHashMap<String, Object>()
  List<String> removals = new ArrayList<String>()

  // --- Time tracking ---
  Long previousTime = normalizeLongState(previous.get('unixTimeCurrent'))
  if (previousTime == null) {
    previousTime = now
  }
  Long firstTime = normalizeLongState(previous.get('unixTimeFirst'))
  if (firstTime == null) {
    firstTime = now
  }
  Long totalElapsed = now - firstTime
  Long elapsed = now - previousTime
  Boolean gap = elapsed > GAP_THRESHOLD_MILLISECONDS
  BigDecimal elapsedMinutes = new BigDecimal(elapsed).divide(MILLISECONDS_PER_MINUTE, DIVISION_SCALE, BigDecimal.ROUND_HALF_UP)

  BigDecimal humidityPrevious = normalizeHumidityState(previous.get('humidityCurrent'))
  if (humidityPrevious == null) {
    humidityPrevious = humidity
  }

  putStat(stats, events, 'unixTimePrevious', previousTime)
  putStat(stats, events, 'unixTimeCurrent', now)
  putStat(stats, events, 'unixTimeFirst', firstTime)
  putStat(stats, events, 'totalElapsedTime', totalElapsed)
  putStat(stats, events, 'elapsedTimeSinceLastUpdate', elapsed)
  putStat(stats, events, 'measurementGap', gap ? 'true' : 'false')
  putStat(stats, events, 'measurementGapMinutes', elapsedMinutes.setScale(1, BigDecimal.ROUND_HALF_UP))
  putStat(stats, events, 'humidityPrevious', humidityPrevious)
  putStat(stats, events, 'humidityCurrent', humidity)

  // --- Time-weighted average (the elapsed interval had the previous humidity) ---
  BigDecimal intervalWeighted = elapsed != 0L ? new BigDecimal(elapsed).multiply(humidityPrevious) : BigDecimal.ZERO
  BigDecimal totalWeighted = normalizeHumidityState(previous.get('totalTimeWeightedHumidity'))
  totalWeighted = totalWeighted == null ? intervalWeighted : totalWeighted.add(intervalWeighted)
  putStat(stats, events, 'totalTimeWeightedHumidity', totalWeighted)
  BigDecimal timeWeightedAverage = totalElapsed != 0L ?
    totalWeighted.divide(new BigDecimal(totalElapsed), DIVISION_SCALE, BigDecimal.ROUND_HALF_UP) : humidity
  putStat(stats, events, 'timeWeightedAverage', timeWeightedAverage.setScale(1, BigDecimal.ROUND_HALF_UP))

  updatePeriodicStatistics(stats, events, removals, previousTime, now, humidityPrevious)

  // --- Exponential moving averages (frozen while the fan runs) ---
  BigDecimal preUpdateSlow = normalizeHumidityState(previous.get('slowRollingAverage'))
  if (!baselineFrozen && elapsed > 0L) {
    BigDecimal fast = normalizeHumidityState(previous.get('fastRollingAverage'))
    fast = fast == null ? humidity : blendAverage(fast, humidity, calculateTimeAlpha(elapsed, TAU_FAST_MILLISECONDS))
    putStat(stats, events, 'fastRollingAverage', fast.setScale(1, BigDecimal.ROUND_HALF_UP))

    // A long reporting gap is not evidence that humidity was at the new value
    // for the whole interval, so it cannot move the control baseline.
    BigDecimal slow = normalizeHumidityState(previous.get('slowRollingAverage'))
    if (slow == null) {
      slow = humidity
    } else if (!gap) {
      slow = blendAverage(slow, humidity, calculateTimeAlpha(elapsed, TAU_SLOW_MILLISECONDS))
    }
    putStat(stats, events, 'slowRollingAverage', slow.setScale(1, BigDecimal.ROUND_HALF_UP))
  } else if (previous.get('slowRollingAverage') == null) {
    putStat(stats, events, 'fastRollingAverage', humidity.setScale(1, BigDecimal.ROUND_HALF_UP))
    putStat(stats, events, 'slowRollingAverage', humidity.setScale(1, BigDecimal.ROUND_HALF_UP))
  }

  // --- Rate of change and trend ---
  if (elapsed > 0L) {
    BigDecimal currentRate = (humidity - humidityPrevious).divide(elapsedMinutes, DIVISION_SCALE, BigDecimal.ROUND_HALF_UP)
    putStat(stats, events, 'rateOfChange', currentRate.setScale(2, BigDecimal.ROUND_HALF_UP))
  }
  putStat(stats, events, 'isIncreasing', humidity > humidityPrevious ? 'true' : 'false')

  // --- Time-weighted local derivative over a short timestamped history ---
  List<Map<String, Object>> history = new ArrayList<Map<String, Object>>()
  Object storedHistory = previous.get('rocHistory')
  if (storedHistory instanceof List) {
    for (Object entry : (List) storedHistory) {
      if (entry instanceof Map) {
        history.add(new LinkedHashMap<String, Object>((Map) entry))
      }
    }
  }
  Map<String, Object> newEntry = new LinkedHashMap<String, Object>()
  newEntry.put('time', now)
  newEntry.put('humidity', humidity.toString())
  history.add(newEntry)
  while (history.size() > MAX_RATE_HISTORY_ENTRIES) {
    history.remove(0)
  }
  stats.put('rocHistory', history)

  BigDecimal shortTermRate = calculateShortTermRate(history, now)
  if (shortTermRate != null) {
    BigDecimal roundedShortTermRate = shortTermRate.setScale(2, BigDecimal.ROUND_HALF_UP)
    putStat(stats, events, 'shortTermRateOfChange', roundedShortTermRate)

    // Smoothed derivative and acceleration. The smoother restarts across a gap
    // so an overnight interval cannot suppress the first real shower slope.
    BigDecimal previousShortTermRate = normalizeHumidityState(previous.get('previousShortTermRate'))
    BigDecimal smoothedRate = normalizeHumidityState(previous.get('smoothedRateOfChange'))
    if (gap || smoothedRate == null) {
      smoothedRate = shortTermRate
    } else {
      smoothedRate = blendAverage(smoothedRate, shortTermRate, calculateTimeAlpha(elapsed, TAU_RATE_MILLISECONDS))
    }
    putStat(stats, events, 'smoothedRateOfChange', smoothedRate.setScale(2, BigDecimal.ROUND_HALF_UP))

    if (!gap && previousShortTermRate != null && elapsed > 0L) {
      BigDecimal acceleration = (shortTermRate - previousShortTermRate).divide(elapsedMinutes, DIVISION_SCALE, BigDecimal.ROUND_HALF_UP)
      putStat(stats, events, 'rateOfChangeAcceleration', acceleration.setScale(3, BigDecimal.ROUND_HALF_UP))
    }

    if (gap) {
      stats.remove('previousShortTermRate')
    } else {
      stats.put('previousShortTermRate', shortTermRate.toString())
    }
  }
  if (gap) {
    for (String name : ['shortTermRateOfChange', 'rateOfChangeAcceleration']) {
      stats.remove(name)
      events.remove(name)
      removals.add(name)
    }
    stats.remove('previousShortTermRate')
  }

  // --- Running standard deviation (EMA variance around the slow average) ---
  if (!baselineFrozen && elapsed > 0L && preUpdateSlow != null) {
    BigDecimal difference = humidity - preUpdateSlow
    BigDecimal squared = difference.multiply(difference)
    BigDecimal variance = normalizeHumidityState(previous.get('emaVariance'))
    variance = variance == null ? squared : blendAverage(variance, squared, calculateTimeAlpha(elapsed, TAU_SLOW_MILLISECONDS))
    putStat(stats, events, 'emaVariance', variance.setScale(2, BigDecimal.ROUND_HALF_UP))
    putStat(stats, events, 'humidityStdDev', BigDecimal.valueOf(Math.sqrt(variance.doubleValue())).setScale(2, BigDecimal.ROUND_HALF_UP))
  }

  // --- Daily minimum and maximum (cleared at the daily rollover above) ---
  BigDecimal dailyMin = normalizeHumidityState(stats.get('dailyMinHumidity'))
  BigDecimal dailyMax = normalizeHumidityState(stats.get('dailyMaxHumidity'))
  if (dailyMin == null || humidity < dailyMin) {
    putStat(stats, events, 'dailyMinHumidity', humidity)
  }
  if (dailyMax == null || humidity > dailyMax) {
    putStat(stats, events, 'dailyMaxHumidity', humidity)
  }

  // --- Minutes above the humidity threshold today (previous reading's value) ---
  if (HUMIDITY_THRESHOLD > BigDecimal.ZERO && elapsed > 0L && humidityPrevious >= HUMIDITY_THRESHOLD) {
    Long dailyMilliseconds = now - Math.max(previousTime, getDayStartMillis(now))
    if (dailyMilliseconds > 0L) {
      BigDecimal minutesAbove = normalizeHumidityState(stats.get('dailyMinutesAboveThreshold')) ?: BigDecimal.ZERO
      minutesAbove = minutesAbove.add(new BigDecimal(dailyMilliseconds).divide(MILLISECONDS_PER_MINUTE, DIVISION_SCALE, BigDecimal.ROUND_HALF_UP))
      putStat(stats, events, 'dailyMinutesAboveThreshold', minutesAbove.setScale(1, BigDecimal.ROUND_HALF_UP))
    }
  }

  Map<String, Object> result = new LinkedHashMap<String, Object>()
  result.put('stats', stats)
  result.put('events', events)
  result.put('removals', removals)
  return result
}

Map<String, Object> loadHumidityStats() {
  Object stored = atomicState.humidityStats
  return stored instanceof Map ? new LinkedHashMap<String, Object>((Map) stored) : new LinkedHashMap<String, Object>()
}

BigDecimal getSlowRollingAverage() {
  return normalizeHumidityState(loadHumidityStats().get('slowRollingAverage'))
}

/**
 * Calculates and persists the statistics for one bathroom reading, then
 * publishes the results on the child device. Returns the updated stats.
 */
Map<String, Object> recordHumidityReading(BigDecimal humidity, Long now) {
  Map<String, Object> result
  synchronized (STATS_LOCK) {
    Map<String, Object> previous = loadHumidityStats()
    if (previous.isEmpty()) {
      previous = seedHumidityStats()
    }
    Boolean frozen = getStateVar(BASELINE_FROZEN_KEY) == 'true'
    result = calculateHumidityStatistics(previous, humidity, now, frozen)
    atomicState.humidityStats = result.get('stats')
  }

  Map<String, Object> events = result.get('events') as Map<String, Object>
  List<String> removals = result.get('removals') as List<String>
  Object reportingGap = events.get('elapsedTimeSinceLastUpdate')
  if (reportingGap instanceof Long && (Long) reportingGap > REPORTING_GAP_WARNING_MILLISECONDS) {
    logWarn("Humidity reporting gap detected: ${((Long) reportingGap) / 60000} minutes")
  }

  ChildDeviceWrapper child = getAppChildDevice(getHumidityStatSensor()) as ChildDeviceWrapper
  if (child != null) {
    removals.each { String name -> child.deleteCurrentState(name) }
  }
  events.each { String name, Object value -> sendStatEvent(name, value) }
  return result.get('stats') as Map<String, Object>
}

/** Copies learned values from an existing child device (one-time upgrade path). */
Map<String, Object> seedHumidityStats() {
  Map<String, Object> seeded = new LinkedHashMap<String, Object>()
  ChildDeviceWrapper child = getAppChildDevice(getHumidityStatSensor()) as ChildDeviceWrapper
  if (child != null) {
    STATISTIC_SEED_ATTRIBUTES.each { String name ->
      Object value = child.currentValue(name)
      if (value != null) {
        seeded.put(name, value.toString())
      }
    }
  }
  return seeded
}

/** Clears all calculated statistics and the attributes published for them. */
void resetStatistics() {
  synchronized (STATS_LOCK) {
    atomicState.remove(HUMIDITY_STATS)
  }
  ChildDeviceWrapper child = getAppChildDevice(getHumidityStatSensor()) as ChildDeviceWrapper
  if (child != null) {
    STATISTIC_ATTRIBUTES.each { String name -> child.deleteCurrentState(name) }
  }
  logInfo('Humidity statistics reset')
}

void appButtonHandler(String buttonName) {
  if (buttonName == 'resetStatisticsButton') {
    resetStatistics()
  }
}

// =============================================================================
// HUMIDITY PROCESSING - THE CORE LOGIC
// =============================================================================

String getHumiditySensorKey(Event event) {
  Object sensorId = event.deviceId
  if (sensorId == null) {
    sensorId = event.deviceNetworkId
  }
  if (sensorId == null && event.device != null) {
    sensorId = event.device.deviceNetworkId ?: event.device.id
  }
  return sensorId == null ? 'default' : sensorId.toString()
}

/**
 * Aggregates the latest value from each selected bathroom sensor.
 *
 * The maximum is intentional: a sensor closest to the shower should be able
 * to start the fan immediately, even if another selected sensor is asleep.
 * The baseline is built from the same aggregate, so a persistent difference
 * between sensors is learned rather than treated as a new trigger each time.
 */
BigDecimal aggregateHumidity(Map readings) {
  List<BigDecimal> values = []
  readings.each { Object key, Object readingObject ->
    if (readingObject instanceof Map) {
      Object humidityObject = (readingObject as Map).humidity
      if (humidityObject != null) {
        try {
          values << new BigDecimal(humidityObject.toString())
        } catch (Exception ignored) {
          logDebug("Ignoring invalid stored humidity for sensor ${key}")
        }
      }
    }
  }
  return values ? values.max() : null
}

/**
 * Selects the candidate baseline for the current environment. Household
 * humidity is a floor rather than a replacement for the bathroom history:
 * bathrooms can normally run drier than the rest of the house, but a reading
 * below the household level must not look like a shower spike.
 */
@CompileStatic
BigDecimal selectControlBaselineCandidate(BigDecimal bathroomBaseline, BigDecimal householdHumidity) {
  if (bathroomBaseline == null) {
    return householdHumidity
  }
  if (householdHumidity == null) {
    return bathroomBaseline
  }
  return bathroomBaseline.max(householdHumidity)
}

/**
 * Moves a stored control baseline toward a new candidate without allowing a
 * single noisy household report or a long reporting gap to move it abruptly.
 */
@CompileStatic
BigDecimal calculateStableControlBaseline(
  BigDecimal previousBaseline,
  BigDecimal candidate,
  Long elapsedMilliseconds
) {
  BigDecimal normalizedCandidate = normalizeControlBaseline(candidate)
  BigDecimal normalizedPrevious = normalizeControlBaseline(previousBaseline)
  if (normalizedCandidate == null) {
    return normalizedPrevious
  }
  if (normalizedPrevious == null || elapsedMilliseconds == null || elapsedMilliseconds <= 0L) {
    return normalizedPrevious == null ? normalizedCandidate : normalizedPrevious
  }

  double alpha = 1.0d - Math.exp(-elapsedMilliseconds.doubleValue() / CONTROL_BASELINE_TAU_MILLISECONDS.doubleValue())
  if (alpha > CONTROL_BASELINE_MAX_ALPHA) {
    alpha = CONTROL_BASELINE_MAX_ALPHA
  }
  BigDecimal smoothing = BigDecimal.valueOf(alpha)
  BigDecimal result = normalizedPrevious + ((normalizedCandidate - normalizedPrevious) * smoothing)
  return result.setScale(CONTROL_BASELINE_SCALE, BigDecimal.ROUND_HALF_UP)
}

/**
 * Keeps the app-owned baseline bounded and makes recovery from older
 * installations safe. Earlier versions persisted the complete BigDecimal
 * result after every update, so the fractional scale could grow indefinitely.
 * Only a few fractional digits are needed to round the value to the control
 * scale; truncate the input before parsing so an already oversized state value
 * cannot force another expensive BigDecimal allocation.
 */
@CompileStatic
BigDecimal normalizeControlBaseline(Object value) {
  if (value == null) {
    return null
  }

  String raw = value.toString().trim()
  if (raw.length() == 0 || !raw.matches('[+-]?(?:[0-9]{1,3}(?:\\.[0-9]*)?|\\.[0-9]+)')) {
    return null
  }

  Integer decimalIndex = raw.indexOf('.')
  if (decimalIndex >= 0 && raw.length() - decimalIndex - 1 > CONTROL_BASELINE_PARSE_SCALE) {
    raw = raw.substring(0, decimalIndex + CONTROL_BASELINE_PARSE_SCALE + 1)
  }

  try {
    BigDecimal parsed = new BigDecimal(raw)
    if (parsed < BigDecimal.ZERO || parsed > 100G) {
      return null
    }
    return parsed.setScale(CONTROL_BASELINE_SCALE, BigDecimal.ROUND_HALF_UP)
  } catch (Exception ignored) {
    return null
  }
}

/**
 * Returns the latest household reading only while it is recent enough to be a
 * useful outside-the-bathroom reference.
 */
BigDecimal getFreshHouseholdHumidity(Long currentTime) {
  String humidityString = getStateVar(HOUSEHOLD_HUMIDITY) as String
  String timestampString = getStateVar(HOUSEHOLD_HUMIDITY_AT) as String
  if (humidityString == null || timestampString == null) {
    return null
  }

  Long timestamp
  try {
    timestamp = timestampString as Long
  } catch (Exception ignored) {
    return null
  }

  if (timestamp > currentTime || currentTime - timestamp > HOUSEHOLD_FRESHNESS_MILLISECONDS) {
    return null
  }

  try {
    return new BigDecimal(humidityString)
  } catch (Exception ignored) {
    return null
  }
}

/**
 * Updates and returns the app-owned, slowly adapting control baseline.
 */
BigDecimal updateControlBaseline(BigDecimal bathroomBaseline, Long currentTime) {
  BigDecimal householdHumidity = getFreshHouseholdHumidity(currentTime)
  BigDecimal candidate = selectControlBaselineCandidate(bathroomBaseline, householdHumidity)
  String previousBaselineString = getStateVar(CONTROL_BASELINE) as String
  BigDecimal previousBaseline
  previousBaseline = normalizeControlBaseline(previousBaselineString)
  if (previousBaseline != null && previousBaselineString != previousBaseline.toString()) {
    // Migrate an oversized value from older versions immediately, including
    // while the fan is running and baseline adaptation is intentionally frozen.
    setStateVar(CONTROL_BASELINE, previousBaseline.toString())
  }

  // Do not adapt the control baseline while the fan is running. The child
  // statistics are frozen too, and both protections keep a shower from
  // becoming the next run's definition of normal.
  DeviceWrapper fanSwitchDevice = getSetting('fanSwitch') as DeviceWrapper
  if (fanSwitchDevice?.currentValue('switch') == 'on') {
    return previousBaseline ?: candidate
  }

  String previousAtString = getStateVar(CONTROL_BASELINE_AT) as String
  Long previousAt = null
  try {
    previousAt = previousAtString as Long
  } catch (Exception ignored) {
    previousAt = null
  }

  Long elapsedMilliseconds = previousAt == null ? 0L : Math.max(0L, currentTime - previousAt)
  BigDecimal stableBaseline = calculateStableControlBaseline(previousBaseline, candidate, elapsedMilliseconds)
  if (stableBaseline != null) {
    setStateVar(CONTROL_BASELINE, stableBaseline.toString())
    setStateVar(CONTROL_BASELINE_AT, currentTime.toString())
    logDebug("Control baseline updated: bathroom=${bathroomBaseline}, household=${householdHumidity}, baseline=${stableBaseline.setScale(1, BigDecimal.ROUND_HALF_UP)}")
  }
  return stableBaseline
}

/**
 * A fresh household reading must not be higher than the bathroom before the
 * local slope can qualify as a shower rise. This specifically rejects the
 * common overnight case where the bathroom slowly rises but remains drier
 * than the rest of the house.
 */
@CompileStatic
Boolean isAboveHouseholdBaseline(BigDecimal currentHumidity, BigDecimal householdHumidity, BigDecimal requiredDelta) {
  return householdHumidity == null || currentHumidity >= householdHumidity + requiredDelta
}

void humidityEvent(Event event) {
  logDebug("Received humidity event: ${event.value}")

  BigDecimal value
  try {
    value = new BigDecimal(event.value as String)
  } catch (Exception e) {
    logWarn("Ignoring invalid humidity value: ${event.value}")
    return
  }

  if (value > 0 && value < 100) {
    Long currentTime = getCurrentTime()
    Map readings = (getStateVar(SENSOR_READINGS) as Map) ?: [:]
    readings[getHumiditySensorKey(event)] = [humidity: value.toString(), at: currentTime.toString()]
    setStateVar(SENSOR_READINGS, readings)

    BigDecimal aggregate = aggregateHumidity(readings)
    if (aggregate == null) {
      return
    }

    ChildDeviceWrapper child = getOrCreateChildDevices(getHumidityStatSensor())
    if (child == null) {
      logError('Humidity Statistics driver is unavailable; cannot evaluate humidity')
      setStateVar('currentHumidity', aggregate.toString())
      setStateVar('lastHumidity', aggregate.toString())
      setStateVar(LAST_HUMIDITY_AT, currentTime.toString())
      return
    }

    // Capture the stable baseline before recording this reading. The engine
    // protects it from a single long-gap reading and freezes it during a run.
    BigDecimal baseline = getSlowRollingAverage()
    Map<String, Object> stats = recordHumidityReading(aggregate, currentTime)

    if (baseline == null) {
      // The first reading establishes the baseline; it cannot also be a
      // reliable shower trigger.
      baseline = normalizeHumidityState(stats.get('slowRollingAverage'))
    }

    BigDecimal shortTermRate = normalizeHumidityState(stats.get('shortTermRateOfChange'))
    BigDecimal acceleration = normalizeHumidityState(stats.get('rateOfChangeAcceleration'))
    Boolean measurementGap = stats.get('measurementGap') == 'true'
    setStateVarIfChanged('currentHumidity', aggregate)
    setStateVar(LAST_HUMIDITY_AT, currentTime.toString())

    BigDecimal household = normalizeHumidityState(getStateVar(HOUSEHOLD_HUMIDITY))
    if (household != null) {
      sendStatEvent('bathroomDifferential', (aggregate - household).setScale(1, BigDecimal.ROUND_HALF_UP))
    }

    BigDecimal controlBaseline = updateControlBaseline(baseline, currentTime)
    if (controlBaseline != null) {
      evaluateFanDecision(aggregate, controlBaseline, shortTermRate, acceleration, measurementGap)
    } else {
      setStateVar('lastHumidity', aggregate.toString())
    }
  }
}

@CompileStatic
Long normalizeLongState(Object value) {
  if (value == null) {
    return null
  }
  try {
    return Long.valueOf(value.toString())
  } catch (Exception ignored) {
    try {
      return new BigDecimal(value.toString()).longValue()
    } catch (Exception alsoIgnored) {
      return null
    }
  }
}

@CompileStatic
BigDecimal normalizeHumidityState(Object value) {
  if (value == null) {
    return null
  }
  try {
    return new BigDecimal(value.toString())
  } catch (Exception ignored) {
    return null
  }
}

/**
 * Fraction (0 to 1) of the run's excursion that humidity has recovered:
 * 0 at the peak, 1 at or below the pre-shower baseline. Returns null when
 * any input is missing.
 */
@CompileStatic
BigDecimal calculateRecoveryFraction(BigDecimal peakHumidity, BigDecimal currentHumidity, BigDecimal preShowerBaseline) {
  if (peakHumidity == null || currentHumidity == null || preShowerBaseline == null) {
    return null
  }
  BigDecimal excursion = peakHumidity - preShowerBaseline
  if (excursion <= BigDecimal.ZERO) {
    return BigDecimal.ONE
  }
  BigDecimal fraction = (peakHumidity - currentHumidity).divide(excursion, 4, BigDecimal.ROUND_HALF_UP)
  if (fraction < BigDecimal.ZERO) {
    return BigDecimal.ZERO
  }
  return fraction > BigDecimal.ONE ? BigDecimal.ONE : fraction
}

/**
 * Returns true when an automatic run that just ended should lock out further
 * automatic starts. Missing data keeps the lockout (the conservative choice);
 * a run that stopped before humidity had meaningfully recovered does not.
 */
@CompileStatic
Boolean shouldRequireRearm(BigDecimal peakHumidity, BigDecimal endHumidity, BigDecimal preShowerBaseline) {
  BigDecimal recovered = calculateRecoveryFraction(peakHumidity, endHumidity, preShowerBaseline)
  return recovered == null || recovered >= REARM_MIN_RECOVERY_AT_STOP
}

/**
 * Returns true once enough of the run's excursion has recovered to re-arm
 * automatic starts. Missing data releases the lockout; the re-arm timeout is
 * the other backstop.
 */
@CompileStatic
Boolean isRearmRecovered(BigDecimal peakHumidity, BigDecimal currentHumidity, BigDecimal preShowerBaseline) {
  BigDecimal recovered = calculateRecoveryFraction(peakHumidity, currentHumidity, preShowerBaseline)
  return recovered == null || recovered >= REARM_RELEASE_RECOVERY
}

/**
 * Core fan decision logic.
 *
 * @param currentHumidity The current bathroom humidity reading
 * @param baseline The fixed slow rolling average baseline
 * @param shortTermRate The time-weighted local derivative in percentage points per minute
 * @param acceleration The local derivative acceleration, when available
 * @param measurementGap True when the previous reporting interval was stale
 */
void evaluateFanDecision(
  BigDecimal currentHumidity,
  BigDecimal baseline,
  BigDecimal shortTermRate,
  BigDecimal acceleration,
  Boolean measurementGap
) {
  String lastHumidityString = getStateVar('lastHumidity') as String
  BigDecimal lastHumidity = lastHumidityString == null ? currentHumidity : new BigDecimal(lastHumidityString)

  Boolean humidityDecreasing = currentHumidity < lastHumidity
  Integer declineSampleCount = (getStateVar(DECLINE_SAMPLE_COUNT) ?: 0) as Integer
  if (humidityDecreasing) {
    declineSampleCount += 1
  } else {
    declineSampleCount = 0
  }
  setStateVar(DECLINE_SAMPLE_COUNT, declineSampleCount)

  Boolean highCertainty = isHighCertaintyMode()
  BigDecimal certaintyMultiplier = highCertainty ? HIGH_CERTAINTY_MULTIPLIER : BigDecimal.ONE
  BigDecimal requiredRiseRate = MIN_RISE_RATE * certaintyMultiplier
  BigDecimal strongRiseRate = STRONG_RISE_RATE * certaintyMultiplier

  BigDecimal householdHumidity = getFreshHouseholdHumidity(getCurrentTime())
  Boolean householdQualified = isAboveHouseholdBaseline(currentHumidity, householdHumidity, BigDecimal.ZERO)

  Boolean ceilingReached = false
  Integer ceiling = getSetting('absoluteCeiling') as Integer
  if (ceiling != null && ceiling > 0) {
    ceilingReached = currentHumidity >= ceiling
  }

  // The slope is the primary shower signal. The baseline and household checks
  // only establish that the rising signal is occurring at an elevated level;
  // they do not require a fixed percentage jump before the fan can start.
  Boolean aboveControlBaseline = currentHumidity > baseline
  Boolean usableRate = shortTermRate != null && !measurementGap
  Boolean rateQualified = usableRate && shortTermRate >= requiredRiseRate
  Boolean strongRiseQualified = usableRate && shortTermRate >= strongRiseRate
  Boolean accelerationQualified = usableRate && acceleration != null && acceleration >= MIN_RISE_ACCELERATION
  // A rolling positive rate can lag the newest sample. Do not let a falling
  // reading count toward a start (or the strong-rise re-arm bypass).
  Boolean riseCandidate = aboveControlBaseline && householdQualified && rateQualified && !humidityDecreasing
  Integer riseCandidateCount = (getStateVar(RISE_CANDIDATE_COUNT) ?: 0) as Integer
  if (riseCandidate) {
    riseCandidateCount += 1
  } else {
    riseCandidateCount = 0
  }
  setStateVar(RISE_CANDIDATE_COUNT, riseCandidateCount)

  DeviceWrapper fanSwitchDevice = getSetting('fanSwitch') as DeviceWrapper
  String fanState = fanSwitchDevice.currentValue("switch") as String

  // A reporting gap invalidates the local slope, so there is deliberately no
  // post-gap magnitude shortcut. The next frequent samples must establish a
  // real rate of rise before an automatic start is allowed.
  if (aboveControlBaseline && householdHumidity != null && !householdQualified) {
    logDebug("Fan trigger withheld: bathroom humidity ${currentHumidity}% is below fresh household humidity ${householdHumidity}%")
  }

  // Start immediately on a strong local rise. Marginal local rises require two
  // consecutive qualifying readings, including after a reporting gap.
  Boolean shouldTurnOn = ceilingReached ||
    (riseCandidate && (strongRiseQualified ||
      (highCertainty && accelerationQualified) ||
      riseCandidateCount >= RISE_CONFIRMATION_SAMPLES))

  // Once a run ends, require a meaningful humidity drop before accepting
  // another automatic start. A 10-point allowance avoids keeping the fan
  // disarmed through a later shower when the room has not fully dried.
  Boolean rearmRequired = getStateVar(REARM_REQUIRED) == 'true'
  // A strong, qualified rise is a new shower, so it bypasses the lockout.
  Boolean strongRiseBypass = riseCandidate && strongRiseQualified
  if (fanState != 'on' && rearmRequired && !ceilingReached && strongRiseBypass) {
    removeStateVar(REARM_REQUIRED)
    rearmRequired = false
    logInfo("Strong humidity rise at ${shortTermRate}%/min bypasses the re-arm lockout; automatic fan starts are re-armed")
  }
  if (fanState != 'on' && rearmRequired && !ceilingReached) {
    String fanOffSinceString = getStateVar(FAN_OFF_SINCE) as String
    Long fanOffSince = null
    try {
      fanOffSince = fanOffSinceString as Long
    } catch (Exception ignored) {
      fanOffSince = null
    }
    Integer configuredRearmTimeout = getSetting('rearmTimeout') as Integer
    Integer rearmTimeoutMinutes = configuredRearmTimeout == null ? 60 : configuredRearmTimeout
    Long rearmTimeoutMilliseconds = rearmTimeoutMinutes > 0 ? rearmTimeoutMinutes * 60000L : 0L
    Boolean rearmTimedOut = rearmTimeoutMilliseconds > 0L && fanOffSince != null &&
      (getCurrentTime() - fanOffSince) >= rearmTimeoutMilliseconds
    BigDecimal rearmPeak = normalizeHumidityState(getStateVar(PEAK_HUMIDITY))
    BigDecimal rearmBaseline = normalizeHumidityState(getStateVar(FAN_START_BASELINE)) ?: baseline
    Boolean rearmRecovered = isRearmRecovered(rearmPeak, currentHumidity, rearmBaseline)
    if (rearmRecovered || rearmTimedOut) {
      removeStateVar(REARM_REQUIRED)
      rearmRequired = false
      String rearmReason = rearmTimedOut ? 're-arm timeout elapsed' : "humidity recovered at least ${REARM_RELEASE_RECOVERY * 100}% of the way to the pre-shower level"
      logDebug("${rearmReason}; automatic fan starts are re-armed")
    } else {
      if (shouldTurnOn) {
        logDebug("Fan trigger withheld: re-arm lockout active (humidity ${currentHumidity}%, baseline ${baseline}%, rate ${shortTermRate}%/min)")
      }
      shouldTurnOn = false
      setStateVar(RISE_CANDIDATE_COUNT, 0)
    }
  }

  if (shouldTurnOn && fanState != 'on') {
    if (!isModeAllowed()) {
      logDebug("Fan trigger skipped: automatic starts are disallowed in mode ${location.mode}")
      setStateVar(RISE_CANDIDATE_COUNT, 0)
      setStateVar('lastHumidity', currentHumidity.toString())
      return
    }

    // Feature 2: Cooldown check
    if (isInCooldown()) {
      logDebug("Fan trigger skipped: still in cooldown period")
      setStateVar(RISE_CANDIDATE_COUNT, 0)
      setStateVar('lastHumidity', currentHumidity.toString())
      return
    }

    // Turn on the fan
    BigDecimal triggerDelta = (currentHumidity - baseline).setScale(CONTROL_BASELINE_SCALE, BigDecimal.ROUND_HALF_UP)
    String triggerReason = ceilingReached ?
      "absolute ceiling ${ceiling}% reached" :
      "humidity rose ${triggerDelta}% above baseline at ${shortTermRate?.setScale(2, BigDecimal.ROUND_HALF_UP)}%/min"
    logInfo("${triggerReason}; turning on fan")
    setStateVar(TRIGGERED_BY_APP, 'true')  // Feature 3: track auto-trigger
    setStateVar(FAN_START_HUMIDITY, currentHumidity.toString())  // Feature 8: track start humidity
    setStateVar(PEAK_HUMIDITY, currentHumidity.toString())
    setStateVar(FAN_START_BASELINE, baseline.toString())
    setStateVar(RISE_CANDIDATE_COUNT, 0)
    fanSwitchDevice.on()

    // Feature 5: Set fan speed
    setFanSpeed(currentHumidity, baseline)

    // Feature 8: record fan start; Improvement B: freeze baseline
    sendStatEvent('lastFanStartHumidity', currentHumidity)
    sendStatEvent('currentSpikePeak', currentHumidity)
    setBaselineFrozen(true)

    // Feature 6: Notification
    String displayName = fanSwitchDevice.displayName as String
    sendNotification("${displayName}: Fan turned on (humidity ${currentHumidity}%, baseline ${baseline}%)")
  } else if (fanState == 'on') {
    // --- Fan is on, evaluate whether to turn it off ---

    // Feature 3: Don't auto-off a manually turned on fan
    if (getStateVar(TRIGGERED_BY_APP) != 'true') {
      logDebug("Fan was not triggered by app, skipping auto-off")
      setStateVar('lastHumidity', currentHumidity.toString())
      return
    }

    BigDecimal peakHumidity = (getStateVar(PEAK_HUMIDITY) ?: currentHumidity.toString()) as BigDecimal
    if (currentHumidity > peakHumidity) {
      peakHumidity = currentHumidity
      setStateVar(PEAK_HUMIDITY, peakHumidity.toString())
      sendStatEvent('currentSpikePeak', peakHumidity)
    }

    // Use hysteresis so the fan can turn off earlier than the start point
    // without immediately bouncing back on at the same humidity. A decline
    // needs two consecutive falling samples; there is no single-sample
    // shortcut, which a noisy whole-percent sensor can trigger by accident.
    Boolean humidityNormal = currentHumidity <= baseline + STOP_DELTA
    Boolean sustainedDecline = humidityDecreasing &&
      declineSampleCount >= DECLINE_CONFIRMATION_SAMPLES &&
      !measurementGap && shortTermRate != null && shortTermRate <= -MIN_FALL_RATE

    if (humidityNormal || sustainedDecline) {
      // Feature 1: Check minimum runtime
      Integer minRuntimeValue = getSetting('minRuntime') as Integer
      if (minRuntimeValue != null && minRuntimeValue > 0) {
        String fanOnSinceStr = getStateVar(FAN_ON_SINCE) as String
        if (fanOnSinceStr != null) {
          Long fanOnSince = fanOnSinceStr as Long
          Long elapsed = (getCurrentTime() as Long) - fanOnSince
          Long minMs = minRuntimeValue * 60000L
          if (elapsed < minMs) {
            logDebug("Fan has only run ${elapsed / 60000} min, min runtime is ${minRuntimeValue} min. Skipping off.")
            setStateVar('lastHumidity', currentHumidity.toString())
            return
          }
        }
      }

      String reason = humidityNormal ? "humidity returned to normal" : "humidity is declining steadily"
      logInfo("Turning off fan: ${reason} (humidity ${currentHumidity}%, baseline ${baseline}%)")
      fanSwitchDevice.off()

      // Feature 6: Notification
      String displayName = fanSwitchDevice.displayName as String
      sendNotification("${displayName}: Fan turned off (${reason}, humidity ${currentHumidity}%)")
    }
  }

  setStateVarIfChanged('lastHumidity', currentHumidity)
}

// =============================================================================
// FAN & DOOR EVENT HANDLING - SAFETY FEATURES
// =============================================================================

void switchEvent(Event event) {
  logDebug("Received switch event: ${event.value}")

  if (event.value == "off") {
    Boolean wasAutoTriggered = getStateVar(TRIGGERED_BY_APP) == 'true'

    // Feature 2: Record fan off time for cooldown tracking
    setStateVar(FAN_OFF_SINCE, getCurrentTime().toString())

    // Feature 8: Record fan stop with duration and current humidity
    String fanOnSinceStr = getStateVar(FAN_ON_SINCE) as String
    if (fanOnSinceStr != null) {
      Long fanOnSince = fanOnSinceStr as Long
      Long durationMs = (getCurrentTime() as Long) - fanOnSince
      BigDecimal durationMinutes = new BigDecimal(durationMs) / 60000

      BigDecimal endHumidity = normalizeHumidityState(getStateVar('currentHumidity'))
      if (endHumidity != null) {
        BigDecimal startHumidity = normalizeHumidityState(getStateVar(FAN_START_HUMIDITY))
        sendStatEvent('lastFanEndHumidity', endHumidity)
        sendStatEvent('lastFanRunDurationMinutes', durationMinutes)
        if (startHumidity != null) {
          sendStatEvent('lastFanHumidityDrop', startHumidity - endHumidity)
        }
      }
    }

    // Improvement B: Unfreeze baseline
    setBaselineFrozen(false)

    // Clean up state
    removeStateVar(FAN_ON_SINCE)
    removeStateVar(TRIGGERED_BY_APP)
    removeStateVar(FAN_START_HUMIDITY)
    if (wasAutoTriggered) {
      BigDecimal peakAtStop = normalizeHumidityState(getStateVar(PEAK_HUMIDITY))
      BigDecimal endAtStop = normalizeHumidityState(getStateVar('currentHumidity'))
      BigDecimal baselineAtStart = normalizeHumidityState(getStateVar(FAN_START_BASELINE))
      if (shouldRequireRearm(peakAtStop, endAtStop, baselineAtStart)) {
        setStateVar(REARM_REQUIRED, 'true')
      } else {
        removeStateVar(REARM_REQUIRED)
        logInfo("Automatic run ended before humidity recovered (peak ${peakAtStop}%, now ${endAtStop}%, pre-shower ${baselineAtStart}%); re-arm lockout not applied")
      }
    } else {
      removeStateVar(REARM_REQUIRED)
      removeStateVar(PEAK_HUMIDITY)
      removeStateVar(FAN_START_BASELINE)
    }
    setStateVar(RISE_CANDIDATE_COUNT, 0)
    setStateVar(DECLINE_SAMPLE_COUNT, 0)

    // Cancel pending auto-off timers so they don't fire later against a
    // subsequent manual re-on of the fan within the original timer window.
    unscheduleMethod("runtimeExceeded")
    unscheduleMethod("doorOpenedAutoOff")
  } else if (event.value == "on") {
    // Bug #6 fix: Only schedule maxRuntime if fanOnSince doesn't already exist
    // (prevents timer reset on redundant on commands)
    if (getStateVar(FAN_ON_SINCE) == null) {
      setStateVar(FAN_ON_SINCE, getCurrentTime().toString())

      Integer maxRuntimeValue = getSetting('maxRuntime') as Integer
      if (maxRuntimeValue > 0) {
        logDebug("Scheduling fan shutoff for ${maxRuntimeValue} minutes")
        scheduleIn(maxRuntimeValue * 60, "runtimeExceeded")
      }
    }

    // Feature 3: If triggeredByApp wasn't set, mark as manual override
    if (getStateVar(TRIGGERED_BY_APP) == null) {
      setStateVar(TRIGGERED_BY_APP, 'false')
    }
  }
}

@CompileStatic
void contactEvent(Event event) {
  logDebug("Received contact event: ${event.value}")

  if (event.value == "open") {
    Integer doorOpenTimeValue = getSetting('doorOpenTime') as Integer
    DeviceWrapper fanSwitchDevice = getSetting('fanSwitch') as DeviceWrapper
    String fanState = fanSwitchDevice.currentValue("switch") as String

    if (doorOpenTimeValue > 0 && fanState == "on") {
      logDebug("Scheduling fan shutoff for ${doorOpenTimeValue} minutes")

      scheduleIn(doorOpenTimeValue * 60, "doorOpenedAutoOff")
    }

    // If humidity has already normalized, turn off immediately rather than
    // waiting for the next humidity event or the door-open timer.
    if (fanState == "on") {
      evaluateOffFromCurrentState()
    }
  }
  else if (event.value == "closed") {
    unscheduleMethod("doorOpenedAutoOff")
  }
}

/**
 * Reads the latest humidity and baseline from state,
 * then invokes evaluateFanDecision. Used when an external trigger (e.g. the
 * door opening) should cause an immediate re-evaluation rather than waiting
 * for the next periodic humidity event.
 */
@CompileStatic
void evaluateOffFromCurrentState() {
  String currentHumStr = getStateVar('currentHumidity') as String
  if (currentHumStr == null) { return }
  BigDecimal currentHumidity = new BigDecimal(currentHumStr)

  Map<String, Object> stats = loadHumidityStats()
  BigDecimal baseline = updateControlBaseline(normalizeHumidityState(stats.get('slowRollingAverage')), getCurrentTime())
  if (baseline != null) {
    BigDecimal shortTermRate = normalizeHumidityState(stats.get('shortTermRateOfChange'))
    BigDecimal acceleration = normalizeHumidityState(stats.get('rateOfChangeAcceleration'))
    Boolean measurementGap = stats.get('measurementGap') == 'true'
    evaluateFanDecision(currentHumidity, baseline, shortTermRate, acceleration, measurementGap)
  }
}

void doorOpenedAutoOff() {
  DeviceWrapper fanSwitchDevice = getSetting('fanSwitch') as DeviceWrapper
  Integer doorOpenTimeValue = getSetting('doorOpenTime') as Integer
  String displayName = fanSwitchDevice.displayName as String

  logInfo("Auto-off: ${displayName} has been on with door open for ${doorOpenTimeValue} minutes")

  fanSwitchDevice.off()

  // Feature 6: Notification
  sendNotification("${displayName}: Fan auto-off after door open for ${doorOpenTimeValue} minutes")
}

void runtimeExceeded() {
  DeviceWrapper fanSwitchDevice = getSetting('fanSwitch') as DeviceWrapper
  Integer maxRuntimeValue = getSetting('maxRuntime') as Integer
  String displayName = fanSwitchDevice.displayName as String

  logInfo("Auto-off: ${displayName} has been on for ${maxRuntimeValue} minutes")

  fanSwitchDevice.off()

  // Feature 6: Notification
  sendNotification("${displayName}: Fan auto-off after max runtime of ${maxRuntimeValue} minutes")
}
