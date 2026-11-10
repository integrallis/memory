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

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * #349, round-6 review of #364 (G5): the user cancels a stream (a stop button). LangChain4j 1.23.0
 * observes the cancellation and reports it as an outcome ({@code AiServiceStreamingResponseHandler}
 * 1.23.0 {@code :259-286}); 1.17.2 passes the model's handle through and reports nothing (its
 * {@code AiServiceStreamingResponseHandler} has no cancellation path). One rule decides either way,
 * in either capture mode, after the outcome or after the staleness bound: the question is kept,
 * marked failed (#296), and never offered to extraction. Compiled for 1.17.0+, where {@code
 * StreamingHandle} exists.
 */
class StreamCancelTest {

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

  interface Streamer {
    TokenStream chat(
        @MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  private List<String> extract() {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.content()));
          return messages.stream().map(m -> ExtractedMemory.semantic(m.content())).toList();
        },
        clock.instant());
    return offered;
  }

  @ParameterizedTest
  @CsvSource({"default, 31", "PER_EVENT, 31", "default, 180", "PER_EVENT, 180"})
  void aCancelledStreamIsDecidedTheSameWayInEveryMode(String mode, long minutes) throws Exception {
    var memory =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .clock(clock)
            .executor(Runnable::run)
            .build();
    memory.turns().ticker(System::nanoTime);
    var builder =
        ConversationCaptureListener.builder()
            .chatMemory(memory)
            .clock(clock)
            .executor(Runnable::run);
    if (!mode.equals("default")) {
      builder.mode(ConversationCaptureListener.Mode.valueOf(mode));
    }
    var listener = builder.build();
    var cancelled = new AtomicBoolean();
    var partialSeen = new CountDownLatch(1);
    StreamingChatModel model =
        new StreamingChatModel() {
          @Override
          public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            StreamingHandle handle =
                new StreamingHandle() {
                  @Override
                  public void cancel() {
                    cancelled.set(true);
                  }

                  @Override
                  public boolean isCancelled() {
                    return cancelled.get();
                  }
                };
            Thread.ofPlatform()
                .start(
                    () ->
                        handler.onPartialResponse(
                            new PartialResponse("Sure, for Madrid you"),
                            new PartialResponseContext(handle)));
          }
        };
    AiServices.builder(Streamer.class)
        .streamingChatModel(model)
        .chatMemoryProvider(memory)
        .registerListeners(listener.listeners())
        .build()
        .chat(ID, "I am moving to Madrid next month, what should I pack?")
        .onPartialResponseWithContext(
            (partial, context) -> {
              context.streamingHandle().cancel();
              partialSeen.countDown();
            })
        .onCompleteResponse(response -> {})
        .onError(error -> {})
        .start();
    assertThat(partialSeen.await(5, TimeUnit.SECONDS)).isTrue();
    Thread.sleep(200);
    assertThat(cancelled).isTrue();
    assertThat(extract()).isEmpty();

    var offset = Duration.ofMinutes(minutes).toNanos(); // past the bound, or past the tombstone age
    memory.turns().ticker(() -> System.nanoTime() + offset);

    assertThat(extract()).isEmpty();
    var lines = Lines.of(sessions, SESSION, clock.instant());
    assertThat(lines)
        .containsExactly("USER [failed] I am moving to Madrid next month, what should I pack?");
  }
}
