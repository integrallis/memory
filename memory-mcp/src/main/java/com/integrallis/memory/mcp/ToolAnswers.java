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
 * denied, {@link #CANNOT} when the call cannot be carried out, and {@link #NOT_STORED} when a write
 * is rejected. A host marks such an answer as an error result ({@link #isRefusal}), so a client
 * reading {@code isError} never takes a denial for success.
 */
public final class ToolAnswers {

  /** The prefix of a refusal for access. */
  public static final String NOT_PERMITTED = "Not permitted: ";

  /** The prefix of a refusal for a call that cannot be carried out. */
  public static final String CANNOT = "Cannot do that: ";

  /** A write rejected by admission or by its erasure-epoch precondition. */
  public static final String NOT_STORED = "Not stored: ";

  private static final System.Logger log = System.getLogger(ToolAnswers.class.getName());

  private ToolAnswers() {}

  /** Whether a tool's answer is a refusal, which a host reports as an error result. */
  public static boolean isRefusal(String answer) {
    return answer.startsWith(NOT_PERMITTED)
        || answer.startsWith(CANNOT)
        || answer.startsWith(NOT_STORED);
  }

  /** The refusal of a call the caller's access does not allow (#702). */
  public static final String DENIED = NOT_PERMITTED + "access was denied";

  /** The refusal of a write through a read-only attachment (#702). */
  public static final String READ_ONLY =
      NOT_PERMITTED + "this session's attachment to that scope is read-only";

  /** The answer to any failure that is not the caller's to fix (#702). */
  public static final String FAILED = CANNOT + "the tool failed on the server";

  /**
   * A failure thrown by a tool, as the refusal it answers (#702):
   *
   * <ul>
   *   <li>a denial is {@link #DENIED} and a write through a read-only attachment {@link
   *       #READ_ONLY}: fixed text, since the exception's message names the principal and the scope;
   *   <li>an {@link IllegalArgumentException} is the caller's input refused (a missing or unknown
   *       argument, a count out of range), so its message, written for the caller, follows {@link
   *       #CANNOT};
   *   <li>anything else is {@link #FAILED}: its message can carry a store path or a class name.
   *       That includes an {@link IllegalStateException} that escapes a tool: one from the store (a
   *       busy directory, a mismatched embedding space) is the server's fault, not a refusal.
   * </ul>
   *
   * <p>The catalog's own {@code MemoryTools.guarded} answers an {@link IllegalStateException} that
   * carries a message with {@link #CANNOT} and that message (owner decision, review of #711): its
   * refusals of a state (a claim limit, a widened attachment) are written for the agent. Without a
   * message it answers through this method, so never {@code Cannot do that: null}.
   *
   * <p>Every failure is logged, its text escaped ({@link LogText}): a message can echo the caller's
   * input (an unknown argument's name, a scope id), which must not start a log line of its own. A
   * refusal is logged as one line; any other failure with its stack trace, each message in the
   * chain escaped.
   */
  public static String ofFailure(RuntimeException failed) {
    if (failed instanceof SecuredMemoryStore.AccessDeniedException) {
      log.log(
          System.Logger.Level.INFO,
          "MCP tool call denied: " + LogText.escaped(failed.getMessage()));
      return DENIED;
    }
    if (failed instanceof SecuredMemoryStore.ReadOnlyAttachmentException) {
      log.log(
          System.Logger.Level.INFO,
          "MCP tool call refused, read-only attachment: " + LogText.escaped(failed.getMessage()));
      return READ_ONLY;
    }
    if (failed instanceof IllegalArgumentException invalid && invalid.getMessage() != null) {
      log.log(
          System.Logger.Level.INFO,
          "MCP tool call refused, invalid input: " + LogText.escaped(invalid.getMessage()));
      return CANNOT + invalid.getMessage();
    }
    log.log(System.Logger.Level.WARNING, "MCP tool call failed", escapedChain(failed, 0));
    return FAILED;
  }

  /**
   * {@code failed} for the log: its class, its message escaped and its stack trace, and its cause
   * likewise, to a depth of eight.
   */
  private static Throwable escapedChain(Throwable failed, int depth) {
    var cause = failed.getCause();
    var copy =
        new RuntimeException(
            failed.getClass().getName() + ": " + LogText.escaped(failed.getMessage()),
            cause == null || depth >= 8 ? null : escapedChain(cause, depth + 1));
    copy.setStackTrace(failed.getStackTrace());
    return copy;
  }
}
