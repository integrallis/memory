# #134 S1 — local fact-extraction fidelity on FactConsolidation

**Question.** Which locally runnable ModelJars model extracts FactConsolidation's facts most
faithfully through the production extraction path? Is any good enough to make fact extraction
local by default?

**Written before the run.**
- *Metrics.* Every chunk carries its own ground truth: FactConsolidation contexts are numbered fact
  sentences.
  - **Recall:** whole sentences covered by some extracted fact whose subject and object both appear
    in the sentence.
  - **Precision:** extracted facts supported by one sentence containing both.
  - Matching is on normalised text: lower case, hyphens and underscores as spaces, punctuation
    dropped.
  - A sentence cut by a chunk edge is never scored.
- *Decision rule (issue #134).* The two best by recall among models with precision ≥ 0.9 go to S2.
  If no model reaches recall 0.8 at precision ≥ 0.9, S2 is skipped and the result goes to S4
  (ModelJars intake).
- *Kill criterion.* A candidate that fails to load, or fails more than 10% of its calls, is
  reported as failed, not dropped silently.
- *What this cannot say.* Whether better extraction raises the end-to-end conflict-resolution
  score: that is S2's question. Also whether the predicates are consistent across chunks, which
  decides supersession; the raw per-chunk output is kept for that analysis.

**Path measured.** `FactExtractionProbe` (memory-bench) runs the production `LocalFactExtractor`:
the same instruction and parser as the hosted `LlmFactExtractor`, and the server's predicate
resolver (canonical, discovered vocabulary). Each model is opened with
`ModelJars.openRuntime(<marker>)`, so it gets its qualified chat template. Decoding is greedy.
Output is capped at 2,048 tokens per chunk, and the extractor is offered no known predicates
(stateless per chunk).

**Data.** The `factconsolidation_*_32k` and `*_64k` contexts (single- and multi-hop share them) of
`ai-hyz/MemoryAgentBench` @ `7ea066982b140a19337e17e60d45d4076e042faf`, chunked by the harness's
own chunker (`harness/dump_cr_chunks.py`: 1,000 tokens, 100 overlap) into 36 + 73 = 109 chunks.
The dump's sha256 is `3acf2400b1545709b8ae8bca9a805d2781110f007605524972cd91277a3e574e`.

**Candidates** (all generation-qualified in the ModelJars catalog, markers on Maven Central):

| model | marker | qualified template |
|---|---|---|
| Qwen3 1.7B Q8_0 | `qwen.qwen3-1.7b-gguf.q8_0:3.0.0-q8_0.2` | chatml-no-think |
| Qwen3.5 2B Q4_K_M | `unsloth.qwen3.5-2b-gguf.q4_k_m:3.5.0-q4_k_m.2` | chatml |
| Granite 4.1 3B Q4_K_M | `ibm-granite.granite-4.1-3b-gguf.q4_k_m:4.1.0-q4_k_m.2` | granite-documents |
| SmolLM3 3B Q4_K_M | `ggml-org.smollm3-3b-gguf.q4_k_m:3.0.0-q4_k_m.2` | chatml-no-think |
| Qwen3.5 4B Q4_K_M | `unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2` | chatml-no-think |
| Gemma 3 4B Q4_K_M | `bartowski.google-gemma-3-4b-it-gguf.q4_k_m:3.0.0-q4_k_m.2` | gemma |
| Qwen3 8B Q4_K_M (upper reference) | `qwen.qwen3-8b-gguf.q4_k_m:3.0.0-q4_k_m.3` | chatml |

Phi-4 Mini is pinned in the catalog but not qualified, so `openRuntime` refuses it; it is not a
candidate.

**Machine.** Hetzner bench boxes, recorded per run with each control record. Wall time per chunk is
recorded for planning S2, not as a benchmark of the models.

**Run.**
`./gradlew :memory-bench:factExtractionProbe -PreleasedArtifactsOnly=true --args="<dump> <out> 2048 modeljars:<marker> ..."`
writes `<model>.jsonl` (per-chunk extracted facts and scores) and `<model>.summary.json`.

## Amendments (before any measured run)

- **A1, 2026-11-03.** A two-chunk smoke run (Qwen3 1.7B, laptop, wiring check only, not data) showed
  the model copying list ordinals into subjects (`0.-steve-jobs`), which breaks the claim key. The
  shared parser (`LlmFactExtractor.parse`, hosted and local alike) now drops a leading `N. `
  ordinal. Production behaviour, applied before S1, so every candidate is scored through it.
- **A2, 2026-11-03.** The same smoke run took 9 to 14 minutes per chunk on the loaded laptop. S1's
  cost was projected at about 30 s per chunk. Before the full S1, a timing pilot on a bench box
  (3 chunks each for the smallest and the largest candidate) measures the real rate, and the S1
  and S2 budgets are re-projected from it. If the projection exceeds the approved cap, the owner
  is asked before S1 runs.
- **A3, 2026-11-03.** Timing pilot on a ccx33 (`raw/pilot-ccx33/`, 3 chunks per model):
  - Qwen3 1.7B: recall 0.656, precision 0.987, mean 227 s per chunk.
  - Qwen3 8B, on its qualified `chatml` template (thinking on): no facts in either of two chunks,
    about 669 s each. Its reasoning exhausts the 2,048-token cap.

  Qwen3 8B is dropped from S1 on that evidence. On its qualified route it cannot extract, and
  twenty more chunks would cost about 4 box-hours to show the same thing.
- **A4, 2026-11-03.** At the pilot's rate the full S1 projects to about €22 and S2 to about €120,
  over the approved cap. With the owner's choice, a throughput pilot measures ModelJars continuous
  batching first:
  - Qwen3 1.7B and Granite 4.1 3B
  - first 8 chunks
  - batch 1 with 1 worker against batch 4 with 4 workers
  - chunks per hour from wall time

  S1 is then re-projected. The full S1 runs reduced (20 chunks per model) unless batching changes
  the projection.
- **A5, 2026-11-03.** Throughput pilot result (`raw/throughput-ccx33/`, first 8 chunks, ccx33):

  | model | batch | chunks/h | recall | precision | facts |
  |---|---:|---:|---:|---:|---:|
  | Qwen3 1.7B Q8_0 | 1 | 13.6 | 0.771 | 0.944 | 482 |
  | Qwen3 1.7B Q8_0 | 4 | 17.0 | 0.771 | 0.944 | 482 |
  | Granite 4.1 3B Q4_K_M | 1 | 40.8 | 0.204 | 0.896 | 135 |
  | Granite 4.1 3B Q4_K_M | 4 | 35.5 | 0.208 | 0.890 | 146 |

  - Batching is model-specific: +25% for Qwen3 with identical output, −13% for Granite with
    different output (not deterministic under batching).
  - Time per chunk tracks how much a model writes, so a model that extracts more is slower.

  S1 therefore runs at batch 1 for every candidate, on the first 20 chunks (reduced from 109 with
  the owner's approval), on the same box. The six candidates are A3's list without Qwen3 8B. S2 is
  re-scoped and re-budgeted after S1.
- **A6, 2026-11-04.** The reduced S1 (`raw/s1-ccx33/`) finished four candidates. Both Qwen3.5
  models failed to run, for one cause found in the log.
  - **Qwen3.5 4B** failed at load with `OutOfMemoryError: Java heap space` in
    `Qwen35ForwardPass$SessionState.<init>` under the probe's `-Xmx8g`.
  - **Qwen3.5 2B** failed inside an extraction task. The probe lost that exception (fixed in
    bbfed45: each chunk now records its error) and surfaced only a later `NullPointerException`.
  - **Cause:** models 0.5.12 sizes a session's fp32 attention cache to the model's full native
    context unless `models.purejava.maxContextLength` is set (`PureJavaBackend.runtimeContextLength`,
    `PureJavaPlanConfiguration.MAX_CONTEXT_LENGTH_PROPERTY`). ModelJars 0.1.76's `ModelLoadOptions`
    offers no bound (read with `javap`).
  - **Re-run:** both Qwen3.5 candidates re-run on the same 20 chunks with `-PprobeMaxContext=8192`,
    output in `raw/s1b-ccx33/`. A chunk is 1,000 tokens, the instruction is a few hundred and
    the output cap 2,048, so 8,192 bounds memory without truncating any sequence.
  - **Smoke check before the re-run:** Qwen3.5 2B on one chunk with the bound ran without error,
    wrote 2,048 tokens and extracted 1 fact, none supported. That is the thinking-template pattern
    A3 saw for Qwen3 8B.

## Result (2026-11-04)

The table is `results.md`, generated by `python summarize.py` from the committed summaries in
`raw/s1-ccx33/` and `raw/s1b-ccx33/` (A6's bounded-context re-run replaces the two failed Qwen3.5
attempts). Each model scored the first 20 chunks at batch 1 on a ccx33.

**Decision rule applied.**
- Only Qwen3.5 4B Q4_K_M (`unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2`, qualified template
  `chatml-no-think`) reaches precision ≥ 0.9. It also clears the bar, recall ≥ 0.8.
- No second model has precision ≥ 0.9, so S2 carries one candidate, not two.
- S4 (ModelJars intake) is not needed for extraction quality.

**Checked before believing it.** Its 1,424 facts have one-token subjects and objects of at most 8
words, across 81 distinct predicates. The scorer was not credited by copied sentences. Seven of its
20 chunks reached the 2,048-token output cap, so its recall is a floor at this budget.

**Not settled by S1.**
- Whether this extraction lifts the end-to-end conflict-resolution score: that is S2's question.
- Whether its predicates stay consistent across chunks. The raw output is kept for that analysis.
- Throughput: 15.1 chunks per hour per 8-vCPU box is the cost of the default, and it is high.
  models#355 tracks decode throughput.
- Qwen3.5's runtime needs a bounded context to run at all (models#357).

**Spend.** The S1 box ran from 2026-11-03 18:44Z until it was deleted after this result, about
9.5 hours at €0.2612 per hour gross for a ccx33 (hcloud price list, fsn1/nbg1/hel1).

## S3 (rerankers), for findability

S3's result lives in `../2026-11-04-local-rerank-s3/` (README and generated `results.md`). The
summary: on LongMemEval-S 0–124 with EmbeddingGemma hybrid retrieval at k=5, MS MARCO MiniLM-L6
beats no rerank beyond the two-question bar. mxbai-rerank-xsmall is ruled out by the MRR veto.
MiniLM-L6 becomes the default only after a second dataset confirms it, and its laptop rerank
latency has to be resolved first.

Update (S3 addendum A1, same directory, `results-a1.md`): MiniLM-L6 fails the same rule on
HotpotQA (recall@5 falls), so it does not pass on both datasets and rerank stays off by default;
S4 proposes Qwen3-Reranker-0.6B. Both rerankers truncate silently at 512 tokens, 13% of
LongMemEval-S pairs and 0.2% of HotpotQA pairs.
