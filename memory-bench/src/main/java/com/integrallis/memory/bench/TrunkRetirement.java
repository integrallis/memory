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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.graph.ClaimTrunk;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The trunk retirement the E127/E128 sweeps measure as their {@code retire} arm: every current
 * trunk citing a removed claim is closed under {@code SOURCE_RETIRED}, nothing is deleted. It was
 * {@code ClaimTrunk.retireCiting} in memory-core when those sweeps ran; the product no longer
 * retires without re-deriving (#267, review of #645), so the arm keeps the same steps here: the
 * source-to-derived index, the same claim, the same provenance text.
 */
final class TrunkRetirement {

  private TrunkRetirement() {}

  /** Retires every current trunk citing one of {@code removedIds}; returns the ids, in order. */
  static List<String> retireCiting(
      MemoryStore store,
      MemoryScope scope,
      Collection<String> removedIds,
      Instant at,
      String writerId) {
    var retired = new LinkedHashSet<String>();
    for (var source : removedIds) {
      for (var derived : store.currentDerivedOf(scope, source)) {
        if (!ClaimTrunk.TRUNK_TYPE.equals(derived.typeId()) || retired.contains(derived.id())) {
          continue;
        }
        var from = derived.validity().validFrom();
        var claim =
            InvalidationClaim.of(
                    at.isBefore(from) ? from : at, InvalidationReason.SOURCE_RETIRED, writerId, at)
                .withProvenance("compacted claim " + source + " was removed");
        if (store.invalidate(derived.scope(), derived.id(), claim)) {
          retired.add(derived.id());
        }
      }
    }
    return List.copyOf(retired);
  }
}
