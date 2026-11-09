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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * E128 on fixtures whose trunks are known by hand: every arm is shown to do what it says, and the
 * narration parser to read what {@code ClaimTrunk} writes, before any number is used.
 */
class TrunkForgetSafetySweepTest {

  private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");

  /** Ten claims about ten people: each its own trunk; the seeded 10 % removes exactly one. */
  private static StaleTierSweep.Dataset tenPeople() {
    var writes = new ArrayList<StaleTierSweep.Write>();
    for (var i = 0; i < 10; i++) {
      var person = "person" + i;
      writes.add(
          new StaleTierSweep.Write(
              "c" + i,
              person + " lives in town" + i + ".",
              Map.of("subject", person, "predicate", "residence", "object", "town" + i),
              T0.plusSeconds(i)));
    }
    var segment = new StaleTierSweep.Segment("s", writes, List.of(), Map.of());
    return new StaleTierSweep.Dataset("fixture", List.of(segment), Map.of());
  }

  /** Ten claims about one person under ten predicates: one trunk of ten claims. */
  private static StaleTierSweep.Dataset onePerson() {
    var writes = new ArrayList<StaleTierSweep.Write>();
    for (var i = 0; i < 10; i++) {
      writes.add(
          new StaleTierSweep.Write(
              "c" + i,
              "ada has property" + i + " value" + i + ".",
              Map.of("subject", "ada", "predicate", "p" + i, "object", "value" + i),
              T0.plusSeconds(i)));
    }
    var segment = new StaleTierSweep.Segment("s", writes, List.of(), Map.of());
    return new StaleTierSweep.Dataset("fixture", List.of(segment), Map.of());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> get(Map<String, Object> map, String... path) {
    var node = map;
    for (var key : path) {
      node = (Map<String, Object>) node.get(key);
    }
    return node;
  }

  @Test
  void eachArmDoesWhatItSaysOnSingleClaimTrunks() {
    for (var removal : List.of("delete", "forget")) {
      var cell = TrunkForgetSafetySweep.measure(tenPeople(), removal);
      assertThat(cell).as(removal).containsEntry("removedClaims", 1L);
      // a: the trunk keeps the removed claim, and today's rebuild narrates it again.
      assertThat(get(cell, "a-as-today", "afterRemoval"))
          .containsEntry("leak", 1L)
          .containsEntry("narratedStrict", 1L)
          .containsEntry("narratedE127", 1L);
      assertThat(get(cell, "a-as-today", "afterLaterRebuild"))
          .containsEntry("leak", 1L)
          .containsEntry("narratedStrict", 1L);
      // b: retiring the citing trunk clears it; today's rebuild brings it back.
      assertThat(get(cell, "b-retire", "afterRemoval"))
          .containsEntry("leak", 0L)
          .containsEntry("narratedStrict", 0L)
          .containsEntry("survivalLost", 0L);
      assertThat(get(cell, "b-retire")).containsEntry("trunksRetiredAtRemoval", 1L);
      assertThat(get(cell, "b-retire", "afterLaterRebuild")).containsEntry("leak", 1L);
      // c: the forget-aware rebuild keeps it out.
      assertThat(get(cell, "c-retire-then-forget-aware-rebuild", "afterLaterRebuild"))
          .containsEntry("leak", 0L)
          .containsEntry("narratedStrict", 0L)
          .containsEntry("survivalLost", 0L);
      // d: the trunk had only the removed claim, so nothing is re-derived.
      assertThat(get(cell, "d-rederive-forget-aware"))
          .containsEntry("trunksRetiredAtRemoval", 1L)
          .containsEntry("trunksWrittenAtRemoval", 0L);
      assertThat(get(cell, "d-rederive-forget-aware", "afterRemoval"))
          .containsEntry("leak", 0L)
          .containsEntry("narratedStrict", 0L);
      assertThat(get(cell, "d-rederive-forget-aware", "afterLaterRebuild"))
          .containsEntry("leak", 0L)
          .containsEntry("currentTrunks", 9L);
    }
  }

  @Test
  void rederivationKeepsTheRestOfTheTrunkWhereRetirementLosesIt() {
    for (var removal : List.of("delete", "forget")) {
      var cell = TrunkForgetSafetySweep.measure(onePerson(), removal);
      assertThat(cell).as(removal).containsEntry("trunksBuilt", 1L);
      // b retires the one trunk: the nine claims still current lose their trunk.
      assertThat(get(cell, "b-retire", "afterRemoval"))
          .containsEntry("survivalLost", 9L)
          .containsEntry("currentTrunks", 0L);
      // d writes it again without the removed claim: nothing lost, nothing narrated.
      assertThat(get(cell, "d-rederive-forget-aware"))
          .containsEntry("trunksRetiredAtRemoval", 1L)
          .containsEntry("trunksWrittenAtRemoval", 1L);
      assertThat(get(cell, "d-rederive-forget-aware", "afterRemoval"))
          .containsEntry("survivalLost", 0L)
          .containsEntry("leak", 0L)
          .containsEntry("narratedStrict", 0L)
          .containsEntry("narratedE127", 0L)
          .containsEntry("currentTrunks", 1L);
      // The reference rebuilds the whole segment per event: one trunk per event here.
      assertThat(get(cell, "reference-full-forget-aware-rebuild-per-event"))
          .containsEntry("trunksWritten", 1L);
    }
  }

  /**
   * Amendment of 2026-11-09: the production arm does what arm d does on both fixtures, so its
   * numbers are comparable to d's.
   */
  @Test
  void theProductionArmMatchesArmDOnTheFixtures() {
    for (var dataset : List.of(tenPeople(), onePerson())) {
      for (var removal : List.of("delete", "forget")) {
        var cell = TrunkForgetSafetySweep.measure(dataset, removal);
        var d = get(cell, "d-rederive-forget-aware");
        var e = get(cell, "e-production");
        for (var key :
            List.of(
                "trunksWrittenAtRemoval",
                "trunksRetiredAtRemoval",
                "claimRecordsReadAtRemoval",
                "rederivationsNotAdmitted",
                "laterRebuildTrunksWritten")) {
          assertThat(e.get(key)).as("%s %s", removal, key).isEqualTo(d.get(key));
        }
        assertThat(get(cell, "e-production", "afterRemoval"))
            .isEqualTo(get(cell, "d-rederive-forget-aware", "afterRemoval"));
        assertThat(get(cell, "e-production", "afterLaterRebuild"))
            .isEqualTo(get(cell, "d-rederive-forget-aware", "afterLaterRebuild"));
      }
    }
  }

  /**
   * A value replaced and then the replacement removed: one segment, town0 then town1 for ada; the
   * only current claim, town1, is the one the 10 % sample removes. The trunk built before the
   * removal dates town0; the production arm re-derives it without an end time.
   */
  @Test
  void aTraceIsDatedByTheTrunkBuiltBeforeTheRemovalAndNotByTheProductionArm() {
    var writes =
        List.of(
            new StaleTierSweep.Write(
                "c0",
                "ada lives in town0.",
                Map.of("subject", "ada", "predicate", "residence", "object", "town0"),
                T0),
            new StaleTierSweep.Write(
                "c1",
                "ada lives in town1.",
                Map.of("subject", "ada", "predicate", "residence", "object", "town1"),
                T0.plusSeconds(60)));
    var segment = new StaleTierSweep.Segment("s", writes, List.of(), Map.of());
    var dataset = new StaleTierSweep.Dataset("fixture", List.of(segment), Map.of());
    for (var removal : List.of("delete", "forget")) {
      var cell = TrunkForgetSafetySweep.measure(dataset, removal);
      assertThat(cell).as(removal).containsEntry("removedClaims", 1L);
      assertThat(get(cell, "a-as-today", "afterRemoval"))
          .containsEntry("removalTraces", 1L)
          .containsEntry("removalTracesDated", 1L);
      assertThat(get(cell, "e-production"))
          .containsEntry("trunksRetiredAtRemoval", 1L)
          .containsEntry("trunksWrittenAtRemoval", 1L);
      for (var checkpoint : List.of("afterRemoval", "afterLaterRebuild")) {
        assertThat(get(cell, "e-production", checkpoint))
            .as("%s %s", removal, checkpoint)
            .containsEntry("leak", 0L)
            .containsEntry("removalTraces", 1L)
            .containsEntry("removalTracesDated", 0L);
      }
    }
  }

  @Test
  void parsesTheNotCurrentTagAndTellsADatedValueFromAnUndatedOne() {
    var text =
        "ada — residence; mentions town0, town2\n"
            + "  residence: town0 [not current], then town2 [current]";
    assertThat(TrunkForgetSafetySweep.lines(text, "ada"))
        .containsExactly(
            new TrunkForgetSafetySweep.Line("ada", "residence", List.of("town0", "town2")));
    var town0 =
        com.integrallis.memory.api.model.MemoryRecord.create(
            "c0",
            com.integrallis.memory.api.model.MemoryScope.of("bench", "s"),
            "semantic",
            "ada lives in town0.",
            Map.of("subject", "ada", "predicate", "residence", "object", "town0"),
            T0);
    assertThat(TrunkForgetSafetySweep.dated(text, "ada", town0)).isFalse();
    assertThat(
            TrunkForgetSafetySweep.dated(
                "ada — residence\n  residence: town0 [until 2024-01-01T00:01:00Z]", "ada", town0))
        .isTrue();
  }

  @Test
  void parsesTheNarrationThatClaimTrunkWrites() {
    var text =
        "ada — residence, employer; mentions town1, town2, acme, bob smith\n"
            + "  residence: town1 [until 2000-01-01T00:00:00Z], then town2 [current]\n"
            + "  bob smith employer: acme, inc [current]";
    assertThat(TrunkForgetSafetySweep.lines(text, "ada"))
        .containsExactly(
            new TrunkForgetSafetySweep.Line("ada", "residence", List.of("town1", "town2")),
            new TrunkForgetSafetySweep.Line("bob-smith", "employer", List.of("acme, inc")));
  }
}
