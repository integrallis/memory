# memory

A JVM library for agentic memory. Framework-neutral core with adapters for Spring AI and
LangChain4j. Group `com.integrallis`, Java 25.

## Status

Scaffold. The multi-module structure, build, and quality tooling are in place. No functional
code has been implemented yet — every module currently contains only its package declaration.
This README describes what the repository contains today and grows as features land.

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
| `memory-spring-ai` | Spring AI adapters. |
| `memory-langchain4j` | LangChain4j adapters. |
| `memory-server` | Bootable server assembling default components. |
| `memory-bench` | Benchmark harness, including MemoryAgentBench integration. |

`memory-api` and `memory-core` depend on no framework. Spring and LangChain4j enter only at the
adapter and server modules.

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
