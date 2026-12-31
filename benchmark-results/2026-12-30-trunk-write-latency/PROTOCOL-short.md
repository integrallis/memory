# Short plan: write latency during trunk rebuilding (#656), sized for one ccx33 day

Frozen and pushed before any data under this plan exists. Owner decision, 2026-12-30: the
original trace cannot finish inside the 24-hour host window (the ccx33 pilot in
`attempt-2-ccx33/` projected 342,348 s against a 75,600 s ceiling), so this plan shortens the
trace to fit about 20 hours on one ccx33 (about EUR 5) and keeps the decision rule and the metric.

## What changes

| | [Original](PROTOCOL.md) | Short (this plan) |
|---|---|---|
| Warm-up commands per fork | 20 | 10 |
| Measured commands per fork | 1,000 (500 per method) | 200 (100 per method) |
| Forks | 6 (three pairs) | 6 (three pairs), same B/C, C/B, B/C order |
| Observed-overlap floor per method | 100 (20% of measured) | 20 (20% of measured) |
| Projection used by the capacity gate | 1,020 commands | 210 commands |

The commands are the first 210 entries of the same native order (the original trace's first
210 claims, same PUT/DELETE alternation), so the short trace is a prefix of the original one.
100 measured writes per method is the smallest count for which nearest-rank p99 is not the
sample maximum (it is the 99th of 100). Ten warm-ups remain: the model and trunk path are
already warmed outside measured requests, as the original protocol requires.

The sizing is from the attempt-2 pilot on the same host type. Its 20-command arms took 21.8 s
(baseline) and 1,468.2 s (contended), with 259.9 s of setup. Under the unchanged formula
(fixed 50% contingency, three pairs) a 210-command trace projects to
1.5 × (259.9 + 3 × 10.5 × 1,490.0) ≈ 70,790 s. That is under the 75,600 s admissible ceiling,
with about 7% margin. Expected wall time without contingency is about 13 hours. A new pilot on
the new box decides admission; if its projection exceeds the ceiling, the run is refused and that
refusal is the result.

## What does not change

Population and seeding (all 2,764 native claims, explicit HUMAN authority, one initial trunk
build), PUT-contract correction, arms (baseline vs a second client continuously calling POST
/trunks), fresh seeded copy per fork, idle-host and disk gates, JDK 25, -Xmx8g, the released
all-MiniLM-L6-v2 embedder with two workers, no remote inference, functional control, state and
content verification, the ccx33 host amendment, the one-hour pilot limit, the 22-hour ceiling, and
the one-hour evidence reserve.

Metric: per-fork nearest-rank p50 and p99 for PUT, DELETE and rebuilds, all writes and
observed-overlap writes reported separately.

Decision rule, unchanged: a material contention signal requires contended p99 above baseline in
all three pairs and a median paired p99 ratio >= 1.20 for at least one method. If it fails, retain
the synchronous design and publish the null or insufficient-contention result.

## Statistical power of the shorter trace

`power_short.py` (output committed as `power-short.txt`) applies the unchanged rule to simulated
runs. Each fork draws n writes per method, with replacement, from attempt 1's only complete
no-contention fork (500 PUT and 500 DELETE, GitHub runner). Contended forks are multiplied by k.
Rates are the probability that the rule declares a material signal:

| k (contended ÷ baseline, every write) | Original, n = 500/method | Short, n = 100/method |
|---|---|---|
| 1.0 (no effect) | 0.127 | 0.193 |
| 1.1 | 0.311 | 0.293 |
| 1.2 | 0.446 | 0.352 |
| 1.5 | 0.582 | 0.395 |
| 2 | 0.733 | 0.489 |
| 3 | 0.820 | 0.598 |
| 5 | 0.900 | 0.743 |
| 10 | 1.000 | 0.926 |

(1,000 simulated runs per cell, fixed seed; Monte Carlo error about ±0.03.)

Reading the table:

- Under this model the short plan reaches 80% detection only between k = 5 and k = 10 (0.743 at
  5×, 0.926 at 10×). The original plan reaches it at about k = 3 (0.820).
- At the rule's own 1.20 threshold the short plan detects the effect 35% of the time, against a
  19% false-positive rate at k = 1. Effects near 1.2–2× are effectively not resolvable by this
  plan; the original plan was only moderately better there (45% at 1.2×).
- A material signal from this plan is therefore evidence of a large effect. A null from this plan
  means "no material signal detected at this trace length". It is not evidence that the effect is
  below about 5–10×, and it must be published with that wording.

The baseline is heavy-tailed even without a concurrent rebuild: a write whose claim sits in a
large trunk re-derives that trunk under the lock and takes seconds (attempt 1's baseline PUT
p50 was 63.8 ms and its largest writes 40–55 s; the ccx33 pilot's baseline warm-ups reached
7 s). Nearest-rank p99 over 100 writes is therefore set by one or two such writes. The
simulation treats each fork as an independent draw, which overstates fork-to-fork noise: the real
trace sends the same commands to every fork, so the same heavy writes recur in every arm. It also
models only a multiplicative effect on every write. An effect that delays only some writes is a
different shape and is not covered, and the noise shape comes from one fork on a different host.
These limits are stated, not corrected for.

## Running it

Same routine as attempt 2: one ccx33, firewall TCP/22 from the operator address, `delete-by`
label, a public clone at the frozen commit, then

```sh
run.py <out-pilot>   --plan short --capacity vps-pilot   --delete-by <UTC>
run.py <out-qualify> --plan short --capacity vps-qualify --pilot <out-pilot>/capacity.json --delete-by <UTC>
```

`report.py <out-qualify> <dataset>` re-derives the result from raw intervals. The box is deleted
in the same command that pulls the last artifact.
