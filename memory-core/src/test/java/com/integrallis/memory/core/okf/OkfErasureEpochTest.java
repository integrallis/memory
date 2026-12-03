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
package com.integrallis.memory.core.okf;

import static com.integrallis.memory.core.okf.OkfReimportTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.core.MemoryStore;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OkfErasureEpochTest {
  @TempDir Path dir;

  @Test
  void everyOkfDerivedWriteRefusesAnEpochFromBeforeErasure() throws Exception {
    try (var s = store()) {
      var bundle = write(dir.resolve("a"), GENERATED, "Same body.");
      importAt(s, bundle, NOW);
      long oldEpoch = s.erasureEpoch(SCOPE);
      s.erase(SCOPE, "erase", LATER, "test", true);
      importAt(s, bundle, LATER.plusSeconds(1));
      var record = current(s).getFirst();
      var before = s.records(SCOPE);
      var verification = Verification.by("human:reviewer", LATER, Trust.UNTRUSTED);
      assertThatThrownBy(
              () ->
                  s.addVerifications(
                      SCOPE,
                      record.id(),
                      List.of(verification),
                      oldEpoch,
                      com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                          "test: writes the engine directly")))
          .isInstanceOf(MemoryStore.StaleErasureEpochException.class);
      assertThatThrownBy(
              () ->
                  s.supersedeReading(
                      SCOPE,
                      record.id(),
                      record.id(),
                      AdmissionSettings.defaults(),
                      LATER,
                      oldEpoch,
                      com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                          "test: writes the engine directly")))
          .isInstanceOf(MemoryStore.StaleErasureEpochException.class);
      assertThatThrownBy(() -> s.settleSupersession(SCOPE, record.id(), oldEpoch))
          .isInstanceOf(MemoryStore.StaleErasureEpochException.class);
      assertThatThrownBy(
              () ->
                  s.admitForSupersession(
                      record,
                      EMBEDDER.embed(record.content()),
                      AdmissionSettings.defaults(),
                      LATER,
                      oldEpoch,
                      com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                          "test: writes the engine directly")))
          .isInstanceOf(MemoryStore.StaleErasureEpochException.class);
      assertThat(s.records(SCOPE)).isEqualTo(before);
      s.addVerifications(
          SCOPE,
          record.id(),
          List.of(verification),
          s.erasureEpoch(SCOPE),
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      assertThat(Verification.allOf(s.get(SCOPE, record.id()).orElseThrow().metadata()))
          .contains(verification);
    }
  }

  @Test
  void anImportWhoseEmbeddingStraddlesErasureCannotRepopulateTheSegment() throws Exception {
    try (var s = store()) {
      var bundle = write(dir.resolve("a"), GENERATED, "Same body.");
      importAt(s, bundle, NOW);
      Embedder erasing =
          new Embedder() {
            public int dimension() {
              return EMBEDDER.dimension();
            }

            public float[] embed(String text) {
              s.erase(SCOPE, "during-import", LATER, "test", true);
              return EMBEDDER.embed(text);
            }
          };
      var result =
          OkfImport.importBundle(s, SCOPE, bundle, erasing, AdmissionSettings.defaults(), LATER);
      assertThat(result.items())
          .singleElement()
          .satisfies(
              item -> {
                assertThat(item.outcome()).isEqualTo(OkfImport.Outcome.FAILED);
                assertThat(item.detail()).contains("StaleErasureEpochException");
              });
      assertThat(s.records(SCOPE)).isEmpty();
      importAt(s, bundle, LATER.plusSeconds(1));
      assertThat(current(s)).hasSize(1);
    }
  }
}
