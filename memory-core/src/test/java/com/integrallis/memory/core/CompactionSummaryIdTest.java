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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #508: a consolidated summary's id is unique, on a fixed clock, across segments and within one.
 * The id named the type and the epoch millisecond and nothing else, so two segments consolidating
 * the same type in the same millisecond minted the same id, and a segment consolidating twice in
 * one millisecond overwrote its first summary with its second.
 */
class CompactionSummaryIdTest {

  private static final MemoryScope ACME = MemoryScope.of("acme", "jordan");
  private static final MemoryScope GLOBEX = MemoryScope.of("globex", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final String EPISODIC = MemoryType.EPISODIC.id();

  private static final Summarizer SUMMARIZER =
      (texts, instruction) -> "Consolidated " + String.join(" | ", texts);

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final Compaction compaction = new Compaction("curation");

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void rememberEpisodes(MemoryScope scope, String prefix) {
    for (var i = 0; i < 3; i++) {
      store.remember(
          MemoryRecord.create(
              prefix + i,
              scope,
              EPISODIC,
              prefix + " standup on day " + i,
              Map.of(),
              T0.plus(Duration.ofDays(i))),
          new float[] {1.0f, i * 0.01f, 0.0f});
    }
  }

  private void consolidate(MemoryScope scope) {
    var stats =
        compaction.consolidateOlderThan(
            store,
            scope,
            EPISODIC,
            Duration.ofDays(30),
            3,
            SUMMARIZER,
            text -> new float[] {0.5f, 0.5f, 0.0f},
            NOW);
    assertThat(stats.summariesWritten()).isEqualTo(1);
  }

  private List<MemoryRecord> summaries(MemoryScope scope) {
    return store.records(scope).stream()
        .filter(r -> r.metadata().containsKey(Compaction.SUMMARY_KEY))
        .toList();
  }

  @Test
  void twoSegmentsConsolidatingTheSameTypeInOneMillisecondMintDifferentIds() {
    rememberEpisodes(ACME, "acme-");
    rememberEpisodes(GLOBEX, "globex-");

    consolidate(ACME);
    consolidate(GLOBEX);

    var acme = summaries(ACME);
    var globex = summaries(GLOBEX);
    assertThat(acme).hasSize(1);
    assertThat(globex).hasSize(1);
    assertThat(acme.getFirst().id()).isNotEqualTo(globex.getFirst().id());
    // The type the id used to spell out is the record's own type.
    assertThat(acme.getFirst().typeId()).isEqualTo(EPISODIC);
    assertThat(acme.getFirst().metadata()).containsEntry(Compaction.SUMMARY_KEY, EPISODIC);
    assertThat(acme.getFirst().metadata())
        .containsEntry(WriteAuthority.KEY, WriteAuthority.CONSOLIDATION.name());
    assertThat(globex.getFirst().typeId()).isEqualTo(EPISODIC);
  }

  @Test
  void oneSegmentConsolidatingTwiceInOneMillisecondKeepsBothSummaries() {
    rememberEpisodes(ACME, "first-");
    consolidate(ACME);
    rememberEpisodes(ACME, "second-");
    consolidate(ACME);

    var summaries = summaries(ACME);
    assertThat(summaries)
        .as("the second summary must not replace the first")
        .hasSize(2)
        .extracting(MemoryRecord::id)
        .doesNotHaveDuplicates();
    assertThat(summaries)
        .extracting(r -> r.metadata().get(Compaction.DERIVED_FROM_KEY))
        .containsExactlyInAnyOrder("first-0,first-1,first-2", "second-0,second-1,second-2");
    assertThat(summaries).allMatch(r -> r.typeId().equals(EPISODIC));
  }
}
