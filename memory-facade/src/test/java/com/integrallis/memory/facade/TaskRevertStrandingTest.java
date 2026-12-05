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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * A task revert leaves nothing the task's write closed stranded.
 *
 * <ul>
 *   <li>#535: a copy retired in favour of the task's write, by a dreamed duplicate merge (closed as
 *       of the pass) or by compaction when the survivor's valid-from is no later than the copy's,
 *       was left closed: the plan matched the retirement by its instant, which is not the task
 *       write's valid-from. The retirement names the task write under {@code supersededBy}, and
 *       that is what attributes it to the task.
 *   <li>#491: a record the task's write bounded (a late write valid from before the task write,
 *       closed at its valid-from by admission) stayed closed at a valid-from that, after the
 *       revert, never held.
 * </ul>
 */
class TaskRevertStrandingTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final MemoryScope BOT = SEGMENT.withAgent("bot");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal BOT_AGENT = Principal.agent("bot", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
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

  /** A clock the test moves. */
  private static final class SetClock extends Clock {
    private Instant now = T0;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private static Memory memory(Clock clock) {
    return Memory.builder()
        .embedder(EMBEDDER)
        .clock(clock)
        .dreamStages(List.of("duplicate-merge"))
        .build();
  }

  /** Writes one copy of {@link #TEXT} in the bot's scope, valid from {@code validFrom}. */
  private static void copy(
      Memory memory, String id, Trust trust, Instant validFrom, Instant recordedAt) {
    var metadata = new HashMap<String, String>(Map.of("authority", "AGENT", "topics", id));
    metadata.put(Trust.TRUST_KEY, trust.declared());
    memory
        .engine()
        .remember(
            MemoryRecord.create(id, BOT, "semantic", TEXT, metadata, recordedAt)
                .withValidity(TemporalValidity.startingAt(validFrom, recordedAt)),
            EMBEDDER.embed(TEXT));
  }

  private static void merge(Memory memory, String path) {
    if (path.equals("dreamed")) {
      var proposal = memory.dream(SELF, SEGMENT);
      assertThat(proposal.changes()).as("the dream proposes the merge").isNotEmpty();
      memory.acceptProposal(SELF, SEGMENT, proposal.id());
    } else {
      memory.deduplicate(SEGMENT, 1.0);
    }
  }

  /** The current records of the segment, id to content. */
  private static Map<String, String> current(Memory memory) {
    var out = new TreeMap<String, String>();
    for (var record : memory.engine().records(SEGMENT)) {
      if (record.validity().isOpenValidity() && record.validity().isCurrentRecord()) {
        out.put(record.id(), record.content());
      }
    }
    return out;
  }

  /**
   * Writes the retired copy and the task's higher-trust survivor, merges them along {@code path},
   * reverts the task, and checks that the copy is current again.
   */
  private static void assertRevertBringsTheCopyBack(
      String path, Instant copyFrom, Instant taskFrom, Instant taskRecorded) {
    var clock = new SetClock();
    try (var memory = memory(clock)) {
      clock.now = T0.plusSeconds(10);
      copy(memory, "a-legit", Trust.REPORTED, copyFrom, clock.now);
      clock.now = taskRecorded;
      copy(memory, "b-task", Trust.AUTHORITATIVE, taskFrom, taskRecorded);
      clock.now = T0.plusSeconds(1000);
      merge(memory, path);
      assertThat(current(memory)).as(path + ": the merge keeps the task's copy").hasSize(1);
      assertThat(current(memory)).containsKey("b-task");

      var since = T0.plusSeconds(50);
      var plan = memory.previewTaskRevert(SELF, BOT, since, null);
      assertThat(plan.render())
          .as(path + ": the plan reinstates the copy retired in favour of the task's write")
          .contains("reinstate a-legit (superseded by b-task)");
      memory.applyTaskRevert(SELF, BOT, since, null, plan.fingerprint(), WriteAuthority.HUMAN);

      assertThat(current(memory).values())
          .as(path + ": after the revert one copy of the fact is current again")
          .containsExactly(TEXT);
      assertThat(current(memory)).doesNotContainKey("b-task");
    }
  }

  @Test
  void revertingTheTaskThatWroteADreamedMergesSurvivorBringsTheRetiredCopyBack() {
    assertRevertBringsTheCopyBack(
        "dreamed", T0.plusSeconds(10), T0.plusSeconds(100), T0.plusSeconds(100));
  }

  @Test
  void
      revertingTheTaskWhoseSurvivorIsValidFromNoLaterThanTheCopyBringsTheCopyBackAfterCompaction() {
    assertRevertBringsTheCopyBack(
        "compacted", T0.plusSeconds(10), T0.plusSeconds(5), T0.plusSeconds(100));
  }

  @Test
  void revertingTheTaskWhoseSurvivorIsValidFromNoLaterThanTheCopyBringsTheCopyBackAfterADream() {
    assertRevertBringsTheCopyBack(
        "dreamed", T0.plusSeconds(10), T0.plusSeconds(5), T0.plusSeconds(100));
  }

  @Test
  void aRetirementByAnotherWriterAfterTheTaskWriteIsStillNotTheTasks() {
    // The pointer attributes only the claim that set it: a copy the task's write superseded and
    // that a person retracted afterwards stays retracted.
    var clock = new SetClock();
    try (var memory = memory(clock)) {
      clock.now = T0.plusSeconds(10);
      copy(memory, "a-legit", Trust.REPORTED, clock.now, clock.now);
      clock.now = T0.plusSeconds(100);
      copy(memory, "b-task", Trust.AUTHORITATIVE, clock.now, clock.now);
      clock.now = T0.plusSeconds(1000);
      merge(memory, "dreamed");
      clock.now = T0.plusSeconds(2000);
      memory
          .engine()
          .invalidate(
              SEGMENT,
              "a-legit",
              InvalidationClaim.of(clock.now, InvalidationReason.RETRACTED, "jordan", clock.now));

      var since = T0.plusSeconds(50);
      var plan = memory.previewTaskRevert(SELF, BOT, since, null);
      assertThat(plan.reinstate()).isEmpty();
      assertThat(plan.left()).extracting(h -> h.recordId()).containsExactly("a-legit");
    }
  }

  // --- #491 -----------------------------------------------------------------------------------

  private static final MemoryScope CODER_SCOPE = SEGMENT.withAgent("coder");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");

  private static MemoryRecord command(
      MemoryScope scope, String id, String value, Instant validFrom, Instant recordedAt) {
    return MemoryRecord.create(
            id,
            scope,
            MemoryType.SEMANTIC.id(),
            value,
            Map.of(
                "subject",
                "build",
                "predicate",
                "command",
                "cardinality",
                "one",
                WriteAuthority.KEY,
                "HUMAN"),
            recordedAt)
        .withValidity(TemporalValidity.startingAt(validFrom, recordedAt));
  }

  @Test
  void revertingATaskWriteReopensTheLateWriteItBoundedAndBoundsTheReinstatedBeliefByIt() {
    var tA = T0;
    var tL = T0.plusSeconds(86_400);
    var tB = T0.plusSeconds(2 * 86_400);
    var clock = new SetClock();
    try (var memory = memory(clock)) {
      clock.now = tA;
      memory.remember(SELF, command(SEGMENT, "A", "./gradlew build", tA, tA));
      clock.now = tB;
      memory.remember(CODER, command(CODER_SCOPE, "B", "make all", tB, tB));
      // A late write of the user's, valid from before the task's write: admission bounds it there.
      clock.now = tB.plusSeconds(3600);
      memory.remember(SELF, command(SEGMENT, "L", "bazel build", tL, clock.now));
      var bounded = memory.engine().get(SEGMENT, "L").orElseThrow();
      assertThat(bounded.validity().validTo()).as("admission bounds L at B").isEqualTo(tB);
      var beforeRevert = clock.now;

      clock.now = tB.plusSeconds(7200);
      var plan = memory.previewTaskRevert(SELF, CODER_SCOPE, tB, null);
      assertThat(plan.render()).as("the preview lists the bounded record").contains("L");
      memory.applyTaskRevert(SELF, CODER_SCOPE, tB, null, plan.fingerprint(), WriteAuthority.HUMAN);

      assertThat(current(memory).values())
          .as("as known now, L holds from its own valid-from on, open")
          .containsExactly("bazel build");
      var history = memory.engine().history(SEGMENT, "build", "command");
      var asKnownNow = new TreeSet<String>();
      var asKnownBefore = new TreeSet<String>();
      var midway = tL.plusSeconds(3600);
      var later = tB.plusSeconds(60);
      for (var record : history) {
        var v = record.validity();
        if (v.isValidAt(later, clock.now) && v.wasKnownAt(clock.now)) {
          asKnownNow.add("later:" + record.content());
        }
        if (v.isValidAt(midway, clock.now) && v.wasKnownAt(clock.now)) {
          asKnownNow.add("midway:" + record.content());
        }
        if (v.isValidAt(tA.plusSeconds(60), clock.now) && v.wasKnownAt(clock.now)) {
          asKnownNow.add("early:" + record.content());
        }
        if (v.isValidAt(later, beforeRevert) && v.wasKnownAt(beforeRevert)) {
          asKnownBefore.add("later:" + record.content());
        }
        if (v.isValidAt(midway, beforeRevert) && v.wasKnownAt(beforeRevert)) {
          asKnownBefore.add("midway:" + record.content());
        }
      }
      assertThat(asKnownNow)
          .as("as known now: A until L begins, then L, and B never held")
          .containsExactlyInAnyOrder(
              "early:./gradlew build", "midway:bazel build", "later:bazel build");
      assertThat(asKnownBefore)
          .as("as known before the revert, nothing changed")
          .containsExactlyInAnyOrder(
              "midway:./gradlew build", "midway:bazel build", "later:make all");
    }
  }

  private static MemoryRecord trusted(MemoryRecord record, Trust trust) {
    return record.withMetadata(Trust.TRUST_KEY, trust.declared());
  }

  @Test
  void aBoundedWriteThatMayNotSupersedeTheReinstatedBeliefComesBackBesideItWithAConflictItem() {
    var tA = T0;
    var tL = T0.plusSeconds(86_400);
    var tB = T0.plusSeconds(2 * 86_400);
    var clock = new SetClock();
    try (var memory = memory(clock)) {
      clock.now = tA;
      memory.remember(
          SELF, trusted(command(SEGMENT, "A", "./gradlew build", tA, tA), Trust.AUTHORITATIVE));
      clock.now = tB;
      memory.remember(
          CODER, trusted(command(CODER_SCOPE, "B", "make all", tB, tB), Trust.AUTHORITATIVE));
      clock.now = tB.plusSeconds(3600);
      memory.remember(
          SELF, trusted(command(SEGMENT, "L", "bazel build", tL, clock.now), Trust.REPORTED));

      clock.now = tB.plusSeconds(7200);
      var plan = memory.previewTaskRevert(SELF, CODER_SCOPE, tB, null);
      var outcome =
          memory.applyTaskRevert(
              SELF, CODER_SCOPE, tB, null, plan.fingerprint(), WriteAuthority.HUMAN);

      assertThat(current(memory).values())
          .as("the less-trusted late write may not bound the reinstated belief: both stand")
          .containsExactlyInAnyOrder("./gradlew build", "bazel build");
      assertThat(outcome.reviewItems()).hasSize(1);
      var item =
          memory
              .engine()
              .reviewItems(SEGMENT, com.integrallis.memory.api.review.ReviewItem.Status.OPEN)
              .stream()
              .filter(i -> i.id().equals(outcome.reviewItems().getFirst()))
              .findFirst()
              .orElseThrow();
      assertThat(item.kind()).isEqualTo(com.integrallis.memory.api.review.ReviewItem.Kind.CONFLICT);
      assertThat(item.evidence()).contains(outcome.revertId()).contains("L was bounded");
    }
  }
}
