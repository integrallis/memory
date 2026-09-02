# Retrieval ablations on published datasets — controlled Linux x86-64 run

Run 2026-09-02, 3000 queries across three datasets. Complete.

## What changed as a result

**One default changes: rank-fusion smoothing `k`, 60 → 1.** It is the only setting the evidence
decides. Every other default stands.

## Preflight record

Written before anything was created or run, per the operations runbook.

```text
Experiment:                    Retrieval-stage ablations (retrievers, similarity floor, rank-fusion
                               smoothing, diversity, over-fetch) on MuSiQue, HotpotQA and
                               2WikiMultihopQA, to attribute retrieval quality to individual stages.
Provider / region / plan:      Hetzner Cloud, existing persistent host vectors-bench (ccx33,
                               server ID 147840357). NOTHING WAS PROVISIONED for this run.
Expected hourly and minimum:   USD 0.00 incremental. The host is persistent, already billed
                               monthly, and was not created or destroyed by this experiment.
Maximum authorized spend:      USD 0.00 incremental. Not approached; nothing was provisioned.
UTC creation deadline:         n/a — nothing created.
UTC deletion deadline:         n/a — vectors-bench is persistent infrastructure and MUST NOT be
                               deleted. Only the run root /opt/modeljars-runs/<RUN_ID> is removable.
Correctness gate:              PASSED. Dataset SHA-256 verified on the host; full suite green
                               there (22 classes, 319 tests, 0 failures, 0 skipped).
Performance gate:              None. This run measures retrieval quality, not speed. The host has
                               four physical cores against the workstation's six, so no timing
                               claim may be drawn from it.
Local evidence destination:    projects/memory/benchmark-results/2026-09-01-retrieval-ablation-vps/
```

## Provenance

```text
Host                vectors-bench (Hetzner ccx33, server ID 147840357)
CPU                 AMD EPYC-Milan, 1 socket, 4 cores, 2 threads/core (nproc=8)
RAM                 30 GiB total, 28 GiB available
Java                Temurin 25.0.3+9 LTS
Started / finished  2026-09-02T06:54:58Z → 2026-09-02T07:18:25Z
Raw output          results-raw.txt, sha256 e42b395d1b79324c4ba53bfbcb7f7435811483e16380198f525e83cf6c419677
                    (verified identical host-side and after copying)
Model               all-MiniLM-L6-v2 Q4_K_M, 384-d, via ModelJars
Datasets            resolved and SHA-256 verified, not vendored; digests in DatasetSource
```

**Commit:** `results-raw.txt` records `commit=1dad11a71de0…`. That hash no longer exists: the branch
was rewritten immediately afterwards to strip a binary embedding cache that had been committed by
mistake. The rewritten commit is **`60fd6d9`**, and its tree is byte-identical to `1dad11a` apart
from the removed cache file, which no code reads. Recorded here rather than silently corrected in
the raw file, because the raw file is the evidence and editing it would defeat the point of having
one.

`results-musique-f347911.txt` is an earlier partial run kept only because it reproduces the MuSiQue
numbers below from a different commit.

## Retrievers — the finding that needed more than one dataset

recall@5 / MRR, 1000 queries each.

| dataset | semantic-only | lexical-only | hybrid (default) |
|---|---|---|---|
| MuSiQue | **0.633 / 0.841** | 0.542 / 0.696 | 0.625 / 0.829 |
| HotpotQA | 0.838 / 0.883 | 0.826 / 0.879 | **0.880 / 0.904** |
| 2WikiMultihopQA | 0.791 / 0.937 | 0.781 / 0.886 | **0.791 / 0.942** |

**The hybrid stands.** It wins on HotpotQA outright, wins MRR on 2WikiMultihopQA at equal recall,
and loses only on MuSiQue.

This is the reason a single benchmark cannot set a default. MuSiQue alone — measured first, at
n=200 and again at n=1000 — said the hybrid was worse than embeddings alone on both metrics, and
the case for deleting it looked clean. Two further datasets say the opposite. Acting on the first
result would have removed a stage that earns its place on two thirds of the evidence.

**Independently corroborated 2026-09-02.** Agent Zero Memory (arXiv 2608.29606), current state of
the art on LongMemEval, ablates the same thing with everything else held fixed and finds no single
channel recovers the hybrid: embedding+lexical 95.20, embedding-only 94.00 (−1.20), lexical-only
93.40 (−1.80). Their stated mechanism is the one inferred here — embeddings retrieve paraphrase
with no lexical overlap, lexical retrieves the exact identifiers, names and rare terms that
embedding similarity blurs. That is a different benchmark and a different metric (LLM-judged answer
accuracy, not recall@k), so it is supporting evidence and not a comparable number.

Why MuSiQue disagrees is not established. It differs in having twenty candidates per question
rather than ten, and in composing multi-hop questions that share less vocabulary with their
supporting passages. That is a hypothesis, not a finding.

## Rank-fusion smoothing — the one decidable change

| dataset | k=1 | k=10 | k=60 (default) | k=200 |
|---|---|---|---|---|
| MuSiQue | **0.645 / 0.837** | 0.641 / 0.833 | 0.625 / 0.829 | 0.623 / 0.828 |
| HotpotQA | **0.887 / 0.914** | 0.886 / 0.906 | 0.880 / 0.904 | 0.880 / 0.904 |
| 2WikiMultihopQA | **0.800 / 0.942** | 0.795 / 0.941 | 0.791 / 0.942 | 0.791 / 0.942 |

`k=1` is better than or equal to `k=60` on **both metrics on all three datasets**, and worse on
none. The effect is monotonic in `k` throughout. This is the only unanimous result in the run, and
the default changes on it.

**Open question raised 2026-09-02.** Agent Zero Memory, the current state of the art on
LongMemEval, fuses at k=60 — but over *three* channels each drawing a top-K from a corpus-scale
index, where we fuse two rankings over ten to twenty candidates. A large k flattens the top ranks,
which matters little when each channel contributes many candidates and a great deal when each
contributes ten. **If k=1 stops winning on LongMemEval, where candidate sets run to hundreds of
turns, then this default is a function of candidate-set size rather than a constant, and must be
re-derived rather than carried.** That sweep is queued.

`k=60` came from Cormack et al. (2009), where fusion runs over large TREC pools with many
contributing systems. Two rankings over ten to twenty candidates is a different regime: a large `k`
flattens the gap between rank 1 and rank 5 until agreement at the top stops counting for much. The
inherited constant was a starting point, and measurement moved it.

## Over-fetch — a real trade-off, not a default change

| dataset | ×1 | ×2 | ×4 (default) | ×8 |
|---|---|---|---|---|
| MuSiQue | **0.637** / 0.826 | 0.620 / 0.829 | 0.625 / **0.829** | 0.625 / 0.829 |
| HotpotQA | **0.886** / 0.901 | 0.880 / 0.904 | 0.880 / **0.904** | 0.880 / 0.904 |
| 2WikiMultihopQA | **0.802** / 0.939 | 0.791 / 0.942 | 0.791 / **0.942** | 0.791 / 0.942 |

Consistent on all three: fetching fewer candidates gains roughly 0.01 recall and costs roughly
0.003 MRR. Both directions are consistent enough to be real rather than noise, which makes this a
genuine trade-off between finding more and ranking better, not an error to correct. Left at 4
because nothing here says which side to prefer, and choosing silently would hide the trade from
whoever later depends on it.

Note that this points the same way as the fusion result: both `k=1` and `×1` reduce how much the
weaker lexical ranking influences the outcome. That is a coherent story and a hypothesis worth a
targeted experiment — it is not itself evidence.

## Similarity floor — not decidable

| dataset | best floor | recall at best | recall at 0.0 |
|---|---|---|---|
| MuSiQue | 0.3 | 0.628 | 0.625 |
| HotpotQA | 0.2 | 0.883 | 0.880 |
| 2WikiMultihopQA | 0.2 | 0.798 | 0.791 |

The three disagree, and the margins (0.003–0.007) are within what a different question sample would
move. Recall is flat from −1.0 to about 0.4 and degrades beyond it on all three. Unchanged at 0.0.

MRR behaves differently from recall on 2WikiMultihopQA — it keeps improving to 0.949 at floor 0.5
while recall falls to 0.785. A floor trades finding for ranking, which is worth remembering when a
future workload cares about one more than the other.

## Diversity — inert here, and therefore untested

Recall is **identical to three decimals at every λ from 0.3 to 0.9 on all three datasets**, and MRR
is very slightly worse at low λ.

The honest reading is not that MMR is useless but that these datasets cannot test it. They are
curated candidate sets with distractors, not stores containing near-duplicate memories, so there is
nothing for a diversity stage to suppress. Judging it here would be judging it on data that cannot
exercise it. It stays off by default, and the question stays open pending a corpus with genuine
redundancy — which is exactly what an agentic memory store accumulates and what a dedup benchmark
will need anyway.

## Limits on what these numbers support

- **These are retrieval benchmarks, not memory benchmarks.** They carry no timestamps, so recency
  and decay were not measured at all, and the recency ablation was omitted for that reason.
- **Each query is scored against its own candidate set** of ten to twenty documents, not a shared
  corpus. Absolute recall is therefore far higher than a full-corpus task would give. These numbers
  are comparable to each other and to nothing else.
- **No timing claim.** The host is slower than the workstation for this work.
- **Truncation.** All-MiniLM accepts 512 tokens; HotpotQA and 2WikiMultihopQA contain passages past
  that, which are shortened until the model accepts them. A shortened passage may have lost the
  sentence that answered its query, capping recall for reasons unrelated to retrieval. This is a
  real constraint on the embedder default, not only a harness detail — see gate #2.
