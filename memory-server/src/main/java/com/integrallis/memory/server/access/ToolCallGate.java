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
package com.integrallis.memory.server.access;

import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.mcp.MemoryToolSpec;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The checks every call of the tool catalog passes on the server before it runs, whichever surface
 * it arrives on: {@code POST /api/v1/memories/tools/{name}} and the MCP endpoint ({@code
 * /api/v1/mcp}, #46) both call {@link #admit}, so the two cannot apply different rules.
 *
 * <ul>
 *   <li>An argument the tool does not declare is refused, naming it (#471): the handler would drop
 *       it.
 *   <li>Under a credential (#458 S1) the call is narrowed before the tool runs: the catalog writes
 *       with the {@code AGENT_TOOL} authority, so a credential that may not write with it may not
 *       call the catalog at all, and the {@code userId} and {@code agentId} the call names must be
 *       within the credential (otherwise the tenant must be).
 * </ul>
 */
public final class ToolCallGate {

  private ToolCallGate() {}

  /**
   * The catalog's tools that only read (#459 S3): a partition {@code READER} may call them, and a
   * service's {@code ingest} capability admits none of them. Every other tool, one added later
   * included, is a write until it is listed here.
   */
  public static final java.util.Set<String> READ_TOOLS =
      java.util.Set.of(
          "memory_search",
          "memory_source_search",
          "memory_get",
          "working_memory_get",
          "task_status",
          "memory_types_list");

  /**
   * Refuses a call the server does not serve.
   *
   * @param spec the tool called
   * @param arguments the call's arguments as sent
   * @param tenant the tenant the catalog acts in for this caller
   * @throws IllegalArgumentException for an argument the tool does not declare (400 on REST, a
   *     {@code Cannot do that} answer over MCP)
   * @throws IdentityRefused for an authority, partition, agent or tenant beyond the credential (403
   *     on REST, a {@code Not permitted} answer over MCP)
   */
  public static void admit(MemoryToolSpec spec, Map<String, ?> arguments, String tenant) {
    var declared =
        spec.parameters().stream()
            .map(MemoryToolSpec.Parameter::name)
            .collect(Collectors.toCollection(TreeSet::new));
    var unknown = new TreeSet<>(arguments.keySet());
    unknown.removeAll(declared);
    if (!unknown.isEmpty()) {
      throw new IllegalArgumentException(
          "unknown fields " + unknown + "; tool " + spec.name() + " takes " + declared);
    }
    var caller = RequestIdentity.current();
    if (caller.asserted()) {
      return;
    }
    // What the call does decides the membership gate, never the route it came by (#459 S3).
    RequestIdentity.declare(
        READ_TOOLS.contains(spec.name())
            ? RequestIdentity.Access.READ
            : RequestIdentity.Access.WRITE);
    caller.authority(WriteAuthority.AGENT_TOOL);
    var userId = arguments.get("userId");
    if (userId != null && !String.valueOf(userId).isBlank()) {
      var agentId = arguments.get("agentId");
      caller.principal(
          tenant, String.valueOf(userId), agentId == null ? null : String.valueOf(agentId));
    } else {
      caller.tenant(tenant);
    }
  }
}
