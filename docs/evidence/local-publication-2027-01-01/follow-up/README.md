# Larger local checks on the merged JGit 8 code

These diagnostics ran on [68b417c](https://github.com/carstenartur/jgit-storage-hibernate/commit/68b417c3292907bb292a1416b6d0a42452b4e389)
on 1 January 2027, in sequence on the same host. The
[previous measurements](../README.md) describe the dependency versions and the
incomplete earlier attempts. The checks below exercise previously unmeasured
combinations on this release line. They leave the production settings unchanged.

## One million ranked results (#230)

The largest sampled live ranked page shrank by a factor of 32 when the probe
used a fixed reader. Each run verified every ordered result, including ties,
full instant precision and null fields. Both finished with zero live FieldDoc
instances after closing, zero SQL statements, no entity hydration and balanced
session counts.

| Probe | After 16,384 rows | After 524,288 rows | After 1,000,000 rows | After close |
|---|---:|---:|---:|---:|
| [SearchScroll](scroll-false.csv) | 65,536 | 524,288 | 16,960 | 0 |
| [Fixed reader](scroll-true.csv) | 16,384 | 16,384 | 576 | 0 |

The fixed reader ran first. After page one, a second session added a match
that would sort onto a later page. The live query saw 1,000,001 matches and
the pinned reader returned exactly the original million. This is a useful
snapshot check in the single-tenant fixture. It does not validate production
tenant isolation or custom scoring. The counts cover live ranked hits at
sample points. They do not measure total retained heap. Histogram collection
forces GC, so these runs cannot establish export throughput.

Follow the [probe instructions](../../../../reproducers/hibernate-search-ranked-scroll/README.md#compare-a-fixed-reader-with-the-released-scroll)
using 1,000,000 documents, a 16,384-row chunk, four active processors and
the [fixed-reader](scroll-true.txt) or [baseline](scroll-false.txt) JVM
settings. Apply the 16,384-hit budget only in fixed-reader mode.

## Full 512 MiB publication with 32 MiB windows (#189)

All three modes completed under the same 512 MiB heap cap as the earlier
16 MiB test. This resolves the local feasibility question for the larger
window. It does not explain the earlier killed processes. The fixture
had 536,871,169 bytes. Each mode published the same commit and blob,
verified the ref and read the complete blob back after a block cache reset.
The PostgreSQL WAL position advanced for every publication.

| Mode | Seconds through ref commit | Allocated bytes | Windows retained |
|---|---:|---:|---:|
| Synchronous | 44.66 | 1,648,633,792 | 1 |
| Virtual reader | 48.33 | 1,148,104,376 | 2 |
| Platform reader | 44.20 | 1,147,572,472 | 2 |

The platform reader finished about 1% ahead of synchronous transfer. The
virtual reader took about 8% longer. The order was fixed and each mode ran
once. Neither result qualifies a default change. The allocation counter
records cumulative allocations, including objects collected during publication.

Use the [previous 512 MiB setup](../README.md#staging-and-rollback-189) with
`window_mib=32`. The [environment](git-publication.properties) and
[raw rows](git-publication.csv) record the exact boundary, identity and counts.

## Four writers sharing one repository (#161)

The exploratory pilot used the size policy first. After seeing that result,
we fixed the next six pairs and alternated which policy went first. The pilot
is excluded from the paired summary. All runs used the built-in PostgreSQL
pool, the stateful writer, no added network delay and a 768 KiB + 257 byte
blob. This size is below the default 1 MiB threshold and above the inline
limit, so contention can change the selected publication path.

Each policy used its own JMH 1.37 fork with G1 and a fixed 1 GiB heap.
Each fork had two warmups and four measurement iterations of three seconds
each. Each operation writes a blob and creates a new ref. Every writer opens
its own repository handle and SessionFactory. The two policies used the same
time budget. The links preserve all JMH JSON values including individual
iterations, with whitespace compacted.

| Pair | First policy | Size (ops/s) | Contention-aware (ops/s) | Throughput change |
|---|---|---:|---:|---:|
| [Pilot](diagnostic.json) | size | 11.45 | 19.97 | +74.4% |
| [1](pair-1.json) | contention-aware | 10.40 | 10.10 | -2.9% |
| [2](pair-2.json) | size | 9.63 | 20.90 | +117.1% |
| [3](pair-3.json) | contention-aware | 9.17 | 24.08 | +162.6% |
| [4](pair-4.json) | size | 8.47 | 16.99 | +100.5% |
| [5](pair-5.json) | contention-aware | 11.69 | 14.62 | +25.1% |
| [6](pair-6.json) | size | 9.44 | 14.20 | +50.5% |

Across the six pairs, the geometric mean of the six within-pair throughput
ratios was **1.660**. The adaptive policy was faster in five pairs. When it
ran first, the geometric mean was 1.472. When it ran second, it was 1.871.
The spread and the small sample make this an exploratory result. A simple
one-sided sign test for at least five wins out of six under equal independent
win probabilities gives 7/64 (about 0.109).

The counters help explain the difference. With the size policy, the payload
stays under the repository lock. With the adaptive policy, the benchmark
recorded 1,262 pre-persisted selections and exactly as many unlocked writes.
The resulting lock intervals were shorter, at the cost of more transactions.

| Across the six pairs | Size | Contention-aware |
|---|---:|---:|
| Completed Git operations | 827 | 1,304 |
| Pre-persisted selections | 0 | 1,262 |
| Pack publication lock held per operation | 62.59 ms | 12.23 ms |
| Repository lock acquisition per operation | 235.34 ms | 47.28 ms |
| Storage transactions per operation | 2.09 | 3.10 |

For each column, divide the sum of each JMH event counter across the six
forks by the summed `publications` counter, converting microseconds to
milliseconds for the two lock rows. Lock acquisition covers all repository
locks in the operation. Path counters can include multiple selections per
operation. These averages cannot establish a tail-latency guarantee.

To reproduce, use the [local JMH setup](../README.md#independent-publication-161)
with `ConcurrentPublicationBenchmark.publishToSameRepository` and the following
arguments. Alternate the order of the two values in `publicationPolicy` for
each pair. Keep the database local and disposable. The benchmark creates
and drops its schema.

```sh
-p backend=postgresql -p deployment=loopback -p payloadKiB=768 -t 4 \
-p publicationPolicy=contention-aware,size -f 1 -wi 2 -w 3s -i 4 -r 3s \
-prof gc -rf json -rff pair-1.json
```

Keep the size policy as the default. The shared-repository signal warrants
a larger paired study with independent-repository controls, additional RTTs
and both pools before changing policy. The original JDK 21 failure remains
part of the record.
