/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.ByteBuffersDataInput;
import org.apache.lucene.store.ByteBuffersIndexInput;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.store.IndexOutput;
import org.apache.lucene.store.Lock;
import org.hibernate.SessionFactory;

/**
 * Database-backed Lucene directory. Multiple directories may share a resource-local Hibernate
 * factory. The caller owns the factory and must close all writers and inputs before closing it.
 * The database must provide durable commits and at least read-committed isolation.
 */
public final class HibernateDirectory extends Directory {
  /** Maximum length of a binary payload, also used to size generated database columns. */
  public static final int MAX_BLOCK_SIZE = 1 << 20;

  private final HibernateStore store;
  private final int blockSize;
  private final BlockCache cache;
  private volatile boolean closed;

  /** Register these classes with the application's Hibernate configuration before bootstrap. */
  public static List<Class<?>> mappedClasses() {
    return List.of(IndexFile.class, IndexBlock.class, IndexLock.class);
  }

  /** Size of new blocks unless configured explicitly. */
  public static final int DEFAULT_BLOCK_SIZE = 32 * 1024;

  /** Maximum shared payload per directory, allocated on demand. */
  public static final long DEFAULT_CACHE_BYTES = 64L << 20;

  /** Open a namespace using 32 KiB blocks and a 64 MiB cache for large files. */
  public HibernateDirectory(SessionFactory factory, String namespace) throws IOException {
    this(factory, namespace, DEFAULT_BLOCK_SIZE, DEFAULT_CACHE_BYTES);
  }

  /**
   * Open or create a logical index in the mapped schema. Existing files retain their block sizes.
   *
   * @param factory application-owned Hibernate ORM factory
   * @param namespace nonblank case-sensitive identifier shared by all nodes of one index
   * @param blockSize bytes per new block, from 512 to 1048576
   * @param cacheBytes payload budget for shared blocks, zero to disable caching
   */
  public HibernateDirectory(SessionFactory factory, String namespace, int blockSize, long cacheBytes)
      throws IOException {
    Objects.requireNonNull(factory, "factory");
    if (namespace.isBlank() || blockSize < 512 || blockSize > MAX_BLOCK_SIZE || cacheBytes < 0) {
      throw new IllegalArgumentException("Invalid namespace, block size or cache capacity");
    }
    for (Class<?> mapping : mappedClasses()) {
      factory.getMetamodel().entity(mapping);
    }
    this.store = new HibernateStore(factory, namespace);
    this.blockSize = blockSize;
    this.cache = new BlockCache(cacheBytes);
  }

  @Override
  protected void ensureOpen() {
    if (closed) {
      throw new AlreadyClosedException("HibernateDirectory is closed");
    }
  }

  @Override
  public String[] listAll() throws IOException {
    ensureOpen();
    return store.list();
  }

  @Override
  public long fileLength(String name) throws IOException {
    ensureOpen();
    return store.length(name);
  }

  @Override
  public void deleteFile(String name) throws IOException {
    ensureOpen();
    store.delete(name);
  }

  @Override
  public void rename(String source, String dest) throws IOException {
    ensureOpen();
    store.rename(source, dest);
  }

  @Override
  public IndexOutput createOutput(String name, IOContext context) throws IOException {
    ensureOpen();
    return new DatabaseOutput(store, name, blockSize);
  }

  /**
   * Import completed files up to 4 MiB in one transaction, including Lucene NRT cache flushes.
   * Finish reading the source before borrowing a connection to avoid nested pool acquisition.
   * The regular streaming path bounds memory for larger files.
   */
  @Override
  public void copyFrom(Directory from, String source, String destination, IOContext context)
      throws IOException {
    ensureOpen();
    long size;
    byte[] inline = null;
    var chunks = new ArrayList<byte[]>();
    DatabaseOutput staged = null;
    try (IndexInput input = from.openInput(source, IOContext.READONCE)) {
      size = input.length();
      if (size > Math.min(4L << 20, 128L * blockSize)) {
        // Keep the original input generation even if the source is renamed concurrently.
        staged = new DatabaseOutput(store, destination, blockSize);
        staged.copyBytes(input, size);
      } else if (size <= blockSize) {
        inline = new byte[(int) size];
        input.readBytes(inline, 0, inline.length);
      } else {
        for (long offset = 0; offset < size; offset += blockSize) {
          byte[] bytes = new byte[(int) Math.min(blockSize, size - offset)];
          input.readBytes(bytes, 0, bytes.length);
          chunks.add(bytes);
        }
      }
    } catch (IOException | RuntimeException | Error failure) {
      if (staged != null) {
        staged.cancel(failure);
      }
      throw failure;
    }
    // A source close can itself fail (e.g. while releasing a pin). Publish only after success.
    if (staged == null) {
      store.insertCopy(destination, blockSize, size, inline, chunks);
    } else {
      staged.close();
    }
  }

  @Override
  public IndexOutput createTempOutput(String prefix, String suffix, IOContext context)
      throws IOException {
    for (;;) {
      long number = ThreadLocalRandom.current().nextLong(Long.MAX_VALUE);
      try {
        return createOutput(getTempFileName(prefix, suffix, number), context);
      } catch (java.nio.file.FileAlreadyExistsException collision) {
        // File creation, not the random number, provides uniqueness.
      }
    }
  }

  @Override
  public IndexInput openInput(String name, IOContext context) throws IOException {
    ensureOpen();
    IndexFile file = store.open(name);
    String description = "HibernateDirectory input " + name;
    if (file.fileSize > file.blockSize) {
      return new DatabaseInput(name, store, file, cache, () -> store.release(file.fileId));
    }
    return inlineInput(name, file.fileSize, file.inlineData);
  }

  static IndexInput inlineInput(String name, long length, byte[] payload) throws IOException {
    byte[] bytes = length == 0 ? new byte[0] : payload;
    if (bytes == null || bytes.length != length) {
      throw new IOException("Invalid inline payload for " + name);
    }
    return new ByteBuffersIndexInput(
        new ByteBuffersDataInput(List.of(ByteBuffer.wrap(bytes))), "HibernateDirectory input " + name);
  }

  /**
   * Open the last commit against a fixed, batched view. Close the returned reader to release
   * its generation pins. To see newer commits, call this method again. For incremental refresh
   * via openIfChanged or SearcherManager, use the standard live directory instead.
   */
  public DirectoryReader openReader() throws IOException {
    ensureOpen();
    return SnapshotDirectory.open(store, cache);
  }

  @Override
  public void sync(Collection<String> names) throws IOException {
    ensureOpen();
    store.checkPublished(names);
  }

  @Override
  public void syncMetaData() {
    ensureOpen();
    // Metadata changes commit before returning to Lucene.
  }

  @Override
  public Lock obtainLock(String name) throws IOException {
    ensureOpen();
    return new DatabaseLock(store, name);
  }

  @Override
  public Set<String> getPendingDeletions() {
    ensureOpen();
    // Unlinked generations retain no reserved names.
    return Set.of();
  }

  /**
   * Offline crash recovery only. Stop every writer and reader in this namespace first.
   * Forgets abandoned reader pins and removes unpublished or unlinked files. Locks are preserved.
   *
   * @return the number of file generations removed
   */
  public int purgeOrphans() throws IOException {
    ensureOpen();
    try (Lock exclusive = obtainLock("write.lock")) {
      exclusive.ensureValid();
      return store.purgeOffline(null);
    }
  }

  /** Current writer token for offline recovery. Presence does not imply a failed writer. */
  public Optional<String> writerLockOwner() throws IOException {
    ensureOpen();
    return Optional.ofNullable(store.writerLockOwner());
  }

  /**
   * Remove an abandoned writer lock and clean up its namespace in one transaction.
   * Stop all processes using this namespace first, including readers. A token check prevents
   * deleting a successor's lock, but cannot distinguish a slow process from a crashed one.
   *
   * @param expectedOwner exact token obtained from {@link #writerLockOwner()}
   * @return the number of file generations removed
   * @throws IOException if the token no longer matches or recovery fails
   */
  public int recoverAbandonedWriter(String expectedOwner) throws IOException {
    ensureOpen();
    return store.purgeOffline(Objects.requireNonNull(expectedOwner, "expectedOwner"));
  }

  @Override
  public void close() {
    closed = true;
    cache.clear();
  }
}
