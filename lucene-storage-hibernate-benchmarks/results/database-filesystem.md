# Lucene on PostgreSQL, SQL Server and the local filesystem

[Run 52342837575](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52342837575)
used [one benchmark JAR](https://github.com/carstenartur/jgit-storage-hibernate/commit/56499e04c026b8804fc708124a17a5db97601bb5)
with one on-disk fixture. [Raw JMH samples and memory counters](database-filesystem.json)
are grouped by trial. The in-memory directory and embedded databases were excluded.

**For a RAM-constrained deployment with writable local storage, MMapDirectory
is the best starting point in this test.** It had the lowest mean time for
text and vector search, with less than 7 MiB of application heap after GC.
NIOFSDirectory used less process RSS but also benefited from a fully resident
file cache. If indexes must live in an existing relational database, the
64 MiB cache performed well for these vectors. Under cache pressure PostgreSQL
had lower latency than SQL Server on this runner. Check the actual working
set before sizing each active directory.

## 131,072 documents, 512 MiB search heap limit

The 42.21 MiB index occupied 42.27 MiB in resident filesystem pages at
sample time. Eight vector queries touched 38.64 MiB of distinct physical
blocks. The text queries touched only 768 KiB. Each search used a warm
reader unless the opening cost was explicitly measured.

### Local KNN latency

| Backend | Shared block cache | Mean (ms) | Median (ms) | Mean vs MMap | Each fork mean (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| MMapDirectory | OS | 1.23 | 1.22 | 1.00× | 1.37 / 1.10 |
| NIOFSDirectory | OS | 3.44 | 2.99 | 2.79× | 3.97 / 2.91 |
| PostgreSQL | 32 MiB | 17.98 | 17.61 | 14.58× | 18.17 / 17.79 |
| PostgreSQL | 64 MiB | 2.18 | 1.78 | 1.77× | 1.86 / 2.51 |
| SQL Server | 32 MiB | 39.40 | 38.99 | 31.94× | 39.17 / 39.62 |
| SQL Server | 64 MiB | 1.80 | 1.74 | 1.46× | 1.65 / 1.95 |

MMap was fastest for vector search. With a 64 MiB shared cache both
database backends were faster than NIO and slower than MMap. The mean
for PostgreSQL varied from 1.86 to 2.51 ms across forks. The small
difference between database backends with this cache size is weak evidence
for choosing a database.

### Local text search and writes

These are arithmetic means. Database directories used 32 MiB caches.

| Operation | MMap | NIO | PostgreSQL | SQL Server |
| --- | ---: | ---: | ---: | ---: |
| Term on reused reader (µs) | 18.43 | 47.34 | 24.88 | 24.94 |
| Open, query and close (ms) | 4.02 | 2.91 | 5.36 | 9.18 |
| Replace and commit 8,192 documents (ms) | 975.58 | 957.53 | 1101.79 | 1207.26 |

Compared with MMap, the full replacement and commit took 13% longer on
PostgreSQL and 24% longer on SQL Server. Reusing an open reader mattered on
every backend. The two database engines took about 25 µs per term search,
compared with 18 µs for MMap and 47 µs for NIO.

### KNN with 2 ms added database latency

| Backend | Cache | Local (ms) | With added delay (ms) | JDBC probe with delay (ms) |
| --- | ---: | ---: | ---: | ---: |
| PostgreSQL | 32 MiB | 17.98 | 60.22 | 2.209 |
| PostgreSQL | 64 MiB | 2.18 | 2.69 | 2.160 |
| SQL Server | 32 MiB | 39.40 | 80.40 | 2.444 |
| SQL Server | 64 MiB | 1.80 | 1.75 | 2.436 |

Each database's outgoing service interface received 2 ms of fixed delay
in a separate control. The local filesystem has no such network leg.
The JDBC probe is the median of nine `select 1` calls after three warmups.
The 32 MiB runs repeatedly needed the database during search. With 64 MiB,
the shared cache could retain the whole fixture. The small change from
1.80 to 1.75 ms does not indicate a benefit from latency.

### Memory at the end of local KNN

| Backend | Cache (MiB) | JVM RSS (MiB) | Heap after GC (MiB) | Resident index files (MiB) | DB container (MiB) |
| --- | ---: | ---: | ---: | ---: | ---: |
| MMapDirectory | OS | 136.5–145.5 | 6.5–6.6 | 42.3 | — |
| NIOFSDirectory | OS | 112.6–115.1 | 6.4–6.5 | 42.3 | — |
| PostgreSQL | 32 | 307.0–331.5 | 48.1–48.2 | — | 214.0–478.5 |
| PostgreSQL | 64 | 260.9–261.8 | 56.0–56.9 | — | 351.2–572.0 |
| SQL Server | 32 | 318.4–319.5 | 48.3 | — | 685.0–734.2 |
| SQL Server | 64 | 259.4–266.7 | 56.1–56.2 | — | 725.9–734.8 |

Before the first trial, the PostgreSQL container used 72.6 MiB and the
SQL Server container 615.6 MiB. Both stayed up across all trials. Their
later readings include accumulated database and filesystem caches. Do not
attribute their full size or their growth to one index.

Increasing the cache from 32 to 64 MiB raised the observed live heap by
about 8 MiB for each database, yet the JVM resident size fell in this run.
PostgreSQL's Java client committed 172–195 MiB of heap in the 32 MiB runs
and 116–117 MiB in the 64 MiB runs. The cache budget alone does not predict
the process footprint.

## Reading the memory columns

- The table shows the range of the two end-of-trial observations per
  configuration. JVM RSS comes from `VmRSS` before an explicit GC request,
  with the index and reader still open. The raw data also include
  proportional set size and peak RSS during process setup and measurement.
  The after-GC column is a heap usage estimate after the request. This
  diagnostic happens after all timed iterations.
- For local files, `fincore` counts resident pages of the target directory.
  The Linux page cache has no 32 or 64 MiB limit in this experiment. Mapped
  pages can also appear in JVM RSS. Adding RSS and resident file size can
  double count the same RAM.
- The database column reads the service container's cgroup v2
  `memory.current`, including server processes, shared memory and charged
  file cache. The raw data include `anon`, `file` and `shmem`. The latter
  overlaps `file`. No database ran inside the benchmark JVM.
- The reference index was built in a separate process. The search process
  opened it through NIO only for copying and result checks. Its cached
  source pages and unrelated host activity are outside the target-file
  count. Process and container snapshots do not measure total host cost.

## Method and limits

- All trials ran sequentially on Ubuntu 26.04, ext4, Lucene 9.12.3,
  PostgreSQL 17.12 and SQL Server 2022 CU20. The Java forks used JDK 25,
  G1, one JMH worker, two active processors and a 96–512 MiB Java heap.
  The heap ceiling excludes JVM native memory, mapped files and the databases.
- The two services ran in separate local containers capped at 3 GiB and two
  CPUs each. SQL Server Developer had a 2,048 MiB internal memory limit.
  Both services used ordinary databases, with a new isolated index namespace
  per trial. SQL Server used an encrypted JDBC connection. The harness
  left database durability settings unchanged.
- The reference builder used a separate JVM and `NIOFSDirectory`. The runner checked
  the file digests before each trial and at the end. Each search fork copied
  the same index and checked counts, top ten IDs and scores against the
  reference before timing.
  The index contains 131,072 synthetic commit messages with 64-dimensional
  float vectors. Query results were not cached by Lucene.
- Database searches used `HibernateDirectory.openReader()` snapshots.
  The filesystem trials used ordinary Lucene readers over local files.
  The database cache setting limits retained block payloads per directory.
  The OS manages filesystem residency independently. The nominal cache
  parameter in filesystem JSON rows has no effect on these readers.
- Local KNN used two forks in reversed order, eight warmups and sixteen
  single-shot measurements per fork. The eight distinct vectors were reused.
  The added-delay controls used one fork per configuration. Opening a reader
  included a term query and closing it, with the same warmup and measurement
  counts in a single fork. Reused-reader text search used one fork with three
  300 ms warmups and five 500 ms averages.
- A separate write trial built 8,192 new documents from the same seed on
  each backend, then replaced the index and committed, with two single-shot
  warmups and five measurements. Construction of the input document list
  was outside the timer. Indexing and commit were inside it. The batch ID
  and count were verified after timing. This is a full replacement and
  does not measure small incremental updates.
- The OS and database caches stayed warm. Results describe this corpus
  and a single worker. Repeated queries can favor residency. Cold starts,
  other tenants, network contention and production latency percentiles
  require separate experiments. Small timing differences may be noise.

### Limit of this comparison

A [separate attempt with 262,144 documents](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52343634048)
reached its five-minute job limit while building the reference index in a
separate JVM. No search fork with the planned 256 MiB heap ran. This gives
no evidence of an out-of-memory failure or of backend performance at that size.

## Repeat on a dedicated host

Use two disposable, empty databases named `lucene`. Create them before
starting the benchmark. The harness uses Hibernate schema update and can
leave tables behind. For PostgreSQL set `LUCENE_PG_URL`, `LUCENE_PG_USER`
and `LUCENE_PG_PASSWORD`. For SQL Server set `LUCENE_MSSQL_URL`,
`LUCENE_MSSQL_USER` and `LUCENE_MSSQL_PASSWORD`. Keep credentials outside
the command line. The `lucene-mssql` profile adds the SQL Server driver only
to the benchmark module. JDK 25 and Maven 3.9+ are required to build.

The [job definition](https://github.com/carstenartur/jgit-storage-hibernate/blob/56499e04c026b8804fc708124a17a5db97601bb5/.github/workflows/lucene-hibernate-trial.yml)
records service images, limits, fork order, latency injection and all commands.
For a local KNN comparison the following Bash commands use the same read
workload. Run from the repository root. Set `PG_GROUP` and `MSSQL_GROUP`
to each server's cgroup v2 directory under `/sys/fs/cgroup` on Linux for
optional server memory counters. Leave them unset for remote servers.

```bash
set -eu
mvn -B -ntp -Plucene-mssql -pl lucene-storage-hibernate-benchmarks -am \
  -Dmaven.test.skip=true -Djacoco.skip=true package
harness="$PWD/lucene-storage-hibernate-benchmarks/target/benchmarks.jar"
work=$(mktemp -d)
export LUCENE_REFERENCE_PATH="$work/fixture" LUCENE_MEASURE_RAM=true
jvm="-Xms96m -Xmx512m -XX:ActiveProcessorCount=2 -XX:+UseG1GC"
java $jvm -cp "$harness" io.github.carstenartur.lucene.benchmark.ReferenceIndex \
  "$LUCENE_REFERENCE_PATH" 131072
compare_knn() {
    local backend=$1 cache=$2 snapshot=$3 label=$4
    export LUCENE_DB_CGROUP=${5:-}
    export LUCENE_REQUIRE_OVERSIZE=false
    if [[ $cache == 33554432 ]]; then export LUCENE_REQUIRE_OVERSIZE=true; fi
    java -jar "$harness" '.*[.]knn$' -jvmArgs "$jvm" -foe true -t 1 -f 1 \
      -p backend="$backend" -p snapshot="$snapshot" -p documents=131072 \
      -p cacheBytes="$cache" -p blockSize=32768 -p vectorQueries=8 \
      -bm ss -wi 8 -i 16 -rf json -rff "$work/$backend-$cache-$label.json"
}
compare_knn MMAP     33554432 false first
compare_knn POSTGRES 33554432 true  first "${PG_GROUP:-}"
compare_knn MSSQL    33554432 true  first "${MSSQL_GROUP:-}"
compare_knn NIO      33554432 false first
compare_knn MSSQL    67108864 true  first "${MSSQL_GROUP:-}"
compare_knn POSTGRES 67108864 true  first "${PG_GROUP:-}"
compare_knn NIO      33554432 false second
compare_knn MSSQL    33554432 true  second "${MSSQL_GROUP:-}"
compare_knn POSTGRES 33554432 true  second "${PG_GROUP:-}"
compare_knn MMAP     33554432 false second
compare_knn POSTGRES 67108864 true  second "${PG_GROUP:-}"
compare_knn MSSQL    67108864 true  second "${MSSQL_GROUP:-}"
```

The timing files and reference index remain in `$work`. Save console
output alongside JMH JSON to retain the separate `LUCENE_MEMORY` lines.
On Linux these include process counters from `/proc`, file residency
from `fincore` if installed, and optional cgroup readings. A value of
`-1` means the metric is unavailable.
