#!/usr/bin/env python3
"""Keep CI status separate from generated badge publication side effects."""

from __future__ import annotations

import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).parents[2]
CI = ROOT / ".github/workflows/maven.yml"
PUBLISH = ROOT / ".github/workflows/publish-build-badges.yml"
PAGES = ROOT / ".github/workflows/pages.yml"
README = ROOT / "README.md"
FULL_SHA_ACTION = re.compile(
    r"uses:\s+([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)@([0-9a-f]{40})(?:\s+#.*)?$",
    re.MULTILINE,
)
WRITE_ALL_PERMISSION = re.compile(
    r"^\s*permissions:\s*write-all\s*(?:#.*)?$", re.MULTILINE
)
NAMED_WRITE_PERMISSION = re.compile(
    r"^\s*[A-Za-z][A-Za-z0-9-]*:\s*write\s*(?:#.*)?$", re.MULTILINE
)
INLINE_WRITE_PERMISSION = re.compile(
    r"^\s*permissions:\s*\{[^}\n]*\bwrite\b[^}\n]*\}\s*(?:#.*)?$",
    re.MULTILINE,
)
WORKFLOW_STEP = re.compile(r"(?ms)^      - .*?(?=^      - |^  [A-Za-z0-9_-]+:\s*$|\Z)")


class CiBadgeWorkflowTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls) -> None:
        cls.ci = CI.read_text(encoding="utf-8")
        cls.publish = PUBLISH.read_text(encoding="utf-8")
        cls.readme = README.read_text(encoding="utf-8")

    def test_ci_workflow_contains_no_pages_publication_job(self) -> None:
        self.assertNotIn("publish-build-badges:", self.ci)
        self.assertNotIn("git push origin HEAD:gh-pages", self.ci)
        self.assertIn("name: Java CI with Maven", self.ci)
        self.assertIn("name: Maven verification", self.ci)
        self.assertIn("name: Public Maven repository contract", self.ci)

    def test_ci_workflow_cannot_acquire_write_permissions(self) -> None:
        self.assertIn("permissions:\n  contents: read", self.ci)
        self.assertNotRegex(self.ci, WRITE_ALL_PERMISSION)
        self.assertNotRegex(self.ci, NAMED_WRITE_PERMISSION)
        self.assertNotRegex(self.ci, INLINE_WRITE_PERMISSION)

    def test_publication_runs_only_after_successful_main_ci(self) -> None:
        self.assertIn("name: Publish build badges", self.publish)
        self.assertIn("workflows: [ Java CI with Maven ]", self.publish)
        self.assertIn("types: [ completed ]", self.publish)
        self.assertIn("branches: [ main ]", self.publish)
        self.assertIn("github.event.workflow_run.conclusion == 'success'", self.publish)
        self.assertIn("actions: read", self.publish)
        self.assertIn("contents: write", self.publish)
        self.assertNotRegex(self.publish, r"(?m)^\s+push:\s*$")

    def test_publication_downloads_the_exact_ci_artifact(self) -> None:
        for fragment in (
            "name: badge-metrics",
            "run-id: ${{ steps.source.outputs.run_id }}",
            "github-token: ${{ github.token }}",
            "repository: ${{ github.repository }}",
            'git -C "$pages_dir" push origin HEAD:gh-pages',
        ):
            self.assertIn(fragment, self.publish)

    def test_all_publication_actions_are_immutably_pinned(self) -> None:
        actions = FULL_SHA_ACTION.findall(self.publish)
        self.assertEqual(
            {"actions/checkout", "actions/download-artifact"},
            {name for name, _ in actions},
        )
        self.assertNotRegex(self.publish, r"uses:\s+[^\s]+@v[0-9]")

    def test_readme_ci_badge_targets_the_ci_workflow(self) -> None:
        self.assertIn(
            "actions/workflows/maven.yml/badge.svg",
            self.readme,
        )
        self.assertNotIn(
            "actions/workflows/publish-build-badges.yml/badge.svg",
            self.readme,
        )

    def test_pages_retry_upload_and_deploy_use_the_same_attempt_artifact(self) -> None:
        pages = PAGES.read_text(encoding="utf-8")
        self.assertIn("PAGES_ARTIFACT_NAME: github-pages-${{ github.run_attempt }}", pages)
        for action, input_name in (
            ("upload-pages-artifact", "name"),
            ("deploy-pages", "artifact_name"),
        ):
            with self.subTest(action=action):
                step = pages.split(f"uses: actions/{action}@", 1)[1].split("\n      -", 1)[0]
                self.assertIn(f"{input_name}: ${{{{ env.PAGES_ARTIFACT_NAME }}}}", step)


class MavenCacheWorkflowTest(unittest.TestCase):
    """Prevent partial parallel builds from replacing the shared dependency cache."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.workflows = {
            path.name: path.read_text(encoding="utf-8")
            for path in (ROOT / ".github/workflows").glob("*.yml")
        }

    def test_setup_java_never_writes_a_competing_dependency_cache(self) -> None:
        for name, workflow in self.workflows.items():
            for step in WORKFLOW_STEP.findall(workflow):
                if "uses: actions/setup-java@" not in step:
                    continue
                if re.search(r"\bcache:\s*", step):
                    with self.subTest(workflow=name):
                        self.assertRegex(step, r"cache-read-only:\s*true\b")

    def test_shared_cache_readers_preserve_dependencies_across_pom_updates(self) -> None:
        readers = []
        for name, workflow in self.workflows.items():
            for step in WORKFLOW_STEP.findall(workflow):
                if "uses: actions/cache/restore@" not in step or "jsh-maven-v1-" not in step:
                    continue
                readers.append((name, step))
        self.assertTrue(readers, "No shared Maven dependency cache readers found")
        for name, step in readers:
            with self.subTest(workflow=name):
                self.assertIn("hashFiles('**/pom.xml'", step)
                self.assertIn("'**/.mvn/extensions.xml'", step)
                self.assertIn("restore-keys: |\n            jsh-maven-v1-${{ runner.os }}-${{ runner.arch }}-", step)
                self.assertIn("!~/.m2/repository/io/github/carstenartur/**", step)
                self.assertIn("!~/.m2/repository/**/*.lastUpdated", step)
                self.assertNotIn("~/.m2/settings.xml", step)

    def test_writer_warms_the_install_phase_without_repeating_or_skipping_tests(self) -> None:
        build = self.workflows["maven.yml"].split("  public-repository-contract:\n", 1)[0]
        build_step = next(
            step for step in WORKFLOW_STEP.findall(build)
            if step.startswith("      - name: Build\n")
        )
        self.assertEqual(1, build_step.count("mvn -B -q install"))
        self.assertNotIn("mvn -B -q verify", build_step)
        for skip_option in ("-DskipTests", "-Dmaven.test.skip", "-DskipITs"):
            self.assertNotIn(skip_option, build_step)

        pom = ET.parse(ROOT / "pom.xml").getroot()
        namespace = {"m": "http://maven.apache.org/POM/4.0.0"}
        install = pom.find(
            "m:build/m:pluginManagement/m:plugins/"
            "m:plugin[m:artifactId='maven-install-plugin']",
            namespace,
        )
        self.assertIsNotNone(install, "Pin the install plugin independently of Maven's defaults")
        version = install.findtext("m:version", default="", namespaces=namespace)
        if version.startswith("${") and version.endswith("}"):
            version = pom.findtext(
                "m:properties/m:" + version[2:-1], default="", namespaces=namespace
            )
        self.assertRegex(version, r"^[0-9]+\.[0-9]+\.[0-9]+$")

    def test_only_successful_main_verification_can_save_shared_dependencies(self) -> None:
        writers = [
            (name, step)
            for name, workflow in self.workflows.items()
            for step in WORKFLOW_STEP.findall(workflow)
            if "uses: actions/cache/save@" in step and "~/.m2/repository" in step
        ]
        self.assertEqual(1, len(writers), "The dependency cache must have exactly one writer")
        name, writer = writers[0]
        self.assertEqual("maven.yml", name)
        self.assertIn("success()", writer)
        self.assertIn("github.event_name == 'push'", writer)
        self.assertIn("github.ref == 'refs/heads/main'", writer)
        self.assertIn("steps.maven-cache.outputs.cache-primary-key", writer)
        build, contract = self.workflows[name].split("  public-repository-contract:\n", 1)
        self.assertIn("needs: build", contract)
        save_index = build.index(writer.rstrip())
        for required_step in (
            "mvn -B -q install",
            "Verify Oracle and SQL Server test evidence",
            "Upload benchmark consumer relevance evidence",
            "Remove local reactor outputs and failed downloads from cache",
        ):
            self.assertIn(required_step, build)
            self.assertLess(build.index(required_step), save_index)
        self.assertIn('"$HOME/.m2/repository/io/github/carstenartur"', build)
        self.assertIn("-name '*.lastUpdated' -delete", build)
        self.assertNotIn("-name '_remote.repositories'", build)
        self.assertNotIn("uses: actions/cache/save@", contract)


if __name__ == "__main__":
    unittest.main()
