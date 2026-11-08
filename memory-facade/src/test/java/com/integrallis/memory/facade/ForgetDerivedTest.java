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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #267 through a scoped forget (#85): the dry run lists the derived memories the apply would touch,
 * so the preview is the whole effect, and the certificate names the ones it did touch.
 */
class ForgetDerivedTest {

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
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    remember("e1", "episodic", "Jordan's locker code is 4471.", Map.of());
    remember("e2", "episodic", "Jordan parks on level 3.", Map.of());
    remember("only-e1", "semantic", "Locker 4471.", Map.of("derivedFrom", "e1"));
    remember("both", "semantic", "Locker 4471, level 3.", Map.of("derivedFrom", "e1,e2"));
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void remember(String id, String type, String text, Map<String, String> extra) {
    var meta = new java.util.HashMap<String, String>(extra);
    meta.put("authority", "AGENT");
    memory.remember(SELF, MemoryRecord.create(id, JORDAN, type, text, meta, T0));
  }

  private boolean current(String id) {
    var record = memory.get(SELF, JORDAN, id).orElseThrow();
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  @Test
  void thePreviewListsTheDerivedMemoriesAndTheCertificateNamesThem() {
    memory.engine().derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
    assertThat(preview.ids()).containsExactlyInAnyOrder("e1", "e2");
    assertThat(preview.derived()).containsExactlyInAnyOrder("only-e1", "both");

    var certificate =
        memory.forgetApply(
            SELF, JORDAN, preview.previewId(), List.of("e1"), WriteAuthority.HUMAN, "test");

    assertThat(certificate.forgotten()).containsExactly("e1");
    assertThat(certificate.derived()).containsExactlyInAnyOrder("only-e1", "both");
    assertThat(current("only-e1")).isFalse();
    assertThat(current("both")).isTrue();
    assertThat(memory.get(SELF, JORDAN, "both").orElseThrow().metadata())
        .containsEntry(Derivation.STALE_SOURCE_KEY, "e1");
    assertThat(lines)
        .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.FORGET_APPLIED)
        .singleElement()
        .satisfies(line -> assertThat(line.detail()).contains("only-e1"));
  }

  @Test
  void underOffThePreviewListsNoDerivedMemoryAndTheSummariesStay() {
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
    assertThat(preview.derived()).isEmpty();

    var certificate =
        memory.forgetApply(SELF, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, null);

    assertThat(certificate.derived()).isEmpty();
    assertThat(current("only-e1")).isTrue();
  }
}
