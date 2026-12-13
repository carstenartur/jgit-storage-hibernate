#!/usr/bin/env python3
"""Tests for publish-benchmark-history.py."""

from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("publish-benchmark-history.py")
PREFIX = "window.BENCHMARK_DATA = "


class PublishBenchmarkHistoryTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary_directory.name)
        self.repository = self.root / "repository"
        self.repository.mkdir()
        subprocess.run(["git", "init", "-q", str(self.repository)], check=True)
        subprocess.run(["git", "-C", str(self.repository), "config", "user.name", "Test Author"], check=True)
        subprocess.run(
            ["git", "-C", str(self.repository), "config", "user.email", "author@example.test"],
            check=True,
        )
        (self.repository / "README.md").write_text("test\n", encoding="utf-8")
        subprocess.run(["git", "-C", str(self.repository), "add", "README.md"], check=True)
        subprocess.run(["git", "-C", str(self.repository), "commit", "-q", "-m", "Initial test commit"], check=True)
        self.commit = subprocess.run(
            ["git", "-C", str(self.repository), "rev-parse", "HEAD"],
            check=True,
            text=True,
            stdout=subprocess.PIPE,
        ).stdout.strip()
        self.benchmark_file = self.root / "benchmarks.json"
        self.data_file = self.root / "pages" / "dev" / "bench" / "data.js"
        self.summary_file = self.root / "summary.md"

    def tearDown(self) -> None:
        self.temporary_directory.cleanup()

    def _write_benchmarks(
        self,
        first_value: float = 1.25,
        first_unit: str = "ms/op",
        first_range: float = 0.1,
    ) -> None:
        self.benchmark_file.write_text(
            json.dumps(
                [
                    {
                        "name": "read",
                        "unit": first_unit,
                        "value": first_value,
                        "range": first_range,
                    },
                    {"name": "write", "unit": "ms/op", "value": 2.5},
                ]
            ),
            encoding="utf-8",
        )

    def _command(self, *, timestamp: int = 1234567890000, max_items: int = 100) -> list[str]:
        return [
            sys.executable,
            str(SCRIPT),
            "--data-file",
            str(self.data_file),
            "--benchmark-file",
            str(self.benchmark_file),
            "--repository-dir",
            str(self.repository),
            "--repository-url",
            "https://github.com/example/project",
            "--commit",
            self.commit,
            "--actor",
            "test-user",
            "--max-items",
            str(max_items),
            "--timestamp-ms",
            str(timestamp),
            "--summary-file",
            str(self.summary_file),
        ]

    def _run(self, *, timestamp: int = 1234567890000, max_items: int = 100) -> None:
        subprocess.run(self._command(timestamp=timestamp, max_items=max_items), check=True)

    def _read_data(self) -> dict:
        content = self.data_file.read_text(encoding="utf-8")
        self.assertTrue(content.startswith(PREFIX))
        return json.loads(content[len(PREFIX) :])

    def test_creates_history_and_commit_metadata(self) -> None:
        self._write_benchmarks()
        self._run()

        data = self._read_data()
        self.assertEqual(1234567890000, data["lastUpdate"])
        self.assertEqual("https://github.com/example/project", data["repoUrl"])
        history = data["entries"]["Repository backend comparison"]
        self.assertEqual(1, len(history))
        entry = history[0]
        self.assertEqual(self.commit, entry["commit"]["id"])
        self.assertEqual("Initial test commit", entry["commit"]["message"])
        self.assertEqual("test-user", entry["commit"]["author"]["username"])
        self.assertEqual("customSmallerIsBetter", entry["tool"])
        self.assertEqual(2, len(entry["benches"]))
        self.assertTrue(all(bench["unit"] == "ms/op" for bench in entry["benches"]))
        self.assertIn("Stored the first comparable benchmark result", self.summary_file.read_text(encoding="utf-8"))

    def test_normalizes_current_throughput_input(self) -> None:
        self._write_benchmarks(first_value=100.0, first_unit="ops/s", first_range=10.0)
        self._run()

        read = self._read_data()["entries"]["Repository backend comparison"][0]["benches"][0]
        self.assertEqual("ms/op", read["unit"])
        self.assertAlmostEqual(10.0, read["value"])
        self.assertAlmostEqual(1.0, read["range"])
        self.assertIn("Original metric: 100.0 ops/s", read["extra"])

    def test_migrates_legacy_throughput_history_before_comparison(self) -> None:
        existing = {
            "lastUpdate": 1,
            "repoUrl": "https://github.com/example/project",
            "entries": {
                "Repository backend comparison": [
                    {
                        "commit": {"id": "old-throughput"},
                        "date": 1,
                        "tool": "customBiggerIsBetter",
                        "benches": [
                            {
                                "name": "read",
                                "unit": "ops/s",
                                "value": 100.0,
                                "range": 10.0,
                            }
                        ],
                    }
                ]
            },
        }
        self.data_file.parent.mkdir(parents=True)
        self.data_file.write_text(PREFIX + json.dumps(existing), encoding="utf-8")
        self._write_benchmarks(first_value=12.0)
        self._run()

        history = self._read_data()["entries"]["Repository backend comparison"]
        self.assertEqual(2, len(history))
        previous = history[0]
        self.assertEqual("customSmallerIsBetter", previous["tool"])
        self.assertEqual("ms/op", previous["benches"][0]["unit"])
        self.assertAlmostEqual(10.0, previous["benches"][0]["value"])
        self.assertAlmostEqual(1.0, previous["benches"][0]["range"])

        summary = self.summary_file.read_text(encoding="utf-8")
        self.assertIn("12.0 ms/op", summary)
        self.assertIn("10.0 ms/op", summary)
        self.assertIn("1.20×", summary)

    def test_replaces_same_commit_instead_of_duplicating_it(self) -> None:
        self._write_benchmarks(1.0)
        self._run()
        self._write_benchmarks(3.0)
        self._run(timestamp=1234567890001)

        history = self._read_data()["entries"]["Repository backend comparison"]
        self.assertEqual(1, len(history))
        self.assertEqual(3.0, history[0]["benches"][0]["value"])
        self.assertEqual(1234567890001, history[0]["date"])

    def test_preserves_other_suites_and_applies_maximum(self) -> None:
        existing = {
            "lastUpdate": 1,
            "repoUrl": "https://github.com/example/project",
            "entries": {
                "Other suite": [{"commit": {"id": "other"}, "benches": []}],
                "Repository backend comparison": [
                    {"commit": {"id": "old-1"}, "date": 1, "tool": "customSmallerIsBetter", "benches": []},
                    {"commit": {"id": "old-2"}, "date": 2, "tool": "customSmallerIsBetter", "benches": []},
                ],
            },
        }
        self.data_file.parent.mkdir(parents=True)
        self.data_file.write_text(PREFIX + json.dumps(existing), encoding="utf-8")
        self._write_benchmarks()
        self._run(max_items=2)

        data = self._read_data()
        self.assertIn("Other suite", data["entries"])
        history = data["entries"]["Repository backend comparison"]
        self.assertEqual(["old-2", self.commit], [entry["commit"]["id"] for entry in history])

    def test_rejects_mixed_units_inside_one_chart(self) -> None:
        self.benchmark_file.write_text(
            json.dumps(
                [
                    {"name": "query — backend-a", "unit": "ms/op", "value": 1.0},
                    {"name": "query — backend-b", "unit": "count/op", "value": 2.0},
                ]
            ),
            encoding="utf-8",
        )
        completed = subprocess.run(
            self._command(), text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE
        )
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("Mixed units in chart 'query'", completed.stderr)

    def test_rejects_unit_change_for_existing_series(self) -> None:
        self._write_benchmarks(first_value=1.0)
        self._run()
        self.benchmark_file.write_text(
            json.dumps(
                [
                    {"name": "read", "unit": "count/op", "value": 1.0},
                    {"name": "write", "unit": "ms/op", "value": 2.5},
                ]
            ),
            encoding="utf-8",
        )
        completed = subprocess.run(
            self._command(timestamp=1234567890001),
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("Benchmark series 'read' changed unit", completed.stderr)

    def test_rejects_malformed_benchmark_input(self) -> None:
        self.benchmark_file.write_text(json.dumps([{"name": "missing fields"}]), encoding="utf-8")
        completed = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--data-file",
                str(self.data_file),
                "--benchmark-file",
                str(self.benchmark_file),
                "--repository-dir",
                str(self.repository),
                "--repository-url",
                "https://github.com/example/project",
                "--commit",
                self.commit,
            ],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("missing 'unit'", completed.stderr)


class BenchmarkArtifactHandoffTest(unittest.TestCase):
    HANDOFFS = (
        ("reflog-performance.yml", "reflog-performance", "publish-reflog-history",
         "reflog_evidence", "Upload reflog performance evidence",
         "Download reflog benchmark evidence outside the worktree", "reflog-performance-results"),
        ("performance.yml", "jmh", "publish-history",
         "jmh_evidence", "Upload JMH benchmark results",
         "Download standard benchmark results outside the worktree", "jmh-backend-comparison-results"),
        ("performance.yml", "jdbc-batching", "publish-history",
         "jdbc_evidence", "Upload focused writer results",
         "Download focused JDBC batch results outside the worktree", "jdbc-batch-comparison-results"),
        ("search-performance.yml", "search-performance", "publish-search-history",
         "search_evidence", "Upload Search performance evidence",
         "Download Search benchmark evidence outside the worktree", "hibernate-search-performance-results"),
        ("history-query-crossover.yml", "history-query-crossover", "publish-history-query-crossover",
         "crossover_evidence", "Upload crossover evidence",
         "Download crossover evidence outside the worktree", "history-query-crossover-results"),
        ("search-runtime-performance.yml", "runtime-tuning", "publish-runtime-history",
         "runtime_evidence", "Upload Search runtime evidence",
         "Download runtime evidence outside the worktree", "${{ matrix.artifact }}"),
        ("pack-storage-layout.yml", "postgresql", "production-decision",
         "postgresql_evidence", "Upload raw PostgreSQL evidence",
         "Download PostgreSQL evidence", "pack-storage-layout-postgresql-${{ env.PROFILE }}"),
        ("pack-storage-layout.yml", "sqlserver", "production-decision",
         "sqlserver_evidence", "Upload raw SQL Server evidence",
         "Download SQL Server evidence", "pack-storage-layout-sqlserver-${{ env.PROFILE }}"),
    )

    @staticmethod
    def _workflow(filename: str) -> str:
        return (SCRIPT.parent.parent / "workflows" / filename).read_text(encoding="utf-8")

    @staticmethod
    def _job(workflow: str, job_id: str) -> str:
        match = re.search(
            rf"(?ms)^  {re.escape(job_id)}:\n(.*?)(?=^  [\w-]+:\n|\Z)", workflow
        )
        if match is None:
            raise AssertionError(f"Missing workflow job {job_id}")
        return match.group(1)

    @staticmethod
    def _step(job: str, name: str) -> str:
        return job.split(f"      - name: {name}\n", 1)[1].split("\n      - ", 1)[0]

    def test_publisher_downloads_the_successful_producers_exact_artifact(self) -> None:
        # Name deduplication can hide a later artifact before ID filtering.
        # Unique attempt names retain both; the producer ID survives publisher-only reruns.
        for filename, producer_id, publisher_id, upload_id, upload_name, download_name, artifact in self.HANDOFFS:
            with self.subTest(workflow=filename, producer=producer_id):
                workflow = self._workflow(filename)
                producer = self._job(workflow, producer_id)
                publisher = self._job(workflow, publisher_id)
                self.assertIn(
                    "artifact_id: ${{ steps." + upload_id + ".outputs.artifact-id }}", producer
                )
                upload = self._step(producer, upload_name)
                self.assertIn(f"id: {upload_id}", upload)
                self.assertIn("uses: actions/upload-artifact@", upload)
                self.assertIn(f"name: {artifact}-attempt-" + "${{ github.run_attempt }}", upload)
                needs = re.search(r"(?m)^    needs: (.+)$", publisher).group(1)
                self.assertIn(producer_id, [item.strip() for item in needs.strip("[]").split(",")])
                download = self._step(publisher, download_name)
                self.assertIn(
                    "artifact-ids: ${{ needs." + producer_id + ".outputs.artifact_id }}", download
                )
                self.assertNotIn("\n          name:", download)
                self.assertNotIn("\n          pattern:", download)
                self.assertNotIn("github.run_attempt", download)

    def test_runtime_history_has_one_producer_on_main(self) -> None:
        workflow = self._workflow("search-runtime-performance.yml")
        publisher = self._job(workflow, "publish-runtime-history")
        self.assertEqual(
            "github.event_name == 'push' && github.ref == 'refs/heads/main'",
            re.search(r"(?m)^    if: (.+)$", publisher).group(1),
        )
        selector = self._job(workflow, "select-runtime-runs")
        script = re.search(r"(?s)          python3 - <<'PY'\n(.*?)\n          PY", selector).group(1)
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "outputs"
            subprocess.run(
                [sys.executable, "-c", textwrap.dedent(script)], check=True,
                env={**os.environ, "GITHUB_EVENT_NAME": "push", "GITHUB_REF_NAME": "main",
                     "GITHUB_OUTPUT": str(output), "RUNTIME_WORKLOAD": "100-50",
                     "RUNTIME_RESOURCES": "host", "RUNTIME_MATRIX": "smoke"},
                stdout=subprocess.PIPE, text=True,
            )
            matrix = json.loads(output.read_text(encoding="utf-8").removeprefix("matrix="))
        self.assertEqual(1, len(matrix["include"]))
        self.assertEqual("hibernate-search-runtime-results", matrix["include"][0]["artifact"])


if __name__ == "__main__":
    unittest.main()
