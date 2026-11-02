# lme-s-judged — LongMemEval-S, 3 of 3 requested replicates

| replicate | box | jar | commit | prompt | reader | judged acc | task-avg | knowledge-update | multi-session | single-session-assistant | single-session-preference | single-session-user | temporal-reasoning | abstention |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| lme-s-judged-r1 | cpx62 | e293a8770fd3 | 6380a53-dirty | judged | gpt-4o-mini-2024-07-18 | 68.40 | 69.50 | 78 | 52 | 84 | 43 | 96 | 64 | 77 |
| lme-s-judged-r2 | cpx62 | e293a8770fd3 | 6380a53-dirty | judged | gpt-4o-mini-2024-07-18 | 67.60 | 67.61 | 73 | 56 | 86 | 37 | 91 | 63 | 70 |
| lme-s-judged-r3 | cpx62 | e293a8770fd3 | 6380a53-dirty | judged | gpt-4o-mini-2024-07-18 | 68.20 | 68.71 | 79 | 50 | 84 | 37 | 97 | 65 | 73 |
| **mean ± 0.42 (n=3 of 3)** | | | | | | **68.07** | 68.61 | 76.9 | 52.6 | 84.5 | 38.9 | 94.8 | 63.9 | 73.3 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

judged acc mean 68.07 ± 0.42, 95% t-interval [67.04, 69.10] (df=2); task-avg mean 68.61 ± 0.95.

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
