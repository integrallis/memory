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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CitationValidationSweepTest {
  @TempDir Path directory;
  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void executesTheShippedValidatorAndReportsEveryLabelledOutcome() throws Exception {
    Path corpus = corpus();
    Path output = directory.resolve("result.json");
    CitationValidationSweep.main(
        new String[] {corpus.toString(), directory.toString(), output.toString()});
    var result = JSON.readTree(output.toFile());
    assertThat(result.path("schema").asText()).isEqualTo("memory-citation-validation-v1");
    assertThat(result.path("cases").size()).isEqualTo(3);
    for (String label : List.of("CONFIRMED", "REFUTED", "UNRESOLVABLE")) {
      assertThat(result.path("confusion").path(label).path(label).asInt()).isEqualTo(1);
    }
    assertThat(result.path("resolvableHits").asInt()).isEqualTo(2);
    assertThat(result.path("mismatches").asInt()).isZero();
    assertThat(result.toString()).doesNotContain("original source statement");
  }

  @Test
  void retainsWrongPredictionsAsFailuresInsteadOfDroppingThem() throws Exception {
    Path corpus = corpus();
    var input = JSON.readTree(corpus.toFile());
    ((com.fasterxml.jackson.databind.node.ObjectNode) input.path("cases").get(0))
        .put("expected", "REFUTED");
    JSON.writeValue(corpus.toFile(), input);
    Path output = directory.resolve("result.json");
    CitationValidationSweep.main(
        new String[] {corpus.toString(), directory.toString(), output.toString()});
    var result = JSON.readTree(output.toFile());
    assertThat(result.path("cases").size()).isEqualTo(3);
    assertThat(result.path("mismatches").asInt()).isEqualTo(1);
    assertThat(result.path("confusion").path("REFUTED").path("CONFIRMED").asInt()).isEqualTo(1);
  }

  @Test
  void refusesChangedInputAndNeverPublishesAPartialResult() throws Exception {
    Path corpus = corpus();
    Files.writeString(directory.resolve("before.txt"), "changed source\n");
    Path output = directory.resolve("result.json");
    assertThatThrownBy(
            () ->
                CitationValidationSweep.main(
                    new String[] {corpus.toString(), directory.toString(), output.toString()}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("source hash");
    assertThat(output).doesNotExist();
  }

  @Test
  void refusesDuplicateCasesAndUnexpectedlyAvailableSources() throws Exception {
    Path corpus = corpus();
    var input = JSON.readTree(corpus.toFile());
    ((com.fasterxml.jackson.databind.node.ArrayNode) input.path("cases"))
        .add(input.path("cases").get(0).deepCopy());
    JSON.writeValue(corpus.toFile(), input);
    Path output = directory.resolve("result.json");
    assertThatThrownBy(
            () ->
                CitationValidationSweep.main(
                    new String[] {corpus.toString(), directory.toString(), output.toString()}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("duplicate");
    assertThat(output).doesNotExist();
    Path valid = corpus();
    Files.writeString(directory.resolve("missing.txt"), "original source statement\n");
    assertThatThrownBy(
            () ->
                CitationValidationSweep.main(
                    new String[] {valid.toString(), directory.toString(), output.toString()}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("absent");
    assertThat(output).doesNotExist();
  }

  private Path corpus() throws Exception {
    Files.writeString(directory.resolve("before.txt"), "original source statement\n");
    Files.writeString(directory.resolve("after.txt"), "replacement source statement\n");
    var cases = new ArrayList<Map<String, Object>>();
    String[] names = {"before.txt", "after.txt", "missing.txt"};
    String[] labels = {"CONFIRMED", "REFUTED", "UNRESOLVABLE"};
    for (int i = 0; i < names.length; i++) {
      var item = new LinkedHashMap<String, Object>();
      item.put("id", "sample-" + i);
      item.put("arm", i == 0 ? "original" : i == 1 ? "patched" : "unavailable");
      item.put("instanceId", "published-case");
      item.put("repository", "example/source");
      item.put("baseCommit", "0".repeat(40));
      item.put("path", names[i]);
      item.put("line", 1);
      item.put("text", "original source statement");
      item.put("expected", labels[i]);
      item.put(
          "sourceSha256",
          i == 2
              ? null
              : HexFormat.of()
                  .formatHex(
                      MessageDigest.getInstance("SHA-256")
                          .digest(Files.readAllBytes(directory.resolve(names[i])))));
      cases.add(item);
    }
    Path corpus = directory.resolve("corpus.json");
    JSON.writeValue(
        corpus.toFile(),
        Map.of(
            "schema",
            "memory-citation-corpus-v1",
            "dataset",
            Map.of(
                "repository",
                "published/source",
                "revision",
                "0".repeat(40),
                "sha256",
                "0".repeat(64)),
            "cases",
            cases));
    return corpus;
  }
}
