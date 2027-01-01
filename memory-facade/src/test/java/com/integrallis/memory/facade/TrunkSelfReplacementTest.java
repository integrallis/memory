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
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * #656, found in review of #856: two supersessions of claims one trunk cites both commit before
 * either re-derivation takes the segment's trunk lock. The first re-derivation to run writes the
 * trunk narrating both new values; the second finds that trunk citing its closed claim, and its
 * replacement is an exact duplicate of that same trunk. Retiring the trunk then left both claims in
 * no current trunk. The lock is held by the test while the writes commit, so the order is fixed.
 */
class TrunkSelfReplacementTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant LATER = T0.plusSeconds(86_400);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[256];
          for (var word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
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

  private static MemoryRecord claim(String id, String predicate, String object, int second) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(ClaimGraph.SUBJECT_KEY, "igor-of-kiev");
    metadata.put(ClaimGraph.PREDICATE_KEY, predicate);
    metadata.put(ClaimGraph.OBJECT_KEY, object);
    metadata.put(WriteAuthority.KEY, WriteAuthority.HUMAN.name());
    return MemoryRecord.create(
        id,
        JORDAN,
        "semantic",
        "igor " + predicate + " " + object + ".",
        metadata,
        T0.plusSeconds(second));
  }

  private static List<MemoryRecord> currentTrunks(Memory memory) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  private static boolean closed(Memory memory, String id) {
    return !memory.engine().get(JORDAN, id).orElseThrow().validity().isOpenValidity();
  }

  /** Waits until {@code thread} is parked, as it is waiting for the held segment lock. */
  private static void awaitParked(Thread thread) throws InterruptedException {
    for (var i = 0; i < 3000; i++) {
      var state = thread.getState();
      if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
        return;
      }
      Thread.sleep(10);
    }
    throw new AssertionError("thread never waited for the segment lock: " + thread.getState());
  }

  @Test
  void twoSupersessionsCommittedBeforeEitherReDerivationLeaveOneCurrentTrunk() throws Exception {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(LATER, ZoneOffset.UTC)).build()) {
      memory.remember(SELF, claim("spouse", "spouse", "Olga", 1));
      memory.remember(SELF, claim("birth", "birth-place", "Novgorod", 2));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      assertThat(currentTrunks(memory)).hasSize(1);

      var holding = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var holder =
          new Thread(
              () ->
                  ClaimTrunk.underSegmentLock(
                      JORDAN,
                      () -> {
                        holding.countDown();
                        try {
                          release.await(60, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                        }
                        return null;
                      }));
      holder.start();
      assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();

      var first =
          new FutureTask<>(
              () ->
                  memory.supersede(
                      SELF, JORDAN, "spouse", null, claim("spouse-2", "spouse", "Nadia", 4)));
      var firstThread = new Thread(first);
      firstThread.start();
      for (var i = 0; i < 3000 && !closed(memory, "spouse"); i++) {
        Thread.sleep(10);
      }
      assertThat(closed(memory, "spouse")).as("the first write committed").isTrue();
      awaitParked(firstThread);

      var second =
          new FutureTask<>(
              () ->
                  memory.supersede(
                      SELF, JORDAN, "birth", null, claim("birth-2", "birth-place", "Kyiv", 5)));
      var secondThread = new Thread(second);
      secondThread.start();
      for (var i = 0; i < 3000 && !closed(memory, "birth"); i++) {
        Thread.sleep(10);
      }
      assertThat(closed(memory, "birth")).as("the second write committed").isTrue();
      awaitParked(secondThread);

      release.countDown();
      holder.join(30_000);
      first.get(30, TimeUnit.SECONDS);
      second.get(30, TimeUnit.SECONDS);

      var trunks = currentTrunks(memory);
      assertThat(trunks).as("a current trunk narrates the two claims").hasSize(1);
      assertThat(trunks.getFirst().content())
          .contains("Nadia [current]")
          .contains("Kyiv [current]")
          .doesNotContain("Olga [current]")
          .doesNotContain("Novgorod [current]");
    }
  }
}
