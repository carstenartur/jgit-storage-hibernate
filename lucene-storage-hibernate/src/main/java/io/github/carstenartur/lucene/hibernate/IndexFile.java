/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** The name is mutable, the file identity and published content are immutable. */
@Entity(name = "LhdFile")
@Table(name = "lhd_files", uniqueConstraints = @UniqueConstraint(
    name = "uk_lhd_filename", columnNames = {"ns_key", "name_key"}))
class IndexFile {
  @Id @Column(name = "file_id", length = 36)
  String fileId;

  @Column(name = "ns_key", nullable = false, length = 64)
  String namespaceKey;

  @Column(name = "name_key", nullable = false, length = 64)
  String nameKey;

  @Column(name = "file_name", nullable = false, length = 4000)
  String encodedName;

  @Column(name = "file_state", nullable = false, length = 1)
  String fileState;

  @Column(name = "file_size", nullable = false)
  long fileSize;

  @Column(name = "block_size", nullable = false)
  int blockSize;

  @Column(name = "pins", nullable = false)
  int pins;

  @JdbcTypeCode(SqlTypes.LONG32VARBINARY)
  @Column(name = "inline_data", length = HibernateDirectory.MAX_BLOCK_SIZE)
  byte[] inlineData;

  protected IndexFile() {}

  IndexFile(String namespaceKey, String name, int blockSize) {
    this.fileId = UUID.randomUUID().toString();
    this.namespaceKey = namespaceKey;
    this.nameKey = Names.key(name);
    this.encodedName = Names.encode(name);
    this.fileState = "W";
    this.blockSize = blockSize;
  }
}
