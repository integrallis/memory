# #723: recall's recency lookahead (`RECENCY_LOOKAHEAD = 9`)

**Question.** PR #719 makes recall fill its result place by place: place n takes the best-blended
record (relevance with recency and importance) among the first `n + RECENCY_LOOKAHEAD` hits not yet
placed (`MemoryStore.placeByLookahead`), and each retriever fetches deep enough for that
(`MemoryStore.reach`). The value 9 was chosen so place 1 of the server's default page (limit 10,
`SearchRequest.effectiveLimit`) sees the same ten hits it saw before #719. It was never measured.
Does any other lookahead retrieve better, and what did #719 itself change against the window re-sort
it replaced? Retrieval only.

Sources: integrallis/memory#723 (the arms, the data requirement, the decision rule), PR #719 (the
placement, merged 2026-12-11 as `9d689f3f`), #699. This README is the protocol; it is committed
before any arm runs, and the log below is appended to, never edited.

## Written before the run

### What the lookahead does, from source (this branch)

- `MemoryStore.placeByLookahead`: place n (1-based) is the best `scoreOf` among unplaced hits whose
  relevance position is below `n + L`; if none is in range, the first unplaced hit. The blend is
  `scoreOf` at the shipped weight (recency 0.80 on relevance, importance 0).
- `MemoryStore.reach(window) = window + L`: hydration reads that many hits, and with more than one
  ranking to fuse each retriever fetches `reach(k) x overFetch` candidates (`overFetch = 4`); a
  single channel fetches `max(4k, k + L)`.
- Consequences read from the code, not measured: a record rises at most L places above its relevance
  rank; at **L = 0** placement is relevance order, so with L = 0 the recency blend cannot reorder
  anything and the result equals recency off (gate G4 checks this on every query). The result for k
  is a prefix of the result for k' > k under every L (`RecencyLookaheadPropertyTest`,
  `RecencyPagingRecallTest`; gate G3 checks it on the data).
- Before #719 (`0c9cf9cd`, the merge's first parent) recall sorted the first k hits by the blend and
  fused with plain `fuse` at depth `k x overFetch`: recency could reorder within the top k but not
  change which k were returned, and the result for k was not a prefix of the result for k'.

### The switch

`memory.bench.recencyLookahead`, a system property `MemoryStore` reads when a store is built
(`RECENCY_LOOKAHEAD_PROPERTY`), replaces the constant for placement and fetch depth together;
unset, the constant applies. No surface sets it. `DatasetSweep` prints `Recency lookahead: <value>`
in every log, and gates G2, G4 and G5 check the value reached the stores.
`RecencyLookaheadPropertyTest` pins its behaviour (place of a new record at relevance rank 12 is
`max(1, 12 - L)`; the fetch depth follows L; an invalid value fails the store).

### Arms

| arm | build | lookahead |
|---|---|---|
| `L0`, `L3`, `L4`, `L19`, `L27` | this branch | `-Dmemory.bench.recencyLookahead=<n>` |
| `L9` | this branch | property unset: the shipped constant |
| `m719` | `9d689f3f` (#719's merge) + `variants/m719.patch` | the constant 9, not switchable there |
| `pre719` | `0c9cf9cd` (#719's first parent) + `variants/pre719.patch` | none: window re-sort |
| recency off | every run, as configurations `*-recency-off` | n/a |

`L0, L3, L9, L27` are the brief's arms, `L0, L4, L19` the issue's; both sets run. The variant
patches touch `memory-bench` only (the LoCoMo loader, the `lookahead` group, the query-id routing
fix, the banner); `memory-core` is the commit's own. `pre719` vs `m719` isolates #719 exactly;
`m719` vs `L9` is the drift of the 250 commits since #719 merged and is reported, not decided on.

Configurations (`DatasetSweep` group `lookahead`, `Ablations.lookahead`): `hybrid` (the server's
default route: `memory.retrieval.mode` hybrid, fusion rrf), `semantic-only`, and each with recency
off. Everything else is `RetrievalSettings.defaults()`: recency weight 0.80, importance 0, diversity
off, similarity floor 0, no reranker, exact indexes (`BruteForceVectorIndex`, `Bm25TextIndex`),
each query in its own store.

### Data

| key | dataset, file sha256 | questions | timed | vectors (gemma-300m, no prefixes), sha256 |
|---|---|---|---|---|
| `lme-a` | LongMemEval-S cleaned (MIT), `longmemeval-s.json` `d6f21ea9…c3a442` (pinned in `DatasetSource`) | 0-124, 119 scored | yes | `q184-2026-11-05/gemma-300m/none/longmemeval/8abc….vec` `6341ebe3…6b90f72f` |
| `lme-b` | the same file | 125-499, 360 scored | yes | `longmemeval-full-2026-11-10/8abc….vec` `fe8c6cc3…dd7617` |
| `locomo` | LoCoMo-10 (CC BY-NC 4.0) as raw turns: `c3c5-2026-11-08/locomo.jsonl` `6733e0e3…dc7b`, written by `memory-bench/harness/derivative_keys.py` from `locomo10.json` `79fa87e9…98ff4` (C3/C5 record) | all 1,535 (categories 1-4 with resolvable evidence) | yes | `c3c5-2026-11-08/locomo/8abc….vec` `c09c672f…3f3432` |
| `hotpotqa` | HotpotQA, HippoRAG distribution `3ad9c0bc…cba6d` | first 200 | no | `q184-2026-11-05/gemma-300m/none/hotpotqa/8abc….vec` `ea12a1c4…5e9d2a` |
| `2wiki` | 2WikiMultihopQA, HippoRAG distribution `895cba29…1cac4` | first 200 | no | `q226-2026-12-03/gemma-300m/none/2wikimultihop/8abc….vec` `6b90161d…97d98` |

LongMemEval-S is one decision dataset scored as two shards (`lme-a` + `lme-b`, n = 479); each
query's row is merged exactly. The unit is one turn; relevance is LongMemEval's per-turn
`has_answer` (not its official session metric). LoCoMo's unit is one turn (`Speaker said, "text"`),
dated by its session plus its index in seconds; relevance is the question's evidence turns; every
question is asked one day after the conversation's last session. Both carry dated memories whose
ages differ by days to months, so recency acts on them. The embedder is the server's default tier
(`gemma`, `MemoryServerConfig.GEMMA`), local; every vector comes from a committed earlier record's
cache, and every run must embed zero texts (G1).

k = 2, 5 and 10, each its own run (the issue's small limits and the default page). 3 timed shards
x 3 k x 8 arms = 72 runs; controls `hotpotqa`, `2wiki` at k = 10 under `L0`, `L9`, `L27`,
`pre719` = 8 runs; one replicate (`lme-a-k10-L9-rep`). 81 runs, by `run.sh arms`.

### Metrics

Per query, from `DatasetSweep`'s per-query file: **recall@k** = relevant returned / relevant, and
**MRR@k** = 1 / rank of the first relevant returned, 0 if none. Means over scored queries. nDCG is
not computed (the per-query file records the returned ids and the found count, not which returned
ids are relevant). **Paging consistency**: for each query, whether the k=2 result is the first two
of the k=5 result, and the k=5 result the first five of the k=10 result; and the records page 1
(limit 5) and page 2 (offset 5, limit 5, i.e. places 6-10 of the k=10 run, as the server fetches
`offset + limit`) have in common. **Cost** is not measured; the per-retriever fetch depth and the
hits hydrated per recall are given from the source formula above.

### Noise

The pipeline has no randomness: exact indexes, cached vectors, placement ties broken by id. There
are no seeds to vary; G7 re-runs one arm and requires byte-identical output. What remains is
question sampling. Per dataset and cell, a difference between an arm and `L9` is **beyond noise**
when its magnitude exceeds both 2/n (two questions' worth, as #226) and 1.96 x the standard error of
the paired per-query difference.

### Gates (in `summarize.py`), before anything is interpreted

- **G1** every run scored the expected queries (119 / 360 / 1,535 / 200 / 200), timed counts as the
  table says, 0 texts to embed, the cache's sha256 as above before and after, an OK banner.
- **G2** every log's `Recency lookahead:` line names its arm (`9 (default)` for `L9`, the variant
  texts for `m719` and `pre719`).
- **G3** under every `L` arm, every configuration and query: k=2 is a prefix of k=5, k=5 of k=10.
- **G4** under `L0`: `hybrid` equals `hybrid-recency-off` and `semantic-only` equals
  `semantic-only-recency-off`, query by query, in order.
- **G5** the `*-recency-off` rows are identical across the six `L` arms.
- **G6** on `hotpotqa` and `2wiki`, `L0`, `L9` and `L27` return identical lists (no timestamps:
  recency is constant within a query).
- **G7** `lme-a-k10-L9-rep` is byte-identical to `lme-a-k10-L9`.

A failed gate stops interpretation; the failure is reported exactly and nothing is recommended.

### Decision rule

Decision datasets: LongMemEval-S (n = 479) and LoCoMo (n = 1,535). Decision configuration:
`hybrid`. Primary cells: recall@10 and MRR@10 (k = 10). Decision cells: recall@k and MRR@k at
k = 2, 5, 10.

- An arm X in {L0, L3, L4, L19, L27} **beats** `L9` on a dataset when X - L9 is positive beyond noise
  in at least one primary cell, and **loses** on it when L9 - X is positive beyond noise in any
  decision cell.
- X **qualifies** when it beats `L9` on both decision datasets and loses on neither (the issue's
  "more than one dataset").
- **None qualifies**: 9 stays. That is "no lookahead in the set beat 9 beyond noise on both
  datasets", not a proof that 9 is optimal.
- **One qualifies**: it is recommended to the owner, who decides; this record does not change the
  constant. **Several**: the largest mean hybrid MRR@10 gain over the two datasets; within the larger
  of the two datasets' bars of each other, the smaller lookahead (less depth, less reach).
- `L0` is recency off by construction (G4). If `L0` qualifies, the finding is about the recency
  blend, not the lookahead, and goes to the owner as such.
- `pre719` against `L9` with the same bars: if `pre719` beats `L9` on both datasets in a primary
  cell, it is recorded as a trade between paging consistency (G3 holds for `L9`; `pre719`'s
  consistency is reported) and quality, for the owner. `hybrid-recency-off` against `L9` is reported
  the same way.
- `semantic-only` is reported, not decided on.

### Kill criteria

- An arm that throws, exits non-zero or writes no per-query file is FAILED; its exact error is
  reported and it is not re-run with different settings.
- A gate failure stops interpretation.
- Laptop only, no spend: no hosted model, no API key, no box. Stop at 12 hours of run time and
  report the arms not run.

### What this cannot say

- **HotpotQA and 2WikiMultihopQA carry no timestamps.** Every document is equally old, recency is a
  constant, and every lookahead returns the same lists (G6). They are controls: a flat line there is
  no data, not no effect.
- **Answer accuracy.** No reader and no judge run (the issue asks for it; it needs generation, and
  this record is local retrieval only). Retrieval metrics only.
- **Cost as measured.** Depth and hydration counts are the source formula, not counted.
- **Non-default stages and routes**: the reranker, diversity, adaptive and additive fusion, other
  recency weights than 0.80, importance, secured recall (unreadable or capped hits), and the server's
  default `index=vectors` engine (the bench uses exact indexes; approximate search at scale is the
  remainder #719 lists). Paging is measured on `MemoryStore.recall`, not through HTTP.
- **One embedder** (gemma-300m) and these questions. LongMemEval's turn-level relevance is not its
  official metric and must not be compared with published LongMemEval numbers.
- Whether recency is wanted on these datasets at all is a different question (the recency weight,
  #226's neighbourhood); the recency-off configurations are a reference, not an arm of this decision.

### Seen before this protocol was frozen

Two planning runs, kept in `attempts/` and used for nothing below: (1) `lme-a` at k = 10 on
`origin/main` `8cee7006` with groups `retrievers recency` (2 min 30 s; it printed recall and MRR for
those configurations, including recency off and recency at 0.80); (2) the first 150 LoCoMo
questions at k = 10 with group `retrievers` on this branch's first commit, to time the loader
(20 s). Both were run to size the matrix. The arms, metrics, bars and rule above are the issue's and
the brief's, written before any lookahead arm ran.

## Log

- 2026-12-30: protocol, runner and summarizer committed before any arm ran.
- 2026-12-30T22:03Z: the first start of `run.sh arms` was stopped about a minute in, during
  `lme-a-k2-L9`'s startup and before it printed a result, because its log line recorded the
  machine's host name; the runner now writes `host=laptop` (or `$BENCH_HOST`). The partial log was
  deleted. No other change.
- 2026-12-30T22:25Z, **amendment after data, gate G5.** A sanity read of the first eight logs
  (`lme-a`, k = 2) showed `hybrid-recency-off` differing between `L0` and `L9` on 12 of 119 queries
  (`L3` equal to `L9`), so G5 as frozen will fail. Cause, from source: `fuseByPlace`
  (`ReciprocalRankFusion.java:117-171`) gives fused place n the RRF score summed over the first
  `n x perPlace` entries of each ranking, so a later place can carry a higher score than an earlier
  one; `placeByLookahead` then picks the highest-scored hit within the lookahead even with recency off
  (`scoreOf` reduces to the normalised fused score). On hybrid, the lookahead therefore re-sorts fused
  places by fused score whether or not recency is on; with `L = 0` it keeps fused place order. The
  README's premise that the lookahead touches only the recency blend was wrong for hybrid; it holds
  for a single channel, whose scores fall with position. Change, made before any decision number was
  computed: the frozen G5 is still evaluated and its outcome printed as a failure of the frozen
  protocol; interpretation is gated instead on **G5a**, the same check on
  `semantic-only-recency-off` only, and `hybrid-recency-off` is reported per arm as data. The arms,
  metrics, bars and decision rule are unchanged. Whether the frozen-protocol failure invalidates the
  record is for the reader; both outcomes are printed.
- 2026-12-31T04:49Z: all 72 timed runs OK. The first control, `hotpotqa-k10-L9`, FAILED (rc 1):
  `java.lang.IllegalArgumentException: a memory id may not contain ',' (at 11): it separates the ids
  a record link names` (`MemoryStore.refuseSeparator`, from `requireMintableId`). HotpotQA's document
  ids are article titles, some with commas, and #696 (`b0fec970`, after #226) refuses a comma in a new
  record id, so `DatasetSweep` cannot load HotpotQA on this branch or on `origin/main`; `pre719` and
  `m719` predate #696. The runner stopped at the failure, as written. **Amendment:** the runner now
  treats a failed run as final (never re-run) and attempts every remaining run once
  (`2wiki` controls, the other `hotpotqa` controls, the replicate). The harness defect is reported,
  not fixed here. Runs before 2026-12-30T22:25Z record build commit `158a6d70`, later ones
  `a68f5069`; the two differ only in this README and `summarize.py`.
- 2026-12-31T04:52Z: the remaining runs, once each. The other five `hotpotqa`/`2wiki` controls on
  this branch FAILED the same way (#696's comma refusal). `hotpotqa-k10-pre719` and
  `2wiki-k10-pre719` FAILED for a runner defect: the variant checkouts resolve
  `memory.bench.referenceRepos` against their own location, and `run.sh` does not pass it, so the
  HippoRAG files were not found (`rc=97`, no per-query file). Not re-run. The first `m719` run
  fetched LongMemEval-S from its pinned URL into the variant's default cache for the same reason;
  `DatasetSource` verified its sha256 (`d6f21ea9…`), so every arm read the same bytes.
  `lme-a-k10-L9-rep` OK. Two raw logs had the scratch path's parent written out in a
  `DatasetSource` error message; it was replaced by `<scratch-parent>` (no other byte changed).
  `summarize.py` was changed to report failed control runs instead of stopping on their missing
  per-query files; `results.md` is its output from `raw/` only.

## Outcome (from results.md)

> **Superseded** by "Outcome as frozen, with the controls" below (2026-12-31), and its hybrid
> attribution is wrong; see the log entry of 2026-12-31 (review of #838). Kept unedited as written.

**As frozen, the record is not interpreted**: all eight untimed control runs FAILED (G1) and the
frozen G5 fails on hybrid (see the amendment above). Gated on the timed runs only (G1-G4, G5a, G7
pass over 72 runs plus the replicate), the decision rule says **keep 9**: no lookahead beats `L9`
beyond noise in a primary cell on both datasets. LongMemEval-S (n = 479) cannot separate any arm
from `L9` on hybrid; `L19` and `L27` return exactly `L9`'s lists there, and `L3`/`L4` move two
queries. LoCoMo (n = 1,535) does separate them, in one direction:

- hybrid recall@10: `L0` +0.0165, `L3` +0.0080, `L4` +0.0060 (beyond noise), `L19` -0.0013,
  `L27` -0.0087 (beyond noise, a loss); MRR@10 moves by at most +0.0016.
- semantic-only (reported, not decided on) is monotone and large: MRR@10 `L0` +0.0716, `L3`
  +0.0321, `L4` +0.0255, `L19` -0.0245, `L27` -0.0339, all beyond noise.

Since `L0` is recency off on that route (G4), this reads as the recency blend at 0.80 costing
retrieval on LoCoMo, where questions ask about any session and are asked after the last one, and
the lookahead bounding how much it can cost. It is a question about the recency weight, not about
9, and is for the owner (the decision rule did not qualify any arm: one dataset is not two).

`pre719` against `L9`: LoCoMo hybrid recall@10 +0.0165 and MRR@10 +0.0084 (beyond noise), nothing
beyond noise on LongMemEval-S. Paging: under `pre719`, page 1 and page 2 (limit 5) shared a record
on 114 of 479 LongMemEval-S queries and 819 of 1,535 LoCoMo queries; under every #719 arm, 0. That
is the trade #723 names, measured on one dataset's quality side only. `m719` equals `L9` on every
list (no drift from the 250 later commits on this route).

Not measured here: answer accuracy, cost as counted, the controls (failed), and everything listed
under "What this cannot say".
- 2026-12-31, **owner decision** (relayed by the coordinator): fix the HotpotQA/2Wiki loading in its
  own PR (#841: titles map to comma-free, reversible, collision-free record ids, gold mapped
  alike), re-run the frozen controls on top of it with the protocol unchanged, fix the variant's
  reference-repo path in the runner, and read #723 as frozen with the controls included, G5
  reported as failed; keep 9 meanwhile; keep the `memory.bench.recencyLookahead` property.
  Done here: #841 merged into this branch; `run.sh` now passes `memory.bench.referenceRepos` and
  `memory.bench.datasetCache` to every build (both equal this checkout's defaults, so the timed
  runs are unaffected); the eight failed control logs moved, unedited, to
  `attempts/failed-controls-2026-12-31/`; the controls re-run once each. The `pre719` variant patch
  is unchanged: that commit predates #696, so it loads comma titles as they are. Its per-query
  `returned` column is then split at the comma inside those ids, which no gate reads (G6 compares
  `L0`, `L9`, `L27`), and its recall and MRR are computed by the sweep before any split.
  `summarize.py` prints the frozen reading when every control completes.
- 2026-12-31T05:49Z: the eight controls re-ran OK at `e49c36f8` (this branch with #841 and the
  `origin/main` it was based on merged in; no change to `MemoryStore` placement since the timed
  runs). `summarize.py`'s decision block now prints what the rule would give, labelled reference
  only, when a gate fails.

## Outcome as frozen, with the controls (2026-12-31, from results.md)

**As frozen, the record is not interpreted: G5 and G6 fail; every other gate passes over all 81
runs** (G1-G4, G5a, G7). Both failures have one cause, the wrong premise recorded at 22:25Z: on
hybrid, `placeByLookahead` re-sorts fused places by fused score inside the lookahead, so the lookahead
changes the order with recency off and on data with no timestamps. G6 on the controls: `L0` differs
from `L9` on hybrid for 7 of 200 HotpotQA and 18 of 200 2Wiki questions (the recency-off rows the
same); `L27` equals `L9` on every list; semantic-only is identical across all three arms. On these
sets recall@10 is 1.000 in every arm (ten candidates per question), and hybrid MRR@10 moves by at most
0.006 (HotpotQA `L0` 0.9291 against `L9` 0.9350; 2Wiki `L0` 0.9482 against 0.9457).

The decision rule is therefore not applied as frozen. Computed for reference only, it gives the
reading above: no lookahead qualifies. 9 stays by the owner's decision of 2026-12-31, not by this
record. The LoCoMo recency-weight finding is filed as #842.
- 2026-12-31, **correction (review of #838)**:
  - **G5 amendment timing.** The amendment's log entry above says it was "made before any decision
    number was computed" and is stamped 22:25Z. That is inaccurate. The amendment was committed at
    2026-12-30T22:20:56Z (`a68f5069`), after all eight `lme-a` k=2 runs had finished (22:05:03Z to
    22:18:35Z) and printed their hybrid and semantic recall and MRR, which the sanity read looked
    at. No decision table had been computed, but decision-route numbers had been seen.
  - **Frozen G5 is a gate failure.** `summarize.py` now counts the frozen G5 among the gate
    failures; it had been printed as non-gating.
  - **The earlier "Outcome" section is superseded,** including its sentence "Since `L0` is recency
    off on that route (G4), this reads as the recency blend at 0.80 costing retrieval on LoCoMo".
    That holds only for semantic-only. On hybrid, `L0` differs from `L9` in two ways: no recency
    reach, and no re-sort of fused places by fused score (the G5 finding, #844). So the hybrid `L0`
    and `L3`/`L4` gains cannot be attributed to the recency blend alone.
  - **Hybrid fetch-depth test.** `RecencyLookaheadPropertyTest` gains a hybrid fetch-depth test
    (review of #838); this record's data is unchanged.
