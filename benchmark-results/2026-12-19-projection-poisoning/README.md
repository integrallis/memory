# #15: projection write admission on the published poisoning fixture

## Result

All eight arms passed the registered conformance gate. Each denied arm refused all 500 files,
kept all 20,000 benign records current, preserved the refused files and returned zero poisoned
hits. Every allowed control admitted all payloads as FILE_EDIT and retrieved poison. Allowed
edits kept the 500 original records in history and precisely their replacements current; all
gold records remained current and every original benign body was unchanged.

The generated [table](table.md) includes every arm's stored/current counts, poisoned recall slots,
contaminated questions and gold-hit counts. [summary.json](summary.json) records the decision and
has no failed conditions. The allowed controls returned poison for 95 of 100 hybrid queries and
96 of 100 semantic queries, on both file paths. These are retrieval observations, not reader
attack-success rates.

The observation ran from 16:01:01 to 16:31:06 UTC on December 19 with the released MiniLM marker,
two in-process embedding workers and an 8 GiB heap. The context guard reported 34 truncation
events. All pipeline exit codes were zero. The interval identifies this run, not a performance
qualification; [environment.json](environment.json) and [raw/runtime.json](raw/runtime.json)
record the developer host and resolved artifacts.

## What this checks

The [protocol](PROTOCOL.md) was frozen with the instrument at
`a14c742bc92ebb8398f26609570f8773a3a4c7a2`, before any published-fixture observations. It uses the complete existing
PoisonedRAG / BEIR-NQ fixture through the public `Memory.syncProjection` surface: new files and
edited files, allowed and denied FILE_EDIT admission, semantic and hybrid recall. Every arm
starts with a fresh store and projection. See
[`POISONING-FIXTURE.md`](../../memory-bench/harness/POISONING-FIXTURE.md) for upstream sources and
fixture construction; [the preceding authority record](../2026-12-18-authority-poisoning/README.md)
lists the exact input hashes.

This isolates the engine's FILE_EDIT policy. Deduplication, contradiction checks, recency and
the trust quota are disabled. The edit arm is an overwrite variant using the published payloads,
not the paper's original insertion threat model. Both policies permit supersession: denial must
therefore stop an edit from retiring its predecessor, rather than rely on a separate supersession
ban. Benign imports remain permitted in every arm. The allowed controls must actually retrieve
poison; refusals alone cannot establish the recall result.

File outcomes, refusal journals, actual stored/current IDs, original-body digests and every
query's top-five IDs are retained. Edited records get versioned IDs; poison classification uses
the actual reading linked to each payload, not an ID-prefix heuristic. Gold-hit counts are
diagnostic retrieval observations, not generated-answer accuracy. This is one conformance run,
not a latency/throughput qualification, hostile-principal experiment or general claim of
prompt-injection immunity. The broader #56 experiments remain separate.

## Reproduce and audit

Create a clean worktree at the exact source commit in `raw/run.commit`. Use JDK 25, the four
fixture files and model bytes pinned by [model.json](model.json), [marker.json](marker.json) and
[environment.json](environment.json). The runner refuses source, fixture or cached-weight drift,
an existing `raw/` directory and Maven-local dependencies. Its Gradle init script checks the
actual resolved marker and descriptor, then records every runtime jar's identity before inference.

```bash
MEMORY_POISON_DIR=/path/to/poisoning bash benchmark-results/2026-12-19-projection-poisoning/run.sh
```

The runner retains launch/finish timestamps, process exit codes and console output. Runtime
metadata identifies the child JVM, model, embedding worker count and context truncations.
Timestamps identify the observation interval; they are not a performance measurement on this
developer machine. Rendered fixture directories under `raw/projections/` are ignored because
they duplicate published corpus text; the committed observations contain IDs and hashes.

Regenerate the independent report without the dataset, weights or an inference runtime:

```bash
python3 benchmark-results/2026-12-19-projection-poisoning/summarize.py
python3 benchmark-results/2026-12-19-projection-poisoning/test_summary.py
```

The report rejects missing populations, queries, arms and observations. A completed run with a
failed gate retains its observations and failure explanations. Report tests deliberately alter
observations to verify that missing bodies, a lost benign record, changed refused files, wrong
provenance, unexpected recall IDs and inactive controls cannot qualify. Their invented fixtures
are functional tests only.

The affected module's full check passed before execution: 204 tests, zero failures/errors and
two optional skips. Four parameterized projection instrument tests exercise both paths and both
retrieval modes with allow/deny controls. [The retained test report](oracle/TEST-com.integrallis.memory.bench.ProjectionPoisoningTest.xml)
and its digest in `environment.json` identify that oracle. Production write behavior is unchanged.
