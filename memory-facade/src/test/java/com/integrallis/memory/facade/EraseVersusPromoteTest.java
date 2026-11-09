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
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.security.Principal;
import java.util.ArrayList;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * #305 with #310's gap: a segment erasure and a promotion into that segment do not interleave. A
 * promotion admits its staged memories one by one; an erasure running between two admissions
 * removed the first and left the rest, so memories promoted from the erased subject's session
 * landed after the erasure that was meant to remove them. Either the erasure runs first and the
 * promotion lands whole after it, or the promotion lands whole and the erasure removes it.
 *
 * <p>Since #300 the erasure also removes the segment's sessions, so a promotion that comes second
 * finds nothing to promote: either way nothing is left, in long-term memory or in working memory,
 * and an open task in the segment is gone with its note.
 */
class EraseVersusPromoteTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final int ITERATIONS = Integer.getInteger("race.iterations", 100);
  private static final int STAGED = 30;

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var random = new SplittableRandom(text.hashCode());
          var vector = new float[32];
          for (var i = 0; i < vector.length; i++) {
            vector[i] = (float) random.nextGaussian();
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };

  @Test
  void anErasureAndAPromotionIntoTheSameSegmentDoNotInterleave() throws Exception {
    var failed = new ArrayList<String>();
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      for (var i = 0; i < ITERATIONS; i++) {
        var left = runOnce(pool, i);
        if (!left.isEmpty()) {
          failed.add("iteration " + i + ": " + left);
        }
      }
    }
    System.out.println(
        "EraseVersusPromoteTest: "
            + failed.size()
            + " of "
            + ITERATIONS
            + " erasures interleaved with a promotion");
    assertThat(failed)
        .as("%d of %d erasures interleaved with a promotion", failed.size(), ITERATIONS)
        .isEmpty();
  }

  /** What is left of the segment once both have run; empty when the erasure removed it all. */
  private static String runOnce(ExecutorService pool, int iteration) throws Exception {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var session = JORDAN.withSession("s");
      var staged = WorkingMemory.create(session, memory.now());
      for (var k = 0; k < STAGED; k++) {
        staged =
            staged.stage(
                MemoryRecord.create(
                    "n-" + k,
                    session,
                    MemoryType.SEMANTIC,
                    "Distinct fact number " + k + " about the release.",
                    Map.of(),
                    memory.now()));
      }
      memory.sessions().save(staged);
      var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
      task.note("An open task's note about the release.");
      var start = new CountDownLatch(1);
      var promote =
          pool.submit(
              () -> {
                start.await();
                return memory.promote(SELF, session);
              });
      var erase =
          pool.submit(
              () -> {
                start.await();
                Thread.yield();
                return memory.erase(SELF, JORDAN, "erase-" + iteration);
              });
      start.countDown();
      promote.get(60, TimeUnit.SECONDS);
      erase.get(60, TimeUnit.SECONDS);
      var left = new ArrayList<String>();
      var records = memory.engine().records(JORDAN).size();
      if (records != 0) {
        left.add(records + " of " + STAGED + " promoted memories");
      }
      if (!memory.sessions().listSessions(JORDAN).isEmpty()) {
        left.add("sessions " + memory.sessions().listSessions(JORDAN));
      }
      if (memory.task(SELF, JORDAN, task.id()).isPresent()) {
        left.add("open task " + task.id());
      }
      return String.join(", ", left);
    }
  }
}
