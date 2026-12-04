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
#include <BLEAdvertisedDevice.h>
#include <BLEDevice.h>
#include <BLEScan.h>
#include <HTTPClient.h>
#include <WiFi.h>
#include <ArduinoJson.h>
#include <mbedtls/aes.h>
#include <array>
#include <cctype>
#include <climits>
#include <cstring>
#include <vector>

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

#if __has_include("tracked_phones.h")
#include "tracked_phones.h"
#else
#define TRACKED_PHONES_JSON R"json([])json"
#endif

#ifndef OTA_PASSWORD
#define OTA_PASSWORD ""
#endif

namespace {

constexpr char FIRMWARE_VERSION[] = "0.2.0";
constexpr char OTA_HOSTNAME[] = "heltec-wifi-lora32-v2";
constexpr unsigned long PRESENCE_REPORT_INTERVAL_MS = 15000UL;
constexpr unsigned long PHONE_PRESENCE_TIMEOUT_MS = 120000UL;
constexpr unsigned long WIFI_RETRY_INTERVAL_MS = 10000UL;
constexpr unsigned long HEARTBEAT_RETRY_INTERVAL_MS = 15000UL;
constexpr unsigned long HTTP_TIMEOUT_MS = 5000UL;
constexpr size_t MAX_TRACKED_PHONES = 8;

unsigned long lastHeartbeatMs = 0;
unsigned long lastWifiAttemptMs = 0;
bool heartbeatAttempted = false;
bool heartbeatSent = false;
bool otaReady = false;
volatile bool scanCycleComplete = false;
BLEScan* bleScanner = nullptr;
portMUX_TYPE phoneStateMux = portMUX_INITIALIZER_UNLOCKED;

struct TrackedPhone {
  char id[33];
  char label[49];
  uint8_t irk[16];
  unsigned long lastSeenMs;
  int lastRssiDbm;
  bool seen;
};

struct PhoneSnapshot {
  char id[33];
  char label[49];
  unsigned long lastSeenMs;
  int lastRssiDbm;
  bool seen;
};

std::vector<TrackedPhone> trackedPhones;

bool decodeHexIrk(const char* hex, uint8_t output[16]) {
  if (hex == nullptr || strlen(hex) != 32) {
    return false;
  }
  for (size_t i = 0; i < 16; ++i) {
    char pair[3] = {hex[i * 2], hex[i * 2 + 1], '\0'};
    char* end = nullptr;
    const unsigned long value = strtoul(pair, &end, 16);
    if (end == pair || *end != '\0' || value > 255UL) {
      return false;
    }
    output[i] = static_cast<uint8_t>(value);
  }
  return true;
}

bool isValidPhoneId(const char* id) {
  if (id == nullptr || id[0] == '\0' || strlen(id) > 32) {
    return false;
  }
  for (const char* current = id; *current != '\0'; ++current) {
    if (!(isalnum(static_cast<unsigned char>(*current)) || *current == '-' || *current == '_')) {
      return false;
    }
  }
  return true;
}

void loadTrackedPhones() {
  JsonDocument config;
  const DeserializationError error = deserializeJson(config, TRACKED_PHONES_JSON);
  if (error || !config.is<JsonArray>()) {
    Serial.printf("Invalid tracked_phones.h JSON: %s\n", error ? error.c_str() : "root must be an array");
    return;
  }

  JsonArrayConst entries = config.as<JsonArrayConst>();
  for (JsonObjectConst entry : entries) {
    if (trackedPhones.size() >= MAX_TRACKED_PHONES) {
      Serial.printf("Ignoring tracked phones beyond configured limit (%u)\n",
                    static_cast<unsigned int>(MAX_TRACKED_PHONES));
      break;
    }

    const char* id = entry["id"] | "";
    const char* label = entry["label"] | id;
    const char* irkHex = entry["irk"] | "";
    TrackedPhone phone = {};
    if (!isValidPhoneId(id) || strlen(label) == 0 || strlen(label) > 48 ||
        !decodeHexIrk(irkHex, phone.irk)) {
      Serial.println("Skipping tracked phone with invalid id, label, or 128-bit IRK.");
      continue;
    }

    strlcpy(phone.id, id, sizeof(phone.id));
    strlcpy(phone.label, label, sizeof(phone.label));
    phone.lastSeenMs = 0;
    phone.lastRssiDbm = 0;
    phone.seen = false;
    trackedPhones.push_back(phone);
  }
  Serial.printf("Loaded %u BLE tracking entries; IRKs remain on-device.\n",
                static_cast<unsigned int>(trackedPhones.size()));
}

bool resolveResolvablePrivateAddress(const uint8_t address[6], const uint8_t irk[16]) {
  // ESP-IDF's BLE address byte array uses the same low-to-high layout as
  // NimBLE: hash occupies bytes 0..2 and prand bytes 3..5.
  if ((address[5] & 0xC0U) != 0x40U) {
    return false;
  }

  uint8_t plaintext[16] = {};
  uint8_t ciphertext[16] = {};
  plaintext[13] = address[5];
  plaintext[14] = address[4];
  plaintext[15] = address[3];

  mbedtls_aes_context aes;
  mbedtls_aes_init(&aes);
  const int keyResult = mbedtls_aes_setkey_enc(&aes, irk, 128);
  const int encryptResult = keyResult == 0
      ? mbedtls_aes_crypt_ecb(&aes, MBEDTLS_AES_ENCRYPT, plaintext, ciphertext)
      : keyResult;
  mbedtls_aes_free(&aes);
  if (encryptResult != 0) {
    return false;
  }

  const uint8_t difference = static_cast<uint8_t>(
      (ciphertext[15] ^ address[0]) |
      (ciphertext[14] ^ address[1]) |
      (ciphertext[13] ^ address[2]));
  return difference == 0;
}

bool verifyRpaResolver() {
  // Bluetooth Core ah sample: IRK ec0234..., prand 708194, hash 0dfbaa.
  const uint8_t testIrk[16] = {
    0xEC, 0x02, 0x34, 0xA3, 0x57, 0xC8, 0xAD, 0x05,
    0x34, 0x10, 0x10, 0xA6, 0x0A, 0x39, 0x7D, 0x9B
  };
  const uint8_t testAddress[6] = {0xAA, 0xFB, 0x0D, 0x94, 0x81, 0x70};
  uint8_t invalidAddress[6];
  memcpy(invalidAddress, testAddress, sizeof(testAddress));
  invalidAddress[0] ^= 0x01U;
  return resolveResolvablePrivateAddress(testAddress, testIrk) &&
         !resolveResolvablePrivateAddress(invalidAddress, testIrk);
}

class PhoneAdvertisementCallbacks : public BLEAdvertisedDeviceCallbacks {
  void onResult(BLEAdvertisedDevice advertisedDevice) override {
    BLEAddress observedAddress = advertisedDevice.getAddress();
    const uint8_t* address = (*observedAddress.getNative());
    if (address == nullptr || (address[5] & 0xC0U) != 0x40U) {
      return;
    }

    const unsigned long now = millis();
    const int rssi = advertisedDevice.getRSSI();
    for (TrackedPhone& phone : trackedPhones) {
      if (resolveResolvablePrivateAddress(address, phone.irk)) {
        portENTER_CRITICAL(&phoneStateMux);
        phone.lastSeenMs = now;
        phone.lastRssiDbm = rssi;
        phone.seen = true;
        portEXIT_CRITICAL(&phoneStateMux);
        return;
      }
    }
  }
};

void onScanComplete(BLEScanResults) {
  scanCycleComplete = true;
}

void initializeBleScanner() {
  if (!verifyRpaResolver()) {
    Serial.println("BLE RPA resolver self-test failed; phone scanning is disabled.");
    return;
  }
  loadTrackedPhones();
  if (trackedPhones.empty()) {
    Serial.println("BLE scanner idle: configure include/tracked_phones.h to track phones.");
    return;
  }

  BLEDevice::init("");
  bleScanner = BLEDevice::getScan();
  bleScanner->setAdvertisedDeviceCallbacks(new PhoneAdvertisementCallbacks(), true);
  bleScanner->setActiveScan(false);
  bleScanner->setInterval(120);
  bleScanner->setWindow(100);
  scanCycleComplete = !bleScanner->start(5, onScanComplete, false);
  if (scanCycleComplete) {
    Serial.println("Unable to start BLE scan.");
  }
}

void serviceBleScanner() {
  if (bleScanner == nullptr || !scanCycleComplete) {
    return;
  }
  bleScanner->clearResults();
  scanCycleComplete = !bleScanner->start(5, onScanComplete, false);
}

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

  JsonArray phones = payload["phones"].to<JsonArray>();
  const unsigned long now = millis();
  std::array<PhoneSnapshot, MAX_TRACKED_PHONES> snapshots = {};
  const size_t snapshotCount = trackedPhones.size();
  portENTER_CRITICAL(&phoneStateMux);
  for (size_t i = 0; i < snapshotCount; ++i) {
    const TrackedPhone& phone = trackedPhones[i];
    PhoneSnapshot& snapshot = snapshots[i];
    strlcpy(snapshot.id, phone.id, sizeof(snapshot.id));
    strlcpy(snapshot.label, phone.label, sizeof(snapshot.label));
    snapshot.lastSeenMs = phone.lastSeenMs;
    snapshot.lastRssiDbm = phone.lastRssiDbm;
    snapshot.seen = phone.seen;
  }
  portEXIT_CRITICAL(&phoneStateMux);

  for (size_t i = 0; i < snapshotCount; ++i) {
    const PhoneSnapshot& phone = snapshots[i];
    JsonObject phoneJson = phones.add<JsonObject>();
    phoneJson["id"] = phone.id;
    phoneJson["label"] = phone.label;
    const unsigned long ageMs = phone.seen ? now - phone.lastSeenMs : ULONG_MAX;
    const bool present = phone.seen && ageMs <= PHONE_PRESENCE_TIMEOUT_MS;
    phoneJson["present"] = present;
    if (phone.seen) {
      phoneJson["rssiDbm"] = phone.lastRssiDbm;
      phoneJson["lastSeenSecondsAgo"] = ageMs / 1000UL;
    } else {
      phoneJson["rssiDbm"] = nullptr;
      phoneJson["lastSeenSecondsAgo"] = nullptr;
    }
  }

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
  initializeBleScanner();
  connectToWifi();
}

void loop() {
  serviceBleScanner();
  connectToWifi();
  if (WiFi.status() == WL_CONNECTED) {
    configureOta();
    if (otaReady) {
      ArduinoOTA.handle();
    }
    const unsigned long now = millis();
    const unsigned long normalInterval = trackedPhones.empty()
        ? HEARTBEAT_INTERVAL_MS
        : min(HEARTBEAT_INTERVAL_MS, PRESENCE_REPORT_INTERVAL_MS);
    const unsigned long interval = heartbeatSent ? normalInterval : HEARTBEAT_RETRY_INTERVAL_MS;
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
