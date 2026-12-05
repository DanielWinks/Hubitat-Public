# Heltec WiFi LoRa 32 (V2) Hubitat firmware

Initial PlatformIO firmware for the Heltec WiFi LoRa 32 V2. It uses Wi-Fi to
POST a JSON heartbeat to Hubitat's LAN listener on port `39501`. The SX1276
radio is not initialized or used.

## Configure and flash

1. Install PlatformIO and open this directory as the project.
2. Copy `include/credentials.h.example` to `include/credentials.h`.
3. Set the Wi-Fi SSID/password, a unique OTA password, and Hubitat IP address
   in `credentials.h`. OTA is disabled if `OTA_PASSWORD` is empty.
4. (Optional) Copy `include/tracked_phones.h.example` to
   `include/tracked_phones.h` and add the phones' aliases and 128-bit IRKs.
5. Build and upload with the `heltec_wifi_lora_32_V2` environment.
6. Open the serial monitor at 115200 baud. The board prints its MAC address.

`credentials.h` and `tracked_phones.h` are intentionally ignored by Git. IRKs
are compiled into the firmware image; they are not sent to Hubitat, but anyone
with access to the firmware binary or device can potentially recover them.

## BLE phone tracking

Configure phones in the ignored `include/tracked_phones.h` as a JSON array:

```cpp
#define TRACKED_PHONES_JSON R"json([{"id":"alex-iphone","label":"Alex iPhone","irk":"0123456789ABCDEF0123456789ABCDEF"}])json"
```

Each IRK is 32 hex characters. A Base64-decoded macOS Keychain "Remote IRK"
can be used as-is: the Keychain stores the key least-significant byte first,
and the resolver tries both that order and the Bluetooth specification order.
The firmware passively scans and resolves
resolvable private addresses locally using the IRK. It reports only the
configured `id`/`label`, presence, last-seen age, and RSSI. A phone is
considered present for 120 seconds after its last matching advertisement;
presence reports are sent every 15 seconds while tracking is configured.

At startup the firmware prints whether `tracked_phones.h` was included, which
aliases loaded, and the resolver self-test result (Bluetooth Core `ah` sample
data). Every 15 seconds it prints aggregate BLE diagnostics: advertisement
counts by address type, RPA candidates, IRK matches, completed scan cycles,
and observed RSSI range. It also logs the first match for each configured
phone and which key byte order matched. No addresses or IRKs are printed.
Zero advertisements suggests a scanner/radio issue; advertisements with
zero RPA candidates suggests no resolvable private addresses are visible;
RPA candidates with zero matches points to the IRK or to the phone not
advertising nearby.

Install `Drivers/HeltecBLEPhonePresence.groovy` before creating the parent
device. The parent creates one Presence Sensor child per configured phone.
Some iPhone Bluetooth activity is intermittent or unavailable while the phone
is idle, so verify that each phone is visible in your environment before
depending on absence reports for automation.

## OTA updates

The firmware starts authenticated ArduinoOTA after joining Wi-Fi and advertises
the hostname `heltec-wifi-lora32-v2.local`. The OTA PlatformIO environment is
separate from the USB environment, so the original USB upload path remains
available:

```bash
pio run -e heltec_wifi_lora_32_V2_ota
pio run -e heltec_wifi_lora_32_V2_ota --target upload
```

The OTA uploader reads `OTA_PASSWORD` from the ignored local `credentials.h`
and supplies it to PlatformIO automatically.
The computer and board must be on the same LAN with mDNS traffic allowed. If
name resolution is unavailable, set the OTA environment's `upload_port` to the
board's current IP address in `platformio.ini`.

## Hubitat setup

Install `Drivers/HeltecWiFiLoRa32V2.groovy` as a user driver, then create a
device using that driver. Set the device's DNI to the board MAC address as
12 uppercase hexadecimal digits with no separators (for example,
`A1B2C3D4E5F6`). The driver also has a MAC preference which can set this DNI
when saved. Keep the board's DHCP address reserved if using an IP-based DNI
instead.

The firmware POSTs directly to `http://<hub-ip>:39501` without a path. Hubitat
routes it to the matching DNI, and the driver parses the JSON request body.

## Heartbeat payload

```json
{
  "device": "heltec-wifi-lora-32-v2",
  "firmwareVersion": "0.9.0",
  "uptimeSeconds": 123,
  "wifiRssiDbm": -54,
  "ipAddress": "192.168.1.42",
  "macAddress": "A1:B2:C3:D4:E5:F6",
  "phones": [
    {
      "id": "alex-iphone",
      "label": "Alex iPhone",
      "present": true,
      "rssiDbm": -63,
      "lastSeenSecondsAgo": 4
    }
  ]
}
```
