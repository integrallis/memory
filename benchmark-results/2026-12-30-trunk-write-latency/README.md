# Trunk rebuild contention: full qualification refused on capacity

The original GitHub attempt exhausted its 13,320-second execution budget after the complete
1,020-command baseline and 137 commands in the first contended fork. It did not complete the
required three pairs. There is no qualifying p99 comparison or null-effect verdict.

Every downloaded artifact from run `52749657833` is retained losslessly in
`attempt-1-github/`; `publication.json` records original and compressed hashes. These partial
observations inform capacity planning only. They are never combined with another attempt.
`python3 verify_archive.py` checks the complete file set against those hashes, the original
manifest, the timeout receipt and the retained command counts. CI runs this archive check.

The original [protocol](PROTOCOL.md) and [PUT-contract correction](AMENDMENT-put-contract.md)
remain. The [capacity amendment](AMENDMENT-vps-capacity.md) defines a bounded same-host pilot
before any new full workload. The new source uses Vectors 0.1.52 and requires fresh qualification;
the original source and runtime remain recorded with the failed attempt.

## Attempt 2: ccx33 capacity pilot (refused full qualification)

The [host amendment](AMENDMENT-ccx33-host.md), committed in `26f84fb7e` before the box existed,
replaced the ccx43 with one dedicated Hetzner ccx33 (8 vCPU, 32 GB, fsn1), the largest dedicated
server the account allows. Nothing else changed. The box cloned the public repository at that
commit, ran `run.py --capacity vps-pilot`, then `run.py --capacity vps-qualify` against that pilot,
and was deleted about 33 minutes after creation. `attempt-2-ccx33/` keeps every file the box
produced, gzip-compressed, with original and compressed hashes in `publication.json`. The host
spec (`lscpu`, kernel, JDK package, `java -version`, meminfo, clean-checkout status) is in
`attempt-2-ccx33/host/`.

`python3 regenerate_capacity.py` verifies the archive and the pilot receipt, re-derives the
projection from the pilot's arm durations, and repeats the runner's budget rule. Its output is
committed as [`attempt-2-capacity.txt`](attempt-2-capacity.txt). The pilot projected
342,348 seconds for the unchanged six forks. The qualification budget at the moment of refusal was
79,200 seconds, so the admissible projection was at most 75,600 seconds. The runner refused with
`pilot projection exceeds capacity including one-hour evidence reserve`, and no qualification fork
ran. Almost all of the projection comes from the contended arm, which took 1,468.2 seconds for 20
warm-up writes against 21.8 seconds in the baseline. These are capacity observations from warm-up
commands. They are not a latency result.

Under the frozen protocol, #656's latency measurement is still not done. The full trace on this
host would need about four days of box time. Running it needs an owner decision: either a
lifetime amendment past 24 hours, which the runner's 24-hour window would also have to allow, or a
different protocol frozen before data. Neither was made here. No hosted model inference is part of
this study.

The pilot always seeds all 2,764 native claims but executes only the first twenty original warmup
commands in each arm. Its output is a capacity estimate, never a performance result. The full run
refuses a different-source/different-host pilot or a projection beyond available time. If admitted,
it starts a new seed and executes the unchanged six forks and all 1,020 commands per fork.

The independent reporter rejects pilot/incomplete receipts, checks native inputs and final state,
compares all actual overlap intervals and re-derives the complete result. To check the instrument:

```sh
python3 -m unittest discover -s memory-bench/harness -p 'test_trunk*.py'
```

A successful result would address #656's remaining latency measurement. Until that result exists,
#656 stays open. These are synthetic functional controls and published-data workload instruments;
they do not establish production traffic behavior, an SLA or answer quality.

## Attempt 3: short plan (frozen before its data)

After the attempt-2 refusal, the owner chose a shorter trace sized for about 20 hours on one
ccx33. [PROTOCOL-short.md](PROTOCOL-short.md) keeps the decision rule, the metric, the three
pairs and every gate. It shortens the trace to 10 warm-ups and 200 measured writes (100 per
method) and scales the overlap floor to the same 20%. `run.py --plan short` runs it. The plan's
reduced power is quantified there, from `power_short.py` (output in
[`power-short.txt`](power-short.txt)): a null from this plan does not rule out effects below
about 5–10×.
