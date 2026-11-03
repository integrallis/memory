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

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the header of a memory file an agent created itself (#16), in the shape Spring AI's {@code
 * AutoMemoryTools} 0.13.0 tells its model to write ({@code MemoryCreate}'s tool description):
 *
 * <pre>
 * ---
 * name: &lt;short name&gt;
 * description: &lt;one-line description&gt;
 * type: &lt;user | feedback | project | reference&gt;
 * ---
 * &lt;memory content&gt;
 * </pre>
 *
 * <p>A model writes these keys as plain YAML, so values may be bare or quoted. Only those three
 * keys are accepted; anything else is refused naming the key, as {@link FrontMatter} does. A file
 * with no header at all is all content. The {@code name} and {@code description} are not kept: the
 * file's stem is the id and the description is derived from the content on every render.
 */
final class AgentHeader {

  /** The parsed file: the declared type, if any, and the content. */
  record Parsed(Optional<String> type, String content) {}

  private static final Set<String> KEYS = Set.of("name", "description", "type");
  private static final Pattern LINE = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*):(?: (.*))?$");
  private static final Pattern TYPE = Pattern.compile("^[a-z][a-z0-9_.-]*$");

  private AgentHeader() {}

  static Parsed parse(String text) throws FrontMatter.Malformed {
    if (!text.startsWith("---\n")) {
      return new Parsed(Optional.empty(), text.strip());
    }
    var end = text.indexOf("\n---\n", 3);
    if (end < 0) {
      throw new FrontMatter.Malformed("the front matter has no closing '---' fence");
    }
    var lines = text.substring(4, end).split("\n", -1);
    var seen = new HashSet<String>();
    String type = null;
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];
      if (line.isBlank()) {
        continue;
      }
      var m = LINE.matcher(line);
      if (!m.matches()) {
        throw new FrontMatter.Malformed("line " + (i + 2) + ": not a 'key: value' line");
      }
      var key = m.group(1);
      if (!KEYS.contains(key)) {
        throw new FrontMatter.Malformed(
            "line " + (i + 2) + ": key '" + key + "' is not one of name, description, type");
      }
      if (!seen.add(key)) {
        throw new FrontMatter.Malformed("line " + (i + 2) + ": key '" + key + "' appears twice");
      }
      var value = unquote(m.group(2) == null ? "" : m.group(2).strip());
      if (key.equals("type")) {
        if (!TYPE.matcher(value).matches()) {
          throw new FrontMatter.Malformed(
              "line " + (i + 2) + ": 'type' must be a lower-case type id, got '" + value + "'");
        }
        type = value;
      }
    }
    return new Parsed(Optional.ofNullable(type), text.substring(end + 5).strip());
  }

  private static String unquote(String value) {
    if (value.length() >= 2
        && ((value.startsWith("\"") && value.endsWith("\""))
            || (value.startsWith("'") && value.endsWith("'")))) {
      return value.substring(1, value.length() - 1);
    }
    return value;
  }
}
