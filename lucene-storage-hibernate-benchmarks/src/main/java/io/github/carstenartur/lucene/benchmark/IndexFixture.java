package io.github.carstenartur.lucene.benchmark;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IOContext;

/** Seeded commit-like documents and a reference index for checking each measured directory. */
final class IndexFixture {
    static final int HITS = 10;
    private static final String[] TOPICS = {
        "merge", "commit", "refactor", "rebase", "cache", "history", "revert", "branch"
    };

    private IndexFixture() {
    }

    static List<Document> documents(int count) {
        if (count < TOPICS.length * HITS) {
            throw new IllegalArgumentException("Need at least " + TOPICS.length * HITS + " documents");
        }
        List<Document> result = new ArrayList<>(count);
        for (int id = 0; id < count; id++) {
            Document document = new Document();
            String message = "Fix " + TOPICS[id % TOPICS.length] + " handling in module " + (id % 37)
                    + " for repository " + (id % 101) + " issue " + id;
            document.add(new TextField("message", message, Field.Store.YES));
            document.add(new KnnFloatVectorField("embedding", vector(id)));
            result.add(document);
        }
        return result;
    }

    private static float[] vector(int id) {
        SplittableRandom random = new SplittableRandom(0x5EEDL + id);
        float[] coordinates = new float[64];
        for (int i = 0; i < coordinates.length; i++) {
            coordinates[i] = random.nextFloat();
        }
        return coordinates;
    }

    static Query[] textQueries() {
        Query[] queries = new Query[TOPICS.length];
        for (int i = 0; i < queries.length; i++) {
            queries[i] = new TermQuery(new Term("message", TOPICS[i]));
        }
        return queries;
    }

    static Query[] vectorQueries(int count, int requested) {
        if (requested < 1 || requested > count) {
            throw new IllegalArgumentException("Invalid number of vector queries");
        }
        Query[] queries = new Query[requested];
        for (int i = 0; i < queries.length; i++) {
            queries[i] = new KnnFloatVectorQuery("embedding", vector((int) ((long) i * count / queries.length)), HITS);
        }
        return queries;
    }

    static long write(Directory target, List<Document> documents, long batch) throws IOException {
        try (StandardAnalyzer analyzer = new StandardAnalyzer();
                IndexWriter writer = new IndexWriter(target, new IndexWriterConfig(analyzer)
                        .setOpenMode(IndexWriterConfig.OpenMode.CREATE))) {
            for (Document document : documents) {
                writer.addDocument(document);
            }
            writer.setLiveCommitData(Map.of("batch", Long.toString(batch)).entrySet());
            return writer.commit();
        }
    }

    static IndexSearcher searcher(DirectoryReader reader) {
        IndexSearcher searcher = new IndexSearcher(reader);
        searcher.setQueryCache(null);
        return searcher;
    }

    static void populateAndVerify(Directory target, ReaderOpener opener, LuceneStorageBenchmark.Parameters options,
            Query[] text, Query[] vectors, boolean checkVectors) throws IOException {
        try (Directory source = new ByteBuffersDirectory()) {
            ReferenceIndex.populate(source, options.documents);
            for (String file : source.listAll()) {
                target.copyFrom(source, file, file, IOContext.DEFAULT);
            }
            target.sync(List.of(target.listAll()));
            target.syncMetaData();
            TrialEvidence.index(target, options.blockSize, options.cacheBytes);
            ReadFootprint trace = new ReadFootprint(source, options.blockSize);
            try (DirectoryReader expected = DirectoryReader.open(trace);
                    DirectoryReader actual = opener.open()) {
                if (actual.numDocs() != options.documents) {
                    throw new IOException("Unexpected document count " + actual.numDocs());
                }
                trace.readAndReset(); // Exclude indexing, copying and opening the reader.
                checkQueries(searcher(expected), searcher(actual), text);
                long termBytes = trace.readAndReset();
                if (checkVectors) {
                    checkQueries(searcher(expected), searcher(actual), vectors);
                }
                TrialEvidence.queries(termBytes, checkVectors ? trace.readAndReset() : -1, options.cacheBytes);
            }
        }
    }

    private static void checkQueries(IndexSearcher expected, IndexSearcher actual, Query[] queries) throws IOException {
        for (Query query : queries) {
            TopDocs reference = expected.search(query, HITS);
            TopDocs result = actual.search(query, HITS);
            if (!reference.totalHits.equals(result.totalHits)
                    || result.scoreDocs.length != HITS || reference.scoreDocs.length != HITS) {
                throw new IOException("Inconsistent hit count for " + query);
            }
            for (int i = 0; i < HITS; i++) {
                ScoreDoc left = reference.scoreDocs[i];
                ScoreDoc right = result.scoreDocs[i];
                if (left.doc != right.doc || Math.abs(left.score - right.score) > 1e-5f
                        || !Float.isFinite(right.score)) {
                    throw new IOException("Inconsistent result at rank " + i + " for " + query);
                }
            }
        }
    }
}
