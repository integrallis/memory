- Hybrid recall's re-rank of fused places by fused score is a named step (#844):
  `MemoryStore.FUSED_RERANK_WINDOW` (9) bounds it, and it no longer depends on the recency
  lookahead, which now bounds only the recency and importance blend. `fuseByPlace` scores are not
  monotone in place, and the lookahead used to re-sort them as a side effect even with recency off.
  Results are unchanged at the shipped settings: `FusedScoreRerankTest` pins lists recorded before
  the change, and `benchmark-results/2026-12-31-844-fused-rerank-equivalence` compares every #723
  list.
