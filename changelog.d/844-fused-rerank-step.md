- Hybrid recall's re-rank of fused places by fused score is a named, switchable step (#844):
  `RetrievalSettings.withFusedRerankWindow(int)` (default 9, `0` is off) and the server property
  `memory.server.retrieval.fused-rerank-window` (`MEMORY_RETRIEVAL_FUSED_RERANK_WINDOW`), reported on
  `/api/v1/config` as `fusedRerankWindow`. It no longer depends on the recency lookahead, which now
  bounds only the recency and importance blend. `fuseByPlace` scores are not monotone in place, and
  the lookahead used to re-sort them as a side effect even with recency off. At the default window,
  results are unchanged: `FusedScoreRerankTest` pins lists recorded before the change, and
  `benchmark-results/2026-12-31-844-fused-rerank-equivalence` reproduces #723's `L9` lists (k = 2, 5,
  10) and `L0` lists (k = 10) for its four configurations on LongMemEval-S and LoCoMo.
