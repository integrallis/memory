# #842: the recency weight on three timed datasets

**Question.** Recall blends relevance with recency: `score = w x relevance + (1 - w) x recency`,
where `w` is `RetrievalSettings.semanticWeight`, default 0.80 (`RecencyModel.blend`, 30-day
freshness and 7-day novelty half-lives, equal weight). #723's record
(`benchmark-results/2026-12-30-723-recency-lookahead`) found on LoCoMo that semantic recall with
recency off scored MRR@10 +0.072 above the default (#842), while LongMemEval-S could not separate
them. Is 0.80 the right default, on more than one published timed dataset? Retrieval only.

Sources: integrallis/memory#842 and the owner's approval of 2026-12-31 (weights, datasets, routes,
lookahead fixed, local models, rule and kill criterion before data). This README is the protocol,
committed before any arm runs; the log at the end is appended to, never edited.

## Written before the run

### The weight, from source

`RecencyModel.blend(similarity, recency, semanticWeight) = semanticWeight x similarity + (1 -
semanticWeight) x recency` (`memory-api/.../recency/RecencyModel.java:65-68`), applied in
`MemoryStore.scoreOf` to relevance normalised over the hits reached at each place
(`placeByLookahead`). `w = 1` makes the blend relevance alone; `withoutRecency()` skips it.

**Which number the owner's weights name.** The owner listed "recency weight 0, 0.2, 0.4, 0.6 and
0.8 (the default)". The default 0.8 is `semanticWeight`, the weight on relevance, so the arms are
`semanticWeight` = 0, 0.2, 0.4, 0.6, 0.8, and recency off (the #842 comparison) is added. Read the
other way (0.8 as the weight on recency), the same six arms cover it: recency weight 0 = off, 0.2 =
`w` 0.8, 0.4 = 0.6, 0.6 = 0.4, 0.8 = 0.2. So every arm of either reading runs.

### Arms and configurations

`DatasetSweep` group `recency-weight` (`Ablations.recencyWeight`): for each of `hybrid` (the server's
default route) and `semantic-only`, `-w0.0`, `-w0.2`, `-w0.4`, `-w0.6`, `-w0.8` (the default) and
`-off`: twelve configurations per run. Everything else is `RetrievalSettings.defaults()`:
importance 0, diversity off, floor 0, no reranker, exact indexes (`BruteForceVectorIndex`,
`Bm25TextIndex`), each question in its own store. The recency lookahead is the shipped constant 9
(`memory.bench.recencyLookahead` unset; the banner must read `9 (default)`). On hybrid the lookahead
also re-sorts fused places by fused score within it, whatever the weight (#844); all arms share that.

### Data (three published timed sets; local only)

| key | dataset | questions | vectors (gemma-300m, no prefixes) |
|---|---|---|---|
| `lme-a`, `lme-b` | LongMemEval-S cleaned (MIT), `longmemeval-s.json` `d6f21ea9…c3a442`; questions 0-124 and 125-499, scored as one dataset | 119 + 360 = 479 | `q184-…/longmemeval/8abc….vec` `6341ebe3…`; `longmemeval-full-2026-11-10/8abc….vec` `fe8c6cc3…` |
| `locomo` | LoCoMo-10 (CC BY-NC 4.0) raw turns, `c3c5-2026-11-08/locomo.jsonl` `6733e0e3…dc7b` | 1,535 | `c3c5-2026-11-08/locomo/8abc….vec` `c09c672f…` |
| `beam` | BEAM 100K (CC BY-SA 4.0), `Mohammadta/BEAM` @ `3205395e`, `data/100K-00000-of-00001.parquet` `c0519be2…78ace`, as raw messages: `beam-100k-turns.jsonl` `2dedcb7e…2a0a`, written by `memory-bench/harness/beam_turns.py` | 355 | none cached: the first `beam` run embeds into an empty cache, its sha256 is recorded, and every later `beam` run must read that file and embed nothing |

**Why BEAM is the third set.** It is published, licensed for this use, pinned (W1.11's
`beam_protocol.json` names the revision), and already on this machine. It is independent of the
other two: different authors, a different generator, and different conversation topics (coding,
planning and the like, not personal chit-chat or assistant sessions). It is timed: each session
carries a time anchor, and a conversation spans 26 to 370 days (checked on the derived file). It has
turn-level gold: every non-abstention probing question names its evidence messages in
`source_chat_ids`, and 355 of 400 resolve. Its question types include `knowledge_update` (an
original and an updated statement) and `temporal_reasoning`, where recency's direction matters.

Rejected after reading them:
- MemoryBank (dated, but its probing questions carry no evidence labels; labelling them ourselves
  would score our own assumptions);
- MemoryAgentBench FactConsolidation (ordered statements, but no times and no per-question
  evidence);
- LongMemEval-M (the same 500 questions as -S, so not an independent dataset);
- HotpotQA, 2WikiMultihopQA and MuSiQue (untimed).

Caveats: BEAM's conversations are LLM-generated, and its anchors are per session (the turn order
within a session comes from the index-seconds convention). Its messages are long; the sweep reports
how many it shortened to the embedder's window.

BEAM unit, from `beam_turns.py`:
- one message, `role: content`, id `m<id>`;
- dated by its session's anchor carried forward within the session (`run_beam.py`'s `turns_of`),
  plus its index in seconds;
- gold: every id in `source_chat_ids`, a list or a dict of lists flattened; for `knowledge_update`
  that is both the original and the updated message;
- abstention questions are skipped, and so are questions with no resolvable gold (5);
- every question is asked one day after the last anchor.

The derivation is deterministic: two runs gave the same sha256.

k = 2, 5 and 10, each its own run. Runs: 4 shards x 3 k = 12, plus the replicate `lme-a-k10-rep`, by
`run.sh arms`. The embedder is gemma-300m, the server's default tier, run locally; there is no
hosted call and no box.

### Metrics and noise

Per query, from the per-query file: recall@k and MRR@k (the first relevant returned; 0 if none).
Means over scored queries. The pipeline is deterministic (gate G5); the noise is question sampling.
A difference against `-w0.8` on the same route is **beyond noise** when it exceeds both 2/n and 1.96
x the paired standard error, as #723.

Reported, not decided on: BEAM per question type (the type is in the query id), in particular
`knowledge_update` and `temporal_reasoning`; LongMemEval-S and LoCoMo overall only.

### Gates (in `summarize.py`), before anything is interpreted

- **G1** Every run:
  - scored the expected queries (119 / 360 / 1,535 / 355) in every configuration;
  - all its queries carry timestamps;
  - shows the cache sha256 above (BEAM: the recorded one) before and after;
  - embedded 0 texts (BEAM's first run excepted);
  - ends with an OK banner.
- **G2** Every log's lookahead line is `9 (default)`, and every configuration's settings line names
  its weight (`recency=w=0.XX`, or `recency=off`) and its route.
- **G3** In every configuration, k=2 is a prefix of k=5, and k=5 of k=10 (#719's construction).
- **G4** The replicate is byte-identical.

A failed gate stops interpretation; the failure is reported exactly and nothing is recommended.
Also reported, not gating: whether `-w0.8` and `-off` reproduce #723's `L9` rows (`hybrid`,
`semantic-only`, and their recency-off rows) on LongMemEval-S and LoCoMo. This branch includes main's
later commits, so drift is possible and is shown if it occurs.

### Decision rule

Candidates: `w` = 0, 0.2, 0.4, 0.6, and recency off. Incumbent: 0.8. Decision route: `hybrid`.
Primary cells: recall@10 and MRR@10. Decision cells: recall@k and MRR@k at k = 2, 5, 10.

- A candidate **beats** 0.8 on a dataset when it is better beyond noise in at least one hybrid
  primary cell. It **loses** on a dataset when it is worse beyond noise in any hybrid decision cell,
  or in any semantic-only decision cell (semantic is a shipped mode under the same weight).
- A candidate **qualifies** when it beats 0.8 on at least two of the three datasets and loses on
  none.
- **None qualifies**: 0.80 stays. That is a null at these n, not proof that 0.80 is best.
- **One qualifies**: it is recommended as the default to the owner. The change is the owner's
  decision; this record does not make it.
- **Several qualify**: the one with the largest mean hybrid MRR@10 gain over the three datasets.
  Where several are within the largest of the three bars of each other, the one closest to 0.8
  (the smallest change) is chosen; `w0.6` and recency off are equally far from 0.8, and the tie
  goes to `w0.6`.
- If recency off qualifies, the recommendation is to ship recency off by default. That is also an
  owner decision.
- The semantic route alone (#842's observation) is reported per dataset with the same bars. A
  candidate that wins on semantic but does not qualify on hybrid is recorded as a semantic-only
  finding. It does not change the default, since the weight is one setting for both routes.

### Kill criteria

- A run that throws, exits non-zero or writes no per-query file is FAILED, reported with its exact
  error, and not re-run with different settings.
- A gate failure stops interpretation.
- Laptop only, no spend. Stop at 12 hours of run time and report the runs not made. The BEAM
  embedding is part of that budget.

### What this cannot say

- **Answer accuracy.** No reader and no judge run.
- **Other recency shapes.** The half-lives (30 and 7 days) and the freshness/novelty split are
  fixed. Importance (0), diversity, the reranker, other lookaheads (#723), the approximate
  `index=vectors` engine, and access-history effects are not varied (each question has a fresh
  store, so novelty is age-based).
- **Ordering inside a BEAM session** comes from index seconds, not from the data; anchors are per
  session.
- **One embedder** and these questions. LongMemEval's turn-level relevance is not its official
  metric.
- **Untimed data.** None is run: recency is constant there (the #723 controls showed it on the
  semantic route).

## Log

- 2026-12-31: protocol, the `recency-weight` group, the BEAM loader (`beam_turns.py`,
  `TurnHaystackEvalSet.beam`), runner and summarizer committed before any arm ran. Before freezing,
  only `beam_turns.py`'s counts and the BEAM age spread were looked at, with no retrieval run.
- 2026-12-31T08:42Z: `run.sh arms` started at `dfaabb27`, BEAM first. `beam-k2` began embedding
  BEAM's 6,077 distinct texts into an empty cache.
- 2026-12-31T11:41Z: the first batch (512 texts) took 179 minutes; the embedder's ETA for the rest
  was about 1,955 minutes. BEAM's messages are long (median 1,441 characters, the longest 348,864),
  and gemma-300m runs to 2,048 tokens per text; the laptop's load average was 130 to 350 from other
  work. The BEAM embedding could not finish within the 12-hour kill criterion (20:42Z).
- 2026-12-31T11:25Z-12:04Z: so the cached datasets would finish within the budget, they ran in a
  second checkout at `df768618`, which differs from `dfaabb27` only by `run.sh` gaining
  `RUN_DATASETS` (a subset of datasets; results do not depend on order), with
  `RUN_DATASETS="lme-a lme-b locomo"`.
- 2026-12-31T11:45Z: the BEAM runner was stopped, under the budget criterion, so the CPU went to
  the cached runs. Its log is `attempts/beam-k2-stopped.log` (no result was printed). The partial
  cache (512 vectors, sha256 `f362415cc619277406770a8e734e1a962f02167d2da462f31e43a8fa3d72c628`) is
  kept in scratch.
- The stop command also killed the second runner during `lme-b-k10`, before it printed a result or
  wrote its per-query file. That log is `attempts/lme-b-k10-interrupted.log`. The run was not a
  failure of the arm, and it was re-run once with identical settings.
- 2026-12-31T12:04Z: all nine cached runs and the replicate are OK (`raw/`).
- **BEAM not run.** An owner decision is pending (relayed to the coordinator): embed on a box,
  amend the BEAM unit before any BEAM data, or restate the rule for two datasets. Until then the
  record has no result and the decision rule is not applied.
- 2026-12-31, **amendment before any BEAM data (owner decision)**: BEAM's three runs move to a bench
  box under this same frozen protocol, with no change of unit. Nothing else changes: the arms, the
  configurations, `run.sh`, the metrics, gates and rule stay as written, and `-w0.8` is the default.
  - **Host:** one Hetzner ccx33 (8 dedicated vCPU, 32 GB), fsn1, ubuntu-24.04, Temurin/OpenJDK 25.
    It costs USD 0.2612 per hour (`hcloud server-type describe ccx33`).
  - **Budget:** stop and delete at 10 hours of box age (about USD 2.6). Runs not made by then are
    reported as not run.
  - **Code and inputs:** this branch's commit, rsynced without `.git`, `build` or `.gradle`, with
    `beam-100k-turns.jsonl` (sha256 `2dedcb7e…`). The box runs `run.sh arms` with
    `RUN_DATASETS=beam`.
  - **Reusing the laptop's partial cache** (512 vectors, sha256 `f362415c…`) is decided by one check
    on the box, before the first BEAM run:
    - the box embeds, into an empty scratch cache, the texts of BEAM's first question
      (`DatasetSweep`, `beam-turns`, limit 1, k = 2, group `recency-weight`; its per-query output is
      discarded and is not a result);
    - `EmbedJob compare` then checks its vectors against the laptop's partial cache on every common
      digest;
    - **byte-identical on all of them:** the BEAM runs start from the laptop's partial cache;
    - **any difference:** they start from an empty cache, so every BEAM vector is the box's.

    The check's output is committed under `attempts/`.
  - **Evidence:** the box's logs and per-query files come back into `raw/`. The box is deleted in
    the same command that pulls them.
- 2026-12-31T15:20:28Z-18:53Z, the bench box (README amendment above; VPS log
  `memory-research/research/842-recency-weight-2026-12-31-vps-log.md`):
  - **Cache-reuse check:** the box's 189 texts were byte-identical to the laptop's partial cache
    (`attempts/box-cache-reuse-check.log`), so the 512 laptop vectors were reused.
  - **BEAM runs:** `beam-k2` embedded the other 5,565 texts in about 3 h 10 min (2 shortened to the
    model's window). The final cache sha256 is
    `471121cd1e468d968fe049546746b51a78013078142f72ac8bb4fe23fd3f84ff`, and `beam-k5` and
    `beam-k10` read it with 0 texts to embed. All three runs are OK, `runs failed: 0`.
  - **Pull and delete:** `raw/beam-*` was pulled and the box was deleted in the same command: server
    184029141 and firewall 12548577 deleted at 18:53Z, and the re-audit shows neither. Box
    lifetime 3 h 33 min, 4 billed hours x USD 0.2612 = USD 1.04.
  - **Vectors not kept:** the full BEAM vector file stayed on the box and was not pulled, so the
    vectors are gone. `raw/` is enough to re-derive every number; a new BEAM run must re-embed.
  - **Commit field empty:** the run logs' `commit=` field is empty, because the box's copy had no
    `.git`. The tree was this branch at `042f379a8`.

## Outcome (from results.md, decided by the frozen rule)

Every gate passes (G1-G4; the drift check against #723's `L9` rows shows identical lists on every
shard and k). **Recency off qualifies; no weight does.**

| hybrid, Δ against 0.80 | recall@10 | MRR@10 |
|---|---:|---:|
| LongMemEval-S (n=479), off | +0.0047 | +0.0029 |
| LoCoMo (n=1,535), off | **+0.0165** | +0.0067 |
| BEAM 100K (n=355), off | **+0.0183** | **+0.0272** |
| LongMemEval-S, w 0.6 | **-0.0098** | -0.0048 |
| LoCoMo, w 0.6 | **-0.0155** | **-0.0201** |
| BEAM, w 0.6 | **-0.0186** | **-0.0385** |

Bold is beyond noise.

- **Recency off** beats 0.80 in a primary hybrid cell on LoCoMo and BEAM, and loses no hybrid or
  semantic decision cell on any of the three datasets.
- **Every weight below 0.80** loses beyond noise on all three datasets, and the loss grows as the
  weight falls.
- **Semantic route, MRR@10, off against 0.80:** LongMemEval-S +0.0098 (within noise), LoCoMo
  **+0.0716**, BEAM **+0.1409**.
- **BEAM by type** (reported, not decided on): recency off is better on `knowledge_update` too,
  with hybrid MRR@10 +0.0883 and semantic +0.2860. Its gold includes both the original and the
  updated message.

By the rule, **the recommendation is to ship recency off by default**. That is the owner's decision;
this record does not change `RetrievalSettings.defaults()`. Caveats, all from "What this cannot say":
- retrieval only, no answer accuracy;
- the half-lives are fixed;
- on hybrid every arm also carries the lookahead's fused-score re-sort (#844);
- one embedder;
- BEAM is LLM-generated.
- 2026-12-31, **corrections (review of #850)**; the numbers do not change:
  - **`lme-b-k10`.** The entry above saying the killed `lme-b-k10` stopped "before it printed a
    result" is wrong. `attempts/lme-b-k10-interrupted.log` printed 7 of the 12 configuration lines
    before it was killed, and they are byte-identical to the first 7 of the re-run's (`raw/lme-b-k10.log`).
    It wrote no per-query file.
  - **Start time.** The second checkout's runs started at 2026-12-31T11:23:42Z (`raw/lme-a-k2.log`),
    not 11:25Z.
  - **BEAM cache line.** `summarize.py` said BEAM's vectors were embedded "into an empty cache". They
    were not: `raw/beam-k2.log` shows `cache sha256 before: f362415c…` and 512 of 6,077 texts cached,
    the laptop's partial cache reused after the box's identity check. The sentence is corrected and
    `results.md` regenerated.
  - **Tie band.** `summarize.py`'s tie band compared `w0.8` with itself, so it was 0, not the largest
    of the three datasets' bars as the rule says. Fixed. It cannot change this outcome: one candidate
    qualified.
  - **Timestamp ties.** `beam_turns.py` caps the within-session index at 59 seconds, so 672 BEAM turns
    (in 39 groups) share a timestamp with an earlier turn of their session. This is now documented in
    the script. The derived file and its sha256 are unchanged.
  - **Error message.** `TurnHaystackEvalSet`'s read-error message named LoCoMo for every dataset; it
    now names the dataset.
