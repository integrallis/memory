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
package com.integrallis.memory.server.api.dto;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.packing.PackedContext;
import java.util.List;

/**
 * Recalled context packed under the server's budget (#73), the answer of {@code POST
 * /api/v1/memories/context}.
 *
 * @param text the context to put in front of a model; empty when nothing fit
 * @param strategy {@code greedy} (whole memories) or {@code index} (one line per memory: {@code
 *     [id] (type) first line}; each opens through {@code GET /api/v1/memories/{type}/{id}})
 * @param budgetTokens the ceiling, {@code memory.server.context.budget-tokens}; 0 means none
 * @param tokensUsed what the context costs at four characters per token (header and entries)
 * @param truncated whether any recalled memory was left out
 * @param included the ids the context carries, best first
 * @param dropped the ids recalled but left out, in ranked order
 */
public record ContextResponse(
    String text,
    String strategy,
    int budgetTokens,
    int tokensUsed,
    boolean truncated,
    List<String> included,
    List<String> dropped,
    com.integrallis.memory.api.packing.SliceAllocation allocation) {

  /** The response for one packed context. */
  public static ContextResponse of(PackedContext packed) {
    return new ContextResponse(
        packed.text(),
        packed.strategy().configName(),
        packed.budgetTokens(),
        packed.tokensUsed(),
        packed.truncated(),
        packed.included().stream().map(MemoryRecord::id).toList(),
        packed.dropped().stream().map(MemoryRecord::id).toList(),
        packed.allocation().orElse(null));
  }
}
