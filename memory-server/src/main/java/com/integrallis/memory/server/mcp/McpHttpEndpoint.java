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
import com.integrallis.memory.mcp.server.McpMemoryServer;
import com.integrallis.memory.server.access.CallerBinding;
import com.integrallis.memory.server.access.IdentityRefused;
import com.integrallis.memory.server.access.RequestIdentity;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * MCP over HTTP (#46, owner decision 2026-12-08): the stdio server's catalog and projection, as
 * memory-mcp-server's {@link McpMemoryServer} registers them, on the MCP Java SDK's Streamable HTTP
 * servlet transport ({@link HttpServletStreamableServerTransportProvider}) at {@link #PATH}.
 *
 * <p>It sits behind the server's own front door: {@code ApiTokenFilter} has already refused a
 * request without a credential (401) and bound the one it resolved, so nothing here reads a
 * credential. Who a request acts for is narrowed exactly as on the REST routes ({@link
 * RequestIdentity}): the optional {@code namespace} and {@code userId} query parameters name the
 * tenant and the partition, defaulting under a credential to its one tenant and its own id; one the
 * credential does not reach is a 403 before the transport sees the request. Under asserted identity
 * (the bootstrap token) {@code userId} is required, as on every REST route.
 *
 * <p>One {@link McpMemoryServer} per (credential binding, tenant, user), each on its own transport,
 * because the SDK serves one resource listing per server and a listing is the caller's projection.
 * A session therefore belongs to the binding that opened it: another credential presenting its id
 * reaches a different transport and finds no such session (404). Every tool call and resource read
 * runs with its own request's identity in force, so {@link RequestIdentity#TOOLS} narrows each
 * call's {@code userId} and {@code agentId} against the credential that sent it.
 *
 * <p>Not covered: servers are kept until shutdown (idle sessions are swept by the SDK, the server
 * objects are not), and the transport's Origin-header validation is left at the SDK default (none):
 * the credential is the guard, as on every other route.
 */
public final class McpHttpEndpoint extends HttpServlet {

  private static final long serialVersionUID = 1L;

  /** Where the endpoint answers. */
  public static final String PATH = "/api/v1/mcp";

  /** The transport-context key the servlet request travels under to the handlers. */
  static final String REQUEST = HttpServletRequest.class.getName();

  /** One per caller: who it is, in which tenant, for which partition. */
  private record Key(CallerBinding binding, String tenant, String user) {}

  private record Served(
      HttpServletStreamableServerTransportProvider transport, McpMemoryServer server) {}

  private final transient Memory memory;
  private final String configuredTenant;
  private final String version;
  private final transient Map<Key, Served> served = new ConcurrentHashMap<>();

  /**
   * @param memory the server's memory
   * @param configuredTenant {@code memory.server.tenant}, the tool catalog's configured tenant
   * @param version the version reported at initialization
   */
  public McpHttpEndpoint(Memory memory, String configuredTenant, String version) {
    this.memory = Objects.requireNonNull(memory, "memory");
    this.configuredTenant = Objects.requireNonNull(configuredTenant, "configuredTenant");
    this.version = Objects.requireNonNull(version, "version");
  }

  @Override
  protected void service(HttpServletRequest request, HttpServletResponse response)
      throws ServletException, IOException {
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
    served.computeIfAbsent(key, this::open).transport().service(request, response);
  }

  /**
   * The caller a request is served as: its binding, the tenant its {@code namespace} names (or the
   * tool catalog's tenant for the credential), and the partition its {@code userId} names (or the
   * credential's own id), refused when the credential does not reach them.
   */
  private Key keyOf(HttpServletRequest request) {
    var identity = RequestIdentity.current();
    var namespace = request.getParameter("namespace");
    var tenant =
        namespace == null || namespace.isBlank()
            ? identity.toolTenant(configuredTenant)
            : identity.tenant(namespace);
    var user = request.getParameter("userId");
    if (user == null || user.isBlank()) {
      if (identity.asserted()) {
        throw new IllegalArgumentException(
            "userId is required: under asserted identity the request names its user");
      }
      user = identity.binding().principal().orElseThrow();
    }
    // Refuses a tenant or partition the credential does not reach, as every route does.
    identity.principal(tenant, user, null);
    return new Key(identity.binding(), tenant, user);
  }

  private Served open(Key key) {
    var transport =
        HttpServletStreamableServerTransportProvider.builder()
            .mcpEndpoint(PATH)
            .contextExtractor(request -> McpTransportContext.create(Map.of(REQUEST, request)))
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
            .version(version)
            .build(transport);
    return new Served(transport, server);
  }

  /**
   * Puts the request a call arrived on in force on this thread, so {@link RequestIdentity#current}
   * reads that request's binding whichever thread the SDK runs the handler on.
   */
  private static com.integrallis.memory.mcp.server.CallScope.Entered enter(
      McpTransportContext context) {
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

  @Override
  public void destroy() {
    for (var each : List.copyOf(served.values())) {
      // Closing the server closes its transport and the sessions on it.
      each.server().close();
    }
    served.clear();
    super.destroy();
  }
}
