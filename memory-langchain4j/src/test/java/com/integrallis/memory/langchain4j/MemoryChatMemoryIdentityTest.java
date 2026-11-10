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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.pdf.PdfFile;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #349, round-2 review of #364: ownership is never guessed, a view belongs to the read that made
 * it, a wrapper that copies messages is recognised and reported, views do not outlive their
 * session, rebuilt messages keep their non-text parts, and the compaction summary is in the view.
 * Each case is one of the review's probes, or one of the hard rules.
 */
class MemoryChatMemoryIdentityTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final String ID = "acme/jordan/s1";
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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
  }

  private final Clock clock = new Ticking();
  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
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

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  private static ChatModel answering(String text) {
    return new ChatModel() {
      @Override
      public ChatResponse doChat(ChatRequest request) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
      }
    };
  }

  /** A model whose call waits to be released, then fails. */
  private static final class Blocking implements ChatModel {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);

    @Override
    public ChatResponse doChat(ChatRequest request) {
      entered.countDown();
      try {
        assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("model down");
    }
  }

  private List<String> lines() {
    return Lines.of(sessions, SESSION, clock.instant());
  }

  private static List<String> shape(List<ChatMessage> messages) {
    var out = new ArrayList<String>();
    for (var message : messages) {
      if (message instanceof UserMessage user) {
        out.add(
            "U("
                + (user.hasSingleText() ? user.singleText() : "parts=" + user.contents().size())
                + ")");
      } else if (message instanceof AiMessage ai) {
        out.add(
            ai.hasToolExecutionRequests()
                ? "AI-tool(" + ai.toolExecutionRequests().getFirst().id() + ")"
                : "AI(" + ai.text() + ")");
      } else if (message instanceof ToolExecutionResultMessage tool) {
        out.add("T(" + tool.id() + ")");
      } else if (message instanceof SystemMessage system) {
        out.add("S(" + system.text() + ")");
      }
    }
    return out;
  }

  // --- 1. Ownership is never guessed (F1) -----------------------------------------

  /**
   * F1: while invocation A waits in its model call, another service on the same conversation
   * without the listener adds its question and answer, and the application adds a note itself. A
   * then fails: only A's question is marked; the others belong to no invocation.
   */
  @Test
  void aFailureMarksOnlyTheInvocationsOwnTurns() throws Exception {
    var memory = provider(0);
    var model = new Blocking();
    var a =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .registerListeners(capture(memory).listeners())
            .build();
    var c =
        AiServices.builder(Assistant.class)
            .chatModel(answering("C's answer"))
            .chatMemoryProvider(memory)
            .build();

    var first = Thread.ofPlatform().start(() -> swallowing(() -> a.chat(ID, "question A")));
    assertThat(model.entered.await(10, TimeUnit.SECONDS)).isTrue();
    Thread.ofPlatform().start(() -> c.chat(ID, "question C")).join();
    Thread.ofPlatform()
        .start(() -> memory.get(ID).add(AiMessage.from("app note added directly")))
        .join();
    model.release.countDown();
    first.join();

    assertThat(lines())
        .containsExactly(
            "USER [failed] question A",
            "USER question C",
            "ASSISTANT C's answer",
            "ASSISTANT app note added directly");
  }

  private static void swallowing(Runnable call) {
    try {
      call.run();
    } catch (RuntimeException expected) {
      // The outcome under test is what working memory holds.
    }
  }

  // --- 2. clear() never removes; within an invocation it acts at the outcome (N1-N3) ------

  private static boolean removalSupported() {
    try {
      OutputGuardrail.class.getMethod("fatalWithMessageRemoval", String.class);
      return true;
    } catch (NoSuchMethodException absent) {
      return false;
    }
  }

  /**
   * A provider that hands out this library's memory unchanged, running {@code afterClear} once,
   * right after the first {@code clear()}: between LangChain4j's clear and its re-adds.
   */
  private static ChatMemoryProvider pausingAfterClear(
      MemoryChatMemoryProvider memory, Runnable afterClear) {
    var ran = new java.util.concurrent.atomic.AtomicBoolean();
    return id -> {
      var inner = memory.get(id);
      return new ChatMemory() {
        @Override
        public Object id() {
          return inner.id();
        }

        @Override
        public void add(ChatMessage message) {
          inner.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
          return inner.messages();
        }

        @Override
        public void clear() {
          inner.clear();
          if (ran.compareAndSet(false, true)) {
            afterClear.run();
          }
        }
      };
    };
  }

  private static void onAnotherThread(Runnable body) {
    try {
      Thread.ofPlatform().start(body).join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /**
   * N3: invocation X's guardrail reads, clears and adds back its view; invocation Y asks between
   * X's clear and its re-adds. Y's model is sent the whole history (finding 1: it was sent none),
   * nothing is removed, only X's rejected answer is hidden, at X's outcome, and Y's question, even
   * one with the words of an earlier question, is a turn of its own.
   */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"question Y, false", "yes, false", "yes, true"})
  void anInvocationBetweenAClearAndItsReaddsSeesTheWholeHistory(String asked, boolean yFails) {
    org.junit.jupiter.api.Assumptions.assumeTrue(removalSupported(), "removal from 1.17.0");
    var memory = provider(0);
    var capture = capture(memory);
    var history = memory.get(ID);
    history.add(UserMessage.from("yes"));
    history.add(AiMessage.from("ok"));
    history.add(UserMessage.from("q2"));
    history.add(AiMessage.from("a2"));
    var ySaw = new CopyOnWriteArrayList<List<String>>();
    ChatModel yModel =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            ySaw.add(shape(request.messages()));
            if (yFails) {
              throw new IllegalStateException("model down");
            }
            return ChatResponse.builder().aiMessage(AiMessage.from("Y's answer")).build();
          }
        };
    var y =
        AiServices.builder(Assistant.class)
            .chatModel(yModel)
            .chatMemoryProvider(memory)
            .registerListeners(capture.listeners())
            .build();
    var x =
        AiServices.builder(Assistant.class)
            .chatModel(answering("BAD for X"))
            .chatMemoryProvider(
                pausingAfterClear(
                    memory, () -> onAnotherThread(() -> swallowing(() -> y.chat(ID, asked)))))
            .outputGuardrails(new RemoveBad())
            .registerListeners(capture.listeners())
            .build();

    swallowing(() -> x.chat(ID, "qX"));

    assertThat(ySaw).hasSize(1);
    assertThat(ySaw.getFirst()).startsWith("U(yes)", "AI(ok)", "U(q2)", "AI(a2)", "U(qX)");
    assertThat(ySaw.getFirst().getLast()).isEqualTo("U(" + asked + ")");
    var expected =
        new ArrayList<>(
            List.of(
                "USER yes",
                "ASSISTANT ok",
                "USER q2",
                "ASSISTANT a2",
                "USER [failed] qX",
                "ASSISTANT [failed] [hidden] BAD for X"));
    if (yFails) {
      expected.add("USER [failed] " + asked);
    } else {
      expected.add("USER " + asked);
      expected.add("ASSISTANT Y's answer");
    }
    assertThat(lines()).containsExactlyElementsOf(expected);
    assertThat(memory.copiedMessages()).isZero();
  }

  /**
   * N3c: a plain add with the words of an earlier question, on another thread, between an
   * invocation's clear and its re-adds, is a new turn; equality is never used outside the
   * invocation's own clear and re-add.
   */
  @Test
  void aMessageAddedBetweenAClearAndItsReaddsIsANewTurn() {
    org.junit.jupiter.api.Assumptions.assumeTrue(removalSupported(), "removal from 1.17.0");
    var memory = provider(0);
    var history = memory.get(ID);
    history.add(UserMessage.from("yes"));
    history.add(AiMessage.from("ok"));
    var x =
        AiServices.builder(Assistant.class)
            .chatModel(answering("BAD"))
            .chatMemoryProvider(
                pausingAfterClear(
                    memory,
                    () -> onAnotherThread(() -> memory.get(ID).add(UserMessage.from("yes")))))
            .outputGuardrails(new RemoveBad())
            .registerListeners(capture(memory).listeners())
            .build();

    swallowing(() -> x.chat(ID, "qX"));

    assertThat(lines())
        .containsExactly(
            "USER yes",
            "ASSISTANT ok",
            "USER [failed] qX",
            "ASSISTANT [failed] [hidden] BAD",
            "USER yes");
    assertThat(shape(memory.get(ID).messages())).containsExactly("U(yes)", "AI(ok)", "U(yes)");
    assertThat(memory.copiedMessages()).isZero();
  }

  /**
   * N1: {@code clear()} with no invocation on the thread hides the whole conversation, however it
   * was read: (b) on a thread that never read it, (c) after turns were added elsewhere since this
   * thread read it, (d) beyond a message window. Nothing is removed, the system message stays, and
   * {@code forget()} erases.
   */
  @ParameterizedTest
  @ValueSource(strings = {"b", "c", "d"})
  void aClearWithNoInvocationHidesTheWholeConversation(String variant) {
    var memory = provider(variant.equals("d") ? 2 : 0);
    var chat = (MemoryChatMemory) memory.get(ID);
    chat.add(SystemMessage.from("Be brief."));
    chat.add(UserMessage.from("q0"));
    chat.add(AiMessage.from("a0"));
    chat.messages();
    if (variant.equals("c")) {
      onAnotherThread(
          () -> {
            chat.add(UserMessage.from("q1"));
            chat.add(AiMessage.from("a1"));
          });
    } else {
      chat.add(UserMessage.from("q1"));
      chat.add(AiMessage.from("a1"));
    }

    if (variant.equals("b")) {
      onAnotherThread(chat::clear);
    } else {
      chat.clear();
    }

    assertThat(shape(chat.messages())).containsExactly("S(Be brief.)");
    var seen = new ArrayList<List<String>>();
    onAnotherThread(() -> seen.add(shape(chat.messages())));
    assertThat(seen.getFirst()).containsExactly("S(Be brief.)");
    assertThat(lines())
        .containsExactly(
            "SYSTEM Be brief.",
            "USER [hidden] q0",
            "ASSISTANT [hidden] a0",
            "USER [hidden] q1",
            "ASSISTANT [hidden] a1");

    chat.forget();
    assertThat(lines()).isEmpty();
  }

  /**
   * C2: a {@code set} rewrites only the view that issued its objects: B's question stays, the
   * replaced tool result is hidden with the replacement after it, and nothing is removed.
   */
  @ParameterizedTest
  @ValueSource(ints = {0, 2, 3})
  void aSetRewritesOnlyTheViewThatIssuedItsMessages(int maxMessages) {
    var chat = (MemoryChatMemory) provider(maxMessages).get(ID);
    chat.add(UserMessage.from("q1"));
    chat.add(AiMessage.from("a1"));
    chat.add(UserMessage.from("book it"));
    chat.add(
        AiMessage.from(
            ToolExecutionRequest.builder()
                .id("c1")
                .name("book")
                .arguments("{\"flight\":\"TP1351\",\"seat\":\"12A\"}")
                .build()));
    chat.add(ToolExecutionResultMessage.from("c1", "book", "booked"));
    var a = new ArrayList<>(chat.messages());
    for (var i = 0; i < a.size(); i++) {
      if (a.get(i) instanceof ToolExecutionResultMessage) {
        a.set(i, ToolExecutionResultMessage.from("c1", "book", "rolled back"));
      }
    }
    chat.add(UserMessage.from("qB"));
    chat.messages();

    chat.set(a);

    assertThat(lines())
        .containsExactly(
            "USER q1",
            "ASSISTANT a1",
            "USER book it",
            "ASSISTANT ",
            "TOOL [hidden] book: booked",
            "TOOL book: rolled back",
            "USER qB");
  }

  // --- The hard rules ----------------------------------------------------------------

  /** No operation removes a turn: a set and a clear leave every turn stored. */
  @Test
  void noOperationRemovesATurn() {
    var chat = (MemoryChatMemory) provider(2).get(ID);
    for (var i = 1; i <= 4; i++) {
      chat.add(UserMessage.from("q" + i));
    }
    var view = chat.messages();
    assertThat(shape(view)).containsExactly("U(q3)", "U(q4)");

    chat.set(List.of());
    chat.clear();
    chat.messages();

    assertThat(lines())
        .containsExactly(
            "USER [hidden] q1", "USER [hidden] q2", "USER [hidden] q3", "USER [hidden] q4");
  }

  /** Adding back an object already stored, or a view's object, stores nothing again. */
  @Test
  void anObjectAlreadyStoredIsNeverAppendedAgain() {
    var chat = provider(0).get(ID);
    var question = UserMessage.from("hello");
    chat.add(question);
    chat.add(question);
    var view = chat.messages();
    view.forEach(chat::add);
    chat.add(question);

    assertThat(lines()).containsExactly("USER hello");
  }

  /**
   * What is kept for a turn (tool calls, image parts) stays while the turn does, hidden or not
   * (finding 2, N5): a direct clear hides them, adding the objects back shows them again, rebuilt
   * whole, with a new turn added in between.
   */
  @Test
  void aHiddenTurnKeepsItsToolCallsAndParts() {
    var chat = provider(0).get(ID);
    chat.add(
        UserMessage.from(
            TextContent.from("what is this?"),
            ImageContent.from(
                Image.builder().url(URI.create("https://example.com/cat.png")).build())));
    chat.add(
        AiMessage.from(
            ToolExecutionRequest.builder()
                .id("call-1")
                .name("lookup")
                .arguments("{\"query\":\"cat\",\"limit\":3}")
                .build()));
    chat.add(ToolExecutionResultMessage.from("call-1", "lookup", "a cat"));
    chat.add(AiMessage.from("BAD"));
    var xs = new ArrayList<>(chat.messages());
    xs.removeLast();

    onAnotherThread(chat::clear);
    onAnotherThread(() -> chat.add(UserMessage.from("question Y")));
    xs.forEach(chat::add);

    var view = chat.messages();
    assertThat(shape(view))
        .containsExactly("U(parts=2)", "AI-tool(call-1)", "T(call-1)", "U(question Y)");
    var image = (ImageContent) ((UserMessage) view.getFirst()).contents().get(1);
    assertThat(image.image().url()).isEqualTo(URI.create("https://example.com/cat.png"));
    var request = ((AiMessage) view.get(1)).toolExecutionRequests().getFirst();
    assertThat(request.arguments()).isEqualTo("{\"query\":\"cat\",\"limit\":3}");
    assertThat(((ToolExecutionResultMessage) view.get(2)).toolName()).isEqualTo("lookup");
  }

  // --- 3. A wrapper that copies messages (C5, N4) ------------------------------------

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

  /** An application's chat memory that delegates to this one and copies every message it reads. */
  private static ChatMemoryProvider copying(MemoryChatMemoryProvider memory) {
    return id -> {
      var inner = memory.get(id);
      return new ChatMemory() {
        @Override
        public Object id() {
          return inner.id();
        }

        @Override
        public void add(ChatMessage message) {
          inner.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
          var out = new ArrayList<ChatMessage>();
          for (var message : inner.messages()) {
            if (message instanceof UserMessage user) {
              out.add(UserMessage.from(user.singleText()));
            } else if (message instanceof AiMessage ai && !ai.hasToolExecutionRequests()) {
              out.add(AiMessage.from(ai.text()));
            } else if (message instanceof SystemMessage system) {
              out.add(SystemMessage.from(system.text()));
            } else {
              out.add(message);
            }
          }
          return out;
        }

        @Override
        public void clear() {
          inner.clear();
        }
      };
    };
  }

  /**
   * C5 and N4: a wrapper that copies every message, system messages and the compaction summary note
   * included, under LangChain4j's guardrail removal. The copied note never replaces the system
   * message and is never stored, no earlier turn is marked or hidden, nothing is stored twice, the
   * rejected answer is hidden, and the copies are counted and reported once.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aWrapperThatCopiesMessagesIsReportedAndChangesNothingElse(boolean summarized) {
    org.junit.jupiter.api.Assumptions.assumeTrue(removalSupported(), "removal from 1.17.0");
    var memory = provider(0);
    var history = memory.get(ID);
    for (var i = 0; i < (summarized ? 10 : 3); i++) {
      history.add(UserMessage.from("h" + i + (summarized ? " " + "z".repeat(400) : "")));
      history.add(AiMessage.from("r" + i));
    }
    if (summarized) {
      sessions.update(SESSION, clock.instant(), m -> m.withMaxTokens(500));
      sessions.extractAndStage(SESSION, (messages, now) -> List.of(), clock.instant());
      assertThat(
              sessions.compact(
                  SESSION, (texts, instruction) -> "ten questions", 2, clock.instant()))
          .isPositive();
    }
    var seen = new CopyOnWriteArrayList<List<String>>();
    ChatModel bad =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            seen.add(shape(request.messages()));
            return ChatResponse.builder().aiMessage(AiMessage.from("BAD")).build();
          }
        };
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(bad)
            .chatMemoryProvider(copying(memory))
            .systemMessageProvider(id -> "Be brief.")
            .outputGuardrails(new RemoveBad())
            .registerListeners(capture(memory).listeners())
            .build();

    swallowing(() -> assistant.chat(ID, "question A"));

    var after = lines();
    assertThat(after.getFirst()).isEqualTo("SYSTEM Be brief.");
    assertThat(after).noneMatch(line -> line.contains(MemoryChatMemory.SUMMARY_NOTE_MARKER));
    assertThat(after).doesNotHaveDuplicates();
    assertThat(after.subList(0, after.size() - 2)).noneMatch(line -> line.contains("["));
    assertThat(after.subList(after.size() - 2, after.size()))
        .containsExactly("USER [failed] question A", "ASSISTANT [failed] [hidden] BAD");
    if (summarized) {
      assertThat(seen.getFirst())
          .startsWith("S(Be brief.)", "S(" + MemoryChatMemory.SUMMARY_NOTE + "ten questions)");
      assertThat(shape(memory.get(ID).messages()))
          .startsWith("S(Be brief.)", "S(" + MemoryChatMemory.SUMMARY_NOTE + "ten questions)");
    }
    assertThat(memory.copiedMessages()).isPositive();
    assertThat(warnings).filteredOn(w -> w.contains("copies messages")).hasSize(1);
  }

  // --- One lock, pinned views, large parts (N6-N8) ----------------------------------

  /**
   * N6: a view in use by a running invocation is pinned: 1,030 other conversations read between its
   * read and its clear do not evict it, and its re-adds store nothing twice.
   */
  @Test
  void aRunningInvocationsViewIsPinned() {
    org.junit.jupiter.api.Assumptions.assumeTrue(removalSupported(), "removal from 1.17.0");
    var memory = provider(0);
    var history = memory.get(ID);
    history.add(UserMessage.from("q1"));
    history.add(AiMessage.from("a1"));
    var x =
        AiServices.builder(Assistant.class)
            .chatModel(answering("BAD"))
            .chatMemoryProvider(
                pausingAfterClear(
                    memory,
                    () -> {
                      for (var i = 0; i < MemoryChatMemoryProvider.CONVERSATIONS + 6; i++) {
                        memory.get("acme/jordan/other" + i).messages();
                      }
                    }))
            .outputGuardrails(new RemoveBad())
            .registerListeners(capture(memory).listeners())
            .build();

    swallowing(() -> x.chat(ID, "qA"));

    assertThat(lines())
        .containsExactly(
            "USER q1", "ASSISTANT a1", "USER [failed] qA", "ASSISTANT [failed] [hidden] BAD");
    assertThat(memory.conversationsViewed())
        .isLessThanOrEqualTo(MemoryChatMemoryProvider.CONVERSATIONS);
  }

  /**
   * N7: an application holding the session's lock ({@code serialized}) calls the memory while
   * another thread calls it too: one lock, reentrant, so neither deadlocks.
   */
  @Test
  void callingTheMemoryInsideTheSessionsLockCannotDeadlock() throws Exception {
    var chat = provider(0).get(ID);
    chat.add(UserMessage.from("seed"));
    var holding = new CountDownLatch(1);
    var otherStarted = new CountDownLatch(1);
    var a =
        Thread.ofPlatform()
            .daemon()
            .start(
                () ->
                    sessions.serialized(
                        SESSION,
                        () -> {
                          holding.countDown();
                          try {
                            otherStarted.await(5, TimeUnit.SECONDS);
                            Thread.sleep(200);
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                          chat.add(UserMessage.from("from A inside serialized"));
                          chat.messages();
                          return null;
                        }));
    assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();
    var b =
        Thread.ofPlatform()
            .daemon()
            .start(
                () -> {
                  otherStarted.countDown();
                  chat.add(UserMessage.from("from B"));
                  chat.messages();
                });
    a.join(5000);
    b.join(5000);

    assertThat(a.isAlive()).isFalse();
    assertThat(b.isAlive()).isFalse();
    assertThat(java.lang.management.ManagementFactory.getThreadMXBean().findDeadlockedThreads())
        .isNull();
    assertThat(lines())
        .containsExactly("USER seed", "USER from A inside serialized", "USER from B");
  }

  /**
   * One lock: every operation takes the session's lock, so an application can make several calls
   * one step. A read on another thread waits for the step and sees both of its turns, never one.
   */
  @Test
  void aReadWaitsForAStepTakenUnderTheSessionsLock() throws Exception {
    var chat = provider(0).get(ID);
    var firstAdded = new CountDownLatch(1);
    var step =
        Thread.ofPlatform()
            .start(
                () ->
                    sessions.serialized(
                        SESSION,
                        () -> {
                          chat.add(UserMessage.from("question"));
                          firstAdded.countDown();
                          try {
                            Thread.sleep(300);
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                          chat.add(AiMessage.from("answer"));
                          return null;
                        }));
    assertThat(firstAdded.await(5, TimeUnit.SECONDS)).isTrue();
    var seen = new ArrayList<List<String>>();
    onAnotherThread(() -> seen.add(shape(chat.messages())));
    step.join(5000);

    assertThat(seen.getFirst()).containsExactly("U(question)", "AI(answer)");
  }

  /**
   * One lock: threads adding, reading and adding back what they read on one conversation store each
   * new message exactly once. Without the session's lock around each operation the views'
   * bookkeeping races, and objects added back are stored again.
   */
  @Test
  void concurrentReadsAndReaddsStoreEachMessageOnce() throws Exception {
    var memory = provider(0);
    var threads = new ArrayList<Thread>();
    var failures = new CopyOnWriteArrayList<Throwable>();
    var go = new CountDownLatch(1);
    for (var t = 0; t < 6; t++) {
      var n = t;
      threads.add(
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      go.await();
                      var chat = memory.get(ID);
                      for (var i = 0; i < 100; i++) {
                        chat.add(UserMessage.from("t" + n + "-" + i));
                        chat.messages().forEach(chat::add);
                      }
                    } catch (Throwable failure) {
                      failures.add(failure);
                    }
                  }));
    }
    go.countDown();
    for (var thread : threads) {
      thread.join(60_000);
    }

    assertThat(failures).isEmpty();
    assertThat(lines()).hasSize(6 * 100).doesNotHaveDuplicates();
  }

  /**
   * N8: a 4 MB image is kept as a session attachment, so 60 appends after it do not rewrite it (the
   * session's own data stays small) and stay fast; it counts toward the view's budget, so it leaves
   * the view; it is rebuilt whole while in view; and it is deleted with the session.
   */
  @Test
  void aLargeImageIsKeptOutOfLineBudgetedAndErased() throws Exception {
    var random = new java.util.Random(1);
    var alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    var data = new StringBuilder(4_000_000);
    for (var i = 0; i < 4_000_000; i++) {
      data.append(alphabet.charAt(random.nextInt(64)));
    }
    var base64 = data.toString();
    var memory = provider(0);
    var chat = memory.get(ID);
    chat.add(
        UserMessage.from(
            TextContent.from("what is this?"), ImageContent.from(base64, "image/png")));
    var first = chat.messages();
    assertThat(first).hasSize(1);
    var rebuilt = (ImageContent) ((UserMessage) first.getFirst()).contents().get(1);
    assertThat(rebuilt.image().base64Data()).isEqualTo(base64);
    assertThat(memory.oversizedWindows()).isEqualTo(1);

    var started = System.nanoTime();
    for (var i = 0; i < 30; i++) {
      chat.add(UserMessage.from("q" + i));
      chat.add(AiMessage.from("a" + i));
    }
    var elapsedMs = (System.nanoTime() - started) / 1_000_000;

    var session = sessions.get(SESSION, clock.instant()).orElseThrow();
    assertThat(session.data().values().stream().mapToLong(String::length).sum()).isLessThan(1_000);
    assertThat(elapsedMs).isLessThan(5_000);
    assertThat(shape(chat.messages())).doesNotContain("U(parts=2)").last().isEqualTo("AI(a29)");
    var id =
        java.util.HexFormat.of()
            .formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(base64.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertThat(sessions.attachment(SESSION, id)).contains(base64);

    sessions.erase(MemoryScope.of("acme", "jordan"), clock.instant());

    assertThat(sessions.attachment(SESSION, id)).isEmpty();
  }

  // --- 4. Views do not outlive their session (V1) ------------------------------------

  /**
   * V1: after the segment is erased, no view of its conversations is kept, so no erased text is
   * either; and across 2,000 conversations the views kept stay bounded.
   */
  @Test
  void erasingASegmentDropsItsViewsAndViewsStayBounded() {
    var memory = provider(0);
    for (var i = 0; i < 2000; i++) {
      var chat = memory.get("acme/jordan/c" + i);
      chat.add(UserMessage.from("secret " + i));
      chat.messages();
    }
    assertThat(memory.conversationsViewed())
        .isLessThanOrEqualTo(MemoryChatMemoryProvider.CONVERSATIONS);

    sessions.erase(MemoryScope.of("acme", "jordan"), clock.instant());

    assertThat(memory.conversationsViewed()).isZero();
  }

  /** Forgetting and clearing a session through working memory drop its views too. */
  @Test
  void aSessionThatLeavesTakesItsViews() {
    var memory = provider(0);
    var chat = memory.get(ID);
    chat.add(UserMessage.from("secret"));
    chat.messages();
    assertThat(memory.existingView(SESSION)).isNotNull();

    sessions.delete(SESSION, clock.instant());

    assertThat(memory.existingView(SESSION)).isNull();
  }

  // --- 5. Non-text parts are kept (V3) ------------------------------------------------

  /** V3: an image and a PDF survive a fresh view and a restart. */
  @Test
  void aMessagesImagesAndFilesAreRebuilt() {
    var memory = provider(0);
    var chat = memory.get(ID);
    chat.add(
        UserMessage.from(
            "jordan",
            List.<Content>of(
                TextContent.from("what is in this picture?"),
                ImageContent.from(
                    Image.builder().url(URI.create("https://example.com/cat.png")).build(),
                    ImageContent.DetailLevel.HIGH),
                PdfFileContent.from(
                    PdfFile.builder()
                        .base64Data("JVBERi0=")
                        .mimeType("application/pdf")
                        .build()))));
    chat.add(AiMessage.from("a cat"));

    for (var view : List.of(chat.messages(), provider(0).get(ID).messages())) {
      var user = (UserMessage) view.getFirst();
      assertThat(user.name()).isEqualTo("jordan");
      assertThat(user.contents()).hasSize(3);
      var image = (ImageContent) user.contents().get(1);
      assertThat(image.image().url()).isEqualTo(URI.create("https://example.com/cat.png"));
      assertThat(image.detailLevel()).isEqualTo(ImageContent.DetailLevel.HIGH);
      var pdf = (PdfFileContent) user.contents().get(2);
      assertThat(pdf.pdfFile().base64Data()).isEqualTo("JVBERi0=");
      assertThat(pdf.pdfFile().mimeType()).isEqualTo("application/pdf");
    }
  }

  /** A content type that could not be rebuilt is refused at add time, not dropped. */
  @Test
  void aContentTypeThatCannotBeKeptIsRefused() {
    var chat = provider(0).get(ID);
    Content unknown =
        new Content() {
          @Override
          public dev.langchain4j.data.message.ContentType type() {
            return dev.langchain4j.data.message.ContentType.TEXT;
          }
        };

    assertThatThrownBy(() -> chat.add(UserMessage.from(List.of(TextContent.from("hi"), unknown))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("cannot keep");
    assertThat(lines()).isEmpty();
  }

  // --- 7. The compaction summary is in the view (T1) ---------------------------------

  /** T1: after compaction folds earlier turns, the view leads with their summary as a note. */
  @Test
  void theViewLeadsWithTheCompactionSummary() {
    var memory = provider(0);
    var chat = memory.get(ID);
    for (var i = 0; i < 10; i++) {
      chat.add(UserMessage.from("q" + i + " " + "z".repeat(400)));
      chat.add(AiMessage.from("a" + i));
    }
    sessions.update(SESSION, clock.instant(), m -> m.withMaxTokens(500));
    sessions.extractAndStage(SESSION, (messages, now) -> List.of(), clock.instant());
    var folded =
        sessions.compact(
            SESSION, (texts, instruction) -> "the user asked ten questions", 2, clock.instant());
    assertThat(folded).isPositive();
    // LangChain4j adds its system message at every invocation; compaction folds whatever leads
    // the transcript, so the system message is added after it here, as the next call would.
    chat.add(SystemMessage.from("Be brief."));

    var view = shape(chat.messages());

    assertThat(view.get(0)).isEqualTo("S(Be brief.)");
    assertThat(view.get(1))
        .isEqualTo("S(" + MemoryChatMemory.SUMMARY_NOTE + "the user asked ten questions)");
    assertThat(lines()).noneMatch(line -> line.contains("the user asked ten questions"));
  }

  /** The summary note handed out and added back is not stored as a message. */
  @Test
  void theSummaryNoteIsNeverStored() {
    var memory = provider(0);
    var chat = memory.get(ID);
    for (var i = 0; i < 10; i++) {
      chat.add(UserMessage.from("q" + i + " " + "z".repeat(400)));
    }
    sessions.update(SESSION, clock.instant(), m -> m.withMaxTokens(500));
    sessions.extractAndStage(SESSION, (messages, now) -> List.of(), clock.instant());
    sessions.compact(SESSION, (texts, instruction) -> "summary", 2, clock.instant());
    var view = chat.messages();

    view.forEach(chat::add);

    assertThat(lines()).noneMatch(line -> line.startsWith("SYSTEM"));
  }

  /** The messages marked by a failed invocation are its own only (F1, the shape check). */
  @Test
  void nothingAddedOutsideAnInvocationIsAttributedToIt() {
    var memory = provider(0);
    memory.get(ID).add(UserMessage.from("app question"));
    memory.get(ID).add(AiMessage.from("app answer"));

    assertThat(memory.unattributedQuestions()).isEqualTo(1);
    assertThat(lines()).allMatch(line -> !line.contains("[failed]"));
    assertThat(MemoryMessage.Role.USER).isNotNull();
  }
}
