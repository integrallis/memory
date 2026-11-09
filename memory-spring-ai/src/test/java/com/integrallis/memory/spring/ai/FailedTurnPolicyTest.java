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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.FailedTurnPolicy;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.spring.ai.FailedModelCallTest.Answer;
import com.integrallis.memory.spring.ai.FailedModelCallTest.Failure;
import com.integrallis.memory.spring.ai.FailedModelCallTest.ScriptedModel;
import com.integrallis.memory.spring.ai.FailedModelCallTest.Stream;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.client.ChatClient;

/**
 * #296: both failed-turn policies, side by side, through a real {@link ChatClient}. The owner
 * chooses one before merge; each test states what the transcript holds under each, and what both
 * share: the model's exception reaches the application unchanged, extraction is never offered the
 * failed question, and the next turn's recall never presents it.
 */
class FailedTurnPolicyTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s1");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final SecuredMemoryStore secured = SecuredMemoryStore.withDefaults(engine);
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private ConversationCaptureAdvisor capture(FailedTurnPolicy policy) {
    return ConversationCaptureAdvisor.builder()
        .sessions(sessions)
        .session(SESSION)
        .clock(CLOCK)
        .failedTurns(policy)
        .build();
  }

  private MemoryRecallAdvisor recall() {
    return MemoryRecallAdvisor.builder()
        .store(secured)
        .actingAs(SELF, JORDAN)
        .embedder(EMBEDDER)
        .clock(CLOCK)
        .build();
  }

  /** The transcript as a reader of the session sees it, a failed turn marked as one. */
  private List<String> transcript() {
    return sessions
        .get(SESSION, T0)
        .map(s -> s.messages().stream().map(FailedTurnPolicyTest::line).toList())
        .orElse(List.of());
  }

  private List<String> context() {
    return sessions
        .get(SESSION, T0)
        .map(s -> s.contextMessages().stream().map(FailedTurnPolicyTest::line).toList())
        .orElse(List.of());
  }

  private static String line(MemoryMessage m) {
    return m.role() + (m.isFailed() ? " [failed] " : " ") + m.content();
  }

  private List<String> extractAndPromote() {
    var offered = new ArrayList<String>();
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(line(m)));
          return messages.stream()
              .filter(m -> m.role() == MemoryMessage.Role.USER)
              .map(m -> ExtractedMemory.semantic(m.content()))
              .toList();
        },
        T0);
    sessions.promote(
        SESSION, EMBEDDER, AdmissionSettings.defaults(), MemoryGovernor.none(), T0, true);
    return offered;
  }

  @Test
  void theDefaultIsTheRecommendedPolicy() {
    assertThat(FailedTurnPolicy.DEFAULT).isEqualTo(FailedTurnPolicy.ROLL_BACK);
  }

  @ParameterizedTest
  @EnumSource(FailedTurnPolicy.class)
  void aFailedCallThenAnAnsweredOne(FailedTurnPolicy policy) {
    var down = new IllegalStateException("model down");
    var model = new ScriptedModel().then(new Failure(down)).then(new Answer("I do not know."));
    var chat = ChatClient.builder(model).defaultAdvisors(capture(policy), recall()).build();

    assertThatThrownBy(() -> chat.prompt().user("I moved to Lisbon.").call().content())
        .isSameAs(down);
    var offered = extractAndPromote();
    chat.prompt().user("Did I move to Lisbon?").call().content();

    if (policy == FailedTurnPolicy.ROLL_BACK) {
      assertThat(transcript())
          .containsExactly("USER Did I move to Lisbon?", "ASSISTANT I do not know.");
    } else {
      assertThat(transcript())
          .containsExactly(
              "USER [failed] I moved to Lisbon.",
              "USER Did I move to Lisbon?",
              "ASSISTANT I do not know.");
    }
    assertThat(context()).containsExactly("USER Did I move to Lisbon?", "ASSISTANT I do not know.");
    assertThat(offered).isEmpty();
    var sent = new StringBuilder();
    model.prompts.get(1).getInstructions().forEach(m -> sent.append(m.getText()).append('\n'));
    assertThat(sent.toString()).doesNotContain("I moved to Lisbon.");
  }

  @ParameterizedTest
  @EnumSource(FailedTurnPolicy.class)
  void aStreamThatFailsMidAnswer(FailedTurnPolicy policy) {
    var cut = new IllegalStateException("connection reset");
    var model = new ScriptedModel().then(new Stream(List.of("You moved ", "to Lis"), cut));
    var chat = ChatClient.builder(model).defaultAdvisors(capture(policy), recall()).build();

    assertThatThrownBy(
            () -> chat.prompt().user("I moved to Lisbon.").stream().content().collectList().block())
        .isSameAs(cut);

    // The partial answer is stored under neither policy.
    if (policy == FailedTurnPolicy.ROLL_BACK) {
      assertThat(transcript()).isEmpty();
    } else {
      assertThat(transcript()).containsExactly("USER [failed] I moved to Lisbon.");
    }
    assertThat(context()).isEmpty();
    assertThat(extractAndPromote()).isEmpty();
  }

  /** A stream the caller abandons before it completes settles the turn like a failure. */
  @ParameterizedTest
  @EnumSource(FailedTurnPolicy.class)
  void aStreamCancelledBeforeItCompletes(FailedTurnPolicy policy) {
    var model = new ScriptedModel().then(new Stream(List.of("You moved ", "to Lisbon."), null));
    var chat = ChatClient.builder(model).defaultAdvisors(capture(policy)).build();

    chat.prompt().user("I moved to Lisbon.").stream().content().take(1).blockLast();

    if (policy == FailedTurnPolicy.ROLL_BACK) {
      assertThat(transcript()).isEmpty();
    } else {
      assertThat(transcript()).containsExactly("USER [failed] I moved to Lisbon.");
    }
  }
}
