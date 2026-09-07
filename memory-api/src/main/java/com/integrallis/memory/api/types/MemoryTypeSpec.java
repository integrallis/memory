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
package com.integrallis.memory.api.types;

import java.util.Objects;

/**
 * A memory type as data: identity plus lifecycle, nothing about storage.
 *
 * <p>This is the declarative replacement for the reference system's MemoryTypeModule, which fused
 * what a type <em>is</em> with how it is stored. A vertical ships one spec (through a {@link
 * MemoryTypeProvider} and a ServiceLoader entry) and touches nothing in the core; the engine owns
 * storage, retrieval and lifecycle enforcement for every type uniformly.
 *
 * @param typeId the identifier records carry
 * @param displayName how the type is presented
 * @param ttl how long its memories live
 * @param forgetting when its memories are retired for relevance
 */
public record MemoryTypeSpec(
    String typeId,
    String displayName,
    TtlPolicy ttl,
    ForgettingPolicy forgetting,
    MemoryTypePolicy policy) {

  public MemoryTypeSpec {
    Objects.requireNonNull(typeId, "typeId");
    if (typeId.isBlank()) {
      throw new IllegalArgumentException("typeId must not be blank");
    }
    Objects.requireNonNull(displayName, "displayName");
    Objects.requireNonNull(ttl, "ttl");
    Objects.requireNonNull(forgetting, "forgetting");
    Objects.requireNonNull(policy, "policy");
  }

  /**
   * A type that inherits every server setting — the shape every built-in has, and the shape every
   * measurement in {@code EVIDENCE.md} was taken under.
   */
  public static MemoryTypeSpec of(
      String typeId, String displayName, TtlPolicy ttl, ForgettingPolicy forgetting) {
    return new MemoryTypeSpec(typeId, displayName, ttl, forgetting, MemoryTypePolicy.inherit());
  }

  /** A vertical: the same lifecycle, plus a policy that parameterises how it is handled. */
  public static MemoryTypeSpec of(
      String typeId,
      String displayName,
      TtlPolicy ttl,
      ForgettingPolicy forgetting,
      MemoryTypePolicy policy) {
    return new MemoryTypeSpec(typeId, displayName, ttl, forgetting, policy);
  }

  public MemoryTypeSpec withPolicy(MemoryTypePolicy newPolicy) {
    return new MemoryTypeSpec(typeId, displayName, ttl, forgetting, newPolicy);
  }

  public MemoryTypeSpec withTtl(TtlPolicy newTtl) {
    return new MemoryTypeSpec(typeId, displayName, newTtl, forgetting, policy);
  }

  public MemoryTypeSpec withForgetting(ForgettingPolicy newForgetting) {
    return new MemoryTypeSpec(typeId, displayName, ttl, newForgetting, policy);
  }
}
