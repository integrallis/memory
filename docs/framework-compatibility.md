# Framework compatibility

`memory-spring-ai` and `memory-langchain4j` are each one artifact across the framework lines below.
Their framework dependencies are `compileOnly`, so the application's own BOM chooses the framework
version at runtime; the adapters bring none of their own. The lines listed here are the ones a CI
matrix builds and tests on every pull request and every push to `main` (the `framework-compat`
job in `.github/workflows/ci.yml`). A line not listed is not claimed.

## Supported matrix

Versions were read from Maven Central's `maven-metadata.xml` for
`org.springframework.ai:spring-ai-client-chat` and `dev.langchain4j:langchain4j-core` on
2026-11-03. Each Spring Boot version is the one that Spring AI release's own published POMs
depend on (`spring-ai-client-chat` and `spring-ai-autoconfigure-model-chat-client`), not a guess.

| Adapter              | Framework line           | Version tested | Spring Boot | Local result, 2026-11-09 (Spring AI: #296; LangChain4j: #349) |
|----------------------|--------------------------|----------------|-------------|------------------------------|
| `memory-spring-ai`   | Spring AI 1.1.x          | 1.1.8          | 3.5.15      | pass, 40 tests               |
| `memory-spring-ai`   | Spring AI 2.0.x          | 2.0.2          | 4.1.2       | pass, 40 tests               |
| `memory-spring-ai`   | Spring AI 2.1 (pre-GA)   | 2.1.0-RC1      | 4.2.0-RC1   | pass, 40 tests (after #48's test fix) |
| `memory-langchain4j` | LangChain4j 1.6.x        | 1.6.0          | n/a         | pass, 74 tests (per-event capture) |
| `memory-langchain4j` | LangChain4j 1.17.x       | 1.17.2         | n/a         | pass, 74 tests (per-event capture) |
| `memory-langchain4j` | LangChain4j 1.23.x       | 1.23.0         | n/a         | pass, 117 tests (both capture modes) |

The build job additionally tests the `gradle.properties` baseline (Spring AI 2.0.0 with Spring Boot
4.1.0, LangChain4j 1.23.0).

Notes on the cells:

- **Spring AI 2.1 is a release candidate.** Maven Central carries `2.1.0-M1` and `2.1.0-RC1` and no
  GA as of 2026-11-03. The cell tests the RC; when 2.1.0 ships the cell moves to it.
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

## LangChain4j history in `MemoryChatMemoryStore` (#349)

The table above says LangChain4j's own history keeps the unanswered question. When that history is
`MemoryChatMemoryStore`, the question lands in working memory. The fix pairs the store with the
capture listener (owner decision 2026-11-09):

```java
var store = new MemoryChatMemoryStore(sessions, MemoryChatMemoryStore.defaultScopes("acme", "jordan"));
var capture = ConversationCaptureListener.builder().pairedWith(store).build();
AiServices.builder(Assistant.class)
    .chatModel(model)
    .chatMemoryProvider(id -> MessageWindowChatMemory.builder().id(id).maxMessages(20).chatMemoryStore(store).build())
    .registerListeners(capture.listeners())
    .build();
```

How the pieces were chosen, read from the sources jars of 1.6.0, 1.17.2 and 1.23.0:

| Question | What the source says | Consequence |
|---|---|---|
| Can the store see the AI Service's listeners? | `ChatMemoryStore` receives only `(memoryId, messages)` on every line (`getMessages`, `updateMessages`, `deleteMessages`; 1.23.0 adds `*Async` variants with the same arguments). `LangChain4jManaged.CURRENT` is a thread-local marked `@Internal`, since 1.8.0, so absent from 1.6.0. | No. Pairing is explicit: `ConversationCaptureListener.builder().pairedWith(store)`. |
| Does the listener hear of an invocation before the store writes its question? | `AiServiceStartedEvent` fires before `chatMemory.add(userMessage)`: `DefaultAiServices.java` 1.6.0 `:250`/`:311`, 1.17.2 `:209`/`:267`, 1.23.0 `:408`/`:1026` (and `:545` before the asynchronous `addAsync` at `:1176`). `DefaultAiServiceListenerRegistrar` calls each listener in turn on the firing thread. | The listener announces the invocation with its question (`AiServiceStartedEvent.userMessage()`, `AiServiceStartedEvent.java:26` on all three lines). The store gives a new user turn to the running invocation whose question it is, so invocations that overlap on one conversation cannot take each other's turn. The store warns once when it saves a new user turn no announced invocation asked. |
| What does the store receive? | `MessageWindowChatMemory.add` reads the store, appends, and saves the whole window (1.6.0 `:53-67`, 1.23.0 `:69-74`); `messages()` re-reads the store each time. 1.6.0 builds the request from `chatMemory.messages()` after adding (`DefaultAiServices.java:311-312`). | The window never holds a failed turn, so `replaceMessages` must not match one (it did, and on 1.6.0 that emptied the request). A window is the stored conversation's tail plus what was added, so it is aligned with that tail by position: a trailing "continue" is a new turn even when an older "continue" is stored (the #351 review found the older copy taken for it, and marked failed). |
| Where does the system message go? | 1.6.0 replaces a changed system message at the end of the window. From 1.17.2, `alwaysKeepSystemMessageFirst` puts it first (1.17.2 `MessageWindowChatMemory.java:83`, 1.23.0 `:110`), and eviction skips a leading system message on every line (1.6.0 `:82`, 1.17.2 `:127`, 1.23.0 `:179`). | Saving a changed system message kept first can end the window with another invocation's question. Only a save that adds a new trailing user turn is a question. System messages are matched by text, apart from the alignment. A failed turn goes back after the nearest earlier turn the window still holds, so it stays after a system message kept first. |
| Is the stored text the listener's text? | 1.6.0 stores the augmented message; 1.17.2 and 1.23.0 store the original or the augmented one by `storeRetrievedContentInChatMemory`. `DefaultContentInjector`'s template is the question, a blank line, then "Answer using the following information:" (1.6.0 `DefaultContentInjector.java:48-53`, 1.17.2 `:47-52`, 1.23.0 `:47-51`); output-format instructions start with `"\nYou must"` (1.6.0 `ServiceOutputParser.java:106`). | A turn belongs to the running invocation whose question it is, or begins with followed by a line break; the longest such question wins, never the oldest (the #354 review found "book" taking "Shall we book it for Friday?"'s augmented turn). Only when no question begins the text does one it contains count, again the longest. Equally good owners with the identical question get the turns first in, first out (the words are the same either way, and leaving one unclaimed would leave a failed question unmarked); equally good owners with different questions get nothing, and the store warns. |

**Thread affinity (third review of #357).** On every supported line LangChain4j fires the
started event and then adds the user's message to `ChatMemory` in one call on the calling thread,
with augmentation and input guardrails between them:

| Line | Started | Augmentation | Input guardrails | `chatMemory.add(userMessage)` |
|---|---|---|---|---|
| 1.6.0 | `DefaultAiServices.java:250` | `:265` | `:278` | `:311` |
| 1.17.2 | `:209` | `:228` | `:243` | `:267` |
| 1.23.0, return types neither asynchronous nor reactive (`TokenStream` included) | `:408` | `:734` ("on the calling thread") | `:765` | `:1026` (via `assembleMessages`, `:775`) |

Listeners run on the firing thread (`DefaultAiServiceListenerRegistrar.java` 1.6.0 `:114`, 1.17.2
`:123`, 1.23.0 `:94`/`:222`) and `MessageWindowChatMemory.add` saves synchronously. So the paired
listener puts the invocation on its thread at the started event, and the store gives the question
it saves on that thread to that invocation, whatever its words. That attribution needs no text: a
question rewritten by a guardrail, augmented, or equal to another invocation's is still its own.
1.23.0's asynchronous and reactive AI services (`isAsynchronousOrReactive`, `:179`) save through
`addAsync` (`:1176`) on the store's executor; there the store falls back to the text rules above
and counts each such claim (`MemoryChatMemoryStore.textMatchedClaims()`), logged at most every ten
minutes. The thread is cleared when the store saves the question, when the save throws, and on the
invocation's outcome on that thread, so nothing is left on a pooled thread.

What a paired listener does: on a failure it marks the turn the store saved for that invocation
(`WorkingMemorySessions.markTurnFailed`), synchronously on the thread that reports the failure.
LangChain4j fires the error event before the failure reaches the application (blocking: 1.6.0
`DefaultAiServices.java:229`, then rethrow; streaming: before the application's error handler,
1.6.0 `AiServiceStreamingResponseHandler.java:368`, 1.17.2 `:534`, 1.23.0 `:591`), so the next
request's history no longer carries the question. On a completion it does nothing, because
LangChain4j adds the answer through the store. It writes no turn of its own: an invocation the
store never saved (a service without chat memory, a guardrail that refused it) leaves nothing,
because the words the listener heard are the question before guardrails, which may have kept them
out of memory (a redacted card number, say).

What the pairing holds is bounded: at most 16 unsettled invocations per conversation and 4096 in
all. One more forgets an invocation nothing has been heard of for ten minutes first, else the
oldest. Forgetting one that was not stale is counted (`MemoryChatMemoryStore.forgottenInvocations()`,
`ConversationCaptureListener.forgottenInvocations()`, which adds the listener's own bounded state)
and logged as a WARNING at most every ten minutes. A forgotten invocation's failure is not marked,
and nothing is written in its place. Settling an invocation as soon as the next one on its
conversation starts would bound it tighter, but would forget one still running beside it.

Windows that are not the stored conversation's tail: a summarising memory puts a summary first,
and compaction between LangChain4j reading the window and saving it back removes turns the window
still carries. `replaceMessages` keeps the longest run of the window that equals the stored
conversation's last turns, matches what comes before it one for one by role and content (as it
matched every message before #349), and treats what comes after it as new. Turns still stored keep
their consumed mark, and only new messages are offered to extraction again.

A run of equal questions (two "continue"s stored, a window of two, a third "continue" added) saves
a window equal by content to the stored one. Paired, the listener announced the question, so the
store tells `replaceMessages` the last message was just added, and it is a new turn. Unpaired,
nothing says so, and the save is taken as unchanged: the third "continue" is not stored as a turn
of its own.

Not covered: below 1.23.0 a stream started with `ignoreErrors()` reports no failure to any
listener (the table above), and paired, that turn stays unmarked. Unpaired capture writes the turn
marked failed when it starts; paired, the store's copy is the one LangChain4j reads back as the
request's history, so it cannot start marked. `PairedChatMemoryStoreTest` pins this per line.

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
