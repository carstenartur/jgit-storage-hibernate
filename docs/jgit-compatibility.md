# JGit compatibility guardrails

This repository treats JGit as a platform dependency. Dependency updates must not be accepted only because the local project tests pass with one JGit version.

## Supported matrix

The CI workflow `.github/workflows/jgit-compatibility.yml` verifies the full Maven build against these JGit versions:

| JGit version | Purpose |
|---|---|
| `7.5.0.202512021534-r` | Oldest currently tested support line. |
| `7.6.0.202603022253-r` | Intermediate compatibility line. |
| `7.7.0.202606012155-r` | Intermediate compatibility line. |
| `7.7.1.202607240634-r` | Tested 7.7 maintenance release. |
| `7.8.0.202609011348-r` | Tested 7.8 release used by existing consumers. |
| `7.8.1.202611041320-r` | Maintenance line used by the pinned Taxonomy and Sandbox revisions. |
| `8.0.0.202612020050-r` | Default version in the parent POM and the pinned Audio Analyzer revision. |

Every matrix entry runs the Maven reactor on JDK 25. All modules emit Java 25
bytecode, including builds that override the JGit version. The standalone
server runs on Java 25. See the [upgrade notes](consuming.md#java-runtime-and-build-requirements)
and [real consumer checks](consumer-compatibility.md).

## Maven guardrails

The parent POM manages the JGit version through the `jgit.version` property and dependency management. Module POMs should not hard-code their own JGit versions.

The supported JGit releases are resolved from Maven Central. For an experimental version
available only from Eclipse, pass `-Peclipse-jgit-releases` alongside the `-Djgit.version` override.

The default Maven build runs the Enforcer plugin during `validate` and fails on:

- unsupported Maven versions,
- unsupported Java versions,
- dependency convergence conflicts,
- upper-bound dependency conflicts,
- duplicate dependency declarations in POM files.

Run the same checks locally with:

```bash
mvn -B verify
```

## Canary tests

`JGitCompatibilityCanaryTest` is intentionally small and uses only public JGit APIs. It writes and reads a blob, creates a tree and commit, updates a branch ref, checks the reflog and walks the commit.

This is not a replacement for storage-specific integration tests. It is a fast early-warning test for dependency updates that would otherwise show up later as runtime linkage problems or subtle JGit API incompatibilities.

## Packaged linkage and released API checks

The normal `mvn -B verify` build runs the packaged-JAR linkage verification for
Core, Search, Java Analysis and Architecture. It also compares the covered
public library APIs with release 0.12.1 using `japicmp`. The old optional
`dependency-linkage` profile is no longer used. See
[API compatibility and quality gates](operations/api-compatibility-and-quality-gates.md)
for the exact modules, exclusions and failure conditions.

## Maintainer checklist for dependency PRs

Before merging a dependency update:

1. Check that the normal Maven workflow is green.
2. Check that the JGit compatibility matrix is green.
3. For JGit updates, confirm that the supported matrix in this document and the workflow still matches the support policy.
4. For Hibernate, Hibernate Search, Lucene or JDT Core updates, inspect the packaged-JAR linkage and real-consumer contract results, including their resolved dependency trees.
5. Do not merge JGit major-version jumps without an explicit compatibility review.
