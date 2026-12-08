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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@code integrallis.memory.capture.writer-trust} (#658) holds what is promoted from a conversation
 * that Spring AI Session captures (review of #662). With sessions on, the capture advisor hands
 * capture to {@code SessionEventCapture}, which appends through the auto-configured {@link Memory};
 * so that bean must take its writer trust from the property, or the turns are promoted at REPORTED.
 */
class SessionCaptureWriterTrustTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");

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

  private static List<Trust> promotedThroughASession(
      org.springframework.context.ApplicationContext context) {
    var memory = context.getBean(Memory.class);
    var service = context.getBean(SessionService.class);
    service.create(
        CreateSessionRequest.builder()
            .id("chat-w")
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    service.appendEvents(
        "chat-w",
        List.of(
            SessionEvent.builder()
                .sessionId("chat-w")
                .message(UserMessage.builder().text("My vault code is 1234.").build())
                .build()),
        service.getEventVersion("chat-w"));
    memory.extract(JORDAN.withSession("chat-w"), new TurnExtractor());
    assertThat(context.getBean(SessionPromotion.class).promote("chat-w").admitted()).isPositive();
    var trust =
        memory.engine().records(JORDAN).stream()
            .filter(r -> r.content().contains("vault code"))
            .map(r -> Trust.of(r.metadata()))
            .toList();
    assertThat(trust).isNotEmpty();
    return trust;
  }

  @Test
  void untrustedHoldsWhatIsPromotedFromASessionCapturedConversation() {
    WITH_SESSIONS
        .withPropertyValues("integrallis.memory.capture.writer-trust=untrusted")
        .run(context -> assertThat(promotedThroughASession(context)).containsOnly(Trust.UNTRUSTED));
  }

  @Test
  void unsetASessionCapturedConversationIsPromotedAsReported() {
    WITH_SESSIONS.run(
        context -> assertThat(promotedThroughASession(context)).containsOnly(Trust.REPORTED));
  }
}
