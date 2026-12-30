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

import com.integrallis.memory.api.inference.Intent;
import java.io.IOException;
import java.io.Reader;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

/**
 * Explicit, versioned context allocations. No allocation is a production default (#522). Shares are
 * integer thousandths, and zero disables a slice including overflow into it. Unknown record types
 * use the declared fallback; record metadata cannot choose its allocation.
 */
public record BudgetSlices(
    String version,
    String fallback,
    Map<String, String> types,
    Map<Intent, Map<String, Integer>> shares,
    List<String> overflow) {
  public static final List<String> NAMES = List.of("facts", "evidence", "history", "recent-turns");

  public BudgetSlices {
    Objects.requireNonNull(version, "version");
    if (!version.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")) {
      throw new IllegalArgumentException("invalid budget-slice version");
    }
    named(fallback);
    types = Map.copyOf(types);
    types.forEach(
        (type, slice) -> {
          if (type.isBlank()) throw new IllegalArgumentException("blank record type");
          named(slice);
        });
    var copy = new LinkedHashMap<Intent, Map<String, Integer>>();
    shares.forEach(
        (intent, values) -> {
          Objects.requireNonNull(intent, "intent");
          var normalized = new LinkedHashMap<String, Integer>();
          for (var name : NAMES) normalized.put(name, 0);
          values.forEach(
              (name, weight) -> {
                named(name);
                if (weight == null || weight < 0 || weight > 1000) {
                  throw new IllegalArgumentException("slice shares must be between 0 and 1000");
                }
                normalized.put(name, weight);
              });
          if (normalized.values().stream().mapToInt(Integer::intValue).sum() != 1000) {
            throw new IllegalArgumentException("slice shares must total 1000 for " + intent);
          }
          copy.put(intent, Collections.unmodifiableMap(normalized));
        });
    if (!copy.containsKey(Intent.GENERAL))
      throw new IllegalArgumentException("GENERAL shares required");
    shares = Collections.unmodifiableMap(copy);
    overflow = List.copyOf(overflow);
    if (overflow.size() != NAMES.size() || !Set.copyOf(overflow).equals(Set.copyOf(NAMES))) {
      throw new IllegalArgumentException("overflow must name each slice exactly once");
    }
  }

  private static void named(String name) {
    if (!NAMES.contains(name)) throw new IllegalArgumentException("unknown budget slice: " + name);
  }

  public String slice(String type) {
    return types.getOrDefault(type, fallback);
  }

  public Map<String, Integer> weights(Intent intent) {
    return shares.getOrDefault(
        Objects.requireNonNull(intent, "intent"), shares.get(Intent.GENERAL));
  }

  /**
   * Read a strict properties document: version, fallback, types.TYPE, shares.INTENT, overflow. A
   * shares value is comma-separated NAME:INTEGER; overflow is a comma-separated order. Duplicate
   * keys, unknown fields and malformed shares fail instead of selecting a silent default. The
   * caller owns the reader.
   */
  public static BudgetSlices read(Reader reader) {
    var properties =
        new Properties() {
          @java.io.Serial private static final long serialVersionUID = 1L;

          @Override
          public synchronized Object put(Object key, Object value) {
            if (containsKey(key))
              throw new IllegalArgumentException("duplicate budget-slice field: " + key);
            return super.put(key, value);
          }
        };
    try {
      properties.load(reader);
    } catch (IOException e) {
      throw new IllegalArgumentException("cannot read budget slices", e);
    }
    var types = new LinkedHashMap<String, String>();
    var shares = new LinkedHashMap<Intent, Map<String, Integer>>();
    for (var key : properties.stringPropertyNames()) {
      var value = properties.getProperty(key).strip();
      if (key.startsWith("types.")) types.put(key.substring(6), value);
      else if (key.startsWith("shares.")) {
        var weights = new LinkedHashMap<String, Integer>();
        for (var pair : value.split(",", -1)) {
          var parts = pair.strip().split(":", -1);
          if (parts.length != 2
              || weights.putIfAbsent(parts[0].strip(), Integer.valueOf(parts[1].strip())) != null) {
            throw new IllegalArgumentException("malformed or duplicate slice share");
          }
        }
        shares.put(Intent.valueOf(key.substring(7)), weights);
      } else if (!Set.of("version", "fallback", "overflow").contains(key)) {
        throw new IllegalArgumentException("unknown budget-slice field: " + key);
      }
    }
    for (var key : List.of("version", "fallback", "overflow")) {
      if (properties.getProperty(key) == null)
        throw new IllegalArgumentException("missing budget-slice field: " + key);
    }
    return new BudgetSlices(
        properties.getProperty("version").strip(),
        properties.getProperty("fallback").strip(),
        types,
        shares,
        java.util.Arrays.stream(properties.getProperty("overflow").split(",", -1))
            .map(String::strip)
            .toList());
  }
}
