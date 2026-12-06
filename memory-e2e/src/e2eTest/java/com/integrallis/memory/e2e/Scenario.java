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
package com.integrallis.memory.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One scenario file, as read from YAML. In short:
 *
 * <pre>
 * name:   short-id
 * source: where the case comes from (an issue, a regression, a dataset)
 * story:  the promise it checks, in a sentence a user would recognise
 * blocked: optional; why it cannot run on the shipped server yet (reported as skipped)
 * slow:   optional; why it is slow (real model weights, minutes of inference). Skipped, and
 *         reported as skipped with this reason, unless the run passes -Pe2e.slow=true
 * server:
 *   env:    environment for the server process (${dataDir} is its data directory)
 *   config: /api/v1/config keys and the values they must have, checked at every start
 * principals: optional; actors and their principals-file entries ({@link Principals}); a step
 *         sends an actor's credential with {@code as: <actor>}
 * expectedToFail: optional; a known gap, filed as an issue, that makes the scenario fail at a named
 *         step (see {@link ExpectedFailure}). The scenario still runs; passing fails the build
 * steps:
 *   - remember: {userId: alice, text: ...}
 *     expect: {status: 201}
 *     save: {first: data.id}
 * </pre>
 *
 * <p>The step kinds and the expectations are listed on {@link ScenarioRunner}.
 */
record Scenario(
    Path file,
    String name,
    String source,
    String story,
    Optional<String> blocked,
    Optional<String> slow,
    Map<String, String> env,
    Map<String, String> config,
    List<JsonNode> steps,
    Optional<ExpectedFailure> expectedToFail,
    Principals principals) {

  private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

  static Scenario read(Path file) {
    JsonNode root;
    try {
      root = YAML.readTree(file.toFile());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read scenario " + file, e);
    }
    var name = required(root, "name", file);
    var source = required(root, "source", file);
    var story = required(root, "story", file);
    var blocked = Optional.ofNullable(root.get("blocked")).map(JsonNode::asText);
    var slow = Optional.ofNullable(root.get("slow")).map(JsonNode::asText).map(String::strip);
    if (slow.isPresent() && slow.get().isBlank()) {
      throw new IllegalArgumentException(file + " is marked slow without saying why");
    }
    var server = root.path("server");
    var steps = new ArrayList<JsonNode>();
    root.path("steps").forEach(steps::add);
    if (blocked.isEmpty() && steps.isEmpty()) {
      throw new IllegalArgumentException(file + " has no steps and is not marked blocked");
    }
    return new Scenario(
        file,
        name,
        source,
        story,
        blocked,
        slow,
        strings(server.path("env")),
        strings(server.path("config")),
        List.copyOf(steps),
        ExpectedFailure.read(root.get("expectedToFail"), file),
        Principals.read(root.get("principals"), file));
  }

  private static String required(JsonNode root, String key, Path file) {
    var value = root.path(key).asText("");
    if (value.isBlank()) {
      throw new IllegalArgumentException(file + " must declare '" + key + "'");
    }
    return value.strip();
  }

  private static Map<String, String> strings(JsonNode node) {
    var out = new LinkedHashMap<String, String>();
    node.properties().forEach(e -> out.put(e.getKey(), e.getValue().asText()));
    return out;
  }

  @Override
  public String toString() {
    return name;
  }

  /**
   * Refuses two scenario files sharing a numeric prefix ({@code 12-a.yaml}, {@code 12-b.yaml}): a
   * number names one scenario, and two branches picking the same free number would otherwise both
   * run under it unnoticed.
   *
   * @throws IllegalStateException naming every file of each shared number
   */
  static void requireUniqueNumbers(java.util.List<java.nio.file.Path> files) {
    var byNumber = new java.util.TreeMap<Integer, java.util.List<String>>();
    for (var file : files) {
      var name = file.getFileName().toString();
      var digits = name.replaceFirst("^(\\d+).*$", "$1");
      if (!digits.equals(name)) {
        byNumber
            .computeIfAbsent(Integer.parseInt(digits), k -> new java.util.ArrayList<>())
            .add(name);
      }
    }
    var shared = new java.util.ArrayList<String>();
    byNumber.forEach(
        (number, names) -> {
          if (names.size() > 1) {
            shared.add(number + ": " + String.join(", ", names.stream().sorted().toList()));
          }
        });
    if (!shared.isEmpty()) {
      throw new IllegalStateException(
          "scenario numbers must be unique; shared: " + String.join("; ", shared));
    }
  }
}
