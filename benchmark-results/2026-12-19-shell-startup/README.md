# Shell readiness qualification (#402): measurement pending

The shell behavior and local correctness checks pass. **No startup timing result is reported.**
Four preflights found the development host busy and stopped before collecting any observation.
The frozen [protocol](PROTOCOL.md), Java probe and independent report are ready for the recorded dev-desktop condition defined by the pre-data amendment.
The two-second acceptance item remains open; this record does not close #402.

The first executable attempt on 2026-12-30 failed before its first prompt: opening a fresh
collection asked the lazy embedder for its dimension and invoked its model factory. The retained
[failed attempt](failed-eager-embedder-1/status.json) includes the original receipt, oracle reports,
empty observation stream and stack trace. No weights were fetched: the probe's factory throws.
The candidate product fix defers only a new, absent collection until the first actual vector
operation. The probe, sample population, timing gate and model-open assertions are unchanged.
A further attempt is warranted only after this product fix passes its correctness checks.

The preflight observations are retained in [preflight-deferred.json](preflight-deferred.json).
They are scheduling failures, not failed timing trials. No threshold was relaxed and no other
user's process was stopped. Read-only inventories also found no existing Hetzner or Vultr servers,
or running/stopped EC2 instances in the documented `us-east-1` region. No machine was provisioned.

Local correctness: the complete CLI check, distribution build, reachability and E2E property
coverage passed with published dependencies only. The shell regressions cover memory-ID/profile
completion, prompt context and sanitization, fatal/explicit/EOF exit behavior, bounded session
cache isolation and erasure, and active-request interruption in human and JSON output. The
interruption test requires a second request before the first response is released.

To measure, use a clean checkout, JDK 25, and build first:

```bash
./gradlew :memory-cli:check :memory-cli:installDist :verifyReachability :verifyE2eCoverage -PreleasedArtifactsOnly=true
./gradlew --status
# Only after confirming no other build is active:
./gradlew --stop
python3 benchmark-results/2026-12-19-shell-startup/measure.py
```

The runner refuses a dirty checkout, existing observations, incomplete correctness reports,
insufficient disk or CPU-active Java/Python workloads. Desktop and OS activity remains recorded. It records runtime jar hashes, JDK, hardware, process
preflight, source commit and functional/timing observations. If it completes, run the report tests
and replace this pending status with the observed result; enable `summarize.py` in the regeneration
manifest. The report refuses missing sessions, wrong phases/sources, model opens, bad prompt
context, nonzero exits and inconsistent timers. Its current tests use invented rows only:

```bash
python3 -m unittest discover -s benchmark-results/2026-12-19-shell-startup -p test_summary.py
```
