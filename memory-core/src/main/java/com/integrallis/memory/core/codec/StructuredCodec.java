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
package com.integrallis.memory.core.codec;

import com.integrallis.memory.api.temporal.StructuredData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Versioned length-prefixed structured data; no Java object deserialization or external JSON
 * client.
 */
public final class StructuredCodec {
  private static final String VERSION = "structured-temporal-v1";

  private StructuredCodec() {}

  public static String encode(Map<String, Object> fields) {
    var result = new StringBuilder();
    LengthPrefixed.append(result, VERSION);
    write(result, StructuredData.copyMap(fields), 0);
    return result.toString();
  }

  public static Map<String, Object> decode(String encoded) {
    var cursor = new LengthPrefixed.Cursor(encoded);
    if (!VERSION.equals(cursor.next())) {
      throw new IllegalArgumentException("Unknown structured operation encoding");
    }
    Object value = read(cursor, 0);
    if (!(value instanceof Map<?, ?> map) || !cursor.exhausted()) {
      throw new IllegalArgumentException("Expected one complete structured object");
    }
    var fields = new LinkedHashMap<String, Object>();
    map.forEach((key, item) -> fields.put((String) key, item));
    return StructuredData.copyMap(fields);
  }

  private static void write(StringBuilder output, Object value, int depth) {
    checkDepth(depth);
    if (value == null) {
      LengthPrefixed.append(output, "null");
    } else if (value instanceof Map<?, ?> map) {
      LengthPrefixed.append(output, "map");
      LengthPrefixed.append(output, Integer.toString(map.size()));
      var ordered = new TreeMap<String, Object>();
      map.forEach((key, item) -> ordered.put((String) key, item));
      ordered.forEach(
          (key, item) -> {
            LengthPrefixed.append(output, key);
            write(output, item, depth + 1);
          });
    } else if (value instanceof List<?> list) {
      LengthPrefixed.append(output, "list");
      LengthPrefixed.append(output, Integer.toString(list.size()));
      list.forEach(item -> write(output, item, depth + 1));
    } else {
      String type =
          value instanceof String
              ? "text"
              : value instanceof Boolean
                  ? "boolean"
                  : value instanceof Long ? "integer" : "decimal";
      LengthPrefixed.append(output, type);
      LengthPrefixed.append(output, value.toString());
    }
  }

  private static Object read(LengthPrefixed.Cursor input, int depth) {
    checkDepth(depth);
    return switch (input.next()) {
      case "null" -> null;
      case "text" -> input.next();
      case "integer" -> Long.parseLong(input.next());
      case "decimal" -> {
        double number = Double.parseDouble(input.next());
        if (!Double.isFinite(number)) {
          throw new IllegalArgumentException("Nonfinite structured number");
        }
        yield number;
      }
      case "boolean" -> {
        String value = input.next();
        if (!value.equals("true") && !value.equals("false")) {
          throw new IllegalArgumentException("Invalid structured boolean");
        }
        yield Boolean.valueOf(value);
      }
      case "list" -> {
        int count = count(input);
        var values = new ArrayList<Object>();
        for (int i = 0; i < count; i++) {
          values.add(read(input, depth + 1));
        }
        yield values;
      }
      case "map" -> {
        int count = count(input);
        var values = new LinkedHashMap<String, Object>();
        for (int i = 0; i < count; i++) {
          String key = input.next();
          if (values.containsKey(key)) {
            throw new IllegalArgumentException("Duplicate structured field");
          }
          values.put(key, read(input, depth + 1));
        }
        yield values;
      }
      default -> throw new IllegalArgumentException("Unknown structured value type");
    };
  }

  private static int count(LengthPrefixed.Cursor input) {
    int count = Integer.parseInt(input.next());
    if (count < 0 || count > 1_000_000) {
      throw new IllegalArgumentException("Structured collection size outside supported bounds");
    }
    return count;
  }

  private static void checkDepth(int depth) {
    if (depth > 64) {
      throw new IllegalArgumentException("Structured nesting exceeds 64 levels");
    }
  }
}
