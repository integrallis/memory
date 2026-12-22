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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SelectedJournalErasureTest {
  @TempDir Path directory;

  private static AdmissionJournal.Entry entry(String scope, String id, String text) {
    return new AdmissionJournal.Entry(
            0,
            Instant.EPOCH,
            scope,
            id,
            AdmissionJournal.Outcome.ADMITTED,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            text)
        .naming(List.of(id));
  }

  @Test
  void fileErasurePreservesOtherRecordsAndRejectsLateSelectedLines() throws Exception {
    var file = directory.resolve("journal.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(entry("shared", "dana", "Private Willowglass"));
      journal.record(entry("shared", "tom", "Keep Silvermeadow"));
      journal.record(entry("other", "dana", "Keep other tenant"));
      var selected = Set.of("dana");
      assertThat(journal.canRedactRecords("shared", selected)).isTrue();
      assertThat(journal.redactRecords("shared", selected)).hasValue(1);
      assertThat(journal.read().orElseThrow())
          .extracting(AdmissionJournal.Entry::detail)
          .containsExactly("Keep Silvermeadow", "Keep other tenant");
      assertThat(Files.readString(file)).contains("Private Willowglass");
      assertThat(journal.purgeRedactions()).hasValue(1);
      journal.record(entry("shared", "dana", "Late Willowglass"));
      journal.record(entry("shared", "fresh", "Keep fresh"));
      assertThat(Files.readString(file))
          .doesNotContain("Willowglass")
          .contains("Silvermeadow", "Keep other tenant", "Keep fresh");
    }
  }

  @Test
  void unknownProvenanceIsRefusedWithoutMutation() throws Exception {
    var file = directory.resolve("unknown.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(
          new AdmissionJournal.Entry(
              0,
              Instant.EPOCH,
              "shared",
              "tom",
              AdmissionJournal.Outcome.ADMITTED,
              Optional.empty(),
              Optional.empty(),
              Optional.empty(),
              "May name Dana"));
      var before = Files.readAllBytes(file);
      assertThat(journal.canRedactRecords("shared", Set.of("dana"))).isFalse();
      assertThat(journal.redactRecords("shared", Set.of("dana"))).isEmpty();
      assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }
  }

  @Test
  void inMemoryWrappersRetainTheSelectionAfterPhysicalRemoval() {
    var entries = new java.util.ArrayList<AdmissionJournal.Entry>();
    var journal =
        AdmissionJournal.stamping(
            AdmissionJournal.quiet(AdmissionJournal.inMemory(entries)), s -> 0L);
    journal.record(entry("shared", "dana", "private"));
    journal.record(entry("shared", "tom", "kept"));
    assertThat(journal.canRedactRecords("shared", Set.of("dana"))).isTrue();
    assertThat(journal.redactRecords("shared", Set.of("dana"))).hasValue(1);
    journal.record(entry("shared", "dana", "late private"));
    assertThat(entries).extracting(AdmissionJournal.Entry::detail).containsExactly("kept");
    assertThat(AdmissionJournal.appendOnly(e -> {}).canRedactRecords("shared", Set.of("dana")))
        .isFalse();
    assertThat(AdmissionJournal.none().canRedactRecords("shared", Set.of("dana"))).isTrue();
  }

  @Test
  void recordSelectionsDoNotChangeWholeSegmentRedactionCounts() throws Exception {
    try (var journal = AdmissionJournal.toFile(directory.resolve("mixed.ndjson"))) {
      journal.record(entry("shared", "dana", "selected"));
      journal.record(entry("other", "tom", "whole segment"));
      assertThat(journal.redactRecords("shared", Set.of("dana"))).hasValue(1);
      assertThat(journal.redactBelow("other", 1)).hasValue(1);
      assertThat(journal.purgeRedactions()).hasValue(2);
    }
  }

  @Test
  void aTornTailDoesNotBlockTheCommittedSelectionOrGetRewrittenOnRead() throws Exception {
    var file = directory.resolve("torn.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(entry("shared", "dana", "selected"));
    }
    Files.writeString(file, "{unfinished", java.nio.file.StandardOpenOption.APPEND);
    var before = Files.readAllBytes(file);
    try (var journal = AdmissionJournal.toFile(file)) {
      assertThat(journal.canRedactRecords("shared", Set.of("dana"))).isTrue();
      assertThat(journal.redactRecords("shared", Set.of("dana"))).hasValue(1);
      assertThat(journal.read().orElseThrow()).isEmpty();
      assertThat(Files.readAllBytes(file)).isEqualTo(before);
    }
  }

  @Test
  void writesDuringTheRewriteCannotRestoreSelectedBytes() throws Exception {
    var file = directory.resolve("concurrent.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(entry("shared", "dana", "Private Willowglass"));
      journal.redactRecords("shared", Set.of("dana"));
      journal.purgeHooks(
          () -> {
            journal.record(entry("shared", "dana", "Late Willowglass"));
            journal.record(entry("shared", "tom", "Keep Silvermeadow"));
          });
      assertThat(journal.purgeRedactions()).hasValue(1);
      assertThat(Files.readString(file)).doesNotContain("Willowglass").contains("Silvermeadow");
    }
  }
}
