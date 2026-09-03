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
package com.integrallis.memory.workbench.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Request payload for the chat API endpoint. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatRequest {

  /** The user's message to process. */
  @NotBlank(message = "Message cannot be empty")
  private String message;

  /** The user ID for memory scoping. */
  @NotBlank(message = "User ID is required")
  private String userId;

  /** The session ID for conversation context. */
  @NotBlank(message = "Session ID is required")
  private String sessionId;

  /**
   * Whether memory tools are enabled.
   *
   * <p>When true (default), the AI can store and retrieve long-term memories. When false, operates
   * as a standard RAG chat with only session-based conversation history.
   */
  @Builder.Default private boolean memoryEnabled = true;
}
