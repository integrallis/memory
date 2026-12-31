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

import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * A request that is itself a derivation ({@code POST /api/v1/trunks}, {@code /consolidate}, {@code
 * /dreaming/run}) and that the store refused because the segment was erased while it ran (#317,
 * #340): 409 Conflict, saying nothing derived from the erased data was written and that a retry
 * reads the segment as it now is. Never a 500: nothing is broken, the request raced an erasure.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ErasureConflictAdvice {

  /** The message every route gives, so a client can recognise it. */
  public static final String MESSAGE =
      "the segment was erased while this request ran; nothing derived from the erased data was"
          + " written. Retry: the request then reads the segment as it now is.";

  @ExceptionHandler(MemoryStore.StaleErasureEpochException.class)
  public ResponseEntity<ApiResponse<Void>> erasedMeanwhile(
      MemoryStore.StaleErasureEpochException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(MESSAGE));
  }

  /**
   * A write that names a record or session turn a selected erasure removed for good (#460), such as
   * a new turn whose identity (derived from its time) is an erased turn's: 409 with the store's
   * reason, never a 500. Nothing was written; a write with another identity succeeds.
   */
  @ExceptionHandler(MemoryStore.SelectedSourceErasedException.class)
  public ResponseEntity<ApiResponse<Void>> namesAnErasedSource(
      MemoryStore.SelectedSourceErasedException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
  }
}
