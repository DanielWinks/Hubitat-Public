// SPDX-License-Identifier: MIT
// Build release copies only. Keep the license and line numbers (including stack traces) intact.
import org.codehaus.groovy.antlr.parser.GroovyRecognizer
import org.codehaus.groovy.antlr.parser.GroovyTokenTypes
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.SourceUnit
import groovyjarjarantlr.collections.AST

AST parseSource(String source) {
  GroovyRecognizer parser = GroovyRecognizer.make(new StringReader(source))
  parser.compilationUnit()
  return parser.getAST()
}

// These fields are read from outside their script (including the regression harness).
// Keep the release and migration markers visible to source inspection as well.
Set<String> retainedFields() {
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

// Conversion runs before @Field transforms and requires no hub classes. Only accept
// variable expressions, never a property name, local declaration or map key.
class FieldReads extends CodeVisitorSupport {
  final Map<Integer, Map<Integer, String>> reads = [:].withDefault { [:] }
  final Map<Integer, String> literalTypes = [:]
  final Set<String> numericSites = [] as Set

  @Override
  void visitVariableExpression(VariableExpression variable) {
    reads[variable.lineNumber][variable.columnNumber] = variable.name
  }

  @Override
  void visitDeclarationExpression(DeclarationExpression declaration) {
    if(declaration.rightExpression instanceof ConstantExpression) {
      literalTypes[declaration.lineNumber] = declaration.rightExpression.value?.getClass()?.simpleName
    }
    declaration.rightExpression.visit(this)
  }

  // Boxed fields are not interchangeable with primitive literals for identity or
  // overload resolution. Only substitute numbers used as values or scheduler delays.
  void numericSite(Expression operand) {
    if(operand instanceof VariableExpression) { numericSites.add("${operand.lineNumber}:${operand.columnNumber}".toString()) }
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
    if(call.implicitThis && call.methodAsString in ['runIn', 'runInMillis'] && call.arguments instanceof TupleExpression) {
      List arguments = call.arguments.expressions
      if(arguments) { numericSite(arguments[0]) }
    }
    super.visitMethodCallExpression(call)
  }
}

void replaceExpectedReads(AST node, Map<String, AST> literals) {
  while(node != null) {
    if(node.type == GroovyTokenTypes.IDENT && literals.containsKey(node.text)) {
      AST literal = literals[node.text]
      node.type = literal.type
      node.text = literal.text
    }
    replaceExpectedReads(node.firstChild, literals)
    node = node.nextSibling
  }
}

String inlineFields(String source, AST tree) {
  SourceUnit unit = SourceUnit.create('release.groovy', source)
  unit.parse()
  unit.completePhase()
  unit.nextPhase()
  unit.convert()
  FieldReads visitor = new FieldReads()
  unit.AST.statementBlock.visit(visitor)
  unit.AST.methods.each { method ->
    method.code?.visit(visitor)
    method.parameters.each { parameter -> parameter.initialExpression?.visit(visitor) }
  }

  String[] lines = source.split('\n', -1)
  Set<String> retained = retainedFields()
  Map<String, AST> literals = [:]
  Map<String, String> values = [:]
  Map<Integer, String> declarations = [:]
  for(AST node = tree; node != null; node = node.nextSibling) {
    if(node.type != GroovyTokenTypes.VARIABLE_DEF) { continue }
    String line = lines[node.line - 1]
    // The Player also uses private instance literals for its UPnP paths and callback names.
    def match = line =~ /^@Field (?:(?:private )?static final |private final (?=String ))(String|Integer|Long) ([A-Z][A-Z_0-9]*) *= *('[^'\\\r\n]*'|[0-9]+(?:_[0-9]+)*L?)[ \t\r]*$/
    if(!match.matches()) { continue }
    String name = match.group(2)
    String value = match.group(3)
    if(retained.contains(name)) { continue }
    if(visitor.literalTypes[node.line] != match.group(1)) { continue }
    AST identifier = node.firstChild.nextSibling.nextSibling
    if(identifier.text != name) { continue }
    literals[name] = identifier.nextSibling.firstChild
    values[name] = value
    declarations[node.line] = name
  }

  // Fail closed per field: even one occurrence outside the verified positions
  // (shadowing, quoted access, shorthand interpolation, etc.) keeps the field intact.
  lines.eachWithIndex { String line, int index ->
    def tokens = line =~ /[A-Za-z_$][A-Za-z_$0-9]*/
    while(tokens.find()) {
      String name = tokens.group().replaceFirst(/^\$/, '')
      if(!values.containsKey(name) || declarations[index + 1] == name) { continue }
      int column = tokens.start() + 1
      if(visitor.reads[index + 1][column] != name ||
          (!values[name].startsWith("'") && !visitor.numericSites.contains("${index + 1}:${column}".toString()))) {
        values.remove(name)
        literals.remove(name)
      }
    }
  }
  if(values.isEmpty()) { return source }
  // Remove only the chosen declarations from the expected tree, then check that
  // the generated file parses identically except for the intended literal leaves.
  AST previous = null
  for(AST node = tree; node != null; node = node.nextSibling) {
    if(values.containsKey(declarations[node.line])) {
      if(previous == null) { tree = node.nextSibling } else { previous.nextSibling = node.nextSibling }
      lines[node.line - 1] = lines[node.line - 1].endsWith('\r') ? '\r' : ''
    } else {
      previous = node
    }
  }
  replaceExpectedReads(tree, literals)
  String result = lines.join('\n').replaceAll(/[A-Za-z_$][A-Za-z_$0-9]*/) { String token -> values[token] ?: token }
  if(!tree.equalsList(parseSource(result))) {
    throw new IllegalStateException('Inlining changed the Groovy syntax tree beyond the approved substitutions')
  }
  println("Inlined ${values.size()} literal fields")
  return result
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
  return inlineFields(compact, tree)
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
