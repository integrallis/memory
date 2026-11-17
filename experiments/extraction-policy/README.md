# Extraction policy arms: salience guidance and speaker attribution (#269)

**Frozen:** 2026-11-16
**Issue:** #269

## Hypothesis

Salience guidance ("extract only what is worth remembering" vs "extract every factual claim")
reduces claim count by at least 25% without dropping judged accuracy outside the error interval.
Speaker attribution (`assertedBy` metadata) improves knowledge-update accuracy when assistant
claims are discounted.

## Decision rule

- Salience: `worth-remembering` becomes default if judged accuracy not down outside interval on
  any dataset and claim count drops >= 25%. If accuracy rises outside interval on two datasets,
  default regardless of count. Otherwise `all` stays.
- Attribution: `record` ships on (provenance with no behaviour change). `discount` ships on only
  if `knowledge-update` rises outside interval and `single-session-assistant` not down outside it.

## Kill criteria

- Salience drops accuracy by > 2% on any dataset.
- Attribution `discount` drops `single-session-assistant` accuracy by > 2%.
- Claim count reduction < 10% (not worth the complexity).

## Arms

| Arm | Salience | Attribution | Notes |
|-----|----------|-------------|-------|
| 0 | ALL | OFF | Baseline (current default) |
| 1 | WORTH_REMEMBERING | OFF | Salience alone |
| 2 | ALL | RECORD | Attribution metadata only, no trust change |
| 3 | WORTH_REMEMBERING | RECORD | Both together |
| 4 | ALL | DISCOUNT | Trust discounting on assistant claims (session path) |
| 5 | WORTH_REMEMBERING | DISCOUNT | Both together with discount |

## Metrics

- Judged accuracy on LongMemEval-S (per question type)
- Claim count per document / transcript
- Claim precision against gold evidence turns
- Stored records per 1,000 turns

## Data sources

- LongMemEval-S (n=200), per question type
- MemoryAgentBench Conflict_Resolution
- LoCoMo (salience only; no attribution since only human speakers)

## Configuration

- `AdmissionSettings.extractionPolicy.salience`: ALL | WORTH_REMEMBERING
- `AdmissionSettings.extractionPolicy.attribution`: OFF | RECORD | DISCOUNT
- Budget-matched: tokens within 5% across arms (#79)

## Notes

- The salience switch changes the extraction instruction (LlmFactExtractor / LocalFactExtractor).
  The instruction hash (#55) includes the salience value so records say which policy built them.
- Attribution `record` adds `assertedBy` metadata to extracted facts. For the document path,
  `assertedBy=document`. For the session path, it would be `user`, `assistant`, `tool`.
- Attribution `discount` stores assistant-originated claims at REPORTED trust. This requires
  the session path where speaker roles are known. The document path has no roles.
- Arms 4 and 5 require session-path attribution which is not yet fully wired. This protocol
  documents the design; measurement happens when both paths carry attribution.
