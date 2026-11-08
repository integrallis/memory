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

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Bench output names paths relative to a named root, never the operator's home directory (#197).
 * The same rules as {@code memory-bench/harness/home_paths.py}; the home path below is built from
 * parts so this file does not itself hold one.
 */
class DisplayPathsTest {

  private static final String HOME = "/" + "Users" + "/someone";
  private static final String REPO = HOME + "/Code/projects/memory-134";
  private static final DisplayPaths PATHS =
      new DisplayPaths(Path.of(HOME), Path.of(REPO), Map.of());

  @Test
  void theMostSpecificNamedRootWins() {
    assertThat(PATHS.show(HOME + "/.modeljars/cache/sha256/2e/m.gguf"))
        .isEqualTo("<modeljars-cache>/sha256/2e/m.gguf");
    assertThat(PATHS.show(HOME + "/Code/projects/memory-datasets/cache/longmemeval-s.json"))
        .isEqualTo("<datasets>/cache/longmemeval-s.json");
    assertThat(PATHS.show(HOME + "/Code/projects/memory-research/reference_repos/locomo"))
        .isEqualTo("<research>/reference_repos/locomo");
    assertThat(PATHS.show("Per-query outcomes: " + REPO + "/benchmark-results/x.csv (3 rows)"))
        .isEqualTo("Per-query outcomes: <repo>/benchmark-results/x.csv (3 rows)");
  }

  @Test
  void anyOtherHomePathIsShownUnderTilde() {
    assertThat(PATHS.show(REPO + "-other/x")).isEqualTo("~/Code/projects/memory-134-other/x");
    assertThat(PATHS.show("/" + "home" + "/someone-else/x")).isEqualTo("~/x");
    assertThat(PATHS.show(Path.of(HOME))).isEqualTo("~");
  }

  @Test
  void whatIsNotAHomePathIsLeftAlone() {
    for (String keep :
        List.of(
            "/" + "home/memory/.memory/token",
            "https://host/" + "home/other/x",
            "/var/cache/modeljars/x",
            "Jean-Cl" + "aude Juncker")) {
      assertThat(PATHS.show(keep)).isEqualTo(keep);
    }
  }

  @Test
  void theRunningAccountsNameIsShownAsUser() {
    var flat = "-" + "Users" + "-";
    assertThat(PATHS.show("/private/tmp/w-1/" + flat + "someone-Code/x"))
        .isEqualTo("/private/tmp/w-1/" + flat + "<user>-Code/x");
    assertThat(PATHS.show("(s.jar started" + " by Someone in " + REPO + ")"))
        .isEqualTo("(s.jar started" + " by <user> in <repo>)");
    assertThat(PATHS.show("someones")).isEqualTo("someones");
    var service =
        new DisplayPaths(Path.of("/root"), Path.of("/srv/memory"), Map.of("USER", "root"));
    assertThat(service.show("started" + " by root in /srv"))
        .isEqualTo("started" + " by root in /srv");
  }

  @Test
  void theToolsWorktreeAndScratchPathsAreNeutral() {
    var dot = "." + "cl" + "aude";
    assertThat(
            PATHS.show(
                "Per-query outcomes: "
                    + HOME
                    + "/Code/projects/memory/"
                    + dot
                    + "/worktrees/agent-a1b2/benchmark-results/x.tsv (3 rows)"))
        .isEqualTo("Per-query outcomes: <worktree>/benchmark-results/x.tsv (3 rows)");
    assertThat(PATHS.show("`" + dot + "/worktrees/memory-datasets/cache/`"))
        .isEqualTo("`<worktrees>/memory-datasets/cache/`");
    assertThat(
            PATHS.show(
                "/private/tmp/cl"
                    + "aude-501/slug/7c13e3ee-69b1-4a17-9bc4-eb05afcb385c/scratchpad/a.txt"))
        .isEqualTo("<scratch>/scratchpad/a.txt");
  }

  @Test
  void aConfiguredModelCacheIsNamed() {
    var paths =
        new DisplayPaths(
            Path.of(HOME), Path.of(REPO), Map.of("MODELJARS_CACHE", "/var/cache/modeljars"));
    assertThat(paths.show("/var/cache/modeljars/sha256/m")).isEqualTo("<modeljars-cache>/sha256/m");
  }

  @Test
  void jvmArgumentsAreShownOneByOne() {
    assertThat(
            PATHS.showAll(
                List.of(
                    "-Dmemory.bench.datasetCache=" + HOME + "/Code/projects/memory-datasets/cache",
                    "-Xmx8g")))
        .containsExactly("-Dmemory.bench.datasetCache=<datasets>/cache", "-Xmx8g");
  }
}
