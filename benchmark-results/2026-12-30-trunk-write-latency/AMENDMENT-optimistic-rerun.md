# Paired-rerun amendment, 2026-12-31 — attempt 5, the optimistic trunk embedding build

Attempt 4 (`attempt-4-ccx33-paged/`) found a material contention signal for PUT and DELETE. Its
median paired p99 ratios were 1.899 (PUT) and 6.506 (DELETE). The owner chose optimistic
pre-embedding with validation and retry (#656, 2026-12-31). A trunk is embedded outside the
segment's trunk lock. The lock is held to plan again, check that the texts embedded are still the
trunk's, and commit. When a write changed the trunk meanwhile, the work is prepared again, at most
`Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS` (3) times, and then runs under the lock as before.
[PROTOCOL.md](PROTOCOL.md) requires any implementation to bring "its own correctness controls and a
paired rerun of this unchanged trace". This amendment defines that rerun. It is written and pushed
before any attempt-5 interval exists, and no attempt-5 outcome informed it.

## What runs

Exactly [PROTOCOL-short.md](PROTOCOL-short.md) with [AMENDMENT-paged-inventory.md](AMENDMENT-paged-inventory.md):
- the same native population, trace (10 warm-ups, 100 measured writes per method) and six forks
  in B/C, C/B, B/C order;
- the same model, workers, `-Xmx8g`, gates, pilot capacity rule, 22-hour ceiling and overlap floor;
- the same runner, reporter and harness files, byte for byte;
- one dedicated ccx33 under the host amendment.

The only change is the source under test: the commit that adds this file, which carries the
optimistic build. Both arms run on that build in the same run. The protocol pairs forks on one
runner, so the baseline is a fresh baseline arm on the same box, never attempt 4's retained
baseline.

## Decision rules, fixed now

1. **Within-run rule (unchanged):** a material contention signal requires contended p99 above
   baseline in all three pairs and a median paired p99 ratio >= 1.20 for at least one method. A
   failure is published as "no material signal detected at this trace length", with
   PROTOCOL-short.md's power caveats.
2. **Improvement over attempt 4, per method.** Let R4 be attempt 4's median paired p99 ratio (PUT
   1.899, DELETE 6.506) and R5 this run's.
   - The optimistic build **materially reduces contention** for a method when R5 <= R4 / 1.20.
   - It **materially increases contention** for a method when R5 >= R4 × 1.20.
   - Otherwise there is **no material change detected at this trace length** for that method.

   The 1.20 factor is the protocol's own materiality threshold. This compares two runs on two
   ccx33 instances. It is reported as a cross-run comparison, not a paired one, and it is never
   combined into a single estimate.

## Correctness controls

- The functional control and every fork's state and content verification must pass, unchanged
  (`report.py`). A failed control or check means the run has no verdict, and that is published as
  such.
- Build identity: every fork's captured `/config` must report `trunkEmbeddingMaxAttempts` = `3`,
  which only the optimistic build reports, and the receipt's `sourceCommit` must be the commit
  that adds this file.
- The implementation's own tests, in CI at that commit: `OptimisticTrunkEmbeddingTest`. They cover
  a PUT and a DELETE beside a rebuild, two interleaved supersessions (no lost update), no stale
  embedding on any current trunk, and the bounded retry with its under-lock fallback. No unsafe
  stale-trunk window may be traded for latency. Any state-check failure is a correctness failure of
  the build, not noise.

What this rerun does not observe: the runner captures `/config` only when each fork's server starts,
so per-fork retry and fallback counts during the trace are not recorded. The runner is kept byte
for byte so attempt 4 still regenerates. The counters are on `/config` for operators, and the
implementation's tests check them.
