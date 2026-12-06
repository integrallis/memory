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
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.ConversationCaptureAdvisor;
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.advisor.SessionMemoryAdvisor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Second review of #446 (probe P14, and the capture hand-off's bookkeeping): a capture racing an
 * erasure writes nothing back; what the capture remembers for the hand-off is pruned with the
 * session; and a call is claimed by the capture of its own user turn, never by another call's on
 * the same conversation.
 */
class SessionCaptureSecondReviewTest {

  private static final Principal JORDAN = Principal.user("jordan", "acme");
  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");

  private static List<String> transcript(Memory memory, MemoryScope scope) {
    return memory.session(scope).map(m -> m.messages()).orElse(List.<MemoryMessage>of()).stream()
        .map(MemoryMessage::content)
        .toList();
  }

  @Test
  void p14ACaptureRacingAnErasureWritesNothingBack() {
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    var builder = Memory.builder().embedder(SessionFixtures.wordEmbedder());
    SessionErasure.register(builder, repository, "anonymous");
    try (var memory = builder.build()) {
      SessionService plain = DefaultSessionService.builder().sessionRepository(repository).build();
      plain.create(
          CreateSessionRequest.builder()
              .id("chat-1")
              .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
              .build());
      var armed = new AtomicBoolean();
      // The erasure lands after the capture read the session and before it writes.
      SessionService racing =
          (SessionService)
              java.lang.reflect.Proxy.newProxyInstance(
                  SessionService.class.getClassLoader(),
                  new Class<?>[] {SessionService.class},
                  (proxy, method, args) -> {
                    Object result;
                    try {
                      result = method.invoke(plain, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                      throw e.getCause();
                    }
                    if (method.getName().equals("findById") && armed.getAndSet(false)) {
                      memory.erase(JORDAN, SEGMENT, "req-14");
                    }
                    return result;
                  });
      var service =
          new SessionEventCapture(memory, repository, "anonymous", Clock.systemUTC())
              .decorate(racing);
      armed.set(true);

      service.appendEvent(
          SessionEvent.builder()
              .id("u0")
              .sessionId("chat-1")
              .message(new UserMessage("My SSN is 123-45-6789."))
              .build());

      assertThat(transcript(memory, SEGMENT.withSession("chat-1")))
          .noneMatch(c -> c.contains("123-45-6789"));
    }
  }

  private static Map<String, Object> conversation(String id) {
    return Map.of(ConversationCaptureAdvisor.CONVERSATION_ID, id);
  }

  @Test
  void whatTheHandOffRemembersIsPrunedWhenTheSessionIsDeletedOrExpires() {
    try (var memory = Memory.builder().embedder(SessionFixtures.wordEmbedder()).build()) {
      var repository =
          MemorySessionRepository.builder()
              .documents(new InMemoryDocumentStore())
              .tenant("acme")
              .build();
      var capture = new SessionEventCapture(memory, repository, "anonymous", Clock.systemUTC());
      var service =
          capture.decorate(DefaultSessionService.builder().sessionRepository(repository).build());
      var longAgo = Instant.parse("2020-01-01T00:00:00Z");
      for (var id : List.of("chat-del", "chat-exp")) {
        service.create(
            CreateSessionRequest.builder()
                .id(id)
                .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
                .timeToLive(id.equals("chat-exp") ? java.time.Duration.ofMillis(1) : null)
                .build());
        service.appendMessage(id, new UserMessage("hello from " + id));
        assertThat(capture.captured(conversation(id), longAgo)).isPresent();
      }

      service.delete("chat-del");
      service.deleteExpiredSessions(Instant.now().plusSeconds(60));

      assertThat(capture.captured(conversation("chat-del"), longAgo)).isEmpty();
      assertThat(capture.captured(conversation("chat-exp"), longAgo)).isEmpty();
      assertThat(capture.remembered()).isZero();
    }
  }

  @Test
  void anErasureDropsTheErasedTurnsFromWhatTheHandOffRemembers() {
    // Third review: the hand-off keeps a captured turn's text in memory; an erasure that removes
    // the session must take it too.
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    var builder = Memory.builder().embedder(SessionFixtures.wordEmbedder());
    SessionErasure.register(builder, repository, "anonymous");
    try (var memory = builder.build()) {
      var capture = new SessionEventCapture(memory, repository, "anonymous", Clock.systemUTC());
      var service =
          capture.decorate(DefaultSessionService.builder().sessionRepository(repository).build());
      service.create(
          CreateSessionRequest.builder()
              .id("chat-1")
              .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
              .build());
      service.appendMessage("chat-1", new UserMessage("My SSN is 123-45-6789."));
      assertThat(capture.remembered()).isPositive();

      memory.erase(JORDAN, SEGMENT, "req-1");

      assertThat(capture.remembered()).isZero();
    }
  }

  @Configuration
  static class WithEmbedder {
    @Bean
    Embedder embedder() {
      return SessionFixtures.wordEmbedder();
    }
  }

  @Test
  void aCallIsNeverClaimedByAnotherCallsTurnOnTheSameConversation() {
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                MemoryAutoConfiguration.class,
                MemorySessionAutoConfiguration.class,
                MemorySessionCaptureAutoConfiguration.class,
                SessionServiceAutoConfiguration.class))
        .withUserConfiguration(WithEmbedder.class)
        .withPropertyValues(
            "integrallis.memory.session.enabled=true",
            "integrallis.memory.tenant=acme",
            "integrallis.memory.subject=guest")
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              var capture = context.getBean(ConversationCaptureAdvisor.class);
              var sessions =
                  ChatClient.builder(new SessionFixtures.RecordingModel("Ack."))
                      .defaultAdvisors(
                          SessionAdvisors.builder(context.getBean(SessionService.class)).build())
                      .defaultAdvisors(capture)
                      .build();
              Map<String, Object> metadata = Map.of(SessionAttributes.PRINCIPAL_NAME, "jordan");
              var nested = new AtomicReference<Runnable>();
              // Call B goes through session advisors on a service memory does not decorate. While
              // its model runs, call A on the same conversation goes through the decorated one
              // and is captured from the log: A's capture lands after B began.
              ChatModel slow =
                  new ChatModel() {
                    @Override
                    public ChatResponse call(Prompt prompt) {
                      nested.get().run();
                      return new ChatResponse(List.of(new Generation(new AssistantMessage("B."))));
                    }
                  };
              SessionService undecorated =
                  DefaultSessionService.builder()
                      .sessionRepository(InMemorySessionRepository.builder().build())
                      .build();
              var side =
                  ChatClient.builder(slow)
                      .defaultAdvisors(SessionAdvisors.builder(undecorated).build())
                      .defaultAdvisors(capture)
                      .build();
              nested.set(
                  () ->
                      sessions
                          .prompt()
                          .user("call A")
                          .advisors(
                              a ->
                                  a.param(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY, "chat-1")
                                      .param(
                                          SessionMemoryAdvisor.SESSION_METADATA_CONTEXT_KEY,
                                          metadata))
                          .call()
                          .content());

              side.prompt()
                  .user("call B")
                  .advisors(a -> a.param(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY, "chat-1"))
                  .call()
                  .content();

              // A was captured from the log; B, which nothing captured, by the advisor.
              assertThat(transcript(memory, SEGMENT.withSession("chat-1")))
                  .containsExactly("call A", "Ack.");
              assertThat(transcript(memory, MemoryScope.of("acme", "guest").withSession("chat-1")))
                  .containsExactly("call B", "B.");
            });
  }
}
