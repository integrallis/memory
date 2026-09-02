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
package com.integrallis.memory.api.model;

import java.util.Map;

/**
 * What promotion did with a session's staged memories.
 *
 * <p>Counts follow the admission pipeline's decisions: a duplicate was not stored twice, a
 * contradiction invalidated its predecessor, a near-duplicate was admitted and reported.
 *
 * @param admitted staged memories written as new long-term memories
 * @param duplicates staged memories the store already held verbatim
 * @param contradictions staged memories that invalidated an existing memory
 * @param nearDuplicates staged memories admitted with a close neighbour reported
 * @param byTypeId how many landed under each memory type, counting all admitted forms
 */
public record PromotionResult(
    int admitted,
    int duplicates,
    int contradictions,
    int nearDuplicates,
    Map<String, Integer> byTypeId) {

  public PromotionResult {
    byTypeId = Map.copyOf(byTypeId);
  }

  public int total() {
    return admitted + duplicates + contradictions + nearDuplicates;
  }
}
