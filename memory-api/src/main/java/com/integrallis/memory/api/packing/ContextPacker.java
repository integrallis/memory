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
package com.integrallis.memory.api.packing;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.text.TokenEstimator;
import java.util.List;

/**
 * A strategy that chooses which recalled memories fit within a token budget. A packer does not
 * re-rank; it receives an already-ranked list and decides what subset survives, together with the
 * token-accounting outcome.
 *
 * <p>The contract guarantees determinism: calling pack twice with the same records and budget
 * produces the same subset, so the rule that truncated the injection is always reproducible.
 *
 * <p>Issue #73.
 */
public interface ContextPacker {

  /**
   * Packs the provided ranked memories into the given token budget.
   *
   * @param ranked memories ordered by relevance (most relevant first); must not be modified
   * @param estimator the token-counting heuristic
   * @param budgetTokens the inclusive ceiling; a result that exceeds it is a bug in the packer
   * @return the packed records and budget statistics
   */
  PackingResult pack(List<MemoryRecord> ranked, TokenEstimator estimator, int budgetTokens);
}
