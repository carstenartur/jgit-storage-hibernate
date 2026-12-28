package io.github.carstenartur.lucene.benchmark;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TopDocs;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/** Real Lucene searches, reader creation and committed batch replacement. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(2)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Threads(1)
public class LuceneStorageBenchmark {

    @State(Scope.Benchmark)
    public static class Parameters {
        @Param({"H2", "MMAP", "NIO", "HEAP"})
        public String backend;

        @Param("4096")
        public int documents;
    }

    @State(Scope.Thread)
    public static class Cursor {
        private int index;

        Query next(Query[] queries) {
            Query query = queries[index];
            index = (index + 1) % queries.length;
            return query;
        }
    }

    @State(Scope.Benchmark)
    public static class SearchIndex {
        private BenchmarkDirectory location;
        private DirectoryReader reader;
        private IndexSearcher searcher;
        private Query[] text;
        private Query[] vectors;

        @Setup(Level.Trial)
        public void prepare(Parameters parameters) throws IOException {
            text = IndexFixture.textQueries();
            vectors = IndexFixture.vectorQueries(parameters.documents);
            location = BenchmarkDirectory.open(parameters.backend);
            try {
                IndexFixture.populateAndVerify(location.directory(), parameters.documents, text, vectors);
                reader = DirectoryReader.open(location.directory());
                searcher = IndexFixture.searcher(reader);
            } catch (IOException | RuntimeException e) {
                location.close();
                throw e;
            }
        }

        @TearDown(Level.Trial)
        public void close() throws IOException {
            try {
                reader.close();
            } finally {
                location.close();
            }
        }
    }

    @State(Scope.Benchmark)
    public static class Batch {
        private BenchmarkDirectory location;
        private List<Document> documents;

        @Setup(Level.Trial)
        public void prepare(Parameters parameters) throws IOException {
            documents = IndexFixture.documents(parameters.documents);
            location = BenchmarkDirectory.open(parameters.backend);
        }

        @TearDown(Level.Trial)
        public void verifyAndClose() throws IOException {
            try (BenchmarkDirectory target = location;
                    DirectoryReader reader = DirectoryReader.open(target.directory())) {
                if (reader.numDocs() != documents.size()) {
                    throw new IOException("Unexpected committed document count " + reader.numDocs());
                }
            }
        }
    }

    @Benchmark
    public TopDocs term(SearchIndex index, Cursor cursor) throws IOException {
        return index.searcher.search(cursor.next(index.text), IndexFixture.HITS);
    }

    @Benchmark
    public TopDocs knn(SearchIndex index, Cursor cursor) throws IOException {
        return index.searcher.search(cursor.next(index.vectors), IndexFixture.HITS);
    }

    @Benchmark
    public TopDocs openReaderAndQuery(SearchIndex index, Cursor cursor) throws IOException {
        try (DirectoryReader fresh = DirectoryReader.open(index.location.directory())) {
            return IndexFixture.searcher(fresh).search(cursor.next(index.text), IndexFixture.HITS);
        }
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @OutputTimeUnit(TimeUnit.MILLISECONDS)
    public long replaceAndCommit(Batch batch) throws IOException {
        return IndexFixture.write(batch.location.directory(), batch.documents);
    }
}
