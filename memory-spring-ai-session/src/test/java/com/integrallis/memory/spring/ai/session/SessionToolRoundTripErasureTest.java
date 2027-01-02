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
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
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
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * #871: Spring AI Session keeps each tool call's id with its turn, so author erasure binds every
 * tool result to its call (#861's rules) and erases a tool chat from working memory and from the
 * session log alike. Every turn of a Spring AI session is its principal's, so the principal's
 * erasure takes the log's words with it (recall queries and summaries included), and another
 * principal's sessions are untouched. Concurrent round trips whose calls reuse one synthetic id
 * cannot be bound and refuse.
 */
class SessionToolRoundTripErasureTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal OWNER = Principal.user("jordan", "acme");
  private static final String SECRET = "Quillmarsh562";

  @Configuration
  static class WithEmbedder {
    @Bean
    Embedder embedder() {
      return SessionFixtures.wordEmbedder();
    }
  }

  private static final ApplicationContextRunner WITH_SESSIONS =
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

  /** The id a Models local chat model gives a response's {@code index}th call (models-api). */
  private static String synthetic(int index) {
    return String.format("%09d", index);
  }

  private static AssistantMessage call(String id, String arguments) {
    return AssistantMessage.builder()
        .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", "lookup", arguments)))
        .build();
  }

  private static ToolResponseMessage result(String id, String data) {
    return ToolResponseMessage.builder()
        .responses(List.of(new ToolResponseMessage.ToolResponse(id, "lookup", data)))
        .build();
  }

  private static void open(SessionService service, String session, String principal) {
    service.create(
        CreateSessionRequest.builder()
            .id(session)
            .metadata(SessionAttributes.PRINCIPAL_NAME, principal)
            .build());
  }

  private static void say(SessionService service, String session, List<Message> messages) {
    messages.forEach(message -> service.appendMessage(session, message));
  }

  private static List<MemoryMessage> transcript(Memory memory, MemoryScope scope, String session) {
    return memory.session(scope.withSession(session)).map(m -> m.messages()).orElse(List.of());
  }

  private static List<SessionEvent> log(AssertableApplicationContext context, String session) {
    return context.getBean(MemorySessionRepository.class).findEvents(session, EventFilter.all());
  }

  /** Whether any event of the session's log holds {@code text}: words, tool data or payload. */
  private static boolean logHolds(
      AssertableApplicationContext context, String session, String text) {
    for (var event : log(context, session)) {
      var words = new StringBuilder(String.valueOf(event.getPayload()));
      if (event.hasMessage()) {
        var message = event.getMessage();
        words.append(message.getText());
        if (message instanceof AssistantMessage assistant && assistant.hasToolCalls())
          assistant.getToolCalls().forEach(call -> words.append(call.arguments()));
        if (message instanceof ToolResponseMessage results)
          results.getResponses().forEach(response -> words.append(response.responseData()));
      }
      if (words.toString().contains(text)) return true;
    }
    return false;
  }

  private static List<Message> roundTrip(String id, String subject) {
    return List.of(
        new UserMessage("What is in " + subject + ".png?"),
        call(id, "{\"file\":\"" + subject + ".png\"}"),
        result(id, subject + " is a badge"),
        new AssistantMessage("It is the " + subject + " badge."));
  }

  @Test
  void aToolRoundTripIsErasedFromWorkingMemoryAndTheLog() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var service = context.getBean(SessionService.class);
          open(service, "chat-1", "jordan");
          say(service, "chat-1", roundTrip("c1", SECRET));
          assertThat(transcript(memory, JORDAN, "chat-1")).hasSize(4);

          var certificate =
              memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard");

          assertThat(certificate.complete()).isTrue();
          assertThat(transcript(memory, JORDAN, "chat-1"))
              .noneMatch(turn -> turn.content().contains(SECRET));
          assertThat(logHolds(context, "chat-1", SECRET)).isFalse();
        });
  }

  /** One person's round trips, each numbering its call from zero as a local model does. */
  @Test
  void repeatedRoundTripsWithTheSameSyntheticIdAreErased() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var service = context.getBean(SessionService.class);
          open(service, "chat-1", "jordan");
          say(service, "chat-1", roundTrip(synthetic(0), SECRET));
          say(service, "chat-1", roundTrip(synthetic(0), SECRET + "-again"));

          var certificate =
              memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard");

          assertThat(certificate.complete()).isTrue();
          assertThat(transcript(memory, JORDAN, "chat-1"))
              .noneMatch(turn -> turn.content().contains(SECRET));
          assertThat(logHolds(context, "chat-1", SECRET)).isFalse();
        });
  }

  /**
   * Two concurrent requests in one session whose calls both carry "000000000": which result answers
   * which call cannot be told, so the erasure refuses and changes nothing.
   */
  @Test
  void concurrentRoundTripsWithARepeatedSyntheticIdRefuse() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var service = context.getBean(SessionService.class);
          open(service, "chat-1", "jordan");
          say(
              service,
              "chat-1",
              List.of(
                  new UserMessage("What is in " + SECRET + ".png?"),
                  call(synthetic(0), "{\"file\":\"" + SECRET + ".png\"}"),
                  new UserMessage("And Brackenford217?"),
                  call(synthetic(0), "{\"room\":\"Brackenford217\"}"),
                  result(synthetic(0), "Brackenford217 is a room"),
                  new AssistantMessage("Brackenford217 is a room."),
                  result(synthetic(0), SECRET + " is a badge"),
                  new AssistantMessage("It is the " + SECRET + " badge.")));
          var before = transcript(memory, JORDAN, "chat-1");
          var beforeLog = log(context, "chat-1");

          assertThatThrownBy(
                  () -> memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard"))
              .isInstanceOf(UnsupportedOperationException.class)
              .hasMessageContaining("answer");
          assertThat(transcript(memory, JORDAN, "chat-1")).isEqualTo(before);
          assertThat(log(context, "chat-1")).hasSameSizeAs(beforeLog);
        });
  }

  /**
   * The principal's recall events (their query is the principal's words) go with them; another
   * principal's session in the tenant, and a session the principal opens after the erasure, stay.
   */
  @Test
  void theLogsOtherWordsGoWithThePrincipalAndOthersSessionsStay() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var service = context.getBean(SessionService.class);
          open(service, "chat-1", "jordan");
          say(service, "chat-1", roundTrip("c1", SECRET));
          service.appendEvents(
              "chat-1",
              List.of(
                  SessionMemoryEvents.recall(
                      "chat-1", JORDAN, "what is in " + SECRET + ".png", List.of()),
                  // A summary a compaction wrote: a message working memory never takes in.
                  SessionEvent.builder()
                      .sessionId("chat-1")
                      .message(new AssistantMessage("Summary: Jordan asked about " + SECRET))
                      .metadata(SessionEvent.METADATA_SYNTHETIC, true)
                      .build()),
              service.getEventVersion("chat-1"));
          open(service, "chat-riley", "riley");
          say(service, "chat-riley", roundTrip("c1", "Brackenford217"));

          memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard");
          memory.purgePending();

          assertThat(logHolds(context, "chat-1", SECRET)).isFalse();
          assertThat(logHolds(context, "chat-riley", "Brackenford217")).isTrue();
          open(service, "chat-2", "jordan");
          say(service, "chat-2", roundTrip("c1", "Willowglass"));
          service.appendEvents(
              "chat-2",
              List.of(SessionMemoryEvents.recall("chat-2", JORDAN, "Brackenmoor query", List.of())),
              service.getEventVersion("chat-2"));
          // The restore guards re-check every erasure the ledger holds: a session opened after
          // this one is a new write and stays.
          memory.erasurePurge().resume();
          assertThat(logHolds(context, "chat-2", "Willowglass")).isTrue();
          assertThat(logHolds(context, "chat-2", "Brackenmoor query")).isTrue();
          assertThat(transcript(memory, JORDAN, "chat-2")).hasSize(4);
        });
  }

  /** An event of a kind this module does not know may hold anyone's words: the erasure refuses. */
  @Test
  void anUnknownCustomEventRefusesChangingNothing() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var service = context.getBean(SessionService.class);
          open(service, "chat-1", "jordan");
          say(service, "chat-1", roundTrip("c1", SECRET));
          service.appendEvents(
              "chat-1",
              List.of(
                  SessionEvent.builder()
                      .sessionId("chat-1")
                      .type(EventType.of("APP.NOTE"))
                      .payload("note", SECRET + " was mentioned")
                      .build()),
              service.getEventVersion("chat-1"));
          var beforeLog = log(context, "chat-1");

          assertThatThrownBy(
                  () -> memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard"))
              .isInstanceOf(UnsupportedOperationException.class)
              .hasMessageContaining("APP.NOTE");
          assertThat(log(context, "chat-1")).hasSameSizeAs(beforeLog);
          assertThat(transcript(memory, JORDAN, "chat-1")).hasSize(4);
        });
  }
}
