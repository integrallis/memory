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

/**
 * What to do with one candidate in a batched admission pass (#72).
 *
 * <p>A single model call evaluates n candidates against the existing store and returns one verb per
 * candidate: store it, skip it, update it, or merge it with others. Multi-target merges and
 * retyping are supported by the {@link #MERGE} verb.
 *
 * <p>The default heuristic implementation is deterministic and rules-based; a learned
 * implementation may override the decision per candidate.
 */
public enum ConsolidationVerb {
  /** Store the candidate as a new memory. */
  STORE,

  /** Skip the candidate — it adds nothing the store does not already hold. */
  SKIP,

  /** Update an existing memory with this candidate's content. */
  UPDATE,

  /** Merge this candidate with one or more other candidates into a single new memory. */
  MERGE
}
