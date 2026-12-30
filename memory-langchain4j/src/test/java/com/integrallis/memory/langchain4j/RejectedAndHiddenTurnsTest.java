/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.langchain4j;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.observability.api.event.AiServiceErrorEvent;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.observability.api.listener.AiServiceListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * #349, round-4 review of #364: a rejected answer is hidden, and withdrawn from extraction, the
 * moment its guardrail rejects it (X1, O1b); a streaming guardrail's removal is its invocation's
 * (S1); an attachment survives the expiry its append triggers (E1); every turn has an id of its
 * own, and marks follow it (T1, T2); an invocation with no outcome never captures a later call on
 * its thread (O1); a copying wrapper on add is reported (G1a). Each case is one of the review's
 * probes.
 */
class RejectedAndHiddenTurnsTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final String ID = "acme/jordan/s1";
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** One second per read; jumps forward on request. */
  private static final class Ticking extends Clock {
    private final AtomicLong seconds = new AtomicLong();

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return T0.plusSeconds(seconds.incrementAndGet());
    }

    void jump(Duration by) {
      seconds.addAndGet(by.toSeconds());
    }
  }

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private final Ticking clock = new Ticking();
  private final MemoryStore engine = newEngine();
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
  private final List<String> warnings = new CopyOnWriteArrayList<>();
  private final Handler recorder =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            warnings.add(record.getMessage());
          }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };
  private final Logger providerLog = Logger.getLogger(MemoryChatMemoryProvider.class.getName());

  private static MemoryStore newEngine() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(8),
        new Bm25TextIndex(),
        RetrievalSettings.defaults());
  }

  @BeforeEach
  void recordWarnings() {
    providerLog.addHandler(recorder);
  }

  @AfterEach
  void tearDown() {
    providerLog.removeHandler(recorder);
    engine.close();
  }

  private MemoryChatMemoryProvider provider(int maxMessages) {
    var builder =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(Runnable::run);
    if (maxMessages > 0) {
      builder.maxMessages(maxMessages);
    }
    return builder.build();
  }

  private ConversationCaptureListener capture(MemoryChatMemoryProvider on) {
    return ConversationCaptureListener.builder()
        .chatMemory(on)
        .clock(clock)
        .executor(Runnable::run)
        .build();
  }

  private List<String> lines() {
    return Lines.of(sessions, SESSION, clock.instant());
  }

  private List<String> extract(WorkingMemorySessions on) {
    var offered = new ArrayList<String>();
    on.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.content()));
          return messages.stream()
              .map(m -> ExtractedMemory.semantic("fact " + m.content()))
              .toList();
        },
        clock.instant());
    return offered;
  }

  private List<String> extract() {
    return extract(sessions);
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  interface Streamer {
    TokenStream chat(
        @MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  private static final class Scripted implements ChatModel {
    final Deque<Function<ChatRequest, ChatResponse>> steps = new ArrayDeque<>();
    final List<ChatRequest> requests = new CopyOnWriteArrayList<>();

    Scripted answer(String text) {
      return then(request -> ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
    }

    Scripted then(Function<ChatRequest, ChatResponse> step) {
      steps.add(step);
      return this;
    }

    @Override
    public ChatResponse doChat(ChatRequest request) {
      requests.add(request);
      return steps.remove().apply(request);
    }
  }

  /** Asks again, politely, when an answer is rejected. */
  public static final class Reprompt implements OutputGuardrail {
    @Override
    public OutputGuardrailResult validate(AiMessage message) {
      if (message.text() != null && message.text().contains("BAD")) {
        return reprompt("bad", "Try again, politely.");
      }
      return success();
    }
  }

  /** Removes the answer it rejects, as LangChain4j 1.17.0+ can. */
  public static final class RemoveBad implements OutputGuardrail {
    @Override
    public OutputGuardrailResult validate(AiMessage message) {
      if (message.text() != null && message.text().contains("BAD")) {
        try {
          return (OutputGuardrailResult)
              OutputGuardrail.class
                  .getMethod("fatalWithMessageRemoval", String.class)
                  .invoke(this, "bad");
        } catch (ReflectiveOperationException e) {
          throw new IllegalStateException(e);
        }
      }
      return success();
    }
  }

  private static boolean removalSupported() {
    try {
      OutputGuardrail.class.getMethod("fatalWithMessageRemoval", String.class);
      return true;
    } catch (NoSuchMethodException absent) {
      return false;
    }
  }

  private static void swallowing(Runnable call) {
    try {
      call.run();
    } catch (RuntimeException expected) {
      // The outcome under test is what working memory holds.
    }
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private List<String> longTerm(MemoryStore on) {
    return on.records(SESSION.segment()).stream().map(MemoryRecord::content).toList();
  }

  // --- 1. A rejected answer is withdrawn when it is rejected (X1, O1b) -----------------

  /**
   * X1a: an extraction pass runs while the reprompt's model call is in flight. None of the running
   * invocation's turns is offered (round 5); after the outcome the question is, the rejected answer
   * never; nothing staged or promoted carries it.
   */
  @Test
  void aRejectedAnswerIsNotOfferedToAnExtractionDuringTheReprompt() {
    var memory = provider(0);
    var offeredDuring = new ArrayList<String>();
    var model =
        new Scripted()
            .answer("BAD: you live in Madrid")
            .then(
                request -> {
                  offeredDuring.addAll(extract());
                  return ChatResponse.builder()
                      .aiMessage(AiMessage.from("A polite answer."))
                      .build();
                });
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .outputGuardrails(new Reprompt())
            .registerListeners(capture(memory).listeners())
            .build();

    assistant.chat(ID, "Where do I live?");

    assertThat(offeredDuring).isEmpty();
    assertThat(lines())
        .containsExactly("USER Where do I live?", "ASSISTANT [hidden] BAD: you live in Madrid");
    assertThat(extract()).containsExactly("Where do I live?");
    sessions.promote(
        SESSION,
        EMBEDDER,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        clock.instant(),
        true,
        com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"),
        java.util.Map.of());
    assertThat(longTerm(engine)).noneMatch(text -> text.contains("Madrid"));
  }

  /**
   * W1 and X1a, the other order: an extraction pass runs between the answer's add and its rejection
   * (LangChain4j stores an answer before its output guardrails judge it). It is offered none of the
   * invocation's turns, so nothing from the answer is staged; after the outcome the question is
   * offered, the answer never. (What an unattributed path stages from a turn hidden later is
   * discarded as a failed turn's is; the core tests cover that.)
   */
  @Test
  void whatWasStagedFromAnAnswerBeforeItWasRejectedIsDiscarded() {
    var memory = provider(0);
    var model = new Scripted().answer("BAD: you live in Madrid").answer("A polite answer.");
    OutputGuardrail extractingFirst =
        new OutputGuardrail() {
          @Override
          public OutputGuardrailResult validate(AiMessage message) {
            if (message.text().contains("BAD")) {
              extract(); // a pass between the answer's add and its rejection
              return reprompt("bad", "Try again, politely.");
            }
            return success();
          }
        };
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .outputGuardrails(extractingFirst)
            .registerListeners(capture(memory).listeners())
            .build();

    assistant.chat(ID, "Where do I live?");

    var staged = sessions.get(SESSION, clock.instant()).orElseThrow().staged();
    assertThat(staged).extracting(MemoryRecord::content).noneMatch(text -> text.contains("Madrid"));
    assertThat(extract()).containsExactly("Where do I live?");
  }

  /**
   * X1b: a background extraction every {@code period} ms while invocations with a 20 ms model call
   * each run, the schedule's phase random: no run stages the rejected answer, none promotes it.
   */
  @ParameterizedTest
  @CsvSource({"200, 5", "30, 200"})
  void aRejectedAnswerIsNeverStagedByARacingExtraction(int runs, long period) throws Exception {
    var staged = 0;
    var promoted = 0;
    for (var run = 0; run < runs; run++) {
      var raceEngine = newEngine();
      var race = new WorkingMemorySessions(new InMemoryDocumentStore(), raceEngine);
      var memory =
          MemoryChatMemoryProvider.builder()
              .sessions(race)
              .conversationScoped("acme", "jordan")
              .build();
      var listener =
          ConversationCaptureListener.builder().chatMemory(memory).executor(Runnable::run).build();
      var model =
          new Scripted()
              .then(
                  request -> {
                    sleep(20);
                    return ChatResponse.builder()
                        .aiMessage(AiMessage.from("BAD: you live in Madrid"))
                        .build();
                  })
              .then(
                  request -> {
                    sleep(20);
                    return ChatResponse.builder()
                        .aiMessage(AiMessage.from("A polite answer."))
                        .build();
                  });
      var assistant =
          AiServices.builder(Assistant.class)
              .chatModel(model)
              .chatMemoryProvider(memory)
              .outputGuardrails(new Reprompt())
              .registerListeners(listener.listeners())
              .build();
      var stop = new AtomicBoolean();
      var phase = ThreadLocalRandom.current().nextLong(period);
      var extractor =
          Thread.ofPlatform()
              .start(
                  () -> {
                    sleep(phase);
                    while (!stop.get()) {
                      race.extractAndStage(
                          SESSION,
                          (messages, now) ->
                              messages.stream()
                                  .map(m -> ExtractedMemory.semantic("fact " + m.content()))
                                  .toList(),
                          Instant.now());
                      sleep(period);
                    }
                  });
      swallowing(() -> assistant.chat(ID, "Where do I live?"));
      stop.set(true);
      extractor.join();
      var kept =
          race.get(SESSION, Instant.now()).map(WorkingMemory::staged).orElse(List.of()).stream()
              .map(MemoryRecord::content)
              .toList();
      if (kept.stream().anyMatch(text -> text.contains("Madrid"))) {
        staged++;
      }
      race.promote(
          SESSION,
          EMBEDDER,
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          Instant.now(),
          true,
          com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
          com.integrallis.memory.api.provenance.Trust.REPORTED,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"),
          java.util.Map.of());
      if (longTerm(raceEngine).stream().anyMatch(text -> text.contains("Madrid"))) {
        promoted++;
      }
      raceEngine.close();
    }

    System.out.println(
        "X1b period=" + period + "ms runs=" + runs + " staged=" + staged + " promoted=" + promoted);
    assertThat(staged).isZero();
    assertThat(promoted).isZero();
  }

  /**
   * O1b: a process that stops between the guardrail's rejection and the invocation's outcome (a
   * fresh provider over the same store, read at the error event) never shows or offers the answer.
   */
  @Test
  void aRestartBeforeTheOutcomeNeverSeesTheRejectedAnswer() {
    Assumptions.assumeTrue(removalSupported(), "output guardrails remove messages from 1.17.0");
    var memory = provider(0);
    var chat = memory.get(ID);
    chat.add(UserMessage.from("q0"));
    chat.add(AiMessage.from("a0"));
    var restartSaw = new AtomicReference<List<String>>();
    var restartOffered = new AtomicReference<List<String>>();
    AiServiceErrorListener restart =
        new AiServiceErrorListener() {
          @Override
          public void onEvent(AiServiceErrorEvent event) {
            var fresh =
                MemoryChatMemoryProvider.builder()
                    .sessions(sessions)
                    .conversationScoped("acme", "jordan")
                    .clock(clock)
                    .build();
            restartSaw.set(fresh.get(ID).messages().stream().map(ChatMessages::textOf).toList());
            restartOffered.set(extract());
          }
        };
    var listeners = new ArrayList<AiServiceListener<?>>();
    listeners.add(restart); // before the capture listener handles the outcome
    listeners.addAll(capture(memory).listeners());
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("BAD answer"))
            .chatMemoryProvider(memory)
            .outputGuardrails(new RemoveBad())
            .registerListeners(listeners)
            .build();

    swallowing(() -> assistant.chat(ID, "question A"));

    assertThat(restartSaw.get()).doesNotContain("BAD answer");
    assertThat(restartOffered.get()).doesNotContain("BAD answer");
  }

  // --- 2. A streaming guardrail's removal is its invocation's (S1) ----------------------

  /**
   * S1: a streaming invocation's output guardrail removes the rejected answer on the model's
   * callback thread. That clear is the invocation's (it is put on the thread at its guardrail
   * event): no turn outside its view is hidden, and extraction is still offered them.
   */
  @Test
  void aStreamingGuardrailsRemovalHidesOnlyTheRejectedAnswer() throws Exception {
    Assumptions.assumeTrue(removalSupported(), "output guardrails remove messages from 1.17.0");
    var memory = provider(6);
    var chat = memory.get(ID);
    for (var i = 0; i < 6; i++) {
      chat.add(UserMessage.from("h" + i));
      chat.add(AiMessage.from("r" + i));
    }
    var done = new CountDownLatch(1);
    StreamingChatModel bad =
        new StreamingChatModel() {
          @Override
          public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            Thread.ofPlatform()
                .name("http-callback")
                .start(
                    () -> {
                      handler.onPartialResponse("BAD");
                      handler.onCompleteResponse(
                          ChatResponse.builder()
                              .aiMessage(AiMessage.from("BAD streamed answer"))
                              .build());
                    });
          }
        };
    var streamer =
        AiServices.builder(Streamer.class)
            .streamingChatModel(bad)
            .chatMemoryProvider(memory)
            .outputGuardrails(new RemoveBad())
            .registerListeners(capture(memory).listeners())
            .build();

    streamer
        .chat(ID, "streamed question")
        .onPartialResponse(token -> {})
        .onCompleteResponse(response -> done.countDown())
        .onError(error -> done.countDown())
        .start();
    // Which callback the stream ends with differs by line; what memory holds is under test.
    done.await(5, TimeUnit.SECONDS);
    sleep(200);

    var after = lines();
    assertThat(after.subList(0, 12)).noneMatch(line -> line.contains("[hidden]"));
    assertThat(after).contains("ASSISTANT [hidden] BAD streamed answer");
    assertThat(extract()).contains("h0", "r0", "h5", "r5").doesNotContain("BAD streamed answer");
  }

  // --- 3. An attachment survives the expiry its append triggers (E1) --------------------

  /**
   * E1: a user comes back after the session's TTL and sends an image (the same one, or a new one):
   * the append expires the old session first, then writes the attachment with the turn, and the
   * next read and the next AI Service call work.
   */
  @ParameterizedTest
  @CsvSource({"same", "new"})
  void anImageSentAfterTheSessionExpiredIsKept(String which) {
    var random = new java.util.Random(7);
    var alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    var data = new StringBuilder();
    for (var i = 0; i < 100_000; i++) {
      data.append(alphabet.charAt(random.nextInt(64)));
    }
    var base64 = data.toString();
    var memory = provider(0);
    var chat = memory.get(ID);
    chat.add(
        UserMessage.from(
            TextContent.from("what is this?"), ImageContent.from(base64, "image/png")));
    chat.add(AiMessage.from("a cat"));
    clock.jump(Duration.ofHours(2));
    var second = which.equals("new") ? base64.substring(1) + "A" : base64;

    chat.add(
        UserMessage.from(TextContent.from("and this?"), ImageContent.from(second, "image/png")));

    var view = chat.messages();
    var image = (ImageContent) ((UserMessage) view.getFirst()).contents().get(1);
    assertThat(image.image().base64Data()).isEqualTo(second);
    var next =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("ok"))
            .chatMemoryProvider(memory)
            .build();
    assertThat(next.chat(ID, "next")).isEqualTo("ok");
  }

  // --- 4. Every turn has an id of its own (T1, T2) ---------------------------------------

  /**
   * T1a: two turns sharing a time (appended through the server's path with one timestamp). Taking
   * one out of the view hides that one only, in either order.
   */
  @Test
  void turnsSharingATimeAreHiddenOneByOne() {
    var chat = (MemoryChatMemory) provider(0).get(ID);
    var at = clock.instant();
    sessions.append(
        SESSION,
        MemoryMessage.of(MemoryMessage.Role.USER, "imported question", at),
        at,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.append(
        SESSION,
        MemoryMessage.of(MemoryMessage.Role.ASSISTANT, "imported answer", at),
        at,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    chat.add(UserMessage.from("q2"));
    chat.add(AiMessage.from("a2"));
    var view = new ArrayList<>(chat.messages());
    view.remove(1);

    chat.set(view);

    assertThat(lines())
        .containsExactly(
            "USER imported question",
            "ASSISTANT [hidden] imported answer",
            "USER q2",
            "ASSISTANT a2");
    var again = new ArrayList<>(chat.messages());
    again.removeFirst();
    chat.set(again);
    assertThat(lines())
        .containsExactly(
            "USER [hidden] imported question",
            "ASSISTANT [hidden] imported answer",
            "USER q2",
            "ASSISTANT a2");
  }

  /**
   * T1b: a listener-written exchange (a service without this chat memory on the same memory id)
   * shares one time for its question and answer; taking the answer out hides the answer only.
   */
  @Test
  void aListenerWrittenExchangeSharingATimeIsHiddenOneByOne() {
    var memory = provider(0);
    var listener = capture(memory);
    var chat = (MemoryChatMemory) memory.get(ID);
    chat.add(UserMessage.from("q0"));
    chat.add(AiMessage.from("a0"));
    var plain =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("classifier says: travel"))
            .chatMemoryProvider(
                id -> dev.langchain4j.memory.chat.MessageWindowChatMemory.withMaxMessages(10))
            .registerListeners(listener.listeners())
            .build();
    plain.chat(ID, "classify my last request");
    var view = new ArrayList<>(chat.messages());
    view.removeIf(m -> m instanceof AiMessage ai && "classifier says: travel".equals(ai.text()));

    chat.set(view);

    assertThat(lines())
        .containsExactly(
            "USER q0",
            "ASSISTANT a0",
            "USER classify my last request",
            "ASSISTANT [hidden] classifier says: travel");
  }

  /**
   * T1c: chat-memory adds racing server-path appends stamped before the lock; the server path also
   * writes each exchange's two turns with one timestamp, so turns certainly share a time (asserted
   * first). Their ids never do, and hiding every chat-memory turn hides no server turn.
   */
  @Test
  void racingWritersNeverShareATurnId() throws Exception {
    var memory =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .executor(Runnable::run)
            .build();
    var chat = memory.get(ID);
    var n = 2000;
    var go = new CountDownLatch(1);
    var a =
        Thread.ofPlatform()
            .start(
                () -> {
                  awaitQuietly(go);
                  for (var i = 0; i < n; i++) {
                    chat.add(UserMessage.from("lc4j " + i));
                  }
                });
    var b =
        Thread.ofPlatform()
            .start(
                () -> {
                  awaitQuietly(go);
                  var at = Instant.now();
                  for (var i = 0; i < n; i++) {
                    if (i % 2 == 0) {
                      at = Instant.now(); // the exchange's second turn reuses its first's time
                    }
                    sessions.append(
                        SESSION,
                        MemoryMessage.of(MemoryMessage.Role.USER, "server " + i, at),
                        at,
                        com.integrallis.memory.api.provenance.Trust.REPORTED);
                  }
                });
    go.countDown();
    a.join();
    b.join();
    // Chat-memory turns and server turns at one time, by construction: the server path writes a
    // turn with each of the first 200 chat-memory turns' times, as a restore or a client-supplied
    // occurredAt does.
    var chatTurns =
        sessions.get(SESSION, Instant.now()).orElseThrow().messages().stream()
            .filter(m -> m.content().startsWith("lc4j"))
            .limit(200)
            .toList();
    for (var turn : chatTurns) {
      sessions.append(
          SESSION,
          MemoryMessage.of(
              MemoryMessage.Role.USER, "server at " + turn.content(), turn.createdAt()),
          Instant.now(),
          com.integrallis.memory.api.provenance.Trust.REPORTED);
    }
    var stored = sessions.get(SESSION, Instant.now()).orElseThrow();
    var chatTimes = new java.util.HashSet<Instant>();
    stored.messages().stream()
        .filter(m -> m.content().startsWith("lc4j"))
        .forEach(m -> chatTimes.add(m.createdAt()));
    var crossPairs =
        stored.messages().stream()
            .filter(m -> m.content().startsWith("server") && chatTimes.contains(m.createdAt()))
            .count();
    var ids = new HashMap<String, Integer>();
    stored.messages().forEach(m -> ids.merge(m.id(), 1, Integer::sum));
    var times = new HashMap<Instant, Integer>();
    stored.messages().forEach(m -> times.merge(m.createdAt(), 1, Integer::sum));

    sessions.hideTurns(
        SESSION,
        stored.messages().stream().filter(m -> m.content().startsWith("lc4j")).toList(),
        false,
        Instant.now());

    var after = sessions.get(SESSION, Instant.now()).orElseThrow();
    var interfered =
        after.messages().stream()
            .filter(m -> m.content().startsWith("server") && after.isHidden(m))
            .count();
    System.out.println(
        "T1c turns="
            + stored.messages().size()
            + " sharingATime="
            + times.values().stream().filter(c -> c > 1).mapToInt(Integer::intValue).sum()
            + " chatServerPairs="
            + crossPairs
            + " sharingAnId="
            + ids.values().stream().filter(c -> c > 1).count()
            + " serverTurnsHidden="
            + interfered);
    assertThat(stored.messages()).hasSize(2 * n + 200);
    assertThat(times.values().stream().filter(c -> c > 1).mapToInt(Integer::intValue).sum())
        .isGreaterThanOrEqualTo(n);
    // A chat-memory turn and a server turn share a time at least 200 times.
    assertThat(crossPairs).isGreaterThanOrEqualTo(200);
    assertThat(ids.values()).allMatch(count -> count == 1);
    assertThat(interfered).isZero();
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * T2: a hidden turn's mark goes with it when compaction folds it, so a turn later written with
   * the same time (a restore through the server's path) is not hidden on arrival.
   */
  @Test
  void aMarkGoesWithItsTurnWhenCompactionFoldsIt() {
    var chat = (MemoryChatMemory) provider(0).get(ID);
    chat.add(UserMessage.from("q0"));
    chat.add(AiMessage.from("a0 rejected"));
    for (var i = 1; i <= 2; i++) {
      chat.add(UserMessage.from("q" + i));
      chat.add(AiMessage.from("a" + i));
    }
    var view = new ArrayList<>(chat.messages());
    view.remove(1);
    chat.set(view);
    var hiddenTurn = sessions.get(SESSION, clock.instant()).orElseThrow().messages().get(1);
    extract();
    sessions.update(SESSION, clock.instant(), m -> m.withMaxTokens(1));
    assertThat(sessions.compact(SESSION, (texts, instruction) -> "summary", 2, clock.instant()))
        .isPositive();

    var compacted = sessions.get(SESSION, clock.instant()).orElseThrow();
    assertThat(compacted.data()).doesNotContainKey(WorkingMemory.hiddenKey(hiddenTurn));
    sessions.append(
        SESSION,
        MemoryMessage.of(MemoryMessage.Role.USER, "restored turn", hiddenTurn.createdAt()),
        clock.instant(),
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    assertThat(lines()).contains("USER restored turn");
    assertThat(extract()).contains("restored turn");
  }

  // --- 5. An invocation with no outcome never captures a later call (O1) ----------------

  /**
   * O1: a streaming call started with {@code ignoreErrors()} whose stream fails reports no outcome
   * below LangChain4j 1.23.0. Its invocation leaves the caller's thread once its request is built,
   * so the application's own {@code clear()} there later is a direct clear, seen by every thread.
   */
  @Test
  void anInvocationWithNoOutcomeNeverSwallowsALaterClear() throws Exception {
    var memory = provider(0);
    var chat = memory.get(ID);
    chat.add(UserMessage.from("q0"));
    chat.add(AiMessage.from("a0"));
    var failed = new CountDownLatch(1);
    StreamingChatModel dying =
        new StreamingChatModel() {
          @Override
          public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            Thread.ofPlatform()
                .start(
                    () -> {
                      handler.onError(new RuntimeException("connection reset"));
                      failed.countDown();
                    });
          }
        };
    var streamer =
        AiServices.builder(Streamer.class)
            .streamingChatModel(dying)
            .chatMemoryProvider(memory)
            .registerListeners(capture(memory).listeners())
            .build();

    streamer
        .chat(ID, "streamed question")
        .onPartialResponse(token -> {})
        .onCompleteResponse(response -> {})
        .ignoreErrors()
        .start();
    assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();
    sleep(200);
    assertThat(memory.turns().onThisThread()).isEmpty();

    chat.messages();
    chat.clear();

    var otherThread = new ArrayList<List<ChatMessage>>();
    Thread.ofPlatform().start(() -> otherThread.add(chat.messages())).join();
    assertThat(chat.messages()).isEmpty();
    assertThat(otherThread.getFirst()).isEmpty();
    assertThat(lines()).allMatch(line -> line.contains("[hidden]"));
  }

  // --- 6. A copying wrapper on add is reported (G1a) ------------------------------------

  /**
   * G1a: a wrapper that copies the answer on its way into the memory defeats hiding it when it is
   * rejected (the turn cannot be named); it is counted and reported once, not silent.
   */
  @Test
  void aWrapperThatCopiesOnAddIsReported() {
    var memory = provider(0);
    ChatMemoryProvider copyingOnAdd =
        id -> {
          var inner = memory.get(id);
          return new ChatMemory() {
            @Override
            public Object id() {
              return inner.id();
            }

            @Override
            public void add(ChatMessage message) {
              inner.add(
                  message instanceof AiMessage ai && !ai.hasToolExecutionRequests()
                      ? AiMessage.from(ai.text())
                      : message);
            }

            @Override
            public List<ChatMessage> messages() {
              return inner.messages();
            }

            @Override
            public void clear() {
              inner.clear();
            }
          };
        };
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("BAD one").answer("A polite answer."))
            .chatMemoryProvider(copyingOnAdd)
            .outputGuardrails(new Reprompt())
            .registerListeners(capture(memory).listeners())
            .build();

    assistant.chat(ID, "Hello there.");

    assertThat(memory.copiedMessages()).isPositive();
    assertThat(warnings).filteredOn(w -> w.contains("copies messages")).hasSize(1);
    assertThat(warnings)
        .filteredOn(w -> w.contains("copies messages"))
        .allMatch(w -> w.contains("rejected answer"));
  }

  // --- Round 5: staleness from last activity, tombstones, the extraction gate, ids --------

  /** Every tracked invocation silent for {@code by} longer: the staleness clock moved forward. */
  private static void age(MemoryChatMemoryProvider memory, Duration by) {
    var offset = by.toNanos();
    memory.turns().ticker(() -> System.nanoTime() + offset);
  }

  /** Another conversation's invocation starts on another thread: the staleness sweep runs. */
  private void anotherInvocationStarts(
      MemoryChatMemoryProvider memory, ConversationCaptureListener listener) {
    var other =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("other ok"))
            .chatMemoryProvider(memory)
            .registerListeners(listener.listeners())
            .build();
    try {
      Thread.ofPlatform().start(() -> other.chat("acme/jordan/other", "hi")).join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * ST1: an invocation silent past the staleness bound (a slow model call) is settled as stale
   * while it runs; its guardrail then rejects the answer. The tombstone keeps its identity: the
   * answer is hidden and never extracted, as without staleness.
   */
  @ParameterizedTest
  @CsvSource({"false", "true"})
  void aStaleInvocationsRejectedAnswerIsStillHidden(boolean stale) {
    var memory = provider(0);
    var listener = capture(memory);
    var model =
        new Scripted()
            .then(
                request -> {
                  if (stale) {
                    age(memory, Duration.ofMinutes(31));
                    anotherInvocationStarts(memory, listener);
                  }
                  return ChatResponse.builder()
                      .aiMessage(AiMessage.from("BAD: you live in Madrid"))
                      .build();
                })
            .answer("A polite answer.");
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .outputGuardrails(new Reprompt())
            .registerListeners(listener.listeners())
            .build();

    assistant.chat(ID, "Where do I live?");

    assertThat(memory.staleInvocations()).isEqualTo(stale ? 1 : 0);
    assertThat(lines())
        .containsExactly("USER Where do I live?", "ASSISTANT [hidden] BAD: you live in Madrid");
    assertThat(extract()).containsExactly("Where do I live?");
  }

  /**
   * ST2: the same with LangChain4j's removal and a message window: the stale invocation's own clear
   * is still its own (never a clear of the whole conversation), so only its answer is hidden.
   */
  @ParameterizedTest
  @CsvSource({"false", "true"})
  void aStaleInvocationsClearIsStillItsOwn(boolean stale) {
    Assumptions.assumeTrue(removalSupported(), "output guardrails remove messages from 1.17.0");
    var memory = provider(4);
    var listener = capture(memory);
    var chat = memory.get(ID);
    for (var i = 0; i < 4; i++) {
      chat.add(UserMessage.from("h" + i));
      chat.add(AiMessage.from("r" + i));
    }
    var model =
        new Scripted()
            .then(
                request -> {
                  if (stale) {
                    age(memory, Duration.ofMinutes(31));
                    anotherInvocationStarts(memory, listener);
                  }
                  return ChatResponse.builder().aiMessage(AiMessage.from("BAD answer")).build();
                });
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .outputGuardrails(new RemoveBad())
            .registerListeners(listener.listeners())
            .build();

    swallowing(() -> assistant.chat(ID, "question A"));

    assertThat(memory.staleInvocations()).isEqualTo(stale ? 1 : 0);
    var after = lines();
    assertThat(after.subList(0, 8)).noneMatch(line -> line.contains("["));
    assertThat(after.subList(8, after.size()))
        .containsExactly("USER [failed] question A", "ASSISTANT [failed] [hidden] BAD answer");
  }

  /** ST3: a stale invocation whose model call then fails still has its question marked failed. */
  @ParameterizedTest
  @CsvSource({"false", "true"})
  void aStaleInvocationsFailureIsStillMarked(boolean stale) {
    var memory = provider(0);
    var listener = capture(memory);
    var model =
        new Scripted()
            .then(
                request -> {
                  if (stale) {
                    age(memory, Duration.ofMinutes(31));
                    anotherInvocationStarts(memory, listener);
                  }
                  throw new IllegalStateException("model timed out");
                });
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .registerListeners(listener.listeners())
            .build();

    swallowing(() -> assistant.chat(ID, "a long question"));

    assertThat(memory.staleInvocations()).isEqualTo(stale ? 1 : 0);
    assertThat(lines()).containsExactly("USER [failed] a long question");
  }

  /**
   * W1: LangChain4j stores an answer before its output guardrails judge it; a slow guardrail (a
   * model as judge) leaves a window in which a background extraction and promotion run. The
   * invocation's turns are not offered before its outcome, so nothing is admitted then; the
   * question is offered after it, the rejected answer never.
   */
  @Test
  void nothingIsPromotedWhileAGuardrailJudges() {
    var memory = provider(0);
    var during = new ArrayList<String>();
    var admitted = new AtomicLong(-1);
    OutputGuardrail slowJudge =
        new OutputGuardrail() {
          @Override
          public OutputGuardrailResult validate(AiMessage message) {
            if (admitted.get() < 0) {
              during.addAll(extract());
              admitted.set(
                  sessions
                      .promote(
                          SESSION,
                          EMBEDDER,
                          AdmissionSettings.defaults(),
                          MemoryGovernor.none(),
                          clock.instant(),
                          true,
                          com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
                          com.integrallis.memory.api.provenance.Trust.REPORTED,
                          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                              "test: writes the engine directly"),
                          java.util.Map.of())
                      .admitted());
            }
            return message.text().contains("BAD") ? reprompt("bad", "Try again.") : success();
          }
        };
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(new Scripted().answer("BAD: you live in Madrid").answer("A polite answer."))
            .chatMemoryProvider(memory)
            .outputGuardrails(slowJudge)
            .registerListeners(capture(memory).listeners())
            .build();

    assistant.chat(ID, "Where do I live?");

    assertThat(during).isEmpty();
    assertThat(admitted.get()).isZero();
    assertThat(longTerm(engine)).isEmpty();
    assertThat(extract()).containsExactly("Where do I live?");
  }

  /**
   * The asynchronous chat-memory methods carry the calling thread's invocation to the executor
   * ({@code runAs}): a question added through {@code addAsync} from within an invocation is its
   * own.
   */
  @Test
  void theAsynchronousMethodsCarryTheCallersInvocation() throws Exception {
    var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      var memory =
          MemoryChatMemoryProvider.builder()
              .sessions(sessions)
              .conversationScoped("acme", "jordan")
              .clock(clock)
              .executor(executor)
              .build();
      var id = java.util.UUID.randomUUID();
      memory.turns().started(SESSION, id, "asked", true);
      var chat = (MemoryChatMemory) memory.get(ID);

      chat.addAsync(List.of(UserMessage.from("asked"))).get(5, TimeUnit.SECONDS);
      var view = chat.messagesAsync().get(5, TimeUnit.SECONDS);

      assertThat(view).extracting(ChatMessages::textOf).containsExactly("asked");
      assertThat(memory.unattributedQuestions()).isZero();
      assertThat(memory.turns().settle(id).claimed()).isTrue();
    } finally {
      executor.shutdownNow();
    }
  }

  /** Compaction removes what the adapter kept for a folded turn (its tool call, its parts). */
  @Test
  void compactionRemovesWhatWasKeptForAFoldedTurn() {
    var chat = provider(0).get(ID);
    chat.add(
        UserMessage.from(
            TextContent.from("what is this?"),
            ImageContent.from(
                dev.langchain4j.data.image.Image.builder()
                    .url(java.net.URI.create("https://example.com/cat.png"))
                    .build())));
    chat.add(
        AiMessage.from(
            dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                .id("call-1")
                .name("lookup")
                .arguments("{\"query\":\"cat\"}")
                .build()));
    chat.add(
        dev.langchain4j.data.message.ToolExecutionResultMessage.from("call-1", "lookup", "cat"));
    for (var i = 0; i < 3; i++) {
      chat.add(UserMessage.from("q" + i));
      chat.add(AiMessage.from("a" + i));
    }
    var before = sessions.get(SESSION, clock.instant()).orElseThrow();
    var folded = before.messages().subList(0, 3);
    assertThat(before.data())
        .containsKeys(ContentParts.keyOf(folded.get(0)), ToolCalls.keyOf(folded.get(1)));
    extract();
    sessions.update(SESSION, clock.instant(), m -> m.withMaxTokens(1));

    assertThat(sessions.compact(SESSION, (texts, instruction) -> "summary", 2, clock.instant()))
        .isGreaterThanOrEqualTo(3);

    var after = sessions.get(SESSION, clock.instant()).orElseThrow().data();
    for (var turn : folded) {
      assertThat(after)
          .doesNotContainKeys(
              ContentParts.keyOf(turn), ToolCalls.keyOf(turn), WorkingMemory.hiddenKey(turn));
    }
  }

  /**
   * ID2: a turn restored with the time of a turn compaction folded gets an id never used in the
   * session, so hiding it (withdrawn) does not drop what was extracted from the folded turn.
   */
  @Test
  void aRestoredTurnNeverTakesAFoldedTurnsId() {
    var at = Instant.parse("2026-03-01T00:00:10Z");
    sessions.append(
        SESSION,
        MemoryMessage.of(MemoryMessage.Role.USER, "I am vegetarian", at),
        at,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    extract();
    for (var i = 1; i <= 4; i++) {
      sessions.append(
          SESSION,
          MemoryMessage.of(MemoryMessage.Role.USER, "later " + i, at.plusSeconds(i)),
          at.plusSeconds(i),
          com.integrallis.memory.api.provenance.Trust.REPORTED);
    }
    extract();
    var first = sessions.get(SESSION, at.plusSeconds(9)).orElseThrow().messages().getFirst();
    sessions.update(SESSION, at.plusSeconds(10), m -> m.withMaxTokens(1));
    assertThat(sessions.compact(SESSION, (texts, instruction) -> "summary", 2, at.plusSeconds(10)))
        .isPositive();
    var stagedBefore = sessions.get(SESSION, at.plusSeconds(11)).orElseThrow().staged();

    sessions.append(
        SESSION,
        MemoryMessage.of(MemoryMessage.Role.ASSISTANT, "restored answer", at),
        at.plusSeconds(12),
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var restored =
        sessions.get(SESSION, at.plusSeconds(13)).orElseThrow().messages().stream()
            .filter(m -> m.content().equals("restored answer"))
            .findFirst()
            .orElseThrow();
    extract();
    sessions.hideTurns(SESSION, List.of(restored), true, at.plusSeconds(14));

    assertThat(restored.id()).isNotEqualTo(first.id());
    assertThat(sessions.get(SESSION, at.plusSeconds(15)).orElseThrow().staged())
        .extracting(MemoryRecord::content)
        .containsAll(stagedBefore.stream().map(MemoryRecord::content).toList());
  }

  // --- Round 6: deciding without an outcome, no revival by thread, one gate ---------------

  /** A streaming model whose call never calls back: an invocation with no outcome, ever. */
  private static final StreamingChatModel HUNG =
      new StreamingChatModel() {
        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {}
      };

  private void startHung(MemoryChatMemoryProvider memory, String question) {
    AiServices.builder(Streamer.class)
        .streamingChatModel(HUNG)
        .chatMemoryProvider(memory)
        .registerListeners(capture(memory).listeners())
        .build()
        .chat(ID, question)
        .onPartialResponse(token -> {})
        .onCompleteResponse(response -> {})
        .onError(error -> {})
        .start();
  }

  /**
   * G1 and G1b: an invocation that never reports an outcome holds its question back, then has it
   * decided after 30 silent minutes, with no other traffic but the extraction pass itself: the
   * question is kept, marked failed (#296), never released unmarked, and counted.
   */
  @Test
  void anInvocationWithNoOutcomeIsDecidedWithoutOtherTraffic() {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    startHung(memory, "I am moving to Madrid, what should I pack?");
    assertThat(extract()).isEmpty();

    age(memory, Duration.ofMinutes(31));

    assertThat(extract()).isEmpty();
    assertThat(lines()).containsExactly("USER [failed] I am moving to Madrid, what should I pack?");
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
    assertThat(memory.staleInvocations()).isEqualTo(1);
  }

  /**
   * G1 with a session TTL shorter than the staleness bound: the turns are decided before the
   * session would expire (at its expiry less a tenth of its TTL), not lost with it undecided.
   */
  @Test
  void anInvocationWithNoOutcomeIsDecidedBeforeItsSessionExpires() {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    startHung(memory, "hung question");
    sessions.update(
        SESSION,
        clock.instant(),
        m ->
            new WorkingMemory(
                m.scope(),
                m.messages(),
                m.summary(),
                m.staged(),
                m.data(),
                m.maxTokens(),
                Duration.ofMinutes(10),
                m.createdAt(),
                m.lastAccessedAt()));

    clock.jump(Duration.ofSeconds(9 * 60 + 15));
    age(memory, Duration.ofSeconds(2)); // past the sweep's once-a-second throttle

    assertThat(extract()).isEmpty();
    assertThat(lines()).containsExactly("USER [failed] hung question");
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
    assertThat(memory.staleInvocations()).isZero();
  }

  /**
   * A synchronous invocation whose outcome is lost: an Error escapes, no listener event says so.
   */
  private MemoryChatMemoryProvider lostInvocation(String question) {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    var lost =
        AiServices.builder(Assistant.class)
            .chatModel(
                new Scripted()
                    .then(
                        request -> {
                          throw new StackOverflowError("deep tool recursion");
                        }))
            .chatMemoryProvider(memory)
            .registerListeners(capture(memory).listeners())
            .build();
    try {
      lost.chat(ID, question);
    } catch (Throwable expected) {
      // The Error escapes; on 1.6.0 and 1.17.2 no outcome reaches any listener.
    }
    return memory;
  }

  /**
   * G2, N4 and finding 4: a lost synchronous invocation is never revived by its thread. The
   * application's turns on that (pooled) thread are not its activity, so it goes stale and is
   * decided however busy the application is (its question marked failed); they are held as
   * doubtful, never hidden, and released as ordinary turns once it is finally forgotten.
   */
  @Test
  void aLostInvocationIsNeverRevivedByItsThread() {
    var memory = lostInvocation("I am allergic to peanuts, plan dinner");
    var chat = memory.get(ID);
    for (var i = 1; i <= 6; i++) {
      chat.add(AiMessage.from("app reply " + i));
      age(memory, Duration.ofMinutes(10L * i)); // activity every ten minutes for an hour
    }
    assertThat(extract()).isEmpty();
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
    assertThat(memory.revivedInvocations()).isZero();

    age(memory, Duration.ofHours(3));

    assertThat(extract())
        .containsExactly(
            "app reply 1",
            "app reply 2",
            "app reply 3",
            "app reply 4",
            "app reply 5",
            "app reply 6");
    assertThat(lines()).first().isEqualTo("USER [failed] I am allergic to peanuts, plan dinner");
    assertThat(lines()).noneMatch(line -> line.contains("[hidden]"));
    assertThat(memory.forgottenInvocations()).isEqualTo(1);
  }

  /**
   * N4: an application's clear() on a thread whose only invocation is stale or decided is the
   * application's: every thread then sees the conversation cleared.
   */
  @Test
  void aClearOnALostInvocationsThreadIsTheApplications() throws Exception {
    var memory = lostInvocation("lost question");
    var chat = memory.get(ID);
    age(memory, Duration.ofMinutes(31));
    extract(); // the sweep decides it

    chat.messages();
    chat.clear();

    var other = new ArrayList<List<ChatMessage>>();
    Thread.ofPlatform().start(() -> other.add(memory.get(ID).messages())).join();
    assertThat(other.getFirst()).isEmpty();
    assertThat(lines()).allMatch(line -> line.contains("[hidden]"));
  }

  /**
   * N4b: a clear right after a lost invocation, while it still looks alive, is taken for its own;
   * it takes effect, for every thread, once the invocation is finally forgotten.
   */
  @Test
  void aClearTakenForALostInvocationTakesEffectWhenItIsForgotten() throws Exception {
    var memory = provider(0);
    var chat = memory.get(ID);
    chat.add(UserMessage.from("earlier question"));
    chat.add(AiMessage.from("earlier answer"));
    memory = lostInvocation("lost question");
    chat = memory.get(ID);
    chat.clear();

    age(memory, Duration.ofHours(3));
    extract(); // decided, and on a later sweep forgotten
    age(memory, Duration.ofHours(6));
    extract();

    var other = new ArrayList<List<ChatMessage>>();
    var view = memory;
    Thread.ofPlatform().start(() -> other.add(view.get(ID).messages())).join();
    assertThat(other.getFirst()).isEmpty();
    assertThat(memory.forgottenInvocations()).isEqualTo(1);
  }

  /** G2c: with no lost outcome, the application's turns on the same thread are offered at once. */
  @Test
  void anApplicationsTurnsAfterAnInvocationAreOfferedAtOnce() {
    var memory = provider(0);
    AiServices.builder(Assistant.class)
        .chatModel(new Scripted().answer("ok"))
        .chatMemoryProvider(memory)
        .registerListeners(capture(memory).listeners())
        .build()
        .chat(ID, "I am allergic to peanuts, plan dinner");
    memory.get(ID).add(UserMessage.from("app note: the user prefers metric units"));

    assertThat(extract())
        .containsExactly(
            "I am allergic to peanuts, plan dinner",
            "ok",
            "app note: the user prefers metric units");
  }

  /**
   * G3: providers built per request or per tenant over one sessions instance add one gate and one
   * session-gone callback in all; with 1,001 providers held, 200 of them busy with invocations on
   * other conversations, extraction passes consult only the providers indexed by their session. The
   * turns stay unconsumed because the extractor fails each pass. Work counters, rather than elapsed
   * time on a shared test host, assert the lookup bound.
   */
  @Test
  void providersShareOneGatePerSessions() throws Exception {
    var held = new ArrayList<MemoryChatMemoryProvider>();
    held.add(provider(0));
    var gates = WorkingMemorySessions.class.getDeclaredField("extractionGates");
    gates.setAccessible(true);
    var gone = WorkingMemorySessions.class.getDeclaredField("sessionGone");
    gone.setAccessible(true);
    var calls = new AtomicLong();
    for (var i = 0; i < 20; i++) {
      sessions.append(
          SESSION,
          MemoryMessage.user("turn " + i, clock.instant()),
          clock.instant(),
          com.integrallis.memory.api.provenance.Trust.REPORTED);
    }
    setTtl(Duration.ofDays(3650));
    timeGatedExtractions(); // warm up
    var oneProvider = timeGatedExtractions();
    for (var i = 0; i < 800; i++) {
      held.add(provider(0));
    }
    // r9 P6: busy providers, each with an invocation running on another conversation, cost the
    // pass one throttled sweep each, and the gate asks only the providers indexed by its session.
    for (var i = 0; i < 200; i++) {
      var busy = provider(0);
      held.add(busy);
      AiServices.builder(Streamer.class)
          .streamingChatModel(HUNG)
          .chatMemoryProvider(busy)
          .registerListeners(capture(busy).listeners())
          .build()
          .chat("acme/jordan/busy" + i, "question " + i)
          .onPartialResponse(token -> {})
          .onCompleteResponse(response -> {})
          .onError(error -> {})
          .start();
    }
    assertThat(SessionProviders.busy(sessions)).isEqualTo(200);
    assertThat((List<?>) gates.get(sessions)).hasSize(1);
    assertThat((List<?>) gone.get(sessions)).hasSize(1);
    sessions.addExtractionGate(
        (scope, turn) -> {
          calls.incrementAndGet();
          return true;
        });

    var before = SessionProviders.work(sessions);
    var manyProviders = timeGatedExtractions();
    var work = SessionProviders.work(sessions);

    System.out.println(
        "G3 200 gated passes over 20 turns: 1 provider "
            + oneProvider
            + " ms, 1001 held providers (200 busy) "
            + manyProviders
            + " ms, gate checks "
            + calls.get());
    assertThat(calls.get()).isEqualTo(5 * 200L * 20);
    // One sweep per pass, not per turn; no busy provider holds turns of this session, so the gate
    // asks none of them.
    assertThat(work[0] - before[0]).isEqualTo(5 * 200L);
    assertThat(work[1] - before[1]).isZero();
    assertThat(held).hasSize(1001);
    // The exact work bounds above prove the lookup does not scan unrelated providers. Elapsed
    // time is diagnostic only: scheduler contention cannot be a correctness failure.

    // r10: 50 more providers, each with an invocation running on this very session, are indexed
    // under it: the gate asks those 50 for each turn, and none of the 200 elsewhere.
    for (var i = 0; i < 50; i++) {
      var onScope = provider(0);
      held.add(onScope);
      AiServices.builder(Streamer.class)
          .streamingChatModel(HUNG)
          .chatMemoryProvider(onScope)
          .registerListeners(capture(onScope).listeners())
          .build()
          .chat(ID, "question on this session " + i)
          .onPartialResponse(token -> {})
          .onCompleteResponse(response -> {})
          .onError(error -> {})
          .start();
    }
    var turnsNow = sessions.get(SESSION, clock.instant()).orElseThrow().messages().size();
    var beforeSame = SessionProviders.work(sessions);
    var sameScope = timeGatedExtractions();
    var afterSame = SessionProviders.work(sessions);
    System.out.println(
        "G3 with 50 providers indexed on this session: "
            + sameScope
            + " ms, providers consulted "
            + (afterSame[1] - beforeSame[1])
            + " over "
            + turnsNow
            + " turns");
    assertThat(SessionProviders.busy(sessions)).isEqualTo(250);
    assertThat(afterSame[1] - beforeSame[1])
        .isPositive()
        .isLessThanOrEqualTo(5 * 200L * turnsNow * 50);
    assertThat(afterSame[2]).isZero(); // the index never needed the backstop
    assertThat(sameScope).isLessThan(Math.max(1000, oneProvider * 50));
  }

  /** The median of five timings of 200 gated passes: robust to one disturbed round. */
  private long timeGatedExtractions() {
    var rounds = new long[5];
    for (var round = 0; round < rounds.length; round++) {
      rounds[round] = timeGatedExtractionsOnce();
    }
    java.util.Arrays.sort(rounds);
    return rounds[rounds.length / 2];
  }

  /** 200 extraction passes whose extractor fails, so every pass offers (and gates) every turn. */
  private long timeGatedExtractionsOnce() {
    var started = System.nanoTime();
    for (var i = 0; i < 200; i++) {
      try {
        sessions.extractAndStage(
            SESSION,
            (messages, now) -> {
              throw new IllegalStateException("extractor down");
            },
            clock.instant());
      } catch (IllegalStateException expected) {
        // The turns stay unconsumed for the next pass.
      }
    }
    return (System.nanoTime() - started) / 1_000_000;
  }

  // --- Round 7: a time-based decision never damages a live invocation --------------------

  /** A tool that runs {@code during} before it answers. */
  public static final class SlowTool {
    private final Runnable during;

    SlowTool(Runnable during) {
      this.during = during;
    }

    @dev.langchain4j.agent.tool.Tool("Looks up the weather in a city; slow")
    public String slowLookup() {
      during.run();
      return "Madrid: 31C, dry";
    }
  }

  private void setTtl(Duration ttl) {
    sessions.update(
        SESSION,
        clock.instant(),
        m ->
            new WorkingMemory(
                m.scope(),
                m.messages(),
                m.summary(),
                m.staged(),
                m.data(),
                m.maxTokens(),
                ttl,
                m.createdAt(),
                m.lastAccessedAt()));
  }

  /**
   * A synchronous invocation whose tool runs long and silent: past the staleness bound (31 min), or
   * past its session's expiry less the margin (a 5-minute TTL, 4 min 40 s), with or without an
   * extraction pass during the tool. Whatever was decided meanwhile, the request after the tool
   * holds the question, the tool call and its result, the call succeeds, and the question is not
   * left marked failed.
   */
  @ParameterizedTest
  @CsvSource({"stale, false", "stale, true", "ttl, false", "ttl, true"})
  void aLiveInvocationIsNeverDamagedByADecision(String kind, boolean passDuringTool) {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    var silence = kind.equals("stale") ? Duration.ofMinutes(31) : Duration.ofSeconds(280);
    var tool =
        new SlowTool(
            () -> {
              clock.jump(silence);
              age(memory, silence);
              if (passDuringTool) {
                extract();
              }
            });
    var model =
        new Scripted()
            .then(
                request ->
                    ChatResponse.builder()
                        .aiMessage(
                            AiMessage.from(
                                List.of(
                                    dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                                        .id("call-1")
                                        .name("slowLookup")
                                        .arguments("{\"city\":\"Madrid\"}")
                                        .build())))
                        .build())
            .answer("Pack light linen; it is 31C and dry.");
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .tools(tool)
            .registerListeners(capture(memory).listeners())
            .build();
    if (kind.equals("ttl")) {
      memory
          .get(ID)
          .add(dev.langchain4j.data.message.SystemMessage.from("You are a travel assistant"));
      setTtl(Duration.ofMinutes(5));
    }

    var answer = assistant.chat(ID, "I am moving to Madrid next month, what should I pack?");

    assertThat(answer).isEqualTo("Pack light linen; it is 31C and dry.");
    var second = model.requests.get(1).messages();
    assertThat(second)
        .anySatisfy(
            m ->
                assertThat(ChatMessages.textOf(m))
                    .isEqualTo("I am moving to Madrid next month, what should I pack?"));
    assertThat(second)
        .anySatisfy(
            m ->
                assertThat(m)
                    .isInstanceOf(AiMessage.class)
                    .matches(x -> ((AiMessage) x).hasToolExecutionRequests()));
    assertThat(second)
        .anySatisfy(
            m ->
                assertThat(m)
                    .isInstanceOf(dev.langchain4j.data.message.ToolExecutionResultMessage.class));
    assertThat(lines()).noneMatch(line -> line.contains("[failed]") || line.contains("[hidden]"));
    // Every row really was decided on the way (and revived, or undone at the outcome).
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
  }

  /**
   * The late-success undo: an invocation silent through a slow model call is decided by a pass
   * meanwhile (its question marked failed, nothing else); when it then succeeds, the mark comes off
   * and its turns are offered.
   */
  @Test
  void aLateSuccessTakesTheFailedMarkOff() {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    var during = new ArrayList<String>();
    var model =
        new Scripted()
            .then(
                request -> {
                  clock.jump(Duration.ofMinutes(31));
                  age(memory, Duration.ofMinutes(31));
                  during.addAll(extract());
                  during.addAll(lines());
                  return ChatResponse.builder()
                      .aiMessage(AiMessage.from("Pack light linen."))
                      .build();
                });
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .registerListeners(capture(memory).listeners())
            .build();

    assistant.chat(ID, "I am moving to Madrid next month, what should I pack?");

    assertThat(during)
        .containsExactly("USER [failed] I am moving to Madrid next month, what should I pack?");
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
    assertThat(lines())
        .containsExactly(
            "USER I am moving to Madrid next month, what should I pack?",
            "ASSISTANT Pack light linen.");
    assertThat(extract())
        .containsExactly(
            "I am moving to Madrid next month, what should I pack?", "Pack light linen.");
  }

  /**
   * Finding 3: a tombstone is decided before it is forgotten, whatever the gap since the last
   * sweep: 121 minutes, the first activity an extraction pass or another invocation starting.
   */
  @ParameterizedTest
  @CsvSource({"false", "true"})
  void aTombstoneIsDecidedBeforeItIsForgotten(boolean anotherStartsFirst) throws Exception {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    startHung(memory, "hung question");
    setTtl(Duration.ofHours(24));
    assertThat(extract()).isEmpty();

    clock.jump(Duration.ofMinutes(121));
    age(memory, Duration.ofMinutes(121));
    if (anotherStartsFirst) {
      anotherInvocationStarts(memory, capture(memory));
    }

    assertThat(extract()).isEmpty();
    assertThat(lines()).containsExactly("USER [failed] hung question");
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
  }

  /**
   * Finding 2: a per-request provider the application drops mid-stream is held until its invocation
   * is decided: the question is marked failed, never released unmarked.
   */
  @ParameterizedTest
  @CsvSource({"false", "true"})
  void aDroppedProviderStillDecidesItsInvocation(boolean hung) throws Exception {
    var offset = new AtomicLong();
    dropProviderMidStream(hung, offset);
    for (var i = 0; i < 10; i++) {
      System.gc();
      Thread.sleep(20);
    }
    // A hung stream never reports an outcome; an errored one does from 1.23.0 (it is then settled
    // and marked failed at once), and not below.
    if (hung) {
      assertThat(SessionProviders.busy(sessions)).isEqualTo(1);
    }
    assertThat(extract()).isEmpty();

    offset.set(Duration.ofMinutes(31).toNanos());

    assertThat(extract()).isEmpty();
    assertThat(lines())
        .containsExactly("USER [failed] I am moving to Madrid next month, what should I pack?");
    // Held until it is finally forgotten, then released: any other provider's operation over the
    // same sessions sweeps it, no extraction needed.
    offset.set(Duration.ofHours(3).toNanos());
    provider(0).get(ID).messages();
    assertThat(SessionProviders.busy(sessions)).isZero();
  }

  private void dropProviderMidStream(boolean hung, AtomicLong offset) throws Exception {
    var memory = provider(0);
    memory.turns().ticker(() -> System.nanoTime() + offset.get());
    var ended = new CountDownLatch(1);
    StreamingChatModel model =
        new StreamingChatModel() {
          @Override
          public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            if (hung) {
              ended.countDown();
              return;
            }
            Thread.ofPlatform()
                .start(
                    () -> {
                      handler.onError(new RuntimeException("connection reset"));
                      ended.countDown();
                    });
          }
        };
    AiServices.builder(Streamer.class)
        .streamingChatModel(model)
        .chatMemoryProvider(memory)
        .registerListeners(capture(memory).listeners())
        .build()
        .chat(ID, "I am moving to Madrid next month, what should I pack?")
        .onPartialResponse(token -> {})
        .onCompleteResponse(response -> {})
        .ignoreErrors()
        .start();
    assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue();
    sleep(200);
  }

  /**
   * ID3: a replaced system message is retired: a turn later appended with its time gets a fresh id,
   * so withdrawing that turn does not drop what was extracted from the old system message.
   */
  @Test
  void aReplacedSystemMessageIsRetired() {
    var at = Instant.parse("2026-03-01T00:00:10Z");
    sessions.setSystemMessage(
        SESSION,
        MemoryMessage.of(MemoryMessage.Role.SYSTEM, "The user is a vegan chef", at),
        at,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var old = sessions.get(SESSION, at.plusSeconds(1)).orElseThrow().messages().getFirst();
    extract();
    sessions.setSystemMessage(
        SESSION,
        MemoryMessage.of(MemoryMessage.Role.SYSTEM, "Be brief", at.plusSeconds(2)),
        at.plusSeconds(2),
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var stagedBefore = sessions.get(SESSION, at.plusSeconds(3)).orElseThrow().staged();
    assertThat(stagedBefore).isNotEmpty();

    sessions.append(
        SESSION,
        MemoryMessage.of(MemoryMessage.Role.ASSISTANT, "restored answer", at),
        at.plusSeconds(4),
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var restored =
        sessions.get(SESSION, at.plusSeconds(5)).orElseThrow().messages().stream()
            .filter(m -> m.content().equals("restored answer"))
            .findFirst()
            .orElseThrow();
    extract();
    sessions.hideTurns(SESSION, List.of(restored), true, at.plusSeconds(6));

    assertThat(restored.id()).isNotEqualTo(old.id());
    assertThat(sessions.get(SESSION, at.plusSeconds(7)).orElseThrow().staged())
        .extracting(MemoryRecord::content)
        .containsAll(stagedBefore.stream().map(MemoryRecord::content).toList());
  }

  // --- Round 8: a decision is reversible, and doubtful turns stay held ---------------------

  /** A tool that runs {@code during}, then fails. */
  public static final class FailingTool {
    private final Runnable during;

    FailingTool(Runnable during) {
      this.during = during;
    }

    @dev.langchain4j.agent.tool.Tool("Looks the user up; fails")
    public String lookup() {
      during.run();
      throw new IllegalStateException("CRM unreachable: user record 4411 locked");
    }
  }

  private long extractAndPromote() {
    extract();
    return sessions
        .promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            clock.instant(),
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of())
        .admitted();
  }

  private static ChatResponse toolCall(String name) {
    return ChatResponse.builder()
        .aiMessage(
            AiMessage.from(
                List.of(
                    dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                        .id("call-1")
                        .name(name)
                        .arguments("{\"city\":\"Madrid\"}")
                        .build())))
        .build();
  }

  /**
   * N1: a live invocation decided during a long tool (31 silent minutes, or past a 5-minute TTL's
   * deadline) and then answering with something its guardrail rejects. The decision is reversible
   * (an event carrying its id revives it) and its turns stay held, so a pass and a promotion while
   * the guardrail judges admit nothing, and the rejected answer never reaches long-term memory.
   */
  @ParameterizedTest
  @CsvSource({"control", "stale", "ttl"})
  void aRejectedAnswerAfterADecisionNeverReachesLongTermMemory(String kind) {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    var tool =
        new SlowTool(
            () -> {
              if (kind.equals("stale")) {
                clock.jump(Duration.ofMinutes(31));
                age(memory, Duration.ofMinutes(31));
              }
              if (kind.equals("ttl")) {
                clock.jump(Duration.ofSeconds(280));
                age(memory, Duration.ofSeconds(280));
              }
              if (!kind.equals("control")) {
                extract();
              }
            });
    var admittedWhileJudging = new AtomicLong(-1);
    OutputGuardrail slowJudge =
        new OutputGuardrail() {
          @Override
          public OutputGuardrailResult validate(AiMessage message) {
            if (admittedWhileJudging.get() < 0) {
              admittedWhileJudging.set(extractAndPromote());
            }
            return message.text().contains("BAD") ? reprompt("bad", "Try again.") : success();
          }
        };
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(
                new Scripted()
                    .then(request -> toolCall("slowLookup"))
                    .answer("BAD: you live at 12 Calle Mayor, Madrid, and you are in debt")
                    .answer("A polite answer."))
            .chatMemoryProvider(memory)
            .tools(tool)
            .outputGuardrails(slowJudge)
            .registerListeners(capture(memory).listeners())
            .build();
    if (kind.equals("ttl")) {
      memory.get(ID).add(dev.langchain4j.data.message.SystemMessage.from("You are an assistant"));
      setTtl(Duration.ofMinutes(5));
    }

    assistant.chat(ID, "Where do I live?");

    assertThat(admittedWhileJudging.get())
        .isEqualTo(kind.equals("ttl") ? 1 : 0); // ttl: only the application's own system turn
    extractAndPromote();
    assertThat(longTerm(engine)).noneMatch(text -> text.contains("debt"));
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(kind.equals("control") ? 0 : 1);
  }

  /**
   * N1b: the same decision, then the tool fails and the invocation fails. Nothing was released in
   * between, so nothing is promoted before the failure, and every turn of it is marked failed.
   */
  @ParameterizedTest
  @CsvSource({"false", "true"})
  void turnsHeldThroughADecisionAreNeverPromotedBeforeAFailure(boolean decide) {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    var tool =
        new FailingTool(
            () -> {
              if (decide) {
                clock.jump(Duration.ofMinutes(31));
                age(memory, Duration.ofMinutes(31));
                extract();
              }
            });
    var admittedBeforeFailure = new AtomicLong(-1);
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(
                new Scripted()
                    .then(request -> toolCall("lookup"))
                    .then(
                        request -> {
                          admittedBeforeFailure.set(extractAndPromote());
                          throw new IllegalStateException("model timed out");
                        }))
            .chatMemoryProvider(memory)
            .tools(tool)
            .registerListeners(capture(memory).listeners())
            .build();

    swallowing(() -> assistant.chat(ID, "Where do I live?"));

    assertThat(admittedBeforeFailure.get()).isZero();
    assertThat(lines()).allMatch(line -> line.contains("[failed]"));
    assertThat(longTerm(engine)).isEmpty();
  }

  /**
   * N3a: a discarded WorkingMemorySessions with a busy provider (a stream that never ends) is
   * collected: the provider registry lives inside it, so nothing outside keeps it reachable.
   */
  @Test
  void aDiscardedSessionsWithABusyProviderIsCollected() throws Exception {
    var reference = discardedSessionsWithAHungStream();
    for (var i = 0; i < 30 && reference.get() != null; i++) {
      System.gc();
      Thread.sleep(30);
    }
    assertThat(reference.get()).isNull();
  }

  private java.lang.ref.WeakReference<WorkingMemorySessions> discardedSessionsWithAHungStream() {
    var discardedEngine = newEngine();
    var discarded = new WorkingMemorySessions(new InMemoryDocumentStore(), discardedEngine);
    var memory =
        MemoryChatMemoryProvider.builder()
            .sessions(discarded)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(Runnable::run)
            .build();
    startHung(memory, "hung question");
    assertThat(SessionProviders.busy(discarded)).isEqualTo(1);
    return new java.lang.ref.WeakReference<>(discarded);
  }

  /**
   * N3b: dropped per-request providers with hung streams are held, then decided and finally
   * released by any other provider's operation over the same sessions, with no extraction at all.
   */
  @Test
  void droppedBusyProvidersAreReleasedWithoutExtraction() throws Exception {
    var offset = new AtomicLong();
    var references = new ArrayList<java.lang.ref.WeakReference<MemoryChatMemoryProvider>>();
    for (var i = 0; i < 200; i++) {
      var dropped = provider(0);
      dropped.turns().ticker(() -> System.nanoTime() + offset.get());
      references.add(new java.lang.ref.WeakReference<>(dropped));
      AiServices.builder(Streamer.class)
          .streamingChatModel(HUNG)
          .chatMemoryProvider(dropped)
          .registerListeners(capture(dropped).listeners())
          .build()
          .chat("acme/jordan/r" + i, "question " + i)
          .onPartialResponse(token -> {})
          .onCompleteResponse(response -> {})
          .onError(error -> {})
          .start();
    }
    assertThat(SessionProviders.busy(sessions)).isEqualTo(200);

    offset.set(Duration.ofMinutes(31).toNanos());
    provider(0).get(ID).messages(); // decides them
    offset.set(Duration.ofHours(3).toNanos());
    sleep(1100); // past the once-a-second throttle in wall time too
    provider(0).get(ID).messages(); // forgets them, finally

    assertThat(SessionProviders.busy(sessions)).isZero();
    for (var i = 0; i < 20 && references.stream().anyMatch(r -> r.get() != null); i++) {
      System.gc();
      Thread.sleep(20);
    }
    assertThat(references).allMatch(reference -> reference.get() == null);
  }

  interface Stateless {
    TokenStream classify(@dev.langchain4j.service.UserMessage String text);
  }

  /**
   * N3c: a listener registered on a service with no chat memory never claims a question, so it
   * never pins its provider.
   */
  @Test
  void aServiceWithoutChatMemoryNeverPinsAProvider() {
    var memory = provider(0);
    AiServices.builder(Stateless.class)
        .streamingChatModel(HUNG)
        .registerListeners(capture(memory).listeners())
        .build()
        .classify("is this spam?")
        .onPartialResponse(token -> {})
        .onCompleteResponse(response -> {})
        .onError(error -> {})
        .start();

    assertThat(SessionProviders.busy(sessions)).isZero();
  }

  // --- Round 9: forgetting applies a pending clear; atomic decisions; no thread -------------

  /**
   * r9 P1: an application's clear taken for a lost invocation's own is held, then applied when the
   * invocation is forgotten, by whatever path forgets it. The cleared turns are never offered to
   * extraction meanwhile, and the next invocation's start does not drop the clear.
   */
  @Test
  void aDeferredClearIsHeldAndAppliedWhenTheInvocationIsForgotten() throws Exception {
    var seed = provider(0);
    seed.get(ID).add(UserMessage.from("earlier question: my SSN is 123-45-6789"));
    seed.get(ID).add(AiMessage.from("earlier answer"));
    var memory = lostInvocation("lost question");
    memory.get(ID).clear(); // the application's clear, taken for the lost invocation's own

    assertThat(extract()).noneMatch(turn -> turn.contains("earlier"));

    age(memory, Duration.ofHours(3));
    extract(); // decides it
    age(memory, Duration.ofHours(6));
    AiServices.builder(Assistant.class)
        .chatModel(new Scripted().answer("ok"))
        .chatMemoryProvider(memory)
        .registerListeners(capture(memory).listeners())
        .build()
        .chat(ID, "next question");
    sleep(1100); // past the sweep's once-a-second throttle
    var offered = extract();
    var other = new ArrayList<List<ChatMessage>>();
    Thread.ofPlatform().start(() -> other.add(memory.get(ID).messages())).join();

    assertThat(offered).noneMatch(turn -> turn.contains("earlier"));
    assertThat(lines())
        .filteredOn(line -> line.contains("earlier"))
        .hasSize(2)
        .allMatch(line -> line.contains("[hidden]"));
    assertThat(other.getFirst()).noneMatch(message -> message.toString().contains("earlier"));
  }

  /** r9 P1, the tracking bound's path: an evicted invocation's pending clear takes effect too. */
  @Test
  void aDeferredClearIsAppliedWhenTheTrackingBoundForgetsTheInvocation() {
    var seed = provider(0);
    seed.get(ID).add(UserMessage.from("earlier question: my SSN is 123-45-6789"));
    seed.get(ID).add(AiMessage.from("earlier answer"));
    var memory = lostInvocation("lost question");
    memory.get(ID).clear();
    for (var i = 0; i < InvocationTurns.LIMIT; i++) {
      memory
          .turns()
          .started(
              memory.scopeOf("acme/jordan/other" + i), java.util.UUID.randomUUID(), "q" + i, false);
    }
    age(memory, Duration.ofSeconds(2)); // past the sweep's once-a-second throttle

    var offered = extract();

    assertThat(offered).noneMatch(turn -> turn.contains("earlier"));
    assertThat(lines())
        .filteredOn(line -> line.contains("earlier"))
        .hasSize(2)
        .allMatch(line -> line.contains("[hidden]"));
  }

  /** r9 P2: a sweep and a revival racing never leave a succeeded question marked failed. */
  @Test
  void aSweepRacingARevivalNeverLeavesASucceededQuestionFailed() throws Exception {
    var bad = 0;
    var runs = 500;
    for (var i = 0; i < runs; i++) {
      var memory = provider(0);
      var conv = "acme/jordan/race" + i;
      var scope = memory.scopeOf(conv);
      var id = java.util.UUID.randomUUID();
      memory.turns().started(scope, id, "q" + i, true);
      memory.get(conv).add(UserMessage.from("q" + i));
      age(memory, Duration.ofMinutes(31));
      var barrier = new java.util.concurrent.CyclicBarrier(2);
      var a =
          Thread.ofPlatform()
              .start(
                  () -> {
                    await(barrier);
                    memory.sweepOwn();
                  });
      var b =
          Thread.ofPlatform()
              .start(
                  () -> {
                    await(barrier);
                    memory.revive(id);
                  });
      a.join();
      b.join();
      var settled = memory.turns().settle(id); // its success, as the listener settles it
      if (settled.wasDecided()) {
        memory.undecide(settled);
      } else {
        memory.succeeded(settled);
      }
      if (Lines.of(sessions, scope, clock.instant()).getFirst().contains("[failed]")) {
        bad++;
      }
    }
    assertThat(bad).isZero();
  }

  private static void await(java.util.concurrent.CyclicBarrier barrier) {
    try {
      barrier.await();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static int stripeOf(MemoryScope scope) throws Exception {
    var keyOf = WorkingMemorySessions.class.getDeclaredMethod("keyOf", MemoryScope.class);
    keyOf.setAccessible(true);
    var stripe = WorkingMemorySessions.class.getDeclaredMethod("stripeIndexOf", String.class);
    stripe.setAccessible(true);
    return (int) stripe.invoke(null, keyOf.invoke(null, scope));
  }

  /**
   * r9 P2b: a sweep prepares X and Y; while it waits for X's session lock (held by another writer),
   * Y's request-issued event revives Y. The decision of Y is re-checked under Y's lock against the
   * revival's generation, so Y is not marked failed.
   */
  @Test
  void aRevivalWhileTheSweepWaitsForAnotherLockCancelsItsDecision() throws Exception {
    var memory = provider(0);
    var convX = "acme/jordan/x";
    String convY = null;
    for (var i = 0; ; i++) {
      if (stripeOf(memory.scopeOf("acme/jordan/y" + i)) != stripeOf(memory.scopeOf(convX))) {
        convY = "acme/jordan/y" + i;
        break;
      }
    }
    var scopeX = memory.scopeOf(convX);
    var scopeY = memory.scopeOf(convY);
    var x = java.util.UUID.randomUUID();
    var y = java.util.UUID.randomUUID();
    memory.turns().started(scopeX, x, "qX", true);
    memory.get(convX).add(UserMessage.from("question X"));
    memory.turns().started(scopeY, y, "qY", true);
    memory.get(convY).add(UserMessage.from("question Y"));
    age(memory, Duration.ofMinutes(31));

    var holding = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var holder =
        Thread.ofPlatform()
            .start(
                () ->
                    sessions.serialized(
                        scopeX,
                        () -> {
                          holding.countDown();
                          try {
                            release.await();
                          } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                          }
                          return null;
                        }));
    holding.await();
    var sweeper = Thread.ofPlatform().start(memory::sweepOwn);
    while (sweeper.getState() != Thread.State.WAITING) { // blocked on X's lock
      Thread.sleep(5);
    }
    memory.revive(y); // Y's request-issued event: Y is alive
    release.countDown();
    sweeper.join();
    holder.join();

    assertThat(Lines.of(sessions, scopeY, clock.instant())).noneMatch(l -> l.contains("[failed]"));
    assertThat(Lines.of(sessions, scopeX, clock.instant())).allMatch(l -> l.contains("[failed]"));
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
    assertThat(memory.turns().settle(y).wasDecided()).isFalse();
  }

  /** A store whose {@code put} throws once, when armed. */
  private static com.integrallis.memory.api.store.DocumentStore flakyStore(AtomicBoolean armed) {
    var inner = new InMemoryDocumentStore();
    return (com.integrallis.memory.api.store.DocumentStore)
        java.lang.reflect.Proxy.newProxyInstance(
            com.integrallis.memory.api.store.DocumentStore.class.getClassLoader(),
            new Class<?>[] {com.integrallis.memory.api.store.DocumentStore.class},
            (proxy, method, args) -> {
              if (method.getName().equals("put") && armed.compareAndSet(true, false)) {
                throw new IllegalStateException("document store timeout");
              }
              try {
                return method.invoke(inner, args);
              } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
              }
            });
  }

  private MemoryChatMemoryProvider providerOver(WorkingMemorySessions over) {
    return MemoryChatMemoryProvider.builder()
        .sessions(over)
        .conversationScoped("acme", "jordan")
        .clock(clock)
        .executor(Runnable::run)
        .build();
  }

  /**
   * r9 P10: a transient store failure while marking a question leaves it undecided, held from
   * extraction, and retried by the next sweep; it is never released unmarked.
   */
  @Test
  void aStoreFailureWhileMarkingLeavesTheQuestionHeldAndRetried() {
    var armed = new AtomicBoolean();
    var flaky = new WorkingMemorySessions(flakyStore(armed), engine);
    var memory = providerOver(flaky);
    age(memory, Duration.ZERO);
    startHung(memory, "I owe the bank 40000 euros, what should I do?");
    assertThat(extract(flaky)).isEmpty();

    age(memory, Duration.ofMinutes(31));
    armed.set(true);
    assertThat(extract(flaky)).isEmpty();
    assertThat(memory.decidedWithoutOutcome()).isZero();

    age(memory, Duration.ofHours(3));
    assertThat(extract(flaky)).isEmpty();
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
    assertThat(Lines.of(flaky, SESSION, clock.instant()))
        .containsExactly("USER [failed] I owe the bank 40000 euros, what should I do?");

    age(memory, Duration.ofHours(6)); // forgotten: it stays marked
    assertThat(extract(flaky)).isEmpty();
    assertThat(memory.forgottenInvocations()).isEqualTo(1);
  }

  /** r9 P10, the tracking bound's path: a failed mark at eviction is retried, the question held. */
  @Test
  void aStoreFailureWhileFinishingAnEvictedInvocationIsRetried() {
    var armed = new AtomicBoolean();
    var flaky = new WorkingMemorySessions(flakyStore(armed), engine);
    var memory = providerOver(flaky);
    age(memory, Duration.ZERO);
    startHung(memory, "I owe the bank 40000 euros, what should I do?");
    for (var i = 0; i < InvocationTurns.LIMIT; i++) {
      memory
          .turns()
          .started(
              memory.scopeOf("acme/jordan/other" + i), java.util.UUID.randomUUID(), "q" + i, false);
    }
    age(memory, Duration.ofSeconds(2));
    armed.set(true);
    assertThat(extract(flaky)).isEmpty();

    age(memory, Duration.ofSeconds(4));
    assertThat(extract(flaky)).isEmpty();
    assertThat(Lines.of(flaky, SESSION, clock.instant()))
        .containsExactly("USER [failed] I owe the bank 40000 euros, what should I do?");
    assertThat(SessionProviders.busy(flaky)).isZero();
  }

  /** r9 P9: a decided invocation that succeeds counts as revived on every LangChain4j line. */
  @Test
  void aDecidedInvocationThatSucceedsCountsAsRevivedOnEveryLine() {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    var tool =
        new SlowTool(
            () -> {
              age(memory, Duration.ofMinutes(31));
              extract();
            });
    AiServices.builder(Assistant.class)
        .chatModel(new Scripted().then(request -> toolCall("slowLookup")).answer("It is hot."))
        .chatMemoryProvider(memory)
        .tools(tool)
        .registerListeners(capture(memory).listeners())
        .build()
        .chat(ID, "Weather in Madrid?");

    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
    assertThat(memory.revivedInvocations()).isEqualTo(1);
    assertThat(lines()).noneMatch(line -> line.contains("[failed]"));
  }

  /** r9 P11: a decided invocation is forgotten two hours after its decision, not its activity. */
  @Test
  void aTombstoneIsForgottenTwoHoursAfterItsDecision() {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    startHung(memory, "hung question");
    age(memory, Duration.ofMinutes(31));
    extract();
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);

    age(memory, Duration.ofMinutes(125)); // 94 minutes after the decision
    memory.get(ID).messages(); // any operation sweeps
    assertThat(memory.forgottenInvocations()).isZero();

    age(memory, Duration.ofMinutes(152)); // 121 minutes after the decision
    memory.get(ID).messages();
    assertThat(memory.forgottenInvocations()).isEqualTo(1);
  }

  /**
   * r9 P4: one sweep entry point, called by the application: a provider whose sweep throws an Error
   * (a poisoned store) is logged and skipped, the others are swept, nothing escapes, and the next
   * sweep runs normally.
   */
  @Test
  void aSweepSurvivesAnErrorFromOneProvider() {
    var poisoned = new AtomicBoolean();
    var inner = new InMemoryDocumentStore();
    var store =
        (com.integrallis.memory.api.store.DocumentStore)
            java.lang.reflect.Proxy.newProxyInstance(
                com.integrallis.memory.api.store.DocumentStore.class.getClassLoader(),
                new Class<?>[] {com.integrallis.memory.api.store.DocumentStore.class},
                (proxy, method, args) -> {
                  if (poisoned.get()
                      && args != null
                      && java.util.Arrays.toString(args).contains("poisoned")) {
                    throw new NoClassDefFoundError("simulated: web app class loader closed");
                  }
                  try {
                    return method.invoke(inner, args);
                  } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause();
                  }
                });
    var shared = new WorkingMemorySessions(store, engine);
    var sick = providerOver(shared);
    var healthy = providerOver(shared);
    for (var pair :
        List.of(List.of(sick, "acme/jordan/poisoned"), List.of(healthy, "acme/jordan/healthy"))) {
      var memory = (MemoryChatMemoryProvider) pair.get(0);
      age(memory, Duration.ZERO);
      AiServices.builder(Streamer.class)
          .streamingChatModel(HUNG)
          .chatMemoryProvider(memory)
          .registerListeners(capture(memory).listeners())
          .build()
          .chat((String) pair.get(1), "hung question")
          .onPartialResponse(token -> {})
          .onCompleteResponse(response -> {})
          .onError(error -> {})
          .start();
    }
    assertThat(SessionProviders.busy(shared)).isEqualTo(2);
    age(sick, Duration.ofMinutes(31));
    age(healthy, Duration.ofMinutes(31));
    poisoned.set(true);

    sick.sweep(); // never throws

    assertThat(healthy.decidedWithoutOutcome()).isEqualTo(1);
    assertThat(sick.decidedWithoutOutcome()).isZero();

    poisoned.set(false);
    age(sick, Duration.ofMinutes(32)); // past the throttle
    healthy.sweep();
    assertThat(sick.decidedWithoutOutcome()).isEqualTo(1);
  }

  /**
   * r9: the library starts no thread; an application that wants decisions while its conversations
   * are idle schedules them on its own executor, and cancels them.
   */
  @Test
  void sweepsRunOnTheApplicationsScheduler() throws Exception {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    startHung(memory, "hung question");
    age(memory, Duration.ofMinutes(31));
    var scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    try {
      var future = memory.sweepEvery(scheduler, Duration.ofMillis(10));
      for (var i = 0; i < 500 && memory.decidedWithoutOutcome() == 0; i++) {
        Thread.sleep(10);
      }
      future.cancel(false);
    } finally {
      scheduler.shutdownNow();
    }

    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);
    assertThat(lines()).containsExactly("USER [failed] hung question");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> memory.sweepEvery(scheduler, Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // --- Round 10: no window between forgetting and finishing; index races; one bad session -----

  private void lostOn(MemoryChatMemoryProvider memory, String conv, String question) {
    var lost =
        AiServices.builder(Assistant.class)
            .chatModel(
                new Scripted()
                    .then(
                        request -> {
                          throw new StackOverflowError("deep tool recursion");
                        }))
            .chatMemoryProvider(memory)
            .registerListeners(capture(memory).listeners())
            .build();
    try {
      lost.chat(conv, question);
    } catch (Throwable expected) {
      // The Error escapes; on 1.6.0 and 1.17.2 no outcome reaches any listener.
    }
  }

  /**
   * r10 R1: a sweep forgets two lost invocations whose clears were deferred (X first, then this
   * session). While finishing X waits for X's session lock, an extraction pass on this session
   * runs: the cleared turns are held from the moment they are forgotten until their clear is
   * persisted, so the pass offers none of them and nothing of them reaches long-term memory.
   */
  @Test
  void aForgottenInvocationsClearedTurnsStayHeldUntilTheClearIsPersisted() throws Exception {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    String convX = null;
    for (var i = 0; ; i++) {
      if (stripeOf(memory.scopeOf("acme/jordan/x" + i)) != stripeOf(SESSION)) {
        convX = "acme/jordan/x" + i;
        break;
      }
    }
    var scopeX = memory.scopeOf(convX);
    var cx = convX;
    memory.get(cx).add(UserMessage.from("x earlier"));
    memory.get(ID).add(UserMessage.from("earlier question: my SSN is 123-45-6789"));
    memory.get(ID).add(AiMessage.from("earlier answer"));
    Thread.ofPlatform()
        .start(
            () -> {
              lostOn(memory, cx, "lost x");
              memory.get(cx).clear();
            })
        .join();
    Thread.ofPlatform()
        .start(
            () -> {
              lostOn(memory, ID, "lost s");
              memory.get(ID).clear();
            })
        .join();
    assertThat(extract()).noneMatch(turn -> turn.contains("earlier"));
    age(memory, Duration.ofHours(3));
    memory.get(ID).messages(); // decides both
    age(memory, Duration.ofHours(6));

    var holding = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var holder =
        Thread.ofPlatform()
            .start(
                () ->
                    sessions.serialized(
                        scopeX,
                        () -> {
                          holding.countDown();
                          try {
                            release.await();
                          } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                          }
                          return null;
                        }));
    holding.await();
    var sweeper = Thread.ofPlatform().start(memory::sweep);
    while (sweeper.getState() != Thread.State.WAITING) { // finishing X, blocked on X's lock
      Thread.sleep(5);
    }
    var offered = extract(); // an extraction pass on this session, in the window
    release.countDown();
    sweeper.join();
    holder.join();
    extractAndPromote();

    assertThat(offered).noneMatch(turn -> turn.contains("earlier"));
    assertThat(longTerm(engine)).noneMatch(text -> text.contains("SSN"));
    assertThat(lines())
        .filteredOn(line -> line.contains("earlier"))
        .hasSize(2)
        .allMatch(line -> line.contains("[hidden]"));
  }

  /**
   * r10 R2: re-indexing (any outcome, any sweep) races a claim. Re-indexing reads the provider's
   * conversations inside the same critical section as a hold, so a running invocation's question is
   * never unindexed and never offered to extraction while it is pending. Before the fix this
   * offered 35, 20 and 7 questions of 3000 on the three lines.
   *
   * <p>The re-indexing thread runs back to back in a bounded burst released as each question is
   * claimed. An unbounded loop starved the claiming thread of the provider's index lock (an unfair
   * monitor re-taken by the thread that just released it): 0-18 s on two cores, 440 s and more on
   * four, until the CI job timed out.
   */
  @Test
  void reindexingNeverUnindexesAClaimMadeMeanwhile() throws Exception {
    var memory = provider(0);
    for (var j = 0; j < HELD_OUTCOMES; j++) { // outcomes not yet persisted: busy, a wide re-index
      var held = java.util.UUID.randomUUID();
      memory.turns().started(memory.scopeOf("acme/jordan/held" + j), held, "h" + j, true);
      memory.turns().settle(held);
    }
    var stop = new AtomicBoolean();
    var burst = new java.util.concurrent.Semaphore(0);
    var reindexes = new java.util.concurrent.atomic.AtomicLong();
    var spinner =
        Thread.ofPlatform()
            .start(
                () -> {
                  while (true) {
                    burst.acquireUninterruptibly();
                    if (stop.get()) {
                      return;
                    }
                    memory.releaseIfIdle();
                    reindexes.incrementAndGet();
                  }
                });
    var bad = 0;
    var raced = 0;
    try {
      for (var i = 0; i < 3000; i++) {
        var conv = "acme/jordan/rr" + i;
        var scope = memory.scopeOf(conv);
        var id = java.util.UUID.randomUUID();
        memory.turns().started(scope, id, "q" + i, true);
        burst.drainPermits();
        burst.release(REINDEX_BURST);
        var before = reindexes.get();
        memory.get(conv).add(UserMessage.from("question " + i + " of a running invocation"));
        if (reindexes.get() > before) {
          raced++; // a re-index completed while the question was being claimed
        }
        var offered = new ArrayList<String>();
        sessions.extractAndStage(
            scope,
            (messages, now) -> {
              messages.forEach(m -> offered.add(m.content()));
              return List.of();
            },
            clock.instant());
        if (!offered.isEmpty()) {
          bad++;
        }
        // Settled and persisted: the provider holds turns of no conversation again, so each
        // re-index walks a handful of entries, not every question asked so far.
        memory.turns().finished(memory.turns().settle(id));
      }
    } finally {
      stop.set(true);
      burst.release(Integer.MAX_VALUE / 2);
      spinner.join();
    }
    System.out.println("reindex race: raced=" + raced + " reindexes=" + reindexes.get());
    assertThat(bad).isZero();
    assertThat(raced).as("claims a re-index interleaved with").isGreaterThan(50);
  }

  /**
   * Re-indexes released per claim: enough to overlap it, few enough that the claim gets the lock.
   */
  private static final int REINDEX_BURST = 512;

  /**
   * Outcomes settled but not yet persisted while the claims run: the provider stays busy and each
   * re-index reads a hundred conversations, which lines the claim up behind it.
   */
  private static final int HELD_OUTCOMES = 100;

  /** #726: re-indexing one provider never acquires an unrelated conversation's index lock. */
  @Test
  @SuppressWarnings("unchecked")
  void reindexDoesNotWaitForAnUnrelatedConversation() throws Exception {
    var memory = provider(0);
    var other = provider(0);
    var invocation = java.util.UUID.randomUUID();
    memory.turns().started(SESSION, invocation, "q", true);
    memory.get(ID).add(UserMessage.from("pending question"));
    var elsewhere = other.scopeOf("acme/jordan/unrelated");
    var otherInvocation = java.util.UUID.randomUUID();
    other.turns().started(elsewhere, otherInvocation, "other", true);
    other.get("acme/jordan/unrelated").add(UserMessage.from("another pending question"));
    var registry =
        sessions.extension(
            SessionProviders.class,
            () -> {
              throw new AssertionError();
            });
    var field = SessionProviders.class.getDeclaredField("byScope");
    field.setAccessible(true);
    var index = (java.util.concurrent.ConcurrentHashMap<MemoryScope, ?>) field.get(registry);
    var locked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var holding =
          workers.submit(
              () ->
                  index.computeIfPresent(
                      elsewhere,
                      (key, holders) -> {
                        locked.countDown();
                        try {
                          release.await();
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                          throw new AssertionError(interrupted);
                        }
                        return holders;
                      }));
      try {
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        workers.submit(memory::releaseIfIdle).get(5, TimeUnit.SECONDS);
      } finally {
        release.countDown();
      }
      holding.get(10, TimeUnit.SECONDS);
    }
    assertThat(SessionProviders.busy(sessions)).isEqualTo(2);
    assertThat(extract()).isEmpty();
    memory.turns().finished(memory.turns().settle(invocation));
    memory.releaseIfIdle();
    assertThat(index.containsKey(SESSION)).isFalse();
    assertThat(index.containsKey(elsewhere)).isTrue();
    assertThat(SessionProviders.busy(sessions)).isEqualTo(1);
    other.turns().finished(other.turns().settle(otherInvocation));
    other.releaseIfIdle();
    assertThat(index).isEmpty();
    assertThat(SessionProviders.busy(sessions)).isZero();
  }

  /**
   * r10 R2, the interleaving forced: a re-index has read the provider's conversations, a question
   * is claimed and indexed, and only then does the re-index apply what it read. Reading inside the
   * critical section of the hold means the re-index cannot read before the claim and apply after
   * it, so the claim stays indexed and its pending question is not offered.
   */
  @Test
  void aReindexThatReadBeforeAClaimDoesNotUnindexIt() throws Exception {
    var memory = provider(0);
    var conv = "acme/jordan/forced";
    var scope = memory.scopeOf(conv);
    var id = java.util.UUID.randomUUID();
    memory.turns().started(scope, id, "q", true);
    Thread reindex;
    synchronized (memory.indexLock) {
      reindex = Thread.ofPlatform().start(memory::releaseIfIdle);
      var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (reindex.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertThat(reindex.getState()).isEqualTo(Thread.State.BLOCKED); // waiting for the index lock
      // The claim, on this thread: the index lock is re-entrant, so it is held throughout.
      memory.get(conv).add(UserMessage.from("question of a running invocation"));
    }
    reindex.join();
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        scope,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.content()));
          return List.of();
        },
        clock.instant());
    assertThat(offered).isEmpty();
    assertThat(SessionProviders.busy(sessions)).isEqualTo(1);
    memory.turns().finished(memory.turns().settle(id));
  }

  /**
   * r10 P13: one conversation whose session cannot be read is taken as not expiring and decided by
   * staleness alone; every other conversation of the provider is still decided.
   */
  @Test
  void oneUnreadableSessionDoesNotStopTheOtherDecisions() throws Exception {
    var armed = new AtomicBoolean();
    var inner = new InMemoryDocumentStore();
    var store =
        (com.integrallis.memory.api.store.DocumentStore)
            java.lang.reflect.Proxy.newProxyInstance(
                com.integrallis.memory.api.store.DocumentStore.class.getClassLoader(),
                new Class<?>[] {com.integrallis.memory.api.store.DocumentStore.class},
                (proxy, method, args) -> {
                  if (armed.get()
                      && method.getName().equals("get")
                      && String.valueOf(args[0]).contains("poison")) {
                    throw new IllegalStateException("cannot decode session document");
                  }
                  try {
                    return method.invoke(inner, args);
                  } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause();
                  }
                });
    var shared = new WorkingMemorySessions(store, engine);
    var memory = providerOver(shared);
    age(memory, Duration.ZERO);
    var poison = memory.scopeOf("acme/jordan/poison");
    var healthy = memory.scopeOf(ID);
    memory.turns().started(poison, java.util.UUID.randomUUID(), "p", true);
    memory.get("acme/jordan/poison").add(UserMessage.from("poisoned question"));
    Thread.ofPlatform()
        .start(
            () -> {
              memory.turns().started(healthy, java.util.UUID.randomUUID(), "h", true);
              memory.get(ID).add(UserMessage.from("healthy question, no outcome"));
            })
        .join();
    armed.set(true);
    age(memory, Duration.ofMinutes(31));

    memory.sweep();

    assertThat(Lines.of(shared, healthy, clock.instant()))
        .containsExactly("USER [failed] healthy question, no outcome");
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(1);

    armed.set(false); // readable again: staleness decides it at the next sweep
    age(memory, Duration.ofMinutes(32));
    memory.sweep();
    assertThat(Lines.of(shared, poison, clock.instant()))
        .containsExactly("USER [failed] poisoned question");
    assertThat(memory.decidedWithoutOutcome()).isEqualTo(2);
  }

  /**
   * r10 R2 backstop: a busy provider holding turns of a session it is not indexed under (however
   * that came about) is indexed at the next pass, before the gate asks, so its pending question is
   * not offered.
   */
  @Test
  void theGateRepairsABusyProviderMissingFromItsIndex() {
    var memory = provider(0);
    var other = memory.scopeOf("acme/jordan/elsewhere");
    memory.turns().started(other, java.util.UUID.randomUUID(), "o", true);
    memory.get("acme/jordan/elsewhere").add(UserMessage.from("a question elsewhere"));
    assertThat(SessionProviders.busy(sessions)).isEqualTo(1);
    // A claim on this session that never reached the index.
    memory.turns().started(SESSION, java.util.UUID.randomUUID(), "q", true);
    var stored =
        sessions.appendTurn(
            SESSION, MemoryMessage.user("unindexed question", clock.instant()), clock.instant());
    assertThat(memory.turns().claimQuestion(SESSION, stored)).isPresent();
    var repairedBefore = SessionProviders.work(sessions)[2];

    assertThat(extract()).isEmpty();
    assertThat(SessionProviders.work(sessions)[2] - repairedBefore).isEqualTo(1);
  }

  @Test
  void aCommittedWriteWhoseAcknowledgementFailsKeepsItsTurnOwned() {
    var armed = new AtomicBoolean();
    var inner = new InMemoryDocumentStore();
    var store =
        (com.integrallis.memory.api.store.DocumentStore)
            java.lang.reflect.Proxy.newProxyInstance(
                com.integrallis.memory.api.store.DocumentStore.class.getClassLoader(),
                new Class<?>[] {com.integrallis.memory.api.store.DocumentStore.class},
                (proxy, method, args) -> {
                  Object result;
                  try {
                    result = method.invoke(inner, args);
                  } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause();
                  }
                  if (method.getName().equals("put") && armed.compareAndSet(true, false)) {
                    throw new IllegalStateException(
                        "timeout waiting for the write acknowledgement");
                  }
                  return result;
                });
    var shared = new WorkingMemorySessions(store, engine);
    var memory =
        MemoryChatMemoryProvider.builder()
            .sessions(shared)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(Runnable::run)
            .build();
    var offeredDuring = new ArrayList<String>();
    Throwable thrown = null;
    try {
      AiServices.builder(Assistant.class)
          .chatModel(
              new Scripted()
                  .then(
                      request -> {
                        armed.set(true); // the answer's append commits, then reports a failure
                        return ChatResponse.builder()
                            .aiMessage(AiMessage.from("BAD: you owe 40000 euros"))
                            .build();
                      }))
          .chatMemoryProvider(memory)
          .registerListeners(capture(memory).listeners())
          .build()
          .chat(ID, "What do I owe?");
    } catch (Throwable t) {
      thrown = t;
    }
    var offered = extract(shared);
    System.out.println(
        "P14 invocation threw="
            + thrown
            + " transcript="
            + Lines.of(shared, SESSION, clock.instant())
            + " offered="
            + offered);
    assertThat(offered).noneMatch(t -> t.contains("40000"));
  }

  @Test
  void aFailedOutcomeHoldsItsTurnsUntilTheFailureIsStored() throws Exception {
    var memory = provider(0);
    var inModel = new CountDownLatch(1);
    var locked = new CountDownLatch(1);
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(
                new Scripted()
                    .then(
                        request -> {
                          inModel.countDown();
                          try {
                            locked.await();
                          } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                          }
                          throw new IllegalStateException("model timed out");
                        }))
            .chatMemoryProvider(memory)
            .registerListeners(capture(memory).listeners())
            .build();
    var caller =
        Thread.ofPlatform()
            .start(
                () ->
                    swallowing(
                        () ->
                            assistant.chat(
                                ID, "I am secretly filing for bankruptcy, draft a letter")));
    inModel.await();
    List<String> offered;
    long admitted;
    synchronized (memory.indexLock) {
      locked.countDown();
      var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (caller.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertThat(caller.getState()).isEqualTo(Thread.State.BLOCKED);
      offered = extract();
      admitted =
          sessions
              .promote(
                  SESSION,
                  EMBEDDER,
                  AdmissionSettings.defaults(),
                  MemoryGovernor.none(),
                  clock.instant(),
                  true,
                  com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
                  com.integrallis.memory.api.provenance.Trust.REPORTED,
                  com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                      "test: writes the engine directly"),
                  java.util.Map.of())
              .admitted();
    }
    caller.join();
    System.out.println(
        "P17 offered while the outcome was between settle and mark="
            + offered
            + " admitted="
            + admitted
            + " transcript="
            + lines()
            + " longTerm="
            + longTerm(engine));
    assertThat(longTerm(engine)).noneMatch(t -> t.contains("bankruptcy"));
  }

  @Test
  void aQuestionAddedAfterItsInvocationWentStaleStaysHeld() throws Exception {
    var memory = provider(0);
    age(memory, Duration.ZERO);
    Thread.ofPlatform()
        .start(
            () ->
                AiServices.builder(Streamer.class)
                    .streamingChatModel(HUNG)
                    .chatMemoryProvider(memory)
                    .registerListeners(capture(memory).listeners())
                    .build()
                    .chat("acme/jordan/other", "another conversation's hung question")
                    .onPartialResponse(token -> {})
                    .onCompleteResponse(response -> {})
                    .onError(error -> {})
                    .start())
        .join();
    var id = java.util.UUID.randomUUID();
    memory
        .turns()
        .started(SESSION, id, "my PIN is 4321", true); // the started event, on this thread
    age(memory, Duration.ofMinutes(31));
    memory.sweep(); // staleness settles it before its question arrives
    memory.get(ID).add(UserMessage.from("my PIN is 4321"));
    var pending =
        memory
            .turns()
            .isPending(
                SESSION, sessions.get(SESSION, clock.instant()).orElseThrow().messages().getLast());
    var offered = extract();
    age(memory, Duration.ofHours(6));
    memory.sweep();
    System.out.println(
        "P18 isPending="
            + pending
            + " offered="
            + offered
            + " decided="
            + memory.decidedWithoutOutcome()
            + " transcript="
            + lines());
    assertThat(offered).noneMatch(t -> t.contains("4321"));
  }

  @Test
  void aFailedOutcomeWriteStaysHeldUntilASweepPersistsIt() {
    var armed = new AtomicBoolean();
    var inner = new InMemoryDocumentStore();
    var store =
        (com.integrallis.memory.api.store.DocumentStore)
            java.lang.reflect.Proxy.newProxyInstance(
                com.integrallis.memory.api.store.DocumentStore.class.getClassLoader(),
                new Class<?>[] {com.integrallis.memory.api.store.DocumentStore.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("put") && armed.get()) {
                    throw new IllegalStateException("outcome write unavailable");
                  }
                  Object result;
                  try {
                    result = method.invoke(inner, args);
                  } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause();
                  }
                  return result;
                });
    var shared = new WorkingMemorySessions(store, engine);
    var memory =
        MemoryChatMemoryProvider.builder()
            .sessions(shared)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(Runnable::run)
            .build();
    var offeredDuring = new ArrayList<String>();
    Throwable thrown = null;
    try {
      AiServices.builder(Assistant.class)
          .chatModel(
              new Scripted()
                  .then(
                      request -> {
                        armed.set(true);
                        throw new IllegalStateException("model failed");
                      }))
          .chatMemoryProvider(memory)
          .registerListeners(capture(memory).listeners())
          .build()
          .chat(ID, "What do I owe?");
    } catch (Throwable t) {
      thrown = t;
    }
    assertThat(thrown).isNotNull();
    assertThat(extract(shared)).isEmpty();
    assertThat(memory.turns().tracks(SESSION)).isTrue();
    armed.set(false);
    age(memory, Duration.ofSeconds(2));
    memory.sweep();
    assertThat(Lines.of(shared, SESSION, clock.instant())).contains("USER [failed] What do I owe?");
    assertThat(memory.turns().tracks(SESSION)).isFalse();
    assertThat(extract(shared)).isEmpty();
  }

  @Test
  void identicalTurnValuesDoNotMergeTwoInvocationOutcomes() {
    var turns = new InvocationTurns();
    var firstId = java.util.UUID.randomUUID();
    var secondId = java.util.UUID.randomUUID();
    var first = MemoryMessage.user("same words", T0).withId("first");
    var second = MemoryMessage.user("same words", T0).withId("second");
    assertThat(first).isEqualTo(second); // value equality deliberately excludes turn ids
    turns.started(SESSION, firstId, "same words", true);
    turns.claimQuestion(SESSION, first);
    var firstOutcome = turns.settle(firstId);
    turns.started(SESSION, secondId, "same words", true);
    turns.claimQuestion(SESSION, second);
    var secondOutcome = turns.settle(secondId);
    turns.finished(secondOutcome);
    assertThat(turns.isPending(SESSION, first)).isTrue();
    assertThat(turns.isPending(SESSION, second)).isFalse();
    assertThat(firstOutcome).isNotEqualTo(secondOutcome);
    turns.finished(firstOutcome);
    assertThat(turns.hasUndecided()).isFalse();
  }
}
