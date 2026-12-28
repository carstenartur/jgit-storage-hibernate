/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.store.IndexOutput;
import org.apache.lucene.store.Lock;

/** Read-only fixed view. Each retained block input keeps the entire pin set alive. */
final class SnapshotDirectory extends Directory {
  private final HibernateStore store;
  private final BlockCache cache;
  private final SnapshotFiles files;
  private final AtomicBoolean closed = new AtomicBoolean();
  private final AtomicInteger references = new AtomicInteger(1);

  private SnapshotDirectory(HibernateStore store, BlockCache cache, SnapshotFiles files) {
    this.store = store;
    this.cache = cache;
    this.files = files;
  }

  static DirectoryReader open(HibernateStore store, BlockCache cache) throws IOException {
    for (int attempt = 1; ; attempt++) {
      SnapshotFiles files;
      try {
        files = store.snapshot();
      } catch (NoSuchFileException race) {
        if (attempt >= 3) {
          throw race;
        }
        continue;
      }
      var directory = new SnapshotDirectory(store, cache, files);
      try {
        DirectoryReader reader = DirectoryReader.open(directory);
        reader.getReaderCacheHelper().addClosedListener(key -> directory.close());
        return reader;
      } catch (IOException | RuntimeException | Error failure) {
        try {
          directory.close();
        } catch (IOException cleanup) {
          failure.addSuppressed(cleanup);
          throw failure;
        }
        // Under locking READ COMMITTED a concurrent commit can move behind a scanning
        // cursor. Lucene sometimes wraps a missing segment in CorruptIndexException.
        if (attempt < 3 && failure instanceof IOException && missingFile(failure)) {
          continue;
        }
        throw failure;
      }
    }
  }

  private static boolean missingFile(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof NoSuchFileException || cause instanceof java.io.FileNotFoundException) {
        return true;
      }
    }
    return false;
  }

  @Override
  protected void ensureOpen() {
    if (closed.get()) {
      throw new AlreadyClosedException("Reader snapshot closed");
    }
  }

  @Override
  public String[] listAll() {
    ensureOpen();
    return files.names();
  }

  @Override
  public long fileLength(String name) throws IOException {
    ensureOpen();
    return files.get(name).fileSize;
  }

  @Override
  public IndexInput openInput(String name, IOContext context) throws IOException {
    ensureOpen();
    IndexFile file = files.get(name);
    if (file.fileSize <= file.blockSize) {
      byte[] bytes = file.inlineData;
      if (bytes == null && file.fileSize > 0) {
        bytes = store.inline(file.fileId);
      }
      return HibernateDirectory.inlineInput(name, file.fileSize, bytes);
    }
    // A caller may retain a leaf reader past the parent's final decRef.
    if (references.getAndUpdate(n -> n == 0 ? 0 : n + 1) == 0) {
      throw new AlreadyClosedException("Reader snapshot released");
    }
    return new DatabaseInput("HibernateDirectory snapshot " + name, store, file, cache, this::release);
  }

  private void release() throws IOException {
    if (references.decrementAndGet() == 0) {
      files.release(store);
    }
  }

  @Override
  public void close() throws IOException {
    if (closed.compareAndSet(false, true)) {
      release();
    }
  }

  @Override
  public Set<String> getPendingDeletions() {
    return Set.of();
  }

  @Override
  public IndexOutput createOutput(String name, IOContext context) {
    throw new UnsupportedOperationException();
  }

  @Override
  public IndexOutput createTempOutput(String prefix, String suffix, IOContext context) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void deleteFile(String name) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void rename(String from, String to) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void sync(Collection<String> names) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void syncMetaData() {
    throw new UnsupportedOperationException();
  }

  @Override
  public Lock obtainLock(String name) {
    throw new UnsupportedOperationException();
  }
}
