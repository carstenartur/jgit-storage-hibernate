/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.IndexOutput;

/** Stage bounded batches under an invisible generation, publishing only a complete file. */
final class DatabaseOutput extends IndexOutput {
  private final HibernateStore store;
  private final String id;
  private final int blockSize;
  private final int batchSize;
  private final CRC32 checksum = new CRC32();
  private final List<IndexBlock> pending = new ArrayList<>();
  private byte[] buffer;
  private long nextBlock;
  private int used;
  private boolean closed;

  DatabaseOutput(HibernateStore store, String name, int blockSize) throws IOException {
    super("HibernateDirectory output " + name, name);
    this.store = store;
    this.blockSize = blockSize;
    this.batchSize = Math.min(32, (1 << 20) / blockSize);
    this.buffer = new byte[Math.min(1024, blockSize)];
    this.id = store.reserve(name, blockSize);
  }

  @Override
  public long getFilePointer() {
    return nextBlock * blockSize + used;
  }

  @Override
  public long getChecksum() {
    return checksum.getValue();
  }

  @Override
  public void writeByte(byte value) throws IOException {
    ensureSpace(1);
    buffer[used++] = value;
    checksum.update(value);
  }

  @Override
  public void writeBytes(byte[] data, int offset, int length) throws IOException {
    Objects.checkFromIndexSize(offset, length, data.length);
    while (length > 0) {
      ensureSpace(length);
      int count = Math.min(length, buffer.length - used);
      System.arraycopy(data, offset, buffer, used, count);
      checksum.update(data, offset, count);
      used += count;
      offset += count;
      length -= count;
    }
  }

  private void ensureSpace(int requested) throws IOException {
    if (closed) {
      throw new AlreadyClosedException("Closed output " + getName());
    }
    if (used < buffer.length) {
      return;
    }
    if (used < blockSize) {
      int needed = used + Math.min(requested, blockSize - used);
      buffer = Arrays.copyOf(buffer, Math.min(blockSize, Math.max(needed, used * 2)));
      return;
    }
    pending.add(new IndexBlock(id, nextBlock++, buffer));
    if (pending.size() == batchSize) {
      try {
        store.append(pending);
        pending.clear();
      } catch (IOException failure) {
        abort(failure);
        throw failure;
      }
    }
    used = 0;
    buffer = new byte[blockSize];
  }

  void cancel(Throwable failure) {
    if (!closed) {
      abort(failure);
    }
  }

  private void abort(Throwable failure) {
    closed = true;
    try {
      store.discard(id);
    } catch (IOException cleanup) {
      failure.addSuppressed(cleanup);
    }
  }

  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    try {
      byte[] tail = used == buffer.length ? buffer : Arrays.copyOf(buffer, used);
      if (nextBlock != 0) {
        pending.add(new IndexBlock(id, nextBlock, tail));
      }
      store.publish(id, getFilePointer(), nextBlock == 0 ? tail : null, pending);
    } catch (IOException failure) {
      abort(failure);
      throw failure;
    } finally {
      pending.clear();
      buffer = null;
    }
  }
}
