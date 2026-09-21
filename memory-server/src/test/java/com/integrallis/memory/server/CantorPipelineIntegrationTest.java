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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.mcp.StructuredMemoryTools;
import com.integrallis.memory.server.cantor.CantorModel;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;

class CantorPipelineIntegrationTest {
  @TempDir Path directory;
  private static final tools.jackson.databind.ObjectMapper JSON =
      StructuredServerIntegrationTest.JSON;
  private static final AtomicInteger EXTRACT = new AtomicInteger();
  private static final AtomicInteger MATCH = new AtomicInteger();
  private static final String[][] FACTS = {
    {"1. The author of Book is Ada.", "Book", "author", "Ada", "assert"},
    {"2. Correction: the author of Book is Bea.", "Book", "author", "Bea", "replace"},
    {"3. Bea is a citizen of Nation B.", "Bea", "citizenship", "Nation B", "assert"},
    {"4. The capital of Nation B is City B.", "Nation B", "capital", "City B", "assert"},
    {"5. City B is in Zone B.", "City B", "region", "Zone B", "assert"}
  };

  private static String text() {
    return String.join("\n", java.util.Arrays.stream(FACTS).map(f -> f[0]).toList());
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class OfflineModels {
    @Bean
    @Primary
    Embedder forbiddenEmbedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          throw new AssertionError("BM25 pipeline must never embed");
        }

        @Override
        public int dimension() {
          return 2;
        }
      };
    }

    @Bean
    @Primary
    CantorModel scriptedSemantics() {
      return (stage, input) ->
          switch (stage) {
            case "extract" -> {
              EXTRACT.incrementAndGet();
              var source = StructuredMemoryTools.object(input.get("source"));
              String text = (String) source.get("text");
              var claims = new ArrayList<Map<String, Object>>();
              for (var fact : FACTS) {
                int start = text.indexOf(fact[0]);
                claims.add(
                    Map.of(
                        "subject",
                        fact[1],
                        "relation",
                        fact[2],
                        "value",
                        fact[3],
                        "operation",
                        fact[4],
                        "start",
                        text.codePointCount(0, start),
                        "end",
                        text.codePointCount(0, start + fact[0].length())));
              }
              yield Map.of("claims", claims);
            }
            case "plan" ->
                Map.of(
                    "entity",
                    "Book",
                    "hops",
                    List.of(
                        Map.of("subquestion", "Who is the author of Book?", "property", "author"),
                        Map.of(
                            "subquestion",
                            "What is the citizenship of {answer}?",
                            "property",
                            "citizenship"),
                        Map.of(
                            "subquestion",
                            "What is the capital of {answer}?",
                            "property",
                            "capital"),
                        Map.of(
                            "subquestion",
                            "What is the region of {answer}?",
                            "property",
                            "region")));
            case "select" ->
                Map.of(
                    "relation",
                    List.of("author", "citizenship", "capital", "region")
                        .get(((Number) input.get("hop")).intValue() - 1));
            case "match" -> {
              MATCH.incrementAndGet();
              assertThat(input.toString())
                  .doesNotContain("source_document", "The author of Book is Ada.");
              var packet = StructuredMemoryTools.object(input.get("packet"));
              var supports = (List<?>) packet.get("current_support");
              assertThat(supports).hasSize(1);
              yield Map.of(
                  "status",
                  "answer",
                  "evidenceIds",
                  List.of(StructuredMemoryTools.object(supports.get(0)).get("id")));
            }
            default -> throw new AssertionError("Unplanned stage " + stage);
          };
    }
  }

  private Path config() throws Exception {
    var descriptors = new LinkedHashMap<String, Object>();
    for (var pair :
        List.of(
            List.of("Book", "author"),
            List.of("Bea", "citizenship"),
            List.of("Nation B", "capital"),
            List.of("City B", "region")))
      descriptors.put(
          pair.get(1),
          Map.of(
              "entityId",
              pair.get(0),
              "relationId",
              pair.get(1),
              "resourceId",
              "facts",
              "environment",
              "test"));
    var policies = new LinkedHashMap<String, Object>();
    descriptors
        .keySet()
        .forEach(
            key ->
                policies.put(
                    key,
                    Map.of(
                        "writers",
                        List.of("owner"),
                        "resolvers",
                        List.of("reviewer"),
                        "cardinality",
                        "one")));
    var file = directory.resolve("guarded.json");
    Files.writeString(
        file,
        JSON.writeValueAsString(
            Map.of(
                "dataDirectory",
                directory.resolve("data").toString(),
                "policies",
                policies,
                "contract",
                Map.of(
                    "version",
                    "cantor-guard-contract-v1",
                    "catalogVersion",
                    "integration-catalog",
                    "epoch",
                    "2026-01-01",
                    "dateAttestors",
                    List.of("owner"),
                    "descriptors",
                    descriptors),
                "credentials",
                List.of(
                    StructuredServerIntegrationTest.account(
                        StructuredServerIntegrationTest.OWNER, "owner")))));
    return file;
  }

  private ConfigurableApplicationContext boot(Path config) {
    return new SpringApplicationBuilder(MemoryServerApplication.class, OfflineModels.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--memory.server.index=brute",
            "--memory.server.structured.enabled=false",
            "--memory.server.guarded.enabled=true",
            "--memory.server.guarded.config=" + config,
            "--memory.server.cantor.enabled=true");
  }

  private HttpResponse<String> call(int port, String path, Object body, String token)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/cantor/" + path))
            .timeout(Duration.ofSeconds(15));
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body == null) request.GET();
    else
      request
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void sourceThroughDurableAdmissionBm25FourHopsAndRestartUsesOneActualServerPath()
      throws Exception {
    EXTRACT.set(0);
    MATCH.set(0);
    var config = config();
    var doc = new LinkedHashMap<String, Object>();
    doc.put("docId", "doc-1");
    doc.put("text", text());
    doc.put("recordedAt", 1);
    doc.put("validFrom", 1);
    doc.put("validTo", null);
    doc.put("resourceId", "facts");
    doc.put("environment", "test");
    var query =
        Map.<String, Object>of(
            "question",
            "Which zone contains the capital of the citizenship country of the author of Book?",
            "validAt",
            1,
            "knownAt",
            1,
            "resourceId",
            "facts",
            "environment",
            "test",
            "k",
            5,
            "candidateLimit",
            10,
            "maxHops",
            6);
    for (int run = 0; run < 2; run++) {
      try (var app = boot(config)) {
        int port = StructuredServerIntegrationTest.port(app);
        assertThat(call(port, "tenant/subject/documents", doc, null).statusCode()).isEqualTo(401);
        var capability =
            call(port, "tenant/subject/capabilities", null, StructuredServerIntegrationTest.OWNER);
        assertThat(capability.statusCode()).isEqualTo(200);
        assertThat(capability.body()).contains("cantor-integrated-v1", "alias_bm25", "classSha256");
        var capabilities = JSON.readTree(capability.body()).path("data");
        assertThat(capabilities.path("catalogSha256").asString()).matches("[a-f0-9]{64}");
        assertThat(Files.readString(directory.resolve("data/cantor-catalog.json")))
            .contains(capabilities.path("catalogSha256").asString());
        assertThat(capabilities.path("classSha256").size()).isEqualTo(14);
        assertThat(capability.body())
            .contains("com.integrallis.memory.server.cantor.SupersessionImpact");
        assertThat(capabilities.path("supersessionImpactPreview").asBoolean()).isTrue();
        // The ingesting configuration is part of what a run must be able to record.
        assertThat(capabilities.path("templateAuthority").asString()).isEqualTo("correcting");
        assertThat(capabilities.path("declaredWordings").asInt()).isZero();
        var admission =
            call(port, "tenant/subject/documents", doc, StructuredServerIntegrationTest.OWNER);
        assertThat(admission.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(admission.body()).path("data").path("status").asString())
            .isEqualTo("accepted");
        assertThat(EXTRACT.get()).isEqualTo(1);
        var response =
            call(port, "tenant/subject/answer", query, StructuredServerIntegrationTest.OWNER);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode result = JSON.readTree(response.body()).path("data");
        assertThat(result.path("status").asString()).isEqualTo("answer");
        assertThat(result.path("answer").asString()).isEqualTo("Zone B");
        assertThat(result.path("trace").size()).isEqualTo(4);
        assertThat(response.body())
            .contains("alias_bm25")
            .doesNotContain("source_document", "The author of Book is Ada.");
      }
    }
    assertThat(MATCH.get()).isEqualTo(8);
  }
}
