# Keep the source: durable source layer with span citations (#266)

**Frozen:** 2026-11-18
**Issue:** #266

## Hypothesis

Storing the raw source text alongside extracted facts enables verification and search
against the original text. A source channel fused with facts improves recall on questions
whose answer is present in the text but missed by extraction.

## Decision rule

- Source layer ships as storage (for verification and dreaming) regardless of channel result.
- Source channel ships only if it beats facts-only on at least two of three datasets
  (LongMemEval-S, MemoryAgentBench, HotpotQA) outside the run-to-run interval (n=3).
- Source expansion (a hit on a fact pulls its span) is a separate arm; whichever wins
  becomes the default if it beats facts-only on two datasets.

## Kill criteria

- Any dataset drops outside the interval vs facts-only baseline.
- Storage cost > 2× facts-only (measured on pilot n=1000).
- Source channel brings back the noise fact extraction was meant to remove.

## Arms

| Arm | Description |
|-----|-------------|
| 0 | Facts only (today, baseline) |
| 1 | Source only (facts off, chunk baseline) |
| 2 | Facts + source channel fused |
| 3 | Facts with source expansion |

## Metrics

- Judged accuracy on LongMemEval-S (all six types)
- MemoryAgentBench Conflict_Resolution single-hop and multi-hop
- HotpotQA recall@k and MRR (retrieval-only)
- Storage cost: records per document, bytes per document

## Configuration

- `AdmissionSettings.sourceLayer`: true | false (default false)
- When true, extracted facts carry `sourceId` metadata and a `[from, to)` span
- Source records are type `source`, not recalled by default, erasable with segment

## Data model

- `SourceSpan(String sourceId, int from, int to)` — character offsets into the source text
- `SourceSpan.covers(sourceText, subText)` — verifies the span contains the claimed text

## Notes

- The source channel and validator are follow-up work not yet implemented.
- This protocol ships the data model; the channel and expansion arms need additional
  retrieval wiring.

## Status (2026-11-24)

The storage half ships (PR for #266, this branch): the `source` type, the server writing a source
per extraction under `memory.server.admission.source-layer`, citations (`sourceId`, `sourceSpan`
when the fact's text is in the source verbatim), recall hiding the type unless named, the read-only
`memory_source_search` tool, immutability, erasure with the segment. The switch added by PR #426
did nothing before this. The source channel (`memory.server.retrieval.source-channel`) and the span validator
(`validation.validator=source-span`) followed in the next PR, both off by default. No arm has run,
and the decision rule above is unchanged.
