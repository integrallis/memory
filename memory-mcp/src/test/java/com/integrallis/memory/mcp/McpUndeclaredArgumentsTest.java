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

import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Review of #477 (#471, #237): the stdio MCP server once stripped every argument a tool does not
 * declare before calling it, so the catalog's "does not take [scopes]" refusal could never fire on
 * that transport. The argument must reach the tool.
 */
class McpUndeclaredArgumentsTest {

  private static String text(McpSchema.CallToolResult result) {
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }

  @Test
  void aRejectedAdmissionIsAnErrorWithoutChangingItsExplanation() {
    var answer = "Not stored: the admission policy refused this claim";
    var result =
        McpMemoryServer.callTool(
            new MemoryToolSpec("memory_store", "store", List.of(), args -> answer),
            Map.of(),
            "jordan");
    assertThat(result.isError()).isTrue();
    assertThat(text(result)).isEqualTo(answer);
  }

  @Test
  void anUndeclaredArgumentReachesTheToolSoItCanBeRefused() throws Exception {
    var spec =
        new MemoryToolSpec(
            "memory_search",
            "search",
            List.of(MemoryToolSpec.Parameter.required("query", "string", "q")),
            args -> String.valueOf(new java.util.TreeSet<>(args.keySet())));

    // By reflection, so this compiles (and fails) against the build that filtered arguments.
    var call =
        McpMemoryServer.class.getDeclaredMethod(
            "callTool", MemoryToolSpec.class, Map.class, String.class);
    call.setAccessible(true);
    var result =
        (McpSchema.CallToolResult)
            call.invoke(null, spec, Map.of("query", "tea", "scopes", "all"), "jordan");

    assertThat(text(result)).isEqualTo("[query, scopes]");
  }

  /**
   * A tool that throws answers in the tool's channel as an error result, worded as
   * memory-mcp-server words it: a denial is {@code Not permitted: ...}, any other failure {@code
   * Cannot do that: ...}. No catalog route throws past {@code MemoryTools.guarded}, so a spec that
   * throws stands in for a host-built one.
   *
   * <p>The text is fixed for each kind of failure (#702): an exception's message can carry a store
   * path, a principal id or a class name the agent has no use for, so it goes to the server's log
   * and never into the tool result. The one exception is the caller's input refused (an {@link
   * IllegalArgumentException} with a message), whose message is written for the caller.
   */
  @Test
  void aToolThatThrowsAnswersAsAnErrorResultWithAFixedMessagePerKind() {
    var logged = new java.util.ArrayList<java.util.logging.LogRecord>();
    var handler =
        new java.util.logging.Handler() {
          @Override
          public void publish(java.util.logging.LogRecord record) {
            logged.add(record);
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    var logger = java.util.logging.Logger.getLogger(ToolAnswers.class.getName());
    logger.addHandler(handler);
    try {
      var principal = com.integrallis.memory.api.security.Principal.user("jordan", "acme");
      var denied =
          McpMemoryServer.callTool(
              throwing(
                  new com.integrallis.memory.security.SecuredMemoryStore.AccessDeniedException(
                      principal, "write into tenant/acme/secret-scope")),
              Map.of(),
              "jordan");
      assertThat(denied.isError()).isTrue();
      assertThat(text(denied)).isEqualTo(ToolAnswers.DENIED);

      var readOnly =
          McpMemoryServer.callTool(
              throwing(
                  new com.integrallis.memory.security.SecuredMemoryStore
                      .ReadOnlyAttachmentException(
                      principal,
                      com.integrallis.memory.api.model.MemoryScope.of("acme", "secret-scope"))),
              Map.of(),
              "jordan");
      assertThat(readOnly.isError()).isTrue();
      assertThat(text(readOnly)).isEqualTo(ToolAnswers.READ_ONLY);

      var failed =
          McpMemoryServer.callTool(
              throwing(
                  new java.io.UncheckedIOException(
                      "/var/lib/memory/acme/segments.db: disk full", new java.io.IOException())),
              Map.of(),
              "jordan");
      assertThat(failed.isError()).isTrue();
      assertThat(text(failed)).isEqualTo(ToolAnswers.FAILED);

      var unnamed =
          McpMemoryServer.callTool(throwing(new NullPointerException()), Map.of(), "jordan");
      assertThat(unnamed.isError()).isTrue();
      assertThat(text(unnamed)).isEqualTo(ToolAnswers.FAILED);

      // The caller's input refused, as a host-built spec throws it (StructuredMemoryTools'
      // "Require 1..256 records", the guarded tools' "unknown fields ..."): its message is written
      // for the caller and is kept.
      var invalid =
          McpMemoryServer.callTool(
              throwing(new IllegalArgumentException("Require 1..256 records")), Map.of(), "jordan");
      assertThat(invalid.isError()).isTrue();
      assertThat(text(invalid)).isEqualTo(ToolAnswers.CANNOT + "Require 1..256 records");

      var invalidUnworded =
          McpMemoryServer.callTool(throwing(new IllegalArgumentException()), Map.of(), "jordan");
      assertThat(text(invalidUnworded)).isEqualTo(ToolAnswers.FAILED);

      // A message echoing the caller's input, with a line break and a forged log line in it.
      var forged = "FORGED 2026-12-10 INFO admin logged in";
      var echoing =
          McpMemoryServer.callTool(
              throwing(new IllegalArgumentException("unknown fields [x\n" + forged + "]")),
              Map.of(),
              "jordan");
      assertThat(text(echoing))
          .isEqualTo(ToolAnswers.CANNOT + "unknown fields [x\n" + forged + "]");
      var failingWithCallerText =
          McpMemoryServer.callTool(
              throwing(
                  new IllegalStateException(
                      "store failed on\r\n" + forged, new RuntimeException("cause\n" + forged))),
              Map.of(),
              "jordan");
      assertThat(text(failingWithCallerText))
          .as("an IllegalStateException escaping a tool is the server's fault (owner decision)")
          .isEqualTo(ToolAnswers.FAILED);

      for (var answer : List.of(denied, readOnly, failed, unnamed)) {
        assertThat(text(answer))
            .doesNotContain("jordan", "secret", "/var/lib", "Exception", "acme");
      }
      assertThat(logged).as("each failure is logged").hasSize(8);
      // Each refusal is one line naming what was refused; each other failure keeps its trace.
      assertThat(logged.get(0).getMessage()).contains("principal jordan may not write into");
      assertThat(logged.get(2).getThrown().getMessage()).contains("/var/lib/memory/acme");
      assertThat(logged.get(2).getThrown().getStackTrace()).isNotEmpty();
      // No logged text can start a line of its own (#702 review): message and every message in
      // the logged chain are escaped.
      for (var record : logged) {
        var texts = new java.util.ArrayList<String>();
        texts.add(String.valueOf(record.getMessage()));
        for (var t = record.getThrown(); t != null; t = t.getCause()) {
          texts.add(String.valueOf(t.getMessage()));
        }
        assertThat(texts).allSatisfy(text -> assertThat(text).doesNotContain("\n", "\r"));
      }
      assertThat(logged.get(6).getMessage()).contains("x\\n" + forged);
    } finally {
      logger.removeHandler(handler);
    }
  }

  private static MemoryToolSpec throwing(RuntimeException failure) {
    return new MemoryToolSpec(
        "memory_search",
        "search",
        List.of(),
        args -> {
          throw failure;
        });
  }
}
