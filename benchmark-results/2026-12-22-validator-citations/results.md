# Citation validation result

Frozen decision: **PASS**.

Hit rate is correct predictions / cases bearing that independent label.

| Expected outcome | Cases | Correct | Hit rate |
|---|---:|---:|---:|
| CONFIRMED | 34 | 34 | 100.00% |
| REFUTED | 26 | 26 | 100.00% |
| UNRESOLVABLE | 30 | 30 | 100.00% |

Confusion matrix (rows expected, columns observed):

| Expected | CONFIRMED | REFUTED | UNRESOLVABLE |
|---|---:|---:|---:|
| CONFIRMED | 34 | 0 | 0 |
| REFUTED | 0 | 26 | 0 |
| UNRESOLVABLE | 0 | 0 | 30 |

Published source states and synthetic availability controls:

| Arm | Cases | Correct | Confirmed labels | Refuted labels | Unresolvable labels |
|---|---:|---:|---:|---:|---:|
| original | 30 | 30 | 30 | 0 | 0 |
| patched | 30 | 30 | 4 | 26 | 0 |
| unavailable | 30 | 30 | 0 | 0 | 30 |

Resolvable hits: **60**. Outcome mismatches: **0**. Published-patch refutations: **26**.

Evaluated source: `ed4a2427f0af70277f4f8538ca901959e7323bdc`.
Corpus SHA-256: `4e98e19670fe2c1b70e86416cebc60c8918e2069e58262e7c282bef484451f16`.
JVM: OpenJDK 64-Bit Server VM 25.0.3+9-LTS; macOS-26.6.2-x86_64-i386-64bit-Mach-O; Intel(R) Core(TM) i7-9750H CPU @ 2.60GHz; 34359738368 bytes RAM.

This finite corpus tests positional, literal citation validation only. Labels are
constructed from pinned SWE-bench Verified code states, not native dataset labels.
The unavailable arm is deliberately synthetic. No semantic truth, task-solving
accuracy, retrieval quality, production success rate or timing claim follows.
