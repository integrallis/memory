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
package com.integrallis.memory.spring.ai.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.tool.SessionRecallTools;

/**
 * #443: {@code conversation_search} answered with keyword matches first, exactly as Spring AI's
 * reference answers them, then the messages nearest the keywords by embedding, within the query's
 * message-type, time and page limits.
 */
class SemanticSearchSessionRepositoryTest {

  /**
   * A concept embedder: each word lights the dimension of its concept, so "invoice" and "bill" are
   * one concept and "rainy" another. Deterministic, with no model weights; it stands for an
   * embedding model's notion of relatedness, which is what the semantic channel relies on.
   */
  static Embedder conceptEmbedder() {
    var concepts =
        Map.of(
            "invoice",
            0,
            "invoices",
            0,
            "bill",
            0,
            "billing",
            0,
            "payment",
            0,
            "rainy",
            1,
            "rain",
            1,
            "weather",
            1,
            "locker",
            2,
            "code",
            2);
    return new Embedder() {
      @Override
      public float[] embed(String text) {
        var vector = new float[4];
        for (var word : text.toLowerCase(Locale.ROOT).split("[^a-z]+")) {
          var concept = concepts.get(word);
          if (concept != null) {
            vector[concept] += 1;
          }
        }
        return vector;
      }

      @Override
      public int dimension() {
        return 4;
      }
    };
  }

  private final MemorySessionRepository store =
      MemorySessionRepository.builder()
          .documents(new InMemoryDocumentStore())
          .tenant("acme")
          .build();

  private final SemanticSearchSessionRepository repository =
      SemanticSearchSessionRepository.builder()
          .delegate(store)
          .embedder(conceptEmbedder())
          .minSimilarity(0.5)
          .build();

  private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

  private void conversation(String sessionId) {
    repository.save(
        Session.builder()
            .id(sessionId)
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    say(sessionId, new UserMessage("Where is my invoice?"), 0);
    say(sessionId, new AssistantMessage("It was sent on Monday."), 1);
    say(sessionId, new UserMessage("The bill for March has not arrived either."), 2);
    say(sessionId, new AssistantMessage("Saturday looks rainy."), 3);
    say(sessionId, new AssistantMessage("I will resend the payment request."), 4);
  }

  private void say(String sessionId, Message message, int minute) {
    repository.appendEvent(
        SessionEvent.builder()
            .sessionId(sessionId)
            .timestamp(T0.plusSeconds(60L * minute))
            .message(message)
            .build());
  }

  private List<String> texts(List<SessionEvent> events) {
    return events.stream().map(e -> e.getMessage().getText()).toList();
  }

  @Test
  void keywordMatchesComeFirstAsTheReferenceGivesThemThenTheNearestByEmbedding() {
    conversation("chat-1");
    var query = EventQuery.keyword("invoice");

    var found = repository.searchEvents("chat-1", query);

    // The keyword part is exactly Spring AI's reference answer over the same log.
    assertThat(texts(found).subList(0, 1)).isEqualTo(texts(store.searchEvents("chat-1", query)));
    assertThat(texts(found))
        .containsExactly(
            "Where is my invoice?",
            "The bill for March has not arrived either.",
            "I will resend the payment request.");
  }

  @Test
  void theReferenceStoreAloneDoesNotFindWhatOnlyMeaningConnects() {
    conversation("chat-1");
    assertThat(texts(store.searchEvents("chat-1", EventQuery.keyword("invoice"))))
        .containsExactly("Where is my invoice?");
  }

  @Test
  void semanticHitsKeepToTheQuerysMessageTypesAndTime() {
    conversation("chat-1");

    assertThat(
            texts(
                repository.searchEvents(
                    "chat-1",
                    EventQuery.builder()
                        .keywords("invoice")
                        .messageTypes(Set.of(MessageType.USER))
                        .build())))
        .containsExactly("Where is my invoice?", "The bill for March has not arrived either.");
    assertThat(
            texts(
                repository.searchEvents(
                    "chat-1",
                    EventQuery.builder().keywords("invoice").since(T0.plusSeconds(180)).build())))
        .containsExactly("I will resend the payment request.");
  }

  @Test
  void semanticHitsNeverIncludeSummariesOtherSessionsOrEventsThatAreNotMessages() {
    conversation("chat-1");
    repository.appendEvent(
        SessionEvent.builder()
            .sessionId("chat-1")
            .message(new AssistantMessage("Summary: billing questions."))
            .metadata(SessionEvent.METADATA_SYNTHETIC, true)
            .build());
    repository.appendEvent(
        SessionEvent.builder()
            .sessionId("chat-1")
            .type(org.springframework.ai.session.EventType.of("STATUS"))
            .payload("status", "invoice bill payment")
            .build());
    repository.save(Session.builder().id("chat-2").build());
    say("chat-2", new UserMessage("Another bill, in another session."), 0);

    assertThat(texts(repository.searchEvents("chat-1", EventQuery.keyword("invoice"))))
        .doesNotContain("Summary: billing questions.", "Another bill, in another session.")
        .hasSize(3);
    assertThat(repository.searchEvents("no-such-session", EventQuery.keyword("invoice"))).isEmpty();
  }

  @Test
  void pagesRunThroughTheKeywordMatchesIntoTheSemanticHits() {
    conversation("chat-1");
    var page = EventQuery.builder().keywords("invoice").pageSize(1);

    assertThat(texts(repository.searchEvents("chat-1", page.page(0).build())))
        .containsExactly("Where is my invoice?");
    assertThat(texts(repository.searchEvents("chat-1", page.page(1).build())))
        .containsExactly("The bill for March has not arrived either.");
    assertThat(texts(repository.searchEvents("chat-1", page.page(2).build())))
        .containsExactly("I will resend the payment request.");
    assertThat(repository.searchEvents("chat-1", page.page(3).build())).isEmpty();
  }

  @Test
  void aMessageBelowTheSimilarityFloorIsNotReturned() {
    conversation("chat-1");
    assertThat(texts(repository.searchEvents("chat-1", EventQuery.keyword("invoice"))))
        .doesNotContain("Saturday looks rainy.", "It was sent on Monday.");
  }

  @Test
  void conversationSearchTheToolTheModelCallsFindsTheSemanticHit() {
    conversation("chat-1");
    var context = new ToolContext(Map.of(SessionRecallTools.SESSION_ID_CONTEXT_KEY, "chat-1"));

    var semantic =
        SessionRecallTools.builder(
                DefaultSessionService.builder().sessionRepository(repository).build())
            .build()
            .conversationSearch("invoice", null, null, context);
    var keywordOnly =
        SessionRecallTools.builder(DefaultSessionService.builder().sessionRepository(store).build())
            .build()
            .conversationSearch("invoice", null, null, context);

    assertThat(semantic).contains("The bill for March has not arrived either.");
    assertThat(keywordOnly).doesNotContain("The bill for March");
  }

  @Test
  void theSimilarityFloorMustBeChosen() {
    assertThatThrownBy(
            () ->
                SemanticSearchSessionRepository.builder()
                    .delegate(store)
                    .embedder(conceptEmbedder())
                    .build())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("minSimilarity");
    assertThatThrownBy(() -> SemanticSearchSessionRepository.builder().minSimilarity(1.5))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void everythingButSearchIsTheDelegatesOwn() {
    SessionRepository wrapped = repository;
    wrapped.save(Session.builder().id("chat-9").build());
    say("chat-9", new UserMessage("hello"), 0);

    assertThat(store.findById("chat-9")).isNotNull();
    assertThat(store.getEventVersion("chat-9")).isEqualTo(wrapped.getEventVersion("chat-9"));
    wrapped.delete("chat-9");
    assertThat(store.findById("chat-9")).isNull();
  }

  @Test
  void embeddingsOfARemovedSessionAreEvictedHoweverItWasRemoved() {
    // Second review: an embedding is derived from the words; it must not outlive the session,
    // whether it was deleted, expired or removed by an erasure straight from the repository.
    conversation("chat-del");
    conversation("chat-exp");
    conversation("chat-erased");
    for (var id : List.of("chat-del", "chat-exp", "chat-erased")) {
      repository.searchEvents(id, EventQuery.keyword("invoice"));
    }
    assertThat(repository.cachedEmbeddings()).isPositive();

    repository.delete("chat-del");
    repository.save(
        Session.builder()
            .id("chat-exp")
            .expiresAt(Instant.parse("2020-01-01T00:00:00Z"))
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    repository.deleteExpiredSessions(Instant.now());
    store.delete("chat-erased"); // as an erasure does, past the wrapper

    assertThat(repository.cachedEmbeddings()).isZero();
  }

  @Test
  void aRemovalLandingWhileASearchEmbedsLeavesNoEmbeddingBehind() {
    // Third review: the search put an embedding back after the removal had evicted the session.
    var memoryStore =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    var armed = new java.util.concurrent.atomic.AtomicBoolean();
    var concepts = conceptEmbedder();
    Embedder racing =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            if (armed.getAndSet(false)) {
              memoryStore.delete("chat-1"); // an erasure lands while the search embeds
            }
            return concepts.embed(text);
          }

          @Override
          public int dimension() {
            return concepts.dimension();
          }
        };
    var searching =
        SemanticSearchSessionRepository.builder()
            .delegate(memoryStore)
            .embedder(racing)
            .minSimilarity(0.5)
            .build();
    searching.save(
        Session.builder()
            .id("chat-1")
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    for (var said : List.of("Where is my invoice?", "The bill for March has not arrived.")) {
      searching.appendEvent(
          SessionEvent.builder().sessionId("chat-1").message(new UserMessage(said)).build());
    }

    armed.set(true);
    searching.searchEvents("chat-1", EventQuery.keyword("invoice"));

    assertThat(memoryStore.findById("chat-1")).isNull();
    assertThat(searching.cachedEmbeddings()).isZero();
  }
}
