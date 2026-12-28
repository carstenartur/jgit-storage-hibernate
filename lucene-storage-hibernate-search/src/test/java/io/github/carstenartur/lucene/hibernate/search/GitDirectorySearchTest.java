/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 *
 * This program and the accompanying materials are made available under the
 * terms of the BSD 3-Clause License.
 *
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.carstenartur.jgit.storage.hibernate.DefaultHibernateRepositoryFactory;
import io.github.carstenartur.jgit.storage.hibernate.HibernateGitStorage;
import io.github.carstenartur.jgit.storage.hibernate.RepositoryName;
import io.github.carstenartur.jgit.storage.hibernate.config.HibernateSessionFactoryProvider;
import io.github.carstenartur.jgit.storage.hibernate.search.SearchEntities;
import io.github.carstenartur.jgit.storage.hibernate.search.entity.GitCommitIndex;
import io.github.carstenartur.jgit.storage.hibernate.search.service.CommitHistoryQuery;
import io.github.carstenartur.jgit.storage.hibernate.search.service.CommitIndexer;
import io.github.carstenartur.jgit.storage.hibernate.search.service.GitHistorySearchService;
import io.github.carstenartur.lucene.hibernate.HibernateDirectory;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;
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

/** Exercise both the Git pack store and Lucene on one database across an ORM restart. */
class GitDirectorySearchTest {
  private static final String REPOSITORY = "history";
  private static final String BRANCH = "refs/heads/main";

  /** Entry point for the read-only container test without a test runner writing reports. */
  public static void main(String[] args) throws Exception {
    var test = new GitDirectorySearchTest();
    test.coreAndDirectLuceneShareOneExistingSessionFactory();
    test.reopensCommitAndFindsChangedFileContentsWithoutReindexing();
  }

  @Test
  void coreAndDirectLuceneShareOneExistingSessionFactory() throws Exception {
    JdbcDataSource source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
    Properties settings = new Properties();
    settings.put("hibernate.connection.datasource", source);
    settings.put("hibernate.hbm2ddl.auto", "create-drop");
    settings.put("hibernate.search.enabled", "false");
    try (Connection keepAlive = source.getConnection();
        var orm = new HibernateSessionFactoryProvider(settings, HibernateDirectory.mappedClasses());
        var storage = open(orm)) {
      ObjectId revision = commit(storage.repository());
      try (var index = new HibernateDirectory(orm.getSessionFactory(), REPOSITORY);
          var analyzer = new StandardAnalyzer();
          var writer = new IndexWriter(index, new IndexWriterConfig(analyzer))) {
        Document document = new Document();
        document.add(new StringField("commit", revision.name(), Field.Store.YES));
        writer.addDocument(document);
      }
      try (var index = new HibernateDirectory(orm.getSessionFactory(), REPOSITORY);
          var reader = DirectoryReader.open(index)) {
        var head = storage.repository().resolve(BRANCH);
        assertEquals(revision, head);
        assertEquals(1, new IndexSearcher(reader).count(new TermQuery(new Term("commit", head.name()))));
      }
    }
  }

  @Test
  void reopensCommitAndFindsChangedFileContentsWithoutReindexing() throws Exception {
    JdbcDataSource source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
    try (Connection keepAlive = source.getConnection()) {
      ObjectId revision;
      try (var indexes = TestStorage.open(source, "create");
          var orm = start(source, indexes, "team", "create");
          var storage = open(orm)) {
        revision = commit(storage.repository());
        new CommitIndexer(orm.getSessionFactory(), REPOSITORY)
            .indexCommit(storage.repository(), revision);
        assertEquals(List.of(revision.name()), search(orm));
      }
      // The relational projection is still present. A separate Lucene namespace is empty.
      try (var indexes = TestStorage.open(source, "validate");
          var other = start(source, indexes, "Team", "none")) {
        assertEquals(List.of(), search(other));
      }
      try (var indexes = TestStorage.open(source, "validate");
          var reopened = start(source, indexes, "team", "none");
          var storage = open(reopened)) {
        assertEquals(revision, storage.repository().resolve(BRANCH));
        assertEquals(List.of(revision.name()), search(reopened));
      }
    }
  }

  private static HibernateSessionFactoryProvider start(
      DataSource source, SessionFactory indexes, String application, String ddl) {
    Properties settings = new Properties();
    settings.put("hibernate.connection.datasource", source);
    settings.put("hibernate.hbm2ddl.auto", ddl);
    settings.put("hibernate.search.backend.type", "lucene");
    settings.put("hibernate.search.backend.directory.type",
        new HibernateDirectoryProvider(indexes, application));
    settings.put("hibernate.search.indexing.plan.synchronization.strategy", "sync");
    return new HibernateSessionFactoryProvider(settings, SearchEntities.annotatedClasses());
  }

  private static HibernateGitStorage open(HibernateSessionFactoryProvider orm) throws Exception {
    return new DefaultHibernateRepositoryFactory(orm.getSessionFactory())
        .open(new RepositoryName(REPOSITORY));
  }

  private static List<String> search(HibernateSessionFactoryProvider orm) {
    var query = CommitHistoryQuery.forRepository(REPOSITORY).matchingText("orchard").build();
    return new GitHistorySearchService(orm.getSessionFactory()).findChanges(query).stream()
        .map(GitCommitIndex::getObjectId)
        .toList();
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
