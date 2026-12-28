/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.hibernate.type.SqlTypes;

/** Immutable payload, clustered by file and block number where the dialect supports it. */
@Entity(name = "LhdBlock")
@Table(name = "lhd_blocks")
class IndexBlock {
  @Embeddable
  record Key(@Column(name = "file_id", length = 36) String fileId,
             @Column(name = "block_no") long blockNo) {}

  @EmbeddedId
  Key blockKey;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "file_id", insertable = false, updatable = false)
  @OnDelete(action = OnDeleteAction.CASCADE)
  IndexFile file;

  @Column(name = "payload", length = HibernateDirectory.MAX_BLOCK_SIZE, nullable = false)
  @JdbcTypeCode(SqlTypes.LONG32VARBINARY)
  byte[] payload;

  protected IndexBlock() {}

  IndexBlock(String fileId, long blockNo, byte[] payload) {
    this.blockKey = new Key(fileId, blockNo);
    this.payload = payload;
  }
}
