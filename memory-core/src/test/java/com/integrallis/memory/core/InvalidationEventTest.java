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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.temporal.InvalidationEvent;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #26: an external event closes the claims it names — the fix landing, not a clock — with its
 * reason and authority, journalled with the event as cause; nothing else is touched, nothing is
 * deleted, and an event that matches nothing says so.
 */
class InvalidationEventTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "repo");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant MERGED = Instant.parse("2026-03-05T12:00:00Z");
  private static final Instant RECORDED = Instant.parse("2026-03-05T12:00:05Z");
  private static final Instant LATER = Instant.parse("2026-03-10T00:00:00Z");

  private MemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void claim(String id, String subject, String predicate, String content, float... v) {
    store.admit(
        MemoryRecord.create(
            id,
            SCOPE,
            MemoryType.SEMANTIC,
            content,
            Map.of("subject", subject, "predicate", predicate, "authority", "AGENT"),
            T0),
        v,
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private static InvalidationEvent merge(String subject, String pattern) {
    return new InvalidationEvent(
        "ci",
        subject,
        pattern,
        InvalidationReason.CORRECTED,
        MERGED,
        RECORDED,
        WriteAuthority.PIPELINE,
        "PR #412 merged");
  }

  @Test
  void aMergeShapedEventClosesTheMatchingClaimsAndNothingElse() {
    claim("bug", "issue-17", "status.open", "Issue 17 is open: the cache key collides.", 1, 0, 0);
    claim("wip", "issue-17", "status.workaround", "Workaround: disable the cache.", 0, 1, 0);
    claim("owner", "issue-17", "owner", "Riley owns issue 17.", 0, 0, 1);
    claim("other", "issue-18", "status.open", "Issue 18 is open.", 1, 1, 0);
    lines.clear();

    var closed = store.applyEvent(SCOPE, merge("issue-17", "status.*"));

    assertThat(closed).containsExactlyInAnyOrder("bug", "wip");
    assertThat(store.get(SCOPE, "bug").orElseThrow().validity().isValidAt(LATER)).isFalse();
    assertThat(store.get(SCOPE, "owner").orElseThrow().validity().isValidAt(LATER))
        .as("different predicate")
        .isTrue();
    assertThat(store.get(SCOPE, "other").orElseThrow().validity().isValidAt(LATER))
        .as("different subject")
        .isTrue();
    var claim = store.get(SCOPE, "bug").orElseThrow().validity().invalidations().iterator().next();
    assertThat(claim.reason()).isEqualTo(InvalidationReason.CORRECTED);
    assertThat(claim.writerId()).isEqualTo("event:ci");
    assertThat(lines)
        .hasSize(2)
        .allSatisfy(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.RETIRED);
              assertThat(line.authority()).contains(WriteAuthority.PIPELINE);
              assertThat(line.detail()).contains("event ci").contains("PR #412 merged");
            });
  }

  @Test
  void theClosureIsVisibleOnlyFromTheEventsRecordedTime() {
    claim("bug", "issue-17", "status.open", "Issue 17 is open.", 1, 0, 0);
    store.applyEvent(SCOPE, merge("issue-17", "status.open"));

    var validity = store.get(SCOPE, "bug").orElseThrow().validity();
    assertThat(validity.isValidAt(LATER, MERGED)).as("not yet known when it merged").isTrue();
    assertThat(validity.isValidAt(LATER, RECORDED)).as("known once recorded").isFalse();
    assertThat(validity.isValidAt(T0)).as("history intact: never deleted").isTrue();
  }

  @Test
  void aClosureIsReversibleByALaterClaim() {
    claim("bug", "issue-17", "status.open", "Issue 17 is open.", 1, 0, 0);
    store.applyEvent(SCOPE, merge("issue-17", "status.open"));

    var reopened =
        store.admit(
            MemoryRecord.create(
                "again",
                SCOPE,
                MemoryType.SEMANTIC,
                "Issue 17 regressed and is open again.",
                Map.of("subject", "issue-17", "predicate", "status.open", "authority", "HUMAN"),
                LATER),
            new float[] {0.9f, 0.1f, 0},
            AdmissionSettings.defaults(),
            d -> {},
            LATER,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    // Written either way: admitted outright or as a near duplicate of the closed claim it reopens.
    assertThat(reopened)
        .isInstanceOfAny(AdmissionDecision.Admitted.class, AdmissionDecision.NearDuplicate.class);
    assertThat(store.get(SCOPE, "again").orElseThrow().validity().isValidAt(LATER)).isTrue();
    assertThat(store.get(SCOPE, "bug")).as("the closed claim is still there").isPresent();
  }

  @Test
  void anEventThatMatchesNothingIsJournalledAsSuch() {
    claim("bug", "issue-17", "status.open", "Issue 17 is open.", 1, 0, 0);
    lines.clear();

    var closed = store.applyEvent(SCOPE, merge("issue-99", "status.*"));

    assertThat(closed).isEmpty();
    assertThat(lines)
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.EVENT_NO_MATCH);
              assertThat(line.detail()).contains("issue-99").contains("status.*");
              assertThat(line.authority()).contains(WriteAuthority.PIPELINE);
            });
  }

  @Test
  void aPatternMatchesExactlyOrByStarGlob() {
    var event = merge("s", "status.*");
    assertThat(event.matches("status.open")).isTrue();
    assertThat(event.matches("status")).isFalse();
    assertThat(merge("s", "owner").matches("owner")).isTrue();
    assertThat(merge("s", "*").matches("anything")).isTrue();
    assertThat(merge("s", "a.b").matches("aXb")).as("a dot is literal").isFalse();
  }
}
