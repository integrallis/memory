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

  // --- the layer itself: hidden from recall by default, read by type, erased with its segment --

  private static final com.integrallis.memory.api.model.MemoryScope SCOPE =
      com.integrallis.memory.api.model.MemoryScope.of("acme", "jordan");
  private static final java.time.Instant T0 = java.time.Instant.parse("2026-03-01T00:00:00Z");
  private static final float[] SAME = new float[] {1.0f, 0.0f, 0.0f};

  private static MemoryStore store() {
    return new MemoryStore(
        new com.integrallis.memory.store.embedded.InMemoryDocumentStore(),
        new com.integrallis.memory.store.embedded.BruteForceVectorIndex(3));
  }

  private static com.integrallis.memory.api.model.MemoryRecord source(String id, String text) {
    return com.integrallis.memory.api.model.MemoryRecord.create(
        id,
        SCOPE,
        com.integrallis.memory.api.model.SourceLayer.TYPE_ID,
        text,
        java.util.Map.of(),
        T0);
  }

  private static com.integrallis.memory.api.model.MemoryRecord fact(String id, String sourceId) {
    return com.integrallis.memory.api.model.MemoryRecord.create(
        id,
        SCOPE,
        com.integrallis.memory.api.model.MemoryType.SEMANTIC,
        "Jordan prefers window seats.",
        java.util.Map.of(
            "subject",
            "jordan",
            "predicate",
            "seat-preference",
            com.integrallis.memory.api.model.SourceLayer.SOURCE_ID_KEY,
            sourceId),
        T0);
  }

  @Test
  void theSourceTypeIsRegisteredAsTimelessAndNeverForgotten() {
    var specs = new com.integrallis.memory.core.types.SourceMemoryTypes().specs();
    assertThat(specs).hasSize(1);
    assertThat(specs.getFirst().typeId()).isEqualTo("source");
    assertThat(specs.getFirst().ttl()).isEqualTo(com.integrallis.memory.api.types.TtlPolicy.none());
    assertThat(specs.getFirst().forgetting())
        .isEqualTo(com.integrallis.memory.api.types.ForgettingPolicy.never());
  }

  @Test
  void aSourceRecordIsNotRecalledUnlessItsTypeIsNamed() {
    try (var store = store()) {
      var settings = com.integrallis.memory.api.admission.AdmissionSettings.defaults();
      var governor = com.integrallis.memory.api.admission.MemoryGovernor.none();
      store.admit(
          source("s1", "Jordan said: I prefer window seats."),
          SAME,
          settings,
          governor,
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      store.admit(
          fact("f1", "s1"),
          SAME,
          settings,
          governor,
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));

      var filter = com.integrallis.memory.api.query.MemoryFilter.any();
      var recalled = store.recall(SCOPE, SAME, 10, filter, T0.plusSeconds(1));
      assertThat(recalled)
          .extracting(com.integrallis.memory.api.model.MemoryRecord::id)
          .containsExactly("f1");

      var sources = store.recall(SCOPE, SAME, 10, filter.withTypeIds("source"), T0.plusSeconds(1));
      assertThat(sources)
          .extracting(com.integrallis.memory.api.model.MemoryRecord::id)
          .containsExactly("s1");
      assertThat(store.get(SCOPE, "s1")).isPresent();
      assertThat(
              store
                  .get(SCOPE, "f1")
                  .orElseThrow()
                  .metadata()
                  .get(com.integrallis.memory.api.model.SourceLayer.SOURCE_ID_KEY))
          .isEqualTo("s1");
    }
  }

  @Test
  void aCallerWhoNamesOtherTypesStillDoesNotSeeTheSource() {
    try (var store = store()) {
      var settings = com.integrallis.memory.api.admission.AdmissionSettings.defaults();
      var governor = com.integrallis.memory.api.admission.MemoryGovernor.none();
      store.admit(
          source("s1", "raw"),
          SAME,
          settings,
          governor,
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      store.admit(
          fact("f1", "s1"),
          SAME,
          settings,
          governor,
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));

      var semanticOnly =
          com.integrallis.memory.api.query.MemoryFilter.any().withTypeIds("semantic");
      assertThat(store.recall(SCOPE, SAME, 10, semanticOnly, T0.plusSeconds(1)))
          .extracting(com.integrallis.memory.api.model.MemoryRecord::id)
          .containsExactly("f1");
    }
  }

  @Test
  void erasingTheSegmentRemovesTheSourceWithItsFacts() {
    try (var store = store()) {
      var settings = com.integrallis.memory.api.admission.AdmissionSettings.defaults();
      var governor = com.integrallis.memory.api.admission.MemoryGovernor.none();
      store.admit(
          source("s1", "raw"),
          SAME,
          settings,
          governor,
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      store.admit(
          fact("f1", "s1"),
          SAME,
          settings,
          governor,
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));

      store.erase(SCOPE, "DSAR-266", T0.plusSeconds(5), "test", true);

      assertThat(store.get(SCOPE, "s1")).isEmpty();
      assertThat(store.get(SCOPE, "f1")).isEmpty();
      var all =
          com.integrallis.memory.api.query.MemoryFilter.any().withTypeIds("source", "semantic");
      assertThat(store.recall(SCOPE, SAME, 10, all, T0.plusSeconds(6))).isEmpty();
    }
  }

  // --- the source channel (#266): a third retriever, off by default ------------------------

  private static MemoryStore textStore(boolean sourceChannel) {
    return new MemoryStore(
        new com.integrallis.memory.store.embedded.InMemoryDocumentStore(),
        new com.integrallis.memory.store.embedded.BruteForceVectorIndex(3),
        new com.integrallis.memory.store.embedded.Bm25TextIndex(),
        com.integrallis.memory.api.query.RetrievalSettings.defaults()
            .withSourceChannel(sourceChannel));
  }

  private static void seed(MemoryStore store) {
    var settings = com.integrallis.memory.api.admission.AdmissionSettings.defaults();
    var governor = com.integrallis.memory.api.admission.MemoryGovernor.none();
    store.admit(
        source("s1", "Jordan said on Tuesday: I always want the window seat on long flights."),
        SAME,
        settings,
        governor,
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    store.admit(
        fact("f1", "s1"),
        SAME,
        settings,
        governor,
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void withTheChannelOffTextRecallNeverServesASource() {
    try (var store = textStore(false)) {
      seed(store);
      var hits =
          store.recall(
              SCOPE,
              "window seat flights",
              SAME,
              10,
              com.integrallis.memory.api.query.MemoryFilter.any(),
              T0.plusSeconds(1));
      assertThat(hits)
          .extracting(com.integrallis.memory.api.model.MemoryRecord::id)
          .containsExactly("f1");
      assertThat(store.settings().describe()).doesNotContain("source");
    }
  }

  @Test
  void withTheChannelOnTextRecallFusesTheSourceBesideTheFacts() {
    try (var store = textStore(true)) {
      seed(store);
      var hits =
          store.recall(
              SCOPE,
              "window seat flights",
              SAME,
              10,
              com.integrallis.memory.api.query.MemoryFilter.any(),
              T0.plusSeconds(1));
      assertThat(hits)
          .extracting(com.integrallis.memory.api.model.MemoryRecord::id)
          .containsExactlyInAnyOrder("f1", "s1");
      assertThat(store.settings().describe()).endsWith(" source");
      // A caller who names types gets those types and nothing else, channel or no channel.
      var semanticOnly =
          store.recall(
              SCOPE,
              "window seat flights",
              SAME,
              10,
              com.integrallis.memory.api.query.MemoryFilter.any().withTypeIds("semantic"),
              T0.plusSeconds(1));
      assertThat(semanticOnly)
          .extracting(com.integrallis.memory.api.model.MemoryRecord::id)
          .containsExactly("f1");
    }
  }
}
