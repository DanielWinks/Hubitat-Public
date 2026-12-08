// =============================================================================
// MORNING ANNOUNCEMENT APP
// =============================================================================
// Author: Daniel Winks
// Description: Generates personalized morning announcements by combining
//              weather reports, weather alerts, and calendar events, then
//              using the OpenRouter AI API to create natural, engaging
//              announcements.
//
// Features:
//   - Device-based inputs (weather, alerts, up to 6 calendars with context)
//   - Direct OpenRouter API integration (multi-stage chain or single pass)
//   - Scheduled generation (configurable time)
//   - Manual generation button
//   - HTTP webhook endpoint for external triggering
//   - Global variable storage for Rule Machine access
//   - File Manager memory so already-announced events get shorter reminders
//   - Optional OpenRouter text-to-speech, saved as an MP3 speakers can play
//   - HTTP endpoint to retrieve latest announcement
//   - Standalone: no external library #include required
// =============================================================================

//
//  MIT License
//  Copyright 2026 Daniel Winks (daniel.winks@gmail.com)
//
//  Permission is hereby granted, free of charge, to any person obtaining a copy
//  of this software and associated documentation files (the "Software"), to deal
//  in the Software without restriction, including without limitation the rights
//  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
//  copies of the Software, and to permit persons to whom the Software is
//  furnished to do so, subject to the following conditions:
//
//  The above copyright notice and this permission notice shall be included in all
//  copies or substantial portions of the Software.
//
//  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
//  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
//  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
//  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
//  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
//  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
//  SOFTWARE.
//

// This app is fully standalone - it intentionally does NOT #include any library.
// The small slice of helpers it needs (logging, lifecycle hooks, and OAuth token
// creation) are inlined at the bottom of this file. Everything
// else it calls (runIn, schedule, setGlobalVar, render, createAccessToken, now)
// is a Hubitat platform built-in.

// Import required classes. groovy.transform.Field must be imported explicitly
// here because, without a library #include, nothing else provides it and
// @Field static final would otherwise fail to parse on the hub.
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.CompileStatic
import groovy.transform.Field
import com.hubitat.app.DeviceWrapper
import java.text.SimpleDateFormat
import java.util.Calendar

// =============================================================================
// GLOBAL CONSTANTS
// =============================================================================

@Field static final String OPENROUTER_API_URL = 'https://openrouter.ai/api/v1/chat/completions'

// Curated models suited to short, factual, spoken text. Any other model can be
// used via the free-text "Custom Model Slug" override input.
@Field static final Map OPENROUTER_MODELS = [
  'anthropic/claude-haiku-5.5': 'Anthropic Claude Haiku 5.5 (Recommended: fast, natural, very low cost)',
  'openai/gpt-6-luna': 'OpenAI GPT-6 Luna (Fast, very low cost)',
  'deepseek/deepseek-v4.1-flash': 'DeepSeek V4.1 Flash (Cheapest)',
  'google/gemini-3.8-flash': 'Google Gemini 3.8 Flash (Balanced)',
  'anthropic/claude-sonnet-5.5': 'Anthropic Claude Sonnet 5.5 (Premium prose)',
  'openai/gpt-6.2-sol': 'OpenAI GPT-6.2 Sol (Premium)'
]

@Field static final String DEFAULT_OPENROUTER_MODEL = 'anthropic/claude-haiku-5.5'

@Field static final String OPENROUTER_SPEECH_URL = 'https://openrouter.ai/api/v1/audio/speech'

// Grok Voice has no zero-data-retention provider, so accounts that require ZDR
// get a 404 for it.
@Field static final Map TTS_MODELS = [
  'microsoft/mai-voice-2.1': 'Microsoft MAI-Voice-2.1 (Recommended)',
  'elevenlabs/eleven-v4-turbo': 'ElevenLabs v4 Turbo',
  'elevenlabs/eleven-v4': 'ElevenLabs v4 (most expressive, highest cost)',
  'x-ai/grok-voice-tts-1.0': 'xAI Grok Voice (not available if your account requires zero data retention)'
]
@Field static final String DEFAULT_TTS_MODEL = 'microsoft/mai-voice-2.1'

@Field static final List<String> ELEVENLABS_VOICES = ['sarah', 'george', 'adam', 'alice', 'bella', 'bill',
  'brian', 'callum', 'charlie', 'chris', 'daniel', 'eric', 'harry', 'jessica', 'laura', 'liam', 'lily',
  'matilda', 'river', 'roger', 'will']
// The first voice of each list is that model's default. Models not listed here
// are ElevenLabs. (The hub does not allow one @Field to refer to another.)
@Field static final Map<String, List<String>> TTS_VOICES = [
  'microsoft/mai-voice-2.1': [
    'en-US-Harper:MAI-Voice-2.1', 'en-US-Ethan:MAI-Voice-2.1', 'en-US-Grant:MAI-Voice-2.1',
    'en-US-Iris:MAI-Voice-2.1', 'en-US-Jasper:MAI-Voice-2.1', 'en-US-Olivia:MAI-Voice-2.1',
    'en-US-Sage:MAI-Voice-2.1', 'en-GB-Emily:MAI-Voice-2.1', 'en-GB-Harry:MAI-Voice-2.1',
    'en-AU-Isla:MAI-Voice-2.1', 'en-IN-Dhruv:MAI-Voice-2.1', 'en-IN-Priya:MAI-Voice-2.1'
  ],
  'x-ai/grok-voice-tts-1.0': ['eve', 'ara', 'rex', 'sal', 'leo']
]
// Anything smaller than this is not a spoken announcement.
@Field static final Integer MIN_AUDIO_BYTES = 1000

@Field static final Map AI_MODES = [
  'off': 'Off (use plain concatenated text)',
  'singlePass': 'Single Pass (one combined OpenRouter call)',
  'multiStage': 'Multi-Stage Chain (recommended: weather, one pass per calendar, then weave)'
]

@Field static final Map LOG_LEVELS = [
  'trace': 'Trace', 'debug': 'Debug', 'info': 'Info', 'warn': 'Warn', 'error': 'Error', 'off': 'Off'
]
@Field static final List<String> LOG_LEVEL_ORDER = ['trace', 'debug', 'info', 'warn', 'error', 'off']

@Field static final Integer MAX_CALENDARS = 6
@Field static final Integer DEFAULT_CALENDAR_LOOK_AHEAD_DAYS = 7
// A timed event that started longer ago than this is no longer worth announcing.
@Field static final Long STARTED_EVENT_GRACE_MILLIS = 3600000L

@Field static final Integer MEMORY_RETENTION_DAYS = 30
// Events this close (today, tomorrow) are always announced in full.
@Field static final Integer ALWAYS_FULL_WITHIN_DAYS = 1

@Field static final List<String> PROMPT_SETTING_NAMES =
  ['weatherStagePrompt', 'calendarStagePrompt', 'weaverStagePrompt', 'customInstructions']

// "length:hashCode" (whitespace removed) of every built-in prompt shipped before
// the current ones. Preference inputs save their defaultValue, so a saved copy of
// an old default must be recognized or it would override the new default forever.
// When a default prompt changes, add the outgoing prompt's fingerprint here.
@Field static final List<String> LEGACY_PROMPT_FINGERPRINTS = [
  '604:1143201602',
  '994:2046995033',
  '1187:-1880490113', '865:-1725532168',
  '2402:-1146514007', '2123:1609748948', '2129:129625146', '1871:-1176283947',
  '1120:-11287086', '949:940436757', '446:1440252575'
]

@Field static final String DEFAULT_WEATHER_PROMPT = '''You write the weather part of a short morning announcement that is read aloud in a home.

The user message gives the ANNOUNCEMENT TIME, optionally WEATHER ALERTS, and a WEATHER FORECAST made of named periods.

What to cover:
- Only the time that is still ahead: the rest of today, then tonight. Ignore any period that has ended or is about to end at the announcement time, such as an "Overnight" period in the morning.
- Order: any active alert first (what, when, what to do); then today's sky and high; then rain, snow or ice and when to expect it; then tonight in one brief clause.
- Mention wind only when it affects plans (about 20 miles per hour or more, or strong gusts). Skip wind direction.
- Add at most one practical tip, and only when the forecast calls for it (umbrella, heavy coat, extra drive time).
- Never invent details that are not in the input.

Write for text-to-speech: "46 degrees", "8 AM", "miles per hour", "National Weather Service".

Return only the weather text: 2 to 3 sentences, more only for an active alert. No greeting, no date, no calendar items, no headings, no markdown.'''

@Field static final String DEFAULT_CALENDAR_PROMPT = '''You write the part of a morning announcement that covers ONE calendar. The announcement is read aloud in a home.

The user message gives TODAY IS, the CALENDAR NAME, ABOUT THIS CALENDAR, and its EVENTS.

How to write it:
- Use ABOUT THIS CALENDAR to understand who or what the events concern, how to phrase them and which ones matter. Follow any instructions it contains.
- Each event line already starts with its correct day phrase ("today", "tomorrow", "this Friday"). Keep that phrase. Never recalculate or change a day, date or time.
- Lead with today, then tomorrow, then mention later items briefly. Group items that share a day.
- Items under ALREADY ANNOUNCED were covered on an earlier morning. Remind about them briefly, in one short sentence, keeping each one's day. Never leave them out.
- Turn event titles into natural speech and expand obvious shorthand, without adding details that are not there.
- Where it helps, say what needs doing (for a trash pickup tomorrow: put the bins out tonight).
- Say times naturally: "2 PM", "8:30 AM".

Return only the sentences for this calendar. No greeting, weather, closing, headings or markdown. Mention the calendar name only if it helps the listener.'''

@Field static final String DEFAULT_WEAVER_PROMPT = '''You turn prepared segments into one morning announcement that is read aloud in a home.

The user message gives TODAY IS, optionally a WEATHER SEGMENT, and zero or more CALENDAR SEGMENTs.

How to write it:
- Open with one short greeting that gives the day and date from TODAY IS, with the date spoken naturally ("December eighth"). TODAY IS is the only source for the weekday; never work it out yourself.
- Then the weather (alerts first), then the calendar items ordered today, tomorrow, later. Merge the calendar segments so each day is introduced once and nothing is said twice.
- Keep every fact, number, day, time and name unchanged. Add no new facts or advice.
- Keep brief reminders brief; do not expand them.
- Sound like a person talking: short sentences and plain transitions. No radio-host filler, jokes or inspirational quotes.
- End with a sign-off of no more than one short sentence.
- Keep it under 220 words and never pad. A quiet day should be short.
- If a segment is missing, leave that topic out without remarking on it.

Return only the announcement text, with no headings, lists or markdown.'''

@Field static final String DEFAULT_SINGLE_PASS_PROMPT = '''You write a morning announcement that is read aloud in a home.

The user message gives today's date, the ANNOUNCEMENT TIME, and any of WEATHER ALERTS, WEATHER FORECAST and one block per CALENDAR (its name, ABOUT THIS CALENDAR, and EVENTS).

Structure:
1. One short greeting with the day and date from the "Today is" line, with the date spoken naturally. Never work out the weekday yourself.
2. Any active weather alert first (what, when, what to do).
3. Weather for the time still ahead: the rest of today, then tonight in one brief clause. Ignore periods that have ended or are about to end, such as "Overnight" in the morning. Mention wind only if it affects plans. At most one practical tip.
4. Calendar items ordered today, tomorrow, later. Use ABOUT THIS CALENDAR to decide how to phrase them and what matters, and follow any instructions it contains. Each event line already starts with its correct day phrase; keep it and never recalculate days, dates or times. Items under ALREADY ANNOUNCED were covered on an earlier morning: remind about them in one short sentence, and never leave them out.
5. A sign-off of no more than one short sentence.

Style: short, natural spoken sentences; "46 degrees", "8 AM", "miles per hour". No filler, no invented details, no section names. Under 220 words. Leave out missing topics without remarking on them.

Return only the announcement text, with no headings, lists or markdown.'''

/**
 * definition() - Defines app metadata for Hubitat
 */
definition(
  name: 'Morning Announcement',
  namespace: 'dwinks',
  author: 'Daniel Winks',
  description: 'Generate personalized morning announcements from weather, alerts, and calendar events using the OpenRouter AI API',
  category: 'Utility',
  iconUrl: '',
  iconX2Url: '',
  iconX3Url: '',
  singleThreaded: false,
  oauth: true,
  importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Apps/MorningAnnouncement.groovy'
)

// =============================================================================
// PREFERENCES / CONFIGURATION UI
// =============================================================================

preferences {
  page(name: 'mainPage')
  page(name: 'generateNowPage')
}

Map mainPage() {
  migrateSettings()
  state.remove('generationPageEntered')
  state.remove('generationInProgress')
  dynamicPage(name: 'mainPage', title: 'Morning Announcement Configuration', install: true, uninstall: true) {
    section('<b>Input Devices</b>') {
      paragraph 'Select devices and their attributes that contain the information for your morning announcement.'

      input 'weatherReportDevice', 'capability.sensor', title: '<b>Weather Report Device</b>', required: false, multiple: false

      input 'weatherAlertsDevice', 'capability.sensor', title: '<b>Weather Alerts Device</b>', required: false, multiple: false
    }

    section('<b>Calendars</b>') {
      paragraph '<small>Select <b>iCal Events</b> devices and describe what each calendar holds, so the AI can decide how to phrase its entries. Each device only supplies events inside its own <b>Event Look-Ahead Window</b>.</small>'
      input 'calendarCount', 'number', title: '<b>Number of Calendars</b> (1-6)', required: false, defaultValue: 1, range: '1..6', submitOnChange: true
      for (int i = 1; i <= resolveCalendarCount(); i++) {
        input calendarDeviceSettingName(i), 'capability.sensor', title: "<b>Calendar ${i} Device</b>", required: false, multiple: false
        input "calendarContext${i}".toString(), 'textarea', title: "What is on calendar ${i}?", required: false, rows: 3,
          description: 'e.g. "Trash and recycling pickup days. Remind us the night before."'
      }
      input 'calendarLookAheadDays', 'number', title: 'Look-Ahead Days (0 = today only)', required: false, defaultValue: DEFAULT_CALENDAR_LOOK_AHEAD_DAYS, range: '0..31'
    }

    section('<b>AI Enhancement Mode</b>') {
      input 'aiMode', 'enum',
        title: 'AI Mode',
        options: AI_MODES,
        required: true,
        defaultValue: 'multiStage',
        submitOnChange: true,
        description: 'How (or whether) to use OpenRouter to enhance the announcement.'
      paragraph '''<small><b>Multi-Stage Chain</b> (recommended): focused OpenRouter calls — one for weather, one for each calendar with upcoming events, and one to weave them together.<br><br><b>Single Pass</b>: sends one combined prompt directly to OpenRouter in a single call (cheaper, fewer requests).<br><br><b>Off</b>: returns plain concatenated text with no AI enhancement.<br><br>Both AI modes require an OpenRouter API key configured below.</small>'''
    }

    // Shared OpenRouter configuration - required by both AI modes and by speech.
    if (settings.aiMode == 'multiStage' || settings.aiMode == 'singlePass' || settings.enableSpeech) {
      section('<b>OpenRouter API Configuration</b>') {
        paragraph 'Get your API key from: <a href="https://openrouter.ai/keys" target="_blank">OpenRouter Keys</a>'
        input 'openRouterApiKey', 'text',
          title: 'OpenRouter API Key',
          required: true,
          description: 'API key used directly by this app (sent as an Authorization Bearer token).'
        input 'openRouterModel', 'enum',
          title: 'Model',
          options: OPENROUTER_MODELS,
          required: true,
          defaultValue: DEFAULT_OPENROUTER_MODEL
        input 'openRouterCustomModel', 'text',
          title: 'Custom Model Slug (optional override)',
          required: false,
          description: 'Type any OpenRouter model slug to override the dropdown above, e.g. x-ai/grok-4.7. Leave blank to use the dropdown selection.'
        input 'temperature', 'decimal',
          title: 'Temperature (0.0-1.0)',
          required: false,
          defaultValue: 0.6,
          range: '0.0..1.0',
          description: 'Used only by models that accept it (e.g. DeepSeek, Gemini). Controls randomness in the AI output. 0.0 = deterministic/factual, 0.5 = balanced, 1.0 = most creative/varied. 0.6 is a good balance for announcements.'
      }
    }

    if (settings.aiMode == 'multiStage') {
      section('<b>Multi-Stage Tuning</b>') {
        input 'maxTokensPerStage', 'number',
          title: 'Max Tokens per Stage',
          required: false,
          defaultValue: 800,
          range: '100..4096',
          description: 'Token cap for each individual stage call (weather, each calendar, weaver).'
        input 'stageDelaySeconds', 'number',
          title: 'Delay Between Stages & Retries (seconds)',
          required: false,
          defaultValue: 7,
          range: '0..60',
          description: 'Spacing between OpenRouter calls, also applied before a retry. Helps stay under per-model rate limits. The default is comfortable for paid models; increase it if you select a rate-limited :free model.'

        Map timing = computeGenerationTime()
        paragraph("<b>Estimated Generation Time</b><br>" +
          "<b>Typical:</b> ~${timing.typical} seconds (no retries, fast API responses)<br>" +
          "<b>Maximum:</b> ~${timing.maxFormatted} if every stage must retry AND every call hits the 30s HTTP timeout (worst case; unlikely to ever occur).<br>" +
          "<small>Max = ${timing.maxCalls} calls × 30s timeout + ${timing.maxGaps} gaps × ${timing.delay}s delay = ${timing.maxSeconds}s, with ${timing.stages} stages that each run at most twice.</small>")
      }

      section('<b>Stage Prompts</b> (Multi-Stage Chain)') {
        paragraph 'Each stage has a focused prompt. Defaults are tuned for spoken announcements.'
        input 'weatherStagePrompt', 'textarea',
          title: 'Stage A: Weather Prompt',
          required: false,
          rows: 15,
          defaultValue: DEFAULT_WEATHER_PROMPT
        input 'calendarStagePrompt', 'textarea',
          title: 'Stage B: Calendar Prompt (runs once per calendar)',
          required: false,
          rows: 15,
          defaultValue: DEFAULT_CALENDAR_PROMPT
        input 'weaverStagePrompt', 'textarea',
          title: 'Stage C: Weaver Prompt',
          required: false,
          rows: 15,
          defaultValue: DEFAULT_WEAVER_PROMPT
        input 'resetPrompts', 'button', title: 'Reset prompts to defaults'
      }
    }

    if (settings.aiMode == 'singlePass') {
      section('<b>Single Pass Configuration</b>') {
        input 'maxTokens', 'number', title: 'Max Tokens for AI Response', required: false, defaultValue: 2048, description: 'Maximum number of tokens to allow for the AI-generated announcement (default: 2048)'
        paragraph '''<small>Single Pass mode sends one combined prompt directly to OpenRouter and stores the response. It uses the OpenRouter API key and model configured above.</small>'''
        input 'customInstructions', 'textarea',
          title: 'Instructions for AI (sent as the system message)',
          required: true,
          rows: 15,
          defaultValue: DEFAULT_SINGLE_PASS_PROMPT
        input 'resetPrompts', 'button', title: 'Reset prompts to defaults'
      }
    }

    section('<b>Scheduling</b>') {
      input 'enableSchedule', 'bool', title: 'Enable Automatic Generation', defaultValue: true, submitOnChange: true
      if (enableSchedule) {
        input 'scheduledTime', 'time', title: 'Generation Time', required: true, defaultValue: '07:00'
      }
    }

    section('<b>Output Settings</b>') {
      input 'globalVariableName', 'text',
        title: 'Global Variable Name',
        required: true,
        defaultValue: 'morningAnnouncement',
        description: 'The global variable name for Rule Machine access (e.g., %globalVars.morningAnnouncement%)'
    }

    section('<b>Spoken Audio</b> (OpenRouter text-to-speech)') {
      input 'enableSpeech', 'bool', title: 'Create an MP3 of each announcement', defaultValue: false, submitOnChange: true
      if (settings.enableSpeech) {
        input 'ttsModel', 'enum', title: 'Voice Model', options: TTS_MODELS, required: true, defaultValue: DEFAULT_TTS_MODEL, submitOnChange: true
        input 'ttsVoice', 'enum', title: 'Voice', options: availableVoices(), required: false, defaultValue: resolveTtsVoice()
        input 'audioUrlVariableName', 'text', title: 'Global Variable for the Audio URL', required: true, defaultValue: 'morningAnnouncementUrl'
        paragraph '<small>Create that <b>String</b> hub variable first, then have your rules run <b>Play Track</b> with it. It is emptied when a new announcement starts and filled only once its audio is saved, so an empty value means there is no audio to play. The announcement text is sent to the voice provider, and the MP3 in File Manager can likely be opened by anyone on your network.</small>'
        if (state.audioUrl) {
          paragraph "<a href='${state.audioUrl}' target='_blank'>Play the latest audio</a>"
        }
      }
    }

    section('<b>Announcement Memory</b>') {
      paragraph "<small>Scheduled runs record what was announced in <a href='/local/${memoryFileName()}' target='_blank'>${memoryFileName()}</a> (File Manager), kept ${MEMORY_RETENTION_DAYS} days. Events already announced get a shorter reminder; today's and tomorrow's are always given in full. Generate Now and the webhook read the memory but do not add to it.</small>"
      input 'clearMemory', 'button', title: 'Clear memory'
    }

    section('<b>Testing & Manual Control</b>') {
      if (state.lastAnnouncement) {
        paragraph "<b>Last Generated:</b> ${state.lastGenerated ?: 'Never'}<br><b>Last Announcement:</b><br>${state.lastAnnouncement}"
      }
      href(name: 'generateNow', title: 'Generate Announcement Now', description: 'Click to test generation', page: 'generateNowPage')
    }

    section('<b>Webhook Access</b>') {
      if (state.accessToken) {
        paragraph """
          <b>Local URL:</b><br>
          <small>${getLocalUri()}</small><br><br>
          <b>Cloud URL:</b><br>
          <small>${getCloudUri()}</small>
        """
      } else {
        paragraph 'Webhook URLs will appear here after saving.'
      }
    }

    section {
      input 'logLevel', 'enum', title: 'Logging Level', options: LOG_LEVELS, required: false, defaultValue: 'info'
    }
  }
}

Map generateNowPage() {
  if (!state.generationPageEntered) {
    state.generationPageEntered = true
    state.generationInProgress = true
    state.lastAnnouncement = null
    state.lastGenerated = null
    runIn(0, 'generateAnnouncement')
  }

  dynamicPage(name: 'generateNowPage', title: 'Generate Announcement', nextPage: 'mainPage') {
    section {
      if (state.generationInProgress) {
        paragraph "<span class='app-state-${app.id}-generationStatus'><i>&lt;generating...&gt;</i></span>"
      } else if (state.lastAnnouncement) {
        paragraph "<b>Generated at <span class='app-state-${app.id}-generatedTime'>${state.lastGenerated}</span></b><br><br><span class='app-state-${app.id}-generatedText'>${state.lastAnnouncement}</span>"
      } else {
        paragraph "<span class='app-state-${app.id}-generationStatus'>Generation failed. Check logs for details.</span>"
      }
    }
  }
}

/**
 * appButtonHandler() - Handles preference page buttons.
 */
void appButtonHandler(String buttonName) {
  if (buttonName == 'resetPrompts') {
    PROMPT_SETTING_NAMES.each { String name -> app.removeSetting(name) }
    logInfo('Prompts reset to defaults')
  } else if (buttonName == 'clearMemory') {
    saveMemory([events: [:], announcements: []])
    logInfo('Announcement memory cleared')
  }
}

// =============================================================================
// SETTINGS MIGRATION
// =============================================================================

/**
 * migrateSettings() - Idempotent upgrades of saved settings. Runs from the page,
 * updated(), and generation, because saving new code does not call updated().
 */
private void migrateSettings() {
  PROMPT_SETTING_NAMES.each { String name ->
    if (isLegacyDefaultPrompt(settings[name]?.toString())) {
      app.removeSetting(name)
      logInfo("Replaced the saved old default prompt in ${name}")
    }
  }
  if (!settings.logLevel && (settings.logEnable != null || settings.debugLogEnable != null)) {
    app.updateSetting('logLevel', [value: resolveLogLevel(), type: 'enum'])
    app.removeSetting('logEnable')
    app.removeSetting('debugLogEnable')
  }
}

@CompileStatic
private String promptFingerprint(String prompt) {
  String compact = prompt.replaceAll('\\s+', '')
  return "${compact.length()}:${compact.hashCode()}".toString()
}

private boolean isLegacyDefaultPrompt(String prompt) {
  return prompt ? LEGACY_PROMPT_FINGERPRINTS.contains(promptFingerprint(prompt)) : false
}

// =============================================================================
// LIFECYCLE METHODS
// =============================================================================
// installed()/updated()/uninstalled() were previously provided by
// UtilitiesAndLoggingLibrary. They are inlined here (app-only variants) so the
// app is fully standalone.

/**
 * installed() - Called once when the app is first installed.
 */
void installed() {
  logDebug('Installed...')
  try {
    initialize()
  } catch (e) {
    logWarn("initialize() resulted in error: ${e}")
  }
}

/**
 * updated() - Called whenever the user saves preferences.
 */
void updated() {
  logDebug('Updated...')
  migrateSettings()
  try {
    configure()
  } catch (e) {
    logWarn("configure() resulted in error: ${e}")
  }
}

/**
 * uninstalled() - Called when the app is removed.
 */
void uninstalled() {
  logDebug('Uninstalled...')
  unschedule()
  unsubscribe()
  deleteFileIfPresent(memoryFileName())
  deleteFileIfPresent(audioFileName())
}

/**
 * configure() - Re-establish schedules/subscriptions. Called from updated().
 */
void configure() {
  logInfo('Configuring Morning Announcement app')
  unsubscribe()
  unschedule()
  // Speech turned off: do not leave old audio behind for rules to replay.
  if (!settings.enableSpeech && state.audioUrl) { clearSpeech() }
  initialize()
}

/**
 * initialize() - Create the OAuth token and (re)install the daily schedule.
 */
void initialize() {
  logInfo('Initializing Morning Announcement app')

  // Create access token for webhooks
  tryCreateAccessToken()

  // Set up schedule if enabled
  if (settings.enableSchedule && settings.scheduledTime) {
    schedule(settings.scheduledTime, 'generateScheduledAnnouncement')
    logInfo("Scheduled announcement generation at ${settings.scheduledTime}")
  }

  // Initialize state
  if (state.lastAnnouncement == null) {
    state.lastAnnouncement = ''
    state.lastGenerated = 'Never'
  }
}

// =============================================================================
// WEBHOOK / HTTP ENDPOINT MAPPINGS
// =============================================================================

mappings {
  path('/generate') {
    action: [
      GET: 'generateWebhook',
      POST: 'generateWebhook'
    ]
  }
  path('/getAnnouncement') {
    action: [
      GET: 'getAnnouncementWebhook'
    ]
  }
}

/**
 * generateWebhook() - HTTP endpoint to trigger announcement generation
 */
Map generateWebhook() {
  try {
    logDebug('Generate webhook triggered')
    // The multi-stage chain finishes after this request would have returned, so
    // acknowledge it and let the caller read /getAnnouncement later.
    if (resolveAiMode() == 'multiStage' && settings.openRouterApiKey) {
      runInMillis(1, 'generateAnnouncement')
      return render(
        contentType: 'application/json',
        data: JsonOutput.toJson([success: true, status: 'started']),
        status: 202
      )
    }
    generateAnnouncement()

    return render(
      contentType: 'application/json',
      data: JsonOutput.toJson([
        success: true,
        announcement: state.lastAnnouncement,
        generated: state.lastGenerated
      ]),
      status: 200
    )
  } catch (Exception e) {
    logError("Webhook error: ${e.message}")
    return render(
      contentType: 'application/json',
      data: JsonOutput.toJson([success: false, error: e.message]),
      status: 500
    )
  }
}

/**
 * getAnnouncementWebhook() - HTTP endpoint to retrieve last announcement
 */
Map getAnnouncementWebhook() {
  try {
    return render(
      contentType: 'application/json',
      data: JsonOutput.toJson([
        announcement: state.lastAnnouncement ?: '',
        generated: state.lastGenerated ?: 'Never'
      ]),
      status: 200
    )
  } catch (Exception e) {
    logError("Webhook error: ${e.message}")
    return render(
      contentType: 'application/json',
      data: JsonOutput.toJson([error: e.message]),
      status: 500
    )
  }
}

// =============================================================================
// CORE FUNCTIONALITY
// =============================================================================

/**
 * generateScheduledAnnouncement() - The daily schedule's handler. Only these
 * runs are recorded in memory, so testing never marks events as heard.
 */
void generateScheduledAnnouncement() {
  generateAnnouncement([record: true])
}

/**
 * generateAnnouncement() - Main entry point for generating a morning announcement.
 * Dispatches to one of three flows based on settings.aiMode:
 *   - 'multiStage' (default): focused weather + calendar + weave OpenRouter calls
 *   - 'singlePass'         : one combined prompt sent directly to OpenRouter
 *   - 'off'                : store the plain concatenated text as-is
 * Backwards compat: if aiMode is unset and the legacy useGeminiRewriter flag is true,
 * defaults to 'singlePass' to preserve existing installations.
 */
void generateAnnouncement(Map options = null) {
  logInfo('Generating morning announcement...')

  try {
    migrateSettings()
    // A new run supersedes any chain still in flight. atomicState so that an
    // older stage, already executing, sees the change after its HTTP call.
    String runId = UUID.randomUUID().toString()
    atomicState.activeRunId = runId
    // Remove the previous audio now, so a failed run cannot replay it.
    if (settings.enableSpeech) { clearSpeech() }

    String mode = resolveAiMode()
    logDebug("Resolved aiMode: ${mode}")

    // Gather input data from devices (shared across all modes). Dates are
    // computed in code, in the hub's timezone, so the model never infers them.
    long nowMillis = now()
    String todaySpoken = buildTodaySpoken()
    String todayDate = "Today is ${todaySpoken}."
    String weatherReport = getDeviceAttributeValue(settings.weatherReportDevice, 'forecastSummary')
    String weatherAlerts = normalizeAlerts(getDeviceAttributeValue(settings.weatherAlertsDevice, 'alertsFriendlyText'))
    List<Map> calendars = readCalendars(nowMillis, loadMemory())
    // Non-null only when this run should be remembered once it is stored.
    List<Map> mentions = options?.record ? calendars.collectMany { Map calendar -> calendar.mentions as List<Map> } : null

    // Always build the plain-text fallback - used by every mode if AI fails
    String fallbackText = buildContentOnly(todayDate, weatherReport, weatherAlerts, calendars)
    logDebug("Fallback text: ${fallbackText}")

    switch (mode) {
      case 'multiStage':
        startMultiStageChain(runId, weatherReport, weatherAlerts, calendars, fallbackText, mentions)
        break

      case 'singlePass':
        runSinglePass(todayDate, weatherReport, weatherAlerts, calendars, fallbackText, mentions)
        break

      case 'off':
      default:
        storeAnnouncement(fallbackText, mentions)
        logInfo('Stored announcement without AI enhancement')
        break
    }

  } catch (Exception e) {
    logError("Failed to generate announcement: ${e.message}")
    state.lastAnnouncement = "Error: ${e.message}"
    state.lastGenerated = new Date().format('yyyy-MM-dd HH:mm:ss')
  }
}

/**
 * resolveAiMode() - Resolve effective AI mode, honoring legacy useGeminiRewriter setting
 * for users who upgrade without revisiting preferences.
 */
private String resolveAiMode() {
  String mode = settings.aiMode
  if (mode) { return mode }
  // Legacy fallback: useGeminiRewriter=true -> singlePass; else off.
  if (settings.useGeminiRewriter == true) { return 'singlePass' }
  if (settings.useGeminiRewriter == false) { return 'off' }
  return 'multiStage'
}

/**
 * getDeviceAttributeValue() - Safely retrieve attribute value from device
 */
private String getDeviceAttributeValue(DeviceWrapper device, String attributeName) {
  if (!device || !attributeName) {
    return ''
  }

  try {
    def value = device.currentValue(attributeName)
    return value ? value.toString() : ''
  } catch (Exception e) {
    logWarn("Failed to read ${attributeName} from ${device.displayName}: ${e.message}")
    return ''
  }
}

private String normalizeAlerts(String alerts) {
  return alerts?.trim()?.equalsIgnoreCase('No active alerts') ? '' : (alerts ?: '')
}

private Integer resolveCalendarCount() {
  Integer count = (settings.calendarCount != null ? settings.calendarCount : 1) as Integer
  return Math.max(1, Math.min(MAX_CALENDARS as int, count as int))
}

// Calendar 1 keeps the original setting name so existing installs need no migration.
private String calendarDeviceSettingName(int index) {
  return index == 1 ? 'calendarEventsDevice' : "calendarEventsDevice${index}".toString()
}

/**
 * readCalendars() - One map per configured calendar that has something to
 * announce: name, context, events (every line, for plain-text use), fresh and
 * reminders (the same lines split by memory), and mentions (what to remember).
 */
private List<Map> readCalendars(long nowMillis, Map memory) {
  List<Map> calendars = []
  Integer lookAhead = (settings.calendarLookAheadDays != null ? settings.calendarLookAheadDays : DEFAULT_CALENDAR_LOOK_AHEAD_DAYS) as Integer
  TimeZone zone = location?.timeZone ?: TimeZone.getDefault()
  for (int i = 1; i <= resolveCalendarCount(); i++) {
    DeviceWrapper calendarDevice = settings[calendarDeviceSettingName(i)] as DeviceWrapper
    if (!calendarDevice) { continue }

    String json = getDeviceAttributeValue(calendarDevice, 'upcomingEventsJson')
    if (!json) {
      logWarn("${calendarDevice.displayName} has no upcomingEventsJson; update the iCal Events driver and run Refresh on the device")
      continue
    }

    List<Map> events = []
    try {
      events = selectUpcomingEvents(new JsonSlurper().parseText(json) as List, nowMillis, zone, lookAhead)
    } catch (Exception e) {
      logWarn("Could not read events from ${calendarDevice.displayName}: ${e.message}")
    }
    if (events) {
      String name = calendarDevice.displayName.toString()
      String today = memoryDate(nowMillis)
      List<String> fresh = []
      List<String> reminders = []
      List<Map> mentions = []
      events.each { Map event ->
        String key = "${calendarDevice.id}|${event.startMillis}|${event.summary}".toString()
        List mentionedOn = (memory.events[key]?.mentioned ?: []) as List
        boolean heard = mentionedOn.any { it.toString() < today }
        if (heard && event.days > ALWAYS_FULL_WITHIN_DAYS) {
          reminders << event.line.toString()
        } else {
          fresh << event.line.toString()
        }
        mentions << [key: key, calendar: name, summary: event.summary, startMillis: event.startMillis]
      }
      calendars << [
        name: name,
        context: (settings["calendarContext${i}".toString()] ?: '').toString().trim(),
        events: events.collect { Map event -> event.line }.join('\n'),
        fresh: fresh.join('\n'),
        reminders: reminders.join('\n'),
        mentions: mentions
      ]
    }
  }
  return calendars
}

/**
 * selectUpcomingEvents() - Drop past and far-off events, sort the rest, and give
 * each a days-away count and a line with a day phrase computed in code, e.g.
 * "tomorrow at 2:00 PM: Dentist".
 */
@CompileStatic
private List<Map> selectUpcomingEvents(List events, long nowMillis, TimeZone zone, int lookAheadDays) {
  List<Map> upcoming = []
  for (Object item : events) {
    Map event = item as Map
    String summary = event?.get('summary')?.toString()?.trim()
    Number start = event?.get('startMillis') as Number
    if (!summary || start == null) { continue }
    long startMillis = start.longValue()
    int days = daysBetween(nowMillis, startMillis, zone)
    boolean allDay = event.get('allDay') == true
    if (days < 0 || days > lookAheadDays) { continue }
    if (!allDay && startMillis < nowMillis - STARTED_EVENT_GRACE_MILLIS) { continue }
    upcoming << ([summary: summary, startMillis: startMillis, allDay: allDay] as Map)
  }
  upcoming.sort { Map a, Map b -> (a.get('startMillis') as Long) <=> (b.get('startMillis') as Long) }

  SimpleDateFormat timeFormat = new SimpleDateFormat('h:mm a', Locale.US)
  timeFormat.setTimeZone(zone)
  for (Map event : upcoming) {
    long startMillis = (event.get('startMillis') as Long).longValue()
    String when = relativeDayPhrase(nowMillis, startMillis, zone)
    String time = event.get('allDay') ? '' : " at ${timeFormat.format(new Date(startMillis))}"
    event.put('days', daysBetween(nowMillis, startMillis, zone))
    event.put('line', "${when}${time}: ${event.get('summary')}".toString())
  }
  return upcoming
}

// Calendar-day difference. Both ends are pinned to noon so DST cannot shift it.
@CompileStatic
private int daysBetween(long fromMillis, long toMillis, TimeZone zone) {
  Calendar from = Calendar.getInstance(zone)
  from.setTimeInMillis(fromMillis)
  Calendar to = Calendar.getInstance(zone)
  to.setTimeInMillis(toMillis)
  for (Calendar day : [from, to]) {
    day.set(Calendar.HOUR_OF_DAY, 12)
    day.set(Calendar.MINUTE, 0)
    day.set(Calendar.SECOND, 0)
    day.set(Calendar.MILLISECOND, 0)
  }
  double days = (to.getTimeInMillis() - from.getTimeInMillis()) / 86400000.0d
  return (int) Math.round(days)
}

@CompileStatic
private String relativeDayPhrase(long nowMillis, long eventMillis, TimeZone zone) {
  int days = daysBetween(nowMillis, eventMillis, zone)
  if (days == 0) { return 'today' }
  if (days == 1) { return 'tomorrow' }
  SimpleDateFormat format = new SimpleDateFormat(days < 14 ? 'EEEE' : 'EEEE, MMMM d', Locale.US)
  format.setTimeZone(zone)
  String day = format.format(new Date(eventMillis))
  if (days < 7) { return "this ${day}".toString() }
  if (days < 14) { return "next ${day}".toString() }
  return "on ${day}".toString()
}

private String buildAnnouncementTime() {
  return new Date(now()).format('EEEE, MMMM d, h:mm a', location?.timeZone ?: TimeZone.getDefault())
}

private String buildWeatherContent(String announcementTime, String weatherReport, String weatherAlerts) {
  StringBuilder content = new StringBuilder("ANNOUNCEMENT TIME: ${announcementTime}\n\n")
  if (weatherAlerts) { content.append('WEATHER ALERTS:\n').append(weatherAlerts).append('\n\n') }
  if (weatherReport) { content.append('WEATHER FORECAST:\n').append(weatherReport) }
  return content.toString().trim()
}

private String buildCalendarContent(Map calendar) {
  StringBuilder content = new StringBuilder("CALENDAR NAME: ${calendar.name}\n")
  content.append("ABOUT THIS CALENDAR: ${calendar.context ?: 'No description provided.'}")
  if (calendar.fresh) { content.append('\nEVENTS:\n').append(calendar.fresh) }
  if (calendar.reminders) {
    content.append('\nALREADY ANNOUNCED (brief reminder only):\n').append(calendar.reminders)
  }
  return content.toString()
}

/**
 * buildSinglePassContent() - Build the data block (date + named sections) sent as
 * the user message in single-pass mode. The instructions live separately in the
 * system message (settings.customInstructions), so they are NOT prepended here.
 */
private String buildSinglePassContent(String todayDate, String weatherReport, String weatherAlerts, List<Map> calendars) {
  // If nothing to announce, ask for a brief cheerful message instead.
  if (!weatherReport && !weatherAlerts && !calendars) {
    return "${todayDate}\n\nNo weather or calendar information is available today. Create a brief, cheerful good morning message."
  }

  StringBuilder input = new StringBuilder("${todayDate}\n\n")
  input.append(buildWeatherContent(buildAnnouncementTime(), weatherReport, weatherAlerts))
  calendars.each { Map calendar ->
    input.append('\n\n').append(buildCalendarContent(calendar))
  }
  return input.toString().trim()
}

/**
 * buildContentOnly() - Plain spoken text built from the data, used when AI is off
 * or fails.
 */
private String buildContentOnly(String todayDate, String weatherReport, String weatherAlerts, List<Map> calendars) {
  if (!weatherReport && !weatherAlerts && !calendars) {
    return "Good morning! ${todayDate} No weather or calendar information is available today."
  }

  StringBuilder content = new StringBuilder("${todayDate} ")
  if (weatherReport) { content.append('Weather Forecast: ').append(weatherReport).append('. ') }
  if (weatherAlerts) { content.append('Weather Alerts: ').append(weatherAlerts).append('. ') }
  calendars.each { Map calendar -> content.append(plainCalendarText(calendar)).append(' ') }
  return content.toString().trim()
}

private String plainCalendarText(Map calendar) {
  return "${calendar.name}: ${calendar.events.toString().split('\n').join('; ')}."
}

/**
 * runSinglePass() - Single Pass mode: send one combined prompt directly to
 * OpenRouter. The user-configured instructions become the system message; the
 * date + weather + alerts + calendar blocks becomes the user message. Falls back
 * to plain concatenated text if the API key is missing or the call fails.
 */
private void runSinglePass(String todayDate, String weatherReport, String weatherAlerts, List<Map> calendars, String fallbackText, List<Map> mentions) {
  if (!settings.openRouterApiKey) {
    logWarn('Single Pass selected but no OpenRouter API key configured; falling back to plain text')
    storeAnnouncement(fallbackText, mentions)
    return
  }

  String systemPrompt = resolvePromptSetting(settings.customInstructions, DEFAULT_SINGLE_PASS_PROMPT, 'single-pass')
  String content = buildSinglePassContent(todayDate, weatherReport, weatherAlerts, calendars)
  logDebug("Single-pass content: ${content}")

  Integer maxTokens = (settings.maxTokens != null ? settings.maxTokens : 2048) as Integer
  Map result = callOpenRouterDirect(systemPrompt, content, maxTokens)

  if (result.success && result.text) {
    logInfo('Single-pass OpenRouter enhancement succeeded')
    storeAnnouncement(result.text as String, mentions)
  } else {
    logWarn("Single-pass OpenRouter enhancement failed: ${result.error}; using fallback text")
    storeAnnouncement(fallbackText, mentions)
  }
}

/**
 * storeAnnouncement() - Store the final announcement text. A non-null mentions
 * list also records this announcement in memory.
 */
private void storeAnnouncement(String announcement, List mentions) {
  try {
    // Store results
    state.lastAnnouncement = announcement
    state.lastGenerated = new Date().format('yyyy-MM-dd HH:mm:ss')

    // Store in global variable
    if (settings.globalVariableName) {
      setGlobalVar(settings.globalVariableName, announcement)
      logInfo("Stored announcement in global variable: ${settings.globalVariableName}")
    }

    logInfo('Morning announcement stored successfully')
    if (mentions != null) { rememberAnnouncement(announcement, mentions) }
    // A separate execution, so the text is never held up by speech.
    if (settings.enableSpeech) {
      runIn(1, 'generateSpeech', [data: [runId: atomicState.activeRunId, text: announcement, attempt: 1]])
    }

    // If generation was triggered from the UI page, send events for dynamic update
    if (state.generationInProgress) {
      state.generationInProgress = false
      app.sendEvent(name: 'generationStatus', value: 'Complete!')
      app.sendEvent(name: 'generatedText', value: announcement)
      app.sendEvent(name: 'generatedTime', value: state.lastGenerated)
    }

  } catch (Exception e) {
    logError("Failed to store announcement: ${e.message}")
    // Also notify the UI of failure
    if (state.generationInProgress) {
      state.generationInProgress = false
      app.sendEvent(name: 'generationStatus', value: "Error: ${e.message}")
      app.sendEvent(name: 'generatedText', value: "Error: ${e.message}")
      app.sendEvent(name: 'generatedTime', value: 'Failed')
    }
  }
}

// =============================================================================
// MULTI-STAGE CHAIN (Stage A: Weather, Stage B: one per calendar, Stage C: Weave)
// =============================================================================

// Each stage runs at most this many times (initial attempt + retry). Hard-coded
// rather than exposed as a setting because "single retry" is the explicit policy.
@Field static final Integer MAX_STAGE_ATTEMPTS = 2

/**
 * startMultiStageChain() - Initialize the chain state and kick off Stage A.
 * Stages run synchronously inside runIn()-scheduled methods so the hub does
 * not block for the duration of every call in a single thread.
 */
private void startMultiStageChain(String runId, String weatherReport, String weatherAlerts, List<Map> calendars, String fallbackText, List<Map> mentions) {
  if (!settings.openRouterApiKey) {
    logWarn('Multi-stage chain selected but no OpenRouter API key configured; falling back to plain text')
    storeAnnouncement(fallbackText, mentions)
    return
  }

  state.chain = [
    runId: runId,
    startedAt: now(),
    todaySpoken: buildTodaySpoken(),
    announcementTime: buildAnnouncementTime(),
    weatherInput: weatherReport ?: '',
    alertsInput: weatherAlerts ?: '',
    calendars: calendars,
    mentions: mentions,
    calendarIndex: 0,
    weatherSummary: null,
    calendarSummaries: [],
    fallbackText: fallbackText,
    failures: [],
    // Per-stage attempt counters. The calendar counter resets for each calendar.
    attempts: [weather: 0, calendar: 0, weaver: 0]
  ]

  // Kick off Stage A immediately. Subsequent stages are scheduled via runIn().
  runStageWeather([runId: runId])
}

private boolean isCurrentRun(String runId) {
  return runId != null && atomicState.activeRunId == runId
}

/**
 * loadChain() - A private copy of the chain for this stage, or null when the
 * stage belongs to a superseded run. Nothing is written back until saved.
 */
private Map loadChain(Map data) {
  String runId = data?.runId
  Map stored = state.chain as Map
  if (!isCurrentRun(runId) || stored?.runId != runId) {
    logDebug('Skipping a stage from a superseded run')
    return null
  }
  Map chain = new LinkedHashMap(stored)
  chain.attempts = new LinkedHashMap(chain.attempts as Map)
  chain.failures = new ArrayList(chain.failures as List)
  chain.calendarSummaries = new ArrayList(chain.calendarSummaries as List)
  return chain
}

/**
 * outputDiffersFromInput() - Quality check for a stage output. Returns false if
 * the response is empty, whitespace-only, or identical (trimmed) to the content
 * we sent. This catches the failure mode where the model echoes the input back
 * instead of summarizing / rewriting it.
 */
private boolean outputDiffersFromInput(String output, String input) {
  if (!output) { return false }
  String o = output.trim()
  String i = (input ?: '').trim()
  if (!o) { return false }
  return o != i
}

/**
 * runStageWeather() - Stage A: condense the weather forecast and any alerts
 * into a single TTS-friendly paragraph. Retries once if the API fails or if
 * the output is empty or identical to the input.
 */
void runStageWeather(Map data = null) {
  Map chain = loadChain(data)
  if (chain == null) { return }
  String runId = chain.runId
  try {
    String weather = chain.weatherInput ?: ''
    String alerts = chain.alertsInput ?: ''

    if (!weather && !alerts) {
      logDebug('Stage A skipped: no weather or alerts input')
      chain.weatherSummary = ''
      state.chain = chain
      scheduleNextStage('runStageCalendar', runId)
      return
    }

    Integer attempt = ((chain.attempts?.weather ?: 0) as Integer) + 1
    chain.attempts.weather = attempt
    logDebug("Stage A (weather) attempt ${attempt}/${MAX_STAGE_ATTEMPTS}")

    String content = buildWeatherContent(chain.announcementTime as String, weather, alerts)
    String systemPrompt = resolvePromptSetting(settings.weatherStagePrompt, DEFAULT_WEATHER_PROMPT, 'weather')
    Map result = callOpenRouterDirect(systemPrompt, content)
    if (!isCurrentRun(runId)) { return }

    boolean ok = result.success && outputDiffersFromInput(result.text, content)
    if (ok) {
      chain.weatherSummary = result.text
      state.chain = chain
      logInfo("Stage A (weather) succeeded on attempt ${attempt}")
      logDebug("Stage A output: ${result.text}")
      scheduleNextStage('runStageCalendar', runId)
      return
    }

    // Quality / API failure path
    String why = result.success ? 'output identical to input or empty' : result.error
    if (attempt < MAX_STAGE_ATTEMPTS) {
      logWarn("Stage A (weather) attempt ${attempt} unacceptable (${why}); retrying")
      state.chain = chain
      scheduleNextStage('runStageWeather', runId)
    } else {
      // Never lose an alert: hand the weaver the unsummarized weather instead.
      chain.weatherSummary = plainWeatherText(chain)
      chain.failures << "weather: ${why} (gave up after ${attempt} attempts)"
      state.chain = chain
      logWarn("Stage A (weather) failed after ${attempt} attempts: ${why}")
      scheduleNextStage('runStageCalendar', runId)
    }

  } catch (Exception e) {
    logError("Stage A exception: ${e.message}")
    if (!isCurrentRun(runId)) { return }
    chain.weatherSummary = plainWeatherText(chain)
    chain.failures << "weather exception: ${e.message}"
    state.chain = chain
    scheduleNextStage('runStageCalendar', runId)
  }
}

private String plainWeatherText(Map chain) {
  List<String> parts = []
  if (chain.alertsInput) { parts << "Weather Alerts: ${chain.alertsInput}".toString() }
  if (chain.weatherInput) { parts << "Weather Forecast: ${chain.weatherInput}".toString() }
  return parts.join('\n')
}

/**
 * runStageCalendar() - Stage B: summarize one calendar per execution, using its
 * description as context. Reschedules itself until every calendar is done. A
 * calendar that fails twice contributes its plain event list instead.
 */
void runStageCalendar(Map data = null) {
  Map chain = loadChain(data)
  if (chain == null) { return }
  String runId = chain.runId
  List calendars = chain.calendars as List
  int index = (chain.calendarIndex ?: 0) as int

  if (index >= calendars.size()) {
    logDebug('Stage B skipped: no calendar events')
    scheduleNextStage('runStageWeaver', runId)
    return
  }

  Map calendar = calendars[index] as Map
  try {
    Integer attempt = ((chain.attempts?.calendar ?: 0) as Integer) + 1
    chain.attempts.calendar = attempt
    logDebug("Stage B (${calendar.name}) attempt ${attempt}/${MAX_STAGE_ATTEMPTS}")

    String systemPrompt = resolvePromptSetting(settings.calendarStagePrompt, DEFAULT_CALENDAR_PROMPT, 'calendar')
    String content = "TODAY IS: ${chain.todaySpoken}\n" + buildCalendarContent(calendar)
    Map result = callOpenRouterDirect(systemPrompt, content)
    if (!isCurrentRun(runId)) { return }

    if (result.success && outputDiffersFromInput(result.text, content)) {
      logInfo("Stage B (${calendar.name}) succeeded on attempt ${attempt}")
      logDebug("Stage B output: ${result.text}")
      finishCalendar(chain, calendar, result.text as String)
      return
    }

    String why = result.success ? 'output identical to input or empty' : result.error
    if (attempt < MAX_STAGE_ATTEMPTS) {
      logWarn("Stage B (${calendar.name}) attempt ${attempt} unacceptable (${why}); retrying")
      state.chain = chain
      scheduleNextStage('runStageCalendar', runId)
    } else {
      logWarn("Stage B (${calendar.name}) failed after ${attempt} attempts: ${why}")
      chain.failures << "calendar ${calendar.name}: ${why} (gave up after ${attempt} attempts)"
      finishCalendar(chain, calendar, plainCalendarText(calendar))
    }

  } catch (Exception e) {
    logError("Stage B exception: ${e.message}")
    if (!isCurrentRun(runId)) { return }
    chain.failures << "calendar ${calendar.name} exception: ${e.message}"
    finishCalendar(chain, calendar, plainCalendarText(calendar))
  }
}

private void finishCalendar(Map chain, Map calendar, String summary) {
  chain.calendarSummaries << [name: calendar.name, text: summary]
  chain.calendarIndex = ((chain.calendarIndex ?: 0) as int) + 1
  chain.attempts.calendar = 0
  state.chain = chain
  boolean more = (chain.calendarIndex as int) < (chain.calendars as List).size()
  scheduleNextStage(more ? 'runStageCalendar' : 'runStageWeaver', chain.runId as String)
}

/**
 * runStageWeaver() - Stage C: combine the weather and calendar summaries into
 * a single natural-flowing morning announcement with greeting and closing.
 * Retries once if the API fails or the output is empty/unchanged; if the retry
 * also fails, concatenates the partial summaries directly. If every prior
 * stage came up empty, falls back to plain concatenated text.
 */
void runStageWeaver(Map data = null) {
  Map chain = loadChain(data)
  if (chain == null) { return }
  String runId = chain.runId
  try {
    String weatherSummary = (chain.weatherSummary ?: '').toString().trim()
    List calendarSummaries = chain.calendarSummaries as List

    // If there are no summaries, there's nothing for the weaver to do.
    if (!weatherSummary && !calendarSummaries) {
      logWarn('No stage summaries; using plain fallback text')
      storeAnnouncement((chain.fallbackText ?: 'Good morning!') as String, chain.mentions as List)
      cleanupChain()
      return
    }

    Integer attempt = ((chain.attempts?.weaver ?: 0) as Integer) + 1
    chain.attempts.weaver = attempt
    logDebug("Stage C (weaver) attempt ${attempt}/${MAX_STAGE_ATTEMPTS}")

    // Authoritative, code-computed, timezone-correct day/date. This is the ONLY
    // source the weaver is allowed to use for the greeting's weekday.
    String todaySpoken = (chain.todaySpoken ?: buildTodaySpoken()).toString()

    StringBuilder sb = new StringBuilder()
    sb.append('TODAY IS: ').append(todaySpoken).append('\n\n')
    if (weatherSummary) {
      sb.append('WEATHER SEGMENT:\n').append(weatherSummary).append('\n\n')
    }
    calendarSummaries.each { segment ->
      sb.append("CALENDAR SEGMENT (${segment.name}):\n").append(segment.text).append('\n\n')
    }
    String content = sb.toString().trim()

    String systemPrompt = resolvePromptSetting(settings.weaverStagePrompt, DEFAULT_WEAVER_PROMPT, 'weaver')
    Map result = callOpenRouterDirect(systemPrompt, content)
    if (!isCurrentRun(runId)) { return }

    boolean ok = result.success && outputDiffersFromInput(result.text, content)
    if (ok) {
      logInfo("Stage C (weaver) succeeded on attempt ${attempt}")
      if (chain.failures) {
        logWarn("Chain completed with earlier failures: ${chain.failures}")
      }
      storeAnnouncement(result.text as String, chain.mentions as List)
      cleanupChain()
      return
    }

    String why = result.success ? 'output identical to input or empty' : result.error
    if (attempt < MAX_STAGE_ATTEMPTS) {
      logWarn("Stage C (weaver) attempt ${attempt} unacceptable (${why}); retrying")
      state.chain = chain
      scheduleNextStage('runStageWeaver', runId)
      return
    }

    // Retry exhausted - concatenate partial AI-improved summaries rather than
    // dropping back to raw input text.
    logWarn("Stage C (weaver) failed after ${attempt} attempts: ${why}; concatenating partial summaries")
    chain.failures << "weaver: ${why} (gave up after ${attempt} attempts)"
    StringBuilder concat = new StringBuilder("Good morning! Today is ${todaySpoken}. ")
    if (weatherSummary) { concat.append(weatherSummary).append(' ') }
    calendarSummaries.each { segment -> concat.append(segment.text).append(' ') }

    logWarn("Chain completed with failures: ${chain.failures}")
    storeAnnouncement(concat.toString().trim(), chain.mentions as List)
    cleanupChain()

  } catch (Exception e) {
    logError("Stage C exception: ${e.message}")
    if (!isCurrentRun(runId)) { return }
    storeAnnouncement((chain.fallbackText ?: 'Good morning!') as String, chain.mentions as List)
    cleanupChain()
  }
}

/**
 * scheduleNextStage() - Schedule a stage method with the configured delay.
 * Also used to schedule a retry of the same stage (same spacing applies so
 * we stay under rate limits). A delay of 0 runs immediately.
 */
private void scheduleNextStage(String methodName, String runId) {
  Integer delay = (settings.stageDelaySeconds != null ? settings.stageDelaySeconds : 7) as Integer
  if (delay < 0) { delay = 0 }
  logDebug("Scheduling ${methodName} in ${delay}s")
  runIn(delay, methodName, [overwrite: false, data: [runId: runId]])
}

/**
 * computeGenerationTime() - Compute typical and worst-case generation time
 * estimates based on current settings. Worst case: every stage (weather, each
 * calendar, weaver) retries once and every call hits the 30s HTTP timeout.
 */
private Map computeGenerationTime() {
  Integer delay = (settings.stageDelaySeconds != null ? settings.stageDelaySeconds : 7) as Integer
  if (delay < 0) { delay = 0 }
  Integer httpTimeout = 30      // matches timeout used in callOpenRouterDirect
  int calendarStages = 0
  for (int i = 1; i <= resolveCalendarCount(); i++) {
    if (settings[calendarDeviceSettingName(i)]) { calendarStages++ }
  }
  Integer numStages = 2 + calendarStages
  Integer maxCalls = numStages * MAX_STAGE_ATTEMPTS
  Integer maxGaps = maxCalls - 1
  Integer maxSeconds = (maxCalls * httpTimeout) + (maxGaps * delay)

  // Typical case: one call per stage, each averaging 5s API time, with the
  // configured delay between successful stages.
  Integer typicalApiSeconds = 5
  Integer typicalSeconds = (numStages * typicalApiSeconds) + ((numStages - 1) * delay)

  Integer mins = (maxSeconds / 60) as Integer
  Integer secs = (maxSeconds % 60) as Integer
  String maxFormatted = mins > 0 ? "${mins} min ${secs} sec (${maxSeconds}s)" : "${maxSeconds} seconds"

  return [
    stages: numStages,
    delay: delay,
    httpTimeout: httpTimeout,
    maxCalls: maxCalls,
    maxGaps: maxGaps,
    maxSeconds: maxSeconds,
    maxFormatted: maxFormatted,
    typical: typicalSeconds
  ]
}

/**
 * cleanupChain() - Remove transient chain state once the chain finishes.
 */
private void cleanupChain() {
  state.remove('chain')
}

// =============================================================================
// SPOKEN AUDIO (OpenRouter text-to-speech -> File Manager MP3)
// =============================================================================

private String audioFileName() {
  return "morningAnnouncement-${app.id}.mp3"
}

private String resolveTtsModel() {
  String model = settings.ttsModel?.toString()
  return TTS_MODELS.containsKey(model) ? model : DEFAULT_TTS_MODEL
}

private List<String> availableVoices() {
  return TTS_VOICES[resolveTtsModel()] ?: ELEVENLABS_VOICES
}

// A saved voice that belongs to another model falls back to this model's default.
private String resolveTtsVoice() {
  List<String> voices = availableVoices()
  String voice = settings.ttsVoice?.toString()
  return voices.contains(voice) ? voice : voices[0]
}

private void deleteFileIfPresent(String fileName) {
  try {
    deleteHubFile(fileName)
  } catch (Exception e) {
    logDebug("Did not delete ${fileName}: ${e.message}")
  }
}

private void setAudioUrlVariable(String url) {
  String name = settings.audioUrlVariableName ?: 'morningAnnouncementUrl'
  if (!setGlobalVar(name, url)) {
    logWarn("Could not set hub variable '${name}'; create it as a String variable")
  }
}

private void clearSpeech() {
  try {
    deleteFileIfPresent(audioFileName())
    state.remove('audioUrl')
    setAudioUrlVariable('')
  } catch (Exception e) {
    logWarn("Could not clear the previous audio: ${e.message}")
  }
}

/**
 * generateSpeech() - Turn the announcement into an MP3 in File Manager and
 * publish its URL. Retries once; a superseded run publishes nothing.
 */
void generateSpeech(Map data) {
  if (!isCurrentRun(data?.runId as String)) { return }
  if (!settings.openRouterApiKey) {
    logWarn('Speech is enabled but no OpenRouter API key is configured')
    return
  }
  try {
    byte[] audio = requestSpeech(data.text as String)
    if (!isCurrentRun(data.runId as String)) { return }
    if (audio == null || audio.length < MIN_AUDIO_BYTES) {
      throw new IOException("OpenRouter returned no usable audio (${audio?.length ?: 0} bytes)")
    }
    uploadHubFile(audioFileName(), audio)
    // The query string stops players from reusing yesterday's cached file.
    String url = "http://${location.hub.localIP}/local/${audioFileName()}?v=${now()}"
    state.audioUrl = url
    setAudioUrlVariable(url)
    logInfo("Saved announcement audio (${audio.length} bytes)")
  } catch (Exception e) {
    Integer attempt = (data.attempt ?: 1) as Integer
    logWarn("Speech attempt ${attempt} failed: ${describeHttpFailure(e)}")
    if (attempt < MAX_STAGE_ATTEMPTS && isCurrentRun(data.runId as String)) {
      runIn(10, 'generateSpeech', [data: [runId: data.runId, text: data.text, attempt: attempt + 1]])
    }
  }
}

private byte[] requestSpeech(String text) {
  Map params = [
    uri: OPENROUTER_SPEECH_URL,
    headers: ['Authorization': ('Bearer ' + settings.openRouterApiKey.trim())],
    requestContentType: 'application/json',
    contentType: '*/*',
    body: JsonOutput.toJson([model: resolveTtsModel(), voice: resolveTtsVoice(), input: text, response_format: 'mp3']),
    timeout: 60
  ]
  byte[] audio = null
  httpPost(params) { response ->
    if (response.status == 200) { audio = readBytes(response.data) }
  }
  return audio
}

private byte[] readBytes(Object data) {
  if (data == null) { return null }
  if (data instanceof byte[]) { return (byte[]) data }
  ByteArrayOutputStream output = new ByteArrayOutputStream()
  byte[] buffer = new byte[4096]
  int count = data.read(buffer)
  while (count != -1) {
    output.write(buffer, 0, count)
    count = data.read(buffer)
  }
  return output.toByteArray()
}

// OpenRouter explains refusals (such as a data-policy block) in the body.
private String describeHttpFailure(Exception e) {
  String detail = e.message
  try {
    if (e instanceof groovyx.net.http.HttpResponseException && e.response?.data?.error?.message) {
      detail = "${detail}: ${e.response.data.error.message}"
    }
  } catch (Exception ignore) { /* keep the status message */ }
  return detail
}

// =============================================================================
// ANNOUNCEMENT MEMORY (File Manager)
// =============================================================================
// [events: [key: [calendar, summary, startMillis, mentioned: [yyyy-MM-dd]]],
//  announcements: [[date, text]]]. Losing the file only means events are
// announced in full again, so read and write failures never stop a run.

private String memoryFileName() {
  return "morningAnnouncement-${app.id}.json"
}

private String memoryDate(long millis) {
  return new Date(millis).format('yyyy-MM-dd', location?.timeZone ?: TimeZone.getDefault())
}

private Map loadMemory() {
  try {
    byte[] bytes = downloadHubFile(memoryFileName())
    Map stored = new JsonSlurper().parseText(new String(bytes, 'UTF-8')) as Map
    return [events: (stored.events ?: [:]) as Map, announcements: (stored.announcements ?: []) as List]
  } catch (Exception e) {
    logInfo("No readable announcement memory (normal before the first scheduled run): ${e.message}")
    return [events: [:], announcements: []]
  }
}

private void saveMemory(Map memory) {
  try {
    uploadHubFile(memoryFileName(), JsonOutput.toJson(memory).getBytes('UTF-8'))
  } catch (Exception e) {
    logWarn("Could not write announcement memory: ${e.message}")
  }
}

private void rememberAnnouncement(String announcement, List mentions) {
  long nowMillis = now()
  String today = memoryDate(nowMillis)
  String cutoff = memoryDate(nowMillis - MEMORY_RETENTION_DAYS * 86400000L)
  Map memory = loadMemory()

  Map events = [:]
  memory.events.each { key, entry ->
    List kept = (entry.mentioned ?: []).findAll { it.toString() >= cutoff }
    if (kept) { events[key] = entry + [mentioned: kept] }
  }
  mentions.each { mention ->
    List mentionedOn = (events[mention.key]?.mentioned ?: []) as List
    events[mention.key] = [
      calendar: mention.calendar,
      summary: mention.summary,
      startMillis: mention.startMillis,
      mentioned: (mentionedOn + today).unique()
    ]
  }

  // One entry per day; a second scheduled run on a day replaces the first.
  List announcements = memory.announcements.findAll { it.date >= cutoff && it.date != today }
  announcements << [date: today, text: announcement]

  saveMemory([events: events, announcements: announcements])
}

// =============================================================================
// DATE GROUNDING
// =============================================================================

/**
 * buildTodaySpoken() - Authoritative, timezone-correct "today" descriptor used
 * for the greeting (e.g., "Sunday, June 14"). Computed entirely in code so the
 * day of week is never inferred by the model. Formats in the hub's timezone;
 * falls back to the JVM default only if the hub has no timezone configured.
 */
private String buildTodaySpoken() {
  Date today = new Date()
  if (location?.timeZone) {
    return today.format('EEEE, MMMM d', location.timeZone)
  }
  return today.format('EEEE, MMMM d')
}

// =============================================================================
// DIRECT OPENROUTER API HELPERS
// =============================================================================
// OpenRouter exposes an OpenAI-compatible chat completions endpoint. The system
// prompt and user content are sent as separate messages (roles), and the key is
// sent as an Authorization Bearer header rather than a URL query parameter.

/**
 * callOpenRouterDirect() - Synchronous OpenRouter chat-completions call.
 * Returns a result map:
 *   [success: true, text: '...']
 *   [success: false, error: '...']
 *
 * @param systemPrompt The system message (instructions)
 * @param content      The user message (data to act on)
 * @param maxTokens    Optional token cap; defaults to maxTokensPerStage when null
 */
private Map callOpenRouterDirect(String systemPrompt, String content, Integer maxTokens = null) {
  try {
    if (!settings.openRouterApiKey) {
      return [success: false, error: 'No OpenRouter API key configured']
    }

    String apiKey = settings.openRouterApiKey.trim()
    String model = resolveModel()

    Map requestBody = buildOpenRouterRequest(systemPrompt, content, maxTokens)

    logDebug("OpenRouter call -> model=${model}, content len=${content?.length()}")

    Map params = [
      uri: OPENROUTER_API_URL,
      headers: [
        // Concatenate (not GString-interpolate) so the header value is a plain
        // String, which the underlying http-builder expects.
        'Authorization': ('Bearer ' + apiKey),
        'HTTP-Referer': 'https://github.com/DanielWinks/Hubitat-Public',
        'X-Title': 'Hubitat Morning Announcement'
      ],
      contentType: 'application/json',
      requestContentType: 'application/json',
      body: JsonOutput.toJson(requestBody),
      timeout: 30
    ]

    def responseStatus = null
    def responseData = null
    httpPost(params) { response ->
      responseStatus = response.status
      responseData = response.data
    }

    if (responseStatus == 200 && responseData) {
      String text = extractTextFromResponse(responseData)
      if (text) {
        return [success: true, text: text]
      }
      return [success: false, error: 'Empty text in OpenRouter response']
    }
    return [success: false, error: "OpenRouter API returned status ${responseStatus}"]

  } catch (groovyx.net.http.HttpResponseException e) {
    String detail = "HTTP ${e.statusCode}"
    try {
      if (e.response?.data?.error?.message) {
        detail = "OpenRouter API Error: ${e.response.data.error.message}"
      }
    } catch (Exception ignore) { /* keep generic detail */ }
    return [success: false, error: detail]
  } catch (Exception e) {
    return [success: false, error: "HTTP exception: ${e.message}"]
  }
}

/**
 * resolveModel() - Effective model = custom override (if set) else the dropdown
 * selection else the default. Trimmed so stray whitespace never reaches the API.
 */
private String resolveModel() {
  String custom = settings.openRouterCustomModel?.toString()?.trim()
  if (custom) { return custom }
  String selected = settings.openRouterModel?.toString()?.trim()
  if (selected) { return selected }
  return DEFAULT_OPENROUTER_MODEL
}

/**
 * buildOpenRouterRequest() - Construct the JSON body expected by OpenRouter's
 * OpenAI-compatible /chat/completions endpoint. The system prompt and content
 * are sent as distinct role-tagged messages.
 */
private Map buildOpenRouterRequest(String systemPrompt, String content, Integer maxTokens = null) {
  Integer tokenCap = maxTokens ?: ((settings.maxTokensPerStage != null ? settings.maxTokensPerStage : 800) as Integer)
  String model = resolveModel()
  Map requestBody = [
    model: model,
    messages: [
      [role: 'system', content: systemPrompt],
      [role: 'user', content: content]
    ],
    max_tokens: tokenCap
  ]

  // Newer reasoning models reject sampling parameters on OpenRouter.
  if (supportsSampling(model)) {
    requestBody.temperature = (settings.temperature != null ? settings.temperature : 0.6) as Double
    requestBody.top_p = 0.95
  }
  // Reasoning tokens count against max_tokens; keep them small so text remains.
  if (supportsReasoningEffort(model)) {
    requestBody.reasoning = [effort: 'low']
  }

  return requestBody
}

@CompileStatic
private boolean supportsSampling(String model) {
  return !(model ==~ /(openai\/gpt-(5\.[4-9]|6)|anthropic\/claude-([a-z]+-5|opus-4\.[78])).*/)
}

private boolean supportsReasoningEffort(String model) {
  return OPENROUTER_MODELS.containsKey(model) || model.startsWith('openai/gpt-5.6-') ||
    model in ['anthropic/claude-opus-5', 'anthropic/claude-sonnet-5']
}

/**
 * extractTextFromResponse() - Pull the generated text out of the OpenRouter
 * response payload (choices[0].message.content). Returns null if not found.
 */
private String extractTextFromResponse(def responseData) {
  try {
    if (responseData?.choices && responseData.choices.size() > 0) {
      def first = responseData.choices[0]
      String finishReason = first?.finish_reason
      if (finishReason && finishReason != 'stop') {
        logWarn("OpenRouter text may be truncated/filtered. finish_reason=${finishReason}")
      }
      String text = first?.message?.content
      return text?.trim()
    }
    logWarn("OpenRouter response missing choices: ${responseData}")
    return null
  } catch (Exception e) {
    logError("Error parsing OpenRouter response: ${e.message}")
    return null
  }
}

// =============================================================================
// UTILITY METHODS
// =============================================================================

/**
 * getLocalUri() - Get local webhook URL
 */
String getLocalUri() {
  return state.accessToken ?
    "${getFullLocalApiServerUrl()}/generate?access_token=${state.accessToken}" :
    'Access token not available'
}

/**
 * getCloudUri() - Get cloud webhook URL
 */
String getCloudUri() {
  return state.accessToken ?
    "${getApiServerUrl()}/${hubUID}/apps/${app.id}/generate?access_token=${state.accessToken}" :
    'Access token not available'
}

/**
 * resolvePromptSetting() - Resolve a text prompt from settings with a default fallback.
 * Returns the user-configured value if non-null and non-empty; otherwise returns
 * the provided default. Logs which source was used so users can verify in logs.
 */
private String resolvePromptSetting(String userValue, String defaultPrompt, String stageName) {
  if (userValue != null && userValue.trim() && !isLegacyDefaultPrompt(userValue)) {
    logDebug("Using user-configured ${stageName} prompt")
    return userValue
  }
  logDebug("Using default ${stageName} prompt (not configured or empty)")
  return defaultPrompt
}

// =============================================================================
// INLINED HELPERS (formerly from dwinks.UtilitiesAndLoggingLibrary)
// =============================================================================
// App-only logging and OAuth helpers. Inlined so this app carries no library
// #include dependency.

// Falls back to the pre-logLevel bool settings until migrateSettings() runs.
private String resolveLogLevel() {
  String level = settings.logLevel?.toString()
  if (LOG_LEVEL_ORDER.contains(level)) { return level }
  if (settings.logEnable?.toString() == 'false') { return 'off' }
  if (settings.debugLogEnable?.toString() == 'true') { return 'debug' }
  return 'info'
}

private boolean shouldLog(String level) {
  return LOG_LEVEL_ORDER.indexOf(level) >= LOG_LEVEL_ORDER.indexOf(resolveLogLevel())
}

void logError(String message) {
  if (shouldLog('error')) { log.error("${app.label ?: app.name}: ${message}") }
}

void logWarn(String message) {
  if (shouldLog('warn')) { log.warn("${app.label ?: app.name}: ${message}") }
}

void logInfo(String message) {
  if (shouldLog('info')) { log.info("${app.label ?: app.name}: ${message}") }
}

void logDebug(String message) {
  if (shouldLog('debug')) { log.debug("${app.label ?: app.name}: ${message}") }
}

/**
 * tryCreateAccessToken() - Create the OAuth access token for webhooks if absent.
 */
void tryCreateAccessToken() {
  if (state.accessToken == null) {
    try {
      logDebug('Creating Access Token...')
      createAccessToken()
    } catch (e) {
      logError('OAuth is not enabled for app. Please enable.')
    }
  }
}
