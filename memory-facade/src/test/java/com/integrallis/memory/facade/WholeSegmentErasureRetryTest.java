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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WholeSegmentErasureRetryTest {
  private static final MemoryScope TEAM = MemoryScope.of("acme", "team");
  private static final Principal OWNER = Principal.user("team", "acme");
  private static final Embedder EMBEDDER =
      new Embedder() {
        public float[] embed(String text) {
          return new float[] {1, 0, 0};
        }

        public int dimension() {
          return 3;
        }
      };

  static final class TestClock extends Clock {
    Instant now = Instant.parse("2026-12-30T00:00:00Z");

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zone) {
      return this;
    }

    public Instant instant() {
      return now;
    }
  }

  private static void remember(Memory memory, String id, TestClock clock) {
    memory.remember(
        OWNER,
        MemoryRecord.create(
            id,
            TEAM,
            MemoryType.SEMANTIC,
            "Team ledger " + id,
            Map.of("authority", "HUMAN"),
            clock.instant()));
  }

  @Test
  void completedRetriesKeepFreshRecordsSessionsAndDoNotRepeatDeploymentDeletion() {
    for (boolean purge : new boolean[] {false, true}) {
      var clock = new TestClock();
      try (var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build()) {
        remember(memory, "old", clock);
        var callbacks = new AtomicInteger();
        memory.erase(OWNER, TEAM, "same-request", ignored -> callbacks.incrementAndGet());
        if (purge) memory.erasurePurge().runNow();
        var original = memory.erasureStatus("acme", "same-request").orElseThrow();
        clock.now = clock.now.plusSeconds(60);
        remember(memory, "fresh", clock);
        var session = TEAM.withSession("fresh-session");
        memory.append(
            OWNER, session, MemoryMessage.user("new session survives retry", clock.instant()));
        var repeated =
            memory.erase(OWNER, TEAM, "same-request", ignored -> callbacks.incrementAndGet());
        assertThat(repeated).isEqualTo(original);
        assertThat(callbacks).hasValue(1);
        assertThat(memory.engine().erasureEpoch(TEAM)).isEqualTo(original.segmentEpoch());
        assertThat(memory.engine().get(TEAM, "fresh")).isPresent();
        assertThat(memory.sessions().get(session, clock.instant())).isPresent();
        assertThat(memory.sessions().get(session, clock.instant()).orElseThrow().messages())
            .hasSize(1);
      }
    }
  }

  @Test
  void interruptedRetryKeepsTheOriginalEpochAndFreshTeamState() {
    var clock = new TestClock();
    try (var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build()) {
      remember(memory, "old", clock);
      memory
          .partitionAcls()
          .put(
              TEAM,
              "old-agent",
              com.integrallis.memory.security.PartitionAcl.Role.MEMBER,
              com.integrallis.memory.security.PartitionAcl.Kind.SHARED);
      assertThatThrownBy(
              () ->
                  memory.erase(
                      OWNER,
                      TEAM,
                      "interrupted",
                      ignored -> {
                        throw new IllegalStateException("deployment store unavailable");
                      }))
          .isInstanceOf(IllegalStateException.class);
      var begun = memory.erasureStatus("acme", "interrupted").orElseThrow();
      assertThat(memory.partitionAcls().find(TEAM)).isEmpty();
      clock.now = clock.now.plusSeconds(60);
      remember(memory, "fresh", clock);
      var session = TEAM.withSession("fresh-session");
      memory.append(OWNER, session, MemoryMessage.user("fresh turn", clock.instant()));
      memory
          .partitionAcls()
          .put(
              TEAM,
              "fresh-agent",
              com.integrallis.memory.security.PartitionAcl.Role.MEMBER,
              com.integrallis.memory.security.PartitionAcl.Kind.SHARED);
      var completed = memory.erase(OWNER, TEAM, "interrupted");
      assertThat(completed.segmentEpoch()).isEqualTo(begun.segmentEpoch());
      assertThat(completed.erasedAt()).isEqualTo(begun.erasedAt());
      assertThat(completed.purgeDeadline()).isEqualTo(begun.purgeDeadline());
      assertThat(memory.engine().get(TEAM, "fresh")).isPresent();
      assertThat(memory.sessions().get(session, clock.instant())).isPresent();
      assertThat(memory.partitionAcls().find(TEAM).orElseThrow().entries())
          .containsOnlyKeys("fresh-agent");
      memory.erasurePurge().runNow();
      assertThat(memory.partitionAcls().find(TEAM).orElseThrow().entries())
          .containsOnlyKeys("fresh-agent");
    }
  }

  @Test
  void restartRollsForwardTheOldEpochAndKeepsNewTeamMembership(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) {
    var clock = new TestClock();
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .persistentIn(directory)
            .attachmentStore(
                new com.integrallis.memory.store.embedded.FileDocumentStore(
                    directory.resolve("attachments.log")))
            .purgeScheduling(false)
            .build()) {
      remember(memory, "old", clock);
      memory
          .partitionAcls()
          .put(
              TEAM,
              "old-agent",
              com.integrallis.memory.security.PartitionAcl.Role.MEMBER,
              com.integrallis.memory.security.PartitionAcl.Kind.SHARED);
      assertThatThrownBy(
              () ->
                  memory.erase(
                      OWNER,
                      TEAM,
                      "restart-request",
                      ignored -> {
                        throw new IllegalStateException("interrupted deployment cleanup");
                      }))
          .isInstanceOf(IllegalStateException.class);
      clock.now = clock.now.plusSeconds(60);
      remember(memory, "fresh", clock);
      memory.append(
          OWNER,
          TEAM.withSession("fresh-session"),
          MemoryMessage.user("fresh after interruption", clock.instant()));
      memory
          .partitionAcls()
          .put(
              TEAM,
              "fresh-agent",
              com.integrallis.memory.security.PartitionAcl.Role.MEMBER,
              com.integrallis.memory.security.PartitionAcl.Kind.SHARED);
    }
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .persistentIn(directory)
            .attachmentStore(
                new com.integrallis.memory.store.embedded.FileDocumentStore(
                    directory.resolve("attachments.log")))
            .purgeScheduling(false)
            .build()) {
      assertThat(memory.engine().get(TEAM, "old")).isEmpty();
      assertThat(memory.engine().get(TEAM, "fresh")).isPresent();
      assertThat(memory.sessions().get(TEAM.withSession("fresh-session"), clock.instant()))
          .isPresent();
      assertThat(memory.partitionAcls().find(TEAM).orElseThrow().entries())
          .containsOnlyKeys("fresh-agent");
      var completed = memory.erasureStatus("acme", "restart-request").orElseThrow();
      assertThat(completed.purgeStatus())
          .isEqualTo(com.integrallis.memory.api.erasure.PurgeStatus.PENDING);
      assertThat(memory.erase(OWNER, TEAM, "restart-request")).isEqualTo(completed);
      assertThat(memory.engine().get(TEAM, "fresh")).isPresent();
      assertThat(memory.partitionAcls().find(TEAM).orElseThrow().entries())
          .containsOnlyKeys("fresh-agent");
    }
  }

  @Test
  void coreRequestIdentityDoesNotDependOnRetryTimeOrIssuer() {
    var clock = new TestClock();
    try (var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build()) {
      remember(memory, "old", clock);
      var first =
          memory.engine().erase(TEAM, "core-request", clock.instant(), "first-issuer", true);
      clock.now = clock.now.plusSeconds(60);
      remember(memory, "fresh", clock);
      var repeated =
          memory.engine().erase(TEAM, "core-request", clock.instant(), "second-issuer", true);
      assertThat(repeated).isEqualTo(first);
      assertThat(memory.engine().get(TEAM, "fresh")).isPresent();
      assertThatThrownBy(
              () ->
                  memory
                      .engine()
                      .beginErasure(
                          MemoryScope.of("acme", "other"),
                          "core-request",
                          clock.instant(),
                          "second-issuer"))
          .isInstanceOf(MemoryStore.DuplicateErasureRequestException.class);
    }
  }
}
