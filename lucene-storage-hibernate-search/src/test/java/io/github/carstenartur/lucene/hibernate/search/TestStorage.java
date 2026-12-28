/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 *
 * This program and the accompanying materials are made available under the
 * terms of the BSD 3-Clause License.
 *
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate.search;

import io.github.carstenartur.lucene.hibernate.HibernateDirectory;
import java.util.Properties;
import javax.sql.DataSource;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;

final class TestStorage {
  private TestStorage() {}

  static SessionFactory open(DataSource source, String ddl) {
    Properties settings = new Properties();
    settings.put("hibernate.connection.datasource", source);
    settings.put("hibernate.search.enabled", "false");
    settings.put("hibernate.hbm2ddl.auto", ddl);
    Configuration configuration = new Configuration().addProperties(settings);
    HibernateDirectory.mappedClasses().forEach(configuration::addAnnotatedClass);
    return configuration.buildSessionFactory();
  }
}
