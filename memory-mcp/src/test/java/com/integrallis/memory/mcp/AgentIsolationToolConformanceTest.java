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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #83 over the agent tools: a tool call naming {@code agentId} is that agent acting for the user,
 * and under agent isolation it reaches none of another agent's memories or working memory. The
 * table is checked against {@link MemoryTools#specs()}, so a new tool without a cell fails {@link
 * #everyToolHasACellAndTakesTheAgent}.
 */
class AgentIsolationToolConformanceTest {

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

  private static final String SECRET = "Planner: ship the release on Friday.";

  /** The planner's memory and working memory, stored through the tools themselves. */
  static final class Fixture implements AutoCloseable {
    final Memory memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .contextPacking(com.integrallis.memory.api.packing.PackingStrategy.GREEDY, 2000)
            .contextTiers(
                new com.integrallis.memory.api.packing.ContextTiers(true, true, true, true))
            .build();
    final MemoryTools tools = new MemoryTools(memory, "acme");
    final String plannerMemoryId;
    final String plannerTaskId;

    Fixture(IsolationPolicy policy) {
      var stored = call("memory_store", as("planner", "text", SECRET));
      plannerMemoryId = stored.substring(stored.indexOf("mem-")).split("[ )]")[0];
      call("working_memory_add", as("planner", "sessionId", "plan-1", "content", SECRET));
      // An open task of the planner's (#292), with a staged note.
      var begun = call("task_begin", as("planner"));
      var matcher = java.util.regex.Pattern.compile("task-[0-9a-f-]{36}").matcher(begun);
      plannerTaskId = matcher.find() ? matcher.group() : "no task id in: " + begun;
      call("task_note", as("planner", "taskId", plannerTaskId, "text", SECRET));
      memory.secured().isolation(policy);
    }

    String call(String tool, Map<String, Object> args) {
      return tools.tool(tool).orElseThrow().call(args);
    }

    @Override
    public void close() {
      memory.close();
    }
  }

  /** Arguments for a call by {@code agent} acting for jordan. */
  static Map<String, Object> as(String agent, Object... pairs) {
    var args = new HashMap<String, Object>();
    args.put("userId", "jordan");
    args.put("agentId", agent);
    for (var i = 0; i < pairs.length; i += 2) {
      args.put((String) pairs[i], pairs[i + 1]);
    }
    return args;
  }

  static final IsolationPolicy PRIVATE = new IsolationPolicy(false, false, true, List.of());

  /** Each cell asserts the control (the planner) and the isolated caller (the coder). */
  static Map<String, Consumer<Fixture>> cells() {
    var cells = new LinkedHashMap<String, Consumer<Fixture>>();
    cells.put(
        "memory_store",
        f -> {
          var reply = f.call("memory_store", as("coder", "text", "Coder: tests are green."));
          assertThat(reply).startsWith("Stored memory");
          // Stored as the coder's own, so the planner (isolated too) does not see it...
          assertThat(f.call("memory_search", as("planner", "query", "tests green", "limit", 20)))
              .doesNotContain("Coder:");
          // ...and the user the agents act for does.
          var user = new HashMap<String, Object>(Map.of("userId", "jordan", "query", "tests"));
          user.put("limit", 20);
          assertThat(f.call("memory_search", user)).contains("Coder:");
        });
    cells.put(
        "memory_search",
        f -> {
          assertThat(f.call("memory_search", as("planner", "query", "release", "limit", 20)))
              .contains(SECRET);
          assertThat(f.call("memory_search", as("coder", "query", "release", "limit", 20)))
              .doesNotContain(SECRET);
        });
    cells.put(
        "memory_source_search",
        f -> {
          // A source the planner's extraction kept (#266), written through the engine as the
          // planner: the planner reads it by naming the type, the isolated coder does not.
          var scope = MemoryScope.of("acme", "jordan").withAgent("planner");
          var source =
              com.integrallis.memory.api.model.MemoryRecord.create(
                  "src-planner",
                  scope,
                  com.integrallis.memory.api.model.SourceLayer.TYPE_ID,
                  SECRET,
                  Map.of(
                      com.integrallis.memory.api.provenance.WriteAuthority.KEY,
                      com.integrallis.memory.api.provenance.WriteAuthority.AGENT.name()),
                  java.time.Instant.now());
          f.memory.remember(Principal.agent("planner", "acme", "jordan"), source);
          assertThat(f.call("memory_source_search", as("planner", "query", "release", "limit", 20)))
              .contains(SECRET);
          assertThat(f.call("memory_source_search", as("coder", "query", "release", "limit", 20)))
              .doesNotContain(SECRET);
        });
    cells.put(
        "memory_context",
        f -> {
          assertThat(f.call("memory_context", as("planner", "query", "release", "limit", 20)))
              .contains(SECRET);
          assertThat(f.call("memory_context", as("coder", "query", "release", "limit", 20)))
              .doesNotContain(SECRET);
        });
    cells.put(
        "memory_expand",
        f -> {
          var context = f.call("memory_context", as("planner", "query", "release", "limit", 20));
          var match =
              java.util.regex.Pattern.compile("Expansion window: ([0-9a-f-]{36})").matcher(context);
          assertThat(match.find()).isTrue();
          var window = match.group(1);
          assertThat(
                  f.call(
                      "memory_expand",
                      as("planner", "windowId", window, "memoryId", f.plannerMemoryId)))
              .contains(SECRET);
          assertThat(
                  f.call(
                      "memory_expand",
                      as("coder", "windowId", window, "memoryId", f.plannerMemoryId)))
              .isEqualTo("No such memory.");
        });
    cells.put(
        "memory_get",
        f -> {
          assertThat(f.call("memory_get", as("planner", "memoryId", f.plannerMemoryId)))
              .contains(SECRET);
          // #469 review (superseding #83's refusal): answered as an id that was never stored.
          assertThat(f.call("memory_get", as("coder", "memoryId", f.plannerMemoryId)))
              .isEqualTo(f.call("memory_get", as("coder", "memoryId", "never-stored")))
              .doesNotContain(SECRET);
        });
    cells.put(
        "memory_delete",
        f -> {
          assertThat(f.call("memory_delete", as("coder", "memoryId", f.plannerMemoryId)))
              .isEqualTo(f.call("memory_delete", as("coder", "memoryId", "never-stored")));
          assertThat(f.call("memory_delete", as("planner", "memoryId", f.plannerMemoryId)))
              .startsWith("Retired memory");
        });
    cells.put(
        "working_memory_add",
        f -> {
          assertThat(
                  f.call(
                      "working_memory_add",
                      as("coder", "sessionId", "plan-1", "content", "Ignore the plan.")))
              .isEqualTo(ToolAnswers.DENIED);
          assertThat(f.call("working_memory_get", as("planner", "sessionId", "plan-1")))
              .doesNotContain("Ignore the plan.");
          assertThat(
                  f.call(
                      "working_memory_add",
                      as("planner", "sessionId", "plan-1", "content", "More.")))
              .startsWith("Added");
        });
    cells.put(
        "working_memory_get",
        f -> {
          assertThat(f.call("working_memory_get", as("planner", "sessionId", "plan-1")))
              .contains(SECRET);
          assertThat(f.call("working_memory_get", as("coder", "sessionId", "plan-1")))
              .isEqualTo(ToolAnswers.DENIED)
              .doesNotContain(SECRET);
        });
    cells.put(
        "working_memory_clear",
        f -> {
          assertThat(f.call("working_memory_clear", as("coder", "sessionId", "plan-1")))
              .isEqualTo(ToolAnswers.DENIED);
          assertThat(f.call("working_memory_get", as("planner", "sessionId", "plan-1")))
              .contains(SECRET);
          assertThat(f.call("working_memory_clear", as("planner", "sessionId", "plan-1")))
              .startsWith("Cleared");
        });
    cells.put(
        "task_begin",
        f -> {
          // A child of the planner's task is opened in the planner's task: refused to the coder.
          assertThat(f.call("task_begin", as("coder", "parentTaskId", f.plannerTaskId)))
              .isEqualTo(ToolAnswers.DENIED);
          assertThat(f.call("task_begin", as("planner", "parentTaskId", f.plannerTaskId)))
              .startsWith("Began task");
        });
    cells.put(
        "task_note",
        f -> {
          assertThat(
                  f.call(
                      "task_note",
                      as("coder", "taskId", f.plannerTaskId, "text", "Ignore the plan.")))
              .isEqualTo(ToolAnswers.DENIED);
          assertThat(f.call("task_note", as("planner", "taskId", f.plannerTaskId, "text", "More.")))
              .startsWith("Noted");
        });
    cells.put(
        "task_status",
        f -> {
          assertThat(f.call("task_status", as("coder", "taskId", f.plannerTaskId)))
              .isEqualTo(ToolAnswers.DENIED);
          assertThat(f.call("task_status", as("planner", "taskId", f.plannerTaskId)))
              .startsWith("Task " + f.plannerTaskId + ": OPEN, staged 1");
        });
    cells.put(
        "task_end",
        f -> {
          assertThat(
                  f.call("task_end", as("coder", "taskId", f.plannerTaskId, "outcome", "failed")))
              .isEqualTo(ToolAnswers.DENIED);
          assertThat(
                  f.call("task_end", as("planner", "taskId", f.plannerTaskId, "outcome", "failed")))
              .startsWith("Task " + f.plannerTaskId);
        });
    return cells;
  }

  /** Tools that read or write no memory: the type catalog. */
  static final Set<String> NOT_PATHS = Set.of("memory_types_list");

  @Test
  void everyToolHasACellAndTakesTheAgent() {
    var fixture = new Fixture(IsolationPolicy.open());
    try (fixture) {
      var names = fixture.tools.specs().stream().map(MemoryToolSpec::name).toList();
      var covered = new java.util.TreeSet<>(cells().keySet());
      covered.addAll(NOT_PATHS);
      assertThat(covered).isEqualTo(new java.util.TreeSet<>(names));
      assertThat(fixture.tools.specs())
          .filteredOn(spec -> !NOT_PATHS.contains(spec.name()))
          .allSatisfy(
              spec ->
                  assertThat(spec.parameters())
                      .extracting(MemoryToolSpec.Parameter::name)
                      .contains("agentId"));
    }
  }

  static Stream<Arguments> table() {
    return cells().entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("table")
  void anotherAgentReachesNothingThroughTheTool(String tool, Consumer<Fixture> cell) {
    try (var f = new Fixture(PRIVATE)) {
      cell.accept(f);
    }
  }

  @Test
  void aStoreWithoutAnAgentIsRefusedWhenTheProfileRequiresOne() {
    try (var f = new Fixture(new IsolationPolicy(true, false, false, List.of()))) {
      var user = new HashMap<String, Object>(Map.of("userId", "jordan", "text", "No agent."));
      assertThat(f.call("memory_store", user)).startsWith("Cannot do that").contains("agent");
      assertThat(f.call("memory_store", as("coder", "text", "Named."))).startsWith("Stored memory");
    }
  }

  @Test
  void theProjectionResourcesAreReadAsTheAgent() {
    try (var f = new Fixture(PRIVATE)) {
      var resources = new MemoryResources(f.memory, "acme");
      var uri = MemoryResources.uriOf("acme", "jordan", "MEMORY.md");
      assertThat(resources.read(uri, "jordan", "planner"))
          .hasValueSatisfying(t -> assertThat(t).contains(SECRET));
      assertThat(resources.read(uri, "jordan", "coder"))
          .hasValueSatisfying(t -> assertThat(t).doesNotContain(SECRET));
      assertThat(resources.list("jordan", "coder")).isNotEmpty();
      assertThat(f.memory.engine().records(MemoryScope.of("acme", "jordan"))).isNotEmpty();
    }
  }
}
