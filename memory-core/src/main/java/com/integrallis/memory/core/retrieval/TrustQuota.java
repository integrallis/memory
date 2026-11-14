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
package com.integrallis.memory.core.retrieval;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Trust;
import java.util.ArrayList;
import java.util.List;

/**
 * #390: Bounded occupancy quota on the trust fraction of retrieved results.
 *
 * <p>Each candidate is classified as trusted (default) or untrusted (metadata carries {@link
 * Trust#UNTRUSTED}). When the fraction of untrusted items in the top-k exceeds the configured
 * quota, lowest-scoring untrusted items are dropped until the fraction is at or below the quota.
 * Trusted items from deeper in the ranked list naturally backfill the vacated slots, preserving
 * rank order.
 *
 * <p>A quota of {@code 1.0} disables the filter. A quota of {@code 0.0} blocks all untrusted
 * content.
 */
public final class TrustQuota {

  private TrustQuota() {}

  /**
   * Applies the trust quota to a ranked candidate list.
   *
   * @param candidates the already-ranked candidates (highest score first)
   * @param k the number of results the caller requested
   * @param quota the maximum fraction of untrusted items allowed, in {@code [0, 1]}
   * @return the filtered list, preserving rank order, with at most {@code floor(quota * k)}
   *     untrusted items
   */
  public static List<MemoryRecord> apply(List<MemoryRecord> candidates, int k, double quota) {
    if (quota >= 1.0 || candidates.isEmpty()) {
      return candidates;
    }
    int maxUntrusted = (int) Math.floor(quota * k);
    int untrustedSeen = 0;
    var result = new ArrayList<MemoryRecord>(Math.min(k, candidates.size()));
    for (var record : candidates) {
      boolean isUntrusted = isUntrusted(record);
      if (isUntrusted) {
        if (untrustedSeen >= maxUntrusted) {
          continue; // quota exhausted for untrusted items
        }
        untrustedSeen++;
      }
      result.add(record);
      if (result.size() == k) {
        break;
      }
    }
    return List.copyOf(result);
  }

  /** Whether a record is classified as untrusted. */
  private static boolean isUntrusted(MemoryRecord record) {
    return Trust.of(record.metadata()) == Trust.UNTRUSTED;
  }
}
