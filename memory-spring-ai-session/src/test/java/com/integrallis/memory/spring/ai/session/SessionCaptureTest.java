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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.ConversationCaptureAdvisor;
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import com.integrallis.memory.spring.ai.MemoryRecallAdvisor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.advisor.SessionMemoryAdvisor;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * #446: with Spring AI Sessions in use, turns are captured from the session's event log instead of
 * the advisor chain, never both; memory's own actions are written into the log as custom events,
 * which stay out of the model's view. Through the beans an application gets from the
 * auto-configuration and Spring AI's real {@code SessionAdvisors} loop.
 */
class SessionCaptureTest {

  private static final MemoryScope JORDAN_SEGMENT = MemoryScope.of("acme", "jordan");

  @Configuration
  static class WithEmbedder {
    @Bean
    Embedder embedder() {
      return SessionFixtures.wordEmbedder();
    }
  }

  private static ApplicationContextRunner runner(Class<?>... autoConfigurations) {
    return new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(autoConfigurations))
        .withUserConfiguration(WithEmbedder.class)
        .withPropertyValues(
            "integrallis.memory.session.enabled=true",
            "integrallis.memory.tenant=acme",
            "integrallis.memory.subject=guest",
            "integrallis.memory.recall.enabled=true");
  }

  private static final ApplicationContextRunner WITH_SESSIONS =
      runner(
          MemoryAutoConfiguration.class,
          MemorySessionAutoConfiguration.class,
          MemorySessionCaptureAutoConfiguration.class,
          SessionServiceAutoConfiguration.class);

  private static Consumer<ChatClient.AdvisorSpec> session(String id) {
    return advisors ->
        advisors
            .param(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY, id)
            .param(
                SessionMemoryAdvisor.SESSION_METADATA_CONTEXT_KEY,
                Map.of(SessionAttributes.PRINCIPAL_NAME, "jordan"));
  }

  /** The application's client: Spring AI's session loop, then the capture and recall beans. */
  private static ChatClient client(
      ApplicationContext context, SessionFixtures.RecordingModel model) {
    return ChatClient.builder(model)
        .defaultSystem("You are a helpful assistant.")
        .defaultAdvisors(SessionAdvisors.builder(context.getBean(SessionService.class)).build())
        .defaultAdvisors(
            context.getBean(ConversationCaptureAdvisor.class),
            context.getBean(MemoryRecallAdvisor.class))
        .build();
  }

  /** The segment the auto-configured recall advisor reads: the configured tenant and subject. */
  private static final MemoryScope RECALL_SEGMENT = MemoryScope.of("acme", "guest");

  private static void seedFavourite(Memory memory) {
    memory.remember(
        Principal.user("guest", "acme"),
        MemoryRecord.create(
            "fave",
            RECALL_SEGMENT,
            MemoryType.EPISODIC,
            "Jordan's favorite board game is Ticket to Ride.",
            Map.of("authority", "HUMAN"),
            Instant.now()));
  }

  private static List<MemoryMessage> transcript(Memory memory, MemoryScope scope) {
    return memory.session(scope).map(m -> m.messages()).orElse(List.of());
  }

  @Test
  void withSessionsEachTurnIsCapturedOnceFromTheEventLogAndNotByTheAdvisor() {
    WITH_SESSIONS.run(
        context -> {
          assertThat(context).hasNotFailed();
          var memory = context.getBean(Memory.class);
          seedFavourite(memory);
          var client = client(context, new SessionFixtures.RecordingModel("Ack."));

          client.prompt().user("Hello.").advisors(session("chat-1")).call().content();
          client.prompt().user("What game do I like?").advisors(session("chat-1")).call().content();

          var service = context.getBean(SessionService.class);
          var messageEvents =
              service.getEvents("chat-1").stream().filter(SessionEvent::hasMessage).toList();
          var captured = transcript(memory, JORDAN_SEGMENT.withSession("chat-1"));
          assertThat(captured)
              .extracting(MemoryMessage::content)
              .containsExactly("Hello.", "Ack.", "What game do I like?", "Ack.");
          // Captured from the log: each working-memory turn is the event it came from.
          assertThat(captured)
              .extracting(MemoryMessage::id)
              .containsExactlyElementsOf(messageEvents.stream().map(SessionEvent::getId).toList());
          // The advisor recorded nothing: no session under its own conversation mapping.
          assertThat(memory.session(MemoryScope.of("acme", "guest").withSession("chat-1")))
              .isEmpty();
        });
  }

  @Test
  void memoryActionsAreCustomEventsInTheLogAndNeverInTheModelsView() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          seedFavourite(memory);
          var model = new SessionFixtures.RecordingModel("Ack.");
          var client = client(context, model);
          client.prompt().user("Hello.").advisors(session("chat-1")).call().content();
          client.prompt().user("What game do I like?").advisors(session("chat-1")).call().content();

          var service = context.getBean(SessionService.class);
          var recalls =
              service.getEvents(
                  "chat-1",
                  EventFilter.builder()
                      .eventTypes(java.util.Set.of(SessionMemoryEvents.RECALL))
                      .build());
          // Logged for a call that recalled something; the question about games recalls the seed.
          assertThat(recalls).isNotEmpty();
          assertThat(recalls.getLast().getPayload()).containsEntry("query", "What game do I like?");
          @SuppressWarnings("unchecked")
          var items = (List<Map<String, Object>>) recalls.getLast().getPayload().get("items");
          assertThat(items).extracting(item -> item.get("id")).contains("fave");
          assertThat(recalls.getLast().getPayload())
              .containsEntry("query", "What game do I like?")
              .containsEntry("scope", RECALL_SEGMENT.segmentKey());

          // Consolidating the session through the integration records the admission.
          memory.extract(JORDAN_SEGMENT.withSession("chat-1"), new TurnExtractor());
          var promoted = context.getBean(SessionPromotion.class).promote("chat-1");
          assertThat(promoted.admitted()).isPositive();
          var admits =
              service.getEvents(
                  "chat-1",
                  EventFilter.builder()
                      .eventTypes(java.util.Set.of(SessionMemoryEvents.ADMIT))
                      .build());
          assertThat(admits).singleElement();
          assertThat(((Number) admits.getFirst().getPayload().get("admitted")).intValue())
              .isEqualTo(promoted.admitted());

          // Neither event type is conversation: the view the model is sent holds the four
          // messages, and the prompts the model saw held nothing else.
          assertThat(service.getActiveMessages("chat-1"))
              .extracting(Message::getText)
              .containsExactly("Hello.", "Ack.", "What game do I like?", "Ack.");
          client.prompt().user("Thanks.").advisors(session("chat-1")).call().content();
          assertThat(model.prompts.getLast().getInstructions())
              .extracting(Message::getText)
              .noneMatch(text -> text != null && text.contains("MEMORY."));
          assertThat(model.prompts.getLast().getInstructions()).hasSize(6);
        });
  }

  @Test
  void withoutSessionsTheAdvisorCapturesEachTurnOnce() {
    runner(
            MemoryAutoConfiguration.class,
            MemorySessionAutoConfiguration.class,
            MemorySessionCaptureAutoConfiguration.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).doesNotHaveBean(SessionService.class);
              var memory = context.getBean(Memory.class);
              var client =
                  ChatClient.builder(new SessionFixtures.RecordingModel("Ack."))
                      .defaultAdvisors(context.getBean(ConversationCaptureAdvisor.class))
                      .build();

              client
                  .prompt()
                  .user("Hello.")
                  .advisors(a -> a.param(ConversationCaptureAdvisor.CONVERSATION_ID, "chat-9"))
                  .call()
                  .content();

              assertThat(transcript(memory, MemoryScope.of("acme", "guest").withSession("chat-9")))
                  .extracting(MemoryMessage::content)
                  .containsExactly("Hello.", "Ack.");
            });
  }

  @Test
  void toolCallsAndResultsAreCapturedFromTheLog() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var service = context.getBean(SessionService.class);
          service.create(
              CreateSessionRequest.builder()
                  .id("chat-2")
                  .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
                  .build());
          service.appendMessage("chat-2", new UserMessage("Weather in Paris?"));
          service.appendEvents(
              "chat-2",
              List.of(
                  SessionEvent.builder()
                      .sessionId("chat-2")
                      .message(
                          AssistantMessage.builder()
                              .toolCalls(
                                  List.of(
                                      new AssistantMessage.ToolCall(
                                          "c1", "function", "get_weather", "{}")))
                              .build())
                      .build(),
                  SessionEvent.builder()
                      .sessionId("chat-2")
                      .message(
                          ToolResponseMessage.builder()
                              .responses(
                                  List.of(
                                      new ToolResponseMessage.ToolResponse(
                                          "c1", "get_weather", "22C")))
                              .build())
                      .build()),
              service.getEventVersion("chat-2"));
          // A version that no longer matches writes nothing, so nothing is captured.
          service.appendEvents(
              "chat-2",
              List.of(
                  SessionEvent.builder()
                      .sessionId("chat-2")
                      .message(new AssistantMessage("never written"))
                      .build()),
              0);

          assertThat(transcript(memory, JORDAN_SEGMENT.withSession("chat-2")))
              .extracting(MemoryMessage::role, MemoryMessage::content)
              .containsExactly(
                  org.assertj.core.groups.Tuple.tuple(MemoryMessage.Role.USER, "Weather in Paris?"),
                  org.assertj.core.groups.Tuple.tuple(
                      MemoryMessage.Role.ASSISTANT, "tool call get_weather {}"),
                  org.assertj.core.groups.Tuple.tuple(
                      MemoryMessage.Role.TOOL, "tool result get_weather: 22C"));
        });
  }

  @Test
  void aCompactionAfterCaptureForwardsNothingASecondTime() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var service = context.getBean(SessionService.class);
          service.create(
              CreateSessionRequest.builder()
                  .id("chat-3")
                  .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
                  .build());
          for (var said : List.of("one", "two", "three")) {
            service.appendMessage("chat-3", new UserMessage(said));
          }
          service.compact(
              "chat-3",
              request -> true,
              context
                  .getBean(CompactionForwarding.class)
                  .wrap(WindowCompactionStrategy.builder().lastTurns(1).build()));

          assertThat(transcript(memory, JORDAN_SEGMENT.withSession("chat-3")))
              .extracting(MemoryMessage::content)
              .containsExactly("one", "two", "three");
        });
  }

  @Test
  void sessionCaptureCanBeSwitchedOffAndThenTheAdvisorCaptures() {
    WITH_SESSIONS
        .withPropertyValues("integrallis.memory.session.capture.enabled=false")
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              var client = client(context, new SessionFixtures.RecordingModel("Ack."));
              client.prompt().user("Hello.").advisors(session("chat-1")).call().content();

              assertThat(memory.session(JORDAN_SEGMENT.withSession("chat-1"))).isEmpty();
              assertThat(transcript(memory, MemoryScope.of("acme", "guest").withSession("chat-1")))
                  .extracting(MemoryMessage::content)
                  .containsExactly("Hello.", "Ack.");
            });
  }

  @Test
  void addingTheModuleRegistersTheCaptureAutoConfiguration() {
    assertThat(
            org.springframework.boot.context.annotation.ImportCandidates.load(
                org.springframework.boot.autoconfigure.AutoConfiguration.class,
                getClass().getClassLoader()))
        .contains(MemorySessionCaptureAutoConfiguration.class.getName());
  }

  @Test
  void theCustomEventTypesAreMemorysOwnNamespace() {
    assertThat(SessionMemoryEvents.RECALL).isEqualTo(EventType.of("MEMORY.RECALL"));
    assertThat(SessionMemoryEvents.ADMIT).isEqualTo(EventType.of("MEMORY.ADMIT"));
    assertThat(SessionMemoryEvents.RECALL.canCarryMessage()).isFalse();
  }
}
