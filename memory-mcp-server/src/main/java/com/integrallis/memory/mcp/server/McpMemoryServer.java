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
package com.integrallis.memory.mcp.server;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.mcp.MemoryResourceSpec;
import com.integrallis.memory.mcp.MemoryResources;
import com.integrallis.memory.mcp.MemoryToolSpec;
import com.integrallis.memory.mcp.MemoryTools;
import com.integrallis.memory.security.SecuredMemoryStore;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The memory-mcp tool catalog ({@link MemoryTools}, plus any host-bound specs such as the guarded
 * tools) and the projection resources ({@link MemoryResources}) served over the official MCP Java
 * SDK (#46).
 *
 * <p>One server acts for one principal: {@code Principal.user(user, tenant)}, exactly the principal
 * {@link MemoryTools} builds from a call's {@code userId}. The catalog's schemas keep their {@code
 * userId} parameter, so the tools read the same through every host, but a call naming any other
 * user is refused in the tool's channel: a stdio server is one client's process, and a tool is not
 * a way to act for somebody else.
 *
 * <p>Nothing crosses the tool boundary as an exception. A refusal ({@code Not permitted: ...}) or a
 * malformed call ({@code Cannot do that: ...}) from the catalog, and any exception a host-bound
 * spec throws, come back as a {@code CallToolResult} with {@code isError} set and the reason as
 * text, which is the channel MCP gives a model to read and act on. Only protocol faults (an unknown
 * tool, an unknown resource uri) are JSON-RPC errors, as the protocol defines them.
 *
 * <p>Resources are the user's projection, one per file. The SDK serves a registered list, so after
 * every tool call the list is reconciled with the projection (files added, removed or re-described
 * are re-registered, and the SDK notifies the client that the list changed). Reads always render
 * the projection afresh through {@link MemoryResources#read}.
 */
public final class McpMemoryServer implements AutoCloseable {

  /** The implementation name the server reports at initialization. */
  public static final String NAME = "integrallis-memory";

  private static final String NOT_PERMITTED = "Not permitted: ";
  private static final String CANNOT = "Cannot do that: ";
  private static final String MIME = "text/markdown";

  /**
   * The tools a read-only server answers (#46 review): they read and write nothing. Every other
   * tool, catalog or host-bound, is refused before it runs, whatever principal or agentId the call
   * names: read-only means write-free, and a list of what may run cannot miss a new writing tool.
   */
  static final java.util.Set<String> READ_TOOLS =
      java.util.Set.of(
          "memory_search",
          "memory_source_search",
          "memory_get",
          "working_memory_get",
          "task_status",
          "memory_types_list");

  private final MemoryResources resources;
  private final String user;
  private final boolean readOnly;
  private final McpSyncServer server;
  private final Map<String, McpSchema.Resource> published = new ConcurrentHashMap<>();

  private McpMemoryServer(Builder builder, McpServerTransportProvider transport) {
    this.user = builder.user;
    this.readOnly = builder.readOnly;
    this.resources = new MemoryResources(builder.memory, builder.tenant);
    if (builder.readOnly) {
      builder.memory.attach(
          Principal.user(builder.user, builder.tenant),
          MemoryScope.of(builder.tenant, builder.user),
          AccessMode.READ_ONLY);
    }
    var tools = new ArrayList<McpServerFeatures.SyncToolSpecification>();
    var catalog = new MemoryTools(builder.memory, builder.tenant);
    for (var spec : (builder.readOnly ? catalog.withoutReadWriteBack() : catalog).specs()) {
      tools.add(bind(spec));
    }
    for (var spec : builder.extraTools) {
      tools.add(bind(spec));
    }
    var initial = new ArrayList<McpServerFeatures.SyncResourceSpecification>();
    for (var spec : resources.list(user)) {
      var resource = resourceOf(spec);
      published.put(resource.uri(), resource);
      initial.add(new McpServerFeatures.SyncResourceSpecification(resource, this::read));
    }
    this.server =
        McpServer.sync(transport)
            .serverInfo(NAME, builder.version)
            .instructions(
                "Long-term memory for user "
                    + builder.user
                    + " in tenant "
                    + builder.tenant
                    + (builder.readOnly ? " (read-only)" : "")
                    + ". Resources are the memory projected as files: read MEMORY.md first."
                    + " Tools store, search and retire memories.")
            .capabilities(
                McpSchema.ServerCapabilities.builder().tools(false).resources(false, true).build())
            .tools(tools)
            .resources(initial)
            .build();
  }

  /**
   * Starts assembling a server over {@code memory}, acting for {@code user} in {@code tenant}.
   *
   * @param memory the memory the tools and resources read and write
   * @param tenant the tenant every scope and principal carries, as {@link MemoryTools} takes it
   * @param user the one user this server acts for
   * @return a builder
   */
  public static Builder builder(Memory memory, String tenant, String user) {
    return new Builder(memory, tenant, user);
  }

  /** The tool names the server registered, in registration order. */
  public List<String> toolNames() {
    return server.listTools().stream().map(McpSchema.Tool::name).toList();
  }

  @Override
  public void close() {
    server.closeGracefully();
  }

  /**
   * The MCP tool definition of a catalog spec: an object schema with one property per {@link
   * MemoryToolSpec.Parameter} (its type and description), the required ones listed in order.
   */
  static McpSchema.Tool toolOf(MemoryToolSpec spec) {
    var properties = new LinkedHashMap<String, Object>();
    var required = new ArrayList<String>();
    for (var parameter : spec.parameters()) {
      properties.put(
          parameter.name(),
          Map.of("type", parameter.type(), "description", parameter.description()));
      if (parameter.required()) {
        required.add(parameter.name());
      }
    }
    var schema = new LinkedHashMap<String, Object>();
    schema.put("type", "object");
    schema.put("properties", properties);
    if (!required.isEmpty()) {
      schema.put("required", List.copyOf(required));
    }
    return McpSchema.Tool.builder(spec.name(), schema).description(spec.description()).build();
  }

  // ------------------------------------------------------------------

  private McpServerFeatures.SyncToolSpecification bind(MemoryToolSpec spec) {
    return McpServerFeatures.SyncToolSpecification.builder()
        .tool(toolOf(spec))
        .callHandler((exchange, request) -> call(spec, request.arguments()))
        .build();
  }

  private McpSchema.CallToolResult call(MemoryToolSpec spec, Map<String, Object> raw) {
    var arguments = new HashMap<String, Object>();
    if (raw != null) {
      // JSON null is an absent argument to the catalog, whose specs copy with Map.copyOf.
      raw.forEach(
          (key, value) -> {
            if (value != null) {
              arguments.put(key, value);
            }
          });
    }
    String answer;
    boolean error;
    var named = arguments.get("userId");
    if (named != null && !user.equals(String.valueOf(named))) {
      answer = NOT_PERMITTED + "this server acts for user " + user + ", not " + named;
      error = true;
    } else if (readOnly && !READ_TOOLS.contains(spec.name())) {
      answer = NOT_PERMITTED + "this server is read-only, and " + spec.name() + " writes";
      error = true;
    } else {
      try {
        answer = spec.call(arguments);
        error = answer.startsWith(NOT_PERMITTED) || answer.startsWith(CANNOT);
      } catch (SecuredMemoryStore.AccessDeniedException
          | SecuredMemoryStore.ReadOnlyAttachmentException denied) {
        answer = NOT_PERMITTED + denied.getMessage();
        error = true;
      } catch (RuntimeException failed) {
        answer =
            CANNOT
                + (failed.getMessage() == null
                    ? failed.getClass().getSimpleName()
                    : failed.getMessage());
        error = true;
      } finally {
        afterCall();
      }
    }
    return McpSchema.CallToolResult.builder().addTextContent(answer).isError(error).build();
  }

  private McpSchema.ReadResourceResult read(
      McpSyncServerExchange exchange, McpSchema.ReadResourceRequest request) {
    var uri = request.uri();
    var text = resources.read(uri, user, null).orElse(null);
    if (text == null) {
      republishResources();
      throw McpError.RESOURCE_NOT_FOUND.apply(uri);
    }
    var listed = published.get(uri);
    var mime = listed == null ? MIME : listed.mimeType();
    return McpSchema.ReadResourceResult.builder(
            List.of(McpSchema.TextResourceContents.builder(uri, text).mimeType(mime).build()))
        .build();
  }

  /**
   * Reconciles the resources after a call without letting a failure to do so replace the call's
   * answer: the tool has already run, and the next call reconciles again.
   */
  private void afterCall() {
    try {
      republishResources();
    } catch (RuntimeException failed) {
      System.err.println("[memory-mcp-server] resource list not refreshed: " + failed);
    }
  }

  /** Reconciles the registered resources with the user's current projection. */
  private synchronized void republishResources() {
    var current = new LinkedHashMap<String, McpSchema.Resource>();
    for (var spec : resources.list(user)) {
      var resource = resourceOf(spec);
      current.put(resource.uri(), resource);
    }
    for (var uri : List.copyOf(published.keySet())) {
      if (!current.containsKey(uri)) {
        server.removeResource(uri);
        published.remove(uri);
      }
    }
    current.forEach(
        (uri, resource) -> {
          if (!resource.equals(published.get(uri))) {
            server.addResource(
                new McpServerFeatures.SyncResourceSpecification(resource, this::read));
            published.put(uri, resource);
          }
        });
  }

  private static McpSchema.Resource resourceOf(MemoryResourceSpec spec) {
    return McpSchema.Resource.builder(spec.uri(), spec.name())
        .description(spec.description())
        .mimeType(spec.mimeType())
        .build();
  }

  /** Assembles a {@link McpMemoryServer}. */
  public static final class Builder {
    private final Memory memory;
    private final String tenant;
    private final String user;
    private final List<MemoryToolSpec> extraTools = new ArrayList<>();
    private boolean readOnly;
    private String version = "dev";

    private Builder(Memory memory, String tenant, String user) {
      this.memory = Objects.requireNonNull(memory, "memory");
      this.tenant = requireText(tenant, "tenant");
      this.user = requireText(user, "user");
    }

    /**
     * Attaches the user to their scope read-only before serving: writes are then refused by the
     * secured store on every path and answered as {@code Not permitted}, and every resource says it
     * is read-only. An attachment narrows and never widens, so this cannot be undone on the same
     * memory.
     *
     * @param readOnly whether to attach read-only
     * @return this builder
     */
    public Builder readOnly(boolean readOnly) {
      this.readOnly = readOnly;
      return this;
    }

    /**
     * Adds host-bound specs after the catalog, such as {@code GuardedMemoryTools.specs()}. They are
     * bound the same way: schema from their parameters, failures answered in the tool's channel.
     *
     * @param specs the specs to add, in order
     * @return this builder
     */
    public Builder tools(List<MemoryToolSpec> specs) {
      extraTools.addAll(List.copyOf(specs));
      return this;
    }

    /**
     * The version reported at initialization.
     *
     * @param version the implementation version
     * @return this builder
     */
    public Builder version(String version) {
      this.version = requireText(version, "version");
      return this;
    }

    /**
     * Builds and starts the server on {@code transport}.
     *
     * @param transport the SDK transport provider, for example a stdio one
     * @return the running server
     */
    public McpMemoryServer build(McpServerTransportProvider transport) {
      return new McpMemoryServer(this, Objects.requireNonNull(transport, "transport"));
    }

    private static String requireText(String value, String what) {
      Objects.requireNonNull(value, what);
      if (value.isBlank()) {
        throw new IllegalArgumentException(what + " must not be blank");
      }
      return value;
    }
  }
}
