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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.extraction.ExtractionAttribution;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #269 speaker-precedence on a task revert's settling (owner decision 2026-12-08). A task's write B
 * bounded a late write L, which was valid from before B. Reverting the task reinstates the belief A
 * that B replaced and reopens L, and settles L against A "as admission would have" (#491). When L
 * is the assistant's and A the user's, admission would hold L under speaker-precedence, so the
 * settling does too: A stays current, L comes back beside it, and a CONFLICT item asks a person.
 * Under {@code record}, L closes A as it always did.
 *
 * <p>A and L are written through the engine, which alone may stamp {@code assertedBy}; the task
 * write and the revert go through the facade.
 */
class TaskRevertSpeakerPrecedenceTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final MemoryScope CODER_SCOPE = SEGMENT.withAgent("coder");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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

  private static MemoryRecord command(
      MemoryScope scope,
      String id,
      String value,
      String speaker,
      Instant validFrom,
      Instant recordedAt) {
    var metadata = new HashMap<String, String>();
    metadata.put("subject", "build");
    metadata.put("predicate", "command");
    metadata.put("cardinality", "one");
    metadata.put(WriteAuthority.KEY, "HUMAN");
    if (speaker != null) {
      metadata.put(ExtractionAttribution.ASSERTED_BY_KEY, speaker);
    }
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC.id(), value, metadata, recordedAt)
        .withValidity(TemporalValidity.startingAt(validFrom, recordedAt));
  }

  private static List<String> current(Memory memory) {
    var out = new ArrayList<String>();
    for (var record : memory.engine().records(SEGMENT)) {
      if (record.validity().isOpenValidity() && record.validity().isCurrentRecord()) {
        out.add(record.content());
      }
    }
    return out;
  }

  @ParameterizedTest
  @EnumSource(
      value = ExtractionAttribution.class,
      names = {"RECORD", "SPEAKER_PRECEDENCE"})
  void aRevertSettlesARestoredAssistantClaimAgainstARestoredUserClaimAsAdmissionWould(
      ExtractionAttribution attribution) {
    var tA = T0;
    var tL = T0.plusSeconds(86_400);
    var tB = T0.plusSeconds(2 * 86_400);
    var clock = new SetClock();
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .admission(
                AdmissionSettings.defaults()
                    .withExtractionPolicy(ExtractionPolicy.defaults().withAttribution(attribution)))
            .build()) {
      // The user's claim.
      clock.now = tA;
      var a = command(SEGMENT, "A", "./gradlew build", "user", tA, tA);
      memory.engine().remember(a, EMBEDDER.embed(a.content()));
      // The task's write, which replaces it.
      clock.now = tB;
      memory.remember(CODER, command(CODER_SCOPE, "B", "make all", null, tB, tB));
      // The assistant's late claim, valid from before the task's write: admission bounds it at B.
      clock.now = tB.plusSeconds(3600);
      var l = command(SEGMENT, "L", "bazel build", "assistant", tL, clock.now);
      memory
          .engine()
          .admit(
              l,
              EMBEDDER.embed(l.content()),
              memory.admissionSettings(),
              com.integrallis.memory.api.admission.MemoryGovernor.none(),
              clock.now,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: the engine stamps the assistant's speaker"));
      assertThat(memory.engine().get(SEGMENT, "L").orElseThrow().validity().validTo())
          .isEqualTo(tB);

      clock.now = tB.plusSeconds(7200);
      var plan = memory.previewTaskRevert(SELF, CODER_SCOPE, tB, null);
      var outcome =
          memory.applyTaskRevert(
              SELF, CODER_SCOPE, tB, null, plan.fingerprint(), WriteAuthority.HUMAN);

      if (attribution == ExtractionAttribution.SPEAKER_PRECEDENCE) {
        assertThat(current(memory))
            .as("the assistant's restored claim does not close the user's: both stand")
            .containsExactlyInAnyOrder("./gradlew build", "bazel build");
        assertThat(outcome.reviewItems()).hasSize(1);
        var item =
            memory.engine().reviewItems(SEGMENT, ReviewItem.Status.OPEN).stream()
                .filter(i -> i.id().equals(outcome.reviewItems().getFirst()))
                .findFirst()
                .orElseThrow();
        assertThat(item.kind()).isEqualTo(ReviewItem.Kind.CONFLICT);
        assertThat(item.evidence()).contains("SpeakerPrecedenceHeld");
      } else {
        assertThat(current(memory))
            .as("under record the later claim settles over the earlier one, as before")
            .containsExactly("bazel build");
        assertThat(outcome.reviewItems()).isEmpty();
      }
    }
  }
}
