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

import java.util.List;
import lombok.Builder;
import lombok.Value;

/**
 * Represents a single step in a scenario execution.
 *
 * <p>Each step defines an actor performing an action (store, search, or query) with specific
 * parameters.
 */
@Value
@Builder
public class ScenarioStep {

  /** The actor performing this step (e.g., "CEO", "Tech Lead", "Developer"). */
  String actor;

  /** The actor's role/title for display. */
  String actorRole;

  /** The actor's email/identifier for user context. */
  String actorId;

  /** The actor's authority level (1 = highest, 5 = lowest). */
  int authorityLevel;

  /** The type of action to perform. */
  ActionType action;

  /** The memory type for store actions. */
  String memoryType;

  /** The text content for store actions or query for search actions. */
  String content;

  /** Optional topics to associate with stored memory. */
  List<String> topics;

  /** Optional entities to associate with stored memory. */
  List<String> entities;

  /** Whether this memory should be pinned. */
  boolean pinned;

  /** Description shown in the UI for this step. */
  String description;

  /** Optional expected outcome for validation. */
  String expectedOutcome;

  /** Delay in milliseconds before executing this step (for visualization). */
  @Builder.Default long delayMs = 500;

  /** The action types available in scenarios. */
  public enum ActionType {
    /** Store a new memory. */
    STORE,
    /** Search for memories. */
    SEARCH,
    /** Query specific memory by ID. */
    QUERY,
    /** Delete a memory. */
    DELETE,
    /** Comment/narration step (no action). */
    NARRATE,
    /**
     * Ask a question - searches memories and uses LLM to synthesize an answer. The LLM is
     * instructed to surface any conflicting information found in the memories.
     */
    ASK
  }
}
