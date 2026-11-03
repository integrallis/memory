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
package com.integrallis.memory.api.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * How agents are isolated from each other within a segment (#83).
 *
 * <p>Off by default in every respect, which is the configuration every measurement used: no scope
 * component is required, and an agent acting for a user reads every memory in that user's segment.
 * A profile turns pieces on: {@code requireAgent} / {@code requireSession} refuse a write whose
 * scope lacks that component; {@code agentPrivate} makes a memory an agent wrote readable by other
 * agents only through an {@link AgentGrant}. Memories no agent owns, and the user the agents act
 * for, are unaffected.
 */
public record IsolationPolicy(
    boolean requireAgent, boolean requireSession, boolean agentPrivate, List<AgentGrant> grants) {

  public IsolationPolicy {
    grants = List.copyOf(Objects.requireNonNull(grants, "grants"));
  }

  /** Nothing required, nothing private: the behaviour before #83. */
  public static IsolationPolicy open() {
    return new IsolationPolicy(false, false, false, List.of());
  }

  /** The grant letting {@code reader} read {@code owner}'s memories, if one exists. */
  public Optional<AgentGrant> grantFor(String reader, String owner) {
    return grants.stream()
        .filter(g -> g.reader().equals(reader) && g.owner().equals(owner))
        .findFirst();
  }

  /** Grants as {@code reader>owner:cap} entries joined by {@code ;} or {@code ,}. */
  public static IsolationPolicy parse(
      boolean requireAgent, boolean requireSession, boolean agentPrivate, String grants) {
    var parsed = new ArrayList<AgentGrant>();
    if (grants != null) {
      for (var entry : grants.split("[;,]")) {
        if (entry.isBlank()) {
          continue;
        }
        var gt = entry.indexOf('>');
        var colon = entry.lastIndexOf(':');
        if (gt < 1 || colon < gt + 2) {
          throw new IllegalArgumentException(
              "agent grant '" + entry.trim() + "' is not reader>owner:cap");
        }
        try {
          parsed.add(
              new AgentGrant(
                  entry.substring(0, gt).trim(),
                  entry.substring(gt + 1, colon).trim(),
                  Integer.parseInt(entry.substring(colon + 1).trim())));
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException(
              "agent grant '" + entry.trim() + "' has no numeric cap", e);
        }
      }
    }
    return new IsolationPolicy(requireAgent, requireSession, agentPrivate, parsed);
  }

  /** {@code requireAgent=true requireSession=false agentPrivate=true grants=coder>planner:2}. */
  public String describe() {
    return "requireAgent="
        + requireAgent
        + " requireSession="
        + requireSession
        + " agentPrivate="
        + agentPrivate
        + " grants="
        + (grants.isEmpty()
            ? "none"
            : grants.stream().map(AgentGrant::describe).collect(Collectors.joining(",")));
  }
}
