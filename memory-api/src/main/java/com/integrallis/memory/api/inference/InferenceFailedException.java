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
package com.integrallis.memory.api.inference;

/**
 * An in-process model failed while serving a request: not the caller's input, so a server answers
 * 503 (retry later) rather than 400 (the request was wrong). Raised by model adapters around the
 * runtime's own exceptions (review of #477: the #466 race surfaced as "softmax input contains NaN"
 * with status 400).
 */
public final class InferenceFailedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /**
   * The runtime's exception travels as a suppressed exception, not as the cause: Spring resolves an
   * exception handler by the cause's type too, and a controller's own {@code
   * IllegalArgumentException} handler would answer the model's {@code IllegalArgumentException}
   * cause with 400 before a 503 handler for this type was consulted. Stack traces still print it.
   *
   * @param message what failed, naming the model's own message
   * @param failure the runtime's exception
   */
  public InferenceFailedException(String message, Throwable failure) {
    super(message);
    if (failure != null) {
      addSuppressed(failure);
    }
  }
}
