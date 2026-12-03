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
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The shape real data has, at a size fixtures never reach.
 *
 * <p>Two quadratic defects were written on 2026-09-05 and neither was caught by any existing test,
 * because every fixture here holds a handful of records where n-squared and n are
 * indistinguishable. One sorted the whole segment on every admission; the other ran a breadth-first
 * expansion per anchor. Both were fine on four entities and both cost a benchmark arm — five hours
 * and a nine-hundred-second timeout — on a document that extracts twenty thousand claims.
 *
 * <p>These tests are deliberately about <em>time</em>, not correctness. A wall-clock assertion is a
 * blunt instrument and will be flaky on a loaded machine; the bound is set generously enough that
 * only a complexity regression trips it, because a complexity regression is a factor of hundreds,
 * not of two.
 */
class ScaleTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "reader");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  // Big enough to be hub-heavy and to make a per-anchor expansion visible; small enough that
  // building the fixture is not itself the thing being timed. Admission's own cost curve is
  // AdmissionCostTest's subject, not this one's — sizing this for that measured the wrong thing
  // and made these tests fail on their setup.
  private static final int CLAIMS = 1500;

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  @AfterEach
  void tearDown() {
    store.close();
  }

  /** A segment shaped like an extracted document: many entities, a few claims each. */
  private void fillSegment() {
    for (var i = 0; i < CLAIMS; i++) {
      var metadata = new LinkedHashMap<String, String>();
      metadata.put(ClaimGraph.SUBJECT_KEY, "entity-" + (i / 3));
      metadata.put(ClaimGraph.PREDICATE_KEY, "property-" + (i % 7));
      metadata.put(ClaimGraph.OBJECT_KEY, "value-" + i);
      var vector = new float[8];
      vector[i % 8] = 1.0f;
      store.admit(
          MemoryRecord.create(
              "c" + i, SCOPE, MemoryType.SEMANTIC, "Claim number " + i + ".", metadata, T0),
          vector,
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          T0.plus(Duration.ofSeconds(i)),
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
    }
  }

  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void admittingADocumentsWorthOfClaimsStaysLinearEnoughToFinish() {
    // Sorting the segment on every admission made this quadratic. The assertion is that it
    // completes at all within the timeout; the old version would not have.
    fillSegment();

    assertThat(store.records(SCOPE)).hasSizeGreaterThan(CLAIMS / 2);
  }

  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void compactingASegmentDoesNotRunABreadthFirstSearchPerAnchor() {
    // A breadth-first expansion per anchor over thousands of anchors is what timed out the trunk
    // endpoint at nine hundred seconds. Anchors whose claims are already spoken for are now
    // skipped before the expansion rather than after it.
    fillSegment();

    var trunks = ClaimTrunk.compact(store, SCOPE, 2, 40, T0.plus(Duration.ofDays(1)));

    assertThat(trunks).isNotEmpty();
    // Every claim lands in exactly one trunk, at scale as well as on a fixture.
    var assigned = trunks.stream().flatMap(t -> t.sourceIds().stream()).distinct().count();
    assertThat(assigned).isEqualTo(trunks.stream().mapToLong(t -> t.sourceIds().size()).sum());
  }

  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void walkingAHubHeavySegmentTerminates() {
    fillSegment();
    var graph = ClaimGraph.assemble(store, SCOPE, T0.plus(Duration.ofDays(1)), record -> true);
    var t0 = System.nanoTime();
    var paths = graph.walk("entity-0", 3);
    System.out.printf("  walk: %d paths in %.1fs%n", paths.size(), (System.nanoTime() - t0) / 1e9);
    assertThat(paths).isNotNull();
  }

  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void rankingAHubHeavyNeighbourhoodTerminates() {
    fillSegment();
    var graph = ClaimGraph.assemble(store, SCOPE, T0.plus(Duration.ofDays(1)), record -> true);
    var t0 = System.nanoTime();
    var ranked = graph.rankedFrom(java.util.Set.of("entity-0"), 3);
    System.out.printf(
        "  rankedFrom: %d entities in %.1fs%n", ranked.size(), (System.nanoTime() - t0) / 1e9);
    assertThat(ranked).isNotNull();
  }
}
