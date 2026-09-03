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
package com.integrallis.memory.workbench.compat;

import com.integrallis.memory.workbench.MemoryRig;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * The reference MCP tool surface: plain-string results shaped for an LLM to read, exactly as the
 * chat page's instrumented tools and the MCP server expose them.
 */
@Service
public class MemoryMcpTools {

  private final MemoryRig rig;

  public MemoryMcpTools(MemoryRig rig) {
    this.rig = rig;
  }

  public String storeMemory(
      String text,
      String memoryType,
      String userId,
      String sessionId,
      List<String> topics,
      List<String> entities) {
    var record = rig.store(null, userId, memoryType, text, topics, entities);
    return "Stored memory " + record.id() + " of type " + record.typeId();
  }

  public String searchMemories(
      String query, String userId, String memoryType, List<String> topics, Integer limit) {
    var hits = rig.search(userId, query, memoryType, limit == null ? 5 : limit);
    if (hits.isEmpty()) {
      return "No memories found for: " + query;
    }
    return hits.stream()
        .map(hit -> "- [" + hit.typeId() + "] " + hit.content())
        .collect(Collectors.joining("\n"));
  }

  public String getMemory(String memoryType, String memoryId) {
    return rig.get(memoryId)
        .map(record -> "[" + record.typeId() + "] " + record.content())
        .orElse("No memory with id " + memoryId);
  }

  public String deleteMemory(String memoryType, String memoryId) {
    return rig.delete(memoryId) ? "Deleted " + memoryId : "No memory with id " + memoryId;
  }

  public String addToWorkingMemory(String sessionId, String userId, String role, String content) {
    rig.addToWorkingMemory(sessionId, userId, role, content);
    return "Added " + role + " message to session " + sessionId;
  }

  public String getWorkingMemory(String sessionId, String userId) {
    var messages = rig.workingMemory(sessionId, userId);
    if (messages.isEmpty()) {
      return "Session " + sessionId + " is empty.";
    }
    return messages.stream()
        .map(message -> message.role().name() + ": " + message.content())
        .collect(Collectors.joining("\n"));
  }

  public String clearWorkingMemory(String sessionId, String userId) {
    rig.clearWorkingMemory(sessionId, userId);
    return "Cleared session " + sessionId;
  }

  public String listMemoryTypes() {
    return rig.memoryTypes().stream().map(type -> type.get("id")).collect(Collectors.joining(", "));
  }
}
