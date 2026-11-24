# Grounded extraction and evidence-typed update gate (#70)

**Frozen:** 2026-11-17
**Issue:** #70

## Hypothesis

A grounding rule ("only claims present in the source text") reduces false claim count
without hurting judged accuracy. An update gate that requires an explicit update signal
before superseding improves knowledge-update accuracy by preventing silent overwrites.

## Decision rule

- Grounding: ships when claim count drops >= 10% and CR headline accuracy not down outside
  interval (n=3).
- Update gate: ships when LongMemEval knowledge-update accuracy rises outside interval.
- Both ship together as one feature set because they modify the same extraction path.

## Kill criteria

- Grounding drops CR headline accuracy by > 2%.
- Update gate drops LongMemEval knowledge-update accuracy by > 2%.
- Claim count reduction < 5% (not worth complexity).

## Arms

| Arm | Grounding | Update gate | Notes |
|-----|------------|-------------|-------|
| 0 | OFF | OFF | Baseline (current default) |
| 1 | ON | OFF | Grounding alone |
| 2 | OFF | ON (0.75) | Update gate alone |
| 3 | ON | ON (0.75) | Both together |

## Metrics

- Judged accuracy on LongMemEval-S (all six types, with knowledge-update as primary)
- CR headline accuracy
- Claim count per document / headline
- Claim precision against gold evidence turns
- Supersession rate per 1,000 admitted claims

## Data sources

- LongMemEval-S (n=200)
- CR headline set
- LoCoMo-10 (open-domain/multi-hop)

## Configuration

- `AdmissionSettings.extractionPolicy.grounding`: OFF | ON
- `AdmissionSettings.updateGate`: true | false
- `AdmissionSettings.updateGateThreshold`: default 0.75 (cosine)
- Budget-matched: tokens within 5% across arms

## Notes

- The update gate fires on `(subject, predicate)` matches where the candidate lacks
  `updateSignal=true` metadata. The metadata is set by extraction when the text contains
  an explicit update signal (e.g., "now", "recently changed to").
- A `PossibleUpdate` is admitted, stored, and routed to review; the incumbent keeps its
  validity.
- The grounding rule changes the extraction instruction (LlmFactExtractor). When grounding
  is ON, the model is asked to emit only claims whose text is present in the source; when
  nothing is salient, the model should emit nothing.

## Status (2026-11-24)

Only the update gate is built (PR #423): `AdmissionSettings.updateGate` with a measured cosine
similarity against the incumbent's stored vector and the `updateSignal=true` metadata signal.
Grounded extraction (arms 1 and 3) is not implemented; the `GroundingPolicy` placeholder that
shipped nothing was removed from the API until the extractor change exists, test-first. No arm has
run; the decision rule above is unchanged.
