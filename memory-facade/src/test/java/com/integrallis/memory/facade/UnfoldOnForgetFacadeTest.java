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
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.Compaction;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.core.consolidation.Consolidation;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #530 through the facade, the way an application reaches it: three session turns are promoted,
 * compaction folds them into one summary, and a consolidation tier condenses that summary into a
 * section. Forgetting the first turn under {@code flag} or {@code retire-exclusive} un-folds the
 * summary and hands what it retired to the tier, so no recall, get or projection serves the turn's
 * text as current any more, and the other two turns stay recallable. Under {@code off} nothing
 * changes.
 */
class UnfoldOnForgetFacadeTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s1");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal TIER = Principal.agent("consolidation", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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

  private final SetClock clock = new SetClock();
  private final Memory memory = Memory.builder().embedder(EMBEDDER).clock(clock).build();
  private final Consolidation tier = memory.consolidation(TIER, JORDAN, JOINING, 2, 2);
  private String lisbonTurn;

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void advance() {
    clock.now = clock.now.plusSeconds(60);
  }

  /**
   * Three turns promoted, folded into one compaction summary, which a tier section condenses with
   * an unrelated memory.
   */
  private void foldedAndCondensed(DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    memory.append(SELF, SESSION, MemoryMessage.user("I moved to Lisbon.", T0));
    memory.append(SELF, SESSION, MemoryMessage.user("I bought a red bike.", T0.plusSeconds(1)));
    memory.append(SELF, SESSION, MemoryMessage.user("I play chess on Fridays.", T0.plusSeconds(2)));
    memory.extract(SELF, SESSION, new TurnExtractor());
    memory.promote(SELF, SESSION);
    lisbonTurn = memory.session(SELF, SESSION).orElseThrow().messages().get(0).turnId();
    advance();
    var stats = memory.consolidate(SELF, JORDAN, "episodic", Duration.ZERO, 2, JOINING);
    assertThat(stats.summariesWritten()).isEqualTo(1);
    var summary =
        current().stream()
            .filter(r -> r.metadata().containsKey(Compaction.SUMMARY_KEY))
            .findFirst()
            .orElseThrow();
    memory.remember(
        SELF,
        MemoryRecord.create(
            "parking",
            JORDAN,
            "semantic",
            "Jordan parks on level 3.",
            Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
            clock.now));
    tier.onSourceStored(summary.id(), clock.now);
    tier.onSourceStored("parking", clock.now);
    tier.flush(clock.now);
    assertThat(current())
        .filteredOn(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
        .extracting(MemoryRecord::content)
        .anyMatch(c -> c.contains("Lisbon"));
    advance();
  }

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private List<MemoryRecord> current() {
    return memory.engine().records(JORDAN).stream()
        .filter(UnfoldOnForgetFacadeTest::isCurrent)
        .toList();
  }

  private List<String> recalled(String query) {
    return memory.recall(SELF, JORDAN, query, 20).stream().map(MemoryRecord::content).toList();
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
  void noReadServesAForgottenFoldedTurnAndTheRestStaysRecallable(DerivedSourcePolicy policy) {
    foldedAndCondensed(policy);

    var result = memory.forgetTurn(SELF, SESSION, lisbonTurn);
    tier.flush(clock.now);

    assertThat(result.found()).isTrue();
    assertThat(current())
        .as("no current record, compaction summary or tier section, carries the turn")
        .extracting(MemoryRecord::content)
        .noneMatch(c -> c.contains("Lisbon"));
    assertThat(recalled("Where did Jordan move? Lisbon")).noneMatch(c -> c.contains("Lisbon"));
    assertThat(projectedCurrent()).noneMatch(c -> c.contains("Lisbon"));
    for (var id : result.retired()) {
      var read = memory.get(SELF, JORDAN, id).orElseThrow();
      assertThat(isCurrent(read)).as("a read of %s is history, not current", id).isFalse();
    }
    assertThat(recalled("red bike")).anyMatch(c -> c.contains("red bike"));
    assertThat(recalled("chess on Fridays")).anyMatch(c -> c.contains("chess"));
    assertThat(current())
        .filteredOn(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
        .extracting(MemoryRecord::content)
        .anyMatch(c -> c.contains("level 3"));
  }

  @Test
  void underOffNothingChanges() {
    foldedAndCondensed(DerivedSourcePolicy.OFF);
    var before = current().stream().map(MemoryRecord::id).toList();

    var result = memory.forgetTurn(SELF, SESSION, lisbonTurn);
    tier.flush(clock.now);

    assertThat(result.retired()).isEmpty();
    assertThat(current()).extracting(MemoryRecord::id).containsExactlyInAnyOrderElementsOf(before);
    assertThat(current()).extracting(MemoryRecord::content).anyMatch(c -> c.contains("Lisbon"));
  }
}
