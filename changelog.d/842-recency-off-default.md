- Recency is off by default (#842, owner decision): `RetrievalSettings.defaults()` and the server's
  `memory.server.retrieval.recency` (`MEMORY_RECENCY`) now default to `off`, so recall ranks by
  relevance alone and `/api/v1/config` reports `recency=off`. Measured on LongMemEval-S, LoCoMo and
  BEAM 100K (`benchmark-results/2026-12-31-842-recency-weight`): recall without the recency blend
  was better than the previous default (0.80 weight on relevance) beyond noise on two of the three
  datasets and worse on none. Recency stays available: set `memory.server.retrieval.recency` (or a
  profile's `retrieval.recency`) to a weight in `[0, 1]`, for example `0.80`, or call
  `RetrievalSettings.withRecency(double)`. A deployment that relied on the old default must set it.
