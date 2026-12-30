# Standard CI host qualification, 2026-12-30

The local attempt without an idle preflight was stopped and remains unqualified. Three later
attempts failed their initial idle preflight. No timing result from any local attempt is used
for adoption, and no timing numbers were inspected to set this amendment.

Run the unchanged oracle and full/indexed/indexed/full JMH sequence on one standard macOS
GitHub Actions runner in this public repository. This is an ephemeral CI host, not a dedicated
physical benchmark machine. Report its hardware and JVM and keep the result a same-host component
comparison, never a deployment throughput promise. No paid runner or separately provisioned
machine is used. The >=90% idle threshold, workload inventory, forks, iterations and decision gate
remain unchanged. Use --no-daemon so Gradle exits before the preflight preceding measurement.
Retain every CI attempt and its preflight, runtime hashes, oracle output and raw observations.

The first CI attempt failed its initial idle check (39-51% idle), with operating-system startup
services active and no Java/model workload. No build, oracle or timing ran. Permit bounded waiting
for up to 18 readiness windows, retaining each failed window. The >=90% threshold and all timing
settings stay unchanged. This waits for resources; it never retries a measurement or its outcomes.
