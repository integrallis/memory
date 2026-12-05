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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code Compaction.deduplicate} keeps the copy {@link MemoryStore#duplicateSurvivor} elects, as
 * the dreamed duplicate merge does: highest trust, then a pinned copy, then the earliest {@code
 * recordedAt}, then the smallest id (owner decision "highest trust everywhere"). Before, it kept
 * the earliest copy and never retired a copy recorded earlier than the one it compared from, so a
 * later copy of higher trust left both current. Every copy here has the same text and vector.
 */
class CompactionSurvivorTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final String TEXT = "Jordan's badge number is 4417.";

  private final Compaction compaction = new Compaction("curation");
  private final List<MemoryRecord> copies = new ArrayList<>();
  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void copy(String id, Trust trust, long secondsAfterT0, boolean pinned) {
    var metadata = new HashMap<String, String>();
    metadata.put(Trust.TRUST_KEY, trust.declared());
    if (pinned) {
      metadata.put(LifecycleMaintenance.PINNED_KEY, "true");
    }
    var record =
        MemoryRecord.create(
            id, SCOPE, MemoryType.SEMANTIC.id(), TEXT, metadata, T0.plusSeconds(secondsAfterT0));
    copies.add(record);
    store.remember(record, new float[] {1, 0, 0});
  }

  private Set<String> currentAfterDeduplicate() {
    compaction.deduplicate(store, SCOPE, 0.95, NOW);
    var current = new TreeSet<String>();
    for (var record : copies) {
      if (store.get(SCOPE, record.id()).orElseThrow().validity().isValidAt(NOW)) {
        current.add(record.id());
      }
    }
    return current;
  }

  private String elected() {
    return MemoryStore.duplicateSurvivor(copies).id();
  }

  @Test
  void aLaterAuthoritativeCopyOneSecondAfterAReportedOneSurvivesAlone() {
    copy("a-reported", Trust.REPORTED, 0, false);
    copy("b-authoritative", Trust.AUTHORITATIVE, 1, false);
    assertThat(elected()).isEqualTo("b-authoritative");
    assertThat(currentAfterDeduplicate()).containsExactly("b-authoritative");
  }

  @Test
  void anAuthoritativeCopyRecordedAtTheSameInstantAsAReportedOneSurvivesAlone() {
    copy("a-reported", Trust.REPORTED, 0, false);
    copy("b-authoritative", Trust.AUTHORITATIVE, 0, false);
    assertThat(elected()).isEqualTo("b-authoritative");
    assertThat(currentAfterDeduplicate()).containsExactly("b-authoritative");
  }

  @Test
  void anEarlierAuthoritativeCopySurvivesAlone() {
    copy("b-authoritative", Trust.AUTHORITATIVE, 0, false);
    copy("a-reported", Trust.REPORTED, 1, false);
    assertThat(elected()).isEqualTo("b-authoritative");
    assertThat(currentAfterDeduplicate()).containsExactly("b-authoritative");
  }

  @Test
  void anAuthoritativeCopyListedFirstAtTheSameInstantSurvivesAlone() {
    copy("b-authoritative", Trust.AUTHORITATIVE, 0, false);
    copy("a-reported", Trust.REPORTED, 0, false);
    assertThat(elected()).isEqualTo("b-authoritative");
    assertThat(currentAfterDeduplicate()).containsExactly("b-authoritative");
  }

  @Test
  void aLaterPinnedCopyOfEqualTrustSurvivesAndTheEarlierIsRetired() {
    copy("a-early", Trust.REPORTED, 0, false);
    copy("b-pinned", Trust.REPORTED, 1, true);
    assertThat(elected()).isEqualTo("b-pinned");
    assertThat(currentAfterDeduplicate()).containsExactly("b-pinned");
  }

  @Test
  void aPinnedCopyOfLowerTrustIsKeptBesideTheHigherTrustSurvivor() {
    copy("a-pinned", Trust.REPORTED, 0, true);
    copy("b-authoritative", Trust.AUTHORITATIVE, 1, false);
    assertThat(elected()).isEqualTo("b-authoritative");
    // The pin is never retired; the survivor is the higher-trust copy, which stays current.
    assertThat(currentAfterDeduplicate()).containsExactly("a-pinned", "b-authoritative");
  }

  @Test
  void ofThreeCopiesOnlyTheHighestTrustSurvives() {
    copy("a-reported", Trust.REPORTED, 0, false);
    copy("b-corroborated", Trust.CORROBORATED, 1, false);
    copy("c-authoritative", Trust.AUTHORITATIVE, 2, false);
    assertThat(elected()).isEqualTo("c-authoritative");
    assertThat(currentAfterDeduplicate()).containsExactly("c-authoritative");
  }

  @Test
  void amongEqualsTheEarliestSurvives() {
    copy("b-late", Trust.REPORTED, 1, false);
    copy("c-early", Trust.REPORTED, 0, false);
    copy("a-later", Trust.REPORTED, 2, false);
    assertThat(elected()).isEqualTo("c-early");
    assertThat(currentAfterDeduplicate()).containsExactly("c-early");
  }
}
