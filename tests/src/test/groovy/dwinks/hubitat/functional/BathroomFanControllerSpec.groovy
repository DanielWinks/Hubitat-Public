package dwinks.hubitat.functional

import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.ScriptLoader
import com.hubitat.app.DeviceWrapper
import com.hubitat.hub.domain.Event
import spock.lang.Shared
import spock.lang.Specification

/**
 * Regression coverage for the bathroom controller's external humidity floor
 * and slowly adapting control baseline.
 */
class BathroomFanControllerSpec extends Specification {

  @Shared HubitatScriptHarness app

  def setupSpec() {
    File appFile = new File('../Apps/BathroomFanController/BathroomFanControllerChild.groovy')
    assert appFile.exists(), "Could not find ${appFile.absolutePath}"
    app = ScriptLoader.load(appFile, null, true)
  }

  def setup() {
    app.state.clear()
    app.settings.clear()
  }

  def "household humidity is the floor for the control baseline candidate"() {
    expect:
    app.selectControlBaselineCandidate(52.5G, 60G) == 60G
    app.selectControlBaselineCandidate(63G, 60G) == 63G
    app.selectControlBaselineCandidate(52.5G, null) == 52.5G
  }

  def "stable control baseline limits a long-gap correction"() {
    when:
    BigDecimal result = app.calculateStableControlBaseline(52.5G, 60G, 8L * 60L * 60L * 1000L)

    then:
    result == 54.38G
    result.scale() == 2
  }

  def "legacy oversized baseline values are normalized before parsing"() {
    given:
    String oversized = '76.7869' + ('9' * 10000)

    expect:
    app.normalizeControlBaseline(oversized) == 76.79G
  }

  def "stale household readings are not used as the external floor"() {
    given:
    Long now = System.currentTimeMillis()
    app.state.householdHumidity = '60'
    app.state.householdHumidityAt = (now - (7L * 60L * 60L * 1000L)).toString()

    expect:
    app.getFreshHouseholdHumidity(now) == null
  }

  def "overnight bathroom rise below the household reading cannot qualify"() {
    expect:
    !app.isAboveHouseholdBaseline(55G, 60G, 0G)
    app.isAboveHouseholdBaseline(61G, 60G, 0G)
    app.isAboveHouseholdBaseline(55G, null, 0G)
  }

  def "a post-gap reading cannot start the fan without a local derivative"() {
    given:
    Long now = System.currentTimeMillis()
    DeviceWrapper fan = new DeviceWrapper(currentValues: [switch: 'off'])
    app.settings.putAll([
      fanSwitch: fan,
      absoluteCeiling: 95,
      highCertaintyModes: [],
      disallowedModes: []
    ])
    app.state.putAll([
      lastHumidity: '54',
      householdHumidity: '60',
      householdHumidityAt: now.toString()
    ])

    when:
    app.evaluateFanDecision(55G, 60G, null, null, true)

    then:
    fan.currentValue('switch') == 'off'
    app.state.riseCandidateCount == 0
  }

  def "recovery fraction measures the return from peak to the pre-shower level"() {
    expect:
    app.calculateRecoveryFraction(90G, 90G, 60G) == 0G
    app.calculateRecoveryFraction(90G, 75G, 60G) == 0.5G
    app.calculateRecoveryFraction(90G, 60G, 60G) == 1G
    app.calculateRecoveryFraction(90G, 50G, 60G) == 1G
    app.calculateRecoveryFraction(90G, 95G, 60G) == 0G
    app.calculateRecoveryFraction(60G, 70G, 62G) == 1G
    app.calculateRecoveryFraction(null, 70G, 60G) == null
  }

  def "lockout at stop depends on the fraction recovered, not a fixed drop"() {
    expect:
    !app.shouldRequireRearm(89G, 87G, 61G)
    app.shouldRequireRearm(89G, 80G, 61G)
    !app.shouldRequireRearm(70G, 69G, 61G)
    app.shouldRequireRearm(70G, 66G, 61G)
    app.shouldRequireRearm(null, 80G, 61G)
  }

  def "re-arm releases at a fraction of the way back to the pre-shower level"() {
    expect:
    !app.isRearmRecovered(89G, 80G, 61G)
    app.isRearmRecovered(89G, 72G, 61G)
    !app.isRearmRecovered(70G, 66G, 61G)
    app.isRearmRecovered(70G, 64G, 61G)
    app.isRearmRecovered(null, 80G, 61G)
  }

  def "switch off after an auto run that ended before recovering leaves automatic starts armed"() {
    given:
    app.state.putAll([triggeredByApp: 'true', peakHumidity: '89', fanStartBaseline: '61', currentHumidity: '87', fanOnSince: '1'])

    when:
    app.switchEvent(new Event(value: 'off'))

    then:
    app.state.rearmRequired == null
  }

  def "switch off after an auto run that dried the room requires re-arm"() {
    given:
    app.state.putAll([triggeredByApp: 'true', peakHumidity: '89', fanStartBaseline: '61', currentHumidity: '70', fanOnSince: '1'])

    when:
    app.switchEvent(new Event(value: 'off'))

    then:
    app.state.rearmRequired == 'true'
  }

  def "a strong rise bypasses the re-arm lockout"() {
    given:
    Long now = System.currentTimeMillis()
    DeviceWrapper fan = new DeviceWrapper(currentValues: [switch: 'off'])
    app.settings.putAll([fanSwitch: fan, absoluteCeiling: 95, highCertaintyModes: [], disallowedModes: [], cooldownPeriod: 0])
    app.state.putAll([lastHumidity: '88', rearmRequired: 'true', fanOffSince: now.toString(), peakHumidity: '89', fanStartBaseline: '61'])

    when:
    app.evaluateFanDecision(92G, 61G, 1.5G, 0.3G, false)

    then:
    app.state.rearmRequired == null
    fan.currentValue('switch') == 'on' || app.state.triggeredByApp == 'true'
  }

  def "a weak rise stays blocked by the re-arm lockout"() {
    given:
    Long now = System.currentTimeMillis()
    DeviceWrapper fan = new DeviceWrapper(currentValues: [switch: 'off'])
    app.settings.putAll([fanSwitch: fan, absoluteCeiling: 95, highCertaintyModes: [], disallowedModes: [], cooldownPeriod: 0])
    app.state.putAll([lastHumidity: '88', rearmRequired: 'true', fanOffSince: now.toString(), peakHumidity: '89', fanStartBaseline: '61'])

    when:
    app.evaluateFanDecision(92G, 61G, 0.3G, 0.3G, false)

    then:
    app.state.rearmRequired == 'true'
    app.state.triggeredByApp == null
  }

  def "a falling reading does not count as a marginal rise confirmation"() {
    given:
    DeviceWrapper fan = new DeviceWrapper(currentValues: [switch: 'off'])
    app.settings.putAll([fanSwitch: fan, absoluteCeiling: 95, highCertaintyModes: [], disallowedModes: [], cooldownPeriod: 0])
    app.state.putAll([lastHumidity: '78', riseCandidateCount: 1])

    when:
    app.evaluateFanDecision(77G, 70G, 0.39G, 0G, false)

    then:
    fan.currentValue('switch') == 'off'
    app.state.riseCandidateCount == 0
    app.state.triggeredByApp == null
  }

  def "a falling reading cannot use the strong-rise re-arm bypass"() {
    given:
    DeviceWrapper fan = new DeviceWrapper(currentValues: [switch: 'off'])
    app.settings.putAll([fanSwitch: fan, absoluteCeiling: 95, highCertaintyModes: [], disallowedModes: [], cooldownPeriod: 0])
    app.state.putAll([
      lastHumidity: '78',
      rearmRequired: 'true',
      riseCandidateCount: 1,
      fanOffSince: System.currentTimeMillis().toString(),
      peakHumidity: '100',
      fanStartBaseline: '60'
    ])

    when:
    app.evaluateFanDecision(77G, 70G, 0.8G, 0.3G, false)

    then:
    fan.currentValue('switch') == 'off'
    app.state.rearmRequired == 'true'
    app.state.triggeredByApp == null
  }

  def "a rising confirmation and the absolute ceiling still start the fan"() {
    given:
    DeviceWrapper risingFan = new DeviceWrapper(currentValues: [switch: 'off'])
    app.settings.putAll([fanSwitch: risingFan, absoluteCeiling: 95, highCertaintyModes: [], disallowedModes: [], cooldownPeriod: 0])
    app.state.putAll([lastHumidity: '78', riseCandidateCount: 1])

    when:
    app.evaluateFanDecision(79G, 70G, 0.39G, 0G, false)

    then:
    risingFan.currentValue('switch') == 'on'
    app.state.triggeredByApp == 'true'

    when: "the reading is falling but reaches the emergency ceiling"
    DeviceWrapper ceilingFan = new DeviceWrapper(currentValues: [switch: 'off'])
    app.settings.fanSwitch = ceilingFan
    app.state.clear()
    app.state.lastHumidity = '96'
    app.evaluateFanDecision(95G, 70G, 0G, 0G, false)

    then:
    ceilingFan.currentValue('switch') == 'on'
    app.state.triggeredByApp == 'true'
  }

  def "household average divides the window sum and rounds to one decimal"() {
    expect:
    app.calculateWindowAverage(155G, 3) == 51.7G
    app.calculateWindowAverage(52G, 1) == 52G
    app.calculateWindowAverage(0G, 0) == null
    app.calculateWindowAverage(null, 3) == null
  }

  def "household window completes after ten minutes"() {
    expect:
    !app.isHouseholdWindowComplete(0L, 9L * 60L * 1000L)
    app.isHouseholdWindowComplete(0L, 10L * 60L * 1000L)
    !app.isHouseholdWindowComplete(null, 10L * 60L * 1000L)
  }

  def "invalid household humidity is ignored without touching the window"() {
    when:
    app.householdHumidityEvent(new Event(value: '-124'))
    app.householdHumidityEvent(new Event(value: '100'))
    app.householdHumidityEvent(new Event(value: 'abc'))

    then:
    app.state.householdHumidity == null
    app.state.householdWindowCount == null
  }

  def "state helper writes only changed values"() {
    given:
    app.state.currentHumidity = '87'

    when:
    app.setStateVarIfChanged('currentHumidity', 87G)
    app.setStateVarIfChanged('lastShortTermRate', null)
    app.setStateVarIfChanged('newKey', 1.5G)

    then:
    app.state.currentHumidity == '87'
    app.state.containsKey('lastShortTermRate') == false
    app.state.newKey == '1.5'
  }

  def "short derivative is time weighted across irregular local samples"() {
    given:
    Long start = 1000000000L
    List history = [
      [time: start, humidity: 50G],
      [time: start + 60000L, humidity: 50.5G],
      [time: start + 180000L, humidity: 52G]
    ]

    when:
    BigDecimal rate = app.calculateShortTermRate(history, start + 180000L)

    then:
    rate.setScale(3, BigDecimal.ROUND_HALF_UP) == 0.667G
  }

  def "long sleep interval is excluded from the resumed local derivative"() {
    given:
    Long start = 1000000000L
    Long resumed = start + (8L * 60L * 60L * 1000L)
    List history = [
      [time: start, humidity: 50G],
      [time: resumed, humidity: 52G],
      [time: resumed + 120000L, humidity: 55G]
    ]

    when:
    BigDecimal rate = app.calculateShortTermRate(history, resumed + 120000L)

    then:
    rate.setScale(2, BigDecimal.ROUND_HALF_UP) == 1.50G
  }

  def "first reading seeds the averages and reports no rate"() {
    when:
    Map result = app.calculateHumidityStatistics([:], 55G, 1000000000L, false)
    Map events = result.events
    Map stats = result.stats

    then:
    events.slowRollingAverage == 55.0G
    events.fastRollingAverage == 55.0G
    events.measurementGap == 'false'
    events.humidityCurrent == 55G
    events.shortTermRateOfChange == null
    stats.slowRollingAverage == '55.0'
    stats.unixTimeFirst == 1000000000L
    result.removals.contains('dailyMinHumidity')
  }

  def "consecutive readings produce a rate and move the slow baseline slowly"() {
    given:
    Long t0 = 1000000000L
    Map first = app.calculateHumidityStatistics([:], 55G, t0, false)

    when:
    Map second = app.calculateHumidityStatistics(first.stats, 58G, t0 + 60000L, false)
    Map events = second.events

    then:
    events.shortTermRateOfChange == 3.00G
    events.rateOfChange == 3.00G
    events.isIncreasing == 'true'
    events.slowRollingAverage == 55.0G
    events.fastRollingAverage == 55.1G
  }

  def "a frozen baseline does not move the rolling averages"() {
    given:
    Long t0 = 1000000000L
    Map first = app.calculateHumidityStatistics([:], 55G, t0, false)

    when:
    Map second = app.calculateHumidityStatistics(first.stats, 80G, t0 + 60000L, true)

    then:
    second.events.slowRollingAverage == null
    second.stats.slowRollingAverage == first.stats.slowRollingAverage
    second.events.emaVariance == null
  }

  def "a reporting gap flags the reading, keeps the baseline and clears the local rate"() {
    given:
    Long t0 = 1000000000L
    Map first = app.calculateHumidityStatistics([:], 55G, t0, false)
    Map second = app.calculateHumidityStatistics(first.stats, 56G, t0 + 60000L, false)

    when:
    Map third = app.calculateHumidityStatistics(second.stats, 70G, t0 + 60000L + (30L * 60L * 1000L), false)

    then:
    third.events.measurementGap == 'true'
    third.events.slowRollingAverage == second.stats.slowRollingAverage as BigDecimal
    third.removals.containsAll(['shortTermRateOfChange', 'rateOfChangeAcceleration'])
    third.stats.shortTermRateOfChange == null
  }

  def "daily minimum and maximum track the readings"() {
    given:
    Long t0 = 1000000000L
    Map first = app.calculateHumidityStatistics([:], 55G, t0, false)

    when:
    Map second = app.calculateHumidityStatistics(first.stats, 50G, t0 + 60000L, false)
    Map third = app.calculateHumidityStatistics(second.stats, 62G, t0 + 120000L, false)

    then:
    second.events.dailyMinHumidity == 50G
    third.events.dailyMaxHumidity == 62G
    third.events.dailyMinHumidity == null
  }

  def "stored legacy attribute values parse back into numbers"() {
    expect:
    app.normalizeLongState('1796004273823') == 1796004273823L
    app.normalizeLongState('1.796004273823E+12') == 1796004273823L
    app.normalizeLongState('junk') == null
  }
}
