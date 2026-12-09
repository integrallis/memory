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
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.StaleAfter;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #520: the rules {@link MemoryStore#currentVersionsOf} applies to the chain from a historical
 * record to its current version. Every hop, and a {@code staleSource} record's retired source, must
 * pass the caller's read rule; the record found must be current, not pending review, not stale
 * under exclude-stale, and known at the recall's known-at instant. Each rule ends the chain with
 * nothing found.
 */
class CurrentVersionChainTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-02-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-04-01T00:00:00Z");
  private static final Predicate<MemoryRecord> ANYONE = record -> true;

  private MemoryStore store;
  private int axis;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(16),
            null,
            RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  /** A distinct direction per record, so no admission reads one as a duplicate of another. */
  private float[] vector() {
    var v = new float[16];
    v[axis++] = 1;
    return v;
  }

  private MemoryRecord record(String id, String content, Map<String, String> metadata, Instant at) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC.id(), content, metadata, at);
  }

  private void remember(String id, String content, Map<String, String> metadata) {
    store.remember(record(id, content, metadata, T0), vector());
  }

  private void supersede(
      String id, String replacementId, Map<String, String> metadata, Instant at) {
    store.supersede(
        SCOPE,
        id,
        null,
        record(replacementId, "version " + replacementId, metadata, at),
        vector(),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        "jordan",
        MemoryStore.CandidateAccess.system("test"));
  }

  private MemoryRecord get(String id) {
    return store.get(SCOPE, id).orElseThrow();
  }

  private List<String> heads(String id, Predicate<MemoryRecord> through, Optional<Instant> known) {
    return store.currentVersionsOf(get(id), through, NOW, known).stream()
        .map(
            found ->
                found.head().id()
                    + found.retiredSource().map(source -> " via " + source).orElse(""))
        .toList();
  }

  private List<String> heads(String id, Predicate<MemoryRecord> through) {
    return heads(id, through, Optional.empty());
  }

  @Test
  void theChainIsFollowedToItsCurrentEnd() {
    remember("a", "version a", Map.of());
    supersede("a", "b", Map.of(), T1);
    supersede("b", "c", Map.of(), T2);

    assertThat(get("a").metadata()).containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "b");
    assertThat(heads("a", ANYONE)).containsExactly("c");
    assertThat(heads("c", ANYONE)).as("a current record has no current version").isEmpty();
  }

  @Test
  void aHopTheCallerMayNotReadEndsTheChainThoughItsEndIsReadable() {
    remember("a", "version a", Map.of());
    supersede("a", "b", Map.of(), T1);
    supersede("b", "c", Map.of(), T2);

    assertThat(heads("a", record -> !record.id().equals("b"))).isEmpty();
  }

  @Test
  void aStaleSourceRecordBringsTheSuccessorOnlyThroughAReadableRetiredSource() {
    remember("s", "version s", Map.of());
    supersede("s", "s2", Map.of(), T1);
    remember(
        "d",
        "a summary citing s",
        Map.of(Derivation.DERIVED_FROM_KEY, "s", Derivation.STALE_SOURCE_KEY, "s"));

    assertThat(heads("d", ANYONE)).containsExactly("s2 via s");
    assertThat(heads("d", record -> !record.id().equals("s"))).isEmpty();
  }

  @Test
  void aCurrentRecordPendingReviewIsNotFound() {
    remember("a", "version a", Map.of());
    supersede("a", "b", Map.of(MemoryStore.REVIEW_KEY, "pending"), T1);

    assertThat(get("b").metadata()).containsEntry(MemoryStore.REVIEW_KEY, "pending");
    assertThat(heads("a", ANYONE)).isEmpty();
  }

  @Test
  void aCurrentRecordStaleUnderExcludeStaleIsNotFound() {
    remember("a", "version a", Map.of());
    var stale = new HashMap<String, String>();
    stale.put(StaleAfter.KEY, "2026-03-15");
    supersede("a", "b", stale, T1);

    assertThat(heads("a", ANYONE)).as("exclude-stale off").containsExactly("b");
    store.excludeStale(true);
    assertThat(heads("a", ANYONE)).as("exclude-stale on, stale since 2026-03-15").isEmpty();
  }

  @Test
  void aCurrentRecordRecordedAfterTheKnownAtInstantIsNotFound() {
    remember("a", "version a", Map.of());
    supersede("a", "b", Map.of(), T2);

    assertThat(heads("a", ANYONE, Optional.of(NOW))).containsExactly("b");
    assertThat(heads("a", ANYONE, Optional.of(T1))).isEmpty();
  }

  @Test
  void aStoredMarkIsNeverReadBackAndAMarkDoesNotChangeTheHash() {
    remember(
        "legacy",
        "written with marks by a raw engine write",
        Map.of(
            MemoryStore.CURRENT_VERSION_KEY, "someone-else",
            MemoryStore.CURRENT_VERSION_OF_KEY, "someone-else"));

    var read = get("legacy");
    assertThat(read.metadata())
        .doesNotContainKeys(MemoryStore.CURRENT_VERSION_KEY, MemoryStore.CURRENT_VERSION_OF_KEY);
    assertThat(read.withMetadata(MemoryStore.CURRENT_VERSION_OF_KEY, "x").contentHash())
        .isEqualTo(read.contentHash());
    assertThat(read.withMetadata(MemoryStore.CURRENT_VERSION_KEY, "x").contentHash())
        .isEqualTo(read.contentHash());
  }

  @Test
  void theRecallPolicyNamesBothReadTimeSwitches() {
    var before = store.recallPolicy();
    store.appendCurrentVersion(true);
    var coupled = store.recallPolicy();
    store.excludeStale(true);

    assertThat(coupled).isNotEqualTo(before).contains("appendCurrentVersion=true");
    assertThat(store.recallPolicy()).isNotEqualTo(coupled).contains("excludeStale=true");
  }
}
