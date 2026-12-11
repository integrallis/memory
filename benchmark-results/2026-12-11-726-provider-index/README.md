# #726 provider re-index scaling

## Frozen experiment plan

Hypothesis, recorded before changing production code: re-indexing every busy provider scans all
shared conversations, so S providers with one distinct conversation each cost O(S squared).
Remembering each provider's indexed conversations should make that pass O(S).

Acceptance: all LangChain4j correctness tests pass, including the forced claim/re-index race and
the new unrelated-conversation lock regression. At S=2,048 the candidate's mean time for one full
re-index pass must be at most half the control's. Increasing S from 512 to 2,048 must cost no more
than 6x in the candidate. These are component timings, not chat-request latency or model quality.

Control: main at 1866b6a37f4b62f8b750ee968d7bcc9b8b81c6ed. Candidate changes only the provider scope
index. JMH 1.37, one thread, S=128/512/2,048, two fresh forks per arm in alternating order,
two 1-second warmup iterations and three 1-second measurement iterations, 512 MiB fixed heap.
Initialization is outside measurement; no claim about cold-start time. Setup uses a fixed clock,
deterministic invocation IDs and one pending turn per provider, with no inference or model weights.
The same harness checks pending-turn preservation and complete index release in both arms before
timing. Record its output and hash, runtime/dependency hashes, hardware/JVM, UTC interval, raw JMH
JSON and logs. Run only after local builds finish and the host is idle.

## Decision and evidence

Accept the provider-local index. All 303 LangChain4j tests and the module's format/static checks
pass. The new regression failed before the fix: cleanup waited on the index lock for an unrelated
conversation. It now completes while that lock remains held, preserves pending turns, and releases
only its own entries when its invocations settle. Both existing claim/re-index race tests pass.

[The generated results](results.md) meet both frozen timing limits. At 2,048 providers, the full
re-index pass falls from 354.75 ms to 0.451 ms (786.42x); candidate growth from 512 to 2,048 is
5.138x. Keep these as component measurements: the benchmark bypasses the sweep's one-second
throttle and does not time session I/O, staleness decisions, a chat request, or model inference.
Two forks on a developer workstation establish this regression's magnitude, not a service SLO.
No other candidate was tested; the global-scan control fails the selected performance objective.

The local host is a MacBookPro16,1, Intel i7-9750H (6 cores/12 threads), 32 GiB, macOS 26.6.2,
Temurin 25.0.3+9. Raw hardware/JVM/process metadata and UTC bounds are in `raw/host.json`.
No other Java build or experiment ran during measurement; normal desktop processes were present.
Both arms use released Maven dependencies only (`-PreleasedArtifactsOnly=true`), JMH 1.37 and
LangChain4j 1.23.0. No Models, ModelJars, Vectors inference runtime or model weights are used by this
isolated adapter harness. `raw/artifacts.json` records every runtime jar hash, both source commits,
the harness hash and the matching oracle-output hash. Only the adapter jar differs between arms.
Candidate production source is commit `b6e1f0806`; subsequent commits retain evidence and merge
unrelated fixes without changing this implementation.

## Reproduction

Use a clean checkout of this evidence commit and a detached control checkout at
`1866b6a37f4b62f8b750ee968d7bcc9b8b81c6ed`. From the evidence checkout's repository root:

```sh
python3 benchmark-results/2026-12-11-726-provider-index/run.py build /path/to/control-checkout
# Check that the host is idle and no other experiment/build is active before timing.
python3 benchmark-results/2026-12-11-726-provider-index/run.py measure
python3 benchmark-results/2026-12-11-726-provider-index/summarize.py
```

The build refuses a dirty source tree or an existing `dist/`, compiles one harness for both arms,
checks that only the adapter jar differs, and runs the invariant oracle before any timing. The
measure phase runs control/candidate/candidate/control, one fresh fork per size per arm invocation.
Each fork has two one-second warmups and three one-second measurements, one thread, and a fixed
512 MiB heap. Cold initialization is excluded and not measured. All raw iteration values and
effective JVM settings are retained in the JMH JSON/logs.
Account paths in those files are normalized with the repository's `home_paths.display`; numerical
measurements, runtime settings and artifact hashes are unchanged.

To re-derive the committed summary without timing or downloads:
`python3 benchmark-results/regenerate_records.py --check --record 2026-12-11-726-provider-index`.
