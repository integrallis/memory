# Shell readiness qualification (#402)

**The frozen warm-JVM gate passes.** All 60 measured sessions reached the first prompt in
less than 2,000 ms, opened no model, created their fresh store and exited cleanly. All 78 sessions
are retained, including three first-use observations and fifteen warmups.

| Phase | Sessions | Prompt median (ms) | Prompt maximum (ms) |
|---|---:|---:|---:|
| First use in each fresh JVM | 3 | 482.941 | 492.871 |
| Warmup | 15 | 38.704 | 48.817 |
| Measured warm JVM | 60 | 18.003 | 45.805 |

[Raw observations](observations.jsonl), [receipt](metadata.json), [independent summary](summary.json)
and [correctness reports](oracle/) identify source
`d916566f45eddcba3eae0065885dfd4135e04ec9`, runtime JAR hashes, JDK, hardware and background
process snapshots. [Publication hashes](publication.json) record path-only scrubbing of operator accounts;
numeric observations and runtime digests are unchanged. The immutable source is `records/2026-12-30-shell-startup-fixed`.

This is headless JLine readiness on the recorded Intel Mac development desktop with a fresh empty
embedded store. It is not external-process cold start, native-image latency, model loading,
populated-store startup, terminal-device initialization or remote-server latency. There is no
baseline arm and no speedup claim. The [protocol](PROTOCOL.md) and instrument were unchanged
between executable attempts; the pre-data environment amendment remains explicit.

The first executable attempt failed before its first prompt: opening a new collection asked the
lazy embedder for its dimension and invoked its model factory. The [retained failed attempt](failed-eager-embedder-1/status.json)
includes its receipt, oracle reports, empty observations and stack trace. No weights were fetched:
the probe's factory throws. A test reproduced this production defect before the fix. The fix defers
only an absent collection until an operation needs vectors; existing indexes retain eager recipe
verification, recovery and purge. The repeated workload was justified by that product correction,
not a timing retune. Index migration, 1,000-record reopen and physical erasure after the first
write pass, along with the full CLI checks and reachability gates.

The preflight observations are retained in [preflight-deferred.json](preflight-deferred.json).
They are scheduling failures, not failed timing trials. No threshold was relaxed and no other
user's process was stopped. Read-only inventories also found no existing Hetzner or Vultr servers,
or running/stopped EC2 instances in the documented `us-east-1` region. No machine was provisioned.

Local correctness: the complete CLI check, distribution build, reachability and E2E property
coverage passed with published dependencies only. The shell regressions cover memory-ID/profile
completion, prompt context and sanitization, fatal/explicit/EOF exit behavior, bounded session
cache isolation and erasure, and active-request interruption in human and JSON output. The
interruption test requires a second request before the first response is released.

Regenerate the result without repeating timing:

```bash
python3 -m unittest discover -s benchmark-results/2026-12-19-shell-startup -p test_summary.py
python3 benchmark-results/2026-12-19-shell-startup/summarize.py
```
