#!/usr/bin/env python3
"""Update hubitat-openchamber.json from staged Hubitat Apps/Drivers definitions."""

from __future__ import annotations

import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path

MANIFEST = "hubitat-openchamber.json"
ROOTS = ("Apps/", "Drivers/")
FIELD_PATTERN = re.compile(r"""\b(name|namespace)\s*:\s*(['"])((?:\\.|[^\\])*?)\2""", re.DOTALL)


def git(*args: str, check: bool = True) -> subprocess.CompletedProcess[bytes]:
    return subprocess.run(
        ["git", *args],
        check=check,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )


def staged_paths() -> list[tuple[str, str]]:
    result = git("diff", "--cached", "--no-renames", "--name-status", "-z", "--")
    fields = result.stdout.decode("utf-8", "surrogateescape").split("\0")
    changes: list[tuple[str, str]] = []
    index = 0
    while index < len(fields) and fields[index]:
        status = fields[index]
        index += 1
        if index >= len(fields):
            break
        path = fields[index]
        index += 1
        if path.startswith(ROOTS) and path.lower().endswith(".groovy"):
            changes.append((status, path))
    return changes


def staged_source(path: str) -> str:
    result = git("show", f":{path}")
    return result.stdout.decode("utf-8", "replace")


def unescape_groovy_string(value: str) -> str:
    return re.sub(r"""\\(['"\\])""", r"\1", value).strip()


def definition_fields(source: str) -> tuple[str, str] | None:
    position = 0
    while start := re.search(r"\bdefinition\s*\(", source[position:]):
        match_start = position + start.start()
        opening = source.find("(", match_start)
        depth = 1
        quote = ""
        escaped = False
        end = opening + 1
        while end < len(source) and depth:
            char = source[end]
            if quote:
                if escaped:
                    escaped = False
                elif char == "\\":
                    escaped = True
                elif char == quote:
                    quote = ""
            elif char in ("'", '"'):
                quote = char
            elif char == "(":
                depth += 1
            elif char == ")":
                depth -= 1
            end += 1

        if depth:
            return None
        fields = {
            key: unescape_groovy_string(value)
            for key, _, value in FIELD_PATTERN.findall(source[opening + 1 : end - 1])
        }
        name, namespace = fields.get("name", ""), fields.get("namespace", "")
        if name and namespace:
            return name, namespace
        # Comments and documentation commonly mention definition(); keep looking
        # for the actual Hubitat metadata block instead of treating that mention
        # as the definition.
        position = end
    return None


def generated_key(kind: str, path: str) -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", path.lower()).strip("-")[:48].strip("-")
    suffix = hashlib.sha256(path.encode("utf-8")).hexdigest()[:8]
    return f"{kind}-{slug}-{suffix}"


def main() -> int:
    changes = staged_paths()
    if not changes:
        return 0

    # Avoid overwriting a separately edited, unstaged manifest.
    dirty = git("diff", "--quiet", "--", MANIFEST, check=False)
    if dirty.returncode != 0:
        print(
            f"{MANIFEST} has unstaged edits. Stage or stash those edits before committing "
            "Hubitat source files.",
            file=sys.stderr,
        )
        return 1

    try:
        manifest_bytes = git("show", f":{MANIFEST}").stdout
        manifest = json.loads(manifest_bytes)
    except (subprocess.CalledProcessError, json.JSONDecodeError) as error:
        print(f"Could not read staged {MANIFEST}: {error}", file=sys.stderr)
        return 1

    if manifest.get("version") != 1 or not isinstance(manifest.get("artifacts"), list):
        print(f"{MANIFEST} must have version 1 and an artifacts array.", file=sys.stderr)
        return 1

    entries = manifest["artifacts"]
    by_path = {entry.get("path"): entry for entry in entries if isinstance(entry, dict)}
    changed = False
    additions: list[dict[str, str]] = []

    for status, path in changes:
        if status == "D":
            if path in by_path:
                entries.remove(by_path.pop(path))
                changed = True
            continue

        fields = definition_fields(staged_source(path))
        if fields is None:
            # Ignore Groovy helpers or incomplete files that are not Hubitat code definitions.
            continue

        kind = "app" if path.startswith("Apps/") else "driver"
        name, namespace = fields
        entry = by_path.get(path)
        if entry:
            if entry.get("kind") != kind or entry.get("name") != name or entry.get("namespace") != namespace:
                entry.update(kind=kind, name=name, namespace=namespace)
                changed = True
        else:
            additions.append({
                "key": generated_key(kind, path),
                "kind": kind,
                "path": path,
                "namespace": namespace,
                "name": name,
            })

    if additions:
        entries.extend(sorted(additions, key=lambda entry: entry["path"]))
        changed = True

    if not changed:
        return 0

    manifest_path = Path(MANIFEST)
    manifest_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    git("add", "--", MANIFEST)
    print(f"Updated and staged {MANIFEST} from staged Hubitat app/driver definitions.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
