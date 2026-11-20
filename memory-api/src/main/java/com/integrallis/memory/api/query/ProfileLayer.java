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
package com.integrallis.memory.api.query;

import com.integrallis.memory.api.model.MemoryScope;
import java.util.Optional;

/**
 * A synthesised profile for a scope, injected before per-turn hits (#270).
 *
 * <p>The profile is a bounded persona-typed record, regenerated on cadence, that summarises
 * cross-session knowledge. An absent optional means no profile is available or the cap is zero.
 */
public interface ProfileLayer {

  /**
   * The current profile text for {@code scope}, if any.
   *
   * @param scope whose profile to retrieve
   * @return profile text, or empty when none exists or the cap is off
   */
  Optional<String> profileFor(MemoryScope scope);
}
