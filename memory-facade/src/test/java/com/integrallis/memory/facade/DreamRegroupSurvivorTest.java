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
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.DreamStages;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * When one proposal invalidates a duplicate group's survivor, the group is regrouped around a new
 * survivor elected by the rule the duplicate-merge stage uses ({@code
 * MemoryStore.duplicateSurvivor}: highest trust, then the earliest; a pin does not elect, #526
 * review), over every open copy of the group, not only the copies the stage proposed (#499 review
 * F2, #504 review F-a). Regrouping around the earliest still-open copy proposed a merge the
 * acceptance was bound to refuse (a CORROBORATED copy closed in favour of a REPORTED one) and left
 * the real merge for the next run; electing over the proposed copies only missed a pinned copy,
 * which the stage never proposes.
 */
class DreamRegroupSurvivorTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0.plusSeconds(86_400), ZoneOffset.UTC);
  private static final String TEXT = "Jordan prefers email.";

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

  private static void remember(Memory memory, String id, String trust, Instant at) {
    remember(memory, id, trust, false, at);
  }

  private static void remember(Memory memory, String id, String trust, boolean pinned, Instant at) {
    var metadata =
        new HashMap<String, String>(
            Map.of("authority", "AGENT", "topics", id, Trust.TRUST_KEY, trust));
    if (pinned) {
      metadata.put(com.integrallis.memory.core.LifecycleMaintenance.PINNED_KEY, "true");
    }
    memory.remember(SELF, MemoryRecord.create(id, JORDAN, "semantic", TEXT, metadata, at));
  }

  private static String describe(Change change) {
    return change.operation()
        + " "
        + change.target().orElse("")
        + change.survivor().map(s -> "->" + s).orElse("");
  }

  @Test
  void aRegroupedMergeElectsTheHighestTrustCopyAndIsNotRefused() {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(CLOCK).dreamStages(DreamStages.NAMES).build()) {
      remember(memory, "a1", "AUTHORITATIVE", T0);
      memory.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user("No, " + TEXT, T0.plusSeconds(3600)));
      remember(memory, "r2", "REPORTED", T0.plusSeconds(7200));
      remember(memory, "c3", "CORROBORATED", T0.plusSeconds(7201));

      var proposal = memory.dream(SELF, JORDAN);
      assertThat(proposal.changes().stream().map(DreamRegroupSurvivorTest::describe))
          .as("a1 is retracted, and the rest of its group merges into the highest-trust copy")
          .containsExactlyInAnyOrder("INVALIDATE a1", "SUPERSEDE r2->c3");

      var accepted = memory.acceptProposal(SELF, JORDAN, proposal.id());
      assertThat(accepted.applied())
          .as("no change of the proposal is refused on acceptance")
          .allSatisfy(applied -> assertThat(applied.outcome()).doesNotStartWith("not applied"));
      var open =
          List.of("a1", "r2", "c3").stream()
              .filter(
                  id -> memory.engine().get(JORDAN, id).orElseThrow().validity().isOpenValidity())
              .toList();
      assertThat(open).containsExactly("c3");
      assertThat(memory.dream(SELF, JORDAN).changes()).as("re-dreaming proposes nothing").isEmpty();
    }
  }

  /**
   * The reviewer's probe (#504 review F-a): a pinned CORROBORATED copy outranks the REPORTED ones
   * once the AUTHORITATIVE survivor is retracted. The stage never proposes the pinned copy, so a
   * regrouping that elected only among proposed copies chose r2, and p3 took a second run.
   */
  @Test
  void aRegroupElectsOverEveryOpenCopyIncludingAPinnedOne() {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(CLOCK).dreamStages(DreamStages.NAMES).build()) {
      remember(memory, "a1", "AUTHORITATIVE", T0);
      memory.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user("No, " + TEXT, T0.plusSeconds(3600)));
      remember(memory, "r2", "REPORTED", T0.plusSeconds(7200));
      remember(memory, "p3", "CORROBORATED", true, T0.plusSeconds(7201));
      remember(memory, "r4", "REPORTED", T0.plusSeconds(7202));

      var proposal = memory.dream(SELF, JORDAN);
      assertThat(proposal.changes().stream().map(DreamRegroupSurvivorTest::describe))
          .as("the first run converges on the pinned CORROBORATED copy")
          .containsExactlyInAnyOrder("INVALIDATE a1", "SUPERSEDE r2->p3", "SUPERSEDE r4->p3");
      var accepted = memory.acceptProposal(SELF, JORDAN, proposal.id());
      assertThat(accepted.applied())
          .allSatisfy(applied -> assertThat(applied.outcome()).doesNotStartWith("not applied"));
      assertThat(memory.dream(SELF, JORDAN).changes()).as("re-dreaming proposes nothing").isEmpty();
    }
  }

  /**
   * A pin does not elect on a regroup either (owner decision, #526 review): with the AUTHORITATIVE
   * survivor retracted, a later pinned REPORTED copy does not outrank the earlier REPORTED one. The
   * group regroups around r2; the pinned copy is never proposed and stays current.
   */
  @Test
  void aRegroupDoesNotElectAPinnedCopyOfEqualTrust() {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(CLOCK).dreamStages(DreamStages.NAMES).build()) {
      remember(memory, "a1", "AUTHORITATIVE", T0);
      memory.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user("No, " + TEXT, T0.plusSeconds(3600)));
      remember(memory, "r2", "REPORTED", T0.plusSeconds(7200));
      remember(memory, "p3", "REPORTED", true, T0.plusSeconds(7201));
      remember(memory, "r4", "REPORTED", T0.plusSeconds(7202));

      var proposal = memory.dream(SELF, JORDAN);
      assertThat(proposal.changes().stream().map(DreamRegroupSurvivorTest::describe))
          .as("the group regroups around the earliest copy, not the pinned one")
          .containsExactlyInAnyOrder("INVALIDATE a1", "SUPERSEDE r4->r2");
      var accepted = memory.acceptProposal(SELF, JORDAN, proposal.id());
      assertThat(accepted.applied())
          .allSatisfy(applied -> assertThat(applied.outcome()).doesNotStartWith("not applied"));
      var open =
          List.of("a1", "r2", "p3", "r4").stream()
              .filter(
                  id -> memory.engine().get(JORDAN, id).orElseThrow().validity().isOpenValidity())
              .toList();
      assertThat(open).containsExactly("r2", "p3");
      assertThat(memory.dream(SELF, JORDAN).changes()).as("re-dreaming proposes nothing").isEmpty();
    }
  }
}
