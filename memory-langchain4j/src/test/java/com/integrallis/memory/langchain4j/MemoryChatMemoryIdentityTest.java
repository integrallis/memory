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
    return sessions.get(SESSION, clock.instant()).map(s -> s.messages()).orElse(List.of()).stream()
        .map(m -> m.role() + (m.isFailed() ? " [failed] " : " ") + m.content())
        .toList();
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

  // --- 2. A view belongs to the read that made it (C1, C2) --------------------------

  /**
   * C1: invocation A's guardrail reads the view and drops its rejected answer; B adds its question
   * and reads the view for its own request; A then clears and adds its view back. B's question
   * stays, nothing is stored twice, and only A's rejected answer goes.
   */
  @ParameterizedTest
  @ValueSource(ints = {0, 2, 3})
  void aClearRemovesOnlyTheTurnsOfTheViewItsCallerRead(int maxMessages) {
    var chat = provider(maxMessages).get(ID);
    chat.add(UserMessage.from("q1"));
    chat.add(AiMessage.from("a1"));
    chat.add(UserMessage.from("qA"));
    chat.add(AiMessage.from("BAD answer for A"));
    var a = new ArrayList<>(chat.messages());
    for (var it = a.listIterator(a.size()); it.hasPrevious(); ) {
      if (it.previous() instanceof AiMessage) {
        it.remove();
        break;
      }
    }
    chat.add(UserMessage.from("qB"));
    chat.messages();

    chat.clear();
    a.forEach(chat::add);
    chat.messages();

    assertThat(lines()).containsExactly("USER q1", "ASSISTANT a1", "USER qA", "USER qB");
  }

  /**
   * C2: A copies the view and replaces its tool result (compensation); B adds its question and
   * reads; A sets its copy. Only A's view is rewritten: B's question stays and nothing is stored
   * twice.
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
            ToolExecutionRequest.builder().id("c1").name("book").arguments("{}").build()));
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
            "TOOL book: rolled back",
            "USER qB");
  }

  // --- The hard rules ----------------------------------------------------------------

  /** No operation removes a turn its view did not show. */
  @Test
  void anOperationNeverRemovesATurnItsViewDidNotShow() {
    var chat = (MemoryChatMemory) provider(2).get(ID);
    for (var i = 1; i <= 4; i++) {
      chat.add(UserMessage.from("q" + i));
    }
    var view = chat.messages();
    assertThat(shape(view)).containsExactly("U(q3)", "U(q4)");

    chat.set(List.of());
    chat.clear();
    chat.messages();

    assertThat(lines()).startsWith("USER q1", "USER q2");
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

  // --- 3. A wrapper that copies messages (C5) ---------------------------------------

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

  /**
   * C5: an application's chat memory that delegates to this one and copies what {@code messages()}
   * returns; LangChain4j's guardrail removal then adds copies back. No earlier answer is marked
   * failed, nothing is stored twice, and the copies are counted and reported once.
   */
  @Test
  void aWrapperThatCopiesMessagesIsReportedAndMarksNothingElse() {
    try {
      OutputGuardrail.class.getMethod("fatalWithMessageRemoval", String.class);
    } catch (NoSuchMethodException absent) {
      org.junit.jupiter.api.Assumptions.abort("output guardrails remove messages from 1.17.0");
    }
    var memory = provider(0);
    ChatMemoryProvider copying =
        id -> {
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
                out.add(
                    message instanceof UserMessage user
                        ? UserMessage.from(user.singleText())
                        : message instanceof AiMessage ai && !ai.hasToolExecutionRequests()
                            ? AiMessage.from(ai.text())
                            : message);
              }
              return out;
            }

            @Override
            public void clear() {
              inner.clear();
            }
          };
        };
    var history = memory.get(ID);
    for (var i = 0; i < 3; i++) {
      history.add(UserMessage.from("h" + i));
      history.add(AiMessage.from("r" + i));
    }
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(answering("BAD"))
            .chatMemoryProvider(copying)
            .outputGuardrails(new RemoveBad())
            .registerListeners(capture(memory).listeners())
            .build();

    swallowing(() -> assistant.chat(ID, "question A"));
    memory.get(ID).messages();

    assertThat(lines())
        .containsExactly(
            "USER h0",
            "ASSISTANT r0",
            "USER h1",
            "ASSISTANT r1",
            "USER h2",
            "ASSISTANT r2",
            "USER [failed] question A");
    assertThat(memory.copiedMessages()).isPositive();
    assertThat(warnings).filteredOn(w -> w.contains("copies messages")).hasSize(1);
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
