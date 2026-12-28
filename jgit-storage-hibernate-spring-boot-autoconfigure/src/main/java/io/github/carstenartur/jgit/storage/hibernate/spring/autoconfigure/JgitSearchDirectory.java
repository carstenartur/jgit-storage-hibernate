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
import io.github.carstenartur.lucene.hibernate.search.HibernateDirectoryProvider;
import java.util.List;
import java.util.Properties;
import javax.sql.DataSource;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;

/** Owns the index persistence unit for the lifetime of the dependent Git session factory. */
final class JgitSearchDirectory implements AutoCloseable {
  private static final String BACKEND = "hibernate.search.backend.type";
  private static final String DIRECTORY = "hibernate.search.backend.directory.";
  private static final String TYPE = DIRECTORY + "type";
  private static final String ROOT = DIRECTORY + "root";
  private static final String FILESYSTEM = "local-filesystem";

  private SessionFactory storage;

  static boolean usesDatabase(JgitStorageHibernateProperties properties) {
    var search = properties.getSearch();
    var settings = properties.getHibernateProperties();
    return search.isEnabled()
        && !Boolean.FALSE.equals(search.getDatabaseDirectory())
        && !search.hasDirectory()
        && !"false".equalsIgnoreCase(settings.get("hibernate.search.enabled"))
        && "lucene".equals(settings.getOrDefault(BACKEND, "lucene"))
        && settings.keySet().stream().noneMatch(JgitSearchDirectory::isDirectoryOverride);
  }

  private static boolean isDirectoryOverride(String key) {
    return key.startsWith(DIRECTORY)
        || (key.startsWith("hibernate.search.backend.indexes.") && key.contains(".directory."));
  }

  void configure(DataSource source, JgitStorageHibernateProperties properties, Properties settings) {
    settings.putIfAbsent(BACKEND, "lucene");
    if (!"lucene".equals(settings.get(BACKEND))) {
      return;
    }
    var search = properties.getSearch();
    if (!usesDatabase(properties)) {
      settings.putIfAbsent(TYPE, FILESYSTEM);
      if (FILESYSTEM.equals(settings.get(TYPE))) {
        settings.putIfAbsent(ROOT, search.getDirectory());
      }
      return;
    }

    // Search needs its directories before the Git SessionFactory can finish bootstrapping.
    // Use independent resource-local transactions on the same connection pool.
    var directorySettings = new Properties();
    directorySettings.put("hibernate.connection.datasource", source);
    directorySettings.put("hibernate.search.enabled", "false");
    directorySettings.put("hibernate.hbm2ddl.auto", "validate");
    for (String key : List.of("hibernate.default_schema", "hibernate.default_catalog",
        "hibernate.dialect", "hibernate.jdbc.batch_size", "hibernate.jdbc.time_zone")) {
      if (settings.containsKey(key)) {
        directorySettings.put(key, settings.get(key));
      }
    }
    var config = new Configuration().addProperties(directorySettings);
    HibernateDirectory.mappedClasses().forEach(config::addAnnotatedClass);
    storage = config.buildSessionFactory();
    settings.put(TYPE, new HibernateDirectoryProvider(
        storage, search.getNamespace(), search.getCacheBytes()));
  }

  @Override
  public void close() {
    if (storage != null) {
      storage.close();
      storage = null;
    }
  }
}
