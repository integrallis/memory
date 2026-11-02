# locomo-floor — LoCoMo-10, 1 of 1 requested replicates

| replicate | box | jar | commit | prompt | reader | judged acc | task-avg | multi-hop | temporal | open-domain | single-hop | adversarial (LoCoMo rule) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| locomo-floor-r1 | cpx62 | e293a8770fd3 | 095f2f2-dirty | floor | gpt-4o-mini-2024-07-18 | 25.78 | 24.98 | 23 | 9 | 35 | 32 | 39 |
| **mean (n=1 of 1)** | | | | | | **25.78** | 24.98 | 23.4 | 9.3 | 35.4 | 31.8 | 38.8 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

judged acc mean 25.78, no interval at n=1; task-avg mean 24.98.

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
