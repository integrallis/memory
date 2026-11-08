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
package com.integrallis.memory.facade;

import com.integrallis.memory.api.model.PromotionResult;
import com.integrallis.memory.api.provenance.WriteAuthority;
import java.util.Objects;
import java.util.Optional;

/**
 * What settling a task scope did (#292), readable after {@link TaskScope#close()}.
 *
 * @param taskId the task
 * @param parentTaskId the task it was opened under, when it is a child
 * @param outcome how it ended
 * @param settlement what happened to its notes
 * @param staged how many notes it held when it settled, its children's merged notes included
 * @param promoted of those, how many were written to long-term memory in any form ({@link
 *     PromotionResult#written()})
 * @param duplicates of those, how many long-term memory already held verbatim
 * @param refused of those, how many the write policy refused for their authority
 * @param leftStanding of those, how many were written beside an incumbent they could not retire
 * @param queuedForReview of {@code leftStanding}, how many became review items
 * @param merged how many notes moved into the parent task
 * @param discarded how many notes were discarded, each journalled {@code RETIRED}
 * @param authority the authority the settlement carried: the success's, or the agent's when an
 *     unsettled task was promoted; empty for a failure or abandonment
 * @param outcomeGate whether the outcome gate was on when it settled
 * @param gateRefused whether the gate refused a promotion this settlement would otherwise have made
 * @param reason why it settled as it did, in words
 * @param promotion the promotion's full result, when it promoted
 */
public record TaskResult(
    String taskId,
    Optional<String> parentTaskId,
    TaskOutcome outcome,
    Settlement settlement,
    int staged,
    int promoted,
    int duplicates,
    int refused,
    int leftStanding,
    int queuedForReview,
    int merged,
    int discarded,
    Optional<WriteAuthority> authority,
    boolean outcomeGate,
    boolean gateRefused,
    String reason,
    Optional<PromotionResult> promotion) {

  /** What a settlement did with the task's notes. */
  public enum Settlement {
    /** Promoted into long-term memory through admission. */
    PROMOTED,
    /** Moved into the parent task's notes, to settle with the parent. */
    MERGED_INTO_PARENT,
    /** Discarded, each note journalled {@code RETIRED}. */
    DISCARDED,
    /**
     * Nothing: the task's session was no longer live when this handle settled, because another
     * handle or the parent had settled it, or it expired (which #294 journals on its own path).
     */
    NOT_LIVE
  }

  public TaskResult {
    Objects.requireNonNull(taskId, "taskId");
    Objects.requireNonNull(parentTaskId, "parentTaskId");
    Objects.requireNonNull(outcome, "outcome");
    Objects.requireNonNull(settlement, "settlement");
    Objects.requireNonNull(authority, "authority");
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(promotion, "promotion");
  }
}
