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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The two read modes the bi-temporal model always implied and never exposed.
 *
 * <p>{@code as-of} existed as a predicate threaded through recall. {@code history} and {@code
 * since} did not exist at all, so the two questions an enterprise actually asks of a memory that
 * forgets — <em>"what have you ever believed about this?"</em> and <em>"what changed after the
 * migration?"</em> — had no answer, even though every fact needed to answer them was already stored
 * on the records.
 *
 * <p>The second question is not hypothetical here: this project spent real time confused by results
 * that spanned builds, and had no way to ask which memories had moved.
 */
class HistoryAndSinceTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant MON = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant TUE = Instant.parse("2026-03-03T00:00:00Z");
  private static final Instant WED = Instant.parse("2026-03-04T00:00:00Z");
  private static final Instant THU = Instant.parse("2026-03-05T00:00:00Z");

  private static MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(3),
        new Bm25TextIndex(),
        RetrievalSettings.defaults());
  }

  private static MemoryRecord claim(String id, String value, Instant at) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        value,
        Map.of("subject", "jordan", "predicate", "city", "cardinality", "one"),
        at);
  }

  private static void admit(MemoryStore store, MemoryRecord record, float[] vector, Instant at) {
    store.admit(
        record,
        vector,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private static List<String> ids(List<MemoryRecord> records) {
    return records.stream().map(MemoryRecord::id).toList();
  }

  @Test
  @DisplayName("history returns every version of a claim, oldest first, including superseded ones")
  void historyKeepsTheSupersededVersions() {
    try (var store = store()) {
      admit(store, claim("v1", "berlin", MON), new float[] {1, 0, 0}, MON);
      admit(store, claim("v2", "lisbon", TUE), new float[] {0, 1, 0}, TUE);
      admit(store, claim("v3", "athens", WED), new float[] {0, 0, 1}, WED);

      // recall answers "where does jordan live"; history answers "where have we ever said". A
      // history with the superseded versions removed would be a view of the present wearing the
      // word history.
      assertThat(ids(store.history(SCOPE, "jordan", "city"))).containsExactly("v1", "v2", "v3");
    }
  }

  @Test
  @DisplayName("each version carries when it was believed and what ended it")
  void historyCarriesTheBoundsThatEndedEachVersion() {
    try (var store = store()) {
      admit(store, claim("v1", "berlin", MON), new float[] {1, 0, 0}, MON);
      admit(store, claim("v2", "lisbon", TUE), new float[] {0, 1, 0}, TUE);

      var history = store.history(SCOPE, "jordan", "city");
      var first = history.getFirst();
      var second = history.get(1);

      // The retraction is readable off the record, which is the point of keeping the evidence
      // rather than the conclusion: the earlier claim is bounded, the later one still open.
      assertThat(first.validity().invalidations()).isNotEmpty();
      assertThat(first.validity().isOpenValidity()).isFalse();
      assertThat(second.validity().isOpenValidity()).isTrue();
    }
  }

  @Test
  @DisplayName("history is exact about the relation and does not fold in a differently-named one")
  void historyDoesNotWidenAcrossPredicates() {
    try (var store = store()) {
      admit(store, claim("v1", "berlin", MON), new float[] {1, 0, 0}, MON);
      store.remember(
          MemoryRecord.create(
              "other",
              SCOPE,
              MemoryType.SEMANTIC,
              "lisbon",
              Map.of("subject", "jordan", "predicate", "location"),
              TUE),
          new float[] {0, 1, 0});

      // Admission may widen across equivalent relations to find a claim to correct. A history must
      // not: attributing `location`'s versions to `city` would misreport what was believed.
      assertThat(ids(store.history(SCOPE, "jordan", "city"))).containsExactly("v1");
      assertThat(ids(store.history(SCOPE, "jordan", "location"))).containsExactly("other");
    }
  }

  @Test
  @DisplayName("an unknown claim has an empty history rather than an error")
  void unknownClaimHasEmptyHistory() {
    try (var store = store()) {
      assertThat(store.history(SCOPE, "nobody", "city")).isEmpty();
    }
  }

  @Test
  @DisplayName("since reports what was recorded after the cutoff and not what came before")
  void sinceReportsNewRecords() {
    try (var store = store()) {
      store.remember(claim("old", "berlin", MON), new float[] {1, 0, 0});
      store.remember(
          MemoryRecord.create("new", SCOPE, MemoryType.SEMANTIC, "lisbon", Map.of(), WED),
          new float[] {0, 1, 0});

      assertThat(ids(store.since(SCOPE, TUE))).containsExactly("new");
    }
  }

  @Test
  @DisplayName("since reports a retraction, not only an ingest")
  void sinceReportsRetractionsOfOlderRecords() {
    try (var store = store()) {
      store.remember(claim("old", "berlin", MON), new float[] {1, 0, 0});

      // Recorded before the cutoff, retracted after it. Counting only recordedAt would make a mass
      // retraction invisible to the exact query asked after a bad migration.
      store.invalidate(SCOPE, "old", WED);

      assertThat(ids(store.since(SCOPE, TUE))).containsExactly("old");
    }
  }

  @Test
  @DisplayName("since reports a supersession on both sides of it")
  void sinceReportsBothVersionsOfASupersession() {
    try (var store = store()) {
      admit(store, claim("v1", "berlin", MON), new float[] {1, 0, 0}, MON);
      admit(store, claim("v2", "lisbon", WED), new float[] {0, 1, 0}, WED);

      // The new claim was recorded after the cutoff and the old one was bounded after it, so both
      // moved. An operator asking "what changed" needs the pair, not just the arrival.
      assertThat(ids(store.since(SCOPE, TUE))).containsExactly("v1", "v2");
    }
  }

  @Test
  @DisplayName("the bound is inclusive, and a quiet segment reports nothing rather than everything")
  void boundIsInclusiveAndQuietMeansEmpty() {
    try (var store = store()) {
      store.remember(claim("mon", "berlin", MON), new float[] {1, 0, 0});

      assertThat(ids(store.since(SCOPE, MON))).containsExactly("mon");
      assertThat(store.since(SCOPE, THU)).isEmpty();
    }
  }

  @Test
  @DisplayName("neither mode reaches another segment")
  void bothModesAreSegmentScoped() {
    var other = MemoryScope.of("globex", "sam");
    try (var store = store()) {
      admit(store, claim("ours", "berlin", MON), new float[] {1, 0, 0}, MON);
      store.remember(
          MemoryRecord.create(
              "theirs",
              other,
              MemoryType.SEMANTIC,
              "lisbon",
              Map.of("subject", "jordan", "predicate", "city"),
              MON),
          new float[] {0, 1, 0});

      // Same subject and relation in a different tenant. Isolation is not weaker on an audit path
      // than on a read path -- that would make history the way to read across a boundary.
      assertThat(ids(store.history(SCOPE, "jordan", "city"))).containsExactly("ours");
      assertThat(ids(store.since(SCOPE, MON))).containsExactly("ours");
    }
  }

  @Test
  @DisplayName("an erased segment has no history left to answer with")
  void erasureLeavesNoHistory() {
    try (var store = store()) {
      admit(store, claim("v1", "berlin", MON), new float[] {1, 0, 0}, MON);
      admit(store, claim("v2", "lisbon", TUE), new float[] {0, 1, 0}, TUE);

      store.erase(SCOPE, "req-1", WED, "dpo@acme", true);

      // History is the one read mode that deliberately survives retraction, so it is exactly the
      // mode that must NOT survive erasure -- otherwise it becomes the way to read back what was
      // legally destroyed.
      assertThat(store.history(SCOPE, "jordan", "city")).isEmpty();
      assertThat(store.since(SCOPE, MON)).isEmpty();
    }
  }

  @Test
  @DisplayName("history survives a restart, because reindex rebuilds what it reads")
  void historySurvivesReindex() {
    var documents = new InMemoryDocumentStore();
    // Deliberately not closed: MemoryStore.close() closes its document store, and this one clears
    // on close. Closing here would delete the very data the restart is supposed to find, and the
    // test would pass or fail for a reason unrelated to what it claims to measure.
    var first =
        new MemoryStore(
            documents,
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    admit(first, claim("v1", "berlin", MON), new float[] {1, 0, 0}, MON);
    admit(first, claim("v2", "lisbon", TUE), new float[] {0, 1, 0}, TUE);

    // A second store over the same documents: the claim index lives only in memory, so without
    // reindex rebuilding it a restarted process would answer "no history" for a segment that has
    // one -- indistinguishable from a segment nothing was ever written to.
    var restarted =
        new MemoryStore(
            documents,
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    assertThat(restarted.history(SCOPE, "jordan", "city"))
        .withFailMessage("before reindex the in-memory claim index is empty, by design")
        .isEmpty();

    restarted.reindex(restarted.segments(), text -> new float[] {1, 0, 0});

    assertThat(ids(restarted.history(SCOPE, "jordan", "city"))).containsExactly("v1", "v2");
  }
}
