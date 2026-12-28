/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import static org.apache.lucene.store.IOContext.DEFAULT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.carstenartur.lucene.hibernate.schema.LuceneSchemaMigrations;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class LuceneSchemaMigrationTest {

  @Test
  void packagesTheInitialMigrationForEverySupportedDialect() {
    for (String location : List.of(
        LuceneSchemaMigrations.H2_LOCATION,
        LuceneSchemaMigrations.HSQLDB_LOCATION,
        LuceneSchemaMigrations.POSTGRESQL_LOCATION,
        LuceneSchemaMigrations.SQL_SERVER_LOCATION,
        LuceneSchemaMigrations.ORACLE_LOCATION)) {
      String path = "/" + location.substring("classpath:".length())
          + "/V0_12_3__create_lucene_schema.sql";
      assertNotNull(LuceneSchemaMigrations.class.getResource(path), path);
    }
  }

  static Stream<Arguments> embeddedDatabases() {
    return Stream.of(
        Arguments.of("jdbc:h2:mem:" + UUID.randomUUID(), LuceneSchemaMigrations.H2_LOCATION),
        Arguments.of("jdbc:hsqldb:mem:" + UUID.randomUUID() + ";shutdown=true",
            LuceneSchemaMigrations.HSQLDB_LOCATION));
  }

  @ParameterizedTest
  @MethodSource("embeddedDatabases")
  void migratesAlongsideExistingTablesAndPreservesFilesOnRestart(String url, String location)
      throws Exception {
    try (var connection = DriverManager.getConnection(url, "SA", "");
        var statement = connection.createStatement()) {
      statement.execute("create table application_data (id integer primary key)");
      statement.executeUpdate("insert into application_data values (1)");
      Flyway flyway = Flyway.configure()
          .dataSource(url, "SA", "")
          .locations(location)
          .table(LuceneSchemaMigrations.SCHEMA_HISTORY_TABLE)
          .baselineOnMigrate(true)
          .baselineVersion(LuceneSchemaMigrations.PRE_MIGRATION_BASELINE_VERSION)
          .baselineDescription(LuceneSchemaMigrations.PRE_MIGRATION_BASELINE_DESCRIPTION)
          .load();
      flyway.migrate();
      int blockSize = HibernateDirectory.MAX_BLOCK_SIZE;
      byte[] payload = new byte[blockSize + 1];
      new Random(17).nextBytes(payload);
      try (var factory = validatingFactory(url);
          var directory = new HibernateDirectory(factory, "migration", blockSize, 0);
          var lock = directory.obtainLock("write.lock");
          var output = directory.createOutput("large", DEFAULT)) {
        lock.ensureValid();
        output.writeBytes(payload, 0, payload.length);
      }
      assertEquals(2, count(statement, "select count(*) from lhd_blocks"));
      SQLException duplicate = assertThrows(SQLException.class, () -> statement.executeUpdate("""
          insert into lhd_files (file_id, ns_key, name_key, file_name, file_state,
                                 file_size, block_size, pins)
          select 'duplicate', ns_key, name_key, file_name, file_state,
                 file_size, block_size, pins from lhd_files
          """));
      assertTrue(duplicate.getSQLState().startsWith("23"), duplicate::getMessage);

      flyway.migrate();
      flyway.validate();
      try (var factory = validatingFactory(url);
          var directory = new HibernateDirectory(factory, "migration")) {
        try (var input = directory.openInput("large", DEFAULT)) {
          byte[] actual = new byte[payload.length];
          input.readBytes(actual, 0, actual.length);
          assertArrayEquals(payload, actual);
        }
        directory.deleteFile("large");
      }
      assertEquals(0, count(statement, "select count(*) from lhd_blocks"));
      assertEquals(0, count(statement, "select count(*) from lhd_locks"));
      assertEquals(1, count(statement, "select count(*) from application_data"));
    }
  }

  private static SessionFactory validatingFactory(String url) {
    var configuration = new Configuration()
        .setProperty("jakarta.persistence.jdbc.url", url)
        .setProperty("jakarta.persistence.jdbc.user", "SA")
        .setProperty("jakarta.persistence.jdbc.password", "")
        .setProperty("hibernate.hbm2ddl.auto", "validate");
    HibernateDirectory.mappedClasses().forEach(configuration::addAnnotatedClass);
    return configuration.buildSessionFactory();
  }

  private static int count(Statement statement, String query) throws SQLException {
    try (var rows = statement.executeQuery(query)) {
      assertTrue(rows.next());
      return rows.getInt(1);
    }
  }
}
