# cr-bench-prompt-rank — Conflict_Resolution, 3 of 3 requested replicates

| replicate | box | jar | commit | prompt | reader | SubEM | F1 | mh_6k | mh_32k | mh_64k | mh_262k | sh_6k | sh_32k | sh_64k | sh_262k |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| cr-bench-prompt-rank-r1 | cpx62 | 206abb16c81a | fe7aed8 | bench | gpt-4o-mini-2024-07-18 | 64.38 | 65.28 | 52 | 48 | 48 | 37 | 88 | 80 | 87 | 75 |
| cr-bench-prompt-rank-r2 | cpx62 | 206abb16c81a | fe7aed8 | bench | gpt-4o-mini-2024-07-18 | 64.62 | 65.70 | 62 | 53 | 45 | 35 | 86 | 80 | 82 | 74 |
| cr-bench-prompt-rank-r3 | cpx62 | 206abb16c81a | fe7aed8 | bench | gpt-4o-mini-2024-07-18 | 65.75 | 66.59 | 61 | 51 | 54 | 33 | 89 | 75 | 87 | 76 |
| **mean ± 0.73 (n=3 of 3)** | | | | | | **64.92** | 65.86 | 58.3 | 50.7 | 49.0 | 35.0 | 87.7 | 78.3 | 85.3 | 75.0 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

SubEM mean 64.92 ± 0.73, 95% t-interval [63.10, 66.74] (df=2); F1 mean 65.86 ± 0.67.

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
