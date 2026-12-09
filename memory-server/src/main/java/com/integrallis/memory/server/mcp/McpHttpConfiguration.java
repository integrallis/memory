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
import com.integrallis.memory.server.access.ApiAccess;
import com.integrallis.memory.server.access.HostOriginFilter;
import com.integrallis.memory.server.access.IdentityResolver;
import com.integrallis.memory.server.profile.MemoryProfile;
import com.integrallis.memory.server.provenance.ServerConstruction;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MCP over HTTP (#46): {@code memory.server.mcp.enabled=true} ({@code MEMORY_MCP_ENABLED}) mounts
 * {@link McpHttpEndpoint} at {@value McpHttpEndpoint#PATH}. Off by default; with it off nothing is
 * mapped there and the path answers 404 like any other unknown route. {@code /api/v1/config}
 * reports {@code mcp}, {@code mcpEndpoint} and {@code mcpSessions} either way.
 *
 * <p>Refused at start:
 *
 * <ul>
 *   <li>with {@code memory.server.auth=none}: an MCP endpoint anyone can reach acts for anyone;
 *   <li>while either HTTP surface is switched off ({@code memory.server.surfaces.tools} or {@code
 *       .projection}, #36): the endpoint serves both, and a surface reported off must be off on
 *       every route.
 * </ul>
 *
 * <p>DNS rebinding (the transport spec's MUST): the server-wide {@link HostOriginFilter} refuses a
 * foreign {@code Origin} or {@code Host} with 403 before any route, this one included, and the
 * transport's own validator applies the same rule from the same settings ({@code
 * memory.server.allowed-origins} and {@code memory.server.allowed-hosts}, #678), so the two cannot
 * disagree.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "memory.server.mcp.enabled", havingValue = "true")
public class McpHttpConfiguration {

  @Bean
  McpHttpEndpoint mcpHttpEndpoint(
      Memory memory,
      MemoryProfile.Surfaces surfaces,
      ApiAccess access,
      IdentityResolver identity,
      HostOriginFilter hostOrigin,
      @Value("${memory.server.tenant:default}") String tenant,
      @Value("${memory.server.mcp.max-sessions:256}") int maxSessions,
      @Value("${memory.server.mcp.max-sessions-per-credential:16}") int maxPerCredential,
      @Value("${memory.server.mcp.session-idle-timeout:PT30M}") java.time.Duration idleTimeout) {
    if (ApiAccess.Mode.parse(access.mode()) == ApiAccess.Mode.NONE) {
      throw new IllegalArgumentException(
          "memory.server.mcp.enabled=true with memory.server.auth=none: the MCP endpoint would act"
              + " for anyone who can reach the server. Require a credential or switch MCP off.");
    }
    if (!surfaces.tools() || !surfaces.projection()) {
      throw new IllegalArgumentException(
          "memory.server.mcp.enabled=true serves the tool catalog and the projection, but"
              + " surfaces.tools="
              + surfaces.tools()
              + " and surfaces.projection="
              + surfaces.projection()
              + ": switch the surfaces on or the MCP endpoint off");
    }
    return new McpHttpEndpoint(
        memory,
        tenant,
        ServerConstruction.buildVersion(),
        headers(hostOrigin),
        identity,
        maxSessions,
        maxPerCredential,
        idleTimeout);
  }

  /**
   * The transport's {@code Origin} and {@code Host} check: {@link HostOriginFilter#admits}, refused
   * with 403 as on every route.
   */
  static ServerHttpHeaderValidator headers(HostOriginFilter hostOrigin) {
    return headers -> {
      var origin = first(headers.getHeader("Origin"));
      var host = first(headers.getHeader("Host"));
      if (!hostOrigin.admits(origin, host)) {
        throw new ServerTransportSecurityException(403, "Forbidden");
      }
    };
  }

  private static String first(List<String> values) {
    return values == null || values.isEmpty() ? null : values.getFirst();
  }

  @Bean
  ServletRegistrationBean<McpHttpEndpoint> mcpHttpEndpointRegistration(McpHttpEndpoint endpoint) {
    var registration = new ServletRegistrationBean<>(endpoint, McpHttpEndpoint.PATH);
    registration.setName("mcp");
    // The SDK's transport answers each request on an asynchronous response stream.
    registration.setAsyncSupported(true);
    // Initialized with the server, so the idle-session sweeper runs from start to destroy.
    registration.setLoadOnStartup(1);
    return registration;
  }
}
