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

import com.integrallis.memory.security.SecuredMemoryStore;

/**
 * How a tool's answer says it did not do what was asked, shared by every MCP host of the catalog. A
 * refusal is text the agent can act on, never an exception: {@link #NOT_PERMITTED} when access is
 * denied, {@link #CANNOT} when the call cannot be carried out. A host marks such an answer as an
 * error result ({@link #isRefusal}), so a client reading {@code isError} never takes a denial for
 * success.
 */
public final class ToolAnswers {

  /** The prefix of a refusal for access. */
  public static final String NOT_PERMITTED = "Not permitted: ";

  /** The prefix of a refusal for a call that cannot be carried out. */
  public static final String CANNOT = "Cannot do that: ";

  private static final System.Logger log = System.getLogger(ToolAnswers.class.getName());

  private ToolAnswers() {}

  /** Whether a tool's answer is a refusal, which a host reports as an error result. */
  public static boolean isRefusal(String answer) {
    return answer.startsWith(NOT_PERMITTED) || answer.startsWith(CANNOT);
  }

  /**
   * A failure thrown by a tool, as the refusal it answers (#702): a denial is {@link
   * #NOT_PERMITTED}, a write through a read-only attachment {@link #NOT_PERMITTED} worded for that,
   * and anything else {@link #CANNOT}. The text is fixed for each kind: an exception's message can
   * carry a store path, a principal id or a class name, so it is logged with the exception and
   * never put into the tool result.
   */
  public static String ofFailure(RuntimeException failed) {
    if (failed instanceof SecuredMemoryStore.AccessDeniedException) {
      log.log(System.Logger.Level.INFO, "MCP tool call denied", failed);
      return NOT_PERMITTED + "access was denied";
    }
    if (failed instanceof SecuredMemoryStore.ReadOnlyAttachmentException) {
      log.log(System.Logger.Level.INFO, "MCP tool call refused: read-only attachment", failed);
      return NOT_PERMITTED + "this session's attachment to that scope is read-only";
    }
    log.log(System.Logger.Level.WARNING, "MCP tool call failed", failed);
    return CANNOT + "the tool failed on the server";
  }
}
