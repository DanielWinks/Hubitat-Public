package dwinks.hubitat.functional

import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.MockDevice
import dwinks.hubitat.stubs.ScriptLoader
import com.hubitat.hub.domain.Event
import spock.lang.Specification

class GarageDoorLeftOpenAlertSpec extends Specification {

  static final Long MINUTE = 60000L

  HubitatScriptHarness app
  AlertDevice door
  AlertDevice phone
  AlertDevice speaker

  def setup() {
    File appFile = new File('../Apps/GarageDoorLeftOpenAlert.groovy')
    assert appFile.exists(), "Could not find ${appFile.absolutePath}"
    app = ScriptLoader.load(appFile)
    door = new AlertDevice(id: 7L, displayName: 'Main Garage', currentValues: [door: 'open'])
    phone = new AlertDevice(id: 8L, displayName: 'Phone')
    speaker = new AlertDevice(id: 9L, displayName: 'Speaker')
    app.settings.putAll([
      garageDoors: [door], notificationDevices: [phone], speakers: [speaker],
      alertDelayMinutes: '10', repeatMinutes: '0'
    ])
  }

  private void openedMinutesAgo(int minutes) {
    app.state.openDoors = ['7': [openedAt: System.currentTimeMillis() - minutes * MINUTE]]
  }

  private void fireDoor(String value) {
    door.currentValues.door = value
    app.doorHandler(new Event(deviceId: 7L, value: value))
  }

  def "opening a door schedules the alert without sending it"() {
    when:
    fireDoor('opening')

    then:
    app.state.openDoors.containsKey('7')
    app.scheduled.last()[1] == 'checkDoors'
    app.scheduled.last()[0] in 599..600
    phone.messages.empty
    speaker.spoken.empty
  }

  def "a due alert reaches phones and speakers once when repeat is never"() {
    given:
    openedMinutesAgo(10)

    when:
    app.checkDoors()
    app.checkDoors()

    then:
    phone.messages == ['Main Garage has been left open for 10 minutes.']
    speaker.spoken == phone.messages
    app.scheduled.empty
  }

  def "repeat alerts are scheduled and sent at the repeat interval"() {
    given:
    app.settings.repeatMinutes = '5'
    openedMinutesAgo(10)

    when:
    app.checkDoors()

    then:
    phone.messages.size() == 1
    app.scheduled.last()[0] == 300

    when:
    app.state.openDoors['7'].lastAlertAt = System.currentTimeMillis() - 5 * MINUTE
    app.checkDoors()

    then:
    phone.messages.size() == 2
  }

  def "closing the door clears tracking and cancels the check"() {
    given:
    fireDoor('open')
    app.scheduled.clear()
    app.unschedules.clear()

    when:
    fireDoor('closed')

    then:
    app.state.openDoors == [:]
    app.unschedules.contains('checkDoors')
    app.scheduled.empty
  }

  def "a close that reverses keeps the original open time"() {
    given:
    openedMinutesAgo(8)
    Long openedAt = app.state.openDoors['7'].openedAt

    when:
    fireDoor('closing')
    fireDoor('open')

    then:
    app.state.openDoors['7'].openedAt == openedAt
  }

  def "a missed closed event does not alert"() {
    given:
    openedMinutesAgo(30)
    door.currentValues.door = 'closed'

    when:
    app.checkDoors()

    then:
    phone.messages.empty
    app.state.openDoors == [:]
  }

  def "quiet modes hold the alert until the mode changes"() {
    given:
    app.settings.quietModes = ['Night']
    app.location.mode = 'Night'
    openedMinutesAgo(20)

    when:
    app.checkDoors()

    then:
    phone.messages.empty
    speaker.spoken.empty
    app.scheduled.empty

    when:
    app.location.mode = 'Day'
    app.modeHandler(new Event(value: 'Day'))

    then:
    phone.messages == ['Main Garage has been left open for 20 minutes.']
  }

  def "saving preferences keeps open times, drops removed doors and resubscribes"() {
    given:
    Long openedAt = System.currentTimeMillis() - 2 * MINUTE
    app.state.openDoors = ['7': [openedAt: openedAt], '99': [openedAt: openedAt]]

    when:
    app.updated()

    then:
    app.state.openDoors == ['7': [openedAt: openedAt]]
    app.subscriptions*.getAt(2) == ['doorHandler', 'modeHandler', 'systemStartHandler']
    app.scheduled.last()[0] in 479..480
  }

  def "multiple doors share one job set to the earliest alert"() {
    given:
    AlertDevice side = new AlertDevice(id: 11L, displayName: 'Side Garage', currentValues: [door: 'open'])
    app.settings.garageDoors = [door, side]
    Long timestamp = System.currentTimeMillis()
    app.state.openDoors = ['7': [openedAt: timestamp - 2 * MINUTE], '11': [openedAt: timestamp - 7 * MINUTE]]

    when:
    app.checkDoors()

    then:
    app.scheduled.size() == 1
    app.scheduled[0][0] in 179..180
  }

  def "a failing phone does not block the speakers"() {
    given:
    phone.fail = true
    openedMinutesAgo(10)

    when:
    app.checkDoors()

    then:
    speaker.spoken.size() == 1
  }
}

class AlertDevice extends MockDevice {
  List<String> messages = []
  List<String> spoken = []
  boolean fail = false

  void deviceNotification(String message) {
    if (fail) { throw new IllegalStateException('offline') }
    messages << message
  }

  void speak(String message) { spoken << message }
}
