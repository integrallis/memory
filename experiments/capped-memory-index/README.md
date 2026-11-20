# Capped MEMORY.md index (#135)

**Frozen:** 2026-11-18
**Issue:** #135

## Hypothesis

At N* entries, MEMORY.md exceeds a reader's context budget. Capping MEMORY.md to N*
entries plus overflow pages keeps the projection loadable while preserving every
concept's linkability under OKF --strict.

## Decision rule

- Ships when OKF strict finds no orphans on a fixture with capped and uncapped renders
  of the same scope.
- Selection rule (BY_ID vs MOST_RECENT) chosen by a retrieval-parity measurement:
  questions answerable from the capped index versus the store's recall at matched k,
  on a LongMemEval-S subset (measurement pending).

## Kill criteria

- OKF --strict finds any orphan on the capped render.
- Default-cap render loses > 2% answerable questions vs uncapped at matched k.

## Arms

| Arm | Selector | Notes |
|-----|----------|-------|
| 0 | BY_ID, unlimited | Baseline (today) |
| 1 | BY_ID, capped at N* | Stable order, deterministic |
| 2 | MOST_RECENT, capped at N* | Most recently recorded first |
| 3 | MOST_RECALLED, capped at N* | Requires access-count tracking; future |

N* = floor(0.10 × reader_context_tokens / 66.4).

## Metrics

- OKF strict orphan count on capped vs uncapped
- Retention: fraction of questions answerable from capped index vs uncapped
- Token count of MEMORY.md alone
- Page count of overflow files

## Configuration

- `ProjectionPolicy.maxMemories`: 0 = unlimited, N > 0 caps at N entries
- `ProjectionPolicy.selector`: BY_ID | MOST_RECENT
- Default: `ProjectionPolicy.unlimited()` (backward compatible)

## Algorithm

1. Sort current records by the chosen selector.
2. Keep the top `maxMemories` in MEMORY.md.
3. Overflow goes to `MORE-0.md`, `MORE-1.md`, etc., each with at most `maxMemories` entries.
4. Each page links to previous and next.
5. MEMORY.md links to `MORE-0.md` with a "More memories" line.
6. Every record file (`.md`) is still generated; only the index is capped.

## Notes

- The cap affects only MEMORY.md (the index), not the individual record files.
- Existing `Projection.renderTree(List, Optional)` overload delegates to the new overload
  with `ProjectionPolicy.unlimited()`, so all existing code is backward compatible.
- `ProjectionWriteBack` and `OkfExport` need no changes unless they want to opt into capping.
