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
package com.integrallis.memory.core.projection;

/**
 * How {@link Projection} limits the MEMORY.md index for large scopes (#135).
 *
 * @param maxMemories at most this many entries in MEMORY.md; zero means unlimited
 * @param selector which records to keep when capping applies
 */
public record ProjectionPolicy(int maxMemories, Selector selector) {

  public ProjectionPolicy {
    if (maxMemories < 0) {
      throw new IllegalArgumentException("maxMemories must not be negative: " + maxMemories);
    }
    if (selector == null) {
      throw new IllegalArgumentException("selector must not be null");
    }
  }

  /** No cap: every current record appears in MEMORY.md. */
  public static ProjectionPolicy unlimited() {
    return new ProjectionPolicy(0, Selector.BY_ID);
  }

  /** Cap at N* with the safest known rule (by recency). */
  public static ProjectionPolicy capped(int maxMemories) {
    return new ProjectionPolicy(maxMemories, Selector.MOST_RECENT);
  }

  public boolean isUnlimited() {
    return maxMemories == 0;
  }

  public boolean isCapped() {
    return maxMemories > 0;
  }

  /** Which records survive when the index is capped. */
  public enum Selector {
    /** TreeMap insertion order (current default): stable and deterministic. */
    BY_ID,
    /** Most recently recorded first (by validFrom, descending). */
    MOST_RECENT
  }
}
