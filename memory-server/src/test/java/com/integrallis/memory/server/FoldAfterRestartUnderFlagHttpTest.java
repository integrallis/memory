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
 * #609 item 3b over HTTP, across a real restart on the same data directory: a compaction fold that
 * arrives before any write after a restart reaches the consolidation tiers under the {@code flag}
 * derived-source policy. Under {@code flag} the store's own cascade leaves the sections over the
 * folded episodes current (marked, not closed), so only the tier re-derives them; the tier is built
 * lazily, so after a restart the fold is the first thing to reach it (#566). No current section may
 * still condense a folded episode beside the summary that restates it.
 *
 * <p>The summariser is a toy that joins its inputs. The section size is two and the arc size is out
 * of reach.
 */
class FoldAfterRestartUnderFlagHttpTest {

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
            "--memory.server.derived.on-source-retired=flag");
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
  void aFoldBeforeAnyWriteAfterARestartLeavesNoSectionOverAFoldedEpisode() throws Exception {
    var data = temp.resolve("data");
    var user = "rr-fold-flag";
    var episodes = new ArrayList<String>();
    try (var app = boot(data)) {
      for (var text :
          List.of(
              "I moved to Lisbon last spring.",
              "I bought a red bike for commuting.",
              "I play chess on Fridays.",
              "I take the 8:10 train.")) {
        episodes.add(remember(app, user, text));
      }
      assertThat(condensed(app, user)).containsExactlyInAnyOrderElementsOf(episodes);
    }

    try (var app = boot(data)) {
      var report =
          data(
              send(
                  app,
                  "POST",
                  "/api/v1/memories/maintenance",
                  Map.of(
                      "userId", user,
                      "deduplicate", "false",
                      "consolidateType", "episodic",
                      "olderThanDays", "0",
                      "minimumToFold", "2")));
      assertThat(report.path("consolidation").path("folded").asInt())
          .as("episodes folded after the restart")
          .isEqualTo(episodes.size());

      assertThat(condensed(app, user))
          .as("sources of the current sections after a fold that followed a restart")
          .doesNotContainAnyElementsOf(episodes);
    }
  }
}
