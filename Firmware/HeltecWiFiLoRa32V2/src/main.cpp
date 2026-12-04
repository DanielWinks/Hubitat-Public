/**
 * MIT License
 * Copyright 2026 Daniel Winks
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

#include <Arduino.h>
#include <ArduinoOTA.h>
#include <HTTPClient.h>
#include <WiFi.h>
#include <ArduinoJson.h>

#if __has_include("credentials.h")
#include "credentials.h"
#else
#define WIFI_SSID ""
#define WIFI_PASSWORD ""
#define OTA_PASSWORD ""
#define HUBITAT_HOST "192.168.1.4"
#define HUBITAT_PORT 39501
#define HEARTBEAT_INTERVAL_MS 60000UL
#endif

#ifndef OTA_PASSWORD
#define OTA_PASSWORD ""
#endif

namespace {

constexpr char FIRMWARE_VERSION[] = "0.1.0";
constexpr char OTA_HOSTNAME[] = "heltec-wifi-lora32-v2";
constexpr unsigned long WIFI_RETRY_INTERVAL_MS = 10000UL;
constexpr unsigned long HEARTBEAT_RETRY_INTERVAL_MS = 15000UL;
constexpr unsigned long HTTP_TIMEOUT_MS = 5000UL;

unsigned long lastHeartbeatMs = 0;
unsigned long lastWifiAttemptMs = 0;
bool heartbeatAttempted = false;
bool heartbeatSent = false;
bool otaReady = false;

void connectToWifi() {
  if (WiFi.status() == WL_CONNECTED || strlen(WIFI_SSID) == 0) {
    return;
  }

  const unsigned long now = millis();
  if (lastWifiAttemptMs != 0 && now - lastWifiAttemptMs < WIFI_RETRY_INTERVAL_MS) {
    return;
  }

  lastWifiAttemptMs = now;
  Serial.printf("Connecting to Wi-Fi SSID '%s'\n", WIFI_SSID);
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
}

bool postHeartbeat() {
  if (WiFi.status() != WL_CONNECTED) {
    return false;
  }

  JsonDocument payload;
  payload["device"] = "heltec-wifi-lora-32-v2";
  payload["firmwareVersion"] = FIRMWARE_VERSION;
  payload["uptimeSeconds"] = millis() / 1000UL;
  payload["wifiRssiDbm"] = WiFi.RSSI();
  payload["ipAddress"] = WiFi.localIP().toString();
  payload["macAddress"] = WiFi.macAddress();

  String body;
  serializeJson(payload, body);

  const String url = String("http://") + HUBITAT_HOST + ":" + String(HUBITAT_PORT);
  WiFiClient client;
  HTTPClient http;
  http.setTimeout(HTTP_TIMEOUT_MS);
  if (!http.begin(client, url)) {
    Serial.println("Unable to initialize HTTP connection to Hubitat");
    return false;
  }

  http.addHeader("Content-Type", "application/json");
  const int responseCode = http.POST(body);
  const bool success = responseCode >= 200 && responseCode < 300;
  Serial.printf("Heartbeat POST returned %d (%s)\n",
                responseCode, success ? "success" : "failed");
  if (responseCode > 0) {
    Serial.println(http.getString());
  }
  http.end();
  return success;
}

void configureOta() {
  if (otaReady || WiFi.status() != WL_CONNECTED) {
    return;
  }
  if (strlen(OTA_PASSWORD) == 0) {
    Serial.println("OTA disabled: configure OTA_PASSWORD in include/credentials.h.");
    return;
  }

  ArduinoOTA.setHostname(OTA_HOSTNAME);
  ArduinoOTA.setPassword(OTA_PASSWORD);
  ArduinoOTA.onStart([]() {
    Serial.println("OTA update started");
  });
  ArduinoOTA.onEnd([]() {
    Serial.println("\nOTA update complete; rebooting");
  });
  ArduinoOTA.onProgress([](unsigned int progress, unsigned int total) {
    const unsigned int percent = total == 0 ? 0 : (progress * 100U) / total;
    Serial.printf("OTA progress: %u%%\r", percent);
  });
  ArduinoOTA.onError([](ota_error_t error) {
    Serial.printf("OTA error: %u\n", static_cast<unsigned int>(error));
  });
  ArduinoOTA.begin();
  otaReady = true;
  Serial.printf("OTA ready at %s.local (%s)\n", OTA_HOSTNAME, WiFi.localIP().toString().c_str());
}

} // namespace

void setup() {
  Serial.begin(115200);
  delay(250);
  Serial.println();
  Serial.println("Heltec WiFi LoRa 32 V2 Hubitat bridge");
  Serial.printf("Firmware version: %s\n", FIRMWARE_VERSION);
  Serial.printf("Board MAC: %s\n", WiFi.macAddress().c_str());
  WiFi.setHostname(OTA_HOSTNAME);
  connectToWifi();
}

void loop() {
  connectToWifi();
  if (WiFi.status() == WL_CONNECTED) {
    configureOta();
    if (otaReady) {
      ArduinoOTA.handle();
    }
    const unsigned long now = millis();
    const unsigned long interval = heartbeatSent
        ? HEARTBEAT_INTERVAL_MS
        : HEARTBEAT_RETRY_INTERVAL_MS;
    if (!heartbeatAttempted || now - lastHeartbeatMs >= interval) {
      lastHeartbeatMs = now;
      heartbeatAttempted = true;
      heartbeatSent = postHeartbeat();
    }
  } else if (strlen(WIFI_SSID) == 0) {
    Serial.println("Wi-Fi credentials missing: copy include/credentials.h.example to credentials.h and configure it.");
    delay(5000);
  }

  delay(100);
}
