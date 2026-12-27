# SPDX-License-Identifier: MIT
"""Exercise the release workflow's manifest step without touching the live manifest."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import textwrap
import unittest


ROOT = Path(__file__).resolve().parents[1]
MANIFEST = Path("PackageManifests/SonosAdvancedController/packageManifest.json")
WORKFLOW = ROOT / ".github/workflows/release-sonos-advanced.yml"


class SonosReleaseManifestTest(unittest.TestCase):
    def generate(self, manifest):
        script = WORKFLOW.read_text().split("cat > update_manifest.py << 'EOF'\n", 1)[1]
        script = textwrap.dedent(script.split("\n          EOF", 1)[0])
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / MANIFEST
            path.parent.mkdir(parents=True)
            path.write_text(json.dumps(manifest))
            (path.parents[2] / "release-notes.md").write_text("Test release")
            subprocess.run(
                [sys.executable, "-c", script, "1.2.3", "patch", "2026-12-27"],
                cwd=directory, check=True, capture_output=True, text=True,
            )
            return json.loads(path.read_text())

    def test_controller_and_player_straddle_hpm_category_boundary(self):
        manifest = json.loads((ROOT / MANIFEST).read_text())
        for section in ("apps", "drivers"):
            manifest[section].append({"id": f"future-{section}", "location": f"{section}.groovy"})
        generated = self.generate(manifest)
        controller = generated["apps"][-1]
        player = generated["drivers"][0]
        self.assertTrue(controller["primary"])
        self.assertEqual(controller["name"], "Sonos Advanced Controller")
        self.assertEqual(player["name"], "Sonos Advanced Player")
        for section, target in [("apps", controller), ("drivers", player)]:
            others = [item["id"] for item in manifest[section] if item["id"] != target["id"]]
            ids = [item["id"] for item in generated[section]]
            self.assertEqual([key for key in ids if key in others], others)
            self.assertEqual(len(ids), len(set(ids)))
            self.assertEqual(self.generate(generated)[section], generated[section])

    def test_missing_or_duplicate_boundary_component_stops_release(self):
        for section, name in [("apps", "Sonos Advanced Controller"), ("drivers", "Sonos Advanced Player")]:
            manifest = json.loads((ROOT / MANIFEST).read_text())
            target = next(item for item in manifest[section] if item["name"] == name)
            manifest[section].remove(target)
            with self.assertRaises(subprocess.CalledProcessError):
                self.generate(manifest)
            manifest[section].extend([target, target])
            with self.assertRaises(subprocess.CalledProcessError):
                self.generate(manifest)
