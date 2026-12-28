/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import static org.apache.lucene.store.IOContext.DEFAULT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.Random;
import java.util.stream.Stream;
import org.apache.lucene.store.IndexInput;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class VectorWindowTest {
  private static final int BLOCK = 4096;
  private static final long CACHE = 64L * BLOCK; // Four blocks per vector window.

  static Stream<TestDatabase> databases() {
    return TestDatabase.databases();
  }

  @ParameterizedTest
  @MethodSource("databases")
  void compoundSlicesAndOrdinaryReadsShareTheSameBytes(TestDatabase db) throws Exception {
    try (var sessions = db.openFactory();
        var directory = new HibernateDirectory(sessions, "compound", BLOCK, CACHE)) {
      byte[] data = write(directory, "segment.cfs");
      try (var root = directory.openInput("segment.cfs", DEFAULT);
          var entry = root.slice("_0_Lucene99_0.vec", 17, data.length - 17);
          var nested = entry.slice("vectors", 23, entry.length() - 23)) {
        check(root, data, 0, 0);
        check(root, data, 0, 4);
        check(nested, data, 40, 1);
        int start = db.connections();
        check(nested, data, 40, 6);
        check(nested, data, 40, 4);
        check(root, data, 0, 7);
        check(nested.clone(), data, 40, 5);
        assertEquals(1, db.connections() - start);
        directory.rename("segment.cfs", "renamed.bin");
        try (var other = directory.openInput("renamed.bin", DEFAULT)) {
          start = db.connections();
          check(other, data, 0, 6);
          assertEquals(start, db.connections());
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource("databases")
  void evictionChargesOnlyResidentBytesAndRetrySeesTheShortLastBlock(TestDatabase db)
      throws Exception {
    try (var sessions = db.openFactory();
        var directory = new HibernateDirectory(sessions, "graph", BLOCK, CACHE)) {
      byte[] data = write(directory, "graph.vex");
      try (var input = directory.openInput("graph.vex", DEFAULT)) {
        check(input, data, 0, 0);
        int start = db.connections();
        for (int first = 0; first < 64; first += 4) {
          check(input, data, 0, first + 2);
        }
        // The first window replaced the singleton. Exactly sixteen windows fit.
        assertEquals(16, db.connections() - start);
        for (int first = 0; first < 64; first += 4) {
          check(input, data, 0, first);
        }
        assertEquals(16, db.connections() - start);
        db.failNextConnection();
        assertThrows(IOException.class, () -> check(input, data, 0, 65));
        check(input, data, 0, 65);
        input.seek(data.length - 1);
        assertEquals(data[data.length - 1], input.readByte());
        start = db.connections();
        check(input, data, 0, 64);
        check(input, data, 0, 5);
        assertEquals(start, db.connections());
        check(input, data, 0, 3);
        assertEquals(1, db.connections() - start);
      }
    }
  }

  @ParameterizedTest
  @MethodSource("databases")
  void ordinarySeeksAndTinyCachesDoNotSpeculate(TestDatabase db) throws Exception {
    try (var sessions = db.openFactory();
        var directory = new HibernateDirectory(sessions, "limits", BLOCK, CACHE);
        var tiny = new HibernateDirectory(sessions, "limits", BLOCK, 2L * BLOCK)) {
      byte[] ordinary = write(directory, "ordinary.bin");
      byte[] quantized = write(directory, "quantized.veq");
      try (var normal = directory.openInput("ordinary.bin", DEFAULT);
          var small = tiny.openInput("quantized.veq", DEFAULT)) {
        int start = db.connections();
        for (int number : new int[] {0, 6, 4}) {
          check(normal, ordinary, 0, number);
          check(small, quantized, 0, number);
        }
        assertEquals(6, db.connections() - start);
      }
    }
  }

  private static byte[] write(HibernateDirectory directory, String name) throws IOException {
    byte[] data = new byte[65 * BLOCK + 113];
    new Random(728).nextBytes(data);
    try (var out = directory.createOutput(name, DEFAULT)) {
      out.writeBytes(data, data.length);
    }
    return data;
  }

  private static void check(IndexInput input, byte[] expected, int start, int block) throws IOException {
    input.seek((long) block * BLOCK);
    assertEquals(expected[start + block * BLOCK], input.readByte());
  }
}
