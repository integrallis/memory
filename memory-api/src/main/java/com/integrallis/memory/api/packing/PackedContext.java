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
import java.util.List;
import java.util.Objects;

/**
 * Recalled context packed under a budget (#73): the text a model reads, and an account of how it
 * was made. Every ranked memory is either {@linkplain #included included} or {@linkplain #dropped
 * dropped}, so a truncation is always named rather than silent.
 *
 * @param text the context to inject; empty when nothing fit (or nothing was recalled)
 * @param strategy how the memories were packed
 * @param budgetTokens the ceiling; 0 means none was set. With an allocation this is the total text
 *     allowance, including the caller-owned fixed text; the rendered footer describes only the
 *     remaining recalled-context allowance.
 * @param tokensUsed the estimator's count of {@code text} as rendered, separators and footer
 *     included; never above a non-zero budget; 0 when nothing was injected
 * @param included the memories the context carries, best first, as stored (for {@link
 *     PackingStrategy#INDEX}, the memories whose index lines were packed)
 * @param dropped the ranked memories left out, in ranked order
 * @param allocation per-slice diagnostics, absent for the original single-budget policy
 */
public record PackedContext(
    String text,
    PackingStrategy strategy,
    int budgetTokens,
    int tokensUsed,
    List<MemoryRecord> included,
    List<MemoryRecord> dropped,
    java.util.Optional<SliceAllocation> allocation) {

  public PackedContext(
      String text,
      PackingStrategy strategy,
      int budgetTokens,
      int tokensUsed,
      List<MemoryRecord> included,
      List<MemoryRecord> dropped) {
    this(text, strategy, budgetTokens, tokensUsed, included, dropped, java.util.Optional.empty());
  }

  public PackedContext {
    Objects.requireNonNull(text, "text");
    Objects.requireNonNull(allocation, "allocation");
    Objects.requireNonNull(strategy, "strategy");
    included = List.copyOf(included);
    dropped = List.copyOf(dropped);
    if (budgetTokens < 0) {
      throw new IllegalArgumentException("budgetTokens must not be negative: " + budgetTokens);
    }
    if (tokensUsed < 0) {
      throw new IllegalArgumentException("tokensUsed must not be negative: " + tokensUsed);
    }
  }

  /** Whether any ranked memory was left out. */
  public boolean truncated() {
    return !dropped.isEmpty();
  }
}
