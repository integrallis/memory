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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.dreaming.Change;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The dreamed duplicate merge chooses its survivor the way compaction does (#498): the
 * highest-trust copy, and the earliest among equals. A pin does not elect (owner decision after the
 * #526 review); a pinned copy is only never retired. It always kept the earliest, and since it
 * skips a restatement compaction would keep, a later copy of higher trust left the group unmerged
 * on every run while {@code deduplicate} kept the higher-trust copy and retired the other.
 *
 * <p>Each copy is recorded a second after the one before it, so "later" is a later {@code
 * recordedAt}, not an order of listing. {@code deduplicate} elects by the same rule ({@code
 * MemoryStore.duplicateSurvivor}, owner decision "highest trust everywhere"), so the two paths keep
 * the same copy whether the copies are recorded at one instant or a second apart. Before,
 * compaction never retired a copy recorded earlier than the one it compared from, so a second apart
 * it kept both a REPORTED copy and a later AUTHORITATIVE one.
 */
class DreamMergeSurvivorTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  /** A copy of the one text, valid from T0; when it is recorded is the clock's business. */
  private static MemoryRecord copy(String id, Map<String, String> extra) {
    var metadata = new HashMap<String, String>(Map.of("authority", "AGENT", "topics", id));
    metadata.putAll(extra);
    return MemoryRecord.create(id, JORDAN, "semantic", "Jordan prefers email.", metadata, T0);
  }

  /** A clock the test moves forward: each copy is written a second after the one before it. */
  private static final class SteppedClock extends Clock {
    private Instant now = T0;

    void step() {
      now = now.plusSeconds(1);
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private final SteppedClock clock = new SteppedClock();

  /** Remembers each copy a second after the previous one, recorded when it is written. */
  private void rememberInTurn(Memory memory, MemoryRecord... copies) {
    for (var record : copies) {
      clock.step();
      memory.remember(
          SELF,
          MemoryRecord.create(
              record.id(),
              record.scope(),
              record.typeId(),
              record.content(),
              record.metadata(),
              clock.instant()));
    }
    clock.step();
  }

  private static Map<String, String> trust(String level) {
    return Map.of(Trust.TRUST_KEY, level);
  }

  private Memory memory() {
    return memory(clock);
  }

  private static Memory memory(Clock clock) {
    return Memory.builder()
        .embedder(EMBEDDER)
        .clock(clock)
        .dreamStages(List.of("duplicate-merge"))
        .build();
  }

  /** What a dream proposes: target to survivor. */
  private static Map<String, String> merges(List<Change> changes) {
    var merges = new TreeMap<String, String>();
    for (var change : changes) {
      merges.put(change.target().orElseThrow(), change.survivor().orElse(""));
    }
    return merges;
  }

  private static List<String> current(Memory memory, String... ids) {
    return java.util.Arrays.stream(ids)
        .filter(id -> memory.engine().get(JORDAN, id).orElseThrow().validity().isOpenValidity())
        .toList();
  }

  /** Dreams, accepts what was proposed, and answers what the dream proposed. */
  private static Map<String, String> dreamAndAccept(Memory memory) {
    var proposal = memory.dream(SELF, JORDAN);
    var merges = merges(proposal.changes());
    if (!merges.isEmpty()) {
      memory.acceptProposal(SELF, JORDAN, proposal.id());
    }
    return merges;
  }

  @Test
  void aLaterCopyOfHigherTrustSurvives() {
    try (var memory = memory()) {
      rememberInTurn(
          memory,
          copy("m1-reported", trust("REPORTED")),
          copy("m2-authoritative", trust("AUTHORITATIVE")));

      assertThat(dreamAndAccept(memory))
          .as("the REPORTED copy merged into the later AUTHORITATIVE one")
          .containsExactly(Map.entry("m1-reported", "m2-authoritative"));
      assertThat(current(memory, "m1-reported", "m2-authoritative"))
          .containsExactly("m2-authoritative");
      assertThat(dreamAndAccept(memory)).as("re-dreaming proposes nothing new").isEmpty();
    }
  }

  /**
   * The case the issue probed, both copies recorded at one instant, where {@code deduplicate} keeps
   * the AUTHORITATIVE copy and retires the REPORTED one: the dreamed merge now does the same.
   */
  @Test
  void theDreamedMergeAgreesWithDeduplicate() {
    try (var dreamed = memory(CLOCK);
        var compacted = memory(CLOCK)) {
      for (var m : List.of(dreamed, compacted)) {
        m.remember(SELF, copy("m1-reported", trust("REPORTED")));
        m.remember(SELF, copy("m2-authoritative", trust("AUTHORITATIVE")));
      }
      dreamAndAccept(dreamed);
      compacted.deduplicate(JORDAN, 1.0);
      assertThat(current(dreamed, "m1-reported", "m2-authoritative"))
          .as("dreamed")
          .isEqualTo(current(compacted, "m1-reported", "m2-authoritative"))
          .containsExactly("m2-authoritative");
    }
  }

  /**
   * The copies left current by the dreamed merge and by {@code deduplicate}, each over its own
   * store holding {@code copies}, recorded {@code apart} seconds apart in the order given.
   */
  private static List<List<String>> bothPaths(long apart, MemoryRecord... copies) {
    var dreamedClock = new SteppedClock();
    var compactedClock = new SteppedClock();
    try (var dreamed = memory(dreamedClock);
        var compacted = memory(compactedClock)) {
      for (var record : copies) {
        for (var pair :
            List.of(Map.entry(dreamed, dreamedClock), Map.entry(compacted, compactedClock))) {
          pair.getValue().now = pair.getValue().now.plusSeconds(apart);
          pair.getKey()
              .remember(
                  SELF,
                  MemoryRecord.create(
                      record.id(),
                      record.scope(),
                      record.typeId(),
                      record.content(),
                      record.metadata(),
                      pair.getValue().instant()));
        }
      }
      dreamedClock.step();
      compactedClock.step();
      dreamAndAccept(dreamed);
      compacted.deduplicate(JORDAN, 1.0);
      var ids = java.util.Arrays.stream(copies).map(MemoryRecord::id).toArray(String[]::new);
      return List.of(current(dreamed, ids), current(compacted, ids));
    }
  }

  @Test
  void bothPathsKeepALaterAuthoritativeCopyOneSecondAfterAReportedOne() {
    assertThat(
            bothPaths(
                1,
                copy("m1-reported", trust("REPORTED")),
                copy("m2-authoritative", trust("AUTHORITATIVE"))))
        .containsExactly(List.of("m2-authoritative"), List.of("m2-authoritative"));
  }

  @Test
  void bothPathsKeepAnEarlierAuthoritativeCopy() {
    for (var apart : List.of(0L, 1L)) {
      assertThat(
              bothPaths(
                  apart,
                  copy("m1-authoritative", trust("AUTHORITATIVE")),
                  copy("m2-reported", trust("REPORTED"))))
          .as(apart + " s apart")
          .containsExactly(List.of("m1-authoritative"), List.of("m1-authoritative"));
    }
  }

  /**
   * A pin does not elect the survivor (owner decision, #526 review): any writer may pin, so a later
   * pinned copy of equal trust no longer wins. Both stay current on both paths: the earlier copy
   * survives and the pinned one is kept, as a pin always is.
   */
  @Test
  void bothPathsKeepBothCopiesWhenTheLaterOneIsPinnedAtEqualTrust() {
    assertThat(
            bothPaths(
                1,
                copy("m1-early", trust("REPORTED")),
                copy(
                    "m2-pinned",
                    Map.of(Trust.TRUST_KEY, "REPORTED", LifecycleMaintenance.PINNED_KEY, "true"))))
        .containsExactly(List.of("m1-early", "m2-pinned"), List.of("m1-early", "m2-pinned"));
  }

  @Test
  void bothPathsKeepTheHighestTrustOfThreeCopies() {
    assertThat(
            bothPaths(
                1,
                copy("m1-reported", trust("REPORTED")),
                copy("m2-corroborated", trust("CORROBORATED")),
                copy("m3-authoritative", trust("AUTHORITATIVE"))))
        .containsExactly(List.of("m3-authoritative"), List.of("m3-authoritative"));
  }

  @Test
  void threeCopiesMergeIntoTheHighestTrustOne() {
    try (var memory = memory()) {
      rememberInTurn(
          memory,
          copy("m1-reported", trust("REPORTED")),
          copy("m2-authoritative", trust("AUTHORITATIVE")),
          copy("m3-reported", trust("REPORTED")));

      assertThat(dreamAndAccept(memory))
          .containsExactly(
              Map.entry("m1-reported", "m2-authoritative"),
              Map.entry("m3-reported", "m2-authoritative"));
      assertThat(current(memory, "m1-reported", "m2-authoritative", "m3-reported"))
          .containsExactly("m2-authoritative");
      assertThat(dreamAndAccept(memory)).as("re-dreaming proposes nothing new").isEmpty();
    }
  }

  /**
   * A later pinned copy of the same trust does not take over an earlier unpinned one (#526 review):
   * the earlier one survives, the pinned one is never proposed, and nothing merges.
   */
  @Test
  void aPinnedCopyDoesNotRetireAnEarlierUnpinnedOneOfTheSameTrust() {
    try (var memory = memory()) {
      rememberInTurn(
          memory,
          copy("m1", Map.of()),
          copy("m2-pinned", Map.of(LifecycleMaintenance.PINNED_KEY, "true")));

      assertThat(dreamAndAccept(memory)).isEmpty();
      assertThat(current(memory, "m1", "m2-pinned")).containsExactly("m1", "m2-pinned");
    }
  }

  @Test
  void aPinnedLowerTrustCopyIsKeptBesideTheHigherTrustSurvivor() {
    try (var memory = memory()) {
      rememberInTurn(
          memory,
          copy(
              "m1-pinned",
              Map.of(Trust.TRUST_KEY, "REPORTED", LifecycleMaintenance.PINNED_KEY, "true")),
          copy("m2-authoritative", trust("AUTHORITATIVE")),
          copy("m3-reported", trust("REPORTED")));

      assertThat(dreamAndAccept(memory))
          .as("the pin is never proposed; the unpinned copy merges into the highest trust")
          .containsExactly(Map.entry("m3-reported", "m2-authoritative"));
      assertThat(current(memory, "m1-pinned", "m2-authoritative", "m3-reported"))
          .containsExactly("m1-pinned", "m2-authoritative");
      assertThat(dreamAndAccept(memory)).as("re-dreaming proposes nothing new").isEmpty();
    }
  }

  /** The earliest of equal copies still survives: the order compaction keeps (#498 control). */
  @Test
  void theEarliestOfEqualCopiesSurvives() {
    try (var memory = memory()) {
      rememberInTurn(memory, copy("m2", Map.of()), copy("m1", Map.of()));

      assertThat(dreamAndAccept(memory))
          .as("m2 was written first, so it survives whatever the ids sort to")
          .containsExactly(Map.entry("m1", "m2"));
    }
  }
}
