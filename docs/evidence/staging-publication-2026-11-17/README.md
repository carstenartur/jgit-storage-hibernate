# Staging overlap through durable Git ref commit

Both experimental readers met the local non-regression limit. With reads paced
at 150 MiB/s and 50 ms added round-trip time (RTT), both reduced elapsed time
by at least 5% at the measured configuration. **Keep the production writer
synchronous.** These studies cover one writer, a payload of 128 MiB + 257 bytes
and a 16 MiB window on ext4 with PostgreSQL 17.10. Broader local and concurrent
publication tests remain open in [#189](https://github.com/carstenartur/jgit-storage-hibernate/issues/189).

![Elapsed time relative to the synchronous control, with six forks per reader and profile](paired-effects.svg)

| Profile | Reader | Elapsed change | One-sided upper bound | Required upper bound |
| --- | --- | ---: | ---: | ---: |
| Local | Virtual | −0.90% | +0.81% | ≤ +5% |
| Local | Platform | −2.07% | −1.44% | ≤ +5% |
| Paced | Virtual | −9.62% | −6.56% | ≤ −5% |
| Paced | Platform | −10.69% | −8.53% | ≤ −5% |

Each comparison uses the synchronous control from the same fork and round.
Negative changes mean faster publication. The local profile used unpaced
staging and no added RTT. The profiles differ in source revision, pacing and
RTT, so comparing their results cannot isolate the effect of any one change.

## What was measured

Timing began before streaming the fixture into JGit and ended when the ref
update committed. This included object construction, compression, pack staging
and persistence. Fixture generation and verification after cold reopen ran
outside the timer. The experiment excluded Git transport. All modes produced
the same commit and blob across both runs.

Each profile ran six independent JVM and PostgreSQL forks. Each fork discarded
two warm-up rounds, then rotated the three modes over nine retained rounds.
That gives 162 publications per profile and six independent estimates per reader.
The [protocol](../../operations/staging-pipeline-evidence.md) describes the
checks on payload bytes, WAL movement and memory bounds.

## Evidence and calculation

| Summary | Source | Median RTT range across forks | Aggregate job | Raw ZIPs by fork | Aggregate |
| --- | --- | ---: | --- | --- | --- |
| [Local](local-git-summary.json) | [144b3475](https://github.com/carstenartur/jgit-storage-hibernate/commit/144b34754b57d67f938c0f235f30f106d02dff92) | 0.144–0.265 ms | [42609949503](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/42609949503/job/129141727431) | [1](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/42609949503/artifacts/13670411407) · [2](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/42609949503/artifacts/13670795363) · [3](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/42609949503/artifacts/13670681321) · [4](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/42609949503/artifacts/13670078633) · [5](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/42609949503/artifacts/13669594453) · [6](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/42609949503/artifacts/13670003136) | [ZIP](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/42609949503/artifacts/13669474453) |
| [Paced](paced-git-summary.json) | [78c80a49](https://github.com/carstenartur/jgit-storage-hibernate/commit/78c80a4906a9c082509e8f65934834d0ba53e7ec) | 50.79–51.15 ms | [44017022354](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/44017022354/job/133834131097) | [1](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/44017022354/artifacts/14300825409) · [2](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/44017022354/artifacts/14300151570) · [3](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/44017022354/artifacts/14300493216) · [4](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/44017022354/artifacts/14301071965) · [5](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/44017022354/artifacts/14301052824) · [6](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/44017022354/artifacts/14301058009) | [ZIP](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/44017022354/artifacts/14301402800) |

The two JSON summaries preserve the aggregate jobs' printed results.
[Archive metadata](archives.json) records the artifact names, URLs and ZIP
digests reported by GitHub. Hosted artifacts can expire. The summaries retain
each fork's effect even when the underlying per-round data are unavailable.

Each dot shows the geometric mean change for nine paired elapsed-time ratios.
To reproduce the table and chart from either JSON file, take
`x = log1p(fork_change_percent / 100)` for each of the six forks per reader.
The diamond is `100 * expm1(mean(x))`. The cap is
`100 * expm1(mean(x) + 2.570581835636305 * stdev(x) / sqrt(6))` using the
sample standard deviation. This one-sided 97.5% Student t bound gives 95%
joint confidence across the two readers within each profile by Bonferroni
correction. The dashed line marks that profile's acceptance limit.

The [evidence script](../../../.github/scripts/staging_pipeline_evidence.py)
can also recompute each summary from the raw ZIPs. Extract the six ZIPs into
separate directories named after the artifacts under `target/staging-local`
or `target/staging-paced`, preserving their internal paths. Run from the
repository root.

```bash
python3 .github/scripts/staging_pipeline_evidence.py summarize-local-git \
  target/staging-local --attempt 1 --expected-commit 144b34754b57d67f938c0f235f30f106d02dff92
python3 .github/scripts/staging_pipeline_evidence.py summarize-paced-git \
  target/staging-paced --attempt 1 --expected-commit 78c80a4906a9c082509e8f65934834d0ba53e7ec
```

See the [performance dashboard](../../performance-status.md#staged-chunk-transfer-experiment)
for the separate raw-transfer timings, phase charts and rollback coverage.
