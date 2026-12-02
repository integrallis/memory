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

import com.integrallis.memory.api.model.MemoryScope;
import java.time.Clock;
import java.util.List;

/**
 * The dreaming job contract (#27): a generation and its transcripts in, a proposed generation out,
 * the input never modified.
 *
 * <p>Background consolidation is offered under this name by several systems; the design kept here
 * is the one where the input store is never modified and the output is something to attach or
 * discard. What this contract adds is that the output is reviewable and provenanced: every change
 * carries a {@link Deliberation} citing the inputs it rests on, under {@link
 * com.integrallis.memory.api.provenance.WriteAuthority#CONSOLIDATION}.
 *
 * <p>The guarantee that the input is untouched is structural, not procedural. {@link Generation}
 * and {@link Transcript} are immutable values; a job is handed those and no store, so it has
 * nothing it could write to. Applying a proposal is a separate, explicit act (#29).
 *
 * <p>The contract version reported to operators is {@link ProposedGeneration#FORMAT_VERSION}.
 */
@FunctionalInterface
public interface Dream {

  /**
   * Proposes the next generation of a segment.
   *
   * @param scope the segment; must be the generation's segment
   * @param generation the segment's current generation, read and never modified
   * @param transcripts the conversations the job may consult, read and never modified
   * @return the proposal; one with no changes when nothing was found, never absent
   * @throws IllegalArgumentException when {@code scope} is not the generation's segment
   */
  ProposedGeneration propose(
      MemoryScope scope, Generation generation, List<Transcript> transcripts);

  /**
   * The stages this job runs, in order, when it is a job of stages ({@link #staged}); empty for a
   * job that does not say, such as a lambda. Operators read it on {@code /config}.
   */
  default java.util.Optional<List<String>> stageNames() {
    return java.util.Optional.empty();
  }

  /** A job that runs no stages: its proposal lists none and changes nothing. */
  static Dream noop(Clock clock) {
    return new StagedDream(List.of(), clock);
  }

  /** A job that runs the given stages in order over the same input generation. */
  static Dream staged(Clock clock, List<DreamStage> stages) {
    return new StagedDream(stages, clock);
  }
}
