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
package com.integrallis.memory.core.packing;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.packing.ContextPacker;
import com.integrallis.memory.api.packing.PackingResult;
import com.integrallis.memory.api.text.TokenEstimator;
import java.util.ArrayList;
import java.util.List;

/**
 * A greedy packer: walk the already-ranked memories in order and keep each one that still leaves
 * room. This is "top-k fill" measured in tokens rather than items — the baseline packer the
 * budgeted variants are measured against.
 *
 * <p>The rule is declared and deterministic: items are kept in relevance order until the first one
 * that does not fit; no item beyond that point is ever considered, so truncation is by dropping the
 * tail, never by squeezing from the middle.
 *
 * <p>Issue #73.
 */
public final class GreedyContextPacker implements ContextPacker {

  @Override
  public PackingResult pack(List<MemoryRecord> ranked, TokenEstimator estimator, int budgetTokens) {
    var kept = new ArrayList<MemoryRecord>();
    int spent = 0;
    for (var memory : ranked) {
      var cost = estimator.estimateTokens(memory.content());
      if (cost > budgetTokens) {
        continue;
      }
      if (spent + cost > budgetTokens) {
        break;
      }
      kept.add(memory);
      spent += cost;
    }
    return new PackingResult(kept, spent, budgetTokens, spent == budgetTokens);
  }
}
