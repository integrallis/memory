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

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A task scope's state, read without changing it ({@link Memory#taskStatus}): whether it is open or
 * settled, how many notes it holds or held, its children, and how it ended.
 *
 * <p>A settled task is reported for {@link TaskScope#SETTLED_RETENTION} after it settles; after
 * that, and for an id never opened, there is no status. The journal's {@code TASK_SETTLED} line is
 * the durable record of a settlement.
 *
 * @param taskId the task
 * @param parentTaskId the task it was opened under, when it is a child
 * @param state open or settled
 * @param staged open: the notes it holds now, its merged children's included; settled: the notes it
 *     held when it settled ({@link TaskResult#staged()})
 * @param children the children opened under it, in the order they were opened
 * @param outcome how it ended; empty while it is open, unless read from the handle that reported it
 *     ({@link TaskScope#status()})
 * @param settlement what happened to its notes; empty while it is open
 * @param reason why it settled as it did, in words; empty while it is open
 */
public record TaskStatus(
    String taskId,
    Optional<String> parentTaskId,
    State state,
    int staged,
    List<Child> children,
    Optional<TaskOutcome> outcome,
    Optional<TaskResult.Settlement> settlement,
    Optional<String> reason) {

  /** Where a task is in its life. */
  public enum State {
    /** Open: notes can be added, and it has not settled. */
    OPEN,
    /** Settled, within the time a settlement is reported. */
    SETTLED,
    /**
     * Neither: only for a child, whose parent still lists it. It expired, or it settled longer ago
     * than a settlement is reported.
     */
    UNKNOWN
  }

  /**
   * One child of the task, as it stands.
   *
   * @param taskId the child
   * @param state its state
   * @param outcome how it ended, once settled
   */
  public record Child(String taskId, State state, Optional<TaskOutcome> outcome) {
    public Child {
      Objects.requireNonNull(taskId, "taskId");
      Objects.requireNonNull(state, "state");
      Objects.requireNonNull(outcome, "outcome");
    }
  }

  public TaskStatus {
    Objects.requireNonNull(taskId, "taskId");
    Objects.requireNonNull(parentTaskId, "parentTaskId");
    Objects.requireNonNull(state, "state");
    children = List.copyOf(children);
    Objects.requireNonNull(outcome, "outcome");
    Objects.requireNonNull(settlement, "settlement");
    Objects.requireNonNull(reason, "reason");
  }

  /** This status with the outcome a handle has reported but not yet settled. */
  TaskStatus withOutcome(TaskOutcome reported) {
    return new TaskStatus(
        taskId, parentTaskId, state, staged, children, Optional.of(reported), settlement, reason);
  }
}
