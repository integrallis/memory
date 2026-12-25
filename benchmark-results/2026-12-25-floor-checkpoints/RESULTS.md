# Regenerated results

## Structural workload

Payload bytes are summed generation file lengths, not physical filesystem writes.

| N | Shipping | Operation | Generations before → grouped | Payload bytes before → grouped | Payload reduction | PUT bytes before → grouped | PUTs before → grouped |
|---:|---|---|---:|---:|---:|---:|---:|
| 1024 | full | append | 32 → 1 | 43753920 → 1387708 | 96.8284% | 43757760 → 1391299 | 163 → 8 |
| 1024 | full | delete | 32 → 1 | 43059840 → 1345620 | 96.8750% | 43062133 → 1347664 | 195 → 9 |
| 1024 | full | replace | 32 → 1 | 43752026 → 1387584 | 96.8285% | 43755686 → 1390995 | 195 → 9 |
| 1024 | incremental | append | 32 → 1 | 43753920 → 1387708 | 96.8284% | 1658816 → 329677 | 291 → 28 |
| 1024 | incremental | delete | 32 → 1 | 43059840 → 1345620 | 96.8750% | 116021 → 5598 | 99 → 6 |
| 1024 | incremental | replace | 32 → 1 | 43752026 → 1387584 | 96.8285% | 1658790 → 329437 | 323 → 29 |
| 4096 | full | append | 32 → 1 | 173121984 → 5430460 | 96.8632% | 173125827 → 5434054 | 163 → 8 |
| 4096 | full | delete | 32 → 1 | 172427904 → 5388372 | 96.8750% | 172430200 → 5390419 | 195 → 9 |
| 4096 | full | replace | 32 → 1 | 173120090 → 5430336 | 96.8633% | 173123753 → 5433750 | 195 → 9 |
| 4096 | incremental | append | 32 → 1 | 173121984 → 5430460 | 96.8632% | 1370931 → 1071792 | 292 → 74 |
| 4096 | incremental | delete | 32 → 1 | 172427904 → 5388372 | 96.8750% | 398264 → 14421 | 99 → 6 |
| 4096 | incremental | replace | 32 → 1 | 173120090 → 5430336 | 96.8633% | 1370905 → 1071552 | 324 → 75 |

## Published subset parity

Both pinned datasets passed all four states in both shipping formats. Every stored vector
and record was checked by the instrument; the retained rankings independently confirm
all 4,096 query/arm rows (40,960 hits) match the control's ordered top-10 IDs.

The comparison uses Memory's unit-vector/cosine contract for both datasets. It does not
measure full-dataset retrieval quality, latency, or exact score-bit parity.
