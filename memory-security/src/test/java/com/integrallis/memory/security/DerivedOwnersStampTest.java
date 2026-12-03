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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.EngineProvenance;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Review of #487 at 23c76e4a: a 10,000-record cap on the derivation walk hid a privacy-on global
 * over more unowned leaves from every agent (readable at 9,800 leaves, not at 10,100), and fact
 * extraction writes about 20,000 records a segment. An engine derivation that names no agent is now
 * stamped at write time with the agents it restates ({@link EngineProvenance#RESTATES_AGENTS}, a
 * key only the engine writes), so a read needs no walk; only legacy records without the stamp are
 * walked, and their walk is capped far above realistic sizes, hiding when the cap is met.
 */
class DerivedOwnersStampTest {

  static final MemoryScope TEAM = MemoryScope.of("acme", "team");
  static final Principal BETA = Principal.agent("beta", "acme", "team");
  static final Principal ALPHA = Principal.agent("alpha", "acme", "team");
  static final Principal TIER =
      Principal.agent("consolidation", "acme", "team").withClearance(Sensitivity.RESTRICTED);
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");

  private static MemoryStore engine() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(3),
        null,
        RetrievalSettings.defaults().semanticOnly().withoutRecency());
  }

  /** {@code n} leaves no agent owns, plus one of {@code agent}'s when it is not null. */
  private static List<String> leaves(MemoryStore engine, int n, String agent) {
    var ids = new ArrayList<String>(n + 1);
    for (var i = 0; i < n; i++) {
      engine.remember(
          MemoryRecord.create(
              "l" + i, TEAM, MemoryType.SEMANTIC, "leaf " + i, Map.of("authority", "HUMAN"), T0),
          new float[] {0, 1, 0});
      ids.add("l" + i);
    }
    if (agent != null) {
      engine.remember(
          MemoryRecord.create(
              "own",
              TEAM.withAgent(agent),
              MemoryType.SEMANTIC,
              "an agent's leaf",
              Map.of("authority", "AGENT"),
              T0),
          new float[] {0, 1, 0});
      ids.add("own");
    }
    return ids;
  }

  private static MemoryRecord global(List<String> sources) {
    return MemoryRecord.create(
        "g1",
        TEAM,
        "summary.global",
        "A global summary.",
        Map.of(
            WriteAuthority.KEY,
            WriteAuthority.CONSOLIDATION.name(),
            Derivation.DERIVED_FROM_KEY,
            String.join(",", sources)),
        T1);
  }

  private static void deriveThroughTheEngine(SecuredMemoryStore store, MemoryRecord record) {
    store.admitDerived(
        store.claimEngineToken(),
        TIER,
        record,
        text -> new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1,
        null);
  }

  @Test
  void aPrivacyOnGlobalOverMoreThanTenThousandUnownedLeavesStaysReadableToAnAgent() {
    try (var engine = engine()) {
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));
      deriveThroughTheEngine(store, global(leaves(engine, 10_100, null)));

      assertThat(engine.get(TEAM, "g1").orElseThrow().metadata())
          .containsEntry(EngineProvenance.RESTATES_AGENTS, "");
      assertThat(store.get(BETA, TEAM, "g1")).isPresent();
    }
  }

  @Test
  void aStampedGlobalRestatingOneAgentsLeafIsThatAgentsOnly() {
    try (var engine = engine()) {
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));
      deriveThroughTheEngine(store, global(leaves(engine, 10_100, "alpha")));

      assertThat(engine.get(TEAM, "g1").orElseThrow().metadata())
          .containsEntry(EngineProvenance.RESTATES_AGENTS, "alpha");
      assertThat(store.get(BETA, TEAM, "g1")).isEmpty();
      assertThat(store.get(ALPHA, TEAM, "g1")).isPresent();
    }
  }

  @Test
  void aCallerCannotStateTheStamp() {
    try (var engine = engine()) {
      var store = SecuredMemoryStore.withDefaults(engine);
      var forged =
          MemoryRecord.create(
              "f1",
              TEAM,
              MemoryType.SEMANTIC,
              "forged",
              Map.of("authority", "HUMAN", EngineProvenance.RESTATES_AGENTS, ""),
              T1);
      assertThatThrownBy(
              () ->
                  store.admit(
                      Principal.user("team", "acme"),
                      forged,
                      text -> new float[] {1, 0, 0},
                      AdmissionSettings.defaults(),
                      MemoryGovernor.none(),
                      T1))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(EngineProvenance.RESTATES_AGENTS);
    }
  }

  @Test
  void aLegacyRecordIsWalkedUpToTheCapAndHiddenPastIt() {
    try (var engine = engine()) {
      var store = SecuredMemoryStore.withDefaults(engine);
      store.isolation(new IsolationPolicy(false, false, true, List.of()));
      assertThat(store.derivationWalkLimit()).isGreaterThanOrEqualTo(1_000_000);
      store.derivationWalkLimit(100);
      var ids = leaves(engine, 101, null);
      // Legacy: written straight to the engine, as consolidation wrote before the stamp existed.
      engine.remember(global(ids.subList(0, 100)), new float[] {1, 0, 0});
      var over = global(ids);
      engine.remember(
          MemoryRecord.create("g2", TEAM, over.typeId(), "Another.", over.metadata(), T1),
          new float[] {1, 0, 0});

      assertThat(store.get(BETA, TEAM, "g1")).as("100 sources, at the cap").isPresent();
      assertThat(store.get(BETA, TEAM, "g2")).as("101 sources, past the cap").isEmpty();
    }
  }
}
