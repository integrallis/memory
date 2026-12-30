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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PublishedVectorMatrixTest {
  @TempDir Path directory;

  private Path file(int magic, int rows, int dimensions, float... values) throws Exception {
    var bytes = ByteBuffer.allocate(16 + values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
    bytes.putInt(magic).putInt(1).putInt(rows).putInt(dimensions);
    for (float value : values) bytes.putFloat(value);
    return Files.write(directory.resolve("matrix.bin"), bytes.array());
  }

  @Test
  void preservesEveryNativeFloatAndRowWithoutNormalization() throws Exception {
    var path = file(0x4D564543, 2, 3, 1, -2, 3, 4, 5, 6);
    try (var matrix = PublishedVectorMatrix.open(path, 2, 3)) {
      assertThat(matrix.row(0)).containsExactly(1, -2, 3);
      assertThat(matrix.row(1)).containsExactly(4, 5, 6);
      assertThatThrownBy(() -> matrix.row(2)).isInstanceOf(IndexOutOfBoundsException.class);
    }
  }

  @Test
  void refusesAHeaderFromAnotherFormatAndShortOrExtraRows() throws Exception {
    var wrong = file(7, 1, 2, 1, 2);
    assertThatThrownBy(() -> PublishedVectorMatrix.open(wrong, 1, 2))
        .isInstanceOf(IllegalArgumentException.class);
    var shortFile = file(0x4D564543, 2, 2, 1, 2);
    assertThatThrownBy(() -> PublishedVectorMatrix.open(shortFile, 2, 2))
        .isInstanceOf(IllegalArgumentException.class);
    var extra = file(0x4D564543, 1, 2, 1, 2, 3, 4);
    assertThatThrownBy(() -> PublishedVectorMatrix.open(extra, 1, 2))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void refusesAMatrixThatDoesNotMatchTheFrozenPopulation() throws Exception {
    var path = file(0x4D564543, 2, 2, 1, 2, 3, 4);
    assertThatThrownBy(() -> PublishedVectorMatrix.open(path, 1_000_000, 960))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void preservesNativeZeroRowsForTheAdaptersDeclaredZeroSimilarity() throws Exception {
    var path = file(0x4D564543, 2, 2, 0, 0, 1, 2);
    try (var matrix = PublishedVectorMatrix.open(path, 2, 2)) {
      assertThat(matrix.row(0)).containsExactly(0, 0);
      assertThat(matrix.row(1)).containsExactly(1, 2);
    }
  }

  @Test
  void refusesNonfiniteRowsRatherThanFilteringThemOut() throws Exception {
    for (var values : new float[][] {{Float.NaN, 1}, {1, Float.POSITIVE_INFINITY}}) {
      var path = file(0x4D564543, 1, 2, values);
      try (var matrix = PublishedVectorMatrix.open(path, 1, 2)) {
        assertThatThrownBy(() -> matrix.row(0)).isInstanceOf(IllegalArgumentException.class);
      }
    }
  }
}
