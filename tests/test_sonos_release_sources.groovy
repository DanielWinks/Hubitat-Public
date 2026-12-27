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
List<String> body = result.readLines()
List<String> input = original.readLines()
int constants = body.findIndexOf { it.contains('SAC_CONSTANTS = [') }
// Existing lines keep their numbers (stack traces); generated lines only follow them.
assert constants == input.size()
assert result.startsWith('/* MIT License */')
assert body[2..5] == ['', '', '', '']
assert body[6] == "@Field final List KEYS = ['someKey']"
// Shadowed, property-style and shorthand reads are not rewritten, so those fields stay.
assert body[8..10] == input[8..10]
assert body[13] == input[13]
// Changing and derived values: a non-final field stays, a final one moves with its declared type.
assert body[15] == input[15]
assert result.contains('DERIVED: (Integer) (1 + 1)')
assert result.contains('COERCED: (Long) (9)')
assert result.contains("return [KEYS, 'someKey', 12 + 1, ((Boolean) SAC_CONSTANTS.get('READY')), 0L + 9000L, LOCAL, PARAM, this.PROP, 'display',")
assert result.contains("((Integer) SAC_CONSTANTS.get('DERIVED')), CHANGING, ((Long) SAC_CONSTANTS.get('COERCED')), '1.2.3']")
assert result.contains("SAC_RELEASE: (String) ('1.2.3')")
Script before = new GroovyShell().parse(original)
Script after = new GroovyShell().parse(result)
assert before.read() == after.read()
assert before.read()*.getClass() == after.read()*.getClass()
assert before.display() == after.display()
assert before.local() == after.local()
assert before.param(99) == after.param(99)
// More script methods slow every Hubitat execution, so none may be generated.
assert after.class.declaredMethods*.name.toSet() == before.class.declaredMethods*.name.toSet()

// Shared objects, class-load order, closures, static methods and lone interpolated values.
String shared = '''/* MIT License */
import groovy.transform.CompileStatic
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap
@Field static final ConcurrentHashMap<String, Object> MEMORY = new ConcurrentHashMap<String, Object>()
@Field static final Set<String> NAMES = Collections.unmodifiableSet(new HashSet<String>([
  'one', 'two'
]))
@Field static final Object LOCK = new Object()
@Field static final List<String> BASE = ['b']
@Field final List<String> COPY = BASE + ['c']
@Field static final List<String> COMPUTED = build()
@Field static final Integer LIMIT = 1000
@Field static final String NAME = 'name'
@Field static final List<String> OPTIONS = ['x', 'y']
@Field static ConcurrentHashMap<String, Object> later = new ConcurrentHashMap<String, Object>()
static List<String> build() { return ['built'] }
Object put(String key, Object value) { synchronized(LOCK) { MEMORY.put(key, value) }; return MEMORY }
@CompileStatic static Integer limit() { return LIMIT }
@CompileStatic Boolean same() { return LIMIT.is(LIMIT) && LOCK.is(LOCK) }
@CompileStatic List<String> typed() { return NAMES.isEmpty() ? null : OPTIONS.findAll { String it -> it != 'x' } }
String text() { return "${LIMIT}/${NAME}/${LIMIT + 1}" }
Object delegated() {
  Closure body = { OPTIONS.size() }
  body.delegate = [OPTIONS: []]
  body.resolveStrategy = Closure.DELEGATE_FIRST
  return body.call()
}
Object all() { return [NAMES, COPY, COMPUTED, [(NAME): 1], typed(), limit(), same(), text(), delegated()] }
'''
String moved = generator.compactSource(shared)
assert (moved =~ /(?m)^@Field static final \S+.*? (\w+) =/).collect { it[1] } == ['COMPUTED', 'SAC_CONSTANTS']
Script beforeShared = new GroovyShell().parse(shared)
Script afterShared = new GroovyShell().parse(moved)
assert beforeShared.all() == afterShared.all()
assert afterShared.put('a', 1).is(afterShared.class.newInstance().put('b', 2)) // one map per class load
assert moved.contains("((List<String>) SAC_CONSTANTS.get('OPTIONS')).size()")
assert generator.compactSource(shared.replace('\n', '\r\n')).readLines() == moved.readLines()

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
assert !safe.contains('@Field static final Integer')
assert safe.contains('runInMillis(3000L')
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
