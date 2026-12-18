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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;

/** Session and event IDs are opaque values, including when they contain the old separator. */
class SemanticSearchCacheIdentityTest {
  private final MemorySessionRepository store =
      MemorySessionRepository.builder()
          .documents(new InMemoryDocumentStore())
          .tenant("acme")
          .build();

  private SemanticSearchSessionRepository searching(SessionRepository delegate) {
    return SemanticSearchSessionRepository.builder()
        .delegate(delegate)
        .embedder(SemanticSearchSessionRepositoryTest.conceptEmbedder())
        .minSimilarity(0.5)
        .build();
  }

  private void session(String id, Instant expiry) {
    var builder = Session.builder().id(id).metadata(SessionAttributes.PRINCIPAL_NAME, "jordan");
    if (expiry != null) {
      builder.expiresAt(expiry);
    }
    store.save(builder.build());
  }

  private void message(String session, String event, String text) {
    store.appendEvent(
        SessionEvent.builder().id(event).sessionId(session).message(new UserMessage(text)).build());
  }

  @Test
  void differentSessionAndEventPairsCannotReuseAnotherMessagesVector() {
    var search = searching(store);
    session("chat", null);
    session("chat\u0000part", null);
    message("chat", "part\u0000event", "The bill arrived.");
    message("chat\u0000part", "event", "Rainy weather tomorrow.");

    assertThat(search.searchEvents("chat", EventQuery.keyword("invoice"))).hasSize(1);
    assertThat(search.searchEvents("chat\u0000part", EventQuery.keyword("invoice"))).isEmpty();
    assertThat(search.searchEvents("chat\u0000part", EventQuery.keyword("weather"))).hasSize(1);
    assertThat(search.cachedEmbeddings()).isEqualTo(2);
  }

  @Test
  void removingASessionDoesNotEvictAnotherWhoseIdStartsWithIt() {
    var search = searching(store);
    session("chat", null);
    session("chat\u0000part", null);
    message("chat", "first", "The bill arrived.");
    message("chat\u0000part", "second", "The bill arrived.");
    search.searchEvents("chat", EventQuery.keyword("invoice"));
    search.searchEvents("chat\u0000part", EventQuery.keyword("invoice"));

    search.delete("chat");

    assertThat(search.cachedEmbeddings()).isEqualTo(1);
    assertThat(search.searchEvents("chat\u0000part", EventQuery.keyword("invoice"))).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void expiryEvictsTheCompleteIdWhenTheDelegateHasNoRemovalCallback(boolean recreate) {
    var delegate =
        (SessionRepository)
            Proxy.newProxyInstance(
                SessionRepository.class.getClassLoader(),
                new Class<?>[] {SessionRepository.class},
                (proxy, method, args) -> {
                  try {
                    var result = method.invoke(store, args);
                    if (recreate && method.getName().equals("deleteExpiredSessions")) {
                      session("chat\u0000part", null);
                      message("chat\u0000part", "second", "Rainy weather tomorrow.");
                    }
                    return result;
                  } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                  }
                });
    var search = searching(delegate);
    var now = Instant.parse("2026-12-18T12:00:00Z");
    session("chat", null);
    session("chat\u0000part", now.minusSeconds(1));
    message("chat", "first", "The bill arrived.");
    message("chat\u0000part", "second", "The bill arrived.");
    search.searchEvents("chat", EventQuery.keyword("invoice"));
    search.searchEvents("chat\u0000part", EventQuery.keyword("invoice"));

    assertThat(search.deleteExpiredSessions(now)).isEqualTo(1);

    assertThat(search.cachedEmbeddings()).isLessThanOrEqualTo(1);
    assertThat(search.searchEvents("chat", EventQuery.keyword("invoice"))).hasSize(1);
    assertThat(search.searchEvents("chat\u0000part", EventQuery.keyword("invoice"))).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"invoice", "The bill arrived."})
  void anInFlightSearchCannotCacheAnErasedEventsVectorInARecreatedSession(String trigger) {
    var armed = new java.util.concurrent.atomic.AtomicBoolean();
    var concepts = SemanticSearchSessionRepositoryTest.conceptEmbedder();
    var racing =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            if (text.equals(trigger) && armed.getAndSet(false)) {
              store.delete("chat");
              session("chat", null);
              message("chat", "event", "Rainy weather tomorrow.");
            }
            return concepts.embed(text);
          }

          @Override
          public int dimension() {
            return concepts.dimension();
          }
        };
    var search =
        SemanticSearchSessionRepository.builder()
            .delegate(store)
            .embedder(racing)
            .minSimilarity(0.5)
            .build();
    session("chat", null);
    message("chat", "event", "The bill arrived.");
    armed.set(true);

    search.searchEvents("chat", EventQuery.keyword("invoice"));

    assertThat(search.cachedEmbeddings()).isZero();
    assertThat(search.searchEvents("chat", EventQuery.keyword("invoice"))).isEmpty();
  }
}
