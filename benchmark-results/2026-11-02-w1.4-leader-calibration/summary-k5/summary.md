# lme-mempalace-k5 — LongMemEval-S, 3 of 3 requested replicates

| replicate | box | jar | commit | prompt | reader | judged acc | task-avg | knowledge-update | multi-session | single-session-assistant | single-session-preference | single-session-user | temporal-reasoning | abstention |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| lme-mempalace-k5-r1 | cpx22 | e293a8770fd3 | 1b45d8a-dirty | external-retrieval | gpt-4o-mini-2024-07-18 | 72.40 | 75.00 | 82 | 62 | 95 | 60 | 90 | 62 | 73 |
| lme-mempalace-k5-r2 | cpx22 | e293a8770fd3 | 1b45d8a-dirty | external-retrieval | gpt-4o-mini-2024-07-18 | 70.80 | 71.93 | 79 | 60 | 93 | 47 | 90 | 62 | 83 |
| lme-mempalace-k5-r3 | cpx22 | e293a8770fd3 | 1b45d8a-dirty | external-retrieval | gpt-4o-mini-2024-07-18 | 71.60 | 73.61 | 81 | 59 | 96 | 53 | 89 | 64 | 73 |
| **mean ± 0.80 (n=3 of 3)** | | | | | | **71.60** | 73.51 | 80.8 | 60.1 | 94.6 | 53.3 | 89.5 | 62.7 | 76.7 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

judged acc mean 71.60 ± 0.80, 95% t-interval [69.61, 73.59] (df=2); task-avg mean 73.51 ± 1.54.

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
