package dwinks.hubitat.functional

import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.ScriptLoader
import spock.lang.Specification

class NWSForecastSpec extends Specification {

  HubitatScriptHarness driver

  def setup() {
    // Relaxed: unrelated @CompileStatic code in this driver does not type-check off-hub.
    driver = ScriptLoader.load(new File('../Drivers/weather/NWSForecast.groovy'), null, true)
  }

  def "forecast summary periods for #names are #expected"() {
    given:
    List periods = names.withIndex().collect { String name, int i -> [number: i + 1, name: name] }

    expect:
    driver.selectSummaryPeriods(periods)*.name == expected

    where:
    names                                    || expected
    ['Overnight', 'Tuesday', 'Tuesday Night'] || ['Tuesday', 'Tuesday Night']
    ['Today', 'Tonight', 'Wednesday']         || ['Today', 'Tonight']
    ['Tonight', 'Wednesday']                  || ['Tonight', 'Wednesday']
    ['Overnight']                             || ['Overnight']
  }
}
