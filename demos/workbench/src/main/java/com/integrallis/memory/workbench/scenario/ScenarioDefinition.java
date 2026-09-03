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
 * Defines a complete scenario with metadata and execution steps.
 *
 * <p>Scenarios are predefined sequences of memory operations demonstrating specific features of the
 * Memory Server.
 */
@Value
@Builder
public class ScenarioDefinition {

  /** Unique identifier for this scenario. */
  String id;

  /** Display name for the scenario. */
  String name;

  /** Description of what this scenario demonstrates. */
  String description;

  /** Category for grouping scenarios (e.g., "lifecycle", "conflict", "access"). */
  String category;

  /** Icon identifier for UI display. */
  String icon;

  /** The ordered list of steps to execute. */
  List<ScenarioStep> steps;

  /** Mermaid diagram showing the scenario flow (optional). */
  String mermaidDiagram;

  /** Key concepts demonstrated by this scenario. */
  List<String> concepts;

  /** Actors involved in this scenario. */
  List<Actor> actors;

  /** Information about an actor in the scenario. */
  @Value
  @Builder
  public static class Actor {
    String name;
    String role;
    String email;
    int authorityLevel;
  }
}
