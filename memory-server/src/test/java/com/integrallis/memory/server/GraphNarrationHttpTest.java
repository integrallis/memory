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
import com.integrallis.memory.api.inference.FactExtractor;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Real HTTP admission, native graph expansion and bounded response pagination; no model calls. */
class GraphNarrationHttpTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String QUERY = "Where does the spouse of Aster live?";

  @TestConfiguration
  public static class Inference {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return text.contains("Aster") ? new float[] {1, 0} : new float[] {0, 1};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };
    }

    @Bean
    @org.springframework.context.annotation.Primary
    FactExtractor scriptedFactExtractor() {
      return text ->
          switch (text) {
            case "Aster is married to Bell." ->
                List.of(FactExtractor.Fact.single("aster", "spouse", "Bell", text));
            case "Bell lives in Cove." ->
                List.of(FactExtractor.Fact.single("bell", "residence", "Cove", text));
            default -> List.of();
          };
    }
  }

  private static ConfigurableApplicationContext boot(int hops) {
    return new SpringApplicationBuilder(MemoryServerApplication.class, Inference.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--memory.server.index=brute",
            "--memory.server.retrieval.graph-hops=" + hops,
            "--memory.server.retrieval.narrate-expansion=true",
            "--memory.server.retrieval.recency=off");
  }

  private static JsonNode call(
      ConfigurableApplicationContext app,
      String suffix,
      Map<String, Object> body,
      int expectedStatus)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/memories" + suffix))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            // #187: the API token, as every client sends it.
            .header(
                "Authorization",
                "Bearer " + app.getEnvironment().getRequiredProperty("memory.server.token"))
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Authored.body(body))))
            .build();
    try (var client = HttpClient.newHttpClient()) {
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(expectedStatus);
      return JSON.readTree(response.body()).path("data");
    }
  }

  private static void store(ConfigurableApplicationContext app, String text) throws Exception {
    call(
        app,
        "",
        Map.of(
            "text",
            text,
            "userId",
            "graph-user",
            "namespace",
            "graph-test",
            "memoryType",
            "semantic"),
        201);
  }

  private static JsonNode search(ConfigurableApplicationContext app, int limit, int offset)
      throws Exception {
    return search(app, limit, offset, false);
  }

  private static JsonNode search(
      ConfigurableApplicationContext app, int limit, int offset, boolean multi) throws Exception {
    var request = new java.util.LinkedHashMap<String, Object>();
    request.put("query", QUERY);
    request.put("userId", "graph-user");
    request.put("namespace", "graph-test");
    request.put("limit", limit);
    request.put("offset", offset);
    if (multi) request.put("scopes", List.of("graph-user", "graph-extra"));
    return call(app, "/search", request, 200);
  }

  private static List<String> ids(JsonNode data) {
    var result = new ArrayList<String>();
    data.forEach(row -> result.add(row.path("id").asString()));
    return result;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void fullPagesKeepTheWalkEvidenceWithinTheRequestedLimit(boolean multi) throws Exception {
    try (var app = boot(3)) {
      store(app, "Aster is married to Bell.");
      store(app, "Bell lives in Cove.");
      for (int i = 0; i < 40; i++) store(app, "Aster writes unrelated note number " + i + ".");
      for (int limit : List.of(1, 2, 40)) {
        var page = search(app, limit, 0, multi);
        assertThat(page.size()).isEqualTo(limit);
        assertThat(page.get(limit - 1).path("id").asString()).startsWith("walk:");
        assertThat(page.get(limit - 1).path("text").asString()).contains("Cove");
        assertThat(ids(page).stream().filter(id -> id.startsWith("walk:")).count()).isEqualTo(1);
      }
      var first = search(app, 2, 0, multi);
      var offset = search(app, 2, 1, multi);
      assertThat(offset.size()).isEqualTo(2);
      assertThat(offset.get(1).path("id").asString()).startsWith("walk:");
      assertThat(offset.get(0).path("id").asString())
          .isNotEqualTo(first.get(0).path("id").asString());
      assertThat(search(app, 2, 100, multi).isEmpty()).isTrue();
    }
  }

  @Test
  void ordinaryPaginationIsUnchangedWhenThereIsNoWalkNarration() throws Exception {
    try (var app = boot(0)) {
      for (int i = 0; i < 4; i++) store(app, "Aster writes unrelated note number " + i + ".");
      var all = ids(search(app, 4, 0));
      assertThat(all).hasSize(4);
      assertThat(ids(search(app, 2, 0))).isEqualTo(all.subList(0, 2));
      assertThat(ids(search(app, 2, 2))).isEqualTo(all.subList(2, 4));
      assertThat(search(app, 2, 4).isEmpty()).isTrue();
    }
  }
}
