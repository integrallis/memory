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

import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SelectedTierErasureTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "shared");
  private static final Principal SELF = Principal.user("shared", "acme");
  private static final Principal TIER = Principal.agent("consolidation", "acme", "shared");
  private static final Instant NOW = Instant.parse("2026-12-30T00:00:00Z");
  private static final String SECRET = "Willowglass private transport details";
  private static final Embedder EMBEDDER =
      new Embedder() {
        public int dimension() {
          return 256;
        }

        public float[] embed(String text) {
          var values = new float[256];
          for (var word : text.split(" ")) values[Math.floorMod(word.hashCode(), values.length)]++;
          return values;
        }
      };

  private static Memory.Builder builder() {
    return Memory.builder()
        .embedder(EMBEDDER)
        .clock(Clock.fixed(NOW, ZoneOffset.UTC))
        .purgeScheduling(false);
  }

  private static void source(Memory memory, String id, String author, String type, String text) {
    memory
        .engine()
        .remember(
            MemoryRecord.create(id, SCOPE, type, text, Map.of("author", author), NOW),
            EMBEDDER.embed(text));
  }

  @Test
  void removesEveryDerivedLevelAndRebuildsFromKeptSourcesAcrossRestart(@TempDir Path directory)
      throws Exception {
    try (var memory = builder().persistentIn(directory).build()) {
      var tier =
          memory.consolidation(TIER, SCOPE, (texts, instruction) -> String.join("\n", texts), 2, 2);
      for (int i = 0; i < 6; i++) {
        String id = "source-" + i;
        source(
            memory,
            id,
            i == 0 ? "dana" : "tom",
            "episodic",
            i == 0 ? SECRET : "Retained public detail " + i);
        tier.onSourceStored(id, NOW);
      }
      source(memory, "decision", "dana", "semantic", "Keep Dana's public decision");
      tier.flush(NOW);
      assertThat(memory.engine().records(SCOPE))
          .filteredOn(r -> r.content().contains(SECRET))
          .hasSizeGreaterThan(1);
      var preview = memory.previewRecordErasure(SELF, SCOPE, "dana", Optional.of("episodic"));
      assertThat(preview.recordIds()).containsExactly("source-0");
      assertThat(preview.copyIds()).isNotEmpty();
      memory.eraseRecords(SELF, SCOPE, "dana", Optional.of("episodic"), "offboard");
      tier.flush(NOW);
      assertThat(memory.engine().records(SCOPE))
          .allSatisfy(
              r -> {
                assertThat(r.content()).doesNotContain(SECRET);
                for (var id : Derivation.sourceIdsOf(r))
                  assertThat(memory.engine().get(SCOPE, id)).isPresent();
              });
      assertThat(memory.engine().get(SCOPE, "decision")).isPresent();
      for (int i = 1; i < 6; i++) assertThat(memory.engine().get(SCOPE, "source-" + i)).isPresent();
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
    try (var files = Files.walk(directory)) {
      for (var file : files.filter(Files::isRegularFile).toList())
        assertThat(new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8))
            .doesNotContain(SECRET);
    }
    try (var memory = builder().persistentIn(directory).build()) {
      assertThat(memory.engine().get(SCOPE, "decision")).isPresent();
      assertThat(memory.engine().get(SCOPE, "source-0")).isEmpty();
      source(
          memory,
          "later",
          "dana",
          "episodic",
          "Fresh authorized message after offboarding selection");
      memory.eraseRecords(SELF, SCOPE, "dana", Optional.of("episodic"), "offboard");
      assertThat(memory.engine().get(SCOPE, "later")).isPresent();
    }
  }

  @Test
  void selectedErasureDoesNotWaitForAnInflightSummaryAndDropsItsLateWrite() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var first = new AtomicBoolean(true);
    Summarizer summarizer =
        (texts, instruction) -> {
          if (first.getAndSet(false)) {
            entered.countDown();
            try {
              if (!release.await(20, TimeUnit.SECONDS))
                throw new IllegalStateException("test did not release summarizer");
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException(interrupted);
            }
          }
          return String.join("\n", texts);
        };
    try (var memory = builder().build();
        var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      var tier = memory.consolidation(TIER, SCOPE, summarizer, 2, 2);
      source(memory, "private", "dana", "episodic", SECRET);
      source(memory, "public", "tom", "episodic", "Retained public detail");
      tier.onSourceStored("private", NOW);
      var derivation = tasks.submit(() -> tier.onSourceStored("public", NOW));
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        tasks
            .submit(
                () -> memory.eraseRecords(SELF, SCOPE, "dana", Optional.of("episodic"), "offboard"))
            .get(10, TimeUnit.SECONDS);
      } finally {
        release.countDown();
      }
      derivation.get(10, TimeUnit.SECONDS);
      assertThat(tier.derivationsDroppedByErasure()).isEqualTo(1);
      tier.flush(NOW);
      assertThat(memory.engine().records(SCOPE))
          .allSatisfy(r -> assertThat(r.content()).doesNotContain(SECRET));
      assertThat(memory.engine().get(SCOPE, "public")).isPresent();
    }
  }
}
