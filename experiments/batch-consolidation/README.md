# Batched n-to-1 consolidation and grouped-per-session extraction (#72)

> **Amendment, 2026-12-02 (not part of the frozen protocol below).** The code these arms ran on
> was deleted in #456: `MemoryStore#batchAdmit`, `BatchAdmissionDecision`,
> `AdmissionSettings.groupedPerSessionExtraction` and `FactExtractor#extractBatch`. `batchAdmit`
> never wrote a merged record and the grouping flag had no reader, so no arm here can run on the
> current tree. Rebuilding the feature is tracked in #72. The protocol text below is unchanged.

**Frozen:** 2026-11-15
**Issue:** #72

## Hypothesis

Grouped-per-session extraction (one model call per session vs one per turn) and batched
store/skip/update/merge admission reduce hosted calls and stored-record count at equal or better
accuracy.

## Decision rule

- Equal or better accuracy at fewer stored records and fewer hosted calls per 1,000 turns: adopt.
- Within error interval with no efficiency gain: null, per-turn stays.
- Down on accuracy without efficiency compensating gain: reject.

## Kill criteria

- Grouped extraction drops recall of per-turn details > 2%.
- Batched admission produces incorrect merge sets (> 1% false merge rate).
- Hosted calls reduction < 10% (not worth the complexity).

## Arms

| Arm | Extraction | Admission | Notes |
|-----|-----------|-----------|-------|
| 0 | Per-turn | Per-turn (single admit) | Baseline |
| 1 | Grouped-per-session | Per-turn | Tests extraction grouping alone |
| 2 | Per-turn | Batched (heuristic) | Tests batch admission alone |
| 3 | Grouped-per-session | Batched (heuristic) | Both together |

## Metrics

- Accuracy on LongMemEval-S, LoCoMo (judged)
- `stored_records` per 1,000 turns
- `hosted_calls` per 1,000 turns (extraction + admission)
- `merge_false_positive` rate (facts merged that should stay separate)

## Data sources

- LongMemEval-S (n=200)
- LoCoMo cross-session subset (n=300)

## Configuration

- `AdmissionSettings.groupedPerSessionExtraction`: false | true
- `MemoryStore.batchAdmit(candidates, embeddings, settings, governor, now)`
- Budget-matched: tokens within 5% across arms (#79)

## Reproduce

```
./gradlew :memory-bench:run -PbenchArgs="--suite batch-consolidation --arms 0,1,2,3"
```

(Runner does not yet exist; harness code is in `memory-core` module.)

## Notes

- The batched admission heuristic currently merges candidates with identical content hash.
  A learned model may override per-candidate decisions.
- Grouped extraction is a setting on `AdmissionSettings`; the actual session grouping
  must be implemented at the ingestion layer (MemoryApiController or facade).
- The existing `FactExtractor.extractBatch()` API already supports batch extraction
  for shared-prefix models (#32); grouped extraction is a separate concern about
  when to call the extractor.
