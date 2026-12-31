# Contributor guide

Actionable conventions for working in this repository. Keep documentation factual: describe what
the code does now, not what it is expected to do later.

## Build and check

```bash
./gradlew build          # compile, spotlessCheck, spotbugs, test
./gradlew spotlessApply  # apply formatting and license headers before committing
./gradlew test           # unit tests
./gradlew mfcqiBadge     # MFCQI score reports (per module)
./gradlew :memory-e2e:e2eTest  # end-to-end scenarios against the booted server (#186); needs model weights, not part of build
./gradlew :memory-e2e:e2eTest -Pe2e.slow=true                 # also the scenarios tagged `slow:`
./gradlew :memory-e2e:e2eTest -Pe2e.slow=only                 # only the scenarios tagged `slow:`
./gradlew :memory-e2e:e2eTest -Pe2e.bootJar=<jar> -Pe2e.scenario=<part>  # against another build, e.g. main's
./gradlew :memory-e2e:agentTest  # the Java agent-loop family against the booted server (CI: PRs and main)
```

A scenario whose YAML carries `slow: <reason>` (real generation-model weights, minutes of CPU
inference, e.g. `13-local-fact-extraction.yaml`) is reported as skipped with that reason unless the
run passes `-Pe2e.slow=true`. CI's default run leaves slow scenarios out so a cold model cache does
not turn the job into a multi-gigabyte download. The nightly `e2e-slow` workflow
(`.github/workflows/e2e-slow.yml`, also runnable by hand) runs them with `-Pe2e.slow=only` on a
cached copy of the weights and fails if any slow scenario is skipped or missing from its results.

- JDK 25 toolchain. Compilation is `-Werror -Xlint:all`; warnings fail the build.
- `com.integrallis.memory` package root. `memory-api` and `memory-core` must not depend on Spring,
  Reactor, vectors, or any storage client. Frameworks enter only at adapter/server modules.
- The core is synchronous, on virtual threads. No `Mono`/`Flux` below the adapter edge.

## Changelog

Record each change as a fragment, not in `CHANGELOG.md`: add `changelog.d/<issue>-<slug>.md`
holding exactly the bullet text the entry would have had at the top of `## Unreleased`. CI fails a
pull request that edits `CHANGELOG.md` or adds a malformed fragment. Only the release pull request,
labelled `changelog-release`, changes `CHANGELOG.md`, by running the assembler. The rules and
commands are in [`changelog.d/README.md`](changelog.d/README.md).

## Porting from the reference base

The base (a private, never-released prototype kept outside this repo) is a reference for behavior and
algorithms, not a source tree to copy. Each ported unit passes this gate:

1. Write the behavior test first, against the new SPI. Use base tests, MemoryAgentBench, and
   reference-system fixtures as oracles where license permits.
2. Reimplement clean against the new SPIs. Do not paste; re-express. No storage-client, Spring, or Reactor
   leakage. Delete dead branches — do not comment them out.
3. Review adversarially. Decompose oversized units. Match naming and altitude to the module.
4. Format, static-analyze, score: Spotless, SpotBugs, JaCoCo, MFCQI.
5. Optimize only with benchmark evidence (JMH, same-host control).

## Local Integrallis artifacts

`vectors`, `models`, and `modeljars` are resolved from `mavenLocal()` before Maven Central, because
they are published locally during development. Versions are pinned in `gradle.properties`; bump them
there rather than in a module.

Inference runs in-process: a model is a marker artifact on the classpath, and the runtime verifies
and loads its weights on first use. Tests that need real weights must skip when they are absent, so
the default build stays offline.

## Integration tests against object storage

Tests that talk to an external S3-compatible endpoint (Cloudflare R2, AWS S3, MinIO) read
credentials from a `.env` at the repo root, loaded with `io.github.cdimascio:dotenv-java` in test
scope — the same convention the `vectors` repo uses. Copy `.env.example` to `.env` and fill it in;
`.env` is gitignored and must never be committed, printed, or pasted into a report.

Pin the lookup directory so it does not depend on Gradle's invocation directory:

```kotlin
testImplementation("io.github.cdimascio:dotenv-java:3.2.0")

tasks.named<Test>("integrationTest") {
    systemProperty("dotenv.directory", rootProject.projectDir.absolutePath)
}
```

These tests **skip when the variables are absent**, so the default build stays offline and needs no
Docker or network. Runs against a real provider account follow the preflight and evidence rules in
the operator runbook.

## Quality gates

- Spotless (google-java-format) + Apache license header: enforced.
- SpotBugs: enforced on main sources.
- JaCoCo: configured, with a 0.80 floor declared (`jacocoTestCoverageVerification`). The floor is
  not attached to `check` yet.
- MFCQI: scored per module and in aggregate on every push (`.github/workflows/mfcqi.yml`, the
  README badge). Advisory: the 0.85 hard gate (`failOnGate`) is declared but switched off.

- Reachability: enforced (`:verifyReachability`, part of `check`). `tools/reachability/Reachability.java`
  builds a call graph from the shipped surfaces (server, CLI, MCP servers, Spring AI and LangChain4j
  adapters) and fails on any public library method none of them reaches. A feature is not done
  until a surface reaches it and a test through that surface shows on and off differ. An entry in
  `tools/reachability/allowlist.txt` needs the reason the method is library-only; entries that
  become reachable fail as stale, so the list only shrinks. The `debt-2026-12-02` entries are
  #448's burn-down.
- End-to-end coverage: enforced (`:verifyE2eCoverage`, part of `check`). Every `memory.server.*`
  setting the server reads must be set by at least one memory-e2e scenario's `server.env`, so it is
  exercised against the real bootJar. A new setting arrives with its scenario, written first and
  shown failing against main's jar (`-Pe2e.bootJar=`). `tools/reachability/e2e-allowlist.txt`
  is #448's burn-down; stale entries fail.

Coverage and MFCQI gates attach as modules gain executable code; they are not relaxed afterward.

## The README

- Every ```` ```java ```` block in `README.md` carries a `<!-- readme-snippet ... -->` marker and is
  compiled against the current modules by `ReadmeSnippetsTest` (memory-facade); the library quick
  start is also run. The marker syntax is in the test's Javadoc and the README's Contributing
  section. The same test checks that every `com.integrallis:memory-*` coordinate and jar name in the
  README carries this build's version.
- The README's benchmark table is generated: `python3
  benchmark-results/2026-09-sota-campaign/regenerate_table.py --readme` rewrites the block between
  its markers, and `--check` (CI's harness job) fails when it is stale or when the README gains a
  hand-typed measurement anywhere else.

## Tests

- Deterministic. Fixed seeds, pinned model markers, committed fixtures. A flaky test is a broken
  test — quarantine it, do not retry until green.
- Numeric kernels are gated against a real reference oracle within tolerance.
- Model-dependent tests use record/replay, not live calls: `ChatReplay` (memory-inference), below.

### Recorded-model replay (`ChatReplay`)

Test infrastructure, never on in a deployment. `ChatReplay.open(mode, dir, modelId, opener)` wraps
a local chat model:

- `record` runs the real ModelJars model and writes each request and response to
  `<dir>/<coordinate, ':' as '_'>.json`, format `memory-chat-replay` version 1. The file names the
  model id, coordinate, the weights' SHA-256, backend and chat template; each entry is keyed by a
  SHA-256 of model id, template, system text, user text and output cap.
- `replay` serves from that file without opening the model. A prompt nobody recorded throws
  (`chat replay miss`, with the key and file); a file whose entry no longer matches its key, of
  another version or recorded from another model is refused when opened.
- `off` opens the model unchanged.

The server reaches it through `memory.server.testing.chat-replay.mode` and `.dir`
(`MEMORY_TESTING_CHAT_REPLAY`, `MEMORY_TESTING_CHAT_REPLAY_DIR`), refused at startup unless
`memory.server.testing.enabled=true`, and reported on `/api/v1/config` (`testing`, `chatReplay*`).
memory-e2e scenario 90 replays fact extraction recorded from Qwen3.5 4B. To record a server
fixture, start the bootJar with `MEMORY_TESTING_ENABLED=true MEMORY_TESTING_CHAT_REPLAY=record
MEMORY_TESTING_CHAT_REPLAY_DIR=<memory-e2e/src/e2eTest/resources/chat-replay>`, drive exactly the
scenario's requests, and commit the file. Replay cannot notice that a coordinate's artifact or
template changed since recording; re-record when a model marker moves.

### Agent-loop tests (`memory-e2e` `agentTest`)

For flows YAML cannot express: an agent whose next call depends on what the server answered,
several agents at once, and model turns. A test lives in
`memory-e2e/src/agentTest/java/com/integrallis/memory/e2e` (the package gives it e2eTest's
`RunningServer` and `ServerClient`). To write one:

1. Subclass `ScriptedAgent` with a user id, an agent id and a turn bound, and implement
   `next(Transcript)`: read the responses so far and return the next `Call` (the helpers
   `remember`, `recall` and `get` add the agent's identity), or empty to stop. Give each call a
   `why`; `Transcript.because(prefix)` finds turns by it.
2. Start the server with `RunningServer.start(name, env)`, putting the switches in `env`, and
   assert `/api/v1/config` (`server.configValue`) before relying on them.
3. Run the agents with `AgentRun.concurrently(server, agents)`: one virtual thread and one HTTP
   client each.
4. For a model's words, use `AgentModels.open(coordinate)`: replayed from
   `src/agentTest/resources/chat-replay` by default; `./gradlew :memory-e2e:agentTest
   -Pagent.record=true` records the fixture from the real model, to be committed.
5. Assert on the transcripts and on the server afterwards. Synthetic content is for functional
   assertions only (who can read what, did the loop act on what it read); quality numbers belong
   in memory-bench.

`GrantSharingAgentTest` is the worked example.

## Benchmarks

Every retained result follows the evidence contract in the operator runbook
(`VPS-BENCHMARK-OPERATIONS.md`, kept outside this repo): hypothesis and threshold before tuning,
exact versions and hashes, full hardware/JVM baseline, oracle name and output hash, cold and warm
phases separated, machine-readable output. External runtimes are reference oracles and peers only;
product inference stays in-process. Evidence lands under `benchmark-results/` with a chronological
index.

A record's committed outputs must regenerate byte for byte. `benchmark-results/regeneration.json`
lists how each record re-derives them, and `python3 benchmark-results/regenerate_records.py --check`
(CI's harness job) runs every listed step in a copy of the repository and fails on any changed or
added file. A new record with a `regenerate*.sh`, `reproduce*.sh` or `summarize*.py` fails the check
until it has an entry. When a shared input moves after a record (an arm file, a summarizer field),
pin what the record ran against inside the record rather than letting its summary drift.
