# Frozen component comparison for #522

Register before any outcome collection. Keep the original single-budget policy as the production
 default. This experiment qualifies selectable packing behavior, not reader answer quality or
 latency, and does not select recommended allocations.

Native populations: LongMemEval-S first 125 source questions, retaining all repeated session-turn
occurrences and scoring the 119 with native `has_answer` turns; all ten LoCoMo conversations,
excluding category 5 and questions without resolvable native evidence (1,535 scored). The native
LongMemEval authors' cached user-turn facts and LoCoMo observations are separate semantic records.
No generated facts of ours. All IDs are opaque ordinal hashes, never answer-marked native IDs.
All timestamps are native session timestamps in UTC, with no invented within-session seconds.
LoCoMo question time uses the final session solely for API validity; recency is disabled.
Hash pins and transformations live in prepare.py. Keep native content outside Git.

For each unit, index raw turns and public derivatives through the production MemoryStore BM25
path. Recall once per query, without recency or access updates, through SecuredMemoryStore, k=100.
Use that identical ranked candidate list for every arm and budget. Constructor vectors are unused
2-dimensional placeholders; no vector search is enabled. No reranker or reader is involved.
Use the in-process Qwen3 0.6B q4_0 tokenizer, marker 3.0.0-q4_0.1, exact runtime hashes retained.

Budgets: 512 and 2,048 tokens for the combined question and recalled context. Fixed question text
and separators are charged first in every arm, including the original single-budget baseline.
Measure complete combined text after rendering; no question truncation. Original baseline packing
uses its normal greedy prefix rule. Empty responses are recorded, not omitted.

Six arms, in data: baseline; equal facts/history reservations; intent-dependent reservations;
same intent reservations with reversed overflow order; facts-only; history-only. The experimental
intent policy puts 3/4 toward history for TEMPORAL/SESSION/CONTRADICTION and 3/4 toward facts for
ENTITY/PREFERENCE; GENERAL stays equal. These round fractions are deliberately diagnostic choices,
not the source article's allocations or tuned defaults. Evidence/recent-turns have no natural
records in these populations: report NO DATA for their corpus effects. Functional tests exercise
all four switches independently. Zero-share arms cannot receive overflow.

Three fresh JVM replicas, 4 GiB heap, 45 minutes each, with source, runtime, input, policy and
instrument hashes. Stop and retain a failed attempt; no reduction or silent retry. No performance
claim on this shared host. Preflight/controls are separate from published outcomes.

Report per dataset, arm, budget and classified intent: number of cases, mean selected/total text
cost, empty/truncated fractions, any/all native gold-source coverage (raw or derivative citation),
raw-gold coverage, normalized answer substring containment, and binding frequency per slice.
Citation credit is a delivery proxy, not proof a derivative contains the answer. Answer containment
is a string proxy, not judged correctness. Report initial binding even if overflow later recovers
it, disabled-slice binding separately, and candidate occupancy so an empty slice cannot masquerade
as ineffective. Also report paired coverage deltas to the single-budget arm; no superiority test
or recommended-default decision is claimed.

Acceptance: full predefined population, identical candidates across arms, source-only IDs, stable
semantic observations across three replicas, regenerated rendered hashes, no combined-text budget
violation, and no disabled-slice inclusion. Failure of any integrity condition invalidates the run.
No positive quality threshold is required to expose an off-by-default diagnostic policy. Production
adoption requires a separate preregistered reader experiment on the application's workload.
