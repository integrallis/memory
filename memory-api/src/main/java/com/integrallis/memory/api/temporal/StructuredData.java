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
package com.integrallis.memory.api.temporal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable, JSON-compatible structured evidence. Null and malformed extractable metadata are
 * retained so admission can quarantine them; application envelope checks are a separate boundary.
 * Integral values normalize to {@link Long}, and every nested container is defensively copied.
 */
public final class StructuredData {
  private StructuredData() {}

  public static Map<String, Object> copyMap(Map<String, ?> input) {
    Objects.requireNonNull(input, "input");
    var result = new LinkedHashMap<String, Object>();
    for (var entry : input.entrySet()) {
      result.put(Objects.requireNonNull(entry.getKey(), "field name"), copy(entry.getValue()));
    }
    return Collections.unmodifiableMap(result);
  }

  public static Object copy(Object input) {
    if (input == null || input instanceof String || input instanceof Boolean) {
      return input;
    }
    if (input instanceof Byte
        || input instanceof Short
        || input instanceof Integer
        || input instanceof Long) {
      return ((Number) input).longValue();
    }
    if (input instanceof Float || input instanceof Double) {
      double value = ((Number) input).doubleValue();
      if (!Double.isFinite(value)) {
        throw new IllegalArgumentException("Structured numbers must be finite");
      }
      return value;
    }
    if (input instanceof Map<?, ?> map) {
      var result = new LinkedHashMap<String, Object>();
      for (var entry : map.entrySet()) {
        if (!(entry.getKey() instanceof String key)) {
          throw new IllegalArgumentException("Structured field names must be strings");
        }
        result.put(key, copy(entry.getValue()));
      }
      return Collections.unmodifiableMap(result);
    }
    if (input instanceof List<?> list) {
      var result = new ArrayList<Object>(list.size());
      for (Object value : list) {
        result.add(copy(value));
      }
      return Collections.unmodifiableList(result);
    }
    throw new IllegalArgumentException(
        "Unsupported structured value type: " + input.getClass().getName());
  }
}
