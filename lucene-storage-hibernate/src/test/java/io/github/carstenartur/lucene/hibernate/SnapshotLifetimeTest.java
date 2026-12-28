/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import static org.apache.lucene.store.IOContext.DEFAULT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IndexOutput;
import org.apache.lucene.util.BytesRef;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;

final class SnapshotLifetimeTest {
    private static final int BLOCK = 4096;

    @Test
    void multiplePinBatchesAndLazyInlinePayloadsRetainAReusedName() throws Exception {
        try (SessionFactory sessions = TestDatabase.h2().openFactory();
                HibernateDirectory primary = new HibernateDirectory(sessions, "batches", 512, 0);
                HibernateDirectory wide = new HibernateDirectory(sessions, "batches", 1 << 20, 0)) {
            BytesRef expected = DirectorySnapshotTest.replaceIndex(primary, 7);
            for (int i = 0; i < 257; i++) {
                try (IndexOutput output = primary.createOutput("chunk-" + i, DEFAULT)) {
                    output.writeBytes(new byte[513], 513);
                }
            }
            for (int i = 0; i < 5; i++) {
                try (IndexOutput output = wide.createOutput("inline-" + i, DEFAULT)) {
                    byte[] data = new byte[1 << 20];
                    data[0] = (byte) i;
                    output.writeBytes(data, data.length);
                }
            }
            try (DirectoryReader reader = primary.openReader()) {
                Directory snapshot = reader.directory();
                for (String file : primary.listAll()) {
                    primary.deleteFile(file);
                }
                for (int i = 0; i < 5; i++) {
                    String name = "inline-" + i;
                    try (IndexOutput replacement = primary.createOutput(name, DEFAULT)) {
                        replacement.writeByte((byte) 99);
                    }
                    try (var old = snapshot.openInput(name, DEFAULT)) {
                        assertEquals(1 << 20, snapshot.fileLength(name));
                        assertEquals(i, old.readByte());
                    }
                    primary.deleteFile(name);
                }
                assertEquals(expected, reader.storedFields().document(0).getBinaryValue("body"));
                assertThrows(UnsupportedOperationException.class, () -> snapshot.deleteFile("chunk-1"));
                assertThrows(UnsupportedOperationException.class, () -> snapshot.obtainLock("write.lock"));
                assertThrows(UnsupportedOperationException.class, () -> snapshot.createOutput("x", DEFAULT));
            }
            DirectorySnapshotTest.assertNoFilesOrBlocks(sessions);
        }
    }

    @Test
    void retainedLeafOutlivesItsParentReader() throws Exception {
        try (SessionFactory sessions = TestDatabase.h2().openFactory();
                HibernateDirectory directory = new HibernateDirectory(sessions, "leaf", BLOCK, 0)) {
            BytesRef expected = DirectorySnapshotTest.replaceIndex(directory, 13);
            DirectoryReader parent = directory.openReader();
            var leaf = parent.leaves().getFirst().reader();
            leaf.incRef();
            try {
                parent.close();
                for (String file : directory.listAll()) {
                    directory.deleteFile(file);
                }
                assertEquals(expected, leaf.storedFields().document(0).getBinaryValue("body"));
            } finally {
                leaf.decRef();
            }
            DirectorySnapshotTest.assertNoFilesOrBlocks(sessions);
        }
    }

}
