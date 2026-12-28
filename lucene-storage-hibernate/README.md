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
Create one long-lived directory per active namespace. Reuse an `IndexSearcher` and refresh the reader with `DirectoryReader.openIfChanged` or `SearcherManager`. The [adapter for Hibernate Search](../lucene-storage-hibernate-search/README.md) handles per-index and per-shard namespaces during Search bootstrap. Existing Git storage and search defaults remain unchanged.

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

## Storage contract

| Table | Invariant |
| --- | --- |
| `lhd_files` | Each namespace and name key is unique. An output reserves a new UUID. Its state changes from writing to readable only on successful close. Rename changes the name on one row. |
| `lhd_blocks` | Ordered by immutable file UUID and 64-bit block number. The foreign key to the file **must** use `ON DELETE CASCADE`. |
| `lhd_locks` | One durable row per namespace and lock name. Normal release checks the owner token. A broken connection cannot silently transfer ownership. |

Use Hibernate schema generation on a fresh disposable database to obtain the DDL for your dialect. Apply the reviewed DDL through your migration tool, including the unique constraints and cascading foreign key. Use `hibernate.hbm2ddl.auto=validate` at application startup. Hibernate validation alone does not verify every constraint. Keep the index tables separate from JGit Core's migration history.

Use a resource-local factory with independent transactions, at least read-committed isolation, durable commits and a primary database connection. Reserve pool capacity for index operations in addition to business transactions. Large-file readers write pin counts, so a read-only database replica is unsuitable. In a Jakarta EE container use a non-enlisted storage pool. A Git ref change, a Lucene commit and a business transaction have separate failure boundaries. Reconcile from Git after out-of-sync failures.

Small files fit in one row. Larger files use a 32 KiB default block size, batched inserts of up to 32 blocks or 1 MiB, and a 32 MiB LRU payload cache per directory. The cache key contains the file UUID, so a name reused after a delete cannot expose old content. Sequential misses read ahead by up to eight blocks within a 256 KiB window. No cache monitor is held during database calls. Use `new HibernateDirectory(factory, namespace, blockBytes, cacheBytes)` to tune new files and the cache. Zero disables the shared cache. The limit excludes open inputs, per-input last blocks, inline files, ORM allocations and Lucene's own memory.

Each mutation runs in a short Hibernate stateless transaction. Earlier batches remain invisible until publication. File and metadata synchronization rely on the database commit guarantees. Lucene still controls the publication of `segments_N`. Only one writer may own an index. The lock protects cooperating Lucene writers. Treat arbitrary direct directory mutations as administrative operations.

## Readers, failure and recovery

Root inputs on large files pin the exact generation. Clones and slices share its lifetime. Deleting the name immediately frees it for reuse. After the last pin closes, deletion of the file row also removes the blocks. Close all root inputs and readers before shutting down the ORM factory.

If a node terminates abruptly, a durable lock, staged output or stale reader pin can remain. Recovery is deliberately offline.

1. Stop **all** readers and writers for the namespace, including suspended or partitioned processes. Back up the database.
2. Inspect `directory.writerLockOwner()`. If empty, call `directory.purgeOrphans()`. If the owner has been independently confirmed dead, call `directory.recoverAbandonedWriter(expectedOwner)` with that exact token. Recovery refuses a changed owner. A token alone cannot establish that the writer is dead.
3. Reopen the last committed index and check it with Lucene `CheckIndex`. Opening a writer handles Lucene's own unreferenced published files. Rebuild derived search data from Git if needed.

## Verification

Build with Maven 3.9+ and JDK 25. The runtime bytecode targets Java 21.

```sh
mvn -B -ntp -pl lucene-storage-hibernate verify
mvn -B -ntp -pl lucene-storage-hibernate -Dlucene.version=10.4.0 clean test
```

For external databases use only a **disposable, empty test schema**. The tests issue create/drop DDL. Set `LUCENE_JDBC_URL`, `LUCENE_JDBC_USER` and `LUCENE_JDBC_PASSWORD` for one vendor and run

```sh
mvn -B -ntp -pl lucene-storage-hibernate -Plucene-external \
  -Dtest=DatabaseDirectoryTest,DirectoryRecoveryTest -Dlucene.test.externalOnly=true test
```

The embedded tests use H2 and HSQLDB. [Benchmarks](../lucene-storage-hibernate-benchmarks/README.md) compare query results, reader opening and whole-batch commits against Lucene's heap and filesystem implementations. Measure your own index size and database latency before deployment.
