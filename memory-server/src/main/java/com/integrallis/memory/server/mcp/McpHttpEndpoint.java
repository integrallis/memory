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
import io.modelcontextprotocol.server.transport.HeaderAccessor;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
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
 *       origin outside the allowed list is 403, a host outside it is the SDK validator's 421;
 *   <li>who it acts for, narrowed exactly as on the REST routes ({@link RequestIdentity}): the
 *       optional {@code namespace} and {@code userId} query parameters, defaulting under a
 *       credential to its one tenant and its own id; beyond the credential is 403, and under
 *       asserted identity a missing {@code userId} is 400;
 *   <li>a request for a caller with no server yet is served only when it is an {@code initialize}
 *       request; anything else finds no session (404).
 * </ol>
 *
 * <p>One {@link McpMemoryServer} per (credential binding, tenant, user), each on its own transport,
 * because the SDK serves one resource listing per server and a listing is the caller's projection.
 * A session therefore belongs to the binding that opened it: another credential presenting its id
 * reaches a different transport and finds no such session (404). At most {@code maxCallers} are
 * kept: the least recently used is closed (its sessions with it) to make room, one idle for {@link
 * #IDLE} is closed when the endpoint is next used, and every credential-bound one is closed when
 * the principals file reloads, so a changed grant never keeps a session; a closed caller's client
 * gets 404 and initializes again, as the transport spec says. The transports run no threads of
 * their own (no keep-alive pings, no per-transport session sweeper): this eviction is the sweep.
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

  /** How long a caller's server is kept without a request. */
  public static final Duration IDLE = Duration.ofMinutes(30);

  /** The largest {@code initialize} body read before a caller's server exists. */
  static final int INITIALIZE_MAX_BYTES = 1 << 20;

  /** The transport-context key the servlet request travels under to the handlers. */
  static final String REQUEST = HttpServletRequest.class.getName();

  private static final long SCAN_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

  /** One per caller: who it is, in which tenant, for which partition. */
  private record Key(CallerBinding binding, String tenant, String user) {}

  /** A caller's server, its transport and when a request last reached it. */
  private static final class Served {
    final HttpServletStreamableServerTransportProvider transport;
    final McpMemoryServer server;
    volatile long lastUsed = System.nanoTime();

    Served(HttpServletStreamableServerTransportProvider transport, McpMemoryServer server) {
      this.transport = transport;
      this.server = server;
    }
  }

  private final transient Memory memory;
  private final String configuredTenant;
  private final String version;
  private final transient ServerHttpHeaderValidator headers;
  private final transient IdentityResolver identity;
  private final int maxCallers;

  /** Access order, guarded by itself. */
  private final transient LinkedHashMap<Key, Served> served = new LinkedHashMap<>(16, 0.75f, true);

  private transient long principalsGeneration;
  private transient long nextScan = System.nanoTime() + SCAN_EVERY_NANOS;

  /**
   * @param memory the server's memory
   * @param configuredTenant {@code memory.server.tenant}, the tool catalog's configured tenant
   * @param version the version reported at initialization
   * @param headers the {@code Origin} and {@code Host} check
   * @param identity the server's credential resolver, whose principals file's reloads close the
   *     credential-bound callers
   * @param maxCallers how many callers' servers are kept at once
   */
  public McpHttpEndpoint(
      Memory memory,
      String configuredTenant,
      String version,
      ServerHttpHeaderValidator headers,
      IdentityResolver identity,
      int maxCallers) {
    if (maxCallers < 1) {
      throw new IllegalArgumentException("memory.server.mcp.max-callers must be positive");
    }
    this.memory = Objects.requireNonNull(memory, "memory");
    this.configuredTenant = Objects.requireNonNull(configuredTenant, "configuredTenant");
    this.version = Objects.requireNonNull(version, "version");
    this.headers = Objects.requireNonNull(headers, "headers");
    this.identity = Objects.requireNonNull(identity, "identity");
    this.maxCallers = maxCallers;
    this.principalsGeneration = generation();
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
    var closing = new ArrayList<Served>();
    Served target;
    synchronized (served) {
      sweep(closing);
      target = served.get(key);
    }
    close(closing);
    var forward = request;
    if (target == null) {
      // Nothing is opened for a request that does not start a session.
      if (!"POST".equals(request.getMethod())) {
        response.sendError(HttpServletResponse.SC_NOT_FOUND, "no MCP session for this caller");
        return;
      }
      var body = readCapped(request);
      if (body == null) {
        response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        return;
      }
      if (!isInitialize(body)) {
        response.sendError(HttpServletResponse.SC_NOT_FOUND, "no MCP session for this caller");
        return;
      }
      forward = new Replayed(request, body);
      synchronized (served) {
        target = served.get(key);
        if (target == null) {
          while (served.size() >= maxCallers) {
            var eldest = served.entrySet().iterator().next();
            closing.add(eldest.getValue());
            served.remove(eldest.getKey());
          }
          target = open(key);
          served.put(key, target);
        }
      }
      close(closing);
    }
    target.lastUsed = System.nanoTime();
    target.transport.service(forward, response);
  }

  /** How many callers' servers are open, for {@code /api/v1/config}. */
  public int callers() {
    synchronized (served) {
      return served.size();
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
    // Refuses a tenant or partition the credential does not reach, as every route does.
    caller.principal(tenant, user, null);
    return new Key(caller.binding(), tenant, user);
  }

  /**
   * Under the lock: drops every credential-bound caller when the principals file reloaded, and, at
   * most once a minute, every caller idle for {@link #IDLE}.
   */
  private void sweep(List<Served> closing) {
    var generation = generation();
    if (generation != principalsGeneration) {
      principalsGeneration = generation;
      served
          .entrySet()
          .removeIf(
              e -> {
                if (e.getKey().binding().asserted()) {
                  return false;
                }
                closing.add(e.getValue());
                return true;
              });
    }
    var now = System.nanoTime();
    if (now - nextScan < 0) {
      return;
    }
    nextScan = now + SCAN_EVERY_NANOS;
    served
        .entrySet()
        .removeIf(
            e -> {
              if (now - e.getValue().lastUsed < IDLE.toNanos()) {
                return false;
              }
              closing.add(e.getValue());
              return true;
            });
  }

  private long generation() {
    return identity.principals().map(f -> f.generation()).orElse(0L);
  }

  private static void close(List<Served> closing) {
    for (var each : closing) {
      // Closing the server closes its transport and the sessions on it.
      each.server.close();
    }
    closing.clear();
  }

  private Served open(Key key) {
    var transport =
        HttpServletStreamableServerTransportProvider.builder()
            .mcpEndpoint(PATH)
            .contextExtractor(request -> McpTransportContext.create(Map.of(REQUEST, request)))
            .httpHeaderValidator(headers)
            // No threads per caller: the endpoint's own eviction closes idle callers.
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
    return new Served(transport, server);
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

  /** The body, or null when it is longer than {@link #INITIALIZE_MAX_BYTES}. */
  private static byte[] readCapped(HttpServletRequest request) throws IOException {
    if (request.getContentLengthLong() > INITIALIZE_MAX_BYTES) {
      return null;
    }
    var out = new ByteArrayOutputStream();
    var in = request.getInputStream();
    var buffer = new byte[8192];
    int read;
    while ((read = in.read(buffer)) != -1) {
      out.write(buffer, 0, read);
      if (out.size() > INITIALIZE_MAX_BYTES) {
        return null;
      }
    }
    return out.toByteArray();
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
    var closing = new ArrayList<Served>();
    synchronized (served) {
      closing.addAll(served.values());
      served.clear();
    }
    close(closing);
    super.destroy();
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
