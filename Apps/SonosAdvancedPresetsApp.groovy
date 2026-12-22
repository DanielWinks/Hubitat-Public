/**
 *  MIT License
 *  Copyright 2026 Daniel Winks (danielwinks@gmail.com)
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

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.Field
import groovy.transform.CompileStatic
import java.util.Locale
import org.apache.commons.lang3.StringEscapeUtils
import org.apache.commons.lang3.StringUtils

definition(
  name: 'Sonos Advanced Controller - Presets',
  version: '0.21.0',
  namespace: 'dwinks',
  author: 'Daniel Winks',
  parent: 'dwinks:Sonos Advanced Controller',
  category: 'Audio',
  description: 'Creates switches that group Sonos speakers and start a favorite or playlist',
  iconUrl: '',
  iconX2Url: '',
  iconX3Url: '',
  importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Apps/SonosAdvancedPresetsApp.groovy',
  singleThreaded: true
)

preferences {
  page(name: 'mainPage', install: true, uninstall: true)
}

// =============================================================================
// Constants
// =============================================================================
@Field static final String EDITOR_PAYLOAD_SETTING = 'presetEditorPayload'
@Field static final String PENDING_DELETE_STATE_KEY = 'pendingPresetDelete'
@Field static final String MESSAGE_STATE_KEY = 'presetMessage'
@Field static final String EDITOR_DRAFT_STATE_KEY = 'presetEditorDraft'
@Field static final String EDITOR_ERROR_STATE_KEY = 'presetEditorError'
@Field static final Integer MAX_PAYLOAD_LENGTH = 16384
@Field static final String LABEL_PREFIX = 'Sonos Preset - '

// =============================================================================
// Logging
// =============================================================================
// Levels from most to least detailed; Diagnostic logs everything. The parent app sets this child's logLevel setting,
// so the page offers no logging control of its own.
@Field static final List<String> LOG_LEVELS = ['diagnostic', 'trace', 'debug', 'info', 'warn', 'error', 'off']
// Messages are taken as Object so a GString is only rendered when its level is enabled.
void logError(Object message) { if(loggingEnabled('error')) { log.error("${app.label ?: app.name}: ${message}") } }
void logWarn(Object message) { if(loggingEnabled('warn')) { log.warn("${app.label ?: app.name}: ${message}") } }
void logInfo(Object message) { if(loggingEnabled('info')) { log.info("${app.label ?: app.name}: ${message}") } }
void logDebug(Object message) { if(loggingEnabled('debug')) { log.debug("${app.label ?: app.name}: ${message}") } }
void logTrace(Object message) { if(loggingEnabled('trace')) { log.trace("${app.label ?: app.name}: ${message}") } }
String getConfiguredLogLevel() {
  String level = settings.logLevel?.toString()?.toLowerCase(Locale.ROOT)
  return LOG_LEVELS.contains(level) ? level : 'info'
}
Boolean loggingEnabled(String messageLevel) {
  Integer configuredIndex = LOG_LEVELS.indexOf(getConfiguredLogLevel())
  Integer messageIndex = LOG_LEVELS.indexOf(messageLevel)
  return configuredIndex >= 0 && messageIndex >= configuredIndex && messageIndex < LOG_LEVELS.indexOf('off')
}

// =============================================================================
// Lifecycle
// =============================================================================
void installed() { initialize() }
void updated() { configure() }
void initialize() { configure() }
void configure() { /* Presets live on their devices in the parent app; nothing to schedule or subscribe. */ }

// =============================================================================
// Page
// =============================================================================
Map mainPage() {
  consumePresetSave()
  Map snapshot = loadSnapshot()
  Boolean editorOpen = state[EDITOR_DRAFT_STATE_KEY] instanceof Map
  Map draft = editorOpen ? (Map)state[EDITOR_DRAFT_STATE_KEY] : [:]
  String editorError = editorOpen ? state[EDITOR_ERROR_STATE_KEY]?.toString() : null
  // Shown once, like the message: Cancel only hides the editor in the browser, so a kept draft would reopen later.
  state.remove(EDITOR_DRAFT_STATE_KEY)
  state.remove(EDITOR_ERROR_STATE_KEY)
  String message = state[MESSAGE_STATE_KEY]?.toString()
  state.remove(MESSAGE_STATE_KEY)
  dynamicPage(name: 'mainPage', title: 'Sonos Presets', install: true, uninstall: true) {
    section() {
      if(message) { paragraph "<b>${escapeHtml(message)}</b>" }
      paragraph renderPresetListCard(snapshot)
    }
    String pendingDelete = state[PENDING_DELETE_STATE_KEY]?.toString()
    if(pendingDelete) {
      Map pending = ((List<Map>)snapshot.presets).find { Map row -> row.dni?.toString() == pendingDelete }
      section() {
        paragraph "<b style='color:#F44336'>Delete preset '${escapeHtml(pending?.name ?: pendingDelete)}'?</b> " +
            'Only the preset switch is removed; playback and grouping are left as they are.'
        // The button names the preset shown, so a confirmation never deletes one another tab asked about since.
        input "btnConfirmPresetDelete|${pendingDelete}", 'button', title: 'Yes, Delete Preset', submitOnChange: true
        input 'btnCancelPresetDelete', 'button', title: 'Cancel', submitOnChange: true
      }
    }
    section() {
      input(name: EDITOR_PAYLOAD_SETTING, type: 'text', title: 'Preset editor data', required: false, submitOnChange: true)
      paragraph renderPresetEditor(snapshot, draft, editorOpen, editorError)
    }
  }
}

/** The parent's view of speakers, catalogs and presets; an unreachable parent renders as an empty one. */
Map loadSnapshot() {
  try {
    Map snapshot = parent.getPresetSnapshot() as Map
    if(snapshot != null) { return snapshot }
  } catch(Exception e) {
    logWarn("Could not read the presets from the parent app: ${e.message}")
  }
  return [players: [:], favorites: [ready: false, records: []], playlists: [ready: false, records: []], presets: []]
}

void appButtonHandler(String buttonName) {
  if(buttonName?.startsWith('presetDelete|')) {
    state[PENDING_DELETE_STATE_KEY] = buttonName.substring('presetDelete|'.length())
    return
  }
  if(buttonName?.startsWith('presetMobileDelete|')) {
    state[PENDING_DELETE_STATE_KEY] = buttonName.substring('presetMobileDelete|'.length())
    return
  }
  if(buttonName == 'btnCancelPresetDelete') { state.remove(PENDING_DELETE_STATE_KEY); return }
  if(buttonName?.startsWith('btnConfirmPresetDelete|')) {
    String dni = buttonName.substring('btnConfirmPresetDelete|'.length())
    if(state[PENDING_DELETE_STATE_KEY]?.toString() == dni) { state.remove(PENDING_DELETE_STATE_KEY) }
    if(!dni) { return }
    try {
      Map result = parent.deletePreset(dni) as Map
      state[MESSAGE_STATE_KEY] = result?.ok == true ? 'Preset deleted.' : (((List)result?.errors)?.join(' ') ?: 'The preset could not be deleted.')
    } catch(Exception e) {
      logWarn("Could not delete the preset: ${e.message}")
      state[MESSAGE_STATE_KEY] = 'The preset could not be deleted.'
    }
  }
}

// =============================================================================
// Saving
// =============================================================================
/** Read the editor's submitted draft, validate it, and hand it to the parent app, which validates it again. */
void consumePresetSave() {
  String payload = settings[EDITOR_PAYLOAD_SETTING]?.toString()
  if(!payload) { return }
  app.removeSetting(EDITOR_PAYLOAD_SETTING)
  Map draft = [:]
  if(payload.length() <= MAX_PAYLOAD_LENGTH) {
    try {
      Object decoded = new JsonSlurper().parseText(payload)
      if(decoded instanceof Map) { draft = new LinkedHashMap((Map)decoded) }
    } catch(IllegalArgumentException ignored) {
      // Treat malformed submissions as missing fields.
    } catch(groovy.json.JsonException ignored) {
      // Treat malformed submissions as missing fields.
    }
  }
  Map request = sanitizeDraft(draft)
  List<String> errors = validateDraft(request)
  if(errors.isEmpty()) {
    try {
      Map result = parent.savePreset(request) as Map
      if(result?.ok == true) {
        state.remove(EDITOR_DRAFT_STATE_KEY)
        state.remove(EDITOR_ERROR_STATE_KEY)
        state[MESSAGE_STATE_KEY] = request.dni ? 'Preset saved.' : 'Preset created.'
        return
      }
      errors = (result?.errors instanceof List ? (List)result.errors : ['The preset could not be saved.']).collect { Object e -> e.toString() }
      if(result?.deleted == true) {
        state.remove(EDITOR_DRAFT_STATE_KEY)
        state.remove(EDITOR_ERROR_STATE_KEY)
        state[MESSAGE_STATE_KEY] = errors.join(' ')
        return
      }
    } catch(Exception e) {
      logWarn("Could not save the preset: ${e.message}")
      errors = ['The preset could not be saved.']
    }
  }
  // Reopen the editor with the submitted values and the reason.
  state[EDITOR_DRAFT_STATE_KEY] = request
  state[EDITOR_ERROR_STATE_KEY] = errors.join(' ')
}

/** Keep only the known fields, with plain types. */
Map sanitizeDraft(Map draft) {
  Map<String, Object> volumes = [:]
  if(draft.volumes instanceof Map) {
    ((Map)draft.volumes).each { Object key, Object value ->
      String id = key?.toString()?.trim()
      if(id && id.length() <= 64) { volumes[id] = value == null ? '' : value.toString().trim() }
    }
  }
  return [
    dni: draft.dni instanceof String ? draft.dni.trim() : '',
    name: draft.name instanceof String ? draft.name.trim() : '',
    coordinatorId: draft.coordinatorId instanceof String ? draft.coordinatorId.trim() : '',
    followerIds: draft.followerIds instanceof List ? ((List)draft.followerIds).collect { Object id -> id?.toString()?.trim() }.findAll { String id -> id } .unique() : [],
    sourceType: draft.sourceType instanceof String ? draft.sourceType.trim() : '',
    sourceId: draft.sourceId instanceof String ? draft.sourceId.trim() : (draft.sourceId != null ? draft.sourceId.toString() : ''),
    crossfade: draft.crossfade == true,
    repeatAll: draft.repeatAll == true,
    repeatOne: draft.repeatOne == true,
    shuffle: draft.shuffle == true,
    volumes: volumes
  ]
}

/** The editor's rules, repeated here so a bad payload never reaches the parent; the parent validates again. */
List<String> validateDraft(Map request) {
  List<String> errors = []
  if(!request.name) { errors << 'Enter a preset name.' }
  if(request.name?.toString()?.length() > 64) { errors << 'The preset name can be at most 64 characters.' }
  if(!request.coordinatorId) { errors << 'Choose one coordinator.' }
  if(request.coordinatorId && ((List)request.followerIds).contains(request.coordinatorId)) { errors << 'The coordinator cannot also be a follower.' }
  if(!(request.sourceType in ['favorite', 'playlist'])) { errors << 'Choose Favorites or Playlist.' }
  if(!request.sourceId) { errors << 'Choose a favorite or playlist.' }
  if(request.repeatAll == true && request.repeatOne == true) { errors << 'Repeat All and Repeat One cannot both be on.' }
  return errors
}

// =============================================================================
// Rendering (pure helpers)
// =============================================================================
@CompileStatic
static String escapeHtml(Object value) {
  return StringEscapeUtils.escapeHtml4(StringUtils.defaultString(value?.toString())).replace("'", '&#39;')
}

/** Only http(s) artwork is rendered; anything else falls back to the placeholder. */
@CompileStatic
static String safeImageUrl(String url) {
  String trimmed = url?.trim()
  if(!trimmed) { return null }
  String lower = trimmed.toLowerCase(Locale.ROOT)
  return (lower.startsWith('http://') || lower.startsWith('https://')) ? trimmed : null
}

/** "Name - Number", with a readable fallback when the catalog has no name. */
@CompileStatic
static String sourceLabel(String name, String id) {
  return name ? "${name} - ${id}".toString() : "Source ${id}".toString()
}

String presetButtonLink(String buttonName, String linkText, String color = '#1A77C9', String font = '15px', String ariaLabel = null, String cssClass = '', String clickHandler = null) {
  String safeAriaLabel = ariaLabel ? " aria-label='${escapeHtml(ariaLabel)}'" : ''
  String safeCssClass = cssClass ? " ${escapeHtml(cssClass)}" : ''
  String action = clickHandler ?: 'buttonClick(this)'
  return "<div class='form-group'><input type='hidden' name='${buttonName}.type' value='button'></div>" +
      "<div style='display:inline-block'><div class='submitOnChange${safeCssClass}' role='button' tabindex='0'${safeAriaLabel} onclick=\"${action}\" onkeydown=\"if(event.key==='Enter'||event.key===' '){event.preventDefault();${action}}\" style='color:${color};cursor:pointer;font-size:${font}'>${linkText}</div></div>" +
      "<input type='hidden' name='settings[${buttonName}]' value=''>"
}

String presetOpenClick(Map draft) {
  String json = escapeHtml(JsonOutput.toJson(draft))
  return "event.preventDefault();event.stopPropagation();var opener=document.getElementById('sonos-preset-editor-open');if(opener){opener.presetDraft=${json};opener.onclick()}"
}

/** The editor draft for opening an existing preset. */
Map draftForPreset(Map row) {
  Map config = row.config instanceof Map ? (Map)row.config : [:]
  return [dni: row.dni, name: row.name, coordinatorId: config.coordinatorId ?: '', followerIds: config.followerIds ?: [],
    sourceType: config.sourceType ?: 'favorite', sourceId: row.sourceStatus == 'missing' ? '' : (config.sourceId ?: ''),
    sourceMissing: row.sourceStatus == 'missing', crossfade: config.crossfade != false,
    repeatAll: config.repeatAll == true, repeatOne: config.repeatOne == true, shuffle: config.shuffle == true,
    volumes: config.volumes ?: [:]]
}

String renderPresetListCard(Map snapshot) {
  List<Map> rows = (List<Map>)snapshot.presets
  Map<String, String> names = snapshot.players instanceof Map ? (Map<String, String>)snapshot.players : [:]
  String createIcon = "<svg viewBox='0 0 24 24' aria-hidden='true' fill='none' stroke='currentColor' stroke-width='2' stroke-linecap='round'><path d='M12 5v14M5 12h14'></path></svg>"
  String createButton = presetButtonLink('', "${createIcon}<span>Create preset</span>", '#fff', '14px',
      'Create a Sonos preset', 'new-ui-group-create-button', presetOpenClick([dni: '', name: '', coordinatorId: '', followerIds: [],
        sourceType: 'favorite', sourceId: '', crossfade: true, repeatAll: true, repeatOne: false, shuffle: false, volumes: [:]]))
  StringBuilder table = new StringBuilder()
  table.append("<div id='new-ui-group-table-wrapper'><div><table id='new-ui-group-table' class='mdl-data-table'>")
  table.append("<colgroup><col style='width:8%'><col style='width:24%'><col style='width:20%'><col style='width:24%'><col style='width:24%'></colgroup>")
  table.append("<thead><tr><th>Action</th><th class='new-ui-group-name'>Preset Name</th><th class='new-ui-group-coordinator'>Coordinator</th><th class='new-ui-group-followers'>Followers</th><th class='new-ui-group-followers'>Source</th></tr></thead><tbody>")
  StringBuilder mobile = new StringBuilder("<div id='new-ui-group-mobile-list' class='new-ui-mobile-list new-ui-group-mobile-list'>")
  if(rows.isEmpty()) {
    table.append("<tr><td colspan='5'>No Sonos presets have been created yet.</td></tr>")
    mobile.append("<div class='new-ui-mobile-empty'>No Sonos presets have been created yet.</div>")
  }
  rows.each { Map row ->
    Map config = row.config instanceof Map ? (Map)row.config : [:]
    String dni = row.dni?.toString() ?: ''
    String name = row.name?.toString() ?: 'Unnamed preset'
    String editIcon = "<svg viewBox='0 0 24 24' width='19' height='19' aria-hidden='true' fill='currentColor' style='vertical-align:middle;margin-right:6px'><path d='M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04a1 1 0 0 0 0-1.41l-2.34-2.34a1 1 0 0 0-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z'></path></svg>"
    String deleteIcon = "<svg viewBox='0 0 24 24' width='20' height='20' aria-hidden='true' fill='currentColor' style='vertical-align:middle'><path d='M6 19a2 2 0 0 0 2 2h8a2 2 0 0 0 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z'></path></svg>"
    Map draft = draftForPreset(row)
    String actions = presetButtonLink('', editIcon, 'var(--text-color, #424242)', '19px', 'Edit preset', '', presetOpenClick(draft)) +
        presetButtonLink("presetDelete|${dni}", deleteIcon, '#F44336', '20px', 'Delete preset')
    String mobileActions = presetButtonLink('', 'Edit', '#fff', '13px', 'Edit preset', 'new-ui-group-mobile-edit', presetOpenClick(draft)) +
        presetButtonLink("presetMobileDelete|${dni}", 'Delete', '#c83d38', '13px', 'Delete preset', 'new-ui-group-mobile-delete')
    String safeName = row.deviceId ? "<a href='/device/edit/${escapeHtml(row.deviceId)}' target='_blank'>${escapeHtml(name)}</a>" : escapeHtml(name)
    List<String> missing = (List<String>)(row.missingPlayers ?: [])
    String coordinator = row.valid == true ? speakerCell(config.coordinatorId?.toString(), names, missing) : badge('Invalid', 'Fix the preset: ' + ((List)row.errors).join(' '))
    String followers = row.valid == true
        ? (((List)config.followerIds).isEmpty() ? badge('None - standalone', 'The coordinator plays alone')
            : ((List)config.followerIds).collect { Object id -> speakerCell(id?.toString(), names, missing) }.join('<br>'))
        : badge('—', 'No followers')
    String source = sourceCell(row, config)
    table.append("<tr><td class='new-ui-group-action-cell' data-label='Action'>${actions}</td>")
    table.append("<td class='new-ui-group-name' data-label='Preset name'><strong>${safeName}</strong></td>")
    table.append("<td class='new-ui-group-coordinator' data-label='Coordinator'>${coordinator}</td>")
    table.append("<td class='new-ui-group-followers' data-label='Followers'>${followers}</td>")
    table.append("<td class='new-ui-group-followers' data-label='Source'>${source}</td></tr>")
    mobile.append("<article class='new-ui-mobile-record new-ui-group-mobile-record'><div class='new-ui-group-mobile-title'><strong>${safeName}</strong></div>")
    mobile.append("<div class='new-ui-group-mobile-buttons'>${mobileActions}</div>")
    mobile.append("<div class='new-ui-mobile-field'><span class='new-ui-mobile-label'>Coordinator</span><span class='new-ui-mobile-value'>${coordinator}</span></div>")
    mobile.append("<div class='new-ui-mobile-field'><span class='new-ui-mobile-label'>Followers</span><span class='new-ui-mobile-value'>${followers}</span></div>")
    mobile.append("<div class='new-ui-mobile-field'><span class='new-ui-mobile-label'>Source</span><span class='new-ui-mobile-value'>${source}</span></div></article>")
  }
  table.append('</tbody></table></div></div>')
  mobile.append('</div>')
  String card = "<div class='new-ui-groups-card'><div class='new-ui-group-toolbar-container'><div class='new-ui-group-toolbar'><div class='new-ui-group-toolbar-title'>Sonos presets</div>${createButton}</div></div>${table}${mobile}</div>"
  return "<style>${listStyle()}</style>${card}"
}

String speakerCell(String id, Map<String, String> names, List<String> missing) {
  String label = escapeHtml(names[id] ?: id)
  return missing.contains(id) ? "${label} ${badge('Unavailable', 'This speaker has no Sonos Advanced Player device')}" : label
}

String badge(String text, String title) {
  return "<span class='new-ui-status-badge' style='display:inline-block;border:1px solid #c8cdd5;border-radius:10px;padding:1px 8px;font-size:12px' title='${escapeHtml(title)}'>${escapeHtml(text)}</span>"
}

String sourceCell(Map row, Map config) {
  if(row.valid != true) { return badge('Invalid', 'The preset configuration cannot be used') }
  String id = config.sourceId?.toString()
  String type = config.sourceType == 'playlist' ? 'Playlist' : 'Favorite'
  if(row.sourceStatus == 'missing') {
    return "${escapeHtml(type)} ${escapeHtml(id)} ${badge('Missing source', 'This ' + type.toLowerCase(Locale.ROOT) + ' no longer exists in Sonos. Edit the preset and choose a replacement.')}"
  }
  if(row.sourceStatus == 'unready') {
    return "${escapeHtml(type)} ${escapeHtml(id)} ${badge('Not loaded yet', 'The Sonos catalog has not loaded, so this source cannot be checked yet')}"
  }
  return "${escapeHtml(sourceLabel(row.sourceName?.toString(), id))}<br><small>${escapeHtml(type)}</small>"
}

String renderPresetEditor(Map snapshot, Map draft, Boolean visible, String error) {
  Map<String, String> players = snapshot.players instanceof Map ? (Map<String, String>)snapshot.players : [:]
  String dni = visible ? (draft.dni?.toString() ?: '') : ''
  String coordinator = visible ? (draft.coordinatorId?.toString() ?: '') : ''
  List<String> followers = visible && draft.followerIds instanceof List ? ((List)draft.followerIds).collect { Object id -> id.toString() } : []
  String sourceType = visible && draft.sourceType == 'playlist' ? 'playlist' : 'favorite'
  String sourceId = visible ? (draft.sourceId?.toString() ?: '') : ''
  Boolean crossfade = visible ? draft.crossfade == true : true
  Boolean repeatAll = visible ? draft.repeatAll == true : true
  Boolean repeatOne = visible && draft.repeatOne == true
  Boolean shuffle = visible && draft.shuffle == true
  Map volumes = visible && draft.volumes instanceof Map ? (Map)draft.volumes : [:]
  Boolean missingSource = visible && draft.sourceMissing == true
  String title = dni ? 'Edit Sonos preset' : 'Create Sonos preset'

  StringBuilder coordinatorOptions = new StringBuilder("<option value=''>Choose a coordinator</option>")
  StringBuilder followerBoxes = new StringBuilder()
  StringBuilder volumeRows = new StringBuilder()
  players.each { String id, String label ->
    String value = escapeHtml(id)
    String text = escapeHtml(label)
    coordinatorOptions.append("<option value='${value}'${id == coordinator ? ' selected' : ''}>${text}</option>")
    followerBoxes.append("<label${id == coordinator ? ' hidden' : ''}><input type='checkbox' class='sonos-preset-follower' value='${value}'${id != coordinator && followers.contains(id) ? ' checked' : ''} onchange=\"${escapeHtml(rolesChangedScript())}\"> <span>${text}</span></label>")
    Boolean shown = id == coordinator || followers.contains(id)
    String volumeText = volumes[id] != null ? volumes[id].toString() : ''
    volumeRows.append("<tr class='sonos-preset-volume-row' data-speaker='${value}'${shown ? '' : ' hidden'}><td>${text}</td>" +
        "<td><input type='number' class='sonos-preset-volume' data-speaker='${value}' min='0' max='100' step='1' inputmode='numeric' placeholder='Unchanged' value='${escapeHtml(volumeText)}'></td></tr>")
  }
  // A follower whose speaker is gone stays selected, so a save is refused until the user unchecks it; it is never
  // dropped silently. Shown only while checked (rolesChangedScript).
  Set<String> missingFollowers = new LinkedHashSet<String>(followers)
  ((List<Map>)(snapshot.presets ?: [])).each { Map row ->
    Object ids = row.config instanceof Map ? ((Map)row.config).followerIds : null
    if(ids instanceof List) { ((List)ids).each { Object id -> missingFollowers.add(id.toString()) } }
  }
  missingFollowers.removeAll(players.keySet())
  missingFollowers.each { String id ->
    Boolean checked = followers.contains(id)
    followerBoxes.append("<label${checked ? '' : ' hidden'}><input type='checkbox' class='sonos-preset-follower sonos-preset-follower-missing' value='${escapeHtml(id)}'${checked ? ' checked' : ''} onchange=\"${escapeHtml(rolesChangedScript())}\"> <span>${escapeHtml(id)} (not available)</span></label>")
  }

  String favoriteSelect = renderSourceSelect('favorite', (Map)snapshot.favorites, sourceType == 'favorite' ? sourceId : '')
  String playlistSelect = renderSourceSelect('playlist', (Map)snapshot.playlists, sourceType == 'playlist' ? sourceId : '')

  String save = """
    const editor = this.closest('.sonos-preset-editor');
    const error = editor.querySelector('.sonos-preset-editor-error');
    const fail = text => { error.textContent = text; error.hidden = false; };
    const name = editor.querySelector('.sonos-preset-name').value.trim();
    const coordinatorId = editor.querySelector('.sonos-preset-coordinator').value;
    const followerIds = Array.from(editor.querySelectorAll('.sonos-preset-follower:checked'))
      .map(input => input.value).filter(id => id !== coordinatorId);
    const sourceType = editor.querySelector('.sonos-preset-source-type:checked').value;
    const sourceId = editor.querySelector(sourceType === 'playlist' ? '.sonos-preset-source-playlist' : '.sonos-preset-source-favorite').value;
    const volumes = {};
    let volumeError = '';
    editor.querySelectorAll('.sonos-preset-volume').forEach(input => {
      const id = input.dataset.speaker;
      if (id !== coordinatorId && !followerIds.includes(id)) return;
      const text = input.value.trim();
      if (text === '') return;
      if (!/^[0-9]{1,3}\$/.test(text) || Number(text) > 100) { volumeError = 'Volumes must be whole numbers from 0 to 100, or blank.'; return; }
      volumes[id] = Number(text);
    });
    const repeatAll = editor.querySelector('.sonos-preset-repeat-all').checked;
    const repeatOne = editor.querySelector('.sonos-preset-repeat-one').checked;
    if (!name) return fail('Enter a preset name.');
    if (!coordinatorId) return fail('Choose one coordinator.');
    if (!sourceId) return fail('Choose a favorite or playlist.');
    if (volumeError) return fail(volumeError);
    if (repeatAll && repeatOne) return fail('Repeat All and Repeat One cannot both be on.');
    const payload = document.querySelector("input[name='settings[${EDITOR_PAYLOAD_SETTING}]']");
    if (!payload) return fail('The preset editor could not submit. Reopen Sonos Presets and try again.');
    error.hidden = true;
    this.disabled = true;
    payload.value = JSON.stringify({dni: editor.dataset.dni, name, coordinatorId, followerIds, sourceType, sourceId,
      crossfade: editor.querySelector('.sonos-preset-crossfade').checked, repeatAll, repeatOne,
      shuffle: editor.querySelector('.sonos-preset-shuffle').checked, volumes});
    payload.dispatchEvent(new Event('change', {bubbles: true}));
  """
  String openEditor = """
    const editor = this.closest('.sonos-preset-editor');
    const draft = this.presetDraft;
    editor.dataset.dni = draft.dni || '';
    editor.querySelector('.new-ui-group-toolbar-title').textContent = draft.dni ? 'Edit Sonos preset' : 'Create Sonos preset';
    editor.querySelector('.sonos-preset-name').value = draft.name || '';
    editor.querySelector('.sonos-preset-coordinator').value = draft.coordinatorId || '';
    const followers = draft.followerIds || [];
    editor.querySelectorAll('.sonos-preset-follower').forEach(input => { input.checked = followers.includes(input.value); });
    const type = draft.sourceType === 'playlist' ? 'playlist' : 'favorite';
    editor.querySelectorAll('.sonos-preset-source-type').forEach(input => { input.checked = input.value === type; });
    editor.querySelector('.sonos-preset-source-favorite-wrap').hidden = type !== 'favorite';
    editor.querySelector('.sonos-preset-source-playlist-wrap').hidden = type !== 'playlist';
    editor.querySelector('.sonos-preset-source-favorite').value = type === 'favorite' ? (draft.sourceId || '') : '';
    editor.querySelector('.sonos-preset-source-playlist').value = type === 'playlist' ? (draft.sourceId || '') : '';
    editor.querySelector('.sonos-preset-crossfade').checked = draft.crossfade !== false;
    editor.querySelector('.sonos-preset-repeat-all').checked = draft.repeatAll === true;
    editor.querySelector('.sonos-preset-repeat-one').checked = draft.repeatOne === true;
    editor.querySelector('.sonos-preset-shuffle').checked = draft.shuffle === true;
    const volumes = draft.volumes || {};
    editor.querySelectorAll('.sonos-preset-volume').forEach(input => {
      input.value = volumes[input.dataset.speaker] === undefined ? '' : volumes[input.dataset.speaker];
    });
    editor.querySelector('.sonos-preset-source-warning').hidden = !draft.sourceMissing;
    editor.querySelector('.sonos-preset-coordinator').onchange();
    const error = editor.querySelector('.sonos-preset-editor-error');
    if (error) error.hidden = true;
    editor.hidden = false;
    editor.querySelector('.sonos-preset-name').focus({preventScroll: true});
    editor.scrollIntoView({block: 'nearest'});
  """
  String sourceTypeChanged = """
    const editor = this.closest('.sonos-preset-editor');
    const playlist = this.value === 'playlist';
    editor.querySelector('.sonos-preset-source-favorite-wrap').hidden = playlist;
    editor.querySelector('.sonos-preset-source-playlist-wrap').hidden = !playlist;
    editor.querySelector('.sonos-preset-source-favorite').value = '';
    editor.querySelector('.sonos-preset-source-playlist').value = '';
    editor.querySelector('.sonos-preset-source-warning').hidden = true;
  """
  String repeatChanged = """
    const editor = this.closest('.sonos-preset-editor');
    if (!this.checked) return;
    const other = this.classList.contains('sonos-preset-repeat-all')
      ? editor.querySelector('.sonos-preset-repeat-one') : editor.querySelector('.sonos-preset-repeat-all');
    other.checked = false;
  """
  String markup = """
    <style>${editorStyle()}</style>
    <div class='new-ui-groups-card sonos-preset-editor' data-dni='${escapeHtml(dni)}'${visible ? '' : ' hidden'}
      onclick='event.stopPropagation()' oninput='event.stopPropagation()' onchange='event.stopPropagation()'>
      <span id='sonos-preset-editor-open' hidden onclick="${escapeHtml(openEditor)}"></span>
      <div class='new-ui-group-toolbar-container'>
        <div class='new-ui-group-toolbar'>
          <div class='new-ui-group-toolbar-title' role='heading' aria-level='3'>${title}</div>
        </div>
      </div>
      <div class='sonos-preset-editor-body'>
        <p class='sonos-preset-editor-error' role='alert'${error ? '' : ' hidden'}>${escapeHtml(error)}</p>
        <div class='sonos-preset-editor-grid'>
          <div class='sonos-preset-editor-fields'>
            <label><span>Preset name</span>
              <input type='text' class='sonos-preset-name' maxlength='64' autocomplete='off'
                onkeydown="if(event.key === 'Enter'){event.preventDefault();event.stopPropagation()}"
                value='${escapeHtml(visible ? draft.name : '')}'>
            </label>
            <label><span>Coordinator</span>
              <select class='sonos-preset-coordinator' onchange="${escapeHtml(rolesChangedScript())}">${coordinatorOptions}</select>
            </label>
          </div>
          <fieldset><legend>Followers</legend>
            <div class='sonos-preset-followers'>${followerBoxes ?: 'No speakers available.'}</div>
          </fieldset>
        </div>
        <fieldset class='sonos-preset-source'><legend>Source</legend>
          <div class='sonos-preset-source-toggle'>
            <label><input type='radio' class='sonos-preset-source-type' name='sonos-preset-source-type' value='favorite'${sourceType == 'favorite' ? ' checked' : ''} onchange="${escapeHtml(sourceTypeChanged)}"> Favorites</label>
            <label><input type='radio' class='sonos-preset-source-type' name='sonos-preset-source-type' value='playlist'${sourceType == 'playlist' ? ' checked' : ''} onchange="${escapeHtml(sourceTypeChanged)}"> Playlist</label>
          </div>
          <p class='sonos-preset-source-warning' role='alert'${missingSource ? '' : ' hidden'}>The saved source no longer exists in Sonos. Choose a replacement before saving.</p>
          <div class='sonos-preset-source-favorite-wrap'${sourceType == 'favorite' ? '' : ' hidden'}>${favoriteSelect}</div>
          <div class='sonos-preset-source-playlist-wrap'${sourceType == 'playlist' ? '' : ' hidden'}>${playlistSelect}</div>
        </fieldset>
        <fieldset class='sonos-preset-modes'><legend>Playback</legend>
          <label><input type='checkbox' class='sonos-preset-crossfade'${crossfade ? ' checked' : ''}> Crossfade</label>
          <label><input type='checkbox' class='sonos-preset-repeat-all'${repeatAll ? ' checked' : ''} onchange="${escapeHtml(repeatChanged)}"> Repeat All</label>
          <label><input type='checkbox' class='sonos-preset-repeat-one'${repeatOne ? ' checked' : ''} onchange="${escapeHtml(repeatChanged)}"> Repeat One</label>
          <label><input type='checkbox' class='sonos-preset-shuffle'${shuffle ? ' checked' : ''}> Shuffle</label>
        </fieldset>
        <table class='sonos-preset-volumes'>
          <thead><tr><th>Speaker</th><th>Volume (0-100)</th></tr></thead>
          <tbody>${volumeRows}</tbody>
        </table>
        <p class='sonos-preset-hint'>Leave a volume blank to keep that speaker's volume and mute as they are. A volume is applied before a muted speaker is unmuted.</p>
        <div class='sonos-preset-editor-actions'>
          <button type='button' class='sonos-preset-save' onclick="${escapeHtml(save)}">Save preset</button>
          <button type='button' onclick="this.closest('.sonos-preset-editor').hidden = true">Cancel</button>
        </div>
      </div>
    </div>
  """
  // Keep block elements adjacent in the Hubitat paragraph, just like the group table.
  return markup.readLines().collect { String line -> line.trim() }.join(' ').trim().replaceAll(/> +</, '><')
}

String rolesChangedScript() {
  return """
    const editor = this.closest('.sonos-preset-editor');
    const coordinator = editor.querySelector('.sonos-preset-coordinator').value;
    const followers = Array.from(editor.querySelectorAll('.sonos-preset-follower'));
    followers.forEach(input => {
      const isCoordinator = input.value === coordinator;
      input.closest('label').hidden = isCoordinator || (input.classList.contains('sonos-preset-follower-missing') && !input.checked);
      if (isCoordinator) input.checked = false;
    });
    editor.querySelectorAll('.sonos-preset-volume-row').forEach(row => {
      const id = row.dataset.speaker;
      const follower = followers.find(input => input.value === id);
      row.hidden = !(id === coordinator || (follower && follower.checked));
    });
  """.readLines().collect { String line -> line.trim() }.join(' ')
}

/**
 * A native customizable select (the browser's base-select appearance) whose options carry 24x24 artwork and
 * "Name - Number". Browsers without that support show the same options as plain readable text.
 */
String renderSourceSelect(String type, Map catalog, String selectedId) {
  String singular = type == 'playlist' ? 'playlist' : 'favorite'
  String label = type == 'playlist' ? 'Playlist' : 'Favorite'
  List<Map> records = catalog?.records instanceof List ? (List<Map>)catalog.records : []
  StringBuilder options = new StringBuilder("<option value=''>Choose a ${singular}</option>")
  records.each { Map record ->
    String id = record.id?.toString()
    if(!id) { return }
    String image = safeImageUrl(record.imageUrl?.toString())
    String art = image
        ? "<img class='sonos-preset-art' alt='' width='24' height='24' loading='lazy' src='${escapeHtml(image)}'>"
        : "<span class='sonos-preset-art sonos-preset-art-placeholder' aria-hidden='true'></span>"
    options.append("<option value='${escapeHtml(id)}'${id == selectedId ? ' selected' : ''}>${art}<span>${escapeHtml(sourceLabel(record.name?.toString(), id))}</span></option>")
  }
  String note = catalog?.ready == true ? (records.isEmpty() ? "<small>No ${singular}s were found in your Sonos library.</small>" : '')
      : "<small>Your Sonos ${singular}s have not loaded yet. Reopen this page after a speaker finishes loading them.</small>"
  return "<label><span>${label}</span><select class='sonos-preset-source-${type} sonos-preset-source-select'>${options}</select></label>${note}"
}

String listStyle() {
  return """
    .new-ui-groups-card {
      background: var(--surface-card, var(--surface-a, #fff));
      border: 1px solid var(--surface-border, #dedede);
      border-radius: 12px;
      box-shadow: 0 2px 10px rgba(25, 35, 55, .07);
      color: var(--text-color, #30343b);
      margin: 10px 0 18px;
      overflow: hidden;
    }
    #new-ui-group-table-wrapper { display: block; overflow-x: auto; padding: 0 !important; width: 100%; }
    .new-ui-group-toolbar {
      align-items: center; background: var(--surface-b, #f7f8fa); border-bottom: 1px solid var(--surface-border, #e5e7eb);
      display: flex; gap: 16px; justify-content: space-between; min-height: 60px; padding: 10px 18px; position: relative;
    }
    .new-ui-group-toolbar-title { font-size: 17px; font-weight: 650; left: 50%; position: absolute; text-align: center; transform: translateX(-50%); }
    .new-ui-group-toolbar-container { border-bottom: 1px solid var(--surface-border, #e5e7eb); }
    .new-ui-group-create-button {
      align-items: center; background: #4054b2; border: 1px solid #4054b2; border-radius: 8px; color: #fff; cursor: pointer;
      display: inline-flex; font-weight: 600; gap: 8px; line-height: 1.2; padding: 9px 13px;
    }
    .new-ui-group-create-button svg { height: 16px; width: 16px; }
    .new-ui-group-toolbar > div[style='display:inline-block'] { display: inline-block !important; margin-left: auto; position: relative; z-index: 1; }
    #new-ui-group-table {
      background-color: var(--surface-card, var(--surface-a, #fff)); border: 0; border-collapse: separate; border-spacing: 0;
      color: var(--text-color, #424242); min-width: 760px; table-layout: fixed; width: 100%;
    }
    #new-ui-group-table th, #new-ui-group-table td {
      background-color: var(--surface-card, var(--surface-a, #fff)); border-bottom: 1px solid var(--surface-border, #eee);
      font-size: 14px !important; padding: 12px 14px !important; text-align: center; vertical-align: middle;
    }
    #new-ui-group-table th { background-color: var(--surface-b, #f5f5f5); color: var(--text-color, #424242); font-weight: 500; white-space: nowrap; }
    #new-ui-group-table th.new-ui-group-name, #new-ui-group-table th.new-ui-group-coordinator, #new-ui-group-table th.new-ui-group-followers,
    #new-ui-group-table td.new-ui-group-name, #new-ui-group-table td.new-ui-group-coordinator, #new-ui-group-table td.new-ui-group-followers { text-align: left; }
    #new-ui-group-table td:first-child .form-group { display: none; }
    #new-ui-group-table .new-ui-group-action-cell { padding-left: 10px !important; padding-right: 10px !important; white-space: nowrap; }
    #new-ui-group-table .new-ui-group-name { overflow-wrap: anywhere; }
    #new-ui-group-table .new-ui-group-name a { color: #2196F3; text-decoration: none; }
    #new-ui-group-table tbody tr:last-child td { border-bottom: 0; }
    .new-ui-group-mobile-list { display: none; }
    .new-ui-group-mobile-record { text-align: center; padding: 12px 14px; border-bottom: 1px solid var(--surface-border, #eee); }
    .new-ui-group-mobile-title { font-size: 17px; line-height: 1.4; overflow-wrap: anywhere; }
    .new-ui-group-mobile-title a { color: #2196F3; text-decoration: none; }
    .new-ui-group-mobile-buttons { align-items: center; display: flex; flex-wrap: wrap; gap: 10px; justify-content: center; margin: 10px 0 12px; }
    .new-ui-group-mobile-buttons .form-group { display: none !important; }
    .new-ui-group-mobile-buttons .submitOnChange { align-items: center; border: 1px solid transparent; border-radius: 7px; display: inline-flex !important; font-size: 13px !important; font-weight: 600; min-height: 38px; padding: 9px 15px; }
    .new-ui-group-mobile-edit { background: #4054b2; border-color: #4054b2 !important; color: #fff !important; }
    .new-ui-group-mobile-delete { background: var(--surface-b, #fff); border-color: #d84a45 !important; color: #c83d38 !important; }
    .new-ui-mobile-field { margin-top: 5px; }
    .new-ui-mobile-label { color: var(--text-color-secondary, #6b7280); display: block; font-size: 12px; }
    @media (max-width: 640px) {
      #new-ui-group-table-wrapper { display: none !important; }
      .new-ui-group-mobile-list { display: block !important; }
      .new-ui-group-toolbar { align-items: stretch; flex-direction: column; gap: 10px; padding: 12px 14px !important; width: 100%; box-sizing: border-box; }
      .new-ui-group-toolbar > div[style='display:inline-block'] { display: block !important; margin: 0; width: 100%; }
      .new-ui-group-toolbar-title { align-self: center; left: auto; position: static; transform: none; }
      .new-ui-group-create-button { box-sizing: border-box; justify-content: center; margin: 0 auto; white-space: nowrap; width: 100%; }
    }
  """
}

String editorStyle() {
  return """
    .mdl-cell:has(input[name='settings[${EDITOR_PAYLOAD_SETTING}]']):not(:has(.mdl-cell input[name='settings[${EDITOR_PAYLOAD_SETTING}]'])) { display: none !important; }
    .sonos-preset-editor { white-space: normal; }
    .sonos-preset-editor [hidden], .sonos-preset-editor[hidden] { display: none !important; }
    .mdl-cell:has(.sonos-preset-editor[hidden]):not(:has(.mdl-cell .sonos-preset-editor[hidden])) { display: none !important; }
    .sonos-preset-editor .new-ui-group-toolbar { align-items: center; justify-content: center; }
    .sonos-preset-editor .new-ui-group-toolbar-title { position: static; transform: none; }
    .sonos-preset-editor-body { padding: 16px 18px; }
    .sonos-preset-editor-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; margin-bottom: 14px; }
    .sonos-preset-editor-fields { display: grid; align-content: start; gap: 14px; min-width: 0; }
    .sonos-preset-editor-fields > label, .sonos-preset-source label:has(select) { display: grid; gap: 6px; font-weight: 600; }
    .sonos-preset-editor :is(input[type='text'], input[type='number'], select) {
      box-sizing: border-box; width: 100%; padding: 9px 12px; min-height: 42px;
      border: 1px solid var(--surface-border, #c8cdd5); border-radius: 8px;
      background: var(--surface-a, #fff); color: inherit; font: inherit; font-weight: 400;
    }
    .sonos-preset-editor fieldset { min-width: 0; margin: 0 0 14px; padding: 8px 10px; border: 1px solid var(--surface-border, #c8cdd5); border-radius: 8px; }
    .sonos-preset-editor legend { padding: 0 5px; font-weight: 600; }
    .sonos-preset-followers { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(165px, 100%), 1fr)); gap: 4px 8px; }
    .sonos-preset-followers label, .sonos-preset-modes label, .sonos-preset-source-toggle label { display: flex; align-items: center; gap: 8px; min-height: 40px; padding: 0 8px; border-radius: 6px; cursor: pointer; }
    .sonos-preset-modes, .sonos-preset-source-toggle { display: flex; flex-wrap: wrap; gap: 4px 16px; }
    .sonos-preset-editor input[type='checkbox'], .sonos-preset-editor input[type='radio'] { accent-color: #4054b2; }
    .sonos-preset-volumes { width: 100%; border-collapse: collapse; }
    .sonos-preset-volumes th, .sonos-preset-volumes td { text-align: left; padding: 6px 8px; border-bottom: 1px solid var(--surface-border, #eee); }
    .sonos-preset-hint { color: var(--text-color-secondary, #6b7280); font-size: 13px; }
    .sonos-preset-editor-actions { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 10px; margin-top: 14px; }
    .sonos-preset-editor-actions button {
      cursor: pointer; font: inherit; font-weight: 600; min-height: 40px; padding: 8px 15px; color: inherit;
      background: var(--surface-b, #f7f8fa); border: 1px solid var(--surface-border, #c8cdd5); border-radius: 8px;
    }
    .sonos-preset-editor-actions .sonos-preset-save { color: #fff; background: #4054b2; border-color: #4054b2; }
    .sonos-preset-editor-error, .sonos-preset-source-warning { color: #a52822; background: #fff1f0; border-radius: 7px; padding: 9px 12px; }
    .sonos-preset-art { width: 24px; height: 24px; object-fit: cover; border-radius: 4px; vertical-align: middle; margin-right: 8px; }
    .sonos-preset-art-placeholder { display: inline-block; background: var(--surface-b, #e5e7eb); }
    @supports (appearance: base-select) {
      .sonos-preset-source-select, .sonos-preset-source-select::picker(select) { appearance: base-select; }
      .sonos-preset-source-select option { display: flex; align-items: center; gap: 8px; min-height: 32px; }
    }
    @media (max-width: 640px) { .sonos-preset-editor-grid { grid-template-columns: minmax(0, 1fr); } }
  """
}
