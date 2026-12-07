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
package com.integrallis.memory.core.consolidation;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Visibility;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Owner decision on #630: the tier condenses only records that share one access policy, at every
 * level, as compaction folds do after #627. A segment's ordinary episodes and one owner-private
 * episode used to meet in sections, arcs and a global no one could read (#628); split by access,
 * the segment's summaries stay readable by the segment, the private episode is condensed only with
 * records of its own policy, and no summary is readable more widely than any record it restates.
 * Over a real store, with a verbatim summariser.
 */
class TierSplitsByAccessTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final AccessPolicy PLANNER = AccessPolicy.ownedBy("planner");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[256];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 256)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 256;
        }
      };

  private final Summarizer verbatim = (texts, instruction) -> String.join("\n", texts);

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(256),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  private Consolidation tier = tier();

  private Consolidation tier() {
    return Consolidation.over(store, verbatim, EMBEDDER, SCOPE, 2, 2, "consolidation");
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static final String[] TOPICS = {
    "kayaking on the lake", "baking sourdough bread", "a chess tournament", "repairing the bicycle",
    "planting tomatoes", "a jazz concert", "painting the fence", "learning Portuguese verbs",
    "a museum visit", "fixing the dishwasher"
  };

  private int topic;

  private void episode(String id, AccessPolicy access, String session, int second) {
    var metadata = new LinkedHashMap<String, String>();
    if (session != null) {
      metadata.put(Consolidation.SESSION_ID_KEY, session);
    }
    var content = "Jordan spent the afternoon on " + TOPICS[topic++ % TOPICS.length] + " " + id;
    var at = T0.plusSeconds(second);
    var decision =
        store.admit(
            MemoryRecord.create(id, SCOPE, MemoryType.EPISODIC, content, metadata, at)
                .withAccess(access),
            EMBEDDER.embed(content),
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            at,
            MemoryStore.CandidateAccess.system("test: writes the engine directly"));
    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    tier.onAdmission(decision, at);
  }

  private void segmentWithOnePrivateEpisode() {
    episode("d1", AccessPolicy.defaults(), null, 1);
    episode("d2", AccessPolicy.defaults(), null, 2);
    episode("p1", PLANNER, null, 3);
    episode("d3", AccessPolicy.defaults(), null, 4);
    episode("d4", AccessPolicy.defaults(), null, 5);
    episode("d5", AccessPolicy.defaults(), null, 6);
    tier.flush(T0.plusSeconds(10));
  }

  private List<MemoryRecord> currentSummaries() {
    return store.records(SCOPE).stream()
        .filter(r -> r.typeId().startsWith("summary."))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  /** The source records a summary restates, through sections and arcs. */
  private List<MemoryRecord> leaves(MemoryRecord summary) {
    var out = new ArrayList<MemoryRecord>();
    for (var id : summary.metadata().getOrDefault(Consolidation.DERIVED_FROM_KEY, "").split(",")) {
      var record = store.get(SCOPE, id).orElseThrow();
      if (record.typeId().startsWith("summary.")) {
        out.addAll(leaves(record));
      } else {
        out.add(record);
      }
    }
    return out;
  }

  private static AccessPolicy groupOf(MemoryRecord record) {
    return AccessPolicy.narrowest(List.of(record.access()));
  }

  /** Every current summary restates one access group and carries exactly that group's access. */
  private void assertEveryLevelIsOneAccessGroupAndReadable() {
    var summaries = currentSummaries();
    assertThat(summaries).isNotEmpty();
    for (var summary : summaries) {
      var leaves = leaves(summary);
      assertThat(leaves.stream().map(TierSplitsByAccessTest::groupOf).distinct())
          .as("access groups under " + summary.id())
          .hasSize(1);
      assertThat(summary.access())
          .as(summary.id())
          .isEqualTo(AccessPolicy.narrowest(leaves.stream().map(MemoryRecord::access).toList()));
      assertThat(summary.access().admitsNoOne()).as(summary.id()).isFalse();
    }
  }

  @Test
  void aPrivateEpisodeAmongSegmentOnesLeavesEveryLevelReadable() {
    segmentWithOnePrivateEpisode();

    assertEveryLevelIsOneAccessGroupAndReadable();
    var globals =
        currentSummaries().stream()
            .filter(r -> r.typeId().equals(Consolidation.GLOBAL_TYPE))
            .toList();
    assertThat(globals)
        .as("one global per access group")
        .extracting(r -> r.access().visibility())
        .containsExactlyInAnyOrder(Visibility.SEGMENT, Visibility.PRIVATE);
    var segmentGlobal =
        globals.stream().filter(r -> r.access().visibility() == Visibility.SEGMENT).findFirst();
    assertThat(segmentGlobal.orElseThrow().content())
        .contains("d1", "d2", "d3", "d4", "d5")
        .doesNotContain("p1");
  }

  @Test
  void retiringASourceReDerivesWithinItsAccessGroup() {
    segmentWithOnePrivateEpisode();
    var at = T0.plusSeconds(20);
    assertThat(
            store.invalidate(
                SCOPE, "d1", InvalidationClaim.of(at, InvalidationReason.RETRACTED, "test", at)))
        .isTrue();

    tier.onSourcesRetired(List.of("d1"), at);

    assertEveryLevelIsOneAccessGroupAndReadable();
    assertThat(currentSummaries())
        .noneMatch(r -> leaves(r).stream().anyMatch(l -> l.id().equals("d1")));
  }

  @Test
  void aSecondFlushAndARestartedTierWriteNothingNew() {
    segmentWithOnePrivateEpisode();
    var before = store.records(SCOPE).size();

    tier.flush(T0.plusSeconds(30));
    tier = tier();
    tier.flush(T0.plusSeconds(40));

    assertThat(store.records(SCOPE)).hasSize(before);
    assertEveryLevelIsOneAccessGroupAndReadable();
  }

  @Test
  void underSessionOrderASectionKeepsToOneSessionAndOneAccessGroup() {
    tier.order(Consolidation.Order.SESSION);
    episode("a1", AccessPolicy.defaults(), "A", 1);
    episode("p1", PLANNER, "A", 2);
    episode("a2", AccessPolicy.defaults(), "A", 3);
    episode("b1", AccessPolicy.defaults(), "B", 4);
    episode("p2", PLANNER, "A", 5);
    episode("a3", AccessPolicy.defaults(), "A", 6);
    tier.flush(T0.plusSeconds(10));

    assertEveryLevelIsOneAccessGroupAndReadable();
    var sections =
        currentSummaries().stream()
            .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
            .toList();
    for (var section : sections) {
      var leaves = leaves(section);
      assertThat(leaves).as(section.id()).hasSizeLessThanOrEqualTo(2);
      assertThat(leaves.stream().map(Consolidation::sessionOf).distinct())
          .as(section.id())
          .hasSize(1);
    }
  }
}
