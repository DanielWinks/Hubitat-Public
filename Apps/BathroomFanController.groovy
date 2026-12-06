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
 **/

definition (
  name: "Bathroom Fan Controller",
  namespace: "dwinks",
  author: "Daniel Winks",
  description: "Bathroom Fan Controller",
  category: "Convenience",
  iconUrl: "",
  iconX2Url: "",
  iconX3Url: ""
)

@SuppressWarnings('unused')
private void logInfo(String message) {
  if (settings.logEnable != false) {
    if(device) log.info "${device.label ?: device.name }: ${message}"
    if(app) log.info "${app.label ?: app.name }: ${message}"
  }
}
@SuppressWarnings('unused')
private void logDebug(String message) {
  if (settings.logEnable != false && settings.debugLogEnable != false) {
    if(device) log.debug "${device.label ?: device.name }: ${message}"
    if(app) log.debug "${app.label ?: app.name }: ${message}"
  }
}
void logException(String message) {
  if (settings.logEnable != false) {
    if(device) log.exception "${device.label ?: device.name }: ${message}"
    if(app) log.exception "${app.label ?: app.name }: ${message}"
  }
}
void logExceptionWithDetails(String message, Exception exception) {
  logException("${message}: ${exception.message}")
}
Object getStateVar(String key) { return state[key] }
void setStateVar(String key, Object value) { state[key] = value }
void removeStateVar(String key) {
  if (app) app.getState().remove(key)
  if (device) device.getState().remove(key)
}
Object getSetting(String key) { return settings[key] }
Long getCurrentTime() { return now() }
void scheduleIn(Integer seconds, String methodName) { runIn(seconds, methodName) }
void unscheduleMethod(String methodName) { unschedule(methodName) }
String getAppLabel() { return app.label }
com.hubitat.app.DeviceWrapper getAppChildDevice(String dni) { return app.getChildDevice(dni) }
com.hubitat.app.DeviceWrapper createAppChildDevice(String namespace, String typeName, String dni, Map properties) {
  return addChildDevice(namespace, typeName, dni, properties)
}

preferences { page(name: "mainPage", title: "Bathroom Fan Controller") }

Map mainPage() {
  dynamicPage(name: "mainPage", title: "", install: true, uninstall: true, refreshInterval: 0) {
    section("<b>Device Instructions</b>", hideable: true, hidden: false) {
      paragraph "The humidity sensor(s) you select will control the fan switch you select."
      input "humiditySensors", "capability.relativeHumidityMeasurement", title: "Humidity Sensor(s)", multiple: true, required: true
      input "householdHumiditySensor", "capability.relativeHumidityMeasurement", title: "Optional Household Humidity Sensor, i.e. central thermostat humidity sensor", multiple: false, required: false
      input "fanSwitch", "capability.switch", title: "Fan Switch", required: true
      paragraph "The door sensor you select will turn off the fan when the door has been open for a specified time, 10 minutes by default. Optional."
      input "doorSensor", "capability.contactSensor", title: "Door Sensor", required: false
    }
    section("<b>Change Limit:</b>", hideable: true, hidden: false) {
      paragraph "Maximum change a newly received value can be from historical average without turning on fan."
      input "changeLimit", "number", title: "Change Limit", required: true, defaultValue: 2
    }
    section("<b>Max Run Time:</b>", hideable: true, hidden: false) {
      paragraph "Maximum time fan may run under any circumstances."
      input "maxRuntime", "number", title: "Max run time (minutes, 0 to disable, max 720)", required: true, defaultValue: 60, range: '0..720'
    }
    section("<b>Door Open Time:</b>", hideable: true, hidden: false) {
      paragraph 'Maximum time fan may run after opening door.'
      input "doorOpenTime", "number", title: "Max run time after door opening (minutes, 0 to disable, max 60)", required: true, defaultValue: 10, range: '0..60'
    }
    section("<b>Humidity Statistic To Track:</b>", hideable: true, hidden: false) {
      paragraph 'Humidity statistic type to track for historical value comparison.'
      input 'highHumMode', 'enum', title: 'Humidity Statistic To Track', required: true, offerAll: false, defaultValue: 'Slow Rolling Average', options: [slowRollingAverage:'Slow Rolling Average', fastRollingAverage:'Fast Rolling Average', timeWeightedAverage:'Time Weighted Average']
    }
    section("Logging", hideable: true, hidden: false) {
      input "logEnable", "bool", title: "Enable Logging", required: false, defaultValue: true
      input "debugLogEnable", "bool", title: "Enable debug logging", required: false, defaultValue: false
    }
    section('Application Name:', hideable: true, hidden: false) {
      label title: "Enter a name for this app instance", required: false, defaultValue: 'Bathroom Fan Controller'
    }
  }
}
@groovy.transform.Field static final String humidityStaticSensor = 'humidity-stats'

String getHumidityStatSensor() {
  return "${app.id}-${humidityStaticSensor}"
}

void configure() {
  unsubscribe()
  com.hubitat.app.ChildDeviceWrapper child = getOrCreateChildDevices(getHumidityStatSensor())
  initializeApp(child)
}

void initializeApp(com.hubitat.app.ChildDeviceWrapper child) {
  humiditySensors.each { sensor ->
    subscribe(sensor, "humidity", humidityEvent)
  }
  subscribe(fanSwitch, "switch", switchEvent)
  subscribe(doorSensor, "contact", contactEvent)
  subscribe(child, highHumMode, childHumidityEvent)
}

@groovy.transform.CompileStatic
com.hubitat.app.ChildDeviceWrapper getOrCreateChildDevices(String childDNI) {
  com.hubitat.app.DeviceWrapper device = getAppChildDevice(childDNI)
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
    } catch (com.hubitat.app.exception.UnknownDeviceTypeException e) {
      logExceptionWithDetails('Humidity Statistics driver not found', e)
    }
  }
  return device as com.hubitat.app.ChildDeviceWrapper
}

void humidityEvent(com.hubitat.hub.domain.Event event) {
  logDebug("Received humidity event: ${event.value}")
  com.hubitat.app.ChildDeviceWrapper child = getOrCreateChildDevices(getHumidityStatSensor())
  BigDecimal value = new BigDecimal(event.value)
  if (value > 0 && value < 100) {
    setStateVar('currentHumidity', value.toString())
    child.logHumidityEvent(value)
  }
}

void childHumidityEvent(com.hubitat.hub.domain.Event event) {
  BigDecimal trackedHumValue = new BigDecimal(event.value)
  BigDecimal currentHumidity = new BigDecimal(getStateVar('currentHumidity') as String).setScale(1, BigDecimal.ROUND_HALF_UP)
  BigDecimal lastHumidity = new BigDecimal((getStateVar('lastHumidity') ?: '0') as String).setScale(1, BigDecimal.ROUND_HALF_UP)
  logDebug("Tracked Humidity Value: ${trackedHumValue}")
  logDebug("Current Humidity Value: ${currentHumidity}")
  String isIncreasing = currentHumidity > lastHumidity ? 'true' : 'false'
  String decreasingSuccessively = getStateVar('isIncreasing') == 'false' && isIncreasing == 'false' ? 'true' : 'false'
  setStateVar('isIncreasing', isIncreasing)
  logDebug("Is Increasing: ${isIncreasing}")
  BigDecimal changeLimitValue = getSetting('changeLimit') as BigDecimal
  com.hubitat.app.DeviceWrapper fanSwitchDevice = getSetting('fanSwitch') as com.hubitat.app.DeviceWrapper

  if ((currentHumidity - changeLimitValue) > trackedHumValue && isIncreasing == 'true') {
    fanSwitchDevice.on()
    logDebug("Last Humidity Reading(${lastHumidity}) was great enough to trigger a fan event.")
    logDebug("Current Humidity(${currentHumidity}) was outside change limit(${changeLimitValue}) of Last Humidity Reading(${lastHumidity})")
  } else {
    if (decreasingSuccessively == 'true') {
      logDebug("Current Humidity(${currentHumidity}) has been decreasing successively. Turning off fan.")
      fanSwitchDevice.off()
    }
    logDebug("Last Humidity Reading(${lastHumidity}) was not great enough to trigger a fan event.")
    logDebug("Current Humidity(${currentHumidity}) was within change limit(${changeLimitValue}) of Last Humidity Reading(${lastHumidity})")
  }
  setStateVar('lastHumidity', currentHumidity.toString())
}

@groovy.transform.CompileStatic
void switchEvent(com.hubitat.hub.domain.Event event) {
  logDebug("Received switch event: ${event.value}")
  if (event.value == "off") {
    removeStateVar('fanOnSince')
  } else if (event.value == "on") {
    setStateVar('fanOnSince', getCurrentTime())
    Integer maxRuntimeValue = getSetting('maxRuntime') as Integer
    if (maxRuntimeValue > 0) {
      logDebug("Scheduling fan shutoff for ${maxRuntimeValue} minutes")
      scheduleIn(maxRuntimeValue * 60, "runtimeExceeded")
    }
  }
}

@groovy.transform.CompileStatic
void contactEvent(com.hubitat.hub.domain.Event event) {
  logDebug("Received contact event: ${event.value}")
  if (event.value == "open") {
    Integer doorOpenTimeValue = getSetting('doorOpenTime') as Integer
    com.hubitat.app.DeviceWrapper fanSwitchDevice = getSetting('fanSwitch') as com.hubitat.app.DeviceWrapper
    String fanState = fanSwitchDevice.currentValue("switch") as String

    if (doorOpenTimeValue > 0 && fanState == "on") {
      logDebug("Scheduling fan shutoff for ${doorOpenTimeValue} minutes")
      scheduleIn(doorOpenTimeValue * 60, "doorOpenedAutoOff")
    }
  }
  else if (event.value == "closed") {
    unscheduleMethod("doorOpenedAutoOff")
  }
}

void doorOpenedAutoOff() {
  com.hubitat.app.DeviceWrapper fanSwitchDevice = getSetting('fanSwitch') as com.hubitat.app.DeviceWrapper
  Integer doorOpenTimeValue = getSetting('doorOpenTime') as Integer
  String displayName = fanSwitchDevice.displayName as String

  logInfo("Auto-off: ${displayName} has been on with door open for ${doorOpenTimeValue} minutes")
  fanSwitchDevice.off()
}

void runtimeExceeded() {
  com.hubitat.app.DeviceWrapper fanSwitchDevice = getSetting('fanSwitch') as com.hubitat.app.DeviceWrapper
  Integer maxRuntimeValue = getSetting('maxRuntime') as Integer
  String displayName = fanSwitchDevice.displayName as String

  logInfo("Auto-off: ${displayName} has been on for ${maxRuntimeValue} minutes")
  fanSwitchDevice.off()
}
