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

import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.TtlPolicy;
import com.integrallis.memory.core.types.TypeRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The gold-survival harness (#85) on a fixture whose answer is known by arithmetic, so the harness
 * is tested before its numbers are used: a timeless type keeps everything, the episodic defaults
 * retire what is older than their floor allows, a question survives only if all its gold does, and
 * a switch that turns a type's lifecycle off is observable in the cell.
 */
class GoldSurvivalTest {

  private static final Instant ASKED = Instant.parse("2024-06-01T00:00:00Z");

  /** Three turns: a day old, ten days old, sixty days old at question time. */
  private static GoldSurvival.Segment segment() {
    var turns = new LinkedHashMap<String, Instant>();
    turns.put("fresh", ASKED.minus(Duration.ofHours(12)));
    turns.put("week", ASKED.minus(Duration.ofDays(10)));
    turns.put("old", ASKED.minus(Duration.ofDays(60)));
    turns.put("noise", ASKED.minus(Duration.ofDays(1)));
    return new GoldSurvival.Segment(
        "s1",
        turns,
        Set.of("fresh", "week", "old"),
        List.of(Set.of("fresh"), Set.of("fresh", "old")),
        ASKED);
  }

  @Test
  void aTimelessTypeKeepsAllGoldAtEveryHorizon() {
    var registry = TypeRegistry.withBuiltIns();
    for (var days : GoldSurvival.HORIZON_DAYS) {
      var cell = GoldSurvival.survival(registry, "semantic", List.of(segment()), days);
      assertThat(cell.gold()).isEqualTo(3);
      assertThat(cell.surviving()).as("semantic at +%d days", days).isEqualTo(3);
      assertThat(cell.questionsAllSurviving()).isEqualTo(2);
    }
  }

  @Test
  void theReferenceEpisodicDecayRetiresGoldOlderThanItsFloorAllows() {
    // Importance 0.5 under a 24-hour half-life falls below the 0.1 floor after log2(5) days, about
    // 2.32 days, and the 7-day TTL retires anything older than a week regardless.
    var cell =
        GoldSurvival.survival(
            TypeRegistry.withBuiltIns().withReferenceDecay(), "episodic", List.of(segment()), 0);

    assertThat(cell.gold()).isEqualTo(3);
    assertThat(cell.surviving()).as("only the half-day-old turn").isEqualTo(1);
    assertThat(cell.survival()).isCloseTo(1.0 / 3, org.assertj.core.data.Offset.offset(1e-9));
    assertThat(cell.questions()).isEqualTo(2);
    assertThat(cell.questionsAllSurviving())
        .as("one question needs the sixty-day turn")
        .isEqualTo(1);

    var later =
        GoldSurvival.survival(
            TypeRegistry.withBuiltIns().withReferenceDecay(), "episodic", List.of(segment()), 7);
    assertThat(later.surviving()).as("a week on, nothing is left").isZero();
  }

  @Test
  void theShippedDefaultsKeepAllGold() {
    // E119's verdict applied: the built-ins carry no decay, so every gold turn survives.
    for (var type : List.of("episodic", "workflow")) {
      assertThat(
              GoldSurvival.survival(TypeRegistry.withBuiltIns(), type, List.of(segment()), 365)
                  .surviving())
          .as(type)
          .isEqualTo(3);
    }
  }

  @Test
  void turningATypesLifecycleOffIsObservableInTheCell() {
    var off =
        TypeRegistry.withBuiltIns()
            .withReferenceDecay()
            .override(
                "episodic",
                spec ->
                    com.integrallis.memory.api.types.MemoryTypeSpec.of(
                        spec.typeId(),
                        spec.displayName(),
                        TtlPolicy.none(),
                        ForgettingPolicy.never()));

    assertThat(GoldSurvival.survival(off, "episodic", List.of(segment()), 365).surviving())
        .isEqualTo(3);
  }

  @Test
  void theResultIsDeterministicAndNamesSharedRegistriesOnce(@TempDir Path dir) throws Exception {
    var dataset = new GoldSurvival.Dataset("fixture", "fixture.json", List.of(segment()), Map.of());

    var first = GoldSurvival.run(List.of(dataset));
    var second = GoldSurvival.run(List.of(dataset));

    assertThat(first).isEqualTo(second);
    @SuppressWarnings("unchecked")
    var profiles = (Map<String, Map<String, Object>>) first.get("profiles");
    assertThat(profiles.keySet()).startsWith("adhoc").contains("enterprise", "assistant");
    assertThat(profiles.get("adhoc")).doesNotContainKey("sameRegistryAs");
    assertThat(profiles.get("enterprise")).containsEntry("sameRegistryAs", "adhoc");
    Files.writeString(dir.resolve("out.txt"), GoldSurvival.summary(first));
    assertThat(Files.readString(dir.resolve("out.txt"))).contains("fixture").contains("episodic");
  }
}
