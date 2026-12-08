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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.OptionSpec;

/**
 * {@code memory schema}: the commands, options, output formats, exit codes and environment
 * variables, generated from the parser itself. The published copy in {@code docs/cli/schema.json}
 * is compared to this output by a test, so documentation cannot drift from the parser.
 */
@Command(
    name = "schema",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = {
      "Print the machine-readable command schema, generated from the parser.",
      "With -o human the schema is printed as JSON."
    })
final class SchemaCommand extends SubCommand {

  @Override
  CliDocument execute(Invocation invocation) {
    var fields = generate(spec.root().commandLine());
    // A schema is data, so its human form is its JSON form.
    return CliDocument.of("schema", fields, CliDocument.of("schema", fields, "").json());
  }

  /**
   * The schema's fields: output formats, exit codes, environment variables and every command, in
   * the parser's order.
   *
   * @param root the root command line
   * @return the fields, ready to serialize
   */
  static Map<String, Object> generate(CommandLine root) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("outputFormats", OutputFormat.labels());
    var codes = new ArrayList<Map<String, Object>>();
    for (var code : ExitCode.values()) {
      var entry = new LinkedHashMap<String, Object>();
      entry.put("code", code.code());
      entry.put("name", code.name());
      entry.put("meaning", code.meaning());
      codes.add(entry);
    }
    fields.put("exitCodes", codes);
    var environment = new ArrayList<Map<String, Object>>();
    environment.add(
        variable(CliEnvironment.HOME_VARIABLE, "home directory: profiles, default store"));
    environment.add(variable(Settings.PROFILE_VARIABLE, "--profile"));
    Settings.VARIABLES.forEach(
        (key, name) -> environment.add(variable(name, key.equals("output") ? "-o" : "--" + key)));
    // A retrieval setting with no flag (the reranker model and over-fetch, #626) names its profile
    // key instead.
    RetrievalOptions.VARIABLES.forEach(
        (key, name) ->
            environment.add(
                variable(
                    name,
                    RetrievalOptions.FLAGS.getOrDefault(
                        key, "embedded recall: profile key " + key))));
    environment.add(
        variable(
            ServerToken.TOKEN_VARIABLE,
            "remote: the server's API token, sent as Authorization: Bearer (else "
                + ServerToken.FILE_VARIABLE
                + ", $MEMORY_HOME/"
                + ServerToken.FILE_NAME
                + ", ~/.memory/"
                + ServerToken.FILE_NAME
                + ", the last two to a loopback server only)"));
    environment.add(
        variable(
            ServerToken.FILE_VARIABLE,
            "remote: a file holding the server's API token, such as its <data-dir>/token"));
    environment.add(
        variable(
            EmbeddedBackend.ERASURE_CREDENTIAL,
            "erase: the credential shown to the erasure authority (remote: X-Erasure-Credential)"));
    environment.add(
        variable(
            RemoteBackend.TRUST_CREDENTIAL,
            "remote remember, update and import: the trust credential, sent as"
                + " X-Trust-Credential"));
    EmbeddedBackend.POLICY_VARIABLES.forEach((name, sets) -> environment.add(variable(name, sets)));
    fields.put("environment", environment);
    var commands = new ArrayList<Map<String, Object>>();
    collect(root, commands);
    fields.put("commands", commands);
    return fields;
  }

  private static Map<String, Object> variable(String name, String setting) {
    var entry = new LinkedHashMap<String, Object>();
    entry.put("name", name);
    entry.put("sets", setting);
    return entry;
  }

  private static void collect(CommandLine line, List<Map<String, Object>> into) {
    var spec = line.getCommandSpec();
    var command = new LinkedHashMap<String, Object>();
    command.put("path", spec.qualifiedName(" "));
    command.put("description", String.join(" ", spec.usageMessage().description()));
    var options = new ArrayList<Map<String, Object>>();
    for (var option : spec.options()) {
      if (!option.inherited()) {
        options.add(option(option));
      }
    }
    command.put("options", options);
    var parameters = new ArrayList<Map<String, Object>>();
    for (var parameter : spec.positionalParameters()) {
      var entry = new LinkedHashMap<String, Object>();
      entry.put("label", parameter.paramLabel());
      entry.put("index", parameter.index().toString());
      entry.put("required", parameter.arity().min() > 0);
      putCandidates(entry, parameter);
      entry.put("description", String.join(" ", parameter.description()));
      parameters.add(entry);
    }
    command.put("parameters", parameters);
    var subcommands = new ArrayList<String>();
    line.getSubcommands().keySet().forEach(subcommands::add);
    command.put("subcommands", subcommands);
    into.add(command);
    line.getSubcommands().values().stream().distinct().forEach(sub -> collect(sub, into));
  }

  private static Map<String, Object> option(OptionSpec option) {
    var entry = new LinkedHashMap<String, Object>();
    entry.put("names", List.of(option.names()));
    entry.put("global", option.scopeType() == CommandLine.ScopeType.INHERIT);
    entry.put("takesValue", option.arity().max() > 0);
    if (option.arity().max() > 0) {
      entry.put("label", option.paramLabel());
      // An optional value (arity 0..1, --rerank) takes a value without needing one (#626).
      entry.put("valueRequired", option.arity().min() > 0);
    }
    putCandidates(entry, option);
    entry.put("description", String.join(" ", option.description()));
    return entry;
  }

  private static void putCandidates(Map<String, Object> entry, ArgSpec arg) {
    if (arg.completionCandidates() != null) {
      var candidates = new ArrayList<String>();
      arg.completionCandidates().forEach(candidates::add);
      entry.put("values", candidates);
    }
  }
}
