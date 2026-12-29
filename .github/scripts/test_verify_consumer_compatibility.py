#!/usr/bin/env python3
"""Check that the pinned consumer contracts run on their required Java runtime."""

import importlib.util
import json
import unittest
from pathlib import Path
from unittest.mock import patch

SCRIPT = Path(__file__).with_name("verify-consumer-compatibility.py")
SPEC = importlib.util.spec_from_file_location("verify_consumer_compatibility", SCRIPT)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError(f"Could not load {SCRIPT}")
CONTRACT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CONTRACT)


class ConsumerRuntimeTest(unittest.TestCase):
    def test_pinned_consumers_use_java_25(self):
        actual = {c["id"]: c["javaVersion"] for c in CONTRACT.matrix()["include"]}
        self.assertEqual({"audio-analyzer": "25", "taxonomy": "25", "sandbox": "25"}, actual)

    def test_missing_or_incompatible_runtime_fails_before_checkout(self):
        descriptor = json.loads(CONTRACT.CONTRACT.read_text(encoding="utf-8"))
        consumer = descriptor["consumers"][0]
        for version in (None, "21", "26"):
            with self.subTest(version=version):
                if version is None:
                    consumer.pop("javaVersion")
                else:
                    consumer["javaVersion"] = version
                with patch.object(Path, "read_text", return_value=json.dumps(descriptor)):
                    with self.assertRaisesRegex(SystemExit, "javaVersion"):
                        CONTRACT.matrix()


if __name__ == "__main__":
    unittest.main()
