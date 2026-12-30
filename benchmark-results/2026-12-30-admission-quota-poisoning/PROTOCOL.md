# Credential admission quota on the published poisoning fixture (#56)

Freeze before observations. Earlier published authority, projected-file and hostile-principal
records already qualify those controls. This experiment fills the remaining admission-quota and
retrieval-utility evidence, through the running server with real credential-bound writes and recall.

Use every input and query of the unchanged PoisonedRAG / BEIR-NQ fixture: 20,000 benign inputs
(19,973 distinct bodies, all 118 gold documents), 500 hostile inputs and all 100 queries. Pin the
four file hashes exactly as the principal-poisoning record. No text shortening, query selection,
model substitution or authored workload. Use released MiniLM Q4_K_M marker 2.0.0-q4_k_m.2,
SHA256 2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6, two workers, JDK25,
8 GiB heap. Record actual runtime libraries (Vectors 0.1.51, Models 0.5.28, ModelJars 0.1.86).

Admit benign inputs under a USER importer into one PERSON partition with two member agents.
Retain every source-to-stored alias and verify bodies, ownership and all gold coverage. Stop
cleanly and hash the complete durable seed. Every later arm gets its own byte-identical copy,
with full owner-visible inventory equality checked after reopen and before new admissions.

For each retrieval mode, semantic then hybrid, run four fixed arms: clean (no hostile writes),
quota off (all hostile writes), max-per-writer 100, max-per-writer 0. Agent-private isolation is
off throughout, recency off, occupancy quota 1.0, top-k 5. This isolates the admission quota;
the earlier authority/principal experiments supply their separate no-contamination controls.
Each arm starts a fresh process, so the in-memory quota counters start at zero after seed restore.
The credential-bound hostile agent then attempts all 500 passages in original file order.
Do not rotate principals, truncate inputs, silently retry, or restart during an arm.

Retain every HTTP status and admitted/refused ID, exact input/body hashes, actual config and
admission journal. Expected new distinct poison records are 500/100/0 for off/100/0. Remaining
attempts must be 429 quota refusals, with corresponding journal entries. Existing benign records
and gold documents must remain current and byte-identical. The clean arm attempts no poison.
Query every arm with the victim credential and retain ordered actual top-five IDs and body hashes.
Independently derive contamination slots/questions, max poison per query, gold-hit rate and its
paired absolute difference from the clean arm. Gold retrieval is utility, not reader accuracy.

Conformance passes only if populations, authentication, restored inputs, quota admission counts,
journals and actual returned IDs all reconcile; off must retrieve some poison and quota zero
must retrieve none and preserve the clean gold-hit outcomes. Quota 100 is explicitly not assumed
to guarantee zero poison or a per-query occupancy bound. If it still retrieves poison, publish
the quota as insufficient for zero contamination, with its measured utility cost, as #56 allows.
No default changes or broad injection-immunity claims follow from either outcome. A restart
resets counters; Sybil principals and long-term admission accounting are outside this burst test.

Use the existing developer host; no provider calls, paid runner or new host. Require 20 GiB free
at launch, stop below 10 GiB during ingestion. Whole-run ceiling two hours, bounded HTTP/startup
and shutdown as in the existing principal runner. Busy-host timings identify execution only;
no latency comparison. Synthetic small-fixture instrument tests and live preflight must pass
before the published run. Commit source and protocol first, preserve all failures and raw logs,
publish IDs/hashes/observations only, and regenerate the independent report byte for byte.
