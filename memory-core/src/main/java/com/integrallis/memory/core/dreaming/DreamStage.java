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
package com.integrallis.memory.core.dreaming;

import java.util.List;

/**
 * One step of a dreaming job (#27): reads the input generation and transcripts and proposes
 * changes, each deliberated under its own name.
 *
 * <p>A stage receives values and returns values. It is given no store, so it cannot write one; the
 * generation and transcripts it reads are immutable, so it cannot edit them. Every change it
 * returns must name this stage in its {@link Deliberation#stage()}, and every input it cites must
 * be in what it was given; {@link StagedDream} refuses a stage that breaks either rule.
 *
 * <p>The stages that do real consolidation work — duplicate merge, stale invalidation, verification
 * backfill, cross-session pattern notes — are #28. This issue provides only {@link #identity()}.
 */
public interface DreamStage {

  /** The stage's name, as proposals and deliberations record it; unique within a job. */
  String name();

  /**
   * The changes this stage proposes.
   *
   * @param generation the job's input generation, as every stage of the job sees it
   * @param transcripts the job's input transcripts
   * @return the proposed changes, possibly none
   */
  List<Change> propose(Generation generation, List<Transcript> transcripts);

  /**
   * A stage that runs and proposes nothing.
   *
   * <p>Not a placeholder: it is the reference point "the stage did nothing" is measured against. A
   * job of only this stage produces the identity proposal and lists the stage as run, which is how
   * a proposal from a stage that found nothing is told apart from one where the stage never ran.
   */
  static DreamStage identity() {
    return new DreamStage() {
      @Override
      public String name() {
        return "identity";
      }

      @Override
      public List<Change> propose(Generation generation, List<Transcript> transcripts) {
        return List.of();
      }
    };
  }
}
