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
package com.integrallis.memory.spring.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/**
 * The two seams memory-spring-ai-session uses (#446), on every supported Spring AI line, through a
 * real {@link ChatClient}: the capture advisor leaves a call another path captures, and the recall
 * advisor tells a listener what it put in front of the model once the call has returned.
 */
class CaptureHandoffAndRecallListenerTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s1");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final String ELSEWHERE = "captured-elsewhere";

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1};
        }

        @Override
        public int dimension() {
          return 1;
        }
      };

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(1),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
  private final List<String> happened = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() {
    engine.close();
  }

  /** Answers every prompt, by call or by stream, and notes that it did. */
  private final ChatModel model =
      new ChatModel() {
        private ChatResponse answer() {
          happened.add("model");
          return new ChatResponse(List.of(new Generation(new AssistantMessage("Ack."))));
        }

        @Override
        public ChatResponse call(Prompt prompt) {
          return answer();
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
          return Flux.defer(() -> Flux.just(answer()));
        }
      };

  private ConversationCaptureAdvisor capture() {
    return ConversationCaptureAdvisor.builder()
        .sessions(sessions)
        .session(SESSION)
        .capturedElsewhere(context -> context.containsKey(ELSEWHERE))
        .build();
  }

  private List<String> transcript() {
    return sessions.get(SESSION, Instant.now()).map(m -> m.messages()).orElse(List.of()).stream()
        .map(MemoryMessage::content)
        .toList();
  }

  @Test
  void aCallCapturedElsewhereIsLeftAloneAndAnyOtherIsCaptured() {
    var client = ChatClient.builder(model).defaultAdvisors(capture()).build();

    client
        .prompt()
        .user("by call, elsewhere")
        .advisors(a -> a.param(ELSEWHERE, true))
        .call()
        .content();
    client.prompt().user("by stream, elsewhere").advisors(a -> a.param(ELSEWHERE, true)).stream()
        .content()
        .blockLast();
    assertThat(transcript()).isEmpty();

    client.prompt().user("by call").call().content();
    client.prompt().user("by stream").stream().content().blockLast();
    assertThat(transcript()).containsExactly("by call", "Ack.", "by stream", "Ack.");
  }

  @Test
  void theRecallListenerHearsWhatWasInjectedOnceTheCallReturns() {
    engine.remember(
        MemoryRecord.create(
            "fave",
            JORDAN,
            MemoryType.EPISODIC,
            "Jordan's favorite board game is Ticket to Ride.",
            Map.of("authority", "HUMAN"),
            Instant.now()),
        new float[] {1});
    var heard = new CopyOnWriteArrayList<String>();
    var recall =
        MemoryRecallAdvisor.builder()
            .store(SecuredMemoryStore.withDefaults(engine))
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .listener(
                (context, scope, query, injected) -> {
                  happened.add("listener");
                  heard.add(
                      scope.segmentKey()
                          + " | "
                          + query
                          + " | "
                          + injected.stream().map(MemoryRecord::id).toList());
                })
            .build();
    var client = ChatClient.builder(model).defaultAdvisors(recall).build();

    client.prompt().user("What game do I like?").call().content();
    client.prompt().user("And by stream?").stream().content().blockLast();

    assertThat(heard)
        .containsExactly(
            JORDAN.segmentKey() + " | What game do I like? | [fave]",
            JORDAN.segmentKey() + " | And by stream? | [fave]");
    // Told after the model answered, never before.
    assertThat(happened).containsExactly("model", "listener", "model", "listener");
  }

  @Test
  void aFailingRecallListenerNeverFailsTheCall() {
    engine.remember(
        MemoryRecord.create(
            "fave",
            JORDAN,
            MemoryType.EPISODIC,
            "Jordan's favorite board game is Ticket to Ride.",
            Map.of("authority", "HUMAN"),
            Instant.now()),
        new float[] {1});
    var recall =
        MemoryRecallAdvisor.builder()
            .store(SecuredMemoryStore.withDefaults(engine))
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .listener(
                (context, scope, query, injected) -> {
                  throw new IllegalStateException("listener down");
                })
            .build();
    var client = ChatClient.builder(model).defaultAdvisors(recall).build();

    assertThat(client.prompt().user("What game do I like?").call().content()).isEqualTo("Ack.");
  }
}
