- The trunk re-derivations that follow a PUT, a supersession or a DELETE embed their replacement
  trunks outside the segment's trunk lock. Under the lock they plan again, check that every text to
  embed was prepared, and commit (#656). When a write changed the trunk meanwhile, the work is
  prepared again, at most `Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS` (3) times, and then runs under the
  lock as before. `/config` reports `trunkEmbeddingRetries`, `trunkEmbeddingLockFallbacks` (only
  exhausted attempts, not a preparation that threw) and `trunkEmbeddingMaxAttempts`.
- A trunk rebuild (`POST /api/v1/memories/trunks`) plans and embeds outside the segment's trunk
  lock once, skipping anchors the change log already shows touched. Under the lock it reads only
  that change log, in which each re-derivation, and each rebuild, notes what it changed: the claims
  it was asked about, and the trunks it retired, wrote or kept. The rebuild commits every anchor
  nothing touched, and leaves a touched anchor to the writes' own re-derivations, which keep it
  current (#656, owner decision 2027-01-01). An anchor deferred `Memory.MAX_TRUNK_DEFERRALS` (3)
  rebuilds in a row is taken under the lock by the next one. `/config` reports
  `trunkRebuildDeferrals`, `trunkRebuildForcedAnchors` and `trunkRebuildMaxDeferrals`. Each rebuild
  logs one INFO line with its outcome, anchors deferred and forced, texts embedded, and
  milliseconds preparing, waiting for the lock and holding it.
  `memory-bench/harness/trunk_rebuild_diagnostic.py` collects those lines.
- Trunk contention study (#656): attempts 5 and 6, each frozen before its data, and two diagnostic
  runs (not of record), are re-derived by `regenerate_attempt5.py`, `regenerate_attempt6.py` and
  `regenerate_diagnostic.py`. Attempt 6 on the shipped build found write contention materially
  reduced against attempt 4 for PUT and DELETE. Its rebuild-latency rule was not met: the median
  contended rebuild p50 was 4,498.9 ms against a bound of 896.9 ms, and the p99 was 45,732.7 ms
  against 45,718.7 ms. The owner accepted the build, treating rebuild latency as background work;
  cutting it under write load is #870.
- Breaking, `memory-core` (#656): `ClaimTrunk.rederiveCiting` and `ClaimTrunk.rederiveSuperseded`
  now take the re-derivation's instant as a `Supplier<Instant>`, read under the segment lock, and a
  `ready` predicate asked before anything changes. The new `ClaimTrunk.planCiting`,
  `ClaimTrunk.planSuperseded` and `ClaimTrunk.rederivedFrom` compute replacements without changing
  anything, and `ClaimTrunk.Rederived.NOT_READY` is what a refused `ready` returns. The earlier
  signatures of both, which took an `Instant` and no `ready`, are removed.
