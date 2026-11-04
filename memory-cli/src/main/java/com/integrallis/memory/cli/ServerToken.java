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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * The memory-server's API token for the remote backend (#187), from the first of:
 *
 * <ol>
 *   <li>{@code MEMORY_TOKEN}, the token itself;
 *   <li>{@code MEMORY_TOKEN_FILE}, a file holding it, such as a server's {@code <data-dir>/token};
 *   <li>{@code ~/.memory/token}, where a server without a data directory writes it, when it exists.
 * </ol>
 *
 * <p>None of them is an empty token: the request goes without an {@code Authorization} header, and
 * a server that requires one answers 401, which {@link RemoteBackend} reports with where it looked.
 * The token is never printed; {@link #source()} says only where it came from.
 *
 * @param token the token, when one was found
 * @param source where it came from, or where the CLI looked when nothing was found
 */
record ServerToken(Optional<String> token, String source) {

  /** The variable holding the token itself. */
  static final String TOKEN_VARIABLE = "MEMORY_TOKEN";

  /** The variable naming a file that holds the token. */
  static final String FILE_VARIABLE = "MEMORY_TOKEN_FILE";

  @Override
  public String toString() {
    return "ServerToken[source=" + source + "]";
  }

  /**
   * Resolves the token for one invocation.
   *
   * @param env the process environment
   * @return the token, or none with the places looked
   * @throws CliException when {@code MEMORY_TOKEN_FILE} names a file that cannot be read
   */
  static ServerToken resolve(CliEnvironment env) {
    var given = env.variables().get(TOKEN_VARIABLE);
    if (given != null && !given.isBlank()) {
      return new ServerToken(Optional.of(given.strip()), "env " + TOKEN_VARIABLE);
    }
    var named = env.variables().get(FILE_VARIABLE);
    if (named != null && !named.isBlank()) {
      var file = Path.of(named.strip());
      return new ServerToken(Optional.of(read(file)), "env " + FILE_VARIABLE + " (" + file + ")");
    }
    var fallback = env.userHome().resolve(".memory").resolve("token");
    if (Files.isRegularFile(fallback)) {
      return new ServerToken(Optional.of(read(fallback)), "file " + fallback);
    }
    return new ServerToken(
        Optional.empty(),
        "none: " + TOKEN_VARIABLE + " and " + FILE_VARIABLE + " unset, no " + fallback);
  }

  private static String read(Path file) {
    try {
      var token = Files.readString(file, StandardCharsets.UTF_8).strip();
      if (token.isEmpty()) {
        throw new CliException(ExitCode.ERROR, "the token file " + file + " is empty");
      }
      return token;
    } catch (IOException e) {
      throw new CliException(
          ExitCode.ERROR, "cannot read the token file " + file + ": " + e.getMessage(), e);
    }
  }
}
