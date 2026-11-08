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
package com.integrallis.memory.server.api.dto;

import com.integrallis.memory.server.api.BodyFields;
import jakarta.validation.constraints.NotBlank;

/**
 * Request bodies of the task routes (#292), {@code /api/v1/tasks}. Each is strict: a field the
 * route does not take is a 400 naming it, because a dropped {@code outcome} or {@code authority}
 * would settle a task differently from what the caller asked.
 */
public final class TaskRequests {

  private TaskRequests() {}

  /**
   * Opens a task, or a child of {@code parentTaskId}.
   *
   * @param userId the subject the task acts for
   * @param namespace the tenant; the default when absent
   * @param agentId the agent acting for the user, whose task this is (#83); the user when absent
   * @param parentTaskId the open task to nest this one in, if any
   * @param contextQuery what to recall once, at open, as the task's context; none when absent
   * @param contextLimit how many memories that recall returns at most; 10 when absent
   * @param onUnsettled {@code discard} (the default) or {@code promote}: what an end with no
   *     outcome does with the task's notes
   */
  @BodyFields(strict = true)
  public record Begin(
      @NotBlank(message = "User ID is required") String userId,
      String namespace,
      String agentId,
      String parentTaskId,
      String contextQuery,
      Integer contextLimit,
      String onUnsettled) {}

  /**
   * Stages a note in an open task.
   *
   * @param userId the subject the task acts for
   * @param namespace the tenant; the default when absent
   * @param agentId the agent whose task it is, when one opened it
   * @param text the note
   * @param memoryType the note's memory type; semantic when absent
   */
  @BodyFields(strict = true)
  public record Note(
      @NotBlank(message = "User ID is required") String userId,
      String namespace,
      String agentId,
      @NotBlank(message = "Text is required") String text,
      String memoryType) {}

  /**
   * Ends an open task: reports its outcome and settles it.
   *
   * @param userId the subject the task acts for
   * @param namespace the tenant; the default when absent
   * @param agentId the agent whose task it is, when one opened it
   * @param outcome {@code succeeded}, {@code failed}, or absent to settle with no outcome
   * @param reason why it failed; recorded in each discarded note's journal line
   * @param authority who reported a success, required with {@code succeeded} (#22): {@code
   *     VERIFIER} or {@code HOOK} for a check that ran, {@code AGENT} for the agent's own word
   * @param command the check that was run, declared and recorded, not re-run
   * @param exitCode that check's exit code, declared and recorded
   * @param reportHash a hash of the check's report, declared and recorded
   */
  @BodyFields(strict = true)
  public record End(
      @NotBlank(message = "User ID is required") String userId,
      String namespace,
      String agentId,
      String outcome,
      String reason,
      String authority,
      String command,
      Integer exitCode,
      String reportHash) {}
}
