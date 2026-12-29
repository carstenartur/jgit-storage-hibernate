# Lucene indexes in Hibernate ORM

This experimental module stores a Lucene index in three mapped tables. There is no local index directory, additional JDBC connection manager or background refresh thread. The production dependencies are Hibernate ORM and Lucene Core. Applications choose the database driver, pool, schema management and search integration.

## Use the existing JGit session factory

Add `io.github.carstenartur:lucene-storage-hibernate` alongside JGit Core. Register the mappings before building the existing factory. The application owns that factory. This use case needs no Hibernate Search bootstrap.

```java
import io.github.carstenartur.jgit.storage.hibernate.config.HibernateSessionFactoryProvider;
import io.github.carstenartur.lucene.hibernate.HibernateDirectory;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;

try (var orm = new HibernateSessionFactoryProvider(settings, HibernateDirectory.mappedClasses());
     var directory = new HibernateDirectory(orm.getSessionFactory(), "history-main");
     var analyzer = new StandardAnalyzer();
     var writer = new IndexWriter(directory, new IndexWriterConfig(analyzer))) {
  Document document = new Document();
  document.add(new TextField("message", "Update release notes", Field.Store.YES));
  writer.addDocument(document);
  writer.commit();
}
```

With a plain Hibernate `Configuration`, use
`HibernateDirectory.mappedClasses().forEach(configuration::addAnnotatedClass)`.
Create one long-lived directory per active namespace. Reuse an `IndexSearcher` and refresh the reader with `DirectoryReader.openIfChanged` or `SearcherManager`. The [adapter for Hibernate Search](../lucene-storage-hibernate-search/README.md) handles per-index and per-shard namespaces during Search bootstrap. The Spring Boot starter selects this provider for new history indexes when search is enabled.

## Choose how to open a reader

For a fixed view of a commit, use the batched reader.

```java
try (var reader = directory.openReader()) {
  var searcher = new org.apache.lucene.search.IndexSearcher(reader);
  return searcher.search(query, 10);
}
```

This opt-in path reads file metadata in one transaction. It fetches up to 4 MiB of
inline data, then pins the remaining immutable generations in groups of up to
256 IDs. The 4 MiB allowance is per snapshot and separate from the block cache.
Opening the index can still load data blocks on demand. A concurrent delete
that wins the race to a generation causes a fresh capture, up to three attempts.
The snapshot holds all pinned files in that namespace, including files outside the
selected commit. Close the reader promptly. A retained leaf or an independent
block input can delay release of the group.

A snapshot sees a fixed directory listing. Open another snapshot to see a later
commit. For incremental refresh, use Lucene's ordinary `DirectoryReader.open(directory)`
or `SearcherManager` on the live directory. The Hibernate Search adapter uses
the live directory.

## Reuse a reader across requests

Opening a reader performs metadata lookups and pins large files. Keep one manager for the lifetime of the read service. Refresh after commits or on a schedule appropriate for the application. Acquiring a searcher does not poll the database for changes.

```java
// Construct once, after the first commit. Close the manager at service shutdown.
var readers = new org.apache.lucene.search.SearcherManager(
    directory, new org.apache.lucene.search.SearcherFactory());

// For each request
var searcher = readers.acquire();
try {
  return searcher.search(query, 10);
} finally {
  readers.release(searcher);
}
```

Call `readers.maybeRefreshBlocking()` from the refresh handler. Existing requests keep their old reader until release. A separate process needs a commit notification or polling schedule. See the [integration tests](src/test/java/io/github/carstenartur/lucene/hibernate/DatabaseDirectoryTest.java) for the connection counter, namespace isolation and refresh behavior.

## Batch complete files on the write path

An application can wrap the directory for one writer in Lucene's
`NRTCachingDirectory`. The two size settings below are Lucene's admission
thresholds for a flush or merge and the total cache, in MiB. Budget this
memory separately from the reader cache. The wrapper owns its delegate.

```java
try (var output = new org.apache.lucene.store.NRTCachingDirectory(
         new HibernateDirectory(factory, "history-main"), 8, 16);
     var writer = new IndexWriter(output, new IndexWriterConfig(analyzer))) {
  writer.addDocuments(batch);
  writer.commit();
}
```

Lucene flushes complete cached files through `copyFrom`. Files up to the
smaller of 4 MiB and 128 blocks publish in one transaction. The target metadata
and any block batches commit together. Larger copies stream through the
unpublished staging path. A read or source-close failure cancels staging.
Ordinary `createOutput` still reserves a name immediately. Deleting an unpinned
generation normally needs one SQL statement. Pinned files stay available to
their readers after unlinking.

## Storage contract

| Table | Invariant |
| --- | --- |
| `lhd_files` | Each namespace and name key is unique. An output reserves a new UUID. Its state changes from writing to readable only on successful close. Rename changes the name on one row. |
| `lhd_blocks` | Ordered by immutable file UUID and 64-bit block number. The foreign key to the file **must** use `ON DELETE CASCADE`. |
| `lhd_locks` | One durable row per namespace and lock name. Normal release checks the owner token. A broken connection cannot silently transfer ownership. |

For H2, HSQLDB, PostgreSQL, SQL Server and Oracle, select the database-specific location and dedicated history table from [LuceneSchemaMigrations](src/main/java/io/github/carstenartur/lucene/hibernate/schema/LuceneSchemaMigrations.java). Apply the bundled SQL with Flyway before opening the session factory. Baseline a shared schema at `0` only when it has no `lhd_*` tables. For existing directory tables, verify the schema, including the unique key and cascading foreign key, before baselining at `0.12.3`. For other dialects, review Hibernate-generated DDL on a disposable database. Use `hibernate.hbm2ddl.auto=validate` at startup. Hibernate validation alone does not verify every constraint.

Use a resource-local factory with independent transactions, at least read-committed isolation, durable commits and a primary database connection. Reserve pool capacity for index operations in addition to business transactions. Large-file readers write pin counts, so a read-only database replica is unsuitable. In a Jakarta EE container use a non-enlisted storage pool. A Git ref change, a Lucene commit and a business transaction have separate failure boundaries. Reconcile from Git after out-of-sync failures.

Small files fit in one row. Larger files use a 32 KiB default block size, batched inserts of up to 32 blocks or 1 MiB, and a 64 MiB shared payload cache per directory. The cache key contains the file UUID, so a name reused after a delete cannot expose old content. Sequential misses read ahead by up to eight blocks within a 256 KiB window. No cache monitor is held during database calls. Use `new HibernateDirectory(factory, namespace, blockBytes, cacheBytes)` to tune new files and the cache. Zero disables the shared cache. The limit excludes open inputs, per-input last blocks, inline files, ORM allocations and Lucene's own memory.

Each mutation runs in a short Hibernate stateless transaction. Earlier batches remain invisible until publication. File and metadata synchronization rely on the database commit guarantees. Lucene still controls the publication of `segments_N`. Only one writer may own an index. The lock protects cooperating Lucene writers. Treat arbitrary direct directory mutations as administrative operations.

### Vector reads under cache pressure

The directory recognizes Lucene vector data and graph files (`.vec`, `.veq`,
`.vex`) by name, including named slices inside compound files. The first
read still loads one block. A subsequent nonsequential miss can fetch an
aligned window in one Hibernate query. The window contains up to 16 blocks,
bounded by 512 KiB and one sixteenth of the cache. If two blocks do not fit
those limits, the directory reads just the requested block. Other codecs
keep the ordinary read path. This hint changes neither the stored format
nor the search algorithm.

All views share the same cache and immutable file IDs. A window replaces
overlapping single blocks. The actual payload length counts against the
same byte budget, including the final partial block. Inputs retain only
their current block. A single sparse seek can fetch unused neighbors,
so measure database traffic as well as latency. See the [fixed-cache
comparison](../lucene-storage-hibernate-benchmarks/README.md#vector-search-with-a-fixed-cache)
and [regression tests](src/test/java/io/github/carstenartur/lucene/hibernate/VectorWindowTest.java).

Under pressure a repeated sweep through segments can displace the very
next segment. When admitting a window for the most recently accessed file,
the cache can instead evict a vector window from a different, recently
visited file. It examines at most 64 entries per eviction. It uses
ordinary LRU for single-block admissions, when the oldest entry is a
single block, when no candidate is found and on every eighth eligible
eviction. No extra payload cache
or database schema change is involved.

In the fixed-cache trial, the revised directory averaged 68.56 ms per
vector query compared with 804.72 ms on the original code. Both versions
used 32 MiB of shared cache on a 42.21 MiB synthetic index and the same
2 ms database delay. Sparse reads and bandwidth-limited deployments may
see different trade-offs.

### Size the shared cache for vector search

In the [earlier 131,072-document trial before vector windows](../lucene-storage-hibernate-benchmarks/README.md#when-the-default-cache-is-smaller-than-the-working-set)
the vector queries touched 38.64 MiB of distinct blocks. With 2 ms of added
PostgreSQL latency, the earlier 32 MiB cache took 772 ms per query on average.
A separate run with 64 MiB averaged 1.54 ms after warmup. The two-argument constructor now
uses that 64 MiB budget. Use the four-argument constructor to disable caching.

```java
var directory = new HibernateDirectory(factory, "history-main", HibernateDirectory.DEFAULT_BLOCK_SIZE, 0);
```

Measure your own query mix and multiply the budget by the number of active
directories. Check memory headroom for refreshes and overlapping readers.

## Readers, failure and recovery

Root inputs on large files pin the exact generation. Clones and slices share its lifetime. Deleting the name immediately frees it for reuse. After the last pin closes, deletion of the file row also removes the blocks. Close all root inputs and readers before shutting down the ORM factory.

If a node terminates abruptly, a durable lock, staged output or stale reader pin can remain. Recovery is deliberately offline.

1. Stop **all** readers and writers for the namespace, including suspended or partitioned processes. Back up the database.
2. Inspect `directory.writerLockOwner()`. If empty, call `directory.purgeOrphans()`. If the owner has been independently confirmed dead, call `directory.recoverAbandonedWriter(expectedOwner)` with that exact token. Recovery refuses a changed owner. A token alone cannot establish that the writer is dead.
3. Reopen the last committed index and check it with Lucene `CheckIndex`. Opening a writer handles Lucene's own unreferenced published files. Rebuild derived search data from Git if needed.

## Verification results

[Vector cache verification](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52339240611)
tested [431c1f7f](https://github.com/carstenartur/jgit-storage-hibernate/commit/431c1f7fc7a82cbf774c5e32bb522b9bbd2798d4)
on H2, HSQLDB and PostgreSQL 17. On Lucene 9.12.3, the full directory
module passed 128 tests and its coverage checks, with two filesystem-only
skips. On Lucene 10.4.0, 68 selected directory, recovery, snapshot and cache
tests passed. The other four databases were last checked before this change.

### Earlier database and adapter matrix

[Run 52331884979](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52331884979) tested [f7b31a97](https://github.com/carstenartur/jgit-storage-hibernate/commit/f7b31a97358d7a9e090f38da4a8bded2ddc73278)
using Hibernate ORM 7.4.18.Final, Hibernate Search 8.4.2.Final and JDK 25.
Each Lucene line used a fresh index. The database rows count parameterized
invocations for each individual engine. Across both Lucene lines and the
Taxonomy check, 415 invocations passed and four filesystem-specific cases
were skipped. Both coverage checks passed. The storage module covered 521 of
576 lines and the Search adapter covered 34 of 36.

| Scope | Lucene 9.12.3 | Lucene 10.4.0 |
| --- | ---: | ---: |
| Lucene directory contract on H2 | 51 passed, 2 filesystem-only skips | 55 passed, 2 filesystem-only skips |
| Storage, recovery, snapshots and copies on H2, HSQLDB and PostgreSQL 17 | 21 per database | 21 per database |
| Same suite on MariaDB 11.4, MySQL 8.4, SQL Server 2022 CU20 and Oracle Free 23.26.3 | 21 per database | 21 per database |
| Retained leaves and large pin sets on H2 | 2 passed | 2 passed |
| Hibernate Search adapter and JGit on H2 | 5 passed | 5 passed with the incubating backend |

The [Taxonomy workspace test](../lucene-storage-hibernate-search/compatibility/taxonomy/README.md)
also passed on Lucene 9.12.3 with persistent HSQLDB. Both workspaces retained
their searchable history across restart with zero rebuilds.

The [earlier isolation run](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52322752981)
on [58ca863](https://github.com/carstenartur/jgit-storage-hibernate/commit/58ca8630479b6355bc8874c9fd936ce27350b4cd)
also ran both JGit scenarios in a non-root container with a read-only root filesystem,
read-only dependency mounts and networking disabled. H2 was in memory. One scenario
shared a single factory between JGit Core and Lucene. The second reopened the database
after shutting down both ORM factories and verified Hibernate Search results. This
checks the absence of a writable local index requirement. It does not simulate loss
of the database host.

The database suite covers simultaneous lock attempts, recovery with a stale token,
failed batch writes, failed publication, read retry, pinning across name reuse,
Unicode names, 1 MiB inline and chunked payloads, and reader refresh. It also checks
that ten repeated term and vector searches on a warm reader borrow no further
connections and that 17 sequential blocks can be fetched in three requests with an
eight-block cache. The PostgreSQL latency and cache measurements are in the
[JMH report](../lucene-storage-hibernate-benchmarks/README.md).

## Verification

Build with Maven 3.9+ and JDK 25. Applications using this module require Java 25 or later.

```sh
mvn -B -ntp -pl lucene-storage-hibernate verify
mvn -B -ntp -pl lucene-storage-hibernate -Dlucene.version=10.4.0 clean test
```

For external databases use only a **disposable, empty test schema**. The tests issue create/drop DDL. Set `LUCENE_JDBC_URL`, `LUCENE_JDBC_USER` and `LUCENE_JDBC_PASSWORD` for one vendor and run

```sh
mvn -B -ntp -pl lucene-storage-hibernate -Plucene-external \
  -Dtest=DatabaseDirectoryTest,DirectoryRecoveryTest,DirectorySnapshotTest,CopyTransactionTest \
  -Dlucene.test.externalOnly=true -Dlucene.version=10.4.0 clean test
```

Use `-Dlucene.version=9.12.3` for the default Lucene line.
The external test source uses a six-connection Hikari pool. The fault injector and
connection counter wrap that pool, so connection counts refer to requests from
Hibernate. The application still controls its own pool.

The embedded tests use H2 and HSQLDB. [Benchmarks](../lucene-storage-hibernate-benchmarks/README.md) compare query results, reader opening and whole-batch commits against Lucene's heap and filesystem implementations. Measure your own index size and database latency before deployment.
