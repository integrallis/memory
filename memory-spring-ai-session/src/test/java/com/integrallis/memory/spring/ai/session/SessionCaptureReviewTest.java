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
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.ConversationCaptureAdvisor;
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.advisor.SessionMemoryAdvisor;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Review of #446 (probe P6, and P4, P5 and P7 through capture). The hand-off from the capture
 * advisor is decided per call; a capture that fails never fails the chat call; erased, cleared and
 * forgotten turns do not come back through capture.
 */
class SessionCaptureReviewTest {

  @Configuration
  static class WithEmbedder {
    @Bean
    Embedder embedder() {
      return SessionFixtures.wordEmbedder();
    }
  }

  private static final ApplicationContextRunner ENABLED =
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
              "integrallis.memory.subject=guest");

  private static List<String> transcript(Memory memory, MemoryScope scope) {
    return memory.session(scope).map(m -> m.messages()).orElse(List.<MemoryMessage>of()).stream()
        .map(MemoryMessage::content)
        .toList();
  }

  @Test
  void p6AClientThatUsesOnlyTheCaptureAdvisorIsCapturedByIt() {
    ENABLED.run(
        context -> {
          context.getBean(SessionService.class); // the service is decorated
          var memory = context.getBean(Memory.class);
          var client =
              ChatClient.builder(new SessionFixtures.RecordingModel("Ack."))
                  .defaultAdvisors(context.getBean(ConversationCaptureAdvisor.class))
                  .build();

          client
              .prompt()
              .user("Remember my dentist is Dr. Ito.")
              .advisors(a -> a.param(ConversationCaptureAdvisor.CONVERSATION_ID, "support-7"))
              .call()
              .content();

          assertThat(transcript(memory, MemoryScope.of("acme", "guest").withSession("support-7")))
              .containsExactly("Remember my dentist is Dr. Ito.", "Ack.");
        });
  }

  @Test
  void sessionAdvisorsOnAServiceMemoryDoesNotDecorateLeaveCaptureToTheAdvisor() {
    ENABLED.run(
        context -> {
          var memory = context.getBean(Memory.class);
          // A second service the application built itself: not decorated, so not captured from.
          SessionService second =
              DefaultSessionService.builder()
                  .sessionRepository(InMemorySessionRepository.builder().build())
                  .build();
          var client =
              ChatClient.builder(new SessionFixtures.RecordingModel("Ack."))
                  .defaultAdvisors(SessionAdvisors.builder(second).build())
                  .defaultAdvisors(context.getBean(ConversationCaptureAdvisor.class))
                  .build();

          client
              .prompt()
              .user("Hello.")
              .advisors(a -> a.param(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY, "side-1"))
              .call()
              .content();

          assertThat(transcript(memory, MemoryScope.of("acme", "guest").withSession("side-1")))
              .containsExactly("Hello.", "Ack.");
        });
  }

  @Test
  void aFailedModelCallMarksTheTurnCapturedFromTheLogFailed() {
    ENABLED.run(
        context -> {
          var memory = context.getBean(Memory.class);
          ChatModel failing =
              new ChatModel() {
                @Override
                public ChatResponse call(Prompt prompt) {
                  throw new IllegalStateException("model down");
                }
              };
          var client =
              ChatClient.builder(failing)
                  .defaultAdvisors(
                      SessionAdvisors.builder(context.getBean(SessionService.class)).build())
                  .defaultAdvisors(context.getBean(ConversationCaptureAdvisor.class))
                  .build();

          assertThatThrownBy(
                  () ->
                      client
                          .prompt()
                          .user("Is it raining?")
                          .advisors(
                              a ->
                                  a.param(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY, "chat-f")
                                      .param(
                                          SessionMemoryAdvisor.SESSION_METADATA_CONTEXT_KEY,
                                          Map.of(SessionAttributes.PRINCIPAL_NAME, "jordan")))
                          .call()
                          .content())
              .hasMessageContaining("model down");

          var turns =
              memory
                  .session(MemoryScope.of("acme", "jordan").withSession("chat-f"))
                  .orElseThrow()
                  .messages();
          assertThat(turns)
              .singleElement()
              .satisfies(
                  turn -> {
                    assertThat(turn.content()).isEqualTo("Is it raining?");
                    assertThat(turn.isFailed()).isTrue();
                  });
          assertThat(memory.session(MemoryScope.of("acme", "guest").withSession("chat-f")))
              .isEmpty();
        });
  }

  /** A real store that can be told to fail its writes, as a full disk would. */
  static final class FailingStore implements DocumentStore {
    final InMemoryDocumentStore delegate = new InMemoryDocumentStore();
    final AtomicBoolean failing = new AtomicBoolean();

    private void check() {
      if (failing.get()) {
        throw new java.io.UncheckedIOException(new java.io.IOException("disk full"));
      }
    }

    @Override
    public void put(String key, String value) {
      check();
      delegate.put(key, value);
    }

    @Override
    public void put(String key, String value, Duration ttl) {
      check();
      delegate.put(key, value, ttl);
    }

    @Override
    public boolean putIfAbsent(String key, String value) {
      check();
      return delegate.putIfAbsent(key, value);
    }

    @Override
    public Optional<String> get(String key) {
      return delegate.get(key);
    }

    @Override
    public boolean contains(String key) {
      return delegate.contains(key);
    }

    @Override
    public boolean delete(String key) {
      return delegate.delete(key);
    }

    @Override
    public List<String> keysWithPrefix(String prefix) {
      return delegate.keysWithPrefix(prefix);
    }

    @Override
    public int size() {
      return delegate.size();
    }

    @Override
    public void clear() {
      delegate.clear();
    }

    @Override
    public void compact() {
      delegate.compact();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  @Test
  void aCaptureThatFailsIsCountedAndNeverFailsTheAppend() {
    var workingMemory = new FailingStore();
    try (var memory =
        Memory.builder()
            .embedder(SessionFixtures.wordEmbedder())
            .sessionStore(workingMemory)
            .build()) {
      var repository =
          MemorySessionRepository.builder()
              .documents(new InMemoryDocumentStore())
              .tenant("acme")
              .build();
      var capture = new SessionEventCapture(memory, repository, "guest", Clock.systemUTC());
      var service =
          capture.decorate(DefaultSessionService.builder().sessionRepository(repository).build());
      service.create(
          CreateSessionRequest.builder()
              .id("chat-1")
              .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
              .build());

      workingMemory.failing.set(true);
      service.appendMessage("chat-1", new UserMessage("written while the disk is full"));
      workingMemory.failing.set(false);
      service.appendMessage("chat-1", new UserMessage("written after"));

      assertThat(repository.findEvents("chat-1", EventFilter.all())).hasSize(2);
      assertThat(capture.captureFailures()).isEqualTo(1);
      assertThat(transcript(memory, MemoryScope.of("acme", "jordan").withSession("chat-1")))
          .containsExactly("written after");
    }
  }

  // ------------------------------------------------- P4, P5, P7 through capture (review probes)

  private record Rig(Memory memory, MemorySessionRepository repository, SessionService service) {}

  private static Rig rig() {
    var memory = Memory.builder().embedder(SessionFixtures.wordEmbedder()).build();
    var repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant("acme")
            .build();
    var service =
        new SessionEventCapture(memory, repository, "anonymous", Clock.systemUTC())
            .decorate(DefaultSessionService.builder().sessionRepository(repository).build());
    service.create(
        CreateSessionRequest.builder()
            .id("chat-1")
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    return new Rig(memory, repository, service);
  }

  private static void chat(Rig rig, String first) {
    for (int i = 0; i < 4; i++) {
      rig.service()
          .appendEvent(
              SessionEvent.builder()
                  .id("u" + i)
                  .sessionId("chat-1")
                  .message(new UserMessage(i == 0 ? first : "t" + i))
                  .build());
      rig.service()
          .appendEvent(
              SessionEvent.builder()
                  .id("a" + i)
                  .sessionId("chat-1")
                  .message(new AssistantMessage("ok " + i))
                  .build());
    }
  }

  private static void compact(Rig rig) {
    rig.service()
        .compact(
            "chat-1",
            new TurnCountTrigger(2),
            ForwardingCompactionStrategy.builder()
                .delegate(WindowCompactionStrategy.builder().lastTurns(1).build())
                .memory(rig.memory())
                .repository(rig.repository())
                .defaultSubject("anonymous")
                .build());
  }

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan").withSession("chat-1");

  @Test
  void p4ACompactionAfterAnErasureDoesNotBringCapturedTurnsBack() {
    var rig = rig();
    try (var memory = rig.memory()) {
      chat(rig, "My SSN is 123-45-6789.");
      memory.erase(Principal.user("jordan", "acme"), MemoryScope.of("acme", "jordan"), "req-1");

      compact(rig);

      assertThat(transcript(memory, SCOPE)).noneMatch(c -> c.contains("123-45-6789"));
    }
  }

  @Test
  void p5ACompactionAfterWorkingMemoryWasClearedForwardsNothingTwice() {
    var rig = rig();
    try (var memory = rig.memory()) {
      chat(rig, "fact zero");
      memory.clearSession(SCOPE);

      compact(rig);

      assertThat(transcript(memory, SCOPE)).isEmpty();
    }
  }

  @Test
  void p7AForgottenCapturedTurnDoesNotComeBack() {
    var rig = rig();
    try (var memory = rig.memory()) {
      chat(rig, "my secret is swordfish");
      var turn =
          memory.session(SCOPE).orElseThrow().messages().stream()
              .filter(m -> "u0".equals(m.id()))
              .findFirst()
              .orElseThrow();
      memory.sessions().forgetTurn(SCOPE, turn.turnId(), Optional.empty(), Instant.now());

      compact(rig);

      assertThat(transcript(memory, SCOPE)).noneMatch(c -> c.contains("swordfish"));
    }
  }
}
