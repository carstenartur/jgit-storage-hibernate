# Lucene Directory JMH comparison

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
`LUCENE_PG_URL`, `LUCENE_PG_USER` and `LUCENE_PG_PASSWORD`. Add
`-p backend=H2,POSTGRES,MMAP,NIO,HEAP` to the same run. Use a disposable
database. Trials create tables and isolated namespaces, and remove their
visible index files on normal teardown. Retained blocks and schema objects
may remain. H2 uses an in-memory database. Its write times exclude the
physical durability cost of PostgreSQL or filesystem syncs.

| Workload | Unit | Measured operation |
| --- | --- | --- |
| `term` | µs | Rotate through eight term queries on a warm reader |
| `knn` | µs | Rotate through 32 nearest-neighbor queries on a warm reader |
| `openReaderAndQuery` | µs | Open a fresh reader, run one term query, close the reader |
| `replaceAndCommit` | ms | Open a single writer, replace the whole corpus, commit and close |

The read trials build a seeded reference index in a `ByteBuffersDirectory`
and copy the resulting files to the measured backend. Each synthetic commit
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

The following Bash commands use a fixed number of operations per cell. Each
single-shot read executes one query. Eight measurement iterations cover the
entire eight-query rotation once. Use multiple forks for stronger evidence.
Keep the 1 MiB block cache, document count, JVM settings and delay identical
between the revisions. The extra NRT writer cache is a separate parameter.

```bash
harness=lucene-storage-hibernate-benchmarks/target/benchmarks.jar
common=(-foe true -t 1 -f 1 -bm ss -wi 3 -i 8 -p backend=POSTGRES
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
for side in before after; do
    jar=$BEFORE_JAR
    if [[ $side == after ]]; then jar=$AFTER_JAR; fi
    run_variant "$jar" "$side-read" '.*(openReaderAndQuery|term|knn)$' -p snapshot=false
    run_variant "$jar" "$side-write" '.*replaceAndCommit$' -p writeCache=false,true
done
run_variant "$AFTER_JAR" after-snapshot '.*(openReaderAndQuery|term|knn)$' -p snapshot=true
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

Repeat the comparisons in a separate results directory with absolute JAR
paths. Keep the higher minimum and remove the test queue afterwards with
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
