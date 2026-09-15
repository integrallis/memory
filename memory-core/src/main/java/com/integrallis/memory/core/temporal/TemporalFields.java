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
package com.integrallis.memory.core.temporal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class TemporalFields {
  private TemporalFields() {}

  /** Python's reference order compares Unicode code points, not UTF-16 code units. */
  static int compareUnicode(String left, String right) {
    int a = 0;
    int b = 0;
    while (a < left.length() && b < right.length()) {
      int x = left.codePointAt(a);
      int y = right.codePointAt(b);
      if (x != y) {
        return Integer.compare(x, y);
      }
      a += Character.charCount(x);
      b += Character.charCount(y);
    }
    return Integer.compare(left.length() - a, right.length() - b);
  }

  static Map<String, Object> fields(Object... pairs) {
    var result = new LinkedHashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) {
      result.put((String) pairs[i], pairs[i + 1]);
    }
    return result;
  }

  static Map<String, Object> object(Object value) {
    if (!(value instanceof Map<?, ?> input)) {
      throw new IllegalArgumentException("Expected a structured object");
    }
    var result = new LinkedHashMap<String, Object>();
    for (var entry : input.entrySet()) {
      if (!(entry.getKey() instanceof String key)) {
        throw new IllegalArgumentException("Expected string field names");
      }
      result.put(key, entry.getValue());
    }
    return result;
  }

  static boolean text(Object value) {
    return value instanceof String string && !string.isBlank();
  }

  static boolean stringList(Object value, boolean nonempty, boolean unique) {
    if (!(value instanceof List<?> list) || (nonempty && list.isEmpty())) {
      return false;
    }
    return list.stream().allMatch(TemporalFields::text)
        && (!unique || list.stream().distinct().count() == list.size());
  }

  static List<String> strings(Object value) {
    if (!(value instanceof List<?> list)) {
      throw new IllegalArgumentException("Expected string list");
    }
    var result = new ArrayList<String>();
    for (Object element : list) {
      if (!(element instanceof String string)) {
        throw new IllegalArgumentException("Expected string list element");
      }
      result.add(string);
    }
    return List.copyOf(result);
  }

  static List<Map<String, Object>> objects(Object value) {
    if (!(value instanceof List<?> list)) {
      throw new IllegalArgumentException("Expected object list");
    }
    return list.stream().map(TemporalFields::object).toList();
  }

  static long time(Map<String, Object> event, String field) {
    if (!(event.get(field) instanceof Long value)) {
      throw new IllegalArgumentException("Expected integer " + field);
    }
    return value;
  }

  static boolean validInterval(Map<String, Object> event) {
    return event.containsKey("valid_to")
        && event.get("valid_from") instanceof Long lo
        && (event.get("valid_to") == null || event.get("valid_to") instanceof Long hi && hi > lo);
  }

  static boolean effective(Map<String, Object> event, long at, boolean uncertain) {
    if (!(event.get("valid_from") instanceof Long lo)
        || event.get("valid_to") != null
            && (!(event.get("valid_to") instanceof Long) || time(event, "valid_to") <= lo)) {
      return uncertain;
    }
    return lo <= at && (event.get("valid_to") == null || at < time(event, "valid_to"));
  }

  static void envelope(Map<String, Object> event, boolean evidence) {
    if (!text(event.get("id"))
        || !text(event.get("source"))
        || !(event.get("recorded_at") instanceof Long)
        || evidence && !text(event.get("text"))) {
      throw new IllegalArgumentException(
          "Require immutable ID, application source, integer receipt time and evidence text");
    }
  }
}
