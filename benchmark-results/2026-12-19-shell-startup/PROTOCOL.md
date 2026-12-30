# Shell startup acceptance protocol (#402)

Recorded before timing. This is an absolute readiness qualification, not an optimization claim.

- Hypothesis: on the Intel Mac development host, a shell on an already warmed JVM reaches its
  first prompt in less than 2,000 ms without opening any model.
- Gate: every one of 60 measured sessions must reach the prompt in less than 2,000 ms, exit 0,
  print `goodbye`, create its empty embedded store, and open zero embedders/rerankers. Report all
  observations, including failures. Do not tune or repeat a failing run until it passes.
- Three fresh JVM forks; each runs one first-use session, five additional warmups, then twenty
  measured sessions. First-use and warmups are retained separately. No random sampling.
- Workload: the real `MemoryCli.run(env, "shell")`, a fresh empty `MEMORY_HOME` per session,
  JLine `ExternalTerminal` (`xterm`, UTF-8), and `exit\n`. The embedder and reranker factories throw
  if opened, preserving the shipped factories' names and declared embedder identity. No model,
  dataset, hosted inference or accelerator is used.
- Primary timer: `System.nanoTime` immediately before invoking the CLI to the terminal's first
  `> ` prompt suffix. Validate that the captured prompt names `default/startup-user` and the held
  store. Also retain full invocation duration as a conservative cross-check: it must be greater
  than or equal to prompt latency. Terminal fixture setup is outside the timer; the shell still
  executes its real terminal builder, backend acquisition and history initialization.
- Correctness oracle before timing: the complete CLI test suite, including headless prompt,
  completion, cancellation, history and command tests; Spotless, SpotBugs, schema drift,
  reachability and E2E settings coverage. Retain JUnit reports and their SHA-256 values.
- Runtime: JDK 25, `-Xms256m -Xmx512m --enable-native-access=ALL-UNNAMED
  --add-modules=jdk.incubator.vector`. Default GC and application thread counts. Record effective
  arguments, all runtime jar hashes, CPU/topology/flags, RAM, OS, Java, UTC and source commit.
- Before timing: stop the build daemon used for qualification; inspect running commands/CPU for
  concurrent experiments, inspect free space (at least 2 GiB for this sub-1-GiB experiment), and
  record the observations. Do not stop other users' work. Defer while a CPU-active Java or Python
  workload is running. Ordinary desktop applications and OS services may remain active: record
  their CPU usage before timing and before/after every fork. This is dev-desktop readiness under
  the observed background load, not an idle-host latency baseline (see the pre-data amendment).
- Scope: warmed JVM, empty embedded store, headless terminal, this dev box. First-use observations
  are not external-process cold-start numbers. This says nothing about populated stores, native
  executables, model loading, terminal-device initialization or remote-server latency.
- No baseline arm: this evaluates an absolute issue threshold, with no performance improvement
  or comparative claim. No candidate tuning is planned.

`ShellStartupProbe.java` is measurement instrumentation only, outside shipped source sets.
`summarize.py` must reconstruct the decision from raw observations, checking counts, phases,
functional assertions and source/runtime consistency before evaluating timing.

## Pre-data environment amendment — 2026-12-30

The original runner refused any other process at 20% CPU. Four preflights collected no timing
observations because ordinary desktop processes were active. Before collecting the first sample,
replace that scheduling condition with a recorded shared-desktop condition: no CPU-active Java or
Python experiments/builds, with GUI applications and OS services left running. Record every process
snapshot and load average. The issue asks for warm-JVM readiness on the development box; it does
not require an idle machine. This does not establish an idle-host performance baseline or a speedup.

The two-second gate, all 60 measured sessions, all first-use/warmup observations, JVM arguments,
workload, functional controls and no-retry rule are unchanged. All refused preflights remain retained.
No timing result was available when this amendment was made.
