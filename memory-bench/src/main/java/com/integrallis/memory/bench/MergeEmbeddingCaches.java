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

import java.nio.file.Path;
import java.util.Arrays;

/**
 * Merges embedding caches written by separate runs into one file under the name a dataset sweep
 * looks for, so a sweep sharded across boxes can be re-scored on one machine without re-embedding.
 *
 * <p>Run with {@code ./gradlew :memory-bench:mergeEmbeddingCaches --args="<model coordinate>
 * <dimension> <target directory> <source.vec>..."}. The sources are read, never modified; the
 * target file must not exist yet. See {@link EmbeddingCache#merge}.
 */
public final class MergeEmbeddingCaches {

  private MergeEmbeddingCaches() {}

  public static void main(String[] args) {
    if (args.length < 4) {
      throw new IllegalArgumentException(
          "usage: <model coordinate> <dimension> <target directory> <source.vec>...");
    }
    var target =
        EmbeddingCache.fileFor(
            Path.of(args[2]).toAbsolutePath(), args[0], Integer.parseInt(args[1]));
    var sources = Arrays.stream(args, 3, args.length).map(Path::of).toList();
    var report = EmbeddingCache.merge(sources, target);
    System.out.printf(
        "merged %d sources into %s: %d records read, %d written, %d duplicates (identical vectors)%n",
        sources.size(), target, report.read(), report.written(), report.duplicates());
  }
}
