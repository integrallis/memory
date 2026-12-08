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
import java.util.Map;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * {@code memory config}: the effective settings, optionally where each came from, and what the
 * selected backend reports about itself.
 */
@Command(
    name = "config",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = {
      "Show the effective settings and what the backend reports about itself.",
      "Reading the configuration never writes: an embedded store that does not exist is reported,"
          + " not created.",
      "An invalid retrieval setting is listed under invalid; it refuses only the commands that"
          + " recall."
    })
final class ConfigCommand extends SubCommand {

  @Option(
      names = "--show-source",
      description = "Also show where each value came from: flag, env, profile or default.")
  boolean showSource;

  @Option(names = "--local", description = "Resolve the settings only; do not contact the backend.")
  boolean local;

  @Override
  CliDocument execute(Invocation invocation) {
    var settings = invocation.settings();
    var fields = new LinkedHashMap<String, Object>();
    fields.put("settings", settings.values());
    if (showSource) {
      fields.put("sources", settings.sources());
    }
    // An invalid retrieval setting refuses only the commands that recall; config names it (#626).
    var invalid = new LinkedHashMap<String, String>();
    settings.invalid().forEach((key, refusal) -> invalid.put(key, refusal.getMessage()));
    if (!invalid.isEmpty()) {
      fields.put("invalid", invalid);
    }
    Map<String, Object> backendFields = null;
    if (!local) {
      backendFields =
          invocation.withBackend(
              backend -> {
                var described = new LinkedHashMap<String, Object>();
                described.put("mode", backend.mode());
                described.put("location", backend.location());
                described.put("reported", backend.reported());
                return described;
              });
      fields.put("backend", backendFields);
    }
    return CliDocument.of("config", fields, human(settings, backendFields));
  }

  private String human(Settings settings, Map<String, Object> backend) {
    var rows = new ArrayList<String[]>();
    settings
        .values()
        .forEach(
            (key, value) -> {
              var shown = value == null ? "-" : value;
              rows.add(
                  new String[] {
                    key, showSource ? shown + "  (" + settings.sources().get(key) + ")" : shown
                  });
            });
    var text = new StringBuilder(CliDocument.columns(rows, ""));
    if (!settings.invalid().isEmpty()) {
      text.append("\n\ninvalid (refuses the commands that recall)\n");
      var invalid = new ArrayList<String[]>();
      settings
          .invalid()
          .forEach((key, refusal) -> invalid.add(new String[] {key, refusal.getMessage()}));
      text.append(CliDocument.columns(invalid, "  "));
    }
    if (backend != null) {
      text.append("\n\nbackend  ")
          .append(backend.get("mode"))
          .append(' ')
          .append(backend.get("location"))
          .append('\n');
      var reported = new ArrayList<String[]>();
      ((Map<?, ?>) backend.get("reported"))
          .forEach(
              (key, value) ->
                  reported.add(
                      new String[] {String.valueOf(key), value == null ? "-" : value.toString()}));
      text.append(CliDocument.columns(reported, "  "));
    }
    return text.toString();
  }
}
