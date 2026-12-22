package dwinks.hubitat.functional

import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.MockDevice
import dwinks.hubitat.stubs.ScriptLoader
import spock.lang.Shared
import spock.lang.Specification

/** The preset switch driver forwards on()/off() to the parent app and never writes its own switch state. */
class SonosAdvPresetSpec extends Specification {

  @Shared HubitatScriptHarness driver

  static class RecordingParent {
    List<Map> requests = []
    Map override = [:]
    Boolean accepted = true
    Boolean fail = false
    Boolean presetCommandRequest(Map request) {
      if(fail) { throw new IllegalStateException('parent unavailable') }
      requests << new LinkedHashMap(request)
      return accepted
    }
    Map childLoggingOverride() { return override }
  }

  RecordingParent parent

  def setupSpec() {
    File file = new File('../Drivers/Component/SonosAdvPreset.groovy')
    assert file.exists(), "Could not find ${file.absolutePath}"
    driver = ScriptLoader.load(file, null, true)
  }

  def setup() {
    driver.device.deviceNetworkId = 'APP-SonosPreset-1234'
    driver.device.label = 'Sonos Preset - Kitchen'
    driver.events.clear()
    driver.logs.clear()
    driver.settings.clear()
    parent = new RecordingParent()
    driver.metaClass.getParent = { -> parent }
    driver.LOGGING_OVERRIDE_BY_DNI.clear()
  }

  def "on and off are stamped parent requests and the driver writes no switch event itself"() {
    when:
    driver.on()
    driver.off()

    then:
    parent.requests*.command == ['on', 'off']
    parent.requests.every { Map r -> r.channel == 'presetRequest' && r.presetDni == 'APP-SonosPreset-1234' && r.requestId }
    parent.requests[0].epoch == parent.requests[1].epoch
    parent.requests[1].sequence == parent.requests[0].sequence + 1
    driver.events.isEmpty()
    driver.device.events.isEmpty()
  }

  def "a failing parent call is logged and never throws into the caller"() {
    given:
    parent.fail = true

    when:
    driver.on()

    then:
    noExceptionThrown()
    driver.logs.any { String line -> line.contains('WARN') && line.contains('presetCommandRequest failed') }
  }

  def "without a parent the command is ignored with a warning"() {
    given:
    driver.metaClass.getParent = { -> null }

    when:
    driver.off()

    then:
    driver.logs.any { String line -> line.contains('ignored: this device has no parent app') }
  }

  def "the device exposes only Switch and Actuator and a Trace to Off logging level"() {
    expect:
    driver.normalizeLogLevel('TRACE') == 'trace'
    driver.normalizeLogLevel('nonsense') == 'info'
    driver.getConfiguredLogLevel() == 'info'

    when:
    driver.settings.logLevel = 'warn'
    driver.logInfo('hidden')
    driver.logWarn('shown')

    then:
    !driver.logs.any { String line -> line.contains('hidden') }
    driver.logs.any { String line -> line.contains('shown') }
  }

  def "the parent's logging override applies in memory and never changes the setting"() {
    given:
    driver.settings.logLevel = 'error'

    when:
    driver.setLoggingOverride([level: 'debug'])
    driver.logDebug('override-visible')

    then:
    driver.getEffectiveLogLevel() == 'debug'
    driver.settings.logLevel == 'error'
    driver.logs.any { String line -> line.contains('override-visible') }
  }
}
