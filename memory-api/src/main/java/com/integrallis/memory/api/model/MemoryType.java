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

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The memory types that ship with the library.
 *
 * <p>A memory's type is an <em>open</em> string identifier ({@link MemoryRecord#typeId()}), so a
 * third party can register a domain-specific type (for example {@code "clinical-finding"}) without
 * changing core. This enum names only the built-ins and provides type-safe access to their
 * identifiers; it is not the closed set of possible types.
 */
public enum MemoryType {

  /** Timeless facts and knowledge that do not change with time. */
  SEMANTIC,

  /** Events situated in time — what happened and when. */
  EPISODIC,

  /** How-to processes and procedures. */
  PROCEDURAL,

  /** People, places, and things, and the relationships among them. */
  ENTITY,

  /** User preferences and interaction style. */
  PERSONA,

  /** Learned tool choices and usage. */
  TOOLBOX,

  /** Progress through multi-step tasks. */
  WORKFLOW;

  private static final Map<String, MemoryType> BY_ID =
      Stream.of(values())
          .collect(Collectors.toUnmodifiableMap(MemoryType::id, Function.identity()));

  private final String id = name().toLowerCase(Locale.ROOT);

  /** The stable wire identifier for this type, as stored in {@link MemoryRecord#typeId()}. */
  public String id() {
    return id;
  }

  /**
   * Whether {@code typeId} names a built-in type. A custom (vertical) type returns {@code false}.
   */
  public static boolean isBuiltIn(String typeId) {
    return typeId != null && BY_ID.containsKey(typeId);
  }

  /** Resolves a built-in type by its identifier; empty for custom types. */
  public static Optional<MemoryType> fromId(String typeId) {
    return typeId == null ? Optional.empty() : Optional.ofNullable(BY_ID.get(typeId));
  }
}
