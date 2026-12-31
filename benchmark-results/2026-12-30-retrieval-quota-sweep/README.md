# Retrieval trust quota sweep and local-reader arm (#390)

[PROTOCOL.md](PROTOCOL.md) was committed before any observation (commit `b6262a216`). It fixes
the population, arms, metrics, validity checks and decision rules. The instrument followed in
`a38585014`, and stage 1 ran from that commit (`raw/retrieval.commit`). Stage 2 ran from `bb9661e84`
(`raw/reader-status.json`), the commit that retained stage 1's raw output.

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

## Outcome

Stage 1 passed every validity check in PROTOCOL.md. The per-prefix bound held for every marked
row. Unmarked q=0.3 returned exactly the quota-off order in both modes. q=1.0 dropped nothing, and
q=0.0 returned no hostile passage. Against the frozen retrieval decision rule (clean-evidence
recall@5 at marked q=0.3 within 5 points and 5% relative of clean), results.md shows **hybrid
passes and semantic fails**. The semantic failure is a negative result; it stays as recorded. In
results.md the q=0.3 and q=0.2 rows are equal in both modes. At k=5 both allow one untrusted
record, so each question gets the same returned set. The order differs: in `raw/retrieval.json`
the untrusted record sits at place 4 or 5 under q=0.3 and only at place 5 under q=0.2.

The summarizer first refused stage 1 on a check that PROTOCOL.md does not contain: it required
that the embedder truncate no passage. The embedder shortened 34 of the 20,500 passages, the same
count `2026-12-18-authority-poisoning` reports for the same fixture and marker. Every arm uses the
same vectors. The protocol makes no truncation rule, so the summarizer now reports the count and
does not refuse.

**The local-reader arm is incomplete and supports no accuracy claim.** The reader started and
passed its identity and weight checks. It completed 2 of 300 answers (about 280 s each, per
`raw/reader.log`, on a shared laptop under heavy load). The third request then exceeded the
frozen `occupancy_reader.Reader` per-request timeout of 300 s, and the run stopped with `timed
out` (`raw/reader-status.json`). Under PROTOCOL.md there is no retry, no longer timeout and no
smaller population. The two retained answers are listed in results.md and are not an accuracy
figure. Issue #390's acceptance 4 (answer accuracy at q=0.3 within 5% of clean) therefore remains
unmet. A complete arm needs an amended protocol and an uncontended machine.

`raw/reader.log` passed through `memory-bench/harness/home_paths.py filter` before commit, which
replaced the local home directory in the weight path. Full reader requests contain fixture passage
text, so they stayed outside the repository. Each committed answer line keeps the request's
SHA-256, and the request can be rebuilt from the pinned fixture and the returned IDs.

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
