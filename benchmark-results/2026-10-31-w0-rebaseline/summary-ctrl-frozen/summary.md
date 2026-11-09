# ctrl-frozen (2d99d81, old pins) — Conflict_Resolution, 1 of 1 requested replicates

| replicate | box | jar | commit | prompt | reader | SubEM | F1 | s0 | s1 | s2 | s3 | s4 | s5 | s6 | s7 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| ctrl-frozen | ccx33 | da7ce4fdb901 | frozen campaign commit 2d99d81 rebuilt 2 | production-example | gpt-4o-mini | 60.75 | 31.33 | 52 | 56 | 43 | 28 | 79 | 74 | 80 | 74 |
| **mean (n=1 of 1)** | | | | | | **60.75** | 31.33 | 52.0 | 56.0 | 43.0 | 28.0 | 79.0 | 74.0 | 80.0 | 74.0 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

SubEM mean 60.75, no interval at n=1; F1 mean 31.33.

Arm definition versus recorded run configuration (warnings):
- ctrl-frozen: model arm='gpt-4o-mini-2024-07-18' run='gpt-4o-mini'
- ctrl-frozen: require arm=['facts=true', 'factsModel=gpt-4o-mini-2024-07-18', 'graphHops=3', 'supersede=true'] run=['facts=true', 'graphHops=3', 'supersede=true']

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
