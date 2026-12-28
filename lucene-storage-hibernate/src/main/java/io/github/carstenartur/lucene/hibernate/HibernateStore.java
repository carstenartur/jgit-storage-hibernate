/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.hibernate.CacheMode;
import org.hibernate.SessionFactory;
import org.hibernate.StatelessSession;
import org.hibernate.exception.ConstraintViolationException;

/** Short, resource-local ORM operations. No session escapes an operation or crosses threads. */
final class HibernateStore {
  private final SessionFactory factory;
  private final String scope;

  HibernateStore(SessionFactory factory, String namespace) {
    this.factory = factory;
    scope = Names.key(namespace);
  }

  <T> T execute(boolean write, Function<StatelessSession, T> operation) throws IOException {
    Function<StatelessSession, T> work = session -> {
      session.setCacheMode(CacheMode.IGNORE);
      return operation.apply(session);
    };
    try {
      return write ? factory.fromStatelessTransaction(work) : factory.fromStatelessSession(work);
    } catch (UncheckedIOException e) {
      throw e.getCause();
    } catch (RuntimeException failure) {
      throw new IOException("Lucene storage operation failed", failure);
    }
  }

  static boolean duplicate(IOException error) {
    for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
      if (cause instanceof ConstraintViolationException violation) {
        return violation.getKind() == ConstraintViolationException.ConstraintKind.UNIQUE
            || "23505".equals(violation.getSQLState())
            || ("23000".equals(violation.getSQLState()) && switch (violation.getErrorCode()) {
              case 1, 1062, 2601, 2627 -> true;
              default -> false;
            });
      }
    }
    return false;
  }

  SnapshotFiles snapshot() throws IOException {
    return execute(true, s -> SnapshotFiles.capture(s, scope));
  }

  byte[] inline(String id) throws IOException {
    return execute(false, s -> s.createSelectionQuery(
        "select inlineData from LhdFile where fileId = :id", byte[].class)
        .setParameter("id", id).getSingleResult());
  }

  private static void requireOne(int count, String name) {
    if (count != 1) {
      throw new UncheckedIOException(new NoSuchFileException(name));
    }
  }

  String[] list() throws IOException {
    return execute(false, s -> s.createSelectionQuery(
        "select encodedName from LhdFile where namespaceKey = :ns and fileState = 'R'", String.class)
        .setParameter("ns", scope).getResultList())
        .stream().map(Names::decode).sorted().toArray(String[]::new);
  }

  long length(String name) throws IOException {
    Long length = execute(false, s -> s.createSelectionQuery(
        "select fileSize from LhdFile where namespaceKey = :ns and nameKey = :key and fileState = 'R'",
        Long.class).setParameter("ns", scope).setParameter("key", Names.key(name)).uniqueResult());
    if (length == null) {
      throw new NoSuchFileException(name);
    }
    return length;
  }

  void checkPublished(Collection<String> names) throws IOException {
    if (names.isEmpty()) {
      return;
    }
    // Publication already committed. Check all requested names with bounded IN lists.
    var unique = List.copyOf(new HashSet<>(names));
    for (int i = 0; i < unique.size(); i += 256) {
      var batch = unique.subList(i, Math.min(i + 256, unique.size()));
      var keys = batch.stream().map(Names::key).toList();
      var found = execute(false, s -> s.createSelectionQuery(
          "select nameKey from LhdFile where namespaceKey = :ns and nameKey in :keys and fileState = 'R'",
          String.class).setParameter("ns", scope).setParameterList("keys", keys).getResultList());
      if (found.size() != batch.size()) {
        for (int j = 0; j < keys.size(); j++) {
          if (!found.contains(keys.get(j))) {
            throw new NoSuchFileException(batch.get(j));
          }
        }
      }
    }
  }

  String reserve(String name, int blockSize) throws IOException {
    IndexFile file = new IndexFile(scope, name, blockSize);
    try {
      execute(true, s -> s.insert(file));
      return file.fileId;
    } catch (IOException failure) {
      if (duplicate(failure)) {
        throw new FileAlreadyExistsException(name);
      }
      throw failure;
    }
  }

  void insertCopy(String name, int blockSize, long size, byte[] inline, List<byte[]> chunks)
      throws IOException {
    IndexFile file = new IndexFile(scope, name, blockSize);
    file.fileSize = size;
    file.inlineData = inline;
    file.fileState = "R";
    try {
      execute(true, s -> {
        s.insert(file);
        // Keep individual JDBC batches bounded even when a whole file fits in one transaction.
        int limit = Math.min(32, HibernateDirectory.MAX_BLOCK_SIZE / blockSize);
        for (int i = 0; i < chunks.size(); i += limit) {
          var batch = new java.util.ArrayList<IndexBlock>(limit);
          for (int j = i; j < Math.min(i + limit, chunks.size()); j++) {
            batch.add(new IndexBlock(file.fileId, j, chunks.get(j)));
          }
          s.insertMultiple(batch);
        }
        return null;
      });
    } catch (IOException failure) {
      if (duplicate(failure)) {
        throw new FileAlreadyExistsException(name);
      }
      throw failure;
    }
  }

  void append(List<IndexBlock> blocks) throws IOException {
    execute(true, s -> {
      s.insertMultiple(blocks);
      return null;
    });
  }

  void publish(String id, long size, byte[] inline, List<IndexBlock> tail) throws IOException {
    execute(true, s -> {
      if (!tail.isEmpty()) {
        s.insertMultiple(tail);
      }
      int updated = s.createMutationQuery("""
          update LhdFile set fileState = 'R', fileSize = :size, inlineData = :data
          where fileId = :id and fileState = 'W'
          """).setParameter("size", size).setParameter("data", inline).setParameter("id", id)
          .executeUpdate();
      requireOne(updated, id);
      return null;
    });
  }

  void discard(String id) throws IOException {
    execute(true, s -> s.createMutationQuery("delete LhdFile where fileId = :id and fileState = 'W'")
        .setParameter("id", id).executeUpdate());
  }

  void rename(String from, String to) throws IOException {
    if (from.equals(to)) {
      length(from);
      throw new FileAlreadyExistsException(to);
    }
    try {
      int updated = execute(true, s -> s.createMutationQuery("""
          update LhdFile set nameKey = :dest, encodedName = :name
          where namespaceKey = :ns and nameKey = :source and fileState = 'R'
          """).setParameter("dest", Names.key(to)).setParameter("name", Names.encode(to))
          .setParameter("ns", scope).setParameter("source", Names.key(from)).executeUpdate());
      if (updated != 1) {
        throw new NoSuchFileException(from);
      }
    } catch (IOException failure) {
      if (duplicate(failure)) {
        throw new FileAlreadyExistsException(to);
      }
      throw failure;
    }
  }

  IndexFile open(String name) throws IOException {
    String key = Names.key(name);
    return execute(false, s -> {
      IndexFile file = s.createSelectionQuery("""
          from LhdFile where namespaceKey = :ns and nameKey = :key and fileState = 'R'
          """, IndexFile.class).setParameter("ns", scope).setParameter("key", key).uniqueResult();
      if (file == null) {
        throw new UncheckedIOException(new NoSuchFileException(name));
      }
      if (file.fileSize > file.blockSize) {
        // Match the exact generation. A concurrent delete must not pin a replacement file.
        s.inTransaction(tx -> requireOne(s.createMutationQuery("""
            update LhdFile set pins = pins + 1
            where fileId = :id and fileState = 'R' and nameKey = :key
            """).setParameter("id", file.fileId).setParameter("key", key).executeUpdate(), name));
      }
      return file;
    });
  }

  void delete(String name) throws IOException {
    execute(true, s -> {
      String key = Names.key(name);
      // Most obsolete generations have no active readers. Unlink and reclaim in one statement.
      int removed = s.createMutationQuery("""
          delete LhdFile where namespaceKey = :ns and nameKey = :key and fileState = 'R' and pins = 0
          """).setParameter("ns", scope).setParameter("key", key).executeUpdate();
      if (removed == 1) {
        return removed;
      }
      // A tombstone key contains dashes, so it can never collide with a name digest.
      String tombstone = UUID.randomUUID().toString();
      requireOne(s.createMutationQuery("""
          update LhdFile set nameKey = :gone, fileState = 'D'
          where namespaceKey = :ns and nameKey = :key and fileState = 'R'
          """).setParameter("gone", tombstone).setParameter("ns", scope)
          .setParameter("key", key).executeUpdate(), name);
      return s.createMutationQuery("""
          delete LhdFile where namespaceKey = :ns and nameKey = :gone and pins = 0
          """).setParameter("ns", scope).setParameter("gone", tombstone).executeUpdate();
    });
  }

  void release(String id) throws IOException {
    execute(true, s -> {
      requireOne(s.createMutationQuery(
          "update LhdFile set pins = pins - 1 where fileId = :id and pins > 0")
          .setParameter("id", id).executeUpdate(), id);
      return s.createMutationQuery("delete LhdFile where fileId = :id and fileState = 'D' and pins = 0")
          .setParameter("id", id).executeUpdate();
    });
  }

  String writerLockOwner() throws IOException {
    return execute(false, s -> s.createSelectionQuery(
        "select ownerId from LhdLock where lockKey = :key", String.class)
        .setParameter("key", lockKey("write.lock")).uniqueResult());
  }

  int purgeOffline(String abandonedOwner) throws IOException {
    return execute(true, s -> {
      if (abandonedOwner != null) {
        int deleted = s.createMutationQuery("delete LhdLock where lockKey = :key and ownerId = :owner")
            .setParameter("key", lockKey("write.lock")).setParameter("owner", abandonedOwner)
            .executeUpdate();
        if (deleted != 1) {
          throw new UncheckedIOException(new IOException("Writer owner changed or lock absent"));
        }
      }
      s.createMutationQuery("update LhdFile set pins = 0 where namespaceKey = :ns and pins > 0")
          .setParameter("ns", scope).executeUpdate();
      return s.createMutationQuery("delete LhdFile where namespaceKey = :ns and fileState <> 'R'")
          .setParameter("ns", scope).executeUpdate();
    });
  }

  List<byte[]> readBlocks(String id, long first, int count) throws IOException {
    return execute(false, s -> s.createSelectionQuery("""
        select b.payload from LhdBlock b where b.blockKey.fileId = :id
        and b.blockKey.blockNo between :first and :last order by b.blockKey.blockNo
        """, byte[].class).setParameter("id", id).setParameter("first", first)
        .setParameter("last", first + count - 1).getResultList());
  }

  String lockKey(String name) {
    return scope + Names.key(name);
  }
}
