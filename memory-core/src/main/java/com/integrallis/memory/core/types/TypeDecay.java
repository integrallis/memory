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
import com.integrallis.memory.api.types.TtlPolicy;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Per-type decay as one setting (#85, owner decision "all three"): what a profile's {@code
 * lifecycle.decay} (or, for the {@code adhoc} profile, {@code memory.server.lifecycle.decay})
 * carries. Empty is the default and changes nothing, because E119 measured the shipped decay
 * destroying gold evidence and every built-in type ships timeless.
 *
 * <p>Grammar: entries separated by {@code ;}, each {@code type=spec}. A spec is {@code reference}
 * (the reference system's constants, {@link TypeRegistry#withReferenceDecay()}, for {@code
 * episodic} and {@code workflow} only) or a comma list of {@code key:value} drawn from:
 *
 * <ul>
 *   <li>{@code ttl:<ISO-8601 duration>}: a fixed lifetime from when the memory began to hold, not
 *       extended by access, which a pin bypasses;
 *   <li>{@code half-life:<ISO-8601 duration>}: relevance decays with this half-life from the last
 *       access, and maintenance retires a memory whose decayed importance falls below {@code
 *       floor};
 *   <li>{@code floor:<0..1>}: that threshold, above 0, required with {@code half-life} and refused
 *       without it.
 * </ul>
 *
 * <p>A named type gets exactly what its spec states and keeps its other constants; every other type
 * is untouched. A typo, an unknown type or a value out of range stops loading rather than decaying
 * nothing. {@link #describe()} is canonical (types sorted, keys in grammar order, durations as
 * {@link Duration#toString()}, so {@code P7D} reads back as {@code PT168H}) and parses back to an
 * equal value.
 */
public record TypeDecay(Map<String, Spec> specs) {

  /** One type's decay: the reference constants, or a lifetime and a half-life with a floor. */
  public record Spec(
      boolean reference, Optional<Duration> ttl, Optional<Duration> halfLife, double floor) {

    public Spec {
      Objects.requireNonNull(ttl, "ttl");
      Objects.requireNonNull(halfLife, "halfLife");
      if (reference && (ttl.isPresent() || halfLife.isPresent() || floor != 0)) {
        throw new IllegalArgumentException("reference takes no other key");
      }
      if (!reference && ttl.isEmpty() && halfLife.isEmpty()) {
        throw new IllegalArgumentException("a decay spec needs reference, ttl or half-life");
      }
      if (!(floor >= 0 && floor <= 1)) {
        throw new IllegalArgumentException("floor must be in [0,1]: " + floor);
      }
      if (floor != 0 && halfLife.isEmpty()) {
        throw new IllegalArgumentException("floor is given with half-life");
      }
      if (halfLife.isPresent() && !(floor > 0)) {
        // Maintenance retires only below a positive floor, so a half-life alone would decay
        // nothing while /config reported a decay (review of #601).
        throw new IllegalArgumentException(
            "half-life needs a floor above 0 (floor:<0..1>): without one nothing is retired");
      }
      ttl.ifPresent(d -> requirePositive("ttl", d));
      halfLife.ifPresent(d -> requirePositive("half-life", d));
    }

    String describe() {
      if (reference) {
        return "reference";
      }
      var parts = new java.util.ArrayList<String>();
      ttl.ifPresent(d -> parts.add("ttl:" + d));
      halfLife.ifPresent(d -> parts.add("half-life:" + d));
      if (floor != 0) {
        parts.add("floor:" + floor);
      }
      return String.join(",", parts);
    }
  }

  /** The types {@code reference} names constants for. */
  private static final java.util.Set<String> REFERENCE_TYPES =
      new java.util.TreeSet<>(java.util.List.of("episodic", "workflow"));

  public TypeDecay {
    specs = java.util.Collections.unmodifiableMap(new TreeMap<>(specs));
  }

  /** No decay on any type: the default. */
  public static TypeDecay none() {
    return new TypeDecay(Map.of());
  }

  /**
   * Parses the setting; blank is {@link #none()}.
   *
   * @throws IllegalArgumentException naming the entry that is not in the grammar
   */
  public static TypeDecay parse(String setting) {
    if (setting == null || setting.isBlank()) {
      return none();
    }
    var specs = new TreeMap<String, Spec>();
    for (var raw : setting.split(";")) {
      var entry = raw.strip();
      if (entry.isEmpty()) {
        continue;
      }
      var eq = entry.indexOf('=');
      if (eq <= 0 || eq == entry.length() - 1) {
        throw new IllegalArgumentException(
            "decay entry '" + entry + "' is not type=spec (reference, ttl, half-life, floor)");
      }
      var type = entry.substring(0, eq).strip();
      var spec = entry.substring(eq + 1).strip();
      if (specs.containsKey(type)) {
        throw new IllegalArgumentException("decay names type '" + type + "' twice");
      }
      specs.put(type, spec(type, spec));
    }
    return new TypeDecay(specs);
  }

  private static Spec spec(String type, String text) {
    if (text.equals("reference")) {
      if (!REFERENCE_TYPES.contains(type)) {
        throw new IllegalArgumentException(
            "decay '"
                + type
                + "=reference': reference constants exist for "
                + String.join(", ", REFERENCE_TYPES)
                + " only");
      }
      return new Spec(true, Optional.empty(), Optional.empty(), 0);
    }
    Optional<Duration> ttl = Optional.empty();
    Optional<Duration> halfLife = Optional.empty();
    double floor = 0;
    for (var raw : text.split(",")) {
      var pair = raw.strip();
      var colon = pair.indexOf(':');
      var key = colon < 0 ? pair : pair.substring(0, colon).strip();
      var value = colon < 0 ? "" : pair.substring(colon + 1).strip();
      try {
        switch (key) {
          case "ttl" -> ttl = Optional.of(Duration.parse(value));
          case "half-life" -> halfLife = Optional.of(Duration.parse(value));
          case "floor" -> floor = Double.parseDouble(value);
          default ->
              throw new IllegalArgumentException(
                  "decay '"
                      + type
                      + "': unknown key '"
                      + key
                      + "'; expected reference, or ttl, half-life, floor");
        }
      } catch (java.time.format.DateTimeParseException | NumberFormatException e) {
        throw new IllegalArgumentException(
            "decay '" + type + "': " + key + " '" + value + "' is not readable: " + e.getMessage(),
            e);
      }
    }
    try {
      return new Spec(false, ttl, halfLife, floor);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("decay '" + type + "': " + e.getMessage(), e);
    }
  }

  private static void requirePositive(String key, Duration value) {
    if (value.isZero() || value.isNegative()) {
      throw new IllegalArgumentException(key + " must be positive: " + value);
    }
  }

  /** Whether no type decays under this setting. */
  public boolean isEmpty() {
    return specs.isEmpty();
  }

  /**
   * {@code registry} with each named type's decay applied; every other type unchanged.
   *
   * @throws IllegalArgumentException when a named type is not registered
   */
  public TypeRegistry applyTo(TypeRegistry registry) {
    var out = registry;
    for (var entry : specs.entrySet()) {
      var type = entry.getKey();
      var spec = entry.getValue();
      if (registry.spec(type).isEmpty()) {
        throw new IllegalArgumentException(
            "decay names type '"
                + type
                + "', which is not registered: "
                + registry.all().stream()
                    .map(com.integrallis.memory.api.types.MemoryTypeSpec::typeId)
                    .collect(Collectors.joining(", ")));
      }
      out =
          out.override(
              type,
              existing -> {
                if (spec.reference()) {
                  return type.equals("episodic")
                      ? existing
                          .withTtl(TypeRegistry.referenceEpisodicTtl())
                          .withForgetting(TypeRegistry.referenceEpisodicForgetting())
                      : existing
                          .withTtl(TypeRegistry.referenceWorkflowTtl())
                          .withForgetting(TypeRegistry.referenceWorkflowForgetting());
                }
                var changed = existing;
                if (spec.ttl().isPresent()) {
                  var lifetime = spec.ttl().get();
                  changed =
                      changed.withTtl(
                          new TtlPolicy(
                              Optional.of(lifetime),
                              Optional.of(lifetime),
                              false,
                              Duration.ZERO,
                              true));
                }
                if (spec.halfLife().isPresent()) {
                  changed =
                      changed.withForgetting(
                          new ForgettingPolicy(
                              true,
                              ForgettingPolicy.Eviction.DECAY_SCORE,
                              Optional.of(new HalfLifeDecay(spec.halfLife().get())),
                              spec.floor(),
                              Integer.MAX_VALUE));
                }
                return changed;
              });
    }
    return out;
  }

  /** The canonical setting: {@code semantic=ttl:PT168H;workflow=reference}; empty for none. */
  public String describe() {
    return specs.entrySet().stream()
        .map(e -> e.getKey() + "=" + e.getValue().describe())
        .collect(Collectors.joining(";"));
  }
}
