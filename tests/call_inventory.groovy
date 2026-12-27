// SPDX-License-Identifier: MIT
// From tests/: ./gradlew callInventory (uses the project's Groovy 5 parser)
// Conversion only: no Hubitat classes, transforms, include expansion or execution.
// TSV cells escape backslash, tab, CR and LF. Locations are 1-based, ends exclusive.
// Receivers and assignment RHSs are source expressions, not resolved dispatch targets.
import groovy.transform.CompileStatic
import org.codehaus.groovy.ast.*
import org.codehaus.groovy.ast.expr.*
import org.codehaus.groovy.control.SourceUnit
import java.nio.file.Files
import java.nio.file.Path

@CompileStatic
class Inventory extends ClassCodeVisitorSupport {
  SourceUnit sourceUnit
  String file
  List<String> lines
  Writer calls
  Writer declarations
  Writer aliases
  String owner
  String caller = '<initializer>'
  int callerLine = 0
  Map<String, Integer> counts = [:]
  // Property initializers also appear on their backing fields.
  Set<Expression> seen = Collections.newSetFromMap(new IdentityHashMap<Expression, Boolean>())

  static void row(Writer out, List cells) {
    out.write(cells.collect { Object v ->
      String.valueOf(v).replace('\\', '\\\\').replace('\t', '\\t').replace('\r', '\\r').replace('\n', '\\n')
    }.join('\t') + '\n')
  }

  // For an intermediate call Groovy can start the node at '(' or '{'.
  static Expression start(Expression e) {
    if (e instanceof MethodCallExpression || e instanceof PropertyExpression) {
      Expression first = e instanceof MethodCallExpression ?
          (e.implicitThis ? e.method : start(e.objectExpression)) : start(((PropertyExpression)e).objectExpression)
      if (first.lineNumber > 0 && (first.lineNumber < e.lineNumber ||
          (first.lineNumber == e.lineNumber && first.columnNumber < e.columnNumber))) {
        return first
      }
    }
    return e
  }

  String source(Expression e) {
    if (e.lineNumber < 1 || e.lastLineNumber < 1) { return e.text }
    Expression first = start(e)
    List<String> parts = new ArrayList<>(lines.subList(first.lineNumber - 1, e.lastLineNumber))
    String end = parts.last()
    parts[parts.size() - 1] = end.substring(0, end.offsetByCodePoints(0, e.lastColumnNumber - 1))
    parts[0] = parts[0].substring(parts[0].offsetByCodePoints(0, first.columnNumber - 1))
    return parts.join('\n')
  }

  void count(String kind) {
    counts[kind] = counts.getOrDefault(kind, 0) + 1
  }

  @Override
  void visitClass(ClassNode node) {
    owner = node.name
    super.visitClass(node)
  }

  @Override
  protected void visitConstructorOrMethod(MethodNode node, boolean constructor) {
    caller = node.isScriptBody() ? '<script>' : node.name
    callerLine = Math.max(0, node.lineNumber)
    if (callerLine && !node.isScriptBody()) {
      count('declaration')
      row(declarations, [file, callerLine, node.columnNumber, node.lastLineNumber, node.lastColumnNumber,
                         owner, caller, node.parameters.collect { Parameter p ->
                           p.type.name + ' ' + p.name + (p.hasInitialExpression() ? '=?' : '')
                         }.join(', '), node.returnType.name, node.isStatic()])
    }
    for (Parameter p : node.parameters) { p.initialExpression?.visit(this) }
    super.visitConstructorOrMethod(node, constructor)
    caller = '<initializer>'
    callerLine = 0
  }

  void recordSite(Expression e, String kind, String receiver, Expression name, String fixed = null,
                  boolean safe = false, boolean spread = false) {
    if (e.lineNumber < 1 || !seen.add(e)) { return }
    boolean dynamic = name != null && !(name instanceof ConstantExpression)
    String method = fixed != null ? fixed : (dynamic ? source(name) : name.text)
    count(kind)
    Expression first = start(e)
    row(calls, [file, first.lineNumber, first.columnNumber, e.lastLineNumber, e.lastColumnNumber,
                owner, caller, callerLine, kind, receiver, method, dynamic, safe, spread,
                name?.lineNumber ?: e.lineNumber, name?.columnNumber ?: e.columnNumber])
  }

  @Override
  void visitMethodCallExpression(MethodCallExpression e) {
    recordSite(e, 'call', e.implicitThis ? '<implicit>' : source(e.objectExpression), e.method,
               null, e.safe, e.spreadSafe)
    super.visitMethodCallExpression(e)
  }

  @Override
  void visitStaticMethodCallExpression(StaticMethodCallExpression e) {
    recordSite(e, 'static', e.ownerType.name, null, e.method)
    super.visitStaticMethodCallExpression(e)
  }

  @Override
  void visitConstructorCallExpression(ConstructorCallExpression e) {
    recordSite(e, 'constructor', e.type.name, null, '<init>')
    super.visitConstructorCallExpression(e)
  }

  @Override
  void visitPropertyExpression(PropertyExpression e) {
    recordSite(e, 'property', source(e.objectExpression), e.property, null, e.safe, e.spreadSafe)
    super.visitPropertyExpression(e)
  }

  @Override
  void visitAttributeExpression(AttributeExpression e) {
    recordSite(e, 'attribute', source(e.objectExpression), e.property, null, e.safe, e.spreadSafe)
    super.visitAttributeExpression(e)
  }

  @Override
  void visitMethodPointerExpression(MethodPointerExpression e) {
    recordSite(e, e instanceof MethodReferenceExpression ? 'reference' : 'pointer', source(e.expression), e.methodName)
    super.visitMethodPointerExpression(e)
  }

  @Override
  void visitBinaryExpression(BinaryExpression e) {
    if (e.operation.text == '=' && e.leftExpression instanceof VariableExpression &&
        e.rightExpression.lineNumber > 0 && seen.add(e)) {
      count('assignment')
      row(aliases, [file, e.lineNumber, e.columnNumber, owner, caller, callerLine,
                    e.leftExpression.text, source(e.rightExpression)])
    }
    super.visitBinaryExpression(e)
  }
}

Path output = Files.createDirectories(Path.of('tests/build/sonos-audit'))
List<Path> files = []
for (String root : ['Apps', 'Drivers', 'Libraries']) {
  Files.walk(Path.of(root)).withCloseable { paths ->
    files.addAll(paths.filter { Path p -> p.toString().endsWith('.groovy') && !Files.isDirectory(p) }.toList())
  }
}
Map totals = [:].withDefault { 0 }
try (Writer calls = Files.newBufferedWriter(output.resolve('calls.tsv'))
     Writer declarations = Files.newBufferedWriter(output.resolve('declarations.tsv'))
     Writer aliases = Files.newBufferedWriter(output.resolve('aliases.tsv'))
     Writer manifest = Files.newBufferedWriter(output.resolve('files.tsv'))) {
  Inventory.row(calls, 'file line column endLine endColumn owner caller callerLine kind receiver method dynamic safe spread nameLine nameColumn'.tokenize())
  Inventory.row(declarations, 'file line column endLine endColumn owner method parameters returnType static'.tokenize())
  Inventory.row(aliases, 'file line column owner caller callerLine variable expression'.tokenize())
  Inventory.row(manifest, ['file', 'includes', 'counts'])
  for (Path path : files.sort()) {
    String file = path.toString()
    try {
      String text = Files.readString(path)
      String cleaned = text.replaceAll(/(?m)^\h*#include\b[^\r\n]*/, '')
      int includes = (text =~ /(?m)^\h*#include\b/).count
      SourceUnit unit = SourceUnit.create(file, cleaned)
      unit.parse()
      unit.completePhase()
      unit.nextPhase()
      unit.convert()
      unit.errorCollector.failIfErrors()
      Inventory visitor = new Inventory(file: file, sourceUnit: unit, lines: text.readLines(),
                                        calls: calls, declarations: declarations, aliases: aliases)
      unit.AST.classes.each { ClassNode cls -> visitor.visitClass(cls) }
      Inventory.row(manifest, [file, includes, visitor.counts])
      totals.includes += includes
      visitor.counts.each { String key, Integer n -> totals[key] += n }
    } catch (Exception error) {
      throw new IllegalStateException("Inventory incomplete at ${file}", error)
    }
  }
}
// Convenience index only. A player, group, alias or implicit receiver can also be a child.
Files.newBufferedWriter(output.resolve('parent-child.tsv')).withCloseable { Writer index ->
  Files.newBufferedReader(output.resolve('calls.tsv')).withCloseable { Reader input ->
    input.eachLine { String line, int number ->
      String[] cells = line.split('\t', -1)
      if(number == 1 || cells[9] in ['parent', 'child', 'this.parent', 'this.child']) {
        index.write(line + '\n')
      }
    }
  }
}
println("Groovy ${GroovySystem.version}: ${files.size()} files, ${totals} in ${output}")
