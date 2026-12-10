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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractionAttribution;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #269, review of #672: the readings a user's correction closes beside the incumbent under
 * speaker-precedence are held to the rules admission holds the incumbent to, all checked before
 * anything is written.
 *
 * <ul>
 *   <li>Valid time: a reading valid from after the correction is not closed by it (an earlier claim
 *       arriving late is history), so admission never closes a reading before it began.
 *   <li>The update gate: with it on, a reading the correction does not measure as an update of is
 *       left open, as an incumbent would be.
 *   <li>Speakers: only user- and assistant-asserted readings are closed; a reading of any other
 *       speaker left open beside the incumbent stays as admission left it.
 * </ul>
 */
class SpeakerPrecedenceBesideTest {

  private static final MemoryScope ADA = MemoryScope.of("acme", "ada");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant NOW = T0.plusSeconds(10_000);
  private static final AdmissionSettings PRECEDENCE =
      AdmissionSettings.defaults()
          .withExtractionPolicy(
              ExtractionPolicy.defaults()
                  .withAttribution(ExtractionAttribution.SPEAKER_PRECEDENCE));

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          null,
          RetrievalSettings.defaults().semanticOnly());
  private final List<AdmissionJournal.Entry> journal = new ArrayList<>();
  private int step;

  {
    store.admissionJournal(AdmissionJournal.inMemory(journal));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static MemoryRecord claim(
      String id, String employer, String speaker, String trust, Instant from, boolean signal) {
    var metadata = new HashMap<String, String>();
    metadata.put("subject", "ada");
    metadata.put("predicate", "employer");
    metadata.put("object", employer);
    metadata.put("authority", "AGENT");
    metadata.put(ExtractionAttribution.ASSERTED_BY_KEY, speaker);
    metadata.put("trust", trust);
    if (signal) {
      metadata.put("updateSignal", "true");
    }
    return MemoryRecord.create(
        id, ADA, "semantic", "Ada works at " + employer + ".", metadata, from);
  }

  private static float[] axis(int i) {
    var vector = new float[16];
    vector[i] = 1;
    return vector;
  }

  private AdmissionDecision admit(MemoryRecord record, float[] vector, AdmissionSettings settings) {
    return store.admit(
        record,
        vector,
        settings,
        MemoryGovernor.none(),
        NOW.plusSeconds(step++),
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }

  private boolean open(String id) {
    return store.get(ADA, id).orElseThrow().validity().isOpenValidity();
  }

  /** The review's repro: a held reading valid from after the user's correction. */
  @Test
  void aReadingValidFromAfterTheCorrectionIsNotClosedByIt() {
    admit(
        claim("U1", "Acme", "user", "CORROBORATED", T0.plusSeconds(100), false),
        axis(1),
        PRECEDENCE);
    admit(
        claim("A", "Globex", "assistant", "REPORTED", T0.plusSeconds(300), false),
        axis(2),
        PRECEDENCE);
    var before = journal.size();

    var decision =
        admit(
            claim("U2", "Initech", "user", "CORROBORATED", T0.plusSeconds(200), false),
            axis(3),
            PRECEDENCE);

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(((AdmissionDecision.Contradicts) decision).alsoClosed())
        .as("A begins after U2 and is not closed by it")
        .isEmpty();
    assertThat(open("U1")).isFalse();
    assertThat(open("U2")).isTrue();
    assertThat(open("A")).isTrue();
    assertThat(journal.size()).as("the correction is journalled").isGreaterThan(before);
  }

  /**
   * U1 (the user's, CORROBORATED) is the incumbent; the assistant's A (REPORTED) stands beside it,
   * by the trust gate. The correction U2 is signalled and has U1's vector, orthogonal to A's.
   */
  private void userAndAssistantBeside() {
    admit(
        claim("U1", "Acme", "user", "CORROBORATED", T0.plusSeconds(100), false),
        axis(1),
        PRECEDENCE);
    assertThat(
            admit(
                claim("A", "Globex", "assistant", "REPORTED", T0.plusSeconds(200), false),
                axis(2),
                PRECEDENCE))
        .isInstanceOf(AdmissionDecision.ContradictsUntrusted.class);
  }

  /** With the update gate on, a reading the correction is not measured as an update of stays. */
  @Test
  void theUpdateGateHoldsForEveryReadingTheCorrectionWouldClose() {
    userAndAssistantBeside();

    var decision =
        admit(
            claim("U2", "Initech", "user", "CORROBORATED", T0.plusSeconds(300), true),
            axis(1),
            PRECEDENCE.withUpdateGate(true, 0.5));

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(((AdmissionDecision.Contradicts) decision).closedIds()).containsExactly("U1");
    assertThat(open("U1")).isFalse();
    assertThat(open("A")).as("not measured as an update of A").isTrue();
  }

  /** Without the gate the same correction closes both, so the gate is what kept A open. */
  @Test
  void withoutTheUpdateGateTheSameCorrectionClosesBoth() {
    userAndAssistantBeside();

    var decision =
        admit(
            claim("U2", "Initech", "user", "CORROBORATED", T0.plusSeconds(300), true),
            axis(1),
            PRECEDENCE);

    assertThat(((AdmissionDecision.Contradicts) decision).closedIds())
        .containsExactlyInAnyOrder("U1", "A");
  }

  @Test
  void aCorrectionLeavesAnUnattributedReadingOpen() {
    userAndAssistantBeside();
    var legacy =
        claim("legacy", "Hooli", "tool", "UNTRUSTED", T0.plusSeconds(150), false)
            .withoutMetadata(ExtractionAttribution.ASSERTED_BY_KEY);
    assertThat(admit(legacy, axis(4), PRECEDENCE))
        .isInstanceOf(AdmissionDecision.ContradictsUntrusted.class);

    var decision =
        admit(
            claim("U2", "Initech", "user", "CORROBORATED", T0.plusSeconds(300), false),
            axis(3),
            PRECEDENCE);

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(((AdmissionDecision.Contradicts) decision).closedIds())
        .containsExactlyInAnyOrder("U1", "A");
    assertThat(open("legacy")).as("a claim recorded before attribution was enabled").isTrue();
    assertThat(open("U2")).isTrue();
  }

  /** A reading of another speaker, left open beside the incumbent, is not closed by the rule. */
  @Test
  void onlyUserAndAssistantReadingsAreClosedBesideTheIncumbent() {
    admit(claim("U1", "Acme", "user", "REPORTED", T0.plusSeconds(100), false), axis(1), PRECEDENCE);
    // An untrusted tool reading is written beside U1 (the trust gate), and stays open.
    assertThat(
            admit(
                claim("T", "Hooli", "tool", "UNTRUSTED", T0.plusSeconds(150), false),
                axis(4),
                PRECEDENCE))
        .isInstanceOf(AdmissionDecision.ContradictsUntrusted.class);
    admit(
        claim("A", "Globex", "assistant", "REPORTED", T0.plusSeconds(200), false),
        axis(2),
        PRECEDENCE);

    var decision =
        admit(
            claim("U2", "Initech", "user", "REPORTED", T0.plusSeconds(300), false),
            axis(3),
            PRECEDENCE);

    assertThat(((AdmissionDecision.Contradicts) decision).closedIds())
        .containsExactlyInAnyOrder("U1", "A");
    assertThat(open("T")).as("a tool's reading is not the rule's to close").isTrue();
  }

  /**
   * #704 (M25): on a many-valued relation a second value stands beside the first, so a correction
   * reaches adjudication only when the typed decision gate overrides cardinality, and the gate
   * judged the pair it was shown, the correction against the incumbent. Another value on the key is
   * not closed beside the incumbent: the gate never said the correction contradicts it.
   */
  @Test
  void aGateOverridingCardinalityClosesOnlyTheIncumbentOfAManyValuedRelation() {
    store.predicateSchema(
        com.integrallis.memory.api.inference.PredicateResolver.using(
            com.integrallis.memory.api.inference.PredicateVocabulary.of(
                java.util.Map.of(
                    "employer",
                    new com.integrallis.memory.api.inference.PredicateVocabulary.Term(
                        "employer", java.util.Optional.of(false), java.util.Optional.empty())))));
    store.typedDecisionGate(
        (candidate, incumbent) ->
            new com.integrallis.memory.api.admission.TypedDecisionGate.Result(
                candidate.id().equals("U2")
                    ? com.integrallis.memory.api.admission.TypedDecisionGate.Decision.CONTRADICTS
                    : com.integrallis.memory.api.admission.TypedDecisionGate.Decision.NEW,
                0.95));
    admit(
        claim("U1", "Acme", "user", "CORROBORATED", T0.plusSeconds(100), false),
        axis(1),
        PRECEDENCE);
    admit(
        claim("A", "Globex", "assistant", "REPORTED", T0.plusSeconds(200), false),
        axis(2),
        PRECEDENCE);
    assertThat(open("U1")).isTrue();
    assertThat(open("A")).as("a second value of a many-valued relation").isTrue();

    var decision =
        admit(
            claim("U2", "Initech", "user", "CORROBORATED", T0.plusSeconds(300), false),
            axis(3),
            PRECEDENCE);

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(((AdmissionDecision.Contradicts) decision).closedIds())
        .as("the incumbent the gate judged, and nothing beside it")
        .containsExactly("U1");
    assertThat(open("A")).isTrue();
  }
}
