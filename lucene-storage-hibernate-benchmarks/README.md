# Lucene Directory JMH comparison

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
against the reference for every query. It disables Lucene's query cache.
Reader creation uses a warm directory and leaves the OS and database caches
intact. A cold-storage measurement would require a separately controlled host
and database restart. The writer benchmark uses one batch per iteration,
prepares documents outside timing and checks the final committed count.
Keep it single-threaded. For concurrent reads, select only the read benchmarks.
