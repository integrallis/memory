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
 * settings and global options it was opened under.
 *
 * <p>A command line inside the shell takes the shell's global options ({@code --store}, {@code
 * --server}, {@code --profile}, {@code --tenant}, {@code --user}, {@code --agent}, {@code
 * --output}, {@code --insecure-token}, and #468's {@code --fusion}, {@code --rerank}, {@code
 * --rerank-difficulty-gate} and {@code --intent-gate}) as its defaults; an option typed on the line
 * overrides them. The line runs on the held backend only when its resolved settings name the same
 * backend, principal and retrieval settings: a line that selects another store, server, tenant,
 * user, agent, token handling or retrieval setting is refused rather than run against a backend
 * opened under other settings. The output format may differ per line.
 *
 * @param backend the open backend; the shell closes it when it exits
 * @param settings the settings the shell resolved and opened it with
 * @param flags the global options the shell was started with
 * @param memoryIds completion hints belonging only to this session
 */
record HeldBackend(
    Backend backend, Settings settings, Settings.Flags flags, ShellMemoryIds memoryIds) {

  HeldBackend(Backend backend, Settings settings, Settings.Flags flags) {
    this(backend, settings, flags, new ShellMemoryIds());
  }

  HeldBackend {
    Objects.requireNonNull(backend, "backend");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(flags, "flags");
    Objects.requireNonNull(memoryIds, "memoryIds");
  }

  /**
   * The global options a line runs with: each one typed on the line, else the shell's.
   *
   * @param typed the options typed on the line
   * @return the options to resolve the line's settings from
   */
  Settings.Flags inherit(Settings.Flags typed) {
    return new Settings.Flags(
        typed.profile() != null ? typed.profile() : flags.profile(),
        typed.store() != null ? typed.store() : flags.store(),
        typed.server() != null ? typed.server() : flags.server(),
        typed.tenant() != null ? typed.tenant() : flags.tenant(),
        typed.user() != null ? typed.user() : flags.user(),
        typed.agent() != null ? typed.agent() : flags.agent(),
        typed.output() != null ? typed.output() : flags.output(),
        typed.insecureToken() || flags.insecureToken(),
        typed.fusion() != null ? typed.fusion() : flags.fusion(),
        typed.rerank() != null ? typed.rerank() : flags.rerank(),
        typed.difficultyGate() != null ? typed.difficultyGate() : flags.difficultyGate(),
        typed.intentGate() != null ? typed.intentGate() : flags.intentGate());
  }

  /**
   * The held backend, for a command whose invocation resolved {@code lineSettings}.
   *
   * @throws CliException usage when the line selects another backend or principal than the shell's
   */
  Backend lend(Settings lineSettings, boolean lineInsecureToken) {
    if (!identity(lineSettings).equals(identity(settings))
        || lineInsecureToken != flags.insecureToken()) {
      throw CliException.usage(
          "the shell is open on "
              + backend.location()
              + " as "
              + settings.values().get("principal")
              + "; --store, --server, --profile, --tenant, --user, --agent, --insecure-token,"
              + " --fusion, --rerank, --rerank-difficulty-gate and --intent-gate cannot change"
              + " that inside the shell: exit and start it again with them");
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
