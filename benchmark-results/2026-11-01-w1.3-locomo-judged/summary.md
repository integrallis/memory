# locomo-judged — LoCoMo-10, 3 of 3 requested replicates

| replicate | box | jar | commit | prompt | reader | judged acc | task-avg | multi-hop | temporal | open-domain | single-hop | adversarial (LoCoMo rule) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| locomo-judged-r1 | cpx62 | e293a8770fd3 | 095f2f2-dirty | judged | gpt-4o-mini-2024-07-18 | 75.00 | 66.99 | 68 | 66 | 50 | 83 | 63 |
| locomo-judged-r2 | cpx62 | e293a8770fd3 | 095f2f2-dirty | judged | gpt-4o-mini-2024-07-18 | 74.48 | 65.27 | 67 | 64 | 46 | 84 | 64 |
| locomo-judged-r3 | cpx62 | e293a8770fd3 | 095f2f2-dirty | judged | gpt-4o-mini-2024-07-18 | 75.13 | 66.85 | 68 | 67 | 49 | 84 | 62 |
| **mean ± 0.34 (n=3 of 3)** | | | | | | **74.87** | 66.37 | 68.0 | 65.4 | 48.3 | 83.8 | 63.0 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

judged acc mean 74.87 ± 0.34, 95% t-interval [74.02, 75.72] (df=2); task-avg mean 66.37 ± 0.96.

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
