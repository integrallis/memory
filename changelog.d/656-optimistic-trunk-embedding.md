- A trunk is embedded outside the segment's trunk lock, and the lock is held only to re-plan,
  check that the embedded texts are still the trunk's, and commit (#656). This covers rebuilds and
  the re-derivations that follow a PUT, a supersession or a DELETE. When a write changed the trunk
  meanwhile, the work is prepared again, at most `Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS` (3) times,
  and then runs under the lock as before. `/config` reports `trunkEmbeddingRetries`,
  `trunkEmbeddingLockFallbacks` and `trunkEmbeddingMaxAttempts`. A supersession's re-derivation no
  longer retires a trunk when its replacement is that same trunk, written by a re-derivation that
  ran first; before, two interleaved re-derivations could leave the claims in no current trunk.
- Trunk contention study (#656), attempt 5, the paired rerun on this build, frozen before data in
  `AMENDMENT-optimistic-rerun.md`: on one ccx33 the within-run rule still finds a material
  contention signal (median paired p99 ratios PUT 1.264, DELETE 1.266). Against attempt 4 (1.899 and
  6.506) it materially reduces contention for both methods. Contended rebuilds ran 9 to 11 times
  per fork, with a p50 of 15 to 24 s, against attempt 4's 210 at about 0.75 s.
  `regenerate_attempt5.py` re-derives it.
- A trunk rebuild logs one INFO line with its outcome, attempts, texts embedded and, per attempt,
  milliseconds preparing, waiting for the segment lock and holding it (#656 diagnostics).
  `trunkEmbeddingLockFallbacks` no longer counts a preparation that threw. The diagnostic harness
  `trunk_rebuild_diagnostic.py` collects those lines under the contended rebuild loop.
- Trunk contention study (#656): a diagnostic ccx33 run shows what made optimistic rebuilds slow.
  Re-planning under the lock cost what a whole earlier rebuild did. Each rebuild embedded hundreds
  of trunk texts, because one claim is cited by many trunks. The under-lock fallback held the lock
  for 8 to 40 s. `regenerate_diagnostic.py` re-derives it (diagnostic only, no rule).
- A trunk rebuild prepares and embeds outside the segment lock once. Under the lock it reads only a
  change log of what write re-derivations changed meanwhile, commits every untouched anchor, and
  leaves touched anchors to those re-derivations, which keep them current (#656, option B). An
  anchor deferred `Memory.MAX_TRUNK_DEFERRALS` (3) rebuilds in a row is taken under the lock by
  the next one. `/config` reports `trunkRebuildDeferrals`, `trunkRebuildForcedAnchors` and
  `trunkRebuildMaxDeferrals`. A rebuild no longer retries, and the embedding retry counters now
  count write re-derivations only.
- Trunk contention study (#656), attempt 6 on the option-B build (frozen in
  `AMENDMENT-deferral-rerun.md`): write contention is materially reduced against attempt 4 for PUT
  and DELETE, but the rebuild-latency rule is not met. The median contended rebuild p50 is
  4,498.9 ms against a bound of 896.9 ms, and the median p99 is 45,732.7 ms against 45,718.7 ms.
  `regenerate_attempt6.py` re-derives it. The owner accepted option B anyway, treating rebuild
  latency as background work, and left cutting it under write load to a follow-up.
