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
import tools.jackson.databind.json.JsonMapper;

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

  /**
   * #626 item 2: {@code takesValue} alone said {@code --rerank} needs a value, though its value is
   * optional ({@code arity = "0..1"}). Every option that takes a value also says whether it needs
   * one, as its arity does.
   */
  @Test
  void anOptionalValueIsReportedAsOptional() throws Exception {
    var schema = CliRun.in(home, "schema").json();
    var root = schema.get("commands").get(0);
    for (var option : root.get("options")) {
      var name = option.get("names").get(0).asString();
      if (option.get("takesValue").asBoolean()) {
        assertThat(option.has("valueRequired")).as(name).isTrue();
      } else {
        assertThat(option.has("valueRequired")).as(name).isFalse();
      }
      if (name.equals("--rerank")) {
        assertThat(option.get("valueRequired").asBoolean()).as(name).isFalse();
      }
      if (name.equals("--fusion")) {
        assertThat(option.get("valueRequired").asBoolean()).as(name).isTrue();
      }
    }
  }

  /** #626 item 2, help text approved by the owner on 2026-12-08, verbatim. */
  @Test
  void theApprovedHelpTextIsPublished() throws Exception {
    var schema = CliRun.in(home, "schema").json();
    String rerank = null;
    String config = null;
    for (var command : schema.get("commands")) {
      if (command.get("path").asString().equals("memory config")) {
        config = command.get("description").asString();
      }
      for (var option : command.get("options")) {
        if (option.get("names").get(0).asString().equals("--rerank") && rerank == null) {
          rerank = option.get("description").asString();
        }
      }
    }
    assertThat(rerank)
        .endsWith(
            "The native memory binary refuses it (exit 1) on commands that recall; use the JVM"
                + " build.");
    assertThat(config)
        .contains(
            "An invalid retrieval setting is listed under invalid; it refuses only the commands"
                + " that recall.");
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

  /**
   * The exit codes are published three times: the enum (and the help footer built from it), the
   * schema, and the reference's table. All three must list the same codes under the same names, in
   * the same order, so a script reading any one of them branches on what the CLI actually returns.
   */
  @Test
  void theExitCodesAgreeAcrossTheEnumTheSchemaAndTheReference() throws Exception {
    var expected = new ArrayList<String>();
    for (var code : ExitCode.values()) {
      expected.add(code.code() + " " + code.name());
    }

    var schema = new ArrayList<String>();
    JsonMapper.builder()
        .build()
        .readTree(Files.readString(DOCS.resolve("schema.json")))
        .get("exitCodes")
        .forEach(c -> schema.add(c.get("code").asInt() + " " + c.get("name").asString()));
    assertThat(schema).as("docs/cli/schema.json exitCodes").isEqualTo(expected);

    var reference = Files.readString(DOCS.resolve("README.md"));
    var start = reference.indexOf("\n## Exit codes\n");
    assertThat(start).as("the reference has an Exit codes section").isNotNegative();
    var end = reference.indexOf("\n## ", start + 1);
    var section = reference.substring(start, end < 0 ? reference.length() : end);
    var table = new ArrayList<String>();
    var row = Pattern.compile("(?m)^\\| (\\d+) \\| `([A-Z_]+)` \\|").matcher(section);
    while (row.find()) {
      table.add(row.group(1) + " " + row.group(2));
    }
    assertThat(table).as("docs/cli/README.md exit-code table").isEqualTo(expected);

    var help = CliRun.in(home, "--help").out();
    for (var code : ExitCode.values()) {
      assertThat(help).as("help footer").contains("  " + code.code() + "  " + code.meaning());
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
