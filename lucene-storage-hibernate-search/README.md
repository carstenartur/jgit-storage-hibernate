# Lucene database storage for Hibernate Search

Add `io.github.carstenartur:lucene-storage-hibernate-search` to an application using the Hibernate Search Lucene backend. The provider has no production dependency on JGit. This source tree targets Hibernate Search 8.4.2.Final and its default Lucene 9.12.3 backend. The adapter uses the low-level directory SPI. Recheck that SPI and the matching Lucene version when upgrading Hibernate Search.

## Spring Boot history search

The JGit starter keeps history search optional. Enable it on a fresh installation
with `jgit.storage.hibernate.search.enabled=true`. The starter opens the Lucene
index on the existing data source. It runs the directory's own Flyway history
after Core and Search, validates the mappings and closes the storage factory
after the Git factory. With `schema-action=none`, install the
[Lucene schema](../lucene-storage-hibernate/README.md) externally as well.
The starter's existing HSQLDB Search migration limitation still applies.

| Property under `jgit.storage.hibernate.search` | Behavior |
| --- | --- |
| `database-directory` | Unset selects the database for a new index. Set `false` for local files. |
| `directory` | A nonblank legacy path selects the filesystem, including on upgrade. |
| `cache-bytes` | Defaults to 67108864 (64 MiB), allocated on demand per index directory. Set 0 to disable the shared cache. |
| `namespace` | Defaults to `jgit-storage-hibernate`. Keep it stable and choose a different name for each independent installation sharing the schema. |

An explicit Hibernate Search directory configuration or non-Lucene backend
takes precedence over the new default. The provider needs one independent
connection while an indexing transaction may still hold another. Size the pool
for concurrent writers. Each shard has its own cache, and the budget excludes
reader buffers, ORM state and database memory. See the [PostgreSQL and SQL
Server comparison with MMap](../lucene-storage-hibernate-benchmarks/results/database-filesystem.md).

For an upgrade, keep the previous path to continue using its index. During
the first automatic directory migration, existing commit projections without
a directory migration history require an explicit choice. To migrate, stop
writers, unset the old directory settings, set `database-directory=true`,
rebuild from Git and verify counts before restoring traffic. The starter
does not copy or delete the old files. When switching back to the filesystem,
select a fresh path and rebuild. Old files may be stale even if SQL queries
still return results. With repository routing enabled, run the mass indexer
offline with the target layout before startup. The routing checks run before
the server can accept requests. When provisioning externally, make the same
checks before switching. For manual Hibernate Search bootstrap,
the two-argument provider uses 64 MiB. A third argument of `0L` disables the cache.

## Configure an existing JGit history index

Use a second Hibernate ORM session factory for Lucene storage. It can share the application data source. Start this factory first with Hibernate Search disabled. Hibernate Search needs the directories while the application's session factory is still booting. Supplying the application factory itself would create a circular dependency.

```java
import io.github.carstenartur.lucene.hibernate.HibernateDirectory;
import io.github.carstenartur.lucene.hibernate.search.HibernateDirectoryProvider;
import java.util.Properties;
import org.hibernate.cfg.Configuration;
import io.github.carstenartur.jgit.storage.hibernate.config.HibernateSessionFactoryProvider;
import io.github.carstenartur.jgit.storage.hibernate.search.SearchEntities;
import io.github.carstenartur.jgit.storage.hibernate.search.service.CommitHistoryQuery;
import io.github.carstenartur.jgit.storage.hibernate.search.service.GitHistorySearchService;

// Use a pre-provisioned storage schema here. TestStorage uses "create" on a fresh test database.
Properties directorySettings = new Properties();
directorySettings.put("hibernate.connection.datasource", indexSource);
directorySettings.put("hibernate.search.enabled", "false");
directorySettings.put("hibernate.hbm2ddl.auto", "validate");
Configuration directoryConfig = new Configuration().addProperties(directorySettings);
HibernateDirectory.mappedClasses().forEach(directoryConfig::addAnnotatedClass);

try (var indexes = directoryConfig.buildSessionFactory()) {
  // settings contains the existing ORM connection and schema configuration.
  settings.put("hibernate.search.backend.type", "lucene");
  settings.put("hibernate.search.backend.directory.type",
      new HibernateDirectoryProvider(indexes, "history-production"));
  settings.put("hibernate.search.indexing.plan.synchronization.strategy", "sync");

  try (var orm = new HibernateSessionFactoryProvider(settings, SearchEntities.annotatedClasses())) {
    var service = new GitHistorySearchService(orm.getSessionFactory());
    var query = CommitHistoryQuery.forRepository("history").matchingText("orchard").build();
    var hits = service.findChanges(query);
  }
}
```

[GitDirectorySearchTest](src/test/java/io/github/carstenartur/lucene/hibernate/search/GitDirectorySearchTest.java) creates a Git commit through JGit, indexes the changed file, verifies isolation with a separate application namespace and searches again after recreating both Hibernate ORM session factories. Both storage layers use one H2 data source. To run just the adapter tests from the project root with JDK 25 and Maven 3.9 or later, use

```sh
mvn -pl lucene-storage-hibernate-search -am test \
  -Dtest=GitDirectorySearchTest,HibernateDirectoryProviderTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

## Compatibility check

The default backend and the incubating Lucene 10.4.0 backend run against
separate scratch indexes. Use the same version for Lucene Core, its test
framework and the corresponding Hibernate Search backend. The test verifies
the directory contract and the JGit use cases on a fresh database. It does
not certify a rolling upgrade between Lucene major versions.

```sh
mvn -B -ntp -pl lucene-storage-hibernate-search -am clean test \
  -Dhibernate-search.lucene-backend-artifact=hibernate-search-backend-lucene-next \
  -Dlucene.version=10.4.0 -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=DirectoryContractTest,DatabaseDirectoryTest,DirectoryRecoveryTest,DirectorySnapshotTest,CopyTransactionTest,SnapshotLifetimeTest,HibernateDirectoryProviderTest,GitDirectorySearchTest
```

## Taxonomy workspace

The [reproducible consumer test](compatibility/taxonomy/README.md) runs
Taxonomy's commit history search against the provider on persistent HSQLDB.
It checks both workspaces after a restart, including negative searches across
workspace boundaries and the rebuild counter. The overlay uses the application's
Lucene 9.12.3 and configures the provider only in the test fixture.

## Operating boundaries

- Configure a stable application namespace per backend. The driver receives a fixed-length digest of the application namespace, exact index name and optional shard ID. Use `provider.namespace(indexName, shardId)` to identify a directory during maintenance.
- Leave `directory.locking.strategy` unset. Each index shard requires a single active writer. Database persistence alone does not coordinate Hibernate Search writers or propagate refresh events between instances.
- Close the application factory first, then the directory factory, then the data source. Allow independent, non-enlisted connections for indexing. In a Jakarta EE container use a non-JTA data source for the directory. A dedicated pool can avoid starvation when transactions wait for synchronous indexing.
- The example requests synchronous visibility. ORM and Lucene still commit separately. Plan recovery from the authoritative data after failures.
- Switching from a filesystem index creates an empty database index. Stop concurrent indexing, apply the [JGit Search migrations](../jgit-storage-hibernate-search/README.md), rebuild the projection from Git with `CommitProjectionRebuilder` and verify counts before serving traffic. Repeat this for incompatible schema, namespace or shard-layout changes. The existing local-filesystem legacy-ID check does not migrate database indexes.
