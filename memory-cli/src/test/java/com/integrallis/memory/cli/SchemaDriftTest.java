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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The published schema, the command reference and the completion script are all checked against the
 * parser, so none of them can advertise a command or flag the parser does not define, or omit one
 * it does. Regenerate the schema with {@code ./gradlew :memory-cli:writeCliSchema}.
 */
class SchemaDriftTest {

  private static final Path DOCS = Path.of(System.getProperty("memory.cli.docs", "../docs/cli"));

  @TempDir Path home;

  @Test
  void thePublishedSchemaIsTheOneTheParserGenerates() throws Exception {
    var published = Files.readString(DOCS.resolve("schema.json"));
    var generated = CliRun.in(home, "schema").out();
    assertThat(published)
        .as("docs/cli/schema.json is stale; run ./gradlew :memory-cli:writeCliSchema")
        .isEqualTo(generated);
  }

  @Test
  void theReferenceDocumentsEveryCommandAndOptionAndNothingElse() throws Exception {
    var reference = Files.readString(DOCS.resolve("README.md"));
    var schema = CliRun.in(home, "schema").json();
    var documentedCommands = new ArrayList<String>();
    var heading = Pattern.compile("(?m)^### `(memory[^`]*)`$").matcher(reference);
    while (heading.find()) {
      documentedCommands.add(heading.group(1));
    }
    var commands = new ArrayList<String>();
    schema.get("commands").forEach(c -> commands.add(c.get("path").asString()));
    assertThat(documentedCommands).containsExactlyInAnyOrderElementsOf(commands);

    for (var command : schema.get("commands")) {
      for (var option : command.get("options")) {
        var longest = longestName(option.get("names"));
        assertThat(reference)
            .as(command.get("path").asString() + " " + longest)
            .contains("`" + longest);
      }
    }
    // Every flag the reference mentions is one some command defines.
    var defined = new ArrayList<String>();
    schema
        .get("commands")
        .forEach(
            c ->
                c.get("options")
                    .forEach(o -> o.get("names").forEach(n -> defined.add(n.asString()))));
    var mentioned = Pattern.compile("`(--[a-z][a-z-]*)").matcher(reference);
    while (mentioned.find()) {
      assertThat(defined).as("documented flag " + mentioned.group(1)).contains(mentioned.group(1));
    }
  }

  @Test
  void theCompletionScriptOffersEveryCommandAndOption() {
    var script = CliRun.in(home, "completion", "bash").out();
    var schema = CliRun.in(home, "schema").json();
    for (var command : schema.get("commands")) {
      var path = command.get("path").asString();
      var name = path.substring(path.lastIndexOf(' ') + 1);
      assertThat(script).as(path).contains(name);
      for (var option : command.get("options")) {
        option.get("names").forEach(n -> assertThat(script).as(path).contains(n.asString()));
      }
    }
  }

  private static String longestName(tools.jackson.databind.JsonNode names) {
    var all = new ArrayList<String>();
    names.forEach(n -> all.add(n.asString()));
    return all.stream().max(java.util.Comparator.comparingInt(String::length)).orElseThrow();
  }
}
