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
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The tool surface's contract over the pinned MCP SDK client and shipped server: operations work
 * end to end, a tool is another secured caller rather than a way around security, and no failure
 * escapes as an exception — an agent that receives a stack trace learns nothing, while a sentence
 * tells it what to do differently.
 */
class MemoryToolsTest {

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

  private final Memory memory = Memory.builder().embedder(EMBEDDER).build();
  private McpContractClient transport;

  @BeforeEach
  void connect() throws Exception {
    transport = new McpContractClient(memory, "acme", "jordan", java.util.List.of());
  }

  @AfterEach
  void tearDown() throws java.io.IOException {
    try {
      if (transport != null) transport.close();
    } finally {
      memory.close();
    }
  }

  private String call(String tool, Map<String, Object> args) {
    return transport.success(tool, args);
  }

  private String failure(String tool, Map<String, Object> args) {
    return transport.failure(tool, args);
  }

  @Test
  void theFifteenToolsAreExposedWithUsableDescriptions() {
    assertThat(transport.client().listTools().tools())
        .extracting(McpSchema.Tool::name)
        .containsExactly(
            "memory_store",
            "memory_search",
            "memory_source_search",
            "memory_context",
            "memory_expand",
            "memory_get",
            "memory_delete",
            "working_memory_add",
            "working_memory_get",
            "working_memory_clear",
            "task_begin",
            "task_note",
            "task_end",
            "task_status",
            "memory_types_list");
    // A description is what a model reads when deciding to call: it must say when, not just what.
    assertThat(transport.client().listTools().tools())
        .allSatisfy(spec -> assertThat(spec.description().length()).isGreaterThan(40));
  }

  @Test
  void tieredContextAndScopedExpansionRoundTripThroughTheSdk() throws Exception {
    try (var tiered =
            Memory.builder()
                .embedder(EMBEDDER)
                .contextPacking(com.integrallis.memory.api.packing.PackingStrategy.GREEDY, 150)
                .contextTiers(
                    new com.integrallis.memory.api.packing.ContextTiers(true, false, true, true))
                .build();
        var client = new McpContractClient(tiered, "acme", "jordan", java.util.List.of())) {
      var body = "Travel guide ".repeat(1000);
      tiered.remember(
          Principal.user("jordan", "acme"),
          com.integrallis.memory.api.model.MemoryRecord.create(
              "source",
              MemoryScope.of("acme", "jordan"),
              "semantic",
              body,
              Map.of("authority", "HUMAN"),
              java.time.Instant.EPOCH));
      var context =
          client.success(
              "memory_context", Map.of("query", "Travel guide", "userId", "jordan", "limit", 5));
      assertThat(context).contains("[pointer]").doesNotContain(body);
      var match =
          java.util.regex.Pattern.compile("Expansion window: ([0-9a-f-]{36})").matcher(context);
      assertThat(match.find()).isTrue();
      var window = match.group(1);
      assertThat(
              client.success(
                  "memory_expand",
                  Map.of("userId", "jordan", "windowId", window, "memoryId", "source")))
          .contains(body);
      assertThat(
              client.success(
                  "memory_expand",
                  Map.of("userId", "jordan", "windowId", window, "memoryId", "guessed")))
          .isEqualTo("No such memory.");
      assertThat(
              client.failure(
                  "memory_expand",
                  Map.of("userId", "mallory", "windowId", window, "memoryId", "source")))
          .doesNotContain(body);
      client.success("memory_delete", Map.of("userId", "jordan", "memoryId", "source"));
      assertThat(
              client.success(
                  "memory_expand",
                  Map.of("userId", "jordan", "windowId", window, "memoryId", "source")))
          .isEqualTo("No such memory.");
    }
  }

  @Test
  void storeThenSearchRoundTripsThroughTheRealEngine() {
    var stored =
        call("memory_store", Map.of("text", "Jordan prefers window seats.", "userId", "jordan"));
    assertThat(stored).startsWith("Stored memory mem-");

    // The query shares terms with the memory on purpose: this fixture's embedder is a hash into
    // eight buckets and the lexical index does not stem, so a paraphrase would prove nothing
    // about the tool layer. Retrieval quality is measured on the benchmark harness, not here.
    var found = call("memory_search", Map.of("query", "window seats", "userId", "jordan"));
    assertThat(found).contains("window seats").contains("[semantic]");
  }

  /** #59: an agent reading search or get can tell a computed value from an opinion. */
  @Test
  void anAttestedValueIsMarkedAndAnAssertedOneIsNot() {
    var inputs = new java.util.LinkedHashMap<String, String>();
    inputs.put("net", "40.00");
    inputs.put("tax", "2.50");
    var metadata = new java.util.HashMap<String, String>(Map.of("authority", "PIPELINE"));
    com.integrallis.memory.core.validation.AttestedComputationValidator.attest(
            "sum", inputs, "billing-batch", "")
        .putInto(metadata);
    memory.remember(
        com.integrallis.memory.api.security.Principal.user("jordan", "acme"),
        com.integrallis.memory.api.model.MemoryRecord.create(
            "invoice-total",
            com.integrallis.memory.api.model.MemoryScope.of("acme", "jordan"),
            com.integrallis.memory.api.model.MemoryType.SEMANTIC,
            "The March invoice total is 42.50.",
            metadata,
            java.time.Instant.now()));
    call(
        "memory_store", Map.of("text", "The April invoice total is about 45.", "userId", "jordan"));

    var found = call("memory_search", Map.of("query", "invoice total", "userId", "jordan"));

    assertThat(found.lines().filter(l -> l.contains("42.50")))
        .singleElement()
        .asString()
        .endsWith("[attested: sum on memory-builtin/1, not re-run]");
    assertThat(found.lines().filter(l -> l.contains("about 45")))
        .singleElement()
        .asString()
        .doesNotContain("attested");
    assertThat(call("memory_get", Map.of("memoryId", "invoice-total", "userId", "jordan")))
        .contains("[attested: sum on memory-builtin/1, not re-run]");

    memory
        .secured()
        .validator(new com.integrallis.memory.core.validation.AttestedComputationValidator());
    assertThat(call("memory_search", Map.of("query", "invoice total", "userId", "jordan")))
        .contains("[attested: sum on memory-builtin/1, re-run confirmed]");
  }

  @Test
  void admissionOutcomesAreReportedInLanguageAnAgentCanActOn() {
    call("memory_store", Map.of("text", "Jordan prefers window seats.", "userId", "jordan"));
    var again =
        call("memory_store", Map.of("text", "Jordan prefers window seats.", "userId", "jordan"));

    assertThat(again).startsWith("Already remembered");
  }

  @Test
  void aToolCallIsAnotherSecuredCallerNotABypass() {
    call("memory_store", Map.of("text", "Jordan's private note.", "userId", "jordan"));

    // Same tenant, different subject: the engine's access rules apply to tools exactly as they
    // apply to everything else, and the refusal comes back as text rather than an exception.
    var asStranger = failure("memory_search", Map.of("query", "private note", "userId", "mallory"));

    assertThat(asStranger)
        .isEqualTo("Not permitted: this server acts for user jordan, not mallory");
    assertThat(asStranger).doesNotContain("private note");
  }

  @Test
  void deletionRetiresWithoutDestroying() {
    var stored = call("memory_store", Map.of("text", "Temporary fact.", "userId", "jordan"));
    var id = stored.substring(stored.lastIndexOf(' ') + 1);

    var deleted = call("memory_delete", Map.of("memoryId", id, "userId", "jordan"));
    assertThat(deleted).contains("Retired memory");

    assertThat(call("memory_search", Map.of("query", "Temporary fact", "userId", "jordan")))
        .isEqualTo("No memories found.");
    // Still inspectable, and honest about its state — the never-delete invariant, surfaced.
    assertThat(call("memory_get", Map.of("memoryId", id, "userId", "jordan")))
        .contains("Temporary fact")
        .contains("retired");
  }

  @Test
  void workingMemoryAddsReadsAndClears() {
    var session = Map.<String, Object>of("sessionId", "s-1", "userId", "jordan");
    call("working_memory_add", Map.of("sessionId", "s-1", "userId", "jordan", "content", "hello"));
    call(
        "working_memory_add",
        Map.of("sessionId", "s-1", "userId", "jordan", "content", "hi there", "role", "assistant"));

    assertThat(call("working_memory_get", session))
        .contains("USER: hello")
        .contains("ASSISTANT: hi there");
    assertThat(call("working_memory_clear", session)).isEqualTo("Cleared working memory.");
    assertThat(call("working_memory_get", session)).isEqualTo("Working memory is empty.");
  }

  @Test
  void aReadOnlyAttachmentRefusesWorkingMemoryWritesButStillReads() {
    var session = Map.<String, Object>of("sessionId", "s-1", "userId", "jordan");
    call("working_memory_add", Map.of("sessionId", "s-1", "userId", "jordan", "content", "hello"));
    memory.attach(
        Principal.user("jordan", "acme"), MemoryScope.of("acme", "jordan"), AccessMode.READ_ONLY);

    assertThat(
            failure(
                "working_memory_add",
                Map.of("sessionId", "s-1", "userId", "jordan", "content", "injected")))
        .as("the fixed refusal (#702), not the principal and scope")
        .isEqualTo(ToolAnswers.READ_ONLY);
    assertThat(failure("working_memory_clear", session)).isEqualTo(ToolAnswers.READ_ONLY);
    assertThat(call("working_memory_get", session))
        .contains("USER: hello")
        .doesNotContain("injected");
  }

  @Test
  void missingArgumentsAnswerWithGuidanceNotAStackTrace() {
    var noText = failure("memory_store", Map.of("userId", "jordan"));

    assertThat(noText).contains("required property", "text").doesNotContain("Exception", "\n\tat ");
  }

  @Test
  void typesListNamesWhatTheServerKnows() {
    var types = call("memory_types_list", Map.of());

    // No built-in expires by default since E119 (#85).
    assertThat(types).contains("semantic").contains("episodic").doesNotContain("expires after");
  }

  @Test
  void typesListNamesAConfiguredExpiry() throws Exception {
    try (var decaying =
            Memory.builder()
                .embedder(EMBEDDER)
                .types(
                    com.integrallis.memory.core.types.TypeRegistry.withBuiltIns()
                        .withReferenceDecay())
                .build();
        var configured = new McpContractClient(decaying, "acme", "jordan", java.util.List.of())) {
      var types = configured.success("memory_types_list", Map.of());

      assertThat(types).contains("episodic: Episodic (expires after PT168H)");
    }
  }

  @Test
  void sourceTextIsFoundOnlyByTheSourceSearch() {
    // A source record is what facts were extracted from (#266): recall hides its type unless a
    // caller names it, and the read-only tool is the way an agent names it.
    var scope = MemoryScope.of("acme", "jordan");
    var who = Principal.user("jordan", "acme");
    var source =
        com.integrallis.memory.api.model.MemoryRecord.create(
            "src-1",
            scope,
            com.integrallis.memory.api.model.SourceLayer.TYPE_ID,
            "Jordan wrote: I always book window seats on long flights.",
            Map.of(
                com.integrallis.memory.api.provenance.WriteAuthority.KEY,
                com.integrallis.memory.api.provenance.WriteAuthority.HUMAN.name()),
            java.time.Instant.parse("2026-03-01T00:00:00Z"));
    memory.remember(who, source);
    call("memory_store", Map.of("text", "Jordan prefers window seats.", "userId", "jordan"));

    var facts = call("memory_search", Map.of("query", "window seats", "userId", "jordan"));
    assertThat(facts).contains("Jordan prefers window seats.").doesNotContain("src-1");

    var sources = call("memory_source_search", Map.of("query", "window seats", "userId", "jordan"));
    assertThat(sources).contains("src-1").contains("I always book window seats");
  }

  // ------------------------------------------------------------------ #340, a client derivation

  @Test
  void aStoreHandingBackTheEpochItReadUnderIsRefusedOnceTheSegmentWasErased() {
    var scope = com.integrallis.memory.api.model.MemoryScope.of("acme", "jordan");
    call("memory_store", Map.of("userId", "jordan", "text", "Jordan holds the vault key."));
    var epoch = memory.engine().erasureEpoch(scope);
    assertThat(
            call(
                "memory_store",
                Map.of(
                    "userId",
                    "jordan",
                    "text",
                    "Decided: Jordan opens the vault.",
                    "readEpoch",
                    String.valueOf(epoch))))
        .startsWith("Stored memory");
    memory.erase(
        com.integrallis.memory.api.security.Principal.user("jordan", "acme"), scope, "DSAR-340");
    var refused =
        failure(
            "memory_store",
            Map.of(
                "userId",
                "jordan",
                "text",
                "Decided, because Jordan holds the vault key.",
                "readEpoch",
                String.valueOf(epoch)));
    assertThat(refused).containsIgnoringCase("erased");
    assertThat(memory.engine().records(scope)).isEmpty();
  }
}
