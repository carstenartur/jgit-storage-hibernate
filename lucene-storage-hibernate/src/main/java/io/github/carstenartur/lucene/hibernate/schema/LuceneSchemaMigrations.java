/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate.schema;

/**
 * Classpath locations for the Flyway SQL migrations bundled with the Hibernate Lucene directory.
 *
 * <p>Use a separate history table for the directory, even when it shares a schema with Git storage
 * or search projections. Baseline a nonempty schema at zero only if it has no directory tables.
 */
public final class LuceneSchemaMigrations {

  /** Flyway location for H2 migrations. */
  public static final String H2_LOCATION =
      "classpath:db/migration/jgit-storage-hibernate/lucene/h2";

  /** Flyway location for HSQLDB migrations. */
  public static final String HSQLDB_LOCATION =
      "classpath:db/migration/jgit-storage-hibernate/lucene/hsqldb";

  /** Flyway location for PostgreSQL migrations. */
  public static final String POSTGRESQL_LOCATION =
      "classpath:db/migration/jgit-storage-hibernate/lucene/postgresql";

  /** Flyway location for Microsoft SQL Server migrations. */
  public static final String SQL_SERVER_LOCATION =
      "classpath:db/migration/jgit-storage-hibernate/lucene/sqlserver";

  /** Flyway location for Oracle migrations. */
  public static final String ORACLE_LOCATION =
      "classpath:db/migration/jgit-storage-hibernate/lucene/oracle";

  /** Dedicated Flyway history for Lucene directory tables. */
  public static final String SCHEMA_HISTORY_TABLE = "jgit_storage_hibernate_lucene_schema_history";

  /** Baseline for a schema that already contains unrelated tables. */
  public static final String PRE_MIGRATION_BASELINE_VERSION = "0";

  /** Description recorded before installing the first directory migration. */
  public static final String PRE_MIGRATION_BASELINE_DESCRIPTION =
      "before lucene-storage-hibernate migrations";

  private LuceneSchemaMigrations() {}
}
