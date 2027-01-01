# #844: the named fused-score re-rank reproduces #723's measurements

**Question.** #844 makes hybrid recall's re-rank of fused places by fused score a named step
(`MemoryStore.rerankByFusedScore`, window `FUSED_RERANK_WINDOW` = 9). It used to happen as a side
effect of the recency lookahead. With no recency or importance blend, the step now has its own
window, so the lookahead no longer changes the order. With a blend, placement is unchanged. Does the
change keep #723's `L9` lists (k = 2, 5, 10) and `L0` lists (k = 10) for its four `lookahead` configurations on LongMemEval-S and LoCoMo, and with them the re-rank's MRR gain?
Retrieval only. This README is written and committed before the runs.

## Protocol

- **Arms:**
  - `L9`: `memory.bench.recencyLookahead` unset, the shipped 9.
  - `L0`: the property set to 0.
- **Runs:** the #723 harness, unchanged (`DatasetSweep`, group `lookahead`: `hybrid`, `semantic-only`
  and each with recency off; recency 0.80 where on). Data, vectors and caches are #723's
  (LongMemEval-S 0-124 and 125-499, LoCoMo-10 turns; sha256s in `run.sh`).
  - `L9` at k = 2, 5, 10 on the three shards.
  - `L0` at k = 10 on the three shards.
  - 12 runs, by `run.sh arms`.
- **Gates (`summarize.py`), each a list-by-list comparison against #723's `raw/`:**
  - **E1:** every `L9` configuration equals #723's `L9` rows exactly, at every k and query.
  - **E2:** under `L0`, `hybrid-recency-off` equals #723's `L9` `hybrid-recency-off` rows. The
    re-rank no longer depends on the lookahead.
  - **E3:** under `L0`, `hybrid` (recency on), `semantic-only` and `semantic-only-recency-off` equal
    #723's `L0` rows. The lookahead still bounds the blend.
  - **G:** every run scored the expected queries, embedded nothing, and ends with an OK banner.
- **Decision:** E1-E3 and G all pass, so the change keeps the measured behaviour. The re-rank's MRR
  gain (#723: `hybrid-recency-off`, `L9` minus `L0`) is then retained by construction, and is
  restated from #723's raw. Any difference is reported per configuration and query, and the change
  does not ship until it is explained.
- **Kill criterion:** a failed run is reported with its error and not re-run with other settings.
- **What this cannot say:** anything beyond these settings: other weights, other lookaheads with a
  blend, importance, secured recall, or the approximate vector index.

## Log

- 2026-12-31: protocol, runner (#723's, reduced to these arms) and summarizer committed before any
  run.
- 2026-12-31T20:00Z-20:35Z: all 12 runs OK on the laptop (`runs failed: 0`), at this branch's
  commit `68d89eb6`. `summarize.py > results.md`: E1, E2, E3 and G pass on every list (0 differing
  queries). The re-rank's MRR gain is retained: hybrid recency-off MRR@10, `L9` minus `L0`, is
  +0.0120 on LongMemEval-S (bar 0.0098) and +0.0059 on LoCoMo (bar 0.0039). Under the new code,
  `L0` gives the `L9` lists for recency off, because the step no longer depends on the lookahead.

## Outcome

Equivalent at the shipped settings. Every #723 list is reproduced with recency on and with it off,
the lookahead still bounds the recency blend, and the fused-score re-rank keeps its measured gain
as a named step independent of the lookahead.
- 2027-01-01, **corrections and a repeat (review of #852)**:
  - **Times and commit.** The first runs went from 2026-12-31T20:07:16Z (`lme-a-k2-L9`) to
    20:31:32Z (`locomo-k10-L0`), not 20:00Z-20:35Z. They ran at `68d89eb6`, which the rebase onto
    main left on no branch. Those logs and per-query files are moved, unedited, to
    `attempts/first-run-68d89eb6/`. Between `68d89eb6` and the rebased code commit, `memory-api`,
    `memory-core` and `memory-store-embedded` are unchanged; only #850's bench additions differ.
  - **Scope.** The "Outcome" below said "every #723 list". It covers #723's `L9` lists at
    k = 2, 5, 10 and its `L0` lists at k = 10, for the four `lookahead` configurations on
    LongMemEval-S and LoCoMo. It does not cover #723's other arms (3, 4, 19, 27, `m719`, `pre719`)
    or the controls.
  - **Repeat.** The owner made the re-rank switchable (`RetrievalSettings.withFusedRerankWindow`,
    default 9). The same 12 runs are repeated, unchanged, on this branch's head, where the window
    is a setting at its default. `raw/` is that repeat, and its commit is in each log.
- 2027-01-01T00:19:12Z-00:52:49Z: the repeat, all 12 runs OK (`runs failed: 0`) at `c2aae7ee6`,
  where the window is `RetrievalSettings.fusedRerankWindow()` at its default 9. `summarize.py >
  results.md`: E1, E2, E3 and G pass on every compared list; `results.md` is unchanged apart from
  the narrowed verdict line.
