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
package com.integrallis.memory.api.model;

/** The kinds of memory the system stores. */
public enum MemoryType {

  /** Timeless facts and knowledge that do not change with time. */
  SEMANTIC,

  /** Events situated in time — what happened and when. */
  EPISODIC,

  /** How-to processes and procedures. */
  PROCEDURAL,

  /** People, places, and things, and the relationships among them. */
  ENTITY,

  /** User preferences and interaction style. */
  PERSONA,

  /** Learned tool choices and usage. */
  TOOLBOX,

  /** Progress through multi-step tasks. */
  WORKFLOW
}
