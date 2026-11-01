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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ModelSnapshotsTest {

  @Test
  void datedSnapshotsPassAndAliasesAreRefusedWithTheRuleInTheMessage() {
    for (String dated :
        List.of(
            "gpt-4o-mini-2024-07-18",
            "gpt-4o-2024-08-06",
            "gpt-4.1-mini-2025-04-14",
            "gpt-5-mini-2025-08-07",
            "claude-sonnet-4-5-20250929",
            "openai/gpt-4o-2024-08-06")) {
      assertThat(ModelSnapshots.isDated(dated)).as(dated).isTrue();
      assertThat(ModelSnapshots.requireDated(dated, "memory.server.facts.model")).isEqualTo(dated);
    }
    for (String alias :
        List.of(
            "gpt-4o-mini",
            "gpt-4o",
            "gpt-4.1-mini",
            "gpt-5-mini",
            "claude-sonnet-4-5",
            "gpt-4o-mini-latest",
            "openai/gpt-4o-mini",
            "2024-07-18",
            "",
            "   ")) {
      assertThat(ModelSnapshots.isDated(alias)).as(alias).isFalse();
      assertThatThrownBy(() -> ModelSnapshots.requireDated(alias, "memory.server.facts.model"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("memory.server.facts.model")
          .hasMessageContaining("dated model snapshot")
          .hasMessageContaining("'" + alias + "' is an alias");
    }
    assertThat(ModelSnapshots.isDated(null)).isFalse();
  }

  @Test
  void theResponseModelIsReadAndADifferenceFromThePinIsCounted() throws Exception {
    var mapper = new ObjectMapper();
    var mismatches = new AtomicInteger();
    var same = mapper.readTree("{\"model\":\"gpt-4o-mini-2024-07-18\",\"choices\":[]}");
    assertThat(
            ModelSnapshots.noteResponseModel(
                "fact extraction", "gpt-4o-mini-2024-07-18", same, mismatches))
        .isEqualTo("gpt-4o-mini-2024-07-18");
    assertThat(mismatches.get()).isZero();

    var other = mapper.readTree("{\"model\":\"gpt-4o-mini-2025-01-01\",\"choices\":[]}");
    for (var i = 0; i < 3; i++) {
      assertThat(
              ModelSnapshots.noteResponseModel(
                  "fact extraction", "gpt-4o-mini-2024-07-18", other, mismatches))
          .isEqualTo("gpt-4o-mini-2025-01-01");
    }
    assertThat(mismatches.get()).isEqualTo(3);

    // A response that names no model is not a mismatch: there is nothing to compare, and the
    // absence is reported as empty rather than guessed.
    var none = mapper.readTree("{\"choices\":[]}");
    assertThat(
            ModelSnapshots.noteResponseModel(
                "fact extraction", "gpt-4o-mini-2024-07-18", none, mismatches))
        .isEmpty();
    assertThat(ModelSnapshots.responseModel(null)).isEmpty();
    assertThat(mismatches.get()).isEqualTo(3);
  }
}
