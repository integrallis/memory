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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Construction;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #55: each scope records the construction it was built under, at its first admission and again
 * whenever the construction in force differs from the one stored — the realistic case being a
 * restart with different settings over the same data.
 */
class ConstructionProvenanceTest {

  private static final MemoryScope FIRST = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SECOND = MemoryScope.of("acme", "riley");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  @TempDir Path directory;

  private final List<AdmissionJournal.Entry> lines =
      Collections.synchronizedList(new ArrayList<>());

  private static Construction built(String extractor) {
    return new Construction(
        extractor,
        Map.of("extractor", Construction.sha256("instruction for " + extractor)),
        "none",
        "predicates=canon+vocabulary",
        Map.of("documents", "client-supplied"),
        Map.of("tier", "toy"),
        "BruteForceVectorIndex",
        Map.of("version", "test", "commit", "unknown"),
        Map.of("record", "v3", "journal", "1"));
  }

  private static final Construction A = built("gpt-4o-mini-2024-07-18");
  private static final Construction B = built("modeljars:org.example:extractor:1.0.0");

  /** A store over the same files each time: opening it twice is a restart. */
  private MemoryStore open(Construction construction) {
    var store =
        new MemoryStore(
            new FileDocumentStore(directory.resolve("documents.log")),
            new BruteForceVectorIndex(3),
            null,
            com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
    if (construction != null) {
      store.construction(construction);
    }
    return store;
  }

  private static void admit(MemoryStore store, MemoryScope scope, String id, Instant at) {
    store.admit(
        MemoryRecord.create(id, scope, MemoryType.SEMANTIC, "content " + id, Map.of(), at),
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private List<AdmissionJournal.Entry> constructed() {
    return lines.stream().filter(l -> l.outcome() == Outcome.CONSTRUCTED).toList();
  }

  @Test
  @DisplayName("two scopes built under different extractors report different constructions")
  void differentExtractorsDifferentConstructions() {
    try (var first = open(A)) {
      admit(first, FIRST, "a1", T0);
    }
    // The restart: the same data, a different extractor configured.
    try (var second = open(B)) {
      admit(second, SECOND, "b1", T1);

      var ofFirst = second.constructionOf(FIRST).orElseThrow();
      var ofSecond = second.constructionOf(SECOND).orElseThrow();
      assertThat(ofFirst.construction()).isEqualTo(A);
      assertThat(ofSecond.construction()).isEqualTo(B);
      assertThat(ofFirst.construction().fingerprint())
          .isNotEqualTo(ofSecond.construction().fingerprint());
      assertThat(ofFirst.construction().differences(ofSecond.construction()))
          .containsExactly("extractor.model", "prompt.extractor");
      // Both scopes, counted by the construction each was last built under.
      assertThat(second.constructionCensus())
          .containsOnly(Map.entry(A.fingerprint(), 1), Map.entry(B.fingerprint(), 1));
    }
  }

  @Test
  @DisplayName(
      "the projection's index front matter names the construction the scope was built under")
  void projectionIndexCarriesTheConstruction() throws Exception {
    try (var first = open(A)) {
      admit(first, FIRST, "a1", T0);
    }
    try (var second = open(B)) {
      admit(second, SECOND, "b1", T1);
      var firstDir = directory.resolve("projection-first");
      var secondDir = directory.resolve("projection-second");
      com.integrallis.memory.core.projection.Projection.render(second, FIRST, firstDir);
      com.integrallis.memory.core.projection.Projection.render(second, SECOND, secondDir);
      var firstIndex = java.nio.file.Files.readString(firstDir.resolve("index.md"));
      var secondIndex = java.nio.file.Files.readString(secondDir.resolve("index.md"));
      assertThat(firstIndex)
          .contains("memory.construction.fingerprint: \"" + A.fingerprint() + "\"");
      assertThat(secondIndex)
          .contains("memory.construction.fingerprint: \"" + B.fingerprint() + "\"");
      assertThat(firstIndex).contains("memory.construction.revision: 1");
      assertThat(firstIndex).contains("memory.construction.since: \"" + T0 + "\"");
    }
  }

  @Test
  @DisplayName("a scope built under no construction says so in its projection index")
  void projectionIndexWithoutConstruction() throws Exception {
    try (var store = open(null)) {
      admit(store, FIRST, "a1", T0);
      var dir = directory.resolve("projection-none");
      com.integrallis.memory.core.projection.Projection.render(store, FIRST, dir);
      assertThat(java.nio.file.Files.readString(dir.resolve("index.md")))
          .contains("memory.construction.fingerprint: \"none\"");
    }
  }

  @Test
  @DisplayName("the first admission records revision 1, once, journalled before the admission")
  void firstAdmissionRecordsOnce() {
    try (var store = open(A)) {
      admit(store, FIRST, "a1", T0);
      admit(store, FIRST, "a2", T0);

      var revision = store.constructionOf(FIRST).orElseThrow();
      assertThat(revision.number()).isEqualTo(1);
      assertThat(revision.since()).isEqualTo(T0);
      assertThat(store.constructionHistory(FIRST)).hasSize(1);
      assertThat(constructed()).hasSize(1);
      var first = lines.getFirst();
      assertThat(first.outcome()).isEqualTo(Outcome.CONSTRUCTED);
      assertThat(first.recordId()).isEqualTo("(construction)");
      assertThat(first.detail()).contains(A.fingerprint().substring(0, 12)).contains("revision 1");
      assertThat(lines.get(1).outcome()).isEqualTo(Outcome.ADMITTED);
    }
  }

  @Test
  @DisplayName("a restart under a different construction adds a revision and names what changed")
  void changeAddsRevision() {
    try (var store = open(A)) {
      admit(store, FIRST, "a1", T0);
    }
    try (var store = open(B)) {
      admit(store, FIRST, "a2", T1);

      var history = store.constructionHistory(FIRST);
      assertThat(history).extracting(Construction.Revision::number).containsExactly(1, 2);
      assertThat(history).extracting(Construction.Revision::construction).containsExactly(A, B);
      assertThat(store.constructionOf(FIRST).orElseThrow().since()).isEqualTo(T1);
      assertThat(constructed().getLast().detail())
          .contains("revision 2")
          .contains("extractor.model");
    }
  }

  @Test
  @DisplayName("a restart under the same construction records nothing new")
  void sameConstructionAcrossRestart() {
    try (var store = open(A)) {
      admit(store, FIRST, "a1", T0);
    }
    try (var store = open(A)) {
      admit(store, FIRST, "a2", T1);
      assertThat(store.constructionHistory(FIRST)).hasSize(1);
      assertThat(constructed()).hasSize(1);
    }
  }

  @Test
  @DisplayName("a construction installed at runtime is a change the next admission records")
  void runtimeChangeIsRecorded() {
    try (var store = open(A)) {
      admit(store, FIRST, "a1", T0);
      store.construction(B);
      admit(store, FIRST, "a2", T1);
      assertThat(store.constructionHistory(FIRST)).hasSize(2);
      assertThat(store.construction()).contains(B);
    }
  }

  @Test
  @DisplayName("a direct write records the construction too")
  void directWriteRecords() {
    try (var store = open(A)) {
      store.remember(
          MemoryRecord.create("d", FIRST, MemoryType.SEMANTIC, "direct", Map.of(), T0),
          new float[] {1, 0, 0});
      assertThat(store.constructionOf(FIRST)).isPresent();
    }
  }

  @Test
  @DisplayName("with no construction installed nothing is stored, as before #55")
  void noConstructionNoRecord() {
    try (var store = open(null)) {
      admit(store, FIRST, "a1", T0);
      assertThat(store.construction()).isEmpty();
      assertThat(store.constructionOf(FIRST)).isEmpty();
      assertThat(constructed()).isEmpty();
      // The record namespace is untouched: segments() still sees exactly one scope.
      assertThat(store.segments()).containsExactly(FIRST);
    }
  }
}
