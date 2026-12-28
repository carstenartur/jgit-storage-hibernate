/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.benchmark;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.Directory;

import io.github.carstenartur.lucene.hibernate.HibernateDirectory;

/** Resolve once, so the very same harness can load the previous storage JAR. */
@FunctionalInterface
interface ReaderOpener {
    DirectoryReader open() throws IOException;

    static ReaderOpener select(Directory directory, boolean snapshot) throws IOException {
        if (!snapshot) {
            return () -> DirectoryReader.open(directory);
        }
        if (!(directory instanceof HibernateDirectory database)) {
            throw new IllegalArgumentException("snapshot=true requires a database backend");
        }
        try {
            MethodHandle open = MethodHandles.publicLookup().findVirtual(HibernateDirectory.class,
                    "openReader", MethodType.methodType(DirectoryReader.class)).bindTo(database);
            return () -> {
                try {
                    return (DirectoryReader) open.invokeExact();
                } catch (IOException | RuntimeException | Error failure) {
                    throw failure;
                } catch (Throwable failure) {
                    throw new IOException("Unable to open snapshot", failure);
                }
            };
        } catch (ReflectiveOperationException failure) {
            throw new IOException("snapshot=true requires HibernateDirectory.openReader()", failure);
        }
    }
}
