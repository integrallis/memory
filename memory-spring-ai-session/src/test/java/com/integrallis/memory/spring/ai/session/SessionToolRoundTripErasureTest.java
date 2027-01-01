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
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionService;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * rr2 #861 on Spring AI Session: its event log is captured as working-memory turns, tool calls and
 * tool results included, each user turn stamped as the session's principal, and no tool-call ids
 * kept. The module's own repository (the Spring AI event log, registered as an erasure step) keeps
 * every event's words with no author or source-record link, so author-scoped erasure refuses on it
 * before any round trip is considered, whatever the shape: no certificate can say complete while
 * the log still holds the words. The id-less reply rule itself is covered at the facade
 * (SourceTurnErasureTest).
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

  private static void say(SessionService service, String session, List<Message> messages) {
    service.create(
        CreateSessionRequest.builder()
            .id(session)
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    messages.forEach(message -> service.appendMessage(session, message));
  }

  private static List<MemoryMessage> transcript(Memory memory, String session) {
    return memory.session(JORDAN.withSession(session)).map(m -> m.messages()).orElse(List.of());
  }

  @Test
  void aRoundTripIsNeverCertifiedErasedWhileTheEventLogHoldsIt() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          say(
              context.getBean(SessionService.class),
              "chat-1",
              List.of(
                  new UserMessage("What is in " + SECRET + ".png?"),
                  call("c1", "{\"file\":\"" + SECRET + ".png\"}"),
                  result("c1", SECRET + " is a badge"),
                  new AssistantMessage("It is the " + SECRET + " badge.")));
          assertThat(transcript(memory, "chat-1"))
              .extracting(MemoryMessage::role)
              .containsExactly(
                  MemoryMessage.Role.USER,
                  MemoryMessage.Role.ASSISTANT,
                  MemoryMessage.Role.TOOL,
                  MemoryMessage.Role.ASSISTANT);

          var before = transcript(memory, "chat-1");

          assertThatThrownBy(
                  () -> memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard"))
              .isInstanceOf(UnsupportedOperationException.class)
              .hasMessageContaining("does not support selected-record erasure");
          assertThat(transcript(memory, "chat-1")).isEqualTo(before);
        });
  }

  @Test
  void anInterleavedRoundTripRefusesChangingNothing() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          say(
              context.getBean(SessionService.class),
              "chat-2",
              List.of(
                  new UserMessage("What is in " + SECRET + ".png?"),
                  call("c1", "{\"file\":\"" + SECRET + ".png\"}"),
                  new UserMessage("And Brackenford217?"),
                  new AssistantMessage("Brackenford217 is a room."),
                  result("c1", SECRET + " is a badge"),
                  new AssistantMessage("It is the " + SECRET + " badge.")));
          var before = transcript(memory, "chat-2");
          assertThat(before).hasSize(6);

          assertThatThrownBy(
                  () -> memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard"))
              .isInstanceOf(UnsupportedOperationException.class)
              .hasMessageContaining("does not support selected-record erasure");
          assertThat(transcript(memory, "chat-2")).isEqualTo(before);
        });
  }
}
