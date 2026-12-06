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
package com.integrallis.memory.mcp;

import com.integrallis.memory.api.security.Principal;

/**
 * Who a tool call or a resource read acts as, from the {@code userId} and {@code agentId} it names
 * (#458 S1). Over MCP stdio the process is bound to one user and the call's fields name the
 * principal ({@link #ASSERTED}); the server's {@code /memories/tools/{name}} route installs its
 * credential resolver instead, so a call acts as the credential's principal with the fields
 * narrowed against it.
 */
public interface ToolCallers {

  /**
   * The principal a call acts as.
   *
   * @param tenant the catalog's tenant
   * @param userId the partition the call names
   * @param agentId the agent the call names; blank for none
   */
  Principal principal(String tenant, String userId, String agentId);

  /**
   * The agent a call's scope is narrowed to: the named one, or blank for none. A resolver bound to
   * an agent credential answers that agent whether or not the call names it.
   */
  default String agent(String agentId) {
    return agentId;
  }

  /**
   * The tenant a call acts in, given the catalog's configured one: that one, unless the caller is
   * bound to another.
   */
  default String tenant(String configured) {
    return configured;
  }

  /** The call names its principal: the user, or the agent it names acting for the user (#83). */
  ToolCallers ASSERTED = new Asserted();

  /** {@link #ASSERTED}. */
  final class Asserted implements ToolCallers {
    private Asserted() {}

    @Override
    public Principal principal(String tenant, String userId, String agentId) {
      return agentId == null || agentId.isBlank()
          ? Principal.user(userId, tenant)
          : Principal.agent(agentId, tenant, userId);
    }
  }
}
