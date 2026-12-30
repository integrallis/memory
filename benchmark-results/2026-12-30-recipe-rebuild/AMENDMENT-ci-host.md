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
