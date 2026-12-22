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
package com.integrallis.memory.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.core.validation.FileCitationValidator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Runs the frozen #25 citation protocol against independently labelled published code states. */
public final class CitationValidationSweep {
  private static final ObjectMapper JSON =
      new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
  private static final Instant AT = Instant.parse("2026-12-22T00:00:00Z");

  private CitationValidationSweep() {}

  /**
   * Evaluates every prepared case; a mismatch is retained, while invalid inputs abort publication.
   *
   * @param args corpus JSON, snapshot root, new output JSON
   * @throws IOException if evidence cannot be read or written
   */
  public static void main(String[] args) throws IOException {
    if (args.length != 3) {
      throw new IllegalArgumentException("expected corpus JSON, snapshot root, output JSON");
    }
    Path corpus = Path.of(args[0]);
    Path root = Path.of(args[1]).toRealPath();
    Path output = Path.of(args[2]);
    if (Files.exists(output)) {
      throw new IllegalArgumentException("refusing to overwrite existing observations");
    }
    byte[] bytes = Files.readAllBytes(corpus);
    JsonNode input = JSON.readTree(bytes);
    if (!"memory-citation-corpus-v1".equals(input.path("schema").asText())
        || !input.path("dataset").isObject()
        || !input.path("cases").isArray()
        || input.path("cases").isEmpty()) {
      throw new IllegalArgumentException("invalid or empty citation corpus");
    }
    // Validate the entire corpus before running the first case. A bad tail cannot leave a
    // deceptively complete-looking result for a prefix of the requested experiment.
    var ids = new HashSet<String>();
    for (JsonNode item : input.path("cases")) {
      String id = required(item, "id");
      if (!ids.add(id)) throw new IllegalArgumentException("duplicate case: " + id);
      Validation.Outcome.valueOf(required(item, "expected"));
      required(item, "text");
      required(item, "arm");
      if (!item.path("line").canConvertToInt() || item.path("line").asInt() < 1) {
        throw new IllegalArgumentException("invalid citation line: " + id);
      }
      verifySource(root, item);
    }
    var validator = new FileCitationValidator(root);
    var confusion = new LinkedHashMap<String, Map<String, Integer>>();
    for (var expected : Validation.Outcome.values()) {
      var row = new LinkedHashMap<String, Integer>();
      for (var observed : Validation.Outcome.values()) row.put(observed.name(), 0);
      confusion.put(expected.name(), row);
    }
    var observations = new ArrayList<Map<String, Object>>();
    int mismatches = 0;
    int resolvableHits = 0;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(300);
    for (JsonNode item : input.path("cases")) {
      if (System.nanoTime() > deadline)
        throw new IllegalStateException("evaluation budget exceeded");
      String expected = required(item, "expected");
      var record =
          MemoryRecord.create(
              required(item, "id"),
              MemoryScope.of("qualification", "citations"),
              MemoryType.SEMANTIC,
              "Published source citation",
              Map.of(
                  "citation.path", required(item, "path"),
                  "citation.lines", Integer.toString(item.path("line").asInt()),
                  "citation.text", required(item, "text")),
              AT);
      String observed = validator.validate(record, AT).outcome().name();
      confusion.get(expected).merge(observed, 1, Integer::sum);
      if (!observed.equals(expected)) mismatches++;
      else if (!observed.equals("UNRESOLVABLE")) resolvableHits++;
      var row = new LinkedHashMap<String, Object>();
      for (String key :
          new String[] {
            "id", "arm", "instanceId", "repository", "baseCommit", "path", "expected"
          }) {
        row.put(key, required(item, key));
      }
      row.put("line", item.path("line").asInt());
      row.put(
          "sourceSha256",
          item.path("sourceSha256").isNull() ? null : required(item, "sourceSha256"));
      row.put("citationSha256", sha256(required(item, "text").getBytes(StandardCharsets.UTF_8)));
      row.put("observed", observed);
      observations.add(row);
    }
    // Verify source hashes again after execution, excluding concurrent source changes from
    // evidence.
    for (JsonNode item : input.path("cases")) verifySource(root, item);
    var result = new LinkedHashMap<String, Object>();
    result.put("schema", "memory-citation-validation-v1");
    result.put("corpusSha256", sha256(bytes));
    result.put("dataset", input.path("dataset"));
    result.put("validator", validator.id());
    result.put("sourceCommit", System.getProperty("citation.commit", "unrecorded"));
    result.put(
        "runtime",
        Map.of(
            "javaVersion", System.getProperty("java.version"),
            "vm", System.getProperty("java.vm.name"),
            "vmVersion", System.getProperty("java.vm.version"),
            "os", System.getProperty("os.name"),
            "architecture", System.getProperty("os.arch")));
    result.put("cases", observations);
    result.put("confusion", confusion);
    result.put("resolvableHits", resolvableHits);
    result.put("mismatches", mismatches);
    Files.writeString(output, JSON.writeValueAsString(result) + "\n");
  }

  private static void verifySource(Path root, JsonNode item) throws IOException {
    Path relative = Path.of(required(item, "path"));
    Path path = root.resolve(relative).normalize();
    if (relative.isAbsolute() || !path.startsWith(root)) {
      throw new IllegalArgumentException("source path leaves snapshot root");
    }
    if (!item.has("sourceSha256")) throw new IllegalArgumentException("missing source hash");
    if (item.path("sourceSha256").isNull()) {
      if (Files.exists(path))
        throw new IllegalArgumentException("source must be absent: " + item.path("id"));
      return;
    }
    if (!path.toRealPath().startsWith(root) || !Files.isRegularFile(path)) {
      throw new IllegalArgumentException("invalid source path");
    }
    if (!sha256(Files.readAllBytes(path)).equals(required(item, "sourceSha256"))) {
      throw new IllegalArgumentException("source hash mismatch: " + item.path("id"));
    }
  }

  private static String required(JsonNode item, String field) {
    JsonNode value = item.get(field);
    if (value == null || !value.isTextual() || value.asText().isBlank()) {
      throw new IllegalArgumentException("missing string: " + field);
    }
    return value.asText();
  }

  private static String sha256(byte[] bytes) {
    try {
      return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
