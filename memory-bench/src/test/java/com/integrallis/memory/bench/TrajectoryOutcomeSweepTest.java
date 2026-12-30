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

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class TrajectoryOutcomeSweepTest {
  private static TrajectoryOutcomeSweep.Task task(String id, int position, boolean resolved) {
    return new TrajectoryOutcomeSweep.Task(
        "python",
        "repo",
        id,
        position,
        "problem " + id,
        List.of("future-secret.py"),
        List.of("src/" + id + ".py"),
        resolved);
  }

  @Test
  void renderedMemoryNeverUsesGoldAndRetainsOnlyCompletePathsWithinBudget() {
    var task =
        new TrajectoryOutcomeSweep.Task(
            "python",
            "repo",
            "id",
            0,
            "x".repeat(1000),
            List.of("future-secret.py"),
            List.of("too-long".repeat(100) + ".py", "src/kept.py"),
            false);
    var bounded = TrajectoryOutcomeSweep.bound(task, String::length);
    assertTrue(bounded.memoryTokens() <= 512);
    assertTrue(bounded.queryTokens() <= 512);
    assertEquals(List.of("src/kept.py"), bounded.files());
    assertEquals(1, bounded.pathsDropped());
    assertFalse(bounded.memory().contains("future-secret"));
    assertFalse(bounded.memory().contains("resolved"));
    assertEquals(1000, bounded.originalProblemTokens());
  }

  @Test
  void priorSelectionExcludesCurrentFutureOtherRepositoriesAndPopulations() {
    var query = TrajectoryOutcomeSweep.bound(task("q", 5, true), String::length);
    var tasks = new ArrayList<TrajectoryOutcomeSweep.Bounded>();
    tasks.add(TrajectoryOutcomeSweep.bound(task("before", 4, false), String::length));
    tasks.add(query);
    tasks.add(TrajectoryOutcomeSweep.bound(task("after", 6, true), String::length));
    tasks.add(
        TrajectoryOutcomeSweep.bound(
            new TrajectoryOutcomeSweep.Task(
                "java", "repo", "foreign", 0, "text", List.of("x.java"), List.of(), false),
            String::length));
    tasks.add(
        TrajectoryOutcomeSweep.bound(
            new TrajectoryOutcomeSweep.Task(
                "python", "other", "other", 0, "text", List.of("x.py"), List.of(), false),
            String::length));
    assertEquals(
        List.of("before"),
        TrajectoryOutcomeSweep.prior(tasks, query).stream().map(b -> b.source().id()).toList());
  }

  @Test
  void statusFilterRunsBeforeTopFiveAndMatchesResolvedOnlyAdmission() {
    var previous = new ArrayList<TrajectoryOutcomeSweep.Bounded>();
    var vectors = new TreeMap<String, float[]>();
    for (int i = 0; i < 12; i++) {
      var row = TrajectoryOutcomeSweep.bound(task("m" + i, i, i >= 6), String::length);
      previous.add(row);
      vectors.put(
          EmbeddingCache.digest(row.memory()), i < 6 ? new float[] {1, 0} : new float[] {.8f, .6f});
    }
    var query = TrajectoryOutcomeSweep.bound(task("q", 12, true), String::length);
    vectors.put(EmbeddingCache.digest(query.query()), new float[] {1, 0});
    var all = TrajectoryOutcomeSweep.recall(previous, query, vectors, 2, "A", 1);
    var only = TrajectoryOutcomeSweep.recall(previous, query, vectors, 2, "S", 1);
    var filtered = TrajectoryOutcomeSweep.recall(previous, query, vectors, 2, "F", 1);
    assertEquals(5, all.size());
    assertTrue(all.stream().noneMatch(b -> b.source().resolved()));
    assertEquals(5, filtered.size());
    assertTrue(filtered.stream().allMatch(b -> b.source().resolved()));
    assertEquals(only, filtered);
    assertEquals(all, TrajectoryOutcomeSweep.recall(previous, query, vectors, 2, "L", 1));
  }

  @Test
  void emptyFailedMemoriesStayEligibleAndResolvedShortageDoesNotBackfill() {
    var raw =
        new TrajectoryOutcomeSweep.Task(
            "python", "repo", "f", 0, "attempt", List.of("gold.py"), List.of(), false);
    var failure = TrajectoryOutcomeSweep.bound(raw, String::length);
    var q = TrajectoryOutcomeSweep.bound(task("q", 1, true), String::length);
    var vectors =
        Map.of(
            EmbeddingCache.digest(failure.memory()),
            new float[] {1, 0},
            EmbeddingCache.digest(q.query()),
            new float[] {1, 0});
    assertEquals(
        List.of(failure), TrajectoryOutcomeSweep.recall(List.of(failure), q, vectors, 2, "A", 1));
    assertTrue(TrajectoryOutcomeSweep.recall(List.of(failure), q, vectors, 2, "S", 1).isEmpty());
    assertEquals(0.0, TrajectoryOutcomeSweep.precision(List.of(failure), Set.of("gold.py")));
  }

  @Test
  void filePrecisionUsesDeduplicatedUnionAndNoUnrenderedGold() {
    var a =
        TrajectoryOutcomeSweep.bound(
            new TrajectoryOutcomeSweep.Task(
                "p",
                "r",
                "a",
                0,
                "text",
                List.of("ignored.py"),
                List.of("hit.py", "miss.py"),
                false),
            String::length);
    assertEquals(.5, TrajectoryOutcomeSweep.precision(List.of(a, a), Set.of("hit.py")));
    assertEquals(0.0, TrajectoryOutcomeSweep.precision(List.of(), Set.of("hit.py")));
  }
}
