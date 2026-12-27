// SPDX-License-Identifier: MIT
// Exercise the release generator under its own Groovy 2.4.21 parser, not Spock's Groovy.
Script generator = new GroovyShell().parse(new File('../scripts/sonos_release_sources.groovy'))
String original = '''/* MIT License */
import groovy.transform.Field
@Field static final String KEY = 'someKey'
@Field static final Integer COUNT = 12
@Field static final Long WAIT_MS = 9000L
@Field static final Boolean READY = true
@Field final List KEYS = [KEY]
@Field static final String SAC_RELEASE = '1.2.3'
@Field static final Integer LOCAL = 3
@Field static final Integer PARAM = 4
@Field static final Integer PROP = 5
@Field static final String LABEL = 'display'
@Field static final Integer NAMED = 6
@Field static final Integer SHORT = 7
@Field static final Integer DERIVED = 1 + 1
@Field static Integer CHANGING = 1
@Field static final Long COERCED = 9
int local() { int LOCAL = 8; return LOCAL }
int param(int PARAM) { return PARAM }
String display() { return "LABEL: $SHORT" }
Object read() {
  return [KEYS, KEY, COUNT + 1, READY, 0L + WAIT_MS, LOCAL, PARAM, this.PROP, LABEL,
          [NAMED: NAMED], DERIVED, CHANGING, COERCED, SAC_RELEASE]
}
'''
String result = generator.compactSource(original)
assert result.readLines().size() == original.readLines().size()
assert result.startsWith('/* MIT License */')
assert result.readLines()[2..4] == ['', '', '']
assert result.contains("List KEYS = ['someKey']")
assert result.contains("return [KEYS, 'someKey', 12 + 1, READY, 0L + 9000L")
assert result.readLines()[7..19] == original.readLines()[7..19]
Script before = new GroovyShell().parse(original)
Script after = new GroovyShell().parse(result)
assert before.read() == after.read()
assert before.display() == after.display()
assert before.local() == after.local()
assert before.param(99) == after.param(99)

String subscription = '''/* MIT License */
import groovy.transform.Field
@Field private final String CALLBACK = 'onNotify'
@Field private final String PATH = '/Event'
@Field private final String EXPLICIT = 'keep'
@Field static final Long TIMEOUT = 30_000L
Object request() { return [CALLBACK, PATH, this.EXPLICIT, TIMEOUT + 1] }
'''
String compact = generator.compactSource(subscription)
assert compact.contains("['onNotify', '/Event', this.EXPLICIT, 30_000L + 1]")
assert new GroovyShell().parse(compact).request() == new GroovyShell().parse(subscription).request()

String boxed = '''/* MIT License */
import groovy.transform.Field
import groovy.transform.CompileStatic
@Field static final Integer TOO_BIG = 2147483648
@Field static final Integer IDENTITY = 1000
@Field static final Integer OVERLOAD = 42
@Field static final Long PAUSE = 3000L
String pick(Integer value) { return 'boxed' }
String pick(int value) { return 'primitive' }
@CompileStatic String selected() { return pick(OVERLOAD) }
Object check() { return [IDENTITY.is(IDENTITY), TOO_BIG + 1, selected()] }
void delay() { runInMillis(PAUSE, 'check') }
'''
String safe = generator.compactSource(boxed)
assert safe == boxed.replace('@Field static final Long PAUSE = 3000L', '').replace('runInMillis(PAUSE', 'runInMillis(3000L')
assert new GroovyShell().parse(safe).check() == [true, -2147483647, 'boxed']

String page = '''/* MIT License */
// remove me
String text = """one
// literal
two"""
String css = """${text}
  /* keep this CSS */
  // keep this script
${text}"""
/* remove me */
'''
for(String newline in ['\n', '\r\n']) {
  String source = page.replace('\n', newline)
  assert generator.compactSource(source) == source.replace('// remove me', '').replace('/* remove me */', '')
}
