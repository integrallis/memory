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
package com.integrallis.memory.core.okf;

import static com.integrallis.memory.core.okf.OkfReimportTest.GENERATED;
import static com.integrallis.memory.core.okf.OkfReimportTest.NOW;
import static com.integrallis.memory.core.okf.OkfReimportTest.SCOPE;
import static com.integrallis.memory.core.okf.OkfReimportTest.importAt;
import static com.integrallis.memory.core.okf.OkfReimportTest.store;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #696: a concept whose path holds ',' is valid OKF, so the bundle reads and validates as it does
 * upstream, but its record id would hold the link separator: the import fails that concept alone
 * and imports the rest.
 */
class OkfSeparatorConceptTest {

  @TempDir Path dir;

  @Test
  void aConceptWhosePathHoldsTheLinkSeparatorFailsAloneAndTheRestImport() throws Exception {
    Files.createDirectories(dir.resolve("facts"));
    Files.writeString(dir.resolve("index.md"), "- [a](facts/a,b.md) - a\n- [c](facts/c.md) - c\n");
    Files.writeString(dir.resolve("facts/a,b.md"), "---\n" + GENERATED + "---\nThe a,b plan.\n");
    Files.writeString(dir.resolve("facts/c.md"), "---\n" + GENERATED + "---\nThe c plan.\n");

    assertThat(OkfBundle.load(dir).unreadable()).as("the bundle is valid OKF").isEmpty();
    try (var s = store()) {
      var report = importAt(s, dir, NOW);
      var byConcept = new java.util.HashMap<String, OkfImport.Item>();
      report.items().forEach(item -> byConcept.put(item.conceptId(), item));
      assertThat(byConcept.get("facts/a,b").outcome()).isEqualTo(OkfImport.Outcome.FAILED);
      assertThat(byConcept.get("facts/a,b").recordId()).isEmpty();
      assertThat(byConcept.get("facts/a,b").detail()).contains("','");
      assertThat(byConcept.get("facts/c").recordId()).startsWith("facts/c--");
      assertThat(s.records(SCOPE)).noneMatch(r -> r.id().contains(","));
    }
  }
}
