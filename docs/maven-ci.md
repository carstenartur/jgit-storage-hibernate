# Maven dependency reuse in CI

Run the normal build locally with `mvn verify`. The build, dependency resolution
and retry settings remain in Maven; GitHub Actions only selects jobs and restores
downloaded dependencies.

## Shared repository cache

The workflows restore `~/.m2/repository` through the official
[`actions/cache/restore`](https://github.com/actions/cache/tree/v6.1.0/restore)
action. The `jsh-maven-v1` key includes the runner OS and architecture plus a hash
of POMs, Maven extensions and wrapper properties. A prefix fallback reuses the
most recent compatible repository when those files change. Maven then resolves
the new versions and any missing artifacts normally.

Only the `Maven verification` job in
[`maven.yml`](../.github/workflows/maven.yml) saves this shared cache, after the
full reactor installation, tests, database evidence checks and report uploads
succeed. Saving requires a successful `push` on `main`; PRs, benchmark matrices and publication
jobs only restore the cache. This prevents a fast partial build from reserving
the cache key before the full verification finishes. The downstream
`Public Maven repository contract` job can already restore the cache produced
by that same `main` run. The job runs `mvn -B -q install` in one lifecycle
invocation, which includes verification and runs the tests once. This also warms
the install plugin and its dependencies for benchmark and consumer jobs that
install the reactor. The parent POM pins `maven-install-plugin` to `3.1.4`, so
the plugin version does not depend on the Maven installation. The saved
repository includes the test providers and install plugin; additional profiles
and consumer builds may still need downloads.

Before saving, the final CI runner removes locally built artifacts under
`io/github/carstenartur` and `*.lastUpdated` failure markers from its repository.
Downloaded artifacts, checksums, `_remote.repositories` provenance and ordinary
Maven metadata remain. Maven settings and credentials are outside the cached
path. Consumers additionally filter the project namespace when seeding their
isolated repositories and install their candidate from the current workflow run.
See [consumer compatibility](consumer-compatibility.md).

The initial run using this cache namespace can be cold. Once a qualified `main`
run has saved it, later POM changes can reuse that dependency set. A restored
cache reduces downloads; it does not skip compilation, tests or verification and
does not promise an entirely offline build.

## Transient download failures

[`jvm.config`](../.mvn/jvm.config) sets five retries for native HTTP transport in
both Resolver 1.x (`aether.connector.http.retryHandler.count`, used by Maven 3.9)
and Resolver 2.x (`aether.transport.http.retryHandler.count`), plus the existing
Wagon setting. These settings also apply to local Maven builds. Resolver handles
HTTP throttling with its bounded retry policy and honors `Retry-After` responses.
[Resolver 1.9 configuration](https://maven.apache.org/components/resolver-archives/resolver-1.9.22/configuration.html)
and [current Resolver configuration](https://maven.apache.org/resolver/configuration.html)
document the respective property namespaces.

If a job still fails, inspect the first Maven error. HTTP 429 while importing a
BOM is a dependency-download failure before compilation; absent test or coverage
reports afterwards are consequences of that early failure. A test failure after
dependencies resolve needs its own diagnosis. Retrying a failed job preserves
these checks and does not change their outcome requirements.
