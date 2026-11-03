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
package com.integrallis.memory.langchain4j;

import java.util.concurrent.Executor;

/** The default executor for the adapters' asynchronous methods: one virtual thread per call. */
final class VirtualThreads {

  /** Starts each task on its own virtual thread; there is no pool to size or close. */
  static final Executor EXECUTOR =
      task -> Thread.ofVirtual().name("memory-langchain4j-async").start(task);

  private VirtualThreads() {}
}
