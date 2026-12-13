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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.RoleLadders;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.review.ResolutionRefusedException;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RolePrecedenceTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "team");
  private static final Instant NOW = Instant.parse("2026-11-10T00:00:00Z");
  private static final MemoryStore.CandidateAccess ACCESS =
      MemoryStore.CandidateAccess.system("test: engine policy and durable review");

  private static MemoryStore store() {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(2),
            null,
            RetrievalSettings.defaults().semanticOnly());
    store.roleLadders(new RoleLadders(Map.of("acme", "vp > lead > engineer")));
    return store;
  }

  private static MemoryRecord claim(String id, String role, int day) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        "Atlas uses " + id + ".",
        Map.of(
            "author",
            id,
            "authorRoles",
            role,
            "subject",
            "atlas",
            "predicate",
            "database",
            "object",
            id,
            "authority",
            "HUMAN",
            "trust",
            "REPORTED"),
        Instant.parse("2026-11-0" + day + "T00:00:00Z"));
  }

  private static AdmissionDecision admit(MemoryStore store, MemoryRecord record) {
    return store.admit(
        record, new float[] {1, 0}, AdmissionSettings.defaults(), d -> {}, NOW, ACCESS);
  }

  @Test
  void explicitSupersessionCannotBypassTheGateAndQueuesOnlyOneItemOnRetry() {
    try (var store = store()) {
      admit(store, claim("Postgres", "vp", 1));
      store.admit(
          claim("MySQL", "engineer", 2),
          new float[] {0, 1},
          AdmissionSettings.defaults().withoutContradictionDetection(),
          d -> {},
          NOW,
          ACCESS);
      for (var attempt = 0; attempt < 2; attempt++) {
        assertThat(
                store.supersedeReading(
                    SCOPE, "Postgres", "MySQL", AdmissionSettings.defaults(), NOW, ACCESS))
            .isInstanceOf(AdmissionDecision.RoleOutranked.class);
      }
      assertThat(store.get(SCOPE, "Postgres").orElseThrow().validity().isOpenValidity()).isTrue();
      assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).hasSize(1);
      assertThat(store.get(SCOPE, "MySQL").orElseThrow().metadata())
          .containsEntry("review", "pending");
    }
  }

  @Test
  void trustAndAuthorityStillGateBeforeRolesAndHistoryDoesNotRetireTheOwner() {
    try (var store = store()) {
      admit(store, claim("Postgres", "engineer", 2).withMetadata("trust", "CORROBORATED"));
      assertThat(admit(store, claim("MySQL", "vp", 3)))
          .isInstanceOf(AdmissionDecision.ContradictsUntrusted.class);
    }
    try (var store = store()) {
      admit(store, claim("Postgres", "engineer", 2));
      store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "IMPORT"), Map.of()));
      assertThat(admit(store, claim("MySQL", "vp", 3)))
          .isInstanceOf(AdmissionDecision.SupersessionDenied.class);
    }
    try (var store = store()) {
      admit(store, claim("Postgres", "vp", 2));
      assertThat(admit(store, claim("MySQL", "engineer", 1)))
          .isInstanceOf(AdmissionDecision.Contradicts.class);
      assertThat(store.get(SCOPE, "Postgres").orElseThrow().validity().isOpenValidity()).isTrue();
      assertThat(store.get(SCOPE, "MySQL").orElseThrow().validity().isOpenValidity()).isFalse();
      assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).isEmpty();
    }
  }

  @Test
  void acceptingWithoutAuthenticatedRankIsRefusedAndJournalledWithoutChangingTheItem() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var store = store()) {
      store.admissionJournal(AdmissionJournal.inMemory(lines));
      admit(store, claim("Postgres", "vp", 1));
      admit(store, claim("MySQL", "engineer", 2));
      var item = store.reviewItems(SCOPE, ReviewItem.Status.OPEN).getFirst();
      assertThatThrownBy(
              () ->
                  store.resolve(
                      SCOPE,
                      item.id(),
                      ReviewResolution.Action.ACCEPT_CANDIDATE,
                      "unranked",
                      WriteAuthority.HUMAN,
                      Trust.REPORTED,
                      "approve",
                      NOW))
          .isInstanceOf(ResolutionRefusedException.class);
      assertThat(lines.getLast().outcome()).isEqualTo(AdmissionJournal.Outcome.REFUSED);
      assertThat(lines.getLast().otherId()).contains("Postgres");
      assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).hasSize(1);
      store.resolve(
          SCOPE,
          item.id(),
          ReviewResolution.Action.ACCEPT_CANDIDATE,
          "reviewer",
          WriteAuthority.HUMAN,
          Trust.REPORTED,
          Set.of("vp"),
          "approve",
          NOW);
      assertThat(store.get(SCOPE, "Postgres").orElseThrow().validity().isOpenValidity()).isFalse();
    }
  }

  @Test
  void aResolutionNeedsBothSufficientTrustAndSufficientRole() {
    try (var store = store()) {
      store.reviewQueue(true);
      admit(store, claim("Postgres", "vp", 1).withMetadata("trust", "AUTHORITATIVE"));
      assertThat(admit(store, claim("MySQL", "engineer", 2)))
          .isInstanceOf(AdmissionDecision.ContradictsUntrusted.class);
      var item = store.reviewItems(SCOPE, ReviewItem.Status.OPEN).getFirst();
      assertThatThrownBy(
              () ->
                  store.resolve(
                      SCOPE,
                      item.id(),
                      ReviewResolution.Action.ACCEPT_CANDIDATE,
                      "owner",
                      WriteAuthority.HUMAN,
                      Trust.REPORTED,
                      Set.of("vp"),
                      "approve",
                      NOW))
          .isInstanceOf(ResolutionRefusedException.class);
      assertThatThrownBy(
              () ->
                  store.resolve(
                      SCOPE,
                      item.id(),
                      ReviewResolution.Action.ACCEPT_CANDIDATE,
                      "junior",
                      WriteAuthority.HUMAN,
                      Trust.AUTHORITATIVE,
                      Set.of("engineer"),
                      "approve",
                      NOW))
          .isInstanceOf(ResolutionRefusedException.class);
      store.resolve(
          SCOPE,
          item.id(),
          ReviewResolution.Action.ACCEPT_CANDIDATE,
          "owner",
          WriteAuthority.HUMAN,
          Trust.AUTHORITATIVE,
          Set.of("vp"),
          "approve",
          NOW);
      assertThat(store.get(SCOPE, "Postgres").orElseThrow().validity().isOpenValidity()).isFalse();
    }
  }
}
