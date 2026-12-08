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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.Compaction;
import com.integrallis.memory.core.LifecycleMaintenance;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #629 item 2: a compaction pass before #627 folded a segment's episodes into one summary of the
 * default policy whatever their access, so a CONFIDENTIAL episode stayed readable through it, and
 * nothing revisited it ({@code rebuildLegacySummaries} matches only {@code summary.*} types and
 * runs only under agent privacy). A consolidation pass now re-derives such a summary per access
 * group first and retires it; a pinned one is kept, as compaction keeps a pin; a second pass
 * changes nothing.
 *
 * <p>Real facade and store; the wide summary and its folded episodes are written on the engine
 * directly, as a store from before #627 holds them.
 */
class WideCompactionSummaryMigrationTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal HELPER = Principal.agent("helper", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          v[0] += 0.001f;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private static final Summarizer JOIN =
      (texts, instruction) -> "SUMMARY<" + String.join(" | ", texts) + ">";

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(NOW, ZoneOffset.UTC)).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void folded(String id, String text, AccessPolicy access, int minute) {
    var at = T0.plus(Duration.ofMinutes(minute));
    var record =
        MemoryRecord.create(id, JORDAN, "episodic", text, Map.of(WriteAuthority.KEY, "HUMAN"), at)
            .withAccess(access);
    memory.engine().remember(record, EMBEDDER.embed(text));
    var retiredAt = T0.plus(Duration.ofHours(1));
    memory
        .engine()
        .invalidate(
            JORDAN,
            id,
            InvalidationClaim.of(retiredAt, InvalidationReason.SUPERSEDED, "curation", retiredAt));
  }

  /** The summary a pass before #627 wrote over d1, d2 and the CONFIDENTIAL c1: default access. */
  private MemoryRecord legacyFold(boolean pinned) {
    folded("d1", "Jordan walked the dog.", AccessPolicy.defaults(), 1);
    folded("d2", "Jordan made soup.", AccessPolicy.defaults(), 2);
    folded(
        "c1",
        "Jordan saw the oncologist.",
        AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL),
        3);
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(Compaction.DERIVED_FROM_KEY, "d1,d2,c1");
    metadata.put(Compaction.SUMMARY_KEY, "episodic");
    metadata.put(WriteAuthority.KEY, WriteAuthority.CONSOLIDATION.name());
    if (pinned) {
      metadata.put(LifecycleMaintenance.PINNED_KEY, "true");
    }
    var text = "SUMMARY<walked the dog | made soup | saw the oncologist>";
    var summary =
        MemoryRecord.create(
            "mem-legacy", JORDAN, "episodic", text, metadata, T0.plus(Duration.ofHours(1)));
    memory.engine().remember(summary, EMBEDDER.embed(text));
    return summary;
  }

  private List<MemoryRecord> currentSummaries() {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> record.metadata().containsKey(Compaction.SUMMARY_KEY))
        .filter(record -> record.validity().isValidAt(NOW))
        .filter(record -> record.validity().isCurrentRecord())
        .toList();
  }

  private static List<String> sources(MemoryRecord summary) {
    return List.of(summary.metadata().get(Compaction.DERIVED_FROM_KEY).split(","));
  }

  private void consolidate() {
    memory.consolidate(JORDAN, "episodic", Duration.ofDays(1), 3, JOIN);
  }

  @Test
  void aPassReDerivesASummaryWiderThanWhatItFoldsPerAccessGroup() {
    legacyFold(false);

    consolidate();

    var current = currentSummaries();
    assertThat(current).extracting(MemoryRecord::id).doesNotContain("mem-legacy");
    assertThat(current).hasSize(2);
    var open = current.stream().filter(s -> sources(s).contains("d1")).findFirst().orElseThrow();
    var confidential =
        current.stream().filter(s -> sources(s).contains("c1")).findFirst().orElseThrow();
    assertThat(sources(open)).containsExactly("d1", "d2");
    assertThat(open.access()).isEqualTo(AccessPolicy.defaults());
    assertThat(open.content()).doesNotContain("oncologist");
    assertThat(sources(confidential)).containsExactly("c1");
    assertThat(confidential.access().sensitivity()).isEqualTo(Sensitivity.CONFIDENTIAL);
    assertThat(memory.get(HELPER, JORDAN, confidential.id()))
        .as("an agent cleared for INTERNAL no longer reads the confidential episode")
        .isEmpty();
    assertThat(memory.get(HELPER, JORDAN, open.id())).isPresent();

    var before = memory.engine().records(JORDAN).size();
    consolidate();
    assertThat(memory.engine().records(JORDAN)).as("a second pass writes nothing").hasSize(before);
  }

  /** A compaction summary written on the engine, as a pass before #627 wrote it. */
  private void summary(String id, String from, String text, AccessPolicy access, Instant at) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(Compaction.DERIVED_FROM_KEY, from);
    metadata.put(Compaction.SUMMARY_KEY, "episodic");
    metadata.put(WriteAuthority.KEY, WriteAuthority.CONSOLIDATION.name());
    memory
        .engine()
        .remember(
            MemoryRecord.create(id, JORDAN, "episodic", text, metadata, at).withAccess(access),
            EMBEDDER.embed(text));
  }

  @Test
  void aSummaryThatFoldedAnEarlierWideSummaryIsJudgedByTheEpisodesUnderIt() {
    // Review of #648: mem-legacy was itself folded into mem-outer, so it is retired; judged by its
    // wide stored policy, mem-outer looked no wider than its members and kept the oncologist
    // visit at the default policy.
    legacyFold(false);
    memory
        .engine()
        .invalidate(
            JORDAN,
            "mem-legacy",
            InvalidationClaim.of(
                T0.plus(Duration.ofHours(2)),
                InvalidationReason.SUPERSEDED,
                "curation",
                T0.plus(Duration.ofHours(2))));
    folded("d3", "Jordan fixed the gate.", AccessPolicy.defaults(), 4);
    summary(
        "mem-outer",
        "mem-legacy,d3",
        "SUMMARY<walked the dog, made soup, saw the oncologist | fixed the gate>",
        AccessPolicy.defaults(),
        T0.plus(Duration.ofHours(2)));

    consolidate();

    var current = currentSummaries();
    assertThat(current).extracting(MemoryRecord::id).doesNotContain("mem-outer");
    assertThat(current)
        .filteredOn(s -> s.access().sensitivity() != Sensitivity.CONFIDENTIAL)
        .allSatisfy(s -> assertThat(s.content()).doesNotContain("oncologist"));
    assertThat(current)
        .filteredOn(s -> sources(s).contains("c1"))
        .singleElement()
        .satisfies(s -> assertThat(s.access().sensitivity()).isEqualTo(Sensitivity.CONFIDENTIAL));
  }

  @Test
  void aPassResumedAfterItWroteTheReplacementsOnlyRetiresTheWideSummary() {
    // Review of #648: a pass that wrote the replacements and stopped before retiring the wide
    // summary must not write them a second time.
    legacyFold(false);
    summary(
        "mem-open-earlier",
        "d1,d2",
        "SUMMARY<Jordan walked the dog. | Jordan made soup.>",
        AccessPolicy.defaults(),
        NOW);
    summary(
        "mem-conf-earlier",
        "c1",
        "SUMMARY<Jordan saw the oncologist.>",
        AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL),
        NOW);

    consolidate();

    assertThat(currentSummaries())
        .extracting(MemoryRecord::id)
        .containsExactlyInAnyOrder("mem-open-earlier", "mem-conf-earlier");
  }

  @Test
  void aPinnedWideSummaryIsKeptAndNothingIsWrittenBesideIt() {
    legacyFold(true);

    consolidate();

    assertThat(currentSummaries()).extracting(MemoryRecord::id).containsExactly("mem-legacy");
  }
}
