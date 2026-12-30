# Local cost-accounting qualification (#79)

All nine complete cells pass the [frozen instrumentation protocol](PROTOCOL.md), with the two
explicit amendments retained. Three questions in each of three fresh replicates for LongMemEval-S,
LoCoMo and MemoryAgentBench produce measured ingestion, search and reader-token columns. The
[generated summary](SUMMARY.md) reports means across the three replicates, including the mean
of per-run search percentiles; these are observations on a busy local machine, not a performance
comparison or a claim about reader quality. No production defaults changed.

The [independent completion-log reconciliation](reconciliation.json) accounts for all 45 successful
local completions, including preflight probes, with per-cell prompt/output token totals identical
to the harness usage counters. Local calls are separated from hosted calls by resolved provider,
not guessed from a model name. All hosted-call counts are measured zero. Reader-token means in
the summary describe the three question prompts; role totals also include probes. Disabled server
extraction, summarization and reranking report zero. Embedding-call/token metering is outside this
LLM call counter; the embedder ran locally and generated no hosted-model charges.

## Source and provenance

Measured source: `2651fcd08f1a813e273aa1c31f4e575a885af8a0`, preserved at
`refs/records/2026-12-30-local-cost-instrumentation`. The runtime server jar was built at
`5011705e5` before subsequent Python-only accounting and LoCoMo scoring corrections; its exact
SHA-256 is retained in every attempt's metadata. Runtime classpath classes/jars, dataset hashes,
model descriptors and weight digests are in `raw/attempt-4`. Dependency pins are vectors 0.1.51,
models 0.5.28 and ModelJars 0.1.86. The reader is Qwen3 0.6B Q4_0, with an 8,192-token context;
the server embeds with MiniLM Q4_K_M and disables generation stages.

The machine was the existing six-core i7-9750H Mac, 32 GiB RAM, JDK 25.0.3. Other local work
ran concurrently. No paid VPS, hosted reader, replayed model answers or substituted observations
were used. LongMemEval and LoCoMo retain complete selected histories; MemoryAgentBench retains
the complete first Accurate_Retrieval sample's 225 window chunks. These small question selections
qualify instrumentation only. LoCoMo uses its explicit native F1 mode, with no invented judge
calls; the default judged mode is unchanged. LongMemEval still exercises a local judge.

## Retained attempts

1. The first run was interrupted after an accounting audit found that probes were omitted from
   call totals. Its successful partial cells and interruption marker remain under `raw/attempt-1`.
2. After the preflight amendment, all LongMemEval cells passed. The first LoCoMo cell failed:
   the small local judge emitted plain text under a required JSON response schema. All failed
   questions and retry logs remain under `raw/attempt-2`; this is not qualified cost evidence.
3. The first invocation after the explicit native-F1 amendment used a nonexistent dataset root.
   It failed before model calls; `raw/attempt-3/campaign.log` retains that attempt.
4. The corrected invocation ran all nine cells from fresh storage. Every question completed,
   every required observation is filled, no source was rejected, and no transport retries were
   needed. This is the only attempt included in the generated decision and summary.

`raw/publication-manifest.json` records original and published hashes. Absolute workspace/home
prefixes were replaced by placeholders and local account names by `<user>`; status files refer to the corresponding published result
hash and retain the original hash. Original files remain in the local audit archive. Reconstructible
server stores are omitted. No outcome, timing or token observation was rewritten. The cost-column
postprocessor is pinned in `cost_columns.py`, with its measured source hash recorded, so later
shared-helper changes cannot silently change this record.

## Reproduce and check

At the measured source ref, provide the pinned public dataset cache and cached model artifacts,
build the runtime described in `run.py`, then run `run.py --help` for its external output and
dataset-root arguments. It refuses a dirty source tree and existing output, binds to loopback,
uses fresh storage and ephemeral credentials, and enforces a one-hour deadline per cell. Preserve
failures; a successful process exit alone is insufficient. The protocol and amendments fix the
question selections and configurations before execution.

The retained record regenerates without running a model:

```bash
python3 benchmark-results/2026-12-30-cost-instrumentation/test_summary.py
python3 benchmark-results/2026-12-30-cost-instrumentation/test_reconcile.py
python3 benchmark-results/2026-12-30-cost-instrumentation/summarize.py
python3 benchmark-results/2026-12-30-cost-instrumentation/reconcile.py \
  benchmark-results/2026-12-30-cost-instrumentation/raw/attempt-4 \
  benchmark-results/2026-12-30-cost-instrumentation/reconciliation.json
python3 benchmark-results/regenerate_records.py --check --record 2026-12-30-cost-instrumentation
```

The harness tests also keep old execution/resume formats from hiding missing call accounting and
retain the 5% budget-mismatch warning. E112, E113 and W1.4's historical summaries remain `n/a`
where their artifacts contain no measurement; this record does not backfill them with estimates.
