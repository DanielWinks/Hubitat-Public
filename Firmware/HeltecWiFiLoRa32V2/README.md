# Heltec WiFi LoRa 32 (V2) Hubitat firmware

Initial PlatformIO firmware for the Heltec WiFi LoRa 32 V2. It uses Wi-Fi to
POST a JSON heartbeat to Hubitat's LAN listener on port `39501`. The SX1276
radio is not initialized or used.

## Configure and flash

1. Install PlatformIO and open this directory as the project.
2. Copy `include/credentials.h.example` to `include/credentials.h`.
3. Set the Wi-Fi SSID/password, a unique OTA password, and Hubitat IP address
   in `credentials.h`. OTA is disabled if `OTA_PASSWORD` is empty.
4. Build and upload with the `heltec_wifi_lora_32_V2` environment.
5. Open the serial monitor at 115200 baud. The board prints its MAC address.

`credentials.h` is intentionally ignored by Git.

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
  "firmwareVersion": "0.1.0",
  "uptimeSeconds": 123,
  "wifiRssiDbm": -54,
  "ipAddress": "192.168.1.42",
  "macAddress": "A1:B2:C3:D4:E5:F6"
}
```
