package dwinks.hubitat.functional

import com.hubitat.hub.domain.Event
import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.MockDevice
import dwinks.hubitat.stubs.ScriptLoader
import spock.lang.Specification

class BedtimeLightLimiterSpec extends Specification {
  HubitatScriptHarness app
  MockDevice light

  def setup() {
    app = ScriptLoader.load(new File('../Apps/BedtimeLightLimiter.groovy'))
    light = new MockDevice(id: 17L, displayName: 'Bedroom')
    app.settings.lights = [light]
    light.currentValues.level = 15
    app.settings.putAll([allowSeconds: 120, fadeSeconds: 8, resetTimer: false, startTime: 'start', endTime: 'end'])
    long current = System.currentTimeMillis()
    app.metaClass.timeToday = { String value ->
      new Date(value == 'start' ? current - 60000L : current + 60000L)
    }
  }

  def "remote brightness changes replace the saved baseline"() {
    when:
    app.lightEvent(new Event(deviceId: 17L, name: 'level', value: 22, physical: false))

    then:
    app.state['baseline_17'] == 22
    app.scheduled.empty
  }

  def "unconfigured devices are ignored"() {
    when:
    app.lightEvent(new Event(deviceId: 99L, name: 'level', value: 80, physical: false))

    then:
    app.state.isEmpty()
  }

  def "removing a light clears its pending restore before it can be reselected"() {
    given:
    app.state.baseline_17 = 15
    app.state.expiry_17 = System.currentTimeMillis() + 60000L
    app.state.target_17 = 15

    when:
    app.settings.lights = []
    app.configure()
    assert !app.state.containsKey('expiry_17')
    app.settings.lights = [light]
    app.configure()

    then:
    !app.state.containsKey('expiry_17')
    !app.state.containsKey('target_17')
    app.state.baseline_17 == 15
    app.scheduled.empty
  }

  def "logging levels retain the selected level and more important messages"() {
    expect:
    app.shouldLog('info', 'info')
    app.shouldLog('info', 'error')
    !app.shouldLog('info', 'debug')
    !app.shouldLog('off', 'error')
    app.shouldLog('unexpected', 'info')
  }
}
