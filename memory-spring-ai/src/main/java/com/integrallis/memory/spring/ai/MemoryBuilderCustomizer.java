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
package com.integrallis.memory.spring.ai;

import com.integrallis.memory.facade.Memory;

/**
 * Adjusts the {@code Memory} bean's builder before {@link MemoryAutoConfiguration} builds it, so
 * that a module beside the facade can register what must be in place when the build runs: chiefly
 * the erasure and purge steps of a store that keeps a principal's words (memory-spring-ai-session's
 * session log, #445 review), which the build's resume of pending erasures must already reach. Every
 * such bean is applied, in order.
 */
@FunctionalInterface
public interface MemoryBuilderCustomizer {

  /** Adjusts {@code builder}; called once, before the memory is built. */
  void customize(Memory.Builder builder);
}
