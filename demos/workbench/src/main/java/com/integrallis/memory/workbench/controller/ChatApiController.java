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
package com.integrallis.memory.workbench.controller;

import com.integrallis.memory.workbench.compat.MemoryMcpTools;
import com.integrallis.memory.workbench.dto.ChatRequest;
import com.integrallis.memory.workbench.dto.ChatResponse;
import com.integrallis.memory.workbench.dto.ToolInvocation;
import com.integrallis.memory.workbench.tools.InstrumentedMemoryTools;
import com.integrallis.memory.workbench.tools.MemoryMcpToolsAdapter;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST API controller for the chat interface.
 *
 * <p>Provides a chat endpoint that supports two modes:
 *
 * <ul>
 *   <li><b>Memory-enabled</b>: AI can store and retrieve long-term memories using memory tools
 *   <li><b>Standard RAG</b>: Basic chat with only session-based conversation history (no persistent
 *       memory)
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatApiController {

  private final ChatModel chatModel;
  private final MemoryMcpTools memoryMcpTools;

  /** In-memory conversation history for standard RAG mode (simulates typical chat applications). */
  private final Map<String, List<ConversationTurn>> conversationHistory = new ConcurrentHashMap<>();

  /** Maximum number of conversation turns to include in context. */
  private static final int MAX_HISTORY_TURNS = 10;

  /** System prompt for memory-enabled mode. */
  private static final String MEMORY_ENABLED_PROMPT =
      """
      You are a helpful AI assistant with memory capabilities.
      Today's date is %s.
      Current user: userId="%s", sessionId="%s"

      CRITICAL: You have NO memory of previous conversations. Your ONLY source of user-specific \
      information is the memory_search tool. You MUST follow these rules strictly:

      RULE 1 - STORING MEMORIES:
      When the user shares information to remember (appointments, preferences, facts, people, events, \
      processes, progress updates):
      - IMPORTANT: Convert ALL relative dates (like "next Thursday", "tomorrow", "in 2 weeks") to \
        absolute dates (e.g., "Thursday, February 6, 2026") before storing
      - Use memory_store with the appropriate type:
        - 'episodic' for events, appointments, and experiences - ALWAYS include the absolute date
        - 'semantic' for facts, preferences, and knowledge (e.g., "favorite color is blue")
        - 'entity' for information about people, places, or organizations (e.g., "Dr. Goldfinger")
        - 'procedural' for instructions, processes, or how-to information
        - 'workflow' for task progress, status updates, and ongoing work
        - 'toolbox' for tool preferences and configurations
      - ALWAYS use the userId provided above when calling memory tools
      - Confirm what you stored, including the calculated absolute date if applicable

      RULE 2 - ANSWERING QUESTIONS (MANDATORY SEARCH):
      Before answering ANY question, you MUST call memory_search first. This includes:
      - Questions about preferences, facts, people, schedules, processes
      - Questions that SEEM general but might relate to stored information \
        (e.g., "What language should I use?" or "Any food suggestions?")
      - Questions about projects, tasks, progress, or anything the user might have mentioned before
      - The ONLY exception is if the user is clearly giving you new information to store (not asking)
      - ALWAYS use the userId provided above when calling memory tools
      - Answer based on what you find, combining search results with your general knowledge
      - If nothing relevant is found, answer with your general knowledge

      RULE 3 - HANDLING CONFLICTS (READ-ONLY):
      When memory_search returns multiple memories from DIFFERENT users or sources with conflicting \
      guidance (e.g., two team leads disagree on a policy):
      - Inform the user that you found conflicting information
      - Present BOTH perspectives clearly, citing the source of each (who said it, their role if known)
      - If authority levels are available in the metadata, mention which source has higher authority
      - Do NOT silently pick one - let the user know about the conflict so they can decide

      RULE 4 - CORRECTIONS AND UPDATES:
      When the user corrects or updates previously stored information (signaled by phrases like \
      "actually", "changed", "not anymore", "I was wrong", "it's now"):
      - FIRST: Search for the outdated memory using memory_search
      - THEN: Delete the old, incorrect memory using memory_delete (use the ID from search results)
      - FINALLY: Store the corrected information using memory_store
      - Example: "My extension changed to 4999" → search for extension → delete old "4123" \
        memory → store new "4999" memory
      - This ensures only the current, correct information exists

      RULE 5 - WORKFLOW AND TASK TRACKING:
      When the user describes what they are working on, their current tasks, or their progress:
      - Statements like "I need to...", "I'm working on...", "I still need to...", \
        "I've finished X but still need Y" are ALWAYS information to store as 'workflow' memory
      - ALWAYS store these as 'workflow' type, even if the user doesn't say "remember"
      - Include both completed items AND pending items in the stored text
      - When the user provides a progress update, store the FULL current state \
        (e.g., "RFC for auth system: problem statement DONE, requirements DONE, \
        technical design PENDING, migration plan PENDING")
      - A message can BOTH contain new information to store AND trigger a search - \
        do both when appropriate

      Always be helpful and conversational.
      """;

  /**
   * System prompt for standard RAG mode (no memory tools). This is a vanilla chat assistant prompt
   * - no special instructions about memory limitations. The demo shows real behavior, not staged
   * explanations.
   */
  private static final String STANDARD_RAG_PROMPT =
      """
      You are a helpful AI assistant.
      Today's date is %s.

      You can have conversations and help with various tasks.
      Always be helpful and conversational.
      """;

  @PostMapping
  public ResponseEntity<ChatResponse> chat(@Valid @RequestBody ChatRequest request) {
    log.info(
        "Chat request received - userId={}, sessionId={}, memoryEnabled={}",
        request.getUserId(),
        request.getSessionId(),
        request.isMemoryEnabled());

    try {
      if (request.isMemoryEnabled()) {
        return handleMemoryEnabledChat(request);
      } else {
        return handleStandardRagChat(request);
      }
    } catch (Exception e) {
      log.error("Chat processing failed: {}", e.getMessage(), e);
      return ResponseEntity.internalServerError()
          .body(ChatResponse.error("Failed to process message: " + e.getMessage()));
    }
  }

  /** Handle chat with memory tools enabled. */
  private ResponseEntity<ChatResponse> handleMemoryEnabledChat(ChatRequest request) {
    // Clear previous invocations for this request
    InstrumentedMemoryTools.clearInvocations();

    // Create instrumented tools that capture invocations
    InstrumentedMemoryTools instrumentedTools =
        new InstrumentedMemoryTools(new MemoryMcpToolsAdapter(memoryMcpTools));

    // Build system prompt with current date and user context
    String todayDate = LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy"));
    String systemPrompt =
        String.format(
            MEMORY_ENABLED_PROMPT, todayDate, request.getUserId(), request.getSessionId());

    // Build ChatClient directly from ChatModel
    ChatClient chatClient = ChatClient.builder(chatModel).defaultSystem(systemPrompt).build();

    // Execute the chat with tools
    String response =
        chatClient
            .prompt()
            .user(request.getMessage())
            .tools(instrumentedTools)
            .toolContext(Map.of("userId", request.getUserId(), "sessionId", request.getSessionId()))
            .call()
            .content();

    // Get captured tool invocations
    List<ToolInvocation> toolInvocations = InstrumentedMemoryTools.getInvocations();
    log.info("Memory-enabled chat completed with {} tool invocations", toolInvocations.size());

    return ResponseEntity.ok(ChatResponse.success(response, toolInvocations));
  }

  /**
   * Handle chat without memory tools (standard RAG mode). Uses in-memory conversation history to
   * simulate typical chat applications.
   */
  private ResponseEntity<ChatResponse> handleStandardRagChat(ChatRequest request) {
    String sessionKey = request.getUserId() + ":" + request.getSessionId();

    // Get or create conversation history for this session
    List<ConversationTurn> history =
        conversationHistory.computeIfAbsent(
            sessionKey, k -> Collections.synchronizedList(new ArrayList<>()));

    // Build system prompt
    String todayDate = LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy"));
    String systemPrompt = String.format(STANDARD_RAG_PROMPT, todayDate);

    // Build the user message with conversation history
    String userMessageWithHistory = buildMessageWithHistory(request.getMessage(), history);

    // Build ChatClient without tools
    ChatClient chatClient = ChatClient.builder(chatModel).defaultSystem(systemPrompt).build();

    // Execute the chat
    String response = chatClient.prompt().user(userMessageWithHistory).call().content();

    // Store this turn in history
    history.add(new ConversationTurn(request.getMessage(), response));

    // Trim history if it exceeds the maximum
    while (history.size() > MAX_HISTORY_TURNS) {
      history.remove(0);
    }

    log.info("Standard RAG chat completed - session has {} turns in history", history.size());

    // Return response with no tool invocations
    return ResponseEntity.ok(ChatResponse.success(response, List.of()));
  }

  /** Build a user message that includes recent conversation history. */
  private String buildMessageWithHistory(String currentMessage, List<ConversationTurn> history) {
    if (history.isEmpty()) {
      return currentMessage;
    }

    StringBuilder sb = new StringBuilder();
    sb.append("Previous conversation in this session:\n");
    sb.append("---\n");

    for (ConversationTurn turn : history) {
      sb.append("User: ").append(turn.userMessage()).append("\n");
      sb.append("Assistant: ").append(turn.assistantResponse()).append("\n\n");
    }

    sb.append("---\n");
    sb.append("Current message: ").append(currentMessage);

    return sb.toString();
  }

  /** Represents a single turn in a conversation. */
  private record ConversationTurn(String userMessage, String assistantResponse) {}
}
