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
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.temporal.InvalidationReason;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #614 item 1: a caller must not tell a hidden id from an absent one by the journal. A direct read
 * or a write naming a record the caller may not read answers as "not found", and the refusal line
 * it journals is visible only to those who may read the record, so the caller's own journal view
 * grows by the same number of lines (none) for a hidden id as for an id nothing holds. A reader who
 * may read the record still sees the refusal.
 */
class HiddenIdJournalProbeTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");

  /** One axis per text, so distinct markers are never duplicates of one another. */
  private static final Embedder DISTINCT =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[16];
          v[Math.floorMod(text.hashCode(), 16)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  /**
   * Review of #643: sequences are per segment, so a refusal line the caller cannot see must not
   * take one, or the gap between two lines it can see tells a hidden id from an absent one. The
   * caller writes a marker before and after each probe and compares the gaps between the markers'
   * lines.
   */
  @Test
  void aHiddenIdLeavesNoGapInTheSequencesTheCallerSees() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var memory = Memory.builder().embedder(DISTINCT).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      var user = Principal.user("dana", "acme");
      memory.remember(
          user,
          MemoryRecord.create(
              "m1",
              SCOPE,
              MemoryType.SEMANTIC,
              "Page the on-call at 415-555-0192.",
              Map.of("authority", "HUMAN"),
              Instant.parse("2026-12-01T00:00:00Z")));
      var service = Principal.service("svc", "acme", "dana");

      var s0 = marker(memory, user, service, "marker-0", "The kettle is in the kitchen.");
      assertThat(memory.get(service, SCOPE, "nope")).isEmpty();
      assertThat(memory.invalidate(service, SCOPE, "nope", InvalidationReason.RETRACTED)).isFalse();
      var s1 = marker(memory, user, service, "marker-1", "The bike is in the shed.");
      assertThat(memory.get(service, SCOPE, "m1")).isEmpty();
      assertThat(memory.invalidate(service, SCOPE, "m1", InvalidationReason.RETRACTED)).isFalse();
      var s2 = marker(memory, user, service, "marker-2", "The ladder is in the garage.");

      assertThat(s2 - s1).as("gap after the hidden probe").isEqualTo(s1 - s0);
      // The refusals are still journalled.
      assertThat(lines)
          .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.ACCESS_DENIED)
          .hasSizeGreaterThanOrEqualTo(2);
    }
  }

  /**
   * #653, owner decision 2026-12-08: sequences stay per segment, so the gap between two lines a
   * reader sees counts the decision lines it was not shown, and that count is all it discloses.
   * Three decisions about a claim above the reader's clearance happen between two markers: its
   * admission, an exact duplicate of it written under another id, and its invalidation. The
   * reader's sequences jump by exactly that many, and no line it can see, by {@code journal} or by
   * {@code journalHistory}, carries the hidden record's id, its claim (subject, predicate) or any
   * part of its content. The duplicate's line, which names no stored record of its own, used to be
   * shown to the reader with the hidden claim's subject and predicate (review of #669).
   */
  @Test
  void aHiddenDecisionDisclosesOnlyACountGapNeverItsIdOrContent() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var memory = Memory.builder().embedder(DISTINCT).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      var user = Principal.user("dana", "acme");
      var service = Principal.service("svc", "acme", "dana");
      var hiddenId = "hidden-ledger-7";
      var hiddenContent = "Page the night desk at 415-555-0177.";

      var s0 = marker(memory, user, service, "marker-0", "The kettle is in the kitchen.");
      var before = lines.size();
      memory.remember(
          user,
          MemoryRecord.create(
              hiddenId,
              SCOPE,
              MemoryType.SEMANTIC,
              hiddenContent,
              Map.of("authority", "HUMAN", "subject", "nightdesk", "predicate", "pager"),
              Instant.parse("2026-12-01T00:00:00Z")));
      memory.remember(
          user,
          MemoryRecord.create(
              "dup-2",
              SCOPE,
              MemoryType.SEMANTIC,
              hiddenContent,
              Map.of("authority", "HUMAN", "subject", "nightdesk", "predicate", "pager"),
              Instant.parse("2026-12-01T00:00:00Z")));
      assertThat(lines)
          .as("the duplicate was journalled, naming the hidden claim")
          .anyMatch(
              line ->
                  line.recordId().equals("dup-2")
                      && line.otherId().equals(java.util.Optional.of(hiddenId))
                      && line.subject().equals(java.util.Optional.of("nightdesk")));
      assertThat(memory.get(service, SCOPE, hiddenId)).as("above the clearance").isEmpty();
      assertThat(memory.invalidate(user, SCOPE, hiddenId, InvalidationReason.RETRACTED)).isTrue();
      // The service's refused read journals an ACCESS_DENIED line too, which shares the last
      // decision's sequence (#643): only the decisions take sequences.
      var hiddenLines =
          lines.subList(before, lines.size()).stream()
              .mapToLong(AdmissionJournal.Entry::sequence)
              .distinct()
              .count();
      var s1 = marker(memory, user, service, "marker-1", "The bike is in the shed.");
      var s2 = marker(memory, user, service, "marker-2", "The ladder is in the garage.");

      assertThat(hiddenLines)
          .as("the hidden claim's admission, duplicate and invalidation took a sequence each")
          .isEqualTo(3);
      assertThat((s1 - s0) - (s2 - s1))
          .as("the gap counts the hidden decision lines")
          .isEqualTo(hiddenLines);

      var seen =
          new ArrayList<AdmissionJournal.Entry>(memory.journal(service, SCOPE).orElseThrow());
      seen.addAll(memory.journalHistory(service, SCOPE, hiddenId).orElseThrow());
      for (var marker : java.util.List.of("marker-0", "marker-1", "marker-2")) {
        seen.addAll(memory.journalHistory(service, SCOPE, marker).orElseThrow());
      }
      assertThat(memory.journalHistory(service, SCOPE, hiddenId).orElseThrow()).isEmpty();
      for (var line : seen) {
        var shown =
            String.join(
                "|",
                line.recordId(),
                line.otherId().orElse(""),
                line.subject().orElse(""),
                line.predicate().orElse(""),
                line.detail(),
                line.toJsonLine());
        assertThat(shown)
            .as("a line the reader sees: " + line)
            .doesNotContain(hiddenId)
            .doesNotContain("dup-2")
            .doesNotContain("nightdesk")
            .doesNotContain("pager")
            .doesNotContain("night desk")
            .doesNotContain("415-555-0177");
      }
      // The lines exist, and a reader who may read the record sees them.
      assertThat(memory.journalHistory(user, SCOPE, hiddenId).orElseThrow())
          .filteredOn(line -> line.recordId().equals(hiddenId))
          .extracting(AdmissionJournal.Entry::outcome)
          .contains(AdmissionJournal.Outcome.ADMITTED, AdmissionJournal.Outcome.RETIRED);
    }
  }

  /** Writes a marker as the user and answers its line's sequence as the service sees it. */
  private static long marker(
      Memory memory, Principal user, Principal service, String id, String text) {
    memory.remember(
        user,
        MemoryRecord.create(
            id, SCOPE, MemoryType.SEMANTIC, text, Map.of("authority", "HUMAN"), Instant.now()));
    return memory.journal(service, SCOPE).orElseThrow().stream()
        .filter(line -> line.recordId().equals(id))
        .mapToLong(AdmissionJournal.Entry::sequence)
        .max()
        .orElseThrow();
  }

  @Test
  void aHiddenIdLeavesTheCallersJournalViewAsAnAbsentIdDoes() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      var user = Principal.user("dana", "acme");
      memory.remember(
          user,
          MemoryRecord.create(
              "m1",
              SCOPE,
              MemoryType.SEMANTIC,
              "Page the on-call at 415-555-0192.",
              Map.of("authority", "HUMAN"),
              Instant.parse("2026-12-01T00:00:00Z")));
      // A service acting for dana at the default clearance: m1 is above it.
      var service = Principal.service("svc", "acme", "dana");
      assertThat(memory.get(service, SCOPE, "m1")).as("m1 is above the clearance").isEmpty();

      var before = memory.journal(service, SCOPE).orElseThrow().size();
      var historyBefore = memory.journalHistory(service, SCOPE, "(read)").orElseThrow().size();

      // Probe an absent id, then the hidden one, by a read and by a write.
      assertThat(memory.get(service, SCOPE, "nope")).isEmpty();
      assertThat(memory.invalidate(service, SCOPE, "nope", InvalidationReason.RETRACTED)).isFalse();
      var afterAbsent = memory.journal(service, SCOPE).orElseThrow().size();
      assertThat(memory.get(service, SCOPE, "m1")).isEmpty();
      assertThat(memory.invalidate(service, SCOPE, "m1", InvalidationReason.RETRACTED)).isFalse();
      var afterHidden = memory.journal(service, SCOPE).orElseThrow().size();

      assertThat(afterAbsent - before).isZero();
      assertThat(afterHidden - afterAbsent).as("hidden id probe visible in the journal").isZero();
      assertThat(memory.journalHistory(service, SCOPE, "(read)").orElseThrow())
          .hasSize(historyBefore);
      // A clearance raise elsewhere does not matter: the higher-cleared service sees them.
      assertThat(
              memory.journal(service.withClearance(Sensitivity.CONFIDENTIAL), SCOPE).orElseThrow())
          .anyMatch(line -> line.detail().contains("read a memory outside its reach"));

      // The refusals are still journalled, and a reader who may read m1 sees them.
      assertThat(lines)
          .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.ACCESS_DENIED)
          .anyMatch(line -> line.detail().contains("read a memory outside its reach"));
      // dana, whose memory m1 is, may read it, and so sees who was refused it.
      assertThat(memory.journal(user, SCOPE).orElseThrow())
          .anyMatch(line -> line.detail().contains("read a memory outside its reach"))
          .anyMatch(line -> line.detail().contains("invalidate a memory outside its reach"));
      assertThat(memory.journalHistory(user, SCOPE, "m1").orElseThrow())
          .anyMatch(line -> line.detail().contains("read a memory outside its reach"));
    }
  }
}
