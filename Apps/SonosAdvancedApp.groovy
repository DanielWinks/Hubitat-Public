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

import groovy.transform.Field
import groovy.transform.CompileStatic
import com.hubitat.app.ChildDeviceWrapper
import com.hubitat.app.DeviceWrapper
import com.hubitat.app.InstalledAppWrapper
import com.hubitat.app.exception.UnknownDeviceTypeException
import com.hubitat.hub.domain.Event
import com.hubitat.hub.domain.Location
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.util.XmlSlurper
import groovy.util.slurpersupport.GPathResult
import java.io.ByteArrayOutputStream
import java.io.StringWriter
import hubitat.scheduling.AsyncResponse
import org.apache.commons.lang3.StringEscapeUtils
import org.apache.commons.lang3.StringUtils
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.Collections
import java.util.TreeSet
import java.util.UUID
import java.util.Random
import java.math.BigDecimal
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.math.RoundingMode
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import org.quartz.CronExpression

// =============================================================================
// Library: Utilities and Logging (inlined)
// =============================================================================
// Levels from most to least detailed. Diagnostic logs everything: trace, execution timers and payloads.
@Field static final List<String> APP_LOG_LEVELS = ['diagnostic', 'trace', 'debug', 'info', 'warn', 'error', 'off']
@Field static final String GROUP_MANAGEMENT_RESULTS_KEY = 'groupManagementResults'
@Field static final DateTimeFormatter APP_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern('yyyy-MM-dd HH:mm:ss')
@Field static final JsonSlurper SHARED_JSON_SLURPER = new JsonSlurper()

JsonSlurper getSharedJsonSlurper() {
  return SHARED_JSON_SLURPER
}

ZoneId hubZoneId() {
  return location?.timeZone ? ZoneId.of(location.timeZone.ID) : ZoneId.systemDefault()
}

Clock hubClock() {
  return Clock.system(hubZoneId())
}

Instant hubNowInstant() {
  return hubClock().instant()
}

Long millisSince(Long epochMillis) {
  if(epochMillis == null) { return null }
  return Duration.between(Instant.ofEpochMilli(epochMillis), hubNowInstant()).toMillis()
}

DayOfWeek parseDayOfWeek(String value) {
  if(!value) { return DayOfWeek.SUNDAY }
  String normalized = value.trim().toLowerCase(Locale.ROOT)
  switch(normalized) {
    case 'sunday': return DayOfWeek.SUNDAY
    case 'monday': return DayOfWeek.MONDAY
    case 'tuesday': return DayOfWeek.TUESDAY
    case 'wednesday': return DayOfWeek.WEDNESDAY
    case 'thursday': return DayOfWeek.THURSDAY
    case 'friday': return DayOfWeek.FRIDAY
    case 'saturday': return DayOfWeek.SATURDAY
    case 'sun': return DayOfWeek.SUNDAY
    case 'mon': return DayOfWeek.MONDAY
    case 'tue': return DayOfWeek.TUESDAY
    case 'wed': return DayOfWeek.WEDNESDAY
    case 'thu': return DayOfWeek.THURSDAY
    case 'fri': return DayOfWeek.FRIDAY
    case 'sat': return DayOfWeek.SATURDAY
    default: return DayOfWeek.SUNDAY
  }
}

ZonedDateTime nextWeeklyOccurrence(LocalTime time, DayOfWeek dayOfWeek, ZoneId zone) {
  ZonedDateTime nowDateTime = ZonedDateTime.now(hubClock())
  ZonedDateTime candidate = nowDateTime.with(time).with(TemporalAdjusters.nextOrSame(dayOfWeek))
  if(candidate.isBefore(nowDateTime)) {
    candidate = candidate.plusWeeks(1)
  }
  return candidate
}

ZonedDateTime atInstallTime(Date installTime, ZoneId zone) {
  LocalTime time = LocalTime.of(installTime.hours, installTime.minutes)
  return ZonedDateTime.of(ZonedDateTime.now(Clock.system(zone)).toLocalDate(), time, zone)
}

Boolean isValidSonosRecurrence(String recurrence) {
  return recurrence in ['ONCE', 'DAILY', 'WEEKDAYS', 'WEEKENDS']
}

String logPrefix() { return app ? (app.label ?: app.name).toString() : '' }
// Messages are taken as Object so a GString is only rendered when its level is enabled.
void logError(Object message) { if(loggingEnabled('error')) { log.error("${logPrefix()}: ${message}") } }
void logWarn(Object message) { if(loggingEnabled('warn')) { log.warn("${logPrefix()}: ${message}") } }
void logInfo(Object message) { if(loggingEnabled('info')) { log.info("${logPrefix()}: ${message}") } }
void logDebug(Object message) { if(loggingEnabled('debug')) { log.debug("${logPrefix()}: ${message}") } }
void logTrace(Object message) { if(loggingEnabled('trace')) { log.trace("${logPrefix()}: ${message}") } }
/** The finest detail: per-step breadcrumbs that only Diagnostic shows. */
void logDiagnostic(Object message) { if(loggingEnabled('diagnostic')) { log.trace("${logPrefix()}: [diagnostic] ${message}") } }

/** Log the payload when payload logging is on; otherwise the short message at debug. */
void logPayloadAtTrace(Object debugMessage, Object payloadMessage) {
  if(upnpPayloadsEnabled()) {
    log.trace("${logPrefix()}: ${payloadMessage}")
  } else {
    logDebug(debugMessage)
  }
}

/** Execution timers log every timed step's duration, at any level. */
Boolean executionTimersEnabled() {
  return settings?.logExecutionTimers == true || getConfiguredLogLevel() == 'diagnostic'
}

/** UPnP and WebSocket payloads are logged whole, at any level. */
Boolean upnpPayloadsEnabled() {
  return settings?.logUpnpPayloads == true || getConfiguredLogLevel() == 'diagnostic'
}

/** Log one timed step's duration when execution timers are on. */
void logExecutionTimer(String name, Long elapsedMs) {
  if(executionTimersEnabled()) { log.debug("${logPrefix()}: [timer] ${name} took ${elapsedMs} ms") }
}

// =============================================================================
// Child logging override
// "Override child logging preference" makes every Sonos Advanced child device log at this app's level and with
// its timer and payload options. Each device keeps the override in memory only; its own preference is untouched.
// A device that has none in memory (a reboot or code save emptied it) asks childLoggingOverride() once.
// =============================================================================
/** The override children apply, or an empty map while it is off. A child entry point: reads settings only. */
Map childLoggingOverride() {
  if(settings?.overrideChildLogging != true) { return [:] }
  return [level: getConfiguredLogLevel(), executionTimers: settings?.logExecutionTimers == true,
    upnpPayloads: settings?.logUpnpPayloads == true]
}

/** Push the current override, or its removal, to every child device from an execution of its own. */
void queueChildLoggingOverridePush() {
  runInMillis(1, 'pushChildLoggingOverride', [overwrite: true])
}

void pushChildLoggingOverride() {
  Map override = childLoggingOverride()
  Integer pushed = 0
  (app.getChildDevices() ?: []).each { ChildDeviceWrapper child ->
    try {
      if(!child?.getTypeName()?.toString()?.startsWith('Sonos Advanced')) { return }
      child.setLoggingOverride(override)
      pushed++
    } catch(Exception e) {
      logDebug("Could not pass the logging override to ${child.getDeviceNetworkId()}: ${e.message}")
    }
  }
  logDebug(override.isEmpty() ? "Child logging override cleared on ${pushed} device(s)" :
    "Child logging override (${override.level}) applied to ${pushed} device(s)")
}

String getConfiguredLogLevel() {
  if(settings?.logLevel != null) { return normalizeLogLevel(settings.logLevel.toString()) }
  if(settings?.logEnable == false) { return 'off' }
  if(settings?.traceLogEnable == true) { return 'trace' }
  if(settings?.debugLogEnable == true) { return 'debug' }
  return 'info'
}

String normalizeLogLevel(String level) {
  String normalized = level?.toLowerCase(Locale.ROOT)
  return APP_LOG_LEVELS.contains(normalized) ? normalized : 'info'
}

Boolean loggingEnabled(String messageLevel) {
  Integer configuredRank = APP_LOG_LEVELS.indexOf(getConfiguredLogLevel())
  Integer messageRank = APP_LOG_LEVELS.indexOf(messageLevel)
  return configuredRank >= 0 && messageRank >= configuredRank && messageRank < APP_LOG_LEVELS.indexOf('off')
}

/** Apply a changed preference during the submitOnChange page refresh. */
void applyLogLevelChange() {
  String selectedLevel = getConfiguredLogLevel()
  if(state.logLevel == null) {
    // Use the previous boolean preferences as the migration baseline.
    state.logLevel = selectedLevel
    return
  }

  String previousLevel = normalizeLogLevel(state.logLevel.toString())
  if(previousLevel == selectedLevel) { return }

  state.logLevel = selectedLevel
  // An active override carries this level, so the children must hear about the change.
  if(settings?.overrideChildLogging == true) { queueChildLoggingOverridePush() }
  String changeMessage = "Logging level changed from ${previousLevel} to ${selectedLevel}"
  switch(selectedLevel) {
    case 'warn': log.warn("${app.label ?: app.name}: ${changeMessage}"); break
    case 'error': log.error("${app.label ?: app.name}: ${changeMessage}"); break
    case 'off': log.warn("${app.label ?: app.name}: ${changeMessage}"); break
    default: log.info("${app.label ?: app.name}: ${changeMessage}")
  }
}

// Error logging for already-stringified JSON/XML payloads. Call sites in this app
// pass strings (e.g. "Request ErrorJson: ${response.getErrorJson()}"), so only the
// String forms are needed here.
void logErrorJson(String message) { logError(message) }
void logErrorXml(String message) { logError(message) }

Integer convertHexToInt(String hex) { Integer.parseInt(hex,16) }

String convertHexToIP(String hex) {
	[convertHexToInt(hex[0..1]),convertHexToInt(hex[2..3]),convertHexToInt(hex[4..5]),convertHexToInt(hex[6..7])].join(".")
}

@Field static final List<Integer> DEFAULT_HTTP_RETRY_DELAYS_SECONDS = [60, 180, 300]
@Field static final Integer DEFAULT_MAX_HTTP_RETRY_ATTEMPTS = 3
@Field static final String LOCAL_CONTROL_API_KEY = '123e4567-e89b-12d3-a456-426655440000'

Integer getHttpStatusCode(AsyncResponse response) {
  if (response == null) return null
  Object statusObj = response.status
  if (statusObj == null) return null

  if (statusObj instanceof Number) {
    return (statusObj as Number).intValue()
  }

  try {
    String statusText = statusObj.toString()
    // Try direct integer conversion first
    try {
      return statusText.toInteger()
    } catch (Exception ignored) {
      // Fallback: extract first 3-digit HTTP status code from text like "200 OK"
      java.util.regex.Matcher matcher = (statusText =~ /(\d{3})/)
      if (matcher.find()) {
        return matcher.group(1).toInteger()
      }
      return null
    }
  } catch (Exception e) {
    return null
  }
}

Boolean handleAsyncHttpFailureWithRetry(
  AsyncResponse response,
  Map retryData,
  List<Integer> retryDelays = DEFAULT_HTTP_RETRY_DELAYS_SECONDS,
  Integer maxRetries = DEFAULT_MAX_HTTP_RETRY_ATTEMPTS,
  String customErrorMessage = null
) {
  Integer currentAttempt = (retryData?.attempt ?: 1) as Integer
  Integer retryIndex = currentAttempt - 1
  Integer statusCode = getHttpStatusCode(response)
  String errorDetails = customErrorMessage ?: (response?.hasError() == true ?
    "HTTP request error: ${response.getErrorMessage()}" :
    (statusCode != null ? "HTTP request returned status ${statusCode} (expected 200 OK)" :
      (response == null ? 'HTTP request returned no response' : 'HTTP request returned no status code')))
  logError("${errorDetails} (attempt ${currentAttempt} of ${maxRetries + 1})")

  if (retryData?.retryable == true && retryIndex < maxRetries && retryIndex < retryDelays.size()) {
    Integer retryDelaySeconds = retryDelays[retryIndex]
    Map nextRetryData = new LinkedHashMap(retryData)
    if(retryData.params instanceof Map) { nextRetryData.params = new LinkedHashMap(retryData.params as Map) }
    nextRetryData.attempt = currentAttempt + 1
    nextRetryData.attemptId = UUID.randomUUID().toString()
    String delayDescription = retryDelaySeconds >= 60 ?
        "${retryDelaySeconds / 60} minute(s)" : "${retryDelaySeconds} second(s)"
    logWarn("Scheduling retry attempt ${currentAttempt + 1} of ${maxRetries + 1} in ${delayDescription}")
    runIn(retryDelaySeconds, 'executeLocalControlRetry', [data: nextRetryData, overwrite: false])
    return true
  } else {
    logError('Local HTTP retry limit reached; no further retries will be scheduled.')
    return false
  }
}


definition(
  name: 'Sonos Advanced Controller',
  version: '0.22.0',
  namespace: 'dwinks',
  author: 'Daniel Winks',
  category: 'Audio',
  menu: 'Integrations',
  description: 'Sonos speaker integration with advanced functionality, such as non-interrupting announcements and grouping control',
  iconUrl: '',
  iconX2Url: '',
  installOnOpen: false,
  iconX3Url: '',
  singleThreaded: false,
  importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Apps/SonosAdvancedApp.groovy'
)

preferences {
  page(name: 'mainPage', install: true, uninstall: true)
}

// =============================================================================
// Fields
// =============================================================================
@Field static final String LEGACY_DISCOVERY_SECONDARIES_STATE_KEY = 'discoveredSonosSecondaries'
@Field static final String PENDING_PLAYER_PROVISIONING_REQUESTS_KEY = 'pendingPlayerProvisioningRequests'
@Field static final String PLAYER_PROVISIONING_REQUEST_STATUS_KEY = 'playerProvisioningRequestStatus'
@Field static final String PENDING_GROUP_CONFIGURATION_REQUESTS_KEY = 'pendingGroupConfigurationRequests'
@Field static final String DISCOVERY_MANAGEMENT_CHILD_ID_STATE_KEY = 'discoveryManagementChildInstanceId'
@Field static final String PLAYLISTS_CHILD_APP_NAME = 'Sonos Advanced Controller - Playlists'
@Field static final String FAVORITES_CHILD_APP_NAME = 'Sonos Advanced Controller - Favorites'
@Field static final String CATALOG_SNAPSHOTS_MEMORY_KEY = 'catalogSnapshots'
@Field static final String UNMUTE_RESTORE_LEVELS_MEMORY_KEY = 'unmuteRestoreLevels'
/** Latest play-mode values published to each player, so racing switch syncs always send the newest state. */
@Field static final String PLAY_MODE_LATEST_MEMORY_KEY = 'playModeLatest'
/** Latest battery fields by player RINCON from the household topology; kept out of the topology snapshot. */
@Field static final String BATTERY_BY_RINCON_MEMORY_KEY = 'batteryByRincon'
/** Play-mode attributes a player's Crossfade, Shuffle and Repeat component switches mirror. */
@Field static final List<String> PLAY_MODE_CONTROL_ATTRIBUTES = ['currentCrossfadeMode', 'currentShuffleMode', 'currentRepeatOneMode', 'currentRepeatAllMode'].asImmutable()
@Field static final String GROUP_COMMAND_INBOX_MEMORY_KEY = 'groupCommandInbox'
/** Latest answer of each speaker (by player ID) to a request to join or leave a group: [error, at]; error null = accepted. */
@Field static final String GROUP_REQUEST_RESULTS_MEMORY_KEY = 'groupRequestResults'
@Field static final Long GROUP_COMMAND_INBOX_STALE_MS = 30_000L
@Field static final String GROUP_ANNOUNCEMENT_SUBMISSIONS_KEY = 'groupAnnouncementSubmissions'
@Field static final Integer GROUP_ANNOUNCEMENT_GAP_SECONDS = 60
@Field static final Long GROUP_ANNOUNCEMENT_APP_LOADED_AT = Instant.now().toEpochMilli()
@Field static final List<String> ANNOUNCEMENT_MODE_VALUES = [
  'automatic', 'alwaysNonInterrupting', 'alwaysCoordinatorStream'
].asImmutable()
@Field static final List<Map<String, String>> ANNOUNCEMENT_COMMAND_SPECS = [
  [command: 'speak', setting: 'announcementMode_speak', label: 'speak', legacy: 'groupAnnouncementMode',
    description: 'Method used by speak() on player and group devices.'],
  [command: 'playText', setting: 'announcementMode_playText', label: 'playText', legacy: 'groupAnnouncementMode',
    description: 'Method used by playText() on player and group devices.'],
  [command: 'playTextAndRestore', setting: 'announcementMode_playTextAndRestore', label: 'playTextAndRestore', legacy: 'groupAnnouncementMode',
    playerDefault: 'alwaysNonInterrupting', groupDefault: 'alwaysNonInterrupting',
    description: 'Method used by playTextAndRestore() on player and group devices.'],
  [command: 'playTextAndResume', setting: 'announcementMode_playTextAndResume', label: 'playTextAndResume', legacy: 'groupAnnouncementMode',
    playerDefault: 'alwaysNonInterrupting', groupDefault: 'alwaysNonInterrupting',
    description: 'Method used by playTextAndResume() on player and group devices.'],
  [command: 'playHighPriorityTTS', setting: 'announcementMode_playHighPriorityTTS', label: 'playHighPriorityTTS', legacy: 'highPriorityAnnouncementMode',
    description: 'Method used by playHighPriorityTTS() on player and group devices.'],
  [command: 'playTrack', setting: 'announcementMode_playTrack', label: 'playTrack', legacy: 'groupAnnouncementMode',
    groupDefault: 'alwaysCoordinatorStream',
    description: 'Method used by playTrack() on player and group devices. Until you choose one, groups load the track on the coordinator.'],
  [command: 'playTrackAndRestore', setting: 'announcementMode_playTrackAndRestore', label: 'playTrackAndRestore', legacy: 'groupAnnouncementMode',
    playerDefault: 'alwaysNonInterrupting',
    description: 'Method used by playTrackAndRestore() on player and group devices. Until you choose one, groups keep the earlier normal priority method.'],
  [command: 'playTrackAndResume', setting: 'announcementMode_playTrackAndResume', label: 'playTrackAndResume', legacy: 'groupAnnouncementMode',
    playerDefault: 'alwaysNonInterrupting',
    description: 'Method used by playTrackAndResume() on player and group devices. Until you choose one, groups keep the earlier normal priority method.'],
  [command: 'playHighPriorityTrack', setting: 'announcementMode_playHighPriorityTrack', label: 'playHighPriorityTrack', legacy: 'highPriorityAnnouncementMode',
    description: 'Method used by playHighPriorityTrack() on player and group devices.'],
  [command: 'enqueueLowPriorityTrack', setting: 'announcementMode_enqueueLowPriorityTrack', label: 'enqueueLowPriorityTrack', legacy: 'groupAnnouncementMode',
    description: 'Method used by enqueueLowPriorityTrack() on group devices.']
].asImmutable()
@Field static final List<String> ANNOUNCEMENT_MODE_SETTING_NAMES = [
  'announcementMode_speak', 'announcementMode_playText', 'announcementMode_playTextAndRestore',
  'announcementMode_playTextAndResume', 'announcementMode_playHighPriorityTTS',
  'announcementMode_playTrack', 'announcementMode_playTrackAndRestore', 'announcementMode_playTrackAndResume',
  'announcementMode_playHighPriorityTrack', 'announcementMode_enqueueLowPriorityTrack'
].asImmutable()
@Field static final String CHILD_MANAGED_SETTINGS_STATE_KEY = 'childManagedSettings'
@Field static final List<String> CHILD_MANAGED_SETTING_NAMES = [
  'maximumTtsRetention', 'groupAnnouncementMode', 'highPriorityAnnouncementMode',
  'announcementMode_speak', 'announcementMode_playText', 'announcementMode_playTextAndRestore',
  'announcementMode_playTextAndResume', 'announcementMode_playHighPriorityTTS',
  'announcementMode_playTrack', 'announcementMode_playTrackAndRestore', 'announcementMode_playTrackAndResume',
  'announcementMode_playHighPriorityTrack', 'announcementMode_enqueueLowPriorityTrack',
  'queueChimeSeparatelyFromTTS', 'suppressChimeOnSuccessiveTTS',
  'enableAlarmManagement', 'enableAlarmSwitches', 'autoCheckUpdates', 'autoInstallUpdates',
  'updateCheckFrequency', 'autoInstallTime', 'autoInstallNextOccurrence', 'autoInstallDayOfWeek',
  'hubSecurityUsername', 'hubSecurityPassword'
].asImmutable()

@Field static final String LOCAL_CONTROL_RETRY_DATA_KEY = '_localControlRetryRequest'
// Hub login sessions expire; re-login when the cached cookie is older than this.
@Field static final Long HUB_COOKIE_MAX_AGE_MS = Duration.ofMinutes(10).toMillis()
// The hub-admin session cookie lives only in static app memory (appMemory()); a reboot or code save empties it.
@Field static final String HUB_SESSION_MEMORY_KEY = 'hubSession'
@Field static final String MAINTENANCE_WORK_KEY = 'maintenanceWork'
@Field static final Long MAINTENANCE_STEP_DEADLINE_MS = 420000L
@Field static final String PRIMARY_APP_NAME = 'Sonos Advanced Controller'
/** The updater installs only code served from this project's GitHub releases. */
@Field static final String UPDATE_LOCATION_PREFIX = 'https://github.com/DanielWinks/Hubitat-Public/releases/download/'
// A fork changes the repository in PACKAGE_MANIFEST_URL and UPDATE_LOCATION_PREFIX together. The hub compiler rejects one
// @Field static initializer that refers to another, so each is a literal.
@Field static final String PACKAGE_MANIFEST_URL = 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/PackageManifests/SonosAdvancedController/packageManifest.json'
@Field static final String ZGT_LAST_REPORT_STATE_KEY = 'zgtLastReport'
@Field static final String ZGT_PAYLOAD_STATE_KEY = 'zgtPayload'
@Field static final String PLAYER_PREFERENCES_BY_DNI_STATE_KEY = 'playerPreferencesByDni'
@Field static final String GROUP_PREFERENCES_BY_DNI_STATE_KEY = 'groupPreferencesByDni'
@Field static final String READY_FOR_ZGT_STATE_KEY = 'readyForZgt'
// One-time migrations per code revision. Bump CODE_REVISION when a change needs configure()-style work on installed
// hubs (pruning, reinitialising children, rewriting stored data) and add a step to runCodeRevisionMigration().
// updated() does not run when code is saved, so the first inbound child call after a code load notices the newer
// revision (see checkCodeRevision) and schedules the migration once; the applied revision is kept in state.
@Field static final Integer CODE_REVISION = 7
@Field static final String SAC_RELEASE = '0.22.0'
@Field static final String PLAYER_SCHEMA_MEMORY_KEY = 'playerReportSchema'
@Field static final Long PLAYER_SCHEMA_RECHECK_MS = 60000L
// Handlers of schedules registered by older versions; the methods no longer exist (see migrateCodeRevision2).
@Field static final List<String> RETIRED_SCHEDULE_HANDLERS = [
  'refreshStaticDriverActivePlayerRoster',
  'drainAnnouncementPolicyRefreshQueue',
  'appGetFavoritesLocal',
  'refreshFavoritesAndPlaylists'
].asImmutable()
@Field static final String CODE_REVISION_STATE_KEY = 'codeRevisionApplied'
@Field static final String CODE_REVISION_CHECKED_MEMORY_KEY = 'codeRevisionChecked'
// A newly elected subscriber must deliver its first setZgtPayload within this window or it is evicted.
@Field static final Long ZGT_ELECTION_PAYLOAD_TIMEOUT_MS = 300000L
// A player told to release its ZGT subscription is not told again inside this window.
@Field static final Long ZGT_RELEASE_COOLDOWN_MS = 60000L
@Field static final String ZGT_RELEASE_REQUESTS_MEMORY_KEY = 'zgtReleaseRequests'
// Last time a dropped ZGT payload was reported at warn level (throttle for the no-election diagnostic).
@Field static final String ZGT_DROP_LOG_MEMORY_KEY = 'zgtDropLog'
@Field static final String HUB_LOAD_WARNING_MEMORY_KEY = 'hubLoadWarning'
@Field static final Long HUB_LOAD_WARNING_INTERVAL_MS = 60000L
// Refused child events are dropped, not retried. Once the hub has accepted this app's events for this long, every
// player is set up again, one at a time, so full state replaces what was dropped.
@Field static final Long HUB_LOAD_RECOVERY_QUIET_MS = 300000L
// The least time between two recoveries, so a recovery that itself draws refusals cannot repeat back to back.
@Field static final Long HUB_LOAD_RECOVERY_MIN_INTERVAL_MS = 1800000L
// While another startup session runs, the recovery waits this long before checking again.
@Field static final Long HUB_LOAD_RECOVERY_BUSY_RETRY_MS = 60000L
// A recovery session waits at least this long after one player finishes before starting the next.
@Field static final Long HUB_LOAD_RECOVERY_PLAYER_GAP_MS = 30000L
@Field static final String HUB_LOAD_RECOVERY_REASON = 'hubLoadRecovery'
// A full setup clears a player's announcements, commands and fades, so the recovery sets up a busy player only
// once it is idle: it checks again after this long, and leaves a player still busy after the longest wait alone.
@Field static final Long HUB_LOAD_RECOVERY_IDLE_RECHECK_MS = 15000L
@Field static final Long HUB_LOAD_RECOVERY_IDLE_WAIT_MAX_MS = 600000L
@Field static final Long ZGT_DROP_LOG_INTERVAL_MS = 60000L
// Set in app memory when an election is made (or the stored one is cleared at startup). App memory is empty after a
// hub reboot, so an election stored without this marker is from before the reboot and must not answer anyone.
@Field static final String ZGT_ELECTION_SESSION_MEMORY_KEY = 'zgtElectionSession'
// Players this app told to proceed and has not since told to wait or release: the only ones that can hold a ZGT
// subscription because of an election, so a plain `wait` for anyone else needs no driver call. Re-derivable memory: it
// is empty after a hub start, when every player's subscriptions are gone too.
@Field static final String ZGT_GRANTED_MEMORY_KEY = 'zgtGrantedPlayers'
@Field static final String ZGT_FAILED_CANDIDATES_MEMORY_KEY = 'zgtFailedCandidates'
@Field static final String ZGT_REELECTION_SWEEP_MEMORY_KEY = 'zgtReelectionSweep'
@Field static final String ZGT_HEALTH_PROBE_MEMORY_KEY = 'zgtHealthProbe'
@Field static final String ZGT_LAST_UPDATE_AT_MEMORY_KEY = 'zgtLastUpdateAt'
@Field static final String AVT_DEST_OWNER_MEMORY_KEY = 'avtDestOwner'
@Field static final Long ZGT_HEALTH_PROBE_INTERVAL_MS = 240000L
@Field static final Integer ZGT_HEALTH_CONFIRM_SECONDS = 5
@Field static final String ZGT_GET_STATE_SOAP_BODY = '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:GetZoneGroupState xmlns:u="urn:schemas-upnp-org:service:ZoneGroupTopology:1"/></s:Body></s:Envelope>'
// Volume recalculation requests merge into one pending request per burst.
@Field static final String PENDING_VOLUME_RECALC_MEMORY_KEY = 'pendingVolumeRecalculation'
@Field static final String PLAYER_STARTUP_SESSION_MEMORY_KEY = 'playerStartupSession'
// DNIs of the players the last disabled check saw disabled; kept in state so a code save cannot hide a re-enable.
@Field static final String DISABLED_PLAYERS_STATE_KEY = 'disabledPlayers'
// Players a topology report queued that still have not been set up: dni -> [attempts, nextAt].
@Field static final String PLAYER_STARTUP_RETRY_MEMORY_KEY = 'playerStartupRetry'
// The wait after each topology-driven attempt; the last one repeats, so a speaker is never given up on.
@Field static final List<Long> STARTUP_RETRY_DELAYS_MS = [120000L, 240000L, 480000L, 960000L, 1920000L, 3600000L].asImmutable()
// The player's restore flow (SOAP calls at 5 s timeout, two URI retries, seek and play steps) ends well inside this.
@Field static final Integer GROUP_ANNOUNCEMENT_RESTORE_TIMEOUT_SECONDS = 60
// The margin covers a chime phase and synchronized release on top of the announced duration. An unknown (0) duration
// gets an hour so long streams such as generated news podcasts finish; it only bounds an otherwise endless wait.
@Field static final Integer GROUP_ANNOUNCEMENT_WATCHDOG_MARGIN_SECONDS = 90
@Field static final Integer GROUP_ANNOUNCEMENT_WATCHDOG_UNKNOWN_DURATION_SECONDS = 3600
@Field static final Long VOLUME_RECALC_COALESCE_MS = 500L
@Field static final Long VOLUME_RECALC_JOB_STALE_MS = 10000L
@Field static final Long STARTUP_LOW_LAG_THRESHOLD_MS = 250L
// For a few minutes after a hub start, a call from the app into a player can wait 10-17 s before the player's code
// runs (C-7, 2026-11-28), even while scheduler lag stays low. A session that starts in this window is a boot session,
// and its settle and per-player waits also time a no-op call into a player until such calls return promptly.
@Field static final Long STARTUP_BOOT_UPTIME_SECONDS = 180L
@Field static final Long STARTUP_SETTLE_MIN_UPTIME_SECONDS = 60L
@Field static final Long STARTUP_PLAYER_CALL_READY_MS = 1000L
@Field static final Long STARTUP_LAG_BACKSTOP_MS = 60000L
@Field static final Long STARTUP_LAG_SAMPLE_INTERVAL_MS = 1000L
@Field static final Long STARTUP_COLLECT_QUIET_MS = 3000L
@Field static final Long STARTUP_SHORT_COLLECT_QUIET_MS = 2500L
@Field static final Long STARTUP_COLLECT_CAP_MS = 15000L
@Field static final Long STARTUP_ZGT_QUIET_MS = 5000L
@Field static final Long STARTUP_ZGT_TIMEOUT_MS = 20000L
// Stages that advance only through one callback or driver call get a backstop (see startupStageWatchdog). The ZGT
// stage allows several candidates at STARTUP_ZGT_TIMEOUT_MS each.
@Field static final Map<String, Long> STARTUP_STAGE_WATCHDOG_MS = [elect: 30000L, zgt: 120000L].asImmutable()
// Longer than any stage can take while its callbacks run (see releaseStalledStartup).
@Field static final Long STARTUP_STALL_LIMIT_MS = 300000L
@Field static final Integer STARTUP_ZGT_MAX_ATTEMPTS = 2
@Field static final Long STARTUP_PLAYER_ACK_TIMEOUT_MS = 30000L
@Field static final Long STARTUP_PLAYER_BUSY_POLL_MS = 5000L
@Field static final Long STARTUP_PLAYER_HARD_LIMIT_MS = 90000L
@Field static final Long STARTUP_CATALOG_TIMEOUT_MS = 30000L
// The sequencer actions each stage handles. Any other queued callback that arrives in that stage does nothing, so
// a burst of check-in callbacks cannot re-run a stage handler.
@Field static final Map<String, List<String>> STARTUP_STAGE_ACTIONS = [
  settle: ['start', 'lagReady'],
  collect: ['start', 'request', 'collect', 'collectQuiet', 'collectCap'],
  elect: ['collectComplete'],
  zgt: ['ack'],
  playerLag: ['lagReady'],
  player: ['ack'],
  catalogs: ['ack'],
  opening: ['open']
].asImmutable()
@Field static final List<String> GROUP_VOLUME_ATTRIBUTES = ['volume', 'groupVolume', 'mute', 'groupMute'].asImmutable()
// Re-election asks go to one player at a time; the next is asked only while nobody holds the election.
@Field static final Long ZGT_REELECTION_STAGGER_MS = 400L
@Field static final String LAST_PROCESSED_TOPOLOGY_STATE_KEY = 'lastProcessedTopologyByDni'
@Field static final String ALARM_REQUEST_ATTRIBUTE = 'sonosAlarmRequest'
@Field static final List<String> SHARED_PLAYER_PLAYBACK_ATTRIBUTES = [
  'status', 'transportStatus', 'audioSource', 'transportURI', 'currentStationName', 'audioInputFormat',
  'currentTrackName', 'currentArtistName',
  'currentAlbumName', 'albumArtURI', 'currentFavorite', 'currentPlaylist', 'currentTrackNumber',
  'currentTrackDuration', 'trackDescription', 'trackData', 'trackPosition', 'trackPositionUpdated',
  'nextArtistName', 'nextAlbumName', 'nextTrackName', 'nextTrackAlbumArtURI',
  'albumArtSmall', 'albumArtMedium', 'albumArtLarge',
  'currentRepeatOneMode', 'currentRepeatAllMode', 'currentShuffleMode', 'currentCrossfadeMode',
  'groupVolume', 'groupMute'
]
@Field static final Set<String> SOAP_EVENT_OWNED_ATTRIBUTES = [
  'status', 'transportStatus', 'audioSource', 'transportURI', 'currentStationName', 'audioInputFormat',
  'currentTrackName', 'currentArtistName',
  'currentAlbumName', 'albumArtURI', 'albumArtSmall', 'albumArtMedium', 'albumArtLarge',
  'currentFavorite', 'currentPlaylist', 'currentTrackNumber', 'currentTrackDuration',
  'currentRepeatOneMode', 'currentRepeatAllMode', 'currentShuffleMode', 'currentCrossfadeMode',
  'trackDescription', 'trackData', 'nextArtistName', 'nextAlbumName', 'nextTrackName',
  'nextTrackAlbumArtURI', 'groupVolume', 'groupMute', 'volume', 'level', 'mute', 'balance',
  'bass', 'treble', 'loudness', 'nightMode', 'speechEnhancement', 'groupId', 'groupName',
  'groupCoordinatorId', 'groupCoordinatorName', 'groupPlayerIds', 'groupMemberCount',
  'groupMemberNames', 'isGrouped', 'isGroupCoordinator'
] as Set<String>
// Playback attributes a group device mirrors from its coordinator. Membership (switch, currentlyJoinedPlayers)
// and calculated volume (groupVolume, groupMute) are never suppressed by the active-group guard.
@Field static final Set<String> GROUP_PLAYBACK_ATTRIBUTES = [
  'status', 'transportStatus', 'audioSource', 'transportURI', 'currentStationName', 'audioInputFormat',
  'currentTrackName', 'currentArtistName',
  'currentAlbumName', 'albumArtURI', 'albumArtSmall', 'albumArtMedium', 'albumArtLarge', 'currentFavorite',
  'currentPlaylist', 'currentTrackNumber', 'currentTrackDuration', 'trackDescription', 'trackData',
  'trackPosition', 'trackPositionUpdated', 'nextArtistName', 'nextAlbumName', 'nextTrackName',
  'nextTrackAlbumArtURI', 'queueTrackTotal', 'queueTrackPosition', 'currentRepeatOneMode',
  'currentRepeatAllMode', 'currentShuffleMode', 'currentCrossfadeMode'
] as Set<String>
// Clean values a group device shows when resetAttributesWhenInactive clears it.
@Field static final Map<String, Object> GROUP_PLAYBACK_RESET_ATTRIBUTES = [
  status: 'inactive', transportStatus: 'stopped', trackData: '{}', trackDescription: 'n/a',
  currentTrackDuration: 'n/a', trackPosition: 0, trackPositionUpdated: 0, currentArtistName: 'n/a',
  currentAlbumName: 'n/a', currentTrackName: 'n/a', albumArtURI: 'n/a', albumArtSmall: 'n/a',
  albumArtMedium: 'n/a', albumArtLarge: 'n/a', audioSource: 'n/a', transportURI: 'n/a', currentStationName: 'n/a',
  currentFavorite: 'n/a',
  currentPlaylist: 'n/a', currentTrackNumber: 0, nextArtistName: 'n/a', nextAlbumName: 'n/a',
  nextTrackName: 'n/a', nextTrackAlbumArtURI: 'n/a', queueTrackTotal: '0', queueTrackPosition: '0',
  currentRepeatOneMode: 'off', currentRepeatAllMode: 'off', currentCrossfadeMode: 'off', currentShuffleMode: 'off'
]
@Field static final Integer GROUP_STATE_DRAIN_MAX_ITEMS = 8
// on() and joinPlayersToCoordinator() wait for topology events after a detach. These timers only cover a change
// that never arrives: an unanswered detach is resent at each check-up, and the assembly is forced at the deadline.
@Field static final Long GROUP_ASSEMBLY_CHECK_MS = 8000L
@Field static final Long GROUP_ASSEMBLY_DEADLINE_MS = 24000L
@Field static final String PENDING_GROUP_ASSEMBLIES_MEMORY_KEY = 'pendingGroupAssemblies'
@Field static final String DEVICE_COMMAND_CLEAR_TIMES_STATE_KEY = 'deviceCommandClearTimes'
@Field static final String AVT_EVENTS_BY_DNI_STATE_KEY = 'avtEventsByDni'
@Field static final String GROUP_DEVICE_COORDINATORS_STATE_KEY = 'groupDeviceCoordinatorsByDni'
@Field static final String PLAYER_READINGS_STATE_KEY = 'playerReadingsByRincon'
@Field static final String GROUP_RENDERING_STATE_KEY = 'groupRenderingByCoordinator'
@Field static final String PENDING_GROUP_RENDERING_STATE_KEY = 'pendingGroupRenderingBySource'
@Field static final String GROUP_OPERATION_STATE_KEY = 'activeGroupTopologyOperation'
@Field static final String GROUPING_CONTEXTS_STATE_KEY = 'groupingContexts'
@Field static final String DEFERRED_GROUP_COMMANDS_STATE_KEY = 'deferredGroupOperationCommands'
@Field static final String GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY = 'groupAnnouncementQueues'
@Field static final String AUDIO_CLIP_QUEUES_STATE_KEY = 'audioClipQueuesByPlayer'
@Field static final String AUDIO_CLIP_APP_ID = 'com.dwinks.sonos.advanced'
@Field static final String AUDIO_CLIP_ENDPOINT = '/players/local/audioClip'
@Field static final Map<String, String> COMMAND_ORDER_FAMILIES = Collections.unmodifiableMap([
  play: 'transport', pause: 'transport', stop: 'transport',
  setVolume: 'volume', setGroupVolume: 'volume',
  mute: 'mute', unmute: 'mute', muteGroup: 'mute', unmuteGroup: 'mute',
  setRepeatMode: 'repeat', repeatOne: 'repeat', repeatAll: 'repeat', repeatNone: 'repeat',
  setShuffle: 'shuffle', shuffleOn: 'shuffle', shuffleOff: 'shuffle',
  setCrossfade: 'crossfade', enableCrossfade: 'crossfade', disableCrossfade: 'crossfade',
  setTrack: 'track'
] as Map<String, String>)
@Field static final String DEFERRED_PLAYER_COMMANDS_STATE_KEY = 'deferredGroupPlayerCommands'
@Field static final String GROUPING_MODE_EXPLICIT = 'EXPLICIT'
@Field static final String GROUPING_MODE_ADDITIVE = 'ADDITIVE'
@Field static final String GROUPING_MODE_CURRENT = 'CURRENT'
@Field static final String GROUP_DEVICE_DNI_MARKER = '-SonosGroupDevice-'
@Field static final String ALARM_SWITCH_DNI_MARKER = '-SonosAlarm-'
@Field static final String ALARM_MANAGER_DNI_MARKER = '-SonosAlarmManager-'
// Sonos presets: one Sonos Advanced Preset switch per preset. The configuration lives in the device's data, the
// live device list is authoritative, and transient activation work lives only in app memory.
@Field static final String PRESET_DEVICE_DNI_MARKER = '-SonosPreset-'
@Field static final String PRESETS_CHILD_APP_NAME = 'Sonos Advanced Controller - Presets'
@Field static final String PRESET_DEVICE_TYPE = 'Sonos Advanced Preset'
@Field static final String PRESET_LABEL_PREFIX = 'Sonos Preset - '
@Field static final String PRESET_SCHEMA_DATA_KEY = 'presetSchema'
@Field static final String PRESET_CONFIG_DATA_KEY = 'presetConfig'
@Field static final Integer PRESET_SCHEMA_VERSION = 1
@Field static final Integer PRESET_NAME_MAX_LENGTH = 64
@Field static final String PRESET_WORK_MEMORY_KEY = 'presetWork'
@Field static final String PRESET_PLAYBACK_MEMORY_KEY = 'presetPlayback'
// Newest accepted activation arrival per player, kept after the work finishes so a delayed older On cannot replace it.
@Field static final String PRESET_ARRIVAL_MEMORY_KEY = 'presetArrival'
// Whether any preset switch exists (absent after a restart until the first evaluation), and a count of preset saves so
// an evaluation that read the device list before a save never records that no preset exists.
@Field static final String PRESETS_PRESENT_MEMORY_KEY = 'presetsPresent'
@Field static final String PRESET_SAVES_MEMORY_KEY = 'presetSaves'
// A catalog that is not loaded yet is awaited for as long as the player's own browse claim lives (read from the player).
@Field static final Long PRESET_CATALOG_WAIT_DEFAULT_MS = 120000L
@Field static final Long PRESET_CATALOG_POLL_MS = 2000L
@Field static final Long PRESET_EVALUATE_DELAY_MS = 250L
@Field static final Long PRESET_STOP_TRUST_MS = 10000L
// How long a preset waits for its speakers to confirm their volume before it repeats the request, and then gives up.
@Field static final Long PRESET_VOLUME_CONFIRM_MS = 15000L
// Activation phases before the speakers are grouped: Off cancels the activation here, and is queued in the later ones.
@Field static final List<String> PRESET_UNGROUPED_PHASES = ['preflight', 'catalog', 'volumes']
// Request order across presets: a millisecond clock cannot order two requests that arrive in the same millisecond.
@Field static final AtomicInteger PRESET_ARRIVAL_COUNTER = new AtomicInteger(0)
@Field static final List<String> PRESET_MATCH_EVENT_NAMES = ['presetFavoriteIds', 'presetPlaylistIds']
// The source a coordinator last classified from its own AVTransport. Kept in the AVT memory for announcement policy and
// never published, so policy does not depend on what the audioSource attribute shows.
@Field static final String PLAYBACK_SOURCE_AVT_EVENT = 'playbackSourceUri'
// The 0.11.7 trackData fields a coordinator derives. Formatted into trackData JSON per destination; never published as is.
@Field static final String TRACK_DATA_FIELDS_AVT_EVENT = 'trackDataFields'
@Field static final String SONOS_ALARM_SERVICE_TYPE = 'urn:schemas-upnp-org:service:AlarmClock:1'
@Field static final String SONOS_ALARM_CONTROL_URL = '/AlarmClock/Control'
@Field static final String ALARM_CLOCK_STATE_KEY = 'alarmClockByHousehold'
@Field static final String ALARM_RUNNING_STATE_KEY = 'alarmRunningByHousehold'
// AlarmClock event variable -> Alarm Manager attribute. Values are Sonos-reported, not hub-configured.
@Field static final Map<String, String> ALARM_CLOCK_MANAGER_ATTRIBUTES = Collections.unmodifiableMap([
  AlarmListVersion: 'alarmListVersion',
  DailyIndexRefreshTime: 'sonosDailyIndexRefreshTime',
  DateFormat: 'sonosDateFormat',
  TimeFormat: 'sonosTimeFormat',
  TimeGeneration: 'sonosTimeGeneration',
  TimeServer: 'sonosTimeServer',
  TimeZone: 'sonosTimeZone'
] as Map<String, String>)
@Field static final Integer GROUP_OPERATION_POLL_SECONDS = 1
@Field static final Integer TOPOLOGY_CHANGE_SUPPRESSION_SECONDS = 15
@Field static final Integer GROUP_OPERATION_DEADLINE_SECONDS = 240
@Field static final Integer GROUPING_CONTEXT_TTL_SECONDS = 15
// How long a GroupRenderingControl report from an apparent follower waits for the topology that regroups it.
@Field static final Long GRC_FOLLOWER_HOLD_MS = 15000L
@Field static final Integer GROUP_OPERATION_MAX_TOPOLOGY_ATTEMPTS = 4
@Field static final Integer GROUP_OPERATION_COMMAND_WAIT_SECONDS = 3
@Field static final Integer GROUP_OPERATION_TOPOLOGY_COMMAND_WAIT_SECONDS = 10
@Field static final String PENDING_GROUP_STATE_QUEUE_KEY = 'pendingGroupStateUpdates'

// =============================================================================
// Whitelisted persistence — pruning helper surfaces
// Maintaining ACTIVE_* keeps forward migration simple: add the key when a feature
// writes it, delete the entry when the feature is removed, and pruneOrphanedAppPersistence()
// deletes any stored key not in the set on next Save. No hand-maintained blacklist.
// =============================================================================
@Field final Set<String> ACTIVE_APP_STATE_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  ZGT_LAST_REPORT_STATE_KEY,
  CODE_REVISION_STATE_KEY,
  DISABLED_PLAYERS_STATE_KEY,
  GROUP_DEVICE_COORDINATORS_STATE_KEY,
  GROUPING_CONTEXTS_STATE_KEY,
  LEGACY_DISCOVERY_SECONDARIES_STATE_KEY,
  PENDING_PLAYER_PROVISIONING_REQUESTS_KEY,
  PLAYER_PROVISIONING_REQUEST_STATUS_KEY,
  PENDING_GROUP_CONFIGURATION_REQUESTS_KEY,
  DISCOVERY_MANAGEMENT_CHILD_ID_STATE_KEY,
  ANNOUNCEMENT_POLICY_SETTINGS_STATE_KEY,
  'userGroups',
  'alarmManagementPreferencesApplied',
  CHILD_MANAGED_SETTINGS_STATE_KEY,
  'sonosAlarmRefreshRequestIds',
  ALARM_CLOCK_STATE_KEY,
  ALARM_RUNNING_STATE_KEY,
  'ttsVoiceRefreshRequestId',
  'logLevel',
  'updateAvailable',
  'latestVersion',
  'latestManifest',
  'latestReleaseDate',
  'latestReleaseUrl',
  'dismissedUpdateVersion',
  'installedAppVersion',
  'lastUpdateCheck',
  'lastUpdateCheckFormatted',
  'updateCheckRequestId',
  'updateCheckStartedAt',
  'updateJustCompleted',
]))

// Methods the child drivers call directly. Each may read and write app data and call asynchttp*, then
// returns or defers any child write to a runInMillis callback; the ConcurrencyRule lint checks this.
@Field static final List<String> CHILD_ENTRY_POINTS = [
  'getCurrentVersion',
  'reportPlayerEndpointFailure', 'observePlayerEndpoints',
  'playerAppRequest', 'playerCommandRequest', 'groupAppRequest', 'groupAnnouncementProgress',
  'playerAttributeUpdate', 'putPlayerUpnpEvents', 'setZgtPayload', 'putAvtEvents', 'requestCoordinatorEvents',
  'putRcEvents', 'putCatalogSnapshot', 'putAudioClipStatus', 'playerPreferencesUpdated', 'groupPreferencesUpdated', 'playerGroupTopologyOperationUpdate',
  'playerInitRequested', 'playerStartupPhaseComplete', 'playerStartupStatus', 'playerNotifyObserved',
  'childLoggingOverride', 'presetCommandRequest', 'presetVolumeResult', 'playerGroupRequestResult'
]
// Working data that lives only in app memory (see appMemoryMap/withMemoryMap); never read or written through state.
@Field final List<String> APP_MEMORY_KEYS = [
  PLAYER_SCHEMA_MEMORY_KEY,
  AUDIO_CLIP_QUEUES_STATE_KEY, GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, AVT_EVENTS_BY_DNI_STATE_KEY,
  PLAYER_READINGS_STATE_KEY, GROUP_RENDERING_STATE_KEY, PENDING_GROUP_RENDERING_STATE_KEY,
  DEVICE_COMMAND_CLEAR_TIMES_STATE_KEY, PENDING_GROUP_STATE_QUEUE_KEY, CATALOG_SNAPSHOTS_MEMORY_KEY, GROUP_COMMAND_INBOX_MEMORY_KEY,
  GROUP_ANNOUNCEMENT_SUBMISSIONS_KEY,
  UNMUTE_RESTORE_LEVELS_MEMORY_KEY, PLAY_MODE_LATEST_MEMORY_KEY, BATTERY_BY_RINCON_MEMORY_KEY, HUB_SESSION_MEMORY_KEY, ZGT_RELEASE_REQUESTS_MEMORY_KEY,
  ZGT_ELECTION_SESSION_MEMORY_KEY, ZGT_GRANTED_MEMORY_KEY, ZGT_FAILED_CANDIDATES_MEMORY_KEY, ZGT_REELECTION_SWEEP_MEMORY_KEY,
  ZGT_HEALTH_PROBE_MEMORY_KEY, ZGT_LAST_UPDATE_AT_MEMORY_KEY, AVT_DEST_OWNER_MEMORY_KEY,
  PENDING_VOLUME_RECALC_MEMORY_KEY, ZGT_DROP_LOG_MEMORY_KEY, HUB_LOAD_WARNING_MEMORY_KEY,
  PLAYER_STARTUP_SESSION_MEMORY_KEY, PLAYER_STARTUP_RETRY_MEMORY_KEY, CODE_REVISION_CHECKED_MEMORY_KEY,
  PENDING_GROUP_ASSEMBLIES_MEMORY_KEY, PRESET_WORK_MEMORY_KEY, PRESET_PLAYBACK_MEMORY_KEY,
  PRESET_ARRIVAL_MEMORY_KEY, PRESETS_PRESENT_MEMORY_KEY, PRESET_SAVES_MEMORY_KEY, GROUP_REQUEST_RESULTS_MEMORY_KEY
]
@Field final List<String> ATOMIC_MIGRATED_STATE_KEYS = [
  ZGT_PAYLOAD_STATE_KEY,
  PLAYER_PREFERENCES_BY_DNI_STATE_KEY,
  GROUP_PREFERENCES_BY_DNI_STATE_KEY,
  READY_FOR_ZGT_STATE_KEY,
  LAST_PROCESSED_TOPOLOGY_STATE_KEY,
  GROUP_OPERATION_STATE_KEY,
  DEFERRED_GROUP_COMMANDS_STATE_KEY,
  DEFERRED_PLAYER_COMMANDS_STATE_KEY
]
@Field final Set<String> ACTIVE_APP_ATOMIC_STATE_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  ZGT_PAYLOAD_STATE_KEY,
  PLAYER_PREFERENCES_BY_DNI_STATE_KEY,
  GROUP_PREFERENCES_BY_DNI_STATE_KEY,
  READY_FOR_ZGT_STATE_KEY,
  LAST_PROCESSED_TOPOLOGY_STATE_KEY,
  GROUP_OPERATION_STATE_KEY,
  DEFERRED_GROUP_COMMANDS_STATE_KEY,
  DEFERRED_PLAYER_COMMANDS_STATE_KEY,
  MAINTENANCE_WORK_KEY,
]))

// state and atomicState can be two views of one persisted store, so each prune must accept the other's keys.
@Field final Set<String> ACTIVE_APP_PERSISTED_KEYS = Collections.unmodifiableSet(
  new HashSet<String>(ACTIVE_APP_STATE_KEYS + ACTIVE_APP_ATOMIC_STATE_KEYS))

@Field static final Set<String> ACTIVE_APP_SETTINGS_KEYS = Collections.unmodifiableSet(new HashSet<String>([
  'logLevel',
  'logExecutionTimers',
  'logUpnpPayloads',
  'overrideChildLogging',
  'useOldUi',
  'maximumTtsRetention',
  'groupAnnouncementMode',
  'highPriorityAnnouncementMode',
  'announcementMode_speak',
  'announcementMode_playText',
  'announcementMode_playTextAndRestore',
  'announcementMode_playTextAndResume',
  'announcementMode_playHighPriorityTTS',
  'announcementMode_playTrack',
  'announcementMode_playTrackAndRestore',
  'announcementMode_playTrackAndResume',
  'announcementMode_playHighPriorityTrack',
  'announcementMode_enqueueLowPriorityTrack',
  'queueChimeSeparatelyFromTTS',
  'suppressChimeOnSuccessiveTTS',
  'enableAlarmManagement',
  'enableAlarmSwitches',
  'autoCheckUpdates',
  'autoInstallUpdates',
  'updateCheckFrequency',
  'autoInstallTime',
  'autoInstallNextOccurrence',
  'autoInstallDayOfWeek',
  'hubSecurityUsername',
  'hubSecurityPassword',
  'groupDevices',
  'skipOrphanRemoval',
  'descriptionTextEnable',
  'newUiGroupName',
  'newUiGroupCoordinator',
  'newUiGroupFollowers',
]))
// =============================================================================
// Migration-Prune Helpers — whitelist-driven for-each removal
// =============================================================================
/** One-time move of shared read-modify-write data from state to atomicState, ahead of pruning. */
void migrateSharedDataToAtomicState() {
  ATOMIC_MIGRATED_STATE_KEYS.each { String key ->
    if(!state.containsKey(key)) { return }
    Long waitStart = now()
    synchronized(appLock('zgt')) {
      noteLockWait('zgt', waitStart)
      synchronized(appLock("atomic:${key}")) {
        Object legacy = state[key]
        if(atomicState[key] == null) { atomicState[key] = legacy }
        Object kept = atomicState[key]
        state.remove(key)
        // When state and atomicState are one persisted store, state.remove just deleted the atomic value. Put it
        // back: saving preferences must never drop the ZGT election or the last topology.
        if(atomicState[key] == null && kept != null) {
          atomicState[key] = kept
          logDebug("Kept ${key} when migrating it out of state; state and atomicState share storage on this hub")
        }
      }
    }
  }
}

Map<String, Object> pruneOrphanedAppPersistence() {
  Map<String, Object> result = [
    stateRemoved: [], atomicStateRemoved: [], settingsRemoved: []
  ]
  result.stateRemoved = pruneOrphanKeys(state as Map, ACTIVE_APP_PERSISTED_KEYS, 'state')
  result.atomicStateRemoved = pruneOrphanKeys(atomicState as Map, ACTIVE_APP_PERSISTED_KEYS, 'atomicState')
  result.settingsRemoved = pruneOrphanSettings(ACTIVE_APP_SETTINGS_KEYS)
  Integer total = ((List)result.stateRemoved).size() + ((List)result.atomicStateRemoved).size() + ((List)result.settingsRemoved).size()
  if(total > 0) {
    logDebug("Persistence prune: removed ${total} orphan value(s) (state=${result.stateRemoved}, atomicState=${result.atomicStateRemoved}, settings=${result.settingsRemoved})")
  }
  return result
}

List<String> pruneOrphanKeys(Map persisted, Set<String> active, String label) {
  if(persisted == null || active == null) { return [] }
  List<String> toRemove = new ArrayList<String>(persisted.keySet())
    .findAll { String k -> !active.contains(k) }
  toRemove.each { String k -> persisted.remove(k) }
  return toRemove
}

List<String> pruneOrphanSettings(Set<String> active) {
  if(active == null) { return [] }
  List<String> toRemove = new ArrayList<String>(settings.keySet())
    .findAll { String k -> !active.contains(k) }
  toRemove.each { String k ->
    try { app.removeSetting(k) } catch(Exception ignored) { }
    try { settings.remove(k) } catch(Exception ignored) { }
    try { app.updatedSettings?.remove(k) } catch(Exception ignored) { }
  }
  return toRemove
}

// =============================================================================
// App data layer — locks and in-memory working data
// The app is multi-threaded (singleThreaded: false). state commits per changed key, so
// a state read-modify-write loses updates even inside a lock. Shared mutable data
// therefore lives in static in-memory maps (reset by a reboot or code save) mutated under
// appLock(key), or in atomicState mutated through mutateAppData(). Only synchronized(<static
// object>) blocks exclude other executions; synchronized method modifiers do not.
// =============================================================================
@Field static final ConcurrentHashMap<String, Object> APP_LOCKS = new ConcurrentHashMap<String, Object>()
@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> APP_MEMORY =
    new ConcurrentHashMap<String, ConcurrentHashMap<String, Object>>()

Object appLock(String key) {
  String lockKey = "${app.id}:${key}".toString()
  Object lock = APP_LOCKS.get(lockKey)
  if(lock == null) {
    Object created = new Object()
    lock = APP_LOCKS.putIfAbsent(lockKey, created) ?: created
  }
  return lock
}

ConcurrentHashMap<String, Object> appMemory() {
  String appKey = app.id?.toString() ?: 'app'
  ConcurrentHashMap<String, Object> memory = APP_MEMORY.get(appKey)
  if(memory == null) {
    ConcurrentHashMap<String, Object> created = new ConcurrentHashMap<String, Object>()
    memory = APP_MEMORY.putIfAbsent(appKey, created) ?: created
  }
  return memory
}

/** Test and diagnostics hook: forget every in-memory value for this app. */
void resetAppRuntimeMemory() {
  appMemory().clear()
}

/** Live working map for a key. Callers must hold appLock(key) while mutating it. */
Map<String, Map> appMemoryMap(String key) {
  ConcurrentHashMap<String, Object> memory = appMemory()
  Object existing = memory.get(key)
  if(existing instanceof Map) { return (Map<String, Map>)existing }
  Map<String, Map> created = new LinkedHashMap<String, Map>()
  memory.put(key, created)
  return created
}

void saveAppMemoryMap(String key, Map<String, Map> value) {
  if(value == null || value.isEmpty()) { appMemory().remove(key) } else { appMemory().put(key, value) }
}

/** Run fn with the live in-memory map for key while holding that key's lock. */
Object withMemoryMap(String key, Closure fn) {
  Long waitStart = now()
  synchronized(appLock("memory:${key}".toString())) {
    noteLockWait("memory:${key}", waitStart)
    return fn.call(appMemoryMap(key))
  }
}

Map<String, Map> memoryMapCopy(String key) {
  return (Map<String, Map>)withMemoryMap(key) { Map<String, Map> live -> new LinkedHashMap<String, Map>(live) }
}

// =============================================================================
// Slow-execution diagnostics
// With "Log execution timers" on, executions of the key entry points that take over SLOW_EXECUTION_THRESHOLD_MS log a WARN naming the method, and a
// wait for an app lock over the threshold is logged separately. Counters log once a minute at debug. Both ride on the
// level-gated log helpers; the cost per call is one now() read and, once a minute, one debug line.
// =============================================================================
@Field static final Long SLOW_EXECUTION_THRESHOLD_MS = 1000L
@Field static final Long DIAGNOSTIC_COUNTER_WINDOW_MS = 60000L
@Field static final String DIAGNOSTIC_WINDOW_START_KEY = '@windowStart'
@Field static final ConcurrentHashMap<String, Long> DIAGNOSTIC_COUNTERS = new ConcurrentHashMap<String, Long>()

/** True when an execution or lock wait took longer than the threshold. */
@CompileStatic
Boolean isSlowExecution(Long elapsedMs, Long thresholdMs = SLOW_EXECUTION_THRESHOLD_MS) {
  return elapsedMs != null && elapsedMs > thresholdMs
}

/** Log a WARN when `name` ran longer than the threshold; returns true when it did. */
Boolean reportSlowExecution(String name, Long startedAt, Long thresholdMs = SLOW_EXECUTION_THRESHOLD_MS) {
  Long elapsed = now() - startedAt
  if(!isSlowExecution(elapsed, thresholdMs)) { return false }
  if(executionTimersEnabled()) { logWarn("Slow execution: ${name} took ${elapsed} ms (threshold ${thresholdMs} ms); lock waits over the threshold are logged separately") }
  return true
}

/** Run body and report it when it was slow. Whatever the body returns is returned. */
Object timedExecution(String name, Closure body) {
  Long startedAt = now()
  try { return body.call() }
  finally {
    Long elapsed = Math.max(0L, now() - startedAt)
    logExecutionTimer(name, elapsed)
    reportSlowExecution(name, startedAt)
    recordStartupExecution(name, elapsed)
  }
}

/** Call as the first statement inside a synchronized(appLock(...)) block, with the time taken before entering it. */
void noteLockWait(String lockName, Long waitStartedAt) {
  Long waited = now() - waitStartedAt
  if(isSlowExecution(waited) && executionTimersEnabled()) {
    logWarn("Slow lock wait: ${lockName} was held by another execution for ${waited} ms")
  }
}

/** Test and diagnostics hook: forget every counter and start a new window. */
void resetDiagnosticCounters() {
  synchronized(DIAGNOSTIC_COUNTERS) { DIAGNOSTIC_COUNTERS.clear() }
}

/** Finish the counter window when it is over and return its counts; null while it is still open. */
Map<String, Long> rollDiagnosticCounters(Long nowMs) {
  String prefix = "${app.id}|".toString()
  String startKey = prefix + DIAGNOSTIC_WINDOW_START_KEY
  Map<String, Long> finished = null
  synchronized(DIAGNOSTIC_COUNTERS) {
    Long windowStart = DIAGNOSTIC_COUNTERS.get(startKey)
    if(windowStart == null) {
      DIAGNOSTIC_COUNTERS.put(startKey, nowMs)
      return null
    }
    if(nowMs - windowStart < DIAGNOSTIC_COUNTER_WINDOW_MS) { return null }
    finished = new TreeMap<String, Long>()
    List<String> keys = new ArrayList<String>(DIAGNOSTIC_COUNTERS.keySet())
    keys.each { String key ->
      if(key.startsWith(prefix) && key != startKey) {
        finished.put(key.substring(prefix.length()), DIAGNOSTIC_COUNTERS.remove(key))
      }
    }
    DIAGNOSTIC_COUNTERS.put(startKey, nowMs)
  }
  return finished
}

/** Count one occurrence of `name` in the current one-minute window; the previous window is logged at debug when it ends. */
void countDiagnostic(String name, Long nowMs = now()) {
  Map<String, Long> finished = rollDiagnosticCounters(nowMs)
  if(finished != null && !finished.isEmpty()) {
    logDebug("Counts for the last minute: ${finished.collect { String key, Long count -> "${key}=${count}" }.join(', ')}")
  }
  String key = "${app.id}|${name}".toString()
  synchronized(DIAGNOSTIC_COUNTERS) {
    DIAGNOSTIC_COUNTERS.put(key, (DIAGNOSTIC_COUNTERS.get(key) ?: 0L) + 1L)
  }
}

/** Read-modify-write an atomicState key under its lock. The closure receives the current value. */
Object mutateAppData(String key, Closure fn) { return mutateAppData(key, null, fn) }

/**
 * mutateAppData with the reason for the write. Every change to the ZGT election, and any removal of a key, is logged
 * at debug level so a vanished election can be traced to its writer when debug logging is enabled.
 */
Object mutateAppData(String key, String reason, Closure fn) {
  Long waitStart = now()
  synchronized(appLock("atomic:${key}")) {
    noteLockWait("atomic:${key}", waitStart)
    Object current = atomicState[key]
    Object next = fn.call(current)
    // A no-change pass (including a volume command's unchanged preference merge) must not rewrite the value.
    if(next == current) { return next }
    if(key == READY_FOR_ZGT_STATE_KEY || (next == null && current != null)) {
      logDebug("App data ${key} changed: ${describeAppDataValue(current)} -> ${describeAppDataValue(next)} (${reason ?: 'unspecified'})")
    }
    if(next == null) { atomicState.remove(key) } else { atomicState[key] = next }
    return next
  }
}

/** Short description of a stored value for diagnostics: its type, plus the election fields when it is one. */
String describeAppDataValue(Object value) {
  if(value == null) { return 'none' }
  if(value instanceof Map) {
    Map map = (Map)value
    if(map.containsKey('dni')) { return "election(dni=${map.dni}, electedAt=${map.electedAt}, lastPayloadAt=${map.lastPayloadAt})".toString() }
    return "Map(${map.size()} keys)".toString()
  }
  // The Hubitat sandbox rejects getClass(), so the type is named through instanceof.
  String type = value instanceof Collection ? 'List' : (value instanceof Number ? 'Number' : 'String')
  String text = value.toString()
  return "${type}(${text.length() > 60 ? text.substring(0, 60) + '...' : text})".toString()
}

/**
 * Revision 2: remove schedules whose handler methods no longer exist. A code save does not run updated(), so the
 * unschedule calls in configure() never reached hubs that did not re-save the app, and the orphaned jobs kept firing
 * MissingMethodException errors.
 */
void migrateCodeRevision2() {
  RETIRED_SCHEDULE_HANDLERS.each { String handler -> unschedule(handler) }
}

/** Revision 3: start the disabled-player check on hubs that do not re-save the app, and record what it sees now. */
void migrateCodeRevision3() {
  schedulePlayerDisabledCheck()
  checkPlayerDisabledChanges()
}

/** Revision 4: push per-command announcement modes to players and remove legacy two-key snapshots. */
void migrateCodeRevision4() {
  refreshPlayerAnnouncementPolicySnapshots(true)
  for(ChildDeviceWrapper player : getCurrentPlayerDevices()) {
    for(String key : ['normalAnnouncementMode', 'highPriorityAnnouncementMode']) {
      try {
        if(player.getDataValue(key) != null) { player.removeDataValue(key) }
      } catch(Exception ignored) { }
    }
  }
}

/** Revision 5: alarm children created since 0.19 were never subscribed until Done; subscribe the ones that exist. */
void migrateCodeRevision5() {
  for(ChildDeviceWrapper child : app.getChildDevices()) {
    String dni = child.getDeviceNetworkId()?.toString()
    if(dni?.contains(ALARM_MANAGER_DNI_MARKER) || dni?.contains(ALARM_SWITCH_DNI_MARKER)) { subscribeAlarmChild(child) }
  }
}

/** Revision 6: the updater moved its work record to atomicState; drop the stuck record and the retired maintenance keys. */
void migrateCodeRevision6() {
  for(String key : ['maintenanceJob', 'versionCheckJob', 'installedVersions', 'versionMismatches', 'lastVersionCheck', 'duplicateCleanupResult', 'pendingDriverMismatches']) {
    state.remove(key)
  }
}

/**
 * Revision 7: audioSource now carries the track URI and transportURI the transport URI. Players copy their old
 * audioSource into transportURI so announcement policy keeps a persisted source until the next transport report.
 */
void migrateCodeRevision7() {
  for(ChildDeviceWrapper player : getCurrentPlayerDevices()) {
    try { player.applyCodeRevisionMigration() }
    catch(Exception e) {
      logWarn("Code revision 7 migration failed for ${player?.getDeviceNetworkId()}: ${e.message}")
      throw e
    }
  }
}

// =============================================================================
// Code revision migration — runs once after a code save or hub start when CODE_REVISION is newer
// =============================================================================
/**
 * Called first by the hot child entry points. App memory is empty after a code save or hub start, so the first
 * call of a code load finds no marker, claims it atomically and compares CODE_REVISION with the revision applied
 * (kept in state). Every later call is one map read. A newer revision schedules runCodeRevisionMigration in its own
 * execution; this method only reads app data and schedules, so it is safe in a child entry point.
 */
void checkCodeRevision() {
  ConcurrentHashMap<String, Object> memory = appMemory()
  Object marker = memory.get(CODE_REVISION_CHECKED_MEMORY_KEY)
  if(marker == CODE_REVISION) { return }
  // Only a deferred migration stores a deadline. A Player save does not reset the app's memory.
  if(marker instanceof Long) {
    if(now() < (Long)marker || !memory.replace(CODE_REVISION_CHECKED_MEMORY_KEY, marker, CODE_REVISION)) { return }
  } else if(memory.putIfAbsent(CODE_REVISION_CHECKED_MEMORY_KEY, CODE_REVISION) != null) { return }
  Integer applied = ((state[CODE_REVISION_STATE_KEY] ?: 0) as Integer)
  if(applied < CODE_REVISION) {
    runInMillis(1, 'runCodeRevisionMigration', [overwrite: false])
  }
}

/** The app can be saved first. Check the Player type once per driver load, not once per
 * event. An incompatible load cannot publish to switches or cause group fan-out. A new
 * epoch bypasses the pause immediately; recheck stale hub metadata after a minute. */
Boolean playerReportsReady(Object epoch) {
  ConcurrentHashMap<String, Object> memory = appMemory()
  Map prior = (Map)memory.get(PLAYER_SCHEMA_MEMORY_KEY)
  // A follower replay request has no epoch. It can be the first call after rollback,
  // so it may share a pause, but cannot rely on an earlier successful check.
  if(prior != null && (epoch == null || prior.epoch == epoch)) {
    if(epoch != null && prior.ready == true) { return true }
    if(prior.ready == false && now() < (Long)prior.retryAt) { return false }
  }
  Boolean ready = getCurrentPlayerDevices().every { ChildDeviceWrapper player -> player.hasAttribute('transportURI') }
  // Keep the epoch when a replay request finds everything ready, so the next report need not check again.
  Object checkedEpoch = epoch == null && ready ? prior?.epoch : epoch
  Map result = [epoch: checkedEpoch, ready: ready, retryAt: now() + PLAYER_SCHEMA_RECHECK_MS]
  Boolean changed = prior == null ? memory.putIfAbsent(PLAYER_SCHEMA_MEMORY_KEY, result) == null :
      memory.replace(PLAYER_SCHEMA_MEMORY_KEY, prior, result)
  if(changed && !ready && prior?.ready != false) {
    logWarn('Pausing playback and volume reports: Player driver lacks transportURI. If the update has ended, check the installed Controller and Player versions.')
  }
  return ready
}

/** Apply every migration step newer than the applied revision, then record the new revision. */
void runCodeRevisionMigration() {
  Integer applied = ((state[CODE_REVISION_STATE_KEY] ?: 0) as Integer)
  if(applied >= CODE_REVISION) { return }
  // HPM saves the app first. The previous Player also has applyCodeRevisionMigration(), but it
  // cannot seed transportURI. Check declared metadata (not the value) before any migration writes.
  if(applied < 7 && getCurrentPlayerDevices().any { ChildDeviceWrapper player -> !player.hasAttribute('transportURI') }) {
    appMemory().put(CODE_REVISION_CHECKED_MEMORY_KEY, now() + PLAYER_SCHEMA_RECHECK_MS)
    logDebug('Deferring code migration until the Player driver declares transportURI')
    return
  }
  logDebug("Code revision ${CODE_REVISION} is newer than the applied revision ${applied}; running the one-time migration")
  // Add one guarded step per revision. A step may call configure(false), initialize(), or a child method.
  if(applied < 1) { migrateCodeRevision1() }
  if(applied < 2) { migrateCodeRevision2() }
  if(applied < 3) { migrateCodeRevision3() }
  if(applied < 4) { migrateCodeRevision4() }
  if(applied < 5) { migrateCodeRevision5() }
  if(applied < 6) { migrateCodeRevision6() }
  // Revision 1 already ran every player's applyCodeRevisionMigration in this pass.
  if(applied >= 1 && applied < 7) { migrateCodeRevision7() }
  state[CODE_REVISION_STATE_KEY] = CODE_REVISION
  logInfo("Code revision ${CODE_REVISION} migration complete")
}

/** Revision 1: players and groups drop persisted values older versions stored (group topology kept in device data). */
void migrateCodeRevision1() {
  List<ChildDeviceWrapper> children = []
  children.addAll(getCurrentPlayerDevices())
  children.addAll(getCurrentGroupDevices())
  // A failure propagates so runCodeRevisionMigration leaves the revision unrecorded and the next code load retries.
  children.each { ChildDeviceWrapper child ->
    try { child.applyCodeRevisionMigration() }
    catch(Exception e) {
      logWarn("Code revision migration failed for ${child?.getDeviceNetworkId()}: ${e.message}")
      throw e
    }
  }
}

// =============================================================================
// Sequence ordering — every child -> app stream carries [epoch, sequence]
// Callbacks and child executions run in parallel, so order comes from numbers, not queues.
// The accept gate runs in the entry point; the apply gate runs in the runInMillis callback.
// Marks are per stream (and per attribute/event name where payloads are partial deltas) and live
// in app memory: after an app reboot or code save the first arrival on each stream is accepted.
// =============================================================================
@Field static final String SEQUENCE_ACCEPTED_MEMORY_KEY = 'sequenceAccepted'
@Field static final String SEQUENCE_APPLIED_MEMORY_KEY = 'sequenceApplied'
@Field static final Integer SEQUENCE_MARK_LIMIT = 2048

Long sequenceNumber(Object raw) {
  if(raw instanceof Number) { return ((Number)raw).longValue() }
  String text = raw?.toString()
  return text != null && text.isLong() ? text.toLong() : null
}

/** True when this stream's [epoch, sequence] is newer than the last accepted one (equal passes only when allowEqual). */
Boolean advanceSequenceMark(String memoryKey, String streamKey, Object epochRaw, Object sequenceRaw, Boolean allowEqual) {
  Long epoch = sequenceNumber(epochRaw)
  Long sequence = sequenceNumber(sequenceRaw)
  if(epoch == null || sequence == null) { return true }
  Long waitStart = now()
  synchronized(appLock('sequence')) {
    noteLockWait('sequence', waitStart)
    Map<String, Map> marks = appMemoryMap(memoryKey)
    Map mark = marks.get(streamKey)
    if(mark != null) {
      Long markEpoch = (Long)mark.epoch
      if(epoch < markEpoch) { return false }
      if(epoch == markEpoch) {
        Long last = (Long)mark.sequence
        if(sequence < last || (sequence == last && !allowEqual)) { return false }
      }
    }
    marks.remove(streamKey)
    marks.put(streamKey, [epoch: epoch, sequence: sequence])
    if(marks.size() > SEQUENCE_MARK_LIMIT) {
      List<String> oldestFirst = new ArrayList<String>(marks.keySet())
      Integer excess = marks.size() - (SEQUENCE_MARK_LIMIT / 2).intValue()
      oldestFirst.take(excess).each { String staleKey -> marks.remove(staleKey) }
    }
    return true
  }
}

Boolean acceptSequence(String streamKey, Object epoch, Object sequence) {
  return advanceSequenceMark(SEQUENCE_ACCEPTED_MEMORY_KEY, streamKey, epoch, sequence, false)
}

Boolean applySequence(String streamKey, Object epoch, Object sequence) {
  return advanceSequenceMark(SEQUENCE_APPLIED_MEMORY_KEY, streamKey, epoch, sequence, true)
}

/** Partial payloads are ordered per name, so a late delta cannot drop the names a newer one did not carry. */
Set<String> namesPassingSequence(String memoryKey, String streamPrefix, Collection<String> names,
    Object epoch, Object sequence, Boolean allowEqual) {
  Set<String> passing = new LinkedHashSet<String>()
  (names ?: []).each { String name ->
    if(advanceSequenceMark(memoryKey, "${streamPrefix}:${name}".toString(), epoch, sequence, allowEqual)) { passing.add(name) }
  }
  return passing
}

// =============================================================================
// End Fields
// =============================================================================


// =============================================================================
// Getters and Setters
// =============================================================================
@CompileStatic
String getLocalApiPrefix(String ipAddress) {
  return "https://${ipAddress}/api/v1"
}

Boolean requestSonosPlayerInfo(String ipAddress, String callback, Map callbackData) {
  Map params = [uri: "${getLocalApiPrefix("${ipAddress}:1443")}/players/local/info",
    headers: ['X-Sonos-Api-Key': LOCAL_CONTROL_API_KEY],
    requestContentType: 'application/json', contentType: 'application/json', ignoreSSLIssues: true, timeout: 3]
  try {
    asynchttpGet(callback, params, callbackData ?: [ipAddress: ipAddress])
    return true
  } catch(Exception e) {
    logDebug("Could not dispatch player-info request for ${ipAddress}: ${e.message}")
    return false
  }
}

Boolean requestSonosDeviceDescription(String ipAddress, LinkedHashMap playerInfo, String callback, Map callbackData) {
  Map params = [uri: "http://${ipAddress}:1400/xml/device_description.xml", timeout: 3,
    requestContentType: 'application/xml', contentType: 'application/xml']
  Map data = new LinkedHashMap(callbackData ?: [:])
  data.ipAddress = ipAddress
  data.playerInfo = playerInfo
  try {
    asynchttpGet(callback, params, data)
    return true
  } catch(Exception e) {
    logDebug("Could not dispatch device-description request for ${ipAddress}: ${e.message}")
    return false
  }
}

String getLocalUpnpHostForCoordinatorId(String groupCoordinatorId) {
  ChildDeviceWrapper dev = getDeviceFromRincon(groupCoordinatorId)
  return getSonosLocalUpnpHost(dev)
}

String getSonosDeviceIp(DeviceWrapper dev) {
  return dev?.getDataValue('deviceIp')?.toString()?.trim()
}

String formatSonosDeviceIpForUrl(String deviceIp) {
  String normalized = deviceIp?.trim()
  if(!normalized) { return null }
  if(normalized.startsWith('[') && normalized.endsWith(']')) { return normalized }
  return normalized.count(':') > 1 ? "[${normalized}]" : normalized
}

String getSonosLocalUpnpHost(DeviceWrapper dev) {
  String ip = formatSonosDeviceIpForUrl(getSonosDeviceIp(dev))
  return ip ? "${ip}:1400" : null
}

String getSonosLocalUpnpUrl(DeviceWrapper dev) {
  String ip = formatSonosDeviceIpForUrl(getSonosDeviceIp(dev))
  return ip ? "http://${ip}:1400" : null
}

String getSonosLocalApiUrl(DeviceWrapper dev) {
  String ip = formatSonosDeviceIpForUrl(getSonosDeviceIp(dev))
  return ip ? "https://${ip}:1443/api/v1/" : null
}

String getSonosWebsocketUrl(DeviceWrapper dev) {
  String ip = formatSonosDeviceIpForUrl(getSonosDeviceIp(dev))
  return ip ? "wss://${ip}:1443/websocket/api" : null
}


// =============================================================================
// End Getters and Setters
// =============================================================================

// =============================================================================
// App Pages
// =============================================================================
Map mainPage() {
  InstalledAppWrapper discoveryChild = ensureDiscoveryManagementChild()
  String discoveryChildUrl = discoveryChild
      ? "/installedapp/configure/${discoveryChild.getId()}/discoveryPage" : null
  checkForUpdates()
  dynamicPage(title: 'Sonos Advanced Controller', install: true, uninstall: true) {
    section('Management') {
      if(discoveryChildUrl) {
        href(url: discoveryChildUrl, title: 'Sonos Discovery & Management',
            description: 'Open speaker discovery, player management, and group tables', style: 'internal')
      } else {
        paragraph 'The Discovery & Management child app could not be created. Reopen this page to retry.'
      }
      // A missing Presets app file only hides this link; every other part of the controller keeps working.
      InstalledAppWrapper presetsChild = ensureCatalogChild(PRESETS_CHILD_APP_NAME)
      if(presetsChild) {
        href(url: "/installedapp/configure/${presetsChild.getId()}/mainPage", title: 'Sonos Presets',
            description: 'Create switches that group speakers and start a favorite or playlist', style: 'internal')
      } else {
        paragraph 'The Sonos Presets child app could not be created. Install the Sonos Advanced Controller - Presets app code, then reopen this page.'
      }
    }
    section('Media Catalogs') {
      InstalledAppWrapper favoritesChild = ensureCatalogChild(FAVORITES_CHILD_APP_NAME)
      InstalledAppWrapper playlistsChild = ensureCatalogChild(PLAYLISTS_CHILD_APP_NAME)
      if(favoritesChild) {
        href(url: "/installedapp/configure/${favoritesChild.getId()}/mainPage", title: 'Sonos Favorites',
            description: 'View favorites with artwork and IDs', style: 'internal')
      } else {
        paragraph 'The Favorites child app could not be created. Reopen this page to retry.'
      }
      if(playlistsChild) {
        href(url: "/installedapp/configure/${playlistsChild.getId()}/mainPage", title: 'Sonos Playlists',
            description: 'View playlists with artwork and IDs', style: 'internal')
      } else {
        paragraph 'The Playlists child app could not be created. Reopen this page to retry.'
      }
    }
    section('Logging') {
      input 'logLevel', 'enum', title: 'Logging level',
        options: [diagnostic: 'Diagnostic', trace: 'Trace', debug: 'Debug', info: 'Info', warn: 'Warn', error: 'Error', off: 'Off'],
        required: false, defaultValue: 'info', submitOnChange: true
      input 'logExecutionTimers', 'bool', title: 'Log execution timers', required: false, defaultValue: false,
        submitOnChange: true
      input 'logUpnpPayloads', 'bool', title: 'Log UPnP and WebSocket payloads', required: false, defaultValue: false,
        submitOnChange: true
      input 'overrideChildLogging', 'bool', title: 'Override child logging preference',
        description: 'Every Sonos Advanced device logs at this level and with these options, without changing its own setting.',
        required: false, defaultValue: false, submitOnChange: true
    }
    if(state.updateAvailable == true) {
      section('Update Available') {
        paragraph displayNewUiUpdateNotice()
        if(state.updateError) { paragraph "<b>${state.updateError}</b>" }
      }
    }
  }
}

InstalledAppWrapper ensureDiscoveryManagementChild() {
  String childAppName = 'Sonos Advanced Controller - Discovery & Management'
  List<InstalledAppWrapper> childApps = getChildApps() as List<InstalledAppWrapper>
  InstalledAppWrapper child = childApps?.find { candidate ->
    candidate.getName() == childAppName
  }
  if(child) { return child }

  try {
    return app.addChildApp('dwinks', childAppName, 'Sonos Discovery & Management')
  } catch(Exception e) {
    logError("Could not create the Discovery & Management child app: ${e.message}")
    return null
  }
}

/** Ensure exactly one child app of the given name exists; returns it (or null if creation failed). */
InstalledAppWrapper ensureCatalogChild(String childAppName) {
  List<InstalledAppWrapper> childApps = getChildApps() as List<InstalledAppWrapper>
  InstalledAppWrapper child = childApps?.find { InstalledAppWrapper candidate -> candidate.getName() == childAppName }
  if(child) {
    // Earlier versions labeled these 'Sonos Favorites'/'Sonos Playlists'; the label matches the app name now.
    if(child.getLabel() != childAppName) { child.updateLabel(childAppName) }
    return child
  }
  try {
    InstalledAppWrapper created = app.addChildApp('dwinks', childAppName, childAppName)
    if(created) { deliverRetainedCatalogSnapshots() }
    return created
  } catch(Exception e) {
    logError("Could not create the ${childAppName} child app: ${e.message}")
    return null
  }
}

InstalledAppWrapper findCatalogChild(String catalogType) {
  String childAppName = catalogType == 'favorites' ? FAVORITES_CHILD_APP_NAME : (catalogType == 'playlists' ? PLAYLISTS_CHILD_APP_NAME : null)
  if(!childAppName) { return null }
  List<InstalledAppWrapper> childApps = getChildApps() as List<InstalledAppWrapper>
  return childApps?.find { InstalledAppWrapper candidate -> candidate.getName() == childAppName }
}

void putCatalogSnapshot(String dni, String catalogType, List<Map> records) {
  if(!(catalogType in ['favorites', 'playlists']) || !(records instanceof List)) { return }
  withMemoryMap(CATALOG_SNAPSHOTS_MEMORY_KEY) { Map<String, Map> snapshots ->
    snapshots[catalogType] = [dni: dni, records: new ArrayList<Map>(records)]
  }
  scheduleCatalogSnapshotDelivery(catalogType)
}

/**
 * The snapshot in app memory is latest-wins, so each catalog keeps at most one pending delivery: overwrite
 * replaces a delivery that has not run yet, and every player reporting the same household catalog adds no jobs.
 */
void scheduleCatalogSnapshotDelivery(String catalogType) {
  runInMillis(1, catalogType == 'favorites' ? 'deliverFavoritesCatalogSnapshot' : 'deliverPlaylistsCatalogSnapshot',
      [overwrite: true])
}

/** Push the latest battery fields to each battery player's Battery Status child, from a new execution. */
void deliverBatteryStatus() {
  Map<String, Object> batteries = (Map<String, Object>)memoryMapCopy(BATTERY_BY_RINCON_MEMORY_KEY)
  batteries.each { String rincon, Object fields ->
    String dni = getPlayerDniByRincon(rincon)
    ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
    if(player == null || player.getDataValue(HAS_BATTERY_DEVICE_DATA_KEY)?.toString()?.equalsIgnoreCase('true') != true) { return }
    try {
      player.updateBatteryStatus((Map)fields)
    } catch(Exception e) {
      logWarn("Could not deliver battery status to ${dni}: ${e.message}")
    }
  }
}

void deliverFavoritesCatalogSnapshot() { deliverCatalogSnapshot([catalogType: 'favorites']) }

void deliverPlaylistsCatalogSnapshot() { deliverCatalogSnapshot([catalogType: 'playlists']) }

/** Deliver the latest snapshot for one catalog to its child app from a new execution. */
void deliverCatalogSnapshot(Map data) {
  String catalogType = data?.catalogType?.toString()
  Map snapshot = catalogType ? (Map)memoryMapCopy(CATALOG_SNAPSHOTS_MEMORY_KEY)[catalogType] : null
  if(snapshot == null) { return }
  InstalledAppWrapper child = ensureCatalogChild(
      catalogType == 'favorites' ? FAVORITES_CHILD_APP_NAME : PLAYLISTS_CHILD_APP_NAME)
  if(child == null) { return }
  try {
    child.storeCatalogSnapshot((List<Map>)snapshot.records, snapshot.dni?.toString())
  } catch(Exception e) {
    logWarn("Could not deliver ${catalogType} snapshot to its child app: ${e.message}")
  }
  resumePresetCatalogWaiters()
}

/** Re-deliver retained snapshots, for example after a catalog child app was just created. */
void deliverRetainedCatalogSnapshots() {
  memoryMapCopy(CATALOG_SNAPSHOTS_MEMORY_KEY).keySet().each { String catalogType ->
    scheduleCatalogSnapshotDelivery(catalogType)
  }
}

String newUiButtonLink(String buttonName, String linkText, String color = '#1A77C9', String font = '15px', String ariaLabel = null, String cssClass = '', String clickHandler = null) {
  String safeAriaLabel = ariaLabel ? " aria-label='${escapeNewUiHtml(ariaLabel)}'" : ''
  String safeCssClass = cssClass ? " ${escapeNewUiHtml(cssClass)}" : ''
  String action = clickHandler ?: 'buttonClick(this)'
  return "<div class='form-group'><input type='hidden' name='${buttonName}.type' value='button'></div>" +
      "<div style='display:inline-block'><div class='submitOnChange${safeCssClass}' role='button' tabindex='0'${safeAriaLabel} onclick=\"${action}\" onkeydown=\"if(event.key==='Enter'||event.key===' '){event.preventDefault();${action}}\" style='color:${color};cursor:pointer;font-size:${font}'>${linkText}</div></div>" +
      "<input type='hidden' name='settings[${buttonName}]' value=''>"
}

String escapeNewUiHtml(Object value) {
  return StringEscapeUtils.escapeHtml4(StringUtils.defaultString(value?.toString())).replace("'", '&#39;')
}

void appButtonHandler(String buttonName) {
  if(buttonName == 'btnInstallUpdate') { installUpdate(); return }
  if(buttonName == 'btnDismissUpdate') {
    String dismissedVersion = state.latestVersion?.toString() ?: state.latestManifest?.version?.toString()
    if(dismissedVersion) { state.dismissedUpdateVersion = dismissedVersion }
    state.updateAvailable = false
    state.latestVersion = null
    state.latestManifest = null
    state.latestReleaseDate = null
    state.latestReleaseUrl = null
    app.updateLabel('Sonos Advanced Controller')
    app.sendEvent(name: 'newUiUpdateNotice', value: 'dismissed')
  }
}

Map getLegacyDiscoveryState() {
  Object secondaries = state[LEGACY_DISCOVERY_SECONDARIES_STATE_KEY]
  return [secondaries: secondaries instanceof Map ? new LinkedHashMap((Map)secondaries) : [:],
    groupConfigurations: state.userGroups instanceof Map ? new LinkedHashMap((Map)state.userGroups) : [:]]
}

/** Provide pre-migration preferences to the management child before parent cleanup. */
Map getChildManagedSettingsForMigration() {
  Map<String, Object> legacy = [:]
  CHILD_MANAGED_SETTING_NAMES.each { String key ->
    if(settings[key] != null) { legacy[key] = settings[key] }
  }
  return legacy
}

/** Commit child-owned preferences to runtime state and remove their parent preference entries. */
Map acknowledgeChildManagedSettings(Map values) {
  Map<String, Object> managed = state[CHILD_MANAGED_SETTINGS_STATE_KEY] instanceof Map
      ? new LinkedHashMap<String, Object>((Map<String, Object>)state[CHILD_MANAGED_SETTINGS_STATE_KEY]) : [:]
  CHILD_MANAGED_SETTING_NAMES.each { String key ->
    if(values?.containsKey(key)) { managed[key] = values[key] }
    else if(settings[key] != null) { managed[key] = settings[key] }
  }
  managed.remove('libraryIdSMAPI')
  managed.remove('libraryIdUtilities')
  state[CHILD_MANAGED_SETTINGS_STATE_KEY] = managed
  CHILD_MANAGED_SETTING_NAMES.each { String key -> removeAppSetting(key) }
  removeAppSetting('libraryIdSMAPI')
  removeAppSetting('libraryIdUtilities')
  List<String> staleManagementInputs = new ArrayList<String>(settings.keySet()).collect { Object key -> key?.toString() }
      .findAll { String key -> key && (key.startsWith('newUi') || key.startsWith('btnNewUi') ||
          key.startsWith('btnConfirmNewUi') || key.startsWith('btnCancelNewUi') ||
          key in ['btnExtend60', 'btnExtend300', 'createSelectedPlayers', 'removeUnselectedPlayers',
            'createPlayerDevices', 'saveManagedGroup', 'deleteManagedGroup', 'cancelManagedGroup']) }
  staleManagementInputs.each { String key -> removeAppSetting(key) }
  return [accepted: true]
}

void updateChildManagedSettings(Map values) {
  Map<String, Object> managed = state[CHILD_MANAGED_SETTINGS_STATE_KEY] instanceof Map
      ? new LinkedHashMap<String, Object>((Map<String, Object>)state[CHILD_MANAGED_SETTINGS_STATE_KEY]) : [:]
  CHILD_MANAGED_SETTING_NAMES.each { String key ->
    if(values?.containsKey(key)) { managed[key] = values[key] }
  }
  state[CHILD_MANAGED_SETTINGS_STATE_KEY] = managed
  runIn(1, 'applyChildManagedSettings', [overwrite: true])
}

void applyChildManagedSettings() {
  try { configureAlarmManagement() }
  catch(Exception e) { logError("Alarm management settings update failed: ${e.message}") }
  refreshPlayerAnnouncementPolicySnapshots(false)
}

/** Receive a complete player preference snapshot. */
void playerPreferencesUpdated(Map payload) {
  String dni = payload?.deviceDni?.toString()
  ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
  if(player == null || !player.getDataValue('id')) { return }
  Map<String, Object> preferences = normalizePlayerPreferenceSnapshot(
      payload?.preferences instanceof Map ? (Map)payload.preferences : [:])
  Boolean trackDataNewlyDisabled = false
  mutateAppData(PLAYER_PREFERENCES_BY_DNI_STATE_KEY) { Object current ->
    Map<String, Map<String, Object>> snapshots = current instanceof Map
        ? new LinkedHashMap<String, Map<String, Object>>((Map<String, Map<String, Object>>)current) : [:]
    Map<String, Object> previous = snapshots[dni]
    trackDataNewlyDisabled = previous != null && !toBooleanPreference(previous.disableTrackDataEvents, true) &&
        preferences.disableTrackDataEvents == true
    snapshots[dni] = preferences
    return snapshots
  }
  if(trackDataNewlyDisabled) {
    // The player and its group devices take trackData from the app with this player's preferences.
    runInMillis(1, 'clearDisabledTrackDataCallback', [overwrite: false, data: [dni: dni]])
  }
}

/**
 * A player turned trackData off: clear it on the player and the group devices it coordinates. Runs under the player's
 * AVT publish lock, so a publication formatted with the old preferences cannot land after it; the player's own clear on
 * save can run before such a publication.
 */
void clearDisabledTrackDataCallback(Map data) {
  String dni = data?.dni?.toString()
  String rincon = getPlayerRinconByDni(dni)
  if(!rincon) { return }
  synchronized(appLock("publish:${dni}:avt".toString())) {
    if(!isPlayerAttributeDisabledByDni(dni, 'trackData')) { return }
    ([dni] + getGroupDeviceDnisForCoordinator(rincon)).each { String target -> sendChildEventByDniResult(target, 'trackData', '{}') }
  }
}

/** Receive a complete group preference snapshot. */
void groupPreferencesUpdated(Map payload) {
  String dni = payload?.deviceDni?.toString()
  ChildDeviceWrapper groupDevice = dni ? getChildDevice(dni) : null
  if(groupDevice == null || groupDevice.getDataValue('id') ||
      (!dni.contains(GROUP_DEVICE_DNI_MARKER) && groupDevice.getDataValue('groupCoordinatorId') == null)) { return }
  Map<String, Object> preferences = normalizeGroupPreferenceSnapshot(
      payload?.preferences instanceof Map ? (Map)payload.preferences : [:])
  Boolean volumeChanged = false
  Boolean wasGuarded = true
  mutateAppData(GROUP_PREFERENCES_BY_DNI_STATE_KEY) { Object current ->
    Map<String, Map<String, Object>> snapshots = current instanceof Map
        ? new LinkedHashMap<String, Map<String, Object>>((Map<String, Map<String, Object>>)current) : [:]
    volumeChanged = snapshots[dni]?.useProportionalVolume != preferences.useProportionalVolume ||
        snapshots[dni]?.controlUngroupedIndividually != preferences.controlUngroupedIndividually
    wasGuarded = toBooleanPreference(snapshots[dni]?.onlyUpdateWhenActive, true)
    snapshots[dni] = preferences
    return snapshots
  }
  if(volumeChanged) { queueVolumeRecalculation([], [dni], false) }
  if(wasGuarded != preferences.onlyUpdateWhenActive) {
    // Group device writes happen from a new execution, never inside this child entry point.
    runInMillis(1, 'applyGroupGuardChangeCallback', [overwrite: false, data: [dni: dni]])
  }
}

/** The active-group guard was toggled: fill in skipped attributes when it was turned off, clear an inactive group when turned on. */
void applyGroupGuardChangeCallback(Map data) {
  String dni = data?.dni?.toString()
  ChildDeviceWrapper groupDevice = dni ? getChildDevice(dni) : null
  if(groupDevice == null) { return }
  if(!isGroupGuardEnabled(groupDevice)) {
    republishGroupPlayback(groupDevice)
  } else {
    synchronized(appLock("group:${dni}".toString())) {
      if(groupDevice.currentValue('switch', true)?.toString() != 'on' && isGroupResetWhenInactiveEnabled(groupDevice)) {
        sendChildAttributeEvents(groupDevice, new LinkedHashMap<String, Object>(GROUP_PLAYBACK_RESET_ATTRIBUTES))
      }
    }
  }
}

Boolean isGroupGuardEnabled(ChildDeviceWrapper groupDevice) {
  return toBooleanPreference(getGroupPreference(groupDevice, 'onlyUpdateWhenActive', true), true)
}

Boolean isGroupResetWhenInactiveEnabled(ChildDeviceWrapper groupDevice) {
  return toBooleanPreference(getGroupPreference(groupDevice, 'resetAttributesWhenInactive', true), true)
}

/**
 * Re-send the coordinator's current playback state to one group device. The snapshot is read and delivered while
 * holding the coordinator's AVT publish lock and sent directly, so a live AVTransport update either precedes it
 * (and is included) or follows it; the one-second group drain is never used for it.
 */
void republishGroupPlayback(ChildDeviceWrapper groupDevice) {
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  String coordinatorId = groupDevice.getDataValue('groupCoordinatorId')
  List<String> playerIds = getAllPlayersForGroupDevice(groupDevice).unique()
  ChildDeviceWrapper configuredCoordinator = coordinatorId ? rinconMap[coordinatorId] : null
  ChildDeviceWrapper coordinator = resolveGroupCommandCoordinator(configuredCoordinator, playerIds, rinconMap)
  if(coordinator == null) { return }
  String coordinatorDni = coordinator.getDeviceNetworkId()?.toString()
  synchronized(appLock("publish:${coordinatorDni}:avt".toString())) {
    Map<String, Object> attributes = buildGroupPlaybackAttributes(groupDevice, coordinator)
    attributes.keySet().retainAll { String name -> GROUP_PLAYBACK_ATTRIBUTES.contains(name) }
    deliverGroupAttributes(groupDevice, attributes)
  }
}

void republishGroupPlaybackCallback(Map data) {
  ChildDeviceWrapper groupDevice = data?.dni ? getChildDevice(data.dni.toString()) : null
  if(groupDevice != null) { republishGroupPlayback(groupDevice) }
}

Map<String, Object> normalizePlayerPreferenceSnapshot(Map values) {
  Integer boost = toBigDecimal(values?.ttsBoostAmount)?.intValue()
  if(!(boost in [-10, -5, 0, 5, 10, 15, 20])) { boost = 10 }
  return [
    disableAlbumArtEvents: toBooleanPreference(values?.disableAlbumArtEvents, true),
    disableArtistAlbumTrackEvents: toBooleanPreference(values?.disableArtistAlbumTrackEvents, false),
    disableTrackDataEvents: toBooleanPreference(values?.disableTrackDataEvents, true),
    enableTrackPositionUpdates: toBooleanPreference(values?.enableTrackPositionUpdates, false),
    includeTrackDataMetaData: toBooleanPreference(values?.includeTrackDataMetaData, false),
    chimeBeforeHighPriorityTTS: toBooleanPreference(values?.chimeBeforeHighPriorityTTS, false),
    chimeBeforeStandardPriorityTTS: toBooleanPreference(values?.chimeBeforeStandardPriorityTTS, false),
    ttsBoostAmount: boost,
    enableAirPlayUnmuteVolumeFix: toBooleanPreference(values?.enableAirPlayUnmuteVolumeFix, true)
  ]
}

Map<String, Object> normalizeGroupPreferenceSnapshot(Map values) {
  return [
    chimeBeforeStandardPriorityTTS: toBooleanPreference(values?.chimeBeforeStandardPriorityTTS, false),
    chimeBeforeHighPriorityTTS: toBooleanPreference(values?.chimeBeforeHighPriorityTTS, false),
    disableAlbumArtEvents: toBooleanPreference(values?.disableAlbumArtEvents, true),
    enableTrackPositionUpdates: toBooleanPreference(values?.enableTrackPositionUpdates, false),
    onlyUpdateWhenActive: toBooleanPreference(values?.onlyUpdateWhenActive, true),
    resetAttributesWhenInactive: toBooleanPreference(values?.resetAttributesWhenInactive, true),
    useProportionalVolume: toBooleanPreference(values?.useProportionalVolume, true),
    controlUngroupedIndividually: toBooleanPreference(values?.controlUngroupedIndividually, false)
  ]
}

Boolean toBooleanPreference(Object raw, Boolean defaultValue) {
  if(raw == null) { return defaultValue }
  if(raw instanceof Boolean) { return (Boolean)raw }
  String normalized = raw.toString().trim().toLowerCase(Locale.ROOT)
  if(normalized in ['true', '1', 'on', 'yes']) { return true }
  if(normalized in ['false', '0', 'off', 'no']) { return false }
  return defaultValue
}

Map<String, Object> getPlayerPreferenceSnapshot(ChildDeviceWrapper player) {
  String dni = player?.getDeviceNetworkId()?.toString()
  Map snapshots = atomicState[PLAYER_PREFERENCES_BY_DNI_STATE_KEY] instanceof Map
      ? (Map)atomicState[PLAYER_PREFERENCES_BY_DNI_STATE_KEY] : [:]
  return snapshots[dni] instanceof Map ? (Map<String, Object>)snapshots[dni] : [:]
}

Map<String, Object> getGroupPreferenceSnapshot(ChildDeviceWrapper groupDevice) {
  String dni = groupDevice?.getDeviceNetworkId()?.toString()
  Map snapshots = atomicState[GROUP_PREFERENCES_BY_DNI_STATE_KEY] instanceof Map
      ? (Map)atomicState[GROUP_PREFERENCES_BY_DNI_STATE_KEY] : [:]
  return snapshots[dni] instanceof Map ? (Map<String, Object>)snapshots[dni] : [:]
}

Object getPlayerPreference(ChildDeviceWrapper player, String key, Object defaultValue = null) {
  Map<String, Object> snapshot = getPlayerPreferenceSnapshot(player)
  return snapshot.containsKey(key) ? snapshot[key] : defaultValue
}

Object getGroupPreference(ChildDeviceWrapper groupDevice, String key, Object defaultValue = null) {
  Map<String, Object> snapshot = getGroupPreferenceSnapshot(groupDevice)
  return snapshot.containsKey(key) ? snapshot[key] : defaultValue
}

void removeAppSetting(String key) {
  try { app.removeSetting(key) } catch(Exception ignored) { }
  try { settings.remove(key) } catch(Exception ignored) { }
  try { app.updatedSettings?.remove(key) } catch(Exception ignored) { }
}

Object getAppPreference(String key, Object defaultValue = null) {
  Map managed = state[CHILD_MANAGED_SETTINGS_STATE_KEY] instanceof Map
      ? (Map)state[CHILD_MANAGED_SETTINGS_STATE_KEY] : [:]
  return managed.containsKey(key) ? managed[key] : (settings[key] != null ? settings[key] : defaultValue)
}

void acknowledgeLegacyDiscoveryState() {
  state.remove(LEGACY_DISCOVERY_SECONDARIES_STATE_KEY)
  state.remove('userGroups')
  ['groupDevices', 'newGroupName', 'newGroupCoordinator',
    'newGroupPlayers', 'editDeleteGroup'].each { String settingName ->
    try { app.removeSetting(settingName) } catch(Exception ignored) { }
    try { settings.remove(settingName) } catch(Exception ignored) { }
    try { app.updatedSettings?.remove(settingName) } catch(Exception ignored) { }
  }
}

Map registerDiscoveryManagementChild(Object childInstanceId) {
  String childId = childInstanceId?.toString()
  if(!childId || !(childId ==~ /[0-9]{1,12}/)) { return [accepted: false, owner: false] }
  String ownerId = state[DISCOVERY_MANAGEMENT_CHILD_ID_STATE_KEY]?.toString()
  if(!ownerId) {
    state[DISCOVERY_MANAGEMENT_CHILD_ID_STATE_KEY] = childId
    ownerId = childId
  }
  return [accepted: true, owner: ownerId == childId, ownerId: ownerId]
}

void unregisterDiscoveryManagementChild(Object childInstanceId) {
  if(state[DISCOVERY_MANAGEMENT_CHILD_ID_STATE_KEY]?.toString() == childInstanceId?.toString()) {
    state.remove(DISCOVERY_MANAGEMENT_CHILD_ID_STATE_KEY)
  }
}

Map getProvisioningSnapshot() {
  Map<String, String> players = [:]
  Map<String, String> playerNames = [:]
  List<Map<String, Object>> playerRows = []
  getCurrentPlayerDevices().each { ChildDeviceWrapper player ->
    String dni = player.getDeviceNetworkId()?.toString()
    if(dni) {
      players[dni] = player.getDataValue('name')?.toString() ?: player.label?.toString() ?: dni
      String playerId = player.getDataValue('id')?.toString() ?: dni
      playerNames[playerId] = players[dni]
      List<Map<String, Object>> secondaries = []
      companionAddresses(player).each { String id, String ip ->
        secondaries.add([id: id, endpointCheck: appMemory().get("endpointCheck:${dni}:${id}".toString()), deviceIp: ip])
      }
      playerRows.add([deviceNetworkId: dni,
        deviceId: player.id?.toString(),
        id: player.getDataValue('id')?.toString() ?: dni,
        name: players[dni],
        model: (player.getDataValue('modelDisplayName') ?: player.getDataValue('modelName'))?.toString(),
        ip: getSonosDeviceIp(player), endpointCheck: appMemory().get("endpointCheck:${dni}:${playerId}".toString()),
        secondaries: secondaries])
    }
  }
  List<Map<String, Object>> groupRows = []
  getCurrentGroupDevices().each { ChildDeviceWrapper group ->
    String dni = group.getDeviceNetworkId()?.toString()
    String name = extractGroupNameFromDni(dni)
    if(name) {
      groupRows.add([name: name,
        deviceId: group.id?.toString(),
        coordinatorId: group.getDataValue('groupCoordinatorId')?.toString(),
        followerIds: splitTokens(group.getDataValue('playerIds')?.toString(), ',')])
    }
  }
  return [players: players, playerNames: playerNames, playerRows: playerRows, groups: groupRows]
}

Map submitGroupConfigurationSync(Map request) {
  if(request?.schemaVersion != 1 || !request.requestId || !(request.groups instanceof Map)) {
    return [accepted: false, error: 'invalid_request']
  }
  Map groups = (Map)request.groups
  if(groups.size() > 64 || request.requestId.toString().length() > 80) {
    return [accepted: false, error: 'request_too_large']
  }
  Map<String, Map> validated = [:]
  groups.each { Object rawName, Object rawDefinition ->
    String name = rawName?.toString()?.trim()
    if(!name || name.length() > 128 || !(rawDefinition instanceof Map)) { return }
    Map definition = (Map)rawDefinition
    String coordinatorId = definition.groupCoordinatorId?.toString()
    List<String> followers = normalizeGroupPlayerIds(definition.playerIds)
    if(coordinatorId && !followers.isEmpty() && coordinatorId.length() <= 128 &&
        followers.size() <= 64 && followers.every { String id -> id.length() <= 128 && id ==~ /[A-Za-z0-9:._-]+/ }) {
      validated[name] = [groupCoordinatorId: coordinatorId, playerIds: followers]
    }
  }
  if(validated.size() != groups.size()) { return [accepted: false, error: 'invalid_group_data'] }
  String requestId = request.requestId.toString()
  Map queue = state[PENDING_GROUP_CONFIGURATION_REQUESTS_KEY] instanceof Map
      ? new LinkedHashMap((Map)state[PENDING_GROUP_CONFIGURATION_REQUESTS_KEY]) : [:]
  if(queue.containsKey(requestId)) { return [accepted: true, requestId: requestId] }
  if(queue.size() >= 8) { return [accepted: false, error: 'queue_full'] }
  queue[requestId] = [groups: validated]
  state[PENDING_GROUP_CONFIGURATION_REQUESTS_KEY] = queue
  runIn(1, 'drainGroupConfigurationRequests', [overwrite: false])
  return [accepted: true, requestId: requestId]
}

Map submitGroupManagementRequest(Map request) {
  if(request?.schemaVersion != 1 || !request.requestId ||
      !(request.action in ['upsert', 'delete'])) {
    return [accepted: false, error: 'invalid_request']
  }
  String requestId = request.requestId.toString()
  if(requestId.length() > 80) { return [accepted: false, error: 'invalid_request'] }
  Map queue = state[PENDING_GROUP_CONFIGURATION_REQUESTS_KEY] instanceof Map
      ? new LinkedHashMap((Map)state[PENDING_GROUP_CONFIGURATION_REQUESTS_KEY]) : [:]
  if(queue.containsKey(requestId)) { return [accepted: true, requestId: requestId] }
  if(queue.size() >= 8) { return [accepted: false, error: 'queue_full'] }
  String name = request.name?.toString()?.trim()
  String oldName = request.oldName?.toString()?.trim()
  if(!name || name.length() > 128 || (oldName && oldName.length() > 128)) {
    return [accepted: false, error: 'invalid_group_name']
  }
  Map queued = [action: request.action.toString(), name: name, oldName: oldName]
  if(request.action == 'upsert') {
    String coordinatorId = request.groupCoordinatorId?.toString()
    List<String> followers = normalizeGroupPlayerIds(request.playerIds)
    Set<String> installedPlayers = getCurrentPlayerDevices().collect { ChildDeviceWrapper player ->
      player.getDataValue('id')?.toString()
    }.findAll { String id -> id } as Set<String>
    if(!coordinatorId || !installedPlayers.contains(coordinatorId) || followers.isEmpty() ||
        followers.size() > 64 || followers.contains(coordinatorId) ||
        followers.any { String id -> !installedPlayers.contains(id) }) {
      return [accepted: false, error: 'invalid_players']
    }
    queued.groupCoordinatorId = coordinatorId
    queued.playerIds = followers.unique()
  }
  queue[requestId] = queued
  state[PENDING_GROUP_CONFIGURATION_REQUESTS_KEY] = queue
  runIn(1, 'drainGroupConfigurationRequests', [overwrite: false])
  return [accepted: true, requestId: requestId]
}

Map getGroupManagementResult(String requestId) {
  if(!requestId || requestId.length() > 80) { return [status: 'invalid_request'] }
  Map results = state[GROUP_MANAGEMENT_RESULTS_KEY] instanceof Map
      ? (Map)state[GROUP_MANAGEMENT_RESULTS_KEY] : [:]
  Map result = results[requestId] instanceof Map ? (Map)results[requestId] : null
  return result ? new LinkedHashMap(result) : [status: 'pending']
}

void drainGroupConfigurationRequests() {
  Map queue = state[PENDING_GROUP_CONFIGURATION_REQUESTS_KEY] instanceof Map
      ? new LinkedHashMap((Map)state[PENDING_GROUP_CONFIGURATION_REQUESTS_KEY]) : [:]
  if(queue.isEmpty()) { return }
  String requestId = queue.keySet().iterator().next().toString()
  Map request = (Map)queue[requestId]
  queue.remove(requestId)
  state[PENDING_GROUP_CONFIGURATION_REQUESTS_KEY] = queue
  try {
    if(request.action == 'delete') {
      String oldName = request.oldName?.toString()
      String dni = "${app.id}-SonosGroupDevice-${oldName ?: request.name}"
      if(app.getChildDevice(dni)) { app.deleteChildDevice(dni) }
    } else if(request.action == 'upsert') {
      String oldName = request.oldName?.toString()
      String name = request.name?.toString()
      if(oldName && oldName != name) {
        String oldDni = "${app.id}-SonosGroupDevice-${oldName}"
        ChildDeviceWrapper existing = app.getChildDevice(oldDni)
        if(existing) {
          existing.setDeviceNetworkId("${app.id}-SonosGroupDevice-${name}")
          existing.setLabel("Sonos Group: ${name}")
        }
      }
      upsertGroupDevice(name, request)
      String dni = "${app.id}-SonosGroupDevice-${name}"
      DeviceWrapper createdDevice = app.getChildDevice(dni)
      recordGroupManagementResult(requestId, [status: createdDevice ? 'created' : 'failed',
        name: name, deviceId: createdDevice?.getId()?.toString()])
    } else {
      Map groups = request.groups instanceof Map ? (Map)request.groups : [:]
      groups.each { String name, Map definition -> upsertGroupDevice(name, definition) }
    }
    runIn(1, 'subscribeToGroupCommandRequests')
  } catch(Exception e) {
    logError("Group configuration sync ${requestId} failed: ${e.message}")
    if(request.action == 'upsert') {
      recordGroupManagementResult(requestId, [status: 'failed', name: request.name?.toString()])
    }
  }
  if(queue) { runIn(1, 'drainGroupConfigurationRequests', [overwrite: false]) }
}

void recordGroupManagementResult(String requestId, Map result) {
  Map results = state[GROUP_MANAGEMENT_RESULTS_KEY] instanceof Map
      ? new LinkedHashMap((Map)state[GROUP_MANAGEMENT_RESULTS_KEY]) : [:]
  results[requestId] = new LinkedHashMap(result) + [completedAt: now()]
  while(results.size() > 16) { results.remove(results.keySet().iterator().next()) }
  state[GROUP_MANAGEMENT_RESULTS_KEY] = results
}

/**
 * Queue the creation of one player. A request names one player (its DNI and topology data) and the secondaries
 * that belong to it; the app never creates more than one player per request.
 */
Map submitPlayerProvisioningRequest(Map request) {
  if(request?.schemaVersion != 2 || !request.requestId || !(request.dni instanceof CharSequence) ||
      !(request.player instanceof Map) || !(request.secondaries instanceof Map)) {
    return [accepted: false, error: 'invalid_request']
  }
  String dni = request.dni.toString()
  Map secondaries = (Map)request.secondaries
  if(secondaries.size() > 16 || request.requestId.toString().length() > 80) {
    return [accepted: false, error: 'request_too_large']
  }
  if(dni.length() > 128 || !(dni ==~ /[A-Za-z0-9:._-]+/)) { return [accepted: false, error: 'invalid_selection'] }
  // A player is created from household topology alone. Capabilities and the household ID are read by the
  // driver itself, and model fields are not stored on the device.
  Set<String> allowedFields = ['id', 'name', 'deviceIp', 'hostId', 'upnpPort', 'zoneKind', 'eventTransport'] as Set<String>
  Map<String, Object> player = detachProvisioningMap((Map)request.player, allowedFields)
  if(!['id', 'deviceIp'].every { String key -> player[key] != null && player[key].toString().trim() }) {
    return [accepted: false, error: 'invalid_player_data']
  }
  Set<String> allowedSecondaryFields = ['id', 'primaryDeviceId', 'deviceIp', 'hostId', 'upnpPort', 'zoneKind'] as Set<String>
  Map<String, Map> validatedSecondaries = [:]
  secondaries.each { Object key, Object raw ->
    if(key instanceof String && raw instanceof Map && ((Map)raw).id && ((Map)raw).primaryDeviceId) {
      validatedSecondaries[key.toString()] = detachProvisioningMap((Map)raw, allowedSecondaryFields)
    }
  }
  if(validatedSecondaries.size() != secondaries.size()) { return [accepted: false, error: 'invalid_secondary_data'] }
  Map<String, Object> queue = state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY] instanceof Map
      ? new LinkedHashMap((Map)state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY]) : [:]
  String requestId = request.requestId.toString()
  if(queue.containsKey(requestId) || ((Map)(state[PLAYER_PROVISIONING_REQUEST_STATUS_KEY] ?: [:])).containsKey(requestId)) {
    return [accepted: true, requestId: requestId]
  }
  if(queue.size() >= 8) { return [accepted: false, error: 'queue_full'] }
  queue[requestId] = [dni: dni, player: player, secondaries: validatedSecondaries]
  state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY] = queue
  recordPlayerProvisioningStatus(requestId, 'queued')
  runIn(1, 'drainPlayerProvisioningRequests', [overwrite: false])
  return [accepted: true, requestId: requestId]
}

Map<String, Object> detachProvisioningMap(Map source, Set<String> allowedFields) {
  Map<String, Object> detached = [:]
  source.each { Object field, Object value ->
    if(field instanceof String && allowedFields.contains(field.toString()) && value != null) {
      Object copied = detachProvisioningValue(value, 0)
      if(copied != null) { detached[field.toString()] = copied }
    }
  }
  return detached
}

Object detachProvisioningValue(Object value, Integer depth) {
  if(value == null) { return null }
  if(value instanceof String) { return value.toString().length() <= 4096 ? value.toString() : null }
  if(value instanceof Number || value instanceof Boolean) { return value }
  if(depth >= 3) { return null }
  if(value instanceof Map && ((Map)value).size() <= 64) {
    Map<String, Object> detached = [:]
    ((Map)value).each { Object key, Object nested ->
      if(key instanceof String) {
        Object copied = detachProvisioningValue(nested, depth + 1)
        if(copied != null) { detached[key.toString()] = copied }
      }
    }
    return detached
  }
  if(value instanceof Collection && ((Collection)value).size() <= 128) {
    List detached = []
    ((Collection)value).each { Object nested ->
      Object copied = detachProvisioningValue(nested, depth + 1)
      if(copied != null) { detached.add(copied) }
    }
    return detached
  }
  return null
}

Map submitPlayerRemovalRequest(Map request) {
  if(request?.schemaVersion != 1 || !request.requestId || !(request.remove instanceof Collection)) {
    return [accepted: false, error: 'invalid_request']
  }
  List<String> requested = ((Collection)request.remove).collect { Object value -> value?.toString() }.findAll { String value -> value }.unique()
  if(requested.size() > 64 || request.requestId.toString().length() > 80) { return [accepted: false, error: 'invalid_request'] }
  Set<String> installed = getCurrentPlayerDevices().collect { ChildDeviceWrapper player ->
    player.getDeviceNetworkId()?.toString()
  }.findAll { String dni -> dni } as Set<String>
  List<String> remove = requested.findAll { String dni -> installed.contains(dni) }
  if(remove.size() != requested.size()) { return [accepted: false, error: 'unknown_device'] }
  String requestId = request.requestId.toString()
  Map queue = state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY] instanceof Map
      ? new LinkedHashMap((Map)state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY]) : [:]
  if(queue.containsKey(requestId) || ((Map)(state[PLAYER_PROVISIONING_REQUEST_STATUS_KEY] ?: [:])).containsKey(requestId)) {
    return [accepted: true, requestId: requestId]
  }
  if(queue.size() >= 8) { return [accepted: false, error: 'queue_full'] }
  queue[requestId] = [remove: remove]
  state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY] = queue
  recordPlayerProvisioningStatus(requestId, 'queued')
  runIn(1, 'drainPlayerProvisioningRequests', [overwrite: false])
  return [accepted: true, requestId: requestId]
}

void recordPlayerProvisioningStatus(String requestId, String status) {
  Map statuses = state[PLAYER_PROVISIONING_REQUEST_STATUS_KEY] instanceof Map
      ? new LinkedHashMap((Map)state[PLAYER_PROVISIONING_REQUEST_STATUS_KEY]) : [:]
  statuses[requestId] = [status: status, updatedAt: now()]
  while(statuses.size() > 20) { statuses.remove(statuses.keySet().iterator().next()) }
  state[PLAYER_PROVISIONING_REQUEST_STATUS_KEY] = statuses
}

void drainPlayerProvisioningRequests() {
  Map queue = state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY] instanceof Map
      ? new LinkedHashMap((Map)state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY]) : [:]
  if(queue.isEmpty()) { return }
  String requestId = queue.keySet().iterator().next().toString()
  Map request = (Map)queue[requestId]
  queue.remove(requestId)
  state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY] = queue
  recordPlayerProvisioningStatus(requestId, 'processing')
  try {
    if(request.remove instanceof Collection) {
      ((Collection)request.remove).each { Object rawDni ->
        String dni = rawDni?.toString()
        ChildDeviceWrapper player = dni ? app.getChildDevice(dni) : null
        if(player && player.getDataValue('id')) {
          app.deleteChildDevice(dni)
          withMemoryMap(PLAY_MODE_LATEST_MEMORY_KEY) { Map<String, Map> latest -> latest.remove(dni) }
          evictZgtSubscriber(dni, 'player deleted')
        }
      }
      refreshGroupDeviceCoordinators()
      runIn(1, 'subscribeToGroupCommandRequests')
    } else {
      Boolean created = provisionPlayerDevice(request.dni.toString(), (Map)request.player, (Map<String, Map>)request.secondaries)
      runIn(3, 'finalizeProvisionedPlayerCreation', [data: [requestId: requestId, created: created ? 1 : 0]])
    }
    recordPlayerProvisioningStatus(requestId, 'complete')
  } catch(Exception e) {
    recordPlayerProvisioningStatus(requestId, 'failed')
    logError("Player management request ${requestId} failed: ${e.message}")
  }
  if(queue) { runIn(1, 'drainPlayerProvisioningRequests', [overwrite: false]) }
}

void installed() { initialize() }
void updated() { configure(false) }
void initialize() { configure(true) }

@Field static final String ANNOUNCEMENT_POLICY_SETTINGS_STATE_KEY = 'announcementPolicySettings'

/** Record each group device's coordinator RINCON so AVT delivery can address group devices by DNI alone. */
void refreshGroupDeviceCoordinators(List<ChildDeviceWrapper> children = null) {
  Map<String, String> registry = [:]
  (children ?: app.getChildDevices() ?: []).each { ChildDeviceWrapper child ->
    String coordinatorId = child.getDataValue('groupCoordinatorId')
    String dni = child.getDeviceNetworkId()
    if(child.getDataValue('id') == null && coordinatorId && dni) { registry[dni] = coordinatorId }
  }
  state[GROUP_DEVICE_COORDINATORS_STATE_KEY] = registry
}

void configure(Boolean startup = false) {
  if(startup) { beginPlayerStartupSession('appInitialize', getHubUptimeSeconds() < STARTUP_BOOT_UPTIME_SECONDS) }
  applyLogLevelChange()
  synchronizeDiscoveryChildLogLevel()
  queueChildLoggingOverridePush()
  logDebug("${app.name} updated")
  // Prune retired parent keys after management state has moved to the child app.
  migrateSharedDataToAtomicState()
  Map<String, Object> pruneResult = pruneOrphanedAppPersistence()
  // Log summary is already emitted by prune; keep reference for debugging.
  logDebug("App persistence prune completed: ${pruneResult}")
  unsubscribe()
  unschedule('drainAnnouncementPolicyRefreshQueue')
  subscribe(location, 'systemStart', 'systemStartHandler')
  schedulePlayerDisabledCheck()
  scheduleUpdateCheck()
  checkForUpdates()

  // Initialize settings with defaults
  if(settings.skipOrphanRemoval == null) { settings.skipOrphanRemoval = false }
  if(settings.descriptionTextEnable == null) { settings.descriptionTextEnable = true }

  try { createGroupDevices() }
  catch (Exception e) { logError("createGroupDevices() Failed: ${e}")}
  try { configureAlarmManagement() }
  catch (Exception e) { logError("configureAlarmManagement() Failed: ${e}") }
  refreshGroupDeviceCoordinators()
  refreshPlayerAnnouncementPolicySnapshots(startup)
  unschedule('refreshStaticDriverActivePlayerRoster') // retired 5-minute roster schedule from older versions
  subscribeToGroupCommandRequests()
  Map activeGroupOperation = getActiveGroupOperation()
  if(activeGroupOperation != null) {
    refreshGroupOperationTopology([operationId: activeGroupOperation.operationId])
    runIn(1, 'advanceGroupTopologyOperation', [
      overwrite: true,
      data: [operationId: activeGroupOperation.operationId]
    ])
  }
  if(state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY] instanceof Map && !((Map)state[PENDING_PLAYER_PROVISIONING_REQUESTS_KEY]).isEmpty()) {
    runIn(1, 'drainPlayerProvisioningRequests', [overwrite: false])
  }

  unschedule('appGetFavoritesLocal')

  // Schedule TTS voice cache refresh: 30s delay for hub readiness, then daily at 3 AM
  unschedule('refreshTTSVoiceCache')
  runIn(30, 'refreshTTSVoiceCache')
  schedule('0 0 3 * * ?', 'refreshTTSVoiceCache')

  // Catalog refresh is notification-driven now; clear the retired daily job left on existing hubs.
  unschedule('refreshFavoritesAndPlaylists')
  ensureCatalogChild(FAVORITES_CHILD_APP_NAME)
  ensureCatalogChild(PLAYLISTS_CHILD_APP_NAME)
  ensureCatalogChild(PRESETS_CHILD_APP_NAME)
  scheduleEvaluatePresets(true)
  // A save must never leave the household without a ZGT subscriber; startup runs its own election.
  if(!startup) { runInMillis(2000, 'ensureZgtElectionAfterSave', [overwrite: true]) }
}

/** After a preferences save, ask the players to elect a ZGT subscriber when none is stored. */
void ensureZgtElectionAfterSave() {
  Boolean electionExists = false
  Long waitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', waitStart)
    electionExists = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now()) != null
  }
  if(electionExists) { return }
  logDebug('No ZGT election is stored after the save; asking the players to elect a subscriber')
  requestZgtReelection([:])
}

/** Keep discovery diagnostics under the parent app's logging preference. */
void synchronizeDiscoveryChildLogLevel() {
  String selectedLevel = getConfiguredLogLevel()
  List<InstalledAppWrapper> children = getChildApps() as List<InstalledAppWrapper>
  InstalledAppWrapper discoveryChild = children?.find { InstalledAppWrapper candidate ->
    candidate.getName() == 'Sonos Advanced Controller - Discovery & Management'
  }
  if(discoveryChild && discoveryChild.getSetting('logLevel')?.toString() != selectedLevel) {
    discoveryChild.updateSetting('logLevel', [type: 'enum', value: selectedLevel])
  }
  [FAVORITES_CHILD_APP_NAME, PLAYLISTS_CHILD_APP_NAME, PRESETS_CHILD_APP_NAME].each { String catalogChildName ->
    InstalledAppWrapper catalogChild = children?.find { InstalledAppWrapper candidate -> candidate.getName() == catalogChildName }
    if(catalogChild && catalogChild.getSetting('logLevel')?.toString() != selectedLevel) {
      catalogChild.updateSetting('logLevel', [type: 'enum', value: selectedLevel])
    }
  }
}

void systemStartHandler(Object event = null) {
  // Players re-subscribe after boot and Sonos sends a full AVT on subscribe, so the cache refills itself.
  appMemory().remove(AVT_EVENTS_BY_DNI_STATE_KEY)
  beginPlayerStartupSession('systemStart', true)
}

// =============================================================================
// Deferred player startup
// =============================================================================

Map newPlayerStartupSession(String reason, Boolean boot, Map previous = null) {
  Long startedAt = now()
  Map<String, Map> registered = [:]
  if(previous?.registered instanceof Map) {
    ((Map<String, Map>)previous.registered).each { String dni, Map player ->
      registered[dni] = [reason: player.reason?.toString() ?: 'firstSinceLoad',
        status: 'queued', requestedAt: (player.requestedAt ?: startedAt) as Long,
        registeredAt: (player.registeredAt ?: startedAt) as Long, acks: [:]]
    }
  }
  // A short session starts in Collect, so arm its quiet window and cap now: players that stay online never
  // check in, and the session must still reach Open.
  Long collectStartedAt = boot ? null : startedAt
  return [token: UUID.randomUUID().toString(), reason: reason, kind: boot ? 'boot' : 'short',
    forceElectionReset: boot == true, electionResetDone: false, electionClaimed: false, openClaimed: false,
    stage: boot ? 'settle' : 'collect', status: 'running', startedAt: startedAt,
    stageStartedAt: startedAt, stageTimings: [:], expectedDnis: [], registered: registered,
    collectStartedAt: collectStartedAt, collectQuietAt: collectStartedAt, collectQuietJobAt: null,
    collectCapAt: collectStartedAt != null ? collectStartedAt + STARTUP_COLLECT_CAP_MS : null, collectCapJobAt: null,
    lowLagCount: 0, lowLagReady: false, lagWaitStartedAt: startedAt, lagSamples: [], callSamples: [],
    lagBackstops: 0, backstops: 0, participants: [], ownerDni: null, currentDni: null, playerQueue: [], playerIndex: 0,
    playerWaitStartedAt: null, playerHardLimitAt: null, playerTimings: [:], degradedPlayers: [],
    skippedPlayers: [], catalogRequestSent: false, catalogStartedAt: null,
    zgt: [candidateDni: null, revision: null, candidates: [], tried: [], failures: 0, payloadCount: 0,
      lastPayloadAt: null, quiet: false, ack: null, skippedElection: false, available: false],
    counters: [recalculateVolumeRuns: 0, notifyCounts: [:], timedByMethod: [:]]]
}

/** Open or promote a startup session outside a child entry point. */
void beginPlayerStartupSession(String reason, Boolean boot = false) {
  String token = null
  Boolean created = false
  Boolean promoteToSettle = false
  String keptStage = null
  Long uptimeSeconds = getHubUptimeSeconds()
  Long bootStartedAt = uptimeSeconds > 0L ? now() - (uptimeSeconds * 1000L) : now() + 1L
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    Boolean running = current != null && current.status == 'running'
    Boolean fromThisBoot = current != null && current.startedAt instanceof Number &&
        ((Number)current.startedAt).longValue() >= bootStartedAt
    if(running && boot != true) { return }
    if(boot == true && fromThisBoot) {
      // Players checked in before systemStart arrived, so this boot already has a session. Keep its progress.
      keptStage = current.stage?.toString()
      if(running && keptStage in ['settle', 'collect']) {
        current.kind = 'boot'
        current.forceElectionReset = true
        token = current.token?.toString()
        promoteToSettle = keptStage == 'collect'
      }
    } else {
      Map session = newPlayerStartupSession(reason, boot, running ? current : null)
      appMemory().put(PLAYER_STARTUP_SESSION_MEMORY_KEY, session)
      token = session.token?.toString()
      created = true
    }
  }
  if(keptStage != null && token == null) {
    logDebug("Keeping this boot's player startup session (stage ${keptStage}); ${reason} does not restart it")
    return
  }
  if(!token) { return }
  if(promoteToSettle) {
    startupTransitionStage(token, 'settle')
    startupScheduleLagProbe(token)
    return
  }
  if(!created) { return }
  unschedule('recalculateVolumeStateCallback')
  withMemoryMap(PENDING_VOLUME_RECALC_MEMORY_KEY) { Map<String, Map> pending ->
    Map request = pending['request']
    if(request != null) { request.queuedAt = now() - VOLUME_RECALC_JOB_STALE_MS }
  }
  runInMillis(1, 'startupSequencerCallback', [data: [token: token, action: 'start'], overwrite: false])
}

/** App-internal route for a new player or a changed endpoint. */
Boolean enqueuePlayerStartupRequest(String dni, String reason) {
  if(!dni || isPlayerDisabled(getChildDevice(dni))) { return false }
  if(reason != 'zgtArrival') { clearStartupRetry(dni) }
  Boolean queued = false
  String token = null
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.stage in ['opening', 'open']) {
      Map<String, Map> carried = session?.status == 'running' ? startupQueuedCarryOver(session) : [:]
      session = newPlayerStartupSession(reason, false)
      ((Map<String, Map>)session.registered).putAll(carried)
      appMemory().put(PLAYER_STARTUP_SESSION_MEMORY_KEY, session)
    }
    Map<String, Map> registered = (Map<String, Map>)session.registered
    // A skipped player that is reachable again is queued again: in this session if its queue can still take it,
    // otherwise Open hands it to a follow-up session.
    if(!registered.containsKey(dni) || registered[dni]?.status == 'skipped') {
      registered[dni] = [reason: reason, status: 'queued', requestedAt: now(), registeredAt: now(), acks: [:]]
      startupAdmitLatePlayer(session, dni)
      queued = true
    }
    if(session.stage in ['settle', 'collect']) {
      session.collectStartedAt = session.collectStartedAt ?: now()
      session.collectCapAt = session.collectCapAt ?: ((session.collectStartedAt as Long) + STARTUP_COLLECT_CAP_MS)
      session.collectQuietAt = now()
    }
    token = session.token?.toString()
  }
  if(token) { runInMillis(1, 'startupSequencerCallback', [data: [token: token, action: 'request'], overwrite: false]) }
  return queued
}

/** A disabled device runs no driver code, so it can neither be set up nor hold the ZGT subscription. */
Boolean isPlayerDisabled(ChildDeviceWrapper player) {
  return player?.isDisabled() == true
}

void schedulePlayerDisabledCheck() {
  runEvery5Minutes('checkPlayerDisabledChanges')
}

/**
 * Hubitat raises no event when a device is disabled or enabled, so look. A disabled ZGT owner is evicted, which elects
 * another; a player enabled again is reconnected and queued, since its driver may still count itself set up.
 */
void checkPlayerDisabledChanges() {
  releaseStalledStartup()
  List<String> before = state[DISABLED_PLAYERS_STATE_KEY] instanceof List ? (List<String>)state[DISABLED_PLAYERS_STATE_KEY] : []
  List<String> disabled = []
  getCurrentPlayerDevices().each { ChildDeviceWrapper player ->
    String dni = player.getDeviceNetworkId()?.toString()
    if(isPlayerDisabled(player)) {
      disabled.add(dni)
      evictZgtSubscriber(dni, 'player is disabled')
    } else if(before.contains(dni)) {
      logInfo("${dni} was enabled again; reconnecting it")
      try {
        player.provisioningDataChanged(true)
        enqueuePlayerStartupRequest(dni, 'enabled')
      } catch(Exception e) {
        logWarn("Could not reconnect ${dni}; the next disabled check tries again: ${e.message}")
        disabled.add(dni)
      }
    }
  }
  disabled.sort()
  if(disabled != before) { state[DISABLED_PLAYERS_STATE_KEY] = disabled }
  checkZgtOwnerHealth()
}

/** Forget a player's failed startup attempts, so the next topology report can queue it at once. */
void clearStartupRetry(String dni) {
  withMemoryMap(PLAYER_STARTUP_RETRY_MEMORY_KEY) { Map<String, Map> retries -> retries.remove(dni) }
}

/**
 * Carry a player that registers after Collect closed into the running sequence. Before the queue is built it
 * joins the participants; afterwards it is appended to the queue. A player that still misses the queue (for
 * example one that arrives during Catalogs) stays queued and Open hands it to a follow-up session.
 * Caller holds appLock('startup'); app data only.
 */
void startupAdmitLatePlayer(Map session, String dni) {
  if(session == null || !dni || session.stage in ['settle', 'collect']) { return }
  List<String> participants = session.participants instanceof List ? (List<String>)session.participants : []
  if(!participants.contains(dni)) { participants.add(dni) }
  session.participants = participants
  if(session.playerQueueBuilt == true && !(session.stage in ['catalogs', 'opening', 'open'])) {
    List<String> queue = session.playerQueue instanceof List ? (List<String>)session.playerQueue : []
    if(!queue.contains(dni)) { queue.add(dni) }
    session.playerQueue = queue
  }
}

/** First child entry point: record the check-in, then let a callback advance the sequencer. */
void playerInitRequested(String dni, String reason) {
  timedExecution('playerInitRequested') { playerInitRequestedBody(dni, reason) }
}

void playerInitRequestedBody(String dni, String reason) {
  if(!dni) { return }
  clearStartupRetry(dni)
  String token = null
  Boolean dropManual = false
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.stage in ['opening', 'open']) {
      Map<String, Map> carried = session?.status == 'running' ? startupQueuedCarryOver(session) : [:]
      session = newPlayerStartupSession(reason, false)
      ((Map<String, Map>)session.registered).putAll(carried)
      appMemory().put(PLAYER_STARTUP_SESSION_MEMORY_KEY, session)
    }
    Map<String, Map> registered = (Map<String, Map>)session.registered
    Map existing = registered[dni]
    if(reason == 'manual' && existing != null) {
      dropManual = true
      token = session.token?.toString()
    } else {
      if(existing == null) {
        registered[dni] = [reason: reason ?: 'unknown', status: 'queued', requestedAt: now(),
          registeredAt: now(), acks: [:]]
        startupAdmitLatePlayer(session, dni)
      } else {
        existing.lastRequestedAt = now()
        if(reason) { existing.lastReason = reason }
      }
      if(session.stage in ['settle', 'collect']) {
        session.collectStartedAt = session.collectStartedAt ?: now()
        session.collectCapAt = session.collectCapAt ?: ((session.collectStartedAt as Long) + STARTUP_COLLECT_CAP_MS)
        session.collectQuietAt = now()
      }
      token = session.token?.toString()
    }
  }
  if(dropManual) {
    logDebug("Dropping manual Initialize for ${dni}; the active startup session already covers this player")
    return
  }
  if(token) {
    runInMillis(1, 'startupSequencerCallback', [data: [token: token, action: 'request'], overwrite: false])
  }
}

/** Second child entry point: record the ack and let a new execution decide what runs next. */
void playerStartupPhaseComplete(String dni, String phase, String token, Boolean degraded) {
  timedExecution('playerStartupPhaseComplete') { playerStartupPhaseCompleteBody(dni, phase, token, degraded) }
}

void playerStartupPhaseCompleteBody(String dni, String phase, String token, Boolean degraded) {
  if(!dni || !phase || !token) { return }
  Boolean accepted = false
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.token?.toString() != token) { return }
    Map<String, Map> registered = (Map<String, Map>)session.registered
    Map player = registered[dni]
    if(player == null) {
      player = [reason: phase == 'zgt' ? 'zgtOwner' : 'startup', status: 'queued', requestedAt: now(),
        registeredAt: now(), acks: [:]]
      registered[dni] = player
    }
    Map<String, Map> acks = player.acks instanceof Map ? (Map<String, Map>)player.acks : [:]
    acks[phase] = [at: now(), degraded: degraded == true]
    player.acks = acks
    player.lastPhase = phase
    player.lastPhaseDegraded = degraded == true
    accepted = true
  }
  if(accepted) {
    runInMillis(1, 'startupSequencerCallback', [data: [token: token, action: 'ack'], overwrite: false])
  }
}

/** Read-only startup status for the driver's 120-second fallback. */
String playerStartupStatus(String dni) {
  return (String)timedExecution('playerStartupStatus') { playerStartupStatusBody(dni) }
}

String playerStartupStatusBody(String dni) {
  if(!dni) { return 'unknown' }
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null) { return 'unknown' }
    Map player = session.registered instanceof Map ? (Map)((Map)session.registered)[dni] : null
    if(session.status != 'running' || session.stage in ['opening', 'open']) {
      return player != null && player.status in ['done', 'degraded', 'skipped'] ? 'done' : 'unknown'
    }
    if(player == null) { return 'unknown' }
    if(player.status in ['done', 'degraded', 'skipped']) { return 'done' }
    if(session.currentDni?.toString() == dni || player.status == 'active') { return 'active' }
    return 'queued'
  }
}

/** Record one measured UPnP notification while a startup session is active. */
void playerNotifyObserved(String dni, String service, Object epoch, Object sequence) {
  timedExecution('playerNotifyObserved') { playerNotifyObservedBody(dni, service, epoch, sequence) }
}

void playerNotifyObservedBody(String dni, String service, Object epoch, Object sequence) {
  if(!dni || !service) { return }
  recordStartupNotify(service)
}

Map copyPlayerStartupSession(Map current) {
  if(current == null) { return null }
  Map copy = new LinkedHashMap(current)
  ['stageTimings', 'playerTimings', 'zgt'].each { String key ->
    if(current[key] instanceof Map) { copy[key] = new LinkedHashMap((Map)current[key]) }
  }
  if(current.registered instanceof Map) {
    Map<String, Map> registered = [:]
    ((Map<String, Map>)current.registered).each { String dni, Map player ->
      Map playerCopy = new LinkedHashMap(player)
      if(player.acks instanceof Map) { playerCopy.acks = new LinkedHashMap((Map)player.acks) }
      registered[dni] = playerCopy
    }
    copy.registered = registered
  }
  if(current.counters instanceof Map) {
    Map counters = new LinkedHashMap((Map)current.counters)
    if(counters.notifyCounts instanceof Map) { counters.notifyCounts = new LinkedHashMap((Map)counters.notifyCounts) }
    if(counters.timedByMethod instanceof Map) {
      Map<String, Map> byMethod = [:]
      ((Map<String, Map>)counters.timedByMethod).each { String key, Map value -> byMethod[key] = new LinkedHashMap(value) }
      counters.timedByMethod = byMethod
    }
    copy.counters = counters
  }
  ['expectedDnis', 'participants', 'playerQueue', 'degradedPlayers', 'skippedPlayers', 'lagSamples', 'callSamples'].each { String key ->
    if(current[key] instanceof Collection) { copy[key] = new ArrayList((Collection)current[key]) }
  }
  return copy
}

Map playerStartupSessionSnapshot() {
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    return copyPlayerStartupSession(current)
  }
}

Boolean isPlayerStartupMode() {
  Map observed = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
      ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
  if(observed == null || observed.status != 'running' || observed.stage == 'open') { return false }
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    return session != null && session.status == 'running' && session.stage != 'open'
  }
}

void recordStartupNotify(String service) {
  if(!service) { return }
  Map observed = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
      ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
  if(observed == null || observed.status != 'running' || observed.stage == 'open') { return }
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.stage == 'open') { return }
    Map counters = (Map)session.counters
    Map<String, Integer> counts = counters.notifyCounts instanceof Map ? (Map<String, Integer>)counters.notifyCounts : [:]
    counts[service] = ((counts[service] ?: 0) as Integer) + 1
    counters.notifyCounts = counts
  }
}

/** Count each timed method during a session. Timed methods can nest, so these figures must not be summed. Sub-millisecond runs are skipped to avoid taking the lock for them. */
void recordStartupExecution(String name, Long elapsedMs) {
  if(!name || elapsedMs == null || elapsedMs <= 0L) { return }
  Map observed = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
      ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
  if(observed == null || observed.status != 'running') { return }
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running') { return }
    Map counters = (Map)session.counters
    Map<String, Map> byMethod = counters.timedByMethod instanceof Map ? (Map<String, Map>)counters.timedByMethod : [:]
    Map entry = byMethod[name] ?: [count: 0, ms: 0L]
    entry.count = ((entry.count ?: 0) as Integer) + 1
    entry.ms = ((entry.ms ?: 0L) as Long) + elapsedMs
    byMethod[name] = entry
    counters.timedByMethod = byMethod
  }
}

void recordStartupRecalculation() {
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running') { return }
    Map counters = (Map)session.counters
    counters.recalculateVolumeRuns = ((counters.recalculateVolumeRuns ?: 0) as Integer) + 1
  }
}

Long getHubUptimeSeconds() {
  try {
    Object uptime = location?.hub?.getUptime()
    return uptime instanceof Number ? ((Number)uptime).longValue() : 0L
  } catch(Exception e) {
    logWarn("Could not read hub uptime for deferred player startup: ${e.message}")
    return 0L
  }
}

/**
 * Claim a one-time step of the running session. Several queued callbacks can reach the same step at once; only
 * the first caller that finds the flag unset gets true.
 */
Boolean startupClaimOnce(String token, String flag) {
  if(!token || !flag) { return false }
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.token?.toString() != token) { return false }
    if(session[flag] == true) { return false }
    session[flag] = true
    return true
  }
}

Boolean startupTransitionStage(String token, String nextStage) {
  Long enteredAt = null
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.token?.toString() != token || session.stage == nextStage) { return false }
    Long nowMs = now()
    enteredAt = nowMs
    String previous = session.stage?.toString()
    Map<String, Long> timings = session.stageTimings instanceof Map ? (Map<String, Long>)session.stageTimings : [:]
    if(previous && session.stageStartedAt != null) {
      timings[previous] = ((timings[previous] ?: 0L) as Long) + Math.max(0L, nowMs - (session.stageStartedAt as Long))
    }
    session.stageTimings = timings
    session.stage = nextStage
    session.stageStartedAt = nowMs
    session.lowLagCount = 0
    session.lowLagReady = false
    session.lagWaitStartedAt = nowMs
    if(nextStage == 'collect') {
      session.collectStartedAt = session.collectStartedAt ?: nowMs
      session.collectCapAt = session.collectCapAt ?: ((session.collectStartedAt as Long) + STARTUP_COLLECT_CAP_MS)
      session.collectQuietAt = session.collectQuietAt ?: nowMs
      session.collectQuietJobAt = null
      session.collectCapJobAt = null
    }
  }
  Long watchdogMs = STARTUP_STAGE_WATCHDOG_MS[nextStage]
  if(watchdogMs != null) {
    runInMillis(watchdogMs, 'startupStageWatchdog',
        [data: [token: token, stage: nextStage, enteredAt: enteredAt], overwrite: false])
  }
  return true
}

/**
 * Backstop for a stage that advances only through one callback or one driver call. Election runs once from the
 * collectComplete callback, and the ZGT timeout is armed only after the candidate's subscribe call returns, so a
 * lost callback or a call that never returns would otherwise leave the session in that stage for good, with every
 * player waiting. A session still in the stage it entered when this was scheduled continues without ZGT.
 */
void startupStageWatchdog(Map data = [:]) {
  String token = data?.token?.toString()
  String stage = data?.stage?.toString()
  Map session = playerStartupSessionSnapshot()
  if(!token || !stage || session == null || session.status != 'running' || session.token?.toString() != token ||
      session.stage != stage || session.stageStartedAt?.toString() != data?.enteredAt?.toString()) { return }
  Map zgt = session.zgt instanceof Map ? (Map)session.zgt : [:]
  logWarn("Deferred startup made no progress in stage ${stage} for ${STARTUP_STAGE_WATCHDOG_MS[stage]} ms; continuing")
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() == token) { current.backstops = ((current.backstops ?: 0) as Integer) + 1 }
  }
  startupContinueWithoutZgt(token, zgt.candidateDni?.toString(), "stage ${stage} did not finish".toString())
}

/**
 * End a startup session that stopped advancing. Most stages move on through one scheduled callback, and while a
 * session runs the app holds back every group device's membership, switch and volume. A lost callback would hold them
 * until the next hub start, because later check-ins join the running session. The callers are the five-minute check
 * and each topology publication, so this does not depend on any of the session's own jobs. Call with no lock held:
 * it writes to children. Players the session never set up are queued again by the topology publication or by their
 * own fallback timer.
 */
Boolean releaseStalledStartup() {
  String stage = null
  Long idleMs = 0L
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || !(session.stageStartedAt instanceof Number)) { return false }
    // A hub load recovery can wait minutes in one stage for a busy player; each recheck moves lagWaitStartedAt.
    Long progressAt = ((Number)session.stageStartedAt).longValue()
    if(session.lagWaitStartedAt instanceof Number) {
      progressAt = Math.max(progressAt, ((Number)session.lagWaitStartedAt).longValue())
    }
    idleMs = now() - progressAt
    if(idleMs < STARTUP_STALL_LIMIT_MS) { return false }
    stage = session.stage?.toString()
    session.status = 'done'
    session.completedAt = now()
  }
  logWarn("Player startup made no progress in stage ${stage} for ${idleMs.intdiv(1000L)} seconds; " +
      'ending it so group devices update again')
  queueVolumeRecalculation([], [], true)
  startupHandOffQueuedVolumeWork()
  scheduleGroupStateDrain()
  // The stored topology is usually current and only the group devices are behind, so publish it now. Without one,
  // publishing would report every speaker as ungrouped.
  Object stored = atomicState[ZGT_PAYLOAD_STATE_KEY]
  if(stored instanceof Map && ((Map)stored).followersByCoordinator instanceof Map) {
    runInMillis(1, 'publishZgtPlayerAttributes', [overwrite: true])
  }
  // Startup may have stalled before anyone subscribed to topology, so also ask a speaker. The answer is stored and
  // published only when it differs from the stored topology.
  sendAlternateZgtHealthProbe(null, null, now())
  requestZgtElectionIfMissing()
  refreshPlayerAnnouncementPolicySnapshots(true)
  return true
}

void startupScheduleLagProbe(String token) {
  runInMillis(0, 'startupLagProbe', [data: [token: token, scheduledAt: now()], overwrite: true])
}

void startupSequencerCallback(Map data = [:]) {
  timedExecution('startupSequencerCallback') { startupSequencerCallbackBody(data) }
}

void startupSequencerCallbackBody(Map data) {
  String token = data?.token?.toString()
  if(!token) { return }
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.status != 'running' || session.token?.toString() != token) { return }

  if(session.electionResetDone != true && (session.forceElectionReset == true || getHubUptimeSeconds() < STARTUP_BOOT_UPTIME_SECONDS)) {
    if(startupClaimOnce(token, 'electionResetDone')) { resetZgtElectionAfterStart() }
    session = playerStartupSessionSnapshot()
    if(session == null || session.token?.toString() != token) { return }
  }

  if(session.stage == 'collect' && session.kind != 'boot' && getHubUptimeSeconds() < STARTUP_BOOT_UPTIME_SECONDS) {
    synchronized(appLock('startup')) {
      Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
          ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
      if(current?.token?.toString() == token) {
        current.kind = 'boot'
        current.forceElectionReset = true
      }
    }
    startupTransitionStage(token, 'settle')
    startupScheduleLagProbe(token)
    return
  }

  String stage = session.stage?.toString()
  String action = data?.action?.toString()
  List<String> allowedActions = STARTUP_STAGE_ACTIONS[stage] ?: []
  if(!allowedActions.contains(action)) {
    logTrace("Ignoring startup callback action ${action ?: 'none'} in stage ${stage ?: 'none'}")
    return
  }

  switch(session.stage?.toString()) {
    case 'settle':
      if(session.lowLagReady == true && (getHubUptimeSeconds() >= STARTUP_SETTLE_MIN_UPTIME_SECONDS || session.lagBackstops > 0)) {
        startupTransitionStage(token, 'collect')
        runInMillis(1, 'startupSequencerCallback', [data: [token: token, action: 'collect'], overwrite: false])
      } else {
        startupScheduleLagProbe(token)
      }
      return
    case 'collect':
      startupCollectPlayers(token, data?.action?.toString())
      return
    case 'elect':
      startupRunElection(token)
      return
    case 'zgt':
      startupHandleZgt(token)
      return
    case 'playerLag':
      if(startupRecoveryHoldsPlayer(token, session)) { return }
      if(session.lowLagReady == true) { startupStartCurrentPlayer(token) }
      else { startupScheduleLagProbe(token) }
      return
    case 'player':
      startupHandlePlayerAck(token)
      return
    case 'catalogs':
      startupHandleCatalogStage(token)
      return
    case 'opening':
      startupOpenSession(token)
      return
    default:
      return
  }
}

/**
 * A hub load recovery spaces its players out and sets up a player only while it is idle. Either wait ends in a fresh
 * lag probe, so the hub is judged after the wait, not before it. Other sessions are never held here.
 */
Boolean startupRecoveryHoldsPlayer(String token, Map session) {
  if(session?.reason?.toString() != HUB_LOAD_RECOVERY_REASON) { return false }
  Long gapWaitMs = startupPlayerGapWaitMs(session)
  if(gapWaitMs > 0L) {
    startupProbeLagAfter(token, gapWaitMs)
    return true
  }
  List<String> queue = session.playerQueue instanceof List ? (List<String>)session.playerQueue : []
  Integer index = (session.playerIndex ?: 0) as Integer
  String dni = index < queue.size() ? queue[index] : null
  ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
  // startupStartCurrentPlayer skips a missing or disabled player itself. The player's own work is checked by the
  // player when the app starts it (startupFullInit with onlyIfIdle), so nothing here calls into the player.
  if(player == null || isPlayerDisabled(player) || appWorkIdleForRecovery(dni, player)) { return false }
  startupWaitForBusyRecoveryPlayer(token, dni, player.displayName?.toString() ?: dni)
  return true
}

/**
 * The current recovery player is busy. Check again after HUB_LOAD_RECOVERY_IDLE_RECHECK_MS with a fresh lag probe,
 * or leave the player as it is once it has been busy for HUB_LOAD_RECOVERY_IDLE_WAIT_MAX_MS. Stage is playerLag.
 */
void startupWaitForBusyRecoveryPlayer(String token, String dni, String name) {
  Long busySince = null
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() != token || current.stage != 'playerLag') { return }
    Map<String, Long> busy = current.recoveryBusySince instanceof Map ? (Map<String, Long>)current.recoveryBusySince : [:]
    if(busy[dni] == null) { busy[dni] = now() }
    busySince = busy[dni] as Long
    current.recoveryBusySince = busy
  }
  if(now() - busySince >= HUB_LOAD_RECOVERY_IDLE_WAIT_MAX_MS) {
    logInfo("${name} stayed busy for ${HUB_LOAD_RECOVERY_IDLE_WAIT_MAX_MS.intdiv(60000L)} minutes; " +
        'leaving it as it is instead of setting it up again')
    startupFinishCurrentPlayer(token, dni, false, 'busy during hub load recovery')
    return
  }
  logDebug("Waiting for ${name} to finish its announcement or command before setting it up again")
  startupProbeLagAfter(token, HUB_LOAD_RECOVERY_IDLE_RECHECK_MS)
}

/** The player acknowledged 'busy' instead of setting up: put it back at the head of the queue and wait. */
void startupRecoveryPlayerBusy(String token, String dni) {
  Boolean reverted = false
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() != token || current.stage != 'player' || current.currentDni?.toString() != dni) { return }
    Map registeredPlayer = ((Map<String, Map>)current.registered)[dni]
    if(registeredPlayer != null) {
      if(registeredPlayer.acks instanceof Map) { ((Map)registeredPlayer.acks).remove('busy') }
      registeredPlayer.status = 'queued'
    }
    current.currentDni = null
    current.playerWaitStartedAt = null
    current.playerHardLimitAt = null
    reverted = true
  }
  if(!reverted) { return }
  unschedule('startupPlayerAckTimeout')
  startupTransitionStage(token, 'playerLag')
  startupWaitForBusyRecoveryPlayer(token, dni, getChildDevice(dni)?.displayName?.toString() ?: dni)
}

/** Whether no announcement or deferred command the app holds involves this player. */
Boolean appWorkIdleForRecovery(String dni, ChildDeviceWrapper player) {
  String playerId = player.getDataValue('id')?.toString()
  Map<String, Map> queues = new LinkedHashMap<String, Map>(appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY))
  Boolean announcing = queues.any { String queueDni, Map queue ->
    if(queueDni == dni) { return true }
    if(!playerId || !(queue instanceof Map)) { return false }
    List<Map> items = [queue.active, queue.priorityActive].findAll { Object item -> item instanceof Map } as List<Map>
    if(queue.pending instanceof List) { items.addAll(((List)queue.pending).findAll { Object item -> item instanceof Map } as List<Map>) }
    return items.any { Map item -> normalizeGroupPlayerIds(item.playerIds).contains(playerId) }
  }
  if(announcing) { return false }
  List<Map> deferred = atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] instanceof List
      ? (List<Map>)atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] : []
  return !deferred.any { Map request -> request?.playerDni?.toString() == dni }
}

/** Wait delayMs, then judge the hub with a new lag probe whose readiness is reset first. */
void startupProbeLagAfter(String token, Long delayMs) {
  Long dueAt = now() + delayMs
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() != token || current.stage != 'playerLag') { return }
    current.lowLagReady = false
    current.lowLagCount = 0
    current.lagWaitStartedAt = dueAt
  }
  runInMillis(delayMs, 'startupLagProbe', [data: [token: token, scheduledAt: dueAt], overwrite: true])
}

/** Milliseconds a recovery session still waits after its previous player finished. */
Long startupPlayerGapWaitMs(Map session) {
  if(session?.reason?.toString() != HUB_LOAD_RECOVERY_REASON || !(session.lastPlayerFinishedAt instanceof Number)) { return 0L }
  return Math.max(0L, ((Number)session.lastPlayerFinishedAt).longValue() + HUB_LOAD_RECOVERY_PLAYER_GAP_MS - now())
}

void startupCollectPlayers(String token, String action) {
  List<String> expected = getCurrentPlayerDevices().collect { ChildDeviceWrapper player ->
    player.getDeviceNetworkId()?.toString()
  }.findAll { String dni -> dni }.unique()
  Boolean advance = false
  Boolean capFired = false
  Long quietDelay = null
  Long capDelay = null
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.token?.toString() != token || session.stage != 'collect') { return }
    session.expectedDnis = expected
    Map<String, Map> registered = (Map<String, Map>)session.registered
    if(expected.isEmpty() || expected.every { String dni -> registered.containsKey(dni) }) {
      session.participants = expected.findAll { String dni -> registered.containsKey(dni) }
      advance = true
    } else if(action == 'collectQuiet' && session.collectQuietAt != null) {
      Long quietMs = session.kind == 'boot' ? STARTUP_COLLECT_QUIET_MS : STARTUP_SHORT_COLLECT_QUIET_MS
      advance = now() >= ((session.collectQuietAt as Long) + quietMs)
    }
    if(!advance && action == 'collectCap' && session.collectCapAt != null && now() >= (session.collectCapAt as Long)) {
      capFired = true
      advance = true
    }
    if(!advance) {
      Long quietMs = session.kind == 'boot' ? STARTUP_COLLECT_QUIET_MS : STARTUP_SHORT_COLLECT_QUIET_MS
      if(session.collectQuietAt != null) {
        quietDelay = Math.max(1L, ((session.collectQuietAt as Long) + quietMs) - now())
      }
      if(session.collectCapAt != null && session.collectCapJobAt == null) {
        session.collectCapJobAt = session.collectCapAt
        capDelay = Math.max(1L, (session.collectCapAt as Long) - now())
      }
    }
    if(capFired) { session.backstops = ((session.backstops ?: 0) as Integer) + 1 }
    if(advance) {
      session.participants = expected.findAll { String dni -> registered.containsKey(dni) }
    }
  }
  if(advance) {
    startupTransitionStage(token, 'elect')
    runInMillis(1, 'startupSequencerCallback', [data: [token: token, action: 'collectComplete'], overwrite: false])
    return
  }
  if(quietDelay != null) {
    runInMillis(quietDelay, 'startupSequencerCallback', [data: [token: token, action: 'collectQuiet'], overwrite: false])
  }
  if(capDelay != null) {
    runInMillis(capDelay, 'startupSequencerCallback', [data: [token: token, action: 'collectCap'], overwrite: false])
  }
}

void startupLagProbe(Map data = [:]) {
  timedExecution('startupLagProbe') { startupLagProbeBody(data) }
}

void startupLagProbeBody(Map data) {
  String token = data?.token?.toString()
  if(!token || data?.scheduledAt == null) { return }
  Long lagMs = Math.max(0L, now() - (data.scheduledAt as Long))
  Long callMs = startupTimePlayerCall(token)
  Long uptimeSeconds = getHubUptimeSeconds()
  Boolean continueProbe = false
  Boolean ready = false
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.token?.toString() != token ||
        !(session.stage in ['settle', 'playerLag'])) { return }
    List<Long> samples = session.lagSamples instanceof List ? (List<Long>)session.lagSamples : []
    samples.add(lagMs)
    if(samples.size() > 256) { samples.remove(0) }
    session.lagSamples = samples
    Boolean callReady = true
    if(callMs != null) {
      List<Long> calls = session.callSamples instanceof List ? (List<Long>)session.callSamples : []
      calls.add(callMs)
      if(calls.size() > 256) { calls.remove(0) }
      session.callSamples = calls
      callReady = callMs < STARTUP_PLAYER_CALL_READY_MS
    }
    session.lowLagCount = lagMs < STARTUP_LOW_LAG_THRESHOLD_MS && callReady
        ? ((session.lowLagCount ?: 0) as Integer) + 1 : 0
    Long waitStartedAt = (session.lagWaitStartedAt ?: now()) as Long
    Boolean backstop = now() - waitStartedAt >= STARTUP_LAG_BACKSTOP_MS
    if(session.lowLagCount >= 2 && (session.stage != 'settle' || uptimeSeconds >= STARTUP_SETTLE_MIN_UPTIME_SECONDS)) {
      ready = true
    } else if(backstop) {
      session.lagBackstops = ((session.lagBackstops ?: 0) as Integer) + 1
      session.backstops = ((session.backstops ?: 0) as Integer) + 1
      ready = true
    } else {
      continueProbe = true
    }
    session.lowLagReady = ready
  }
  if(continueProbe) {
    // Stamp the due time, not the queue time, so the intended interval is not counted as lag.
    runInMillis(STARTUP_LAG_SAMPLE_INTERVAL_MS, 'startupLagProbe',
        [data: [token: token, scheduledAt: now() + STARTUP_LAG_SAMPLE_INTERVAL_MS], overwrite: true])
  } else {
    runInMillis(1, 'startupSequencerCallback', [data: [token: token, action: 'lagReady'], overwrite: false])
  }
}

/**
 * Time a no-op call into the player startup will call next: in Settle each sample rotates through the players, and
 * in the per-player wait it is the next queued player. Runs outside every app lock. Returns null when no player is
 * available or the session is not waiting.
 */
Long startupTimePlayerCall(String token) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.status != 'running' || session.token?.toString() != token) { return null }
  ChildDeviceWrapper target = null
  if(session.stage == 'settle') {
    List<ChildDeviceWrapper> players = getCurrentPlayerDevices()
    Integer sampleCount = session.callSamples instanceof List ? ((List)session.callSamples).size() : 0
    target = players.isEmpty() ? null : players[sampleCount % players.size()]
  } else if(session.stage == 'playerLag') {
    List<String> queue = session.playerQueue instanceof List ? (List<String>)session.playerQueue : []
    Integer index = (session.playerIndex ?: 0) as Integer
    target = index < queue.size() ? getChildDevice(queue[index]) : null
  }
  if(target == null) { return null }
  Long startedAt = now()
  try {
    target.startupResponsive()
  } catch(Exception e) {
    logDebug("Responsiveness probe into ${target.getDeviceNetworkId()} failed: ${e.message}")
  }
  Long elapsed = Math.max(0L, now() - startedAt)
  logExecutionTimer('child.startupResponsive', elapsed)
  return elapsed
}

/** Select a checked-in, mains-powered owner, or retain the live owner for a short session. */
void startupRunElection(String token) {
  if(!startupClaimOnce(token, 'electionClaimed')) { return }
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.token?.toString() != token) { return }

  Map existingElection = null
  Boolean ownerAlive = false
  if(session.kind != 'boot') {
    Long waitStart = now()
    synchronized(appLock('zgt')) {
      noteLockWait('zgt', waitStart)
      existingElection = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now())
      ownerAlive = existingElection != null && zgtSubscriberAlive(existingElection, now())
    }
  }
  if(ownerAlive && !zgtElectionMadeThisSession()) {
    // App memory starts empty after a reboot or app code save, so this election predates the reload and its owner
    // holds nothing this load. Asking that driver would block this callback while the player is busy starting
    // (tens of seconds seen on a C-7), so elect again without the call.
    logDebug("Persisted ZGT owner ${existingElection.dni} was elected before this app load; electing again")
    ownerAlive = false
  }
  if(ownerAlive) {
    String ownerDni = existingElection.dni?.toString()
    // The persisted election outlives a driver reload, which drops the owner flag and held SIDs. Reuse it only
    // when the driver still holds the role and a live lease; otherwise elect again.
    Boolean ownsZgt = startupDriverOwnsZgt(ownerDni)
    if(!startupStillInStage(token, 'elect')) { return }
    if(ownsZgt) {
      startupReuseLiveZgtOwner(token, ownerDni, zgtElectionRevision(existingElection), existingElection)
      return
    }
    logDebug("Persisted ZGT owner ${ownerDni} no longer holds a live subscription; electing again")
  }

  List<String> participantDnis = session.participants instanceof List ? (List<String>)session.participants : []
  Map<String, ChildDeviceWrapper> playersByDni = [:]
  getCurrentPlayerDevices().each { ChildDeviceWrapper player ->
    String dni = player?.getDeviceNetworkId()?.toString()
    if(dni) { playersByDni[dni] = player }
  }
  startupFillMissingBatteryData(participantDnis, playersByDni)
  // The battery probes are synchronous; the stage watchdog may have moved the session on meanwhile.
  if(!startupStillInStage(token, 'elect')) { return }
  Map registered = session.registered instanceof Map ? (Map)session.registered : [:]
  Closure<List<String>> candidatesWithBattery = { String hasBatteryValue ->
    participantDnis.findAll { String dni ->
      ChildDeviceWrapper player = playersByDni[dni]
      Map registeredPlayer = registered[dni] instanceof Map ? (Map)registered[dni] : [:]
      player != null && !isPlayerDisabled(player) &&
          player.getDataValue(HAS_BATTERY_DEVICE_DATA_KEY)?.toString()?.equalsIgnoreCase(hasBatteryValue) &&
          registeredPlayer.status != 'skipped'
    }
  }
  // Reserve a battery attempt if the bounded mains tier fails to deliver topology.
  List<String> candidates = candidatesWithBattery('false').take(STARTUP_ZGT_MAX_ATTEMPTS)
  candidates.addAll(candidatesWithBattery('true').take(candidates ? 1 : STARTUP_ZGT_MAX_ATTEMPTS))
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() == token) { ((Map)current.zgt).candidates = candidates }
  }
  if(candidates.isEmpty()) {
    logDebug('Deferred startup found no checked-in player eligible for ZGT ownership; continuing without ZGT')
    startupContinueWithoutZgt(token, null, 'no eligible checked-in player')
    return
  }
  startupTryNextZgtCandidate(token, null)
}

/**
 * True while the session is still running in this stage. A step that made a slow call re-checks before acting, so
 * it cannot run alongside the path startupStageWatchdog took after giving up on the stage.
 */
Boolean startupStillInStage(String token, String stage) {
  Map session = playerStartupSessionSnapshot()
  Boolean current = session != null && session.status == 'running' && session.token?.toString() == token &&
      session.stage == stage
  if(!current) { logDebug("Startup stage ${stage} already moved on; dropping its late result") }
  return current
}

/** Ask the persisted owner, from a callback with no lock held, whether it still holds the ZGT role. */
Boolean startupDriverOwnsZgt(String ownerDni) {
  ChildDeviceWrapper owner = ownerDni ? getChildDevice(ownerDni) : null
  if(owner == null) { return false }
  try { return timedExecution('child.startupOwnsZgt') { owner.startupOwnsZgt() } == true }
  catch(Exception e) {
    logWarn("Could not confirm ZGT ownership on ${ownerDni}: ${e.message}")
    return false
  }
}

/** Players provisioned while their speaker was unreachable have no hasBattery value; read it before electing. */
void startupFillMissingBatteryData(List<String> participantDnis, Map<String, ChildDeviceWrapper> playersByDni) {
  participantDnis.each { String dni ->
    ChildDeviceWrapper player = playersByDni[dni]
    if(player == null || player.getDataValue(HAS_BATTERY_DEVICE_DATA_KEY)) { return }
    Boolean hasBattery = probePlayerHasBattery(player.getDataValue('deviceIp'), player.getDataValue('upnpPort'))
    if(hasBattery != null) { player.updateDataValue(HAS_BATTERY_DEVICE_DATA_KEY, hasBattery.toString()) }
  }
}

/** Reuse a live owner and cached topology for a short session without restarting the ZGT subscription stage. */
void startupReuseLiveZgtOwner(String token, String ownerDni, Long revision, Map election) {
  if(!token || !ownerDni) { startupContinueWithoutZgt(token, ownerDni, 'live ZGT owner was unavailable'); return }
  Map topology = atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : [:]
  Integer payloadCount = topology.isEmpty() ? 0 : 1
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.token?.toString() != token) { return }
    Map zgt = (Map)session.zgt
    zgt.candidateDni = ownerDni
    zgt.revision = revision
    zgt.candidates = [ownerDni]
    zgt.tried = [ownerDni]
    zgt.failures = 0
    zgt.payloadCount = payloadCount
    zgt.lastPayloadAt = election?.lastPayloadAt != null ? (election.lastPayloadAt as Long) : null
    zgt.quiet = true
    zgt.ack = [at: now(), degraded: false]
    zgt.skippedElection = true
    zgt.available = true
    session.zgt = zgt
    session.ownerDni = ownerDni
  }
  logDebug("Deferred startup is reusing live ZGT owner ${ownerDni} without another subscription stage")
  startupBeginPlayerSequence(token, true)
}

/** Write one election revision under the ZGT lock, then deliver it after releasing the lock. */
Map startupWriteZgtElection(String dni) {
  if(!dni) { return [:] }
  Map result = [:]
  Long waitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', waitStart)
    Map previous = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now())
    Long previousRevision = previous != null ? zgtElectionRevision(previous) : 0L
    Long revision = Math.max(now(), previousRevision + 1L)
    Map election = [dni: dni, electedAt: revision, deviceIp: zgtPlayerIp(dni), lastPayloadAt: null]
    mutateAppData(READY_FOR_ZGT_STATE_KEY, 'startupWriteZgtElection') { Object current -> return election }
    appMemory().put(ZGT_ELECTION_SESSION_MEMORY_KEY, Boolean.TRUE)
    result = [election: election, previousDni: previous?.dni?.toString(), revision: revision]
  }
  return result
}

/** Start the next candidate's owner subscriptions and arm the 20-second no-payload cap. */
void startupTryNextZgtCandidate(String token, String previousOwnerDni) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.token?.toString() != token) { return }
  Map zgt = session.zgt instanceof Map ? (Map)session.zgt : [:]
  List<String> tried = zgt.tried instanceof List ? (List<String>)zgt.tried : []
  List<String> candidates = zgt.candidates instanceof List ? (List<String>)zgt.candidates : []
  String nextDni = candidates.find { String candidate -> !tried.contains(candidate) }
  if(!nextDni) {
    startupContinueWithoutZgt(token, previousOwnerDni ?: zgt.candidateDni?.toString(), 'no eligible candidate remains')
    return
  }
  Map electionResult = startupWriteZgtElection(nextDni)
  Long revision = (electionResult.revision ?: now()) as Long
  startupSetZgtCandidate(token, nextDni, revision, false)
  String displacedDni = electionResult.previousDni?.toString() ?: previousOwnerDni
  if(displacedDni && displacedDni != nextDni) { startupReleaseZgtOwner(displacedDni, revision) }
  startupCallZgtCandidate(token, nextDni, revision)
}

/** Record the selected owner and invoke its mediated phase outside every app lock. */
void startupSetZgtCandidate(String token, String dni, Long revision, Boolean skippedElection) {
  if(!token || !dni) {
    startupContinueWithoutZgt(token, null, 'no owner was selected')
    return
  }
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session == null || session.status != 'running' || session.token?.toString() != token) { return }
    Map zgt = (Map)session.zgt
    List<String> tried = zgt.tried instanceof List ? (List<String>)zgt.tried : []
    if(!tried.contains(dni)) { tried.add(dni) }
    zgt.tried = tried
    zgt.candidateDni = dni
    zgt.revision = revision
    zgt.payloadCount = 0
    zgt.lastPayloadAt = null
    zgt.quiet = false
    zgt.ack = null
    zgt.skippedElection = skippedElection == true
    zgt.available = false
    session.zgt = zgt
    session.ownerDni = dni
    Map<String, Map> registered = (Map<String, Map>)session.registered
    Map player = registered[dni]
    if(player != null) { player.status = 'queued'; player.acks = (player.acks instanceof Map ? player.acks : [:]) }
  }
  startupTransitionStage(token, 'zgt')
}

void startupCallZgtCandidate(String token, String dni, Long revision) {
  ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
  if(player == null) {
    startupFailZgtCandidate(token, revision, 'candidate device is unavailable')
    return
  }
  try {
    timedExecution('child.startupSubscribeZgt') { player.startupSubscribeZgt(token) }
    runInMillis(STARTUP_ZGT_TIMEOUT_MS, 'startupZgtTimeout',
        [data: [token: token, revision: revision], overwrite: true])
  } catch(Exception e) {
    logWarn("Could not start ZGT subscriptions on ${dni}: ${e.message}")
    startupFailZgtCandidate(token, revision, 'startupSubscribeZgt failed')
  }
}

/**
 * Release a displaced or failed owner from a callback of its own. A call into a player that is busy starting can block
 * for tens of seconds (27 s measured on a C-7), and the startup sequence must not wait on it; the revision makes a
 * late release harmless.
 */
void startupReleaseZgtOwner(String dni, Long revision) {
  if(!dni) { return }
  withMemoryMap(ZGT_GRANTED_MEMORY_KEY) { Map<String, Map> granted -> granted.remove(dni) }
  runInMillis(1, 'startupReleaseZgtOwnerCallback', [overwrite: false, data: [dni: dni, revision: revision]])
}

void startupReleaseZgtOwnerCallback(Map data = [:]) {
  String dni = data?.dni?.toString()
  ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
  if(player == null) { return }
  try { timedExecution('child.releaseZgtOwnership') { player.releaseZgtOwnership(data?.revision != null ? (data.revision as Long) : null) } }
  catch(Exception e) { logWarn("Could not release the previous ZGT owner ${dni}: ${e.message}") }
}

/** A valid ZGT report restarts this replaceable quiet timer after it is stored in app memory. */
void startupZgtPayloadCallback(Map data = [:]) {
  timedExecution('startupZgtPayloadCallback') { startupZgtPayloadCallbackBody(data) }
}

void startupZgtPayloadCallbackBody(Map data) {
  String token = data?.token?.toString()
  Long revision = data?.revision != null ? (data.revision as Long) : null
  Map session = playerStartupSessionSnapshot()
  if(!token || session == null || session.status != 'running' || session.stage != 'zgt' ||
      session.token?.toString() != token || ((Map)session.zgt).revision != revision ||
      ((Map)session.zgt).payloadCount == 0) { return }
  runInMillis(STARTUP_ZGT_QUIET_MS, 'startupZgtQuietTimeout',
      [data: [token: token, revision: revision], overwrite: true])
}

void startupZgtQuietTimeout(Map data = [:]) {
  timedExecution('startupZgtQuietTimeout') { startupZgtQuietTimeoutBody(data) }
}

void startupZgtQuietTimeoutBody(Map data) {
  String token = data?.token?.toString()
  Long revision = data?.revision != null ? (data.revision as Long) : null
  Map session = playerStartupSessionSnapshot()
  if(!token || session == null || session.status != 'running' || session.stage != 'zgt' ||
      session.token?.toString() != token || ((Map)session.zgt).revision != revision) { return }
  Map zgt = (Map)session.zgt
  if((zgt.payloadCount ?: 0) <= 0 || zgt.lastPayloadAt == null) { return }
  Long remaining = STARTUP_ZGT_QUIET_MS - (now() - (zgt.lastPayloadAt as Long))
  if(remaining > 0L) {
    runInMillis(remaining, 'startupZgtQuietTimeout',
        [data: [token: token, revision: revision], overwrite: true])
    return
  }
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() != token || current.stage != 'zgt' || ((Map)current.zgt).revision != revision ||
        ((Map)current.zgt).quiet == true) { return }
    ((Map)current.zgt).quiet = true
    ((Map)current.zgt).available = true
  }
  unschedule('startupZgtTimeout')
  startupBeginPlayerSequence(token, true)
}

void startupZgtTimeout(Map data = [:]) {
  timedExecution('startupZgtTimeout') { startupZgtTimeoutBody(data) }
}

void startupZgtTimeoutBody(Map data) {
  String token = data?.token?.toString()
  Long revision = data?.revision != null ? (data.revision as Long) : null
  Map session = playerStartupSessionSnapshot()
  if(!token || session == null || session.status != 'running' || session.stage != 'zgt' ||
      session.token?.toString() != token || ((Map)session.zgt).revision != revision) { return }
  Map zgt = (Map)session.zgt
  if((zgt.payloadCount ?: 0) > 0) {
    startupZgtQuietTimeout([token: token, revision: revision])
    return
  }
  startupFailZgtCandidate(token, revision, 'no ZGT payload within 20 seconds')
}

void startupHandleZgt(String token) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.token?.toString() != token || session.stage != 'zgt') { return }
  Map zgt = (Map)session.zgt
  Map registered = session.registered instanceof Map ? (Map)session.registered : [:]
  Map player = registered[zgt.candidateDni?.toString()] instanceof Map
      ? (Map)registered[zgt.candidateDni.toString()] : [:]
  Map ack = player.acks instanceof Map ? (Map)player.acks.zgt : null
  if(ack == null) { return }
  if(ack.degraded == true && (zgt.payloadCount ?: 0) == 0) {
    startupFailZgtCandidate(token, (zgt.revision ?: 0L) as Long, 'ZGT subscription phase failed')
  } else if((zgt.payloadCount ?: 0) > 0) {
    startupZgtPayloadCallback([token: token, revision: zgt.revision])
  }
}

void startupFailZgtCandidate(String token, Long revision, String reason) {
  if(!token) { return }
  String failedDni = null
  Integer failures = 0
  Boolean claimed = false
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() != token || current.status != 'running' || current.stage != 'zgt') { return }
    Map currentZgt = (Map)current.zgt
    Long currentRevision = (currentZgt.revision ?: 0L) as Long
    // The timeout and a degraded ack can both fail one candidate. Claim the failure once per revision; the loser
    // returns before it can cancel the next candidate's timers or skip it.
    if(revision != null && currentRevision != revision) { return }
    if(currentZgt.failedRevision != null && (currentZgt.failedRevision as Long) == currentRevision) { return }
    currentZgt.failedRevision = currentRevision
    failedDni = currentZgt.candidateDni?.toString()
    failures = ((currentZgt.failures ?: 0) as Integer) + 1
    currentZgt.failures = failures
    claimed = true
  }
  if(!claimed) { return }
  unschedule('startupZgtTimeout')
  unschedule('startupZgtQuietTimeout')
  logWarn("ZGT startup candidate ${failedDni ?: 'unknown'} failed (${reason}); failures=${failures}")
  startupTryNextZgtCandidate(token, failedDni)
}

void startupContinueWithoutZgt(String token, String failedDni, String reason) {
  if(!token) { return }
  Long releaseRevision = now()
  Boolean clearElection = false
  Long waitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', waitStart)
    Map currentElection = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now())
    if(currentElection != null && (!failedDni || currentElection.dni?.toString() == failedDni)) {
      releaseRevision = Math.max(now(), zgtElectionRevision(currentElection) + 1L)
      mutateAppData(READY_FOR_ZGT_STATE_KEY, 'startupContinueWithoutZgt') { Object current -> return null }
      clearElection = true
    }
    appMemory().put(ZGT_ELECTION_SESSION_MEMORY_KEY, Boolean.TRUE)
  }
  if(clearElection && failedDni) { startupReleaseZgtOwner(failedDni, releaseRevision) }
  logWarn("Continuing deferred player startup without ZGT: ${reason}")
  synchronized(appLock('startup')) {
    Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(session?.token?.toString() == token) {
      ((Map)session.zgt).available = false
      ((Map)session.zgt).quiet = false
      session.ownerDni = null
    }
  }
  unschedule('startupZgtTimeout')
  unschedule('startupZgtQuietTimeout')
  startupBeginPlayerSequence(token, false)
}

/** Build a coordinator-first sequence from the accepted ZGT snapshot. */
void startupBeginPlayerSequence(String token, Boolean zgtAvailable) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.status != 'running' || session.token?.toString() != token) { return }
  List<String> participants = session.participants instanceof List ? (List<String>)session.participants : []
  String ownerDni = session.ownerDni?.toString()
  Map registered = session.registered instanceof Map ? (Map)session.registered : [:]
  Map<String, String> dniByRincon = [:]
  getCurrentPlayerDevices().each { ChildDeviceWrapper player ->
    String dni = player?.getDeviceNetworkId()?.toString()
    String rincon = player?.getDataValue('id')?.toString()
    if(dni && rincon) { dniByRincon[rincon] = dni }
  }
  List<String> ordered = []
  List<String> skipped = []
  Map topology = atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : [:]
  Map<String, List<String>> followers = topology.followersByCoordinator instanceof Map
      ? (Map<String, List<String>>)topology.followersByCoordinator : [:]
  Boolean hasTopology = zgtAvailable == true && (session.zgt?.payloadCount ?: 0) > 0 && !followers.isEmpty()
  if(ownerDni && participants.contains(ownerDni)) { ordered.add(ownerDni) }
  if(hasTopology) {
    List<String> coordinators = new ArrayList<String>(followers.keySet())
    coordinators.sort(false)
    coordinators.each { String rincon ->
      String dni = dniByRincon[rincon]
      if(dni && participants.contains(dni) && !ordered.contains(dni)) { ordered.add(dni) }
    }
    List<String> followerDnis = []
    coordinators.each { String coordinator ->
      (followers[coordinator] ?: []).each { String rincon ->
        String dni = dniByRincon[rincon]
        if(dni && participants.contains(dni) && !ordered.contains(dni) && !followerDnis.contains(dni)) {
          followerDnis.add(dni)
        }
      }
    }
    ordered.addAll(followerDnis)
    skipped.addAll(participants.findAll { String dni -> !ordered.contains(dni) })
  } else {
    List<String> remaining = participants.findAll { String dni -> !ordered.contains(dni) }
    remaining.sort { String left, String right ->
      Map leftPlayer = registered[left] instanceof Map ? (Map)registered[left] : [:]
      Map rightPlayer = registered[right] instanceof Map ? (Map)registered[right] : [:]
      ((leftPlayer.registeredAt ?: 0L) as Long) <=> ((rightPlayer.registeredAt ?: 0L) as Long)
    }
    ordered.addAll(remaining)
  }
  if(!skipped.isEmpty()) {
    logDebug("Skipping checked-in players absent from the ZGT report until their next check-in: ${skipped.join(', ')}")
  }
  Boolean claimed = false
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    // Two ZGT outcomes can race to start the sequence; only the first builds the queue.
    if(current?.token?.toString() == token && current.playerQueueBuilt != true) {
      List<String> latest = current.participants instanceof List ? (List<String>)current.participants : []
      latest.each { String dni -> if(!ordered.contains(dni) && !skipped.contains(dni)) { ordered.add(dni) } }
      current.playerQueue = ordered
      current.playerQueueBuilt = true
      current.playerIndex = 0
      current.currentDni = null
      current.skippedPlayers = skipped
      skipped.each { String dni ->
        Map player = ((Map<String, Map>)current.registered)[dni]
        if(player != null) { player.status = 'skipped' }
      }
      claimed = true
    }
  }
  if(!claimed) { return }
  if(ordered.isEmpty()) {
    startupStartCatalogs(token)
    return
  }
  startupTransitionStage(token, 'playerLag')
  startupScheduleLagProbe(token)
}

void startupStartCurrentPlayer(String token) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.status != 'running' || session.token?.toString() != token ||
      session.stage != 'playerLag') { return }
  List<String> queue = session.playerQueue instanceof List ? (List<String>)session.playerQueue : []
  Integer index = (session.playerIndex ?: 0) as Integer
  if(index >= queue.size()) {
    startupStartCatalogs(token)
    return
  }
  String dni = queue[index]
  ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
  if(player == null || isPlayerDisabled(player)) {
    logWarn("Skipping startup for ${dni ?: 'unknown'} because the player device is unavailable or disabled")
    startupFinishCurrentPlayer(token, dni, true, 'device unavailable')
    return
  }
  Long startedAt = now()
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() != token || current.stage != 'playerLag' || current.currentDni != null) { return }
    current.currentDni = dni
    current.playerWaitStartedAt = startedAt
    current.playerHardLimitAt = startedAt + STARTUP_PLAYER_HARD_LIMIT_MS
    Map registeredPlayer = ((Map<String, Map>)current.registered)[dni]
    if(registeredPlayer != null) { registeredPlayer.status = 'active' }
  }
  startupTransitionStage(token, 'player')
  // A recovery sets up only an idle player; the player checks its own work and may acknowledge 'busy' instead.
  Boolean onlyIfIdle = session.reason?.toString() == HUB_LOAD_RECOVERY_REASON
  try {
    timedExecution('child.startupFullInit') { player.startupFullInit(token, onlyIfIdle) }
    runInMillis(STARTUP_PLAYER_ACK_TIMEOUT_MS, 'startupPlayerAckTimeout',
        [data: [token: token, dni: dni], overwrite: false])
  } catch(Exception e) {
    logWarn("Could not start player ${dni}: ${e.message}")
    runInMillis(1, 'startupPlayerAckTimeout', [data: [token: token, dni: dni], overwrite: false])
  }
}

void startupHandlePlayerAck(String token) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.status != 'running' || session.token?.toString() != token || session.stage != 'player') { return }
  String dni = session.currentDni?.toString()
  Map player = dni && session.registered instanceof Map ? (Map)((Map)session.registered)[dni] : null
  Map ack = player?.acks instanceof Map ? (Map)player.acks.full : null
  if(ack != null) { startupFinishCurrentPlayer(token, dni, ack.degraded == true, 'full phase acknowledgement') }
  else if(player?.acks instanceof Map && ((Map)player.acks).busy != null) { startupRecoveryPlayerBusy(token, dni) }
}

void startupPlayerAckTimeout(Map data = [:]) {
  timedExecution('startupPlayerAckTimeout') { startupPlayerAckTimeoutBody(data) }
}

void startupPlayerAckTimeoutBody(Map data) {
  String token = data?.token?.toString()
  String dni = data?.dni?.toString()
  Map session = playerStartupSessionSnapshot()
  if(!token || !dni || session == null || session.status != 'running' || session.stage != 'player' ||
      session.token?.toString() != token || session.currentDni?.toString() != dni) { return }
  Map registeredPlayer = session.registered instanceof Map ? (Map)((Map)session.registered)[dni] : null
  Map ack = registeredPlayer?.acks instanceof Map ? (Map)registeredPlayer.acks.full : null
  if(ack != null) {
    startupFinishCurrentPlayer(token, dni, ack.degraded == true, 'full phase acknowledgement')
    return
  }
  if(registeredPlayer?.acks instanceof Map && ((Map)registeredPlayer.acks).busy != null) {
    startupRecoveryPlayerBusy(token, dni)
    return
  }
  Long startedAt = (session.playerWaitStartedAt ?: now()) as Long
  Long hardLimitAt = (session.playerHardLimitAt ?: (startedAt + STARTUP_PLAYER_HARD_LIMIT_MS)) as Long
  ChildDeviceWrapper player = getChildDevice(dni)
  Boolean busy = false
  if(player != null) {
    try { busy = player.startupBusy() == true }
    catch(Exception e) { logWarn("Could not check startup work on ${dni}: ${e.message}") }
  }
  Long elapsed = now() - startedAt
  if(busy && now() < hardLimitAt) {
    runInMillis(Math.min(STARTUP_PLAYER_BUSY_POLL_MS, hardLimitAt - now()), 'startupPlayerAckTimeout',
        [data: [token: token, dni: dni], overwrite: true])
    return
  }
  String reason = busy ? 'player remained busy for 90 seconds' : 'no phase acknowledgement and player is idle'
  logWarn("Player ${dni} startup is degraded after ${elapsed} ms: ${reason}")
  startupFinishCurrentPlayer(token, dni, true, reason)
}

void startupFinishCurrentPlayer(String token, String dni, Boolean degraded, String reason) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.status != 'running' || !(session.stage in ['player', 'playerLag']) ||
      session.token?.toString() != token || (session.currentDni && session.currentDni.toString() != dni)) { return }
  Long finishedAt = now()
  Long startedAt = (session.playerWaitStartedAt ?: finishedAt) as Long
  Long elapsed = Math.max(0L, finishedAt - startedAt)
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() != token || current.status != 'running' ||
        !(current.stage in ['player', 'playerLag'])) { return }
    // The ack and its timeout can both finish this player. Only the caller that still finds it at the head of
    // the queue advances the index; the other returns without touching timers.
    List<String> currentQueue = current.playerQueue instanceof List ? (List<String>)current.playerQueue : []
    Integer currentIndex = (current.playerIndex ?: 0) as Integer
    if(currentIndex >= currentQueue.size() || currentQueue[currentIndex] != dni) { return }
    if(current.currentDni && current.currentDni.toString() != dni) { return }
    // A setup attempt can still return 'busy'; retire the timer only when the queue advances.
    if(current.recoveryBusySince instanceof Map) { ((Map)current.recoveryBusySince).remove(dni) }
    Map<String, Map> timings = current.playerTimings instanceof Map ? (Map<String, Map>)current.playerTimings : [:]
    timings[dni] = [durationMs: elapsed, status: degraded == true ? 'degraded' : 'done', reason: reason]
    current.playerTimings = timings
    Map registeredPlayer = ((Map<String, Map>)current.registered)[dni]
    if(registeredPlayer != null) { registeredPlayer.status = degraded == true ? 'degraded' : 'done' }
    if(degraded == true) {
      List<String> degradedPlayers = current.degradedPlayers instanceof List ? (List<String>)current.degradedPlayers : []
      if(!degradedPlayers.contains(dni)) { degradedPlayers.add(dni) }
      current.degradedPlayers = degradedPlayers
    }
    current.playerIndex = ((current.playerIndex ?: 0) as Integer) + 1
    current.currentDni = null
    current.playerWaitStartedAt = null
    current.playerHardLimitAt = null
    current.lastPlayerFinishedAt = finishedAt
  }
  unschedule('startupPlayerAckTimeout')
  Map next = playerStartupSessionSnapshot()
  List<String> queue = next?.playerQueue instanceof List ? (List<String>)next.playerQueue : []
  Integer index = (next?.playerIndex ?: 0) as Integer
  if(index >= queue.size()) {
    startupStartCatalogs(token)
  } else {
    startupTransitionStage(token, 'playerLag')
    startupScheduleLagProbe(token)
  }
}

void startupStartCatalogs(String token) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.status != 'running' || session.token?.toString() != token) { return }
  startupTransitionStage(token, 'catalogs')
  String ownerDni = session.ownerDni?.toString()
  ChildDeviceWrapper owner = ownerDni ? getChildDevice(ownerDni) : null
  if(owner == null || ((Map)session.zgt).available != true) {
    if(ownerDni && owner == null) { logDebug("Catalog startup skipped; ZGT owner ${ownerDni} is unavailable") }
    startupOpenAfterCatalogs(token, false)
    return
  }
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() == token && current.stage == 'catalogs') {
      current.catalogStartedAt = now()
      current.catalogRequestSent = true
    }
  }
  try {
    timedExecution('child.startupRefreshCatalogs') { owner.startupRefreshCatalogs(token) }
    runInMillis(STARTUP_CATALOG_TIMEOUT_MS, 'startupCatalogTimeout',
        [data: [token: token], overwrite: true])
  } catch(Exception e) {
    logWarn("Could not start catalog refresh on ${ownerDni}: ${e.message}")
    startupOpenAfterCatalogs(token, true)
  }
}

void startupHandleCatalogStage(String token) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.status != 'running' || session.token?.toString() != token || session.stage != 'catalogs') { return }
  String ownerDni = session.ownerDni?.toString()
  Map player = ownerDni && session.registered instanceof Map ? (Map)((Map)session.registered)[ownerDni] : null
  Map ack = player?.acks instanceof Map ? (Map)player.acks.catalogs : null
  if(ack != null) { startupOpenAfterCatalogs(token, ack.degraded == true) }
}

void startupCatalogTimeout(Map data = [:]) {
  timedExecution('startupCatalogTimeout') { startupCatalogTimeoutBody(data) }
}

void startupCatalogTimeoutBody(Map data) {
  String token = data?.token?.toString()
  Map session = playerStartupSessionSnapshot()
  if(!token || session == null || session.status != 'running' || session.stage != 'catalogs' ||
      session.token?.toString() != token) { return }
  logWarn("Catalog startup timed out after ${STARTUP_CATALOG_TIMEOUT_MS} ms for ${session.ownerDni ?: 'unknown owner'}")
  startupOpenAfterCatalogs(token, true)
}

void startupOpenAfterCatalogs(String token, Boolean degraded) {
  // The catalog ack and its timeout can both get here; only the caller that moves the stage schedules Open.
  if(!startupTransitionStage(token, 'opening')) { return }
  if(degraded == true) { logDebug('Opening startup after degraded catalog refresh') }
  unschedule('startupCatalogTimeout')
  runInMillis(1, 'startupSequencerCallback', [data: [token: token, action: 'open'], overwrite: false])
}

/** Flush the accumulated work once, then release deferred policies and group-device events. */
void startupOpenSession(String token) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.status != 'running' || session.stage != 'opening' || session.token?.toString() != token) { return }
  if(!startupClaimOnce(token, 'openClaimed')) { return }
  unschedule('startupLagProbe')
  unschedule('startupZgtTimeout')
  unschedule('startupZgtQuietTimeout')
  unschedule('startupPlayerAckTimeout')
  unschedule('startupCatalogTimeout')
  unschedule('recalculateVolumeStateCallback')
  withMemoryMap(PENDING_VOLUME_RECALC_MEMORY_KEY) { Map<String, Map> pending -> pending.remove('request') }

  recalculateVolumeState([], [], true)

  if(((Map)session.zgt).payloadCount > 0) {
    Map payload = atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : [:]
    Map<String, List<String>> followers = payload.followersByCoordinator instanceof Map
        ? (Map<String, List<String>>)payload.followersByCoordinator : [:]
    publishZgtGroupAttributes(sortedZgtFollowers(followers), payload)
  }

  startupTransitionStage(token, 'open')
  Map<String, Map> carried = [:]
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current?.token?.toString() == token) {
      current.status = 'done'
      current.completedAt = now()
      // Players that checked in too late for this sequence must not read as done; they start a follow-up.
      carried = startupQueuedCarryOver(current)
    }
  }
  startupHandOffQueuedVolumeWork()
  requestZgtElectionIfMissing()
  refreshPlayerAnnouncementPolicySnapshots(true)
  Boolean pendingGroupEvents = (Boolean)withMemoryMap(PENDING_GROUP_STATE_QUEUE_KEY) { Map<String, Map> pending -> !pending.isEmpty() }
  if(pendingGroupEvents) { runInMillis(1, 'drainGroupStateUpdates', [overwrite: true]) }
  startupLogSummary(token)
  startupStartFollowUpSession(token, carried)
}

/**
 * A session that went on without ZGT (no candidate answered, or the stage watchdog gave up) leaves nobody
 * subscribed to topology. Every player is set up and eligible now, so ask them to elect one.
 */
void requestZgtElectionIfMissing() {
  Boolean electionExists = false
  Long zgtWaitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', zgtWaitStart)
    electionExists = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now()) != null
  }
  if(!electionExists) {
    logDebug('Player startup finished without a ZGT subscriber; asking the players to elect one')
    runInMillis(1000, 'requestZgtReelection', [overwrite: false, data: [:]])
  }
}

/**
 * Hand players a finished session never started to the next session. A check-in after Open may already have
 * opened one; merge into it rather than replacing it.
 */
void startupStartFollowUpSession(String finishedToken, Map<String, Map> carried) {
  if(carried == null || carried.isEmpty()) { return }
  String followUpToken = null
  synchronized(appLock('startup')) {
    Map current = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
        ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
    if(current != null && current.status == 'running' && current.token?.toString() != finishedToken) {
      // That session's own Open carries anything it cannot admit any more.
      Map<String, Map> registered = (Map<String, Map>)current.registered
      carried.each { String dni, Map player ->
        if(!registered.containsKey(dni)) {
          registered[dni] = player
          startupAdmitLatePlayer(current, dni)
        }
      }
      followUpToken = current.stage in ['opening', 'open'] ? null : current.token?.toString()
    } else {
      Map followUp = newPlayerStartupSession('lateCheckIn', false)
      ((Map<String, Map>)followUp.registered).putAll(carried)
      appMemory().put(PLAYER_STARTUP_SESSION_MEMORY_KEY, followUp)
      followUpToken = followUp.token?.toString()
    }
  }
  logDebug("Handing late player check-ins to the next startup session: ${carried.keySet().join(', ')}")
  if(followUpToken) {
    runInMillis(1, 'startupSequencerCallback', [data: [token: followUpToken, action: 'start'], overwrite: false])
  }
}

/** Registrations that never started in a session; caller holds appLock('startup'). */
Map<String, Map> startupQueuedCarryOver(Map session) {
  Map<String, Map> carried = [:]
  if(session?.registered instanceof Map) {
    ((Map<String, Map>)session.registered).each { String dni, Map player ->
      if(player?.status == 'queued') {
        carried[dni] = [reason: player.reason?.toString() ?: 'lateCheckIn', status: 'queued',
          requestedAt: (player.requestedAt ?: now()) as Long, registeredAt: now(), acks: [:]]
      }
    }
  }
  return carried
}

/**
 * Volume reports that arrive while the consolidated pass runs are merged into the pending request without a
 * job, and later reports see that request as pending. Schedule it once starting mode has ended.
 */
void startupHandOffQueuedVolumeWork() {
  if(isPlayerStartupMode()) { return }
  Boolean pending = (Boolean)withMemoryMap(PENDING_VOLUME_RECALC_MEMORY_KEY) { Map<String, Map> requests ->
    Map request = requests['request']
    if(request == null) { return false }
    request.queuedAt = now()
    return true
  }
  if(pending) { runInMillis(VOLUME_RECALC_COALESCE_MS, 'recalculateVolumeStateCallback', [overwrite: true]) }
}

Long startupPercentile(List<Long> samples, Integer percentile) {
  if(samples == null || samples.isEmpty()) { return 0L }
  List<Long> sorted = new ArrayList<Long>(samples)
  sorted.sort(false)
  Integer index = Math.max(0, Math.min(sorted.size() - 1,
      (Integer)Math.ceil((percentile / 100.0d) * sorted.size()) - 1))
  return sorted[index]
}

/** The methods with the most timed milliseconds, largest first, as [name: [count:, ms:]]. */
Map<String, Map> startupTopTimedMethods(Map byMethod, Integer limit) {
  Map<String, Map> top = [:]
  if(!(byMethod instanceof Map)) { return top }
  List<Map.Entry> entries = new ArrayList<Map.Entry>(((Map)byMethod).entrySet())
  entries.sort { Map.Entry left, Map.Entry right ->
    (((Map)right.value).ms as Long) <=> (((Map)left.value).ms as Long)
  }
  entries.take(limit).each { Map.Entry entry -> top[entry.key.toString()] = (Map)entry.value }
  return top
}

void startupLogSummary(String token) {
  Map session = playerStartupSessionSnapshot()
  if(session == null || session.token?.toString() != token) { return }
  List<Long> lagSamples = session.lagSamples instanceof List ? (List<Long>)session.lagSamples : []
  Long maxLag = lagSamples.isEmpty() ? 0L : lagSamples.max() as Long
  List<Long> callSamples = session.callSamples instanceof List ? (List<Long>)session.callSamples : []
  Map summary = [reason: session.reason, kind: session.kind,
    totalMs: now() - ((session.startedAt ?: now()) as Long), stages: session.stageTimings ?: [:],
    players: session.playerTimings ?: [:], lagSamples: lagSamples.size(), lagMaxMs: maxLag,
    lagP50Ms: startupPercentile(lagSamples, 50), lagP90Ms: startupPercentile(lagSamples, 90),
    callSamples: callSamples.size(), callMaxMs: callSamples.isEmpty() ? 0L : callSamples.max() as Long,
    backstops: session.backstops ?: 0, degradedPlayers: session.degradedPlayers ?: [],
    skippedPlayers: session.skippedPlayers ?: [],
    recalculateVolumeRuns: ((Map)session.counters).recalculateVolumeRuns ?: 0,
    notifyCounts: ((Map)session.counters).notifyCounts ?: [:],
    timedByMethod: startupTopTimedMethods((Map)((Map)session.counters).timedByMethod, 10)]
  logDebug("Deferred startup summary: ${JsonOutput.toJson(summary)}")
}


/** Accept one announcement phase from a driver and handle it from a new execution. */
void groupAnnouncementProgress(String correlationId, String phase, Map payload, String dni) {
  if(!correlationId || !phase) { return }
  if(!acceptSequence("ann:${correlationId}:${dni}".toString(), payload?.epoch, payload?.sequence)) {
    logDebug("Ignoring stale announcement phase ${phase} for ${correlationId} from ${dni}")
    return
  }
  runInMillis(1, 'groupAnnouncementProgressCallback', [overwrite: false,
    data: [correlationId: correlationId, phase: phase, dni: dni, payload: new LinkedHashMap(payload ?: [:]),
      epoch: payload?.epoch, sequence: payload?.sequence]])
}

void groupAnnouncementProgressCallback(Map data) {
  String dni = data?.dni?.toString()
  Map payload = data?.payload instanceof Map ? (Map)data.payload : [:]
  if(!applySequence("ann:${data?.correlationId}:${dni}".toString(), data?.epoch, data?.sequence)) { return }
  ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
  if(player == null) {
    player = getCurrentPlayerDevices().find { ChildDeviceWrapper d -> d.getDeviceNetworkId()?.toString() == dni }
  }
  if(player != null) { handleGroupAnnouncementProgress(player, payload) }
}

/** Clear stale track positions from groups when that feature is disabled, from the app event path. */





List<String> getGroupFollowerDNIsForCoordinator(String coordinatorId) {
  if(!coordinatorId) { return [] }
  List<String> out = []
  for(ChildDeviceWrapper p : getCurrentPlayerDevices()) {
    String dni = p.getDeviceNetworkId()?.toString()
    String coord = p.currentValue('groupCoordinatorId', true)?.toString()
    if(coord == coordinatorId && dni) { out.add(dni) }
  }
  return out
}

// =============================================================================
// Alarm management (local Sonos AlarmClock UPnP service)
// =============================================================================
void configureAlarmManagement() {
  Boolean managerEnabled = getAppPreference('enableAlarmManagement', false) == true || getAppPreference('enableAlarmManagement', false)?.toString() == 'true'
  Boolean switchesEnabled = getAppPreference('enableAlarmSwitches', false) == true || getAppPreference('enableAlarmSwitches', false)?.toString() == 'true'
  state.alarmManagementPreferencesApplied = [manager: managerEnabled, switches: switchesEnabled]

  if(!managerEnabled) { removeAlarmManagerDevices() }
  if(!switchesEnabled) {
    unschedule('refreshAllSonosAlarms')
    removeAlarmSwitchDevices()
  } else {
    unschedule('refreshAllSonosAlarms')
    schedule('0 */15 * * * ?', 'refreshAllSonosAlarms')
  }
  if(!managerEnabled && !switchesEnabled) { return }

  for(Map.Entry<String, ChildDeviceWrapper> household : alarmPlayersByHousehold().entrySet()) {
    if(managerEnabled) { ensureAlarmManagerDevice(household.key) }
    if(switchesEnabled) { refreshSonosAlarms(household.key, household.value) }
  }
}

void applyAlarmManagementPreferenceChanges() {
  Boolean managerEnabled = getAppPreference('enableAlarmManagement', false) == true || getAppPreference('enableAlarmManagement', false)?.toString() == 'true'
  Boolean switchesEnabled = getAppPreference('enableAlarmSwitches', false) == true || getAppPreference('enableAlarmSwitches', false)?.toString() == 'true'
  Map applied = state.alarmManagementPreferencesApplied instanceof Map ? (Map)state.alarmManagementPreferencesApplied : null
  if(applied == null || applied.manager != managerEnabled || applied.switches != switchesEnabled) {
    configureAlarmManagement()
  }
}

void refreshAllSonosAlarms() {
  if(!(getAppPreference('enableAlarmSwitches', false) == true || getAppPreference('enableAlarmSwitches', false)?.toString() == 'true')) { return }
  for(Map.Entry<String, ChildDeviceWrapper> household : alarmPlayersByHousehold().entrySet()) {
    refreshSonosAlarms(household.key, household.value)
  }
}

private Map<String, ChildDeviceWrapper> alarmPlayersByHousehold() {
  Map<String, ChildDeviceWrapper> householdPlayers = [:]
  for(ChildDeviceWrapper player : getCurrentPlayerDevices()) {
    String householdId = player.getDataValue('householdId')?.toString()
    if(householdId && !householdPlayers.containsKey(householdId)) { householdPlayers[householdId] = player }
  }
  return householdPlayers
}

void ensureAlarmManagerDevice(String householdId) {
  String dni = "${app.id}${ALARM_MANAGER_DNI_MARKER}${householdId}"
  ChildDeviceWrapper manager = getChildDevice(dni)
  Boolean created = false
  if(manager == null) {
    try {
      manager = addChildDevice('dwinks', 'Sonos Advanced Alarm Manager', dni,
        [name: 'Sonos Alarm Manager', label: 'Sonos Alarm Manager', isComponent: true])
      created = true
      logInfo('Created Sonos Alarm Manager for household ' + householdId)
    } catch(Exception e) {
      logWarn('Could not create alarm manager for ' + householdId + ': ' + e.message)
      return
    }
  }
  manager.updateDataValue('householdId', householdId)
  manager.setLabel('Sonos Alarm Manager')
  if(created) { subscribeAlarmChild(manager) }
}

/** Idempotent: a child created after configure() ran is otherwise not subscribed until the next Done. */
void subscribeAlarmChild(ChildDeviceWrapper child) {
  if(child == null) { return }
  unsubscribe(child, ALARM_REQUEST_ATTRIBUTE, 'alarmRequestHandler')
  subscribe(child, ALARM_REQUEST_ATTRIBUTE, 'alarmRequestHandler')
}

void removeAlarmManagerDevices() {
  getChildDevices().findAll { ChildDeviceWrapper child ->
    child.getDeviceNetworkId()?.contains(ALARM_MANAGER_DNI_MARKER)
  }.each { ChildDeviceWrapper child ->
    try { deleteChildDevice(child.getDeviceNetworkId()) }
    catch(Exception e) { logWarn("Could not remove alarm manager ${child.label}: ${e.message}") }
  }
}

void removeAlarmSwitchDevices() {
  getChildDevices().findAll { ChildDeviceWrapper child ->
    child.getDeviceNetworkId()?.contains(ALARM_SWITCH_DNI_MARKER)
  }.each { ChildDeviceWrapper child ->
    try { deleteChildDevice(child.getDeviceNetworkId()) }
    catch(Exception e) { logWarn("Could not remove alarm child ${child.label}: ${e.message}") }
  }
}

void removeAlarmDevices() {
  removeAlarmSwitchDevices()
  removeAlarmManagerDevices()
}

void refreshSonosAlarms(String householdId, ChildDeviceWrapper player) {
  if(!(getAppPreference('enableAlarmSwitches', false) == true || getAppPreference('enableAlarmSwitches', false)?.toString() == 'true')) { return }
  String host = getSonosLocalUpnpHost(player)
  if(!householdId || !host) { logWarn("Cannot refresh alarms for household ${householdId}: no local Sonos player endpoint"); return }
  String requestId = UUID.randomUUID().toString()
  state.sonosAlarmRefreshRequestIds = (state.sonosAlarmRefreshRequestIds instanceof Map ? state.sonosAlarmRefreshRequestIds : [:]) + [(householdId): requestId]
  String body = sonosAlarmSoapBody('ListAlarms', [:])
  Map params = [uri: "http://${host}${SONOS_ALARM_CONTROL_URL}", contentType: 'text/xml', requestContentType: 'text/xml',
    headers: [SOAPAction: "${SONOS_ALARM_SERVICE_TYPE}#ListAlarms"], body: body, timeout: 10]
  asynchttpPost('sonosAlarmListCallback', params, [householdId: householdId, playerDni: player.deviceNetworkId, requestId: requestId])
}

void refreshSonosAlarmsForHousehold(String householdId) {
  ChildDeviceWrapper player = getCurrentPlayerDevices().find { ChildDeviceWrapper candidate ->
    candidate.getDataValue('householdId')?.toString() == householdId
  }
  if(player) { refreshSonosAlarms(householdId, player) }
  else { logWarn("Cannot refresh alarms for ${householdId}: no Sonos player child is available") }
}

void sonosAlarmListCallback(AsyncResponse response, Map data) {
  String householdId = data?.householdId?.toString()
  Map requests = state.sonosAlarmRefreshRequestIds instanceof Map ? (Map)state.sonosAlarmRefreshRequestIds : [:]
  if(!householdId || requests[householdId] != data?.requestId) { return }
  requests.remove(householdId)
  state.sonosAlarmRefreshRequestIds = requests
  if(!(getAppPreference('enableAlarmSwitches', false) == true || getAppPreference('enableAlarmSwitches', false)?.toString() == 'true')) {
    removeAlarmSwitchDevices()
    return
  }
  if(response == null || response.hasError() || response.status != 200) {
    logWarn("Sonos alarm refresh failed for ${householdId}: HTTP ${response?.status} ${response?.getErrorMessage()}")
    updateAlarmClockHouseholdState(householdId, [requestedVersion: null])
    return
  }
  try {
    String responseXml = response.getData()?.toString()
    List<Map> alarms = parseSonosAlarmList(responseXml)
    String listVersion = parseSonosAlarmListVersion(responseXml)
    reconcileSonosAlarmChildren(householdId, alarms)
    Map<String, Object> versionUpdate = [requestedVersion: null]
    if(listVersion) {
      versionUpdate.lastFetchedVersion = listVersion
      publishAlarmManagerMetadata(householdId, [AlarmListVersion: listVersion])
    }
    updateAlarmClockHouseholdState(householdId, versionUpdate)
    logDebug("Found ${alarms.size()} Sonos alarm(s) in household ${householdId}")
  } catch(Exception e) {
    updateAlarmClockHouseholdState(householdId, [requestedVersion: null])
    logWarn("Could not parse Sonos alarms for household ${householdId}: ${e.message}")
  }
}

/** Read CurrentAlarmListVersion from a ListAlarms response; null when absent or unparseable. */
String parseSonosAlarmListVersion(String responseXml) {
  if(!responseXml) { return null }
  try {
    GPathResult outer = new XmlSlurper().parseText(responseXml)
    GPathResult holder = findXmlDescendantByLocalName(outer, 'CurrentAlarmListVersion')
    String version = holder?.text()?.toString()?.trim()
    return version ?: null
  } catch(Exception ignored) {
    return null
  }
}

Map<String, Object> getAlarmClockHouseholdState(String householdId) {
  Map all = state[ALARM_CLOCK_STATE_KEY] instanceof Map ? (Map)state[ALARM_CLOCK_STATE_KEY] : [:]
  return all[householdId] instanceof Map ? new LinkedHashMap<String, Object>((Map<String, Object>)all[householdId]) : [:]
}

/** Merge keys into one household's AlarmClock state; a null value removes that key. */
void updateAlarmClockHouseholdState(String householdId, Map<String, Object> changes) {
  if(!householdId) { return }
  Map all = state[ALARM_CLOCK_STATE_KEY] instanceof Map ? new LinkedHashMap((Map)state[ALARM_CLOCK_STATE_KEY]) : [:]
  Map<String, Object> household = getAlarmClockHouseholdState(householdId)
  Long readAt = now()
  changes.each { String key, Object value ->
    if(value == null) { household.remove(key) } else { household[key] = value }
  }
  all[householdId] = household
  state[ALARM_CLOCK_STATE_KEY] = all
  // Overlapping executions that read before either write lands lose one update; the read/write stamps expose that overlap.
  logDiagnostic("AlarmClock household ${householdId} state RMW: changed=${changes.keySet()}, requestedVersion=${household.requestedVersion}, lastFetchedVersion=${household.lastFetchedVersion}, readAt=${readAt}, wroteAt=${now()}")
}

/**
 * Apply a coalesced AlarmClock notification from the player holding the AlarmClock subscription. Partial values
 * merge into the retained household values; a new AlarmListVersion triggers one ListAlarms refresh.
 */
void processAlarmClockNotification(Map notification) {
  String sourceDni = notification?.sourceDni?.toString()
  Map rawValues = notification?.values instanceof Map ? (Map)notification.values : [:]
  if(!sourceDni || rawValues.isEmpty()) { return }
  ChildDeviceWrapper player = getCurrentPlayerDevices().find { ChildDeviceWrapper candidate ->
    candidate.getDeviceNetworkId() == sourceDni
  }
  String householdId = player?.getDataValue('householdId')?.toString()
  if(!householdId) {
    logDebug("Ignoring AlarmClock notification from ${sourceDni}: no household for that player")
    return
  }
  Map<String, String> values = [:]
  ALARM_CLOCK_MANAGER_ATTRIBUTES.keySet().each { String field ->
    if(rawValues.containsKey(field) && rawValues[field] != null) { values[field] = rawValues[field].toString() }
  }
  if(values.isEmpty()) { return }
  Map<String, Object> household = getAlarmClockHouseholdState(householdId)
  Map<String, Object> retained = household.values instanceof Map ? new LinkedHashMap<String, Object>((Map<String, Object>)household.values) : [:]
  retained.putAll(values)
  updateAlarmClockHouseholdState(householdId, [values: retained])
  publishAlarmManagerMetadata(householdId, values)

  String version = values.AlarmListVersion
  Boolean switchesEnabled = getAppPreference('enableAlarmSwitches', false) == true || getAppPreference('enableAlarmSwitches', false)?.toString() == 'true'
  if(version && switchesEnabled && version != household.lastFetchedVersion && version != household.requestedVersion) {
    updateAlarmClockHouseholdState(householdId, [requestedVersion: version])
    refreshSonosAlarms(householdId, player)
  }
}

/** Alarm ID currently reported running in a household by any player, or null. */
String getRunningAlarmId(String householdId) {
  Map all = state[ALARM_RUNNING_STATE_KEY] instanceof Map ? (Map)state[ALARM_RUNNING_STATE_KEY] : [:]
  Map bySource = all[householdId] instanceof Map ? (Map)all[householdId] : [:]
  Map running = bySource.values().find { Object entry -> entry instanceof Map && ((Map)entry).running == true && ((Map)entry).alarmId }
  return running?.alarmId?.toString()
}

/**
 * Apply AVTransport AlarmRunning, AlarmIDRunning and AlarmLoggedStartTime from one player. Values may be
 * partial, so they merge into that player's retained entry. Only the alarm switches whose running state
 * changed are updated, and the switch (enabled) state is never touched.
 */
void processAlarmRunningNotification(Map notification) {
  String sourceDni = notification?.sourceDni?.toString()
  Map values = notification?.values instanceof Map ? (Map)notification.values : [:]
  if(!sourceDni || values.isEmpty()) { return }
  ChildDeviceWrapper player = getCurrentPlayerDevices().find { ChildDeviceWrapper candidate ->
    candidate.getDeviceNetworkId() == sourceDni
  }
  String householdId = player?.getDataValue('householdId')?.toString()
  if(!householdId) { return }
  String previousAlarmId = getRunningAlarmId(householdId)

  Map all = state[ALARM_RUNNING_STATE_KEY] instanceof Map ? new LinkedHashMap((Map)state[ALARM_RUNNING_STATE_KEY]) : [:]
  Map bySource = all[householdId] instanceof Map ? new LinkedHashMap((Map)all[householdId]) : [:]
  Map entry = bySource[sourceDni] instanceof Map ? new LinkedHashMap((Map)bySource[sourceDni]) : [:]
  if(values.containsKey('AlarmRunning')) {
    entry.running = values.AlarmRunning?.toString()?.toLowerCase(Locale.ROOT) in ['1', 'true']
  }
  if(values.containsKey('AlarmIDRunning')) {
    String alarmId = values.AlarmIDRunning?.toString()?.trim()
    if(alarmId) { entry.alarmId = alarmId } else { entry.remove('alarmId') }
  }
  // The alarm ending clears its start time; a start time reported in the same update still applies.
  if(entry.running != true && !entry.alarmId && (values.containsKey('AlarmRunning') || values.containsKey('AlarmIDRunning'))) {
    entry.remove('startTime')
  }
  if(values.containsKey('AlarmLoggedStartTime')) {
    String startTime = values.AlarmLoggedStartTime?.toString()?.trim()
    if(startTime) { entry.startTime = startTime } else { entry.remove('startTime') }
  }
  // A start time can arrive before AlarmRunning and AlarmIDRunning, so it is retained on its own.
  if(entry.running == true || entry.alarmId || entry.startTime) { bySource[sourceDni] = entry } else { bySource.remove(sourceDni) }
  if(bySource.isEmpty()) { all.remove(householdId) } else { all[householdId] = bySource }
  state[ALARM_RUNNING_STATE_KEY] = all

  String currentAlarmId = getRunningAlarmId(householdId)
  if(previousAlarmId && previousAlarmId != currentAlarmId) {
    sendAlarmSwitchAttributes(householdId, previousAlarmId, [alarmRunning: 'false'])
  }
  if(currentAlarmId) {
    Map<String, Object> attributes = [alarmRunning: 'true']
    if(entry.alarmId?.toString() == currentAlarmId && entry.startTime) { attributes.alarmLoggedStartTime = entry.startTime }
    sendAlarmSwitchAttributes(householdId, currentAlarmId, attributes)
  }
}

void sendAlarmSwitchAttributes(String householdId, String alarmId, Map<String, Object> attributes) {
  ChildDeviceWrapper child = getChildDevice("${app.id}${ALARM_SWITCH_DNI_MARKER}${householdId}-${alarmId}")
  if(child != null) { sendChildAttributeEvents(child, attributes) }
}

/** Publish Sonos-reported AlarmClock values to the household's Alarm Manager; absent fields keep earlier values. */
void publishAlarmManagerMetadata(String householdId, Map<String, String> values) {
  ChildDeviceWrapper manager = getChildDevice("${app.id}${ALARM_MANAGER_DNI_MARKER}${householdId}")
  if(manager == null) { return }
  Map<String, Object> attributes = [:]
  values.each { String field, String value ->
    String attribute = ALARM_CLOCK_MANAGER_ATTRIBUTES[field]
    if(attribute && value != null) { attributes[attribute] = value }
  }
  if(!attributes.isEmpty()) { sendChildAttributeEvents(manager, attributes) }
}

@Field static final Map<String, List<String>> SONOS_ALARM_ACTION_ARGS = [
  ListAlarms: [],
  DestroyAlarm: ['ID'],
  CreateAlarm: ['StartLocalTime','Duration','Recurrence','Enabled','RoomUUID','ProgramURI','ProgramMetaData','PlayMode','Volume','IncludeLinkedZones'],
  UpdateAlarm: ['ID','StartLocalTime','Duration','Recurrence','Enabled','RoomUUID','ProgramURI','ProgramMetaData','PlayMode','Volume','IncludeLinkedZones']
]

// Built as a string: the hub sandbox rejects computed method calls ("u:${action}"(...)), which a MarkupBuilder needs.
// Only the arguments the action defines are emitted, in the order Sonos documents them.
@CompileStatic
String sonosAlarmSoapBody(String action, Map values) {
  List<String> argumentNames = SONOS_ALARM_ACTION_ARGS.get(action)
  if(argumentNames == null) { throw new IllegalArgumentException("Unsupported Sonos alarm action ${action}".toString()) }
  StringBuilder arguments = new StringBuilder()
  for(String name : argumentNames) {
    if(values != null && values.containsKey(name)) {
      Object value = values.get(name)
      arguments.append('<').append(name).append('>').append(escapeSonosXml(value == null ? '' : value.toString())).append("</").append(name).append('>')
    }
  }
  return '<?xml version="1.0" encoding="UTF-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:' +
    action + ' xmlns:u="' + SONOS_ALARM_SERVICE_TYPE + '">' + arguments.toString() + '</u:' + action + '></s:Body></s:Envelope>'
}

@CompileStatic
String escapeSonosXml(String value) {
  return value ? StringEscapeUtils.escapeXml10(value) : ''
}

List<Map> parseSonosAlarmList(String responseXml) {
  if(!responseXml) { return [] }
  GPathResult outer = new XmlSlurper().parseText(responseXml)
  GPathResult alarmHolder = findXmlDescendantByLocalName(outer, 'CurrentAlarmList')
  String alarmXml = (alarmHolder instanceof GPathResult) ? ((GPathResult)alarmHolder).text() : null
  if(!alarmXml) { return [] }
  GPathResult alarmRoot = new XmlSlurper().parseText(alarmXml)
  List<Map> result = []
  List<String> alarmKeys = ['ID','StartTime','StartLocalTime','Duration','Recurrence','Enabled','RoomUUID',
    'ProgramURI','ProgramMetaData','PlayMode','Volume','IncludeLinkedZones']
  List<GPathResult> alarmNodes = []
  collectXmlDescendantsByLocalName(alarmRoot, 'Alarm', alarmNodes)
  alarmNodes.each { GPathResult node ->
    Map attrs = [:]
    alarmKeys.each { String key ->
      // Keep an attribute that is present but empty (a chime alarm has ProgramMetaData=""); skip one that is absent.
      if(xmlAttributePresent(node, key)) { attrs[key] = xmlAttribute(node, key) ?: '' }
    }
    if(attrs.StartTime && !attrs.StartLocalTime) { attrs.StartLocalTime = attrs.StartTime }
    if(attrs.ID) { result.add(attrs) }
  }
  return result
}

String xmlLocalName(GPathResult node) {
  String qualifiedName = node?.name()?.toString()
  if(!qualifiedName) { return null }
  Integer namespaceEnd = qualifiedName.lastIndexOf('}')
  if(namespaceEnd >= 0) { qualifiedName = qualifiedName.substring(namespaceEnd + 1) }
  Integer prefixEnd = qualifiedName.lastIndexOf(':')
  if(prefixEnd >= 0) { qualifiedName = qualifiedName.substring(prefixEnd + 1) }
  return qualifiedName
}

Boolean xmlAttributePresent(GPathResult node, String attributeName) {
  if(node == null || !attributeName) { return false }
  Object attribute = node.getAt("@${attributeName}")
  return attribute instanceof GPathResult ? ((GPathResult)attribute).size() > 0 : attribute != null
}

String xmlAttribute(GPathResult node, String attributeName) {
  if(node == null || !attributeName) { return null }
  return node.getAt("@${attributeName}")?.toString()
}

GPathResult findXmlDescendantByLocalName(GPathResult node, String localName) {
  if(node == null || !localName) { return null }
  for(Object child : node.children()) {
    if(child instanceof GPathResult) {
      GPathResult current = (GPathResult)child
      if(xmlLocalName(current) == localName) { return current }
      GPathResult hit = findXmlDescendantByLocalName(current, localName)
      if(hit != null) { return hit }
    }
  }
  return null
}

void collectXmlDescendantsByLocalName(GPathResult node, String localName, List<GPathResult> out) {
  if(node == null || !localName || out == null) { return }
  for(Object child : node.children()) {
    if(child instanceof GPathResult) {
      GPathResult current = (GPathResult)child
      if(xmlLocalName(current) == localName) { out.add(current) }
      collectXmlDescendantsByLocalName(current, localName, out)
    }
  }
}

GPathResult findDirectXmlChild(GPathResult node, String localName) {
  if(node == null || !localName) { return null }
  for(Object child : node.children()) {
    if(child instanceof GPathResult && xmlLocalName((GPathResult)child) == localName) { return (GPathResult)child }
  }
  return null
}

GPathResult findXmlChildContainer(GPathResult node, String localName) {
  if(node == null || !localName) { return null }
  for(Object child : node.children()) {
    if(child instanceof GPathResult) {
      GPathResult match = findDirectXmlChild((GPathResult)child, localName)
      if(match != null) { return match }
    }
  }
  return null
}

void reconcileSonosAlarmChildren(String householdId, List<Map> alarms) {
  Set<String> keep = [] as Set<String>
  Map<String, ChildDeviceWrapper> playersById = [:]
  getCurrentPlayerDevices().each { ChildDeviceWrapper player ->
    if(player.getDataValue('householdId')?.toString() == householdId) {
      playersById[player.getDataValue('id')?.toString()] = player
    }
  }
  alarms.each { Map alarm ->
    String alarmId = alarm.ID?.toString()
    String roomUuid = alarm.RoomUUID?.toString()
    if(!alarmId || !roomUuid) { return }
    String dni = "${app.id}${ALARM_SWITCH_DNI_MARKER}${householdId}-${alarmId}"
    keep.add(dni)
    ChildDeviceWrapper child = getChildDevice(dni)
    if(child == null) {
      try { child = addChildDevice('dwinks', 'Sonos Advanced Alarm Switch', dni,
        [name: 'Sonos Alarm', label: "Sonos Alarm: ${roomUuid} ${alarm.StartLocalTime ?: ''}", isComponent: true]) }
      catch(Exception e) { logWarn("Could not create Sonos alarm child ${alarmId}: ${e.message}"); return }
      subscribeAlarmChild(child)
    }
    ChildDeviceWrapper roomPlayer = playersById[roomUuid]
    child.updateDataValue('householdId', householdId)
    child.updateDataValue('alarmId', alarmId)
    child.updateDataValue('roomUuid', roomUuid)
    child.updateDataValue('playerDni', roomPlayer?.deviceNetworkId ?: '')
    child.updateDataValue('deviceIp', getSonosDeviceIp(roomPlayer) ?: '')
    child.updateDataValue('alarmData', JsonOutput.toJson(alarm))
    child.updateDataValue('parentAppId', app.id.toString())
    Map<String, Object> alarmAttributes = [
      'switch': alarm.Enabled?.toString() == '1' ? 'on' : 'off',
      alarmTime: alarm.StartLocalTime?.toString() ?: '',
      alarmVolume: alarm.Volume?.toString()?.toInteger() ?: 0,
      recurrence: alarm.Recurrence?.toString() ?: '',
      room: roomPlayer?.label ?: roomUuid,
      duration: alarm.Duration?.toString() ?: '',
      alarmSource: alarm.ProgramURI?.toString() ?: '',
      playMode: alarm.PlayMode?.toString() ?: '',
      alarmRunning: getRunningAlarmId(householdId) == alarmId ? 'true' : 'false'
    ]
    if(alarm.containsKey('IncludeLinkedZones')) {
      String linkedZones = alarm.IncludeLinkedZones?.toString()?.toLowerCase(Locale.ROOT)
      alarmAttributes.includeGroupedRooms = linkedZones in ['1', 'true'] ? 'true' : 'false'
    }
    sendChildAttributeEvents(child, alarmAttributes)
    child.setLabel("Sonos Alarm: ${roomPlayer?.label ?: roomUuid} ${alarm.StartLocalTime ?: ''}")
  }
  getChildDevices().findAll { ChildDeviceWrapper child -> child.getDeviceNetworkId()?.contains(ALARM_SWITCH_DNI_MARKER) && child.getDeviceNetworkId()?.contains("${ALARM_SWITCH_DNI_MARKER}${householdId}-") && !keep.contains(child.getDeviceNetworkId()) }
    .each { ChildDeviceWrapper child -> deleteChildDevice(child.getDeviceNetworkId()) }
}

void createSonosAlarm(String householdId, Map alarm) {
  ChildDeviceWrapper player = getCurrentPlayerDevices().find { ChildDeviceWrapper candidate ->
    candidate.getDataValue('householdId')?.toString() == householdId
  }
  String host = getSonosLocalUpnpHost(player)
  if(!host) { logWarn("Cannot create Sonos alarm in ${householdId}: no local player endpoint"); return }
  List<String> required = ['StartLocalTime','Duration','Recurrence','Enabled','RoomUUID','ProgramURI','ProgramMetaData','PlayMode','Volume','IncludeLinkedZones']
  if(required.any { String key -> alarm[key] == null }) { logWarn('Cannot create Sonos alarm: one or more required settings are missing'); return }
  if(!isValidSonosRecurrence(alarm.Recurrence?.toString()) || !(alarm.PlayMode in ['NORMAL','REPEAT_ALL','SHUFFLE_NOREPEAT','SHUFFLE'])) {
    logWarn('Cannot create Sonos alarm: recurrence or play mode is invalid'); return
  }
  Integer volume = alarm.Volume.toString().toInteger()
  if(volume < 0 || volume > 100 || !isValidLocalTime(alarm.StartLocalTime?.toString()) || !isValidSonosDuration(alarm.Duration?.toString())) {
    logWarn('Cannot create Sonos alarm: time, duration, or volume is invalid'); return
  }
  Map params = [uri: "http://${host}${SONOS_ALARM_CONTROL_URL}", contentType: 'text/xml', requestContentType: 'text/xml',
    headers: [SOAPAction: "${SONOS_ALARM_SERVICE_TYPE}#CreateAlarm"], body: sonosAlarmSoapBody('CreateAlarm', alarm), timeout: 10]
  asynchttpPost('sonosAlarmCreateCallback', params, [householdId: householdId, playerDni: player.deviceNetworkId])
}

void createSonosAlarmFromCatalogSource(String householdId, String sourceType, String sourceId, Map alarm) {
  ChildDeviceWrapper player = getCurrentPlayerDevices().find { ChildDeviceWrapper candidate ->
    candidate.getDataValue('householdId')?.toString() == householdId
  }
  if(player == null) { logWarn("Cannot create alarm from ${sourceType}: no player is available for household ${householdId}"); return }
  Map<String, LinkedHashMap> catalog = sourceType == 'favorite' ? player.getFavoritesMap() : player.getPlaylistsMap()
  Map entry = catalog?.values()?.find { Map candidate -> candidate?.get('id')?.toString() == sourceId }
  Map details = entry?.details instanceof Map ? (Map)entry.details : [:]
  Map resource = details?.resource instanceof Map ? (Map)details.resource : [:]
  Map resourceId = resource?.id instanceof Map ? (Map)resource.id : [:]
  String programUri = (resource?.uri ?: resource?.resourceUri ?: details?.programURI ?: details?.ProgramURI ?: details?.uri ?: details?.resourceUri)?.toString()
  String metadataValue = (resource?.metadata instanceof String ? resource.metadata : null) ?: (resource?.metaData instanceof String ? resource.metaData : null) ?: (details?.programMetadata ?: details?.ProgramMetaData ?: details?.metadata ?: details?.metaData)?.toString()
  String sourceTitle = (entry?.name ?: details?.name ?: sourceId).toString()
  if(!programUri && sourceType == 'favorite' && resourceId?.objectId && resourceId?.serviceId) {
    String serviceId = resourceId.serviceId.toString()
    String accountId = resourceId.accountId?.toString() ?: 'sn_0'
    String serialNumber = accountId.replaceFirst('^sn_', '')
    String objectId = resourceId.objectId.toString()
    programUri = "x-rincon-cpcontainer:${objectId}?sid=${serviceId}&flags=8300&sn=${serialNumber}"
    String contentId = escapeSonosXml(objectId)
    String serviceMetadataId = "SA_RINCON${escapeSonosXml(serviceId)}_X_#Svc${escapeSonosXml(serviceId)}-0-Token"
    metadataValue = "<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:r=\"urn:schemas-rinconnetworks-com:metadata-1-0/\" xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\"><item id=\"${contentId}\" restricted=\"true\"><dc:title>${escapeSonosXml(sourceTitle)}</dc:title><upnp:class>object.container.playlistContainer</upnp:class><desc id=\"cdudn\" nameSpace=\"urn:schemas-rinconnetworks-com:metadata-1-0/\">${serviceMetadataId}</desc></item></DIDL-Lite>"
  } else if(!programUri && sourceType == 'playlist') {
    String contentId = "0006206c${sourceId}"
    programUri = "x-rincon-cpcontainer:${contentId}?sid=0&flags=0&sn=0"
    metadataValue = "<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:r=\"urn:schemas-rinconnetworks-com:metadata-1-0/\" xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\"><item id=\"${contentId}\" restricted=\"true\"><dc:title>${escapeSonosXml(sourceTitle)}</dc:title><upnp:class>object.container.playlistContainer</upnp:class><desc id=\"cdudn\" nameSpace=\"urn:schemas-rinconnetworks-com:metadata-1-0/\">RINCON_AssociatedZPUDN</desc></item></DIDL-Lite>"
  }
  String programMetadata = metadataValue ?: ''
  if(!programUri) {
    logWarn("Cannot create alarm from ${sourceType} '${sourceTitle}': Sonos catalog data has no playable resource URI; refresh favorites/playlists and try again")
    return
  }
  Map alarmData = new LinkedHashMap(alarm ?: [:])
  alarmData.ProgramURI = programUri
  alarmData.ProgramMetaData = programMetadata
  logDebug("Creating Sonos alarm from ${sourceType} '${sourceTitle}'")
  createSonosAlarm(householdId, alarmData)
}

void sonosAlarmCreateCallback(AsyncResponse response, Map data) {
  if(response == null || response.hasError() || response.status != 200) {
    logWarn("Sonos alarm creation failed for ${data?.householdId}: HTTP ${response?.status} ${response?.getErrorMessage()}")
    return
  }
  refreshSonosAlarmsDeferred([householdId: data?.householdId, playerDni: data?.playerDni])
}

void destroySonosAlarm(String householdId, String alarmId, String roomUuid) {
  ChildDeviceWrapper player = getCurrentPlayerDevices().find { ChildDeviceWrapper candidate ->
    candidate.getDataValue('householdId')?.toString() == householdId && candidate.getDataValue('id')?.toString() == roomUuid
  }
  if(player == null) { logWarn("Cannot delete Sonos alarm ${alarmId}: room player ${roomUuid} was not found"); return }
  String host = getSonosLocalUpnpHost(player)
  if(!host) { logWarn("Cannot delete Sonos alarm ${alarmId}: room player ${roomUuid} has no device IP"); return }
  Map params = [uri: "http://${host}${SONOS_ALARM_CONTROL_URL}", contentType: 'text/xml', requestContentType: 'text/xml',
    headers: [SOAPAction: "${SONOS_ALARM_SERVICE_TYPE}#DestroyAlarm"], body: sonosAlarmSoapBody('DestroyAlarm', [ID: alarmId]), timeout: 10]
  asynchttpPost('sonosAlarmDestroyCallback', params, [householdId: householdId, playerDni: player.deviceNetworkId])
}

void sonosAlarmDestroyCallback(AsyncResponse response, Map data) {
  if(response == null || response.hasError() || response.status != 200) {
    logWarn("Sonos alarm deletion failed for ${data?.householdId}: HTTP ${response?.status} ${response?.getErrorMessage()}")
    return
  }
  refreshSonosAlarmsDeferred([householdId: data?.householdId, playerDni: data?.playerDni])
}

void updateSonosAlarm(String dni, Map changes) {
  ChildDeviceWrapper child = getChildDevice(dni)
  Map alarm = [:]
  try { alarm = (Map)getSharedJsonSlurper().parseText(child?.getDataValue('alarmData')?.toString() ?: '{}') }
  catch(Exception e) { logWarn("Cannot update Sonos alarm ${dni}: cached alarm data is invalid"); return }
  String host = getSonosLocalUpnpHost(child)
  if(!host) { logWarn("Cannot update Sonos alarm ${dni}: its room player is unavailable"); return }
  alarm.putAll(changes)
  alarm.ID = child.getDataValue('alarmId')?.toString()
  ChildDeviceWrapper targetPlayer = null
  if(changes.RoomUUID) {
    targetPlayer = getCurrentPlayerDevices().find { ChildDeviceWrapper candidate ->
      candidate.getDataValue('id')?.toString() == changes.RoomUUID.toString() &&
        candidate.getDataValue('householdId')?.toString() == child.getDataValue('householdId')?.toString()
    }
    if(targetPlayer == null) { logWarn("Cannot move alarm ${alarm.ID} to unknown household player ${changes.RoomUUID}"); return }
  }
  Map bodyValues = [:]
  ['ID','StartLocalTime','Duration','Recurrence','RoomUUID','ProgramURI','ProgramMetaData','PlayMode','Volume','IncludeLinkedZones','Enabled'].each { String key ->
    if(alarm.containsKey(key)) { bodyValues[key] = alarm[key] }
  }
  List<String> updateFields = ['ID','StartLocalTime','Duration','Recurrence','RoomUUID','ProgramURI','ProgramMetaData','PlayMode','Volume','IncludeLinkedZones','Enabled']
  if(updateFields.any { String key -> bodyValues[key] == null }) {
    logWarn("Cannot update Sonos alarm ${alarm.ID}: required alarm settings are missing from the cached record")
    return
  }
  String requestHost = getSonosLocalUpnpHost(targetPlayer) ?: host
  Map params = [uri: "http://${requestHost}${SONOS_ALARM_CONTROL_URL}", contentType: 'text/xml', requestContentType: 'text/xml',
    headers: [SOAPAction: "${SONOS_ALARM_SERVICE_TYPE}#UpdateAlarm"], body: sonosAlarmSoapBody('UpdateAlarm', bodyValues), timeout: 10]
  asynchttpPost('sonosAlarmUpdateCallback', params, [householdId: child.getDataValue('householdId')?.toString(), playerDni: targetPlayer?.deviceNetworkId ?: child.getDataValue('playerDni')?.toString(), alarmDni: dni])
}

void sonosAlarmUpdateCallback(AsyncResponse response, Map data) {
  if(response == null || response.hasError() || response.status != 200) {
    logWarn("Sonos alarm update failed for ${data?.alarmDni}: HTTP ${response?.status} ${response?.getErrorMessage()}")
    return
  }
  String householdId = data?.householdId?.toString()
  ChildDeviceWrapper player = data?.playerDni ? getChildDevice(data.playerDni.toString()) : null
  if(householdId && player) { runIn(1, 'refreshSonosAlarmsDeferred', [data: [householdId: householdId, playerDni: player.deviceNetworkId]]) }
}

void refreshSonosAlarmsDeferred(Map data) {
  ChildDeviceWrapper player = data?.playerDni ? getChildDevice(data.playerDni.toString()) : null
  if(player) { refreshSonosAlarms(data.householdId.toString(), player) }
}

void setSonosAlarmEnabled(String dni, Boolean enabled) { updateSonosAlarm(dni, [Enabled: enabled ? '1' : '0']) }
Boolean isValidLocalTime(String value) {
  if(!value) { return false }
  try {
    LocalTime.parse(value, DateTimeFormatter.ofPattern('HH:mm:ss'))
    return true
  } catch(Exception ignored) {
    return false
  }
}
Boolean isValidSonosDuration(String value) {
  if(!value || !(value ==~ /\d{2}:\d{2}:\d{2}/)) { return false }
  List<Integer> parts = value.split(':').collect { String part -> Integer.parseInt(part) }
  if(parts[1] > 59 || parts[2] > 59) { return false }
  try {
    Duration.ofHours(parts[0]).plusMinutes(parts[1]).plusSeconds(parts[2])
    return true
  } catch(Exception ignored) {
    return false
  }
}
void setSonosAlarmTime(String dni, String time) {
  if(!isValidLocalTime(time)) { logWarn("Ignoring invalid alarm time ${time}"); return }
  updateSonosAlarm(dni, [StartLocalTime: time])
}
void setSonosAlarmVolume(String dni, Integer volume) {
  if(volume == null || volume < 0 || volume > 100) { logWarn("Ignoring invalid alarm volume ${volume}"); return }
  updateSonosAlarm(dni, [Volume: volume.toString()])
}
void setSonosAlarmRecurrence(String dni, String recurrence) {
  if(!isValidSonosRecurrence(recurrence)) { logWarn("Ignoring invalid alarm recurrence ${recurrence}"); return }
  updateSonosAlarm(dni, [Recurrence: recurrence])
}
void setSonosAlarmDuration(String dni, String duration) {
  if(!isValidSonosDuration(duration)) { logWarn("Ignoring invalid alarm duration ${duration}"); return }
  updateSonosAlarm(dni, [Duration: duration])
}
void setSonosAlarmRoom(String dni, String playerId) {
  if(!playerId) { return }
  updateSonosAlarm(dni, [RoomUUID: playerId])
}
void setSonosAlarmSource(String dni, String programUri, String programMetadata) {
  if(!programUri) { logWarn('Ignoring alarm source update without a program URI'); return }
  updateSonosAlarm(dni, [ProgramURI: programUri, ProgramMetaData: programMetadata ?: ''])
}
void setSonosAlarmPlayMode(String dni, String playMode) {
  if(!(playMode in ['NORMAL', 'REPEAT_ALL', 'SHUFFLE_NOREPEAT', 'SHUFFLE'])) { logWarn("Ignoring invalid alarm play mode ${playMode}"); return }
  updateSonosAlarm(dni, [PlayMode: playMode])
}
void setSonosAlarmIncludeGroupedRooms(String dni, Boolean include) {
  updateSonosAlarm(dni, [IncludeLinkedZones: include ? '1' : '0'])
}

// =============================================================================
// End Alarm management
// =============================================================================

void refreshTTSVoiceCache() {
  logDebug('Refreshing TTS voice cache for all devices...')
  try {
    List<String> voiceNames = getTTSVoices().collect { it.name }.sort()
    if(!voiceNames || voiceNames.size() == 0) {
      logWarn('getTTSVoices() returned empty list, skipping cache refresh')
      return
    }
    String requestId = UUID.randomUUID().toString()
    state.ttsVoiceRefreshRequestId = requestId
    asynchttpGet('refreshTTSVoiceCacheCallback', [
      uri: 'http://127.0.0.1:8080/hub/details/json?reloadAccounts=false',
      contentType: 'application/json', requestContentType: 'application/json', timeout: 10
    ], [requestId: requestId, voiceNames: voiceNames])
  } catch(Exception e) {
    logError("Error refreshing TTS voice cache: ${e.message}")
  }
}

void refreshTTSVoiceCacheCallback(AsyncResponse response, Map data) {
  if(!data?.requestId || data.requestId != state.ttsVoiceRefreshRequestId) { return }
  state.remove('ttsVoiceRefreshRequestId')
  String defaultVoice = 'Matthew'
  try {
    if(response != null && !response.hasError() && response.status == 200) {
      Object json = response.getJson()
      if(json instanceof Map && ((Map)json).ttsCurrent) { defaultVoice = ((Map)json).ttsCurrent.toString() }
    } else {
      logWarn('Could not retrieve current TTS voice from hub')
    }
  } catch(Exception e) {
    logWarn("Could not retrieve current TTS voice from hub: ${e.message}")
  }
  List<String> voiceNames = data.voiceNames instanceof List ? (List<String>)data.voiceNames : []
  for(ChildDeviceWrapper cd : getCurrentPlayerDevices()) {
    try { cd.updateTTSVoiceCache(voiceNames, defaultVoice) }
    catch (Exception e) { logDebug("Failed to update TTS cache for ${cd.label}: ${e.message}") }
  }
  for(ChildDeviceWrapper cd : getCurrentGroupDevices()) {
    try { cd.updateTTSVoiceCache(voiceNames, defaultVoice) }
    catch (Exception e) { logDebug("Failed to update TTS cache for ${cd.label}: ${e.message}") }
  }
  logDebug("TTS voice cache refreshed: ${voiceNames.size()} voices, default: ${defaultVoice}")
}

// =============================================================================
// End Initialize() and Configure()
// =============================================================================



// =============================================================================
// Create Child Devices
// =============================================================================
void createGroupDevices() {
  // Group definitions are owned by the discovery child app. Existing group
  // devices persist their coordinator and follower IDs in device data values.
  refreshGroupDeviceCoordinators()
}

void upsertGroupDevice(String groupName, Map definition) {
  String name = groupName?.trim()
  String coordinatorId = definition?.groupCoordinatorId?.toString()
  List<String> followerIds = normalizeGroupPlayerIds(definition?.playerIds)
  if(!name || !coordinatorId || followerIds.isEmpty()) { return }
  String dni = "${app.id}-SonosGroupDevice-${name}"
  DeviceWrapper device = app.getChildDevice(dni)
  if(device == null) {
    try {
      device = app.addChildDevice('dwinks', 'Sonos Advanced Group', dni,
          [name: 'Sonos Group', label: "Sonos Group: ${name}"])
    } catch(UnknownDeviceTypeException e) {
      logError("Sonos Advanced Group driver not found: ${e.message}")
      return
    }
  }
  if(device == null) { return }
  device.updateDataValue('groupCoordinatorId', coordinatorId)
  refreshGroupDeviceCoordinators()
  device.updateDataValue('playerIds', followerIds.join(','))
  ChildDeviceWrapper coordinator = getCurrentPlayerDevices().find { ChildDeviceWrapper player ->
    player.getDataValue('id')?.toString() == coordinatorId
  }
  String householdId = coordinator?.getDataValue('householdId')?.toString()
  if(householdId) { device.updateDataValue('householdId', householdId) }
  device.setLabel("Sonos Group: ${name}")
}

/** Set up child event subscriptions used by player and alarm request paths. */
void subscribeToGroupCommandRequests() {
  Integer subscribedPlayers = 0
  for(ChildDeviceWrapper child : app.getChildDevices()) {
    String dni = child.getDeviceNetworkId()?.toString()
    if(dni?.contains(ALARM_MANAGER_DNI_MARKER) || dni?.contains(ALARM_SWITCH_DNI_MARKER)) {
      unsubscribe(child, ALARM_REQUEST_ATTRIBUTE, 'alarmRequestHandler')
      subscribe(child, ALARM_REQUEST_ATTRIBUTE, 'alarmRequestHandler')
    }
  }
  for(ChildDeviceWrapper playerDevice : getCurrentPlayerDevices()) {
    unsubscribe(playerDevice, 'sonosPlayerAppRequest', 'playerAppRequestHandler')
    // Clip status now arrives through putAudioClipStatus; drop the subscription earlier versions left on the hub.
    unsubscribe(playerDevice, 'audioClipStatus', 'audioClipStatusHandler')
    unsubscribe(playerDevice, 'groupCoordinatorId', 'topologyAttributeHandler')
    unsubscribe(playerDevice, 'groupMemberCount', 'topologyAttributeHandler')
    unsubscribe(playerDevice, 'isGroupCoordinator', 'topologyAttributeHandler')
    unsubscribe(playerDevice, 'groupPlayerIds', 'topologyAttributeHandler')
    subscribe(playerDevice, 'groupCoordinatorId', 'topologyAttributeHandler')
    subscribe(playerDevice, 'groupMemberCount', 'topologyAttributeHandler')
    subscribe(playerDevice, 'isGroupCoordinator', 'topologyAttributeHandler')
    subscribe(playerDevice, 'groupPlayerIds', 'topologyAttributeHandler')
    // ZGT household topology arrives through parent.setZgtPayload(); no Current State publication or subscription
    subscribedPlayers++
  }
  logDebug("Child request subscriptions configured; players=${subscribedPlayers}")
}

/** Publish per-command announcement mode preferences; drivers read playback attributes when each command runs. */
void refreshPlayerAnnouncementPolicySnapshots(Boolean force = false) {
  if(isPlayerStartupMode()) { return }
  List<ChildDeviceWrapper> players = getCurrentPlayerDevices()
  Map<String, String> policySettings = buildAnnouncementCommandModesMap()
  String encodedModes = JsonOutput.toJson(policySettings)
  Map<String, String> previousSettings = state[ANNOUNCEMENT_POLICY_SETTINGS_STATE_KEY] instanceof Map
      ? (Map<String, String>)state[ANNOUNCEMENT_POLICY_SETTINGS_STATE_KEY] : null
  Boolean missingPolicy = false
  for(ChildDeviceWrapper player : players) {
    if(player.getDataValue('announcementCommandModes')?.toString() != encodedModes) {
      missingPolicy = true
      break
    }
  }
  if(force || previousSettings != policySettings || missingPolicy) {
    for(ChildDeviceWrapper player : players) { refreshPlayerAnnouncementPolicySnapshot(player, encodedModes) }
    state[ANNOUNCEMENT_POLICY_SETTINGS_STATE_KEY] = policySettings
  }
}

void refreshPlayerAnnouncementPolicySnapshot(ChildDeviceWrapper player, String encodedModes = null) {
  if(isPlayerStartupMode()) { return }
  if(!player?.getDeviceNetworkId() || !player.getDataValue('id')) { return }
  String payload = encodedModes ?: JsonOutput.toJson(buildAnnouncementCommandModesMap())
  updatePlayerPolicySnapshotValue(player, 'announcementCommandModes', payload)
}







void updatePlayerPolicySnapshotValue(ChildDeviceWrapper player, String key, Object value) {
  String normalized = value.toString()
  if(player.getDataValue(key)?.toString() != normalized) { player.updateDataValue(key, normalized) }
}

void finalizeProvisionedPlayerCreation(Map data) {
  runIn(1, 'subscribeToGroupCommandRequests')
}

// Device data keys whose change means the player must reconnect to its speaker.
@Field static final List<String> PLAYER_ENDPOINT_DATA_KEYS = ['id', 'deviceIp', 'upnpPort'].asImmutable()
// Device data keys that describe the player's secondaries; a change only needs its child devices reconciled.
@Field static final List<String> PLAYER_MEMBERSHIP_DATA_KEYS =
    ['secondaryIds', 'secondaryDeviceIps', 'rightChannelId', 'rightChannelDeviceIp'].asImmutable()
@Field static final Integer ENDPOINT_SCAN_COOLDOWN_SECONDS = 60
@Field static final Integer ENDPOINT_SCAN_WINDOW_SECONDS = 12

/**
 * Everything the driver needs at its first initialization, as device data. Returns the values to set and the
 * keys that must not exist (for example a stereo companion the speaker no longer has).
 */
Map buildPlayerDeviceData(Map playerInfo, Map<String, Map> secondaryInfoByDni) {
  Map<String, String> values = [:]
  playerInfo.each { Object key, Object value ->
    if(key != null && value != null) { values[key.toString()] = value.toString() }
  }
  String rincon = playerInfo.id?.toString()
  List<Map> secondaries = secondaryInfoByDni.values().findAll { Object raw ->
    raw instanceof Map && ((Map)raw).primaryDeviceId?.toString() == rincon
  } as List<Map>
  Map<String, String> addresses = [:]
  secondaries.each { Map secondary ->
    if(secondary.id) { addresses[secondary.id.toString()] = secondary.deviceIp?.toString() }
  }
  List<String> remove = []
  if(addresses) {
    values.secondaryDeviceIps = serializeCompanionAddresses(addresses)
    values.secondaryIds = addresses.keySet().join(',')
  } else {
    remove.addAll(['secondaryDeviceIps', 'secondaryIds'])
  }
  Map stereoCompanion = selectStereoCompanionSecondary(secondaries)
  if(stereoCompanion != null) {
    values.rightChannelId = stereoCompanion.id.toString()
    values.rightChannelDeviceIp = stereoCompanion.deviceIp.toString()
  } else {
    remove.addAll(['rightChannelId', 'rightChannelDeviceIp'])
  }
  return [values: values, remove: remove]
}

@Field static final String HAS_BATTERY_DEVICE_DATA_KEY = 'hasBattery'
@Field static final Integer BATTERY_PROBE_TIMEOUT_SECONDS = 3

/**
 * Read whether a speaker runs on a battery from its local UPnP status page. Returns null when the speaker cannot
 * be reached, so an unknown value is never recorded as mains power. Runs from scheduled app work only.
 */
Boolean probePlayerHasBattery(String deviceIp, String upnpPort) {
  if(!deviceIp) { return null }
  String port = upnpPort ?: '1400'
  Boolean hasBattery = null
  try {
    httpGet([uri: "http://${deviceIp}:${port}/status/batterystatus".toString(), timeout: BATTERY_PROBE_TIMEOUT_SECONDS]) { resp ->
      if(resp.status == 200) { hasBattery = hasBatteryStatusData(resp.data) }
    }
  } catch(Exception e) {
    logDebug("Could not read battery status from ${deviceIp}: ${e.message}")
  }
  return hasBattery
}

/** True when the battery status page reports a numeric level. */
Boolean hasBatteryStatusData(Object responseData) {
  if(responseData == null) { return false }
  GPathResult root
  if(responseData instanceof String) {
    try { root = new XmlSlurper().parseText(responseData.toString()) }
    catch(Exception e) { return false }
  } else if(responseData instanceof GPathResult) {
    root = (GPathResult)responseData
  } else {
    return false
  }
  GPathResult batteryStatus = (GPathResult)root.children().find { GPathResult node -> node.name() == 'LocalBatteryStatus' }
  if(batteryStatus == null) { return false }
  return batteryStatus.children().any { GPathResult node ->
    if(node.name() != 'Data') { return false }
    try {
      Integer level = node.text()?.trim()?.toInteger()
      return level != null && level >= 0 && level <= 100
    } catch(Exception ignored) {
      return false
    }
  }
}

/** Create or update one player. New devices and endpoint changes enter the paced startup sequencer. */
Boolean provisionPlayerDevice(String dni, Map playerInfo, Map<String, Map> secondaryInfoByDni) {
  if(!dni || !(playerInfo instanceof Map)) { return false }
  Map desired = buildPlayerDeviceData(playerInfo, secondaryInfoByDni)
  Map<String, String> values = (Map<String, String>)desired.values
  List<String> missing = ['id', 'deviceIp'].findAll { String key -> !values[key] }
  if(missing) {
    logError("Cannot provision ${dni}; missing ${missing.join(', ')}")
    return false
  }
  Boolean created = false
  ChildDeviceWrapper cd = app.getChildDevice(dni)
  // ZGT eligibility comes from hasBattery, so it is known before the player exists or is first elected.
  if(cd == null || !cd.getDataValue(HAS_BATTERY_DEVICE_DATA_KEY)) {
    Boolean hasBattery = probePlayerHasBattery(values.deviceIp, values.upnpPort)
    if(hasBattery != null) { values[HAS_BATTERY_DEVICE_DATA_KEY] = hasBattery.toString() }
  }
  if(cd == null) {
    try {
      // The hub calls the driver's installed() before addChildDevice returns, and that initialization connects
      // to the speaker and builds the player's child devices from its data. Supply all of it at creation.
      cd = addChildDevice('dwinks', 'Sonos Advanced Player', dni,
          [name: 'Sonos Advanced Player', label: "Sonos Advanced - ${playerInfo.name}", data: values])
      created = cd != null
    } catch(UnknownDeviceTypeException e) {
      logError("Sonos Advanced Player driver not found: ${e.message}")
    } catch(Exception e) {
      logError("Failed to create device for ${dni}: ${e.message}")
      cd = app.getChildDevice(dni)
      created = cd != null
    }
  } else {
    applyProvisionedPlayerData(cd, desired)
  }
  if(created) { enqueuePlayerStartupRequest(dni, 'newPlayer') }
  if(cd) { refreshPlayerAnnouncementPolicySnapshot(cd) }
  refreshGroupDeviceCoordinators()
  return created
}

/**
 * Bring an existing player's data up to date. The driver is told only when something it acts on changed, so
 * saving an unchanged selection does not reconnect any speaker.
 */
void applyProvisionedPlayerData(ChildDeviceWrapper cd, Map desired) {
  Map<String, String> values = (Map<String, String>)desired.values
  Set<String> changed = new LinkedHashSet<String>()
  synchronized(appLock('endpointWatchdog')) {
    values.each { String key, String value ->
      String current = cd.getDataValue(key)
      if(current != value) {
        cd.updateDataValue(key, value)
        // Recording the implicit default port does not change the endpoint.
        if(!(key == 'upnpPort' && current == null && value == '1400')) { changed.add(key) }
      }
    }
    ((List<String>)desired.remove).each { String key ->
      if(cd.getDataValue(key) != null) {
        cd.removeDataValue(key)
        changed.add(key)
      }
    }
  }
  notifyPlayerDataChanged(cd, changed)
}

void notifyPlayerDataChanged(ChildDeviceWrapper cd, Set<String> changed) {
  if(changed.any { String key -> PLAYER_ENDPOINT_DATA_KEYS.contains(key) }) {
    cd.provisioningDataChanged(true)
    enqueuePlayerStartupRequest(cd.getDeviceNetworkId()?.toString(), 'endpointChanged')
  } else if(changed.any { String key -> PLAYER_MEMBERSHIP_DATA_KEYS.contains(key) }) {
    cd.provisioningDataChanged(false)
  }
}

// IP changes use the same restart path as provisioning, but only write verified endpoint fields.
Map<String, String> companionAddresses(ChildDeviceWrapper player) {
  List<String> ids = splitTokens(player.getDataValue('secondaryIds'), ',')
  String raw = player.getDataValue('secondaryDeviceIps')
  List<String> ips = raw == null ? [] : raw.split(',', -1).toList()
  Map<String, String> addresses = [:]
  ids.eachWithIndex { String id, Integer index ->
    addresses[id] = index < ips.size() ? ips[index] ?: null : null
  }
  return addresses
}

String serializeCompanionAddresses(Map<String, String> addresses) {
  return addresses.values().collect { String address -> address ?: '' }.join(',')
}

Map<String, List<ChildDeviceWrapper>> endpointOwners() {
  Map<String, List<ChildDeviceWrapper>> owners = [:]
  for(ChildDeviceWrapper player : getCurrentPlayerDevices()) {
    for(String id : ([player.getDataValue('id')] + splitTokens(player.getDataValue('secondaryIds'), ',')).findAll().unique()) {
      if(!owners.containsKey(id)) { owners[id] = [] }
      owners[id].add(player)
    }
  }
  return owners
}

void observePlayerEndpoints(List<Map> candidates, String source = 'topology') {
  if(!candidates) { return }
  Map<String, List<ChildDeviceWrapper>> installed = endpointOwners()
  for(Map candidate : candidates) {
    String id = candidate.id?.toString()
    List<ChildDeviceWrapper> players = installed[id]
    if(!players) { logTrace("Endpoint ${source}: ignoring uninstalled ${id}"); continue }
    String ip = candidate.ip?.toString()
    String port = candidate.port?.toString()
    if(candidate.location && id ==~ /RINCON_[0-9A-Fa-f]{12}\d{5}/) {
      ip = watchdogUriHost(candidate.location.toString())
      port = id.substring(19).toInteger().toString()
    }
    for(ChildDeviceWrapper player : players) { probePlayerEndpoint(player, id, ip, port, source) }
  }
}

String watchdogUriHost(String url) {
  try {
    return url ? new URI(url).host : null
  } catch(URISyntaxException ignored) {
    return null
  }
}

void probePlayerEndpoint(ChildDeviceWrapper player, String rincon, String ip, String port, String source, Boolean checkStored = false) {
  String host = endpointUrlHost(ip)
  if(!(rincon ==~ /RINCON_[0-9A-Fa-f]{12}\d{5}/) || !host ||
      !(port ==~ /\d{1,5}/) || port.toInteger() < 1 || port.toInteger() > 65535) {
    logDebug("Endpoint ${source}: ignoring invalid candidate ${rincon} at ${ip}:${port}")
    return
  }
  String oldIp = player.getDataValue('deviceIp')
  Boolean companion = player.getDataValue('id') != rincon
  String oldPort = companion ? port : (player.getDataValue('upnpPort') ?: '1400')
  if(companion) {
    Map<String, String> addresses = companionAddresses(player)
    if(!addresses.containsKey(rincon)) { return }
    oldIp = addresses[rincon]
  }
  String dni = player.getDeviceNetworkId()
  String context = "${source} ${rincon} owner=${dni} ${oldIp}:${oldPort} -> ${ip}:${port}"
  if(!checkStored && endpointUrlHost(oldIp) == host && oldPort == port) { logTrace("Endpoint unchanged: ${context}"); return }
  String key = checkStored ? "storedEndpoint:${dni}:${rincon}".toString() : "endpointProbe:${dni}:${rincon}:${host}:${port}".toString()
  Map probe = [key: key, dni: dni, id: rincon, ip: ip, port: port, oldIp: oldIp, oldPort: oldPort,
      context: context, companion: companion, checkStored: checkStored, token: UUID.randomUUID().toString(), started: now()]
  synchronized(appLock('endpointWatchdog')) {
    Map previous = appMemory().get(key) as Map
    if(previous?.ip == ip && previous.port == port && previous.oldIp == oldIp && previous.oldPort == oldPort &&
        now() - (previous.started as Long) < (checkStored ? 60000L : 10000L)) {
      logDebug("Endpoint probe rate-limited: ${context}")
      return
    }
    appMemory().put(key, probe)
    if(!checkStored) {
      setEndpointCheck(probe, 'verifying')
      scheduleDiscoveryEndpointRefresh()
    }
  }
  logDebug("Endpoint identity probe: ${context}, token=${probe.token}")
  try {
    asynchttpGet(checkStored ? 'storedEndpointProbeCallback' : 'playerEndpointProbeCallback',
        [uri: "http://${host}:${port}/xml/device_description.xml".toString(), timeout: 3, followRedirects: false], probe)
  } catch(Exception e) {
    logDebug("Endpoint probe could not be dispatched: ${context}, ${e.message}")
    // Keep the same completion path without writing a child from the caller's execution.
    runInMillis(1, 'endpointProbeDispatchFailed', [data: probe, overwrite: false])
  }
}

void endpointProbeDispatchFailed(Map probe) {
  if(probe.checkStored) {
    storedEndpointProbeCallback(null, probe)
  } else {
    playerEndpointProbeCallback(null, probe)
  }
}

void storedEndpointProbeCallback(AsyncResponse response, Map probe) {
  String identity = endpointResponseIdentity(response)
  logDebug("Stored endpoint probe: ${probe.context}, HTTP ${response?.status}, UDN=${identity}")
  synchronized(appLock('endpointWatchdog')) {
    Map active = appMemory().get(probe.key) as Map
    if(active?.token != probe.token || active.finished) { return }
    active.finished = true
    ChildDeviceWrapper player = getChildDevice(probe.dni as String)
    if(!player || player.getDataValue('id') != probe.id || player.getDataValue('deviceIp') != probe.oldIp ||
        (player.getDataValue('upnpPort') ?: '1400') != probe.oldPort) { return }
  }
  if(identity != "uuid:${probe.id}") { requestEndpointDiscovery(probe) }
}

String endpointUrlHost(String ip) {
  if(ip ==~ /(?:\d{1,3}\.){3}\d{1,3}/) {
    return ip.tokenize('.').every { String octet -> octet.toInteger() <= 255 } ? ip : null
  }
  if(!ip?.contains(':')) { return null }
  String literal = ip.startsWith('[') ? ip : "[${ip}]".toString()
  return watchdogUriHost("http://${literal}") == literal ? literal : null
}

void playerEndpointProbeCallback(AsyncResponse response, Map probe) {
  String identity = endpointResponseIdentity(response)
  Boolean verified = identity == "uuid:${probe.id}"
  String oldHost = endpointUrlHost(probe.oldIp as String)
  String newHost = endpointUrlHost(probe.ip as String)
  if(verified && oldHost && oldHost.contains(':') != newHost.contains(':')) {
    logDebug("Verified alternate address family; checking current endpoint first: ${probe.context}")
    try {
      asynchttpGet('currentEndpointPreferenceCallback',
          [uri: "http://${oldHost}:${probe.oldPort}/xml/device_description.xml".toString(), timeout: 3, followRedirects: false], probe)
    } catch(Exception e) {
      logDebug("Could not dispatch current endpoint check: ${probe.context}: ${e.message}")
      finishEndpointProbe(probe, 'keepCurrent', 'alternate verified; current endpoint check could not be dispatched')
    }
    return
  }
  finishEndpointProbe(probe, verified ? 'verified' : 'failed', "HTTP ${response?.status} UDN=${identity}")
}

void currentEndpointPreferenceCallback(AsyncResponse response, Map probe) {
  String identity = endpointResponseIdentity(response)
  Boolean keepCurrent = identity == "uuid:${probe.id}"
  finishEndpointProbe(probe, keepCurrent ? 'keepCurrent' : 'verified', "current endpoint HTTP ${response?.status} UDN=${identity}; keep=${keepCurrent}")
}

String endpointResponseIdentity(AsyncResponse response) {
  if(response?.status != 200 || response.hasError()) {
    return null
  }
  try {
    GPathResult description = new XmlSlurper().parseText(response.getData())
    GPathResult rootDevice = description.children().find { GPathResult node -> xmlLocalName(node) == 'device' } as GPathResult
    GPathResult identity = rootDevice?.children()?.find { GPathResult node -> xmlLocalName(node) == 'UDN' } as GPathResult
    return identity?.text()?.trim()
  } catch(Exception e) {
    logDebug("Invalid endpoint description: ${e.message}")
    return null
  }
}

/**
 * Redraw the Discovery speaker table when an identity check starts or finishes. Latest-wins: the table reads the
 * current check results from app memory, so one pending refresh covers any number of checks.
 */
void scheduleDiscoveryEndpointRefresh() {
  runInMillis(1, 'refreshDiscoveryEndpointChecks', [overwrite: true])
}

void refreshDiscoveryEndpointChecks() {
  InstalledAppWrapper discoveryChild = (getChildApps() as List<InstalledAppWrapper>)?.find { InstalledAppWrapper candidate ->
    candidate.getName() == 'Sonos Advanced Controller - Discovery & Management'
  }
  if(discoveryChild == null) { logDebug('No Discovery app to refresh after an endpoint check'); return }
  logDebug('Refreshing the Discovery speaker table after an endpoint check')
  try {
    discoveryChild.endpointChecksChanged()
  } catch(Exception e) {
    logWarn("Could not refresh the Discovery speaker table: ${e.message}")
  }
}

void setEndpointCheck(Map probe, String status) {
  String key = "endpointCheck:${probe.dni}:${probe.id}".toString()
  Map current = appMemory().get(key) as Map
  if(status == 'verifying' || status == 'verified' || current?.token == probe.token) {
    appMemory().put(key, [ip: probe.ip, status: status, at: now(), token: probe.token])
  }
}

void finishEndpointProbe(Map probe, String outcome, String result) {
  ChildDeviceWrapper player = getChildDevice(probe.dni as String)
  Map<String, String> values = [:]
  logDebug("Endpoint probe result: ${probe.context}, token=${probe.token}, ${result}, outcome=${outcome}")
  Boolean refreshTable = false
  try {
    synchronized(appLock('endpointWatchdog')) {
      Map active = appMemory().get(probe.key) as Map
      if(active?.token != probe.token || active.finished) { logDebug("Ignoring superseded endpoint result: ${probe.context}"); return }
      if(outcome == 'keepCurrent') {
        String retainedKey = "retainedEndpoint:${probe.dni}:${probe.id}".toString()
        String previousKey = appMemory().put(retainedKey, probe.key) as String
        if(previousKey && previousKey != probe.key) {
          Map previous = appMemory().get(previousKey) as Map
          if(previous?.finished) { appMemory().remove(previousKey) }
        }
        active.finished = true
      } else {
        appMemory().remove(probe.key)
      }
      if(outcome == 'failed') { setEndpointCheck(probe, 'failed') }
      refreshTable = true
      if(!player || outcome != 'verified') { return }
      if(probe.companion) {
        Map<String, String> addresses = companionAddresses(player)
        if(!addresses.containsKey(probe.id) || addresses[probe.id] != probe.oldIp) {
          logDebug("Ignoring stale companion endpoint: ${probe.context}")
          return
        }
        addresses[probe.id] = probe.ip.toString()
        values.secondaryDeviceIps = serializeCompanionAddresses(addresses)
        if(player.getDataValue('rightChannelId') == probe.id) { values.rightChannelDeviceIp = probe.ip.toString() }
      } else {
        if(player.getDataValue('id') != probe.id || player.getDataValue('deviceIp') != probe.oldIp ||
            (player.getDataValue('upnpPort') ?: '1400') != probe.oldPort) {
          logDebug("Ignoring stale player endpoint: ${probe.context}")
          return
        }
        values = [deviceIp: probe.ip, upnpPort: probe.port]
      }
      // Serialize list edits for satellites on the same owner. Call its driver only after unlocking.
      values.each { String key, String value -> player.updateDataValue(key, value) }
      if(values) { setEndpointCheck(probe, 'verified') }
    }
  } finally {
    // Scheduled after the address is written, so the redrawn table cannot show the old address as verified.
    if(refreshTable) {
      synchronized(appLock('endpointWatchdog')) {
        String key = "endpointCheck:${probe.dni}:${probe.id}".toString()
        Map displayed = appMemory().get(key) as Map
        if(displayed?.token == probe.token && displayed.status == 'verifying') { appMemory().remove(key) }
      }
      scheduleDiscoveryEndpointRefresh()
    }
  }
  if(values) {
    logInfo("Sonos endpoint repaired: ${probe.context}")
    logDebug("Updated ${values.keySet()} for ${probe.dni}; ${probe.companion ? 'reconciling companions' : 'restarting player'}")
    notifyPlayerDataChanged(player, values.keySet())
  }
}

void reportPlayerEndpointFailure(String dni, String host, String reason) {
  ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
  String stored = player?.getDataValue('deviceIp')
  if(!player || !endpointUrlHost(host) || endpointUrlHost(stored) != endpointUrlHost(host)) {
    logDebug("Ignoring endpoint failure for ${dni} at ${host}; stored address is ${player?.getDataValue('deviceIp')}: ${reason}")
    return
  }
  logDebug("Endpoint failure reported for ${dni} (${player.getDataValue('id')}) at ${host}: ${reason}; checking stored identity")
  probePlayerEndpoint(player, player.getDataValue('id'), stored, player.getDataValue('upnpPort') ?: '1400', reason, true)
}

void requestEndpointDiscovery(Map probe) {
  synchronized(appLock('endpointWatchdog')) {
    Map targets = appMemory().get('endpointRecoveryTargets') as Map ?: [:]
    targets[probe.dni] = [dni: probe.dni, id: probe.id, ip: probe.oldIp, port: probe.oldPort]
    appMemory().put('endpointRecoveryTargets', targets)
    if(appMemory().get('endpointScanReserved') == true) { return }
    Integer delay = endpointScanCooldownSeconds()
    if(delay > 0) {
      runIn(delay, 'retryEndpointDiscovery', [overwrite: true])
      return
    }
    appMemory().put('endpointScanReserved', true)
  }
  runInMillis(1, 'startEndpointDiscovery', [overwrite: true])
}

Integer endpointScanCooldownSeconds() {
  Long startedAt = appMemory().get('endpointScanWindow') as Long
  Long remaining = startedAt == null ? 0L : ENDPOINT_SCAN_COOLDOWN_SECONDS * 1000L - (now() - startedAt)
  return remaining > 0L ? ((remaining + 999L).intdiv(1000L) as Integer) : 0
}

void retryEndpointDiscovery() {
  synchronized(appLock('endpointWatchdog')) {
    if(appMemory().get('endpointScanReserved') == true) { return }
    Integer delay = endpointScanCooldownSeconds()
    if(delay > 0) {
      runIn(delay, 'retryEndpointDiscovery', [overwrite: true])
      return
    }
    Map targets = appMemory().remove('endpointRecoveryTargets') as Map
    if(!targets) { return }
    if(!targets.values().any { Map target ->
      ChildDeviceWrapper player = getChildDevice(target.dni.toString())
      return player?.getDataValue('id') == target.id && player.getDataValue('deviceIp') == target.ip &&
          (player.getDataValue('upnpPort') ?: '1400') == target.port
    }) { return }
    appMemory().put('endpointScanWindow', now())
  }
  logDebug('Retrying SSDP for unresolved speaker addresses')
  listenForEndpointDiscovery()
}

void startEndpointDiscovery() {
  synchronized(appLock('endpointWatchdog')) {
    appMemory().remove('endpointScanReserved')
    appMemory().put('endpointScanWindow', now())
    runIn(endpointScanCooldownSeconds(), 'retryEndpointDiscovery', [overwrite: true])
  }
  listenForEndpointDiscovery()
}

void listenForEndpointDiscovery() {
  logDebug("Starting ${ENDPOINT_SCAN_WINDOW_SECONDS}-second endpoint SSDP scan")
  unsubscribe('endpointSsdpEvent')
  runIn(ENDPOINT_SCAN_WINDOW_SECONDS, 'stopEndpointDiscovery', [overwrite: true])
  subscribe(location, 'ssdpTerm.upnp:rootdevice', 'endpointSsdpEvent')
  subscribe(location, 'ssdpTerm.urn:schemas-upnp-org:device:ZonePlayer:1', 'endpointSsdpEvent')
  sendHubCommand(new hubitat.device.HubAction('lan discovery upnp:rootdevice', hubitat.device.Protocol.LAN))
  sendHubCommand(new hubitat.device.HubAction('lan discovery ssdp:all', hubitat.device.Protocol.LAN))
}

void stopEndpointDiscovery() { unsubscribe('endpointSsdpEvent'); logDebug('Endpoint SSDP scan closed') }

void endpointSsdpEvent(Event event) {
  Long started = appMemory().get('endpointScanWindow') as Long
  if(started == null || now() - started >= ENDPOINT_SCAN_WINDOW_SECONDS * 1000L) { logDebug('Ignoring SSDP outside endpoint scan window'); return }
  processEndpointSsdpReply(parseLanMessage(event?.description))
}

void processEndpointSsdpReply(Map parsed) {
  String usn = (parsed?.ssdpUSN ?: parsed?.headers?.USN ?: parsed?.headers?.usn)?.toString()
  java.util.regex.Matcher identity = (usn ?: '') =~ /(?i)^uuid:(RINCON_[0-9a-f]{12}\d{5})(?:::|$)/
  if(!identity.find() || !(parsed?.networkAddress?.toString() ==~ /[0-9A-Fa-f]{8}/)) { return }
  String rincon = identity.group(1).toUpperCase(Locale.ROOT)
  String ip = convertHexToIP(parsed.networkAddress as String)
  // A host may advertise only its root zone; verify each installed zone on that same MAC at its own port.
  String macPrefix = rincon.substring(0, 19)
  logDebug("Endpoint SSDP reply: ${usn} at ${ip}")
  endpointOwners().each { String id, List<ChildDeviceWrapper> players ->
    if(id.startsWith(macPrefix) && id ==~ /RINCON_[0-9A-Fa-f]{12}\d{5}/) {
      players.each { ChildDeviceWrapper child -> probePlayerEndpoint(child, id, ip, id.substring(19).toInteger().toString(), 'SSDP') }
    }
  }
}

void removeOrphans() {
  // Group removal is explicit from the discovery child app. The coordination
  // parent does not infer deletion from missing table settings.
  refreshGroupDeviceCoordinators()
}
// =============================================================================
// End Create Child Devices
// =============================================================================



/**
 * Discovery tags each secondary from household topology: a stereo-pair partner is an invisible member
 * sharing its primary's channel map, while subs and surrounds are satellites. Returns the single
 * stereo-pair secondary (the pair's right channel), or null when none or ambiguous.
 */
@CompileStatic
static Map selectStereoCompanionSecondary(List<Map> secondaries) {
  if(secondaries == null) { return null }
  List<Map> matches = secondaries.findAll { Map secondary ->
    secondary?.get('zoneKind')?.toString() == 'stereoPair' && secondary.get('id') && secondary.get('deviceIp')
  }
  return matches.size() == 1 ? matches[0] : null
}

/** Split using the same character-delimiter and empty-token rules as Groovy tokenize(). */
List<String> splitTokens(String value, String delimiters) {
  if(value == null || value.isEmpty()) { return [] }
  String[] parts = StringUtils.split(value, delimiters)
  return parts == null ? [] : parts.toList()
}

// =============================================================================
// Helper methods
// =============================================================================

String processServerSideRender(Map event) {
  if(event?.name == 'newUiUpdateNotice') {
    return renderNewUiUpdateNoticeMarkup()
  }
  return ''
}

String displayCustomSettings() {
  return "<span class='ssr-app-state-${app.id}-newUiSettings'>${renderCustomSettingsMarkup()}</span>"
}

String updateSettingsDisclosureInstaller() {
  return "<style>.sonos-update-settings-disclosure{box-sizing:border-box;border:1px solid var(--surface-border,#d8dde5);border-radius:12px;background:var(--surface-card,#fff);box-shadow:0 2px 8px rgba(25,35,55,.06);margin:10px 0 16px;overflow:hidden}.sonos-update-settings-disclosure>summary{align-items:center;background:var(--surface-b,#f7f8fa);color:var(--text-color,#30343b);cursor:pointer;display:flex;font-size:16px;font-weight:650;justify-content:space-between;list-style:none;padding:14px 18px}.sonos-update-settings-disclosure>summary::-webkit-details-marker{display:none}.sonos-update-settings-disclosure>summary:after{content:'+';font-size:20px;line-height:1}.sonos-update-settings-disclosure[open]>summary:after{content:'−'}.sonos-update-settings-disclosure>.mdl-grid{box-shadow:none!important;margin:0!important;padding:12px 18px!important;width:100%!important}.sonos-update-settings-disclosure input.mdl-textfield__input,.sonos-update-settings-disclosure input:not([type='hidden']):not([type='checkbox']):not([type='radio']),.sonos-update-settings-disclosure select{background:var(--surface-a,#fff)!important;border:1px solid var(--surface-border,#c8cdd5)!important;border-radius:8px!important;box-sizing:border-box!important;color:var(--text-color,#30343b)!important;font:inherit!important;min-height:42px;padding:9px 12px!important;width:100%!important;box-shadow:none!important}.sonos-update-settings-disclosure input:focus,.sonos-update-settings-disclosure select:focus{border-color:#4054b2!important;box-shadow:0 0 0 3px rgba(64,84,178,.16)!important;outline:none!important}.sonos-update-settings-disclosure .mdl-button:not(.mdl-button--icon),.sonos-update-settings-disclosure button:not(.mdl-button--icon){background:#4054b2!important;border:1px solid #4054b2!important;border-radius:8px!important;box-shadow:none!important;color:#fff!important;cursor:pointer;font:inherit!important;font-weight:600!important;letter-spacing:normal!important;min-height:40px;padding:9px 16px!important;text-transform:none!important}.sonos-update-settings-disclosure .mdl-button:not(.mdl-button--icon):hover,.sonos-update-settings-disclosure button:not(.mdl-button--icon):hover{background:#34479e!important;border-color:#34479e!important}.sonos-update-settings-disclosure .mdl-button:focus-visible,.sonos-update-settings-disclosure button:focus-visible{outline:2px solid #1a77c9!important;outline-offset:2px}@media(max-width:640px){.sonos-update-settings-disclosure>summary{padding:12px 14px}.sonos-update-settings-disclosure>.mdl-grid{padding:10px 12px!important}}</style><script>(function(){function wrapUpdateSettings(){var input=document.querySelector(\"[name='settings[hubSecurityUsername]']\");var content=input&&input.closest('.mdl-shadow--2dp.mdl-grid');if(!content||content.dataset.nativeDisclosureWrapped==='true'){return}var host=content.parentElement;if(!host){return}var details=document.createElement('details');details.className='sonos-update-settings-disclosure';var summary=document.createElement('summary');summary.textContent='Update settings and maintenance';details.appendChild(summary);host.insertBefore(details,content);details.appendChild(content);content.dataset.nativeDisclosureWrapped='true';content.style.display='none';details.addEventListener('toggle',function(){content.style.display=details.open?'grid':'none'});var oldHeader=host.querySelector('.app-ui-navigation-control');if(oldHeader){oldHeader.remove()}}if(document.readyState==='loading'){document.addEventListener('DOMContentLoaded',wrapUpdateSettings,{once:true})}setTimeout(wrapUpdateSettings,0)})();</script>"
}

String updateSettingsDisclosureControlsStyle() {
  return "<style>.sonos-update-settings-disclosure button.app-password-toggle:not(.mdl-button--icon){align-items:center!important;background:transparent!important;border:0!important;box-shadow:none!important;color:#68707c!important;display:inline-flex!important;height:40px!important;justify-content:center!important;min-height:40px!important;padding:0!important;width:40px!important}.sonos-update-settings-disclosure button.app-password-toggle:not(.mdl-button--icon):hover{background:#eef2ff!important;border-radius:8px!important}</style>"
}

String displayNewUiUpdateNotice() {
  return "<span class='ssr-app-state-${app.id}-newUiUpdateNotice'>${renderNewUiUpdateNoticeMarkup()}</span>"
}

String renderNewUiUpdateNoticeMarkup() {
  if(state.updateAvailable != true) { return '' }
  String currentVersion = state.installedAppVersion?.toString() ?: getCurrentVersion()
  String latestVersion = escapeNewUiHtml(state.latestVersion?.toString() ?: 'Unknown')
  String safeCurrentVersion = escapeNewUiHtml(currentVersion)
  String releaseDateValue = state.latestReleaseDate?.toString()
  if(!releaseDateValue || releaseDateValue == 'Unknown') {
    releaseDateValue = state.latestManifest?.dateReleased?.toString() ?: state.latestManifest?.releaseDate?.toString() ?: 'Unknown'
  }
  String releaseDate = escapeNewUiHtml(releaseDateValue)
  String releaseUrl = escapeNewUiHtml(state.latestReleaseUrl?.toString() ?: '#')
  String installButton = buttonLink('btnInstallUpdate', 'Install update', '#FFFFFF', '', 'Install update', '15px')
  String dismissButton = buttonLink('btnDismissUpdate', 'Dismiss', '#30343B', '', 'Dismiss', '15px')
  return "<style>.sonos-update-card{border:1px solid #e3b341;border-radius:10px;padding:16px 18px;margin:10px 0 18px;background:var(--surface-card,#fffdf6);color:var(--text-color,#30343b);box-shadow:0 2px 8px rgba(50,45,20,.06)}.sonos-update-header{display:flex;align-items:center;gap:9px;color:#8a5b00;font-weight:650;font-size:1.12em;margin-bottom:10px}.sonos-update-icon{display:inline-flex;align-items:center;justify-content:center;width:25px;height:25px;border-radius:50%;background:#fff1c2}.sonos-update-version{font-weight:650;font-size:1.05em;margin-bottom:4px}.sonos-update-meta{color:var(--text-color-secondary,#666)}.sonos-update-link{display:inline-block;margin-top:10px}</style>" +
    "<style>.sonos-update-actions{display:flex;flex-wrap:wrap;gap:10px;margin-top:14px}.sonos-update-actions .form-group,.sonos-update-actions input[type='hidden']{display:none!important}.sonos-update-actions .submitOnChange,.sonos-update-actions a{box-sizing:border-box!important;display:inline-block!important;padding:8px 14px!important;border:1px solid var(--surface-border,#c8c8c8)!important;border-radius:7px!important;background:var(--surface-b,#f7f7f7)!important;color:#30343b!important;cursor:pointer!important;font-size:15px!important;font-weight:600!important;line-height:1.4!important;text-decoration:none!important;box-shadow:none!important}.sonos-update-actions .sonos-update-action-primary .submitOnChange,.sonos-update-actions .sonos-update-action-primary a{background:#4054b2!important;border-color:#4054b2!important;color:#fff!important}.sonos-update-actions .submitOnChange:hover,.sonos-update-actions a:hover{filter:brightness(.97)}.sonos-update-actions .submitOnChange:focus-visible,.sonos-update-actions a:focus-visible{outline:2px solid #1a77c9;outline-offset:2px}</style>" +
    "<div class='sonos-update-card'><div class='sonos-update-header'><span class='sonos-update-icon' aria-hidden='true'>⚠</span>Update available</div>" +
    "<div class='sonos-update-version'>Version ${latestVersion} is available</div>" +
    "<div class='sonos-update-meta'>Current version: ${safeCurrentVersion}<br/>Released: ${releaseDate}</div>" +
    "<a class='sonos-update-link' href='${releaseUrl}' target='_blank' rel='noopener noreferrer'>View release notes</a>" +
    "<div class='sonos-update-actions'><div class='sonos-update-action-primary'>${installButton}</div><div class='sonos-update-action-secondary'>${dismissButton}</div></div></div>"
}

String renderCustomSettingsMarkup() {
  StringBuilder html = new StringBuilder()
  html.append("<style>\
    .new-ui-device-card,.new-ui-groups-card,.new-ui-group-editor-card,.sonos-setting-card,.sonos-update-card,.sonos-update-settings-disclosure{border:1px solid var(--surface-border,#d8d8d8)!important;border-radius:7px!important;box-shadow:none!important}\
    .new-ui-device-card,.new-ui-groups-card,.new-ui-group-editor-card,.sonos-setting-card{background:var(--surface-card,#fff)!important}\
    .new-ui-device-toolbar,.new-ui-group-toolbar,#new-ui-speaker-table thead,#new-ui-speaker-table th,#new-ui-group-table thead,#new-ui-group-table th,#new-ui-speaker-table .new-ui-table-toolbar-cell,#new-ui-group-table .new-ui-group-table-toolbar-cell{background:var(--surface-card,#fff)!important}\
    #new-ui-speaker-table .new-ui-table-toolbar-cell{padding:0!important}\
    .new-ui-device-toolbar,.new-ui-group-toolbar{padding:12px 14px!important}\
    .new-ui-group-toolbar-title{font-size:16px!important;font-weight:700!important}\
    .sonos-setting-card{border-radius:7px!important;padding:12px 14px!important}\
    .sonos-setting-title{font-size:15px!important;font-weight:700!important}\
    .sonos-setting-description{font-size:13px!important;line-height:1.45}\
    .sonos-update-card{background:var(--surface-card,#fffdf6)!important;color:var(--text-color,#30343b)!important;padding:14px 16px!important}\
    .sonos-update-settings-disclosure>summary{background:var(--surface-card,#fff)!important}\
    .new-ui-group-editor-heading{font-size:16px!important;font-weight:700!important}\
    @media(max-width:640px){.sonos-setting-card{padding:11px 12px!important}.new-ui-device-toolbar,.new-ui-group-toolbar{padding:10px 12px!important}}\
  </style>")
  html.append("<style>.sonos-settings{display:grid;grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:12px;margin:0 0 18px}.sonos-setting-card{border:1px solid var(--surface-border,#ddd);border-radius:10px;padding:14px 16px;background:var(--surface-card,#fff);color:var(--text-color,#30343b)}.sonos-setting-row{display:flex;align-items:center;justify-content:space-between;gap:16px}.sonos-setting-title{font-weight:600}.sonos-setting-description{color:var(--text-color-secondary,#666);font-size:.92em;margin-top:6px}.sonos-switch{position:relative;display:inline-block;flex:0 0 39px;width:39px;height:14px;border-radius:7px;transition:background-color .2s}.sonos-switch-knob{position:absolute;top:-3.5px;width:21px;height:21px;border-radius:50%;transition:left .2s,background-color .2s;box-shadow:0 3px 1px -2px rgba(0,0,0,.2),0 2px 2px rgba(0,0,0,.14),0 1px 5px rgba(0,0,0,.12)}.sonos-switch:focus-visible{outline:2px solid #1a77c9;outline-offset:4px}.sonos-custom-select{position:relative;margin-top:10px}.sonos-custom-select summary{list-style:none;cursor:pointer;padding:9px 34px 9px 10px;border:1px solid var(--surface-border,#bbb);border-radius:6px;background:var(--surface-card,#fff);color:var(--text-color,#30343b);position:relative}.sonos-custom-select summary::-webkit-details-marker{display:none}.sonos-custom-select summary:after{content:'⌄';position:absolute;right:12px;top:7px;font-size:18px}.sonos-custom-select[open] summary{border-radius:6px 6px 0 0}.sonos-select-options{width:100%;border-collapse:collapse;border:1px solid var(--surface-border,#bbb);border-top:0;background:var(--surface-card,#fff);color:var(--text-color,#30343b);display:block;max-height:260px;overflow:auto}.sonos-select-options tbody{display:block}.sonos-select-options tr{display:table;width:100%;table-layout:fixed}.sonos-select-options td{padding:0}.sonos-select-option{padding:9px 10px;cursor:pointer}.sonos-select-option:hover,.sonos-select-option:focus{background:var(--surface-b,#eef2ff);outline:none}.sonos-select-option-selected{font-weight:600;color:var(--primary-color,#3347a9)}.sonos-setting-warning{grid-column:1/-1;border-left:4px solid #e0a000;background:#fff8e1;padding:10px 12px;color:#5b4500}</style>")
  html.append("<div class='sonos-settings'>")
  html.append(renderCustomSettingCard('enableAlarmManagement', 'Sonos Alarm Manager', 'Create one household-level alarm manager device.'))
  html.append(renderCustomSettingCard('enableAlarmSwitches', 'Sonos alarm switches', 'Create a switch device for each alarm found on the Sonos household.'))
  html.append(renderCustomSettingCard('autoCheckUpdates', 'Check for updates automatically', 'Schedule checks for new app releases.'))
  html.append(renderCustomSettingCard('autoInstallUpdates', 'Install updates automatically', 'Install available updates using the schedule below.'))
  Map<String, String> retentionOptions = [
    '1': '1 minute', '3': '3 minutes', '5': '5 minutes', '10': '10 minutes',
    '15': '15 minutes', '30': '30 minutes', '60': '1 hour', '120': '2 hours',
    '180': '3 hours', '240': '4 hours', '360': '6 hours', '720': '12 hours',
    '1440': '24 hours', 'unlimited': 'Unlimited'
  ]
  Map<String, String> announcementOptions = [
    'automatic': 'Automatic',
    'alwaysNonInterrupting': 'Always non-interrupting',
    'alwaysCoordinatorStream': 'Always standard stream'
  ]
  html.append(renderCustomSelectCard('maximumTtsRetention', 'Maximum TTS retention', 'Maximum time a queued TTS message can wait before it is sent.', retentionOptions, '60'))
  ANNOUNCEMENT_COMMAND_SPECS.each { Map<String, String> spec ->
    String defaultMode = getAnnouncementModeForCommand(spec.command, spec.legacy == 'highPriorityAnnouncementMode')
    html.append(renderCustomSelectCard(spec.setting, spec.label, spec.description, announcementOptions, defaultMode))
  }
  html.append(renderCustomSettingCard('queueChimeSeparatelyFromTTS', 'Queue chime separately from TTS for better sync', 'Coordinate the chime release across group members, then prepare and release the TTS clips together.'))
  if(getAppPreference('queueChimeSeparatelyFromTTS', false) == true || getAppPreference('queueChimeSeparatelyFromTTS', false)?.toString() == 'true') {
    html.append("<div class='sonos-setting-warning'><b>Warning:</b> This may cause a slight delay between chime and TTS start.</div>")
  }
  html.append(renderCustomSettingCard('suppressChimeOnSuccessiveTTS', 'Suppress chime on successive TTS messages', 'Skip a chime when another TTS announcement is active or already waiting in the group queue.'))
  html.append('</div>')
  return html.toString()
}

String renderCustomSettingCard(String settingName, String title, String description) {
  Boolean enabled = settings[settingName] == true || settings[settingName]?.toString() == 'true'
  String value = enabled ? 'false' : 'true'
  String checked = enabled ? 'true' : 'false'
  String action = "newUiSetting|${settingName}|${value}"
  String safeTitle = escapeNewUiHtml(title)
  String safeDescription = escapeNewUiHtml(description)
  String switchColor = enabled ? 'rgba(63, 81, 181, .5)' : 'rgba(0, 0, 0, .38)'
  String knobColor = enabled ? '#3f51b5' : '#b0b0b0'
  String knobPosition = enabled ? '20px' : '-1px'
  return "<div class='sonos-setting-card'><div class='sonos-setting-row'><div><div class='sonos-setting-title'>${safeTitle}</div><div class='sonos-setting-description'>${safeDescription}</div></div><div class='form-group'><input type='hidden' name='${action}.type' value='button'></div><div style='display:inline-block'><div class='submitOnChange sonos-switch' role='switch' aria-checked='${checked}' aria-label='${safeTitle}' title='${enabled ? 'On' : 'Off'}' onclick='buttonClick(this)' style='background:${switchColor};cursor:pointer'><span class='sonos-switch-knob' style='left:${knobPosition};background:${knobColor}'></span></div></div><input type='hidden' name='settings[${action}]' value=''></div></div>"
}

String renderCustomSelectCard(String settingName, String title, String description, Map<String, String> options, String defaultValue) {
  String selectedValue = settings[settingName]?.toString() ?: defaultValue
  if(!options.containsKey(selectedValue)) { selectedValue = defaultValue }
  StringBuilder html = new StringBuilder()
  html.append("<div class='sonos-setting-card'><div class='sonos-setting-title'>${escapeNewUiHtml(title)}</div><div class='sonos-setting-description'>${escapeNewUiHtml(description)}</div>")
  html.append("<details class='sonos-custom-select'><summary aria-label='${escapeNewUiHtml(title)}'>${escapeNewUiHtml(options[selectedValue])}</summary><table class='sonos-select-options' role='listbox' aria-label='${escapeNewUiHtml(title)}'><tbody>")
  options.each { String optionValue, String optionLabel ->
    String action = "newUiSetting|${settingName}|${optionValue}"
    String selectedClass = optionValue == selectedValue ? ' sonos-select-option-selected' : ''
    String selectedMark = optionValue == selectedValue ? ' ✓' : ''
    html.append("<tr><td><div class='form-group'><input type='hidden' name='${action}.type' value='button'></div><div style='display:inline-block;width:100%'><div class='submitOnChange sonos-select-option${selectedClass}' role='button' tabindex='0' onclick='buttonClick(this)' onkeydown=\"if(event.key==='Enter'||event.key===' '){event.preventDefault();buttonClick(this)}\">${escapeNewUiHtml(optionLabel)}${selectedMark}</div></div><input type='hidden' name='settings[${action}]' value=''></td></tr>")
  }
  html.append('</tbody></table></details></div>')
  return html.toString()
}

void handleNewUiSettingChange(String buttonName) {
  List<String> parts = splitTokens(buttonName, '|')
  if(parts.size() != 3) {
    logWarn("Ignored malformed custom setting action '${buttonName}'")
    return
  }
  List<String> allowedSettings = ['enableAlarmManagement', 'enableAlarmSwitches', 'autoCheckUpdates', 'autoInstallUpdates', 'queueChimeSeparatelyFromTTS', 'suppressChimeOnSuccessiveTTS']
  String settingName = parts[1]
  String value = parts[2]
  List<String> enumSettings = (['maximumTtsRetention', 'groupAnnouncementMode', 'highPriorityAnnouncementMode', 'logLevel'] +
      ANNOUNCEMENT_MODE_SETTING_NAMES)
  if(settingName in enumSettings) {
    String requestedEnumValue = value
    Map<String, List<String>> allowedValues = [
      maximumTtsRetention: ['1', '3', '5', '10', '15', '30', '60', '120', '180', '240', '360', '720', '1440', 'unlimited'],
      groupAnnouncementMode: ANNOUNCEMENT_MODE_VALUES,
      highPriorityAnnouncementMode: ANNOUNCEMENT_MODE_VALUES,
      logLevel: ['diagnostic', 'trace', 'debug', 'info', 'warn', 'error', 'off']
    ]
    ANNOUNCEMENT_MODE_SETTING_NAMES.each { String key -> allowedValues[key] = ANNOUNCEMENT_MODE_VALUES }
    if(!(requestedEnumValue in allowedValues[settingName])) {
      logWarn("Ignored unsupported value '${requestedEnumValue}' for custom setting '${settingName}'")
      return
    }
    if(settings[settingName]?.toString() == requestedEnumValue) {
      logDebug("Ignoring duplicate custom setting '${settingName}'=${requestedEnumValue} (already applied)")
      return
    }
    logDebug("Applying custom setting '${settingName}'=${requestedEnumValue}")
    app.updateSetting(settingName, [type: 'enum', value: requestedEnumValue])
    settings[settingName] = requestedEnumValue
    if(settingName == 'logLevel') { applyLogLevelChange() }
    if(settingName in ['groupAnnouncementMode', 'highPriorityAnnouncementMode'] || settingName in ANNOUNCEMENT_MODE_SETTING_NAMES) {
      refreshPlayerAnnouncementPolicySnapshots()
    }
    app.sendEvent(name: 'newUiSettings', value: 'updated')
    return
  }
  if(!(settingName in allowedSettings)) {
    logWarn("Ignored unsupported custom setting '${settingName}'")
    return
  }
  if(!(value in ['true', 'false'])) {
    logWarn("Ignored unsupported boolean value '${value}' for custom setting '${settingName}'")
    return
  }
  if(settings[settingName]?.toString() == value) {
    logDebug("Ignoring duplicate custom setting '${settingName}'=${value} (already applied)")
    return
  }
  Boolean booleanValue = value == 'true'
  logDebug("Applying custom setting '${settingName}'=${booleanValue}")
  app.updateSetting(settingName, [type: 'bool', value: booleanValue])
  settings[settingName] = booleanValue
  if(settingName == 'enableAlarmManagement' || settingName == 'enableAlarmSwitches') {
    configureAlarmManagement()
  }
  if(settingName == 'autoCheckUpdates' || settingName == 'autoInstallUpdates') {
    scheduleUpdateCheck()
  }
  app.sendEvent(name: 'newUiSettings', value: 'updated')
}

/**
 * Wrapper for runIn() to allow calls from @CompileStatic methods.
 * The dynamic method lookup for runIn() is incompatible with static compilation.
 */
void scheduleMethod(Integer seconds, String methodName) {
  runIn(seconds, methodName)
}

@CompileStatic
String getDNIFromRincon(String rincon) {
  return splitTokens(rincon, '_')[1][0..-6]
}

/**
 * Build a Map of RINCON ID to ChildDeviceWrapper for O(1) lookups.
 * Single traversal of child devices instead of per-lookup traversal.
 */
Map<String, ChildDeviceWrapper> buildRinconMap() {
  Map<String, ChildDeviceWrapper> rinconMap = [:]
  app.getChildDevices().each { child ->
    String id = child.getDataValue('id')
    if(id) { rinconMap[id] = child }
  }
  return rinconMap
}

/**
 * Single-call RINCON lookup. Uses find() with early exit instead of
 * building a full player list then searching it.
 */
ChildDeviceWrapper getDeviceFromRincon(String rincon) {
  return app.getChildDevices().find { it.getDataValue('id') == rincon }
}

/** Resolve and validate a Line-In source among the managed player devices; an ambiguous name is rejected. */
String resolveLineInSourceRincon(ChildDeviceWrapper coordinator, String sourceIdentifier) {
  String identifier = sourceIdentifier?.trim()
  if(!identifier) {
    String capabilities = coordinator?.getDataValue('capabilities') as String
    if(!capabilities?.contains('LINE_IN')) {
      logWarn('Line-In is not supported on the selected player')
      return null
    }
    return coordinator.getDataValue('id') as String
  }

  List<ChildDeviceWrapper> players = getCurrentPlayerDevices()
  List<ChildDeviceWrapper> matches
  if(identifier.startsWith('RINCON_')) {
    matches = players.findAll { ChildDeviceWrapper child -> child.getDataValue('id') == identifier }
  } else if(identifier.matches('^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$')) {
    matches = players.findAll { ChildDeviceWrapper child -> child.getDataValue('deviceIp') == identifier }
  } else {
    String lowerIdentifier = identifier.toLowerCase(Locale.ROOT)
    // An exact name or label wins over a partial one, so "Kitchen" is not hijacked by "Kitchen Sub".
    matches = players.findAll { ChildDeviceWrapper child ->
      child.getDataValue('name')?.toString()?.toLowerCase(Locale.ROOT) == lowerIdentifier ||
          child.label?.toLowerCase(Locale.ROOT) == lowerIdentifier
    }
    if(matches.isEmpty()) {
      matches = players.findAll { ChildDeviceWrapper child ->
        child.getDataValue('name')?.toString()?.toLowerCase(Locale.ROOT)?.contains(lowerIdentifier) ||
            child.label?.toLowerCase(Locale.ROOT)?.contains(lowerIdentifier)
      }
    }
  }

  if(matches.size() > 1) {
    logWarn("Line-In source '${identifier}' is ambiguous; no Line-In source was selected")
    return null
  }
  ChildDeviceWrapper source = matches.isEmpty() ? null : matches[0]
  if(source == null) {
    logWarn("Cannot resolve Line-In source '${identifier}'")
    return null
  }
  String capabilities = source.getDataValue('capabilities') as String
  if(!capabilities?.contains('LINE_IN')) {
    logWarn("Source device '${source.getDataValue('name')}' does not have Line-In capability")
    return null
  }
  String rincon = source.getDataValue('id') as String
  if(!rincon?.startsWith('RINCON_')) {
    logWarn("Source device '${source.getDataValue('name')}' has no valid RINCON ID")
    return null
  }
  return rincon
}

/** Resolve the public add-player argument against managed primary-player devices. */
ChildDeviceWrapper resolvePlayerIdentifier(String identifier) {
  String value = identifier?.trim()
  if(!value) {
    logWarn('Cannot resolve an empty Sonos player identifier')
    return null
  }

  List<ChildDeviceWrapper> players = getCurrentPlayerDevices()
  String upperValue = value.toUpperCase()
  List<ChildDeviceWrapper> matches = players.findAll { ChildDeviceWrapper player ->
    player.getDataValue('id')?.toString()?.toUpperCase() == upperValue
  }
  if(!matches) {
    String normalizedMac = normalizePlayerMac(value)
    if(normalizedMac) {
      matches = players.findAll { ChildDeviceWrapper player ->
        normalizePlayerMac(player.getDeviceNetworkId()?.toString()) == normalizedMac
      }
    }
  }
  if(!matches) {
    String normalizedIp = normalizePlayerIp(value)
    if(normalizedIp) {
      matches = players.findAll { ChildDeviceWrapper player ->
        normalizePlayerIp(player.getDataValue('deviceIp')?.toString()) == normalizedIp ||
            normalizePlayerIp(getSonosLocalUpnpHost(player)?.toString()) == normalizedIp
      }
    }
  }
  if(!matches) {
    matches = players.findAll { ChildDeviceWrapper player ->
      player.getDataValue('name')?.toString()?.equalsIgnoreCase(value)
    }
  }

  if(matches.size() > 1) {
    logWarn("Player identifier '${value}' is ambiguous; no group membership was changed")
    return null
  }
  if(matches.isEmpty()) {
    logWarn("Could not resolve Sonos player identifier '${value}'")
    return null
  }
  return matches[0]
}

String normalizePlayerMac(String value) {
  if(!value) { return null }
  String normalized = value.replaceAll(/[^A-Fa-f0-9]/, '').toUpperCase()
  return normalized.size() == 12 ? normalized : null
}

String normalizePlayerIp(String value) {
  if(!value) { return null }
  String normalized = value.trim().replaceFirst(/^https?:\/\//, '')
  normalized = normalized.replaceFirst(/:\d+$/, '')
  return normalized
}

/** Add one player to the live group identified by its coordinator. */
void addPlayerToCoordinatorGroup(ChildDeviceWrapper coordinator, String playerIdentifier) {
  if(coordinator == null) {
    logWarn('Cannot add player because the Sonos group coordinator could not be resolved')
    return
  }
  ChildDeviceWrapper target = resolvePlayerIdentifier(playerIdentifier)
  if(target == null) { return }

  String coordinatorId = coordinator.getDataValue('id')?.toString()
  String targetId = target.getDataValue('id')?.toString()
  if(!coordinatorId || !targetId) {
    logWarn("Cannot add '${playerIdentifier}': coordinator or target has no RINCON ID")
    return
  }
  if(coordinatorId == targetId) {
    logDebug("${targetId} is already the requested coordinator; no group change needed")
    return
  }

  String coordinatorHousehold = coordinator.getDataValue('householdId')?.toString()
  String targetHousehold = target.getDataValue('householdId')?.toString()
  if(coordinatorHousehold && targetHousehold && coordinatorHousehold != targetHousehold) {
    logWarn("Cannot add '${playerIdentifier}': players belong to different Sonos households")
    return
  }

  String groupId = getGroupOperationChildValue(coordinator, 'groupId')?.toString()
  if(!groupId) {
    // Sonos represents a standalone player as a one-member group. If local
    // membership confirms that singleton, create the two-player group with
    // the current coordinator first. Never use this fallback for a coordinator
    // that may already lead a larger group.
    List<String> coordinatorMembers = splitTokens(getGroupOperationChildValue(coordinator, 'groupPlayerIds')?.toString(), ',')
    if(coordinatorMembers.size() == 1 && coordinatorMembers[0] == coordinatorId &&
        coordinator.currentValue('isGrouped', true) == 'off') {
      logDebug("Creating a group with ${coordinatorId} as coordinator and adding ${targetId}")
      coordinator.playerCreateGroupRequest(JsonOutput.toJson([args: [[coordinatorId, targetId]]]))
      return
    }
    coordinator.playerGetGroupsFull()
    logDebug("Cannot add '${playerIdentifier}' yet: requested a fresh group topology for ${coordinatorId}; retry after it updates")
    return
  }

  String targetGroupId = getGroupOperationChildValue(target, 'groupId')?.toString()
  List<String> coordinatorMembers = splitTokens(getGroupOperationChildValue(coordinator, 'groupPlayerIds')?.toString(), ',')
  if(targetGroupId == groupId || coordinatorMembers.contains(targetId)) {
    logDebug("${targetId} is already in group ${groupId}; no group change needed")
    return
  }

  logDebug("Adding ${targetId} to group ${groupId} through coordinator ${coordinatorId}")
  coordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[targetId], []]]))
}

/** Send the supplied child events once; event publication does not have a retry queue. */
void sendChildEvent(String dni, Map event) {
  if(!dni || !event?.name || !event.containsKey('value')) { return }
  ChildDeviceWrapper child = getChildDevice(dni)
  if(child == null) { return }
  sendChildAttributeEvents(child, [(event.name.toString()): event.value])
}

/** Emit attributes once from the app context. Hubitat suppresses unchanged values by default. */
void sendChildAttributeEvents(ChildDeviceWrapper child, Map<String, Object> attributes) {
  if(child == null || !(attributes instanceof Map)) { return }
  String dni = child.getDeviceNetworkId()?.toString()
  attributes.each { String name, Object rawValue ->
    if(!name || rawValue == null) { return }
    Map event = [name: name, value: rawValue]
    if(rawValue instanceof Map && ((Map)rawValue).containsKey('value')) {
      event.value = ((Map)rawValue).value
      if(((Map)rawValue).unit != null) { event.unit = ((Map)rawValue).unit }
    }
    emitChildEvent(dni, event)
  }
}

/** The app's only child-event emission point: its own sendEvent addressed by child DNI. */
Boolean emitChildEvent(String dni, Map event) {
  return emitChildEventResult(dni, event) == 'sent'
}

/**
 * 'sent', 'refused' (the hub is refusing this app's events for load) or 'failed'. A refused event is dropped:
 * retrying it only adds load while the hub is refusing, and the recovery after the hub settles replaces it.
 */
String emitChildEventResult(String dni, Map event) {
  try {
    sendEvent(dni, event)
    return 'sent'
  } catch(Exception e) {
    // The sandbox does not allow importing or inspecting the exception class, so match its text.
    if(e.toString().contains('LimitExceededException') || e.message?.contains('excessive hub load')) {
      warnHubLoadLimit(dni, event.name?.toString(), e.message)
      return 'refused'
    }
    logWarn("Could not emit ${event.name} to child ${dni}: ${e.message}")
    return 'failed'
  }
}

/** While the hub refuses events every send fails, so warn at most once per interval. */
void warnHubLoadLimit(String dni, String name, String message) {
  Long nowMs = now()
  Boolean scheduleRecovery = false
  Integer refused = (Integer)withMemoryMap(HUB_LOAD_WARNING_MEMORY_KEY) { Map<String, Object> marks ->
    marks.lastRefusedAt = nowMs
    if(marks.recoveryScheduled != true) {
      marks.recoveryScheduled = true
      scheduleRecovery = true
    }
    Integer count = ((marks.refused ?: 0) as Integer) + 1
    Long last = marks.lastWarnAt as Long
    if(last != null && nowMs - last < HUB_LOAD_WARNING_INTERVAL_MS) {
      marks.refused = count
      return null
    }
    marks.lastWarnAt = nowMs
    marks.refused = 0
    return count
  }
  if(refused != null) {
    logWarn("Hub is refusing events from this app; could not emit ${name} to child ${dni}: ${message} " +
        "(${refused} refused since the last warning)")
  }
  // One pending check per refusal episode; the check itself waits until refusals have stopped.
  if(scheduleRecovery) { runInMillis(HUB_LOAD_RECOVERY_QUIET_MS, 'hubLoadRecoveryCheck', [overwrite: true]) }
}

/** Milliseconds until a recovery may start: quiet since the last refusal and spaced from the last recovery. */
Long hubLoadRecoveryWaitMs(Map<String, Object> marks, Long nowMs) {
  Long quietAt = ((marks.lastRefusedAt ?: 0L) as Long) + HUB_LOAD_RECOVERY_QUIET_MS
  Long spacedAt = marks.lastRecoveryAt != null ? ((marks.lastRecoveryAt as Long) + HUB_LOAD_RECOVERY_MIN_INTERVAL_MS) : 0L
  return Math.max(0L, Math.max(quietAt, spacedAt) - nowMs)
}

/**
 * Runs while a refusal episode is pending. Waits until the hub has accepted events for HUB_LOAD_RECOVERY_QUIET_MS
 * and no startup session is running, then sets every player up again through the startup sequencer.
 */
void hubLoadRecoveryCheck() {
  Long waitMs = (Long)withMemoryMap(HUB_LOAD_WARNING_MEMORY_KEY) { Map<String, Object> marks ->
    marks.recoveryScheduled == true ? hubLoadRecoveryWaitMs(marks, now()) : null
  }
  if(waitMs == null) { return }
  if(waitMs > 0L) {
    runInMillis(waitMs, 'hubLoadRecoveryCheck', [overwrite: true])
    return
  }
  if(isPlayerStartupMode()) {
    runInMillis(HUB_LOAD_RECOVERY_BUSY_RETRY_MS, 'hubLoadRecoveryCheck', [overwrite: true])
    return
  }
  // A refusal can land between the read above and this claim; it moves the wait, so read it again.
  Long claimWaitMs = (Long)withMemoryMap(HUB_LOAD_WARNING_MEMORY_KEY) { Map<String, Object> marks ->
    if(marks.recoveryScheduled != true) { return null }
    Long remaining = hubLoadRecoveryWaitMs(marks, now())
    if(remaining > 0L) { return remaining }
    marks.recoveryScheduled = false
    marks.lastRecoveryAt = now()
    return 0L
  }
  if(claimWaitMs == null) { return }
  if(claimWaitMs > 0L) {
    runInMillis(claimWaitMs, 'hubLoadRecoveryCheck', [overwrite: true])
    return
  }
  startHubLoadRecovery()
}

/** Queue every enabled player for a paced full setup, which resends its complete state. */
void startHubLoadRecovery() {
  List<String> dnis = getCurrentPlayerDevices().findAll { ChildDeviceWrapper player -> !isPlayerDisabled(player) }
      .collect { ChildDeviceWrapper player -> player.getDeviceNetworkId()?.toString() }
      .findAll { String dni -> dni }
  if(dnis.isEmpty()) { return }
  logInfo("The hub has accepted this app's events for ${HUB_LOAD_RECOVERY_QUIET_MS.intdiv(60000L)} minutes; " +
      "setting up ${dnis.size()} players again, one at a time, to replace dropped updates")
  dnis.each { String dni -> enqueuePlayerStartupRequest(dni, HUB_LOAD_RECOVERY_REASON) }
}

/** Receive driver observations and make the app the only owner of player attributes. */
void playerAttributeUpdate(Map payload) {
  String playerDni = payload?.playerDni?.toString()
  Map incoming = payload?.attributes instanceof Map ? new LinkedHashMap((Map)payload.attributes) : [:]
  incoming.keySet().removeAll { Object name -> name?.toString() in SOAP_EVENT_OWNED_ATTRIBUTES }
  ChildDeviceWrapper player = playerDni ? getChildDevice(playerDni) : null
  if(player != null) {
    incoming.keySet().removeAll { Object name -> isPlayerAttributeDisabled(player, name?.toString()) }
  }
  incoming.keySet().removeAll { Object name -> incoming[name] == null }
  if(!playerDni || incoming.isEmpty()) { return }
  Set<String> accepted = namesPassingSequence(SEQUENCE_ACCEPTED_MEMORY_KEY, "${playerDni}:attr".toString(),
      incoming.keySet().collect { Object name -> name.toString() }, payload.epoch, payload.sequence, false)
  Map<String, Object> attributes = [:]
  accepted.each { String name -> attributes[name] = incoming[name] }
  if(attributes.isEmpty()) { return }
  runInMillis(1, 'applyPlayerAttributeUpdateCallback', [overwrite: false,
    data: [playerDni: playerDni, attributes: attributes, epoch: payload.epoch, sequence: payload.sequence]])
}

/** Apply a player's observed attributes from a new execution, skipping names a newer report already set. */
void applyPlayerAttributeUpdateCallback(Map data) {
  String playerDni = data?.playerDni?.toString()
  Map incoming = data?.attributes instanceof Map ? (Map)data.attributes : [:]
  if(!playerDni || incoming.isEmpty()) { return }
  // Claiming the sequence and writing the event happen under one per-player lock, so a callback that
  // claimed a name cannot pause and then emit its old value after a newer callback already emitted.
  synchronized(appLock("publish:${playerDni}".toString())) {
    Set<String> current = namesPassingSequence(SEQUENCE_APPLIED_MEMORY_KEY, "${playerDni}:attr".toString(),
        incoming.keySet().collect { Object name -> name.toString() }, data.epoch, data.sequence, true)
    Map<String, Object> attributes = [:]
    current.each { String name -> attributes[name] = incoming[name] }
    applyPlayerAttributeUpdate(playerDni, attributes)
  }
}

void applyPlayerAttributeUpdate(String playerDni, Map<String, Object> attributes) {
  ChildDeviceWrapper player = playerDni ? getChildDevice(playerDni) : null
  if(player == null || attributes == null || attributes.isEmpty()) { return }
  sendChildAttributeEvents(player, attributes)
}

/** Rebuild one player's topology from its current attribute values. A single
 * WebSocket update queues up to four attribute events; the last-processed
 * snapshot dedupes the burst so downstream work runs once per change. */
void topologyAttributeHandler(Event event) {
  countDiagnostic('topologyAttributeHandler')
  timedExecution('topologyAttributeHandler') {
    ChildDeviceWrapper player = resolveTopologyEventPlayer(event)
    if(player == null) { return }
    String playerDni = player.getDeviceNetworkId()?.toString()
    String coordinatorId = player.currentValue('groupCoordinatorId', true)?.toString()
    String groupPlayerIdsRaw = player.currentValue('groupPlayerIds', true)?.toString()
    List<String> playerIds = normalizeGroupPlayerIds(groupPlayerIdsRaw)
    Boolean duplicate = false
    mutateAppData(LAST_PROCESSED_TOPOLOGY_STATE_KEY) { Object current ->
      Map<String, Map> lastProcessed = current instanceof Map ? new LinkedHashMap<String, Map>((Map<String, Map>)current) : [:]
      Map previous = lastProcessed[playerDni]
      if(previous != null && previous.coordinatorId?.toString() == coordinatorId &&
          normalizeGroupPlayerIds(previous.playerIds) == playerIds) {
        duplicate = true
        return current
      }
      lastProcessed[playerDni] = [coordinatorId: coordinatorId, playerIds: playerIds]
      return lastProcessed
    }
    if(duplicate) { return }
    Map payload = [groupId: player.currentValue('groupId', true)?.toString(),
      coordinatorId: coordinatorId, playerIds: playerIds, observedAt: now(), playerDni: playerDni]
    processTopologyPayload(player, payload)
  }
}

ChildDeviceWrapper resolveTopologyEventPlayer(Event event) {
  String dni = event?.device?.getDeviceNetworkId()?.toString() ?: event?.deviceId?.toString()
  ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
  if(player == null && event?.device instanceof ChildDeviceWrapper) {
    player = (ChildDeviceWrapper)event.device
  }
  if(player == null || !player.getDataValue('id')) { return null }
  return player
}

/** Apply one rebuilt topology payload to policy refresh and in-flight group/announcement operations. */
void processTopologyPayload(ChildDeviceWrapper player, Map payload) {
  timedExecution('processTopologyPayload') {
    Long workWaitStart = now()
    synchronized(appLock('work')) {
      noteLockWait('work', workWaitStart)
      String playerDni = player?.getDeviceNetworkId()?.toString()
      if(player == null || !(payload instanceof Map)) { return }
      Map operation = getActiveGroupOperation()
      String playerId = player.getDataValue('id')?.toString()
      if(operation != null && playerId && normalizeGroupPlayerIds(operation.requiredPlayerIds).contains(playerId)) {
        Long observedAt = (payload.observedAt ?: now()) as Long
        Map<String, Map> observations = operation.topologyObservations instanceof Map
            ? (Map<String, Map>)operation.topologyObservations
            : [:]
        observations[playerId] = [
          groupId: payload.groupId?.toString(),
          coordinatorId: payload.coordinatorId?.toString(),
          playerIds: normalizeGroupPlayerIds(payload.playerIds),
          observedAt: observedAt
        ]
        operation.topologyObservations = observations

        logDebug("Received topology report from ${playerId} for operation ${operation.operationId} at ${observedAt}")
        saveActiveGroupOperation(operation)
        runIn(1, 'advanceGroupTopologyOperation', [
          overwrite: true,
          data: [operationId: operation.operationId]
        ])
      }
    }
  }
}

ChildDeviceWrapper findPlayerBySonosId(String playerId) {
  if(!playerId) { return null }
  List<ChildDeviceWrapper> players = getCurrentPlayerDevices().findAll { ChildDeviceWrapper child ->
    child?.getDataValue('id')?.toString() == playerId
  } ?: []
  return players ? players[0] : null
}

/** Receive asynchronous requests from app-owned alarm child drivers. */
void alarmRequestHandler(Event event) {
  Map request
  try { request = (Map)parseJson(event?.value?.toString()) }
  catch(Exception e) {
    logWarn("Ignoring malformed alarm child request: ${e.message}")
    return
  }
  if(!(request instanceof Map) || !request.requestId) {
    logTrace("Ignoring alarm child event without a request id: name=${event?.name}")
    return
  }
  String sourceDni = request.sourceDni?.toString()
  ChildDeviceWrapper source = sourceDni ? getChildDevice(sourceDni) : null
  logTrace("Alarm child request received via ${event?.name} event: channel=${request.channel}, action=${request.action}, requestId=${request.requestId}, sourceDni=${sourceDni}, sourceOwned=${source != null}")
  if(source == null) { return }

  Map args = request.args instanceof Map ? (Map)request.args : [:]
  String action = request.action?.toString()
  if(request.channel == 'alarmManager' && sourceDni.contains(ALARM_MANAGER_DNI_MARKER)) {
    String householdId = request.householdId?.toString()
    switch(action) {
      case 'refresh': refreshSonosAlarmsForHousehold(householdId); break
      case 'create': createSonosAlarm(householdId, args); break
      case 'createFromCatalogSource':
        createSonosAlarmFromCatalogSource(householdId, args.sourceType?.toString(), args.sourceId?.toString(), args)
        break
      case 'destroy': destroySonosAlarm(householdId, args.alarmId?.toString(), args.roomUuid?.toString()); break
      default: logWarn("Ignoring unsupported Alarm Manager request action '${action}'")
    }
    return
  }
  if(request.channel != 'alarmSwitch' || !sourceDni.contains(ALARM_SWITCH_DNI_MARKER)) { return }
  Object value = request.value
  switch(action) {
    case 'setEnabled': setSonosAlarmEnabled(sourceDni, value?.toString() == 'true'); break
    case 'refresh': refreshSonosAlarmsForHousehold(value?.toString()); break
    case 'setTime': setSonosAlarmTime(sourceDni, value?.toString()); break
    case 'setVolume': setSonosAlarmVolume(sourceDni, value != null ? value.toString().toInteger() : null); break
    case 'setRecurrence': setSonosAlarmRecurrence(sourceDni, value?.toString()); break
    case 'setDuration': setSonosAlarmDuration(sourceDni, value?.toString()); break
    case 'setRoom': setSonosAlarmRoom(sourceDni, value?.toString()); break
    case 'setSource':
      Map sourceArgs = value instanceof Map ? (Map)value : [:]
      setSonosAlarmSource(sourceDni, sourceArgs.programUri?.toString(), sourceArgs.programMetadata?.toString())
      break
    case 'setPlayMode': setSonosAlarmPlayMode(sourceDni, value?.toString()); break
    case 'setIncludeGroupedRooms': setSonosAlarmIncludeGroupedRooms(sourceDni, value?.toString() == 'true'); break
    default: logWarn("Ignoring unsupported Alarm Switch request action '${action}'")
  }
}

/** Handle player requests sent directly by the child player driver. */
Boolean playerAppRequest(Map request) {
  checkCodeRevision()
  return playerAppRequestHandler(request)
}

/**
 * Elect the household ZGT subscriber. The election is stored as [dni, electedAt, deviceIp, lastPayloadAt]. A winner
 * that is gone, offline (evicted by reportZgtSubscriberOffline), changed IP, or never delivered a payload inside
 * ZGT_ELECTION_PAYLOAD_TIMEOUT_MS is evicted and the caller is elected in its place.
 */
String readyForZgt(String dni) {
  return electZgt(dni).result
}

/**
 * readyForZgt with the holder it displaced and the election's revision (its electedAt, which only grows). Writing
 * the election is also what makes acceptZgtSource drop the old holder's payloads, so rejection and election are
 * one atomic step. It shares appLock('zgt') with the payload owner check, so a payload that passed the check
 * finishes writing topology before the election can change. The caller informs the winner first and only then
 * relieves previousDni, in one callback, and every answer carries the revision so a late one is ignored.
 */
Map<String, Object> electZgt(String dni) {
  if(!dni) { return [result: 'wait'] }
  Long nowMs = now()
  Boolean elected = false
  String previousDni = null
  Object ready = null
  Long zgtWaitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', zgtWaitStart)
    Set<String> failed = (Set<String>)appMemory().get(ZGT_FAILED_CANDIDATES_MEMORY_KEY)
    if(failed?.contains(dni)) { return [result: 'wait', revision: 0L] }
    Map currentElection = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], nowMs)
    Map sweep = (Map)appMemory().get(ZGT_REELECTION_SWEEP_MEMORY_KEY)
    if(getChildDevice(dni)?.getDataValue(HAS_BATTERY_DEVICE_DATA_KEY)?.equalsIgnoreCase('true') &&
        !(currentElection != null && zgtElectionMadeThisSession() && zgtSubscriberAlive(currentElection, nowMs)) &&
        sweep?.invitedDni != dni) {
      if(sweep == null) {
        appMemory().put(ZGT_REELECTION_SWEEP_MEMORY_KEY, [:])
        runInMillis(1, 'requestZgtReelection', [overwrite: false])
      }
      return [result: 'wait', revision: 0L]
    }
    ready = mutateAppData(READY_FOR_ZGT_STATE_KEY, "electZgt(${dni})".toString()) { Object current ->
      Map election = normalizeZgtElection(current, nowMs)
      if(election != null && !zgtElectionMadeThisSession()) {
        // Persisted across a hub reboot (or code save) before any election of this session: nobody was told to hold it.
        logDebug("Discarding ZGT election for ${election.dni} made before this hub start; electing ${dni}")
        previousDni = election.dni?.toString()
        election = null
      } else if(election != null && !zgtSubscriberAlive(election, nowMs)) {
        logDebug("Evicting ZGT subscriber ${election.dni}: no longer live; electing ${dni}")
        previousDni = election.dni?.toString()
        election = null
      }
      if(election == null) {
        elected = true
        election = [dni: dni, electedAt: nowMs, deviceIp: zgtPlayerIp(dni), lastPayloadAt: null]
      }
      return election
    }
    appMemory().put(ZGT_ELECTION_SESSION_MEMORY_KEY, Boolean.TRUE)
  }
  if(elected) {
    runInMillis(ZGT_ELECTION_PAYLOAD_TIMEOUT_MS + 1000L, 'checkZgtElectionPayload', [overwrite: true])
  }
  // Keep the winner stable across repeated initialize calls; only it may retry its subscription.
  Boolean won = ((Map)ready).dni == dni
  Map<String, Object> outcome = [result: won ? 'proceed' : 'wait', revision: zgtElectionRevision((Map)ready)]
  countDiagnostic("zgtElection:${outcome.result}${elected ? ':elected' : ''}".toString())
  if(elected && previousDni && previousDni != dni) { outcome.previousDni = previousDni }
  return outcome
}

/** True once this app instance (since the last hub start or code save) has made or reset an election. */
Boolean zgtElectionMadeThisSession() {
  return appMemory().get(ZGT_ELECTION_SESSION_MEMORY_KEY) == Boolean.TRUE
}

/**
 * Hub start: an election that persisted in atomicState across the reboot answers nobody. Its holder's subscription died
 * with the reboot and its electedAt predates the payload window, so keeping it only makes checkZgtElectionPayload evict
 * it minutes later while players were already told to proceed. Clear it so the first post-reboot request is a clean
 * election with a new revision and payload window; electZgt arms the payload timer. An election made this session
 * (a player that initialized before this handler ran) is kept.
 */
void resetZgtElectionAfterStart() {
  Boolean cleared = false
  Long zgtWaitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', zgtWaitStart)
    if(!zgtElectionMadeThisSession()) {
      mutateAppData(READY_FOR_ZGT_STATE_KEY, 'resetZgtElectionAfterStart') { Object current ->
        cleared = current != null
        return null
      }
      appMemory().put(ZGT_ELECTION_SESSION_MEMORY_KEY, Boolean.TRUE)
    }
  }
  if(cleared) {
    logDebug('Cleared the ZGT election stored before the hub started; the next player to ask is elected')
    // Any timer left from the earlier election is for a holder that no longer exists.
    unschedule('checkZgtElectionPayload')
  }
}

/** The election's revision: when it was made, which only grows. */
Long zgtElectionRevision(Map election) {
  return (election?.electedAt ?: 0L) as Long
}

/** Read a stored election, accepting the legacy list shape (first entry was the winner). */
Map normalizeZgtElection(Object stored, Long nowMs) {
  if(stored instanceof Map && ((Map)stored).dni) { return new LinkedHashMap((Map)stored) }
  if(stored instanceof List && !((List)stored).isEmpty() && ((List)stored)[0]) {
    String dni = ((List)stored)[0].toString()
    return [dni: dni, electedAt: nowMs, deviceIp: zgtPlayerIp(dni), lastPayloadAt: null]
  }
  return null
}

String zgtPlayerIp(String dni) {
  return getChildDevice(dni)?.getDataValue('deviceIp')?.toString()?.trim()
}

/** True while the elected player exists, is enabled, keeps its IP, and has delivered (or still may deliver) a payload. */
Boolean zgtSubscriberAlive(Map election, Long nowMs) {
  String dni = election.dni?.toString()
  ChildDeviceWrapper player = dni ? getChildDevice(dni) : null
  if(player == null || isPlayerDisabled(player)) { return false }
  String recordedIp = election.deviceIp?.toString()
  if(recordedIp && recordedIp != player.getDataValue('deviceIp')?.toString()?.trim()) { return false }
  if(election.lastPayloadAt == null) {
    return (nowMs - ((election.electedAt ?: 0L) as Long)) < ZGT_ELECTION_PAYLOAD_TIMEOUT_MS
  }
  return true
}

/** Clear the election when `dni` holds it. Returns true when it did, so the caller can start a re-election. */
Boolean evictZgtSubscriber(String dni, String reason, Long unconfirmedRevision = null) {
  Boolean evicted = false
  Long zgtWaitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', zgtWaitStart)
    mutateAppData(READY_FOR_ZGT_STATE_KEY, "evictZgtSubscriber(${dni}: ${reason})".toString()) { Object current ->
      Map election = normalizeZgtElection(current, now())
      if(election != null && election.dni == dni &&
          (unconfirmedRevision == null || (election.lastPayloadAt == null &&
              zgtElectionRevision(election) == unconfirmedRevision))) {
        logDebug("Evicting ZGT subscriber ${dni}: ${reason}")
        evicted = true
        return null
      }
      return current
    }
    if(evicted) {
      Set<String> failed = (Set<String>)appMemory().get(ZGT_FAILED_CANDIDATES_MEMORY_KEY)
      Set<String> next = new LinkedHashSet<String>(failed ?: [])
      next.add(dni)
      appMemory().put(ZGT_FAILED_CANDIDATES_MEMORY_KEY, next)
      appMemory().remove(ZGT_REELECTION_SWEEP_MEMORY_KEY)
    }
  }
  if(evicted) { runInMillis(1, 'requestZgtReelection', [overwrite: false, data: [excludeDni: dni]]) }
  return evicted
}

/** Timer set at election: evict the winner when it never delivered a payload. */
void checkZgtElectionPayload() {
  String staleDni = null
  Long staleRevision = null
  Long zgtWaitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', zgtWaitStart)
    Map election = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now())
    if(election != null && election.lastPayloadAt == null && !zgtSubscriberAlive(election, now())) {
      staleDni = election.dni?.toString()
      staleRevision = zgtElectionRevision(election)
    }
  }
  if(staleDni) { evictZgtSubscriber(staleDni, 'no ZGT payload within the election window', staleRevision) }
}

/**
 * Periodically verify the active ZGT owner still exists, holds a live ZGT subscription, and has not silently stopped
 * delivering topology changes while keeping an open WebSocket and unchanged IP.
 */
void checkZgtOwnerHealth() {
  if(isPlayerStartupMode()) { return }
  Long nowMs = now()
  Map election = null
  Boolean sweepActive = false
  Map storedSnapshot = null
  Long lastProbeAt = null
  synchronized(appLock('zgt')) {
    election = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], nowMs)
    sweepActive = appMemory().get(ZGT_REELECTION_SWEEP_MEMORY_KEY) != null
    storedSnapshot = atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map
        ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : null
    Object probeObj = appMemory().get(ZGT_HEALTH_PROBE_MEMORY_KEY)
    if(probeObj instanceof Map && ((Map)probeObj).startedAt instanceof Number) {
      lastProbeAt = ((Number)((Map)probeObj).startedAt).longValue()
    }
  }
  if(sweepActive) { return }
  if(election == null) {
    Boolean hasEnabledPlayer = getCurrentPlayerDevices().any { ChildDeviceWrapper child -> !isPlayerDisabled(child) }
    if(hasEnabledPlayer) { requestZgtReelection([:]) }
    return
  }
  String ownerDni = election.dni?.toString()
  if(!zgtSubscriberAlive(election, nowMs)) {
    evictZgtSubscriber(ownerDni, 'ZGT subscriber is no longer alive')
    return
  }
  if(election.lastPayloadAt == null) { return }
  if(!startupDriverOwnsZgt(ownerDni)) {
    evictZgtSubscriber(ownerDni, 'ZGT owner no longer holds a live ZGT subscription')
    return
  }
  if(!(storedSnapshot?.followersByCoordinator instanceof Map)) { return }
  Long lastDeliveryAt = election.lastPayloadAt instanceof Number
      ? ((Number)election.lastPayloadAt).longValue() : 0L
  Long referenceAt = Math.max(lastProbeAt ?: 0L, lastDeliveryAt)
  if(nowMs - referenceAt < ZGT_HEALTH_PROBE_INTERVAL_MS) { return }
  Long electionRevision = null
  synchronized(appLock('zgt')) {
    Map current = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], nowMs)
    if(current == null || current.dni?.toString() != ownerDni || current.lastPayloadAt == null) { return }
    electionRevision = zgtElectionRevision(current)
    appMemory().put(ZGT_HEALTH_PROBE_MEMORY_KEY, [startedAt: nowMs, ownerDni: ownerDni, revision: electionRevision])
  }
  sendZgtHealthProbe(ownerDni, electionRevision, nowMs, ownerDni, false)
}

void sendZgtHealthProbe(String ownerDni, Long electionRevision, Long probeStartedAt, String targetDni,
    Boolean fallbackAttempt) {
  ChildDeviceWrapper target = targetDni ? getChildDevice(targetDni) : null
  String host = target?.getDataValue('deviceIp')?.toString()?.trim()
  String port = (target?.getDataValue('upnpPort')?.toString()?.trim()) ?: '1400'
  if(!host) {
    if(!fallbackAttempt) {
      evictZgtSubscriber(ownerDni, 'ZGT owner deviceIp is missing')
      sendAlternateZgtHealthProbe(ownerDni, electionRevision, probeStartedAt)
    }
    return
  }
  Map params = [
    uri: "http://${host}:${port}/ZoneGroupTopology/Control".toString(),
    headers: [
      'Content-Type': 'text/xml; charset="utf-8"',
      SOAPACTION: '"urn:schemas-upnp-org:service:ZoneGroupTopology:1#GetZoneGroupState"'
    ],
    body: ZGT_GET_STATE_SOAP_BODY,
    timeout: 5
  ]
  Map callbackData = [
    ownerDni: ownerDni,
    probedDni: targetDni,
    electionRevision: electionRevision,
    probeStartedAt: probeStartedAt,
    fallbackAttempt: fallbackAttempt
  ]
  asynchttpPost('zgtHealthProbeCallback', params, callbackData)
}

void sendAlternateZgtHealthProbe(String excludeDni, Long electionRevision, Long probeStartedAt) {
  List<ChildDeviceWrapper> candidates = getCurrentPlayerDevices().findAll { ChildDeviceWrapper child ->
    String dni = child?.getDeviceNetworkId()?.toString()
    dni && dni != excludeDni && !isPlayerDisabled(child) && child.getDataValue('deviceIp')?.toString()?.trim()
  }.sort { ChildDeviceWrapper child ->
    child.getDataValue(HAS_BATTERY_DEVICE_DATA_KEY)?.equalsIgnoreCase('true') ? 1 : 0
  }
  if(!candidates.isEmpty()) {
    sendZgtHealthProbe(excludeDni, electionRevision, probeStartedAt,
        candidates[0].getDeviceNetworkId()?.toString(), true)
  }
}

void zgtHealthProbeCallback(AsyncResponse response, Map data) {
  if(data == null) { return }
  String ownerDni = data.ownerDni?.toString()
  String probedDni = data.probedDni?.toString() ?: ownerDni
  Long electionRevision = (data.electionRevision ?: 0L) as Long
  Long probeStartedAt = (data.probeStartedAt ?: now()) as Long
  Boolean fallbackAttempt = data.fallbackAttempt == true
  Boolean stillCurrent = false
  Boolean deliveryPredatesProbe = true
  Long nowMs = now()
  synchronized(appLock('zgt')) {
    Map current = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], nowMs)
    stillCurrent = current != null && current.dni?.toString() == ownerDni &&
        zgtElectionRevision(current) == electionRevision
    if(stillCurrent && current.lastPayloadAt instanceof Number) {
      deliveryPredatesProbe = ((Number)current.lastPayloadAt).longValue() < probeStartedAt
    }
  }
  if(response == null || response.status != 200 || response.hasError()) {
    logDebug("ZGT health probe failed for ${probedDni} (HTTP ${response?.status ?: 'none'})")
    if(!fallbackAttempt && stillCurrent && deliveryPredatesProbe) {
      evictZgtSubscriber(ownerDni, "ZGT owner failed health query (${response?.status ?: 'error'})")
      sendAlternateZgtHealthProbe(ownerDni, electionRevision, probeStartedAt)
    }
    return
  }
  Map<String, Object> parsed = parseZoneGroupStateForHealth(response.getData()?.toString())
  if(parsed == null || !(parsed.followersByCoordinator instanceof Map) ||
      ((Map)parsed.followersByCoordinator).isEmpty()) {
    logDebug("ZGT health probe returned unreadable ZoneGroupState from ${probedDni}")
    if(!fallbackAttempt && stillCurrent && deliveryPredatesProbe) {
      evictZgtSubscriber(ownerDni, 'ZGT owner returned unreadable ZoneGroupState')
      sendAlternateZgtHealthProbe(ownerDni, electionRevision, probeStartedAt)
    }
    return
  }
  Map<String, List<String>> liveFollowers = sortedZgtFollowers((Map<String, List<String>>)parsed.followersByCoordinator)
  Map<String, List<String>> storedFollowers = [:]
  Boolean ownerHasDelivered = false
  deliveryPredatesProbe = false
  Boolean staleBeforeLiveUpdate = false
  synchronized(appLock('zgt')) {
    Long lastAt = lastZgtUpdateAt()
    staleBeforeLiveUpdate = lastAt != null && probeStartedAt <= lastAt
    Map snapshot = atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : [:]
    if(snapshot.followersByCoordinator instanceof Map) {
      storedFollowers = sortedZgtFollowers((Map<String, List<String>>)snapshot.followersByCoordinator)
    }
    Map current = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], nowMs)
    stillCurrent = current != null && current.dni?.toString() == ownerDni &&
        zgtElectionRevision(current) == electionRevision
    if(stillCurrent && current.lastPayloadAt instanceof Number) {
      ownerHasDelivered = true
      deliveryPredatesProbe = ((Number)current.lastPayloadAt).longValue() < probeStartedAt
    }
  }
  if(staleBeforeLiveUpdate) {
    logDebug("Ignoring stale ZGT health probe from ${probedDni} (probeStartedAt=${probeStartedAt})")
    return
  }
  if(liveFollowers != storedFollowers) {
    logWarn("ZGT health check detected topology drift (probed=${probedDni}); healing Hubitat topology")
    setZgtPayload([
      sourceDni: probedDni,
      requested: true,
      requestedAt: probeStartedAt,
      skipSilentOwnerConfirm: true,
      followersByCoordinator: liveFollowers,
      groupNamesById: parsed.groupNamesById,
      groupIdsByCoordinator: parsed.groupIdsByCoordinator,
      endpoints: parsed.endpoints
    ])
    if(!fallbackAttempt && stillCurrent && ownerHasDelivered && deliveryPredatesProbe) {
      runIn(ZGT_HEALTH_CONFIRM_SECONDS, 'confirmSilentZgtOwner', [
        overwrite: false,
        data: [ownerDni: ownerDni, electionRevision: electionRevision, probeStartedAt: probeStartedAt]
      ])
    }
  }
}

void confirmSilentZgtOwner(Map data) {
  String ownerDni = data?.ownerDni?.toString()
  if(!ownerDni || data?.electionRevision == null || data?.probeStartedAt == null) { return }
  Long electionRevision = (data.electionRevision as Number).longValue()
  Long probeStartedAt = (data.probeStartedAt as Number).longValue()
  Boolean silentFailure = false
  synchronized(appLock('zgt')) {
    Map current = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now())
    if(current != null && current.dni?.toString() == ownerDni &&
        zgtElectionRevision(current) == electionRevision && current.lastPayloadAt instanceof Number) {
      silentFailure = ((Number)current.lastPayloadAt).longValue() < probeStartedAt
    }
  }
  if(silentFailure) {
    logWarn("Evicting ZGT owner ${ownerDni}: topology changed without a ZGT subscription delivery")
    evictZgtSubscriber(ownerDni, 'silent ZGT owner missed topology change')
  }
}

@CompileStatic
Map<String, Object> parseZoneGroupStateForHealth(String soapBody) {
  if(!soapBody || !soapBody.trim()) { return null }
  try {
    XmlSlurper parser = new XmlSlurper()
    GPathResult envelope = parser.parseText(soapBody)
    GPathResult stateNode = findXmlDescendantByLocalName(envelope, 'ZoneGroupState')
    String stateXml = stateNode?.text()?.toString()
    if(!stateXml || !stateXml.trim()) { return null }
    GPathResult stateParsed = parser.parseText(stateXml)
    GPathResult wrapped = findDirectXmlChild(stateParsed, 'ZoneGroups')
    GPathResult zoneGroupsNode = wrapped != null ? wrapped : stateParsed
    Map<String, List<String>> followersByCoordinator = [:]
    Map<String, String> groupNamesById = [:]
    Map<String, String> groupIdsByCoordinator = [:]
    List<Map<String, Object>> endpoints = []
    for(Object groupObj : zoneGroupsNode.children()) {
      if(!(groupObj instanceof GPathResult)) { continue }
      GPathResult group = (GPathResult)groupObj
      if(xmlLocalName(group) != 'ZoneGroup') { continue }
      String coordId = group['@Coordinator']?.toString()?.trim()
      if(!coordId) { continue }
      String groupId = group['@ID']?.toString()?.trim() ?: coordId
      List<String> followers = []
      String coordName = null
      for(Object memberObj : group.children()) {
        if(!(memberObj instanceof GPathResult)) { continue }
        GPathResult member = (GPathResult)memberObj
        if(xmlLocalName(member) != 'ZoneGroupMember') { continue }
        Boolean invisible = member['@Invisible']?.toString() == '1'
        String memberId = member['@UUID']?.toString()?.trim()
        String memberName = member['@ZoneName']?.toString()
        String location = member['@Location']?.toString()?.trim()
        if(memberId && location) { endpoints.add([id: (Object)memberId, location: (Object)location]) }
        for(Object satObj : member.children()) {
          if(!(satObj instanceof GPathResult)) { continue }
          GPathResult sat = (GPathResult)satObj
          if(xmlLocalName(sat) != 'Satellite') { continue }
          String satId = sat['@UUID']?.toString()?.trim()
          String satLocation = sat['@Location']?.toString()?.trim()
          if(satId && satLocation) { endpoints.add([id: (Object)satId, location: (Object)satLocation]) }
        }
        if(memberId == coordId) { coordName = memberName }
        if(!invisible && memberId && memberId != coordId && !followers.contains(memberId)) {
          followers.add(memberId)
        }
      }
      followers.sort(false)
      followersByCoordinator[coordId] = followers
      String gname = group['@ZoneGroupName']?.toString()?.trim() ?: coordName ?: coordId
      groupNamesById[groupId] = gname
      groupIdsByCoordinator[coordId] = groupId
    }
    if(followersByCoordinator.isEmpty()) { return null }
    return [followersByCoordinator: (Object)followersByCoordinator, groupNamesById: (Object)groupNamesById,
      groupIdsByCoordinator: (Object)groupIdsByCoordinator, endpoints: (Object)endpoints]
  } catch(Exception ignored) {
    return null
  }
}

/**
 * Ask the other players to repeat their election request, one at a time. The first eligible player to ask wins, so
 * asking everyone at once only makes N requests for one election; each ask is its own callback and is skipped once an
 * election exists.
 */
void requestZgtReelection(Map data) {
  String excludeDni = data?.excludeDni?.toString()
  List<ChildDeviceWrapper> players = getCurrentPlayerDevices().findAll { ChildDeviceWrapper child ->
    String dni = child.getDeviceNetworkId()
    dni && dni != excludeDni && !isPlayerDisabled(child)
  }
  List<String> candidates = players.sort { ChildDeviceWrapper child ->
    child.getDataValue(HAS_BATTERY_DEVICE_DATA_KEY)?.equalsIgnoreCase('true') ? 1 : 0
  }.collect { ChildDeviceWrapper child ->
    child.getDeviceNetworkId()?.toString()
  }
  String sweep = UUID.randomUUID().toString()
  synchronized(appLock('zgt')) {
    Long nowMs = now()
    Map election = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], nowMs)
    if(election != null && zgtElectionMadeThisSession() && zgtSubscriberAlive(election, nowMs)) { return }
    if(election != null && zgtElectionMadeThisSession()) { candidates.remove(election.dni?.toString()) }
    appMemory().put(ZGT_REELECTION_SWEEP_MEMORY_KEY, [token: sweep])
  }
  askNextZgtReelectionCandidate([candidates: candidates, index: 0, sweep: sweep])
}

/** Ask candidates[index] to re-run its election request unless an election already exists, then schedule the next. */
void askNextZgtReelectionCandidate(Map data) {
  List<String> candidates = data?.candidates instanceof List ? (List<String>)data.candidates : []
  Integer index = (data?.index ?: 0) as Integer
  String sweep = data?.sweep?.toString()
  Boolean failedCandidate = false
  Long waitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', waitStart)
    Map currentSweep = (Map)appMemory().get(ZGT_REELECTION_SWEEP_MEMORY_KEY)
    if(!sweep || currentSweep?.token != sweep) { return }
    Long nowMs = now()
    Map election = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], nowMs)
    if(election != null && zgtElectionMadeThisSession() && zgtSubscriberAlive(election, nowMs)) { return }
    if(index >= candidates.size()) {
      appMemory().remove(ZGT_REELECTION_SWEEP_MEMORY_KEY)
      appMemory().remove(ZGT_FAILED_CANDIDATES_MEMORY_KEY)
      return
    }
    Set<String> failed = (Set<String>)appMemory().get(ZGT_FAILED_CANDIDATES_MEMORY_KEY)
    failedCandidate = failed?.contains(candidates[index]) == true
    currentSweep.invitedDni = failedCandidate ? null : candidates[index]
  }
  ChildDeviceWrapper child = failedCandidate ? null : getChildDevice(candidates[index])
  if(child != null) {
    try { child.reevaluateZgtElection() }
    catch(Exception e) { logDebug("Could not ask ${candidates[index]} to re-run the ZGT election: ${e.message}") }
  }
  runInMillis(ZGT_REELECTION_STAGGER_MS, 'askNextZgtReelectionCandidate',
      [overwrite: false, data: [candidates: candidates, index: index + 1, sweep: sweep]])
}

Boolean playerAppRequestHandler(Object event) {
  return (Boolean)timedExecution('playerAppRequestHandler') {
    Map request
    if(event instanceof Map && !((Map)event).containsKey('value') && !((Map)event).containsKey('data')) {
      request = (Map)event
    } else {
      try { request = (Map)parseJson(event?.value?.toString()) }
      catch(Exception e) {
        logWarn("Ignoring malformed player app request: ${e.message}")
        return false
      }
    }
    String playerDni = request?.sourceDni?.toString()
    ChildDeviceWrapper player = playerDni ? getChildDevice(playerDni) : null
    if(player == null || !player.getDataValue('id') || request.channel != 'playerAppRequest') {
      logDebug("Ignoring player app request action=${request?.action ?: 'unknown'}, requestId=${request?.requestId ?: 'unknown'}, sourceDni=${playerDni ?: 'unknown'}, owned=${player != null}, hasPlayerId=${player?.getDataValue('id') != null}, channel=${request?.channel ?: 'unknown'}")
      return false
    }
    Map args = request.args instanceof Map ? (Map)request.args : [:]
    Long eventAgeMs = args.createdAt != null
        ? Math.max(0L, now() - (args.createdAt as Long)) : -1L
    logTrace("Received player app request action=${request.action ?: 'unknown'}, eventRequestId=${request.requestId ?: 'unknown'}, ttsRequestId=${args.requestId ?: 'none'}, correlation=${args.correlationId ?: 'none'}, sourceDni=${playerDni}, ageMs=${eventAgeMs}")
    switch(request.action?.toString()) {
      case 'refreshPolicy':
        runInMillis(1, 'refreshPlayerPolicyCallback', [overwrite: false, data: [playerDni: playerDni]])
        return true
      case 'requestZgtElection':
        // Answer from a scheduled execution so no child call runs inside this request. The election is already
        // written, so the old holder's payloads are rejected; the winner is informed first, then the old holder.
        Map<String, Object> outcome = electZgt(playerDni)
        runInMillis(1, 'deliverZgtElection', [
          overwrite: false,
          data: [playerDni: playerDni, result: outcome.result, revision: outcome.revision]
        ])
        // The displaced holder is released from its own callback so no callback calls more than one driver.
        if(outcome.previousDni && outcome.previousDni != playerDni) {
          runInMillis(1, 'deliverZgtRelease', [overwrite: false, data: [playerDni: outcome.previousDni, revision: outcome.revision]])
        }
        return true
      case 'reportPlayerOffline':
        evictZgtSubscriber(playerDni, 'player reported offline')
        return true
      case 'reportZgtSubscriptionLost':
        evictZgtSubscriber(playerDni, 'ZGT subscription lost')
        return true
      case 'needCurrentlyPlayingStates':
        runInMillis(1, 'republishCurrentlyPlayingStates', [
          overwrite: true,
          data: [playerDni: playerDni]
        ])
        return true
      case 'enqueueAudioClip':
        enqueuePlayerAudioClip(player, args)
        return true
      case 'stopAudioClip':
        // The cancel goes to the driver, so it runs from a new execution rather than inside this request.
        runInMillis(1, 'stopPlayerAudioClipCallback', [overwrite: false,
          data: [playerDni: playerDni, highPriority: args.highPriority == true]])
        return true
      case 'groupRendering':
        if(!playerReportsReady(request.epoch)) { return false }
        Set<String> renderingNames = namesPassingSequence(SEQUENCE_ACCEPTED_MEMORY_KEY, "${playerDni}:grc".toString(),
            ['groupVolume', 'groupMute'].findAll { String name -> args[name] != null }, request.epoch, request.sequence, false)
        if(!renderingNames.isEmpty()) {
          runInMillis(1, 'publishGroupRenderingCallback', [overwrite: false,
            data: [sourceId: player.getDataValue('id')?.toString(), playerDni: playerDni, args: args.subMap(renderingNames),
              epoch: request.epoch, sequence: request.sequence]])
        }
        return true
      default:
        logWarn("Ignoring unsupported player app request action '${request.action}'")
        return false
    }
    return true
  }
}

/** Refresh one player's announcement policy snapshot from a new execution. */
void refreshPlayerPolicyCallback(Map data) {
  String playerDni = data?.playerDni?.toString()
  ChildDeviceWrapper player = playerDni ? getChildDevice(playerDni) : null
  if(player != null) { refreshPlayerAnnouncementPolicySnapshot(player) }
}

/** Apply a coordinator's GroupRenderingControl report, skipping values a newer report already applied. */
void publishGroupRenderingCallback(Map data) {
  Map args = data?.args instanceof Map ? (Map)data.args : [:]
  Set<String> current = namesPassingSequence(SEQUENCE_APPLIED_MEMORY_KEY, "${data?.playerDni}:grc".toString(),
      args.keySet().collect { Object name -> name.toString() }, data?.epoch, data?.sequence, true)
  Map filtered = args.subMap(current)
  if(!filtered.isEmpty()) { applyDirectGroupRendering(data.sourceId?.toString(), filtered) }
}

/**
 * Deliver a ZGT election answer to its player after the requesting call has returned, from a callback of its own
 * that calls only that player. The answer was decided when the player asked and callbacks can run tens of seconds
 * later, so the election is re-read under the lock elections change under: a `proceed` that is no longer true becomes
 * `wait` carrying the current revision, and an answer for a player that holds a newer election is dropped (a late
 * `wait` would make the winner release its subscription). A `wait` goes to the driver only when this app told that
 * player to proceed earlier; any other player holds nothing the answer could release.
 */
void deliverZgtElection(Map data) {
  timedExecution('deliverZgtElection') {
    String playerDni = data?.playerDni?.toString()
    Long requestedRevision = (data?.revision ?: 0L) as Long
    ChildDeviceWrapper player = playerDni ? getChildDevice(playerDni) : null
    Map current = null
    Long waitStart = now()
    synchronized(appLock('zgt')) {
      noteLockWait('zgt', waitStart)
      current = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now())
    }
    String currentDni = current?.dni?.toString()
    Long currentRevision = current != null ? zgtElectionRevision(current) : requestedRevision
    Boolean holdsNow = currentDni != null && currentDni == playerDni
    Boolean unchanged = holdsNow && currentRevision == requestedRevision
    String result = data?.result?.toString()
    if(player == null) { return }
    if(holdsNow && !unchanged) {
      // The player holds a newer election than this answer; that election queued its own answer.
      logDebug("Dropping a stale ZGT election answer for ${playerDni}: revision ${requestedRevision}, current ${currentRevision}")
      return
    }
    if(result == 'proceed' && !unchanged) {
      logDebug("ZGT election answer for ${playerDni} is stale (revision ${requestedRevision}); it will wait for ${currentDni ?: 'the next election'}")
      result = 'wait'
    }
    if(result == 'proceed') {
      withMemoryMap(ZGT_GRANTED_MEMORY_KEY) { Map<String, Map> granted -> granted[playerDni] = [revision: currentRevision] }
    } else {
      Boolean wasGranted = (Boolean)withMemoryMap(ZGT_GRANTED_MEMORY_KEY) { Map<String, Map> granted -> granted.remove(playerDni) != null }
      if(!wasGranted) {
        logDebug("Not calling ${playerDni} for a ZGT wait: it was never told to proceed")
        return
      }
    }
    countDiagnostic("zgtElectionDelivered:${result}".toString())
    try { timedExecution('child.zgtElectionResult') { player.zgtElectionResult(result, currentRevision) } }
    catch(Exception e) { logWarn("Could not deliver ZGT election result to ${playerDni}: ${e.message}") }
  }
}

/** Republish the complete latest leader AVT after a low-frequency settings save. */
void republishCurrentlyPlayingStates(Map data = null) {
  String playerId = getPlayerRinconByDni(data?.playerDni?.toString())
  if(!playerId) { return }
  Map<String, String> coordinators = buildPlayerCoordinatorMap(getStoredZgtEventsMap())
  String coordinatorDni = getPlayerDniByRincon(coordinators[playerId] ?: playerId)
  List<Map> events = coordinatorDni ? getStoredAvtEvents(coordinatorDni) : []
  if(events) { applyAvtEvents(coordinatorDni, events) }
}

/** Accept an individual player's audioClip request into the app-owned scheduler. */
void enqueuePlayerAudioClip(ChildDeviceWrapper player, Map args) {
  String playerId = player?.getDataValue('id')?.toString()
  String uri = args?.uri?.toString()
  String clipType = args?.clipType?.toString()
  if(!playerId || (!uri && clipType != 'CHIME')) {
    logWarn("Ignoring audioClip request from ${player?.deviceNetworkId ?: 'unknown'}: player ID or URI is missing")
    return
  }
  Boolean isTts = args.containsKey('isTts')
      ? (args.isTts == true || args.isTts?.toString() == 'true')
      : (args.containsKey('applyTtsBoost')
          ? (args.applyTtsBoost == true || args.applyTtsBoost?.toString() == 'true')
          : true)
  Map item = [correlationId: args.correlationId?.toString() ?: UUID.randomUUID().toString(),
    groupCorrelationId: args.groupCorrelationId?.toString(), playerId: playerId,
    uri: uri, volume: args.volume, duration: toBigDecimal(args.duration)?.intValue() ?: 0,
    priority: args.priority?.toString() == 'HIGH' ? 'HIGH' : 'REGULAR',
    clipType: clipType,
    isTts: isTts,
    applyTtsBoost: isTts,
    origin: args.origin?.toString() ?: 'player-request',
    submittedAt: now()]
  List<Map> items = []
  Boolean chimeBeforeTTS = isTts && args.chimeBeforeTTS == true
  if(isTts && args.containsKey('chimeBeforeTTS')) {
    String preferenceKey = item.priority == 'HIGH'
        ? 'chimeBeforeHighPriorityTTS' : 'chimeBeforeStandardPriorityTTS'
    chimeBeforeTTS = getPlayerPreference(player, preferenceKey, chimeBeforeTTS) == true
  }
  if(chimeBeforeTTS) {
    items.add([correlationId: UUID.randomUUID().toString(), playerId: playerId,
      volume: item.volume, duration: 8, priority: item.priority, clipType: 'CHIME',
      applyTtsBoost: true, origin: 'player-chime', submittedAt: now()])
  }
  items.add(item)
  enqueuePlayerAudioClipItems(items)
}

/** All player and group clips pass through this app-owned per-player queue. */
void enqueuePlayerAudioClipItem(Map item) {
  enqueuePlayerAudioClipItems([item])
}

void enqueuePlayerAudioClipItems(List<Map> items, Boolean deferDispatch = false) {
  Set<String> playerIds = new LinkedHashSet<String>()
  // A deferred batch reserves its clips so a pending single-player dispatch cannot claim one first.
  String batchId = deferDispatch ? UUID.randomUUID().toString() : null
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
    items.each { Map item ->
      String playerId = item?.playerId?.toString()
      if(!playerId) { return }
      if(batchId) { item.reservedBatch = batchId }
      Map queue = queues[playerId] instanceof Map ? (Map)queues[playerId] : [regular: [], high: []]
      List<Map> high = queue.high instanceof List ? (List<Map>)queue.high : []
      List<Map> regular = queue.regular instanceof List ? (List<Map>)queue.regular : []
      if(item.priority == 'HIGH') { high.add(item) } else { regular.add(item) }
      queue.high = high
      queue.regular = regular
      queues[playerId] = queue
      playerIds.add(playerId)
    }
    saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues)
  }
  if(playerIds.isEmpty()) { return }
  if(deferDispatch) {
    // The caller holds appLock('work'). Send from a new execution so the lock is not held while POSTing.
    runInMillis(1, 'dispatchNextPlayerAudioClipsCallback', [data: [playerIds: new ArrayList<String>(playerIds),
      batchId: batchId], overwrite: false])
  } else {
    dispatchNextPlayerAudioClips(playerIds)
  }
}

void dispatchNextPlayerAudioClip(String playerId) {
  dispatchNextPlayerAudioClips([playerId])
}

void dispatchNextPlayerAudioClipsCallback(Map data = [:]) {
  List ids = data?.playerIds instanceof List ? (List)data.playerIds : []
  if(ids) { dispatchNextPlayerAudioClips(ids.collect { Object id -> id.toString() }, data?.batchId?.toString()) }
}

/**
 * Prepare every POST first, then send them back to back with nothing else in the loop. No logging, lock or
 * lookup happens between two asynchttpPost calls, so the spread between players is only the send cost.
 */
void dispatchNextPlayerAudioClips(Collection<String> playerIds, String batchId = null) {
  Long prepStartedAt = now()
  List<Map> notes = []
  List<Map> posts = prepareNextPlayerAudioClipPosts(playerIds, notes, batchId)
  Long prepEndedAt = now()
  Integer count = posts.size()
  List<Long> sentAt = new ArrayList<Long>(count)
  List<String> failures = new ArrayList<String>(count)
  for(Integer i = 0; i < count; i++) {
    Map post = posts.get(i)
    sentAt.add(now())
    String failure = null
    try {
      asynchttpPost('audioClipPostCallback', (Map)post.params, (Map)post.data)
    } catch(Exception e) {
      failure = e.message ?: e.class.simpleName
    }
    failures.add(failure)
  }
  finishAudioClipDispatch(posts, sentAt, failures, notes, prepStartedAt, prepEndedAt)
}

List<Map> prepareNextPlayerAudioClipPosts(Collection<String> playerIds, List<Map> notes, String batchId = null) {
  List<Map> posts = []
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
    if(batchId) {
      // The batch claims what is free in this same lock block; clips for busy players become ordinary queue entries.
      queues.values().each { Object value ->
        Map queue = value instanceof Map ? (Map)value : [:]
        [queue.high, queue.regular].each { Object list ->
          if(list instanceof List) {
            ((List)list).each { Object entry ->
              if(entry instanceof Map && ((Map)entry).reservedBatch == batchId) { ((Map)entry).remove('reservedBatch') }
            }
          }
        }
      }
    }
    Map<String, ChildDeviceWrapper> playersById = [:]
    if(playerIds.any { String id -> queues[id] instanceof Map }) {
      getCurrentPlayerDevices().each { ChildDeviceWrapper candidate ->
        String id = candidate.getDataValue('id')?.toString()
        if(id) { playersById[id] = candidate }
      }
    }
    playerIds.each { String playerId ->
      Map prepared = prepareNextPlayerAudioClipPost(playerId, playersById, notes)
      if(prepared != null) { posts.add(prepared) }
    }
  }
  return posts
}

/** After the send loop: record send times, fail POSTs that could not be sent, and write the one log line. */
void finishAudioClipDispatch(List<Map> posts, List<Long> sentAt, List<String> failures, List<Map> notes,
    Long prepStartedAt, Long prepEndedAt) {
  if(!posts.isEmpty()) {
    synchronized(appLock('work')) {
      Map<String, Map> queues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
      Boolean changed = false
      for(Integer i = 0; i < posts.size(); i++) {
        Map data = (Map)posts.get(i).data
        String playerId = data.playerId.toString()
        Map queue = queues[playerId] instanceof Map ? (Map)queues[playerId] : null
        Map active = queue?.active instanceof Map ? (Map)queue.active : null
        if(active == null || active.name?.toString() != data.name?.toString()) { continue }
        active.postSentAt = sentAt.get(i)
        active.remove('posting')
        changed = true
        if(active.activeAt instanceof Number) {
          // ACTIVE arrived while the batch was still sending; report the latency now that both times exist.
          notes.add([level: 'debug', message: "audioClip player=${playerId}, name=${data.name}, postToActiveMs=${((Number)active.activeAt).longValue() - sentAt.get(i)}".toString()])
        }
        List<Map> pendingHigh = queue.high instanceof List ? (List<Map>)queue.high : []
        if(active.priority != 'HIGH' && !pendingHigh.isEmpty()) {
          runInMillis(1, 'dispatchNextPlayerAudioClipCallback', [data: [playerId: playerId], overwrite: false])
        }
        if(failures.get(i) != null) {
          notes.add([level: 'warn', message: "Could not send audioClip POST for ${playerId}: ${failures.get(i)}".toString()])
          runInMillis(1, 'completePlayerAudioClipCallback', [overwrite: false,
            data: [playerId: playerId, item: active, phase: 'FAILED']])
        } else {
          Integer seconds = announcementWatchdogSeconds((active.duration ?: 0) as Integer)
          runIn(seconds, 'playerAudioClipWatchdog', [overwrite: false,
            data: [playerId: playerId, name: data.name, seconds: seconds]])
        }
      }
      if(changed) { saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues) }
    }
    Long first = sentAt.get(0)
    List<String> offsets = []
    for(Integer i = 0; i < posts.size(); i++) {
      offsets.add("${posts.get(i).summary}@+${sentAt.get(i) - first}ms".toString())
    }
    logInfo("Sent ${posts.size()} audioClip POST(s): prepared in ${prepEndedAt - prepStartedAt}ms, " +
        "send spread ${sentAt.get(posts.size() - 1) - first}ms [${offsets.join(', ')}]")
  }
  notes.each { Map note ->
    if(note.level == 'warn') { logWarn(note.message.toString()) }
    else if(note.level == 'debug') { logDebug(note.message.toString()) }
    else { logInfo(note.message.toString()) }
  }
}

/**
 * Build one player's next POST. Runs inside the caller's appLock('work') block and never logs or calls out:
 * anything worth logging goes into notes so it is written after the POSTs have been sent.
 */
Map prepareNextPlayerAudioClipPost(String playerId, Map<String, ChildDeviceWrapper> playersById, List<Map> notes) {
  Map<String, Map> queues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
  Map queue = queues[playerId] instanceof Map ? (Map)queues[playerId] : null
  if(queue == null) { return null }
  List<Map> high = queue.high instanceof List ? (List<Map>)queue.high : []
  List<Map> regular = queue.regular instanceof List ? (List<Map>)queue.regular : []
  Map active = queue.active instanceof Map ? (Map)queue.active : null
  Map head = high ? (Map)high.get(0) : (regular ? (Map)regular.get(0) : null)
  // A clip reserved for a group batch is sent by that batch only.
  if(head?.reservedBatch != null) { return null }
  if(active != null) {
    // A clip whose POST is still being submitted cannot be preempted; finishAudioClipDispatch re-dispatches after.
    if(active.priority == 'HIGH' || high.isEmpty() || active.posting == true) { return null }
    queue.suspended = active
    queue.remove('active')
  }
  Map next = high ? high.remove(0) : (regular ? regular.remove(0) : null)
  queue.high = high
  queue.regular = regular
  if(next == null) {
    queues.remove(playerId)
    saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues)
    return null
  }
  ChildDeviceWrapper player = playersById[playerId]
  String ip = player?.getDataValue('deviceIp')?.toString()
  String name = UUID.randomUUID().toString()
  next.name = name
  if(player?.currentValue('mute')?.toString() == 'muted') {
    queue.active = next
    queues[playerId] = queue
    saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues)
    notes.add([level: 'info', message: "Skipping audioClip for muted player ${playerId}, correlation=${next.correlationId}".toString()])
    // Completion reaches back into group devices, so it runs from a new execution, not this request.
    runInMillis(1, 'completePlayerAudioClipCallback', [overwrite: false, data: [playerId: playerId, item: next, phase: 'DISMISSED']])
    return null
  }
  if(!player || !ip) {
    notes.add([level: 'warn', message: "Cannot POST audioClip for ${playerId}: player device or IP is unavailable".toString()])
    queue.active = next
    queues[playerId] = queue
    saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues)
    runInMillis(1, 'completePlayerAudioClipCallback', [overwrite: false, data: [playerId: playerId, item: next, phase: 'FAILED']])
    return null
  }
  String priority = next.priority == 'HIGH' ? 'HIGH' : null
  BigDecimal requestedVolume = toBigDecimal(next.volume)
  Integer currentVolume = toBigDecimal(player.currentValue('volume')?.toString())?.intValue() ?: 0
  Boolean applyTtsBoost = next.containsKey('applyTtsBoost') ? (next.applyTtsBoost == true) : true
  Integer boost = 0
  if(applyTtsBoost) {
    Integer parsedBoost = toBigDecimal(getPlayerPreference(player, 'ttsBoostAmount', 10)?.toString())?.intValue()
    boost = parsedBoost != null ? parsedBoost : 10
  }
  BigDecimal baseVolume = requestedVolume != null ? requestedVolume : new BigDecimal(currentVolume)
  Integer resolvedVolume = requestedVolume != null && (requestedVolume.compareTo(BigDecimal.ZERO) == 0 ||
      requestedVolume.compareTo(BigDecimal.valueOf(-1L)) == 0)
      ? 0 : Math.max(0, Math.min(baseVolume.add(new BigDecimal(boost)).setScale(0, RoundingMode.HALF_UP).intValue(), 100))
  Map body = [name: name, appId: AUDIO_CLIP_APP_ID,
    volume: resolvedVolume]
  if(priority) { body.priority = priority }
  if(next.uri) { body.streamUrl = next.uri }
  if(next.clipType) { body.clipType = next.clipType }
  Map params = [uri: "${getLocalApiPrefix("${ip}:1443")}${AUDIO_CLIP_ENDPOINT}",
    headers: ['X-Sonos-Api-Key': LOCAL_CONTROL_API_KEY],
    requestContentType: 'application/json', contentType: 'application/json',
    ignoreSSLIssues: true, timeout: 5, body: JsonOutput.toJson(body)]
  next.appId = AUDIO_CLIP_APP_ID
  next.dispatchedAt = now()
  next.phase = 'POST_PENDING'
  next.posting = true
  queue.active = next
  queues[playerId] = queue
  saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues)
  return [params: params, data: [playerId: playerId, name: name,
    appId: AUDIO_CLIP_APP_ID, correlationId: next.correlationId],
    summary: "${playerId}:${priority ?: 'REGULAR'}:${next.origin}".toString()]
}

void dispatchNextPlayerAudioClipCallback(Map data = [:]) {
  if(data?.playerId) { dispatchNextPlayerAudioClip(data.playerId.toString()) }
}

void audioClipPostCallback(AsyncResponse response, Map data) {
  synchronized(appLock('work')) {
    String playerId = data?.playerId?.toString()
    String name = data?.name?.toString()
    Map<String, Map> queues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
    Map queue = queues[playerId] instanceof Map ? (Map)queues[playerId] : null
    Map active = queue?.active instanceof Map ? (Map)queue.active : null
    if(active?.name?.toString() != name) { logDebug("Ignoring stale audioClip POST callback name=${name}"); return }
    Integer statusCode = response?.status as Integer
    if(response == null || response.hasError() || statusCode == null || statusCode < 200 || statusCode >= 300) {
      logWarn("audioClip POST failed for player ${playerId}, name=${name}, status=${response?.status}, error=${response?.getErrorMessage()}")
      active.phase = 'FAILED'
      completePlayerAudioClip(playerId, active, 'FAILED')
      return
    }
    try {
      Object raw = response.getJson()
      Map result = raw instanceof Map ? (Map)raw : [:]
      if(result.id != null) { active.sonosId = result.id.toString() }
      active.postResponseReceivedAt = now()
      active.phase = active.phase == 'ACTIVE' ? 'ACTIVE' : 'POSTED'
      queues[playerId] = queue
      saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues)
      releaseHeldAudioClipStop(playerId, active)
    } catch(Exception e) {
      logWarn("Could not parse audioClip POST response for player ${playerId}: ${e.message}")
    }
  }
}

/**
 * Cancel a player's active audioClip when its priority matches the stop command that was received. A stop that
 * arrives before Sonos has supplied the clip ID is remembered on that clip and sent when the ID arrives.
 */
void stopPlayerAudioClipCallback(Map data) {
  ChildDeviceWrapper player = data?.playerDni ? getChildDevice(data.playerDni.toString())
      : (data?.playerId ? findPlayerBySonosId(data.playerId.toString()) : null)
  String playerId = player?.getDataValue('id')?.toString()
  if(!playerId) { return }
  Boolean highPriority = data?.highPriority == true
  String label = highPriority ? 'high-priority ' : ''
  Map target = null
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
    Map queue = queues[playerId] instanceof Map ? (Map)queues[playerId] : null
    Map active = queue?.active instanceof Map ? (Map)queue.active : null
    if(active != null && (active.priority == 'HIGH') == highPriority) {
      if(active.sonosId) {
        active.remove('stopRequested')
        target = [sonosId: active.sonosId.toString(), correlationId: active.correlationId?.toString()]
      } else {
        active.stopRequested = true
        saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues)
        logDebug("Holding stop for announcement ${active.correlationId ?: 'unknown'} until Sonos reports its audioClip ID")
        return
      }
    }
  }
  if(target == null) {
    logDebug("No active ${label}announcement to stop on ${playerId}")
    return
  }
  try { player.cancelAudioClip(target.sonosId, target.correlationId) }
  catch(Exception e) { logWarn("Could not stop ${label}announcement on ${playerId}: ${e.message}") }
}

/** Send a held stop once the active clip has its Sonos ID. Called with appLock('work') held; schedules only. */
void releaseHeldAudioClipStop(String playerId, Map active) {
  if(active?.stopRequested == true && active.sonosId) {
    runInMillis(1, 'stopPlayerAudioClipCallback', [overwrite: false,
      data: [playerId: playerId, highPriority: active.priority == 'HIGH']])
  }
}

void completePlayerAudioClipCallback(Map data) {
  if(data?.playerId == null || !(data?.item instanceof Map)) { return }
  completePlayerAudioClip(data.playerId.toString(), (Map)data.item, data.phase?.toString())
}

/** Release a clip whose POST or terminal status callback never arrived. */
void playerAudioClipWatchdog(Map data) {
  String playerId = data?.playerId?.toString()
  String name = data?.name?.toString()
  if(!playerId || !name) { return }
  Map expired
  synchronized(appLock('work')) {
    Map queue = (Map)appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)[playerId]
    Map active = (Map)queue?.active
    if(active?.name?.toString() != name) { return }
    // Completion rechecks the name under the lock. Keep it even if this clip is suspended and re-dispatched.
    expired = new LinkedHashMap(active)
  }
  logWarn("audioClip for player ${playerId}, name=${name}, reported no completion within ${data.seconds}s")
  completePlayerAudioClip(playerId, expired, 'TIMEOUT')
}

void completePlayerAudioClip(String playerId, Map completed, String phase) {
  Boolean completedActive = false
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
    Map queue = queues[playerId] instanceof Map ? (Map)queues[playerId] : null
    if(queue?.active?.name?.toString() != completed?.name?.toString()) { return }
    queue.remove('active')
    Map suspended = queue.suspended instanceof Map ? (Map)queue.suspended : null
    if(completed.priority == 'HIGH' && suspended != null) {
      queue.remove('suspended')
      // A resumed clip gets a fresh Sonos name so late status messages cannot complete it.
      suspended.remove('name')
      suspended.remove('sonosId')
      suspended.remove('stopRequested')
      List<Map> regular = queue.regular instanceof List ? (List<Map>)queue.regular : []
      regular.add(0, suspended)
      queue.regular = regular
    }
    queues[playerId] = queue
    saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues)
    completedActive = true
  }
  if(!completedActive) { return }
  // Group progress takes appLock('work') itself and may reach driver calls, so it runs outside this clip's block.
  if(completed.groupCorrelationId) {
    ChildDeviceWrapper player = getCurrentPlayerDevices().find { ChildDeviceWrapper candidate ->
      candidate.getDataValue('id')?.toString() == playerId
    }
    handleGroupAnnouncementProgress(player, [correlationId: completed.groupCorrelationId, playerId: playerId,
      clipType: completed.clipType, phase: phase == 'FAILED' || phase == 'TIMEOUT' ? 'FAILED' : phase])
  }
  runInMillis(1, 'dispatchNextPlayerAudioClipCallback', [data: [playerId: playerId], overwrite: false])
}

/** Child entry point: accept one audioClip status report from a player driver and apply it from a new execution. */
void putAudioClipStatus(String dni, Map status, Object epoch, Object sequence) {
  if(!dni || !(status instanceof Map) || status.appId?.toString() != AUDIO_CLIP_APP_ID) { return }
  // Marks are per player and clip name so a later callback for another clip cannot drop this clip's DONE.
  if(!acceptSequence("clip:${dni}:${status.name}".toString(), epoch, sequence)) {
    logDebug("Ignoring stale audioClip status ${status.status} for ${dni}")
    return
  }
  runInMillis(1, 'audioClipStatusCallback', [overwrite: false,
    data: [dni: dni, status: new LinkedHashMap(status), epoch: epoch, sequence: sequence]])
}

void audioClipStatusCallback(Map data) {
  String dni = data?.dni?.toString()
  Map payload = data?.status instanceof Map ? (Map)data.status : null
  if(!dni || payload == null) { return }
  synchronized(appLock('work')) {
    if(!applySequence("clip:${dni}:${payload.name}".toString(), data.epoch, data.sequence)) { return }
    ChildDeviceWrapper player = getChildDevice(dni)
    String playerId = player?.getDataValue('id')?.toString()
    String name = payload.name?.toString()
    String phase = payload.status?.toString()
    Map queues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
    Map queue = queues[playerId] instanceof Map ? (Map)queues[playerId] : null
    Map active = queue?.active instanceof Map ? (Map)queue.active : null
    if(active?.name?.toString() != name || !phase) { return }
    if(payload.id != null) { active.sonosId = payload.id.toString() }
    active.phase = phase
    Long postSentAt = active.postSentAt instanceof Number ? ((Number)active.postSentAt).longValue() : null
    // Capture ACTIVE at receipt even while the batch is still sending; the send path reports the latency then.
    if(phase == 'ACTIVE') { active.activeAt = now() }
    queues[playerId] = queue
    saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues)
    if(phase == 'ACTIVE') { releaseHeldAudioClipStop(playerId, active) }
    String latency = phase == 'ACTIVE' && postSentAt != null ? ", postToActiveMs=${now() - postSentAt}" : ''
    logDebug("audioClip status player=${playerId}, name=${name}, id=${payload.id ?: 'pending'}, status=${phase}${latency}")
    if(phase == 'ACTIVE' && active.groupCorrelationId) {
      handleGroupAnnouncementProgress(player, [correlationId: active.groupCorrelationId, phase: 'ACTIVE'])
    } else if(phase in ['DONE', 'ERROR', 'DISMISSED', 'INTERRUPTED']) {
      completePlayerAudioClip(playerId, active, phase in ['ERROR', 'INTERRUPTED'] ? 'FAILED' : phase)
    }
  }
}

/** Queue group announcements so a coordinator stream and subsequent messages cannot race. */
void enqueueGroupAnnouncement(ChildDeviceWrapper groupDevice, ChildDeviceWrapper coordinator,
    List<ChildDeviceWrapper> players, String command, Map args, String requestId) {
  synchronized(appLock('work')) {
    if(coordinator == null || !players) {
      logWarn("Cannot queue group announcement for ${groupDevice?.deviceNetworkId}: no coordinator or players")
      return
    }
    String groupDni = groupDevice.deviceNetworkId
    String correlationId = args.correlationId?.toString() ?: requestId ?: UUID.randomUUID().toString()
    String sourceCommand = args.sourceCommand?.toString() ?: defaultGroupSourceCommand(command, args.isTts == true)
    Map item = [correlationId: correlationId, requestId: requestId, command: command,
      sourceCommand: sourceCommand,
      submittedAt: now(),
      uri: args.uri?.toString(), volume: args.volume?.toString(),
      duration: (toBigDecimal(args.duration)?.intValue() ?: 0),
      isTts: args.isTts == true,
      coordinatorId: coordinator.getDataValue('id')?.toString(),
      playerIds: players.collect { ChildDeviceWrapper p -> p.getDataValue('id')?.toString() }.findAll { it }]
    if(args.containsKey('chimeBeforeStandardPriorityTTS')) {
      item.chimeBeforeStandardPriorityTTS = getGroupPreference(groupDevice,
          'chimeBeforeStandardPriorityTTS', args.chimeBeforeStandardPriorityTTS) == true
    }
    if(args.containsKey('chimeBeforeHighPriorityTTS')) {
      item.chimeBeforeHighPriorityTTS = getGroupPreference(groupDevice,
          'chimeBeforeHighPriorityTTS', args.chimeBeforeHighPriorityTTS) == true
    }
    if(!item.uri) {
      logWarn("Ignoring group announcement ${correlationId}: missing stream URI")
      return
    }

    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : [pending: []]
    List<Map> pendingAnnouncements = queue.pending instanceof List ? (List<Map>)queue.pending : []
    Boolean hasEarlierTts = queue.active?.isTts == true || queue.priorityActive?.isTts == true ||
        pendingAnnouncements.any { Map queued -> queued.isTts == true }
    Boolean suppressSuccessiveChime = getAppPreference('suppressChimeOnSuccessiveTTS', false) == true ||
        getAppPreference('suppressChimeOnSuccessiveTTS', false)?.toString() == 'true'
    if(item.isTts == true && hasEarlierTts && suppressSuccessiveChime) {
      item.chimeBeforeStandardPriorityTTS = false
      item.chimeBeforeHighPriorityTTS = false
      logDebug("Suppressing chime for successive TTS announcement ${correlationId} in ${groupDni}")
    }
    if(command == 'playHighPriorityTrack' && (queue.priorityActive instanceof Map ||
        pendingAnnouncements.any { Map queued -> queued.command == 'playHighPriorityTrack' })) {
      insertHighPriorityGroupAnnouncement(pendingAnnouncements, item)
      queue.pending = pendingAnnouncements
      queues[groupDni] = queue
      saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
      logDebug("Queued high priority announcement ${correlationId} behind active group high priority clip")
      return
    }
    if(command == 'playHighPriorityTrack' && queue.active instanceof Map) {
      String highPriorityMode = getGroupAnnouncementModeForCommand(sourceCommand, true)
      Boolean canOverlayAudioClip = highPriorityMode != 'alwaysCoordinatorStream' &&
          item.forceCoordinatorStream != true &&
          allPlayersSupportAudioClip(players)
      if(canOverlayAudioClip) {
        Boolean separateChime = getAppPreference('queueChimeSeparatelyFromTTS', false) == true ||
            getAppPreference('queueChimeSeparatelyFromTTS', false)?.toString() == 'true'
        Boolean highPriorityChime = item.containsKey('chimeBeforeHighPriorityTTS')
            ? item.chimeBeforeHighPriorityTTS == true
            : (item.isTts == true && players.any { ChildDeviceWrapper player ->
                getPlayerPreference(player, 'chimeBeforeHighPriorityTTS', false) == true
              })
        if(separateChime && item.isTts == true && highPriorityChime) {
          item.mode = 'AUDIO_CLIP'
          queue.priorityActive = item
          queues[groupDni] = queue
          saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
          scheduleGroupAnnouncementWatchdog(groupDni, item)
          dispatchGroupAnnouncementClip(item, players, true)
          return
        }
        // Native audioClip HIGH priority can overlay an in-flight announcement or
        // an external source without replacing the coordinator's stream.
        dispatchGroupAnnouncementClip(item, players, true)
        return
      }
      // An explicitly selected standard stream takes over the current queue
      // item. Stale callbacks from that item are ignored by the correlation ID.
      List<Map> pendingHighPriority = queue.pending instanceof List ? (List<Map>)queue.pending : []
      insertHighPriorityGroupAnnouncement(pendingHighPriority, item)
      queue.pending = pendingHighPriority
      String activeCorrelationId = queue.active.correlationId?.toString()
      queues[groupDni] = queue
      saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
      logDebug("High priority announcement ${correlationId} is taking over the active group stream using the configured standard-stream method")
      if(activeCorrelationId) { finishGroupAnnouncement(groupDni, activeCorrelationId, 'SUPERSEDED_BY_HIGH_PRIORITY_ANNOUNCEMENT') } else {
        queue.active = null
        queues[groupDni] = queue
        saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
        startNextGroupAnnouncement(groupDni)
      }
      return
    }
    List<Map> pending = queue.pending instanceof List ? (List<Map>)queue.pending : []
    if(command == 'playHighPriorityTrack') { insertHighPriorityGroupAnnouncement(pending, item) }
    else { pending.add(item) }
    queue.pending = pending
    queues[groupDni] = queue
    saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
    logDebug("Queued group announcement ${correlationId} (${command}) for ${groupDni}; pending=${pending.size()}")
    startNextGroupAnnouncement(groupDni)
  }
}

void insertHighPriorityGroupAnnouncement(List<Map> pending, Map item) {
  Integer firstRegular = pending.findIndexOf { Map queued -> queued.command != 'playHighPriorityTrack' }
  pending.add(firstRegular < 0 ? pending.size() : firstRegular, item)
}

void startNextGroupAnnouncement(String groupDni) {
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : null
    if(queue == null || queue.active instanceof Map || queue.priorityActive instanceof Map) {
      // No watchdog clears queue.active; a long age here with pending items proves a stuck announcement.
      Map blocking = queue?.active instanceof Map ? (Map)queue.active : (queue?.priorityActive instanceof Map ? (Map)queue.priorityActive : null)
      if(blocking != null) {
        Long submittedAt = blocking.submittedAt instanceof Number ? ((Number)blocking.submittedAt).longValue() : null
        logTrace("Group announcement queue ${groupDni} blocked by active ${blocking.correlationId}: mode=${blocking.mode}, restorePending=${blocking.playbackRestorePending == true}, ageMs=${submittedAt != null ? now() - submittedAt : 'unknown'}, pending=${queue.pending instanceof List ? ((List)queue.pending).size() : 0}")
      }
      return
    }
    if(pendingGroupAssembly(groupDni) != null) { return }
    if(getActiveGroupOperation() != null) {
      logDebug("Deferring queued announcement for ${groupDni} while a Sonos group operation is active")
      runIn(2, 'startNextGroupAnnouncementCallback', [data: [groupDni: groupDni], overwrite: true])
      return
    }
    List<Map> pending = queue.pending instanceof List ? (List<Map>)queue.pending : []
    Long maxRetentionMs = getMaximumTtsRetentionMs()
    if(maxRetentionMs != null) {
      Long currentTime = now()
      List<Map> expired = pending.findAll { Map queuedItem ->
        Long submittedAt = queuedItem.submittedAt instanceof Number ? ((Number)queuedItem.submittedAt).longValue() : currentTime
        return currentTime - submittedAt > maxRetentionMs
      }
      if(expired) {
        pending.removeAll(expired)
        expired.each { Map queuedItem ->
          logDebug("Discarding expired queued announcement ${queuedItem.correlationId}; it exceeded the configured TTS retention")
        }
        queue.pending = pending
        queues[groupDni] = queue
        saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
      }
    }
    if(pending.isEmpty()) { queues.remove(groupDni); saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues); return }
    Map item = pending.remove(0)
    queue.active = item
    queue.pending = pending
    queues[groupDni] = queue
    saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
    scheduleGroupAnnouncementWatchdog(groupDni, item)

    Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
    ChildDeviceWrapper coordinator = rinconMap[item.coordinatorId?.toString()]
    List<ChildDeviceWrapper> players = normalizeGroupPlayerIds(item.playerIds).collect { String id -> rinconMap[id] }.findAll { it != null }
    if(coordinator == null || players.isEmpty()) {
      logWarn("Cannot start group announcement ${item.correlationId}: target devices are unavailable")
      finishGroupAnnouncement(groupDni, item.correlationId?.toString(), 'FAILED')
      return
    }
    dispatchGroupAnnouncementByPolicy(groupDni, queue, item, players, coordinator)
  }
}

String defaultGroupSourceCommand(String command, Boolean isTts) {
  if(command == 'playHighPriorityTrack') { return isTts ? 'playHighPriorityTTS' : 'playHighPriorityTrack' }
  if(command == 'enqueueLowPriorityTrack') { return 'enqueueLowPriorityTrack' }
  return isTts ? 'speak' : 'playTrackAndRestore'
}

/** Return the configured queued-TTS age limit, or null when retention is unlimited. */
Long getMaximumTtsRetentionMs() {
  String configuredValue = getAppPreference('maximumTtsRetention', '60')?.toString() ?: '60'
  if(configuredValue == 'unlimited') { return null }
  try {
    return Duration.ofMinutes(Long.parseLong(configuredValue)).toMillis()
  } catch(NumberFormatException ignored) {
    return Duration.ofHours(1).toMillis()
  }
}


Boolean playerSupportsAudioClip(ChildDeviceWrapper player) {
  if(player == null) { return false }
  String caps = player.getDataValue('capabilities')?.toString()
  return caps != null && caps.contains('AUDIO_CLIP')
}

Boolean allPlayersSupportAudioClip(List<ChildDeviceWrapper> players) {
  return players != null && !players.isEmpty() && players.every { ChildDeviceWrapper player ->
    playerSupportsAudioClip(player)
  }
}

Map resolveGroupAnnouncementDelivery(String announcementMode, List<ChildDeviceWrapper> players,
    ChildDeviceWrapper coordinator, Map queue = null, Boolean forceCoordinatorStream = false) {
  String transportStatus = coordinator.currentValue('transportStatus', true)?.toString()?.toLowerCase(Locale.ROOT)
  String currentAudioSource = getPlayerPlaybackSourceUri(coordinator)
  Map playbackActivity = getPlayerPlaybackActivity(coordinator, currentAudioSource)
  String playbackState = playbackActivity.playbackState?.toString()
  Boolean playing = playbackActivity.active == true
  Boolean exactTopology = isTargetRosterCurrentlyGrouped(players, coordinator.getDataValue('id')?.toString())
  if(queue != null) {
    Boolean playingPreviousAnnouncement = playing && queue.ownStreamUri?.toString() &&
        currentAudioSource == queue.ownStreamUri.toString()
    if(playingPreviousAnnouncement && queue.externalTakeover != true) { playing = false }
  }
  Boolean policyWantsClip = announcementMode == 'alwaysNonInterrupting' ||
      (announcementMode == 'automatic' && (playing || !exactTopology || isAirPlayAudioSource(currentAudioSource)))
  Boolean allSupportClip = allPlayersSupportAudioClip(players)
  // A coordinator stream reaches every member only while the roster is grouped; otherwise clip each capable player.
  List<ChildDeviceWrapper> clipPlayers = exactTopology ? (allSupportClip ? players : []) :
      players.findAll { ChildDeviceWrapper player -> playerSupportsAudioClip(player) }
  Boolean capabilityFallback = policyWantsClip && clipPlayers.isEmpty()
  Boolean useAudioClip = policyWantsClip && !clipPlayers.isEmpty() && forceCoordinatorStream != true
  return [
    useAudioClip: useAudioClip,
    policyWantsClip: policyWantsClip,
    allSupportClip: allSupportClip,
    clipPlayers: clipPlayers,
    capabilityFallback: capabilityFallback,
    exactTopology: exactTopology,
    playing: playing,
    playbackState: playbackState,
    transportStatus: transportStatus,
    currentAudioSource: currentAudioSource
  ]
}

void dispatchGroupAnnouncementByPolicy(String groupDni, Map queue, Map item,
    List<ChildDeviceWrapper> players, ChildDeviceWrapper coordinator, Map snapshot = null) {
  Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
  Boolean highPriority = item.command == 'playHighPriorityTrack'
  String sourceCommand = item.sourceCommand?.toString() ?: defaultGroupSourceCommand(item.command?.toString(), item.isTts == true)
  String announcementMode = getGroupAnnouncementModeForCommand(sourceCommand, highPriority)
  Map delivery = resolveGroupAnnouncementDelivery(announcementMode, players, coordinator, queue, item.forceCoordinatorStream == true)
  if(delivery.capabilityFallback == true) {
    logDebug("Group announcement ${item.correlationId} includes a player without audioClip support; falling back to coordinator stream")
  }
  if(delivery.useAudioClip == true) {
    item.mode = 'AUDIO_CLIP'
    String routeReason = announcementMode == 'alwaysNonInterrupting' ? 'app policy alwaysNonInterrupting' :
        (delivery.exactTopology == true ? "active source state=${delivery.playbackState ?: delivery.transportStatus}" : 'target players are not currently grouped together')
    logDebug("Starting group announcement ${item.correlationId} as synchronized per-player audioClip; ${routeReason}")
    List<ChildDeviceWrapper> clipPlayers = (List<ChildDeviceWrapper>)delivery.clipPlayers
    // Completion and the separate chime release wait only for the players that receive a clip.
    item.playerIds = clipPlayers.collect { ChildDeviceWrapper player -> player.getDataValue('id')?.toString() }.findAll { it }
    dispatchGroupAnnouncementClip(item, clipPlayers, highPriority)
  } else if(sourceCommand == 'playTrack') {
    item.mode = 'DIRECT_TRACK'
    String routeReason = announcementMode == 'alwaysCoordinatorStream' ? 'app policy alwaysCoordinatorStream' : 'playback is inactive and target topology is already grouped'
    if(delivery.exactTopology != true) { logDebug("Standard-stream playTrack ${item.correlationId} targets only the current coordinator because the target roster is not grouped") }
    logDebug("Starting group playTrack ${item.correlationId} as direct coordinator track; ${routeReason}")
    queues[groupDni] = queue
    saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
    coordinator.devicePlayTrack(item.uri as String, toBigDecimal(item.volume))
    completeGroupAnnouncementPlaybackRestore(groupDni, item.correlationId?.toString(), [restored: false, skipped: 'direct-track'])
    return
  } else {
    item.mode = 'COORDINATOR_STREAM'
    queue.ownStreamUri = item.uri
    String routeReason = announcementMode == 'alwaysCoordinatorStream' ? 'app policy alwaysCoordinatorStream' : 'playback is inactive and target topology is already grouped'
    if(delivery.exactTopology != true) { logDebug("Standard-stream announcement ${item.correlationId} targets only the current coordinator because the target roster is not grouped") }
    logDebug("Starting group announcement ${item.correlationId} as coordinator stream; ${routeReason}")
    coordinator.playerPlayGroupAnnouncementStream(item.uri as String, toBigDecimal(item.volume), item.correlationId as String, item.isTts == true)
  }
  queues[groupDni] = queue
  saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
}

/** Mode for a group device; commands whose earlier group behavior differed from players have their own default. */
String getGroupAnnouncementModeForCommand(String command, Boolean highPriority = false) {
  return getAnnouncementModeForCommand(command, highPriority, 'groupDefault')
}

String getAnnouncementModeForCommand(String command, Boolean highPriority = false, String defaultKey = 'playerDefault') {
  Map<String, String> spec = command ? ANNOUNCEMENT_COMMAND_SPECS.find { Map<String, String> entry -> entry.command == command } : null
  if(spec != null) {
    String configured = getAppPreference(spec.setting, null)?.toString()?.trim()
    if(configured in ANNOUNCEMENT_MODE_VALUES) { return configured }
    if(spec[defaultKey]) { return spec[defaultKey] }
  }
  String legacyKey = spec?.legacy ?: (highPriority ? 'highPriorityAnnouncementMode' : 'groupAnnouncementMode')
  String legacyConfigured = getAppPreference(legacyKey, 'alwaysNonInterrupting')?.toString()?.trim()
  return legacyConfigured in ANNOUNCEMENT_MODE_VALUES ? legacyConfigured : 'alwaysNonInterrupting'
}

Map<String, String> buildAnnouncementCommandModesMap() {
  Map<String, String> modes = [:]
  ANNOUNCEMENT_COMMAND_SPECS.each { Map<String, String> spec ->
    modes[spec.command] = getAnnouncementModeForCommand(spec.command, spec.legacy == 'highPriorityAnnouncementMode')
  }
  return modes
}




Boolean isTargetRosterCurrentlyGrouped(List<ChildDeviceWrapper> players, String coordinatorId) {
  List<String> targetIds = new TreeSet<String>(players.collect { ChildDeviceWrapper player ->
    player.getDataValue('id')?.toString()
  }.findAll { String id -> id }).toList()
  if(targetIds.size() < 2) { return targetIds.size() <= 1 }
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  String commonGroupId
  String commonCoordinatorId
  return targetIds.every { String playerId ->
    ChildDeviceWrapper player = rinconMap[playerId]
    List<String> members = normalizeGroupPlayerIds(getGroupOperationChildValue(player, 'groupPlayerIds')).sort()
    String groupId = getGroupOperationChildValue(player, 'groupId')?.toString()
    String liveCoordinatorId = getGroupOperationChildValue(player, 'groupCoordinatorId')?.toString()
    if(!commonGroupId) { commonGroupId = groupId; commonCoordinatorId = liveCoordinatorId }
    groupId && groupId == commonGroupId && liveCoordinatorId == commonCoordinatorId && members == targetIds
  }
}




Boolean isAirPlayAudioSource(String audioSource) {
  String normalized = audioSource?.toLowerCase(Locale.ROOT)
  return normalized?.contains('airplay:') == true || normalized?.contains('linein.airplay') == true
}


/** Queue direct player TTS so an active Sonos stream can be handed to a holder and restored. */


/**
 * The playback source announcement policy uses (AirPlay overlay, HDMI signal, own previous announcement stream): the
 * source the player last classified from its own AVTransport, held in the AVT memory. Until this code load has
 * received one (after a code save or hub restart), the persisted attribute that carries the transport source.
 */
String getPlayerPlaybackSourceUri(ChildDeviceWrapper player) {
  if(player == null) { return null }
  String dni = player.getDeviceNetworkId()?.toString()
  Map observed = dni ? getStoredAvtEvents(dni).find { Map event ->
    event?.name?.toString() == PLAYBACK_SOURCE_AVT_EVENT && event.containsKey('value')
  } : null
  if(observed != null) { return observed.value?.toString() }
  return getPersistedPlayerPlaybackSourceUri(player)
}

/** The published attribute holding the transport source; the only place announcement policy reads it. */
String getPersistedPlayerPlaybackSourceUri(ChildDeviceWrapper player) {
  // Until the first transport report after the upgrade sets transportURI, audioSource still holds the transport URI
  // the previous version published (the revision 7 seed can run before the new player driver is installed).
  return (player?.currentValue('transportURI', true) ?: player?.currentValue('audioSource', true))?.toString()
}

Map getPlayerPlaybackActivity(ChildDeviceWrapper player, String audioSource = null) {
  if(player == null) { return [active: false, signal: 'no-player'] }
  String playbackState = player.currentValue('status', true)?.toString()?.toUpperCase(Locale.ROOT)
  String transportStatus = player.currentValue('transportStatus', true)?.toString()?.toLowerCase(Locale.ROOT)
  String resolvedAudioSource = audioSource ?: getPlayerPlaybackSourceUri(player)
  Boolean hdmiSource = resolvedAudioSource?.startsWith('x-sonos-htastream:') == true
  String signalStatus = hdmiSource ? player.currentValue('audioSourceSignalStatus', true)?.toString() : null
  if(hdmiSource && signalStatus in ['signal', 'no-signal']) {
    Boolean activeSignal = signalStatus == 'signal'
    return [active: activeSignal, signal: activeSignal ? 'hdmi-signal' : 'hdmi-no-signal', playbackState: playbackState]
  }
  Boolean active = playbackState in ['PLAYING', 'BUFFERING'] || transportStatus == 'playing'
  return [active: active, signal: active ? 'device-playing-state' : 'device-idle-state', playbackState: playbackState]
}


















/** Resolve the shared announcement policy for an individual player. */


void dispatchGroupAnnouncementClip(Map item, List<ChildDeviceWrapper> players, Boolean highPriority) {
  String correlationId = item.correlationId as String
  Integer duration = (item.duration ?: 0) as Integer
  String chimeSettingKey = highPriority ? 'chimeBeforeHighPriorityTTS' : 'chimeBeforeStandardPriorityTTS'
  Boolean chimeBeforeTTS = item.isTts == true && item.containsKey(chimeSettingKey) &&
      item[chimeSettingKey] == true
  Boolean separateChimeEnabled = getAppPreference('queueChimeSeparatelyFromTTS', false) == true ||
      getAppPreference('queueChimeSeparatelyFromTTS', false)?.toString() == 'true'
  Boolean separateChime = separateChimeEnabled && item.isTts == true && chimeBeforeTTS
  item.chimePhase = separateChime
  String playerNames = players.collect { ChildDeviceWrapper player ->
    "${player.displayName} (${player.getDataValue('id')})"
  }.join(', ')
  logDebug("Queueing group audioClip ${correlationId} for players: ${playerNames}")
  List<Map> queuedItems = []
  players.each { ChildDeviceWrapper player ->
    String playerId = player.getDataValue('id')?.toString()
    if(chimeBeforeTTS) {
      queuedItems.add([correlationId: UUID.randomUUID().toString(),
        groupCorrelationId: separateChime ? correlationId : null, groupCleanupId: correlationId, playerId: playerId,
        uri: null, volume: toBigDecimal(item.volume), duration: 8,
        priority: highPriority ? 'HIGH' : 'REGULAR', clipType: 'CHIME',
        applyTtsBoost: true, origin: 'group-chime', submittedAt: now()])
    }
    if(!separateChime) {
      queuedItems.add([correlationId: UUID.randomUUID().toString(),
        groupCorrelationId: correlationId, playerId: playerId, uri: item.uri?.toString(),
        volume: toBigDecimal(item.volume), duration: duration,
        priority: highPriority ? 'HIGH' : 'REGULAR', applyTtsBoost: item.isTts == true,
        origin: item.isTts == true ? 'group-tts' : 'group-track', submittedAt: now()])
    }
  }
  enqueuePlayerAudioClipItems(queuedItems, true)
  logDebug("Queued group audioClip ${correlationId} on ${players.size()} players")
}

void handleGroupAnnouncementProgress(ChildDeviceWrapper player, Map payload) {
  synchronized(appLock('work')) {
    String correlationId = payload.correlationId?.toString()
    String phase = payload.phase?.toString()
    if(!correlationId || !phase) { return }
    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    String playerId = payload.playerId?.toString() ?: player?.getDataValue('id')?.toString()
    String groupDni = payload.groupDni?.toString()
    if(!groupDni) {
      groupDni = queues.find { String dni, Map q ->
        Map activeItem = q?.active instanceof Map ? (Map)q.active : null
        Map priorityItem = q?.priorityActive instanceof Map ? (Map)q.priorityActive : null
        Map matchedItem = activeItem?.correlationId?.toString() == correlationId ? activeItem : priorityItem
        matchedItem?.correlationId?.toString() == correlationId &&
            normalizeGroupPlayerIds(matchedItem.playerIds).contains(playerId)
      }?.key
    }
    if(!groupDni) { return }
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : null
    Map priorityActive = queue?.priorityActive instanceof Map ? (Map)queue.priorityActive : null
    Boolean isPrioritySidecar = priorityActive?.correlationId?.toString() == correlationId
    Map active = isPrioritySidecar ? priorityActive : (queue?.active instanceof Map ? (Map)queue.active : null)
    if(active == null || active.correlationId?.toString() != correlationId) {
      logDebug("Ignoring stale group announcement callback ${correlationId} from ${playerId ?: 'unknown player'}")
      return
    }
    if(phase == 'INTERRUPTED' && payload.externalPlayback == true) {
      if(isPrioritySidecar) {
        logDebug("High priority audioClip announcement ${correlationId} was interrupted by external playback")
        queue.remove('priorityActive')
        queues[groupDni] = queue
        saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
        return
      }
      queue.externalTakeover = true
      queue.externalSourceUri = payload.replacementUri?.toString()
      logDebug("Received coordinator takeover correlation=${correlationId}, player=${player.getDataValue('id')}, playbackState=${payload.playbackState}, sourceUri=${payload.sourceUri}, replacementUri=${payload.replacementUri}; pending=${queue.pending?.size() ?: 0}")
      logDebug("Coordinator stream ${correlationId} was interrupted by external playback; queued Automatic announcements will use audioClip while it remains active")
      queues[groupDni] = queue
      saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
      finishGroupAnnouncement(groupDni, correlationId, 'INTERRUPTED_BY_EXTERNAL_PLAYBACK')
      return
    }
    if(phase == 'PLAYBACK_RESTORED') {
      completeGroupAnnouncementPlaybackRestore(groupDni, correlationId, payload)
      return
    }
    if(payload.clipType == 'CHIME' && active.chimePhase != true) {
      // A chime that finishes after the TTS phase began must not count toward the TTS completion.
      logDebug("Ignoring late chime ${phase} from ${playerId ?: 'unknown player'} for group announcement ${correlationId}")
      return
    }
    Map<String, String> statuses = active.playerStatuses instanceof Map ? (Map<String, String>)active.playerStatuses : [:]
    if(playerId) { statuses[playerId] = phase; active.playerStatuses = statuses }
    logDebug("Group announcement ${correlationId} callback from ${playerId ?: 'unknown player'}: ${phase}; observed=${statuses}")
    if(phase == 'ACTIVE') {
    }
    String mode = active.mode?.toString()
    String coordinatorId = active.coordinatorId?.toString()
    logDebug("Group announcement ${correlationId} progress routing: mode=${mode ?: 'unset'}, coordinator=${coordinatorId ?: 'unset'}, callbackPlayer=${playerId ?: 'unset'}, phase=${phase}")
    if(mode != 'AUDIO_CLIP') {
      if(playerId == coordinatorId && phase in ['DONE', 'FAILED']) {
        finishGroupAnnouncement(groupDni, correlationId, phase)
      }
    } else {
      List<String> expected = normalizeGroupPlayerIds(active.playerIds)
      if(phase == 'FAILED' || phase == 'DISMISSED') { statuses[playerId] = 'DONE' }
      // INTERRUPTED is not terminal here: HIGH priority clips suspend regular
      // clips and the player driver reports ACTIVE again when it resumes them.
      if(phase in ['DONE', 'FAILED', 'DISMISSED'] && active.audioClipCompletionGraceStarted != true) {
        active.audioClipCompletionGraceStarted = true
        queues[groupDni] = queue
        saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
        runInMillis(1000, 'completeGroupAnnouncementAfterAudioClipGrace', [overwrite: false,
          data: [groupDni: groupDni, correlationId: correlationId]])
        logDebug("Started one-second completion grace for group audioClip ${correlationId}")
      }
    }
    queues[groupDni] = queue
    saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
  }
}

/** Give delayed group-member audioClip callbacks one second before advancing the group queue. */
void completeGroupAnnouncementAfterAudioClipGrace(Map data = null) {
  synchronized(appLock('work')) {
    String groupDni = data?.groupDni?.toString()
    String correlationId = data?.correlationId?.toString()
    if(!groupDni || !correlationId) { return }
    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : null
    Map priorityActive = queue?.priorityActive instanceof Map ? (Map)queue.priorityActive : null
    Boolean isPrioritySidecar = priorityActive?.correlationId?.toString() == correlationId
    Map active = isPrioritySidecar ? priorityActive : (queue?.active instanceof Map ? (Map)queue.active : null)
    if(active == null || active.correlationId?.toString() != correlationId || active.mode?.toString() != 'AUDIO_CLIP') { return }

    List<String> expected = normalizeGroupPlayerIds(active.playerIds)
    Map<String, String> statuses = active.playerStatuses instanceof Map
        ? (Map<String, String>)active.playerStatuses : [:]
    List<String> missing = expected.findAll { String id -> !(statuses[id] in ['DONE', 'FAILED', 'DISMISSED']) }
    if(missing) {
      logWarn("Group audioClip ${correlationId} completion grace expired; continuing without terminal callbacks from ${missing}")
      missing.each { String id -> statuses[id] = 'FAILED' }
      active.playerStatuses = statuses
    }

    if(active.chimePhase == true) {
      Map<String, String> ttsStatuses = [:]
      statuses.each { String id, String status ->
        if(status == 'DISMISSED') { ttsStatuses[id] = 'DISMISSED' }
      }
      active.chimePhase = false
      // The chime spent the one-shot completion grace; the TTS phase needs its own or its completion is never acted on.
      active.remove('audioClipCompletionGraceStarted')
      active.waitingForSynchronizedTTSRelease = true
      active.playerStatuses = ttsStatuses
      queues[groupDni] = queue
      saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
      runInMillis(100, 'releaseGroupAnnouncementTTSAfterChime', [overwrite: true,
        data: [groupDni: groupDni, correlationId: correlationId]])
      return
    }
    if(isPrioritySidecar) {
      queue.remove('priorityActive')
      queues[groupDni] = queue
      saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
      if(!(queue.active instanceof Map)) {
        runInMillis(1, 'startNextGroupAnnouncementCallback', [data: [groupDni: groupDni], overwrite: false])
      }
      return
    }
    finishGroupAnnouncement(groupDni, correlationId, 'DONE')
  }
}

/** After the group chime phase completes, release each queued TTS clip in a second coordinated pass. */
void releaseGroupAnnouncementTTSAfterChime(Map data = null) {
  synchronized(appLock('work')) {
    String groupDni = data?.groupDni?.toString()
    String correlationId = data?.correlationId?.toString()
    if(!groupDni || !correlationId) { return }
    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : null
    Map priorityItem = queue?.priorityActive instanceof Map ? (Map)queue.priorityActive : null
    Boolean prioritySidecar = priorityItem?.correlationId?.toString() == correlationId
    Map item = prioritySidecar ? priorityItem : (queue?.active instanceof Map ? (Map)queue.active : null)
    if(item?.correlationId?.toString() != correlationId || item.waitingForSynchronizedTTSRelease != true) { return }
    item.waitingForSynchronizedTTSRelease = false
    Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
    List<ChildDeviceWrapper> players = normalizeGroupPlayerIds(item.playerIds)
        .collect { String id -> rinconMap[id] }.findAll { it != null }
    if(!correlationId || !players) {
      logWarn("Cannot release synchronized TTS after chime for ${correlationId ?: groupDni}; group players are unavailable")
      if(prioritySidecar) {
        queue.remove('priorityActive')
        queues[groupDni] = queue
        saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
      }
      else { finishGroupAnnouncement(groupDni, correlationId, 'FAILED') }
      return
    }
    logDebug("Releasing synchronized TTS ${correlationId} after all group chimes completed")
    List<Map> queuedItems = players.collect { ChildDeviceWrapper player ->
      [correlationId: UUID.randomUUID().toString(), groupCorrelationId: correlationId,
        playerId: player.getDataValue('id')?.toString(), uri: item.uri?.toString(),
        volume: toBigDecimal(item.volume), duration: item.duration,
        priority: prioritySidecar ? 'HIGH' : 'REGULAR', applyTtsBoost: item.isTts == true,
        origin: item.isTts == true ? 'group-tts' : 'group-track', submittedAt: now()]
    }
    enqueuePlayerAudioClipItems(queuedItems, true)
    queues[groupDni] = queue
    saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
  }
}

void finishGroupAnnouncement(String groupDni, String correlationId, String reason) {
  // The coordinator driver is called only after appLock('work') is released: holding the lock across a
  // synchronous driver call can block a driver callback that needs the same lock.
  ChildDeviceWrapper restoreTarget = null
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : null
    if(queue?.active?.correlationId?.toString() != correlationId) { return }
    Map active = queue.active instanceof Map ? (Map)queue.active : null
    logDebug("Group announcement ${correlationId} finished (${reason}) for ${groupDni}")
    if(!(active.mode?.toString() in ['AUDIO_CLIP', 'DIRECT_TRACK']) && reason != 'INTERRUPTED_BY_EXTERNAL_PLAYBACK' &&
        reason != 'SUPERSEDED_BY_HIGH_PRIORITY_ANNOUNCEMENT') {
      ChildDeviceWrapper coordinator = buildRinconMap()[active.coordinatorId?.toString()]
      if(coordinator != null) {
        active.playbackRestorePending = true
        queues[groupDni] = queue
        saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
        logDebug("Restoring coordinator playback for ${correlationId} after ${reason}")
        restoreTarget = coordinator
      } else {
        logWarn("Cannot restore playback for ${correlationId}: coordinator is unavailable")
      }
    }
    if(restoreTarget == null) {
      completeGroupAnnouncementPlaybackRestore(groupDni, correlationId, [restored: false, skipped: reason])
    }
  }
  if(restoreTarget != null) {
    // The player reports PLAYBACK_RESTORED when its restore flow ends. If that callback is dropped, this releases the queue.
    runIn(GROUP_ANNOUNCEMENT_RESTORE_TIMEOUT_SECONDS, 'groupAnnouncementRestoreTimeout', [overwrite: false,
      data: [groupDni: groupDni, correlationId: correlationId]])
    try {
      restoreTarget.restoreGroupAnnouncementPlayback(correlationId)
    } catch(Exception e) {
      logWarn("Coordinator playback restore for ${correlationId} failed: ${e.message}")
      completeGroupAnnouncementPlaybackRestore(groupDni, correlationId, [restored: false, skipped: 'restore-call-failed'])
    }
  }
}

/**
 * An announcement that never reports a terminal phase (DONE, FAILED, DISMISSED) would hold the group queue forever.
 * The deadline is the announced duration plus a margin; an unknown duration gets a long fixed ceiling.
 */
void scheduleGroupAnnouncementWatchdog(String groupDni, Map item) {
  String correlationId = item?.correlationId?.toString()
  if(!groupDni || !correlationId) { return }
  Integer seconds = announcementWatchdogSeconds((item.duration ?: 0) as Integer)
  runIn(seconds, 'groupAnnouncementWatchdog', [overwrite: false, data: [groupDni: groupDni, correlationId: correlationId, seconds: seconds]])
}

@CompileStatic
Integer announcementWatchdogSeconds(Integer duration) {
  return duration > 0
      ? (int)Math.min(Integer.MAX_VALUE, duration.longValue() + GROUP_ANNOUNCEMENT_WATCHDOG_MARGIN_SECONDS)
      : GROUP_ANNOUNCEMENT_WATCHDOG_UNKNOWN_DURATION_SECONDS
}

/** Release a group announcement that outlived its deadline without a terminal callback. */
void groupAnnouncementWatchdog(Map data = null) {
  String groupDni = data?.groupDni?.toString()
  String correlationId = data?.correlationId?.toString()
  if(!groupDni || !correlationId) { return }
  Boolean finishActive = false
  Map<String, Map> stuckClips = [:]
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : null
    Map priorityActive = queue?.priorityActive instanceof Map ? (Map)queue.priorityActive : null
    Map active = queue?.active instanceof Map ? (Map)queue.active : null
    Boolean sidecar = priorityActive?.correlationId?.toString() == correlationId
    // A restore already under way has its own timeout.
    if(!sidecar && (active?.correlationId?.toString() != correlationId || active.playbackRestorePending == true)) { return }
    logWarn("Group announcement ${correlationId} reported no completion within ${data?.seconds}s; releasing ${sidecar ? 'its high priority clip' : 'the group announcement queue'} for ${groupDni}")
    // A clip whose terminal status was dropped is still active in its player's queue and would block every later clip.
    // Queued clips of this announcement are dropped so they do not play after the group has been released.
    Map<String, Map> clipQueues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
    clipQueues.each { Object playerId, Object value ->
      if(!(value instanceof Map)) { return }
      Map playerQueue = (Map)value
      if(audioClipOwnerId(playerQueue.active) == correlationId) { stuckClips[playerId.toString()] = (Map)playerQueue.active }
      // A regular clip preempted by a high-priority one waits in 'suspended' and would be resumed after it.
      if(audioClipOwnerId(playerQueue.suspended) == correlationId) { playerQueue.remove('suspended') }
      ['regular', 'high'].each { String key ->
        if(playerQueue[key] instanceof List) { ((List)playerQueue[key]).removeAll { Object queued -> audioClipOwnerId(queued) == correlationId } }
      }
    }
    saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, clipQueues)
    finishActive = !sidecar
  }
  // Retiring a clip dispatches the player's next clip through the normal completion path.
  stuckClips.each { String playerId, Map clip -> completePlayerAudioClip(playerId, clip, 'TIMEOUT') }
  // The group is released explicitly: the completion path may already be spent, for example after a separate chime.
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : null
    if(queue?.priorityActive instanceof Map && ((Map)queue.priorityActive).correlationId?.toString() == correlationId) {
      queue.remove('priorityActive')
      queues[groupDni] = queue
      saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
      if(!(queue.active instanceof Map)) {
        runInMillis(1, 'startNextGroupAnnouncementCallback', [data: [groupDni: groupDni], overwrite: false])
      }
    }
  }
  // finishGroupAnnouncement may call the coordinator, so it runs after appLock('work') is released.
  if(finishActive) { finishGroupAnnouncement(groupDni, correlationId, 'WATCHDOG_TIMEOUT') }
}

/** The group announcement a clip belongs to, whether or not its completion counts toward that announcement. */
String audioClipOwnerId(Object clip) {
  return clip instanceof Map ? (((Map)clip).groupCorrelationId ?: ((Map)clip).groupCleanupId)?.toString() : null
}

/** Release a group announcement whose coordinator never reported PLAYBACK_RESTORED, so queued announcements can run. */
void groupAnnouncementRestoreTimeout(Map data = null) {
  String groupDni = data?.groupDni?.toString()
  String correlationId = data?.correlationId?.toString()
  if(!groupDni || !correlationId) { return }
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : null
    Map active = queue?.active instanceof Map ? (Map)queue.active : null
    if(active == null || active.correlationId?.toString() != correlationId || active.playbackRestorePending != true) { return }
    logWarn("Coordinator playback restore for ${correlationId} did not report within ${GROUP_ANNOUNCEMENT_RESTORE_TIMEOUT_SECONDS}s; releasing the group announcement queue for ${groupDni}")
    completeGroupAnnouncementPlaybackRestore(groupDni, correlationId, [restored: false, skipped: 'restore-timeout'])
  }
}

void completeGroupAnnouncementPlaybackRestore(String groupDni, String correlationId, Map payload = [:]) {
  synchronized(appLock('work')) {
    Map<String, Map> queues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Map queue = queues[groupDni] instanceof Map ? (Map)queues[groupDni] : null
    if(queue?.active?.correlationId?.toString() != correlationId) { return }
    logDebug("Coordinator playback restore completed for ${correlationId}: restored=${payload?.restored}")
    queue.active = null
    queues[groupDni] = queue
    saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, queues)
    runInMillis(1, 'startNextGroupAnnouncementCallback', [data: [groupDni: groupDni], overwrite: false])
  }
}

void startNextGroupAnnouncementCallback(Map data = null) {
  String groupDni = data?.groupDni?.toString()
  if(groupDni) { startNextGroupAnnouncement(groupDni) }
}

/** Handle requests sent directly by a child group driver. */
Boolean groupAppRequest(Map request) {
  checkCodeRevision()
  if(!(request instanceof Map) || request.channel != 'groupAppRequest') {
    logDebug("Ignoring invalid group app request channel=${request?.channel ?: 'unknown'}")
    return false
  }
  String groupDni = request.groupDni?.toString()
  if(!groupDni || getChildDevice(groupDni) == null) {
    logDebug("Ignoring group app request action=${request.action ?: request.command ?: 'unknown'}, requestId=${request.requestId ?: 'unknown'}, sourceDni=${groupDni ?: 'unknown'}, owned=${groupDni ? getChildDevice(groupDni) != null : false}")
    return false
  }
  Long requestAgeMs = request.createdAt != null
      ? Math.max(0L, now() - (request.createdAt as Long)) : -1L
  logDebug("Received group app request action=${request.action ?: request.command ?: 'unknown'}, requestId=${request.requestId ?: 'unknown'}, sourceDni=${groupDni}, sequence=${request.sequence ?: 'unknown'}, ageMs=${requestAgeMs}")
  // Volume, mute and refresh commands carry the device's volume settings; caching them here seeds groups that
  // predate the settings snapshot without the app ever calling into a group device from its own gate.
  if(request.args instanceof Map && mergeGroupVolumePreferences(groupDni, (Map)request.args)) {
    queueVolumeRecalculation([], [groupDni], false)
  }
  return acceptGroupCommandRequest(request)
}

/** Validate a group command request and process it from a new execution; absolute commands are latest-wins. */
Boolean acceptGroupCommandRequest(Map request) {
  if(!(request instanceof Map)) {
    return false
  }

  String groupDni = request?.groupDni as String
  String command = request?.command as String
  if(request?.action?.toString() == 'initializationPurge' && groupDni && getChildDevice(groupDni) != null) {
    clearPendingCommandsForDevice(groupDni)
    return true
  }
  if(!groupDni || !command) {
    logWarn("Ignoring group command request with invalid target or command: ${JsonOutput.toJson(request)}")
    return false
  }
  if(isRequestOlderThanDeviceCommandClear(groupDni, request.createdAt)) {
    logDebug("Ignoring stale group command request ${request.requestId ?: 'unknown'} from before initialization for ${groupDni}")
    return false
  }
  // Child drivers call the parent directly; still verify ownership before dispatch.
  if(getChildDevice(groupDni) == null) {
    logDebug("Ignoring group command ${command} (${request?.requestId ?: 'no request ID'}) for unowned group ${groupDni}")
    return false
  }
  String family = commandOrderFamily(command)
  if(family != null && !acceptSequence("cmd:${groupDni}:${family}".toString(), request.epoch, request.sequence)) {
    logDebug("Dropping superseded group command ${command} (${request.requestId ?: 'unknown'}) for ${groupDni}")
    return true
  }
  // Callbacks run in parallel and take the work lock in any order, so a group activation followed by Play
  // could run Play first. Requests wait in an arrival-ordered inbox keyed by GUID; each callback drains
  // through its own key so a dropped callback can never leave the group permanently one command behind.
  Map queuedRequest = new LinkedHashMap(request)
  String inboxKey = enqueueGroupCommandInbox(groupDni, queuedRequest)
  runInMillis(1, 'processGroupCommandRequest', [overwrite: false,
    data: [request: new LinkedHashMap(queuedRequest), groupDni: groupDni, inboxKey: inboxKey, inbox: true]])
  return true
}

String enqueueGroupCommandInbox(String groupDni, Map request) {
  return (String)withMemoryMap(GROUP_COMMAND_INBOX_MEMORY_KEY) { Map<String, Map> inbox ->
    Map<String, Map> entries = inbox[groupDni] instanceof Map ? (Map<String, Map>)inbox[groupDni] : new LinkedHashMap<String, Map>()
    String key = request?.requestId?.toString()?.trim()
    if(!key || entries.containsKey(key)) { key = UUID.randomUUID().toString() }
    entries.put(key, [request: request, enqueuedAt: now()])
    inbox[groupDni] = entries
    return key
  }
}

/**
 * Remove and return all queued commands for a group up to and including inboxKey, in arrival order.
 * If inboxKey is already absent, an earlier callback already drained it and this callback is a no-op.
 * Stale preceding entries whose callbacks were lost long ago are expired instead of replayed.
 */
List<Map> takeGroupCommandInboxThrough(String groupDni, String inboxKey) {
  if(!groupDni) { return [] }
  List<Map> expired = []
  Long currentTime = now()
  List<Map> ready = (List<Map>)withMemoryMap(GROUP_COMMAND_INBOX_MEMORY_KEY) { Map<String, Map> inbox ->
    Map<String, Map> entries = inbox[groupDni] instanceof Map ? (Map<String, Map>)inbox[groupDni] : null
    if(entries == null || entries.isEmpty()) { return [] }
    if(inboxKey && !entries.containsKey(inboxKey)) { return [] }
    List<Map> drained = []
    for(String key in new ArrayList<String>(entries.keySet())) {
      Map record = entries.remove(key)
      Map req = record?.request instanceof Map ? (Map)record.request : record
      Long enqueuedAt = record?.enqueuedAt instanceof Number ? ((Number)record.enqueuedAt).longValue() : null
      Boolean isTarget = inboxKey != null && key == inboxKey
      if(!isTarget && enqueuedAt != null && (currentTime - enqueuedAt) > GROUP_COMMAND_INBOX_STALE_MS) {
        if(req != null) {
          expired.add([key: key, request: req, ageMs: currentTime - enqueuedAt])
          // Retire the sequence without replaying the expired announcement.
          if(req.announcementSequence != null) { drained.add(req + [inboxExpired: true]) }
        }
      } else if(req != null) {
        drained.add(req)
      }
      if(isTarget) { break }
    }
    if(entries.isEmpty()) { inbox.remove(groupDni) }
    return drained
  }
  expired.each { Map dropped ->
    Map req = (Map)dropped.request
    logWarn("Discarding orphaned group command ${req.command ?: 'unknown'} (${dropped.key}) for ${groupDni}; inbox entry aged ${dropped.ageMs}ms without running")
  }
  return ready
}

/**
 * Drop commands and announcements owned by a child whose driver is explicitly
 * initializing. The driver invokes this before requesting its initialization
 * turn, so none of the old work can be replayed during recovery.
 */
void clearPendingCommandsForDevice(String deviceDni) {
  synchronized(appLock('work')) {
    if(!deviceDni) { return }

    withMemoryMap(DEVICE_COMMAND_CLEAR_TIMES_STATE_KEY) { Map<String, Map> clearTimes ->
      clearTimes[deviceDni] = [at: now()]
    }

    List<Map> deferredGroups = atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY] instanceof List
        ? (List<Map>)atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY] : []
    withMemoryMap(GROUP_COMMAND_INBOX_MEMORY_KEY) { Map<String, Map> inbox -> inbox.remove(deviceDni) }
    appMemoryMap(GROUP_ANNOUNCEMENT_SUBMISSIONS_KEY).remove(deviceDni)
    cancelPendingGroupAssemblies(deviceDni, [])
    deferredGroups = deferredGroups.findAll { Map request -> request.groupDni?.toString() != deviceDni }
    if(deferredGroups.isEmpty()) { atomicState.remove(DEFERRED_GROUP_COMMANDS_STATE_KEY) }
    else { atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY] = deferredGroups }

    List<Map> deferredPlayers = atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] instanceof List
        ? (List<Map>)atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] : []
    deferredPlayers = deferredPlayers.findAll { Map request -> request.playerDni?.toString() != deviceDni }
    if(deferredPlayers.isEmpty()) { atomicState.remove(DEFERRED_PLAYER_COMMANDS_STATE_KEY) }
    else { atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] = deferredPlayers }

    ChildDeviceWrapper child = getChildDevice(deviceDni)
    String playerId = child?.getDataValue('id')?.toString()
    Map<String, Map> announcementQueues = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)
    Set<String> clearedAnnouncementIds = new LinkedHashSet<String>()
    if(announcementQueues[deviceDni] instanceof Map) {
      Map removedQueue = announcementQueues.remove(deviceDni)
      [removedQueue?.active, removedQueue?.priorityActive].each { Map item ->
        if(item != null) { clearPendingAnnouncementCommands(item) }
        if(item?.correlationId) { clearedAnnouncementIds.add(item.correlationId.toString()) }
      }
      ((removedQueue?.pending instanceof List) ? (List<Map>)removedQueue.pending : []).each { Map item ->
        clearPendingAnnouncementCommands(item)
        if(item?.correlationId) { clearedAnnouncementIds.add(item.correlationId.toString()) }
      }
    }
    if(playerId) {
      new ArrayList<String>(announcementQueues.keySet()).each { String groupDni ->
        Map queue = announcementQueues[groupDni] instanceof Map ? (Map)announcementQueues[groupDni] : null
        if(queue == null) { return }
        ['active', 'priorityActive'].each { String slot ->
          Map item = queue[slot] instanceof Map ? (Map)queue[slot] : null
          if(item != null && normalizeGroupPlayerIds(item.playerIds).contains(playerId)) {
            clearPendingAnnouncementCommands(item)
            if(item.correlationId) { clearedAnnouncementIds.add(item.correlationId.toString()) }
            queue.remove(slot)
          }
        }
        List<Map> queuedAnnouncements = queue.pending instanceof List ? (List<Map>)queue.pending : []
        List<Map> retainedAnnouncements = queuedAnnouncements.findAll { Map item ->
          Boolean targeted = normalizeGroupPlayerIds(item.playerIds).contains(playerId)
          if(targeted) {
            clearPendingAnnouncementCommands(item)
            if(item.correlationId) { clearedAnnouncementIds.add(item.correlationId.toString()) }
          }
          return !targeted
        }
        if(retainedAnnouncements.isEmpty() && !(queue.active instanceof Map) && !(queue.priorityActive instanceof Map)) {
          announcementQueues.remove(groupDni)
        } else {
          queue.pending = retainedAnnouncements
        }
      }
    }
    if(announcementQueues.isEmpty()) { appMemory().remove(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY) }
    else { saveAppMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY, announcementQueues) }

    logDebug("Cleared parent-app pending commands for ${deviceDni}; discardedAnnouncements=${clearedAnnouncementIds.size()}")
  }
}

void clearPendingAnnouncementCommands(Map item) {
  synchronized(appLock('work')) {
    if(!(item instanceof Map)) { return }
    String correlationId = item.correlationId?.toString()
    if(!correlationId) { return }
    Map<String, Map> queues = appMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY)
    normalizeGroupPlayerIds(item.playerIds).each { String playerId ->
      Map queue = queues[playerId] instanceof Map ? (Map)queues[playerId] : null
      if(queue == null) { return }
      ['regular', 'high'].each { String priorityQueue ->
        List<Map> pending = queue[priorityQueue] instanceof List ? (List<Map>)queue[priorityQueue] : []
        queue[priorityQueue] = pending.findAll { Map queued ->
          queued?.correlationId?.toString() != correlationId &&
              queued?.groupCorrelationId?.toString() != correlationId
        }
      }
      ['active', 'suspended'].each { String slot ->
        Map active = queue[slot] instanceof Map ? (Map)queue[slot] : null
        if(active?.correlationId?.toString() == correlationId ||
            active?.groupCorrelationId?.toString() == correlationId) { queue.remove(slot) }
      }
      if(!(queue.active instanceof Map) && !(queue.suspended instanceof Map) &&
          ((List)queue.regular).isEmpty() && ((List)queue.high).isEmpty()) {
        queues.remove(playerId)
      } else { queues[playerId] = queue }
    }
    if(queues.isEmpty()) { appMemory().remove(AUDIO_CLIP_QUEUES_STATE_KEY) }
    else { saveAppMemoryMap(AUDIO_CLIP_QUEUES_STATE_KEY, queues) }
  }
}

Boolean isRequestOlderThanDeviceCommandClear(String deviceDni, Object createdAt) {
  if(!deviceDni || createdAt == null) { return false }
  try {
    Map cleared = memoryMapCopy(DEVICE_COMMAND_CLEAR_TIMES_STATE_KEY)[deviceDni]
    Long clearedAt = cleared?.at?.toString()?.toLong()
    Long requestCreatedAt = createdAt.toString().toLong()
    return clearedAt != null && requestCreatedAt <= clearedAt
  } catch(Exception ignored) {
    return false
  }
}

void processGroupCommandRequest(Map data) {
  synchronized(appLock('work')) {
    if(data?.inbox == true) {
      String targetGroupDni = data.groupDni?.toString() ?:
          (data.request instanceof Map ? ((Map)data.request).groupDni?.toString() : null)
      String inboxKey = data.inboxKey?.toString()
      List<Map> requests = takeGroupCommandInboxThrough(targetGroupDni, inboxKey)
      requests.each { Map queuedRequest ->
        if(queuedRequest.announcementSequence != null) {
          receiveOrderedGroupAnnouncement(targetGroupDni, queuedRequest)
        } else {
          executeGroupCommandRequest(queuedRequest)
        }
      }
      return
    }
    Map request = data?.request instanceof Map ? (Map)data.request : null
    executeGroupCommandRequest(request)
  }
}

/** Called under appLock('work'). Each priority has its own driver submission sequence. */
void receiveOrderedGroupAnnouncement(String groupDni, Map request) {
  if(!(request?.epoch instanceof Number) || !(request.createdAt instanceof Number) ||
      !(request.announcementSequence instanceof Number)) { return }
  Long createdAt = request.createdAt as Long
  if(isRequestOlderThanDeviceCommandClear(groupDni, createdAt)) { return }
  Long epoch = request.epoch as Long
  Long sequence = request.announcementSequence as Long
  if(sequence < 1L) { return }
  String priority = request.command == 'playHighPriorityTrack' ? 'high' : 'normal'
  Map streams = appMemoryMap(GROUP_ANNOUNCEMENT_SUBMISSIONS_KEY)
  Map priorities = (Map)streams[groupDni]
  if(priorities == null) {
    priorities = [:]
    streams[groupDni] = priorities
  }
  Map stream = (Map)priorities[priority]
  if(stream != null && epoch < (stream.epoch as Long)) { return }
  if(stream == null || epoch > (stream.epoch as Long)) {
    stream = [epoch: epoch, next: 1L, pending: [:]]
    priorities[priority] = stream
  }
  if(sequence < (stream.next as Long)) { return }
  Long previousAt = request.previousAnnouncementAt instanceof Number ? request.previousAnnouncementAt as Long : null
  if(previousAt != null && sequence > (stream.next as Long) &&
      ((createdAt >= GROUP_ANNOUNCEMENT_APP_LOADED_AT && previousAt < GROUP_ANNOUNCEMENT_APP_LOADED_AT) ||
        isRequestOlderThanDeviceCommandClear(groupDni, previousAt))) {
    stream.next = sequence
    stream.remove('gap')
  }
  Map pending = (Map)stream.pending
  if(!pending.containsKey(sequence)) { pending[sequence] = request }
  drainOrderedGroupAnnouncements(groupDni, priority, stream)
}

void drainOrderedGroupAnnouncements(String groupDni, String priority, Map stream) {
  Map pending = (Map)stream.pending
  Long next = stream.next as Long
  while(pending.containsKey(next)) {
    Map request = (Map)pending.remove(next)
    next++
    stream.next = next
    stream.remove('gap')
    if(request.inboxExpired != true) { executeGroupCommandRequest(request) }
  }
  if(!pending.isEmpty() && !stream.gap) {
    String gap = UUID.randomUUID().toString()
    stream.gap = gap
    runIn(GROUP_ANNOUNCEMENT_GAP_SECONDS, 'groupAnnouncementSubmissionGap', [overwrite: false,
      data: [groupDni: groupDni, priority: priority, gap: gap]])
  }
}

/** Bound the wait if a submission never reaches the app. Late arrivals for skipped numbers are dropped. */
void groupAnnouncementSubmissionGap(Map data) {
  String groupDni = data?.groupDni?.toString()
  String priority = data?.priority?.toString()
  String gap = data?.gap?.toString()
  if(!groupDni || !priority || !gap) { return }
  synchronized(appLock('work')) {
    Map priorities = (Map)appMemoryMap(GROUP_ANNOUNCEMENT_SUBMISSIONS_KEY)[groupDni]
    Map stream = (Map)priorities?.get(priority)
    if(stream?.gap != gap) { return }
    stream.remove('gap')
    Map pending = (Map)stream.pending
    if(!pending) { return }
    Long first = pending.keySet().min() as Long
    logWarn("Group announcement submission gap for ${groupDni}, priority=${priority}: expected ${stream.next}, resuming at ${first}")
    stream.next = first
    drainOrderedGroupAnnouncements(groupDni, priority, stream)
  }
}

void executeGroupCommandRequest(Map request) {
    String groupDni = request?.groupDni as String
    String command = request?.command as String
    if(!groupDni || !command) {
      return
    }
    if(isRequestOlderThanDeviceCommandClear(groupDni, request.createdAt)) { return }
    String family = commandOrderFamily(command)
    if(family != null && !applySequence("cmd:${groupDni}:${family}".toString(), request.epoch, request.sequence)) {
      logDebug("Skipping superseded group command ${command} for ${groupDni}")
      return
    }

    ChildDeviceWrapper groupDevice = getChildDevice(groupDni)
    if(groupDevice == null) {
      logDebug("Group command ${command} ignored because ${groupDni} no longer exists")
      return
    }

    Map args = request.args instanceof Map ? (Map)request.args : [:]
    String requestId = request.requestId as String

    Map activeOperation = getActiveGroupOperation()
    Map assembly = pendingGroupAssembly(groupDni)
    if(isPlaybackCommandThatWaitsForTopology(command) && (assembly != null ||
        (activeOperation?.groupDni == groupDni && activeOperation.phase != 'COMPLETE'))) {
      // Piston runs commonly send media or transport commands immediately after
      // explicit group activation. Hold transport commands until that requested
      // topology operation completes; Favorite and playlist loads go directly to the coordinator.
      logDebug("Waiting for topology change to complete before processing group command ${command} for ${groupDni}")
      deferGroupCommandRequest(assembly == null ? request : request + [assemblyToken: assembly.token])
      return
    }
    if(isGroupOperationCommand(command) && activeOperation && activeOperation.groupDni as String != groupDni) {
      deferGroupCommandRequest(request)
      return
    }

    logDebug("Processing group command ${command} for ${groupDni}${requestId ? " (${requestId})" : ''}")
    try {
      Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
      String coordinatorId = groupDevice.getDataValue('groupCoordinatorId')
      List<String> playerIds = getAllPlayersForGroupDevice(groupDevice).unique()
      ChildDeviceWrapper configuredCoordinator = coordinatorId ? rinconMap[coordinatorId] : null
      ChildDeviceWrapper coordinator = resolveGroupCommandCoordinator(configuredCoordinator, playerIds, rinconMap)
      String resolvedCoordinatorId = coordinator?.getDataValue('id') ?: coordinatorId
      List<String> followerIds = playerIds.findAll { String id -> id != resolvedCoordinatorId }
      List<ChildDeviceWrapper> playerDevices = playerIds.collect { String id -> rinconMap[id] }.findAll { it != null }
      ChildDeviceWrapper currentMediaCoordinator
      if(isGroupOperationCommand(command) && !(command in ['on', 'groupPlayers', 'joinPlayersToCoordinator'])) {
        // Assembly commands handle conflicts in startGroupAssembly. Removal commands claim other groups' players
        // only while their own group is on. Eviction leaves its own assembly running.
        Boolean claimsPlayers = getGroupOperationChildValue(groupDevice, 'switch') == 'on'
        cancelPendingGroupAssemblies(groupDni, claimsPlayers ? playerIds : [], command != 'evictUnlistedPlayers')
      }

      switch(command) {
        case 'on':
        case 'groupPlayers':
          handleOnExactGroupImmediate(groupDevice)
          break

        case 'evictUnlistedPlayers':
          // Eviction is never a generic explicit-group rebuild. Force the
          // removal-only safety path even when an older group driver does not
          // include the marker in its request payload.
          startGroupTopologyOperation(groupDevice, GROUPING_MODE_EXPLICIT,
              args + [evictUnlistedOnly: true])
          break

        case 'off':
        case 'removePlayersFromCoordinator':
        case 'ungroupPlayers':
          cancelActiveGroupOperation(groupDni, "${command.toUpperCase()}_REQUESTED")
          // Only an explicit off() from Hubitat carries this flag; topology changes made elsewhere never stop playback.
          if(command == 'off' && args.stopCoordinatorOnOff == true && configuredCoordinator &&
              presetHasLiveCoordinator(groupDni, coordinatorId, playerIds)) {
            configuredCoordinator.stop()
          }
          // off() detaches only players that follow this group's coordinator (or were just sent to join it). A preset
          // member that follows an unrelated group, or leads one, is left alone. ungroupPlayers is explicit and detaches all.
          List<String> detachIds = command == 'ungroupPlayers' ? followerIds
              : followerIdsToDetachOnOff(coordinator, resolvedCoordinatorId, followerIds, rinconMap, assembly)
          if(coordinator && detachIds) {
            coordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], detachIds]]))
          } else if(!coordinator) {
            logWarn("Group command ${command} could not resolve coordinator ${coordinatorId}")
          }
          break

        case 'joinPlayersToCoordinator':
          handleJoinAdditiveGroupImmediate(groupDevice)
          break

        case 'addPlayerToGroup':
          // This is intentionally a one-player membership mutation. Do not route
          // through startGroupTopologyOperation(), which operates on the full
          // configured roster when a group device is inactive.
          ChildDeviceWrapper anchor = configuredCoordinator
          ChildDeviceWrapper anchorCoordinator = resolveLiveGroupCoordinator(anchor, rinconMap)
          addPlayerToCoordinatorGroup(anchorCoordinator, args.playerIdentifier as String)
          break

        case 'refresh':
          refreshGroupDeviceState(groupDevice, coordinator, playerDevices, args)
          break

        case 'playAudioClip':
          cancelActiveGroupOperation(groupDni, 'AUDIO_CLIP_REQUESTED')
          enqueueGroupAnnouncement(groupDevice, coordinator, playerDevices, command, args, requestId)
          break

        case 'playHighPriorityTrack':
          cancelActiveGroupOperation(groupDni, 'HIGH_PRIORITY_TRACK_REQUESTED')
          enqueueGroupAnnouncement(groupDevice, coordinator, playerDevices, command, args, requestId)
          break

        case 'enqueueLowPriorityTrack':
          cancelActiveGroupOperation(groupDni, 'LOW_PRIORITY_TRACK_REQUESTED')
          enqueueGroupAnnouncement(groupDevice, coordinator, playerDevices, command, args, requestId)
          break

        case 'play':
          cancelActiveGroupOperation(groupDni, 'PLAY_REQUESTED')
          if(coordinator) { coordinator.play() }
          break
        case 'pause':
          cancelActiveGroupOperation(groupDni, 'PAUSE_REQUESTED')
          if(coordinator) { coordinator.pause() }
          break
        case 'stop':
          cancelActiveGroupOperation(groupDni, 'STOP_REQUESTED')
          if(coordinator) { coordinator.stop() }
          break
        case 'nextTrack':
          cancelActiveGroupOperation(groupDni, 'NEXT_TRACK_REQUESTED')
          if(coordinator) { coordinator.nextTrack() }
          break
        case 'previousTrack':
          cancelActiveGroupOperation(groupDni, 'PREVIOUS_TRACK_REQUESTED')
          if(coordinator) { coordinator.previousTrack() }
          break
        case 'playTrack':
          cancelActiveGroupOperation(groupDni, 'PLAY_TRACK_REQUESTED')
          if(coordinator) {
            String trackMode = getGroupAnnouncementModeForCommand('playTrack')
            Map delivery = resolveGroupAnnouncementDelivery(trackMode, playerDevices, coordinator)
            if(delivery.useAudioClip == true) {
              enqueueGroupAnnouncement(groupDevice, coordinator, playerDevices, 'playAudioClip',
                  args + [sourceCommand: 'playTrack', correlationId: args.correlationId ?: UUID.randomUUID().toString()], requestId)
            } else {
              coordinator.devicePlayTrack(args.uri as String, toBigDecimal(args.volume))
            }
          }
          break
        case 'setTrack':
          cancelActiveGroupOperation(groupDni, 'SET_TRACK_REQUESTED')
          if(coordinator) { coordinator.setTrack(args.uri as String) }
          break

        case 'setVolume':
          executeGroupVolumeCommand(coordinator, playerDevices, args)
          break
        case 'volumeUp':
          executeGroupRelativeVolumeCommand(coordinator, playerDevices, args, 1)
          break
        case 'volumeDown':
          executeGroupRelativeVolumeCommand(coordinator, playerDevices, args, -1)
          break
        case 'mute':
          executeGroupMuteCommand(coordinator, playerDevices, args, true)
          break
        case 'unmute':
          executeGroupMuteCommand(coordinator, playerDevices, args, false)
          break

        case 'setRepeatMode':
          if(coordinator) { coordinator.setRepeatMode(args.mode as String) }
          break
        case 'repeatOne':
          if(coordinator) { coordinator.repeatOne() }
          break
        case 'repeatAll':
          if(coordinator) { coordinator.repeatAll() }
          break
        case 'repeatNone':
          if(coordinator) { coordinator.repeatNone() }
          break
        case 'setShuffle':
          if(coordinator) { coordinator.setShuffle(args.mode as String) }
          break
        case 'shuffleOn':
          if(coordinator) { coordinator.shuffleOn() }
          break
        case 'shuffleOff':
          if(coordinator) { coordinator.shuffleOff() }
          break
        case 'setCrossfade':
          if(coordinator) { coordinator.setCrossfade(args.mode as String) }
          break
        case 'enableCrossfade':
          if(coordinator) { coordinator.enableCrossfade() }
          break
        case 'disableCrossfade':
          if(coordinator) { coordinator.disableCrossfade() }
          break
        case 'getFavorites':
          if(coordinator) { coordinator.getFavorites() }
          break
        case 'loadFavorite':
          currentMediaCoordinator = resolveCurrentGroupCommandCoordinator(playerIds, rinconMap)
          if(currentMediaCoordinator) {
            currentMediaCoordinator.loadFavorite(args.favoriteId?.toString())
          } else {
            logWarn("Cannot load Favorite for ${groupDni}: current coordinator is unavailable")
          }
          break
        case 'loadFavoriteFull':
          currentMediaCoordinator = resolveCurrentGroupCommandCoordinator(playerIds, rinconMap)
          if(currentMediaCoordinator) {
            currentMediaCoordinator.loadFavoriteFull(args.favoriteId?.toString(),
              args.repeatMode?.toString() ?: 'off', args.queueMode?.toString() ?: 'replace',
              args.shuffleMode?.toString() ?: 'off', args.autoPlay?.toString() ?: 'true',
              args.crossfadeMode?.toString() ?: 'on')
          } else {
            logWarn("Cannot load Favorite for ${groupDni}: current coordinator is unavailable")
          }
          break
        case 'getPlaylists':
          if(coordinator) { coordinator.getPlaylists() }
          break
        case 'loadPlaylist':
          currentMediaCoordinator = resolveCurrentGroupCommandCoordinator(playerIds, rinconMap)
          if(currentMediaCoordinator) {
            currentMediaCoordinator.loadPlaylist(args.playlistId?.toString())
          }
          break
        case 'loadPlaylistFull':
          currentMediaCoordinator = resolveCurrentGroupCommandCoordinator(playerIds, rinconMap)
          if(currentMediaCoordinator) {
            currentMediaCoordinator.loadPlaylistFull(
              args.playlistId as String,
              args.repeatMode as String,
              args.queueMode as String,
              args.shuffleMode as String,
              args.autoPlay as String,
              args.crossfadeMode as String
            )
          }
          break
        default:
          logWarn("Unsupported group command '${command}'")
      }
    } catch(Exception e) {
      logWarn("Group command ${command} failed for ${groupDni}, requestId=${requestId ?: 'unknown'}, correlation=${args.correlationId ?: 'none'}: ${e.message}")
    }
}

Boolean isGroupOperationCommand(String command) {
  return command in [
    'on', 'groupPlayers',
    'evictUnlistedPlayers', 'joinPlayersToCoordinator',
    'off', 'removePlayersFromCoordinator', 'ungroupPlayers'
  ]
}

Boolean isPlaybackCommandThatWaitsForTopology(String command) {
  return command in [
    'play', 'pause', 'stop', 'nextTrack', 'previousTrack', 'playTrack', 'setTrack',
    'playAudioClip', 'playHighPriorityTrack', 'enqueueLowPriorityTrack',
    'setRepeatMode', 'repeatOne', 'repeatAll', 'repeatNone',
    'setShuffle', 'shuffleOn', 'shuffleOff', 'setCrossfade', 'enableCrossfade', 'disableCrossfade'
  ]
}

Boolean isPlayerPlaybackCommandThatWaitsForGroupOperation(String command) {
  return command in [
    'play', 'pause', 'stop', 'nextTrack', 'previousTrack', 'setTrack', 'selectLineIn', 'selectTV', 'playTrackStream',
    'playHighPriorityTrack', 'loadAudioClip', 'loadHighPriorityAudioClip',
    'speak', 'playText', 'speakNoRestore', 'playHighPriorityTTS',
    'playTextAndRestore', 'playTextAndResume', 'playTrackAndRestore', 'playTrackAndResume',
    'playAnnouncementStream', 'playAnnouncementTextNoRestore', 'playHighPriorityTrackStream',
    'setRepeatMode', 'repeatOne', 'repeatAll', 'repeatNone',
    'setShuffle', 'shuffleOn', 'shuffleOff', 'setCrossfade', 'enableCrossfade', 'disableCrossfade'
  ]
}

Map getActiveGroupOperation() {
  return atomicState[GROUP_OPERATION_STATE_KEY] instanceof Map
      ? (Map)atomicState[GROUP_OPERATION_STATE_KEY]
      : null
}

void saveActiveGroupOperation(Map operation) {
  if(operation != null) {
    atomicState[GROUP_OPERATION_STATE_KEY] = operation
  }
}

String newGroupOperationId() {
  return UUID.randomUUID().toString()
}

String normalizeGroupOperationMode(Object value, String defaultMode = GROUPING_MODE_CURRENT) {
  String normalized = value?.toString()?.trim()?.toUpperCase()
  if(normalized in [GROUPING_MODE_EXPLICIT, GROUPING_MODE_ADDITIVE, GROUPING_MODE_CURRENT]) {
    return normalized
  }
  return defaultMode
}

Map getFreshGroupingContext(String groupDni) {
  Map contexts = state[GROUPING_CONTEXTS_STATE_KEY] instanceof Map
      ? (Map)state[GROUPING_CONTEXTS_STATE_KEY]
      : [:]
  Map context = contexts[groupDni] instanceof Map ? (Map)contexts[groupDni] : null
  if(context == null) { return null }
  Long expiresAt = context.expiresAt as Long
  if(expiresAt != null && expiresAt < now()) {
    contexts.remove(groupDni)
    state[GROUPING_CONTEXTS_STATE_KEY] = contexts
    return null
  }
  return context
}

void storeGroupingContext(Map operation) {
  if(operation == null || !operation.groupDni || !operation.groupingMode) {
    return
  }
  Map contexts = state[GROUPING_CONTEXTS_STATE_KEY] instanceof Map
      ? (Map)state[GROUPING_CONTEXTS_STATE_KEY]
      : [:]
  contexts[operation.groupDni as String] = [
    mode: operation.groupingMode as String,
    requiredPlayerIds: normalizeGroupPlayerIds(operation.requiredPlayerIds),
    coordinatorId: operation.resolvedCoordinatorId as String,
    expiresAt: now() + GROUPING_CONTEXT_TTL_SECONDS * 1000L
  ]
  state[GROUPING_CONTEXTS_STATE_KEY] = contexts
}

void deferGroupCommandRequest(Map request) {
  synchronized(appLock('work')) {
    if(!(request instanceof Map)) { return }
    List<Map> deferred = atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY] instanceof List
        ? (List<Map>)atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY]
        : []
    String command = request.command as String
    String groupDni = request.groupDni as String
    if(isCoalescibleTransportStateCommand(command)) {
      Integer replaced = deferred.count { Map pending ->
        pending.groupDni?.toString() == groupDni && isCoalescibleTransportStateCommand(pending.command as String)
      }
      deferred = deferred.findAll { Map pending ->
        pending.groupDni?.toString() != groupDni || !isCoalescibleTransportStateCommand(pending.command as String)
      }
      if(replaced > 0) {
        logDebug("Deferred group transport command ${command} replaced ${replaced} queued state command(s) for ${groupDni}")
      }
    }
    deferred.add(request)
    atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY] = deferred
    logDebug("Deferring group command ${request.command} for ${request.groupDni}; queueDepth=${deferred.size()}")
  }
}

void drainDeferredGroupOperationCommands() {
  synchronized(appLock('work')) {
    if(getActiveGroupOperation() != null) {
      return
    }
    List<Map> deferred = atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY] instanceof List
        ? (List<Map>)atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY]
        : []
    Integer ready = deferred.findIndexOf { Map request ->
      !isPlaybackCommandThatWaitsForTopology(request.command as String) || pendingGroupAssembly(request.groupDni as String) == null
    }
    if(ready < 0) { return }
    Map nextRequest = deferred.remove(ready.intValue())
    if(deferred.isEmpty()) { atomicState.remove(DEFERRED_GROUP_COMMANDS_STATE_KEY) }
    else { atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY] = deferred }
    logDebug("Draining deferred group command ${nextRequest.command} for ${nextRequest.groupDni}; remaining=${deferred.size()}")
    if(nextRequest.assemblyToken == null) { processGroupCommandRequest([request: nextRequest]) }
    if(atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY] instanceof List && !getActiveGroupOperation()) {
      runIn(1, 'drainDeferredGroupOperationCommands', [overwrite: true])
    }
  }
}

List<String> normalizeGroupPlayerIds(Object raw) {
  List<String> ids = []
  if(raw instanceof Collection) {
    ((Collection)raw).each { Object value ->
      String id = value?.toString()?.trim()
      if(id) { ids.add(id) }
    }
  } else if(raw != null) {
    raw.toString().split(',').each { String value ->
      String id = value?.trim()
      if(id) { ids.add(id) }
    }
  }
  return new TreeSet<String>(ids).toList()
}

Object getGroupOperationChildValue(ChildDeviceWrapper player, String name) {
  if(player == null) { return null }
  // Live topology is the player's attribute. Device data may hold a group from an older driver version, so it is
  // never consulted: a stale value there would make grouping commands act on a group that no longer exists.
  try {
    return player.currentValue(name, true)
  } catch(Exception ignored) {
    return player.currentValue(name)
  }
}

Boolean isSonosCoordinator(ChildDeviceWrapper player) {
  if(player == null) { return false }
  String playerId = player.getDataValue('id')?.toString()
  String coordinatorId = getGroupOperationChildValue(player, 'groupCoordinatorId')?.toString()
  return playerId != null && playerId != '' && playerId == coordinatorId
}

List<String> getDeviceDataFollowerIds(DeviceWrapper groupDevice) {
  String raw = groupDevice.getDataValue('playerIds') as String
  if(!raw) { return [] }
  return raw.split(',').collect { String s -> s?.trim() }.findAll { String s -> s }
}

List<String> followerIdsToDetachOnOff(ChildDeviceWrapper coordinator, String coordinatorId, List<String> followerIds,
    Map<String, ChildDeviceWrapper> rinconMap, Map assembly) {
  Boolean leads = coordinator != null && isSonosCoordinator(coordinator)
  List<String> inFlight = (assembly?.finalPlayerIds ?: []) as List<String>
  return followerIds.findAll { String id ->
    (leads && getGroupOperationChildValue(rinconMap[id], 'groupCoordinatorId')?.toString() == coordinatorId) || inFlight.contains(id)
  }
}

/**
 * Configured members that appear nowhere in the stored topology (neither as a coordinator nor as a follower): Sonos
 * drops a powered-off speaker from its listing. Nobody is absent before this load has received a topology report, and
 * the configured coordinator is never absent. An absent member is skipped by assembly; it is never evicted.
 */
List<String> absentGroupMembers(List<String> configured, String coordinatorId, Map snapshot) {
  if(lastZgtUpdateAt() == null) { return [] }
  Map followersByCoordinator = snapshot?.followersByCoordinator instanceof Map ? (Map)snapshot.followersByCoordinator : null
  if(!followersByCoordinator) { return [] }
  Set<String> present = new HashSet<String>(followersByCoordinator.keySet() as Collection<String>)
  followersByCoordinator.values().each { Object value -> if(value instanceof Collection) { present.addAll(value as Collection<String>) } }
  return configured.findAll { String id -> id != coordinatorId && !present.contains(id) }
}

/** The group is as configured when every present member is joined; exact mode also forbids anyone else. Equals the strict test with nobody absent. */
Boolean rosterSatisfied(String mode, Collection<String> live, Collection<String> configured, Collection<String> absent) {
  Collection<String> required = configured.findAll { String id -> !absent.contains(id) }
  return live.containsAll(required) && (mode == GROUPING_MODE_ADDITIVE || configured.containsAll(live))
}

Map getDeviceDataExactTarget(DeviceWrapper groupDevice) {
  // A preset's target is its validated configuration; it has no group data values.
  if(groupDevice?.getDeviceNetworkId()?.toString()?.contains(PRESET_DEVICE_DNI_MARKER)) { return presetExactTarget(groupDevice) }
  String coordinatorId = groupDevice.getDataValue('groupCoordinatorId') as String
  if(coordinatorId != null) { coordinatorId = coordinatorId.trim() }
  List<String> followers = getDeviceDataFollowerIds(groupDevice)
  followers = new TreeSet<String>(followers.findAll { String id -> id != coordinatorId }).toList()
  List<String> required = coordinatorId ? ([coordinatorId] + followers) : followers
  return [coordinatorId: coordinatorId, requiredPlayerIds: required, followerIds: followers]
}

void handleOnExactGroupImmediate(ChildDeviceWrapper groupDevice) {
  startGroupAssembly(groupDevice, GROUPING_MODE_EXPLICIT)
}

void handleJoinAdditiveGroupImmediate(ChildDeviceWrapper groupDevice) {
  startGroupAssembly(groupDevice, GROUPING_MODE_ADDITIVE)
}

/**
 * Reuse an in-flight assembly for the same target and mode. Pending assemblies advance on topology publication
 * (evaluatePendingGroupAssemblies); checkPendingGroupAssembly covers changes that never arrive.
 */
void startGroupAssembly(ChildDeviceWrapper groupDevice, String mode) {
  synchronized(appLock('work')) {
    String groupDni = groupDevice.getDeviceNetworkId()
    List<String> requiredIds = (List<String>)getDeviceDataExactTarget(groupDevice).requiredPlayerIds
    Map pending = pendingGroupAssembly(groupDni)
    Object storedTopology = atomicState[ZGT_PAYLOAD_STATE_KEY]
    List<String> absentIds = absentGroupMembers(requiredIds, getDeviceDataExactTarget(groupDevice).coordinatorId as String,
        storedTopology instanceof Map ? (Map)storedTopology : null)
    // A repeated on() reuses the pending assembly (keeping its deferred playback) unless a missing speaker has come back.
    if(pending?.mode == mode && pending.requiredPlayerIds == requiredIds &&
        ((List<String>)(pending.absentPlayerIds ?: [])).every { String id -> absentIds.contains(id) }) { return }
    cancelPendingGroupAssemblies(groupDni, requiredIds)
    if(absentIds) { logWarn("Group ${groupDni} will be assembled without ${absentIds}: not listed in the Sonos topology (powered off or unreachable)") }
    Map assembly = [token: UUID.randomUUID().toString(), mode: mode, startedAt: now(),
      requiredPlayerIds: requiredIds, absentPlayerIds: absentIds, preservedPlayerIds: [], detachSentAt: [:], detachRequests: 0]
    if(!advanceGroupAssembly(groupDevice, assembly, false) && !assembly.finalPlayerIds) { return }
    appMemoryMap(PENDING_GROUP_ASSEMBLIES_MEMORY_KEY)[groupDni] = assembly
    scheduleGroupAssemblyCheck(groupDni, assembly)
  }
}

Boolean advanceGroupAssembly(ChildDeviceWrapper groupDevice, Map assembly, Boolean resend) {
  return assembly.mode == GROUPING_MODE_ADDITIVE
      ? assembleAdditiveGroup(groupDevice, assembly, resend)
      : assembleExactGroup(groupDevice, assembly, resend)
}

Map pendingGroupAssembly(String groupDni) {
  return appMemoryMap(PENDING_GROUP_ASSEMBLIES_MEMORY_KEY)[groupDni]
}

Boolean assemblyIncludesPlayer(Map assembly, String playerId) {
  return playerId != null && (assembly.requiredPlayerIds.contains(playerId) ||
      assembly.preservedPlayerIds.contains(playerId) || assembly.finalPlayerIds?.contains(playerId))
}

Map pendingPlayerGroupAssembly(String playerId) {
  return appMemoryMap(PENDING_GROUP_ASSEMBLIES_MEMORY_KEY).values().find { Map assembly ->
    assemblyIncludesPlayer(assembly, playerId)
  }
}

Boolean groupAssemblyConfirmed(ChildDeviceWrapper groupDevice, String mode, List<String> expectedPlayerIds) {
  String coordinatorId = getDeviceDataExactTarget(groupDevice).coordinatorId as String
  ChildDeviceWrapper coordinator = buildRinconMap()[coordinatorId]
  List<String> members = normalizeGroupPlayerIds(getGroupOperationChildValue(coordinator, 'groupPlayerIds'))
  return isSonosCoordinator(coordinator) &&
      getGroupOperationChildValue(coordinator, 'groupCoordinatorId') == coordinatorId &&
      members.containsAll(expectedPlayerIds) &&
      (mode == GROUPING_MODE_ADDITIVE || members.size() == expectedPlayerIds.size())
}

/** Child entry point: whether a speaker accepted a request to join or leave a group; kept for the grouping warnings. */
void playerGroupRequestResult(Map result) {
  String playerId = result?.playerId?.toString()
  if(!playerId) { return }
  withMemoryMap(GROUP_REQUEST_RESULTS_MEMORY_KEY) { Map<String, Map> results ->
    results[playerId] = [error: result.error?.toString(), at: now()]
  }
}

/** A speaker for a warning: its name and IP address. */
String describeSpeaker(String playerId, Map<String, ChildDeviceWrapper> rinconMap) {
  return "${getPlayerNameForRincon(playerId)} (${getSonosDeviceIp(rinconMap[playerId]) ?: 'IP address unknown'})".toString()
}

/** What a speaker answered to the latest join or leave request sent to it since the given time. */
String describeGroupRequestResult(String playerId, Long since) {
  Map result = (Map)appMemoryMap(GROUP_REQUEST_RESULTS_MEMORY_KEY)[playerId]
  if(result == null || (result.at as Long) < since) { return 'no answer to a grouping request was received from it' }
  return result.error ? "the request failed (${result.error})".toString() : 'the speaker accepted the request, but Sonos did not report the change in time'
}

/** Which speakers are not grouped as configured, and why, from the live topology. absentIds were left out on purpose. */
String describeGroupingFailure(DeviceWrapper groupDevice, String mode, Long since, Collection<String> absentIds = []) {
  Map target = getDeviceDataExactTarget(groupDevice)
  String coordinatorId = target.coordinatorId?.toString()
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  ChildDeviceWrapper coordinator = coordinatorId ? rinconMap[coordinatorId] : null
  if(coordinator == null) { return "The coordinator ${getPlayerNameForRincon(coordinatorId)} has no Sonos Advanced Player device.".toString() }
  String leaderId = getGroupOperationChildValue(coordinator, 'groupCoordinatorId')?.toString()
  if(leaderId && leaderId != coordinatorId) {
    return "${describeSpeaker(coordinatorId, rinconMap)} is still in the group led by ${getPlayerNameForRincon(leaderId)}: ${describeGroupRequestResult(coordinatorId, since)}.".toString()
  }
  String coordinatorName = getPlayerNameForRincon(coordinatorId)
  List<String> members = normalizeGroupPlayerIds(getGroupOperationChildValue(coordinator, 'groupPlayerIds'))
  List<String> required = (List<String>)target.requiredPlayerIds
  List<String> problems = []
  if(mode != GROUPING_MODE_ADDITIVE) {
    members.findAll { String id -> !required.contains(id) }.each { String id ->
      problems << "${describeSpeaker(id, rinconMap)} should not be in this group but is still grouped with ${coordinatorName}: ${describeGroupRequestResult(id, since)}.".toString()
    }
  }
  required.findAll { String id -> id != coordinatorId && !members.contains(id) && !absentIds.contains(id) }.each { String id ->
    problems << "${describeSpeaker(id, rinconMap)} did not join ${coordinatorName}: ${describeGroupRequestResult(id, since)}.".toString()
  }
  return problems ? problems.join(' ') : 'Sonos did not confirm the grouping in time.'
}

void awaitGroupAssemblyConfirmation(Map assembly, List<String> playerIds) {
  assembly.finalPlayerIds = playerIds
  assembly.confirmBy = now() + GROUP_ASSEMBLY_CHECK_MS
}

/** Send a detach for players not yet asked to leave sourceId; resend repeats requests a full check-up old. */
void sendAssemblyDetach(Map assembly, ChildDeviceWrapper detachDevice, String sourceId, List<String> playerIds,
    Map<String, Map> finalExpectation, Boolean resend) {
  assembly.waitingForSourceId = sourceId
  assembly.waitingForPlayerIds = playerIds
  Map sentAt = (Map)assembly.detachSentAt
  Long nowMs = now()
  List<String> due = playerIds.findAll { String pid ->
    Long last = sentAt["${sourceId}>${pid}".toString()] as Long
    last == null || (resend && nowMs - last >= GROUP_ASSEMBLY_CHECK_MS)
  }
  if(due.isEmpty()) { return }
  due.each { String pid -> sentAt["${sourceId}>${pid}".toString()] = nowMs }
  assembly.detachRequests = (assembly.detachRequests as Integer) + 1
  List args = finalExpectation == null ? [[], due] : [[], due, finalExpectation]
  detachDevice.playerModifyGroupMembersRequest(JsonOutput.toJson([args: args]))
}

void scheduleGroupAssemblyCheck(String groupDni, Map assembly) {
  Long deadline = assembly.finalPlayerIds ? assembly.confirmBy as Long : (assembly.startedAt as Long) + GROUP_ASSEMBLY_DEADLINE_MS
  Long remaining = deadline - now()
  runInMillis(Math.max(1L, Math.min(GROUP_ASSEMBLY_CHECK_MS, remaining)), 'checkPendingGroupAssembly',
      [data: [groupDni: groupDni, token: assembly.token], overwrite: false])
}

/** Newest grouping command wins: drop this group's pending assembly (unless kept) and others using these players. */
void cancelPendingGroupAssemblies(String groupDni, Collection<String> playerIds, Boolean cancelOwn = true) {
  synchronized(appLock('work')) {
    Map<String, Map> pending = appMemoryMap(PENDING_GROUP_ASSEMBLIES_MEMORY_KEY)
    List<String> superseded = pending.findAll { String dni, Map assembly ->
      dni == groupDni ? cancelOwn : ((List<String>)assembly.requiredPlayerIds + (List<String>)assembly.preservedPlayerIds +
          ((List<String>)assembly.waitingForPlayerIds ?: []) + ((List<String>)assembly.finalPlayerIds ?: [])).any { String pid -> playerIds?.contains(pid) }
    }.keySet().toList()
    superseded.each { String dni ->
      pending[dni].superseded = true
      finishPendingGroupAssembly(dni, pending[dni], false)
      logDebug("Pending group assembly for ${dni} superseded by a newer command")
    }
    saveAppMemoryMap(PENDING_GROUP_ASSEMBLIES_MEMORY_KEY, pending)
  }
}

void finishPendingGroupAssembly(String groupDni, Map assembly, Boolean confirmed) {
  appMemoryMap(PENDING_GROUP_ASSEMBLIES_MEMORY_KEY).remove(groupDni)
  // Commands deferred behind this assembly are released (or dropped) whoever started it.
  finishAssemblyDeferredRequests(DEFERRED_GROUP_COMMANDS_STATE_KEY, assembly.token as String, confirmed)
  finishAssemblyDeferredRequests(DEFERRED_PLAYER_COMMANDS_STATE_KEY, assembly.token as String, confirmed)
  if(assembly.presetToken != null) {
    // A preset continues (or stops) from a new execution; it never touches a child from the assembly's execution.
    runInMillis(1, 'presetAssemblyFinished', [overwrite: false,
      data: [dni: groupDni, token: assembly.presetToken, confirmed: confirmed, superseded: assembly.superseded == true]])
    scheduleDeferredGroupCommandDrains()
    return
  }
  Map queue = appMemoryMap(GROUP_ANNOUNCEMENT_QUEUES_STATE_KEY)[groupDni]
  if(queue?.pending) {
    if(confirmed) {
      String coordinatorId = getChildDevice(groupDni)?.getDataValue('groupCoordinatorId')
      ((List<Map>)queue.pending).each { Map item -> item.coordinatorId = coordinatorId }
      runInMillis(1, 'startNextGroupAnnouncementCallback', [data: [groupDni: groupDni], overwrite: false])
    } else {
      queue.pending = []
    }
  }
  scheduleDeferredGroupCommandDrains()
}

/** Only topology confirmation releases commands tied to this assembly. After a reload, its token stays unreleased. */
void finishAssemblyDeferredRequests(String key, String token, Boolean confirmed) {
  List<Map> deferred = atomicState[key] as List<Map>
  if(!deferred) { return }
  List<Map> remaining = []
  deferred.each { Map request ->
    if(request.assemblyToken != token) {
      remaining.add(request)
    } else if(confirmed) {
      request.remove('assemblyToken')
      remaining.add(request)
    }
  }
  if(remaining.isEmpty()) { atomicState.remove(key) }
  else { atomicState[key] = remaining }
}

/** New topology was published: take the next step for every assembly it unblocks. Never resends. */
void evaluatePendingGroupAssemblies() {
  synchronized(appLock('work')) {
    new LinkedHashMap<String, Map>(appMemoryMap(PENDING_GROUP_ASSEMBLIES_MEMORY_KEY)).each { String groupDni, Map assembly ->
      updatePendingGroupAssembly(groupDni, assembly, false)
    }
  }
}

/** Timed check-up. A token that no longer matches belongs to a finished or superseded assembly. */
void checkPendingGroupAssembly(Map data = [:]) {
  synchronized(appLock('work')) {
    String groupDni = data?.groupDni as String
    Map assembly = pendingGroupAssembly(groupDni)
    if(assembly == null || assembly.token != data?.token) { return }
    updatePendingGroupAssembly(groupDni, assembly, true)
  }
}

void updatePendingGroupAssembly(String groupDni, Map assembly, Boolean timer) {
  ChildDeviceWrapper groupDevice = getChildDevice(groupDni)
  if(groupDevice == null) {
    finishPendingGroupAssembly(groupDni, assembly, false)
    return
  }
  if(assembly.finalPlayerIds) {
    if(groupAssemblyConfirmed(groupDevice, assembly.mode as String, (List<String>)assembly.finalPlayerIds)) {
      finishPendingGroupAssembly(groupDni, assembly, true)
    } else if(timer && now() >= (assembly.confirmBy as Long)) {
      // A preset logs its own warning with the same detail (presetAssemblyFinished).
      if(assembly.presetToken == null) {
        logWarn("Group '${groupDevice.getLabel() ?: groupDni}' was not confirmed; discarding deferred playback. " +
            describeGroupingFailure(groupDevice, assembly.mode as String, assembly.startedAt as Long, (List<String>)(assembly.absentPlayerIds ?: [])))
      }
      finishPendingGroupAssembly(groupDni, assembly, false)
    } else if(timer) {
      scheduleGroupAssemblyCheck(groupDni, assembly)
    }
    return
  }
  Boolean expired = now() - (assembly.startedAt as Long) >= GROUP_ASSEMBLY_DEADLINE_MS
  if(expired && !timer) { return }
  Boolean waitingForDetach = advanceGroupAssembly(groupDevice, assembly, timer && !expired)
  if(waitingForDetach && expired) { forceGroupAssembly(groupDevice, assembly) }
  if(assembly.finalPlayerIds || (waitingForDetach && !expired)) {
    if(timer) { scheduleGroupAssemblyCheck(groupDni, assembly) }
  } else {
    Boolean confirmed = !waitingForDetach &&
        groupAssemblyConfirmed(groupDevice, assembly.mode as String, (List<String>)assembly.requiredPlayerIds)
    finishPendingGroupAssembly(groupDni, assembly, confirmed)
  }
}

void forceGroupAssembly(ChildDeviceWrapper groupDevice, Map assembly) {
  Map<String, Object> target = getDeviceDataExactTarget(groupDevice)
  String coordinatorId = target.coordinatorId as String
  List<String> requiredIds = ((List<String>)target.requiredPlayerIds).findAll { String id -> !((List<String>)(assembly.absentPlayerIds ?: [])).contains(id) }
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  ChildDeviceWrapper desiredDevice = coordinatorId ? rinconMap[coordinatorId] : null
  Boolean additive = assembly.mode == GROUPING_MODE_ADDITIVE
  List<String> observed = ((List<String>)assembly.waitingForPlayerIds).collect { String pid ->
    ChildDeviceWrapper player = rinconMap[pid]
    "${pid}: coordinator=${getGroupOperationChildValue(player, 'groupCoordinatorId')}, members=${getGroupOperationChildValue(player, 'groupPlayerIds')}".toString()
  }
  logWarn("${additive ? 'joinPlayersToCoordinator()' : 'on()'} assembly timed out after " +
      "${GROUP_ASSEMBLY_DEADLINE_MS.intdiv(1000L)}s for ${groupDevice.getDeviceNetworkId()} " +
      "(${assembly.detachRequests} detach request(s)); still waiting for ${assembly.waitingForPlayerIds} to leave " +
      "${assembly.waitingForSourceId}; observed ${observed.join('; ')}; forcing the group")
  if(desiredDevice == null) { return }
  List<String> ordered = additive
      ? additiveRoster(coordinatorId, requiredIds, assembly)
      : [coordinatorId] + requiredIds.findAll { String pid -> pid != coordinatorId }
  if(ordered.size() > 1) {
    awaitGroupAssemblyConfirmation(assembly, ordered)
    desiredDevice.playerCreateGroupRequest(JsonOutput.toJson([args: [ordered, null]]))
  }
}

/** Configured players plus the extras recorded before a coordinator transfer, coordinator first. */
List<String> additiveRoster(String coordinatorId, List<String> requiredIds, Map assembly) {
  List<String> all = new TreeSet<String>(requiredIds + (List<String>)assembly.preservedPlayerIds).toList()
  return [coordinatorId] + all.findAll { String pid -> pid != coordinatorId }
}

/** Take the next exact-assembly step. Returns true while a detach must be confirmed by topology first. */
Boolean assembleExactGroup(ChildDeviceWrapper groupDevice, Map assembly, Boolean resend) {
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  Map<String, Object> target = getDeviceDataExactTarget(groupDevice)
  String coordinatorId = target.coordinatorId as String
  List<String> fullRequiredIds = (List<String>)target.requiredPlayerIds
  List<String> absentIds = (List<String>)(assembly.absentPlayerIds ?: [])
  List<String> requiredIds = fullRequiredIds.findAll { String id -> !absentIds.contains(id) }
  if(!coordinatorId) {
    logWarn("on() ignored for ${groupDevice.getDeviceNetworkId()}: no groupCoordinatorId in device data")
    return false
  }
  ChildDeviceWrapper desiredDevice = rinconMap[coordinatorId]
  if(desiredDevice == null) {
    logWarn("on() ignored for ${groupDevice.getDeviceNetworkId()}: could not resolve coordinator ${coordinatorId}")
    return false
  }
  logDebug("on() exact target coordinator=${coordinatorId} required=${requiredIds} for ${groupDevice.getDeviceNetworkId()}")
  String groupId = getGroupOperationChildValue(desiredDevice, 'groupId')?.toString()
  String coordinatorOfDesired = getGroupOperationChildValue(desiredDevice, 'groupCoordinatorId')?.toString()
  List<String> membersOfDesired = normalizeGroupPlayerIds(getGroupOperationChildValue(desiredDevice, 'groupPlayerIds'))
  Boolean desiredIsCoordinator = isSonosCoordinator(desiredDevice)
  // A member judged absent from a stale topology that is in fact in the group is kept, never evicted.
  requiredIds = fullRequiredIds.findAll { String id -> !absentIds.contains(id) || membersOfDesired.contains(id) }
  if(coordinatorOfDesired != coordinatorId && groupId && membersOfDesired.contains(coordinatorId) && !desiredIsCoordinator) {
    ChildDeviceWrapper prevCoordinator = coordinatorOfDesired ? rinconMap[coordinatorOfDesired] : null
    if(prevCoordinator != null) {
      Map<String, Map> finalExpectation = [:]
      requiredIds.each { String pid ->
        finalExpectation[pid] = [coordinatorId: coordinatorId, memberIds: requiredIds]
      }
      logDebug("on() removing coordinator ${coordinatorId} from ${coordinatorOfDesired} before exact assembly for ${groupDevice.getDeviceNetworkId()}")
      sendAssemblyDetach(assembly, prevCoordinator, coordinatorOfDesired, [coordinatorId], finalExpectation, resend)
      return true
    }
    logWarn("on() could not resolve previous coordinator ${coordinatorOfDesired} to detach ${coordinatorId}")
    return false
  }
  List<String> requiredSet = normalizeGroupPlayerIds(fullRequiredIds)
  // A follower in someone else's group needs no detach: joining it to this coordinator moves it in one step. Only a
  // required follower that leads outside players has to be released first, so that their group is not left to chance.
  String leadingFollowerId = requiredIds.find { String pid ->
    if(pid == coordinatorId) { return false }
    ChildDeviceWrapper f = rinconMap[pid]
    if(f == null || getGroupOperationChildValue(f, 'groupCoordinatorId')?.toString() != pid) { return false }
    return normalizeGroupPlayerIds(getGroupOperationChildValue(f, 'groupPlayerIds')).any { String m -> !requiredSet.contains(m) }
  }
  if(leadingFollowerId != null) {
    releaseLeadingFollower(assembly, rinconMap[leadingFollowerId], leadingFollowerId, requiredSet, rinconMap, resend)
    return true
  }
  Boolean isSolo = !groupId || membersOfDesired.isEmpty() || (membersOfDesired.size() == 1 && membersOfDesired[0] == coordinatorId)
  if(isSolo) {
    List<String> ordered = [coordinatorId] + requiredIds.findAll { String pid -> pid != coordinatorId }
    if(ordered.size() > 1) {
      logDebug("on() creating exact group ${ordered} with coordinator ${coordinatorId} for ${groupDevice.getDeviceNetworkId()}")
      awaitGroupAssemblyConfirmation(assembly, ordered)
      desiredDevice.playerCreateGroupRequest(JsonOutput.toJson([args: [ordered, null]]))
    } else {
      logDebug("on() already exact singleton for ${groupDevice.getDeviceNetworkId()}")
    }
    return false
  }
  if(!desiredIsCoordinator) {
    // coordinator claims coordinatorId but isGroupCoordinator still off — treat as detached, assemble by create
    List<String> ordered = [coordinatorId] + requiredIds.findAll { String pid -> pid != coordinatorId }
    logDebug("on() creating exact group ${ordered} with coordinator ${coordinatorId} for ${groupDevice.getDeviceNetworkId()}")
    awaitGroupAssemblyConfirmation(assembly, ordered)
    desiredDevice.playerCreateGroupRequest(JsonOutput.toJson([args: [ordered, null]]))
    return false
  }
  List<String> extras = membersOfDesired.findAll { String m -> !requiredSet.contains(m) }
  List<String> missing = requiredIds.findAll { String pid -> !membersOfDesired.contains(pid) }
  if(extras.isEmpty() && missing.isEmpty()) {
    return false
  }
  awaitGroupAssemblyConfirmation(assembly, requiredIds)
  if(extras && missing) {
    logDebug("on() evicting ${extras} and adding ${missing} in one step for ${groupDevice.getDeviceNetworkId()}")
    desiredDevice.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [missing, extras]]))
  } else if(extras) {
    logDebug("on() evicting extras ${extras} for ${groupDevice.getDeviceNetworkId()}")
    desiredDevice.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], extras]]))
  } else if(missing) {
    logDebug("on() adding missing ${missing} for ${groupDevice.getDeviceNetworkId()}")
    desiredDevice.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [missing, []]]))
  }
  return false
}

/**
 * Free a required follower that coordinates a group with outside players. Preferably hand coordination to an outside
 * player so that group carries on without it; with no outside player device to take over, remove the outsiders.
 */
void releaseLeadingFollower(Map assembly, ChildDeviceWrapper leader, String leaderId, List<String> requiredIds,
    Map<String, ChildDeviceWrapper> rinconMap, Boolean resend) {
  List<String> members = normalizeGroupPlayerIds(getGroupOperationChildValue(leader, 'groupPlayerIds'))
  List<String> outsiders = members.findAll { String id -> !requiredIds.contains(id) }
  String successorId = outsiders.find { String id -> rinconMap[id] != null }
  if(successorId == null) {
    logDebug("on() removing outside players ${outsiders} from the group led by ${leaderId}; none can take over")
    sendAssemblyDetach(assembly, leader, leaderId, outsiders, null, resend)
    return
  }
  List<String> remaining = members.findAll { String id -> id != leaderId }
  Map<String, Map> expected = [(leaderId): [coordinatorId: leaderId, memberIds: [leaderId]]]
  remaining.each { String id -> expected[id] = [coordinatorId: successorId, memberIds: remaining] }
  logDebug("on() passing coordination from ${leaderId} to outside player ${successorId} before exact assembly")
  sendAssemblyDetach(assembly, leader, leaderId, [leaderId], expected, resend)
}

/** Take the next additive-join step. Returns true while the coordinator transfer must be confirmed first. */
Boolean assembleAdditiveGroup(ChildDeviceWrapper groupDevice, Map assembly, Boolean resend) {
  Map<String, Object> target = getDeviceDataExactTarget(groupDevice)
  String coordinatorId = target.coordinatorId as String
  List<String> fullRequiredIds = (List<String>)target.requiredPlayerIds
  List<String> absentIds = (List<String>)(assembly.absentPlayerIds ?: [])
  List<String> requiredIds = fullRequiredIds.findAll { String id -> !absentIds.contains(id) }
  List<String> followerIds = (List<String>)target.followerIds
  if(!coordinatorId) {
    logWarn("joinPlayersToCoordinator() ignored for ${groupDevice.getDeviceNetworkId()}: no groupCoordinatorId in device data")
    return false
  }
  if(followerIds.isEmpty()) {
    logDebug("joinPlayersToCoordinator() no followers for ${groupDevice.getDeviceNetworkId()}")
    return false
  }
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  ChildDeviceWrapper desiredDevice = rinconMap[coordinatorId]
  if(desiredDevice == null) {
    logWarn("joinPlayersToCoordinator() ignored for ${groupDevice.getDeviceNetworkId()}: could not resolve coordinator ${coordinatorId}")
    return false
  }
  logDebug("joinPlayersToCoordinator() adaptive target coordinator=${coordinatorId} required=${requiredIds} for ${groupDevice.getDeviceNetworkId()}")
  String groupId = getGroupOperationChildValue(desiredDevice, 'groupId')?.toString()
  String coordinatorOfDesired = getGroupOperationChildValue(desiredDevice, 'groupCoordinatorId')?.toString()
  List<String> membersOfDesired = normalizeGroupPlayerIds(getGroupOperationChildValue(desiredDevice, 'groupPlayerIds'))
  Boolean desiredIsCoordinator = isSonosCoordinator(desiredDevice)
  requiredIds = fullRequiredIds.findAll { String id -> !absentIds.contains(id) || membersOfDesired.contains(id) }
  if(coordinatorOfDesired != coordinatorId && groupId && membersOfDesired.contains(coordinatorId) && !desiredIsCoordinator) {
    ChildDeviceWrapper prevCoordinator = coordinatorOfDesired ? rinconMap[coordinatorOfDesired] : null
    if(prevCoordinator != null) {
      // Re-read every time: the coordinator may have been regrouped since the last step.
      List<String> preservedMembers = new TreeSet<String>(membersOfDesired + requiredIds).toList()
      assembly.preservedPlayerIds = preservedMembers
      Map<String, Map> finalExpectation = [:]
      preservedMembers.each { String pid ->
        finalExpectation[pid] = [coordinatorId: coordinatorId, memberIds: preservedMembers]
      }
      logDebug("joinPlayersToCoordinator() removing coordinator ${coordinatorId} from ${coordinatorOfDesired} before join for ${groupDevice.getDeviceNetworkId()}")
      sendAssemblyDetach(assembly, prevCoordinator, coordinatorOfDesired, [coordinatorId], finalExpectation, resend)
      return true
    }
    logWarn("joinPlayersToCoordinator() could not resolve previous coordinator ${coordinatorOfDesired}")
    return false
  }
  List<String> missing = requiredIds.findAll { String pid -> pid != coordinatorId && !membersOfDesired.contains(pid) }
  if(missing.isEmpty()) {
    return false
  }
  Boolean isSolo = !groupId || membersOfDesired.isEmpty() || (membersOfDesired.size() == 1 && membersOfDesired[0] == coordinatorId)
  if(isSolo) {
    List<String> ordered = additiveRoster(coordinatorId, requiredIds, assembly)
    logDebug("joinPlayersToCoordinator() creating group ${ordered} with coordinator ${coordinatorId} for ${groupDevice.getDeviceNetworkId()}")
    awaitGroupAssemblyConfirmation(assembly, ordered)
    desiredDevice.playerCreateGroupRequest(JsonOutput.toJson([args: [ordered, null]]))
    return false
  }
  if(!desiredIsCoordinator) {
    List<String> ordered = additiveRoster(coordinatorId, requiredIds, assembly)
    logDebug("joinPlayersToCoordinator() creating group ${ordered} with coordinator ${coordinatorId} for ${groupDevice.getDeviceNetworkId()}")
    awaitGroupAssemblyConfirmation(assembly, ordered)
    desiredDevice.playerCreateGroupRequest(JsonOutput.toJson([args: [ordered, null]]))
    return false
  }
  logDebug("joinPlayersToCoordinator() adding ${missing} to coordinator ${coordinatorId} for ${groupDevice.getDeviceNetworkId()}")
  awaitGroupAssemblyConfirmation(assembly, membersOfDesired + missing)
  desiredDevice.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [missing, []]]))
  return false
}

Map buildGroupOperationTarget(ChildDeviceWrapper groupDevice, String groupingMode) {
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  List<String> requiredPlayerIds = new TreeSet<String>(getAllPlayersForGroupDevice(groupDevice).collect { String id -> id?.trim() }
      .findAll { String id -> id }).toList()
  Map configuredGroup = getConfiguredGroupDefinition(groupDevice)
  String configuredCoordinatorId = groupDevice.getDataValue('groupCoordinatorId') as String ?:
      configuredGroup.groupCoordinatorId as String
  if(configuredCoordinatorId && !requiredPlayerIds.contains(configuredCoordinatorId)) {
    requiredPlayerIds.add(configuredCoordinatorId)
    requiredPlayerIds = new TreeSet<String>(requiredPlayerIds).toList()
  }
  if(configuredGroup.playerIds instanceof Collection) {
    requiredPlayerIds = new TreeSet<String>(requiredPlayerIds + normalizeGroupPlayerIds(configuredGroup.playerIds)).toList()
  }
  ChildDeviceWrapper configuredCoordinator = configuredCoordinatorId ? rinconMap[configuredCoordinatorId] : null
  ChildDeviceWrapper activeCoordinator = resolveGroupCommandCoordinator(configuredCoordinator, requiredPlayerIds, rinconMap)
  ChildDeviceWrapper selectedCoordinator
  if(groupingMode in [GROUPING_MODE_EXPLICIT, GROUPING_MODE_ADDITIVE]) {
    // Both saved-group commands have a configured coordinator. Additive
    // membership may preserve extra players, but it must not select a
    // different coordinator just because another member is currently leader.
    selectedCoordinator = configuredCoordinator ?: activeCoordinator
  } else {
    selectedCoordinator = activeCoordinator ?: configuredCoordinator
  }
  String selectedId = selectedCoordinator?.getDataValue('id') as String
  return [
    requiredPlayerIds: requiredPlayerIds,
    configuredCoordinatorId: configuredCoordinatorId,
    desiredCoordinatorId: configuredCoordinatorId ?: selectedId,
    resolvedCoordinatorId: selectedId,
    missingPlayerIds: requiredPlayerIds.findAll { String id -> rinconMap[id] == null },
    playerIdsWithDevices: requiredPlayerIds.findAll { String id -> rinconMap[id] != null }
  ]
}

Map buildNewGroupOperation(ChildDeviceWrapper groupDevice, String groupingMode, Map target) {
  Long startTime = now()
  Map operation = [
    operationId: newGroupOperationId(),
    groupDni: groupDevice.getDeviceNetworkId(),
    groupingMode: groupingMode,
    requiredPlayerIds: target.requiredPlayerIds ?: [],
    configuredCoordinatorId: target.configuredCoordinatorId,
    desiredCoordinatorId: target.desiredCoordinatorId,
    resolvedCoordinatorId: target.resolvedCoordinatorId,
    allowExtraPlayers: groupingMode != GROUPING_MODE_EXPLICIT,
    mutateTopology: groupingMode != GROUPING_MODE_CURRENT,
    phase: 'ENSURE_GROUP',
    status: 'ENSURING_TOPOLOGY',
    createdAt: startTime,
    deadlineAt: startTime + GROUP_OPERATION_DEADLINE_SECONDS * 1000L,
    topologyDeadlineAt: startTime + GROUP_OPERATION_DEADLINE_SECONDS * 1000L,
    topologyAttempt: 0,
    stableObservations: 0,
    topologyFingerprint: null,
    topologyLastObservedAt: 0L,
    topologyObservations: [:],
    topologyMutationSent: false,
    topologyRequestId: null,
    topologyCheckRequestId: null,
    lastCommandAt: 0L,
    lastCommand: null,
    registeredPlayerIds: [],
    registrationRequestIds: [:],
    registrationRequestedAt: [:],
    registrationEventPlayerIds: [],
    observedPlayerIds: [],
    observedGroupId: null,
    observedCoordinatorId: null,
    lastTopologyObservations: [],
    evictUnlistedOnly: false
  ]
  return operation
}

/**
 * Store the expected end topology on each affected player device. Device data
 * values are shared with that device's driver instance and are hidden from the
 * Current States table.
 */
void startGroupTopologyOperation(ChildDeviceWrapper groupDevice, String groupingMode, Map args = [:]) {
  synchronized(appLock('work')) {
    String groupDni = groupDevice?.getDeviceNetworkId()
    if(!groupDni) { return }
    String normalizedMode = normalizeGroupOperationMode(groupingMode, GROUPING_MODE_EXPLICIT)
    Map active = getActiveGroupOperation()
    if(active && active.groupDni as String == groupDni) {
      if(active.groupingMode == normalizedMode && active.phase != 'COMPLETE') {
        runIn(GROUP_OPERATION_POLL_SECONDS, 'advanceGroupTopologyOperation', [
          overwrite: true,
          data: [operationId: active.operationId]
        ])
        return
      }
      cancelActiveGroupOperation(groupDni, 'SUPERSEDED_BY_GROUPING_REQUEST')
    }

    Map target = buildGroupOperationTarget(groupDevice, normalizedMode)
    if(!target.requiredPlayerIds || target.requiredPlayerIds.isEmpty()) {
      logWarn("Group operation for ${groupDni} has no configured players")
      return
    }
    if(target.missingPlayerIds && !target.missingPlayerIds.isEmpty()) {
      logWarn("Group operation for ${groupDni} is missing child devices for ${target.missingPlayerIds}")
    }

    Map operation = buildNewGroupOperation(groupDevice, normalizedMode, target)
    operation.evictUnlistedOnly = args?.evictUnlistedOnly == true ||
        args?.evictUnlistedOnly?.toString() == 'true'
    saveActiveGroupOperation(operation)
    registerGroupOperationOnPlayers(operation, operation.requiredPlayerIds)
    publishGroupOperationStatus(operation, 'ENSURING_TOPOLOGY')
    refreshGroupOperationTopology([operationId: operation.operationId])
    runIn(GROUP_OPERATION_POLL_SECONDS, 'advanceGroupTopologyOperation', [
      overwrite: true,
      data: [operationId: operation.operationId]
    ])
  }
}





void registerGroupOperationOnPlayers(Map operation, Collection ids) {
  synchronized(appLock('work')) {
    if(operation == null || !operation.operationId) { return }
    Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
    List<String> registered = normalizeGroupPlayerIds(operation.registeredPlayerIds)
    Map<String, String> requestIds = operation.registrationRequestIds instanceof Map
        ? (Map<String, String>)operation.registrationRequestIds
        : [:]
    Map<String, Long> requestedAt = operation.registrationRequestedAt instanceof Map
        ? (Map<String, Long>)operation.registrationRequestedAt
        : [:]
    normalizeGroupPlayerIds(ids).each { String playerId ->
      ChildDeviceWrapper player = rinconMap[playerId]
      if(player == null || registered.contains(playerId)) { return }
      String requestId = requestIds[playerId]
      if(!requestId) {
        requestId = UUID.randomUUID().toString()
        requestIds[playerId] = requestId
      }
      Long lastRequestedAt = requestedAt[playerId] ?: 0L
      if(lastRequestedAt > 0L && now() < lastRequestedAt + 5000L) { return }
      try {
        player.registerGroupTopologyOperation(operation.operationId as String, requestId)
        registered.add(playerId)
        requestedAt[playerId] = now()
        logDebug("Registered operation ${operation.operationId} on ${playerId} with request ${requestId}")
      } catch(Exception e) {
        requestedAt[playerId] = now()
        logWarn("Could not register group operation ${operation.operationId} on ${playerId}: ${e.message}")
      }
    }
    operation.registeredPlayerIds = new TreeSet<String>(registered).toList()
    operation.registrationRequestIds = requestIds
    operation.registrationRequestedAt = requestedAt
    saveActiveGroupOperation(operation)
  }
}



Map getCurrentHouseholdTopology() {
  return getCurrentReceivedZgtTopology()
}

Map buildGroupOperationTopologyObservations(Map operation, Map householdTopology) {
  List<String> requiredPlayerIds = normalizeGroupPlayerIds(operation?.requiredPlayerIds)
  List<Map> groups = householdTopology?.groups instanceof List
      ? (List<Map>)householdTopology.groups
      : []
  if(requiredPlayerIds.isEmpty() || groups.isEmpty()) { return [:] }

  Long observedAt = (householdTopology.observedAt ?: now()) as Long
  Map<String, Map> observations = [:]
  requiredPlayerIds.each { String playerId ->
    Map group = groups.find { Map item ->
      normalizeGroupPlayerIds(item?.playerIds).contains(playerId)
    }
    observations[playerId] = [
      groupId: group?.groupId?.toString(),
      coordinatorId: group?.coordinatorId?.toString(),
      playerIds: normalizeGroupPlayerIds(group?.playerIds),
      observedAt: observedAt
    ]
  }
  return observations
}

Map readGroupTopologyFromObservations(Map operation, Map recordedObservations) {
  List<String> requiredPlayerIds = normalizeGroupPlayerIds(operation?.requiredPlayerIds)
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  Map observationsByPlayer = recordedObservations instanceof Map ? recordedObservations : [:]
  List<Map> observations = []
  requiredPlayerIds.each { String playerId ->
    ChildDeviceWrapper player = rinconMap[playerId]
    Map recorded = observationsByPlayer[playerId] instanceof Map
        ? (Map)observationsByPlayer[playerId]
        : null
    Long observedAt = recorded?.observedAt as Long
    Boolean fresh = recorded != null
    String groupId = fresh
        ? recorded.groupId?.toString()
        : getGroupOperationChildValue(player, 'groupId')?.toString()
    String coordinatorId = fresh
        ? recorded.coordinatorId?.toString()
        : getGroupOperationChildValue(player, 'groupCoordinatorId')?.toString()
    List<String> playerIds = fresh
        ? normalizeGroupPlayerIds(recorded.playerIds)
        : normalizeGroupPlayerIds(getGroupOperationChildValue(player, 'groupPlayerIds'))
    if(player == null) {
      groupId = null
      coordinatorId = null
      playerIds = []
    }
    observations.add([
      playerId: playerId,
      groupId: groupId,
      coordinatorId: coordinatorId,
      playerIds: playerIds,
      fresh: fresh,
      observedAt: observedAt
    ])
  }

  Boolean fresh = !observations.isEmpty() && observations.every { Map item -> item.fresh == true }
  Boolean complete = fresh && observations.every { Map item ->
    item.groupId && item.coordinatorId && item.playerIds && !item.playerIds.isEmpty()
  }
  Boolean consistent = complete && observations.every { Map item ->
    item.groupId == observations[0].groupId &&
      item.coordinatorId == observations[0].coordinatorId &&
      normalizeGroupPlayerIds(item.playerIds) == normalizeGroupPlayerIds(observations[0].playerIds)
  }
  Map first = observations ? observations[0] : [:]
  String fingerprint = observations.collect { Map item ->
    "${item.playerId}:${item.groupId ?: ''}:${item.coordinatorId ?: ''}:${normalizeGroupPlayerIds(item.playerIds).join(',')}"
  }.join('|')
  return [
    fresh: fresh,
    consistent: consistent,
    groupId: consistent ? first.groupId as String : null,
    coordinatorId: consistent ? first.coordinatorId as String : null,
    playerIds: consistent ? normalizeGroupPlayerIds(first.playerIds) : [],
    observations: observations,
    fingerprint: fingerprint
  ]
}

Map readGroupOperationTopology(Map operation) {
  Map householdTopology = getCurrentHouseholdTopology()
  if(!householdTopology || householdTopology.isEmpty()) {
    householdTopology = getCurrentReceivedZgtTopology()
  }
  Map<String, Map> householdObservations =
      buildGroupOperationTopologyObservations(operation, householdTopology)
  if(!householdObservations.isEmpty()) {
    // Every player reports its own subscribed household ZGT snapshot.
    // Its latest source-observed message is authoritative over per-player caches.
    operation.topologyObservations = householdObservations
    return readGroupTopologyFromObservations(operation, householdObservations)
  }

  Map observations = operation?.topologyObservations instanceof Map
      ? (Map)operation.topologyObservations
      : [:]
  Map topology = readGroupTopologyFromObservations(operation, observations)
  List<Map> freshObservations = topology.observations instanceof List
      ? ((List<Map>)topology.observations).findAll { Map item -> item.fresh == true }
      : []
  if(freshObservations.isEmpty()) {
    return topology
  }

  // Before a household ZGT snapshot is available, a single player roster can
  // still confirm the requested members and coordinator.
  String preferredReporterId = operation?.desiredCoordinatorId as String
  if(!preferredReporterId && operation?.groupingMode == GROUPING_MODE_CURRENT) {
    preferredReporterId = operation?.resolvedCoordinatorId as String
  }
  List<Map> orderedObservations = preferredReporterId
      ? freshObservations.findAll { Map item -> item.playerId?.toString() == preferredReporterId } +
          freshObservations.findAll { Map item -> item.playerId?.toString() != preferredReporterId }
      : freshObservations
  Map acceptedObservation = orderedObservations.find { Map item ->
    Map candidate = [fresh: true, consistent: true, groupId: item.groupId,
        coordinatorId: item.coordinatorId, playerIds: item.playerIds]
    return isGroupTopologySatisfied(operation, candidate)
  }
  if(acceptedObservation == null) {
    return topology
  }
  List<String> playerIds = normalizeGroupPlayerIds(acceptedObservation.playerIds)
  Long acceptedObservedAt = acceptedObservation.observedAt as Long ?: 0L
  Boolean newerConflictingReport = freshObservations.any { Map item ->
    Long observedAt = item.observedAt as Long ?: 0L
    observedAt > acceptedObservedAt &&
        (item.groupId?.toString() != acceptedObservation.groupId?.toString() ||
         item.coordinatorId?.toString() != acceptedObservation.coordinatorId?.toString() ||
         normalizeGroupPlayerIds(item.playerIds) != playerIds)
  }
  if(newerConflictingReport) {
    return topology
  }
  topology.fresh = true
  topology.consistent = true
  topology.groupId = acceptedObservation.groupId as String
  topology.coordinatorId = acceptedObservation.coordinatorId as String
  topology.playerIds = playerIds
  topology.observations = [acceptedObservation]
  topology.authorityPlayerId = acceptedObservation.playerId as String
  topology.fingerprint = "${acceptedObservation.playerId}:${acceptedObservation.groupId}:${acceptedObservation.coordinatorId}:${playerIds.join(',')}"
  return topology
}

Boolean explicitFollowersConfirmGroupWasNotApplied(Map operation, Map topology) {
  if(operation?.groupingMode != GROUPING_MODE_EXPLICIT || !(topology?.observations instanceof List)) {
    return false
  }
  String coordinatorId = operation.desiredCoordinatorId as String
  List<String> followers = normalizeGroupPlayerIds(operation.requiredPlayerIds)
      .findAll { String playerId -> playerId != coordinatorId }
  if(!followers) { return false }
  List<Map> observations = (List<Map>)topology.observations
  return followers.every { String playerId ->
    Map observation = observations.find { Map item -> item.playerId?.toString() == playerId }
    observation?.fresh == true && observation.groupId && observation.coordinatorId == playerId &&
        normalizeGroupPlayerIds(observation.playerIds) == [playerId]
  }
}

Boolean isExplicitCoordinatorSolo(Map topology, String coordinatorId) {
  if(topology == null || coordinatorId == null) { return false }
  List<Map> observations = topology?.observations instanceof List ? (List<Map>)topology.observations : []
  if(observations.isEmpty()) { return false }
  Map coordinatorObservation = observations.find { Map item -> item.playerId?.toString() == coordinatorId && item.fresh == true }
  if(coordinatorObservation == null) { return false }
  if(coordinatorObservation.coordinatorId?.toString() != coordinatorId) { return false }
  List<String> members = normalizeGroupPlayerIds(coordinatorObservation.playerIds)
  return members == [coordinatorId]
}

List<Map> getExplicitAttachedFollowerObservations(Map topology, String coordinatorId, List<String> requiredPlayerIds) {
  if(topology == null || requiredPlayerIds == null || requiredPlayerIds.isEmpty()) { return [] }
  List<Map> observations = topology?.observations instanceof List ? (List<Map>)topology.observations : []
  if(observations.isEmpty()) { return [] }
  Set<String> requiredSet = new HashSet<String>(normalizeGroupPlayerIds(requiredPlayerIds))
  List<Map> attached = []
  requiredPlayerIds.each { String playerId ->
    if(playerId == coordinatorId) { return }
    Map observation = observations.find { Map item -> item.playerId?.toString() == playerId && item.fresh == true }
    if(observation == null) { return }
    if(!observation.groupId || !observation.coordinatorId) { return }
    List<String> members = normalizeGroupPlayerIds(observation.playerIds)
    if(members.isEmpty()) { return }
    Boolean hasOutside = members.any { String memberId -> !requiredSet.contains(memberId) }
    if(hasOutside) { attached.add(observation) }
  }
  return attached
}

Boolean isExplicitCoordinatorTransferDetached(Map topology, String coordinatorId, List<String> requiredPlayerIds) {
  if(topology == null || coordinatorId == null || requiredPlayerIds == null || requiredPlayerIds.isEmpty()) { return false }
  List<Map> observations = topology?.observations instanceof List ? (List<Map>)topology.observations : []
  if(observations.isEmpty()) { return false }
  Set<String> requiredSet = new HashSet<String>(normalizeGroupPlayerIds(requiredPlayerIds))
  if(requiredSet.isEmpty() || !requiredSet.contains(coordinatorId)) { return false }
  Boolean allDetached = requiredPlayerIds.every { String playerId ->
    Map observation = observations.find { Map item -> item.playerId?.toString() == playerId && item.fresh == true }
    if(observation == null) { return false }
    if(!observation.groupId || !observation.coordinatorId) { return false }
    List<String> members = normalizeGroupPlayerIds(observation.playerIds)
    if(members.isEmpty()) { return false }
    return requiredSet.containsAll(new HashSet<String>(members))
  }
  if(!allDetached) { return false }
  Map coordinatorObservation = observations.find { Map item -> item.playerId?.toString() == coordinatorId && item.fresh == true }
  if(coordinatorObservation == null) { return false }
  if(coordinatorObservation.coordinatorId?.toString() != coordinatorId) { return false }
  List<String> coordinatorMembers = normalizeGroupPlayerIds(coordinatorObservation.playerIds)
  return coordinatorMembers == [coordinatorId]
}

String summarizeGroupOperationTopology(Map topology) {
  List<Map> observations = topology?.observations instanceof List
      ? (List<Map>)topology.observations
      : []
  if(observations.isEmpty()) { return 'No configured player topology was available.' }
  return observations.collect { Map item ->
    "${item.playerId}: fresh=${item.fresh == true}, group=${item.groupId ?: 'unknown'}, coordinator=${item.coordinatorId ?: 'unknown'}, members=${normalizeGroupPlayerIds(item.playerIds).join(',') ?: 'unknown'}"
  }.join('; ')
}

Map readEvictionCoordinatorTopology(Map operation) {
  String configuredCoordinatorId = operation?.configuredCoordinatorId as String
  if(!configuredCoordinatorId) {
    return null
  }
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  ChildDeviceWrapper coordinator = rinconMap[configuredCoordinatorId]
  if(coordinator == null) {
    return null
  }

  String liveCoordinatorId = getGroupOperationChildValue(coordinator, 'groupCoordinatorId')?.toString()
  String groupId = getGroupOperationChildValue(coordinator, 'groupId')?.toString()
  List<String> playerIds = normalizeGroupPlayerIds(
    getGroupOperationChildValue(coordinator, 'groupPlayerIds')
  )
  Boolean isCoordinator = isSonosCoordinator(coordinator)
  if(liveCoordinatorId != configuredCoordinatorId || !groupId || playerIds.isEmpty() || !isCoordinator) {
    return null
  }

  return [
    fresh: true,
    consistent: true,
    groupId: groupId,
    coordinatorId: liveCoordinatorId,
    playerIds: playerIds,
    observations: [[
      playerId: configuredCoordinatorId,
      groupId: groupId,
      coordinatorId: liveCoordinatorId,
      playerIds: playerIds,
      fresh: true,
      observedAt: now()
    ]],
    fingerprint: "${groupId}:${liveCoordinatorId}:${playerIds.join(',')}"
  ]
}

/**
 * Return membership from the topology view that belongs to the coordinator
 * selected for an additive operation. When the required players are in
 * different groups, combining every observation would incorrectly make those
 * separate groups look like one group. The selected coordinator's cached
 * membership is the safe fallback until a fresh, consistent snapshot arrives.
 */
List<String> getAdditiveObservedPlayerIds(Map operation, Map topology) {
  if(topology?.consistent == true) {
    return normalizeGroupPlayerIds(topology.playerIds)
  }
  String coordinatorId = operation?.resolvedCoordinatorId as String
  List<Map> observations = topology?.observations instanceof List
      ? (List<Map>)topology.observations
      : []
  Map coordinatorObservation = observations.find { Map item ->
    item.playerId?.toString() == coordinatorId
  }
  if(coordinatorObservation == null && operation?.desiredCoordinatorId) {
    coordinatorObservation = observations.find { Map item ->
      item.playerId?.toString() == operation.desiredCoordinatorId.toString()
    }
  }
  return normalizeGroupPlayerIds(coordinatorObservation?.playerIds)
}

Boolean isGroupTopologySatisfied(Map operation, Map topology) {
  if(operation == null || topology?.consistent != true) { return false }
  Set<String> required = new HashSet<String>(normalizeGroupPlayerIds(operation.requiredPlayerIds))
  Set<String> observed = new HashSet<String>(normalizeGroupPlayerIds(topology.playerIds))
  if(required.isEmpty() || !topology.coordinatorId || !topology.groupId) { return false }
  if(operation.groupingMode == GROUPING_MODE_EXPLICIT) {
    String desiredCoordinatorId = operation.desiredCoordinatorId as String
    return required == observed && topology.coordinatorId == desiredCoordinatorId
  }
  // ADDITIVE accepts extra members, but saved-group additive requests still
  // require the saved coordinator. CURRENT remains a read-only observation.
  if(!observed.containsAll(required)) { return false }
  String desiredCoordinatorId = operation.desiredCoordinatorId as String
  return operation.groupingMode != GROUPING_MODE_ADDITIVE ||
      !desiredCoordinatorId || topology.coordinatorId == desiredCoordinatorId
}

void updateGroupTopologyStability(Map operation, Map topology) {
  Boolean satisfied = isGroupTopologySatisfied(operation, topology)
  if(!satisfied) {
    operation.stableObservations = 0
    operation.topologyFingerprint = null
    operation.topologyLastObservedAt = 0L
    return
  }
  Long latestObservedAt = topology.observations instanceof List
      ? ((List<Map>)topology.observations).findAll { Map item -> item.fresh == true }
          .collect { Map item -> item.observedAt as Long }
          .findAll { Long observedAt -> observedAt != null }
          .max()
      : null
  if(latestObservedAt == null) {
    operation.stableObservations = 0
    operation.topologyFingerprint = null
    operation.topologyLastObservedAt = 0L
    return
  }
  String fingerprint = topology.fingerprint as String
  Long previousObservedAt = operation.topologyLastObservedAt as Long ?: 0L
  if(fingerprint && fingerprint == operation.topologyFingerprint && latestObservedAt > previousObservedAt) {
    operation.stableObservations = ((operation.stableObservations ?: 0) as Integer) + 1
    operation.topologyLastObservedAt = latestObservedAt
  } else if(fingerprint != operation.topologyFingerprint) {
    operation.topologyFingerprint = fingerprint
    operation.stableObservations = 1
    operation.topologyLastObservedAt = latestObservedAt
  }
}



void requestGroupOperationTopology(Map operation, ChildDeviceWrapper player) {
  if(operation == null || player == null) { return }
  try {
    player.playerGetGroupsFull()
  } catch(Exception e) {
    logDebug("Could not refresh group topology from ${player.getDataValue('id')}: ${e.message}")
  }
}

void sendAdditiveGroupTopologyCommand(Map operation, Map topology,
    Map<String, ChildDeviceWrapper> rinconMap, List<String> requiredPlayerIds) {
  String coordinatorId = operation.desiredCoordinatorId as String ?: operation.configuredCoordinatorId as String
  ChildDeviceWrapper coordinator = coordinatorId ? rinconMap[coordinatorId] : null
  if(coordinator == null) {
    failGroupOperation(operation, 'COORDINATOR_UNAVAILABLE',
        "Could not resolve the configured coordinator ${coordinatorId ?: '(none)'} for additive grouping")
    return
  }
  operation.resolvedCoordinatorId = coordinatorId

  List<Map> observations = topology?.observations instanceof List
      ? (List<Map>)topology.observations
      : []

  if(operation.coordinatorTransferStarted == true) {
    if(operation.coordinatorTransferGroupCreated == true) {
      operation.lastCommand = 'refreshGroupTopology'
      requestGroupOperationTopology(operation, coordinator)
      ChildDeviceWrapper previousCoordinator = rinconMap[operation.coordinatorTransferPreviousCoordinatorId as String]
      if(previousCoordinator != null && previousCoordinator != coordinator) {
        requestGroupOperationTopology(operation, previousCoordinator)
      }
    } else {
      Map coordinatorObservation = observations.find { Map item ->
        item.playerId?.toString() == coordinatorId && item.fresh == true
      }
      List<String> coordinatorMembers = normalizeGroupPlayerIds(coordinatorObservation?.playerIds)
      if(coordinatorObservation?.coordinatorId?.toString() == coordinatorId &&
          coordinatorMembers == [coordinatorId]) {
        List<String> transferPlayerIds = normalizeGroupPlayerIds(operation.coordinatorTransferPlayerIds)
        if(!transferPlayerIds.contains(coordinatorId)) { transferPlayerIds.add(0, coordinatorId) }
        List<String> playerIdsInCoordinatorOrder = [coordinatorId] +
            transferPlayerIds.findAll { String playerId -> playerId != coordinatorId }
        operation.lastCommand = 'createAdditiveGroupAfterTransfer'
        operation.topologyRequestId = UUID.randomUUID().toString()
        logDebug("Dispatching additive coordinator restoration ${operation.topologyRequestId} for group operation ${operation.operationId}")
        coordinator.playerCreateGroupRequest(JsonOutput.toJson([args: [playerIdsInCoordinatorOrder, operation.musicContextGroupId as String]]))
        operation.coordinatorTransferGroupCreated = true
        operation.topologyMutationSent = true
      } else {
        operation.lastCommand = 'refreshGroupTopology'
        requestGroupOperationTopology(operation, coordinator)
        ChildDeviceWrapper previousCoordinator = rinconMap[operation.coordinatorTransferPreviousCoordinatorId as String]
        if(previousCoordinator != null && previousCoordinator != coordinator) {
          requestGroupOperationTopology(operation, previousCoordinator)
        }
      }
    }
  } else if(topology?.fresh == true && topology?.consistent == true &&
      topology.coordinatorId != coordinatorId &&
      normalizeGroupPlayerIds(topology.playerIds).contains(coordinatorId)) {
    ChildDeviceWrapper previousCoordinator = rinconMap[topology.coordinatorId as String]
    if(previousCoordinator == null) {
      failGroupOperation(operation, 'COORDINATOR_UNAVAILABLE',
          "Could not resolve current Sonos coordinator ${topology.coordinatorId} to transfer coordination to ${coordinatorId}")
      return
    }
    List<String> transferPlayerIds = normalizeGroupPlayerIds(topology.playerIds)
    Map<String, Map> finalTopologyExpectation = [:]
    transferPlayerIds.each { String playerId ->
      finalTopologyExpectation[playerId] = [coordinatorId: coordinatorId, memberIds: transferPlayerIds]
    }
    operation.coordinatorTransferStarted = true
    operation.coordinatorTransferGroupCreated = false
    operation.coordinatorTransferPlayerIds = transferPlayerIds
    operation.coordinatorTransferPreviousCoordinatorId = topology.coordinatorId as String
    operation.lastCommand = 'transferCoordinator'
    operation.topologyRequestId = UUID.randomUUID().toString()
    logDebug("Moving additive group coordination from ${topology.coordinatorId} to configured coordinator ${coordinatorId}")
    logDebug("Dispatching additive coordinator transfer ${operation.topologyRequestId} for group operation ${operation.operationId}")
      previousCoordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], [coordinatorId], finalTopologyExpectation]]))
    operation.topologyMutationSent = true
  } else {
    List<String> coordinatorObservedPlayerIds = getAdditiveObservedPlayerIds(operation, topology)
    if(topology?.consistent == true && topology.coordinatorId == coordinatorId) {
      coordinatorObservedPlayerIds = normalizeGroupPlayerIds(topology.playerIds)
    }
    if(topology?.fresh == true) { operation.topologyMutationSent = false }
    List<String> followersToAdd = requiredPlayerIds.findAll { String playerId ->
      playerId != coordinatorId && !coordinatorObservedPlayerIds.contains(playerId)
    }
    operation.lastCommand = 'addMissingPlayers'
    if(followersToAdd) {
      operation.topologyRequestId = UUID.randomUUID().toString()
      logDebug("Sending additive group mutation for ${operation.operationId}: configuredCoordinator=${coordinatorId}, add=${followersToAdd}")
      logDebug("Dispatching topology step ${operation.topologyRequestId} for group operation ${operation.operationId}")
      coordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [followersToAdd, []]]))
      operation.topologyMutationSent = true
    } else {
      operation.topologyRequestId = UUID.randomUUID().toString()
      logDebug("Dispatching topology check ${operation.topologyRequestId} for group operation ${operation.operationId}")
      requestGroupOperationTopology(operation, coordinator)
    }
  }

  operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
  operation.lastCommandAt = now()
  saveActiveGroupOperation(operation)
  runIn(1, 'refreshGroupOperationTopology', [overwrite: true, data: [operationId: operation.operationId]])
}

void sendGroupTopologyCommand(Map operation, Map topology) {
  synchronized(appLock('work')) {
    Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
    if(operation.evictUnlistedOnly == true) {
      Boolean topologyMutationSentNow = false
      String configuredCoordinatorId = operation.configuredCoordinatorId as String
      ChildDeviceWrapper configuredCoordinator = configuredCoordinatorId
          ? rinconMap[configuredCoordinatorId]
          : null
      if(!configuredCoordinatorId || configuredCoordinator == null) {
        Map configuredGroup = getConfiguredGroupDefinitionByDni(operation.groupDni as String)
        failGroupOperation(operation, 'COORDINATOR_UNAVAILABLE',
            "Could not resolve the configured coordinator ${configuredCoordinatorId ?: '(none)'} for unlisted-player eviction (group=${extractGroupNameFromDni(operation.groupDni as String) ?: '(unknown)'}, savedDefinitionFields=${configuredGroup.keySet()})")
        return
      }

      Boolean topologyCanBeChanged = topology?.fresh == true &&
          topology?.consistent == true &&
          topology.coordinatorId == configuredCoordinatorId &&
          topology.groupId && topology.playerIds
      if(!topologyCanBeChanged) {
        // Eviction is deliberately removal-only. Never create/rebuild a group
        // from an incomplete snapshot because that can transfer coordination
        // away from the configured active source player.
        operation.lastCommand = 'refreshGroupTopology'
        logDebug("Waiting for a fresh topology with configured coordinator ${configuredCoordinatorId} before evicting unlisted players")
        requestGroupOperationTopology(operation, configuredCoordinator)
      } else {
        List<String> requiredPlayerIds = normalizeGroupPlayerIds(operation.requiredPlayerIds)
        List<String> observedPlayerIds = normalizeGroupPlayerIds(topology.playerIds)
        List<String> extras = observedPlayerIds.findAll { String id -> !requiredPlayerIds.contains(id) }
        if(extras) {
          operation.lastCommand = 'removeExtraPlayers'
          operation.topologyRequestId = UUID.randomUUID().toString()
          logDebug("Dispatching topology step ${operation.topologyRequestId} for group operation ${operation.operationId}")
          logDebug("Evicting unlisted players ${extras} from group ${topology.groupId} using configured coordinator ${configuredCoordinatorId}")
          configuredCoordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], extras]]))
          topologyMutationSentNow = true
        } else {
          operation.lastCommand = 'refreshGroupTopology'
          requestGroupOperationTopology(operation, configuredCoordinator)
        }
      }
      operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
      operation.lastCommandAt = now()
      saveActiveGroupOperation(operation)
      if(topologyMutationSentNow) {
        // A mutation changes the group ID/membership, so start a new observation
        // window for its result. Read-only getGroups requests must not reset the
        // current window or their responses can be discarded as stale.
        runIn(1, 'refreshGroupOperationTopology', [
          overwrite: true,
          data: [operationId: operation.operationId]
        ])
      }
      return
    }

    String coordinatorId = operation.resolvedCoordinatorId as String
    ChildDeviceWrapper coordinator = coordinatorId ? rinconMap[coordinatorId] : null
    List<String> requiredPlayerIds = normalizeGroupPlayerIds(operation.requiredPlayerIds)
    List<String> observedPlayerIds = normalizeGroupPlayerIds(topology?.playerIds)
    if(operation.groupingMode == GROUPING_MODE_EXPLICIT) {
      coordinatorId = operation.desiredCoordinatorId as String ?: coordinatorId
      coordinator = coordinatorId ? rinconMap[coordinatorId] : coordinator
      if(coordinator == null) {
        failGroupOperation(operation, 'COORDINATOR_UNAVAILABLE', "Could not resolve explicit coordinator ${coordinatorId}")
        return
      }
      if(operation.coordinatorTransferStarted == true) {
        Boolean aggregateDetached = topology?.fresh == true && topology.coordinatorId == coordinatorId
        Boolean perPlayerDetached = isExplicitCoordinatorTransferDetached(topology, coordinatorId, requiredPlayerIds)
        if(aggregateDetached || perPlayerDetached) {
          // The configured coordinator has left the old group. It can now
          // create the requested group without Sonos retaining the old leader.
          // Fresh per-player reports can disagree with each other during the
          // handoff, so an inconsistent aggregate still confirms the split.
          if(perPlayerDetached && !aggregateDetached) {
            logDebug("Explicit coordinator transfer confirmed from fresh per-player observations (coordinator=${coordinatorId})")
          }
          operation.coordinatorTransferStarted = false
        } else if(isExplicitCoordinatorSolo(topology, coordinatorId)) {
          List<Map> attachedFollowers = getExplicitAttachedFollowerObservations(topology, coordinatorId, requiredPlayerIds)
          if(!attachedFollowers.isEmpty()) {
            Map<String, List<String>> followersByCoordinator = [:].withDefault { [] as List<String> }
            attachedFollowers.each { Map observation ->
              String currentCoordinatorId = observation.coordinatorId.toString()
              followersByCoordinator[currentCoordinatorId] << observation.playerId.toString()
            }
            String detachCoordinatorId = followersByCoordinator.keySet().first()
            List<String> followersToDetach = followersByCoordinator[detachCoordinatorId].unique()
            ChildDeviceWrapper detachCoordinator = rinconMap[detachCoordinatorId]
            if(detachCoordinator != null && followersToDetach) {
              operation.lastCommand = 'detachFollowerFromOldGroup'
              operation.topologyRequestId = UUID.randomUUID().toString()
              logDebug("Detaching requested followers ${followersToDetach} from old group ${detachCoordinatorId} before creating exact group with ${coordinatorId} for group operation ${operation.operationId}")
              logDebug("Dispatching topology step ${operation.topologyRequestId} for group operation ${operation.operationId}")
              detachCoordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], followersToDetach]]))
              operation.topologyMutationSent = true
              operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
              operation.lastCommandAt = now()
              saveActiveGroupOperation(operation)
              runIn(1, 'refreshGroupOperationTopology', [
                overwrite: true,
                data: [operationId: operation.operationId]
              ])
              return
            }
          }
          operation.lastCommand = 'refreshGroupTopology'
          operation.lastCommandAt = now()
          operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
          saveActiveGroupOperation(operation)
          requestGroupOperationTopology(operation, coordinator)
          ChildDeviceWrapper previousCoordinator = topology?.coordinatorId
              ? rinconMap[topology.coordinatorId as String]
              : null
          if(previousCoordinator != null && previousCoordinator != coordinator) {
            requestGroupOperationTopology(operation, previousCoordinator)
          }
          return
        } else {
          // Wait for Sonos to publish the split before issuing the second step.
          // Repeating createGroup against the still-joined players preserves the
          // existing coordinator and cannot complete a coordinator transfer.
          operation.lastCommand = 'refreshGroupTopology'
          operation.lastCommandAt = now()
          operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
          saveActiveGroupOperation(operation)
          requestGroupOperationTopology(operation, coordinator)
          ChildDeviceWrapper previousCoordinator = topology?.coordinatorId
              ? rinconMap[topology.coordinatorId as String]
              : null
          if(previousCoordinator != null && previousCoordinator != coordinator) {
            requestGroupOperationTopology(operation, previousCoordinator)
          }
          return
        }
      }
      // Sonos keeps the coordinator of an already grouped subset when a new
      // group is created around it. Break any conflicting subgroup made only
      // from target players first, so createGroup can elect the configured
      // coordinator instead of cycling between joining the subgroup and pulling
      // the configured coordinator back out of it.
      List<Map> topologyObservations = topology?.observations instanceof List
          ? (List<Map>)topology.observations
          : []
      List<String> requiredPlayerSet = normalizeGroupPlayerIds(requiredPlayerIds)
      Map<String, Map> observedTargetGroups = [:]
      topologyObservations.findAll { Map item ->
        item.fresh == true && item.groupId && item.coordinatorId && item.playerIds
      }.each { Map item ->
        List<String> memberIds = normalizeGroupPlayerIds(item.playerIds)
        if(memberIds.size() > 1 && requiredPlayerSet.containsAll(memberIds)) {
          String groupKey = item.groupId.toString()
          if(!observedTargetGroups.containsKey(groupKey)) {
            observedTargetGroups[groupKey] = [
              groupId: groupKey,
              coordinatorId: item.coordinatorId.toString(),
              memberIds: memberIds
            ]
          }
        }
      }
      // When the requested coordinator already leads a valid subset of the
      // exact target roster, preserve that group and attach only players that
      // are not already bound into another multi-player group. Rebuilding here
      // would interrupt active playback even though Sonos already has the
      // desired coordinator in place.
      Map coordinatorLedTargetSubset = observedTargetGroups.values().find { Map item ->
        item.coordinatorId == coordinatorId &&
            item.memberIds.contains(coordinatorId) &&
            item.memberIds.size() < requiredPlayerSet.size() &&
            item.groupId == topology?.groupId &&
            item.memberIds == normalizeGroupPlayerIds(topology?.playerIds)
      }
      if(topology?.fresh == true && topology?.consistent == true &&
          topology.coordinatorId == coordinatorId && coordinatorLedTargetSubset != null) {
        List<String> missingPlayers = requiredPlayerSet.findAll { String playerId ->
          !coordinatorLedTargetSubset.memberIds.contains(playerId)
        }
        Boolean missingPlayersAreUnattached = missingPlayers.every { String playerId ->
          !topologyObservations.any { Map item ->
            List<String> members = normalizeGroupPlayerIds(item.playerIds)
            item.fresh == true && item.groupId && item.groupId.toString() != coordinatorLedTargetSubset.groupId &&
                members.size() > 1 && members.contains(playerId)
          }
        }
        if(missingPlayers && missingPlayersAreUnattached) {
          operation.lastCommand = 'addMissingPlayers'
          operation.topologyRequestId = UUID.randomUUID().toString()
          logDebug("Expanding target subgroup ${coordinatorLedTargetSubset.memberIds} under its configured coordinator ${coordinatorId}; adding ${missingPlayers} for group operation ${operation.operationId}")
          logDebug("Dispatching topology step ${operation.topologyRequestId} for group operation ${operation.operationId}")
          coordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [missingPlayers, []]]))
          operation.topologyMutationSent = true
          operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
          operation.lastCommandAt = now()
          saveActiveGroupOperation(operation)
          runIn(1, 'refreshGroupOperationTopology', [
            overwrite: true,
            data: [operationId: operation.operationId]
          ])
          return
        }
      }
      Map conflictingTargetGroup = observedTargetGroups.values().find { Map item ->
        item.memberIds != requiredPlayerSet || item.coordinatorId != coordinatorId
      }
      if(conflictingTargetGroup != null) {
        String currentCoordinatorId = conflictingTargetGroup.coordinatorId as String
        List<String> followersToSplit = normalizeGroupPlayerIds(conflictingTargetGroup.memberIds)
            .findAll { String playerId -> playerId != currentCoordinatorId }
        ChildDeviceWrapper currentCoordinator = rinconMap[currentCoordinatorId]
        if(currentCoordinator != null && followersToSplit) {
          operation.lastCommand = 'splitConflictingTargetGroup'
          operation.topologyRequestId = UUID.randomUUID().toString()
          logDebug("Dispatching topology step ${operation.topologyRequestId} for group operation ${operation.operationId}")
          logDebug("Splitting existing target subgroup ${conflictingTargetGroup.memberIds} from coordinator ${currentCoordinatorId} before creating the exact group with ${coordinatorId}")
          currentCoordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], followersToSplit]]))
          operation.topologyMutationSent = true
          operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
          operation.lastCommandAt = now()
          saveActiveGroupOperation(operation)
          runIn(1, 'refreshGroupOperationTopology', [
            overwrite: true,
            data: [operationId: operation.operationId]
          ])
          return
        }
      }
      Boolean coordinatorTransferNeeded = topology?.fresh == true &&
          topology?.consistent == true &&
          topology.coordinatorId != coordinatorId &&
          observedPlayerIds.contains(coordinatorId) &&
          new HashSet<String>(observedPlayerIds).containsAll(new HashSet<String>(requiredPlayerIds))
      if(coordinatorTransferNeeded) {
        ChildDeviceWrapper previousCoordinator = rinconMap[topology.coordinatorId as String]
        if(previousCoordinator == null) {
          failGroupOperation(operation, 'COORDINATOR_UNAVAILABLE',
              "Could not resolve current Sonos coordinator ${topology.coordinatorId} to transfer coordination to ${coordinatorId}")
          return
        }
        operation.lastCommand = 'transferCoordinator'
        operation.topologyRequestId = UUID.randomUUID().toString()
        logDebug("Dispatching topology step ${operation.topologyRequestId} for group operation ${operation.operationId}")
        logDebug("Moving group coordination from ${topology.coordinatorId} to configured coordinator ${coordinatorId}")
        Map<String, Map> finalTopologyExpectation = [:]
        requiredPlayerIds.each { String playerId ->
          finalTopologyExpectation[playerId] = [
            coordinatorId: coordinatorId,
            memberIds: requiredPlayerIds
          ]
        }
        previousCoordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], [coordinatorId], finalTopologyExpectation]]))
        operation.coordinatorTransferStarted = true
        operation.topologyMutationSent = true
        operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
        operation.lastCommandAt = now()
        saveActiveGroupOperation(operation)
        runIn(1, 'refreshGroupOperationTopology', [
          overwrite: true,
          data: [operationId: operation.operationId]
        ])
        return
      }
      Boolean canEvictExtras = topology?.consistent == true &&
          topology.coordinatorId == coordinatorId &&
          new HashSet<String>(observedPlayerIds).containsAll(new HashSet<String>(requiredPlayerIds))
      if(canEvictExtras && observedPlayerIds.size() > requiredPlayerIds.size()) {
        List<String> extras = observedPlayerIds.findAll { String id -> !requiredPlayerIds.contains(id) }
        operation.lastCommand = 'removeExtraPlayers'
        operation.topologyRequestId = UUID.randomUUID().toString()
        logDebug("Dispatching topology step ${operation.topologyRequestId} for group operation ${operation.operationId}")
        coordinator.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], extras]]))
        operation.topologyMutationSent = true
      } else {
        operation.lastCommand = 'createExactGroup'
        operation.topologyRequestId = UUID.randomUUID().toString()
        logDebug("Dispatching topology step ${operation.topologyRequestId} for group operation ${operation.operationId}")
        // Put the configured coordinator first so it wins Sonos' equal-size tie-break.
        List<String> playerIdsInCoordinatorOrder = [coordinatorId] +
            requiredPlayerIds.findAll { String playerId -> playerId != coordinatorId }
        coordinator.playerCreateGroupRequest(JsonOutput.toJson([args: [playerIdsInCoordinatorOrder, operation.musicContextGroupId as String]]))
        operation.topologyMutationSent = true
      }
    } else if(operation.groupingMode == GROUPING_MODE_ADDITIVE) {
      sendAdditiveGroupTopologyCommand(operation, topology, rinconMap, requiredPlayerIds)
      return
    }
    operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
    operation.lastCommandAt = now()
    saveActiveGroupOperation(operation)
    runIn(1, 'refreshGroupOperationTopology', [
      overwrite: true,
      data: [operationId: operation.operationId]
    ])
  }
}

void refreshGroupOperationTopology(Map data = [:], Boolean resetStability = true) {
  synchronized(appLock('work')) {
    Map operation = getActiveGroupOperation()
    String callbackOperationId = data?.operationId as String
    if(operation == null || (callbackOperationId && callbackOperationId != operation.operationId)) {
      return
    }
    operation.topologyCheckRequestId = UUID.randomUUID().toString()
    logDebug("Starting topology observation ${operation.topologyCheckRequestId} for operation ${operation.operationId}")
    Map householdTopology = getCurrentHouseholdTopology()
    Map<String, Map> householdObservations = buildGroupOperationTopologyObservations(operation, householdTopology)
    Boolean hasHouseholdTopology = !householdObservations.isEmpty()
    operation.topologyObservations = hasHouseholdTopology ? householdObservations : [:]
    if(resetStability == true) {
      operation.stableObservations = 0
      operation.topologyFingerprint = null
      operation.topologyLastObservedAt = 0L
    }
    operation.observedGroupId = null
    operation.observedCoordinatorId = null
    operation.observedPlayerIds = []
    saveActiveGroupOperation(operation)
    if(!hasHouseholdTopology) {
      Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
      List<String> refreshIds = normalizeGroupPlayerIds(
        normalizeGroupPlayerIds(operation.requiredPlayerIds) +
        [operation.desiredCoordinatorId as String, operation.resolvedCoordinatorId as String]
      )
      refreshIds.each { String playerId ->
        ChildDeviceWrapper player = rinconMap[playerId]
        if(player != null) {
          try { player.playerGetGroupsFull() }
          catch(Exception e) { logDebug("Could not refresh group topology from ${playerId}: ${e.message}") }
        }
      }
    }
  }
}















/** Summarize the operation timeline that explains a topology or Favorite timeout. */
String summarizeGroupOperationProgress(Map operation) {
  if(operation == null) { return 'Operation state was unavailable.' }
  Long createdAt = operation.createdAt as Long ?: now()
  Long deadlineAt = operation.deadlineAt as Long ?: 0L
  List<Map> deferred = atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY] instanceof List
      ? (List<Map>)atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY]
      : []
  List<String> deferredCommands = deferred.findAll { Map item ->
    item.groupDni?.toString() == operation.groupDni?.toString()
  }.collect { Map item -> item.command?.toString() ?: 'unknown' }
  Long deadlineRemainingMs = deadlineAt > 0L ? deadlineAt - now() : 0L
  return "operation=${operation.operationId}, elapsedMs=${Math.max(0L, now() - createdAt)}, phase=${operation.phase ?: 'unknown'}, lastCommand=${operation.lastCommand ?: 'none'}, topologyAttempt=${operation.topologyAttempt ?: 0}, stableObservations=${operation.stableObservations ?: 0}, deadlineRemainingMs=${deadlineRemainingMs}, deferredCommands=${deferredCommands}"
}



/** Return the expired deadline phase, if any. */
String getExpiredGroupOperationDeadlinePhase(Map operation) {
  if(operation == null) { return null }
  Long currentTime = now()
  Long hardDeadlineAt = operation.deadlineAt as Long ?: 0L
  Long phaseDeadlineAt = operation.topologyDeadlineAt as Long ?: 0L
  if(phaseDeadlineAt <= 0L) { phaseDeadlineAt = hardDeadlineAt }
  if(phaseDeadlineAt > 0L && currentTime >= phaseDeadlineAt) {
    return 'group topology'
  }
  if(hardDeadlineAt > 0L && currentTime >= hardDeadlineAt) { return 'overall operation' }
  return null
}





void advanceGroupTopologyOperation(Map data = [:]) {
  countDiagnostic('advanceGroupTopologyOperation')
  timedExecution('advanceGroupTopologyOperation') {
    Long workWaitStart = now()
    synchronized(appLock('work')) {
      noteLockWait('work', workWaitStart)
      Map operation = getActiveGroupOperation()
      String callbackOperationId = data?.operationId as String
      if(operation == null || (callbackOperationId && callbackOperationId != operation.operationId)) {
        return
      }
      String expiredDeadlinePhase = getExpiredGroupOperationDeadlinePhase(operation)
      if(expiredDeadlinePhase) {
        String detail = "Timed out during ${expiredDeadlinePhase}. ${summarizeGroupOperationProgress(operation)}. "
        detail += "Last topology: ${summarizeGroupOperationTopology([observations: operation.lastTopologyObservations])}"
        failGroupOperation(operation, 'GROUP_OPERATION_TIMEOUT', detail)
        return
      }
      registerGroupOperationOnPlayers(operation, operation.requiredPlayerIds)

      Map topology = readGroupOperationTopology(operation)
      Map zgtReport = state[ZGT_LAST_REPORT_STATE_KEY] instanceof Map ? (Map)state[ZGT_LAST_REPORT_STATE_KEY] : [:]
      Long zgtReportAt = zgtReport.observedAt as Long
      List<Map> topologyObservations = topology.observations instanceof List ? (List<Map>)topology.observations : []
      logTrace("Group operation ${operation.operationId} topology read: fresh=${topology.fresh}, consistent=${topology.consistent}, " +
          "zgtReportAgeMs=${zgtReportAt != null ? now() - zgtReportAt : 'none'}, operationAgeMs=${now() - ((operation.createdAt as Long) ?: now())}, " +
          "observationAgesMs=${topologyObservations.collect { Map item -> item.observedAt != null ? now() - (item.observedAt as Long) : null }}, " +
          "reportedBefore=${topologyObservations.count { Map item -> item.observedAt != null && operation.createdAt != null && (item.observedAt as Long) < (operation.createdAt as Long) }}")
      if(operation.evictUnlistedOnly == true) {
        Map coordinatorTopology = readEvictionCoordinatorTopology(operation)
        if(coordinatorTopology != null) {
          // The configured coordinator's groupPlayerIds data value is updated by
          // its live group event stream and is authoritative for removal-only
          // eviction. A follower event is not required before acting.
          topology = coordinatorTopology
        }
      }
      operation.observedGroupId = topology.groupId
      operation.observedCoordinatorId = topology.coordinatorId
      operation.observedPlayerIds = normalizeGroupPlayerIds(topology.playerIds)
      operation.lastTopologyObservations = topology.observations ?: []
      if(operation.groupingMode == GROUPING_MODE_CURRENT && topology.coordinatorId) {
        operation.resolvedCoordinatorId = topology.coordinatorId as String
      }

      Boolean topologySatisfied = isGroupTopologySatisfied(operation, topology)
      if(!topologySatisfied) {
        if(topology.fresh == true) {
          operation.stableObservations = 0
          operation.topologyFingerprint = null
          operation.topologyLastObservedAt = 0L
          if(operation.groupingMode == GROUPING_MODE_EXPLICIT) {
            // A fresh coordinator report disproves the requested exact topology,
            // so a corrective createGroup command is now safe to consider.
            operation.topologyMutationSent = false
          }
        }
        if(operation.groupingMode == GROUPING_MODE_CURRENT && topology.fresh == true) {
          failGroupOperation(operation, 'CURRENT_TOPOLOGY_NOT_SATISFIED', 'The current group does not contain all configured players; no topology mutation was requested.')
          return
        }
        if(operation.groupingMode == GROUPING_MODE_EXPLICIT && topology.fresh != true &&
            (operation.topologyMutationSent == true || ((operation.stableObservations ?: 0) as Integer) > 0)) {
          Long commandAt = operation.lastCommandAt as Long ?: 0L
          Boolean waitingForTopologyResponse = commandAt > 0L &&
              now() < commandAt + GROUP_OPERATION_TOPOLOGY_COMMAND_WAIT_SECONDS * 1000L
          if(!waitingForTopologyResponse) {
            if(((operation.topologyAttempt ?: 0) as Integer) >= GROUP_OPERATION_MAX_TOPOLOGY_ATTEMPTS) {
              failGroupOperation(operation, 'TOPOLOGY_NOT_CONFIRMED',
                  "The group mutation was sent, but no fresh report from configured coordinator ${operation.desiredCoordinatorId} confirmed the topology: ${summarizeGroupOperationTopology(topology)}")
              return
            }
            if(operation.topologyMutationSent == true && operation.lastCommand == 'createExactGroup' &&
                explicitFollowersConfirmGroupWasNotApplied(operation, topology)) {
              // The followers have independently reported that they remain
              // standalone. Retry the explicit topology mutation instead of
              // polling indefinitely when the coordinator's report is missing.
              // The retry remains bounded by GROUP_OPERATION_MAX_TOPOLOGY_ATTEMPTS.
              operation.topologyMutationSent = false
              saveActiveGroupOperation(operation)
              try {
                sendGroupTopologyCommand(operation, topology)
              } catch(Exception e) {
                failGroupOperation(operation, 'GROUP_COMMAND_FAILED', e.message as String)
                return
              }
              publishGroupOperationStatus(operation, 'ENSURING_TOPOLOGY')
              runIn(GROUP_OPERATION_POLL_SECONDS, 'advanceGroupTopologyOperation', [
                overwrite: true,
                data: [operationId: operation.operationId]
              ])
              return
            }
            operation.lastCommand = 'refreshGroupTopology'
            operation.lastCommandAt = now()
            operation.topologyAttempt = ((operation.topologyAttempt ?: 0) as Integer) + 1
            saveActiveGroupOperation(operation)
            refreshGroupOperationTopology([operationId: operation.operationId], false)
          }
          saveActiveGroupOperation(operation)
          publishGroupOperationStatus(operation, 'ENSURING_TOPOLOGY')
          runIn(GROUP_OPERATION_POLL_SECONDS, 'advanceGroupTopologyOperation', [
            overwrite: true,
            data: [operationId: operation.operationId]
          ])
          return
        }
        operation.phase = 'ENSURE_GROUP'
        operation.status = 'ENSURING_TOPOLOGY'
        Long commandAt = operation.lastCommandAt as Long ?: 0L
        Boolean topologyMutationRecentlySent = commandAt > 0L &&
          operation.lastCommand in ['removeExtraPlayers', 'createExactGroup', 'addMissingPlayers',
            'transferCoordinator', 'createAdditiveGroupAfterTransfer', 'splitConflictingTargetGroup'] &&
          now() < commandAt + GROUP_OPERATION_TOPOLOGY_COMMAND_WAIT_SECONDS * 1000L
        Boolean waitingForFreshTopology = topology.fresh != true && commandAt > 0L &&
          now() < commandAt + GROUP_OPERATION_COMMAND_WAIT_SECONDS * 1000L
        if(!waitingForFreshTopology && !topologyMutationRecentlySent) {
          if(((operation.topologyAttempt ?: 0) as Integer) >= GROUP_OPERATION_MAX_TOPOLOGY_ATTEMPTS) {
            failGroupOperation(operation, 'TOPOLOGY_NOT_STABLE', "The requested group topology could not be confirmed: ${summarizeGroupOperationTopology(topology)}")
            return
          }
          try {
            sendGroupTopologyCommand(operation, topology)
          } catch(Exception e) {
            failGroupOperation(operation, 'GROUP_COMMAND_FAILED', e.message as String)
            return
          }
          if(getActiveGroupOperation()?.operationId?.toString() != operation.operationId?.toString()) {
            return
          }
        }
        saveActiveGroupOperation(operation)
        publishGroupOperationStatus(operation, 'ENSURING_TOPOLOGY')
        runIn(GROUP_OPERATION_POLL_SECONDS, 'advanceGroupTopologyOperation', [
          overwrite: true,
          data: [operationId: operation.operationId]
        ])
        return
      }

      if(operation.groupingMode == GROUPING_MODE_EXPLICIT) {
        operation.topologyMutationSent = false
      }
      updateGroupTopologyStability(operation, topology)
      completeGroupOperation(operation)
    }
  }
}

/**
 * Store the elected subscriber's parsed ZGT snapshot and defer player event publication. The sequence check,
 * the atomicState write and the topology store share one lock, so an older report that finishes building
 * its projection late can never replace the newer topology. Publication reads the stored snapshot.
 */
void setZgtPayload(Map<String, Object> payload) {
  checkCodeRevision()
  countDiagnostic("setZgtPayload:${payload?.sourceDni ?: 'unknown'}:requested=${payload?.requested == true}".toString())
  timedExecution('setZgtPayload') {
    if(!(payload?.followersByCoordinator instanceof Map) || !(payload?.groupNamesById instanceof Map)) { return }
    Map<String, List<String>> followersByCoordinator = [:]
    ((Map)payload.followersByCoordinator).each { Object rawCoordinator, Object rawFollowers ->
      String coordinator = rawCoordinator?.toString()
      if(coordinator) {
        List<String> followers = rawFollowers instanceof Collection
            ? ((Collection)rawFollowers).collect { Object id -> id?.toString() }.findAll { String id -> id && id != coordinator }.unique().sort(false)
            : []
        followersByCoordinator[coordinator] = followers
      }
    }
    Map<String, String> groupNamesById = [:]
    ((Map)payload.groupNamesById).each { Object rawId, Object rawName ->
      String groupId = rawId?.toString()
      if(groupId) { groupNamesById[groupId] = rawName?.toString() ?: groupId }
    }
    Map<String, Object> snapshot = [followersByCoordinator: followersByCoordinator, groupNamesById: groupNamesById]
    if(payload.groupIdsByCoordinator instanceof Map) {
      Map<String, String> groupIdsByCoordinator = [:]
      ((Map)payload.groupIdsByCoordinator).each { Object rawCoordinator, Object rawGroupId ->
        String coordinator = rawCoordinator?.toString()
        String groupId = rawGroupId?.toString()
        if(coordinator && groupId && groupNamesById.containsKey(groupId)) { groupIdsByCoordinator[coordinator] = groupId }
      }
      snapshot.groupIdsByCoordinator = groupIdsByCoordinator
    }
    Boolean publish = false
    Boolean membershipChanged = false
    String confirmOwnerDni = null
    Long confirmRevision = null
    List<List<String>> avtCoordinatorTransitions = []
    Long zgtWaitStart = now()
    synchronized(appLock('zgt')) {
      noteLockWait('zgt', zgtWaitStart)
      // The owner check and the topology write share the lock the election changes under, so a report that passed
      // the check cannot land after a handoff. A payload a player fetched on request (GetZoneGroupState) is not a
      // subscription delivery, so any player may send it as long as it is newer than the last authoritative update.
      if(payload.requested != true && !acceptZgtSource(payload.sourceDni?.toString())) { return }
      if(!acceptSequence("${payload.sourceDni}:zgt".toString(), payload.epoch, payload.sequence)) { return }
      Long requestedAt = payload.requestedAt instanceof Number ? ((Number)payload.requestedAt).longValue() : null
      Long lastUpdateAt = lastZgtUpdateAt()
      if(payload.requested == true && requestedAt != null && lastUpdateAt != null && requestedAt <= lastUpdateAt) {
        logDebug("Dropping stale requested ZGT payload from ${payload.sourceDni}: requestedAt=${requestedAt} <= lastUpdateAt=${lastUpdateAt}")
        return
      }
      if(payload.requested == true) {
        if(requestedAt != null) {
          appMemory().put(ZGT_LAST_UPDATE_AT_MEMORY_KEY, lastUpdateAt != null ? Math.max(lastUpdateAt, requestedAt) : requestedAt)
        }
      } else {
        long acceptedAt = now()
        appMemory().put(ZGT_LAST_UPDATE_AT_MEMORY_KEY, lastUpdateAt != null ? Math.max(lastUpdateAt, acceptedAt) : acceptedAt)
      }
      Object previousSnapshot = atomicState[ZGT_PAYLOAD_STATE_KEY]
      if(payload.requested != true) { recordZgtPayloadDelivery(payload.sourceDni?.toString()) }
      state[ZGT_LAST_REPORT_STATE_KEY] = [sourcePlayerDni: payload.sourceDni?.toString(), observedAt: now()]
      // This snapshot is the only topology store: every membership reader derives from it, so nothing can lag it.
      // Sonos repeats unchanged topology and reorders members between reports. Followers are sorted above, so an
      // equal snapshot means the topology did not change: skip the write and the volume recalculation. Player
      // names are resolved live, so a rename or recreated child still needs publication; changedChildAttributes
      // makes the no-change case emit nothing.
      publish = true
      if(previousSnapshot != snapshot) {
        atomicState[ZGT_PAYLOAD_STATE_KEY] = snapshot
        Map<String, List<Map>> previous = previousSnapshot instanceof Map
            ? buildZgtEventProjection((Map<String, Object>)previousSnapshot, false) : [:]
        // Group membership changes move every derived group volume and mute value.
        membershipChanged = rosterMembershipByCoordinator(previous) !=
            rosterMembershipByCoordinator(buildZgtEventProjection(snapshot, false))
        if(previousSnapshot instanceof Map) {
          Map rawPrevFollowers = ((Map)previousSnapshot).followersByCoordinator instanceof Map
              ? (Map)((Map)previousSnapshot).followersByCoordinator : [:]
          Map<String, String> oldCoordinators = zgtCoordinatorByPlayer((Map<String, List<String>>)rawPrevFollowers)
          Map<String, String> newCoordinators = zgtCoordinatorByPlayer(followersByCoordinator)
          Set<String> trackedRincons = new LinkedHashSet<String>(oldCoordinators.keySet())
          trackedRincons.addAll(newCoordinators.keySet())
          trackedRincons.each { String rincon ->
            String oldCoord = oldCoordinators[rincon] ?: rincon
            String newCoord = newCoordinators[rincon] ?: rincon
            if(oldCoord != newCoord) { avtCoordinatorTransitions << [rincon, newCoord] }
          }
        }
        if(membershipChanged && payload.requested == true && payload.skipSilentOwnerConfirm != true &&
            previousSnapshot instanceof Map) {
          Map currentElection = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], zgtWaitStart)
          if(currentElection != null && currentElection.lastPayloadAt instanceof Number) {
            confirmOwnerDni = currentElection.dni?.toString()
            confirmRevision = zgtElectionRevision(currentElection)
          }
        }
      }
    }
    if(publish) { runInMillis(1, 'publishZgtPlayerAttributes', [overwrite: true]) }
    if(publish && payload.batteryByRincon instanceof Map && !((Map)payload.batteryByRincon).isEmpty()) {
      // Latest-wins snapshot in app memory, delivered from a new execution (replaceable-snapshot exception).
      withMemoryMap(BATTERY_BY_RINCON_MEMORY_KEY) { Map<String, Object> store ->
        ((Map)payload.batteryByRincon).each { Object rincon, Object fields ->
          if(rincon && fields instanceof Map) { store[rincon.toString()] = new LinkedHashMap((Map)fields) }
        }
      }
      runInMillis(1, 'deliverBatteryStatus', [overwrite: true])
    }
    if(!avtCoordinatorTransitions.isEmpty()) { recordZgtAvtDestinationTransitions(avtCoordinatorTransitions) }
    if(publish && payload.endpoints instanceof List) { observePlayerEndpoints((List<Map>)payload.endpoints) }
    if(membershipChanged) { queueVolumeRecalculation([], [], true) }
    if(confirmOwnerDni) {
      runIn(ZGT_HEALTH_CONFIRM_SECONDS, 'confirmSilentZgtOwner', [
        overwrite: false,
        data: [ownerDni: confirmOwnerDni, electionRevision: confirmRevision, probeStartedAt: zgtWaitStart]
      ])
    }
    if(publish && payload.requested != true) {
      String token = null
      Long revision = null
      synchronized(appLock('startup')) {
        Map session = appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) instanceof Map
            ? (Map)appMemory().get(PLAYER_STARTUP_SESSION_MEMORY_KEY) : null
        Map zgtSession = session?.zgt instanceof Map ? (Map)session.zgt : [:]
        if(session?.status == 'running' && session.stage == 'zgt' &&
            zgtSession.candidateDni?.toString() == payload.sourceDni?.toString()) {
          zgtSession.payloadCount = ((zgtSession.payloadCount ?: 0) as Integer) + 1
          zgtSession.lastPayloadAt = now()
          token = session.token?.toString()
          revision = (zgtSession.revision ?: 0L) as Long
        }
      }
      if(token) {
        runInMillis(1, 'startupZgtPayloadCallback',
            [data: [token: token, revision: revision], overwrite: false])
      }
    }
  }
}

/**
 * Only the elected subscriber's ZGT deliveries are topology. A delivery from anyone else comes from a subscription
 * that should not exist (an evicted or superseded player), so it is dropped and that player is told to release it.
 * With no election on record (after an eviction) nothing is accepted until the next election.
 * App data only (no child calls), so it is safe to run from a child entry point.
 */
Boolean acceptZgtSource(String sourceDni) {
  if(!sourceDni) { return false }
  Map election = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now())
  if(election == null) {
    // Between an eviction and the next election nobody owns ZGT. A late payload must not reinstate the evicted
    // player; the next player to ask is elected. No release either: an election is about to happen.
    logDebug("Dropping ZGT payload from ${sourceDni}; no subscriber is elected")
    warnZgtDroppedWithoutElection(sourceDni)
    return false
  }
  if(election.dni == sourceDni) { return true }
  logDebug("Dropping ZGT payload from ${sourceDni}; the elected subscriber is ${election.dni}")
  requestZgtRelease(sourceDni, zgtElectionRevision(election))
  return false
}

/** Log (at most once a minute) at debug level when ZGT payloads are dropped for lack of an election. */
void warnZgtDroppedWithoutElection(String sourceDni) {
  Long nowMs = now()
  Boolean due = (Boolean)withMemoryMap(ZGT_DROP_LOG_MEMORY_KEY) { Map<String, Object> marks ->
    Long last = marks.lastWarnAt as Long
    if(last != null && nowMs - last < ZGT_DROP_LOG_INTERVAL_MS) { return false }
    marks.lastWarnAt = nowMs
    return true
  }
  if(due) {
    logDebug("Dropping ZGT payloads from ${sourceDni}: no election is stored (stored=${describeAppDataValue(atomicState[READY_FOR_ZGT_STATE_KEY])}, electionMadeThisSession=${zgtElectionMadeThisSession()})")
  }
}

/** Ask a non-elected player to release its ZGT subscription from a new execution, at most once per cooldown. */
void requestZgtRelease(String playerDni, Long revision) {
  Long nowMs = now()
  Boolean due = (Boolean)withMemoryMap(ZGT_RELEASE_REQUESTS_MEMORY_KEY) { Map<String, Object> requested ->
    Long last = requested[playerDni] as Long
    if(last != null && nowMs - last < ZGT_RELEASE_COOLDOWN_MS) { return false }
    requested[playerDni] = nowMs
    return true
  }
  if(!due) { return }
  countDiagnostic('zgtReleaseRequested')
  logDebug("Telling ${playerDni} to release its ZGT subscription; it is not the elected subscriber")
  runInMillis(1, 'deliverZgtRelease', [overwrite: false, data: [playerDni: playerDni, revision: revision]])
}

void deliverZgtRelease(Map data) {
  String playerDni = data?.playerDni?.toString()
  ChildDeviceWrapper player = playerDni ? getChildDevice(playerDni) : null
  if(player == null) { return }
  // Re-read the election: the player may have been elected since this release was queued, and the release must
  // carry the current revision so a stale one is ignored by the driver.
  Map current = null
  Long waitStart = now()
  synchronized(appLock('zgt')) {
    noteLockWait('zgt', waitStart)
    current = normalizeZgtElection(atomicState[READY_FOR_ZGT_STATE_KEY], now())
  }
  if(current != null && current.dni?.toString() == playerDni) {
    logDebug("Not releasing ${playerDni}: it holds the ZGT election now")
    return
  }
  Long revision = current != null ? zgtElectionRevision(current) : ((data?.revision ?: 0L) as Long)
  withMemoryMap(ZGT_GRANTED_MEMORY_KEY) { Map<String, Map> granted -> granted.remove(playerDni) }
  try { timedExecution('child.releaseZgtOwnership') { player.releaseZgtOwnership(revision) } }
  catch(Exception e) { logWarn("Could not tell ${playerDni} to release its ZGT subscription: ${e.message}") }
}

/** Mark the elected subscriber as delivering payloads, which ends its first-payload deadline. */
void recordZgtPayloadDelivery(String sourceDni) {
  Long nowMs = now()
  mutateAppData(READY_FOR_ZGT_STATE_KEY, 'recordZgtPayloadDelivery') { Object current ->
    Map election = normalizeZgtElection(current, nowMs)
    if(election == null || election.dni != sourceDni) { return current }
    appMemory().remove(ZGT_FAILED_CANDIDATES_MEMORY_KEY)
    appMemory().remove(ZGT_REELECTION_SWEEP_MEMORY_KEY)
    election.lastPayloadAt = nowMs
    return election
  }
}

/**
 * The Sonos group a coordinator leads. Sonos keeps a group's ID when its coordinator changes, so the ID can start with
 * another player's RINCON; the driver reports the pairing explicitly. A payload stored on a running hub before the
 * driver reported it carries no pairing, so it falls back to the ID prefix until the next ZGT report replaces it.
 */
String zgtGroupIdForCoordinator(Map payload, String coordinator) {
  if(!coordinator) { return null }
  Map<String, String> paired = payload?.groupIdsByCoordinator instanceof Map
      ? (Map<String, String>)payload.groupIdsByCoordinator : null
  if(paired != null) { return paired[coordinator]?.toString() ?: null }
  Map<String, String> names = payload?.groupNamesById instanceof Map ? (Map<String, String>)payload.groupNamesById : [:]
  return names.keySet().find { String candidate -> candidate.startsWith("${coordinator}:") }
}

/** Convert the ZGT transport into the existing internal topology event shape. */
Map<String, List<Map>> buildZgtEventProjection(Map<String, Object> payload, Boolean includeNames = true) {
  Map<String, List<String>> followers = payload?.followersByCoordinator instanceof Map
      ? (Map<String, List<String>>)payload.followersByCoordinator : [:]
  Map<String, String> names = payload?.groupNamesById instanceof Map
      ? (Map<String, String>)payload.groupNamesById : [:]
  Map<String, List<Map>> projection = [:]
  followers.each { String coordinator, List<String> ids ->
    String groupId = zgtGroupIdForCoordinator(payload, coordinator)
    if(!groupId) { return }
    List<String> memberIds = [coordinator]
    memberIds.addAll(ids ?: [])
    memberIds = memberIds.unique()
    List<Map> events = [
      [name: 'groupCoordinatorId', value: coordinator],
      [name: 'groupId', value: groupId],
      [name: 'groupMemberCount', value: memberIds.size()],
      [name: 'groupPlayerIds', value: memberIds.join(',')],
      [name: 'isGroupCoordinator', value: 'on'],
      [name: 'isGrouped', value: memberIds.size() > 1 ? 'on' : 'off']
    ]
    if(includeNames) {
      // Names resolve child devices, so membership-only readers (volume, routing) skip them.
      events << [name: 'groupCoordinatorName', value: getPlayerNameForRincon(coordinator)]
      events << [name: 'groupMemberNames', value: memberIds.collect { String id -> getPlayerNameForRincon(id) }.toString()]
      events << [name: 'groupName', value: names[groupId]]
    }
    projection[groupId] = events
  }
  return projection
}

String getPlayerNameForRincon(String rincon) {
  ChildDeviceWrapper player = findPlayerBySonosId(rincon)
  return player?.getDataValue('name')?.toString() ?: player?.label?.toString() ?: rincon ?: ''
}

/** Publish all topology attributes to every player child, including singleton/reset states. */
void publishZgtPlayerAttributes() {
  releaseStalledStartup()
  timedExecution('publishZgtPlayerAttributes') {
    synchronized(appLock('publish:zgt')) {
      Map payload = atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : [:]
      Map<String, List<String>> followers = payload.followersByCoordinator instanceof Map
          ? (Map<String, List<String>>)payload.followersByCoordinator : [:]
      Map<String, String> groupNames = payload.groupNamesById instanceof Map
          ? (Map<String, String>)payload.groupNamesById : [:]
      Map<String, String> coordinatorByPlayer = [:]
      Map<String, String> groupIdByCoordinator = [:]
      followers.each { String coordinator, List<String> ids ->
        String groupId = zgtGroupIdForCoordinator(payload, coordinator)
        if(!groupId) { return }
        groupIdByCoordinator[coordinator] = groupId
        coordinatorByPlayer[coordinator] = coordinator
        (ids ?: []).each { String rincon -> coordinatorByPlayer[rincon] = coordinator }
      }
      followers = sortedZgtFollowers(followers)
      getCurrentPlayerDevices().each { ChildDeviceWrapper player ->
        String rincon = player?.getDataValue('id')?.toString() ?: player?.getDeviceNetworkId()?.toString()
        if(!rincon) { return }
        String coordinator = coordinatorByPlayer[rincon] ?: rincon
        String groupId = groupIdByCoordinator[coordinator] ?: ''
        List<String> members = groupId ? [coordinator] + (followers[coordinator] ?: []) : [rincon]
        members = members.findAll { String id -> id }.unique()
        String coordinatorName = getPlayerNameForRincon(coordinator)
        List<String> memberNames = members.collect { String id -> getPlayerNameForRincon(id) }
        Map<String, Object> attributes = [
          groupCoordinatorId: coordinator,
          groupCoordinatorName: coordinatorName,
          groupId: groupId,
          groupMemberCount: members.size(),
          groupMemberNames: memberNames.toString(),
          // The driver names each group from its own ZoneGroupName or its coordinator; a player outside any
          // reported group is named after itself.
          groupName: (groupId ? groupNames[groupId]?.toString() : null) ?: coordinatorName,
          groupPlayerIds: members.join(','),
          isGroupCoordinator: rincon == coordinator ? 'on' : 'off',
          isGrouped: members.size() > 1 ? 'on' : 'off'
        ]
        sendChildAttributeEvents(player, changedChildAttributes(player, attributes))
      }
      if(isPlayerStartupMode()) { logDebug('Holding group device membership until player startup finishes') }
      else { publishZgtGroupAttributes(followers, payload) }
      // Every accepted topology delivery ends here, so this is where a returning speaker is noticed.
      startupQueueUnstartedPlayers(coordinatorByPlayer.keySet())
      // A new execution reads the attributes just sent.
      if(appMemory().get(PENDING_GROUP_ASSEMBLIES_MEMORY_KEY)) {
        runInMillis(1, 'evaluatePendingGroupAssemblies', [overwrite: true])
      }
      scheduleEvaluatePresets()
    }
  }
}

/** Each coordinator's followers in one stable order, computed once per publication (stored snapshots may predate sorting). */
Map<String, List<String>> sortedZgtFollowers(Map<String, List<String>> followersByCoordinator) {
  Map<String, List<String>> sorted = [:]
  (followersByCoordinator ?: [:]).each { String coordinator, List<String> followers ->
    sorted[coordinator] = (followers ?: []).sort(false)
  }
  return sorted
}

/**
 * Publish live membership and configuration status to every group child; followers must be pre-sorted. This is the
 * writer of a group device's switch and currentlyJoinedPlayers (seedGroupDeviceMembership publishes the same stored
 * snapshot to one device), so every update comes from one accepted ZGT snapshot and two sources can never disagree. A group joined additively within the last
 * GROUPING_CONTEXT_TTL_SECONDS is on when the live group contains its configured players; otherwise the live group
 * must match them exactly. Either way the configured coordinator must lead it.
 */
void publishZgtGroupAttributes(Map<String, List<String>> followersByCoordinator, Map topologySnapshot = null) {
  Map<String, String> coordinatorByPlayer = zgtCoordinatorByPlayer(followersByCoordinator)
  Map<String, ChildDeviceWrapper> playersById = zgtPlayersById()
  List<ChildDeviceWrapper> groupDevices = getCurrentGroupDevices().findAll { ChildDeviceWrapper child ->
    String dni = child?.getDeviceNetworkId()?.toString() ?: ''
    dni.contains(GROUP_DEVICE_DNI_MARKER) || child?.getDataValue('groupCoordinatorId') != null
  }
  groupDevices.each { ChildDeviceWrapper groupDevice ->
    publishZgtGroupAttributesFor(groupDevice, followersByCoordinator, coordinatorByPlayer, playersById, topologySnapshot)
  }
}

Map<String, String> zgtCoordinatorByPlayer(Map<String, List<String>> followersByCoordinator) {
  Map<String, String> coordinatorByPlayer = [:]
  (followersByCoordinator ?: [:]).each { String coordinator, List<String> followers ->
    coordinatorByPlayer[coordinator] = coordinator
    (followers ?: []).each { String follower -> coordinatorByPlayer[follower] = coordinator }
  }
  return coordinatorByPlayer
}

Map<String, ChildDeviceWrapper> zgtPlayersById() {
  Map<String, ChildDeviceWrapper> playersById = [:]
  getCurrentPlayerDevices().each { ChildDeviceWrapper player ->
    String rincon = player?.getDataValue('id')?.toString()
    if(rincon) { playersById[rincon] = player }
  }
  return playersById
}

/** Publish live membership (currentlyJoinedPlayers, switch) to one group device from one topology snapshot. */
void publishZgtGroupAttributesFor(ChildDeviceWrapper groupDevice, Map<String, List<String>> followersByCoordinator,
    Map<String, String> coordinatorByPlayer, Map<String, ChildDeviceWrapper> playersById, Map topologySnapshot = null) {
  String configuredCoordinator = groupDevice?.getDataValue('groupCoordinatorId')?.toString()
  String activeCoordinator = configuredCoordinator ? coordinatorByPlayer[configuredCoordinator] : null
  List<String> activeMembers = activeCoordinator
      ? [activeCoordinator] + (followersByCoordinator[activeCoordinator] ?: []) : []
  activeMembers = activeMembers.findAll { String id -> id }.unique()
  List<String> configuredMembers = configuredCoordinator
      ? normalizeGroupPlayerIds(getAllPlayersForGroupDevice(groupDevice)) : []
  if(configuredMembers.isEmpty() && configuredCoordinator) { configuredMembers = [configuredCoordinator] }
  Set<String> configuredSet = new LinkedHashSet<String>(configuredMembers)
  Set<String> activeSet = new LinkedHashSet<String>(activeMembers)
  String groupingMode = normalizeGroupOperationMode(
      getFreshGroupingContext(groupDevice.getDeviceNetworkId()?.toString())?.mode, GROUPING_MODE_EXPLICIT)
  Map topologyForRoster = topologySnapshot != null ? topologySnapshot :
      (atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : [:])
  Boolean membershipSatisfied = rosterSatisfied(groupingMode, activeSet, configuredSet,
      absentGroupMembers(configuredMembers, configuredCoordinator, topologyForRoster))
  Boolean exactMatch = configuredCoordinator != null && activeCoordinator == configuredCoordinator &&
      membershipSatisfied
  List<String> memberNames = activeMembers.collect { String id ->
    ChildDeviceWrapper player = playersById[id]
    player?.getDataValue('name')?.toString() ?: player?.label?.toString() ?: id
  }
  String joinedPlayers = memberNames.join(', ')
  Map topology = topologySnapshot != null ? topologySnapshot :
      (atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : [:])
  String activeGroupId = activeCoordinator ? zgtGroupIdForCoordinator(topology, activeCoordinator) : ''
  ChildDeviceWrapper activeCoordinatorDevice = activeCoordinator ? playersById[activeCoordinator] : null
  String activeCoordinatorName = activeCoordinatorDevice?.getDataValue('name')?.toString() ?:
      activeCoordinatorDevice?.label?.toString() ?: activeCoordinator ?: ''
  Map<String, Object> groupChanges = changedChildAttributes(groupDevice, [
    groupCoordinatorId: activeCoordinator ?: '',
    groupCoordinatorName: activeCoordinatorName,
    groupId: activeGroupId,
    currentlyJoinedPlayers: joinedPlayers,
    switch: exactMatch ? 'on' : 'off'
  ])
  if(!groupChanges.isEmpty()) { deliverGroupAttributes(groupDevice, groupChanges) }
}

/**
 * Seed one group device's membership from the stored topology snapshot. A new or refreshed group device otherwise
 * waits for the next ZGT payload, which may never come while the speakers are idle, and with its switch off it
 * accepts no playback attributes. Does nothing before any topology is stored or while player startup is running
 * (startup publishes every group once it opens). The publication runs through publishZgtPlayerAttributes, the same
 * replaceable job setZgtPayload schedules, so it always reads the latest stored snapshot and a refresh can never
 * write older membership over a newer topology.
 */
void seedGroupDeviceMembership(ChildDeviceWrapper groupDevice) {
  if(groupDevice == null || isPlayerStartupMode()) { return }
  Object stored = atomicState[ZGT_PAYLOAD_STATE_KEY]
  if(!(stored instanceof Map) || !(((Map)stored).followersByCoordinator instanceof Map)) { return }
  runInMillis(1, 'publishZgtPlayerAttributes', [overwrite: true])
}

void playerArrived(String rincon, String dni, String name) {
  logInfo("Sonos player arrived: ${name} (${rincon}, ${dni})")
}

void playerDeparted(String rincon, String dni, String name) {
  logInfo("Sonos player departed: ${name} (${rincon}, ${dni})")
}

/** Accept AlarmClock/AlarmRunning notifications and process each from its own execution. AVT uses putAvtEvents. */
void putPlayerUpnpEvents(Map payload) {
  String service = payload?.service?.toString()
  // Topology arrives only through setZgtPayload, the single membership path.
  if(service != 'AlarmClock' && service != 'AlarmRunning') { return }
  Map copy = new LinkedHashMap(payload)
  if(payload.events instanceof List) { copy.events = ((List<Map>)payload.events).collect { Map e -> new LinkedHashMap(e) } }
  if(!acceptSequence("${copy.sourceDni}:${service}".toString(), copy.epoch, copy.sequence)) { return }
  runInMillis(1, 'processUpnpNotificationCallback', [overwrite: false, data: copy])
}

void processUpnpNotificationCallback(Map notification) {
  if(!applySequence("${notification?.sourceDni}:${notification?.service}".toString(), notification?.epoch, notification?.sequence)) { return }
  processUpnpNotification(notification)
}

void processUpnpNotification(Map notification) {
  String service = notification?.service?.toString()
  if(service == 'AlarmClock') { processAlarmClockNotification(notification) }
  else if(service == 'AlarmRunning') { processAlarmRunningNotification(notification) }
}

Long lastZgtUpdateAt() {
  Object lastAtObj = appMemory().get(ZGT_LAST_UPDATE_AT_MEMORY_KEY)
  if(lastAtObj instanceof Number) { return ((Number)lastAtObj).longValue() }
  Object storedReport = state[ZGT_LAST_REPORT_STATE_KEY]
  if(storedReport instanceof Map && ((Map)storedReport).observedAt instanceof Number) {
    return ((Number)((Map)storedReport).observedAt).longValue()
  }
  return null
}

/**
 * A speaker that could not be reached when startup ran is skipped, and nothing else retries it. When it comes back,
 * Sonos sends the ZGT owner a new topology that lists it. Queue startup for every listed, enabled player that has not
 * been set up since its driver loaded, unless the running session is already starting it. Reports queue a player that
 * stays unset up no more often than STARTUP_RETRY_DELAYS_MS allows; a report that arrives during a wait schedules one
 * recheck, since no later report may come. Runs from scheduled callbacks (`publishZgtPlayerAttributes` under
 * `publish:zgt`); child lookups are read-only and no `zgt` or `work` lock is held.
 */
void startupQueueUnstartedPlayers(Collection<String> listedRincons) {
  Set<String> rincons = new LinkedHashSet<String>((listedRincons ?: []).findAll { String id -> id })
  List<Long> waits = []
  rincons.each { String rincon ->
    ChildDeviceWrapper player = findPlayerBySonosId(rincon)
    String dni = player?.getDeviceNetworkId()?.toString()
    if(!dni) { return }
    if(isPlayerDisabled(player)) {
      // Re-enabling starts over rather than serving out an old wait.
      clearStartupRetry(dni)
      return
    }
    if(playerStartupStatusBody(dni) in ['queued', 'active']) { return }
    Boolean setUp = true
    try { setUp = player.playerSetUpThisLoad() == true }
    catch(Exception e) { logDebug("Could not read setup state for ${dni}: ${e.message}") }
    if(setUp) {
      clearStartupRetry(dni)
      return
    }
    Long waitMs = startupRetryWaitMs(dni)
    if(waitMs > 0L) {
      waits.add(waitMs)
      return
    }
    // Not queued when the running session already finished with this player; ask again once it can have closed.
    if(!enqueuePlayerStartupRequest(dni, 'zgtArrival')) {
      waits.add(STARTUP_RETRY_DELAYS_MS[0])
      return
    }
    recordStartupRetry(dni)
  }
  if(waits) { runInMillis(waits.min(), 'recheckUnstartedPlayers', [overwrite: true]) }
}

/** Milliseconds until a topology report may queue this player again; zero when it may now. */
Long startupRetryWaitMs(String dni) {
  Long nowMs = now()
  return (Long)withMemoryMap(PLAYER_STARTUP_RETRY_MEMORY_KEY) { Map<String, Map> retries ->
    Math.max(0L, ((retries[dni]?.nextAt ?: 0L) as Long) - nowMs)
  }
}

/** Count a topology-driven startup attempt and set the wait before the next one. */
void recordStartupRetry(String dni) {
  Long nowMs = now()
  Integer attempts = (Integer)withMemoryMap(PLAYER_STARTUP_RETRY_MEMORY_KEY) { Map<String, Map> retries ->
    Integer count = ((retries[dni]?.attempts ?: 0) as Integer) + 1
    Long delayMs = STARTUP_RETRY_DELAYS_MS[Math.min(count, STARTUP_RETRY_DELAYS_MS.size()) - 1]
    retries[dni] = [attempts: count, nextAt: nowMs + delayMs]
    return count
  }
  Long minutes = STARTUP_RETRY_DELAYS_MS[Math.min(attempts, STARTUP_RETRY_DELAYS_MS.size()) - 1].intdiv(60000L)
  String message = "Queuing startup for ${dni}; it is in the Sonos topology but has not been set up since it loaded " +
      "(attempt ${attempts}, next no sooner than ${minutes} minutes)"
  if(attempts == STARTUP_RETRY_DELAYS_MS.size()) {
    logWarn("${dni} keeps failing startup; retries are now ${minutes} minutes apart. ${message}")
  } else if(attempts > 1) {
    logInfo(message)
  } else {
    logDebug(message)
  }
}

/** Deferred look at the stored topology for players a report listed while their retry wait was still running. */
void recheckUnstartedPlayers() {
  Map payload = atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : [:]
  Map<String, List<String>> followers = payload.followersByCoordinator instanceof Map
      ? (Map<String, List<String>>)payload.followersByCoordinator : [:]
  startupQueueUnstartedPlayers(zgtCoordinatorByPlayer(followers).keySet())
}

// =============================================================================
// AVT delivery
// Players parse AVT and hand the sendEvent-ready maps to putAvtEvents. Nothing in
// the receiving methods touches a child device; the callback applies with the
// app-level sendEvent(dni, map) in emitChildEvent, which never takes a child device handle.
// =============================================================================

void putAvtEvents(String dni, List<Map> events, Object epoch, Object sequence) {
  checkCodeRevision()
  if(!dni || !(events instanceof List) || events.isEmpty()) { return }
  if(!playerReportsReady(epoch)) { return }
  List<Map> candidates = []
  for(Map event : events) {
    if(event?.name && event.containsKey('value')) { candidates.add(event) }
  }
  List<Map> incoming = []
  // The sequence check and the cache merge share one lock, so an older report that stalls after
  // passing the check can never overwrite values a newer report already stored.
  synchronized(appLock('avt')) {
    Set<String> accepted = avtNamesPassingSequence(SEQUENCE_ACCEPTED_MEMORY_KEY, dni, candidates, epoch, sequence, false)
    Map<String, Map> store = appMemoryMap(AVT_EVENTS_BY_DNI_STATE_KEY)
    // AVT LastChange payloads are deltas, so the cache keeps the latest value per event name.
    Map<String, Map> latestByName = new LinkedHashMap<String, Map>()
    for(Map event : (List<Map>)(store[dni] ?: [])) { latestByName[event.name.toString()] = event }
    for(Map event : candidates) {
      if(!accepted.contains(event.name.toString())) { continue }
      // The callback gates by the event's own sequence; memory keeps only name and value.
      incoming << new LinkedHashMap(event)
      Map stored = new LinkedHashMap(event)
      stored.remove('sequence')
      latestByName[event.name.toString()] = stored
    }
    store[dni] = new ArrayList<Map>(latestByName.values())
  }
  if(incoming.isEmpty()) { return }
  // Scheduled job data is written to the hub database, so it carries only what the callback publishes. The classified
  // playback source and the trackData fields (raw DIDL) stay in the memory above: the source is never published, and
  // the callback reads the trackData fields from memory, only when a destination has trackData enabled.
  List<Map> carried = []
  Map trackDataEvent = null
  for(Map event : incoming) {
    String name = event.name.toString()
    if(name == TRACK_DATA_FIELDS_AVT_EVENT) {
      if(trackDataEvent == null) { trackDataEvent = event }
    } else if(name != PLAYBACK_SOURCE_AVT_EVENT) { carried.add(event) }
  }
  Boolean deliverTrackData = trackDataEvent != null && isTrackDataWantedForCoordinator(dni)
  if(carried.isEmpty() && !deliverTrackData) { return }
  advanceAvtDestinationOwner(dni, dni)
  Map<String, Object> data = [dni: dni, events: carried, epoch: epoch, sequence: sequence]
  // Only the sequence travels; the callback reads the fields from memory.
  if(deliverTrackData) { data.trackDataSequence = trackDataEvent.containsKey('sequence') ? trackDataEvent.sequence : sequence }
  runInMillis(1, 'applyAvtCallback', [overwrite: false, data: data])
}

/**
 * The AVT event names that pass a sequence gate. An event may carry its own sequence (values the player derived from
 * its merged snapshot, stamped when derived); the rest use the payload's sequence.
 */
Set<String> avtNamesPassingSequence(String memoryKey, String dni, List<Map> events, Object epoch, Object sequence,
    Boolean allowEqual) {
  Map<Object, List<String>> namesBySequence = new LinkedHashMap<Object, List<String>>()
  for(Map event : (events ?: [])) {
    Object eventSequence = event.containsKey('sequence') ? event.sequence : sequence
    if(!namesBySequence.containsKey(eventSequence)) { namesBySequence[eventSequence] = [] }
    namesBySequence[eventSequence] << event.name.toString()
  }
  Set<String> passing = new LinkedHashSet<String>()
  for(Map.Entry<Object, List<String>> batch : namesBySequence.entrySet()) {
    passing.addAll(namesPassingSequence(memoryKey, "${dni}:avt".toString(), batch.value, epoch, batch.key, allowEqual))
  }
  return passing
}

/**
 * Whether any destination of this coordinator's AVT publishes trackData: the coordinator (and its group devices, which
 * use its preferences) or a follower. Reads app data only; with trackData disabled on every player (the default) it
 * returns without looking up the group.
 */
Boolean isTrackDataWantedForCoordinator(String coordinatorDni) {
  Map snapshots = atomicState[PLAYER_PREFERENCES_BY_DNI_STATE_KEY] instanceof Map
      ? (Map)atomicState[PLAYER_PREFERENCES_BY_DNI_STATE_KEY] : [:]
  Boolean anyEnabled = snapshots.values().any { Object snapshot ->
    snapshot instanceof Map && !toBooleanPreference(((Map)snapshot).containsKey('disableTrackDataEvents')
        ? ((Map)snapshot).disableTrackDataEvents : true, true)
  }
  if(!anyEnabled) { return false }
  if(!isPlayerAttributeDisabledByDni(coordinatorDni, 'trackData')) { return true }
  return getGroupMemberDnis(coordinatorDni).any { String dni -> !isPlayerAttributeDisabledByDni(dni, 'trackData') }
}

// =============================================================================
// RC delivery
// Players parse RenderingControl and hand the sendEvent-ready maps to putRcEvents, stamped where the
// notification was first observed. The entry point only checks the sequence and schedules; the
// callback applies each name no newer report already applied, under a per-player lock, with the
// app-level sendEvent(dni, map), and folds volume and mute into the group-state readings.
// =============================================================================

void putRcEvents(String dni, List<Map> events, Object epoch, Object sequence) {
  checkCodeRevision()
  if(!dni || !(events instanceof List) || events.isEmpty()) { return }
  if(!playerReportsReady(epoch)) { return }
  List<Map> candidates = []
  List<String> names = []
  for(Map event : events) {
    if(event?.name && event.value != null) {
      candidates.add(event)
      names.add(event.name.toString())
    }
  }
  Set<String> accepted = namesPassingSequence(SEQUENCE_ACCEPTED_MEMORY_KEY, "${dni}:rc".toString(), names, epoch, sequence, false)
  List<Map> incoming = []
  for(Map event : candidates) {
    if(accepted.contains(event.name.toString())) { incoming.add(new LinkedHashMap(event)) }
  }
  if(incoming.isEmpty()) { return }
  runInMillis(1, 'applyRcCallback', [overwrite: false, data: [dni: dni, events: incoming, epoch: epoch, sequence: sequence]])
}

void applyRcCallback(Map data) {
  String dni = data?.dni?.toString()
  List<Map> incoming = data?.events instanceof List ? (List<Map>)data.events : []
  if(!dni || incoming.isEmpty()) { return }
  Integer restoreLevel = null
  Boolean refreshPreferences = false
  // Claim and publish under one per-player lock so apply order matches sequence order.
  synchronized(appLock("publish:${dni}:rc".toString())) {
    List<String> names = []
    for(Map event : incoming) { names.add(event.name.toString()) }
    Set<String> current = namesPassingSequence(SEQUENCE_APPLIED_MEMORY_KEY, "${dni}:rc".toString(),
        names, data.epoch, data.sequence, true)
    List<Map> events = []
    String playerId = getPlayerRinconByDni(dni)
    Map reading = [:]
    Map controlValues = [:]
    for(Map event : incoming) {
      String name = event.name.toString()
      if(!current.contains(name)) { continue }
      events.add(event)
      if(name == 'volume' || name == 'mute') { reading[name] = event.value }
      if(name in ['mute', 'nightMode', 'speechEnhancement']) { controlValues[name] = event.value }
    }
    // A partial report must merge with the player's known state, so fill what this player has not reported
    // yet from its attributes first, before this batch is published and they change. A batch that carries both
    // values has nothing to merge, so it reads no child.
    ChildDeviceWrapper player = reading.isEmpty() || (reading.containsKey('volume') && reading.containsKey('mute'))
        ? null : getChildDevice(dni)
    if(player != null) { seedPlayerReadings([player]) }
    Map decision = unmuteRestoreDecision(dni, playerId, reading)
    restoreLevel = (Integer)decision.level
    refreshPreferences = decision.refreshPreferences == true
    for(Map event : events) { sendChildEventByDni(dni, event.name.toString(), event.value) }
    if(!reading.isEmpty()) { recordPlayerReading(playerId, reading) }
    // The player mirrors these onto its component switches. That call only writes child events and never
    // calls back into the app, so it stays inside the lock and the switches follow the same order.
    if(!controlValues.isEmpty()) { syncPlayerControlChildren(dni, controlValues) }
  }
  // Calls that can reach back into the app run outside the lock.
  if(refreshPreferences) { requestPlayerPreferenceSnapshot(dni) }
  if(restoreLevel != null && isLatestAppliedRc(dni, data.epoch, data.sequence)) {
    ChildDeviceWrapper player = getChildDevice(dni)
    if(player != null) {
      logDebug("Restoring ${dni} to volume ${restoreLevel} after unmute")
      try { player.setLevel(restoreLevel as BigDecimal) }
      catch(Exception e) { logWarn("Could not restore volume ${restoreLevel} on ${dni} after unmute: ${e.message}") }
    }
  }
}

/** True when no newer volume or mute report has been applied for this player since the given one. */
Boolean isLatestAppliedRc(String dni, Object epochRaw, Object sequenceRaw) {
  Long epoch = sequenceNumber(epochRaw)
  Long sequence = sequenceNumber(sequenceRaw)
  if(epoch == null || sequence == null) { return true }
  synchronized(appLock('sequence')) {
    Map<String, Map> marks = appMemoryMap(SEQUENCE_APPLIED_MEMORY_KEY)
    return ['volume', 'mute'].every { String name ->
      Map mark = marks.get("${dni}:rc:${name}".toString())
      mark == null || (Long)mark.epoch < epoch || ((Long)mark.epoch == epoch && (Long)mark.sequence <= sequence)
    }
  }
}

/** Ask a player to resend its preference snapshot; a snapshot saved before a setting existed lacks it. */
void requestPlayerPreferenceSnapshot(String dni) {
  ChildDeviceWrapper player = getChildDevice(dni)
  if(player == null) { return }
  try { player.sendPlayerPreferencesToParent() }
  catch(Exception e) { logWarn("Could not request the preference snapshot from ${dni}: ${e.message}") }
}

/**
 * Track each player's last non-zero volume and decide whether this report calls for the AirPlay unmute fix:
 * a muted to unmuted transition with the fix enabled while the player is at volume 0 (AirPlay streams can
 * come back from mute there). A normal unmute at a non-zero volume is left alone so it never cancels a fade.
 * Returns [level: Integer] to restore, [refreshPreferences: true] when the stored preference snapshot predates
 * the setting, or an empty map. Callers hold the per-player RC publish lock, which orders the transitions.
 */
Map unmuteRestoreDecision(String dni, String playerId, Map reading) {
  Integer volume = parseReadingVolume(reading.volume)
  if(volume != null && volume > 0) {
    withMemoryMap(UNMUTE_RESTORE_LEVELS_MEMORY_KEY) { Map<String, Object> levels -> levels[dni] = volume }
  }
  if(!playerId || parseReadingMute(reading.mute) != 'unmuted') { return [:] }
  Map prior = (Map)withMemoryMap(PLAYER_READINGS_STATE_KEY) { Map<String, Map> readings ->
    readings[playerId] instanceof Map ? new LinkedHashMap((Map)readings[playerId]) : new LinkedHashMap()
  }
  if(parseReadingMute(prior.mute) != 'muted') { return [:] }
  Map<String, Object> snapshot = getPreferenceSnapshotByDni(PLAYER_PREFERENCES_BY_DNI_STATE_KEY, dni)
  if(!snapshot.containsKey('enableAirPlayUnmuteVolumeFix')) { return [refreshPreferences: true] }
  if(!toBooleanPreference(snapshot.enableAirPlayUnmuteVolumeFix, true)) { return [:] }
  Integer knownVolume = volume != null ? volume : parseReadingVolume(prior.volume)
  if(knownVolume != null && knownVolume > 0) { return [:] }
  Integer level = (Integer)withMemoryMap(UNMUTE_RESTORE_LEVELS_MEMORY_KEY) { Map<String, Object> levels -> levels[dni] as Integer }
  if(level == null) {
    logDebug("Skipping AirPlay unmute volume restore for ${dni} because no saved volume is known")
    return [:]
  }
  return [level: level]
}

void syncPlayerControlChildren(String dni, Map controlValues) {
  ChildDeviceWrapper player = getChildDevice(dni)
  // An already queued callback can outlive the driver that submitted it.
  if(player == null || !player.hasAttribute('transportURI')) { return }
  try { player.syncControlChildren(controlValues) }
  catch(Exception e) { logWarn("Could not sync control switches on ${dni}: ${e.message}") }
}

List<Map> getStoredAvtEvents(String dni) {
  return (List<Map>)withMemoryMap(AVT_EVENTS_BY_DNI_STATE_KEY) { Map<String, Map> store ->
    List<Map> stored = store[dni?.toString()] as List<Map>
    return stored != null ? new ArrayList<Map>(stored) : new ArrayList<Map>()
  }
}

/** Thread-safe per-destination AVT ownership map ([coordinatorDni, generation] by player DNI). */
ConcurrentHashMap<String, Map> avtDestOwnerMap() {
  ConcurrentHashMap<String, Object> memory = appMemory()
  Object existing = memory.get(AVT_DEST_OWNER_MEMORY_KEY)
  if(existing instanceof ConcurrentHashMap) { return (ConcurrentHashMap<String, Map>)existing }
  ConcurrentHashMap<String, Map> created = new ConcurrentHashMap<String, Map>()
  Object previous = memory.putIfAbsent(AVT_DEST_OWNER_MEMORY_KEY, created)
  return previous instanceof ConcurrentHashMap ? (ConcurrentHashMap<String, Map>)previous : created
}

/** Advance and record the active AVT source owner for targetDni; returns the new generation. */
Long advanceAvtDestinationOwner(String targetDni, String ownerDni) {
  if(!targetDni || !ownerDni) { return null }
  ConcurrentHashMap<String, Map> owners = avtDestOwnerMap()
  Long nextGeneration
  synchronized(appLock("avt:dest:${targetDni}".toString())) {
    Map existing = owners.get(targetDni)
    Long prevGeneration = existing?.generation instanceof Number ? ((Number)existing.generation).longValue() : 0L
    nextGeneration = prevGeneration + 1L
    owners.put(targetDni, [coordinatorDni: ownerDni, generation: nextGeneration])
  }
  return nextGeneration
}

/** Update destination AVT owners after a ZGT coordinator change so stale replays from old coordinators are rejected. */
void recordZgtAvtDestinationTransitions(List<List<String>> transitions) {
  if(!transitions) { return }
  ConcurrentHashMap<String, Map> owners = avtDestOwnerMap()
  transitions.each { List<String> pair ->
    if(pair == null || pair.size() < 2) { return }
    String playerDni = getPlayerDniByRincon(pair[0])
    if(!playerDni) { return }
    String newOwnerDni = getPlayerDniByRincon(pair[1]) ?: playerDni
    synchronized(appLock("avt:dest:${playerDni}".toString())) {
      Map existing = owners.get(playerDni)
      if(existing == null || existing.coordinatorDni?.toString() != newOwnerDni) {
        Long prevGeneration = existing?.generation instanceof Number ? ((Number)existing.generation).longValue() : 0L
        owners.put(playerDni, [coordinatorDni: newOwnerDni, generation: prevGeneration + 1L])
      }
    }
  }
}

String resolvePlayerRinconByDni(String dni) {
  if(!dni) { return null }
  return getCurrentPlayerDevices().find { ChildDeviceWrapper player ->
    player?.getDeviceNetworkId()?.toString() == dni
  }?.getDataValue('id')?.toString()
}

@CompileStatic
String getZgtCoordinatorRincon(Map payload, String playerRincon) {
  if(payload == null || !playerRincon) { return null }
  Object raw = payload.followersByCoordinator
  if(!(raw instanceof Map)) { return null }
  Map followersByCoordinator = (Map)raw
  if(followersByCoordinator.containsKey(playerRincon)) { return playerRincon }
  for(Object entryObj : followersByCoordinator.entrySet()) {
    Map.Entry entry = (Map.Entry)entryObj
    if(entry.value instanceof Collection && ((Collection)entry.value).any { Object id -> id?.toString() == playerRincon }) {
      return entry.key?.toString()
    }
  }
  return null
}

/** A follower just started following this coordinator RINCON; replay the coordinator's cached AVT to it. */
void requestCoordinatorEvents(String coordinatorRincon, String followerDni) {
  if(!playerReportsReady(null)) { return }
  String coordinatorDni = getPlayerDniByRincon(coordinatorRincon)
  if(!coordinatorDni || !followerDni) {
    logDebug("Ignoring coordinator AVT request from ${followerDni ?: 'unknown'}: coordinator ${coordinatorRincon ?: 'unknown'} is not a known player")
    return
  }
  Long replayGeneration = advanceAvtDestinationOwner(followerDni, coordinatorDni)
  if(getStoredAvtEvents(coordinatorDni).isEmpty()) {
    logDebug("No cached AVT for coordinator ${coordinatorRincon}; asking it to resend its last full AVT for ${followerDni}")
    // The player sends only changed attributes, so a cleared cache is refilled by asking for the last full set.
    runInMillis(1, 'requestAvtSnapshotCallback', [overwrite: false, data: [dni: coordinatorDni]])
    return
  }
  runInMillis(1, 'applyAvtCallback',
      [overwrite: false, data: [dni: coordinatorDni, targetDnis: [followerDni], replayGeneration: replayGeneration]])
}

void requestAvtSnapshotCallback(Map data) {
  ChildDeviceWrapper coordinator = data?.dni ? getChildDevice(data.dni.toString()) : null
  if(coordinator == null) { return }
  try { coordinator.resendAvtSnapshot() }
  catch(Exception e) { logWarn("Could not ask ${data.dni} to resend its AVT: ${e.message}") }
}

void applyAvtCallback(Map data) {
  String dni = data?.dni?.toString()
  if(!dni) { return }
  List<Map> events
  List<String> targets = data.targetDnis instanceof Collection
      ? ((Collection)data.targetDnis).collect { Object id -> id.toString() } : null
  Long replayGeneration = data.replayGeneration instanceof Number ? ((Number)data.replayGeneration).longValue() : null
  // Claim and publish under one per-coordinator lock so apply order matches sequence order.
  synchronized(appLock("publish:${dni}:avt".toString())) {
    if(data.events instanceof List) {
      // Skip event names a newer AVT delta already applied.
      List<Map> gated = new ArrayList<Map>((List<Map>)data.events)
      if(data.trackDataSequence != null) { gated << [name: TRACK_DATA_FIELDS_AVT_EVENT, sequence: data.trackDataSequence] }
      Set<String> current = avtNamesPassingSequence(SEQUENCE_APPLIED_MEMORY_KEY, dni, gated, data.epoch, data.sequence, true)
      events = ((List<Map>)data.events).findAll { Map event -> current.contains(event.name.toString()) }
      if(current.contains(TRACK_DATA_FIELDS_AVT_EVENT)) {
        // Memory holds the newest accepted fields (latest wins); the job data never carries them.
        Map stored = getStoredAvtEvents(dni).find { Map event -> event?.name?.toString() == TRACK_DATA_FIELDS_AVT_EVENT }
        if(stored != null) { events = events + [new LinkedHashMap(stored)] }
      }
    } else {
      events = getStoredAvtEvents(dni)
    }
    applyAvtEvents(dni, events, targets, replayGeneration)
  }
}

/**
 * Apply AVT events from a coordinator to its player targets (default: the coordinator and every follower
 * in its group, plus group devices). An explicit target list limits delivery to those player DNIs.
 */
void applyAvtEvents(String coordinatorDni, List<Map> events, List<String> targetDnis = null, Long replayGeneration = null) {
  if(!coordinatorDni || !events) { return }
  // Preset match IDs are internal typed data for the preset switches; they never become attributes or events.
  events = capturePresetMatchEvents(coordinatorDni, events)
  // The classified playback source stays in the AVT memory for announcement policy; it is never published.
  events = events.findAll { Map event -> event?.name?.toString() != PLAYBACK_SOURCE_AVT_EVENT }
  if(!events) { return }
  List<String> playerTargets = targetDnis ?: getGroupMemberDnis(coordinatorDni)
  for(String dni : playerTargets) { sendAvtEventsToDni(dni, events, false, coordinatorDni, replayGeneration) }
  if(targetDnis == null) {
    for(String dni : getGroupDeviceDnisForCoordinator(getPlayerRinconByDni(coordinatorDni))) {
      sendAvtEventsToDni(dni, events, true, coordinatorDni)
    }
  }
}

void sendAvtEventsToDni(String dni, List<Map> events, Boolean groupDevice, String coordinatorDni = null,
    Long replayGeneration = null) {
  String sourceDni = coordinatorDni ?: dni
  if(!groupDevice) {
    List<String> refusedNames = []
    Boolean crossDeviceWrite = dni != sourceDni
    String sourceRincon = crossDeviceWrite ? resolvePlayerRinconByDni(sourceDni) : null
    String targetRincon = crossDeviceWrite ? resolvePlayerRinconByDni(dni) : null
    ConcurrentHashMap<String, Map> owners = avtDestOwnerMap()
    Map playModeValues = [:]
    synchronized(appLock("avt:dest:${dni}".toString())) {
      Map owner = owners.get(dni)
      if(replayGeneration != null) {
        if(owner?.coordinatorDni?.toString() != sourceDni ||
            !(owner?.generation instanceof Number) ||
            ((Number)owner.generation).longValue() != replayGeneration.longValue()) {
          logDebug("Dropping stale coordinator AVT replay from ${sourceDni} to ${dni} (generation=${replayGeneration})")
          return
        }
      } else if(!crossDeviceWrite && owner != null && owner.coordinatorDni?.toString() != dni) {
        logDebug("Dropping stale self AVT update for ${dni}: current owner is ${owner.coordinatorDni}")
        return
      }
      if(replayGeneration == null && crossDeviceWrite && targetRincon && sourceRincon) {
        Map zgtPayload = atomicState[ZGT_PAYLOAD_STATE_KEY] instanceof Map ? (Map)atomicState[ZGT_PAYLOAD_STATE_KEY] : null
        String liveCoordRincon = getZgtCoordinatorRincon(zgtPayload, targetRincon)
        if(liveCoordRincon != null && liveCoordRincon != sourceRincon) {
          logDebug("Dropping coordinator AVT push from ${sourceDni} to ${dni}: live ZGT coordinator is ${liveCoordRincon}")
          return
        }
        if(owner != null && owner.coordinatorDni?.toString() != sourceDni) {
          logDebug("Dropping coordinator AVT push from ${sourceDni} to ${dni}: destination owner is ${owner.coordinatorDni}")
          return
        }
      }
      for(Map event : formatUpnpEventsForDni(events, null, dni, false)) {
        String name = event.name.toString()
        if(isPlayerAttributeDisabledByDni(dni, name)) { continue }
        String result = sendChildEventByDniResult(dni, name, event.value)
        if(result == 'failed') { refusedNames << (event.sourceName ?: name).toString() }
        else if(result == 'sent' && PLAY_MODE_CONTROL_ATTRIBUTES.contains(name)) { playModeValues[name] = event.value }
      }
      // Record the newest published values under the lock; the sync below sends this record, not the batch.
      if(!playModeValues.isEmpty()) {
        withMemoryMap(PLAY_MODE_LATEST_MEMORY_KEY) { Map<String, Map> latest ->
          Map merged = latest[dni] instanceof Map ? new LinkedHashMap((Map)latest[dni]) : new LinkedHashMap()
          merged.putAll(playModeValues)
          latest[dni] = merged
        }
      }
    }
    // The player mirrors these onto its component switches, one call per batch, after the app lock is released
    // because it is a call into a child. A refused attribute is skipped so a switch never runs ahead of its player.
    if(!playModeValues.isEmpty()) {
      Map newest = (Map)withMemoryMap(PLAY_MODE_LATEST_MEMORY_KEY) { Map<String, Map> latest ->
        latest[dni] instanceof Map ? new LinkedHashMap((Map)latest[dni]) : new LinkedHashMap(playModeValues)
      }
      syncPlayerControlChildren(dni, newest)
    }
    if(!refusedNames.isEmpty()) {
      clearCoordinatorAvtSentValues(sourceDni, dni, refusedNames)
    }
    return
  }
  ChildDeviceWrapper group = getChildDevice(dni)
  if(group == null) { return }
  List<String> refusedNames = []
  // The active check and the writes share the group's lock with its switch change and reset.
  synchronized(appLock("group:${dni}".toString())) {
    List<Map> deliverable = events
    if(isGroupGuardEnabled(group) && group.currentValue('switch', true)?.toString() != 'on') {
      // An inactive group takes no playback attributes, so skip formatting and artwork work; activation republishes.
      deliverable = (events ?: []).findAll { Map event ->
        String name = event?.name?.toString()
        !GROUP_PLAYBACK_ATTRIBUTES.contains(name) && name != TRACK_DATA_FIELDS_AVT_EVENT
      }
    }
    if(!deliverable) { return }
    // A group device's trackData follows its coordinator's trackData preferences, as group reconstruction does.
    for(Map event : formatUpnpEventsForDni(deliverable, null, dni, true, sourceDni)) {
      String name = event.name.toString()
      if(sendChildEventByDniResult(dni, name, event.value) == 'failed') {
        refusedNames << (event.sourceName ?: name).toString()
      }
    }
  }
  if(!refusedNames.isEmpty()) {
    clearCoordinatorAvtSentValues(sourceDni, dni, refusedNames)
  }
}

/**
 * A publication that failed for a reason other than hub load must invalidate the originating coordinator's AVT
 * marks, so the next notification sends it again. Hub load refusals are dropped and replaced by the recovery.
 */
void clearCoordinatorAvtSentValues(String coordinatorDni, String destinationDni, List<String> names) {
  ChildDeviceWrapper coordinator = coordinatorDni ? getChildDevice(coordinatorDni) : null
  if(coordinator != null) {
    try { coordinator.clearAvtSentValues(names) }
    catch(Exception e) {
      logWarn("Could not clear AVT sent-value marks for coordinator ${coordinatorDni} after refusal to ${destinationDni}: ${e.message}")
    }
  }
}

/** Player children keyed by Sonos RINCON id, from a single pass over the children. */
Map<String, ChildDeviceWrapper> buildPlayersByRincon() {
  Map<String, ChildDeviceWrapper> byRincon = [:]
  getCurrentPlayerDevices().each { ChildDeviceWrapper player ->
    String rincon = player.getDataValue('id')?.toString()
    if(rincon) { byRincon[rincon] = player }
  }
  return byRincon
}

/** Send an attribute only when the child does not already hold that value. */
void sendChildEventIfChanged(ChildDeviceWrapper child, String name, Object value) {
  if(child == null || !name || value == null) { return }
  if(child.currentValue(name)?.toString() == value.toString()) { return }
  sendChildEventByDni(child.getDeviceNetworkId()?.toString(), name, value)
}

Boolean sendChildEventByDni(String dni, String name, Object value) {
  return sendChildEventByDniResult(dni, name, value) == 'sent'
}

/** As emitChildEventResult; a missing DNI, name or value is 'failed'. */
String sendChildEventByDniResult(String dni, String name, Object value) {
  if(!dni || !name || value == null) { return 'failed' }
  return emitChildEventResult(dni, [name: name, value: value])
}

String getPlayerDniByRincon(String rincon) {
  if(!rincon) { return null }
  return getCurrentPlayerDevices().find { ChildDeviceWrapper player ->
    player.getDataValue('id')?.toString() == rincon
  }?.getDeviceNetworkId()?.toString()
}

String getPlayerRinconByDni(String dni) {
  if(!dni) { return null }
  return getChildDevice(dni)?.getDataValue('id')?.toString()
}

List<String> getGroupMemberDnis(String coordinatorDni) {
  String coordinatorId = getPlayerRinconByDni(coordinatorDni)
  if(!coordinatorId) { return [] }
  List<String> memberIds = [coordinatorId]
  getStoredZgtEventsMap().each { String groupId, List<Map> groupEvents ->
    String leader = groupEvents.find { Map e -> e?.name?.toString() == 'groupCoordinatorId' }?.value?.toString()
    if(leader == coordinatorId) {
      memberIds.addAll(normalizeGroupPlayerIds(
          groupEvents.find { Map e -> e?.name?.toString() == 'groupPlayerIds' }?.value?.toString()))
    }
  }
  return memberIds.unique().collect { String id -> getPlayerDniByRincon(id) }.findAll { String dni -> dni }
}

List<String> getGroupDeviceDnisForCoordinator(String coordinatorId) {
  Map<String, String> registry = state[GROUP_DEVICE_COORDINATORS_STATE_KEY] instanceof Map
      ? (Map<String, String>)state[GROUP_DEVICE_COORDINATORS_STATE_KEY] : [:]
  return registry.findAll { String dni, String id -> id == coordinatorId }.keySet().toList()
}

// =============================================================================
// Calculated group volume and mute
// =============================================================================
// Group volume is the average of the selected players' own volume, matching the Sonos group
// volume definition. Players send their latest volume and mute to the app; the app combines
// them with ZGT topology and each group device's cached settings, so a volume event never
// reads a child device or its settings.

/** Map each live coordinator RINCON to its member RINCONs from ZGT group events. */
Map<String, List<String>> buildLiveGroupRosters(Map<String, List<Map>> topology) {
  Map<String, List<String>> rosters = [:]
  (topology ?: [:]).each { String groupId, List<Map> events ->
    String coordinatorId = events.find { Map e -> e?.name?.toString() == 'groupCoordinatorId' }?.value?.toString()
    if(!coordinatorId) { return }
    List<String> members = normalizeGroupPlayerIds(
        events.find { Map e -> e?.name?.toString() == 'groupPlayerIds' }?.value?.toString())
    if(!members.contains(coordinatorId)) { members.add(0, coordinatorId) }
    rosters[coordinatorId] = members.unique()
  }
  return rosters
}

/** Live rosters as coordinator -> member set, so a change of member order alone is not a membership change. */
Map<String, Set<String>> rosterMembershipByCoordinator(Map<String, List<Map>> topology) {
  Map<String, Set<String>> membership = [:]
  buildLiveGroupRosters(topology).each { String coordinatorId, List<String> members ->
    membership[coordinatorId] = new LinkedHashSet<String>(members)
  }
  return membership
}

/** Only the attributes whose value differs from the device's current value, so unchanged values cost no sendEvent. */
Map<String, Object> changedChildAttributes(ChildDeviceWrapper child, Map<String, Object> attributes) {
  Map<String, Object> changed = [:]
  attributes.each { String name, Object value ->
    if(child.currentValue(name)?.toString() != value?.toString()) { changed[name] = value }
  }
  return changed
}

/** The player's live Sonos group members; an unknown or ungrouped player is its own group. */
List<String> liveGroupMembers(String playerId, Map<String, String> coordinators, Map<String, List<String>> rosters) {
  String coordinatorId = coordinators[playerId]
  List<String> members = coordinatorId ? rosters[coordinatorId] : null
  return members ? new ArrayList<String>(members) : [playerId]
}

Map<String, Map> getGroupPreferencesMap() {
  return atomicState[GROUP_PREFERENCES_BY_DNI_STATE_KEY] instanceof Map
      ? new LinkedHashMap<String, Map>((Map<String, Map>)atomicState[GROUP_PREFERENCES_BY_DNI_STATE_KEY]) : [:]
}

/** Keep the volume settings in a refresh request cached for devices that have not published them yet. */
Boolean mergeGroupVolumePreferences(String groupDni, Map raw) {
  if(!groupDni || !(raw instanceof Map) ||
      (raw.useProportionalVolume == null && raw.controlUngroupedIndividually == null)) { return false }
  Boolean changed = false
  mutateAppData(GROUP_PREFERENCES_BY_DNI_STATE_KEY) { Object current ->
    Map<String, Map> all = current instanceof Map ? new LinkedHashMap<String, Map>((Map<String, Map>)current) : [:]
    Map<String, Object> merged = new LinkedHashMap<String, Object>(all[groupDni] instanceof Map ? (Map<String, Object>)all[groupDni] : [:])
    Map<String, Object> normalized = normalizeGroupPreferenceSnapshot(merged + raw.subMap(['useProportionalVolume', 'controlUngroupedIndividually']))
    if(all[groupDni] == normalized) { return current }
    all[groupDni] = normalized
    changed = true
    return all
  }
  return changed
}

Map<String, Map> getPlayerReadings() {
  return memoryMapCopy(PLAYER_READINGS_STATE_KEY)
}

@CompileStatic
Integer parseReadingVolume(Object raw) {
  if(raw == null) { return null }
  try {
    Integer volume = new BigDecimal(raw.toString()).setScale(0, RoundingMode.HALF_UP).intValue()
    return volume >= 0 && volume <= 100 ? volume : null
  } catch(Exception ignored) { return null }
}

@CompileStatic
String parseReadingMute(Object raw) {
  String mute = raw?.toString()
  return mute in ['muted', 'unmuted'] ? mute : null
}

/** Store the player's latest volume/mute and schedule recalculation when either changed. */
void recordPlayerReading(String playerId, Map args) {
  Integer volume = parseReadingVolume(args?.volume)
  String mute = parseReadingMute(args?.mute)
  if(!playerId || (volume == null && mute == null)) { return }
  Boolean changed = (Boolean)withMemoryMap(PLAYER_READINGS_STATE_KEY) { Map<String, Map> readings ->
    Map prior = readings[playerId] instanceof Map ? (Map)readings[playerId] : [:]
    Map next = new LinkedHashMap(prior)
    if(volume != null) { next.volume = volume }
    if(mute != null) { next.mute = mute }
    if(next == prior) { return false }
    readings[playerId] = next
    return true
  }
  if(changed) { queueVolumeRecalculation([playerId], [], false) }
}

/** Fill any volume or mute a player has not reported yet from its attributes; never overwrites a reported value. */
void seedPlayerReadings(List<ChildDeviceWrapper> players) {
  withMemoryMap(PLAYER_READINGS_STATE_KEY) { Map<String, Map> readings ->
    (players ?: []).each { ChildDeviceWrapper player ->
      String playerId = player?.getDataValue('id')?.toString()
      if(!playerId) { return }
      Map prior = readings[playerId] instanceof Map ? (Map)readings[playerId] : [:]
      if(prior.volume != null && prior.mute != null) { return }
      Map reading = new LinkedHashMap(prior)
      Integer volume = reading.volume == null ? parseReadingVolume(player.currentValue('volume', true)) : null
      String mute = reading.mute == null ? parseReadingMute(player.currentValue('mute', true)) : null
      if(volume != null) { reading.volume = volume }
      if(mute != null) { reading.mute = mute }
      if(reading != prior) { readings[playerId] = reading }
    }
  }
}

/** Calculate average volume and aggregate mute for the given players from their latest readings. */
@CompileStatic
Map<String, Object> calculateVolumeState(Collection<String> playerIds, Map<String, Map> readings) {
  Integer total = 0
  Integer volumeCount = 0
  Integer muteReports = 0
  Boolean allMuted = !playerIds.isEmpty()
  for(String playerId : playerIds) {
    Map reading = readings[playerId] instanceof Map ? (Map)readings[playerId] : [:]
    Integer volume = parseReadingVolume(reading.get('volume'))
    if(volume != null) { total += volume; volumeCount++ }
    String mute = parseReadingMute(reading.get('mute'))
    if(mute != null) { muteReports++ }
    if(mute != 'muted') { allMuted = false }
  }
  Map<String, Object> result = [:]
  if(volumeCount > 0) {
    result.put('volume', new BigDecimal(total).divide(new BigDecimal(volumeCount), 0, RoundingMode.HALF_UP).intValue())
  }
  if(muteReports > 0) { result.put('mute', allMuted ? 'muted' : 'unmuted') }
  return result
}

/** Calculate once per distinct player selection within a recalculation and reuse the result. */
Map<String, Object> cachedVolumeState(Collection<String> playerIds, Map context) {
  Map<String, Map<String, Object>> cache = (Map<String, Map<String, Object>>)context.cache
  String key = playerIds.join('|')
  Map<String, Object> hit = cache[key]
  if(hit == null) {
    hit = calculateVolumeState(playerIds, (Map<String, Map>)context.readings)
    cache[key] = hit
  }
  return hit
}

/**
 * Choose the players a group device reports on from its live Sonos state and cached settings:
 * grouped + proportional follows the live group, grouped + not proportional uses the configured
 * players, ungrouped uses the configured players only when controlled individually, otherwise the
 * coordinator alone.
 */
List<String> selectGroupDevicePlayerIds(List<String> configuredPlayerIds, Map preferences,
    Map<String, String> coordinators, Map<String, List<String>> rosters) {
  Map<String, Object> settings = normalizeGroupPreferenceSnapshot(preferences)
  String coordinatorId = configuredPlayerIds.find { String id -> coordinators[id] == id } ?: configuredPlayerIds[0]
  List<String> liveMembers = rosters[coordinatorId] ?: [coordinatorId]
  if(liveMembers.size() > 1) {
    return settings.useProportionalVolume ? new ArrayList<String>(liveMembers) : configuredPlayerIds
  }
  return settings.controlUngroupedIndividually ? configuredPlayerIds : [coordinatorId]
}

Map buildVolumeCalculationContext() {
  Map<String, List<Map>> topology = getStoredZgtEventsMap()
  return [coordinators: buildPlayerCoordinatorMap(topology), rosters: buildLiveGroupRosters(topology),
    readings: getPlayerReadings(), preferences: getGroupPreferencesMap(), cache: [:],
    groupRendering: getGroupRenderingMap()]
}

/** Volume, groupVolume, mute and groupMute attributes for one group device, omitting unknown values. */
Map<String, Object> calculateGroupDeviceVolumeState(ChildDeviceWrapper groupDevice, Map context) {
  List<String> configured = getAllPlayersForGroupDevice(groupDevice).unique()
  if(configured.isEmpty()) { return [:] }
  Map preferences = ((Map)context.preferences)[groupDevice.getDeviceNetworkId()] as Map
  Map<String, String> coordinators = (Map<String, String>)context.coordinators
  Map<String, List<String>> rosters = (Map<String, List<String>>)context.rosters
  List<String> selected = selectGroupDevicePlayerIds(configured, preferences, coordinators, rosters)
  Map<String, Object> calculated
  String coordinatorId = configured.find { String id -> coordinators[id] == id } ?: configured[0]
  List<String> liveMembers = rosters[coordinatorId] ?: [coordinatorId]
  if(liveMembers.size() > 1 && selected as Set == liveMembers as Set) {
    // The device follows the live Sonos group, so the coordinator's GroupRenderingControl is authoritative
    // even when the group has speakers without a Hubitat device.
    Map cached = ((Map)context.groupRendering)[coordinatorId] instanceof Map ? (Map)((Map)context.groupRendering)[coordinatorId] : [:]
    calculated = [:]
    if(cached.groupVolume != null) { calculated.volume = cached.groupVolume }
    if(cached.groupMute != null) { calculated.mute = cached.groupMute }
  } else {
    calculated = cachedVolumeState(selected, context)
  }
  Map<String, Object> attributes = [:]
  if(calculated.volume != null) { attributes.volume = calculated.volume; attributes.groupVolume = calculated.volume }
  if(calculated.mute != null) { attributes.mute = calculated.mute; attributes.groupMute = calculated.mute }
  return attributes
}

/**
 * Recalculate derived volume state from a new execution. Requests merge into one pending request (players, groups
 * and the all flag are unioned in app memory) and one job runs it, so a burst of reports costs one recalculation. The
 * callback carries no data and delivers whatever memory holds, which is why a replaceable job is valid here.
 */
void queueVolumeRecalculation(Collection<String> playerIds, Collection<String> groupDnis, Boolean all) {
  Boolean startupMode = isPlayerStartupMode()
  Boolean schedule = (Boolean)withMemoryMap(PENDING_VOLUME_RECALC_MEMORY_KEY) { Map<String, Map> pending ->
    Long nowMs = now()
    Map existing = pending['request']
    // A pending request whose job should have run long ago lost its job; schedule again instead of waiting for it.
    Boolean wasPending = existing != null && nowMs - ((existing.queuedAt ?: 0L) as Long) < VOLUME_RECALC_JOB_STALE_MS
    Map request = existing ?: [players: new LinkedHashSet<String>(), groups: new LinkedHashSet<String>(), all: false]
    if(!wasPending) { request.queuedAt = nowMs }
    ((Set<String>)request.players).addAll((playerIds ?: []) as Collection<String>)
    ((Set<String>)request.groups).addAll((groupDnis ?: []) as Collection<String>)
    if(all == true) { request.all = true }
    pending['request'] = request
    return !wasPending
  }
  if(schedule && !startupMode) {
    runInMillis(VOLUME_RECALC_COALESCE_MS, 'recalculateVolumeStateCallback', [overwrite: true])
  }
}

void recalculateVolumeStateCallback(Map data = null) {
  if(isPlayerStartupMode()) { return }
  Map claimed = (Map)withMemoryMap(PENDING_VOLUME_RECALC_MEMORY_KEY) { Map<String, Map> pending -> pending.remove('request') }
  if(claimed == null) { return }
  recalculateVolumeState(new ArrayList<String>((Set<String>)claimed.players), new ArrayList<String>((Set<String>)claimed.groups), claimed.all == true)
}

/**
 * Republish player-level group state from each coordinator's cached GroupRenderingControl, and
 * recalculate group-device state. Only players and group devices touched by the change are published.
 */
void recalculateVolumeState(Collection<String> changedPlayerIds, Collection<String> changedGroupDnis, Boolean all) {
  recordStartupRecalculation()
  timedExecution('recalculateVolumeState') {
    applyPendingGroupRendering()
    Map context = buildVolumeCalculationContext()
    Map<String, String> coordinators = (Map<String, String>)context.coordinators
    Map<String, List<String>> rosters = (Map<String, List<String>>)context.rosters
    Map<String, Map> groupRendering = (Map<String, Map>)context.groupRendering
    Set<String> affected = new LinkedHashSet<String>()
    (changedPlayerIds ?: []).each { String id -> affected.addAll(liveGroupMembers(id, coordinators, rosters)) }
    if(all) {
      // Membership changed: every member, including a new follower, receives its coordinator's latest group state.
      // One pass over the children builds the lookup; resolving each member by scanning every child is quadratic.
      Map<String, ChildDeviceWrapper> playersByRincon = buildPlayersByRincon()
      rosters.each { String coordinatorId, List<String> members ->
        Map cached = groupRendering[coordinatorId] instanceof Map ? (Map)groupRendering[coordinatorId] : [:]
        members.each { String id ->
          ChildDeviceWrapper member = playersByRincon[id]
          if(cached.groupVolume != null) { sendChildEventIfChanged(member, 'groupVolume', cached.groupVolume) }
          if(cached.groupMute != null) { sendChildEventIfChanged(member, 'groupMute', cached.groupMute) }
        }
      }
    }
    queueCalculatedGroupStates { ChildDeviceWrapper groupDevice ->
      String groupDni = groupDevice.getDeviceNetworkId()
      List<String> configured = getAllPlayersForGroupDevice(groupDevice).unique()
      Map preferences = ((Map)context.preferences)[groupDni] as Map
      List<String> selected = configured.isEmpty() ? [] : selectGroupDevicePlayerIds(configured, preferences, coordinators, rosters)
      Boolean touched = all || (changedGroupDnis ?: []).contains(groupDni) || configured.any { String id -> affected.contains(id) } ||
          selected.any { String id -> affected.contains(id) }
      return touched ? calculateGroupDeviceVolumeState(groupDevice, context) : null
    }
  }
}

/**
 * Apply held GRC reports now that topology places their source. A source that leads its group applies. A source
 * held while unknown that topology now shows as a follower is dropped. A source held as a follower stays held
 * until GRC_FOLLOWER_HOLD_MS passes, because the regroup that makes it a coordinator may not have arrived yet.
 * A follower-held report older than that is dropped even if the source now leads a group.
 */
void applyPendingGroupRendering() {
  Map<String, Map> pending = memoryMapCopy(PENDING_GROUP_RENDERING_STATE_KEY)
  if(pending.isEmpty()) { return }
  Map<String, String> coordinators = buildPlayerCoordinatorMap(getStoredZgtEventsMap())
  Long currentTime = now()
  Closure<Boolean> expired = { Map report ->
    return report.heldAsFollowerAt != null && currentTime - (report.heldAsFollowerAt as Long) >= GRC_FOLLOWER_HOLD_MS
  }
  Map<String, Map> resolved = pending.findAll { String id, Map report ->
    if(coordinators[id] == id) { return true }
    if(coordinators[id] == null) { return false }
    return report.heldAsFollowerAt == null || expired(report)
  }
  if(resolved.isEmpty()) { return }
  withMemoryMap(PENDING_GROUP_RENDERING_STATE_KEY) { Map<String, Map> live ->
    resolved.keySet().each { String id -> live.remove(id) }
  }
  resolved.each { String id, Map report ->
    // A report held as a follower past the hold window is stale; its volume may predate the regroup.
    if(coordinators[id] == id && !expired(report)) { applyDirectGroupRendering(id, report) }
  }
}

Map<String, Map> getGroupRenderingMap() {
  return memoryMapCopy(GROUP_RENDERING_STATE_KEY)
}

/**
 * Apply a coordinator's GroupRenderingControl report to every player in its live group and to the group
 * devices that follow that live group. A report from a player topology does not show leading a group is held
 * (see applyPendingGroupRendering) so the coordinator's report stays authoritative. Reports are cached for replay
 * to later followers.
 */
void applyDirectGroupRendering(String sourceId, Map args) {
  Map<String, Object> attributes = [:]
  Integer volume = parseReadingVolume(args?.groupVolume)
  String mute = parseReadingMute(args?.groupMute)
  if(volume != null) { attributes.volume = volume; attributes.groupVolume = volume }
  if(mute != null) { attributes.mute = mute; attributes.groupMute = mute }
  if(!sourceId || attributes.isEmpty()) { return }
  Map context = buildVolumeCalculationContext()
  Map<String, String> coordinators = (Map<String, String>)context.coordinators
  Map<String, List<String>> rosters = (Map<String, List<String>>)context.rosters
  if(coordinators[sourceId] == null) {
    // The initial GRC snapshot can beat topology; keep the latest report per source until ZGT identifies its role.
    withMemoryMap(PENDING_GROUP_RENDERING_STATE_KEY) { Map<String, Map> pending ->
      Map held = new LinkedHashMap(pending[sourceId] instanceof Map ? (Map)pending[sourceId] : [:])
      if(volume != null) { held.groupVolume = volume }
      if(mute != null) { held.groupMute = mute }
      pending[sourceId] = held
    }
    logDebug("Holding GroupRenderingControl from ${sourceId} until topology identifies its coordinator")
    return
  }
  if(coordinators[sourceId] != sourceId) {
    // A player that just left a group reports its new group's volume before the regrouping topology arrives.
    // Hold the latest report briefly so the topology change can apply it; one that stays a follower expires.
    withMemoryMap(PENDING_GROUP_RENDERING_STATE_KEY) { Map<String, Map> pending ->
      Map held = new LinkedHashMap(pending[sourceId] instanceof Map ? (Map)pending[sourceId] : [:])
      if(volume != null) { held.groupVolume = volume }
      if(mute != null) { held.groupMute = mute }
      held.heldAsFollowerAt = now()
      pending[sourceId] = held
    }
    logDebug("Holding GroupRenderingControl from ${sourceId}; topology reports coordinator=${coordinators[sourceId]}")
    return
  }
  withMemoryMap(GROUP_RENDERING_STATE_KEY) { Map<String, Map> cache ->
    Map merged = new LinkedHashMap(cache[sourceId] instanceof Map ? (Map)cache[sourceId] : [:])
    if(volume != null) { merged.groupVolume = volume }
    if(mute != null) { merged.groupMute = mute }
    cache[sourceId] = merged
    cache.keySet().retainAll(rosters.keySet())
  }
  List<String> members = liveGroupMembers(sourceId, coordinators, rosters)
  Map<String, ChildDeviceWrapper> playersByRincon = buildPlayersByRincon()
  members.each { String id ->
    ChildDeviceWrapper member = playersByRincon[id]
    if(volume != null) { sendChildEventIfChanged(member, 'groupVolume', volume) }
    if(mute != null) { sendChildEventIfChanged(member, 'groupMute', mute) }
  }
  queueCalculatedGroupStates { ChildDeviceWrapper groupDevice ->
    if(groupDevice.getDataValue('groupCoordinatorId')?.toString() != sourceId) { return null }
    List<String> configured = getAllPlayersForGroupDevice(groupDevice).unique()
    Map preferences = ((Map)context.preferences)[groupDevice.getDeviceNetworkId()] as Map
    List<String> selected = configured.isEmpty() ? [] : selectGroupDevicePlayerIds(configured, preferences, coordinators, rosters)
    if(!configured.isEmpty() && selected as Set == members as Set) {
      return attributes
    }
    logDebug("GroupRenderingControl from ${sourceId} not applied to ${groupDevice.getDeviceNetworkId()}: selected=${selected}, live=${members}")
    return null
  }
}

Boolean isPlayerAttributeDisabled(ChildDeviceWrapper player, String attributeName) {
  return isPlayerAttributeDisabledByDni(player?.getDeviceNetworkId()?.toString(), attributeName)
}

/** trackData JSON in 0.11.7 field order; the raw metaData and trackMetaData DIDL only when included. */
@CompileStatic
String formatTrackDataJson(Object fields, Boolean includeMetaData) {
  if(!(fields instanceof Map) || ((Map)fields).isEmpty()) { return '{}' }
  Map<String, Object> json = new LinkedHashMap<String, Object>((Map<String, Object>)fields)
  if(!includeMetaData) {
    json.remove('metaData')
    json.remove('trackMetaData')
  }
  return JsonOutput.toJson(json)
}

Boolean isTrackDataMetaDataIncludedByDni(String dni) {
  if(!dni) { return false }
  Map<String, Object> snapshot = getPreferenceSnapshotByDni(PLAYER_PREFERENCES_BY_DNI_STATE_KEY, dni)
  return toBooleanPreference(snapshot.includeTrackDataMetaData, false)
}

Boolean isPlayerAttributeDisabledByDni(String dni, String attributeName) {
  if(!dni || !attributeName) { return false }
  Map<String, Object> snapshot = getPreferenceSnapshotByDni(PLAYER_PREFERENCES_BY_DNI_STATE_KEY, dni)
  if(attributeName == 'trackData') {
    return toBooleanPreference(snapshot.containsKey('disableTrackDataEvents') ? snapshot.disableTrackDataEvents : true, true)
  }
  if(attributeName in ['currentArtistName', 'currentAlbumName', 'currentTrackName', 'currentTrackNumber',
      'nextArtistName', 'nextAlbumName', 'nextTrackName']) {
    return toBooleanPreference(snapshot.disableArtistAlbumTrackEvents, false)
  }
  return false
}

Map<String, Object> getPreferenceSnapshotByDni(String stateKey, String dni) {
  Map snapshots = atomicState[stateKey] instanceof Map ? (Map)atomicState[stateKey] : [:]
  return snapshots[dni] instanceof Map ? (Map<String, Object>)snapshots[dni] : [:]
}

/**
 * Turn stored AVT events into the attribute events one destination receives. trackDataFields becomes trackData JSON
 * built with the trackData preferences of preferenceDni (the destination player, or a group device's coordinator), and
 * is dropped without building JSON when that player disables trackData. Preferences come from the app-held DNI
 * snapshots, so this never needs a child device handle.
 */
List<Map> formatUpnpEventsForDni(List<Map> events, String artworkSourceId, String targetDni, Boolean groupDevice,
    String preferenceDni = null) {
  List<Map> formatted = []
  Boolean disableArtEvents = isAlbumArtEventsDisabledByDni(targetDni, groupDevice)
  String trackDataPreferenceDni = preferenceDni ?: targetDni
  (events ?: []).each { Map event ->
    String name = event?.name?.toString()
    if(!name || !event.containsKey('value')) { return }
    if(name == 'albumArtURI') {
      Map<String, Object> art = albumArtAttributesForFanout(event.value?.toString(), artworkSourceId, disableArtEvents)
      art.each { String attributeName, Object value ->
        formatted << [name: attributeName, value: value, sourceName: name]
      }
    } else if(name == TRACK_DATA_FIELDS_AVT_EVENT) {
      if(isPlayerAttributeDisabledByDni(trackDataPreferenceDni, 'trackData')) { return }
      formatted << [name: 'trackData', sourceName: name,
        value: formatTrackDataJson(event.value, isTrackDataMetaDataIncludedByDni(trackDataPreferenceDni))]
    } else if(name == 'nextTrackAlbumArtURI') {
      String uri = event.value?.toString()
      String resolved = resolveAlbumArtUrl(uri, artworkSourceId)
      formatted << [name: name, value: formatAlbumArtForFanout(resolved)]
    } else {
      formatted << [name: name, value: event.value]
    }
  }
  return formatted
}

Boolean isAlbumArtEventsDisabled(ChildDeviceWrapper target) {
  if(target == null) { return true }
  return isAlbumArtEventsDisabledByDni(target.getDeviceNetworkId()?.toString(), target.getDataValue('id') == null)
}

Boolean isAlbumArtEventsDisabledByDni(String dni, Boolean groupDevice) {
  if(!dni) { return true }
  Map<String, Object> snapshot = getPreferenceSnapshotByDni(
      groupDevice ? GROUP_PREFERENCES_BY_DNI_STATE_KEY : PLAYER_PREFERENCES_BY_DNI_STATE_KEY, dni)
  return toBooleanPreference(snapshot.disableAlbumArtEvents, true)
}

Map<String, Object> albumArtAttributesForFanout(String rawAlbumArtURI, String artworkSourceId,
    Boolean disableArtEvents) {
  String resolvedUri = resolveAlbumArtUrl(rawAlbumArtURI, artworkSourceId)
  Map<String, Object> attributes = [albumArtURI: formatAlbumArtForFanout(resolvedUri)]
  if(disableArtEvents == true) {
    attributes.albumArtSmall = 'Disabled in Preferences'
    attributes.albumArtMedium = 'Disabled in Preferences'
    attributes.albumArtLarge = 'Disabled in Preferences'
    return attributes
  }
  if(!resolvedUri || resolvedUri == 'Not Available') {
    attributes.albumArtSmall = 'Not Available'
    attributes.albumArtMedium = 'Not Available'
    attributes.albumArtLarge = 'Not Available'
    return attributes
  }
  List<String> urls = parseConcatenatedAlbumArtUrls(resolvedUri)
  if(urls.size() > 1) {
    List<String> filtered = urls.findAll { String url -> !url.contains('/AArt/') }
    if(filtered) { urls = filtered }
    String large = urls.find { String url -> url.contains('/AArl/') } ?: urls[0]
    String medium = urls.find { String url -> url.contains('/AArm/') } ?: large
    String small = urls.find { String url -> url.contains('/AArs/') } ?: medium
    attributes.albumArtSmall = small
    attributes.albumArtMedium = medium
    attributes.albumArtLarge = large
    attributes.albumArtURI = formatAlbumArtForFanout(medium)
    return attributes
  }
  if(resolvedUri.contains('/getaa?') || resolvedUri.contains('/getaa/')) {
    attributes.albumArtSmall = appendAlbumArtSize(resolvedUri, 60)
    attributes.albumArtMedium = appendAlbumArtSize(resolvedUri, 200)
    attributes.albumArtLarge = appendAlbumArtSize(resolvedUri, 600)
  } else {
    attributes.albumArtSmall = resolvedUri
    attributes.albumArtMedium = resolvedUri
    attributes.albumArtLarge = resolvedUri
  }
  return attributes
}

String resolveAlbumArtUrl(String rawAlbumArtURI, String artworkSourceId) {
  if(!rawAlbumArtURI || rawAlbumArtURI == 'Not Available') { return 'Not Available' }
  if(!rawAlbumArtURI.startsWith('/') || !artworkSourceId) { return rawAlbumArtURI }
  ChildDeviceWrapper source = findPlayerBySonosId(artworkSourceId)
  String baseUrl = getSonosLocalUpnpUrl(source)
  if(baseUrl?.endsWith('/')) { baseUrl = baseUrl[0..-2] }
  return baseUrl ? "${baseUrl}${rawAlbumArtURI}" : rawAlbumArtURI
}

String formatAlbumArtForFanout(String albumArtURI) {
  if(!albumArtURI || albumArtURI == 'Not Available') { return 'Not Available' }
  return "<br><img src=\"${escapeNewUiHtml(albumArtURI)}\" width=\"200\" height=\"200\" >"
}

String appendAlbumArtSize(String url, Integer size) {
  String separator = url.contains('?') ? '&' : '?'
  return "${url}${separator}x=${size}&y=${size}"
}

List<String> parseConcatenatedAlbumArtUrls(String value) {
  if(!value || !(value.contains('http://') || value.contains('https://'))) { return value ? [value] : [] }
  List<String> urls = []
  Integer start = 0
  while(start < value.length()) {
    Integer offset = value.substring(start).startsWith('https://') ? 8 : 7
    Integer nextHttp = value.indexOf('http://', start + offset)
    Integer nextHttps = value.indexOf('https://', start + offset)
    Integer next = nextHttp > 0 && nextHttps > 0 ? Math.min(nextHttp, nextHttps) :
        (nextHttp > 0 ? nextHttp : nextHttps)
    if(next > 0) {
      urls.add(value.substring(start, next))
      start = next
    } else {
      urls.add(value.substring(start))
      break
    }
  }
  return urls
}

Map<String, String> buildPlayerCoordinatorMap(Map<String, List<Map>> topology) {
  Map<String, String> coordinators = [:]
  (topology ?: [:]).each { String groupId, List<Map> events ->
    String coordinatorId = events.find { Map event -> event?.name?.toString() == 'groupCoordinatorId' }?.value?.toString()
    if(!coordinatorId) { return }
    List<String> members = normalizeGroupPlayerIds(
        events.find { Map event -> event?.name?.toString() == 'groupPlayerIds' }?.value?.toString())
    if(!members.contains(coordinatorId)) { members.add(0, coordinatorId) }
    members.unique().each { String memberId -> coordinators[memberId] = coordinatorId }
  }
  return coordinators
}

/**
 * Live group membership, derived from the latest accepted ZGT payload. That payload is the only topology store, so a
 * reader can never see membership older than what publishZgtPlayerAttributes delivered. Names are left out; readers
 * that need them call buildZgtEventProjection with names.
 */
Map<String, List<Map>> getStoredZgtEventsMap() {
  Object payload = atomicState[ZGT_PAYLOAD_STATE_KEY]
  return payload instanceof Map ? buildZgtEventProjection((Map<String, Object>)payload, false) : [:]
}

/** A solo or unrelated coordinator is never a playback stop target for a split preset. */
Boolean presetHasLiveCoordinator(String groupDni, String coordinatorId, List<String> playerIds) {
  Map snapshot = (Map)atomicState[ZGT_PAYLOAD_STATE_KEY]
  Map followersByCoordinator = snapshot?.followersByCoordinator as Map
  if(!followersByCoordinator?.containsKey(coordinatorId)) { return false }
  Set<String> liveMembers = ([coordinatorId] + (followersByCoordinator[coordinatorId] ?: [])) as Set<String>
  Set<String> presetMembers = playerIds as Set<String>
  String mode = normalizeGroupOperationMode(
      getFreshGroupingContext(groupDni)?.mode, GROUPING_MODE_EXPLICIT)
  return rosterSatisfied(mode, liveMembers, presetMembers, absentGroupMembers(playerIds, coordinatorId, snapshot))
}

Map getCurrentReceivedZgtTopology() {
  // Reads the app's own ZGT events store (the driver keeps no topology copy).
  try {
    Object payload = atomicState[ZGT_PAYLOAD_STATE_KEY]
    Map<String, List<Map>> stored = payload instanceof Map ? buildZgtEventProjection((Map<String, Object>)payload) : [:]
    if(stored.isEmpty()) { return [:] }
    Map report = state[ZGT_LAST_REPORT_STATE_KEY] instanceof Map
        ? (Map)state[ZGT_LAST_REPORT_STATE_KEY] : [:]
    List<Map> converted = stored.collect { String groupId, List<Map> events ->
      String coordinatorId = events.find { Map e -> e?.name?.toString() == 'groupCoordinatorId' }?.value?.toString()
      List<String> memberIds = normalizeGroupPlayerIds(
          events.find { Map e -> e?.name?.toString() == 'groupPlayerIds' }?.value?.toString())
      [ groupId: groupId, coordinatorId: coordinatorId,
        playerIds: memberIds,
        memberIds: memberIds,
        coordinatorName: events.find { Map e -> e?.name?.toString() == 'groupCoordinatorName' }?.value?.toString(),
        groupName: events.find { Map e -> e?.name?.toString() == 'groupName' }?.value?.toString(),
        satellites: [], channelMap: [:] ]
    }
    return [groups: converted, sourcePlayerDni: report.sourcePlayerDni?.toString(),
      observedAt: (report.observedAt ?: now()) as Long]
  } catch(Exception e) {
    logDebug("getCurrentReceivedZgtTopology failed: ${e.message}")
    return [:]
  }
}

void playerGroupTopologyOperationUpdate(Map payload) {
  if(!(payload instanceof Map) || payload.isEmpty()) { return }
  if(!acceptSequence("${payload.playerId}:topologyOperation".toString(), payload.epoch, payload.sequence)) { return }
  runInMillis(1, 'groupTopologyOperationEventHandler', [overwrite: false, data: new LinkedHashMap(payload)])
}

void groupTopologyOperationEventHandler(Map payload) {
  synchronized(appLock('work')) {
    if(payload == null) { return }
    // Apply-time gate inside the work lock: a callback holding an older observation must not overwrite a newer one.
    if(!applySequence("${payload.playerId}:topologyOperation".toString(), payload.epoch, payload.sequence)) {
      logDebug("Skipping superseded topology report from ${payload.playerId}")
      return
    }
    Map operation = getActiveGroupOperation()
    if(operation == null || payload.operationId?.toString() != operation.operationId?.toString() ||
        payload.event != 'groups') { return }
    String eventPlayerId = payload.playerId as String
    if(!eventPlayerId || !normalizeGroupPlayerIds(operation.requiredPlayerIds).contains(eventPlayerId)) { return }
    Map eventData = payload.data instanceof Map ? (Map)payload.data : [:]
    Long observedAt = (payload.observedAt ?: now()) as Long
    Map<String, Map> observations = operation.topologyObservations instanceof Map
        ? (Map<String, Map>)operation.topologyObservations
        : [:]
    observations[eventPlayerId] = [
      groupId: eventData.groupId?.toString(),
      coordinatorId: eventData.coordinatorId?.toString(),
      playerIds: normalizeGroupPlayerIds(eventData.playerIds),
      observedAt: observedAt
    ]
    operation.topologyObservations = observations
    if(eventData.containsKey('groupId') && eventData.containsKey('coordinatorId')) {
      operation.observedGroupId = eventData.groupId as String
      operation.observedCoordinatorId = eventData.coordinatorId as String
      operation.observedPlayerIds = normalizeGroupPlayerIds(eventData.playerIds)
    }
    saveActiveGroupOperation(operation)
    runIn(1, 'advanceGroupTopologyOperation', [overwrite: true, data: [operationId: operation.operationId]])
  }
}

void publishGroupOperationStatus(Map operation, String status, String errorCode = null, String detail = null) {
  synchronized(appLock('work')) {
    if(operation == null) { return }
    operation.status = status
    if(errorCode != null) { operation.errorCode = errorCode }
    if(detail != null) { operation.detail = detail }
    saveActiveGroupOperation(operation)
  }
}

void clearRegisteredGroupOperations(Map operation) {
  if(operation == null) { return }
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  normalizeGroupPlayerIds(operation.registeredPlayerIds).each { String playerId ->
    ChildDeviceWrapper player = rinconMap[playerId]
    if(player != null) {
      try { player.clearGroupTopologyOperation(operation.operationId as String) }
      catch(Exception e) { logWarn("Could not clear group operation on ${playerId}: ${e.message}") }
    }
  }
}

void finishGroupOperation(Map operation, String status, String errorCode = null, String detail = null) {
  synchronized(appLock('work')) {
    if(operation == null) { return }
    operation.phase = 'COMPLETE'
    operation.completedAt = now()
    publishGroupOperationStatus(operation, status, errorCode, detail)
    clearRegisteredGroupOperations(operation)
    if(status == 'SUCCEEDED') {
      storeGroupingContext(operation)
    }
    atomicState.remove(GROUP_OPERATION_STATE_KEY)
    scheduleDeferredGroupCommandDrains()
  }
}

void scheduleDeferredGroupCommandDrains() {
  if(atomicState[DEFERRED_GROUP_COMMANDS_STATE_KEY]) {
    runIn(1, 'drainDeferredGroupOperationCommands', [overwrite: true])
  }
  if(atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY]) {
    runIn(1, 'drainDeferredGroupPlayerCommands', [overwrite: true])
  }
}

void completeGroupOperation(Map operation) {
  logDebug("Group operation ${operation.operationId} completed successfully")
  finishGroupOperation(operation, 'SUCCEEDED')
}

void failGroupOperation(Map operation, String errorCode, String detail = null) {
  if(operation == null) { return }
  logWarn("Group operation ${operation.operationId} failed: ${errorCode}${detail ? " (${detail})" : ''}")
  finishGroupOperation(operation, 'FAILED', errorCode, detail)
}

void cancelActiveGroupOperation(String groupDni, String reason = 'CANCELLED') {
  Map operation = getActiveGroupOperation()
  if(operation != null && operation.groupDni as String == groupDni) {
    finishGroupOperation(operation, 'CANCELLED', reason, 'A newer user command superseded the operation.')
  }
}

void deferGroupPlayerCommand(Map request) {
  synchronized(appLock('work')) {
    if(!(request instanceof Map)) { return }
    List<Map> deferred = atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] instanceof List
        ? (List<Map>)atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY]
        : []
    String command = request.command as String
    String playerDni = request.playerDni as String
    if(isCoalescibleTransportStateCommand(command)) {
      Integer replaced = deferred.count { Map pending ->
        pending.playerDni?.toString() == playerDni && isCoalescibleTransportStateCommand(pending.command as String)
      }
      deferred = deferred.findAll { Map pending ->
        pending.playerDni?.toString() != playerDni || !isCoalescibleTransportStateCommand(pending.command as String)
      }
      if(replaced > 0) {
        logDebug("Deferred player transport command ${command} replaced ${replaced} queued state command(s) for ${playerDni}")
      }
    }
    deferred.add(request)
    atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] = deferred
    logDebug("Deferring player command ${request.command} from ${request.playerDni}; queueDepth=${deferred.size()}")
  }
}

Boolean isCoalescibleTransportStateCommand(String command) {
  return command in ['play', 'pause', 'stop']
}

void drainDeferredGroupPlayerCommands() {
  synchronized(appLock('work')) {
    if(getActiveGroupOperation() != null) { return }
    List<Map> deferred = atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] instanceof List
        ? (List<Map>)atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY]
        : []
    Integer ready = deferred.findIndexOf { Map request ->
      String playerId = getChildDevice(request.playerDni as String)?.getDataValue('id')
      pendingPlayerGroupAssembly(playerId) == null
    }
    if(ready < 0) { return }
    Map nextRequest = deferred.remove(ready.intValue())
    if(deferred.isEmpty()) { atomicState.remove(DEFERRED_PLAYER_COMMANDS_STATE_KEY) }
    else { atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] = deferred }
    if(nextRequest.assemblyToken == null) { processPlayerCommandRequest([request: nextRequest]) }
    if(atomicState[DEFERRED_PLAYER_COMMANDS_STATE_KEY] instanceof List && !getActiveGroupOperation()) {
      runIn(1, 'drainDeferredGroupPlayerCommands', [overwrite: true])
    }
  }
}

ChildDeviceWrapper resolveGroupCommandCoordinator(ChildDeviceWrapper configuredCoordinator,
    List<String> playerIds, Map<String, ChildDeviceWrapper> rinconMap) {
  ChildDeviceWrapper activeCoordinator = playerIds.collect { String id -> rinconMap[id] }
    .find { ChildDeviceWrapper player ->
      isSonosCoordinator(player)
    }
  return activeCoordinator ?: configuredCoordinator
}

ChildDeviceWrapper resolveCurrentGroupCommandCoordinator(Collection<String> playerIds,
    Map<String, ChildDeviceWrapper> rinconMap) {
  return playerIds.collect { String id -> rinconMap[id] }.find { ChildDeviceWrapper player ->
    String playerId = player?.getDataValue('id')?.toString()
    String reportedCoordinatorId = player?.currentValue('groupCoordinatorId', true)?.toString()
    playerId && playerId == reportedCoordinatorId
  }
}

ChildDeviceWrapper resolveLiveGroupCoordinator(ChildDeviceWrapper anchor,
    Map<String, ChildDeviceWrapper> rinconMap) {
  if(anchor == null) { return null }
  String liveCoordinatorId = getGroupOperationChildValue(anchor, 'groupCoordinatorId')?.toString()
  ChildDeviceWrapper liveCoordinator = liveCoordinatorId ? rinconMap[liveCoordinatorId] : null
  return liveCoordinator ?: anchor
}

/**
 * Accept a follower's coordinator-bound command. The boolean return is the acknowledgement; processing
 * runs in a new execution. Absolute commands are latest-wins per target; everything else keeps arrival order.
 */
Boolean playerCommandRequest(Map request) {
  String playerDni = request?.playerDni as String
  String command = request?.command as String
  ChildDeviceWrapper source = playerDni ? getChildDevice(playerDni) : null
  if(!playerDni || !command || source == null) {
    logWarn("Ignoring player command request with invalid target or command: ${JsonOutput.toJson(request)}")
    return false
  }
  if(isRequestOlderThanDeviceCommandClear(playerDni, request.createdAt)) {
    logDebug("Ignoring stale player command request ${request.requestId ?: 'unknown'} from before initialization for ${playerDni}")
    return false
  }
  String family = commandOrderFamily(command)
  if(family != null && !acceptSequence("cmd:${playerDni}:${family}".toString(), request.epoch, request.sequence)) {
    logDebug("Dropping superseded player command ${command} (${request.requestId ?: 'unknown'}) for ${playerDni}")
    return true
  }
  runInMillis(1, 'processPlayerCommandRequest', [overwrite: false, data: [request: new LinkedHashMap(request)]])
  return true
}

/** Commands that set an absolute value share an order family; a newer one supersedes an older one. */
String commandOrderFamily(String command) {
  return COMMAND_ORDER_FAMILIES[command]
}

void processPlayerCommandRequest(Map data) {
  synchronized(appLock('work')) {
    Map request = data?.request instanceof Map ? (Map)data.request : null
    String playerDni = request?.playerDni as String
    String command = request?.command as String
    if(!playerDni || !command) {
      return
    }
    if(isRequestOlderThanDeviceCommandClear(playerDni, request.createdAt)) { return }
    String family = commandOrderFamily(command)
    if(family != null && !applySequence("cmd:${playerDni}:${family}".toString(), request.epoch, request.sequence)) {
      logDebug("Skipping superseded player command ${command} for ${playerDni}")
      return
    }

    ChildDeviceWrapper source = getChildDevice(playerDni)
    if(source == null) {
      logWarn("Player command ${command} ignored because ${playerDni} no longer exists")
      return
    }
    List args = request.args instanceof List ? (List)request.args : []
    if(command == 'ungroupPlayer') {
      String playerId = source.getDataValue('id') as String
      List<String> oldMembers = normalizeGroupPlayerIds(getGroupOperationChildValue(source, 'groupPlayerIds'))
      Map<String, Map> expected = [:]
      oldMembers.each { String memberId -> expected[memberId] = [coordinatorId: memberId, memberIds: [memberId]] }
      if(playerId && !expected.containsKey(playerId)) { expected[playerId] = [coordinatorId: playerId, memberIds: [playerId]] }
      cancelPendingGroupAssemblies(null, [playerId])
      source.playerCreateNewGroup()
      return
    }
    Map activeOperation = getActiveGroupOperation()
    String sourcePlayerId = source.getDataValue('id') as String
    Map assembly = pendingPlayerGroupAssembly(sourcePlayerId)
    if(isPlayerPlaybackCommandThatWaitsForGroupOperation(command) && (assembly != null ||
        (activeOperation && activeOperation.phase != 'COMPLETE' &&
            normalizeGroupPlayerIds(activeOperation.requiredPlayerIds).contains(sourcePlayerId)))) {
      logDebug("Waiting for topology change to complete before processing player command ${command} from ${playerDni}")
      deferGroupPlayerCommand(assembly == null ? request : request + [assemblyToken: assembly.token])
      return
    }

    try {
      Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
      String configuredCoordinatorId = getGroupOperationChildValue(source, 'groupCoordinatorId')
      List<String> candidateIds = splitTokens(getGroupOperationChildValue(source, 'groupPlayerIds')?.toString(), ',')
      if(!candidateIds && source.getDataValue('id')) {
        candidateIds.add(source.getDataValue('id'))
      }
      ChildDeviceWrapper coordinator = candidateIds.collect { String id -> rinconMap[id] }
        .find { ChildDeviceWrapper player ->
          isSonosCoordinator(player)
        }
      if(coordinator == null && configuredCoordinatorId) {
        coordinator = rinconMap[configuredCoordinatorId]
      }
      if(coordinator == null) {
        logWarn("Player command ${command} could not resolve a coordinator for ${playerDni}")
        return
      }

      switch(command) {
        case 'play':
          coordinator.playerPlay()
          break
        case 'pause':
          coordinator.cancelPendingAmazonMusicAutoPlay()
          coordinator.playerPause()
          break
        case 'stop':
          coordinator.cancelPendingAmazonMusicAutoPlay()
          coordinator.playerStop()
          break
        case 'nextTrack':
          coordinator.playerSkipToNextTrack()
          break
        case 'previousTrack':
          coordinator.playerSkipToPreviousTrack()
          break
        case 'setTrack':
          coordinator.setTrack(args.size() > 0 ? args[0] as String : null)
          break
        case 'selectLineIn':
          String sourceRincon = resolveLineInSourceRincon(coordinator, args.size() > 0 ? args[0] as String : null)
          if(sourceRincon) { coordinator.selectLineInRincon(sourceRincon) }
          break
        case 'selectTV':
          coordinator.selectTV()
          break
        case 'muteGroup':
          coordinator.muteGroup()
          break
        case 'unmuteGroup':
          coordinator.unmuteGroup()
          break
        case 'setGroupVolume':
          coordinator.setGroupVolume(toBigDecimal(args.size() > 0 ? args[0] : null), toBigDecimal(args.size() > 1 ? args[1] : null))
          break
        case 'groupVolumeUp':
          coordinator.groupVolumeUp()
          break
        case 'groupVolumeDown':
          coordinator.groupVolumeDown()
          break
        case 'addPlayerToGroup':
          addPlayerToCoordinatorGroup(coordinator, args.size() > 0 ? args[0]?.toString() : null)
          break
        case 'loadFavoriteFull':
          coordinator.loadFavoriteFull(
            args.size() > 0 ? args[0] as String : null,
            args.size() > 1 ? args[1] as String : null,
            args.size() > 2 ? args[2] as String : null,
            args.size() > 3 ? args[3] as String : null,
            args.size() > 4 ? args[4] as String : null,
            args.size() > 5 ? args[5] as String : null
          )
          break
        case 'loadPlaylistFull':
          coordinator.loadPlaylistFull(
            args.size() > 0 ? args[0] as String : null,
            args.size() > 1 ? args[1] as String : null,
            args.size() > 2 ? args[2] as String : null,
            args.size() > 3 ? args[3] as String : null,
            args.size() > 4 ? args[4] as String : null,
            args.size() > 5 ? args[5] as String : null
          )
          break
        case 'setRepeatMode':
          coordinator.setRepeatMode(args.size() > 0 ? args[0] as String : null)
          break
        case 'repeatOne':
          coordinator.repeatOne()
          break
        case 'repeatAll':
          coordinator.repeatAll()
          break
        case 'repeatNone':
          coordinator.repeatNone()
          break
        case 'setShuffle':
          coordinator.setShuffle(args.size() > 0 ? args[0] as String : null)
          break
        case 'shuffleOn':
          coordinator.shuffleOn()
          break
        case 'shuffleOff':
          coordinator.shuffleOff()
          break
        case 'setCrossfade':
          coordinator.setCrossfade(args.size() > 0 ? args[0] as String : null)
          break
        case 'enableCrossfade':
          coordinator.enableCrossfade()
          break
        case 'disableCrossfade':
          coordinator.disableCrossfade()
          break
        case 'playTrackStream':
          String streamUri = args.size() > 0 ? args[0] as String : null
          if(streamUri) { coordinator.devicePlayTrack(streamUri, toBigDecimal(args.size() > 1 ? args[1] : null)) }
          break
        case 'playHighPriorityTrack':
          source.playHighPriorityTrack(
            args.size() > 0 ? args[0] as String : null,
            toBigDecimal(args.size() > 1 ? args[1] : null)
          )
          break
        case 'loadAudioClip':
          source.playerLoadAudioClip(
            args.size() > 0 ? args[0] as String : null,
            toBigDecimal(args.size() > 1 ? args[1] : null),
            args.size() > 2 ? (args[2] as Integer) : 0,
            args.size() > 3 ? args[3] as String : null,
            args.size() > 4 && (args[4] == true || args[4]?.toString() == 'true'),
            args.size() > 5 && (args[5] == true || args[5]?.toString() == 'true')
          )
          break
        case 'loadHighPriorityAudioClip':
          source.playerLoadAudioClipHighPriority(
            args.size() > 0 ? args[0] as String : null,
            toBigDecimal(args.size() > 1 ? args[1] : null),
            args.size() > 2 ? args[2] as String : null,
            args.size() > 3 ? (args[3] as Integer) : 0,
            args.size() > 4 && (args[4] == true || args[4]?.toString() == 'true'),
            args.size() > 5 && (args[5] == true || args[5]?.toString() == 'true')
          )
          break
        case 'playAnnouncementStream':
          String streamUri = args.size() > 0 ? args[0] as String : null
          if(!streamUri) { break }
          Integer duration = args.size() > 1 && args[1] != null ? args[1] as Integer : 30
          BigDecimal requestedStreamVolume = toBigDecimal(args.size() > 2 ? args[2] : null)
          Boolean applyTtsBoost = args.size() > 3 && args[3] != null
              ? (args[3] == true || args[3].toString() == 'true')
              : true
          BigDecimal resolvedStreamVolume = applyTtsBoost
              ? (coordinator.getAnnouncementVolume(requestedStreamVolume, true) as BigDecimal)
              : requestedStreamVolume
          coordinator.componentPlayStreamWithRestoreLocal(streamUri, duration, resolvedStreamVolume)
          break
        case 'playAnnouncementTextNoRestore':
          String announcementText = args.size() > 0 ? args[0] as String : null
          if(!announcementText) { break }
          BigDecimal requestedTextVolume = toBigDecimal(args.size() > 1 ? args[1] : null)
          coordinator.componentPlayTextNoRestoreLocal(announcementText,
              coordinator.getAnnouncementVolume(requestedTextVolume, true) as BigDecimal,
              args.size() > 2 ? args[2] as String : null)
          break
        case 'playHighPriorityTrackStream':
          String trackUri = args.size() > 0 ? args[0] as String : null
          if(trackUri) {
            coordinator.componentPlayHighPriorityTrackLocal(trackUri, toBigDecimal(args.size() > 1 ? args[1] : null))
          }
          break
        case 'speak':
          source.devicePlayText(
            args.size() > 0 ? args[0] as String : null,
            toBigDecimal(args.size() > 1 ? args[1] : null),
            args.size() > 2 ? args[2] as String : null,
            'speak'
          )
          break
        case 'playText':
          source.devicePlayText(
            args.size() > 0 ? args[0] as String : null,
            toBigDecimal(args.size() > 1 ? args[1] : null),
            args.size() > 2 ? args[2] as String : null,
            'playText'
          )
          break
        case 'playTextAndRestore':
        case 'playTextAndResume':
          source.devicePlayText(
            args.size() > 0 ? args[0] as String : null,
            toBigDecimal(args.size() > 1 ? args[1] : null),
            args.size() > 2 ? args[2] as String : null,
            command
          )
          break
        case 'playTrackAndRestore':
        case 'playTrackAndResume':
          source.devicePlayTrackWithRestore(
            args.size() > 0 ? args[0] as String : null,
            toBigDecimal(args.size() > 1 ? args[1] : null),
            command
          )
          break
        case 'speakNoRestore':
          source.devicePlayTextNoRestore(
            args.size() > 0 ? args[0] as String : null,
            toBigDecimal(args.size() > 1 ? args[1] : null),
            args.size() > 2 ? args[2] as String : null
          )
          break
        case 'playHighPriorityTTS':
          source.playHighPriorityTTS(
            args.size() > 0 ? args[0] as String : null,
            toBigDecimal(args.size() > 1 ? args[1] : null),
            args.size() > 2 ? args[2] as String : null
          )
          break
        default:
          logWarn("Unsupported deferred player command '${command}'")
      }
    } catch(Exception e) {
      logWarn("Deferred player command ${command} failed for ${playerDni}: ${e.message}")
    }
  }
}

BigDecimal toBigDecimal(Object value) {
  if(value == null || StringUtils.isBlank(value.toString())) {
    return null
  }
  try {
    return value instanceof BigDecimal ? (BigDecimal)value : new BigDecimal(value.toString())
  } catch(Exception e) {
    logWarn("Ignoring invalid numeric group command value '${value}'")
    return null
  }
}

Boolean groupCommandBoolean(Object value, Boolean defaultValue) {
  if(value == null) { return defaultValue }
  if(value instanceof Boolean) { return (Boolean)value }
  return value.toString().toBoolean()
}

Boolean isSonosGrouped(ChildDeviceWrapper coordinator) {
  return coordinator?.currentValue('isGrouped', true) == 'on' &&
      isSonosCoordinator(coordinator)
}

/** True when every configured target is currently a member of the live group. */
Boolean isGroupDeviceRosterActivelyGrouped(ChildDeviceWrapper coordinator, List<String> playerIds) {
  if(!isSonosGrouped(coordinator) || !playerIds) { return false }
  String groupId = getGroupOperationChildValue(coordinator, 'groupId')?.toString()
  List<String> activePlayerIds = normalizeGroupPlayerIds(
      getGroupOperationChildValue(coordinator, 'groupPlayerIds'))
  return groupId != null && !StringUtils.isBlank(groupId) &&
      activePlayerIds.containsAll(normalizeGroupPlayerIds(playerIds))
}

void executeGroupVolumeCommand(ChildDeviceWrapper coordinator, List<ChildDeviceWrapper> players, Map args) {
  BigDecimal level = toBigDecimal(args.level)
  if(level == null) {
    logWarn('Ignoring group volume command without a valid level')
    return
  }
  BigDecimal duration = toBigDecimal(args.duration)
  Boolean grouped = isSonosGrouped(coordinator)
  Boolean useProportional = groupCommandBoolean(args.useProportionalVolume, true)
  Boolean controlIndividually = groupCommandBoolean(args.controlUngroupedIndividually, false)

  if(grouped && useProportional) {
    coordinator.setGroupVolume(level, duration)
  } else if((grouped && !useProportional) || (!grouped && controlIndividually)) {
    players.each { ChildDeviceWrapper player -> player.setLevel(level) }
  } else if(coordinator) {
    coordinator.setLevel(level)
  } else {
    logWarn('Cannot execute group volume command without a coordinator')
  }
}

void executeGroupRelativeVolumeCommand(ChildDeviceWrapper coordinator, List<ChildDeviceWrapper> players, Map args, Integer direction) {
  Boolean grouped = isSonosGrouped(coordinator)
  Boolean useProportional = groupCommandBoolean(args.useProportionalVolume, true)
  Boolean controlIndividually = groupCommandBoolean(args.controlUngroupedIndividually, false)
  if(grouped && useProportional) {
    if(direction > 0) { coordinator.groupVolumeUp() }
    else { coordinator.groupVolumeDown() }
  } else if((grouped && !useProportional) || (!grouped && controlIndividually)) {
    players.each { ChildDeviceWrapper player ->
      if(direction > 0) { player.volumeUp() }
      else { player.volumeDown() }
    }
  } else if(coordinator) {
    if(direction > 0) { coordinator.volumeUp() }
    else { coordinator.volumeDown() }
  }
}

void executeGroupMuteCommand(ChildDeviceWrapper coordinator, List<ChildDeviceWrapper> players, Map args, Boolean muted) {
  Boolean grouped = isSonosGrouped(coordinator)
  Boolean useProportional = groupCommandBoolean(args.useProportionalVolume, true)
  Boolean controlIndividually = groupCommandBoolean(args.controlUngroupedIndividually, false)
  if(grouped && useProportional) {
    if(muted) { coordinator.muteGroup() }
    else { coordinator.unmuteGroup() }
  } else if((grouped && !useProportional) || (!grouped && controlIndividually)) {
    players.each { ChildDeviceWrapper player ->
      if(muted) { player.mute() }
      else { player.unmute() }
    }
  } else if(coordinator) {
    if(muted) { coordinator.mute() }
    else { coordinator.unmute() }
  }
}

/** The coordinator's current playback attributes as a group device mirrors them. */
Map<String, Object> buildGroupPlaybackAttributes(ChildDeviceWrapper groupDevice, ChildDeviceWrapper coordinator) {
  Map<String, Object> attributes = [:]
  ['status', 'transportStatus', 'trackData', 'trackDescription', 'currentTrackDuration',
   'trackPosition', 'trackPositionUpdated',
   'currentArtistName', 'albumArtURI', 'albumArtSmall', 'albumArtMedium', 'albumArtLarge',
   'audioSource', 'transportURI', 'currentStationName', 'currentAlbumName', 'currentTrackName', 'currentFavorite',
   'currentPlaylist',
   'currentTrackNumber', 'nextArtistName', 'nextAlbumName', 'nextTrackName', 'nextTrackAlbumArtURI',
   'queueTrackTotal', 'queueTrackPosition', 'currentRepeatOneMode', 'currentRepeatAllMode',
   'currentCrossfadeMode', 'currentShuffleMode'].each { String name ->
    if(name in ['trackPosition', 'trackPositionUpdated'] &&
        (!isPlayerTrackPositionUpdatesEnabled(coordinator) || !isGroupTrackPositionUpdatesEnabled(groupDevice))) { return }
    if(isPlayerAttributeDisabled(coordinator, name)) { return }
    Object value = coordinator.currentValue(name, true)
    if(value != null) { attributes[name] = value }
  }

  String coordinatorId = coordinator.getDataValue('id')?.toString()
  List<Map> latestAvt = getStoredAvtEvents(coordinator.getDeviceNetworkId()?.toString())
  Map artEvent = latestAvt.find { Map event -> event?.name?.toString() == 'albumArtURI' && event.containsKey('value') }
  if(artEvent) {
    attributes.putAll(albumArtAttributesForFanout(artEvent.value?.toString(), coordinatorId,
        isAlbumArtEventsDisabled(groupDevice)))
  } else if(isAlbumArtEventsDisabled(groupDevice)) {
    attributes.albumArtSmall = 'Disabled in Preferences'
    attributes.albumArtMedium = 'Disabled in Preferences'
    attributes.albumArtLarge = 'Disabled in Preferences'
  }
  // Membership (switch, currentlyJoinedPlayers) is published only by publishZgtGroupAttributes and seedGroupDeviceMembership.
  return attributes
}

void refreshGroupDeviceState(ChildDeviceWrapper groupDevice, ChildDeviceWrapper coordinator, List<ChildDeviceWrapper> players, Map args) {
  if(!coordinator) {
    logWarn("Cannot refresh ${groupDevice.displayName}: coordinator not found")
    return
  }

  Map attributes = [:]
  // The refresh request carries the current settings; keep the cache correct for devices that
  // have not published a snapshot yet, and seed readings from players that have not reported.
  mergeGroupVolumePreferences(groupDevice.getDeviceNetworkId(), args)
  seedPlayerReadings(players)
  attributes.putAll(calculateGroupDeviceVolumeState(groupDevice, buildVolumeCalculationContext()))
  if(!attributes.isEmpty()) {
    queueGroupDeviceState(groupDevice.getDeviceNetworkId(), attributes)
  }
  // Playback is read and sent under the coordinator's AVT publish lock (republishGroupPlayback), never through the
  // one-second drain, where a copy taken before a trackData clear could land after it. This runs under
  // appLock('work'), so the publish lock is taken in its own execution.
  runInMillis(1, 'republishGroupPlaybackCallback', [overwrite: false, data: [dni: groupDevice.getDeviceNetworkId()?.toString()]])
  // A new or refreshed group device takes its membership from the stored topology instead of waiting for the next one.
  seedGroupDeviceMembership(groupDevice)
}

Boolean isPlayerTrackPositionUpdatesEnabled(ChildDeviceWrapper player) {
  return toBooleanPreference(getPlayerPreference(player, 'enableTrackPositionUpdates', false), false)
}

Boolean isGroupTrackPositionUpdatesEnabled(ChildDeviceWrapper groupDevice) {
  return toBooleanPreference(getGroupPreference(groupDevice, 'enableTrackPositionUpdates', false), false)
}

/**
 * Batch RINCON lookup — single pass over child devices, O(1) per rincon.
 */
List<ChildDeviceWrapper> getDevicesFromRincons(LinkedHashSet<String> rincons) {
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  List<ChildDeviceWrapper> children = []
  rincons.each { String player ->
    ChildDeviceWrapper dev = rinconMap[player]
    if(dev != null) { children.add(dev) }
  }
  return children
}

List<ChildDeviceWrapper> getDevicesFromRincons(List<String> rincons) {
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  List<ChildDeviceWrapper> children = []
  rincons.each { String player ->
    ChildDeviceWrapper dev = rinconMap[player]
    if(dev != null) { children.add(dev) }
  }
  return children
}

List<String> getCreatedPlayerDevices() {
  List<ChildDeviceWrapper> childDevices = getCurrentPlayerDevices()
  List<String> pds = []
  childDevices.each() {cd -> pds.add("${cd.getDeviceNetworkId()}")}
  return pds
}

List<String> getCreatedGroupDevices() {
  List<ChildDeviceWrapper> childDevices = getCurrentGroupDevices()
  List<String> pds = []
  childDevices.each() {cd -> pds.add("${cd.getDeviceNetworkId()}")}
  return pds
}

List<String> getUserGroupsDNIsFromUserGroups() {
  return getCurrentGroupDevices().collect { ChildDeviceWrapper group ->
    group.getDeviceNetworkId()?.toString()
  }.findAll { String dni -> dni }
}

List<ChildDeviceWrapper> getCurrentPlayerDevices() {
  List<ChildDeviceWrapper> currentPlayers = []
  app.getChildDevices().each{child ->
    String dni = child.getDeviceNetworkId()?.toString() ?: ''
    if(child.getDataValue('id') && !dni.contains(GROUP_DEVICE_DNI_MARKER) &&
        !dni.contains(ALARM_MANAGER_DNI_MARKER)) {
      currentPlayers.add(child)
    }
  }
  return currentPlayers
}

// @CompileStatic
// void registerAllPlayersInRinconMap(DeviceWrapper cd) {
//   cd.addAllPlayersToRinconMap(getCurrentPlayerDevices())
// }

List<ChildDeviceWrapper> getCurrentGroupDevices() {
  List<ChildDeviceWrapper> currentGroupDevs = []
  app.getChildDevices().each{child ->
    String dni = child.getDeviceNetworkId()?.toString() ?: ''
    if(child.getDataValue('id') == null && !dni.contains(ALARM_MANAGER_DNI_MARKER) &&
        !dni.contains(PRESET_DEVICE_DNI_MARKER)) {
      currentGroupDevs.add(child)
    }
  }
  return currentGroupDevs
}

/**
 * Get all group devices whose coordinator matches the given RINCON ID.
 * Shared helper used by all forwarding methods to avoid repeated traversals.
 * NOT @CompileStatic — requires dynamic access to app.getChildDevices().
 */
List<ChildDeviceWrapper> getGroupDevicesForCoordinator(String coordinatorId) {
  List<ChildDeviceWrapper> result = []
  app.getChildDevices().each { child ->
    if(child.getDataValue('id') == null && child.getDataValue('groupCoordinatorId') == coordinatorId) {
      result.add(child)
    }
  }
  return result
}

List<String> getAllPlayersForGroupDevice(DeviceWrapper device) {
  Map configuredGroup = getConfiguredGroupDefinition(device)
  String coordinatorId = device.getDataValue('groupCoordinatorId') as String ?: configuredGroup.groupCoordinatorId as String
  String playerIdsStr = device.getDataValue('playerIds') as String
  List<String> playerIds = []
  if(coordinatorId) {
    playerIds.add(coordinatorId)
  }
  if(playerIdsStr) {
    playerIds.addAll(splitTokens(playerIdsStr, ','))
  } else if(configuredGroup.playerIds != null) {
    playerIds.addAll(normalizeGroupPlayerIds(configuredGroup.playerIds))
  }
  return playerIds
}

/**
 * Recover the persisted definition for a group device when an older app or
 * device migration did not copy its coordinator/player data values. This is
 * intentionally limited to the exact child-device DNI; it never infers a
 * coordinator from live topology.
 */
Map getConfiguredGroupDefinition(DeviceWrapper groupDevice) {
  return getConfiguredGroupDefinitionByDni(groupDevice?.getDeviceNetworkId())
}

Map getConfiguredGroupDefinitionByDni(String groupDni) {
  if(!groupDni) { return [:] }
  ChildDeviceWrapper group = app.getChildDevice(groupDni)
  if(group == null) { return [:] }
  String coordinatorId = group.getDataValue('groupCoordinatorId')?.toString()
  List<String> playerIds = normalizeGroupPlayerIds(group.getDataValue('playerIds'))
  return coordinatorId && !playerIds.isEmpty()
      ? [groupCoordinatorId: coordinatorId, playerIds: playerIds] : [:]
}

String extractGroupNameFromDni(String groupDni) {
  Integer markerIndex = groupDni?.indexOf(GROUP_DEVICE_DNI_MARKER) ?: -1
  if(markerIndex < 0) {
    return null
  }
  String groupName = groupDni.substring(markerIndex + GROUP_DEVICE_DNI_MARKER.length())
  return groupName?.trim() ?: null
}

String unEscapeMetaData(String text) {
  return StringEscapeUtils.unescapeXml(text.replace('&amp;lt;', '&lt;').replace('&amp;gt;', '&gt;').replace('&amp;quot;', '&quot;'))
}
// =============================================================================
// Helper methods
// =============================================================================



// =============================================================================
// Component Methods for Child Event Processing
// =============================================================================
/** Merge each result promptly, but re-arm the shared drain only once per calculation pass. */
void queueCalculatedGroupStates(Closure<Map> calculate) {
  Boolean added = false
  try {
    for(ChildDeviceWrapper groupDevice in getCurrentGroupDevices()) {
      Map attributes = calculate.call(groupDevice)
      if(mergePendingGroupState(groupDevice.getDeviceNetworkId(), attributes)) { added = true }
    }
  } finally {
    if(added) { scheduleGroupStateDrain() }
  }
}

void queueGroupDeviceState(String groupDni, Map attributes) {
  if(mergePendingGroupState(groupDni, attributes)) { scheduleGroupStateDrain() }
}

Boolean mergePendingGroupState(String groupDni, Map attributes) {
  if(!groupDni || !attributes) { return false }
  return (Boolean)withMemoryMap(PENDING_GROUP_STATE_QUEUE_KEY) { Map<String, Map> pending ->
    Map<String, Object> groupState = pending[groupDni] instanceof Map ? (Map<String, Object>)pending[groupDni] : [:]
    attributes.each { String name, Object value ->
      if(value != null) { groupState[name] = value }
    }
    if(groupState.isEmpty()) { return false }
    pending[groupDni] = groupState
    return true
  }
}

void scheduleGroupStateDrain() {
  if(!isPlayerStartupMode()) { runInMillis(1000, 'drainGroupStateUpdates', [overwrite: true]) }
}

/**
 * Deliver coalesced group state after the originating player callback returns.
 * Each event is attempted once; event publication has no retry queue.
 */
void drainGroupStateUpdates() {
  if(isPlayerStartupMode()) {
    logDebug('Group state drain deferred: player startup is running')
    return
  }
  timedExecution('drainGroupStateUpdates') {
    // Leave overflow in place: re-enqueuing a stale copy could overwrite a newer report.
    Map<String, Map> claimed = [:]
    Boolean more = (Boolean)withMemoryMap(PENDING_GROUP_STATE_QUEUE_KEY) { Map<String, Map> live ->
      live.keySet().take(GROUP_STATE_DRAIN_MAX_ITEMS).each { String dni -> claimed[dni] = live.remove(dni) }
      return !live.isEmpty()
    }
    if(more) { scheduleGroupStateDrain() }
    claimed.each { String groupDni, Map attributes ->
      ChildDeviceWrapper groupDevice = getChildDevice(groupDni)
      if(groupDevice == null) {
        logDebug("drainGroupStateUpdates: no group device found for DNI ${groupDni}")
        return
      }
      // The queue holds the latest calculation; send a volume or mute value only when the device does not hold it already.
      Map<String, Object> changed = new LinkedHashMap<String, Object>(attributes)
      GROUP_VOLUME_ATTRIBUTES.each { String name ->
        if(changed.containsKey(name) && groupDevice.currentValue(name)?.toString() == changed[name]?.toString()) { changed.remove(name) }
      }
      if(changed.isEmpty()) {
        logTrace("Group state for ${groupDni} already current: attributes=${attributes.keySet()}")
        return
      }
      logTrace("Delivering group state to ${groupDni}: attributes=${changed.keySet()}")
      deliverGroupAttributes(groupDevice, changed)
      logDiagnostic("Attempted ${attributes.size()} group state event(s) for ${groupDni}")
    }
  }
}

/**
 * Emit group-device attributes through the group's preferences. With onlyUpdateWhenActive, playback attributes
 * are dropped while the group is inactive and republished from the coordinator when it becomes active; with
 * resetAttributesWhenInactive, playback attributes are cleared as the group goes inactive.
 */
void deliverGroupAttributes(ChildDeviceWrapper groupDevice, Map<String, Object> attributes) {
  if(groupDevice == null || attributes == null || attributes.isEmpty()) { return }
  // One lock per group orders the active check, playback writes, the switch change and the reset.
  synchronized(appLock("group:${groupDevice.getDeviceNetworkId()}".toString())) {
    if(!isGroupGuardEnabled(groupDevice)) {
      sendChildAttributeEvents(groupDevice, attributes)
      return
    }
    Boolean wasActive = groupDevice.currentValue('switch', true)?.toString() == 'on'
    Boolean isActive = attributes.containsKey('switch') ? attributes.switch?.toString() == 'on' : wasActive
    Map<String, Object> outgoing = new LinkedHashMap<String, Object>(attributes)
    if(!isActive) { outgoing.keySet().removeAll { String name -> GROUP_PLAYBACK_ATTRIBUTES.contains(name) } }
    sendChildAttributeEvents(groupDevice, outgoing)
    if(wasActive && !isActive && isGroupResetWhenInactiveEnabled(groupDevice)) {
      sendChildAttributeEvents(groupDevice, new LinkedHashMap<String, Object>(GROUP_PLAYBACK_RESET_ATTRIBUTES))
    } else if(!wasActive && isActive) {
      runInMillis(1, 'republishGroupPlaybackCallback', [overwrite: false, data: [dni: groupDevice.getDeviceNetworkId()?.toString()]])
    }
  }
}

@CompileStatic
static byte[] buildMultipartFileBody(String boundary, String fileField, String filename, String fileContentType, byte[] fileBytes, Map<String, String> fields) {
  String crlf = '\r\n'
  ByteArrayOutputStream out = new ByteArrayOutputStream()
  out.write(("--${boundary}${crlf}Content-Disposition: form-data; name=\"${fileField}\"; filename=\"${filename}\"${crlf}Content-Type: ${fileContentType}${crlf}${crlf}").toString().getBytes('UTF-8'))
  out.write(fileBytes)
  out.write(crlf.getBytes('UTF-8'))
  fields.each { String name, String value ->
    out.write(("--${boundary}${crlf}Content-Disposition: form-data; name=\"${name}\"${crlf}${crlf}${value}${crlf}").toString().getBytes('UTF-8'))
  }
  out.write(("--${boundary}--${crlf}").toString().getBytes('UTF-8'))
  return out.toByteArray()
}

// =============================================================================
// Component Methods for Child Event Processing
// =============================================================================



// =============================================================================
// HTTP Helpers
// =============================================================================
Map buildLocalRequest(Map args) {
  Map sourceParams = args?.params instanceof Map ? args.params as Map : [:]
  if(args?.endpoint == null && sourceParams.uri == null) { return null }

  Map params = new LinkedHashMap(sourceParams)
  params.uri = params.uri ?: "${getLocalApiPrefix(args.ipAddress)}${args.endpoint}"
  params.contentType = params.contentType ?: 'application/json'
  params.requestContentType = params.requestContentType ?: 'application/json'
  if(params.ignoreSSLIssues == null) { params.ignoreSSLIssues = true }

  Map headers = params.headers instanceof Map ? new LinkedHashMap(params.headers as Map) : [:]
  if(headers['X-Sonos-Api-Key'] == null) { headers['X-Sonos-Api-Key'] = LOCAL_CONTROL_API_KEY }
  params.headers = headers
  if(args.encodeJsonBody == true) { params.body = JsonOutput.toJson(args.data) }
  return params
}

Map buildLocalControlCallbackData(Object existingData, String requestMethod, String callbackMethod, Map params, Boolean retryable) {
  Map callbackData = existingData instanceof Map ? new LinkedHashMap(existingData as Map) : [:]
  if(existingData != null && existingData instanceof Map == false) {
    callbackData.originalData = existingData
  }
  callbackData[LOCAL_CONTROL_RETRY_DATA_KEY] = [
    requestId: UUID.randomUUID().toString(),
    attemptId: UUID.randomUUID().toString(),
    attempt: 1,
    method: requestMethod,
    callbackMethod: callbackMethod,
    params: new LinkedHashMap(params),
    retryable: retryable
  ]
  return callbackData
}

void logLocalDispatch(String caller, Object callbackData, Map params) {
  Map retryData = callbackData instanceof Map && ((Map)callbackData).get(LOCAL_CONTROL_RETRY_DATA_KEY) instanceof Map
      ? (Map)((Map)callbackData).get(LOCAL_CONTROL_RETRY_DATA_KEY) : [:]
  String requestSummary = "Dispatching local HTTP ${retryData.method ?: 'POST'} request ${retryData.requestId ?: 'untracked'} attempt=${retryData.attempt ?: 1} attemptId=${retryData.attemptId ?: 'untracked'} uri=${params.uri}; payload omitted"
  logPayloadAtTrace(requestSummary, "${caller}: ${params}".toString())
}

void sendLocalCommandAsync(Map args) {
  Map params = buildLocalRequest(args)
  if(params == null) { return }
  String callbackMethod = args.callbackMethod ?: 'localControlCallback'
  Object callbackData = args.data
  if(callbackMethod == 'localControlCallback') {
    Boolean retryable = args.retryable == true
    callbackData = buildLocalControlCallbackData(args.data, 'POST', callbackMethod, params, retryable)
  }
  logLocalDispatch('sendLocalCommandAsync', callbackData, params)
  asynchttpPost(callbackMethod, params, callbackData)
}

void sendLocalQueryAsync(Map args) {
  Map params = buildLocalRequest(args)
  if(params == null) { return }
  String callbackMethod = args.callbackMethod ?: 'localControlCallback'
  Object callbackData = args.data
  if(callbackMethod == 'localControlCallback') {
    callbackData = buildLocalControlCallbackData(args.data, 'GET', callbackMethod, params, true)
  }
  logLocalDispatch('sendLocalQueryAsync', callbackData, params)
  asynchttpGet(callbackMethod, params, callbackData)
}

void sendLocalJsonAsync(Map args) {
  Map requestArgs = new LinkedHashMap(args ?: [:])
  requestArgs.encodeJsonBody = true
  Map params = buildLocalRequest(requestArgs)
  if(params == null) { return }
  String callbackMethod = args.callbackMethod ?: 'localControlCallback'
  Object callbackData = args.data
  if(callbackMethod == 'localControlCallback') {
    Boolean retryable = args.retryable == true
    callbackData = buildLocalControlCallbackData(args.data, 'POST', callbackMethod, params, retryable)
  }
  logLocalDispatch('sendLocalJsonAsync', callbackData, params)
  asynchttpPost(callbackMethod, params, callbackData)
}

void localControlCallback(AsyncResponse response, Map data) {
  Map retryRequest = data?.get(LOCAL_CONTROL_RETRY_DATA_KEY) instanceof Map ? data[LOCAL_CONTROL_RETRY_DATA_KEY] as Map : null
  String requestId = retryRequest?.requestId as String
  String attemptId = retryRequest?.attemptId as String
  Integer attempt = retryRequest?.attempt as Integer ?: 1
  Integer statusCode = getHttpStatusCode(response)
  Boolean responseHasError = response?.hasError() == true
  if((responseHasError || statusCode == null || statusCode < 200 || statusCode >= 300) && retryRequest?.params?.uri) {
    String host = watchdogUriHost(retryRequest.params.uri.toString())
    getCurrentPlayerDevices().findAll { ChildDeviceWrapper child -> host && endpointUrlHost(child.getDataValue('deviceIp')) == host }.each { ChildDeviceWrapper child ->
      reportPlayerEndpointFailure(child.getDeviceNetworkId(), host, "local API HTTP ${statusCode} request=${requestId}")
    }
  }
  logDebug("Local HTTP callback request=${requestId ?: 'untracked'} attempt=${attempt} attemptId=${attemptId ?: 'untracked'} status=${statusCode ?: 'none'} error=${responseHasError} receivedAt=${now()}")
  if(response == null || statusCode != 200 || responseHasError) {
    logError("Request returned HTTP status ${statusCode ?: 'none'}")
    if(response != null) {
      logError("Request error message: ${response.getErrorMessage()}")
      try{logError("Request ErrorData: ${response.getErrorData()}")} catch(Exception e){}
      try{logErrorJson("Request ErrorJson: ${response.getErrorJson()}")} catch(Exception e){}
      try{logErrorXml("Request ErrorXml: ${response.getErrorXml()}")} catch(Exception e){}
    }
    if(retryRequest?.retryable == true) {
      handleAsyncHttpFailureWithRetry(response, retryRequest)
    }
    return
  }
  logPayloadAtTrace('Successful local HTTP response received; body omitted', "localControlCallback: ${response.getData()}")
}

void executeLocalControlRetry(Map retryRequest) {
  if(retryRequest?.params instanceof Map == false || retryRequest?.callbackMethod == null || retryRequest?.method == null) {
    logWarn('Unable to execute local control retry because the prior request details were unavailable')
    return
  }

  Map params = new LinkedHashMap(retryRequest.params as Map)
  Map callbackRetryData = new LinkedHashMap(retryRequest)
  callbackRetryData.params = params
  Map callbackData = [(LOCAL_CONTROL_RETRY_DATA_KEY): callbackRetryData]
  logDebug("Retrying local control ${retryRequest.method} request=${retryRequest.requestId} attempt=${retryRequest.attempt} attemptId=${retryRequest.attemptId} uri=${params.uri}")

  if(retryRequest.method == 'GET') {
    asynchttpGet(retryRequest.callbackMethod as String, params, callbackData)
  } else if(retryRequest.method == 'POST') {
    asynchttpPost(retryRequest.callbackMethod as String, params, callbackData)
  } else {
    logWarn("Unsupported local control retry method: ${retryRequest.method}")
  }
}

Boolean responseIsValid(AsyncResponse response, String requestName = null) {
  if(response == null) {
    logError("${requestName ?: 'Request'} received no response")
    return false
  }
  if(response?.status != 200 || response.hasError()) {
    logError("Request returned HTTP status ${response.status}")
    logError("Request error message: ${response.getErrorMessage()}")
    try{logError("Request ErrorData: ${response.getErrorData()}")} catch(Exception e){}
    try{logErrorJson("Request ErrorJson: ${response.getErrorJson()}")} catch(Exception e){}
    try{logErrorXml("Request ErrorXml: ${response.getErrorXml()}")} catch(Exception e){}
  }
  if (response.hasError()) { return false } else { return true }
}

// =============================================================================
// Update Management
// =============================================================================

String getCurrentVersion() {
  // The running code, not the last version recorded by an updater before a rollback.
  return SAC_RELEASE
}

void checkForUpdates(Boolean manual = false) {
  // Check if auto-check is enabled or if this is a manual check
  if(!manual && getAppPreference('autoCheckUpdates', false) != true) { return }

  // Check frequency limits for automatic checks
  if(!manual && state.lastUpdateCheck) {
    Long lastCheck = state.lastUpdateCheck as Long
    Instant nowInstant = hubNowInstant()
    if(getAppPreference('updateCheckFrequency', 'Daily') == 'Daily' && Duration.between(Instant.ofEpochMilli(lastCheck), nowInstant).compareTo(Duration.ofDays(1)) < 0) { return }
    if(getAppPreference('updateCheckFrequency', 'Daily') == 'Weekly' && Duration.between(Instant.ofEpochMilli(lastCheck), nowInstant).compareTo(Duration.ofDays(7)) < 0) { return }
  }

  Long startedAt = state.updateCheckStartedAt instanceof Number ? (state.updateCheckStartedAt as Long) : 0L
  if(!manual && state.updateCheckRequestId && millisSince(startedAt as Long) < Duration.ofMinutes(1).toMillis()) { return }
  String requestId = UUID.randomUUID().toString()
  state.updateCheckRequestId = requestId
  state.updateCheckStartedAt = now()
  try {
    asynchttpGet('updateCheckCallback', [
      uri: PACKAGE_MANIFEST_URL,
      contentType: 'application/json', timeout: 15
    ], [requestId: requestId, manual: manual])
  } catch(Exception e) {
    state.remove('updateCheckRequestId')
    state.remove('updateCheckStartedAt')
    logError("Error checking for updates: ${e.message}")
  }
}

void updateCheckCallback(AsyncResponse response, Map data) {
  if(!data?.requestId || state.updateCheckRequestId != data.requestId) { return }
  try {
    if(response == null || response.hasError() || response.status != 200) {
      logWarn("Update check failed: ${response?.status ?: response?.errorMessage}")
      finishUpdateCheckRequest()
      return
    }
    Object parsed = response.getJson()
    if(!(parsed instanceof Map) || !((Map)parsed).version) {
      logWarn('Update check returned an invalid manifest')
      finishUpdateCheckRequest()
      return
    }
    Map next = [requestId: data.requestId, manual: data.manual, manifest: parsed]
    String cached = cachedHubCookie()
    if(cached != null) {
      next.cookie = cached
      requestUpdateCheckAppList(next)
    } else {
      asynchttpPost('updateCheckLoginCallback', hubLoginParams(), next)
    }
  } catch(Exception e) {
    logError("Error processing update check: ${e.message}")
    finishUpdateCheckRequest()
  }
}

void finishUpdateCheckRequest() {
  state.remove('updateCheckRequestId')
  state.remove('updateCheckStartedAt')
}

void updateCheckLoginCallback(AsyncResponse response, Map data) {
  if(!data?.requestId || state.updateCheckRequestId != data.requestId) { return }
  if(response == null || !(response.status in [200, 302])) {
    completeUpdateCheck(data, getCurrentVersion())
    return
  }
  // The cookie only travels in the callback data until the app list proves it works.
  data.cookie = extractHubCookie(response.headers) ?: ''
  requestUpdateCheckAppList(data)
}

void requestUpdateCheckAppList(Map data) {
  try {
    asynchttpGet('updateCheckAppListCallback', [uri: 'http://127.0.0.1:8080', path: '/hub2/userAppTypes',
      headers: hubCookieHeaders(data.cookie as String), timeout: 15, ignoreSSLIssues: true], data)
  } catch(Exception e) { completeUpdateCheck(data, getCurrentVersion()) }
}

void updateCheckAppListCallback(AsyncResponse response, Map data) {
  if(!data?.requestId || state.updateCheckRequestId != data.requestId) { return }
  try {
    Object parsed = response != null && !response.hasError() && response.status == 200 ? response.getJson() : null
    if(!(parsed instanceof Collection)) {
      clearHubCookie()
      completeUpdateCheck(data, getCurrentVersion())
      return
    }
    storeHubCookie(data.cookie as String)
    Map target = parsed instanceof Collection ? (Map)((Collection)parsed).find { it instanceof Map && it.name == 'Sonos Advanced Controller' && it.namespace == 'dwinks' } : null
    if(target?.id == null) { completeUpdateCheck(data, getCurrentVersion()); return }
    asynchttpGet('updateCheckAppCodeCallback', [uri: 'http://127.0.0.1:8080', path: '/app/ajax/code',
      headers: hubCookieHeaders(data.cookie as String), query: [id: target.id], timeout: 15, ignoreSSLIssues: true], data)
  } catch(Exception e) { completeUpdateCheck(data, getCurrentVersion()) }
}

void updateCheckAppCodeCallback(AsyncResponse response, Map data) {
  if(!data?.requestId || state.updateCheckRequestId != data.requestId) { return }
  String version = null
  try {
    Object parsed = response != null && !response.hasError() && response.status == 200 ? response.getJson() : null
    if(parsed instanceof Map && ((Map)parsed).source) {
      java.util.regex.Matcher matcher = ((Map)parsed).source.toString() =~ /version:\s*['"]([^'"]+)['"]/
      if(matcher) { version = matcher[0][1] }
    }
  } catch(Exception e) { logDebug("Could not read installed app version: ${e.message}") }
  completeUpdateCheck(data, version ?: getCurrentVersion())
}

void completeUpdateCheck(Map data, String currentVersion) {
  if(!data?.requestId || state.updateCheckRequestId != data.requestId) { return }
  finishUpdateCheckRequest()
  state.installedAppVersion = currentVersion
  Map manifest = data.manifest instanceof Map ? (Map)data.manifest : [:]
  if(!manifest.version) { return }
  String latestVersion = manifest.version.toString()
  Boolean manual = data.manual == true
  Integer comparison = compareVersions(currentVersion, latestVersion)
  logDebug("Async update check cached installed=${currentVersion}, latest=${latestVersion}, comparison=${comparison}")
  state.lastUpdateCheck = now()
  state.lastUpdateCheckFormatted = ZonedDateTime.now(location?.timeZone ? ZoneId.of(location.timeZone.ID) : ZoneId.systemDefault()).format(APP_TIMESTAMP_FORMATTER)
  Boolean updateDismissed = state.dismissedUpdateVersion?.toString() == latestVersion
  logDebug("Completing update check; currentVersion=${currentVersion}, latestVersion=${latestVersion}, comparison=${comparison}, dismissedVersion=${state.dismissedUpdateVersion}, updateDismissed=${updateDismissed}")
  if(comparison < 0 && !updateDismissed) {
    state.updateAvailable = true
    state.latestVersion = latestVersion
    state.latestManifest = manifest
    state.latestReleaseDate = manifest.dateReleased ?: manifest.releaseDate ?: 'Unknown'
    state.latestReleaseUrl = "https://github.com/DanielWinks/Hubitat-Public/releases/tag/v${latestVersion}"
    app.updateLabel('Sonos Advanced Controller [Update Available]')
    logInfo("Update available: ${latestVersion} (current: ${currentVersion})")
    if(manual) { runIn(1, 'refreshPage') }
    if(getAppPreference('autoInstallUpdates', false) == true && !manual) { scheduleAutoInstall() }
  } else {
    state.updateAvailable = false
    state.latestVersion = null
    state.latestManifest = null
    state.latestReleaseDate = null
    state.latestReleaseUrl = null
    app.updateLabel('Sonos Advanced Controller')
    if(manual) { logInfo("No updates available. Current version ${currentVersion} is up to date.") }
  }
}

void refreshPage() {
  // Dummy method to trigger page refresh
}

Integer compareVersions(String version1, String version2) {
  // Remove 'v' prefix if present
  version1 = version1?.replaceAll(/^v/, '') ?: '0.0.0'
  version2 = version2?.replaceAll(/^v/, '') ?: '0.0.0'

  List parts1 = splitTokens(version1, '.')
  List parts2 = splitTokens(version2, '.')

  Integer maxLength = Math.max(parts1.size(), parts2.size())

  for(Integer i = 0; i < maxLength; i++) {
    Integer num1 = i < parts1.size() ? (parts1[i] as Integer) : 0
    Integer num2 = i < parts2.size() ? (parts2[i] as Integer) : 0

    if(num1 < num2) { return -1 }
    if(num1 > num2) { return 1 }
  }

  return 0
}

// =============================================================================
// Updater
// Installs every app and driver in the package manifest through the hub's own code-editor endpoints.
// The work record lives in atomicState under MAINTENANCE_WORK_KEY and changes only through mutateAppData. Each
// request is saved with its request id BEFORE it is sent, and each callback claims the record by id, so a fast
// local response can never be mistaken for a stale one. The downloaded source is never stored: the callback that
// receives it posts it in the same execution.
// =============================================================================

/** A location is installable only on this project's releases and without path-climbing segments, encoded or not. */
Boolean updateLocationAllowed(String location) {
  String lower = location.toLowerCase()
  return location.startsWith(UPDATE_LOCATION_PREFIX) && !lower.contains('..') && !lower.contains('%2e') &&
    !lower.contains('%2f') && !lower.contains('%5c') && !location.contains('\\')
}

/** The apps and drivers to install: drivers, then the other apps, then the primary app last (it replaces this code). */
List<Map> buildMaintenanceQueue(Map manifest) {
  Boolean rejected = false
  List<Map> drivers = []
  List<Map> apps = []
  Map primary = null
  (manifest?.drivers instanceof Collection ? (Collection)manifest.drivers : []).each { Object value ->
    if(value instanceof Map && ((Map)value).location) {
      Map entry = (Map)value
      if(!updateLocationAllowed(entry.location.toString())) {
        logWarn("Rejecting ${entry.name} in the update manifest: its location is not on the project's GitHub releases")
        rejected = true
        return
      }
      drivers << [kind: 'driver', name: entry.name?.toString(), namespace: (entry.namespace ?: 'dwinks').toString(), location: entry.location.toString(), primary: false]
    }
  }
  (manifest?.apps instanceof Collection ? (Collection)manifest.apps : []).each { Object value ->
    if(value instanceof Map && ((Map)value).location) {
      Map entry = (Map)value
      if(!updateLocationAllowed(entry.location.toString())) {
        logWarn("Rejecting ${entry.name} in the update manifest: its location is not on the project's GitHub releases")
        rejected = true
        return
      }
      Map item = [kind: 'app', name: entry.name?.toString(), namespace: (entry.namespace ?: 'dwinks').toString(), location: entry.location.toString(),
        primary: entry.primary == true || entry.name?.toString() == PRIMARY_APP_NAME]
      if(item.primary == true && primary == null) { primary = item } else { item.primary = false; apps << item }
    }
  }
  // One untrusted entry voids the whole manifest, so a partial update is never installed or reported as a success.
  if(rejected) { return [] }
  List<Map> queue = []
  queue.addAll(drivers)
  queue.addAll(apps)
  if(primary != null) { queue << primary }
  return queue
}

Map copyMaintenanceJob(Map job) {
  return (Map)getSharedJsonSlurper().parseText(JsonOutput.toJson(job))
}

Boolean maintenanceJobExpired(Map job) {
  return !(job?.deadline instanceof Number) || now() > (job.deadline as Long)
}

void installUpdate() {
  if(!state.updateAvailable || !state.latestManifest) {
    logWarn('No update available to install')
    return
  }
  List<Map> queue = buildMaintenanceQueue((Map)state.latestManifest)
  if(queue.isEmpty()) {
    state.updateError = 'The update was not installed: its manifest lists a file outside this project\'s releases, or no files.'
    logWarn('The update manifest lists no installable apps or drivers; nothing was installed')
    return
  }
  state.remove('updateError')
  Map job = [id: UUID.randomUUID().toString(), op: 'installUpdate', version: state.latestVersion?.toString(), queue: queue, index: 0,
    verifyIndex: 0, phase: 'prepare', errors: [], updated: false, stage: 'start', deadline: now() + MAINTENANCE_STEP_DEADLINE_MS]
  Boolean started = false
  mutateAppData(MAINTENANCE_WORK_KEY, 'startInstall') { Object current ->
    if(current instanceof Map && !maintenanceJobExpired((Map)current)) { return current }
    if(current instanceof Map) { logWarn('Discarding an expired maintenance operation') }
    started = true
    return job
  }
  if(!started) { logWarn('A maintenance operation is already in progress'); return }
  logInfo("Starting asynchronous update to version ${job.version} (${queue.size()} files)...")
  maintenanceAuthenticate(job)
}

/** The stale-callback gate: returns a private copy of the work record only when the callback belongs to its active request. */
Map claimMaintenanceStep(Map data) {
  if(!data?.jobId || !data?.requestId) { return null }
  Map claimed = null
  mutateAppData(MAINTENANCE_WORK_KEY, 'claimStep') { Object stored ->
    if(!(stored instanceof Map)) { return stored }
    Map record = (Map)stored
    if(record.id != data.jobId || record.activeRequestId != data.requestId) { return stored }
    claimed = copyMaintenanceJob(record)
    claimed.remove('activeRequestId')
    return claimed
  }
  return claimed == null ? null : copyMaintenanceJob(claimed)
}

/**
 * The watchdog's second chance: when the stored record no longer carries the request id the watchdog was armed with
 * (the record reverted to an older write), the job would never be claimed. A record of the same job whose own deadline
 * has passed is dead either way, so claim it. A live record (deadline still ahead) is left alone.
 */
Map claimOverdueMaintenanceJob(String jobId) {
  if(!jobId) { return null }
  Map claimed = null
  mutateAppData(MAINTENANCE_WORK_KEY, 'claimOverdue') { Object stored ->
    if(!(stored instanceof Map)) { return stored }
    Map record = (Map)stored
    if(record.id != jobId || !maintenanceJobExpired(record)) { return stored }
    claimed = copyMaintenanceJob(record)
    claimed.remove('activeRequestId')
    return claimed
  }
  if(claimed != null) { logWarn("Maintenance stage ${claimed.stage} never completed and its record was stale; recovering") }
  return claimed == null ? null : copyMaintenanceJob(claimed)
}

/** Save the next stage and its request id, then send the request. Nothing else may be written to the record afterwards. */
void maintenanceRequest(Map job, String stage, Map params, String method = 'GET') {
  String requestId = UUID.randomUUID().toString()
  Map next = copyMaintenanceJob(job)
  next.stage = stage
  next.activeRequestId = requestId
  next.deadline = now() + MAINTENANCE_STEP_DEADLINE_MS
  Boolean live = false
  mutateAppData(MAINTENANCE_WORK_KEY, "dispatch ${stage}".toString()) { Object stored ->
    live = stored instanceof Map && ((Map)stored).id == job.id
    return live ? next : stored
  }
  if(!live) { logWarn("Maintenance operation ${job.id} was cancelled; not sending ${stage}"); return }
  runIn((MAINTENANCE_STEP_DEADLINE_MS / 1000L) as Integer, 'maintenanceWatchdog', [overwrite: true, data: [jobId: job.id, requestId: requestId]])
  Map requestData = [jobId: job.id, requestId: requestId, stage: stage]
  try {
    if(method == 'POST') { asynchttpPost('maintenanceHttpCallback', params, requestData) }
    else { asynchttpGet('maintenanceHttpCallback', params, requestData) }
  } catch(Exception e) {
    logError("Maintenance request ${stage} could not start: ${e.message}")
    maintenanceAdvanceFailure(next, stage)
  }
}

void maintenanceAuthenticate(Map job) {
  if(cachedHubCookie() != null) { maintenanceBegin(job); return }
  maintenanceRequest(job, 'login', hubLoginParams(), 'POST')
}

/** Check every file can be downloaded before anything is installed, so a bad release never leaves a mixed hub. */
void maintenanceBegin(Map job) {
  job.verifyIndex = 0
  maintenanceVerifyNext(job)
}

void maintenanceVerifyNext(Map job) {
  List queue = (List)job.queue
  Integer index = job.verifyIndex as Integer
  if(index >= queue.size()) {
    maintenanceRequest(job, 'appList', [uri: 'http://127.0.0.1:8080', path: '/hub2/userAppTypes', headers: hubSessionHeaders(), timeout: 15, ignoreSSLIssues: true])
    return
  }
  Map item = (Map)queue[index]
  maintenanceRequest(job, 'verify', [uri: item.location, contentType: 'text/plain', textParser: true, timeout: 30])
}

void maintenanceHttpCallback(AsyncResponse response, Map data) {
  Map job = claimMaintenanceStep(data)
  if(job == null) {
    Object storedNow = atomicState[MAINTENANCE_WORK_KEY]
    Map storedRecord = storedNow instanceof Map ? (Map)storedNow : null
    logDebug("Ignoring stale maintenance callback request=${data?.requestId ?: 'unknown'} stage=${data?.stage ?: 'unknown'}; stored stage=${storedRecord?.stage ?: 'none'} request=${storedRecord?.activeRequestId ?: 'none'} index=${storedRecord?.index ?: 'none'}")
    return
  }
  String stage = data.stage?.toString()
  Boolean ok = response != null && !response.hasError() && response.status in [200, 302]
  try {
    if(stage == 'login') {
      if(!ok) { maintenanceAdvanceFailure(job, stage); return }
      storeHubCookie(extractHubCookie(response.headers) ?: '')
      maintenanceBegin(job)
      return
    }
    if(stage == 'verify') {
      Map item = (Map)((List)job.queue)[job.verifyIndex as Integer]
      String body = ok && response.status == 200 ? response.data?.toString() : null
      if(!body || body.length() < 100 || !body.contains('definition')) {
        job.errors << "Could not download ${item.name} from ${item.location}"
        maintenanceFinish(job)
        return
      }
      job.verifyIndex = (job.verifyIndex as Integer) + 1
      maintenanceVerifyNext(job)
      return
    }
    if(stage == 'appList') {
      Object payload = ok ? response.getJson() : null
      if(!(payload instanceof Collection)) { maintenanceAdvanceFailure(job, stage); return }
      job.appIds = installedCodeIds((Collection)payload)
      maintenanceRequest(job, 'driverList', [uri: 'http://127.0.0.1:8080', path: '/device/drivers', headers: hubSessionHeaders(), timeout: 15])
      return
    }
    if(stage == 'driverList') {
      Object payload = ok ? response.getJson() : null
      if(!(payload instanceof Map) || !(((Map)payload).drivers instanceof Collection)) { maintenanceAdvanceFailure(job, stage); return }
      job.driverIds = installedCodeIds(((Collection)((Map)payload).drivers).findAll { Object entry -> entry instanceof Map && ((Map)entry).type == 'usr' })
      job.phase = 'install'
      job.index = 0
      maintenanceInstallNext(job)
      return
    }
    if(stage == 'codeVersion') {
      Map payload = ok && response.getJson() instanceof Map ? (Map)response.getJson() : [:]
      if(payload.version == null) { maintenanceItemFailed(job, 'could not read its installed code version'); return }
      job.codeVersion = payload.version
      maintenanceDownloadItem(job)
      return
    }
    if(stage == 'recheck') {
      Map payload = ok && response.getJson() instanceof Map ? (Map)response.getJson() : [:]
      if(payload.version != null && payload.version != job.codeVersion) {
        logInfo("Update of ${maintenanceCurrentItem(job)?.name} was applied although its confirmation was lost")
        job.updated = true
        job.index = (job.index as Integer) + 1
        maintenanceInstallNext(job)
      } else { maintenanceItemFailed(job, 'timed out and was not applied') }
      return
    }
    if(stage == 'download') {
      Map item = maintenanceCurrentItem(job)
      String source = ok ? response.data?.toString() : null
      if(!source) { maintenanceItemFailed(job, 'download failed'); return }
      Boolean create = job.codeId == null
      String prefix = item.kind == 'app' ? '/app' : '/driver'
      Map fields = create ? [id: '', version: '', create: '', source: source] : [id: job.codeId, version: job.codeVersion, source: source]
      Map params = hubFormPost(create ? "${prefix}/save".toString() : "${prefix}/ajax/update".toString(), fields, 300)
      if(create) { params.followRedirects = false }
      maintenanceRequest(job, 'install', params, 'POST')
      return
    }
    if(stage == 'install') {
      Map item = maintenanceCurrentItem(job)
      Boolean create = job.codeId == null
      Boolean success = false
      if(create) { success = response?.headers?.Location != null || (ok && response.status == 302) }
      else if(ok) {
        Object payload = response.getJson()
        success = payload instanceof Map && ((Map)payload).status == 'success'
      }
      if(!success) { maintenanceItemFailed(job, create ? 'could not be created' : 'update was rejected'); return }
      job.updated = true
      job.index = (job.index as Integer) + 1
      if(item.primary == true) { runIn(2, 'refreshPage') }
      maintenanceInstallNext(job)
      return
    }
  } catch(Exception e) {
    logError("Maintenance callback ${stage} failed: ${e.message}")
    maintenanceAdvanceFailure(job, stage)
  }
}

/** Installed code ids keyed "namespace:name"; the lowest id wins when a hub holds duplicates. */
Map installedCodeIds(Collection entries) {
  Map<String, Integer> ids = [:]
  entries.each { Object value ->
    if(value instanceof Map && ((Map)value).name && ((Map)value).namespace && ((Map)value).id != null) {
      Map entry = (Map)value
      String key = "${entry.namespace}:${entry.name}".toString()
      Integer id = entry.id as Integer
      if(!ids.containsKey(key) || id < ids[key]) { ids[key] = id }
    }
  }
  return ids
}

Map maintenanceCurrentItem(Map job) {
  List queue = (List)job.queue
  Integer index = job.index as Integer
  return index < queue.size() ? (Map)queue[index] : null
}

void maintenanceInstallNext(Map job) {
  Map item = maintenanceCurrentItem(job)
  if(item == null) { maintenanceFinish(job); return }
  Integer position = (job.index as Integer) + 1
  logInfo("Updating ${item.kind} ${item.name} (${position}/${((List)job.queue).size()})")
  Map ids = item.kind == 'app' ? (Map)job.appIds : (Map)job.driverIds
  Object id = ids?.get("${item.namespace}:${item.name}".toString())
  job.codeId = id
  job.remove('codeVersion')
  if(id == null) { maintenanceDownloadItem(job); return }
  String path = item.kind == 'app' ? '/app/ajax/code' : '/driver/ajax/code'
  maintenanceRequest(job, 'codeVersion', [uri: 'http://127.0.0.1:8080', path: path, query: [id: id], headers: hubSessionHeaders(), timeout: 15, ignoreSSLIssues: true])
}

void maintenanceDownloadItem(Map job) {
  Map item = maintenanceCurrentItem(job)
  maintenanceRequest(job, 'download', [uri: item.location, contentType: 'text/plain', textParser: true, timeout: 30])
}

/** One file failed: record it and carry on, so the remaining files (and the primary app) are still installed together. */
void maintenanceItemFailed(Map job, String reason) {
  Map item = maintenanceCurrentItem(job)
  job.errors << "${item?.kind} ${item?.name}: ${reason}".toString()
  logWarn("Update of ${item?.kind} ${item?.name} failed: ${reason}")
  job.index = (job.index as Integer) + 1
  maintenanceInstallNext(job)
}

void maintenanceAdvanceFailure(Map job, String stage) {
  job.errors << "Maintenance stage failed: ${stage}".toString()
  if(job.phase == 'install' && maintenanceCurrentItem(job) != null) {
    job.index = (job.index as Integer) + 1
    maintenanceInstallNext(job)
  } else { maintenanceFinish(job) }
}

/** Fires when a request never answered. If the primary app's own update was applied, this code is already the new version. */
void maintenanceWatchdog(Map data) {
  Map job = claimMaintenanceStep(data) ?: claimOverdueMaintenanceJob(data?.jobId?.toString())
  if(job == null) { return }
  Map item = job.phase == 'install' ? maintenanceCurrentItem(job) : null
  if(item?.primary == true && getCurrentVersion() == job.version) {
    job.updated = true
    job.index = (job.index as Integer) + 1
    maintenanceFinish(job)
    return
  }
  if(item != null && job.codeId != null && job.codeVersion != null && job.stage in ['download', 'install']) {
    // The file may have been installed even though its callback was lost: re-read its code version before failing it.
    String path = item.kind == 'app' ? '/app/ajax/code' : '/driver/ajax/code'
    maintenanceRequest(job, 'recheck', [uri: 'http://127.0.0.1:8080', path: path, query: [id: job.codeId], headers: hubSessionHeaders(), timeout: 15, ignoreSSLIssues: true])
    return
  }
  logWarn("Maintenance stage ${job.stage} timed out")
  maintenanceAdvanceFailure(job, "${job.stage} (timed out)".toString())
}

void maintenanceFinish(Map job) {
  if(job.errors.isEmpty()) {
    state.updateAvailable = false
    state.latestVersion = null
    state.latestManifest = null
    state.latestReleaseDate = null
    state.latestReleaseUrl = null
    state.updateJustCompleted = true
    app.updateLabel('Sonos Advanced Controller')
    unschedule('performScheduledInstall')
    runIn(3, 'refreshPage')
    logInfo("Update to ${job.version} installed")
  } else {
    logError("Maintenance completed with errors: ${job.errors.join(', ')}")
    if(job.updated) { runIn(3, 'refreshPage') }
  }
  unschedule('maintenanceWatchdog')
  mutateAppData(MAINTENANCE_WORK_KEY, 'finish') { Object stored -> return stored instanceof Map && ((Map)stored).id == job.id ? null : stored }
}

/** URL-encodes a form body. asynchttp serialises a Map body as JSON even with a form content type, so the body must be a String. */
@CompileStatic
static String formUrlEncode(Map<String, Object> fields) {
  StringBuilder out = new StringBuilder()
  for(Map.Entry<String, Object> entry : fields.entrySet()) {
    if(out.length() > 0) { out.append('&') }
    out.append(URLEncoder.encode(entry.getKey(), 'UTF-8')).append('=').append(URLEncoder.encode(entry.getValue() == null ? '' : entry.getValue().toString(), 'UTF-8'))
  }
  return out.toString()
}

Map hubFormPost(String path, Map<String, Object> fields, Integer timeout = 15) {
  return [uri: 'http://127.0.0.1:8080', path: path, requestContentType: 'application/x-www-form-urlencoded', headers: hubSessionHeaders(),
    body: formUrlEncode(fields), timeout: timeout, ignoreSSLIssues: true]
}

/** The one definition of the hub-admin /login POST used by the asynchronous update and maintenance flows. */
Map hubLoginParams() {
  Map<String, Object> fields = [
    username: getAppPreference('hubSecurityUsername', '')?.toString() ?: '',
    password: getAppPreference('hubSecurityPassword', '')?.toString() ?: '',
    submit: 'Login'
  ]
  return [
    uri: 'http://127.0.0.1:8080',
    path: '/login',
    requestContentType: 'application/x-www-form-urlencoded',
    body: formUrlEncode(fields),
    followRedirects: false,
    textParser: true,
    timeout: 15
  ]
}

/** First Set-Cookie name=value pair from login response headers, or null. */
String extractHubCookie(Object headers) {
  Object header = getResponseHeaderIgnoreCase(headers, 'Set-Cookie')
  if(header instanceof Collection) { header = ((Collection)header).find { it != null } }
  if(header == null) { return null }
  String value = null
  try { value = header.value?.toString() } catch(Exception ignored) { value = null }
  if(!value) { value = header.toString() }
  return value ? value.split(';')[0] : null
}

/** The cached hub-admin cookie while it is younger than HUB_COOKIE_MAX_AGE_MS; an expired one is discarded. '' means the hub needs no login. */
String cachedHubCookie() {
  Object entry = appMemory().get(HUB_SESSION_MEMORY_KEY)
  if(!(entry instanceof Map)) { return null }
  Map session = (Map)entry
  Long age = session.at instanceof Number ? millisSince((session.at as Number).longValue()) : null
  if(session.cookie == null || age == null || age < 0L || age >= HUB_COOKIE_MAX_AGE_MS) {
    clearHubCookie()
    return null
  }
  return session.cookie.toString()
}

void storeHubCookie(String cookie) {
  appMemory().put(HUB_SESSION_MEMORY_KEY, [cookie: cookie ?: '', at: now()])
}

void clearHubCookie() {
  appMemory().remove(HUB_SESSION_MEMORY_KEY)
}

Map hubSessionHeaders() {
  return hubCookieHeaders(cachedHubCookie())
}

Object getResponseHeaderIgnoreCase(Object headers, String headerName) {
  if(!(headers instanceof Map)) {
    return null
  }

  Object headerValue = null
  ((Map)headers).each { key, value ->
    if(key != null && key.toString().equalsIgnoreCase(headerName)) {
      headerValue = value
    }
  }
  return headerValue
}

Map hubCookieHeaders(String cookie) {
  return cookie ? ['Cookie': cookie] : [:]
}

void scheduleUpdateCheck() {
  unschedule('checkForUpdates')

  if(getAppPreference('autoCheckUpdates', false) == true) {
    if(getAppPreference('updateCheckFrequency', 'Daily') == 'Daily') {
      schedule('0 0 2 * * ?', 'checkForUpdates')  // 2 AM daily
    } else if(getAppPreference('updateCheckFrequency', 'Daily') == 'Weekly') {
      schedule('0 0 2 ? * MON', 'checkForUpdates')  // 2 AM Monday
    }
  }
}

void scheduleAutoInstall() {
  if(!(getAppPreference('autoInstallUpdates', false) == true) || !getAppPreference('autoInstallTime') || !state.updateAvailable) {
    unschedule('performScheduledInstall')
    return
  }

  try {
    Date installTime = timeToday(getAppPreference('autoInstallTime'), location.timeZone)
    String cronExpression
    ZoneId zone = hubZoneId()
    Clock clock = hubClock()

    if(getAppPreference('autoInstallNextOccurrence', false) == true) {
      cronExpression = "0 ${installTime.minutes} ${installTime.hours} * * ?"
      ZonedDateTime nowDateTime = ZonedDateTime.now(clock)
      ZonedDateTime installDateTime = atInstallTime(installTime, zone)
      if(installDateTime.isBefore(nowDateTime)) {
        logDebug("Auto-install time has passed today, will install tomorrow at ${getAppPreference('autoInstallTime')}")
      } else {
        logDebug("Auto-install scheduled for today at ${getAppPreference('autoInstallTime')}")
      }
    } else {
      DayOfWeek weekday = parseDayOfWeek(getAppPreference('autoInstallDayOfWeek', 'Sunday') ?: 'Sunday')
      String cronDay = weekday.name().substring(0, 3)
      cronExpression = "0 ${installTime.minutes} ${installTime.hours} ? * ${cronDay}"
      LocalTime time = LocalTime.of(installTime.hours, installTime.minutes)
      ZonedDateTime nextFire = nextWeeklyOccurrence(time, weekday, zone)
      logDebug("Auto-install scheduled for ${weekday}s at ${getAppPreference('autoInstallTime')}; next fire ${nextFire.format(APP_TIMESTAMP_FORMATTER)}")
    }

    CronExpression cron = new CronExpression(cronExpression)
    Date nextFireDate = cron.getNextValidTimeAfter(Date.from(clock.instant()))
    logDebug("Auto-install cron ${cronExpression} validated; next fire ${nextFireDate}")

    schedule(cronExpression, 'performScheduledInstall')
  } catch(Exception e) {
    logError("Error scheduling auto-install: ${e.message}")
  }
}

void performScheduledInstall() {
  if(!state.updateAvailable) {
    logDebug("Scheduled install called but no update available")
    return
  }

  logInfo("Performing scheduled automatic update installation...")
  installUpdate()
}

// =============================================================================
// Sonos Presets
// A preset is one Sonos Advanced Preset switch. Its validated configuration is kept in the device's versioned data
// (presetSchema, presetConfig); the live preset children are the authoritative list, so a device deleted by hand is
// gone and is never recreated. The Sonos Presets child app edits presets through savePreset/deletePreset below.
//
// Switch rule: a preset is On exactly when its coordinator leads a group made of exactly its configured speakers
// (a preset with no followers means the coordinator stands alone), its source is the loaded content and it is
// playing. Volume, mute and play-mode changes are ignored. Several presets can be On at once.
//
// Activation runs in callbacks only. Transient work (token, phase, queued Off) lives in app memory under
// appLock('work'); every asynchronous boundary rechecks that its token is still current and that the device still
// exists. Child calls are never made while that lock is held.
// =============================================================================

// ---- Configuration (pure) ---------------------------------------------------
@CompileStatic
static Boolean presetBoolean(Object value, Boolean defaultValue) {
  if(value == null) { return defaultValue }
  if(value instanceof Boolean) { return (Boolean)value }
  String text = value.toString().trim().toLowerCase(Locale.ROOT)
  if(text in ['true', 'on', 'yes', '1']) { return true }
  if(text in ['false', 'off', 'no', '0']) { return false }
  return defaultValue
}

@CompileStatic
static List<String> presetIdList(Object value) {
  List<String> ids = new ArrayList<String>()
  if(value instanceof Collection) {
    for(Object item : (Collection)value) {
      String id = item?.toString()?.trim()
      if(id && !ids.contains(id)) { ids.add(id) }
    }
  } else if(value != null) {
    for(String piece : value.toString().split(',')) {
      String id = piece.trim()
      if(id && !ids.contains(id)) { ids.add(id) }
    }
  }
  return ids
}

/**
 * Validate and normalize a preset configuration; the Presets child app validates the same rules in the browser, but
 * this is the authority. Returns [valid, errors, config]. knownPlayerIds, when given, are the speakers that exist.
 */
@CompileStatic
static Map validatePresetConfig(Map raw, Collection<String> knownPlayerIds) {
  List<String> errors = new ArrayList<String>()
  Map<String, Object> config = new LinkedHashMap<String, Object>()
  Object rawName = raw?.get('name')
  String name = rawName == null ? '' : rawName.toString().trim()
  if(name.isEmpty()) { errors.add('Enter a preset name.') }
  else if(name.length() > PRESET_NAME_MAX_LENGTH) { errors.add("The preset name can be at most ${PRESET_NAME_MAX_LENGTH} characters.".toString()) }
  Object rawCoordinator = raw?.get('coordinatorId')
  String coordinatorId = rawCoordinator == null ? '' : rawCoordinator.toString().trim()
  if(coordinatorId.isEmpty()) { errors.add('Choose one coordinator.') }
  List<String> followerIds = presetIdList(raw?.get('followerIds'))
  if(!coordinatorId.isEmpty() && followerIds.contains(coordinatorId)) { errors.add('The coordinator cannot also be a follower.') }
  if(knownPlayerIds != null) {
    List<String> everyone = new ArrayList<String>(followerIds)
    if(!coordinatorId.isEmpty()) { everyone.add(0, coordinatorId) }
    for(String id : everyone) {
      if(!knownPlayerIds.contains(id)) { errors.add("Speaker ${id} is not available.".toString()) }
    }
  }
  Object rawType = raw?.get('sourceType')
  String sourceType = rawType == null ? '' : rawType.toString().trim().toLowerCase(Locale.ROOT)
  if(sourceType == 'favorites') { sourceType = 'favorite' }
  if(sourceType == 'playlists') { sourceType = 'playlist' }
  if(sourceType != 'favorite' && sourceType != 'playlist') { errors.add('Choose Favorites or Playlist.') }
  Object rawSourceId = raw?.get('sourceId')
  String sourceId = rawSourceId == null ? '' : rawSourceId.toString().trim()
  if(sourceId.isEmpty()) { errors.add('Choose a favorite or playlist.') }
  else if(sourceId.length() > 256) { errors.add('The selected source ID is too long.') }
  Boolean repeatAll = presetBoolean(raw?.get('repeatAll'), true)
  Boolean repeatOne = presetBoolean(raw?.get('repeatOne'), false)
  if(repeatAll && repeatOne) { errors.add('Repeat All and Repeat One cannot both be on.') }
  Map<String, Integer> volumes = new LinkedHashMap<String, Integer>()
  Object rawVolumes = raw?.get('volumes')
  if(rawVolumes instanceof Map) {
    Set<String> scope = new LinkedHashSet<String>(followerIds)
    if(!coordinatorId.isEmpty()) { scope.add(coordinatorId) }
    for(Object entryObject : ((Map)rawVolumes).entrySet()) {
      Map.Entry entry = (Map.Entry)entryObject
      String speakerId = entry.key?.toString()?.trim()
      String text = entry.value == null ? '' : entry.value.toString().trim()
      // A blank volume leaves volume and mute untouched; an explicit 0 counts.
      if(!speakerId || text.isEmpty() || !scope.contains(speakerId)) { continue }
      if(!(text ==~ /\d{1,3}/) || Integer.parseInt(text) > 100) {
        errors.add("The volume for ${speakerId} must be a whole number from 0 to 100, or blank.".toString())
        continue
      }
      volumes.put(speakerId, Integer.valueOf(Integer.parseInt(text)))
    }
  }
  List<String> sortedFollowers = new ArrayList<String>(new TreeSet<String>(followerIds))
  config.put('v', PRESET_SCHEMA_VERSION)
  config.put('name', name)
  config.put('coordinatorId', coordinatorId)
  config.put('followerIds', sortedFollowers)
  config.put('sourceType', sourceType)
  config.put('sourceId', sourceId)
  config.put('crossfade', presetBoolean(raw?.get('crossfade'), true))
  config.put('repeatAll', repeatAll)
  config.put('repeatOne', repeatOne)
  config.put('shuffle', presetBoolean(raw?.get('shuffle'), false))
  config.put('volumes', volumes)
  Map<String, Object> result = new LinkedHashMap<String, Object>()
  result.put('valid', errors.isEmpty())
  result.put('errors', errors)
  result.put('config', config)
  return result
}

/** Display name: the live label with one leading standard prefix removed. */
@CompileStatic
static String presetDisplayName(String label, String fallback) {
  String text = label?.trim()
  if(!text) { return fallback ?: '' }
  if(text.startsWith(PRESET_LABEL_PREFIX)) { text = text.substring(PRESET_LABEL_PREFIX.length()) }
  return text ?: (fallback ?: '')
}

List<ChildDeviceWrapper> getPresetDevices() {
  return (app.getChildDevices() ?: []).findAll { ChildDeviceWrapper child ->
    child.getDeviceNetworkId()?.toString()?.contains(PRESET_DEVICE_DNI_MARKER)
  } as List<ChildDeviceWrapper>
}

String presetDeviceDisplayName(DeviceWrapper presetDevice) {
  Map loaded = loadPresetConfig(presetDevice)
  String fallback = loaded.config instanceof Map ? ((Map)loaded.config).name?.toString() : null
  return presetDisplayName(presetDevice?.getLabel()?.toString(), fallback ?: 'Preset')
}

/** Read and validate the stored configuration; an unreadable or newer-schema value is reported, never guessed at. */
Map loadPresetConfig(DeviceWrapper presetDevice) {
  String json = presetDevice?.getDataValue(PRESET_CONFIG_DATA_KEY)
  if(!json) { return [valid: false, errors: ['This preset has no stored configuration.'], config: null] }
  Object parsed
  try { parsed = new JsonSlurper().parseText(json) }
  catch(Exception e) { return [valid: false, errors: ['The stored preset configuration cannot be read.'], config: null] }
  if(!(parsed instanceof Map)) { return [valid: false, errors: ['The stored preset configuration cannot be read.'], config: null] }
  Map stored = new LinkedHashMap((Map)parsed)
  Object version = stored.v
  if(version instanceof Number && ((Number)version).intValue() > PRESET_SCHEMA_VERSION) {
    return [valid: false, errors: ['This preset was saved by a newer version.'], config: null]
  }
  Map result = validatePresetConfig(stored, null)
  return result
}

List<String> presetPlayerIds(Map config) {
  List<String> ids = [config.coordinatorId?.toString()]
  ids.addAll(presetIdList(config.followerIds))
  return new TreeSet<String>(ids.findAll { String id -> id }).toList()
}

/** The exact-topology target of a preset; the group assembly machinery reads it like a group device's data. */
Map presetExactTarget(DeviceWrapper presetDevice) {
  Map loaded = loadPresetConfig(presetDevice)
  if(loaded.valid != true) { return [coordinatorId: null, requiredPlayerIds: [], followerIds: []] }
  Map config = (Map)loaded.config
  String coordinatorId = config.coordinatorId?.toString()
  List<String> followers = new TreeSet<String>(presetIdList(config.followerIds)).toList()
  return [coordinatorId: coordinatorId, requiredPlayerIds: [coordinatorId] + followers, followerIds: followers]
}

// ---- Catalog and snapshot for the Presets child app -------------------------
/** Records of one catalog ('favorite' or 'playlist') as [ready, records]; ready is false until a catalog has loaded. */
Map presetCatalog(String sourceType) {
  String catalogType = sourceType == 'favorite' ? 'favorites' : 'playlists'
  for(ChildDeviceWrapper player : getCurrentPlayerDevices()) {
    try {
      if(player.isCatalogLoaded(catalogType) != true) { continue }
      Map<String, Map> entries = (sourceType == 'favorite' ? player.getFavoritesMap() : player.getPlaylistsMap()) as Map<String, Map>
      List<Map> records = entries.values().collect { Map entry ->
        [id: entry.id?.toString(), name: entry.name?.toString() ?: '', imageUrl: entry.imageUrl?.toString() ?: '']
      }.findAll { Map record -> record.id }
      records.sort { Map a, Map b -> a.name.toString().toLowerCase(Locale.ROOT) <=> b.name.toString().toLowerCase(Locale.ROOT) }
      return [ready: true, records: records]
    } catch(Exception e) {
      logDebug("Could not read the ${catalogType} catalog from ${player.getDeviceNetworkId()}: ${e.message}")
    }
  }
  Map snapshot = memoryMapCopy(CATALOG_SNAPSHOTS_MEMORY_KEY)[catalogType]
  if(snapshot?.records instanceof List) {
    return [ready: true, records: new ArrayList<Map>((List<Map>)snapshot.records)]
  }
  return [ready: false, records: []]
}

/** Everything the Presets child app renders: speakers, catalogs and each preset with its health. */
Map getPresetSnapshot() {
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  Map<String, String> playerNames = [:]
  getCurrentPlayerDevices().each { ChildDeviceWrapper player ->
    String id = player.getDataValue('id')?.toString()
    if(id) { playerNames[id] = player.getDataValue('name')?.toString() ?: player.label?.toString() ?: id }
  }
  Map favorites = presetCatalog('favorite')
  Map playlists = presetCatalog('playlist')
  List<Map> presets = []
  getPresetDevices().each { ChildDeviceWrapper device ->
    Map loaded = loadPresetConfig(device)
    Map config = loaded.valid == true ? (Map)loaded.config : null
    Map catalog = config?.sourceType == 'favorite' ? favorites : playlists
    String sourceStatus = 'invalid'
    String sourceName = null
    if(config != null) {
      Map record = ((List<Map>)catalog.records).find { Map candidate -> candidate.id?.toString() == config.sourceId?.toString() }
      sourceName = record?.name?.toString()
      sourceStatus = record != null ? 'present' : (catalog.ready == true ? 'missing' : 'unready')
    }
    List<String> missingPlayers = config != null ? presetPlayerIds(config).findAll { String id -> rinconMap[id] == null } : []
    presets << [dni: device.getDeviceNetworkId()?.toString(), deviceId: device.id?.toString(),
      label: device.getLabel()?.toString(), name: presetDeviceDisplayName(device),
      valid: config != null, errors: loaded.errors ?: [], config: config,
      sourceStatus: sourceStatus, sourceName: sourceName, missingPlayers: missingPlayers]
  }
  presets.sort { Map a, Map b -> a.name.toString().toLowerCase(Locale.ROOT) <=> b.name.toString().toLowerCase(Locale.ROOT) }
  return [players: playerNames, favorites: favorites, playlists: playlists, presets: presets]
}

/** Create or update a preset from the Presets child app. Returns [ok, errors, dni, deviceId, deleted]. */
Map savePreset(Map request) {
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  Map validated = validatePresetConfig(request ?: [:], rinconMap.keySet())
  List<String> errors = new ArrayList<String>((List<String>)validated.errors)
  Map config = (Map)validated.config
  if(errors.isEmpty()) {
    Map catalog = presetCatalog(config.sourceType.toString())
    Boolean known = ((List<Map>)catalog.records).any { Map record -> record.id?.toString() == config.sourceId.toString() }
    if(catalog.ready == true && !known) {
      errors.add("The selected ${config.sourceType} no longer exists. Choose another source.".toString())
    }
  }
  String dni = request?.dni?.toString()
  ChildDeviceWrapper device = null
  if(dni) {
    device = dni.contains(PRESET_DEVICE_DNI_MARKER) ? getChildDevice(dni) : null
    // A preset deleted by hand stays deleted; saving it never recreates it.
    if(device == null) { return [ok: false, deleted: true, errors: ['This preset no longer exists. Create a new preset instead.']] }
  }
  if(!errors.isEmpty()) { return [ok: false, errors: errors] }
  String name = config.name.toString()
  Boolean created = false
  if(device == null) {
    dni = "${app.id}${PRESET_DEVICE_DNI_MARKER}${UUID.randomUUID()}".toString()
    try {
      device = app.addChildDevice('dwinks', PRESET_DEVICE_TYPE, dni, [name: 'Sonos Preset', label: "${PRESET_LABEL_PREFIX}${name}".toString()])
      created = true
    } catch(UnknownDeviceTypeException e) {
      logError("Sonos Advanced Preset driver not found: ${e.message}")
      return [ok: false, errors: ['The Sonos Advanced Preset driver is not installed.']]
    }
  } else if(name != presetDeviceDisplayName(device)) {
    // A rename updates the existing device, so its identity and automation references are kept. A save that does
    // not change the name leaves any custom label alone.
    device.setLabel("${PRESET_LABEL_PREFIX}${name}".toString())
  }
  device.updateDataValue(PRESET_SCHEMA_DATA_KEY, PRESET_SCHEMA_VERSION.toString())
  device.updateDataValue(PRESET_CONFIG_DATA_KEY, JsonOutput.toJson(config))
  if(!created) { cancelPresetWork(dni, 'the preset was edited') }
  logInfo("${created ? 'Created' : 'Saved'} preset '${name}'")
  markPresetsPresent()
  scheduleEvaluatePresets(true)
  return [ok: true, dni: dni, deviceId: device.id?.toString()]
}

/** Delete only the preset device; playback and grouping are left alone. */
Map deletePreset(String dni) {
  ChildDeviceWrapper device = dni && dni.contains(PRESET_DEVICE_DNI_MARKER) ? getChildDevice(dni) : null
  if(device == null) { return [ok: false, errors: ['This preset no longer exists.']] }
  String name = presetDeviceDisplayName(device)
  cancelPresetWork(dni, 'the preset was deleted')
  try { app.deleteChildDevice(dni) }
  catch(Exception e) {
    logWarn("Could not delete preset '${name}': ${e.message}")
    return [ok: false, errors: ['The preset device could not be deleted.']]
  }
  withMemoryMap(PRESET_PLAYBACK_MEMORY_KEY) { Map<String, Map> records -> records.remove("requested:${dni}".toString()) }
  logInfo("Deleted preset '${name}'")
  return [ok: true]
}

// ---- Commands from the preset switches --------------------------------------
/**
 * Child entry point: the switch driver forwards on()/off() here. It checks the stamp and schedules the real work in
 * its own execution; it never touches a child device.
 */
Boolean presetCommandRequest(Map request) {
  checkCodeRevision()
  String dni = request?.presetDni?.toString()
  String command = request?.command?.toString()
  if(request?.channel != 'presetRequest' || !dni || !dni.contains(PRESET_DEVICE_DNI_MARKER) ||
      !(command in ['on', 'off']) || getChildDevice(dni) == null) {
    logDebug("Ignoring invalid preset request ${request?.command ?: 'unknown'} for ${dni ?: 'unknown'}")
    return false
  }
  if(!acceptSequence("${dni}:preset".toString(), request.epoch, request.sequence)) {
    logDebug("Dropping superseded preset ${command} (${request.requestId ?: 'unknown'}) for ${dni}")
    return true
  }
  runInMillis(1, 'processPresetCommand', [overwrite: false,
    data: [dni: dni, command: command, epoch: request.epoch, sequence: request.sequence, receivedAt: now(),
      arrival: PRESET_ARRIVAL_COUNTER.incrementAndGet().longValue()]])
  return true
}

void processPresetCommand(Map data) {
  String dni = data?.dni?.toString()
  if(!dni || !applySequence("${dni}:preset".toString(), data.epoch, data.sequence)) { return }
  if(getChildDevice(dni) == null) { return }
  if(data.command == 'on') { startPresetActivation(dni, data.receivedAt as Long, data.epoch, data.sequence, data.arrival as Long) }
  else if(data.command == 'off') { handlePresetOff(dni, data.epoch, data.sequence) }
}

// ---- Transient work ----------------------------------------------------------
Map<String, Map> presetWorkMap() { return appMemoryMap(PRESET_WORK_MEMORY_KEY) }

/** Copies of every preset's work, taken under the same work lock that guards every change to it. */
Map<String, Map> presetWorkSnapshot() {
  synchronized(appLock('work')) {
    Map<String, Map> copy = new LinkedHashMap<String, Map>()
    presetWorkMap().each { String dni, Map work -> copy[dni] = new LinkedHashMap(work) }
    return copy
  }
}

/** A copy of the preset's work when this token is still the current one, otherwise null. */
Map presetWorkCurrent(String dni, String token) {
  if(!dni || !token) { return null }
  synchronized(appLock('work')) {
    Map work = presetWorkMap()[dni]
    return work != null && work.token == token ? new LinkedHashMap(work) : null
  }
}

/** Move to a new phase only from one of the given phases; exactly one caller wins a contested step. */
Boolean claimPresetPhase(String dni, String token, List<String> from, String to, Map extra = [:]) {
  synchronized(appLock('work')) {
    Map work = presetWorkMap()[dni]
    if(work == null || work.token != token || !from.contains(work.phase)) { return false }
    work.phase = to
    work.putAll(extra)
    return true
  }
}

/** A preset's name for a log line; its device network ID once the device is gone. */
String presetLogName(String dni) {
  ChildDeviceWrapper device = getChildDevice(dni)
  return device != null ? presetDeviceDisplayName(device) : dni
}

/** Drop a preset's unfinished work and its pending topology assembly (edit, delete, supersession). */
void cancelPresetWork(String dni, String reason) {
  Boolean had = false
  synchronized(appLock('work')) {
    had = presetWorkMap().remove(dni) != null
    cancelPendingGroupAssemblies(dni, [], true)
  }
  if(had) { logInfo("Cancelled the activation of preset '${presetLogName(dni)}': ${reason}") }
}

void failPresetWork(String dni, String token, String name, String reason) {
  Boolean current = false
  synchronized(appLock('work')) {
    Map work = presetWorkMap()[dni]
    if(work != null && work.token == token) {
      presetWorkMap().remove(dni)
      current = true
      cancelPendingGroupAssemblies(dni, [], true)
    }
  }
  if(!current) { return }
  // No rollback: steps already sent to the speakers cannot be recalled.
  logWarn("Preset '${name}' was not completed: ${reason}")
  scheduleEvaluatePresets()
}

// ---- Activation --------------------------------------------------------------
Long presetCatalogWaitMillis(ChildDeviceWrapper coordinator) {
  try {
    Object value = coordinator?.getCatalogBrowseClaimTimeoutMillis()
    if(value instanceof Number) { return ((Number)value).longValue() }
  } catch(Exception ignored) { }
  return PRESET_CATALOG_WAIT_DEFAULT_MS
}

void startPresetActivation(String dni, Long requestedAt, Object epoch = null, Object sequence = null, Long arrival = null) {
  ChildDeviceWrapper device = getChildDevice(dni)
  if(device == null) { return }
  String name = presetDeviceDisplayName(device)
  Map loaded = loadPresetConfig(device)
  if(loaded.valid != true) {
    logWarn("Preset '${name}' was not activated: ${((List<String>)loaded.errors).join(' ')}")
    return
  }
  Map config = (Map)loaded.config
  List<String> playerIds = presetPlayerIds(config)
  Long catalogWait = presetCatalogWaitMillis(buildRinconMap()[config.coordinatorId?.toString()])
  String token = UUID.randomUUID().toString()
  Long startedAt = requestedAt ?: now()
  List<String> superseded = []
  Boolean stale = false
  synchronized(appLock('work')) {
    Map<String, Map> works = presetWorkMap()
    // The reads above ran outside the lock, so another command for this preset may have been applied since: this On
    // is then the older request and must not replace newer work or run after a newer Off.
    Map<String, Long> newest = (Map<String, Long>)appMemoryMap(PRESET_ARRIVAL_MEMORY_KEY)
    stale = !presetCommandIsLatest(dni, epoch, sequence) ||
        (arrival != null && playerIds.any { String id -> (newest[id] ?: 0L) > arrival })
    if(!stale) {
      if(arrival != null) { playerIds.each { String id -> newest[id] = arrival } }
      new ArrayList<String>(works.keySet()).each { String otherDni ->
        Map other = works[otherDni]
        // A newer On supersedes this preset's own earlier work and any overlapping preset's, queued Off included.
        if(otherDni == dni || !Collections.disjoint((List<String>)other.playerIds, playerIds)) {
          superseded.add(otherDni)
          works.remove(otherDni)
        }
      }
      works[dni] = [token: token, dni: dni, startedAt: startedAt, catalogDeadlineAt: startedAt + catalogWait,
        phase: 'preflight', queuedOff: false, playerIds: playerIds, catalogRequested: false, arrival: arrival]
      // Inside the lock: this is still the current work, so it cannot cancel a newer activation's grouping.
      cancelPendingGroupAssemblies(dni, playerIds, true)
    }
  }
  if(stale) {
    logDebug("Ignoring a superseded On for preset '${name}'")
    return
  }
  superseded.each { String otherDni -> if(otherDni != dni) { logInfo("Preset '${presetLogName(otherDni)}' was superseded by '${name}'") } }
  logInfo("Activating preset '${name}'")
  advancePresetActivation([dni: dni, token: token])
}

/** True when no newer command than this stamp has been applied to the preset (an unstamped command always is). */
Boolean presetCommandIsLatest(String dni, Object epochRaw, Object sequenceRaw) {
  Long epoch = sequenceNumber(epochRaw)
  Long sequence = sequenceNumber(sequenceRaw)
  if(epoch == null || sequence == null) { return true }
  synchronized(appLock('sequence')) {
    Map mark = appMemoryMap(SEQUENCE_APPLIED_MEMORY_KEY)["${dni}:preset".toString()]
    return mark == null || ((Long)mark.epoch == epoch && (Long)mark.sequence <= sequence)
  }
}

/** The reason a preset cannot run now (a missing or unreachable speaker), or null when every speaker is present. */
String presetPreflightFailure(Map config, Map<String, ChildDeviceWrapper> rinconMap) {
  List<String> ids = presetPlayerIds(config)
  List<String> noDevice = ids.findAll { String id -> rinconMap[id] == null }
  if(noDevice) { return "no Sonos Advanced Player device exists for ${noDevice.collect { String id -> getPlayerNameForRincon(id) }.join(', ')}" }
  Object stored = atomicState[ZGT_PAYLOAD_STATE_KEY]
  List<String> absent = absentGroupMembers(ids, config.coordinatorId?.toString(), stored instanceof Map ? (Map)stored : null)
  if(absent) {
    return "Sonos does not currently list ${absent.collect { String id -> describeSpeaker(id, rinconMap) }.join(', ')}. " +
        "Check that each speaker listed is powered on and connected to the network, then turn the preset on again."
  }
  return null
}

String readPresetSourceStatus(ChildDeviceWrapper coordinator, Map config) {
  try { return coordinator.getPresetSourceStatus(config.sourceType?.toString(), config.sourceId?.toString())?.toString() ?: 'unready' }
  catch(Exception e) { return 'unready' }
}

/** First step, and the catalog wait: runs again on every poll and when a catalog snapshot is delivered. */
void advancePresetActivation(Map data) {
  String dni = data?.dni?.toString()
  String token = data?.token?.toString()
  Map work = presetWorkCurrent(dni, token)
  if(work == null || !(work.phase in ['preflight', 'catalog'])) { return }
  ChildDeviceWrapper device = getChildDevice(dni)
  if(device == null) { cancelPresetWork(dni, 'its device was deleted'); return }
  Map loaded = loadPresetConfig(device)
  String name = presetDeviceDisplayName(device)
  if(loaded.valid != true) { failPresetWork(dni, token, name, ((List<String>)loaded.errors).join(' ')); return }
  Map config = (Map)loaded.config
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  String failure = presetPreflightFailure(config, rinconMap)
  if(failure) { failPresetWork(dni, token, name, failure); return }
  ChildDeviceWrapper coordinator = rinconMap[config.coordinatorId.toString()]
  String sourceStatus = readPresetSourceStatus(coordinator, config)
  if(sourceStatus == 'missing') {
    failPresetWork(dni, token, name, "its ${config.sourceType} (${config.sourceId}) no longer exists in Sonos; edit the preset and choose another source")
    return
  }
  if(sourceStatus != 'present') {
    // A poll and a catalog delivery can run together; the one that saw the catalog unloaded must not rewind the other.
    if(!claimPresetPhase(dni, token, ['preflight', 'catalog'], 'catalog', [catalogRequested: true])) { return }
    if(now() >= (work.catalogDeadlineAt as Long)) {
      failPresetWork(dni, token, name, "the Sonos ${config.sourceType == 'favorite' ? 'favorites' : 'playlists'} were not loaded within ${(((work.catalogDeadlineAt as Long) - (work.startedAt as Long)).intdiv(1000L))} seconds of the request")
      return
    }
    Boolean firstWait = work.catalogRequested != true
    if(firstWait) {
      try { coordinator.requestPresetCatalog(config.sourceType.toString()) }
      catch(Exception e) { logDebug("Could not request the ${config.sourceType} catalog: ${e.message}") }
    }
    Long untilDeadline = Math.max(1L, (work.catalogDeadlineAt as Long) - now())
    runInMillis(Math.min(PRESET_CATALOG_POLL_MS, untilDeadline), 'advancePresetActivation', [overwrite: false, data: [dni: dni, token: token]])
    return
  }
  List<String> volumeIds = presetVolumeIds(config)
  if(!claimPresetPhase(dni, token, ['preflight', 'catalog'], 'volumes', [volumesPending: volumeIds])) { return }
  Map match = presetMatchState(config, rinconMap)
  // A Stop this app just sent may not be reflected in the coordinator's transport attribute yet, so playing is not
  // trusted for a few seconds after it; the source is reloaded instead.
  Boolean recentlyStopped = presetRecentlyStopped(coordinator)
  if(match.topology == true && match.sourceLoaded == true && match.playing == true && !recentlyStopped) {
    // Already playing this preset: reapply the settings without reloading or interrupting playback.
    String problem = applyPresetSettings(config, rinconMap)
    if(problem) { failPresetWork(dni, token, name, problem); return }
    finishPresetActivation(dni, token)
    return
  }
  // Volumes come before grouping: a speaker left loud would be heard as soon as it joins a group that is playing.
  if(volumeIds.isEmpty()) { groupPresetSpeakers([dni: dni, token: token]); return }
  String problem = applyPresetVolumes(config, rinconMap, volumeIds, [presetDni: dni, token: token, attempt: 1])
  if(problem) { failPresetWork(dni, token, name, problem); return }
  runInMillis(PRESET_VOLUME_CONFIRM_MS, 'checkPresetVolumes', [overwrite: false, data: [dni: dni, token: token]])
}

/**
 * Child entry point: Sonos accepted a preset volume, or error says why not. The last speaker to confirm lets the
 * activation continue, in its own execution; errors are kept for the warning.
 */
void presetVolumeResult(Map result) {
  String dni = result?.presetDni?.toString()
  Boolean allConfirmed = false
  synchronized(appLock('work')) {
    Map work = dni ? presetWorkMap()[dni] : null
    if(work == null || work.token != result.token || work.phase != 'volumes') { return }
    if(result.error) {
      work.volumeErrors = (Map)(work.volumeErrors ?: [:]) + [("${result.playerId}:${result.attempt}".toString()): result.error.toString()]
      return
    }
    List<String> pending = (List<String>)work.volumesPending
    work.volumesPending = pending.findAll { String id -> id != result.playerId }
    allConfirmed = !pending.isEmpty() && ((List)work.volumesPending).isEmpty()
  }
  if(allConfirmed) { runInMillis(1, 'groupPresetSpeakers', [overwrite: false, data: [dni: dni, token: result.token]]) }
}

/** Repeat the volumes not confirmed in time, once; after that the preset ends without starting playback. */
void checkPresetVolumes(Map data) {
  String dni = data?.dni?.toString()
  String token = data?.token?.toString()
  Map work = presetWorkCurrent(dni, token)
  List<String> pending = work?.phase == 'volumes' ? (List<String>)work.volumesPending : []
  if(pending.isEmpty()) { return }
  ChildDeviceWrapper device = getChildDevice(dni)
  if(device == null) { cancelPresetWork(dni, 'its device was deleted'); return }
  Map config = (Map)loadPresetConfig(device).config
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  String name = presetDeviceDisplayName(device)
  if(data.repeated == true) {
    List<String> confirmed = presetVolumeIds(config).findAll { String id -> !pending.contains(id) }.collect { String id -> getPlayerNameForRincon(id) }
    failPresetWork(dni, token, name, ("playback was not started, because a speaker that has not confirmed its preset volume could play too loud. " +
        "${describeUnconfirmedVolumes(work, config, rinconMap, 2)} Confirmed: ${confirmed ? confirmed.join(', ') : 'none'}. " +
        "The speakers were not regrouped, and volumes already confirmed were kept. Check that each speaker listed is powered on and " +
        "connected to the network, then turn the preset on again.").toString())
    return
  }
  logWarn("Preset '${name}' is holding playback and sending the volume once more. ${describeUnconfirmedVolumes(work, config, rinconMap, 1)}")
  String problem = applyPresetVolumes(config, rinconMap, pending, [presetDni: dni, token: token, attempt: 2])
  if(problem) { failPresetWork(dni, token, name, problem); return }
  runInMillis(PRESET_VOLUME_CONFIRM_MS, 'checkPresetVolumes', [overwrite: false, data: [dni: dni, token: token, repeated: true]])
}

/** One sentence per speaker that has not confirmed: the volume wanted, its last known state, and why each attempt failed. */
String describeUnconfirmedVolumes(Map work, Map config, Map<String, ChildDeviceWrapper> rinconMap, Integer attempts) {
  Map errors = (Map)(work.volumeErrors ?: [:])
  return ((List<String>)work.volumesPending).collect { String id ->
    ChildDeviceWrapper player = rinconMap[id]
    Object volume = getGroupOperationChildValue(player, 'volume')
    String reasons = (1..attempts).collect { Integer attempt ->
      "attempt ${attempt}: ${errors["${id}:${attempt}".toString()] ?: "no answer within ${PRESET_VOLUME_CONFIRM_MS.intdiv(1000L)} seconds"}"
    }.join('; ')
    "${describeSpeaker(id, rinconMap)} did not confirm volume ${((Map)config.volumes)[id]}; " +
        "it last reported volume ${volume != null ? volume : 'unknown'}, ${getGroupOperationChildValue(player, 'mute') ?: 'mute unknown'} (${reasons})."
  }.join(' ')
}

/** Every configured volume is confirmed: group the speakers. */
void groupPresetSpeakers(Map data) {
  String dni = data?.dni?.toString()
  String token = data?.token?.toString()
  if(!claimPresetPhase(dni, token, ['volumes'], 'topology')) { return }
  Map work = presetWorkCurrent(dni, token)
  ChildDeviceWrapper device = getChildDevice(dni)
  if(device == null) { cancelPresetWork(dni, 'its device was deleted'); return }
  String name = presetDeviceDisplayName(device)
  String assembly = startPresetAssembly(device, token)
  if(assembly == 'failed') { failPresetWork(dni, token, name, presetGroupingFailure(device, work)); return }
  if(assembly == 'satisfied') { presetAfterTopology([dni: dni, token: token]) }
}

/**
 * Start the exact-topology assembly for a preset using the same machinery as an explicit group. Returns
 * 'satisfied' (already exact), 'pending' (finishes through presetAssemblyFinished) or 'failed'.
 */
String startPresetAssembly(ChildDeviceWrapper presetDevice, String token) {
  synchronized(appLock('work')) {
    String dni = presetDevice.getDeviceNetworkId()
    // A newer activation may have replaced this one since its phase was claimed; it must not cancel that one's grouping.
    if(presetWorkMap()[dni]?.token != token) { return 'superseded' }
    List<String> requiredIds = (List<String>)getDeviceDataExactTarget(presetDevice).requiredPlayerIds
    cancelPendingGroupAssemblies(dni, requiredIds)
    Map assembly = [token: UUID.randomUUID().toString(), presetToken: token, mode: GROUPING_MODE_EXPLICIT, startedAt: now(),
      requiredPlayerIds: requiredIds, absentPlayerIds: [], preservedPlayerIds: [], detachSentAt: [:], detachRequests: 0]
    Boolean waitingForDetach = advanceGroupAssembly(presetDevice, assembly, false)
    if(!waitingForDetach && !assembly.finalPlayerIds) {
      return groupAssemblyConfirmed(presetDevice, GROUPING_MODE_EXPLICIT, requiredIds) ? 'satisfied' : 'failed'
    }
    appMemoryMap(PENDING_GROUP_ASSEMBLIES_MEMORY_KEY)[dni] = assembly
    scheduleGroupAssemblyCheck(dni, assembly)
    return 'pending'
  }
}

/** Why the speakers of a preset are not grouped as configured, and what to check. */
String presetGroupingFailure(ChildDeviceWrapper presetDevice, Map work) {
  return ("playback was not started, because its speakers could not be grouped as configured. " +
      "${describeGroupingFailure(presetDevice, GROUPING_MODE_EXPLICIT, (work?.startedAt ?: 0L) as Long)} " +
      "Check that each speaker listed is powered on and connected to the network, then turn the preset on again.").toString()
}

/** The assembly ended (from a new execution): continue when its topology was confirmed, otherwise stop. */
void presetAssemblyFinished(Map data) {
  String dni = data?.dni?.toString()
  String token = data?.token?.toString()
  Map work = presetWorkCurrent(dni, token)
  if(work == null) { return }
  ChildDeviceWrapper device = getChildDevice(dni)
  if(device == null) { cancelPresetWork(dni, 'its device was deleted'); return }
  if(data.confirmed != true) {
    failPresetWork(dni, token, presetDeviceDisplayName(device), data.superseded == true
        ? 'playback was not started, because a newer grouping command for one of its speakers replaced it'
        : presetGroupingFailure(device, work))
    return
  }
  presetAfterTopology([dni: dni, token: token])
}

/** Volumes and topology are confirmed: verify the topology, then load the source with replace and autoplay. */
void presetAfterTopology(Map data) {
  String dni = data?.dni?.toString()
  String token = data?.token?.toString()
  Map work = presetWorkCurrent(dni, token)
  if(work == null) { return }
  ChildDeviceWrapper device = getChildDevice(dni)
  if(device == null) { cancelPresetWork(dni, 'its device was deleted'); return }
  String name = presetDeviceDisplayName(device)
  Map loaded = loadPresetConfig(device)
  if(loaded.valid != true) { failPresetWork(dni, token, name, ((List<String>)loaded.errors).join(' ')); return }
  Map config = (Map)loaded.config
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  String failure = presetPreflightFailure(config, rinconMap)
  if(failure) { failPresetWork(dni, token, name, failure); return }
  Map match = presetMatchState(config, rinconMap)
  if(match.topology != true) {
    failPresetWork(dni, token, name, presetGroupingFailure(device, work))
    return
  }
  ChildDeviceWrapper coordinator = rinconMap[config.coordinatorId.toString()]
  String sourceStatus = readPresetSourceStatus(coordinator, config)
  if(sourceStatus != 'present') {
    failPresetWork(dni, token, name, "its ${config.sourceType} is ${sourceStatus == 'missing' ? 'missing from Sonos' : 'not available yet'}")
    return
  }
  if(!claimPresetPhase(dni, token, ['topology'], 'loading')) { return }
  String repeatMode = config.repeatAll == true ? 'repeat all' : (config.repeatOne == true ? 'repeat one' : 'off')
  String shuffleMode = config.shuffle == true ? 'on' : 'off'
  String crossfadeMode = config.crossfade == true ? 'on' : 'off'
  try {
    if(config.sourceType == 'favorite') {
      coordinator.loadFavoriteFull(config.sourceId.toString(), repeatMode, 'replace', shuffleMode, 'true', crossfadeMode)
    } else {
      coordinator.loadPlaylistFull(config.sourceId.toString(), repeatMode, 'replace', shuffleMode, 'true', crossfadeMode)
    }
  } catch(Exception e) {
    failPresetWork(dni, token, name, "the ${config.sourceType} could not be started: ${e.message}")
    return
  }
  Long confirmBy = now() + GROUP_ASSEMBLY_DEADLINE_MS
  if(!claimPresetPhase(dni, token, ['loading'], 'confirming', [confirmBy: confirmBy])) { return }
  runInMillis(GROUP_ASSEMBLY_DEADLINE_MS, 'presetConfirmDeadline', [overwrite: false, data: [dni: dni, token: token]])
  scheduleEvaluatePresets()
}

/** The preset's speakers with a volume. A blank volume leaves that speaker's volume and mute alone; 0 counts. */
List<String> presetVolumeIds(Map config) {
  return presetPlayerIds(config).findAll { String id -> config.volumes instanceof Map && ((Map)config.volumes).containsKey(id) }
}

/**
 * Send the volumes of the given speakers, each unmuted once its volume is accepted. With confirm, each speaker reports
 * through presetVolumeResult whether Sonos accepted it. Returns a failure text or null; the first failure stops.
 */
String applyPresetVolumes(Map config, Map<String, ChildDeviceWrapper> rinconMap, List<String> ids, Map confirm = null) {
  Map volumes = (Map)config.volumes
  for(String id : ids) {
    ChildDeviceWrapper player = rinconMap[id]
    if(player == null) { return "speaker ${getPlayerNameForRincon(id)} is no longer available" }
    try {
      BigDecimal level = new BigDecimal(volumes[id].toString())
      // A muted speaker set to 0 stays muted: unmuting at 0 would let the AirPlay unmute fix restore its last volume.
      // Any other speaker is always unmuted: after a speaker restarts, Hubitat does not see a mute until its event
      // subscriptions are renewed, so the mute attribute cannot decide this.
      Boolean unmute = level > 0
      // Not setLevel: a grouped player's setLevel is staggered, so playback could start at the old volume.
      player.setPresetLevel(level, unmute, confirm != null ? confirm + [playerId: id] : null)
    } catch(Exception e) {
      return "the volume of ${getPlayerNameForRincon(id)} could not be set: ${e.message}"
    }
  }
  return null
}

/** Reapply the volumes and play modes of a preset that is already playing. Returns a failure text or null. */
String applyPresetSettings(Map config, Map<String, ChildDeviceWrapper> rinconMap) {
  String problem = applyPresetVolumes(config, rinconMap, presetVolumeIds(config))
  if(problem) { return problem }
  ChildDeviceWrapper coordinator = rinconMap[config.coordinatorId.toString()]
  try {
    coordinator.setRepeatMode(config.repeatAll == true ? 'repeat all' : (config.repeatOne == true ? 'repeat one' : 'off'))
    coordinator.setShuffle(config.shuffle == true ? 'on' : 'off')
    coordinator.setCrossfade(config.crossfade == true ? 'on' : 'off')
  } catch(Exception e) {
    return "the play modes could not be applied: ${e.message}"
  }
  return null
}

/** Playback was not observed in time: discard the work and any queued Off. */
void presetConfirmDeadline(Map data) {
  String dni = data?.dni?.toString()
  String token = data?.token?.toString()
  Map work = presetWorkCurrent(dni, token)
  if(work == null || work.phase != 'confirming') { return }
  ChildDeviceWrapper device = getChildDevice(dni)
  if(device == null) { cancelPresetWork(dni, 'its device was deleted'); return }
  failPresetWork(dni, token, presetDeviceDisplayName(device), presetPlaybackFailure(device, work))
}

/** What was still missing when the time to start playback ran out. */
String presetPlaybackFailure(ChildDeviceWrapper presetDevice, Map work) {
  Map config = (Map)loadPresetConfig(presetDevice).config
  if(config == null) { return 'its stored configuration can no longer be read' }
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  Map match = presetMatchState(config, rinconMap)
  String coordinatorId = config.coordinatorId.toString()
  String coordinator = describeSpeaker(coordinatorId, rinconMap)
  List<String> problems = []
  if(match.topology != true) { problems << describeGroupingFailure(presetDevice, GROUPING_MODE_EXPLICIT, (work?.startedAt ?: 0L) as Long) }
  if(match.sourceLoaded != true) { problems << "${coordinator} has not reported the preset's ${config.sourceType} (${config.sourceId}) as its source.".toString() }
  if(match.playing != true) {
    problems << "${coordinator} reports '${getGroupOperationChildValue(rinconMap[coordinatorId], 'transportStatus') ?: 'unknown'}' instead of playing.".toString()
  }
  return ("the ${config.sourceType} was sent to ${coordinator}, but it was not playing as configured within ${GROUP_ASSEMBLY_DEADLINE_MS.intdiv(1000L)} seconds. " +
      "${problems.join(' ')}").trim().toString()
}

/** The preset is observed playing (or was already): end the work and run a queued Off, rechecking the match. */
void finishPresetActivation(String dni, String token) {
  Boolean queuedOff = false
  Boolean current = false
  synchronized(appLock('work')) {
    Map work = presetWorkMap()[dni]
    if(work != null && work.token == token) {
      queuedOff = work.queuedOff == true
      presetWorkMap().remove(dni)
      current = true
    }
  }
  if(!current) { return }
  ChildDeviceWrapper device = getChildDevice(dni)
  if(device == null) { return }
  logInfo("Preset '${presetDeviceDisplayName(device)}' is active")
  scheduleEvaluatePresets()
  if(queuedOff) { stopPresetIfActive(dni, device) }
}

// ---- Off ---------------------------------------------------------------------
/**
 * Before the speakers are grouped, Off cancels the activation; volumes already sent are kept. From grouping on it is
 * queued until playback is observed. Without an activation it stops the preset if it is active.
 */
void handlePresetOff(String dni, Object epoch = null, Object sequence = null) {
  ChildDeviceWrapper device = getChildDevice(dni)
  if(device == null) { return }
  Boolean queued = false
  Boolean cancelled = false
  Boolean stale = false
  synchronized(appLock('work')) {
    // A newer command for this preset may have been applied since this Off passed its sequence check; it must
    // not queue itself onto that command's work.
    stale = !presetCommandIsLatest(dni, epoch, sequence)
    Map work = stale ? null : presetWorkMap()[dni]
    if(work?.phase in PRESET_UNGROUPED_PHASES) { presetWorkMap().remove(dni); cancelled = true }
    else if(work != null) { work.queuedOff = true; queued = true }
  }
  if(stale) { logDebug("Ignoring a superseded Off for preset '${presetDeviceDisplayName(device)}'"); return }
  if(queued) {
    logInfo("Preset '${presetDeviceDisplayName(device)}' is still activating; Off is queued until its playback is observed")
    return
  }
  if(cancelled) { logInfo("Preset '${presetDeviceDisplayName(device)}' was turned off before its speakers were grouped; its activation was cancelled") }
  // Also after a cancelled activation: On may have been repeated while the preset was already playing.
  stopPresetIfActive(dni, device)
}

/** Stop the coordinator only when the preset matches exactly right now. */
void stopPresetIfActive(String dni, ChildDeviceWrapper device) {
  String name = presetDeviceDisplayName(device)
  Map loaded = loadPresetConfig(device)
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  Map match = loaded.valid == true ? presetMatchState((Map)loaded.config, rinconMap) : [on: false]
  if(match.on != true) {
    logInfo("Preset '${name}' is not active; nothing to stop")
    return
  }
  ChildDeviceWrapper coordinator = rinconMap[((Map)loaded.config).coordinatorId.toString()]
  try {
    String coordinatorDni = coordinator.getDeviceNetworkId()?.toString()
    withMemoryMap(PRESET_PLAYBACK_MEMORY_KEY) { Map<String, Map> records -> records["stopped:${coordinatorDni}".toString()] = [at: now()] }
    coordinator.stop()
    logInfo("Stopped preset '${name}'")
  } catch(Exception e) {
    logWarn("Could not stop preset '${name}': ${e.message}")
  }
}

// ---- Live state --------------------------------------------------------------
/** Exact coordinator, exact members (a lone coordinator is standalone), source loaded and playing. */
Map presetMatchState(Map config, Map<String, ChildDeviceWrapper> rinconMap) {
  String coordinatorId = config.coordinatorId?.toString()
  ChildDeviceWrapper coordinator = coordinatorId ? rinconMap[coordinatorId] : null
  if(coordinator == null) { return [topology: false, sourceLoaded: false, playing: false, playbackKnown: true, on: false] }
  List<String> expected = normalizeGroupPlayerIds([coordinatorId] + presetIdList(config.followerIds))
  Boolean topology = isSonosCoordinator(coordinator) &&
      normalizeGroupPlayerIds(getGroupOperationChildValue(coordinator, 'groupPlayerIds')) == expected
  Map record = (Map)withMemoryMap(PRESET_PLAYBACK_MEMORY_KEY) { Map<String, Map> records ->
    records[coordinator.getDeviceNetworkId()?.toString()] as Map
  }
  Boolean playbackKnown = record != null
  List<String> ids = presetIdList(record?.get(config.sourceType == 'favorite' ? 'presetFavoriteIds' : 'presetPlaylistIds'))
  Boolean sourceLoaded = ids.contains(config.sourceId?.toString())
  Boolean playing = getGroupOperationChildValue(coordinator, 'transportStatus')?.toString()?.toLowerCase(Locale.ROOT) == 'playing'
  return [topology: topology, sourceLoaded: sourceLoaded, playing: playing, playbackKnown: playbackKnown,
    on: topology && sourceLoaded && playing]
}

/**
 * Take the typed favorite/playlist match IDs out of a coordinator's AVT events and keep them in app memory. They are
 * internal data for the preset switches, so they never reach a child as an attribute or event. Returns the events
 * that remain to be published.
 */
List<Map> capturePresetMatchEvents(String coordinatorDni, List<Map> events) {
  List<Map> matches = events.findAll { Map event -> PRESET_MATCH_EVENT_NAMES.contains(event?.name?.toString()) }
  Boolean transportChanged = events.any { Map event -> event?.name?.toString() in ['status', 'transportStatus'] }
  if(matches.isEmpty()) {
    if(transportChanged) { scheduleEvaluatePresets() }
    return events
  }
  withMemoryMap(PRESET_PLAYBACK_MEMORY_KEY) { Map<String, Map> records ->
    Map record = records[coordinatorDni] instanceof Map ? new LinkedHashMap((Map)records[coordinatorDni]) : new LinkedHashMap()
    matches.each { Map event -> record[event.name.toString()] = presetIdList(event.value) }
    records[coordinatorDni] = record
  }
  scheduleEvaluatePresets()
  return events.findAll { Map event -> !PRESET_MATCH_EVENT_NAMES.contains(event?.name?.toString()) }
}

/**
 * Latest-wins and debounced: the evaluation reads current state, so one pending job covers every trigger. Once an
 * evaluation has found no presets, playback and topology triggers schedule nothing, so a hub without presets writes no
 * job per playback change. A save and configure() pass force and always schedule one.
 */
void scheduleEvaluatePresets(Boolean force = false) {
  if(!force && appMemory().get(PRESETS_PRESENT_MEMORY_KEY) == false) { return }
  runInMillis(PRESET_EVALUATE_DELAY_MS, 'evaluatePresetSwitches', [overwrite: true])
}

/** A preset was saved: it exists, whatever an evaluation that read the device list earlier concludes. */
void markPresetsPresent() {
  synchronized(appLock(PRESETS_PRESENT_MEMORY_KEY)) {
    ConcurrentHashMap<String, Object> memory = appMemory()
    Long saves = memory.get(PRESET_SAVES_MEMORY_KEY) instanceof Number ? ((Number)memory.get(PRESET_SAVES_MEMORY_KEY)).longValue() : 0L
    memory.put(PRESET_SAVES_MEMORY_KEY, saves + 1L)
    memory.put(PRESETS_PRESENT_MEMORY_KEY, true)
  }
}

/** Record whether presets exist, unless a save happened after the device list was read (savesBefore). */
void recordPresetsPresent(Object savesBefore, Boolean present) {
  synchronized(appLock(PRESETS_PRESENT_MEMORY_KEY)) {
    ConcurrentHashMap<String, Object> memory = appMemory()
    if(memory.get(PRESET_SAVES_MEMORY_KEY) == savesBefore) { memory.put(PRESETS_PRESENT_MEMORY_KEY, present) }
  }
}

/** Publish each preset's switch from live state, and complete activations whose playback is now observed. */
void evaluatePresetSwitches() {
  Object savesBefore = appMemory().get(PRESET_SAVES_MEMORY_KEY)
  List<ChildDeviceWrapper> devices = getPresetDevices()
  recordPresetsPresent(savesBefore, !devices.isEmpty())
  if(devices.isEmpty()) { return }
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  Map<String, Map> works = presetWorkSnapshot()
  List<Map> confirmed = []
  devices.each { ChildDeviceWrapper device ->
    String dni = device.getDeviceNetworkId()?.toString()
    Map loaded = loadPresetConfig(device)
    Boolean on = false
    if(loaded.valid == true) {
      Map config = (Map)loaded.config
      Map match = presetMatchState(config, rinconMap)
      on = match.on == true
      if(match.playbackKnown != true) { requestPresetPlaybackSnapshot(rinconMap[config.coordinatorId?.toString()]) }
      Map work = works[dni]
      if(on && work != null && work.phase == 'confirming') { confirmed << work }
    }
    sendChildEventIfChanged(device, 'switch', on ? 'on' : 'off')
  }
  confirmed.each { Map work -> finishPresetActivation(work.dni.toString(), work.token.toString()) }
}

/** True when a preset Stop was sent to this coordinator within the last PRESET_STOP_TRUST_MS. */
Boolean presetRecentlyStopped(ChildDeviceWrapper coordinator) {
  String dni = coordinator?.getDeviceNetworkId()?.toString()
  if(!dni) { return false }
  return (Boolean)withMemoryMap(PRESET_PLAYBACK_MEMORY_KEY) { Map<String, Map> records ->
    Map mark = records["stopped:${dni}".toString()]
    return mark != null && now() - (mark.at as Long) < PRESET_STOP_TRUST_MS
  }
}

/** After an app restart the coordinator's last AVT is unknown: ask for it once a minute at most. */
void requestPresetPlaybackSnapshot(ChildDeviceWrapper coordinator) {
  String dni = coordinator?.getDeviceNetworkId()?.toString()
  if(!dni) { return }
  Boolean due = (Boolean)withMemoryMap(PRESET_PLAYBACK_MEMORY_KEY) { Map<String, Map> records ->
    Map mark = records["requested:${dni}".toString()]
    if(mark != null && now() - (mark.at as Long) < 60000L) { return false }
    records["requested:${dni}".toString()] = [at: now()]
    return true
  }
  if(due) { runInMillis(1, 'requestAvtSnapshotCallback', [overwrite: false, data: [dni: dni]]) }
}

/** A catalog snapshot was delivered: resume activations waiting for it (each revalidates its own token). */
void resumePresetCatalogWaiters() {
  // Only the player that browsed rematches itself, so the other preset coordinators match against the new catalog here.
  Map<String, ChildDeviceWrapper> rinconMap = buildRinconMap()
  getPresetDevices().collect { ChildDeviceWrapper device -> ((Map)loadPresetConfig(device).config)?.coordinatorId?.toString() }.unique().each { String id ->
    try { rinconMap[id]?.rematchLatestUpnpPlaybackSnapshot() }
    catch(Exception e) { logDebug("Could not rematch ${id} against the new catalog: ${e.message}") }
  }
  presetWorkSnapshot().each { String dni, Map work ->
    if(work.phase == 'catalog') {
      runInMillis(1, 'advancePresetActivation', [overwrite: false, data: [dni: dni, token: work.token]])
    }
  }
  scheduleEvaluatePresets()
}
