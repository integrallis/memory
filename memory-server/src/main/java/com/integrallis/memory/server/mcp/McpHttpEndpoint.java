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
package com.integrallis.memory.server.mcp;

import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.mcp.ToolAnswers;
import com.integrallis.memory.mcp.server.CallScope;
import com.integrallis.memory.mcp.server.McpMemoryServer;
import com.integrallis.memory.mcp.server.ToolGuard;
import com.integrallis.memory.server.access.CallerBinding;
import com.integrallis.memory.server.access.IdentityRefused;
import com.integrallis.memory.server.access.IdentityResolver;
import com.integrallis.memory.server.access.RequestIdentity;
import com.integrallis.memory.server.access.ToolCallGate;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.transport.HeaderAccessor;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import io.modelcontextprotocol.spec.HttpHeaders;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * MCP over HTTP (#46, owner decision 2026-12-08): the stdio server's catalog and projection, as
 * memory-mcp-server's {@link McpMemoryServer} registers them, on the MCP Java SDK's Streamable HTTP
 * servlet transport ({@link HttpServletStreamableServerTransportProvider}) at {@link #PATH}.
 *
 * <p>It sits behind the server's own front door: {@code ApiTokenFilter} has already refused a
 * request without a credential (401) and bound the one it resolved. Each request is then checked in
 * this order, and nothing is allocated for it before the last step:
 *
 * <ol>
 *   <li>its {@code Origin} and {@code Host} headers (DNS rebinding; the transport spec's MUST): an
 *       origin or host outside the allowed lists is 403, the server-wide rule of {@code
 *       HostOriginFilter} (#678), which has already refused it before this servlet;
 *   <li>who it acts for, narrowed exactly as on the REST routes ({@link RequestIdentity}): the
 *       optional {@code namespace} and {@code userId} query parameters, defaulting under a
 *       credential to its one tenant and its own id; beyond the credential is 403, and under
 *       asserted identity a missing {@code userId} is 400;
 *   <li>a request naming a session ({@code Mcp-Session-Id}) reaches it only when the session was
 *       opened by this same caller (credential binding, tenant, user); any other request is served
 *       only when it is an {@code initialize}, which opens a session; everything else is 404.
 * </ol>
 *
 * <p>Each session is its own {@link McpMemoryServer} on its own transport: the SDK serves one
 * resource listing per server and a listing is the caller's projection, and the SDK gives no way to
 * close one session of a transport, so a session is closed by closing its server. Sessions are
 * bounded three ways, and a session closed by any of them answers 404, after which its client
 * initializes again, as the transport spec says:
 *
 * <ul>
 *   <li>per credential binding, {@code maxPerCredential}: a credential at its cap closes its own
 *       least recently used session, never another credential's;
 *   <li>server-wide, {@code maxSessions}, a backstop shared fairly: a newcomer closes the least
 *       recently used idle session of the credential holding the most, when that credential holds
 *       more than an equal share; otherwise its own; with neither, the initialize is refused (503);
 *   <li>idle for {@code idleTimeout}: one shared sweeper thread closes it. The transports run no
 *       threads of their own (no keep-alive pings, no per-transport sweeper).
 * </ul>
 *
 * <p>An {@code initialize} that names a session is refused (400, the SDK's JSON-RPC error): the SDK
 * would open a second session on that transport before reading the header.
 *
 * <p>A reload of the principals file closes every credential-bound session, so a changed grant
 * never keeps one. A session closed while a request on it is still running is closed when that
 * request ends.
 *
 * <p>Every tool call passes {@link ToolCallGate}, the same checks {@code POST
 * /api/v1/memories/tools/{name}} applies, and runs with its own request's identity in force, so
 * {@link RequestIdentity#TOOLS} narrows its {@code userId} and {@code agentId} against the
 * credential that sent it.
 */
public final class McpHttpEndpoint extends HttpServlet {

  private static final long serialVersionUID = 1L;

  /** Where the endpoint answers. */
  public static final String PATH = "/api/v1/mcp";

  /** The largest {@code initialize} body read before a session exists. */
  static final int INITIALIZE_MAX_BYTES = 1 << 20;

  /** The largest body sent to a session: the SDK transport's own limit (16 MiB). */
  static final int NAMED_MAX_BYTES = 16 << 20;

  /**
   * The SDK's default mapper, writing every error as its code and fixed message ({@link
   * ErrorBodies}).
   */
  private static final McpJsonMapper ERROR_BODIES = new ErrorBodies(McpJsonDefaults.getMapper());

  /** The transport-context key the servlet request travels under to the handlers. */
  static final String REQUEST = HttpServletRequest.class.getName();

  /** Who a session acts for: its credential binding, tenant and partition. */
  private record Key(CallerBinding binding, String tenant, String user) {}

  /** One session: its server and transport, when a request last reached it, who is using it. */
  private static final class Session {
    final Key key;
    final HttpServletStreamableServerTransportProvider transport;
    final McpMemoryServer server;
    volatile long lastUsed = System.nanoTime();
    String id;
    int inFlight;
    boolean retired;
    boolean closed;

    Session(
        Key key, HttpServletStreamableServerTransportProvider transport, McpMemoryServer server) {
      this.key = key;
      this.transport = transport;
      this.server = server;
    }
  }

  private final transient Memory memory;
  private final String configuredTenant;
  private final String version;
  private final transient ServerHttpHeaderValidator headers;
  private final transient IdentityResolver identity;
  private final int maxSessions;
  private final int maxPerCredential;
  private final Duration idleTimeout;

  /** Open sessions by id, in access order; guarded by itself. */
  private final transient LinkedHashMap<String, Session> sessions =
      new LinkedHashMap<>(16, 0.75f, true);

  /**
   * Sessions reserved and not yet open (their server is being built or their initialize is
   * running), counted against the bounds; guarded by sessions.
   */
  private final transient List<Key> opening = new ArrayList<>();

  private transient ScheduledExecutorService sweeper;
  private transient long principalsGeneration;

  /** Set by {@link #destroy}: nothing is opened or kept after it; guarded by sessions. */
  private transient boolean shutDown;

  /**
   * @param memory the server's memory
   * @param configuredTenant {@code memory.server.tenant}, the tool catalog's configured tenant
   * @param version the version reported at initialization
   * @param headers the {@code Origin} and {@code Host} check
   * @param identity the server's credential resolver, whose principals file's reloads close the
   *     credential-bound sessions
   * @param maxSessions how many sessions are open at once, server-wide
   * @param maxPerCredential how many sessions one credential binding holds at once
   * @param idleTimeout how long a session is kept without a request
   */
  public McpHttpEndpoint(
      Memory memory,
      String configuredTenant,
      String version,
      ServerHttpHeaderValidator headers,
      IdentityResolver identity,
      int maxSessions,
      int maxPerCredential,
      Duration idleTimeout) {
    if (maxSessions < 1 || maxPerCredential < 1) {
      throw new IllegalArgumentException(
          "memory.server.mcp.max-sessions and max-sessions-per-credential must be positive");
    }
    if (idleTimeout.isNegative() || idleTimeout.isZero()) {
      throw new IllegalArgumentException("memory.server.mcp.session-idle-timeout must be positive");
    }
    this.memory = Objects.requireNonNull(memory, "memory");
    this.configuredTenant = Objects.requireNonNull(configuredTenant, "configuredTenant");
    this.version = Objects.requireNonNull(version, "version");
    this.headers = Objects.requireNonNull(headers, "headers");
    this.identity = Objects.requireNonNull(identity, "identity");
    this.maxSessions = maxSessions;
    this.maxPerCredential = maxPerCredential;
    this.idleTimeout = idleTimeout;
    this.principalsGeneration = generation();
  }

  /**
   * Starts the idle-session sweeper with the servlet (registered to load on startup), paired with
   * {@link #destroy}, which stops it.
   */
  @Override
  public void init() {
    var every =
        Math.max(100L, Math.min(Duration.ofMinutes(1).toMillis(), idleTimeout.toMillis() / 2));
    // Under the lock, so a concurrent destroy sees either no sweeper or a scheduled one.
    synchronized (sessions) {
      if (sweeper != null || shutDown) {
        return;
      }
      sweeper =
          Executors.newSingleThreadScheduledExecutor(
              runnable -> {
                var thread = new Thread(runnable, "mcp-http-idle-sessions");
                thread.setDaemon(true);
                return thread;
              });
      sweeper.scheduleWithFixedDelay(this::sweepIdle, every, every, TimeUnit.MILLISECONDS);
    }
  }

  @Override
  protected void service(HttpServletRequest request, HttpServletResponse response)
      throws ServletException, IOException {
    try {
      headers.validate(new Headers(request));
    } catch (ServerTransportSecurityException refused) {
      response.sendError(refused.getStatusCode(), refused.getMessage());
      return;
    }
    Key key;
    try {
      key = keyOf(request);
    } catch (IdentityRefused refused) {
      response.sendError(HttpServletResponse.SC_FORBIDDEN, refused.getMessage());
      return;
    } catch (IllegalArgumentException invalid) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST, invalid.getMessage());
      return;
    }
    dropOnReload();
    var named = request.getHeader(HttpHeaders.MCP_SESSION_ID);
    if (named != null && !named.isBlank()) {
      Session session;
      synchronized (sessions) {
        session = sessions.get(named);
      }
      if (session == null || !session.key.equals(key)) {
        response.sendError(HttpServletResponse.SC_NOT_FOUND, "no such MCP session");
        return;
      }
      var forward = request;
      if ("POST".equals(request.getMethod())) {
        // Read before the session counts as busy: a slow upload must not pin it against eviction.
        var body = readCapped(request, NAMED_MAX_BYTES);
        if (body == null) {
          response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
          return;
        }
        if (RequestCheck.ignored(McpJsonDefaults.getMapper(), body)) {
          // Accepted and ignored (#705, owner decision): see RequestCheck.ignored.
          response.setStatus(HttpServletResponse.SC_ACCEPTED);
          response.setContentLength(0);
          return;
        }
        if (refusedShape(body, response)) {
          return;
        }
        // The SDK answers an initialize before it reads the session header, opening a session
        // nothing here would count or close: an initialize never reaches a session's transport.
        if (isInitialize(body)) {
          session.transport.responseError(
              response,
              HttpServletResponse.SC_BAD_REQUEST,
              ErrorBodies.refusal(
                  McpSchema.ErrorCodes.INVALID_REQUEST,
                  "initialize opens a session; send it without Mcp-Session-Id"));
          return;
        }
        forward = new Replayed(request, body);
      }
      synchronized (sessions) {
        // It may have been closed while the body was read.
        if (sessions.get(named) != session) {
          session = null;
        } else {
          session.inFlight++;
        }
      }
      if (session == null) {
        response.sendError(HttpServletResponse.SC_NOT_FOUND, "no such MCP session");
        return;
      }
      try {
        session.lastUsed = System.nanoTime();
        session.transport.service(forward, response);
      } finally {
        finished(session);
        if ("DELETE".equals(request.getMethod())) {
          retire(named);
        }
      }
      return;
    }
    // Nothing is opened for a request that does not start a session.
    if (!"POST".equals(request.getMethod())) {
      response.sendError(HttpServletResponse.SC_NOT_FOUND, "no MCP session for this caller");
      return;
    }
    var body = readCapped(request, INITIALIZE_MAX_BYTES);
    if (body == null) {
      response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
      return;
    }
    if (!isInitialize(body)) {
      response.sendError(HttpServletResponse.SC_NOT_FOUND, "no MCP session for this caller");
      return;
    }
    if (refusedShape(body, response)) {
      return;
    }
    var session = reserve(key);
    if (session == null) {
      response.sendError(
          HttpServletResponse.SC_SERVICE_UNAVAILABLE,
          "the server holds memory.server.mcp.max-sessions MCP sessions");
      return;
    }
    // The transport flushes the answer, session id included, before it returns, and a client sends
    // its next request at once: the session is registered as the id is set, not after.
    var captured = new SessionIdCapture(response, id -> opened(session, id));
    try {
      session.transport.service(new Replayed(request, body), captured);
    } finally {
      if (captured.id == null) {
        synchronized (sessions) {
          opening.remove(session.key);
        }
        retireQuietly(session);
      } else {
        finished(session);
      }
    }
  }

  /** How many MCP sessions are open, for {@code /api/v1/config}. */
  public int sessions() {
    synchronized (sessions) {
      return sessions.size();
    }
  }

  /**
   * The caller a request is served as: its binding, the tenant its {@code namespace} names (or the
   * tool catalog's tenant for the credential), and the partition its {@code userId} names (or the
   * credential's own id), refused when the credential does not reach them.
   */
  private Key keyOf(HttpServletRequest request) {
    var caller = RequestIdentity.current();
    var namespace = request.getParameter("namespace");
    var tenant =
        namespace == null || namespace.isBlank()
            ? caller.toolTenant(configuredTenant)
            : caller.tenant(namespace);
    var user = request.getParameter("userId");
    if (user == null || user.isBlank()) {
      if (caller.asserted()) {
        throw new IllegalArgumentException(
            "userId is required: under asserted identity the request names its user");
      }
      user = caller.binding().principal().orElseThrow();
    }
    // Refuses a tenant or partition the credential does not reach, as every route does. Binding a
    // session to the partition reads nothing of it; each tool call is gated again as the read or
    // write it is (ToolCallGate), so a partition's READER may open a session (#459 S3).
    RequestIdentity.declare(RequestIdentity.Access.READ);
    caller.principal(tenant, user, null);
    return new Key(caller.binding(), tenant, user);
  }

  /**
   * Makes room for and opens a new session for {@code key}, or answers null (503) when there is no
   * room it may take:
   *
   * <ul>
   *   <li>a credential at {@code maxPerCredential} closes its own least recently used session;
   *   <li>at {@code maxSessions}, fair share: the credential holding the most sessions loses its
   *       least recently used idle one if it holds more than an equal share ({@code maxSessions}
   *       over the credentials holding sessions, the newcomer counted); otherwise the newcomer
   *       closes its own least recently used, and with none of its own the answer is null.
   * </ul>
   */
  private Session reserve(Key key) {
    var closing = new ArrayList<Session>();
    var reserved = false;
    try {
      synchronized (sessions) {
        if (shutDown) {
          return null;
        }
        while (held(key.binding()) >= maxPerCredential
            || sessions.size() + opening.size() >= maxSessions) {
          var victim =
              held(key.binding()) >= maxPerCredential
                  ? eldestOf(key.binding())
                  : fairShareVictim(key.binding());
          if (victim == null) {
            return null;
          }
          sessions.remove(victim.id);
          closing.add(victim);
        }
        opening.add(key);
        reserved = true;
      }
    } finally {
      closing.forEach(this::retireQuietly);
    }
    // Built outside the lock: listing the caller's projection must not hold up other sessions.
    var built = false;
    try {
      var session = open(key);
      built = true;
      return session;
    } finally {
      if (reserved && !built) {
        synchronized (sessions) {
          opening.remove(key);
        }
      }
    }
  }

  /**
   * {@link #fairShareVictim(List, Function, Predicate, List, Object, int)} over the open sessions.
   */
  private Session fairShareVictim(CallerBinding newcomer) {
    return fairShareVictim(
        List.copyOf(sessions.values()),
        each -> each.key.binding(),
        each -> each.inFlight == 0,
        opening.stream().map(Key::binding).toList(),
        newcomer,
        maxSessions);
  }

  /**
   * The session a newcomer takes at the server-wide cap. Holders are ranked by how many sessions
   * they hold (reservations included), most first, ties by whose session was used longest ago; the
   * first holding more than an equal share ({@code max} over the holders, the newcomer counted)
   * that has an idle session loses its least recently used idle one. With none, the newcomer's own
   * least recently used idle session; else null.
   *
   * @param accessOrder the open sessions, least recently used first
   * @param owner who holds a session
   * @param idle whether no request is running on a session
   * @param reserved the holders of sessions still opening
   * @param newcomer who asks for a session
   * @param max the server-wide bound
   */
  static <S, K> S fairShareVictim(
      List<S> accessOrder,
      Function<S, K> owner,
      Predicate<S> idle,
      List<K> reserved,
      K newcomer,
      int max) {
    var counts = new LinkedHashMap<K, Integer>();
    for (var each : accessOrder) {
      counts.merge(owner.apply(each), 1, Integer::sum);
    }
    for (var each : reserved) {
      counts.merge(each, 1, Integer::sum);
    }
    var holders = counts.size() + (counts.containsKey(newcomer) ? 0 : 1);
    var share = (double) max / holders;
    var ranked = new ArrayList<>(counts.entrySet());
    // Stable: equal counts keep the order of first appearance, least recently used first.
    ranked.sort((x, y) -> Integer.compare(y.getValue(), x.getValue()));
    for (var holder : ranked) {
      if (holder.getValue() <= share) {
        break;
      }
      var victim = eldestIdle(accessOrder, owner, idle, holder.getKey());
      if (victim != null) {
        return victim;
      }
    }
    return eldestIdle(accessOrder, owner, idle, newcomer);
  }

  private static <S, K> S eldestIdle(
      List<S> accessOrder, Function<S, K> owner, Predicate<S> idle, K holder) {
    for (var each : accessOrder) {
      if (owner.apply(each).equals(holder) && idle.test(each)) {
        return each;
      }
    }
    return null;
  }

  /**
   * {@link #retire(Session)}, logging rather than throwing: a failed close must not leak a slot.
   */
  private void retireQuietly(Session session) {
    try {
      retire(session);
    } catch (RuntimeException failed) {
      log("MCP session close failed", failed);
    }
  }

  /**
   * The initialize answered with {@code id}, before its answer is sent: the session is reachable
   * under it from now on, busy until the initialize returns ({@link #finished}). Under shutdown it
   * is retired instead, and closed when the initialize returns.
   */
  private void opened(Session session, String id) {
    synchronized (sessions) {
      opening.remove(session.key);
      session.id = id;
      session.lastUsed = System.nanoTime();
      session.inFlight++;
      if (shutDown) {
        session.retired = true;
      } else {
        sessions.put(id, session);
      }
    }
  }

  /** Sessions this binding holds, opening ones included; under the lock. */
  private int held(CallerBinding binding) {
    var count = 0;
    for (var each : sessions.values()) {
      if (each.key.binding().equals(binding)) {
        count++;
      }
    }
    for (var each : opening) {
      if (each.binding().equals(binding)) {
        count++;
      }
    }
    return count;
  }

  /** This binding's least recently used open session, or null; under the lock. */
  private Session eldestOf(CallerBinding binding) {
    for (var each : sessions.values()) {
      if (each.key.binding().equals(binding)) {
        return each;
      }
    }
    return null;
  }

  private void retire(String id) {
    Session session;
    synchronized (sessions) {
      session = sessions.remove(id);
    }
    if (session != null) {
      retire(session);
    }
  }

  /** Closes the session now, or when the last request running on it ends. */
  private void retire(Session session) {
    synchronized (sessions) {
      session.retired = true;
      if (session.inFlight > 0 || session.closed) {
        return;
      }
      session.closed = true;
    }
    // Closing the server closes its transport and the session on it.
    session.server.close();
  }

  private void finished(Session session) {
    boolean close;
    synchronized (sessions) {
      session.inFlight--;
      close = session.retired && session.inFlight == 0 && !session.closed;
      if (close) {
        session.closed = true;
      }
    }
    if (close) {
      session.server.close();
    }
  }

  /** Closes every credential-bound session when the principals file reloaded. */
  private void dropOnReload() {
    var generation = generation();
    var closing = new ArrayList<Session>();
    synchronized (sessions) {
      if (generation == principalsGeneration) {
        return;
      }
      principalsGeneration = generation;
      sessions
          .values()
          .removeIf(
              each -> {
                if (each.key.binding().asserted()) {
                  return false;
                }
                closing.add(each);
                return true;
              });
    }
    closing.forEach(this::retireQuietly);
  }

  /** The shared sweeper's pass: closes every session idle for {@link #idleTimeout}. */
  private void sweepIdle() {
    try {
      var now = System.nanoTime();
      var closing = new ArrayList<Session>();
      synchronized (sessions) {
        sessions
            .values()
            .removeIf(
                each -> {
                  if (each.inFlight > 0 || now - each.lastUsed < idleTimeout.toNanos()) {
                    return false;
                  }
                  closing.add(each);
                  return true;
                });
      }
      closing.forEach(this::retireQuietly);
    } catch (RuntimeException failed) {
      // A failed pass must not end the schedule; the next pass tries again.
      log("MCP idle-session sweep failed", failed);
    }
  }

  private long generation() {
    return identity.principals().map(f -> f.generation()).orElse(0L);
  }

  private Session open(Key key) {
    var transport =
        HttpServletStreamableServerTransportProvider.builder()
            .mcpEndpoint(PATH)
            .contextExtractor(request -> McpTransportContext.create(Map.of(REQUEST, request)))
            .httpHeaderValidator(headers)
            // Error bodies carry the JSON-RPC code and message, never the exception (#688).
            .jsonMapper(ERROR_BODIES)
            // No threads per session: the endpoint's one sweeper closes idle sessions.
            .keepAliveInterval(null)
            .sessionSweepInterval(null)
            .build();
    try {
      transport.init(getServletConfig());
    } catch (ServletException e) {
      throw new IllegalStateException(e);
    }
    var server =
        McpMemoryServer.builder(memory, key.tenant(), key.user())
            .callers(RequestIdentity.TOOLS)
            .callScope(McpHttpEndpoint::enter)
            .guard(gate(key.tenant()))
            .version(version)
            .build(transport);
    return new Session(key, transport, server);
  }

  /** {@link ToolCallGate}, worded for the tool's channel. */
  private static ToolGuard gate(String tenant) {
    return (spec, arguments) -> {
      try {
        ToolCallGate.admit(spec, arguments, tenant);
        return Optional.empty();
      } catch (IdentityRefused refused) {
        return Optional.of(ToolAnswers.NOT_PERMITTED + refused.getMessage());
      } catch (IllegalArgumentException invalid) {
        return Optional.of(ToolAnswers.CANNOT + invalid.getMessage());
      }
    };
  }

  /**
   * Puts the request a call arrived on in force on this thread, so {@link RequestIdentity#current}
   * reads that request's binding whichever thread the SDK runs the handler on.
   */
  private static CallScope.Entered enter(McpTransportContext context) {
    if (!(context.get(REQUEST) instanceof HttpServletRequest request)) {
      // Never served as asserted: without its request a call has no identity.
      throw new IdentityRefused("this MCP call carries no request");
    }
    var previous = RequestContextHolder.getRequestAttributes();
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    return () -> {
      if (previous == null) {
        RequestContextHolder.resetRequestAttributes();
      } else {
        RequestContextHolder.setRequestAttributes(previous);
      }
    };
  }

  /** The body, or null when it is longer than {@code max} bytes. */
  private static byte[] readCapped(HttpServletRequest request, int max) throws IOException {
    if (request.getContentLengthLong() > max) {
      return null;
    }
    var out = new ByteArrayOutputStream();
    var in = request.getInputStream();
    var buffer = new byte[8192];
    int read;
    while ((read = in.read(buffer)) != -1) {
      out.write(buffer, 0, read);
      if (out.size() > max) {
        return null;
      }
    }
    return out.toByteArray();
  }

  /**
   * Answers 400 with a JSON-RPC code and fixed explanation when {@code body} is malformed or
   * repeats tool identity fields ({@link RequestCheck}), before the SDK's transport sees it.
   */
  private static boolean refusedShape(byte[] body, HttpServletResponse response)
      throws IOException {
    var refused = RequestCheck.check(McpJsonDefaults.getMapper(), body);
    if (refused.isEmpty()) {
      return false;
    }
    var code = refused.get().code();
    response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
    response.setContentType("application/json");
    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
    response
        .getWriter()
        .write(
            ERROR_BODIES.writeValueAsString(
                ErrorBodies.error(refused.get().id(), code, refused.get().message())));
    return true;
  }

  private static boolean isInitialize(byte[] body) {
    try {
      return McpSchema.deserializeJsonRpcMessage(
                  McpJsonDefaults.getMapper(), new String(body, StandardCharsets.UTF_8))
              instanceof McpSchema.JSONRPCRequest call
          && McpSchema.METHOD_INITIALIZE.equals(call.method());
    } catch (IOException | RuntimeException notJsonRpc) {
      return false;
    }
  }

  @Override
  public void destroy() {
    ScheduledExecutorService stopping;
    var closing = new ArrayList<Session>();
    synchronized (sessions) {
      shutDown = true;
      stopping = sweeper;
      closing.addAll(sessions.values());
      sessions.clear();
    }
    if (stopping != null) {
      stopping.shutdownNow();
    }
    // Through retire, so each server closes once; one still opening is closed when its initialize
    // returns (opened() retires it under shutdown).
    closing.forEach(this::retireQuietly);
    super.destroy();
  }

  /**
   * Reads the session id the transport answers an initialize with, handing it to {@code onId} the
   * moment it is set, before any of the answer is sent.
   */
  private static final class SessionIdCapture extends HttpServletResponseWrapper {
    private final Consumer<String> onId;
    String id;

    SessionIdCapture(HttpServletResponse response, Consumer<String> onId) {
      super(response);
      this.onId = onId;
    }

    @Override
    public void setHeader(String name, String value) {
      capture(name, value);
      super.setHeader(name, value);
    }

    @Override
    public void addHeader(String name, String value) {
      capture(name, value);
      super.addHeader(name, value);
    }

    private void capture(String name, String value) {
      if (id == null
          && HttpHeaders.MCP_SESSION_ID.equalsIgnoreCase(name)
          && value != null
          && !value.isBlank()) {
        id = value;
        onId.accept(value);
      }
    }
  }

  /** The servlet request's headers, as the SDK's validator reads them. */
  private record Headers(HttpServletRequest request) implements HeaderAccessor {
    @Override
    public List<String> getHeader(String name) {
      return Collections.list(request.getHeaders(name));
    }

    @Override
    public List<String> getHeaderNames() {
      return Collections.list(request.getHeaderNames());
    }
  }

  /** A request whose body was read here, replayed to the transport. */
  private static final class Replayed extends HttpServletRequestWrapper {
    private final byte[] body;

    Replayed(HttpServletRequest request, byte[] body) {
      super(request);
      this.body = body;
    }

    @Override
    public ServletInputStream getInputStream() {
      var in = new ByteArrayInputStream(body);
      return new ServletInputStream() {
        @Override
        public int read() {
          return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) {
          return in.read(b, off, len);
        }

        @Override
        public boolean isFinished() {
          return in.available() == 0;
        }

        @Override
        public boolean isReady() {
          return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
          throw new UnsupportedOperationException("synchronous replay");
        }
      };
    }

    @Override
    public BufferedReader getReader() {
      return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }

    @Override
    public int getContentLength() {
      return body.length;
    }

    @Override
    public long getContentLengthLong() {
      return body.length;
    }
  }
}
