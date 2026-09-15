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
package com.integrallis.memory.core.codec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.temporal.StructuredData;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StructuredCodecTest {
  @Test
  void nestedNullUnicodeAndNumericMetadataRoundTripWithoutTypeGuessing() {
    var value =
        Map.<String, Object>of(
            "key",
            Arrays.asList(null, "\uD83D\uDE80 café\n: text", true, false, 5, 0.125),
            "nested",
            Map.of("value", "Oak"));
    assertThat(StructuredCodec.decode(StructuredCodec.encode(value)))
        .isEqualTo(StructuredData.copyMap(value));
  }

  @Test
  void truncatedTrailingAndUnversionedDataFailClosed() {
    String valid = StructuredCodec.encode(Map.of("id", "old"));
    for (String invalid :
        new String[] {"", "legacy", valid.substring(0, valid.length() - 1), valid + " 1:x"}) {
      assertThatThrownBy(() -> StructuredCodec.decode(invalid))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }
}
