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

/** How a task scope ended (#292). */
public enum TaskOutcome {
  /** {@link TaskScope#succeed} was called before the task settled. */
  SUCCEEDED,
  /** {@link TaskScope#fail} was called before the task settled. */
  FAILED,
  /**
   * The task settled with no outcome reported: closed by a body that threw or returned without one,
   * or settled by its parent. {@link TaskOptions#onUnsettled()} decides what happens to its notes.
   */
  ABANDONED
}
