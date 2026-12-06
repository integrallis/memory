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
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/** {@code memory profile}: named connection and retrieval settings. */
@Command(
    name = "profile",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = {
      "Named connection settings: a backend (--store or --server), an identity (--tenant,"
          + " --user, --agent) and retrieval settings (--fusion, --rerank,"
          + " --rerank-difficulty-gate, --intent-gate).",
      "Profiles are files under $MEMORY_HOME/profiles, readable by their owner only."
    },
    subcommands = {
      ProfileCommand.Create.class,
      ProfileCommand.Use.class,
      ProfileCommand.ListProfiles.class,
      ProfileCommand.Show.class
    })
final class ProfileCommand implements Callable<Integer> {

  @Spec CommandSpec spec;

  /** {@code memory profile} alone is incomplete. */
  @Override
  public Integer call() {
    throw new CommandLine.ParameterException(
        spec.commandLine(), "a profile subcommand is required: create, use, list or show");
  }

  /**
   * {@code memory profile create NAME}: saves the connection and retrieval flags given on this
   * command line.
   */
  @Command(
      name = "create",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Save the connection and retrieval flags given on this command line (--store or"
            + " --server, --tenant, --user, --agent, --fusion, --rerank, --rerank-difficulty-gate,"
            + " --intent-gate) as a profile.",
        "Flags not given are not saved; they resolve as usual when the profile is used."
      })
  static final class Create extends SubCommand {

    @Parameters(index = "0", paramLabel = "NAME", description = "The profile's name.")
    String name;

    @Option(names = "--force", description = "Replace a profile that already exists.")
    boolean force;

    @Override
    CliDocument execute(Invocation invocation) {
      var profiles = invocation.profiles();
      Profiles.requireName(name);
      var settings = invocation.flags().connection();
      if (settings.containsKey("store") && settings.containsKey("server")) {
        throw CliException.usage(
            "--store and --server name two backends; a profile holds one of them");
      }
      settings.computeIfPresent("store", (key, value) -> Settings.absoluteStore(value).toString());
      settings.computeIfPresent("server", (key, value) -> Settings.serverUrl(value).toString());
      for (var key : List.of("tenant", "user", "agent")) {
        if (settings.containsKey(key) && settings.get(key).isBlank()) {
          throw CliException.usage("--" + key + " must not be blank");
        }
      }
      var retrieval = invocation.flags().retrieval();
      var sources = new java.util.HashMap<String, String>();
      retrieval.keySet().forEach(key -> sources.put(key, "flag"));
      // Each value checked and normalised; how they combine is checked where they are used.
      RetrievalOptions.validate(retrieval, sources, false);
      settings.putAll(retrieval);
      profiles.write(name, settings, force);
      return document(profiles, name, settings);
    }
  }

  /** {@code memory profile use NAME}: makes a profile current. */
  @Command(
      name = "use",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description =
          "Make a profile the current one, used when neither --profile nor MEMORY_PROFILE"
              + " names one.")
  static final class Use extends SubCommand {

    @Parameters(index = "0", paramLabel = "NAME", description = "The profile's name.")
    String name;

    @Override
    CliDocument execute(Invocation invocation) {
      var profiles = invocation.profiles();
      profiles.use(name);
      return document(profiles, name, profiles.read(name));
    }
  }

  /** {@code memory profile list}: every profile, one item each. */
  @Command(
      name = "list",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = "List the profiles; the current one is marked.")
  static final class ListProfiles extends SubCommand {

    @Override
    CliDocument execute(Invocation invocation) {
      var profiles = invocation.profiles();
      var current = profiles.current().orElse(null);
      var items = new ArrayList<Map<String, Object>>();
      var rows = new ArrayList<String[]>();
      for (var name : profiles.names()) {
        var settings = profiles.read(name);
        var item = new LinkedHashMap<String, Object>();
        item.put("name", name);
        item.put("current", name.equals(current));
        item.put("settings", settings);
        items.add(item);
        rows.add(new String[] {(name.equals(current) ? "* " : "  ") + name, summary(settings)});
      }
      var human = rows.isEmpty() ? "" : CliDocument.columns(rows, "");
      return CliDocument.list("profiles", "profile", items, human);
    }
  }

  /** {@code memory profile show [NAME]}: one profile, the current one by default. */
  @Command(
      name = "show",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = "Show a profile; the current one when no name is given.")
  static final class Show extends SubCommand {

    @Parameters(
        index = "0",
        arity = "0..1",
        paramLabel = "NAME",
        description = "The profile's name; default the current profile.")
    String name;

    @Override
    CliDocument execute(Invocation invocation) {
      var profiles = invocation.profiles();
      var shown =
          name != null
              ? name
              : profiles
                  .current()
                  .orElseThrow(
                      () ->
                          CliException.notFound(
                              "no current profile; name one, or choose one with 'memory profile"
                                  + " use'"));
      return document(profiles, shown, profiles.read(shown));
    }
  }

  private static CliDocument document(
      Profiles profiles, String name, SortedMap<String, String> settings) {
    var current = name.equals(profiles.current().orElse(null));
    var fields = new LinkedHashMap<String, Object>();
    fields.put("name", name);
    fields.put("current", current);
    fields.put("file", profiles.fileOf(name).toString());
    fields.put("settings", new TreeMap<>(settings));
    var rows = new ArrayList<String[]>();
    settings.forEach((key, value) -> rows.add(new String[] {key, value}));
    var human =
        "profile "
            + name
            + (current ? " (current)" : "")
            + "\n"
            + (rows.isEmpty() ? "  (no settings)" : CliDocument.columns(rows, "  "))
            + "\nfile    "
            + profiles.fileOf(name);
    return CliDocument.of("profile", fields, human);
  }

  private static String summary(SortedMap<String, String> settings) {
    var parts = new ArrayList<String>();
    settings.forEach((key, value) -> parts.add(key + "=" + value));
    return String.join(" ", parts);
  }
}
