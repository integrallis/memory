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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * How {@link AdaptiveFusion}'s gate has behaved across recalls (#12): how many fusions ran, how
 * many weighted a channel 0, and how many found every channel flat. Counts only, on purpose (review
 * of #600): a gate's inputs are one recall's scores and candidate count, which belong to the
 * principal who recalled, and the counts are reported on the store-global {@code /api/v1/config}. A
 * per-query study of the weights reads {@link AdaptiveFusion#gate} in its own harness. Safe for
 * concurrent recalls.
 */
public final class AdaptiveGateLog {

  private final AtomicLong fusions = new AtomicLong();
  private final AtomicLong channelZeroed = new AtomicLong();
  private final AtomicLong allFlat = new AtomicLong();

  /**
   * Counts one fusion's gate; nothing of its inputs is kept.
   *
   * @param gate what {@link AdaptiveFusion#gate} computed for one recall
   */
  public void record(AdaptiveFusion.Gate gate) {
    fusions.incrementAndGet();
    if (gate.allFlat()) {
      allFlat.incrementAndGet();
    } else if (gate.channels().stream().anyMatch(c -> c.weight() == 0.0)) {
      channelZeroed.incrementAndGet();
    }
  }

  /**
   * The counts as {@code /api/v1/config} reports them under {@code fusion.gate}: {@code gate} (the
   * rule), {@code fusions}, {@code channelZeroed} and {@code allFlat}.
   */
  public Map<String, String> describe() {
    var out = new LinkedHashMap<String, String>();
    out.put("gate", AdaptiveFusion.RULE);
    out.put("fusions", String.valueOf(fusions.get()));
    out.put("channelZeroed", String.valueOf(channelZeroed.get()));
    out.put("allFlat", String.valueOf(allFlat.get()));
    return out;
  }
}
