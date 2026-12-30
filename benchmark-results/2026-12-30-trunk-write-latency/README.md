# Trunk rebuild contention: qualification pending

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

No new paid host has been provisioned or qualification performed for this amendment. The pending
allocation plan is one dedicated ccx43 in Ashburn, maximum 24 hours and $15. Provisioning requires
owner approval. No hosted model inference is part of this study.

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
