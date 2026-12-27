package dwinks.hubitat.stubs

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import com.hubitat.app.ChildDeviceWrapper
import com.hubitat.app.InstalledAppWrapper
import com.hubitat.hub.domain.Location

/**
 * Base class that supplies the bits of the Hubitat runtime an App or Driver
 * normally relies on so we can load and invoke Groovy code in plain JVM tests.
 * Test specs subclass this (or extend the values directly) to model state,
 * device behavior, and to assert what side-effects a method produced.
 *
 * The harness is intentionally simple: scheduling, subscriptions and events
 * are recorded into in-memory lists rather than fired. That lets a spec say
 * things like "after calling configure(), runEvery30Minutes('refresh') should
 * have been scheduled" without needing real time to pass.
 */
class HubitatScriptHarness extends Script {

  HubitatScriptHarness() {
    super()
  }

  HubitatScriptHarness(Binding binding) {
    super(binding)
  }

  /**
   * Generated Sonos release files hold their `static final` values in one map instead of
   * fields. Let specs keep reading `script.NAME`; the generator verifies that the script
   * itself has no such reads left.
   */
  Object propertyMissing(String name) {
    java.lang.reflect.Field constants = getClass().declaredFields.find { it.name == 'SAC_CONSTANTS' }
    if (constants != null) {
      constants.accessible = true
      Map values = constants.get(null) as Map
      if (values.containsKey(name)) { return values[name] }
    }
    throw new MissingPropertyException(name, getClass())
  }

  /** Settings UI values - tests pre-populate this Map. */
  Map<String, Object> settings = [:]

  /** Mutable runtime state - tests assert on this Map after invocations. */
  Map<String, Object> state = [:]

  /** Atomic state - immediate persistence, also a Map on Hubitat. */
  Map<String, Object> atomicState = [:]

  /** Per-call recordings the spec can assert against. */
  List<Map> events = []
  List<Map> locationEvents = []
  List<Map> childEvents = []
  List<List> scheduled = []      // [[secondsOrMs, methodName, opts]]
  List<List> cronSchedules = []  // [[expr, method]]
  List<List> recurring = []      // [[every, method]]
  List<List> subscriptions = []  // [[target, attr, handler]]
  List<String> unschedules = []  // method names (or '__all__')
  List<String> logs = []         // human-readable log lines
  List<Object> hubCommands = []  // HubAction/HubMultiAction instances
  Map<String, Object> updatedSettings = [:]
  List<List> pageHrefs = []      // rendered page navigation links

  /** Mock device. Tests set this via {@code device = new MockDevice(...)}. */
  MockDevice device = new MockDevice()
  MockApp app = new MockApp()
  MockLog log = new MockLog(this)
  Location location = new Location()
  String hubUID = 'TEST-HUB-UID'
  Object zwave = new MockZWave()

  /** Optional override for asynchttp callback responses (path -> response map). */
  Map<String, Object> httpResponses = [:]

  // ----- Required Script overrides -----
  @Override
  Object run() { null }

  // ----- Scheduling / subscription stubs -----
  void runIn(Number seconds, String method, Map opts = [:]) {
    scheduled << [seconds, method, opts]
  }

  void runInMillis(Number ms, String method, Map opts = [:]) {
    scheduled << [ms, method, opts]
  }

  void schedule(String cron, String method) {
    cronSchedules << [cron, method]
  }

  void runEvery1Minute(String method)  { recurring << ['1m', method] }
  void runEvery5Minutes(String method) { recurring << ['5m', method] }
  void runEvery10Minutes(String method) { recurring << ['10m', method] }
  void runEvery15Minutes(String method) { recurring << ['15m', method] }
  void runEvery30Minutes(String method) { recurring << ['30m', method] }
  void runEvery1Hour(String method)    { recurring << ['1h', method] }
  void runEveryHour(String method)     { recurring << ['1h', method] }
  void runEvery3Hours(String method)   { recurring << ['3h', method] }

  void unschedule()             { unschedules << '__all__' }
  void unschedule(String method) { unschedules << method }

  void subscribe(Object target, String attribute, String handler) {
    subscriptions << [target, attribute, handler]
  }
  void subscribe(Object target, String attribute, Closure handler) {
    subscriptions << [target, attribute, handler]
  }
  void subscribe(Object target, String handler) {
    subscriptions << [target, null, handler]
  }
  void unsubscribe()              { subscriptions.clear() }
  void unsubscribe(Object target) { subscriptions.removeAll { it[0] == target } }
  void unsubscribe(Object target, String attribute, String handler) { subscriptions.removeAll { it == [target, attribute, handler] } }

  // ----- Event stubs -----
  void sendEvent(Map event) { events << event }
  void sendLocationEvent(Map event) { locationEvents << event }
  /** Optional hook so a spec can apply app-level sendEvent(dni, map) to its child device doubles. */
  Closure childEventSink
  void sendEvent(Object dev, Map event) {
    childEventSink?.call(dev, event)
    childEvents << ([device: dev] + event)
  }

  // ----- HTTP stubs (capture rather than execute) -----
  List<Map> asyncCalls = []
  void asynchttpGet(String callback, Map params, Map data = null)  { asyncCalls << [verb: 'GET', cb: callback, params: params, data: data] }
  void asynchttpPost(String callback, Map params, Map data = null) { asyncCalls << [verb: 'POST', cb: callback, params: params, data: data] }
  void asynchttpPut(String callback, Map params, Map data = null)  { asyncCalls << [verb: 'PUT', cb: callback, params: params, data: data] }
  void asynchttpPatch(String callback, Map params, Map data = null) { asyncCalls << [verb: 'PATCH', cb: callback, params: params, data: data] }
  void asynchttpDelete(String callback, Map params, Map data = null) { asyncCalls << [verb: 'DELETE', cb: callback, params: params, data: data] }
  void asynchttpHead(String callback, Map params, Map data = null) { asyncCalls << [verb: 'HEAD', cb: callback, params: params, data: data] }

  // ----- JSON helpers (real implementations) -----
  Object parseJson(String s)        { new JsonSlurper().parseText(s) }
  String  prettyJson(Object input)  { JsonOutput.prettyPrint(JsonOutput.toJson(input)) }

  // ----- Settings/access stubs -----
  // Note: real Hubitat scripts often provide their own tryCreateAccessToken()
  // which calls into the platform's createAccessToken(). Our harness supplies
  // createAccessToken() so those user-defined wrappers work.
  String createAccessToken() { state.accessToken = 'test-token-123'; state.accessToken }
  String getFullLocalApiServerUrl() { 'http://hub.local/apps/api/1' }
  String getApiServerUrl()          { 'https://cloud.hubitat.com' }
  String getHubUID()                { 'TEST-HUB-UID' }

  // ----- Child device stubs (override in spec for richer behavior) -----
  List<MockDevice> children = []
  List<MockDevice> getChildDevices() { children }
  Object getChildDevice(String dni) { children.find { it.deviceNetworkId == dni } }
  /** Properties passed to each addChildDevice call, so specs can assert what existed at creation. */
  List<Map> addedChildProperties = []
  MockDevice addChildDevice(String namespace, String typeName, String dni, Map props = [:]) {
    addedChildProperties << new LinkedHashMap(props)
    MockDevice d = new MockDevice(deviceNetworkId: dni, displayName: props.label ?: typeName, properties: props.properties ?: [:])
    d.deviceNetworkId = dni
    (props.data instanceof Map ? (Map)props.data : [:]).each { Object key, Object value -> d.dataValues[key.toString()] = value?.toString() }
    children << d
    d
  }
  void deleteChildDevice(String dni) { children.removeAll { it.deviceNetworkId == dni } }

  // ----- Misc Hubitat helpers commonly referenced -----
  String getMACFromIP(String ip) { "AA:BB:CC:DD:EE:${ip.hashCode() & 0xFF as String}" }
  /** Days since the Unix epoch. Mirrors UtilitiesAndLoggingLibrary.nowDays(). */
  double nowDays() { System.currentTimeMillis() / 86400000d }
  /** Hubitat's now() returns current millis. */
  long   now() { System.currentTimeMillis() }
  String zwaveSecureEncap(String command) { "secure:${command}" }
  String zwaveSecureEncap(hubitat.zwave.Command command) { "secure:${command.formatted}" }
  List<String> delayBetween(List<String> commands, Number delay) { commands }
  void sendHubCommand(Object command) { hubCommands << command }
  void pauseExecution(Object milliseconds) { }
  void href(Object... args) { pageHrefs << args.toList() }
  List<MockInstalledApp> getChildApps() { app.childApps }

  // ----- Setting updaters -----
  void updateSetting(String name, Map opts) { updatedSettings[name] = opts.value }
  void updateSetting(String name, Object value) { updatedSettings[name] = value }

  /** Hubitat app preference helper used to render appButtonHandler actions. */
  String buttonLink(String buttonName, String linkText, String color = '#1A77C9',
      String stateAttribute = '', String ariaLabel = '', String font = '1em', String tooltip = '') {
    String safeAriaLabel = ariaLabel ? " aria-label='${ariaLabel}'" : ''
    String safeTooltip = tooltip ? " title='${tooltip}'" : ''
    return "<div class='form-group'><input type='hidden' name='${buttonName}.type' value='button'></div>" +
        "<div style='display:inline-block'><div class='submitOnChange' role='button' tabindex='0'${safeAriaLabel}${safeTooltip} onclick='buttonClick(this)' style='color:${color};cursor:pointer;font-size:${font}'>${linkText}</div></div>" +
        "<input type='hidden' name='settings[${buttonName}]' value=''>"
  }
}

/** Tiny mock for the {@code log.*} object used pervasively in Hubitat code. */
class MockLog {
  HubitatScriptHarness harness
  MockLog(HubitatScriptHarness h) { this.harness = h }
  void debug(Object m) { harness.logs << "DEBUG ${m}" }
  void info (Object m) { harness.logs << "INFO ${m}" }
  void warn (Object m) { harness.logs << "WARN ${m}" }
  void error(Object m) { harness.logs << "ERROR ${m}" }
  void trace(Object m) { harness.logs << "TRACE ${m}" }
}

/** Stand-in for a Hubitat DeviceWrapper - tests can pre-populate currentStates. */
class MockDevice extends ChildDeviceWrapper {
  String deviceNetworkId = 'TEST-DNI'
  String displayName = 'Test Device'
  String label = 'Test Device'
  String name = 'Test Device'
  Long id = 1L
  Map<String, Object> properties = [:]
  Map<String, String> dataValues = [:]
  Map<String, Object> currentValues = [:]
  Map<String, Object> updatedSettings = [:]
  List<Map> events = []

  Object currentValue(String n, boolean skipCache = false) { currentValues[n] }
  void   updateSetting(String n, Object v) { updatedSettings[n] = v }
  void   updateSetting(String n, Map opts) { updatedSettings[n] = opts.value }
  void   setDeviceNetworkId(String dni)    { this.deviceNetworkId = dni }
  String getDeviceNetworkId() { deviceNetworkId }
  String getDisplayName()     { displayName }
  String getLabel()           { label }
  String getName()            { name }
  Long   getId()              { id }
  String getDataValue(String name) { dataValues[name] }
  Map<String,String> getData() { dataValues }
  void updateDataValue(String name, String value) { dataValues[name] = value }
  void removeDataValue(String name) { dataValues.remove(name) }
  void sendEvent(Map event) {
    events << event
    if(event?.name) { currentValues[event.name as String] = event.value }
  }
  void applyStateBatch(String jsonAttributes) {
    Map attributes = (Map)new JsonSlurper().parseText(jsonAttributes)
    attributes.each { Object name, Object value ->
      if(name != null && value != null) { sendEvent(name: name.toString(), value: value) }
    }
  }
  List<Map> getCurrentStates() {
    currentValues.collect { String n, Object v -> [name: n, value: v] }
  }
  void deleteCurrentState(String n) { currentValues.remove(n) }
  void clearSetting(String name) { updatedSettings.remove(name) }
  Object getSetting(String name) { updatedSettings[name] }
}

/** Stand-in for an InstalledAppWrapper. */
class MockApp {
  Long id = 42L
  String label = 'Test App'
  List children = []
  List<MockInstalledApp> childApps = []
  List<Map> events = []
  Map<String, Object> updatedSettings = [:]
  String getId() { id?.toString() }
  String getLabel() { label }
  void updateLabel(String value) { label = value }
  List getChildDevices() { children }
  Object getChildDevice(String dni) { children.find { it?.deviceNetworkId == dni } }
  void deleteChildDevice(String dni) { children.removeAll { it?.deviceNetworkId == dni } }
  void updateSetting(String name, Map opts) { updatedSettings[name] = opts.value }
  void updateSetting(String name, Object value) { updatedSettings[name] = value }
  void removeSetting(String name) { updatedSettings.remove(name) }
  void sendEvent(Map event) { events << event }
  /** Records the properties of each created child device, like HubitatScriptHarness.addChildDevice. */
  List<Map> addedChildProperties = []
  MockDevice addChildDevice(String namespace, String typeName, String dni, Map props = [:]) {
    addedChildProperties << new LinkedHashMap(props)
    MockDevice device = new MockDevice(deviceNetworkId: dni, displayName: props.label ?: typeName, label: props.label ?: typeName,
        name: props.name ?: typeName)
    device.deviceNetworkId = dni
    children << device
    return device
  }
  MockInstalledApp addChildApp(String namespace, String name, String childLabel, Map properties = [:]) {
    MockInstalledApp existing = childApps.find { MockInstalledApp child -> child.name == name }
    if(existing) { return existing }
    MockInstalledApp child = new MockInstalledApp(id: (134L + childApps.size()) as Long,
        namespace: namespace, name: name, label: childLabel)
    childApps.add(child)
    return child
  }
}

/** Stand-in for a child InstalledAppWrapper. */
class MockInstalledApp extends InstalledAppWrapper {
  String namespace = ''
  String name = ''
  String getName() { name }
}

/** Minimal dynamic Z-Wave factory used by driver behavior tests. */
class MockZWave {
  MockAssociationV2 associationV2 = new MockAssociationV2()
  MockAssociationGrpInfoV1 associationGrpInfoV1 = new MockAssociationGrpInfoV1()
  MockConfigurationV1 configurationV1 = new MockConfigurationV1()

  Object parse(String description, Map versions = [:]) { null }
}

/** Minimal Configuration V1 command factory used by parameter-control tests. */
class MockConfigurationV1 {
  hubitat.zwave.Command configurationSet(Map arguments) {
    new hubitat.zwave.Command(formatted: "configurationSet:${arguments.parameterNumber}:${arguments['size']}:${arguments.scaledConfigurationValue}")
  }

  hubitat.zwave.Command configurationGet(Map arguments) {
    new hubitat.zwave.Command(formatted: "configurationGet:${arguments.parameterNumber}")
  }
}

/** Minimal Association V2 command factory used by driver behavior tests. */
class MockAssociationV2 {
  Boolean nullFormats = false

  hubitat.zwave.Command associationGroupingsGet() {
    new hubitat.zwave.Command(formatted: 'associationGroupingsGet', nullFormat: nullFormats)
  }

  hubitat.zwave.Command associationSet(Map arguments) {
    new hubitat.zwave.Command(formatted: "associationSet:${arguments.groupingIdentifier}:${arguments.nodeId}", nullFormat: nullFormats)
  }

  hubitat.zwave.Command associationRemove(Map arguments) {
    new hubitat.zwave.Command(formatted: "associationRemove:${arguments.groupingIdentifier}:${arguments.nodeId}", nullFormat: nullFormats)
  }

  hubitat.zwave.Command associationGet(Map arguments) {
    new hubitat.zwave.Command(formatted: "associationGet:${arguments.groupingIdentifier}", nullFormat: nullFormats)
  }
}

/** Minimal Association Group Information V1 command factory. */
class MockAssociationGrpInfoV1 {
  Boolean nullCommands = false

  hubitat.zwave.Command associationGroupNameGet(Map arguments) {
    nullCommands ? null : new hubitat.zwave.Command(formatted: "associationGroupNameGet:${arguments.groupingIdentifier}")
  }

  hubitat.zwave.Command associationGroupCommandListGet(Map arguments) {
    nullCommands ? null : new hubitat.zwave.Command(formatted: "associationGroupCommandListGet:${arguments.groupingIdentifier}")
  }
}
