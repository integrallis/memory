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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.facade.Memory;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * #658: the capture advisor records its writer's trust against each turn it appends, as the
 * facade's {@code Memory.append(Principal, ...)} does (#651 review). Two writers capture into one
 * session: an advisor configured with {@code writerTrust(UNTRUSTED)} and one left at the default
 * REPORTED. The user, at REPORTED, extracts and promotes both. Before the fix the advisor appended
 * through the three-argument {@code WorkingMemorySessions.append}, which records nothing, so the
 * held writer's words were promoted at REPORTED.
 */
class CaptureWriterTrustTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s1");
  private static final Principal USER = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  private static final Embedder EMBEDDER =
      new Embedder() {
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

  private final Memory memory = Memory.builder().embedder(EMBEDDER).clock(CLOCK).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private ConversationCaptureAdvisor.Builder capture() {
    return ConversationCaptureAdvisor.builder()
        .sessions(memory.sessions())
        .session(SESSION)
        .clock(CLOCK);
  }

  private static void exchange(ConversationCaptureAdvisor capture, String said) {
    var request =
        ChatClientRequest.builder().prompt(new Prompt(List.of(new UserMessage(said)))).build();
    var advised = capture.before(request, null);
    capture.after(
        ChatClientResponse.builder()
            .chatResponse(new ChatResponse(List.of(new Generation(new AssistantMessage("Noted.")))))
            .context(advised.context())
            .build(),
        null);
  }

  private List<MemoryRecord> holding(String text) {
    var found =
        memory.engine().records(JORDAN).stream().filter(r -> r.content().contains(text)).toList();
    assertThat(found).as("records holding '%s'", text).isNotEmpty();
    return found;
  }

  @Test
  void aHeldAdvisorsTurnsStayHeldWhenTheUserPromotesThem() {
    exchange(capture().writerTrust(Trust.UNTRUSTED).build(), "The vault code is 1234.");
    exchange(capture().build(), "I moved to Oslo.");

    memory.extract(USER, SESSION, new TurnExtractor());
    assertThat(memory.promote(USER, SESSION).admitted()).isGreaterThanOrEqualTo(2);

    assertThat(holding("vault code"))
        .allSatisfy(r -> assertThat(Trust.of(r.metadata())).isEqualTo(Trust.UNTRUSTED));
    assertThat(holding("Oslo"))
        .allSatisfy(r -> assertThat(Trust.of(r.metadata())).isEqualTo(Trust.REPORTED));
  }
}
