/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;

/** Bounded LRU by payload bytes. Never perform ORM work while holding the cache monitor. */
final class BlockCache {
  private final LinkedHashMap<IndexBlock.Key, byte[]> blocks = new LinkedHashMap<>(16, 0.75f, true);
  private final long capacity;
  private long used;

  BlockCache(long capacity) {
    this.capacity = capacity;
  }

  byte[] load(HibernateStore store, IndexFile file, long number, boolean sequential)
      throws IOException {
    var key = new IndexBlock.Key(file.fileId, number);
    // Read ahead only after consecutive accesses. Do not evict the requested block on prefetch.
    long remaining = 1 + (file.fileSize - 1) / file.blockSize - number;
    long window = Math.min(capacity, 256 * 1024) / file.blockSize;
    int count = sequential ? (int) Math.max(1, Math.min(remaining, Math.min(8, window))) : 1;
    if (capacity > 0) {
      synchronized (blocks) {
        byte[] cached = blocks.get(key);
        if (cached != null) {
          return cached;
        }
        for (int i = 1; i < count; i++) {
          if (blocks.containsKey(new IndexBlock.Key(file.fileId, number + i))) {
            count = i;
            break;
          }
        }
      }
    }
    List<byte[]> loaded = store.readBlocks(file.fileId, number, count);
    if (loaded.size() != count) {
      throw new IOException("Incomplete block range for " + key);
    }
    for (int i = 0; i < count; i++) {
      long offset = (number + i) * file.blockSize;
      if (loaded.get(i).length != Math.min(file.blockSize, file.fileSize - offset)) {
        throw new IOException("Invalid block length in " + file.fileId + " at " + offset);
      }
    }
    if (capacity == 0) {
      return loaded.getFirst();
    }
    synchronized (blocks) {
      for (int i = count - 1; i >= 0; i--) {
        byte[] data = loaded.get(i);
        if (data.length <= capacity
            && blocks.putIfAbsent(new IndexBlock.Key(file.fileId, number + i), data) == null) {
          used += data.length;
        }
      }
      while (used > capacity) {
        used -= blocks.pollFirstEntry().getValue().length;
      }
    }
    return loaded.getFirst();
  }

  void clear() {
    synchronized (blocks) {
      blocks.clear();
      used = 0;
    }
  }
}
