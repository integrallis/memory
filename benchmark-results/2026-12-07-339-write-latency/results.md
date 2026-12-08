- machine: AMD EPYC-Milan Processor; `Linux memory-339-wlat 6.8.0-155-generic #155-Ubuntu SMP PREEMPT_DYNAMIC Wed Dec  2 12:32:28 UTC 2026 x86_64 x86_64 x86_64 GNU/Linux`; java 25.0.5.1
- build commit: 314b70891b599d53ccedc329841fe3e25e5acb48
- run commit: 2fe4c3b55b8b7848015460f9b26c0273e8f92cbe

## Per fork (microseconds)

| N | arm | round | median | p95 | mean | generations made in the trial (warm-up included) | remembers | log bytes at end | arm check |
|---|---|---|---|---|---|---|---|---|---|
| 1,000 | logoff | 1 | 22,494 | 27,972 | 22,430 | 1100 | 1100 | -1 | ok |
| 1,000 | logoff | 2 | 22,522 | 31,023 | 23,073 | 1100 | 1100 | -1 | ok |
| 1,000 | logoff | 3 | 24,606 | 28,306 | 23,580 | 1100 | 1100 | -1 | ok |
| 1,000 | logoff | 4 | 21,698 | 28,023 | 21,781 | 1100 | 1100 | -1 | ok |
| 1,000 | logoff | 5 | 23,362 | 29,047 | 23,115 | 1100 | 1100 | -1 | ok |
| 1,000 | main | 1 | 1,717 | 2,719 | 1,972 | 1 | 1100 | 1007950 | ok |
| 1,000 | main | 2 | 1,546 | 1,958 | 1,629 | 1 | 1100 | 1007950 | ok |
| 1,000 | main | 3 | 1,573 | 1,884 | 1,645 | 1 | 1100 | 1007950 | ok |
| 1,000 | main | 4 | 1,508 | 1,904 | 1,572 | 1 | 1100 | 1007950 | ok |
| 1,000 | main | 5 | 1,513 | 1,820 | 1,578 | 1 | 1100 | 1007950 | ok |
| 10,000 | logoff | 1 | 88,115 | 111,423 | 85,260 | 3100 | 3100 | -1 | ok |
| 10,000 | logoff | 2 | 87,176 | 116,238 | 84,763 | 3100 | 3100 | -1 | ok |
| 10,000 | logoff | 3 | 84,157 | 116,753 | 83,700 | 3100 | 3100 | -1 | ok |
| 10,000 | main | 1 | 1,291 | 1,578 | 1,363 | 1 | 3100 | 1399528 | ok |
| 10,000 | main | 2 | 1,278 | 1,542 | 1,334 | 1 | 3100 | 1399528 | ok |
| 10,000 | main | 3 | 1,270 | 1,633 | 1,361 | 1 | 3100 | 1399528 | ok |

## Pooled per cell, ratios and verdicts (frozen rule)

| N | arm | forks | samples | p50 | p95 | mean | per-fork median min | max | generations per fork (warm-up included) |
|---|---|---|---|---|---|---|---|---|---|
| 1,000 | main | 5 | 5,000 | 1,559 | 2,363 | 1,679 | 1,508 | 1,717 | [1, 1, 1, 1, 1] |
| 1,000 | logoff | 5 | 5,000 | 22,913 | 28,825 | 22,796 | 21,698 | 24,606 | [1100, 1100, 1100, 1100, 1100] |
| 10,000 | main | 3 | 9,000 | 1,279 | 1,583 | 1,353 | 1,270 | 1,291 | [1, 1, 1] |
| 10,000 | logoff | 3 | 9,000 | 87,243 | 115,025 | 84,574 | 84,157 | 88,115 | [3100, 3100, 3100] |

## Verdict

- N=1,000: latency reduced, by logoff / main = p50 14.70x, p95 12.20x, mean 13.57x
- N=10,000: latency reduced, by logoff / main = p50 68.19x, p95 72.67x, mean 62.52x

#339 latency criterion: MET at both N.
