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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #17: a user's memory as MCP resources — listed and read in process, and listed and fetched by the
 * official MCP Java SDK client over stdio from a server built with the same SDK.
 */
class MemoryResourcesTest {

  private final Memory memory = ProjectionResourceFixture.seeded();
  private final MemoryResources resources = new MemoryResources(memory, "acme");

  @AfterEach
  void tearDown() {
    memory.close();
  }

  @Test
  void theListingIsTheProjectionAsTheUserMayReadIt() {
    var listing = resources.list("jordan");
    var projection =
        memory.projection(Principal.user("jordan", "acme"), MemoryScope.of("acme", "jordan"));

    assertThat(listing)
        .extracting(MemoryResourceSpec::name)
        .containsExactlyElementsOf(projection.keySet())
        .contains("index.md", "MEMORY.md", "log.md", "history/CLOSED.md");
    assertThat(listing).allMatch(spec -> spec.uri().startsWith("memory://acme/jordan/"));
    assertThat(listing).allMatch(MemoryResourceSpec::writable);
    assertThat(listing)
        .filteredOn(spec -> spec.name().equals("MEMORY.md"))
        .singleElement()
        .satisfies(spec -> assertThat(spec.description()).contains("read this first"));
  }

  @Test
  void readingAUriRendersThatFileFresh() {
    var memoryIndex = MemoryResources.uriOf("acme", "jordan", "MEMORY.md");

    assertThat(resources.read(memoryIndex, "jordan", null).orElseThrow())
        .contains("Jordan prefers window seats.")
        .contains("Jordan's team ships on Tuesdays.");
    new MemoryTools(memory, "acme")
        .tool("memory_store")
        .orElseThrow()
        .call(Map.of("text", "Jordan drinks tea, not coffee.", "userId", "jordan"));
    assertThat(resources.read(memoryIndex, "jordan", null).orElseThrow())
        .contains("Jordan drinks tea");
  }

  @Test
  void eachFilesMediaTypeComesFromItsPathAndTheListingUsesIt() {
    assertThat(MemoryResources.mimeTypeOf("MEMORY.md")).isEqualTo("text/markdown");
    assertThat(MemoryResources.mimeTypeOf("history/CLOSED.md")).isEqualTo("text/markdown");
    assertThat(MemoryResources.mimeTypeOf("notes.txt")).isEqualTo("text/plain");
    assertThat(resources.list("jordan"))
        .allSatisfy(
            spec -> assertThat(spec.mimeType()).isEqualTo(MemoryResources.mimeTypeOf(spec.name())));
  }

  @Test
  void aUriNamingAnotherUserIsNotReadForTheCaller() {
    // #610: the caller is who the server is bound to, never whoever the uri names. Reading
    // another user's uri as jordan renders nothing, even though that user's file exists.
    var other = MemoryResources.uriOf("acme", "alice", "MEMORY.md");
    assertThat(resources.read(other, "alice", null)).isPresent();
    assertThat(resources.read(other, "jordan", null)).isEmpty();
    assertThat(resources.read(other, "jordan", "planner")).isEmpty();
    assertThat(resources.read(MemoryResources.uriOf("acme", "jordan", "MEMORY.md"), "jordan", null))
        .isPresent();
  }

  @Test
  void aUriOutsideTheUsersProjectionReadsAsNothing() {
    assertThat(resources.read("memory://acme/jordan/nope.md", "jordan", null)).isEmpty();
    assertThat(resources.read("memory://other-tenant/jordan/MEMORY.md", "jordan", null)).isEmpty();
    assertThat(resources.read("https://example.com/MEMORY.md", "jordan", null)).isEmpty();
  }

  @Test
  void aReadOnlyScopeIsDeclaredSoAndRefusesWritesWithAMessage() {
    var jordan = Principal.user("jordan", "acme");
    memory.attach(jordan, MemoryScope.of("acme", "jordan"), AccessMode.READ_ONLY);

    assertThat(resources.list("jordan"))
        .allSatisfy(
            spec -> {
              assertThat(spec.writable()).isFalse();
              assertThat(spec.description()).contains("read-only");
            });
    var answer =
        new MemoryTools(memory, "acme")
            .tool("memory_store")
            .orElseThrow()
            .call(Map.of("text", "Jordan now prefers aisle seats.", "userId", "jordan"));
    assertThat(answer).startsWith("Not permitted");
    assertThat(
            resources
                .read(MemoryResources.uriOf("acme", "jordan", "MEMORY.md"), "jordan", null)
                .orElseThrow())
        .doesNotContain("aisle");
  }

  @Test
  void aStockMcpClientListsAndFetchesTheIndexAndATopicOverStdio() {
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var parameters =
        ServerParameters.builder(java)
            .args(
                "--add-modules=jdk.incubator.vector",
                "-cp",
                System.getProperty("java.class.path"),
                McpResourceServerMain.class.getName())
            .build();
    var transport = new StdioClientTransport(parameters, McpJsonDefaults.getMapper());
    try (var client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(60)).build()) {
      client.initialize();

      var listed = client.listResources().resources();
      assertThat(listed)
          .extracting(McpSchema.Resource::name)
          .contains("index.md", "MEMORY.md", "log.md");
      var topic =
          listed.stream()
              .filter(r -> !r.name().contains("/") && !r.name().equals("index.md"))
              .filter(r -> !r.name().equals("MEMORY.md") && !r.name().equals("log.md"))
              .findFirst()
              .orElseThrow();

      var index =
          client.readResource(
              McpSchema.ReadResourceRequest.builder(
                      MemoryResources.uriOf("acme", "jordan", "MEMORY.md"))
                  .build());
      var topicText =
          client.readResource(McpSchema.ReadResourceRequest.builder(topic.uri()).build());

      assertThat(text(index)).contains("Jordan prefers window seats.");
      assertThat(text(topicText)).startsWith("---\n").contains("memory.id: ");
      assertThat(topic.mimeType()).isEqualTo("text/markdown");
    }
  }

  private static String text(McpSchema.ReadResourceResult result) {
    return ((McpSchema.TextResourceContents) result.contents().getFirst()).text();
  }
}
