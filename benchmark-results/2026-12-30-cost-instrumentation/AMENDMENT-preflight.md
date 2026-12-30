# Preflight accounting correction — 2026-12-30

The first attempt used source 90f795373. LongMemEval r1 and r2 passed the original
question-accounting checks; r3 was interrupted with SIGINT during ingestion. These observations,
the interrupted status and logs remain under the original attempt, not relabeled or overwritten.

Code audit found that LongMemEval and LoCoMo make one model-ID probe for the reader and another
for the judge, outside their usage counters. The resulting totals omit those calls and their
reported tokens. The live cells therefore cannot qualify complete run cost accounting.

Before fresh observations, extend the instrument to include each returned probe response in
its role's call/model/token totals and report the preflight call counts separately. Reader-token
means remain per-question budgets; probe prompt tokens do not enter that mean. Resume must add
the probes from every contributing process. A checkpoint that predates complete accounting is
refused before making another model call, not guessed or silently relabeled.

The fresh validator requires complete execution accounting, all three reader question calls plus
the reported probes, and no model-call retries or failed questions. Samples, models, prompts,
replicate count and stop budgets remain unchanged. This is an instrumentation correction, not a
threshold or model choice based on answer quality. The original frozen protocol and observations
are retained. No quality/default claim follows from this small instrument qualification.
