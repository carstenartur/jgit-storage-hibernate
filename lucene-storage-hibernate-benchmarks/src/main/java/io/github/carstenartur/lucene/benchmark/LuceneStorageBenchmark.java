package io.github.carstenartur.lucene.benchmark;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FilterDirectory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.NRTCachingDirectory;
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
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.IterationParams;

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

        @Param("32768")
        public int blockSize;

        @Param("33554432")
        public long cacheBytes;

        @Param("32")
        public int vectorQueries;

        BenchmarkDirectory open() throws IOException {
            return BenchmarkDirectory.open(backend, blockSize, cacheBytes);
        }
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
        @Param("false")
        public boolean snapshot;

        private BenchmarkDirectory location;
        private ReaderOpener opener;
        private DirectoryReader reader;
        private IndexSearcher searcher;
        private Query[] text;
        private Query[] vectors;

        @Setup(Level.Trial)
        public void prepare(Parameters parameters, BenchmarkParams benchmark) throws IOException {
            text = IndexFixture.textQueries();
            vectors = IndexFixture.vectorQueries(parameters.documents, parameters.vectorQueries);
            location = parameters.open();
            try {
                opener = ReaderOpener.select(location.directory(), snapshot);
                IndexFixture.populateAndVerify(location.directory(), opener, parameters, text, vectors,
                        benchmark.getBenchmark().endsWith(".knn"));
                reader = opener.open();
                searcher = IndexFixture.searcher(reader);
            } catch (IOException | RuntimeException e) {
                location.close();
                throw e;
            }
        }

        @Setup(Level.Iteration)
        public void startIteration() {
            if (PostgresReadMeter.ENABLED) {
                PostgresReadMeter.reset();
            }
        }

        @TearDown(Level.Iteration)
        public void endIteration(IterationParams iteration) {
            if (PostgresReadMeter.ENABLED) {
                PostgresReadMeter.report(iteration.getType().name());
            }
        }

        @TearDown(Level.Trial)
        public void close() throws IOException {
            try {
                try {
                    TrialMemory.report(location);
                } finally {
                    reader.close();
                }
            } finally {
                location.close();
            }
        }
    }

    @State(Scope.Benchmark)
    public static class Batch {
        @Param("false")
        public boolean writeCache;

        private Parameters parameters;
        private BenchmarkDirectory location;
        private List<Document> documents;
        private NRTCachingDirectory cache;
        private Directory output;
        private long sequence;

        @Setup(Level.Trial)
        public void prepare(Parameters parameters) throws IOException {
            this.parameters = parameters;
            documents = IndexFixture.documents(parameters.documents);
            location = parameters.open();
            output = location.directory();
            if (writeCache) {
                // NRT owns its delegate. Borrow the trial directory, including its copyFrom fast path.
                cache = new NRTCachingDirectory(new FilterDirectory(output) {
                    @Override
                    public void copyFrom(Directory source, String from, String to, IOContext context)
                            throws IOException {
                        in.copyFrom(source, from, to, context);
                    }

                    @Override
                    public void close() {
                        // Owned by BenchmarkDirectory.
                    }
                }, 8, 16);
                output = cache;
            }
        }

        @TearDown(Level.Trial)
        public void verifyAndClose() throws IOException {
            // Validate the last commit against the raw directory before close can flush the NRT cache.
            try (BenchmarkDirectory target = location; NRTCachingDirectory pending = cache;
                    DirectoryReader reader = DirectoryReader.open(target.directory())) {
                if (reader.numDocs() != documents.size()
                        || !Long.toString(sequence).equals(reader.getIndexCommit().getUserData().get("batch"))) {
                    throw new IOException("Last batch is missing or incomplete");
                }
                if (pending != null && pending.listCachedFiles().length != 0) {
                    throw new IOException("Files still cached after commit");
                }
                TrialEvidence.index(target.directory(), parameters.blockSize, parameters.cacheBytes);
                TrialMemory.report(target);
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
        try (DirectoryReader fresh = index.opener.open()) {
            return IndexFixture.searcher(fresh).search(cursor.next(index.text), IndexFixture.HITS);
        }
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @OutputTimeUnit(TimeUnit.MILLISECONDS)
    public long replaceAndCommit(Batch batch) throws IOException {
        return IndexFixture.write(batch.output, batch.documents, ++batch.sequence);
    }
}
