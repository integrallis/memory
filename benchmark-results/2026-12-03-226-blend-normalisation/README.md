# #226: which relevance scale feeds the recency/importance blend

**Question.** The recency and importance blends weigh a relevance score against values in [0, 1].
Before PR #377 they received the retriever's raw score: a cosine on semantic recall, a
reciprocal-rank-fusion score on hybrid, BM25 on lexical. #377 divided it by the candidate maximum.
Which of three scales should be the default: (1) `raw`, the behaviour before #377; (2) `max`, #377,
the current default; (3) `rank`, the candidate's position mapped to [0, 1]? Retrieval only.

Sources: integrallis/memory#226 (the defect, the options), its 2026-12-02 audit comment, and the owner
decision of 2026-12-03 on that issue (budget and protocol). This README states that protocol in full
and is committed before any run.

## Written before the run

### The arms, from source

The selector is `RetrievalSettings.blendNormalisation` (`BlendNormalisation`, this branch), applied in
`MemoryStore.normalizeRelevance` over the candidates that pass the validity filters of one recall.
The benchmark sets it on every configuration with `-Dmemory.bench.blendNormalisation=raw|max|rank`;
each settings line then ends in `blend=raw` or `blend=rank`, and `max` prints as before.

| arm | relevance fed to the blend | origin |
|---|---|---|
| `raw` | the retriever's score | before #377 |
| `max` | score / highest candidate score (when positive) | #377, origin/main `MemoryStore.java:5373-5396`; the default |
| `rank` | 1 − (candidates scoring strictly higher) / (n − 1); 1 when n = 1 | new |

`BlendScaleTest.eachNormalisationProducesItsDocumentedOrder` and
`eachNormalisationMapsRrfAndBm25ScoresAsDocumented` pin each mode's behaviour; with `max` the code
path is the #377 one rewritten without a second document lookup, and `DatasetSweepBlendNormalisationTest`
shows the arm changes what the sweep scores.

### What the route makes impossible, read from source before any data

- **Recall cannot move.** `MemoryStore` hydrates and blends only the first `wanted` fused hits,
  `wanted = k` without a reranker (origin/main `MemoryStore.java:5589`, `:5613`, window cut at
  `:5338`). The blend reorders the fused top k; it never changes which k are returned. recall@5 and
  recall@10 are therefore identical across arms by construction, and **MRR@5 and MRR@10 are the only
  metrics that can differ**. A recall difference is a defect (gate 3).
- **HotpotQA and 2WikiMultihopQA carry no event times.** Every document gets the same timestamp
  (`EvalSet.Query.timeOf`), so recency is a constant within a query, importance weight is 0 by
  default, and all three normalisations preserve the score order. Their rankings must be identical
  across arms (gate 4). They are run because the owner's protocol names them, as a check that the
  knob changes nothing where it has nothing to act on. A flat line there is **no data, not no effect**.

### Protocol (the owner's, 2026-12-03)

- Three arms above; recency at the default weight 0.80 on relevance; diversity off; importance 0;
  no reranker; brute-force exact search; each query scored in its own store.
- Group `retrievers`: `hybrid` and `semantic-only` are the decision modes. `lexical-only` is
  recorded and reported, and is not part of the decision.
- Embedder gemma-300m (`org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1`),
  no prefixes.
- Datasets:
  - LongMemEval-S cleaned (sha256 `d6f21ea9…c3a442`, pinned in `DatasetSource`), questions 0–124 in
    one run (offset 0, limit 125); 119 scored (6 have no flagged answering turn). Vectors: the W0.1
    gemma-300m merge (`gemma-300m-box-a-final.vec` + `gemma-300m-shard-b2.vec`, merged as recorded in
    `2026-11-05-embedder-quality-184`), at
    `memory-datasets/embeddings/q184-2026-11-05/gemma-300m/none/longmemeval/8abc2805873cd76c6771768874f08411.vec`,
    sha256 `6341ebe30d712cf2e97bd94015ea5bae9ed6621fef5fa204d3f210a6e6b90f72`.
  - HotpotQA, HippoRAG distribution (sha256 `3ad9c0bc…cba6d`), first 200 questions. Vectors: S3 A1's
    cache, `…/q184-2026-11-05/gemma-300m/none/hotpotqa/8abc2805873cd76c6771768874f08411.vec`, sha256
    `ea12a1c4a1853f759a4c2aaf9bc23c51619d8aace187628b0af5bcd6155e9d2a`.
  - 2WikiMultihopQA, HippoRAG distribution (sha256 `895cba29…1cac4`), first 200 questions. No cached
    gemma-300m vectors exist; the first arm (`2wikimultihop-k5-max`) embeds into an empty cache on
    the box and every later arm reads that same file (sha256 recorded in
    `raw/2wikimultihop-cache.sha256` and checked before each arm). The file is copied back to
    `memory-datasets/embeddings/q226-2026-12-03/gemma-300m/none/2wikimultihop/`.
- k = 5 and k = 10, each its own run: recall@5 and MRR@5 from k=5, recall@10 and MRR@10 from k=10.
  MRR here is the reciprocal rank of the first relevant document within the returned k, 0 if none.
- Runs: 3 datasets × 2 k × 3 arms = 18, by `run-226.sh arms`; `run-226.sh score` refuses until all
  18 logs carry an OK banner, then `summarize.py > results.md` derives every number from `raw/`.

### Gates, before anything is interpreted (in `summarize.py`)

1. Every run scored the expected number of queries (119 / 200 / 200) at its k; LongMemEval-S reports
   every query timed, the other two none.
2. LongMemEval-S and HotpotQA embedded zero texts and their caches match the sha256 above before and
   after each run; every 2WikiMultihopQA arm after the first embedded zero texts and read the
   recorded file.
3. For every dataset, k, configuration and query, the returned set (and found count) is identical
   across the three arms.
4. On HotpotQA and 2WikiMultihopQA the returned order is identical across arms.
5. Every settings line of a `raw` or `rank` run names its arm (`blend=raw` / `blend=rank`) and no
   `max` line carries `blend=`: the knob reached each configuration, so no arm is the default under
   another name.

If any gate fails, the run is not interpreted, the failure is reported exactly, and no default is
recommended from it.

### Noise bar

Two questions' worth: 2/n, i.e. 0.0168 on LongMemEval-S (n = 119) and 0.0100 on HotpotQA and
2WikiMultihopQA (n = 200), on every metric. A difference at or below the bar is "no difference at
this n".

### Decision rule

Decision cells: {hybrid, semantic-only} × {recall@5, MRR@5, recall@10, MRR@10}.

- An alternative arm X (`raw` or `rank`) **qualifies** when, against `max`,
  - on LongMemEval-S (the only dataset where recency can act) X is better by more than the bar in
    at least one decision cell, **and**
  - X is worse by more than that dataset's bar in no decision cell on any of the three datasets.
- **Neither qualifies** (no difference beyond the bar, or a loss, or mixed): `max` stays the default.
  When nothing differs beyond the bar, the record says so plainly: `max` is kept as the most
  predictable option (the shipped behaviour, relevance on [0, 1] on every route), and this is "no
  difference at this n", not evidence of equivalence.
- **Exactly one qualifies**: it becomes the default.
- **Both qualify**: the one with the higher LongMemEval-S hybrid MRR@10 (hybrid is the server's
  default route); if they are within the bar of each other there, `rank`, whose blend weight means
  the same thing on every route by construction.
- The arm chosen becomes the default in a follow-up change, and the losing modes are deleted with
  their allowlist entries (`tools/reachability/allowlist.txt`, #226 section). This record does not
  change the default.

### Kill criteria

- An arm that throws, exits non-zero, or writes no per-query file is FAILED (the runner refuses its
  OK banner) and is reported with its exact error; it is not rerun with different settings.
- A gate failure stops interpretation (above).
- Budget: box age is checked between arms; if the box would pass 10 hours (EUR 2.45 at the quoted
  rate, leaving margin under the EUR 3 cap) the run stops, evidence is pulled, the box is deleted and
  the missing arms are reported as not run. A local watchdog deletes the box at its `delete-by`
  label regardless.

### What this cannot say

- Code findings that bound the measurement (read from source before the run, see "What the route
  makes impossible"):
  - since #377, hybrid recall with an empty lexical leg fuses nothing: one ranking passes through
    unfused, so on such queries hybrid relevance is the cosine, not an RRF score;
  - the blend applies only to the fused top k, so recall@k cannot move on that route and only MRR
    can.
- Anything about recall: the route only reorders the top k (above).
- Recency on HotpotQA and 2WikiMultihopQA: no event times, so no data.
- Other recency weights than 0.80, the importance blend (weight 0 by default), lexical-only as a
  decision mode, diversity, a reranker, or the server's object-store index route (the bench uses
  `BruteForceVectorIndex`).
- Judged answer accuracy (no reader, no judge), latency or throughput (timing is not a claim here;
  the box's shared vCPUs make wall times planning notes only).
- Anything beyond one embedder and these 119 + 200 + 200 questions.

## Control record

```text
Experiment:                    #226 blend normalisation (retrieval only; 18 runs)
Provider / region / exact plan: Hetzner Cloud, hel1, cpx62 (16 shared vCPU, 32 GB), ubuntu-24.04, one box
Expected hourly and minimum charge: 0.2083/h as printed by `hcloud server-type describe cpx62` (hel1),
                               billed per started hour; expected wall time under 2 h
Maximum authorized spend:      EUR 3 (owner, 2026-12-03); stop at 10 h of box age
Correctness gate:              gates 1-5 above
Performance gate:              none; no timing claim
Local evidence destination:    this directory (raw/, summarize.py -> results.md); VPS log at
                               memory-research/research/226-blend-normalisation-2026-12-03-vps-log.md
Secrets:                       none on the box (no hosted model, no API key)
```

- Box routine: inventory audit, the VPS log written before creating, firewall TCP/22 from the
  operator /32 only, `delete-by` label, rsync of the worktree without .git/build/.gradle/.env/results
  plus only the dataset and vector files named above, identity-guarded delete, re-audit.
- Libraries: as pinned in `gradle.properties` on this branch. JDK: Temurin 25 on the box.

## Log

- 2026-12-03: protocol, runner, summarizer and the `blendNormalisation` knob committed before any run.
- 2026-12-03T22:33:58Z box created (server 178895725, cpx62 hel1); 22:40Z `run-226.sh arms` started on commit
  a3826307. The first arm embedded 2WikiMultihopQA's 1,666 texts in about 85 min (embedder threads
  oversubscribed the 16 shared vCPU; a cost, not a result); the other 17 arms read cached vectors.
- 2026-12-04T00:08:11Z all 18 arms OK. raw/ copied back (`raw/arms.out` is the runner's console),
  `summarize.py > results.md` run from raw only. Gates 1-5 pass.
- 2026-12-04T00:08:57Z box deleted, firewall deleted, re-audit clean. Box lifetime 1 h 35 min:
  2 billed hours x 0.2083 = EUR 0.42 (plus the IPv4 for the same hours). VPS log:
  memory-research/research/226-blend-normalisation-2026-12-03-vps-log.md.

## Outcome (from results.md, decided by the rule above)

No arm differs from `max` beyond the noise bar in any decision cell. The largest LongMemEval-S
movement is semantic-only: `rank` +0.0126 MRR@5 and +0.0115 MRR@10, `raw` -0.0126 and -0.0113,
both under the 0.0168 bar. On hybrid, the server's default route, `rank` moves MRR@10 by +0.0038
and `raw` by -0.0056. Recall is identical across arms by construction (gate 3), and HotpotQA and
2WikiMultihopQA are identical across arms (gate 4, no event times: no data). Per the rule, `max`
stays the default as the most predictable option; this is no difference at n = 119, not
equivalence. The follow-up the rule names: delete `RAW` and `RANK` with their allowlist entries.

## After the decision: the knob is removed (2026-12-04)

The three-arm knob (`RetrievalSettings.blendNormalisation`, `BlendNormalisation`,
`-Dmemory.bench.blendNormalisation`) lives at commit **a3826307** (protocol) and **649168db** (with
these results), kept reachable by the tag `record-226-blend-normalisation-arms` (the branch was
squashed onto main, so neither commit is on main's history); `run-226.sh` reproduces the record
from either (`git checkout record-226-blend-normalisation-arms`). Per the decision, the PR that
carries this record then removes `RAW`, `RANK`, the knob, the bench property and their allowlist
entries; `max` (#377) is the only behaviour, and `BlendScaleTest` keeps its documented `max`
orders. `run-226.sh` and `summarize.py` therefore do not run on later commits.
