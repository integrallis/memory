# Framework compatibility

`memory-spring-ai` and `memory-langchain4j` are each one artifact across the framework lines below.
Their framework dependencies are `compileOnly`, so the application's own BOM chooses the framework
version at runtime; the adapters bring none of their own. The lines listed here are the ones a CI
matrix builds and tests on every pull request and every push to `main` (the `framework-compat`
job in `.github/workflows/ci.yml`). A line not listed is not claimed.

## Supported matrix

Versions were read from Maven Central's `maven-metadata.xml` for
`org.springframework.ai:spring-ai-client-chat` and `dev.langchain4j:langchain4j-core` on
2026-11-03; the Spring AI 2.1 cell was advanced to RC2 on 2026-11-10 using its published artifacts.
Each Spring Boot version is the one that Spring AI release's own published POMs
depend on (`spring-ai-client-chat` and `spring-ai-autoconfigure-model-chat-client`), not a guess.

| Adapter              | Framework line           | Version tested | Spring Boot | Recorded local result |
|----------------------|--------------------------|----------------|-------------|------------------------------|
| `memory-spring-ai`   | Spring AI 1.1.x          | 1.1.8          | 3.5.15      | pass, 43 tests (2026-11-10)  |
| `memory-spring-ai`   | Spring AI 2.0.x          | 2.0.2          | 4.1.2       | pass, 43 tests (2026-11-10)  |
| `memory-spring-ai`   | Spring AI 2.1 (pre-GA)   | 2.1.0-RC2      | 4.2.0-RC2   | pass, 56 tests (2026-11-10) |
| `memory-langchain4j` | LangChain4j 1.6.x        | 1.6.0          | n/a         | pass, 32 tests (per-event capture) |
| `memory-langchain4j` | LangChain4j 1.17.x       | 1.17.2         | n/a         | pass, 32 tests (per-event capture) |
| `memory-langchain4j` | LangChain4j 1.23.x       | 1.23.0         | n/a         | pass, 49 tests (both capture modes) |

The build job additionally tests the `gradle.properties` baseline (Spring AI 2.0.0 with Spring Boot
4.1.0, LangChain4j 1.23.0). The LangChain4j results above remain the 2026-11-09 measurements.
Spring AI 2.1.0-RC1 / Boot 4.2.0-RC1 also passed the session/tool suite locally before advancing
the CI cell to RC2.

Notes on the cells:

- **Spring AI 2.1 is a release candidate.** The cell tests `2.1.0-RC2`, paired with
  Boot `4.2.0-RC2` from its published POM; when 2.1.0 ships the cell moves to it.
- **Spring AI 2.1 deprecates `ChatMemory`.** `org.springframework.ai.chat.memory.ChatMemory` is
  `@Deprecated(since = "2.1.0", forRemoval = true)` in `spring-ai-model-2.1.0-RC1.jar` (read with
  `javap`). The adapter does not implement or use it, so production code compiled unchanged; one
  test referenced it as a class literal to assert the auto-configuration does not register one,
  and under `-Werror` that reference failed compilation on 2.1. The test now names the class
  instead, and the same assertion runs on every line.
- **LangChain4j 1.6.0 is the floor.** `ConversationCaptureListener` (#45) is built on the AI
  Service event API (`dev.langchain4j.observability.api.event`), which first ships in
  `langchain4j-core` 1.6.0: checked by listing the jar of the newest patch of every 1.x line on
  Maven Central (absent from 1.0.1 through 1.5.4, present from 1.6.0), so the lines before it cannot compile the adapter (seen on 1.0.1).
  The LangChain4j counts above were re-measured after #45 landed; they differ by line because the
  single-summary capture mode exists only from 1.23.0, and its variants are generated only there.
- **LangChain4j 0.x is not supported.** Its store and retriever interfaces differ; the policy is
  the one the vectors and models repositories follow.
- **Spring AI 1.0.x is not in the matrix.** The family policy supports 1.1.x and later; 1.0.x was
  not tested and is not claimed.

## Spring AI advisor ordering

The builders and Boot-created beans use these defaults (lower orders run first on the request and
wrap higher orders on the response):

| Advisor | Default order |
|---|---|
| `ConversationCaptureAdvisor` | `Ordered.HIGHEST_PRECEDENCE + 100` |
| `MemoryRecallAdvisor` | `Ordered.HIGHEST_PRECEDENCE + 150` |
| Spring AI 2.1 `SessionTurnAdvisor` | `Ordered.HIGHEST_PRECEDENCE + 200` |
| Spring AI 2.1 `ToolCallingAdvisor` | `Ordered.HIGHEST_PRECEDENCE + 300` |
| Spring AI 2.1 `SessionMemoryAdvisor` | `Ordered.HIGHEST_PRECEDENCE + 1000` |

Capture wraps the entire invocation, and recall runs once before session history and tool rounds.
Consequently, working memory gets one user question and the final answer; a failure or cancellation
in a later tool round marks that question failed without retaining a partial answer. Spring's session
advisors still own model history, including tool messages. `SessionAdvisors.session(id)` supplies the
same conversation context key capture reads.

Recall appends its labelled block to the first system message, keeping the application's original
text as its prefix and preserving that message's metadata. With no system message it supplies one.
This is required for Spring AI 2.1's session-backed tool loop: subsequent rounds carry only the
first system message from the request, so a separate recalled-context message would be lost when
the application supplied its own system prompt. Other messages and the original request are left
intact. The tool-loop tests check that recalled context reaches every model round, including when
an application system prompt is present.

Applications using Spring's default advisors need no ordering configuration. The existing
`Builder.order(int)` overrides remain available for custom chains: keep capture outside recall,
and both outside any advisor that retries or repeats the downstream chain. Register a custom advisor
bean to override Boot's bean; auto-configuration backs off. Supplying the beans does not install them
on a `ChatClient`: the application still adds capture and, when enabled, recall to its client.

`SessionRecipeTest` and `SessionToolLoopTest` compose real Spring session and tool advisors with
our default builders and Boot beans. They run from `src/sessionTest/java` only on the Spring AI 2.1
line, where that API exists; session dependencies remain test-only. The ordinary adapter and
failure/cancellation tests run on every supported line.

## A failed model call (#296)

Both adapters capture the user's turn into working memory around a model call. When the call fails,
that turn is a question nobody answered. Left as an ordinary turn, extraction is offered it and the
next turn recalls it as context. What each framework does on a failure was read from the bytecode
of every version in the matrix (`javap -c -p`), not assumed:

| Framework, versions | What the source does on a failure | Consequence for the adapter |
|---|---|---|
| Spring AI 1.1.8, 2.0.2, 2.1.0-RC1: `BaseAdvisor.adviseCall` | `before`, `nextCall`, `after`, with no exception table: a throwing `nextCall` skips `after`. Identical in all three. | The capture advisor overrides `adviseCall` and settles the user turn in a `catch` before rethrowing. |
| Same versions: `ChatClientMessageAggregator` / `MessageAggregator.aggregate` | The consumer that receives the aggregated response is called only from `doOnComplete`; `doOnError` only logs `Aggregation Error`. | A stream that errors never reaches `after`, and its partial text is dropped. The advisor settles the turn on `doOnError` and `doOnCancel`. |
| Same versions: `BaseAdvisor.adviseStream` | `onErrorResume` replaces any error with `IllegalStateException("Stream processing failed")`. | `MemoryRecallAdvisor` used the inherited method, so a model's own streaming exception never reached the application with it in the chain. It now overrides `adviseStream` without the wrapping. |
| LangChain4j 1.6.0, 1.17.2: `DefaultAiServices$1.invoke` | `catch (Exception)` around the invocation fires `AiServiceErrorEvent` and rethrows the same exception (an `Error` is not caught there). The started event fires before the model call. | The listener hears the failure on the blocking path. |
| LangChain4j 1.23.0: same | `catch (Throwable)`, `TerminalEvents.fireError`, rethrow. The registrar emits `AiServiceInvocationSummaryEvent` on a completed, error or cancelled event. | Summary mode sees an invocation that ended without completing. |
| LangChain4j 1.6.0, 1.17.2: `AiServiceStreamingResponseHandler.onError` | Fires the error event only when the application set an error handler; with `ignoreErrors()` it logs `Ignored error` and fires nothing. | Such a failure is never reported to the listener. Per-event capture writes the turn marked failed when the invocation starts, so it stays marked. |
| LangChain4j 1.23.0: same | Fires the error event first, whether or not a handler is set. | Every streaming failure is reported. |
| All six versions: the frameworks' own history | Spring AI's `MessageChatMemoryAdvisor` adds the user message in `before`. LangChain4j adds it to `ChatMemory` before the model call and adds the answer only on completion. Neither removes the user message on a failure. | Their history layers keep the unanswered question. This library does not own that layer. |

What the adapters do (owner decision 2026-11-09; there is one route):

- The user turn of a failed call stays in the session's transcript, marked failed
  (`MemoryMessage.isFailed()`). memory-server's session response reports it with `"failed": true`.
  It is left out of extraction, compaction's summary, dreaming, the MCP `working_memory_get` tool and
  the history window `MemoryChatMemoryStore` hands LangChain4j, which all read
  `WorkingMemory.contextMessages()`. `TranscriptReadersTest` fails if a new reader of the transcript
  does neither that nor show failed turns marked.
- Spring AI marks the turn through `WorkingMemorySessions.markTurnFailed`. If an extraction pass
  consumed it while the call was running, everything that pass staged is discarded as
  `FAILED_TURN` and the pass's other turns are offered again.
- LangChain4j records a completed invocation through `WorkingMemorySessions.recordExchange`. In
  summary mode a failed or cancelled invocation writes the turn marked failed. In per-event mode the
  turn is written marked failed when the invocation starts and unmarked when it completes, so a
  failure LangChain4j never reports (the `ignoreErrors()` row above) still leaves it marked.

Every write goes through `WorkingMemorySessions.serialized`, and the application gets the model's
exception unchanged. Text a stream produced before it failed is not stored. A Spring AI stream the
caller cancels before it completes is treated like a failure, as is LangChain4j 1.23.0's
cancellation event in summary mode.

## Reproducing a cell

```bash
./gradlew :memory-spring-ai:test -PspringAiVersion=1.1.8 -PspringBootVersion=3.5.15
./gradlew :memory-langchain4j:test -Plangchain4jVersion=1.6.0
```

Spring Boot must move with Spring AI: pass both properties together, using the pairing in the table.

## How a cell proves what it tested

A version property that silently stopped reaching the build would make every cell test the
baseline and pass. So the effect is asserted, not the declaration: `verifyFrameworkVersions` (root
`build.gradle.kts`) runs before each adapter's test task, reads the resolved `compileClasspath` and
`testRuntimeClasspath`, prints `requested=… resolved=…` for every framework coordinate, writes them
to `<module>/build/framework-compat/resolved.txt`, and fails if any resolved version differs from
the requested one. The CI step then reads that file back into the job summary and checks the
expected line is present for both classpaths, and a cell that ran zero tests fails.

Checked against a deliberate break on 2026-11-03: adding a second `langchain4j-core:1.23.0` pin to
the test runtime and running with `-Plangchain4jVersion=1.17.2` failed with
`testRuntimeClasspath resolves dev.langchain4j:langchain4j-core to 1.23.0, not the requested 1.17.2`.

This repository does not use Gradle dependency locking, so the models repository's `--write-locks`
flag would do nothing here and is not passed.

## The published POM carries no framework groupId

`verifyPomFrameworkGroups` generates each published module's real POM (through a `maven-publish`
publication with no repository configured, so nothing is published by it) and fails `check` if any
`<dependency>` names a groupId of `org.springframework`, `org.springframework.*`, `dev.langchain4j`
or `dev.langchain4j.*`. It covers every module in `publishedModuleNames`, so a framework dependency
arriving through another published module is caught at that module's POM.
`verifyPomLeakCheckRejectsLeak` is the rule's negative test and also runs under `check`: the rule
must reject each of those groups in a synthetic POM and accept a clean one. Checked against a real
break on 2026-11-03 as well: changing `memory-spring-ai`'s `spring-ai-model` from `compileOnly` to
`implementation` failed the build with `memory-spring-ai's published POM declares
[org.springframework.ai]`.

There is no publish workflow in this repository yet. Both checks run in `./gradlew build`, which a
publish will run; wiring the compat matrix as a required gate of that workflow is part of the
release work (#49).
