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
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.consolidation.Consolidation;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #633 item 3: a section whose own text PII annotation raised to CONFIDENTIAL keeps the raise to
 * itself. Its arc and its lane's global take the access of the lane's sources, every one INTERNAL
 * here, and are raised only for PII in their own text. Before, an arc took the meet of its
 * sections, so one raised section made the arc and every later global of the lane CONFIDENTIAL, and
 * a reader cleared for INTERNAL lost the global for good.
 *
 * <p>Real facade, default PII handling (ANNOTATE). The summariser writes an e-mail address into a
 * section over the episode that mentions the front desk, as a model may restate a detail no source
 * held in that form; the arc and global it writes carry no PII.
 */
class TierPiiRaiseStaysInItsSectionTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");

  /** Cleared for every sensitivity, as the server's tier principal is (ConsolidationService). */
  private static final Principal TIER =
      Principal.agent("consolidation", "acme", "jordan").withClearance(Sensitivity.RESTRICTED);

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[64];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 64)] += 1;
            }
          }
          vector[0] += 0.001f;
          return vector;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };

  /** Sections restate their episodes ("note ..."); arcs and globals are a PII-free abstract. */
  private static final Summarizer SUMMARIZER =
      (texts, instruction) -> {
        var section = texts.stream().allMatch(text -> text.startsWith("note "));
        if (!section) {
          return "abstract of " + texts.size() + " parts " + Integer.toHexString(texts.hashCode());
        }
        var joined = String.join(" | ", texts);
        return joined.contains("front desk") ? "Reach desk@example.com. " + joined : joined;
      };

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void store(Consolidation tier, String id, String text, int second) {
    var at = T0.plusSeconds(second);
    var decision =
        memory.remember(
            SELF,
            MemoryRecord.create(
                id,
                JORDAN,
                "episodic",
                text,
                Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
                at));
    tier.onAdmission(decision, at);
  }

  private List<MemoryRecord> current(String type) {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> record.typeId().equals(type))
        .filter(record -> record.validity().isOpenValidity())
        .filter(record -> record.validity().isCurrentRecord())
        .toList();
  }

  @Test
  void aSectionRaisedByItsOwnTextLeavesItsArcAndGlobalAtTheSourcesAccess() {
    var tier = memory.consolidation(TIER, JORDAN, SUMMARIZER, 2, 2);
    var second = 1;
    for (var text :
        List.of(
            "note the front desk opens at nine",
            "note the lift is out",
            "note lunch is at noon",
            "note the bins go out on Monday",
            "note the badge reader was fixed",
            "note parking moved to level 2",
            "note the printer jams",
            "note the fire drill is Friday")) {
      store(tier, "e" + second, text, second);
      second++;
    }
    tier.flush(T0.plusSeconds(50));

    var sources =
        memory.engine().records(JORDAN).stream()
            .filter(record -> record.typeId().equals("episodic"))
            .map(record -> record.access().sensitivity())
            .distinct()
            .toList();
    assertThat(sources).as("no episode carries PII").containsExactly(Sensitivity.INTERNAL);
    assertThat(current(Consolidation.SECTION_TYPE))
        .as("the section the summariser wrote an address into is raised, and only it")
        .filteredOn(section -> section.access().sensitivity() == Sensitivity.CONFIDENTIAL)
        .hasSize(1);
    assertThat(current(Consolidation.ARC_TYPE))
        .isNotEmpty()
        .allSatisfy(
            arc ->
                assertThat(arc.access().sensitivity())
                    .as("arc " + arc.id())
                    .isEqualTo(Sensitivity.INTERNAL));
    assertThat(current(Consolidation.GLOBAL_TYPE))
        .hasSize(1)
        .allSatisfy(
            global ->
                assertThat(global.access().sensitivity())
                    .as("global " + global.id())
                    .isEqualTo(Sensitivity.INTERNAL));
  }
}
