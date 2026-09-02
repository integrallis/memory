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
 * What admission decided about one candidate memory.
 *
 * <p>Decisions are data rather than side effects so that an observer — a metrics sink, an audit
 * log, or an external governance process — can see what happened and why without the pipeline
 * knowing any of them exist.
 */
public sealed interface AdmissionDecision {

  /** The candidate the decision is about. */
  MemoryRecord candidate();

  /** Nothing in the store objected; the candidate was written. */
  record Admitted(MemoryRecord candidate) implements AdmissionDecision {}

  /**
   * The segment already holds this exact content; the candidate was not written again.
   *
   * <p>Nothing raw is lost — the bytes already exist under {@code existingId}.
   */
  record ExactDuplicate(MemoryRecord candidate, String existingId) implements AdmissionDecision {}

  /**
   * The candidate contradicts an existing memory: same subject and predicate, different content.
   *
   * <p>Both survive. The candidate is written as the current belief; the existing memory is
   * invalidated by claim — readable as of the time it was believed, never deleted.
   */
  record Contradicts(MemoryRecord candidate, String invalidatedId) implements AdmissionDecision {}

  /**
   * The candidate closely resembles an existing memory but was admitted anyway.
   *
   * <p>Consolidation is a curation decision to be made later with more evidence; dropping the new
   * phrasing at admission would silently discard raw memory.
   */
  record NearDuplicate(MemoryRecord candidate, String existingId, double similarity)
      implements AdmissionDecision {}
}
