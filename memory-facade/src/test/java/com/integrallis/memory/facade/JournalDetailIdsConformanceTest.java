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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Review of #669 and #686: every record a journal line's detail names, other than the line's own,
 * is in the line's {@code namedIds}, which a journal read checks before it shows the detail ({@code
 * Memory.visibleLines}); and every line states {@code namedIds}, so none is read as a line from
 * before #686. Every outcome this test can reach is driven, among them a reassertion of a closed
 * reading and the derived-source cascade. {@code JournalEntrySitesTest} holds every writer to
 * stating {@code namedIds} at all.
 */
class JournalDetailIdsConformanceTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Principal USER = Principal.user("dana", "acme");
  private static final Pattern ID = Pattern.compile("rec-[a-z0-9]+");

  /** Every text the same vector, so similarity decides nothing and content decides everything. */
  private static final Embedder SAME =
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

  /** One axis per text, so distinct texts are never near one another. */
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

  private static MemoryRecord record(String id, String content, Map<String, String> metadata) {
    var all = new java.util.HashMap<String, String>(metadata);
    all.put("authority", "HUMAN");
    return MemoryRecord.create(
        id, SCOPE, MemoryType.SEMANTIC, content, all, Instant.parse("2026-12-01T00:00:00Z"));
  }

  /**
   * #701: reverting the task restores both readings. The less-trusted late reading cannot supersede
   * the original, and the refusal quotes original ids while its endpoints are versions.
   */
  @Test
  void aRevertRefusalNamesBothOriginalRecordsAndTheirRestoredVersions() {
    var start = Instant.parse("2026-12-01T00:00:00Z");
    var taskTime = start.plusSeconds(2 * 86_400);
    var now = new java.util.concurrent.atomic.AtomicReference<>(start);
    var clock =
        new java.time.Clock() {
          @Override
          public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
          }

          @Override
          public java.time.Clock withZone(java.time.ZoneId zone) {
            return java.time.Clock.fixed(instant(), zone);
          }

          @Override
          public Instant instant() {
            return now.get();
          }
        };
    var taskScope = SCOPE.withAgent("coder");
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var memory = Memory.builder().embedder(DISTINCT).clock(clock).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      memory.remember(
          USER, claim("rec-original", SCOPE, "./gradlew build", start, start, Trust.AUTHORITATIVE));
      now.set(taskTime);
      memory.remember(
          Principal.agent("coder", "acme", "dana"),
          claim("rec-task", taskScope, "make all", taskTime, taskTime, Trust.AUTHORITATIVE));
      now.set(taskTime.plusSeconds(3600));
      memory.remember(
          USER,
          claim(
              "rec-late",
              SCOPE,
              "bazel build",
              start.plusSeconds(86_400),
              now.get(),
              Trust.REPORTED));

      now.set(taskTime.plusSeconds(7200));
      var plan = memory.previewTaskRevert(USER, taskScope, taskTime, null);
      var result =
          memory.applyTaskRevert(
              USER, taskScope, taskTime, null, plan.fingerprint(), WriteAuthority.HUMAN);
      var restoredOriginal = "rec-original~" + result.revertId();
      var restoredLate = "rec-late~" + result.revertId();
      assertThat(memory.engine().get(SCOPE, restoredOriginal)).isPresent();
      assertThat(memory.engine().get(SCOPE, restoredLate)).isPresent();

      assertThat(
              lines.stream()
                  .filter(line -> line.outcome() == AdmissionJournal.Outcome.SUPERSESSION_REFUSED)
                  .toList())
          .singleElement()
          .satisfies(
              line -> {
                assertThat(line.recordId()).isEqualTo(restoredLate);
                assertThat(line.otherId()).contains(restoredOriginal);
                assertThat(line.detail())
                    .contains("rec-late was bounded", "comes back beside rec-original");
                assertThat(line.namedIds()).isPresent();
                assertThat(line.namedIds().orElseThrow())
                    .containsExactlyInAnyOrder(
                        "rec-original", "rec-late", restoredOriginal, restoredLate);
              });
      assertThat(result.reviewItems()).hasSize(1);
      assertThat(
              memory
                  .engine()
                  .reviewItems(SCOPE, com.integrallis.memory.api.review.ReviewItem.Status.OPEN))
          .filteredOn(item -> result.reviewItems().contains(item.id()))
          .singleElement()
          .satisfies(
              item ->
                  assertThat(item.namedIds().orElseThrow())
                      .containsExactlyInAnyOrder(
                          "rec-original", "rec-late", restoredOriginal, restoredLate));
    }
  }

  private static MemoryRecord claim(
      String id,
      MemoryScope scope,
      String text,
      Instant validFrom,
      Instant recordedAt,
      Trust trust) {
    return MemoryRecord.create(
            id,
            scope,
            MemoryType.SEMANTIC,
            text,
            Map.of(
                "subject",
                "build",
                "predicate",
                "command",
                "cardinality",
                "one",
                WriteAuthority.KEY,
                "HUMAN",
                Trust.TRUST_KEY,
                trust.declared()),
            recordedAt)
        .withValidity(TemporalValidity.startingAt(validFrom, recordedAt));
  }

  @Test
  void anIdInADetailIsTheLinesRecordIdOrItsOtherId() {
    var lines = new ArrayList<AdmissionJournal.Entry>();

    // Exact duplicate, semantic near-duplicate rejection, and an id already in use.
    try (var memory =
        Memory.builder()
            .embedder(SAME)
            .admission(
                AdmissionSettings.defaults().withSemanticNearDuplicateRejection(true, 0.5, 0.5))
            .build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      memory.remember(USER, record("rec-a1", "alpha beta gamma delta", Map.of()));
      memory.remember(USER, record("rec-a2", "alpha beta gamma delta", Map.of()));
      memory.remember(USER, record("rec-a3", "alpha beta gamma delta epsilon", Map.of()));
      memory.remember(USER, record("rec-a1", "an unrelated sentence entirely", Map.of()));
    }
    // Near duplicate admitted.
    try (var memory = Memory.builder().embedder(SAME).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      memory.remember(USER, record("rec-c1", "the kettle is in the kitchen", Map.of()));
      memory.remember(USER, record("rec-c2", "a bicycle leans on the shed", Map.of()));
    }
    // Contradiction (supersession) and invalidation.
    try (var memory = Memory.builder().embedder(DISTINCT).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      var claim = Map.of("subject", "office", "predicate", "city");
      memory.remember(USER, record("rec-b1", "The office is in Leeds.", claim));
      memory.remember(USER, record("rec-b2", "The office is in York.", claim));
      memory.invalidate(USER, SCOPE, "rec-b2", InvalidationReason.RETRACTED);
    }
    // Possible update: the update gate holds a claim on an incumbent's key without an update
    // signal (#70); and a conditional replace naming a stale hash (CONFLICT, #686).
    try (var memory =
        Memory.builder()
            .embedder(DISTINCT)
            .admission(AdmissionSettings.defaults().withUpdateGate(true, 0.5))
            .build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      var claim = Map.of("subject", "kai", "predicate", "editor");
      memory.remember(USER, record("rec-d1", "Kai prefers vim.", claim));
      memory.remember(USER, record("rec-d2", "Kai prefers emacs.", claim));
      memory.remember(USER, record("rec-e1", "The shed is painted green.", Map.of()));
      assertThatThrownBy(
              () ->
                  memory.supersede(
                      USER,
                      SCOPE,
                      "rec-e1",
                      "not-the-current-hash",
                      record("rec-e2", "The shed is painted blue.", Map.of())))
          .isInstanceOf(com.integrallis.memory.api.admission.StaleWriteException.class);
    }

    // A reassertion of a closed reading (#686, third review of #689) and the derived-source
    // cascade, whose lines name records in their details by design.
    try (var memory =
        Memory.builder()
            .embedder(DISTINCT)
            .clock(
                java.time.Clock.fixed(
                    Instant.parse("2026-12-01T12:00:00Z"), java.time.ZoneOffset.UTC))
            .build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      memory.remember(USER, record("rec-f1", "The gate code changed.", Map.of()));
      memory.invalidate(USER, SCOPE, "rec-f1", InvalidationReason.RETRACTED);
      memory.remember(
          USER,
          MemoryRecord.create(
              "rec-f2",
              SCOPE,
              MemoryType.SEMANTIC,
              "The gate code changed.",
              Map.of("authority", "HUMAN"),
              Instant.parse("2026-12-02T00:00:00Z")));
    }
    for (var policy :
        List.of(
            com.integrallis.memory.api.model.DerivedSourcePolicy.FLAG,
            com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE)) {
      try (var memory = Memory.builder().embedder(DISTINCT).build()) {
        memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
        memory.engine().derivedSourcePolicy(policy);
        memory.remember(USER, record("rec-g1", "The van is blue.", Map.of()));
        memory.remember(
            USER,
            record(
                "rec-g2",
                "The van is a colour.",
                Map.of(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, "rec-g1")));
        memory.remember(
            USER,
            record(
                "rec-g3",
                "Vehicles have colours.",
                Map.of(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, "rec-g2")));
        memory.invalidate(USER, SCOPE, "rec-g1", InvalidationReason.RETRACTED);
      }
    }

    var outcomes = EnumSet.noneOf(AdmissionJournal.Outcome.class);
    lines.forEach(line -> outcomes.add(line.outcome()));
    assertThat(outcomes)
        .as("the scenario reaches the outcomes whose detail can name another record")
        .contains(
            AdmissionJournal.Outcome.EXACT_DUPLICATE,
            AdmissionJournal.Outcome.NEAR_DUPLICATE,
            AdmissionJournal.Outcome.REFUSED,
            AdmissionJournal.Outcome.SUPERSEDED,
            AdmissionJournal.Outcome.RETIRED,
            AdmissionJournal.Outcome.POSSIBLE_UPDATE,
            AdmissionJournal.Outcome.CONFLICT,
            AdmissionJournal.Outcome.STALE_SOURCE);
    assertThat(lines)
        .as("the reassertion and the cascade's retirement were journalled")
        .anyMatch(line -> line.detail().contains("reasserts closed reading rec-f1"))
        .anyMatch(line -> line.detail().contains("every source of rec-g2 is retired"));
    assertThat(lines)
        .as("every line states the records its detail names (#686)")
        .allMatch(line -> line.namedIds().isPresent());

    var offending = new ArrayList<String>();
    for (var line : lines) {
      var matcher = ID.matcher(line.detail());
      while (matcher.find()) {
        var named = matcher.group();
        if (!named.equals(line.recordId()) && !line.namedIds().orElse(List.of()).contains(named)) {
          offending.add(line.toJsonLine());
        }
      }
    }
    assertThat(offending).as("lines naming a record in the detail only").isEqualTo(List.of());
  }
}
