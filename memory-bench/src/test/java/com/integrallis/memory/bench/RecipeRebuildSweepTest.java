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

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class RecipeRebuildSweepTest {
  @Test
  void vectorOracleRejectsMissingWrongDimensionNonfiniteAndChangedCoordinates() {
    var expected = Map.of("native-id", new float[] {0, 1});
    RecipeRebuildSweep.requireVectors(expected, Map.of("native-id", new float[] {0, 1}));
    for (var actual :
        java.util.List.of(
            Map.<String, float[]>of(),
            Map.of("native-id", new float[] {0}),
            Map.of("native-id", new float[] {0, .99f}),
            Map.of("native-id", new float[] {0, Float.NaN}),
            Map.of("foreign-id", new float[] {0, 1}))) {
      assertThatThrownBy(() -> RecipeRebuildSweep.requireVectors(expected, actual))
          .isInstanceOf(IllegalStateException.class);
    }
  }
}
