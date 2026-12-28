/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.benchmark;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Opt-in Linux memory evidence, collected after timing and before releasing the index. */
final class TrialMemory {
    private TrialMemory() {
    }

    static void report(BenchmarkDirectory location) {
        if (!Boolean.parseBoolean(System.getenv("LUCENE_MEASURE_RAM"))) {
            return;
        }
        var memory = ManagementFactory.getMemoryMXBean();
        var heap = memory.getHeapMemoryUsage();
        var status = counters(Path.of("/proc/self/status"));
        var rollup = counters(Path.of("/proc/self/smaps_rollup"));
        long dbBytes = -1;
        Map<String, Long> db = Map.of();
        String group = System.getenv("LUCENE_DB_CGROUP");
        if (group != null && !group.isBlank()) {
            Path cgroup = Path.of(group).normalize();
            if (cgroup.startsWith("/sys/fs/cgroup") && cgroup.getNameCount() > 3) {
                try {
                    dbBytes = Long.parseLong(Files.readString(cgroup.resolve("memory.current")).trim());
                    db = counters(cgroup.resolve("memory.stat"));
                } catch (IOException | NumberFormatException unavailable) {
                    System.err.println("Cannot read database cgroup counters");
                }
            }
        }
        // A post-GC estimate is useful for distinguishing the retained heap from churn.
        // Never request a collection during a measured iteration.
        memory.gc();
        long retained = memory.getHeapMemoryUsage().getUsed();
        System.out.printf(Locale.ROOT,
                "LUCENE_MEMORY heapLimit=%d heapUsed=%d heapCommitted=%d afterGc=%d "
                + "rssKiB=%d peakRssKiB=%d anonKiB=%d fileKiB=%d pssKiB=%d "
                + "residentIndex=%d dbCurrent=%d dbAnon=%d dbFile=%d dbShmem=%d%n",
                heap.getMax(), heap.getUsed(), heap.getCommitted(), retained,
                status.getOrDefault("VmRSS", -1L), status.getOrDefault("VmHWM", -1L),
                status.getOrDefault("RssAnon", -1L), status.getOrDefault("RssFile", -1L),
                rollup.getOrDefault("Pss", -1L), residentBytes(location.path()), dbBytes,
                db.getOrDefault("anon", -1L), db.getOrDefault("file", -1L), db.getOrDefault("shmem", -1L));
    }

    private static Map<String, Long> counters(Path file) {
        var result = new HashMap<String, Long>();
        try {
            for (String line : Files.readAllLines(file)) {
                String[] fields = line.trim().split("\\s+", 3);
                if (fields.length >= 2 && fields[1].matches("[0-9]+")) {
                    result.put(fields[0].replace(":", ""), Long.parseLong(fields[1]));
                }
            }
        } catch (IOException | NumberFormatException unavailable) {
            return Map.of();
        }
        return result;
    }

    // Mapped pages may also occur in RSS. Do not sum the two counters.
    private static long residentBytes(Path directory) {
        if (directory == null) {
            return -1;
        }
        var command = new ArrayList<>(List.of("fincore", "--bytes", "--raw",
                "--noheadings", "--output", "RES", "--"));
        try (var files = Files.list(directory)) {
            files.filter(Files::isRegularFile).map(Path::toString).forEach(command::add);
            Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var input = process.inputReader()) {
                long bytes = 0;
                for (String row; (row = input.readLine()) != null;) {
                    bytes += Long.parseLong(row.trim());
                }
                return process.waitFor() == 0 ? bytes : -1;
            } finally {
                process.destroy();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return -1;
        } catch (IOException | NumberFormatException unavailable) {
            return -1;
        }
    }
}
