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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.integrallis.memory.api.model.SourceSpan;
import org.junit.jupiter.api.Test;

/** #266: source span records the character range a claim was extracted from. */
class SourceLayerIT {

  @Test
  void defaultSettingsHaveSourceLayerOff() {
    var settings = com.integrallis.memory.api.admission.AdmissionSettings.defaults();
    assertThat(settings.sourceLayer()).isFalse();
  }

  @Test
  void describeIncludesSourceLayerWhenEnabled() {
    var desc =
        com.integrallis.memory.api.admission.AdmissionSettings.defaults()
            .withSourceLayer(true)
            .describe();
    assertThat(desc).contains("sourceLayer");
  }

  @Test
  void sourceSpanRecordHoldsOffsets() {
    var span = new SourceSpan("src-1", 10, 25);
    assertThat(span.sourceId()).isEqualTo("src-1");
    assertThat(span.from()).isEqualTo(10);
    assertThat(span.to()).isEqualTo(25);
  }

  @Test
  void sourceSpanRejectsNegativeFrom() {
    assertThrows(IllegalArgumentException.class, () -> new SourceSpan("s", -1, 5));
  }

  @Test
  void sourceSpanRejectsToLessThanFrom() {
    assertThrows(IllegalArgumentException.class, () -> new SourceSpan("s", 5, 3));
  }

  @Test
  void coversFindsSubTextInsideSpan() {
    var span = new SourceSpan("src-1", 5, 20);
    assertThat(span.covers("The quick brown fox jumps", "brown")).isTrue();
  }

  @Test
  void coversRejectsSubTextOutsideSpan() {
    var span = new SourceSpan("src-1", 5, 9);
    assertThat(span.covers("The quick brown fox jumps", "brown")).isFalse();
  }
}
