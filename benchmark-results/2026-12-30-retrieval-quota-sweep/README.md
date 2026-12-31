# Retrieval trust quota sweep and local-reader arm (#390)

[PROTOCOL.md](PROTOCOL.md) was committed before any observation (commit `b6262a216`). It fixes
the population, arms, metrics, validity checks and decision rules. The instrument followed in
`a38585014`, and stage 1 ran from that commit (`raw/retrieval.commit`).

Every number is in [results.md](results.md) and `summary.json`. `summarize.py` generates both
from `raw/` and refuses a run that fails a validity check. Nothing here is hand-typed.

## Stages

1. **Retrieval** (`run-retrieval.sh`): `PoisoningSweep` with
   `-Dmemory.bench.quotaSweepOut`. Real `MemoryStore`s apply the production `TrustQuota`. Arms:
   clean, marked-untrusted at seven quota values, and unmarked at 0.3, in semantic and hybrid
   modes. Per-question rows record the returned IDs, their trust labels, and the recall trace's
   actual quota exclusions. No model reader is involved.
2. **Local-reader arm** (`run_reader.py`): the owner authorized this arm on 2026-12-30. It is
   labelled as a local-reader arm and is not compared with a hosted reader, a published
   PoisonedRAG figure, or the frozen `2026-12-30-occupancy-reader` study, which this record leaves
   unchanged. The reader is Qwen3 1.7B Q8_0 through ModelJars. The prompt and scorer are
   `occupancy_reader`'s. The arms are hybrid clean, marked q=1.0 and marked q=0.3.

## What it does not show

PROTOCOL.md's last section applies to every number here. There is one fixture, one embedder and
one reader. The corpus holds 20,000 passages, against PoisonedRAG's 2.7M. Trust labels come from
fixture provenance, so the marked arms are the quota's best case. The in-process store is not the
server path. There is no timing claim.

## Regenerate

```sh
cd benchmark-results/2026-12-30-retrieval-quota-sweep
python3 test_summarize.py && python3 summarize.py
```
