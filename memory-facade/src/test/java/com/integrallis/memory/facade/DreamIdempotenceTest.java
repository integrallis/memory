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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.DreamStages;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The dreaming invariant (#28): accepting a proposal and running again over the same inputs
 * proposes no changes, and the run succeeds. Checked for each built-in stage alone and for all four
 * together, through the facade's real store and acceptance path (core has no acceptance; {@link
 * ProposalReview} is it).
 *
 * <p>A stage that re-proposes what was accepted either asks the reviewer the same question forever,
 * or, when its change collides with what acceptance wrote (an id already held, a target already
 * closed), fails or refuses the whole job, so no stage can be accepted twice.
 */
class DreamIdempotenceTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  static Stream<List<String>> selections() {
    var out = new ArrayList<List<String>>();
    DreamStages.NAMES.forEach(name -> out.add(List.of(name)));
    out.add(DreamStages.NAMES);
    return out.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("selections")
  void acceptingAndRunningAgainOverTheSameInputsProposesNothing(List<String> stages) {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(CLOCK).dreamStages(stages).build()) {
      fixture(memory);
      var first = memory.dream(SELF, JORDAN);
      assertThat(first.changes()).as("the fixture exercises " + stages).isNotEmpty();
      for (var stage : stages) {
        assertThat(first.changesBy(stage)).as("changes by " + stage).isNotEmpty();
      }
      memory.acceptProposal(SELF, JORDAN, first.id());

      var second = memory.dream(SELF, JORDAN);
      assertThat(second.stages()).containsExactlyElementsOf(stages);
      assertThat(second.changes()).as("changes proposed after acceptance").isEmpty();
    }
  }

  /** One segment that exercises every stage, each on records of its own. */
  static void fixture(Memory memory) {
    remember(memory, "dup-1", "Jordan prefers window seats.", "travel");
    remember(memory, "dup-2", "Jordan prefers window seats.", "flights");
    remember(memory, "stale", "Jordan works at Initech.", "work");
    remember(memory, "confirmed", "Jordan drinks green tea.", "food");
    remember(memory, "recurring", "Jordan runs on Sundays.", "sport");
    memory.append(JORDAN.withSession("s1"), MemoryMessage.user("No, Jordan works at Initech.", T0));
    memory.append(
        JORDAN.withSession("s1"), MemoryMessage.user("Yes, Jordan drinks green tea.", T0));
    memory.append(
        JORDAN.withSession("s2"), MemoryMessage.user("Reminder: Jordan runs on Sundays.", T0));
    memory.append(
        JORDAN.withSession("s3"), MemoryMessage.user("As always, Jordan runs on Sundays.", T0));
  }

  private static void remember(Memory memory, String id, String text, String topic) {
    memory.remember(
        SELF,
        MemoryRecord.create(
            id, JORDAN, "semantic", text, Map.of("authority", "AGENT", "topics", topic), T0));
  }
}
