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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The {@code mcp} step's plumbing without a model: the command line it starts memory-mcp-server
 * with, and how a tool's answer becomes the response a scenario reads. The tool call itself runs in
 * scenario 93, against the real launcher and the server's data directory.
 */
class McpStepTest {

  private final McpStep step = new McpStep(Path.of("/opt/memory-mcp-server"));

  @Test
  void theCommandNamesTenantUserDataDirectoryAndTheOptions() throws Exception {
    var args =
        ServerClient.JSON.readTree(
            "{\"user\": \"dana\", \"tenant\": \"acme\", \"tool\": \"memory_search\","
                + " \"embedder\": \"org.x:e:1\", \"readOnly\": true}");

    assertThat(step.command(args, Path.of("/data")))
        .containsExactly(
            "--tenant",
            "acme",
            "--user",
            "dana",
            "--data-dir",
            "/data",
            "--embedder",
            "org.x:e:1",
            "--read-only");
  }

  @Test
  void viaHttpItCallsTheServersEndpointForTheUserAndTenant() throws Exception {
    assertThat(
            McpStep.endpoint(
                ServerClient.JSON.readTree(
                    "{\"user\": \"dana c\", \"tenant\": \"acme\", \"via\": \"http\"}")))
        .isEqualTo("/api/v1/mcp?userId=dana+c&namespace=acme");
    assertThat(McpStep.endpoint(ServerClient.JSON.readTree("{\"user\": \"dana\"}")))
        .isEqualTo("/api/v1/mcp?userId=dana");
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                McpStep.endpoint(
                    ServerClient.JSON.readTree("{\"user\": \"dana\", \"readOnly\": true}")))
        .withMessageContaining("readOnly");
  }

  @Test
  void theTenantDefaultsToTheRestNamespaceDefault() throws Exception {
    var args = ServerClient.JSON.readTree("{\"user\": \"dana\", \"tool\": \"memory_store\"}");

    assertThat(step.command(args, Path.of("/data")))
        .containsExactly("--tenant", "default", "--user", "dana", "--data-dir", "/data");
  }

  @Test
  void viaTheCommandLineItRunsMemoryMcpOnTheStore() throws Exception {
    var args =
        ServerClient.JSON.readTree(
            "{\"user\": \"dana\", \"tool\": \"memory_search\", \"readOnly\": true, \"via\": \"cli\"}");

    assertThat(new McpStep(Path.of("/opt/memory"), true).command(args, Path.of("/data")))
        .containsExactly(
            "--store", "/data", "--tenant", "default", "--user", "dana", "mcp", "--read-only");
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new McpStep(Path.of("/opt/memory"), true)
                    .command(
                        ServerClient.JSON.readTree(
                            "{\"user\": \"dana\", \"embedder\": \"org.x:e:1\"}"),
                        Path.of("/data")))
        .withMessageContaining("embedder");
  }

  @Test
  void aStepWithoutAUserIsRefused() throws Exception {
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                step.command(
                    ServerClient.JSON.readTree("{\"tool\": \"memory_store\"}"), Path.of("/d")))
        .withMessageContaining("user");
  }

  @Test
  void aToolErrorIsStatusOneAndTheTextAndToolsAreTheBody() {
    var refused = McpStep.response(true, "Not permitted", List.of("memory_store", "memory_search"));
    assertThat(refused.status()).isEqualTo(1);
    assertThat(refused.body().path("isError").asBoolean()).isTrue();
    assertThat(refused.body().path("text").asText()).isEqualTo("Not permitted");
    assertThat(refused.body().path("tools").get(1).asText()).isEqualTo("memory_search");

    assertThat(McpStep.response(false, "Stored memory mem-1", List.of()).status()).isZero();
  }
}
