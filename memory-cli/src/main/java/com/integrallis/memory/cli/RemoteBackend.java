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
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A memory-server reached over HTTP. Responses are the server's envelope, {@code {success, data,
 * error}}; a status is turned into the exit code a script can branch on (403 refused, 404 not
 * found, 409 and 412 conflict, anything else an error), and a body that is not the envelope is an
 * error rather than something to guess at.
 *
 * <p>Every request carries the server's API token (#187) as {@code Authorization: Bearer}, when
 * {@link ServerToken} found one. A 401 is reported as a missing or wrong token, with where the CLI
 * looked; the server sends no body with it, and the token itself is never printed.
 */
final class RemoteBackend implements Backend {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

  private final URI server;
  private final String tenant;
  private final String user;
  private final ServerToken token;
  private final HttpClient http;

  RemoteBackend(URI server, String tenant, String user, ServerToken token) {
    this.server = Objects.requireNonNull(server, "server");
    this.tenant = Objects.requireNonNull(tenant, "tenant");
    this.user = Objects.requireNonNull(user, "user");
    this.token = Objects.requireNonNull(token, "token");
    this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
  }

  @Override
  public String mode() {
    return "remote";
  }

  @Override
  public String location() {
    return server.toString();
  }

  /**
   * The server's {@code GET /api/v1/config} for this tenant and user, which adds the scope's own
   * construction ({@code scopeConstruction.*}) to the server-wide settings.
   */
  @Override
  public SortedMap<String, String> reported() {
    var data = get("/api/v1/config?namespace=" + encode(tenant) + "&userId=" + encode(user));
    var reported = new TreeMap<String, String>();
    if (data != null && data.isObject()) {
      for (var entry : data.properties()) {
        var value = entry.getValue();
        reported.put(
            entry.getKey(),
            value.isNull() ? null : value.isString() ? value.asString() : value.toString());
      }
    }
    return reported;
  }

  @Override
  public void close() {
    http.close();
  }

  private JsonNode get(String pathAndQuery) {
    var builder =
        HttpRequest.newBuilder(URI.create(server + pathAndQuery))
            .timeout(REQUEST_TIMEOUT)
            .header("Accept", "application/json");
    token.token().ifPresent(value -> builder.header("Authorization", "Bearer " + value));
    var request = builder.GET().build();
    HttpResponse<String> response;
    try {
      response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (ConnectException | HttpTimeoutException e) {
      throw new CliException(
          ExitCode.ERROR, "cannot reach memory-server at " + server + ": " + describe(e), e);
    } catch (IOException e) {
      throw new CliException(
          ExitCode.ERROR, "request to memory-server at " + server + " failed: " + describe(e), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CliException(ExitCode.ERROR, "interrupted while calling " + server, e);
    }
    var status = response.statusCode();
    if (status == 401) {
      throw new CliException(
          ExitCode.ERROR,
          "memory-server at "
              + server
              + " answered HTTP 401: it requires its API token, and "
              + (token.token().isPresent()
                  ? "the one sent (from " + token.source() + ") is not it"
                  : "none was found (" + token.source() + ")")
              + ". Set "
              + ServerToken.TOKEN_VARIABLE
              + ", or "
              + ServerToken.FILE_VARIABLE
              + " to the server's <data-dir>/token");
    }
    var envelope = envelopeOf(response);
    if (status >= 200 && status < 300 && envelope.path("success").asBoolean(false)) {
      return envelope.get("data");
    }
    var error = envelope.path("error").asString("");
    throw new CliException(
        exitCodeOf(status),
        "memory-server at "
            + server
            + " answered HTTP "
            + status
            + (error.isBlank() ? "" : ": " + error));
  }

  private JsonNode envelopeOf(HttpResponse<String> response) {
    try {
      var tree = JSON.readTree(response.body());
      if (tree != null && tree.isObject() && tree.has("success")) {
        return tree;
      }
    } catch (JacksonException notJson) {
      // reported below with the status, which says more than the parser does
    }
    throw new CliException(
        ExitCode.ERROR,
        server
            + " answered HTTP "
            + response.statusCode()
            + " with a body that is not a memory-server response");
  }

  /** The exit code an unsuccessful HTTP status maps to. */
  static ExitCode exitCodeOf(int status) {
    return switch (status) {
      case 403 -> ExitCode.REFUSED;
      case 404 -> ExitCode.NOT_FOUND;
      case 409, 412 -> ExitCode.CONFLICT;
      default -> ExitCode.ERROR;
    };
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String describe(Exception e) {
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }
}
