// SPDX-License-Identifier: MIT
// Build release copies only. Keep the license and line numbers (including stack traces) intact.
import org.codehaus.groovy.antlr.parser.GroovyRecognizer
import groovyjarjarantlr.collections.AST

AST parseSource(String source) {
  GroovyRecognizer parser = GroovyRecognizer.make(new StringReader(source))
  parser.compilationUnit()
  return parser.getAST()
}

String compactSource(String source) {
  int end = source.indexOf('*/') + 2
  if(end < 2 || !source.substring(0, end).contains('MIT License')) {
    throw new IllegalArgumentException('Expected a leading MIT license')
  }
  // Only propose removal of whole comment lines. A lookalike inside a multiline
  // literal must never ship: compare the full Groovy 2.4 syntax trees before writing.
  String body = source.substring(end)
  String compact = source.substring(0, end) + body.replaceAll(
    /(?m)^[ \t]*(?:\/\/[^\r\n]*|\/\*(?s:.*?)\*\/)[ \t]*$/
  ) { String comment -> comment.replaceAll(/[^\r\n]/, '') }
  if(!parseSource(source).equalsList(parseSource(compact))) {
    throw new IllegalStateException('Comment removal changed the Groovy syntax tree')
  }
  return compact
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
