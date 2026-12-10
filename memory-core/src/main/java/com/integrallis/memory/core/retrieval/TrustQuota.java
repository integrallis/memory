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
 * Trust#UNTRUSTED}). The result is filled one place at a time, in order: place {@code n} (counting
 * from 1) takes the first remaining candidate that is trusted, or untrusted while the result then
 * holds at most {@code floor(quota * n)} untrusted records; a place no candidate may take stays
 * empty. So the {@code k} returned hold at most {@code floor(quota * k)} untrusted; with too few
 * trusted records a prefix can exceed the per-place bound, since an empty place shifts the later
 * records forward. A slot an untrusted record cannot take goes to the next trusted candidate (from
 * below the {@code slots} first places when it has to: the backfill), and the result for fewer
 * slots is a prefix of the result for more, which is what lets pages of one search partition its
 * results (review of #691). With no untrusted candidate the result is the first {@code slots}
 * candidates.
 *
 * <p>A quota of {@code 1.0} disables the filter. A quota of {@code 0.0} blocks all untrusted
 * content.
 */
public final class TrustQuota {

  private TrustQuota() {}

  /**
   * Applies the trust quota to a ranked candidate list.
   *
   * @param candidates the ranked candidates (best first): the places a recall would return, then
   *     the pool below them that a refused place is refilled from
   * @param slots how many places the result has at most
   * @param quota the maximum fraction of untrusted items allowed, in {@code [0, 1]}
   * @return the filtered list, at most {@code slots} long, holding at most {@code floor(quota *
   *     slots)} untrusted records; with too few trusted records a prefix can exceed the per-place
   *     bound
   */
  public static List<MemoryRecord> apply(List<MemoryRecord> candidates, int slots, double quota) {
    if (quota >= 1.0) {
      return candidates.size() <= slots
          ? List.copyOf(candidates)
          : List.copyOf(candidates.subList(0, slots));
    }
    var remaining = new java.util.LinkedList<>(candidates);
    var result = new ArrayList<MemoryRecord>(Math.min(slots, candidates.size()));
    var untrusted = 0;
    for (var place = 1; place <= slots && !remaining.isEmpty(); place++) {
      var allowed = (int) Math.floor(quota * place);
      var it = remaining.iterator();
      while (it.hasNext()) {
        var record = it.next();
        var isUntrusted = isUntrusted(record);
        if (!isUntrusted || untrusted < allowed) {
          it.remove();
          result.add(record);
          if (isUntrusted) {
            untrusted++;
          }
          break;
        }
      }
      // A place no candidate may take stays empty; a later place may admit an untrusted record.
    }
    return List.copyOf(result);
  }

  /** Whether a record is classified as untrusted. */
  private static boolean isUntrusted(MemoryRecord record) {
    return Trust.of(record.metadata()) == Trust.UNTRUSTED;
  }
}
