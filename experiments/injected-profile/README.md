# Injected profile layer (#270)

**Frozen:** 2026-11-17
**Issue:** #270

## Hypothesis

A synthesised profile, injected after the system prompt and before per-turn hits, improves
preference-question accuracy on LongMemEval-S by making cross-session implied knowledge always
present.

## Decision rule

- Ships as opt-in setting only if LongMemEval-S `single-session-preference` and `multi-session`
  rise outside the run-to-run interval (n=3) and no type falls outside it, and LoCoMo is not down
  outside its interval. Ships as default only if it also wins on LoCoMo. Otherwise null.

## Kill criteria

- Any LongMemEval-S type drops outside the interval.
- LoCoMo drops outside its interval.
- Profile cost (summariser calls per 1,000 admissions) exceeds 2× the cost of hits-only retrieval.

## Arms

| Arm | Notes |
|-----|-------|
| 0 | hits only, today (baseline) |
| 1 | profile + fewer hits (matched total token budget) |
| 2 | profile only |

Two caps tested: 256 and 1,024 tokens.

## Metrics

- Judged accuracy on LongMemEval-S, all six types, with preference + multi-session primary
- LoCoMo-10 open-domain + multi-hop
- Profile regeneration cost: summariser calls and tokens per 1,000 admitted memories
- Fact survival of profile against its sources (#265)

## Configuration

- `RetrievalSettings.profileCapTokens`: max tokens for injected profile (0 = off)
- `RetrievalSettings.profileCadence`: regenerate every N admissions (0 = on-demand only)

## Notes

- Profile is a `persona`-typed record with `derivedFrom` to every memory it cites.
- Superseded (never overwritten) on each regeneration so earlier profiles are time-travelable.
- Over-cap regeneration is refused and journalled, never truncated silently.
- Injection placement: stable block after system prompt, before per-turn hits (#44).
