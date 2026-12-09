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
package com.integrallis.memory.api.extraction;

import java.util.List;
import java.util.Objects;

/**
 * An extractor that failed part way through a pass, with what it found before the failure (#72).
 *
 * <p>Thrown from {@link MemoryExtractor#extract} by an extractor that makes one model call per
 * turn: the turns it finished ({@link #completedTurnIds()}) are consumed and what they yielded
 * ({@link #extracted()}) is staged, so a retry asks only about the turn that failed and those after
 * it. The pass still fails: the pipeline rethrows {@link #getCause()} once the finished turns are
 * committed.
 */
public final class PartialExtractionException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final transient List<ExtractedMemory> extracted;
  private final transient List<String> completedTurnIds;

  /**
   * @param extracted what the finished turns yielded, each naming its source turn
   * @param completedTurnIds the turns finished before the failure, by {@link
   *     com.integrallis.memory.api.model.MemoryMessage#turnId()}
   * @param cause the failure, rethrown by the pipeline
   */
  public PartialExtractionException(
      List<ExtractedMemory> extracted, List<String> completedTurnIds, RuntimeException cause) {
    super(Objects.requireNonNull(cause, "cause").getMessage(), cause);
    this.extracted = List.copyOf(extracted);
    this.completedTurnIds = List.copyOf(completedTurnIds);
  }

  /** What the finished turns yielded. */
  public List<ExtractedMemory> extracted() {
    return extracted;
  }

  /** The turns finished before the failure. */
  public List<String> completedTurnIds() {
    return completedTurnIds;
  }

  @Override
  public synchronized RuntimeException getCause() {
    return (RuntimeException) super.getCause();
  }
}
