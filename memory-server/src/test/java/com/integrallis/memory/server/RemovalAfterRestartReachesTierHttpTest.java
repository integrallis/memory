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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * #566 over HTTP, across a real restart on the same data directory: consolidation tiers are built
 * lazily, so after a restart no tier exists until something reaches it. A removal that arrives
 * before any write in the segment (a {@code DELETE}, a forgotten session turn, a deduplication or a
 * maintenance retirement, #567) must still re-derive the sections that condensed what it removed,
 * and no source may be left in more than one current section.
 *
 * <p>The summariser is a toy that joins its inputs, so a section's text is exactly what reached the
 * tier. The section size is two and the arc size is out of reach. The derived-source policy is
 * {@code retire-exclusive}, so forgetting a promoted turn retires the episode promoted from it.
 */
class RemovalAfterRestartReachesTierHttpTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final String TOKEN = "memory-server-test-token-0123456789abcdef";

  @TempDir Path temp;

  /** A bag-of-words embedder and a summariser that joins its inputs. */
  @Configuration(proxyBeanMethods = false)
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[64];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              v[Math.floorMod(word.hashCode(), 64)] += 1;
            }
          }
          return v;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> "SUMMARY<" + String.join(" | ", texts) + ">";
    }
  }

  private static ConfigurableApplicationContext boot(Path data) {
    return new SpringApplicationBuilder(MemoryServerApplication.class, Toys.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--memory.server.index=brute",
            "--memory.server.data-dir=" + data,
            "--memory.server.consolidation.enabled=true",
            "--memory.server.consolidation.section-size=2",
            "--memory.server.consolidation.arc-size=50",
            "--memory.server.facts.enabled=false",
            "--memory.server.derived.on-source-retired=retire-exclusive");
  }

  private static HttpResponse<String> send(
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
    assertThat(response.statusCode())
        .as("%s %s answered %s", method, path, response.body())
        .isBetween(200, 299);
    return response;
  }

  private static JsonNode data(HttpResponse<String> response) {
    return JSON.readTree(response.body()).path("data");
  }

  private static String q(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String remember(ConfigurableApplicationContext app, String user, String text)
      throws Exception {
    return data(send(
            app,
            "POST",
            "/api/v1/memories",
            Map.of("userId", user, "memoryType", "episodic", "authority", "HUMAN", "text", text)))
        .path("id")
        .asString();
  }

  /** The user's current records. */
  private static List<JsonNode> current(ConfigurableApplicationContext app, String user)
      throws Exception {
    var now = q(Instant.now().toString());
    var out = new ArrayList<JsonNode>();
    data(send(
            app,
            "GET",
            "/api/v1/records?userId=" + q(user) + "&validAt=" + now + "&knownAt=" + now,
            null))
        .forEach(out::add);
    return out;
  }

  /** The current {@code summary.section} records of the user's segment. */
  private static List<JsonNode> sections(ConfigurableApplicationContext app, String user)
      throws Exception {
    return current(app, user).stream()
        .filter(r -> "summary.section".equals(r.path("memoryType").asString()))
        .toList();
  }

  private static List<String> sectionTexts(ConfigurableApplicationContext app, String user)
      throws Exception {
    return sections(app, user).stream().map(r -> r.path("text").asString()).toList();
  }

  /** Every source id the current sections condense, once per section that condenses it. */
  private static List<String> condensed(ConfigurableApplicationContext app, String user)
      throws Exception {
    var out = new ArrayList<String>();
    for (var section : sections(app, user)) {
      out.addAll(List.of(section.path("metadata").path("derivedFrom").asString().split(",")));
    }
    return out;
  }

  @Test
  void aRemovalBeforeAnyWriteAfterARestartReachesTheTiers() throws Exception {
    var data = temp.resolve("data");
    String deleted;
    String copy;
    try (var app = boot(data)) {
      // A DELETE target: two episodes make one section.
      deleted = remember(app, "rr-delete", "I moved to Lisbon last spring.");
      remember(app, "rr-delete", "I bought a red bike for commuting.");
      assertThat(sectionTexts(app, "rr-delete")).singleElement().asString().contains("Lisbon");

      // A forgotten turn: two promoted episodes make one section.
      for (var text : List.of("I moved to Lisbon last spring.", "I play chess on Fridays.")) {
        send(
            app,
            "POST",
            "/api/v1/sessions/s1/messages",
            Map.of("userId", "rr-turn", "role", "user", "content", text));
      }
      send(app, "POST", "/api/v1/sessions/s1/promote?userId=rr-turn", null);
      assertThat(sectionTexts(app, "rr-turn")).singleElement().asString().contains("Lisbon");

      // A deduplication (#567): two restatements make one section.
      remember(app, "rr-dedup", "I moved to Lisbon last spring.");
      copy = remember(app, "rr-dedup", "I moved to Lisbon, last spring!");
      assertThat(condensed(app, "rr-dedup")).contains(copy);

      // A maintenance retirement (#567): an episode stale since 2000 and another make a section.
      data(
          send(
              app,
              "POST",
              "/api/v1/memories",
              Map.of(
                  "userId",
                  "rr-stale",
                  "memoryType",
                  "episodic",
                  "authority",
                  "HUMAN",
                  "text",
                  "I moved to Lisbon last spring.",
                  "staleAfter",
                  "2000-01-01")));
      remember(app, "rr-stale", "I bought a red bike for commuting.");
      assertThat(sectionTexts(app, "rr-stale")).singleElement().asString().contains("Lisbon");
    }

    try (var app = boot(data)) {
      send(app, "DELETE", "/api/v1/memories/episodic/" + deleted + "?userId=rr-delete", null);
      var turn =
          data(send(app, "GET", "/api/v1/sessions/s1?userId=rr-turn", null))
              .path("messages")
              .get(0)
              .path("id")
              .asString();
      send(app, "DELETE", "/api/v1/sessions/s1/messages/" + turn + "?userId=rr-turn", null);
      send(
          app,
          "POST",
          "/api/v1/memories/maintenance",
          Map.of("userId", "rr-dedup", "deduplicate", "true"));
      send(
          app,
          "POST",
          "/api/v1/memories/maintenance",
          Map.of("userId", "rr-stale", "deduplicate", "false"));

      var soft = new SoftAssertions();
      soft.assertThat(sectionTexts(app, "rr-delete"))
          .as("sections after a DELETE that followed a restart")
          .noneMatch(text -> text.contains("Lisbon"));
      soft.assertThat(sectionTexts(app, "rr-turn"))
          .as("sections after forgetting a turn after a restart")
          .noneMatch(text -> text.contains("Lisbon"));
      var dedup = condensed(app, "rr-dedup");
      soft.assertThat(dedup)
          .as("sources of the current sections after deduplicating after a restart")
          .doesNotContain(copy)
          .doesNotHaveDuplicates()
          .hasSize(1);
      soft.assertThat(sectionTexts(app, "rr-stale"))
          .as("sections after maintenance retired a stale episode after a restart")
          .noneMatch(text -> text.contains("Lisbon"));
      soft.assertAll();
    }
  }
}
