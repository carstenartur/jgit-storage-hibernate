/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.benchmark;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.NIOFSDirectory;

/** Freeze a synthetic reference index once for paired trials across independent JMH forks. */
public final class ReferenceIndex {
    private ReferenceIndex() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: ReferenceIndex NEW_DIRECTORY DOCUMENTS");
        }
        int documents = Integer.parseInt(args[1]);
        Path output = Files.createDirectory(Path.of(args[0]));
        try (var target = new NIOFSDirectory(output)) {
            IndexFixture.write(target, IndexFixture.documents(documents), 0);
        }
        // Only this builder created the directory. Exclude its native writer lock.
        Files.deleteIfExists(output.resolve("write.lock"));
    }

    /** Read a frozen index directly from disk. No second index-sized heap buffer per fork. */
    static Directory open(int documents) throws IOException {
        String path = System.getenv("LUCENE_REFERENCE_PATH");
        if (path != null) {
            return new NIOFSDirectory(Path.of(path).toRealPath());
        }
        var source = new ByteBuffersDirectory();
        try {
            IndexFixture.write(source, IndexFixture.documents(documents), 0);
            return source;
        } catch (IOException | RuntimeException | Error failure) {
            source.close();
            throw failure;
        }
    }
}
