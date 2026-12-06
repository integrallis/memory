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

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The backend {@code memory shell} opened once and lends to every command it runs (#402), with the
 * settings it was opened under.
 *
 * <p>A command line inside the shell resolves its own settings, as a single-shot command does. It
 * runs on the held backend only when those settings name the same backend and principal: a line
 * that names another store, server, tenant, user, agent or token handling is refused rather than
 * run against the shell's backend under the wrong identity. The output format may differ per line.
 *
 * @param backend the open backend; the shell closes it when it exits
 * @param settings the settings the shell resolved and opened it with
 * @param insecureToken whether the shell was given {@code --insecure-token}
 */
record HeldBackend(Backend backend, Settings settings, boolean insecureToken) {

  HeldBackend {
    Objects.requireNonNull(backend, "backend");
    Objects.requireNonNull(settings, "settings");
  }

  /**
   * The held backend, for a command whose invocation resolved {@code lineSettings}.
   *
   * @throws CliException usage when the line names another backend or principal than the shell's
   */
  Backend lend(Settings lineSettings, boolean lineInsecureToken) {
    if (!identity(lineSettings).equals(identity(settings)) || lineInsecureToken != insecureToken) {
      throw CliException.usage(
          "the shell is open on "
              + backend.location()
              + " as "
              + settings.values().get("principal")
              + "; --store, --server, --profile, --tenant, --user, --agent and --insecure-token"
              + " cannot change that inside the shell: exit and start it again with them");
    }
    return backend;
  }

  /** What selects the backend and the principal: every resolved value but the output format. */
  private static Map<String, String> identity(Settings settings) {
    var values = new HashMap<String, String>(settings.values());
    values.remove("output");
    values.remove("profile");
    return values;
  }
}
