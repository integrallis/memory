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
package com.integrallis.memory.workbench.tools;

import com.integrallis.memory.workbench.compat.MemoryMcpTools;
import java.util.List;
import lombok.RequiredArgsConstructor;

/**
 * Adapter that wraps MemoryMcpTools to implement MemoryToolsDelegate.
 *
 * <p>This allows the InstrumentedMemoryTools to delegate to the actual MemoryMcpTools
 * implementation while maintaining the separation of concerns.
 */
@RequiredArgsConstructor
public class MemoryMcpToolsAdapter implements MemoryToolsDelegate {

  private final MemoryMcpTools memoryMcpTools;

  @Override
  public String storeMemory(
      String text,
      String memoryType,
      String userId,
      String sessionId,
      List<String> topics,
      List<String> entities) {
    return memoryMcpTools.storeMemory(text, memoryType, userId, sessionId, topics, entities);
  }

  @Override
  public String searchMemories(
      String query, String userId, String memoryType, List<String> topics, Integer limit) {
    return memoryMcpTools.searchMemories(query, userId, memoryType, topics, limit);
  }

  @Override
  public String getMemory(String memoryType, String memoryId) {
    return memoryMcpTools.getMemory(memoryType, memoryId);
  }

  @Override
  public String deleteMemory(String memoryType, String memoryId) {
    return memoryMcpTools.deleteMemory(memoryType, memoryId);
  }

  @Override
  public String addToWorkingMemory(String sessionId, String userId, String role, String content) {
    return memoryMcpTools.addToWorkingMemory(sessionId, userId, role, content);
  }

  @Override
  public String getWorkingMemory(String sessionId, String userId) {
    return memoryMcpTools.getWorkingMemory(sessionId, userId);
  }

  @Override
  public String clearWorkingMemory(String sessionId, String userId) {
    return memoryMcpTools.clearWorkingMemory(sessionId, userId);
  }

  @Override
  public String listMemoryTypes() {
    return memoryMcpTools.listMemoryTypes();
  }
}
