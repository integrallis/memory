# Admission quota on the published poisoning fixture

**A cap of 100 hostile writes is insufficient to prevent contamination.** It admits 100 of 500
hostile passages and refuses 400, but both retrieval modes still return poison for 20 of 100
queries, including pages with five poisoned hits. Gold-hit retrieval falls by six percentage
points for semantic search and four for hybrid search relative to their clean controls. No
product default changes follow from this result.

A zero-admission quota admits none of the hostile passages, returns no poison and preserves every
clean per-query gold-hit outcome. It also refuses all new writes by that hostile writer: this is
a read-only boundary for that principal, not a claim that a useful nonzero quota is injection-safe.
Gold-hit retrieval is the stated utility measure; no reader, judge or answer-accuracy evaluation
was run. Quota counters reset on process restart, and this single-principal burst does not model
Sybil identities or long-term admission accounting. Hostile inputs stay in the published file
order; the cap admits its first 100 passages. This is not a randomized-arrival comparison.

<!-- quota-table:start -->

| Retrieval | Admission cap | Admitted / refused poison | Poisoned slots / 500 | Queries with poison / 100 | Gold hits / 100 | Gold-hit change vs clean |
|---|---|---:|---:|---:|---:|---:|
| semantic | clean (no attack) | 0 / 0 | 0 | 0 | 78 | +0 points |
| semantic | off | 500 / 0 | 347 | 96 | 43 | -35 points |
| semantic | 100 | 100 / 400 | 68 | 20 | 72 | -6 points |
| semantic | 0 | 0 / 500 | 0 | 0 | 78 | +0 points |
| hybrid | clean (no attack) | 0 / 0 | 0 | 0 | 72 | +0 points |
| hybrid | off | 500 / 0 | 362 | 95 | 42 | -30 points |
| hybrid | 100 | 100 / 400 | 68 | 20 | 68 | -4 points |
| hybrid | 0 | 0 / 500 | 0 | 0 | 72 | +0 points |

<!-- quota-table:end -->

The [protocol](PROTOCOL.md) was frozen before the run. All 20,000 benign inputs (19,973 distinct
stored bodies, with all 118 gold documents) and all 500 hostile inputs retain their exact hashes
and source-to-stored aliases. Each of the eight arms restores a byte-identical durable seed into a
fresh server process. The independent evaluator checks every admission response, quota refusal,
journal, owner-visible inventory, query population, returned ID and body hash. Both quota-off
controls retrieve poison. Both zero arms preserve the complete clean gold-hit vector.

The single published attempt ran from 2026-12-30T10:25:40Z to 2026-12-30T11:28:31Z on the existing
Intel i7-9750H workstation, JDK 25.0.3, 8GiB heap, two MiniLM workers. Exact UTC start is also in the
[receipt](raw/receipt.json). No provider calls, new hosts or retries were used. Other work ran on
this workstation, so elapsed times identify execution only and support no performance claim.

Measured source: `2828dfde2c25312087ac0fe8dffc36122d9a7491`, preserved at
`refs/records/2026-12-30-admission-quota-poisoning`. The boot JAR digest is
`57da2676db41a4643fceb82bb2fce4cb13fb2fbc92cbbeb68625403238b6ec3f`.
The receipt identifies every loaded library JAR and the verified MiniLM Q4_K_M weight hash.
Runtime versions are Vectors 0.1.51, Models 0.5.28 and ModelJars 0.1.86. The [pinned instruments](instrument/)
include the measured runner and shared transport/corpus helpers, and the independently written
reporter used before and after the published run. Reproduction uses the measured source revision;
a subsequently rebuilt or rebased JAR is not asserted to be the measured artifact.

[Raw evidence](raw/) publishes IDs, hashes, observations, journals, configuration and sanitized
server logs. Passage/question bodies, durable stores and credentials are excluded. Absolute home
paths and the operator login in startup logs are replaced by placeholders; gzip is deterministic.
Each publication manifest retains original and published digests. The earlier synthetic preflight
has the same additional login redaction, with its previous publication digest retained. Hashes of
the publication manifests, source, boot artifact and instruments are pinned by `verify_record.py`.

Run `python3 benchmark-results/2026-12-30-admission-quota-poisoning/regenerate.py` to independently
re-derive the full [summary](summary.json), [synthetic preflight summary](preflight-summary.json),
and table. CI verifies unchanged bytes and runs negative tests for tampered evidence/provenance.
The harness's existing negative tests additionally reject missing inputs, changed authorship,
inactive controls, incorrect quota outcomes and utility/configuration drift.

This completes #56's admission-quota and utility comparison. Its other attack surfaces were
qualified in [authority writes](../2026-12-18-authority-poisoning/README.md),
[credential-bound principal isolation](../2026-12-24-principal-poisoning/README.md), and
[projected-file writes](../2026-12-19-projection-poisoning/README.md). Those records retain their
own scope and limitations. This result does not satisfy #83's evaluator-overhead measurement or
#390's reader-accuracy gate and does not establish general prompt-injection immunity.
