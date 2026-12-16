# Lucene providers on Java 25 — 16 December 2026

Keep the current default. Unsharded text latency improved in this small fixture, while routed
text latency regressed. Neither trend establishes a general speedup. Application-level vector
similarity queries were not measured.

[Run](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/49721337896)
at [23d6365e](https://github.com/carstenartur/jgit-storage-hibernate/commit/23d6365e53eb391f0d28be53e31a7042215ebb3c)
on top of 7f8465f8. [Raw observations](results.csv) retain every CSV column plus run and variant.
Archive SHA-256 `6fb7fd533ee8430aea7f36db48c69861021cdd2f35b78e5a4230e4efdae944bc`.

## Measurements

Medians across three separate JVM runs per variant, including the median of each run's p95.
Text and path use the repository filter alone for baseline and repository routing for eight shards.
Compare variants within a layout. Baseline always ran first in the same JVM as the routed case.

| Layout | Variant | Initial docs/s | Text p95 ms | Path p95 ms | Mass rebuild ms |
|---|---|---:|---:|---:|---:|
| Baseline | stable | 1958 | 1.695 | 1.224 | 836 |
| Baseline | next | 1962 | 1.508 | 1.163 | 967 |
| Baseline | vector | 1902 | 1.291 | 1.044 | 848 |
| 8 shards | stable | 2719 | 0.890 | 0.730 | 544 |
| 8 shards | next | 2939 | 1.001 | 0.759 | 502 |
| 8 shards | vector | 2879 | 1.017 | 0.752 | 513 |

Temurin 25.0.5.1+2-LTS, Linux amd64, AMD EPYC 7763, 4 JVM processors, 1 GiB max heap,
Hibernate Search 8.4.2.Final, H2 file, sync writes. 10,000 synthetic commits evenly distributed
over 100 repositories, then bursts of 50 and 500. 80 warmups and 200 samples per query type.
Order rotated across repetitions. With three repetitions the estimates are noisy, e.g. vector
baseline text p95 ranged from 0.958 to 1.472 ms. No claim of statistical significance.

Run `bash .github/scripts/lucene25.sh` from the measured checkout with JDK 25 and Maven.
See target/lucene25.*/ for logs and measurements. The test-only probe reads a private Lucene
field and may require adaptation for newer releases. Stable (9.12.3) and next (10.4.0)
loaded DefaultVectorUtilSupport. Vector (10.4.0 with `--add-modules=jdk.incubator.vector`)
loaded PanamaVectorUtilSupport, preferred width 256 bits, FMA enabled. The JDK still prints
an incubator warning. The probe verifies provider selection, not SIMD utilization by each query.

## Migration rehearsal

In an isolated fixture, Lucene 9 indexed 1,000 commits from two repositories. With writes
stopped, the test moved the index aside and opened an empty directory with Lucene 10.
Hibernate Search mass indexing restored all 1,000 documents from the same SQL projection.
Reopening the preserved Lucene 9 index with the old backend also restored the same count.
Both comparisons matched 80 ordered hit IDs (top 20 per repository for text and path).
The test covers a fresh rebuild and rollback with no intervening writes. It does not establish
in-place file compatibility, concurrent cutover, or whole-application dependency compatibility.
Reconcile writes or rebuild again before returning to a stale index.
