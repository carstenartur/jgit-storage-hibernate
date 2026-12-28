/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import static org.apache.lucene.store.IOContext.DEFAULT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.util.Random;
import java.util.stream.Stream;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.FilterDirectory;
import org.apache.lucene.store.FilterIndexInput;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.store.NRTCachingDirectory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class CopyTransactionTest {
  static Stream<TestDatabase> databases() {
    return TestDatabase.databases();
  }

  @ParameterizedTest
  @MethodSource("databases")
  void copyUsesOneTransactionAndNeverReplacesAnExistingFile(TestDatabase db) throws Exception {
    try (var sessions = db.openFactory();
        var directory = new HibernateDirectory(sessions, "copies", 4096, 0);
        var source = new ByteBuffersDirectory()) {
      for (int length : new int[] {0, 17, 4096, 4097, 40 * 4096, 129 * 4096}) {
        String name = "data" + length;
        byte[] expected = new byte[length];
        new Random(28).nextBytes(expected);
        try (var output = source.createOutput(name, DEFAULT)) {
          output.writeBytes(expected, length);
        }
        int before = db.connections();
        directory.copyFrom(source, name, name, DEFAULT);
        if (length <= 128 * 4096) {
          assertEquals(1, db.connections() - before);
        }
        assertThrows(FileAlreadyExistsException.class,
            () -> directory.copyFrom(source, name, name, DEFAULT));
        try (var input = directory.openInput(name, DEFAULT)) {
          byte[] actual = new byte[length];
          input.readBytes(actual, 0, actual.length);
          assertArrayEquals(expected, actual);
        }
        directory.deleteFile(name);
      }
      db.failNextConnection();
      assertThrows(IOException.class, () -> directory.copyFrom(source, "data4097", "failed", DEFAULT));
      assertEquals(0, directory.listAll().length);
    }
  }

  @ParameterizedTest
  @MethodSource("databases")
  void streamingCopyCancelsWhenSourceCloseFails(TestDatabase db) throws Exception {
    try (var sessions = db.openFactory();
        var target = new HibernateDirectory(sessions, "cancel", 512, 0);
        var source = new FilterDirectory(new ByteBuffersDirectory()) {
          @Override
          public IndexInput openInput(String name, IOContext context) throws IOException {
            return new FilterIndexInput(name, super.openInput(name, context)) {
              @Override
              public void close() throws IOException {
                super.close();
                throw new IOException("source pin release failed");
              }
            };
          }
        }) {
      try (var output = source.createOutput("data", DEFAULT)) {
        output.writeBytes(new byte[129 * 512], 129 * 512);
      }
      IOException failure = assertThrows(IOException.class,
          () -> target.copyFrom(source, "data", "copy", DEFAULT));
      assertEquals("source pin release failed", failure.getMessage());
      assertEquals(0, target.listAll().length);
      assertEquals(0, target.purgeOrphans());
    }
  }

  @ParameterizedTest
  @MethodSource("databases")
  void committedCacheFlushIsVisibleToAnIndependentFactoryBeforeWriterCloses(TestDatabase db)
      throws Exception {
    try (var primary = db.openFactory();
        var replica = db.openReplica();
        var cached = new NRTCachingDirectory(new HibernateDirectory(primary, "nrt"), 8, 16);
        var writer = new IndexWriter(cached, new IndexWriterConfig());
        var other = new HibernateDirectory(replica, "nrt")) {
      Document doc = new Document();
      doc.add(new StoredField("body", "one"));
      writer.addDocument(doc);
      writer.commit();
      try (var reader = other.openReader()) {
        assertEquals("one", reader.storedFields().document(0).get("body"));
        writer.addDocument(doc);
        writer.rollback();
        assertEquals(1, reader.numDocs());
      }
      try (var reader = other.openReader()) {
        assertEquals(1, reader.numDocs());
      }
    }
  }
}
