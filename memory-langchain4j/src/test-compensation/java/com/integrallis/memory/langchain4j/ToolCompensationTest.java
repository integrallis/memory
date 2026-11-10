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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #349, review of #359: LangChain4j (1.17.0+) rewrites a compensated tool's result with {@code set}
 * on a copy of {@code messages()} ({@code ToolService.java} 1.17.2 {@code :682-700}, 1.23.0 {@code
 * :1594}). The rewrite acts on the view: earlier turns outside it stay, the rolled-back result
 * takes its place after its request, and the failed invocation's every turn is marked. Compiled
 * only for LangChain4j 1.17.0 and later, where {@code @CompensateFor} exists.
 */
class ToolCompensationTest {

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

  @AfterEach
  void tearDown() {
    engine.close();
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  private static final class Scripted implements ChatModel {
    final Deque<Function<ChatRequest, ChatResponse>> steps = new ArrayDeque<>();
    final List<ChatRequest> requests = new CopyOnWriteArrayList<>();

    Scripted answer(String text) {
      steps.add(request -> ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
      return this;
    }

    Scripted fail() {
      steps.add(
          request -> {
            throw new IllegalStateException("model down");
          });
      return this;
    }

    Scripted callTool(String id, String name) {
      steps.add(
          request ->
              ChatResponse.builder()
                  .aiMessage(
                      AiMessage.from(
                          ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build()))
                  .build());
      return this;
    }

    @Override
    public ChatResponse doChat(ChatRequest request) {
      requests.add(request);
      return steps.remove().apply(request);
    }
  }

  /** Books a seat, compensated when paying fails. */
  public static final class Travel {
    @Tool("Books a seat")
    public String book() {
      return "booked";
    }

    @CompensateFor("book")
    public void unbook() {}

    @Tool("Pays")
    public String pay() {
      throw new IllegalStateException("card declined");
    }
  }

  private List<String> lines() {
    return sessions.get(SESSION, clock.instant()).map(s -> s.messages()).orElse(List.of()).stream()
        .map(m -> m.role() + (m.isFailed() ? " [failed] " : " ") + m.content())
        .toList();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 4})
  void aCompensatedToolIsRewrittenWithinTheViewAndTheFailedInvocationIsMarked(int maxMessages) {
    var builder =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(Runnable::run);
    if (maxMessages > 0) {
      builder.maxMessages(maxMessages);
    }
    var memory = builder.build();
    var capture =
        ConversationCaptureListener.builder()
            .chatMemory(memory)
            .clock(clock)
            .executor(Runnable::run)
            .build();
    var model =
        new Scripted()
            .answer("ok")
            .answer("a2")
            .answer("a3")
            .callTool("c1", "book")
            .callTool("c2", "pay")
            .fail();
    var assistant =
        AiServices.builder(Assistant.class)
            .chatModel(model)
            .chatMemoryProvider(memory)
            .tools(new Travel())
            .compensateOnToolErrors(true)
            .registerListeners(capture.listeners())
            .build();
    assistant.chat(ID, "yes");
    assistant.chat(ID, "q2");
    assistant.chat(ID, "q3");

    try {
      assistant.chat(ID, "yes");
    } catch (RuntimeException expected) {
      // The model fails after the tools, as scripted.
    }

    var lines = lines();
    assertThat(lines.subList(0, 6))
        .containsExactly(
            "USER yes", "ASSISTANT ok", "USER q2", "ASSISTANT a2", "USER q3", "ASSISTANT a3");
    assertThat(lines.subList(6, lines.size())).allMatch(line -> line.contains(" [failed] "));
    assertThat(lines.get(6)).isEqualTo("USER [failed] yes");
    assertThat(lines.get(8)).startsWith("TOOL [failed] book: ").contains("rolled back");
  }
}
