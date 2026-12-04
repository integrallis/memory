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

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.PromotionResult;
import java.util.List;

/**
 * Observes the working-memory boundary — the seam where curation pipelines listen.
 *
 * <p>Working memory is where conversation accumulates before anything becomes long-term; a
 * distillation or governance process needs to know when material arrives and when it crosses into
 * the store, without the sessions engine knowing anything about that process. Callbacks run inline
 * on the calling thread and must be quick and non-throwing: an observer that wants to do real work
 * hands the event off to its own executor. Observation only — a listener cannot veto or mutate the
 * operation it observes (admission is where write-path policy lives, via {@code MemoryGovernor}).
 */
public interface WorkingMemoryListener {

  /** Nothing listening; the default everywhere. */
  WorkingMemoryListener NONE = new WorkingMemoryListener() {};

  /** A message landed in the session. */
  default void messageAppended(MemoryScope session, MemoryMessage message) {}

  /** The session's staged memories went through admission into long-term storage. */
  default void sessionPromoted(MemoryScope session, PromotionResult result) {}

  /**
   * Staged memories left working memory without being promoted (#294): the session expired, was
   * cleared, was replaced by a save whose staging area no longer holds them, or was a task scope
   * that ended without promoting them (#292), or the segment was erased (#300). Called once per
   * session and reason, only when at least one staged memory was dropped; each one also gets a
   * {@code RETIRED} line in the admission journal when a journal is installed, except on {@link
   * Discard#ERASED}.
   *
   * @param discarded the staged memories dropped, in staging order
   */
  default void stagedDiscarded(MemoryScope session, Discard reason, List<MemoryRecord> discarded) {}

  /** Why staged memories left working memory without being promoted. */
  enum Discard {
    /** The session passed its inactivity TTL. */
    EXPIRED,
    /** The session was deleted while live. */
    CLEARED,
    /** A save replaced the session with one whose staging area no longer holds them. */
    OVERWRITTEN,
    /** A task scope (#292) ended with a failure outcome. */
    FAILED,
    /** A task scope (#292) closed without an outcome, and its rule for that case discards. */
    ABANDONED,
    /**
     * A task scope (#292) succeeded, but the outcome gate was on and the success carried no
     * verifier or hook authority, so it was not promoted.
     */
    UNVERIFIED,
    /**
     * The segment was erased (#300). No journal line is written for these: an erasure leaves only
     * its content-free {@code EXCISED} line, and a {@code RETIRED} line would carry the claim.
     */
    ERASED,
    /**
     * They were extracted, while a model call was still running, from a pass that was offered the
     * user turn of that call, and the call then failed (#296). Nothing extracted from an unanswered
     * question survives; the pass's other turns are offered to extraction again.
     */
    FAILED_TURN,
    /**
     * They were extracted from a pass that was offered a turn a framework then hid (#349: an answer
     * an output guardrail rejected, a cleared chat memory). Nothing extracted from a hidden turn
     * survives; the pass's other turns are offered to extraction again.
     */
    HIDDEN_TURN,
    /**
     * They were extracted from a turn the caller forgot (#278, {@code
     * WorkingMemorySessions.forgetTurn}): nothing staged from a forgotten turn survives it.
     */
    FORGOTTEN_TURN
  }
}
