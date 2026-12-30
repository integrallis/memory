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
package com.integrallis.memory.server.api;

import com.integrallis.memory.api.inference.InferenceFailedException;
import com.integrallis.memory.server.api.dto.ApiResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * An in-process model failed ({@link InferenceFailedException}): 503 Service Unavailable on every
 * route, saying the server could not serve the request now, never 400, which tells a client its
 * request was wrong and not to retry it (review of #477).
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class InferenceFailureAdvice {

  @ExceptionHandler(com.integrallis.memory.server.InferenceBudget.Unavailable.class)
  public ResponseEntity<ApiResponse<Void>> budgetUnavailable(
      com.integrallis.memory.server.InferenceBudget.Unavailable e) {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(InferenceFailedException.class)
  public ResponseEntity<ApiResponse<Void>> modelFailed(InferenceFailedException e) {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(ApiResponse.error(e.getMessage()));
  }
}
