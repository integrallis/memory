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
import com.integrallis.memory.server.access.ApiAccessConfiguration;
import com.integrallis.memory.server.access.IdentityResolver;
import com.integrallis.memory.server.profile.MemoryProfile;
import com.integrallis.memory.server.provenance.ServerConstruction;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * <p>DNS rebinding (the transport spec's MUST): a request whose {@code Origin} is not a loopback
 * origin or one of {@code memory.server.mcp.allowed-origins} is 403; one whose {@code Host} is not
 * a loopback name, the bind address, or one of {@code memory.server.mcp.allowed-hosts} is refused
 * (421, the SDK validator's status). On a wildcard bind ({@code 0.0.0.0}, as the container image
 * sets) the server cannot know the names it is reached by, so the {@code Host} check applies only
 * when {@code allowed-hosts} lists them, and that is logged at start.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "memory.server.mcp.enabled", havingValue = "true")
public class McpHttpConfiguration {

  private static final Logger log = LoggerFactory.getLogger(McpHttpConfiguration.class);

  /** The loopback names a browser or a local client reaches the server by. */
  private static final List<String> LOOPBACK_HOSTS = List.of("localhost", "127.0.0.1", "[::1]");

  @Bean
  McpHttpEndpoint mcpHttpEndpoint(
      Memory memory,
      MemoryProfile.Surfaces surfaces,
      ApiAccess access,
      IdentityResolver identity,
      ApiAccessConfiguration.Bind bind,
      @Value("${memory.server.tenant:default}") String tenant,
      @Value("${memory.server.mcp.allowed-origins:}") String allowedOrigins,
      @Value("${memory.server.mcp.allowed-hosts:}") String allowedHosts,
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
        headers(bind.address(), list(allowedOrigins), list(allowedHosts)),
        identity,
        maxSessions,
        maxPerCredential,
        idleTimeout);
  }

  /** The {@code Origin} and {@code Host} check for a server bound to {@code bind}. */
  static ServerHttpHeaderValidator headers(
      String bind, List<String> extraOrigins, List<String> extraHosts) {
    var origins = new ArrayList<String>();
    for (var host : LOOPBACK_HOSTS) {
      origins.add("http://" + host + ":*");
      origins.add("https://" + host + ":*");
    }
    origins.addAll(extraOrigins);
    var hosts = new ArrayList<String>();
    if (wildcard(bind) && extraHosts.isEmpty()) {
      log.warn(
          "memory.server.mcp: bound to {}, so the Host header of MCP requests is not checked; list"
              + " the names clients use in memory.server.mcp.allowed-hosts to check it",
          bind);
    } else {
      LOOPBACK_HOSTS.forEach(h -> hosts.add(h + ":*"));
      if (!wildcard(bind)) {
        var named = bind.contains(":") && !bind.startsWith("[") ? "[" + bind + "]" : bind;
        hosts.add(named + ":*");
      }
      hosts.addAll(extraHosts);
    }
    return DefaultServerTransportSecurityValidator.builder()
        .allowedOrigins(origins)
        .allowedHosts(hosts)
        .build();
  }

  private static boolean wildcard(String bind) {
    try {
      return InetAddress.getByName(bind).isAnyLocalAddress();
    } catch (UnknownHostException e) {
      return false;
    }
  }

  private static List<String> list(String value) {
    return value == null || value.isBlank()
        ? List.of()
        : Arrays.stream(value.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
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
