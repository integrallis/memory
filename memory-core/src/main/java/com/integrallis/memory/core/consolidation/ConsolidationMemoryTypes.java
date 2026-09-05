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
package com.integrallis.memory.core.consolidation;

import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.MemoryTypeProvider;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.api.types.TtlPolicy;
import java.util.List;

/**
 * Registers the derived-memory types: the consolidation tier's summaries, and claim trunks.
 * Summaries are timeless and never lifecycle-forgotten: a stale summary retires by supersession
 * when a fresher revision derives, which keeps the tier's history time-travelable instead of
 * decayed away.
 */
public final class ConsolidationMemoryTypes implements MemoryTypeProvider {

  @Override
  public List<MemoryTypeSpec> specs() {
    var timeless = TtlPolicy.none();
    var keep = ForgettingPolicy.never();
    return List.of(
        MemoryTypeSpec.of(Consolidation.SECTION_TYPE, "Section summary", timeless, keep),
        MemoryTypeSpec.of(Consolidation.ARC_TYPE, "Arc summary", timeless, keep),
        MemoryTypeSpec.of(Consolidation.GLOBAL_TYPE, "Global summary", timeless, keep),
        // A trunk is derived like a summary and retires like one, by supersession when its claims
        // change — never by decay, or the compacted history would rot while its sources stayed.
        MemoryTypeSpec.of(
            com.integrallis.memory.core.graph.ClaimTrunk.TRUNK_TYPE,
            "Claim trunk",
            timeless,
            keep));
  }
}
