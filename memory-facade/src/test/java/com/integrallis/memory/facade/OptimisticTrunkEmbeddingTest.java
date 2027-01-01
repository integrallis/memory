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
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * #656, owner decision 2026-12-31: a trunk is embedded outside the segment's trunk lock, and the
 * lock is held only to check that what was embedded is still what the trunk must say and to commit.
 * When a write changed it meanwhile, the work is prepared again, up to {@link
 * Memory#MAX_TRUNK_EMBEDDING_ATTEMPTS} times, and then done under the lock as before.
 *
 * <p>Real stores and a real facade throughout; the embedder is deterministic and can hold one call
 * open, which is how a race is staged without timing guesses: a write is made while a rebuild or a
 * re-derivation is parked inside the embedder.
 */
class OptimisticTrunkEmbeddingTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant LATER = T0.plusSeconds(86_400);

  /** Bag-of-words: equal texts embed equally and different texts differently. */
  private static float[] vector(String text) {
    var vector = new float[256];
    for (var word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
      if (!word.isEmpty()) {
        vector[Math.floorMod(word.hashCode(), 256)] += 1;
      }
    }
    return vector;
  }

  /** Runs {@code hook} on the first embedding whose text passes {@code when}, then embeds it. */
  private static final class Staged implements Embedder {
    final AtomicReference<Predicate<String>> when = new AtomicReference<>(text -> false);
    final AtomicReference<Runnable> hook = new AtomicReference<>(() -> {});
    final AtomicInteger trunkEmbeddings = new AtomicInteger();

    @Override
    public float[] embed(String text) {
      if (text.contains(" — ")) {
        trunkEmbeddings.incrementAndGet();
      }
      var predicate = when.get();
      if (predicate.test(text)) {
        hook.get().run();
      }
      return vector(text);
    }

    @Override
    public int dimension() {
      return 256;
    }
  }

  private static MemoryRecord claim(
      String id, String subject, String predicate, String object, int second) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(ClaimGraph.SUBJECT_KEY, subject);
    metadata.put(ClaimGraph.PREDICATE_KEY, predicate);
    metadata.put(ClaimGraph.OBJECT_KEY, object);
    metadata.put(WriteAuthority.KEY, WriteAuthority.HUMAN.name());
    return MemoryRecord.create(
        id,
        JORDAN,
        "semantic",
        subject + " " + predicate + " " + object + ".",
        metadata,
        T0.plusSeconds(second));
  }

  private static Memory memory(Embedder embedder) {
    return Memory.builder().embedder(embedder).clock(Clock.fixed(LATER, ZoneOffset.UTC)).build();
  }

  private static List<MemoryRecord> currentTrunks(Memory memory) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  private static List<String> rebuild(Memory memory) {
    return memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
  }

  /**
   * Every current trunk is stored with the embedding of exactly the text it holds: the stored,
   * normalised vector points the same way as the embedding of its content (cosine 1).
   */
  private static void assertNoStaleEmbedding(Memory memory) {
    for (var trunk : currentTrunks(memory)) {
      var stored = memory.engine().vectorOf(JORDAN, trunk.id());
      assertThat(stored).as(trunk.content()).isPresent();
      assertThat(cosine(stored.get(), vector(trunk.content())))
          .as(trunk.content())
          .isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-6));
    }
  }

  private static double cosine(float[] a, float[] b) {
    double dot = 0, na = 0, nb = 0;
    for (var i = 0; i < a.length; i++) {
      dot += a[i] * b[i];
      na += a[i] * a[i];
      nb += b[i] * b[i];
    }
    return dot / Math.sqrt(na * nb);
  }

  private static void igor(Memory memory) {
    memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
    memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
    assertThat(rebuild(memory)).isNotEmpty();
    // A claim the first build did not see, so the next rebuild has a changed trunk to embed.
    memory.remember(SELF, claim("death", "igor-of-kiev", "death-place", "Kyiv", 3));
  }

  /**
   * Parks a rebuild inside the embedder while it embeds the trunk that names Kyiv, runs {@code
   * write} from this thread meanwhile, and returns once both are done. The write finishing while
   * the rebuild is parked is the point: its embedding holds no lock.
   */
  private static void writeWhileARebuildEmbeds(Memory memory, Staged embedder, Runnable write)
      throws Exception {
    var parked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var once = new AtomicBoolean();
    embedder.when.set(text -> text.contains("Kyiv") && once.compareAndSet(false, true));
    embedder.hook.set(
        () -> {
          parked.countDown();
          try {
            release.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        });
    var pool = Executors.newSingleThreadExecutor();
    try {
      var rebuild = pool.submit(() -> rebuild(memory));
      assertThat(parked.await(30, TimeUnit.SECONDS)).as("rebuild reached its embedding").isTrue();
      var writer = Executors.newSingleThreadExecutor();
      try {
        var done = writer.submit(write);
        // Under the old design the write's re-derivation waited here for the rebuild's lock.
        done.get(10, TimeUnit.SECONDS);
      } finally {
        writer.shutdownNow();
      }
      release.countDown();
      rebuild.get(30, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void aPutBesideARebuildIsNotHeldByItsEmbeddingAndTheRebuildRetries() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      igor(memory);
      writeWhileARebuildEmbeds(
          memory,
          embedder,
          () ->
              memory.supersede(
                  SELF,
                  JORDAN,
                  "spouse",
                  null,
                  claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 4)));
      assertThat(memory.trunkEmbeddingRetries()).isPositive();
      var igor = currentTrunks(memory).stream().filter(t -> t.content().contains("Kyiv")).toList();
      assertThat(igor).hasSize(1);
      assertThat(igor.getFirst().content())
          .contains("Nadia of Kiev [current]")
          .doesNotContain("Olga of Kiev [current]");
      assertNoStaleEmbedding(memory);
    }
  }

  @Test
  void aDeleteBesideARebuildIsNotHeldByItsEmbeddingAndTheRebuildRetries() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      igor(memory);
      writeWhileARebuildEmbeds(
          memory,
          embedder,
          () ->
              assertThat(
                      memory.invalidate(SELF, JORDAN, "birth", InvalidationReason.RETRACTED, null))
                  .isTrue());
      assertThat(memory.trunkEmbeddingRetries()).isPositive();
      for (var trunk : currentTrunks(memory)) {
        assertThat(com.integrallis.memory.api.model.Derivation.sourceIdsOf(trunk))
            .as(trunk.content())
            .doesNotContain("birth");
        assertThat(trunk.content()).doesNotContain("Novgorod");
      }
      assertThat(currentTrunks(memory)).anyMatch(t -> t.content().contains("Kyiv"));
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * Two supersessions of claims one trunk cites: the first's re-derivation is parked in the
   * embedder, outside the lock, while the second commits. The first then finds the trunk changed,
   * prepares again and commits over it, so the one current trunk carries both new values.
   */
  @Test
  void twoSupersessionsOfOneTrunkLoseNeitherUpdate() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      rebuild(memory);
      var parked = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var once = new AtomicBoolean();
      embedder.when.set(
          text ->
              text.contains(" — ") && text.contains("Nadia") && once.compareAndSet(false, true));
      embedder.hook.set(
          () -> {
            parked.countDown();
            try {
              release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          });
      var pool = Executors.newSingleThreadExecutor();
      try {
        var first =
            pool.submit(
                () ->
                    memory.supersede(
                        SELF,
                        JORDAN,
                        "spouse",
                        null,
                        claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 4)));
        assertThat(parked.await(30, TimeUnit.SECONDS)).isTrue();
        var writer = Executors.newSingleThreadExecutor();
        try {
          writer
              .submit(
                  () ->
                      memory.supersede(
                          SELF,
                          JORDAN,
                          "birth",
                          null,
                          claim("birth-2", "igor-of-kiev", "birth-place", "Kyiv", 5)))
              .get(10, TimeUnit.SECONDS);
        } finally {
          writer.shutdownNow();
        }
        release.countDown();
        first.get(30, TimeUnit.SECONDS);
      } finally {
        release.countDown();
        pool.shutdownNow();
      }
      assertThat(memory.trunkEmbeddingRetries()).isPositive();
      var igor = currentTrunks(memory).stream().filter(t -> t.content().contains("igor")).toList();
      assertThat(igor).hasSize(1);
      assertThat(igor.getFirst().content())
          .contains("Nadia of Kiev [current]")
          .contains("Kyiv [current]")
          .doesNotContain("Olga of Kiev [current]")
          .doesNotContain("Novgorod [current]");
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * A rebuild whose trunk changes during every optimistic preparation: after the bounded number of
   * attempts it commits under the lock, as the design before #656 did, and says so in the counters.
   */
  @Test
  void aRebuildThatKeepsLosingTheRaceCommitsUnderTheLockAfterTheLimit() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      igor(memory);
      var outside = new AtomicInteger();
      var writer = Executors.newSingleThreadExecutor();
      try {
        // Each optimistic preparation of the Kyiv trunk sees a new spouse written meanwhile, by
        // another thread so the write takes the lock as a real concurrent write would.
        embedder.when.set(
            text ->
                text.contains(" — ")
                    && text.contains("Kyiv")
                    && outside.get() < Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS);
        embedder.hook.set(
            () -> {
              var n = outside.incrementAndGet();
              try {
                writer
                    .submit(
                        () ->
                            memory.supersede(
                                SELF,
                                JORDAN,
                                n == 1 ? "spouse" : "spouse-" + (n - 1),
                                null,
                                claim(
                                    "spouse-" + n,
                                    "igor-of-kiev",
                                    "spouse",
                                    "Wife " + n + " of Kiev",
                                    10 + n)))
                    .get(10, TimeUnit.SECONDS);
              } catch (Exception failed) {
                throw new IllegalStateException(failed);
              }
            });
        rebuild(memory);
      } finally {
        writer.shutdownNow();
      }
      assertThat(outside.get()).isEqualTo(Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS);
      assertThat(memory.trunkEmbeddingRetries()).isEqualTo(Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS);
      assertThat(memory.trunkEmbeddingLockFallbacks()).isEqualTo(1);
      var last = "Wife " + Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS + " of Kiev [current]";
      var igor = currentTrunks(memory).stream().filter(t -> t.content().contains("Kyiv")).toList();
      assertThat(igor).hasSize(1);
      assertThat(igor.getFirst().content()).contains(last);
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * A preparation that throws is no lost race (review of #856): the rebuild commits under the lock
   * as before #656, and the lock-fallback counter, which counts only exhausted attempts, stays 0.
   */
  @Test
  void aPreparationThatThrowsRunsUnderTheLockWithoutCountingAFallback() {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      igor(memory);
      var once = new AtomicBoolean();
      embedder.when.set(text -> text.contains(" — ") && once.compareAndSet(false, true));
      embedder.hook.set(
          () -> {
            throw new IllegalStateException("embedder down once");
          });
      rebuild(memory);
      assertThat(once.get()).isTrue();
      assertThat(memory.trunkEmbeddingLockFallbacks()).isZero();
      assertThat(memory.trunkEmbeddingRetries()).isZero();
      assertThat(currentTrunks(memory)).anyMatch(t -> t.content().contains("Kyiv"));
      assertNoStaleEmbedding(memory);
    }
  }

  /** Nothing racing: one preparation, no retry, no fallback, and nothing embedded twice. */
  @Test
  void anUncontendedRebuildEmbedsEachChangedTrunkOnce() {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      igor(memory);
      var kept = currentTrunks(memory).stream().map(MemoryRecord::id).toList();
      var before = embedder.trunkEmbeddings.get();
      var written = new java.util.ArrayList<>(rebuild(memory));
      written.removeAll(kept);
      assertThat(written).isNotEmpty();
      assertThat(memory.trunkEmbeddingRetries()).isZero();
      assertThat(memory.trunkEmbeddingLockFallbacks()).isZero();
      assertThat(embedder.trunkEmbeddings.get() - before).isEqualTo(written.size());
      assertNoStaleEmbedding(memory);
    }
  }
}
