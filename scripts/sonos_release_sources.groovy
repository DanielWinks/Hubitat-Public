// SPDX-License-Identifier: MIT
// Build release copies only. Keep the license and line numbers (including stack traces) intact.
import org.codehaus.groovy.antlr.parser.GroovyRecognizer
import org.codehaus.groovy.antlr.parser.GroovyTokenTypes
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.CatchStatement
import org.codehaus.groovy.ast.stmt.ForStatement
import org.codehaus.groovy.control.SourceUnit
import groovyjarjarantlr.collections.AST

AST parseSource(String source) {
  GroovyRecognizer parser = GroovyRecognizer.make(new StringReader(source))
  parser.compilationUnit()
  return parser.getAST()
}

// Production code never reads these across scripts, but the regression harness does. Every
// other field that is fully inlined disappears; these stay in the constants map, where the
// harness resolves `script.NAME`.
Set<String> publishedFields() {
  return '''
    SAC_RELEASE CODE_REVISION GROUP_COMMAND_INBOX_MEMORY_KEY GROUP_REQUEST_RESULTS_MEMORY_KEY GROUP_COMMAND_INBOX_STALE_MS
    GROUP_ANNOUNCEMENT_SUBMISSIONS_KEY ZGT_PAYLOAD_STATE_KEY READY_FOR_ZGT_STATE_KEY
    ZGT_ELECTION_PAYLOAD_TIMEOUT_MS HUB_LOAD_WARNING_MEMORY_KEY HUB_LOAD_RECOVERY_QUIET_MS
    HUB_LOAD_RECOVERY_MIN_INTERVAL_MS HUB_LOAD_RECOVERY_BUSY_RETRY_MS HUB_LOAD_RECOVERY_PLAYER_GAP_MS
    HUB_LOAD_RECOVERY_REASON HUB_LOAD_RECOVERY_IDLE_RECHECK_MS HUB_LOAD_RECOVERY_IDLE_WAIT_MAX_MS
    PENDING_VOLUME_RECALC_MEMORY_KEY PLAYER_STARTUP_SESSION_MEMORY_KEY STARTUP_BOOT_UPTIME_SECONDS
    STARTUP_LAG_BACKSTOP_MS STARTUP_LAG_SAMPLE_INTERVAL_MS STARTUP_SHORT_COLLECT_QUIET_MS
    STARTUP_COLLECT_CAP_MS STARTUP_ZGT_QUIET_MS STARTUP_PLAYER_ACK_TIMEOUT_MS STARTUP_PLAYER_HARD_LIMIT_MS
    STARTUP_CATALOG_TIMEOUT_MS PENDING_GROUP_ASSEMBLIES_MEMORY_KEY DEFERRED_PLAYER_COMMANDS_STATE_KEY
    PRESET_CONFIG_DATA_KEY GRC_FOLLOWER_HOLD_MS PENDING_GROUP_STATE_QUEUE_KEY BATTERY_PROBE_TIMEOUT_SECONDS
    WS_PING_INTERVAL_SECONDS WS_DISCONNECTED_SINCE_KEY WS_RETRY_SCHEDULED_KEY TRANSPORT_STATUS_SNAPSHOT_KEY
    ANNOUNCEMENT_PLAYBACK_SNAPSHOT_KEY INITIALIZED_RUNTIME_KEY INIT_SEEN_RUNTIME_PREFIX LOCAL_PREP_RUNTIME_KEY
    STARTUP_TOKEN_RUNTIME_KEY STARTUP_PHASES_RUNTIME_KEY STARTUP_FALLBACK_MAX_WAIT_SECONDS
    STARTUP_NOTIFY_REPORT_UNTIL_RUNTIME_KEY STARTUP_PHASE_ABANDON_MS UPNP_REQUEST_TIMEOUT_SECONDS
    UPNP_RETRY_BASE_DELAY_SECONDS CATALOG_BROWSE_RETRY_MILLIS CATALOG_BROWSE_CLAIM_TIMEOUT_MILLIS
    ZGT_ELIGIBLE_RUNTIME_KEY ZGT_OFFLINE_REPORTED_RUNTIME_KEY CATALOG_REFRESH_OWNER_RUNTIME_KEY AVT_SENT_RUNTIME_KEY
  '''.tokenize() as Set
}

class FieldRead {
  String name
  int line
  int column
  boolean numeric   // operand of arithmetic/comparison or a runIn delay: a primitive literal is equivalent
}

// Conversion runs before @Field transforms and requires no hub classes.
class FieldReads extends CodeVisitorSupport {
  final Map<String, FieldRead> reads = [:]
  final Map<Integer, String> literalTypes = [:]
  final Set<String> numericSites = [] as Set
  final Set<String> shadowed = [] as Set       // also locals, parameters or methods of the same name
  final Set<Integer> implicitCalls = [] as Set // lines that call a script method

  static String site(int line, int column) { return "${line}:${column}".toString() }

  @Override
  void visitVariableExpression(VariableExpression variable) {
    reads[site(variable.lineNumber, variable.columnNumber)] = new FieldRead(name: variable.name,
      line: variable.lineNumber, column: variable.columnNumber)
  }

  @Override
  void visitDeclarationExpression(DeclarationExpression declaration) {
    if(declaration.rightExpression instanceof ConstantExpression) {
      literalTypes[declaration.lineNumber] = declaration.rightExpression.value?.getClass()?.simpleName
    }
    if(!declaration.annotations.any { it.classNode.name in ['Field', 'groovy.transform.Field'] }) {
      if(declaration.multipleAssignmentDeclaration) {
        shadowed.addAll(declaration.tupleExpression.expressions*.name)
      } else { shadowed.add(declaration.variableExpression.name) }
    }
    declaration.rightExpression.visit(this)
  }

  void visitParameters(parameters) {
    parameters?.each { parameter ->
      shadowed.add(parameter.name)
      parameter.initialExpression?.visit(this)
    }
  }

  @Override
  void visitClosureExpression(ClosureExpression closure) {
    visitParameters(closure.parameters)
    super.visitClosureExpression(closure)
  }

  @Override
  void visitForLoop(ForStatement loop) {
    shadowed.add(loop.variable.name)
    super.visitForLoop(loop)
  }

  @Override
  void visitCatchStatement(CatchStatement statement) {
    shadowed.add(statement.variable.name)
    super.visitCatchStatement(statement)
  }

  // Boxed fields are not interchangeable with primitive literals for identity or
  // overload resolution. Only substitute numbers used as values or scheduler delays.
  void numericSite(Expression operand) {
    if(operand instanceof VariableExpression) { numericSites.add(site(operand.lineNumber, operand.columnNumber)) }
  }

  @Override
  void visitBinaryExpression(BinaryExpression expression) {
    if(expression.operation.text in ['+', '-', '*', '/', '<', '<=', '>', '>=']) {
      numericSite(expression.leftExpression)
      numericSite(expression.rightExpression)
    }
    super.visitBinaryExpression(expression)
  }

  @Override
  void visitMethodCallExpression(MethodCallExpression call) {
    if(call.implicitThis) {
      implicitCalls.add(call.lineNumber)
      if(call.methodAsString) { shadowed.add(call.methodAsString) }
      if(call.methodAsString in ['runIn', 'runInMillis'] && call.arguments instanceof TupleExpression) {
        List arguments = call.arguments.expressions
        if(arguments) { numericSite(arguments[0]) }
      }
    }
    super.visitMethodCallExpression(call)
  }
}

// One top-level `@Field [private] static final` declaration, on whole lines of its own.
class ConstantField {
  String name
  String type
  int first
  int last
  String literal   // set when every value read may use this literal
  boolean instance // `private final String`: can be inlined, never moved
}

void collectIdentifiers(AST node, Map<String, List<String>> found) {
  while(node != null) {
    if(node.type == GroovyTokenTypes.IDENT) {
      found.get(node.text, []).add(FieldReads.site(node.line, node.column))
    }
    collectIdentifiers(node.firstChild, found)
    node = node.nextSibling
  }
}

// Swap the approved identifier leaves for the tree of their replacement text.
int replaceExpectedReads(AST parent, Map<String, String> replacements) {
  int count = 0
  AST previous = null
  AST node = parent.firstChild
  while(node != null) {
    String text = node.type == GroovyTokenTypes.IDENT ? replacements[FieldReads.site(node.line, node.column)] : null
    if(text != null) {
      AST fresh = parseSource(text).firstChild
      fresh.nextSibling = node.nextSibling
      if(previous == null) { parent.firstChild = fresh } else { previous.nextSibling = fresh }
      node = fresh
      count++
    } else {
      count += replaceExpectedReads(node, replacements)
    }
    previous = node
    node = node.nextSibling
  }
  return count
}

FieldReads readFields(String source) {
  SourceUnit unit = SourceUnit.create('release.groovy', source)
  unit.parse()
  unit.completePhase()
  unit.nextPhase()
  unit.convert()
  FieldReads visitor = new FieldReads()
  unit.AST.statementBlock.visit(visitor)
  unit.AST.methods.each { method ->
    visitor.shadowed.add(method.name)
    visitor.visitParameters(method.parameters)
    method.code?.visit(visitor)
  }
  return visitor
}

// Groovy reports a lone value in `${NAME}` or `(NAME)` at its opening bracket. Point such a
// read at the identifier itself, but only when the syntax tree has that identifier there.
void alignReads(FieldReads visitor, String[] lines, Map<String, List<String>> identifiers) {
  Map<String, FieldRead> aligned = [:]
  visitor.reads.each { String at, FieldRead read ->
    int start = read.column - 1
    String line = read.line > 0 ? lines[read.line - 1] : ''
    int column = start
    while(column >= 0 && column < line.length() && line[column] in ['(', '{', ' ']) { column++ }
    String site = FieldReads.site(read.line, column + 1)
    if(column > start && identifiers[read.name]?.contains(site)) {
      read.column = column + 1
      if(visitor.numericSites.contains(at)) { visitor.numericSites.add(site) }
      aligned[site] = read
    } else { aligned.putIfAbsent(at, read) }
  }
  visitor.reads.clear()
  visitor.reads.putAll(aligned)
}

/**
 * Groovy 2.4 walks the whole script class twice for every @Field, so each one costs time in
 * proportion to the file. Replace literal reads with the literal, then hold what is left of the
 * `static final` fields in one map. Each value is still created once, when the class loads, and
 * is read by a typed lookup in place. Do not add getters: Hubitat pays for the script's method
 * table while running, and about 80 more methods cost the C-7 Controller 2-3 ms per execution.
 * A field that is not fully understood stays a field.
 */
String optimizeFields(String source, AST tree) {
  FieldReads visitor = readFields(source)
  String[] lines = source.split('\n', -1)
  Map<String, List<String>> identifiers = [:]
  collectIdentifiers(tree, identifiers)
  alignReads(visitor, lines, identifiers)

  Map<String, ConstantField> fields = [:]
  Set<String> repeated = [] as Set
  Map<String, List<Integer>> staticDeclarations = [:] // every static @Field initializer, movable or not
  for(AST node = tree; node != null; node = node.nextSibling) {
    if(node.type != GroovyTokenTypes.VARIABLE_DEF) { continue }
    def match = lines[node.line - 1] =~ /(?s)^@Field (.*?)([A-Za-z_][A-Za-z_0-9]*) *=(?!=).*/
    if(!match.matches()) { continue }
    String name = match.group(2)
    if(match.group(1).contains('static')) { staticDeclarations[name] = [node.line, node.lineLast] }
    def kind = match.group(1) =~ /^(?:(?:private )?static final |(private final )(?=String ))(\S.*?) *$/
    if(!kind.matches()) { continue }
    // The declaration must own its lines, or blanking them would remove something else.
    int next = node.nextSibling == null ? Integer.MAX_VALUE : node.nextSibling.line
    String tail = lines[node.lineLast - 1].substring(Math.min(node.columnLast - 1, lines[node.lineLast - 1].length()))
    if(node.column != 1 || next <= node.lineLast || tail.trim()) { continue }
    if(fields.containsKey(name)) { repeated.add(name) }
    ConstantField field = new ConstantField(name: name, type: kind.group(2), first: node.line, last: node.lineLast,
      instance: kind.group(1) != null)
    def literal = lines[node.line - 1] =~ /= *('[^'\\\r\n]*'|[0-9]+(?:_[0-9]+)*L?)[ \t\r]*$/
    if(field.first == field.last && literal.find() && field.type in ['String', 'Integer', 'Long'] &&
        visitor.literalTypes[field.first] == field.type) { field.literal = literal.group(1) }
    fields[name] = field
  }

  // Every identifier with this name must be the declaration or a value read we can rewrite.
  Closure<String> declarationSite = { ConstantField field ->
    int column = lines[field.first - 1].indexOf(field.name, lines[field.first - 1].indexOf(field.type) + field.type.length()) + 1
    return FieldReads.site(field.first, column)
  }
  fields.values().removeAll { ConstantField field ->
    if(repeated.contains(field.name) || visitor.shadowed.contains(field.name)) { return true }
    String declared = declarationSite(field)
    return identifiers[field.name].any { String at -> at != declared && visitor.reads[at]?.name != field.name } ||
      visitor.reads.values().any { FieldRead read -> read.name == field.name && !identifiers[field.name].contains(
        FieldReads.site(read.line, read.column)) } ||
      // `"$NAME"` cannot hold a call or literal; it would need braces.
      visitor.reads.values().any { FieldRead read -> read.name == field.name && read.column > 1 &&
        lines[read.line - 1][read.column - 2] == '$' }
  }

  Closure<List<FieldRead>> readsOf = { String name -> visitor.reads.values().findAll { it.name == name } as List<FieldRead> }
  Closure<Boolean> literalAt = { FieldRead read ->
    ConstantField field = fields[read.name]
    return field.literal != null && (field.type == 'String' || read.numeric)
  }
  visitor.reads.each { String at, FieldRead read -> read.numeric = visitor.numericSites.contains(at) }

  // Moving is only safe when creation order cannot matter: the value reads no other field and
  // calls no script method, and no remaining static field needs it while the class loads.
  Set<String> moved = fields.values().findAll { !it.instance }*.name as Set
  Closure<List<FieldRead>> readsBetween = { List<Integer> span ->
    visitor.reads.values().findAll { it.line >= span[0] && it.line <= span[1] } as List<FieldRead>
  }
  moved.removeAll { String name ->
    ConstantField field = fields[name]
    if(field.literal != null) { return false }
    if(visitor.implicitCalls.any { it >= field.first && it <= field.last }) { return true }
    return readsBetween([field.first, field.last]).any { FieldRead read ->
      (read.name == 'this' || read.name ==~ /[a-z].*/) || (staticDeclarations.containsKey(read.name) &&
        !(fields.containsKey(read.name) && literalAt(read))) || (identifiers.containsKey(read.name) &&
        !staticDeclarations.containsKey(read.name) && !(read.name ==~ /[A-Z][a-z].*/))
    }
  }
  boolean changed = true
  while(changed) {
    changed = false
    staticDeclarations.each { String owner, List<Integer> span ->
      if(moved.contains(owner)) { return }
      readsBetween(span).each { FieldRead read ->
        if(moved.contains(read.name) && !literalAt(read)) { changed |= moved.remove(read.name) }
      }
    }
  }

  Set<String> published = publishedFields()
  List<ConstantField> entries = []
  Set<String> removed = [] as Set
  fields.each { String name, ConstantField field ->
    boolean inlined = readsOf(name).every(literalAt)
    if(inlined && (field.instance || !published.contains(name))) { removed.add(name); return }
    if(!moved.contains(name)) { return }
    removed.add(name)
    entries.add(field)
  }
  // One field replacing one field buys nothing.
  if(entries.size() == 1) {
    removed.remove(entries[0].name)
    entries.clear()
  }
  if(removed.isEmpty()) { return source }

  Map<String, String> replacements = [:]
  visitor.reads.each { String at, FieldRead read ->
    if(!fields.containsKey(read.name)) { return }
    if(literalAt(read) && removed.contains(read.name)) {
      replacements[at] = fields[read.name].literal
    } else if(removed.contains(read.name)) {
      replacements[at] = "((${fields[read.name].type}) SAC_CONSTANTS.get('${read.name}'))".toString()
    }
  }

  // Apply edits right to left so earlier columns stay valid. Line numbers never move.
  visitor.reads.findAll { replacements.containsKey(it.key) }.values().sort { -it.column }.each { FieldRead read ->
    String line = lines[read.line - 1]
    int start = read.column - 1
    if(!line.startsWith(read.name, start)) { throw new IllegalStateException("Lost ${read.name} on line ${read.line}") }
    lines[read.line - 1] = line.substring(0, start) + replacements[FieldReads.site(read.line, read.column)] +
      line.substring(start + read.name.length())
  }
  StringBuilder appendix = new StringBuilder()
  if(entries) {
    appendix.append('@Field static final Map<String, Object> SAC_CONSTANTS = [\n')
    appendix.append(entries.collect { ConstantField field ->
      String text = lines[(field.first - 1)..(field.last - 1)].join('\n')
      String value = text.substring(text.indexOf('=', text.indexOf(" ${field.name}")) + 1).trim()
      return "${field.name}: (${field.type}) (${value})"
    }.join(',\n')).append('\n]\n')
  }

  // Blank the removed declarations, in the text and in the expected tree.
  Set<Integer> starts = [] as Set
  removed.each { String name ->
    starts.add(fields[name].first)
    (fields[name].first..fields[name].last).each { int line ->
      lines[line - 1] = lines[line - 1].endsWith('\r') ? '\r' : ''
    }
  }
  String body = lines.join('\n')
  if(appendix.length() && !body.endsWith('\n')) { body += '\n' }
  String result = body + appendix

  // The output must parse as the original tree with only the approved leaves and declarations
  // changed, followed by exactly the generated tail.
  AST root = new groovyjarjarantlr.CommonAST()
  root.firstChild = tree
  int expectedCount = replacements.size()
  if(replaceExpectedReads(root, replacements) != expectedCount) {
    throw new IllegalStateException('A field read was not found in the Groovy syntax tree')
  }
  AST previous = null
  Map<String, AST> values = [:]
  for(AST node = root.firstChild; node != null; node = node.nextSibling) {
    if(node.type == GroovyTokenTypes.VARIABLE_DEF && starts.contains(node.line)) {
      AST child = node.firstChild
      while(child.type != GroovyTokenTypes.ASSIGN) { child = child.nextSibling }
      values[node.line as String] = child.firstChild
      if(previous == null) { root.firstChild = node.nextSibling } else { previous.nextSibling = node.nextSibling }
    } else {
      previous = node
    }
  }
  if(appendix.length()) {
    AST tail = parseSource(appendix.toString())
    if(entries) { verifyEntries(tail, entries, values) }
    if(previous == null) { root.firstChild = tail } else { previous.nextSibling = tail }
  }
  if(!root.firstChild.equalsList(parseSource(result))) {
    throw new IllegalStateException('Moving fields changed the Groovy syntax tree beyond the approved substitutions')
  }
  println("Removed ${removed.size()} fields: ${entries.size()} held in one map, ${removed.size() - entries.size()} literals")
  return result
}

// Each map entry must be the field's own initializer behind a cast to its declared type.
void verifyEntries(AST tail, List<ConstantField> entries, Map<String, AST> values) {
  List<AST> casts = []
  Closure collect
  collect = { AST node ->
    for(AST at = node; at != null; at = at.nextSibling) {
      if(at.type == GroovyTokenTypes.LABELED_ARG) { casts.add(at) } else { collect(at.firstChild) }
    }
  }
  AST only = new groovyjarjarantlr.CommonAST()
  only.initialize(tail)
  only.firstChild = tail.firstChild
  collect(only)
  if(casts.size() != entries.size()) { throw new IllegalStateException('Unexpected generated constants map') }
  entries.eachWithIndex { ConstantField field, int index ->
    AST key = casts[index].firstChild
    AST cast = key.nextSibling?.firstChild
    AST value = cast?.type == GroovyTokenTypes.TYPECAST ? cast.firstChild.nextSibling : null
    AST expected = values[field.first as String]
    // Parentheses only wrap the value in further EXPR nodes.
    while(value?.type == GroovyTokenTypes.EXPR) { value = value.firstChild }
    while(expected.type == GroovyTokenTypes.EXPR) { expected = expected.firstChild }
    if(key.text != field.name || value == null || !value.equalsTree(expected)) {
      throw new IllegalStateException("Generated constant differs from its field: ${field.name}")
    }
  }
}

// Discovery embeds CSS and JavaScript comments inside multiline GStrings. They
// are part of the rendered page, not Groovy comments. Protect the whole span.
void protectStrings(AST node, BitSet protectedLines) {
  while(node != null) {
    if(node.type in [GroovyTokenTypes.STRING_LITERAL, GroovyTokenTypes.STRING_CONSTRUCTOR]) {
      if(node.lineLast > node.line) { protectedLines.set(node.line, node.lineLast + 1) }
    } else {
      protectStrings(node.firstChild, protectedLines)
    }
    node = node.nextSibling
  }
}

String compactSource(String source) {
  int end = source.indexOf('*/') + 2
  if(end < 2 || !source.substring(0, end).contains('MIT License')) {
    throw new IllegalArgumentException('Expected a leading MIT license')
  }
  // Only propose removal of whole comment lines. A lookalike inside a multiline
  // literal must never ship: compare the full Groovy 2.4 syntax trees before writing.
  AST original = parseSource(source)
  BitSet protectedLines = new BitSet()
  protectStrings(original, protectedLines)
  def comments = source =~ /(?m)^[ \t]*(?:\/\/[^\r\n]*|\/\*(?s:.*?)\*\/)[ \t]*$/
  StringBuffer output = new StringBuffer()
  int offset = 0
  int line = 1
  while(comments.find()) {
    if(comments.start() < end) { continue }
    line += source.substring(offset, comments.start()).count('\n')
    offset = comments.start()
    if(protectedLines.get(line)) { continue }
    comments.appendReplacement(output, comments.group().replaceAll(/[^\r\n]/, ''))
  }
  String compact = comments.appendTail(output).toString()
  AST tree = parseSource(compact)
  if(!original.equalsList(tree)) {
    throw new IllegalStateException('Comment removal changed the Groovy syntax tree')
  }
  return optimizeFields(compact, tree)
}

File output = new File(args[0])
output.mkdirs()
for(String path in args.drop(1)) {
  File input = new File(path)
  File asset = new File(output, input.name)
  if(asset.canonicalFile == input.canonicalFile) { throw new IllegalArgumentException('Refusing to edit source') }
  asset.setText(compactSource(input.getText('UTF-8')), 'UTF-8')
  println("${input.name}: ${input.length()} -> ${asset.length()} bytes")
}
