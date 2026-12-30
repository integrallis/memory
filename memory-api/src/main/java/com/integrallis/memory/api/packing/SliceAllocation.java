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

import com.integrallis.memory.api.inference.Intent;
import java.util.Map;

/** Per-call allocation diagnostics. Counts contain only candidates the caller may read. */
public record SliceAllocation(
    String version,
    Intent intent,
    int totalBudgetTokens,
    int fixedTokens,
    Map<String, Slice> slices) {
  public SliceAllocation {
    slices = Map.copyOf(slices);
  }

  /**
   * Initial reservation is computed after fixed text and context framing. Binding means at least
   * one candidate exceeded that reservation; overflow may subsequently recover it. Selected tokens
   * count entry content after final fitting, while PackedContext counts all rendered framing too.
   */
  public record Slice(
      boolean enabled,
      int reservedTokens,
      int candidateCount,
      boolean binding,
      int selectedCount,
      int selectedTokens) {}
}
