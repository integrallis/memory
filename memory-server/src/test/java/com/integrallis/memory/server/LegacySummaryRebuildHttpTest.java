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
import com.integrallis.memory.api.inference.Summarizer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * #488 over HTTP, across a restart: a server consolidating with agent privacy off writes a section
 * restating two agents' records; restarted with agent privacy on, {@code POST
 * /api/v1/memories/consolidate/rebuild-legacy} retires it and each agent's tier summarises its own
 * records, so each agent recalls only its own; a second call retires and writes nothing. With
 * privacy off the route is a 409 and {@code /api/v1/config} says why.
 */
class LegacySummaryRebuildHttpTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final String TOKEN = "memory-server-test-token-0123456789abcdef";

  @TempDir Path temp;

  @TestConfiguration
  static class Verbatim {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[64];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 64)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> String.join("\n", texts);
    }
  }

  private static ConfigurableApplicationContext boot(Path data, boolean agentPrivate) {
    var all =
        new ArrayList<>(
            List.of(
                "--server.port=0",
                "--memory.server.index=brute",
                "--memory.server.data-dir=" + data,
                "--memory.server.consolidation.enabled=true",
                "--memory.server.consolidation.section-size=2",
                "--memory.server.consolidation.arc-size=50",
                "--memory.server.isolation.agent-private=" + agentPrivate));
    return new SpringApplicationBuilder(MemoryServerApplication.class, Verbatim.class)
        .profiles("test")
        .run(all.toArray(String[]::new));
  }

  private record Answer(int status, JsonNode body) {}

  private static Answer send(
      ConfigurableApplicationContext app, String method, String path, Object body)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Authorization", "Bearer " + TOKEN)
            .header("Content-Type", "application/json")
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
            .build();
    var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    return new Answer(response.statusCode(), JSON.readTree(response.body()));
  }

  private static void remember(ConfigurableApplicationContext app, String agent, String text)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", "team");
    body.put("agentId", agent);
    body.put("authority", "AGENT");
    body.put("memoryType", "episodic");
    body.put("text", text);
    assertThat(send(app, "POST", "/api/v1/memories", body).status()).isEqualTo(201);
  }

  private static List<String> sectionsRecalledBy(ConfigurableApplicationContext app, String agent)
      throws Exception {
    var answer =
        send(
            app,
            "POST",
            "/api/v1/memories/search",
            Map.of(
                "userId",
                "team",
                "agentId",
                agent,
                "query",
                "merger audit",
                "memoryType",
                "summary.section",
                "limit",
                20));
    assertThat(answer.status()).isEqualTo(200);
    var texts = new ArrayList<String>();
    answer.body().path("data").forEach(hit -> texts.add(hit.toString()));
    return texts;
  }

  private static Answer rebuild(ConfigurableApplicationContext app, String agent) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", "team");
    if (agent != null) {
      body.put("agentId", agent);
    }
    return send(app, "POST", "/api/v1/memories/consolidate/rebuild-legacy", body);
  }

  private static String config(ConfigurableApplicationContext app, String key) throws Exception {
    return send(app, "GET", "/api/v1/config", null).body().path("data").path(key).asString();
  }

  @Test
  void aRestartWithAgentPrivacyOnRebuildsTheMixedSectionPerAgent() throws Exception {
    var data = temp.resolve("data");
    try (var app = boot(data, false)) {
      remember(app, "alpha", "ALPHA merger codename is Bluebird.");
      remember(app, "beta", "BETA audit starts in May.");
      assertThat(sectionsRecalledBy(app, "alpha"))
          .as("with privacy off one section restates both agents")
          .anyMatch(t -> t.contains("ALPHA") && t.contains("BETA"));
      assertThat(config(app, "consolidationLegacyRebuild")).isEqualTo("off: agent privacy is off");
      var off = rebuild(app, null);
      assertThat(off.status()).isEqualTo(409);
      assertThat(off.body().toString()).contains("agent privacy is off");
    }
    try (var app = boot(data, true)) {
      assertThat(config(app, "consolidationLegacyRebuild")).isEqualTo("available");
      assertThat(rebuild(app, "alpha").status()).as("an agent may not ask").isEqualTo(403);

      var first = rebuild(app, null);
      assertThat(first.status()).isEqualTo(200);
      assertThat(first.body().path("data").path("retired")).hasSize(1);
      assertThat(first.body().path("data").path("derived")).hasSizeGreaterThanOrEqualTo(2);

      assertThat(sectionsRecalledBy(app, "alpha"))
          .anyMatch(t -> t.contains("ALPHA merger"))
          .noneMatch(t -> t.contains("BETA"));
      assertThat(sectionsRecalledBy(app, "beta"))
          .anyMatch(t -> t.contains("BETA audit"))
          .noneMatch(t -> t.contains("ALPHA"));

      var second = rebuild(app, null);
      assertThat(second.status()).isEqualTo(200);
      assertThat(second.body().path("data").path("retired")).isEmpty();
      assertThat(second.body().path("data").path("derived")).isEmpty();
    }
  }
}
