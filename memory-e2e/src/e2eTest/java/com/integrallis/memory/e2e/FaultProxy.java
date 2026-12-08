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

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * A deliberately broken server for the suite's own test (#186): an HTTP proxy in front of a {@link
 * RunningServer} that forwards every request and answer unchanged except for the one named {@link
 * Fault} it applies. The server process behind it is the real, unmodified bootJar; the fault lives
 * only here, in test code, so no production setting exists whose purpose is to break the server.
 *
 * <p>The proxy follows the server across restarts (it reads the port from {@code targetPort} on
 * every request), counts the requests it forwarded and the ones whose fault changed them, and is
 * driven by an unmodified {@link ScenarioRunner} through {@link #client(Optional)}.
 */
final class FaultProxy implements AutoCloseable {

  /** A by-id route: {@code /api/v1/memories/{type}/{id}} (MemoryApiController getMemory et al.). */
  private static final Pattern BY_ID = Pattern.compile("^/api/v1/memories/[^/]+/([^/]+)$");

  /** The write route whose answer names a new memory's id (MemoryApiController createMemory). */
  private static final String WRITE = "/api/v1/memories";

  /** The recall route (MemoryApiController searchMemories). */
  private static final String SEARCH = "/api/v1/memories/search";

  /** The event route (EventController apply). */
  private static final String EVENTS = "/api/v1/events";

  /** A proposal's accept route (DreamingController accept). */
  private static final Pattern ACCEPT =
      Pattern.compile("^/api/v1/dreaming/proposals/[^/]+/accept$");

  /** The header a raised-trust write carries its credential in (TrustCredentials.HEADER). */
  static final String TRUST_CREDENTIAL = "X-Trust-Credential";

  /** The instant {@link Fault#EVENT_DATED_IN_THE_FUTURE} dates an undated event at. */
  static final String FUTURE = "2100-01-01T00:00:00Z";

  /** The projection's read route (ProjectionController read), a path under it. */
  private static final String PROJECTION = "/api/v1/projection/";

  /** Headers java.net.http refuses to set, or that describe one hop only. */
  private static final Set<String> HOP_HEADERS =
      Set.of("connection", "content-length", "expect", "host", "upgrade", "transfer-encoding");

  /** One request as forwarded: its method, path, raw query (null when none) and body. */
  record Request(String method, String path, String rawQuery, byte[] body) {}

  /** The user (and namespace, absent for the default one) a memory was written for. */
  record Owner(String userId, Optional<String> namespace) {}

  /** The faults this proxy can apply, each a defect the suite must be able to see. */
  enum Fault {
    /** Nothing is changed: the control run, which must pass. */
    NONE("no fault: every request and answer is forwarded unchanged") {
      @Override
      Request apply(Request request, Map<String, Owner> owners) {
        return request;
      }
    },

    /**
     * The #175 defect: a by-id route ({@code GET}, {@code PUT}, {@code DELETE /api/v1/memories/
     * {type}/{id}}) finds the record by its id alone, across every segment, and acts on it in its
     * owner's segment whatever user and namespace the caller named. Simulated by rewriting the
     * request's {@code userId} and {@code namespace} to those the memory was written with; the
     * caller's {@code agentId} is kept. A request naming no {@code userId} is left alone (#598):
     * the route refuses it for the missing user before any lookup, so the defect never reached it.
     */
    BY_ID_IGNORES_CALLER(
        "#175 reverted: GET/PUT/DELETE /api/v1/memories/{type}/{id} find the record by id alone and"
            + " act in its owner's user and namespace, ignoring the caller's (the caller's agentId"
            + " is kept)") {
      @Override
      Request apply(Request request, Map<String, Owner> owners) {
        return byIdAsOwner(request, owners, Set.of("GET", "PUT", "DELETE"));
      }
    },

    /**
     * {@link #BY_ID_IGNORES_CALLER} on {@code PUT} only (#598): a scenario stops at its first
     * failing step, so the by-id update half of #175 is shown red by a run whose reads still hold.
     */
    BY_ID_PUT_IGNORES_CALLER(
        "#175 reverted for PUT only: PUT /api/v1/memories/{type}/{id} finds the record by id alone"
            + " and replaces it in its owner's user and namespace, ignoring the caller's (the"
            + " caller's agentId is kept)") {
      @Override
      Request apply(Request request, Map<String, Owner> owners) {
        return byIdAsOwner(request, owners, Set.of("PUT"));
      }
    },

    /** {@link #BY_ID_IGNORES_CALLER} on {@code DELETE} only (#598), as for PUT. */
    BY_ID_DELETE_IGNORES_CALLER(
        "#175 reverted for DELETE only: DELETE /api/v1/memories/{type}/{id} finds the record by id"
            + " alone and retires it in its owner's user and namespace, ignoring the caller's (the"
            + " caller's agentId is kept)") {
      @Override
      Request apply(Request request, Map<String, Owner> owners) {
        return byIdAsOwner(request, owners, Set.of("DELETE"));
      }
    },

    /**
     * Recall's ranking sorted the wrong way: {@code POST /api/v1/memories/search} answers the
     * results it found lowest-ranked first. Simulated by reversing the answer's {@code data} array
     * when it holds two or more results; the results themselves are the server's.
     */
    RECALL_RANK_INVERTED(
        "recall's ranking sorted ascending: POST /api/v1/memories/search answers its results"
            + " lowest-ranked first") {
      @Override
      byte[] answer(Request request, int status, byte[] body, Map<String, byte[]> earlier) {
        if (!isRecall(request) || status != 200) {
          return body;
        }
        try {
          var json = ServerClient.JSON.readTree(body);
          if (!(json instanceof ObjectNode object)
              || !(object.get("data") instanceof ArrayNode data)
              || data.size() < 2) {
            return body;
          }
          var reversed = ServerClient.JSON.createArrayNode();
          for (int i = data.size() - 1; i >= 0; i--) {
            reversed.add(data.get(i));
          }
          object.set("data", reversed);
          return ServerClient.JSON.writeValueAsBytes(object);
        } catch (IOException e) {
          return body;
        }
      }
    },

    /**
     * Recall answered from a cache that writes never invalidate: a {@code POST
     * /api/v1/memories/search} identical to an earlier one (same query string and body) gets the
     * earlier answer, whatever the store has done since. The request is still forwarded, so the
     * server sees every recall; only its answer is replaced.
     */
    RECALL_CACHE_NEVER_INVALIDATED(
        "recall answered from a cache no write invalidates: a search identical to an earlier one"
            + " gets the earlier answer") {
      @Override
      byte[] answer(Request request, int status, byte[] body, Map<String, byte[]> earlier) {
        return isRecall(request) && status == 200 ? cached(request, body, earlier) : body;
      }
    },

    /**
     * The projection rendered from a cache that writes never invalidate: a {@code GET
     * /api/v1/projection/{path}} identical to an earlier one (same path and query string) gets the
     * earlier rendering. The request is still forwarded; only its answer is replaced.
     */
    PROJECTION_CACHE_NEVER_INVALIDATED(
        "the projection rendered from a cache no write invalidates: a read of a projection path"
            + " identical to an earlier one gets the earlier rendering") {
      @Override
      byte[] answer(Request request, int status, byte[] body, Map<String, byte[]> earlier) {
        return request.method().equals("GET")
                && request.path().startsWith(PROJECTION)
                && status == 200
            ? cached(request, body, earlier)
            : body;
      }
    },

    /**
     * An event that names no {@code occurredAt} is dated far in the future instead of now, as a
     * default computed in the wrong unit would date it: the claim it names is closed only from that
     * instant, so it is still valid, and still recalled, now. Simulated by adding {@code
     * "occurredAt":"2100-01-01T00:00:00Z"} to a {@code POST /api/v1/events} body without one. (The
     * opposite mistake, a date before the claim began, is refused by the server: "invalidation ...
     * precedes validFrom".)
     */
    EVENT_DATED_IN_THE_FUTURE(
        "an event naming no occurredAt is dated 2100-01-01T00:00:00Z, not now, so the claim it"
            + " names stays valid until then") {
      @Override
      Request apply(Request request, Map<String, Owner> owners) {
        if (!request.method().equals("POST") || !request.path().equals(EVENTS)) {
          return request;
        }
        try {
          if (!(ServerClient.JSON.readTree(request.body()) instanceof ObjectNode object)
              || object.hasNonNull("occurredAt")) {
            return request;
          }
          object.put("occurredAt", FUTURE);
          return new Request(
              request.method(),
              request.path(),
              request.rawQuery(),
              ServerClient.JSON.writeValueAsBytes(object));
        } catch (IOException e) {
          return request;
        }
      }
    },

    /**
     * The deployment's trust rules not applied at admission: every write is judged as if no rule
     * were configured, so every source is {@code REPORTED} (TrustPolicy's default, {@code
     * uniform(REPORTED)}). Simulated by removing {@code source} from every {@code POST
     * /api/v1/memories} body and not forwarding its {@code X-Trust-Credential}: the server then
     * judges each write at that default.
     */
    TRUST_RULES_NOT_APPLIED(
        "the trust rules are not applied at admission: every POST /api/v1/memories is judged at"
            + " the default trust, REPORTED, whatever source and credential it carries") {
      @Override
      Request apply(Request request, Map<String, Owner> owners) {
        if (!isWrite(request)) {
          return request;
        }
        try {
          if (!(ServerClient.JSON.readTree(request.body()) instanceof ObjectNode object)
              || !object.has("source")) {
            return request;
          }
          object.remove("source");
          return new Request(
              request.method(),
              request.path(),
              request.rawQuery(),
              ServerClient.JSON.writeValueAsBytes(object));
        } catch (IOException e) {
          return request;
        }
      }

      @Override
      Set<String> withheldHeaders(Request request) {
        return isWrite(request) ? Set.of(TRUST_CREDENTIAL.toLowerCase(Locale.ROOT)) : Set.of();
      }
    },

    /**
     * A refused accept reported as a success: {@code POST /api/v1/dreaming/proposals/{id}/accept}
     * answers 200 where the server refused the proposal as stale (409). The body is the server's,
     * unchanged; only the status says it was accepted.
     */
    STALE_ACCEPT_ANSWERS_OK(
        "a stale proposal's refused accept is answered 200, not 409 (the body, saying it is stale"
            + " and nothing was applied, is unchanged)") {
      @Override
      int status(Request request, int status) {
        return status == 409
                && request.method().equals("POST")
                && ACCEPT.matcher(request.path()).matches()
            ? 200
            : status;
      }
    };

    private final String description;

    Fault(String description) {
      this.description = description;
    }

    /** What the fault does, as the committed record states it. */
    String description() {
      return description;
    }

    /**
     * The request as the faulty server would act on it; the same instance when the fault leaves it
     * alone.
     *
     * @param owners each memory written through the proxy so far, by id
     */
    Request apply(Request request, Map<String, Owner> owners) {
      return request;
    }

    /**
     * The answer as the faulty server would give it; the same instance when the fault leaves it
     * alone.
     *
     * @param request the request as forwarded
     * @param status the server's status
     * @param body the server's answer
     * @param earlier the first answer the proxy kept for each request, by {@link #keyOf}; a fault
     *     that caches puts into it
     */
    byte[] answer(Request request, int status, byte[] body, Map<String, byte[]> earlier) {
      return body;
    }

    /** The status the faulty server answers with; {@code status} when the fault leaves it alone. */
    int status(Request request, int status) {
      return status;
    }

    /** Request headers (lower case) the faulty server never reads; not forwarded. */
    Set<String> withheldHeaders(Request request) {
      return Set.of();
    }
  }

  private static boolean isWrite(Request request) {
    return request.method().equals("POST") && request.path().equals(WRITE);
  }

  private static boolean isRecall(Request request) {
    return request.method().equals("POST") && request.path().equals(SEARCH);
  }

  /** The answer first given to a request identical to this one, keeping this one when it is. */
  private static byte[] cached(Request request, byte[] body, Map<String, byte[]> earlier) {
    var first = earlier.putIfAbsent(keyOf(request), body);
    return first == null ? body : first;
  }

  /** What makes two requests identical for a cache: method, path, query string and body. */
  static String keyOf(Request request) {
    return request.method()
        + " "
        + request.path()
        + "?"
        + (request.rawQuery() == null ? "" : request.rawQuery())
        + "\n"
        + new String(request.body(), StandardCharsets.UTF_8);
  }

  /**
   * A by-id request on one of {@code methods} for a memory written through the proxy, with the
   * caller's identity replaced by the owner's; the same instance when nothing changes.
   */
  private static Request byIdAsOwner(
      Request request, Map<String, Owner> owners, Set<String> methods) {
    var matcher = BY_ID.matcher(request.path());
    if (!methods.contains(request.method()) || !matcher.matches()) {
      return request;
    }
    var owner = owners.get(URLDecoder.decode(matcher.group(1), StandardCharsets.UTF_8));
    if (owner == null) {
      return request;
    }
    return switch (request.method()) {
      case "GET", "DELETE" -> {
        var query = asOwner(request.rawQuery(), owner);
        yield query == null
            ? request
            : new Request(request.method(), request.path(), query, request.body());
      }
      case "PUT" -> {
        var body = asOwner(request.body(), owner);
        yield body == null
            ? request
            : new Request(request.method(), request.path(), request.rawQuery(), body);
      }
      default -> request;
    };
  }

  /**
   * A query's {@code userId} and {@code namespace} replaced by the owner's, order kept; null when
   * unchanged or when the query names no {@code userId}.
   */
  private static String asOwner(String rawQuery, Owner owner) {
    var params = new LinkedHashMap<String, String>();
    if (rawQuery != null && !rawQuery.isEmpty()) {
      for (var part : rawQuery.split("&")) {
        var eq = part.indexOf('=');
        var key = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8);
        var value = eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
        params.put(key, value);
      }
    }
    if (!params.containsKey("userId")) {
      return null;
    }
    params.put("userId", owner.userId());
    owner
        .namespace()
        .ifPresentOrElse(ns -> params.put("namespace", ns), () -> params.remove("namespace"));
    var parts = new ArrayList<String>();
    params.forEach(
        (key, value) ->
            parts.add(
                URLEncoder.encode(key, StandardCharsets.UTF_8)
                    + "="
                    + URLEncoder.encode(value, StandardCharsets.UTF_8)));
    var query = String.join("&", parts);
    return query.equals(rawQuery) ? null : query;
  }

  /**
   * A JSON body's {@code userId} and {@code namespace} replaced; null when unchanged, not JSON, or
   * naming no {@code userId}.
   */
  private static byte[] asOwner(byte[] body, Owner owner) {
    try {
      var json = ServerClient.JSON.readTree(body);
      if (!(json instanceof ObjectNode object) || !object.has("userId")) {
        return null;
      }
      var before = object.deepCopy();
      object.put("userId", owner.userId());
      owner
          .namespace()
          .ifPresentOrElse(ns -> object.put("namespace", ns), () -> object.remove("namespace"));
      return object.equals(before) ? null : ServerClient.JSON.writeValueAsBytes(object);
    } catch (IOException e) {
      return null;
    }
  }

  /**
   * The memory a successful write created and whom it was written for: the id from the answer's
   * {@code data.id}, the user and namespace from the request body. Empty for anything else.
   */
  static Optional<Map.Entry<String, Owner>> ownerOf(Request request, int status, byte[] answer) {
    if (!request.method().equals("POST") || !request.path().equals(WRITE) || status != 201) {
      return Optional.empty();
    }
    try {
      var body = ServerClient.JSON.readTree(request.body());
      var id = ServerClient.JSON.readTree(answer).path("data").path("id").asText("");
      var user = body.path("userId").asText("");
      if (id.isEmpty() || user.isEmpty()) {
        return Optional.empty();
      }
      var namespace = body.path("namespace").asText("");
      return Optional.of(
          Map.entry(
              id,
              new Owner(user, namespace.isEmpty() ? Optional.empty() : Optional.of(namespace))));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  private final Fault fault;
  private final IntSupplier targetPort;
  private final Supplier<Optional<String>> serverToken;
  private final HttpServer http;
  private final ExecutorService executor;
  private final HttpClient upstream =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final Map<String, Owner> owners = new ConcurrentHashMap<>();
  private final Map<String, byte[]> earlier = new ConcurrentHashMap<>();
  private final AtomicInteger forwarded = new AtomicInteger();
  private final AtomicInteger rewritten = new AtomicInteger();

  private FaultProxy(
      Fault fault,
      IntSupplier targetPort,
      Supplier<Optional<String>> serverToken,
      HttpServer http,
      ExecutorService executor) {
    this.fault = fault;
    this.targetPort = targetPort;
    this.serverToken = serverToken;
    this.http = http;
    this.executor = executor;
  }

  /**
   * Starts a proxy on a free loopback port.
   *
   * @param fault the one fault it applies
   * @param targetPort the server's current port, read on every request
   */
  static FaultProxy start(Fault fault, IntSupplier targetPort) {
    return start(fault, targetPort, null);
  }

  /**
   * Starts a proxy that also follows the server's token: every request is forwarded with {@code
   * Authorization: Bearer} the token {@code serverToken} names at that moment, whatever the client
   * sent. For a run whose data directory is emptied while the server is stopped: the server's
   * generated token is lost with it and the restarted server writes a new one, which a user would
   * read again from the token file.
   *
   * @param serverToken the server's current token, read on every request; null to forward the
   *     client's own {@code Authorization}
   */
  static FaultProxy start(
      Fault fault, IntSupplier targetPort, Supplier<Optional<String>> serverToken) {
    try {
      var http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      var executor = Executors.newVirtualThreadPerTaskExecutor();
      var proxy = new FaultProxy(fault, targetPort, serverToken, http, executor);
      http.createContext("/", proxy::handle);
      http.setExecutor(executor);
      http.start();
      System.out.printf(
          "[e2e] fault proxy on port %d, fault %s: %s%n",
          http.getAddress().getPort(), fault, fault.description());
      return proxy;
    } catch (IOException e) {
      throw new UncheckedIOException("cannot start the fault proxy", e);
    }
  }

  /** A client for the proxy, sending the server's token as the runner would. */
  ServerClient client(Optional<String> token) {
    return new ServerClient("http://127.0.0.1:" + http.getAddress().getPort(), token);
  }

  /** Requests forwarded to the server so far. */
  int forwarded() {
    return forwarded.get();
  }

  /** The ids of the memories written through the proxy so far. */
  Set<String> written() {
    return Set.copyOf(owners.keySet());
  }

  /** Requests the fault changed before forwarding, and answers it changed before returning. */
  int rewritten() {
    return rewritten.get();
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      var uri = exchange.getRequestURI();
      var original =
          new Request(
              exchange.getRequestMethod(),
              uri.getRawPath(),
              uri.getRawQuery(),
              exchange.getRequestBody().readAllBytes());
      var request = fault.apply(original, Map.copyOf(owners));
      var withheld = fault.withheldHeaders(request);
      var dropsHeader =
          exchange.getRequestHeaders().keySet().stream()
              .anyMatch(name -> withheld.contains(name.toLowerCase(java.util.Locale.ROOT)));
      if (request != original || dropsHeader) {
        rewritten.incrementAndGet();
        System.out.printf(
            "[e2e] fault %s rewrote %s %s %s%n",
            fault, original.method(), original.path(), describeChange(original, request));
      }
      var target =
          "http://127.0.0.1:"
              + targetPort.getAsInt()
              + request.path()
              + (request.rawQuery() == null || request.rawQuery().isEmpty()
                  ? ""
                  : "?" + request.rawQuery());
      var builder = HttpRequest.newBuilder(URI.create(target)).timeout(Duration.ofMinutes(30));
      exchange
          .getRequestHeaders()
          .forEach(
              (name, values) -> {
                var lower = name.toLowerCase(java.util.Locale.ROOT);
                if (!HOP_HEADERS.contains(lower)
                    && !withheld.contains(lower)
                    && !(serverToken != null && lower.equals("authorization"))) {
                  values.forEach(value -> builder.header(name, value));
                }
              });
      if (serverToken != null) {
        serverToken.get().ifPresent(token -> builder.header("Authorization", "Bearer " + token));
      }
      builder.method(
          request.method(),
          request.body().length == 0
              ? HttpRequest.BodyPublishers.noBody()
              : HttpRequest.BodyPublishers.ofByteArray(request.body()));
      HttpResponse<byte[]> answer;
      try {
        answer = upstream.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        exchange.sendResponseHeaders(502, -1);
        return;
      } catch (IOException e) {
        exchange.sendResponseHeaders(502, -1);
        return;
      }
      forwarded.incrementAndGet();
      ownerOf(request, answer.statusCode(), answer.body())
          .ifPresent(entry -> owners.put(entry.getKey(), entry.getValue()));
      answer
          .headers()
          .map()
          .forEach(
              (name, values) -> {
                if (!name.startsWith(":")
                    && !HOP_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                  exchange.getResponseHeaders().put(name, values);
                }
              });
      var served = fault.answer(request, answer.statusCode(), answer.body(), earlier);
      if (served != answer.body()) {
        rewritten.incrementAndGet();
        System.out.printf(
            "[e2e] fault %s replaced the answer to %s %s%n",
            fault, request.method(), request.path());
      }
      var status = fault.status(request, answer.statusCode());
      if (status != answer.statusCode() && served == answer.body()) {
        rewritten.incrementAndGet();
        System.out.printf(
            "[e2e] fault %s answered %d for the server's %d to %s %s%n",
            fault, status, answer.statusCode(), request.method(), request.path());
      }
      var body = served;
      exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
      if (body.length > 0) {
        exchange.getResponseBody().write(body);
      }
    }
  }

  /** What a fault changed: the query, or for a request whose query is unchanged, its body. */
  static String describeChange(Request original, Request rewritten) {
    if (!java.util.Objects.equals(original.rawQuery(), rewritten.rawQuery())) {
      return "?" + original.rawQuery() + " -> ?" + rewritten.rawQuery();
    }
    return "body "
        + new String(original.body(), StandardCharsets.UTF_8)
        + " -> "
        + new String(rewritten.body(), StandardCharsets.UTF_8);
  }

  @Override
  public void close() {
    http.stop(0);
    executor.close();
  }
}
