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
package com.integrallis.memory.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

/**
 * A plain HTTP client for the running server. Sends {@code Authorization: Bearer <token>} when a
 * token is configured (#187), JSON in and out, and never throws on a non-2xx status: the status is
 * what a scenario asserts.
 */
final class ServerClient {

  static final ObjectMapper JSON = new ObjectMapper();

  /** One answer: its status, its raw body, the body parsed (missing when not JSON), headers. */
  record Response(int status, String raw, JsonNode body, java.net.http.HttpHeaders headers) {}

  private final String base;
  private final Optional<String> token;
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  ServerClient(String base, Optional<String> token) {
    this.base = base;
    this.token = token;
  }

  String base() {
    return base;
  }

  /** A client to the same server that sends {@code token} instead (a scenario actor, #458). */
  ServerClient withToken(String token) {
    return new ServerClient(base, Optional.of(token));
  }

  /** The token this client sends, when it has one. */
  Optional<String> token() {
    return token;
  }

  Response get(String path) {
    return send("GET", path, null);
  }

  Response send(String method, String path, Object body) {
    return send(method, path, body, token.map(t -> "Bearer " + t));
  }

  /**
   * One request with an explicit {@code Authorization} header value, or none: how a scenario sends
   * what an unauthenticated or mistaken client would (#187).
   */
  Response send(String method, String path, Object body, Optional<String> authorization) {
    return send(method, path, body, authorization, java.util.Map.of());
  }

  /** As {@link #send(String, String, Object, Optional)}, with extra request headers. */
  Response send(
      String method,
      String path,
      Object body,
      Optional<String> authorization,
      java.util.Map<String, String> headers) {
    var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofMinutes(30));
    authorization.ifPresent(value -> builder.header("Authorization", value));
    headers.forEach(builder::header);
    if (body == null) {
      builder.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      builder.header("Content-Type", "application/json");
      try {
        builder.method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
      } catch (IOException e) {
        throw new IllegalArgumentException("cannot serialise " + body, e);
      }
    }
    try {
      var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      return new Response(
          response.statusCode(), response.body(), parse(response.body()), response.headers());
    } catch (IOException e) {
      throw new AssertionError(method + " " + path + " failed: " + e, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted: " + method + " " + path, e);
    }
  }

  /** The status of a GET, or empty when nothing answered (the server is still starting). */
  Optional<Integer> statusOf(String path) {
    var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5));
    token.ifPresent(t -> builder.header("Authorization", "Bearer " + t));
    try {
      return Optional.of(
          http.send(builder.GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
    } catch (IOException e) {
      return Optional.empty();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    }
  }

  private static JsonNode parse(String body) {
    if (body == null || body.isBlank()) {
      return MissingNode.getInstance();
    }
    try {
      return JSON.readTree(body);
    } catch (IOException e) {
      return MissingNode.getInstance();
    }
  }
}
