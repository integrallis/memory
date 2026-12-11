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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractionAttribution;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #269 with #72's trust rule (review N1): a restatement less trusted than the claim it repeats adds
 * no support, so it does not change the claim's speaker either. A user turn at {@code UNTRUSTED}
 * echoing an assistant's {@code REPORTED} claim leaves it the assistant's; a {@code REPORTED} user
 * turn restating an {@code UNTRUSTED} assistant claim supports it and makes it the user's. The same
 * holds when the restatement comes from another session: #72 merges support across sessions and
 * never lets one overwrite the held claim (owner decision 2026-12-08).
 */
class SpeakerMergeTrustTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "ada");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String CLAIM = "Ada works at Initech.";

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

  private static final FactExtractor FACTS =
      text ->
          text.contains("Initech")
              ? List.of(FactExtractor.Fact.single("ada", "employer", "Initech", CLAIM))
              : List.of();

  private final MemoryStore longTerm =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          null,
          RetrievalSettings.defaults().semanticOnly());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), longTerm);
  private Instant clock = T0;

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  private Instant tick() {
    clock = clock.plusSeconds(60);
    return clock;
  }

  private void say(MemoryScope session, MemoryMessage.Role role, String text, Trust trust) {
    var at = tick();
    sessions.append(session, MemoryMessage.of(role, text, at), at, trust);
  }

  private void promote(MemoryScope session) {
    var at = tick();
    sessions.extractAndStage(session, new TurnClaimExtractor(FACTS, List.of()), at);
    sessions.promote(
        session,
        EMBEDDER,
        AdmissionSettings.defaults()
            .withExtractionPolicy(
                ExtractionPolicy.defaults().withAttribution(ExtractionAttribution.RECORD)),
        MemoryGovernor.none(),
        at,
        true,
        WriteAuthority.AGENT,
        Trust.REPORTED,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"),
        java.util.Map.of());
  }

  private MemoryRecord claim() {
    var current =
        longTerm.records(USER).stream()
            .filter(r -> "Initech".equals(r.metadata().get("object")))
            .filter(r -> r.validity().isOpenValidity())
            .toList();
    assertThat(current).hasSize(1);
    return current.getFirst();
  }

  private static String speaker(MemoryRecord record) {
    return record.metadata().get(ExtractionAttribution.ASSERTED_BY_KEY);
  }

  @Test
  void aLessTrustedUserEchoInTheSameSessionLeavesTheAssistantsClaimTheAssistants() {
    var session = USER.withSession("s-1");
    say(session, MemoryMessage.Role.ASSISTANT, CLAIM, Trust.REPORTED);
    say(session, MemoryMessage.Role.USER, "Yes, " + CLAIM, Trust.UNTRUSTED);
    promote(session);

    assertThat(speaker(claim())).isEqualTo("assistant");
    assertThat(Trust.of(claim().metadata())).isEqualTo(Trust.REPORTED);
  }

  @Test
  void anAtLeastAsTrustedUserRestatementInTheSameSessionMakesItTheUsers() {
    var session = USER.withSession("s-1");
    say(session, MemoryMessage.Role.ASSISTANT, CLAIM, Trust.UNTRUSTED);
    say(session, MemoryMessage.Role.USER, "Yes, " + CLAIM, Trust.REPORTED);
    promote(session);

    assertThat(speaker(claim())).isEqualTo("user");
    assertThat(Trust.of(claim().metadata())).as("never raised").isEqualTo(Trust.UNTRUSTED);
  }

  /** Its own session's turns and the other sessions' turns that support it (#72). */
  private static int sources(MemoryRecord record) {
    return com.integrallis.memory.api.model.Derivation.sourceIdsOf(
                record.metadata().get(WorkingMemorySessions.SOURCE_TURNS))
            .size()
        + WorkingMemorySessions.TurnRef.decodeAll(
                record.metadata().get(WorkingMemorySessions.SOURCE_TURN_REFS))
            .size();
  }

  /** Another session restates a claim held from {@code first}: support merges across sessions. */
  private void restate(
      MemoryMessage.Role firstRole,
      Trust firstTrust,
      MemoryMessage.Role secondRole,
      Trust secondTrust) {
    var first = USER.withSession("s-1");
    say(first, firstRole, CLAIM, firstTrust);
    promote(first);
    var second = USER.withSession("s-2");
    say(second, secondRole, "Right, " + CLAIM, secondTrust);
    promote(second);
  }

  @Test
  void aLessTrustedAssistantRestatementFromAnotherSessionLeavesTheUsersClaimAsItWas() {
    restate(MemoryMessage.Role.USER, Trust.REPORTED, MemoryMessage.Role.ASSISTANT, Trust.UNTRUSTED);

    assertThat(speaker(claim())).isEqualTo("user");
    assertThat(Trust.of(claim().metadata())).isEqualTo(Trust.REPORTED);
    assertThat(sources(claim())).as("the lower-trust session adds no source").isEqualTo(1);
  }

  @Test
  void anAtLeastAsTrustedAssistantRestatementFromAnotherSessionKeepsTheUsersSpeaker() {
    restate(MemoryMessage.Role.USER, Trust.REPORTED, MemoryMessage.Role.ASSISTANT, Trust.REPORTED);

    assertThat(speaker(claim())).isEqualTo("user");
    assertThat(sources(claim())).isEqualTo(2);
  }

  @Test
  void anAtLeastAsTrustedUserRestatementFromAnotherSessionMakesTheAssistantsClaimTheUsers() {
    restate(MemoryMessage.Role.ASSISTANT, Trust.REPORTED, MemoryMessage.Role.USER, Trust.REPORTED);

    assertThat(speaker(claim())).isEqualTo("user");
    assertThat(sources(claim())).isEqualTo(2);
  }

  @Test
  void aLessTrustedUserRestatementFromAnotherSessionLeavesTheAssistantsClaimTheAssistants() {
    restate(MemoryMessage.Role.ASSISTANT, Trust.REPORTED, MemoryMessage.Role.USER, Trust.UNTRUSTED);

    assertThat(speaker(claim())).isEqualTo("assistant");
    assertThat(Trust.of(claim().metadata())).isEqualTo(Trust.REPORTED);
    assertThat(sources(claim())).isEqualTo(1);
  }
}
