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
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;

/**
 * The memory-server's API token for the remote backend (#187), from the first of:
 *
 * <ol>
 *   <li>{@code MEMORY_TOKEN}, the token itself;
 *   <li>{@code MEMORY_TOKEN_FILE}, a file holding it, such as a server's {@code <data-dir>/token};
 *       it must exist;
 *   <li>{@code $MEMORY_HOME/token}, the command line's own token file, when it exists;
 *   <li>{@code ~/.memory/token}, where a server run by the same user without a data directory
 *       writes it, when it exists. Without {@code MEMORY_HOME} this is the same file as the one
 *       above, and is looked at once.
 * </ol>
 *
 * <p>A file that exists but is empty or unreadable is an error, never skipped. With none of them,
 * requests go without an {@code Authorization} header, and a server that requires one answers 401,
 * which {@link RemoteBackend} reports with where it looked. The token is never printed; {@link
 * #source()} says only where it came from.
 *
 * <p>Which server a token may go to is decided here and nowhere else, by {@link
 * #authorizationFor(URI, boolean)} (#253). The first two sources are <em>named</em>: the caller
 * chose them, so they go to the server the caller named. The two files are <em>found</em>: they are
 * a server's credential on this machine, so they go only to a loopback server and are never sent
 * off the machine. No token, named or found, goes over plain {@code http://} to a non-loopback host
 * unless {@code --insecure-token} is given.
 *
 * @param token the token, when one was found
 * @param source where it came from, or where the CLI looked when nothing was found
 * @param named whether the caller named the token ({@code MEMORY_TOKEN}, {@code MEMORY_TOKEN_FILE})
 *     rather than the CLI finding it in a token file
 */
record ServerToken(Optional<String> token, String source, boolean named) {

  /** The variable holding the token itself. */
  static final String TOKEN_VARIABLE = "MEMORY_TOKEN";

  /** The variable naming a file that holds the token. */
  static final String FILE_VARIABLE = "MEMORY_TOKEN_FILE";

  /** The token file's name in the command line's home and in {@code ~/.memory}. */
  static final String FILE_NAME = "token";

  @Override
  public String toString() {
    return "ServerToken[source=" + source + "]";
  }

  /**
   * Resolves the token for one invocation.
   *
   * @param env the process environment
   * @return the token, or none with the places looked
   * @throws CliException when a named or found token file cannot be read or is empty
   */
  static ServerToken resolve(CliEnvironment env) {
    var given = env.variables().get(TOKEN_VARIABLE);
    if (given != null && !given.isBlank()) {
      return new ServerToken(Optional.of(given.strip()), "env " + TOKEN_VARIABLE, true);
    }
    var named = env.variables().get(FILE_VARIABLE);
    if (named != null && !named.isBlank()) {
      var file = Path.of(named.strip());
      return new ServerToken(
          Optional.of(read(file)), "env " + FILE_VARIABLE + " (" + file + ")", true);
    }
    var candidates = new LinkedHashSet<Path>();
    candidates.add(env.home().resolve(FILE_NAME).toAbsolutePath().normalize());
    candidates.add(
        env.userHome().resolve(".memory").resolve(FILE_NAME).toAbsolutePath().normalize());
    for (var file : candidates) {
      if (Files.exists(file)) {
        return new ServerToken(Optional.of(read(file)), "file " + file, false);
      }
    }
    var looked = new ArrayList<String>();
    candidates.forEach(file -> looked.add(file.toString()));
    return new ServerToken(
        Optional.empty(),
        "none: "
            + TOKEN_VARIABLE
            + " and "
            + FILE_VARIABLE
            + " unset, no "
            + String.join(" or ", looked),
        false);
  }

  /**
   * The {@code Authorization} header value for a request to {@code target}: the one decision about
   * which credential goes to which origin (#253). Every request the remote backend makes asks this
   * for its own URI.
   *
   * <ul>
   *   <li>No token: none.
   *   <li>A found token (a token file the caller did not name) and a target that is not loopback:
   *       none. The file is a local server's credential.
   *   <li>Any token and a plain {@code http://} target that is not loopback: refused with {@link
   *       ExitCode#INSECURE_TRANSPORT} before anything is sent, unless {@code insecureAllowed}.
   *   <li>Otherwise {@code Bearer <token>}.
   * </ul>
   *
   * @param target the request's URI
   * @param insecureAllowed {@code --insecure-token}
   * @return the header value, or none when the request goes without one
   * @throws CliException {@link ExitCode#INSECURE_TRANSPORT} when the token would go over plain
   *     http to a host that is not loopback
   */
  Optional<String> authorizationFor(URI target, boolean insecureAllowed) {
    if (token.isEmpty()) {
      return Optional.empty();
    }
    var loopback = isLoopback(target);
    if (!named && !loopback) {
      return Optional.empty();
    }
    var scheme = target.getScheme() == null ? "" : target.getScheme().toLowerCase(Locale.ROOT);
    if (!loopback && !scheme.equals("https") && !insecureAllowed) {
      throw new CliException(
          ExitCode.INSECURE_TRANSPORT,
          "not sending the API token (from "
              + source
              + ") to "
              + origin(target)
              + ": it is plain http to a host that is not loopback, so the token would cross the"
              + " network readable by anyone on the path. Use the server's https URL, or pass"
              + " --insecure-token to send it anyway. Nothing was sent");
    }
    return Optional.of("Bearer " + token.get());
  }

  /**
   * Why a token the CLI holds was not sent to {@code target}, for a 401's message; empty when it
   * was sent or there is none.
   *
   * @param target the server
   * @return the explanation
   */
  Optional<String> withheldFrom(URI target) {
    if (token.isEmpty() || named || isLoopback(target)) {
      return Optional.empty();
    }
    return Optional.of(
        "the token in "
            + source.substring("file ".length())
            + " was not sent: a token file the command line finds on its own is a local"
            + " server's, and "
            + origin(target)
            + " is not loopback");
  }

  /**
   * Whether {@code target} names this machine's loopback interface without a DNS lookup: the name
   * {@code localhost}, or an IPv4 or IPv6 loopback literal ({@code 127.0.0.0/8}, {@code ::1}). Any
   * other name is not loopback, even one that resolves there, since what it resolves to can change
   * between this check and the connection.
   *
   * @param target a URI with a host
   * @return true for a loopback host
   */
  static boolean isLoopback(URI target) {
    var host = target.getHost();
    if (host == null || host.isBlank()) {
      return false;
    }
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    if (host.equalsIgnoreCase("localhost")) {
      return true;
    }
    try {
      return InetAddress.ofLiteral(host).isLoopbackAddress();
    } catch (IllegalArgumentException notALiteral) {
      return false;
    }
  }

  private static String origin(URI target) {
    return target.getScheme()
        + "://"
        + target.getHost()
        + (target.getPort() < 0 ? "" : ":" + target.getPort());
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
