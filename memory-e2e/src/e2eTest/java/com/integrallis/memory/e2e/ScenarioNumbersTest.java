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
package com.integrallis.memory.e2e;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Scenario files are numbered, and a number names one scenario: two files sharing a prefix (two
 * branches picking the same free number) fail loading rather than both running under one number.
 */
class ScenarioNumbersTest {

  private static List<Path> files(String... names) {
    return java.util.Arrays.stream(names).map(Path::of).toList();
  }

  @Test
  void twoFilesSharingANumberFailLoadingAndNameBoth() {
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                Scenario.requireUniqueNumbers(
                    files("12-a.yaml", "12-b.yaml", "13-c.yaml", "14-d.yaml", "14-e.yaml")))
        .withMessageContaining("12-a.yaml")
        .withMessageContaining("12-b.yaml")
        .withMessageContaining("14-e.yaml");
  }

  @Test
  void distinctNumbersLoad() {
    assertThatCode(() -> Scenario.requireUniqueNumbers(files("01-a.yaml", "2-b.yaml", "10-c.yaml")))
        .doesNotThrowAnyException();
  }

  @Test
  void theShippedScenariosHaveDistinctNumbers() throws Exception {
    var dir = Path.of(ScenarioNumbersTest.class.getResource("/scenarios").toURI());
    try (var listed = java.nio.file.Files.list(dir)) {
      var yaml = listed.filter(f -> f.getFileName().toString().endsWith(".yaml")).toList();
      assertThatCode(() -> Scenario.requireUniqueNumbers(yaml)).doesNotThrowAnyException();
    }
  }
}
