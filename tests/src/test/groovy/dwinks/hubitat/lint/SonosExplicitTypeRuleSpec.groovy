// SPDX-License-Identifier: MIT
package dwinks.hubitat.lint

import dwinks.hubitat.lint.rules.SonosExplicitTypeRule
import spock.lang.Specification
import spock.lang.TempDir

class SonosExplicitTypeRuleSpec extends Specification {
  @TempDir File directory

  void 'only the keyword in the scoped production scripts is rejected'() {
    given:
    File script = new File(directory, filename)
    script.text = "// def is forbidden\nString label = 'def'\ndef count = 1\n"

    expect:
    new SonosExplicitTypeRule().check(HubitatScriptParser.parse(script))*.line == lines

    where:
    filename                         | lines
    'SonosAdvancedApp.groovy'          | [3]
    'SonosAdvancedDiscoveryApp.groovy' | [3]
    'SonosAdvancedFavoritesApp.groovy' | [3]
    'SonosAdvancedPlaylistsApp.groovy' | [3]
    'SonosAdvPlayer.groovy'            | [3]
    'SonosAdvGroup.groovy'             | [3]
    'SonosAdvSecondaries.groovy'       | [3]
    'SonosCloudApp.groovy'             | []
    'OtherApp.groovy'                  | []
  }
}
