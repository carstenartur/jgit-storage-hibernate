/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import static org.apache.lucene.store.IOContext.DEFAULT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.store.IndexOutput;
import org.apache.lucene.store.Lock;
import org.apache.lucene.store.LockObtainFailedException;
import org.hibernate.SessionFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class DirectoryRecoveryTest {

    private static final String WRITE_LOCK = "write.lock";
    private static final int BLOCK = 4096;
    private static final byte[] LARGE_FILE = new byte[40 * BLOCK + 7];

    static Stream<TestDatabase> databases() {
        return TestDatabase.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void retryAfterFailedRefillNeverReturnsPreviousBlock(TestDatabase database) throws Exception {
        byte[] bytes = new byte[3 * BLOCK];
        Arrays.fill(bytes, 0, BLOCK, (byte) 11);
        Arrays.fill(bytes, BLOCK, 2 * BLOCK, (byte) 99);
        try (SessionFactory sessions = database.openFactory();
                Directory directory = new HibernateDirectory(sessions, "reads", BLOCK, 0)) {
            write(directory, "data", bytes);
            try (IndexInput input = directory.openInput("data", DEFAULT)) {
                assertEquals(11, input.readByte());
                input.seek(BLOCK);
                database.failNextConnection();
                assertThrows(IOException.class, input::readByte);
                input.seek(BLOCK);
                assertEquals(99, input.readByte());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedBatchOrPublicationReclaimsReservationAndBlocks(TestDatabase database) throws Exception {
        try (SessionFactory sessions = database.openFactory();
                Directory directory = new HibernateDirectory(sessions, "writes", BLOCK, 0)) {
            try (IndexOutput output = directory.createOutput("data", DEFAULT)) {
                output.writeBytes(LARGE_FILE, LARGE_FILE.length);
                assertTrue(blockCount(sessions) > 0, "exercise rollback after a committed batch");
                database.failNextConnection();
                assertThrows(IOException.class, () -> output.writeBytes(LARGE_FILE, LARGE_FILE.length));
            }
            assertEquals(0, directory.listAll().length);
            assertEquals(0, blockCount(sessions));

            IndexOutput unpublished = directory.createOutput("data", DEFAULT);
            unpublished.writeBytes(LARGE_FILE, LARGE_FILE.length);
            database.failNextConnection();
            assertThrows(IOException.class, unpublished::close);
            assertEquals(0, directory.listAll().length);
            assertEquals(0, blockCount(sessions));

            write(directory, "data", new byte[] {42});
            try (IndexInput input = directory.openInput("data", DEFAULT)) {
                assertEquals(42, input.readByte());
                assertEquals(1, input.length());
            }
        }
    }

    private static long blockCount(SessionFactory sessions) {
        return sessions.fromStatelessSession(session -> session.createSelectionQuery(
                "select count(b) from LhdBlock b", Long.class).getSingleResult());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void offlineRecoveryChecksOwnerAndPreservesLastCommit(TestDatabase database) throws Exception {
        try (SessionFactory sessions = database.openFactory();
                SessionFactory otherNode = database.openReplica();
                HibernateDirectory first = new HibernateDirectory(sessions, "recovery", BLOCK, 0);
                HibernateDirectory second = new HibernateDirectory(otherNode, "recovery", BLOCK, 0)) {
            try (StandardAnalyzer analyzer = new StandardAnalyzer();
                    IndexWriter writer = new IndexWriter(first, new IndexWriterConfig(analyzer))) {
                Document document = new Document();
                document.add(new StringField("id", "committed", Field.Store.YES));
                writer.addDocument(document);
                writer.commit();
            }
            String[] committed = second.listAll();
            long originalBlocks = blockCount(sessions);
            Lock abandoned = first.obtainLock(WRITE_LOCK);
            String owner = second.writerLockOwner().orElseThrow();
            simulateProcessDeath(first);

            assertThrows(IOException.class, () -> second.recoverAbandonedWriter(UUID.randomUUID().toString()));
            assertThrows(LockObtainFailedException.class, second::purgeOrphans);
            abandoned.ensureValid();
            assertEquals(owner, second.writerLockOwner().orElseThrow());
            assertEquals(2, second.recoverAbandonedWriter(owner));
            assertTrue(first.writerLockOwner().isEmpty());
            assertArrayEquals(committed, second.listAll());
            assertEquals(originalBlocks, blockCount(sessions));

            try (Lock successor = second.obtainLock(WRITE_LOCK)) {
                assertNotEquals(owner, first.writerLockOwner().orElseThrow());
                assertThrows(IOException.class, () -> first.recoverAbandonedWriter(owner));
                assertThrows(IOException.class, abandoned::close);
                successor.ensureValid();
            }
            try (DirectoryReader reader = DirectoryReader.open(second)) {
                assertEquals(1, reader.numDocs());
                assertEquals("committed", reader.storedFields().document(0).get("id"));
            }
            assertEquals(0, second.purgeOrphans());
        }
    }

    private static void simulateProcessDeath(Directory directory) throws IOException {
        // Deliberately abandon a pinned generation and an output with committed blocks.
        // Neither handle owns a live connection. No operation uses either after this point.
        write(directory, "retired", LARGE_FILE);
        IndexInput abandonedReader = directory.openInput("retired", DEFAULT);
        assertEquals(LARGE_FILE.length, abandonedReader.length());
        directory.deleteFile("retired");
        IndexOutput staged = directory.createOutput("unpublished", DEFAULT);
        staged.writeBytes(LARGE_FILE, LARGE_FILE.length);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void simultaneousWritersHaveExactlyOneOwner(TestDatabase database) throws Exception {
        try (SessionFactory sessions = database.openFactory();
                SessionFactory otherNode = database.openReplica();
                HibernateDirectory first = new HibernateDirectory(sessions, "race");
                HibernateDirectory second = new HibernateDirectory(otherNode, "race");
                var workers = Executors.newFixedThreadPool(2)) {
            CyclicBarrier start = new CyclicBarrier(2);
            var left = workers.submit(() -> contend(first, start));
            var right = workers.submit(() -> contend(second, start));
            // Hold the winner's lock until both attempts have completed.
            try (Lock a = left.get(30, TimeUnit.SECONDS); Lock b = right.get(30, TimeUnit.SECONDS)) {
                assertNotEquals(a == null, b == null);
                (a != null ? a : b).ensureValid();
                assertEquals(first.writerLockOwner(), second.writerLockOwner());
            }
            assertTrue(first.writerLockOwner().isEmpty());
        }
    }

    private static Lock contend(Directory directory, CyclicBarrier start) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            return directory.obtainLock(WRITE_LOCK);
        } catch (LockObtainFailedException expected) {
            return null;
        }
    }

    private static void write(Directory directory, String name, byte[] bytes) throws IOException {
        try (IndexOutput output = directory.createOutput(name, DEFAULT)) {
            output.writeBytes(bytes, bytes.length);
        }
    }
}
