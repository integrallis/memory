# Framework compatibility

`memory-spring-ai` and `memory-langchain4j` are each one artifact across the framework lines below
(`memory-spring-ai-session` is on the 2.1 line only; see below).
Their framework dependencies are `compileOnly`, so the application's own BOM chooses the framework
version at runtime; the adapters bring none of their own. The lines listed here are the ones a CI
matrix builds and tests on every pull request and every push to `main`, and again before every
release publishes (`.github/workflows/framework-compat.yml`, called by `ci.yml` and `release.yml`; a
failing line blocks the publish). A line not listed is not claimed.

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
| `memory-spring-ai`   | Spring AI 2.1.x          | 2.1.0          | 4.2.0       | pass, 56 tests (2026-11-18)  |
| `memory-spring-ai-session` | Spring AI 2.1.x    | 2.1.0          | 4.2.0       | covered by the CI matrix |
| `memory-langchain4j` | LangChain4j 1.6.x        | 1.6.0          | n/a         | covered by the CI matrix |
| `memory-langchain4j` | LangChain4j 1.17.x       | 1.17.2         | n/a         | covered by the CI matrix |
| `memory-langchain4j` | LangChain4j 1.23.x       | 1.23.0         | n/a         | covered by the CI matrix |

The build job additionally tests the `gradle.properties` baseline (Spring AI 2.0.0 with Spring Boot
4.1.0, LangChain4j 1.23.0).

`memory-spring-ai-session` (#444) is the exception to "one artifact across every line": it
implements Spring AI's `SessionRepository`, an interface that exists only from 2.1.0, so it
compiles against 2.1.0 with its own properties (`springAiSessionVersion`,
`springBootSessionVersion`) and has one cell, the line that introduced the API. `memory-spring-ai`
stays on its 2.0 baseline for current users, and the session module depends on it. The session
module's tests run Spring AI's own `AbstractSessionRepositoryContractTests` (from `spring-ai-test`
2.1.0, unmodified) over memory's in-memory and file-backed stores, and its auto-configuration through
Spring AI's `SessionServiceAutoConfiguration`. The module is opt-in: it registers nothing unless
`integrallis.memory.session.enabled=true`.

`SemanticSearchSessionRepository` (#443, off unless the module is enabled and
`integrallis.memory.session.semantic-search.enabled=true`) answers `searchEvents`, and so Spring
AI's `conversation_search` tool, with the keyword matches the reference gives followed by
embedding-similar messages above a configured floor. The [frozen published-data evaluation](../benchmark-results/2026-12-25-session-search/README.md)
found no consistent recall improvement in the primary `ANY` mode: keyword results already
filled almost every first page. The separately reported `ALL` sensitivity mode improved.
The fixed keyword constructor and selected datasets do not establish a generally suitable
similarity floor; the application still chooses it. Defaults remain unchanged.

Its bounded embedding cache treats session and event IDs as separate values. A session removal
invalidates cache fills from searches that began before the removal, including when the session
and event IDs are reused. Memory's repository reports the exact removed session; an expiry sweep
through another delegate reports only a count, so a nonzero sweep clears the bounded cache.
An in-flight search can finish over its original event snapshot, but its vectors are not retained
after an observed removal (#755).

Spring AI 2.1.0-RC1 / Boot 4.2.0-RC1 also passed the session/tool suite locally before advancing
the CI cell to RC2, and the cell moved to GA on release.

Notes on the cells:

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
  LangChain4j tests differ by line because invocation-summary capture is available from 1.23.0;
  removal, compensation and asynchronous service fixtures also depend on framework capabilities.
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

`SessionRecipeTest`, `SessionToolLoopTest`, and `SessionBackedMemoryTest` compose real Spring
session and tool advisors with our default builders and Boot beans. `SessionBackedMemoryTest`
explicitly verifies that recalled context sits after Session's injected history in the prompt and
that capture records one user turn per exchange, not the compacted history (#43). The tests run
from `src/sessionTest/java` only on the Spring AI 2.1 line, where that API exists; session
dependencies remain test-only. The ordinary adapter and failure/cancellation tests run on every
supported line.

Spring AI Session does not expose a post-compaction listener, but its `CompactionStrategy` SPI is
interceptable. `ForwardingCompactionStrategy` (production code in `memory-spring-ai-session` since
#445, test-only before) delegates to the real strategy and appends the covered events (messages,
tool calls and tool results) to the session's working memory, each event once, with the event id
as the turn id, through the facade's write checks; a persistent ledger keeps a cleared, folded or
forgotten turn, or one from before an erasure, from coming back, and an erasure deletes the erased
principal's Spring AI sessions. Each tool call's and tool result's call id is kept with its turn
(#871), so an author-scoped erasure (`eraseRecords`) binds every tool result to its call by the
rules of the reply paragraph in rest-api.md and covers the session log too. Every event is stamped
with the tenant's event count when it is written, and belongs to its session's owner (a change of
owner first stamps the events already written with the owner they had). The erasure freezes a
watermark with its selection, and a session's log writes take working memory's lock for the
session, so none lands inside an erasure; no lock is held while a decorated service's delegate runs,
so the delegate's work inside an append (Spring AI summarising a compaction with a model) never
holds up an erasure, and a delegate may append to another session. The watermark is recorded when
the selection is frozen, before any store's guard runs, so capture refuses an event from before it
even when a guard fails and the erasure is retried; a turn of the author's that working memory
holds below it but the selection does not name refuses the erasure. An event written after a
restore rolled the event counter back still counts above every watermark the store records. A
restored store must be re-checked by the restore guards (`erasurePurge().resume()`) before another
repository writes to it: a repository that was already open reads the floor from the store, and a
restore can roll that back too. The principal's erasure takes, from every
session (a deleted one a restore brings back included), each of their events below the watermark
that it selects, that working memory does not hold, or that is a recall, summary or compaction
event; promotion counts stay, a turn the erasure keeps as a retained record's evidence stays,
another principal's events are untouched, an event written after the erasure stays, and an erased
event leaves a tombstone holding only its id, so it cannot be appended again. Capture refuses an
event that was erased or written before an erasure of its owner, however late it comes. A session
log holding an event of a kind the module does not classify refuses the request. The `CompactionForwarding` bean wraps a strategy where the application configures
compaction: `SessionAdvisors.builder(service).compaction(trigger, forwarding.wrap(strategy))`.

With `memory-spring-ai-session` and Spring AI's session auto-configuration, turns are captured from
the session's event log rather than by `ConversationCaptureAdvisor` (#446): `SessionEventCapture`
decorates the `SessionService` and appends every message event it records to working memory, and
the capture advisor leaves every call that names a conversation, so a turn is captured once.
Memory's recall and promotion are written into the log as `MEMORY.RECALL` and `MEMORY.ADMIT`
events, which are not messages and so never enter the view a model is sent.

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

## LangChain4j chat memory and failed questions (#349)

The #296 table above says LangChain4j's own history keeps the unanswered question. When that
history is this library's working memory, the question must be marked failed, and that needs to
know which invocation added which message. A `ChatMemoryStore` cannot know: LangChain4j hands it a
memory id and the whole window on every save. So the conversation is kept in a `ChatMemory` of this
library's own, `MemoryChatMemory`, which LangChain4j calls once per message.

What LangChain4j gives a chat memory, read from the sources jars of 1.6.0, 1.17.2 and 1.23.0 (1.23.0
is the newest release on Maven Central, `maven-metadata.xml` `<release>`, read on 2026-11-09):

| Question | What the source says | Consequence |
|---|---|---|
| The interfaces | `ChatMemory`: `id()`, `add(ChatMessage)`, `messages()`, `clear()` (1.6.0 `ChatMemory.java:19,26,55,60`); `set(...)` from 1.17.2 (`:63,85`, default: `clear()` then `add`); `addAsync`, `setAsync`, `messagesAsync` from 1.20.0 (1.23.0 `:133,152,168`, default: a failed future). `ChatMemoryProvider.get(Object memoryId)` (`ChatMemoryProvider.java:23` on all three), in the `langchain4j` module, not `langchain4j-core`. | `MemoryChatMemory` implements all of them; `set` is overridden so a tool compensation does not discard staged memories. The adapter adds `langchain4j` as a second `compileOnly` dependency. |
| How the question is added | Once, on the calling thread, after augmentation and input guardrails: `chatMemory.add(userMessage)`, 1.6.0 `DefaultAiServices.java:311` (augmented message), 1.17.2 `:267`/`:269` and 1.23.0 `:1026`/`:1028` (augmented and guarded when `storeRetrievedContentInChatMemory`, else the original). 1.23.0's asynchronous and reactive services add it off the thread through `addAsync` (`:1176`). | Each add is one new turn; nothing is inferred. |
| Model responses and tools | Each model response is added as it arrives, tool requests included (`ToolService.java` 1.6.0 `:226`, 1.17.2 `:561`, 1.23.0 `:663`); each tool result is added one by one (1.6.0 `:259`, 1.17.2 `:616`, 1.23.0 `:1194`); streaming through `AiServiceStreamingResponseHandler.addToMemory`. A compensated tool result rewrites memory with `set` (1.17.2 `:700`, 1.23.0 `:1594`). | Tool requests and results are kept as given for the life of the memory object, so a tool loop sees its execution ids. |
| Identity | No version hands a chat memory an invocation id or `InvocationContext`: `ChatMemoryService.getOrCreateChatMemory(Object memoryId)` (1.6.0 `:31`, 1.17.2 and 1.23.0 `:30`). Listener events do carry `InvocationContext.invocationId()`. | The invocation is tied to the add by thread: the capture listener pushes it at the started event (which fires on the calling thread before the add, listeners synchronous), and the add on that thread claims it. The upstream issue langchain4j/langchain4j#7047 proposes passing the invocation's identity to chat-memory operations. |
| Leaving the thread | `AiServiceRequestIssuedEvent` fires after the add and before the model call from 1.17.2 (`AiServiceTokenStream.java:252`, `ToolService.java:819`; 1.23.0 `DefaultAiServices.java:876`, `ToolService.java:1794`); 1.6.0 has no such event type. | From 1.17.2 an invocation whose service keeps its history elsewhere leaves the thread before its model call. On 1.6.0 it stays until it ends (a known limitation, pinned by a test). |
| The model request | 1.6.0 adds the question to the chat memory and then reads the memory back as the request (`DefaultAiServices.java:310-312`); 1.17.2 (`:264-271`) and 1.23.0 (`:1022-1030`) read the memory first, add the question, and append the question to the request themselves. | On 1.6.0, concurrent invocations of one conversation see each other's questions in their requests, and the last user message of a request is often another invocation's (#517: 196 of 400 requests through `MemoryChatMemory`, about 1 to 19 through the bound store, under 400 virtual-thread invocations over 8 conversations; 0 on 1.17.2 and 1.23.0). That is LangChain4j's own behaviour, and the adapter does not change it. Which question is marked failed is not affected: each question is marked failed exactly when its own invocation failed, on every line and both routes (`ConcurrentVirtualThreadAttributionTest`). For concurrent invocations sharing a conversation, prefer 1.17.2 or later, where each request ends with its own question. |
| System messages | `MessageWindowChatMemory.add` drops an equal system message and replaces a different one, appending the replacement (1.6.0 `:53-67`), or putting it first with `alwaysKeepSystemMessageFirst` (1.17.2 `:83`, 1.23.0 `:110`). | `MemoryChatMemory` drops an equal one and replaces a different one, always first. |

### The view LangChain4j is shown

LangChain4j treats what `ChatMemory.messages()` returns as the whole conversation. An output
guardrail that removes a message reads `messages()`, calls `clear()` and adds the rest back
(`OutputGuardrailExecutor.java` 1.17.2 `:121-132`, 1.23.0 `:229-240`); a compensated tool rewrites
memory with `set` on a copy of `messages()` (`ToolService.java` 1.17.2 `:682-700`, 1.23.0
`:1594`). So `MemoryChatMemory` treats `messages()` as a view of working memory. Each call hands out
new message objects. **Nothing LangChain4j does through the memory removes a turn from working
memory**: a turn it takes out is *hidden*, marked in the session's data
(`WorkingMemory.HIDDEN_PREFIX`), and shown again if one of its message objects is added back. A
hidden turn takes the failed turns' path (owner decision 2026-11-10): it stays in the transcript for
erasure and audit, and `contextMessages()` and `unpersistedMessages()` leave it out, so it is
neither handed back to a model nor extracted; compaction may fold it and leaves it out of the
summary; memory-server's session response marks it `hidden`.

- **A rejected answer.** When an output guardrail rejects an answer (the `OutputGuardrailExecutedEvent`
  carries the message LangChain4j added, so the turn is found by identity), the answer is hidden
  at that moment and the mark persisted: it is out of extraction, of every other reader's view and
  of a restarted process's view at once, and whatever an extraction pass already staged from it is
  discarded as `HIDDEN_TURN`, as a failed turn's is. Only the rejecting invocation's own reads
  still show it until its outcome, as LangChain4j's reprompt and its removal by position expect.
  LangChain4j keeps the rejected answer in the chat memory when the reprompt that follows succeeds
  (`OutputGuardrailExecutor` 1.17.2 `:80-96`), and stores the accepted answer nowhere. Hiding a
  rejected answer needs the message object LangChain4j added: a wrapper that copies it on its way
  into the memory defeats it, and is counted (`copiedMessages()`) and reported once.
- **Streaming.** A streaming invocation's output guardrail runs on the model's callback thread and
  removes a rejected answer there, synchronously within the guardrail's event dispatch
  (`AiServiceStreamingResponseHandler` 1.17.2 `:289-292` and `:427`, 1.23.0 `:498`; the event from
  `AbstractGuardrailExecutor` 1.17.2 `:123`, 1.23.0 `:127`). The invocation is put on that thread
  at its guardrail event until its outcome, so the removal's clear is its own. A streaming
  invocation leaves its caller's thread once its request is built, so a later call there is never
  taken for it if its outcome never comes. An invocation silent for 30 minutes (no event, add or
  read for it) is settled as stale (`staleInvocations()`): unpinned, and taken off any thread it
  was put on for a guardrail event (a synchronous invocation keeps its own thread), its identity
  kept, so a late guardrail event or outcome is still handled as its own.
- **No outcome.** An invocation's turns are decided without an outcome at the earlier of 30 silent
  minutes and its session's expiry less a margin, by one rule in every capture mode. A time-based
  decision is a guess, so it does the least and is reversible: the question is marked failed,
  never released unmarked (`decidedWithoutOutcome()`), nothing is hidden, and the invocation's own
  view is unchanged, so a live invocation that ran past the bound is never damaged. Any event
  carrying its id revives it (`revivedInvocations()`). Its turns stay held, and turns its thread
  adds after it went stale or was decided are held as doubtful until it is revived (then they are
  its own) or finally forgotten (then they are released). On 1.6.0, without a request-issued
  event, a live decided invocation is revived only by its guardrail event or outcome, and shows its
  question as failed until then. A success after a decision counts as a revival too, so
  `revivedInvocations()` means the same on every line. Each decision and each revival is one step
  under the conversation's session lock, the decision re-checked there against any revival since
  the sweep prepared it, and a decision counts only once its failed mark is stored: a store failure
  leaves the question undecided and held, and the next sweep retries it. A tombstone is forgotten
  two hours after its decision, and a provider with such an invocation is held until then.
  Forgetting is final whichever path forgets (the tombstone's age, or the bound of 4,096 tracked
  invocations): an undecided question is marked failed, held and doubtful turns are released, and
  a clear the invocation was taken for is applied (withdrawing anything staged from those turns).
  The cleared turns and an undecided question stay held from extraction until then, and from the
  moment the invocation is forgotten until that is stored, retried at the next sweep if storing
  fails. An application's `clear()` on the thread of a stale or decided invocation is the
  application's. This covers a stream the user cancelled on 1.17.2, which reports no cancellation;
  1.23.0 reports one, with the same result.
- **Sweeps, and no thread.** The adapter starts no thread. Decisions and forgetting run in a sweep
  of every busy provider over the sessions instance, at most once a second per provider, at each
  extraction pass (once per pass, before the session is read) and each chat-memory operation. An
  application that wants them made while its conversations are idle calls
  `MemoryChatMemoryProvider.sweep()`, or schedules it on its own executor with
  `sweepEvery(scheduler, period)` and cancels the returned future when done. Every sweep catches,
  logs and skips a failure of one provider, `Error`s included, and never throws; a session that
  cannot be read is not taken as expiring and is decided by staleness alone, and the provider's
  other conversations are still decided. The scheduled task refers to its provider weakly: a
  provider the application dropped without cancelling is collected, and the task cancels itself at
  its next run. The extraction gate asks only the providers holding turns of the session being
  extracted. A question is claimed, and any other turn attributed, in the same locked step that
  stores it, so no pass reads it before it is held. Indexing a provider and re-indexing it never
  interleave, and each pass first indexes any busy provider that holds turns of the session but is
  missing from the index. In core, one gate's `beforePass` failing is logged and does not abort the
  pass.
- **Extraction lags one exchange.** The turns an invocation adds are offered to extraction only
  after its outcome, or, for an answer, once its output guardrails accept it, because LangChain4j
  stores an answer before its guardrails judge it. Turns no invocation owns (an asynchronous
  service's, an application's own) are offered at once, as before; a rejected answer among them
  cannot be told from the rest until it is hidden, and what was staged from it is then
  discarded.
- **Turn ids.** Every turn has an id, unique in its session and stable, and every mark is keyed on
  it (hidden marks, tool calls, content parts, what extraction staged from a turn), so two turns
  sharing a time never share a mark; compaction removes a folded turn's marks with it.

- **`clear()` inside an invocation** (the capture listener puts the invocation on its thread, so
  the memory knows it) records that the invocation cleared the view it last read, and stores
  nothing. Objects of that view added back are kept, by identity. At the invocation's outcome,
  reported by its id, the view's turns that were not added back are hidden. Until then only that
  invocation's own reads leave them out: a concurrent invocation on the same conversation sees the
  whole conversation, because nothing changed in between. (When the clear took effect before its
  re-adds, a concurrent invocation could be sent a request without the history.)
- **`clear()` with no invocation on the thread** (an application's own call) hides every turn of the
  conversation but its system message, at once, inside the window and beyond it, whichever thread
  read it last. LangChain4j sets the system message at every call. `forget()` erases the
  conversation through the discard path (#294). Without the capture listener registered, every
  `clear()` is this one.
- **`set(list)`** acts on the view that issued its objects (the invocation's own view first): it keeps
  that view's objects it is given, hides the ones it is not, puts a replacement right after the
  message it replaces (a rolled-back tool result follows its request; the replaced result is
  hidden), and adds new ones. Given objects of no known view, it hides the conversation as a direct
  `clear()` does and adds them.
- **Identity, and copies.** An object already stored is never stored again. A view a running
  invocation read is kept with the invocation and pinned in the provider's bound, so other
  conversations read meanwhile cannot make its re-adds store turns twice. A wrapper that copies the
  messages it is handed defeats identity; inside an invocation's own clear and re-add, and only
  there, a copy equal to an object of the cleared view is taken as that object. A copy of the
  summary note is recognised by its "Summary of the earlier conversation:" start, never replaces
  the system message and is never stored. Copies are attributed to no invocation, never marked
  failed, and counted (`MemoryChatMemoryProvider.copiedMessages()`); the first is reported in a
  WARNING ("the memory is wrapped by something that copies messages; failure marking needs the
  original instances"). Anywhere else, a message equal to an earlier one is a new turn.
- **One lock.** Every operation runs inside `WorkingMemorySessions.serialized` for the
  conversation's session and waits for no other lock while holding it. An application may call
  the memory inside `serialized` for the same session (to make several calls one step): the lock is
  reentrant, and no order can be inverted.
- The view always holds the current exchange: the current invocation's question (else the newest
  question) and everything added since, its tool rounds included. Earlier turns are added newest
  first while they fit the session's token budget and `maxMessages`, whole tool groups only, as
  `MessageWindowChatMemory` evicts a tool request with its results (1.6.0 `:77-94`, 1.17.2
  `:122-139`, 1.23.0 `:174-192`). An exchange that alone exceeds the limits is handed over whole and
  counted (`MemoryChatMemoryProvider.oversizedWindows()`), so the model never gets a request
  without the question. On 1.6.0 that matters for the request itself: it is built from
  `messages()` after the add (`DefaultAiServices.java:311-312`), while later lines append the
  question themselves.
- When compaction has folded earlier turns, the view carries the session's summary as a system
  note after the system message ("Summary of the earlier conversation:" and the summary), so that
  context reaches the model. The note is never stored, and adding it back stores nothing.
- What a turn's text cannot hold is kept in the session's data with the turn, for as long as the
  turn is in the session, failed or hidden, so every view, and a view after a restart, is rebuilt
  as the messages were: tool requests (ids, names, arguments), tool results (id, tool name), and a
  user message's name and parts (text, images with their detail level, audio, video and PDF files,
  each by URL or base64 data with its mime type). A part of any other type is refused when the
  message is added, not dropped.
- Base64 data over 64 KiB is kept as an attachment of the session
  (`WorkingMemorySessions.putAttachment`, content-addressed, linked to the turn it is kept for),
  not in the session's own document, so appending a turn does not rewrite it; attachments are
  deleted with the session (cleared, expired, erased, or ended with a task), and an author erasure
  deletes one once no turn the session holds links it. Until then an attachment of a turn
  compaction folded stays. Parts count toward the view's budget at their stored size, four characters a token as
  for text, which overstates what a vision model charges: a large image leaves the view early, and
  as part of the current exchange is counted as oversized.
- When an invocation fails, every turn it added on its thread is marked failed: its question, its
  answers and its tool rounds. Nothing is guessed: a turn added on a thread with no invocation on
  it (an application's own add, an asynchronous service's add, a streaming tool round on a
  callback thread, a service without the listener) belongs to no invocation and is never marked by
  another invocation's failure.
- Views are dropped when their session leaves working memory (deleted, expired or erased, through
  `WorkingMemorySessions.onSessionGone` on the #294 discard path), and at most 1,024
  conversations' views are kept, least recently used dropped (never one with a running
  invocation), so no message text outlives its session in the adapter. An application that adds
  back objects of a view read more than 1,024 conversations ago, outside any invocation, stores
  them as new turns.

### Migrating from `MemoryChatMemoryStore` to `MemoryChatMemory`

**Behaviour change: `clear()` no longer erases the conversation.** It removes nothing from working
memory. Called by the application, it hides the conversation from later views and from extraction
(the turns stay in working memory for erasure and audit; adding their message objects back shows
them again); called inside an invocation
by LangChain4j's clear-and-re-add, it hides what that invocation did not add back, at its outcome.
To erase a conversation, staged memories included, call `MemoryChatMemory.forget()`.

```java
// Before: LangChain4j's window over the store; a failed question stays in working memory.
var store = new MemoryChatMemoryStore(sessions, MemoryChatMemoryStore.defaultScopes("acme", "jordan"));
AiServices.builder(Assistant.class)
    .chatModel(model)
    .chatMemoryProvider(id -> MessageWindowChatMemory.builder().id(id).maxMessages(20).chatMemoryStore(store).build())
    .build();

// After: the conversation is working memory, and a failed question is marked failed.
var memory = MemoryChatMemoryProvider.builder()
    .sessions(sessions)
    .conversationScoped("acme", "jordan")
    .maxMessages(20)            // optional; the session's token budget always applies
    .build();
var capture = ConversationCaptureListener.builder().chatMemory(memory).build();
AiServices.builder(Assistant.class)
    .chatModel(model)
    .chatMemoryProvider(memory)
    .registerListeners(capture.listeners())
    .build();
```

The memory id resolves to the same session as before (`defaultScopes`), so an existing session is
read as it is. A binding to a tenant and subject never leaves them (#577): an id shaped
`tenant/subject/session` naming another tenant or subject is refused with an
`IllegalArgumentException`. A multi-tenant application whose memory ids it builds itself (never
from end users) passes `MemoryChatMemoryStore.trustedScopeIds(defaultTenant, defaultSubject)` to
`scopes(...)`; Spring AI's equivalent is `ConversationCaptureAdvisor.trustedConversationIds`. Windowing moves from LangChain4j to this library: `messages()` hands the model the
view described above, without evicting anything from working memory (compaction bounds the
transcript). An application that called `clear()` to erase a conversation calls
`MemoryChatMemory.forget()`. Do not register an unbound
capture listener on the same service: the memory already writes every turn.

### Keeping LangChain4j's own chat memory over the store

An application that keeps LangChain4j's own chat memory (its `MessageWindowChatMemory` windowing,
or a summarising memory of its own) takes the store from the provider, and registers the listener
built on that provider:

```java
var memory = MemoryChatMemoryProvider.builder().sessions(sessions).conversationScoped("acme", "jordan").build();
var store = memory.chatMemoryStore();
var capture = ConversationCaptureListener.builder().chatMemory(memory).build();
AiServices.builder(Assistant.class)
    .chatModel(model)
    .chatMemoryProvider(id -> MessageWindowChatMemory.builder().id(id).maxMessages(20).chatMemoryStore(store).build())
    .registerListeners(capture.listeners())
    .build();
```

LangChain4j's chat memory saves the user's message through the store on the invocation's thread
before the model is called (the same add the table above cites, followed by
`ChatMemoryStore.updateMessages`). Each save hands its new turns to the provider in the step that
stores them, under the session's lock (`WorkingMemorySessions.replaceMessages` with a
`beforeWrite` hook): a user message saved on an invocation's thread is that invocation's question,
the other turns it saves there are its own, and the listener marks them failed when the model call
fails, by identity, exactly as for `MemoryChatMemory`. Nothing is inferred from text; the store
pairing explored in #351 to #358 inferred ownership from text and was never released. The window
the store hands back leaves failed turns out, and a save keeps them in the transcript. What is not
covered below applies to the store too: a save off the invocation's thread (an asynchronous or
reactive service, or the store's `*Async` methods) belongs to no invocation.
`StoreFailedQuestionTest` drives this through a real `AiServices` proxy and
`MessageWindowChatMemory` on every line of the matrix.

Each save is applied as a change to the read its window was computed from. Every message object a
read through the store handed out is known by identity (held weakly, so nothing is kept alive), on
whichever thread the read and the save run: a window's messages from a read are those stored turns,
that read's turns the window leaves out were evicted by this save, and a message no read handed out
is a new turn. LangChain4j's `MessageWindowChatMemory` reads, adds and saves its whole window, so
invocations sharing one conversation save windows computed from stale reads, and its `addAsync`
(1.20.0+) reads and saves on the provider's executor, possibly on different pooled threads.
Applied as changes, those saves neither drop another invocation's turns nor bring one back as new,
and each new turn is attributed only to the invocation that added it (`StoreConcurrentSavesTest`,
400 invocations over 8 conversations on virtual threads and on a fixed pool, plus a deterministic
three-invocation interleaving; `StoreReadAcrossThreadsTest`, a save on a thread whose last read was
another call's, and `addAsync` on a round-robin pool). A window none of whose messages a read handed
out (computed from an empty read, or from no read) is never saved as a replacement, which would
delete turns other writers stored and the window was never computed from (#524, #539): it is
appended, or, when it carries everything stored and more, only the rest is appended
(`WorkingMemorySessions.extendWindow`). Turns are matched by position, never collapsed by words, so
two writers saving the same exchange keep both; the cost is a turn stored twice where a window of new
objects repeats stored turns without continuing them. A `MessageWindowChatMemory.set` with new
objects therefore adds to a conversation that holds turns. To replace a conversation and keep its
staged memories, call `MemoryChatMemoryStore.replaceMessages(memoryId, messages)` (#555,
`StoreReplaceMessagesTest`); it is an explicit replacement, so it also replaces turns other writers
stored since the caller's last read. Clearing first (`deleteMessages`) replaces it too, and discards
the session's staged memories (`StoreStaleEmptyReadTest`). A window whose messages come from more
than one read is saved as a change to all of them: the turns any of those reads handed out and the
window left out are evicted. A turn another writer stored after the newest of those reads stays; one
stored between two of them is evicted when a later read handed it out and the window left it out
(#555, `StoreMixedReadWindowTest`). Failed and hidden turns are never matched to a window's message,
so a question asked again
after a failure is a new turn.

A store built with its constructors has no provider. It persists the window where extraction and
promotion see it, with no failure semantics, and must not be paired with a capture listener on the
same session.

### What is not covered

- **Asynchronous and reactive AI services (1.23.0)**, until langchain4j/langchain4j#7047 or an equivalent lands. The question is added off the invocation's
  thread and LangChain4j names no invocation to a chat memory, so its failure is not marked.
  `ConversationCaptureListener.unmarkedFailures()` counts these;
  `MemoryChatMemoryProvider.unattributedQuestions()` counts every user message added with no
  invocation on its thread.
- **1.6.0, a service with another memory.** Its invocation stays on the thread until it ends, so a
  user message added to this memory on that thread outside any invocation in the meantime is taken
  for its question.
- **Below 1.23.0, a stream started with `ignoreErrors()`** reports no failure to any listener, so
  its question stays unmarked.
- **Streaming tool rounds** added on the model's callback thread belong to no invocation, so a
  failure later in that invocation does not mark them (its question is marked).
- **Concurrent invocations on one conversation with an output guardrail that removes a message.**
  LangChain4j removes the last assistant message of the view by position (`OutputGuardrailExecutor`
  1.17.2 `:121-132`, 1.23.0 `:229-240`), so when another invocation's answer landed after the
  rejected one, that answer is hidden instead (`MessageWindowChatMemory` removes it). On a synchronous
  invocation with the listener the rejected answer is marked failed and stays out of every view.

## Writer trust (#658)

Both adapters can record the trust the source writing a conversation earns against each turn they
store, as `Memory.append(Principal, ...)` does for the facade. What extraction stages from a turn
recorded below `REPORTED` stays held at that level when it is promoted, whoever promotes it. The
default everywhere is `REPORTED`, which records nothing.

| Adapter | Setting |
|---|---|
| Spring AI auto-configuration | `integrallis.memory.writer-trust`: `reported` or `untrusted`, read with surrounding spaces and in any case; anything else, a higher level included, stops startup when the properties bind and names the property. It sets the auto-configured capture advisor and the auto-configured `Memory`'s writer trust (`Memory.Builder.writerTrust`), so turns Spring AI Session captures, which reach memory through `Memory.append`, are held too, as is every other write through that bean. With Spring AI Session capture on and a `Memory` bean the application defines itself, `untrusted` stops startup: the property does not reach that bean, and its writer trust cannot be read. Remove the property or turn session capture off (`integrallis.memory.session.capture.enabled=false`) |
| `ConversationCaptureAdvisor` built by hand | `ConversationCaptureAdvisor.Builder.writerTrust(Trust)` |
| LangChain4j `MemoryChatMemory` and the provider's store | `MemoryChatMemoryProvider.Builder.writerTrust(Trust)` |
| LangChain4j `MemoryChatMemoryStore` without a provider | the five-argument constructor |
| LangChain4j `ConversationCaptureListener` | `ConversationCaptureListener.Builder.writerTrust(Trust)`; a listener built on a provider takes the provider's |

A turn's recorded trust is never dropped or raised by a later write, and is kept until the session
goes: one entry per held turn.

## Reproducing a cell

```bash
./gradlew :memory-spring-ai:test -PspringAiVersion=1.1.8 -PspringBootVersion=3.5.15
./gradlew :memory-langchain4j:test -Plangchain4jVersion=1.6.0
./gradlew :memory-spring-ai-session:test -PspringAiSessionVersion=2.1.0 -PspringBootSessionVersion=4.2.0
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

### Outcome persistence and ambiguous writes (#349)

An invocation's outcome does not release its turns until its failure marks and deferred clear
have been saved under the conversation's session lock. A failed outcome write leaves the turns
held; the provider retries it on the next sweep. An append that throws after reaching the store
keeps its ownership, because an exception may be an acknowledgement failure after a commit.
Marking an owned turn that never reached the store is harmless. A question added after the
invocation became stale is still claimed and indexed, so extraction cannot miss its hold.

The 2026-11-10 outcome-persistence checks pass on all three LangChain4j lines: 171 tests
(14 skipped) on 1.6.0, 180 (3 skipped) on 1.17.2, and 216 (none skipped) on 1.23.0. The
concurrent workload checks both one and two providers sharing sessions; it identifies the model
call by its invoking thread, and checks successful outcomes from calls that actually returned.

### Local session compaction (Spring AI 2.1)

`memory-spring-ai-session` offers a lazy, in-process `CompactionSummarizer` that uses Spring AI's
own `ChatModelSummarizer` prompt and failure behavior with a ModelJars runtime. Enable both
`integrallis.memory.session.enabled=true` and
`integrallis.memory.session.summarizer.enabled=true`, and set
`integrallis.memory.session.summarizer.model=modeljars:GROUP:ARTIFACT:VERSION` to the selected
marker coordinate. Add that marker artifact to the application runtime classpath; the coordinate
selects a registered marker, it does not download a missing Maven dependency. No model is selected
automatically yet: dialogue-faithfulness qualification
is still tracked by #447. Catalog RAG qualification alone is not dialogue-summary qualification.

The optional `integrallis.memory.session.summarizer.max-tokens` is 512 by default, accepts 1–4096,
and limits generated tokens. It is not an input-context or heap bound. The model's context is
bounded separately, to 8192 tokens (`LocalSessionSummarizer.DEFAULT_MAX_CONTEXT_LENGTH`), and that
bound goes with the summarizer's own load (models#392), so the application's other local models
keep theirs. For a different bound, define the bean yourself with
`LocalSessionSummarizer.builder(model).maxContextLength(n).build()`; the auto-configuration
then backs off. Weights resolve on the first summary, never merely
because the bean was created. Closing the application closes the owned runtime; there is no
hosted fallback. A failed or blank completion leaves the active session view unchanged.

An application-defined `CompactionSummarizer` takes precedence. Either session opt-out or
`integrallis.memory.session.summarizer.enabled=false` disables this bean. Inject the summarizer
where the application builds its `WindowCompactionStrategy`, for example with
`WindowCompactionStrategy.builder().lastTurns(4).summarizer(summarizer).build()`.
Auto-configuration supplies the bean; it does not change the application's compaction trigger.

Generated summary messages carry `memory.summary.model` and `memory.summary.route`. When Spring
AI appends a complete compaction batch to `MemorySessionRepository`, the corresponding compaction
boundary retains these labels too, including after restart. Only matching synthetic summary events
in that batch contribute labels; mixed producers do not become a single-model claim. These labels
are descriptive metadata, not verified authorship, access grants, trust, or proof of faithfulness.

A separate live adapter check runs with
`./gradlew :memory-spring-ai-session:test --tests '*LocalSessionSummarizerLiveTest' -PsessionSummary.live=true`.
It requires the pinned Qwen3 0.6B Q4_0 weights already cached, verifies their SHA-256, and exercises
actual framework compaction with the public local summarizer. The ordinary suite skips this test.
This synthetic fixture checks runtime wiring and producer metadata, not dialogue faithfulness or
model selection.
