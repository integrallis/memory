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

import java.util.List;

/** Exact rendered context and an observable representation choice for each included record. */
public record TieredContext(
    String text, int budgetTokens, int tokensUsed, List<Entry> entries, List<String> dropped) {
  public TieredContext {
    entries = List.copyOf(entries);
    dropped = List.copyOf(dropped);
  }

  public record Entry(String id, String tier, boolean required) {}
}
