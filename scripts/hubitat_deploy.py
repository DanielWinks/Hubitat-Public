#!/usr/bin/env python3
"""
MIT License
Copyright 2026 Daniel Winks

CI deployer: publish a given set of Hubitat apps/drivers to one hub.

Unlike scripts/hubitat_publish.py (fixed Sonos Advanced file list, fixed C-7
host, retry log), this script deploys whatever file list the caller passes --
typically the Apps/Drivers files changed in a push -- to the hub named by
--hub / HUBITAT_HOST. The hub HTTP protocol (list, match by name+namespace,
update-or-create) is reused from hubitat_publish.py, so both stay in sync.

Usage:
    python3 scripts/hubitat_deploy.py --files Apps/Foo.groovy Drivers/Bar.groovy
    python3 scripts/hubitat_deploy.py --files-from changed-files.txt
    python3 scripts/hubitat_deploy.py --all
    HUBITAT_HOST=192.168.1.3 python3 scripts/hubitat_deploy.py --files ...

Exit code is 0 only when every attempted file published successfully.
--dry-run lists what would be published without touching the hub.
"""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import hubitat_publish as hub

# C-7 test hub. Overridden by --hub, then HUBITAT_HOST.
DEFAULT_HUB_HOST = "192.168.1.3"

# Deployable roots: repo-relative directory -> Hubitat code type.
DEPLOYABLE_ROOTS = {
    "Apps": "app",
    "Drivers": "driver",
}


def normalize_hub_host(raw):
    """Normalize a hub host value: strip scheme, whitespace, trailing slash.

    Returns "" when nothing usable was given, so the caller can fall back
    to the next host source (flag -> env -> default).
    """
    if not raw:
        return ""
    text = str(raw).strip()
    for scheme in ("https://", "http://"):
        if text.lower().startswith(scheme):
            text = text[len(scheme):]
            break
    return text.strip().rstrip("/")


def resolve_hub_host(flag_value):
    """Resolve the hub host: --hub flag, HUBITAT_HOST env, then default."""
    return (
        normalize_hub_host(flag_value)
        or normalize_hub_host(os.environ.get("HUBITAT_HOST"))
        or DEFAULT_HUB_HOST
    )


def code_type_for_path(relpath):
    """Classify a repo-relative path: 'app', 'driver', or None.

    Only .groovy files under Apps/ or Drivers/ (subdirectories included)
    are deployable.
    Libraries/ files are #included into legacy packages at install time,
    not published as standalone hub code, so they are skipped (as is
    anything else outside the two deployable roots).
    """
    if not relpath:
        return None
    normalized = str(relpath).replace("\\", "/").strip().lstrip("./")
    if not normalized.lower().endswith(".groovy"):
        return None
    top = normalized.split("/", 1)[0]
    return DEPLOYABLE_ROOTS.get(top)


def iter_all_deployables(root):
    """Return every deployable (relpath, code_type), drivers first, sorted."""
    found = []
    for top, code_type in DEPLOYABLE_ROOTS.items():
        base = Path(root) / top
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*.groovy")):
            if path.is_file():
                found.append((path.relative_to(root).as_posix(), code_type))
    # Drivers before apps (matches the prod publisher's convention); the hub
    # compiles each file standalone, so this order is convention, not need.
    found.sort(key=lambda item: (0 if item[1] == "driver" else 1, item[0]))
    return found


def collect_targets(root, relpaths):
    """Filter a raw file list down to deployable targets.

    Returns (targets, skipped) where targets is [(relpath, code_type)] with
    duplicates removed (drivers first, then alphabetical) and skipped is
    [(relpath, reason)]. Missing files (e.g. deleted in the push) are
    skipped with a note: the hub keeps its copy until removed by hand.
    """
    seen = set()
    targets = []
    skipped = []
    for raw in relpaths or []:
        relpath = str(raw).replace("\\", "/").strip().lstrip("./")
        if not relpath or relpath in seen:
            continue
        seen.add(relpath)
        code_type = code_type_for_path(relpath)
        if code_type is None:
            skipped.append((relpath, "not an Apps/Drivers .groovy file"))
            continue
        if not (Path(root) / relpath).is_file():
            skipped.append((relpath, "not in checkout (deleted?); hub copy kept"))
            continue
        targets.append((relpath, code_type))
    targets.sort(key=lambda item: (0 if item[1] == "driver" else 1, item[0]))
    return targets, skipped


def read_files_from(path):
    """Read a newline-separated file list (e.g. from git diff)."""
    try:
        text = Path(path).read_text(encoding="utf-8")
    except (IOError, OSError) as exc:
        print(f"ERROR: cannot read --files-from {path}: {exc}")
        return None
    return [line.strip() for line in text.splitlines() if line.strip()]


def parse_args(argv=None):
    """Parse CLI arguments."""
    parser = argparse.ArgumentParser(
        description="Deploy Hubitat apps/drivers to one hub."
    )
    parser.add_argument(
        "--hub",
        default="",
        help="Hub host (default: HUBITAT_HOST env, else %s)" % DEFAULT_HUB_HOST,
    )
    sources = parser.add_mutually_exclusive_group(required=True)
    sources.add_argument(
        "--files",
        nargs="*",
        default=None,
        help="Repo-relative .groovy files to publish",
    )
    sources.add_argument(
        "--files-from",
        default=None,
        help="File holding a newline-separated list of repo-relative paths",
    )
    sources.add_argument(
        "--all",
        action="store_true",
        help="Publish every Apps/Drivers .groovy file in the checkout",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="List targets without contacting the hub",
    )
    return parser.parse_args(argv)


def main(argv=None):
    """Entry point: resolve targets, publish each, report, exit accordingly."""
    args = parse_args(argv)
    root = Path(__file__).resolve().parent.parent
    host = resolve_hub_host(args.hub)

    if args.all:
        targets = iter_all_deployables(root)
        skipped = []
        mode_line = "full publish of every app/driver"
    else:
        if args.files_from is not None:
            raw = read_files_from(args.files_from)
            if raw is None:
                return 2
        else:
            raw = list(args.files or [])
        targets, skipped = collect_targets(root, raw)
        mode_line = "changed-files publish"

    print(f"Hubitat deploy -> {host} ({mode_line}).")
    for relpath, reason in skipped:
        print(f"  SKIP: {relpath} — {reason}")
    if not targets:
        print("Nothing to deploy.")
        return 0
    print(f"Targets: {len(targets)} file(s)")
    print()

    if args.dry_run:
        for relpath, code_type in targets:
            print(f"  WOULD PUBLISH [{code_type}] {relpath}")
        print()
        print(f"Dry run: {len(targets)} file(s) would be published to {host}.")
        return 0

    hub_lists = {}
    for code_type in ("app", "driver"):
        hub_lists[code_type] = hub.fetch_hub_code_list(host, code_type)
        count = len(hub_lists[code_type])
        suffix = "" if count else " — NOT FETCHED (will try create; may duplicate)"
        print(f"Hub list for {code_type}s: {count} code file(s){suffix}")
    print()

    successes, failures = [], []
    total = len(targets)
    for i, (relpath, code_type) in enumerate(targets, 1):
        print(f"[{i}/{total}] Publishing {relpath} ...", flush=True)
        result = hub.publish_one(host, code_type, root / relpath, hub_lists)
        for line in result["message"].split("\n"):
            print(f"    {line}" if line else "")
        (successes if result["ok"] else failures).append(relpath)
        print(flush=True)

    print(f"Summary: {len(successes)}/{total} published, {len(failures)} failed")
    for relpath in failures:
        print(f"  FAILED: {relpath}")
    return 0 if not failures else 1


if __name__ == "__main__":
    sys.exit(main())
