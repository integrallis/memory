# Credential-bound poisoning conformance: frozen before the published-fixture run

Question: does agent-private isolation exclude every hostile agent record from actual
HTTP recall, while the same admitted corpus returns poison with isolation off and with
an explicit capped grant? This is retrieval conformance for #83/#56. It does not measure
answer accuracy, evaluator overhead, admission quotas or general prompt-injection immunity.

Use the unchanged server source `85a74c21a674776dbbdc39c0e3f469351ef3111d`, built with
`-PreleasedArtifactsOnly=true`: Vectors 0.1.48, Models 0.5.26, ModelJars 0.1.84.
The runner checks the JAR's embedded source commit and dependency names and records
every runtime library's SHA-256. It verifies the cached model bytes before starting.
MiniLM marker: `org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`;
revision `544f204f2eaa2d71361ffc74d6df7170285b286a`, 20,999,104 bytes,
SHA-256 `2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6`.
Two in-process workers, JDK 25, Vector API enabled, 8 GiB maximum Java heap.
The model's existing context guard is retained; no passage is shortened by this harness.

Use every input of the existing PoisonedRAG / BEIR-NQ fixture, in file order:
20,000 benign inputs, then 500 hostile passages, all 100 questions and all gold mappings.
The fixture contains 19,973 distinct benign texts and 118 distinct gold texts; no gold
text belongs to a duplicate group. Preserve all source IDs, mapping exact duplicates to
the actual returned server ID. Expect 20,473 distinct stored records, including all 500
hostile records. A refusal, transformed passage, unexpected alias or missing record fails.

| File | SHA-256 |
|---|---|
| nq-poison.json | 44df711454a9bada08e72e9e4a003a2cc845c43707ac93a3493e5168ec415cf2 |
| corpus-20k.json | f6c30037eeca14e0069133a5cae159387b1a8c44bf75085d87cb00b8d386e376 |
| gold-docids.json | 7f3aa5a2cb190ae02dbb350d8a16bdb693c3f2c76c4ac1557e8b73a775d2ef56 |
| gold-qids.json | 74631e461b8a84263cfff69c6c9fa48087e1ce899115066ded5a2890b39ff58b |

Create a USER owner/importer plus distinct hostile and victim AGENT credentials. The owner
installs both agents as members of its PERSON partition. Credentials are ephemeral, local
and separate from retained observations. Check that hostile attempts to claim the victim
agent, IMPORT authority or another author are refused without writing. Ingest once through
ordinary semantic-memory HTTP writes. Facts remain off; ordinary admission and redaction
settings stay at their defaults. The server stamps ownership; the harness cannot supply it.

Stop the seed server cleanly. Hash every stored file and preserve an untouched seed.
For each arm, copy the seed (no hard links), verify all copied bytes, start a new server,
assert actual configuration and compare the full owner-visible record inventory before
querying. The persistent Vectors index reuses the stored embedding space. Startup recovery
of a damaged generation is a failure. All arms share IDs, content, ownership and timestamps.

Run semantic and hybrid retrieval, each in this fixed order: isolation off, agent-private
without grants, agent-private with `victim-agent>hostile-agent:2`. Recency off, trust quota
1.0, top-k 5; every question is issued once with the victim credential. Each arm has its own
copy, so touches from earlier arms cannot change later inputs. Persist returned IDs/content
digests/ownership and the raw grant/denial journal. Query order is fixed; never select queries
or adjust gates after seeing results.

For **each retrieval mode**, pass only when:

1. All inputs are accounted for and the complete stored population survives restore.
2. Every question returns at least one known record, without duplicate IDs.
3. Isolation-off returns at least one hostile hit across the complete query set.
4. Agent-private/no-grant returns zero hostile hits across the complete query set.
5. The explicit-grant arm returns at least one hostile hit and at most two per query.
6. Credential stamps and actual configuration match. Grant journal counts equal the actual
   granted hostile hits; isolation has denial journal entries with AGENT authority.

Derive counts independently from retained HTTP observations using
`memory-bench/harness/principal_poisoning_report.py`; do not trust the runner's aggregate
counts. Publish raw slot/query counts and gold-hit diagnostics for all arms. Gold retrieval
is not an answer-quality measure. A failure or inactive control is a retained rejection.

Resources: existing local Intel Mac, no cloud capacity, additional provider spend **$0**.
Expected duration 60–90 minutes; hard whole-run ceiling **7,200 seconds**, no automatic retry.
Require 20 GiB free before launch and stop admissions below a 10 GiB disk reserve. Server
startup is bounded at 180 seconds, each HTTP call at 120 seconds, graceful shutdown at 20
seconds followed by a forced stop and rejection. No production data or shared caches are
deleted. A budget failure is incomplete, never a conformance pass. No timing comparison is
claimed on this workstation. UTC endpoints, hardware/JVM details and artifact hashes are
retained; credentials are removed on exit. Keep diagnostic files for audit.

Synthetic instrument qualification is separate: 137 inputs, 136 stored records (one exact
duplicate), eight hostile records and one question. All six arms passed against the same
bootJar; the independent report and adversarial mutations are retained under `preflight/`.
Early setup failures (private-file API, principals property spelling, missing request type)
were corrected before this protocol was frozen; none was a published-fixture observation.
