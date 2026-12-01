// SPDX-License-Identifier: MIT
package dwinks.hubitat.lint.rules

import dwinks.hubitat.lint.ParseResult
import dwinks.hubitat.lint.Severity
import dwinks.hubitat.lint.Violation
import groovy.transform.CompileStatic
import groovyjarjarantlr4.v4.runtime.CharStreams
import groovyjarjarantlr4.v4.runtime.Token
import org.apache.groovy.parser.antlr4.GroovyLexer

@CompileStatic
class SonosExplicitTypeRule implements Rule {
  String getName() { return 'SonosExplicitType' }

  List<Violation> check(ParseResult parsed) {
    List<Violation> violations = []
    if(!parsed.parseSuccessful || !(new File(parsed.filePath).name ==~ /Sonos(?:Advanced\w*App|Adv[A-Z]\w*)\.groovy/)) {
      return violations
    }
    GroovyLexer lexer = new GroovyLexer(CharStreams.fromString(parsed.preprocessed.source))
    for(Token token = lexer.nextToken(); token.type != Token.EOF; token = lexer.nextToken()) {
      if(token.type == GroovyLexer.DEF) {
        violations.add(new Violation(parsed.filePath, token.line, token.charPositionInLine + 1, name,
            Severity.ERROR, 'Use an explicit type instead of def.'))
      }
    }
    return violations
  }
}
