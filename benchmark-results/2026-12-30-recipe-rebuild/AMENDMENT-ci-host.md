# Qualification host amendment, 2026-12-30

The local correctness control passed at 0851bc71984b8bea82a26587db5e48fad3b2e20c.
Both local cost attempts failed their initial idle preflight and produced no qualification
observations. Their files remain under the external audit record. No threshold or workload changes.

Run a fresh control and all three fresh-JVM replicates on one standard macOS GitHub Actions
runner in this public repository. Record its hardware, JVM, source and runtime hashes. This is
an ephemeral CI host, not a dedicated physical benchmark server; cost is descriptive for this
ten-paragraph scope and must not become a deployment latency claim. Inference remains in-process
and CPU-only. No model API, paid runner or separately provisioned machine is used.

The same >=90% idle preflight and absence of active workloads remain required before timing.
Gradle uses --no-daemon so a build process does not remain active during the observations.
The CI artifact retains failed preflights and interrupted observations as well as successful ones.
New runner source requires a fresh control at that same source before qualification.

The first CI control stopped before opening models: the pinned HotpotQA file was only present
in the local research clone. Fetch the identical file at that clone's immutable commit and verify
its existing DatasetSource digest. Store corpus text outside uploaded artifacts. No input changes.
Before timing, bounded readiness polling may wait up to 18 windows for startup activity to settle;
each failed window is retained, the idle threshold stays unchanged, and measurement is never retried.

The second CI control passed all correctness assertions, but all 18 macOS readiness windows
failed. Before any qualified timing was produced, move this experiment to a standard Ubuntu
runner. Keep the same models, inputs, fresh control and three replicates, heap, threads and
idle threshold. Linux samples use aggregate /proc/stat deltas over two seconds, excluding
guest double-counting and treating iowait and steal as busy. Retain every accounting sample.
Do not pool timings across hosts or operating systems. This changes host availability only.
