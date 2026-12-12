#!/usr/bin/env python3
"""
MIT License
Copyright 2026 Daniel Winks

Local tests for the CI Hubitat deployer (hubitat_deploy.py). Run from the
scripts directory:

    cd scripts && python3 -m unittest test_hubitat_deploy -v

No test contacts a hub: publishing is covered by --dry-run, which lists
targets without any network use.
"""

from __future__ import annotations

import tempfile
import unittest
from io import StringIO
from pathlib import Path
from unittest.mock import patch

import hubitat_deploy


def make_tree(files):
    """Create a temp dir holding the given repo-relative files (as text)."""
    tmp = tempfile.TemporaryDirectory()
    root = Path(tmp.name)
    for relpath in files:
        path = root / relpath
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("// test fixture\n", encoding="utf-8")
    tmp.root = root  # keep the path handy on the handle
    return tmp


class NormalizeHubHostTests(unittest.TestCase):
    def test_plain_host_kept(self):
        self.assertEqual(hubitat_deploy.normalize_hub_host("192.168.1.3"), "192.168.1.3")

    def test_scheme_and_slash_stripped(self):
        self.assertEqual(
            hubitat_deploy.normalize_hub_host("http://hubitat-c8.local/"),
            "hubitat-c8.local",
        )
        self.assertEqual(
            hubitat_deploy.normalize_hub_host("  https://192.168.1.4  "),
            "192.168.1.4",
        )

    def test_empty_values(self):
        self.assertEqual(hubitat_deploy.normalize_hub_host(""), "")
        self.assertEqual(hubitat_deploy.normalize_hub_host(None), "")
        self.assertEqual(hubitat_deploy.normalize_hub_host("   "), "")


class ResolveHubHostTests(unittest.TestCase):
    def test_flag_wins_over_env(self):
        with patch.dict("os.environ", {"HUBITAT_HOST": "192.168.1.9"}):
            self.assertEqual(
                hubitat_deploy.resolve_hub_host("192.168.1.4"), "192.168.1.4"
            )

    def test_env_used_when_flag_empty(self):
        with patch.dict("os.environ", {"HUBITAT_HOST": "http://192.168.1.9/"}):
            self.assertEqual(hubitat_deploy.resolve_hub_host(""), "192.168.1.9")

    def test_default_used_when_nothing_set(self):
        with patch.dict("os.environ", {"HUBITAT_HOST": ""}):
            self.assertEqual(
                hubitat_deploy.resolve_hub_host(""),
                hubitat_deploy.DEFAULT_HUB_HOST,
            )


class CodeTypeForPathTests(unittest.TestCase):
    def test_apps_and_drivers(self):
        self.assertEqual(
            hubitat_deploy.code_type_for_path("Apps/Foo.groovy"), "app"
        )
        self.assertEqual(
            hubitat_deploy.code_type_for_path("Drivers/HTTP/Bar.groovy"), "driver"
        )

    def test_rejected_paths(self):
        self.assertIsNone(hubitat_deploy.code_type_for_path("Libraries/Foo.groovy"))
        self.assertIsNone(hubitat_deploy.code_type_for_path("Apps/notes.md"))
        self.assertIsNone(hubitat_deploy.code_type_for_path("README.md"))
        self.assertIsNone(hubitat_deploy.code_type_for_path(""))
        self.assertIsNone(hubitat_deploy.code_type_for_path(None))

    def test_separators_and_prefixes(self):
        self.assertEqual(
            hubitat_deploy.code_type_for_path("Drivers\\HTTP\\Bar.groovy"), "driver"
        )
        self.assertEqual(
            hubitat_deploy.code_type_for_path("./Apps/Foo.groovy"), "app"
        )


class CollectTargetsTests(unittest.TestCase):
    def test_mixed_list_filters_and_orders(self):
        tmp = make_tree(["Apps/Foo.groovy", "Drivers/Bar.groovy"])
        try:
            targets, skipped = hubitat_deploy.collect_targets(
                tmp.root,
                [
                    "Apps/Foo.groovy",
                    "Libraries/Util.groovy",
                    "Drivers/Bar.groovy",
                    "Apps/Foo.groovy",  # duplicate
                    "Apps/Deleted.groovy",  # missing from checkout
                    "README.md",
                ],
            )
        finally:
            tmp.cleanup()
        # Drivers first, then apps; duplicates removed.
        self.assertEqual(
            targets,
            [("Drivers/Bar.groovy", "driver"), ("Apps/Foo.groovy", "app")],
        )
        self.assertEqual(
            sorted(relpath for relpath, _ in skipped),
            ["Apps/Deleted.groovy", "Libraries/Util.groovy", "README.md"],
        )

    def test_empty_and_none_input(self):
        tmp = make_tree([])
        try:
            self.assertEqual(hubitat_deploy.collect_targets(tmp.root, [])[0], [])
            self.assertEqual(hubitat_deploy.collect_targets(tmp.root, None)[0], [])
        finally:
            tmp.cleanup()


class IterAllDeployablesTests(unittest.TestCase):
    def test_finds_all_groovy_drivers_first(self):
        tmp = make_tree(
            [
                "Apps/B.groovy",
                "Apps/A.groovy",
                "Drivers/Z/Deep.groovy",
                "Drivers/C.groovy",
                "Libraries/Skip.groovy",
                "Apps/notes.md",
            ]
        )
        try:
            found = hubitat_deploy.iter_all_deployables(tmp.root)
        finally:
            tmp.cleanup()
        self.assertEqual(
            found,
            [
                ("Drivers/C.groovy", "driver"),
                ("Drivers/Z/Deep.groovy", "driver"),
                ("Apps/A.groovy", "app"),
                ("Apps/B.groovy", "app"),
            ],
        )


class ReadFilesFromTests(unittest.TestCase):
    def test_reads_list_skipping_blanks(self):
        with tempfile.NamedTemporaryFile(
            "w", suffix=".txt", delete=False, encoding="utf-8"
        ) as handle:
            handle.write("Apps/Foo.groovy\n\n  \nDrivers/Bar.groovy\n")
            path = handle.name
        self.assertEqual(
            hubitat_deploy.read_files_from(path),
            ["Apps/Foo.groovy", "Drivers/Bar.groovy"],
        )
        Path(path).unlink()

    def test_missing_file_returns_none(self):
        with patch("sys.stdout", StringIO()):
            self.assertIsNone(hubitat_deploy.read_files_from("/nonexistent/list.txt"))


class ArgParsingTests(unittest.TestCase):
    def test_sources_are_mutually_exclusive(self):
        with patch("sys.stderr", StringIO()):
            with self.assertRaises(SystemExit):
                hubitat_deploy.parse_args(["--files", "A.groovy", "--all"])

    def test_one_source_required(self):
        with patch("sys.stderr", StringIO()):
            with self.assertRaises(SystemExit):
                hubitat_deploy.parse_args([])


class MainDryRunTests(unittest.TestCase):
    def test_dry_run_lists_targets_without_network(self):
        with patch.object(hubitat_deploy.hub, "fetch_hub_code_list") as fetched:
            with patch("sys.stdout", StringIO()) as out:
                code = hubitat_deploy.main(
                    [
                        "--hub",
                        "192.0.2.1",  # TEST-NET-1: must never be contacted
                        "--files",
                        "Apps/MorningAnnouncement.groovy",
                        "Drivers/HeltecBLEPhonePresence.groovy",
                        "--dry-run",
                    ]
                )
        fetched.assert_not_called()
        self.assertEqual(code, 0)
        self.assertIn("WOULD PUBLISH [driver]", out.getvalue())
        self.assertIn("WOULD PUBLISH [app]", out.getvalue())

    def test_no_targets_exits_zero(self):
        with patch("sys.stdout", StringIO()) as out:
            code = hubitat_deploy.main(["--files", "README.md", "--dry-run"])
        self.assertEqual(code, 0)
        self.assertIn("Nothing to deploy.", out.getvalue())


if __name__ == "__main__":
    unittest.main()
