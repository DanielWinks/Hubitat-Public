/**
 *  MIT License
 *  Copyright 2023 Daniel Winks (daniel.winks@gmail.com)
 *
 *  Permission is hereby granted, free of charge, to any person obtaining a copy
 *  of this software and associated documentation files (the "Software"), to deal
 *  in the Software without restriction, including without limitation the rights
 *  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 *  copies of the Software, and to permit persons to whom the Software is
 *  furnished to do so, subject to the following conditions:
 *
 *  The above copyright notice and this permission notice shall be included in all
 *  copies or substantial portions of the Software.
 *
 *  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 *  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 *  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 *  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 *  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 *  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 *  SOFTWARE.
 */

/**
 * ==============================================================================
 * iCal Events Driver for Hubitat
 * ==============================================================================
 *
 * OVERVIEW:
 * This driver connects to an iCal (ICS) calendar URL and retrieves upcoming
 * calendar events. It parses the iCal format, handles recurring events, and
 * exposes event information as device attributes that can be used in Hubitat
 * automations, dashboards, and rules.
 *
 * KEY FEATURES:
 * - Fetches events from any publicly accessible iCal URL (Google Calendar, etc.)
 * - Supports recurring events (daily, weekly, monthly, yearly)
 * - Switch capability turns ON when an event is within the configured alert window
 * - Special "Garbage Collection Mode" for trash/recycling reminders
 * - Human-readable friendly strings for TTS announcements
 * - JSON attributes for advanced rule machine integration
 *
 * HOW IT WORKS:
 * 1. User configures an iCal URL in preferences
 * 2. Driver fetches the iCal file on a scheduled interval
 * 3. iCal data is parsed to extract individual events (VEVENT blocks)
 * 4. Events are filtered to show only upcoming ones within the configured window
 * 5. Device attributes are updated with event details
 * 6. Switch turns ON if next event is within the "alert" window (e.g., today/tomorrow)
 *
 * ==============================================================================
 */

// =============================================================================
// IMPORTS
// =============================================================================
// Java time libraries for date/time manipulation
import java.time.Instant              // Represents a point in time (epoch milliseconds)
import java.time.ZoneId               // Time zone identifier (e.g., "America/New_York")
import java.time.ZonedDateTime        // Date-time with timezone awareness
import java.time.format.DateTimeFormatter  // Formats dates/times into strings

// Hubitat-specific imports
import com.hubitat.app.DeviceWrapper  // Represents a Hubitat device
import hubitat.scheduling.AsyncResponse  // Response passed to asynchttpGet callbacks

// JSON serialization for complex objects
import groovy.json.JsonOutput         // Converts Maps/Lists to JSON strings

// Static field annotation for compile-time constants
import groovy.transform.Field

// Logging functions (inlined from UtilitiesAndLoggingLibrary)
void logDebug(String message) {
  if (settings.logEnable != false && settings.debugLogEnable != false) {
    if(device) log.debug "${device.label ?: device.name }: ${message}"
    if(app) log.debug "${app.label ?: app.name }: ${message}"
  }
}
void logWarn(String message) {
  if (settings.logEnable != false) {
    if(device) log.warn "${device.label ?: device.name }: ${message}"
    if(app) log.warn "${app.label ?: app.name }: ${message}"
  }
}
void logError(String message) {
  if (settings.logEnable != false) {
    if(device) log.error "${device.label ?: device.name }: ${message}"
    if(app) log.error "${app.label ?: app.name }: ${message}"
  }
}
void logInfo(String message) {
  if (settings.logEnable != false) {
    if(device) log.info "${device.label ?: device.name }: ${message}"
    if(app) log.info "${app.label ?: app.name }: ${message}"
  }
}

// HTTP retry and state management utilities (inlined from UtilitiesAndLoggingLibrary)
void clearAllStates() {
  state.clear()
  if (device) device.getCurrentStates().each { device.deleteCurrentState(it.name) }
}

void resetHttpRetryCounter(String stateKey = 'httpRetryAttemptCount') {
  state[stateKey] = 0
  logDebug "HTTP retry counter reset (${stateKey})"
}

Integer getHttpStatusCode(AsyncResponse response) {
  if (response == null) return null
  def statusObj = response.status
  if (statusObj == null) return null
  if (statusObj instanceof Number) {
    return (statusObj as Number).intValue()
  }
  try {
    String statusText = statusObj.toString()
    try {
      return statusText.toInteger()
    } catch (Exception ignored) {
      def matcher = (statusText =~ /(\d{3})/)
      if (matcher.find()) {
        return matcher.group(1).toInteger()
      }
      return null
    }
  } catch (Exception e) {
    return null
  }
}

Boolean isHttpResponseFailure(AsyncResponse response) {
  Integer statusCode = getHttpStatusCode(response)
  return response?.hasError() || statusCode == null || statusCode != 200
}

// Hubitat attribute values are limited to 1024 characters.
@Field static final Integer MAX_ATTRIBUTE_LENGTH = 1024
@Field static final Integer MAX_LISTED_SUMMARY_LENGTH = 120
@Field static final Integer MAX_EVENT_INFO_ATTRIBUTES = 8
// Shorter notes (a room number, say) are not worth describing.
@Field static final Integer MIN_NOTES_LENGTH = 15

// Bounds the day-by-day walk of a COUNT-limited series (about 100 years).
@Field static final Integer MAX_RECURRENCE_DAYS = 36525
@Field static final Map<String, Integer> ICAL_WEEKDAYS = [MO: 1, TU: 2, WE: 3, TH: 4, FR: 5, SA: 6, SU: 7]
@Field static final List<String> UNSUPPORTED_RULE_PARTS = ['BYYEARDAY', 'BYWEEKNO', 'BYHOUR', 'BYMINUTE', 'BYSECOND']

@Field static final List<Integer> DEFAULT_HTTP_RETRY_DELAYS_SECONDS = [60, 180, 300]
@Field static final Integer DEFAULT_MAX_HTTP_RETRY_ATTEMPTS = 3

Boolean handleAsyncHttpFailureWithRetry(
  AsyncResponse response,
  String retryMethodName,
  String stateKey = 'httpRetryAttemptCount',
  List<Integer> retryDelays = DEFAULT_HTTP_RETRY_DELAYS_SECONDS,
  Integer maxRetries = DEFAULT_MAX_HTTP_RETRY_ATTEMPTS,
  String customErrorMessage = null
) {
  Integer currentRetryCount = state[stateKey] ?: 0
  Integer statusCode = getHttpStatusCode(response)
  String errorDetails = customErrorMessage ?: (response?.hasError() ?
    "HTTP request error: ${response.getErrorMessage()}" :
    (statusCode != null ? "HTTP request returned status ${statusCode} (expected 200 OK)" :
      "HTTP request returned no status code"))
  logError "${errorDetails} (attempt ${currentRetryCount + 1} of ${maxRetries + 1})"
  if (currentRetryCount < maxRetries) {
    Integer retryDelaySeconds = retryDelays[currentRetryCount]
    state[stateKey] = currentRetryCount + 1
    String delayDescription = retryDelaySeconds >= 60 ?
        "${retryDelaySeconds / 60} minute(s)" :
        "${retryDelaySeconds} second(s)"
    logWarn "Scheduling retry attempt ${currentRetryCount + 1} of ${maxRetries} in ${delayDescription}"
    runIn(retryDelaySeconds, retryMethodName)
    return true
  } else {
    logError "All ${maxRetries} retry attempts failed. Will retry at next scheduled refresh."
    state[stateKey] = 0
    return false
  }
}

void executeHttpRetryGet(
    String callbackMethodName,
    Map httpParams,
    String retryMethodName,
    String stateKey = 'httpRetryAttemptCount',
    Integer maxRetries = DEFAULT_MAX_HTTP_RETRY_ATTEMPTS
) {
  Integer currentRetryCount = state[stateKey] ?: 0
  logInfo "Executing HTTP GET retry attempt ${currentRetryCount} of ${maxRetries}"
  asynchttpGet(callbackMethodName, httpParams)
}



// =============================================================================
// DRIVER METADATA DEFINITION
// =============================================================================
// The metadata block defines the driver's identity, capabilities, and attributes
// that will be visible in the Hubitat UI and available for automations.
metadata {
  definition(
    name: "iCal Events",           // Display name shown in Hubitat
    namespace: "dwinks",           // Namespace prevents conflicts with other drivers
    author: "Daniel Winks",        // Author information
    importUrl: "",                 // URL for importing updates (HPM)
    singleThreaded: true           // Ensures only one thread executes at a time (prevents race conditions)
  ) {
    // ---------------------------------------------------------------------------
    // CAPABILITIES
    // ---------------------------------------------------------------------------
    // Capabilities define what standard interfaces this driver implements.
    // Each capability brings predefined commands and/or attributes.

    capability "Actuator"                // Indicates this device can perform actions
    capability "Sensor"                  // Indicates this device can sense/report values
    capability "Configuration"           // Adds configure() command for setup
    capability "Initialize"              // Adds initialize() command called at hub startup
    capability "Refresh"                 // Adds refresh() command to manually update data
    capability "Switch"                  // Adds on/off switch (used to indicate event proximity)
    capability "EstimatedTimeOfArrival"  // Standard ETA capability for time-based info

    // ---------------------------------------------------------------------------
    // CUSTOM ATTRIBUTES
    // ---------------------------------------------------------------------------
    // These attributes store calendar and event data that can be used in
    // dashboards, rules, and other automations.

    // Calendar metadata
    attribute "calendarName", "STRING"              // The name of the calendar (from X-WR-CALNAME)

    // Next upcoming event details (simple attributes)
    attribute "nextEventStart", "DATE"              // Start date/time of the next event
    attribute "nextEventEnd", "DATE"                // End date/time of the next event
    attribute "nextEventSummary", "STRING"          // Title/summary of the next event
    attribute "nextEventFriendlyString", "STRING"   // Human-readable announcement string (for TTS)
    attribute "startDateFriendly", "STRING"         // Formatted date like "Friday, January 30, 2026"

    // JSON objects containing full event details (for advanced use cases)
    // These allow Rule Machine and other apps to access all event properties
    attribute "nextEventJson", "JSON_OBJECT"        // Full details of the next event
    attribute "event0Json", "JSON_OBJECT"           // First event in the list
    attribute "event1Json", "JSON_OBJECT"           // Second event in the list
    attribute "event2Json", "JSON_OBJECT"           // Third event in the list
    attribute "event3Json", "JSON_OBJECT"           // Fourth event in the list
    attribute "event4Json", "JSON_OBJECT"           // Fifth event in the list
    attribute "upcomingEventsJson", "JSON_OBJECT"   // [{summary,startMillis,allDay,lastDayMillis?}] ongoing and in the look-ahead window
    attribute "eventIdentityJson", "JSON_OBJECT"   // identifiers aligned with that exact list
    // {summary,link,notes,starts} for events that have notes or a web link, soonest first
    attribute "eventInfo0Json", "JSON_OBJECT"
    attribute "eventInfo1Json", "JSON_OBJECT"
    attribute "eventInfo2Json", "JSON_OBJECT"
    attribute "eventInfo3Json", "JSON_OBJECT"
    attribute "eventInfo4Json", "JSON_OBJECT"
    attribute "eventInfo5Json", "JSON_OBJECT"
    attribute "eventInfo6Json", "JSON_OBJECT"
    attribute "eventInfo7Json", "JSON_OBJECT"
  }
}


// =============================================================================
// USER PREFERENCES (Configuration Options)
// =============================================================================
// These settings appear in the device configuration page and allow users
// to customize how the driver behaves.
preferences {
  // The URL to the iCal/ICS file (required)
  // Users can get this from Google Calendar, Outlook, etc.
  input(
    "iCalUri",
    "string",
    title: "iCal URL",
    description: "The URL to your iCal (.ics) calendar file",
    required: true
  )

  // Special mode for garbage/recycling collection schedules
  // When enabled, generates more specific messages like "Trash needs taken out tonight"
  input(
    name: 'garbageCollectionScheduleEnabled',
    type: 'bool',
    title: 'Garbage Collection Mode<br/><small>(Special handling for Trash/Recycling calendar entries)</small>',
    required: false,
    defaultValue: false
  )

  // How often to refresh the calendar data from the URL
  input(
    name: 'refreshIntervalMinutes',
    title: 'Refresh Interval',
    description: 'How often to fetch new events from the calendar',
    type: 'enum',
    required: true,
    defaultValue: 60,
    options: [
      5:   '5 Minutes',
      10:  '10 Minutes',
      15:  '15 Minutes',
      30:  '30 Minutes',
      60:  '1 Hour',
      120: '2 Hours',
      180: '3 Hours',
      240: '4 Hours',
      360: '6 Hours'
    ]
  )

  // How many events to expose as individual JSON attributes
  input(
    name: 'numberOfEventsToShow',
    title: 'Number of Events to Display',
    description: 'How many upcoming events to store in device attributes',
    type: 'enum',
    required: true,
    defaultValue: 1,
    options: [
      1: '1 Event',
      2: '2 Events',
      3: '3 Events',
      5: '5 Events'
    ]
  )

  // How far in advance should the switch turn ON to alert about upcoming events
  // This is the "alert window" - events within this window trigger the switch ON
  input(
    name: 'alertWindowDays',
    title: 'Alert Window (Switch ON Duration)',
    description: 'Turn switch ON when an event is within this time window',
    type: 'enum',
    required: true,
    defaultValue: 1,
    options: [
      1:  'Today Only',
      2:  'Today and Tomorrow',
      3:  'Within 3 Days',
      5:  'Within 5 Days',
      7:  'Within 1 Week',
      14: 'Within 2 Weeks'
    ]
  )

  // How far into the future to look for events
  // Events beyond this window are ignored
  input(
    name: 'eventLookAheadDays',
    title: 'Event Look-Ahead Window',
    description: 'How far in the future to look for calendar events',
    type: 'enum',
    required: true,
    defaultValue: 7,
    options: [
      1:   '1 Day',
      2:   '2 Days',
      3:   '3 Days',
      5:   '5 Days',
      7:   '1 Week',
      14:  '2 Weeks',
      28:  '4 Weeks',
      31:  '1 Month',
      56:  '8 Weeks',
      91:  '13 Weeks (3 Months)',
      182: '26 Weeks (6 Months)',
      365: '1 Year'
    ]
  )

  input 'logEnable', 'bool', title: 'Enable Logging', required: false, defaultValue: true
  input 'debugLogEnable', 'bool', title: 'Enable debug logging', required: false, defaultValue: true
}


// =============================================================================
// CONSTANTS - Date/Time Formatters
// =============================================================================
// These formatters define how dates and times are converted to human-readable strings.
// The @Field annotation makes them static (shared across all instances) for efficiency.

// Format: "Friday, January 30, 2026"
@Field static final DateTimeFormatter FRIENDLY_DATE_FORMATTER =
    DateTimeFormatter.ofPattern("EEEE, MMMM dd, YYYY")

// Format: "Friday, January 30, 2026 at 02:30 PM"
@Field static final DateTimeFormatter FRIENDLY_DATETIME_FORMATTER =
    DateTimeFormatter.ofPattern("EEEE, MMMM dd, YYYY 'at' hh:mm a")

// Format: "02:30 PM"
@Field static final DateTimeFormatter FRIENDLY_TIME_FORMATTER =
    DateTimeFormatter.ofPattern("hh:mm a")


// =============================================================================
// HUBITAT LIFECYCLE METHODS
// =============================================================================
// These methods are called automatically by Hubitat at specific points in the
// driver's lifecycle (install, update, initialize, etc.)

/**
 * Called when the driver is first installed on a device.
 */
void installed() {
  initialize()
}

/**
 * Called when preferences are saved.
 */
void updated() {
  configure()
}

/**
 * Called when the device needs to be initialized (e.g., after hub restart).
 * Hubitat calls this automatically when the hub boots up.
 */
void initialize() {
  // Delegate to configure() which handles all setup tasks
  configure()
}

/**
 * Configures the device by clearing old data and setting up scheduled refreshes.
 * Called during installation, updates, and initialization.
 */
void configure() {
  // Clear any stale state data and device attributes
  clearAllStates()

  // Validate that the user has provided a calendar URL
  if (!iCalUri) {
    logWarn "iCal URL not provided. Please configure the calendar URL in device settings."
    return
  }

  // Perform an immediate refresh to get current events
  refresh()

  // Set up the recurring schedule to fetch new events
  setupAutomaticRefreshSchedule()
}


// =============================================================================
// REFRESH & SCHEDULING METHODS
// =============================================================================
// These methods handle fetching calendar data and setting up automatic updates.

/**
 * Manually triggers a refresh of calendar events.
 * This is called by the Refresh capability and can be triggered from dashboards/rules.
 */
void refresh() {
  fetchCalendarEventsFromUrl()
}

/**
 * Fetches the iCal data from the configured URL.
 * Uses asynchronous HTTP to avoid blocking the hub.
 * This is the primary fetch method that resets the retry counter.
 *
 * @param isRetryAttempt If true, this is a retry attempt (don't reset counter)
 */
void fetchCalendarEventsFromUrl(Boolean isRetryAttempt = false) {
  // Reset retry counter for fresh fetch attempts (not retries)
  // Uses the library's resetHttpRetryCounter() helper
  if (!isRetryAttempt) {
    resetHttpRetryCounter()
    logDebug "Starting fresh calendar fetch"
  }

  // Build the HTTP request parameters
  Map httpRequestParams = [
    uri: settings.iCalUri,                         // The calendar URL from settings
    contentType: 'text/html; charset=UTF-8',       // Accept UTF-8 text content
    requestContentType: 'text/html; charset=UTF-8' // Request type
  ]

  // Store params in state for retry attempts
  state.lastHttpRequestParams = httpRequestParams

  // Make an asynchronous HTTP GET request
  // When complete, 'handleCalendarDataResponse' will be called with the response
  asynchttpGet('handleCalendarDataResponse', httpRequestParams)
}

/**
 * Sets up the automatic refresh schedule based on user preferences.
 * Creates a cron schedule to periodically fetch new calendar data.
 */
void setupAutomaticRefreshSchedule() {
  // Get the refresh interval from settings (in minutes)
  Integer intervalMinutes = settings.refreshIntervalMinutes as Integer

  // Remove any existing schedules to prevent duplicates
  unschedule()

  // Build the cron expression based on the interval
  String cronExpression

  if (intervalMinutes < 60) {
    // For intervals less than 1 hour, schedule every N minutes
    // Cron format: seconds minutes hours dayOfMonth month dayOfWeek
    // "0 */15 * ? * *" means: at second 0, every 15 minutes, every hour, any day
    cronExpression = "0 */${intervalMinutes} * ? * *"
  } else {
    // For intervals of 1 hour or more, schedule at minute 55 of every Nth hour
    // This runs slightly before the hour to have fresh data available
    Integer intervalHours = intervalMinutes / 60
    cronExpression = "0 55 */${intervalHours} ? * *"
  }

  // Schedule the refresh method to run on this cron schedule
  schedule(cronExpression, refresh)

  logDebug "Scheduled automatic refresh with cron: ${cronExpression}"
}


// =============================================================================
// SWITCH CAPABILITY METHODS
// =============================================================================
// The switch capability is used to indicate whether an event is upcoming.
// The driver automatically controls the switch - manual control is disabled.

/**
 * Switch ON command - intentionally empty.
 * The switch state is controlled automatically based on upcoming events.
 */
void on() {
  // Intentionally empty - switch is controlled by event proximity
}

/**
 * Switch OFF command - intentionally empty.
 * The switch state is controlled automatically based on upcoming events.
 */
void off() {
  // Intentionally empty - switch is controlled by event proximity
}


// =============================================================================
// ICAL RESPONSE HANDLING (Main Processing Logic)
// =============================================================================
// These methods handle the response from the iCal URL and process the calendar data.

/**
 * Callback method for the async HTTP response.
 * This is called when the calendar data has been fetched from the URL.
 * Handles HTTP failures by scheduling retry attempts using library utilities.
 *
 * @param response The HTTP response object containing the iCal data
 * @param data     Additional data passed to the callback (unused here)
 */
void handleCalendarDataResponse(AsyncResponse response, Map data) {
  // Check if the HTTP request failed using the library helper
  if (isHttpResponseFailure(response)) {
    // Handle the failure and potentially schedule a retry using library utility
    handleAsyncHttpFailureWithRetry(response, 'executeCalendarFetchRetry')
    return
  }

  // Success! Reset retry counter and clear old data before processing
  resetHttpRetryCounter()
  clearAllStates()
  resetHttpRetryCounter()  // Restore after clearAllStates

  // Delegate to the main processing method, passing current settings
  processCalendarData(response, data, settings)
}

/**
 * Executes a retry attempt to fetch calendar data.
 * This method is called by runIn() after the retry delay has elapsed.
 * Uses library utilities for retry execution.
 */
void executeCalendarFetchRetry() {
  // Retrieve stored HTTP params and execute retry using library helper
  Map httpParams = state.lastHttpRequestParams ?: [
    uri: settings.iCalUri,
    contentType: 'text/html; charset=UTF-8',
    requestContentType: 'text/html; charset=UTF-8'
  ]

  executeHttpRetryGet('handleCalendarDataResponse', httpParams, 'executeCalendarFetchRetry')
}

/**
 * Main method that processes the iCal data and updates device attributes.
 * This parses the iCal format, extracts events, and generates friendly strings.
 *
 * @param httpResponse   The HTTP response containing the raw iCal text
 * @param callbackData   Additional callback data (unused)
 * @param userSettings   The current device settings (preferences)
 */
void processCalendarData(AsyncResponse httpResponse, Map callbackData, LinkedHashMap userSettings) {
  // Note: HTTP error handling and retries are managed by handleCalendarDataResponse()
  // This method is only called when we have a valid HTTP 200 response.

  // ---------------------------------------------------------------------------
  // STEP 1: Parse the iCal structure to find event boundaries
  // ---------------------------------------------------------------------------
  // iCal files are plain text with sections delimited by BEGIN/END markers.
  // Each event is wrapped in BEGIN:VEVENT and END:VEVENT tags.

  // Split the response into individual lines for processing
  List<String> allCalendarLines = unfoldICalLines(httpResponse.data.readLines())

  // Find the line numbers where each VEVENT begins and ends
  // This gives us the boundaries of each event block
  List<Number> eventStartLineNumbers = allCalendarLines.findIndexValues { it == "BEGIN:VEVENT" }
  List<Number> eventEndLineNumbers = allCalendarLines.findIndexValues { it == "END:VEVENT" }

  // ---------------------------------------------------------------------------
  // STEP 2: Extract calendar metadata from the header
  // ---------------------------------------------------------------------------
  // The header (lines before the first event) contains calendar-level info
  // like the calendar name (X-WR-CALNAME property).

  if (eventStartLineNumbers.size() > 0) {
    List<String> headerLines = allCalendarLines.subList(0, (eventStartLineNumbers[0] as Integer))

    headerLines.each { String headerLine ->
      // Split each line on ':' to separate property name from value
      String[] lineParts = headerLine.split(':')

      switch (lineParts[0]) {
        case 'X-WR-CALNAME':
          // Found the calendar name - update the device attribute
          // Remove any backslash escape characters
          String calendarName = lineParts[1].replace('\\', '')
          sendEvent(name: "calendarName", value: calendarName)
          logDebug "Calendar name: ${calendarName}"
          break
      }
    }
  }

  // ---------------------------------------------------------------------------
  // STEP 3: Parse each VEVENT block into a structured event map
  // ---------------------------------------------------------------------------
  // All blocks are read before any recurrence is expanded, because a moved or
  // cancelled occurrence is a separate VEVENT that can appear anywhere.
  List<Map> calendarEntries = []

  for (Integer eventIndex = 0; eventIndex < eventStartLineNumbers.size(); eventIndex++) {
    // Create a map to hold this event's properties
    Map eventData = [excluded: []]

    // Extract just the lines for this event (between BEGIN:VEVENT and END:VEVENT)
    Integer eventStartLine = (eventStartLineNumbers[eventIndex] as Integer) + 1
    Integer eventEndLine = eventEndLineNumbers[eventIndex] as Integer
    List<String> eventLines = allCalendarLines.subList(eventStartLine, eventEndLine)

    // Alarms carry their own UID and DESCRIPTION, which are not the event's.
    Boolean inAlarm = false

    // Parse each property line within the event
    eventLines.each { String propertyLine ->
      if (propertyLine == 'BEGIN:VALARM') { inAlarm = true }
      if (propertyLine == 'END:VALARM') { inAlarm = false }
      if (inAlarm) { return }

      // Split on ':' to get property name and value
      String[] propertyParts = propertyLine.split(':')
      if (propertyParts.size() < 2) { return }
      String propertyName = propertyParts[0]

      switch (propertyName) {
        case 'DESCRIPTION':
          // Event description/notes - may contain colons (web addresses)
          eventData.description = unescapeICalText(propertyParts[1..-1].join(':'))
          break

        case 'SUMMARY':
          // Event title/summary - may contain colons, so rejoin remaining parts
          eventData.summary = unescapeICalText(propertyParts[1..-1].join(':'))
          break

        case 'LOCATION':
          // Event location
          eventData.location = unescapeICalText(propertyParts[1..-1].join(':'))
          break

        case 'RRULE':
          // Recurrence rule for repeating events
          // Format: RRULE:FREQ=WEEKLY;BYDAY=MO,WE,FR
          eventData.repeatRule = propertyParts[1]
          break

        case 'UID':
          eventData.uid = propertyParts[1..-1].join(':')
          break

        case 'STATUS':
          eventData.status = propertyParts[1].trim()
          break
      }

      // Properties with parameters in the name, e.g. DTSTART;TZID=... or URL;VALUE=URI
      switch (propertyName.split(';')[0]) {
        case 'URL':
          eventData.url = propertyParts[1..-1].join(':').trim()
          break

        case 'DTSTART':
          Map start = parseICalDateProperty(propertyName, propertyParts[1])
          if (start) {
            eventData.startDate = start.date
            eventData.hasTime = start.hasTime
            eventData.isUtc = start.isUtc
          }
          break

        case 'DTEND':
          Map end = parseICalDateProperty(propertyName, propertyParts[1])
          if (end) { eventData.sourceEnd = end.date }
          break

        case 'EXDATE':
          propertyParts[1].split(',').each { String value ->
            Map excluded = parseICalDateProperty(propertyName, value)
            if (excluded) { eventData.excluded << excluded.date.toInstant().toEpochMilli() }
          }
          break

        case 'RECURRENCE-ID':
          Map replaced = parseICalDateProperty(propertyName, propertyParts[1])
          if (replaced) { eventData.replacesMillis = replaced.date.toInstant().toEpochMilli() }
          break
      }
    }

    calendarEntries.add(eventData)
  }

  // Occurrences that have their own VEVENT (moved, edited or cancelled).
  Map<String, List> replacedOccurrences = [:]
  calendarEntries.each { Map entry ->
    if (entry.uid && entry.replacesMillis != null) {
      replacedOccurrences.get(entry.uid, []) << entry.replacesMillis
    }
  }

  List<Map> parsedEvents = []
  // Multi-day events that began before today and have not finished.
  List<Map> ongoingEvents = []

  calendarEntries.each { Map eventData ->
    if ('CANCELLED'.equalsIgnoreCase(eventData.status as String)) { return }

    // -------------------------------------------------------------------------
    // STEP 3a: Handle recurring events
    // -------------------------------------------------------------------------
    // For recurring events, calculate the next occurrence after today
    Long spanDays = extraDays(eventData)
    // The real length, taken before a recurrence replaces the series start.
    if (spanDays) {
      eventData.lengthMillis = eventData.sourceEnd.toInstant().toEpochMilli() - eventData.startDate.toInstant().toEpochMilli()
    }
    if (eventData.repeatRule && eventData.startDate) {
      List excluded = eventData.excluded + (replacedOccurrences[eventData.uid] ?: [])
      ZonedDateTime seriesStart = eventData.startDate as ZonedDateTime
      String rule = eventData.repeatRule as String
      Integer lookAhead = userSettings.eventLookAheadDays as Integer
      ZonedDateTime occurrence = calculateNextRecurrence(seriesStart, rule, excluded, lookAhead, spanDays)
      if (spanDays && occurrence && isDateBeforeToday(occurrence)) {
        ongoingEvents.add(listedEvent(eventData, occurrence, spanDays))
        occurrence = calculateNextRecurrence(seriesStart, rule, excluded, lookAhead)
      }
      eventData.startDate = occurrence
    } else if (spanDays && eventData.startDate && isDateBeforeToday(eventData.startDate) &&
        !isDateBeforeToday(eventData.startDate.plusDays(spanDays))) {
      ongoingEvents.add(listedEvent(eventData, eventData.startDate, spanDays))
    }

    // -------------------------------------------------------------------------
    // STEP 3b: Calculate derived properties if we have a valid start date
    // -------------------------------------------------------------------------
    if (eventData.startDate) {
      // UTC times are shown in the hub's zone. This happens after recurrence,
      // which iCal defines in the series' own zone.
      if (eventData.isUtc) {
        eventData.startDate = eventData.startDate.withZoneSameInstant(ZoneId.of(hubTimeZoneId()))
      }

      // Set end date to next day if not specified (common for all-day events)
      eventData.endDate = eventData.startDate.plusDays(1)

      // Convert to epoch milliseconds for sorting
      eventData.startMillis = eventData.startDate.toInstant().toEpochMilli()
      eventData.endMillis = eventData.endDate.toInstant().toEpochMilli()

      // Generate RFC 1123 formatted date strings (standard format)
      eventData.startDateString = eventData.startDate.format(DateTimeFormatter.RFC_1123_DATE_TIME)
      eventData.endDateString = eventData.endDate.format(DateTimeFormatter.RFC_1123_DATE_TIME)

      // Generate time string only if event has a specific time (not all-day)
      if (eventData.hasTime) {
        eventData.startTime = eventData.startDate.format(FRIENDLY_TIME_FORMATTER)
      }

      // Generate friendly date string (e.g., "Friday, January 30, 2026")
      eventData.startDateFriendly = eventData.startDate.format(FRIENDLY_DATE_FORMATTER)

      if (spanDays) {
        eventData.lastDayMillis = lastDayMillis(eventData, eventData.startDate, spanDays)
      }

      // Only include events that are today or in the future
      if (isDateTodayOrLater(eventData.startDate)) {
        parsedEvents.add(eventData)
      }
    }
  }

  // ---------------------------------------------------------------------------
  // STEP 4: Sort events by start date (earliest first)
  // ---------------------------------------------------------------------------
  // Sort by startMillis in ascending order (soonest events first)
  parsedEvents = parsedEvents.sort { a, b -> a.startMillis <=> b.startMillis }

  // Get the configured number of events to display
  Integer numberOfEventsToDisplay = userSettings.numberOfEventsToShow as Integer

  // ---------------------------------------------------------------------------
  // STEP 5: Build a summary of events occurring on the same day as the first event
  // ---------------------------------------------------------------------------
  // This is used to create announcements like "There are events for A, B, and C today"
  List<Map> eventsOnFirstEventDay = []

  if (parsedEvents.size() > 0) {
    parsedEvents.each { Map event ->
      // Check if this event is on the same day as the first (soonest) event
      if (areDatesOnSameDay(parsedEvents[0].startDate, event.startDate)) {
        eventsOnFirstEventDay.add(event)
      }
    }
  }

  // ---------------------------------------------------------------------------
  // STEP 6: Generate the human-readable announcement string
  // ---------------------------------------------------------------------------
  // This creates a string suitable for TTS announcements or dashboard display
  String friendlyAnnouncementString = generateFriendlyAnnouncementString(
    parsedEvents,
    eventsOnFirstEventDay,
    userSettings.garbageCollectionScheduleEnabled
  )

  // ---------------------------------------------------------------------------
  // STEP 7: Update device attributes with event data
  // ---------------------------------------------------------------------------
  // Every event in the window, independent of "Number of Events to Display".
  // Ongoing events go only into these lists; the other attributes keep to
  // events that start today or later.
  List<Map> eventsInWindow = ongoingEvents.sort { a, b -> a.startMillis <=> b.startMillis } + parsedEvents.findAll { Map event ->
    isDateWithinDays(event.startDate, userSettings.eventLookAheadDays as Integer)
  }
  String upcoming = buildUpcomingEventsJson(eventsInWindow)
  sendEvent(name: "eventIdentityJson", value: buildEventIdentityJson(eventsInWindow, upcoming))
  sendEvent(name: "upcomingEventsJson", value: upcoming)
  buildEventInfoJson(eventsInWindow).eachWithIndex { String info, int index ->
    sendEvent(name: "eventInfo${index}Json", value: info)
  }

  if (parsedEvents.size() > 0 && isDateWithinDays(parsedEvents[0].startDate, userSettings.eventLookAheadDays as Integer)) {
    // We have upcoming events within the look-ahead window

    // Update the friendly announcement string
    sendEvent(name: "nextEventFriendlyString", value: friendlyAnnouncementString)

    // Convert the first event to a JSON-serializable format (no ZonedDateTime objects)
    Map nextEventJsonData = convertEventToJsonSerializable(parsedEvents[0])

    // Update next event details
    sendEvent(name: "nextEventJson", value: JsonOutput.toJson(nextEventJsonData))
    sendEvent(name: "nextEventStart", value: parsedEvents[0].startDate)
    sendEvent(name: "nextEventEnd", value: parsedEvents[0].endDate)
    sendEvent(name: "nextEventSummary", value: parsedEvents[0].summary)
    sendEvent(name: "startDateFriendly", value: parsedEvents[0].startDateFriendly)

    // Update individual event JSON attributes (event0Json, event1Json, etc.)
    // Convert each event to JSON-serializable format before storing
    for (Integer i = 0; i < numberOfEventsToDisplay; i++) {
      if (i < parsedEvents.size()) {
        Map eventJsonData = convertEventToJsonSerializable(parsedEvents[i])
        sendEvent(name: "event${i}Json", value: JsonOutput.toJson(eventJsonData))
      }
    }

    // Turn the switch ON if the next event is within the alert window
    if (isDateWithinDays(parsedEvents[0].startDate, userSettings.alertWindowDays as Integer)) {
      sendEvent(name: "switch", value: "on")
    } else {
      sendEvent(name: "switch", value: "off")
    }
  } else {
    // No upcoming events within the look-ahead window
    sendEvent(name: "nextEventFriendlyString", value: "No upcoming events")
    sendEvent(name: "switch", value: "off")
  }

  logDebug "Processed ${parsedEvents.size()} upcoming events"
}


// =============================================================================
// FRIENDLY STRING GENERATION
// =============================================================================
// These methods create human-readable announcement strings for TTS and display.

/**
 * Converts an event Map to a JSON-serializable format.
 * Removes ZonedDateTime objects and replaces them with strings and epoch milliseconds.
 * This ensures the Map can be properly stored in Hubitat device attributes.
 *
 * @param event The event map containing potentially non-serializable objects
 * @return A new Map with all values converted to JSON-serializable types
 */
Map convertEventToJsonSerializable(Map event) {
  // Create a new map with only JSON-serializable values
  Map jsonSerializable = [:]

  // Copy simple string/number values directly
  if (event.summary) jsonSerializable.summary = event.summary
  if (event.description) jsonSerializable.description = event.description
  if (event.location) jsonSerializable.location = event.location
  if (event.repeatRule) jsonSerializable.repeatRule = event.repeatRule

  // Convert ZonedDateTime objects to both string and epoch milliseconds
  if (event.startDate) {
    jsonSerializable.startDateString = event.startDateString ?: event.startDate.toString()
    jsonSerializable.startDateFriendly = event.startDateFriendly
    jsonSerializable.startMillis = event.startMillis
  }

  if (event.endDate) {
    jsonSerializable.endDateString = event.endDateString ?: event.endDate.toString()
    jsonSerializable.endMillis = event.endMillis
  }

  // Copy formatted time strings
  if (event.startTime) jsonSerializable.startTime = event.startTime

  return jsonSerializable
}

/**
 * Generates a human-readable announcement string describing upcoming events.
 * The output varies based on:
 * - How many events are on the same day
 * - Whether garbage collection mode is enabled
 * - Whether the event is today, tomorrow, or further out
 *
 * @param allEvents              List of all parsed events (sorted by date)
 * @param eventsOnSameDay        Events occurring on the same day as the first event
 * @param isGarbageCollectionMode Whether garbage collection mode is enabled
 * @return A human-readable string suitable for TTS or display
 */
String generateFriendlyAnnouncementString(
    List<Map> allEvents,
    List<Map> eventsOnSameDay,
    Boolean isGarbageCollectionMode
) {
  // Handle case where there are no events
  if (allEvents.size() == 0 || allEvents[0] == null) {
    return "No upcoming events"
  }

  // Get the first (soonest) event
  Map nextEvent = allEvents[0]

  // Build the base announcement string
  String announcement = buildBaseAnnouncementString(eventsOnSameDay)

  // Apply garbage collection mode modifications if enabled
  if (isGarbageCollectionMode) {
    announcement = applyGarbageCollectionFormatting(announcement, nextEvent, eventsOnSameDay)
  } else {
    // Add the timing suffix (today, tomorrow, or specific date)
    announcement = addTimingSuffix(announcement, nextEvent, eventsOnSameDay)
  }

  return announcement
}

/**
 * Builds the base announcement string listing the event summaries.
 *
 * @param eventsOnSameDay Events occurring on the same day
 * @return Base string like "There is an upcoming event for X" or "There are events for X, and Y"
 */
String buildBaseAnnouncementString(List<Map> eventsOnSameDay) {
  if (eventsOnSameDay.size() > 1) {
    // Multiple events on the same day
    String announcement = "There are upcoming events for ${eventsOnSameDay[0].summary}"
    for (Integer i = 1; i < eventsOnSameDay.size(); i++) {
      announcement = announcement + ", and ${eventsOnSameDay[i].summary}"
    }
    return announcement
  } else if (eventsOnSameDay.size() == 1) {
    // Single event
    return "There is an upcoming event for ${eventsOnSameDay[0].summary}"
  }
  return ""
}

/**
 * Applies special formatting for garbage collection reminders.
 * Converts generic event announcements to specific garbage/recycling messages.
 *
 * @param baseAnnouncement The base announcement string
 * @param nextEvent        The next upcoming event
 * @param eventsOnSameDay  Events on the same day
 * @return Modified announcement string for garbage collection
 */
String applyGarbageCollectionFormatting(String baseAnnouncement, Map nextEvent, List<Map> eventsOnSameDay) {
  String announcement = baseAnnouncement

  // Override the announcement based on the event type
  if (nextEvent.summary?.contains("Trash")) {
    announcement = "Trash needs taken out"
  }
  if (nextEvent.summary?.contains("Recycling")) {
    announcement = "Recycling needs taken out"
  }
  if (nextEvent.summary?.contains("Yard")) {
    announcement = "Recycling and Yard Waste needs taken out"
  }

  // Add timing context
  if (isDateToday(nextEvent?.startDate)) {
    // Event is today - needs to go out this morning
    announcement = announcement + " this morning"
  } else if (isDateTomorrow(nextEvent?.startDate)) {
    // Event is tomorrow - put it out tonight
    announcement = announcement + " tonight"
  } else {
    // Event is further out - include the specific date
    announcement = addDateAndTimeSuffix(announcement, nextEvent, eventsOnSameDay)
  }

  return announcement
}

/**
 * Adds timing suffix for non-garbage-collection events.
 *
 * @param baseAnnouncement The base announcement string
 * @param nextEvent        The next upcoming event
 * @param eventsOnSameDay  Events on the same day
 * @return Announcement with timing suffix added
 */
String addTimingSuffix(String baseAnnouncement, Map nextEvent, List<Map> eventsOnSameDay) {
  if (isDateToday(nextEvent?.startDate)) {
    return baseAnnouncement + " today"
  } else if (isDateTomorrow(nextEvent?.startDate)) {
    return baseAnnouncement + " tomorrow"
  } else {
    return addDateAndTimeSuffix(baseAnnouncement, nextEvent, eventsOnSameDay)
  }
}

/**
 * Adds specific date and time information to the announcement.
 *
 * @param baseAnnouncement The base announcement string
 * @param nextEvent        The next upcoming event
 * @param eventsOnSameDay  Events on the same day
 * @return Announcement with date/time suffix
 */
String addDateAndTimeSuffix(String baseAnnouncement, Map nextEvent, List<Map> eventsOnSameDay) {
  if (nextEvent == null || nextEvent.startDate == null) {
    return baseAnnouncement
  }

  String announcement = baseAnnouncement

  if (eventsOnSameDay.size() > 1) {
    // Multiple events - list the times
    announcement = announcement + " on ${nextEvent.startDateFriendly}"
    if (nextEvent.startTime) {
      announcement = announcement + " at ${nextEvent.startTime}"
    }
    for (Integer i = 1; i < eventsOnSameDay.size(); i++) {
      if (eventsOnSameDay[i]?.startTime) {
        announcement = announcement + ", and ${eventsOnSameDay[i].startTime}"
      }
    }
  } else {
    // Single event - just show the date
    announcement = announcement + " on ${nextEvent.startDateFriendly}"
  }

  return announcement
}


/**
 * Days an event continues after the day it starts, from DTEND. A timed event
 * under 24 hours (say, overnight) counts as one day; longer ones are counted in
 * hub-local dates. All-day dates have no zone, and their DTEND is the morning
 * after the last day.
 */
Long extraDays(Map eventData) {
  if (!eventData.startDate || !eventData.sourceEnd) { return 0L }
  ZonedDateTime start = eventData.startDate as ZonedDateTime
  ZonedDateTime end = eventData.sourceEnd as ZonedDateTime
  if (eventData.hasTime) {
    if (end.toInstant().toEpochMilli() - start.toInstant().toEpochMilli() < 86400000L) { return 0L }
    start = start.withZoneSameInstant(ZoneId.of(hubTimeZoneId()))
  }
  return Math.max(0L, daysBetweenDates(start, end.withZoneSameInstant(start.getZone()).minusSeconds(1)))
}

/**
 * An instant on an occurrence's last day. Timed events use their real end, so
 * time zones and daylight saving cannot move it to another date.
 */
Long lastDayMillis(Map eventData, ZonedDateTime start, Long spanDays) {
  if (eventData.hasTime) { return start.toInstant().toEpochMilli() + (eventData.lengthMillis as Long) - 1000L }
  return start.plusDays(spanDays).toInstant().toEpochMilli()
}

/** The fields the event lists need, for an occurrence that is already under way. */
Map listedEvent(Map eventData, ZonedDateTime start, Long spanDays) {
  ZonedDateTime local = eventData.isUtc ? start.withZoneSameInstant(ZoneId.of(hubTimeZoneId())) : start
  return [
    uid: eventData.uid, repeatRule: eventData.repeatRule, replacesMillis: eventData.replacesMillis,
    location: eventData.location,
    summary: eventData.summary,
    description: eventData.description,
    url: eventData.url,
    startMillis: local.toInstant().toEpochMilli(),
    startTime: eventData.hasTime ? local.format(FRIENDLY_TIME_FORMATTER) : null,
    lastDayMillis: lastDayMillis(eventData, local, spanDays)
  ]
}

// Keep identity out of the 1024-character event list so no events are displaced.
// The list fingerprint prevents a reader mixing two successive refreshes. Never
// expose the UID (often an email address) or venue in this attribute.
@groovy.transform.CompileStatic
String buildEventIdentityJson(List<Map> events, String upcoming) {
  List<List> ids = []
  int count = ((List) new groovy.json.JsonSlurper().parseText(upcoming)).size()
  for (Map event : events.take(count)) {
    String uid = event.get('uid')?.toString()?.trim()
    String venue = event.get('location')?.toString()?.trim()?.toLowerCase(Locale.US)?.replaceAll('\\s+', ' ')
    // A moved occurrence keeps the original recurrence-id; a standalone
    // appointment keeps its UID even when its start changes.
    Object original = event.get('replacesMillis')
    if (original == null && event.get('repeatRule')) { original = event.get('startMillis') }
    ids.add([uid ? UUID.nameUUIDFromBytes(uid.getBytes('UTF-8')).toString().take(18) : null,
      original, venue ? Integer.toHexString(venue.hashCode()) : null])
  }
  Map payload = [listHash: upcoming.hashCode(), ids: ids]
  String json = JsonOutput.toJson(payload)
  while (json.length() > MAX_ATTRIBUTE_LENGTH && ids) {
    ids.remove(ids.size() - 1)
    json = JsonOutput.toJson(payload)
  }
  return json
}

/**
 * Compact JSON list of events, soonest first, trimmed to fit in one attribute
 * by dropping the furthest events.
 */
String buildUpcomingEventsJson(List<Map> events) {
  List<Map> compact = events.collect { Map event ->
    String summary = (event.summary ?: '').toString().trim()
    Map listed = [
      summary: summary.take(MAX_LISTED_SUMMARY_LENGTH),
      startMillis: event.startMillis,
      allDay: !event.startTime
    ]
    if (event.lastDayMillis) { listed.lastDayMillis = event.lastDayMillis }
    listed
  }
  String json = JsonOutput.toJson(compact)
  while (json.length() > MAX_ATTRIBUTE_LENGTH && compact) {
    compact.remove(compact.size() - 1)
    json = JsonOutput.toJson(compact)
  }
  return json
}

/**
 * One JSON value per distinct title, link and notes, each fitting in its own
 * attribute. "starts" names the occurrences it belongs to, so same-titled events
 * never share details. The URL field wins over a link in the notes.
 */
List<String> buildEventInfoJson(List<Map> events) {
  Map<List, List> starts = [:]
  events.each { Map event ->
    String summary = (event.summary ?: '').toString().trim().take(MAX_LISTED_SUMMARY_LENGTH)
    String link = findEventLink(event.url as String, event.description as String)
    String notes = (event.description ?: '').toString().replaceAll(/https?:\/\/\S+/, '').replaceAll(/\s+/, ' ').trim()
    if (notes.length() < MIN_NOTES_LENGTH) { notes = '' }
    if (link && link.length() > MAX_ATTRIBUTE_LENGTH / 2) { link = null }
    if (!summary || (!link && !notes)) { return }
    starts.get([summary, link, notes], []) << event.startMillis
  }

  return starts.entrySet().toList().take(MAX_EVENT_INFO_ATTRIBUTES).collect { entry ->
    def (summary, link, notes) = entry.key
    String json = JsonOutput.toJson([summary: summary, link: link, notes: notes, starts: entry.value])
    while (json.length() > MAX_ATTRIBUTE_LENGTH && notes) {
      notes = notes.take(Math.max(0, notes.length() - (json.length() - MAX_ATTRIBUTE_LENGTH)))
      json = JsonOutput.toJson([summary: summary, link: link, notes: notes, starts: entry.value])
    }
    json
  }
}

String findEventLink(String url, String description) {
  if (url && (url.startsWith('http://') || url.startsWith('https://'))) { return url }
  def matcher = (description ?: '') =~ /https?:\/\/[^\s<>"]+/
  return matcher.find() ? matcher.group().replaceAll(/[.,;:!?)\]]+$/, '') : null
}

/**
 * Reverses iCal TEXT escaping (RFC 5545 3.3.11): \\, \\; \\\\ and \\n.
 */
@groovy.transform.CompileStatic
String unescapeICalText(String text) {
  if (text == null) return null
  StringBuilder result = new StringBuilder()
  int i = 0
  while (i < text.length()) {
    String current = text.substring(i, i + 1)
    if (current == '\\' && i + 1 < text.length()) {
      String next = text.substring(i + 1, i + 2)
      result.append(next.equalsIgnoreCase('n') ? ' ' : next)
      i += 2
    } else {
      result.append(current)
      i++
    }
  }
  return result.toString()
}

// =============================================================================
// ICAL DATE PARSING UTILITIES
// =============================================================================
// These methods convert iCal date strings to Java ZonedDateTime objects.

/**
 * Parses an iCal date or datetime string into a ZonedDateTime object.
 *
 * iCal uses multiple date/time formats:
 * - Date only (all-day events): "20260130" (YYYYMMDD)
 * - Date with time: "20260130T090000" (YYYYMMDD'T'HHMMSS)
 *
 * Timezones can be provided as:
 * - Timezone ID: "America/New_York"
 * - GMT offset: "GMT-0400", "GMT+0530"
 * - UTC indicator: "Z"
 *
 * @param iCalDateString The date string from the iCal file
 * @param timezone       The timezone to use (default: America/New_York)
 * @return ZonedDateTime representing the parsed date/time
 */
@groovy.transform.CompileStatic
ZonedDateTime parseICalDateString(String iCalDateString, String timezone = "America/New_York") {
  // If the string is just a date (8 chars or less), append midnight time
  // Date-only format: "20260130" -> "20260130T000000"
  if (iCalDateString.size() <= 8) {
    iCalDateString = iCalDateString + "T000000"
  }

  // Handle UTC indicator (Z suffix in the date string itself)
  // Example: "20260130T090000Z"
  if (iCalDateString.endsWith('Z')) {
    DateTimeFormatter utcFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
    return ZonedDateTime.parse(iCalDateString, utcFormatter.withZone(ZoneId.of("UTC")))
  }

  // Try to determine the timezone format and parse accordingly
  ZonedDateTime parsedDateTime

  // Check if timezone is a GMT offset (e.g., "GMT-0400", "GMT+0530")
  if (timezone.startsWith("GMT")) {
    // Extract the offset part (e.g., "-0400" from "GMT-0400")
    String offsetPart = timezone.substring(3)  // Remove "GMT" prefix

    // Handle cases with no offset (just "GMT")
    if (offsetPart.isEmpty()) {
      offsetPart = "+0000"
    }

    // Format: "20260130T090000 -0400"
    // Pattern: yyyyMMdd'T'HHmmss X (X handles offset like -0400, +0530, etc.)
    DateTimeFormatter offsetFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss X")
    parsedDateTime = ZonedDateTime.parse(iCalDateString + " " + offsetPart, offsetFormatter.withZone(ZoneId.systemDefault()))
  } else {
    // Timezone is a timezone ID (e.g., "America/New_York", "Europe/London")
    // Pattern: yyyyMMdd'T'HHmmss VV (VV handles timezone IDs)
    DateTimeFormatter idFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss VV")
    parsedDateTime = ZonedDateTime.parse(iCalDateString + " " + timezone, idFormatter)
  }

  return parsedDateTime
}

/** Joins folded content lines (RFC 5545 3.1): continuations start with a space or tab. */
@groovy.transform.CompileStatic
List<String> unfoldICalLines(List<String> lines) {
  List<String> unfolded = []
  for (String line : lines) {
    if (unfolded && (line.startsWith(' ') || line.startsWith('\t'))) {
      unfolded[unfolded.size() - 1] = unfolded[unfolded.size() - 1] + line.substring(1)
    } else {
      unfolded.add(line)
    }
  }
  return unfolded
}

String hubTimeZoneId() {
  return location?.timeZone?.getID() ?: "America/New_York"
}

/**
 * Parses a DTSTART, EXDATE or RECURRENCE-ID value in any of its forms: date
 * only, UTC ("...Z"), with TZID, or floating (hub time).
 *
 * @return [date: ZonedDateTime, hasTime: Boolean, isUtc: Boolean], or null if unreadable
 */
Map parseICalDateProperty(String propertyName, String value) {
  String text = value.trim()
  try {
    if (text.length() <= 8) {
      return [date: parseICalDateString(text), hasTime: false, isUtc: false]
    }
    if (text.endsWith('Z')) {
      return [date: parseICalDateString(text), hasTime: true, isUtc: true]
    }
    String zoneParameter = propertyName.split(';').find { String part -> part.startsWith('TZID=') }
    String zone = zoneParameter ? zoneParameter.substring(5).replace('"', '') : hubTimeZoneId()
    try {
      return [date: parseICalDateString(text, zone), hasTime: true, isUtc: false]
    } catch (Exception e) {
      // e.g. Windows zone names such as "Eastern Standard Time"
      logWarn "Unknown time zone '${zone}', using the hub's zone"
      return [date: parseICalDateString(text, hubTimeZoneId()), hasTime: true, isUtc: false]
    }
  } catch (Exception e) {
    logWarn "Skipping unreadable calendar date '${text}': ${e.message}"
    return null
  }
}

/**
 * Converts a ZonedDateTime to a legacy Java Date object.
 * Useful for compatibility with older Hubitat methods.
 *
 * @param zonedDateTime The ZonedDateTime to convert
 * @return Legacy Date object
 */
@groovy.transform.CompileStatic
Date convertZonedDateTimeToDate(ZonedDateTime zonedDateTime) {
  return Date.from(zonedDateTime.toInstant())
}


// =============================================================================
// RECURRING EVENT CALCULATION
// =============================================================================
// These methods handle iCal RRULE (recurrence rules) to find the next occurrence.

/**
 * Calculates the next occurrence of a recurring event that is today or later.
 *
 * Supports FREQ=DAILY/WEEKLY/MONTHLY/YEARLY with INTERVAL, COUNT, UNTIL, BYDAY,
 * BYMONTHDAY, BYMONTH, BYSETPOS and WKST. Other rules (see
 * UNSUPPORTED_RULE_PARTS, and YEARLY BYDAY without BYMONTH) are not expanded;
 * only their first date is considered.
 *
 * @param seriesStart   DTSTART of the series, in the series' own zone
 * @param rule          The RRULE value, e.g. "FREQ=WEEKLY;BYDAY=MO,WE"
 * @param excluded      Epoch millis of occurrences removed or replaced
 * @param lookAheadDays Maximum days to look ahead
 * @param spanDays      Days each occurrence continues; one still under way is returned
 * @return The next occurrence, or null if there is none inside the window
 */
ZonedDateTime calculateNextRecurrence(
    ZonedDateTime seriesStart,
    String rule,
    List excluded,
    Integer lookAheadDays,
    Long spanDays = 0L
) {
  Map<String, String> parts = [:]
  rule.trim().toUpperCase().split(';').each { String part ->
    String[] pair = part.split('=')
    if (pair.size() == 2) { parts[pair[0]] = pair[1] }
  }
  Set<Long> skipped = excluded.collect { it as Long } as Set

  Boolean supported = parts.FREQ in ['DAILY', 'WEEKLY', 'MONTHLY', 'YEARLY'] &&
    !UNSUPPORTED_RULE_PARTS.any { String name -> parts.containsKey(name) } &&
    !(parts.FREQ == 'YEARLY' && parts.BYDAY && !parts.BYMONTH)
  if (!supported) {
    logWarn "Unsupported repeat rule, using its first date only: ${rule}"
    Boolean usable = !skipped.contains(seriesStart.toInstant().toEpochMilli()) &&
      isDateWithinDays(seriesStart, lookAheadDays)
    return usable ? seriesStart : null
  }

  Integer count = parts.COUNT ? parts.COUNT as Integer : 0
  // Without COUNT, earlier occurrences do not matter, so start near today.
  Long firstOffset = 0L
  if (!count) {
    Long elapsed = daysBetweenDates(seriesStart, ZonedDateTime.now(seriesStart.getZone()))
    firstOffset = Math.max(0L, elapsed - 2L - spanDays)
  }
  Long lastOffset = count ? MAX_RECURRENCE_DAYS as Long : firstOffset + lookAheadDays + 4L + spanDays

  Integer occurrences = 0
  for (Long offset = firstOffset; offset <= lastOffset; offset++) {
    ZonedDateTime candidate = seriesStart.plusDays(offset)
    // DTSTART is always the first occurrence.
    if (offset > 0 && !matchesRecurrence(candidate, seriesStart, parts)) { continue }
    if (parts.UNTIL && isAfterUntil(candidate, parts.UNTIL)) { return null }
    occurrences++
    if (count && occurrences > count) { return null }
    if (skipped.contains(candidate.toInstant().toEpochMilli()) || isDateBeforeToday(candidate.plusDays(spanDays))) { continue }
    if (isDateBeforeToday(candidate)) { return candidate }
    return isDateWithinDays(candidate, lookAheadDays) ? candidate : null
  }
  return null
}

Boolean isAfterUntil(ZonedDateTime candidate, String until) {
  if (until.length() <= 8) {
    // yyyyMMdd strings sort in date order.
    return candidate.format(DateTimeFormatter.ofPattern('yyyyMMdd')) > until
  }
  return candidate.toInstant().isAfter(parseICalDateString(until, candidate.getZone().getId()).toInstant())
}

/** Whether the series that began on {@code start} has an occurrence on {@code date}. */
Boolean matchesRecurrence(ZonedDateTime date, ZonedDateTime start, Map<String, String> rule) {
  Integer interval = Math.max(1, (rule.INTERVAL ?: '1') as Integer)
  List<Integer> months = rule.BYMONTH ? rule.BYMONTH.split(',').collect { it as Integer } : []
  if (months && !months.contains(date.getMonthValue())) { return false }
  List<String> weekdays = rule.BYDAY ? rule.BYDAY.split(',').toList() : []

  switch (rule.FREQ) {
    case 'DAILY':
      return daysBetweenDates(start, date) % interval == 0 &&
        (!weekdays || weekdays.any { String token -> ICAL_WEEKDAYS[token[-2..-1]] == date.getDayOfWeek().getValue() }) &&
        (!rule.BYMONTHDAY || matchesDayOfMonth(date, start, rule))

    case 'WEEKLY':
      Integer weekStart = ICAL_WEEKDAYS[rule.WKST ?: 'MO']
      Long weeks = (startOfWeek(date, weekStart) - startOfWeek(start, weekStart)).intdiv(7)
      Integer day = date.getDayOfWeek().getValue()
      return weeks % interval == 0 &&
        (weekdays ? weekdays.any { String token -> ICAL_WEEKDAYS[token] == day } : day == start.getDayOfWeek().getValue())

    case 'MONTHLY':
      Integer elapsedMonths = (date.getYear() - start.getYear()) * 12 + date.getMonthValue() - start.getMonthValue()
      return elapsedMonths % interval == 0 && matchesDayOfMonth(date, start, rule)

    case 'YEARLY':
      return (date.getYear() - start.getYear()) % interval == 0 &&
        (months || date.getMonthValue() == start.getMonthValue()) &&
        matchesDayOfMonth(date, start, rule)
  }
  return false
}

/** Calendar days from one date to another, ignoring the time of day. */
Long daysBetweenDates(ZonedDateTime from, ZonedDateTime to) {
  return to.toLocalDate().toEpochDay() - from.toLocalDate().toEpochDay()
}

/** Epoch day of the first day of the week containing {@code date}. */
Long startOfWeek(ZonedDateTime date, Integer weekStart) {
  return date.toLocalDate().toEpochDay() - ((date.getDayOfWeek().getValue() - weekStart + 7) % 7)
}

/** Applies BYMONTHDAY, BYDAY (with ordinals such as 2TU or -1FR) and BYSETPOS within a month. */
Boolean matchesDayOfMonth(ZonedDateTime date, ZonedDateTime start, Map<String, String> rule) {
  if (!rule.BYDAY && !rule.BYMONTHDAY) { return date.getDayOfMonth() == start.getDayOfMonth() }

  Integer length = date.toLocalDate().lengthOfMonth()
  List<Integer> candidates = (1..length).findAll { Integer day ->
    Boolean onMonthDay = !rule.BYMONTHDAY || rule.BYMONTHDAY.split(',').any { String value ->
      Integer wanted = value as Integer
      day == (wanted > 0 ? wanted : length + wanted + 1)
    }
    Integer weekday = date.withDayOfMonth(day).getDayOfWeek().getValue()
    Boolean onWeekday = !rule.BYDAY || rule.BYDAY.split(',').any { String token ->
      if (ICAL_WEEKDAYS[token[-2..-1]] != weekday) { return false }
      if (token.length() == 2) { return true }
      Integer ordinal = token.substring(0, token.length() - 2) as Integer
      Integer position = ordinal > 0 ? (day - 1).intdiv(7) + 1 : -((length - day).intdiv(7) + 1)
      return position == ordinal
    }
    onMonthDay && onWeekday
  }

  if (rule.BYSETPOS) {
    candidates = rule.BYSETPOS.split(',').collect { String value ->
      Integer position = value as Integer
      Integer index = position > 0 ? position - 1 : candidates.size() + position
      index >= 0 && index < candidates.size() ? candidates[index] : null
    }
  }
  return candidates.contains(date.getDayOfMonth())
}


// =============================================================================
// DATE COMPARISON UTILITY METHODS
// =============================================================================
// These helper methods compare dates to determine relative timing.
// All methods are CompileStatic for performance optimization.

/**
 * Returns the start of today (midnight) as a ZonedDateTime.
 * This is a helper used by multiple comparison methods.
 *
 * @return ZonedDateTime representing the very start of today
 */
@groovy.transform.CompileStatic
private ZonedDateTime getStartOfToday() {
  return ZonedDateTime.now()
    .withHour(0)
    .withMinute(0)
    .withSecond(0)
    .withNano(0)
}

/**
 * Checks if the given date falls within a specified number of days from now.
 *
 * @param dateToCheck The date to check
 * @param numberOfDays The number of days in the window
 * @return true if the date is between now and (now + numberOfDays)
 */
@groovy.transform.CompileStatic
Boolean isDateWithinDays(ZonedDateTime dateToCheck, Integer numberOfDays) {
  // Calculate the window boundaries
  ZonedDateTime windowStart = getStartOfToday().minusNanos(1)  // Just before midnight
  ZonedDateTime windowEnd = windowStart.plusDays(numberOfDays)

  // Check if date falls within the window (inclusive)
  return dateToCheck >= windowStart && dateToCheck <= windowEnd
}

/**
 * Checks if the given date is more than 7 days in the future.
 *
 * @param dateToCheck The date to check
 * @return true if the date is more than a week away
 */
@groovy.transform.CompileStatic
Boolean isDateMoreThanOneWeekAway(ZonedDateTime dateToCheck) {
  return dateToCheck.isAfter(ZonedDateTime.now().plusWeeks(1))
}

/**
 * Checks if the given date is today or in the future.
 * Used to filter out past events.
 *
 * @param dateToCheck The date to check
 * @return true if the date is today or later
 */
@groovy.transform.CompileStatic
Boolean isDateTodayOrLater(ZonedDateTime dateToCheck) {
  ZonedDateTime startOfToday = getStartOfToday().minusNanos(1)
  return dateToCheck.isAfter(startOfToday)
}

/**
 * Checks if the given date is before today (in the past).
 * Used when calculating recurring event occurrences.
 *
 * @param dateToCheck The date to check
 * @return true if the date is before the start of today
 */
@groovy.transform.CompileStatic
Boolean isDateBeforeToday(ZonedDateTime dateToCheck) {
  return dateToCheck.isBefore(getStartOfToday())
}

/**
 * Checks if the given date is less than 7 days in the future.
 *
 * @param dateToCheck The date to check
 * @return true if the date is within the next week
 */
@groovy.transform.CompileStatic
Boolean isDateWithinOneWeek(ZonedDateTime dateToCheck) {
  return dateToCheck.isBefore(ZonedDateTime.now().plusWeeks(1))
}

/**
 * Checks if the given date falls on today's date.
 *
 * @param dateToCheck The date to check
 * @return true if the date is today
 */
@groovy.transform.CompileStatic
Boolean isDateToday(ZonedDateTime dateToCheck) {
  if (dateToCheck == null) return false

  ZonedDateTime todayStart = getStartOfToday().minusNanos(1)
  ZonedDateTime todayEnd = todayStart.plusDays(1).minusNanos(1)

  return dateToCheck >= todayStart && dateToCheck <= todayEnd
}

/**
 * Checks if the given date falls on tomorrow's date.
 *
 * @param dateToCheck The date to check
 * @return true if the date is tomorrow
 */
@groovy.transform.CompileStatic
Boolean isDateTomorrow(ZonedDateTime dateToCheck) {
  if (dateToCheck == null) return false

  ZonedDateTime tomorrowStart = getStartOfToday().plusDays(1).minusNanos(1)
  ZonedDateTime tomorrowEnd = tomorrowStart.plusDays(1).minusNanos(1)

  return dateToCheck >= tomorrowStart && dateToCheck <= tomorrowEnd
}

/**
 * Checks if two dates fall on the same calendar day.
 * Used to group events by day for announcements.
 *
 * @param referenceDate The reference date (e.g., the first event's date)
 * @param dateToCompare The date to compare against the reference
 * @return true if both dates are on the same day
 */
@groovy.transform.CompileStatic
Boolean areDatesOnSameDay(ZonedDateTime referenceDate, ZonedDateTime dateToCompare) {
  if (referenceDate == null || dateToCompare == null) return false

  ZonedDateTime dayStart = referenceDate.withHour(0).withMinute(0).withSecond(0).withNano(0).minusNanos(1)
  ZonedDateTime dayEnd = dayStart.plusDays(1).minusNanos(1)

  return dateToCompare >= dayStart && dateToCompare <= dayEnd
}
