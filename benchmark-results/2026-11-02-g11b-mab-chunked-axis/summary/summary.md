# cr-chunked-4096 — Conflict_Resolution, 3 of 3 requested replicates

| replicate | box | jar | commit | prompt | reader | SubEM | F1 | mh_6k | mh_32k | mh_64k | mh_262k | sh_6k | sh_32k | sh_64k | sh_262k |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| cr-chunked-4096-r1 | cpx62 | 206abb16c81a | a6139a2 | production-example | gpt-4o-mini-2024-07-18 | 47.50 | 23.85 | 42 | 27 | 23 | 24 | 73 | 67 | 66 | 58 |
| cr-chunked-4096-r2 | cpx62 | 206abb16c81a | a6139a2 | production-example | gpt-4o-mini-2024-07-18 | 47.88 | 24.86 | 47 | 34 | 25 | 22 | 76 | 64 | 58 | 57 |
| cr-chunked-4096-r3 | cpx62 | 206abb16c81a | a6139a2 | production-example | gpt-4o-mini-2024-07-18 | 49.62 | 25.87 | 47 | 33 | 25 | 24 | 76 | 68 | 64 | 60 |
| **mean ± 1.13 (n=3 of 3)** | | | | | | **48.33** | 24.86 | 45.3 | 31.3 | 24.3 | 23.3 | 75.0 | 66.3 | 62.7 | 58.3 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

SubEM mean 48.33 ± 1.13, 95% t-interval [45.52, 51.14] (df=2); F1 mean 24.86 ± 1.01.

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
