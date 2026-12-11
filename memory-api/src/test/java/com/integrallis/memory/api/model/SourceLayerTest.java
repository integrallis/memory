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
package com.integrallis.memory.api.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The source layer's names and its span location (#266): what a fact's citation can say. */
class SourceLayerTest {

  @Test
  void theTypeAndMetadataKeysAreFixedStrings() {
    assertThat(SourceLayer.TYPE_ID).isEqualTo("source");
    assertThat(SourceLayer.SOURCE_ID_KEY).isEqualTo("sourceId");
    assertThat(SourceLayer.SOURCE_SPAN_KEY).isEqualTo("sourceSpan");
  }

  @Test
  void aSentenceFoundVerbatimInTheSourceIsCitedBySpan() {
    var source = "Jordan moved to Lisbon in 2024. Jordan prefers window seats.";
    var span = SourceLayer.locate("s1", source, "Jordan prefers window seats.");

    assertThat(span).isPresent();
    assertThat(span.get().sourceId()).isEqualTo("s1");
    assertThat(span.get().from()).isEqualTo(32);
    assertThat(span.get().to()).isEqualTo(source.length());
    assertThat(span.get().covers(source, "Jordan prefers window seats.")).isTrue();
  }

  @Test
  void aRewrittenSentenceThatIsNotInTheSourceHasNoSpan() {
    // The extractor rewrites claims; a span is recorded only when the text is really there.
    assertThat(SourceLayer.locate("s1", "Jordan works at Acme.", "Jordan's employer is Acme"))
        .isEmpty();
    assertThat(SourceLayer.locate("s1", "anything", "")).isEmpty();
    assertThat(SourceLayer.locate("s1", "anything", "   ")).isEmpty();
  }

  @Test
  void aSpanRoundTripsThroughItsMetadataValue() {
    var span = new SourceSpan("s1", 32, 60);
    var encoded = SourceLayer.encode(span);

    assertThat(encoded).isEqualTo("32:60");
    assertThat(SourceLayer.decode("s1", encoded)).contains(span);
    assertThat(SourceLayer.decode("s1", "garbage")).isEmpty();
    assertThat(SourceLayer.decode("s1", "7:3")).isEmpty();
  }

  @Test
  void citationMetadataNamesTheSourceAndTheSpanWhenThereIsOne() {
    var source = "Jordan prefers window seats.";
    var cited = SourceLayer.cite(Map.of("subject", "jordan"), "s1", source, source);

    assertThat(cited)
        .containsEntry("subject", "jordan")
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "s1")
        // #687: the fact derives from its source, so retiring the source reaches it.
        .containsEntry(Derivation.DERIVED_FROM_KEY, "s1")
        .containsEntry(SourceLayer.SOURCE_SPAN_KEY, "0:" + source.length());

    var unlocated = SourceLayer.cite(Map.of(), "s1", source, "rewritten claim");
    assertThat(unlocated)
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "s1")
        .doesNotContainKey(SourceLayer.SOURCE_SPAN_KEY);
  }

  @Test
  void aCitationMergesIntoWhatTheFactAlreadyDerivesFrom() {
    var cited =
        SourceLayer.cite(Map.of(Derivation.DERIVED_FROM_KEY, "turn-1,s1"), "s2", "text", "x");
    assertThat(cited).containsEntry(Derivation.DERIVED_FROM_KEY, "turn-1,s1,s2");
    assertThat(SourceLayer.cite(Map.of(Derivation.DERIVED_FROM_KEY, "s2"), "s2", "t", "x"))
        .containsEntry(Derivation.DERIVED_FROM_KEY, "s2");
  }

  @Test
  void aSourceIdMustBePresent() {
    assertThatThrownBy(() -> SourceLayer.cite(Map.of(), " ", "text", "text"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
