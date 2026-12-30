# Write latency during trunk rebuilding (#656)

Freeze this protocol before timing. The question is whether the existing synchronous trunk lock
adds material caller latency to PUT and DELETE when a full rebuild is active. This is a server
component experiment on a dedicated runner, not a claim about production traffic or a server SLA.
No quality, answer-accuracy or model ranking claim follows from it.

## Population and trace

Use the existing pinned MQuAKE-CF-3k-v2 source from the admission harness: repository revision
`fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd`, file SHA-256
`f82091cbb668cef8f2537f79f1768af1840184450b347ff8c344336090ddc71e`, MIT.
Take the first occurrence of each `(subject, relation_id)` in native case/rewrite order. Retain
its original target, new target, prompt, case and rewrite index. This produces 2,764 original
claims over 2,580 subjects; repeated original targets agree. No performance outcome informed this
population. Render each text from the native prompt, subject and original target; the update uses
that rewrite's published new target. These are published counterfactual edits used as a workload,
not assertions about real people and not a natural production request distribution.

Seed one partition with every original claim, using the normal REST admission path and explicit
HUMAN authority. Build trunks once through POST /api/v1/memories/trunks; retain the returned IDs,
record hashes, source coverage and actual trunk count. Use fixed trunk strategy, maxHops=3,
maxClaims=40. Every command must have its expected HTTP outcome and observed state transition.
An input refused unexpectedly invalidates the run; do not drop it and continue.

For the first 1,020 distinct claims in this same order, alternate PUT to the published new target
and DELETE of the original. The first 20 are warm-up commands; retain them separately. Time the
remaining 1,000 (500 of each method) without think time from one client. Each claim is mutated once.
Keep every command, start/end monotonic timestamp, status, returned ID and response hash. A fresh
copy of the same seeded store starts each fork; no mutation state carries between arms.

## Arms and runtime

Baseline: no concurrent maintenance after the initial trunk build. Contended: a second client
continuously calls the same POST /trunks, starting before the warm-up trace and stopping after the
write trace. Retain all rebuild requests, responses and start/end intervals. Report which write
intervals actually overlap a rebuild. Do not equate requested concurrency with observed overlap.
Require at least one successful overlapping rebuild and at least 100 overlapping writes per method;
otherwise record an insufficient-contention result, not a null effect. Report all-write and
observed-overlap distributions separately, without discarding non-overlapping requests.

Run three fresh JVM forks per arm in baseline/contended, contended/baseline, baseline/contended
order on the same runner. Use JDK 25, -Xmx8g, the released all-MiniLM-L6-v2 local ModelJars embedder
with two workers, no generation model or remote inference, recency/profile defaults unchanged,
and durable embedded stores. Capture the complete /config and actual model/runtime artifact hashes.
Warm the model and initial trunk path outside measured requests. Record source commit, bootJar,
JVM flags, hardware, CPU allocation, memory, host/runtime hashes and any failed attempt.

Use a standard GitHub-hosted Ubuntu runner exclusively for this experiment, with a four-hour job
ceiling; do not provision paid capacity. Build/download before the preflight, stop only this run's
Gradle daemon, and require three consecutive idle samples >=90% with no competing build/model
process before each fork. Require free disk >=2 times the retained workspace. No timing from a
failed preflight is qualifying. Preserve failures rather than retrying outcomes or reducing data.

## Correctness and reporting

Before timing, a bounded functional control must prove both methods use actual HTTP endpoints,
the trace is identical across arms, changed/deleted claims no longer appear as current trunk
sources after both operations settle, and concurrency really overlaps. A constructed blocking
embedder may test the orchestration/lock boundary only; it must never supply published latency.
An independent report must reject missing commands, duplicate IDs, changed trace/population,
unexpected status, absent source/runtime hashes, and insufficient sample counts.

Publish per-fork p50 and nearest-rank p99 for PUT, DELETE and rebuilds, exact sample counts,
errors, observed overlap and all raw times. A material contention signal requires contended p99
above baseline in all three pairs and a median paired p99 ratio >=1.20 for at least one method.
The threshold is a decision aid, not a statistical population confidence claim. If it fails,
retain the synchronous design and publish the null/insufficient result. If it passes, retain the
baseline result before proposing either optimistic pre-embedding with validation/retry or queued
re-derivation. Any implementation then needs its own correctness controls and a paired rerun of
this unchanged trace; no unsafe stale-trunk window may be traded for latency.
