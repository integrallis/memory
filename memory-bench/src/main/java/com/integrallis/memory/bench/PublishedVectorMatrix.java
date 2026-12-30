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

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Exact little-endian float32 export of a native published matrix; no data repair or filtering. */
final class PublishedVectorMatrix implements AutoCloseable {
  private static final ValueLayout.OfInt INT =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfFloat FLOAT =
      ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private final Arena arena;
  private final MemorySegment bytes;
  private final int rows;
  private final int dimensions;

  private PublishedVectorMatrix(Arena arena, MemorySegment bytes, int rows, int dimensions) {
    this.arena = arena;
    this.bytes = bytes;
    this.rows = rows;
    this.dimensions = dimensions;
  }

  static PublishedVectorMatrix open(Path path, int rows, int dimensions) throws IOException {
    if (rows < 1 || dimensions < 1)
      throw new IllegalArgumentException("positive matrix shape required");
    long size =
        Math.addExact(16L, Math.multiplyExact(Math.multiplyExact((long) rows, dimensions), 4L));
    var arena = Arena.ofConfined();
    try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
      if (channel.size() != size)
        throw new IllegalArgumentException("matrix byte count differs from frozen shape");
      var bytes = channel.map(FileChannel.MapMode.READ_ONLY, 0, size, arena);
      if (bytes.get(INT, 0) != 0x4D564543
          || bytes.get(INT, 4) != 1
          || bytes.get(INT, 8) != rows
          || bytes.get(INT, 12) != dimensions) {
        throw new IllegalArgumentException("matrix header differs from frozen format or shape");
      }
      return new PublishedVectorMatrix(arena, bytes, rows, dimensions);
    } catch (IOException | RuntimeException | Error failure) {
      arena.close();
      throw failure;
    }
  }

  float[] row(int index) {
    java.util.Objects.checkIndex(index, rows);
    var row =
        bytes.asSlice(16L + (long) index * dimensions * 4, (long) dimensions * 4).toArray(FLOAT);
    double norm = 0;
    for (float value : row) {
      if (!Float.isFinite(value))
        throw new IllegalArgumentException("nonfinite matrix row " + index);
      norm += (double) value * value;
    }
    if (norm == 0) throw new IllegalArgumentException("zero-norm matrix row " + index);
    return row;
  }

  @Override
  public void close() {
    arena.close();
  }
}
