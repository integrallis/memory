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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.core.projection.RenderState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectionRenderSweepTest {
  @TempDir Path temp;

  @Test
  void outputRemainsJsonWithJvmArgumentListsAndEscapedMetadata() throws Exception {
    var fields =
        Map.<String, Object>of(
            "jvmArguments",
            List.of("-Xmx4g", "-Dname=\"a\"\n\tb"),
            "coldNanos",
            List.of(1L, 2L, 3_000_000_000L),
            "os",
            "name\nwith\ttabs");
    var mapper = new ObjectMapper();
    var parsed = mapper.readTree(ProjectionRenderSweep.json(fields));
    assertThat(parsed.path("jvmArguments").get(0).asText()).isEqualTo("-Xmx4g");
    assertThat(parsed.path("jvmArguments").get(1).asText()).isEqualTo("-Dname=\"a\"\n\tb");
    assertThat(parsed.path("os").asText()).isEqualTo("name\nwith\ttabs");
    assertThat(parsed.path("coldNanos").get(2).longValue()).isEqualTo(3_000_000_000L);
  }

  @Test
  void treeDigestIgnoresOnlyThePathBoundLocalRenderState() throws Exception {
    var first = Files.createDirectory(temp.resolve("first"));
    var second = Files.createDirectory(temp.resolve("second"));
    for (var dir : List.of(first, second)) {
      Files.writeString(dir.resolve("MEMORY.md"), "same index\n");
      Files.writeString(dir.resolve(RenderState.FILE), "directory: " + dir + "\n");
    }
    assertThat(ProjectionRenderSweep.treeDigest(first))
        .isEqualTo(ProjectionRenderSweep.treeDigest(second));
    Files.writeString(second.resolve(".unexpected"), "must not be ignored");
    assertThat(ProjectionRenderSweep.treeDigest(first))
        .isNotEqualTo(ProjectionRenderSweep.treeDigest(second));
  }

  @Test
  void treeDigestDetectsChangedContentAndRelativePaths() throws Exception {
    Files.writeString(temp.resolve("a.md"), "first");
    var before = ProjectionRenderSweep.treeDigest(temp);
    Files.writeString(temp.resolve("a.md"), "second");
    var changed = ProjectionRenderSweep.treeDigest(temp);
    assertThat(changed).isNotEqualTo(before);
    Files.move(temp.resolve("a.md"), temp.resolve("b.md"));
    assertThat(ProjectionRenderSweep.treeDigest(temp)).isNotEqualTo(changed);
  }
}
