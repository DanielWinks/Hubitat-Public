import importlib.util
import unittest
from pathlib import Path


SCRIPT = Path(__file__).parents[1] / "scripts" / "update_hubitat_manifest.py"
SPEC = importlib.util.spec_from_file_location("update_hubitat_manifest", SCRIPT)
MANIFEST_SCRIPT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MANIFEST_SCRIPT)


class DefinitionFieldsTest(unittest.TestCase):
    def test_skips_definition_mention_in_documentation(self):
        source = """/**
 * definition() - Defines app metadata
 */
definition(
  name: 'Morning Announcement',
  namespace: 'dwinks',
  author: 'Daniel Winks'
)
"""
        self.assertEqual(
            MANIFEST_SCRIPT.definition_fields(source),
            ("Morning Announcement", "dwinks"),
        )

    def test_extracts_current_morning_announcement_definition(self):
        source = (SCRIPT.parents[1] / "Apps" / "MorningAnnouncement.groovy").read_text()
        self.assertEqual(
            MANIFEST_SCRIPT.definition_fields(source),
            ("Morning Announcement", "dwinks"),
        )


if __name__ == "__main__":
    unittest.main()
