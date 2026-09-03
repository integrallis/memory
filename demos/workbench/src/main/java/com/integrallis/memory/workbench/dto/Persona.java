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

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Represents a user persona for the chat interface.
 *
 * <p>Personas allow testing the memory system from different user perspectives, demonstrating how
 * memories are isolated per user and how different users can have different stored information.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Persona {

  /** Unique identifier for the persona (used as userId in memory operations). */
  private String id;

  /** Display name for the persona. */
  private String name;

  /** Short description of the persona. */
  private String description;

  /** Avatar initials or emoji for visual identification. */
  private String avatar;

  /** CSS color class or hex color for the avatar background. */
  private String color;
}
