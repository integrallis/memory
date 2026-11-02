# cr-bench-prompt-oldest-first — Conflict_Resolution, 3 of 3 requested replicates

| replicate | box | jar | commit | prompt | reader | SubEM | F1 | mh_6k | mh_32k | mh_64k | mh_262k | sh_6k | sh_32k | sh_64k | sh_262k |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| cr-bench-prompt-oldest-first-r1 | cpx62 | 206abb16c81a | fe7aed8 | bench | gpt-4o-mini-2024-07-18 | 65.88 | 66.23 | 56 | 39 | 61 | 33 | 95 | 79 | 86 | 78 |
| cr-bench-prompt-oldest-first-r2 | cpx62 | 206abb16c81a | fe7aed8 | bench | gpt-4o-mini-2024-07-18 | 64.75 | 65.38 | 54 | 45 | 54 | 37 | 88 | 76 | 85 | 79 |
| cr-bench-prompt-oldest-first-r3 | cpx62 | 206abb16c81a | fe7aed8 | bench | gpt-4o-mini-2024-07-18 | 65.50 | 66.38 | 57 | 46 | 47 | 35 | 93 | 85 | 87 | 74 |
| **mean ± 0.58 (n=3 of 3)** | | | | | | **65.38** | 66.00 | 55.7 | 43.3 | 54.0 | 35.0 | 92.0 | 80.0 | 86.0 | 77.0 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

SubEM mean 65.38 ± 0.58, 95% t-interval [63.95, 66.81] (df=2); F1 mean 66.00 ± 0.54.

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
