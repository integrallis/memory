# memory

[![MFCQI](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/integrallis/memory/main/.github/badges/mfcqi.json)](https://github.com/integrallis/mfcqi-java)

A JVM library for agentic memory. Framework-neutral core with adapters for Spring AI and
LangChain4j. Group `com.integrallis`, Java 25.

## Status

**Implemented and under active development; not released.** There is no published artifact, no
GitHub release, and no version claim — but the code is real: 13 modules carry 218 main and 112 test
Java sources, including a memory server, the admission and retrieval path, the security SPI, a
benchmark harness, and runnable demos. Retained benchmark evidence lives under
`benchmark-results/`.

This status line previously read "Scaffold … every module currently contains only its package
declaration," which stopped being true long ago. It is corrected here rather than left to imply the
repository is empty.

What is **not** claimed: production readiness, API stability, or completeness. `PORTING.md` is the
authority on what has actually been ported and what has not — several lifecycle and policy items are
still marked `pending`, and where a shape was ported but its weights were not, that is recorded
explicitly (importance ranking, for instance, defaults to zero here pending an ablation rather than
inheriting the base's 0.2/0.6/0.2 split). Read `PORTING.md` before relying on any behaviour described
below.

The module table describes intended contents; a module's row is not evidence that its every
responsibility is finished.

## Modules

| Module | Contents |
| --- | --- |
| `memory-api` | Framework-neutral SPI and domain records. No Spring, Reactor, vectors, or storage-client types on its classpath. |
| `memory-core` | Memory engine: working and long-term services, retrieval orchestration, consolidation, conflict resolution. |
| `memory-store-vectors` | `VectorIndex` and `TextIndex` SPI implementations over the Integrallis `vectors` library. |
| `memory-store-graph` | `GraphStore` SPI binding to the embedded bi-temporal graph engine. |
| `memory-store-embedded` | Embedded `DocumentStore` SPI implementation (key/value, TTL, scan). |
| `memory-inference` | `Embedder`, `Reranker`, `ChatCompleter`, `Extractor` over `models` and `modeljars`. |
| `memory-security` | Access-control and PII-protection SPI. |
| `memory-mcp` | Framework-neutral Model Context Protocol server surface. |
| `memory-mcp-server` | That surface served over stdio by the official MCP Java SDK, with a runnable main. Not published. |
| `memory-cli` | The `memory` command line, embedded (`--store`) or against `memory-server` (`--server`); see [docs/cli](docs/cli/README.md). Phase C0 of #128: profiles, config, schema, completion; no memory verbs yet. Not published. |
| `memory-spring-ai` | Spring AI adapters. |
| `memory-langchain4j` | LangChain4j adapters. |
| `memory-server` | Bootable server assembling default components. Listens on `127.0.0.1` and requires the API token it generates (`<data-dir>/token` or `~/.memory/token`) on every request but `/actuator/health`; see [docs/container-image.md](docs/container-image.md). |
| `memory-bench` | Benchmark harness, including MemoryAgentBench integration. |

`memory-api` and `memory-core` depend on no framework. Spring and LangChain4j enter only at the
adapter and server modules.

The two adapters are each one artifact across framework lines, with `compileOnly` framework
dependencies so the application's BOM owns the version. CI tests them on Spring AI 1.1.8 (Boot
3.5.15), 2.0.2 (Boot 4.1.2) and 2.1.0-RC1 (Boot 4.2.0-RC1), and on LangChain4j 1.6.0, 1.17.2 and
1.23.0; see [docs/framework-compatibility.md](docs/framework-compatibility.md) for the matrix, its
results and how a cell proves the version it tested.

## Requirements

- JDK 25 (toolchain-pinned; the build provisions it).
- Inference and vector search use the incubating Panama Vector API; test and run tasks pass
  `--add-modules=jdk.incubator.vector`.

## Build

```bash
./gradlew build          # compile, format check, static analysis, tests
./gradlew spotlessApply  # apply google-java-format and license headers
./gradlew test           # unit tests
./gradlew mfcqiBadge     # generate MFCQI score reports
```

## Quality gates

| Tool | Purpose | Current state |
| --- | --- | --- |
| Spotless (google-java-format) | Formatting and Apache license headers | Enforced |
| SpotBugs | Static analysis | Enforced |
| JaCoCo | Test coverage | Configured; 0.80 floor attaches to `check` once modules carry code |
| MFCQI | Multi-Factor Code Quality Index | Advisory; 0.85 hard gate activates once modules carry code |

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
