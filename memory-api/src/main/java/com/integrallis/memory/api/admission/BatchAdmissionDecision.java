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
package com.integrallis.memory.api.admission;

import com.integrallis.memory.api.model.MemoryRecord;
import java.util.List;
import java.util.Objects;

/**
 * What a batched admission pass decided about one candidate (#72).
 *
 * <p>Every decision names the verb, the candidate it applies to, and any supporting data: the ids
 * of records updated or merged, and the merged result when applicable.
 */
public record BatchAdmissionDecision(
    ConsolidationVerb verb,
    MemoryRecord candidate,
    List<String> targetIds,
    MemoryRecord mergedResult) {

  public BatchAdmissionDecision {
    Objects.requireNonNull(verb, "verb");
    Objects.requireNonNull(candidate, "candidate");
    targetIds = List.copyOf(Objects.requireNonNull(targetIds, "targetIds"));
    // mergedResult may be null when verb is not MERGE
    if (verb != ConsolidationVerb.MERGE && mergedResult != null) {
      throw new IllegalArgumentException(
          "mergedResult must be null when verb is " + verb + "; use the builder");
    }
  }

  /** Store the candidate as a new memory. */
  public static BatchAdmissionDecision store(MemoryRecord candidate) {
    return new BatchAdmissionDecision(ConsolidationVerb.STORE, candidate, List.of(), null);
  }

  /** Skip the candidate. */
  public static BatchAdmissionDecision skip(MemoryRecord candidate) {
    return new BatchAdmissionDecision(ConsolidationVerb.SKIP, candidate, List.of(), null);
  }

  /** Update an existing memory with this candidate. */
  public static BatchAdmissionDecision update(MemoryRecord candidate, String targetId) {
    return new BatchAdmissionDecision(ConsolidationVerb.UPDATE, candidate, List.of(targetId), null);
  }

  /** Merge this candidate with others into a single new memory. */
  public static BatchAdmissionDecision merge(
      MemoryRecord candidate, List<String> targetIds, MemoryRecord mergedResult) {
    return new BatchAdmissionDecision(
        ConsolidationVerb.MERGE, candidate, targetIds, Objects.requireNonNull(mergedResult));
  }
}
