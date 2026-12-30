# Intent-dependent context slices: component qualification

Issue #522 adds an opt-in, versioned allocation policy for facts, evidence, history and recent-turn
candidates, with declared overflow order and observable binding. The original single-budget
packer remains the default. These are diagnostic policies, not recommended allocations.

The generated [table](table.md) reports native gold-source delivery, combined question/context
cost and empty responses. [summary.json](summary.json) additionally reports every classified intent,
raw-turn-only coverage, normalized answer substring containment and per-slice candidate counts,
selection counts and binding frequency. Derivative citations establish source association; they do
not prove that a derivative contains an answer. String containment is not judged correctness.

The comparison retains all dated turn occurrences in the first 125 LongMemEval-S questions (119
with native answer-bearing turns) and all ten LoCoMo dialogues (1,535 scored questions after the
predeclared category/citation exclusions). It uses the authors' cached user-turn facts and LoCoMo
observations alongside raw turns. All IDs are opaque occurrence identifiers; repeated timestamps
remain native session timestamps. Input exclusions and malformed-cache counts remain in the record.

The production secured BM25 path recalls once per question without recency or access updates.
Every arm sees the same ordered candidates. Six arms run at 512 and 2,048 combined-text tokens:
original single-budget greedy; equal facts/history reservations; intent-dependent reservations;
the same reservations with reversed overflow; facts only; history only. The exact in-process Qwen3
0.6B tokenizer counts the question, separators, headers, selected records and footer. Evidence and
recent-turn slices have no natural candidate population here and report **NO DATA**, not zero
usefulness. Functional tests independently exercise all four named slices.

The observed coverage differences establish that the switches affect delivery. They do not
select an allocation, establish summary fidelity, or establish reader quality. The single-source
ablations lose coverage on LoCoMo. The intent policy does not improve over equal reservations on
the measured LongMemEval cases. Application-specific policy adoption still needs a separate reader
experiment; no weights or thresholds were tuned after observing these outcomes.

## Reproduction and retained failures

[PROTOCOL.md](PROTOCOL.md), policies, preparation and independent scoring were frozen before runs.
The first attempt completed but failed its independent integrity check: a Java helper had written
truncated digests into full-SHA256 fields. All of it remains in
[rejected-truncated-digests/](rejected-truncated-digests/), excluded from scores. The
[amendment](AMENDMENT-full-digests.md) changes only digest production. The original scorer and
policy files remain unchanged.

Accepted measured source: `5350775763cc559739d96cb525a4a59f16ca52ba`, available at Git ref
`records/2026-12-30-context-slices-full-digests`. [published-2/](published-2/) retains all three
process exits, source/platform/JVM/runtime hashes, input and policy hashes, cases and logs. Its
manifest verifies compressed and raw bytes. Native conversation content and the prepared input are
external, not committed. `regenerate.py` reconstructs the exact prepared-input hash, checks every
instrument/policy, then independently rebuilds rendered text and all delivery metrics from native
sources. Semantic outputs agree across all three fresh JVMs. This shared-host run makes no latency
claim.

LongMemEval inputs are MIT-licensed; LoCoMo is CC BY-NC 4.0 as recorded in the harness protocol files.
The LongMemEval author's public index-expansion archive is linked from its repository README;
`fetch_data.py` pins the full archive and extracts only the exact verified regular fact-cache
member. A bad existing cache is refused and preserved. LoCoMo is likewise digest-pinned.

From this directory, with `MEMORY_DATASETS` pointing to the external dataset repository:

```sh
# LongMemEval-S: benchmark-results/2026-11-04-index-scale-impact/fetch-data.sh
python3 fetch_data.py
python3 test_fetch.py
python3 test_report.py
python3 test_record.py
python3 regenerate.py
```

CI runs the same reconstruction and requires byte-identical committed outputs. Production behavior,
strict policy syntax, fixed-text accounting and REST/framework integration are documented in
[context-slices.md](../../docs/context-slices.md). Functional fixtures are not corpus measurements.
