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
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.EngineProvenance;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.core.consolidation.Consolidation;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #562: a retraction a caller writes through {@link Memory#invalidate(Principal, MemoryScope,
 * String, InvalidationReason, String)} may cite any record id as its provenance. Only a claim a
 * compaction fold wrote (reason {@code SUPERSEDED}, caused by a version of the summary) says a
 * memory was folded into a summary; a caller's retraction citing a summary or a tier section is a
 * retraction. It never makes the section pass for a compaction summary, never shields what was
 * derived from the retracted memories from the cascade, and is never dropped when a fold is undone:
 * a retracted memory does not come back. A genuine compaction fold is still undone when a folded
 * turn is forgotten.
 */
class FoldClaimFacadeTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s1");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal TIER = Principal.agent("consolidation", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Set<String> TIER_TYPES =
      Set.of(Consolidation.SECTION_TYPE, Consolidation.ARC_TYPE, Consolidation.GLOBAL_TYPE);

  /** Bag of words, so a query shares a direction with every text that contains its words. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[256];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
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

  private static final Summarizer JOINING = (texts, instruction) -> String.join(" | ", texts);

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

  private final SetClock clock = new SetClock();
  private final Memory memory = Memory.builder().embedder(EMBEDDER).clock(clock).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void advance() {
    clock.now = clock.now.plusSeconds(60);
  }

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private List<MemoryRecord> current() {
    return memory.engine().records(JORDAN).stream().filter(FoldClaimFacadeTest::isCurrent).toList();
  }

  private MemoryRecord record(String id) {
    return memory.engine().get(JORDAN, id).orElseThrow();
  }

  /** Promotes one episode per text, in order; returns the first turn's id. */
  private String promote(String... texts) {
    for (int i = 0; i < texts.length; i++) {
      memory.append(SELF, SESSION, MemoryMessage.user(texts[i], T0.plusSeconds(i)));
    }
    memory.extract(SELF, SESSION, new TurnExtractor());
    memory.promote(SELF, SESSION);
    return memory.session(SELF, SESSION).orElseThrow().messages().get(0).turnId();
  }

  private List<MemoryRecord> currentEpisodes() {
    return current().stream().filter(r -> r.typeId().equals("episodic")).toList();
  }

  /** No current record restates one of {@code retracted}, as itself or as a reinstated version. */
  private void assertNoneCameBack(List<String> retracted, WorkingMemorySessionsResult result) {
    assertThat(result.reinstated()).as("nothing a caller retracted is reinstated").isEmpty();
    for (var id : retracted) {
      assertThat(isCurrent(record(id))).as("retracted %s stays retracted", id).isFalse();
    }
    assertThat(current())
        .as("no current version un-folds a retracted memory")
        .noneMatch(r -> retracted.contains(r.metadata().get(EngineProvenance.UNFOLDED_FROM)));
  }

  /** The parts of the forget result these tests read. */
  private record WorkingMemorySessionsResult(List<String> reinstated, List<String> unfolded) {}

  private WorkingMemorySessionsResult forget(String turnId) {
    var result = memory.forgetTurn(SELF, SESSION, turnId);
    return new WorkingMemorySessionsResult(result.reinstated(), result.unfolded());
  }

  /**
   * Condenses {@code episodes} into one section by a tier registered on the facade, and lets the
   * tier go: the facade holds tiers weakly, so once it is collected nothing hands it the segment's
   * retirements. Returns the section's id; {@code tierRef} receives a weak reference to the tier.
   */
  private String condenseInATierThenDropIt(
      List<MemoryRecord> episodes, List<java.lang.ref.WeakReference<Consolidation>> tierRef) {
    Consolidation tier = memory.consolidation(TIER, JORDAN, JOINING, 2, 2);
    for (var episode : episodes) {
      tier.onSourceStored(episode.id(), clock.now);
    }
    tier.flush(clock.now);
    tierRef.add(new java.lang.ref.WeakReference<>(tier));
    return current().stream()
        .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
        .findFirst()
        .orElseThrow()
        .id();
  }

  /** Collects until {@code ref} is cleared, so the scenario never depends on a live tier. */
  private static void collect(java.lang.ref.WeakReference<?> ref) {
    for (int i = 0; i < 100 && ref.get() != null; i++) {
      System.gc();
      Thread.onSpinWait();
    }
    assertThat(ref.get()).as("the dropped tier was collected").isNull();
  }

  /**
   * The issue's repro, up to the retractions: a tier condenses both episodes into a section, which
   * carries the CONSOLIDATION authority; the tier is then gone (the facade holds tiers weakly). The
   * caller retracts both episodes citing the section. Returns the episodes and the section's id.
   */
  private record Retracted(String lisbonTurn, List<String> episodes, String sectionId) {}

  private Retracted retractBothCitingADroppedTiersSection(DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    var lisbonTurn = promote("I moved to Lisbon.", "I bought a red bike.");
    advance();
    var episodes = currentEpisodes();
    assertThat(episodes).hasSize(2);
    var dropped = new java.util.ArrayList<java.lang.ref.WeakReference<Consolidation>>();
    var sectionId = condenseInATierThenDropIt(episodes, dropped);
    collect(dropped.getFirst());
    assertThat(record(sectionId).metadata()).containsEntry("authority", "CONSOLIDATION");
    advance();
    for (var episode : episodes) {
      assertThat(
              memory.invalidate(
                  SELF, JORDAN, episode.id(), InvalidationReason.RETRACTED, sectionId))
          .isTrue();
    }
    advance();
    return new Retracted(lisbonTurn, episodes.stream().map(MemoryRecord::id).toList(), sectionId);
  }

  /** The cascade reaches the section: a caller's retraction citing it is not a fold into it. */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aSectionWhoseSourcesACallerRetractedCitingItIsRetiredOrFlagged(DerivedSourcePolicy policy) {
    var retracted = retractBothCitingADroppedTiersSection(policy);

    var section = record(retracted.sectionId());
    if (policy == DerivedSourcePolicy.RETIRE_EXCLUSIVE) {
      assertThat(isCurrent(section))
          .as("a section whose every source a caller retracted is retired")
          .isFalse();
    } else {
      assertThat(section.metadata())
          .as("a section whose source a caller retracted is flagged")
          .containsKey(Derivation.STALE_SOURCE_KEY);
    }
  }

  /** Forgetting the Lisbon turn does not take the section for a compaction summary to un-fold. */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aMemoryRetractedCitingATierSectionNeverComesBack(DerivedSourcePolicy policy) {
    var retracted = retractBothCitingADroppedTiersSection(policy);

    var result = forget(retracted.lisbonTurn());

    assertNoneCameBack(retracted.episodes(), result);
    assertThat(result.unfolded())
        .as("a section nothing was folded into is not un-folded")
        .doesNotContain(retracted.sectionId());
    assertThat(current())
        .as("no current episode restates the retracted bike")
        .filteredOn(r -> !TIER_TYPES.contains(r.typeId()))
        .filteredOn(r -> !r.metadata().containsKey(Derivation.DERIVED_FROM_KEY))
        .extracting(MemoryRecord::content)
        .noneMatch(c -> c.contains("red bike"));
  }

  /**
   * Review of #564: {@code Memory.secured()} is public, so a library caller can hand {@code
   * SecuredMemoryStore.invalidate} a claim it built: SUPERSEDED, caused by the section's content
   * hash and naming the section, the exact shape of a fold. The secured store refuses a claim
   * stating a cause hash, which only the engine writes; nothing is retired, and forgetting the
   * Lisbon turn brings back nothing.
   */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aFoldClaimACallerBuiltIsRefusedByTheSecuredStore(DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    var lisbonTurn = promote("I moved to Lisbon.", "I bought a red bike.");
    advance();
    var episodes = currentEpisodes();
    var dropped = new java.util.ArrayList<java.lang.ref.WeakReference<Consolidation>>();
    var sectionId = condenseInATierThenDropIt(episodes, dropped);
    collect(dropped.getFirst());
    var section = record(sectionId);
    advance();
    for (var episode : episodes) {
      var built =
          com.integrallis.memory.api.temporal.InvalidationClaim.causedBy(
                  clock.now,
                  InvalidationReason.SUPERSEDED,
                  section.contentHash(),
                  SELF.id(),
                  clock.now)
              .withProvenance(sectionId);
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> memory.secured().invalidate(SELF, JORDAN, episode.id(), built))
          .as("a caller may not state a cause hash")
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(isCurrent(record(episode.id()))).as("nothing was retired").isTrue();
    }
    advance();

    var result = forget(lisbonTurn);

    assertThat(result.reinstated()).isEmpty();
    assertThat(result.unfolded()).doesNotContain(sectionId);
    assertThat(current())
        .filteredOn(r -> r.metadata().containsKey(EngineProvenance.UNFOLDED_FROM))
        .isEmpty();
  }

  /**
   * Review of #564: a claim handed to the secured store names its writer; a caller may not write
   * one in another writer's name (a fold's, the cascade's, another principal's). The facade's own
   * paths all name the principal.
   */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aClaimInAnotherWritersNameIsRefusedByTheSecuredStore(DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    promote("I moved to Lisbon.");
    var episode = currentEpisodes().getFirst();
    advance();
    for (var writer : List.of("maintenance", "derivation", "someone-else")) {
      var built =
          com.integrallis.memory.api.temporal.InvalidationClaim.of(
              clock.now, InvalidationReason.RETRACTED, writer, clock.now);
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> memory.secured().invalidate(SELF, JORDAN, episode.id(), built))
          .as("a claim written as %s", writer)
          .isInstanceOf(
              com.integrallis.memory.security.SecuredMemoryStore.AccessDeniedException.class);
    }
    assertThat(isCurrent(record(episode.id()))).isTrue();
    // The principal's own claim is accepted.
    assertThat(
            memory
                .secured()
                .invalidate(
                    SELF,
                    JORDAN,
                    episode.id(),
                    com.integrallis.memory.api.temporal.InvalidationClaim.of(
                        clock.now, InvalidationReason.RETRACTED, SELF.id(), clock.now)))
        .isTrue();
  }

  /**
   * Compaction genuinely folded both episodes into a summary; the caller then also retracts the
   * bike episode citing that summary. Forgetting the Lisbon turn un-folds the summary, but the bike
   * was retracted by the caller as well as folded: it stays retracted.
   */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aFoldedMemoryTheCallerAlsoRetractedStaysRetractedWhenTheFoldIsUndone(
      DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    var lisbonTurn = promote("I moved to Lisbon.", "I bought a red bike.");
    var bike =
        currentEpisodes().stream()
            .filter(r -> r.content().contains("bike"))
            .findFirst()
            .orElseThrow();
    advance();
    assertThat(
            memory
                .consolidate(SELF, JORDAN, "episodic", Duration.ZERO, 2, JOINING)
                .summariesWritten())
        .isEqualTo(1);
    var summary =
        current().stream()
            .filter(r -> r.metadata().containsKey(Derivation.DERIVED_FROM_KEY))
            .findFirst()
            .orElseThrow();
    advance();
    memory.invalidate(SELF, JORDAN, bike.id(), InvalidationReason.RETRACTED, summary.id());
    advance();

    var result = forget(lisbonTurn);

    assertNoneCameBack(List.of(bike.id()), result);
    assertThat(current()).extracting(MemoryRecord::content).noneMatch(c -> c.contains("bike"));
  }

  /** The control: the same fold with no retraction is undone, and the bike comes back. */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aGenuineFoldIsStillUndoneWhenAFoldedTurnIsForgotten(DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    var lisbonTurn = promote("I moved to Lisbon.", "I bought a red bike.");
    var bike =
        currentEpisodes().stream()
            .filter(r -> r.content().contains("bike"))
            .findFirst()
            .orElseThrow();
    advance();
    memory.consolidate(SELF, JORDAN, "episodic", Duration.ZERO, 2, JOINING);
    var summary =
        current().stream()
            .filter(r -> r.metadata().containsKey(Derivation.DERIVED_FROM_KEY))
            .findFirst()
            .orElseThrow();
    advance();

    var result = forget(lisbonTurn);

    assertThat(result.unfolded()).contains(summary.id(), bike.id());
    assertThat(result.reinstated()).hasSize(1);
    assertThat(record(result.reinstated().getFirst()).metadata())
        .containsEntry(EngineProvenance.UNFOLDED_FROM, bike.id());
    assertThat(isCurrent(record(summary.id()))).isFalse();
    assertThat(current())
        .extracting(MemoryRecord::content)
        .anyMatch(c -> c.contains("red bike") && !c.contains("Lisbon"))
        .noneMatch(c -> c.contains("Lisbon"));
  }

  /**
   * {@code Consolidation.heldWhatItReinstates} follows only fold claims. Compaction folds the
   * Lisbon and bike episodes into a summary, then folds that summary and a chess episode into a
   * second one. A caller adds a claim to the (already folded) first summary citing a memory the
   * tier condensed. Forgetting the Lisbon turn un-folds both summaries and reinstates the bike and
   * the chess episodes, which the tier never held: the tier is offered neither.
   */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aTierIsNotOfferedWhatACallersClaimLinksToSomethingItHeld(DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    Consolidation tier = memory.consolidation(TIER, JORDAN, JOINING, 2, 2);
    var lisbonTurn = promote("I moved to Lisbon.", "I bought a red bike.");
    advance();
    memory.remember(
        SELF,
        MemoryRecord.create(
            "parking",
            JORDAN,
            "semantic",
            "Jordan parks on level 3.",
            Map.of("authority", "HUMAN"),
            clock.now));
    memory.remember(
        SELF,
        MemoryRecord.create(
            "badge",
            JORDAN,
            "semantic",
            "Jordan's badge number is 4417.",
            Map.of("authority", "HUMAN"),
            clock.now));
    tier.onSourceStored("parking", clock.now);
    tier.onSourceStored("badge", clock.now);
    tier.flush(clock.now);
    advance();
    assertThat(
            memory
                .consolidate(SELF, JORDAN, "episodic", Duration.ZERO, 2, JOINING)
                .summariesWritten())
        .isEqualTo(1);
    var first =
        current().stream()
            .filter(r -> r.metadata().containsKey(Derivation.DERIVED_FROM_KEY))
            .filter(r -> !TIER_TYPES.contains(r.typeId()))
            .findFirst()
            .orElseThrow();
    advance();
    memory.remember(
        SELF,
        MemoryRecord.create(
            "chess",
            JORDAN,
            "episodic",
            "Jordan plays chess on Fridays.",
            Map.of("authority", "HUMAN"),
            clock.now));
    advance();
    assertThat(
            memory
                .consolidate(SELF, JORDAN, "episodic", Duration.ZERO, 2, JOINING)
                .summariesWritten())
        .isEqualTo(1);
    assertThat(isCurrent(record(first.id()))).as("the first summary was folded").isFalse();
    advance();
    // A non-cascading claim on the folded summary, citing what the tier condensed.
    memory.invalidate(SELF, JORDAN, first.id(), InvalidationReason.EXPIRED, "parking");
    assertThat(record(first.id()).validity().invalidations())
        .anyMatch(c -> c.provenanceRef().equals(java.util.Optional.of("parking")));
    advance();

    var result = forget(lisbonTurn);
    tier.flush(clock.now);

    assertThat(result.reinstated()).as("the bike and the chess episodes come back").hasSize(2);
    assertThat(current())
        .filteredOn(r -> TIER_TYPES.contains(r.typeId()))
        .extracting(MemoryRecord::content)
        .as("the tier condensed nothing it never held")
        .noneMatch(c -> c.contains("bike") || c.contains("chess"))
        .anyMatch(c -> c.contains("level 3"));
  }
}
