| Cohort | Eligible predicates (#812 -> wider) | Supported facts (wider) | Positive / negative pairs | Thresholds passing the screen | Of those, covered (>= 80% of moving claims labelled) |
|---|---:|---:|---:|---|---|
| google-gemma-3-4b-it | 24 -> 10 of 141 | 741 of 975 | 1 / 44 | none | none |
| smollm3-3b | 7 -> 4 of 464 | 250 of 1435 | 0 / 6 | none | none |
| granite-4.1-3b | 15 -> 15 of 53 | 203 of 252 | 1 / 104 | none | none |
| qwen3-1.7b | 27 -> 14 of 262 | 998 of 1269 | 1 / 90 | none | none |
| qwen3.5-2b | 0 -> 0 of 5 | 0 of 55 | 0 / 0 | none | none |
| qwen3.5-4b | 35 -> 18 of 81 | 1381 of 1424 | 1 / 152 | none | none |

Inventory relations that produced more than one masked template: none.

## Amendment A1 (post hoc): #812's eligible predicates under the wider support

| Cohort | #812 eligible | With more than one wider template | Of those, orientation-mixed |
|---|---:|---:|---:|
| google-gemma-3-4b-it | 24 | 23 | 20 |
| smollm3-3b | 7 | 5 | 4 |
| granite-4.1-3b | 15 | 5 | 2 |
| qwen3-1.7b | 27 | 18 | 15 |
| qwen3.5-2b | 0 | 0 | 0 |
| qwen3.5-4b | 35 | 23 | 22 |

### A1 correction (from review): symmetric relations

Spouse (`{S} is married to {O}`) is symmetric, so a predicate mixed only through it keeps one object domain.

| Cohort | Orientation-mixed | Mixed through an asymmetric relation | Mixed only through spouse |
|---|---:|---:|---:|
| google-gemma-3-4b-it | 20 | 18 | 2 (`married`, `spouse`) |
| smollm3-3b | 4 | 4 | 0 |
| granite-4.1-3b | 2 | 2 | 0 |
| qwen3-1.7b | 15 | 14 | 1 (`married`) |
| qwen3.5-2b | 0 | 0 | 0 |
| qwen3.5-4b | 22 | 21 | 1 (`spouse`) |

## google-gemma-3-4b-it

| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |
|---:|---:|---:|---:|---:|---|
| 0.00 | 1 | 872 (817) | 44 | 1.00 | fail |
| 0.05 | 16 | 582 (553) | 1 | 0.00 | fail |
| 0.10 | 19 | 265 (256) | 1 | 0.00 | fail |
| 0.15 | 16 | 149 (149) | 0 | 0.00 | fail |
| 0.20 | 16 | 114 (114) | 0 | 0.00 | fail |
| 0.25 | 14 | 89 (89) | 0 | 0.00 | fail |
| 0.30 | 13 | 66 (66) | 0 | 0.00 | fail |
| 0.35 | 11 | 57 (57) | 0 | 0.00 | fail |
| 0.40 | 10 | 50 (50) | 0 | 0.00 | fail |
| 0.45 | 10 | 50 (50) | 0 | 0.00 | fail |
| 0.50 | 10 | 50 (50) | 0 | 0.00 | fail |
| 0.55 | 8 | 23 (23) | 0 | 0.00 | fail |
| 0.60 | 8 | 23 (23) | 0 | 0.00 | fail |
| 0.65 | 8 | 23 (23) | 0 | 0.00 | fail |
| 0.70 | 8 | 23 (23) | 0 | 0.00 | fail |
| 0.75 | 8 | 23 (23) | 0 | 0.00 | fail |
| 0.80 | 8 | 23 (23) | 0 | 0.00 | fail |
| 0.85 | 8 | 23 (23) | 0 | 0.00 | fail |
| 0.90 | 8 | 23 (23) | 0 | 0.00 | fail |
| 0.95 | 8 | 23 (23) | 0 | 0.00 | fail |
| 1.00 | 8 | 23 (23) | 0 | 0.00 | fail |

## smollm3-3b

| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |
|---:|---:|---:|---:|---:|---|
| 0.00 | 1 | 1299 (1198) | 6 | - | fail |
| 0.05 | 27 | 744 (703) | 0 | - | fail |
| 0.10 | 31 | 515 (515) | 0 | - | fail |
| 0.15 | 31 | 432 (432) | 0 | - | fail |
| 0.20 | 36 | 345 (345) | 0 | - | fail |
| 0.25 | 35 | 321 (321) | 0 | - | fail |
| 0.30 | 34 | 272 (272) | 0 | - | fail |
| 0.35 | 32 | 249 (249) | 0 | - | fail |
| 0.40 | 31 | 240 (240) | 0 | - | fail |
| 0.45 | 31 | 235 (235) | 0 | - | fail |
| 0.50 | 31 | 235 (235) | 0 | - | fail |
| 0.55 | 26 | 156 (156) | 0 | - | fail |
| 0.60 | 26 | 156 (156) | 0 | - | fail |
| 0.65 | 26 | 156 (156) | 0 | - | fail |
| 0.70 | 26 | 156 (156) | 0 | - | fail |
| 0.75 | 26 | 156 (156) | 0 | - | fail |
| 0.80 | 26 | 156 (156) | 0 | - | fail |
| 0.85 | 26 | 156 (156) | 0 | - | fail |
| 0.90 | 26 | 156 (156) | 0 | - | fail |
| 0.95 | 26 | 156 (156) | 0 | - | fail |
| 1.00 | 26 | 156 (156) | 0 | - | fail |

## granite-4.1-3b

| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |
|---:|---:|---:|---:|---:|---|
| 0.00 | 1 | 219 (145) | 104 | 1.00 | fail |
| 0.05 | 10 | 75 (45) | 3 | 1.00 | fail |
| 0.10 | 11 | 68 (43) | 1 | 1.00 | fail |
| 0.15 | 11 | 51 (36) | 0 | 0.00 | fail |
| 0.20 | 10 | 38 (33) | 0 | 0.00 | fail |
| 0.25 | 9 | 23 (18) | 0 | 0.00 | fail |
| 0.30 | 6 | 8 (8) | 0 | 0.00 | fail |
| 0.35 | 2 | 2 (2) | 0 | 0.00 | fail |
| 0.40 | 2 | 2 (2) | 0 | 0.00 | fail |
| 0.45 | 2 | 2 (2) | 0 | 0.00 | fail |
| 0.50 | 2 | 2 (2) | 0 | 0.00 | fail |
| 0.55 | 1 | 1 (1) | 0 | 0.00 | fail |
| 0.60 | 1 | 1 (1) | 0 | 0.00 | fail |
| 0.65 | 1 | 1 (1) | 0 | 0.00 | fail |
| 0.70 | 1 | 1 (1) | 0 | 0.00 | fail |
| 0.75 | 1 | 1 (1) | 0 | 0.00 | fail |
| 0.80 | 1 | 1 (1) | 0 | 0.00 | fail |
| 0.85 | 1 | 1 (1) | 0 | 0.00 | fail |
| 0.90 | 1 | 1 (1) | 0 | 0.00 | fail |
| 0.95 | 1 | 1 (1) | 0 | 0.00 | fail |
| 1.00 | 1 | 1 (1) | 0 | 0.00 | fail |

## qwen3-1.7b

| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |
|---:|---:|---:|---:|---:|---|
| 0.00 | 1 | 1131 (1055) | 90 | 1.00 | fail |
| 0.05 | 14 | 546 (473) | 22 | 1.00 | fail |
| 0.10 | 20 | 368 (311) | 3 | 1.00 | fail |
| 0.15 | 25 | 253 (207) | 3 | 1.00 | fail |
| 0.20 | 25 | 217 (176) | 2 | 1.00 | fail |
| 0.25 | 26 | 168 (127) | 1 | 1.00 | fail |
| 0.30 | 26 | 79 (68) | 1 | 0.00 | fail |
| 0.35 | 25 | 68 (57) | 1 | 0.00 | fail |
| 0.40 | 25 | 68 (57) | 1 | 0.00 | fail |
| 0.45 | 25 | 68 (57) | 1 | 0.00 | fail |
| 0.50 | 25 | 68 (57) | 1 | 0.00 | fail |
| 0.55 | 24 | 31 (31) | 0 | 0.00 | fail |
| 0.60 | 24 | 31 (31) | 0 | 0.00 | fail |
| 0.65 | 24 | 31 (31) | 0 | 0.00 | fail |
| 0.70 | 24 | 31 (31) | 0 | 0.00 | fail |
| 0.75 | 24 | 31 (31) | 0 | 0.00 | fail |
| 0.80 | 24 | 31 (31) | 0 | 0.00 | fail |
| 0.85 | 24 | 31 (31) | 0 | 0.00 | fail |
| 0.90 | 24 | 31 (31) | 0 | 0.00 | fail |
| 0.95 | 24 | 31 (31) | 0 | 0.00 | fail |
| 1.00 | 24 | 31 (31) | 0 | 0.00 | fail |

## qwen3.5-2b

| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |
|---:|---:|---:|---:|---:|---|
| 0.00 | 1 | 4 (4) | 0 | - | fail |
| 0.05 | 1 | 1 (1) | 0 | - | fail |
| 0.10 | 1 | 1 (1) | 0 | - | fail |
| 0.15 | 1 | 1 (1) | 0 | - | fail |
| 0.20 | 1 | 1 (1) | 0 | - | fail |
| 0.25 | 1 | 1 (1) | 0 | - | fail |
| 0.30 | 1 | 1 (1) | 0 | - | fail |
| 0.35 | 1 | 1 (1) | 0 | - | fail |
| 0.40 | 1 | 1 (1) | 0 | - | fail |
| 0.45 | 1 | 1 (1) | 0 | - | fail |
| 0.50 | 1 | 1 (1) | 0 | - | fail |
| 0.55 | 1 | 1 (1) | 0 | - | fail |
| 0.60 | 1 | 1 (1) | 0 | - | fail |
| 0.65 | 1 | 1 (1) | 0 | - | fail |
| 0.70 | 1 | 1 (1) | 0 | - | fail |
| 0.75 | 1 | 1 (1) | 0 | - | fail |
| 0.80 | 1 | 1 (1) | 0 | - | fail |
| 0.85 | 1 | 1 (1) | 0 | - | fail |
| 0.90 | 1 | 1 (1) | 0 | - | fail |
| 0.95 | 1 | 1 (1) | 0 | - | fail |
| 1.00 | 1 | 1 (1) | 0 | - | fail |

## qwen3.5-4b

| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |
|---:|---:|---:|---:|---:|---|
| 0.00 | 1 | 1256 (1115) | 152 | 1.00 | fail |
| 0.05 | 8 | 835 (698) | 68 | 1.00 | fail |
| 0.10 | 10 | 370 (264) | 15 | 1.00 | fail |
| 0.15 | 11 | 133 (46) | 10 | 1.00 | fail |
| 0.20 | 5 | 33 (19) | 0 | 0.00 | fail |
| 0.25 | 4 | 29 (15) | 0 | 0.00 | fail |
| 0.30 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.35 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.40 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.45 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.50 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.55 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.60 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.65 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.70 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.75 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.80 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.85 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.90 | 0 | 0 (0) | 0 | 0.00 | fail |
| 0.95 | 0 | 0 (0) | 0 | 0.00 | fail |
| 1.00 | 0 | 0 (0) | 0 | 0.00 | fail |
