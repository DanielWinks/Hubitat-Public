package dwinks.hubitat.functional

import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.ScriptLoader
import spock.lang.Shared
import spock.lang.Specification

class HeltecWiFiLoRa32V2Spec extends Specification {

  @Shared HubitatScriptHarness driver

  def setupSpec() {
    File driverFile = new File('../Drivers/HeltecWiFiLoRa32V2.groovy')
    assert driverFile.exists(), "Could not find ${driverFile.absolutePath}"
    driver = ScriptLoader.load(driverFile)
  }

  def setup() {
    driver.settings.clear()
    driver.events.clear()
    driver.scheduled.clear()
    driver.device.currentValues.clear()
    driver.device.deviceNetworkId = ''
  }

  def "valid heartbeat updates the Hubitat device attributes"() {
    when:
    driver.parse('{"device":"heltec-wifi-lora-32-v2","firmwareVersion":"0.1.0","uptimeSeconds":123,"wifiRssiDbm":-54,"ipAddress":"192.168.1.42","macAddress":"A1:B2:C3:D4:E5:F6"}')

    then:
    eventValue('status') == 'online'
    eventValue('uptime') == 123L
    eventValue('wifiRssi') == -54
    eventValue('firmwareVersion') == '0.1.0'
    eventValue('deviceIp') == '192.168.1.42'
    eventValue('deviceMac') == 'A1:B2:C3:D4:E5:F6'
    eventValue('messageCount') == 1
    eventValue('lastSeen') != null
    driver.scheduled.any { List job -> job[1] == 'markOffline' }
  }

  def "invalid payloads do not change device state"() {
    when:
    driver.parse('{"device":"not-this-board","uptimeSeconds":99}')
    driver.parse('not-json')

    then:
    driver.events.empty
  }

  def "MAC preference normalizes and applies the routing DNI"() {
    when:
    driver.settings.macAddress = 'a1:b2:c3:d4:e5:f6'
    driver.initialize()

    then:
    driver.device.deviceNetworkId == 'A1B2C3D4E5F6'
  }

  private Object eventValue(String name) {
    driver.events.findAll { Map event -> event.name == name }?.last()?.value
  }
}
