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

/**
 * A typed decision gate at admission (#69). Instead of matching on (subject, predicate) keys alone,
 * a decision model classifies the relationship between a candidate and existing records into one of
 * three types, each with a confidence score.
 *
 * <p>The gate is <b>optional</b>. When absent, the store falls back to exact-hash dedup followed by
 * (subject, predicate) contradiction detection. When present, it is called after exact dedup and
 * before the legacy (s,p) path, and if its confidence is above the configured threshold it replaces
 * the legacy path entirely. If confidence is below threshold, the legacy path still runs as a
 * fallback.
 */
public interface TypedDecisionGate {

  /** The possible relationships a candidate can have to an incumbent. */
  enum Decision {
    DUPLICATE,
    CONTRADICTS,
    NEW
  }

  /**
   * Classifies the relationship between {@code candidate} and {@code incumbent}.
   *
   * @param candidate the incoming memory
   * @param incumbent the existing memory with the same subject and predicate (or near-neighbour)
   * @return the decision and its confidence in {@code [0, 1]}
   */
  Result classify(MemoryRecord candidate, MemoryRecord incumbent);

  /** The outcome of classification. Confidence must be in {@code [0, 1]}. */
  record Result(Decision decision, double confidence) {
    public Result {
      if (decision == null) {
        throw new IllegalArgumentException("decision must not be null");
      }
      if (!(confidence >= 0.0 && confidence <= 1.0)) {
        throw new IllegalArgumentException("confidence must be in [0, 1]: " + confidence);
      }
    }
  }
}
