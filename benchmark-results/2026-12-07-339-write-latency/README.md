# #339: remember latency with and without the vector write log

I wrote and committed this protocol before any run, and before the bench box existed. The result
section is added after the run and changes nothing above it.

## Question

#339's acceptance asks for "disk and latency reduced by stated amounts". Disk was measured (E129,
`2026-11-09-vector-commit-cadence/`) and write bytes since #516 (`IncrementalWriteTest`,
`VectorCommitCadenceTest`). Latency was never measured on a dedicated host: E129 recorded laptop
timing as a smoke check only (`2026-11-09-vector-commit-cadence/README.md:86-87`). The owner kept the
latency criterion on 2026-12-07 and approved a EUR 2 cap for one ccx33 run.

This record measures the latency of one `remember` with the write log (main) against the same build
with the write log forced off, the full-generation commit that every write made before #516.

## Background (read at source, `origin/main` 9fe1c05a9)

- `VectorCollectionIndex` takes a `writeLog` flag in its constructor. Every persistent opener passes
  `shipping == null` (`memory-store-vectors/.../VectorCollectionIndex.java:514`, `:573`, `:852`), so
  a local collection appends each commit to `vectors/memory-writes.log` and folds it into a generation
  once the log holds a quarter of the generation's bytes, minimum 1 MiB (`FOLD_DIVISOR` `:209`,
  `FOLD_MINIMUM_BYTES` `:216`).
- `MemoryStore.remember(record, embedding)` (`memory-core/.../MemoryStore.java:3207`) writes the
  record, then `commitIndexes()` once (`rememberLocked`, `:3238-3243`): the vector index commit is
  where the two arms differ.

## Hypothesis

With the write log on, a remember writes a frame of a few KB instead of a whole generation (about
2.4 MB at 10^3 records and 23 to 27 MB at 10^4 in E129), so its latency is lower and the gap grows
with the store. The folds, a full generation once per quarter-generation of log, show up in p95 and
the mean of the write-log arm.

## Arms (built locally, same commit, same harness jar)

- **main**: this commit's runtime classpath, unchanged.
- **logoff**: the same commit with `logoff.patch` applied, which replaces `shipping == null` with
  `false` at the three sites above and changes nothing else. `build.sh` builds it in a detached
  worktree of this commit, checks the patch hit all three sites, and refuses if the two arms' jars
  differ in anything but `memory-store-vectors`.

Both arms are compiled with `-PreleasedArtifactsOnly=true`. `build.sh` records every jar's sha256 in
`dist/jars.sha256`; the bench copies it to `raw/`.

**The arm is observable from the run, not from the jar name.** At trial teardown the harness writes
the collection's generation number at trial start and end, the remembers made, and the write log's
size to `raw/<run>.sidecar.jsonl`. The run is void unless logoff made exactly one generation per
remember with no log file, and main made fewer than one generation per ten remembers with a log
file present.

## Harness and workload

JMH 1.37 (the established harness the working agreement names; the repo has no JMH module, so
`build.sh` compiles `harness/bench339/WriteLatencyBench.java` with JMH's annotation processor against
the arm's classpath, copied out by `benchlibs.init.gradle`).

- Store: `MemoryStore(InMemoryDocumentStore, VectorCollectionIndex.persistentIn(dir, 384),
  Bm25TextIndex)`, the construction of `memory-bench/.../VectorCommitCadence.java`. The fixture of N
  records enters the persistent collection in one commit (`MemoryStore.reindex`), as there.
- Records: synthetic and seeded: 60 words drawn from a seeded 2,048-word vocabulary of random
  lower-case strings, and a seeded Gaussian 384-dimensional unit vector. The write path's cost
  depends on bytes written, not on meaning; no retrieval quality is measured.
- Measured call: one `store.remember(record, vector)` of a record not yet stored. The next record and
  vector are built after the call, untimed.
- Mode: `SingleShotTime`, batch size 1, unit microseconds: every JMH iteration is one remember, so
  every iteration is one sample.
- The store grows by one record per iteration, warm-up included. N is the store size at the start of
  the trial; the measured window is stated with it:

| N (`records`) | warm-up remembers | measured remembers | measured window (store size) | forks per arm |
|---|---|---|---|---|
| 1,000 | 100 | 1,000 | 1,100 to 2,100 | 5 |
| 10,000 | 100 | 3,000 | 10,100 to 13,100 | 3 |

The windows are long enough for the main arm to fold inside them: about every 450 remembers at 1,000
(the 1 MiB minimum) and, at 10,000, once the log reaches a quarter of a generation of roughly 22 MB,
about 2,500 remembers. The folds are counted from the sidecar, not assumed (warm-up included): if no fold falls in
the 10,000 trial, the main arm's mean and p95 there are reported as excluding fold cost.

10,000 has fewer forks because logoff writes a whole generation of 10,000 to 13,000 records per
remember; the effect expected is several-fold, not a few per cent. A difference smaller than the
fork-to-fork spread is reported as a null, not as an effect.

## Box, JVM and order

- One Hetzner ccx33 (8 dedicated vCPU AMD, 32 GB), hel1, Ubuntu 24.04, Temurin JDK 25 from Adoptium.
  EUR 0.2219/h as printed by `hcloud server-type describe ccx33` on 2026-12-07.
- Recorded in `raw/machine.txt`: `uname -a`, `lscpu`, `/proc/meminfo`, `lsblk`, the filesystem under
  the JMH temp directory (`findmnt`), `java -version`.
- Each JMH run: `-f 1`, JVM flags `--add-modules=jdk.incubator.vector
  --enable-native-access=ALL-UNNAMED -Xms4g -Xmx4g -Djava.io.tmpdir=/root/work/tmp`, so the
  collection sits on the box's disk, not tmpfs. Raw output: JMH JSON (`-rf json`) and the console log.
- Order: interleaved one-fork JMH runs, alternating which arm goes first (ABBA):
  - 1,000: rounds 1-5; odd rounds main then logoff, even rounds logoff then main;
  - then 10,000: rounds 1-3, the same alternation.

## Metrics (all derived by `summarize.py` from `raw/`)

Per cell (N, arm), over the measured samples of every fork pooled:
- p50, p95 (linear interpolation between order statistics, numpy's default), mean, in microseconds;
- the median of each fork, and the minimum and maximum of those medians;
- generations made in each trial, warm-up included: generation_end - generation_start from the
  sidecar. For main these are its folds; for logoff, one per remember;
- the ratio logoff / main for p50, p95 and mean: the factor by which the write log reduces latency.

## Decision rule (frozen)

Per N:
- **"latency reduced, by the stated factors"** when main's p50, p95 and mean are all below logoff's
  AND the largest per-fork median of main is below the smallest per-fork median of logoff. The
  amounts stated are the three logoff / main ratios.
- **"regression"** when main's p50 or mean is above logoff's AND the smallest per-fork median of main
  is above the largest per-fork median of logoff.
- otherwise **"no difference resolvable with these forks"** (a null), reported as such.

#339's latency criterion is met when "latency reduced" holds at both N. It is not met otherwise, and
the record says which N failed and how.

## Kill criterion

A "regression" at either N means the write log made remember slower. That is reported to the owner as
a failure of the latency criterion, whatever the byte savings; nothing is re-run with other
parameters to make it go away.

## Validity

The run, or the cell named, is void and published as void with the reason, if:
- any JMH run exits non-zero or leaves no JSON;
- a sidecar fails the arm check above;
- the stop rule ends the run with forks missing (the cells short of forks are reported, not decided).

## Stop rule and cap

- `bench.sh` starts no JMH run after 210 minutes of wall time and records what it skipped.
- The box carries `delete-by` about two hours ahead at creation; if the run needs longer it is
  watched, never left. It is deleted in the same command that copies `raw/` back, and teardown is
  verified with `hcloud server list`.
- Cap EUR 2 (owner, 2026-12-07). 210 minutes of run plus provisioning is under one EUR at 0.2219/h.
- No API keys or other secrets go on the box. Only `dist/` (the two arms' jars and the harness jar)
  and `bench.sh` are copied.

## What this cannot test

- End-to-end remember through the server: HTTP, the embedder (identical in both arms and dominant),
  the document log `memories.log`. Only the store-level write is timed.
- Recall latency. Recalls stopped committing the vector index in E129 (#344), so the write log does
  not change them.
- The cost of opening a store with a non-empty log (replay), which #516's `FOLD_MINIMUM_BYTES`
  comment records as unmeasured.
- Object-store shipped collections, which still write a full generation per commit in both arms.
- Other dimensions, record sizes, disks, or concurrent writers.

## Reproduction

- `build.sh` (local) refuses a dirty tree and builds `dist/` for both arms.
- `run.sh start <host>` refuses a dirty tree, an existing `raw/`, or a `dist/` built from code that
  differs from HEAD; it copies `dist/` and `bench.sh` to `/root/work/bench339/` on the box and starts
  `bench.sh` detached. `run.sh fetch <host>` copies `raw/` back.
- `summarize.py` derives every number in the result from `raw/`; `results.md` is its output.

## Result (added after the run, 2026-12-08; nothing above changed)

`results.md` is the output of `summarize.py` on `raw/`, and `python3 summarize.py --check` verifies
it. The numbers below are quoted from it.

**The frozen rule passes at both N. #339's latency criterion is met.** The stated amounts are the
logoff / main ratios:

| N | main p50 / p95 / mean (µs) | logoff p50 / p95 / mean (µs) | logoff / main p50, p95, mean |
|---|---|---|---|
| 1,000 (window 1,100 to 2,100) | 1,559 / 2,363 / 1,679 | 22,913 / 28,825 / 22,796 | 14.70x, 12.20x, 13.57x |
| 10,000 (window 10,100 to 13,100) | 1,279 / 1,583 / 1,353 | 87,243 / 115,025 / 84,574 | 68.19x, 72.67x, 62.52x |

- Per-fork medians do not come close to overlapping: main 1,508 to 1,717 µs against logoff 21,698
  to 24,606 at 1,000; main 1,270 to 1,291 against logoff 84,157 to 88,115 at 10,000.
- Every sidecar passed the arm check. logoff made one generation per remember (1,100 and 3,100 per
  trial) and left no log; main made one generation per trial at both N, its one fold.
- The fold fell inside the measured window in every main fork: the slowest measured sample is
  sample 460 of 1,000 at N=1,000 (50,730 to 63,923 µs) and sample 2,251 of 3,000 at N=10,000
  (134,942 to 171,168 µs), the same index in every fork because the workload is seeded (`results.md`,
  per-fork table). The means therefore include fold cost. One fold in 1,100 or 3,100 remembers
  is below the 5 % tail, so p95 does not show it, as expected from the fold schedule.
- Main's latency at 10,000 is not higher than at 1,000 (p50 1,279 against 1,559 µs): with the log
  the write no longer scales with the collection. Why 10,000 reads slightly lower is not
  investigated here.

**The run.** One ccx33 in hel1, server id 179486615, AMD EPYC-Milan, 8 vCPU, 32 GB, a 229 GB
`QEMU HARDDISK` under ext4 holding the JMH temp directory, Linux 6.8.0-155, Temurin 25.0.5.1
(`raw/machine.txt`). Created 2026-12-08T01:27:43Z, run 01:29:07Z to 01:45:19Z, all 16 forks, no
JMH failure. Server and firewall deleted at 01:46:03Z, right after `raw/` was copied back; the
re-audit listed no servers, firewalls, volumes or IPs. Box lifetime 18 min 20 s; Hetzner bills at
most one started hour, EUR 0.2219, against the EUR 2 cap.

**Deviations, harness only.** The jars were built from `314b70891` (`raw/build.commit`, digests in
`raw/jars.sha256`, re-verified on the box). The protocol was frozen in `3d8faf03c`. The run was
started from `2fe4c3b55` (`raw/run.commit`), whose only change is `run.sh`: macOS's rsync has no
`--chown`, so the first `run.sh start` failed before copying anything, and the copy now uses `rsync
-rlt`. Nothing the box measured changed.
