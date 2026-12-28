# Adaptive pack publication

Core chooses the publication transaction shape from the complete logical pack. The default `size`
selector uses a fixed threshold of 1 MiB of total staged payload.

## Direct path

The original single repository-locked transaction remains in use when any of these conditions applies:

- every extension fits the inline payload column;
- the publication replaces existing packs, including repack and compaction;
- an expected extension comes from the legacy durable-uncommitted compatibility path;
- under the default size rule, the logical pack contains a chunked extension but its total locally staged payload is below 1 MiB.

This avoids paying for a second database transaction when the payload is small and the lock interval it could remove is correspondingly short. Replacement stays direct because JGit can validate refs before `commitPack()`; deleting source packs after an unlocked interval would allow a conflicting ref update to cross that validation boundary.

## Two-phase path

Under the default size rule, an additive, fully JVM-local logical pack uses pre-persistence when:

- at least one extension exceeds the 256 KiB inline limit; and
- total staged payload is at least 1 MiB.

The first transaction writes the complete logical extension set as `committed=false`, using one writer token and renewable lease. It does not acquire the repository publication lock. The second, short transaction acquires that lock, validates the prepared group and atomically changes the complete generation to `committed=true`.

Readers continue to select only committed rows. A crash after the first transaction can therefore leave durable but invisible state; token- and lease-based maintenance may reclaim it after expiry. A failed final publication rolls back visibility and performs exact token-scoped cleanup.

## Optional contention policy

Set these Hibernate `SessionFactory` properties to try the contention selector:

```properties
jgit.storage.hibernate.pack.publication_selector=contention-aware
jgit.storage.hibernate.metrics.enabled=true
jgit.storage.hibernate.pack.prepersist_min_payload_bytes=1048576
```

The size threshold is optional and must be at least 262,145 bytes, the first chunked
extension size. The selector uses the configured size threshold when it starts, when
metrics are disabled, while the repository is quiet, and inside an enclosing transaction.
`publication_selector=size` always uses that rule. All-inline, replacement, and
legacy/mixed publications remain direct under either policy.

With metrics enabled, three consecutive high-contention completions can lower the threshold to
the first chunked extension size. A high sample requires another eligible local pack writer overlapping
the final lock attempt, a smoothed overlap count of at least 0.5, and both the observed and
smoothed lock acquisition time to reach the larger of 2 ms and one eighth of the corresponding
publication duration. The smoothed averages give each new sample 25% weight. The overlap check
prevents high database RTT alone from promoting independent writers. The threshold returns to the
size rule after eight quiet completions once smoothed overlap is below 0.5, or after one minute
since the last completion when there is no in-flight eligible publication. Failed publications do
not train the policy.

The policy keeps one tagged repository entry in each of 256 stripes per JVM. It shares observations
between repository handles whose JDBC endpoint, driver, user, schema and catalog settings match,
including explicit Hikari overrides. With a data source, custom connection provider, driver-specific
connection properties or connection initialization SQL, observations are scoped to that session
factory: those settings can change the effective database or schema without changing the URL.
A stripe collision falls back to the size rule while the other repository
has work in flight; an idle entry may be replaced. It never contributes samples to the colliding
repository. The signal does not attempt to count writers in other JVMs.

`HibernateRepository.getPackPublicationPolicySnapshot()` exposes the last path and reason on the
handle, both the fallback and current thresholds, and the recent lock acquisition, publication
duration, overlapping writer and payload averages. The current threshold applies to the next
eligible top-level publication. `getPackPublicationSelectionMetrics()` still reports cumulative
selection and payload byte counters. Both stop recording selections when metrics are disabled.

## Why one MiB remains the default

The threshold is intentionally conservative rather than a universal database constant. Four-thread measurements showed that two-phase publication improves shared-repository contention, while the extra transaction can reduce throughput for independent small writes. One MiB keeps just-over-inline packs on the direct path while retaining lock-free payload transfer for the established 12 MiB large-pack workload.

The [PostgreSQL policy comparison](../evidence/pack-publication-2026-11-07/README.md) measured
a shared-repository gain at eight writers, 768 KiB and roughly 5.8 ms RTT. It did not establish
non-regression across independent repositories or the full payload and RTT matrix.

The [preregistered disk-backed PostgreSQL follow-up](../evidence/publication-paired-2026-11-08/README.md)
retains all five original outcomes on source `5ed8aad0`. Its 24-pair shared
8-writer/5-ms cell measured +38.594% throughput, with a two-sided 95% interval of
+36.151% to +41.082%. Three 256-KiB independent cells passed their corrected −5%
lower-bound test: one writer at 0/50 ms and sixteen writers at 50 ms. The
sixteen-writer/0-ms cell aborted with a Java heap allocation failure after three
pairs. Both policies had sampled heap pressure in that cell, and no completed
acceptance bound is available. A separate GC/JNI diagnosis does not replace the
failed performance study. The selector stays opt-in, the one-MiB default stays
unchanged, and larger independent payloads remain outside this new qualification.

The [fixed four-fork GC/JNI diagnostic](../evidence/publication-gc-diagnostic-2026-11-08/README.md)
subsequently completed under the original JDK 21 and one-GiB heap. Both policies
exhibited hundreds of JNI allocation stalls; full collections returned heap
occupancy to 83–96 MiB. These observations support an allocation-pressure
investigation and do not supply the missing original acceptance result.

The separate [reftable candidate and counterfactual](../evidence/publication-reftable-diagnostic-2026-11-08/README.md)
retain JGit's configured/default logical reftable blocks while keeping pack
alignment unchanged. Its four forks reported 4.37–4.49 million allocated
bytes/publication, versus 6.80–7.15 million in the original diagnostic. One
candidate-source fork still reached the heap ceiling and required full GC.
The runs used different hosts and had different throughput; neither an OOM-free
guarantee nor a policy non-regression result follows from this comparison.
JGit permits the previous alignment recommendation too, and the changed block
size also changes ref-table compaction thresholds. A controlled implementation
comparison is needed to interpret the insertion results. Production retains
the existing one-MiB alignment: the candidate also needs compaction and read
coverage before promotion.

### Independent writers on JDK 25

Select `publication-jdk25-nonregression` in the Performance Investigations
workflow to run the separate `independent-16w-0ms-jdk25` coordinate. It uses
Temurin 25.0.5+8 with G1 and the released JGit selected by the project's POM.
[Region pinning for G1](https://openjdk.org/jeps/423) lets G1 collect while JNI
critical regions are active. The original JDK 21 cell remains an incomplete
study with its own source, protocol and artifacts.

The new study fixes 16 fresh-JVM pairs on one runner, alternating which policy
runs first. It retains the 256 MiB initial and 1 GiB maximum heap, 16 independent
writers, 256 KiB + 257-byte payloads, the stateful writer, and disk-backed
PostgreSQL 17.10 with Hikari and no added RTT. Each fork has two three-second
warm-ups and three five-second measurement iterations.

The JDK 25 study builds on main with JGit 7.8.1. The earlier study used
JGit 7.8.0. The paired effect compares publication policies within the JDK 25
run, where both policies use the same dependencies.

The validator requires all 32 forks and uses the mean paired log-throughput
ratio. Non-regression requires the one-sided 95% Student-t lower bound to exceed
−5%. The workflow retains unfavorable and incomplete runs. The result applies
to this runtime and workload, with latency, heap and path selection reported
as secondary observations.


[Measured JDK 25 outcome](../evidence/open-performance-issues-2026-11-09.md#independent-publication-on-jdk-25)

### Independent 16 MiB publications by connection pool

Select `publication-pool-nonregression` in the Performance Investigations
workflow to compare the size rule and contention-aware policy with four
independent writers, 16 MiB + 257-byte payloads and 20 ms added RTT.
Separate jobs use Hibernate's built-in PostgreSQL pool and HikariCP. Each
job runs 16 fresh-JVM pairs on Temurin 25.0.5+8, with G1 and a 1 GiB heap,
against disk-backed PostgreSQL 17.10. Policy order alternates by pair.

The validator requires all 32 forks per pool and checks the executed
connection provider, payload, JVM and paired order. A pool qualifies when
its one-sided 97.5% lower bound exceeds the −5% throughput margin. The two
bounds control the family-wise error at 5%. The artifacts retain original
JMH results, publication paths, transaction counts, latency, allocation
and heap observations for both policies.

On [17 November 2026](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/44017109307),
both pools met the −5% margin. Changes compare the contention policy with
the default size rule across 16 pairs per pool.

| PostgreSQL pool | Median RTT | Throughput change | One-sided 97.5% lower bound |
| --- | ---: | ---: | ---: |
| HikariCP | 20.80 ms | +0.41% | −2.73% |
| Hibernate built-in | 20.94 ms | −0.23% | −4.73% |

The [validator summaries](../evidence/publication-pools-2026-11-17.json)
preserve the full precision, source revision and archive links. These results
establish non-regression for this workload only. They leave the 128 MiB
workload, other writer and RTT combinations and the incomplete JDK 21
comparison open. The size rule remains the default.

### Heap sizing for a 128 MiB comparison

[ConcurrentPublicationBenchmark](../../jgit-storage-hibernate-benchmarks/src/main/java/io/github/carstenartur/jgit/storage/hibernate/benchmark/ConcurrentPublicationBenchmark.java)
retains a separate `byte[]` of 128 MiB + 257 bytes per writer for the entire
trial at this payload size. Eight writers require 1 GiB + 2,056 bytes for the
input alone, and sixteen require 2 GiB + 4,112 bytes. These lower bounds
exclude array headers, repository state and temporary buffers.

The [paired runner](../../jgit-storage-hibernate-benchmarks/src/test/java/io/github/carstenartur/jgit/storage/hibernate/benchmark/PackPublicationPairedBenchmarkIT.java)
currently fixes `-Xmx1024m` and has no 128 MiB comparison. Before timing
eight or sixteen writers at that payload, define a separate protocol with
a larger fixed heap for both policies and check that all writers can run
concurrently. Keep the existing 1 GiB results separate.

## Publication safety

Any tuning must preserve these invariants:

- no successful acknowledgement before the authoritative database commit;
- no partial logical-pack visibility;
- no unlocked replacement interval;
- bounded unpublished-state cleanup;
- independent repositories remain able to write concurrently.
