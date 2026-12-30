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
 * <p>A capped index lists at most {@code maxMemories} entries, and fewer when that many would take
 * MEMORY.md past {@link #INDEX_MAX_LINES} lines or {@link #INDEX_MAX_BYTES} bytes; the rest are
 * listed on {@code MORE-<n>.md} pages MEMORY.md links to, and every record keeps its own file.
 *
 * @param maxMemories at most this many entries in MEMORY.md; zero disables the entry cap
 * @param selector which records to keep when capping applies
 * @param tokenBudget optional exact tokenizer ceiling, including index headers and navigation
 */
public record ProjectionPolicy(
    int maxMemories, Selector selector, java.util.Optional<TokenBudget> tokenBudget) {

  public ProjectionPolicy(int maxMemories, Selector selector) {
    this(maxMemories, selector, java.util.Optional.empty());
  }

  /** Exact count of the rendered index, including its navigation; no chat-template overhead. */
  public record TokenBudget(
      int maxTokens, String tokenizer, java.util.function.ToIntFunction<String> counter) {
    public TokenBudget {
      if (maxTokens <= 0) throw new IllegalArgumentException("maxTokens must be positive");
      if (tokenizer == null || tokenizer.isBlank())
        throw new IllegalArgumentException("tokenizer identity is required");
      java.util.Objects.requireNonNull(counter, "counter");
    }

    boolean fits(String text) {
      int count = counter.applyAsInt(text);
      if (count < 0) throw new IllegalStateException("tokenizer returned a negative count");
      return count <= maxTokens;
    }
  }

  public ProjectionPolicy {
    java.util.Objects.requireNonNull(tokenBudget, "tokenBudget");
    if (maxMemories < 0) {
      throw new IllegalArgumentException("maxMemories must not be negative: " + maxMemories);
    }
    if (selector == null) {
      throw new IllegalArgumentException("selector must not be null");
    }
  }

  /**
   * The most lines a capped MEMORY.md may have: a coding agent's loader reads the first 200 lines
   * of its index (#135, the 2026-11-07 comment; a published design rule, not a measurement here).
   */
  public static final int INDEX_MAX_LINES = 200;

  /**
   * The most bytes (UTF-8) a capped MEMORY.md may have: the same loader's second ceiling, 25 KB,
   * taken as 25,000 bytes so that it holds under either reading of a kilobyte.
   */
  public static final int INDEX_MAX_BYTES = 25_000;

  /** No cap: every current record appears in MEMORY.md. */
  public static ProjectionPolicy unlimited() {
    return new ProjectionPolicy(0, Selector.BY_ID);
  }

  /** Cap by recency; retrieval quality depends on the workload and is not assumed here. */
  public static ProjectionPolicy capped(int maxMemories) {
    return new ProjectionPolicy(maxMemories, Selector.MOST_RECENT);
  }

  public boolean isCapped() {
    return maxMemories > 0 || tokenBudget.isPresent();
  }

  /** Which records survive when the index is capped. */
  public enum Selector {
    /** TreeMap insertion order (current default): stable and deterministic. */
    BY_ID,
    /** Most recently recorded first (by validFrom, descending). */
    MOST_RECENT
  }
}
