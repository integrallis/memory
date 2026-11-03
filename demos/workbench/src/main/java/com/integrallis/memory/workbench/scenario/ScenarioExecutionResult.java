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
package com.integrallis.memory.workbench.scenario;

import com.integrallis.memory.workbench.compat.MemoryRecord;
import java.time.Instant;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** Result of executing a scenario step. */
@Value
@Builder
public class ScenarioExecutionResult {

  /** The step that was executed. */
  ScenarioStep step;

  /** Whether the step completed successfully. */
  boolean success;

  /** Status of the execution. */
  Status status;

  /** The memory record created/found (if applicable). */
  MemoryRecord memory;

  /** Search results (if this was a search or ask step). */
  List<MemoryRecord> searchResults;

  /** LLM-synthesized answer (if this was an ASK step). */
  String synthesizedAnswer;

  /** The ids of the claims an EVENT step closed (#26); empty when it matched nothing. */
  List<String> closedIds;

  /** The journal lines an EVENT step wrote, as the engine recorded them. */
  List<String> journalLines;

  /** Any conflict detected during execution. */
  ConflictInfo conflict;

  /** Error message if step failed. */
  String errorMessage;

  /** Timestamp when this step was executed. */
  Instant executedAt;

  /** Execution duration in milliseconds. */
  long durationMs;

  /** Execution status values. */
  public enum Status {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    CONFLICT_DETECTED
  }

  /** Information about a detected conflict. */
  @Value
  @Builder
  public static class ConflictInfo {
    /** The conflicting memory. */
    MemoryRecord conflictingMemory;

    /** The user who created the conflicting memory. */
    String conflictingUser;

    /** Authority level of the conflicting memory's author. */
    int conflictingAuthorityLevel;

    /** Description of the conflict. */
    String conflictDescription;

    /** How the conflict was resolved. */
    String resolution;
  }
}
