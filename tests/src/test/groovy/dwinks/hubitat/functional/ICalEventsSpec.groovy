package dwinks.hubitat.functional

import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.ScriptLoader
import groovy.json.JsonSlurper
import hubitat.scheduling.AsyncResponse
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import spock.lang.Specification

class ICalEventsSpec extends Specification {

  HubitatScriptHarness driver

  def setup() {
    driver = ScriptLoader.load(new File('../Drivers/calendar/iCal.groovy'))
  }

  private static final ZoneId ZONE = ZoneId.of('America/New_York')

  private static ZonedDateTime at(String local) {
    return ZonedDateTime.of(java.time.LocalDateTime.parse(local), ZONE)
  }

  def "#rule from #start has an occurrence on #date: #expected"() {
    given:
    Map parts = rule.split(';').collectEntries { it.split('=') as List }

    expect:
    driver.matchesRecurrence(at("${date}T09:00"), at("${start}T09:00"), parts) == expected

    where: '2026-12-01 is a Tuesday'
    rule                                      | start        | date         || expected
    'FREQ=WEEKLY;BYDAY=TU,TH'                 | '2026-12-01' | '2026-12-10' || true
    'FREQ=WEEKLY;BYDAY=TU,TH'                 | '2026-12-01' | '2026-12-09' || false
    'FREQ=WEEKLY;INTERVAL=2'                  | '2026-12-01' | '2026-12-15' || true
    'FREQ=WEEKLY;INTERVAL=2'                  | '2026-12-01' | '2026-12-08' || false
    'FREQ=DAILY;INTERVAL=3'                   | '2026-12-01' | '2026-12-07' || true
    'FREQ=MONTHLY;BYDAY=2TU'                  | '2026-11-10' | '2026-12-08' || true
    'FREQ=MONTHLY;BYDAY=2TU'                  | '2026-11-10' | '2026-12-15' || false
    'FREQ=MONTHLY;BYDAY=-1FR'                 | '2026-11-27' | '2026-12-25' || true
    'FREQ=MONTHLY;BYDAY=TU;BYSETPOS=3'        | '2026-11-17' | '2026-12-15' || true
    'FREQ=MONTHLY;BYMONTHDAY=-1'              | '2026-11-30' | '2026-12-31' || true
    'FREQ=MONTHLY'                            | '2026-01-31' | '2026-02-28' || false
    'FREQ=YEARLY'                             | '2020-12-08' | '2026-12-08' || true
    'FREQ=YEARLY'                             | '2020-12-08' | '2026-11-08' || false
    'FREQ=YEARLY;BYMONTH=11;BYDAY=4TH'        | '2020-11-26' | '2026-11-26' || true
  }

  def "next occurrence honors interval, count, until and removed dates"() {
    given: 'a weekly series that began three weeks ago at the same time as tomorrow'
    ZonedDateTime tomorrow = ZonedDateTime.now(ZONE).plusDays(1).withHour(9).withMinute(0).withSecond(0).withNano(0)
    ZonedDateTime start = tomorrow.minusWeeks(3)
    DateTimeFormatter day = DateTimeFormatter.BASIC_ISO_DATE

    expect:
    driver.calculateNextRecurrence(start, 'FREQ=WEEKLY', [], 14) == tomorrow
    driver.calculateNextRecurrence(start, 'FREQ=WEEKLY;COUNT=4', [], 14) == tomorrow
    driver.calculateNextRecurrence(start, 'FREQ=WEEKLY;COUNT=3', [], 14) == null
    driver.calculateNextRecurrence(start, "FREQ=WEEKLY;UNTIL=${tomorrow.minusDays(2).toLocalDate().toString().replace('-', '')}", [], 14) == null
    driver.calculateNextRecurrence(start, 'FREQ=WEEKLY', [tomorrow.toInstant().toEpochMilli()], 14) == tomorrow.plusWeeks(1)
  }

  def "reads UTC, floating and repeating events, and drops cancelled or moved occurrences"() {
    given:
    DateTimeFormatter local = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
    ZonedDateTime tomorrow = ZonedDateTime.now(ZONE).plusDays(1).withHour(12).withMinute(0).withSecond(0).withNano(0)
    ZonedDateTime lastWeek = tomorrow.minusWeeks(1)
    String utc = tomorrow.withZoneSameInstant(ZoneId.of('UTC')).format(local) + 'Z'
    Closure event = { List<String> lines -> (['BEGIN:VEVENT'] + lines + ['END:VEVENT']).join('\r\n') }
    String ics = [
      'BEGIN:VCALENDAR',
      event(['UID:utc', 'SUMMARY:UTC event', "DTSTART:${utc}"]),
      event(['UID:floating', 'SUMMARY:Floating ', ' event', "DTSTART:${tomorrow.plusHours(1).format(local)}"]),
      event(['UID:series', 'SUMMARY:Weekly', "DTSTART;TZID=America/New_York:${lastWeek.plusHours(2).format(local)}",
             'RRULE:FREQ=WEEKLY;INTERVAL=1', 'BEGIN:VALARM', 'UID:alarm', 'DESCRIPTION:Reminder', 'END:VALARM']),
      event(['UID:series', 'SUMMARY:Weekly moved', "RECURRENCE-ID;TZID=America/New_York:${tomorrow.plusHours(2).format(local)}",
             "DTSTART;TZID=America/New_York:${tomorrow.plusHours(3).format(local)}"]),
      event(['UID:skipped', 'SUMMARY:Skipped', "DTSTART;TZID=America/New_York:${lastWeek.format(local)}",
             'RRULE:FREQ=WEEKLY;COUNT=2', "EXDATE;TZID=America/New_York:${tomorrow.format(local)}"]),
      event(['UID:gone', 'SUMMARY:Cancelled', 'STATUS:CANCELLED', "DTSTART:${utc}"]),
      'END:VCALENDAR'
    ].join('\r\n')

    when:
    driver.processCalendarData(new AsyncResponse(data: ics), null,
      [eventLookAheadDays: 14, numberOfEventsToShow: 1, alertWindowDays: 1] as LinkedHashMap)
    List listed = new JsonSlurper().parseText(driver.events.find { it.name == 'upcomingEventsJson' }.value as String) as List

    then: 'the replaced occurrence is gone and the series resumes the following week'
    listed*.summary == ['UTC event', 'Floating event', 'Weekly moved', 'Weekly']
    listed*.startMillis == [tomorrow, tomorrow.plusHours(1), tomorrow.plusHours(3), tomorrow.plusWeeks(1).plusHours(2)]
      .collect { it.toInstant().toEpochMilli() }
    listed*.allDay == [false, false, false, false]
    Map identities = new JsonSlurper().parseText(driver.events.find { it.name == 'eventIdentityJson' }.value as String)
    identities.ids[2][0] == identities.ids[3][0]
    identities.ids[2][1] == tomorrow.plusHours(2).toInstant().toEpochMilli()
    identities.ids[3][1] == listed[3].startMillis
    identities.ids[0][1] == null
  }

  def "stable identities do not displace listed events or send raw UIDs and venues"() {
    given:
    List events = (1..32).collect { int i ->
      [summary: 'Trip', uid: "private-${i}@home", location: 'Private address', startMillis: 1000000000000L + i]
    }
    String list = driver.buildUpcomingEventsJson(events)
    String json = driver.buildEventIdentityJson(events, list)
    Map identity = new JsonSlurper().parseText(json)

    expect:
    json.length() <= 1024
    !json.contains('private-')
    !json.contains('Private address')
    identity.listHash == list.hashCode()
    identity.ids.size() == new JsonSlurper().parseText(list).size()
    identity.ids[0][0] != identity.ids[1][0]
  }

  def "imports AsyncResponse itself, which the hub requires and the test loader would hide"() {
    expect:
    new File('../Drivers/calendar/iCal.groovy').readLines().any { it.startsWith('import hubitat.scheduling.AsyncResponse') }
  }

  def "#method fetches the calendar and reschedules"() {
    given:
    driver.settings.iCalUri = 'http://192.0.2.1/calendar.ics'
    driver.settings.refreshIntervalMinutes = 60
    driver.binding.setVariable('iCalUri', driver.settings.iCalUri)
    driver.binding.setVariable('refresh', 'refresh')
    driver.metaClass.schedule = { String cron, Object handler -> driver.cronSchedules << [cron, handler] }

    when:
    driver."${method}"()

    then:
    driver.asyncCalls*.cb == ['handleCalendarDataResponse']
    driver.cronSchedules.size() == 1

    where:
    method << ['installed', 'updated']
  }

  def "publishes each event's notes and link, from the URL field or else the notes"() {
    given:
    DateTimeFormatter local = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
    String start = "DTSTART:${ZonedDateTime.now(ZONE).plusDays(1).format(local)}"
    Closure event = { List<String> lines -> (['BEGIN:VEVENT', start] + lines + ['END:VEVENT']).join('\r\n') }
    String ics = [
      event(['SUMMARY:Field', 'URL;VALUE=URI:https://example.org/season?a=1', 'DESCRIPTION:https://other.example/x']),
      event(['SUMMARY:Both', 'DESCRIPTION:Bring a warm coat: https://example.org/notes.\\nDoors at six']),
      event(['SUMMARY:Notes', 'DESCRIPTION:' + 'Potluck dinner in the gym. ' * 100]),
      event(['SUMMARY:Short', 'DESCRIPTION:Room 4'])
    ].join('\r\n')

    when:
    driver.processCalendarData(new AsyncResponse(data: ics), null,
      [eventLookAheadDays: 14, numberOfEventsToShow: 1, alertWindowDays: 1] as LinkedHashMap)
    List<String> values = driver.events.findAll { it.name.startsWith('eventInfo') }*.value
    List<Map> infos = values.collect { new JsonSlurper().parseText(it) as Map }

    then:
    driver.events.findAll { it.name.startsWith('eventInfo') }*.name == ['eventInfo0Json', 'eventInfo1Json', 'eventInfo2Json']
    infos*.summary == ['Field', 'Both', 'Notes']
    infos[0].subMap(['summary', 'link', 'notes']) == [summary: 'Field', link: 'https://example.org/season?a=1', notes: '']
    infos[1].link == 'https://example.org/notes'
    infos[1].notes == 'Bring a warm coat: Doors at six'
    infos[2].link == null
    values.every { it.length() <= 1024 }
    infos[2].notes.length() > 900
  }

  def "same-titled events keep their own notes"() {
    when:
    List<Map> infos = driver.buildEventInfoJson([
      [summary: 'Practice', startMillis: 1L],
      [summary: 'Practice', startMillis: 2L, description: 'At the north field this week'],
      [summary: 'Practice', startMillis: 3L, description: 'In the gym because of snow'],
      [summary: 'Practice', startMillis: 4L, description: 'At the north field this week']
    ]).collect { new JsonSlurper().parseText(it) as Map }

    then:
    infos*.starts == [[2, 4], [3]]
  }

  def "keeps multi-day events listed until their last day without changing the next-event attributes"() {
    given:
    DateTimeFormatter date = DateTimeFormatter.ofPattern('yyyyMMdd')
    DateTimeFormatter local = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
    ZonedDateTime today = ZonedDateTime.now(ZONE).withHour(0).withMinute(0).withSecond(0).withNano(0)
    Closure allDay = { String title, int from, int to, List<String> extra = [] ->
      (['BEGIN:VEVENT', "SUMMARY:${title}", "DTSTART;VALUE=DATE:${today.plusDays(from).format(date)}",
        "DTEND;VALUE=DATE:${today.plusDays(to).format(date)}"] + extra + ['END:VEVENT']).join('\r\n')
    }
    String ics = [
      allDay('Break', -3, 4),
      allDay('Over', -5, 0),
      allDay('Single', 1, 2),
      allDay('Trip', 2, 5),
      allDay('Weekend', -8, -5, ['RRULE:FREQ=WEEKLY']),
      ['BEGIN:VEVENT', 'SUMMARY:Overnight', "DTSTART:${today.plusDays(1).withHour(19).format(local)}",
       "DTEND:${today.plusDays(2).withHour(9).format(local)}", 'END:VEVENT'].join('\r\n')
    ].join('\r\n')

    when:
    driver.processCalendarData(new AsyncResponse(data: ics), null,
      [eventLookAheadDays: 14, numberOfEventsToShow: 1, alertWindowDays: 1] as LinkedHashMap)
    List listed = new JsonSlurper().parseText(driver.events.find { it.name == 'upcomingEventsJson' }.value as String) as List
    Closure lastDay = { String title ->
      Long millis = listed.find { it.summary == title }.lastDayMillis
      millis == null ? null : java.time.Instant.ofEpochMilli(millis).atZone(ZONE).toLocalDate()
    }

    then: 'Weekend repeats weekly: one occurrence is under way (day -1 to 1), the next starts on day 6'
    listed*.summary == ['Break', 'Weekend', 'Single', 'Overnight', 'Trip', 'Weekend']
    lastDay('Break') == today.plusDays(3).toLocalDate()
    lastDay('Weekend') == today.plusDays(1).toLocalDate()
    lastDay('Trip') == today.plusDays(4).toLocalDate()
    lastDay('Single') == null
    lastDay('Overnight') == null
    driver.events.find { it.name == 'nextEventSummary' }.value == 'Single'
  }

  def "a timed multi-day event stored in UTC ends on its hub-local last day"() {
    given: 'tomorrow 5 PM to the next day 9 PM here, which is a day later again in UTC'
    DateTimeFormatter utc = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneId.of('UTC'))
    ZonedDateTime start = ZonedDateTime.now(ZONE).plusDays(1).withHour(17).withMinute(0).withSecond(0).withNano(0)
    ZonedDateTime end = start.plusDays(1).withHour(21)
    String ics = ['BEGIN:VEVENT', 'SUMMARY:Retreat', "DTSTART:${utc.format(start)}", "DTEND:${utc.format(end)}",
      'END:VEVENT'].join('\r\n')

    when:
    driver.processCalendarData(new AsyncResponse(data: ics), null,
      [eventLookAheadDays: 14, numberOfEventsToShow: 1, alertWindowDays: 1] as LinkedHashMap)
    List listed = new JsonSlurper().parseText(driver.events.find { it.name == 'upcomingEventsJson' }.value as String) as List

    then:
    java.time.Instant.ofEpochMilli(listed[0].lastDayMillis as Long).atZone(ZONE).toLocalDate() == end.toLocalDate()
  }

  def "each occurrence of a repeating event gets its last day from its own end across daylight saving"() {
    given: 'a 24 hour series at 04:30 UTC: 11:30 PM here in winter, 12:30 AM in summer'
    ZoneId utc = ZoneId.of('UTC')
    ZonedDateTime first = ZonedDateTime.of(2027, 3, 6, 4, 30, 0, 0, utc)
    Map event = [hasTime: true, startDate: first, sourceEnd: first.plusDays(1), lengthMillis: 86400000L]
    Closure lastDate = { ZonedDateTime occurrence ->
      java.time.Instant.ofEpochMilli(driver.lastDayMillis(event, occurrence, driver.extraDays(event)))
        .atZone(ZONE).toLocalDate().toString()
    }

    expect:
    lastDate(first) == '2027-03-06'
    lastDate(first.plusWeeks(2)) == '2027-03-21'
  }

  def "unescapes iCal text"() {
    expect:
    driver.unescapeICalText('Chai\\, stories\\; a\\nb \\\\ c') == 'Chai, stories; a b \\ c'
  }

  def "upcoming events list is compact and marks all-day events"() {
    when:
    List parsed = new JsonSlurper().parseText(driver.buildUpcomingEventsJson([
      [summary: 'Date day ', startMillis: 1000L, startTime: '08:00 AM'],
      [summary: 'Holiday', startMillis: 2000L]
    ])) as List

    then:
    parsed == [
      [summary: 'Date day', startMillis: 1000, allDay: false],
      [summary: 'Holiday', startMillis: 2000, allDay: true]
    ]
  }

  def "upcoming events list fits in one attribute by dropping the furthest events"() {
    given:
    List<Map> events = (1..40).collect { int i -> [summary: "Event ${i} " + 'x' * 200, startMillis: i as long] }

    when:
    String json = driver.buildUpcomingEventsJson(events)
    List parsed = new JsonSlurper().parseText(json) as List

    then:
    json.length() <= 1024
    parsed
    parsed[0].startMillis == 1
    parsed[0].summary.length() <= 120
  }
}
