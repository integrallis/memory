# Measured results

Mean microseconds for one pass over all providers; two fresh JVM forks per arm.
Fork means are retained below; initialization and JIT warmup are excluded.

| Providers | Control, us/pass | Candidate, us/pass | Speedup |
|---:|---:|---:|---:|
| 128 | 1188.394 | 17.188 | 69.14x |
| 512 | 20669.416 | 87.803 | 235.41x |
| 2,048 | 354747.231 | 451.093 | 786.42x |

Candidate/control at 2,048: 0.001272 (limit 0.5).
Candidate growth, 512 to 2,048: 5.138x (limit 6x).
Timing gate: PASS.

| Arm | Providers | Fork means, us/pass |
|---|---:|---|
| candidate | 128 | 15.796, 18.579 |
| candidate | 512 | 89.795, 85.810 |
| candidate | 2,048 | 453.462, 448.723 |
| control | 128 | 1116.297, 1260.491 |
| control | 512 | 20691.565, 20647.266 |
| control | 2,048 | 357072.372, 352422.089 |
