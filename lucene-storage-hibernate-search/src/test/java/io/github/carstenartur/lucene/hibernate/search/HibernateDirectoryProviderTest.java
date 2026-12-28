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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.apache.lucene.store.LockFactory;
import org.apache.lucene.store.NoLockFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.hibernate.SessionFactory;
import org.hibernate.search.backend.lucene.lowlevel.directory.spi.DirectoryCreationContext;
import org.hibernate.search.engine.cfg.ConfigurationPropertySource;
import org.hibernate.search.engine.environment.bean.BeanResolver;
import org.hibernate.search.util.common.reporting.EventContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HibernateDirectoryProviderTest {
  private Connection keepAlive;
  private SessionFactory indexes;
  private HibernateDirectoryProvider provider;

  @BeforeAll
  void openStorage() throws SQLException {
    JdbcDataSource source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
    keepAlive = source.getConnection();
    indexes = TestStorage.open(source, "create");
    provider = new HibernateDirectoryProvider(indexes, "tenant");
  }

  @AfterAll
  void closeStorage() throws SQLException {
    try (var connection = keepAlive) {
      if (indexes != null) {
        indexes.close();
      }
    }
  }

  @Test
  void createsDistinctStableNamespaces() {
    String base = provider.namespace("x", Optional.empty());
    assertEquals(64, base.length());
    assertEquals(base, new HibernateDirectoryProvider(indexes, "tenant")
        .namespace("x", Optional.empty()));
    assertNotEquals(base, provider.namespace("X", Optional.empty()));
    assertNotEquals(base, provider.namespace("x", Optional.of("")));
    assertNotEquals(provider.namespace("x:y", Optional.of("z")),
        provider.namespace("x", Optional.of("y:z")));
    assertNotEquals(provider.namespace("x:y", Optional.empty()),
        new HibernateDirectoryProvider(indexes, "tenant:x").namespace("y", Optional.empty()));
    assertNotEquals(provider.namespace("東京", Optional.of("1")),
        provider.namespace("東京", Optional.of("2")));
    assertThrows(IllegalArgumentException.class,
        () -> new HibernateDirectoryProvider(indexes, "   "));
    assertThrows(IllegalArgumentException.class,
        () -> provider.namespace(String.valueOf(Character.MIN_HIGH_SURROGATE), Optional.empty()));
  }

  @Test
  void cacheBudgetIsOptionalAndIndependentOfStorageIdentity() throws Exception {
    assertThrows(IllegalArgumentException.class,
        () -> new HibernateDirectoryProvider(indexes, "tenant", -1));
    var uncached = new HibernateDirectoryProvider(indexes, "tenant", 0);
    var context = new Context(Optional.empty());
    try (var writer = provider.createDirectoryHolder(context);
        var reader = uncached.createDirectoryHolder(context)) {
      writer.start();
      reader.start();
      try (var out = writer.get().createOutput("probe", org.apache.lucene.store.IOContext.DEFAULT)) {
        out.writeByte((byte) 42);
      }
      try (var input = reader.get().openInput("probe", org.apache.lucene.store.IOContext.DEFAULT)) {
        assertEquals(42, input.readByte());
      } finally {
        writer.get().deleteFile("probe");
      }
    }
  }

  @Test
  void cannotDisableDatabaseLocking() {
    assertThrows(IllegalArgumentException.class, () -> provider.createDirectoryHolder(
        new Context(Optional.of(() -> NoLockFactory.INSTANCE))));
  }

  @Test
  void allocatesResourcesOnlyAtStartAndReleasesThemOnce() throws Exception {
    var holder = provider.createDirectoryHolder(new Context(Optional.empty()));
    assertThrows(IllegalStateException.class, holder::get);
    try (holder) {
      holder.start();
      var directory = holder.get();
      holder.start();
      assertSame(directory, holder.get());
      assertEquals(0, directory.listAll().length);
    }
    holder.close();
    assertThrows(IllegalStateException.class, holder::get);
    assertThrows(IllegalStateException.class, holder::start);
  }

  private record Context(Optional<Supplier<LockFactory>> createConfiguredLockFactorySupplier)
      implements DirectoryCreationContext {
    @Override public String indexName() { return "index"; }
    @Override public Optional<String> shardId() { return Optional.of("A"); }
    @Override public EventContext eventContext() { throw new UnsupportedOperationException(); }
    @Override public BeanResolver beanResolver() { throw new UnsupportedOperationException(); }
    @Override public ConfigurationPropertySource configurationPropertySource() {
      throw new UnsupportedOperationException();
    }
  }
}
