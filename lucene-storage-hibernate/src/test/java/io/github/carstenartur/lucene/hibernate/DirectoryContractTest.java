package io.github.carstenartur.lucene.hibernate;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

import org.apache.lucene.store.Directory;
import org.apache.lucene.tests.store.BaseDirectoryTestCase;
import org.hibernate.SessionFactory;
import org.junit.AfterClass;
import org.junit.BeforeClass;

/** Runs Lucene's unmodified randomized directory contract, sharing only the H2 schema. */
public final class DirectoryContractTest extends BaseDirectoryTestCase {

    private static SessionFactory sessions;

    @BeforeClass
    public static void initializeSchema() {
        sessions = TestDatabase.h2().openFactory();
    }

    @AfterClass
    public static void releaseSchema() {
        if (sessions != null) {
            sessions.close();
            sessions = null;
        }
    }

    @Override
    protected Directory getDirectory(Path ignored) throws IOException {
        return new HibernateDirectory(sessions, UUID.randomUUID().toString());
    }
}
