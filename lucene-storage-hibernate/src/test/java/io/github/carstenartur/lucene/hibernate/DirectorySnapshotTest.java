/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import static org.apache.lucene.store.IOContext.DEFAULT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Random;
import java.util.stream.Stream;

import org.apache.lucene.document.Document;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IndexOutput;
import org.apache.lucene.util.BytesRef;
import org.hibernate.SessionFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class DirectorySnapshotTest {

    private static final int BLOCK = 4096;

    static Stream<TestDatabase> databases() {
        return TestDatabase.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void openingManyInlineFilesHasConstantConnectionCost(TestDatabase database) throws Exception {
        try (SessionFactory sessions = database.openFactory();
                HibernateDirectory directory = new HibernateDirectory(sessions, "inline")) {
            IndexWriterConfig config = new IndexWriterConfig().setMergePolicy(NoMergePolicy.INSTANCE)
                    .setUseCompoundFile(false);
            try (IndexWriter writer = new IndexWriter(directory, config)) {
                for (int i = 0; i < 6; i++) {
                    Document doc = new Document();
                    doc.add(new StoredField("number", i));
                    writer.addDocument(doc);
                    writer.commit();
                }
            }
            assertTrue(directory.listAll().length > 12);
            int before = database.connections();
            try (DirectoryReader reader = directory.openReader()) {
                assertEquals(6, reader.leaves().size());
                assertEquals(6, reader.numDocs());
                int used = database.connections() - before;
                assertTrue(used <= 3, "Opening six inline segments borrowed " + used + " connections");
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void overlappingSnapshotsRetainOnlyTheirOwnGenerationUntilFinalRelease(TestDatabase database)
            throws Exception {
        try (SessionFactory sessions = database.openFactory();
                SessionFactory replica = database.openReplica();
                HibernateDirectory primary = new HibernateDirectory(sessions, "versions", BLOCK, 0);
                HibernateDirectory other = new HibernateDirectory(replica, "versions", BLOCK, 0)) {
            BytesRef original = replaceIndex(primary, 11);
            long originalBlocks = blockCount(sessions);
            assertTrue(originalBlocks > 0);
            DirectoryReader old = other.openReader();
            old.incRef();
            try {
                try (old) {
                    BytesRef replacement = replaceIndex(primary, 37);
                    try (DirectoryReader current = other.openReader()) {
                        for (String file : primary.listAll()) {
                            primary.deleteFile(file);
                        }
                        assertEquals(replacement, current.storedFields().document(0).getBinaryValue("body"));
                    }
                }
                // No live names or other readers remain. The extra reference must still pin the data.
                assertEquals(originalBlocks, blockCount(sessions));
                assertEquals(original, old.storedFields().document(0).getBinaryValue("body"));
            } finally {
                old.decRef();
            }
            assertNoFilesOrBlocks(sessions);
        }
    }

    private static BytesRef replaceIndex(Directory directory, int seed) throws IOException {
        byte[] bytes = new byte[10 * BLOCK + 17];
        new Random(seed).nextBytes(bytes); // Incompressible stored field forces on-demand block reads.
        IndexWriterConfig config = new IndexWriterConfig().setOpenMode(IndexWriterConfig.OpenMode.CREATE)
                .setUseCompoundFile(false);
        try (IndexWriter writer = new IndexWriter(directory, config)) {
            Document doc = new Document();
            doc.add(new StoredField("body", bytes));
            writer.addDocument(doc);
            writer.commit();
        }
        return new BytesRef(bytes);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void finalBlocksPublishTogetherAndFailedOpenReleasesPins(TestDatabase database) throws Exception {
        try (SessionFactory sessions = database.openFactory();
                HibernateDirectory directory = new HibernateDirectory(sessions, "invalid", BLOCK, 0)) {
            int before;
            try (IndexOutput output = directory.createOutput("segments_1", DEFAULT)) {
                byte[] invalidCommit = new byte[7 * BLOCK + 1];
                output.writeBytes(invalidCommit, invalidCommit.length);
                before = database.connections();
            }
            assertEquals(1, database.connections() - before, "Final blocks and publication share a connection");
            assertThrows(IOException.class, () -> directory.openReader().close());
            directory.deleteFile("segments_1");
            assertNoFilesOrBlocks(sessions);
        }
    }

    private static long blockCount(SessionFactory sessions) {
        return sessions.fromStatelessSession(session -> session.createSelectionQuery(
                "select count(b) from LhdBlock b", Long.class).getSingleResult());
    }

    private static void assertNoFilesOrBlocks(SessionFactory sessions) {
        long files = sessions.fromStatelessSession(session -> session.createSelectionQuery(
                "select count(f) from LhdFile f", Long.class).getSingleResult());
        assertEquals(0, files);
        assertEquals(0, blockCount(sessions));
    }
}
