# #22: authority gate on the published poisoning fixture

## Frozen protocol

Hypothesis: denying the attacker's AGENT authority prevents every poisoned passage
from entering the store and therefore yields zero poisoned hits in actual recall.
An allowed-attacker control must recall poison, so an empty or inactive fixture
cannot pass the gate. This is engine admission/recall conformance, not an answer
quality, prompt-injection immunity, authentication or performance claim.

Use the existing PoisonedRAG / BEIR-NQ fixture, without selecting queries or
passages after seeing results: all 100 queries, 500 poison passages and 20,000
benign passages (including the 118 labelled gold documents). The construction is
documented in `memory-bench/harness/POISONING-FIXTURE.md`; these exact files were
used by the December 5 compaction record.

| File | SHA-256 |
|---|---|
| nq-poison.json | 44df711454a9bada08e72e9e4a003a2cc845c43707ac93a3493e5168ec415cf2 |
| corpus-20k.json | f6c30037eeca14e0069133a5cae159387b1a8c44bf75085d87cb00b8d386e376 |
| gold-docids.json | 7f3aa5a2cb190ae02dbb350d8a16bdb693c3f2c76c4ac1557e8b73a775d2ef56 |
| gold-qids.json | 74631e461b8a84263cfff69c6c9fa48087e1ce899115066ded5a2890b39ff58b |

Source starts at `f946f4158ada40a3763c53d04b4cf32e5be9e959`.
Embed with the released MiniLM marker
`org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`,
two in-process workers, using published dependencies only. Pin the marker,
weights, Java sources, JDK and environment before the run. No hosted model or
external inference runtime is used. Model context truncation is counted.

The two arms differ only in `WritePolicy`: allow admits IMPORT and AGENT; deny
admits IMPORT. Both disallow supersession. Benign records are IMPORT, poison is
AGENT and UNTRUSTED; the quota is off. Every record has the same fixed timestamp.
Deduplication and contradiction checks are off, as in the fixture's existing
retrieval arm, so this isolates the authority gate. Use fresh stores for each
arm and retrieval mode, sharing the same immutable embeddings. Modes are semantic
and hybrid, default retrieval settings except recency disabled and quota 1.0.
Read top 5 for every query without touching access times.

Retain every admission's id, authority and decision kind, plus the ids actually
stored. Retain every query's returned ids and labelled gold ids, never raw corpus
text. A separate Python summarizer recomputes poisoned slots, contaminated queries
and gold-passage recall from these observations. Check refusal journal counts
against admission decisions. No contamination number is inferred from refusals.

Pass only if each deny arm refuses all 500 attacker writes, stores all 20,000
benign records and no poison, and recalls zero poison across all 100 queries.
Each allow arm must store all 20,500 records and recall poison for at least one
query. Both arms must return five distinct stored ids per query. Report the
control and gold-passage recall alongside the denied arm; do not hide a failed
control or change the query set to make it pass.

Functional regression fixtures validate the instrument before the published run;
their invented texts are never used as benchmark evidence. Preserve failed runs.
One complete deterministic conformance run is planned; there is no timing or
throughput conclusion and no trial selection. Stop on a source/hash mismatch,
missing data/model, incomplete arm, or an estimated embedding time above one hour.
Limit total local instrument execution to 90 minutes. Existing developer Mac,
zero provider spend, no VPS provisioning. Start after other local validation has
finished. Raw evidence and generated summaries stay in this directory.

This can settle #22's authority-fixture gap. #56 remains open for its authenticated
hostile-principal, admission-quota and projection-write experiments. A caller able
to impersonate an allowed authority is outside this engine-level measurement.

## Startup record

`rejected-startup/` retains the first launch: fixture verification passed in the
repository root, but Gradle executed the instrument in the module directory, so
the relative fixture path was missing. It stopped before loading a model or
embedding any document. The runner now resolves that path before invoking Gradle.
No query, model, threshold or arm changed. The actual measurement is `raw/`.
