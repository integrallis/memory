- The fused-score re-rank (#844) is switchable: `RetrievalSettings.withFusedRerankWindow(int)`
  (default 9, `0` is off, leaving plain fused place order) and the server property
  `memory.server.retrieval.fused-rerank-window` (`MEMORY_RETRIEVAL_FUSED_RERANK_WINDOW`), reported
  on `/api/v1/config` as `fusedRerankWindow`. At the default, results are unchanged. The equivalence
  record covers #723's `L9` lists (k = 2, 5, 10) and `L0` lists (k = 10) for its four
  configurations on LongMemEval-S and LoCoMo, not every #723 list, and is repeated on this change.
