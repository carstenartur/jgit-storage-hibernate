/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;

/** A disconnected writer retains its lock until explicit recovery after process termination. */
@Entity(name = "LhdLock")
@Table(name = "lhd_locks")
class IndexLock {
  @Id @Column(name = "lock_key", length = 128)
  String lockKey;

  @Column(name = "owner_id", nullable = false, length = 36)
  String ownerId;

  protected IndexLock() {}

  IndexLock(String lockKey) {
    this.lockKey = lockKey;
    ownerId = UUID.randomUUID().toString();
  }
}
