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
import org.apache.lucene.store.IOContext;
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
        try (var source = new ByteBuffersDirectory(); var target = new NIOFSDirectory(output)) {
            IndexFixture.write(source, IndexFixture.documents(documents), 0);
            copy(source, target);
        }
    }

    static void populate(Directory target, int documents) throws IOException {
        String path = System.getenv("LUCENE_REFERENCE_PATH");
        if (path == null) {
            IndexFixture.write(target, IndexFixture.documents(documents), 0);
            return;
        }
        try (var source = new NIOFSDirectory(Path.of(path).toRealPath())) {
            copy(source, target);
        }
    }

    private static void copy(Directory source, Directory target) throws IOException {
        for (String file : source.listAll()) {
            target.copyFrom(source, file, file, IOContext.DEFAULT);
        }
    }
}
