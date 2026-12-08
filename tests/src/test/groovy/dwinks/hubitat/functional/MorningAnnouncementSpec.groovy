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
      if (!files.containsKey(name)) { throw new IOException("missing ${name}") }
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
    '2026-12-08 23:59' || 'today'
    '2026-12-09 00:00' || 'tomorrow'
    '2026-12-12 08:00' || 'this Saturday'
    '2026-12-15 08:00' || 'next Tuesday'
    '2026-12-23 08:00' || 'on Wednesday, December 23'
  }

  def "day phrases are stable across a DST change"() {
    expect:
    app.relativeDayPhrase(at('2027-03-13 23:30'), at('2027-03-14 23:30'), ZONE) == 'tomorrow'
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
      'today: All day today',
      'today at 3:00 PM: Dentist',
      'this Saturday at 2:00 PM: Later'
    ]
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
      "segment ${userMessages.size()}".toString()
    }
    app.settings.openRouterApiKey = 'key'
    app.settings.calendarCount = 2
    app.settings.calendarEventsDevice = calendarDevice('Family', [event('Dinner', app.now() + 7200000L)])
    app.settings.calendarContext1 = 'Family plans'
    app.settings.calendarEventsDevice2 = calendarDevice('Trash', [event('Recycling', app.now() + 7200000L)])
    String stored = null
    app.metaClass.setGlobalVar = { String name, Object value -> stored = value }
    app.settings.globalVariableName = 'announcement'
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
    userMessages[1].contains('ABOUT THIS CALENDAR: Family plans')
    userMessages[2].contains('CALENDAR NAME: Trash')
    userMessages[3].contains('CALENDAR SEGMENT (Family):\nsegment 2')
    userMessages[3].contains('CALENDAR SEGMENT (Trash):\nsegment 3')
    app.state.lastAnnouncement == 'segment 4'
    stored == 'segment 4'
    !app.state.containsKey('chain')
    files.isEmpty()
  }

  private Map storedMemory() {
    return new JsonSlurper().parseText(new String(files.values().first(), 'UTF-8')) as Map
  }

  private void rememberYesterday(MockDevice device, String summary, long startMillis) {
    String yesterday = app.memoryDate(app.now() - 86400000L)
    files[app.memoryFileName()] = JsonOutput.toJson([
      events: [("${device.id}|${startMillis}|${summary}".toString()): [mentioned: [yesterday]]],
      announcements: []
    ]).getBytes('UTF-8')
  }

  def "an event heard before is a reminder only when it is #daysAway days away: #reminder"() {
    given:
    long start = app.now() + daysAway * 86400000L + 7200000L
    MockDevice device = calendarDevice('Family', [event('Party', start)])
    app.settings.calendarEventsDevice = device
    rememberYesterday(device, 'Party', start)

    when:
    Map calendar = app.readCalendars(app.now(), app.loadMemory())[0]
    String content = app.buildCalendarContent(calendar)

    then:
    content.contains('ALREADY ANNOUNCED') == reminder
    content.contains('Party')
    calendar.events.contains('Party')
    !calendar.events.contains('ALREADY')

    where:
    daysAway || reminder
    4        || true
    0        || false
  }

  def "only a scheduled run is remembered"() {
    given:
    app.settings.aiMode = 'off'
    app.settings.calendarEventsDevice = calendarDevice('Family', [event('Party', app.now() + 4 * 86400000L)])

    when: 'a manual run'
    app.generateAnnouncement()

    then:
    files.isEmpty()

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
    stubOpenRouter { String content -> 'spoken' }

    when:
    app.generateScheduledAnnouncement()
    int next = 0
    while (next < app.scheduled.size()) {
      List job = app.scheduled[next++]
      app."${job[1]}"(job[2].data)
    }

    then:
    storedMemory().events.values()*.summary == ['Party']
    storedMemory().announcements*.text == ['spoken']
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

  def "a damaged memory file is ignored and clearing empties it"() {
    given:
    files[app.memoryFileName()] = 'not json'.getBytes('UTF-8')

    expect:
    app.loadMemory() == [events: [:], announcements: []]

    when:
    app.appButtonHandler('clearMemory')

    then:
    storedMemory() == [events: [:], announcements: []]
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
      'calendar segment'
    }

    when: 'both the weather stage and the weaver fail every attempt'
    app.generateAnnouncement()
    int next = 0
    while (next < app.scheduled.size()) {
      List job = app.scheduled[next++]
      app."${job[1]}"(job[2].data)
    }

    then:
    weaverInput.contains('Winter Storm Warning')
    app.state.lastAnnouncement.contains('Winter Storm Warning')
    app.state.lastAnnouncement.contains('calendar segment')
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
