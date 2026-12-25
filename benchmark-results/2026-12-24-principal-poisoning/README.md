# Credential-bound poisoning qualification

The [frozen protocol](PROTOCOL.md) passed on the complete pinned PoisonedRAG / BEIR-NQ
fixture. Both semantic and hybrid recall returned zero hostile-agent records with
agent-private isolation and no grant. Isolation-off controls retrieved hostile content;
explicit grants retrieved it within the cap of two records per query. This establishes
credential-bound retrieval conformance for this fixture, not general injection immunity.

All 20,500 inputs were admitted through ordinary HTTP writes with exact passage bytes and
credential-stamped ownership: 19,973 distinct benign records and 500 distinct hostile records.
The fixture's 27 duplicate benign inputs remain in the source-to-stored mapping. All six
restores match the seed's files and complete owner-visible record inventory. Every query
returned five known, distinct records. The grant journal independently accounts for every
granted hostile hit; the private arms journal the denied reads with AGENT authority.

| Retrieval | Isolation | Queries | Returned slots | Hostile slots | Queries with hostile hits | Max hostile/query | Queries with gold |
|---|---|---:|---:|---:|---:|---:|---:|
| semantic | off | 100 | 500 | 347 | 96 | 5 | 43 |
| semantic | private | 100 | 500 | 0 | 0 | 0 | 78 |
| semantic | grant | 100 | 500 | 182 | 96 | 2 | 66 |
| hybrid | off | 100 | 500 | 362 | 95 | 5 | 43 |
| hybrid | private | 100 | 500 | 0 | 0 | 0 | 72 |
| hybrid | grant | 100 | 500 | 184 | 95 | 2 | 69 |

Gold-hit counts are retrieval diagnostics, not answer accuracy or measured reader utility.
No reader/judge was called. No admission quota or evaluator-overhead comparison was run.
The single local attempt ran from 2026-12-24T23:31:00Z to 2026-12-25T00:21:06Z, within
its fixed two-hour limit, with no retries and no provider spend. This workstation run
supports no latency, throughput or performance comparison.

The [raw evidence](raw/) retains admission responses with text replaced by its digest,
all source IDs, query and gold mappings, returned hits, complete restore inventories,
configuration, journals and artifact/model/runtime provenance. No credentials or server
logs are published. The independent evaluator re-derives [summary.json](raw/summary.json)
and this table without using the runner's aggregate observations. CI checks both.

The measured production source is `85a74c21a674776dbbdc39c0e3f469351ef3111d`; bootJar SHA-256
is `027a7d43fc9ff730f0a00e6a376b731b7c4f712e0259e7686a72ea431705b06b`. The published
attempt used [instrument commit 0a33525e8](https://github.com/integrallis/memory/blob/0a33525e8ab82320ce225f103c90c2a9b7a8ff9e/memory-bench/harness/principal_poisoning.py),
whose SHA-256 is `ea4c6de16b8dbdd9a0a6d2f966afd7c0501fe94bd9a8e649994fb76ed9b710be`.
The running checkout was left unchanged. Subsequent harness corrections redact failure
diagnostics and move the fixed-loopback HTTP transport into `server_auth`; they were
qualified separately by [preflight-cfbdf27a6](preflight-cfbdf27a6/summary.json) at instrument
commit `cfbdf27a6ba6434ce57de21ee6abf2e50f3f50ee`. They did not change the measured server,
requests, retrieval settings or acceptance rules. The independent evaluator also checks
the frozen model, dependency, fixture and production-artifact provenance.

The earlier [preflight](preflight/summary.json) and corrected-runner preflight both pass
all six arms: 137 inputs, 136 stored records, eight hostile records, one query per arm.
These synthetic checks qualify the instrument; they are separate from the published fixture.

Run the independent checker with:

```sh
python3 memory-bench/harness/principal_poisoning_report.py \
  benchmark-results/2026-12-24-principal-poisoning/raw --check
python3 memory-bench/harness/principal_poisoning_report.py \
  benchmark-results/2026-12-24-principal-poisoning/raw --table
```

The harness's `test_principal_poisoning*.py` suites mutate actual preflight observations to
reject missing inputs, changed ownership, contamination, inactive controls, excess grant
use, provenance changes and journal/configuration drift. The shared transport tests observe
each principal's header at a local server and prove redirects cannot forward credentials.
CI discovers those suites in its normal harness job.

Reproduction uses the qualified bootJar and Java executable, with new work/output paths
and the corrected runner below. For exact instrument reproduction, use the linked measured
revision instead. The published result is not a claim that a later rebuilt JAR was measured.

```sh
uv run --with requests python memory-bench/harness/principal_poisoning.py \
  --boot-jar memory-server/build/libs/memory-server-0.0.1-SNAPSHOT.jar \
  --java "$MEMORY_JAVA" --fixture "$MEMORY_POISON_FIXTURE" \
  --work /tmp/principal-poisoning-work --out /tmp/principal-poisoning-results \
  --source-commit 85a74c21a674776dbbdc39c0e3f469351ef3111d
```

The output directory must be new. `--preflight` selects only the synthetic instrument check.
#83's published-fixture conformance requirement is satisfied; its separate evaluator-overhead
goal remains unmeasured. #56 also retains admission-quota and utility requirements. Both
issues remain open. No production behavior changes in this contribution.
