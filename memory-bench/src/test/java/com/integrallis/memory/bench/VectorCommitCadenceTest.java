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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The two measurements #330/#339's parity record adds to the commit-cadence harness. */
class VectorCommitCadenceTest {

  @TempDir Path dir;

  @Test
  void anAppendToAnExistingFileIsGrowthThatNewGenerationsAloneDoNotSee() throws IOException {
    Files.writeString(dir.resolve("memory-writes.log"), "header");
    Files.createDirectories(dir.resolve("gen-0001"));
    Files.writeString(dir.resolve("gen-0001/vectors.bin"), "0123456789");
    var before = VectorCommitCadence.measure(dir);

    Files.writeString(dir.resolve("memory-writes.log"), "header+frame");

    var after = VectorCommitCadence.measure(dir);
    assertThat(after.maxGeneration()).isEqualTo(before.maxGeneration());
    assertThat(VectorCommitCadence.bytesGrown(before, after)).isEqualTo(6);
  }

  @Test
  void aNewGenerationCountsInFullAndAShrinkCountsNothing() throws IOException {
    Files.writeString(dir.resolve("memory-writes.log"), "header+frame");
    var before = VectorCommitCadence.measure(dir);

    Files.writeString(dir.resolve("memory-writes.log"), "header");
    Files.createDirectories(dir.resolve("gen-0002"));
    Files.writeString(dir.resolve("gen-0002/vectors.bin"), "0123456789");

    var after = VectorCommitCadence.measure(dir);
    assertThat(VectorCommitCadence.bytesGrown(before, after)).isEqualTo(10);
  }

  @Test
  void theScanFindsAStoredTextAsUtf8BytesAndOnlyThat() throws IOException {
    var stored = "Café owners in Lyon reported that the delivery arrived on Tuesday morning.";
    var absent = "This sentence was never written to any file of the collection directory.";
    var tooShort = "short";
    Files.createDirectories(dir.resolve("gen-0001"));
    Files.write(
        dir.resolve("gen-0001/metadata.bin"),
        ("\u0000\u0001" + stored + "\u0000" + tooShort).getBytes(StandardCharsets.UTF_8));

    var scan = VectorCommitCadence.textScan(dir, List.of(stored, absent, tooShort), 40, 200);

    assertThat(scan.minBytes()).isEqualTo(40);
    assertThat(scan.sampled()).isEqualTo(2);
    assertThat(scan.found()).isEqualTo(1);
  }

  @Test
  void theScanSamplesEveryNthEligibleTextUpToItsLimit() throws IOException {
    Files.createDirectories(dir.resolve("gen-0001"));
    var texts = new java.util.ArrayList<String>();
    var written = new StringBuilder();
    for (var i = 0; i < 1000; i++) {
      var text = "record number %04d carries enough text to be eligible for the scan".formatted(i);
      texts.add(text);
      written.append(text).append('\n');
    }
    Files.writeString(dir.resolve("gen-0001/metadata.bin"), written);

    var scan = VectorCommitCadence.textScan(dir, texts, 40, 200);

    assertThat(scan.sampled()).isEqualTo(200);
    assertThat(scan.found()).isEqualTo(200);
  }
}
