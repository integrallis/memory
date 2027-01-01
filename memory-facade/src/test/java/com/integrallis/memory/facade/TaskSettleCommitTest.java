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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * #305, and the session half of #292's item 5: a task's settle commits exactly the staged notes it
 * read. A writer staging into the task's session while it settles, through the session tier rather
 * than the task handle (the handle's own notes already wait on the facade's task lock), either
 * lands before the commit and is settled with the task, or finds the session gone and is refused.
 * Before the commit was one step, a note staged between the promotion and the session's removal was
 * counted by neither and discarded as a clear of a task that had succeeded.
 */
class TaskSettleCommitTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final int ITERATIONS = Integer.getInteger("race.iterations", 100);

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
  void aSettleCommitsExactlyTheNotesItReadAndRefusesTheRest() throws Exception {
    var failed = new ArrayList<String>();
    try (var pool = Executors.newFixedThreadPool(2)) {
      for (var i = 0; i < ITERATIONS; i++) {
        var problem = runOnce(pool);
        if (problem != null) {
          failed.add("iteration " + i + ": " + problem);
        }
      }
    }
    System.out.println(
        "TaskSettleCommitTest: " + failed.size() + " of " + ITERATIONS + " settles miscounted");
    assertThat(failed).as("%d of %d settles miscounted", failed.size(), ITERATIONS).isEmpty();
  }

  private static String runOnce(java.util.concurrent.ExecutorService pool) throws Exception {
    var lines = Collections.synchronizedList(new ArrayList<AdmissionJournal.Entry>());
    var memory = Memory.builder().embedder(EMBEDDER).build();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    try {
      var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
      for (var k = 0; k < 5; k++) {
        task.note("Handle note " + k + ".");
      }
      var accepted = ConcurrentHashMap.<String>newKeySet();
      var start = new CountDownLatch(1);
      var writer =
          pool.submit(
              () -> {
                start.await();
                for (var k = 0; k < 200; k++) {
                  var id = "raw-" + k;
                  try {
                    memory
                        .sessions()
                        .stage(
                            task.scope(),
                            MemoryRecord.create(
                                id,
                                task.scope(),
                                MemoryType.SEMANTIC,
                                "Raw note " + k + ".",
                                Map.of(),
                                memory.now()),
                            memory.now(),
                            java.util.Map.of());
                    accepted.add(id);
                  } catch (IllegalStateException settled) {
                    return null;
                  }
                }
                return null;
              });
      var settler =
          pool.submit(
              () -> {
                start.await();
                Thread.yield();
                task.succeed(TaskEvidence.by(WriteAuthority.VERIFIER));
                task.close();
                return null;
              });
      start.countDown();
      settler.get(60, TimeUnit.SECONDS);
      writer.get(60, TimeUnit.SECONDS);

      var result = task.result().orElseThrow();
      var cleared =
          lines.stream()
              .filter(line -> line.outcome() == Outcome.RETIRED)
              .map(AdmissionJournal.Entry::recordId)
              .filter(accepted::contains)
              .toList();
      List<String> problems = new ArrayList<>();
      if (result.staged() != 5 + accepted.size()) {
        problems.add(
            "settled "
                + result.staged()
                + " staged, but 5 handle notes and "
                + accepted.size()
                + " raw notes were accepted");
      }
      if (!cleared.isEmpty()) {
        problems.add(cleared.size() + " accepted notes discarded by the succeeded task");
      }
      if (memory.sessions().get(task.scope(), memory.now()).isPresent()) {
        problems.add("the task's session outlived its settle");
      }
      return problems.isEmpty() ? null : String.join("; ", problems);
    } finally {
      memory.close();
    }
  }
}
