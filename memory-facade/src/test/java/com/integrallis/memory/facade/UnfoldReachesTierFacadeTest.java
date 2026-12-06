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
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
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
 * #553: a consolidation tier condensed the promoted episodes directly, before compaction folded
 * them into a summary. Forgetting one turn un-folds the summary; the facade must also hand the tier
 * the folded episodes (retired) and their reinstated versions (stored), so no current section, arc
 * or global, nothing recall serves and no current projection file carries the forgotten turn's
 * text, while the other two turns stay condensed in a current section.
 */
class UnfoldReachesTierFacadeTest {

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
  private final Consolidation tier = memory.consolidation(TIER, JORDAN, JOINING, 2, 2);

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
    return memory.engine().records(JORDAN).stream()
        .filter(UnfoldReachesTierFacadeTest::isCurrent)
        .toList();
  }

  private List<String> currentTierText() {
    return current().stream()
        .filter(r -> TIER_TYPES.contains(r.typeId()))
        .map(MemoryRecord::content)
        .toList();
  }

  /** The projection's current files: everything but history, the closed index and the log. */
  private List<String> projectedCurrent() {
    return memory.projection(SELF, JORDAN).entrySet().stream()
        .filter(e -> !e.getKey().startsWith("history/"))
        .filter(e -> !e.getKey().equals("CLOSED.md") && !e.getKey().equals("log.md"))
        .map(Map.Entry::getValue)
        .toList();
  }

  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aTierThatCondensedTheEpisodesDirectlyDropsTheForgottenTurn(DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    memory.append(SELF, SESSION, MemoryMessage.user("I moved to Lisbon.", T0));
    memory.append(SELF, SESSION, MemoryMessage.user("I bought a red bike.", T0.plusSeconds(1)));
    memory.append(SELF, SESSION, MemoryMessage.user("I play chess on Fridays.", T0.plusSeconds(2)));
    memory.extract(SELF, SESSION, new TurnExtractor());
    memory.promote(SELF, SESSION);
    var lisbonTurn = memory.session(SELF, SESSION).orElseThrow().messages().get(0).turnId();
    advance();
    for (var record : current()) {
      tier.onSourceStored(record.id(), clock.now);
    }
    tier.flush(clock.now);
    assertThat(currentTierText()).anyMatch(c -> c.contains("Lisbon"));
    advance();
    assertThat(
            memory
                .consolidate(SELF, JORDAN, "episodic", Duration.ZERO, 2, JOINING)
                .summariesWritten())
        .isEqualTo(1);
    advance();

    var result = memory.forgetTurn(SELF, SESSION, lisbonTurn);
    tier.flush(clock.now);

    assertThat(result.reinstated()).hasSize(2);
    assertThat(currentTierText())
        .as("no current section, arc or global carries the forgotten turn")
        .noneMatch(c -> c.contains("Lisbon"));
    assertThat(current()).extracting(MemoryRecord::content).noneMatch(c -> c.contains("Lisbon"));
    assertThat(memory.recall(SELF, JORDAN, "Where did Jordan move? Lisbon", 20))
        .extracting(MemoryRecord::content)
        .noneMatch(c -> c.contains("Lisbon"));
    assertThat(projectedCurrent()).noneMatch(c -> c.contains("Lisbon"));
    // The rest of what the tier condensed stays condensed in a current section.
    assertThat(current())
        .filteredOn(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
        .extracting(MemoryRecord::content)
        .anyMatch(c -> c.contains("red bike") && c.contains("chess"));
  }

  /**
   * Review of #558: the tier condensed only the forgotten turn's episode and an unrelated memory.
   * The un-fold reinstates the other two episodes, which the tier never held, so it is not handed
   * them: it drops the forgotten turn and keeps the unrelated memory, and condenses nothing new.
   */
  @org.junit.jupiter.api.Test
  void aTierIsOfferedOnlyTheReinstatedVersionsOfWhatItHeld() {
    memory.engine().derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    memory.append(SELF, SESSION, MemoryMessage.user("I moved to Lisbon.", T0));
    memory.append(SELF, SESSION, MemoryMessage.user("I bought a red bike.", T0.plusSeconds(1)));
    memory.append(SELF, SESSION, MemoryMessage.user("I play chess on Fridays.", T0.plusSeconds(2)));
    memory.extract(SELF, SESSION, new TurnExtractor());
    memory.promote(SELF, SESSION);
    var lisbonTurn = memory.session(SELF, SESSION).orElseThrow().messages().get(0).turnId();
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
    for (var record : current()) {
      if (record.content().contains("Lisbon") || record.id().equals("parking")) {
        tier.onSourceStored(record.id(), clock.now);
      }
    }
    tier.flush(clock.now);
    advance();
    memory.consolidate(SELF, JORDAN, "episodic", Duration.ZERO, 2, JOINING);
    advance();

    var result = memory.forgetTurn(SELF, SESSION, lisbonTurn);
    tier.flush(clock.now);

    assertThat(result.reinstated()).hasSize(2);
    assertThat(currentTierText())
        .noneMatch(c -> c.contains("Lisbon"))
        .noneMatch(c -> c.contains("red bike") || c.contains("chess"))
        .anyMatch(c -> c.contains("level 3"));
  }
}
