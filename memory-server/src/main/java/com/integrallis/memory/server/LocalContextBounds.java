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
package com.integrallis.memory.server;

import java.util.Objects;

/**
 * The context bound each local chat stage opens its model under (models#357, models#392): {@code
 * memory.server.local-models.facts.max-context-length} for fact extraction and {@code
 * memory.server.local-models.summarizer.max-context-length} for the summarizer, which consolidation
 * also uses. Each is passed with that stage's own load, so an extractor and a summarizer in one
 * server can hold different bounds. Unset, a stage gets {@link
 * LocalModels#CHAT_MAX_CONTEXT_LENGTH}.
 *
 * @param facts the fact extractor's bound
 * @param summarizer the summarizer's bound
 */
public record LocalContextBounds(Bound facts, Bound summarizer) {

  /** The facts stage's property. */
  public static final String FACTS_PROPERTY = "memory.server.local-models.facts.max-context-length";

  /** The summarizer stage's property. */
  public static final String SUMMARIZER_PROPERTY =
      "memory.server.local-models.summarizer.max-context-length";

  /** Validates both bounds. */
  public LocalContextBounds {
    Objects.requireNonNull(facts, "facts");
    Objects.requireNonNull(summarizer, "summarizer");
  }

  /** Both stages at {@link LocalModels#CHAT_MAX_CONTEXT_LENGTH}, as a server with neither set. */
  public static LocalContextBounds defaults() {
    return new LocalContextBounds(Bound.DEFAULT, Bound.DEFAULT);
  }

  /**
   * The bounds the two properties name; a blank value is the default.
   *
   * @throws IllegalArgumentException naming the property when a value is not a positive integer
   */
  public static LocalContextBounds parse(String facts, String summarizer) {
    return new LocalContextBounds(
        Bound.parse(FACTS_PROPERTY, facts), Bound.parse(SUMMARIZER_PROPERTY, summarizer));
  }

  /** {@code facts=<n> (<source>) summarizer=<n> (<source>)}, for the startup line. */
  public String describe() {
    return "facts="
        + facts.tokens()
        + " ("
        + facts.source()
        + ") summarizer="
        + summarizer.tokens()
        + " ("
        + summarizer.source()
        + ")";
  }

  /**
   * One stage's bound and who chose it.
   *
   * @param tokens the bound, in tokens
   * @param operator whether the operator set it, rather than the server's default applying
   */
  public record Bound(int tokens, boolean operator) {

    static final Bound DEFAULT = new Bound(LocalModels.CHAT_MAX_CONTEXT_LENGTH, false);

    /** Refuses a bound below one token. */
    public Bound {
      if (tokens < 1) {
        throw new IllegalArgumentException("a context bound must be positive: " + tokens);
      }
    }

    /** {@code operator} when the property was set, {@code default} when it was not. */
    public String source() {
      return operator ? "operator" : "default";
    }

    static Bound parse(String property, String raw) {
      if (raw == null || raw.isBlank()) {
        return DEFAULT;
      }
      int tokens;
      try {
        tokens = Integer.parseInt(raw.strip());
      } catch (NumberFormatException notANumber) {
        // The message names the property and the value; the parser's own adds neither.
        throw new IllegalArgumentException(
            property + " must be a positive number of tokens: " + raw);
      }
      if (tokens < 1) {
        throw new IllegalArgumentException(
            property + " must be a positive number of tokens: " + raw);
      }
      return new Bound(tokens, true);
    }
  }
}
