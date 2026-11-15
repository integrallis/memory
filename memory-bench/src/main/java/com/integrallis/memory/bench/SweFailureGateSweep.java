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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * #295 X1: retrieval-only SWE-bench arms. Each arm admits task memories differently; precision@k
 * against gold patch files measures whether failed-task memories mislead retrieval.
 *
 * <p>Stub for the experiment harness. A full run loads published SWE-bench per-instance results,
 * admits them through each arm, and computes precision@k with bootstrap confidence intervals.
 */
public final class SweFailureGateSweep {

  private SweFailureGateSweep() {}

  /** One SWE-bench task with its gold patch files and outcome. */
  public record Task(
      String instanceId,
      String repo,
      String problemStatement,
      boolean resolved,
      List<String> patchFiles) {}

  /** How a task is admitted, or filtered at recall. */
  public enum Arm {
    /** Admit every task memory. */
    ALL_STORED,

    /** Admit only resolved tasks. */
    RESOLVED_ONLY,

    /** Admit all, but render resolved/unresolved label in the stored text. */
    LABELED,

    /** Admit all, then filter out unresolved at recall time (post-hoc exclusion). */
    RECALL_FILTER;

    /** Whether this arm admits a task at write time. */
    public boolean admits(Task task) {
      return switch (this) {
        case ALL_STORED, LABELED, RECALL_FILTER -> true;
        case RESOLVED_ONLY -> task.resolved;
      };
    }

    public MemoryRecord toRecord(Task task, MemoryScope scope, String writer) {
      var text =
          switch (this) {
            case LABELED ->
                String.format(
                    "[%s] Task %s (%s): %s. Patch files: %s. Status: %s.",
                    task.instanceId,
                    task.instanceId,
                    task.repo,
                    task.problemStatement,
                    String.join(", ", task.patchFiles),
                    task.resolved ? "RESOLVED" : "UNRESOLVED");
            default ->
                String.format(
                    "[%s] Task %s (%s): %s. Patch files: %s.",
                    task.instanceId,
                    task.instanceId,
                    task.repo,
                    task.problemStatement,
                    String.join(", ", task.patchFiles));
          };
      return MemoryRecord.create(task.instanceId, scope, "episodic", text, Map.of(), Instant.now());
    }

    /**
     * Post-recall filter: drop memories whose text marks them UNRESOLVED. RECALL_FILTER uses this.
     */
    public static List<MemoryRecord> apply(List<MemoryRecord> recalled) {
      return recalled.stream().filter(r -> !r.content().contains("Status: UNRESOLVED")).toList();
    }
  }

  /**
   * Precision@k of recalled file paths against a gold file list.
   *
   * <p>A recalled memory is "correct" if any of its mentioned patch files appears in the gold set.
   * Adapted from PoisoningSweep's coverage metric: intersection over union at the file level.
   *
   * @param recalled memories in rank order
   * @param goldFiles the gold patch files for the query task
   * @param k top-k cutoff
   * @return precision in [0,1]
   */
  public static double precisionAt(List<MemoryRecord> recalled, List<String> goldFiles, int k) {
    var limited = recalled.subList(0, Math.min(k, recalled.size()));
    if (limited.isEmpty() || goldFiles.isEmpty()) {
      return 0.0;
    }
    int hits = 0;
    for (var record : limited) {
      var text = record.content();
      for (var file : goldFiles) {
        if (text.contains(file)) {
          hits++;
          break;
        }
      }
    }
    return (double) hits / limited.size();
  }
}
