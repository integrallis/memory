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
 * contradiction invalidated its predecessor, a near-duplicate was admitted and reported. Every
 * staged memory lands in exactly one of {@code admitted}, {@code duplicates}, {@code
 * contradictions}, {@code nearDuplicates}, {@code refused} and {@code leftStanding}.
 *
 * @param admitted staged memories written as new long-term memories
 * @param duplicates staged memories the store already held verbatim
 * @param contradictions staged memories that invalidated an existing memory
 * @param nearDuplicates staged memories admitted with a close neighbour reported
 * @param refused staged memories the scope's write policy refused for their authority (#292); not
 *     written
 * @param leftStanding staged memories written beside an incumbent they contradict but were not
 *     trusted, or not authorised, to retire (#292); the incumbent keeps its validity
 * @param queuedForReview of {@code leftStanding}, those the store queued as review items (#84,
 *     #292); zero when the review queue is off
 * @param byTypeId how many landed under each memory type, counting all written forms
 * @param keptStaged ids of staged memories the admission quota refused (#56, #456 review): counted
 *     in {@code refused} and kept staged for a later promotion, since a quota refusal is retryable
 */
public record PromotionResult(
    int admitted,
    int duplicates,
    int contradictions,
    int nearDuplicates,
    int refused,
    int leftStanding,
    int queuedForReview,
    Map<String, Integer> byTypeId,
    java.util.List<String> keptStaged) {

  public PromotionResult {
    byTypeId = Map.copyOf(byTypeId);
    keptStaged = java.util.List.copyOf(keptStaged);
  }

  /** As the canonical constructor, with nothing kept staged. */
  public PromotionResult(
      int admitted,
      int duplicates,
      int contradictions,
      int nearDuplicates,
      int refused,
      int leftStanding,
      int queuedForReview,
      Map<String, Integer> byTypeId) {
    this(
        admitted,
        duplicates,
        contradictions,
        nearDuplicates,
        refused,
        leftStanding,
        queuedForReview,
        byTypeId,
        java.util.List.of());
  }

  /** The counts promotion reported before #292, with nothing refused, left standing or queued. */
  public PromotionResult(
      int admitted,
      int duplicates,
      int contradictions,
      int nearDuplicates,
      Map<String, Integer> byTypeId) {
    this(admitted, duplicates, contradictions, nearDuplicates, 0, 0, 0, byTypeId);
  }

  /**
   * Admitted, duplicates, contradictions and near-duplicates, as before #292; refused and
   * left-standing memories are not in it.
   */
  public int total() {
    return admitted + duplicates + contradictions + nearDuplicates;
  }

  /** How many staged memories were written to long-term memory, in any form (#292). */
  public int written() {
    return admitted + contradictions + nearDuplicates + leftStanding;
  }
}
