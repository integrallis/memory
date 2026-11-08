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
package com.integrallis.memory.facade;

import com.integrallis.memory.api.provenance.WriteAuthority;
import java.util.Objects;
import java.util.Optional;

/**
 * Who reported a task's success, and what they declared about it (#292).
 *
 * <p>The authority is carried onto every promoted note that declares none of its own, so a success
 * a verifier reports is admitted as {@code VERIFIER} and is trusted by the write policy as such.
 * The authority is <b>declared</b> by the surface the success arrived through, exactly as every
 * other write's is: REST and the CLI take it from the request, and MCP always reports {@code
 * AGENT_TOOL}. The command, exit code and report hash are recorded in the {@code TASK_SETTLED}
 * journal line as declared; nothing here re-runs the command or checks the report.
 *
 * @param authority who reported the success
 * @param command the check that was run, such as the test command, if declared
 * @param exitCode that command's exit code, if declared
 * @param reportHash a hash of the check's report, if declared
 */
public record TaskEvidence(
    WriteAuthority authority,
    Optional<String> command,
    Optional<Integer> exitCode,
    Optional<String> reportHash) {

  public TaskEvidence {
    Objects.requireNonNull(authority, "authority");
    command = Objects.requireNonNull(command, "command").filter(text -> !text.isBlank());
    Objects.requireNonNull(exitCode, "exitCode");
    reportHash = Objects.requireNonNull(reportHash, "reportHash").filter(text -> !text.isBlank());
  }

  /** A success reported under {@code authority}, declaring nothing else. */
  public static TaskEvidence by(WriteAuthority authority) {
    return new TaskEvidence(authority, Optional.empty(), Optional.empty(), Optional.empty());
  }

  /** This evidence, declaring the check that was run and its exit code. */
  public TaskEvidence withCommand(String newCommand, int newExitCode) {
    return new TaskEvidence(
        authority, Optional.ofNullable(newCommand), Optional.of(newExitCode), reportHash);
  }

  /** This evidence, declaring a hash of the check's report. */
  public TaskEvidence withReportHash(String newReportHash) {
    return new TaskEvidence(authority, command, exitCode, Optional.ofNullable(newReportHash));
  }

  /**
   * Whether the outcome gate accepts this success: it was reported by a {@code VERIFIER} or a
   * {@code HOOK}, the two authorities that stand for something other than the agent's own word.
   */
  public boolean passesOutcomeGate() {
    return authority == WriteAuthority.VERIFIER || authority == WriteAuthority.HOOK;
  }

  /** The declared fields as one journal fragment; empty when nothing beyond the authority. */
  String describe() {
    var parts = new java.util.ArrayList<String>();
    command.ifPresent(c -> parts.add("command '" + c + "'"));
    exitCode.ifPresent(code -> parts.add("exit " + code));
    reportHash.ifPresent(hash -> parts.add("report " + hash));
    return String.join(", ", parts);
  }
}
