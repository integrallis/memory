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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.extraction.ExtractionAttribution;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.extraction.ExtractionSalience;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** #269: extraction policy switches change the instruction and add metadata. */
class ExtractionPolicyIT {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final float[] EMB = new float[] {1.0f, 0.0f, 0.0f};

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(3));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  @Test
  void defaultPolicyIsAllAndOff() {
    var policy = AdmissionSettings.defaults().extractionPolicy();
    assertThat(policy.salience()).isEqualTo(ExtractionSalience.ALL);
    assertThat(policy.attribution()).isEqualTo(ExtractionAttribution.OFF);
  }

  @Test
  void withSalienceReturnsCopyWithNewSalience() {
    var policy = AdmissionSettings.defaults().extractionPolicy();
    var changed = policy.withSalience(ExtractionSalience.WORTH_REMEMBERING);
    assertThat(changed.salience()).isEqualTo(ExtractionSalience.WORTH_REMEMBERING);
    assertThat(changed.attribution()).isEqualTo(ExtractionAttribution.OFF);
  }

  @Test
  void describeIncludesExtractionPolicy() {
    var desc =
        AdmissionSettings.defaults()
            .withExtractionPolicy(
                new ExtractionPolicy(
                    ExtractionSalience.WORTH_REMEMBERING, ExtractionAttribution.RECORD))
            .describe();
    assertThat(desc).contains("salience=worth_remembering");
    assertThat(desc).contains("attribution=record");
  }

  @Test
  void admissionSettingsWithExtractionPolicyIsAccepted() {
    var settings =
        AdmissionSettings.defaults()
            .withExtractionPolicy(
                new ExtractionPolicy(
                    ExtractionSalience.WORTH_REMEMBERING, ExtractionAttribution.RECORD));
    // Should not throw.
    assertThat(settings.extractionPolicy().salience())
        .isEqualTo(ExtractionSalience.WORTH_REMEMBERING);
  }

  /** #269: speaker-precedence is a value of its own, reported under its own spelling. */
  @Test
  void speakerPrecedenceIsAcceptedAndDescribedByItsName() {
    var desc =
        AdmissionSettings.defaults()
            .withExtractionPolicy(
                ExtractionPolicy.defaults()
                    .withAttribution(ExtractionAttribution.SPEAKER_PRECEDENCE))
            .describe();
    assertThat(desc).contains("attribution=speaker-precedence");
    assertThat(ExtractionAttribution.parse("speaker-precedence"))
        .isEqualTo(ExtractionAttribution.SPEAKER_PRECEDENCE);
    assertThat(ExtractionAttribution.parse(" Record ")).isEqualTo(ExtractionAttribution.RECORD);
  }

  /** #269: the value once called discount is gone; it and any other unknown name are refused. */
  @Test
  void anUnknownAttributionIsRefusedNamingTheValidValues() {
    for (var value : new String[] {"discount", "speaker_precedence", "", "speaker"}) {
      assertThatThrownBy(() -> ExtractionAttribution.parse(value))
          .as(value)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("off, record, speaker-precedence");
    }
  }

  private static MemoryRecord recordOf(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }
}
