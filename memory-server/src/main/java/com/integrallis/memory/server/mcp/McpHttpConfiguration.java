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
import com.integrallis.memory.server.profile.MemoryProfile;
import com.integrallis.memory.server.provenance.ServerConstruction;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MCP over HTTP (#46): {@code memory.server.mcp.enabled=true} ({@code MEMORY_MCP_ENABLED}) mounts
 * {@link McpHttpEndpoint} at {@value McpHttpEndpoint#PATH}. Off by default; with it off nothing is
 * mapped there and the path answers 404 like any other unknown route. {@code /api/v1/config}
 * reports {@code mcp} and {@code mcpEndpoint} either way.
 *
 * <p>The endpoint serves the tool catalog and the projection, so it is refused at start while
 * either HTTP surface is switched off ({@code memory.server.surfaces.tools} or {@code .projection},
 * #36): a surface reported off must be off on every route, and serving it here would contradict the
 * report.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "memory.server.mcp.enabled", havingValue = "true")
public class McpHttpConfiguration {

  @Bean
  McpHttpEndpoint mcpHttpEndpoint(
      Memory memory,
      MemoryProfile.Surfaces surfaces,
      @Value("${memory.server.tenant:default}") String tenant) {
    if (!surfaces.tools() || !surfaces.projection()) {
      throw new IllegalArgumentException(
          "memory.server.mcp.enabled=true serves the tool catalog and the projection, but"
              + " surfaces.tools="
              + surfaces.tools()
              + " and surfaces.projection="
              + surfaces.projection()
              + ": switch the surfaces on or the MCP endpoint off");
    }
    return new McpHttpEndpoint(memory, tenant, ServerConstruction.buildVersion());
  }

  @Bean
  ServletRegistrationBean<McpHttpEndpoint> mcpHttpEndpointRegistration(McpHttpEndpoint endpoint) {
    var registration = new ServletRegistrationBean<>(endpoint, McpHttpEndpoint.PATH);
    registration.setName("mcp");
    // The SDK's transport answers each request on an asynchronous response stream.
    registration.setAsyncSupported(true);
    return registration;
  }
}
