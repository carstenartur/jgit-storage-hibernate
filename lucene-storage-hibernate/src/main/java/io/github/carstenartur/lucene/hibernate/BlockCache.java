/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Byte-bounded cache shared by ordinary blocks and aligned vector windows. A window is
 * promoted and evicted as a unit, so a seek cannot leave scattered holes to refill.
 * No ORM operation runs under the cache monitor.
 */
final class BlockCache {
  private static final int MAX_VECTOR_BLOCKS = 16;
  private static final int VICTIM_SCAN_LIMIT = 64;
  private static final int AGE_INTERVAL = 8;
  private static final int MAX_VECTOR_BYTES = 512 * 1024;

  enum Access { SINGLE, SEQUENTIAL, VECTOR }

  private record Key(String id, long first, boolean window) {}
  private record Page(byte[][] blocks, int bytes) {}

  private final LinkedHashMap<Key, Page> pages = new LinkedHashMap<>(16, 0.75f, true);
  private final long capacity;
  private long used;
  private int vectorEvictions;

  BlockCache(long capacity) {
    this.capacity = capacity;
  }

  byte[] load(HibernateStore store, IndexFile file, long number, Access access) throws IOException {
    // All views of one immutable file agree on the grid, even after a rename. Limit
    // speculative reads to 1/16 of the cache so small caches retain independent pages.
    int width = Math.clamp(Math.min(capacity / 16, MAX_VECTOR_BYTES) / file.blockSize,
        1, MAX_VECTOR_BLOCKS);
    long total = 1 + (file.fileSize - 1) / file.blockSize;
    boolean vectorSeek = access == Access.VECTOR;
    long first = vectorSeek ? number - number % width : number;
    int count = (int) Math.min(total - first, vectorSeek ? width : 1);
    if (capacity > 0) {
      synchronized (pages) {
        byte[] cached = lookup(file.fileId, number, width);
        if (cached != null) {
          return cached;
        }
        if (access == Access.SEQUENTIAL) {
          long limit = Math.min(8, Math.min(capacity, 256 * 1024) / file.blockSize);
          while (count < limit && count < total - first
              && lookup(file.fileId, first + count, width) == null) {
            count++;
          }
        }
      }
    }

    List<byte[]> loaded = store.readBlocks(file.fileId, first, count);
    int bytes = validate(file, first, count, loaded);
    if (capacity > 0) {
      synchronized (pages) {
        if (vectorSeek && count > 1) {
          // A compound file can also be accessed as ordinary blocks. Replace any
          // earlier singletons and let a concurrently fetched window win.
          Key key = new Key(file.fileId, first, true);
          if (pages.get(key) == null) {
            for (int i = 0; i < count; i++) {
              Page prior = pages.remove(new Key(file.fileId, first + i, false));
              if (prior != null) {
                used -= prior.bytes();
              }
            }
            put(key, new Page(loaded.toArray(byte[][]::new), bytes));
          }
        } else {
          // Make the requested block the most recent, after its sequential lookahead.
          for (int i = count - 1; i >= 0; i--) {
            byte[] data = loaded.get(i);
            if (data.length <= capacity && lookup(file.fileId, first + i, width) == null) {
              put(new Key(file.fileId, first + i, false), new Page(new byte[][] {data}, data.length));
            }
          }
        }
      }
    }
    return loaded.get((int) (number - first));
  }

  // Access to the map and its byte counter is always synchronized on pages.
  private byte[] lookup(String id, long number, int width) {
    if (width > 1) {
      int offset = (int) (number % width);
      Page window = pages.get(new Key(id, number - offset, true));
      if (window != null) {
        return window.blocks()[offset];
      }
    }
    Page single = pages.get(new Key(id, number, false));
    return single == null ? null : single.blocks()[0];
  }

  private void put(Key key, Page page) {
    while (used > capacity - page.bytes()) {
      used -= evict(key).bytes();
    }
    pages.put(key, page);
    used += page.bytes();
  }

  /**
   * KNN visits one segment after another. Pure LRU can evict the entire next segment
   * just before a repeated search reaches it. During a run of accesses to one file,
   * prefer a vector window from the most recently visited other file. Bound the
   * scan and periodically evict the oldest entry so obsolete generations age out.
   */
  private Page evict(Key incoming) {
    if (incoming.window() && pages.firstEntry().getKey().window()
        && pages.lastEntry().getKey().id().equals(incoming.id())
        && ++vectorEvictions % AGE_INTERVAL != 0) {
      var recent = pages.reversed().entrySet().iterator();
      for (int i = 0; i < VICTIM_SCAN_LIMIT && recent.hasNext(); i++) {
        var entry = recent.next();
        Key key = entry.getKey();
        if (key.window() && !key.id().equals(incoming.id())) {
          Page victim = entry.getValue();
          recent.remove();
          return victim;
        }
      }
    }
    return pages.pollFirstEntry().getValue();
  }

  private static int validate(IndexFile file, long first, int count, List<byte[]> loaded)
      throws IOException {
    if (loaded.size() != count) {
      throw new IOException("Incomplete block range for " + file.fileId + " at " + first);
    }
    int bytes = 0;
    for (int i = 0; i < count; i++) {
      long offset = (first + i) * file.blockSize;
      int length = loaded.get(i).length;
      if (length != Math.min(file.blockSize, file.fileSize - offset)) {
        throw new IOException("Invalid block length in " + file.fileId + " at " + offset);
      }
      bytes += length;
    }
    return bytes;
  }

  void clear() {
    synchronized (pages) {
      pages.clear();
      used = 0;
      vectorEvictions = 0;
    }
  }
}
