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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationEvent;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.consolidation.Consolidation;
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import com.integrallis.memory.core.projection.ProjectionWriteBack;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #267, the supersede path through the facade: a claim trunk or a consolidation tier written before
 * a source was superseded does not keep serving the superseded version as current. Covered here:
 * {@link Memory#supersede} (the server's {@code PUT}), a contradicting {@link Memory#remember} (a
 * stated correction) and an edited projection file ({@link Memory#syncProjection}, which supersedes
 * the record the file renders). Forget and retraction have their own tests ({@code
 * TrunkForgetSafetyTest}, {@code RemovalReachesTierTest}).
 *
 * <p>The tier is wired the way memory-server wires it: the facade's governor offers every admission
 * to it. Its summariser is verbatim, so a summary carries exactly what reached the tier.
 */
class SupersessionReachesDerivedTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal TIER = Principal.agent("consolidation", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant LATER = T0.plusSeconds(86_400);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[256];
          for (var word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 256)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 256;
        }
      };

  private static final Summarizer VERBATIM = (texts, instruction) -> String.join("\n", texts);

  @TempDir Path dir;

  private final AtomicReference<Consolidation> tier = new AtomicReference<>();

  private final Memory memory =
      Memory.builder()
          .embedder(EMBEDDER)
          .clock(Clock.fixed(LATER, ZoneOffset.UTC))
          .governor(
              decision -> {
                var consolidation = tier.get();
                if (consolidation != null
                    && !decision.candidate().typeId().startsWith("summary.")
                    && !ClaimTrunk.TRUNK_TYPE.equals(decision.candidate().typeId())) {
                  consolidation.onAdmission(decision, LATER);
                }
              })
          .build();

  @AfterEach
  void tearDown() {
    memory.close();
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

  private void family() {
    memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
    memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
    var before = memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
    assertThat(before).isNotEmpty();
    assertThat(currentTrunks())
        .extracting(MemoryRecord::content)
        .anyMatch(text -> text.contains("spouse: Olga of Kiev [current]"));
  }

  private List<MemoryRecord> currentTrunks() {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
        .filter(SupersessionReachesDerivedTest::current)
        .toList();
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private java.util.Set<String> cited() {
    var cited = new HashSet<String>();
    currentTrunks().forEach(trunk -> cited.addAll(Derivation.sourceIdsOf(trunk)));
    return cited;
  }

  /** The superseded value is history, the new one current, the birth place still covered. */
  private void assertTrunksNarrateTheCorrection(String replacementId) {
    assertThat(currentTrunks())
        .extracting(MemoryRecord::content)
        .noneMatch(text -> text.contains("Olga of Kiev [current]"))
        .anyMatch(text -> text.contains("Nadia of Kiev [current]"))
        .anyMatch(text -> text.contains("birth-place: Novgorod [current]"));
    assertThat(cited()).contains(replacementId, "birth");
  }

  @ParameterizedTest
  @EnumSource(
      value = InvalidationReason.class,
      names = {"SUPERSEDED", "CORRECTED", "RETRACTED", "FORGOTTEN"})
  void anEventLeavesNoTrunkNarratingTheRetiredClaimAsCurrent(InvalidationReason reason) {
    family();

    assertThat(memory.applyEvent(SELF, JORDAN, spouseEvent(reason))).containsExactly("spouse");

    assertThat(currentTrunks())
        .extracting(MemoryRecord::content)
        .noneMatch(text -> text.contains("Olga of Kiev [current]"))
        .anyMatch(text -> text.contains("birth-place: Novgorod [current]"));
    if (ClaimTrunk.REMOVING_REASONS.contains(reason)) {
      assertThat(currentTrunks())
          .extracting(MemoryRecord::content)
          .noneMatch(text -> text.contains("Olga of Kiev"));
    } else {
      assertThat(currentTrunks())
          .extracting(MemoryRecord::content)
          .anyMatch(text -> text.contains("Olga of Kiev [until " + LATER));
    }
    assertThat(memory.engine().get(JORDAN, "spouse").orElseThrow().validity().isOpenValidity())
        .isFalse();
  }

  @Test
  void anEventRemovesRetiredClaimsFromHostSummaries() {
    var consolidation = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 2);
    tier.set(consolidation);
    memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
    memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
    consolidation.flush(LATER);
    assertThat(currentSummaries()).anyMatch(text -> text.contains("Olga of Kiev"));

    assertThat(memory.applyEvent(SELF, JORDAN, spouseEvent(InvalidationReason.SUPERSEDED)))
        .containsExactly("spouse");
    consolidation.flush(LATER);

    assertThat(currentSummaries()).noneMatch(text -> text.contains("Olga of Kiev"));
    assertThat(memory.engine().get(JORDAN, "birth").orElseThrow().validity().isOpenValidity())
        .isTrue();
  }

  private static InvalidationEvent spouseEvent(InvalidationReason reason) {
    return new InvalidationEvent(
        "registry",
        "igor-of-kiev",
        "spouse",
        reason,
        LATER,
        LATER,
        WriteAuthority.HUMAN,
        "registry-correction");
  }

  @Test
  void aSupersededClaimLeavesNoTrunkNarratingItAsCurrent() {
    family();

    var decision =
        memory.supersede(
            SELF,
            JORDAN,
            "spouse",
            null,
            claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 3));

    assertThat(decision).isNotInstanceOf(AdmissionDecision.Refused.class);
    assertThat(memory.engine().get(JORDAN, "spouse").orElseThrow().validity().isOpenValidity())
        .isFalse();
    assertTrunksNarrateTheCorrection("spouse-2");
  }

  @Test
  void aContradictingClaimLeavesNoTrunkNarratingTheOldValueAsCurrent() {
    family();

    var decision =
        memory.remember(SELF, claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 3));

    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertTrunksNarrateTheCorrection("spouse-2");
  }

  @Test
  void anEditedProjectionFileLeavesNoTrunkCitingOnlyTheVersionItReplaced() throws IOException {
    family();
    var projection = dir.resolve(".memory");
    memory.syncProjection(SELF, JORDAN, projection);
    var file = projection.resolve("spouse.md");
    var text = Files.readString(file);
    assertThat(text).contains("Olga of Kiev.");
    Files.writeString(file, text.replace("Olga of Kiev.", "Olga of Kiev, in Kiev."));

    var report = memory.syncProjection(SELF, JORDAN, projection);

    var edited = report.of(ProjectionWriteBack.Kind.SUPERSEDED);
    assertThat(edited).extracting(ProjectionWriteBack.Change::recordId).containsExactly("spouse");
    var replacement = edited.getFirst().detail();
    assertThat(cited()).contains(replacement, "birth");
  }

  @Test
  void anEditedProjectionFileLeavesNoCurrentSummaryCarryingTheVersionItReplaced()
      throws IOException {
    var consolidation = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 2);
    tier.set(consolidation);
    var texts =
        Map.of(
            "e1", "Jordan's locker code is 4471.",
            "e2", "Jordan parks on level 3.",
            "e3", "Jordan takes the 8:10 train.",
            "e4", "Jordan's desk is by the window.");
    for (var id : List.of("e1", "e2", "e3", "e4")) {
      memory.remember(
          SELF,
          MemoryRecord.create(
              id,
              JORDAN,
              "episodic",
              texts.get(id),
              Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
              T0.plusSeconds(id.charAt(1))));
    }
    consolidation.flush(LATER);
    assertThat(currentSummaries()).anyMatch(text -> text.contains("4471"));
    var projection = dir.resolve(".memory");
    memory.syncProjection(SELF, JORDAN, projection);
    var file = projection.resolve("e1.md");
    var text = Files.readString(file);
    Files.writeString(file, text.replace("4471", "9902"));

    var report = memory.syncProjection(SELF, JORDAN, projection);
    consolidation.flush(LATER);

    assertThat(report.of(ProjectionWriteBack.Kind.SUPERSEDED))
        .extracting(ProjectionWriteBack.Change::recordId)
        .containsExactly("e1");
    assertThat(currentSummaries())
        .noneMatch(summary -> summary.contains("4471"))
        .anyMatch(summary -> summary.contains("9902"));
  }

  private List<String> currentSummaries() {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> record.typeId().startsWith("summary."))
        .filter(SupersessionReachesDerivedTest::current)
        .map(MemoryRecord::content)
        .toList();
  }

  /**
   * Review of #645: a trunk derivation that fails after the write (here the embedder refuses a
   * trunk's text) never fails the write. It is counted and logged; on the supersede path the trunk
   * that cited the closed claim stays current rather than being retired with no replacement, and on
   * the removal path the trunk citing the removed claim is still retired, so a forget never leaves
   * the forgotten claim narrated.
   */
  @Test
  void aTrunkDerivationThatFailsLeavesTheWriteStandingAndIsCounted() {
    var refuseTrunks = new java.util.concurrent.atomic.AtomicBoolean();
    Embedder flaky =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            if (refuseTrunks.get() && text.contains("[current]")) {
              throw new IllegalStateException("embedder down");
            }
            return EMBEDDER.embed(text);
          }

          @Override
          public int dimension() {
            return EMBEDDER.dimension();
          }
        };
    try (var flakyMemory =
        Memory.builder().embedder(flaky).clock(Clock.fixed(LATER, ZoneOffset.UTC)).build()) {
      flakyMemory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      flakyMemory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      flakyMemory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      var before = trunksOf(flakyMemory);
      assertThat(before).hasSize(1);
      refuseTrunks.set(true);

      var decision =
          flakyMemory.supersede(
              SELF,
              JORDAN,
              "spouse",
              null,
              claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 3));

      assertThat(decision).isNotInstanceOf(AdmissionDecision.Refused.class);
      assertThat(trunksOf(flakyMemory)).isEqualTo(before);
      assertThat(flakyMemory.trunkDerivationFailures()).isEqualTo(1);

      assertThat(
              flakyMemory.invalidate(
                  SELF,
                  JORDAN,
                  "birth",
                  com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED))
          .isTrue();
      assertThat(trunksOf(flakyMemory))
          .as("a removal still retires the trunk that narrates the removed claim")
          .isEmpty();
      assertThat(flakyMemory.trunkDerivationFailures()).isEqualTo(2);
    }
  }

  private static List<String> trunksOf(Memory memory) {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
        .filter(SupersessionReachesDerivedTest::current)
        .map(MemoryRecord::id)
        .toList();
  }

  /**
   * Review of #645: re-derivations run after their writes, outside the store's lock. Two
   * supersessions of claims one trunk cites must not each retire and rewrite it: the first
   * re-derivation is held inside the embedder until the second write has committed and had time to
   * re-derive, and afterwards exactly one trunk is current for the anchor, narrating both new
   * values.
   */
  @Test
  void twoConcurrentSupersessionsOfOneTrunksClaimsLeaveOneCurrentTrunk() throws Exception {
    var holdFirstTrunk = new java.util.concurrent.atomic.AtomicBoolean();
    var held = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    Embedder blocking =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            if (text.contains("[current]") && holdFirstTrunk.compareAndSet(true, false)) {
              held.countDown();
              try {
                release.await();
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
            }
            return EMBEDDER.embed(text);
          }

          @Override
          public int dimension() {
            return EMBEDDER.dimension();
          }
        };
    try (var racing = Memory.builder().embedder(blocking).build()) {
      racing.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      racing.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      racing.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      assertThat(trunksOf(racing)).hasSize(1);
      holdFirstTrunk.set(true);

      var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
      try {
        var first =
            pool.submit(
                () ->
                    racing.supersede(
                        SELF,
                        JORDAN,
                        "spouse",
                        null,
                        claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 3)));
        assertThat(held.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var second =
            pool.submit(
                () ->
                    racing.supersede(
                        SELF,
                        JORDAN,
                        "birth",
                        null,
                        claim("birth-2", "igor-of-kiev", "birth-place", "Kiev", 4)));
        // The second write commits; its re-derivation gets this long to run beside the first.
        for (var i = 0;
            i < 300
                && racing.engine().get(JORDAN, "birth").orElseThrow().validity().isOpenValidity();
            i++) {
          Thread.sleep(10);
        }
        Thread.sleep(300);
        release.countDown();
        first.get(30, java.util.concurrent.TimeUnit.SECONDS);
        second.get(30, java.util.concurrent.TimeUnit.SECONDS);
      } finally {
        release.countDown();
        pool.shutdownNow();
      }

      var current =
          racing.engine().records(JORDAN).stream()
              .filter(record -> ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
              .filter(SupersessionReachesDerivedTest::current)
              .toList();
      assertThat(current).as("one current trunk for the anchor").hasSize(1);
      assertThat(current.getFirst().content())
          .contains("Nadia of Kiev [current]")
          .contains("Kiev [current]")
          .doesNotContain("Olga of Kiev [current]", "Novgorod [current]");
    }
  }

  /** The superseded value is history, the new one current, the birth place still covered. */
  private static void assertNarratesTheCorrection(Memory memory) {
    var trunks =
        memory.engine().records(JORDAN).stream()
            .filter(record -> ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
            .filter(SupersessionReachesDerivedTest::current)
            .map(MemoryRecord::content)
            .toList();
    assertThat(trunks)
        .noneMatch(text -> text.contains("Olga of Kiev [current]"))
        .anyMatch(text -> text.contains("Nadia of Kiev [current]"))
        .anyMatch(text -> text.contains("birth-place: Novgorod [current]"));
  }

  @Test
  void aPromotedCorrectionLeavesNoTrunkNarratingTheOldValueAsCurrent() {
    family();
    var session = JORDAN.withSession("s1");
    memory.append(
        SELF,
        session,
        com.integrallis.memory.api.model.MemoryMessage.user("Igor married Nadia.", LATER));
    var staged = claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 3);
    memory
        .sessions()
        .stage(
            session,
            MemoryRecord.create(
                staged.id(),
                session,
                staged.typeId(),
                staged.content(),
                staged.metadata(),
                T0.plusSeconds(3)),
            LATER,
            java.util.Map.of());

    memory.promote(SELF, session);

    assertThat(memory.engine().get(JORDAN, "spouse").orElseThrow().validity().isOpenValidity())
        .isFalse();
    assertNarratesTheCorrection(memory);
  }

  /** A dreaming stage that proposes superseding the spouse claim with Nadia. */
  private static com.integrallis.memory.core.dreaming.DreamStage correctingStage() {
    return new com.integrallis.memory.core.dreaming.DreamStage() {
      @Override
      public String name() {
        return "correcting-fixture";
      }

      @Override
      public List<com.integrallis.memory.core.dreaming.Change> propose(
          com.integrallis.memory.core.dreaming.Generation g,
          List<com.integrallis.memory.core.dreaming.Transcript> transcripts) {
        return List.of(
            com.integrallis.memory.core.dreaming.Change.supersede(
                "spouse",
                claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 3),
                com.integrallis.memory.core.dreaming.Deliberation.of(
                    "correcting-fixture",
                    List.of(
                        new com.integrallis.memory.core.dreaming.Citation.RecordInput(
                            "spouse", g.record("spouse").orElseThrow().contentHash())),
                    "fixture")));
      }
    };
  }

  private static Memory dreaming() {
    var clock = Clock.fixed(LATER, ZoneOffset.UTC);
    var dreaming =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .dream(
                com.integrallis.memory.core.dreaming.Dream.staged(
                    clock, List.of(correctingStage())))
            .build();
    dreaming.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
    dreaming.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
    dreaming.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
    return dreaming;
  }

  @Test
  void anAcceptedProposalThatSupersedesAClaimLeavesNoTrunkNarratingItAsCurrent() {
    try (var dreaming = dreaming()) {
      var proposal = dreaming.dream(SELF, JORDAN);

      dreaming.acceptProposal(SELF, JORDAN, proposal.id());

      assertNarratesTheCorrection(dreaming);
    }
  }

  @Test
  void aProposalResolvedThroughTheQueueLeavesNoTrunkNarratingTheOldValueAsCurrent() {
    try (var dreaming = dreaming()) {
      dreaming.dream(SELF, JORDAN);
      var item =
          dreaming
              .reviewItems(SELF, JORDAN, com.integrallis.memory.api.review.ReviewItem.Status.OPEN)
              .stream()
              .filter(i -> i.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.PROPOSAL)
              .findFirst()
              .orElseThrow();

      dreaming.resolve(
          SELF,
          JORDAN,
          item.id(),
          com.integrallis.memory.api.review.ReviewResolution.Action.ACCEPT_CANDIDATE,
          WriteAuthority.HUMAN,
          com.integrallis.memory.api.provenance.Trust.REPORTED,
          "reviewed");

      assertNarratesTheCorrection(dreaming);
    }
  }

  /**
   * Review of #645: the version a closed claim was superseded into is added only within the claim
   * limit of the rebuild that wrote the trunk, so a re-derivation never grows a trunk past what a
   * rebuild would write.
   */
  @Test
  void aReDerivedTrunkStaysWithinTheRebuildsClaimLimit() {
    memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
    memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
    memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 2, LATER);
    assertThat(currentTrunks()).hasSize(1);
    assertThat(Derivation.sourceIdsOf(currentTrunks().getFirst())).hasSize(2);

    memory.supersede(
        SELF,
        JORDAN,
        "spouse",
        null,
        claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 3));

    for (var trunk : currentTrunks()) {
      assertThat(Derivation.sourceIdsOf(trunk)).as(trunk.content()).hasSizeLessThanOrEqualTo(2);
      assertThat(trunk.content()).doesNotContain("Olga of Kiev [current]");
    }
  }

  /**
   * Review of #645: a rebuild ({@code POST /trunks}) takes the same segment lock as every
   * re-derivation. The rebuild is held inside the embedder, after it retired the old trunk and read
   * the claims, while a supersession commits; afterwards one trunk is current for the anchor and it
   * does not narrate the superseded value as current.
   */
  @Test
  void aRebuildBesideASupersessionLeavesOneCurrentTrunkNarratingTheNewValue() throws Exception {
    var holdFirstTrunk = new java.util.concurrent.atomic.AtomicBoolean();
    var held = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    Embedder blocking =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            if (text.contains("[current]") && holdFirstTrunk.compareAndSet(true, false)) {
              held.countDown();
              try {
                release.await();
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
            }
            return EMBEDDER.embed(text);
          }

          @Override
          public int dimension() {
            return EMBEDDER.dimension();
          }
        };
    try (var racing = Memory.builder().embedder(blocking).build()) {
      racing.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      racing.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      racing.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      // A claim the first build did not see, so the held rebuild has a changed trunk to write and
      // embed: a rebuild keeps an unchanged trunk without embedding it (#840).
      racing.remember(SELF, claim("death", "igor-of-kiev", "death-place", "Kyiv", 2));
      holdFirstTrunk.set(true);

      var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
      try {
        var rebuild =
            pool.submit(
                () -> racing.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER));
        assertThat(held.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var supersede =
            pool.submit(
                () ->
                    racing.supersede(
                        SELF,
                        JORDAN,
                        "spouse",
                        null,
                        claim("spouse-2", "igor-of-kiev", "spouse", "Nadia of Kiev", 3)));
        for (var i = 0;
            i < 300
                && racing.engine().get(JORDAN, "spouse").orElseThrow().validity().isOpenValidity();
            i++) {
          Thread.sleep(10);
        }
        // The supersession's re-derivation gets this long to run beside the held rebuild.
        Thread.sleep(300);
        release.countDown();
        rebuild.get(30, java.util.concurrent.TimeUnit.SECONDS);
        supersede.get(30, java.util.concurrent.TimeUnit.SECONDS);
      } finally {
        release.countDown();
        pool.shutdownNow();
      }

      var current =
          racing.engine().records(JORDAN).stream()
              .filter(record -> ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
              .filter(SupersessionReachesDerivedTest::current)
              .toList();
      assertThat(current).as("one current trunk for the anchor").hasSize(1);
      assertThat(current.getFirst().content())
          .contains("Nadia of Kiev [current]")
          .doesNotContain("Olga of Kiev [current]");
    }
  }

  /**
   * Review of #645: a multi-step write that throws part way has committed its earlier steps, and
   * the trunks citing what those closed are still re-derived. Two claim files are edited; the
   * embedder refuses the second edit's text, so the sync throws after the first edit superseded its
   * claim, and the trunk then cites the first claim's new version.
   */
  @Test
  void aWriteThatFailsPartWayStillReDerivesTheTrunksOfWhatItCommitted() throws IOException {
    Embedder refusingKiev =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            if (text.contains("in Kiev")) {
              throw new IllegalStateException("embedder down");
            }
            return EMBEDDER.embed(text);
          }

          @Override
          public int dimension() {
            return EMBEDDER.dimension();
          }
        };
    try (var partial =
        Memory.builder().embedder(refusingKiev).clock(Clock.fixed(LATER, ZoneOffset.UTC)).build()) {
      partial.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      partial.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      partial.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      var projection = dir.resolve(".memory");
      partial.syncProjection(SELF, JORDAN, projection);
      var birth = projection.resolve("birth.md");
      Files.writeString(
          birth, Files.readString(birth).replace("Novgorod.", "Novgorod, the old city."));
      var spouse = projection.resolve("spouse.md");
      Files.writeString(
          spouse, Files.readString(spouse).replace("Olga of Kiev.", "Olga of Kiev, in Kiev."));

      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> partial.syncProjection(SELF, JORDAN, projection))
          .hasMessageContaining("embedder down");

      var closedBirth = partial.engine().get(JORDAN, "birth").orElseThrow();
      assertThat(closedBirth.validity().isOpenValidity()).as("the first edit committed").isFalse();
      var successor =
          closedBirth.metadata().get(com.integrallis.memory.core.MemoryStore.SUPERSEDED_BY_KEY);
      var cited = new HashSet<String>();
      partial.engine().records(JORDAN).stream()
          .filter(record -> ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
          .filter(SupersessionReachesDerivedTest::current)
          .forEach(trunk -> cited.addAll(Derivation.sourceIdsOf(trunk)));
      assertThat(cited).contains(successor, "spouse");
    }
  }

  @Test
  void anOkfImportReachesTheHostConsolidationGovernor() throws IOException {
    var consolidation = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 2);
    tier.set(consolidation);

    var report = memory.importOkf(SELF, JORDAN, okfBundle("initial", "The release is on Friday."));
    consolidation.flush(LATER);

    assertThat(report.items().getFirst().outcome())
        .isEqualTo(com.integrallis.memory.core.okf.OkfImport.Outcome.ADMITTED);
    assertThat(currentSummaries()).anyMatch(text -> text.contains("The release is on Friday."));
  }

  @Test
  void aReimportRetiresTheReadingAlreadyCondensedByTheHostTier() throws IOException {
    var first = memory.importOkf(SELF, JORDAN, okfBundle("first", "The release is on Friday."));
    // A restarted host reconstructs pending sources from the persisted imported reading.
    var consolidation = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 2);
    tier.set(consolidation);
    consolidation.flush(LATER);
    assertThat(currentSummaries()).anyMatch(text -> text.contains("The release is on Friday."));

    var second =
        memory.importOkf(SELF, JORDAN, okfBundle("changed", "The release moved to Monday."));
    consolidation.flush(LATER);

    assertThat(second.items().getFirst().outcome())
        .isEqualTo(com.integrallis.memory.core.okf.OkfImport.Outcome.SUPERSEDED);
    assertThat(
            memory
                .get(SELF, JORDAN, first.items().getFirst().recordId())
                .orElseThrow()
                .validity()
                .isOpenValidity())
        .isFalse();
    assertThat(currentSummaries())
        .noneMatch(text -> text.contains("The release is on Friday."))
        .anyMatch(text -> text.contains("The release moved to Monday."));
  }

  private Path okfBundle(String name, String body) throws IOException {
    var bundle = Files.createDirectories(dir.resolve(name));
    Files.writeString(
        bundle.resolve("release.md"), "---\ntype: Note\ntitle: Release\n---\n\n" + body + "\n");
    return bundle;
  }

  /**
   * #656 item 1, checked rather than assumed: an OKF concept carries a subject ({@code okf:<id>})
   * and a predicate but no object ({@code OkfImport}), and a trunk compacts only claims with all
   * three ({@code ClaimTrunk.compact}). So no trunk cites an imported reading, and a re-import's
   * supersession has no trunk to re-derive. Import now notifies the governor and participates in
   * {@code Memory.superseding} for its consolidation follow-ups too. If imported concepts ever gain
   * an object, this assertion must be revisited with a trunk re-derivation regression.
   */
  @Test
  void noTrunkCitesAnImportedConceptSoAReImportHasNoTrunkToReDerive() throws IOException {
    var first = memory.importOkf(SELF, JORDAN, okfBundle("v1", "The release is on Friday."));
    var earlier = first.items().getFirst().recordId();
    memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
    memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
    assertThat(cited()).as("the rebuild wrote trunks").contains("spouse").doesNotContain(earlier);

    var second = memory.importOkf(SELF, JORDAN, okfBundle("v2", "The release moved to Monday."));

    assertThat(second.items().getFirst().outcome())
        .isEqualTo(com.integrallis.memory.core.okf.OkfImport.Outcome.SUPERSEDED);
    memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER.plusSeconds(1));
    assertThat(cited())
        .doesNotContain(earlier, second.items().getFirst().recordId())
        .contains("spouse");
  }
}
