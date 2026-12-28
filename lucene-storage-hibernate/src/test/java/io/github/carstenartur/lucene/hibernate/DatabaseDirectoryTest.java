package io.github.carstenartur.lucene.hibernate;

import static org.apache.lucene.store.IOContext.DEFAULT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.FileAlreadyExistsException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.search.SearcherFactory;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.store.IndexOutput;
import org.apache.lucene.store.Lock;
import org.apache.lucene.store.LockObtainFailedException;
import org.hibernate.SessionFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class DatabaseDirectoryTest {

    private static final int BLOCK = 4096;
    private static final String FILE = "segment.dat";

    static Stream<TestDatabase> databases() {
        return TestDatabase.databases();
    }

    private static String namespace() {
        return "index" + UUID.randomUUID().toString().replace("-", "");
    }

    @ParameterizedTest
    @MethodSource("databases")
    void committedSearchSurvivesReopenAndRollback(TestDatabase database) throws Exception {
        String name = namespace();
        try (SessionFactory sessions = database.openFactory();
                SessionFactory otherNode = database.openReplica()) {
            updateIndex(sessions, otherNode, name);
            try (Directory reopened = new HibernateDirectory(otherNode, name);
                    DirectoryReader reader = DirectoryReader.open(reopened)) {
                assertSearch(reader, "C");
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void warmSearcherQueriesDoNotBorrowConnectionsAndRefreshIsExplicit(TestDatabase database)
            throws Exception {
        String name = namespace();
        try (SessionFactory sessions = database.openFactory();
                SessionFactory otherNode = database.openReplica();
                Directory primary = new HibernateDirectory(sessions, name, 512, 1 << 20);
                Directory replica = new HibernateDirectory(otherNode, name);
                StandardAnalyzer analyzer = new StandardAnalyzer();
                IndexWriter writer = new IndexWriter(primary, new IndexWriterConfig(analyzer))) {
            for (int i = 0; i < 128; i++) {
                writer.addDocument(document("id" + i, "commit message " + i, i));
            }
            writer.commit();
            long largest = 0;
            for (String file : primary.listAll()) {
                largest = Math.max(largest, primary.fileLength(file));
            }
            assertTrue(largest > 512, "the test must traverse block storage");
            try (SearcherManager readers = new SearcherManager(replica, new SearcherFactory())) {
                verifyWarmSearch(readers, 128);
                int before = database.connections();
                for (int i = 0; i < 10; i++) {
                    verifyWarmSearch(readers, 128);
                }
                assertEquals(before, database.connections(), "unexpected database access on warm search");
                writer.addDocument(document("new", "commit message", 132));
                writer.commit();
                verifyWarmSearch(readers, 128);
                readers.maybeRefreshBlocking();
                verifyWarmSearch(readers, 129);
            }
        }
    }

    private static void verifyWarmSearch(SearcherManager readers, int count) throws IOException {
        IndexSearcher searcher = readers.acquire();
        try {
            searcher.setQueryCache(null);
            assertEquals(count, searcher.count(new TermQuery(new Term("body", "commit"))));
            var hits = searcher.search(new KnnFloatVectorQuery("point", new float[] {33, 1}, 3), 3);
            assertEquals("id33", searcher.storedFields().document(hits.scoreDocs[0].doc).get("id"));
        } finally {
            readers.release(searcher);
        }
    }

    private static void updateIndex(SessionFactory sessions, SessionFactory otherNode, String name)
            throws IOException {
        try (Directory primary = new HibernateDirectory(sessions, name);
                Directory replica = new HibernateDirectory(otherNode, name);
                StandardAnalyzer analyzer = new StandardAnalyzer();
                IndexWriter writer = new IndexWriter(primary, new IndexWriterConfig(analyzer))) {
            writer.addDocument(document("A", "Initial commit", 0));
            writer.addDocument(document("B", "Change release notes", 1));
            writer.commit();
            assertThrows(LockObtainFailedException.class,
                    () -> new IndexWriter(replica, new IndexWriterConfig(analyzer)).close());
            try (DirectoryReader original = DirectoryReader.open(replica)) {
                writer.deleteDocuments(new Term("id", "A"));
                writer.addDocument(document("C", "Reviewed commit", 0.1f));
                writer.forceMerge(1);
                writer.commit();
                try (DirectoryReader refreshed = DirectoryReader.openIfChanged(original)) {
                    assertNotNull(refreshed);
                    assertSearch(refreshed, "C");
                    // The writer may already have removed the files used by this reader.
                    assertSearch(original, "A");
                }
            }
            writer.addDocument(document("D", "Uncommitted commit", 0));
            writer.prepareCommit();
            writer.rollback();
        }
    }

    private static Document document(String id, String body, float value) {
        Document document = new Document();
        document.add(new StringField("id", id, Field.Store.YES));
        document.add(new TextField("body", body, Field.Store.NO));
        document.add(new KnnFloatVectorField("point", new float[] {value, 1}));
        return document;
    }

    private static void assertSearch(DirectoryReader reader, String expected) throws IOException {
        assertEquals(2, reader.numDocs());
        IndexSearcher searcher = new IndexSearcher(reader);
        TermQuery text = new TermQuery(new Term("body", "commit"));
        assertEquals(1, searcher.count(text));
        int hit = searcher.search(text, 1).scoreDocs[0].doc;
        assertEquals(expected, searcher.storedFields().document(hit).get("id"));
        var vector = new KnnFloatVectorQuery("point", new float[] {0, 1}, 1);
        assertEquals(hit, searcher.search(vector, 1).scoreDocs[0].doc);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void locksAndNamesAreScopedToOneNamespace(TestDatabase database) throws Exception {
        String name = namespace();
        try (SessionFactory sessions = database.openFactory();
                SessionFactory otherNode = database.openReplica();
                Directory first = new HibernateDirectory(sessions, name);
                Directory second = new HibernateDirectory(otherNode, name);
                Directory other = new HibernateDirectory(sessions, namespace())) {
            try (Lock owner = first.obtainLock("write.lock");
                    Lock independent = other.obtainLock("write.lock")) {
                assertThrows(LockObtainFailedException.class, () -> second.obtainLock("write.lock").close());
                owner.ensureValid();
                independent.ensureValid();
            }
            try (Lock successor = second.obtainLock("write.lock")) {
                successor.ensureValid();
            }
            write(first, FILE, new byte[] {1});
            write(other, FILE, new byte[] {2});
            write(second, "destination", new byte[] {3});
            assertThrows(FileAlreadyExistsException.class, () -> second.rename(FILE, "destination"));
            assertArrayEquals(new byte[] {1}, read(second, FILE));
            assertArrayEquals(new byte[] {2}, read(other, FILE));
            assertArrayEquals(new byte[] {3}, read(first, "destination"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void oldInputsReadOriginalGenerationAfterNameReuse(TestDatabase database) throws Exception {
        String name = namespace();
        byte[] before = randomBytes(9 * BLOCK + 17, 1);
        byte[] after = randomBytes(before.length, 2);
        try (SessionFactory sessions = database.openFactory();
                SessionFactory otherNode = database.openReplica();
                HibernateDirectory writer = new HibernateDirectory(sessions, name, BLOCK, 0);
                HibernateDirectory reader = new HibernateDirectory(otherNode, name, BLOCK, BLOCK)) {
            write(writer, FILE, before);
            try (IndexInput original = reader.openInput(FILE, DEFAULT)) {
                assertEquals(before[0], original.readByte());
                writer.rename(FILE, "retired");
                writer.deleteFile("retired");
                assertEquals(0, reader.listAll().length);
                write(writer, FILE, after);
                assertArrayEquals(after, read(reader, FILE));
                // Most old blocks were never loaded and cannot come from the one-block cache.
                original.seek(0);
                byte[] actual = new byte[before.length];
                original.readBytes(actual, 0, actual.length);
                assertArrayEquals(before, actual);
            }
            assertEquals(0, writer.purgeOrphans());
            assertArrayEquals(after, read(reader, FILE));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentClonesAndNestedSlicesCrossBlockBoundaries(TestDatabase database) throws Exception {
        byte[] bytes = randomBytes(41 * BLOCK + 7, 42);
        try (SessionFactory sessions = database.openFactory();
                Directory directory = new HibernateDirectory(sessions, namespace(), BLOCK, 2L * BLOCK);
                ByteBuffersDirectory memory = new ByteBuffersDirectory()) {
            write(directory, FILE, bytes);
            directory.sync(List.of(FILE));
            directory.syncMetaData();
            memory.copyFrom(directory, FILE, FILE, DEFAULT);
            assertArrayEquals(bytes, read(memory, FILE));
            try (IndexInput original = directory.openInput(FILE, DEFAULT);
                    var workers = Executors.newFixedThreadPool(4)) {
                original.seek(11);
                List<Future<Void>> results = new ArrayList<>();
                for (int worker = 0; worker < 4; worker++) {
                    int start = worker + 1;
                    IndexInput copy = original.clone();
                    results.add(workers.submit(() -> {
                        try (copy; IndexInput slice = copy.slice("middle", 1, bytes.length - 2)) {
                            assertEquals(11, copy.getFilePointer());
                            for (int i = start; i < 41; i += 4) {
                                int offset = i * BLOCK - 3;
                                long expected = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getLong(offset);
                                copy.seek(offset);
                                assertEquals(expected, copy.readLong());
                                try (IndexInput nested = slice.slice("edge", offset - 1, Long.BYTES)) {
                                    assertEquals(expected, nested.readLong());
                                    assertThrows(EOFException.class, nested::readByte);
                                }
                            }
                            assertEquals(0, slice.getFilePointer());
                        }
                        return null;
                    }));
                }
                for (Future<Void> result : results) {
                    result.get();
                }
                assertEquals(11, original.getFilePointer());
                assertThrows(IllegalArgumentException.class, () -> original.slice("overflow", Long.MAX_VALUE, 2));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void blockCacheReusesAndEvictsAcrossInputs(TestDatabase database) throws Exception {
        String name = namespace();
        byte[] bytes = randomBytes(64 * BLOCK, 43);
        try (SessionFactory sessions = database.openFactory();
                Directory cached = new HibernateDirectory(sessions, name, BLOCK, 2L * BLOCK);
                Directory uncached = new HibernateDirectory(sessions, name, BLOCK, 0)) {
            write(cached, FILE, bytes);
            assertTrue(readConnections(database, cached, bytes, 0) > 0);
            assertEquals(0, readConnections(database, cached, bytes, 0));
            readConnections(database, cached, bytes, BLOCK * 20);
            readConnections(database, cached, bytes, BLOCK * 40);
            assertTrue(readConnections(database, cached, bytes, 0) > 0, "oldest block should be evicted");
            assertTrue(readConnections(database, uncached, bytes, 0) > 0);
            assertTrue(readConnections(database, uncached, bytes, 0) > 0);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void incompleteOrmConfigurationFailsAtConstruction(TestDatabase database) {
        try (SessionFactory unmapped = database.openUnmappedFactory()) {
            assertThrows(IllegalArgumentException.class,
                    () -> new HibernateDirectory(unmapped, namespace()).close());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void namesPreserveCaseAndUnicodeIndependentlyOfSqlCollation(TestDatabase database) throws Exception {
        String name = namespace();
        try (SessionFactory sessions = database.openFactory();
                Directory first = new HibernateDirectory(sessions, name + "A");
                Directory other = new HibernateDirectory(sessions, name + "a")) {
            // Last two names represent decomposed and precomposed forms of the same word.
            String[] names = {"Index", "index", "u\u0308ber", "über"};
            for (int i = 0; i < names.length; i++) {
                write(first, names[i], new byte[] {(byte) i});
            }
            write(other, "Index", new byte[] {42});
            assertArrayEquals(names, first.listAll());
            assertArrayEquals(new String[] {"Index"}, other.listAll());
            for (int i = 0; i < names.length; i++) {
                assertArrayEquals(new byte[] {(byte) i}, read(first, names[i]));
            }
            assertArrayEquals(new byte[] {42}, read(other, "Index"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void outputBecomesVisibleOnlyAfterClose(TestDatabase database) throws Exception {
        String name = namespace();
        byte[] bytes = randomBytes(42 * BLOCK + 1, 44);
        try (SessionFactory sessions = database.openFactory();
                SessionFactory otherNode = database.openReplica();
                Directory writer = new HibernateDirectory(sessions, name, BLOCK, 0);
                Directory reader = new HibernateDirectory(otherNode, name, BLOCK, 0)) {
            try (IndexOutput output = writer.createOutput(FILE, DEFAULT)) {
                output.writeBytes(bytes, 0, bytes.length);
                assertEquals(0, reader.listAll().length);
                assertThrows(IOException.class, () -> reader.openInput(FILE, DEFAULT).close());
                assertThrows(IOException.class, () -> reader.fileLength(FILE));
            }
            assertArrayEquals(bytes, read(reader, FILE));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sequentialMissesBatchBlocksWithinTheConfiguredBudget(TestDatabase database) throws Exception {
        byte[] source = randomBytes(BLOCK * 17, 7);
        String index = namespace();
        try (SessionFactory sessions = database.openFactory();
                Directory directory = new HibernateDirectory(sessions, index, BLOCK, 8L * BLOCK)) {
            write(directory, FILE, source);
            try (IndexInput input = directory.openInput(FILE, DEFAULT)) {
                int before = database.connections();
                byte[] copy = new byte[source.length];
                input.readBytes(copy, 0, copy.length);
                assertArrayEquals(source, copy);
                // One random miss followed by two sequential ranges of eight blocks each.
                assertEquals(3, database.connections() - before);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void generatedSchemaStoresLargestInlineAndChunkedPayloads(TestDatabase database) throws Exception {
        int maximum = HibernateDirectory.MAX_BLOCK_SIZE;
        String index = namespace();
        try (SessionFactory sessions = database.openFactory();
                Directory writer = new HibernateDirectory(sessions, index, maximum, 0);
                Directory reader = new HibernateDirectory(sessions, index, BLOCK, 0)) {
            for (int length : new int[] {maximum, maximum + 1}) {
                byte[] source = randomBytes(length, 1);
                write(writer, FILE, source);
                assertArrayEquals(source, read(reader, FILE));
                writer.deleteFile(FILE);
            }
        }
    }

    private static int readConnections(TestDatabase db, Directory directory, byte[] bytes, int offset)
            throws IOException {
        // Count only the actual read, excluding metadata lookup, pinning and release.
        try (IndexInput input = directory.openInput(FILE, DEFAULT)) {
            int before = db.connections();
            input.seek(offset);
            assertEquals(bytes[offset], input.readByte());
            return db.connections() - before;
        }
    }

    private static byte[] randomBytes(int size, int seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static void write(Directory directory, String name, byte[] data) throws IOException {
        try (IndexOutput output = directory.createOutput(name, DEFAULT)) {
            CRC32 checksum = new CRC32();
            output.writeByte(data[0]);
            checksum.update(data[0]);
            assertEquals(checksum.getValue(), output.getChecksum());
            output.writeBytes(data, 1, data.length - 1);
            checksum.update(data, 1, data.length - 1);
            assertEquals(data.length, output.getFilePointer());
            assertEquals(checksum.getValue(), output.getChecksum());
        }
    }

    private static byte[] read(Directory directory, String name) throws IOException {
        byte[] data = new byte[Math.toIntExact(directory.fileLength(name))];
        try (IndexInput input = directory.openInput(name, DEFAULT)) {
            input.readBytes(data, 0, data.length);
            assertThrows(EOFException.class, input::readByte);
        }
        return data;
    }
}
