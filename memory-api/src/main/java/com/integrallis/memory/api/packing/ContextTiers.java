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
package com.integrallis.memory.api.packing;

/** Independent opt-in switches for tiered context and its issued-window expansion route. */
public record ContextTiers(boolean enabled, boolean summaries, boolean pointers, boolean expand) {
  public static ContextTiers off() {
    return new ContextTiers(false, false, false, false);
  }
}
