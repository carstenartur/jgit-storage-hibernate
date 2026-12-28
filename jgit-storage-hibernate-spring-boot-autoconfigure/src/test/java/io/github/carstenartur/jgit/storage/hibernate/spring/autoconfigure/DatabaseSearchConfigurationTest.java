/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 *
 * This program and the accompanying materials are made available under the
 * terms of the BSD 3-Clause License.
 *
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.jgit.storage.hibernate.spring.autoconfigure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.carstenartur.jgit.storage.hibernate.search.service.CommitHistoryQuery;
import io.github.carstenartur.jgit.storage.hibernate.search.service.CommitIndexer;
import io.github.carstenartur.jgit.storage.hibernate.search.service.GitHistorySearchService;
import io.github.carstenartur.jgit.storage.hibernate.spring.JgitRepositoryService;
import io.github.carstenartur.lucene.hibernate.search.HibernateDirectoryProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Properties;
import java.util.UUID;
import javax.sql.DataSource;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.h2.jdbcx.JdbcDataSource;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class DatabaseSearchConfigurationTest {
  private static final String TYPE = "hibernate.search.backend.directory.type";
  private static final String ROOT = "hibernate.search.backend.directory.root";
  private static final String BRANCH = "refs/heads/main";
  private static final String REPOSITORY = "history";
  private static final String PREFIX = "jgit.storage.hibernate.search.";

  private final JdbcDataSource source = new JdbcDataSource();

  private ApplicationContextRunner runner() {
    source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    source.setUser("sa");
    return new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(JgitStorageHibernateAutoConfiguration.class))
        .withBean(DataSource.class, () -> source)
        .withPropertyValues(PREFIX + "enabled=true",
            "jgit.storage.hibernate.hibernate-properties[hibernate.search.indexing.plan.synchronization.strategy]=sync");
  }

  @Test
  void defaultIndexSurvivesRestartWithCacheDisabled() {
    var application = runner();
    application.run(context -> {
      var factory = context.getBean(SessionFactory.class);
      assertInstanceOf(HibernateDirectoryProvider.class, factory.getProperties().get(TYPE));
      assertEquals(64L << 20, context.getBean(JgitStorageHibernateProperties.class)
          .getSearch().getCacheBytes());
      index(context.getBean(JgitRepositoryService.class), factory);
    });
    application.withPropertyValues(PREFIX + "cache-bytes=0", "jgit.storage.hibernate.schema-action=validate")
        .run(context -> {
          assertEquals(0L, context.getBean(JgitStorageHibernateProperties.class)
              .getSearch().getCacheBytes());
          var query = CommitHistoryQuery.forRepository(REPOSITORY).matchingText("orchard").build();
          assertEquals(1, context.getBean(GitHistorySearchService.class).findChanges(query).size());
        });
  }

  @Test
  void explicitPathKeepsFilesystemAndExistingProjectionsRequireAnUpgradeChoice(@TempDir Path path) {
    var application = runner();
    application.withPropertyValues(PREFIX + "directory=" + path).run(context -> {
      var factory = context.getBean(SessionFactory.class);
      assertEquals("local-filesystem", factory.getProperties().get(TYPE));
      assertEquals(path.toString(), factory.getProperties().get(ROOT));
      index(context.getBean(JgitRepositoryService.class), factory);
      application.withBean(JgitStorageHibernateAutoConfiguration.SESSION_FACTORY_BEAN,
          SessionFactory.class, () -> factory, bean -> bean.setDestroyMethodName(""))
          .run(custom -> assertEquals(factory, custom.getBean(SessionFactory.class)));
      try (var connection = source.getConnection();
          var tables = connection.getMetaData().getTables(null, null, "LHD_FILES", null)) {
        assertFalse(tables.next());
      }
    });
    application.run(context -> org.assertj.core.api.Assertions.assertThat(context.getStartupFailure())
        .hasRootCauseInstanceOf(IllegalStateException.class)
        .hasStackTraceContaining("Existing Git search projections"));
    application.withPropertyValues(PREFIX + "database-directory=true").run(context ->
        assertInstanceOf(HibernateDirectoryProvider.class,
            context.getBean(SessionFactory.class).getProperties().get(TYPE)));
  }

  @Test
  void explicitSettingsAndOtherBackendsArePreserved() {
    var properties = new JgitStorageHibernateProperties();
    var search = properties.getSearch();
    assertFalse(JgitSearchDirectory.usesDatabase(properties));
    search.setEnabled(true);
    assertTrue(JgitSearchDirectory.usesDatabase(properties));
    search.setDatabaseDirectory(false);
    assertFalse(JgitSearchDirectory.usesDatabase(properties));
    search.setDatabaseDirectory(null);
    assertThrows(IllegalArgumentException.class, () -> search.setCacheBytes(-1));
    assertThrows(IllegalArgumentException.class, () -> search.setNamespace(" "));
    try (var directory = new JgitSearchDirectory()) {
      var raw = properties.getHibernateProperties();
      for (String segment : new String[] {"commits", "commits.shards.first"}) {
        raw.put("hibernate.search.backend.indexes." + segment + ".directory.root", "existing");
        assertFalse(JgitSearchDirectory.usesDatabase(properties));
        raw.clear();
      }
      raw.put(ROOT, "existing");
      var settings = new Properties();
      settings.putAll(raw);
      directory.configure(source, properties, settings);
      assertEquals("local-filesystem", settings.get(TYPE));
      assertEquals("existing", settings.get(ROOT));
      raw.clear();
      raw.put(TYPE, "local-heap");
      settings.clear();
      settings.putAll(raw);
      directory.configure(source, properties, settings);
      assertEquals("local-heap", settings.get(TYPE));
      assertFalse(settings.containsKey(ROOT));
      raw.clear();
      raw.put("hibernate.search.backend.type", "elasticsearch");
      settings.clear();
      settings.putAll(raw);
      directory.configure(source, properties, settings);
      assertFalse(settings.containsKey(TYPE));
    }
  }

  private static void index(JgitRepositoryService repositories, SessionFactory factory) throws Exception {
    repositories.create(REPOSITORY);
    try (var storage = repositories.open(REPOSITORY)) {
      var repository = storage.repository();
      new CommitIndexer(factory, REPOSITORY).indexCommit(repository, commit(repository));
    }
  }

  private static ObjectId commit(Repository repository) throws Exception {
    ObjectId revision;
    try (ObjectInserter inserter = repository.newObjectInserter()) {
      TreeFormatter tree = new TreeFormatter();
      tree.append("notes.txt", FileMode.REGULAR_FILE,
          inserter.insert(Constants.OBJ_BLOB, "An orchard".getBytes(StandardCharsets.UTF_8)));
      PersonIdent author = new PersonIdent(
          "Test", "test@example.org", Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
      CommitBuilder commit = new CommitBuilder();
      commit.setAuthor(author);
      commit.setCommitter(author);
      commit.setMessage("Add notes");
      commit.setTreeId(inserter.insert(tree));
      revision = inserter.insert(commit);
      inserter.flush();
    }
    RefUpdate update = repository.updateRef(BRANCH);
    update.setNewObjectId(revision);
    assertEquals(RefUpdate.Result.NEW, update.update());
    return revision;
  }
}
