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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #493 in the embedded CLI: with agent memories private, {@code memory get}, {@code history} and
 * {@code list} run as an agent never name another agent's private record, though a record the agent
 * may read was superseded by it.
 */
class SupersededByRedactionCliTest {

  private static final Map<String, String> PRIVATE =
      Map.of("MEMORY_ISOLATION_AGENT_PRIVATE", "true");

  @TempDir Path home;

  private CliRun memory(String... args) {
    var all = new ArrayList<String>(List.of("--store", home.resolve("store").toString()));
    all.addAll(List.of(args));
    return CliRun.in(home, PRIVATE, all.toArray(String[]::new));
  }

  private String remember(String agent, String text) {
    var args = new ArrayList<String>();
    if (agent != null) {
      args.addAll(List.of("--agent", agent));
    }
    args.addAll(
        List.of(
            "remember",
            text,
            "--subject",
            "release train",
            "--predicate",
            "departs on",
            "-o",
            "json"));
    var run = memory(args.toArray(String[]::new));
    assertThat(run.exit()).as(run.err()).isZero();
    return run.json().get("memory").get("id").asString();
  }

  @Test
  void anAgentsReadsNeverNameThePrivateRecordThatSupersededAReadableOne() {
    var u = remember(null, "The release train departs on Tuesday.");
    var p = remember("planner", "The release train departs on Thursday.");
    assertThat(memory("get", u, "-o", "json").out()).as("the user sees the link").contains(p);

    var leaks = new ArrayList<String>();
    for (var args :
        List.of(
            List.of("--agent", "coder", "get", u, "-o", "json"),
            List.of("--agent", "coder", "history", u, "-o", "json"),
            List.of("--agent", "coder", "list", "-o", "json"))) {
      var run = memory(args.toArray(String[]::new));
      assertThat(run.exit()).as(args + ": " + run.err()).isZero();
      if (run.out().contains(p)) {
        leaks.add(String.join(" ", args));
      }
    }
    assertThat(leaks).as("CLI reads naming the planner's private record").isEmpty();
  }
}
