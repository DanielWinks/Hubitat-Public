package dwinks.hubitat.functional

import dwinks.hubitat.stubs.HubitatScriptHarness
import dwinks.hubitat.stubs.ScriptLoader
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.util.XmlSlurper
import groovy.util.slurpersupport.GPathResult
import hubitat.scheduling.AsyncResponse
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.time.Instant
import org.apache.commons.lang3.StringEscapeUtils
import spock.lang.Shared
import spock.lang.Specification

class SonosAdvPlayerSpec extends Specification {

  @Shared HubitatScriptHarness driver
  @Shared List<String> websocketMessages = []
  @Shared List<Map> rawConnections = []
  @Shared List<Map> parentPlayerUpdates = []
  @Shared List<Map> parentPlayerRequests = []
  @Shared List<Map> parentPlayerPresence = []
  @Shared List<Map> parentPlayerCommands = []
  @Shared List<List> websocketConnections = []
  @Shared List<String> rawRequests = []
  @Shared Object rawSocket

  void seedUpnpFavorite(String favoriteId, String uri = "x-sonos-http:song%3a${favoriteId}.mp4?sid=204&flags=8232&sn=9") {
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.getFavoritesMap()["test-${favoriteId}"] = [id: favoriteId, name: "Favorite ${favoriteId}",
      service: 'Apple Music', upnpUri: uri,
      upnpMetadata: '<DIDL-Lite><item id="10032028song%3a' + favoriteId + '"><dc:title>Favorite ' + favoriteId + '</dc:title></item></DIDL-Lite>',
      resourceObjectId: '10032028song%3a' + favoriteId, matchObjectId: favoriteId]
  }

  void seedUpnpPlaylist(String playlistId) {
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.getPlaylistsMap()[playlistId] = [id: playlistId, objectId: "SQ:${playlistId}", name: "Playlist ${playlistId}",
      upnpUri: "file:///jffs/settings/savedqueues.rsq#${playlistId}", upnpMetadata: null]
  }


  void seedContainerFavorite(String favoriteId) {
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.getFavoritesMap()["container-${favoriteId}"] = [id: favoriteId, name: "Container ${favoriteId}",
      upnpUri: "x-rincon-cpcontainer:1006206cplaylist%3apl.${favoriteId}?sid=204&flags=8300&sn=9",
      upnpMetadata: '<DIDL-Lite><item id="1006206cplaylist%3apl.' + favoriteId + '"><dc:title>Container ' + favoriteId +
        '</dc:title><upnp:class>object.container.playlistContainer</upnp:class></item></DIDL-Lite>']
  }

  /** Answer each queue-load step with success until the final SetAVTransportURI(queue) request is sent. */
  Map driveQueueLoad() {
    Map call = driver.asyncCalls.last()
    while(call.cb == 'mediaQueueLoadSoapCallback') {
      driver.mediaQueueLoadSoapCallback(new AsyncResponse(status: 200, data: ''), call.data)
      call = driver.asyncCalls.last()
    }
    return call
  }

  void seedGroupTopology(String coordinatorId, Map<String, String> hostByPlayer) {
    driver.zgtMemberHostByPlayerId.clear()
    hostByPlayer.each { String playerId, String host -> driver.zgtMemberHostByPlayerId[playerId] = "${host}:1400" }
    driver.device.currentValues.groupCoordinatorId = coordinatorId
  }

  def "local SOAP helpers build requests without mutating service defaults"() {
    given:
    java.lang.reflect.Field serviceField = driver.getClass().getDeclaredField('RenderingControl')
    serviceField.setAccessible(true)
    Map service = (Map)serviceField.get(driver)
    Map originalArguments = new LinkedHashMap(service.actions.SetVolume.arguments)

    when:
    Map first = driver.getSoapActionParams('192.168.1.50:1400', service, 'SetVolume', [DesiredVolume: 37, InstanceID: 0, Channel: 'Master'])
    Map second = driver.getSoapActionParams('192.168.1.50:1400', service, 'SetVolume', [DesiredVolume: 82, InstanceID: 0, Channel: 'Master'])

    then:
    first.uri == 'http://192.168.1.50:1400/MediaRenderer/RenderingControl/Control'
    first.headers.SOAPAction == 'urn:schemas-upnp-org:service:RenderingControl:1#SetVolume'
    first.contentType == 'text/xml'
    first.body.contains('<DesiredVolume>37</DesiredVolume>')
    second.body.contains('<DesiredVolume>82</DesiredVolume>')
    !second.body.contains('<DesiredVolume>37</DesiredVolume>')
    service.actions.SetVolume.arguments == originalArguments
    driver.parseSonosMessageXML('<Event><title>A &amp; B</title></Event>').getAt('title').text() == 'A & B'
    driver.parseSonosMessageXML('<Event><title>A &lt; B &gt; C &quot;D&quot; &apos;E&apos;</title></Event>').getAt('title').text() == 'A < B > C "D" \'E\''
  }

  def "track position time parser handles valid and invalid Sonos timestamps"() {
    expect:
    driver.parseSonosTimeMillis('00:01:05') == 65000L
    driver.parseSonosTimeMillis('01:02:03.250') == 3723250L
    driver.parseSonosTimeMillis('NOT_IMPLEMENTED') == null
    driver.parseSonosTimeMillis('00:61:00') == null
    driver.parseSonosTimeMillis('bad') == null
  }

  def "enabled track position polling issues GetPositionInfo and publishes parsed position"() {
    given:
    driver.settings.enableTrackPositionUpdates = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><CurrentTrackURI val="x-sonos-http:song%3a1.mp4"/>'))

    when:
    driver.queryTrackPosition(driver.scheduled.find { it[1] == 'queryTrackPosition' }[2].data)
    Map call = driver.asyncCalls.last()
    driver.trackPositionSoapCallback(new AsyncResponse(status: 200, data:
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><Track>1</Track><TrackURI>x-sonos-http:song%3a1.mp4</TrackURI><RelTime>00:01:05</RelTime></u:GetPositionInfoResponse></s:Body></s:Envelope>'), call.data)

    then:
    call.params.headers.SOAPAction.endsWith('#GetPositionInfo')
    driver.device.currentValues.trackPosition == 65L
    driver.getLastTransportPlaybackSnapshot().positionMillis == 65000L
    driver.device.currentValues.trackPositionUpdated != null
    driver.scheduled.any { List row -> row[1] == 'queryTrackPosition' }

    when: 'a new queue item with the same URI starts before the next sample returns'
    driver.queryTrackPosition([token: driver.runtimeState.trackPositionPollToken])
    Map late = driver.asyncCalls.last()
    driver.handleAvtNotification(avtBody('<CurrentTrack val="2"/>'))
    driver.trackPositionSoapCallback(new AsyncResponse(status: 200, data:
        '<Envelope><Body><GetPositionInfoResponse><Track>1</Track><RelTime>00:01:12</RelTime></GetPositionInfoResponse></Body></Envelope>'), late.data)

    then:
    driver.getLastTransportPlaybackSnapshot().positionMillis == null
    driver.runtimeState.transportStatusSnapshot.itemId == null
    driver.device.currentValues.trackPosition == 0L
    driver.runtimeState.trackPositionPollToken != late.data.requestToken
  }

  def "position poll deadline survives repeated AVT and a lost callback; pause retires ownership"() {
    given:
    driver.settings.enableTrackPositionUpdates = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    String body = avtBody('<TransportState val="PLAYING"/><CurrentTrackURI val="song"/>')
    driver.handleAvtNotification(body)
    String first = driver.runtimeState.trackPositionPollToken

    when:
    driver.handleAvtNotification(body)
    driver.queryTrackPosition([token: first])
    Map lost = driver.asyncCalls.last().data
    driver.queryTrackPosition([token: lost.requestToken])
    String replacement = driver.runtimeState.trackPositionPollToken
    driver.trackPositionSoapCallback(new AsyncResponse(status: 500), lost)

    then:
    driver.asyncCalls.count { it.cb == 'trackPositionSoapCallback' } == 2
    replacement != lost.requestToken
    driver.runtimeState.trackPositionPollToken == replacement

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PAUSED_PLAYBACK"/>'))
    driver.queryTrackPosition([token: replacement])

    then:
    driver.runtimeState.trackPositionPollToken == null
    driver.asyncCalls.count { it.cb == 'trackPositionSoapCallback' } == 2
  }

  def "late status query cannot restart polling after a newer pause"() {
    given:
    driver.settings.enableTrackPositionUpdates = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.getPlaybackStatus()
    Map query = driver.asyncCalls.last().data
    driver.handleAvtNotification(avtBody('<TransportState val="PAUSED_PLAYBACK"/>'))

    when:
    driver.transportStatusSoapCallback(new AsyncResponse(status: 200, data:
      '<Envelope><Body><GetTransportInfoResponse><CurrentTransportState>PLAYING</CurrentTransportState></GetTransportInfoResponse></Body></Envelope>'), query)

    then:
    driver.runtimeState.transportStatusSnapshot.playbackState == 'PLAYBACK_STATE_PAUSED'
    driver.runtimeState.trackPositionPollToken == null
  }

  def "position dispatch failure relinquishes the request and arms the next poll"() {
    given:
    driver.settings.enableTrackPositionUpdates = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.runtimeState.transportStatusSnapshot = [playbackState: 'PLAYBACK_STATE_PLAYING']
    driver.runtimeState.lastTransportPlaybackSnapshot = [trackUri: 'song']
    driver.metaClass.postAsyncHttp = { String callback, Map params, Map data -> throw new IOException('offline') }

    when:
    driver.queryTrackPosition()

    then:
    driver.scheduled.last()[0] == 5
    driver.scheduled.last()[2].data.token == driver.runtimeState.trackPositionPollToken
    driver.logs.any { it.contains('Could not dispatch position poll') }
  }

  def "pre-Next GetPositionInfo cannot confirm skip or poison position snapshot and track change clears positionObservedAt"() {
    given:
    driver.settings.enableTrackPositionUpdates = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><CurrentTrack val="1"/><CurrentTrackURI val="x-sonos-http:song%3a1.mp4"/>'))
    driver.queryTrackPosition([token: driver.runtimeState.trackPositionPollToken])
    Map initialPoll = driver.asyncCalls.last()
    driver.trackPositionSoapCallback(new AsyncResponse(status: 200, data:
        '<Envelope><Body><GetPositionInfoResponse><Track>1</Track><TrackURI>x-sonos-http:song%3a1.mp4</TrackURI><RelTime>00:01:00</RelTime></GetPositionInfoResponse></Body></Envelope>'), initialPoll.data)
    driver.queryTrackPosition([token: driver.runtimeState.trackPositionPollToken])
    Map preNextPoll = driver.asyncCalls.last()

    when: 'Next is dispatched before the in-flight GetPositionInfo returns a smaller elapsed time'
    driver.enqueueTransportCommand('skipToNextTrack')
    driver.drainTransportCommandQueue()
    Map activeCommand = driver.runtimeState.activeTransportCommand
    driver.trackPositionSoapCallback(new AsyncResponse(status: 200, data:
        '<Envelope><Body><GetPositionInfoResponse><Track>1</Track><TrackURI>x-sonos-http:song%3a1.mp4</TrackURI><RelTime>00:00:10</RelTime></GetPositionInfoResponse></Body></Envelope>'), preNextPoll.data)

    then: 'the pre-Next poll neither confirms Next nor overwrites the skip baseline or announcement snapshot'
    driver.runtimeState.activeTransportCommand?.id == activeCommand.id
    driver.runtimeState.transportStatusSnapshot.positionMillis == 60000L
    driver.getLastTransportPlaybackSnapshot().positionMillis == 60000L

    when: 'the track changes on AVT'
    driver.handleAvtNotification(avtBody('<CurrentTrack val="2"/><CurrentTrackURI val="x-sonos-http:song%3a2.mp4"/>'))

    then: 'both positionMillis and positionObservedAt are cleared'
    driver.getLastTransportPlaybackSnapshot().positionMillis == null
    driver.getLastTransportPlaybackSnapshot().positionObservedAt == null
  }

  def "player endpoint helpers derive URLs from device IP without storing endpoints"() {
    when:
    driver.setSecondaryDeviceIps(['192.168.1.51', '2001:db8::51'])
    driver.setWsSubscriptionValue('audioClip', 'Subscribed')

    then:
    driver.getLocalApiUrl() == 'https://192.168.1.50:1443/api/v1/'
    driver.getLocalUpnpHost() == '192.168.1.50:1400'
    driver.getLocalUpnpUrl() == 'http://192.168.1.50:1400'
    driver.getLocalWsUrl() == 'wss://192.168.1.50:1443/websocket/api'
    driver.getLocalApiUrlSecondaries() == ['https://192.168.1.51:1443/api/v1/', 'https://[2001:db8::51]:1443/api/v1/']
    driver.getLocalUpnpHostSecondaries() == ['192.168.1.51:1400', '[2001:db8::51]:1400']
    driver.getLocalUpnpUrlSecondaries() == ['http://192.168.1.51:1400', 'http://[2001:db8::51]:1400']
    !driver.device.dataValues.keySet().any { String key ->
      key in ['localApiUrl', 'localUpnpUrl', 'localUpnpHost', 'websocketUrl', 'WS-audioClip']
    }
  }

  def "favorites are browsed and correlated to AVTransport by their UPnP resource URI"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    String uri = 'x-sonos-http:song%3a933958518.mp4?sid=204&flags=8232&sn=9'
    String embedded = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" ' +
      'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="10032028song%3a933958518">' +
      '<dc:title>Peepers On Crane Pond</dc:title><upnp:class>object.item.audioItem.musicTrack</upnp:class>' +
      '</item></DIDL-Lite>'
    String didl = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" ' +
      'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" ' +
      'xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="FV:2/14" parentID="FV:2">' +
      '<dc:title>Peepers On Crane Pond</dc:title><upnp:albumArtURI>https://example.test/cover.jpg</upnp:albumArtURI>' +
      '<res>' + uri.replace('&', '&amp;') + '</res><r:resMD>' + StringEscapeUtils.escapeXml10(embedded) +
      '</r:resMD></item></DIDL-Lite>'

    when:
    driver.getFavorites()
    Map request = driver.asyncCalls.last()
    Map matchKeys = driver.buildAvtMatchKeys(
      [CurrentTrackURI: 'x-sonos-http:song%3aother.mp4', EnqueuedTransportURIMetaData: embedded],
      [EnqueuedTransportURIMetaData: driver.parseAvtMetaData(embedded)])
    driver.favoritesBrowseCallback(new hubitat.scheduling.AsyncResponse(status: 200,
      data: '<BrowseResponse><Result>' + StringEscapeUtils.escapeXml10(didl) +
        '</Result><TotalMatches>1</TotalMatches><UpdateID>5</UpdateID></BrowseResponse>'), request.data)
    List<Map> matchEvents = driver.buildFavoriteMatchEvents(matchKeys)

    then:
    request.params.uri == 'http://192.168.1.50:1400/MediaServer/ContentDirectory/Control'
    request.params.body.contains('<ObjectID>FV:2</ObjectID>')
    driver.findFavoriteById('14').name == 'Peepers On Crane Pond'
    matchEvents.find { Map event -> event.name == 'currentFavorite' }.value.contains('Favorite #14 Peepers On Crane Pond')
    matchEvents.find { Map event -> event.name == 'currentFavorite' }.value.contains('<img src="https://example.test/cover.jpg"')
  }

  def "ContentDirectory notifications are ignored by players that are not the elected catalog refresher"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    String favoritesEvent = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><FavoritesUpdateID>RINCON_TEST,101</FavoritesUpdateID></e:property></e:propertyset>'

    when:
    driver.runtimeState.catalogRefreshOwner = false
    driver.handleContentDirectoryPayload(favoritesEvent)
    driver.refreshUpnpMediaCatalogs()

    then:
    driver.asyncCalls.isEmpty()
  }

  def "non-elected players invalidate stale local catalogs and refresh their own catalog children"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.runtimeState.catalogRefreshOwner = false
    seedUpnpFavorite('1')
    seedUpnpPlaylist('7')
    String event = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><FavoritesUpdateID>R,2</FavoritesUpdateID></e:property></e:propertyset>'

    when:
    driver.handleContentDirectoryPayload(event)

    then:
    driver.getFavoritesMap().isEmpty()
    !driver.getPlaylistsMap().isEmpty()
    driver.asyncCalls.isEmpty()

    when:
    driver.settings.createFavoritesChildDevice = true
    driver.children << new dwinks.hubitat.stubs.MockDevice(deviceNetworkId: driver.getFavoritesChildDNI())
    driver.handleContentDirectoryPayload(event.replace('R,2', 'R,3'))

    then:
    driver.asyncCalls*.cb == ['favoritesBrowseCallback']
  }

  def "the first ContentDirectory notification loads the catalogs instead of assuming an earlier browse covers it"() {
    given:
    driver.runtimeState.catalogRefreshOwner = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    String initial = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><FavoritesUpdateID>RINCON_TEST,103</FavoritesUpdateID></e:property>' +
      '<e:property><SavedQueuesUpdateID>RINCON_TEST,33</SavedQueuesUpdateID></e:property></e:propertyset>'

    when: 'the first notification arrives, whatever browse may have run just before it'
    driver.handleContentDirectoryPayload(initial)

    then: 'the token is recorded and both catalogs load again'
    driver.asyncCalls*.cb.containsAll(['favoritesBrowseCallback', 'playlistsBrowseCallback'])
    driver.runtimeState.favoritesUpdateToken == 'RINCON_TEST,103'
    driver.runtimeState.playlistsUpdateToken == 'RINCON_TEST,33'

    when: 'the same token repeats'
    driver.asyncCalls.clear()
    driver.handleContentDirectoryPayload(initial)

    then:
    driver.asyncCalls.isEmpty()
  }

  def "a repeated update token is not loaded again but a changed one is"() {
    given:
    driver.runtimeState.catalogRefreshOwner = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    String favorites = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><FavoritesUpdateID>RINCON_TEST,%s</FavoritesUpdateID></e:property></e:propertyset>'
    driver.runtimeState.favoritesUpdateToken = 'RINCON_TEST,103'

    when:
    driver.handleContentDirectoryPayload(String.format(favorites, '103'))

    then:
    driver.asyncCalls.isEmpty()

    when: 'the library really changed a moment after the load'
    driver.handleContentDirectoryPayload(String.format(favorites, '104'))

    then:
    driver.asyncCalls*.cb == ['favoritesBrowseCallback']
    driver.runtimeState.favoritesUpdateToken == 'RINCON_TEST,104'
  }

  def "an unchanged update token leaves a non-elected player's local catalog alone"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.runtimeState.catalogRefreshOwner = false
    driver.runtimeState.favoritesUpdateToken = 'R,2'
    driver.advanceCatalogToken('favorites', 'R,2')
    seedUpnpFavorite('1')

    when:
    driver.handleContentDirectoryPayload('<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><FavoritesUpdateID>R,2</FavoritesUpdateID></e:property></e:propertyset>')

    then:
    !driver.getFavoritesMap().isEmpty()
  }

  def "catalog snapshots go straight to the parent and a failed call is only logged"() {
    given:
    int calls = 0
    driver.metaClass.getParent = { -> new Expando(
      putCatalogSnapshot: { String dni, String type, List<Map> records -> calls++; throw new IllegalStateException('timeout') }) }
    driver.device.metaClass.getIdAsLong = { -> 1L }

    when:
    driver.sendCatalogSnapshotToParent('favorites', [[id: '3', name: 'Fav', imageUrl: '']])

    then:
    calls == 1
    !driver.scheduled.any { List row -> row[1].toString().contains('Catalog') }
  }

  def "ContentDirectory notifications refresh only the matching catalog without child devices"() {
    given:
    driver.runtimeState.catalogRefreshOwner = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    String favoritesEvent = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><FavoritesUpdateID>RINCON_TEST,101</FavoritesUpdateID></e:property></e:propertyset>'
    String playlistsEvent = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><SavedQueuesUpdateID>RINCON_TEST,33</SavedQueuesUpdateID></e:property></e:propertyset>'

    when:
    driver.handleContentDirectoryPayload(favoritesEvent)

    then:
    driver.asyncCalls*.cb == ['favoritesBrowseCallback']
    driver.asyncCalls[0].params.body.contains('<ObjectID>FV:2</ObjectID>')

    when:
    driver.handleContentDirectoryPayload(playlistsEvent)

    then:
    driver.asyncCalls*.cb == ['favoritesBrowseCallback', 'playlistsBrowseCallback']
    driver.asyncCalls[1].params.body.contains('<ObjectID>SQ:</ObjectID>')
  }

  def "ContentDirectory subscription is issued without favorites or playlist child devices"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true

    when:
    driver.subscribeToContentDirectory()

    then:
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.sidKey == 'contentDirectory'
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.operation == 'subscribe'
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.eventUrl == '/MediaServer/ContentDirectory/Event'
  }

  def "ContentDirectory renewal is issued without favorites or playlist child devices"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true
    driver.setSid('contentDirectory', 'uuid:cd-sid')
    driver.subscriptionExpiryEpochs.put("${driver.getDeviceDNI()}-contentDirectory".toString(), (System.currentTimeMillis() / 1000 as long) + 3600L)

    when:
    driver.resubscribeToContentDirectory()

    then:
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.sidKey == 'contentDirectory'
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.operation == 'renew'
  }

  def "holding a SID or lease changes memory only; mirroring writes it to device data and releasing removes it"() {
    when:
    driver.setSid('contentDirectory', 'uuid:new')
    driver.updateSid('zgt', [SID: 'uuid:zgt-test'], 1800L)
    driver.updateSid('avTransport', [SID: 'uuid:avt-test'], 1800L)

    then:
    driver.getSid('zgt') == 'uuid:zgt-test'
    driver.getSubscriptionExpiry('avTransport') != null
    !driver.device.dataValues.keySet().any { String key -> key in ['contentDirectorySubscriptionId', 'zgtSub', 'avTransport'] }

    when:
    ['contentDirectory', 'zgt', 'avTransport'].each { String key -> driver.mirrorSubscriptionToDeviceData(key) }

    then: 'each subscription has its own established data key names'
    driver.device.dataValues.contentDirectorySubscriptionId == 'uuid:new'
    !driver.device.dataValues.containsKey('contentDirectorySubscriptionExpires')
    driver.device.dataValues.zgtSub == 'uuid:zgt-test'
    driver.device.dataValues.zgtSubExpires != null
    driver.device.dataValues.avTransport == 'uuid:avt-test'
    driver.device.dataValues['avTransport-expires'] != null
    !driver.device.dataValues.containsKey('sid6')

    when:
    driver.deleteSid('zgt')

    then:
    driver.getSid('zgt') == null
    driver.getSubscriptionExpiry('zgt') == null
    !driver.device.dataValues.containsKey('zgtSub')
    !driver.device.dataValues.containsKey('zgtSubExpires')
    driver.device.dataValues.avTransport == 'uuid:avt-test'
  }

  def "every inbound NOTIFY of a held subscription rewrites its SID and expiry to device data"() {
    given:
    String body = avtBody('<TransportState val="PLAYING"/>')
    driver.updateSid('avTransport', [SID: 'uuid:avt'], 1800L)
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /avt/x HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'AVTransport', 'SID': 'uuid:avt', 'SEQ': '1'], body: body]
    }
    driver.metaClass.getParent = { -> new Expando(getCurrentVersion: { -> driver.SAC_RELEASE },
      putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> }) }
    String raw = 'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /avt/x HTTP/1.1\r\nX-SONOS-SERVICETYPE: AVTransport\r\n\r\n' + body

    when:
    driver.parse(raw)

    then:
    driver.device.dataValues.avTransport == 'uuid:avt'
    driver.device.dataValues['avTransport-expires'] == driver.formatEpoch(driver.getSubscriptionExpiry('avTransport'))

    when: 'a write went missing, the next message puts it back'
    driver.device.dataValues.remove('avTransport')
    driver.device.dataValues['avTransport-expires'] = 'stale'
    driver.parse(raw)

    then:
    driver.device.dataValues.avTransport == 'uuid:avt'
    driver.device.dataValues['avTransport-expires'] == driver.formatEpoch(driver.getSubscriptionExpiry('avTransport'))
  }

  def "a NOTIFY for a subscription that holds no SID, or one that is dropped as an orphan, writes nothing"() {
    given:
    String body = avtBody('<TransportState val="PLAYING"/>')
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /avt/unplaceable HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'AVTransport', 'SID': 'uuid:orphan', 'SEQ': '1'], body: body]
    }
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> }) }
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    driver.parse('mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /avt/unplaceable HTTP/1.1\r\nX-SONOS-SERVICETYPE: AVTransport\r\n\r\n' + body)

    then:
    !driver.device.dataValues.containsKey('avTransport')
    !driver.device.dataValues.containsKey('avTransport-expires')

    cleanup:
    driver.upnpRequestQueues.clear()
  }

  def "mirroring a subscription that holds no SID leaves device data alone, and an unknown key is ignored"() {
    when:
    driver.mirrorSubscriptionToDeviceData('alarmClock')
    driver.mirrorSubscriptionToDeviceData('somethingElse')
    driver.mirrorSubscriptionToDeviceData(null)

    then:
    !driver.device.dataValues.containsKey('alarmClock')
  }

  def "startup refresh browses favorites and playlists without child devices"() {
    given:
    driver.runtimeState.catalogRefreshOwner = true
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    driver.refreshUpnpMediaCatalogs()

    then:
    driver.asyncCalls*.cb.containsAll(['favoritesBrowseCallback', 'playlistsBrowseCallback'])
  }

  def "catalog startup acknowledges only after the subscription and both asynchronous browses settle"() {
    given:
    driver.runtimeState.catalogRefreshOwner = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    List<Map> acknowledgements = []
    driver.metaClass.getParent = { -> new Expando(
      playerStartupPhaseComplete: { String dni, String phase, String token, Boolean degraded ->
        acknowledgements << [dni: dni, phase: phase, token: token, degraded: degraded]
      },
      putCatalogSnapshot: { String dni, String type, List<Map> records -> }
    ) }
    driver.metaClass.subscribeToContentDirectory = { String token, String phase ->
      driver.settleStartupWork(phase, token, 'subscribe:contentDirectory', false)
    }

    when:
    driver.startupRefreshCatalogs('catalog-token')

    then:
    driver.startupBusy()
    acknowledgements.isEmpty()
    driver.asyncCalls*.cb.containsAll(['favoritesBrowseCallback', 'playlistsBrowseCallback'])

    when:
    Map favoriteRequest = driver.asyncCalls.find { Map request -> request.cb == 'favoritesBrowseCallback' }
    driver.favoritesBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(emptyDidl(), 0, 0)), favoriteRequest.data)

    then:
    driver.startupBusy()
    acknowledgements.isEmpty()

    when:
    Map playlistRequest = driver.asyncCalls.find { Map request -> request.cb == 'playlistsBrowseCallback' }
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(emptyDidl(), 0, 0)), playlistRequest.data)

    then:
    !driver.startupBusy()
    acknowledgements == [[dni: 'SONOS-TEST-DNI', phase: 'catalogs', token: 'catalog-token', degraded: false]]

    when: 'a terminal browse failure is included in the catalog acknowledgement'
    driver.asyncCalls.clear()
    driver.startupRefreshCatalogs('catalog-failed-token')
    Map failedFavoriteRequest = driver.asyncCalls.find { Map request -> request.cb == 'favoritesBrowseCallback' }
    driver.favoritesBrowseCallback(new AsyncResponse(status: 500, data: ''), failedFavoriteRequest.data)
    Map successfulPlaylistRequest = driver.asyncCalls.find { Map request -> request.cb == 'playlistsBrowseCallback' }
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(emptyDidl(), 0, 0)), successfulPlaylistRequest.data)

    then:
    !driver.startupBusy()
    acknowledgements.last() == [dni: 'SONOS-TEST-DNI', phase: 'catalogs', token: 'catalog-failed-token', degraded: true]
  }

  def "a catalog change during the startup browse makes the owner browse again and ack without degradation"() {
    given:
    driver.runtimeState.catalogRefreshOwner = true
    driver.device.dataValues.deviceIp = '192.168.1.50'
    List<Map> acknowledgements = []
    driver.metaClass.getParent = { -> new Expando(
      playerStartupPhaseComplete: { String dni, String phase, String token, Boolean degraded ->
        acknowledgements << [dni: dni, phase: phase, token: token, degraded: degraded]
      },
      putCatalogSnapshot: { String dni, String type, List<Map> records -> }
    ) }
    driver.metaClass.subscribeToContentDirectory = { String token, String phase ->
      driver.settleStartupWork(phase, token, 'subscribe:contentDirectory', false)
    }

    when: 'the startup browse is in flight and a ContentDirectory NOTIFY changes the catalog and asks again'
    driver.startupRefreshCatalogs('rebrowse-token')
    Map firstFavorites = driver.asyncCalls.find { Map request -> request.cb == 'favoritesBrowseCallback' }
    driver.invalidateCatalog('favorites')
    driver.browseFavorites(true)

    then: 'the second request waits on the browse in flight instead of settling as degraded'
    acknowledgements.isEmpty()
    driver.asyncCalls.count { Map request -> request.cb == 'favoritesBrowseCallback' } == 1

    when: 'the in-flight browse answers for the old catalog'
    driver.favoritesBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(emptyDidl(), 0, 0)), firstFavorites.data)

    then: 'it is discarded and the owner browses again'
    acknowledgements.isEmpty()
    driver.asyncCalls.count { Map request -> request.cb == 'favoritesBrowseCallback' } == 2

    when: 'the new favorites browse and the playlists browse answer'
    Map secondFavorites = driver.asyncCalls.findAll { Map request -> request.cb == 'favoritesBrowseCallback' }.last()
    driver.favoritesBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(emptyDidl(), 0, 0)), secondFavorites.data)
    Map playlistRequest = driver.asyncCalls.find { Map request -> request.cb == 'playlistsBrowseCallback' }
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(emptyDidl(), 0, 0)), playlistRequest.data)

    then:
    !driver.startupBusy()
    acknowledgements == [[dni: 'SONOS-TEST-DNI', phase: 'catalogs', token: 'rebrowse-token', degraded: false]]
  }

  def "finished catalog browses queue normalized snapshots for the parent app"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    List<Map> received = []
    driver.device.metaClass.getIdAsLong = { -> 1L }
    driver.metaClass.buildHubitatRunMethodOnclick = { Long id, String method, List args -> '' }
    driver.metaClass.getParent = { -> new Expando(
      putCatalogSnapshot: { String dni, String type, List<Map> records -> received << [dni: dni, type: type, records: records] }) }
    String playlists = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><container id="SQ:7"><dc:title>Morning &amp; Evening</dc:title>' +
      '<upnp:albumArtURI>http://192.168.1.50:1400/art.jpg</upnp:albumArtURI><res>file:///jffs/settings/savedqueues.rsq#7</res></container></DIDL-Lite>'

    when:
    driver.getPlaylists()
    Map request = driver.asyncCalls.last()
    driver.playlistsBrowseCallback(new hubitat.scheduling.AsyncResponse(status: 200,
      data: '<BrowseResponse><Result>' + StringEscapeUtils.escapeXml10(playlists) +
        '</Result><TotalMatches>1</TotalMatches><NumberReturned>1</NumberReturned><UpdateID>5</UpdateID></BrowseResponse>'), request.data)

    then:
    received.size() == 1
    received[0].type == 'playlists'
    received[0].dni == driver.device.deviceNetworkId
    received[0].records == [[id: '7', name: 'Morning & Evening', imageUrl: 'http://192.168.1.50:1400/art.jpg']]
  }

  private List<String> stubPlaylistArtOutputs(List<Map> snapshots) {
    List<String> rendered = []
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.metaClass.getIdAsLong = { -> 1L }
    driver.metaClass.buildHubitatRunMethodOnclick = { Long id, String method, List args -> "${method}(${args[0]})".toString() }
    driver.metaClass.setChildPlaylists = { String html -> rendered << html }
    driver.metaClass.getParent = { -> new Expando(
      putCatalogSnapshot: { String dni, String type, List<Map> records -> snapshots << [type: type, records: records] }) }
    return rendered
  }

  private String savedQueuesDidl(Map<String, String> containers) {
    return '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">' + containers.collect { String id, String name ->
        '<container id="SQ:' + id + '"><dc:title>' + name + '</dc:title></container>'
      }.join('') + '</DIDL-Lite>'
  }

  private String trackDidl(String art) {
    return '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="S:1"><dc:title>Track</dc:title>' +
      (art ? '<upnp:albumArtURI>' + art + '</upnp:albumArtURI>' : '') + '</item></DIDL-Lite>'
  }

  def "playlist cards show numbers at once and then borrow each first track's artwork in order"() {
    given:
    List<Map> snapshots = []
    List<String> rendered = stubPlaylistArtOutputs(snapshots)

    when:
    driver.getPlaylists()
    Map browse = driver.asyncCalls.last()
    driver.asyncCalls.clear()
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(savedQueuesDidl(['7': 'Morning &amp; Evening', '8': 'Night']), 2, 2)), browse.data)

    then: 'names and numbers publish without waiting for artwork, and only one lookup is in flight'
    rendered.size() == 1
    rendered[0].contains('<div onclick="loadPlaylist(7)" style="margin-bottom:12px"><div>Playlist #7</div><div>Morning &amp; Evening</div></div>')
    !rendered[0].contains('<img')
    driver.asyncCalls*.cb == ['playlistArtBrowseCallback']
    driver.asyncCalls[0].params.body.toString().contains('SQ:7')

    when:
    Map first = driver.asyncCalls.remove(0)
    driver.playlistArtBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(trackDidl('/getaa?s=1&amp;u=x'), 3, 1)), first.data)

    then:
    rendered.size() == 1
    driver.asyncCalls*.cb == ['playlistArtBrowseCallback']
    driver.asyncCalls[0].params.body.toString().contains('SQ:8')

    when:
    Map second = driver.asyncCalls.remove(0)
    driver.playlistArtBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(trackDidl('https://example.test/night.jpg'), 1, 1)), second.data)

    then:
    driver.asyncCalls.isEmpty()
    rendered.size() == 2
    rendered[1].contains('<div>Playlist #7</div><img src="http://192.168.1.50:1400/getaa?s=1&amp;u=x" width="120" style="display:block" /><div>Morning &amp; Evening</div>')
    rendered[1].contains('<div>Playlist #8</div><img src="https://example.test/night.jpg" width="120" style="display:block" /><div>Night</div>')
    snapshots.size() == 2
    snapshots[1].records*.imageUrl == ['http://192.168.1.50:1400/getaa?s=1&u=x', 'https://example.test/night.jpg']
    driver.getPlaylistsMap()['7'].details.imageUrl == 'http://192.168.1.50:1400/getaa?s=1&u=x'
  }

  def "a failed or empty playlist lookup moves on and leaves that card without artwork"() {
    given:
    List<Map> snapshots = []
    List<String> rendered = stubPlaylistArtOutputs(snapshots)
    driver.getPlaylists()
    Map browse = driver.asyncCalls.last()
    driver.asyncCalls.clear()
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(savedQueuesDidl(['7': 'A', '8': 'B']), 2, 2)), browse.data)

    when:
    driver.playlistArtBrowseCallback(new AsyncResponse(status: 500, data: ''), driver.asyncCalls.remove(0).data)
    driver.playlistArtBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(emptyDidl(), 0, 0)),
      driver.asyncCalls.remove(0).data)

    then:
    driver.asyncCalls.isEmpty()
    rendered.size() == 2
    !rendered[1].contains('<img')
    snapshots.size() == 2
  }

  def "an artwork pass stops once the playlist catalog changes"() {
    given:
    List<Map> snapshots = []
    List<String> rendered = stubPlaylistArtOutputs(snapshots)
    driver.getPlaylists()
    Map browse = driver.asyncCalls.last()
    driver.asyncCalls.clear()
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(savedQueuesDidl(['7': 'A']), 1, 1)), browse.data)
    Map lookup = driver.asyncCalls.remove(0)

    when:
    driver.advanceCatalogToken('playlists', 'RINCON_A,99')
    driver.playlistArtBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(trackDidl('https://example.test/old.jpg'), 1, 1)), lookup.data)

    then:
    driver.asyncCalls.isEmpty()
    rendered.size() == 1
    snapshots.size() == 1
    driver.getPlaylistsMap().isEmpty()
  }

  def "an artwork callback that lost ownership cannot mutate or finish the newer pass"() {
    given:
    List<Map> snapshots = []
    stubPlaylistArtOutputs(snapshots)
    driver.getPlaylists()
    Map browse = driver.asyncCalls.last()
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200,
      data: browseResponse(savedQueuesDidl(['7': 'A']), 1, 1)), browse.data)
    Map artRequest = driver.asyncCalls.last()
    Long generation = artRequest.data.generation as Long
    ConcurrentHashMap<String, LinkedHashMap> replacement = new ConcurrentHashMap<String, LinkedHashMap>()
    replacement.put('8', [id: '8', name: 'New playlist', imageUrl: null])
    driver.storeCatalog('playlists', replacement, generation, 'new-catalog')

    when:
    driver.storePlaylistArt('7', 'https://example.test/old.jpg', generation,
      artRequest.data.artRequestId.toString(), artRequest.data.replacementId.toString())
    driver.publishPlaylistArt(artRequest.data.artRequestId.toString(),
      artRequest.data.replacementId.toString(), generation)

    then:
    driver.getPlaylistsMap().keySet() == ['8'] as Set
    snapshots.size() == 1
  }

  def "a late browse cannot claim the replacement or cancel its artwork pass"() {
    given:
    stubPlaylistArtOutputs([])
    driver.getPlaylists()
    Map browse = driver.asyncCalls.last()
    Long generation = browse.data.generation as Long
    ConcurrentHashMap<String, LinkedHashMap> current = new ConcurrentHashMap<String, LinkedHashMap>()
    current.put('8', [id: '8', name: 'Current playlist', imageUrl: null])
    driver.storeCatalog('playlists', current, generation, 'current-browse', 'replacement-B', ['8'])
    driver.startPlaylistArtPass('192.168.1.50', generation, [[id: '8', imageUrl: null]], 'replacement-B')
    String currentArtRequestId = (String)driver.withCatalogState('playlists') { Map catalog ->
      catalog.artRequestId?.toString()
    }
    Integer requestCount = driver.asyncCalls.count { Map call -> call.cb == 'playlistArtBrowseCallback' }

    when:
    driver.startPlaylistArtPass('192.168.1.50', generation, [[id: '7', imageUrl: null]], 'replacement-A')

    then:
    driver.withCatalogState('playlists') { Map catalog -> catalog.artRequestId?.toString() } == currentArtRequestId
    driver.asyncCalls.count { Map call -> call.cb == 'playlistArtBrowseCallback' } == requestCount
    driver.asyncCalls.find { Map call -> call.cb == 'playlistArtBrowseCallback' }.data.ids == ['8']
  }

  def "favorite and playlist tiles stack the number, artwork and name"() {
    expect:
    driver.renderCatalogCard('go()', 'Favorite #28', 'https://x.test/a.jpg?s=1&u=2', 'Baroque &amp; Co') ==
      '<div onclick="go()" style="margin-bottom:12px"><div>Favorite #28</div>' +
      '<img src="https://x.test/a.jpg?s=1&amp;u=2" width="120" style="display:block" /><div>Baroque &amp; Co</div></div>'
  }

  def "catalog tile labels escape playlist IDs before rendering HTML"() {
    expect:
    driver.renderCatalogCard('go()', 'Playlist #<img src=x onerror=alert(1)>', null, 'Name') ==
      '<div onclick="go()" style="margin-bottom:12px"><div>Playlist #&lt;img src=x onerror=alert(1)&gt;</div><div>Name</div></div>'
  }

  def "playlist artwork URLs resolve only to http artwork"() {
    expect:
    driver.resolvePlaylistArtUrl(raw, base) == expected

    where:
    raw                      | base                  | expected
    'https://x.test/a.jpg'   | null                  | 'https://x.test/a.jpg'
    '/getaa?s=1&amp;u=y'     | 'http://10.0.0.2:1400' | 'http://10.0.0.2:1400/getaa?s=1&u=y'
    '/getaa?s=1'             | null                  | null
    '//evil.test/a.jpg'      | 'http://10.0.0.2:1400' | null
    'javascript:alert(1)'    | 'http://10.0.0.2:1400' | null
    ''                       | 'http://10.0.0.2:1400' | null
  }

  String browseResponse(String didl, int total, int returned) {
    return '<BrowseResponse><Result>' + StringEscapeUtils.escapeXml10(didl) + '</Result><TotalMatches>' + total +
      '</TotalMatches><NumberReturned>' + returned + '</NumberReturned><UpdateID>1</UpdateID></BrowseResponse>'
  }

  String emptyDidl() {
    return '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"></DIDL-Lite>'
  }

  String favoritesDidl(int first, int count) {
    String items = (first..<(first + count)).collect { int index ->
      '<item id="FV:2/' + index + '"><dc:title>Favorite ' + index + '</dc:title><res>x-sonos-http:song%3a' + index + '.mp4?sid=204&amp;sn=9</res></item>'
    }.join('')
    return '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">' + items + '</DIDL-Lite>'
  }

  void markCatalogLoaded(String catalogType) {
    driver.withCatalogState(catalogType) { Map catalog -> catalog.loadedGeneration = catalog.generation }
  }

  void stubCatalogParent(List<Map> snapshots, List<List<Map>> avt) {
    driver.device.metaClass.getIdAsLong = { -> 1L }
    driver.metaClass.buildHubitatRunMethodOnclick = { Long id, String method, List args -> '' }
    driver.metaClass.getParent = { -> new Expando(
      getCurrentVersion: { -> driver.SAC_RELEASE },
      putCatalogSnapshot: { String dni, String type, List<Map> records -> snapshots << [type: type, records: records] },
      putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> avt << events }) }
  }

  def "an empty playlist catalog is loaded once and the rematch after it starts no new browse"() {
    given:
    List<Map> snapshots = []
    List<List<Map>> avt = []
    stubCatalogParent(snapshots, avt)
    seedUpnpFavorite('1')
    markCatalogLoaded('favorites')

    when: 'a transport update finds no playlist catalog yet'
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)

    then:
    driver.asyncCalls*.cb == ['playlistsBrowseCallback']

    when: 'the household has no saved playlists'
    Map request = driver.asyncCalls.last()
    driver.asyncCalls.clear()
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(emptyDidl(), 0, 0)), request.data)

    then: 'the empty catalog counts as loaded and the rematch does not browse again'
    driver.asyncCalls.isEmpty()
    driver.isCatalogLoaded('playlists')
    driver.getPlaylistsMap().isEmpty()
    snapshots == [[type: 'playlists', records: []]]
    avt.size() == 1 // the rematch matched the same "No playlist playing", so nothing new was sent
    driver.runtimeState.playlistsBrowseRequestId == null

    when: 'later transport updates arrive'
    3.times { driver.sendAvtToParent([[name: 'status', value: 'paused']], [currentUri: 'x-sonos-http:song:9'], false) }

    then:
    driver.asyncCalls.isEmpty()
  }

  def "an empty favorites catalog is loaded once and later transport updates do not browse again"() {
    given:
    List<Map> snapshots = []
    List<List<Map>> avt = []
    stubCatalogParent(snapshots, avt)
    seedUpnpPlaylist('7')
    markCatalogLoaded('playlists')

    when:
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)
    Map request = driver.asyncCalls.last()
    driver.asyncCalls.clear()
    driver.favoritesBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(emptyDidl(), 0, 0)), request.data)
    3.times { driver.sendAvtToParent([[name: 'status', value: 'paused']], [currentUri: 'x-sonos-http:song:9'], false) }

    then:
    request.cb == 'favoritesBrowseCallback'
    driver.asyncCalls.isEmpty()
    driver.isCatalogLoaded('favorites')
    snapshots == [[type: 'favorites', records: []]]
  }

  def "with both catalogs empty a transport update browses each once and the rematches browse nothing"() {
    given:
    List<Map> snapshots = []
    List<List<Map>> avt = []
    stubCatalogParent(snapshots, avt)

    when:
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)
    List<Map> requests = new ArrayList<Map>(driver.asyncCalls)
    driver.asyncCalls.clear()
    driver.favoritesBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(emptyDidl(), 0, 0)), requests[0].data)
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(emptyDidl(), 0, 0)), requests[1].data)
    driver.sendAvtToParent([[name: 'status', value: 'paused']], [currentUri: 'x-sonos-http:song:9'], false)

    then:
    requests*.cb == ['favoritesBrowseCallback', 'playlistsBrowseCallback']
    driver.asyncCalls.isEmpty()
    snapshots*.type == ['favorites', 'playlists']
  }

  def "a failed catalog browse is not retried by transport updates until the backoff passes"() {
    given:
    List<Map> snapshots = []
    List<List<Map>> avt = []
    stubCatalogParent(snapshots, avt)
    seedUpnpFavorite('1')
    markCatalogLoaded('favorites')

    when:
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)
    Map request = driver.asyncCalls.last()
    driver.asyncCalls.clear()
    driver.playlistsBrowseCallback(new AsyncResponse(status: 500, data: ''), request.data)
    3.times { driver.sendAvtToParent([[name: 'status', value: 'paused']], [currentUri: 'x-sonos-http:song:9'], false) }

    then:
    driver.asyncCalls.isEmpty()
    driver.runtimeState.playlistsBrowseRequestId == null
    !driver.isCatalogLoaded('playlists')

    when: 'the backoff has passed'
    driver.runtimeState.playlistsBrowseFailedAt = System.currentTimeMillis() - driver.CATALOG_BROWSE_RETRY_MILLIS - 1L
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)

    then:
    driver.asyncCalls*.cb == ['playlistsBrowseCallback']

    when: 'that browse fails too, and an explicit request ignores the fresh backoff'
    Map retried = driver.asyncCalls.last()
    driver.asyncCalls.clear()
    driver.playlistsBrowseCallback(new AsyncResponse(status: 500, data: ''), retried.data)
    driver.getPlaylists()

    then:
    driver.asyncCalls*.cb == ['playlistsBrowseCallback']
  }

  def "a changed ContentDirectory token makes an empty loaded catalog load again"() {
    given:
    driver.runtimeState.catalogRefreshOwner = false
    driver.runtimeState.playlistsUpdateToken = 'R,1'
    markCatalogLoaded('favorites')
    markCatalogLoaded('playlists')
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> }) }

    when:
    driver.handleContentDirectoryPayload('<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><SavedQueuesUpdateID>R,2</SavedQueuesUpdateID></e:property></e:propertyset>')

    then:
    !driver.isCatalogLoaded('playlists')
    driver.isCatalogLoaded('favorites')

    when:
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)

    then:
    driver.asyncCalls*.cb == ['playlistsBrowseCallback']
  }

  def "favorites beyond the first page keep the request ID and load every page"() {
    given:
    List<Map> snapshots = []
    List<List<Map>> avt = []
    stubCatalogParent(snapshots, avt)

    when:
    driver.getFavorites()
    Map first = driver.asyncCalls.last()
    driver.favoritesBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(favoritesDidl(0, 100), 102, 100)), first.data)
    Map second = driver.asyncCalls.last()

    then:
    second.cb == 'favoritesBrowseCallback'
    second.data.requestId == first.data.requestId
    second.data.startingIndex == 100
    !driver.isCatalogLoaded('favorites')

    when:
    driver.favoritesBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(favoritesDidl(100, 2), 102, 2)), second.data)

    then:
    driver.isCatalogLoaded('favorites')
    driver.getFavoriteIds().size() == 102
    snapshots.size() == 1
    snapshots[0].records.size() == 102
    driver.runtimeState.favoritesBrowseRequestId == null
  }

  String playlistsNotification(String token) {
    return '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><SavedQueuesUpdateID>' + token +
      '</SavedQueuesUpdateID></e:property></e:propertyset>'
  }

  String playlistsDidl(String id) {
    return '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">' +
      '<container id="SQ:' + id + '"><dc:title>Playlist ' + id + '</dc:title></container></DIDL-Lite>'
  }

  def "a late or older notification from another player does not erase a catalog the elected player refreshed"() {
    given:
    List<Map> snapshots = []
    List<List<Map>> avt = []
    stubCatalogParent(snapshots, avt)
    driver.device.dataValues.householdId = 'Sonos_HH'
    driver.runtimeState.catalogRefreshOwner = true

    when: 'the elected player sees the new token and refreshes the household catalog'
    driver.handleContentDirectoryPayload(playlistsNotification('RINCON_A,12'))
    Map request = driver.asyncCalls.last()
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(playlistsDidl('7'), 1, 1)), request.data)

    then:
    driver.isCatalogLoaded('playlists')
    driver.getPlaylistIds() == ['7']

    when: 'another player reports the same token late, then an older one'
    driver.device.deviceNetworkId = 'SONOS-OTHER-DNI'
    driver.runtimeState.catalogRefreshOwner = false
    driver.asyncCalls.clear()
    driver.handleContentDirectoryPayload(playlistsNotification('RINCON_A,12'))
    driver.handleContentDirectoryPayload(playlistsNotification('RINCON_A,11'))

    then: 'the fresh catalog stays loaded and nothing browses'
    driver.isCatalogLoaded('playlists')
    driver.getPlaylistIds() == ['7']
    driver.asyncCalls.isEmpty()

    when: 'a newer token arrives'
    driver.handleContentDirectoryPayload(playlistsNotification('RINCON_A,13'))

    then:
    !driver.isCatalogLoaded('playlists')
    driver.getPlaylistsMap().isEmpty()
  }

  def "a browse that started before the catalog changed stores nothing when it answers late"() {
    given:
    List<Map> snapshots = []
    List<List<Map>> avt = []
    stubCatalogParent(snapshots, avt)
    driver.device.dataValues.householdId = 'Sonos_HH'

    when: 'a browse starts, then the household reports a playlist change before it answers'
    driver.getPlaylists()
    Map stale = driver.asyncCalls.last()
    driver.advanceCatalogToken('playlists', 'RINCON_A,20')
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(playlistsDidl('old'), 1, 1)), stale.data)

    then: 'the late result is discarded and the catalog still needs a load'
    !driver.isCatalogLoaded('playlists')
    driver.getPlaylistsMap().isEmpty()
    snapshots.isEmpty()
    avt.isEmpty()
    driver.runtimeState.playlistsBrowseRequestId == null
    driver.catalogLoadNeeded('playlists')

    when: 'a browse at the new generation answers'
    driver.asyncCalls.clear()
    driver.getPlaylists()
    Map fresh = driver.asyncCalls.last()
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(playlistsDidl('new'), 1, 1)), fresh.data)

    then:
    driver.isCatalogLoaded('playlists')
    driver.getPlaylistIds() == ['new']
    snapshots*.records == [[[id: 'new', name: 'Playlist new', imageUrl: null]]]
  }

  def "a second player's transport update does not browse while another player of the household is loading"() {
    given:
    List<Map> snapshots = []
    List<List<Map>> avt = []
    stubCatalogParent(snapshots, avt)
    driver.device.dataValues.householdId = 'Sonos_HH'
    markCatalogLoaded('favorites')

    when: 'the first player starts the household load'
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)
    Map first = driver.asyncCalls.last()

    and: 'a second player reports a transport update before the first response'
    driver.device.deviceNetworkId = 'SONOS-OTHER-DNI'
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)

    then: 'only the first player browses'
    driver.asyncCalls*.cb == ['playlistsBrowseCallback']

    when: 'the first player answers'
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'
    driver.playlistsBrowseCallback(new AsyncResponse(status: 200, data: browseResponse(emptyDidl(), 0, 0)), first.data)
    driver.device.deviceNetworkId = 'SONOS-OTHER-DNI'
    driver.sendAvtToParent([[name: 'status', value: 'paused']], [currentUri: 'x-sonos-http:song:9'], false)

    then: 'the second player sees the loaded empty catalog'
    driver.asyncCalls*.cb == ['playlistsBrowseCallback']
    driver.isCatalogLoaded('playlists')
  }

  def "a household browse claim that never finishes stops blocking other players after its timeout"() {
    given:
    driver.device.dataValues.householdId = 'Sonos_HH'
    markCatalogLoaded('favorites')
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> }) }
    driver.getPlaylists()
    driver.withCatalogState('playlists') { Map catalog ->
      catalog.claim.startedAt = System.currentTimeMillis() - driver.CATALOG_BROWSE_CLAIM_TIMEOUT_MILLIS - 1L
    }

    when:
    driver.device.deviceNetworkId = 'SONOS-OTHER-DNI'
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)

    then:
    driver.asyncCalls*.cb == ['playlistsBrowseCallback', 'playlistsBrowseCallback']
  }

  def "household update tokens from one source compare by counter"() {
    expect:
    driver.isOlderCatalogToken(candidate, current) == older

    where:
    candidate     | current       || older
    'RINCON_A,9'  | 'RINCON_A,10' || true
    'RINCON_A,10' | 'RINCON_A,9'  || false
    'RINCON_B,1'  | 'RINCON_A,10' || false
    'RINCON_A,x'  | 'RINCON_A,10' || false
    'RINCON_A,1'  | null          || false
  }

  def "players in one household share a loaded catalog"() {
    given:
    driver.device.dataValues.householdId = 'Sonos_HH'
    markCatalogLoaded('favorites')
    markCatalogLoaded('playlists')
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> }) }

    when: 'another player of the household loaded both catalogs, one of them empty'
    driver.device.deviceNetworkId = 'SONOS-OTHER-DNI'
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:9'], false)

    then:
    driver.asyncCalls.isEmpty()
    driver.catalogKey() == 'Sonos_HH'
  }

  List<Map> playerStateMessages() {
    parentPlayerUpdates.collect { Map event -> new LinkedHashMap(event) }
  }

  List<Map> playerRequestMessages() {
    parentPlayerRequests.collect { Map event -> new LinkedHashMap(event) }
  }

  void captureParentAudioClipRequests() {
    driver.metaClass.getParent = { -> new Expando(getCurrentVersion: { -> driver.SAC_RELEASE }, playerAppRequest: { Map payload ->
      parentPlayerRequests << new LinkedHashMap(payload)
      true
    }) }
  }

  String avtBody(String instanceProperties) {
    String event = "<Event><InstanceID val=\"0\">${instanceProperties}</InstanceID></Event>"
    return '<propertyset><property><LastChange>' + StringEscapeUtils.escapeXml10(event) +
      '</LastChange></property></propertyset>'
  }

  def "delayed stream callback cannot supersede a newer transport command"() {
    given:
    driver.asyncCalls.clear()
    driver.setAVTransportURIAndPlay('http://example.test/first.mp3')
    Map data = driver.asyncCalls.last().data
    String originalGuid = data.streamTransportIntentGuid

    when:
    driver.enqueueTransportCommand(command)
    driver.setAVTransportURIAndPlayCallback(new hubitat.scheduling.AsyncResponse(status: 200), data)

    then:
    originalGuid != driver.runtimeState.streamTransportIntentGuid
    driver.runtimeState.transportCommandQueue*.command == [command]
    driver.logs.any { it.toString().contains("Ignoring superseded stream load callback guid=${originalGuid}") }

    where:
    command << ['pause', 'stop', 'play', 'skipToNextTrack', 'skipToPreviousTrack']
  }






  def "external transport replacement reports correlated interruption of active group announcement"() {
    given:
    driver.device.currentValues.playbackState = 'PLAYBACK_STATE_PLAYING'
    driver.device.currentValues.transportURI = 'http://example.test/announcement.mp3'
    driver.runtimeState.groupAnnouncementStream = [correlationId: 'announcement-guid',
      phase: 'ACTIVE', activeObserved: true]

    when:
    driver.setAVTransportURIAndPlay('https://music.example.test/track.mp3')
    Map request = driver.asyncCalls.last().data
    driver.setAVTransportURIAndPlayCallback(new hubitat.scheduling.AsyncResponse(status: 200), request)

    then:
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' &&
        event.correlationId == 'announcement-guid' && event.phase == 'INTERRUPTED' &&
        event.externalPlayback == true &&
        event.replacementUri == 'https://music.example.test/track.mp3'
    }
    driver.runtimeState.groupAnnouncementStream == null
  }

  def "group announcement restores the captured queue track and playback position"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'restore-guid', currentUri: 'x-rincon-queue:RINCON_TEST#0',
      currentUriMetaData: '<DIDL-Lite></DIDL-Lite>', track: '3', positionMillis: 65000L,
      playMode: 'REPEAT_ALL', transportState: 'PLAYING'
    ]

    when:
    driver.restoreGroupAnnouncementPlayback('restore-guid')
    Map uriRequest = driver.asyncCalls.last()
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 200), uriRequest.data)
    Map trackRequest = driver.asyncCalls.last()
    driver.announcementPlaybackSeekRestored(new hubitat.scheduling.AsyncResponse(status: 200), trackRequest.data)
    Map positionRequest = driver.asyncCalls.last()
    driver.announcementPlaybackSeekRestored(new hubitat.scheduling.AsyncResponse(status: 200), positionRequest.data)
    Map modeRequest = driver.asyncCalls.find { it.cb == 'modeWriteCallback' }
    driver.modeWriteCallback(new hubitat.scheduling.AsyncResponse(status: 200), modeRequest.data)
    Map playRequest = driver.asyncCalls.find { it.cb == 'announcementPlaybackTransportRestored' }
    driver.announcementPlaybackTransportRestored(new hubitat.scheduling.AsyncResponse(status: 200), playRequest.data)

    then:
    uriRequest.params.body.contains('<CurrentURI>x-rincon-queue:RINCON_TEST#0</CurrentURI>')
    trackRequest.params.body.contains('<Unit>TRACK_NR</Unit>')
    trackRequest.params.body.contains('<Target>3</Target>')
    positionRequest.params.body.contains('<Unit>REL_TIME</Unit>')
    positionRequest.params.body.contains('<Target>00:01:05</Target>')
    modeRequest.cb == 'modeWriteCallback'
    modeRequest.params.body.contains('<NewPlayMode>REPEAT_ALL</NewPlayMode>')
    playRequest.params.headers.SOAPAction.endsWith('#Play')
    driver.runtimeState.announcementPlaybackSnapshot == null
    playerStateMessages().any { Map event ->
      event.phase == 'PLAYBACK_RESTORED' && event.correlationId == 'restore-guid' && event.restored == true
    }
  }

  def "idle high priority TTS retries a rejected TuneIn restore without touching audio clips"() {
    given:
    driver.device.dataValues.capabilities = ''
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', transportState: 'STOPPED'
    ]
    driver.metaClass.textToSpeech = { String text, String voice ->
      [uri: 'http://example.test/tts.mp3', duration: 2] as LinkedHashMap
    }
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-sonosapi-stream:s123?sid=254&flags=32',
      currentUriMetaData: '<DIDL-Lite><title>Jazz &amp; Blues</title></DIDL-Lite>',
      transportState: 'STOPPED', track: '1', positionMillis: 1000L, playMode: 'NORMAL'
    ]
    driver.playHighPriorityTTS('restore test', 10, null)
    Map timer = driver.scheduled.find { List job -> job[1] == 'restoreDirectStreamTts' }[2].data
    driver.restoreDirectStreamTts(timer)
    Map first = driver.asyncCalls.last()

    when:
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 500), first.data)
    Map retry = driver.scheduled.find { List job -> job[1] == 'retryAnnouncementPlaybackUri' }[2].data

    then:
    driver.runtimeState.announcementPlaybackSnapshot.currentUri == 'x-sonosapi-stream:s123?sid=254&flags=32'
    !playerStateMessages().any { it.phase == 'PLAYBACK_RESTORED' }

    when:
    driver.retryAnnouncementPlaybackUri(retry)
    Map second = driver.asyncCalls.last()
    Integer callCount = driver.asyncCalls.size()
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 200), first.data)
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 200), second.data)
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 200), second.data)

    then:
    first.params.body == second.params.body
    first.params.body.contains('<CurrentURI>x-sonosapi-stream:s123?sid=254&amp;flags=32</CurrentURI>')
    first.params.body.contains('<CurrentURIMetaData>&lt;DIDL-Lite&gt;&lt;title&gt;Jazz &amp;amp; Blues&lt;/title&gt;&lt;/DIDL-Lite&gt;</CurrentURIMetaData>')
    first.data.attempt == 1
    second.data.attempt == 2
    driver.asyncCalls.size() == callCount
    driver.runtimeState.announcementPlaybackSnapshot == null
    playerStateMessages().findAll { it.phase == 'PLAYBACK_RESTORED' }*.restored == [true]
  }

  def "URI restore reports terminal HTTP failure once and keeps the original snapshot"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [correlationId: 'failure', currentUri: 'x-rincon-queue:RINCON_TEST#0']
    driver.restoreGroupAnnouncementPlayback('failure')

    when:
    attempts.times { Integer index ->
      Map request = driver.asyncCalls.last()
      driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: status), request.data)
      if(index + 1 < attempts) {
        Map retry = driver.scheduled.findAll { List job -> job[1] == 'retryAnnouncementPlaybackUri' }.last()[2].data
        driver.retryAnnouncementPlaybackUri(retry)
      }
    }

    then:
    driver.asyncCalls.count { it.cb == 'announcementPlaybackUriRestored' } == attempts
    driver.runtimeState.announcementPlaybackRestore == null
    driver.runtimeState.announcementPlaybackSnapshot == null
    driver.runtimeState.lastAnnouncementPlaybackRestoreFailure.snapshot.currentUri == 'x-rincon-queue:RINCON_TEST#0'
    driver.runtimeState.lastAnnouncementPlaybackRestoreFailure.attempt == attempts
    driver.runtimeState.lastAnnouncementPlaybackRestoreFailure.status == status
    playerStateMessages().findAll { it.phase == 'PLAYBACK_RESTORED' }*.restored == [false]
    playerStateMessages().find { it.phase == 'PLAYBACK_RESTORED' }.reason == "set-uri-failed-${status}"

    where:
    status | attempts
    500    | 3
    404    | 1
  }

  def "URI retry leaves an external takeover or newer snapshot alone"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'old', currentUri: 'x-rincon-queue:RINCON_TEST#0', announcementUri: 'http://example.test/tts.mp3'
    ]
    driver.restoreGroupAnnouncementPlayback('old')
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 500), driver.asyncCalls.last().data)
    Map retry = driver.scheduled.find { List job -> job[1] == 'retryAnnouncementPlaybackUri' }[2].data
    Integer callCount = driver.asyncCalls.size()

    when:
    if(newAnnouncement) {
      driver.runtimeState.announcementPlaybackSnapshot = [correlationId: 'new', currentUri: 'new-source']
    } else {
      driver.device.currentValues.transportURI = 'new-source'
      driver.runtimeState.playbackState = 'PLAYBACK_STATE_PLAYING'
    }
    driver.retryAnnouncementPlaybackUri(retry)

    then:
    driver.asyncCalls.size() == callCount
    driver.runtimeState.announcementPlaybackSnapshot?.correlationId == (newAnnouncement ? 'new' : null)
    playerStateMessages().findAll { it.phase == 'PLAYBACK_RESTORED' }*.skipped ==
        (newAnnouncement ? [] : ['external-playback'])

    where:
    newAnnouncement << [true, false]
  }

  def "confirmed local stream replacement cancels pending restore before playback attributes change"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'replaced', currentUri: 'radio', announcementUri: 'http://example.test/tts.mp3'
    ]
    driver.restoreGroupAnnouncementPlayback('replaced')
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 500), driver.asyncCalls.last().data)
    Map retry = driver.scheduled.find { List job -> job[1] == 'retryAnnouncementPlaybackUri' }[2].data

    when:
    driver.setAVTransportURIAndPlay('http://example.test/replacement.mp3')
    driver.setAVTransportURIAndPlayCallback(new hubitat.scheduling.AsyncResponse(status: 200), driver.asyncCalls.last().data)
    driver.retryAnnouncementPlaybackUri(retry)

    then:
    driver.asyncCalls.count { it.cb == 'announcementPlaybackUriRestored' } == 1
    playerStateMessages().findAll { it.phase == 'PLAYBACK_RESTORED' }*.skipped == ['external-playback']
  }

  def "synchronous URI restore dispatch failure completes the transaction"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [correlationId: 'dispatch', currentUri: 'radio']
    MetaClass originalMetaClass = driver.getMetaClass()
    driver.setMetaClass(new ExpandoMetaClass(driver.class, false, true))
    driver.getMetaClass().initialize()
    driver.metaClass.getParent = { -> new Expando(
      playerAttributeUpdate: { Map payload -> applyMockAppPlayerAttributes(payload) },
      playerStateUpdate: { Map payload -> parentPlayerUpdates << payload },
      groupAnnouncementProgress: { String corr, String phase, Map payload, String dni -> parentPlayerUpdates << ([kind:'groupAnnouncementProgress', correlationId:corr, phase:phase] + (payload ?: [:])) }) }
    driver.metaClass.postSonosSoapAsync = { String callback, Map params, Map data ->
      throw new IllegalStateException('HTTP dispatch failed')
    }

    when:
    driver.restoreGroupAnnouncementPlayback('dispatch')

    then:
    driver.runtimeState.announcementPlaybackRestore == null
    driver.runtimeState.lastAnnouncementPlaybackRestoreFailure.reason == 'uri-dispatch-failed'
    playerStateMessages().findAll { it.phase == 'PLAYBACK_RESTORED' }*.restored == [false]

    cleanup:
    driver.setMetaClass(originalMetaClass)
  }

  def "announcement start and restore dispatch outside the announcement and runtime locks"() {
    given:
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', positionMillis: 41000L,
      positionObservedAt: System.currentTimeMillis(), playMode: 'NORMAL', transportState: 'PLAYING'
    ]
    List<Map> held = []
    Closure record = { String what ->
      held << [what: what, announcement: Thread.holdsLock(driver.announcementLock()),
        runtime: Thread.holdsLock(driver.getRuntimeState())]
    }
    MetaClass originalMetaClass = driver.getMetaClass()
    driver.setMetaClass(new ExpandoMetaClass(driver.class, false, true))
    driver.getMetaClass().initialize()
    driver.metaClass.getParent = { -> new Expando(
      playerAttributeUpdate: { Map payload -> },
      playerStateUpdate: { Map payload -> if(payload?.phase) { record("progress:${payload.phase}") } },
      groupAnnouncementProgress: { String corr, String phase, Map payload, String dni -> record("progress:${phase}") }) }
    List<Map> soapCalls = []
    driver.metaClass.postSonosSoapAsync = { String callback, Map params, Map data ->
      soapCalls << [cb: callback, data: data]
      record("soap:${callback}")
    }
    driver.metaClass.postSonosSoapAsync = { String callback, Map params ->
      record("soap:${callback}")
    }
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level -> record('groupLevel') }
    driver.metaClass.logInfo = { String message -> record('logInfo') }
    driver.metaClass.logWarn = { String message -> record('logWarn') }
    driver.metaClass.restoreTemporaryAnnouncementVolume = { String corr, Integer previous, Integer announced ->
      record('volumeRestore')
    }

    when:
    driver.playerPlayGroupAnnouncementStream('http://example.test/first.mp3', 20G, 'lock-guid')
    driver.restoreGroupAnnouncementPlayback('lock-guid')
    Map uriRequest = soapCalls.find { it.cb == 'announcementPlaybackUriRestored' }
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 500), uriRequest?.data)
    // No matching snapshot: the plan's only effect is a PLAYBACK_RESTORED progress call to the parent.
    driver.restoreGroupAnnouncementPlayback('no-such-announcement')

    then:
    uriRequest != null
    held.any { it.what == 'soap:announcementPlaybackUriRestored' }
    held.any { it.what.startsWith('progress:') }
    held.any { it.what == 'groupLevel' }
    held.any { it.what == 'logInfo' }
    held.any { it.what == 'volumeRestore' }
    // The non-blocking SOAP submission stays inside the announcement lock so ownership cannot change
    // between the check and the send; nothing else, and no call at all under the runtime lock.
    held.every { !it.runtime }
    held.findAll { !it.what.startsWith('soap:') }.every { !it.announcement }

    cleanup:
    driver.setMetaClass(originalMetaClass)
  }

  def "a failed seek leaves playback restore incomplete after successful resume"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'seek-failure', currentUri: 'x-rincon-queue:RINCON_TEST#0', track: 3, transportState: 'PLAYING'
    ]

    when:
    driver.restoreGroupAnnouncementPlayback('seek-failure')
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 200), driver.asyncCalls.last().data)
    driver.announcementPlaybackSeekRestored(new hubitat.scheduling.AsyncResponse(status: 500), driver.asyncCalls.last().data)
    driver.announcementPlaybackTransportRestored(new hubitat.scheduling.AsyncResponse(status: 200), driver.asyncCalls.last().data)

    then:
    driver.runtimeState.lastAnnouncementPlaybackRestoreFailure.stage == 'track'
    playerStateMessages().findAll { it.phase == 'PLAYBACK_RESTORED' }*.restored == [false]
  }

  def "missing first AVT defers interruption once then leaves playback and volume alone"() {
    when:
    driver.componentPlayStreamWithRestoreLocal('http://example.test/speech', 2, 4G)
    Map retry = driver.scheduled.find { it[1] == 'retryAnnouncementStart' }[2].data
    driver.retryAnnouncementStart(retry)

    then:
    !driver.asyncCalls.any { it.cb in ['setAVTransportURIAndPlayCallback', 'localControlCallback'] }
    driver.asyncCalls.any { it.cb == 'announcementMediaInfoCaptureCallback' }
    driver.asyncCalls.any { it.cb == 'announcementTransportInfoCaptureCallback' }
    driver.runtimeState.directStreamTtsRestore == null
    driver.scheduled.count { it[1] == 'retryAnnouncementStart' } == 1

    when: 'AVT arrives at the retry with a seekable source that has no captured position'
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech', 4G, 'group')
    Map groupRetry = driver.scheduled.last()[2].data
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><AVTransportURI val="radio"/>'))
    driver.retryAnnouncementStart(groupRetry)

    then: 'the retry captures a position before it interrupts'
    Map capture = driver.asyncCalls.find { it.cb == 'announcementPositionCaptureCallback' }
    capture != null
    driver.runtimeState.announcementPlaybackSnapshot == null

    when: 'the capture completes and the deferred start proceeds'
    driver.announcementPositionCaptureCallback(new hubitat.scheduling.AsyncResponse(status: 200, data:
      '<Envelope><Body><GetPositionInfoResponse><Track>1</Track><RelTime>00:00:07</RelTime></GetPositionInfoResponse></Body></Envelope>'), capture.data)

    then:
    driver.runtimeState.announcementPlaybackSnapshot.currentUri == 'radio'
    driver.runtimeState.announcementPlaybackSnapshot.positionMillis == 7000L
    driver.runtimeState.groupAnnouncementStream.correlationId == 'group'
  }

  def "a paused source restored to its position is complete even when Pause is rejected from STOPPED"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'paused-guid', currentUri: 'x-sonos-http:song.mp4', track: '1', positionMillis: 51000L,
      transportState: 'PAUSED_PLAYBACK'
    ]

    when:
    driver.restoreGroupAnnouncementPlayback('paused-guid')
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 200), driver.asyncCalls.last().data)
    driver.announcementPlaybackSeekRestored(new hubitat.scheduling.AsyncResponse(status: 200), driver.asyncCalls.last().data)
    driver.announcementPlaybackSeekRestored(new hubitat.scheduling.AsyncResponse(status: 200), driver.asyncCalls.last().data)
    Map pause = driver.asyncCalls.find { it.cb == 'announcementPlaybackTransportRestored' }
    driver.announcementPlaybackTransportRestored(new hubitat.scheduling.AsyncResponse(status: 500), pause.data)

    then:
    pause.params.headers.SOAPAction.endsWith('#Pause')
    playerStateMessages().any { Map event ->
      event.phase == 'PLAYBACK_RESTORED' && event.correlationId == 'paused-guid' && event.restored == true
    }
  }

  def "a lost position capture is retried once, then the announcement leaves playback and volume alone"() {
    given:
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', transportState: 'PLAYING'
    ]

    when: 'the first fetch response is lost and the 3-second fallback fires'
    driver.componentPlayStreamWithRestoreLocal('http://example.test/speech', 2, 4G)
    Map first = driver.scheduled.find { it[1] == 'retryAnnouncementStart' }[2].data
    driver.retryAnnouncementStart(first)

    then: 'one more capture is sent and the start stays deferred'
    driver.asyncCalls.count { it.cb == 'announcementPositionCaptureCallback' } == 2
    driver.runtimeState.announcementPlaybackSnapshot == null
    driver.asyncCalls.every { it.cb != 'setAVTransportURIAndPlayCallback' }

    when: 'the second response is lost as well'
    driver.asyncCalls.clear()
    Map second = driver.scheduled.findAll { it[1] == 'retryAnnouncementStart' }.last()[2].data
    driver.retryAnnouncementStart(second)

    then: 'the interruption is declined rather than losing the position'
    driver.asyncCalls.isEmpty()
    driver.runtimeState.announcementPlaybackSnapshot == null
    driver.runtimeState.directStreamTtsRestore == null
    driver.logs.any { it.contains('position-capture-failed') }
  }

  def "a lost position capture fails a group announcement promptly"() {
    given:
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', transportState: 'PAUSED_PLAYBACK'
    ]

    when:
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech', 4G, 'group-lost')
    driver.retryAnnouncementStart(driver.scheduled.last()[2].data)
    driver.retryAnnouncementStart(driver.scheduled.last()[2].data)

    then:
    driver.runtimeState.groupAnnouncementStream == null
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'group-lost' && event.phase == 'FAILED'
    }
  }

  def "a cached position is trusted only while fresh; stopped and radio sources need none"() {
    expect:
    driver.needsPositionCapture([transportState: 'PLAYING', currentUri: 'x-rincon-queue:R#0', positionMillis: 5000L,
      positionObservedAt: System.currentTimeMillis()]) == false
    driver.needsPositionCapture([transportState: 'PLAYING', currentUri: 'x-rincon-queue:R#0', positionMillis: 5000L,
      positionObservedAt: System.currentTimeMillis() - 20000L])
    driver.needsPositionCapture([transportState: 'PLAYING', currentUri: 'x-rincon-queue:R#0', positionMillis: 5000L])
    driver.needsPositionCapture([transportState: 'PAUSED_PLAYBACK', currentUri: 'x-rincon-queue:R#0'])
    !driver.needsPositionCapture([transportState: 'STOPPED', currentUri: 'x-rincon-queue:R#0'])
    !driver.needsPositionCapture([transportState: 'NO_MEDIA_PRESENT', currentUri: ''])
    !driver.needsPositionCapture([transportState: 'PLAYING', currentUri: 'x-sonosapi-stream:s1'])
  }

  def "a position reply for another track is discarded and a non-positionable reply drops a stale position"() {
    given:
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', trackUri: 'x-sonos-http:song-a.mp4',
      positionMillis: 9000L, positionObservedAt: System.currentTimeMillis() - 30000L, transportState: 'PLAYING'
    ]
    driver.componentPlayStreamWithRestoreLocal('http://example.test/speech', 2, 4G)
    Map capture = driver.asyncCalls.find { it.cb == 'announcementPositionCaptureCallback' }

    when: 'Sonos has already moved on to track 3'
    driver.announcementPositionCaptureCallback(new hubitat.scheduling.AsyncResponse(status: 200, data:
      '<Envelope><Body><GetPositionInfoResponse><Track>3</Track><TrackURI>x-sonos-http:song-b.mp4</TrackURI>' +
      '<RelTime>00:00:02</RelTime></GetPositionInfoResponse></Body></Envelope>'), capture.data)

    then: 'nothing is attached to the old track and the start waits'
    driver.runtimeState.lastTransportPlaybackSnapshot.positionMillis == 9000L
    driver.runtimeState.announcementPlaybackSnapshot == null

    when: 'the matching track reports a position'
    driver.announcementPositionCaptureCallback(new hubitat.scheduling.AsyncResponse(status: 200, data:
      '<Envelope><Body><GetPositionInfoResponse><Track>2</Track><TrackURI>x-sonos-http:song-a.mp4</TrackURI>' +
      '<RelTime>00:01:12</RelTime></GetPositionInfoResponse></Body></Envelope>'), capture.data)

    then: 'the fresh reading replaces the stale one'
    driver.runtimeState.announcementPlaybackSnapshot.positionMillis == 72000L
  }

  def "a source that cannot report a position is interrupted without a stale one"() {
    given:
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '1', positionMillis: 9000L,
      positionObservedAt: System.currentTimeMillis() - 30000L, transportState: 'PLAYING'
    ]
    driver.componentPlayStreamWithRestoreLocal('http://example.test/speech', 2, 4G)
    Map capture = driver.asyncCalls.find { it.cb == 'announcementPositionCaptureCallback' }

    when:
    driver.announcementPositionCaptureCallback(new hubitat.scheduling.AsyncResponse(status: 200, data:
      '<Envelope><Body><GetPositionInfoResponse><Track>1</Track><RelTime>NOT_IMPLEMENTED</RelTime>' +
      '</GetPositionInfoResponse></Body></Envelope>'), capture.data)

    then:
    driver.runtimeState.announcementPlaybackSnapshot.currentUri == 'x-rincon-queue:RINCON_TEST#0'
    driver.runtimeState.announcementPlaybackSnapshot.positionMillis == null
    driver.runtimeState.directStreamTtsRestore != null
  }

  def "deferred announcement aborts when a newer transport intent supersedes it"() {
    when: 'no snapshot exists, so the announcement defers with a reserved intent'
    driver.componentPlayStreamWithRestoreLocal('http://example.test/speech', 2, 4G)
    Map retry = driver.scheduled.find { it[1] == 'retryAnnouncementStart' }[2].data

    and: 'a concurrent user transport command changes the intent before the retry fires'
    driver.runtimeState.streamTransportIntentGuid = 'newer-user-intent'
    driver.retryAnnouncementStart(retry)

    then:
    !driver.asyncCalls.any { it.cb in ['setAVTransportURIAndPlayCallback', 'localControlCallback'] }
    driver.runtimeState.directStreamTtsRestore == null
    driver.logs.any { it.contains('superseded-by-newer-transport-intent') }

    when: 'a group announcement is superseded the same way'
    driver.asyncCalls.clear()
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech', 4G, 'group-superseded')
    Map groupRetry = driver.scheduled.last()[2].data
    driver.runtimeState.streamTransportIntentGuid = 'newer-user-intent'
    driver.retryAnnouncementStart(groupRetry)

    then:
    !driver.asyncCalls.any { it.cb in ['setAVTransportURIAndPlayCallback', 'localControlCallback'] }
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'group-superseded' && event.phase == 'FAILED'
    }

    when: 'a user transport command cancels the pending token outright, the retry is silent'
    driver.asyncCalls.clear()
    driver.componentPlayStreamWithRestoreLocal('http://example.test/speech', 2, 4G)
    Map cancelledRetry = driver.scheduled.last()[2].data
    driver.recordStreamTransportIntent('stop')
    driver.retryAnnouncementStart(cancelledRetry)

    then:
    !driver.asyncCalls.any { it.cb in ['setAVTransportURIAndPlayCallback', 'localControlCallback'] }
    driver.runtimeState.directStreamTtsRestore == null
  }

  def "a stop issued after an announcement validated its start is never overwritten (direct and group)"() {
    given:
    List<BigDecimal> volumes = []
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', transportState: 'STOPPED'
    ]
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level ->
      volumes.add(level)
      // The user's Stop lands between the announcement's validation and its URI dispatch.
      if(volumes.size() == 1) { delegate.recordStreamTransportIntent('stop') }
    }

    when: 'a direct stream announcement starts immediately'
    driver.componentPlayStreamWithRestoreLocal('http://example.test/speech', 2, 4G)

    then: 'the stream is never loaded and no announcement state survives'
    driver.asyncCalls.every { it.cb != 'setAVTransportURIAndPlayCallback' }
    driver.runtimeState.directStreamTtsRestore == null
    driver.runtimeState.announcementPlaybackSnapshot == null
    driver.scheduled.every { it[1] != 'restoreDirectStreamTts' }

    when: 'a group announcement starts under the same interleaving'
    volumes.clear()
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech', 4G, 'group-stop')

    then:
    driver.asyncCalls.every { it.cb != 'setAVTransportURIAndPlayCallback' }
    driver.runtimeState.groupAnnouncementStream == null
    driver.runtimeState.announcementPlaybackSnapshot == null
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'group-stop' && event.phase == 'FAILED'
    }
  }

  def "a genuine stop cancels a deferred group announcement and the parent is told at the retry"() {
    when:
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech', 4G, 'group-cancel')
    Map retry = driver.scheduled.last()[2].data
    driver.recordStreamTransportIntent('stop')
    driver.retryAnnouncementStart(retry)

    then:
    !driver.asyncCalls.any { it.cb in ['setAVTransportURIAndPlayCallback', 'localControlCallback'] }
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'group-cancel' && event.phase == 'FAILED'
    }
    driver.runtimeState.cancelledGroupAnnouncements.isEmpty()

    when: 'the same retry fires again'
    int before = playerStateMessages().size()
    driver.retryAnnouncementStart(retry)

    then: 'the parent is not told twice'
    playerStateMessages().size() == before
  }

  def "announcement play mode restore defers to a newer explicit mode change"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    Long captured = driver.currentPlayModeSequence()
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'mode-guid', currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '3',
      playMode: 'SHUFFLE', playModeSequence: captured, transportState: 'PLAYING'
    ]
    driver.runtimeState.groupAnnouncementStream = [correlationId: 'mode-guid', uri: 'http://example.test/tts.mp3',
      phase: 'ACTIVE', activeObserved: true]

    when: 'the user changes shuffle explicitly while the announcement is active'
    driver.setShuffle('off')
    Map explicitMode = driver.asyncCalls.find { it.cb == 'modeWriteCallback' }
    driver.modeWriteCallback(new hubitat.scheduling.AsyncResponse(status: 200), explicitMode.data)

    and: 'the restore runs and its play-mode write folds into the serialized lane'
    driver.restoreGroupAnnouncementPlayback('mode-guid')
    Map uriRequest = driver.asyncCalls.find { it.cb == 'announcementPlaybackUriRestored' }
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 200), uriRequest.data)
    Map seekRequest = driver.asyncCalls.find { it.cb == 'announcementPlaybackSeekRestored' }
    driver.announcementPlaybackSeekRestored(new hubitat.scheduling.AsyncResponse(status: 200), seekRequest.data)
    Map playRequest = driver.asyncCalls.find { it.cb == 'announcementPlaybackTransportRestored' }
    driver.announcementPlaybackTransportRestored(new hubitat.scheduling.AsyncResponse(status: 200), playRequest.data)

    then: 'the newer shuffle-off wins: the restore write keeps repeat but never resurrects shuffle'
    List<Map> modeCalls = driver.asyncCalls.findAll { it.cb == 'modeWriteCallback' }
    modeCalls.size() == 2
    modeCalls[1].params.body.contains('<NewPlayMode>REPEAT_ALL</NewPlayMode>')
    !modeCalls[1].params.body.contains('SHUFFLE')
    playerStateMessages().any { Map event -> event.phase == 'PLAYBACK_RESTORED' && event.restored == true }
  }

  def "raw transport status stores normalized playback state for takeover detection"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'http://example.test/new-track.mp3', transportState: 'PLAYING'
    ]
    driver.getPlaybackStatus()
    Map query = driver.asyncCalls.find { it.cb == 'transportStatusSoapCallback' }

    when:
    driver.transportStatusSoapCallback(new hubitat.scheduling.AsyncResponse(status: 200, data:
      '<Envelope><Body><GetTransportInfoResponse><CurrentTransportState>PLAYING</CurrentTransportState></GetTransportInfoResponse></Body></Envelope>'), query.data)

    then:
    driver.runtimeState.playbackState == 'PLAYBACK_STATE_PLAYING'
    driver.isExternalPlaybackActive('http://example.test/tts.mp3')

    when: 'the transport stays the queue while the announcement track plays'
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'http://example.test/tts.mp3', transportState: 'PLAYING'
    ]
    driver.runtimeState.playbackState = 'PLAYBACK_STATE_PLAYING'

    then: 'that is the announcement itself, not a takeover'
    !driver.isExternalPlaybackActive('http://example.test/tts.mp3')

    when: 'the track identity changes under the same queue'
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'http://example.test/new-track.mp3', transportState: 'PLAYING'
    ]

    then: 'the takeover is detected'
    driver.isExternalPlaybackActive('http://example.test/tts.mp3')

    when: 'the new source is still loading (idle transport)'
    driver.runtimeState.playbackState = 'PLAYBACK_STATE_IDLE'
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'http://example.test/new-track.mp3', transportState: 'STOPPED'
    ]

    then: 'the identity change alone proves the takeover'
    driver.isExternalPlaybackActive('http://example.test/tts.mp3')

    when: 'the snapshot still identifies the pre-announcement source being restored'
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', transportState: 'STOPPED'
    ]

    then: 'the source being restored is never a takeover'
    !driver.isExternalPlaybackActive('http://example.test/tts.mp3', 'x-rincon-queue:RINCON_TEST#0')

    when: 'the transport is cleared with no replacement track'
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: '', trackUri: '', transportState: 'NO_MEDIA_PRESENT'
    ]

    then: 'an empty identity is not a takeover; restore may proceed'
    !driver.isExternalPlaybackActive('http://example.test/tts.mp3')

    when: 'the direct stream restore checks takeover against transport identity, not a raw state'
    driver.runtimeState.playbackState = 'PLAYBACK_STATE_PLAYING'
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'http://example.test/new-track.mp3', transportState: 'PLAYING'
    ]
    driver.runtimeState.directStreamTtsRestore = [correlationId: 'x', streamUri: 'http://example.test/tts.mp3',
      duration: 2, previousGroupVolume: 10, announcementVolume: 0]
    driver.runtimeState.announcementPlaybackSnapshot = [correlationId: 'x', currentUri: 'x-rincon-queue:RINCON_TEST#0',
      announcementUri: 'http://example.test/tts.mp3', transportState: 'PLAYING']
    driver.asyncCalls.clear()
    driver.restoreDirectStreamTts([correlationId: 'x'])

    then: 'restore is skipped and the captured snapshot is discarded'
    driver.asyncCalls.isEmpty()
    driver.runtimeState.announcementPlaybackSnapshot == null
    driver.runtimeState.directStreamTtsRestore == null
  }

  def "takeover detection knows a queued source by its track URI and ignores a stale or cleared identity"() {
    given:
    Map original = [currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'x-sonos-http:song-a.mp4']
    driver.runtimeState.playbackState = 'PLAYBACK_STATE_PLAYING'
    driver.device.currentValues.transportURI = 'https://music.example.test/stale.mp3'

    when: 'the queued track of the pre-announcement source is playing'
    driver.runtimeState.lastTransportPlaybackSnapshot = [currentUri: original.currentUri, trackUri: original.trackUri]

    then: 'the source being restored is not a takeover'
    !driver.isExternalPlaybackActive('http://example.test/tts.mp3', original)

    when: 'another track plays under the same queue'
    driver.runtimeState.lastTransportPlaybackSnapshot = [currentUri: original.currentUri, trackUri: 'x-sonos-http:song-b.mp4']

    then:
    driver.isExternalPlaybackActive('http://example.test/tts.mp3', original)

    when: 'an observed transport carries no identity while a stale audioSource attribute remains'
    driver.runtimeState.lastTransportPlaybackSnapshot = [currentUri: '', trackUri: '']

    then: 'the lagging attribute is not evidence of a takeover'
    !driver.isExternalPlaybackActive('http://example.test/tts.mp3', original)
  }

  def "a new transport URI without a track URI drops the previous source's track identity"() {
    given:
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'x-sonos-http:song-a.mp4', transportState: 'PLAYING'
    ]

    when:
    driver.recordTransportPlaybackSnapshot([currentUri: 'x-sonosapi-hls:new-source', transportState: 'STOPPED'])

    then:
    driver.runtimeState.lastTransportPlaybackSnapshot.trackUri == null
    driver.runtimeState.lastTransportPlaybackSnapshot.currentUri == 'x-sonosapi-hls:new-source'
    driver.isExternalPlaybackActive('http://example.test/tts.mp3', [currentUri: 'x-rincon-queue:RINCON_TEST#0'])
  }

  def "a transport command issued during a playback restore stops the remaining restore stages"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'http://example.test/tts.mp3', transportState: 'PLAYING'
    ]
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'stage-guid', currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '3',
      announcementUri: 'http://example.test/tts.mp3', transportState: 'PLAYING'
    ]
    driver.runtimeState.groupAnnouncementStream = [correlationId: 'stage-guid', uri: 'http://example.test/tts.mp3',
      phase: 'ACTIVE', activeObserved: true]

    when: 'the restore dispatches its transport URI'
    driver.restoreGroupAnnouncementPlayback('stage-guid')
    Map uriRequest = driver.asyncCalls.find { it.cb == 'announcementPlaybackUriRestored' }
    driver.asyncCalls.clear()

    and: 'the user loads other content before the URI callback arrives'
    driver.recordStreamTransportIntent('setAVTransportURIAndPlay')
    driver.announcementPlaybackUriRestored(new hubitat.scheduling.AsyncResponse(status: 200), uriRequest.data)

    then: 'no seek, mode or play is sent over the newer command'
    driver.asyncCalls.isEmpty()
    driver.runtimeState.announcementPlaybackRestore == null
    driver.runtimeState.announcementPlaybackSnapshot == null
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'stage-guid' &&
          event.phase == 'PLAYBACK_RESTORED' && event.restored == false && event.skipped == 'external-playback'
    }
  }

  def "direct stream TTS restores volume when the group reports #reportedVolume"() {
    given:
    List<BigDecimal> volumes = []
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level -> volumes.add(level) }
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.groupVolume = reportedVolume
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'x-sonos-http:song-a.mp4', transportState: 'PLAYING'
    ]
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'once-guid', currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'x-sonos-http:song-a.mp4',
      announcementUri: 'http://example.test/tts.mp3', transportState: 'PLAYING',
      previousGroupVolume: 6, announcementVolume: 10
    ]
    driver.runtimeState.directStreamTtsRestore = [correlationId: 'once-guid', streamUri: 'http://example.test/tts.mp3',
      duration: 2, previousGroupVolume: 6, announcementVolume: 10]

    when:
    driver.restoreDirectStreamTts([correlationId: 'once-guid'])

    then:
    volumes == expectedWrites
    driver.scheduled.any { List job -> job[1] == 'verifyAnnouncementVolumeRestore' } == lagged

    where:
    reportedVolume | expectedWrites | lagged
    9              | [6G]           | false
    10             | [6G]           | false
    11             | [6G]           | false
    6              | [6G]           | true
    13             | []             | false
  }

  def "normal completion retries once when a delayed rounded announcement level arrives after restore"() {
    given:
    List<BigDecimal> volumes = []
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level -> volumes.add(level) }
    driver.device.currentValues.groupVolume = 6

    when:
    driver.restoreTemporaryAnnouncementVolume('verify-lagged', 6, 10)
    List verifyJob = driver.scheduled.find { List job -> job[1] == 'verifyAnnouncementVolumeRestore' }
    driver.device.currentValues.groupVolume = 9
    driver.verifyAnnouncementVolumeRestore(verifyJob[2].data)
    driver.verifyAnnouncementVolumeRestore(verifyJob[2].data)

    then:
    volumes == [6G, 6G]
  }

  def "group stream captures the pre-TTS transport and keeps it across stream replacement"() {
    given:
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', positionMillis: 41000L,
      positionObservedAt: System.currentTimeMillis(), transportState: 'PLAYING'
    ]

    when:
    driver.playerPlayGroupAnnouncementStream('http://example.test/first.mp3', 20G, 'first-guid')
    driver.playerPlayGroupAnnouncementStream('http://example.test/second.mp3', 20G, 'second-guid')

    then:
    driver.runtimeState.announcementPlaybackSnapshot.correlationId == 'second-guid'
    driver.runtimeState.announcementPlaybackSnapshot.currentUri == 'x-rincon-queue:RINCON_TEST#0'
    driver.runtimeState.announcementPlaybackSnapshot.positionMillis == 41000L
  }

  def "group announcement restore leaves an external playback takeover alone"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'external-guid', currentUri: 'x-rincon-queue:RINCON_TEST#0',
      announcementUri: 'http://example.test/tts.mp3', transportState: 'PLAYING'
    ]
    driver.device.currentValues.transportURI = 'https://music.example.test/new-track.mp3'
    driver.runtimeState.playbackState = 'PLAYBACK_STATE_PLAYING'

    when:
    driver.restoreGroupAnnouncementPlayback('external-guid')

    then:
    driver.asyncCalls.empty
    driver.runtimeState.announcementPlaybackSnapshot == null
    playerStateMessages().any { Map event ->
      event.phase == 'PLAYBACK_RESTORED' && event.skipped == 'external-playback'
    }
  }

  def "superseded announcement start restores temporary volume before GRC catches up (direct and group)"() {
    given:
    List<BigDecimal> volumes = []
    driver.device.currentValues.groupVolume = 10
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', transportState: 'STOPPED'
    ]
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level ->
      volumes.add(level)
      if(volumes.size() == 1) { delegate.recordStreamTransportIntent('stop') }
    }

    when: 'a group announcement is superseded immediately after setting volume before GRC updates'
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech.mp3', 4G, 'vol-abort-group')

    then:
    volumes == [14G, 10G]
    driver.runtimeState.groupAnnouncementStream == null
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'vol-abort-group' && event.phase == 'FAILED'
    }

    when: 'a direct announcement experiences the same lagged-GRC abort'
    volumes.clear()
    driver.device.currentValues.groupVolume = 10
    driver.componentPlayStreamWithRestoreLocal('http://example.test/speech.mp3', 2, 4G)

    then:
    volumes == [4G, 10G]
    driver.runtimeState.directStreamTtsRestore == null
  }

  def "verifyAnnouncementVolumeRestore retries stalled zero or non-zero forced restore while respecting user changes"() {
    given:
    List<BigDecimal> volumes = []
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level -> volumes.add(level) }

    when: 'forced restore runs for a zero-volume announcement over previousVolume=2 and Sonos remains stuck at 0'
    driver.device.currentValues.groupVolume = 0
    driver.restoreTemporaryAnnouncementVolume('verify-zero', 2, 0, true)
    List verifyJob = driver.scheduled.find { List job -> job[1] == 'verifyAnnouncementVolumeRestore' }

    then: 'immediate restore dispatched and verification timer scheduled for 2s'
    volumes == [2G]
    verifyJob != null
    verifyJob[0] == 2
    verifyJob[2].overwrite == true

    when: 'verification timer runs while speaker level is still stalled at announcementVolume=0'
    driver.verifyAnnouncementVolumeRestore(verifyJob[2].data)

    then: 'restore is resent once to previousVolume=2'
    volumes == [2G, 2G]

    when: 'the verification timer runs again after already consuming the marker'
    driver.verifyAnnouncementVolumeRestore(verifyJob[2].data)

    then: 'no duplicate resend occurs'
    volumes == [2G, 2G]

    when: 'Sonos already settled at previousVolume before the verification timer fires'
    volumes.clear()
    driver.scheduled.clear()
    driver.device.currentValues.groupVolume = 10
    driver.restoreTemporaryAnnouncementVolume('verify-settled', 10, 14, true)
    List settledJob = driver.scheduled.find { List job -> job[1] == 'verifyAnnouncementVolumeRestore' }
    driver.verifyAnnouncementVolumeRestore(settledJob[2].data)

    then: 'only the initial restore runs'
    volumes == [10G]

    when: 'a user sets volume back to announcementVolume before verification fires'
    volumes.clear()
    driver.scheduled.clear()
    driver.device.currentValues.groupVolume = 14
    driver.restoreTemporaryAnnouncementVolume('verify-user', 10, 14, true)
    List userJob = driver.scheduled.find { List job -> job[1] == 'verifyAnnouncementVolumeRestore' }
    driver.playerSetGroupVolume(14)
    driver.verifyAnnouncementVolumeRestore(userJob[2].data)

    then: 'verification marker is cleared so the user command is not reverted'
    volumes == [10G, 14G]
  }

  def "overlapping deferred announcements preserve earlier cancelled group announcement FAILED notification"() {
    when: 'a group announcement defers and is superseded by another deferred announcement'
    driver.playerPlayGroupAnnouncementStream('http://example.test/first.mp3', 4G, 'first-deferred')
    driver.componentPlayStreamWithRestoreLocal('http://example.test/second.mp3', 2, 4G)
    List<List> retries = driver.scheduled.findAll { List job -> job[1] == 'retryAnnouncementStart' }
    retries.each { List job -> driver.retryAnnouncementStart(job[2].data) }

    then: 'both timers survive and the cancelled group announcement emits FAILED'
    retries.size() == 2
    driver.runtimeState.cancelledGroupAnnouncements.isEmpty()
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'first-deferred' && event.phase == 'FAILED'
    }
  }

  def "stop arriving while SetAVTransportURI is in flight fails the group announcement and restores volume"() {
    given:
    List<BigDecimal> volumes = []
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level -> volumes.add(level) }
    driver.device.currentValues.groupVolume = 10
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', transportState: 'STOPPED'
    ]

    when: 'stop arrives after SetAVTransportURI dispatches but before its SOAP callback completes'
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech.mp3', 25G, 'inflight-stop')
    Map loadCall = driver.asyncCalls.find { it.cb == 'setAVTransportURIAndPlayCallback' }
    driver.enqueueTransportCommand('stop')
    driver.setAVTransportURIAndPlayCallback(new AsyncResponse(status: 200), loadCall.data)

    then:
    volumes == [35G, 10G]
    driver.runtimeState.groupAnnouncementStream == null
    driver.runtimeState.announcementPlaybackSnapshot == null
    driver.runtimeState.transportCommandQueue*.command == ['stop']
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'inflight-stop' && event.phase == 'FAILED'
    }
  }

  def "back-to-back group and direct announcements keep original snapshot even after position freshness expires"() {
    given:
    Long staleAt = System.currentTimeMillis() - 10000L
    driver.device.currentValues.groupVolume = 20
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'http://example.test/tts-1.mp3', transportState: 'PLAYING'
    ]
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'first-group', currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2',
      positionMillis: 41000L, positionObservedAt: staleAt, previousGroupVolume: 10,
      announcementVolume: 20, transportState: 'PLAYING'
    ]
    driver.runtimeState.groupAnnouncementStream = [
      correlationId: 'first-group', uri: 'http://example.test/tts-1.mp3',
      phase: 'ACTIVE', activeObserved: true, previousGroupVolume: 10, announcementVolume: 20
    ]

    when: 'a second group announcement replaces an active group announcement with a stale positionObservedAt'
    driver.playerPlayGroupAnnouncementStream('http://example.test/tts-2.mp3', 30G, 'second-group')

    then: 'it starts immediately and keeps both the captured position and original volume'
    driver.scheduled.every { List job -> job[1] != 'retryAnnouncementStart' }
    driver.runtimeState.announcementPlaybackSnapshot.correlationId == 'second-group'
    driver.runtimeState.announcementPlaybackSnapshot.positionMillis == 41000L
    driver.runtimeState.announcementPlaybackSnapshot.previousGroupVolume == 10
    driver.runtimeState.groupAnnouncementStream.previousGroupVolume == 10

    when: 'a second direct TTS replaces an active direct TTS with a stale positionObservedAt'
    driver.scheduled.clear()
    driver.runtimeState.remove('groupAnnouncementStream')
    driver.runtimeState.directStreamTtsRestore = [
      correlationId: 'first-direct', streamUri: 'http://example.test/tts-1.mp3',
      duration: 2, previousGroupVolume: 10, announcementVolume: 20
    ]
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'first-direct', currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2',
      positionMillis: 41000L, positionObservedAt: staleAt, previousGroupVolume: 10,
      announcementVolume: 20, transportState: 'PLAYING'
    ]
    driver.componentPlayStreamWithRestoreLocal('http://example.test/tts-2.mp3', 2, 30G)

    then:
    driver.scheduled.every { List job -> job[1] != 'retryAnnouncementStart' }
    driver.runtimeState.announcementPlaybackSnapshot.positionMillis == 41000L
    driver.runtimeState.directStreamTtsRestore.previousGroupVolume == 10
    driver.runtimeState.directStreamTtsRestore.streamUri == 'http://example.test/tts-2.mp3'
  }

  def "becoming a follower fails deferred group announcement and drops in-flight favorite and playlist loads"() {
    given:
    seedUpnpFavorite('22')
    seedContainerFavorite('28')
    seedUpnpPlaylist('99')

    when: 'a deferred group announcement is in flight when the player becomes a follower'
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech.mp3', 4G, 'follower-cancel')
    Map retry = driver.scheduled.last()[2].data
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><AVTransportURI val="x-rincon:RINCON_COORD"/>'))
    driver.retryAnnouncementStart(retry)

    then:
    driver.runtimeState.pendingAnnouncementRequest == null
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'follower-cancel' && event.phase == 'FAILED'
    }

    when: 'a direct favorite load callback arrives after the player became a group follower'
    driver.loadFavoriteFull('22', 'repeat all', 'replace', 'off', 'true', 'on')
    Map favCall = driver.asyncCalls.last()
    driver.asyncCalls.clear()
    driver.device.currentValues.isGrouped = 'on'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_OTHER'
    driver.device.currentValues.isGroupCoordinator = 'off'
    driver.favoriteLoadSoapCallback(new AsyncResponse(status: 200, data: ''), favCall.data)

    then: 'neither play modes nor Play are dispatched'
    driver.asyncCalls.isEmpty()
    driver.runtimeState.transportCommandQueue == null

    when: 'a container queue load or playlist load completes after becoming a follower'
    driver.device.currentValues.isGrouped = 'off'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_TEST'
    driver.device.currentValues.isGroupCoordinator = 'on'
    driver.loadFavorite('28')
    Map containerCall = driver.asyncCalls.last()
    driver.loadPlaylistFull('99', 'repeat all', 'replace', 'off', 'true', 'on')
    Map playlistCall = driveQueueLoad()
    driver.asyncCalls.clear()
    driver.device.currentValues.isGrouped = 'on'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_OTHER'
    driver.device.currentValues.isGroupCoordinator = 'off'
    driver.mediaQueueLoadSoapCallback(new AsyncResponse(status: 200, data: ''), containerCall.data)
    driver.playlistLoadSoapCallback(new AsyncResponse(status: 200, data: ''), playlistCall.data)

    then:
    driver.asyncCalls.isEmpty()
    driver.runtimeState.favoriteLoadRequestId == null
    driver.runtimeState.playlistLoadRequestId == null
  }

  def "user stop or pause during active direct or group announcement skips playback restore while restoring volume once"() {
    given:
    List<BigDecimal> volumes = []
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level -> volumes.add(level) }
    driver.device.currentValues.groupVolume = 10
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', transportState: 'STOPPED'
    ]

    when: 'a direct announcement loads cleanly, is interrupted by user stop, and its timer later fires'
    driver.componentPlayStreamWithRestoreLocal('http://example.test/tts.mp3', 2, 25G)
    Map directLoad = driver.asyncCalls.find { it.cb == 'setAVTransportURIAndPlayCallback' }
    driver.setAVTransportURIAndPlayCallback(new AsyncResponse(status: 200), directLoad.data)
    Map restoreJob = driver.scheduled.find { List job -> job[1] == 'restoreDirectStreamTts' }[2].data
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'http://example.test/tts.mp3', transportState: 'STOPPED'
    ]
    driver.enqueueTransportCommand('stop')
    driver.asyncCalls.clear()
    driver.restoreDirectStreamTts(restoreJob)

    then: 'temporary volume restores once to 10 while music playback is left stopped'
    volumes == [25G, 10G]
    driver.asyncCalls.isEmpty()
    driver.runtimeState.directStreamTtsRestore == null
    driver.runtimeState.announcementPlaybackSnapshot == null

    when: 'a group announcement loads cleanly, user pauses, and completion restore runs'
    volumes.clear()
    driver.runtimeState.remove('announcementVolumeRestoreSent')
    driver.device.currentValues.groupVolume = 10
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', transportState: 'STOPPED'
    ]
    driver.playerPlayGroupAnnouncementStream('http://example.test/tts.mp3', 25G, 'pause-group')
    Map groupLoad = driver.asyncCalls.find { it.cb == 'setAVTransportURIAndPlayCallback' }
    driver.setAVTransportURIAndPlayCallback(new AsyncResponse(status: 200), groupLoad.data)
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'http://example.test/tts.mp3', transportState: 'PAUSED_PLAYBACK'
    ]
    driver.enqueueTransportCommand('pause')
    driver.asyncCalls.clear()
    driver.restoreGroupAnnouncementPlayback('pause-group')

    then: 'temporary volume restores once without sending SetAVTransportURI for pre-announcement music'
    volumes == [35G, 10G]
    driver.asyncCalls.isEmpty()
    driver.runtimeState.groupAnnouncementStream == null
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'pause-group' &&
          event.phase == 'PLAYBACK_RESTORED' && event.restored == false && event.skipped == 'external-playback'
    }
  }

  def "mid-restore external takeover aborts later stages while Track 1 queue settle still restores target track"() {
    given:
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'http://example.test/tts.mp3', transportState: 'PLAYING'
    ]
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'settle-guid', currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '3',
      positionMillis: 45000L, announcementUri: 'http://example.test/tts.mp3', transportState: 'PLAYING'
    ]
    driver.runtimeState.groupAnnouncementStream = [
      correlationId: 'settle-guid', uri: 'http://example.test/tts.mp3', phase: 'ACTIVE', activeObserved: true
    ]

    when: 'the queue URI resets temporarily to Track 1 before Seek(TRACK_NR=3) dispatches'
    driver.restoreGroupAnnouncementPlayback('settle-guid')
    Map uriReq = driver.asyncCalls.last()
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '1', trackUri: 'x-sonos-http:song-1.mp4', transportState: 'STOPPED'
    ]
    driver.announcementPlaybackUriRestored(new AsyncResponse(status: 200), uriReq.data)

    then: 'Track 1 settling on the restored queue is not mistaken for takeover, so Seek(TRACK_NR=3) proceeds'
    Map trackSeek = driver.asyncCalls.last()
    trackSeek.cb == 'announcementPlaybackSeekRestored'
    trackSeek.params.body.contains('<Target>3</Target>')

    when: 'an external source replaces the transport URI before REL_TIME Seek dispatches'
    driver.asyncCalls.clear()
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-sonos-vli:RINCON_TEST:spotify', trackUri: 'x-sonos-spotify:ext', transportState: 'PLAYING'
    ]
    driver.announcementPlaybackSeekRestored(new AsyncResponse(status: 200), trackSeek.data)

    then: 'remaining restore stages abort without touching the external source'
    driver.asyncCalls.isEmpty()
    driver.runtimeState.announcementPlaybackRestore == null
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'settle-guid' &&
          event.phase == 'PLAYBACK_RESTORED' && event.restored == false && event.skipped == 'external-playback'
    }
  }

  def "replacing playback with autoPlay false favorite supersedes a deferred group announcement"() {
    given:
    seedUpnpFavorite('22')

    when:
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech.mp3', 4G, 'fav-cancel')
    Map retry = driver.scheduled.last()[2].data
    driver.loadFavoriteFull('22', 'preserve', 'replace', 'off', 'false', 'off')
    driver.retryAnnouncementStart(retry)

    then:
    driver.runtimeState.pendingAnnouncementRequest == null
    playerStateMessages().any { Map event ->
      event.kind == 'groupAnnouncementProgress' && event.correlationId == 'fav-cancel' && event.phase == 'FAILED'
    }
  }

  def "stopped snapshot with explicit empty currentUri starts immediately while missing URI still defers"() {
    expect:
    !driver.announcementSnapshotUsable([transportState: 'STOPPED'])
    driver.announcementSnapshotUsable([transportState: 'STOPPED', currentUri: ''])

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="STOPPED"/><AVTransportURI val=""/>'))
    driver.playerPlayGroupAnnouncementStream('http://example.test/speech.mp3', 20G, 'stopped-empty')

    then:
    driver.scheduled.every { List job -> job[1] != 'retryAnnouncementStart' }
    driver.asyncCalls.any { it.cb == 'setAVTransportURIAndPlayCallback' }
    driver.runtimeState.groupAnnouncementStream.correlationId == 'stopped-empty'
  }

  def "stale Attempt 1 position capture cannot satisfy Attempt 2 before Attempt 2 completes"() {
    given:
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: '2', transportState: 'PLAYING'
    ]

    when: 'Attempt 1 is lost and Attempt 2 starts'
    driver.componentPlayStreamWithRestoreLocal('http://example.test/speech.mp3', 2, 4G)
    Map attempt1 = driver.asyncCalls.find { it.cb == 'announcementPositionCaptureCallback' }.data
    driver.retryAnnouncementStart(driver.scheduled.last()[2].data)
    Map attempt2 = driver.asyncCalls.findAll { it.cb == 'announcementPositionCaptureCallback' }.last().data
    driver.asyncCalls.clear()
    driver.announcementPositionCaptureCallback(new AsyncResponse(status: 200, data:
        '<Envelope><Body><GetPositionInfoResponse><Track>2</Track><RelTime>00:00:05</RelTime></GetPositionInfoResponse></Body></Envelope>'), attempt1)

    then: 'late Attempt 1 is ignored and does not trigger an early start'
    driver.asyncCalls.isEmpty()
    driver.runtimeState.pendingAnnouncementRequest.positionAttempts == 2
    driver.runtimeState.announcementPlaybackSnapshot == null

    when: 'Attempt 2 completes'
    driver.announcementPositionCaptureCallback(new AsyncResponse(status: 200, data:
        '<Envelope><Body><GetPositionInfoResponse><Track>2</Track><RelTime>00:00:09</RelTime></GetPositionInfoResponse></Body></Envelope>'), attempt2)

    then:
    driver.runtimeState.announcementPlaybackSnapshot.positionMillis == 9000L
    driver.asyncCalls.any { it.cb == 'setAVTransportURIAndPlayCallback' }
  }

  def "playback status websocket events publish internal freshness state even when repeated"() {
    given:
    driver.runtimeState.playbackState = 'PLAYBACK_STATE_IDLE'

    when:
    driver.processWebsocketMessage(JsonOutput.toJson([
      [namespace: 'playback', type: 'playbackStatus'],
      [playbackState: 'PLAYBACK_STATE_IDLE', itemId: 'hdmi-input']
    ]))

    then:
    driver.runtimeState.playbackState == 'PLAYBACK_STATE_IDLE'
    driver.runtimeState.playbackStateObservedAt == null
    !driver.device.events.any { Map event -> event.name == 'lastUpdated' }
    !playerStateMessages().any { Map update -> update.kind != 'deviceAttributes' }
  }

  def "track position updates default off when the preference is null"() {
    given:
    driver.settings.remove('enableTrackPositionUpdates')

    expect:
    driver.getEnableTrackPositionUpdates() == false

    when:
    driver.migrationCleanup()

    then:
    driver.settings.enableTrackPositionUpdates == false
    !driver.device.dataValues.containsKey('enableTrackPositionUpdates')
  }

  def "legacy track position preference data is pruned while the settings preference remains authoritative"() {
    given:
    driver.settings.enableTrackPositionUpdates = true
    driver.device.dataValues.enableTrackPositionUpdates = 'false'
    driver.device.dataValues.hasBattery = 'true'
    driver.device.dataValues.isGroupCoordinator = 'true'
    driver.device.dataValues.rcSnapshotJson = '{}'

    when:
    driver.pruneOrphanedDriverPersistence()

    then:
    driver.getEnableTrackPositionUpdates()
    !driver.device.dataValues.containsKey('enableTrackPositionUpdates')
    driver.device.dataValues.hasBattery == 'true'
    !driver.device.dataValues.containsKey('isGroupCoordinator')
    !driver.device.dataValues.containsKey('rcSnapshotJson')
  }

  def "local preparation keeps the app-provisioned battery value and makes no battery request"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.dataValues.hasBattery = 'false'
    List<Map> requests = []
    driver.metaClass.httpGet = { Map params, Closure callback -> requests << params }

    when:
    driver.preparePlayerInitialization(false)

    then:
    requests.isEmpty()
    driver.device.dataValues.hasBattery == 'false'
    !driver.hasBatteryCapability()
    driver.isZgtElectionEligible()
  }

  def "a battery player may ask for ZGT but a player with unknown power source may not"() {
    when:
    driver.device.dataValues.hasBattery = 'true'

    then:
    driver.isZgtElectionEligible()

    when:
    driver.device.dataValues.remove('hasBattery')

    then:
    !driver.isZgtElectionEligible()
  }

  def "AVTransport and HTControl UPnP report home theater source and input connection"() {
    given:
    String metadata = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item><dc:title>RINCON_TEST</dc:title><upnp:class>object.item.audioItem.linein.homeTheater</upnp:class></item></DIDL-Lite>'
    Map snapshot = [currentUri: 'x-sonos-htastream:RINCON_TEST:spdif',
      currentUriClass: driver.parseAvtMetaData(metadata).class, transportState: 'PLAYING']
    driver.runtimeState.lastTransportPlaybackSnapshot = snapshot

    when:
    String classified = driver.observeUpnpPlaybackSource(snapshot)
    driver.handleHtControlPayload('<propertyset><property><TOSLinkConnected>0</TOSLinkConnected></property></propertyset>')

    then:
    classified == 'x-sonos-htastream:RINCON_TEST:spdif'
    !driver.events.any { Map event -> event.name == 'audioSource' }
    driver.events.any { Map event -> event.name == 'audioSourceSignalStatus' && event.value == 'no-signal' }
    driver.device.currentValues.htControlTosLinkConnected == '0'
    playerStateMessages().isEmpty()
  }

  def "UPnP HTControl connection event updates source signal without WebSocket metadata"() {
    given:
    driver.device.currentValues.audioSourceSignalStatus = 'no-signal'
    String metadata = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item><upnp:class>object.item.audioItem.linein.homeTheater</upnp:class></item></DIDL-Lite>'
    Map snapshot = [currentUri: 'x-sonos-htastream:RINCON_TEST:spdif', currentUriClass: driver.parseAvtMetaData(metadata).class]
    driver.observeUpnpPlaybackSource(snapshot)
    driver.runtimeState.lastTransportPlaybackSnapshot = snapshot

    when:
    driver.handleHtControlPayload('<propertyset><property><TOSLinkConnected>1</TOSLinkConnected></property></propertyset>')

    then:
    driver.events.any { Map event -> event.name == 'audioSourceSignalStatus' && event.value == 'signal' }
  }

  def "WebSocket playback metadata no longer drives home theater signal observations"() {
    when:
    driver.processWebsocketMessage(JsonOutput.toJson([
      [namespace: 'playbackMetadata', type: 'metadataStatus'],
      [container: [type: 'linein.homeTheater.hdmi', htInputFormat: [streamDescription: 'Signal']]]
    ]))

    then:
    !driver.events.any { Map event -> event.name == 'audioSourceSignalStatus' }
  }

  def "only the latest stream callback plays and duplicate callbacks are ignored"() {
    given:
    driver.asyncCalls.clear()
    driver.setAVTransportURIAndPlay('http://example.test/first.mp3')
    Map first = driver.asyncCalls.last().data
    driver.setAVTransportURIAndPlay('http://example.test/second.mp3')
    Map second = driver.asyncCalls.last().data
    hubitat.scheduling.AsyncResponse response = new hubitat.scheduling.AsyncResponse(status: 200)

    when:
    driver.setAVTransportURIAndPlayCallback(response, first)

    then:
    first.streamTransportIntentGuid != second.streamTransportIntentGuid
    driver.runtimeState.transportCommandQueue == null

    when:
    driver.setAVTransportURIAndPlayCallback(response, second)
    driver.setAVTransportURIAndPlayCallback(response, second)

    then:
    driver.runtimeState.transportCommandQueue*.command == ['play']
  }

  def "set-only media request supersedes pending stream autoplay"() {
    given:
    driver.asyncCalls.clear()
    driver.setAVTransportURIAndPlay('http://example.test/first.mp3')
    Map data = driver.asyncCalls.last().data

    when:
    driver.setAVTransportURI('http://example.test/second.mp3')
    driver.setAVTransportURIAndPlayCallback(new hubitat.scheduling.AsyncResponse(status: 200), data)

    then:
    driver.runtimeState.transportCommandQueue == null
  }

  def "transport command arriving during HTTP diagnostics supersedes stream autoplay"() {
    given:
    driver.setAVTransportURIAndPlay('http://example.test/first.mp3')
    Map data = driver.asyncCalls.last().data
    driver.metaClass.localControlCallback = { hubitat.scheduling.AsyncResponse response, Map callbackData ->
      driver.enqueueTransportCommand('pause')
    }

    when:
    driver.setAVTransportURIAndPlayCallback(new hubitat.scheduling.AsyncResponse(status: 200), data)

    then:
    driver.runtimeState.transportCommandQueue*.command == ['pause']
  }

  def "integer and decimal balance commands send identical stereo SOAP requests"() {
    given:
    driver.device.dataValues.rightChannelId = 'RINCON_RIGHT'
    driver.device.dataValues.secondaryIds = 'RINCON_RIGHT'
    List<Map> requests = []
    driver.metaClass.postSonosSoapAsync = { String callback, Map params -> requests.add(params) }

    when:
    driver.setBalance(level)

    then:
    requests.size() == 2
    requests[0].body.contains('<Channel>' + firstChannel + '</Channel>')
    ((requests[0].body =~ /<DesiredVolume>([^<]+)<\/DesiredVolume>/)[0][1] as BigDecimal) == firstVolume
    requests[1].body.contains('<DesiredVolume>100</DesiredVolume>')
    driver.events.findAll { Map event -> event.name == 'balance' }.empty

    where:
    level | firstChannel | firstVolume
    10    | 'LF'         | 50
    10.0G | 'LF'         | 50
    -10   | 'RF'         | 50
    -10.0G| 'RF'         | 50
    0     | 'LF'         | 100
    0.0G  | 'LF'         | 100
  }

  def "mute child commands send player mute requests"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    com.hubitat.app.DeviceWrapper child = new com.hubitat.app.DeviceWrapper(dataValues: [command: 'Mute'])

    when:
    driver.componentOn(child)
    driver.componentOff(child)

    then:
    driver.asyncCalls.collect { it.params.headers.SOAPAction } == [
      'urn:schemas-upnp-org:service:RenderingControl:1#SetMute',
      'urn:schemas-upnp-org:service:RenderingControl:1#SetMute']
    driver.asyncCalls.collect { it.params.body.contains('<DesiredMute>true</DesiredMute>') } == [true, false]
  }

  def "mute child refresh reports valid switch states"() {
    given:
    dwinks.hubitat.stubs.MockDevice child = new dwinks.hubitat.stubs.MockDevice(
      deviceNetworkId: driver.getMuteControlChildDNI(), dataValues: [command: 'Mute'])
    driver.children.clear()
    driver.children.add(child)
    driver.device.currentValues.mute = muteState

    when:
    driver.componentRefresh(child)

    then:
    child.currentValue('switch') == switchState

    cleanup:
    driver.children.clear()

    where:
    muteState | switchState
    'muted'   | 'on'
    'unmuted' | 'off'
    null      | 'off'
  }

  def "missing component child is ignored without scheduling a retry"() {
    given:
    String dni = driver.getMuteControlChildDNI()
    driver.children.clear()

    when:
    driver.sendChildEvent(null, 'switch', 'on')

    then:
    driver.scheduled.empty
    driver.state.isEmpty()

    cleanup:
    driver.children.clear()
  }

  def "component child event is sent directly without scheduling a drain"() {
    given:
    dwinks.hubitat.stubs.MockDevice child = new dwinks.hubitat.stubs.MockDevice(
      deviceNetworkId: driver.getMuteControlChildDNI())
    driver.children.clear()
    driver.children.add(child)
    driver.sendChildEvent(child, 'switch', 'on')

    child.events*.value == ['on']
    driver.scheduled.empty

    cleanup:
    driver.children.clear()
  }

  def "stereo companion selection supports either front channel and excludes surrounds"() {
    expect:
    driver.selectStereoCompanionId(members, ownId) == companionId

    where:
    members | ownId | companionId
    [[id: 'left', channelMap: ['LF']], [id: 'right', channelMap: ['RF']]] | 'left' | 'right'
    [[id: 'right', channelMap: ['RF']], [id: 'left', channelMap: ['LF']]] | 'right' | 'left'
    [[id: 'bar', channelMap: ['LF', 'RF']], [id: 'rear', channelMap: ['LR']]] | 'bar' | null
    [[id: 'solo', channelMap: []]] | 'solo' | null
    null | 'solo' | null
  }

  def "legacy self-referencing stereo ID resolves to companion IP"() {
    given:
    driver.device.dataValues.secondaryIds = 'OTHER'
    driver.device.dataValues.secondaryDeviceIps = '192.168.1.51'

    when:
    driver.setRightChannelRincon('RINCON_TEST')

    then:
    driver.getRightChannelRincon() == 'OTHER'
    driver.getRightChannelDeviceIp() == '192.168.1.51'

    when: 'discovery no longer has a matching companion'
    driver.setRightChannelRincon('MISSING')

    then:
    driver.getRightChannelRincon() == null
    driver.getRightChannelDeviceIp() == null
  }

  def "saving preferences and installation invoke initialization"() {
    given:
    HubitatScriptHarness lifecycleDriver = ScriptLoader.load(
      new File('../Drivers/Component/SonosAdvPlayer.groovy'), new File('../Libraries'), true)
    Integer initialized = 0
    Integer settingsUpdated = 0
    lifecycleDriver.metaClass.initialize = { -> initialized++ }
    lifecycleDriver.metaClass.handleSettingsUpdate = { -> settingsUpdated++ }

    when:
    lifecycleDriver.installed()
    lifecycleDriver.updated()

    then:
    // installed() leaves initialization to the app, which calls it once addChildDevice has returned
    initialized == 0
    settingsUpdated == 1
  }

  def "stereo child creation and repair populate connection data and initialize once"() {
    given:
    HubitatScriptHarness childDriver = ScriptLoader.load(
      new File('../Drivers/Component/SonosAdvPlayer.groovy'), new File('../Libraries'), true)
    childDriver.device.dataValues = [id: 'MAIN', rightChannelId: 'MAIN',
      secondaryIds: 'OTHER', secondaryDeviceIps: '192.168.1.51']
    dwinks.hubitat.stubs.MockDevice child = new dwinks.hubitat.stubs.MockDevice(
      deviceNetworkId: childDriver.getRightChannelChildDNI())
    Integer initialized = 0
    Integer created = 0
    child.metaClass.initialize = { -> initialized++ }
    childDriver.metaClass.addChildDevice = { String namespace, String type, String dni, Map props ->
      created++
      childDriver.children.add(child)
      return child
    }

    when:
    childDriver.createRemoveRightChannelChildDevice(true)
    childDriver.createRemoveRightChannelChildDevice(true)

    then:
    created == 1
    initialized == 1
    child.dataValues == [deviceIp: '192.168.1.51', id: 'OTHER']

    when: 'an existing child needs its endpoint repaired'
    childDriver.device.dataValues.secondaryDeviceIps = '192.168.1.52'
    childDriver.createRemoveRightChannelChildDevice(true)

    then:
    initialized == 2
    child.getDataValue('deviceIp') == '192.168.1.52'
    child.getDataValue('deviceIp') == '192.168.1.52'

    when:
    childDriver.createRemoveRightChannelChildDevice(false)

    then:
    childDriver.children.empty
  }

  def "sleep timer preference creates a stable player child and removes it when disabled"() {
    given:
    driver.children.clear()

    when:
    driver.createRemoveSleepTimerChildDevice(true)
    driver.createRemoveSleepTimerChildDevice(true)

    then:
    driver.children.size() == 1
    driver.children[0].deviceNetworkId == 'SONOS-TEST-DNI-SleepTimer'
    driver.children[0].dataValues.playerDni == 'SONOS-TEST-DNI'

    when:
    driver.createRemoveSleepTimerChildDevice(false)

    then:
    driver.children.isEmpty()
  }

  def "sleep timer commands use AVTransport and query response updates child state"() {
    given:
    driver.children.clear()
    driver.createRemoveSleepTimerChildDevice(true)
    driver.asyncCalls.clear()

    when:
    driver.setSleepTimer('01:25:30')
    Map setRequest = driver.asyncCalls.last()

    then:
    setRequest.cb == 'sleepTimerSetCallback'
    setRequest.params.headers.SOAPAction.endsWith('#ConfigureSleepTimer')
    setRequest.params.body.contains('<NewSleepTimerDuration>01:25:30</NewSleepTimerDuration>')

    when:
    driver.setSleepTimer('01:99:00')
    driver.cancelSleepTimer()
    Map cancelRequest = driver.asyncCalls.last()

    then:
    driver.asyncCalls.size() == 2
    cancelRequest.params.headers.SOAPAction.endsWith('#ConfigureSleepTimer')
    cancelRequest.params.body.contains('<NewSleepTimerDuration></NewSleepTimerDuration>')

    when:
    driver.asyncCalls.clear()
    driver.getSleepTimer()
    Map queryRequest = driver.asyncCalls.last()
    driver.sleepTimerGetCallback(new hubitat.scheduling.AsyncResponse(status: 200,
      data: '<GetRemainingSleepTimerDurationResponse><RemainingSleepTimerDuration>00:12:34</RemainingSleepTimerDuration><CurrentSleepTimerGeneration>7</CurrentSleepTimerGeneration></GetRemainingSleepTimerDurationResponse>'), queryRequest.data)

    then:
    queryRequest.params.headers.SOAPAction.endsWith('#GetRemainingSleepTimerDuration')
    driver.children[0].currentValues.remainingDuration == '00:12:34'
    driver.children[0].currentValues.sleepTimerState == 'active'
    driver.children[0].currentValues.generation == '7'

    when:
    driver.sleepTimerGetCallback(new hubitat.scheduling.AsyncResponse(status: 200,
      data: '<GetRemainingSleepTimerDurationResponse><RemainingSleepTimerDuration></RemainingSleepTimerDuration><CurrentSleepTimerGeneration>0</CurrentSleepTimerGeneration></GetRemainingSleepTimerDurationResponse>'), null)

    then:
    driver.children[0].currentValues.remainingDuration == '00:00:00'
    driver.children[0].currentValues.sleepTimerState == 'inactive'
    driver.children[0].currentValues.generation == '0'
  }

  def "incomplete stereo discovery waits without creating a child or clearing preference"() {
    given:
    driver.settings.createRightChannelChildDevice = true
    driver.children.clear()

    when:
    driver.createRemoveRightChannelChildDevice(true)

    then:
    driver.children.empty
    !driver.device.updatedSettings.containsKey('createRightChannelChildDevice')
  }

  def setupSpec() {
    File file = new File('../Drivers/Component/SonosAdvPlayer.groovy')
    assert file.exists(), "Could not find ${file.absolutePath}"
    driver = ScriptLoader.load(file, new File('../Libraries'), true)
    driver.binding.setVariable('interfaces', [
      rawSocket: new Expando(
        connect: { Map options, String host, Integer port ->
          Closure inputReader = options.inputReader as Closure
          options.inputReader = { Object data ->
            byte[] bytes = data == null ? new byte[0] : data.toString().getBytes('UTF-8')
            inputReader.call(new ByteArrayInputStream(bytes), { String message -> driver.parse(message) })
          }
          rawConnections << [options: options, host: host, port: port]
        },
        sendMessage: { String message -> rawRequests << message },
        close: { -> }
      ),
      webSocket: new Expando(
        sendMessage: { String message -> websocketMessages << message },
        connect: { Object... args -> websocketConnections << args.toList() },
        close: { -> }
      )
    ])
    rawSocket = driver.binding.getVariable('interfaces').rawSocket
  }

  void applyMockAppPlayerAttributes(Map payload) {
    parentPlayerUpdates << new LinkedHashMap(payload)
    Map attributes = payload?.attributes instanceof Map ? (Map)payload.attributes : [:]
    attributes.each { Object name, Object value ->
      if(name == 'currentFavorite' && value instanceof Map) {
        value = ((Map)value).label?.toString() ?: 'No favorite playing'
      }
      driver.device.sendEvent(name: name.toString(), value: value)
    }
  }

  def setup() {
    driver.metaClass = driver.class.metaClass
    driver.LOGGING_OVERRIDE_BY_DNI.clear()
    parentPlayerUpdates.clear()
    parentPlayerRequests.clear()
    parentPlayerPresence.clear()
    parentPlayerCommands.clear()
    driver.PARENT_SEQUENCE_BY_DNI.clear()
    driver.binding.getVariable('interfaces').rawSocket = rawSocket
    driver.settings = [logEnable: true, debugLogEnable: true, traceLogEnable: true]
    driver.logs.clear()
    driver.asyncCalls.clear()
    driver.events.clear()
    driver.locationEvents.clear()
    driver.scheduled.clear()
    driver.unschedules.clear()
    websocketMessages.clear()
    websocketConnections.clear()
    rawConnections.clear()
    rawRequests.clear()
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'
    driver.runtimeState.clear()
    // Most behavior is exercised on a player this load has already set up.
    driver.runtimeState.playerInitialized = true
    driver.state.clear()
    driver.binding.setVariable('atomicState', [:])
    driver.device.dataValues.clear()
    // Notifications in these tests arrive on a current subscription's callback path.
    ['avTransport', 'renderingControl', 'groupRenderingControl', 'htControl', 'zgt', 'contentDirectory', 'alarmClock'].each { String key ->
      driver.getPendingSubscribeTokens().put(key, 'test-token')
    }
    driver.device.currentValues.clear()
    driver.device.events.clear()
    driver.device.dataValues.id = 'RINCON_TEST'
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.zgtMemberHostByPlayerId.clear()
    driver.metaClass.getParent = { -> new Expando(
      playerStateUpdate: { Map payload -> parentPlayerUpdates << new LinkedHashMap(payload) },
      playerAppRequest: { Map payload -> parentPlayerRequests << new LinkedHashMap(payload) },
      playerGroupTopologyOperationUpdate: { Map payload -> parentPlayerUpdates << [kind:'groupTopologyOperation', payload:new LinkedHashMap(payload)] },
      putPlayerUpnpEvents: { Map payload -> parentPlayerUpdates << new LinkedHashMap(payload) },
      putAvtEvents: { String rincon, List<Map> events, Object epoch, Object sequence -> parentPlayerUpdates << [kind:'avtEvents', rincon:rincon, events:new ArrayList(events)] },
      putRcEvents: { String dni, List<Map> events, Object epoch, Object sequence -> parentPlayerUpdates << [kind:'rcEvents', dni:dni, events:new ArrayList(events), epoch:epoch, sequence:sequence] },
      setZgtPayload: { Map payload -> parentPlayerUpdates << [kind:'zgtPayload', payload:new LinkedHashMap(payload)] },
      playerArrived: { String rincon, String dni, String name -> parentPlayerPresence << [kind:'arrived', rincon:rincon, dni:dni, name:name] },
      playerDeparted: { String rincon, String dni, String name -> parentPlayerPresence << [kind:'departed', rincon:rincon, dni:dni, name:name] },
      groupAnnouncementProgress: { String corr, String phase, Map payload, String dni -> parentPlayerUpdates << ([kind:'groupAnnouncementProgress', correlationId:corr, phase:phase] + (payload ?: [:])) }
    ) }
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.location.metaClass.getHub = { -> new Expando(localIP: '192.168.1.4', localSrvPortTCP: 39501) }
    driver.upnpRequestQueues.clear()
    driver.eventTimestamps.clear()
    driver.subscriptionExpiryEpochs.clear()
    driver.device.currentValues.groupId = 'GROUP_TEST'
    driver.runtimeState.websocketStatus = 'open'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_TEST'
    driver.device.currentValues.isGroupCoordinator = 'on'
    driver.metaClass.getParent = { -> new Expando(
      getCurrentVersion: { -> driver.SAC_RELEASE },
      playerAttributeUpdate: { Map payload -> applyMockAppPlayerAttributes(payload) },
      playerCommandRequest: { Map payload -> parentPlayerCommands << new LinkedHashMap(payload); true },
      flushGroupDeviceState: { String coordinatorId, Map volumeAttrs, Map playbackAttrs ->
        parentPlayerUpdates << [kind: 'groupDeviceState', coordinatorId: coordinatorId,
          volumeAttrs: volumeAttrs ? new LinkedHashMap(volumeAttrs) : null,
          playbackAttrs: playbackAttrs ? new LinkedHashMap(playbackAttrs) : [:]]
      },
      playerGroupTopologyOperationUpdate: { Map payload -> parentPlayerUpdates << [kind: 'groupTopologyOperation', payload: new LinkedHashMap(payload)] },
      putAvtEvents: { String rincon, List<Map> events, Object epoch, Object sequence -> parentPlayerUpdates << [kind:'avtEvents', rincon:rincon, events:new ArrayList(events)] },
      putRcEvents: { String dni, List<Map> events, Object epoch, Object sequence -> parentPlayerUpdates << [kind:'rcEvents', dni:dni, events:new ArrayList(events), epoch:epoch, sequence:sequence] },
      putPlayerUpnpEvents: { Map payload -> parentPlayerUpdates << new LinkedHashMap(payload) },
      setZgtPayload: { Map payload -> parentPlayerUpdates << [kind:'zgtPayload', payload:new LinkedHashMap(payload)] },
      playerPreferencesUpdated: { Map payload -> parentPlayerUpdates << [kind:'playerPreferences', payload:new LinkedHashMap(payload)] },
      playerArrived: { String rincon, String dni, String name -> parentPlayerPresence << [kind:'arrived', rincon:rincon, dni:dni, name:name] },
      playerDeparted: { String rincon, String dni, String name -> parentPlayerPresence << [kind:'departed', rincon:rincon, dni:dni, name:name] },
      groupAnnouncementProgress: { String corr, String phase, Map payload, String dni -> parentPlayerUpdates << ([kind:'groupAnnouncementProgress', correlationId:corr, phase:phase] + (payload ?: [:])) }
    ) }
    driver.favoritesMap.clear()
    driver.playlistsMap.clear()
    driver.catalogStates.clear()
    driver.runtimeStateByDni.remove('SONOS-OTHER-DNI')
    driver.pendingGroupedPlayerVolumes.clear()
  }

  def "player escaping helpers handle HTML, XML, and layered XML entities consistently"() {
    expect:
    driver.escapeQueueHtml("A&B <'\"") == 'A&amp;B &lt;&#39;&quot;'
    driver.escapeSoapXmlText("A&B <'\"") == 'A&amp;B &lt;&apos;&quot;'
    driver.unEscapeMetaData('&amp;lt;title&amp;gt;A&amp;lt;/title&amp;gt;') == '<title>A</title>'
    driver.normalizeLogLevel('INFO') == 'info'
    driver.splitTokens('a,,b,', ',') == ['a', 'b']
    driver.splitTokens(null, ',').empty
    driver.parseSonosDurationSeconds('1:02:03') == 3723
    driver.parseSonosDurationSeconds('invalid') == null
  }


  def "audioClip websocket statuses are sent straight to the parent app"() {
    given:
    driver.device.events.clear()
    parentPlayerUpdates.clear()
    driver.metaClass.getParent = { -> new Expando(
      putAudioClipStatus: { String dni, Map status, Object epoch, Object sequence ->
        parentPlayerUpdates << [kind:'audioClipStatus', dni:dni, status:new LinkedHashMap(status), epoch:epoch, sequence:sequence] }) }
    String message = JsonOutput.toJson([
      [namespace: 'audioClip:1', name: 'audioClipStatus', type: 'audioClipStatus'],
      [_objectType: 'audioClipStatus', audioClips: [[_objectType: 'audioClip',
        id: 'sonos-clip-id', name: 'request-name', appId: 'com.dwinks.sonos.advanced',
        priority: 'HIGH', clipType: 'CUSTOM', status: 'ACTIVE']]]
    ])

    when:
    driver.processWebsocketMessage(message)

    then:
    !driver.events.any { Map item -> item.name == 'audioClipStatus' }
    Map update = parentPlayerUpdates.find { Map item -> item.kind == 'audioClipStatus' }
    update != null
    update.status == [appId: 'com.dwinks.sonos.advanced', name: 'request-name', id: 'sonos-clip-id',
      priority: 'HIGH', clipType: 'CUSTOM', status: 'ACTIVE']
    update.epoch != null
    update.sequence != null
  }

  def "every primary websocket open subscribes to audioClip"() {
    when:
    driver.setWebSocketStatus('open')

    then:
    websocketMessages.any { String message ->
      List parsed = (List)new JsonSlurper().parseText(message)
      ((Map)parsed[0]).namespace == 'audioClip' && ((Map)parsed[0]).command == 'subscribe'
    }
  }

  def "player initialization starts subscriptions and websocket locally"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_OTHER'
    driver.device.currentValues.isGroupCoordinator = 'off'

    when:
    driver.initialize()

    then:
    websocketConnections.size() == 1
    websocketConnections[0].last() == 'wss://192.168.1.50:1443/websocket/api'
    !parentPlayerUpdates.any { Map event -> event.kind?.toString()?.startsWith('initialization') }
  }

  def "a new player is brought up in a single pass with no phased secondary configuration"() {
    expect:
    driver.respondsTo('secondaryConfiguration').isEmpty()
    driver.respondsTo('secondaryConfigurationPhase4').isEmpty()
    !driver.respondsTo('provisioningDataChanged', [Boolean] as Object[]).isEmpty()
  }

  def "initialization does not prune persisted values"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.dataValues.leftoverFromAnOldRelease = 'x'

    when:
    driver.initialize()

    then:
    driver.device.dataValues.leftoverFromAnOldRelease == 'x'
  }

  def "configure still prunes values left by older releases"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.dataValues.leftoverFromAnOldRelease = 'x'

    when:
    driver.configure()

    then:
    !driver.device.dataValues.containsKey('leftoverFromAnOldRelease')
  }

  def "initialize forwards first-since-load and manual requests without doing network setup"() {
    given:
    List<String> reasons = []
    driver.metaClass.getParent = { -> new Expando(playerInitRequested: { String dni, String reason -> reasons << reason }) }

    when:
    driver.initialize()
    driver.initialize()

    then:
    reasons == ['firstSinceLoad', 'manual']
    driver.runtimeState[driver.LOCAL_PREP_RUNTIME_KEY] == true
    driver.runtimeState[driver.INITIALIZED_RUNTIME_KEY] == null
    websocketConnections.isEmpty()
    rawConnections.isEmpty()
    driver.scheduled.any { List job -> job[1] == 'startupFallbackCheck' }

    when: 'a driver class reload clears its static state'
    driver.runtimeState.clear()
    reasons.clear()
    driver.initialize()

    then:
    reasons == ['firstSinceLoad']
    websocketConnections.isEmpty()
    rawConnections.isEmpty()
  }

  def "initialize clears stale track position attributes when preference is disabled"() {
    given:
    driver.device.currentValues.trackPosition = 42L
    driver.device.currentValues.trackPositionUpdated = 123456L
    driver.metaClass.getParent = { -> new Expando(playerInitRequested: { String dni, String reason -> }) }

    when:
    driver.initialize()

    then:
    driver.device.currentValues.trackPosition == 0L
    driver.device.currentValues.trackPositionUpdated == 0L
    !driver.scheduled.any { List job -> job[1] == 'queryTrackPosition' }
  }

  def "initializeAfterReload asks the app to sequence setup"() {
    given:
    List<String> reasons = []
    driver.runtimeState.clear()
    driver.metaClass.getParent = { -> new Expando(playerInitRequested: { String dni, String reason -> reasons << reason }) }

    when:
    driver.initializeAfterReload()

    then:
    reasons == ['firstSinceLoad']
    driver.runtimeState[driver.LOCAL_PREP_RUNTIME_KEY] == true
    websocketConnections.isEmpty()
    rawConnections.isEmpty()
  }

  def "a missing parent falls back to direct network setup with a warning"() {
    given:
    driver.metaClass.getParent = { -> null }

    when:
    driver.initialize()

    then:
    driver.logs.any { String line -> line.startsWith('WARN') && line.contains('setting up locally') }
    websocketConnections.size() == 1
    driver.runtimeState[driver.INITIALIZED_RUNTIME_KEY] == true
  }

  def "initialize and the reload path share one first-load claim"() {
    given:
    List<String> reasons = []
    driver.runtimeState.clear()
    driver.metaClass.getParent = { -> new Expando(playerInitRequested: { String dni, String reason -> reasons << reason }) }

    when:
    driver.initialize()
    driver.initializeAfterReload()

    then:
    reasons == ['firstSinceLoad']

    when: 'after a reload the NOTIFY path claims first and a later initialize is manual'
    driver.runtimeState.clear()
    reasons.clear()
    driver.initializeAfterReload()
    driver.initialize()

    then:
    reasons == ['firstSinceLoad', 'manual']
  }

  def "a burst of unplaced NOTIFYs before setup schedules one reload check-in"() {
    given:
    driver.runtimeState.clear()
    driver.scheduled.clear()

    when:
    (0..<20).each { Integer index ->
      String requestLine = "NOTIFY /avt/old-${index} HTTP/1.1".toString()
      driver.acceptNotifySubscription('AVTransport', [(requestLine): '', 'SID': "uuid:before-${index}".toString()])
    }

    then:
    driver.scheduled.count { List job -> job[1] == 'initializeAfterReload' } == 1
    driver.scheduled.find { List job -> job[1] == 'initializeAfterReload' }[2].overwrite == true

    when: 'initialize already claimed this load'
    driver.runtimeState.clear()
    driver.scheduled.clear()
    driver.metaClass.getParent = { -> new Expando(playerInitRequested: { String dni, String reason -> }) }
    driver.initialize()
    driver.scheduled.clear()
    driver.acceptNotifySubscription('AVTransport', ['NOTIFY /avt/old HTTP/1.1': '', 'SID': 'uuid:before'])

    then:
    !driver.scheduled.any { List job -> job[1] == 'initializeAfterReload' }
  }

  def "NOTIFY counts reach the app only inside the startup measurement window"() {
    given:
    List<String> reported = []
    driver.metaClass.getParent = { -> new Expando(playerNotifyObserved: { String dni, String service, Object epoch, Object seq -> reported << service }) }
    driver.runtimeState.remove(driver.STARTUP_NOTIFY_REPORT_UNTIL_RUNTIME_KEY)

    when: 'steady state'
    driver.reportStartupNotify('AVTransport', [:])

    then:
    reported.isEmpty()

    when:
    driver.openStartupNotifyReportWindow()
    driver.reportStartupNotify('AVTransport', [:])

    then:
    reported == ['AVTransport']

    when: 'the window has passed'
    driver.runtimeState[driver.STARTUP_NOTIFY_REPORT_UNTIL_RUNTIME_KEY] = driver.now() - 1L
    driver.reportStartupNotify('AVTransport', [:])

    then:
    reported == ['AVTransport']
  }

  def "releasing ZGT ownership retires a running owner phase so a later token is accepted"() {
    given:
    driver.runtimeState.clear()
    driver.metaClass.subscribeToZgtEvents = { String token, String phase -> }
    driver.metaClass.subscribeToAlarmClockEvents = { String token, String phase -> }
    driver.startupSubscribeZgt('timed-out-token')

    expect:
    driver.startupBusy()
    !driver.beginStartupPhase('full', 'next-token', ['profile'])

    when:
    driver.releaseZgtOwnership(500L)

    then:
    !driver.startupBusy()
    driver.runtimeState[driver.STARTUP_PHASES_RUNTIME_KEY].zgt.status == 'cancelled'
    driver.beginStartupPhase('full', 'next-token', ['profile'])
  }

  def "a phase abandoned by an earlier token stops blocking after the abandon limit"() {
    given:
    driver.runtimeState.clear()
    driver.beginStartupPhase('full', 'old-token', ['profile'])

    expect:
    !driver.beginStartupPhase('full', 'new-token', ['profile'])

    when:
    driver.runtimeState[driver.STARTUP_PHASES_RUNTIME_KEY].full.startedAt = driver.now() - driver.STARTUP_PHASE_ABANDON_MS - 1L

    then:
    driver.beginStartupPhase('full', 'new-token', ['profile'])
  }

  def "an elected player that still holds a live ZGT lease releases it and subscribes afresh"() {
    given:
    driver.runtimeState.clear()
    driver.setSid('zgt', 'uuid:old-zgt')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-zgt', Instant.now().getEpochSecond() + 1800L)

    expect:
    driver.subValid('zgt')

    when:
    driver.startupSubscribeZgt('fresh-token')

    then: 'the first request releases the old lease'
    driver.getSid('zgt') == null
    rawRequests[0].startsWith('UNSUBSCRIBE ')
    rawRequests[0].contains('SID: uuid:old-zgt')

    when:
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\n\r\n')

    then: 'a new ZGT SUBSCRIBE follows'
    rawRequests.drop(1).any { String request -> request.startsWith('SUBSCRIBE /ZoneGroupTopology/Event') }
  }

  def "startupOwnsZgt requires the owner flag and a live ZGT lease"() {
    given:
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true

    expect: 'no SID after a driver reload'
    !driver.startupOwnsZgt()

    when:
    driver.setSid('zgt', 'uuid:zgt-live')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-zgt', Instant.now().getEpochSecond() + 1800L)

    then:
    driver.startupOwnsZgt()

    when:
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = false

    then:
    !driver.startupOwnsZgt()
  }

  def "startup fallback stops waiting on a session that keeps a player queued past the maximum wait"() {
    given:
    driver.runtimeState.remove(driver.INITIALIZED_RUNTIME_KEY)
    int setupCalls = 0
    driver.metaClass.performNetworkInitialization = { -> setupCalls++ }
    driver.metaClass.reevaluateZgtElection = { -> }
    driver.metaClass.getParent = { -> new Expando(playerStartupStatus: { String dni -> 'queued' }) }

    when: 'the first check records when the wait began'
    driver.startupFallbackCheck([dni: 'SONOS-TEST-DNI'])
    List job = driver.scheduled.find { List j -> j[1] == 'startupFallbackCheck' }

    then:
    setupCalls == 0
    job[2].data.waitingSince instanceof Number

    when: 'the session still lists the player as queued after the maximum wait'
    driver.scheduled.clear()
    driver.startupFallbackCheck([dni: 'SONOS-TEST-DNI',
      waitingSince: (job[2].data.waitingSince as Long) - driver.STARTUP_FALLBACK_MAX_WAIT_SECONDS * 1000L])

    then:
    setupCalls == 1
    !driver.scheduled.any { List j -> j[1] == 'startupFallbackCheck' }
    driver.logs.any { String line -> line.startsWith('WARN') && line.contains('falling back') }
  }

  def "startup fallback does nothing for a player already set up this load"() {
    given:
    int statusReads = 0
    driver.metaClass.getParent = { -> new Expando(playerStartupStatus: { String dni -> statusReads++; 'unknown' }) }

    when:
    driver.startupFallbackCheck([dni: 'SONOS-TEST-DNI'])

    then:
    statusReads == 0
    !driver.scheduled.any { List j -> j[1] == 'startupFallbackCheck' }
  }

  def "startup fallback rearms for queued or active players ignores done and sets up unknown players"() {
    given:
    driver.runtimeState.remove(driver.INITIALIZED_RUNTIME_KEY)
    int setupCalls = 0
    int electionCalls = 0
    driver.metaClass.performNetworkInitialization = { -> setupCalls++ }
    driver.metaClass.reevaluateZgtElection = { -> electionCalls++ }
    driver.metaClass.getParent = { -> new Expando(playerStartupStatus: { String dni -> status }) }

    when:
    driver.startupFallbackCheck([dni: 'SONOS-TEST-DNI'])

    then:
    (driver.scheduled.any { List job -> job[1] == 'startupFallbackCheck' }) == shouldRearm
    setupCalls == expectedSetups
    electionCalls == expectedSetups
    (driver.logs.any { String line -> line.startsWith('WARN') && line.contains('falling back') }) == shouldWarn

    where:
    status    | shouldRearm | expectedSetups | shouldWarn
    'queued'  | true        | 0              | false
    'active'  | true        | 0              | false
    'done'    | false       | 0              | false
    'unknown' | false       | 1              | true
  }

  def "disabled player attributes only publish resets for stale values"() {
    given:
    driver.settings.disableArtistAlbumTrackEvents = true
    driver.device.currentValues.putAll([trackData: '{}', currentArtistName: 'Not Available',
        currentTrackNumber: '0', trackPosition: 0L, nextTrackName: 'Old song'])

    when:
    driver.clearDisabledTrackAttributes()
    driver.synchronizeTrackPositionPreference()
    driver.clearDisabledTrackAttributes()

    then:
    driver.device.events*.name == ['nextTrackName']
    driver.device.currentValues.nextTrackName == 'Not Available'
  }

  def "a refused track reset does not abort full startup or prevent later setup"() {
    given:
    driver.device.currentValues.trackData = '{"stale":true}'
    List<String> calls = []
    driver.device.metaClass.sendEvent = { Map event ->
      calls << event.name
      throw new RuntimeException('App 670 generates excessive hub load')
    }
    driver.metaClass.preparePlayerInitialization = { Boolean preserve -> driver.clearDisabledTrackAttributes() }
    driver.metaClass.subscribeToMrRcEvents = { String token, String phase -> calls << 'rc' }
    driver.metaClass.subscribeToMrGrcEvents = { String token, String phase -> }
    driver.metaClass.subscribeToAVTransport = { String token, String phase -> }
    driver.metaClass.hasHTPlaybackCapability = { -> false }
    driver.metaClass.wsConnect = { -> calls << 'socket' }
    driver.metaClass.scheduleWebsocketHealthCheck = { -> }
    driver.metaClass.requestPlayerProfile = { Integer attempt, String token -> calls << 'profile' }
    driver.metaClass.syncDiagnosticState = { -> }

    when:
    driver.startupFullInit('refused')

    then:
    calls == ['trackData', 'rc', 'socket', 'profile']
    driver.startupBusy()

    cleanup:
    driver.device.metaClass = driver.device.class.metaClass
  }

  def "unexpected player setup failures acknowledge degraded once and release startup immediately"() {
    given:
    List<List> acks = []
    driver.metaClass.getParent = { -> new Expando(playerStartupPhaseComplete: { String dni, String phase, String token, Boolean degraded ->
      acks << [phase, token, degraded]
    }) }
    driver.metaClass.preparePlayerInitialization = { Boolean preserve -> throw new IllegalStateException('setup failed') }

    when:
    driver.startupFullInit('failed')
    driver.settleStartupWork('full', 'failed', 'profile', false)
    driver.startupFullInit('failed')

    then:
    !driver.startupBusy()
    acks == [['full', 'failed', true]]
    driver.beginStartupPhase('full', 'next', ['profile'])
  }

  def "a recovery startup on a busy player acknowledges busy and sets nothing up"() {
    given:
    List<List> acks = []
    driver.metaClass.getParent = { -> new Expando(playerStartupPhaseComplete: { String dni, String phase, String token, Boolean degraded ->
      acks << [phase, token, degraded]
    }) }
    Integer prepared = 0
    driver.metaClass.startFullPlayerServices = { String token -> prepared++ }
    driver.runtimeState.pendingAnnouncement = [id: 'a1']

    when:
    driver.startupFullInit('recovery', true)

    then:
    acks == [['busy', 'recovery', false]]
    prepared == 0
    !driver.startupBusy()

    when: 'the announcement finishes and the app asks again'
    driver.runtimeState.remove('pendingAnnouncement')
    driver.startupFullInit('recovery', true)

    then:
    prepared == 1
  }

  def "a normal startup ignores the player's work"() {
    given:
    Integer prepared = 0
    driver.metaClass.startFullPlayerServices = { String token -> prepared++ }
    driver.runtimeState.pendingAnnouncement = [id: 'a1']

    when:
    driver.startupFullInit('boot')

    then:
    prepared == 1
  }

  def "player work is idle only without transport commands, announcement state or volume fades"() {
    expect:
    driver.playerWorkIdle()

    when:
    driver.runtimeState.transportCommandQueue = [[command: 'play']]

    then:
    !driver.playerWorkIdle()

    when:
    driver.runtimeState.remove('transportCommandQueue')
    driver.runtimeState.pendingAnnouncement = [id: 'a1']

    then:
    !driver.playerWorkIdle()

    when:
    driver.runtimeState.remove('pendingAnnouncement')
    driver.volumeFadeState.put(driver.getId(), [target: 20])

    then:
    !driver.playerWorkIdle()

    cleanup:
    driver.volumeFadeState.remove(driver.getId())
  }

  def "full startup phase acknowledges only after every subscription websocket and profile settles"() {
    given:
    List<Map> acknowledgements = []
    int setupCalls = 0
    driver.runtimeState.clear()
    driver.runtimeState[driver.LOCAL_PREP_RUNTIME_KEY] = true
    driver.metaClass.getParent = { -> new Expando(playerStartupPhaseComplete: { String dni, String phase, String token, Boolean degraded ->
      acknowledgements << [dni: dni, phase: phase, token: token, degraded: degraded]
    }) }
    driver.metaClass.subscribeToMrRcEvents = { String token, String phase -> setupCalls++ }
    driver.metaClass.subscribeToMrGrcEvents = { String token, String phase -> setupCalls++ }
    driver.metaClass.subscribeToAVTransport = { String token, String phase -> setupCalls++ }
    driver.metaClass.hasHTPlaybackCapability = { -> false }
    driver.metaClass.wsConnect = { -> setupCalls++ }
    driver.metaClass.scheduleWebsocketHealthCheck = { -> }
    driver.metaClass.requestPlayerProfile = { Integer attempt, String token -> setupCalls++ }
    driver.metaClass.syncDiagnosticState = { -> }

    when:
    driver.startupFullInit('startup-1')
    driver.startupFullInit('startup-1')

    then:
    driver.startupBusy()
    acknowledgements.isEmpty()
    setupCalls == 5

    when:
    ['subscribe:renderingControl', 'subscribe:groupRenderingControl', 'subscribe:avTransport', 'websocket']
        .each { String work -> driver.settleStartupWork('full', 'startup-1', work, work == 'websocket') }

    then:
    driver.startupBusy()
    acknowledgements.isEmpty()

    when:
    driver.settleStartupWork('full', 'startup-1', 'profile', false)
    driver.startupFullInit('startup-1')

    then:
    !driver.startupBusy()
    acknowledgements == [[dni: 'SONOS-TEST-DNI', phase: 'full', token: 'startup-1', degraded: true]]
    setupCalls == 5
  }

  def "full startup counts a websocket that opened before the phase began"() {
    given:
    List<Map> acknowledgements = []
    driver.runtimeState.clear()
    driver.runtimeState[driver.LOCAL_PREP_RUNTIME_KEY] = true
    driver.runtimeState.websocketStatus = 'open'
    driver.metaClass.getParent = { -> new Expando(playerStartupPhaseComplete: { String dni, String phase, String token, Boolean degraded ->
      acknowledgements << [dni: dni, phase: phase, token: token, degraded: degraded]
    }) }
    driver.metaClass.subscribeToMrRcEvents = { String token, String phase -> }
    driver.metaClass.subscribeToMrGrcEvents = { String token, String phase -> }
    driver.metaClass.subscribeToAVTransport = { String token, String phase -> }
    driver.metaClass.hasHTPlaybackCapability = { -> false }
    driver.metaClass.scheduleWebsocketHealthCheck = { -> }
    driver.metaClass.requestPlayerProfile = { Integer attempt, String token -> }
    driver.metaClass.syncDiagnosticState = { -> }

    when:
    driver.startupFullInit('startup-1')

    then:
    websocketConnections.isEmpty()
    driver.startupBusy()
    acknowledgements.isEmpty()

    when:
    ['subscribe:renderingControl', 'subscribe:groupRenderingControl', 'subscribe:avTransport', 'profile']
        .each { String work -> driver.settleStartupWork('full', 'startup-1', work, false) }

    then:
    !driver.startupBusy()
    acknowledgements == [[dni: 'SONOS-TEST-DNI', phase: 'full', token: 'startup-1', degraded: false]]
  }

  def "a completed phase rejects its old token after a later startup token becomes current"() {
    given:
    driver.runtimeState.clear()
    driver.runtimeState[driver.LOCAL_PREP_RUNTIME_KEY] = true
    List<Map> acknowledgements = []
    driver.metaClass.getParent = { -> new Expando(playerStartupPhaseComplete: { String dni, String phase, String token, Boolean degraded ->
      acknowledgements << [phase: phase, token: token]
    }) }
    driver.metaClass.subscribeToZgtEvents = { String token, String phase -> }
    driver.metaClass.subscribeToAlarmClockEvents = { String token, String phase -> }

    when:
    driver.startupSubscribeZgt('startup-old')
    driver.settleStartupWork('zgt', 'startup-old', 'subscribe:zgt', false)
    driver.settleStartupWork('zgt', 'startup-old', 'subscribe:alarmClock', false)
    driver.startupSubscribeZgt('startup-new')
    driver.startupFullInit('startup-old')

    then:
    driver.runtimeState[driver.STARTUP_TOKEN_RUNTIME_KEY] == 'startup-new'
    acknowledgements == [[phase: 'zgt', token: 'startup-old']]
    driver.startupBusy()
  }

  def "ContentDirectory subscription and refresh are restricted to the current owner"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = false
    driver.subscribeToContentDirectory()

    then:
    driver.upnpRequestQueues.isEmpty()

    when:
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true
    driver.subscribeToContentDirectory()

    then:
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.sidKey == 'contentDirectory'

    when: 'ownership is released and then won by the next player'
    driver.releaseZgtOwnership(20L)
    driver.upnpRequestQueues.clear()
    driver.runtimeState[driver.ZGT_ELIGIBLE_RUNTIME_KEY] = true
    driver.zgtElectionResult('proceed', 21L)

    then:
    driver.isCatalogRefreshOwner()
    Map queue = driver.upnpRequestQueues.get('SONOS-TEST-DNI')
    ([queue.active.sidKey] + ((List<Map>)queue.queue).collect { Map request -> request.sidKey }).contains('contentDirectory')
  }

  def "endpoint changes prepare locally and leave network setup to the app sequencer"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    List<String> reconciled = []
    driver.metaClass.reconcileChildDevices = { -> reconciled << 'reconcile' }

    when:
    driver.provisioningDataChanged(false)

    then:
    reconciled == ['reconcile']
    websocketConnections.isEmpty()

    when:
    driver.provisioningDataChanged(true)

    then:
    driver.runtimeState[driver.LOCAL_PREP_RUNTIME_KEY] == true
    websocketConnections.isEmpty()
    rawConnections.isEmpty()
  }

  def "the current-state whitelist covers every attribute the driver declares or emits"() {
    given:
    String source = new File('../Drivers/Component/SonosAdvPlayer.groovy').text
    Set<String> declared = (source =~ /(?m)^\s*attribute '([A-Za-z0-9]+)'/).collect { List match -> match[1].toString() } as Set
    // Attributes that come from the declared capabilities (AudioVolume, MusicPlayer, SwitchLevel, MediaTransport).
    declared.addAll(['volume', 'mute', 'level', 'status', 'trackData', 'trackDescription', 'transportStatus'])
    Set<String> emitted = (source =~ /sendEvent\(name: '([A-Za-z0-9]+)'/).collect { List match -> match[1].toString() } as Set

    expect: 'nothing the driver publishes is pruned as an orphan'
    ((declared + emitted) - driver.ACTIVE_PLAYER_CURRENT_STATE_ATTRIBUTES).isEmpty()
  }

  def "a deliberate websocket close is not reported as a failure and arms no retry"() {
    given:
    driver.runtimeState.websocketStatus = 'open'

    when:
    driver.wsClose()
    driver.webSocketStatus('status: closing')
    driver.webSocketStatus('failure: Connection reset')

    then:
    !driver.scheduled.any { List job -> job[1] == 'retryWebSocketConnection' }
    !driver.logs.any { String line -> line.contains('WebSocket connection failed') }
    driver.runtimeState.wsRetryCount == null

    when: 'a later close that this driver did not ask for is a real failure'
    driver.runtimeState.remove('websocketExpectedCloseUntil')
    driver.webSocketStatus('status: closing')

    then:
    driver.scheduled.any { List job -> job[1] == 'retryWebSocketConnection' }
    driver.logs.any { String line -> line.contains('WebSocket connection failed') }
  }

  def "starting a new connection ends the deliberate-close window"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.runtimeState.websocketStatus = 'closed'
    driver.runtimeState.websocketExpectedCloseUntil = driver.now() + 60000L

    when:
    driver.wsConnect()

    then:
    !driver.runtimeState.containsKey('websocketExpectedCloseUntil')
  }

  def "the player reads its capabilities and household itself after initialization"() {
    given:
    List<String> htSubscribes = []
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.metaClass.subscribeToHtControlEvents = { -> htSubscribes << 'subscribe' }

    when:
    driver.requestPlayerProfile(1)
    Map call = driver.asyncCalls.find { Map candidate -> candidate.cb == 'playerProfileCallback' }
    driver.playerProfileCallback(new AsyncResponse(status: 200, data: JsonOutput.toJson([
      householdId: 'Sonos_HOUSE', playerId: 'RINCON_X',
      device: [name: 'Arc', modelDisplayName: 'Arc', capabilities: ['PLAYBACK', 'HT_PLAYBACK', 'AUDIO_CLIP']]])), call.data as Map)

    then:
    call.params.uri == 'https://192.168.1.50:1443/api/v1/players/local/info'
    driver.device.dataValues.capabilities == '[PLAYBACK, HT_PLAYBACK, AUDIO_CLIP]'
    driver.device.dataValues.householdId == 'Sonos_HOUSE'
    driver.device.dataValues.modelDisplayName == 'Arc'
    driver.hasHTPlaybackCapability()
    htSubscribes == ['subscribe']
  }

  def "a profile response or retry from before reinitialization changes nothing"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.requestPlayerProfile(1)
    Map stale = driver.asyncCalls.find { Map candidate -> candidate.cb == 'playerProfileCallback' }.data as Map
    driver.asyncCalls.clear()
    driver.scheduled.clear()

    when: 'the player is initialized again and its first request goes out'
    driver.requestPlayerProfile(1)

    and: 'the earlier request answers, then fails'
    driver.playerProfileCallback(new AsyncResponse(status: 200, data: JsonOutput.toJson([
      householdId: 'Sonos_OLD', device: [name: 'Arc', capabilities: ['PLAYBACK']]])), stale)
    driver.playerProfileCallback(new AsyncResponse(status: 500, errorMessage: 'timeout'), stale)
    driver.retryPlayerProfile([attempt: 2, initToken: stale.initToken])

    then:
    !driver.device.dataValues.containsKey('householdId')
    !driver.scheduled.any { List job -> job[1] == 'retryPlayerProfile' }
    driver.asyncCalls.size() == 1
  }

  def "initialization asks the player for its profile without waiting on it"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    driver.initialize()

    then:
    driver.asyncCalls.any { Map call -> call.cb == 'playerProfileCallback' }
  }

  def "a failed profile read retries and gives up with one warning"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    driver.runtimeState.profileInitToken = 'init-1'
    driver.playerProfileCallback(new AsyncResponse(status: 500, errorMessage: 'timeout'), [attempt: 1, initToken: 'init-1'])

    then:
    driver.scheduled.any { List job -> job[1] == 'retryPlayerProfile' && (job[2].data.attempt == 2) && job[2].data.initToken == 'init-1' }
    driver.logs.every { String line -> !line.startsWith('WARN') }

    when:
    driver.playerProfileCallback(new AsyncResponse(status: 500, errorMessage: 'timeout'), [attempt: 2, initToken: 'init-1'])
    driver.playerProfileCallback(new AsyncResponse(status: 500, errorMessage: 'timeout'), [attempt: 3, initToken: 'init-1'])

    then:
    // The harness mirrors every driver log to its app logger, so compare the distinct messages.
    driver.logs.findAll { String line -> line.startsWith('WARN') && line.contains('Could not read the player profile after 3 attempts') }
      .collect { String line -> line.replaceFirst(/^WARN Test (Device|App): /, '') }.unique().size() == 1
  }

  def "a profile response without a household or capabilities is treated as a failure"() {
    when:
    driver.runtimeState.profileInitToken = 'init-1'
    driver.playerProfileCallback(new AsyncResponse(status: 200, data: '{"device":{"name":"Arc"}}'), [attempt: 1, initToken: 'init-1'])

    then:
    driver.scheduled.any { List job -> job[1] == 'retryPlayerProfile' }
    !driver.device.dataValues.containsKey('householdId')
  }

  def "duplicate open callback does not replay subscription setup"() {
    given:
    driver.runtimeState.websocketStatus = 'open'
    driver.runtimeState.websocketConnectionGeneration = 4L

    when:
    driver.webSocketStatus('status: open')

    then:
    driver.runtimeState.websocketConnectionGeneration == 4L
    driver.runtimeState.websocketConnectPending == null
    driver.logs.any { it.toString().contains('Ignoring duplicate primary WebSocket open callback') }
  }

  def "closing callback from replaced socket does not cancel pending connect"() {
    given:
    driver.runtimeState.websocketStatus = 'connecting'
    driver.runtimeState.websocketConnectPending = true

    when:
    driver.webSocketStatus('status: closing')

    then:
    driver.getWebSocketStatus() == 'connecting'
    driver.runtimeState.websocketConnectPending == true
    !driver.scheduled.any { List job -> job[1] == 'retryWebSocketConnection' }
  }

  def "closing callback schedules a reconnect once"() {
    given:
    driver.runtimeState.websocketStatus = 'open'

    when:
    driver.webSocketStatus('status: closing')
    driver.webSocketStatus('status: closing')

    then:
    driver.getWebSocketStatus() == 'closing'
    !driver.device.dataValues.containsKey('websocketStatus')
    driver.scheduled.count { List job -> job[1] == 'retryWebSocketConnection' } == 1
    driver.runtimeState.wsRetryCount == 1
  }

  def "failure callback while a connect is pending is ignored for the watchdog to settle"() {
    given:
    driver.runtimeState.websocketStatus = 'connecting'
    driver.runtimeState.websocketConnectPending = true

    when:
    driver.webSocketStatus('failure: null')

    then:
    driver.runtimeState.websocketConnectPending == true
    !driver.scheduled.any { List job -> job[1] == 'retryWebSocketConnection' }
  }

  def "any failure callback without a pending connect reconnects"() {
    given:
    driver.runtimeState.websocketStatus = 'open'

    when:
    driver.webSocketStatus('failure: Connection refused')

    then:
    driver.getWebSocketStatus() == 'closed'
    driver.scheduled.any { List job -> job[1] == 'retryWebSocketConnection' }
  }

  def "wsConnect claims the connection once and reports connecting"() {
    given:
    driver.runtimeState.websocketStatus = 'closed'

    when:
    driver.wsConnect()
    driver.wsConnect()

    then:
    websocketConnections.size() == 1
    driver.getWebSocketStatus() == 'connecting'
    !driver.device.dataValues.containsKey('websocketStatus')
    driver.scheduled.any { List job -> job[1] == 'websocketConnectWatchdog' }
  }

  def "a status persisted as open before a restart does not look connected"() {
    given:
    driver.device.dataValues.websocketStatus = 'open'
    driver.runtimeState.remove('websocketStatus')

    expect:
    !driver.isWebsocketConnected()
  }

  def "health check subscribes again when open without an audioClip subscription"() {
    given:
    driver.runtimeState.websocketStatus = 'open'
    driver.clearWsSubscriptionStatus()

    when:
    driver.websocketHealthCheck()

    then:
    driver.logs.any { it.toString().contains('audioClip subscription is not confirmed') }
    websocketMessages.any { String message ->
      List parsed = (List)new JsonSlurper().parseText(message)
      ((Map)parsed[0]).namespace == 'audioClip' && ((Map)parsed[0]).command == 'subscribe'
    }
    driver.scheduled.any { List job -> job[1] == 'websocketHealthCheck' }
  }

  def "connect watchdog and health check do not overwrite a socket that already opened"() {
    given:
    driver.runtimeState.websocketStatus = 'open'
    driver.runtimeState.websocketConnectPending = true

    when:
    driver.websocketConnectWatchdog()
    driver.websocketHealthCheck()

    then:
    driver.getWebSocketStatus() == 'open'
    !driver.scheduled.any { List job -> job[1] == 'retryWebSocketConnection' }
  }

  def "watchdog closes a connect that is still pending"() {
    given:
    driver.runtimeState.websocketStatus = 'connecting'
    driver.runtimeState.websocketConnectPending = true

    when:
    driver.websocketConnectWatchdog()

    then:
    driver.getWebSocketStatus() == 'closed'
    driver.scheduled.any { List job -> job[1] == 'retryWebSocketConnection' }
  }

  def "health check on a set-up player with a closed socket reports offline and schedules a reconnect"() {
    given:
    driver.runtimeState.websocketStatus = 'closed'
    driver.metaClass.syncDiagnosticState = { -> }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload ->
      parentPlayerRequests << new LinkedHashMap(payload)
      true
    }) }

    when:
    driver.websocketHealthCheck()

    then:
    parentPlayerRequests*.action == ['reportPlayerOffline']
    driver.scheduled.any { List job -> job[1] == 'retryWebSocketConnection' }
    driver.scheduled.any { List job -> job[1] == 'websocketHealthCheck' }
  }

  def "health check before this load's setup neither reconnects nor reports the player offline"() {
    given:
    driver.runtimeState.remove(driver.INITIALIZED_RUNTIME_KEY)
    driver.runtimeState.websocketStatus = 'closed'
    driver.runtimeState["${driver.INIT_SEEN_RUNTIME_PREFIX}SONOS-TEST-DNI".toString()] = true
    driver.metaClass.syncDiagnosticState = { -> }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload ->
      parentPlayerRequests << new LinkedHashMap(payload)
      true
    }) }

    when:
    driver.websocketHealthCheck()

    then:
    parentPlayerRequests.isEmpty()
    websocketConnections.isEmpty()
    driver.runtimeState[driver.ZGT_OFFLINE_REPORTED_RUNTIME_KEY] == null
    !driver.scheduled.any { List job -> job[1] in ['retryWebSocketConnection', 'initializeAfterReload'] }
    driver.scheduled.any { List job -> job[1] == 'websocketHealthCheck' }
  }

  def "health check after a code-save reload routes setup through the app instead of reconnecting"() {
    given:
    driver.runtimeState.remove(driver.INITIALIZED_RUNTIME_KEY)
    driver.runtimeState.websocketStatus = 'closed'
    driver.metaClass.syncDiagnosticState = { -> }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload ->
      parentPlayerRequests << new LinkedHashMap(payload)
      true
    }) }

    when:
    driver.websocketHealthCheck()

    then:
    parentPlayerRequests.isEmpty()
    websocketConnections.isEmpty()
    !driver.scheduled.any { List job -> job[1] == 'retryWebSocketConnection' }
    driver.scheduled.any { List job -> job[1] == 'initializeAfterReload' }
  }

  def "a reconnect retry before this load's setup does not open the socket"() {
    given:
    driver.runtimeState.remove(driver.INITIALIZED_RUNTIME_KEY)
    driver.runtimeState.websocketStatus = 'closed'
    driver.runtimeState[driver.WS_RETRY_SCHEDULED_KEY] = true

    when:
    driver.retryWebSocketConnection()

    then:
    websocketConnections.isEmpty()
    driver.getWebSocketStatus() == 'closed'
    driver.runtimeState[driver.WS_RETRY_SCHEDULED_KEY] == null
  }


  def "a retry that races uninstall cannot reopen the socket"() {
    given:
    driver.runtimeState.websocketStatus = 'open'

    when:
    driver.uninstalled()
    websocketConnections.clear()
    driver.retryWebSocketConnection()
    driver.wsConnect()

    then:
    websocketConnections.isEmpty()
    driver.runtimeState.websocketShutdown == true
  }

  def "uninstalled closes the socket and stops reconnecting"() {
    given:
    driver.runtimeState.websocketStatus = 'open'

    when:
    driver.uninstalled()
    driver.webSocketStatus('status: closing')
    driver.websocketHealthCheck()

    then:
    driver.runtimeState.websocketShutdown == true
    !driver.scheduled.any { List job -> job[1] in ['retryWebSocketConnection', 'websocketHealthCheck'] }
  }

  def "websocket playback status remains private without publishing lastUpdated"() {
    when:
    driver.processWebsocketMessage(JsonOutput.toJson([
      [namespace: 'playback', type: 'playbackStatus'],
      [playbackState: 'PLAYBACK_STATE_PLAYING', itemId: 'track-1']
    ]))

    then:
    parentPlayerUpdates.empty
    !driver.device.events.any { Map event -> event.name == 'lastUpdated' }

    when:

    then:
    parentPlayerUpdates.isEmpty()
    !driver.device.events.any { Map event -> event.name == 'lastUpdated' }
  }





  def "retargeting a fade to the reported volume cancels queued steps"() {
    given:
    driver.volumeFadeState.clear()
    driver.groupVolumeFadeState.clear()
    driver.lastGroupVolumeFadeCallTime.clear()
    driver.device.currentValues.volume = 5
    driver.metaClass.now = { -> 10000L }
    driver."${command}"(15G, 20G)
    driver."${step}"(driver.scheduled.findAll { List call -> call[1] == step }.last()[2].data)
    Map staleData = driver.scheduled.findAll { List call -> call[1] == step }.last()[2].data
    driver.device.currentValues.volume = 6
    driver.metaClass.now = { -> 14000L }
    driver.unschedules.clear()
    websocketMessages.clear()
    driver.scheduled.clear()

    when:
    driver."${command}"(6G, 10G)
    driver."${step}"(staleData)

    then:
    driver."${fadeMap}".isEmpty()
    driver.unschedules.contains(step)
    websocketMessages.isEmpty()
    driver.scheduled.isEmpty()

    where:
    command          | step                  | fadeMap
    'setLevel'       | 'volumeFadeStep'      | 'volumeFadeState'
    'setGroupVolume' | 'groupVolumeFadeStep' | 'groupVolumeFadeState'
  }

  def "back-to-back fades each replace the running fade and ramp from its last sent step"() {
    given:
    driver.volumeFadeState.clear()
    driver.pendingGroupedPlayerVolumes.clear()
    driver.device.currentValues.volume = 10
    driver.setLevel(50G, 10G)
    Map firstData = driver.scheduled.findAll { List call -> call[1] == 'volumeFadeStep' }.last()[2].data
    driver.volumeFadeStep(firstData)
    driver.volumeFadeStep(firstData)
    Integer lastSent = driver.volumeFadeState.get(driver.getId()).lastSentVolume as Integer
    driver.scheduled.clear()

    when: 'a second fade starts right away while the cached volume attribute still lags'
    driver.setLevel(20G, 10G)

    then: 'it is a real fade that starts from the last sent step, not an immediate jump'
    lastSent > 10
    Map fade = driver.volumeFadeState.get(driver.getId())
    fade.startVolume == lastSent
    fade.targetVolume == 20
    driver.scheduled.any { List call -> call[1] == 'volumeFadeStep' }
  }

  def "an immediate setLevel after a fade cancels it and leaves no fade state"() {
    given:
    driver.volumeFadeState.clear()
    driver.pendingGroupedPlayerVolumes.clear()
    driver.device.currentValues.volume = 10
    driver.setLevel(50G, 10G)
    driver.unschedules.clear()

    when:
    driver.setLevel(30G)

    then:
    driver.volumeFadeState.isEmpty()
    driver.unschedules.contains('volumeFadeStep')
  }

  def "a fade step from a cancelled or replaced fade cannot send a volume or reschedule"() {
    given:
    driver.volumeFadeState.clear()
    driver.groupVolumeFadeState.clear()
    driver.lastGroupVolumeFadeCallTime.clear()
    driver.pendingGroupedPlayerVolumes.clear()
    driver.device.currentValues.volume = 5
    driver.metaClass.now = { -> 10000L }
    driver."${command}"(30G, 20G)
    Map oldData = driver.scheduled.findAll { List call -> call[1] == step }.last()[2].data

    when: 'a step with the live generation runs'
    driver.asyncCalls.clear()
    driver.scheduled.clear()
    driver."${step}"(oldData)

    then: 'it sends one SOAP volume and schedules the next step with the same generation'
    driver.asyncCalls.size() == 1
    driver.asyncCalls[0].params.body.contains('<DesiredVolume>')
    driver.scheduled.findAll { List call -> call[1] == step }*.get(2)*.data*.generation == [oldData.generation]

    when: 'the fade is cancelled and a stale step then runs'
    driver."${cancel}"()
    driver.asyncCalls.clear()
    driver.scheduled.clear()
    driver."${step}"(oldData)

    then:
    driver."${fadeMap}".isEmpty()
    driver.asyncCalls.isEmpty()
    driver.scheduled.isEmpty()

    when: 'a new fade replaces a running one and the old step runs'
    driver.metaClass.now = { -> 20000L }
    driver."${command}"(30G, 20G)
    Map firstData = driver.scheduled.findAll { List call -> call[1] == step }.last()[2].data
    driver.metaClass.now = { -> 30000L }
    driver."${command}"(40G, 20G)
    Map secondData = driver.scheduled.findAll { List call -> call[1] == step }.last()[2].data
    Integer stepBefore = driver."${fadeMap}".values().first().currentStep
    driver.asyncCalls.clear()
    driver.scheduled.clear()
    driver."${step}"(firstData)

    then:
    firstData.generation != secondData.generation
    driver."${fadeMap}".values().first().generation == secondData.generation
    driver."${fadeMap}".values().first().currentStep == stepBefore
    driver.asyncCalls.isEmpty()
    driver.scheduled.isEmpty()

    where:
    command          | step                  | fadeMap                | cancel
    'setLevel'       | 'volumeFadeStep'      | 'volumeFadeState'      | 'cancelVolumeFade'
    'setGroupVolume' | 'groupVolumeFadeStep' | 'groupVolumeFadeState' | 'cancelGroupVolumeFade'
  }

  def "volume locks are per player and the grouped flush sends nothing after a cancel"() {
    expect:
    driver.volumeLock('a').is(driver.volumeLock('a'))
    !driver.volumeLock('a').is(driver.volumeLock('b'))

    when:
    driver.pendingGroupedPlayerVolumes.put(driver.getId(), 40)
    driver.cancelVolumeFade()
    driver.asyncCalls.clear()
    driver.flushPendingGroupedPlayerVolume()

    then:
    driver.asyncCalls.isEmpty()
  }

  def "raw UPnP subscribe formats request and records SID expiry and renewal"() {
    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')

    then:
    rawConnections.size() == 1
    rawConnections[0].host == '192.168.1.50'
    rawRequests[0].contains('HOST: 192.168.1.50:1400')
    rawConnections[0].port == 1400
    rawRequests[0].startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1\r\n')
    rawRequests[0].contains("CALLBACK: <http://192.168.1.4:39501/avt/${driver.getPendingSubscribeTokens().get('avTransport')}>")
    rawRequests[0].contains('NT: upnp:event')
    rawRequests[0].contains('TIMEOUT: Second-3600')
    rawRequests[0].contains('Connection: close')
    rawConnections[0].options.timeout == 60000
    driver.UPNP_REQUEST_TIMEOUT_SECONDS == 60

    when:
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:test-subscription\r\nTIMEOUT: Second-1800\r\n\r\n')

    then:
    driver.getSid('avTransport') == 'uuid:test-subscription'
    driver.getSubscriptionExpiry('avTransport') != null
    driver.device.dataValues.avTransport == 'uuid:test-subscription'
    driver.device.dataValues['avTransport-expires'] != null
    driver.scheduled.any { List row -> row[1] == 'resubscribeToAVTransport' }
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active == null
  }

  def "UPnP subscribe waits quietly for deviceIp instead of dialing an empty host"() {
    given:
    String savedIp = driver.device.dataValues.remove('deviceIp')
    Integer connectionsBefore = rawConnections.size()
    Integer logsBefore = driver.logs.size()

    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')

    then: 'no socket was opened and nothing was logged above debug'
    rawConnections.size() == connectionsBefore
    driver.logs.drop(logsBefore).every { String line -> !line.startsWith('WARN') && !line.startsWith('ERROR') }
    driver.logs.drop(logsBefore).any { String line -> line.contains('skipped; deviceIp is not set yet') }

    and: 'the request is retried later like any other failed attempt'
    driver.scheduled.any { List row -> row[1] == 'retryUpnpAvTransport' }

    cleanup:
    driver.upnpRequestQueues.clear()
    driver.device.dataValues.deviceIp = savedIp ?: '192.168.1.50'
  }

  def "every fresh SUBSCRIBE carries its own token in its callback path"() {
    when:
    driver.getPendingSubscribeTokens().clear()
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    String avtToken = driver.getPendingSubscribeTokens().get('avTransport')

    then: 'a token was issued for the pending SUBSCRIBE and the callback path includes it'
    avtToken ==~ /[0-9a-f]{12}/
    rawRequests[0].contains("CALLBACK: <http://192.168.1.4:39501/avt/${avtToken}>")

    when: 'another service subscribes in the same initialization'
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:avt\r\nTIMEOUT: Second-3600\r\n\r\n')
    driver.upnpSubscribeGeneric('subscribeToMrRcEvents', 'renderingControl', '/mrc', 'callback', '/MediaRenderer/RenderingControl/Event')
    String rcToken = driver.getPendingSubscribeTokens().get('renderingControl')

    then:
    rcToken != avtToken
    rawRequests[1].contains("CALLBACK: <http://192.168.1.4:39501/mrc/${rcToken}>")

    and: 'an accepted SUBSCRIBE stops its token from counting'
    driver.getPendingSubscribeTokens().get('avTransport') == null
  }

  def "a replaced lease is told from its replacement even though the token was reused by a retry"() {
    given:
    driver.getPendingSubscribeTokens().clear()
    String firstToken = driver.issueSubscribeToken('avTransport')
    Map firstNotify = [:]
    firstNotify.put("NOTIFY /avt/${firstToken} HTTP/1.1".toString(), '')
    firstNotify.put('SID', 'uuid:avt-first')

    when: 'the response was lost and the retry issues a new token for its own lease'
    String retryToken = driver.issueSubscribeToken('avTransport')
    driver.setSid('avTransport', 'uuid:avt-second')
    Map secondNotify = [:]
    secondNotify.put("NOTIFY /avt/${retryToken} HTTP/1.1".toString(), '')
    secondNotify.put('SID', 'uuid:avt-second')

    then: 'NOTIFYs from the first lease no longer pass, and the replacement does by SID'
    firstToken != retryToken
    !driver.acceptNotifySubscription('AVTransport', firstNotify)
    driver.acceptNotifySubscription('AVTransport', secondNotify)
  }

  def "a NOTIFY is live when its SID is the stored one or its path carries the pending SUBSCRIBE's token"() {
    given:
    driver.getPendingSubscribeTokens().clear()
    driver.getPendingSubscribeTokens().put('renderingControl', 'cur-token')
    driver.setSid('avTransport', 'uuid:avt-live')

    expect: 'the stored SID is enough, even on a legacy path with no token'
    driver.acceptNotifySubscription('AVTransport', ['NOTIFY /avt HTTP/1.1': '', 'SID': 'uuid:avt-live'])

    and: 'the pending token is enough before the SUBSCRIBE response has stored the SID'
    driver.acceptNotifySubscription('RenderingControl', ['NOTIFY /mrc/cur-token HTTP/1.1': '', 'SID': 'uuid:not-stored-yet'])

    and: 'a token pending for another service does not count'
    !driver.acceptNotifySubscription('GroupRenderingControl', ['NOTIFY /mgrc/cur-token HTTP/1.1': '', 'SID': 'uuid:other'])

    and: 'a service this player does not track is not filtered'
    driver.acceptNotifySubscription('SomethingElse', ['NOTIFY /x HTTP/1.1': ''])
  }

  def "a NOTIFY from an orphaned subscription is dropped and released with an UNSUBSCRIBE for its SID"() {
    given:
    driver.getPendingSubscribeTokens().clear()
    driver.getPendingSubscribeTokens().put('avTransport', 'cur-token')
    driver.setSid('avTransport', 'uuid:avt-live')

    when: 'a subscription from an earlier player instance keeps sending'
    Boolean accepted = driver.acceptNotifySubscription('AVTransport', ['NOTIFY /avt/old-token HTTP/1.1': '', 'SID': 'uuid:avt-orphan'])

    then:
    !accepted
    rawRequests.size() == 1
    rawRequests[0].startsWith('UNSUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1')
    rawRequests[0].contains('SID: uuid:avt-orphan')
    !rawRequests[0].contains('uuid:avt-live')

    when: 'it keeps sending'
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\n\r\n')
    driver.acceptNotifySubscription('AVTransport', ['NOTIFY /avt/old-token HTTP/1.1': '', 'SID': 'uuid:avt-orphan'])

    then: 'it is released only once, and the live subscription is untouched'
    rawRequests.size() == 1
    driver.getSid('avTransport') == 'uuid:avt-live'
  }

  def "a legacy-path NOTIFY with an unknown SID is an orphan and one with no SID is simply dropped"() {
    given:
    driver.getPendingSubscribeTokens().clear()
    driver.getPendingSubscribeTokens().put('avTransport', 'cur-token')

    expect:
    !driver.acceptNotifySubscription('GroupRenderingControl', ['NOTIFY /mgrc HTTP/1.1': '', 'SID': 'uuid:grc-orphan'])
    rawRequests.size() == 1
    rawRequests[0].contains('UNSUBSCRIBE /MediaRenderer/GroupRenderingControl/Event')

    and:
    !driver.acceptNotifySubscription('AlarmClock', ['NOTIFY /alarmclock HTTP/1.1': ''])
    rawRequests.size() == 1
  }

  def "an orphaned NOTIFY never reaches the service handlers"() {
    given:
    driver.getPendingSubscribeTokens().clear()
    driver.getPendingSubscribeTokens().put('avTransport', 'cur-token')
    String body = avtBody('<TransportState val="PLAYING"/>')
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /avt/old-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'AVTransport', 'SID': 'uuid:avt-orphan', 'SEQ': '4'], body: body]
    }
    List<Map> received = []
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence ->
      received << events }) }

    when:
    driver.parse('mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /avt/old-token HTTP/1.1\r\nX-SONOS-SERVICETYPE: AVTransport\r\n\r\n' + body)

    then:
    received.isEmpty()
    rawRequests.any { String request -> request.contains('UNSUBSCRIBE') && request.contains('uuid:avt-orphan') }
  }

  def "re-initializing releases every held subscription with the SID it held, then subscribes under a new token"() {
    given:
    Map<String, String> held = [avTransport: 'uuid:avt', renderingControl: 'uuid:rc', groupRenderingControl: 'uuid:grc', htControl: 'uuid:ht', zgt: 'uuid:zgt',
      contentDirectory: 'uuid:cd', alarmClock: 'uuid:alarm']
    held.each { String key, String sid -> driver.setSid(key, sid) }
    driver.getPendingSubscribeTokens().put('avTransport', 'old-token')

    when:
    driver.clearPlayerSubscriptionsForInitialization()
    for(Integer i = 0; i < held.size(); i++) {
      rawConnections[i].options.inputReader.call('HTTP/1.1 200 OK\r\n\r\n')
    }

    then: 'each SID was released even though the stored SIDs were deleted before any request ran'
    rawRequests.size() == 7
    rawRequests.every { String request -> request.startsWith('UNSUBSCRIBE ') }
    held.values().every { String sid -> rawRequests.any { String request -> request.contains("SID: ${sid}") } }
    held.keySet().every { String key -> driver.getSid(key) == null }

    and: 'later subscriptions are recognizable from the old ones'
    driver.getPendingSubscribeTokens().isEmpty()
    !driver.acceptNotifySubscription('AVTransport', ['NOTIFY /avt/old-token HTTP/1.1': '', 'SID': 'uuid:avt'])
  }

  def "removing a SID logs once, and only when there was one"() {
    given:
    driver.setSid('contentDirectory', 'uuid:cd')

    when:
    driver.clearPlayerSubscriptionsForInitialization()
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\n\r\n')
    driver.deleteSid('contentDirectory')

    then: 'the harness mirrors each driver log to its app logger, so compare distinct messages'
    driver.logs.findAll { String line -> line.contains('Removing SID for contentDirectory') }
      .collect { String line -> line.replaceFirst(/^DEBUG Test (Device|App): /, '') }.unique().size() == 1
    !driver.logs.any { String line -> line.contains('Removing SID for zgt') }
  }

  def "an UNSUBSCRIBE that finds the SID already replaced leaves the replacement alone"() {
    given:
    driver.setSid('avTransport', 'uuid:old')

    when:
    driver.unsubscribeFromAVTransport()
    driver.setSid('avTransport', 'uuid:replacement')
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\n\r\n')

    then:
    driver.getSid('avTransport') == 'uuid:replacement'
  }

  def "removing a player releases its subscriptions before it goes away"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.setSid('avTransport', 'uuid:avt')
    driver.setSid('contentDirectory', 'uuid:cd')

    when:
    driver.uninstalled()

    then:
    rawRequests.size() == 2
    rawRequests.any { String request -> request.startsWith('UNSUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1') && request.contains('SID: uuid:avt') && request.contains('HOST: 192.168.1.50:1400') }
    rawRequests.any { String request -> request.startsWith('UNSUBSCRIBE /MediaServer/ContentDirectory/Event HTTP/1.1') && request.contains('SID: uuid:cd') }
    rawConnections.every { Map connection -> connection.host == '192.168.1.50' && connection.port == 1400 }

    cleanup:
    driver.upnpRequestQueues.clear()
  }

  def "a player that does not own the ZGT election releases the ZGT and AlarmClock subscriptions it holds"() {
    given:
    List<String> released = []
    driver.metaClass.unsubscribeFromZgtEvents = { -> released << 'zgt' }
    driver.metaClass.unsubscribeFromAlarmClockEvents = { -> released << 'alarmClock' }
    driver.setSid('zgt', 'uuid:zgt')
    driver.setSid('alarmClock', 'uuid:alarm')

    when:
    driver.zgtElectionResult('wait', 1L)

    then:
    released == ['zgt', 'alarmClock']
  }

  def "a delayed election answer or release from an older revision cannot undo a later election"() {
    given:
    List<String> released = []
    List<String> subscribed = []
    driver.device.dataValues.hasBattery = 'false'
    driver.metaClass.unsubscribeFromZgtEvents = { -> released << 'zgt' }
    driver.metaClass.subscribeToZgtEvents = { -> subscribed << 'zgt' }
    driver.metaClass.subscribeToAlarmClockEvents = { -> }
    driver.metaClass.subscribeToMrGrcEvents = { -> }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload -> true }) }
    driver.initialize()
    driver.runtimeState[driver.ZGT_ELIGIBLE_RUNTIME_KEY] = true

    when: 'the player wins revision 20 and then a release and a wait from revision 10 arrive late'
    driver.zgtElectionResult('proceed', 20L)
    driver.setSid('zgt', 'uuid:zgt')
    driver.releaseZgtOwnership(10L)
    driver.zgtElectionResult('wait', 10L)

    then: 'it still owns the subscription and nothing was released'
    driver.isCatalogRefreshOwner()
    released.isEmpty()
    subscribed == ['zgt']

    when: 'a release from a newer election does apply'
    driver.releaseZgtOwnership(30L)

    then:
    !driver.isCatalogRefreshOwner()
    released == ['zgt']
  }

  def "a repeated proceed does not browse the catalogs again for the player that already owns them"() {
    given:
    List<String> refreshes = []
    driver.device.dataValues.hasBattery = 'false'
    driver.metaClass.subscribeToZgtEvents = { -> }
    driver.metaClass.subscribeToAlarmClockEvents = { -> }
    driver.metaClass.subscribeToMrGrcEvents = { -> }
    driver.metaClass.refreshUpnpMediaCatalogs = { -> refreshes << 'browse' }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload -> true }) }
    driver.initialize()
    driver.runtimeState[driver.ZGT_ELIGIBLE_RUNTIME_KEY] = true
    refreshes.clear()

    when: 'the first proceed makes it the owner and browses'
    driver.zgtElectionResult('proceed', 5L)

    then:
    refreshes == ['browse']

    when: 'a later proceed arrives while it owns the catalog with a live ZGT subscription'
    driver.metaClass.subValid = { String sid -> sid == 'zgt' }
    driver.zgtElectionResult('proceed', 6L)

    then:
    refreshes == ['browse']
    driver.isCatalogRefreshOwner()
  }

  def "an owner whose ZGT subscription is not live browses again on proceed"() {
    given:
    List<String> refreshes = []
    driver.device.dataValues.hasBattery = 'false'
    driver.metaClass.subscribeToZgtEvents = { -> }
    driver.metaClass.subscribeToAlarmClockEvents = { -> }
    driver.metaClass.subscribeToMrGrcEvents = { -> }
    driver.metaClass.refreshUpnpMediaCatalogs = { -> refreshes << 'browse' }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload -> true }) }
    driver.initialize()
    driver.runtimeState[driver.ZGT_ELIGIBLE_RUNTIME_KEY] = true
    refreshes.clear()

    when:
    driver.zgtElectionResult('proceed', 5L)
    driver.zgtElectionResult('proceed', 6L)

    then:
    refreshes == ['browse', 'browse']
  }

  def "driver slow-execution helper reports only executions over the threshold"() {
    given:
    List<String> warnings = []
    driver.metaClass.logWarn = { String message -> warnings << message }
    driver.metaClass.executionTimersEnabled = { -> true }

    expect:
    !driver.isSlowExecution(1000L)
    driver.isSlowExecution(1001L)

    when:
    Boolean fast = driver.reportSlowExecution('fastCall', driver.now())
    Boolean slow = driver.reportSlowExecution('parent.setZgtPayload', driver.now() - 2500L)

    then:
    !fast
    slow
    warnings.size() == 1
    warnings[0].contains('parent.setZgtPayload')

    when:
    warnings.clear()
    Object result = driver.timedParentCall('putAvtEvents') { 'ok' }

    then:
    result == 'ok'
    warnings.isEmpty()

    when:
    driver.metaClass.executionTimersEnabled = { -> false }
    driver.reportSlowExecution('parent.setZgtPayload', driver.now() - 2500L)

    then:
    warnings.isEmpty()
  }

  def "driver counters log once a minute at debug"() {
    given:
    List<String> debug = []
    driver.metaClass.logDebug = { String message -> debug << message }
    driver.resetDiagnosticCounters()
    Long t0 = 7000000000000L + driver.now()

    when:
    driver.countDiagnostic('zgtSubscribe', t0)
    driver.countDiagnostic('zgtSubscribe', t0 + 1000L)
    driver.countDiagnostic('zgtElectionResult:proceed', t0 + 2000L)

    then:
    !debug.any { String line -> line.contains('Counts for the last minute') }

    when:
    driver.countDiagnostic('zgtSubscribe', t0 + 61000L)

    then:
    debug.any { String line -> line.contains('zgtSubscribe=2') && line.contains('zgtElectionResult:proceed=1') }
  }

  private List<Map> stubAvtParent() {
    List<Map> sent = []
    driver.metaClass.getParent = { -> new Expando(
      getCurrentVersion: { -> driver.SAC_RELEASE },
      putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence ->
        sent << [events: new ArrayList(events), epoch: epoch, sequence: sequence] }) }
    return sent
  }

  def "the first AVT snapshot sends the full set and an unchanged repeat sends nothing"() {
    given:
    List<Map> sent = stubAvtParent()
    List<Map> full = [[name: 'status', value: 'playing'], [name: 'currentTrackName', value: 'Song'],
      [name: 'currentArtistName', value: 'Artist']]

    when:
    driver.sendAvtToParent(full.collect { new LinkedHashMap(it) }, [:], false)

    then:
    sent.size() == 1
    sent[0].events*.name == ['status', 'currentTrackName', 'currentArtistName']

    when: 'the next NOTIFY repeats every value'
    driver.sendAvtToParent(full.collect { new LinkedHashMap(it) }, [:], false)

    then: 'the parent is not called'
    sent.size() == 1
  }

  def "newer unchanged AVT observations suppress an older delayed state"() {
    given:
    List<Map> sent = stubAvtParent()

    when:
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false, [epoch: 1L, sequence: 100L])
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false, [epoch: 1L, sequence: 102L])
    driver.sendAvtToParent([[name: 'status', value: 'paused']], [:], false, [epoch: 1L, sequence: 101L])

    then:
    sent.size() == 1
    driver.runtimeState[driver.AVT_SENT_RUNTIME_KEY].status == [value: 'playing', sequence: 102L]

    when: "a subsequent current observation changes the state"
    driver.sendAvtToParent([[name: 'status', value: 'paused']], [:], false, [epoch: 1L, sequence: 103L])

    then:
    sent.size() == 2
    sent[1].events == [[name: 'status', value: 'paused']]
    driver.runtimeState[driver.AVT_SENT_RUNTIME_KEY].status == [value: 'paused', sequence: 103L]
  }

  def "a changed attribute is the only one sent"() {
    given:
    List<Map> sent = stubAvtParent()
    driver.sendAvtToParent([[name: 'status', value: 'playing'], [name: 'currentTrackName', value: 'Song']], [:], false)

    when:
    driver.sendAvtToParent([[name: 'status', value: 'playing'], [name: 'currentTrackName', value: 'Next Song']], [:], false)

    then:
    sent.size() == 2
    sent[1].events == [[name: 'currentTrackName', value: 'Next Song']]

    when: 'it changes back'
    driver.sendAvtToParent([[name: 'currentTrackName', value: 'Song']], [:], false)

    then:
    sent[2].events == [[name: 'currentTrackName', value: 'Song']]
  }

  def "the first snapshot after initialize or after becoming a follower is the full set again"() {
    given:
    List<Map> sent = stubAvtParent()
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false)

    when: 'the player is initialized again'
    driver.runtimeState.remove(driver.AVT_SENT_RUNTIME_KEY)
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false)

    then:
    sent.size() == 2

    when: 'a follower notification discards what was sent'
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="x-rincon:RINCON_COORD"/><AVTransportURI val="x-rincon:RINCON_COORD"/>'))
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false)

    then:
    sent.findAll { Map call -> call.events*.name == ['status'] }.size() == 3
  }

  def "a parse of the same NOTIFY twice calls the parent once, with stamps still ordered"() {
    given:
    List<Map> sent = stubAvtParent()
    String body = avtBody('<TransportState val="PLAYING"/><CurrentTrack val="3"/>')

    when:
    driver.handleAvtNotification(body)
    driver.handleAvtNotification(body)
    driver.handleAvtNotification(avtBody('<TransportState val="PAUSED_PLAYBACK"/><CurrentTrack val="3"/>'))

    then:
    sent.size() == 2
    sent[1].events*.name.contains('status')
    !sent[1].events*.name.contains('currentTrackNumber')
    (sent[1].sequence as Long) > (sent[0].sequence as Long)
    sent[1].epoch == sent[0].epoch
  }

  def "an older notification finishing late cannot overwrite newer AVT state"() {
    given:
    List<Map> sent = stubAvtParent()
    driver.sendAvtToParent([[name: 'status', value: 'paused']], [:], false, [epoch: 1L, sequence: 10L])

    when: 'a slower, older stamp reports playing after the newer paused was recorded'
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false, [epoch: 1L, sequence: 9L])
    driver.sendAvtToParent([[name: 'status', value: 'paused']], [:], false, [epoch: 1L, sequence: 11L])

    then: 'the older one is rejected before it reaches the app, and the newer state stays tracked'
    sent*.sequence == [10L]
    driver.runtimeState[driver.AVT_SENT_RUNTIME_KEY].status.value == 'paused'

    when: 'a later real change arrives'
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false, [epoch: 1L, sequence: 12L])

    then:
    sent*.sequence == [10L, 12L]
    sent[1].events == [[name: 'status', value: 'playing']]
  }

  def "a failed parent call forgets what was claimed so the next notification resends it"() {
    given:
    Boolean fail = true
    List<Map> sent = []
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence ->
      if(fail) { throw new IllegalStateException('boom') }
      sent << events }) }

    when:
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false)
    fail = false
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false)

    then:
    sent.size() == 1
  }

  def "a rolled back Controller cannot trigger AVT replay or catalog rematching without a notification"() {
    given:
    List<Map> sent = stubAvtParent()
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false)
    driver.runtimeState.avtMatchKeys = [currentUri: 'x-sonos-http:song:7']
    driver.metaClass.getParent = { -> new Expando(getCurrentVersion: { -> '0.0.1' },
      putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> sent.addAll(events) }) }
    Long before = driver.PARENT_SEQUENCE_BY_DNI[driver.device.deviceNetworkId]

    when:
    driver.resendAvtSnapshot()
    driver.rematchLatestUpnpPlaybackSnapshot()

    then:
    sent.size() == 1
    driver.PARENT_SEQUENCE_BY_DNI[driver.device.deviceNetworkId] == before
  }

  def "resendAvtSnapshot sends the last full set under a new stamp"() {
    given:
    List<Map> sent = stubAvtParent()
    driver.sendAvtToParent([[name: 'status', value: 'playing'], [name: 'currentTrackName', value: 'Song']], [:], false)

    when:
    driver.resendAvtSnapshot()

    then:
    sent.size() == 2
    sent[1].events*.name == ['status', 'currentTrackName']
    (sent[1].sequence as Long) > (sent[0].sequence as Long)
  }

  def "a player that holds no ZGT subscription or work skips the scheduler calls when told to wait or release"() {
    given:
    List<String> unscheduled = []
    driver.metaClass.unschedule = { String name -> unscheduled << name }
    driver.metaClass.unschedule = { -> unscheduled << 'all' }
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = false

    when:
    driver.zgtElectionResult('wait', 5L)
    driver.releaseZgtOwnership(6L)

    then:
    unscheduled.isEmpty()
    !driver.holdsZgtOwnedWork()

    when: 'the same player holds a ZGT SID'
    driver.setSid('zgt', 'uuid:zgt')
    driver.metaClass.unsubscribeFromZgtEvents = { -> }

    then:
    driver.holdsZgtOwnedWork()

    when:
    driver.releaseZgtOwnership(7L)

    then: 'the cleanup still runs for a holder'
    unscheduled.containsAll(['retryUpnpZgt', 'subscribeToZgtEvents'])
  }

  def "queued ZGT work counts as held, so a release still cancels it"() {
    given:
    Map entry = driver.getUpnpRequestQueue()
    entry.queue << [guid: 'q1', operation: 'subscribe', sidKey: 'zgt', phase: 'queued']
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = false

    expect:
    driver.holdsZgtOwnedWork()

    when:
    driver.releaseZgtOwnership(9L)

    then:
    (entry.queue as List<Map>).isEmpty()
  }

  def "an intervening subscribe preserves the final unsubscribe even with the same captured SID"() {
    given:
    driver.setSid('avTransport', 'uuid:held')
    Map entry = driver.getUpnpRequestQueue()
    driver.metaClass.dispatchNextUpnpRequest = { Map target -> }

    when:
    ['unsubscribe', 'unsubscribe', 'subscribe', 'unsubscribe'].each { String operation ->
      driver.enqueueUpnpRequest(operation, null, null, 'avTransport', '/avt', null, '/event')
    }

    then:
    entry.queue*.operation == ['unsubscribe', 'subscribe', 'unsubscribe']
  }

  def "a pending orphan unsubscribe does not coalesce a current SID unsubscribe"() {
    given:
    driver.setSid('avTransport', 'uuid:current-avt')
    Map entry = driver.getUpnpRequestQueue()
    driver.metaClass.dispatchNextUpnpRequest = { Map target ->
      if(target.active == null && !((List<Map>)target.queue).isEmpty()) {
        target.active = ((List<Map>)target.queue).remove(0)
      }
    }

    when:
    String eventUrl = driver.upnpEventUrlForSidKey('avTransport')
    driver.enqueueUpnpRequest('unsubscribe', null, null, 'avTransport', null, null, eventUrl,
        [orphanSid: 'uuid:orphan-avt'])
    driver.enqueueUpnpRequest('unsubscribe', null, 'resubscribeToAVTransport', 'avTransport', null, null, eventUrl)

    then:
    entry.active.capturedSid == 'uuid:orphan-avt'
    (entry.queue as List<Map>).size() == 1
    ((List<Map>)entry.queue)[0].capturedSid == 'uuid:current-avt'
    ((List<Map>)entry.queue)[0].operation == 'unsubscribe'
  }

  def "ZGT failover reevaluation asks the app directly without a driver-side election queue"() {
    given:
    List<String> actions = []
    driver.runtimeState[driver.ZGT_ELIGIBLE_RUNTIME_KEY] = true
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload -> actions << payload.action; true }) }

    when:
    3.times { driver.reevaluateZgtElection() }

    then:
    actions == ['requestZgtElection', 'requestZgtElection', 'requestZgtElection']
    !driver.scheduled.any { List job -> job[1] in ['sendZgtElectionRequest', 'scheduleZgtElectionRequest'] }
  }

  def "losing ownership cancels queued and retrying ZGT work but leaves other subscriptions alone"() {
    given:
    Map entry = driver.getUpnpRequestQueue()
    entry.queue << [guid: 'q1', operation: 'subscribe', sidKey: 'zgt', phase: 'queued']
    entry.queue << [guid: 'q2', operation: 'renew', sidKey: 'alarmClock', phase: 'queued']
    entry.queue << [guid: 'q3', operation: 'subscribe', sidKey: 'avTransport', phase: 'queued']
    driver.scheduled << [60, 'retryUpnpZgt', [data: [request: [sidKey: 'zgt']]]]

    when:
    driver.releaseZgtOwnership(7L)

    then:
    (entry.queue as List<Map>)*.guid == ['q3']

    and: 'a retry that was already due is ignored while this player is not the subscriber'
    driver.retryUpnpRequest([request: [guid: 'r1', operation: 'subscribe', sidKey: 'zgt', lifecycleGeneration: entry.generation]])
    (entry.queue as List<Map>)*.guid == ['q3']

    cleanup:
    driver.upnpRequestQueues.clear()
  }

  def "a SUBSCRIBE that completes after ownership was lost is released instead of installed"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    Map entry = driver.getUpnpRequestQueue()
    Closure<Map> inFlight = { String guid ->
      Map request = [guid: guid, operation: 'subscribe', sidKey: 'zgt', phase: 'waiting', expectedCurrentSid: null,
        subscribeMethod: 'subscribeToZgtEvents', resub: 'resubscribeToZgtEvents', attempts: 1, lifecycleGeneration: entry.generation]
      entry.active = request
      return request
    }

    when: 'this player owns the subscription'
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true
    Map owned = inFlight('own')
    driver.completeUpnpCurrent(entry, owned, [status: 200, headers: [sid: 'uuid:zgt-own', timeout: 'Second-3600']], null)

    then: 'the lease is installed and renewal is scheduled'
    driver.getSid('zgt') == 'uuid:zgt-own'
    driver.scheduled.any { List job -> job[1] == 'resubscribeToZgtEvents' }
    rawRequests.isEmpty()

    when: 'ownership is lost while a second SUBSCRIBE is in flight'
    driver.deleteSid('zgt')
    driver.scheduled.clear()
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = false
    Map stale = inFlight('stale')
    driver.completeUpnpCurrent(entry, stale, [status: 200, headers: [sid: 'uuid:zgt-stale', timeout: 'Second-3600']], null)

    then: 'the SID is not installed, no renewal is scheduled, and the granted SID is released on the speaker'
    driver.getSid('zgt') == null
    !driver.scheduled.any { List job -> job[1] == 'resubscribeToZgtEvents' }
    rawRequests.any { String request -> request.startsWith('UNSUBSCRIBE') && request.contains('SID: uuid:zgt-stale') }

    cleanup:
    driver.upnpRequestQueues.clear()
  }

  def "a player holding no ZGT subscription releases nothing when it loses the election"() {
    given:
    List<String> released = []
    driver.metaClass.unsubscribeFromZgtEvents = { -> released << 'zgt' }
    driver.metaClass.unsubscribeFromAlarmClockEvents = { -> released << 'alarmClock' }

    when:
    driver.zgtElectionResult('wait', 5L)
    driver.releaseZgtOwnership(5L)

    then:
    released.isEmpty()
  }

  def "removing a player with no subscriptions or no address sends nothing and does not fail"() {
    given:
    driver.device.dataValues.deviceIp = ''
    driver.setSid('avTransport', 'uuid:avt')

    when:
    driver.unsubscribeHeldSidsOnUninstall()

    then:
    noExceptionThrown()
    rawRequests.isEmpty()

    cleanup:
    driver.upnpRequestQueues.clear()
  }

  def "removing a player releases subscriptions it holds only in memory"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.setSid('renderingControl', 'uuid:rc')
    driver.setSid('groupRenderingControl', 'uuid:grc')
    driver.setSid('zgt', 'uuid:zgt')

    when:
    driver.uninstalled()

    then:
    rawRequests.size() == 3
    ['uuid:rc', 'uuid:grc', 'uuid:zgt'].every { String sid -> rawRequests.any { String request -> request.contains("SID: ${sid}") } }

    cleanup:
    driver.upnpRequestQueues.clear()
  }

  def "at debug the player publishes its live state to State Variables and re-arms a 60 second refresh"() {
    given:
    driver.settings.logLevel = 'debug'
    driver.updateSid('avTransport', [SID: 'uuid:avt'], 1800L)
    driver.updateSid('zgt', [SID: 'uuid:zgt'], 1800L)
    driver.setLastInboundMrRcEvent()
    driver.setLastWebsocketEvent()
    driver.runtimeState.websocketStatus = 'open'

    when:
    driver.syncDiagnosticState()

    then:
    driver.state.subscriptionState.keySet() == ['avTransport', 'zgt'] as Set
    driver.state.subscriptionState.avTransport.sid == 'uuid:avt'
    driver.state.subscriptionState.avTransport.expires != null
    driver.state.lastEventTimes.keySet() == ['lastMrRcEvent', 'lastWebsocketEvent'] as Set
    driver.state.websocketConnection == [status: 'open']
    driver.scheduled.any { List job -> job[1] == 'refreshDiagnosticState' && job[0] == 60 }

    and: 'none of it goes to device data'
    driver.device.dataValues.keySet().every { String key -> !(key in ['avTransport', 'zgtSub', 'lastMrRcEvent', 'lastWebsocketEvent', 'websocketStatus']) }
  }

  def "each refresh tick publishes again and re-arms while debug logging stays on"() {
    given:
    driver.settings.logLevel = 'trace'
    driver.syncDiagnosticState()
    driver.scheduled.clear()
    driver.updateSid('contentDirectory', [SID: 'uuid:cd'], 1800L)

    when:
    driver.refreshDiagnosticState()

    then:
    driver.state.subscriptionState.contentDirectory.sid == 'uuid:cd'
    driver.scheduled.count { List job -> job[1] == 'refreshDiagnosticState' && job[0] == 60 } == 1
  }

  def "at info the live state is cleared from State Variables and the refresh loop stops"() {
    given:
    driver.settings.logLevel = 'debug'
    driver.updateSid('avTransport', [SID: 'uuid:avt'], 1800L)
    driver.syncDiagnosticState()
    driver.unschedules.clear()

    when:
    driver.settings.logLevel = 'info'
    driver.syncDiagnosticState()

    then:
    !driver.state.containsKey('subscriptionState')
    !driver.state.containsKey('lastEventTimes')
    !driver.state.containsKey('websocketConnection')
    driver.unschedules.contains('refreshDiagnosticState')

    when: 'a tick that fires after the level was lowered also clears and does not re-arm'
    driver.state.subscriptionState = [stale: true]
    driver.scheduled.clear()
    driver.refreshDiagnosticState()

    then:
    !driver.state.containsKey('subscriptionState')
    !driver.scheduled.any { List job -> job[1] == 'refreshDiagnosticState' }
  }

  def "saving preferences, initialization and the health check all re-evaluate the state loop"() {
    given:
    driver.settings.logLevel = 'debug'
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    driver.handleSettingsUpdate()

    then:
    driver.state.containsKey('subscriptionState')

    when:
    driver.state.remove('subscriptionState')
    driver.scheduled.clear()
    driver.websocketHealthCheck()

    then:
    driver.state.containsKey('subscriptionState')
    driver.scheduled.any { List job -> job[1] == 'refreshDiagnosticState' }

    when:
    driver.state.remove('subscriptionState')
    driver.runtimeState.remove('playerInitialized')
    driver.initialize()

    then:
    driver.state.containsKey('subscriptionState')
    driver.runtimeState.playerInitialized == true
  }

  def "initial subscription mirrors its SID and lease while diagnostic updates stay in memory"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    Set<String> before = new HashSet<String>(driver.device.dataValues.keySet())

    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:avt\r\nTIMEOUT: Second-1800\r\n\r\n')
    driver.setLastWebsocketEvent()
    driver.setLastInboundMrGrcEvent()
    driver.setLastInboundZgtEvent()
    driver.setLastInboundHtControlEvent()
    driver.webSocketStatus('status: closing')

    then: 'the SID and its expiry are there; event times and the websocket status stay in memory'
    (driver.device.dataValues.keySet() - before) == ['avTransport', 'avTransport-expires'] as Set
  }

  def "after a driver reload an unplaceable NOTIFY is not released; the player initializes instead"() {
    given:
    driver.runtimeState.remove('playerInitialized')
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    Boolean accepted = driver.acceptNotifySubscription('AVTransport', ['NOTIFY /avt/old-token HTTP/1.1': '', 'SID': 'uuid:live-before-reload'])

    then:
    !accepted
    rawRequests.isEmpty()
    driver.scheduled.any { List job -> job[1] == 'initializeAfterReload' }

    when:
    driver.initializeAfterReload()

    then: 'the player is set up once and subscribes afresh'
    driver.runtimeState.playerInitialized == true
    websocketConnections.size() == 1
    rawRequests.any { String request -> request.startsWith('SUBSCRIBE ') }

    when: 'later NOTIFYs from subscriptions it does not hold are released as orphans again'
    rawRequests.clear()
    rawConnections.clear()
    driver.upnpRequestQueues.clear()
    driver.acceptNotifySubscription('AVTransport', ['NOTIFY /avt/old-token HTTP/1.1': '', 'SID': 'uuid:old-orphan'])

    then:
    rawRequests.any { String request -> request.startsWith('UNSUBSCRIBE ') && request.contains('uuid:old-orphan') }
  }

  def "initializeAfterReload does nothing once the player was set up"() {
    given:
    driver.runtimeState.playerInitialized = true

    when:
    driver.initializeAfterReload()

    then:
    websocketConnections.isEmpty()
    rawRequests.isEmpty()
  }

  def "live subscription remains valid for its granted lease and repeated subscribe is coalesced"() {
    given:
    driver.setSid('zgt', 'uuid:zgt-live')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-zgt', Instant.now().getEpochSecond() + 1800L)

    expect:
    driver.subValid('zgt')

    when:
    driver.subscribeToZgtEvents()

    then:
    rawRequests.isEmpty()
    driver.upnpRequestQueues.get('SONOS-TEST-DNI') == null
  }

  def "the last ZGT event time is kept in memory only"() {
    when:
    driver.setLastInboundZgtEvent()

    then:
    driver.eventTimestamps.get('SONOS-TEST-DNI-lastZgtEvent') != null
    !driver.device.dataValues.containsKey('ZgtLastUpdated')
    !driver.device.dataValues.containsKey('lastZgtEvent')
  }

  def "subscription with a persisted SID but unknown expiry is renewed and expiry lives in its own map"() {
    given:
    driver.setSid('zgt', 'uuid:zgt-live')

    expect: 'a missing expiry (reboot or code save) means renew now'
    driver.getSubscriptionExpiry('zgt') == null
    !driver.subValid('zgt')

    when:
    driver.setSubscriptionExpiry('zgt', Instant.now().getEpochSecond() + 1800L)

    then:
    driver.subValid('zgt')
    driver.eventTimestamps.keySet().every { !it.endsWith('-expires') }

    when:
    driver.clearSubscriptionExpiry('zgt')

    then:
    driver.getSubscriptionExpiry('zgt') == null
    !driver.subValid('zgt')
  }

  def "subscription is invalid when its SID is missing or lease is near expiry"() {
    given:
    driver.setSid('zgt', 'uuid:zgt-live')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-zgt', Instant.now().getEpochSecond() + 30L)

    expect:
    !driver.subValid('zgt')

    when:
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-zgt', Instant.now().getEpochSecond() + 1800L)
    driver.deleteSid('zgt')

    then:
    !driver.subValid('zgt')
  }

  def "missing, unusable and infinite TIMEOUT headers fall back to the requested lease"() {
    expect:
    driver.parseGrantedTimeout(header) == expected

    where:
    header            | expected
    null              | 3600L
    ''                | 3600L
    'garbage'         | 3600L
    'Second-infinite' | 3600L
    'Second-1800'     | 1800L
    'Second-5'        | 60L
  }

  def "lease fallback is the requested interval for expiry and renewal"() {
    given:
    long before = Instant.now().getEpochSecond()

    when:
    driver.updateSid('zgt', [SID: 'uuid:zgt-test'])
    Long expiry = driver.subscriptionExpiryEpochs.get('SONOS-TEST-DNI-zgt')
    driver.scheduleResubscriptionToEvents('resubscribeToZgtEvents')

    then:
    expiry >= before + 3600L
    expiry <= Instant.now().getEpochSecond() + 3600L
    driver.effectiveLeaseSeconds(null) == 3600L
    driver.effectiveLeaseSeconds(0L) == 3600L
    driver.effectiveLeaseSeconds(1800L) == 1800L
    List job = driver.scheduled.find { List row -> row[1] == 'resubscribeToZgtEvents' }
    (job[0] as Integer) <= 3600 * 85 / 100
  }

  def "subscription renewal follows the granted Sonos lease with per-player jitter"() {
    when:
    driver.scheduleResubscriptionToEvents('resubscribeToZgtEvents', 86400L)

    then:
    List job = driver.scheduled.find { List row -> row[1] == 'resubscribeToZgtEvents' }
    job != null
    job[0] == 73440 - driver.getDeviceResubJitterSeconds()
  }

  def "per-player renewal from before this load's setup sends nothing"() {
    given:
    driver.runtimeState.remove(driver.INITIALIZED_RUNTIME_KEY)

    when:
    driver."${handler}"()

    then:
    rawRequests.isEmpty()
    rawConnections.isEmpty()

    where:
    handler << ['resubscribeToAVTransport', 'resubscribeToMrRcEvents', 'resubscribeToMrGrcEvents',
                'resubscribeToHtControlEvents']
  }

  def "per-player renewal on a set-up player still subscribes"() {
    when:
    driver."${handler}"()

    then:
    rawRequests.size() == 1
    rawRequests[0].startsWith("SUBSCRIBE ${eventUrl} HTTP/1.1")

    where:
    handler                        | eventUrl
    'resubscribeToAVTransport'     | '/MediaRenderer/AVTransport/Event'
    'resubscribeToMrRcEvents'      | '/MediaRenderer/RenderingControl/Event'
    'resubscribeToMrGrcEvents'     | '/MediaRenderer/GroupRenderingControl/Event'
    'resubscribeToHtControlEvents' | '/HTControl/Event'
  }


  def "a startup subscribe that finds the subscription already valid still settles its work"() {
    given:
    List<Map> acknowledgements = []
    driver.metaClass.getParent = { -> new Expando(playerStartupPhaseComplete: { String dni, String phase, String token, Boolean degraded ->
      acknowledgements << [phase: phase, token: token, degraded: degraded]
    }) }
    driver.setSid('avTransport', 'uuid:live')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-avTransport', Instant.now().getEpochSecond() + 7200L)
    driver.beginStartupPhase('full', 'startup-1', ['subscribe:avTransport'])

    when:
    driver.subscribeToAVTransport('startup-1', 'full')

    then:
    rawRequests.isEmpty()
    !driver.startupBusy()
    acknowledgements == [[phase: 'full', token: 'startup-1', degraded: false]]
  }


  def "expired renewal accepts the replacement SID returned by a fresh subscribe"() {
    given:
    driver.setSid('avTransport', 'uuid:expired')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-avTransport', Instant.now().getEpochSecond() - 60L)

    when:
    driver.upnpResubscribeGeneric('resubscribeToAVTransport', 'avTransport', '/avt', 'callback',
      '/MediaRenderer/AVTransport/Event')

    then:
    rawRequests[0].startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1')
    rawRequests[0].contains("CALLBACK: <http://192.168.1.4:39501/avt/${driver.getPendingSubscribeTokens().get('avTransport')}>")
    !rawRequests[0].contains('SID: uuid:expired')
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.expectedCurrentSid == 'uuid:expired'
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.sid == null

    when:
    rawConnections[0].options.inputReader.call(
      'HTTP/1.1 200 OK\r\nSID: uuid:replacement\r\nTIMEOUT: Second-1800\r\n\r\n')

    then:
    driver.getSid('avTransport') == 'uuid:replacement'
    driver.subscriptionExpiryEpochs.get('SONOS-TEST-DNI-avTransport') > Instant.now().getEpochSecond()
    driver.scheduled.any { List row -> row[1] == 'resubscribeToAVTransport' }
    !driver.logs.any { String line -> line.contains('Ignoring UPnP SID update') }
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active == null
  }

  def "412 renewal accepts its fresh replacement SID after clearing the rejected owner"() {
    given:
    driver.setSid('avTransport', 'uuid:rejected')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-avTransport', Instant.now().getEpochSecond() + 7200L)

    when: "the current renewal is rejected and the scheduled fresh subscribe runs"
    driver.upnpResubscribeGeneric('resubscribeToAVTransport', 'avTransport', '/avt', 'callback',
      '/MediaRenderer/AVTransport/Event')
    rawConnections[0].options.inputReader.call('HTTP/1.1 412 Precondition Failed\r\n\r\n')
    List retryJob = driver.scheduled.find { List row -> row[1] == 'retryUpnpAvTransport' } as List
    assert retryJob != null: "412 did not schedule retry; logs=${driver.logs}"
    Map retryData = retryJob[2].data as Map
    driver.retryUpnpAvTransport(retryData)

    then:
    driver.getSid('avTransport') == null
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.operation == 'subscribe'
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.expectedCurrentSid == null
    rawRequests.size() == 2
    rawRequests[1].startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1')
    rawRequests[1].contains('CALLBACK:')
    !rawRequests[1].contains('SID: uuid:rejected')

    when:
    rawConnections[1].options.inputReader.call(
      'HTTP/1.1 200 OK\r\nSID: uuid:replacement-after-412\r\nTIMEOUT: Second-1800\r\n\r\n')

    then:
    driver.getSid('avTransport') == 'uuid:replacement-after-412'
    driver.subscriptionExpiryEpochs.get('SONOS-TEST-DNI-avTransport') > Instant.now().getEpochSecond()
    driver.scheduled.any { List row -> row[1] == 'resubscribeToAVTransport' }
    !driver.logs.any { String line -> line.contains('Ignoring UPnP SID update') }
  }

  def "late fresh subscribe retry cannot replace a newer SID owner"() {
    given:
    driver.setSid('avTransport', 'uuid:expired')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-avTransport', Instant.now().getEpochSecond() - 60L)

    when:
    driver.upnpResubscribeGeneric('resubscribeToAVTransport', 'avTransport', '/avt', 'callback',
      '/MediaRenderer/AVTransport/Event')
    rawConnections[0].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')
    driver.setSid('avTransport', 'uuid:newer-owner')
    Map retryData = driver.scheduled.find { List row -> row[1] == 'retryUpnpAvTransport' }[2].data as Map
    driver.retryUpnpAvTransport(retryData)

    then:
    rawRequests.size() == 2
    rawRequests[1].startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1')
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.expectedCurrentSid == 'uuid:expired'

    when:
    rawConnections[1].options.inputReader.call(
      'HTTP/1.1 200 OK\r\nSID: uuid:stale-response\r\nTIMEOUT: Second-1800\r\n\r\n')

    then:
    driver.getSid('avTransport') == 'uuid:newer-owner'
    driver.logs.any { String line -> line.contains('Ignoring UPnP SID update') }
    !driver.scheduled.any { List row -> row[1] == 'resubscribeToAVTransport' }
  }

  def "renewal uses captured SID and unsubscribe preserves a replacement SID"() {
    given:
    driver.setSid('avTransport', 'uuid:old')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-avTransport', Instant.now().getEpochSecond() + 7200L)

    when:
    driver.upnpResubscribeGeneric('renewAVTransportSubscription', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')

    then:
    rawRequests[0].startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1')
    rawRequests[0].contains('SID: uuid:old')
    !rawRequests[0].contains('CALLBACK:')

    when:
    driver.upnpUnsubscribeGeneric('unsubscribeFromAVTransport', 'avTransport', 'renewAVTransportSubscription', '/MediaRenderer/AVTransport/Event', 'callback')

    then:
    rawConnections.size() == 1
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').queue.size() == 1

    when:
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:new\r\nTIMEOUT: Second-3600\r\n\r\n')

    then:
    rawRequests.size() == 2
    rawRequests[1].startsWith('UNSUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1')
    rawRequests[1].contains('SID: uuid:new')

    when:
    driver.setSid('avTransport', 'uuid:replacement')
    rawConnections[1].options.inputReader.call('HTTP/1.1 200 OK\r\n\r\n')

    then:
    driver.getSid('avTransport') == 'uuid:replacement'
  }

  def "stale response and watchdog cannot complete the next request"() {
    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    Map firstQueue = driver.upnpRequestQueues.get('SONOS-TEST-DNI')
    String firstGuid = firstQueue.active.guid
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'renderingControl', '/mrc', 'callback', '/MediaRenderer/RenderingControl/Event')
    driver.upnpSubscriptionWatchdog([guid: firstGuid])

    then:
    rawConnections.size() == 2
    firstQueue.active.sidKey == 'renderingControl'

    when:
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:stale\r\n\r\n')
    driver.socketStatus('receive error after request B started')
    driver.upnpSubscriptionWatchdog([guid: firstGuid])

    then:
    firstQueue.active.sidKey == 'renderingControl'
    driver.getSid('avTransport') == null
    driver.getSid('renderingControl') == null
  }

  def "missing SID and HTTP failures retry only within the configured bound"() {
    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nTIMEOUT: Second-3600\r\n\r\n')

    then:
    driver.getSid('avTransport') == null
    driver.scheduled.any { List row -> row[1] == 'retryUpnpAvTransport' }

    when:
    Map retryOne = driver.scheduled.find { List row -> row[1] == 'retryUpnpAvTransport' }[2].data as Map
    driver.retryUpnpAvTransport(retryOne)
    rawConnections[1].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')
    Map retryTwo = driver.scheduled.findAll { List row -> row[1] == 'retryUpnpAvTransport' }.last()[2].data as Map
    driver.retryUpnpAvTransport(retryTwo)
    rawConnections[2].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')

    then:
    rawRequests.size() == 3
    driver.scheduled.count { List row -> row[1] == 'retryUpnpAvTransport' } == 2
    driver.scheduled.findAll { List row -> row[1] == 'retryUpnpAvTransport' }*.getAt(0) == [60, 120]
    driver.logs.any { String line -> line.contains('retry limit reached') }
  }

  def "permanent UPnP client rejection does not retry while transient statuses do"() {
    when:
    driver.upnpSubscribeGeneric('subscribeToHtControlEvents', 'htControl', '/htcontrol', 'callback', '/HTControl/Event')
    rawConnections[0].options.inputReader.call('HTTP/1.1 405 Method Not Allowed\r\nAllow: GET\r\n\r\n')

    then:
    rawRequests[0].startsWith('SUBSCRIBE /HTControl/Event HTTP/1.1')
    !driver.scheduled.any { List row -> row[1] == 'retryUpnpHtControl' }
    driver.logs.any { String line -> line.contains('HTTP 405') && line.contains('not retrying') && line.contains('allow=GET') }

    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    rawConnections.last().options.inputReader.call('HTTP/1.1 503 Service Unavailable\r\n\r\n')

    then:
    driver.scheduled.any { List row -> row[1] == 'retryUpnpAvTransport' && row[0] == driver.UPNP_RETRY_BASE_DELAY_SECONDS }
  }

  void "a rejected or unanswered subscription asks the app to check the address it was sent to"() {
    given:
    List<List> failures = []
    driver.metaClass.getParent = { -> new Expando(reportPlayerEndpointFailure: { String dni, String host, String reason ->
      failures << [dni, host, reason]
    }) }

    when: 'another device on the old address rejects the SUBSCRIBE'
    driver.upnpSubscribeGeneric('subscribeToHtControlEvents', 'htControl', '/htcontrol', 'callback', '/HTControl/Event')
    rawConnections[0].options.inputReader.call('HTTP/1.1 404 Not Found\r\n\r\n')

    then:
    failures.size() == 1
    failures[0][1] == '192.168.1.50'
    failures[0][2].contains('htControl') && failures[0][2].contains('404')

    when: 'an accepted SUBSCRIBE is not a failure'
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    rawConnections.last().options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:avt\r\nTIMEOUT: Second-3600\r\n\r\n')

    then:
    failures.size() == 1
  }

  def "HTControl subscription uses the service event URL accepted by Sonos"() {
    when:
    driver.subscribeToHtControlEvents()

    then:
    rawRequests[0].startsWith('SUBSCRIBE /HTControl/Event HTTP/1.1')

    when:
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:htcontrol\r\nTIMEOUT: Second-3600\r\n\r\n')

    then:
    driver.getSid('htControl') == 'uuid:htcontrol'
    !driver.scheduled.any { List row -> row[1] == 'retryUpnpHtControl' }
    driver.scheduled.any { List row -> row[1] == 'resubscribeToHtControlEvents' }
  }

  def "scheduled retry callback accepts Hubitat LazyMap payloads"() {
    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    rawConnections[0].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')
    Map scheduledRetry = driver.scheduled.find { List row -> row[1] == 'retryUpnpAvTransport' }[2].data as Map
    Map hubitatData = new JsonSlurper().parseText(JsonOutput.toJson(scheduledRetry)) as Map
    driver.retryUpnpAvTransport(hubitatData)

    then:
    rawRequests.size() == 2
    rawRequests[1].startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1')
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active != null
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.attempts == 2
  }

  def "oversized and malformed headers fail without recording a SID"() {
    given:
    String oversizedGuid = null

    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    oversizedGuid = driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.guid
    rawConnections[0].options.inputReader.call('X' * 17000)

    then:
    driver.getSid('avTransport') == null
    driver.scheduled.any { List row -> row[1] == 'retryUpnpAvTransport' }

    when:
    driver.upnpSubscriptionWatchdog([guid: oversizedGuid])
    driver.retryUpnpAvTransport(driver.scheduled.find { List row -> row[1] == 'retryUpnpAvTransport' }[2].data as Map)
    rawConnections[1].options.inputReader.call('malformed status\r\n\r\n')

    then:
    driver.getSid('avTransport') == null
    driver.scheduled.any { List row -> row[1] == 'retryUpnpAvTransport' }
  }

  def "EOF and connection errors are failures and never create a SID"() {
    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    rawConnections[0].options.inputReader.call(null)

    then:
    driver.getSid('avTransport') == null
    driver.scheduled.any { List row -> row[1] == 'retryUpnpAvTransport' }

    when:
    driver.binding.getVariable('interfaces').rawSocket = new Expando(
      connect: { Map options, String host, Integer port -> throw new IOException('refused') },
      sendMessage: { String message -> rawRequests << message },
      close: { -> }
    )
    driver.retryUpnpAvTransport(driver.scheduled.findAll { List row -> row[1] == 'retryUpnpAvTransport' }.last()[2].data as Map)

    then:
    driver.getSid('avTransport') == null
    rawRequests.size() == 1
    driver.scheduled.count { List row -> row[1] == 'retryUpnpAvTransport' } == 2
  }

  def "reinitialization rejects callbacks from the previous queue generation"() {
    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    String priorGuid = driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.guid
    driver.invalidateUpnpRequestsForDevice()
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'renderingControl', '/mrc', 'callback', '/MediaRenderer/RenderingControl/Event')
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:prior\r\n\r\n')
    driver.upnpSubscriptionWatchdog([guid: priorGuid])

    then:
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.sidKey == 'renderingControl'
    driver.getSid('avTransport') == null
    driver.getSid('renderingControl') == null
  }

  def "legacy callbacks and old fallback methods cannot alter current queue ownership"() {
    when:
    driver.upnpSubscribeGeneric('subscribeToAVTransport', 'avTransport', '/avt', 'callback', '/MediaRenderer/AVTransport/Event')
    String guid = driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.guid
    driver.subscribeResubscribeGenericCallback('subscribeToAVTransport', 'resubscribeToAVTransport', 'avTransport', 'AVTransport', null)
    driver.upnpUnsubscribeCallbackGeneric('avTransport', 'AVTransport', null)
    driver.unlockAvTransportSubscribeMutexAfterTimeoutCallback()
    driver.socketStatus('receive error')

    then:
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.guid == guid
    driver.getSid('avTransport') == null
    rawConnections.size() == 1
  }

  void "transport timeouts and server errors both request an identity check"() {
    given:
    List<List> failures = []
    driver.metaClass.getParent = { -> new Expando(reportPlayerEndpointFailure: { String dni, String host, String reason ->
      failures << [dni, host, reason]
    }) }
    Map request = [endpointHost: '192.0.2.10']

    when:
    driver.transportStatusSoapCallback(new AsyncResponse(status: 408), request)
    driver.transportCommandSoapCallback(new AsyncResponse(status: 500), request)
    driver.transportStatusSoapCallback(new AsyncResponse(status: 200, data: '<html/>'), request)
    driver.transportCommandSoapCallback(new AsyncResponse(status: 200, data: '<html/>'), request + [action: 'Play'])
    driver.transportCommandSoapCallback(new AsyncResponse(status: 200, data:
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:PlayResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/></s:Body></s:Envelope>'),
        request + [action: 'Play'])

    then:
    failures*.getAt(1) == ['192.0.2.10'] * 4
    failures[0][2].contains('408') && failures[1][2].contains('500')
    failures[2][2].contains('GetTransportInfo HTTP 200') && failures[3][2].contains('Play HTTP 200')
  }

  def "ZGT XML guards reject blank outer and nested payloads"() {
    expect:
    !driver.isPlausibleXmlPayload(null)
    !driver.isPlausibleXmlPayload('   \n\t')
    !driver.isPlausibleXmlPayload('not xml')
    driver.isPlausibleXmlPayload('  <propertyset/>  ')

    and:
    !driver.processZoneGroupTopologyMessages('   ', new LinkedHashSet<String>())
    !driver.processZoneGroupTopologyMessages(
      '<propertyset><property><ZoneGroupState>   </ZoneGroupState></property></propertyset>',
      new LinkedHashSet<String>()
    )
  }

  def "ZGT payload excludes invisible members and bonded satellite devices"() {
    given:
    String topology = '<ZoneGroupState><ZoneGroups><ZoneGroup ID="RINCON_A:1" Coordinator="RINCON_A">' +
      '<ZoneGroupMember UUID="RINCON_A" ZoneName="Living Room"/>' +
      '<ZoneGroupMember UUID="RINCON_B" ZoneName="Kitchen" Location="http://192.0.2.10:1400/xml/device_description.xml"/>' +
      '<ZoneGroupMember UUID="RINCON_HIDDEN" ZoneName="Hidden" Invisible="1"/>' +
      '<ZoneGroupMember UUID="RINCON_BAR" ZoneName="Theater"><Satellite UUID="RINCON_SAT" ZoneName="Sub" Location="http://192.0.2.12:1400/xml/device_description.xml"/></ZoneGroupMember>' +
      '</ZoneGroup></ZoneGroups></ZoneGroupState>'
    String escaped = topology.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String xml = '<propertyset><property><ZoneGroupState>' + escaped + '</ZoneGroupState></property></propertyset>'

    when:
    Map<String, Object> payload = driver.zgtParse(xml)

    then:
    payload.followersByCoordinator.RINCON_A == ['RINCON_B', 'RINCON_BAR']
    !payload.followersByCoordinator.RINCON_A.contains('RINCON_HIDDEN')
    !payload.followersByCoordinator.RINCON_A.contains('RINCON_SAT')
    payload.groupNamesById['RINCON_A:1'] == 'Living Room'
    payload.endpoints == [[id: 'RINCON_B', location: 'http://192.0.2.10:1400/xml/device_description.xml'],
      [id: 'RINCON_SAT', location: 'http://192.0.2.12:1400/xml/device_description.xml']]
  }

  def "coordinator AVT parse sends sendEvent-ready events straight to the parent and publishes nothing itself"() {
    given:
    String body = avtBody('<TransportState val="PLAYING"/>')
    String raw = 'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /avt/test-token HTTP/1.1\r\n' +
      'X-SONOS-SERVICETYPE: AVTransport\r\nSEQ: 1\r\n\r\n' + body
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'AVTransport', 'SEQ': '1'], body: body]
    }
    List<Map> received = []
    driver.metaClass.getParent = { -> new Expando(getCurrentVersion: { -> driver.SAC_RELEASE },
      putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence ->
      received << [dni: dni, events: events, epoch: epoch, sequence: sequence] }) }

    when:
    driver.parse(raw)

    then:
    driver.device.events.empty
    !driver.scheduled.any { List row -> row[1].toString().startsWith('relay') }
    received.size() == 1
    received[0].epoch == driver.DRIVER_EPOCH
    received[0].sequence == 1L
    received[0].dni == driver.device.deviceNetworkId
    received[0].events.any { Map event -> event.name == 'status' && event.value == 'playing' }
  }

  def "follower AVT is not relayed as events; it asks the parent for the coordinator's events"() {
    given:
    String body = avtBody('<TransportState val="PLAYING"/><CurrentTrackURI val="x-rincon:RINCON_542A1B67195401400"/>' +
      '<CurrentTrackMetaData val=""/><AVTransportURI val="x-rincon:RINCON_542A1B67195401400"/>' +
      '<AVTransportURIMetaData val=""/>')
    String raw = 'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /avt/test-token HTTP/1.1\r\nX-SONOS-SERVICETYPE: AVTransport\r\nSEQ: 1\r\n\r\n' + body
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'AVTransport', 'SEQ': '1'], body: body]
    }
    List<List> requests = []
    driver.metaClass.getParent = { -> new Expando(
      getCurrentVersion: { -> driver.SAC_RELEASE },
      putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> requests << ['events', dni] },
      requestCoordinatorEvents: { String rincon, String dni -> requests << [rincon, dni] }) }

    when:
    driver.parse(raw)

    then:
    requests == [['RINCON_542A1B67195401400', driver.device.deviceNetworkId]]
  }

  def "AVT classification separates coordinator payloads from follower pointers"() {
    given:
    String didl = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="-1" parentID="-1"><upnp:albumArtURI>/getaa?s=1&amp;u=x</upnp:albumArtURI>' +
      '<dc:title>Marine Layer (Nature)</dc:title><dc:creator>weather balloon</dc:creator><upnp:album>Marine Layer</upnp:album></item></DIDL-Lite>'
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    Map full = driver.parseAvt(avtBody('<TransportState val="STOPPED"/><CurrentPlayMode val="NORMAL"/><CurrentCrossfadeMode val="1"/>' +
      '<CurrentTrack val="1"/><CurrentTrackURI val="x-sonosapi-hls-static:song%3a1747693756?sid=204&amp;flags=8232&amp;sn=9"/>' +
      '<CurrentTrackDuration val="0:03:14"/><CurrentTrackMetaData val="' + StringEscapeUtils.escapeXml10(didl) + '"/>' +
      '<AVTransportURI val="x-sonos-http:song%3a1747693756.mp4?sid=204&amp;flags=8232&amp;sn=9"/>'))
    Map follower = driver.parseAvt(avtBody('<CurrentTrackURI val="x-rincon:RINCON_542A1B67195401400"/>' +
      '<AVTransportURI val="x-rincon:RINCON_542A1B67195401400"/>'))
    Map lineIn = driver.parseAvt(avtBody('<AVTransportURI val="x-rincon-stream:RINCON_542A1B67195401400"/>'))

    then:
    full.kind == 'coordinator'
    full.events.collect { Map event -> [event.name, event.value] }.containsAll([
      ['status', 'stopped'], ['currentTrackName', 'Marine Layer (Nature)'], ['currentArtistName', 'weather balloon'],
      ['currentAlbumName', 'Marine Layer'], ['currentTrackNumber', 1], ['currentTrackDuration', '0:03:14'],
      ['currentCrossfadeMode', 'on'], ['currentRepeatOneMode', 'off'], ['currentShuffleMode', 'off'],
      ['albumArtURI', 'http://192.168.1.50:1400/getaa?s=1&u=x']])
    full.matchKeys.currentUri == 'x-sonosapi-hls-static:song:1747693756'
    follower.kind == 'follower'
    follower.coordinatorRincon == 'RINCON_542A1B67195401400'
    follower.events.isEmpty()
    lineIn.kind == 'coordinator'
    driver.parseAvt('not xml') == null
  }

  def "coordinator AVT records a merged transport snapshot that follower AVT clears"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    String meta = '<DIDL-Lite><item id="-1"><res>x</res></item></DIDL-Lite>'
    driver.runtimeState[driver.TRANSPORT_STATUS_SNAPSHOT_KEY] = [positionMillis: 42000L]

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><CurrentTrack val="3"/><CurrentPlayMode val="SHUFFLE"/>' +
      '<CurrentTrackURI val="x-sonos-http:song%3a1.mp4?sid=204&amp;flags=8232"/>' +
      '<CurrentTrackMetaData val="' + StringEscapeUtils.escapeXml10(meta) + '"/>' +
      '<AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/><AVTransportURIMetaData val=""/>'))
    driver.handleAvtNotification(avtBody('<TransportState val="PAUSED_PLAYBACK"/>'))
    Map snapshot = driver.getLastTransportPlaybackSnapshot()

    then: 'later deltas overwrite only the variables they carry'
    snapshot.transportState == 'PAUSED_PLAYBACK'
    snapshot.track == '3'
    snapshot.playMode == 'SHUFFLE'
    snapshot.currentUri == 'x-rincon-queue:RINCON_TEST#0'
    snapshot.currentUriMetaData == ''
    snapshot.trackUri == 'x-sonos-http:song%3a1.mp4?sid=204&flags=8232'
    snapshot.trackMetaData == meta
    snapshot.positionMillis == null
    snapshot.observedAt != null

    when: 'the player becomes a follower'
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="x-rincon:RINCON_COORD"/><AVTransportURI val="x-rincon:RINCON_COORD"/>'))

    then:
    driver.getLastTransportPlaybackSnapshot() == null
  }

  def "delayed AVT cannot undo playback or disable polling but can contribute disjoint fields"() {
    given:
    driver.settings.enableTrackPositionUpdates = true
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><CurrentTrackURI val="new"/>'), [sequence: 102L])
    String job = driver.runtimeState.trackPositionPollToken

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PAUSED_PLAYBACK"/><CurrentTrackURI val="old"/><CurrentPlayMode val="NORMAL"/>'), [sequence: 101L])

    then:
    driver.getLastTransportPlaybackSnapshot().transportState == 'PLAYING'
    driver.getLastTransportPlaybackSnapshot().trackUri == 'new'
    driver.getLastTransportPlaybackSnapshot().playMode == 'NORMAL'
    job != null && driver.runtimeState.trackPositionPollToken == job
  }

  def "out-of-order partial AVT match key emits newly matched favorite above prior sequence"() {
    given:
    seedUpnpFavorite('22')
    String embedded = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" ' +
      'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="10032028song%3a22">' +
      '<dc:title>Favorite 22</dc:title><upnp:class>object.item.audioItem.musicTrack</upnp:class>' +
      '</item></DIDL-Lite>'
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="x-sonos-http:song%3aother.mp4"/>'), [sequence: 11L])
    parentPlayerUpdates.clear()

    when: 'an earlier out-of-order AVT notification supplies the missing EnqueuedTransportURIMetaData key'
    driver.handleAvtNotification(avtBody('<EnqueuedTransportURIMetaData val="' +
      StringEscapeUtils.escapeXml10(embedded) + '"/>'), [sequence: 10L])

    then: 'the newly matched favorite is emitted above sequence 11 so neither driver nor parent drops it'
    parentPlayerUpdates.any { Map item ->
      item.kind == 'avtEvents' && item.events.any { Map event ->
        event.name == 'currentFavorite' && event.value == 'Favorite #22 Favorite 22'
      }
    }
    driver.runtimeState[driver.AVT_SENT_RUNTIME_KEY].currentFavorite.sequence > 11L
  }

  def "refusal preserves the watermark and republishes only the refused name once"() {
    given:
    driver.runtimeState[driver.AVT_SENT_RUNTIME_KEY] = [
      currentShuffleMode: [value: 'on', sequence: 9L],
      status: [value: 'playing', sequence: 10L]
    ]

    when:
    driver.clearAvtSentValues(['currentShuffleMode'])

    then:
    driver.claimChangedAvtEvents([[name: 'currentShuffleMode', value: 'off']], 8L).isEmpty()
    driver.claimChangedAvtEvents([[name: 'currentShuffleMode', value: 'on'], [name: 'status', value: 'playing']], 11L)*.name == ['currentShuffleMode']
    driver.claimChangedAvtEvents([[name: 'currentShuffleMode', value: 'on']], 12L).isEmpty()
  }

  def "concurrent partial transport snapshots preserve both deltas"() {
    given:
    CountDownLatch start = new CountDownLatch(1)
    Thread statusWriter = new Thread({
      start.await()
      driver.recordTransportPlaybackSnapshot([transportState: 'PLAYING'])
    } as Runnable)
    Thread trackWriter = new Thread({
      start.await()
      driver.recordTransportPlaybackSnapshot([track: '7'])
    } as Runnable)
    statusWriter.start()
    trackWriter.start()

    when:
    start.countDown()
    statusWriter.join(2000L)
    trackWriter.join(2000L)
    Map snapshot = driver.getLastTransportPlaybackSnapshot()

    then:
    !statusWriter.isAlive()
    !trackWriter.isAlive()
    snapshot.transportState == 'PLAYING'
    snapshot.track == '7'
  }

  def "AVT transport source drives the audio source attributes through the recorded snapshot"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    String didl = '<DIDL-Lite xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">' +
      '<item><upnp:class>object.item.audioItem.linein.homeTheater</upnp:class></item></DIDL-Lite>'

    when:
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonos-htastream:RINCON_TEST:spdif"/>' +
      '<AVTransportURIMetaData val="' + StringEscapeUtils.escapeXml10(didl) + '"/>'))

    then: 'the source attributes travel to the app; only the input signal status is published locally'
    sent.any { Map event -> event.name == 'audioSource' && event.value == 'x-sonos-htastream:RINCON_TEST:spdif' }
    sent.any { Map event -> event.name == 'transportURI' && event.value == 'x-sonos-htastream:RINCON_TEST:spdif' }
    !driver.events.any { Map event -> event.name in ['audioSource', 'transportURI'] }
    driver.events.any { Map event -> event.name == 'audioSourceSignalStatus' }
    driver.getPlaybackSourceUri() == 'x-sonos-htastream:RINCON_TEST:spdif'
  }

  List<Map> captureParentAvtEvents() {
    List<Map> sent = []
    driver.metaClass.getParent = { -> new Expando(getCurrentVersion: { -> driver.SAC_RELEASE },
      putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence ->
      sent.addAll(events.collect { Map event -> new LinkedHashMap(event) })
    }) }
    return sent
  }

  def "AVT URI #sourceUri replaces #previousSource with #metadata metadata"() {
    given:
    String didlStart = '<DIDL-Lite xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">'
    String previousDidl = didlStart + '<item><upnp:class>object.item.audioItem.linein.' + previousClass +
      '</upnp:class></item></DIDL-Lite>'
    List<Map> sent = captureParentAvtEvents()
    driver.runtimeState.htControlTosLinkConnected = '1'
    driver.handleAvtNotification(avtBody('<AVTransportURI val="' + previousSource + '"/>' +
      '<AVTransportURIMetaData val="' + StringEscapeUtils.escapeXml10(previousDidl) + '"/>'))
    assert sent.any { Map event -> event.name == 'transportURI' && event.value == previousSource }
    assert driver.getPlaybackSourceUri() == previousSource
    assert driver.events.any { Map event -> event.name == 'audioSourceSignalStatus' && event.value == previousStatus }
    driver.events.clear()
    sent.clear()
    String didl = metadata == 'container' ? didlStart + '<container/></DIDL-Lite>' :
      (metadata == 'stale' ? previousDidl : '')
    String metadataXml = metadata == 'omitted' ? '' :
      '<AVTransportURIMetaData val="' + StringEscapeUtils.escapeXml10(didl) + '"/>'

    when:
    driver.handleAvtNotification(avtBody('<AVTransportURI val="' + sourceUri + '"/>' + metadataXml))

    then:
    sent.any { Map event -> event.name == 'audioSource' && event.value == sourceUri }
    sent.any { Map event -> event.name == 'transportURI' && event.value == sourceUri }
    driver.getPlaybackSourceUri() == sourceUri
    driver.events.any { Map event -> event.name == 'audioSourceSignalStatus' && event.value == 'not-ht' }

    where:
    previousSource                       | previousClass | previousStatus | metadata    | sourceUri
    'x-sonos-htastream:RINCON_TEST:spdif' | 'homeTheater' | 'signal'       | 'empty'     | 'x-rincon-queue:RINCON_TEST#0'
    'x-sonos-htastream:RINCON_TEST:spdif' | 'homeTheater' | 'signal'       | 'omitted'   | 'x-rincon-queue:RINCON_TEST#0'
    'x-sonos-vli:RINCON_TEST,airplay:'   | 'airplay'     | 'not-ht'       | 'container' | 'x-rincon-queue:RINCON_TEST#0'
    'x-sonos-htastream:RINCON_TEST:spdif' | 'homeTheater' | 'signal'       | 'empty'     | 'http://example.test/stream.mp3'
    'x-sonos-htastream:RINCON_TEST:spdif' | 'homeTheater' | 'signal'       | 'stale'     | 'x-rincon-mp3radio://example.test/live'
    'x-sonos-htastream:RINCON_TEST:spdif' | 'homeTheater' | 'signal'       | 'omitted'   | 'x-sonos-http:song.mp4'
    'x-sonos-vli:RINCON_TEST,airplay:'   | 'airplay'     | 'not-ht'       | 'container' | 'https://example.test/stream.mp3'
    'x-sonos-vli:RINCON_TEST,airplay:'   | 'airplay'     | 'not-ht'       | 'stale'     | 'x-sonos-http:song.mp4'
  }

  def "AVT alarm-running variables are handed to the parent separately from playback events"() {
    given:
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'

    when:
    driver.handleAvtNotification(avtBody('<AlarmRunning val="1"/><AlarmIDRunning val="42"/>' +
      '<AlarmLoggedStartTime val="2026-11-26T07:30:00Z"/>'))

    then:
    parentPlayerUpdates.size() == 1
    parentPlayerUpdates[0].service == 'AlarmRunning'
    parentPlayerUpdates[0].sourceDni == 'SONOS-TEST-DNI'
    parentPlayerUpdates[0].values == [AlarmRunning: '1', AlarmIDRunning: '42', AlarmLoggedStartTime: '2026-11-26T07:30:00Z']
  }

  def "AVT notifications without alarm variables send no alarm handoff"() {
    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/>'))

    then:
    !parentPlayerUpdates.any { Map update -> update.service == 'AlarmRunning' }
  }

  def "announcement capture reads the AVT-recorded transport snapshot"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><CurrentTrack val="2"/>' +
      '<AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/><AVTransportURIMetaData val=""/>'))

    expect:
    driver.getLastTransportPlaybackSnapshot().with { it.currentUri == 'x-rincon-queue:RINCON_TEST#0' && it.track == '2' }
  }

  def "coordinator relay appends favorite and playlist matches and rematch reuses the last match keys"() {
    given:
    seedUpnpFavorite('7', 'x-sonos-http:song%3a7.mp4?sid=204&flags=8232&sn=9')
    List<Map> received = []
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> received << events }) }

    when:
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [currentUri: 'x-sonos-http:song:7'], false)
    driver.sendAvtToParent([], [:], true)

    then:
    received.size() == 1
    received[0].find { Map event -> event.name == 'currentFavorite' }.value == 'Favorite #7 Favorite 7'
    received[0].find { Map event -> event.name == 'currentPlaylist' }.value == 'No playlist playing'

    when: 'a playlist then matches the same content, the rematch sends only that change'
    driver.getPlaylistsMap()['3'] = [id: '3', objectId: 'SQ:3', name: 'Playlist 3', upnpUri: 'x-sonos-http:song%3a7.mp4?sid=204&flags=8232&sn=9']
    driver.sendAvtToParent([], [:], true)

    then:
    received.size() == 2
    received[1]*.name == ['currentPlaylist', 'presetPlaylistIds']
    received[1].find { Map event -> event.name == 'presetPlaylistIds' }.value == '3'
    received[0].find { Map event -> event.name == 'presetFavoriteIds' }.value == '7'
  }

  def "a new transport URI without its own enqueued identifiers clears the previous favorite match"() {
    given:
    seedUpnpFavorite('7', 'x-sonos-http:song%3a7.mp4?sid=204&flags=8232&sn=9')
    List<Map> sent = captureParentAvtEvents()
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/>' +
      '<EnqueuedTransportURI val="x-sonos-http:song%3a7.mp4?sid=204&amp;flags=8232&amp;sn=9"/>'))
    assert sent.findAll { Map event -> event.name == 'presetFavoriteIds' }*.value.last() == '7'

    when: 'the user switches to line-in and Sonos reports only the new transport URI'
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon-stream:RINCON_LINEIN"/>'))

    then:
    sent.findAll { Map event -> event.name == 'presetFavoriteIds' }*.value.last() == ''
    sent.findAll { Map event -> event.name == 'currentFavorite' }*.value.last() == 'No favorite playing'
  }

  def "ZGT notification logs header values with SEQ 0"() {
    given:
    driver.settings.logLevel = 'diagnostic'
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'
    String zoneState = '<ZoneGroups><ZoneGroup ID="G1:1" Coordinator="RINCON_TEST">' +
      '<ZoneGroupMember UUID="RINCON_TEST" ZoneName="Test Speaker" Location="http://192.168.1.50:1400/xml/device_description.xml"/>' +
      '<ZoneGroupMember UUID="RINCON_B" ZoneName="Bedroom" Location="http://192.168.1.51:1400/xml/device_description.xml"/>' +
      '</ZoneGroup></ZoneGroups>'
    String escapedState = zoneState.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String body = '<propertyset><property><ZoneGroupState>' + escapedState + '</ZoneGroupState></property></propertyset>'
    String raw = 'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /zgt/test-token HTTP/1.1\r\n' +
      'X-SONOS-SERVICETYPE: ZoneGroupTopology\r\nSEQ: 0\r\nSID: uuid:zgt-test\r\n\r\n' + body
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'ZoneGroupTopology', 'SEQ': '0', 'SID': 'uuid:zgt-test', 'NT': 'upnp:event', 'NTS': 'upnp:propchange'], body: body]
    }

    when:
    driver.parse(raw)

    then:
    driver.logs.any { String entry -> entry.contains('UPnP NOTIFY header values') && entry.contains('SEQ=0') && entry.contains('SID=uuid:zgt-test') && entry.contains('X-SONOS-SERVICETYPE=ZoneGroupTopology') }
    driver.logs.any { String entry -> entry.contains('UPnP NOTIFY parsed') }
    driver.zgtMemberHostByPlayerId['RINCON_TEST'] == '192.168.1.50:1400'
    driver.zgtMemberHostByPlayerId['RINCON_B'] == '192.168.1.51:1400'
  }

  def "ZGT notification logs header values with SEQ greater than 0"() {
    given:
    driver.settings.logLevel = 'diagnostic'
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'
    String zoneState = '<ZoneGroups><ZoneGroup ID="G1:1" Coordinator="RINCON_TEST">' +
      '<ZoneGroupMember UUID="RINCON_TEST" ZoneName="Test Speaker"/></ZoneGroup></ZoneGroups>'
    String escapedState = zoneState.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String body = '<propertyset><property><ZoneGroupState>' + escapedState + '</ZoneGroupState></property></propertyset>'
    String raw = 'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /zgt/test-token HTTP/1.1\r\n' +
      'X-SONOS-SERVICETYPE: ZoneGroupTopology\r\nSEQ: 5\r\nSID: uuid:zgt-test\r\n\r\n' + body
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'ZoneGroupTopology', 'SEQ': '5', 'SID': 'uuid:zgt-test', 'NT': 'upnp:event', 'NTS': 'upnp:propchange'], body: body]
    }

    when:
    driver.parse(raw)

    then:
    driver.logs.any { String entry -> entry.contains('UPnP NOTIFY header values') && entry.contains('SEQ=5') && entry.contains('SID=uuid:zgt-test') }
  }

  def "AVT notification logs header values with SEQ 0"() {
    given:
    driver.settings.logLevel = 'diagnostic'
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'
    String body = '<propertyset><property><LastChange>&lt;Event&gt;&lt;InstanceID val="0"&gt;&lt;TransportState val="PLAYING"/&gt;&lt;/InstanceID&gt;&lt;/Event&gt;</LastChange></property></propertyset>'
    String raw = 'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /avt/test-token HTTP/1.1\r\n' +
      'X-SONOS-SERVICETYPE: AVTransport\r\nSEQ: 0\r\nSID: uuid:avt-test\r\n\r\n' + body
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'AVTransport', 'SEQ': '0', 'SID': 'uuid:avt-test', 'NT': 'upnp:event', 'NTS': 'upnp:propchange'], body: body]
    }

    when:
    driver.parse(raw)

    then:
    driver.logs.any { String entry -> entry.contains('UPnP NOTIFY header values') && entry.contains('SEQ=0') && entry.contains('SID=uuid:avt-test') && entry.contains('X-SONOS-SERVICETYPE=AVTransport') }
    driver.logs.any { String entry -> entry.contains('UPnP NOTIFY parsed') }
  }

  def "AVT parser preserves nested DIDL and ampersand entities"() {
    given:
    String didl = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">' +
      '<item><dc:title>Flowers &amp; Flags</dc:title><upnp:artist>Artist &amp; Co</upnp:artist>' +
      '<upnp:album>Album &amp; Friends</upnp:album><res protocolInfo="http-get:*:audio/mpeg:*">' +
      'http://media.example.test/song.mp3</res></item></DIDL-Lite>'
    String encodedMetadata = StringEscapeUtils.escapeXml10(didl)
    String body = avtBody('<TransportState val="PLAYING"/>' +
      '<CurrentTrackURI val="http://media.example.test/song.mp3?one=1&amp;two=2"/>' +
      '<CurrentTrackMetaData val="' + encodedMetadata + '"/>')

    when:
    Map avt = driver.parseAvt(body)
    Map<String, Object> values = avt.events.collectEntries { Map event -> [(event.name): event.value] }

    then:
    values.status == 'playing'
    avt.matchKeys.currentUri == 'http://media.example.test/song.mp3'
    values.currentTrackName == 'Flowers & Flags'
    values.currentArtistName == 'Artist & Co'
    values.currentAlbumName == 'Album & Friends'
  }

  def "AVT DIDL metadata lookup supports Sonos default and prefixed namespaces"() {
    given:
    String didl = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" ' +
      'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" ' +
      'xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">' +
      '<item><res>sonos:track</res><r:streamContent></r:streamContent>' +
      '<upnp:albumArtURI>/getaa?s=1&amp;u=track</upnp:albumArtURI>' +
      '<dc:title>Peepers On Crane Pond</dc:title><upnp:class>object.item.audioItem.musicTrack</upnp:class>' +
      '<dc:creator>Adirondack Environments</dc:creator><upnp:album>Peepers On Crane Pond</upnp:album>' +
      '</item></DIDL-Lite>'

    when:
    Map<String, Object> metadata = driver.parseAvtMetaData(didl)

    then:
    metadata.title == 'Peepers On Crane Pond'
    metadata.creator == 'Adirondack Environments'
    metadata.album == 'Peepers On Crane Pond'
    metadata.albumArtURI == '/getaa?s=1&u=track'
    metadata.class == 'object.item.audioItem.musicTrack'
  }

  def "AVT parser emits next track metadata from r-prefixed LastChange elements"() {
    given:
    String current = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item><dc:title>My Own Prison</dc:title><dc:creator>Creed</dc:creator><upnp:album>My Own Prison</upnp:album><upnp:albumArtURI>/current.jpg</upnp:albumArtURI></item></DIDL-Lite>'
    String next = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item><dc:title>Man in the Box</dc:title><dc:creator>Alice In Chains</dc:creator><upnp:album>Facelift</upnp:album><upnp:albumArtURI>/getaa?s=1&amp;u=next</upnp:albumArtURI></item></DIDL-Lite>'
    String fragment = '<r:NextTrackURI val="x-sonos-http:song%3a274953022.mp4?sid=204&amp;flags=73768"/>' +
      '<r:NextTrackMetaData val="' + StringEscapeUtils.escapeXml10(next) + '"/>' +
      '<CurrentTrackMetaData val="' + StringEscapeUtils.escapeXml10(current) + '"/>'
    String xml = '<propertyset><property><LastChange>' + StringEscapeUtils.escapeXml10(
      '<Event xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/"><InstanceID val="0">' + fragment +
      '</InstanceID></Event>') + '</LastChange></property></propertyset>'

    when:
    List<Map> events = driver.parseAvt(xml).events

    then:
    events.find { Map event -> event.name == 'nextTrackName' }?.value == 'Man in the Box'
    events.find { Map event -> event.name == 'nextArtistName' }?.value == 'Alice In Chains'
    events.find { Map event -> event.name == 'nextAlbumName' }?.value == 'Facelift'
    events.find { Map event -> event.name == 'nextTrackAlbumArtURI' }?.value == 'http://192.168.1.50:1400/getaa?s=1&u=next'
  }

  def "AVTransport streamInfo reports the Sonos audio input format label"() {
    given:
    String xml = '<propertyset><property><LastChange>' + StringEscapeUtils.escapeXml10(
      '<Event xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/"><InstanceID val="0"><r:streamInfo>84934714</r:streamInfo></InstanceID></Event>') +
      '</LastChange></property></propertyset>'

    when:
    List<Map> events = driver.parseAvt(xml).events

    then:
    events.find { Map event -> event.name == 'audioInputFormat' }?.value == 'Dolby Digital Plus 5.1'
    driver.formatSonosAudioInput('33554490') == 'Dolby Digital Plus 2.0'
    driver.formatSonosAudioInput('84934713') == 'Dolby Digital 5.1'
    driver.formatSonosAudioInput('63') == 'Dolby Atmos (MAT 2.0)'
    driver.formatSonosAudioInput('123456') == '123456'
  }

  def "AVTransport reads audio input format from CurrentTrackMetaData DIDL"() {
    given:
    String didl = '<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/"><item id="-1" parentID="0"><r:streamInfo>33554490</r:streamInfo></item></DIDL-Lite>'
    String innerEvent = '<Event xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/"><InstanceID val="0"><r:CurrentTrackMetaData val="' + StringEscapeUtils.escapeXml10(didl) + '"/></InstanceID></Event>'
    String xml = '<propertyset><property><LastChange>' + StringEscapeUtils.escapeXml10(innerEvent) + '</LastChange></property></propertyset>'

    when:
    List<Map> events = driver.parseAvt(xml).events

    then:
    events.find { Map event -> event.name == 'audioInputFormat' }?.value == 'Dolby Digital Plus 2.0'
  }

  def "AVT explicitly clears next-track fields when NextTrackMetaData is empty"() {
    given:
    String fragment = '<r:NextTrackMetaData val=""/>'
    String xml = '<propertyset><property><LastChange>' + StringEscapeUtils.escapeXml10(
      '<Event xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/"><InstanceID val="0">' + fragment +
      '</InstanceID></Event>') + '</LastChange></property></propertyset>'

    when:
    List<Map> events = driver.parseAvt(xml).events

    then:
    events.find { Map event -> event.name == 'nextTrackName' }?.value == 'Not Available'
    events.find { Map event -> event.name == 'nextArtistName' }?.value == 'Not Available'
    events.find { Map event -> event.name == 'nextAlbumName' }?.value == 'Not Available'
    events.find { Map event -> event.name == 'nextTrackAlbumArtURI' }?.value == 'Not Available'
  }

  def "bounded XML lookups match namespace-prefixed sleep timer and queue fields"() {
    given:
    String didlXml = '<DIDL-Lite xmlns:dc="urn:dc"><item id="Q:0/1"><dc:title>Queue Title</dc:title>' +
      '<res protocolInfo="http-get:*:audio/mpeg:*">http://media.test/q</res></item></DIDL-Lite>'
    GPathResult sleepXml = new XmlSlurper().parseText(
      '<s:Envelope xmlns:s="urn:soap"><s:Body><u:Response xmlns:u="urn:sonos"><RemainingSleepTimerDuration>00:04:00</RemainingSleepTimerDuration>' +
      '<CurrentSleepTimerGeneration>12</CurrentSleepTimerGeneration></u:Response></s:Body></s:Envelope>')
    GPathResult queueXml = new XmlSlurper().parseText(
      '<s:Envelope xmlns:s="urn:soap"><s:Body><u:BrowseResponse xmlns:u="urn:content"><NumberReturned>1</NumberReturned>' +
      '<Result>' + StringEscapeUtils.escapeXml10(didlXml) + '</Result>' +
      '<UpdateID>27</UpdateID></u:BrowseResponse></s:Body></s:Envelope>')
    GPathResult browseResponse = driver.findDirectXmlChild(driver.findDirectXmlChild(queueXml, 'Body'), 'BrowseResponse')
    GPathResult didl = new XmlSlurper().parseText(driver.findQueueXmlText(browseResponse, 'Result'))
    GPathResult item = driver.findDirectXmlChild(didl, 'item')

    expect:
    driver.findSleepTimerXmlText(sleepXml, 'RemainingSleepTimerDuration') == '00:04:00'
    driver.findSleepTimerXmlText(sleepXml, 'CurrentSleepTimerGeneration') == '12'
    driver.findSoapBodyField(queueXml, 'UpdateID') == '27'
    driver.findQueueXmlText(item, 'title') == 'Queue Title'
    item['res']['@protocolInfo'].toString() == 'http-get:*:audio/mpeg:*'
  }

  def "base SOAP builder escapes control values"() {
    when:
    String body = driver.getBaseControlXML(driver.AVTransport, 'SetAVTransportURI', [CurrentURI: 'x?a=1&b=<two>'])

    then:
    body.contains('<CurrentURI>x?a=1&amp;b=&lt;two&gt;</CurrentURI>')
  }

  def "ZGT packet without service type header is not applied"() {
    given:
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'
    String zoneState = '<ZoneGroups><ZoneGroup ID="G1:1" Coordinator="RINCON_TEST">' +
      '<ZoneGroupMember UUID="RINCON_TEST" ZoneName="Test Speaker"/></ZoneGroup></ZoneGroups>'
    String escapedState = zoneState.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String body = '<propertyset><property><ZoneGroupState>' + escapedState + '</ZoneGroupState></property></propertyset>'
    String raw = 'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /zgt/test-token HTTP/1.1\r\nSEQ: 3\r\nSID: uuid:zgt-legacy\r\n\r\n' + body
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['SEQ': '3', 'SID': 'uuid:zgt-legacy', 'NOTIFY /zgt/test-token HTTP/1.1': ''], body: body]
    }

    when:
    driver.parse(raw)

    then:
    !driver.logs.any { String entry -> entry.contains('UPnP NOTIFY header values') }
    !parentPlayerUpdates.any { Map item -> item.kind == 'zgtTopology' }
    driver.logs.any { String entry -> entry.contains('Could not determine service type') || entry.contains('unrecognized service type') }
  }

  def "AVT packet without service type header is not applied"() {
    given:
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'
    String body = '<propertyset><property><LastChange>&lt;Event&gt;&lt;InstanceID val="0"&gt;&lt;TransportState val="PLAYING"/&gt;&lt;/InstanceID&gt;&lt;/Event&gt;</LastChange></property></propertyset>'
    String raw = 'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /avt/test-token HTTP/1.1\r\nSEQ: 3\r\nSID: uuid:avt-legacy\r\n\r\n' + body
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['SEQ': '3', 'SID': 'uuid:avt-legacy', 'NOTIFY /avt/test-token HTTP/1.1': ''], body: body]
    }

    when:
    driver.parse(raw)

    then:
    !driver.logs.any { String entry -> entry.contains('UPnP NOTIFY header values') }
    !parentPlayerUpdates.any { Map item -> item.kind == 'avtEvents' }
    driver.logs.any { String entry -> entry.contains('Could not determine service type') || entry.contains('unrecognized service type') }
  }

  def "battery fields come from a member's MoreInfo and only battery members reach the live ZGT payload"() {
    given:
    String zoneState = '<ZoneGroups><ZoneGroup ID="RINCON_A:1" Coordinator="RINCON_A">' +
      '<ZoneGroupMember UUID="RINCON_B" ZoneName="Kitchen" MoreInfo="BattTmp:23,BattPct:80,BattChg:NOT_CHARGING"/>' +
      '<ZoneGroupMember UUID="RINCON_A" ZoneName="Living Room" MoreInfo="RawBattPct:4"/>' +
      '</ZoneGroup></ZoneGroups>'
    String escapedState = zoneState.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String xml = '<propertyset><property><ZoneGroupName>Downstairs</ZoneGroupName><ZoneGroupState>' +
      escapedState + '</ZoneGroupState></property></propertyset>'
    driver.metaClass.getId = { -> 'RINCON_A' }

    expect:
    driver.parseBatteryMoreInfo('BattTmp:23,BattPct:80,BattChg:NOT_CHARGING') == [BattTmp: '23', BattPct: '80', BattChg: 'NOT_CHARGING']
    driver.parseBatteryMoreInfo('BattPct:55') == [BattPct: '55']
    driver.parseBatteryMoreInfo('') == [:]
    driver.parseBatteryMoreInfo(null) == [:]

    when:
    Map payload = driver.zgtParse(xml)

    then:
    payload.batteryByRincon == ['RINCON_B': [BattTmp: '23', BattPct: '80', BattChg: 'NOT_CHARGING']]
  }

  def "player reads app-published coordinator role without deriving it from topology IDs"() {
    given:
    driver.device.dataValues.id = 'RINCON_TEST'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_TEST'

    when:
    driver.device.currentValues.isGroupCoordinator = 'off'

    then:
    !driver.getIsGroupCoordinator()

    when:
    driver.device.currentValues.isGroupCoordinator = 'on'

    then:
    driver.getIsGroupCoordinator()
  }

  def "player driver has no topology attribute setters or coordinator change marker"() {
    given:
    String source = new File('../Drivers/Component/SonosAdvPlayer.groovy').text

    expect:
    !source.contains('coordinatorStatusChanged')
    !source.contains('void setGroupCoordinatorId(')
    !source.contains('void setGroupPlayerIds(')
    !source.contains('void setGroupId(')
    !source.contains('void setIsGroupCoordinator(')
    !source.contains("device.sendEvent(name: 'groupCoordinatorId'")
    !source.contains("device.sendEvent(name: 'groupPlayerIds'")
    !source.contains("device.sendEvent(name: 'groupMemberCount'")
  }

  def "obsolete local publication queue and lastUpdated machinery are absent"() {
    given:
    String source = new File('../Drivers/Component/SonosAdvPlayer.groovy').text
    String appSource = new File('../Apps/SonosAdvancedApp.groovy').text

    expect:
    !source.contains('pendingLocalDeviceEvents')
    !source.contains('lastLocalDeviceEvents')
    !source.contains('queuePlayerAttributeUpdate')
    !source.contains('shouldQueuePlayerAttributeUpdate')
    !source.contains('lastUpdated')
    !source.contains('pendingComponentChildEvents')
    !source.contains('lastComponentChildEvents')
    !source.contains('drainComponentChildEvents')
    !source.contains('queueComponentChildEvent')
    !source.contains('lastPlaybackState')
    !source.contains('getTransportStatus')
    !source.contains('favoriteRetryState')
    !source.contains('checkFavoritePlaybackAndRetry')
    !source.contains('evaluateFavoritePlaybackAndRetry')
    !source.contains('playlistRetryState')
    !source.contains('checkPlaylistPlaybackAndRetry')
    !source.contains('evaluatePlaylistPlaybackAndRetry')
    !appSource.contains('pollLastUpdatedHealth')
    !appSource.contains('lastUpdated')
  }

  def "live ZGT payload includes every household group for the app ZGT source"() {
    given:
    String zoneState = '<ZoneGroupState><ZoneGroups>' +
      '<ZoneGroup ID="G1" Coordinator="RINCON_A">' +
      '<ZoneGroupMember UUID="RINCON_A" ZoneName="Living Room"/>' +
      '<ZoneGroupMember UUID="RINCON_B" ZoneName="Kitchen"/>' +
      '</ZoneGroup>' +
      '<ZoneGroup ID="G2" Coordinator="RINCON_C" ZoneGroupName="Office">' +
      '<ZoneGroupMember UUID="RINCON_C" ZoneName="Office"/>' +
      '</ZoneGroup>' +
      '<ZoneGroup ID="G3" Coordinator="RINCON_D">' +
      '<ZoneGroupMember UUID="RINCON_D" ZoneName="Bedroom"/>' +
      '</ZoneGroup>' +
      '</ZoneGroups></ZoneGroupState>'
    String escapedState = zoneState.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String xml = '<propertyset><property><ZoneGroupName>Downstairs</ZoneGroupName><ZoneGroupState>' +
      escapedState + '</ZoneGroupState></property></propertyset>'
    driver.metaClass.getId = { -> 'RINCON_B' }

    when:
    Map payload = driver.zgtParse(xml)

    then:
    payload.followersByCoordinator == ['RINCON_A': ['RINCON_B'], 'RINCON_C': [], 'RINCON_D': []]
    payload.groupNamesById == ['G1': 'Downstairs', 'G2': 'Office', 'G3': 'Bedroom']
  }

  def "household ZGT reporter name is not reused for other groups"() {
    given:
    String zoneState = '<ZoneGroups>' +
      '<ZoneGroup ID="G-CORA" Coordinator="RINCON_CORA">' +
      '<ZoneGroupMember UUID="RINCON_CORA" ZoneName="Cora’s Room"/>' +
      '</ZoneGroup>' +
      '<ZoneGroup ID="G-ARC" Coordinator="RINCON_ARC">' +
      '<ZoneGroupMember UUID="RINCON_ARC" ZoneName="Arc"/>' +
      '</ZoneGroup>' +
      '<ZoneGroup ID="G-KITCHEN" Coordinator="RINCON_KITCHEN">' +
      '<ZoneGroupMember UUID="RINCON_KITCHEN" ZoneName="Kitchen"/>' +
      '</ZoneGroup>' +
      '</ZoneGroups>'
    String escapedState = zoneState.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String xml = '<propertyset><property><ZoneGroupName>Cora’s Room</ZoneGroupName><ZoneGroupState>' +
      escapedState + '</ZoneGroupState></property></propertyset>'

    when:
    driver.metaClass.getId = { -> 'RINCON_CORA' }
    Map payload = driver.zgtParse(xml)

    then:
    payload.groupNamesById == ['G-CORA': 'Cora’s Room', 'G-ARC': 'Arc', 'G-KITCHEN': 'Kitchen']
  }

  def "live ZGT payload names only the reporting player's group with the notification group name"() {
    given:
    String zoneState = '<ZoneGroups>' +
      '<ZoneGroup ID="RINCON_KIDS:1" Coordinator="RINCON_KIDS">' +
      '<ZoneGroupMember UUID="RINCON_KIDS" ZoneName="Kids Room"/>' +
      '</ZoneGroup>' +
      '<ZoneGroup ID="RINCON_KITCHEN:2" Coordinator="RINCON_KITCHEN">' +
      '<ZoneGroupMember UUID="RINCON_KITCHEN" ZoneName="Kitchen"/>' +
      '<ZoneGroupMember UUID="RINCON_CORA" ZoneName="Cora"/>' +
      '</ZoneGroup>' +
      '</ZoneGroups>'
    String escapedState = zoneState.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String xml = '<propertyset><property><ZoneGroupName>Kids Room</ZoneGroupName><ZoneGroupState>' +
      escapedState + '</ZoneGroupState></property></propertyset>'
    driver.metaClass.getId = { -> 'RINCON_KIDS' }

    when:
    Map payload = driver.zgtParse(xml)

    then:
    payload.groupNamesById == ['RINCON_KIDS:1': 'Kids Room', 'RINCON_KITCHEN:2': 'Kitchen']
    payload.followersByCoordinator == ['RINCON_KIDS': [], 'RINCON_KITCHEN': ['RINCON_CORA']]
    payload.groupIdsByCoordinator == ['RINCON_KIDS': 'RINCON_KIDS:1', 'RINCON_KITCHEN': 'RINCON_KITCHEN:2']
  }

  def "the live ZGT payload pairs each coordinator with a group ID that names another player"() {
    given: 'Sonos kept the group ID after the coordinator changed'
    String zoneState = '<ZoneGroups>' +
      '<ZoneGroup ID="RINCON_ARC:2727180043" Coordinator="RINCON_KIDS">' +
      '<ZoneGroupMember UUID="RINCON_KIDS" ZoneName="Kids Room"/>' +
      '</ZoneGroup>' +
      '<ZoneGroup ID="RINCON_ARC:2727180045" Coordinator="RINCON_ARC">' +
      '<ZoneGroupMember UUID="RINCON_ARC" ZoneName="Arc"/>' +
      '</ZoneGroup>' +
      '</ZoneGroups>'
    String escapedState = zoneState.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String xml = '<propertyset><property><ZoneGroupState>' + escapedState + '</ZoneGroupState></property></propertyset>'

    when:
    Map payload = driver.zgtParse(xml)

    then:
    payload.groupIdsByCoordinator == ['RINCON_KIDS': 'RINCON_ARC:2727180043', 'RINCON_ARC': 'RINCON_ARC:2727180045']
  }

  def "ZGT notification with unrelated service properties relays parsed topology"() {
    given:
    String zoneState = '<ZoneGroups><ZoneGroup ID="G1" Coordinator="RINCON_TEST">' +
      '<ZoneGroupMember UUID="RINCON_TEST" ZoneName="Test Speaker"/>' +
      '</ZoneGroup></ZoneGroups>'
    String escapedState = zoneState.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace('"', '&quot;')
    String body = '<propertyset><property><ThirdPartyMediaServersX>1</ThirdPartyMediaServersX></property>' +
      '<property><AvailableSoftwareUpdate>0</AvailableSoftwareUpdate></property>' +
      '<property><ZoneGroupName>Household</ZoneGroupName><ZoneGroupState>' + escapedState +
      '</ZoneGroupState></property></propertyset>'
    String raw = 'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /zgt/test-token HTTP/1.1\r\n' +
      'X-SONOS-SERVICETYPE: ZoneGroupTopology\r\n' +
      'SID: uuid:test-zgt\r\n' +
      'Content-Length: ' + body.getBytes('UTF-8').length + '\r\n\r\n' + body
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'ZoneGroupTopology'], body: body]
    }

    when:
    driver.parse(raw)

    then:
    parentPlayerUpdates.size() == 1
    parentPlayerUpdates[0].payload.epoch == driver.DRIVER_EPOCH
    parentPlayerUpdates[0].payload.sequence == 1L
    parentPlayerUpdates[0].payload.sourceDni == driver.device.deviceNetworkId
    parentPlayerUpdates[0].payload.groupNamesById['G1'] == 'Household'
    parentPlayerUpdates[0].kind == 'zgtPayload'
    parentPlayerUpdates[0].payload.followersByCoordinator.RINCON_TEST == []
  }

  def "a failover election result still activates its owner subscriptions"() {
    given:
    List<String> zgtCalls = []
    List<String> grcCalls = []
    driver.device.dataValues.hasBattery = 'false'
    driver.metaClass.subscribeToZgtEvents = { -> zgtCalls << 'subscribe' }
    driver.metaClass.subscribeToMrGrcEvents = { -> grcCalls << 'subscribe' }

    when:
    driver.initialize()
    driver.runtimeState[driver.ZGT_ELIGIBLE_RUNTIME_KEY] = true
    driver.zgtElectionResult('proceed', 1L)

    then:
    zgtCalls == ['subscribe']
    grcCalls == ['subscribe']
    !rawRequests.any { String request -> request.contains('GroupRenderingControl') }
    !driver.device.dataValues.containsKey('isZgtSubscriber')
    !driver.device.dataValues.containsKey('zgtLeaderGeneration')
  }

  def "battery-powered or unknown devices do not subscribe to ZGT"() {
    given:
    List<String> zgtCalls = []
    List<String> readinessRequests = []
    driver.device.dataValues.hasBattery = batteryValue
    driver.metaClass.subscribeToZgtEvents = { -> zgtCalls << 'subscribe' }
    driver.metaClass.subscribeToMrGrcEvents = { -> }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload ->
      readinessRequests << payload.action
      true
    }) }

    when:
    driver.initialize()

    then:
    zgtCalls.isEmpty()
    readinessRequests == (batteryValue == 'true' ? ['requestZgtElection'] : [])

    where:
    batteryValue << ['true', null]
  }

  def "player updated sends the complete app preference snapshot to the parent"() {
    given:
    driver.metaClass.handleSettingsUpdate = { -> }
    driver.settings.putAll([
      disableAlbumArtEvents: false,
      disableArtistAlbumTrackEvents: true,
      disableTrackDataEvents: false,
      enableTrackPositionUpdates: true,
      includeTrackDataMetaData: true,
      chimeBeforeHighPriorityTTS: true,
      chimeBeforeStandardPriorityTTS: false,
      ttsBoostAmount: 15
    ])

    when:
    driver.updated()

    then:
    !driver.scheduled.any { List job -> job[1] == 'publishPlayerPreferenceSnapshot' }
    parentPlayerUpdates.size() == 1
    parentPlayerUpdates[0].kind == 'playerPreferences'
    parentPlayerUpdates[0].payload.deviceDni == 'SONOS-TEST-DNI'
    parentPlayerUpdates[0].payload.preferences == [
      disableAlbumArtEvents: false,
      disableArtistAlbumTrackEvents: true,
      disableTrackDataEvents: false,
      enableTrackPositionUpdates: true,
      includeTrackDataMetaData: true,
      chimeBeforeHighPriorityTTS: true,
      chimeBeforeStandardPriorityTTS: false,
      ttsBoostAmount: 15,
      enableAirPlayUnmuteVolumeFix: true
    ]
  }

  def "parent app requests go straight to the parent, each with its own id, epoch and increasing sequence"() {
    given:
    List<Map> received = []
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload -> received << payload; true }) }

    when:
    driver.sendParentAppRequest('enqueueAudioClip', [uri: 'a'])
    driver.sendParentAppRequest('enqueueAudioClip', [uri: 'b'])

    then: 'delivered inline in order, with nothing scheduled'
    received*.args*.uri == ['a', 'b']
    received*.requestId.unique().size() == 2
    received*.epoch.unique() == [driver.DRIVER_EPOCH]
    received*.sequence == [1L, 2L]
    driver.scheduled.isEmpty()
  }

  def "a failing parent call is logged and reported as not sent"() {
    given:
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload -> throw new IllegalStateException('boom') }) }

    expect:
    !driver.sendParentAppRequest('enqueueAudioClip', [uri: 'a'])
  }

  def "the app-mediated ZGT phase starts owner subscriptions without first-come election"() {
    given:
    List<String> zgtCalls = []
    List<String> alarmCalls = []
    driver.device.dataValues.hasBattery = 'false'
    driver.runtimeState[driver.LOCAL_PREP_RUNTIME_KEY] = true
    driver.metaClass.subscribeToZgtEvents = { String token, String phase -> zgtCalls << phase }
    driver.metaClass.subscribeToAlarmClockEvents = { String token, String phase -> alarmCalls << phase }

    when:
    driver.startupSubscribeZgt('owner-token')

    then:
    driver.isCatalogRefreshOwner()
    zgtCalls == ['zgt']
    alarmCalls == ['zgt']
    driver.startupBusy()
    !driver.scheduled.any { List job -> job[1] in ['sendZgtElectionRequest', 'scheduleZgtElectionRequest'] }
  }

  def "follower remains subscribed to GRC when another player wins the ZGT election"() {
    given:
    List<String> zgtCalls = []
    List<String> grcCalls = []
    driver.device.dataValues.hasBattery = 'false'
    driver.metaClass.subscribeToZgtEvents = { -> zgtCalls << 'subscribe' }
    driver.metaClass.subscribeToMrGrcEvents = { -> grcCalls << 'subscribe' }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload -> true }) }

    when:
    driver.initialize()
    driver.zgtElectionResult('wait', 1L)

    then:
    zgtCalls.isEmpty()
    grcCalls == ['subscribe']
  }

  def "ZGT election winner subscribes to ZGT and AlarmClock while non-winners subscribe to neither"() {
    given:
    List<String> calls = []
    driver.device.dataValues.hasBattery = 'false'
    driver.metaClass.subscribeToZgtEvents = { -> calls << 'zgt' }
    driver.metaClass.subscribeToAlarmClockEvents = { -> calls << 'alarmClock' }
    driver.metaClass.subscribeToMrGrcEvents = { -> }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload -> true }) }

    when:
    driver.initialize()
    driver.runtimeState[driver.ZGT_ELIGIBLE_RUNTIME_KEY] = true
    driver.zgtElectionResult(election, 1L)

    then:
    calls == expected

    where:
    election  | expected
    'proceed' | ['zgt', 'alarmClock']
    'wait'    | []
  }

  def "AlarmClock subscription queues a SUBSCRIBE with its own SID key and renewal"() {
    given: 'the election winner owns the AlarmClock subscription'
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true

    when:
    driver.subscribeToAlarmClockEvents()

    then:
    rawRequests[0].startsWith('SUBSCRIBE /AlarmClock/Event HTTP/1.1\r\n')
    rawRequests[0].contains("CALLBACK: <http://192.168.1.4:39501/alarmclock/${driver.getPendingSubscribeTokens().get('alarmClock')}>")
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.sidKey == 'alarmClock'

    when:
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:alarm-clock\r\nTIMEOUT: Second-1800\r\n\r\n')

    then:
    driver.getSid('alarmClock') == 'uuid:alarm-clock'
    driver.subValid('alarmClock')
    driver.scheduled.any { List row -> row[1] == 'resubscribeToAlarmClockEvents' }
    driver.device.dataValues.alarmClock == 'uuid:alarm-clock'
    driver.device.dataValues['alarmClock-expires'] != null

    when:
    rawRequests.clear()
    driver.subscribeToAlarmClockEvents()

    then:
    rawRequests.isEmpty()
  }

  def "AlarmClock subscribe failure retries through its own retry callback"() {
    given: 'the election winner owns the AlarmClock subscription'
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true

    when:
    driver.subscribeToAlarmClockEvents()
    rawConnections[0].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')

    then:
    driver.scheduled.any { List row -> row[1] == 'retryUpnpAlarmClock' }

    when:
    rawRequests.clear()
    Map retryData = driver.scheduled.find { List row -> row[1] == 'retryUpnpAlarmClock' }[2].data as Map
    driver.retryUpnpAlarmClock(retryData)

    then:
    rawRequests[0].startsWith('SUBSCRIBE /AlarmClock/Event HTTP/1.1')
  }

  def "initialization cleanup unsubscribes and clears the AlarmClock SID"() {
    given:
    driver.setSid('alarmClock', 'uuid:alarm-clock')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-alarmClock', Instant.now().getEpochSecond() + 1800L)

    when:
    driver.clearPlayerSubscriptionsForInitialization()

    then:
    driver.getSid('alarmClock') == null
    driver.getSubscriptionExpiry('alarmClock') == null
    rawRequests.any { String request -> request.startsWith('UNSUBSCRIBE /AlarmClock/Event HTTP/1.1') }
  }

  def "AlarmClock notification parses documented fields with namespace prefixes and sends them to the parent"() {
    given:
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'
    String body = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">' +
      '<e:property><AlarmListVersion>RINCON_TEST:42</AlarmListVersion></e:property>' +
      '<e:property><x:TimeZone xmlns:x="urn:test">01000a</x:TimeZone></e:property>' +
      '<e:property><Unrelated>ignored</Unrelated></e:property></e:propertyset>'
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'AlarmClock', 'SEQ': '0', 'SID': 'uuid:alarm-clock'], body: body]
    }

    when:
    driver.parse('mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /alarmclock/test-token HTTP/1.1\r\n\r\n' + body)

    then:
    parentPlayerUpdates.size() == 1
    parentPlayerUpdates[0].service == 'AlarmClock'
    parentPlayerUpdates[0].sourceDni == 'SONOS-TEST-DNI'
    parentPlayerUpdates[0].values == [AlarmListVersion: 'RINCON_TEST:42', TimeZone: '01000a']
  }

  def "AlarmClock parsing tolerates partial and malformed payloads"() {
    expect:
    driver.parseAlarmClockPayload('<propertyset><property><TimeServer>time.example</TimeServer></property></propertyset>') ==
      [TimeServer: 'time.example']
    driver.parseAlarmClockPayload('<propertyset><property><Other>1</Other></property></propertyset>').isEmpty()
    driver.parseAlarmClockPayload('<propertyset><property><TimeZone>broken').isEmpty()
    driver.parseAlarmClockPayload('not xml').isEmpty()
    driver.parseAlarmClockPayload(null).isEmpty()
  }

  def "group topology is queried through ZoneGroupTopology UPnP"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    String zones = '<ZoneGroups><ZoneGroup ID="GROUP-TEST" Coordinator="RINCON_TEST"><ZoneGroupMember UUID="RINCON_TEST" ZoneName="Test" Location="http://192.168.1.50:1400/xml/device_description.xml"/><ZoneGroupMember UUID="RINCON_B" ZoneName="Bedroom" Location="http://192.168.1.51:1400/xml/device_description.xml"/></ZoneGroup></ZoneGroups>'

    when:
    driver.playerGetGroupsFull()
    Map request = driver.asyncCalls.last()
    String soap = '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetZoneGroupStateResponse xmlns:u="urn:schemas-upnp-org:service:ZoneGroupTopology:1"><ZoneGroupState>' +
      StringEscapeUtils.escapeXml10(zones) + '</ZoneGroupState></u:GetZoneGroupStateResponse></s:Body></s:Envelope>'
    driver.zoneGroupTopologySoapCallback(new hubitat.scheduling.AsyncResponse(status: 200, data: soap), request.data)

    then:
    request.params.headers.SOAPAction == 'urn:schemas-upnp-org:service:ZoneGroupTopology:1#GetZoneGroupState'
    request.data.requestedAt instanceof Number
    Map relay = parentPlayerUpdates.find { Map item -> item.kind == 'zgtPayload' }.payload
    relay.followersByCoordinator['RINCON_TEST'] == ['RINCON_B']
    relay.groupNamesById['GROUP-TEST'] == 'Test'
    relay.requested == true
    relay.requestedAt == request.data.requestedAt
    driver.zgtMemberHostByPlayerId['RINCON_B'] == '192.168.1.51:1400'
  }

  def "group membership retries after refreshing topology when a sibling host is not cached"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_TEST'
    driver.device.dataValues.id = 'RINCON_TEST'
    driver.zgtMemberHostByPlayerId.clear()
    List<Map> results = []
    driver.metaClass.getParent = { -> new Expando(playerGroupRequestResult: { Map result -> results << result }) }

    when:
    driver.playerModifyGroupMembers(['RINCON_B'], [])

    then:
    results*.playerId == ['RINCON_B']
    results[0].error.contains('has not reported an address')
    driver.asyncCalls.any { Map call -> call.params.headers.SOAPAction.endsWith('#GetZoneGroupState') }
    driver.scheduled.any { List job -> job[1] == 'retryGroupMemberTopologyMutation' &&
      job[2].data.playerIdsToAdd == ['RINCON_B'] && job[2].data.retryAttempt == 1 }
  }

  def "group creation adds members with UPnP SetAVTransportURI"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.groupPlayerIds = 'RINCON_TEST'
    seedGroupTopology('RINCON_TEST', [RINCON_TEST: '192.168.1.50', RINCON_B: '192.168.1.51'])

    when:
    driver.playerCreateGroupRequest(JsonOutput.toJson([args: [['RINCON_TEST', 'RINCON_B'], null]]))

    then:
    driver.asyncCalls.size() == 1
    driver.asyncCalls[0].params.uri == 'http://192.168.1.51:1400/MediaRenderer/AVTransport/Control'
    driver.asyncCalls[0].params.headers.SOAPAction.endsWith('#SetAVTransportURI')
    driver.asyncCalls[0].params.body.contains('<CurrentURI>x-rincon:RINCON_TEST</CurrentURI>')
  }

  def "the parent is told whether a speaker accepted a grouping request (HTTP #status)"() {
    given:
    List<Map> results = []
    driver.metaClass.getParent = { -> new Expando(playerGroupRequestResult: { Map result -> results << result }) }

    when:
    driver.groupControlSoapCallback(new AsyncResponse(status: status), [operation: 'detachMember', playerId: 'RINCON_B'])

    then:
    results.size() == 1
    results[0].playerId == 'RINCON_B'
    accepted ? results[0].error == null : results[0].error.contains('HTTP 408')

    where:
    status || accepted
    200    || true
    408    || false
  }

  def "group removal makes a follower a standalone coordinator over UPnP"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.groupPlayerIds = 'RINCON_TEST,RINCON_B'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_TEST'
    seedGroupTopology('RINCON_TEST', [RINCON_TEST: '192.168.1.50', RINCON_B: '192.168.1.51'])

    when:
    driver.playerModifyGroupMembers([], ['RINCON_B'])

    then:
    driver.asyncCalls.size() == 1
    driver.asyncCalls[0].params.uri == 'http://192.168.1.51:1400/MediaRenderer/AVTransport/Control'
    driver.asyncCalls[0].params.headers.SOAPAction.endsWith('#BecomeCoordinatorOfStandaloneGroup')
  }

  def "a coordinator removed in favour of an outside player delegates without rejoining"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.dataValues.id = 'RINCON_TEST'
    driver.device.currentValues.groupPlayerIds = 'RINCON_TEST,RINCON_B'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_TEST'
    seedGroupTopology('RINCON_TEST', [RINCON_TEST: '192.168.1.50', RINCON_B: '192.168.1.51'])

    when:
    driver.playerModifyGroupMembersRequest(JsonOutput.toJson([args: [[], ['RINCON_TEST'], [
      RINCON_TEST: [coordinatorId: 'RINCON_TEST', memberIds: ['RINCON_TEST']],
      RINCON_B: [coordinatorId: 'RINCON_B', memberIds: ['RINCON_B']]
    ]]]))

    then:
    driver.asyncCalls.size() == 1
    driver.asyncCalls[0].params.headers.SOAPAction.endsWith('#DelegateGroupCoordinationTo')
    driver.asyncCalls[0].params.body.contains('<NewCoordinator>RINCON_B</NewCoordinator>')
    driver.asyncCalls[0].params.body =~ '<RejoinGroup>(false|0)</RejoinGroup>'
  }

  def "groups websocket messages are ignored because topology arrives over UPnP"() {
    given:
    driver.device.currentValues.groupCoordinatorId = 'RINCON_OLD_COORD'
    driver.device.currentValues.isGrouped = 'on'
    String message = JsonOutput.toJson([
      [namespace: 'groups', name: 'groups', type: 'groups'],
      [groups: [[id: 'RINCON_TEST:100', coordinatorId: 'RINCON_TEST',
        playerIds: ['RINCON_TEST'], name: 'Test Player']], players: []]
    ])

    when:
    driver.processWebsocketMessage(message)

    then:
    driver.device.currentValues.groupCoordinatorId == 'RINCON_OLD_COORD'
    driver.device.currentValues.isGrouped == 'on'
    !playerStateMessages().any { Map event -> event.kind == 'topology' }
    driver.device.events.every { Map event -> event.name != 'groupCoordinatorId' }
  }

  def "groups websocket messages do not update topology state"() {
    given:
    driver.device.dataValues.id = 'RINCON_ARC'
    driver.device.currentValues.groupId = 'GROUP_ARC'
    driver.device.currentValues.groupCoordinatorId = 'RINCON_ARC'
    driver.device.currentValues.groupPlayerIds = 'RINCON_ARC'
    String message = JsonOutput.toJson([
      [type: 'groups', name: 'groups'],
      [groups: [[id: 'GROUP_ARC', name: 'Arc', coordinatorId: 'RINCON_ARC',
        playerIds: ['RINCON_ARC', 'RINCON_B']]],
       players: [[id: 'RINCON_ARC', name: 'Arc'], [id: 'RINCON_B', name: 'Bedroom']]]
    ])

    when:
    driver.processWebsocketMessage(message)

    then:
    driver.device.currentValues.groupPlayerIds == 'RINCON_ARC'
    !playerStateMessages().any { Map event -> event.kind == 'topology' }
  }

  def "logging level controls player log output"() {
    given:
    driver.settings.logLevel = 'off'

    when:
    driver.logInfo('hidden')
    driver.logError('hidden')

    then:
    driver.logs.empty

    when:
    driver.settings.logLevel = 'error'
    driver.logInfo('hidden')
    driver.logError('visible')

    then:
    driver.logs.size() == 1
    driver.logs.every { String entry -> entry.contains('visible') }
  }

  def "UPnP payloads are logged only with the payload option or at Diagnostic, never at plain Trace"() {
    given:
    String xml = '<ZoneGroupState>' + ('x' * 2400) + '</ZoneGroupState>'
    driver.logs.clear()
    driver.settings.logLevel = 'info'
    Closure<List<String>> payloadLogs = { ->
      driver.logs.findAll { String entry -> entry.startsWith('TRACE Test Device: UPnP AVTransport NOTIFY XML;') }
    }

    when:
    driver.logUpnpXmlAtTrace('AVTransport', 'TEST-DNI', xml)

    then:
    driver.logs.empty

    when:
    driver.settings.logLevel = 'trace'
    driver.logUpnpXmlAtTrace('AVTransport', 'TEST-DNI', xml)

    then: 'trace shows only the short line'
    driver.logs.size() == 1
    driver.logs.every { String entry -> entry.contains('XML body omitted') && !entry.contains(xml) }

    when: 'the payload option logs the payload whatever the level'
    driver.logs.clear()
    driver.settings.logLevel = 'info'
    driver.settings.logUpnpPayloads = true
    driver.logUpnpXmlAtTrace('AVTransport', 'TEST-DNI', xml)

    then:
    payloadLogs().size() == 1
    payloadLogs()[0].contains("dni=TEST-DNI; length=${xml.length()}; data=")
    payloadLogs()[0].substring(payloadLogs()[0].indexOf(' data=') + 6) == StringEscapeUtils.escapeHtml4(xml)

    when: 'Diagnostic logs payloads without the option'
    driver.logs.clear()
    driver.settings.logUpnpPayloads = false
    driver.settings.logLevel = 'diagnostic'
    driver.logUpnpXmlAtTrace('AVTransport', 'TEST-DNI', xml)

    then:
    payloadLogs().size() == 1
  }

  def "a disabled level never renders its message"() {
    given:
    driver.settings.logLevel = 'info'
    Integer renders = 0
    Object expensive = new Object() { String toString() { renders++; return 'rendered' } }

    when:
    driver.logDebug("debug ${expensive}")
    driver.logTrace("trace ${expensive}")
    driver.logDiagnostic("diagnostic ${expensive}")
    driver.logInfo("info ${expensive}")
    List<String> rendered = driver.logs.collect { Object entry -> entry.toString() }

    then: 'only the enabled Info line is rendered'
    renders == 1
    rendered.size() == 1
    rendered[0].contains('info rendered')
  }

  def "execution timers log every timed step only when enabled or at Diagnostic"() {
    given:
    driver.settings.logLevel = 'info'

    when:
    driver.timedExecution('stepA') { 1 }

    then:
    !driver.logs.any { String entry -> entry.contains('[timer] stepA') }

    when:
    driver.settings.logExecutionTimers = true
    driver.timedExecution('stepB') { 1 }

    then:
    driver.logs.any { String entry -> entry.contains('[timer] stepB took') }

    when:
    driver.settings.logExecutionTimers = false
    driver.settings.logLevel = 'diagnostic'
    driver.timedExecution('stepC') { 1 }

    then:
    driver.logs.any { String entry -> entry.contains('[timer] stepC took') }
  }

  def "the parent's logging override replaces the player's level without changing its preference"() {
    given:
    driver.settings.logLevel = 'info'
    driver.LOGGING_OVERRIDE_BY_DNI.clear()

    when:
    driver.setLoggingOverride([level: 'trace', executionTimers: true, upnpPayloads: false])
    driver.logTrace('traced while overridden')

    then:
    driver.settings.logLevel == 'info'
    driver.getEffectiveLogLevel() == 'trace'
    driver.executionTimersEnabled()
    !driver.upnpPayloadsEnabled()
    driver.logs.any { String entry -> entry.contains('traced while overridden') }

    when: 'the parent clears the override'
    driver.logs.clear()
    driver.setLoggingOverride([:])
    driver.logTrace('hidden again')

    then:
    driver.getEffectiveLogLevel() == 'info'
    driver.logs.empty
  }

  def "a player with no override in memory asks its parent once"() {
    given:
    driver.settings.logLevel = 'info'
    driver.LOGGING_OVERRIDE_BY_DNI.clear()
    Integer asks = 0
    driver.metaClass.getParent = { -> new Expando(childLoggingOverride: { -> asks++; [level: 'debug'] }) }

    when:
    driver.logDebug('first')
    driver.logDebug('second')

    then:
    asks == 1
    driver.logs.findAll { String entry -> entry.contains('first') || entry.contains('second') }.size() == 2
  }

  def "every Sonos Advanced driver accepts the logging override"() {
    expect: 'the app and players push it to every Sonos Advanced child; a missing method logs an error on that device'
    new File('../Drivers/Component').listFiles().findAll { File f -> f.name.startsWith('SonosAdv') && f.name.endsWith('.groovy') }
      .every { File f -> f.text.contains('void setLoggingOverride(Map override)') }
  }

  def "the player passes the override to its own Sonos Advanced child devices"() {
    given:
    driver.LOGGING_OVERRIDE_BY_DNI.clear()
    List<Map> received = []
    Expando sonosChild = new Expando(getTypeName: { -> 'Sonos Advanced Battery Status' }, getDeviceNetworkId: { -> 'CHILD-1' },
      setLoggingOverride: { Map override -> received << override })
    Expando genericChild = new Expando(getTypeName: { -> 'Generic Component Switch' }, getDeviceNetworkId: { -> 'CHILD-2' },
      setLoggingOverride: { Map override -> throw new IllegalStateException('must not be called') })
    driver.metaClass.getChildDevices = { -> [sonosChild, genericChild] }

    when:
    driver.setLoggingOverride([level: 'diagnostic'])

    then:
    received == [[level: 'diagnostic']]
  }

  def "player audioClip commands are handed to the parent app with priority metadata"() {
    given:
    captureParentAudioClipRequests()
    driver.settings.ttsBoostAmount = 10
    driver.settings.chimeBeforeTTS = false

    when:
    driver.playerLoadAudioClip('http://example.test/a.mp3', 15G, 30, 'regular-A')
    driver.playerLoadAudioClipHighPriority('http://example.test/h.mp3', 20G, 'high-H', 10)

    then:
    List<Map> requests = playerRequestMessages().findAll { Map request -> request.action == 'enqueueAudioClip' }
    requests*.args*.correlationId == ['regular-A', 'high-H']
    requests*.args*.priority == ['REGULAR', 'HIGH']
    requests*.args*.uri == ['http://example.test/a.mp3', 'http://example.test/h.mp3']
    websocketMessages.every { String message -> !message.contains('loadAudioClip') }
  }

  def "legacy player state migrates listed keys once and leaves other state alone"() {
    given:
    driver.state.parentCommandSequence = 4
    driver.state.lastError = 'Playlist load failed'
    driver.state.lastErrorReason = 'boom'
    driver.state.lastErrorObservedAt = 123L
    driver.binding.setVariable('atomicState', [wsRetryCount: 2])

    when:
    driver.migrateLegacyRuntimeState()

    then:
    driver.runtimeState.parentCommandSequence == 4
    driver.runtimeState.wsRetryCount == 2
    !driver.state.containsKey('parentCommandSequence')
    driver.binding.getVariable('atomicState').isEmpty()
    driver.state.lastError == 'Playlist load failed'
    driver.state.lastErrorReason == 'boom'
    driver.state.lastErrorObservedAt == 123L
    driver.device.getDataValue('runtimeStateMigrationVersion') == '1'

    when: 'a later initialize or save runs the migration again'
    driver.state.parentCommandSequence = 9
    driver.migrateLegacyRuntimeState()

    then:
    driver.state.parentCommandSequence == 9
    driver.runtimeState.parentCommandSequence == 4
    driver.state.lastError == 'Playlist load failed'
  }

  def "initialization skips legacy cleanup once the runtime migration is recorded"() {
    given:
    driver.state.parentCommandSequence = 4
    driver.runtimeState.playbackState = 'PLAYING'

    when: 'the migration has not been recorded yet'
    driver.unschedules.clear()
    driver.clearPendingCommandsForInitialization()

    then: 'older releases leave state and jobs behind, so they are removed'
    !driver.state.containsKey('parentCommandSequence')
    driver.unschedules.contains('relayZgtToParent')
    !driver.runtimeState.containsKey('playbackState')

    when: 'the migration is recorded'
    driver.migrateLegacyRuntimeState()
    driver.state.parentCommandSequence = 9
    driver.runtimeState.playbackState = 'PLAYING'
    driver.unschedules.clear()
    driver.clearPendingCommandsForInitialization()

    then: 'each skipped unschedule and atomicState write saves a database round trip at boot'
    driver.state.parentCommandSequence == 9
    !driver.unschedules.contains('relayZgtToParent')
    driver.unschedules.contains('drainTransportCommandQueue')
    !driver.runtimeState.containsKey('playbackState')
  }

  def "deleting a SID removes only the device data values that exist"() {
    given:
    List<String> removed = []
    driver.device.updateDataValue('avTransport', 'uuid:sid-1')
    driver.device.metaClass.removeDataValue = { String key -> removed << key }

    when:
    driver.deleteSid('avTransport')

    then:
    removed == ['avTransport']
  }

  def "runtime migration marker survives the device data prune so migration runs once"() {
    given:
    driver.migrateLegacyRuntimeState()

    when:
    driver.pruneOrphanedDriverPersistence()
    driver.binding.setVariable('atomicState', [wsRetryCount: 5])
    driver.migrateLegacyRuntimeState()

    then:
    driver.device.getDataValue('runtimeStateMigrationVersion') == '1'
    driver.binding.getVariable('atomicState').wsRetryCount == 5
    driver.runtimeState.wsRetryCount != 5
  }

  def "favorite lookup finds an item by Sonos favorite ID instead of map key"() {
    given:
    driver.getFavoritesMap()['object-service-account'] = [
      id: '353', name: 'Amazon Favorite', service: 'Amazon Music'
    ]

    expect:
    driver.findFavoriteById('353').name == 'Amazon Favorite'
    driver.isAmazonMusicService(driver.findFavoriteById('353').service)
    driver.findFavoriteById('999') == null
  }

  def "random ID selection samples entries from sparse ID lists"() {
    given:
    List<String> favoriteIds = ['3', '40', '9001']
    List<String> playlistIds = ['playlist-2', 'playlist-98', 'playlist-10004']

    expect:
    (0..<100).every { driver.selectRandomAvailableId(favoriteIds) in favoriteIds }
    (0..<100).every { driver.selectRandomAvailableId(playlistIds) in playlistIds }
    driver.selectRandomAvailableId([]) == null
  }

  def "loadFavorite without an ID chooses an available sparse favorite ID"() {
    given:
    seedUpnpFavorite('3')
    seedUpnpFavorite('9001')

    when:
    driver.loadFavorite()

    then:
    driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#SetAVTransportURI') &&
      (it.params.body.contains('song%3a3') || it.params.body.contains('song%3a9001')) }
  }

  def "loadPlaylist without an ID chooses an available sparse playlist ID"() {
    given:
    seedUpnpPlaylist('playlist-2')
    seedUpnpPlaylist('playlist-10004')

    when:
    driver.loadPlaylist()
    driveQueueLoad()

    then:
    driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#AddURIToQueue') &&
      (it.params.body.contains('savedqueues.rsq#playlist-2') || it.params.body.contains('savedqueues.rsq#playlist-10004')) }
  }

  def "a saved playlist without resMD loads with empty metadata for queue mode #queueMode"() {
    given:
    seedUpnpPlaylist('1')

    when:
    driver.loadPlaylistFull('1', 'repeat all', queueMode, 'off', 'true', 'on')
    driveQueueLoad()
    Map enqueue = driver.asyncCalls.find { it.params.headers.SOAPAction.endsWith('#AddURIToQueue') }

    then:
    enqueue.params.body.contains('<EnqueuedURI>file:///jffs/settings/savedqueues.rsq#1</EnqueuedURI>')
    enqueue.params.body =~ /<EnqueuedURIMetaData(\/>|><\/EnqueuedURIMetaData>)/
    enqueue.params.body.contains("<EnqueueAsNext>${asNext}</EnqueueAsNext>")
    driver.state.lastError == null

    where:
    queueMode     | asNext
    'replace'     | false
    'append'      | false
    'insert_next' | true
  }

  def "a playlist without a resource URI is still rejected"() {
    given:
    seedUpnpPlaylist('1')
    driver.getPlaylistsMap()['1'].upnpUri = null

    when:
    driver.loadPlaylist('1')

    then:
    driver.asyncCalls.isEmpty()
    driver.state.lastError == "Playlist '1' failed to load: ERROR_UNSUPPORTED"
  }

  def "a container favorite REPLACE is loaded through the queue instead of as the transport URI"() {
    given:
    seedContainerFavorite('22')

    when:
    driver.loadFavoriteFull('22', 'repeat all', 'replace', 'off', 'true', 'on')

    then: 'the first request clears the queue; the container is never set as the transport URI'
    driver.asyncCalls.size() == 1
    driver.asyncCalls[0].params.headers.SOAPAction.endsWith('#RemoveAllTracksFromQueue')

    when:
    Map last = driveQueueLoad()

    then:
    driver.asyncCalls*.params*.headers*.SOAPAction*.tokenize('#')*.last() ==
      ['RemoveAllTracksFromQueue', 'AddURIToQueue', 'SetAVTransportURI']
    driver.asyncCalls[1].params.body.contains('<EnqueuedURI>x-rincon-cpcontainer:1006206cplaylist%3apl.22?sid=204&amp;flags=8300&amp;sn=9</EnqueuedURI>')
    driver.asyncCalls[1].params.body.contains('object.container.playlistContainer')
    last.cb == 'favoriteLoadSoapCallback'
    last.params.body.contains('<CurrentURI>x-rincon-queue:RINCON_TEST#0</CurrentURI>')
    !driver.asyncCalls.any { it.params.body.contains('<CurrentURI>x-rincon-cpcontainer:') }

    when: 'Sonos accepts the queue selection'
    driver.favoriteLoadSoapCallback(new AsyncResponse(status: 200, data: ''), last.data)
    driver.drainTransportCommandQueue()

    then: 'play modes and autoplay follow, as for any other favorite'
    driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#SetPlayMode') }
    driver.asyncCalls.last().params.headers.SOAPAction.endsWith('#Play')
    driver.runtimeState.favoriteLoadRequestId == null
  }

  def "a failed queue-load step stops the chain and reports the UPnP error code"() {
    given:
    seedContainerFavorite('28')
    driver.loadFavorite('28')
    if(failAt == 'enqueue') {
      driver.mediaQueueLoadSoapCallback(new AsyncResponse(status: 200, data: ''), driver.asyncCalls.last().data)
    }
    Integer sent = driver.asyncCalls.size()

    when:
    driver.mediaQueueLoadSoapCallback(new AsyncResponse(status: 500, errorMessage:
      '<s:Envelope><s:Body><s:Fault><detail><UPnPError><errorCode>804</errorCode></UPnPError></detail></s:Fault></s:Body></s:Envelope>'),
      driver.asyncCalls.last().data)

    then:
    driver.asyncCalls.size() == sent
    driver.runtimeState.favoriteLoadRequestId == null
    driver.logs.any { it.startsWith('WARN') && it.contains('favorite 28') && it.contains('UPnP error 804') }

    where:
    failAt << ['clear', 'enqueue']
  }

  def "a queue-load step from a superseded favorite load sends nothing"() {
    given:
    seedContainerFavorite('22')
    seedContainerFavorite('28')
    driver.loadFavorite('22')
    Map stale = driver.asyncCalls.last()
    driver.loadFavorite('28')
    Integer sent = driver.asyncCalls.size()

    when:
    driver.mediaQueueLoadSoapCallback(new AsyncResponse(status: 200, data: ''), stale.data)

    then:
    driver.asyncCalls.size() == sent
  }

  def "a container favorite APPEND still enqueues it in a single request"() {
    given:
    seedContainerFavorite('22')

    when:
    driver.loadFavoriteFull('22', 'repeat all', 'append', 'off', 'false', 'on')

    then:
    driver.asyncCalls.size() == 1
    driver.asyncCalls[0].cb == 'favoriteLoadSoapCallback'
    driver.asyncCalls[0].params.headers.SOAPAction.endsWith('#AddURIToQueue')
  }

  def "a failed final favorite load reports the UPnP error code"() {
    given:
    seedUpnpFavorite('14')
    driver.loadFavorite('14')

    when:
    driver.favoriteLoadSoapCallback(new AsyncResponse(status: 500, errorMessage:
      '<s:Envelope><s:Body><s:Fault><detail><UPnPError><errorCode>714</errorCode></UPnPError></detail></s:Fault></s:Body></s:Envelope>'),
      driver.asyncCalls.last().data)

    then:
    driver.logs.any { it.startsWith('WARN') && it.contains('favorite 14') && it.contains('HTTP 500') && it.contains('UPnP error 714') }
  }

  def "random favorite load waits for the asynchronous favorites query when the cache is empty"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    driver.loadFavorite()

    then:
    driver.runtimeState.pendingRandomMediaLoads == ['favorite']
    driver.asyncCalls.any { it.params.body.contains('<ObjectID>FV:2</ObjectID>') }

    when:
    seedUpnpFavorite('9001')
    driver.completePendingRandomMediaLoads('favorite')

    then:
    driver.runtimeState.pendingRandomMediaLoads.isEmpty()
    driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#SetAVTransportURI') &&
      it.params.body.contains('song%3a9001') }
  }

  def "favorite autoplay follows the accepted UPnP load"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.getFavoritesMap()['object-service-account'] = [
      id: '353', name: 'Favorite 353', service: 'Amazon Music',
      upnpUri: 'x-sonos-http:song%3a353.mp4?sid=204&flags=8232&sn=9',
      upnpMetadata: '<DIDL-Lite><item id="10032028song%3a353"/></DIDL-Lite>'
    ]

    when:
    driver.loadFavoriteFull('353', 'repeat all', 'replace', 'off', 'true', 'on')

    then:
    driver.asyncCalls.last().params.headers.SOAPAction.endsWith('#SetAVTransportURI')
    !driver.scheduled.any { List call -> call[1] == 'playerPlay' }

    when:
    Map request = driver.asyncCalls.last()
    driver.favoriteLoadSoapCallback(new hubitat.scheduling.AsyncResponse(status: 200, data: ''), request.data)
    driver.drainTransportCommandQueue()

    then:
    driver.asyncCalls.last().params.headers.SOAPAction.endsWith('#Play')
  }

  def "favorite load applies play modes only after Sonos accepts the load"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.getFavoritesMap()['object-service-account'] = [
      id: '353', name: 'Favorite 353', service: 'Amazon Music',
      upnpUri: 'x-sonos-http:song%3a353.mp4?sid=204&flags=8232&sn=9',
      upnpMetadata: '<DIDL-Lite><item id="10032028song%3a353"/></DIDL-Lite>'
    ]

    when:
    driver.loadFavoriteFull('353', 'repeat all', 'replace', 'off', 'true', 'on')

    then:
    driver.asyncCalls.size() == 1
    driver.asyncCalls.first().params.headers.SOAPAction.endsWith('#SetAVTransportURI')

    when:
    driver.favoriteLoadSoapCallback(new hubitat.scheduling.AsyncResponse(status: 200, data: ''), driver.asyncCalls.first().data)

    then:
    driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#SetPlayMode') }
    driver.asyncCalls.findIndexOf { it.params.headers.SOAPAction.endsWith('#SetPlayMode') } >
      driver.asyncCalls.findIndexOf { it.params.headers.SOAPAction.endsWith('#SetAVTransportURI') }
  }

  def "concurrent partial playback mode setters preserve each requested field"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.currentRepeatAllMode = 'off'
    driver.device.currentValues.currentRepeatOneMode = 'off'
    driver.device.currentValues.currentShuffleMode = 'off'
    driver.asyncCalls.clear()
    CountDownLatch start = new CountDownLatch(1)
    Thread shuffle = Thread.start { start.await(); driver.setShuffle('on') }
    Thread repeat = Thread.start { start.await(); driver.setRepeatMode('repeat all') }

    when:
    start.countDown()
    shuffle.join(2000L)
    repeat.join(2000L)

    then:
    !shuffle.alive && !repeat.alive
    driver.asyncCalls.count { it.cb == 'modeWriteCallback' } == 1

    when:
    driver.modeWriteCallback(new AsyncResponse(status: 200), driver.asyncCalls.last().data)

    then:
    List<Map> playModeCalls = driver.asyncCalls.findAll {
      it.params.headers.SOAPAction.endsWith('#SetPlayMode')
    }
    playModeCalls.size() == 2
    playModeCalls[0].params.body =~ /<NewPlayMode>(SHUFFLE_NOREPEAT|REPEAT_ALL)<\/NewPlayMode>/
    playModeCalls[1].params.body.contains('<NewPlayMode>SHUFFLE</NewPlayMode>')
  }

  def "external mode observations supersede optimistic state; crossfade never writes shuffle or repeat"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.setShuffle('on')
    Map first = driver.asyncCalls.last().data
    driver.handleAvtNotification(avtBody('<CurrentPlayMode val="NORMAL"/>'))
    driver.modeWriteCallback(new AsyncResponse(status: 200), first)
    driver.asyncCalls.clear()

    when:
    driver.setCrossfade('off')
    driver.repeatAll()

    then:
    driver.asyncCalls.size() == 2
    driver.asyncCalls.first().params.headers.SOAPAction.endsWith('#SetCrossfadeMode')
    driver.asyncCalls.last().params.body.contains('<NewPlayMode>REPEAT_ALL</NewPlayMode>')
  }

  def "mode timeout dispatches pending fields once and old completion cannot release the replacement"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.setShuffle('on')
    Map first = driver.asyncCalls.last().data
    driver.repeatAll()
    driver.expireModeWrite(first)
    Map second = driver.asyncCalls.last().data

    when:
    driver.shuffleOff()
    driver.modeWriteCallback(new AsyncResponse(status: 200), first)
    driver.expireModeWrite(first)

    then:
    first.token != second.token
    driver.asyncCalls.size() == 2

    when:
    driver.modeWriteCallback(new AsyncResponse(status: 200), second)

    then:
    driver.asyncCalls.size() == 3
    driver.asyncCalls.last().params.body.contains('<NewPlayMode>REPEAT_ALL</NewPlayMode>')
  }

  def "stop is queued even when the reported playback state is stopped"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.transportStatus = 'stopped'

    when:
    driver.stop()
    driver.drainTransportCommandQueue()

    then:
    driver.asyncCalls.last().params.headers.SOAPAction.endsWith('#Stop')
    // Stop is intentionally sent even with stale reported state.
    driver.runtimeState.activeTransportCommand.command == 'stop'
  }

  def "unconfirmed transport status schedules a retry that finishes an acknowledged command"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.pause()
    driver.drainTransportCommandQueue()
    String id = driver.runtimeState.activeTransportCommand.id
    driver.transportCommandSoapAcknowledged(id, 'UPnP Pause')
    driver.runtimeState.activeTransportCommand.statusQueryPending = true

    when:
    driver.observeTransportPlaybackStatus([playbackState: 'PLAYBACK_STATE_BUFFERING'])

    then:
    driver.scheduled.any { List call -> call[1] == 'retryUnconfirmedTransportCommand' }

    when:
    driver.retryUnconfirmedTransportCommand([commandId: id])

    then:
    driver.runtimeState.activeTransportCommand == null
  }

  def "AVTransport NOTIFY confirms an acknowledged command without waiting for the status watchdog"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.pause()
    driver.drainTransportCommandQueue()
    String id = driver.runtimeState.activeTransportCommand.id
    driver.transportCommandSoapAcknowledged(id, 'UPnP Pause')

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PAUSED_PLAYBACK"/>'))

    then:
    driver.runtimeState.activeTransportCommand == null
    driver.scheduled.any { List call -> call[1] == 'drainTransportCommandQueue' }
  }

  def "additive transport burst keeps the first drain deadline instead of postponing it"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    driver.enqueueTransportCommand('skipToNextTrack')
    driver.enqueueTransportCommand('skipToNextTrack')
    driver.enqueueTransportCommand('skipToPreviousTrack')

    then:
    driver.scheduled.count { List call -> call[1] == 'drainTransportCommandQueue' } == 1
    driver.runtimeState.transportCommandDrainScheduled == true
    driver.runtimeState.transportCommandQueue*.command == [
      'skipToNextTrack', 'skipToNextTrack', 'skipToPreviousTrack'
    ]

    when:
    driver.drainTransportCommandQueue()

    then:
    !driver.runtimeState.containsKey('transportCommandDrainScheduled')
    driver.runtimeState.activeTransportCommand.command == 'skipToNextTrack'
  }

  def "transport deadline always clears the active slot and lets the queue drain"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.play()
    driver.drainTransportCommandQueue()
    String id = driver.runtimeState.activeTransportCommand.id
    driver.enqueueTransportCommand('skipToNextTrack')

    expect:
    driver.scheduled.any { List call -> call[1] == 'transportCommandDeadline' }

    when:
    Integer drainsBefore = driver.scheduled.count { List call -> call[1] == 'drainTransportCommandQueue' }
    driver.transportCommandDeadline([commandId: id])

    then:
    driver.runtimeState.activeTransportCommand == null
    driver.scheduled.count { List call -> call[1] == 'drainTransportCommandQueue' } == drainsBefore + 1

    when:
    driver.drainTransportCommandQueue()

    then:
    driver.runtimeState.activeTransportCommand.command == 'skipToNextTrack'
  }

  def "an unconfirmed skip is not resent after an ambiguous HTTP error but retries a definite rejection"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.enqueueTransportCommand('skipToNextTrack')
    driver.drainTransportCommandQueue()
    String id = driver.runtimeState.activeTransportCommand.id
    Integer sent = driver.asyncCalls.size()
    Map callbackData = [
      transportCommandId: id,
      action: 'Next',
      command: 'skipToNextTrack',
      endpointHost: '192.168.1.50'
    ]

    when:
    driver.transportCommandSoapCallback(
      new hubitat.scheduling.AsyncResponse(status: 500, errorMessage: 'simulated timeout after execution'),
      callbackData
    )

    then:
    driver.asyncCalls.size() == sent
    driver.runtimeState.activeTransportCommand.id == id
    driver.runtimeState.activeTransportCommand.rejected == false

    when:
    driver.transportCommandSoapCallback(
      new hubitat.scheduling.AsyncResponse(status: 400, errorMessage: 'definite SOAP request rejection'),
      callbackData
    )

    then:
    driver.asyncCalls.size() == sent + 1
    driver.runtimeState.activeTransportCommand.id == id
    driver.runtimeState.activeTransportCommand.attempts == 2
  }

  def "a #action skip refused with UPnP fault #faultCode is finished at once so a queued pause is not held"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    List<String> endpointFailures = []
    driver.metaClass.reportEndpointFailure = { String host, String reason -> endpointFailures << reason }
    driver.enqueueTransportCommand(command)
    driver.drainTransportCommandQueue()
    Map request = driver.asyncCalls.last()
    assert request.params.headers.SOAPAction.endsWith("#${action}")
    String id = driver.runtimeState.activeTransportCommand.id
    driver.pause()
    Integer sent = driver.asyncCalls.size()
    String fault = "<s:Fault><detail><UPnPError><errorCode>${faultCode}</errorCode></UPnPError></detail></s:Fault>"

    when:
    driver.transportCommandSoapCallback(new AsyncResponse(status: 500, errorMessage: fault), request.data as Map)

    then: 'nothing is resent, the slot is free, and the speaker that answered is not probed as unreachable'
    driver.asyncCalls.size() == sent
    driver.runtimeState.activeTransportCommand == null
    endpointFailures.isEmpty()
    driver.unschedules.containsAll(['watchTransportCommand', 'retryUnconfirmedTransportCommand', 'transportCommandDeadline'])
    driver.runtimeState.transportCommandDrainScheduled == true

    when: 'the queued pause is now sent'
    driver.drainTransportCommandQueue()

    then:
    driver.runtimeState.activeTransportCommand.command == 'pause'

    where:
    command                 | action     | faultCode
    'skipToNextTrack'       | 'Next'     | '701'
    'skipToPreviousTrack'   | 'Previous' | '711'
  }

  def "stop sends a playback stop request when playback is active"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.transportStatus = 'playing'

    when:
    driver.stop()
    driver.drainTransportCommandQueue()

    then:
    driver.asyncCalls.last().params.headers.SOAPAction.endsWith('#Stop')
  }

  def "Stop on #source with UPnP fault #faultCode resends #retries times"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.recordTransportPlaybackSnapshot([currentUri: source])
    List<String> endpointFailures = []
    driver.metaClass.reportEndpointFailure = { String host, String reason -> endpointFailures << reason }
    driver.stop()
    driver.drainTransportCommandQueue()
    Map request = driver.asyncCalls.last()
    assert request.params.headers.SOAPAction.endsWith('#Stop')
    Integer sent = driver.asyncCalls.size()
    String fault = faultCode == null ? 'Internal Server Error' :
      "<s:Fault><detail><UPnPError><errorCode>${faultCode}</errorCode></UPnPError></detail></s:Fault>"

    when:
    driver.transportCommandSoapCallback(new AsyncResponse(status: 500, errorMessage: fault), request.data as Map)

    then:
    driver.asyncCalls.size() == sent + retries
    endpointFailures.size() == retries
    (driver.runtimeState.activeTransportCommand != null) == (retries > 0)
    if(retries == 0) {
      assert driver.unschedules.containsAll(['watchTransportCommand', 'retryUnconfirmedTransportCommand', 'transportCommandDeadline'])
      assert driver.runtimeState.transportCommandDrainScheduled == true
    }

    where:
    source                               | faultCode | retries
    'x-sonos-htastream:RINCON_TEST:spdif' | '701'     | 0
    'x-sonos-htastream:RINCON_TEST:spdif' | '702'     | 1
    'x-sonos-htastream:RINCON_TEST:spdif' | null      | 1
    'x-rincon-queue:RINCON_TEST#0'        | '701'     | 1
  }

  def "short media load overloads enable crossfade in the outgoing command"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    if(method.toLowerCase(Locale.ROOT).contains('favorite')) { seedUpnpFavorite('42') }
    else { seedUpnpPlaylist('42') }

    when:
    driver."${method}"(*arguments)
    Map loadCall = driveQueueLoad()
    String callback = method.toLowerCase(Locale.ROOT).contains('favorite') ? 'favoriteLoadSoapCallback' : 'playlistLoadSoapCallback'
    driver."${callback}"(new hubitat.scheduling.AsyncResponse(status: 200, data: ''), loadCall.data)

    then:
    driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#SetCrossfadeMode') &&
      it.params.body.contains('<CrossfadeMode>1</CrossfadeMode>') }
    driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#SetAVTransportURI') }

    where:
    method | arguments | command
    'loadFavorite' | ['42'] | 'loadFavorite'
    'loadFavoriteFull' | ['42'] | 'loadFavorite'
    'loadFavoriteFull' | ['42', 'repeat all'] | 'loadFavorite'
    'loadFavoriteFull' | ['42', 'repeat all', 'replace'] | 'loadFavorite'
    'loadFavoriteFull' | ['42', 'repeat all', 'replace', 'off'] | 'loadFavorite'
    'loadFavoriteFull' | ['42', 'repeat all', 'replace', 'off', 'true'] | 'loadFavorite'
    'loadPlaylist' | ['42'] | 'loadPlaylist'
    'loadPlaylistFull' | ['42'] | 'loadPlaylist'
    'loadPlaylistFull' | ['42', 'repeat all'] | 'loadPlaylist'
    'loadPlaylistFull' | ['42', 'repeat all', 'replace'] | 'loadPlaylist'
    'loadPlaylistFull' | ['42', 'repeat all', 'replace', 'off'] | 'loadPlaylist'
    'loadPlaylistFull' | ['42', 'repeat all', 'replace', 'off', 'true'] | 'loadPlaylist'
  }

  def "append-and-play sends INSERT with the unchanged Sonos playlist ID"() {
    given:
    seedUpnpPlaylist('playlist-963')
    driver.asyncCalls.clear()
    driver.scheduled.clear()

    when:
    driver.loadPlaylistFull('playlist-963', 'repeat all', 'insert', 'off', 'true', 'on')

    then:
    driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#AddURIToQueue') &&
      it.params.body.contains('<EnqueuedURI>file:///jffs/settings/savedqueues.rsq#playlist-963</EnqueuedURI>') &&
      it.params.body.contains('<EnqueueAsNext>true</EnqueueAsNext>') }
    !driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#GetTransportInfo') }
    !driver.scheduled.any { List call -> call[1] in ['checkPlaylistPlaybackAndRetry', 'evaluatePlaylistPlaybackAndRetry'] }
  }

  def "UPnP playback metadata confirms the exact saved playlist resource ID"() {
    given:
    driver.getPlaylistsMap()['playlist-963'] = [id: 'playlist-963', name: 'Morning Mix', upnpUri: 'x-rincon-cpcontainer:playlist-963']

    when:
    List<Map> events = driver.buildFavoriteMatchEvents(driver.buildAvtMatchKeys(
      [CurrentTrackURI: 'x-rincon-cpcontainer:playlist-963', EnqueuedTransportURI: ''], [:]))

    then:
    events.find { Map event -> event.name == 'currentPlaylist' }.value == 'Playlist #playlist-963 Morning Mix'
  }

  def "follower group volume forwarding calls the parent directly"() {
    given:
    driver.device.currentValues.groupCoordinatorId = 'RINCON_COORD'
    driver.device.currentValues.isGrouped = 'on'
    driver.device.currentValues.isGroupCoordinator = 'off'

    when:
    driver.setGroupVolume(40G)

    then:
    parentPlayerCommands*.command == ['setGroupVolume']
    driver.scheduled.isEmpty()
    websocketMessages.empty
  }

  def "addPlayerToGroup forwards the requested identifier to the parent"() {
    when:
    driver.addPlayerToGroup('  Bedroom  ')

    then:
    parentPlayerCommands*.command == ['addPlayerToGroup']
    parentPlayerCommands[0].args == ['Bedroom']
    websocketMessages.empty
  }

  def "parent commands are stamped with an increasing sequence and a rejection is only logged"() {
    given:
    driver.metaClass.getParent = { -> new Expando(playerCommandRequest: { Map payload -> parentPlayerCommands << new LinkedHashMap(payload); false }) }

    when:
    driver.requestParentCoordinatorCommand('muteGroup')
    driver.requestParentCoordinatorCommand('unmuteGroup')

    then: 'no outbox, no active-command slot, no retry or acknowledgement'
    parentPlayerCommands*.command == ['muteGroup', 'unmuteGroup']
    parentPlayerCommands*.sequence == [1L, 2L]
    parentPlayerCommands*.epoch.unique() == [driver.DRIVER_EPOCH]
    driver.runtimeState.pendingParentCoordinatorCommands == null
    driver.runtimeState.activeParentCoordinatorCommand == null
    driver.scheduled.isEmpty()
    driver.logs.any { it.contains('Parent rejected command muteGroup') }
  }

  def "the retired controller acknowledgement is gone from the driver"() {
    expect:
    !new File('../Drivers/Component/SonosAdvPlayer.groovy').text.contains('acknowledgeParentCommand')
    driver.metaClass.respondsTo(driver, 'acknowledgeParentCommand', String).isEmpty()
  }

  def "a muted grouped player gets its volume sent before the unmute, not after the stagger"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.isGrouped = 'on'
    driver.device.currentValues.groupPlayerIds = 'RINCON_FIRST,RINCON_TEST,RINCON_THIRD'
    driver.pendingGroupedPlayerVolumes.clear()
    driver.asyncCalls.clear()

    when:
    driver.setPresetLevel(12G, true)

    then: 'only the volume is sent; the unmute waits for it'
    driver.pendingGroupedPlayerVolumes.isEmpty()
    driver.asyncCalls*.params*.headers*.SOAPAction.collect { it.toString().split('#').last() } == ['SetVolume']

    when:
    driver."${driver.asyncCalls[0].cb}"(new AsyncResponse(status: status), driver.asyncCalls[0].data)

    then:
    driver.asyncCalls*.params*.headers*.SOAPAction.collect { it.toString().split('#').last() } == expected

    where:
    status || expected
    200    || ['SetVolume', 'SetMute']
    500    || ['SetVolume']
  }

  def "a late preset volume response does not unmute after a newer #newer"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.isGrouped = 'on'
    driver.device.currentValues.groupPlayerIds = 'RINCON_FIRST,RINCON_TEST'
    driver.metaClass.getLocalUpnpHostForGroupOperation = { -> '192.168.1.50' }
    driver.asyncCalls.clear()
    driver.setPresetLevel(20G, true)
    Map first = driver.asyncCalls[0]

    when: 'the newer command is sent before Sonos answers the preset volume'
    command(driver)
    driver.asyncCalls.clear()
    driver."${first.cb}"(new AsyncResponse(status: 200), first.data)

    then:
    driver.asyncCalls.isEmpty()

    where:
    newer                 | command
    'mute'                | { d -> d.mute() }
    'group mute'          | { d -> d.playerSetGroupMute(true) }
    'group volume 0'      | { d -> d.setGroupVolume(0G) }
    'volume 0'            | { d -> d.setLevel(0G) }
    'preset volume 0'     | { d -> d.setPresetLevel(0G, false) }
    'preset with unmute'  | { d -> d.setPresetLevel(5G, true) }
  }

  def "group volume 0 on the coordinator cancels a follower's pending preset unmute"() {
    given: 'this player coordinates a follower whose preset volume is unanswered'
    driver.device.currentValues.isGrouped = 'on'
    driver.device.currentValues.groupPlayerIds = 'RINCON_TEST,RINCON_FOLLOWER'
    driver.metaClass.isGroupedAndCoordinator = { -> true }
    driver.metaClass.isGroupedAndNotCoordinator = { -> false }
    driver.pendingPresetUnmutes.put('RINCON_FOLLOWER', 'token')

    when:
    driver.setGroupVolume(level)

    then:
    driver.pendingPresetUnmutes.containsKey('RINCON_FOLLOWER') == stillPending

    cleanup:
    driver.pendingPresetUnmutes.clear()

    where:
    level || stillPending
    0G    || false
    10G   || true
  }

  def "a preset volume for an unmuted grouped player is sent at once"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.isGrouped = 'on'
    driver.device.currentValues.groupPlayerIds = 'RINCON_FIRST,RINCON_TEST'
    driver.asyncCalls.clear()

    when:
    driver.setPresetLevel(5G, false)
    driver."${driver.asyncCalls[0].cb}"(new AsyncResponse(status: 200), driver.asyncCalls[0].data)

    then: 'nothing is staggered, and the mute is left alone'
    driver.asyncCalls*.params*.headers*.SOAPAction.collect { it.toString().split('#').last() } == ['SetVolume']
  }

  def "a preset volume that cannot be sent tells the parent why"() {
    given:
    List<Map> results = []
    driver.metaClass.getParent = { -> new Expando(presetVolumeResult: { Map result -> results << result }) }
    driver.metaClass.getLocalUpnpHost = { -> null }
    driver.asyncCalls.clear()

    when:
    driver.setPresetLevel(5G, false, [token: 't'])

    then:
    driver.asyncCalls.isEmpty()
    results*.error == ['the volume was not sent because this player has no known IP address']
  }

  def "the parent is told whether Sonos accepted a preset volume (HTTP #status)"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    List<Map> results = []
    driver.metaClass.getParent = { -> new Expando(presetVolumeResult: { Map result -> results << result }) }
    Map confirm = [presetDni: 'preset', token: 't', playerId: 'RINCON_TEST']
    driver.asyncCalls.clear()

    when:
    driver.setPresetLevel(5G, false, confirm)

    then: 'sending it confirms nothing'
    results.isEmpty()

    when:
    driver."${driver.asyncCalls[0].cb}"(new AsyncResponse(status: status), driver.asyncCalls[0].data)

    then:
    results.size() == 1
    results[0].subMap(['presetDni', 'token', 'playerId']) == confirm
    accepted ? results[0].error == null : results[0].error.contains('HTTP 500')

    where:
    status || accepted
    200    || true
    500    || false
  }

  def "grouped player volume is staggered without issuing playback commands"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'
    driver.device.currentValues.isGrouped = 'on'
    driver.device.currentValues.groupPlayerIds = 'RINCON_FIRST,RINCON_TEST,RINCON_THIRD'

    when:
    driver.setLevel(40G)
    driver.setLevel(41G)

    then:
    websocketMessages.empty
    driver.pendingGroupedPlayerVolumes['RINCON_TEST'] == 41
    driver.scheduled.find { List call -> call[1] == 'flushPendingGroupedPlayerVolume' } == [
      500,
      'flushPendingGroupedPlayerVolume',
      [overwrite: true]
    ]

    when:
    driver.flushPendingGroupedPlayerVolume()

    then:
    driver.asyncCalls.size() == 1
    driver.asyncCalls[0].params.headers.SOAPAction.endsWith('#SetVolume')
    driver.asyncCalls[0].params.body.contains('<DesiredVolume>41</DesiredVolume>')
    !driver.asyncCalls.any { it.params.headers.SOAPAction.endsWith('#Play') || it.params.headers.SOAPAction.endsWith('#Pause') }
  }

  def "setVolumeZero sends a direct player volume command with zero"() {
    given:
    driver.device.dataValues.deviceIp = '192.168.1.50'

    when:
    driver.setVolumeZero()

    then:
    driver.asyncCalls.size() == 1
    driver.asyncCalls[0].params.headers.SOAPAction.endsWith('#SetVolume')
    driver.asyncCalls[0].params.body.contains('<DesiredVolume>0</DesiredVolume>')
  }

  def "topology operation updates go straight to the parent without device events"() {
    given:
    driver.registerGroupTopologyOperation('group-op-private', 'request-1')

    when:
    driver.emitGroupTopologyOperationEvent('groups', [groupId: 'GROUP-1', coordinatorId: 'RINCON_TEST',
      playerIds: ['RINCON_TEST']])

    then:
    parentPlayerUpdates.any { Map item -> item.kind == 'groupTopologyOperation' && item.payload.event == 'groups' && item.payload.sequence == 1L }
    driver.device.events.isEmpty()
  }

  def "websocket connection enables native ping liveness checks"() {
    given:
    driver.runtimeState.websocketStatus = 'closed'

    when:
    driver.wsConnect()

    then:
    websocketConnections.size() == 1
    websocketConnections[0].any { Object argument ->
      argument instanceof Map && (argument as Map).pingInterval == driver.WS_PING_INTERVAL_SECONDS
    }
    driver.WS_PING_INTERVAL_SECONDS > 0
  }

  def "SOAP dispatch does not track post-command UPnP event expectations"() {
    given:
    Map params = [uri: 'http://192.168.1.50:1400/MediaRenderer/AVTransport/Control',
        headers: [SOAPAction: 'urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI']]

    when:
    driver.postSonosSoapAsync('localControlCallback', params)

    then:
    driver.runtimeState.upnpExpectedSubscriptionEvents == null
    !driver.scheduled.any { List job -> job[1] == 'watchExpectedUpnpSubscriptionEvents' }
  }

  def "GroupRenderingControl subscription uses groupRenderingControl and renews on its own schedule"() {
    when:
    driver.subscribeToMrGrcEvents()

    then:
    rawRequests[0].startsWith('SUBSCRIBE /MediaRenderer/GroupRenderingControl/Event HTTP/1.1\r\n')
    driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.sidKey == 'groupRenderingControl'
    driver.defaultSubscribeMethod('groupRenderingControl') == 'subscribeToMrGrcEvents'
    driver.defaultResubscribeMethod('groupRenderingControl') == 'resubscribeToMrGrcEvents'

    when:
    rawConnections[0].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:group-rendering\r\nTIMEOUT: Second-1800\r\n\r\n')

    then:
    driver.getSid('groupRenderingControl') == 'uuid:group-rendering'
    driver.subValid('groupRenderingControl')
    driver.scheduled.any { List row -> row[1] == 'resubscribeToMrGrcEvents' }
    driver.DIAGNOSTIC_EVENT_KEYS.contains('lastMrGrcEvent')
    driver.device.dataValues.groupRenderingControl == 'uuid:group-rendering'
    driver.device.dataValues['groupRenderingControl-expires'] != null
  }

  def "coordinator GRC NOTIFY is parsed and relayed after parse releases its gate"() {
    given:
    String body = '<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property>' +
      '<GroupVolume val="40"/><GroupMute>1</GroupMute><GroupVolumeChangeable>1</GroupVolumeChangeable>' +
      '</e:property></e:propertyset>'
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'GroupRenderingControl'], body: body]
    }
    driver.device.deviceNetworkId = 'SONOS-TEST-DNI'
    captureParentAudioClipRequests()

    when:
    driver.parse('mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /mgrc/test-token HTTP/1.1\r\n\r\n' + body)

    then:
    driver.scheduled.isEmpty()
    driver.device.events.empty
    parentPlayerRequests.size() == 1
    parentPlayerRequests[0].action == 'groupRendering'
    parentPlayerRequests[0].sourceDni == 'SONOS-TEST-DNI'
    parentPlayerRequests[0].args == [groupVolume: 40, groupMute: 'muted']
  }

  def "GRC parser accepts partial values and rejects invalid volume or mute"() {
    expect:
    driver.parseGrcFullSnapshot('<propertyset><property><GroupVolume val="0"/></property></propertyset>') == [groupVolume: 0]
    driver.parseGrcFullSnapshot('<propertyset><property><GroupMute>0</GroupMute></property></propertyset>') == [groupMute: 'unmuted']
    driver.parseGrcFullSnapshot('<propertyset><property><GroupVolume>101</GroupVolume><GroupMute>maybe</GroupMute></property></propertyset>') == null
    driver.parseGrcFullSnapshot('not xml') == null
  }

  def "empty groups responses emit a negative topology observation"() {
    given:
    driver.registerGroupTopologyOperation('group-op-4')
    driver.device.events.clear()

    when:
    driver.processWebsocketMessage('[{"type":"groups","name":"groups"}, {"groups":[]}]')

    then:
    driver.device.events.isEmpty()
  }
  def "grouped follower routes direct TTS to its coordinator without touching local transport"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'on', isGroupCoordinator: 'off', status: 'stopped'])
    driver.settings.ttsBoostAmount = 10
    driver.device.currentValues.volume = 40
    driver.device.dataValues.putAll([
      capabilities: capability,
      announcementCommandModes: JsonOutput.toJson([
        speak: mode,
        playText: mode,
        playTextAndRestore: mode,
        playTextAndResume: mode,
        playHighPriorityTTS: mode,
        playHighPriorityTrack: mode,
        playTrack: mode
      ])
    ])
    driver.metaClass.textToSpeech = { String text, String voice ->
      [uri: 'http://example.test/follower.mp3', duration: 2] as LinkedHashMap
    }

    when:
    driver.invokeMethod(command, arguments as Object[])

    then:
    parentPlayerCommands*.command == [routedCommand]
    parentPlayerCommands[0].args == routedArgs
    driver.scheduled.isEmpty()
    driver.asyncCalls.isEmpty()
    websocketMessages.empty

    where:
    command                   | capability   | mode                      | arguments            | routedCommand                   | routedArgs
    'speak'                   | 'AUDIO_CLIP' | 'automatic'               | ['test']              | 'playAnnouncementStream'        | ['http://example.test/follower.mp3', 2, null, true]
    'playHighPriorityTrack'   | 'AUDIO_CLIP' | 'alwaysCoordinatorStream' | ['http://example.test/track.mp3', 10] | 'playHighPriorityTrackStream' | ['http://example.test/track.mp3', 10G]
    'speak'                   | 'AUDIO_CLIP' | 'automatic'               | ['test', 10, 'voice'] | 'playAnnouncementStream'        | ['http://example.test/follower.mp3', 2, 10G, true]
    'playText'                | 'AUDIO_CLIP' | 'alwaysCoordinatorStream' | ['test', 10]          | 'playAnnouncementStream'        | ['http://example.test/follower.mp3', 2, 10G, true]
    'playHighPriorityTTS'     | 'AUDIO_CLIP' | 'alwaysCoordinatorStream' | ['test', 10, 'voice'] | 'playAnnouncementStream'        | ['http://example.test/follower.mp3', 2, 10G, true]
    'playTextAndRestore'      | ''           | 'alwaysNonInterrupting'   | ['test', 10]          | 'playAnnouncementStream'        | ['http://example.test/follower.mp3', 2, 10G, true]
    'playTextAndResume'       | ''           | 'alwaysNonInterrupting'   | ['test', 10]          | 'playAnnouncementStream'        | ['http://example.test/follower.mp3', 2, 10G, true]
    'playTrack'               | 'AUDIO_CLIP' | 'alwaysCoordinatorStream' | ['http://example.test/track.mp3', 35] | 'playTrackStream'        | ['http://example.test/track.mp3', 35G]
    'playTrackAndRestore'     | ''           | 'alwaysNonInterrupting'   | ['http://example.test/chime.mp3', 35] | 'playAnnouncementStream' | ['http://example.test/chime.mp3', 0, 35G, false]
    'playTrackAndResume'      | ''           | 'alwaysNonInterrupting'   | ['http://example.test/chime.mp3', 35] | 'playAnnouncementStream' | ['http://example.test/chime.mp3', 0, 35G, false]
    'devicePlayTextNoRestore' | 'AUDIO_CLIP' | 'automatic'               | ['test', 10G, 'voice']| 'playAnnouncementTextNoRestore' | ['test', 10G, 'voice']
  }

  def "a grouped follower's non-interrupting playTrack clip is requested for itself, never routed to the coordinator"() {
    given:
    captureParentAudioClipRequests()
    driver.device.currentValues.putAll([isGrouped: 'on', isGroupCoordinator: 'off', status: 'stopped'])
    driver.device.dataValues.putAll([capabilities: 'AUDIO_CLIP',
      announcementCommandModes: JsonOutput.toJson([playTrack: 'alwaysNonInterrupting'])])

    when:
    driver.playTrack('http://example.test/track.mp3', 35)

    then:
    parentPlayerCommands.isEmpty()
    playerRequestMessages().any { Map request -> request.action == 'enqueueAudioClip' }
  }

  def "player TTS uses priority-specific chime settings and tracks do not chime"() {
    given:
    captureParentAudioClipRequests()
    driver.metaClass.shouldUseAnnouncementAudioClip = { String commandKey = 'speak' -> true }
    driver.metaClass.textToSpeech = { String text, String voice ->
      [uri: "http://example.test/${text}.mp3", duration: 2] as LinkedHashMap
    }
    driver.device.dataValues.capabilities = 'AUDIO_CLIP'
    driver.settings.chimeBeforeStandardPriorityTTS = true
    driver.settings.chimeBeforeHighPriorityTTS = true

    when:
    driver.devicePlayText('standard', 10G, null)
    driver.playHighPriorityTTS('high', 10G, null)
    driver.playTrack('track', 10G)

    then:
    List<Map> requests = playerRequestMessages().findAll { Map request -> request.action == 'enqueueAudioClip' }
    requests*.args*.chimeBeforeTTS == [true, true, false]
    requests*.args*.priority == ['REGULAR', 'HIGH', 'REGULAR']
  }

  def "player audioClip requests forward volume and priority to the parent app"() {
    given:
    captureParentAudioClipRequests()

    when:
    driver.playerLoadAudioClip('http://example.test/volume.mp3', 15G, 2, 'regular-V')
    driver.playerLoadAudioClipHighPriority('http://example.test/high.mp3', 0G, 'high-H', 2)

    then:
    List<Map> requests = playerRequestMessages().findAll { Map request -> request.action == 'enqueueAudioClip' }
    requests*.args*.volume == [15G, 0G]
    requests*.args*.priority == ['REGULAR', 'HIGH']
    requests*.args*.correlationId == ['regular-V', 'high-H']
  }

  def "public volume coercion preserves zero"() {
    expect:
    driver.coerceVolume(input) == 0G

    where:
    input << [0, 0L, 0G, '0', ' 0 ']
  }
  def "public restore resume and speak commands send audioClip requests to the parent app"() {
    given:
    captureParentAudioClipRequests()
    driver.metaClass.shouldUseAnnouncementAudioClip = { String commandKey = 'speak' -> true }
    driver.metaClass.textToSpeech = { String text, String voice -> [uri: 'http://example.test/zero.mp3', duration: 1] as LinkedHashMap }
    driver.device.dataValues.capabilities = 'AUDIO_CLIP'
    driver.device.currentValues.volume = 5

    when:
    driver.invokeMethod(command, ['zero', input] as Object[])

    then:
    Map request = playerRequestMessages().find { Map entry -> entry.action == 'enqueueAudioClip' }
    request.args.uri == 'http://example.test/zero.mp3'
    request.args.volume == null
    request.args.priority == 'REGULAR'

    where:
    [command, input] << [['playTextAndRestore', 'playTextAndResume', 'speak'], [0, 0L, 0G, '0', ' 0 ']].combinations()
  }

  def "automatic announcement policy reads current playback and HDMI signal attributes"() {
    given:
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([speak: 'automatic'])
    driver.device.currentValues.transportURI = 'x-sonos-http:active-track'
    driver.device.currentValues.status = 'paused'
    driver.device.currentValues.transportStatus = 'stopped'

    expect:
    !driver.shouldUseAnnouncementAudioClip('speak')

    when:
    driver.device.currentValues.status = 'playing'

    then:
    driver.shouldUseAnnouncementAudioClip('speak')

    when:
    driver.device.currentValues.transportURI = 'x-sonos-htastream:RINCON_TEST:spdif'
    driver.device.currentValues.audioSourceSignalStatus = 'no-signal'

    then:
    !driver.shouldUseAnnouncementAudioClip('speak')

    when:
    driver.device.currentValues.audioSourceSignalStatus = 'signal'

    then:
    driver.shouldUseAnnouncementAudioClip('speak')
  }

  def "paused AirPlay follower routes speak through the parent audioClip scheduler"() {
    given:
    captureParentAudioClipRequests()
    driver.metaClass.shouldUseAnnouncementAudioClip = { String commandKey = 'speak' -> true }
    driver.metaClass.textToSpeech = { String text, String voice ->
      [uri: 'http://example.test/airplay.mp3', duration: 2] as LinkedHashMap
    }
    driver.device.currentValues.putAll([isGrouped: 'on', isGroupCoordinator: 'off'])
    driver.device.currentValues.transportURI = 'airplay:current-stream'
    driver.device.dataValues.capabilities = 'AUDIO_CLIP'
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([speak: 'automatic'])
    driver.device.currentValues.status = 'paused'

    when:
    driver.devicePlayText('AirPlay clip test', 1G, null)

    then:
    Map request = playerRequestMessages().find { Map entry -> entry.action == 'enqueueAudioClip' }
    request.args.uri == 'http://example.test/airplay.mp3'
    request.args.priority == 'REGULAR'
  }

  def "before any transport is observed, AirPlay detection falls back to the persisted transportURI attribute"() {
    given:
    driver.device.currentValues.transportURI = 'Not Available'
    driver.device.currentValues.status = 'stopped'
    driver.device.currentValues.transportStatus = 'stopped'
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([speak: 'automatic'])

    expect:
    !driver.isAirPlayAudioSource(driver.device.currentValue('transportURI')?.toString())
    !driver.shouldUseAnnouncementAudioClip('speak')

    when:
    driver.device.currentValues.transportURI = 'airplay:current-stream'

    then:
    driver.isAirPlayAudioSource(driver.device.currentValue('transportURI')?.toString())
    driver.shouldUseAnnouncementAudioClip('speak')
  }

  // ---------------------------------------------------------------------------
  // Internal playback source: announcement policy follows the AVTransport source this player classified, never what
  // the published audioSource attribute shows.
  // ---------------------------------------------------------------------------

  String sourceClassDidl(String upnpClass) {
    String didl = '<DIDL-Lite xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">' +
      "<item><upnp:class>object.item.audioItem.${upnpClass}</upnp:class></item></DIDL-Lite>"
    return StringEscapeUtils.escapeXml10(didl)
  }

  void observeTransportSource(String transportUri, String upnpClass = null, String trackUri = null) {
    String body = '<AVTransportURI val="' + StringEscapeUtils.escapeXml10(transportUri) + '"/>'
    if(upnpClass) { body += '<AVTransportURIMetaData val="' + sourceClassDidl(upnpClass) + '"/>' }
    if(trackUri) { body += '<CurrentTrackURI val="' + StringEscapeUtils.escapeXml10(trackUri) + '"/>' }
    driver.handleAvtNotification(avtBody(body))
  }

  def "automatic announcement policy follows the classified #kind source when the audioSource attribute disagrees"() {
    given:
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> }) }
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([speak: 'automatic'])
    if(tosLink != null) { driver.runtimeState.htControlTosLinkConnected = tosLink }
    observeTransportSource(transportUri, upnpClass)
    // Script-level sendEvent is captured, not applied; publish the observed signal status like the hub would.
    driver.device.currentValues.audioSourceSignalStatus =
        driver.events.findAll { Map event -> event.name == 'audioSourceSignalStatus' }.last().value
    driver.device.currentValues.audioSource = conflictingAttribute
    driver.device.currentValues.transportURI = conflictingAttribute
    driver.device.currentValues.status = status
    driver.device.currentValues.transportStatus = status == 'playing' ? 'playing' : 'stopped'

    expect:
    driver.getPlaybackSourceUri() == transportUri
    driver.isCurrentAirPlayAudioSource() == airPlay
    driver.shouldUseAnnouncementAudioClip('speak') == useClip

    where:
    kind               | transportUri                          | upnpClass                | tosLink | status    | conflictingAttribute                     || airPlay | useClip
    'AirPlay'          | 'x-sonos-vli:RINCON_TEST:1,airplay:x' | 'linein.airplay'         | null    | 'paused'  | 'x-rincon-queue:RINCON_TEST#0'           || true    | true
    'queue'            | 'x-rincon-queue:RINCON_TEST#0'        | null                     | null    | 'paused'  | 'x-sonos-vli:RINCON_TEST:1,airplay:x'    || false   | false
    'HDMI with signal' | 'x-sonos-htastream:RINCON_TEST:spdif' | 'linein.homeTheater'     | '1'     | 'stopped' | 'x-rincon-queue:RINCON_TEST#0'           || false   | true
    'HDMI no signal'   | 'x-sonos-htastream:RINCON_TEST:spdif' | 'linein.homeTheater'     | '0'     | 'playing' | 'x-rincon-queue:RINCON_TEST#0'           || false   | false
    'radio'            | 'x-sonosapi-stream:s123?sid=254'      | null                     | null    | 'playing' | 'x-sonos-htastream:RINCON_TEST:spdif'    || false   | true
  }

  def "derived source values ride in the notification's own parent call, each under a newer stamp"() {
    given:
    List<Map> received = []
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence ->
      received << [events: events.collect { Map event -> new LinkedHashMap(event) }, sequence: sequence as Long]
    }) }
    Closure derived = { Map payload -> payload.events.findAll { Map event -> event.containsKey('sequence') } }
    Closure sourceReports = { -> received.findAll { Map payload -> payload.events.any { Map event -> event.name == 'playbackSourceUri' } } }

    when: 'a radio station starts and Sonos reports its track URI separately from the transport URI'
    observeTransportSource('x-sonosapi-stream:r%3a407457?sid=268&flags=8232&sn=27', null, 'aac://stream.example.test/jazzfm91')
    Map report = sourceReports()[0]

    then: 'one parent call; the derived values carry a sequence newer than the notification that carried them'
    received.size() == 1
    derived(report).collect { Map event -> [name: event.name, value: event.value] } == [
      [name: 'audioSource', value: 'aac://stream.example.test/jazzfm91'],
      [name: 'transportURI', value: 'x-sonosapi-stream:r%3a407457?sid=268&flags=8232&sn=27'],
      [name: 'currentStationName', value: 'Not Available'],
      [name: 'playbackSourceUri', value: 'x-sonosapi-stream:r%3a407457?sid=268&flags=8232&sn=27']
    ]
    derived(report).every { Map event -> (event.sequence as Long) > report.sequence }
    report.events.findAll { Map event -> !event.containsKey('sequence') }.every { Map event -> !(event.name in ['audioSource', 'playbackSourceUri']) }

    when: 'the next track plays on the same station'
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="aac://stream.example.test/jazzfm91?next"/>'))

    then: 'one call, and only the changed track URI is resent; the unchanged source is not'
    received.size() == 2
    derived(received.last()).collect { Map event -> [name: event.name, value: event.value] } ==
      [[name: 'audioSource', value: 'aac://stream.example.test/jazzfm91?next']]

    when: 'the user switches to the queue'
    observeTransportSource('x-rincon-queue:RINCON_TEST#0')

    then:
    sourceReports().size() == 2
    sourceReports()[1].events.find { Map event -> event.name == 'playbackSourceUri' }.value == 'x-rincon-queue:RINCON_TEST#0'
    driver.getPlaybackSourceUri() == 'x-rincon-queue:RINCON_TEST#0'
  }

  def "derived values from a notification that a follower transition overtook never reach the app"() {
    given: 'a coordinator notification has merged and derived its values but has not sent them yet'
    List<Map> sent = []
    driver.metaClass.getParent = { -> new Expando(
      putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> sent.addAll(events) },
      requestCoordinatorEvents: { String rincon, String dni -> }) }
    Map stamp = driver.stampParentPayload([:])
    Map followerStamp = driver.stampParentPayload([:])
    Map derivedStamp = driver.stampParentPayload([:])

    and: 'the follower notification, observed after it but before its values were derived, is processed first'
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon:RINCON_COORD01400"/>'), followerStamp)
    sent.clear()

    when: 'the stalled coordinator notification finally sends'
    driver.sendAvtToParent([[name: 'status', value: 'playing']], [:], false, stamp,
      [[name: 'audioSource', value: 'aac://old/coordinator-era']], derivedStamp)

    then:
    sent.isEmpty()
  }

  def "a follower forgets its classified source and falls back to the persisted attribute"() {
    given:
    driver.metaClass.getParent = { -> new Expando(putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> },
      requestCoordinatorEvents: { String rincon, String dni -> }) }
    observeTransportSource('x-sonos-vli:RINCON_TEST:1,airplay:x', 'linein.airplay')
    driver.device.currentValues.transportURI = 'x-rincon-queue:RINCON_TEST#0'
    assert driver.getPlaybackSourceUri() == 'x-sonos-vli:RINCON_TEST:1,airplay:x'

    when:
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon:RINCON_COORD01400"/>'))

    then:
    driver.runtimeState.playbackSourceUri == null
    driver.getPlaybackSourceUri() == 'x-rincon-queue:RINCON_TEST#0'
  }

  def "player initialization clears the classified source so the next transport is resent"() {
    given:
    driver.runtimeState.playbackSourceUri = 'x-rincon-queue:RINCON_TEST#0'

    when:
    driver.preparePlayerInitializationTimed(false)

    then:
    driver.runtimeState.playbackSourceUri == null
  }

  def "with no transport observed, takeover detection falls back to the persisted source for a playing player"() {
    given:
    driver.runtimeState.remove('lastTransportPlaybackSnapshot')
    driver.runtimeState.playbackState = 'PLAYBACK_STATE_PLAYING'

    when:
    driver.device.currentValues.transportURI = 'http://example.test/tts.mp3'

    then: 'the announcement itself is not a takeover'
    !driver.isExternalPlaybackActive('http://example.test/tts.mp3')

    when:
    driver.device.currentValues.transportURI = 'https://music.example.test/external.mp3'

    then:
    driver.isExternalPlaybackActive('http://example.test/tts.mp3')

    when: 'the player is idle'
    driver.runtimeState.playbackState = 'PLAYBACK_STATE_IDLE'

    then:
    !driver.isExternalPlaybackActive('http://example.test/tts.mp3')
  }

  def "takeover fallback prefers the classified source over a conflicting persisted transportURI"() {
    given: 'the source is known but no transport snapshot is held'
    driver.runtimeState.remove('lastTransportPlaybackSnapshot')
    driver.runtimeState.playbackState = 'PLAYBACK_STATE_PLAYING'
    driver.runtimeState.playbackSourceUri = 'http://example.test/tts.mp3'
    driver.device.currentValues.transportURI = 'https://music.example.test/track-uri.mp3'

    expect:
    !driver.isExternalPlaybackActive('http://example.test/tts.mp3')
  }

  // ---------------------------------------------------------------------------
  // Public source attributes: audioSource (track URI, as in 0.11.7), transportURI and currentStationName, derived from
  // the merged transport snapshot and delivered through the app like the other AVT attributes.
  // ---------------------------------------------------------------------------

  String radioDidl(String title, String upnpClass = 'object.item.audioItem.audioBroadcast') {
    String didl = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="R:0/0/0">' +
      "<dc:title>${title}</dc:title><upnp:class>${upnpClass}</upnp:class></item></DIDL-Lite>"
    return StringEscapeUtils.escapeXml10(didl)
  }

  Map<String, Object> latestSourceValues(List<Map> sent) {
    Map<String, Object> values = [:]
    sent.each { Map event -> if(event.name in ['audioSource', 'transportURI', 'currentStationName']) { values[event.name] = event.value } }
    return values
  }

  def "radio playback publishes the stream URI as audioSource, the Sonos URI as transportURI and the station name"() {
    given:
    List<Map> sent = captureParentAvtEvents()

    when:
    driver.handleAvtNotification(avtBody(
      '<AVTransportURI val="x-sonosapi-stream:r%3a407457?sid=268&amp;flags=8232&amp;sn=27"/>' +
      '<AVTransportURIMetaData val="' + radioDidl('JAZZ.FM91') + '"/>' +
      '<CurrentTrackURI val="aac://https://stream.example.test/jazzfm91.aac"/>'))

    then:
    latestSourceValues(sent) == [
      audioSource: 'aac://https://stream.example.test/jazzfm91.aac',
      transportURI: 'x-sonosapi-stream:r%3a407457?sid=268&flags=8232&sn=27',
      currentStationName: 'JAZZ.FM91'
    ]
    !driver.events.any { Map event -> event.name in ['audioSource', 'transportURI', 'currentStationName'] }
  }

  def "the station name stays through song changes and clears when the transport leaves the station"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-stream:s1"/>' +
      '<AVTransportURIMetaData val="' + radioDidl('JAZZ.FM91') + '"/>' + '<CurrentTrackURI val="aac://jazz/1"/>'))
    sent.clear()

    when: 'the next song plays on the same station'
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="aac://jazz/2"/>'))

    then: 'only the track URI changed'
    sent*.name.findAll { it in ['audioSource', 'transportURI', 'currentStationName'] } == ['audioSource']

    when: 'Sonos repeats the same transport URI without its metadata'
    sent.clear()
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-stream:s1"/>'))

    then: 'the station is kept'
    !sent.any { Map event -> event.name == 'currentStationName' }

    when: 'a new station is reported before its metadata'
    sent.clear()
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-stream:s2"/>'))

    then: 'the previous station metadata is not reused for it'
    latestSourceValues(sent).currentStationName == 'Not Available'
    latestSourceValues(sent).transportURI == 'x-sonosapi-stream:s2'

    when: 'its metadata arrives'
    sent.clear()
    driver.handleAvtNotification(avtBody('<AVTransportURIMetaData val="' + radioDidl('Classic 96') + '"/>'))

    then:
    latestSourceValues(sent).currentStationName == 'Classic 96'

    when: 'the user switches to the queue'
    sent.clear()
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/>' +
      '<AVTransportURIMetaData val=""/>' + '<CurrentTrackURI val="x-sonos-http:song-a.mp4"/>'))

    then:
    latestSourceValues(sent) == [audioSource: 'x-sonos-http:song-a.mp4', transportURI: 'x-rincon-queue:RINCON_TEST#0',
      currentStationName: 'Not Available']
  }

  def "the station name comes from enqueued radio metadata when the transport metadata has no title"() {
    given:
    List<Map> sent = captureParentAvtEvents()

    when:
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-hls:station-7"/>' +
      '<AVTransportURIMetaData val=""/>' + '<EnqueuedTransportURI val="x-sonosapi-hls:station-7"/>' +
      '<EnqueuedTransportURIMetaData val="' + radioDidl('Station Seven', 'object.item.audioItem.audioBroadcast.#station') + '"/>'))

    then:
    latestSourceValues(sent).currentStationName == 'Station Seven'
  }

  def "older station metadata processed after a newer station URI is not attributed to the new station"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    Map first = driver.stampParentPayload([:])
    Map older = driver.stampParentPayload([:])
    Map newer = driver.stampParentPayload([:])
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-stream:s1"/>' +
      '<AVTransportURIMetaData val="' + radioDidl('JAZZ.FM91') + '"/>'), first)

    when: 'the newer station URI is processed first, then the older metadata for the first station'
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-stream:s2"/>'), newer)
    driver.handleAvtNotification(avtBody('<AVTransportURIMetaData val="' + radioDidl('JAZZ.FM91 Late') + '"/>'), older)

    then:
    latestSourceValues(sent).transportURI == 'x-sonosapi-stream:s2'
    latestSourceValues(sent).currentStationName == 'Not Available'
  }

  def "older track metadata processed after a newer track URI is not attributed to the new track"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    Map first = driver.stampParentPayload([:])
    Map older = driver.stampParentPayload([:])
    Map newer = driver.stampParentPayload([:])
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/>' +
      '<CurrentTrackURI val="x-sonos-http:song-a.mp4"/>' +
      '<CurrentTrackMetaData val="' + trackDataDidl('Song A', 'Artist A', 'Album A', '/art/a') + '"/>'), first)

    when: 'the next track URI is processed first, then older metadata for the first track'
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="x-sonos-http:song-b.mp4"/>'), newer)
    driver.handleAvtNotification(avtBody('<CurrentTrackMetaData val="' +
      trackDataDidl('Song A Late', 'Artist A', 'Album A', '/art/a') + '"/>'), older)

    then:
    trackDataFieldsSent(sent).last() == [:]
  }

  def "station metadata processed after a repeat of the same station URI still names the station"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    Map uri = driver.stampParentPayload([:])
    Map metadata = driver.stampParentPayload([:])
    Map repeat = driver.stampParentPayload([:])

    when:
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-stream:s1"/>'), uri)
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-stream:s1"/>'), repeat)
    driver.handleAvtNotification(avtBody('<AVTransportURIMetaData val="' + radioDidl('JAZZ.FM91') + '"/>'), metadata)

    then:
    latestSourceValues(sent).currentStationName == 'JAZZ.FM91'
  }

  def "track metadata processed after a repeat of the same track URI is still used"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    Map uri = driver.stampParentPayload([:])
    Map metadata = driver.stampParentPayload([:])
    Map repeat = driver.stampParentPayload([:])

    when:
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/>' +
      '<CurrentTrackURI val="x-sonos-http:song-a.mp4"/>'), uri)
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="x-sonos-http:song-a.mp4"/>'), repeat)
    driver.handleAvtNotification(avtBody('<CurrentTrackMetaData val="' +
      trackDataDidl('Song A', 'Artist A', 'Album A', '/art/a') + '"/>'), metadata)

    then:
    trackDataFieldsSent(sent).last().name == 'Song A'
  }

  def "station name is #expected for title #title, class #upnpClass on #transportUri"() {
    expect:
    driver.stationTitleFromMetadata([title: title, class: upnpClass], transportUri) == expected

    where:
    title                    | upnpClass                                  | transportUri                    || expected
    'JAZZ.FM91'              | 'object.item.audioItem.audioBroadcast'     | 'x-sonosapi-stream:s1'          || 'JAZZ.FM91'
    'JAZZ.FM91'              | null                                       | 'x-rincon-mp3radio://jazz/live' || 'JAZZ.FM91'
    'Radio: Hits'            | 'object.item.audioItem.audioBroadcast'     | 'x-sonosapi-stream:s1'          || 'Radio: Hits'
    'x-sonosapi-stream:s1'   | 'object.item.audioItem.audioBroadcast'     | 'x-sonosapi-stream:s1'          || null
    'aac://jazz/live'        | 'object.item.audioItem.audioBroadcast'     | 'x-sonosapi-stream:s1'          || null
    'Greatest Hits'          | 'object.container.album.musicAlbum'        | 'x-rincon-queue:RINCON_TEST#0'  || null
    'Song Title'             | 'object.item.audioItem.musicTrack'         | 'x-sonos-http:song.mp4'         || null
    '  '                     | 'object.item.audioItem.audioBroadcast'     | 'x-sonosapi-stream:s1'          || null
  }

  def "audioSource is the track URI, made absolute when relative, else the transport URI"() {
    expect:
    driver.deriveAudioSource(snapshot, 'http://192.0.2.10:1400') == expected
    driver.deriveTransportUri(snapshot) == transport

    where:
    snapshot                                                          || expected                                   | transport
    [currentUri: 'x-sonosapi-stream:s1', trackUri: 'aac://jazz/live'] || 'aac://jazz/live'                          | 'x-sonosapi-stream:s1'
    [currentUri: 'x-file-cifs://nas/a.mp3', trackUri: '/getaa?u=a']  || 'http://192.0.2.10:1400/getaa?u=a'         | 'x-file-cifs://nas/a.mp3'
    [currentUri: 'x-sonos-htastream:RINCON_TEST:spdif']               || 'x-sonos-htastream:RINCON_TEST:spdif'      | 'x-sonos-htastream:RINCON_TEST:spdif'
    [currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: '']        || 'x-rincon-queue:RINCON_TEST#0'             | 'x-rincon-queue:RINCON_TEST#0'
    [currentUri: '', trackUri: '']                                    || 'Not Available'                            | 'Not Available'
    [trackUri: 'x-sonos-http:song.mp4']                               || 'x-sonos-http:song.mp4'                    | null
    [transportState: 'PLAYING']                                       || null                                       | null
  }

  def "a notification without transport fields after a code save publishes nothing it has not observed"() {
    given:
    List<Map> sent = captureParentAvtEvents()

    when:
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="x-sonos-http:song-b.mp4"/>'))

    then:
    latestSourceValues(sent) == [audioSource: 'x-sonos-http:song-b.mp4']
  }

  def "the upgrade copies the old transport-oriented audioSource into transportURI once"() {
    given:
    driver.device.currentValues.audioSource = 'x-sonos-vli:RINCON_TEST:1,airplay:x'

    when:
    driver.seedTransportUriFromAudioSource()

    then:
    driver.device.currentValues.transportURI == 'x-sonos-vli:RINCON_TEST:1,airplay:x'
    driver.isCurrentAirPlayAudioSource()

    when: 'an existing transportURI is never overwritten'
    driver.device.currentValues.audioSource = 'aac://jazz/live'
    driver.seedTransportUriFromAudioSource()

    then:
    driver.device.currentValues.transportURI == 'x-sonos-vli:RINCON_TEST:1,airplay:x'
  }

  def "the upgrade seed skips a player whose audioSource already carries the new meaning"() {
    given:
    driver.device.currentValues.audioSource = audioSource
    driver.runtimeState.lastTransportPlaybackSnapshot = [trackUri: 'aac://jazz/live']

    when:
    driver.seedTransportUriFromAudioSource()

    then:
    driver.device.currentValues.transportURI == null

    where:
    audioSource << ['aac://jazz/live', 'x-sonos-vli:RINCON_TEST:1,airplay:x']
  }

  def "the persistence prune keeps the new source attributes"() {
    expect:
    driver.ACTIVE_PLAYER_CURRENT_STATE_ATTRIBUTES.containsAll(['audioSource', 'transportURI', 'currentStationName'])
  }

  // ---------------------------------------------------------------------------
  // trackData: the 0.11.7 fields, derived from the merged snapshot and handed to the app as internal data.
  // ---------------------------------------------------------------------------

  String trackDataDidl(String title, String creator, String album, String art) {
    String didl = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
      'xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">' +
      "<item id=\"-1\"><dc:title>${title}</dc:title><dc:creator>${creator}</dc:creator><upnp:album>${album}</upnp:album>" +
      "<upnp:albumArtURI>${StringEscapeUtils.escapeXml10(art)}</upnp:albumArtURI><upnp:class>object.item</upnp:class></item></DIDL-Lite>"
    return StringEscapeUtils.escapeXml10(didl)
  }

  List<Map> trackDataFieldsSent(List<Map> sent) {
    sent.findAll { Map event -> event.name == 'trackDataFields' }*.value
  }

  def "trackData.audioSource labels #uri as #label"() {
    expect:
    driver.classifyTrackDataSource(uri) == label

    where:
    uri                                                         || label
    null                                                        || 'None'
    ''                                                          || 'None'
    'x-file-cifs://nas/music/a.mp3'                             || 'Library'
    'x-sonosapi-stream:r%3a407457?sid=268&flags=8232&sn=27'     || 'Radio'
    'x-sonosapi-radio:station?sid=236'                          || 'Radio'
    'x-sonosapi-hls:live?sid=303'                               || 'Radio'
    'x-rincon-mp3radio://stream.example.test/live'              || 'Radio'
    'aac://https://stream.example.test/jazz.aac'                || 'Radio'
    'hls-radio://stream.example.test/live.m3u8'                 || 'Radio'
    'x-sonos-http:sonos%3aradio.mp3?sid=303'                    || 'Radio'
    'https://example.test/track.mp3'                            || 'File'
    'x-rincon-stream:RINCON_TEST01400'                          || 'LineIn'
    'x-sonos-htastream:RINCON_TEST01400:spdif'                  || 'TV'
    'x-sonos-vli:RINCON_TEST01400:1,airplay:abc'                || 'Airplay'
    'x-sonos-vli:RINCON_TEST01400:2,spotify:abc'                || 'Spotify'
    'x-rincon-queue:RINCON_TEST01400#0'                         || 'Sonos Q'
    'x-sonos-http:song%3a1.mp4?sid=204'                         || null
  }

  def "radio playback hands the app the 0.11.7 trackData fields in their original order"() {
    given:
    List<Map> sent = captureParentAvtEvents()

    when:
    driver.handleAvtNotification(avtBody(
      '<TransportState val="PLAYING"/><CurrentTrack val="1"/>' +
      '<AVTransportURI val="x-sonosapi-stream:s1?sid=254"/>' +
      '<AVTransportURIMetaData val="' + radioDidl('JAZZ.FM91') + '"/>' +
      '<EnqueuedTransportURI val="x-sonosapi-stream:s1?sid=254"/>' +
      '<EnqueuedTransportURIMetaData val="' + radioDidl('JAZZ.FM91') + '"/>' +
      '<CurrentTrackURI val="aac://https://stream.example.test/jazzfm91.aac"/>' +
      '<CurrentTrackMetaData val="' + trackDataDidl('Take Five', 'Dave Brubeck Quartet', 'Time Out', '/getaa?s=1&u=x') + '"/>'))
    Map fields = trackDataFieldsSent(sent).last()

    then:
    fields.keySet() as List == ['audioSource', 'station', 'name', 'artist', 'album', 'albumArtUrl', 'trackNumber', 'status',
      'uri', 'trackUri', 'transportUri', 'enqueuedUri', 'metaData', 'trackMetaData']
    fields.subMap(['audioSource', 'station', 'name', 'artist', 'album', 'albumArtUrl', 'trackNumber', 'status', 'uri',
      'trackUri', 'transportUri', 'enqueuedUri']) == [
      audioSource: 'Radio', station: 'JAZZ.FM91', name: 'Take Five', artist: 'Dave Brubeck Quartet', album: 'Time Out',
      albumArtUrl: 'http://192.168.1.50:1400/getaa?s=1&u=x', trackNumber: '1', status: 'playing',
      uri: 'x-sonosapi-stream:s1?sid=254', trackUri: 'aac://https://stream.example.test/jazzfm91.aac',
      transportUri: 'x-sonosapi-stream:s1?sid=254', enqueuedUri: 'x-sonosapi-stream:s1?sid=254']
    fields.trackMetaData.contains('Take Five')
    fields.metaData.contains('JAZZ.FM91')
    !driver.events.any { Map event -> event.name in ['trackData', 'trackDataFields'] }
  }

  def "a transport state change updates only the trackData status"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/>' +
      '<CurrentTrackURI val="x-sonos-http:a.mp4"/><CurrentTrackMetaData val="' + trackDataDidl('A', 'B', 'C', 'https://art.test/a.jpg') + '"/>'))
    Map before = trackDataFieldsSent(sent).last()
    sent.clear()

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PAUSED_PLAYBACK"/>'))
    Map after = trackDataFieldsSent(sent).last()

    then:
    after.status == 'paused'
    after.findAll { String key, Object value -> key != 'status' } == before.findAll { String key, Object value -> key != 'status' }
    after.albumArtUrl == 'https://art.test/a.jpg'
    after.audioSource == 'Sonos Q'
  }

  def "previous track metadata never describes a new source"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/>' +
      '<CurrentTrackURI val="x-sonos-http:a.mp4"/><CurrentTrackMetaData val="' + trackDataDidl('A', 'B', 'C', '') + '"/>'))
    sent.clear()

    when: 'Sonos repeats the same track URI without its metadata'
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="x-sonos-http:a.mp4"/>'))

    then: 'the track is unchanged, so nothing is resent'
    trackDataFieldsSent(sent).isEmpty()

    when: 'the transport moves to another source before its track metadata arrives'
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon-stream:RINCON_TEST01400"/>'))

    then:
    trackDataFieldsSent(sent).last() == [:]

    when: 'the new source reports its track metadata'
    sent.clear()
    driver.handleAvtNotification(avtBody('<CurrentTrackURI val="x-rincon-stream:RINCON_TEST01400"/>' +
      '<CurrentTrackMetaData val="' + trackDataDidl('Line-In', '', '', '') + '"/>'))

    then:
    trackDataFieldsSent(sent).last().name == 'Line-In'
    trackDataFieldsSent(sent).last().audioSource == 'LineIn'
  }

  def "trackData fields are not sent before track metadata has been observed in this code load"() {
    given:
    List<Map> sent = captureParentAvtEvents()

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/>'))

    then:
    trackDataFieldsSent(sent).isEmpty()
  }

  def "a track change through TRANSITIONING sends the trackData fields once, keeping the last stable status"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/>' +
      '<CurrentTrackURI val="x-sonos-http:a.mp4"/><CurrentTrackMetaData val="' + trackDataDidl('A', 'B', 'C', '') + '"/>'))
    sent.clear()

    when: 'Sonos reports the next track while transitioning, then playing'
    driver.handleAvtNotification(avtBody('<TransportState val="TRANSITIONING"/><CurrentTrackURI val="x-sonos-http:b.mp4"/>' +
      '<CurrentTrackMetaData val="' + trackDataDidl('Next', 'B', 'C', '') + '"/>'))
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/>'))

    then:
    trackDataFieldsSent(sent).size() == 1
    trackDataFieldsSent(sent)[0].name == 'Next'
    trackDataFieldsSent(sent)[0].status == 'playing'
  }

  def "Sonos connection-status tokens in the track metadata never produce another trackData"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    Closure didl = { String streamContent ->
      String raw = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" ' +
        'xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">' +
        "<item id=\"-1\"><r:streamContent>${streamContent}</r:streamContent><dc:title>Largo</dc:title>" +
        '<upnp:class>object.item.audioItem.musicTrack</upnp:class></item></DIDL-Lite>'
      StringEscapeUtils.escapeXml10(raw)
    }
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/><AVTransportURI val="x-rincon-queue:RINCON_TEST#0"/>' +
      '<CurrentTrackURI val="x-sonos-http:b.mp4"/><CurrentTrackMetaData val="' + didl('') + '"/>'))
    sent.clear()

    when: 'Sonos flips the stream status while the track starts'
    driver.handleAvtNotification(avtBody('<CurrentTrackMetaData val="' + didl('ZPSTR_CONNECTING') + '"/>'))
    driver.handleAvtNotification(avtBody('<CurrentTrackMetaData val="' + didl('') + '"/>'))

    then:
    trackDataFieldsSent(sent).isEmpty()

    when: 'radio now-playing text is real content'
    driver.handleAvtNotification(avtBody('<CurrentTrackMetaData val="' + didl('Joel Bracken - We See') + '"/>'))

    then:
    trackDataFieldsSent(sent).size() == 1
    trackDataFieldsSent(sent)[0].trackMetaData.contains('Joel Bracken - We See')
  }

  def "connection-status tokens are removed from the raw track metadata: #input"() {
    expect:
    driver.stripTransientStreamContent(input) == expected

    where:
    input                                                            || expected
    null                                                             || null
    '<r:streamContent>ZPSTR_CONNECTING</r:streamContent><x/>'        || '<r:streamContent></r:streamContent><x/>'
    '<r:streamContent>ZPSTR_BUFFERING</r:streamContent>'             || '<r:streamContent></r:streamContent>'
    '<r:streamContent>Artist - Song</r:streamContent>'               || '<r:streamContent>Artist - Song</r:streamContent>'
    '<dc:title>ZPSTR_CONNECTING</dc:title>'                          || '<dc:title>ZPSTR_CONNECTING</dc:title>'
  }

  def "a metadata-only notification after a code save sends no trackData fields"() {
    given:
    List<Map> sent = captureParentAvtEvents()

    when: 'a radio title update arrives before any transport URI was observed in this code load'
    driver.handleAvtNotification(avtBody('<CurrentTrackMetaData val="' + trackDataDidl('Song', 'Artist', '', '') + '"/>'))

    then:
    trackDataFieldsSent(sent).isEmpty()
  }

  def "before transportURI is published, the persisted source is the transport URI the previous version kept in audioSource"() {
    given:
    driver.runtimeState.remove('playbackSourceUri')
    driver.device.currentValues.remove('transportURI')
    driver.device.currentValues.audioSource = 'x-sonos-vli:RINCON_TEST:1,airplay:x'

    expect:
    driver.getPlaybackSourceUri() == 'x-sonos-vli:RINCON_TEST:1,airplay:x'
    driver.isCurrentAirPlayAudioSource()

    when:
    driver.device.currentValues.transportURI = 'x-rincon-queue:RINCON_TEST#0'

    then:
    driver.getPlaybackSourceUri() == 'x-rincon-queue:RINCON_TEST#0'
  }

  def "empty current track metadata produces empty trackData fields"() {
    given:
    List<Map> sent = captureParentAvtEvents()

    when:
    driver.handleAvtNotification(avtBody('<AVTransportURI val=""/><CurrentTrackURI val=""/><CurrentTrackMetaData val=""/>'))

    then:
    trackDataFieldsSent(sent).last() == [:]
  }

  // ---------------------------------------------------------------------------
  // Lifecycle: preference saves, resend after an app restart, follower transitions.
  // ---------------------------------------------------------------------------

  def "saving preferences hands the app the new preferences before asking it to republish, and clears disabled track data"() {
    given:
    List<String> calls = []
    driver.metaClass.getParent = { -> new Expando(
      playerPreferencesUpdated: { Map payload -> calls << "preferences:disableTrackDataEvents=${payload.preferences.disableTrackDataEvents}".toString() },
      playerAppRequest: { Map payload -> calls << "request:${payload.action}".toString(); true }) }
    driver.settings.disableTrackDataEvents = true
    driver.device.currentValues.trackData = '{"name":"Old"}'

    when:
    driver.updated()

    then:
    calls.findAll { String call -> call.startsWith('preferences:') || call == 'request:needCurrentlyPlayingStates' } ==
      ['preferences:disableTrackDataEvents=true', 'request:needCurrentlyPlayingStates']
    driver.device.currentValues.trackData == '{}'
  }

  def "a resend for a restarted app includes the source attributes and the trackData fields"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/>' +
      '<AVTransportURI val="x-sonosapi-stream:s1"/><AVTransportURIMetaData val="' + radioDidl('JAZZ.FM91') + '"/>' +
      '<CurrentTrackURI val="aac://jazz/live"/><CurrentTrackMetaData val="' + trackDataDidl('Take Five', 'Brubeck', 'Time Out', '') + '"/>'))
    sent.clear()

    when:
    driver.resendAvtSnapshot()

    then:
    sent*.name.containsAll(['audioSource', 'transportURI', 'currentStationName', 'trackDataFields', 'playbackSourceUri'])
    latestSourceValues(sent) == [audioSource: 'aac://jazz/live', transportURI: 'x-sonosapi-stream:s1', currentStationName: 'JAZZ.FM91']
    trackDataFieldsSent(sent).last().name == 'Take Five'
  }

  def "a player that joins a group forgets its station and track bindings and reports a full set when it leaves"() {
    given:
    List<Map> sent = captureParentAvtEvents()
    driver.metaClass.getParent = { -> new Expando(
      putAvtEvents: { String dni, List<Map> events, Object epoch, Object sequence -> sent.addAll(events.collect { new LinkedHashMap(it) }) },
      requestCoordinatorEvents: { String rincon, String dni -> }) }
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-stream:s1"/><AVTransportURIMetaData val="' +
      radioDidl('JAZZ.FM91') + '"/><CurrentTrackURI val="aac://jazz/live"/><CurrentTrackMetaData val="' +
      trackDataDidl('Take Five', 'Brubeck', 'Time Out', '') + '"/>'))

    when: 'it follows another coordinator'
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-rincon:RINCON_COORD01400"/>'))

    then:
    ['stationBinding', 'trackMetadataBinding', 'metadataParseCache', 'lastTransportPlaybackSnapshot', 'avtSentValues'].every { String key ->
      !driver.runtimeState.containsKey(key)
    }

    when: 'it leaves the group and reports the same station again'
    sent.clear()
    driver.handleAvtNotification(avtBody('<AVTransportURI val="x-sonosapi-stream:s1"/><AVTransportURIMetaData val="' +
      radioDidl('JAZZ.FM91') + '"/><CurrentTrackURI val="aac://jazz/live"/><CurrentTrackMetaData val="' +
      trackDataDidl('Take Five', 'Brubeck', 'Time Out', '') + '"/>'))

    then: 'every derived value is sent again, because the app showed the coordinator\'s values while it followed'
    latestSourceValues(sent) == [audioSource: 'aac://jazz/live', transportURI: 'x-sonosapi-stream:s1', currentStationName: 'JAZZ.FM91']
    trackDataFieldsSent(sent).last().station == 'JAZZ.FM91'
  }

  def "fallback announcements treat zero as omitted and minus one as explicit zero"() {
    given:
    List<BigDecimal> volumes = []
    driver.metaClass.getParent = { -> null }
    driver.metaClass.textToSpeech = { String text, String voice -> [uri: 'http://example.test/tts.mp3', duration: 2] as LinkedHashMap }
    driver.metaClass.componentPlayTextNoRestoreLocal = { String text, BigDecimal level, String voice -> volumes.add(level) }
    driver.metaClass.componentPlayStreamWithRestoreLocal = { String uri, Integer duration, BigDecimal level -> volumes.add(level) }
    driver.device.currentValues.volume = 5
    driver.settings.ttsBoostAmount = 10

    when:
    driver.invokeMethod(command, ['zero', requestedVolume, null] as Object[])

    then:
    volumes == [expectedVolume]

    where:
    command                  | requestedVolume | expectedVolume
    'speak'                  | 0               | 15G
    'devicePlayTextNoRestore'| 0               | 15G
    'speak'                  | -1G             | 0G
    'devicePlayTextNoRestore'| -1G             | 0G
  }

  def "direct stream announcement volume uses the coordinator group level and boost"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'on', isGroupCoordinator: 'on', groupVolume: 10, volume: 40])
    driver.settings.ttsBoostAmount = 4

    expect:
    driver.getAnnouncementVolume(null, true) == 14
    driver.getAnnouncementVolume(5G, true) == 9
    driver.getAnnouncementVolume(-1G, true) == 0
  }

  def "local stream playback applies explicit zero volume"() {
    given:
    List<BigDecimal> volumes = []
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level -> volumes.add(level) }
    driver.metaClass.setAVTransportURIAndPlay = { String uri -> }
    driver.metaClass.setAVTransportURI = { String uri -> }
    driver.metaClass.textToSpeech = { String text, String voice -> [uri: 'http://example.test/zero.mp3'] as LinkedHashMap }

    when:
    driver.invokeMethod(command, ['http://example.test/zero.mp3', 0G] as Object[])

    then:
    volumes == [0G]

    where:
    command << ['componentPlayTextNoRestoreLocal', 'componentLoadStreamUrlLocal', 'componentSetStreamUrlLocal']
  }

  def "public playback commands treat zero as unspecified and minus one as explicit zero"() {
    given:
    List<BigDecimal> appliedVolumes = []
    driver.metaClass.getParent = { -> null }
    driver.metaClass.componentSetGroupLevelLocal = { BigDecimal level -> appliedVolumes.add(level) }
    driver.metaClass.setAVTransportURIAndPlay = { String uri -> }
    driver.device.dataValues.capabilities = ''
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', transportState: 'STOPPED'
    ]

    when:
    driver.playTrack('http://example.test/track.mp3', 0)
    driver.playHighPriorityTrack('http://example.test/announcement.mp3', 0)

    then:
    appliedVolumes.isEmpty()

    when:
    driver.playTrack('http://example.test/track.mp3', -1G)
    driver.playHighPriorityTrack('http://example.test/announcement.mp3', -1G)

    then:
    appliedVolumes == [0G, 0G]
  }

  def "stop announcement commands ask the app to cancel the active clip by priority"() {
    given:
    captureParentAudioClipRequests()

    when:
    driver.stopAnnouncement()
    driver.stopHighPriorityAnnouncement()
    List<Map> requests = playerRequestMessages().findAll { Map request -> request.action == 'stopAudioClip' }

    then:
    requests*.args.highPriority == [false, true]
  }

  def "cancelAudioClip sends the Sonos cancel command for the clip id"() {
    given:
    List<String> sent = []
    driver.interfaces.webSocket.metaClass.sendMessage = { String message -> sent << message }

    when:
    driver.cancelAudioClip('sonos-clip-9', 'corr-1')

    then:
    sent.size() == 1
    sent[0].contains('cancelAudioClip')
    sent[0].contains('sonos-clip-9')
  }

  def "public optional playback volume normalizer preserves the explicit zero sentinel"() {
    expect:
    driver.normalizePublicPlaybackVolume(input) == expected

    where:
    input | expected
    null  | null
    0     | null
    '0'   | null
    0G    | null
    -1G   | -1G
    12G   | 12G
  }

  def "announcement volume resolves minus one sentinel without changing omitted-volume boost"() {
    expect:
    driver.calculateAnnouncementVolume(requested, 20, 5) == expected

    where:
    requested | expected
    null      | 25
    0G        | 0
    -1G       | 0
    12G       | 17
  }

  def "volume scaling rounds fractional values half up"() {
    expect:
    driver.roundVolume(input) == expected
    driver.calculateAnnouncementVolume(input, 20, 0) == expected

    where:
    input | expected
    12.49G | 12
    12.5G  | 13
    12.51G | 13
  }

  def "AVT event translation contains only fields represented in the payload"() {
    when:
    List<Map> events = driver.buildAvtEvents([
      TransportState: 'STOPPED', CurrentTrack: '0', CurrentTrackURI: '',
      CurrentTrackDuration: '0:00:00', CurrentTrackMetaData: ''
    ], [:])

    then:
    events.collect { Map event -> [event.name, event.value] }.containsAll([
      ['status', 'stopped'], ['transportStatus', 'stopped'], ['currentTrackName', 'Not Available'],
      ['currentArtistName', 'Not Available'], ['currentAlbumName', 'Not Available'],
      ['albumArtURI', 'Not Available'], ['trackDescription', 'Not Available'],
      ['currentTrackNumber', 0], ['currentTrackDuration', '0:00:00']
    ])
    !events.any { Map event -> event.name == 'nextTrackName' }
  }

  def "RC event translation emits only present reported values"() {
    expect:
    driver.buildRcEvents([volumeMaster: 0, muteMaster: 'unmuted', bass: 2]) == [
      [name: 'volume', value: 0], [name: 'level', value: 0], [name: 'mute', value: 'unmuted'], [name: 'bass', value: 2]]
    driver.buildRcEvents([treble: 1]) == [[name: 'treble', value: 1]]
  }

  def "RC XML events go to the parent as sendEvent-ready maps and the driver publishes nothing itself"() {
    when:
    driver.processRenderingControlPayload(
      '<propertyset><property><LastChange>' + StringEscapeUtils.escapeXml10(
      '<Event><InstanceID><Volume channel="Master" val="42"/><Mute channel="Master" val="0"/><Bass val="2"/>' +
      '</InstanceID></Event>') + '</LastChange></property></propertyset>', [epoch: 7L, sequence: 3L])

    then:
    driver.device.events.isEmpty()
    driver.device.currentValues.volume == null
    !driver.scheduled.any { List row -> row[1] == 'relayPlayerReadingToParent' }
    parentPlayerRequests.isEmpty()
    List<Map> sent = parentPlayerUpdates.findAll { Map item -> item.kind == 'rcEvents' }
    sent.size() == 1
    sent[0].dni == driver.device.deviceNetworkId
    sent[0].epoch == 7L
    sent[0].sequence == 3L
    sent[0].events == [[name: 'volume', value: 42], [name: 'level', value: 42], [name: 'mute', value: 'unmuted'],
      [name: 'bass', value: 2]]
  }

  def "an app rollback pauses noisy reports once and a matching Controller resumes with one fresh set of reports"() {
    given:
    String release = driver.SAC_RELEASE
    int checks = 0
    List<Map> delivered = []
    driver.metaClass.getParent = { -> new Expando(
      getCurrentVersion: { -> checks++; release },
      putRcEvents: { String dni, List<Map> events, Object epoch, Object sequence -> delivered.addAll(events) }) }
    String service = 'RenderingControl'
    driver.metaClass.getMapForRaw = { String raw ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': service],
       body: raw.substring(raw.indexOf('<propertyset'))]
    }
    String raw = rcRaw('<Volume channel="Master" val="30"/>')

    when:
    driver.parse(raw)
    release = '0.0.1'
    ['RenderingControl', 'AVTransport', 'GroupRenderingControl'].each { String name ->
      service = name
      100.times { driver.parse(raw) }
    }

    then:
    checks == 2
    delivered*.value == [30, 30]
    driver.logs.count { it.contains('Pausing playback and volume reports') } == 1
    driver.scheduled == [[60, 'recheckControllerVersion', [overwrite: true, data: [delaySeconds: 60]]]]
    driver.device.events.isEmpty()

    when:
    driver.runtimeState.controllerRecheckAt = 1L
    driver.parse(raw)
    driver.runtimeState.controllerRecheckAt = 1L
    release = driver.SAC_RELEASE
    service = 'RenderingControl'
    driver.parse(rcRaw('<Volume channel="Master" val="42"/>'))

    then:
    checks == 4
    delivered*.value == [30, 30, 42, 42]
    driver.logs.count { it.contains('Pausing playback and volume reports') } == 1
    !driver.runtimeState.containsKey('controllerRecheckAt')
    driver.unschedules.count('recheckControllerVersion') == 1
    List<List> resyncs = driver.scheduled.findAll { List row -> row[1] == 'resubscribeReportServices' }
    resyncs.size() == 1
    resyncs[0][0] in 1..10
  }

  def "a speaker that sends nothing after an update still resumes, and a stuck mismatch is rechecked ever less often"() {
    given:
    String release = '0.0.1'
    driver.metaClass.getParent = { -> new Expando(getCurrentVersion: { -> release }) }
    Closure<List<List>> jobs = { String name -> driver.scheduled.findAll { List row -> row[1] == name } }

    when:
    driver.controllerAcceptsReports()
    8.times { driver.recheckControllerVersion(jobs('recheckControllerVersion').last()[2].data as Map) }

    then:
    jobs('recheckControllerVersion')*.get(0) == [60, 120, 240, 480, 900, 900, 900, 900, 900]
    jobs('resubscribeReportServices').isEmpty()
    driver.logs.count { it.contains('Pausing playback and volume reports') } == 1

    when: 'the Controller save lands inside the 15 second window that report-driven checks wait for'
    release = driver.SAC_RELEASE
    driver.scheduled.clear()
    driver.recheckControllerVersion([delaySeconds: 900])
    driver.recheckControllerVersion([delaySeconds: 900])

    then:
    driver.scheduled*.get(1) == ['resubscribeReportServices']
    driver.controllerAcceptsReports()
  }

  def "resuming replaces each report subscription once and leaves other services and queued work alone"() {
    given:
    driver.upnpRequestQueues.clear()
    Map<String, String> held = [renderingControl: 'uuid:rc', groupRenderingControl: 'uuid:grc', avTransport: 'uuid:avt', zgt: 'uuid:zgt']
    held.each { String key, String sid -> driver.setSid(key, sid) }
    driver.claimChangedAvtEvents([[name: 'status', value: 'playing']], 1L)

    when:
    driver.resubscribeReportServices()
    Map queue = driver.upnpRequestQueues.get('SONOS-TEST-DNI')
    List<Map> requests = [queue.active as Map] + (queue.queue as List<Map>)

    then:
    requests.collect { Map request -> [request.operation, request.sidKey, request.capturedSid] } == [
      ['unsubscribe', 'renderingControl', 'uuid:rc'], ['subscribe', 'renderingControl', null],
      ['unsubscribe', 'groupRenderingControl', 'uuid:grc'], ['subscribe', 'groupRenderingControl', null],
      ['unsubscribe', 'avTransport', 'uuid:avt'], ['subscribe', 'avTransport', null]]
    driver.getSid('zgt') == 'uuid:zgt'

    and: 'an unchanged value is sent again, because a Controller save emptied its cache'
    driver.claimChangedAvtEvents([[name: 'status', value: 'playing']], 2L).size() == 1

    cleanup:
    driver.upnpRequestQueues.clear()
  }

  def "a SUBSCRIBE still in flight when reports resume is replaced after it settles"() {
    given:
    driver.upnpRequestQueues.clear()
    driver.subscribeToMrRcEvents()
    driver.getUpnpRetryPending().put('avTransport', Boolean.TRUE)

    when:
    driver.resubscribeReportServices([sidKeys: ['renderingControl', 'avTransport']])
    Map queue = driver.upnpRequestQueues.get('SONOS-TEST-DNI')

    then: 'nothing is merged into the running request, and the pending retry subscribes afresh by itself'
    (queue.queue as List).isEmpty()
    driver.scheduled.findAll { List row -> row[1] == 'resubscribeReportServices' } ==
      [[10, 'resubscribeReportServices', [overwrite: true, data: [sidKeys: ['renderingControl']]]]]

    cleanup:
    driver.upnpRequestQueues.clear()
  }

  def "a player that is not set up leaves its subscriptions to startup"() {
    given:
    driver.upnpRequestQueues.clear()
    driver.runtimeState.remove('playerInitialized')

    when:
    driver.resubscribeReportServices()
    driver.recheckControllerVersion([delaySeconds: 60])

    then:
    driver.upnpRequestQueues.isEmpty()
    driver.scheduled.isEmpty()
  }

  def "RC notifications are stamped in observation order and carry the parsed values"() {
    given:
    String older = rcRaw('<Volume channel="Master" val="30"/>')
    String newer = rcRaw('<Volume channel="Master" val="35"/>')
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'RenderingControl'], body: rawMessage.substring(rawMessage.indexOf('<propertyset'))]
    }

    when: 'the notifications are observed in order, whatever order the app later receives them'
    driver.parse(older)
    driver.parse(newer)

    then:
    List<Map> sent = parentPlayerUpdates.findAll { Map item -> item.kind == 'rcEvents' }
    sent*.sequence == [1L, 2L]
    sent[0].events.find { Map event -> event.name == 'volume' }.value == 30
    sent[1].events.find { Map event -> event.name == 'volume' }.value == 35
    driver.device.events.isEmpty()
  }

  def "an accepted RC notification is stamped before its XML is parsed, so a stalled older one cannot outrank a newer one"() {
    given:
    List<Long> sequenceAtXmlParse = []
    String dni = driver.device.deviceNetworkId
    driver.metaClass.isPlausibleXmlPayload = { String payload ->
      sequenceAtXmlParse << driver.PARENT_SEQUENCE_BY_DNI.get(dni)
      true
    }
    driver.metaClass.getMapForRaw = { String rawMessage ->
      [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'RenderingControl'], body: rawMessage.substring(rawMessage.indexOf('<propertyset'))]
    }

    when:
    driver.parse(rcRaw('<Volume channel="Master" val="30"/>'))
    driver.parse(rcRaw('<Volume channel="Master" val="35"/>'))

    then: 'the number was already taken when XML handling began'
    sequenceAtXmlParse.unique() == [1L, 2L]
    parentPlayerUpdates.findAll { Map item -> item.kind == 'rcEvents' }*.sequence == [1L, 2L]
  }

  def "ignored NOTIFY messages do not consume a sequence number"() {
    given:
    String dni = driver.device.deviceNetworkId
    Long before = driver.PARENT_SEQUENCE_BY_DNI.get(dni) ?: 0L
    driver.metaClass.getMapForRaw = { String rawMessage ->
      rawMessage.contains('empty') ? [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'RenderingControl'], body: ''] :
        rawMessage.contains('unknown') ? [headers: ['NOTIFY /service/test-token HTTP/1.1': '', 'X-SONOS-SERVICETYPE': 'Mystery'], body: '<x/>'] :
        [headers: [:], body: '<x/>']
    }

    when:
    driver.parse('mac:AA:BB:CC:DD:EE:FF\r\nempty')
    driver.parse('mac:AA:BB:CC:DD:EE:FF\r\nunknown')
    driver.parse('mac:AA:BB:CC:DD:EE:FF\r\nnoheaders')

    then:
    (driver.PARENT_SEQUENCE_BY_DNI.get(dni) ?: 0L) == before
  }

  private String rcRaw(String innerXml) {
    'mac:AA:BB:CC:DD:EE:FF\r\nNOTIFY /rc/test-token HTTP/1.1\r\nX-SONOS-SERVICETYPE: RenderingControl\r\n\r\n' +
      '<propertyset><property><LastChange>' + StringEscapeUtils.escapeXml10(
      '<Event><InstanceID>' + innerXml + '</InstanceID></Event>') + '</LastChange></property></propertyset>'
  }

  def "updateBatteryStatus maps topology battery fields onto the child and ignores missing ones"() {
    given:
    driver.settings.createBatteryStatusChildDevice = true
    dwinks.hubitat.stubs.MockDevice child = new dwinks.hubitat.stubs.MockDevice(deviceNetworkId: driver.getBatteryStatusChildDNI())
    driver.children.clear()
    driver.children.add(child)
    driver.metaClass.getTemperatureScale = { -> 'C' }

    when: 'a speaker that is not charging reports every field'
    driver.updateBatteryStatus([BattPct: '55', BattChg: 'NOT_CHARGING', BattTmp: '23'])

    then:
    child.currentValues.battery == [value: 55, unit: '%']
    child.currentValues.powerSource == [value: 'battery']
    child.currentValues.temperature.value == 23

    when: 'only the level is known'
    child.events.clear()
    driver.updateBatteryStatus([BattPct: '54'])

    then: 'nothing else is written, and no temperature is invented'
    child.events*.name == ['battery']

    when: 'there is no child or no data'
    driver.children.clear()
    driver.updateBatteryStatus([BattPct: '54'])
    driver.updateBatteryStatus(null)

    then:
    noExceptionThrown()

    cleanup:
    driver.children.clear()
  }

  def "the app's control sync drives the play-mode switches and leaves unreported ones alone"() {
    given:
    Map<String, dwinks.hubitat.stubs.MockDevice> kids = [
      crossfade: new dwinks.hubitat.stubs.MockDevice(deviceNetworkId: driver.getCrossfadeControlChildDNI()),
      shuffle: new dwinks.hubitat.stubs.MockDevice(deviceNetworkId: driver.getShuffleControlChildDNI()),
      repeatOne: new dwinks.hubitat.stubs.MockDevice(deviceNetworkId: driver.getRepeatOneControlChildDNI()),
      repeatAll: new dwinks.hubitat.stubs.MockDevice(deviceNetworkId: driver.getRepeatAllControlChildDNI())]
    driver.children.clear()
    driver.children.addAll(kids.values())

    when:
    driver.syncControlChildren([currentCrossfadeMode: 'on', currentShuffleMode: 'on', currentRepeatOneMode: 'off', currentRepeatAllMode: 'on'])

    then:
    kids.values()*.currentValue('switch') == ['on', 'on', 'off', 'on']

    when:
    driver.syncControlChildren([currentShuffleMode: 'off'])

    then:
    kids.values()*.currentValue('switch') == ['on', 'off', 'off', 'on']

    cleanup:
    driver.children.clear()
  }

  def "the app's control sync drives the mute, night mode and speech enhancement switches"() {
    given:
    dwinks.hubitat.stubs.MockDevice muteChild = new dwinks.hubitat.stubs.MockDevice(deviceNetworkId: driver.getMuteControlChildDNI())
    dwinks.hubitat.stubs.MockDevice nightChild = new dwinks.hubitat.stubs.MockDevice(deviceNetworkId: driver.getNightModeChildDNI())
    dwinks.hubitat.stubs.MockDevice speechChild = new dwinks.hubitat.stubs.MockDevice(deviceNetworkId: driver.getSpeechEnhancementChildDNI())
    driver.children.clear()
    driver.children.addAll([muteChild, nightChild, speechChild])

    when:
    driver.syncControlChildren([mute: 'muted', nightMode: 'on', speechEnhancement: 'off'])

    then:
    muteChild.currentValue('switch') == 'on'
    nightChild.currentValue('switch') == 'on'
    speechChild.currentValue('switch') == 'off'

    when:
    driver.syncControlChildren([mute: 'unmuted'])

    then:
    muteChild.currentValue('switch') == 'off'
    nightChild.currentValue('switch') == 'on'

    cleanup:
    driver.children.clear()
  }

  def "RC events without any mapped values send nothing to the parent"() {
    when:
    driver.processRenderingControlPayload(
      '<propertyset><property><LastChange>' + StringEscapeUtils.escapeXml10(
      '<Event><InstanceID><Unmapped val="2"/></InstanceID></Event>') + '</LastChange></property></propertyset>',
      [epoch: 7L, sequence: 1L])

    then:
    !parentPlayerUpdates.any { Map item -> item.kind == 'rcEvents' }
  }

  def "exhausted UPnP retries recover automatically on websocket open and health check"() {
    given:
    driver.runtimeState.websocketStatus = 'open'
    driver.setWsSubscriptionValue('audioClip', 'Subscribed')
    driver.setSid('avTransport', 'uuid:sub-initial')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-avTransport', Instant.now().getEpochSecond() + 3600L)

    when: 'a scheduled renewal gets 412 and queues a retry'
    driver.resubscribeToAVTransport()
    rawConnections[0].options.inputReader.call('HTTP/1.1 412 Client Error\r\n\r\n')

    then: 'an active retry is pending so websocketHealthCheck does not duplicate work'
    driver.getSid('avTransport') == null
    driver.getUpnpRetryPending().get('avTransport') == true

    when:
    Integer beforeHealthCheck = rawRequests.size()
    driver.websocketHealthCheck()

    then:
    rawRequests.size() == beforeHealthCheck

    when: 'the remaining two retry attempts fail with 500 and exhaust UPnP_REQUEST_MAX_ATTEMPTS'
    Map retryTwo = driver.scheduled.find { List row -> row[1] == 'retryUpnpAvTransport' }[2].data as Map
    driver.retryUpnpAvTransport(retryTwo)
    rawConnections[1].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')
    Map retryThree = driver.scheduled.findAll { List row -> row[1] == 'retryUpnpAvTransport' }.last()[2].data as Map
    driver.retryUpnpAvTransport(retryThree)
    rawConnections[2].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')

    then: 'avTransport is flagged for recovery and no retry job remains'
    driver.getUpnpRecoveryNeeded().get('avTransport') == true
    driver.getUpnpRetryPending().get('avTransport') == null
    driver.logs.any { String line -> line.contains('retry limit reached') }

    when: 'the primary websocket reconnects'
    driver.runtimeState.websocketStatus = 'closed'
    driver.scheduled.clear()
    driver.webSocketStatus('status: open')

    then: 'repairMissingUpnpSubscriptions is scheduled promptly'
    driver.scheduled.any { List row -> row[0] == 2 && row[1] == 'repairMissingUpnpSubscriptions' }

    when: 'the recovery callback executes against the healthy speaker'
    Integer beforeRepair = rawRequests.size()
    driver.repairMissingUpnpSubscriptions()

    then:
    rawRequests.size() == beforeRepair + 1
    rawRequests[beforeRepair].startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1')
    rawRequests[beforeRepair].contains('CALLBACK:')

    when:
    rawConnections[beforeRepair].options.inputReader.call('HTTP/1.1 200 OK\r\nSID: uuid:sub-recovered\r\nTIMEOUT: Second-3600\r\n\r\n')

    then: 'the subscription, lease validity, and renewal timer are restored'
    driver.getSid('avTransport') == 'uuid:sub-recovered'
    driver.subValid('avTransport')
    driver.getUpnpRecoveryNeeded().get('avTransport') == null
    driver.scheduled.any { List row -> row[1] == 'resubscribeToAVTransport' }

    when: 'a second renewal failure holds a stale SID past retry exhaustion and websocketHealthCheck runs'
    driver.scheduled.clear()
    driver.resubscribeToAVTransport()
    rawConnections[beforeRepair + 1].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')
    Map secondRetryTwo = driver.scheduled.find { List row -> row[1] == 'retryUpnpAvTransport' }[2].data as Map
    driver.retryUpnpAvTransport(secondRetryTwo)
    rawConnections[beforeRepair + 2].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')
    Map secondRetryThree = driver.scheduled.findAll { List row -> row[1] == 'retryUpnpAvTransport' }.last()[2].data as Map
    driver.retryUpnpAvTransport(secondRetryThree)
    rawConnections[beforeRepair + 3].options.inputReader.call('HTTP/1.1 500 Failure\r\n\r\n')
    Integer beforeHcRepair = rawRequests.size()
    driver.websocketHealthCheck()

    then: 'websocketHealthCheck triggers fresh SUBSCRIBE recovery too'
    !driver.subValid('avTransport')
    rawRequests.size() == beforeHcRepair + 1
    rawRequests[beforeHcRepair].startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event HTTP/1.1')
  }

  def "a reconnect after an unplanned websocket drop renews held leases and a 412 is not an endpoint failure"() {
    given:
    driver.runtimeState.websocketStatus = 'open'
    driver.setWsSubscriptionValue('audioClip', 'Subscribed')
    driver.setSid('avTransport', 'uuid:sub-held')
    driver.subscriptionExpiryEpochs.put('SONOS-TEST-DNI-avTransport', Instant.now().getEpochSecond() + 3600L)
    List<String> endpointFailures = []
    driver.metaClass.getParent = { -> new Expando(reportPlayerEndpointFailure: { String dni, String host, String reason ->
      endpointFailures << reason
    }) }

    when: 'the socket reopens with no earlier unplanned drop'
    driver.runtimeState.websocketStatus = 'closed'
    driver.scheduled.clear()
    driver.webSocketStatus('status: open')

    then: 'nothing is renewed, because a valid lease is trusted'
    !driver.scheduled.any { List row -> row[1] == 'verifyUpnpLeasesAfterReconnect' }

    when: 'the socket reopens after an unplanned drop'
    driver.runtimeState.websocketStatus = 'closed'
    driver.runtimeState[driver.WS_DISCONNECTED_SINCE_KEY] = System.currentTimeMillis()
    driver.scheduled.clear()
    driver.webSocketStatus('status: open')

    then:
    driver.scheduled.any { List row -> row[1] == 'verifyUpnpLeasesAfterReconnect' && row[0] >= 2 && row[0] <= 9 }

    when:
    Integer before = rawRequests.size()
    driver.verifyUpnpLeasesAfterReconnect()

    then: 'the held lease is renewed with its SID, not trusted'
    rawRequests.size() > before
    rawRequests[before..-1].any { String raw -> raw.startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event') && raw.contains('SID: uuid:sub-held') }

    when: 'the speaker no longer knows that SID'
    Integer avtIndex = (before..<rawRequests.size()).find { Integer i -> rawRequests[i].startsWith('SUBSCRIBE /MediaRenderer/AVTransport/Event') }
    rawConnections[avtIndex].options.inputReader.call('HTTP/1.1 412 Precondition Failed\r\n\r\n')

    then: 'a fresh subscribe is arranged and the answering speaker is not probed as unreachable'
    driver.getSid('avTransport') == null
    endpointFailures.isEmpty()
  }

  def "permanent UPnP client error is not re-attempted while ZGT exhaustion notifies parent"() {
    given:
    driver.device.dataValues.capabilities = 'HT_PLAYBACK'
    driver.runtimeState.websocketStatus = 'open'
    driver.setWsSubscriptionValue('audioClip', 'Subscribed')
    driver.runtimeState[driver.CATALOG_REFRESH_OWNER_RUNTIME_KEY] = true
    driver.metaClass.syncDiagnosticState = { -> }
    driver.metaClass.getParent = { -> new Expando(playerAppRequest: { Map payload ->
      parentPlayerRequests << new LinkedHashMap(payload)
      true
    }) }

    when: 'htControl fails permanently with HTTP 405'
    driver.subscribeToHtControlEvents()
    rawConnections[0].options.inputReader.call('HTTP/1.1 405 Method Not Allowed\r\nAllow: GET\r\n\r\n')
    Integer afterHtFailure = rawRequests.size()
    driver.websocketHealthCheck()

    then:
    driver.getUpnpUnsupportedServices().get('htControl') == true
    driver.getUpnpRecoveryNeeded().get('htControl') == null
    rawRequests.size() == afterHtFailure

    when: 'the ZGT subscription exhausts all watchdog attempts'
    driver.subscribeToZgtEvents()
    String guid1 = driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.guid as String
    driver.upnpSubscriptionWatchdog([guid: guid1])
    Map retry2 = driver.scheduled.find { List row -> row[1] == 'retryUpnpZgt' }[2].data as Map
    driver.retryUpnpZgt(retry2)
    String guid2 = driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.guid as String
    driver.upnpSubscriptionWatchdog([guid: guid2])
    Map retry3 = driver.scheduled.findAll { List row -> row[1] == 'retryUpnpZgt' }.last()[2].data as Map
    driver.retryUpnpZgt(retry3)
    String guid3 = driver.upnpRequestQueues.get('SONOS-TEST-DNI').active.guid as String
    driver.upnpSubscriptionWatchdog([guid: guid3])

    then:
    driver.getUpnpRecoveryNeeded().get('zgt') == true
    parentPlayerRequests*.action.contains('reportZgtSubscriptionLost')
  }

  def "per-command announcement modes route playTrackAndRestore and playTextAndRestore to coordinator stream when configured"() {
    given:
    captureParentAudioClipRequests()
    driver.device.dataValues.capabilities = 'AUDIO_CLIP'
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([
      playTrackAndRestore: 'alwaysCoordinatorStream',
      playTextAndRestore: 'alwaysCoordinatorStream',
      speak: 'alwaysNonInterrupting'
    ])
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20, status: 'stopped'])
    driver.settings.ttsBoostAmount = 10
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      currentUriMetaData: '',
      transportState: 'STOPPED'
    ]
    driver.metaClass.textToSpeech = { String text, String voice ->
      [uri: 'http://example.test/tts.mp3', duration: 2] as LinkedHashMap
    }

    when: 'playTrackAndRestore runs with alwaysCoordinatorStream'
    driver.playTrackAndRestore('http://example.test/chime.mp3', 100)

    then: 'it uses UPnP SetAVTransportURI instead of audioClip'
    playerRequestMessages().findAll { Map request -> request.action == 'enqueueAudioClip' }.isEmpty()
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('http://example.test/chime.mp3') }

    when: 'speak runs with alwaysNonInterrupting'
    driver.asyncCalls.clear()
    driver.speak('hello', 50)

    then: 'speak still uses audioClip'
    playerRequestMessages().count { Map request -> request.action == 'enqueueAudioClip' } == 1
  }

  def "direct playTrackAndRestore stream completes and restores previous queue playback on AVTransport STOPPED"() {
    given:
    driver.device.dataValues.capabilities = 'AUDIO_CLIP'
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([playTrackAndRestore: 'alwaysCoordinatorStream'])
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 18, status: 'playing'])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      currentUriMetaData: '',
      track: '3',
      positionMillis: 45000L,
      positionObservedAt: System.currentTimeMillis(),
      playMode: 'NORMAL',
      transportState: 'PLAYING'
    ]

    when:
    driver.playTrackAndRestore('http://example.test/siren.mp3', 80)

    then:
    driver.runtimeState.directStreamTtsRestore?.streamUri == 'http://example.test/siren.mp3'
    driver.scheduled.any { List job -> job[0] == 300 && job[1] == 'restoreDirectStreamTts' }

    when: 'AVTransport reports the siren playing with duration, then stopped'
    driver.handleAvtNotification(avtBody(
      '<AVTransportURI val="http://example.test/siren.mp3"/>' +
      '<CurrentTrackURI val="http://example.test/siren.mp3"/>' +
      '<CurrentTrackDuration val="0:00:08"/>' +
      '<TransportState val="PLAYING"/>'
    ))
    assert driver.scheduled.any { List job -> job[0] == 18 && job[1] == 'restoreDirectStreamTts' }
    driver.asyncCalls.clear()
    driver.handleAvtNotification(avtBody(
      '<AVTransportURI val="http://example.test/siren.mp3"/>' +
      '<CurrentTrackURI val="http://example.test/siren.mp3"/>' +
      '<TransportState val="STOPPED"/>'
    ))

    then: 'playback restore starts immediately and restores volume'
    driver.runtimeState.directStreamTtsRestore == null
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>18<') }
    driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackUriRestored' && call.params?.body?.toString()?.contains('x-rincon-queue:RINCON_TEST#0') }
  }

  def "missing cached transport snapshot triggers active GetMediaInfo and GetTransportInfo capture before announcement"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 22])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.remove('lastTransportPlaybackSnapshot')

    when:
    driver.playerPlayGroupAnnouncementStream('http://example.test/ann.mp3', 40G, 'corr-capture')

    then:
    List<Map> mediaCalls = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }
    List<Map> transportCalls = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementTransportInfoCaptureCallback' }
    mediaCalls.size() == 1
    transportCalls.size() == 1

    when:
    String token = mediaCalls[0].data.token as String
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI>x-sonosapi-stream:s12345?sid=254</CurrentURI>
          <CurrentURIMetaData></CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), [token: token])
    driver.announcementTransportInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentTransportState>PLAYING</CurrentTransportState>
        </u:GetTransportInfoResponse>
      </s:Body></s:Envelope>'''), [token: token])

    then:
    driver.runtimeState.groupAnnouncementStream?.correlationId == 'corr-capture'
    driver.asyncCalls.any { Map call -> call.cb == 'setAVTransportURIAndPlayCallback' && call.params?.body?.toString()?.contains('http://example.test/ann.mp3') }
  }

  def "direct HTTP track restore seeks REL_TIME directly without TRACK_NR and tolerates multi-candidate URI fallback"() {
    given:
    driver.runtimeState.groupAnnouncementStream = [correlationId: 'corr-http', uri: 'http://example.test/ann.mp3',
      previousGroupVolume: 15, announcementVolume: 30, startExternalIntentSeq: 0L]
    driver.runtimeState[driver.ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] = [
      correlationId: 'corr-http',
      announcementUri: 'http://example.test/ann.mp3',
      currentUri: 'x-sonos-vli:RINCON_TEST:1,spotify:123',
      enqueuedUri: 'http://example.test/podcast.mp3',
      track: '1',
      positionMillis: 30000L,
      transportState: 'PLAYING',
      previousGroupVolume: 15,
      announcementVolume: 30,
      startExternalIntentSeq: 0L
    ]

    when: 'restore begins with currentUri and it fails with HTTP 400'
    driver.restoreGroupAnnouncementPlayback('corr-http')
    Map firstUriCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPlaybackUriRestored' }
    driver.asyncCalls.clear()
    driver.announcementPlaybackUriRestored(new AsyncResponse(status: 400, data: ''), firstUriCall.data as Map)

    then: 'it falls back to enqueuedUri'
    Map secondUriCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPlaybackUriRestored' }
    secondUriCall.params.body.toString().contains('http://example.test/podcast.mp3')

    when: 'enqueuedUri succeeds'
    driver.asyncCalls.clear()
    driver.announcementPlaybackUriRestored(new AsyncResponse(status: 200, data: ''), secondUriCall.data as Map)

    then: 'it seeks REL_TIME directly without sending TRACK_NR'
    Map seekCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPlaybackSeekRestored' }
    seekCall.params.body.toString().contains('<Unit>REL_TIME</Unit>')
    seekCall.params.body.toString().contains('<Target>00:00:30</Target>')
    !driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('TRACK_NR') }
  }

  def "AirPlay source under alwaysCoordinatorStream skips UPnP URI restore cleanly while restoring volume"() {
    given:
    driver.device.currentValues.volume = 40
    driver.runtimeState.groupAnnouncementStream = [correlationId: 'corr-airplay', uri: 'http://example.test/ann.mp3',
      previousGroupVolume: 12, announcementVolume: 40, startExternalIntentSeq: 0L]
    driver.runtimeState[driver.ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] = [
      correlationId: 'corr-airplay',
      announcementUri: 'http://example.test/ann.mp3',
      currentUri: 'x-sonos-vli:RINCON_TEST:1,airplay:123',
      transportState: 'PLAYING',
      previousGroupVolume: 12,
      announcementVolume: 40,
      startExternalIntentSeq: 0L
    ]

    when:
    driver.restoreGroupAnnouncementPlayback('corr-airplay')

    then: 'volume is restored and no doomed SetAVTransportURI is sent for AirPlay'
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>12<') }
    !driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackUriRestored' }
    playerStateMessages().any { Map cmd -> cmd.kind == 'groupAnnouncementProgress' && cmd.phase == 'PLAYBACK_RESTORED' && cmd.skipped == 'unrestorable-source' }
  }

  def "TV home theater source skips seek and tolerates HTTP 500 on Play during restore"() {
    given:
    driver.device.currentValues.volume = 35
    driver.runtimeState.groupAnnouncementStream = [correlationId: 'corr-tv', uri: 'http://example.test/ann.mp3',
      previousGroupVolume: 20, announcementVolume: 35, startExternalIntentSeq: 0L]
    driver.runtimeState[driver.ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] = [
      correlationId: 'corr-tv',
      announcementUri: 'http://example.test/ann.mp3',
      currentUri: 'x-sonos-htastream:RINCON_TEST:spdif',
      transportState: 'PLAYING',
      previousGroupVolume: 20,
      announcementVolume: 35,
      startExternalIntentSeq: 0L
    ]

    when:
    driver.restoreGroupAnnouncementPlayback('corr-tv')
    Map uriCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPlaybackUriRestored' }
    driver.asyncCalls.clear()
    driver.announcementPlaybackUriRestored(new AsyncResponse(status: 200, data: ''), uriCall.data as Map)
    Map playCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPlaybackTransportRestored' }
    driver.announcementPlaybackTransportRestored(new AsyncResponse(status: 500, data: ''), playCall.data as Map)

    then: 'no Seek is sent and TV restore completes as restored=true'
    !driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackSeekRestored' }
    playerStateMessages().any { Map cmd -> cmd.kind == 'groupAnnouncementProgress' && cmd.phase == 'PLAYBACK_RESTORED' && cmd.restored == true }
  }

  def "group coordinator stream publishes ACTIVE on PLAYING and DONE on STOPPED via AVTransport"() {
    given:
    driver.runtimeState.groupAnnouncementStream = [
      correlationId: 'corr-group-avt',
      uri: 'http://example.test/group-ann.mp3',
      phase: 'STARTING',
      activeObserved: false,
      previousGroupVolume: 15,
      announcementVolume: 30,
      startExternalIntentSeq: 0L
    ]

    when: 'AVTransport reports the announcement URI playing, then stopped'
    driver.handleAvtNotification(avtBody(
      '<AVTransportURI val="http://example.test/group-ann.mp3"/>' +
      '<CurrentTrackURI val="http://example.test/group-ann.mp3"/>' +
      '<TransportState val="PLAYING"/>'
    ))
    driver.handleAvtNotification(avtBody(
      '<AVTransportURI val="http://example.test/group-ann.mp3"/>' +
      '<CurrentTrackURI val="http://example.test/group-ann.mp3"/>' +
      '<TransportState val="STOPPED"/>'
    ))

    then:
    playerStateMessages().findAll { Map cmd -> cmd.kind == 'groupAnnouncementProgress' && cmd.correlationId == 'corr-group-avt' }*.phase == ['ACTIVE', 'DONE']
    driver.runtimeState.groupAnnouncementStream == null
  }

  def "cold queue capture populates track number, track URI, play mode, and restores TRACK_NR then REL_TIME then Play"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.remove('lastTransportPlaybackSnapshot')

    when:
    driver.playerPlayGroupAnnouncementStream('http://example.test/ann.mp3', 30G, 'corr-cold-queue')
    String token = driver.asyncCalls.find { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }.data.token as String
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI>x-rincon-queue:RINCON_TEST#0</CurrentURI>
          <CurrentURIMetaData></CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), driver.asyncCalls.find { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }.data as Map)
    driver.announcementTransportInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentTransportState>PLAYING</CurrentTransportState>
        </u:GetTransportInfoResponse>
      </s:Body></s:Envelope>'''), driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportInfoCaptureCallback' }.data as Map)
    driver.announcementTransportSettingsCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportSettingsResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <PlayMode>SHUFFLE</PlayMode>
        </u:GetTransportSettingsResponse>
      </s:Body></s:Envelope>'''), driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportSettingsCaptureCallback' }.data as Map)

    then:
    Map posCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPositionCaptureCallback' }
    posCall != null

    when:
    driver.announcementPositionCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <Track>7</Track>
          <TrackURI>x-sonos-http:track-7.mp3</TrackURI>
          <RelTime>00:01:30</RelTime>
        </u:GetPositionInfoResponse>
      </s:Body></s:Envelope>'''), posCall.data as Map)
    driver.restoreGroupAnnouncementPlayback('corr-cold-queue')
    Map uriCall = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementPlaybackUriRestored' }.last()
    driver.announcementPlaybackUriRestored(new AsyncResponse(status: 200, data: ''), uriCall.data as Map)
    Map trackSeekCall = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementPlaybackSeekRestored' }.last()
    String trackSeekBody = trackSeekCall.params.body.toString()
    driver.announcementPlaybackSeekRestored(new AsyncResponse(status: 200, data: ''), trackSeekCall.data as Map)
    Map posSeekCall = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementPlaybackSeekRestored' }.last()
    String posSeekBody = posSeekCall.params.body.toString()
    driver.announcementPlaybackSeekRestored(new AsyncResponse(status: 200, data: ''), posSeekCall.data as Map)
    Map playCall = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementPlaybackTransportRestored' }.last()
    driver.announcementPlaybackTransportRestored(new AsyncResponse(status: 200, data: ''), playCall.data as Map)

    then:
    trackSeekBody.contains('<Unit>TRACK_NR</Unit>')
    trackSeekBody.contains('<Target>7</Target>')
    posSeekBody.contains('<Unit>REL_TIME</Unit>')
    posSeekBody.contains('<Target>00:01:30</Target>')
    playCall.params.body.toString().contains('Play')
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('SetPlayMode') && call.params?.body?.toString()?.contains('SHUFFLE') }
    playerStateMessages().any { Map cmd -> cmd.kind == 'groupAnnouncementProgress' && cmd.phase == 'PLAYBACK_RESTORED' && cmd.restored == true }
  }

  def "out-of-order observer execution still completes and stale terminal events do not kill replacement announcements"() {
    given:
    driver.runtimeState.groupAnnouncementStream = [
      correlationId: 'corr-1',
      uri: 'http://example.test/one.mp3',
      phase: 'LOADING',
      activeObserved: false,
      startAvtSeq: 10L
    ]
    Map playingObs = [
      seq: 11L,
      snapshot: [currentUri: 'http://example.test/one.mp3', trackUri: 'http://example.test/one.mp3', transportState: 'PLAYING'],
      playbackState: 'PLAYBACK_STATE_PLAYING',
      stateSeq: 11L,
      uriSeq: 11L,
      groupOwnerId: 'corr-1'
    ]
    Map stoppedObs = [
      seq: 12L,
      snapshot: [currentUri: 'http://example.test/one.mp3', trackUri: 'http://example.test/one.mp3', transportState: 'STOPPED'],
      playbackState: 'PLAYBACK_STATE_IDLE',
      stateSeq: 12L,
      uriSeq: 11L,
      groupOwnerId: 'corr-1'
    ]

    when: 'STOPPED reaches the observer before PLAYING'
    driver.observeAnnouncementStreamAvt(stoppedObs)
    driver.observeAnnouncementStreamAvt(playingObs)

    then:
    playerStateMessages().findAll { Map cmd -> cmd.kind == 'groupAnnouncementProgress' && cmd.correlationId == 'corr-1' }*.phase == ['ACTIVE', 'DONE']
    driver.runtimeState.groupAnnouncementStream == null

    when: 'a replacement announcement starts before a stale terminal observation from corr-1 arrives'
    driver.runtimeState.groupAnnouncementStream = [
      correlationId: 'corr-2',
      uri: 'http://example.test/two.mp3',
      phase: 'ACTIVE',
      activeObserved: true,
      startAvtSeq: 20L
    ]
    driver.observeAnnouncementStreamAvt(stoppedObs)

    then:
    driver.runtimeState.groupAnnouncementStream?.correlationId == 'corr-2'
  }

  def "external playback takeover triggers INTERRUPTED and skips restore for group and direct announcements"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'corr-ext-group',
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      trackUri: 'x-sonos-http:orig.mp3',
      transportState: 'PLAYING'
    ]
    driver.runtimeState.groupAnnouncementStream = [
      correlationId: 'corr-ext-group',
      uri: 'http://example.test/ann.mp3',
      phase: 'ACTIVE',
      activeObserved: true,
      startAvtSeq: 10L
    ]

    when:
    driver.observeAnnouncementStreamAvt([
      seq: 11L,
      snapshot: [currentUri: 'http://external.test/radio.mp3', trackUri: 'http://external.test/radio.mp3', transportState: 'PLAYING'],
      playbackState: 'PLAYBACK_STATE_PLAYING',
      stateSeq: 11L,
      uriSeq: 11L,
      groupOwnerId: 'corr-ext-group'
    ])

    then:
    playerStateMessages().any { Map cmd -> cmd.kind == 'groupAnnouncementProgress' && cmd.correlationId == 'corr-ext-group' && cmd.phase == 'INTERRUPTED' }
    driver.runtimeState.groupAnnouncementStream == null
    driver.runtimeState.announcementPlaybackSnapshot == null

    when: 'an external source replaces an active direct stream'
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'corr-ext-direct',
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      trackUri: 'x-sonos-http:orig.mp3',
      transportState: 'PLAYING'
    ]
    driver.runtimeState.directStreamTtsRestore = [
      correlationId: 'corr-ext-direct',
      streamUri: 'http://example.test/direct.mp3',
      duration: 0,
      activeObserved: true,
      previousGroupVolume: 20,
      announcementVolume: 30,
      startAvtSeq: 20L,
      fallbackGeneration: 1
    ]
    driver.observeAnnouncementStreamAvt([
      seq: 21L,
      snapshot: [currentUri: 'http://external.test/radio2.mp3', trackUri: 'http://external.test/radio2.mp3', transportState: 'PLAYING'],
      playbackState: 'PLAYBACK_STATE_PLAYING',
      stateSeq: 21L,
      uriSeq: 21L,
      directOwnerId: 'corr-ext-direct'
    ])

    then:
    driver.runtimeState.directStreamTtsRestore == null
    driver.runtimeState.announcementPlaybackSnapshot == null
    !driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackUriRestored' }
  }

  def "obsolete 300s fallback timer does not interrupt a long direct announcement after duration arrives"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.device.dataValues.capabilities = ''
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([playTrackAndRestore: 'alwaysCoordinatorStream'])
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      trackUri: 'x-sonos-http:music.mp3',
      track: '1',
      transportState: 'STOPPED'
    ]

    when:
    driver.playTrackAndRestore('http://example.test/long-track.mp3', 35)
    Map initialTimerData = driver.scheduled.find { List job -> job[1] == 'restoreDirectStreamTts' }[2].data as Map
    driver.handleAvtNotification(avtBody(
      '<AVTransportURI val="http://example.test/long-track.mp3"/>' +
      '<CurrentTrackURI val="http://example.test/long-track.mp3"/>' +
      '<CurrentTrackDuration val="0:10:00"/>' +
      '<TransportState val="PLAYING"/>'
    ))
    driver.restoreDirectStreamTts(initialTimerData)

    then: 'the original 300s timer is rejected and the announcement stays active'
    driver.runtimeState.directStreamTtsRestore?.duration == 600
    driver.runtimeState.directStreamTtsRestore?.fallbackGeneration == 2
    !driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackUriRestored' }

    when: 'the track finishes'
    driver.handleAvtNotification(avtBody('<TransportState val="STOPPED"/>'))

    then: 'restoration runs'
    driver.runtimeState.directStreamTtsRestore == null
    driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackUriRestored' }
  }

  def "unusable cached snapshot fields are repaired in both callback orders without overwriting newer AVT fields"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: '',
      currentUriMetaData: 'stale-meta',
      transportState: 'TRANSITIONING'
    ]

    when: 'capture runs and GetTransportInfo arrives before GetMediaInfo'
    driver.playerPlayGroupAnnouncementStream('http://example.test/ann.mp3', 25G, 'corr-repair-1')
    Map mediaCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }
    Map transportCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportInfoCaptureCallback' }
    driver.announcementTransportInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentTransportState>STOPPED</CurrentTransportState>
        </u:GetTransportInfoResponse>
      </s:Body></s:Envelope>'''), transportCall.data as Map)
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI>x-sonosapi-stream:live-radio</CurrentURI>
          <CurrentURIMetaData>fresh-meta</CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), mediaCall.data as Map)

    then:
    driver.runtimeState.announcementPlaybackSnapshot?.currentUri == 'x-sonosapi-stream:live-radio'
    driver.runtimeState.announcementPlaybackSnapshot?.currentUriMetaData == 'fresh-meta'
    driver.runtimeState.announcementPlaybackSnapshot?.transportState == 'STOPPED'

    when: 'a newer AVT notification updates currentUri before an older capture callback arrives'
    driver.runtimeState.remove('groupAnnouncementStream')
    driver.runtimeState.remove('announcementPlaybackSnapshot')
    driver.runtimeState.lastTransportPlaybackSnapshot = [currentUri: '', transportState: 'TRANSITIONING']
    driver.playerPlayGroupAnnouncementStream('http://example.test/ann2.mp3', 25G, 'corr-repair-2')
    Map mediaCall2 = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }.last()
    driver.handleAvtNotification(avtBody(
      '<AVTransportURI val="http://newer.test/stream.mp3"/>' +
      '<TransportState val="PLAYING"/>'
    ))
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI>http://older.test/stream.mp3</CurrentURI>
          <CurrentURIMetaData></CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), mediaCall2.data as Map)

    then: 'the newer AVT URI is preserved'
    driver.runtimeState.lastTransportPlaybackSnapshot?.currentUri == 'http://newer.test/stream.mp3'
  }

  def "partial AVTransport notifications across URI, state, and duration complete regardless of arrival order"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.device.dataValues.capabilities = ''
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([playTrackAndRestore: 'alwaysCoordinatorStream'])
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      transportState: 'STOPPED'
    ]

    when: 'PLAYING arrives before the announcement URI, then URI arrives, then duration arrives separately, then STOPPED'
    driver.playTrackAndRestore('http://example.test/split-track.mp3', 30)
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/>'))
    driver.handleAvtNotification(avtBody('<AVTransportURI val="http://example.test/split-track.mp3"/><CurrentTrackURI val="http://example.test/split-track.mp3"/>'))
    driver.handleAvtNotification(avtBody('<CurrentTrackDuration val="0:06:00"/>'))

    then:
    driver.runtimeState.directStreamTtsRestore?.activeObserved == true
    driver.runtimeState.directStreamTtsRestore?.duration == 360

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="STOPPED"/>'))

    then:
    driver.runtimeState.directStreamTtsRestore == null
    driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackUriRestored' }
  }

  def "player track commands set applyTtsBoost=false while TTS commands set applyTtsBoost=true"() {
    given:
    captureParentAudioClipRequests()
    driver.metaClass.textToSpeech = { String text, String voice ->
      [uri: "http://example.test/${text}.mp3", duration: 2] as LinkedHashMap
    }
    driver.device.dataValues.capabilities = 'AUDIO_CLIP'
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([
      playTrack: 'alwaysNonInterrupting',
      playTrackAndRestore: 'alwaysNonInterrupting',
      playTrackAndResume: 'alwaysNonInterrupting',
      playHighPriorityTrack: 'alwaysNonInterrupting',
      speak: 'alwaysNonInterrupting',
      playText: 'alwaysNonInterrupting',
      playHighPriorityTTS: 'alwaysNonInterrupting'
    ])

    when:
    driver.playTrack('http://example.test/track.mp3', 35)
    driver.playTrackAndRestore('http://example.test/restore.mp3', 35)
    driver.playTrackAndResume('http://example.test/resume.mp3', 35)
    driver.playHighPriorityTrack('http://example.test/urgent.mp3', 35)
    driver.speak('hello', 35)
    driver.playText('world', 35)
    driver.playHighPriorityTTS('alert', 35)
    List<Map> requests = playerRequestMessages().findAll { Map r -> r.action == 'enqueueAudioClip' }

    then:
    requests.size() == 7
    requests[0..3].every { Map r -> r.args.applyTtsBoost == false }
    requests[4..6].every { Map r -> r.args.applyTtsBoost == true }
  }

  def "playerPlayGroupAnnouncementStream applies ttsBoostAmount only when applyTtsBoost is true"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.settings.ttsBoostAmount = 10
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      transportState: 'STOPPED'
    ]

    when: 'a track stream runs with explicit volume 35 and applyTtsBoost=false'
    driver.playerPlayGroupAnnouncementStream('http://example.test/track1.mp3', 35G, 'corr-no-boost', false)

    then:
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>35<') }
    !driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>45<') }

    when: 'a track stream runs with omitted volume null and applyTtsBoost=false'
    driver.asyncCalls.clear()
    driver.runtimeState.remove('groupAnnouncementStream')
    driver.playerPlayGroupAnnouncementStream('http://example.test/track2.mp3', null, 'corr-null-vol', false)

    then: 'group volume is left untouched'
    !driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('SetGroupVolume') }
    driver.asyncCalls.any { Map call -> call.cb == 'setAVTransportURIAndPlayCallback' }

    when: 'a track stream runs with -1 silence sentinel and applyTtsBoost=false'
    driver.asyncCalls.clear()
    driver.runtimeState.remove('groupAnnouncementStream')
    driver.playerPlayGroupAnnouncementStream('http://example.test/track3.mp3', -1G, 'corr-zero-vol', false)

    then:
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>0<') }

    when: 'a TTS stream runs with explicit volume 35 and applyTtsBoost=true'
    driver.asyncCalls.clear()
    driver.runtimeState.remove('groupAnnouncementStream')
    driver.playerPlayGroupAnnouncementStream('http://example.test/tts.mp3', 35G, 'corr-with-boost', true)

    then:
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>45<') }
  }

  def "concurrent AVTransport observers never re-process an already consumed event"() {
    given:
    driver.runtimeState.groupAnnouncementStream = [
      correlationId: 'corr-dedupe',
      uri: 'http://example.test/dedupe.mp3',
      phase: 'LOADING',
      activeObserved: false,
      startAvtSeq: 10L
    ]
    Map loadingStopped = [
      seq: 11L,
      snapshot: [currentUri: 'http://example.test/dedupe.mp3', trackUri: 'http://example.test/dedupe.mp3', transportState: 'STOPPED'],
      playbackState: 'PLAYBACK_STATE_IDLE',
      stateSeq: 11L,
      uriSeq: 11L,
      groupOwnerId: 'corr-dedupe'
    ]
    Map playingObs = [
      seq: 12L,
      snapshot: [currentUri: 'http://example.test/dedupe.mp3', trackUri: 'http://example.test/dedupe.mp3', transportState: 'PLAYING'],
      playbackState: 'PLAYBACK_STATE_PLAYING',
      stateSeq: 12L,
      uriSeq: 11L,
      groupOwnerId: 'corr-dedupe'
    ]
    driver.runtimeState.pendingAnnouncementAvtEvents = [loadingStopped, playingObs]

    when: 'observer 1 drains and processes loading STOPPED then PLAYING, then earlier STOPPED is replayed'
    driver.observeAnnouncementStreamAvt()
    driver.observeAnnouncementStreamAvt(loadingStopped)

    then: 'the announcement stays active and DONE is not emitted'
    playerStateMessages().findAll { Map cmd -> cmd.kind == 'groupAnnouncementProgress' && cmd.correlationId == 'corr-dedupe' }*.phase == ['ACTIVE']
    driver.runtimeState.groupAnnouncementStream?.phase == 'ACTIVE'

    when: 'a genuinely newer STOPPED observation arrives'
    driver.observeAnnouncementStreamAvt([
      seq: 13L,
      snapshot: [currentUri: 'http://example.test/dedupe.mp3', trackUri: 'http://example.test/dedupe.mp3', transportState: 'STOPPED'],
      playbackState: 'PLAYBACK_STATE_IDLE',
      stateSeq: 13L,
      uriSeq: 11L,
      groupOwnerId: 'corr-dedupe'
    ])

    then: 'DONE is emitted once and the announcement clears'
    playerStateMessages().findAll { Map cmd -> cmd.kind == 'groupAnnouncementProgress' && cmd.correlationId == 'corr-dedupe' }*.phase == ['ACTIVE', 'DONE']
    driver.runtimeState.groupAnnouncementStream == null
  }

  def "replacement announcement without explicit volume preserves temporary volume ownership and restores to 15"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'on', isGroupCoordinator: 'on', groupVolume: 15, volume: 15])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      trackUri: 'x-sonos-http:music.mp3',
      track: '1',
      transportState: 'STOPPED'
    ]

    when: 'a group TTS announcement starts at 60 and is replaced by a high-priority track with omitted volume'
    driver.playerPlayGroupAnnouncementStream('http://example.test/tts.mp3', 60G, 'corr-vol-1', true)
    driver.device.currentValues.groupVolume = 60
    driver.playerPlayGroupAnnouncementStream('http://example.test/track.mp3', null, 'corr-vol-2', false)

    then: 'the replacement preserves previousGroupVolume 15 and announcementVolume 60 without sending a redundant SetGroupVolume'
    driver.runtimeState.groupAnnouncementStream?.previousGroupVolume == 15
    driver.runtimeState.groupAnnouncementStream?.announcementVolume == 60
    driver.asyncCalls.count { Map call -> call.params?.body?.toString()?.contains('SetGroupVolume') } == 1

    when: 'the replacement finishes and volume is restored'
    driver.asyncCalls.clear()
    driver.restoreTemporaryAnnouncementVolume('corr-vol-2', 15, 60)

    then: 'group volume restores back to 15'
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>15<') }

    when: 'a direct stream TTS at 60 is replaced by a track with omitted volume, then user manually changes volume to 32'
    driver.asyncCalls.clear()
    driver.runtimeState.remove('groupAnnouncementStream')
    driver.runtimeState.remove('announcementPlaybackSnapshot')
    driver.runtimeState.remove('announcementVolumeRestoreSent')
    driver.device.currentValues.groupVolume = 15
    driver.componentPlayStreamWithRestoreLocal('http://example.test/direct-tts.mp3', 10, 60G)
    driver.device.currentValues.groupVolume = 60
    driver.componentPlayStreamWithRestoreLocal('http://example.test/direct-track.mp3', 0, null)

    then:
    driver.runtimeState.directStreamTtsRestore?.previousGroupVolume == 15
    driver.runtimeState.directStreamTtsRestore?.announcementVolume == 60

    when: 'the user manually changes groupVolume to 32 during replacement playback and the stream completes'
    driver.asyncCalls.clear()
    driver.device.currentValues.groupVolume = 32
    driver.restoreDirectStreamTts([correlationId: driver.runtimeState.directStreamTtsRestore.correlationId])

    then: 'independent volume change protection leaves volume at 32'
    !driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>15<') }
  }

  def "cold queue capture waits for GetTransportSettings before starting so playMode is preserved"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.remove('lastTransportPlaybackSnapshot')

    when: 'GetMediaInfo (queue) and GetTransportInfo (STOPPED) arrive before GetTransportSettings'
    driver.playerPlayGroupAnnouncementStream('http://example.test/ann.mp3', 25G, 'corr-playmode-race')
    Map mediaCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }
    Map transportCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportInfoCaptureCallback' }
    Map settingsCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportSettingsCaptureCallback' }
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI>x-rincon-queue:RINCON_TEST#0</CurrentURI>
          <CurrentURIMetaData></CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), mediaCall.data as Map)
    driver.announcementTransportInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentTransportState>STOPPED</CurrentTransportState>
        </u:GetTransportInfoResponse>
      </s:Body></s:Envelope>'''), transportCall.data as Map)

    then: 'the announcement has not started yet while waiting for GetTransportSettings'
    driver.runtimeState.groupAnnouncementStream == null

    when: 'GetTransportSettings arrives with REPEAT_ALL'
    driver.announcementTransportSettingsCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportSettingsResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <PlayMode>REPEAT_ALL</PlayMode>
        </u:GetTransportSettingsResponse>
      </s:Body></s:Envelope>'''), settingsCall.data as Map)

    then: 'the announcement starts with playMode REPEAT_ALL captured'
    driver.runtimeState.announcementPlaybackSnapshot?.playMode == 'REPEAT_ALL'
    driver.runtimeState.groupAnnouncementStream?.correlationId == 'corr-playmode-race'
  }

  def "capture callbacks replace stale snapshot URI and state while preserving earlier GetTransportSettings playMode"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'http://stale.test/old.mp3',
      currentUriMetaData: 'stale-meta',
      track: '5',
      positionMillis: 45000L,
      transportState: 'PLAYING'
    ]
    String token = driver.reserveDeferredAnnouncement([group: true, uri: 'http://example.test/ann.mp3', volume: 25G, id: 'corr-stale-replace'], false)
    driver.dispatchAnnouncementSnapshotCapture(token)
    Map mediaCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }
    Map transportCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportInfoCaptureCallback' }
    Map settingsCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportSettingsCaptureCallback' }

    when: 'GetTransportSettings arrives first, then GetMediaInfo returns empty URI and GetTransportInfo returns NO_MEDIA_PRESENT'
    driver.announcementTransportSettingsCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportSettingsResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <PlayMode>SHUFFLE</PlayMode>
        </u:GetTransportSettingsResponse>
      </s:Body></s:Envelope>'''), settingsCall.data as Map)
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI></CurrentURI>
          <CurrentURIMetaData></CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), mediaCall.data as Map)
    driver.announcementTransportInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentTransportState>NO_MEDIA_PRESENT</CurrentTransportState>
        </u:GetTransportInfoResponse>
      </s:Body></s:Envelope>'''), transportCall.data as Map)

    then:
    driver.runtimeState.announcementPlaybackSnapshot?.currentUri == ''
    driver.runtimeState.announcementPlaybackSnapshot?.transportState == 'NO_MEDIA_PRESENT'
    driver.runtimeState.announcementPlaybackSnapshot?.track == null
    driver.runtimeState.announcementPlaybackSnapshot?.positionMillis == null
    driver.runtimeState.announcementPlaybackSnapshot?.playMode == 'SHUFFLE'
  }

  def "obsolete snapshot retry timer does not trigger premature second position capture attempt"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.remove('lastTransportPlaybackSnapshot')

    when: 'cold capture starts (gen 1) and media/transport/settings transition to position capture (gen 2, attempt 1)'
    driver.playerPlayGroupAnnouncementStream('http://example.test/ann.mp3', 25G, 'corr-retry-gen')
    Map initialTimerData = driver.scheduled.find { List job -> job[1] == 'retryAnnouncementStart' }[2].data as Map
    Map mediaCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }
    Map transportCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportInfoCaptureCallback' }
    Map settingsCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportSettingsCaptureCallback' }
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI>x-rincon-queue:RINCON_TEST#0</CurrentURI>
          <CurrentURIMetaData></CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), mediaCall.data as Map)
    driver.announcementTransportInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentTransportState>PLAYING</CurrentTransportState>
        </u:GetTransportInfoResponse>
      </s:Body></s:Envelope>'''), transportCall.data as Map)
    driver.announcementTransportSettingsCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportSettingsResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <PlayMode>NORMAL</PlayMode>
        </u:GetTransportSettingsResponse>
      </s:Body></s:Envelope>'''), settingsCall.data as Map)

    and: 'the obsolete gen 1 retry timer fires while attempt 1 position capture is in flight'
    driver.retryAnnouncementStart(initialTimerData)

    then: 'attempt remains 1 and only one GetPositionInfo was dispatched'
    driver.runtimeState.pendingAnnouncementRequest?.positionAttempts == 1
    driver.asyncCalls.count { Map call -> call.cb == 'announcementPositionCaptureCallback' } == 1

    when: 'attempt 1 position response arrives'
    Map posCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPositionCaptureCallback' }
    driver.announcementPositionCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <Track>2</Track>
          <TrackURI>x-sonos-http:track-2.mp3</TrackURI>
          <RelTime>00:00:42</RelTime>
        </u:GetPositionInfoResponse>
      </s:Body></s:Envelope>'''), posCall.data as Map)

    then:
    driver.runtimeState.groupAnnouncementStream?.correlationId == 'corr-retry-gen'
  }

  def "older GetMediaInfo metadata does not contaminate a newer AVTransport URI"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'http://source-a.test/a.mp3',
      transportState: 'PLAYING'
    ]
    String token = driver.reserveDeferredAnnouncement([group: true, uri: 'http://example.test/ann.mp3', volume: 25G, id: 'corr-meta-guard'], false)
    driver.dispatchAnnouncementSnapshotCapture(token)
    Map mediaCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }

    when: 'a newer URI-only AVT notification changes to source B without metadata, then older GetMediaInfo for source A arrives'
    driver.handleAvtNotification(avtBody('<AVTransportURI val="http://source-b.test/b.mp3"/>'))
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI>http://source-a.test/a.mp3</CurrentURI>
          <CurrentURIMetaData>SOURCE-A-METADATA</CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), mediaCall.data as Map)

    then: 'source B URI is preserved and source A metadata is discarded'
    driver.runtimeState.lastTransportPlaybackSnapshot?.currentUri == 'http://source-b.test/b.mp3'
    !driver.runtimeState.lastTransportPlaybackSnapshot?.currentUriMetaData
  }

  def "late GetTransportSettings response for non-queue HTTP media does not consume position capture retry"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.remove('lastTransportPlaybackSnapshot')

    when: 'cold capture starts for a playing HTTP track, media and transport arrive first, then late settings arrives'
    driver.playerPlayGroupAnnouncementStream('http://example.test/ann.mp3', 25G, 'corr-http-settings-late')
    Map mediaCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }
    Map transportCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportInfoCaptureCallback' }
    Map settingsCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportSettingsCaptureCallback' }
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI>http://example.test/podcast.mp3</CurrentURI>
          <CurrentURIMetaData></CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), mediaCall.data as Map)
    driver.announcementTransportInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentTransportState>PLAYING</CurrentTransportState>
        </u:GetTransportInfoResponse>
      </s:Body></s:Envelope>'''), transportCall.data as Map)
    driver.announcementTransportSettingsCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetTransportSettingsResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <PlayMode>NORMAL</PlayMode>
        </u:GetTransportSettingsResponse>
      </s:Body></s:Envelope>'''), settingsCall.data as Map)

    then: 'position attempt remains 1 and only one GetPositionInfo request was sent'
    driver.runtimeState.pendingAnnouncementRequest?.positionAttempts == 1
    driver.asyncCalls.count { Map call -> call.cb == 'announcementPositionCaptureCallback' } == 1

    when: 'the single GetPositionInfo response arrives'
    Map posCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPositionCaptureCallback' }
    driver.announcementPositionCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <Track>1</Track>
          <TrackURI>http://example.test/podcast.mp3</TrackURI>
          <RelTime>00:05:10</RelTime>
        </u:GetPositionInfoResponse>
      </s:Body></s:Envelope>'''), posCall.data as Map)

    then: 'the announcement starts cleanly'
    driver.runtimeState.groupAnnouncementStream?.correlationId == 'corr-http-settings-late'
  }

  def "superseded replacement announcement with omitted volume respects independent volume changes"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'on', isGroupCoordinator: 'on', groupVolume: 15, volume: 15])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      trackUri: 'x-sonos-http:music.mp3',
      track: '1',
      transportState: 'STOPPED'
    ]
    driver.metaClass.setAVTransportURIAndPlay = { String uri, String meta = null, Map cb = null, Long expectedSeq = null -> false }

    when: 'a group TTS at 60 is active, user changes groupVolume to 32, and a replacement track with omitted volume is superseded'
    driver.runtimeState[driver.ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] = [
      correlationId: 'corr-orig-group', previousGroupVolume: 15, announcementVolume: 60,
      currentUri: 'x-rincon-queue:RINCON_TEST#0', transportState: 'STOPPED'
    ]
    driver.runtimeState.groupAnnouncementStream = [
      correlationId: 'corr-orig-group', uri: 'http://example.test/tts.mp3',
      previousGroupVolume: 15, announcementVolume: 60
    ]
    driver.device.currentValues.groupVolume = 32
    driver.asyncCalls.clear()
    driver.playerPlayGroupAnnouncementStream('http://example.test/repl.mp3', null, 'corr-repl-group', false)

    then: 'the abort does NOT force volume back to 15 over the user change to 32'
    !driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>15<') }

    when: 'the same happens on a direct stream replacement while groupVolume is still 60 (no independent change)'
    driver.runtimeState.remove('groupAnnouncementStream')
    driver.runtimeState.remove('announcementVolumeRestoreSent')
    driver.runtimeState[driver.ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] = [
      correlationId: 'corr-orig-direct', previousGroupVolume: 15, announcementVolume: 60,
      currentUri: 'x-rincon-queue:RINCON_TEST#0', transportState: 'STOPPED'
    ]
    driver.runtimeState.directStreamTtsRestore = [
      correlationId: 'corr-orig-direct', streamUri: 'http://example.test/tts.mp3',
      previousGroupVolume: 15, announcementVolume: 60
    ]
    driver.device.currentValues.groupVolume = 60
    driver.asyncCalls.clear()
    driver.componentPlayStreamWithRestoreLocal('http://example.test/repl-direct.mp3', 0, null)

    then: 'guarded restore restores back to 15 when no user change occurred'
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>15<') }

    when: 'the direct stream replacement is superseded while groupVolume was changed to 32'
    driver.runtimeState.remove('announcementVolumeRestoreSent')
    driver.runtimeState[driver.ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY] = [
      correlationId: 'corr-orig-direct2', previousGroupVolume: 15, announcementVolume: 60,
      currentUri: 'x-rincon-queue:RINCON_TEST#0', transportState: 'STOPPED'
    ]
    driver.runtimeState.directStreamTtsRestore = [
      correlationId: 'corr-orig-direct2', streamUri: 'http://example.test/tts.mp3',
      previousGroupVolume: 15, announcementVolume: 60
    ]
    driver.device.currentValues.groupVolume = 32
    driver.asyncCalls.clear()
    driver.componentPlayStreamWithRestoreLocal('http://example.test/repl-direct2.mp3', 0, null)

    then: 'it does NOT force volume back to 15'
    !driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>15<') }
  }

  def "concurrent retry timer blocked at announcementLock rejects stale generation after #mode advances to position capture"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.remove('lastTransportPlaybackSnapshot')

    when: 'cold capture starts and GetMediaInfo arrives'
    if(mode == 'group') {
      driver.playerPlayGroupAnnouncementStream('http://example.test/ann.mp3', 25G, 'corr-concurrent-retry')
    } else {
      driver.componentPlayStreamWithRestoreLocal('http://example.test/ann.mp3', 10, 25G)
    }
    Map initialTimerData = driver.scheduled.find { List job -> job[1] == 'retryAnnouncementStart' }[2].data as Map
    String token = initialTimerData.token as String
    Map mediaCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementMediaInfoCaptureCallback' }
    Map transportCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementTransportInfoCaptureCallback' }
    driver.announcementMediaInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetMediaInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <CurrentURI>http://example.test/podcast.mp3</CurrentURI>
          <CurrentURIMetaData></CurrentURIMetaData>
        </u:GetMediaInfoResponse>
      </s:Body></s:Envelope>'''), mediaCall.data as Map)

    and: 'the gen-1 timer passes retryAnnouncementStart runtimeState check and blocks on announcementLock while GetTransportInfo starts position attempt 1'
    Throwable workerError = null
    Thread timerThread = new Thread({
      try {
        driver.retryAnnouncementStart(initialTimerData)
      } catch(Throwable t) {
        workerError = t
      }
    })
    synchronized(driver.announcementLock()) {
      timerThread.start()
      long deadline = System.currentTimeMillis() + 5000L
      while(timerThread.state != Thread.State.BLOCKED && timerThread.isAlive() && System.currentTimeMillis() < deadline) {
        Thread.sleep(10L)
      }
      assert timerThread.state == Thread.State.BLOCKED
      driver.announcementTransportInfoCaptureCallback(new AsyncResponse(status: 200, data: '''
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
          <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <CurrentTransportState>PLAYING</CurrentTransportState>
          </u:GetTransportInfoResponse>
        </s:Body></s:Envelope>'''), transportCall.data as Map)
    }
    timerThread.join(5000L)

    then: 'the unblocked gen-1 timer is rejected without advancing positionAttempts or dispatching a second GetPositionInfo'
    !timerThread.isAlive()
    workerError == null
    driver.runtimeState.pendingAnnouncement == token
    driver.runtimeState.pendingAnnouncementRequest?.positionAttempts == 1
    driver.runtimeState.pendingAnnouncementRequest?.retryGeneration == 2
    driver.asyncCalls.count { Map call -> call.cb == 'announcementPositionCaptureCallback' } == 1

    when: 'attempt 1 position response arrives'
    Map posCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPositionCaptureCallback' }
    driver.announcementPositionCaptureCallback(new AsyncResponse(status: 200, data: '''
      <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
        <u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
          <Track>1</Track>
          <TrackURI>http://example.test/podcast.mp3</TrackURI>
          <RelTime>00:02:15</RelTime>
        </u:GetPositionInfoResponse>
      </s:Body></s:Envelope>'''), posCall.data as Map)

    then: 'the announcement starts cleanly'
    if(mode == 'group') {
      driver.runtimeState.groupAnnouncementStream?.correlationId == 'corr-concurrent-retry'
    } else {
      driver.runtimeState.directStreamTtsRestore?.streamUri == 'http://example.test/ann.mp3'
    }

    where:
    mode << ['group', 'direct']
  }

  def "concurrent position capture and retry timer preserve positionMillis, track identity, and REL_TIME restore for #mode"() {
    given:
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.settings.ttsBoostAmount = 0
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0',
      transportState: 'PLAYING'
    ]
    def origGetSnapshot = driver.metaClass.getMetaMethod('getLastTransportPlaybackSnapshot')
    List<Boolean> heldRuntimeLockOnSnapshotRead = Collections.synchronizedList([])
    driver.metaClass.getLastTransportPlaybackSnapshot = { ->
      heldRuntimeLockOnSnapshotRead.add(Thread.holdsLock(driver.runtimeState))
      return origGetSnapshot.invoke(driver)
    }

    when: 'the announcement defers to capture position'
    if(mode == 'group') {
      driver.playerPlayGroupAnnouncementStream('http://example.test/ann.mp3', 25G, 'corr-cr22')
    } else {
      driver.componentPlayStreamWithRestoreLocal('http://example.test/ann.mp3', 10, 25G)
    }
    Map timerData = driver.scheduled.find { List job -> job[1] == 'retryAnnouncementStart' }[2].data as Map
    Map posCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPositionCaptureCallback' }
    heldRuntimeLockOnSnapshotRead.clear()

    and: 'the retry timer and position callback race across announcementLock'
    Throwable timerErr = null
    Throwable posErr = null
    Thread timerThread = new Thread({
      try { driver.retryAnnouncementStart(timerData) } catch(Throwable t) { timerErr = t }
    })
    Thread posThread = new Thread({
      try {
        driver.announcementPositionCaptureCallback(new AsyncResponse(status: 200, data: '''
          <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
            <u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
              <Track>4</Track>
              <TrackURI>x-sonos-http:track-4.mp3</TrackURI>
              <RelTime>00:02:15</RelTime>
            </u:GetPositionInfoResponse>
          </s:Body></s:Envelope>'''), posCall.data as Map)
      } catch(Throwable t) { posErr = t }
    })
    synchronized(driver.announcementLock()) {
      posThread.start()
      timerThread.start()
      long deadline = System.currentTimeMillis() + 5000L
      while((posThread.state != Thread.State.BLOCKED || timerThread.state != Thread.State.BLOCKED) &&
          System.currentTimeMillis() < deadline) {
        Thread.sleep(10L)
      }
      assert posThread.state == Thread.State.BLOCKED
      assert timerThread.state == Thread.State.BLOCKED
    }
    posThread.join(5000L)
    timerThread.join(5000L)

    then: 'the announcement starts once and preserves positionMillis, track, and trackUri'
    !posThread.isAlive()
    !timerThread.isAlive()
    posErr == null
    timerErr == null
    heldRuntimeLockOnSnapshotRead && heldRuntimeLockOnSnapshotRead.every { it == true }
    driver.asyncCalls.count { Map call -> call.cb == 'setAVTransportURIAndPlayCallback' } == 1
    driver.runtimeState[driver.ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.positionMillis == 135000L
    driver.runtimeState[driver.ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.track == '4'
    driver.runtimeState[driver.ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY]?.trackUri == 'x-sonos-http:track-4.mp3'

    when: 'playback restore runs'
    if(mode == 'group') {
      driver.restoreGroupAnnouncementPlayback('corr-cr22')
    } else {
      driver.restoreDirectStreamTts([correlationId: driver.runtimeState.directStreamTtsRestore.correlationId])
    }
    Map uriCall = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementPlaybackUriRestored' }.last()
    driver.announcementPlaybackUriRestored(new AsyncResponse(status: 200, data: ''), uriCall.data as Map)
    Map trackSeekCall = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementPlaybackSeekRestored' }.last()
    String trackSeekBody = trackSeekCall.params.body.toString()
    driver.announcementPlaybackSeekRestored(new AsyncResponse(status: 200, data: ''), trackSeekCall.data as Map)
    Map posSeekCall = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementPlaybackSeekRestored' }.last()
    String posSeekBody = posSeekCall.params.body.toString()

    then: 'restore issues TRACK_NR=4 and REL_TIME=00:02:15'
    trackSeekBody.contains('<Unit>TRACK_NR</Unit>')
    trackSeekBody.contains('<Target>4</Target>')
    posSeekBody.contains('<Unit>REL_TIME</Unit>')
    posSeekBody.contains('<Target>00:02:15</Target>')

    where:
    mode << ['group', 'direct']
  }

  def "a queue source with leftover AirPlay metadata is still restored"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'stale-airplay-class', announcementUri: 'http://example.test/ann.mp3',
      currentUri: 'x-rincon-queue:RINCON_TEST#0', currentUriClass: 'object.item.audioItem.linein.airplay',
      transportState: 'PLAYING'
    ]

    when:
    driver.restoreGroupAnnouncementPlayback('stale-airplay-class')

    then:
    driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackUriRestored' &&
      call.params.body.toString().contains('x-rincon-queue:RINCON_TEST#0') }
  }

  def "a failed track seek does not apply the saved position to another track"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'failed-track', currentUri: 'x-rincon-queue:RINCON_TEST#0', track: 7,
      positionMillis: 150000L, transportState: 'PLAYING'
    ]

    when:
    driver.restoreGroupAnnouncementPlayback('failed-track')
    driver.announcementPlaybackUriRestored(new AsyncResponse(status: 200), driver.asyncCalls.last().data as Map)
    driver.announcementPlaybackSeekRestored(new AsyncResponse(status: 500), driver.asyncCalls.last().data as Map)

    then:
    !driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('REL_TIME') }
    driver.asyncCalls.last().cb == 'announcementPlaybackTransportRestored'
  }

  def "a high priority track still plays when the current source cannot be captured"() {
    given:
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([playHighPriorityTrack: 'alwaysCoordinatorStream'])
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', transportState: 'TRANSITIONING'
    ]

    when:
    driver.playHighPriorityTrack('http://example.test/siren.mp3', 60)
    driver.retryAnnouncementStart(driver.scheduled.find { List job -> job[1] == 'retryAnnouncementStart' }[2].data as Map)

    then:
    driver.asyncCalls.any { Map call -> call.cb == 'setAVTransportURIAndPlayCallback' &&
      call.params.body.toString().contains('http://example.test/siren.mp3') }
    driver.runtimeState.directStreamTrackVolumeRestore?.previousGroupVolume == 20
  }

  private void startObservedDirectTrack(String uri, String trackUri = uri) {
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([playTrackAndRestore: 'alwaysCoordinatorStream'])
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', volume: 20])
    driver.runtimeState.lastTransportPlaybackSnapshot = [
      currentUri: 'x-rincon-queue:RINCON_TEST#0', trackUri: 'x-sonos-http:music.mp3', track: '3',
      positionMillis: 45000L, positionObservedAt: System.currentTimeMillis(), playMode: 'NORMAL', transportState: 'PLAYING'
    ]
    driver.playTrackAndRestore(uri, 40)
    assert driver.runtimeState.directStreamTtsRestore != null
    driver.handleAvtNotification(avtBody("<AVTransportURI val=\"${uri}\"/><CurrentTrackURI val=\"${trackUri}\"/><TransportState val=\"PLAYING\"/>"))
  }

  def "a direct stream whose track URI resolves differently keeps ownership and restores"() {
    given:
    startObservedDirectTrack('http://example.test/list.m3u', 'http://cdn.example.test/media.mp3')

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/>'))

    then:
    driver.runtimeState.directStreamTtsRestore != null

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="STOPPED"/>'))

    then:
    driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackUriRestored' }
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>20<') }
  }

  def "a group stream whose track URI resolves differently is not reported as interrupted"() {
    given:
    driver.runtimeState.groupAnnouncementStream = [correlationId: 'resolved-group', uri: 'http://example.test/list.m3u',
      phase: 'LOADING', activeObserved: false, startExternalIntentSeq: 0L]

    when:
    driver.handleAvtNotification(avtBody('<AVTransportURI val="http://example.test/list.m3u"/><CurrentTrackURI val="http://cdn.example.test/media.mp3"/><TransportState val="PLAYING"/>'))
    driver.handleAvtNotification(avtBody('<TransportState val="PLAYING"/>'))
    driver.handleAvtNotification(avtBody('<TransportState val="STOPPED"/>'))

    then:
    playerStateMessages().findAll { Map cmd -> cmd.kind == 'groupAnnouncementProgress' }*.phase == ['ACTIVE', 'DONE']
  }

  def "the unknown-duration fallback waits again while its stream is still playing"() {
    given:
    startObservedDirectTrack('http://example.test/live')
    Map timer = driver.scheduled.find { List job -> job[1] == 'restoreDirectStreamTts' }[2].data as Map
    driver.scheduled.clear()

    when:
    driver.restoreDirectStreamTts(timer)

    then:
    driver.runtimeState.directStreamTtsRestore != null
    driver.scheduled.any { List job -> job[0] == 300 && job[1] == 'restoreDirectStreamTts' && job[2].data == timer }
    !driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackUriRestored' }
  }

  def "pausing a direct stream restores the earlier source without playing it"() {
    given:
    startObservedDirectTrack('http://example.test/track.mp3')
    driver.asyncCalls.clear()

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PAUSED_PLAYBACK"/>'))
    completeSilentRestore()

    then:
    driver.runtimeState.announcementPlaybackSnapshot == null
    !driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackTransportRestored' }
    driver.asyncCalls.any { Map call -> call.params?.body?.toString()?.contains('DesiredVolume>20<') }
  }

  def "pausing a group stream restores the earlier source without playing it"() {
    given:
    driver.runtimeState.announcementPlaybackSnapshot = [
      correlationId: 'paused-group', announcementUri: 'http://example.test/ann.mp3',
      currentUri: 'x-rincon-queue:RINCON_TEST#0', track: 3, positionMillis: 45000L, transportState: 'PLAYING'
    ]
    driver.runtimeState.groupAnnouncementStream = [correlationId: 'paused-group', uri: 'http://example.test/ann.mp3',
      phase: 'LOADING', activeObserved: false, startExternalIntentSeq: 0L]
    driver.handleAvtNotification(avtBody('<AVTransportURI val="http://example.test/ann.mp3"/><CurrentTrackURI val="http://example.test/ann.mp3"/><TransportState val="PLAYING"/>'))

    when:
    driver.handleAvtNotification(avtBody('<TransportState val="PAUSED_PLAYBACK"/>'))
    driver.restoreGroupAnnouncementPlayback('paused-group')
    completeSilentRestore()

    then:
    playerStateMessages().findAll { Map cmd -> cmd.kind == 'groupAnnouncementProgress' }*.phase == ['ACTIVE', 'DONE', 'PLAYBACK_RESTORED']
    !driver.asyncCalls.any { Map call -> call.cb == 'announcementPlaybackTransportRestored' }
  }

  private void completeSilentRestore() {
    Map uriCall = driver.asyncCalls.find { Map call -> call.cb == 'announcementPlaybackUriRestored' }
    assert uriCall != null
    driver.announcementPlaybackUriRestored(new AsyncResponse(status: 200), uriCall.data as Map)
    2.times {
      Map seek = driver.asyncCalls.findAll { Map call -> call.cb == 'announcementPlaybackSeekRestored' }.last()
      driver.announcementPlaybackSeekRestored(new AsyncResponse(status: 200), seek.data as Map)
    }
  }

  def "#command overlays an AirPlay session even when standard stream is selected"() {
    given:
    captureParentAudioClipRequests()
    driver.metaClass.textToSpeech = { String text, String voice -> [uri: 'http://example.test/tts.mp3', duration: 2] as LinkedHashMap }
    driver.device.currentValues.putAll([isGrouped: 'off', isGroupCoordinator: 'on', transportURI: 'x-sonos-vli:RINCON_TEST:1,airplay:123'])
    driver.device.dataValues.capabilities = 'AUDIO_CLIP'
    driver.device.dataValues.announcementCommandModes = JsonOutput.toJson([(command): 'alwaysCoordinatorStream'])

    when:
    driver."${command}"('http://example.test/clip.mp3')

    then:
    playerRequestMessages().any { Map entry -> entry.action == 'enqueueAudioClip' }
    driver.runtimeState.directStreamTtsRestore == null

    where:
    command << ['speak', 'playTrackAndRestore']
  }
}
