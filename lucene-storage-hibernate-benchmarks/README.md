# Lucene Directory JMH comparison

## Database or local filesystem

For a deployment decision, start with the [PostgreSQL, SQL Server and local
filesystem comparison](results/database-filesystem.md). It covers the
same disk-backed reference index under a fixed JVM heap limit. It reports
application memory and database memory separately. The in-memory backends
remain optional controls for development.

## Vector search with a fixed cache

[First paired experiment](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52338198305) on PostgreSQL 17,
Lucene 9.12.3 and JDK 25. The [baseline](https://github.com/carstenartur/jgit-storage-hibernate/commit/ec00e0df0b180adc9d49018345087b9f2935a2da)
and [first candidate](https://github.com/carstenartur/jgit-storage-hibernate/commit/488641203796b8b688c2d6638a8e69aff9f62cfe)
used the same JMH harness, JVM options, 32 MiB shared payload cache, 32 KiB
storage blocks and 2 ms added delay on database egress. Each fork checked
the loaded storage JAR digest. The runner built one 131,072-document index,
verified checksums before each copy and checked them again at the end.
The database directory used a fresh namespace per fork.

The runner executed baseline, candidate, candidate, baseline. Each trial
used one worker, three single-shot warmups and eight timed KNN queries
on a reused snapshot reader. The query cache was off. The harness checked
hit counts, top ten IDs and scores against the in-memory reference before
timing. Every trial searched the same eight query vectors in the same order.
Initial indexing and reader startup are outside the measured operation.

A [second experiment](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52339240611)
compared the same baseline with [windows and a different eviction policy](https://github.com/carstenartur/jgit-storage-hibernate/commit/431c1f7fc7a82cbf774c5e32bb522b9bbd2798d4).
It ran the baseline first and the new version second on a different runner.
The two jobs built separate fixtures from the same seed. Compare revisions
within each job. See the [samples and per-query traffic](results/vector-cache.json).
The bytes received include PostgreSQL wire overhead. Time and traffic are
per query. No batch contains more than one query.

| Trial and version | Mean (ms) | Median (ms) | Mean SQL statements | Mean received (MiB) |
| --- | ---: | ---: | ---: | ---: |
| 1 · Original | 805.05 | 767.78 | 346.63 | 11.33 |
| 1 · Aligned windows | 259.91 | 259.56 | 99.25 | 39.69 |
| 2 · Original | 804.72 | 759.99 | 346.63 | 11.33 |
| 2 · Aligned windows with cross-file eviction | 68.56 | 63.71 | 22.50 | 10.00 |

Each job used an index of 42.21 MiB. The vector queries touched 38.64 MiB
of distinct block data across the rotation. The first experiment cut mean
latency by 67.7%, but it also increased incoming traffic by a factor of 3.5.
The extra traffic is consistent with strict LRU repeatedly evicting
windows just before a search revisits their segments.

The second policy keeps the same byte budget and bounds the search for
an eviction candidate. During repeated access to one file, it can reuse
space from a different recently visited file. It still evicts the oldest
entry periodically. The [directory guide](../lucene-storage-hibernate/README.md#vector-reads-under-cache-pressure)
describes the limits and fallback behavior.

Compared with the original code on the second runner, mean time fell
91.5%, statement count fell 93.5% and received bytes fell 11.8%.
The baseline took 518.56–1,287.11 ms and the revised code took 59.53–89.41 ms.
Median JDBC probe times were 2.482 and 2.413 ms respectively. The second
experiment used one fork per version and a fixed order. The results describe
a warm, repeated query rotation on a single worker. They do not predict
tail latency, sparse reads across much larger files or multi-user throughput.
The cache limit covers retained block payloads. Transient ORM results,
inline data and Lucene buffers use additional memory.

### Repeat the paired experiment

Use the [recorded commands](https://github.com/carstenartur/jgit-storage-hibernate/blob/431c1f7fc7a82cbf774c5e32bb522b9bbd2798d4/.github/workflows/lucene-hibernate-trial.yml)
or first define `harness` and `run_variant` from the [two-JAR instructions](#compare-two-storage-revisions-under-cache-pressure). Set the database delay on the disposable
PostgreSQL service, then use a new temporary directory for the shared
fixture. The reference builder refuses to overwrite an existing directory.
`LUCENE_TRACE_POSTGRES=true` enables the Hibernate statement inspector and
pgjdbc socket meter in the benchmark module only. Its per-iteration totals
include incoming protocol overhead on the fork's database connections.
Use the same settings for both versions.

```bash
export LUCENE_REFERENCE_PATH="$(mktemp -d)/fixture"
java -cp "$harness" io.github.carstenartur.lucene.benchmark.ReferenceIndex \
    "$LUCENE_REFERENCE_PATH" 131072
export LUCENE_TRACE_POSTGRES=true LUCENE_REQUIRE_OVERSIZE=true LUCENE_MIN_RTT_MS=1.5
common=(-foe true -t 1 -f 1 -bm ss -wi 3 -i 8 -p backend=POSTGRES
        -p documents=131072 -p blockSize=32768 -p cacheBytes=33554432
        -p vectorQueries=8 -p snapshot=true -rf json)
run_variant "$BEFORE_JAR" baseline-1 '.*knn$'
run_variant "$AFTER_JAR" candidate-1 '.*knn$'
# Optional reverse order for the two-pair protocol of trial 1
run_variant "$AFTER_JAR" candidate-2 '.*knn$'
run_variant "$BEFORE_JAR" baseline-2 '.*knn$'
unset LUCENE_REFERENCE_PATH LUCENE_TRACE_POSTGRES LUCENE_REQUIRE_OVERSIZE LUCENE_MIN_RTT_MS
```

## PostgreSQL under cache pressure

The following earlier trials predate the vector window changes.

[Paired trial 52331001416](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52331001416)
ran [one harness](https://github.com/carstenartur/jgit-storage-hibernate/blob/24a93b7673a8d46f0f84c9ad6eb3398d82446f26/.github/workflows/lucene-hibernate-trial.yml)
on Ubuntu 26.04, Temurin 25.0.5, Lucene 9.12.3 and PostgreSQL 17.
Each fork checked the storage JAR digest. The [samples and per-fork checks](results/postgresql-lucene.json)
include both revisions, the query footprints and the measured median JDBC latency.
Values below are arithmetic means. Lower is faster.

The reference index holds 8,192 synthetic commit messages with 64-dimensional
vectors. Of 2,727,296 total bytes, 2,726,212 used blocks. The eight term
queries touched 98,304 distinct block bytes and the eight vector queries
touched 2,529,604. The latter is 2.41 times the 1 MiB block cache. This is a
small index under deliberate cache pressure. The earlier 32 MiB cache could
hold this entire dataset. Each block is 32 KiB.

| Workload | Local baseline | Local candidate | +2 ms baseline | +2 ms candidate |
| --- | ---: | ---: | ---: | ---: |
| Open, query and close, standard reader (ms) | 8.86 | 8.16 | 30.56 | 31.68 |
| Open, query and close, snapshot (ms) | — | 7.55 | — | 20.89 |
| Term on reused reader (µs) | 10.68 | 10.16 | 9.59 | 10.40 |
| KNN on reused reader (ms) | 52.59 | 62.54 | 461.43 | 470.81 |
| Replace and commit directly (ms) | 1,461.74 | 1,484.49 | 2,139.15 | 1,977.41 |
| Replace and commit with NRT cache (ms) | 1,447.86 | 1,324.13 | 1,893.28 | 1,949.77 |

The baseline is [4739925](https://github.com/carstenartur/jgit-storage-hibernate/commit/4739925d04451bdd4d6a1df9c234ff20842383c8).
The candidate is [24a93b7](https://github.com/carstenartur/jgit-storage-hibernate/commit/24a93b7673a8d46f0f84c9ad6eb3398d82446f26),
before the follow-up fixes for copy cancellation and snapshot retries. Reused
readers use the standard API on the baseline and the snapshot API on the
candidate. The NRT cache has separate 8 MiB per-merge and 16 MiB total limits.

- With the delay, the snapshot took 31.6% less time to open, query and close
  than the baseline, and 34.1% less than the same revision's standard reader.
  Local snapshot timings include one 19.86 ms sample. The median was 5.95 ms.
- The direct writer took 7.6% less time with the delay and 1.6% more locally.
  With the NRT cache it took 8.5% less time locally and 3.0% more with the
  delay. The one-transaction copy test verifies a reduction in connection
  requests. The end-to-end timing includes index construction and has no
  consistent win across configurations.
- KNN became slower on this workload. Metadata batching cannot avoid the
  repeated data fetches of a vector working set larger than the cache.

The runner executed the baseline first locally and reversed the order for
the delayed network. Each cell used one fork and one worker. Single-shot
measurements used three warmups and eight samples. The term test used
two 300 ms warmups and four 500 ms averages. A fixed 2 ms delay on PostgreSQL
egress raised per-fork median `select 1` from 0.147–0.318 ms to 2.251–2.378 ms.
This models extra round-trip time with no concurrent load, packet loss or
deliberate jitter. Small differences in one fork should be rechecked on the
deployment hardware.

### Size the vector cache

[Control trial 52332269121](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52332269121)
used the [revised storage code and the same JMH harness](https://github.com/carstenartur/jgit-storage-hibernate/blob/d691a29e06e74daacda7f6747ddbc8a161bbc5cf/.github/workflows/lucene-hibernate-trial.yml).
Each row repeats the same eight vector searches after three warmups. The
PostgreSQL rows use the snapshot reader with the 2 ms delay. Median
`select 1` times ranged from 2.255 to 2.293 ms.

| Directory | Block size | Shared cache | Distinct block bytes for KNN | Mean (ms) | Median (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL | 32 KiB | 1 MiB | 2,529,604 | 464.02 | 434.45 |
| PostgreSQL | 128 KiB | 1 MiB | 2,595,140 | 347.39 | 340.77 |
| PostgreSQL | 256 KiB | 1 MiB | 2,726,212 | 329.25 | 329.07 |
| PostgreSQL | 32 KiB | 4 MiB | 2,529,604 | 1.07 | 0.67 |
| Local MMapDirectory | OS-managed | OS-managed | — | 0.51 | 0.50 |

Increasing the block size to 256 KiB reduced mean KNN time by 29% at the
same shared cache budget. Larger blocks also increase the per-input memory
allowance and the bytes fetched on isolated misses. The 4 MiB row changes
the memory budget and fits the entire index. Its mean includes one 3.38 ms
query. For remote vector search, size the cache for the active vector and
graph blocks or expect the cost of random database reads. MMap has no
database round trips and uses the host page cache.

### When the default cache is smaller than the working set

The [32 MiB run](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52333081159)
used [the default directory settings](https://github.com/carstenartur/jgit-storage-hibernate/blob/0b04ad3968dcb93e88fc638a2625a47d3e7174a2/.github/workflows/lucene-hibernate-trial.yml).
The 131,072-document index occupied 42.21 MiB. The eight vector queries
touched 38.64 MiB of distinct blocks. That exceeds the default cache
even though the term queries touched just 768 KiB. PostgreSQL had a 2 ms
egress delay and a 2.322 ms median JDBC probe.
The [64 MiB control](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52333538879)
used [the same benchmark settings](https://github.com/carstenartur/jgit-storage-hibernate/blob/75f75645deccf81a407de738847d3888eed6092b/.github/workflows/lucene-hibernate-trial.yml)
on a second runner with double the shared cache budget. Each run also
measured local MMap with its usual OS-managed page cache.

| Directory | Mean (ms) | Median (ms) | Range (ms) |
| --- | ---: | ---: | ---: |
| PostgreSQL, 32 MiB | 772.00 | 731.70 | 496.57–1236.41 |
| MMap on same runner as 32 MiB test | 2.10 | 1.65 | 1.25–4.79 |
| PostgreSQL, 64 MiB | 1.54 | 1.47 | 1.05–2.65 |
| MMap on same runner as 64 MiB test | 1.48 | 1.51 | 1.07–2.11 |

The median JDBC probe on the second runner was 2.172 ms. Both runs loaded
the same storage JAR. The indexes were built independently from the same
seed, differed by 12 bytes in total size and had the same traced footprint.
Each fork checked its own reference hit counts, top ten IDs and scores
before timing. The 64 MiB cache could retain the whole index. Its mean was
4.1% above the MMap time on that runner. With eight samples and one fork,
that small gap does not establish a performance ranking. The large gap
when the working set spills is the main operational risk.

Size each active directory separately. The shared cache budget excludes
inline files, snapshot metadata, per-input buffers, the writer cache and
Lucene's own allocations. These trials exclude initial cache fill, concurrent
users, refreshes and restarts. The directory now defaults to 64 MiB per active index or shard.
The historical 32 MiB measurements use an explicit byte budget.

## Initial smoke results

[Run 52320696873](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52320696873)
used JDK 25, Lucene 9.12.3, a Linux runner and PostgreSQL 17 in a local service
container. Each cell used 1,024 documents, one thread, one fork, one warmup
iteration and two measurements. Read iterations used 250 ms of warmup and
300 ms of measurement each. The single-shot write test measured a complete
batch per iteration. Lower values are faster.

| Backend | Term, µs | KNN, µs | Reader open, term and close, ms | Replace and commit, ms |
| --- | ---: | ---: | ---: | ---: |
| Hibernate / PostgreSQL | 8.13 | 45.22 | 43.95 | 253.63 |
| Hibernate / H2 | 7.75 | 35.49 | 2.43 | 208.27 |
| MMapDirectory | 8.72 | 44.72 | 0.35 | 116.48 |
| NIOFSDirectory | 11.80 | 247.00 | 0.27 | 109.50 |
| ByteBuffersDirectory | 8.98 | 38.96 | 0.11 | 117.16 |

The warm search timings are close for PostgreSQL and MMap in this small
sample. Opening a PostgreSQL reader for each query dominates the cost and
the database write path takes longer. Reuse readers and measure the refresh
rate required by the application. Two measurements cannot establish a speed
advantage, production latency percentiles, cold-cache performance or behavior
when the working set exceeds the cache.

## Reproduce

Use JDK 25 and Maven 3.9+ from the repository root. Packaging prepares a runnable
JAR and its sibling `lib/` directory. JMH runs only on explicit invocation.

```sh
mvn -B -ntp -pl lucene-storage-hibernate-benchmarks -am package
java -jar lucene-storage-hibernate-benchmarks/target/benchmarks.jar \
  -foe true -t 1 -f 1 -wi 1 -i 2 -w 250ms -r 300ms \
  -p documents=1024 -rf json -rff lucene-results.json
```

This short run is a smoke test. For a comparison, keep the same host, JVM
flags, worker count, document count, forks and iteration budget across backends.
Allow initialization and JIT compilation to settle. Include a corpus larger
than the configured block cache and report memory limits, database locality,
durability settings, filesystem and JVM version with the JSON output.

```sh
java -jar lucene-storage-hibernate-benchmarks/target/benchmarks.jar \
  -foe true -t 1 -f 3 -wi 5 -i 8 -p documents=4096,65536 \
  -prof gc -rf json -rff lucene-comparison.json
```

For PostgreSQL, supply the JDBC URL, username and password in
`LUCENE_PG_URL`, `LUCENE_PG_USER` and `LUCENE_PG_PASSWORD`. For SQL Server,
package with `-Plucene-mssql` and set `LUCENE_MSSQL_URL`, `LUCENE_MSSQL_USER`
and `LUCENE_MSSQL_PASSWORD`. To compare both with local files, pass
`-p backend=POSTGRES,MSSQL,MMAP,NIO` with the ordinary reader. For
`snapshot=true`, select the database backends separately. Use a disposable
database. Trials create tables and isolated namespaces, and remove their
visible index files on normal teardown. Retained blocks and schema objects
may remain. H2 uses an in-memory database. Its write times exclude the
physical durability cost of PostgreSQL or filesystem syncs.

| Workload | Unit | Measured operation |
| --- | --- | --- |
| `term` | µs | Rotate through eight term queries on a warm reader |
| `knn` | µs | Rotate through `vectorQueries` nearest-neighbor queries (default 32) on a warm reader |
| `openReaderAndQuery` | µs | Open a fresh reader, run one term query, close the reader |
| `replaceAndCommit` | ms | Open a single writer, replace the whole corpus, commit and close |

With `LUCENE_REFERENCE_PATH`, read trials open the frozen reference using
`NIOFSDirectory` and copy files straight to the target. Without this setting
they build an in-memory reference in `ByteBuffersDirectory` for each trial.
Each synthetic commit
has a text field and a 64-dimensional vector. Before timing, the harness
checks the document count, hit counts, top ten document IDs and scores
against the reference for each term query and, in KNN trials, each vector query. It disables Lucene's query cache.
Reader creation uses a warm directory and leaves the OS and database caches
intact. A cold-storage measurement would require a separately controlled host
and database restart. The writer benchmark uses one batch per iteration,
prepares documents outside timing and checks the final committed count and batch ID.
Keep it single-threaded. For concurrent reads, select only the read benchmarks.

## Compare two storage revisions under cache pressure

Build the harness once. Set `BEFORE_JAR` and `AFTER_JAR` to two storage JARs
with compatible dependencies, and supply the PostgreSQL settings above.
Putting the selected JAR first on the classpath reuses the harness and all
other libraries. Each fork verifies the SHA-256 of the JAR actually loaded.

The following Bash commands use a fixed number of operations for single-shot tests. Each
single-shot read executes one query. Eight measurement iterations cover the
entire eight-query rotation once. Use multiple forks for stronger evidence.
Keep the 1 MiB block cache, document count, JVM settings and delay identical
between the revisions. The extra NRT writer cache is a separate parameter.

```bash
harness=$PWD/lucene-storage-hibernate-benchmarks/target/benchmarks.jar
common=(-foe true -t 1 -f 1 -p backend=POSTGRES
        -p documents=8192 -p blockSize=32768 -p cacheBytes=1048576
        -p vectorQueries=8 -rf json)
export LUCENE_REQUIRE_OVERSIZE=true
export LUCENE_MIN_RTT_MS=0
run_variant() {
    local jar=$1 label=$2
    shift 2
    LUCENE_EXPECTED_JAR_SHA256=$(sha256sum "$jar" | cut -d' ' -f1) \
        java -cp "$jar:$harness" org.openjdk.jmh.Main "${common[@]}" \
        -rff "$label.json" "$@"
}
compare_storage() {
    local side jar snap
    for side in "$@"; do
        jar=$BEFORE_JAR
        snap=false
        if [[ $side == after ]]; then jar=$AFTER_JAR; snap=true; fi
        run_variant "$jar" "$side-read" '.*(openReaderAndQuery|knn)$' -bm ss -wi 3 -i 8 -p snapshot="$snap"
        run_variant "$jar" "$side-term" '.*\.term$' -p snapshot="$snap" \
            -bm avgt -wi 2 -i 4 -w 300ms -r 500ms
        run_variant "$jar" "$side-write" '.*replaceAndCommit$' -bm ss -wi 3 -i 8 -p writeCache=false,true
    done
    run_variant "$AFTER_JAR" after-standard '.*openReaderAndQuery$' -bm ss -wi 3 -i 8 -p snapshot=false
}
compare_storage before after
```

For the delayed run, inject a fixed 2 ms delay on the **disposable PostgreSQL
service's outgoing interface only**. For example, on a dedicated Linux test
host with `tc`, a PostgreSQL container ID in `PG_CONTAINER` and the service
network interface named `eth0`, use the container's network namespace.

```bash
pid=$(docker inspect -f '{{.State.Pid}}' "$PG_CONTAINER")
sudo nsenter --target "$pid" --net tc qdisc add dev eth0 root netem delay 2ms
export LUCENE_MIN_RTT_MS=1.5
```

Run `compare_storage after before` in a separate results directory with absolute
JAR and harness paths. On the delayed connection, the following commands
reproduce the database cache controls on the candidate. Keep the worker,
fork and iteration budgets fixed. The 4 MiB control deliberately permits a
fully cached index.

```bash
for block in 32768 131072 262144; do
    common=(-foe true -t 1 -f 1 -bm ss -wi 3 -i 8 -p backend=POSTGRES
            -p documents=8192 -p blockSize="$block" -p cacheBytes=1048576
            -p vectorQueries=8 -rf json)
    run_variant "$AFTER_JAR" "block-$block" '.*knn$' -p snapshot=true
done
export LUCENE_REQUIRE_OVERSIZE=false
common=(-foe true -t 1 -f 1 -bm ss -wi 3 -i 8 -p backend=POSTGRES
        -p documents=8192 -p blockSize=32768 -p cacheBytes=4194304
        -p vectorQueries=8 -rf json)
run_variant "$AFTER_JAR" cached '.*knn$' -p snapshot=true
```

For the larger controls keep the 2 ms delay, use 131,072 documents and
32 KiB blocks. Run the same KNN trial with 32 MiB and 64 MiB block
caches. For each local control select `-p backend=MMAP -p snapshot=false`
with the corresponding document count. The linked job definitions record
the exact classpaths and command lines.

Remove the test queue afterwards with
`sudo nsenter --target "$pid" --net tc qdisc del dev eth0 root`.
Each fork logs the median duration of nine JDBC `select 1` calls after three
warmups and fails if it falls below the requested threshold. This measures
application-observed latency including JDBC and database processing.

The harness emits `LUCENE_EVIDENCE` lines before or after timing. It sums file
sizes and counts payload bytes eligible for the block cache separately. A
reference reader traces logical reads through clones and slices. It reports
the union of distinct physical file blocks required by each query rotation,
including partial last blocks and excluding inline payloads. A value of
`knnTouchedBytes=-1` means the trial skipped the vector sweep.
`LUCENE_REQUIRE_OVERSIZE=true` requires the cacheable index to exceed the cache
in all trials and the traced vector footprint to exceed it in KNN trials.
Actual SQL request counts and heap usage require independent measurements.
Database and OS caches remain intact.

With `snapshot=true`, the trial resolves `HibernateDirectory.openReader()` once
before timing. An unsupported revision fails immediately. Compare the direct
reader on both revisions before attributing a change to the snapshot path.
With `writeCache=true`, one Lucene `NRTCachingDirectory` wraps the writer for
the trial with 8 MiB per merge and 16 MiB total thresholds. The harness checks
the committed batch directly through the underlying directory before closing
the cache. Compare each writer configuration with the same setting on the
other revision. Single-shot term queries are sensitive to JVM startup noise.
For steady-state term latency, repeat just `term` with `-bm avgt` and equal timed
intervals on both sides.
