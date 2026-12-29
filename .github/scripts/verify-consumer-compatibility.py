#!/usr/bin/env python3
"""Validate the pinned real-consumer compatibility descriptor."""

from __future__ import annotations

import argparse
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CONTRACT = ROOT / ".github" / "consumer-compatibility.json"
REPOSITORIES = {
    "audio-analyzer": "carstenartur/audio-analyzer",
    "taxonomy": "carstenartur/Taxonomy",
    "sandbox": "carstenartur/sandbox",
}
SHA = re.compile(r"^[0-9a-f]{40}$")
PREFIX = "jgit-storage-hibernate-"


def fail(message: str) -> None:
    raise SystemExit("Consumer compatibility contract error: " + message)


def text(value: object, field: str) -> str:
    if not isinstance(value, str) or not value.strip():
        fail(f"{field} must be a non-empty string")
    return value.strip()


def matrix() -> dict[str, list[dict[str, object]]]:
    data = json.loads(CONTRACT.read_text(encoding="utf-8"))
    if data.get("schemaVersion") != 2:
        fail("schemaVersion must be 2")
    if data.get("candidateSource") != "same-run isolated Maven install":
        fail("candidateSource must identify the same-run isolated Maven install")
    consumers = data.get("consumers")
    if not isinstance(consumers, list) or len(consumers) != len(REPOSITORIES):
        fail("exactly three consumers must be declared")
    ids: set[str] = set()
    display_names: set[str] = set()
    normalized: list[dict[str, object]] = []
    for index, raw in enumerate(consumers):
        if not isinstance(raw, dict):
            fail(f"consumers[{index}] must be an object")
        consumer_id = text(raw.get("id"), f"consumers[{index}].id")
        display_name = text(raw.get("displayName", consumer_id), f"{consumer_id}.displayName")
        repository = text(raw.get("repository"), f"{consumer_id}.repository")
        if repository != REPOSITORIES.get(consumer_id):
            fail(f"unexpected repository {repository!r} for {consumer_id}")
        ref = text(raw.get("ref"), f"{consumer_id}.ref")
        if SHA.fullmatch(ref) is None:
            fail(f"{consumer_id}.ref must be an immutable 40-character SHA")
        java_version = text(raw.get("javaVersion"), f"{consumer_id}.javaVersion")
        # The downstream contracts check java.specification.version for exact equality.
        if java_version != "25":
            fail(f"{consumer_id}.javaVersion must be 25 for the pinned contract")
        branch = text(raw.get("defaultBranch"), f"{consumer_id}.defaultBranch")
        script = text(raw.get("contractScript"), f"{consumer_id}.contractScript")
        modules = raw.get("expectedModules")
        if not isinstance(modules, list) or not modules:
            fail(f"{consumer_id}.expectedModules must be a non-empty list")
        normalized_modules: list[str] = []
        for module in modules:
            value = text(module, f"{consumer_id}.expectedModules")
            if not value.startswith(PREFIX) or value == PREFIX + "benchmarks":
                fail(f"{consumer_id} has invalid runtime module {value!r}")
            normalized_modules.append(value)
        if len(normalized_modules) != len(set(normalized_modules)):
            fail(f"{consumer_id}.expectedModules must not contain duplicates")
        if consumer_id in ids or display_name in display_names:
            fail(f"duplicate consumer id/display name for {consumer_id}")
        ids.add(consumer_id)
        display_names.add(display_name)
        normalized.append(
            {
                "id": consumer_id,
                "displayName": display_name,
                "repository": repository,
                "ref": ref,
                "defaultBranch": branch,
                "javaVersion": java_version,
                "contractScript": script,
                "expectedModules": sorted(normalized_modules),
            }
        )
    return {"include": normalized}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--checkout", choices=sorted(REPOSITORIES),
        help="emit the validated repository and pinned revision as GitHub step outputs",
    )
    args = parser.parse_args()
    payload = matrix()
    if args.checkout is None:
        print(json.dumps(payload, separators=(",", ":")))
        return
    consumer = next(entry for entry in payload["include"] if entry["id"] == args.checkout)
    print(f"repository={consumer['repository']}")
    print(f"revision={consumer['ref']}")


if __name__ == "__main__":
    main()
