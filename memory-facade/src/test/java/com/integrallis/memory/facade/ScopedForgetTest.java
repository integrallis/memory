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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #85: forget is previewable and bound. A dry run lists what a selector matches (at most 100); an
 * apply deletes only ids that dry run listed, refuses anything else, and yields a certificate that
 * names the selector and the authority.
 */
class ScopedForgetTest {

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

  private final Memory memory = Memory.builder().embedder(EMBEDDER).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void remember(String id, String type, String predicate, String text) {
    memory.remember(
        SELF,
        MemoryRecord.create(
            id,
            JORDAN,
            type,
            text,
            predicate == null
                ? Map.of("authority", "AGENT")
                : Map.of("authority", "AGENT", "subject", "jordan", "predicate", predicate),
            T0));
  }

  @Test
  void aDryRunListsWhatTheSelectorMatchesAndChangesNothing() {
    remember("e1", "episodic", null, "Attended the launch.");
    remember("e2", "episodic", null, "Lunch with Kim.");
    remember("s1", "semantic", "employer", "Jordan works at Acme.");

    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    assertThat(preview.ids()).containsExactlyInAnyOrder("e1", "e2");
    assertThat(preview.total()).isEqualTo(2);
    assertThat(memory.get(SELF, JORDAN, "e1")).as("a dry run deletes nothing").isPresent();
  }

  @Test
  void anApplyWithoutADryRunIsRefused() {
    remember("e1", "episodic", null, "Attended the launch.");

    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, "no-such-preview", List.of("e1"), WriteAuthority.HUMAN))
        .withMessageContaining("dry run");
    assertThat(memory.get(SELF, JORDAN, "e1")).isPresent();
  }

  @Test
  void anApplyNamingIdsOutsideTheDryRunIsRefusedWhole() {
    remember("e1", "episodic", null, "Attended the launch.");
    remember("s1", "semantic", "employer", "Jordan works at Acme.");
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, preview.previewId(), List.of("e1", "s1"), WriteAuthority.HUMAN))
        .withMessageContaining("s1");
    assertThat(memory.get(SELF, JORDAN, "e1")).as("refused whole, nothing deleted").isPresent();
  }

  @Test
  void anApplyFromTheDryRunDeletesExactlyThoseAndCertifiesSelectorAndAuthority() {
    remember("e1", "episodic", null, "Attended the launch.");
    remember("e2", "episodic", null, "Lunch with Kim.");
    remember("s1", "semantic", "employer", "Jordan works at Acme.");
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    var certificate =
        memory.forgetApply(SELF, JORDAN, preview.previewId(), List.of("e1"), WriteAuthority.HUMAN);

    assertThat(certificate.forgotten()).containsExactly("e1");
    assertThat(certificate.selector()).isEqualTo("type=episodic");
    assertThat(certificate.authority()).isEqualTo(WriteAuthority.HUMAN);
    assertThat(certificate.issuedBy()).isEqualTo("jordan");
    assertThat(memory.get(SELF, JORDAN, "e1")).isEmpty();
    assertThat(memory.get(SELF, JORDAN, "e2")).as("in the preview but not applied").isPresent();
    assertThat(memory.get(SELF, JORDAN, "s1")).isPresent();
    assertThatExceptionOfType(IllegalStateException.class)
        .as("a preview is used once")
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, preview.previewId(), List.of("e2"), WriteAuthority.HUMAN));
  }

  @Test
  void selectorsByPredicateAndTimeWindowAndTheCap() {
    remember("s1", "semantic", "employer", "Jordan works at Acme.");
    remember("s2", "semantic", "city", "Jordan lives in Lisbon.");
    assertThat(memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofPredicate("employer")).ids())
        .containsExactly("s1");
    assertThat(
            memory
                .forgetPreview(
                    SELF,
                    JORDAN,
                    ForgetSelector.recordedBetween(T0.minusSeconds(60), T0.plusSeconds(60)))
                .total())
        .isEqualTo(2);
    for (var i = 0; i < 105; i++) {
      remember("bulk" + i, "episodic", null, "Bulk note " + i + ".");
    }
    var capped = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
    assertThat(capped.ids()).hasSize(ForgetSelector.CAP);
    assertThat(capped.total()).isEqualTo(105);
  }
}
