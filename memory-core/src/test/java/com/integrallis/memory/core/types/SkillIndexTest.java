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
package com.integrallis.memory.core.types;

import static com.integrallis.memory.core.types.AgentTypesFixture.SCOPE;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #40: a skill is a trigger and a procedure, read by progressive disclosure — one index line per
 * skill up front, the procedure only when the skill is asked for by name.
 */
class SkillIndexTest {

  private static final Instant T0 = Instant.parse("2026-05-01T09:00:00Z");
  private static final Instant NOW = Instant.parse("2026-05-03T09:00:00Z");

  private static MemoryRecord skill(String id, String content, Map<String, String> metadata) {
    return MemoryRecord.create(id, SCOPE, AgentTypes.SKILL, content, metadata, T0);
  }

  @Test
  void theIndexIsOneLinePerSkillByNameAndTheProcedureLoadsOnDemand() {
    var index =
        SkillIndex.of(
            List.of(
                skill(
                    "s-2",
                    "1. Run ./deploy.sh staging\n2. Check /health",
                    Map.of("skill", "deploy-staging", "trigger", "asked to\n  deploy to staging")),
                skill(
                    "s-1",
                    "Bisect with git bisect run ./gradlew test.",
                    Map.of("skill", "bisect-regression", "trigger", "a test started failing")),
                MemoryRecord.create(
                    "p-1", SCOPE, "procedural", "Not a skill.", Map.of("trigger", "never"), T0)),
            NOW);

    assertThat(index.lines())
        .containsExactly(
            "- bisect-regression: a test started failing",
            "- deploy-staging: asked to deploy to staging");
    assertThat(index.skill("deploy-staging").orElseThrow().procedure())
        .isEqualTo("1. Run ./deploy.sh staging\n2. Check /health");
    assertThat(index.skill("nope")).isEmpty();
    assertThat(index.problems()).isEmpty();
  }

  @Test
  void aSkillWithNoNameIsKnownByItsId() {
    var index =
        SkillIndex.of(
            List.of(skill("rotate-keys", "Rotate the keys.", Map.of("trigger", "keys expire"))),
            NOW);

    assertThat(index.lines()).containsExactly("- rotate-keys: keys expire");
  }

  @Test
  void aSkillWithoutATriggerCannotBeIndexedAndIsReported() {
    var index = SkillIndex.of(List.of(skill("s-1", "Do the thing.", Map.of("skill", "x"))), NOW);

    assertThat(index.lines()).isEmpty();
    assertThat(index.problems())
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.recordId()).isEqualTo("s-1");
              assertThat(p.reason()).contains("trigger");
            });
  }

  @Test
  void twoSkillsWithOneNameAreAConflictNotAChoice() {
    var index =
        SkillIndex.of(
            List.of(
                skill("s-1", "Old way.", Map.of("skill", "deploy", "trigger", "deploying")),
                skill("s-2", "New way.", Map.of("skill", "deploy", "trigger", "deploying"))),
            NOW);

    assertThat(index.skill("deploy")).isEmpty();
    assertThat(index.lines()).isEmpty();
    assertThat(index.problems())
        .singleElement()
        .satisfies(p -> assertThat(p.reason()).contains("s-1").contains("s-2"));
  }

  @Test
  void aSkillNotYetRecordedIsNotIndexed() {
    var index =
        SkillIndex.of(
            List.of(skill("s-1", "Later.", Map.of("skill", "later", "trigger", "t"))),
            Instant.parse("2026-04-01T00:00:00Z"));

    assertThat(index.skills()).isEmpty();
  }
}
