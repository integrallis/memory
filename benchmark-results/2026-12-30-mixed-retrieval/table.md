# Mixed-source retrieval results

Generated from retained returned and gold paragraph IDs.

Decision: **oracle-headroom**. Only hybrid recall enters the frozen decision rule.

| Source | Channel | G R@5 | O R@5 | G MRR | O MRR | O − G | Paired interval | G foreign slots |
|---|---|---:|---:|---:|---:|---:|---|---:|
| 2wikimultihop | hybrid | 0.672500 | 0.676250 | 0.912250 | 0.918500 | +0.003750 | [-0.006250, +0.013750] | 0.108000 |
| 2wikimultihop | semantic | 0.621250 | 0.628750 | 0.826250 | 0.827500 | +0.007500 | [+0.000000, +0.017500] | 0.096000 |
| 2wikimultihop | lexical | 0.643750 | 0.642500 | 0.872417 | 0.869417 | -0.001250 | [-0.013750, +0.010000] | 0.156000 |
| hotpotqa | hybrid | 0.842500 | 0.870000 | 0.892250 | 0.884083 | +0.027500 | [+0.010000, +0.047500] | 0.076000 |
| hotpotqa | semantic | 0.855000 | 0.892500 | 0.923500 | 0.929333 | +0.037500 | [+0.020000, +0.057500] | 0.174000 |
| hotpotqa | lexical | 0.717500 | 0.737500 | 0.840917 | 0.844250 | +0.020000 | [+0.005000, +0.037500] | 0.040000 |
| musique | hybrid | 0.545000 | 0.559167 | 0.790583 | 0.801000 | +0.014167 | [+0.002500, +0.027500] | 0.099000 |
| musique | semantic | 0.533333 | 0.571667 | 0.781833 | 0.812583 | +0.038333 | [+0.020000, +0.059583] | 0.170000 |
| musique | lexical | 0.406250 | 0.420417 | 0.669917 | 0.683833 | +0.014167 | [+0.002500, +0.026667] | 0.094000 |

Three ingest-order seeds; paired bootstrap over questions after averaging each query's seed differences.
Full seed results and corpus counts are in results.json. No generation quality or performance claim.
