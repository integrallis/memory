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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.facade.Memory;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@code integrallis.memory.capture.writer-trust} (#658) reaches the auto-configured {@link
 * ConversationCaptureAdvisor}: unset, captured turns are promoted as they always were (REPORTED,
 * nothing recorded); {@code untrusted}, what is promoted from them stays held, whoever promotes it;
 * an unknown level, or one above REPORTED (which would record nothing), stops the context and names
 * the property.
 */
class MemoryAutoConfigurationCaptureTrustTest {

  private static final Principal USER = Principal.user("default", "default");
  private static final MemoryScope DEFAULTS = MemoryScope.of("default", "default");
  private static final MemoryScope SESSION =
      DEFAULTS.withSession(ConversationCaptureAdvisor.DEFAULT_CONVERSATION_ID);

  @Configuration(proxyBeanMethods = false)
  static class Fixture {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };
    }
  }

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(MemoryAutoConfiguration.class))
          .withUserConfiguration(Fixture.class);

  /** One exchange through the auto-configured advisor, then the user extracts and promotes. */
  private static List<Trust> promotedTrust(ApplicationContext context) {
    var capture = context.getBean(ConversationCaptureAdvisor.class);
    var memory = context.getBean(Memory.class);
    var request =
        ChatClientRequest.builder()
            .prompt(new Prompt(List.of(new UserMessage("The vault code is 1234."))))
            .build();
    var advised = capture.before(request, null);
    capture.after(
        ChatClientResponse.builder()
            .chatResponse(new ChatResponse(List.of(new Generation(new AssistantMessage("Noted.")))))
            .context(advised.context())
            .build(),
        null);
    memory.extract(USER, SESSION, new TurnExtractor());
    assertThat(memory.promote(USER, SESSION).admitted()).isPositive();
    var trust =
        memory.engine().records(DEFAULTS).stream()
            .filter(r -> r.content().contains("vault code"))
            .map(r -> Trust.of(r.metadata()))
            .toList();
    assertThat(trust).isNotEmpty();
    return trust;
  }

  @Test
  void unsetCapturedTurnsArePromotedAsReported() {
    runner.run(context -> assertThat(promotedTrust(context)).containsOnly(Trust.REPORTED));
  }

  @Test
  void untrustedHoldsWhatIsPromotedFromTheCapturedTurns() {
    runner
        .withPropertyValues("integrallis.memory.capture.writer-trust=untrusted")
        .run(context -> assertThat(promotedTrust(context)).containsOnly(Trust.UNTRUSTED));
  }

  @Test
  void anUnknownLevelStopsTheContextAndNamesTheProperty() {
    refuses("integrallis.memory.capture.writer-trust=trusted");
  }

  @Test
  void aLevelAboveReportedStopsTheContextRatherThanRecordingNothing() {
    refuses("integrallis.memory.capture.writer-trust=authoritative");
  }

  private void refuses(String property) {
    runner
        .withPropertyValues(property)
        .run(
            context ->
                assertThat(context)
                    .getFailure()
                    .rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("integrallis.memory.capture.writer-trust"));
  }

  @Configuration(proxyBeanMethods = false)
  static class OwnAdvisor {
    @Bean
    ConversationCaptureAdvisor conversationCaptureAdvisor() {
      return ConversationCaptureAdvisor.builder()
          .sessions(Memory.builder().embedder(new Fixture().embedder()).build().sessions())
          .session(SESSION)
          .build();
    }
  }

  /**
   * Review of #662: an invalid level stops startup even when the advisor bean is not built here.
   */
  @Test
  void anUnknownLevelStopsTheContextWhenTheApplicationDefinesItsOwnAdvisor() {
    runner
        .withUserConfiguration(OwnAdvisor.class)
        .withPropertyValues("integrallis.memory.capture.writer-trust=bogus")
        .run(context -> assertThat(context).getFailure().hasStackTraceContaining(PROPERTY));
  }

  @Test
  void anUnknownLevelStopsTheContextWhenThereIsNoMemoryBean() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(MemoryAutoConfiguration.class))
        .withPropertyValues("integrallis.memory.capture.writer-trust=bogus")
        .run(context -> assertThat(context).getFailure().hasStackTraceContaining(PROPERTY));
  }

  @Test
  void theLevelIsReadWithSpacesAndAnyCase() {
    runner
        .withPropertyValues("integrallis.memory.capture.writer-trust= Untrusted ")
        .run(context -> assertThat(promotedTrust(context)).containsOnly(Trust.UNTRUSTED));
  }

  private static final String PROPERTY = "integrallis.memory.capture.writer-trust";
}
