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
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.AuthoredStatus;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.StaleAfter;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #58: the authored lifecycle. {@code status} (draft, stable, deprecated) and {@code stale_after}
 * are first-class on the record's metadata with typed accessors; a passed {@code stale_after}
 * closes validity under {@link InvalidationReason#STALE} when maintenance runs, nothing is deleted,
 * and a stale memory that is re-asserted reappears. Every instant is fixed.
 */
class AuthoredLifecycleTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");
  private static final Instant DUE_AT = Instant.parse("2026-06-01T00:00:00Z");
  private static final float[] VECTOR = {1, 0, 0};

  private MemoryStore store;
  private LifecycleMaintenance maintenance;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    maintenance = new LifecycleMaintenance(TypeRegistry.withBuiltIns(), "maintenance");
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static MemoryRecord memory(String id, String typeId, Map<String, String> metadata) {
    return MemoryRecord.create(
        id, SCOPE, typeId, "The billing service does not deploy on Fridays.", metadata, T0);
  }

  private static Map<String, String> authored(String status, String staleAfter) {
    var metadata = new HashMap<String, String>();
    metadata.put("authority", "HUMAN");
    if (status != null) {
      metadata.put(AuthoredStatus.KEY, status);
    }
    if (staleAfter != null) {
      metadata.put(StaleAfter.KEY, staleAfter);
    }
    return metadata;
  }

  private AdmissionDecision admit(MemoryRecord record, Instant now) {
    return store.admit(
        record,
        VECTOR,
        AdmissionSettings.defaults(),
        d -> {},
        now,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private List<String> recalled(Instant now) {
    return store.recall(SCOPE, VECTOR, 10, MemoryFilter.any(), now).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  // ---- the typed accessors ----

  @Test
  void statusAndStaleAfterAreReadThroughTypedAccessorsUnderOkfNames() {
    var metadata = authored("Deprecated", "2026-06-01");

    assertThat(AuthoredStatus.KEY).isEqualTo("status");
    assertThat(StaleAfter.KEY).isEqualTo("stale_after");
    assertThat(AuthoredStatus.of(metadata)).contains(AuthoredStatus.DEPRECATED);
    assertThat(AuthoredStatus.DRAFT.declared()).isEqualTo("draft");
    assertThat(StaleAfter.declared(metadata)).contains("2026-06-01");
    // OKF's reading: stale when today >= stale_after, so from the start of the date, UTC.
    assertThat(StaleAfter.staleAt(metadata)).contains(DUE_AT);
    assertThat(StaleAfter.isStaleAt(metadata, DUE_AT.minusSeconds(1))).isFalse();
    assertThat(StaleAfter.isStaleAt(metadata, DUE_AT)).isTrue();
  }

  @Test
  void anAbsentOrUnreadableDeclarationIsEmptyNeverAGuess() {
    assertThat(AuthoredStatus.of(Map.of())).isEmpty();
    assertThat(AuthoredStatus.of(Map.of(AuthoredStatus.KEY, "retired"))).isEmpty();
    assertThat(StaleAfter.staleAt(Map.of())).isEmpty();
    assertThat(StaleAfter.staleAt(Map.of(StaleAfter.KEY, "next spring"))).isEmpty();
    assertThat(StaleAfter.isStaleAt(Map.of(StaleAfter.KEY, "next spring"), Instant.MAX)).isFalse();
  }

  /**
   * #367: the normative OKF v0.2 text (SPEC.md at 62432a0, §5.5) writes {@code stale_after} as an
   * ISO 8601 datetime with an offset; okf-agent-memory writes a date. Both are read, the instant is
   * derived, and the author's text is what is stored.
   */
  @Test
  void anOkfDatetimeIsItsInstantAndItsTextIsKeptAsWritten() {
    var utc = authored(null, "2026-06-01T12:30:00Z");
    var offset = authored(null, "2026-06-01T12:30:00+00:00");
    var east = authored(null, "2026-06-01T14:30:00+02:00");
    var noon = Instant.parse("2026-06-01T12:30:00Z");

    for (var metadata : List.of(utc, offset, east)) {
      assertThat(StaleAfter.staleAt(metadata)).contains(noon);
      assertThat(StaleAfter.isStaleAt(metadata, noon.minusSeconds(1))).isFalse();
      assertThat(StaleAfter.isStaleAt(metadata, noon)).isTrue();
    }
    // The spelling is not rewritten: +00:00 stays +00:00, so an export writes back what was read.
    assertThat(StaleAfter.declared(offset)).contains("2026-06-01T12:30:00+00:00");
    assertThat(StaleAfter.declared(" 2026-06-01T12:30:00Z ")).contains("2026-06-01T12:30:00Z");
    // No offset: the spec requires one, and assuming UTC would move the instant.
    assertThat(StaleAfter.parse("2026-06-01T12:30:00")).isEmpty();
    assertThat(StaleAfter.declared("2026-06-01T12:30:00")).isEmpty();
    // The older date form still reads, as the start of the date, UTC.
    assertThat(StaleAfter.parse("2026-06-01")).contains(DUE_AT);
  }

  @Test
  void bothFieldsArePartOfContentIdentity() {
    var plain = memory("m", "semantic", authored(null, null));
    var stable = memory("m", "semantic", authored("stable", null));
    var draft = memory("m", "semantic", authored("draft", null));
    var dated = memory("m", "semantic", authored(null, "2026-06-01"));
    var later = memory("m", "semantic", authored(null, "2027-06-01"));

    assertThat(List.of(plain, stable, draft, dated, later))
        .extracting(MemoryRecord::contentHash)
        .doesNotHaveDuplicates();
  }

  // ---- stale_after retires on schedule ----

  @Test
  void aStaleMemoryIsRetiredOnScheduleByAStaleClaimAndNothingIsDeleted() {
    store.remember(memory("freeze", "semantic", authored("stable", "2026-06-01")), VECTOR);

    var before = maintenance.maintain(store, SCOPE, DUE_AT.minusSeconds(1));
    assertThat(before.stale()).isZero();
    assertThat(recalled(DUE_AT.minusSeconds(1))).containsExactly("freeze");

    var sweep = Instant.parse("2026-06-03T12:00:00Z");
    var after = maintenance.maintain(store, SCOPE, sweep);

    assertThat(after.stale()).isEqualTo(1);
    var record = store.get(SCOPE, "freeze").orElseThrow();
    assertThat(record.validity().invalidations())
        .singleElement()
        .satisfies(
            claim -> {
              // Closed at the authored date, learned when maintenance ran: the two clocks.
              assertThat(claim.reason()).isEqualTo(InvalidationReason.STALE);
              assertThat(claim.at()).isEqualTo(DUE_AT);
              assertThat(claim.recordedAt()).isEqualTo(sweep);
              assertThat(claim.writerId()).isEqualTo("maintenance");
            });
    assertThat(recalled(sweep)).isEmpty();
    // Still readable as of when it held, and as of what the store knew before the sweep.
    assertThat(record.validity().isValidAt(DUE_AT.minusSeconds(1))).isTrue();
    assertThat(record.validity().isValidAt(DUE_AT.plusSeconds(60), sweep.minusSeconds(1))).isTrue();
    assertThat(store.records(SCOPE)).extracting(MemoryRecord::id).containsExactly("freeze");

    // Idempotent: a closed memory is not closed again.
    assertThat(maintenance.maintain(store, SCOPE, sweep.plusSeconds(60)).stale()).isZero();
    assertThat(store.get(SCOPE, "freeze").orElseThrow().validity().invalidations()).hasSize(1);
  }

  @Test
  void staleAfterAppliesToEveryTypeAndAPinDoesNotOutrankTheAuthorsOwnDate() {
    var pinned = authored(null, "2026-06-01");
    pinned.put(LifecycleMaintenance.PINNED_KEY, "true");
    store.remember(memory("pinned", "episodic", pinned), VECTOR);
    store.remember(memory("custom", "ticket", authored(null, "2026-06-01")), VECTOR);
    store.remember(memory("undated", "semantic", authored("draft", null)), VECTOR);

    var stats = maintenance.maintain(store, SCOPE, DUE_AT);

    assertThat(stats.stale()).isEqualTo(2);
    assertThat(store.get(SCOPE, "pinned").orElseThrow().validity().isOpenValidity()).isFalse();
    assertThat(store.get(SCOPE, "custom").orElseThrow().validity().isOpenValidity()).isFalse();
    assertThat(store.get(SCOPE, "undated").orElseThrow().validity().isOpenValidity()).isTrue();
  }

  @Test
  void aDateBeforeTheMemoryBeganClosesItAtItsStartNotBeforeIt() {
    store.remember(memory("late", "semantic", authored(null, "2026-01-01")), VECTOR);

    maintenance.maintain(store, SCOPE, T0.plusSeconds(1));

    var claim = store.get(SCOPE, "late").orElseThrow().validity().invalidations().iterator().next();
    assertThat(claim.reason()).isEqualTo(InvalidationReason.STALE);
    assertThat(claim.at()).isEqualTo(T0);
  }

  // ---- reaffirmed, it reappears ----

  @Test
  void aStaleMemoryReassertedWithALaterDateReappearsAndTheStaleReadingStaysClosed() {
    admit(memory("freeze", "semantic", authored("stable", "2026-06-01")), T0);
    var sweep = Instant.parse("2026-06-03T12:00:00Z");
    maintenance.maintain(store, SCOPE, sweep);
    assertThat(recalled(sweep)).isEmpty();

    var reaffirmedAt = Instant.parse("2026-06-04T08:00:00Z");
    var reaffirmed =
        MemoryRecord.create(
            "freeze-2",
            SCOPE,
            "semantic",
            "The billing service does not deploy on Fridays.",
            authored("stable", "2026-12-01"),
            reaffirmedAt);
    var decision = admit(reaffirmed, reaffirmedAt);

    assertThat(decision).isNotInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(recalled(reaffirmedAt)).containsExactly("freeze-2");
    assertThat(store.get(SCOPE, "freeze").orElseThrow().validity().invalidations())
        .extracting(InvalidationClaim::reason)
        .containsExactly(InvalidationReason.STALE);
    // And the new reading keeps its own schedule.
    maintenance.maintain(store, SCOPE, Instant.parse("2026-12-01T00:00:00Z"));
    assertThat(recalled(Instant.parse("2026-12-01T00:00:00Z"))).isEmpty();
  }

  @Test
  void aStaleMemoryReassertedWithoutADateReappearsForGood() {
    admit(memory("freeze", "semantic", authored(null, "2026-06-01")), T0);
    maintenance.maintain(store, SCOPE, DUE_AT);

    var reaffirmedAt = DUE_AT.plusSeconds(3600);
    admit(
        MemoryRecord.create(
            "freeze-2",
            SCOPE,
            "semantic",
            "The billing service does not deploy on Fridays.",
            authored(null, null),
            reaffirmedAt),
        reaffirmedAt);
    var muchLater = Instant.parse("2030-01-01T00:00:00Z");
    maintenance.maintain(store, SCOPE, muchLater);

    assertThat(recalled(muchLater)).containsExactly("freeze-2");
  }

  @Test
  void repeatingTheSamePassedDateIsNotAReaffirmation() {
    admit(memory("freeze", "semantic", authored(null, "2026-06-01")), T0);
    maintenance.maintain(store, SCOPE, DUE_AT);

    var decision = admit(memory("freeze-again", "semantic", authored(null, "2026-06-01")), DUE_AT);

    // Identical content and identical, already-passed date: nothing new was said.
    assertThat(decision).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(recalled(DUE_AT)).isEmpty();
  }

  // ---- read time: one switch, off by default (#58, owner decision "read-time + one setting") ----

  @Test
  void byDefaultAPassedDateStillRecallsUntilMaintenanceRuns() {
    store.remember(memory("freeze", "semantic", authored(null, "2026-06-01")), VECTOR);

    assertThat(store.excludeStale()).isFalse();
    assertThat(recalled(DUE_AT.plusSeconds(86_400))).containsExactly("freeze");
  }

  @Test
  void withExcludeStaleRecallLeavesAStaleMemoryOutFromItsDateAndWritesNothing() {
    store.remember(memory("freeze", "semantic", authored(null, "2026-06-01")), VECTOR);
    store.remember(memory("later", "semantic", authored(null, "2026-09-01")), VECTOR);
    store.remember(memory("undated", "semantic", authored("stable", null)), VECTOR);
    store.excludeStale(true);

    assertThat(recalled(DUE_AT.minusSeconds(1)))
        .containsExactlyInAnyOrder("freeze", "later", "undated");
    assertThat(recalled(DUE_AT)).containsExactlyInAnyOrder("later", "undated");

    // A read, not a retirement: no claim, the record still open, nothing deleted.
    var record = store.get(SCOPE, "freeze").orElseThrow();
    assertThat(record.validity().invalidations()).isEmpty();
    assertThat(record.validity().isOpenValidity()).isTrue();
    // Maintenance still journals the STALE closure when it runs, at the authored instant.
    assertThat(maintenance.maintain(store, SCOPE, DUE_AT.plusSeconds(60)).stale()).isEqualTo(1);
    assertThat(store.get(SCOPE, "freeze").orElseThrow().validity().invalidations())
        .singleElement()
        .satisfies(claim -> assertThat(claim.at()).isEqualTo(DUE_AT));
  }

  @Test
  void withExcludeStaleARecallAsOfBeforeTheDateStillServesIt() {
    store.remember(memory("freeze", "semantic", authored(null, "2026-06-01")), VECTOR);
    store.excludeStale(true);
    var later = DUE_AT.plusSeconds(10 * 86_400L);

    var asOf =
        store.recall(SCOPE, VECTOR, 10, MemoryFilter.any().validAt(DUE_AT.minusSeconds(1)), later);

    // The same instant a STALE claim would close it at: before it the memory held.
    assertThat(asOf).extracting(MemoryRecord::id).containsExactly("freeze");
    assertThat(recalled(later)).isEmpty();
  }

  @Test
  void withExcludeStaleAReaffirmedReadingRecallsAndTheStaleOneDoesNot() {
    admit(memory("freeze", "semantic", authored("stable", "2026-06-01")), T0);
    store.excludeStale(true);
    var reaffirmedAt = Instant.parse("2026-06-04T08:00:00Z");
    admit(
        MemoryRecord.create(
            "freeze-2",
            SCOPE,
            "semantic",
            "The billing service does not deploy on Fridays.",
            authored("stable", "2026-12-01"),
            reaffirmedAt),
        reaffirmedAt);

    assertThat(recalled(reaffirmedAt)).containsExactly("freeze-2");
  }

  @Test
  void theConfigDescriptionNamesTheReadTimeRuleOnlyWhenItIsOn() {
    assertThat(LifecycleMaintenance.describeAuthoredLifecycle(false))
        .isEqualTo(
            "status=surfaced-not-filtered staleAfter=closes-validity reason=STALE"
                + " at=instant-or-start-of-date-UTC when=maintenance pinExempt=false"
                + " reaffirm=re-assert-with-later-or-no-date identity=in-content-hash");
    assertThat(LifecycleMaintenance.describeAuthoredLifecycle(true))
        .contains("when=maintenance")
        .contains("recall=excludes-stale-at-read");
  }

  // ---- status is surfaced, not filtered ----

  @Test
  void recallSurfacesTheAuthoredStatusAndDoesNotFilterOnIt() {
    store.remember(
        MemoryRecord.create("d", SCOPE, "semantic", "draft note", authored("draft", null), T0),
        VECTOR);
    store.remember(
        MemoryRecord.create(
            "x", SCOPE, "semantic", "deprecated note", authored("deprecated", null), T0),
        VECTOR);

    var hits = store.recall(SCOPE, VECTOR, 10, MemoryFilter.any(), T0);

    assertThat(hits)
        .extracting(r -> AuthoredStatus.of(r.metadata()).orElseThrow())
        .containsExactlyInAnyOrder(AuthoredStatus.DRAFT, AuthoredStatus.DEPRECATED);
  }

  @Test
  void thePolicyIsDescribedForConfig() {
    assertThat(LifecycleMaintenance.describeAuthoredLifecycle(false))
        .contains("status=surfaced")
        .contains("reason=STALE")
        .contains("when=maintenance");
  }
}
