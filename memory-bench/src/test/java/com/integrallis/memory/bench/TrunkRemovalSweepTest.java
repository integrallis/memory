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
 * E127 part B on a fixture whose trunks are known by hand: each option is shown to do what it says
 * before its numbers are used. Ten claims about ten people, so the seeded 10 % removes exactly one;
 * each claim is its own trunk.
 */
class TrunkRemovalSweepTest {

  private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");

  private static StaleTierSweep.Dataset dataset() {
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

  @SuppressWarnings("unchecked")
  private static Map<String, Object> option(Map<String, Object> cell, String name) {
    return (Map<String, Object>) cell.get(name);
  }

  @Test
  void eachOptionDoesWhatItSays() {
    for (var removal : List.of("delete", "forget")) {
      var cell = TrunkRemovalSweep.measure(dataset(), removal);
      assertThat(cell).as(removal).containsEntry("removedClaims", 1L);
      assertThat(cell).containsEntry("trunksBuilt", 10L);
      // Main keeps the trunk over the removed claim, and its text names the removed object.
      assertThat(option(cell, "none")).containsEntry("leak", 1L).containsEntry("narrated", 1L);
      // Retiring the one trunk that cites it leaves nothing; nine trunks keep their claims.
      assertThat(option(cell, "retire"))
          .containsEntry("leak", 0L)
          .containsEntry("narrated", 0L)
          .containsEntry("trunksRetired", 1L)
          .containsEntry("trunksWritten", 0L)
          .containsEntry("coverageLost", 0L);
      // Today's rebuild narrates closed claims as history, the removed one included.
      assertThat(option(cell, "rebuild"))
          .containsEntry("leak", 1L)
          .containsEntry("trunksWritten", 10L);
      assertThat(option(cell, "retire-then-rebuild")).containsEntry("leak", 1L);
      // Excluding removed claims from compaction leaves them out of every trunk.
      assertThat(option(cell, "rebuild-excluding-removed"))
          .containsEntry("leak", 0L)
          .containsEntry("narrated", 0L)
          .containsEntry("trunksWritten", 9L)
          .containsEntry("trunksRetired", 10L);
      assertThat(option(cell, "retire-then-rebuild-excluding-removed")).containsEntry("leak", 0L);
    }
  }
}
