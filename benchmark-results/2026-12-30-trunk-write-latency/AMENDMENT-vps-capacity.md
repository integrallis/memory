# Resource amendment, 2026-12-30 — before the next attempt

The original GitHub attempt at source `3ae8cdd1f` exhausted its 13,320-second allowance during
its first contended fork. Its baseline completed; partial contended observations cannot establish
three-pair p99 overhead. Every downloaded file is retained losslessly under `attempt-1-github/`,
with original and compressed hashes in `publication.json`. Nothing is spliced into a later run.

The next implementation uses current main (including Vectors 0.1.52) and records its new exact
source and runtime hashes. It is a fresh qualification, not a continuation of the old timed fork.
The native MQuAKE population, write trace, warmups, replica order, model, workers, heap,
contention-coverage and material-signal thresholds are unchanged. No outcome informed a smaller
population or a changed acceptance threshold.

Subject to explicit approval for new paid capacity: one Hetzner ccx43 in Ashburn, 16 dedicated
vCPU, 64 GB RAM, 360 GB local disk, Ubuntu 24.04. The live provider price is USD 0.528/hour;
maximum lifetime 24 hours and USD 15 including IPv4, no additional billable resources. Record the
actual allocation and deletion deadline externally before creation. No hosted model calls.

First run `--capacity vps-pilot --delete-by <UTC>`: same complete native seed and a fresh store
for each of baseline/contended, but only the original first twenty warmup commands. Limit this
cost pilot to one hour. It is never a qualification or p99 result. Project the complete 1,020
commands and all three pairs from their observed arm durations plus setup, with a fixed 50%
contingency. A failed pilot or a projection beyond remaining capacity minus a one-hour evidence
reserve refuses the full run; do not tune the population or retry until the projection passes.

`--capacity vps-qualify --pilot <capacity.json> --delete-by <UTC>` requires a complete pilot from
the identical source and host identity. Its time budget is at most 22 hours and at most the time
remaining before host deletion minus fifteen minutes. It starts a new native seed and all six
fresh forks; no pilot intervals enter qualification. Standard GitHub mode retains its original
3.7-hour inner deadline and is explicitly labelled.

All original correctness, idle-host, source/runtime and disk-headroom gates remain. The independent
reporter refuses pilot receipts and requires the capacity projection for VPS qualification.
Retain failures and all raw intervals. Copy and hash evidence before deleting only this newly
owned server and its network resources; verify their absence. No indefinite host retention.
