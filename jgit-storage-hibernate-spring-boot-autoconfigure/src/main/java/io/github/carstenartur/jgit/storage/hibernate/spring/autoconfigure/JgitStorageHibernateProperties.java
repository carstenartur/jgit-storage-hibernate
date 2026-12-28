/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 *
 * This program and the accompanying materials are made available under the
 * terms of the BSD 3-Clause License.
 *
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.jgit.storage.hibernate.spring.autoconfigure;

import io.github.carstenartur.lucene.hibernate.HibernateDirectory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** External configuration for the dedicated jgit-storage-hibernate persistence context. */
@ConfigurationProperties("jgit.storage.hibernate")
public class JgitStorageHibernateProperties {

  /** Schema action performed before the dedicated Hibernate SessionFactory is created. */
  public enum SchemaAction {
    /** Apply every pending module-owned Flyway migration. */
    MIGRATE,
    /** Validate migration history without applying changes. */
    VALIDATE,
    /** Leave schema lifecycle entirely to the application. */
    NONE
  }

  private boolean enabled = true;
  private SchemaAction schemaAction = SchemaAction.MIGRATE;
  private boolean baselineOnMigrate;
  private String defaultBranch = "main";
  private final Search search = new Search();
  private final Map<String, String> hibernateProperties = new LinkedHashMap<>();
  private final List<String> repositories = new ArrayList<>();

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  public SchemaAction getSchemaAction() {
    return schemaAction;
  }

  public void setSchemaAction(SchemaAction schemaAction) {
    this.schemaAction = schemaAction;
  }

  public boolean isBaselineOnMigrate() {
    return baselineOnMigrate;
  }

  public void setBaselineOnMigrate(boolean baselineOnMigrate) {
    this.baselineOnMigrate = baselineOnMigrate;
  }

  public String getDefaultBranch() {
    return defaultBranch;
  }

  public void setDefaultBranch(String defaultBranch) {
    this.defaultBranch = defaultBranch;
  }

  public Search getSearch() {
    return search;
  }

  public Map<String, String> getHibernateProperties() {
    return hibernateProperties;
  }

  public List<String> getRepositories() {
    return repositories;
  }

  /** Optional generic Git-history projection configuration. */
  public static class Search {

    private boolean enabled;
    private String filesystemRoot = "./target/jgit-storage-search";
    private String directory;
    private Boolean databaseDirectory;
    private long cacheBytes = HibernateDirectory.DEFAULT_CACHE_BYTES;
    private String namespace = "jgit-storage-hibernate";

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    /** Fallback path when database storage is disabled without selecting a directory. */
    public String getFilesystemRoot() {
      return filesystemRoot;
    }

    public void setFilesystemRoot(String filesystemRoot) {
      this.filesystemRoot = filesystemRoot;
    }

    public String getDirectory() {
      return hasDirectory() ? directory : filesystemRoot;
    }

    public void setDirectory(String directory) {
      this.directory = directory;
    }

    boolean hasDirectory() {
      return directory != null && !directory.isBlank();
    }

    /** Defaults to database storage for new installations without an explicit directory. */
    public Boolean getDatabaseDirectory() {
      return databaseDirectory;
    }

    public void setDatabaseDirectory(Boolean databaseDirectory) {
      this.databaseDirectory = databaseDirectory;
    }

    /** Shared payload cache per active Lucene directory, in bytes. Zero disables it. */
    public long getCacheBytes() {
      return cacheBytes;
    }

    public void setCacheBytes(long cacheBytes) {
      if (cacheBytes < 0) {
        throw new IllegalArgumentException("Search cache bytes cannot be negative");
      }
      this.cacheBytes = cacheBytes;
    }

    /** Stable application name for isolating indexes on a shared data source. */
    public String getNamespace() {
      return namespace;
    }

    public void setNamespace(String namespace) {
      if (namespace == null || namespace.isBlank()) {
        throw new IllegalArgumentException("Search namespace cannot be blank");
      }
      this.namespace = namespace;
    }
  }
}
