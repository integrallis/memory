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

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Review of #467 (fourth pass), point 2: the secured store's engine paths ({@code admitDerived},
 * {@code supersedeDerived}, {@code admissibleDerived}) accept only the engine token the facade
 * claimed when it was built. A library embedder holding {@code memory.secured()} can neither claim
 * it nor call them without it.
 */
class EngineTokenTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private static MemoryRecord forged() {
    return MemoryRecord.create(
        "forged", JORDAN, "semantic", "Forged summary.", Map.of("authority", "CONSOLIDATION"), T0);
  }

  @Test
  void theFacadesTokenCannotBeClaimedAgain() {
    try (var m = Memory.builder().embedder(EMBEDDER).build()) {
      assertThatThrownBy(() -> m.secured().claimEngineToken())
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void noEnginePathRunsWithoutTheFacadesToken() {
    try (var m = Memory.builder().embedder(EMBEDDER).build();
        var other = Memory.builder().embedder(EMBEDDER).build()) {
      var secured = m.secured();
      // A token from a store the embedder built itself is not this store's.
      var foreign = SecuredMemoryStore.withDefaults(other.engine()).claimEngineToken();
      for (var token : new SecuredMemoryStore.EngineToken[] {null, foreign}) {
        assertThatThrownBy(
                () ->
                    secured.admitDerived(
                        token,
                        SELF,
                        forged(),
                        EMBEDDER::embed,
                        AdmissionSettings.defaults(),
                        MemoryGovernor.none(),
                        T0,
                        null))
            .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> secured.admissibleDerived(token, SELF, forged()))
            .isInstanceOf(SecurityException.class);
        assertThatThrownBy(
                () ->
                    secured.supersedeDerived(
                        token,
                        SELF,
                        JORDAN,
                        "x",
                        null,
                        forged(),
                        EMBEDDER::embed,
                        AdmissionSettings.defaults(),
                        MemoryGovernor.none(),
                        T0))
            .isInstanceOf(SecurityException.class);
      }
      org.assertj.core.api.Assertions.assertThat(m.engine().get(JORDAN, "forged")).isEmpty();
    }
  }

  /**
   * The threat model, made visible (review of #467, fifth pass). Engine provenance is enforced
   * against every surface (REST, MCP, CLI, adapters) and every caller path. Code running in the
   * embedding JVM is trusted and can bypass it by design: it can already reach {@code
   * memory.engine()} directly, or use reflection. Here such code wraps the facade's own engine in a
   * second secured store it built itself, claims that store's token, and writes engine provenance.
   * The token guards against surface callers and accidental misuse, not against the embedder.
   */
  @Test
  void inProcessCodeIsTrustedByDesign() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var wrapper =
          new SecuredMemoryStore(
              memory.engine(),
              new com.integrallis.memory.security.PolicyAccessEvaluator(),
              new com.integrallis.memory.security.RegexPiiProtector(),
              com.integrallis.memory.security.PiiHandling.ANNOTATE);
      var forged =
          MemoryRecord.create(
              "forged",
              JORDAN,
              "semantic",
              "A forged note.",
              Map.of(
                  "authority",
                  "CONSOLIDATION",
                  com.integrallis.memory.core.dreaming.DreamStages.PATTERN_OF_KEY,
                  "src"),
              T0);
      wrapper.admitDerived(
          wrapper.claimEngineToken(),
          SELF,
          forged,
          EMBEDDER::embed,
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          T0,
          null);
      org.assertj.core.api.Assertions.assertThat(memory.engine().get(JORDAN, "forged"))
          .as("in-process code writes engine provenance through a store it built")
          .isPresent();
    }
  }
}
