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

import com.integrallis.memory.workbench.dto.ToolInvocation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Instrumented wrapper around memory operations that captures tool invocations.
 *
 * <p>This class wraps the memory tool operations and records each invocation in a ThreadLocal list,
 * allowing the chat controller to retrieve tool call information for display in the UI.
 *
 * <p>Uses ThreadLocal to maintain thread-safety in a web request context.
 */
@Slf4j
@RequiredArgsConstructor
public class InstrumentedMemoryTools {

  private final MemoryToolsDelegate delegate;

  private static final ThreadLocal<List<ToolInvocation>> invocations =
      ThreadLocal.withInitial(ArrayList::new);

  /** Clear all captured invocations. Call this at the start of each request. */
  public static void clearInvocations() {
    invocations.get().clear();
  }

  /** Get all captured invocations. */
  public static List<ToolInvocation> getInvocations() {
    return new ArrayList<>(invocations.get());
  }

  private void capture(String toolName, Map<String, Object> input, String output, long durationMs) {
    invocations
        .get()
        .add(
            ToolInvocation.builder()
                .toolName(toolName)
                .input(input)
                .output(output)
                .durationMs(durationMs)
                .build());
    log.debug("Captured tool invocation: {} ({}ms)", toolName, durationMs);
  }

  @Tool(
      name = "memory_store",
      description =
          "Store information in long-term memory. Use this to remember important facts, "
              + "user preferences, or significant events for future reference.")
  public String memoryStore(
      @ToolParam(description = "The text content to store") String text,
      @ToolParam(
              description =
                  "Memory type: 'semantic' for facts/knowledge, 'episodic' for events/experiences, "
                      + "'procedural' for skills/procedures, 'entity' for people/places/things, "
                      + "'workflow' for task progress, 'toolbox' for tool preferences")
          String memoryType,
      @ToolParam(description = "User ID who owns this memory") String userId,
      @ToolParam(description = "Optional session ID", required = false) String sessionId,
      @ToolParam(description = "Optional list of topics/categories", required = false)
          List<String> topics,
      @ToolParam(description = "Optional list of entities mentioned", required = false)
          List<String> entities) {

    Map<String, Object> input = new HashMap<>();
    input.put("text", text);
    input.put("memoryType", memoryType);
    input.put("userId", userId);
    if (sessionId != null) input.put("sessionId", sessionId);
    if (topics != null && !topics.isEmpty()) input.put("topics", topics);
    if (entities != null && !entities.isEmpty()) input.put("entities", entities);

    long start = System.currentTimeMillis();
    String result = delegate.storeMemory(text, memoryType, userId, sessionId, topics, entities);
    long duration = System.currentTimeMillis() - start;

    capture("memory_store", input, result, duration);
    return result;
  }

  @Tool(
      name = "memory_search",
      description =
          "Search for relevant memories. Use this to recall information about a topic, "
              + "find related facts, or retrieve past experiences.")
  public String memorySearch(
      @ToolParam(description = "Search query - what you want to find") String query,
      @ToolParam(description = "User ID to search within") String userId,
      @ToolParam(description = "Optional memory type to filter by", required = false)
          String memoryType,
      @ToolParam(description = "Optional topics to filter by", required = false)
          List<String> topics,
      @ToolParam(description = "Maximum results to return (default 5)", required = false)
          Integer limit) {

    Map<String, Object> input = new HashMap<>();
    input.put("query", query);
    input.put("userId", userId);
    if (memoryType != null) input.put("memoryType", memoryType);
    if (topics != null && !topics.isEmpty()) input.put("topics", topics);
    if (limit != null) input.put("limit", limit);

    long start = System.currentTimeMillis();
    String result = delegate.searchMemories(query, userId, memoryType, topics, limit);
    long duration = System.currentTimeMillis() - start;

    capture("memory_search", input, result, duration);
    return result;
  }

  @Tool(name = "memory_get", description = "Retrieve a specific memory by its ID.")
  public String memoryGet(
      @ToolParam(description = "The memory type") String memoryType,
      @ToolParam(description = "The memory ID") String memoryId) {

    Map<String, Object> input = new HashMap<>();
    input.put("memoryType", memoryType);
    input.put("memoryId", memoryId);

    long start = System.currentTimeMillis();
    String result = delegate.getMemory(memoryType, memoryId);
    long duration = System.currentTimeMillis() - start;

    capture("memory_get", input, result, duration);
    return result;
  }

  @Tool(name = "memory_delete", description = "Delete a memory by its ID.")
  public String memoryDelete(
      @ToolParam(description = "The memory type") String memoryType,
      @ToolParam(description = "The memory ID to delete") String memoryId) {

    Map<String, Object> input = new HashMap<>();
    input.put("memoryType", memoryType);
    input.put("memoryId", memoryId);

    long start = System.currentTimeMillis();
    String result = delegate.deleteMemory(memoryType, memoryId);
    long duration = System.currentTimeMillis() - start;

    capture("memory_delete", input, result, duration);
    return result;
  }

  @Tool(
      name = "working_memory_add",
      description =
          "Add a message to the current conversation's working memory. "
              + "Use this to stage information for potential long-term storage.")
  public String workingMemoryAdd(
      @ToolParam(description = "Session ID for the conversation") String sessionId,
      @ToolParam(description = "User ID") String userId,
      @ToolParam(description = "The message role: USER, ASSISTANT, or SYSTEM") String role,
      @ToolParam(description = "The message content") String content) {

    Map<String, Object> input = new HashMap<>();
    input.put("sessionId", sessionId);
    input.put("userId", userId);
    input.put("role", role);
    input.put("content", content);

    long start = System.currentTimeMillis();
    String result = delegate.addToWorkingMemory(sessionId, userId, role, content);
    long duration = System.currentTimeMillis() - start;

    capture("working_memory_add", input, result, duration);
    return result;
  }

  @Tool(name = "working_memory_get", description = "Get the current working memory for a session.")
  public String workingMemoryGet(
      @ToolParam(description = "Session ID") String sessionId,
      @ToolParam(description = "User ID") String userId) {

    Map<String, Object> input = new HashMap<>();
    input.put("sessionId", sessionId);
    input.put("userId", userId);

    long start = System.currentTimeMillis();
    String result = delegate.getWorkingMemory(sessionId, userId);
    long duration = System.currentTimeMillis() - start;

    capture("working_memory_get", input, result, duration);
    return result;
  }

  @Tool(name = "working_memory_clear", description = "Clear the working memory for a session.")
  public String workingMemoryClear(
      @ToolParam(description = "Session ID") String sessionId,
      @ToolParam(description = "User ID") String userId) {

    Map<String, Object> input = new HashMap<>();
    input.put("sessionId", sessionId);
    input.put("userId", userId);

    long start = System.currentTimeMillis();
    String result = delegate.clearWorkingMemory(sessionId, userId);
    long duration = System.currentTimeMillis() - start;

    capture("working_memory_clear", input, result, duration);
    return result;
  }

  @Tool(
      name = "memory_types",
      description = "List all available memory types and their descriptions.")
  public String memoryTypes() {
    Map<String, Object> input = new HashMap<>();

    long start = System.currentTimeMillis();
    String result = delegate.listMemoryTypes();
    long duration = System.currentTimeMillis() - start;

    capture("memory_types", input, result, duration);
    return result;
  }
}
