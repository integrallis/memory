# Retrieval ablations on published datasets — controlled Linux x86-64 run

Status: in progress.

## Preflight record

Written before anything was created or run, per the operations runbook.

```text
Experiment:                    Retrieval-stage ablations (retrievers, similarity floor, rank-fusion
                               smoothing, diversity, over-fetch) on MuSiQue, HotpotQA and
                               2WikiMultihopQA, to attribute retrieval quality to individual stages.
Provider / region / plan:      Hetzner Cloud, existing persistent host vectors-bench (ccx33,
                               server ID 147840357). NOTHING IS PROVISIONED for this run.
Expected hourly and minimum:   USD 0.00 incremental. The host is persistent, already billed
                               monthly, and is not created or destroyed by this experiment.
Maximum authorized spend:      USD 0.00 incremental. Any step that would require provisioning
                               stops and returns to Brian for approval.
UTC creation deadline:         n/a — nothing is created.
UTC deletion deadline:         n/a — vectors-bench is persistent infrastructure and MUST NOT be
                               deleted. Only the run root /opt/modeljars-runs/<RUN_ID> is removable.
Correctness gate:              The dataset SHA-256 recorded in DatasetSource must verify on the
                               host, and the full test suite must pass there, before any number is
                               recorded. Numbers from unverified bytes are not comparable.
Performance gate:              None. This run measures retrieval quality (recall@k, MRR), not
                               speed. The host has fewer physical cores than the workstation, so
                               no timing claim may be made from it.
Local evidence destination:    projects/memory/benchmark-results/2026-09-01-retrieval-ablation-vps/
```

## Why this host, given it is slower

Measured, not assumed: `vectors-bench` is 4 physical cores / 8 threads (AMD EPYC Milan); the
workstation is 6 physical / 12 logical (i7-9750H). For the CPU-bound embedding pass this host is
**not** faster, and it is used here for reproducibility rather than speed — a controlled Linux
x86-64 environment, a clean checkout at a named commit, and a long run that does not occupy the
workstation. Any wall-clock figure from this run describes this host and is not a performance claim
about the library.

## Host baseline

Captured read-only before the run:

```text
hostname            vectors-bench
CPU                 AMD EPYC-Milan Processor, 1 socket, 4 cores, 2 threads/core (nproc=8)
RAM                 30 GiB total, 28 GiB available
Disk                /dev/sda1 225G, 199G used, 17G available (93% full)
Load at start       0.08 0.02 0.01 (idle; ollama serve resident but idle)
Java                Temurin 25.0.3+9 LTS (openjdk 25.0.3 2026-04-21)
Uptime              59 days
```

Disk headroom was checked because the runbook flags this host at 93% full. The run's footprint is
small: a repository checkout, three dataset JSON files (~27 MB), one 20 MB embedding model, and an
embedding cache on the order of 65 MB.

## What is measured

Each ablation group varies one thing and holds the rest still, which is the only arrangement from
which a difference in the numbers can be attributed to a cause. Every configuration is printed
beside its result via `RetrievalSettings.describe()`.

Datasets are resolved and SHA-256 verified rather than vendored. They carry per-query gold-document
labels, so recall@k and MRR are computed directly with no LLM judge between the system and the
number.

## Results

Pending.

## Caveats fixed to this run

- These are retrieval benchmarks. They have no timestamps, so recency and decay cannot be measured
  on them at all, and the recency ablation is expected to be flat here for that reason.
- Each query is scored against its own candidate set (10–20 documents), not against a shared
  corpus. Absolute recall is therefore much higher than a full-corpus retrieval task would give,
  and these numbers are comparable only to each other.
