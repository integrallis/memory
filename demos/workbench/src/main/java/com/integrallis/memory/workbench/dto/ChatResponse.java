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

import java.time.Instant;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** Response payload from the chat API endpoint. */
@Value
@Builder
public class ChatResponse {

  /** The assistant's response message. */
  String message;

  /** When the response was generated. */
  @Builder.Default Instant timestamp = Instant.now();

  /** List of tool invocations that occurred during processing. */
  List<ToolInvocation> toolInvocations;

  /** Whether the request was processed successfully. */
  @Builder.Default boolean success = true;

  /** Error message if processing failed. */
  String error;

  /** Create a successful response. */
  public static ChatResponse success(String message, List<ToolInvocation> toolInvocations) {
    return ChatResponse.builder()
        .message(message)
        .toolInvocations(toolInvocations)
        .success(true)
        .build();
  }

  /** Create an error response. */
  public static ChatResponse error(String error) {
    return ChatResponse.builder().success(false).error(error).build();
  }
}
