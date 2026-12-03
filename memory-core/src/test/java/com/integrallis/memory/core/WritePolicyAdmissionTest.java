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
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #22: admission records whose authority a decision carries, and a per-scope policy decides who may
 * admit and who may supersede. A refusal is a decision and a journal line, never a silent drop.
 */
class WritePolicyAdmissionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final MemoryScope OTHER = MemoryScope.of("acme", "riley");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Map<String, String> CLAIM =
      Map.of("subject", "jordan", "predicate", "contact-preference");

  private MemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static MemoryRecord record(
      MemoryScope scope,
      String id,
      String content,
      Map<String, String> meta,
      WriteAuthority who,
      Instant at) {
    var metadata = new HashMap<>(meta);
    if (who != null) {
      metadata.put(WriteAuthority.KEY, who.name());
    }
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, content, metadata, at);
  }

  private AdmissionDecision admit(MemoryRecord candidate, float... embedding) {
    return store.admit(
        candidate,
        embedding,
        AdmissionSettings.defaults(),
        d -> {},
        T1,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void everyDecisionAndJournalLineCarriesTheWritersAuthority() {
    var decision =
        admit(
            record(SCOPE, "m1", "Jordan prefers email.", Map.of(), WriteAuthority.HOOK, T0),
            1,
            0,
            0);

    assertThat(decision.authority()).contains(WriteAuthority.HOOK);
    assertThat(lines)
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.authority()).contains(WriteAuthority.HOOK);
              assertThat(line.toJsonLine()).contains("\"authority\":\"HOOK\"");
            });
  }

  @Test
  void aWriteWithNoAuthorityIsJournalledAsUnspecifiedNotAsSomeoneElse() {
    admit(record(SCOPE, "m1", "Jordan prefers email.", Map.of(), null, T0), 1, 0, 0);
    assertThat(lines.getFirst().authority()).isEmpty();
    assertThat(lines.getFirst().toJsonLine()).contains("\"authority\":\"UNSPECIFIED\"");
  }

  @Test
  void anAuthorityThePolicyDoesNotAdmitIsRefusedAndTheRefusalIsAJournalLine() {
    store.writePolicies(
        WritePolicies.of(
            WritePolicy.permissive(),
            Map.of(SCOPE.segmentKey(), WritePolicy.of("HUMAN,PIPELINE", "HUMAN"))));

    var decision =
        admit(
            record(SCOPE, "m1", "Jordan prefers email.", Map.of(), WriteAuthority.AGENT, T0),
            1,
            0,
            0);

    assertThat(decision)
        .isInstanceOfSatisfying(
            AdmissionDecision.Refused.class,
            refused -> assertThat(refused.reason()).contains("AGENT").contains("may not admit"));
    assertThat(store.get(SCOPE, "m1")).as("a refused write is not stored").isEmpty();
    assertThat(lines)
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.REFUSED);
              assertThat(line.authority()).contains(WriteAuthority.AGENT);
            });
  }

  @Test
  void aPolicyIsPerScope() {
    store.writePolicies(
        WritePolicies.of(
            WritePolicy.permissive(),
            Map.of(SCOPE.segmentKey(), WritePolicy.of("HUMAN", "HUMAN"))));

    var elsewhere =
        admit(
            record(OTHER, "m1", "Riley prefers email.", Map.of(), WriteAuthority.AGENT, T0),
            1,
            0,
            0);

    assertThat(elsewhere).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  void aPolicyThatDeniesAgentSupersessionLeavesTheIncumbentAndJournalsTheRefusal() {
    store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "HUMAN,PIPELINE"), Map.of()));
    admit(record(SCOPE, "old", "Jordan prefers email.", CLAIM, WriteAuthority.HUMAN, T0), 1, 0, 0);

    var decision =
        admit(
            record(SCOPE, "new", "Jordan prefers phone.", CLAIM, WriteAuthority.AGENT, T1),
            0.9f,
            0.1f,
            0);

    assertThat(decision)
        .isInstanceOfSatisfying(
            AdmissionDecision.SupersessionDenied.class,
            denied -> {
              assertThat(denied.unseatedId()).isEqualTo("old");
              assertThat(denied.deniedAuthority()).isEqualTo(WriteAuthority.AGENT);
            });
    assertThat(store.get(SCOPE, "old").orElseThrow().validity().isValidAt(T1))
        .as("the incumbent keeps its validity")
        .isTrue();
    assertThat(store.get(SCOPE, "new"))
        .as("the candidate is still written: raw memory is never discarded")
        .isPresent();
    assertThat(lines.getLast().outcome()).isEqualTo(AdmissionJournal.Outcome.SUPERSESSION_REFUSED);
    assertThat(lines.getLast().detail()).contains("AGENT").contains("may not supersede");
  }

  @Test
  void anAuthorityAllowedToSupersedeStillSupersedes() {
    store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "HUMAN,PIPELINE"), Map.of()));
    admit(record(SCOPE, "old", "Jordan prefers email.", CLAIM, WriteAuthority.AGENT, T0), 1, 0, 0);

    var decision =
        admit(
            record(SCOPE, "new", "Jordan prefers phone.", CLAIM, WriteAuthority.HUMAN, T1),
            0.9f,
            0.1f,
            0);

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void theStoreReportsItsPolicyInItsSeams() {
    store.writePolicies(
        WritePolicies.of(
            WritePolicy.of("ALL", "HUMAN"),
            Map.of(SCOPE.segmentKey(), WritePolicy.of("HUMAN", "HUMAN"))));
    assertThat(store.writePolicies().describe())
        .contains("default: admit=ALL supersede=HUMAN")
        .contains("acme/jordan: admit=HUMAN supersede=HUMAN");
  }
}
