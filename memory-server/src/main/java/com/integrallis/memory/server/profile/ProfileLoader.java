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
package com.integrallis.memory.server.profile;

import java.io.StringReader;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;

/**
 * Reads a {@link MemoryProfile} from YAML (#36), strictly: every section must be present, every key
 * must be known, every value must be in range, and a violation names the file and line. An unknown
 * key is a startup failure rather than a shrug, because a profile that silently dropped a setting
 * would behave like the defaults while reading as configured.
 */
public final class ProfileLoader {

  private static final Map<String, List<String>> SECTIONS = new LinkedHashMap<>();

  static {
    SECTIONS.put("admission", List.of("supersede", "may-admit", "may-supersede", "scopes"));
    SECTIONS.put(
        "isolation", List.of("require-agent", "require-session", "agent-private", "grants"));
    SECTIONS.put("validation", List.of("validator", "file-root"));
    SECTIONS.put("events", List.of("enabled"));
    SECTIONS.put("review", List.of("enabled"));
  }

  private ProfileLoader() {}

  /**
   * @param yaml the profile text
   * @param source a name for error messages (the file path)
   * @throws IllegalArgumentException naming {@code source:line} for any violation
   */
  public static MemoryProfile load(String yaml, String source) {
    var root = new Yaml(new LoaderOptions()).compose(new StringReader(yaml));
    if (!(root instanceof MappingNode top)) {
      throw new IllegalArgumentException(source + ": a profile is a mapping of sections");
    }
    var values = new HashMap<String, String>();
    var lines = new HashMap<String, Integer>();
    var seen = new java.util.HashSet<String>();
    for (var tuple : top.getValue()) {
      var key = scalar(tuple.getKeyNode(), source, "");
      var line = line(tuple.getKeyNode());
      if (key.equals("name")) {
        values.put("name", scalar(tuple.getValueNode(), source, "name"));
        lines.put("name", line);
        continue;
      }
      var fields = SECTIONS.get(key);
      if (fields == null) {
        throw new IllegalArgumentException(
            source
                + ":"
                + line
                + ": unknown section '"
                + key
                + "'; expected name and "
                + SECTIONS.keySet());
      }
      if (!(tuple.getValueNode() instanceof MappingNode section)) {
        throw new IllegalArgumentException(
            source + ":" + line + ": section '" + key + "' must be a mapping");
      }
      seen.add(key);
      var present = new java.util.HashSet<String>();
      for (var entry : section.getValue()) {
        var field = scalar(entry.getKeyNode(), source, key);
        var path = key + "." + field;
        if (!fields.contains(field)) {
          throw new IllegalArgumentException(
              source
                  + ":"
                  + line(entry.getKeyNode())
                  + ": unknown key '"
                  + path
                  + "'; "
                  + key
                  + " takes "
                  + fields);
        }
        values.put(path, scalar(entry.getValueNode(), source, path));
        lines.put(path, line(entry.getKeyNode()));
        present.add(field);
      }
      for (var field : fields) {
        if (!present.contains(field)) {
          throw new IllegalArgumentException(
              source + ":" + line + ": section '" + key + "' is missing '" + field + "'");
        }
      }
    }
    if (!values.containsKey("name")) {
      throw new IllegalArgumentException(source + ": missing 'name'");
    }
    for (var section : SECTIONS.keySet()) {
      if (!seen.contains(section)) {
        throw new IllegalArgumentException(source + ": missing section '" + section + "'");
      }
    }
    try {
      return new MemoryProfile(
          values.get("name"),
          bool(values, lines, "admission.supersede", source),
          values.get("admission.may-admit"),
          values.get("admission.may-supersede"),
          values.get("admission.scopes"),
          bool(values, lines, "isolation.require-agent", source),
          bool(values, lines, "isolation.require-session", source),
          bool(values, lines, "isolation.agent-private", source),
          values.get("isolation.grants"),
          checked(values, lines, "validation.validator", source, Set.of("none", "file-citation")),
          values.get("validation.file-root"),
          bool(values, lines, "events.enabled", source),
          bool(values, lines, "review.enabled", source));
    } catch (IllegalArgumentException e) {
      if (e.getMessage() != null && e.getMessage().startsWith(source)) {
        throw e;
      }
      throw new IllegalArgumentException(source + ": " + e.getMessage(), e);
    }
  }

  private static boolean bool(
      Map<String, String> values, Map<String, Integer> lines, String path, String source) {
    var value = values.get(path);
    if (!value.equals("true") && !value.equals("false")) {
      throw new IllegalArgumentException(
          source
              + ":"
              + lines.get(path)
              + ": "
              + path
              + " must be true or false, not '"
              + value
              + "'");
    }
    return Boolean.parseBoolean(value);
  }

  private static String checked(
      Map<String, String> values,
      Map<String, Integer> lines,
      String path,
      String source,
      Set<String> allowed) {
    var value = values.get(path);
    if (!allowed.contains(value)) {
      throw new IllegalArgumentException(
          source
              + ":"
              + lines.get(path)
              + ": "
              + path
              + " is '"
              + value
              + "'; expected one of "
              + allowed);
    }
    return value;
  }

  private static String scalar(Node node, String source, String path) {
    if (!(node instanceof ScalarNode scalar)) {
      throw new IllegalArgumentException(
          source
              + ":"
              + line(node)
              + ": "
              + (path.isEmpty() ? "key" : path)
              + " must be a single value");
    }
    return scalar.getValue();
  }

  private static int line(Node node) {
    return node.getStartMark().getLine() + 1;
  }
}
