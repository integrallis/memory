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

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IndexRecallCheckpointTest {
  @Test
  void aNewIndexBuildCannotReuseAnEarlierRunsScores(@TempDir Path directory) throws Exception {
    var legacy = directory.resolve("index-recall-longmemeval-s-k10-off0.tsv");
    var old = "1/question-a\t0.1\n1/question-b\tNaN\n";
    Files.writeString(legacy, old);

    var first = IndexRecallGate.checkpointFile(directory, "longmemeval-s", 10, 0);
    assertThat(first).isNotEqualTo(legacy);
    assertThat(Files.readString(first)).isEmpty();
    Files.writeString(first, "1/question-a\t1.0\n");

    // Same declared settings still build a new approximate index; scores are measured again.
    var second = IndexRecallGate.checkpointFile(directory, "longmemeval-s", 10, 0);
    assertThat(second).isNotEqualTo(first).isNotEqualTo(legacy);
    assertThat(Files.readString(second)).isEmpty();
    assertThat(Files.readString(first)).isEqualTo("1/question-a\t1.0\n");
    assertThat(Files.readString(legacy)).isEqualTo(old);
  }

  @Test
  void theObservationDirectoryIsCreatedBeforeMeasurement(@TempDir Path directory) throws Exception {
    var parent = directory.resolve("observations");
    var file = IndexRecallGate.checkpointFile(parent, "longmemeval-s", 5, 25);
    assertThat(file).exists().hasParent(parent);
    assertThat(Files.readString(file)).isEmpty();
  }
}
