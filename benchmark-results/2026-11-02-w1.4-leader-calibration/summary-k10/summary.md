# lme-mempalace-k10 — LongMemEval-S, 3 of 3 requested replicates

| replicate | box | jar | commit | prompt | reader | judged acc | task-avg | knowledge-update | multi-session | single-session-assistant | single-session-preference | single-session-user | temporal-reasoning | abstention |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| lme-mempalace-k10-r1 | cpx22 | e293a8770fd3 | 1b45d8a-dirty | external-retrieval | gpt-4o-mini-2024-07-18 | 71.20 | 73.01 | 85 | 53 | 96 | 43 | 97 | 64 | 77 |
| lme-mempalace-k10-r2 | cpx22 | e293a8770fd3 | 1b45d8a-dirty | external-retrieval | gpt-4o-mini-2024-07-18 | 71.20 | 70.77 | 83 | 59 | 96 | 27 | 97 | 62 | 80 |
| lme-mempalace-k10-r3 | cpx22 | e293a8770fd3 | 1b45d8a-dirty | external-retrieval | gpt-4o-mini-2024-07-18 | 69.20 | 69.58 | 86 | 53 | 96 | 27 | 96 | 60 | 73 |
| **mean ± 1.15 (n=3 of 3)** | | | | | | **70.53** | 71.12 | 84.6 | 54.6 | 96.4 | 32.2 | 96.7 | 62.2 | 76.7 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

judged acc mean 70.53 ± 1.15, 95% t-interval [67.66, 73.40] (df=2); task-avg mean 71.12 ± 1.74.

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
