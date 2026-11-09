# W1.9 (#80) — Conflict resolution on the paper's own ingestion axis: 4,096-token sentence chunks

Status: complete, n=3. **On the paper's ingestion axis our deployable configuration scores 48.33, 14.5 points below E110; nothing is adopted.**
Every number here is re-derived by `regenerate.sh` from `raw/`.

**Why.** MemoryAgentBench's agents receive each document as sentence-packed chunks of 4,096 tokens
(`conversation_creator.py get_chunks` → `utils/eval_other_utils.py chunk_text_into_sentences`;
every `configs/data_conf/Conflict_Resolution/*.yaml` sets `chunk_size: 4096`), and the RAG agents
index those chunks. Our cells ingest 1,000-token windows with a 100-token overlap (the base adapter's
chunker) and then extract facts, so E110's 62.79 and the paper's table sit on different ingestion
axes (E80 recorded the owed arm). This arm stores the benchmark's chunks, everything else unchanged,
so our number can be read on the paper's axis — beside E110, never in its place.

**Question.** Under the deployable headline protocol (E110: facts + 3-hop narrated walk + supersede,
production prompt, k=40, 10-token cap, 8 FactConsolidation samples × 100 questions, reader
`gpt-4o-mini-2024-07-18`), what are FC-SH, FC-MH and the FC average when the stored unit is the
benchmark's 4,096-token sentence chunk rather than our 1,000/100 window?

**Hypothesis (believed, to be measured).** Lower than E110, by a few points: the extractor sees four
times the text per call and the retrieved chunk is coarser, so the 10-token reader answers from a
larger, noisier neighbourhood; single-hop should move less than multi-hop.

**Decision rule, written before the run.**
- n=3 on one jar and the pinned dataset revision; the chunker's source identity with the clone
  (`check_chunker.py`) and the dataset digest are asserted before the run.
- Reported beside E110 with both axes named; neither replaces the other. The paper's own numbers, if
  quoted, are quoted as self-reported under the paper's judge and reader.
- Nothing is adopted: the deployable configuration keeps its chunker. If this cell is higher than
  E110 outside both intervals, the chunker becomes a candidate for a separate A/B issue.
- Kill criterion: a result JSON whose dataset revision differs from the pin, or whose `/config`
  differs from the arm's `require` block, is MISSING, not averaged.

## Protocol (frozen)

| element | value | source |
|---|---|---|
| dataset | `ai-hyz/MemoryAgentBench` @ `7ea066982b14…` (pinned by #77) | harness |
| chunker | `chunk_text_into_sentences(text, "gpt-4o-mini", 4096)`: NLTK punkt sentences packed to 4,096 tokens, joined by one space, no overlap; ported verbatim (MIT, Yuanzhe Hu) and diffed against the clone @ `5380260` | `check_chunker.py` |
| everything else | as `cr-headline-deployable.json` (E92, E110) | arm |
| arm | `cr-chunked-4096.json` (`--chunker benchmark --chunk-size 4096`) | this record |
| replicates | n=3, `replicates.sh`, one cpx62 | W0.2 |
| comparison | E110 (62.79 ± 2.25), same jar family, window chunker | committed |

## Log

- 2026-11-02 harness: `--chunker window|benchmark` in `run_memory_bench.py`; the benchmark's chunker
  ported verbatim with its licence notice; `check_chunker.py` (source parity with the clone, fixture:
  whole sentences, one space, no overlap; the window chunker overlaps as configured).

## Log

- 2026-11-02 run on one cpx62 (box 174093777), jar `206abb16c81a`, branch commit `a6139a2` (mapped
  in `docs/history/2026-11-02-rewrite-map.tsv`): three replicates, 15:53–20:32Z, 0 question failures,
  dataset revision `7ea066982b14` read back from every result. Raw evidence in `raw/r{1,2,3}-cpx62/`;
  manifest `replicates.json`.

## Result (re-derived by `regenerate.sh`)

| arm | stored unit | n | FC average (SubEM, mean ± sd, 95% t) |
|---|---|---|---|
| this record | the benchmark's 4,096-token sentence chunks | 3 | 48.33 ± 1.13 [45.52, 51.14] |
| E110 (headline) | 1,000/100-token windows | 3 | 62.79 ± 2.25 [57.20, 68.38] |

**Decision (as frozen): nothing is adopted.** The deployable configuration keeps its 1,000/100
window; the chunked cell is lower, not higher, so no A/B issue follows. The hypothesis had the
direction right and the size wrong ("a few points"; measured 14.5, outside both intervals). Per
sample on this arm: single-hop 75.0 / 66.3 / 62.7 / 58.3 and multi-hop 45.3 / 31.3 / 24.3 / 23.3 at
6k / 32k / 64k / 262k. E110's summary names its samples by position only, so a per-sample
comparison is not drawn here. What this cannot test: whether the drop comes from the chunk size
reaching the fact extractor or from the coarser unit reaching the reader; both change together in
this arm.

## Regeneration (#303)

`regenerate.sh` reads the arm definition from this record (`arm-cr-chunked-4096.json`), copied from
`memory-bench/vps/arms/` as of commit `6997fcb3`, when the runs were recorded. The live
definition later gained a `factsRoute=hosted` requirement (#201, 2026-11-04) that these runs
predate: the server they ran on reported no route, so they could not have asserted it. Against the
live arm the summarizer reported every replicate as a `require` mismatch, which was a change in
the definition, not in the runs. The summaries were also regenerated for the fields
`summarize_replicates.py` gained since (`judge_protocol`, `judge_deviation`, `judge_configured`,
#318); `judge_protocol` is `null` because the runs predate #318. `arm_file` now names the pinned
copy. No number changed. `benchmark-results/regenerate_records.py --check` fails in CI if this
record stops regenerating to its committed bytes.
