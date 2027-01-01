# Frozen rule

Statements in the 20 chunks: 1047 matched one published relation, 0 matched none, 407 matched more than one; 22 relations seen.

| Cohort | Eligible predicates (#812 / v1 / this) | Supported facts | Orientation-mixed predicates (through an asymmetric relation, A2) | Positive / negative pairs | Thresholds passing the screen | Of those, covered |
|---|---:|---:|---:|---:|---|---|
| google-gemma-3-4b-it | 24 / 10 / 8 of 141 | 376 of 975 | 28 (26) | 0 / 28 | none | none |
| smollm3-3b | 7 / 4 / 5 of 464 | 118 of 1435 | 7 (7) | 0 / 10 | none | none |
| granite-4.1-3b | 15 / 15 / 18 of 53 | 155 of 252 | 3 (3) | 2 / 151 | 0.25 | none |
| qwen3-1.7b | 27 / 14 / 16 of 262 | 609 of 1269 | 19 (18) | 3 / 117 | none | none |
| qwen3.5-2b | 0 / 0 / 0 of 5 | 0 of 55 | 0 (0) | 0 / 0 | none | none |
| qwen3.5-4b | 35 / 18 / 16 of 81 | 955 of 1424 | 24 (23) | 1 / 119 | none | none |

#812's inventory relations that did not map to exactly one published relation: `author` -> ['ambiguous'], `capital` -> ['ambiguous'], `ceo` -> ['ambiguous'], `continent` -> ['P30', 'ambiguous'], `director` -> ['ambiguous'], `educated-at` -> ['ambiguous'], `official-language` -> ['ambiguous'].

## google-gemma-3-4b-it

| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |
|---:|---:|---:|---:|---:|---|
| 0.00 | 1 | 872 (808) | 28 | - | fail |
| 0.05 | 16 | 582 (522) | 4 | - | fail |
| 0.10 | 19 | 265 (231) | 1 | - | fail |
| 0.15 | 16 | 149 (126) | 1 | - | fail |
| 0.20 | 16 | 114 (109) | 0 | - | fail |
| 0.25 | 14 | 89 (84) | 0 | - | fail |
| 0.30 | 13 | 66 (66) | 0 | - | fail |
| 0.35 | 11 | 57 (57) | 0 | - | fail |
| 0.40 | 10 | 50 (50) | 0 | - | fail |
| 0.45 | 10 | 50 (50) | 0 | - | fail |
| 0.50 | 10 | 50 (50) | 0 | - | fail |
| 0.55 | 8 | 23 (23) | 0 | - | fail |
| 0.60 | 8 | 23 (23) | 0 | - | fail |
| 0.65 | 8 | 23 (23) | 0 | - | fail |
| 0.70 | 8 | 23 (23) | 0 | - | fail |
| 0.75 | 8 | 23 (23) | 0 | - | fail |
| 0.80 | 8 | 23 (23) | 0 | - | fail |
| 0.85 | 8 | 23 (23) | 0 | - | fail |
| 0.90 | 8 | 23 (23) | 0 | - | fail |
| 0.95 | 8 | 23 (23) | 0 | - | fail |
| 1.00 | 8 | 23 (23) | 0 | - | fail |

## smollm3-3b

| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |
|---:|---:|---:|---:|---:|---|
| 0.00 | 1 | 1299 (1179) | 10 | - | fail |
| 0.05 | 27 | 744 (695) | 1 | - | fail |
| 0.10 | 31 | 515 (492) | 0 | - | fail |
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
| 0.00 | 1 | 219 (108) | 151 | 1.00 | fail |
| 0.05 | 10 | 75 (30) | 5 | 1.00 | fail |
| 0.10 | 11 | 68 (28) | 3 | 1.00 | fail |
| 0.15 | 11 | 51 (21) | 1 | 0.50 | fail |
| 0.20 | 10 | 38 (18) | 1 | 0.50 | fail |
| 0.25 | 9 | 23 (18) | 0 | 0.50 | insufficient coverage |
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
| 0.00 | 1 | 1131 (972) | 117 | 1.00 | fail |
| 0.05 | 14 | 546 (410) | 37 | 1.00 | fail |
| 0.10 | 20 | 368 (272) | 5 | 0.67 | fail |
| 0.15 | 25 | 253 (168) | 3 | 0.67 | fail |
| 0.20 | 25 | 217 (137) | 2 | 0.67 | fail |
| 0.25 | 26 | 168 (98) | 1 | 0.67 | fail |
| 0.30 | 26 | 79 (71) | 0 | 0.00 | fail |
| 0.35 | 25 | 68 (60) | 0 | 0.00 | fail |
| 0.40 | 25 | 68 (60) | 0 | 0.00 | fail |
| 0.45 | 25 | 68 (60) | 0 | 0.00 | fail |
| 0.50 | 25 | 68 (60) | 0 | 0.00 | fail |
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
| 0.00 | 1 | 1256 (1125) | 119 | 1.00 | fail |
| 0.05 | 8 | 835 (708) | 55 | 1.00 | fail |
| 0.10 | 10 | 370 (261) | 10 | 1.00 | fail |
| 0.15 | 11 | 133 (37) | 10 | 1.00 | fail |
| 0.20 | 5 | 33 (10) | 0 | 0.00 | fail |
| 0.25 | 4 | 29 (6) | 0 | 0.00 | fail |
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

# Amendment A1 (post hoc): the most specific prompt wins

Statements in the 20 chunks: 1454 matched one published relation, 0 matched none, 0 matched more than one; 37 relations seen.

| Cohort | Eligible predicates (#812 / v1 / this) | Supported facts | Orientation-mixed predicates (through an asymmetric relation, A2) | Positive / negative pairs | Thresholds passing the screen | Of those, covered |
|---|---:|---:|---:|---:|---|---|
| google-gemma-3-4b-it | 24 / 10 / 16 of 141 | 519 of 975 | 38 (36) | 1 / 119 | none | none |
| smollm3-3b | 7 / 4 / 6 of 464 | 137 of 1435 | 7 (7) | 0 / 15 | none | none |
| granite-4.1-3b | 15 / 15 / 18 of 53 | 177 of 252 | 5 (5) | 2 / 151 | 0.25 | none |
| qwen3-1.7b | 27 / 14 / 17 of 262 | 727 of 1269 | 29 (28) | 2 / 134 | none | none |
| qwen3.5-2b | 0 / 0 / 0 of 5 | 0 of 55 | 0 (0) | 0 / 0 | none | none |
| qwen3.5-4b | 35 / 18 / 19 of 81 | 1324 of 1424 | 40 (39) | 2 / 169 | none | none |

#812's inventory relations that did not map to exactly one published relation: none.

## google-gemma-3-4b-it

| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |
|---:|---:|---:|---:|---:|---|
| 0.00 | 1 | 872 (772) | 119 | 1.00 | fail |
| 0.05 | 16 | 582 (508) | 7 | 0.00 | fail |
| 0.10 | 19 | 265 (217) | 3 | 0.00 | fail |
| 0.15 | 16 | 149 (126) | 2 | 0.00 | fail |
| 0.20 | 16 | 114 (109) | 1 | 0.00 | fail |
| 0.25 | 14 | 89 (84) | 1 | 0.00 | fail |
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
| 0.00 | 1 | 1299 (1164) | 15 | - | fail |
| 0.05 | 27 | 744 (680) | 1 | - | fail |
| 0.10 | 31 | 515 (492) | 0 | - | fail |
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
| 0.00 | 1 | 219 (108) | 151 | 1.00 | fail |
| 0.05 | 10 | 75 (30) | 5 | 1.00 | fail |
| 0.10 | 11 | 68 (28) | 3 | 1.00 | fail |
| 0.15 | 11 | 51 (21) | 1 | 0.50 | fail |
| 0.20 | 10 | 38 (18) | 1 | 0.50 | fail |
| 0.25 | 9 | 23 (18) | 0 | 0.50 | insufficient coverage |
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
| 0.00 | 1 | 1131 (989) | 134 | 1.00 | fail |
| 0.05 | 14 | 546 (407) | 45 | 1.00 | fail |
| 0.10 | 20 | 368 (269) | 7 | 0.50 | fail |
| 0.15 | 25 | 253 (165) | 5 | 0.50 | fail |
| 0.20 | 25 | 217 (134) | 4 | 0.50 | fail |
| 0.25 | 26 | 168 (95) | 3 | 0.50 | fail |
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
| 0.00 | 1 | 1256 (1109) | 169 | 1.00 | fail |
| 0.05 | 8 | 835 (692) | 79 | 1.00 | fail |
| 0.10 | 10 | 370 (264) | 15 | 0.50 | fail |
| 0.15 | 11 | 133 (46) | 10 | 0.50 | fail |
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
