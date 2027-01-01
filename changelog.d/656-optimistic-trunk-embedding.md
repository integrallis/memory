- A trunk is embedded outside the segment's trunk lock, and the lock is held only to re-plan,
  check that the embedded texts are still the trunk's, and commit (#656). This covers rebuilds and
  the re-derivations that follow a PUT, a supersession or a DELETE. When a write changed the trunk
  meanwhile, the work is prepared again, at most `Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS` (3) times,
  and then runs under the lock as before. `/config` reports `trunkEmbeddingRetries`,
  `trunkEmbeddingLockFallbacks` and `trunkEmbeddingMaxAttempts`. A supersession's re-derivation no
  longer retires a trunk when its replacement is that same trunk, written by a re-derivation that
  ran first; before, two interleaved re-derivations could leave the claims in no current trunk.
