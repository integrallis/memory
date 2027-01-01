# Deferral rerun amendment, 2027-01-01: attempt 6, the option-B build

Attempt 5 (`attempt-5-ccx33-optimistic/`) ran the optimistic build. The owner did not accept its
rebuild slowdown: contended rebuilds fell to 9–11 per fork at a p50 of 15–24 s. A diagnostic found
the cause (`diagnostic-2027-01-01-rebuild-phases.txt`). Every optimistic attempt re-planned the
segment under the lock, almost every attempt was stale, and the under-lock fallback held the lock
for 8–40 s.

The owner then chose option B with a deferral bound (2027-01-01):
- A rebuild plans and embeds outside the segment's trunk lock once.
- Under the lock it reads only the change log of what the writes' re-derivations changed while it
  prepared.
- It commits every candidate whose anchor no change touched, and leaves each touched anchor to
  those re-derivations, which keep it current.
- An anchor deferred `Memory.MAX_TRUNK_DEFERRALS` = 3 rebuilds in a row is taken under the lock by
  the next one.

This amendment is written and pushed before any attempt-6 interval exists. No attempt-6 outcome
informed it. Its rules were written before a second diagnostic box ran this build (2027-01-01,
not of record, VPS log). That diagnostic changed no rule or threshold: its 12 contended rebuilds
took 0.9–41.2 s, with lock holds of 22–810 ms and 1,595 anchor deferrals.

## What runs

Exactly [PROTOCOL-short.md](PROTOCOL-short.md) with [AMENDMENT-paged-inventory.md](AMENDMENT-paged-inventory.md):
- the same native population, trace, six forks in B/C, C/B, B/C order, model, workers and
  `-Xmx8g`;
- the same gates, pilot capacity rule, 22-hour ceiling and overlap floor;
- the same runner, reporter and harness files;
- one dedicated ccx33.

The only change is the source under test: the commit that adds this file. Both arms run that build
in the same run. The server log keeps one INFO line per rebuild, with its outcome, anchors deferred
and forced, texts embedded while preparing and under the lock, and the milliseconds preparing,
waiting for the lock and holding it.

## Decision rules, fixed now

1. **Write rules, unchanged.** Rule 1 is PROTOCOL-short.md's within-run rule: a material contention
   signal needs contended p99 above baseline in all three pairs and a median paired p99 ratio of at
   least 1.20 for at least one method. Rule 2 is AMENDMENT-optimistic-rerun.md's improvement rule,
   with R4 as attempt 4's median paired ratio (PUT 1.899, DELETE 6.506) and R6 this run's:
   - materially reduces contention when R6 <= R4 / 1.20;
   - materially increases contention when R6 >= R4 × 1.20;
   - otherwise there is no material change detected at this trace length.

   Rule 2 is a cross-run comparison on two ccx33 instances.
2. **Rebuild-latency rule (new).** Attempt 4's contended forks each ran 210 rebuilds. Their rebuild
   p50 was 747.4, 763.6 and 726.7 ms (median **747.4 ms**), and their nearest-rank p99 was 61,762.3,
   38,098.9 and 36,560.1 ms (median **38,098.9 ms**). `regenerate_attempt6.py` re-derives these
   figures from the attempt-4 archive and refuses if they differ. This build's rebuilds are **no
   worse** when, over its three contended forks:
   - the median rebuild p50 is <= 747.4 × 1.20 = **896.9 ms**; and
   - the median rebuild p99 is <= 38,098.9 × 1.20 = **45,718.7 ms**.

   Otherwise they are worse, and that is the result. The 1.20 factor is the protocol's own
   materiality threshold. A contended client is closed-loop, so the rebuild count per fork is
   reported beside these figures and is not a rule.
3. **Deferral-lag report, descriptive only.** From the server log, per contended fork: rebuilds,
   anchors deferred and forced per rebuild (total, p50 and max), and rebuilds with any forced
   anchor. No rule reads it.

## Correctness controls

- The functional control and every fork's state and content checks must pass, unchanged. A failure
  means no verdict.
- Build identity: every fork's `/config` must report `trunkRebuildMaxDeferrals` = `3`, which only
  this build reports, and the receipt's source must be the commit that adds this file.
- The implementation's own tests, in CI at that commit:
  - `TrunkRebuildDeferralTest`: deferral under PUT and DELETE; the bound under sustained hub
    writes; no loss; no stale vectors; erasure during preparation, including when every trunk is
    kept; concurrent rebuilds; a rebuild as of an instant before a write.
  - `TrunkReDerivationOrderTest` (orders C and D).
  - `OptimisticTrunkEmbeddingTest`.

  The reviewer's stress probe is reported as run.
