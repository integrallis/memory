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
package com.integrallis.memory.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.facade.Memory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #292 over MCP: {@code task_begin}, {@code task_note} and {@code task_end} stage an agent's notes
 * and settle them by outcome; {@code memory_store} is unchanged and still writes directly. A failed
 * task leaves {@code memory_search} as it was; a succeeded one is promoted as {@code AGENT_TOOL},
 * the authority the MCP surface always stamps, so with the outcome gate on an MCP success alone is
 * never promoted.
 */
class MemoryToolsTaskTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private static final Pattern TASK_ID = Pattern.compile("task-[0-9a-f-]{36}");

  private final List<AdmissionJournal.Entry> lines =
      Collections.synchronizedList(new ArrayList<>());
  private Memory memory = newMemory(false);
  private MemoryTools tools = new MemoryTools(memory, "acme");

  private Memory newMemory(boolean gate) {
    var built = Memory.builder().embedder(EMBEDDER).taskOutcomeGate(gate).build();
    built.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    return built;
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private String call(String tool, Object... pairs) {
    var args = new HashMap<String, Object>();
    for (var i = 0; i < pairs.length; i += 2) {
      args.put((String) pairs[i], pairs[i + 1]);
    }
    return tools.tool(tool).orElseThrow().call(args);
  }

  private static String taskIdIn(String reply) {
    var matcher = TASK_ID.matcher(reply);
    assertThat(matcher.find()).as("a task id in: %s", reply).isTrue();
    return matcher.group();
  }

  @Test
  void aFailedTaskLeavesSearchUnchanged() {
    var before = call("memory_search", "userId", "kai", "query", "flaky payments test");
    var task = taskIdIn(call("task_begin", "userId", "kai"));
    assertThat(call("task_note", "userId", "kai", "taskId", task, "text", "Flaky payments test."))
        .startsWith("Noted");
    assertThat(call("memory_search", "userId", "kai", "query", "flaky payments test"))
        .isEqualTo(before);

    var ended =
        call("task_end", "userId", "kai", "taskId", task, "outcome", "failed", "reason", "red");

    assertThat(ended).contains("DISCARDED").contains("discarded 1");
    assertThat(call("memory_search", "userId", "kai", "query", "flaky payments test"))
        .isEqualTo(before);
    assertThat(memory.engine().records(MemoryScope.of("acme", "kai"))).isEmpty();
    assertThat(lines)
        .anySatisfy(
            line -> assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.TASK_SETTLED));
  }

  @Test
  void aSucceededTaskIsPromotedAsTheToolAuthority() {
    var task = taskIdIn(call("task_begin", "userId", "kai"));
    call("task_note", "userId", "kai", "taskId", task, "text", "Kai's repo builds with Bazel.");

    var ended = call("task_end", "userId", "kai", "taskId", task, "outcome", "succeeded");

    assertThat(ended).contains("PROMOTED").contains("promoted 1");
    assertThat(call("memory_search", "userId", "kai", "query", "Bazel"))
        .contains("Kai's repo builds with Bazel.");
    assertThat(memory.engine().records(MemoryScope.of("acme", "kai")))
        .singleElement()
        .satisfies(
            record ->
                assertThat(record.metadata())
                    .containsEntry(WriteAuthority.KEY, WriteAuthority.AGENT_TOOL.name()));
  }

  @Test
  void theContextIsReturnedByTaskBeginAndAChildJoinsItsParent() {
    call("memory_store", "userId", "kai", "text", "Kai deploys with Argo.");
    var begun = call("task_begin", "userId", "kai", "contextQuery", "deploys Argo");
    assertThat(begun).contains("Kai deploys with Argo.");
    var parent = taskIdIn(begun);

    var child = taskIdIn(call("task_begin", "userId", "kai", "parentTaskId", parent));
    call("task_note", "userId", "kai", "taskId", child, "text", "Child note.");
    assertThat(call("task_end", "userId", "kai", "taskId", child, "outcome", "succeeded"))
        .contains("MERGED_INTO_PARENT");
    assertThat(call("task_end", "userId", "kai", "taskId", parent)).contains("staged 1");
  }

  @Test
  void anUnknownTaskOrOutcomeIsSaidInTheToolChannel() {
    assertThat(call("task_note", "userId", "kai", "taskId", "task-nope", "text", "x"))
        .startsWith("Cannot do that")
        .contains("task-nope");
    var task = taskIdIn(call("task_begin", "userId", "kai"));
    assertThat(call("task_end", "userId", "kai", "taskId", task, "outcome", "passed"))
        .startsWith("Cannot do that")
        .contains("passed");
  }

  @Test
  void withTheOutcomeGateOnAnMcpSuccessIsNotPromoted() {
    memory.close();
    memory = newMemory(true);
    tools = new MemoryTools(memory, "acme");
    var task = taskIdIn(call("task_begin", "userId", "kai"));
    call("task_note", "userId", "kai", "taskId", task, "text", "Self-certified.");

    var ended = call("task_end", "userId", "kai", "taskId", task, "outcome", "succeeded");

    assertThat(ended).contains("DISCARDED").contains("outcome gate");
    assertThat(memory.engine().records(MemoryScope.of("acme", "kai"))).isEmpty();
  }

  @Test
  void taskStatusReportsOpenThenSettledWithoutChangingTheTask() {
    var parent = taskIdIn(call("task_begin", "userId", "kai"));
    var child = taskIdIn(call("task_begin", "userId", "kai", "parentTaskId", parent));
    call("task_note", "userId", "kai", "taskId", parent, "text", "Builds need JDK 25.");

    assertThat(call("task_status", "userId", "kai", "taskId", parent))
        .startsWith("Task " + parent + ": OPEN, staged 1.")
        .contains("- subtask " + child + ": OPEN");
    assertThat(call("task_status", "userId", "kai", "taskId", parent)).contains("staged 1");

    call("task_end", "userId", "kai", "taskId", parent, "outcome", "failed", "reason", "red");

    assertThat(call("task_status", "userId", "kai", "taskId", parent))
        .startsWith("Task " + parent + ": SETTLED, staged 1, outcome FAILED, DISCARDED.")
        .contains("- subtask " + child + ": SETTLED, ABANDONED");
    assertThat(call("task_status", "userId", "kai", "taskId", "task-missing"))
        .contains("no task task-missing");
  }

  @Test
  void memoryStoreIsUnchangedAndStillWritesDirectly() {
    assertThat(call("memory_store", "userId", "kai", "text", "Direct write.")).startsWith("Stored");
    assertThat(memory.engine().records(MemoryScope.of("acme", "kai"))).hasSize(1);
  }
}
