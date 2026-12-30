# Outcome-filtered prior-task recall: X1 (#295)

**Decision: do not enable outcome gating as a quality default.** The frozen X1 rule fails on
both datasets: the paired resolved-only-minus-all interval includes zero. Keep the existing
outcome gate off and task scope available for hygiene. X2 is not run, as the issue's explicit
stop rule requires. This closes the proposed quality-default experiment with a negative result;
it does not establish that failed-task memories are beneficial, or predict agent resolve rates.

See the [generated results](SUMMARY.md), [machine-readable decision](decision.json) and
[predeclared protocol](PROTOCOL.md). There are 233 eligible Python queries across eight repositories
and 20 eligible Java queries across three repositories after the fixed five-task warm-up. All
316 published tasks remain in the input population, including unresolved and empty-path tasks.
The all-stored arm has enough failed-memory occupancy to exercise the hypothesis on both datasets.

The primary metric is gold-path precision of the union of paths explicitly named by the top-five
bounded memories. It is a file-localisation proxy with low absolute scores, not an official
SWE-bench score or a reader/agent trial. Three insertion-order seeds are averaged within each
query before the repository/query bootstrap; they are not treated as independent replicates.
Resolved-only admission and pre-retrieval filtering agree exactly, as do all-stored and
status-rendered rankings. With no reader, the status-rendered arm cannot measure use of labels.
Different published mini-agent revisions, literal potentially nonexistent paths, the small Java
sample and curriculum ordering limit generalization. No parameters changed after the outcomes.

## Inputs and licensing

The Python task identities and sequence order come from
[agents-never-forget](https://github.com/thomasjoshi/agents-never-forget/tree/74a38a90baace25635f3827ee2f98caff24b3768),
`data/SWE-Bench-CL-Curriculum.json`, SHA-256
`91bc39a769b6218419bd44308650e5d2c846ecd3e6f7a6c086f74a37b6db90f7`.
Its 273 tasks span eight repositories. The repository is MIT-licensed. Its published curriculum
order must not be described as necessarily chronological; the file contains explicit sequence
positions and difficulty metadata.

The second input is [SWE-bench Multilingual](https://huggingface.co/datasets/SWE-bench/SWE-bench_Multilingual/tree/846e647b9f33c0b51b739d005d13d85493c9af09),
MIT-licensed, revision `846e647b9f33c0b51b739d005d13d85493c9af09`. Parquet SHA-256:
`92abca7cb527b41a9f66d03a26ce441ff7319e3a49f985998fd56be4bb9b08b2`.
Use every task from the six Java repositories: apache/druid, apache/lucene, google/gson,
javaparser/javaparser, projectlombok/lombok and reactivex/rxjava, including tasks whose patches
change documentation. Repository membership is fixed before reading outcome labels.

Published DeepSeek V3.2 submissions exist for both populations:

- [Verified artifacts](https://github.com/SWE-bench-submissions/verified_20260217_mini-v2.0.0_deepseek-3-2-high/tree/33b79307e9ea919d81038a079ad7aba6dfa3396a),
  revision `33b79307e9ea919d81038a079ad7aba6dfa3396a`, mini-SWE-agent 2.0.0.
- [Multilingual artifacts](https://github.com/SWE-bench-submissions/multilingual_20260213_mini-v2.0.0a0_deepseek-3-2/tree/556e80da7a0d52334a975840edcad924c7d62f58),
  revision `556e80da7a0d52334a975840edcad924c7d62f58`, mini-SWE-agent 2.0.0a0.

These were chosen for paired public artifact availability and an open-model submission, not by
retrieval outcomes. The agent revisions differ and must remain a limitation of any comparison.
Read trajectories as data; never execute submitted shell commands, patches or evaluation scripts.
The artifact repositories do not expose a root license in the inspected trees. Keep downloaded
trajectories, patches and reports outside the Apache source repository. A content-hash manifest
records exactly what was fetched; input availability does not establish evaluation completeness.


## Execution and retained attempts

Measured source `574dadb59508f257b9d1516b3831a54fef7d7d3c` is preserved at
`refs/records/2026-12-30-trajectory-outcomes`. The protocol was committed before embeddings and
outcomes; the final pre-outcome clarification includes the full cosine range with floor -1.
Production MemoryStore/BruteForceVectorIndex performs actual retrieval with the frozen settings.
EmbedGemma 300M Q8_0 computed 632 fresh vectors for the bounded memory/query texts, with no
prefixes, one model instance and two kernel threads. Every record is bounded to 512 tokens; all
arms reserve the same five-record capacity and report actual utilization and shortages.

The complete raw stream retains 3,036 arm/seed/query observations plus the task inventory,
source/input/model/runtime hashes, token/path truncation metadata, cache hash and start/end markers.
No problem text, trajectory reasoning, patch body, generated lesson or model weight is published.
The raw stream is unchanged. The availability manifest retains all 948 attempted file fetches:
934 were available, all 316 trajectories were present, 13 missing standalone diffs used the
published submission field, and one Java task's outcome comes from the pinned summary map without
an independent per-instance report. The latter is explicitly identified in the raw header.

Preparation initially rejected nested report shapes and two published diff variants; the three
failed preparation logs and successful fourth attempt are retained. Parser regression tests were
added before the single retrieval run. These were input-preparation failures, not discarded scored
arms. All downloaded commands, patches and reports were read as inert data; none was executed.

The run used the existing i7-9750H Mac, 32 GiB RAM, JDK 25.0.3 and an 8 GiB JVM. Hardware was
captured during embedding preparation at 08:00 UTC, before retrieval outcomes, rather than before
process start. Other work was active. No latency/throughput claim or paid-resource spend is made.
Path/account redactions in console logs have original and publication hashes; raw observations
and the availability manifest retain their original bytes. Local private inputs and the bounded
text export remain outside the repository.

## Reproduce

At the measured source ref, put the two pinned public input files into a new external dataset
directory, then run `fetch.py --directory DATA_DIR` and `prepare.py --directory DATA_DIR --output
PREPARED_JSON`. The first manifest reports missing standalone artifacts and is retained; interpret
its nonzero exit using the protocol's explicit fallback rules, never by dropping those tasks.
With the pinned cached EmbedGemma GGUF:

```bash
./gradlew :memory-bench:trajectoryOutcomeSweep -PreleasedArtifactsOnly=true --max-workers=2 \
  -PtrajectoryCommit=574dadb59508f257b9d1516b3831a54fef7d7d3c \
  -PtrajectoryInput="$PREPARED_JSON" -PtrajectoryOutput="$NEW_OUTPUT/observations.jsonl" \
  -PtrajectoryWeights="$MODEL_GGUF" -PtrajectoryCache="$NEW_CACHE"
```

Use a fresh output/cache; retain failed attempts. Regenerate the committed decision without model
weights, downloaded trajectories, or network access:

```bash
python3 benchmark-results/2026-12-30-trajectory-outcome-preflight/test_summary.py
python3 benchmark-results/2026-12-30-trajectory-outcome-preflight/summarize.py
python3 benchmark-results/regenerate_records.py --check --record 2026-12-30-trajectory-outcome-preflight
```
