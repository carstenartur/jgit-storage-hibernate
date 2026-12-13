# Real-consumer compatibility gates

The library validates candidate changes against three real downstream applications before treating API, schema, packaging or transitive-dependency changes as safe.

## Why the contracts are consumer-owned

`jgit-storage-hibernate` owns candidate construction and reproducible version substitution. It does **not** duplicate each application's behavioral test knowledge.

Each downstream repository owns `.github/jgit-storage-hibernate-contract.sh`. That script defines the application-specific contract and writes retained evidence to `target/jgit-storage-hibernate-contract/`.

The central workflow therefore has a narrow responsibility:

1. install the exact library commit under test into an isolated Maven repository;
2. check out an immutable downstream commit;
3. discover the downstream's actual `io.github.carstenartur:jgit-storage-hibernate-*` Maven dependencies;
4. change only their literal/property-backed version selector to the candidate version;
5. retain the POM diff and substitution report;
6. run the downstream-owned contract in `candidate` mode against the isolated Maven repository;
7. retain the consumer result, dependency tree and Maven test reports.

A baseline run executes the same consumer scripts without candidate substitution. Pull-request and `main`-push baselines use the immutable pinned commits, so candidate and baseline evidence remains reproducible. The weekly schedule instead checks out each declared default branch to detect consumer-side drift that has not yet been incorporated into the pins.

## Pinned consumers

The exact commits live in `.github/consumer-compatibility.json` and are intentionally immutable during one library revision.

The 0.12.2 development line uses consumer-owned baselines verified on 10 November
2026. All three pinned revisions select the released 0.12.1 library. Candidate
tests substitute only the library version, preserving each application's own
dependency management and tests.

| Consumer | Immutable revision | Integration provenance |
|---|---|---|
| audio-analyzer | [e4ee478](https://github.com/carstenartur/audio-analyzer/commit/e4ee478036b2b808a01623330c092a2055c5dc82) | Merged upgrade [#386](https://github.com/carstenartur/audio-analyzer/pull/386) and idempotent append correction [#387](https://github.com/carstenartur/audio-analyzer/pull/387) |
| Taxonomy | [47d9466](https://github.com/carstenartur/Taxonomy/commit/47d94664f87ce3d0d5a932d96a0902d7139f1c9a) | Merged upgrade [#1440](https://github.com/carstenartur/Taxonomy/pull/1440) |
| sandbox | [9f3a70a](https://github.com/carstenartur/sandbox/commit/9f3a70af0fed5b35f38f576d97a6607d54fc5249) | Merged upgrade [#1849](https://github.com/carstenartur/sandbox/pull/1849) |

All three pins identify merged consumer revisions with verified consumer-owned
0.12.1 baselines. The linked PRs record their integration and qualification.
Taxonomy's merged revision preserves the fully verified PR tree
`b15b085c563b57fd70579ea974a0e413cd4d6924`; Sandbox's merged revision preserves
`44a70819d3e878dc743782e7538c06aecb332cfc`.

The Audio revision includes a deterministic H2 regression for an identical
concurrent append that commits between the duplicate lookup and aggregate read.
Its existing recovery now recognizes that committed operation as an idempotent
retry while retaining the checks for genuine revision, content and outbox conflicts.

The original qualification of release 0.12.1 against the consumers' 0.12.0
baselines is retained in the
[tagged compatibility record](https://github.com/carstenartur/jgit-storage-hibernate/blob/v0.12.1/docs/consumer-compatibility.md).

| Consumer | Library modules expected by the central gate | Consumer-owned authority |
|---|---|---|
| audio-analyzer | Core + Search | `audio-app` reactor verification, workflow-history/runtime linkage and packaged-JAR leakage checks |
| Taxonomy | Core + Smart HTTP | Taxonomy's catalogue-driven schema/migration/Hibernate Search/PostgreSQL contract |
| sandbox | Core + Search + Java Analysis | Core-only OSGi bridge, released server REST/search/analysis, legacy adoption and executable-JAR contracts |

Taxonomy and Sandbox run their consumer-owned contracts on Java 25; audio-analyzer uses Java 21. All three pinned consumers select the published 0.12.1 library modules. Their baseline runs keep those version selectors and their consumer-owned dependency management, while candidate runs substitute the isolated library build into the same pinned checkouts.

The library candidate is built with JDK 25. Its Core and Search modules still emit Java 21 bytecode, so the audio-analyzer candidate remains a Java 21 runtime check. Java Analysis and Architecture emit Java 25 bytecode because JDT Core 3.48 requires Java 25; Sandbox already runs that candidate on Java 25. The benchmark harness also targets Java 25. These requirements are independent of the JDK used to build the complete library reactor.

Both central Sandbox matrix legs provide Elasticsearch 8.19.12, matching the consumer's own CI, so its real Elasticsearch test runs alongside the Surefire and Failsafe contracts.

Taxonomy's Hibernate Search projection belongs to the application and does not select the library's Search module. Its declared Smart HTTP dependency is part of the module compatibility check; the storage contract does not establish coverage of every Smart HTTP behavior or other optional library capability.

The table describes what the **current pinned consumer POMs actually consume**. It must not be used to speculate that a consumer uses another optional module. If a consumer adds Search, Java Analysis or Architecture later, the version-substitution report changes and the descriptor must be updated explicitly.

## Candidate provenance

Remote snapshots are never used. Candidate artifacts come from `mvn install` of the same GitHub Actions checkout that triggered the compatibility workflow. Only the generated `io/github/carstenartur` Maven subtree is passed to downstream jobs.

Both the library build and consumer jobs seed fresh isolated Maven repositories
with cached third-party dependencies. The entire `io/github/carstenartur` subtree
and failed-transfer markers (`*.lastUpdated`) are excluded from that copy. The
consumer then receives the library subtree produced by the same workflow run.
Its contract verifies that the resolved dependency tree contains the exact
candidate version. A cached library JAR cannot fill a gap in that candidate.

Candidate and baseline jobs have read-only cache access. They reuse existing
Maven dependency and wrapper-distribution caches, then always restore the shared
dependency cache populated after successful library verification. Even an exact
match for an older cache key can contain an incomplete repository, so it must
not suppress this shared restore. The shared cache supports reuse across POM
changes; wrapper distributions remain in their separate cache. These jobs never
publish cache entries. A missing cache is supported and Maven resolves missing
dependencies normally.
Before each consumer contract, `./mvnw --version` initializes the consumer's
pinned Maven distribution, if that consumer provides a wrapper. This bootstrap
has at most three attempts with 10- and 20-second delays to tolerate transient
download failures. The consumer's actual build and tests run once, without
automatic retries. Local Maven commands and consumer-owned contracts are
unchanged.

## Version substitution safety

`.github/scripts/patch-consumer-candidate.py` operates only on Maven `pom.xml` files. It recognizes project artifacts whose group is exactly `io.github.carstenartur` and whose artifact ID starts with `jgit-storage-hibernate-`.

Supported forms are:

- a literal dependency or dependency-management `<version>`;
- a `${property}` version whose property has one unambiguous value in the checkout.

The workflow fails if:

- the consumer declares no library dependency;
- a version property cannot be resolved or has conflicting values;
- the discovered module set differs from the pinned descriptor;
- substitution changes a non-POM file;
- the consumer-owned contract does not produce its result evidence;
- the resolved consumer dependency tree does not contain the candidate version.

This makes accidental broad XML rewrites and false-green baseline resolution visible in the retained artifact.

## Reporting and retained evidence

Every matrix leg retains the exact checked-out consumer commit, dependency tree, contract result, Maven test reports and elapsed contract time. Candidate legs additionally retain the original version selector, substituted candidate version, changed-file proof and POM diff.

The final `Summarize real-consumer evidence` job downloads those artifacts and writes one workflow table containing, per consumer:

- checked-out commit;
- selected modules;
- original and substituted library versions;
- candidate and baseline result plus duration;
- the consumer-owned contract description;
- a link to the retained workflow artifacts and logs.

A failed or incomplete artifact is reported as such; the summarizer never infers success from the absence of evidence.

## When the matrix runs

Candidate checks run for pull requests and `main` pushes that change runtime source, Maven descriptors or the compatibility tooling. Documentation-only edits do not start three downstream candidate builds.

For pull requests and `main` pushes, the baseline uses immutable refs from `.github/consumer-compatibility.json`. The bounded weekly schedule uses `defaultBranch` instead, making consumer-side API, dependency, packaging and test drift visible before the next pin update. Updating an immutable pin remains a reviewable library change: first verify the new consumer baseline, then advance the descriptor.

## Relationship to performance evidence

A consumer being compatible does not imply every benchmark is relevant to it. Performance-dashboard consumer relevance is a separate metadata layer: it is derived from the modules and contract capabilities proven here, not guessed from repository names. The pinned Sandbox contract selects Core, Search and Java Analysis; benchmark relevance follows those selected modules without claiming that library microbenchmarks were measured inside Sandbox.
