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
package com.integrallis.memory.core.projection;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.core.okf.OkfValidator;
import com.integrallis.memory.core.okf.PinnedOkfBinary;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** #135: overflow navigation remains a valid OKF graph under the independent pinned tool. */
class CappedProjectionOkfTest {
  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void cappedHistoryAndOverflowPassBothValidatorsAndMissingPagesAreDetected(
      int cap, @TempDir Path directory) throws Exception {
    var scenario = ProjectionScenario.run();
    var tree =
        Projection.renderTree(
            new ArrayList<>(scenario.records.values()),
            Optional.of(scenario.journal),
            ProjectionPolicy.capped(cap));
    assertThat(tree.get("MEMORY.md")).contains("[More memories](MORE-0.md)");
    assertThat(tree).containsKey("history/CLOSED.md");
    for (var entry : tree.entrySet()) {
      var file = directory.resolve(entry.getKey());
      Files.createDirectories(file.getParent());
      Files.writeString(file, entry.getValue());
    }

    var port = OkfValidator.validate(directory, Instant.now());
    var real = PinnedOkfBinary.validate(directory, "--strict", "--drift");
    assertThat(port.errors()).isEmpty();
    assertThat(port.warnings()).as("independent tool: %s", real.json()).isEmpty();
    assertThat(port.gateFindings()).isEmpty();
    assertThat(port.brokenLinks()).isEmpty();
    assertThat(port.orphans()).isEmpty();
    assertThat(real.exitCode()).as(real.json()).isZero();
    assertThat(real.report())
        .containsEntry("is_conformant", true)
        .containsEntry("gate_passed", true);
    assertThat(real.findings()).as(real.json()).isEmpty();

    Files.delete(directory.resolve("MORE-0.md"));
    assertThat(OkfValidator.validate(directory, Instant.now()).brokenLinks()).isNotEmpty();
    var broken = PinnedOkfBinary.validate(directory, "--strict", "--drift");
    assertThat(broken.exitCode()).as(broken.json()).isNotZero();
    assertThat(broken.findings()).as(broken.json()).isNotEmpty();
  }
}
