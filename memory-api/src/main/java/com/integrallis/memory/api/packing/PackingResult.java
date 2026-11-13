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

/**
 * The outcome of a {@link ContextPacker}: which records survived, how many tokens they consume, and
 * the total budget. A packer that fills the whole budget answers with {@code exact = true}.
 */
public record PackingResult(
    List<MemoryRecord> records, int tokensUsed, int budgetTokens, boolean exact) {

  public PackingResult {
    records = List.copyOf(records);
    if (tokensUsed < 0) {
      throw new IllegalArgumentException("tokensUsed must not be negative: " + tokensUsed);
    }
    if (budgetTokens < 1) {
      throw new IllegalArgumentException("budgetTokens must be positive: " + budgetTokens);
    }
  }
}
