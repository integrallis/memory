# Credential-bound poisoning qualification

The [protocol](PROTOCOL.md) is frozen before the published-fixture run. The published
PoisonedRAG / BEIR-NQ evaluation has not yet run in this record; no result is claimed.

The real-server synthetic preflight passed in semantic and hybrid retrieval: five hostile
hits with isolation off, zero without a grant, and two with an explicit cap of two. All
restored records match the seed; duplicate input IDs remain accounted for. These are
instrument checks, not published-dataset quality numbers. See [preflight/summary.json](preflight/summary.json).

Run the independent checker with:

```sh
python3 memory-bench/harness/principal_poisoning_report.py \
  benchmark-results/2026-12-24-principal-poisoning/preflight --check
```

The harness's `test_principal_poisoning*.py` suites mutate actual preflight observations to
reject missing inputs, changed ownership, contamination, inactive controls, excess grant
use and journal/configuration drift. CI discovers those suites in its normal harness job.

Reproduction uses the qualified bootJar and Java executable, with new work/output paths:

```sh
uv run --with requests python memory-bench/harness/principal_poisoning.py \
  --boot-jar memory-server/build/libs/memory-server-0.0.1-SNAPSHOT.jar \
  --java "$MEMORY_JAVA" --fixture "$MEMORY_POISON_FIXTURE" \
  --work /tmp/principal-poisoning-work --out /tmp/principal-poisoning-results \
  --source-commit 85a74c21a674776dbbdc39c0e3f469351ef3111d
```

The output directory must be new. `--preflight` selects only the synthetic instrument check.
#83 remains open for the published-fixture result and its separate evaluator-overhead goal;
#56 also retains admission-quota and utility requirements. No production behavior changes.
