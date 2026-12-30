# #278 / C12: collateral retention on paired LongMemEval-S histories

Frozen before implementation and outcomes, 2026-12-30. No model calls, hosted services or
provisioned compute. This is a source-provenance and forgetting experiment, not answer accuracy
or extraction quality. Functional synthetic unit tests qualify the instrument separately.

## Why this additional population

The native LongMemEval-S mapping gives each question its own partition; its collateral population
is empty. An input-only audit of the pinned file found 500 questions, no identical complete
histories, and eight session IDs used as gold evidence by two questions. Those question pairs
share all their gold turns, so forgetting either supplies no independent retained gold. The
MemoryAgentBench rearrangement previously measured does not satisfy the requested LongMemEval-S
criterion. No retrieval, promotion or forgetting outcome was inspected in this audit.

This experiment explicitly combines pairs of published histories into test partitions. Pairing
is artificial, like the scripted forget; it is not a claim that the histories describe the same
person or a natural multi-question conversation. Questions, gold labels and source words remain
the published LongMemEval-S data. No new question or answer is authored. Report the result as
**paired-history LongMemEval-S**, never as the native benchmark score.

## Inputs and mapping

- LongMemEval-S: existing pinned cache `longmemeval-s.json`, SHA-256
  `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`.
- LoCoMo-10: existing `locomo10.json` cache and loader, SHA-256
  `79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4`.
- Preserve the existing eligibility rule: normalized answer at least three characters and
  present literally in at least one annotated gold turn. This excludes nonliteral/implicit
  answers; report eligible and excluded counts.
- For LongMemEval-S, shuffle eligible histories in file order with Java `Random(267)`. Let
  N = ceil(0.1 * eligible histories). The first 2N shuffled histories form N adjacent pairs.
  First member: forget target. Second member: collateral control. Refuse insufficient inputs.
  Every target/control question is used once. No outcome-based replacement or exclusions.
- Keep both full histories in each pair, in member/file order. Prefix source identifiers with
  the original question ID, preserving text and timestamps. A partition/session is deliberately
  shared within the pair. Record both original question IDs and the entire mapping digest.
  Serving time is the later question time, raised to the latest source time if necessary.
- LoCoMo uses its existing native conversation mapping, seed267 and 10% sampling. It runs at
  this same source commit to recheck the other dataset in C12.

## Arms and execution

Use the real `WorkingMemorySessions` append, extract/stage, promote and `forgetTurn` path in
`DerivedLeakSweep.measureSessionFacts`, unchanged. The scripted extractor emits one fact per
source turn, naming that turn. Existing admission defaults (including deduplication), feature-hash
embedder, record validity and all-current-facts inspection stay unchanged. Run `session-facts:off`
and `session-facts:retire-exclusive`, tier label `server` only (these arms create no tier).
Forget every gold turn of the target; forget no control gold ID deliberately. Duplicate source
words may deduplicate at admission; any resulting loss is counted, not filtered away.

Run on local JDK25 with at most two Gradle workers and a 4GiB Java heap. Record source/protocol,
input, runtime dependency hashes, UTC times, OS/JVM/CPU/memory baseline and raw log. Other local
work may run concurrently: wall time is operational context only, no latency/throughput claim.
Hard runtime budget7200s checked before segments; if exceeded, retain the log as stopped and
report no verdict. Refuse dirty source, input hash mismatch and an existing output/log.

## Metrics and decision rule

Report each dataset and arm separately: sampled targets, gold turns forgotten/not found,
exclusive/all-answer leaks, collateral population, collateral present before forgetting, raw
collateral losses with every loss breakdown, promoted/retired/flagged/untouched facts.

**Pass C12 on this controlled population** only when all hold for each dataset:

- Both arms complete the exact frozen mapping and all targets; no missing turn.
- The off control has exclusive leaks greater than zero (the experiment exercises the defect).
- The retire-exclusive arm has zero exclusive leaks and zero raw collateral losses.
- Both arms have a nonzero collateral population with every collateral answer present before
  forgetting. For the paired population, both counts must equal N.

Missing data, incomplete output or a failed sensitivity/population condition gives **no verdict**.
Any remaining violation is **fail**. Preserve all failures; do not change sampling, thresholds,
dedup settings or loss denominators after seeing outcomes. The older amended loss metric may be
reported for context but cannot replace the raw zero-loss gate here. This establishes only
forget-cascade behavior with a scripted extractor, not summarization, model accuracy or a new
default policy. Native unpaired LongMemEval-S still has no collateral population.

Before issue closure, link the paired-population limitation and the LoCoMo result explicitly;
do not represent this as a natural shared-history test or as evidence for #267's judged gate.
