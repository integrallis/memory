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

import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * One run of the CLI: the environment, the flags given, the profile store, and the settings they
 * resolve to (resolved on first use, so a command that needs none never fails on a bad profile).
 */
final class Invocation {

  private final CliEnvironment env;
  private final Settings.Flags flags;
  private final Profiles profiles;
  private final Optional<HeldBackend> held;
  private Settings settings;

  Invocation(CliEnvironment env, Settings.Flags flags) {
    this(env, flags, Optional.empty());
  }

  /**
   * An invocation that runs on a backend {@code memory shell} holds open, when one is given.
   *
   * @param held the shell's backend, or empty for a single-shot command
   */
  Invocation(CliEnvironment env, Settings.Flags flags, Optional<HeldBackend> held) {
    this.env = Objects.requireNonNull(env, "env");
    this.flags = Objects.requireNonNull(flags, "flags");
    this.profiles = new Profiles(env.home());
    this.held = Objects.requireNonNull(held, "held");
  }

  /** Whether this command runs inside {@code memory shell}, on the backend the shell holds. */
  boolean inShell() {
    return held.isPresent();
  }

  /**
   * Runs {@code action} on the backend: inside the shell, the backend the shell holds open (left
   * open); otherwise one opened for this command and closed when it returns.
   *
   * @throws CliException usage when, inside the shell, this command names another backend or
   *     principal than the shell's
   */
  <T> T withBackend(Function<Backend, T> action) {
    if (held.isPresent()) {
      return action.apply(held.get().lend(settings(), flags.insecureToken()));
    }
    try (var backend = Backend.open(this)) {
      return action.apply(backend);
    }
  }

  CliEnvironment env() {
    return env;
  }

  Settings.Flags flags() {
    return flags;
  }

  Profiles profiles() {
    return profiles;
  }

  /**
   * The resolved settings.
   *
   * @throws CliException when they do not resolve: an invalid value, two backends, a missing
   *     profile
   */
  Settings settings() {
    if (settings == null) {
      settings = Settings.resolve(flags, env, profiles);
    }
    return settings;
  }

  /**
   * The output format, for commands that need no other setting: the flag, else the environment,
   * else human. A profile never sets it, so a missing or broken profile cannot stop a command from
   * reporting in the format asked for.
   *
   * @throws CliException usage when the format given is not one
   */
  OutputFormat outputFormat() {
    if (flags.output() != null) {
      return OutputFormat.parse(flags.output());
    }
    var fromEnv = env.variables().get(Settings.VARIABLES.get("output"));
    return fromEnv == null || fromEnv.isBlank() ? OutputFormat.HUMAN : OutputFormat.parse(fromEnv);
  }

  /** The output format for reporting an error: as {@link #outputFormat()}, or human if invalid. */
  OutputFormat outputFormatOrHuman() {
    try {
      return outputFormat();
    } catch (CliException invalid) {
      return OutputFormat.HUMAN;
    }
  }

  /**
   * Writes a command's document in the output format.
   *
   * @param document the document
   */
  void write(CliDocument document) {
    document.write(outputFormat(), env.out());
    held.ifPresent(session -> session.memoryIds().observe(document));
  }
}
