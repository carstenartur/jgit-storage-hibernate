#!/usr/bin/env python3
"""Regression tests for consumer substitution, cache isolation and Maven bootstrap."""

from __future__ import annotations

import importlib.util
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("patch-consumer-candidate.py")
SPEC = importlib.util.spec_from_file_location("patch_consumer_candidate", SCRIPT)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError(f"Could not load {SCRIPT}")
MODULE = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = MODULE
SPEC.loader.exec_module(MODULE)


def workflow_job(name: str) -> str:
    workflow = (SCRIPT.parents[2] / ".github/workflows/consumer-compatibility.yml").read_text(
        encoding="utf-8"
    )
    return re.split(r"^  [\w-]+:\s*$", workflow.split(f"  {name}:\n", 1)[1],
                    maxsplit=1, flags=re.MULTILINE)[0]


def workflow_step(job: str, name: str) -> str:
    return workflow_job(job).split(f"      - name: {name}\n", 1)[1].split("\n      - name:", 1)[0]


def workflow_script(job: str, name: str) -> str:
    script = workflow_step(job, name).split("        run: |\n", 1)[1]
    return re.sub(r"^          ", "", script, flags=re.MULTILINE)


class ConsumerCandidatePatcherTest(unittest.TestCase):

    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)

    def tearDown(self) -> None:
        self.temp.cleanup()

    def write(self, relative: str, content: str) -> Path:
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")
        return path

    def test_patches_property_backed_versions_without_touching_other_properties(self) -> None:
        pom = self.write(
            "pom.xml",
            """<project>
  <properties>
    <jgit-storage-hibernate.version>0.1.18</jgit-storage-hibernate.version>
    <other.version>9</other.version>
  </properties>
  <dependencies>
    <dependency>
      <groupId>io.github.carstenartur</groupId>
      <artifactId>jgit-storage-hibernate-core</artifactId>
      <version>${jgit-storage-hibernate.version}</version>
    </dependency>
    <dependency>
      <groupId>example</groupId><artifactId>other</artifactId><version>${other.version}</version>
    </dependency>
  </dependencies>
</project>
""",
        )

        report = MODULE.patch(self.root, "0.9.1-SNAPSHOT")
        text = pom.read_text(encoding="utf-8")
        self.assertIn(
            "<jgit-storage-hibernate.version>0.9.1-SNAPSHOT</jgit-storage-hibernate.version>",
            text,
        )
        self.assertIn("<other.version>9</other.version>", text)
        self.assertEqual(["jgit-storage-hibernate-core"], report["modules"])
        self.assertEqual(1, len(report["propertyChanges"]))

    def test_patches_literal_dependency_and_dependency_management_versions(self) -> None:
        pom = self.write(
            "module/pom.xml",
            """<project>
  <dependencyManagement><dependencies>
    <dependency>
      <groupId>io.github.carstenartur</groupId>
      <artifactId>jgit-storage-hibernate-search</artifactId>
      <version>0.1.18</version>
    </dependency>
  </dependencies></dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.carstenartur</groupId>
      <artifactId>jgit-storage-hibernate-core</artifactId>
      <version>0.1.18</version>
    </dependency>
  </dependencies>
</project>""",
        )

        report = MODULE.patch(self.root, "0.9.1-SNAPSHOT")
        text = pom.read_text(encoding="utf-8")
        self.assertEqual(2, text.count("<version>0.9.1-SNAPSHOT</version>"))
        self.assertEqual(
            ["jgit-storage-hibernate-core", "jgit-storage-hibernate-search"],
            report["modules"],
        )

    def test_fails_when_consumer_does_not_use_library(self) -> None:
        self.write(
            "pom.xml",
            "<project><dependencies><dependency><groupId>x</groupId><artifactId>y</artifactId><version>1</version></dependency></dependencies></project>",
        )
        with self.assertRaisesRegex(MODULE.PatchError, "declares no"):
            MODULE.patch(self.root, "0.9.1-SNAPSHOT")

    def test_fails_for_unresolved_version_property(self) -> None:
        self.write(
            "pom.xml",
            """<project><dependencies><dependency>
<groupId>io.github.carstenartur</groupId>
<artifactId>jgit-storage-hibernate-core</artifactId>
<version>${missing.version}</version>
</dependency></dependencies></project>""",
        )
        with self.assertRaisesRegex(MODULE.PatchError, "Could not resolve"):
            MODULE.patch(self.root, "0.9.1-SNAPSHOT")


class ConsumerCheckoutTest(unittest.TestCase):
    def test_existing_crlf_diff_is_allowed_but_new_wrapper_changes_fail(self) -> None:
        step = workflow_script("candidate", "Patch only upstream library versions")
        step = step.replace("${{ matrix.id }}", "sample")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "library").symlink_to(SCRIPT.parents[2], target_is_directory=True)
            consumer = root / "consumer"
            consumer.mkdir()

            def git(*args: str) -> str:
                return subprocess.check_output(
                    ["git", "-c", "core.autocrlf=false", *args], cwd=consumer, text=True
                ).strip()

            git("init", "--quiet")
            wrapper = consumer / "mvnw.cmd"
            wrapper.write_bytes(b"@echo off\r\n")
            pom = consumer / "pom.xml"
            original = """<project><dependencies><dependency>
<groupId>io.github.carstenartur</groupId>
<artifactId>jgit-storage-hibernate-core</artifactId>
<version>0.12.2</version>
</dependency></dependencies></project>"""
            pom.write_text(original, encoding="utf-8")
            git("add", "pom.xml", "mvnw.cmd")
            (consumer / ".gitattributes").write_text("*.cmd text eol=crlf\n", encoding="utf-8")
            git("add", ".gitattributes")
            git("-c", "user.name=Test", "-c", "user.email=test@example.org",
                "commit", "-qm", "Pin a CRLF wrapper")
            wrapper.unlink()
            git("checkout-index", "mvnw.cmd")
            self.assertEqual("mvnw.cmd", git("diff", "--name-only"))
            env = os.environ | {
                "GITHUB_WORKSPACE": directory,
                "CANDIDATE_VERSION": "0.13.0-SNAPSHOT",
                "EXPECTED_MODULES": "jgit-storage-hibernate-core",
            }
            subprocess.run(["bash", "-c", step], cwd=root, env=env, check=True, capture_output=True)
            self.assertEqual(b"@echo off\r\n", wrapper.read_bytes())
            files = root / "consumer-evidence/sample/changed-files.txt"
            self.assertEqual("pom.xml", files.read_text(encoding="utf-8").strip())

            pom.write_text(original, encoding="utf-8")
            altered = step.replace("python3 library/", "echo changed >> consumer/mvnw.cmd\npython3 library/", 1)
            result = subprocess.run(["bash", "-c", altered], cwd=root, env=env,
                                    capture_output=True, text=True)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("Candidate substitution changed non-POM files", result.stderr)


class ConsumerCandidateCacheIsolationTest(unittest.TestCase):

    def seed(self, root: Path, warm: bool) -> tuple[Path, Path]:
        cache = root / "dependency-cache"
        library_path = Path("io/github/carstenartur/jgit-storage-hibernate-core/0.12.3-SNAPSHOT")
        artifact = root / "candidate-repository" / library_path / "core.jar"
        artifact.parent.mkdir(parents=True)
        artifact.write_bytes(b"same-run candidate")
        if warm:
            stale = cache / library_path / "core.jar"
            stale.parent.mkdir(parents=True)
            stale.write_bytes(b"stale cached candidate")
            (stale.parent / "stale-only.jar").write_bytes(b"must not leak")
            external = cache / "org/example/dependency/1.0/dependency.jar"
            external.parent.mkdir(parents=True)
            external.write_bytes(b"released third-party dependency")
            external.with_suffix(".jar.lastUpdated").write_text("failed transfer", encoding="utf-8")
        environment = os.environ | {
            "RUNNER_TEMP": str(root),
            "MAVEN_DEPENDENCY_CACHE": str(cache),
            "GITHUB_ENV": str(root / "github-env"),
        }
        subprocess.run(
            ["bash", "-c", workflow_script(
                "candidate", "Install candidate subtree into isolated consumer Maven repository")],
            env=environment,
            check=True,
            capture_output=True,
            text=True,
        )
        exported = (root / "github-env").read_text(encoding="utf-8")
        repository = Path(next(line.removeprefix("MAVEN_REPO=") for line in exported.splitlines()
                               if line.startswith("MAVEN_REPO=")))
        self.assertEqual(b"same-run candidate", (repository / library_path / "core.jar").read_bytes())
        self.assertFalse((repository / library_path / "stale-only.jar").exists())
        self.assertFalse(list(repository.rglob("*.lastUpdated")))
        return repository, cache

    def test_warm_cache_reuses_external_dependencies_without_cached_library_artifacts(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            repository, cache = self.seed(Path(temporary), warm=True)
            dependency = Path("org/example/dependency/1.0/dependency.jar")
            self.assertEqual(b"released third-party dependency", (repository / dependency).read_bytes())
            (repository / dependency).write_bytes(b"changed inside isolated repository")
            self.assertEqual(b"released third-party dependency", (cache / dependency).read_bytes())
            self.assertTrue(list(cache.rglob("*.lastUpdated")), "The shared cache must remain unchanged")

    def test_cold_cache_keeps_same_run_candidate_available(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            repository, cache = self.seed(Path(temporary), warm=False)
            self.assertFalse(cache.exists())
            self.assertFalse((repository / "org/example").exists())


    def test_qualified_cache_is_restored_even_when_a_legacy_cache_matches(self) -> None:
        for job in ("prepare-candidate", "candidate", "baseline"):
            with self.subTest(job=job):
                restore = workflow_step(job, "Restore shared Maven dependencies")
                self.assertNotRegex(restore, r"(?m)^\s+if:",
                                    "An exact legacy key can still contain an incomplete cache")


class ConsumerMavenBootstrapTest(unittest.TestCase):

    def bootstrap(self, job: str, succeeds_at: int | None) -> tuple[int, list[str], list[str]]:
        script = workflow_script(job, "Bootstrap pinned consumer Maven")
        self.assertNotIn("contractScript", script)
        self.assertNotIn("contract.sh", script)
        contract = f"Run consumer-owned {job} contract"
        self.assertIn("bash '${{ matrix.contractScript }}'", workflow_step(job, contract))
        self.assertLess(workflow_job(job).index("Bootstrap pinned consumer Maven"),
                        workflow_job(job).index(contract))
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            binaries = root / "bin"
            binaries.mkdir()
            if succeeds_at is not None:
                wrapper = root / "mvnw"
                wrapper.write_text('''#!/usr/bin/env bash
set -euo pipefail
printf '%s\\n' "$*" >> "$BOOTSTRAP_CALLS"
test "$#" -eq 1
test "$1" = --version
count=$(wc -l < "$BOOTSTRAP_CALLS")
[ "$count" -ge "$SUCCEEDS_AT" ]
''', encoding="utf-8")
                wrapper.chmod(0o755)
            sleeper = binaries / "sleep"
            sleeper.write_text('#!/usr/bin/env bash\nprintf "%s\\n" "$1" >> "$BOOTSTRAP_DELAYS"\n',
                               encoding="utf-8")
            sleeper.chmod(0o755)
            fallback = binaries / "mvn"
            fallback.write_text('#!/usr/bin/env bash\nexit 97\n', encoding="utf-8")
            fallback.chmod(0o755)
            calls = root / "calls"
            delays = root / "delays"
            environment = os.environ | {
                "PATH": str(binaries) + os.pathsep + os.environ["PATH"],
                "BOOTSTRAP_CALLS": str(calls),
                "BOOTSTRAP_DELAYS": str(delays),
                "SUCCEEDS_AT": str(succeeds_at or 0),
            }
            result = subprocess.run(["bash", "-c", script], cwd=root, env=environment,
                                    capture_output=True, text=True, timeout=5)
            return (result.returncode,
                    calls.read_text(encoding="utf-8").splitlines() if calls.exists() else [],
                    delays.read_text(encoding="utf-8").splitlines() if delays.exists() else [])

    def test_transient_bootstrap_failure_recovers_without_retrying_consumer_tests(self) -> None:
        for job in ("candidate", "baseline"):
            with self.subTest(job=job):
                self.assertEqual((0, ["--version", "--version"], ["10"]), self.bootstrap(job, 2))

    def test_permanent_bootstrap_failure_stops_after_three_attempts(self) -> None:
        for job in ("candidate", "baseline"):
            with self.subTest(job=job):
                self.assertEqual((1, ["--version"] * 3, ["10", "20"]), self.bootstrap(job, 4))

    def test_consumer_without_wrapper_skips_bootstrap(self) -> None:
        for job in ("candidate", "baseline"):
            with self.subTest(job=job):
                self.assertEqual((0, [], []), self.bootstrap(job, None))


if __name__ == "__main__":
    unittest.main()
