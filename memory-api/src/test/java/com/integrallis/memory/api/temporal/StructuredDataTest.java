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
package com.integrallis.memory.api.temporal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StructuredDataTest {
  @Test
  void nullInvalidMetadataAndNestedContainersArePreservedAndCopied() {
    var list = new ArrayList<Object>(Arrays.asList(null, 1, "word", true));
    var map = new LinkedHashMap<String, Object>();
    map.put("key", null);
    map.put("supersedes", list);
    map.put("nested", Map.of("time", 2.5));
    var copy = StructuredData.copyMap(map);
    list.add("later");
    map.put("key", "changed");
    assertThat(copy.get("key")).isNull();
    assertThat(copy.get("supersedes")).isEqualTo(Arrays.asList(null, 1L, "word", true));
    assertThatThrownBy(() -> copy.put("key", "modified"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(copy.get("nested")).isEqualTo(Map.of("time", 2.5));
  }

  @Test
  void unsupportedAndNonfiniteValuesAreRejectedAtTheInputBoundary() {
    for (Object bad :
        List.of(
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY,
            new Object(),
            Map.of(1, "bad-key"))) {
      assertThatThrownBy(() -> StructuredData.copy(bad))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(StructuredData.copy((byte) 1)).isEqualTo(1L);
    assertThat(StructuredData.copy((short) 2)).isEqualTo(2L);
    assertThat(StructuredData.copy(3.5F)).isEqualTo(3.5D);
  }

  @Test
  void temporalQueriesRequireExplicitSupportedModeAndBoundedRecordLimits() {
    assertThat(new TemporalQuery("question", 1, 2, 1, 6, "alias").knownAt()).isEqualTo(2);
    for (String mode : Arrays.asList(null, "future-mode")) {
      assertThatThrownBy(() -> new TemporalQuery("question", 1, 2, 1, 6, mode))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> new TemporalQuery(" ", 1, 2, 1, 6, "alias"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new TemporalQuery("question", 1, 2, 0, 6, "alias"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new TemporalQuery("question", 1, 2, 7, 6, "alias"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
