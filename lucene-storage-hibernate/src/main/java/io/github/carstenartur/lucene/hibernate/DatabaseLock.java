/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.io.IOException;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.Lock;
import org.apache.lucene.store.LockObtainFailedException;

/** Durable ownership, independent of pooled connections and machine clocks. */
final class DatabaseLock extends Lock {
  private final HibernateStore store;
  private final IndexLock row;
  private volatile boolean closed;

  DatabaseLock(HibernateStore store, String name) throws IOException {
    this.store = store;
    row = new IndexLock(store.lockKey(name));
    try {
      store.execute(true, s -> s.insert(row));
    } catch (IOException failure) {
      if (HibernateStore.duplicate(failure)) {
        throw new LockObtainFailedException("Lock already held: " + name, failure);
      }
      throw failure;
    }
  }

  @Override
  public void ensureValid() throws IOException {
    if (closed) {
      throw new AlreadyClosedException("Lock closed");
    }
    String current = store.execute(false, s -> s.createSelectionQuery(
        "select ownerId from LhdLock where lockKey = :key", String.class)
        .setParameter("key", row.lockKey).uniqueResult());
    if (!row.ownerId.equals(current)) {
      throw new AlreadyClosedException("Database lock ownership lost");
    }
  }

  @Override
  public synchronized void close() throws IOException {
    if (!closed) {
      int removed = store.execute(true, s -> s.createMutationQuery(
          "delete LhdLock where lockKey = :key and ownerId = :owner")
          .setParameter("key", row.lockKey).setParameter("owner", row.ownerId).executeUpdate());
      closed = true;
      if (removed != 1) {
        throw new IOException("Database lock ownership lost");
      }
    }
  }
}
