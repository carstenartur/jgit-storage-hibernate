/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.BufferedIndexInput;
import org.apache.lucene.store.IndexInput;

/** One durable pin per root input. Lucene may abandon clones without calling close on them. */
final class DatabaseInput extends BufferedIndexInput {
  private final HibernateStore store;
  private final IndexFile file;
  private final BlockCache cache;
  private final long start;
  private final long size;
  private final AtomicBoolean released;
  private final boolean vector;
  private Closeable releasePin;
  private long current = -1;
  private byte[] data;

  DatabaseInput(String name, HibernateStore store, IndexFile file, BlockCache cache,
      Closeable releasePin) {
    this("HibernateDirectory input " + name, store, file, cache, 0, file.fileSize,
        new AtomicBoolean(), vectorFile(name));
    this.releasePin = releasePin;
  }

  private DatabaseInput(String description, HibernateStore store, IndexFile file, BlockCache cache,
      long start, long size, AtomicBoolean released, boolean vector) {
    super(description, Math.min(BUFFER_SIZE, file.blockSize));
    this.store = store;
    this.file = file;
    this.cache = cache;
    this.start = start;
    this.size = size;
    this.released = released;
    this.vector = vector;
  }

  // Lucene passes the logical entry name to slice() for compound files. Unknown
  // codecs use the ordinary block path. The hint affects I/O only, never decoding.
  private static boolean vectorFile(String name) {
    return name != null && (name.endsWith(".vec") || name.endsWith(".vex") || name.endsWith(".veq"));
  }

  @Override
  public long length() {
    return size;
  }

  @Override
  protected void readInternal(ByteBuffer target) throws IOException {
    try {
      fill(target);
    } catch (IOException | RuntimeException failure) {
      // BufferedIndexInput has already set the prospective refill limit. Never let a retry
      // observe bytes left over from an earlier refill or a partially completed range.
      target.limit(0);
      throw failure;
    }
  }

  private void fill(ByteBuffer target) throws IOException {
    if (released.get()) {
      throw new AlreadyClosedException("Input closed");
    }
    long position = getFilePointer();
    if (target.remaining() > size - position) {
      throw new EOFException(toString());
    }
    long absolute = start + position;
    while (target.hasRemaining()) {
      long number = absolute / file.blockSize;
      int offset = (int) (absolute % file.blockSize);
      if (number != current) {
        data = cache.load(store, file, number, access(number));
        current = number;
      }
      int count = Math.min(target.remaining(), data.length - offset);
      target.put(data, offset, count);
      absolute += count;
    }
  }

  private BlockCache.Access access(long number) {
    // Leave the first read (often just a codec header) and linear scans alone.
    if (current < 0) {
      return BlockCache.Access.SINGLE;
    }
    if (number == current + 1) {
      return BlockCache.Access.SEQUENTIAL;
    }
    return vector ? BlockCache.Access.VECTOR : BlockCache.Access.SINGLE;
  }

  @Override
  protected void seekInternal(long position) throws IOException {
    if (position < 0 || position > size) {
      throw new EOFException("Invalid seek " + position + " in " + this);
    }
  }

  @Override
  public DatabaseInput clone() {
    DatabaseInput copy = (DatabaseInput) super.clone();
    copy.releasePin = null;
    return copy;
  }

  @Override
  public IndexInput slice(String description, long offset, long length) {
    if (offset < 0 || length < 0 || length > size - offset) {
      throw new IllegalArgumentException("Invalid slice in " + this);
    }
    return new DatabaseInput(getFullSliceDescription(description), store, file, cache,
        start + offset, length, released, vector || vectorFile(description));
  }

  @Override
  public void close() throws IOException {
    if (releasePin != null && released.compareAndSet(false, true)) {
      releasePin.close();
    }
    data = null;
    current = -1;
  }
}
