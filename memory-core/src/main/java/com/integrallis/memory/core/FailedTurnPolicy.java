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
package com.integrallis.memory.core;

/**
 * What the framework adapters do with a user turn whose model call failed (#296).
 *
 * <p>The adapters capture the user's turn into working memory around a model call. When the call
 * fails, the turn is a question nobody answered, and left as an ordinary turn it is offered to
 * extraction and handed back as context on the next turn. Both policies stop that; they differ in
 * whether the failure stays visible in the session's transcript. In both, the adapter rethrows the
 * model's exception unchanged, and every write goes through {@link
 * WorkingMemorySessions#serialized}.
 *
 * <p>The choice is user-visible and is the owner's to make before #296 merges. Until then {@link
 * #DEFAULT} is the one place it is set: every adapter reads it, so flipping it flips both.
 */
public enum FailedTurnPolicy {

  /** The turn is removed, or never written: the transcript reads as if the call never happened. */
  ROLL_BACK,

  /**
   * The turn is kept and marked failed ({@code MemoryMessage.isFailed()}): visible in the
   * transcript as failed, and left out of extraction, compaction's summary, dreaming, and every
   * surface that hands earlier turns to a model.
   */
  MARK_FAILED;

  /** The policy both adapters apply. */
  public static final FailedTurnPolicy DEFAULT = ROLL_BACK;
}
