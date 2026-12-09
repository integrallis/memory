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
 * Reads a {@link MemoryProfile} from YAML (#36), strictly: every policy section must be present, a
 * section that is present must carry every key, every key must be known, every value must be in
 * range, and a violation names the file and line. The retrieval, dreaming and surfaces sections are
 * optional; one left out leaves its {@code memory.server.*} properties in force. An unknown key is
 * a startup failure rather than a shrug, because a profile that silently dropped a setting would
 * behave like the defaults while reading as configured.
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
    SECTIONS.put(
        "retrieval",
        List.of("mode", "graph-hops", "narrate-expansion", "recency", "source-channel", "fusion"));
    SECTIONS.put(
        "dreaming",
        List.of("every-turns", "every-admissions", "on-session-end", "schedule", "stages"));
    SECTIONS.put("surfaces", List.of("tools", "projection"));
    // #85: per-type decay. Optional, like retrieval, dreaming and surfaces, so every profile
    // written before it still loads, meaning what it meant: no decay.
    SECTIONS.put("lifecycle", List.of("decay"));
  }

  /**
   * Keys a section may leave out (#39), each with the value it then has. Added after profiles were
   * written, so a profile written before them loads and means what it did.
   */
  private static final Map<String, String> OPTIONAL_KEYS =
      Map.of(
          "admission.supersede-types",
          "",
          "retrieval.temporal-window",
          "false",
          "retrieval.entity-boost",
          "false",
          "retrieval.trust-quota",
          "1.0");

  /**
   * The sections a profile may leave out (#36): their {@code memory.server.*} properties then
   * apply, so a profile written before the sections existed loads and means what it did. A section
   * that is present must still carry every key. {@code lifecycle} (#85) is optional too: left out,
   * the profile sets no per-type decay.
   */
  private static final Set<String> OPTIONAL =
      Set.of("retrieval", "dreaming", "surfaces", "lifecycle");

  /**
   * The profiles shipped as resources under {@code profiles/<name>.yml} (#41), in the order the
   * segment analysis lists them. Each file documents the evidence behind every setting.
   */
  public static final List<String> BUNDLED = List.of("swe", "harness", "enterprise", "assistant");

  private ProfileLoader() {}

  /**
   * What {@code memory.server.profile} names: a shipped profile by its name, or otherwise a file. A
   * shipped name always means the shipped file, so a file of the same name in the working directory
   * is not consulted; load it by a path that is not a bare name ({@code ./swe}).
   *
   * @param nameOrPath a name in {@link #BUNDLED}, or a path to a profile file
   * @throws IllegalArgumentException when it is neither, naming the shipped profiles
   * @throws java.io.IOException when the file exists and cannot be read
   */
  public static MemoryProfile resolve(String nameOrPath) throws java.io.IOException {
    var value = nameOrPath.trim();
    if (BUNDLED.contains(value)) {
      var resource = "profiles/" + value + ".yml";
      try (var in = ProfileLoader.class.getClassLoader().getResourceAsStream(resource)) {
        if (in == null) {
          throw new IllegalStateException(
              "shipped profile " + resource + " is not on the classpath");
        }
        return load(
            new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8),
            "classpath:" + resource);
      }
    }
    var path = java.nio.file.Path.of(value);
    if (!java.nio.file.Files.isRegularFile(path)) {
      throw new IllegalArgumentException(
          "memory.server.profile '"
              + value
              + "' is neither a shipped profile ("
              + String.join(", ", BUNDLED)
              + ") nor a file");
    }
    return load(java.nio.file.Files.readString(path), path.toString());
  }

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
        if (!fields.contains(field) && !OPTIONAL_KEYS.containsKey(path)) {
          throw new IllegalArgumentException(
              source
                  + ":"
                  + line(entry.getKeyNode())
                  + ": unknown key '"
                  + path
                  + "'; "
                  + key
                  + " takes "
                  + fields
                  + optionalIn(key));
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
      if (!seen.contains(section) && !OPTIONAL.contains(section)) {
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
          checked(values, lines, "validation.validator", source, MemoryProfile.VALIDATORS),
          values.get("validation.file-root"),
          bool(values, lines, "events.enabled", source),
          bool(values, lines, "review.enabled", source),
          values.getOrDefault("admission.supersede-types", ""),
          seen.contains("retrieval")
              ? java.util.Optional.of(retrieval(values, lines, source))
              : java.util.Optional.empty(),
          seen.contains("dreaming")
              ? java.util.Optional.of(dreaming(values, lines, source))
              : java.util.Optional.empty(),
          seen.contains("surfaces")
              ? java.util.Optional.of(
                  new MemoryProfile.Surfaces(
                      bool(values, lines, "surfaces.tools", source),
                      bool(values, lines, "surfaces.projection", source)))
              : java.util.Optional.empty(),
          decay(values, lines, source));
    } catch (IllegalArgumentException e) {
      if (e.getMessage() != null && e.getMessage().startsWith(source)) {
        throw e;
      }
      throw new IllegalArgumentException(source + ": " + e.getMessage(), e);
    }
  }

  /** The optional keys of a section, for the unknown-key message; empty when it has none. */
  private static String optionalIn(String section) {
    var optional =
        OPTIONAL_KEYS.keySet().stream()
            .filter(path -> path.startsWith(section + "."))
            .map(path -> path.substring(section.length() + 1))
            .sorted()
            .toList();
    return optional.isEmpty() ? "" : " and optionally " + optional;
  }

  private static MemoryProfile.Retrieval retrieval(
      Map<String, String> values, Map<String, Integer> lines, String source) {
    var mode = checked(values, lines, "retrieval.mode", source, MemoryProfile.Retrieval.MODES);
    var hops = integer(values, lines, "retrieval.graph-hops", source);
    var narrate = bool(values, lines, "retrieval.narrate-expansion", source);
    var sourceChannel = bool(values, lines, "retrieval.source-channel", source);
    var fusion =
        checked(values, lines, "retrieval.fusion", source, MemoryProfile.Retrieval.FUSIONS);
    // #68 and #71: optional keys, off when left out.
    var temporalWindow =
        values.containsKey("retrieval.temporal-window")
            && bool(values, lines, "retrieval.temporal-window", source);
    var entityBoost =
        values.containsKey("retrieval.entity-boost")
            && bool(values, lines, "retrieval.entity-boost", source);
    // #390: optional, off (1.0) when left out.
    var trustQuota =
        values.containsKey("retrieval.trust-quota")
            ? fraction(values, lines, "retrieval.trust-quota", source)
            : 1.0;
    return at(
        lines,
        "retrieval.mode",
        source,
        () ->
            new MemoryProfile.Retrieval(
                mode,
                hops,
                narrate,
                values.get("retrieval.recency"),
                sourceChannel,
                fusion,
                temporalWindow,
                entityBoost,
                trustQuota));
  }

  private static MemoryProfile.Dreaming dreaming(
      Map<String, String> values, Map<String, Integer> lines, String source) {
    var turns = integer(values, lines, "dreaming.every-turns", source);
    var admissions = integer(values, lines, "dreaming.every-admissions", source);
    var onSessionEnd = bool(values, lines, "dreaming.on-session-end", source);
    return at(
        lines,
        "dreaming.every-turns",
        source,
        () ->
            new MemoryProfile.Dreaming(
                turns,
                admissions,
                onSessionEnd,
                values.get("dreaming.schedule"),
                MemoryProfile.Dreaming.stageList(values.get("dreaming.stages"))));
  }

  /** Builds a section, naming the section's first line when its own checks refuse a value. */
  private static <T> T at(
      Map<String, Integer> lines,
      String path,
      String source,
      java.util.function.Supplier<T> build) {
    try {
      return build.get();
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(source + ":" + lines.get(path) + ": " + e.getMessage(), e);
    }
  }

  /** A number at {@code path}; the record's own check refuses one outside [0, 1]. */
  private static double fraction(
      Map<String, String> values, Map<String, Integer> lines, String path, String source) {
    var value = values.get(path);
    try {
      return Double.parseDouble(value.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          source + ":" + lines.get(path) + ": " + path + " must be a number, not '" + value + "'",
          e);
    }
  }

  private static int integer(
      Map<String, String> values, Map<String, Integer> lines, String path, String source) {
    var value = values.get(path);
    try {
      return Integer.parseInt(value.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          source
              + ":"
              + lines.get(path)
              + ": "
              + path
              + " must be a whole number, not '"
              + value
              + "'",
          e);
    }
  }

  /** {@code lifecycle.decay}, empty when the section is absent; refused with its line otherwise. */
  private static String decay(
      Map<String, String> values, Map<String, Integer> lines, String source) {
    var value = values.getOrDefault("lifecycle.decay", "");
    try {
      return com.integrallis.memory.core.types.TypeDecay.parse(value).describe();
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          source + ":" + lines.get("lifecycle.decay") + ": lifecycle.decay: " + e.getMessage(), e);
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
