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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Erasing one tenant's segment leaves every other segment's admission lookups intact, without a
 * restart (#496). Record ids are unique only within a segment, so two tenants may hold the same
 * bare id; the erasure removed that id from every segment's claim-key, content-hash and
 * derived-source lookups, and the other tenant's vocabulary, duplicate detection, supersession and
 * derived-source cascade missed its record until a reopen rebuilt them.
 */
class ErasureLeavesOtherTenantsLookupsTest {

  private static final MemoryScope ACME = MemoryScope.of("acme", "jordan");
  private static final MemoryScope GLOBEX = MemoryScope.of("globex", "jordan");
  private static final Principal ACME_SELF = Principal.user("jordan", "acme");
  private static final Principal GLOBEX_SELF = Principal.user("jordan", "globex");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String GLOBEX_FACT = "Globex ships on Friday.";

  /** Every text on its own axis unless it is the same text: no near-duplicate noise. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[64];
          v[Math.floorMod(text.hashCode(), 64)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build();

  private static MemoryRecord claim(String id, MemoryScope scope, String predicate, String text) {
    return MemoryRecord.create(
        id,
        scope,
        "semantic",
        text,
        Map.of("authority", "HUMAN", "subject", "release", "predicate", predicate),
        T0);
  }

  @BeforeEach
  void twoTenantsShareARecordIdAndOneIsErased() {
    memory
        .engine()
        .derivedSourcePolicy(com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    // Each tenant holds a claim "x1" and a summary "d1" derived from it: the same bare ids in both.
    assertThat(memory.remember(ACME_SELF, claim("x1", ACME, "acme-rel", "Acme ships Monday.")))
        .isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(memory.remember(GLOBEX_SELF, claim("x1", GLOBEX, "globex-rel", GLOBEX_FACT)))
        .isInstanceOf(AdmissionDecision.Admitted.class);
    for (var scope : java.util.List.of(ACME, GLOBEX)) {
      memory.remember(
          scope == ACME ? ACME_SELF : GLOBEX_SELF,
          MemoryRecord.create(
              "d1",
              scope,
              "semantic",
              "A summary of " + scope.tenantId() + "'s release.",
              Map.of("authority", "HUMAN", Derivation.DERIVED_FROM_KEY, "x1"),
              T0));
    }
    assertThat(memory.knownPredicates(GLOBEX_SELF, GLOBEX, 10)).containsExactly("globex-rel");

    memory.erase(ACME_SELF, ACME, "dsar-acme");
  }

  @AfterEach
  void close() {
    memory.close();
  }

  @Test
  void theOtherTenantKeepsItsVocabulary() {
    assertThat(memory.knownPredicates(GLOBEX_SELF, GLOBEX, 10))
        .as("globex's predicates after acme's erasure, with no restart")
        .containsExactly("globex-rel");
  }

  @Test
  void theOtherTenantKeepsItsDuplicateDetection() {
    assertThat(memory.remember(GLOBEX_SELF, claim("x2", GLOBEX, "globex-rel", GLOBEX_FACT)))
        .as("restating globex's own fact after acme's erasure")
        .isInstanceOfSatisfying(
            AdmissionDecision.ExactDuplicate.class,
            duplicate -> assertThat(duplicate.existingId()).isEqualTo("x1"));
  }

  @Test
  void theOtherTenantKeepsItsSupersession() {
    assertThat(
            memory.remember(
                GLOBEX_SELF, claim("x3", GLOBEX, "globex-rel", "Globex ships on Tuesday.")))
        .as("a new value for globex's claim after acme's erasure")
        .isInstanceOfSatisfying(
            AdmissionDecision.Contradicts.class,
            contradicts -> assertThat(contradicts.invalidatedId()).isEqualTo("x1"));
    assertThat(memory.engine().get(GLOBEX, "x1").orElseThrow().validity().isOpenValidity())
        .isFalse();
  }

  @Test
  void theOtherTenantKeepsItsDerivedSourceCascade() {
    memory.invalidate(
        GLOBEX_SELF,
        GLOBEX,
        "x1",
        com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED);
    assertThat(memory.engine().get(GLOBEX, "d1").orElseThrow().validity().isOpenValidity())
        .as("globex's summary of a retracted source, after acme's erasure")
        .isFalse();
  }
}
