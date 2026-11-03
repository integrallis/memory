# W1.11 (#82) — BEAM under our protocol: the long-horizon arm we did not have

Status: protocol frozen; harness committed; **not run** (the account ran out of credits, then spend stopped).

**Why.** BEAM (100K-, 500K-, 1M- and 10M-token conversations, ten question types, rubric nuggets)
is the one leader benchmark with no arm here. mem0 reports 70.1 / 50.5 pass rates (nugget means
64.1 / 48.6) at 1M / 10M with gpt-5 as answerer and judge, and cognee 0.79 / 0.67 with scope
caveats; both are self-reported. Our longest arm is LongMemEval-S (≈ 115k tokens of haystack per
question). Nothing can be said about our pipeline on long horizons until an arm exists.

**Question.** Under one protocol (our pinned reader and judge, BEAM's own prompts, the suite's
scoring), what accuracy and average nugget score does the deployable configuration reach on the
100K split, then 1M, per question type and per retrieval cutoff, against the reader alone?

**Hypothesis (believed, to be measured).** Well below the vendors' self-reported pass rates on a
weaker reader and a stricter judge; abstention and instruction-following the strongest types for a
retrieval-only pipeline, event ordering and summarization the weakest. Unknown size.

**Decision rule, written before the run.**
- The ladder: licence and pin recorded (done: CC BY-SA 4.0, `Mohammadta/BEAM` @ `3205395e89`,
  `BEAM-10M` @ `9b2096193f`); scoring parity on the suite's committed artefacts (done, both tables
  reproduced to the digit); the 100K floor and the 100K arm first (20 conversations, 400 questions);
  then 1M (35 conversations, 700 questions) at n=3 if the 100K arm's ingest projects under 3 h per
  replicate; 10M is plan step G.3 after the 10⁶ recall gate (#60).
- Reported: accuracy (pass = nugget mean ≥ 0.5) and average score overall, per type and per cutoff
  (10 / 20 / 50 from one retrieval); floor beside; ingest units, seconds, store failures.
- The vendors' numbers are quoted only as self-reported under their own reader and judge; a
  calibrated BEAM leader needs their pipeline run under this protocol (#81's pattern), filed when the
  1M arm exists.
- Kill criterion: a split whose revision differs from the pin, `/config` differing from the arm's
  `require` block, or a 1M ingest projected past 3 h per replicate (then 500K is the arm, stated).

**Deviations from the vendor's setup, recorded before the run.** Reader `gpt-4o-mini-2024-07-18`
and judge `gpt-4o-2024-08-06` (the suite ran gpt-5 for both); memory unit = one record per
user+assistant exchange with no fact extraction (the suite adds the exchange to mem0, which
extracts facts); budget k=50 (the suite read 200); the event-ordering score maps Kendall τ-b from
[−1, 1] onto [0, 1] as the suite does.

## Protocol (frozen)

| element | value | source |
|---|---|---|
| data | `Mohammadta/BEAM` @ `3205395e89` (100K / 500K / 1M), `Mohammadta/BEAM-10M` @ `9b2096193f`; CC BY-SA 4.0; downloaded at run time, never committed | `beam_protocol.json` |
| prompts | BEAM's answer prompt, nugget judge prompt, fact-extraction and event-alignment prompts, from the suite @ `4b61c5d` by parsing | `beam_protocol.py build` |
| scoring | `beam_scoring.py` (ported by reading; `check_beam_scoring.py`: the committed 1M and 10M tables reproduced) | suite `common/metrics.py`, `beam/run.py` |
| arms | `beam-100k-floor`, `beam-100k-judged`, `beam-1m-judged` | `memory-bench/vps/arms/` |
| server | facts off, graph hops 0, gemma; `require` asserts all three | arms |
| replicates | floor n=1; judged n=3 per split, one box type | W0.2 |

## Log

- 2026-11-02 `beam_protocol.py build/check` (matches the clone @ 4b61c5d), `beam_scoring.py` +
  `check_beam_scoring.py` (parity on both committed tables), `run_beam.py`, three arms.
- 2026-11-03T00:58Z the queue box started the 100K floor arm (r1); its hosted calls returned
  "You have no credits remaining" (HTTP 429), and the arm was stopped at 01:06Z when the owner
  stopped all spend. No result; the judged arms never started. The logs stay outside the
  repository (`memory-research/research/g11-mab-2026-11-02-vps-logs/beam-100k-floor*`).
