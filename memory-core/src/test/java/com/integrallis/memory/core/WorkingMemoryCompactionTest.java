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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Working memory's budget, finally enforced — and enforced without losing anything that has not
 * already had its chance to become a long-term memory.
 */
class WorkingMemoryCompactionTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Summarizer SUMMARIZER =
      (texts, instruction) -> "SUMMARY(" + String.join(" ", texts).length() + " chars)";

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(4),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);

  @AfterEach
  void tearDown() {
    engine.close();
  }

  /** A session over budget: 20 long turns against a small budget. */
  private WorkingMemory oversized(boolean consumed) {
    var memory = WorkingMemory.create(SESSION, T0).withMaxTokens(50);
    for (var i = 0; i < 20; i++) {
      memory = memory.append(MemoryMessage.user("turn " + i + " " + "padding ".repeat(20), T0));
    }
    return consumed ? memory.withMessagesPersisted(T0) : memory;
  }

  @Test
  void aSessionWithinBudgetIsLeftAlone() {
    sessions.save(WorkingMemory.create(SESSION, T0).append(MemoryMessage.user("short", T0)));

    assertThat(sessions.compact(SESSION, SUMMARIZER, 4, T0)).isZero();
    assertThat(sessions.get(SESSION, T0).orElseThrow().messages()).hasSize(1);
  }

  @Test
  void anOversizedSessionFoldsItsOldestConsumedTurns() {
    sessions.save(oversized(true));
    var before = sessions.get(SESSION, T0).orElseThrow();
    assertThat(before.isOverBudget()).isTrue();

    var folded = sessions.compact(SESSION, SUMMARIZER, 4, T0);

    assertThat(folded).isEqualTo(16); // 20 turns, four kept raw
    var after = sessions.get(SESSION, T0).orElseThrow();
    assertThat(after.messages()).hasSize(4);
    assertThat(after.summary()).isPresent();
    // The recent window keeps its own words rather than a paraphrase of them.
    assertThat(after.messages().getFirst().content()).contains("turn 16");
  }

  @Test
  void unconsumedTurnsAreNeverFoldedAway() {
    // Nothing has been extracted yet: every turn still has a chance to become a memory, so
    // compaction must refuse rather than summarize them into oblivion.
    sessions.save(oversized(false));

    assertThat(sessions.compact(SESSION, SUMMARIZER, 4, T0)).isZero();
    assertThat(sessions.get(SESSION, T0).orElseThrow().messages()).hasSize(20);
  }

  @Test
  void aFailedSummarizerCostsNothing() {
    sessions.save(oversized(true));
    Summarizer broken = (texts, instruction) -> "";

    assertThat(sessions.compact(SESSION, broken, 4, T0)).isZero();
    // A context problem must never be traded for data loss.
    assertThat(sessions.get(SESSION, T0).orElseThrow().messages()).hasSize(20);
  }

  @Test
  void compactionIsIdempotentOnceWithinBudget() {
    sessions.save(oversized(true));
    sessions.compact(SESSION, SUMMARIZER, 4, T0);

    assertThat(sessions.compact(SESSION, SUMMARIZER, 4, T0)).isZero();
  }

  @Test
  void theSummaryAccumulatesRatherThanRestarting() {
    sessions.save(oversized(true));
    sessions.compact(SESSION, SUMMARIZER, 4, T0);
    var first = sessions.get(SESSION, T0).orElseThrow().summary().orElseThrow();

    // More conversation, consumed, over budget again: the next summary is written from the
    // previous summary plus the newly folded turns, so nothing silently drops out of the story.
    var grown = sessions.get(SESSION, T0).orElseThrow();
    for (var i = 0; i < 20; i++) {
      grown = grown.append(MemoryMessage.user("later " + i + " " + "padding ".repeat(20), T0));
    }
    sessions.save(grown.withMessagesPersisted(T0));
    sessions.compact(SESSION, SUMMARIZER, 4, T0);

    var second = sessions.get(SESSION, T0).orElseThrow().summary().orElseThrow();
    assertThat(second).isNotEqualTo(first);
  }

  @Test
  void tokenEstimateGrowsWithTheTranscript() {
    var memory = WorkingMemory.create(SESSION, T0);
    var empty = memory.estimatedTokens();
    memory = memory.append(MemoryMessage.user("a".repeat(400), T0));

    assertThat(memory.estimatedTokens()).isGreaterThan(empty + 90);
  }
}
