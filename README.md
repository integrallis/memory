# memory

**Long-term memory for JVM agents: bi-temporal, admission-controlled, access-controlled, and
fully local, as a library, a Spring AI or LangChain4j adapter, a REST server, an MCP server or a
command line.**

[![CI](https://github.com/integrallis/memory/actions/workflows/ci.yml/badge.svg)](https://github.com/integrallis/memory/actions/workflows/ci.yml)
[![MFCQI](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/integrallis/memory/main/.github/badges/mfcqi.json)](https://github.com/integrallis/mfcqi-java)
[![License: Apache 2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![JDK 25](https://img.shields.io/badge/JDK-25-orange.svg)](https://openjdk.org/projects/jdk/25/)

Pre-1.0: the API may change between minor versions; the [CHANGELOG](CHANGELOG.md) is
authoritative.

## Why this library

Memory keeps governed long-term records beside your framework's conversation history. It makes
write authority, current and historical readings, and access checks explicit:

- **Bi-temporal memory.** Every record carries when it was true (valid time) and when the store
  learned it (transaction time), so you can ask what was true then and what you knew then. A
  correction closes the old reading rather than overwriting it.
  Evidence: [`14-as-of-before-a-correction.yaml`](memory-e2e/src/e2eTest/resources/scenarios/14-as-of-before-a-correction.yaml),
  [`02-correction-supersedes.yaml`](memory-e2e/src/e2eTest/resources/scenarios/02-correction-supersedes.yaml).
- **Admission with provenance, so wrong facts do not silently stick.** Every write names its
  authority and goes through deduplication and contradiction detection. A trusted correction
  supersedes; a contradiction the writer may not settle waits in a review queue; every decision is
  a journal line. Evidence:
  [`03-contradiction-review-resolve.yaml`](memory-e2e/src/e2eTest/resources/scenarios/03-contradiction-review-resolve.yaml),
  [journal format](docs/journal-format.md), and supersession's measured effect in
  [`docs/evidence.md`](docs/evidence.md).
- **Per-agent isolation and access control on every path.** Every operation runs as a principal
  (a user, or an agent acting for one); tenants, scopes, agent-private memory and grants are
  enforced by one secured store behind every surface, and a conformance test checks every path.
  Evidence: [agent isolation](docs/agent-isolation.md) (`AgentIsolationConformanceTest`),
  [`07-isolation-users-and-tenants.yaml`](memory-e2e/src/e2eTest/resources/scenarios/07-isolation-users-and-tenants.yaml),
  [`08-isolation-agents.yaml`](memory-e2e/src/e2eTest/resources/scenarios/08-isolation-agents.yaml).
- **Runs fully local and in-process.** Embedding, reranking, fact extraction and summarization run
  in the JVM on in-process models; there is no external database, model server or API key to set
  up. A hosted model is an explicit, per-stage opt-in. Evidence:
  [`12-local-models-by-default.yaml`](memory-e2e/src/e2eTest/resources/scenarios/12-local-models-by-default.yaml),
  [stage models](docs/container-image.md#stage-models-201).
- **Memory you can read.** Any scope renders as a directory of Markdown files with a `MEMORY.md`
  index, valid as an OKF bundle and readable by file-based agent memory tools. Evidence:
  [projection format](docs/projection-format.md),
  [`09-projection-reflects-a-write.yaml`](memory-e2e/src/e2eTest/resources/scenarios/09-projection-reflects-a-write.yaml).

## Where this sits

Keep conversation history in your framework's session store; add Memory for governed long-term
records. Spring AI Session and LangChain4j chat memory manage conversational context,
AutoMemoryTools provides agent-managed file notes, and Amazon Bedrock AgentCore offers a managed
memory service with Spring AI integration. These describe different integration choices, not a
measured ranking. See [Where Memory fits](docs/positioning.md) for primary sources, deployment
boundaries and evidence. The `swe` profile has not been qualified for coding-task improvement.

## Quick start

Artifacts publish to Maven Central with the first release. Until then, install them from source
(JDK 25; the Gradle toolchain provisions it):

```bash
git clone https://github.com/integrallis/memory.git && cd memory
./gradlew publishToMavenLocal
```

Every quick start below runs on the JVM with the Vector API and native access enabled:
`--add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED`.

### Library

```kotlin
repositories { mavenLocal(); mavenCentral() }
dependencies {
    implementation("com.integrallis:memory-facade:0.0.1-SNAPSHOT")
    implementation("com.integrallis:memory-inference:0.0.1-SNAPSHOT")
    runtimeOnly("org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2")
}
```

<details><summary>Maven</summary>

```xml
<dependency>
  <groupId>com.integrallis</groupId>
  <artifactId>memory-facade</artifactId>
  <version>0.0.1-SNAPSHOT</version>
</dependency>
<dependency>
  <groupId>com.integrallis</groupId>
  <artifactId>memory-inference</artifactId>
  <version>0.0.1-SNAPSHOT</version>
</dependency>
<dependency>
  <groupId>org.modeljars.huggingface</groupId>
  <artifactId>second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m</artifactId>
  <version>2.0.0-q4_k_m.2</version>
  <scope>runtime</scope>
</dependency>
```

</details>

<!-- readme-snippet name=library kind=body run expect="Jordan prefers a window seat on long flights." -->
```java
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import java.time.Instant;
import java.util.Map;

var jordan = Principal.user("jordan", "acme");
var scope = MemoryScope.of("acme", "jordan");
try (var embedder = ModelJarsEmbedder.open("org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2");
    var memory = Memory.builder().embedder(embedder).build()) {
  memory.remember(jordan, MemoryRecord.create("seat", scope, MemoryType.SEMANTIC,
      "Jordan prefers a window seat on long flights.", Map.of("authority", "HUMAN"), Instant.now()));
  memory.recall(jordan, scope, "Where does Jordan like to sit?", 3)
      .forEach(m -> System.out.println(m.content()));
}
```

The model's weights download once, on first use, and are verified against the marker's checksum.
`Memory.builder().persistentIn(dir)` keeps memories across restarts. A persistent instance holds
`writer.lock` until it closes; a second library, server, MCP server or CLI writer on that directory
is refused. This includes CLI reads, since opening the store can run restart maintenance. Use
memory-server and the CLI's `--server` mode for concurrent clients.

After reopening through the library, call `memory.reindexAll()` before recall or admitting more
memories: the default vector/text indexes and admission lookups must be rebuilt from the restored
records. The server and CLI perform this step on startup.

### Spring AI

Add `com.integrallis:memory-spring-ai` and `memory-inference` (same version) beside your Spring AI
starter, and set `integrallis.memory.recall.enabled=true`. The auto-configuration builds a `Memory`
from your `Embedder` bean and registers a `ConversationCaptureAdvisor`; the property adds the
`MemoryRecallAdvisor`, which grounds answers in recalled memories.

<!-- readme-snippet name=spring-ai kind=members -->
```java
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.memory.spring.ai.ConversationCaptureAdvisor;
import com.integrallis.memory.spring.ai.MemoryRecallAdvisor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;

@Bean
Embedder embedder() {
  return ModelJarsEmbedder.open("org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2");
}

@Bean
ChatClient chatClient(ChatClient.Builder chat, ConversationCaptureAdvisor capture, MemoryRecallAdvisor recall) {
  return chat.defaultAdvisors(capture, recall).build();
}
```

Your chat-memory advisor (or Spring AI 2.1 session advisors) keeps the conversation history; the capture advisor records each turn as
working memory, which `Memory.extract` and `Memory.promote` turn into long-term memories through
admission. `integrallis.memory.data-dir`
persists it, and `integrallis.memory.tenant` and `integrallis.memory.subject` name whose it is.
`integrallis.memory.writer-trust` (`reported`, the default, or `untrusted`) holds every write made
through the auto-configured `Memory` at that level, and what is promoted from captured turns, whether
the capture advisor or Spring AI Session captured them, whoever promotes it. See
[writer trust](docs/framework-compatibility.md#writer-trust-658).

Capture and recall default to running once around Spring AI’s tool loop, so a tool round does not
record the question again or repeat retrieval. Boot beans inherit these defaults; no order override
is needed with Spring’s default advisors. See [advisor ordering](docs/framework-compatibility.md#spring-ai-advisor-ordering)
for custom chains.

### LangChain4j

Add `com.integrallis:memory-langchain4j`, `memory-facade` and `memory-inference` (same version).

<!-- readme-snippet name=langchain4j kind=body given="ChatModel model, Embedder embedder" -->
```java
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.langchain4j.ConversationCaptureListener;
import com.integrallis.memory.langchain4j.MemoryContentRetriever;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;

// model: any LangChain4j ChatModel; embedder: as in the library quick start
interface Assistant { String chat(String message); }

var memory = Memory.builder().embedder(embedder).build();
var capture = ConversationCaptureListener.builder()
    .sessions(memory.sessions()).conversationScoped("acme", "jordan").build();
var recall = MemoryContentRetriever.builder().store(memory.secured()).embedder(embedder)
    .actingAs(Principal.user("jordan", "acme"), MemoryScope.of("acme", "jordan")).build();
Assistant assistant = AiServices.builder(Assistant.class).chatModel(model)
    .contentRetriever(recall).registerListeners(capture.listeners()).build();
```

### Server

```bash
./gradlew :memory-server:bootJar
MEMORY_DATA_DIR=./memory-data java --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED \
  -jar memory-server/build/libs/memory-server-0.0.1-SNAPSHOT.jar
```

The server listens on `127.0.0.1:8080` and requires the API token it generates on first start:

```bash
TOKEN=$(cat memory-data/token)
curl -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' http://127.0.0.1:8080/api/v1/memories \
  -d '{"text":"Jordan prefers a window seat on long flights.","memoryType":"semantic","userId":"jordan","authority":"HUMAN"}'
curl -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' http://127.0.0.1:8080/api/v1/memories/search \
  -d '{"query":"Where does Jordan like to sit?","userId":"jordan","limit":3}'
```

As a container: `memory-server/docker/build-image.sh`, then
`docker run --rm -p 127.0.0.1:8080:8080 --name memory -v memory-modeljars:/var/cache/modeljars memory-server:local`
and read the token with `docker exec memory cat /home/memory/.memory/token`
([container image](docs/container-image.md)).

### Command line

```bash
./gradlew :memory-cli:installDist
export MEMORY_SERVER=http://127.0.0.1:8080 MEMORY_TOKEN_FILE=memory-data/token
memory-cli/build/install/memory/bin/memory --user jordan remember "Jordan's team deploys on Tuesdays."
memory-cli/build/install/memory/bin/memory --user jordan recall "When does the team ship?"
```

Without `MEMORY_SERVER` the same commands run embedded over a local store (`~/.memory/store`).

## Features

| Feature | What you get | Docs |
|---|---|---|
| Remember and recall | Hybrid retrieval (meaning and keywords) over in-process embeddings and BM25, filtered during retrieval, with an optional local reranker | [`Memory`](memory-facade/src/main/java/com/integrallis/memory/facade/Memory.java), [REST](docs/rest-api.md#memories) |
| Supersession and history | Corrections close the old version; every version and every admission decision stays readable | [records and journal](docs/rest-api.md#records-history-and-the-journal), [journal format](docs/journal-format.md) |
| Point-in-time reads | `validAt` and `knownAt` on recall, records and the command line | [REST conventions](docs/rest-api.md#conventions), [CLI](docs/cli/README.md) |
| Review queue | Contradictions a writer may not settle, and dreamed proposals, wait for a resolver | [review](docs/rest-api.md#review-events-forgetting-and-erasure) |
| Dreaming | A job proposes the next generation of a segment's memory; nothing changes until a proposal is accepted | [dreaming](docs/dreaming.md) |
| Events | A deploy, merge or "fixed" event closes the claims it names | [events](docs/rest-api.md#review-events-forgetting-and-erasure) |
| Forgetting and erasure | Previewed, scoped forgetting that retires with a certificate; irreversible segment erasure behind its own gate | [forgetting](docs/rest-api.md#review-events-forgetting-and-erasure) |
| Agent isolation | Agents as principals, agent-private memory, capped grants, journalled denials | [agent isolation](docs/agent-isolation.md) |
| Task scopes | A coding agent's task notes stay staged until it succeeds, and a failed task's are discarded, journalled; Java, REST, MCP and CLI | [task scopes](docs/task-scopes.md) |
| Provenance | Write authority, validation on read, attested computations, and the construction each scope was built under | [attested computation](docs/attested-computation.md), [construction](docs/construction.md) |
| Embedding-space isolation | An index records its embedder's recipe and refuses another model | [embedding recipe](docs/embedding-recipe.md) |
| Profiles | Four shipped policy presets | [profiles](docs/profiles.md) |
| Local models | In-process embedder by default; extraction, rerank and summarization default to local models when switched on | [stage models](docs/container-image.md#stage-models-201) |
| Projection | A scope as Markdown with a `MEMORY.md` index, over REST and MCP | [projection format](docs/projection-format.md) |
| OKF import and export | OKF bundles in through admission, scopes out as bundles; follows the normative OKF v0.2 text (knowledge-catalog `SPEC.md` at `62432a0`) and still reads okf-agent-memory's dialect | [OKF](docs/okf-import.md) |
| MCP server | The memory tools and projection resources over stdio | [below](#mcp-server) |
| Command line | `remember`, `recall`, `get`, `list`, `update`, `retract`, `history`, `log`, `blame`, embedded or remote | [CLI](docs/cli/README.md) |
| Evidence | Every benchmark number generated from committed raw results | [evidence](docs/evidence.md) |

### MCP server

```bash
./gradlew :memory-mcp-server:installDist
memory-mcp-server/build/install/memory-mcp-server/bin/memory-mcp-server --tenant acme --user jordan --data-dir ~/.memory/mcp
```

An MCP client launches that command and speaks JSON-RPC on its stdin and stdout. The server offers
`memory_store`, `memory_search`, `memory_get`, `memory_delete`, `memory_types_list` and the
working-memory tools, plus the scope's projection as resources; `--read-only` attaches the user
to their scope read-only, so every write tool is refused, whatever `agentId` a call names, and reads
write nothing (searches record no access time).

The command line serves the same tools on an embedded store: `memory --store DIR --user jordan mcp`
([CLI](docs/cli/README.md#memory-mcp)).

The HTTP endpoint is hosted by `memory-server`, behind its credential authentication
([configuration](docs/rest-api.md#mcp-over-http)). Tool refusals carry `isError: true` and an
explanation, including writes rejected after erasure; clients must check this flag before treating
a tool call as successful. The tool and guarded-session contract suites run through the pinned SDK
client and runnable stdio binding. Separate SDK client suites cover the HTTP endpoint and CLI.

## Benchmarks

Accuracy of the same reader with this library's memory and with no memory at all (the floor), each
on the benchmark's own data and scoring. The table is generated from committed raw results by the
tooling that generates [`docs/evidence.md`](docs/evidence.md), which holds every arm with its
protocol, prompt, jar hash, box, dates and caveats.

<!-- BEGIN GENERATED benchmarks: benchmark-results/2026-09-sota-campaign/regenerate_table.py --readme. Do not edit by hand: CI regenerates this block and fails on any difference. -->

| benchmark | metric | with memory | sd | n | no-memory floor | reader | measured | note |
|---|---|---|---|---|---|---|---|---|
| LongMemEval-S, the benchmark's reading prompt, judged | judged acc | 68.07 | 0.42 | 3 of 3 | 5.80 | `gpt-4o-mini-2024-07-18` | 2026-11-01 | measured before the #209 index fix; E112 is listed for re-run (E120): provisional |
| LoCoMo-10, categories 1 to 4, judged | judged acc | 74.87 | 0.34 | 3 of 3 | 25.78 | `gpt-4o-mini-2024-07-18` | 2026-11-01 | measured before the #209 index fix; E120 could not replay it: effect undetermined |
| MemoryAgentBench Conflict Resolution, the benchmark's prompt | SubEM | 64.92 | 0.73 | 3 of 3 | not recorded | `gpt-4o-mini-2024-07-18` | 2026-11-02 | measured before the #209 index fix; E120 did not replay it: effect undetermined |

Rows from [`benchmark-results/2026-11-01-w1.2-longmemeval-judged/replicates.json`](benchmark-results/2026-11-01-w1.2-longmemeval-judged/replicates.json), [`benchmark-results/2026-11-01-w1.3-locomo-judged/replicates.json`](benchmark-results/2026-11-01-w1.3-locomo-judged/replicates.json), [`benchmark-results/2026-11-02-g11-mab-pin-oldest-first/replicates-rank.json`](benchmark-results/2026-11-02-g11-mab-pin-oldest-first/replicates-rank.json), in that order.

<!-- END GENERATED benchmarks -->

## How it works

```mermaid
flowchart LR
  subgraph surfaces[Surfaces]
    facade[Memory facade]
    spring[Spring AI advisors]
    lc4j[LangChain4j listener and retriever]
    rest[REST server]
    mcp[MCP server]
    cli[memory CLI]
  end
  surfaces --> security[Secured store: principals, isolation, write policy, PII]
  security --> core[Core: admission, retrieval, consolidation, dreaming, lifecycle]
  core --> stores[Stores: documents, vector index, BM25]
  core --> inference[Inference: in-process embedder, reranker, extractor, chat model]
```

A write enters as a principal, passes the secured store's checks, and is admitted: deduplicated,
checked for contradiction against current claims, then stored, superseding, queued for review or
refused, with a journal line either way. A read embeds the query, retrieves by meaning and by
keyword, fuses, filters during retrieval, and returns what that principal may see. Working memory
(the turns an adapter captures) is promoted into long-term memory through the same admission.

| Module | What it is |
|---|---|
| `memory-api` | Domain records and SPIs (stores, indexes, embedder, reranker, extractor, security). No framework or storage client on its classpath. |
| `memory-core` | The engine: admission, hybrid retrieval, working-memory sessions, consolidation, dreaming, lifecycle, OKF import and export. |
| `memory-security` | Access control, isolation and PII protection, and the secured store every surface fronts the engine with. |
| `memory-facade` | `Memory`: the whole system behind one builder whose one required argument is an embedder. |
| `memory-store-embedded` | In-JVM document store, brute-force vector index and BM25 text index; the facade's defaults. |
| `memory-store-vectors` | A vector index over the Integrallis `vectors` library; the server's default index. |
| `memory-inference` | In-process embedders, reranker, extractor and chat model over ModelJars. |
| `memory-spring-ai` | Spring Boot auto-configuration, `ConversationCaptureAdvisor` and `MemoryRecallAdvisor`. |
| `memory-langchain4j` | `ConversationCaptureListener`, `MemoryContentRetriever`, `MemoryChatMemoryStore` and the shared catalog's [MemoryToolProvider](docs/langchain4j-tools.md). |
| `memory-mcp` | The memory tools and projection resources, framework-neutral. |
| `memory-mcp-server` | Those tools served over stdio with the official MCP Java SDK; a runnable application. |
| `memory-cli` | The `memory` command, embedded or against a server; a runnable application. |
| `memory-server` | The REST server ([API](docs/rest-api.md)) and its container image; a runnable application. |
| `memory-bench` | The benchmark harness behind [`docs/evidence.md`](docs/evidence.md). |
| `memory-e2e` | End-to-end scenarios run against the booted server. |

`memory-api` and `memory-core` depend on no framework; Spring and LangChain4j enter only at the
adapters and the server.

## Compatibility

- **Java 25.** The build pins a JDK 25 toolchain. Embedding kernels use the incubating Vector API,
  so applications run with `--add-modules=jdk.incubator.vector` and
  `--enable-native-access=ALL-UNNAMED`.
- **Spring AI and LangChain4j.** Each adapter is one artifact across framework lines, with
  `compileOnly` framework dependencies so your BOM owns the version. CI builds and tests each line
  below on every pull request ([details](docs/framework-compatibility.md)):

| Adapter | Framework line | Version tested | Spring Boot |
|---|---|---|---|
| `memory-spring-ai` | Spring AI 1.1.x | 1.1.8 | 3.5.15 |
| `memory-spring-ai` | Spring AI 2.0.x | 2.0.2 | 4.1.2 |
| `memory-spring-ai` | Spring AI 2.1.x | 2.1.0 | 4.2.0 |
| `memory-langchain4j` | LangChain4j 1.6.x | 1.6.0 | n/a |
| `memory-langchain4j` | LangChain4j 1.17.x | 1.17.2 | n/a |
| `memory-langchain4j` | LangChain4j 1.23.x | 1.23.0 | n/a |

## Configuration and profiles

The server reads every setting from `memory-server/src/main/resources/application.yml`, each with an
environment variable (`MEMORY_DATA_DIR`, `MEMORY_EMBEDDER`, `MEMORY_BIND`, `MEMORY_TOKEN` and so
on), and reports what is in force at `GET /api/v1/config`. A profile sets the whole policy at once:
`memory.server.profile=<name>` (`MEMORY_PROFILE`), or a path to your own file.

| Profile | For | What it changes from the defaults |
|---|---|---|
| `swe` | Coding agents | Agents' own writes cannot supersede; file-citation validation; events and the review queue on |
| `harness` | Many agents sharing one store | Every write must name its agent |
| `enterprise` | Pipelines under a schema | Only human, verifier, pipeline, import and consolidation authorities supersede; agent-private memory; attested-computation validation; events and the review queue on |
| `assistant` | Personal assistants | Nothing: the library defaults |

Each profile file states the reason for every setting and whether it was measured, designed or
judged ([profiles](docs/profiles.md)).

## Documentation

- [REST API](docs/rest-api.md), [command line](docs/cli/README.md), [container image](docs/container-image.md)
- [Profiles](docs/profiles.md), [framework compatibility](docs/framework-compatibility.md)
- [Agent isolation](docs/agent-isolation.md), [task scopes](docs/task-scopes.md),
  [attested computation](docs/attested-computation.md),
  [provenance of construction](docs/construction.md), [embedding recipe](docs/embedding-recipe.md)
- [Dreaming](docs/dreaming.md), [journal format](docs/journal-format.md),
  [projection format](docs/projection-format.md), [OKF import and export](docs/okf-import.md)
- [Relation wordings](docs/relation-wordings.md), [graph narration in search](docs/graph-search-pagination.md)
- [Structured server interface](docs/structured-server.md),
  [date provenance and resource binding](docs/structured-temporal-guards.md)
- [Evidence](docs/evidence.md) and its sources in [`benchmark-results/`](benchmark-results/EVIDENCE.md)
- [Porting ledger](PORTING.md): every behaviour reimplemented from the reference system, with its source

## Contributing

[AGENTS.md](AGENTS.md) is the contributor guide (build, conventions, quality gates) and
[WORKING-AGREEMENT.md](WORKING-AGREEMENT.md) the evidence rules every change and every number
follows.

```bash
./gradlew build javadoc            # compile, format check, static analysis, tests, javadoc
./gradlew spotlessApply            # google-java-format and license headers
python3 benchmark-results/2026-09-sota-campaign/regenerate_table.py --check   # evidence page, README table, number scan
```

Java code blocks in this README are compiled against the current modules by
`ReadmeSnippetsTest` (memory-facade), and the library quick start is run. Each block follows a
marker comment, `<!-- readme-snippet name=... kind=body|members [run] [expect="..."] [given="..."] -->`:
`body` blocks are statements (imports first), `members` blocks are class members, `given` declares
variables the block uses, and `run` executes the block and checks its output contains `expect`.
An unmarked Java block fails the test.

## Security

Report a vulnerability privately to security@integrallis.com rather than in a public issue. The
server binds to loopback and requires a generated API token by default; see
[REST conventions](docs/rest-api.md#conventions).

## Versioning

Semantic versioning from 1.0. Before 1.0 a minor version may break the API; the
[CHANGELOG](CHANGELOG.md) records every change.

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
