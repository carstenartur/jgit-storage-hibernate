# Repeating the bounded staging experiment

The production pack writer remains synchronous. The benchmark-only experiment
compares synchronous, virtual-reader and platform-reader transfers of one staged
payload through transaction commit. It verifies every reopened byte by SHA-256.
The payload is a deterministic file generated in 64-KiB blocks; it is shared by
the selected writers and is never allocated as one large heap array.

These measurements do **not** include Git pack construction, ref publication,
protocol negotiation or a complete Git push. They cannot establish a full Git
publication gain. The earlier [27 native observations](../evidence/staging-pipeline-2026-11-07/README.md)
retain the same narrower boundary.

### Complete Git publication controls

The workflow also records separate `git-publication.csv`, `git-publication.properties`
and native telemetry for the smoke coordinate and the 128 MiB single-writer
runner/0 ms and paced/50 ms controls. This interval starts before streaming the
fixture into JGit and ends after its ref update commits. It includes blob, tree
and commit creation, compression, PACK/INDEX staging, the current production pack
publication policy and normal ref publication. Fixture generation, cold reopen
verification and network protocol negotiation are outside the interval.

Only the chunk-transfer strategy differs between the three modes. The synchronous
control uses the existing production loop; all modes share the normal staging,
publication selector, transaction, lease and cache paths. Constructor injection
is package-private; there is no production option that enables the experiment.
The contract tests cover both direct and pre-persisted publication, invisible
in-flight rows, rollback and cold commit/tree/blob reopen. Native samples verify
the actual pre-persistence selection, positive WAL movement and every payload byte.
Their CPU/allocation and heap-peak upper estimates are retained beside elapsed time.

Run `StagedChunkPipelineEvidenceTest#recordsPostgresqlGitPublicationEvidence`
with `jgit.storage.benchmark.staging-pipeline.git_publication.enabled=true` and
the existing single-writer coordinate properties to repeat these controls. Set
the JVM's `java.io.tmpdir` to the desired staging filesystem. These are separate
single-writer observations. A complete Git push remains outside this experiment.

### Repeated single-writer publication studies

The `local-git` profile repeats only the 128 MiB + 257 byte, 16 MiB window,
single-writer, unpaced runner-disk control against native PostgreSQL 17.10 with
no added RTT. It does not rerun the raw transfer or rollback timing matrix.
Dispatch it with `repeats=9`, or use the exact
`evidence/staging-local-git-20261109` push branch.

Six separately hosted jobs each start a fresh JVM and PostgreSQL container.
Each fork discards two warm-up rounds and retains nine rounds of the three modes
in rotating order. The native command has a seven-minute deadline and at most
two jobs run concurrently. All six forks from the same workflow attempt must
succeed. Each publication must pass durable ref and cold SHA-256 verification,
and the aggregate must confirm identical commit/blob IDs, WAL movement, the
expected one or two retained windows, pre-persistence and loopback RTT below
5 ms. Failure or missing evidence leaves the coordinate unqualified.

The independent observation is a fork's mean of the nine within-round
log elapsed-time ratios of a candidate to synchronous. Report each candidate's
geometric mean elapsed-time change and a one-sided 97.5% Student t upper bound
over six fork means. This gives 95% joint confidence across the two candidates
using Bonferroni correction. The preregistered non-regression margin is a 5%
elapsed-time increase. A candidate qualifies only if its upper bound is at or
below that margin. Results apply to this coordinate and the hosted runners.

The `paced-git` profile uses the same sampling procedure with staging paced at
150 MiB/s, 50 ms added RTT and an improvement threshold of −5%. Both readers
met their thresholds in both studies. See the [paired results, chart and raw
artifacts](../evidence/staging-publication-2026-11-17/README.md).

## Native evidence profiles

The [Bounded Staging Pipeline Evidence workflow](../../.github/workflows/staging-pipeline-evidence.yml)
provides five profiles. Eligible pull requests run one smoke coordinate.
A push to `evidence/staging-pipeline-paced-git-*` selects `paced-git`.
Other `evidence/staging-pipeline-*` branches run the eight coverage coordinates.
Manual dispatch defaults to smoke. The full matrix is opt-in.
At most two cells run concurrently, and each cell has a 60-minute limit.

| Profile | Coordinates | Purpose |
| --- | ---: | --- |
| `smoke` | 1 | 16 MiB, 16 MiB window, one writer, runner storage, direct PostgreSQL |
| `coverage` | 8 | Includes 512 MiB, 4/16 writers, 16/32 MiB windows, runner/tmpfs/paced staging and 0/5/20/50 ms RTT |
| `local-git` | 1, with 6 forks | Repeat the local single-writer complete Git control |
| `paced-git` | 1, with 6 forks | Repeat 128 MiB complete Git publication with a 16 MiB window, one writer, a 150 MiB/s staging rate and 50 ms added RTT |
| `full` | 216 | Raw transfers across every requested payload, window, writer count, storage type and RTT |

Coverage and full profiles execute one unretained warm-up round per mode, followed
by the selected 1, 3, 5 or 9 repetitions. Mode order rotates between retained
rounds. A single-window control uses 16 MiB with a 32 MiB window. Coverage is a
bounded selection of useful controls; it does not qualify all 216 coordinates.

The complete Git profiles measure from object insertion through durable ref
commit. They use two warm-ups and nine retained rounds per mode in each of six
independent JVM and database forks. Every fork checks Git identities, byte
integrity on reopen, PostgreSQL WAL movement and retained windows. The
`paced-git` study calls a reader mode an improvement at this coordinate when its
one-sided upper bound is at or below −5% elapsed time. The bounds control the
family-wise error at 5% for the two reader modes. The workflow retains all
observed outcomes and holds the production decision open across the other
coordinates.

PostgreSQL 17.10 runs with `fsync`, synchronous commit and I/O timing enabled.
Toxiproxy 2.12.0 supplies the requested RTT, and nine retained `SELECT 1` samples
over one persistent connection calibrate the actual route. Native telemetry uses
the direct route. Runner and tmpfs cells use unpaced reads; paced cells target
150 MiB/s. The actual staging filesystem is recorded and a tmpfs cell fails unless
the fixture really resides on tmpfs. Runner-file reads can still be served from
the operating system cache. No cell claims to measure physical disk latency.

Every writer retains at most two configured payload windows. The maximum at
16 writers and 32 MiB is 1,024 MiB of live pipeline payload arrays. JDBC, Hibernate,
the repository reader and JVM require additional heap; the workflow caps the JVM
at 4 GiB. A 512 MiB payload changes the number of bounded transfers, not the
per-writer window bound. The shared source file is written once and read once by
each writer. The raw trial reports both counts separately.

## Failure boundary and rollback latency

Each retained raw-transfer round exercises both failure directions for every
reader mode using **one rollback writer**, independently of the successful
trial's writer count. The source fixture exceeds one writer window. A reader failure occurs at
the next window; a real database CHECK constraint rejects chunks after the first
window. The experiment verifies that one complete window reached the existing
chunk writer before the failure and that pack/chunk row counts return to their
pre-publication values.

The injected reader exception waits for the owner thread to finish flushing the
first window. Prefetch can reach the next window while that JDBC write is still
active; beginning detection-to-return timing there would incorrectly include the
rest of the normal write. The completion signal carries the first-flush timestamp.
Waiting is interruptible, so a failed first write can cancel and join the waiting
reader without inventing an injected read failure.

`failure_to_return_nanos` starts where the injected read exception or JDBC failure
is detected and ends when the failed publication returns after cancelling and
joining its reader, rolling back and closing the owner session.
`rollback_nanos` measures the transaction's `rollback()` call alone. The later
verification queries and constraint removal are outside both timings. These are
native single-writer failure observations, not multiwriter fault-injection or
process-crash recovery measurements.

`first_window_flushed_nanos` and `failure_detected_nanos` are monotonic elapsed
times from the same rollback-probe creation. Qualification requires a positive
first-flush time and failure detection at or after it, for both failure directions.
Raw rollback rows without this ordering evidence are rejected. Earlier rows that
only counted flushed chunks cannot establish the advertised detection boundary.

## Artifacts and qualification

Each raw-transfer cell uploads `trials.csv`, `timeline.csv`, `rollback.csv`,
`rtt-calibration.csv`, native telemetry and `environment.properties` alongside its
Maven and Surefire reports. The environment includes the exact source commit,
warm-up count, heap limit, filesystem and measurement boundary. Qualification
requires all modes and repetitions, both rollback directions, positive native WAL
movement, calibrated RTT, consistent phase totals and byte counts, correct window
bounds, a measured paced-read limit within 10% timer tolerance, matching native
coordinates, and no rows leaked by failures. A failed or incomplete cell retains its
logs without receiving a qualified summary, provided those logs pass the connection
privacy scan. The scan runs even after build or benchmark failure, covers all raw
output, build/native logs and Surefire reports, and blocks artifact upload unless
it succeeds. Both test fixtures suppress connection metadata before constructing
their Hibernate provider.

Build and native stdout/stderr are written directly to their complete retained
log files. After each Maven command, the workflow emits at most 16,384 console
bytes, including a short exit-status header. The tail is bounded by bytes after
UTF-8 replacement; a single multi-MiB PostgreSQL error line cannot bypass the cap.
The command's exit status is preserved even if the console pipe closes. This
keeps large expected failure messages outside the Actions console while retaining
their exact original bytes for the privacy scan and artifact.

The standard-library [evidence tool](../../.github/scripts/staging_pipeline_evidence.py)
produces a JSON summary and an SVG chart from qualified raw files. The chart shows
staged transfer latency, heap upper estimates, process CPU and a same-writer phase
timeline. Heap estimates sum per-pool peaks that can occur at different times.
Native counter snapshots bracket a publication; they do not time waits within it.

With Docker and JDK 25 or later, a single cell can also be collected directly:

```bash
mvn -B -pl jgit-storage-hibernate-benchmarks -am install -DskipTests
export JGIT_EVIDENCE_SOURCE_SHA="$(git rev-parse HEAD)"
prefix=jgit.storage.benchmark.staging-pipeline
mvn -B -pl jgit-storage-hibernate-benchmarks test \
  '-Dtest=StagedChunkPipelineEvidenceTest#recordsPostgresqlPipelineEvidence' \
  '-DargLine=-Xmx4g' \
  "-D$prefix.enabled=true" "-D$prefix.payload_mib=512" \
  "-D$prefix.window_mib=32" "-D$prefix.writers=4" \
  "-D$prefix.requested_rtt_millis=50" "-D$prefix.read_mib_per_second=150" \
  "-D$prefix.storage=paced" "-D$prefix.repeats=3" "-D$prefix.warmups=1" \
  "-D$prefix.output=$PWD/target/staging-pipeline"
python3 .github/scripts/staging_pipeline_evidence.py summarize \
  target/staging-pipeline --expected-commit "$JGIT_EVIDENCE_SOURCE_SHA"
```

## Bounded wait diagnostic

The separate [diagnostic workflow](../../.github/workflows/staging-pipeline-diagnostic.yml)
runs only by manual dispatch or a push to the exact branch
`diagnose/staging-pipeline-20261108`. It has no pull-request trigger. Its one cell
uses 16 MiB payload, a 32 MiB window, one writer, runner storage, no injected RTT,
one warm-up round and three repetitions, preserving the existing 4 GiB JVM heap. The test
marks its measurement boundary `diagnostic-only`; the normal evidence qualifier
rejects that boundary.

Opt-in phase checkpoints identify container startup, fixture creation, calibration,
provider/bootstrap, telemetry, publication, reopen, rollback and resource close.
Checkpoints are outside publication and rollback timing intervals. They contain
only timestamps, process/thread IDs and fixed phase labels, and are retained in
`raw/phase-checkpoints.tsv` as well as native stdout.

The [bounded runner](../../.github/scripts/run_staging_pipeline_diagnostic.py)
starts Maven in a fresh process group. It requests `jcmd <pid> Thread.print -l`
for that group's JVMs after 60 seconds and on subsequent 60-second intervals.
Native execution reaches its deadline after 240 seconds; a final stack capture
has at most 20 seconds, TERM has 10 seconds, and KILL/reaping has at most five
seconds. A failed or timed-out attach requests a SIGQUIT JVM dump in `native.log`.
The runner records actual process status, timeout outcome, source commit and
capture count in `diagnostic-status.json`. After every leader exit, including
success, it sends KILL to any surviving members of the owned group and records
that signal separately as `process_group_cleanup_signal`, preserving the leader's
return code. Build time is outside this native deadline and bounded by the
workflow's 15-minute job limit.

The entire diagnostic directory, build/native logs, thread stacks and Surefire
reports pass the same always-run privacy scan before any partial artifact can be
uploaded. A timeout is retained as a failed diagnostic with exit status 124; it
cannot become a successful performance sample.

This diagnostic was prepared to locate the wait in native run
[42534328623](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/42534328623),
source `a8d6f491de538cd91eeb11b8f1f68749bf3566e1`. That run's source and outcome
remain separate evidence. No wait cause or performance result is inferred from
an incomplete or interrupted cell. The 16 MiB/32 MiB cell takes the synchronous
fallback in every reader mode, so it does not create a prefetch-reader executor.

The preceding minimal diagnostic used no warm-up and one repetition. It completed
in 28.743 seconds, with all lifecycle phases returned. Its
[retained source, artifact digest, checkpoints and logging observations](../evidence/staging-pipeline-wait-2026-11-08/README.md)
motivated a bounded continuation with the original repetition counts. That
continuation completed in 37.844 seconds, also returning from every phase. The two
retained diagnostics used the original failure-probe behavior; their source and
artifacts remain unchanged. Subsequent evidence uses the separate first-flush
timing correction and the bounded console capture described above.

## Production decision

Keep the synchronous production writer. The two repeated studies cover one
writer and a single payload and window size. The raw-transfer study covers
[8 of 216 coordinates](../performance-status.md#staged-chunk-transfer-experiment).
The `full` profile expands raw-transfer coverage. Measuring complete Git
publication with concurrent writers requires extending the single-writer
benchmark. [Issue #189](https://github.com/carstenartur/jgit-storage-hibernate/issues/189)
remains open for these measurements and broader local non-regression checks.
