/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.hibernate.StatelessSession;

/** Capture stable UUIDs and protect generations in one transaction. File bytes never key by name. */
final class SnapshotFiles {
  private static final int BATCH = 256;
  private static final long INLINE_BUDGET = 4L << 20;
  private final Map<String, IndexFile> byName = new HashMap<>();
  private final List<String> pins = new ArrayList<>();

  private SnapshotFiles() {}

  static SnapshotFiles capture(StatelessSession session, String scope) {
    var snapshot = new SnapshotFiles();
    var inline = new HashMap<String, IndexFile>();
    long remaining = INLINE_BUDGET;
    // Do not hydrate every inline binary column when a namespace contains many small files.
    var rows = session.createSelectionQuery("""
        select fileId, encodedName, fileSize, blockSize from LhdFile
        where namespaceKey = :ns and fileState = 'R' order by fileId
        """, Object[].class).setParameter("ns", scope).getResultList();
    for (Object[] row : rows) {
      IndexFile file = new IndexFile();
      file.fileId = (String) row[0];
      file.encodedName = (String) row[1];
      file.fileSize = (Long) row[2];
      file.blockSize = (Integer) row[3];
      String name = Names.decode(file.encodedName);
      if (snapshot.byName.put(name, file) != null) {
        throw changed();
      }
      if (file.fileSize > file.blockSize || file.fileSize > remaining) {
        snapshot.pins.add(file.fileId);
      } else if (file.fileSize != 0) {
        inline.put(file.fileId, file);
        remaining -= file.fileSize;
      }
    }

    // Every materialized generation is either copied or pinned. A lost race rolls back all pins.
    var ids = List.copyOf(inline.keySet());
    for (int i = 0; i < ids.size(); i += BATCH) {
      var batch = ids.subList(i, Math.min(i + BATCH, ids.size()));
      var data = session.createSelectionQuery("""
          select fileId, inlineData from LhdFile where fileId in :ids and fileState = 'R'
          """, Object[].class).setParameterList("ids", batch).getResultList();
      if (data.size() != batch.size()) {
        throw changed();
      }
      for (Object[] row : data) {
        inline.get(row[0]).inlineData = (byte[]) row[1];
      }
    }
    for (int i = 0; i < snapshot.pins.size(); i += BATCH) {
      var batch = snapshot.batchAt(i);
      int count = session.createMutationQuery("""
          update LhdFile set pins = pins + 1 where fileId in :ids and fileState = 'R'
          """).setParameterList("ids", batch).executeUpdate();
      if (count != batch.size()) {
        throw changed();
      }
    }
    return snapshot;
  }

  private static UncheckedIOException changed() {
    return new UncheckedIOException(new NoSuchFileException("Generation retired during capture"));
  }

  private List<String> batchAt(int offset) {
    return pins.subList(offset, Math.min(offset + BATCH, pins.size()));
  }

  void release(HibernateStore store) throws IOException {
    if (pins.isEmpty()) {
      return;
    }
    store.execute(true, s -> {
      for (int i = 0; i < pins.size(); i += BATCH) {
        var batch = batchAt(i);
        int updated = s.createMutationQuery("""
            update LhdFile set pins = pins - 1 where fileId in :ids and pins > 0
            """).setParameterList("ids", batch).executeUpdate();
        if (updated != batch.size()) {
          throw new UncheckedIOException(new IOException("Snapshot pin count mismatch"));
        }
        s.createMutationQuery("""
            delete LhdFile where fileId in :ids and fileState = 'D' and pins = 0
            """).setParameterList("ids", batch).executeUpdate();
      }
      return null;
    });
  }

  String[] names() {
    return byName.keySet().stream().sorted().toArray(String[]::new);
  }

  IndexFile get(String name) throws NoSuchFileException {
    IndexFile file = byName.get(name);
    if (file == null) {
      throw new NoSuchFileException(name);
    }
    return file;
  }
}
