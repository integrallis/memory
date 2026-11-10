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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Trust as a list of events, not only a level.
 *
 * <p>A2. The scalar answers "how much is this believed"; it cannot answer <em>who last verified
 * this and when</em>, which is the question compliance actually asks. These tests pin that the
 * events accumulate on the record, that the scalar stays the gate rather than being replaced, and
 * that this store's one free consistency rule — a live verification cannot predate the moment the
 * store recorded the fact — is enforced rather than documented. It is this store's rule, not OKF's:
 * the normative OKF text makes {@code verified} independent of {@code generated.at} (#367).
 */
class VerificationTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant MON = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant TUE = Instant.parse("2026-03-03T00:00:00Z");
  private static final Instant WED = Instant.parse("2026-03-04T00:00:00Z");

  private static MemoryStore store(AdmissionJournal journal) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    store.admissionJournal(journal);
    return store;
  }

  private static MemoryRecord fact(Map<String, String> metadata) {
    return MemoryRecord.create(
        "f1", SCOPE, MemoryType.SEMANTIC, "jordan reports to sam", metadata, MON);
  }

  private static MemoryStore withFact(Map<String, String> metadata, AdmissionJournal journal) {
    var store = store(journal);
    store.remember(fact(metadata), new float[] {1, 0, 0});
    return store;
  }

  @Test
  @DisplayName("a verification names who checked it and when, and the events accumulate")
  void verificationsAccumulateOnTheRecord() {
    try (var store = withFact(Map.of(), AdmissionJournal.none())) {
      store.verify(SCOPE, "f1", Verification.by("hr-system", TUE, Trust.AUTHORITATIVE));
      var after =
          store.verify(SCOPE, "f1", Verification.by("dana", WED, Trust.CORROBORATED)).orElseThrow();

      var events = Verification.allOf(after.metadata());
      assertThat(events).hasSize(2);
      assertThat(events.stream().map(Verification::by)).containsExactly("hr-system", "dana");
      assertThat(Verification.latest(after.metadata()).orElseThrow().by()).isEqualTo("dana");
    }
  }

  @Test
  @DisplayName("the latest is by timestamp, not by position, so a backfill lands where it belongs")
  void latestIsByTimestampNotPosition() {
    try (var store = withFact(Map.of(), AdmissionJournal.none())) {
      store.verify(SCOPE, "f1", Verification.by("dana", WED, Trust.CORROBORATED));
      // Appended second, but describes a check that happened earlier. "Who last verified this" is
      // a question about the world, not about insertion order.
      var after =
          store
              .verify(SCOPE, "f1", Verification.by("hr-system", TUE, Trust.AUTHORITATIVE))
              .orElseThrow();

      assertThat(Verification.latest(after.metadata()).orElseThrow().by()).isEqualTo("dana");
    }
  }

  @Test
  @DisplayName("a verification lifts the trust level when it confers a higher one")
  void verificationRaisesTrust() {
    try (var store = withFact(Map.of(Trust.TRUST_KEY, "reported"), AdmissionJournal.none())) {
      var after =
          store
              .verify(SCOPE, "f1", Verification.by("payroll", TUE, Trust.AUTHORITATIVE))
              .orElseThrow();

      // The scalar remains the gate that supersession reads; the events explain why it says what
      // it says.
      assertThat(Trust.of(after.metadata())).isEqualTo(Trust.AUTHORITATIVE);
    }
  }

  @Test
  @DisplayName("a weaker verification is recorded but never lowers the level")
  void weakerVerificationDoesNotLowerTrust() {
    try (var store = withFact(Map.of(Trust.TRUST_KEY, "authoritative"), AdmissionJournal.none())) {
      var after =
          store.verify(SCOPE, "f1", Verification.by("intern", TUE, Trust.REPORTED)).orElseThrow();

      // Evidence accumulating cannot make a fact less checked than it already was. Withdrawing
      // confidence is invalidation -- a different operation with a different audit meaning, and
      // conflating them would let "I checked this and it is wrong" read as a weak endorsement.
      assertThat(Trust.of(after.metadata())).isEqualTo(Trust.AUTHORITATIVE);
      assertThat(Verification.allOf(after.metadata())).hasSize(1);
    }
  }

  @Test
  @DisplayName("a verification cannot predate the memory it describes")
  void verificationCannotPredateTheFact() {
    try (var store = withFact(Map.of(), AdmissionJournal.none())) {
      // OKF's verified.at < generated.at rule, which we lacked. One comparison, and it catches the
      // ordinary clock and backfill mistakes that turn an audit trail into a confidently wrong one.
      assertThatExceptionOfType(IllegalArgumentException.class)
          .isThrownBy(
              () ->
                  store.verify(
                      SCOPE,
                      "f1",
                      Verification.by("time-traveller", MON.minusSeconds(1), Trust.AUTHORITATIVE)))
          .withMessageContaining("predates");
    }
  }

  @Test
  @DisplayName("verifying an absent memory answers empty rather than inventing one")
  void verifyingAnAbsentMemoryIsEmpty() {
    try (var store = withFact(Map.of(), AdmissionJournal.none())) {
      assertThat(store.verify(SCOPE, "nope", Verification.by("dana", TUE, Trust.REPORTED)))
          .isEmpty();
    }
  }

  @Test
  @DisplayName("the verification is mirrored into the trail")
  void verificationIsJournalled() {
    var entries = new ArrayList<AdmissionJournal.Entry>();
    try (var store = withFact(Map.of(), AdmissionJournal.inMemory(entries))) {
      entries.clear();
      store.verify(SCOPE, "f1", Verification.by("payroll", TUE, Trust.AUTHORITATIVE));

      assertThat(entries).hasSize(1);
      assertThat(entries.getFirst().outcome()).isEqualTo(AdmissionJournal.Outcome.VERIFIED);
      assertThat(entries.getFirst().detail())
          .contains("payroll")
          .contains(Trust.AUTHORITATIVE.declared());
    }
  }

  @Test
  @DisplayName("events survive the round trip through metadata, including hostile content")
  void encodingSurvivesHostileContent() {
    // The separators and the escape character all appear in the payload. A `by` that could forge
    // an extra event is the same injection the journal's line format has to defend against.
    var nasty =
        new Verification(
            "a;b|c\\d", TUE, Trust.CORROBORATED, Optional.of("note with ; and | and \\ in it"));

    var decoded = Verification.decode(Verification.encode(List.of(nasty, nasty)));

    assertThat(decoded).hasSize(2).allSatisfy(v -> assertThat(v).isEqualTo(nasty));
  }

  @Test
  @DisplayName("a corrupt event is skipped rather than making the memory unreadable")
  void corruptEventsAreSkipped() {
    var good = Verification.by("dana", TUE, Trust.REPORTED);
    var encoded = Verification.encode(List.of(good)) + ";not-a-real-event";

    // A damaged audit line must not cost the record it sits on; the rest still answers the
    // question.
    assertThat(Verification.decode(encoded)).containsExactly(good);
  }

  @Test
  @DisplayName("an unverified memory reports no events rather than a placeholder")
  void unverifiedIsEmpty() {
    assertThat(Verification.allOf(Map.of())).isEmpty();
    assertThat(Verification.latest(Map.of())).isEmpty();
  }
}
