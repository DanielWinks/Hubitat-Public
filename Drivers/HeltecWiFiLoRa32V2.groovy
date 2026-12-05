/**
 * MIT License
 * Copyright 2026 Daniel Winks (danielwinks@gmail.com)
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.
 */

import groovy.transform.CompileStatic
import groovy.transform.Field

metadata {
  definition(
    name: 'Heltec WiFi LoRa 32 V2',
    namespace: 'dwinks',
    author: 'Daniel Winks',
    description: 'Receives Wi-Fi heartbeat JSON from a Heltec WiFi LoRa 32 V2 over Hubitat port 39501.'
  ) {
    capability 'Sensor'
    capability 'Initialize'

    attribute 'status', 'ENUM', ['online', 'offline']
    attribute 'uptime', 'NUMBER'
    attribute 'wifiRssi', 'NUMBER'
    attribute 'firmwareVersion', 'STRING'
    attribute 'deviceIp', 'STRING'
    attribute 'deviceMac', 'STRING'
    attribute 'lastSeen', 'STRING'
    attribute 'messageCount', 'NUMBER'
    attribute 'trackedPhoneCount', 'NUMBER'
  }

  preferences {
    section('Device identity') {
      input name: 'macAddress', type: 'string', title: 'Device MAC address (optional)', required: false,
            description: 'If provided, saving preferences sets the DNI to 12 uppercase hexadecimal digits.'
    }
    section('Logging') {
      input name: 'logLevel', type: 'enum', title: 'Log level', options: ['trace', 'debug', 'info', 'warn', 'error', 'off'],
            defaultValue: 'info', required: true
    }
  }
}

@Field static final List<String> LOG_LEVELS = ['trace', 'debug', 'info', 'warn', 'error', 'off']
@Field static final String OFFLINE_CHECK_METHOD = 'markOffline'

void installed() {
  initialize()
}

void updated() {
  initialize()
}

void initialize() {
  unschedule(OFFLINE_CHECK_METHOD)
  updateDniFromMac()
}

void parse(String message) {
  if (!message) {
    logWarn('Received an empty message')
    return
  }

  String body = message
  if (!message.trim().startsWith('{')) {
    try {
      Map lanMessage = parseLanMessage(message)
      body = lanMessage?.body?.toString()
    } catch (Exception exception) {
      logWarn("Unable to parse LAN message: ${exception.message}")
      return
    }
  }
  if (!body) {
    logWarn('LAN message did not contain a request body')
    return
  }

  Object parsed
  try {
    parsed = parseJson(body)
  } catch (Exception exception) {
    logWarn("Ignoring invalid JSON heartbeat: ${exception.message}")
    return
  }
  if (!(parsed instanceof Map)) {
    logWarn('Ignoring heartbeat because its JSON root is not an object')
    return
  }

  Map payload = (Map) parsed
  if (payload.device != 'heltec-wifi-lora-32-v2') {
    logWarn('Ignoring JSON payload with an unexpected device identifier')
    return
  }

  if (payload.uptimeSeconds instanceof Number) {
    sendEvent(name: 'uptime', value: ((Number) payload.uptimeSeconds).longValue())
  }
  if (payload.wifiRssiDbm instanceof Number) {
    sendEvent(name: 'wifiRssi', value: ((Number) payload.wifiRssiDbm).intValue(), unit: 'dBm')
  }
  emitStringAttribute(payload, 'firmwareVersion', 'firmwareVersion')
  emitStringAttribute(payload, 'ipAddress', 'deviceIp')
  emitStringAttribute(payload, 'macAddress', 'deviceMac')

  String now = new Date().format("yyyy-MM-dd'T'HH:mm:ssZ", location?.timeZone ?: TimeZone.getTimeZone('UTC'))
  Integer count = (device.currentValue('messageCount') ?: 0) as Integer
  sendEvent(name: 'messageCount', value: count + 1)
  sendEvent(name: 'lastSeen', value: now)
  sendEvent(name: 'status', value: 'online')
  if (payload.phones instanceof List) {
    processPhonePresence((List) payload.phones)
  }
  runIn(180, OFFLINE_CHECK_METHOD, [overwrite: true])
  logDebug("Received heartbeat with ${(payload.phones instanceof List) ? ((List) payload.phones).size() : 0} tracked phone entries")
}

void markOffline() {
  sendEvent(name: 'status', value: 'offline')
  getChildDevices().each { ChildDeviceWrapper child ->
    child.sendEvent(name: 'presence', value: 'not present')
  }
}

private void processPhonePresence(List phones) {
  Integer count = 0
  Set<String> reportedChildDnis = new HashSet<String>()
  phones.each { Object item ->
    if (!(item instanceof Map)) {
      return
    }
    Map phone = (Map) item
    String phoneId = normalizePhoneId(phone.id?.toString())
    if (!phoneId || !(phone.present instanceof Boolean)) {
      logWarn('Ignoring tracked phone entry with invalid id or presence')
      return
    }
    String phoneLabel = phone.label?.toString()
    if (!phoneLabel || phoneLabel.length() > 48) {
      phoneLabel = phoneId
    }
    ChildDeviceWrapper child = getOrCreatePhoneChild(phoneId, phoneLabel)
    reportedChildDnis.add(child.deviceNetworkId)
    String presenceValue = phone.present ? 'present' : 'not present'
    child.sendEvent(name: 'presence', value: presenceValue)
    child.sendEvent(name: 'phoneId', value: phoneId)

    if (phone.rssiDbm instanceof Number) {
      child.sendEvent(name: 'rssi', value: ((Number) phone.rssiDbm).intValue(), unit: 'dBm')
    }
    if (phone.lastSeenSecondsAgo instanceof Number) {
      long ageSeconds = Math.max(0L, ((Number) phone.lastSeenSecondsAgo).longValue())
      Date phoneLastSeen = new Date(now() - (ageSeconds * 1000L))
      child.sendEvent(name: 'lastSeen', value: phoneLastSeen.format(
        "yyyy-MM-dd'T'HH:mm:ssZ",
        location?.timeZone ?: TimeZone.getTimeZone('UTC')
      ))
    }
    count++
  }
  String childPrefix = "${device.deviceNetworkId}-ble-"
  getChildDevices().each { ChildDeviceWrapper child ->
    if (child.deviceNetworkId?.startsWith(childPrefix) && !reportedChildDnis.contains(child.deviceNetworkId)) {
      child.sendEvent(name: 'presence', value: 'not present')
    }
  }
  sendEvent(name: 'trackedPhoneCount', value: count)
}

private ChildDeviceWrapper getOrCreatePhoneChild(String phoneId, String phoneLabel) {
  String childDni = "${device.deviceNetworkId}-ble-${phoneId.toLowerCase()}"
  ChildDeviceWrapper child = getChildDevice(childDni)
  if (child == null) {
    child = addChildDevice(
      'dwinks',
      'Heltec BLE Phone Presence',
      childDni,
      [name: phoneLabel, label: phoneLabel]
    )
  }
  return child
}

private void emitStringAttribute(Map payload, String key, String attributeName) {
  if (payload[key] != null) {
    sendEvent(name: attributeName, value: payload[key].toString())
  }
}

private void updateDniFromMac() {
  String normalizedMac = normalizeMac(settings.macAddress?.toString())
  if (normalizedMac && normalizedMac != device.deviceNetworkId) {
    device.setDeviceNetworkId(normalizedMac)
    logInfo("Device Network ID set to ${normalizedMac}")
  }
}

@CompileStatic
private static String normalizeMac(String macAddress) {
  if (!macAddress) {
    return null
  }
  String normalized = macAddress.replaceAll('[^0-9A-Fa-f]', '').toUpperCase()
  return normalized.length() == 12 ? normalized : null
}

@CompileStatic
private static String normalizePhoneId(String phoneId) {
  if (!phoneId || phoneId.length() > 32 || !(phoneId ==~ /[A-Za-z0-9_-]+/)) {
    return null
  }
  return phoneId
}

private String configuredLogLevel() {
  String value = settings.logLevel?.toString()?.toLowerCase()
  return LOG_LEVELS.contains(value) ? value : 'info'
}

private boolean shouldLog(String level) {
  List<String> levels = ['trace', 'debug', 'info', 'warn', 'error']
  String configured = configuredLogLevel()
  return configured != 'off' && levels.indexOf(level) >= levels.indexOf(configured)
}

private void logTrace(String message) { if (shouldLog('trace')) { log.trace("${device.displayName}: ${message}") } }
private void logDebug(String message) { if (shouldLog('debug')) { log.debug("${device.displayName}: ${message}") } }
private void logInfo(String message) { if (shouldLog('info')) { log.info("${device.displayName}: ${message}") } }
private void logWarn(String message) { if (shouldLog('warn')) { log.warn("${device.displayName}: ${message}") } }
private void logError(String message) { if (shouldLog('error')) { log.error("${device.displayName}: ${message}") } }
