package dwinks.hubitat.functional

import com.hubitat.hub.domain.Location
import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.MockDevice
import dwinks.hubitat.stubs.ScriptLoader
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Specification

/** Location with the hub address the audio URL is built from. */
class HubAddressLocation extends Location {
  Map hub = [localIP: '192.0.2.10']
}

/**
 * Regression specs for Morning Announcement.
 *
 * Dates: the greeting once announced the wrong weekday because the LLM inferred
 * it. Today's date and every event's day phrase are computed in code, in the hub
 * timezone. Model wording itself is not unit-testable and is verified on-hub.
 */
class MorningAnnouncementSpec extends Specification {

  HubitatScriptHarness app
  /** In-memory File Manager. */
  Map<String, byte[]> files = [:]
  /** Hub variables set by the app. */
  Map<String, Object> variables = [:]

  private static final TimeZone ZONE = TimeZone.getTimeZone('America/New_York')

  def setup() {
    File appFile = new File('../Apps/MorningAnnouncement.groovy')
    assert appFile.exists(), "Could not find ${appFile.absolutePath}"
    app = ScriptLoader.load(appFile)
    app.metaClass.downloadHubFile = { String name ->
      if (!files.containsKey(name)) { throw new java.nio.file.NoSuchFileException(name) }
      files[name]
    }
    app.metaClass.uploadHubFile = { String name, byte[] bytes -> files[name] = bytes }
    app.metaClass.setGlobalVar = { String name, Object value -> variables[name] = value; true }
    app.metaClass.deleteHubFile = { String name -> files.remove(name) }
    app.location = new HubAddressLocation()
  }

  private void enableSpeech() {
    app.settings.enableSpeech = true
    app.settings.openRouterApiKey = 'key'
    app.settings.audioUrlVariableName = 'audioUrl'
    app.atomicState.activeRunId = 'run'
  }

  private void stubSpeech(Closure<byte[]> reply) {
    app.metaClass.httpPost = { Map params, Closure handler ->
      byte[] audio = reply.call(new JsonSlurper().parseText(params.body as String))
      handler.call([status: 200, data: new ByteArrayInputStream(audio)])
    }
  }

  private static long at(String local) {
    return Date.parse('yyyy-MM-dd HH:mm', local, ZONE).time
  }

  private static MockDevice calendarDevice(String name, List<Map> events) {
    MockDevice device = new MockDevice(displayName: name)
    device.currentValues.upcomingEventsJson = JsonOutput.toJson(events)
    return device
  }

  /** Answers each OpenRouter POST; the closure gets the user message and returns the reply. */
  private void stubOpenRouter(Closure<String> reply) {
    app.metaClass.httpPost = { Map params, Closure handler ->
      Map body = new JsonSlurper().parseText(params.body as String) as Map
      String text = reply.call(body.messages[1].content as String)
      handler.call([status: 200, data: [choices: [[finish_reason: 'stop', message: [content: text]]]]])
    }
  }

  private static Map event(String summary, long startMillis, boolean allDay = false) {
    return [summary: summary, startMillis: startMillis, allDay: allDay]
  }

  def "buildTodaySpoken computes today's weekday + date in the hub timezone"() {
    expect:
    app.buildTodaySpoken() == new Date().format('EEEE, MMMM d', app.location.timeZone)
  }

  def "day phrase for an event on #eventTime is '#phrase'"() {
    expect: 'relative to Tuesday 2026-12-08 05:30'
    app.relativeDayPhrase(at('2026-12-08 05:30'), at(eventTime), ZONE) == phrase

    where:
    eventTime          || phrase
    '2026-12-08 23:59' || 'today, December 8'
    '2026-12-09 00:00' || 'tomorrow, December 9'
    '2026-12-12 08:00' || 'this Saturday, December 12'
    '2026-12-15 08:00' || 'next Tuesday, December 15'
    '2026-12-23 08:00' || 'on Wednesday, December 23'
  }

  def "day phrases are stable across a DST change"() {
    expect:
    app.relativeDayPhrase(at('2027-03-13 23:30'), at('2027-03-14 23:30'), ZONE) == 'tomorrow, March 14'
  }

  def "event lines drop past, started and far-off events and sort by time"() {
    given:
    List events = [
      event('Later', at('2026-12-12 14:00')),
      event('Yesterday', at('2026-12-07 09:00')),
      event('Already started', at('2026-12-08 08:00')),
      event('All day today', at('2026-12-08 00:00'), true),
      event('Dentist ', at('2026-12-08 15:00')),
      event('Too far', at('2026-12-30 09:00')),
      event('', at('2026-12-08 16:00'))
    ]

    expect:
    app.selectUpcomingEvents(events, at('2026-12-08 10:00'), ZONE, 7)*.line == [
      'today, December 8: All day today',
      'today, December 8 at 3:00 PM: Dentist',
      'this Saturday, December 12 at 2:00 PM: Later'
    ]
  }

  private static Map span(String summary, String first, String last) {
    return [summary: summary, startMillis: at("${first} 00:00"), allDay: true, lastDayMillis: at("${last} 00:00")]
  }

  def "multi-day events say when they end"() {
    expect: 'relative to Tuesday 2026-12-08'
    app.selectUpcomingEvents([
      span('Over', '2026-12-01', '2026-12-07'),
      span('Ends today', '2026-12-01', '2026-12-08'),
      span('Season', '2026-11-21', '2027-01-03'),
      span('Starts now', '2026-12-08', '2026-12-09'),
      span('Break', '2026-12-12', '2027-01-05')
    ], at('2026-12-08 05:30'), ZONE, 7)*.line == [
      'ongoing through Sunday, January 3: Season',
      'today, December 8, is the last day: Ends today',
      'today, December 8 through tomorrow, December 9: Starts now',
      'this Saturday, December 12 through Tuesday, January 5: Break'
    ]
  }

  def "an ongoing event already heard is mentioned on #day: #mentioned"() {
    given:
    MockDevice device = calendarDevice('School', [span('Break', '2026-12-21', '2027-01-05')])
    app.settings.calendarEventsDevice = device
    Map memory = [events: [("${device.id}|${at('2026-12-21 00:00')}|Break".toString()): [mentioned: ['2026-12-20']]]]

    when:
    List<Map> calendars = app.readCalendars(at("${day} 05:30"), memory)

    then:
    !calendars.isEmpty() == mentioned
    !mentioned || calendars[0].reminders.contains('Break') == brief

    where:
    day          || mentioned | brief
    '2026-12-22' || false     | false
    '2026-12-28' || true      | true
    '2027-01-05' || true      | true
    '2027-01-06' || false     | false
  }

  def "an ongoing event not heard yet is announced in full"() {
    given:
    app.settings.calendarEventsDevice = calendarDevice('School', [span('Break', '2026-12-21', '2027-01-05')])

    expect:
    app.readCalendars(at('2026-12-23 05:30'), [events: [:]])[0].fresh == 'ongoing through Tuesday, January 5: Break'
  }

  def "reads each configured calendar with its own context and skips empty ones"() {
    given:
    long soon = app.now() + 7200000L
    app.settings.calendarCount = 3
    app.settings.calendarEventsDevice = calendarDevice('Family', [event('Dinner', soon)])
    app.settings.calendarContext1 = ' Family plans '
    app.settings.calendarEventsDevice2 = calendarDevice('Empty', [])
    app.settings.calendarEventsDevice3 = calendarDevice('Trash', [event('Recycling', soon)])

    when:
    List<Map> calendars = app.readCalendars(app.now(), [events: [:]])

    then:
    calendars*.name == ['Family', 'Trash']
    calendars*.context == ['Family plans', '']
    calendars[0].events.endsWith(': Dinner')
  }

  def "calendars beyond the configured count are ignored"() {
    given:
    app.settings.calendarEventsDevice2 = calendarDevice('Second', [event('X', app.now() + 7200000L)])

    expect:
    app.readCalendars(app.now(), [events: [:]]) == []
  }

  def "a calendar device without the event list is reported, not silently skipped"() {
    given:
    app.settings.calendarEventsDevice = new MockDevice(displayName: 'Old driver')

    when:
    List<Map> calendars = app.readCalendars(app.now(), [events: [:]])

    then:
    calendars == []
    app.logs.any { it.startsWith('WARN') && it.contains('upcomingEventsJson') }
  }

  def "the no-alerts placeholder is not treated as an alert"() {
    expect:
    app.normalizeAlerts('No active alerts') == ''
    app.normalizeAlerts('Winter Storm Warning') == 'Winter Storm Warning'
  }

  def "a saved copy of an old default prompt is replaced, custom prompts are kept"() {
    given: 'the pre-change weather default, as a single-line text input would save it'
    String oldDefault = '''You are a friendly local weather presenter writing a single short paragraph for a morning text-to-speech announcement.

Summarize the weather forecast clearly and naturally. If weather alerts are present, lead with them and make them stand out — do not omit critical information. Use spoken-friendly phrasing: say "75 degrees" not "75", "8 AM" not "08:00", spell out abbreviations like "NWS" as "National Weather Service".

Output rules:
- Return only the paragraph. No preamble, no headers, no commentary.
- One paragraph, ideally 2-4 sentences (longer if there is an active weather alert).
- Do not mention calendar events; another stage handles those.
- Do not greet the listener; another stage handles greetings.'''
    String saved = oldDefault.replaceAll('\n', '')
    app.settings.weatherStagePrompt = saved
    app.settings.weaverStagePrompt = 'My own weaver prompt'
    app.app.updatedSettings.weatherStagePrompt = saved
    app.app.updatedSettings.weaverStagePrompt = 'My own weaver prompt'

    when:
    app.migrateSettings()

    then:
    !app.app.updatedSettings.containsKey('weatherStagePrompt')
    app.app.updatedSettings.weaverStagePrompt == 'My own weaver prompt'
    app.resolvePromptSetting(saved, 'new default', 'weather') == 'new default'
    app.resolvePromptSetting('My own weaver prompt', 'new default', 'weaver') == 'My own weaver prompt'
  }

  def "the old calendar default with its angle-bracket placeholders stripped is replaced"() {
    given: 'as seen saved on a hub'
    String saved = '''You are summarizing today's calendar events for a morning text-to-speech announcement.

Use the DATE ANCHOR provided above as your absolute reference for what "today" and "tomorrow" mean. For every event, resolve its date to a relative phrase using the anchor:
- Same date as TODAY -> "today"
- Same date as TOMORROW -> "tomorrow"
- Within THIS WEEK -> "this " (e.g., "this Friday")
- Within NEXT WEEK -> "next " (e.g., "next Monday")
- Further out -> ",  " (e.g., "Saturday, May ninth")

CRITICAL: Do not assume an event is today just because it appears in the list. Read each event's actual date carefully and compare it to the DATE ANCHOR. Do not confuse today's date with event dates.

Spoken-friendly formatting:
- Times: "2 PM" not "14:00", "8:30 AM" not "08:30"
- Dates spoken out: "May ninth" not "5/9", "January first" not "01/01"
- List events in chronological order

Output rules:
- Return only the calendar summary. No preamble, no headers, no commentary.
- If there are no events for today, say so in one short sentence and stop.
- Do not mention weather; another stage handles that.
- Do not greet the listener; another stage handles greetings.'''

    expect:
    app.isLegacyDefaultPrompt(saved)
  }

  def "no built-in prompt is itself marked as outdated"() {
    given:
    String code = new File('../Apps/MorningAnnouncement.groovy').text
    List<String> prompts = (code =~ /(?s)DEFAULT_[A-Z_]+_PROMPT = '''(.*?)'''/).collect { it[1] }

    expect: 'otherwise a saved current default would be removed on every run'
    prompts.size() == 4
    prompts.every { String prompt -> !app.isLegacyDefaultPrompt(prompt) && !prompt.contains('<') }
  }

  def "reset prompts button removes every saved prompt"() {
    given:
    app.app.updatedSettings.putAll([weatherStagePrompt: 'a', calendarStagePrompt: 'b', weaverStagePrompt: 'c', customInstructions: 'd'])

    when:
    app.appButtonHandler('resetPrompts')

    then:
    app.app.updatedSettings.isEmpty()
  }

  def "legacy logging bools map to #level"() {
    given:
    app.settings.putAll(legacy)

    when:
    app.migrateSettings()

    then:
    app.app.updatedSettings.logLevel == level

    where:
    legacy                                    || level
    [logEnable: false, debugLogEnable: true]  || 'off'
    [logEnable: true, debugLogEnable: true]   || 'debug'
    [logEnable: true, debugLogEnable: false]  || 'info'
  }

  def "request parameters for #model"() {
    given:
    app.settings.openRouterModel = model

    when:
    Map body = app.buildOpenRouterRequest('s', 'c', 100)

    then:
    body.containsKey('temperature') == sampling
    body.reasoning == (reasoning ? [effort: 'low'] : null)

    where:
    model                          || sampling | reasoning
    'anthropic/claude-haiku-5.5'   || false    | true
    'anthropic/claude-sonnet-5.5'  || false    | true
    'openai/gpt-6-luna'            || false    | true
    'openai/gpt-6.2-sol'           || false    | true
    'deepseek/deepseek-v4.1-flash' || true     | true
    'google/gemini-3.8-flash'      || true     | true
    'openai/gpt-4o-mini'           || true     | false
    'openai/gpt-5.6-luna'          || false    | true
  }

  def "the chain makes one call per calendar and weaves every segment"() {
    given:
    List<String> userMessages = []
    stubOpenRouter { String content ->
      userMessages << content
      "segment ${userMessages.size()}.".toString()
    }
    app.settings.openRouterApiKey = 'key'
    app.settings.calendarCount = 2
    app.settings.calendarEventsDevice = calendarDevice('Family', [event('Dinner', app.now() + 7200000L)])
    app.settings.calendarContext1 = 'Highest priority. Family plans'
    app.settings.calendarEventsDevice2 = calendarDevice('Trash', [event('Recycling', app.now() + 7200000L)])
    app.settings.weatherReportDevice = new MockDevice()
    app.settings.weatherReportDevice.currentValues.forecastSummary = 'Tuesday: Sunny.'

    when: 'the chain runs, following each scheduled stage'
    app.generateAnnouncement()
    int next = 0
    while (next < app.scheduled.size()) {
      List job = app.scheduled[next++]
      app."${job[1]}"(job[2].data)
    }

    then:
    userMessages.size() == 4
    userMessages[0].contains('ANNOUNCEMENT TIME:')
    userMessages[1].contains('ABOUT THIS CALENDAR: Highest priority. Family plans')
    userMessages[2].contains('CALENDAR NAME: Trash')
    userMessages[3].contains('CALENDAR SEGMENT (Family) [HIGHEST PRIORITY]:\nsegment 2.')
    userMessages[3].contains('CALENDAR SEGMENT (Trash):\nsegment 3.')
    app.state.lastAnnouncement.startsWith('segment 4.')
    app.state.lastAnnouncement.contains('Dinner')
    app.state.lastAnnouncement.contains('Recycling')
    new String(files['morningAnnouncement-42.txt'], 'UTF-8') == app.state.lastAnnouncement
    !app.state.containsKey('chain')
    files.keySet() == ['morningAnnouncement-42.txt'] as Set
  }

  private Map storedMemory() {
    return new JsonSlurper().parseText(new String(files[app.memoryFileName()], 'UTF-8')) as Map
  }

  private void rememberYesterday(MockDevice device, String summary, long startMillis) {
    String yesterday = app.memoryDate(app.now() - 86400000L)
    files[app.memoryFileName()] = JsonOutput.toJson([
      events: [("${device.id}|${startMillis}|${summary}".toString()): [mentioned: [yesterday]]],
      announcements: []
    ]).getBytes('UTF-8')
  }

  def "an event heard before stays a reminder when it is #daysAway days away"() {
    given:
    long morning = at('2026-12-08 05:30')
    long start = morning + daysAway * 86400000L + 7200000L
    MockDevice device = calendarDevice('Family', [event('Party', start)])
    app.settings.calendarEventsDevice = device
    rememberYesterday(device, 'Party', start)

    when:
    Map calendar = app.readCalendars(morning, app.readMemory())[0]
    String content = app.buildCalendarContent(calendar)

    then:
    content.contains('ALREADY ANNOUNCED')
    !calendar.fresh
    content.contains('Party')
    calendar.events.contains('Party')
    !calendar.events.contains('ALREADY')

    where:
    daysAway << [3, 1, 0]
  }

  def "cadence #cadence and priority #priority for a known event #days days out"() {
    given:
    long morning = at('2026-12-08 05:30')
    long start = at('2026-12-08 14:00') + days * 86400000L
    MockDevice device = calendarDevice('Family', [event('Party', start)])
    app.settings.calendarEventsDevice = device
    app.settings.calendarCadence1 = cadence
    app.settings.calendarContext1 = priority ? 'Highest priority' : ''
    Map memory = [events: [("${device.id}|${start}|Party".toString()): [mentioned: ['2026-12-07']]]]

    expect:
    !app.readCalendars(morning, memory).isEmpty() == included
    app.readCalendars(morning, [events: [:]])[0].fresh.contains('Party')

    where:
    days | cadence    | priority || included
    7    | null       | false    || true
    6    | null       | false    || false
    4    | 'daily'    | false    || true
    4    | 'standard' | false    || false
    3    | 'quiet'    | false    || false
    2    | 'quiet'    | true     || true
    2    | null       | false    || false
    1    | 'quiet'    | false    || true
    0    | 'quiet'    | false    || true
  }

  private void setOccurrence(MockDevice device, long start, Long original, String venue) {
    String json = JsonOutput.toJson([event('Practice', start)])
    device.currentValues.upcomingEventsJson = json
    device.currentValues.eventIdentityJson = JsonOutput.toJson([listHash: json.hashCode(), ids: [['team', original, venue]]])
  }

  def "a moved occurrence overrides quiet days, but another in the same series is only a reminder"() {
    given:
    long start = app.now() + 4 * 86400000L
    MockDevice device = calendarDevice('Family', [])
    app.settings.calendarEventsDevice = device
    app.settings.aiMode = 'off'
    app.settings.calendarCadence1 = 'quiet'
    setOccurrence(device, start, start, 'gym')
    app.generateScheduledAnnouncement()

    when:
    setOccurrence(device, start + 3600000L, start, 'field')
    app.generateScheduledAnnouncement()

    then:
    app.state.lastAnnouncement.contains('Rescheduled')
    app.state.lastAnnouncement.contains('Location changed')
    storedMemory().events.size() == 1
    app.readCalendars(app.now(), storedMemory()).isEmpty()

    when:
    setOccurrence(device, start + 86400000L, start + 86400000L, 'field')
    Map next = app.readCalendars(app.now(), storedMemory())[0]

    then:
    !next.fresh
    next.reminders.contains('Practice')
    !next.reminders.contains('Rescheduled')

    when: 'an identity list from a different refresh must never be applied'
    device.currentValues.upcomingEventsJson = JsonOutput.toJson([event('Other', start)])

    then:
    app.readCalendars(app.now(), storedMemory())[0].fresh.endsWith(': Other')
    !app.readCalendars(app.now(), storedMemory())[0].fresh.contains('changed')
  }

  def "cosmetic edits stay quiet and changed notes use previously delivered facts"() {
    given:
    long start = app.now() + 4 * 86400000L
    MockDevice device = linkedCalendar(['Trip': start])
    app.settings.calendarCadence1 = 'quiet'
    List requests = stubDetails()
    device.currentValues.eventInfo0Json = JsonOutput.toJson([summary: 'Trip', starts: [start], link: LINK, notes: 'Bring a lunch.'])
    app.generateScheduledAnnouncement()
    runToEnd()

    when:
    device.currentValues.eventInfo0Json = JsonOutput.toJson([summary: 'Trip', starts: [start],
      link: LINK + '?utm_source=calendar', notes: 'Bring  a lunch!'])

    then:
    app.readCalendars(app.now(), storedMemory()).isEmpty()

    when:
    requests.clear()
    device.currentValues.eventInfo0Json = JsonOutput.toJson([summary: 'Trip', starts: [start], link: LINK, notes: 'Bring a lunch and boots.'])
    app.generateScheduledAnnouncement()
    runToEnd()

    then:
    requests[0].messages[1].content.contains('ALREADY TOLD: A winter wonderland')
    requests[0].messages[1].content.contains('and boots')
    requests.any { it.messages[1].content.contains('Updated details') }
    !app.state.lastAnnouncement.contains('winter wonderland')
    !new String(files[app.memoryFileName()]).contains('Bring a lunch and boots')
  }

  def "a previously told legacy event is not a change when its UID first becomes available"() {
    given:
    long start = app.now() + 4 * 86400000L
    MockDevice device = linkedCalendar(['Practice': start])
    setOccurrence(device, start, null, 'gym')
    rememberYesterday(device, 'Practice', start)
    Map memory = storedMemory()
    String key = "${device.id}|practice|${LINK}"
    memory.details = [(key): [detail: 'Team practice.', essentials: 'Bring water.', told: app.memoryDate(app.now() - 86400000L)]]
    files[app.memoryFileName()] = JsonOutput.toJson(memory).bytes
    app.settings.calendarCadence1 = 'quiet'

    expect:
    app.readCalendars(app.now(), app.readMemory()).isEmpty()

    when: 'a daily reminder records the association without retelling the details'
    app.settings.calendarCadence1 = 'daily'
    List requests = stubDetails()
    app.generateScheduledAnnouncement()
    runToEnd()
    device.currentValues.eventInfo0Json = JsonOutput.toJson([summary: 'Practice', starts: [start], link: LINK + '?utm_source=daily'])
    Map calendar = app.readCalendars(app.now(), app.readMemory())[0]

    then:
    requests.every { !it.tools }
    calendar.reminders.contains('Practice')
    app.planDetails([calendar], app.readMemory()).isEmpty()
  }

  def "only a scheduled run is remembered"() {
    given:
    app.settings.aiMode = 'off'
    app.settings.calendarEventsDevice = calendarDevice('Family', [event('Party', app.now() + 4 * 86400000L)])

    when: 'a manual run'
    app.generateAnnouncement()

    then:
    !files.containsKey(app.memoryFileName())

    when:
    app.generateScheduledAnnouncement()

    then:
    storedMemory().events.values()*.summary == ['Party']
    storedMemory().announcements*.text == [app.state.lastAnnouncement]
  }

  def "a scheduled multi-stage run is remembered when the chain finishes"() {
    given:
    app.settings.aiMode = 'multiStage'
    app.settings.openRouterApiKey = 'key'
    app.settings.calendarEventsDevice = calendarDevice('Family', [event('Party', app.now() + 4 * 86400000L)])
    stubOpenRouter { String content -> 'spoken.' }

    when:
    app.generateScheduledAnnouncement()
    int next = 0
    while (next < app.scheduled.size()) {
      List job = app.scheduled[next++]
      app."${job[1]}"(job[2].data)
    }

    then:
    storedMemory().events.values()*.summary == ['Party']
    storedMemory().announcements*.text == [app.state.lastAnnouncement]
    app.state.lastAnnouncement.contains('Party')
  }

  def "history older than 30 days is pruned"() {
    given:
    String old = app.memoryDate(app.now() - 31 * 86400000L)
    files[app.memoryFileName()] = JsonOutput.toJson([
      events: [stale: [mentioned: [old]]], announcements: [[date: old, text: 'old']]
    ]).getBytes('UTF-8')

    when:
    app.rememberAnnouncement('new', [])

    then:
    storedMemory().events == [:]
    storedMemory().announcements*.text == ['new']
  }

  def "a damaged memory file survives generation until explicitly cleared"() {
    given:
    files[app.memoryFileName()] = 'not json'.getBytes('UTF-8')

    when:
    app.settings.aiMode = 'off'
    app.generateScheduledAnnouncement()

    then:
    app.readMemory() == null
    new String(files[app.memoryFileName()], 'UTF-8') == 'not json'
    files['morningAnnouncement-42.txt']

    when:
    app.appButtonHandler('clearMemory')

    then:
    storedMemory() == [events: [:], announcements: [], details: [:]]
  }

  def "a transient read failure does not overwrite memory with an empty history"() {
    given:
    linkedCalendar(['Trip': app.now() + 86400000L])
    files[app.memoryFileName()] = 'original'.bytes
    app.metaClass.downloadHubFile = { String name -> throw new IOException('busy') }
    List requests = stubDetails()

    when:
    app.generateScheduledAnnouncement()
    runToEnd()

    then:
    new String(files[app.memoryFileName()]) == 'original'
    requests.every { !it.tools }
    app.state.lastAnnouncement.contains('Trip')
  }

  def "scheduled speech records events only after a successful URL publication: #outcome"() {
    given:
    enableSpeech()
    app.settings.aiMode = 'off'
    app.settings.calendarEventsDevice = calendarDevice('Family', [event('Lunch', app.now() + 86400000L)])
    int calls = 0
    stubSpeech { Map body -> new byte[++calls == 1 || outcome == 'failure' ? 10 : 9000] }
    app.metaClass.setGlobalVar = { String name, Object value -> outcome != 'no variable' }

    when:
    app.generateScheduledAnnouncement()

    then:
    !files.containsKey(app.memoryFileName())

    when:
    runToEnd()

    then:
    calls == 2
    files.containsKey(app.memoryFileName()) == (outcome == 'success')
    outcome != 'success' || storedMemory().events.values()*.summary == ['Lunch']

    where:
    outcome << ['failure', 'no variable', 'success']
  }

  def "a failed text publication deletes stale text and never records it as heard"() {
    given:
    app.settings.aiMode = 'off'
    files['morningAnnouncement-42.txt'] = 'yesterday'.bytes
    app.metaClass.uploadHubFile = { String name, byte[] bytes ->
      if (name.endsWith('.txt')) { throw new IOException('full') }
      files[name] = bytes
    }

    when:
    app.generateScheduledAnnouncement()

    then:
    files.isEmpty()
  }

  def "#mode restores alerts and omitted occurrences without repeating a covered event"() {
    given:
    app.settings.aiMode = mode
    app.settings.openRouterApiKey = 'key'
    app.settings.weatherAlertsDevice = new MockDevice()
    app.settings.weatherAlertsDevice.currentValues.alertsFriendlyText = 'Winter Storm Warning until noon.'
    app.settings.calendarEventsDevice = calendarDevice('Family', [
      event('Dance Class', app.now() + 86400000L), event('Dance Class', app.now() + 172800000L),
      event('Lunch', app.now() + 86400000L)])
    stubOpenRouter { String input -> 'Tomorrow is dance class, followed by lunch.' }

    when:
    app.generateScheduledAnnouncement()
    runToEnd()

    then:
    String spoken = app.state.lastAnnouncement.toLowerCase()
    spoken.startsWith('weather alert: winter storm warning until noon.')
    spoken.count('dance class') == 2
    spoken.count('lunch') == 1
    storedMemory().events.size() == 3

    where:
    mode << ['multiStage', 'singlePass']
  }

  def "December 14 paraphrases do not trigger a second partial announcement after the sign-off"() {
    given:
    String speech = '''Good morning, it's Monday, December fourteenth.

School is closed next Monday, December twenty-first, through Wednesday, January sixth.

As for today, the Stevenson second-grade traditions poster is due. It's due today, made on the provided cardstock, with only the finished poster sent back. The toiletry drive runs through Friday. The Stevenson toiletry drive also runs on school days through January 20, so send travel-size shampoo and conditioner with your child.

Tomorrow is the Stevenson PTO Dine & Donate at Aladdin's.

On Thursday, the kindness challenge sheet is due, and there's Library Gingerbread Giants at 6 PM.

On Friday, there's the Stevenson third-grade winter party, and the Stevenson second-grade winter party at 10:15 AM. The Grandview library luminary sale also runs through Sunday.

This weekend, on Saturday and Sunday, there's COSI's Season of Celebrations and the Letters to Santa drop-off.

Have a good one.'''
    List titles = ['Stevenson second-grade traditions poster due', 'Stevenson kindness challenge sheet due',
                   'COSI Season of Celebrations', 'School closed', 'Stevenson toiletry drive',
                   'Stevenson PTO Dine & Donate at Aladdin’s', 'Library Gingerbread Giants',
                   'Stevenson third-grade winter party', 'Stevenson second-grade winter party',
                   'Grandview library luminary sale', 'Letters to Santa drop-off']
    List events = titles.collect { String title -> [summary: title, startMillis: 1L, line: "today: ${title}"] }
    List details = [
      [title: 'Stevenson toiletry drive', text: 'The Stevenson toiletry drive runs on school days through January 20, so send travel-size shampoo and conditioner with your child.'],
      [title: titles[0], text: 'The traditions poster is due Monday, made on the provided cardstock, with only the finished poster sent back.']
    ]

    expect:
    app.checkedAnnouncement(speech, [[mentions: events]], '', details) == speech
  }

  def "omitted facts and events are recovered before #closing"() {
    given:
    String opening = 'Today is the school fundraiser. Bring 5 dollars.'
    List events = [[summary: 'School fundraiser', startMillis: 1L, line: 'today: School fundraiser'],
                   [summary: 'Soccer practice', startMillis: 2L, line: 'tomorrow: Soccer practice']]
    List details = [[title: 'School fundraiser', text: 'Bring 10 dollars for the school fundraiser.']]

    expect:
    app.checkedAnnouncement(opening + separator + closing, [[mentions: events]], '', details) ==
      opening + ' tomorrow: Soccer practice. Bring 10 dollars for the school fundraiser. ' + closing

    where:
    separator | closing
    '\n\n'    | 'Have a good one.'
    ' '       | 'Enjoy your Monday!'
    ' '       | 'That wraps up the morning.'
    ' '       | "That's all for today. Have a good one!"
    ' '       | 'Have a great Tuesday! Stay warm out there.'
    ' '       | 'Enjoy your Tuesday, Mr. Smith.'
    ' '       | 'Have a good one!"'
  }

  def "expanded abbreviations, ordinals, 3-word shared prefixes, and reordered titles do not trigger extra announcements"() {
    given:
    String speech = 'Good morning, it is Tuesday, December fifteenth. ' +
      'Today is your Doctor Smith appointment, the second grade concert, the Stevenson Book Fair and Winter Party, and the third-grade math night at Stevenson. ' +
      "That's all for today. Have a good one!"
    List events = [
      [summary: 'Dr. Smith Appt', startMillis: 1L, line: 'today: Dr. Smith Appt'],
      [summary: '2nd Grade Concert', startMillis: 2L, line: 'today: 2nd Grade Concert'],
      [summary: 'Stevenson Book Fair', startMillis: 3L, line: 'today: Stevenson Book Fair'],
      [summary: 'Stevenson Winter Party', startMillis: 4L, line: 'today: Stevenson Winter Party'],
      [summary: 'Stevenson third-grade math night', startMillis: 5L, line: 'today: Stevenson third-grade math night']
    ]

    expect:
    app.checkedAnnouncement(speech, [[mentions: events]], '', []) == speech
  }

  def "generation budget includes notes fallback and speech retry and preferences preserve pending work"() {
    given:
    app.settings.stageDelaySeconds = 3
    int base = app.computeGenerationTime().maxSeconds
    app.settings.calendarDetails1 = true
    enableSpeech()

    when:
    app.configure()

    then:
    app.unschedules == ['generateScheduledAnnouncement']
    app.computeGenerationTime().maxSeconds == base + 12 * 60 + 6 * 3 + 2 * 60 + 11
  }

  def "speech is saved as an MP3 and its URL published"() {
    given:
    enableSpeech()
    Map request = null
    stubSpeech { Map body ->
      request = body
      new byte[9000]
    }

    when:
    app.generateSpeech([runId: 'run', text: 'Good morning', attempt: 1])

    then:
    request == [model: 'microsoft/mai-voice-2.1', voice: 'en-US-Harper:MAI-Voice-2.1', input: 'Good morning', response_format: 'mp3']
    files['morningAnnouncement-42.mp3'].length == 9000
    variables.audioUrl.startsWith('http://192.0.2.10/local/morningAnnouncement-42.mp3?v=')
    app.state.audioUrl == variables.audioUrl
  }

  def "pronunciations change only whole words in what is sent to the voice"() {
    given:
    enableSpeech()
    app.settings.pronunciations = rules
    Map request = null
    stubSpeech { Map body ->
      request = body
      new byte[9000]
    }

    when:
    app.generateSpeech([runId: 'run', text: "Visit COSI, cosi's trees and the cosine lab.", attempt: 1])

    then:
    request.input == spoken

    where:
    rules                                   || spoken
    null                                    || "Visit Co-sigh, Co-sigh's trees and the cosine lab."
    'COSI = Koh-sigh\nbad line\nlab = $5'  || "Visit Koh-sigh, Koh-sigh's trees and the cosine \$5."
    ''                                      || "Visit COSI, cosi's trees and the cosine lab."
  }

  def "a new run removes the old audio before generating, so nothing stale can play"() {
    given:
    enableSpeech()
    app.settings.aiMode = 'off'
    files['morningAnnouncement-42.mp3'] = new byte[9000]
    app.state.audioUrl = 'http://old'
    variables.audioUrl = 'http://old'

    when:
    app.generateAnnouncement()

    then:
    !files.containsKey('morningAnnouncement-42.mp3')
    variables.audioUrl == ''
    app.scheduled*.getAt(1) == ['generateSpeech']
    app.scheduled[0][2].data.text == app.state.lastAnnouncement
    app.scheduled[0][2].data.runId == app.atomicState.activeRunId
  }

  def "failed speech retries once and publishes nothing"() {
    given:
    enableSpeech()
    stubSpeech { Map body -> new byte[10] }

    when:
    app.generateSpeech([runId: 'run', text: 'x', attempt: 1])

    then:
    app.scheduled*.getAt(1) == ['generateSpeech']
    app.scheduled[0][2].data.attempt == 2

    when:
    app.scheduled.clear()
    app.generateSpeech([runId: 'run', text: 'x', attempt: 2])

    then:
    app.scheduled.isEmpty()
    files.isEmpty()
    variables.isEmpty()
  }

  def "speech from a superseded run is discarded"() {
    given:
    enableSpeech()
    stubSpeech { Map body ->
      app.atomicState.activeRunId = 'newer'
      new byte[9000]
    }

    when:
    app.generateSpeech([runId: 'run', text: 'x', attempt: 1])

    then:
    files.isEmpty()
    variables.isEmpty()
  }

  def "a voice from another model falls back to the selected model's default"() {
    given:
    app.settings.ttsModel = 'x-ai/grok-voice-tts-1.0'
    app.settings.ttsVoice = 'en-US-Harper:MAI-Voice-2.1'

    expect:
    app.resolveTtsVoice() == 'eve'
  }

  def "every speech model offers voices"() {
    expect:
    ['microsoft/mai-voice-2.1', 'elevenlabs/eleven-v4-turbo', 'elevenlabs/eleven-v4', 'x-ai/grok-voice-tts-1.0'].every { String model ->
      app.settings.ttsModel = model
      app.availableVoices() && app.resolveTtsVoice() == app.availableVoices()[0]
    }
  }

  def "no static field refers to another, which the hub rejects but plain Groovy allows"() {
    given:
    String code = new File('../Apps/MorningAnnouncement.groovy').text.replaceAll(/(?s)'''.*?'''/, "''")
    List<String> names = (code =~ /(?m)^@Field static final [\w<>, ]+ ([A-Z0-9_]+) =/).collect { it[1] }
    List<String> offenders = []
    names.each { String name ->
      // The initializer runs to the next blank line, comment or declaration.
      String initializer = (code =~ /(?s) ${name} =(.*?)(?=\n\s*\n|\n\/\/|\n@Field|\n\/\*)/)[0][1]
      offenders.addAll(names.findAll { it != name && initializer =~ /\b${it}\b/ }.collect { "${name} -> ${it}".toString() })
    }

    expect:
    names.size() > 10
    offenders == []
  }

  def "turning speech off removes the audio"() {
    given:
    files['morningAnnouncement-42.mp3'] = new byte[9000]
    app.state.audioUrl = 'http://old'
    app.settings.enableSpeech = false

    when:
    app.configure()

    then:
    files.isEmpty()
    variables.morningAnnouncementUrl == ''
  }

  private static final String LINK = 'https://example.org/season'

  private MockDevice linkedCalendar(Map<String, Long> events) {
    MockDevice device = calendarDevice('Community', events.collect { String title, Long start -> event(title, start) })
    events.keySet().toList().eachWithIndex { String title, int i ->
      device.currentValues["eventInfo${i}Json".toString()] = JsonOutput.toJson([summary: title, link: LINK, notes: '', starts: [events[title]]])
    }
    app.settings.calendarEventsDevice = device
    app.settings.calendarDetails1 = true
    app.settings.aiMode = 'multiStage'
    app.settings.openRouterApiKey = 'key'
    return device
  }

  /** Answers page reads and ordinary calls; returns the request bodies sent. */
  private List<Map> stubDetails(int pagesRead = 1) {
    List<Map> requests = []
    app.metaClass.httpPost = { Map params, Closure handler ->
      Map body = new JsonSlurper().parseText(params.body as String) as Map
      requests << body
      String text = body.messages[0].content.startsWith('You describe one event') ? 'DETAIL: A winter wonderland with a yeti.\nESSENTIALS: Noon to three at the museum.' : 'spoken.'
      handler.call([status: 200, data: [
        usage: body.tools ? [server_tool_use_details: [tool_calls_executed: pagesRead]] : [:],
        choices: [[finish_reason: 'stop', message: [content: text]]]
      ]])
    }
    return requests
  }

  private void runToEnd() {
    int next = 0
    while (next < app.scheduled.size()) {
      List job = app.scheduled[next++]
      app."${job[1]}"(job[2].data)
    }
    app.scheduled.clear()
  }

  def "event prompts shorten clear times but retain ambiguous AM or PM in #mode"() {
    given:
    linkedCalendar(['School pickup': app.now() + 86400000L])
    app.settings.aiMode = mode
    List<Map> requests = stubDetails()

    when:
    app.generateAnnouncement()
    runToEnd()

    then:
    List prompts = requests.collect { it.messages[0].content }.findAll { !it.startsWith('You write the weather') }
    prompts.size() == count
    prompts.every { it.contains('9 to 6') && it.contains('school at 3:30') && it.contains('paperwork at 8 PM') }

    where:
    mode         | count
    'multiStage' | 3
    'singlePass' | 2
  }

  def "a linked event is read once, described, and remembered as told"() {
    given:
    linkedCalendar(['Season of Celebrations': app.now() + 3 * 86400000L])
    List<Map> requests = stubDetails()

    when:
    app.generateScheduledAnnouncement()
    runToEnd()

    then:
    requests[0].tools[0].type == 'openrouter:web_fetch'
    requests[0].tools[0].parameters.engine == 'openrouter'
    requests[0].tools[0].parameters.allowed_domains == ['example.org', 'www.example.org']
    and: 'only the weaver gets the details, to blend in; nothing is appended'
    String weaver = requests.last().messages[1].content
    weaver.contains('EVENT DETAILS (work each into the sentence')
    weaver.contains('- Season of Celebrations: A winter wonderland with a yeti.')
    requests[1..-2].every { !it.messages[1].content.contains('winter wonderland') }
    app.state.lastAnnouncement.contains('Season of Celebrations')
    app.state.lastAnnouncement.contains('winter wonderland')
    Map entry = storedMemory().details.values().first()
    entry.told == app.memoryDate(app.now())
    !app.state.containsKey('prep')

    when: 'another run reads the actual file written earlier today'
    requests.clear()
    app.generateAnnouncement()
    runToEnd()

    then:
    requests.any { it.messages[1].content.contains('ALREADY ANNOUNCED') }
    requests.every { !it.tools && !it.messages[1].content.contains('winter wonderland') }
  }

  def "a manual run saves the description but does not mark it as told"() {
    given:
    linkedCalendar(['Season': app.now() + 3 * 86400000L])
    stubDetails()

    when:
    app.generateAnnouncement()
    runToEnd()

    then:
    storedMemory().details.values().first().detail
    storedMemory().details.values().first().told == null
  }

  def "an event already described gets #expected when it is #daysAway days away"() {
    given:
    long start = app.now() + daysAway * 86400000L + 600000L
    MockDevice device = linkedCalendar(['Season': start])
    files[app.memoryFileName()] = JsonOutput.toJson([details: [("${device.id}|season|${LINK}".toString()): [
      detail: 'Long story', essentials: 'Noon at the museum', told: app.memoryDate(app.now() - 86400000L), seen: app.memoryDate(app.now())
    ]]]).getBytes('UTF-8')
    List<Map> requests = stubDetails()

    when:
    app.generateAnnouncement()
    runToEnd()
    String sent = requests*.messages*.getAt(1)*.content.join('\n')

    then: 'the page is never read again and the full story is not repeated'
    requests.every { !it.tools }
    !sent.contains('Long story')
    sent.contains('Noon at the museum') == (expected == 'a recap')

    where:
    daysAway | expected
    0        | 'a recap'
    3        | 'nothing extra'
  }

  def "events with nothing to tell do not block later ones, and three descriptions are the limit"() {
    given:
    long day = 86400000L
    linkedCalendar((1..6).collectEntries { ["Event ${it}".toString(), app.now() + (it + 1) * day] })
    List<String> asked = []
    app.metaClass.httpPost = { Map params, Closure handler ->
      Map body = new JsonSlurper().parseText(params.body as String) as Map
      String text = 'spoken'
      if (body.messages[0].content.startsWith('You describe one event')) {
        asked << body.messages[1].content.readLines()[0]
        text = asked.size() <= 2 ? 'NO_DETAILS' : 'DETAIL: Fun.\nESSENTIALS: Go.'
      }
      handler.call([status: 200, data: [usage: [server_tool_use_details: [tool_calls_executed: 1]],
        choices: [[message: [content: text]]]]])
    }

    when:
    app.generateScheduledAnnouncement()
    runToEnd()

    then:
    asked == (1..5).collect { "EVENT: Event ${it}".toString() }
    storedMemory().details.size() == 3
  }

  def "details are not lost when the weaver fails"() {
    given:
    linkedCalendar(['Season': app.now() + 3 * 86400000L])
    app.metaClass.httpPost = { Map params, Closure handler ->
      Map body = new JsonSlurper().parseText(params.body as String) as Map
      String text = body.messages[0].content.startsWith('You describe one event') ? 'DETAIL: Open noon to three.\nESSENTIALS: Noon.' :
        (body.messages[1].content.contains('SEGMENT') ? '' : 'segment.')
      handler.call([status: 200, data: [usage: [server_tool_use_details: [tool_calls_executed: 1]],
        choices: [[message: [content: text]]]]])
    }

    when:
    app.generateAnnouncement()
    runToEnd()

    then:
    app.state.lastAnnouncement.contains('segment. Open noon to three.')
    app.state.lastAnnouncement.count('Open noon to three.') == 1
  }

  def "entries sharing a title and start get no details, since they cannot be told apart"() {
    given:
    long start = app.now() + 3 * 86400000L
    MockDevice device = linkedCalendar(['Practice': start])
    device.currentValues.upcomingEventsJson = JsonOutput.toJson([event('Practice', start), event('Practice', start)])

    expect:
    app.readCalendars(app.now(), [events: [:]])[0].linked == []
  }

  def "same title and link count as one event"() {
    given:
    long day = 86400000L
    linkedCalendar([A: app.now() + 2 * day, B: app.now() + 3 * day, C: app.now() + 4 * day, D: app.now() + 5 * day])
    Map calendar = app.readCalendars(app.now(), [events: [:]])[0]

    expect:
    app.planDetails([calendar], [details: [:]])*.summary == ['A', 'B', 'C', 'D']
    app.planDetails([calendar, calendar], [details: [:]]).size() == 4
  }

  def "an answer given without reading the page is discarded"() {
    given:
    linkedCalendar(['Season': app.now() + 3 * 86400000L])
    List<Map> requests = stubDetails(0)

    when:
    app.generateScheduledAnnouncement()
    runToEnd()

    then:
    requests.every { !it.messages[1].content.contains('winter wonderland') }
    storedMemory().details == [:]
    app.state.lastAnnouncement.contains('Season')
  }

  def "an event with only notes is described from them, without reading any page"() {
    given:
    long start = app.now() + 3 * 86400000L
    MockDevice device = linkedCalendar(['Potluck': start])
    device.currentValues.eventInfo0Json = JsonOutput.toJson([summary: 'Potluck', link: null, notes: 'Bring a dish to share', starts: [start]])
    List<Map> requests = stubDetails()
    app.metaClass.httpPost = { Map params, Closure handler ->
      Map body = new JsonSlurper().parseText(params.body as String) as Map
      requests << body
      handler.call([status: 200, data: [choices: [[message: [
        content: requests.size() == 1 ? 'DETAIL: A shared dinner.\nESSENTIALS: Bring a dish.' : 'spoken.']]]]])
    }

    when:
    app.generateScheduledAnnouncement()
    runToEnd()

    then:
    !requests[0].tools
    requests[0].messages[1].content == 'EVENT: Potluck\nNOTES: Bring a dish to share'
    storedMemory().details.values().first().detail == 'A shared dinner.'
  }

  def "an unreadable page falls back to the event's notes"() {
    given:
    long start = app.now() + 3 * 86400000L
    MockDevice device = linkedCalendar(['Potluck': start])
    device.currentValues.eventInfo0Json = JsonOutput.toJson([summary: 'Potluck', link: LINK, notes: 'Bring a dish to share', starts: [start]])
    List<Map> requests = stubDetails(0)

    when:
    app.generateScheduledAnnouncement()
    runToEnd()

    then:
    requests[0].tools
    !requests[1].tools
    requests[1].messages[1].content.contains('NOTES: Bring a dish to share')
    !requests[1].messages[1].content.contains('URL:')
    storedMemory().details.values().first().detail
  }

  def "notes and links are ignored unless the calendar is switched on"() {
    given:
    linkedCalendar(['Season': app.now() + 3 * 86400000L])
    app.settings.calendarDetails1 = false
    List<Map> requests = stubDetails()

    when:
    app.generateAnnouncement()
    runToEnd()

    then:
    requests.every { !it.tools }
  }

  def "link host for #link is #host"() {
    expect:
    app.linkHost(link) == host

    where:
    link                              || host
    'https://cosi.org/season?x=1'     || 'cosi.org'
    'http://WWW.Example.org:80/a'     || 'www.example.org'
    'webcal://example.org/a'          || null
    'https://user:pw@example.org/'    || null
  }

  def "Generate Now stays on the page and shows progress, then the result"() {
    given:
    app.settings.aiMode = 'off'

    when:
    app.appButtonHandler('generateNow')

    then:
    app.scheduled*.getAt(1) == ['generateAnnouncement']
    app.processServerSideRender([name: 'generation']) == '<i>Generation in progress...</i>'

    when:
    app.scheduled.clear()
    app.generateAnnouncement()

    then:
    app.scheduled*.getAt(1) == ['refreshGenerationDisplay']
    app.processServerSideRender([name: 'generation']).contains('Last Announcement:')

    when:
    app.refreshGenerationDisplay()

    then:
    app.app.events == [[name: 'generation', value: 'updated', isStateChange: true]]
  }

  def "the announcement shown on the page is escaped"() {
    given:
    app.state.lastAnnouncement = '<script>x</script> & more'

    expect:
    app.renderGeneration().contains('&lt;script&gt;x&lt;/script&gt; &amp; more')
  }

  def "a long announcement is saved in full to the text file"() {
    given:
    app.atomicState.activeRunId = 'run'
    String text = 'A long sentence. ' * 200

    when:
    app.storeAnnouncement('run', text, null)

    then:
    new String(files['morningAnnouncement-42.txt'], 'UTF-8') == text
    variables.isEmpty()
  }

  def "a file that cannot be written does not stop speech"() {
    given:
    enableSpeech()
    app.metaClass.uploadHubFile = { String name, byte[] bytes -> throw new IOException('full') }

    when:
    app.storeAnnouncement('run', 'Good morning.', null)

    then:
    app.state.lastAnnouncement == 'Good morning.'
    app.scheduled*.getAt(1) == ['generateSpeech']
  }

  def "the old text variable is emptied and its setting removed"() {
    given:
    app.settings.globalVariableName = 'morningAnnouncement'
    app.app.updatedSettings.globalVariableName = 'morningAnnouncement'

    when:
    app.migrateSettings()

    then:
    variables == [morningAnnouncement: '']
    !app.app.updatedSettings.containsKey('globalVariableName')
  }

  def "a reply cut off with finish_reason #reason and text '#text' is never published"() {
    given:
    app.settings.aiMode = 'multiStage'
    app.settings.openRouterApiKey = 'key'
    app.settings.calendarEventsDevice = calendarDevice('Family', [event('Party', app.now() + 7200000L)])
    app.metaClass.httpPost = { Map params, Closure handler ->
      Map body = new JsonSlurper().parseText(params.body as String) as Map
      boolean weaver = body.messages[1].content.contains('SEGMENT')
      handler.call([status: 200, data: [choices: [[finish_reason: weaver ? reason : 'stop',
        message: [content: weaver ? text : 'Party today.']]]]])
    }

    when:
    app.generateAnnouncement()
    runToEnd()

    then: 'the complete segments are used instead'
    app.state.lastAnnouncement.endsWith('Party today.')
    !app.state.lastAnnouncement.contains('10 AM to 5')

    where:
    reason   | text
    'length' | 'Open Saturday 10 AM to 5 PM.'
    'stop'   | 'Open Saturday 10 AM to 5'
  }

  def "the daily schedule uses the recording handler"() {
    given:
    app.settings.enableSchedule = true
    app.settings.scheduledTime = '2026-12-08T05:30:00.000-0500'

    when:
    app.initialize()

    then:
    app.cronSchedules*.getAt(1) == ['generateScheduledAnnouncement']
  }

  def "an alert survives when the weather stage fails"() {
    given:
    app.settings.openRouterApiKey = 'key'
    app.settings.weatherReportDevice = new MockDevice()
    app.settings.weatherReportDevice.currentValues.forecastSummary = 'Snow.'
    app.settings.weatherAlertsDevice = new MockDevice()
    app.settings.weatherAlertsDevice.currentValues.alertsFriendlyText = 'Winter Storm Warning'
    app.settings.calendarEventsDevice = calendarDevice('Family', [event('Party', app.now() + 7200000L)])
    String weaverInput = null
    stubOpenRouter { String content ->
      if (content.startsWith('ANNOUNCEMENT TIME')) { return '' }
      if (content.startsWith('TODAY IS') && content.contains('SEGMENT')) {
        weaverInput = content
        return ''
      }
      'calendar segment.'
    }

    when: 'both the weather stage and the weaver fail every attempt'
    app.generateAnnouncement()
    int next = 0
    while (next < app.scheduled.size()) {
      List job = app.scheduled[next++]
      app."${job[1]}"(job[2].data)
    }

    then:
    weaverInput.contains('Snow.')
    !weaverInput.contains('Winter Storm Warning')
    app.state.lastAnnouncement.count('Winter Storm Warning') == 1
    app.state.lastAnnouncement.contains('calendar segment')
  }

  def "superseded single pass cannot schedule speech under a newer run id"() {
    given:
    enableSpeech()
    app.settings.aiMode = 'singlePass'
    stubOpenRouter { String input ->
      app.atomicState.activeRunId = 'new'
      'stale.'
    }

    when:
    app.generateScheduledAnnouncement()

    then:
    files.isEmpty()
    app.scheduled.isEmpty()
    !app.state.lastAnnouncement
  }

  def "a stage from a superseded run does nothing"() {
    given:
    app.state.chain = [runId: 'old', attempts: [:], failures: [], calendarSummaries: []]
    app.atomicState.activeRunId = 'new'

    when:
    app.runStageWeaver([runId: 'old'])

    then:
    app.state.chain.runId == 'old'
    app.state.lastAnnouncement == null
    app.scheduled.isEmpty()
  }

  def "a result that arrives after a newer run started is discarded"() {
    given:
    app.settings.openRouterApiKey = 'key'
    app.atomicState.activeRunId = 'old'
    app.state.chain = [runId: 'old', weatherSummary: 'Sunny', attempts: [weaver: 0], failures: [], calendarSummaries: []]
    int calls = 0
    stubOpenRouter { String content ->
      calls++
      app.atomicState.activeRunId = 'new'
      'stale'
    }

    when:
    app.runStageWeaver([runId: 'old'])

    then:
    calls == 1
    app.state.lastAnnouncement == null
    app.state.containsKey('chain')
    app.scheduled.isEmpty()
  }

  def "the generate webhook acknowledges a multi-stage run without waiting"() {
    given:
    app.settings.aiMode = 'multiStage'
    app.settings.openRouterApiKey = 'key'
    app.metaClass.render = { Map args -> args }

    when:
    Map response = app.generateWebhook()

    then:
    response.status == 202
    app.scheduled*.getAt(1) == ['generateAnnouncement']
  }
}
