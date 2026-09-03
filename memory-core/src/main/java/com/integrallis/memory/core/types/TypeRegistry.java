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
 * <p>Built-in lifecycles carry the reference system's constants, read from its source and ledgered
 * in PORTING.md (EpisodicMemoryModule.java:49–92; WorkflowMemoryModule.java:53–92; the timeless
 * modules' noExpiration/neverForget). <b>Faithfully ported is not the same as measured — and
 * measurement has since spoken</b> (register row 5k, 2026-09-03): against LongMemEval's real
 * timestamps the 7-day episodic TTL destroys 40% of gold evidence and the 24h-half-life/0.1-floor
 * pair retires any untouched memory older than about 2.3 days. These constants are kept as
 * reference fidelity, not fitness: do not ship them as conversational-memory defaults. Real
 * defaults come from the half-life/floor sweep on the live harness.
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

  private static List<MemoryTypeSpec> builtIns() {
    var timeless = TtlPolicy.none();
    var keep = ForgettingPolicy.never();
    return List.of(
        MemoryTypeSpec.of("semantic", "Semantic", timeless, keep),
        MemoryTypeSpec.of(
            "episodic",
            "Episodic",
            TtlPolicy.of(Duration.ofDays(7), Duration.ofDays(30), Duration.ofHours(6), true),
            new ForgettingPolicy(
                true,
                ForgettingPolicy.Eviction.DECAY_SCORE,
                Optional.of(new HalfLifeDecay(Duration.ofHours(24))),
                0.1,
                1000)),
        MemoryTypeSpec.of("procedural", "Procedural", timeless, keep),
        MemoryTypeSpec.of("entity", "Entity", timeless, keep),
        MemoryTypeSpec.of("persona", "Persona", timeless, keep),
        MemoryTypeSpec.of("toolbox", "Toolbox", timeless, keep),
        MemoryTypeSpec.of(
            "workflow",
            "Workflow",
            TtlPolicy.of(Duration.ofDays(90), Duration.ofDays(365), Duration.ofDays(7), true),
            new ForgettingPolicy(
                true, ForgettingPolicy.Eviction.LRU, Optional.empty(), 0.0, 1000)));
  }
}
