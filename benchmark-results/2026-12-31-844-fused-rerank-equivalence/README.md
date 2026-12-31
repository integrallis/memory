# #844: the named fused-score re-rank reproduces #723's measurements

**Question.** #844 makes hybrid recall's re-rank of fused places by fused score a named step
(`MemoryStore.rerankByFusedScore`, window `FUSED_RERANK_WINDOW` = 9). It used to happen as a side
effect of the recency lookahead. With no recency or importance blend, the step now has its own
window, so the lookahead no longer changes the order. With a blend, placement is unchanged. Does the
change keep every list #723 measured at the shipped settings, and with them the re-rank's MRR gain?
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
