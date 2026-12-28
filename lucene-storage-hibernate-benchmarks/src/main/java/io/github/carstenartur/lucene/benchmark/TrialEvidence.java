/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.benchmark;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;

import javax.sql.DataSource;

import org.apache.lucene.store.Directory;

import io.github.carstenartur.lucene.hibernate.HibernateDirectory;

/** Validate trial inputs in the JMH fork, outside timed operations. */
final class TrialEvidence {
    private TrialEvidence() {
    }

    static void storageJar() throws IOException {
        String expected = System.getenv("LUCENE_EXPECTED_JAR_SHA256");
        try {
            var location = HibernateDirectory.class.getProtectionDomain().getCodeSource().getLocation();
            Path jar = Path.of(location.toURI());
            if (!Files.isRegularFile(jar) && expected == null) {
                return; // Local IDE launch from a classes directory.
            }
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar));
            String actual = HexFormat.of().formatHex(digest);
            System.out.printf("LUCENE_EVIDENCE storageJar=%s sha256=%s%n", jar.getFileName(), actual);
            if (expected != null && !actual.equalsIgnoreCase(expected)) {
                throw new IOException("Wrong storage JAR loaded by benchmark fork");
            }
        } catch (URISyntaxException | NoSuchAlgorithmException e) {
            throw new IOException("Cannot identify storage JAR", e);
        }
    }

    static void latency(DataSource pool) throws IOException {
        double minimum = Double.parseDouble(System.getenv().getOrDefault("LUCENE_MIN_RTT_MS", "0"));
        long[] samples = new long[9];
        try (var connection = pool.getConnection(); var query = connection.createStatement()) {
            for (int i = -3; i < samples.length; i++) {
                long start = System.nanoTime();
                try (var result = query.executeQuery("select 1")) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new IOException("PostgreSQL probe failed");
                    }
                }
                if (i >= 0) {
                    samples[i] = System.nanoTime() - start;
                }
            }
        } catch (SQLException e) {
            throw new IOException("Cannot measure PostgreSQL latency", e);
        }
        Arrays.sort(samples);
        double medianMs = samples[samples.length / 2] / 1_000_000.0;
        System.out.printf(Locale.ROOT, "LUCENE_EVIDENCE selectOneMedianMs=%.3f minimumMs=%.3f%n", medianMs, minimum);
        if (!Double.isFinite(minimum) || minimum < 0 || medianMs < minimum) {
            throw new IOException("Check the configured PostgreSQL delay");
        }
    }

    static void index(Directory directory, int blockSize, long cacheBytes) throws IOException {
        long bytes = 0;
        long blocked = 0;
        for (String file : directory.listAll()) {
            long length = directory.fileLength(file);
            bytes += length;
            if (length > blockSize) {
                blocked += length;
            }
        }
        System.out.printf("LUCENE_EVIDENCE indexBytes=%d blockPayloadBytes=%d blockSize=%d cacheBytes=%d%n",
                bytes, blocked, blockSize, cacheBytes);
        checkBudget(blocked, cacheBytes);
    }

    static void queries(long termBytes, long knnBytes, long cacheBytes) throws IOException {
        System.out.printf("LUCENE_EVIDENCE termTouchedBytes=%d knnTouchedBytes=%d%n", termBytes, knnBytes);
        if (knnBytes >= 0) {
            checkBudget(knnBytes, cacheBytes);
        }
    }

    private static void checkBudget(long bytes, long cacheBytes) throws IOException {
        if (Boolean.parseBoolean(System.getenv("LUCENE_REQUIRE_OVERSIZE")) && bytes <= cacheBytes) {
            throw new IOException("Working set " + bytes + " does not exceed cache budget " + cacheBytes);
        }
    }
}
