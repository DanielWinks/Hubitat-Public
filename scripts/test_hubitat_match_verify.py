#!/usr/bin/env python3
"""
MIT License
Copyright 2026 Daniel Winks

Local tests for hub-code download and match verification
(hubitat_publish.py). Run from the scripts directory:

    cd scripts && python3 -m unittest test_hubitat_match_verify -v

No test contacts a hub: fetch_hub_code is driven through a mocked _open,
and publish_one through a mocked fetch/update pair.
"""

from __future__ import annotations

import inspect
import json
import py_compile
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import hubitat_publish
import hubitat_publish_prod

LOCAL_APP = """definition(
  name: 'Morning Announcement',
  namespace: 'dwinks',
  author: 'Daniel Winks',
  description: 'Generate personalized morning announcements (weather, alerts, calendar)',
  category: 'Utility',
  importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Apps/MorningAnnouncement.groovy'
)

preferences {
  page(name: 'mainPage')
}

def appButtonHandler() {
  app(name: 'child', appName: 'Child App', namespace: 'other', title: 'Decoy', description: 'Decoy description')
}
"""

# Same file, older hub revision: description edited since, author requoted.
HUB_APP_OLDER = """definition(
  name: 'Morning Announcement',
  namespace: 'dwinks',
  author: "Daniel Winks",
  description: 'Generate morning announcements',
  importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Apps/MorningAnnouncement.groovy'
)
"""

# Same content, different namespace: a legitimate rename, not a mismatch.
HUB_APP_RENAMED = """definition(
  name: 'Morning Announcement',
  namespace: 'stranger',
  author: 'Daniel Winks',
  description: 'Generate personalized morning announcements (weather, alerts, calendar)',
  importUrl: 'https://raw.githubusercontent.com/DanielWinks/Hubitat-Public/main/Apps/MorningAnnouncement.groovy'
)
"""

# Same name, otherwise unrelated: must refuse a name-only overwrite.
HUB_APP_OTHER = """definition(
  name: 'Morning Announcement',
  namespace: 'stranger',
  author: 'Someone Else',
  description: 'Something entirely different'
)
"""

LOCAL_DRIVER = """metadata {
  definition(
    name: 'Heltec BLE Phone Presence',
    namespace: 'dwinks',
    author: 'Daniel Winks',
    description: 'Presence child device for a BLE phone.',
    importUrl: 'https://example.com/Drivers/HeltecBLEPhonePresence.groovy'
  ) {
    capability 'PresenceSensor'
    // capability 'Switch' was removed in v2
    attribute 'phoneId', 'STRING'
    attribute 'rssi', 'NUMBER'
    /* command 'ghost' is retired */
    command 'refresh'
    command "setThreshold", [[name: 'level', type: 'NUMBER']]
  }
}
"""

HUB_DRIVER_OVERLAP = """metadata {
  definition(
    name: 'Heltec BLE Phone Presence',
    namespace: 'dwinks',
    author: 'Daniel Winks',
    description: 'Presence child device for a BLE phone.',
    importUrl: 'https://example.com/Drivers/HeltecBLEPhonePresence.groovy'
  ) {
    capability 'PresenceSensor'
    capability 'Battery'
    attribute 'phoneId', 'STRING'
    command 'refresh'
  }
}
"""

HUB_DRIVER_OTHER = """metadata {
  definition(
    name: 'Heltec BLE Phone Presence',
    namespace: 'stranger',
    author: 'Someone Else',
    description: 'Z-Wave switch driver'
  ) {
    capability 'SwitchLevel'
    attribute 'level', 'NUMBER'
    command 'setLevel'
  }
}
"""


class DefinitionBlockTests(unittest.TestCase):
    def test_app_block_bounded_before_preferences(self):
        block = hubitat_publish.definition_block(LOCAL_APP)
        self.assertIn("importUrl", block)
        self.assertNotIn("Decoy", block)

    def test_parens_in_description_do_not_end_block(self):
        block = hubitat_publish.definition_block(LOCAL_APP)
        self.assertIn("(weather, alerts, calendar)", block)
        # Fields after the parens are still inside the block.
        self.assertIn("importUrl", block)

    def test_driver_block_ends_before_closure(self):
        block = hubitat_publish.definition_block(LOCAL_DRIVER)
        self.assertIn("Heltec BLE Phone Presence", block)
        self.assertNotIn("PresenceSensor", block)
        # The command's named-arg name: must not leak into scalars.
        self.assertNotIn("setThreshold", block)

    def test_missing_definition_is_fail_safe(self):
        self.assertEqual(hubitat_publish.definition_block("no definition here"), "")
        self.assertEqual(hubitat_publish.definition_block(""), "")
        self.assertEqual(hubitat_publish.definition_block(None), "")


class ExtractScalarsTests(unittest.TestCase):
    def test_app_scalars(self):
        fields = hubitat_publish.extract_definition_scalars(LOCAL_APP)
        self.assertEqual(fields["name"], "Morning Announcement")
        self.assertEqual(fields["namespace"], "dwinks")
        self.assertEqual(fields["author"], "Daniel Winks")
        self.assertTrue(fields["description"].startswith("Generate personalized"))
        self.assertTrue(fields["importUrl"].endswith("MorningAnnouncement.groovy"))
        self.assertNotIn("title", fields)

    def test_quote_style_does_not_matter(self):
        fields = hubitat_publish.extract_definition_scalars(HUB_APP_OLDER)
        self.assertEqual(fields["author"], "Daniel Winks")

    def test_driver_scalars(self):
        fields = hubitat_publish.extract_definition_scalars(LOCAL_DRIVER)
        self.assertEqual(fields["name"], "Heltec BLE Phone Presence")
        self.assertEqual(fields["namespace"], "dwinks")


class MetadataSetsTests(unittest.TestCase):
    def test_driver_sets(self):
        sets = hubitat_publish.extract_metadata_sets(LOCAL_DRIVER)
        self.assertEqual(sets["capabilities"], {"PresenceSensor"})
        self.assertEqual(sets["attributes"], {"phoneId", "rssi"})
        self.assertEqual(sets["commands"], {"refresh", "setThreshold"})

    def test_commented_entries_ignored(self):
        sets = hubitat_publish.extract_metadata_sets(LOCAL_DRIVER)
        self.assertNotIn("Switch", sets["capabilities"])
        self.assertNotIn("ghost", sets["commands"])

    def test_url_strings_survive_comment_stripping(self):
        stripped = hubitat_publish._strip_groovy_comments(LOCAL_DRIVER)
        self.assertIn("https://example.com/Drivers/HeltecBLEPhonePresence.groovy", stripped)

    def test_apps_have_empty_sets(self):
        sets = hubitat_publish.extract_metadata_sets(LOCAL_APP)
        self.assertEqual(sets, {"capabilities": set(), "attributes": set(), "commands": set()})

    def test_none_is_safe(self):
        sets = hubitat_publish.extract_metadata_sets(None)
        self.assertEqual(sets["capabilities"], set())


class CompareSourcesTests(unittest.TestCase):
    def test_older_revision_agrees_with_one_warning(self):
        result = hubitat_publish.compare_sources(LOCAL_APP, HUB_APP_OLDER)
        self.assertEqual(len(result["agreements"]), 2)  # author, importUrl
        self.assertEqual(len(result["disagreements"]), 1)  # description
        self.assertIn("description differs", result["disagreements"][0])
        self.assertEqual(result["notes"], [])

    def test_unrelated_file_disagrees_only(self):
        result = hubitat_publish.compare_sources(LOCAL_APP, HUB_APP_OTHER)
        self.assertEqual(result["agreements"], [])
        kinds = " ".join(result["disagreements"])
        self.assertIn("author differs", kinds)
        self.assertIn("description differs", kinds)
        self.assertNotIn("importUrl", kinds)  # missing on hub: neutral

    def test_overlapping_driver_agrees_everywhere(self):
        result = hubitat_publish.compare_sources(LOCAL_DRIVER, HUB_DRIVER_OVERLAP)
        self.assertEqual(len(result["agreements"]), 6)
        self.assertEqual(result["disagreements"], [])

    def test_disjoint_driver_disagrees_everywhere(self):
        result = hubitat_publish.compare_sources(LOCAL_DRIVER, HUB_DRIVER_OTHER)
        self.assertEqual(result["agreements"], [])
        self.assertEqual(len(result["disagreements"]), 5)  # author, desc, caps, attrs, cmds

    def test_unreadable_hub_copy_is_noted(self):
        result = hubitat_publish.compare_sources(LOCAL_APP, "")
        self.assertEqual(result["agreements"], [])
        self.assertEqual(result["disagreements"], [])
        self.assertEqual(len(result["notes"]), 1)

    def test_long_values_truncated_in_messages(self):
        result = hubitat_publish.compare_sources(LOCAL_APP, HUB_APP_OLDER)
        line = result["disagreements"][0]
        self.assertIn("...", line)
        self.assertLess(len(line), 200)


class MatchVerdictTests(unittest.TestCase):
    def test_exact_match_proceeds_with_warnings(self):
        entry = {"id": 3, "name": "Morning Announcement", "namespace": "dwinks"}
        proceed, lines = hubitat_publish.match_verdict("exact", entry, LOCAL_APP, HUB_APP_OLDER)
        self.assertTrue(proceed)
        text = "\n".join(lines)
        self.assertIn("verified: author matches", text)
        self.assertIn("WARNING: description differs", text)

    def test_exact_match_reports_declaration_conflict(self):
        stale = HUB_APP_OLDER.replace("name: 'Morning Announcement'", "name: 'Renamed App'")
        entry = {"id": 3, "name": "Morning Announcement", "namespace": "dwinks"}
        proceed, lines = hubitat_publish.match_verdict("exact", entry, LOCAL_APP, stale)
        self.assertTrue(proceed)
        self.assertTrue(any("declares name" in line for line in lines))

    def test_name_only_rename_proceeds(self):
        entry = {"id": 9, "name": "Morning Announcement", "namespace": "stranger"}
        proceed, lines = hubitat_publish.match_verdict("name-only", entry, LOCAL_APP, HUB_APP_RENAMED)
        self.assertTrue(proceed)
        self.assertTrue(lines[0].startswith("name-only match checked: 3 agreement(s)"))

    def test_name_only_unrelated_file_refused(self):
        entry = {"id": 9, "name": "Morning Announcement", "namespace": "stranger"}
        proceed, lines = hubitat_publish.match_verdict("name-only", entry, LOCAL_APP, HUB_APP_OTHER)
        self.assertFalse(proceed)
        self.assertTrue(lines[0].startswith("MISMATCH:"))
        self.assertIn("ID 9 left untouched", lines[0])

    def test_name_only_declaration_conflict_without_agreement_refused(self):
        hub = (
            "definition(\n"
            "  name: 'Something Else',\n"
            "  namespace: 'stranger',\n"
            "  author: 'Nobody'\n"
            ")\n"
        )
        entry = {"id": 9, "name": "Morning Announcement", "namespace": "stranger"}
        proceed, lines = hubitat_publish.match_verdict("name-only", entry, LOCAL_APP, hub)
        self.assertFalse(proceed)
        self.assertTrue(any("declares name" in line for line in lines))

    def test_missing_hub_copy_proceeds_unverified(self):
        entry = {"id": 3, "name": "Morning Announcement", "namespace": "dwinks"}
        for missing in (None, ""):
            proceed, lines = hubitat_publish.match_verdict("exact", entry, LOCAL_APP, missing)
            self.assertTrue(proceed)
            self.assertIn("unverified", lines[0])


class FetchHubCodeTests(unittest.TestCase):
    def test_success_returns_version_and_source(self):
        body = json.dumps({"id": "7", "version": 3, "source": LOCAL_APP})
        with patch.object(hubitat_publish, "_open", return_value=(200, body, "u", {})):
            fetched = hubitat_publish.fetch_hub_code("h", "app", 7)
        self.assertEqual(fetched, {"version": 3, "source": LOCAL_APP})

    def test_missing_source_yields_none(self):
        body = json.dumps({"id": 7, "version": 3})
        with patch.object(hubitat_publish, "_open", return_value=(200, body, "u", {})):
            fetched = hubitat_publish.fetch_hub_code("h", "app", 7)
        self.assertEqual(fetched, {"version": 3, "source": None})

    def test_id_mismatch_yields_nones(self):
        body = json.dumps({"id": 8, "version": 3, "source": LOCAL_APP})
        with patch.object(hubitat_publish, "_open", return_value=(200, body, "u", {})):
            fetched = hubitat_publish.fetch_hub_code("h", "app", 7)
        self.assertEqual(fetched, {"version": None, "source": None})

    def test_non_200_and_bad_json_yield_nones(self):
        with patch.object(hubitat_publish, "_open", return_value=(500, "err", "u", {})):
            self.assertEqual(
                hubitat_publish.fetch_hub_code("h", "app", 7),
                {"version": None, "source": None},
            )
        with patch.object(hubitat_publish, "_open", return_value=(200, "<html>", "u", {})):
            self.assertEqual(
                hubitat_publish.fetch_hub_code("h", "app", 7),
                {"version": None, "source": None},
            )

    def test_version_wrapper_and_error_passthrough(self):
        body = json.dumps({"id": 7, "version": 5, "source": LOCAL_APP})
        with patch.object(hubitat_publish, "_open", return_value=(200, body, "u", {})):
            self.assertEqual(hubitat_publish.get_hub_version("h", "app", 7), 5)
        with patch.object(
            hubitat_publish, "_open", side_effect=hubitat_publish.HubTimeoutError("t")
        ):
            with self.assertRaises(hubitat_publish.HubTimeoutError):
                hubitat_publish.fetch_hub_code("h", "app", 7)


class PublishOneMismatchTests(unittest.TestCase):
    def _write_local(self, directory, source):
        path = Path(directory) / "HeltecBLEPhonePresence.groovy"
        path.write_text(source, encoding="utf-8")
        return path

    def test_name_only_mismatch_leaves_hub_untouched(self):
        hub_lists = {
            "driver": [{"id": 12, "name": "Heltec BLE Phone Presence", "namespace": "stranger"}],
            "app": [],
        }
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write_local(tmp, LOCAL_DRIVER)
            with patch.object(
                hubitat_publish, "fetch_hub_code", return_value={"version": 2, "source": HUB_DRIVER_OTHER}
            ):
                with patch.object(hubitat_publish, "update_existing_code") as updated:
                    result = hubitat_publish.publish_one("h", "driver", path, hub_lists)
        updated.assert_not_called()
        self.assertFalse(result["ok"])
        self.assertEqual(result["kind"], "mismatch")
        self.assertIn("MISMATCH", result["message"].splitlines()[0])

    def test_exact_match_updates_and_reports_verdict(self):
        hub_lists = {
            "driver": [{"id": 12, "name": "Heltec BLE Phone Presence", "namespace": "dwinks"}],
            "app": [],
        }
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write_local(tmp, LOCAL_DRIVER)
            with patch.object(
                hubitat_publish, "fetch_hub_code", return_value={"version": 2, "source": HUB_DRIVER_OVERLAP}
            ):
                with patch.object(
                    hubitat_publish, "update_existing_code", return_value=3
                ) as updated:
                    result = hubitat_publish.publish_one("h", "driver", path, hub_lists)
        updated.assert_called_once()
        args = updated.call_args[0]
        self.assertEqual(args[:4], ("h", "driver", 12, 2))
        self.assertTrue(result["ok"])
        self.assertTrue(result["message"].splitlines()[0].startswith("OK:"))
        self.assertIn("verified:", result["message"])


class TwinSyncTests(unittest.TestCase):
    SYNCED = (
        "fetch_hub_code",
        "get_hub_version",
        "_consume_string",
        "_skip_comment",
        "_strip_groovy_comments",
        "definition_block",
        "extract_definition_scalars",
        "extract_metadata_sets",
        "_short",
        "_join_names",
        "compare_sources",
        "match_verdict",
        "publish_one",
    )

    def test_verification_logic_identical_in_both_publishers(self):
        for name in self.SYNCED:
            with self.subTest(function=name):
                self.assertEqual(
                    inspect.getsource(getattr(hubitat_publish, name)),
                    inspect.getsource(getattr(hubitat_publish_prod, name)),
                )


class SelectTargetsTests(unittest.TestCase):
    def test_new_file_forces_a_full_push_even_after_a_failure(self):
        for module in (hubitat_publish, hubitat_publish_prod):
            with self.subTest(script=module.__name__):
                files = [r for r, _ in module.SAC_FILES]
                statuses = {r: "success" for r in files}
                statuses[files[0]] = "failed"
                self.assertEqual([files[0]], [r for r, _ in module.select_targets(statuses)[0]])
                del statuses[files[-1]]
                self.assertEqual(files, [r for r, _ in module.select_targets(statuses)[0]])


class PublisherScriptsCompileTests(unittest.TestCase):
    SCRIPTS = ("hubitat_publish.py", "hubitat_publish_prod.py", "hubitat_deploy.py")

    def test_all_publisher_scripts_compile(self):
        root = Path(__file__).resolve().parent
        for name in self.SCRIPTS:
            with self.subTest(script=name):
                py_compile.compile(str(root / name), doraise=True)


if __name__ == "__main__":
    unittest.main()
