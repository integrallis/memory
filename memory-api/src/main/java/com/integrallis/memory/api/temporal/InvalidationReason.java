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
package com.integrallis.memory.api.temporal;

/**
 * Why a memory stopped being true.
 *
 * <p>Deliberately an enumeration rather than free text. Systems that record the reason as a string
 * can display it but cannot act on it, and acting on it is the point: a contradiction should be
 * surfaced to a user, an expiry should not; an erasure must propagate to derived memories, a
 * correction need not.
 */
public enum InvalidationReason {

  /** A newer memory states the same fact differently, and supersedes this one. */
  SUPERSEDED,

  /** Another memory asserts something incompatible with this one. */
  CONTRADICTED,

  /** The fact had a known lifetime that has elapsed. */
  EXPIRED,

  /** The source withdrew the statement — it was never true. */
  RETRACTED,

  /** The memory was wrong as recorded and has been rewritten. */
  CORRECTED,

  /** Closed because the subject's data was erased. */
  ERASED,

  /**
   * The author's own review date came due (#58): the memory's {@code stale_after} passed. Not a
   * statement that it became false, only that its author asked for it to stop being relied on
   * unchecked from then on. Re-asserting it brings it back as a new memory.
   */
  STALE,

  /**
   * Retired by a scoped forget (#85): its owner asked, through a dry run and an apply citing it,
   * that it stop being relied on. Not a statement that it became false or was never true; the
   * claim's provenance names the dry run, and erasure, not this, is what removes the bytes.
   */
  FORGOTTEN,

  /**
   * A derived memory (a summary, section, arc, global or trunk) whose sources have all been retired
   * (#267): forgotten, retracted, superseded, contradicted, corrected, erased, or themselves
   * retired this way. Its content restates what the store no longer believes. The claim's cause is
   * the last source to go, and the journal line names it.
   */
  SOURCE_RETIRED
}
