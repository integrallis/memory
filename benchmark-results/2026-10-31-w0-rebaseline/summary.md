# cr-headline-deployable — Conflict_Resolution, 3 of 3 requested replicates

| replicate | box | jar | commit | prompt | reader | SubEM | F1 | s0 | s1 | s2 | s3 | s4 | s5 | s6 | s7 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| w0-r1 | ccx33 | 7b158b500276 | chore/deps-2026-10-31 on main 655462a +  | production-example | gpt-4o-mini | 62.88 | 33.14 | 51 | 52 | 57 | 36 | 81 | 71 | 85 | 70 |
| w0-r2 | cpx62 | 7b158b500276 | chore/deps-2026-10-31 on main 655462a +  | production-example | gpt-4o-mini | 60.50 | 31.69 | 60 | 38 | 51 | 32 | 83 | 71 | 85 | 64 |
| w0-r3 | cpx62 | 7b158b500276 | chore/deps-2026-10-31 on main 655462a +  | production-example | gpt-4o-mini | 65.00 | 35.56 | 53 | 56 | 60 | 43 | 79 | 72 | 81 | 76 |
| **mean ± 2.25 (n=3 of 3)** | | | | | | **62.79** | 33.46 | 54.7 | 48.7 | 56.0 | 37.0 | 81.0 | 71.3 | 83.7 | 70.0 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

SubEM mean 62.79 ± 2.25, 95% t-interval [57.20, 68.38] (df=2); F1 mean 33.46 ± 1.96.

Arm definition versus recorded run configuration (warnings):
- w0-r1: model arm='gpt-4o-mini-2024-07-18' run='gpt-4o-mini'
- w0-r1: require arm=['facts=true', 'factsModel=gpt-4o-mini-2024-07-18', 'graphHops=3', 'supersede=true'] run=['facts=true', 'graphHops=3', 'supersede=true']
- w0-r2: model arm='gpt-4o-mini-2024-07-18' run='gpt-4o-mini'
- w0-r2: require arm=['facts=true', 'factsModel=gpt-4o-mini-2024-07-18', 'graphHops=3', 'supersede=true'] run=['facts=true', 'graphHops=3', 'supersede=true']
- w0-r3: model arm='gpt-4o-mini-2024-07-18' run='gpt-4o-mini'
- w0-r3: require arm=['facts=true', 'factsModel=gpt-4o-mini-2024-07-18', 'graphHops=3', 'supersede=true'] run=['facts=true', 'graphHops=3', 'supersede=true']

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
