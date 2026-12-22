package dwinks.hubitat.functional

import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.ScriptLoader
import groovy.json.JsonOutput
import spock.lang.Specification

/** The Presets child app: editor rendering, escaping, validation and the hand-off to the parent app. */
class SonosAdvancedPresetsAppSpec extends Specification {

  static class FakeParent {
    List<Map> saved = []
    List<String> deleted = []
    Map saveResult = [ok: true]
    Map snapshot = [
      players: ['P1': 'Kitchen <i>', 'P2': 'Den'],
      favorites: [ready: true, records: [[id: '7', name: 'Jazz <b>', imageUrl: 'http://x/a.png'], [id: '8', name: 'Rock', imageUrl: 'javascript:alert(1)']]],
      playlists: [ready: false, records: []],
      presets: []
    ]
    Map getPresetSnapshot() { return snapshot }
    Map savePreset(Map request) { saved << request; return saveResult }
    Map deletePreset(String dni) { deleted << dni; return [ok: true] }
  }

  HubitatScriptHarness app
  FakeParent parent

  def setup() {
    app = ScriptLoader.load(new File('../Apps/SonosAdvancedPresetsApp.groovy'))
    parent = new FakeParent()
    app.metaClass.getParent = { -> parent }
    app.state.clear()
    app.settings.clear()
  }

  private Map goodDraft(Map overrides = [:]) {
    return [dni: '', name: 'Morning', coordinatorId: 'P1', followerIds: ['P2'], sourceType: 'favorite', sourceId: '7',
      crossfade: true, repeatAll: true, repeatOne: false, shuffle: false, volumes: [P1: '30', P2: '']] + overrides
  }

  def "the editor defaults to favorites, crossfade and repeat all, with blank volumes"() {
    when:
    String html = app.renderPresetEditor(parent.snapshot, [:], false, null)

    then:
    html.contains("class='sonos-preset-crossfade' checked")
    html.contains("class='sonos-preset-repeat-all' checked")
    !html.contains("class='sonos-preset-repeat-one' checked")
    !html.contains("class='sonos-preset-shuffle' checked")
    html.contains("value='favorite' checked")
    html.contains("placeholder='Unchanged' value=''")
    !html.contains("<option value='7' selected")
  }

  def "a follower whose speaker is gone stays in the editor until it is unchecked"() {
    given: 'a saved preset whose follower P9 no longer has a device'
    parent.snapshot.presets = [[dni: 'DNI-1', name: 'Morning', valid: true,
      config: [coordinatorId: 'P1', followerIds: ['P9'], sourceType: 'favorite', sourceId: '7', volumes: [P9: 20]]]]

    when: 'the page renders the hidden editor the Edit button opens'
    String closed = app.renderPresetEditor(parent.snapshot, [:], false, null)

    then: 'it has a box for P9, marked not available and unchecked until that preset is opened'
    closed.contains("class='sonos-preset-follower sonos-preset-follower-missing' value='P9' onchange")
    closed.contains('P9 (not available)')
    !closed.contains("<option value='P9'")

    when: 'a rejected save reopens the editor with P9 still selected'
    String open = app.renderPresetEditor(parent.snapshot, goodDraft(dni: 'DNI-1', followerIds: ['P9']), true, 'Speaker P9 is not available.')

    then:
    open.contains("class='sonos-preset-follower sonos-preset-follower-missing' value='P9' checked onchange")
  }

  def "source options show Name - Number, escape names and reject non-http artwork"() {
    when:
    String html = app.renderPresetEditor(parent.snapshot, [:], false, null)

    then:
    html.contains('Jazz &lt;b&gt; - 7')
    html.contains('Rock - 8')
    html.contains("src='http://x/a.png'")
    !html.contains('javascript:alert')
    html.contains('Kitchen &lt;i&gt;')
    !html.contains('Kitchen <i>')
    html.contains('have not loaded yet')
  }

  def "a valid submitted draft reaches the parent with plain types"() {
    given:
    app.settings.presetEditorPayload = JsonOutput.toJson(goodDraft())

    when:
    app.consumePresetSave()

    then:
    parent.saved.size() == 1
    parent.saved[0].name == 'Morning'
    parent.saved[0].volumes == [P1: '30', P2: '']
    app.state.presetMessage == 'Preset created.'
    app.state.presetEditorDraft == null
  }

  def "invalid drafts never reach the parent and reopen the editor with the reason"() {
    given:
    app.settings.presetEditorPayload = JsonOutput.toJson(goodDraft(overrides))

    when:
    app.consumePresetSave()

    then:
    parent.saved.isEmpty()
    app.state.presetEditorError.contains(message)
    ((Map)app.state.presetEditorDraft).name == (overrides.containsKey('name') ? overrides.name : 'Morning')

    where:
    overrides                                      | message
    [name: '']                                     | 'Enter a preset name.'
    [coordinatorId: '']                            | 'Choose one coordinator.'
    [followerIds: ['P1']]                          | 'cannot also be a follower'
    [sourceType: 'radio']                          | 'Choose Favorites or Playlist.'
    [sourceId: '']                                 | 'Choose a favorite or playlist.'
    [repeatAll: true, repeatOne: true]             | 'cannot both be on'
  }

  @spock.lang.Unroll
  def "malformed or oversized payloads are treated as missing fields"() {
    given:
    app.settings.presetEditorPayload = payload

    when:
    app.consumePresetSave()

    then:
    parent.saved.isEmpty()
    app.state.presetEditorError

    where:
    payload << ['{not json', '{"name":"' + ('x' * 20000) + '"}']
  }

  def "a parent rejection keeps the draft and shows its errors"() {
    given:
    parent.saveResult = [ok: false, errors: ['The source no longer exists.']]
    app.settings.presetEditorPayload = JsonOutput.toJson(goodDraft())

    when:
    app.consumePresetSave()

    then:
    app.state.presetEditorError == 'The source no longer exists.'
    app.state.presetEditorDraft
  }

  def "delete needs confirmation and removes only after it"() {
    when:
    app.appButtonHandler('presetDelete|DNI-1')

    then:
    parent.deleted.isEmpty()
    app.state.pendingPresetDelete == 'DNI-1'

    when:
    app.appButtonHandler('btnConfirmPresetDelete|DNI-1')

    then:
    parent.deleted == ['DNI-1']
    app.state.pendingPresetDelete == null
  }

  def "a confirmation deletes the preset it showed even when another tab asked to delete a different one"() {
    given: 'tab A shows the confirmation for DNI-1, then tab B asks to delete DNI-2'
    app.appButtonHandler('presetDelete|DNI-1')
    app.appButtonHandler('presetDelete|DNI-2')

    when: 'tab A confirms'
    app.appButtonHandler('btnConfirmPresetDelete|DNI-1')

    then: 'DNI-1 is deleted and the request for DNI-2 is still pending'
    parent.deleted == ['DNI-1']
    app.state.pendingPresetDelete == 'DNI-2'
  }

  def "cancelling a delete removes nothing"() {
    when:
    app.appButtonHandler('presetMobileDelete|DNI-2')
    app.appButtonHandler('btnCancelPresetDelete')

    then:
    parent.deleted.isEmpty()
    app.state.pendingPresetDelete == null
  }

  def "the list flags invalid and missing-source presets and escapes names"() {
    given:
    Map snapshot = parent.snapshot + [presets: [
      [dni: 'D1', name: 'A <script>', valid: true, errors: [], sourceStatus: 'missing', sourceName: null,
       config: [coordinatorId: 'P1', followerIds: [], sourceType: 'favorite', sourceId: '99']],
      [dni: 'D2', name: 'Broken', valid: false, errors: ['Bad.'], config: [:]]
    ]]

    when:
    String html = app.renderPresetListCard(snapshot)

    then:
    html.contains('A &lt;script&gt;')
    !html.contains('A <script>')
    html.contains('Missing source')
    html.contains('Invalid')
    html.contains('None - standalone')
  }

  def "a rejected draft is shown once, so cancelling it and reopening the page does not bring it back"() {
    given:
    List<String> paragraphs = []
    app.metaClass.dynamicPage = { Map args, Closure body -> body.call(); return args }
    app.metaClass.section = { Closure body -> body.call() }
    app.metaClass.paragraph = { Object text -> paragraphs << text.toString() }
    app.metaClass.input = { Object... args -> null }
    app.state.presetEditorDraft = goodDraft(name: 'Rejected')
    app.state.presetEditorError = 'The source no longer exists.'

    when: 'the page renders after the rejected save'
    app.mainPage()

    then:
    paragraphs.any { String html -> html.contains("value='Rejected'") && html.contains('The source no longer exists.') }
    app.state.presetEditorDraft == null
    app.state.presetEditorError == null

    when: 'the user cancels and opens the page again'
    paragraphs.clear()
    app.mainPage()

    then:
    !paragraphs.any { String html -> html.contains("value='Rejected'") }
  }

  def "an unreachable parent renders an empty page"() {
    given:
    app.metaClass.getParent = { -> null }

    when:
    Map snapshot = app.loadSnapshot()

    then:
    snapshot.presets == []
  }
}
