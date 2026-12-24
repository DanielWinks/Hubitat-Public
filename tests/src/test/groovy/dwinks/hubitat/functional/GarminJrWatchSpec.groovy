package dwinks.hubitat.functional

import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.ScriptLoader
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

class GarminJrWatchSpec extends Specification {

  @Shared HubitatScriptHarness driver

  def setupSpec() {
    File driverFile = new File('../Drivers/Virtual/GarminJrWatch.groovy')
    assert driverFile.exists(), "Could not find ${driverFile.absolutePath}"
    driver = ScriptLoader.load(driverFile, new File('../Libraries'))
  }

  def setup() {
    driver.settings.clear()
    driver.events.clear()
    driver.device.currentValues.clear()
    driver.settings.homeZone = 'Home'
  }

  private Map<String, Object> published() {
    return driver.events.collectEntries { Map event -> [(event.name): event.value] }
  }

  @Unroll
  def "zone '#zone' with home zone '#home' is #presence"() {
    given:
    driver.settings.homeZone = home

    when:
    driver.setZone(zone)

    then:
    published() == [zone: zone.trim(), presence: presence]

    where:
    zone      | home     || presence
    'Home'    | 'Home'   || 'present'
    'home'    | ' Home ' || 'present'
    ' Home '  | 'Home'   || 'present'
    'Home'    | null     || 'present'
    'School'  | 'Home'   || 'not present'
    'Away'    | 'Home'   || 'not present'
    "Gran's"  | "Gran's" || 'present'
  }

  def "an empty zone is ignored"() {
    when:
    driver.setZone('  ')
    driver.setZone(null)

    then:
    driver.events.empty
  }

  def "repeated values publish nothing"() {
    given:
    driver.device.currentValues.putAll([zone: 'Home', presence: 'present', battery: 100, steps: 7500,
      chargingState: 'charging', watchPower: 'on', lastBatteryReport: '2026-01-02 03:04'])

    when:
    driver.setZone('Home')
    driver.setBattery('100', '2026-01-02 03:04')
    driver.setSteps('7500')
    driver.setChargingState('charging')
    driver.setWatchPower('on')

    then:
    driver.events.empty
  }

  @Unroll
  def "#command accepts only its own values"() {
    when:
    values.each { String value -> driver."${command}"(value) }

    then:
    driver.events*.value == values
    driver.events.every { Map event -> event.name == attribute }

    when:
    driver.events.clear()
    driver."${command}"('nonsense')
    driver."${command}"(null)

    then:
    driver.events.empty

    where:
    command            | attribute       | values
    'setChargingState' | 'chargingState' | ['charging', 'charged', 'not charging']
    'setWatchPower'    | 'watchPower'    | ['on', 'off']
  }

  def "battery takes Maker API strings and device page numbers"() {
    when:
    driver.setBattery('100', '2026-01-02 03:04')

    then:
    published() == [battery: 100, lastBatteryReport: '2026-01-02 03:04']
    driver.events.find { Map event -> event.name == 'battery' }.unit == '%'

    when:
    driver.events.clear()
    driver.setBattery(9G)

    then:
    published() == [battery: 9]
  }

  def "a new report of the same level still updates its time"() {
    given:
    driver.device.currentValues.putAll([battery: 100, lastBatteryReport: '2026-01-02 03:04'])

    when:
    driver.setBattery('100', '2026-01-03 05:06')

    then:
    published() == [lastBatteryReport: '2026-01-03 05:06']
  }

  def "invalid numbers are ignored"() {
    when:
    ['101', '-1', 'x', '', null].each { Object value -> driver.setBattery(value, '2026-01-02 03:04') }
    ['-1', 'x', '', null].each { Object value -> driver.setSteps(value) }

    then:
    driver.events.empty
  }

  def "steps can be set and reset to zero"() {
    when:
    driver.setSteps('7500')
    driver.setSteps('0')

    then:
    driver.events*.value == [7500, 0]
  }

  def "saving a new home zone name updates presence"() {
    given:
    driver.device.currentValues.putAll([zone: 'House', presence: 'not present'])
    driver.settings.homeZone = 'House'

    when:
    driver.updated()

    then:
    published() == [presence: 'present']
  }

  def "a new device publishes nothing"() {
    when:
    driver.installed()

    then:
    driver.events.empty
  }

  @Unroll
  def "level #level with setting #configured is logged: #logged"() {
    expect:
    driver.isLogged(level, configured) == logged

    where:
    level   | configured || logged
    'info'  | null       || true
    'debug' | 'info'     || false
    'debug' | 'debug'    || true
    'warn'  | 'off'      || false
    'info'  | 'bogus'    || true
  }
}
