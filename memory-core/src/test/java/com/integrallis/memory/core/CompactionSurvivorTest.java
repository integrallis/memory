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
 * the dreamed duplicate merge does: highest trust, then the earliest {@code recordedAt}, then the
 * smallest id (owner decisions "highest trust everywhere" and, after the #526 review, no pin
 * tiebreak), within one scope and access policy. Before, it kept the earliest copy and never
 * retired a copy recorded earlier than the one it compared from, so a later copy of higher trust
 * left both current. Every copy here has the same text and vector.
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

  /**
   * Owner decision (#526 review): a pin does not elect the survivor. Any writer may post {@code
   * pinned: true}, so a pin that won the election let a plain writer's near-duplicate retire the
   * copy it restated. The pinned copy is still never retired.
   */
  @Test
  void aLaterPinnedCopyOfEqualTrustDoesNotWinAndBothStayCurrent() {
    copy("a-early", Trust.REPORTED, 0, false);
    copy("b-pinned", Trust.REPORTED, 1, true);
    assertThat(elected()).isEqualTo("a-early");
    assertThat(currentAfterDeduplicate()).containsExactly("a-early", "b-pinned");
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

  private void copyIn(MemoryScope scope, String id, Trust trust, long secondsAfterT0) {
    copyIn(
        scope,
        id,
        trust,
        secondsAfterT0,
        com.integrallis.memory.api.security.AccessPolicy.defaults());
  }

  private void copyIn(
      MemoryScope scope,
      String id,
      Trust trust,
      long secondsAfterT0,
      com.integrallis.memory.api.security.AccessPolicy access) {
    var metadata = new HashMap<String, String>();
    metadata.put(Trust.TRUST_KEY, trust.declared());
    var record =
        MemoryRecord.create(
                id, scope, MemoryType.SEMANTIC.id(), TEXT, metadata, T0.plusSeconds(secondsAfterT0))
            .withAccess(access);
    copies.add(record);
    store.remember(record, new float[] {1, 0, 0});
  }

  /**
   * Owner decision (#526 review): deduplicate compares only copies of one scope and one access
   * policy, as the dreamed merge does, so it never retires one agent's memory in favour of
   * another's.
   */
  @Test
  void copiesOfTwoAgentsAreNeverDeduplicatedAgainstEachOther() {
    copyIn(SCOPE.withAgent("agentA"), "a-agentA", Trust.REPORTED, 0);
    copyIn(SCOPE.withAgent("agentB"), "b-agentB", Trust.AUTHORITATIVE, 1);
    assertThat(currentAfterDeduplicate()).containsExactly("a-agentA", "b-agentB");
  }

  /** Nor a copy its owner may read in favour of one under another access policy. */
  @Test
  void copiesUnderTwoAccessPoliciesAreNeverDeduplicatedAgainstEachOther() {
    copyIn(SCOPE, "a-public", Trust.REPORTED, 0);
    copyIn(
        SCOPE,
        "b-private",
        Trust.AUTHORITATIVE,
        1,
        com.integrallis.memory.api.security.AccessPolicy.ownedBy("someone-else"));
    assertThat(currentAfterDeduplicate()).containsExactly("a-public", "b-private");
  }

  /**
   * A retired copy names its survivor under {@code supersededBy}, as a dreamed merge's does, so a
   * task revert of the survivor's writer can see it and bring it back.
   */
  @Test
  void aRetiredCopyNamesItsSurvivor() {
    copy("a-reported", Trust.REPORTED, 0, false);
    copy("b-authoritative", Trust.AUTHORITATIVE, 1, false);
    assertThat(currentAfterDeduplicate()).containsExactly("b-authoritative");
    assertThat(store.get(SCOPE, "a-reported").orElseThrow().metadata())
        .containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "b-authoritative");
  }

  /**
   * The trust gate inside {@code retireByCompaction} is reachable: a verification that lands
   * between the pass reading a candidate and retiring it raises the candidate above the survivor,
   * and the candidate is kept (#526 review, the reviewer's DocumentStore wrapper).
   */
  @Test
  void aVerificationRacingThePassKeepsTheCandidateByTrust() {
    var inner = new InMemoryDocumentStore();
    var armed = new boolean[] {false};
    var holder = new MemoryStore[1];
    var docs = new RacingDocumentStore(inner, armed, holder);
    try (var racing =
        new MemoryStore(
            docs,
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      holder[0] = racing;
      racing.remember(
          MemoryRecord.create(
              "a",
              SCOPE,
              MemoryType.SEMANTIC.id(),
              TEXT,
              new HashMap<>(java.util.Map.of(Trust.TRUST_KEY, "CORROBORATED")),
              T0),
          new float[] {1, 0, 0});
      racing.remember(
          MemoryRecord.create(
              "b",
              SCOPE,
              MemoryType.SEMANTIC.id(),
              TEXT,
              new HashMap<>(java.util.Map.of(Trust.TRUST_KEY, "REPORTED")),
              T0.plusSeconds(1)),
          new float[] {1, 0, 0});
      armed[0] = true;
      var stats = compaction.deduplicate(racing, SCOPE, 0.95, NOW);
      assertThat(armed[0]).as("the verification raced the pass").isFalse();
      assertThat(stats.keptByTrust()).isEqualTo(1);
      assertThat(stats.deduplicated()).isZero();
      assertThat(racing.get(SCOPE, "b").orElseThrow().validity().isValidAt(NOW)).isTrue();
      assertThat(Trust.of(racing.get(SCOPE, "b").orElseThrow().metadata()))
          .isEqualTo(Trust.AUTHORITATIVE);
    }
  }

  /**
   * A real document store that, once armed, records a verification of {@code b} right after the
   * compaction pass itself reads {@code b}: what a concurrent {@code /audit/verify} does when it
   * lands between the pass's read and its retirement.
   */
  private static final class RacingDocumentStore
      implements com.integrallis.memory.api.store.DocumentStore {
    private final InMemoryDocumentStore inner;
    private final boolean[] armed;
    private final MemoryStore[] holder;

    RacingDocumentStore(InMemoryDocumentStore inner, boolean[] armed, MemoryStore[] holder) {
      this.inner = inner;
      this.armed = armed;
      this.holder = holder;
    }

    @Override
    public java.util.Optional<String> get(String key) {
      if (armed[0] && key.endsWith("b") && readByCompaction()) {
        var value = inner.get(key);
        armed[0] = false;
        holder[0].verify(
            SCOPE,
            "b",
            new com.integrallis.memory.api.provenance.Verification(
                "verifier", NOW, Trust.AUTHORITATIVE, java.util.Optional.empty()));
        return value;
      }
      return inner.get(key);
    }

    /**
     * Whether the first caller outside MemoryStore (its nested document wrapper included) and this
     * class is the compaction pass.
     */
    private static boolean readByCompaction() {
      return StackWalker.getInstance()
          .walk(
              frames ->
                  frames
                      .filter(
                          f ->
                              !f.getClassName().contains("CompactionSurvivorTest")
                                  && !f.getClassName()
                                      .startsWith("com.integrallis.memory.core.MemoryStore"))
                      .findFirst()
                      .map(f -> f.getClassName() + "." + f.getMethodName())
                      .orElse(""))
          .endsWith("Compaction.deduplicate");
    }

    @Override
    public void put(String key, String value) {
      inner.put(key, value);
    }

    @Override
    public void put(String key, String value, java.time.Duration ttl) {
      inner.put(key, value, ttl);
    }

    @Override
    public boolean putIfAbsent(String key, String value) {
      return inner.putIfAbsent(key, value);
    }

    @Override
    public boolean contains(String key) {
      return inner.contains(key);
    }

    @Override
    public boolean delete(String key) {
      return inner.delete(key);
    }

    @Override
    public List<String> keysWithPrefix(String prefix) {
      return inner.keysWithPrefix(prefix);
    }

    @Override
    public int size() {
      return inner.size();
    }

    @Override
    public void clear() {
      inner.clear();
    }

    @Override
    public void compact() {
      inner.compact();
    }

    @Override
    public void close() {
      inner.close();
    }
  }
}
