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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import org.apache.lucene.store.Directory;
import org.hibernate.SessionFactory;
import org.hibernate.search.backend.lucene.lowlevel.directory.spi.DirectoryCreationContext;
import org.hibernate.search.backend.lucene.lowlevel.directory.spi.DirectoryHolder;
import org.hibernate.search.backend.lucene.lowlevel.directory.spi.DirectoryProvider;

/**
 * Opens a database-backed Lucene directory for each Hibernate Search index and shard.
 *
 * <p>Pass an instance as the value of {@code hibernate.search.backend.directory.type}.
 * The caller owns the storage session factory and must keep it available until Search shuts down.
 * Use a different application namespace for each independently managed backend.
 */
public final class HibernateDirectoryProvider implements DirectoryProvider {
  private final SessionFactory storage;
  private final String application;
  private final long cacheBytes;

  /**
   * @param storage separately bootstrapped factory mapped with {@link HibernateDirectory#mappedClasses()}
   * @param application stable, non-blank namespace for this backend
   */
  public HibernateDirectoryProvider(SessionFactory storage, String application) {
    this(storage, application, HibernateDirectory.DEFAULT_CACHE_BYTES);
  }

  /**
   * @param storage separately mapped, application-owned storage factory
   * @param application stable namespace of the backend
   * @param cacheBytes shared block budget per index directory or shard, zero to disable
   */
  public HibernateDirectoryProvider(SessionFactory storage, String application, long cacheBytes) {
    if (cacheBytes < 0) {
      throw new IllegalArgumentException("Negative Lucene block cache capacity");
    }
    this.cacheBytes = cacheBytes;
    this.storage = Objects.requireNonNull(storage, "storage");
    this.application = Objects.requireNonNull(application, "application");
    if (application.isBlank()) {
      throw new IllegalArgumentException("Application namespace must not be blank");
    }
  }

  @Override
  public DirectoryHolder createDirectoryHolder(DirectoryCreationContext context) {
    if (context.createConfiguredLockFactorySupplier().isPresent()) {
      throw new IllegalArgumentException(
          "Remove directory.locking.strategy: this provider requires database locking");
    }
    return new Holder(namespace(context.indexName(), context.shardId()));
  }

  /**
   * Resolve the storage namespace for inspection and maintenance.
   * The mapping is versioned, case-sensitive and independent of database collation.
   *
   * @param indexName exact Hibernate Search index name
   * @param shardId exact shard identifier, or empty for an unsharded index
   * @return the 64-character storage namespace
   */
  public String namespace(String indexName, Optional<String> shardId) {
    // Lengths count Java string units. A presence marker distinguishes no shard from "".
    String identity = "hs1:" + application.length() + ":" + application
        + indexName.length() + ":" + indexName + shardId.map(id -> "+" + id).orElse("-");
    if (!StandardCharsets.UTF_8.newEncoder().canEncode(identity)) {
      throw new IllegalArgumentException("Malformed Unicode in directory identity");
    }
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(identity.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("The Java runtime must provide SHA-256", impossible);
    }
  }

  private final class Holder implements DirectoryHolder {
    private final String namespace;
    private volatile Directory directory;
    private boolean closed;

    Holder(String namespace) {
      this.namespace = namespace;
    }

    @Override
    public synchronized void start() throws IOException {
      if (closed) {
        throw new IllegalStateException("Directory holder is closed");
      }
      if (directory == null) {
        directory = new HibernateDirectory(
            storage, namespace, HibernateDirectory.DEFAULT_BLOCK_SIZE, cacheBytes);
      }
    }

    @Override
    public Directory get() {
      Directory current = directory;
      if (current == null) {
        throw new IllegalStateException("Directory holder is not running");
      }
      return current;
    }

    @Override
    public synchronized void close() throws IOException {
      closed = true;
      Directory current = directory;
      directory = null;
      if (current != null) {
        current.close();
      }
    }
  }
}
