# locomo-judged-k10 — LoCoMo-10, 3 of 3 requested replicates

| replicate | box | jar | commit | prompt | reader | judged acc | task-avg | multi-hop | temporal | open-domain | single-hop | adversarial (LoCoMo rule) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| locomo-judged-k10-r1 | cpx62 | e293a8770fd3 | 095f2f2-dirty | judged | gpt-4o-mini-2024-07-18 | 67.27 | 58.32 | 54 | 62 | 41 | 77 | 76 |
| locomo-judged-k10-r2 | cpx62 | e293a8770fd3 | 095f2f2-dirty | judged | gpt-4o-mini-2024-07-18 | 66.36 | 57.17 | 53 | 60 | 40 | 76 | 76 |
| locomo-judged-k10-r3 | cpx62 | e293a8770fd3 | 095f2f2-dirty | judged | gpt-4o-mini-2024-07-18 | 67.08 | 57.98 | 53 | 61 | 41 | 77 | 76 |
| **mean ± 0.48 (n=3 of 3)** | | | | | | **66.90** | 57.82 | 53.2 | 61.1 | 40.3 | 76.8 | 75.9 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

judged acc mean 66.90 ± 0.48, 95% t-interval [65.71, 68.09] (df=2); task-avg mean 57.82 ± 0.59.

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
