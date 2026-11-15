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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * #295 X1: retrieval-only arms on a synthetic SWE-bench fixture, verifying admission gating and
 * precision@k measurement logic before any real data is fetched.
 */
class SweFailureGateSweepTest {

  private static final String AGENT = "swe-test";
  private static final MemoryScope SCOPE = MemoryScope.of("test", AGENT);

  private SweFailureGateSweep.Task task(
      String id, String problem, boolean resolved, List<String> patchFiles) {
    return new SweFailureGateSweep.Task(id, "test/repo", problem, resolved, patchFiles);
  }

  @Test
  void allStoredAdmitsEveryTask() {
    var t = task("t1", "Fix login bug.", false, List.of("auth.py"));
    assertThat(SweFailureGateSweep.Arm.ALL_STORED.admits(t)).isTrue();
  }

  @Test
  void resolvedOnlyAdmitsResolvedTasks() {
    var resolved = task("t1", "Fix login bug.", true, List.of("auth.py"));
    var unresolved = task("t2", "Fix race.", false, List.of("cache.py"));
    assertThat(SweFailureGateSweep.Arm.RESOLVED_ONLY.admits(resolved)).isTrue();
    assertThat(SweFailureGateSweep.Arm.RESOLVED_ONLY.admits(unresolved)).isFalse();
  }

  @Test
  void labeledArmRendersStatusInText() {
    var t = task("t1", "Fix login bug.", false, List.of("auth.py"));
    var record = SweFailureGateSweep.Arm.LABELED.toRecord(t, SCOPE, AGENT);
    assertThat(record.content()).contains("Status: UNRESOLVED");
  }

  @Test
  void labeledArmShowsResolvedForPassingTask() {
    var t = task("t1", "Fix login bug.", true, List.of("auth.py"));
    var record = SweFailureGateSweep.Arm.LABELED.toRecord(t, SCOPE, AGENT);
    assertThat(record.content()).contains("Status: RESOLVED");
  }

  @Test
  void plainArmDoesNotIncludeStatus() {
    var t = task("t1", "Fix login bug.", false, List.of("auth.py"));
    var record = SweFailureGateSweep.Arm.ALL_STORED.toRecord(t, SCOPE, AGENT);
    assertThat(record.content()).doesNotContain("Status:");
  }

  @Test
  void precisionAtKTreatsAnyGoldFileAsCorrect() {
    var r1 = record("auth.py session.py");
    var r2 = record("cache.py");
    var r3 = record("utils.py");
    var gold = List.of("auth.py", "session.py", "cache.py");
    var precision = SweFailureGateSweep.precisionAt(List.of(r1, r2, r3), gold, 3);
    // r1 has auth.py and session.py → correct
    // r2 has cache.py → correct
    // r3 has none → incorrect
    assertThat(precision).isEqualTo(2.0 / 3.0);
  }

  @Test
  void precisionAtKWithNoGoldReturnsZero() {
    var r1 = record("auth.py");
    assertThat(SweFailureGateSweep.precisionAt(List.of(r1), List.of(), 1)).isEqualTo(0.0);
  }

  @Test
  void precisionAtKWithNoRecalledReturnsZero() {
    assertThat(SweFailureGateSweep.precisionAt(List.of(), List.of("auth.py"), 1)).isEqualTo(0.0);
  }

  @Test
  void recallFilterDropsUnresolvedMemories() {
    var resolved = record("Task t1 resolved. Patch files: auth.py. Status: RESOLVED.");
    var unresolved = record("Task t2 failed. Patch files: cache.py. Status: UNRESOLVED.");
    var both = List.of(resolved, unresolved);
    var filtered = SweFailureGateSweep.Arm.RECALL_FILTER.apply(both);
    assertThat(filtered).hasSize(1);
    assertThat(filtered.get(0).content()).contains("RESOLVED");
  }

  @Test
  void recallFilterKeepsAllResolved() {
    var r1 = record("Task t1. Status: RESOLVED.");
    var r2 = record("Task t2. Status: RESOLVED.");
    assertThat(SweFailureGateSweep.Arm.RECALL_FILTER.apply(List.of(r1, r2))).hasSize(2);
  }

  private MemoryRecord record(String content) {
    return MemoryRecord.create(
        "id", SCOPE, "episodic", content, java.util.Map.of(), java.time.Instant.now());
  }
}
