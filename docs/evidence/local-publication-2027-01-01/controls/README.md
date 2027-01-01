# Ranked cursor lifetime and publication controls

These local checks extend the [million-hit and shared-writer study](../follow-up/README.md).
They leave the production cursor, synchronous writer and size policy in place.
Publication tests used [the JGit 8 checkout](https://github.com/carstenartur/jgit-storage-hibernate/commit/968b2f1328425e5a42add3ac84529e194ee7f114),
Zulu JDK 25.0.5.1 with three active processors and a disposable PostgreSQL
17.10 cluster on loopback with ext4 storage, 48 MiB shared buffers and
a 512 MiB max_wal_size setting. The host was shared. These
measurements cannot qualify a 5% non-regression margin.

## Local Git publication with a 32 MiB window (#189)

One writer inserted a 128 MiB + 257 byte payload through durable ref commit.
Each reader ran once for warmup. Rotating the starting mode across three
measured rounds put every mode in each position once. Times exclude the
subsequent cache reset, ref and tree checks and complete blob digest verification.
All nine trials passed those checks with the same commit and blob IDs. PostgreSQL
reported positive WAL movement throughout.

| Mode | Round 1 (s) | Round 2 (s) | Round 3 (s) | Paired time change | Median allocated bytes |
|---|---:|---:|---:|---:|---:|
| Synchronous | 13.67 | 15.40 | 16.61 | Reference | 406,801,808 |
| Virtual thread | 14.39 | 11.99 | 22.84 | +4.04% | 339,590,264 |
| Platform thread | 14.99 | 12.83 | 16.93 | −2.34% | 339,735,048 |

The time change uses the geometric mean of within-round ratios to synchronous
publication. Both pipelines won only the second round. Their lower allocation
counts measure reduced churn. They still retained two windows versus one
synchronously. The sum of peak heap pool values can exceed the heap cap
because the pools can peak at different times.

Run `StagedChunkPipelineEvidenceTest#recordsPostgresqlGitPublicationEvidence`
with the [disposable database setup](../README.md#staging-and-rollback-189),
a 448 MiB maximum heap, `-XX:TieredStopAtLevel=1` and the following properties
under `jgit.storage.benchmark.staging-pipeline.`:
`git_publication.enabled=true`, `payload_mib=128`, `window_mib=32`, `writers=1`,
`warmups=1`, `repeats=3`. No artificial delay or read pacing was applied.
See the [measurements](git-publication.csv), [configuration](git-publication.properties)
and [database counters](git-publication-telemetry.ndjson).

## Closing ranked results before exhaustion (#230)

The [probe](../../../../reproducers/hibernate-search-ranked-scroll/README.md#close-a-ranked-cursor-before-exhaustion)
now supports early close on both paths. At 257 hits per page the continuation
anchor cuts through groups of four equal timestamps. Each run checked
the ordered prefix including object IDs, full-precision times and null authors.
The fixed reader also observed a concurrent insertion via a separate live
query. Only the complete traversal proves exclusion of the new tail hit.

| Documents | Page size | Close after | Rows read | Peak sampled FieldDoc, SearchScroll | Peak sampled FieldDoc, fixed reader |
|---:|---:|---|---:|---:|---:|
| 10,000 | 257 | First page | 257 | 1,028 | 257 |
| 10,000 | 257 | Page 17 | 4,369 | 4,112 | 257 |
| 10,000 | 257 | Exhaustion | 10,000 | 4,112 | 257 |
| 65,537 | 257 | Exhaustion | 65,537 | 32,896 | 257 |
| 100,000 | 1,000 | Exhaustion | 100,000 | 40,000 | 1,000 |
| 100,000 | 4,093 | Exhaustion | 100,000 | 50,884 | 4,093 |

All twelve [runs](ranked.csv) returned to zero live FieldDoc instances after
close, balanced session counts and recorded zero SQL statements and entity
loads. Session counts include indexing and the separate write. Each row of
the CSV repeats the lifecycle totals for its run. The two 65,537-hit runs preceded
the early-close change and used a 768 MiB heap. The ten new runs used
384 MiB. All used Hibernate Search 8.4.2.Final, ORM 7.4.18.Final and Lucene
9.12.3 with JVM options `-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1`.
Histogram collection forces GC. The samples measure retained ranked hits
only. They cannot establish total memory use, throughput, interruption
handling or safe tenant filtering in the native Lucene path.

## Four independent repositories at 768 KiB + 257 bytes (#161)

This control asks whether the adaptive selector chooses pre-persistence
when four writers have independent repository locks. Both policies stayed
on the direct path in **every measured iteration**. The size policy recorded
2,220 direct selections across 1,110 operations. The contention-aware policy
recorded 2,792 across 1,396. Both recorded zero pre-persisted selections
and zero unlocked pack-write transactions. Multiple selections can occur
within one Git operation.

| Pair | First policy | Size (ops/s) | Contention-aware (ops/s) |
|---:|---|---:|---:|
| 1 | Size | 8.333 | 17.017 |
| 2 | Contention-aware | 9.467 | 15.971 |
| 3 | Size | 16.312 | 30.430 |
| 4 | Contention-aware | 26.145 | 13.462 |
| 5 | Size | 13.146 | 9.358 |
| 6 | Contention-aware | 9.262 | 20.331 |

Each cell averages the four JMH iteration rates in [independent.csv](independent.csv).
The geometric mean of the six within-pair throughput ratios was 1.315.
Individual ratios ranged from 0.515 to 2.195 with the same publication
path. This variation precludes attributing the difference to pre-persistence
or comparing absolute rates with the earlier shared-repository experiment.

Use the [local connection setup](../README.md#independent-publication-161)
and JMH 1.37 with `ConcurrentPublicationBenchmark.publishToDifferentRepositories`.
Run six pairs, reversing policy order on even pairs. Use the same connection
file for both forks and a dedicated disposable database. Each fork creates
and drops its schema. Use these JMH options and pass the connection file
property together with `-Xms192m -Xmx288m -XX:ActiveProcessorCount=3 -XX:+UseG1GC`
to each child JVM.

```sh
-p backend=postgresql -p deployment=loopback -p payloadKiB=768 -t 4 \
-p publicationPolicy=size,contention-aware -f 1 -wi 2 -w 3s -i 4 -r 3s \
-prof gc -foe true -rf json -rff pair-1.json
```

A separate [pilot](pilot.csv) used 384 MiB initial and 512 MiB maximum heap.
Two pairs finished. In pair three the size fork recorded 14.168, 10.979,
7.955 and 9.562 ops/s. The contention-aware fork recorded 11.195 and
8.538 ops/s before exit 137 during iteration three. The exit code alone
does not identify the cause. The pilot stopped there. None of its results
enter the reduced-heap series. The earlier JDK 21 failure remains unresolved.
