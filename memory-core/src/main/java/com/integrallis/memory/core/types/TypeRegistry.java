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
package com.integrallis.memory.core.types;

import com.integrallis.memory.api.temporal.HalfLifeDecay;
import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.MemoryTypeProvider;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.api.types.TtlPolicy;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.function.UnaryOperator;

/**
 * The memory types the engine knows: the seven built-ins plus whatever verticals the classpath
 * contributes.
 *
 * <p>Every built-in is timeless by default: no TTL, no forgetting. Episodic and workflow used to
 * carry the reference system's constants, read from its source and ledgered in PORTING.md
 * (EpisodicMemoryModule.java:49–92; WorkflowMemoryModule.java:53–92). Faithfully ported is not the
 * same as measured: E10 derived, and E119 measured on LongMemEval-S and LoCoMo-10, that those
 * constants retire gold evidence before the question is asked under every profile. Under the rule
 * #85 froze before that run, they shipped off. They remain available as {@link
 * #withReferenceDecay()} and the {@code reference*} factories for a deployment that opts in.
 *
 * <p>The registry is immutable once built — {@link #override} returns a new registry — so a
 * maintenance pass can never race a configuration change.
 */
public final class TypeRegistry {

  private final Map<String, MemoryTypeSpec> specs;

  private TypeRegistry(Map<String, MemoryTypeSpec> specs) {
    this.specs = specs;
  }

  /** The seven built-ins, nothing discovered. */
  public static TypeRegistry withBuiltIns() {
    var specs = new LinkedHashMap<String, MemoryTypeSpec>();
    for (var spec : builtIns()) {
      specs.put(spec.typeId(), spec);
    }
    return new TypeRegistry(specs);
  }

  /** Built-ins plus every {@link MemoryTypeProvider} on the classpath. */
  public static TypeRegistry discover() {
    var registry = withBuiltIns();
    for (var provider : ServiceLoader.load(MemoryTypeProvider.class)) {
      for (var spec : provider.specs()) {
        registry = registry.register(spec);
      }
    }
    return registry;
  }

  public Optional<MemoryTypeSpec> spec(String typeId) {
    return Optional.ofNullable(specs.get(typeId));
  }

  public List<MemoryTypeSpec> all() {
    return List.copyOf(specs.values());
  }

  /**
   * A registry with one more type.
   *
   * @throws IllegalStateException if the id is already taken — a vertical shadowing a built-in
   *     would silently change core lifecycle semantics, which is sabotage, not extension
   */
  public TypeRegistry register(MemoryTypeSpec spec) {
    Objects.requireNonNull(spec, "spec");
    if (specs.containsKey(spec.typeId())) {
      throw new IllegalStateException("memory type already registered: " + spec.typeId());
    }
    var next = new LinkedHashMap<>(specs);
    next.put(spec.typeId(), spec);
    return new TypeRegistry(next);
  }

  /** A registry with one type's spec transformed — how tests and deployments tune lifecycles. */
  public TypeRegistry override(String typeId, UnaryOperator<MemoryTypeSpec> change) {
    var existing = specs.get(typeId);
    if (existing == null) {
      throw new IllegalArgumentException("no such memory type: " + typeId);
    }
    var next = new LinkedHashMap<>(specs);
    next.put(typeId, change.apply(existing));
    return new TypeRegistry(next);
  }

  /**
   * This registry with the reference system's decay restored on {@code episodic} and {@code
   * workflow}: the constants the built-ins carried until E119 turned them off by default. A
   * deployment that wants decay opts in here, or sets its own constants with {@link #override}.
   */
  public TypeRegistry withReferenceDecay() {
    return override(
            "episodic",
            spec ->
                spec.withTtl(referenceEpisodicTtl()).withForgetting(referenceEpisodicForgetting()))
        .override(
            "workflow",
            spec ->
                spec.withTtl(referenceWorkflowTtl()).withForgetting(referenceWorkflowForgetting()));
  }

  /** The reference episodic TTL: 7 days, extended 6 hours on access, capped at 30 days. */
  public static TtlPolicy referenceEpisodicTtl() {
    return TtlPolicy.of(Duration.ofDays(7), Duration.ofDays(30), Duration.ofHours(6), true);
  }

  /** The reference episodic forgetting: decay score, 24-hour half-life, 0.1 floor, 1,000 cap. */
  public static ForgettingPolicy referenceEpisodicForgetting() {
    return new ForgettingPolicy(
        true,
        ForgettingPolicy.Eviction.DECAY_SCORE,
        Optional.of(new HalfLifeDecay(Duration.ofHours(24))),
        0.1,
        1000);
  }

  /** The reference workflow TTL: 90 days, extended 7 days on access, capped at 365 days. */
  public static TtlPolicy referenceWorkflowTtl() {
    return TtlPolicy.of(Duration.ofDays(90), Duration.ofDays(365), Duration.ofDays(7), true);
  }

  /** The reference workflow forgetting: LRU eviction above 1,000 memories, no decay. */
  public static ForgettingPolicy referenceWorkflowForgetting() {
    return new ForgettingPolicy(true, ForgettingPolicy.Eviction.LRU, Optional.empty(), 0.0, 1000);
  }

  /**
   * Every built-in type is timeless by default: no TTL and no forgetting. Episodic and workflow
   * carried the reference system's decay until E119 measured it against published gold evidence
   * and, under the rule #85 froze before the run, it shipped off. The constants survive as {@link
   * #withReferenceDecay()}.
   */
  private static List<MemoryTypeSpec> builtIns() {
    var timeless = TtlPolicy.none();
    var keep = ForgettingPolicy.never();
    return List.of(
        MemoryTypeSpec.of("semantic", "Semantic", timeless, keep),
        MemoryTypeSpec.of("episodic", "Episodic", timeless, keep),
        MemoryTypeSpec.of("procedural", "Procedural", timeless, keep),
        MemoryTypeSpec.of("entity", "Entity", timeless, keep),
        MemoryTypeSpec.of("persona", "Persona", timeless, keep),
        MemoryTypeSpec.of("toolbox", "Toolbox", timeless, keep),
        MemoryTypeSpec.of("workflow", "Workflow", timeless, keep));
  }
}
