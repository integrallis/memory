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
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * #656, review of #864: the self-replacement fix (a supersession's re-derivation keeps a trunk
 * whose replacement is that same trunk) also covers orderings other than two supersessions. Each
 * case holds the segment's trunk lock while a supersession commits and parks its re-derivation,
 * runs another operation first inside the holder (the lock is reentrant, so its work runs at once),
 * then releases it, so the parked re-derivation runs second. The order is fixed by the lock, not by
 * timing; the reviewer's probe, made into tests.
 */
class TrunkReDerivationOrderTest {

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

  private static Memory seeded() {
    var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(LATER, ZoneOffset.UTC)).build();
    memory.remember(SELF, claim("spouse", "spouse", "Olga", 1));
    memory.remember(SELF, claim("birth", "birth-place", "Novgorod", 2));
    memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
    return memory;
  }

  private static List<MemoryRecord> currentTrunks(Memory memory) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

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

  /**
   * Holds the segment lock; runs {@code parked} in a thread until its write has committed and its
   * re-derivation waits for the lock; then runs {@code first} inside the holder; then releases.
   */
  private static void ordered(
      Memory memory, Consumer<Memory> parked, String parkedCloses, Consumer<Memory> first)
      throws Exception {
    var go = new CountDownLatch(1);
    var holding = new CountDownLatch(1);
    var failure = new AtomicReference<Throwable>();
    var holder =
        new Thread(
            () ->
                ClaimTrunk.underSegmentLock(
                    JORDAN,
                    () -> {
                      holding.countDown();
                      try {
                        go.await(60, TimeUnit.SECONDS);
                        first.accept(memory);
                      } catch (Throwable thrown) {
                        failure.set(thrown);
                      }
                      return null;
                    }));
    holder.start();
    assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();
    var task =
        new FutureTask<Void>(
            () -> {
              parked.accept(memory);
              return null;
            });
    var parkedThread = new Thread(task);
    parkedThread.start();
    Predicate<Memory> committed =
        m -> !m.engine().get(JORDAN, parkedCloses).orElseThrow().validity().isOpenValidity();
    for (var i = 0; i < 3000 && !committed.test(memory); i++) {
      Thread.sleep(10);
    }
    assertThat(committed.test(memory)).as("the parked write committed").isTrue();
    awaitParked(parkedThread);
    go.countDown();
    holder.join(60_000);
    task.get(60, TimeUnit.SECONDS);
    assertThat(failure.get()).isNull();
  }

  private static void supersedeSpouse(Memory memory) {
    memory.supersede(SELF, JORDAN, "spouse", null, claim("spouse-2", "spouse", "Nadia", 4));
  }

  /** One current trunk, narrating {@code current} as current and no removed claim. */
  private static void assertOneTrunk(Memory memory, List<String> current, List<String> gone) {
    var trunks = currentTrunks(memory);
    assertThat(trunks).as("one current trunk").hasSize(1);
    var trunk = trunks.getFirst();
    for (var value : current) {
      assertThat(trunk.content()).contains(value + " [current]");
    }
    for (var value : gone) {
      assertThat(trunk.content()).doesNotContain(value + " [");
    }
    for (var source : Derivation.sourceIdsOf(trunk)) {
      assertThat(memory.engine().get(JORDAN, source))
          .as("cited " + source)
          .hasValueSatisfying(record -> assertThat(ClaimTrunk.removed(record)).isFalse());
    }
  }

  /** C: a DELETE's re-derivation runs first, then the parked supersession's. */
  @Test
  void aDeleteBeforeAParkedSupersessionLeavesOneCurrentTrunk() throws Exception {
    try (var memory = seeded()) {
      ordered(
          memory,
          TrunkReDerivationOrderTest::supersedeSpouse,
          "spouse",
          m -> m.invalidate(SELF, JORDAN, "birth", InvalidationReason.RETRACTED));
      assertOneTrunk(memory, List.of("Nadia"), List.of("Novgorod"));
    }
  }

  /** D: a rebuild runs first, then the parked supersession's re-derivation. */
  @Test
  void aRebuildBeforeAParkedSupersessionLeavesOneCurrentTrunk() throws Exception {
    try (var memory = seeded()) {
      ordered(
          memory,
          TrunkReDerivationOrderTest::supersedeSpouse,
          "spouse",
          m -> m.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER));
      assertOneTrunk(memory, List.of("Nadia", "Novgorod"), List.of());
    }
  }
}
