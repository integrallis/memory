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
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * #656, owner decision 2027-01-01 (option B). A rebuild plans and embeds outside the segment's
 * trunk lock once. Under the lock it reads only the change log of claims closed since it started,
 * commits every candidate whose anchor no change touched, and leaves a touched anchor to the
 * writes' own re-derivations, which keep its trunk current. After {@link
 * Memory#MAX_TRUNK_DEFERRALS} rebuilds in a row deferred an anchor, the next rebuild takes that
 * anchor under the lock, so sustained writes to a hub cannot keep it from being compacted.
 *
 * <p>Real facade and stores; a deterministic embedder parks the rebuild inside its preparation,
 * outside the lock, while a write is made.
 */
class TrunkRebuildDeferralTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant LATER = T0.plusSeconds(86_400);

  private static float[] vector(String text) {
    var vector = new float[256];
    for (var word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
      if (!word.isEmpty()) {
        vector[Math.floorMod(word.hashCode(), 256)] += 1;
      }
    }
    return vector;
  }

  /** Runs {@code hook} on an embedding whose text passes {@code when}, then embeds it. */
  private static final class Staged implements Embedder {
    final AtomicReference<Predicate<String>> when = new AtomicReference<>(text -> false);
    final AtomicReference<Runnable> hook = new AtomicReference<>(() -> {});

    @Override
    public float[] embed(String text) {
      if (when.get().test(text)) {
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

  private static List<MemoryRecord> anchored(Memory memory, String anchor) {
    return currentTrunks(memory).stream()
        .filter(t -> anchor.equals(t.metadata().get(ClaimTrunk.ANCHOR_KEY)))
        .toList();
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

  /** Every current trunk holds the embedding of exactly its own text. */
  private static void assertNoStaleEmbedding(Memory memory) {
    for (var trunk : currentTrunks(memory)) {
      var stored = memory.engine().vectorOf(JORDAN, trunk.id());
      assertThat(stored).as(trunk.content()).isPresent();
      assertThat(cosine(stored.get(), vector(trunk.content())))
          .as(trunk.content())
          .isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-6));
    }
  }

  /** Every current claim is cited by some current trunk: nothing compacted was lost. */
  private static void assertEveryCurrentClaimIsCovered(Memory memory, List<String> except) {
    var cited = new java.util.HashSet<String>();
    currentTrunks(memory).forEach(t -> cited.addAll(Derivation.sourceIdsOf(t)));
    for (var record : memory.engine().records(JORDAN)) {
      if (!ClaimTrunk.TRUNK_TYPE.equals(record.typeId())
          && record.validity().isOpenValidity()
          && record.validity().isCurrentRecord()
          && !except.contains(record.id())) {
        assertThat(cited)
            .as("claim " + record.id() + " is in a current trunk")
            .contains(record.id());
      }
    }
  }

  private static List<String> rebuild(Memory memory) {
    return memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
  }

  /**
   * Two anchors, both with a claim the last rebuild did not see, so the next rebuild has a changed
   * trunk to embed for each: Igor's trunk will gain Kyiv, Anna's gains Rostov.
   */
  private static void twoAnchors(Memory memory) {
    memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
    memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
    memory.remember(SELF, claim("anna-birth", "anna-of-rus", "birth-place", "Kiev", 3));
    assertThat(rebuild(memory)).isNotEmpty();
    memory.remember(SELF, claim("death", "igor-of-kiev", "death-place", "Kyiv", 4));
    memory.remember(SELF, claim("anna-death", "anna-of-rus", "death-place", "Rostov", 5));
  }

  /**
   * Runs one rebuild, parked in its preparation (outside the lock) on the embedding of the Igor
   * trunk that names Kyiv, and runs {@code write} meanwhile; the write finishes while the rebuild
   * is parked, so nothing of the write waits for it.
   */
  private static List<String> rebuildWithAWriteDuringItsPreparation(
      Memory memory, Staged embedder, Runnable write) throws Exception {
    var parked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var once = new AtomicBoolean();
    embedder.when.set(
        text -> text.contains(" — ") && text.contains("Kyiv") && once.compareAndSet(false, true));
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
      assertThat(parked.await(30, TimeUnit.SECONDS)).as("rebuild reached its preparation").isTrue();
      var writer = Executors.newSingleThreadExecutor();
      try {
        writer.submit(write).get(10, TimeUnit.SECONDS);
      } finally {
        writer.shutdownNow();
      }
      release.countDown();
      return rebuild.get(30, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      pool.shutdownNow();
      embedder.when.set(text -> false);
    }
  }

  @Test
  void anAnchorAPutTouchedIsDeferredAndLeftCurrentByThePutsOwnReDerivation() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      twoAnchors(memory);
      rebuildWithAWriteDuringItsPreparation(
          memory,
          embedder,
          () ->
              memory.supersede(
                  SELF,
                  JORDAN,
                  "spouse",
                  null,
                  claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 6)));
      assertThat(memory.trunkRebuildDeferrals()).isEqualTo(1);
      assertThat(memory.trunkRebuildForcedAnchors()).isZero();
      assertThat(memory.trunkEmbeddingRetries()).isZero();
      // Igor was deferred: the PUT's own re-derivation keeps it current, never stale.
      var igor = anchored(memory, "igor-of-kiev");
      assertThat(igor).hasSize(1);
      assertThat(igor.getFirst().content())
          .contains("Nadia of Kiev [current]")
          .doesNotContain("Olga of Kiev [current]");
      // Anna was untouched and committed: her trunk now has the claim this rebuild compacted.
      var anna = anchored(memory, "anna-of-rus");
      assertThat(anna).hasSize(1);
      assertThat(anna.getFirst().content()).contains("Rostov");
      assertNoStaleEmbedding(memory);
      // Kyiv waits for a rebuild that commits Igor; the next one, uncontended, does.
      rebuild(memory);
      assertThat(anchored(memory, "igor-of-kiev")).hasSize(1);
      assertThat(anchored(memory, "igor-of-kiev").getFirst().content()).contains("Kyiv");
      assertEveryCurrentClaimIsCovered(memory, List.of());
      assertNoStaleEmbedding(memory);
    }
  }

  @Test
  void anAnchorADeleteTouchedIsDeferredAndNeverNarratesTheDeletedClaim() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      twoAnchors(memory);
      rebuildWithAWriteDuringItsPreparation(
          memory,
          embedder,
          () ->
              assertThat(
                      memory.invalidate(SELF, JORDAN, "birth", InvalidationReason.RETRACTED, null))
                  .isTrue());
      assertThat(memory.trunkRebuildDeferrals()).isEqualTo(1);
      for (var trunk : currentTrunks(memory)) {
        assertThat(Derivation.sourceIdsOf(trunk)).as(trunk.content()).doesNotContain("birth");
        assertThat(trunk.content()).doesNotContain("Novgorod");
      }
      assertThat(anchored(memory, "igor-of-kiev")).hasSize(1);
      assertThat(anchored(memory, "anna-of-rus").getFirst().content()).contains("Rostov");
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * Sustained writes to one hub anchor: every rebuild sees a new supersession of Igor's spouse
   * while it prepares. The first {@link Memory#MAX_TRUNK_DEFERRALS} defer Igor, each leaving the
   * write's re-derivation current; the next takes Igor under the lock and compacts Kyiv into it.
   */
  @Test
  void theDeferralBoundCompactsAHubAnchorUnderSustainedWrites() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      twoAnchors(memory);
      var previous = "spouse";
      for (var n = 1; n <= Memory.MAX_TRUNK_DEFERRALS + 1; n++) {
        var supersede = previous;
        var next = "spouse-" + n;
        var value = "Wife " + n + " of Kiev";
        var second = 10 + n;
        rebuildWithAWriteDuringItsPreparation(
            memory,
            embedder,
            () ->
                memory.supersede(
                    SELF,
                    JORDAN,
                    supersede,
                    null,
                    claim(next, "igor-of-kiev", "spouse", value, second)));
        previous = next;
        var igor = anchored(memory, "igor-of-kiev");
        assertThat(igor).as("after rebuild " + n).hasSize(1);
        assertThat(igor.getFirst().content()).contains(value + " [current]");
        if (n <= Memory.MAX_TRUNK_DEFERRALS) {
          assertThat(memory.trunkRebuildDeferrals()).isEqualTo(n);
          assertThat(memory.trunkRebuildForcedAnchors()).isZero();
          assertThat(igor.getFirst().content())
              .as("deferred, not yet compacted")
              .doesNotContain("Kyiv");
        } else {
          assertThat(memory.trunkRebuildDeferrals()).isEqualTo(Memory.MAX_TRUNK_DEFERRALS);
          assertThat(memory.trunkRebuildForcedAnchors()).isEqualTo(1);
          assertThat(igor.getFirst().content()).as("forced under the lock").contains("Kyiv");
        }
        assertNoStaleEmbedding(memory);
      }
      assertEveryCurrentClaimIsCovered(memory, List.of());
    }
  }

  /**
   * A deferred anchor keeps its current trunk even when that trunk does not cite the claim that
   * touched it: here the candidate gains a claim the last rebuild did not see, and that claim is
   * deleted while the rebuild prepares. Retiring the current trunk would leave Igor's other claims
   * in no trunk.
   */
  @Test
  void aDeferredAnchorKeepsItsCurrentTrunkWhenOnlyTheCandidateCitedTheChange() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      twoAnchors(memory);
      var before = anchored(memory, "igor-of-kiev");
      assertThat(before).hasSize(1);
      rebuildWithAWriteDuringItsPreparation(
          memory,
          embedder,
          () ->
              assertThat(
                      memory.invalidate(SELF, JORDAN, "death", InvalidationReason.RETRACTED, null))
                  .isTrue());
      assertThat(memory.trunkRebuildDeferrals()).isEqualTo(1);
      var igor = anchored(memory, "igor-of-kiev");
      assertThat(igor).extracting(MemoryRecord::id).containsExactly(before.getFirst().id());
      assertEveryCurrentClaimIsCovered(memory, List.of());
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * An anchor is touched when a claim its current trunk cites changed, even when its candidate does
   * not cite that claim. The first build's trunk cites all three of Igor's claims; the rebuild's
   * candidate, with a claim limit of 2, cites two; the third is superseded while it prepares.
   * Committing the candidate beside the write's re-derivation would leave Igor two current trunks,
   * and retiring that re-derivation would drop the new value.
   */
  @Test
  void anAnchorIsTouchedThroughTheClaimsItsCurrentTrunkCites() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      memory.remember(SELF, claim("a-spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.remember(SELF, claim("b-birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      memory.remember(SELF, claim("c-death", "igor-of-kiev", "death-place", "Kyiv", 3));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      var first = anchored(memory, "igor-of-kiev");
      assertThat(first).hasSize(1);
      assertThat(Derivation.sourceIdsOf(first.getFirst())).contains("c-death");
      var parked = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var once = new AtomicBoolean();
      embedder.when.set(text -> text.contains(" — ") && once.compareAndSet(false, true));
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
        var rebuild =
            pool.submit(
                () -> memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 2, LATER));
        assertThat(parked.await(30, TimeUnit.SECONDS)).isTrue();
        var writer = Executors.newSingleThreadExecutor();
        try {
          writer
              .submit(
                  () ->
                      memory.supersede(
                          SELF,
                          JORDAN,
                          "c-death",
                          null,
                          claim("c-death-2", "igor-of-kiev", "death-place", "Chernihiv", 6)))
              .get(10, TimeUnit.SECONDS);
        } finally {
          writer.shutdownNow();
        }
        release.countDown();
        rebuild.get(30, TimeUnit.SECONDS);
      } finally {
        release.countDown();
        pool.shutdownNow();
      }
      var igor = anchored(memory, "igor-of-kiev");
      assertThat(igor).hasSize(1);
      assertThat(igor.getFirst().content()).contains("Chernihiv [current]");
      assertThat(memory.trunkRebuildDeferrals()).isEqualTo(1);
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * An erasure during a rebuild's preparation refuses the rebuild, as one during admission does.
   */
  @Test
  void anErasureDuringThePreparationRefusesTheRebuild() {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      twoAnchors(memory);
      var once = new AtomicBoolean();
      embedder.when.set(
          text -> text.contains(" — ") && text.contains("Kyiv") && once.compareAndSet(false, true));
      embedder.hook.set(() -> memory.erase(SELF, JORDAN, "E1"));
      assertThatThrownBy(() -> rebuild(memory))
          .isInstanceOf(MemoryStore.StaleErasureEpochException.class);
      assertThat(currentTrunks(memory)).isEmpty();
    }
  }

  /**
   * The erasure check holds even when the rebuild would write nothing: every candidate keeps its
   * trunk, so no admission would notice the erasure. The segment is erased while the rebuild
   * prepares (from the PII inspection, which runs for kept candidates too), and the rebuild is
   * refused rather than answering with the ids of erased trunks.
   */
  @Test
  void anErasureDuringAPreparationThatKeepsEveryTrunkRefusesTheRebuild() {
    var armed = new AtomicBoolean();
    var holder = new AtomicReference<Memory>();
    com.integrallis.memory.security.PiiProtector eraser =
        text -> {
          if (text.contains(" — ") && armed.compareAndSet(true, false)) {
            holder.get().erase(SELF, JORDAN, "E-kept");
          }
          return List.of();
        };
    try (var memory =
        Memory.builder()
            .embedder(new Staged())
            .piiProtector(eraser)
            .clock(Clock.fixed(LATER, ZoneOffset.UTC))
            .build()) {
      holder.set(memory);
      memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      rebuild(memory);
      armed.set(true);
      assertThatThrownBy(() -> rebuild(memory))
          .isInstanceOf(MemoryStore.StaleErasureEpochException.class);
      assertThat(armed.get()).as("the erasure ran during the preparation").isFalse();
    }
  }

  /** A clock the test moves. */
  private static final class Moving extends Clock {
    volatile Instant now = LATER;

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /**
   * Found by review of #856's stress probe: a rebuild asked to narrate as of an instant before a
   * write that already ran (a caller that read its clock, then waited for another rebuild) must not
   * commit a candidate that shows the written claim as it was. The write's own re-derivation,
   * narrated at its later instant, stays the anchor's one current trunk.
   */
  @Test
  void aRebuildAsOfAnInstantBeforeAWriteDefersWhatTheWriteChanged() {
    var clock = new Moving();
    try (var memory = Memory.builder().embedder(new Staged()).clock(clock).build()) {
      memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      var asked = LATER.plusSeconds(10);
      clock.now = LATER.plusSeconds(20);
      memory.supersede(
          SELF,
          JORDAN,
          "spouse",
          null,
          claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 3));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, asked);
      var igor = anchored(memory, "igor-of-kiev");
      assertThat(igor).hasSize(1);
      assertThat(igor.getFirst().content())
          .contains("Nadia of Kiev [current]")
          .doesNotContain("Olga of Kiev [current]");
      assertThat(memory.trunkRebuildDeferrals()).isEqualTo(1);
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * Two rebuilds of one segment at once (review of #856's stress probe). Rebuild A is parked in its
   * preparation; a new claim is remembered (no re-derivation); rebuild B then prepares and commits,
   * retiring the trunk A prepared against. A's commit sees that retirement in the change log (a
   * rebuild's retirements are noted as a removal's are), defers Igor, and leaves B's trunk, which
   * has the new claim, the anchor's one current trunk.
   */
  @Test
  void aRebuildCommittedBesideAnotherLeavesOneCurrentTrunk() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      twoAnchors(memory);
      var parked = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var once = new AtomicBoolean();
      embedder.when.set(
          text -> text.contains(" — ") && text.contains("Kyiv") && once.compareAndSet(false, true));
      embedder.hook.set(
          () -> {
            parked.countDown();
            try {
              release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          });
      var pool = Executors.newFixedThreadPool(2);
      try {
        var first = pool.submit(() -> rebuild(memory));
        assertThat(parked.await(30, TimeUnit.SECONDS)).isTrue();
        memory.remember(SELF, claim("burial", "igor-of-kiev", "burial-place", "Vyshhorod", 7));
        var second = pool.submit(() -> rebuild(memory));
        second.get(30, TimeUnit.SECONDS);
        release.countDown();
        first.get(30, TimeUnit.SECONDS);
        second.get(30, TimeUnit.SECONDS);
      } finally {
        release.countDown();
        pool.shutdownNow();
      }
      var igor = anchored(memory, "igor-of-kiev");
      assertThat(igor).hasSize(1);
      assertThat(igor.getFirst().content()).contains("Vyshhorod").contains("Kyiv");
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * The end-time path of a removal re-derives a trunk that does not cite the removed claim (#267):
   * with a claim limit of 2, Igor's trunk cites his first spouse and his birth place but not the
   * second spouse who superseded the first. Deleting the second spouse while a rebuild prepares
   * rewrites that trunk so the first spouse no longer shows an end time. The change log names the
   * trunks that re-derivation wrote, so the rebuild defers Igor rather than committing its
   * candidate, which still shows the end time, beside the rewritten trunk.
   */
  @Test
  void anEndTimeReDerivationDuringAPreparationDefersItsAnchor() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      memory.remember(SELF, claim("a-spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.remember(SELF, claim("b-birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      memory.remember(SELF, claim("anna-birth", "anna-of-rus", "birth-place", "Kiev", 2));
      memory.supersede(
          SELF,
          JORDAN,
          "a-spouse",
          null,
          claim("c-spouse", "igor-of-kiev", "spouse", "Nadia of Kiev", 3));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 2, LATER);
      var before = anchored(memory, "igor-of-kiev");
      assertThat(before).hasSize(1);
      assertThat(Derivation.sourceIdsOf(before.getFirst()))
          .as("the claim limit leaves the second spouse out")
          .contains("a-spouse")
          .doesNotContain("c-spouse");
      // A claim of another anchor the last rebuild did not see, so the next one has a changed
      // trunk to embed, and parks there.
      memory.remember(SELF, claim("anna-death", "anna-of-rus", "death-place", "Rostov", 4));
      // And one of Igor's that sorts before his birth place: with the claim limit of 2, the
      // rebuild's candidate for Igor now cites the first spouse and this title, so it differs
      // from the stored trunk (no keep), yet cites neither spouse change. Only the trunks the
      // removal's re-derivation wrote, in the change log, show the rebuild that Igor changed.
      memory.remember(SELF, claim("a2-title", "igor-of-kiev", "title", "Prince", 4));
      var parked = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var once = new AtomicBoolean();
      embedder.when.set(
          text ->
              text.contains(" — ") && text.contains("Rostov") && once.compareAndSet(false, true));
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
        var rebuild =
            pool.submit(
                () -> memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 2, LATER));
        assertThat(parked.await(30, TimeUnit.SECONDS)).isTrue();
        var writer = Executors.newSingleThreadExecutor();
        try {
          writer
              .submit(
                  () ->
                      assertThat(
                              memory.invalidate(
                                  SELF, JORDAN, "c-spouse", InvalidationReason.RETRACTED, null))
                          .isTrue())
              .get(10, TimeUnit.SECONDS);
        } finally {
          writer.shutdownNow();
        }
        release.countDown();
        rebuild.get(30, TimeUnit.SECONDS);
      } finally {
        release.countDown();
        pool.shutdownNow();
      }
      var igor = anchored(memory, "igor-of-kiev");
      assertThat(igor).hasSize(1);
      assertThat(igor.getFirst().content()).doesNotContain("Nadia").doesNotContain("[until");
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * Review of #856's concurrent-rebuild probe. Rebuild A parks in its preparation; a claim is
   * remembered for an anchor that had no trunk (no re-derivation, so nothing logged); rebuild B
   * then writes that anchor's first trunk. A prepared before the claim existed, so its candidate
   * for that anchor is older. B's written trunks are in the change log, so A defers the anchor
   * instead of committing its older candidate beside B's: one current trunk per anchor, with the
   * new claim in it.
   */
  @Test
  void anOlderRebuildDoesNotCommitBesideATrunkANewerOneWroteForANewAnchor() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.remember(SELF, claim("o1", "olga-of-kiev", "title", "Regent", 2));
      var parked = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var once = new AtomicBoolean();
      embedder.when.set(
          text -> text.contains(" — ") && text.contains("olga") && once.compareAndSet(false, true));
      embedder.hook.set(
          () -> {
            parked.countDown();
            try {
              release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          });
      var pool = Executors.newFixedThreadPool(2);
      try {
        var older =
            pool.submit(
                () -> memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(1), 1, 40, LATER));
        assertThat(parked.await(30, TimeUnit.SECONDS)).isTrue();
        memory.remember(SELF, claim("o2", "olga-of-kiev", "faith", "Christian", 3));
        pool.submit(() -> memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(1), 1, 40, LATER))
            .get(30, TimeUnit.SECONDS);
        release.countDown();
        older.get(30, TimeUnit.SECONDS);
      } finally {
        release.countDown();
        pool.shutdownNow();
      }
      var byAnchor = new java.util.HashMap<String, Integer>();
      currentTrunks(memory)
          .forEach(t -> byAnchor.merge(t.metadata().get(ClaimTrunk.ANCHOR_KEY), 1, Integer::sum));
      assertThat(byAnchor.values())
          .as("one current trunk per anchor " + byAnchor)
          .allMatch(n -> n == 1);
      assertThat(currentTrunks(memory)).anyMatch(t -> t.content().contains("Christian"));
      assertNoStaleEmbedding(memory);
    }
  }

  /**
   * Review of #856's under-lock rebuild probe: as {@link
   * #anOlderRebuildDoesNotCommitBesideATrunkANewerOneWroteForANewAnchor}, but the newer rebuild's
   * preparation throws once, so it rebuilds under the lock as before #656. What that path writes
   * reaches the change log too, so the older rebuild defers the anchors it touched.
   */
  @Test
  void anOlderRebuildDoesNotCommitBesideAnUnderLockRebuild() throws Exception {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.remember(SELF, claim("o1", "olga-of-kiev", "title", "Regent", 2));
      var parked = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var once = new AtomicBoolean();
      var failOnce = new AtomicBoolean();
      embedder.when.set(
          text ->
              text.contains(" — ")
                  && ((text.contains("Christian") && !failOnce.get())
                      || (text.contains("olga") && !once.get())));
      embedder.hook.set(
          () -> {
            if (parked.getCount() == 0 && failOnce.compareAndSet(false, true)) {
              throw new IllegalStateException("embedder down once");
            }
            if (once.compareAndSet(false, true)) {
              parked.countDown();
              try {
                release.await(30, TimeUnit.SECONDS);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
            }
          });
      var pool = Executors.newFixedThreadPool(2);
      try {
        var older =
            pool.submit(
                () -> memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(1), 1, 40, LATER));
        assertThat(parked.await(30, TimeUnit.SECONDS)).isTrue();
        memory.remember(SELF, claim("o2", "olga-of-kiev", "faith", "Christian", 3));
        pool.submit(() -> memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(1), 1, 40, LATER))
            .get(30, TimeUnit.SECONDS);
        release.countDown();
        older.get(30, TimeUnit.SECONDS);
      } finally {
        release.countDown();
        pool.shutdownNow();
      }
      assertThat(failOnce.get()).as("the newer rebuild's preparation threw").isTrue();
      var byAnchor = new java.util.HashMap<String, Integer>();
      currentTrunks(memory)
          .forEach(t -> byAnchor.merge(t.metadata().get(ClaimTrunk.ANCHOR_KEY), 1, Integer::sum));
      assertThat(byAnchor.values())
          .as("one current trunk per anchor " + byAnchor)
          .allMatch(n -> n == 1);
      assertThat(currentTrunks(memory)).anyMatch(t -> t.content().contains("Christian"));
      assertNoStaleEmbedding(memory);
    }
  }

  /** Nothing racing: nothing is deferred or forced, and every changed trunk is committed. */
  @Test
  void anUncontendedRebuildDefersNothing() throws ExecutionException, InterruptedException {
    var embedder = new Staged();
    try (var memory = memory(embedder)) {
      twoAnchors(memory);
      rebuild(memory);
      assertThat(memory.trunkRebuildDeferrals()).isZero();
      assertThat(memory.trunkRebuildForcedAnchors()).isZero();
      assertThat(anchored(memory, "igor-of-kiev").getFirst().content()).contains("Kyiv");
      assertThat(anchored(memory, "anna-of-rus").getFirst().content()).contains("Rostov");
      assertEveryCurrentClaimIsCovered(memory, List.of());
      assertNoStaleEmbedding(memory);
    }
  }
}
