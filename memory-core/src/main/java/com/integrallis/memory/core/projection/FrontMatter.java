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
package com.integrallis.memory.core.projection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Reads back the front matter {@link Projection} writes (#15), and nothing else.
 *
 * <p>Deliberately not a YAML parser. The write path admits what it reads into the store, so it
 * accepts exactly the subset the renderer produces — a top-level key with a JSON-string or integer
 * value, a block mapping of such values, or a block list of such mappings — and refuses anything
 * else with the line and the key at fault. A lenient reader would turn a typo into a stored memory.
 */
final class FrontMatter {

  /** A file the write path refuses, with a message that names the key or line at fault. */
  static final class Malformed extends Exception {
    private static final long serialVersionUID = 1L;

    Malformed(String message) {
      super(message);
    }
  }

  /**
   * A parsed file: front-matter values ({@code String}, {@code Long}, {@code Map<String,String>} or
   * {@code List<Map<String,String>>}) in file order, and the body after the closing fence.
   */
  record Parsed(Map<String, Object> values, String body) {
    Parsed {
      values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }
  }

  private static final Pattern TOP = Pattern.compile("^([A-Za-z_][A-Za-z0-9_.]*):(?: (.*))?$");
  private static final Pattern NESTED =
      Pattern.compile("^ {2}((?:\"(?:[^\"\\\\]|\\\\.)*\")|[A-Za-z_][A-Za-z0-9_]*): (.*)$");
  private static final Pattern ITEM_START =
      Pattern.compile("^ {2}- ([A-Za-z_][A-Za-z0-9_]*): (.*)$");
  private static final Pattern ITEM_MORE = Pattern.compile("^ {4}([A-Za-z_][A-Za-z0-9_]*): (.*)$");

  private FrontMatter() {}

  static Parsed parse(String text) throws Malformed {
    if (!text.startsWith("---\n")) {
      throw new Malformed("line 1: the file must start with a '---' front-matter fence");
    }
    var end = text.indexOf("\n---\n", 3);
    if (end < 0) {
      throw new Malformed("the front matter has no closing '---' fence");
    }
    var lines = text.substring(4, end + 1).split("\n", -1);
    var values = new LinkedHashMap<String, Object>();
    String key = null;
    Map<String, String> mapping = null;
    List<Map<String, String>> list = null;
    Map<String, String> item = null;
    for (var i = 0; i < lines.length - 1; i++) {
      var line = lines[i];
      var at = "line " + (i + 2);
      var top = TOP.matcher(line);
      if (top.matches()) {
        key = top.group(1);
        if (values.containsKey(key)) {
          throw new Malformed(at + ": key '" + key + "' appears twice");
        }
        mapping = null;
        list = null;
        item = null;
        if (top.group(2) == null) {
          values.put(key, null);
        } else {
          values.put(key, scalar(top.group(2), at, key));
        }
        continue;
      }
      if (key == null) {
        throw new Malformed(at + ": an indented line before any key");
      }
      var start = ITEM_START.matcher(line);
      var more = ITEM_MORE.matcher(line);
      var nested = NESTED.matcher(line);
      if (start.matches() && mapping == null && openBlock(values, key, list)) {
        if (list == null) {
          list = new ArrayList<>();
          values.put(key, list);
        }
        item = new LinkedHashMap<>();
        list.add(item);
        put(item, start.group(1), text(start.group(2), at, key), at, key);
      } else if (more.matches() && item != null) {
        put(item, more.group(1), text(more.group(2), at, key), at, key);
      } else if (nested.matches() && list == null && openBlock(values, key, mapping)) {
        if (mapping == null) {
          mapping = new LinkedHashMap<>();
          values.put(key, mapping);
        }
        var name = nested.group(1);
        put(
            mapping,
            name.startsWith("\"") ? json(name, at, key) : name,
            text(nested.group(2), at, key),
            at,
            key);
      } else {
        throw new Malformed(at + ": in '" + key + "', a line the projection format does not allow");
      }
    }
    for (var entry : values.entrySet()) {
      if (entry.getValue() == null) {
        throw new Malformed("key '" + entry.getKey() + "' has no value");
      }
    }
    return new Parsed(values, text.substring(end + 5));
  }

  private static boolean openBlock(Map<String, Object> values, String key, Object block) {
    return block != null || values.get(key) == null;
  }

  private static void put(Map<String, String> map, String name, String value, String at, String key)
      throws Malformed {
    if (map.put(name, value) != null) {
      throw new Malformed(at + ": in '" + key + "', '" + name + "' appears twice");
    }
  }

  private static Object scalar(String raw, String at, String key) throws Malformed {
    if (raw.matches("-?\\d{1,18}")) {
      return Long.parseLong(raw);
    }
    return text(raw, at, key);
  }

  private static String text(String raw, String at, String key) throws Malformed {
    if (!raw.startsWith("\"") || !raw.endsWith("\"") || raw.length() < 2) {
      throw new Malformed(at + ": the value of '" + key + "' must be a double-quoted string");
    }
    return json(raw, at, key);
  }

  /**
   * A JSON string literal, strictly: the escapes {@link Projection#quote} writes and JSON's own.
   */
  private static String json(String quoted, String at, String key) throws Malformed {
    var out = new StringBuilder(quoted.length());
    for (var i = 1; i < quoted.length() - 1; i++) {
      var c = quoted.charAt(i);
      if (c == '"') {
        throw new Malformed(at + ": an unescaped quote in the value of '" + key + "'");
      }
      if (c < 0x20) {
        throw new Malformed(at + ": a raw control character in the value of '" + key + "'");
      }
      if (c != '\\') {
        out.append(c);
        continue;
      }
      if (++i >= quoted.length() - 1) {
        throw new Malformed(at + ": a dangling escape in the value of '" + key + "'");
      }
      switch (quoted.charAt(i)) {
        case '"' -> out.append('"');
        case '\\' -> out.append('\\');
        case '/' -> out.append('/');
        case 'b' -> out.append('\b');
        case 'f' -> out.append('\f');
        case 'n' -> out.append('\n');
        case 'r' -> out.append('\r');
        case 't' -> out.append('\t');
        case 'u' -> {
          if (i + 4 > quoted.length() - 2
              || !quoted.substring(i + 1, i + 5).matches("[0-9a-fA-F]{4}")) {
            throw new Malformed(at + ": a malformed \\u escape in the value of '" + key + "'");
          }
          out.append((char) Integer.parseInt(quoted.substring(i + 1, i + 5), 16));
          i += 4;
        }
        default -> throw new Malformed(at + ": an unknown escape in the value of '" + key + "'");
      }
    }
    return out.toString();
  }
}
