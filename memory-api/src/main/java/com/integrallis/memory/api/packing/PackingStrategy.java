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

import java.util.Locale;
import java.util.Objects;

/**
 * How recalled memories are packed into the context a model reads (#73). Both strategies keep the
 * ranked order and fill the same token budget; they differ in what one memory costs and shows.
 *
 * <p>Which strategy answers better is unmeasured; {@link #GREEDY} is the default because it is what
 * every earlier measurement injected.
 */
public enum PackingStrategy {

  /** Top-k fill in tokens: whole memories, best first, until the next one does not fit. */
  GREEDY,

  /**
   * A root index: each memory as one line (its id, type and first line), best first, until the next
   * line does not fit. The bodies are not injected; a reader opens one by its id through the
   * ordinary read path (get by id), the way Letta's MemFS keeps an index in context and files on
   * disk.
   */
  INDEX;

  /** The configuration name: {@code greedy} or {@code index}. */
  public String configName() {
    return name().toLowerCase(Locale.ROOT);
  }

  /**
   * The strategy a configuration names, case-insensitively.
   *
   * @throws IllegalArgumentException for any other name, listing the accepted ones
   */
  public static PackingStrategy parse(String name) {
    Objects.requireNonNull(name, "name");
    for (var strategy : values()) {
      if (strategy.configName().equals(name.strip().toLowerCase(Locale.ROOT))) {
        return strategy;
      }
    }
    throw new IllegalArgumentException(
        "unknown packing strategy '" + name + "': expected greedy or index");
  }
}
