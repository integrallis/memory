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
package com.integrallis.memory.facade;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * How a task scope is opened (#292).
 *
 * @param contextQuery what to recall once, at open, as the task's {@link TaskScope#context()};
 *     empty for no context
 * @param contextLimit how many memories that recall returns at most
 * @param onUnsettled what happens to the task's notes when it settles with no outcome reported
 */
public record TaskOptions(
    Optional<String> contextQuery, int contextLimit, OnUnsettled onUnsettled) {

  /** The number of memories a context recall returns unless told otherwise. */
  public static final int DEFAULT_CONTEXT_LIMIT = 10;

  /** What a task settled without an outcome does with its notes. */
  public enum OnUnsettled {
    /**
     * Discard them, each journalled {@code RETIRED}: the default, because a task that never said it
     * succeeded is not evidence that what it noted is true.
     */
    DISCARD,
    /**
     * Promote them under the agent's authority, as an agent-reported success would. The outcome
     * gate, when on, refuses this, since no verifier or hook reported anything.
     */
    PROMOTE;

    /** By name, in any case. */
    public static OnUnsettled parse(String name) {
      Objects.requireNonNull(name, "name");
      try {
        return valueOf(name.strip().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "onUnsettled must be discard or promote, not '" + name + "'", e);
      }
    }
  }

  public TaskOptions {
    Objects.requireNonNull(contextQuery, "contextQuery");
    contextQuery = contextQuery.filter(query -> !query.isBlank());
    if (contextLimit < 1) {
      throw new IllegalArgumentException("contextLimit must be positive: " + contextLimit);
    }
    Objects.requireNonNull(onUnsettled, "onUnsettled");
  }

  /** No context, {@value #DEFAULT_CONTEXT_LIMIT} as the limit, and discard when unsettled. */
  public static TaskOptions defaults() {
    return new TaskOptions(Optional.empty(), DEFAULT_CONTEXT_LIMIT, OnUnsettled.DISCARD);
  }

  /** These options, recalling up to {@code limit} memories for {@code query} at open. */
  public TaskOptions withContext(String query, int limit) {
    return new TaskOptions(Optional.ofNullable(query), limit, onUnsettled);
  }

  /** These options, with another rule for a task settled without an outcome. */
  public TaskOptions withOnUnsettled(OnUnsettled rule) {
    return new TaskOptions(contextQuery, contextLimit, rule);
  }
}
