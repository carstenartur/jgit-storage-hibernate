# Ranked export and pack publication on JGit 8.0

The [larger follow-up](follow-up/README.md) covers a million ranked hits, 32 MiB
windows for 512 MiB publications and paired writes to a shared repository.

Local diagnostics on 1 January 2027 used the production code from
[8c01892](https://github.com/carstenartur/jgit-storage-hibernate/commit/8c018925bf4d4c5683434257c9b434a4f06bb6ff),
JGit 8.0.0.202612020050-r, Zulu OpenJDK 25.0.5.1, Hibernate ORM 7.4.18.Final
and PostgreSQL 17.10 on loopback with ext4 storage. The host was shared and
other tests overlapped some runs. These are correctness and resource probes.
Use the paired studies in the [performance report](../../performance-status.md)
for statistical conclusions. All three production defaults stay unchanged.

## Ranked export (#230)

The [standalone comparison](../../../reproducers/hibernate-search-ranked-scroll/README.md#compare-a-fixed-reader-with-the-released-scroll)
uses Hibernate Search 8.4.2.Final and Lucene 9.12.3 with a 768 MiB heap.
The table reports maximum sampled live FieldDoc counts from the
[histograms summarized by phase](retained.csv).

| Documents | Chunk | Released scroll | Fixed reader |
|---:|---:|---:|---:|
| 8,192 | 128 | 4,096 | 128 |
| 8,192 | 512 | 4,096 | 512 |
| 65,536 | 128 | 32,768 | 128 |
| 65,536 | 512 | 32,768 | 512 |

All eight traversals returned to zero sampled hits after close. The fixture
checks every ID, timestamp and nullable author, session balance, zero entity
loads and zero prepared statements. The fixed reader also excludes a newly
indexed match that sorts after the first page. A separate live query sees it.
The single-tenant fixture uses default scoring. It cannot certify production
tenant filters, custom similarity, full heap consumption or acceptable latency
for a million broad matches. The [earlier larger-page study](../open-performance-issues-2026-11-09.md#history-export-with-a-larger-ranked-page)
shows why repeated searches need separate timing.

## Staging and rollback (#189)

The [four-writer transfer](trials.csv) uses one 16 MiB + 257 byte fixture,
16 MiB windows, no artificial latency and one sample per mode without warmup.
The measured median round trip was 1.84 ms. Each writer reread the entire
payload. The aggregate window bounds were 64 MiB for synchronous writes and
128 MiB for the two reader modes. The [timeline](timeline.csv) shows less
than one millisecond of read/write overlap per pipeline mode. The differing
wall times therefore cannot be attributed to overlap alone.

The six [single-writer rollback observations](rollback.csv) cover reader
and JDBC failures after the first 16 chunks were flushed. Each left zero
packs and zero chunks. A separate HSQLDB test synchronizes two independent
repositories after transfer and fails one transaction. It checks the other
ref and payload after a cold reopen across both publication policies and all
three transfer modes.

Run the [native staging tests](../../operations/staging-pipeline-evidence.md)
with the property prefix `jgit.storage.benchmark.staging-pipeline`, zero
warmups, one repeat and the sizes above. The raw transfer test uses
`enabled=true` and `writers=4`. Its times end at transaction commit.

The separate [512 MiB + 257 byte publication](git-publication.csv) used one
writer, a 16 MiB window, Serial GC, four active processors, a 512 MiB maximum
heap and 32 MiB PostgreSQL shared buffers. Set `git_publication.enabled=true`
for this test. All three modes published the same commit, tree and blob,
verified the durable ref, reopened the blob after resetting the block cache
and checked its complete SHA-256 digest. The measured interval starts before
insertion and ends after the ref commit. It excludes verification and network
protocol negotiation.

| Mode | Seconds | Allocated bytes | Retained windows |
|---|---:|---:|---:|
| Synchronous | 43.13 | 1,648,635,240 | 1 |
| Virtual reader | 45.51 | 1,114,821,920 | 2 |
| Platform reader | 46.13 | 1,114,001,432 | 2 |

Both pipelines allocated less and took longer in this single sample.
Keep the synchronous writer. Two earlier 32 MiB window processes were killed
before a complete result, including one with a 768 MiB heap. The cause was
not established. This smaller-window result cannot qualify those attempts.
A temporary filesystem also filled during preliminary transfer and histogram
collection. The retained transfer results use a separate disk-backed database
and staging directory. Incomplete runs are excluded from the tables.

## Independent publication (#161)

Two JMH 1.37 diagnostics exercised the released JGit 8.0 dependency on G1
with a fixed 1 GiB heap. Both used independent repositories, stateful writes,
one fresh fork per policy, one warmup iteration, one-second requested iterations,
no added latency and the GC profiler. The large operations ran longer than
the requested interval. Each policy completed every requested iteration.

| Raw JMH data | Writers | Pool | Iterations | Policy | Ops/s | Allocated bytes/op | Direct / pre-persisted selections |
|---|---:|---|---:|---|---:|---:|---:|
| [256 KiB + 257 B](independent-16.json) | 16 | Built-in | 3 | Size | 24.784 | 5,142,261 | 366 / 0 |
| [256 KiB + 257 B](independent-16.json) | 16 | Built-in | 3 | Contention-aware | 31.749 | 5,184,372 | 378 / 0 |
| [128 MiB + 257 B](independent-128m.json) | 1 | HikariCP | 2 | Size | 0.0823 | 545,993,384 | 2 / 2 |
| [128 MiB + 257 B](independent-128m.json) | 1 | HikariCP | 2 | Contention-aware | 0.0843 | 545,994,060 | 2 / 2 |

The counters count transaction path selections, which can include several
selections per Git operation. Both policies used the same mix of paths at
each size. With fixed order and only one fork per policy, these rates cannot
establish a performance benefit or satisfy a non-regression margin. No fork
exhausted its heap. The original JDK 21 failure remains in the historical
study. Allocated bytes per operation measure churn rather than live heap.

For reproduction, run `ConcurrentPublicationBenchmark.publishToDifferentRepositories`
with `-p deployment=loopback -p publicationPolicy=size,contention-aware -f 1 -wi 1 -w 1s -r 1s -prof gc`
and a disposable local PostgreSQL connection file as described by
`BenchmarkConnectionProperties`. Set the child JVM options to
`-Xms1g -Xmx1g -XX:+UseG1GC` and supply the file via
`-Djgit.storage.benchmark.connection-properties-file`. The two additional
argument sets were `-p backend=postgresql -p payloadMiB=0 -t 16 -i 3` and
`-p backend=postgresql-hikari -p payloadMiB=128 -t 1 -i 2`.

The H2 regression test starts with three controlled contention observations.
It publishes thirteen distinct 768 KiB blobs, checks the bytes, and verifies
that quiet commits return the selector to direct publication at the default
threshold. It reconciles the transaction counts against selection deltas
after repository initialization.
