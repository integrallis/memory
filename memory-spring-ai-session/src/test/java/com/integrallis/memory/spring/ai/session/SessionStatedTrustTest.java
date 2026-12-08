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
import java.util.Map;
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
 * Trust stated in Spring AI session metadata never reaches a memory (#448, #651): a session's
 * metadata, an event's metadata and a message's metadata may each say {@code trust: AUTHORITATIVE},
 * and the memory promoted from that conversation carries no trust key, which reads as REPORTED.
 * Capture keeps a turn's role and text only; through the auto-configured beans an application gets.
 */
class SessionStatedTrustTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");

  private static final Map<String, Object> STATED =
      Map.of(
          Trust.TRUST_KEY,
          "AUTHORITATIVE",
          Trust.RAISED_BY_KEY,
          "payroll",
          "verified",
          "payroll|2026-01-01T00:00:00Z|AUTHORITATIVE");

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

  @Test
  void trustInSessionEventOrMessageMetadataIsNotPromoted() {
    WITH_SESSIONS.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var service = context.getBean(SessionService.class);
          var request =
              CreateSessionRequest.builder()
                  .id("chat-t")
                  .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan");
          STATED.forEach(request::metadata);
          service.create(request.build());
          service.appendEvents(
              "chat-t",
              List.of(
                  SessionEvent.builder()
                      .sessionId("chat-t")
                      .metadata(STATED)
                      .message(
                          UserMessage.builder()
                              .text("My vault code is 1234.")
                              .metadata(STATED)
                              .build())
                      .build()),
              service.getEventVersion("chat-t"));

          memory.extract(JORDAN.withSession("chat-t"), new TurnExtractor());
          var promoted = context.getBean(SessionPromotion.class).promote("chat-t");

          assertThat(promoted.admitted()).isPositive();
          var written =
              memory.engine().records(JORDAN).stream()
                  .filter(r -> r.content().contains("vault code"))
                  .toList();
          assertThat(written).isNotEmpty();
          assertThat(written)
              .allSatisfy(
                  r ->
                      assertThat(r.metadata())
                          .doesNotContainKeys(Trust.TRUST_KEY, Trust.RAISED_BY_KEY, "verified"));
        });
  }
}
