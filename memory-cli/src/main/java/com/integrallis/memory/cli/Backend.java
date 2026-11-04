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

import java.util.SortedMap;

/**
 * Where the CLI's commands are carried out: an embedded store in this process, or a memory-server
 * over HTTP. Every command is written against this interface, so a command behaves the same in both
 * modes and the parity suite can run each one against both.
 *
 * <p>Phase C0 of #128 defines the interface and its two implementations with the one operation the
 * C0 commands need, {@link #reported()}. The memory verbs (remember, recall, get, history and the
 * rest) are added here, in both implementations at once, by the later phases.
 */
public interface Backend extends AutoCloseable {

  /** {@code embedded} or {@code remote}. */
  String mode();

  /** The store directory or the server URL. */
  String location();

  /**
   * What the backend reports about itself, read from the backend rather than from the settings that
   * selected it: a server answers from its own {@code /api/v1/config}; the embedded backend from
   * the store directory. Keys shared by both modes ({@code build}, {@code persistence}) mean the
   * same thing in each.
   *
   * @return the reported settings, sorted by key
   * @throws CliException when the backend cannot be reached or refuses
   */
  SortedMap<String, String> reported();

  @Override
  void close();

  /**
   * The backend the settings select.
   *
   * @param settings the resolved settings
   * @param env the process environment, for the server's API token in remote mode
   * @return the backend; the caller closes it
   */
  static Backend open(Settings settings, CliEnvironment env) {
    return switch (settings.mode()) {
      case "embedded" -> new EmbeddedBackend(settings.store().orElseThrow());
      case "remote" ->
          new RemoteBackend(
              settings.server().orElseThrow(),
              settings.tenant(),
              settings.user(),
              ServerToken.resolve(env));
      default -> throw new IllegalStateException("unknown mode " + settings.mode());
    };
  }
}
