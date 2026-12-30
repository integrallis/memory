# Agreement on the retained E112 answers

Counts compare the official GPT-4o verdict with the named vendor-prompt verdict.
Abstention overlaps the six question types. These are agreement cells, not human-labelled error rates.

## gpt-4o-2024-08-06: prompt change

| slice (pooled three replicates) | n | both yes | official yes / vendor no | official no / vendor yes | both no | agreement % | delta points |
|---|---:|---:|---:|---:|---:|---:|---:|
| overall | 1500 | 1008 | 13 | 64 | 415 | 94.87 | +3.40 |
| knowledge-update | 234 | 177 | 3 | 4 | 50 | 97.01 | +0.43 |
| multi-session | 399 | 206 | 4 | 7 | 182 | 97.24 | +0.75 |
| single-session-assistant | 168 | 140 | 2 | 3 | 23 | 97.02 | +0.60 |
| single-session-preference | 90 | 35 | 0 | 34 | 21 | 62.22 | +37.78 |
| single-session-user | 210 | 198 | 1 | 1 | 10 | 99.05 | +0.00 |
| temporal-reasoning | 399 | 252 | 3 | 15 | 129 | 95.49 | +3.01 |
| abstention-overlapping | 90 | 59 | 7 | 5 | 19 | 86.67 | -2.22 |

## gpt-5-2025-08-07: model and prompt change

| slice (pooled three replicates) | n | both yes | official yes / vendor no | official no / vendor yes | both no | agreement % | delta points |
|---|---:|---:|---:|---:|---:|---:|---:|
| overall | 1500 | 1000 | 21 | 28 | 451 | 96.73 | +0.47 |
| knowledge-update | 234 | 174 | 6 | 3 | 51 | 96.15 | -1.28 |
| multi-session | 399 | 208 | 2 | 3 | 186 | 98.75 | +0.25 |
| single-session-assistant | 168 | 142 | 0 | 0 | 26 | 100.00 | +0.00 |
| single-session-preference | 90 | 34 | 1 | 14 | 41 | 83.33 | +14.44 |
| single-session-user | 210 | 195 | 4 | 1 | 10 | 97.62 | -1.43 |
| temporal-reasoning | 399 | 247 | 8 | 7 | 137 | 96.24 | -0.25 |
| abstention-overlapping | 90 | 58 | 8 | 2 | 22 | 88.89 | -6.67 |
