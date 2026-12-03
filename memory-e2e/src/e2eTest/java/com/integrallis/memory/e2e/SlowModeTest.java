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
package com.integrallis.memory.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * {@code -Pe2e.slow}: {@code false} (the default) reports slow scenarios as skipped, {@code true}
 * runs them with the rest, and {@code only} runs nothing else, which is what the nightly slow
 * workflow passes so that every scenario it reports is a slow one and any skip in it is a failure.
 */
class SlowModeTest {

  private static Scenario scenario(String file) throws Exception {
    return Scenario.read(Path.of(SlowModeTest.class.getResource("/scenarios/" + file).toURI()));
  }

  @Test
  void theThreeValuesParseAndAnythingElseIsRefused() {
    assertThat(SlowMode.parse("false")).isEqualTo(SlowMode.SKIP);
    assertThat(SlowMode.parse("true")).isEqualTo(SlowMode.INCLUDE);
    assertThat(SlowMode.parse("only")).isEqualTo(SlowMode.ONLY);
    // A typo must not quietly fall back to skipping the scenarios it was meant to run.
    assertThatIllegalArgumentException()
        .isThrownBy(() -> SlowMode.parse("yes"))
        .withMessageContaining("yes");
  }

  @Test
  void onlySelectsSlowScenariosAndRunsThem() throws Exception {
    var slow = scenario("13-local-fact-extraction.yaml");
    var fast = scenario("01-remember-and-recall.yaml");
    assertThat(slow.slow()).isPresent();
    assertThat(fast.slow()).isEmpty();

    assertThat(SlowMode.ONLY.selects(slow)).isTrue();
    assertThat(SlowMode.ONLY.selects(fast)).isFalse();
    assertThat(SlowMode.ONLY.runs(slow)).isTrue();
  }

  @Test
  void skipKeepsSlowScenariosVisibleButDoesNotRunThem() throws Exception {
    var slow = scenario("13-local-fact-extraction.yaml");
    var fast = scenario("01-remember-and-recall.yaml");

    assertThat(SlowMode.SKIP.selects(slow)).isTrue();
    assertThat(SlowMode.SKIP.runs(slow)).isFalse();
    assertThat(SlowMode.SKIP.runs(fast)).isTrue();
    assertThat(SlowMode.INCLUDE.selects(fast)).isTrue();
    assertThat(SlowMode.INCLUDE.runs(slow)).isTrue();
    assertThat(SlowMode.INCLUDE.runs(fast)).isTrue();
  }
}
