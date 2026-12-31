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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import com.integrallis.memory.inference.ChatReplay;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Chat replay through the server, over real HTTP (test infrastructure, never on by default): with
 * {@code memory.server.testing.chat-replay.mode=record} a local stage's completions are written to
 * a fixture as they are served; with {@code replay} they are served from it without the model being
 * opened, and a prompt nobody recorded fails loudly. Either mode is refused unless {@code
 * memory.server.testing.enabled=true}, and {@code /api/v1/config} reports all of it.
 *
 * <p>The live model is a stand-in that names an artifact (as {@code LocalChatModel} does from its
 * ModelJars qualification) so the record path runs without weights; the real-model round trip is
 * memory-inference's {@code RealModelRecordTest} and memory-e2e scenario 90.
 */
class ChatReplayServerTest {

  static final String MODEL = "modeljars:org.example:replay-chat:1.0.0";
  private static final String TOKEN = "memory-server-test-token-0123456789abcdef";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  /** Calls the stand-in live model answered; replay must leave it unchanged. */
  static final AtomicInteger LIVE_CALLS = new AtomicInteger();

  /** Models the stand-in was asked to open. */
  static final List<String> OPENED = new ArrayList<>();

  @TempDir Path temp;

  @BeforeEach
  void reset() {
    LIVE_CALLS.set(0);
    OPENED.clear();
  }

  /** A toy embedder and a live chat model that answers one claim per document. */
  public static class Inference {
    @Bean
    Embedder embedder() {
      return new Embedder() {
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
    }

    @Bean
    @Primary
    LocalModels liveStandIn() {
      return new LocalModels() {
        @Override
        public ChatModel chat(String configured, int maxContextLength) {
          synchronized (OPENED) {
            OPENED.add(configured);
          }
          return new StandIn(configured);
        }

        @Override
        public Reranker reranker(String configured) {
          throw new AssertionError("no reranker is configured in this test");
        }
      };
    }
  }

  /** Names its artifact as a local ModelJars model does, so it can be recorded. */
  static final class StandIn implements ChatReplay.Recordable {
    private final String configured;

    StandIn(String configured) {
      this.configured = configured;
    }

    @Override
    public String id() {
      return configured;
    }

    @Override
    public ChatReplay.Provenance provenance() {
      return new ChatReplay.Provenance(
          configured.substring("modeljars:".length()), "c".repeat(64), "stand-in", "plain");
    }

    @Override
    public String complete(String system, String user, int maxTokens) {
      LIVE_CALLS.incrementAndGet();
      return "Ada Lovelace|works-at|one|Initech|" + user.strip();
    }
  }

  private static ConfigurableApplicationContext boot(String... properties) {
    var args = new ArrayList<String>();
    args.add("--server.port=0");
    args.add("--memory.server.index=brute");
    args.add("--memory.server.facts.enabled=true");
    args.add("--memory.server.facts.model=" + MODEL);
    for (var p : properties) {
      args.add("--" + p);
    }
    return new SpringApplicationBuilder(MemoryServerApplication.class, Inference.class)
        .profiles("test")
        .run(args.toArray(String[]::new));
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
    return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> remember(ConfigurableApplicationContext app, String text)
      throws Exception {
    return send(
        app,
        "POST",
        "/api/v1/memories",
        Map.of("userId", "ada", "memoryType", "semantic", "text", text, "authority", "HUMAN"));
  }

  private static JsonNode config(ConfigurableApplicationContext app) throws Exception {
    return JSON.readTree(send(app, "GET", "/api/v1/config", null).body()).path("data");
  }

  @Test
  void recordThenReplayServesTheRecordedCompletionWithoutOpeningTheModel() throws Exception {
    var fixtures = temp.resolve("fixtures");
    try (var app =
        boot(
            "memory.server.testing.enabled=true",
            "memory.server.testing.chat-replay.mode=record",
            "memory.server.testing.chat-replay.dir=" + fixtures)) {
      var stored = remember(app, "Ada works at Initech.");
      assertThat(stored.statusCode()).isEqualTo(201);
      assertThat(
              JSON.readTree(stored.body()).path("data").path("metadata").path("subject").asText())
          .isEqualTo("ada-lovelace");
      var config = config(app);
      assertThat(config.path("testing").asText()).isEqualTo("true");
      assertThat(config.path("chatReplay").asText()).isEqualTo("record");
      assertThat(config.path("chatReplayDir").asText()).isEqualTo(fixtures.toString());
      assertThat(config.path("chatReplayRecorded").asText()).isEqualTo("1");
      assertThat(config.path("chatReplayServed").asText()).isEqualTo("0");
      assertThat(config.path("factsRoute").asText()).startsWith("record ");
    }
    assertThat(LIVE_CALLS).hasValue(1);
    assertThat(Files.list(fixtures).toList())
        .extracting(p -> p.getFileName().toString())
        .containsExactly("org.example_replay-chat_1.0.0.json");

    OPENED.clear();
    try (var app =
        boot(
            "memory.server.testing.enabled=true",
            "memory.server.testing.chat-replay.mode=replay",
            "memory.server.testing.chat-replay.dir=" + fixtures)) {
      var stored = remember(app, "Ada works at Initech.");
      assertThat(stored.statusCode()).isEqualTo(201);
      assertThat(
              JSON.readTree(stored.body()).path("data").path("metadata").path("subject").asText())
          .isEqualTo("ada-lovelace");
      var config = config(app);
      assertThat(config.path("chatReplay").asText()).isEqualTo("replay");
      assertThat(config.path("chatReplayServed").asText()).isEqualTo("1");
      assertThat(config.path("chatReplayMisses").asText()).isEqualTo("0");
      assertThat(config.path("chatReplayFixtures").asText())
          .isEqualTo("org.example_replay-chat_1.0.0.json");
      assertThat(config.path("factsRoute").asText()).startsWith("replay modeljars/stand-in");
    }
    assertThat(LIVE_CALLS).as("replay never reached the live model").hasValue(1);
    assertThat(OPENED).as("replay never opened the live model").isEmpty();
  }

  @Test
  void aPromptNobodyRecordedIsALoudFailureNotASilentWholeTextStore() throws Exception {
    var fixtures = temp.resolve("fixtures");
    try (var app =
        boot(
            "memory.server.testing.enabled=true",
            "memory.server.testing.chat-replay.mode=record",
            "memory.server.testing.chat-replay.dir=" + fixtures)) {
      assertThat(remember(app, "Ada works at Initech.").statusCode()).isEqualTo(201);
    }
    try (var app =
        boot(
            "memory.server.testing.enabled=true",
            "memory.server.testing.chat-replay.mode=replay",
            "memory.server.testing.chat-replay.dir=" + fixtures,
            "memory.facts.fail-on-error=true")) {
      assertThat(remember(app, "Grace works at Univac.").statusCode()).isEqualTo(500);
      assertThat(config(app).path("chatReplayMisses").asText()).isEqualTo("1");
    }
  }

  @Test
  void replayIsRefusedUnlessTheTestOnlySwitchIsOn() {
    assertThatThrownBy(
            () ->
                boot(
                        "memory.server.testing.chat-replay.mode=replay",
                        "memory.server.testing.chat-replay.dir=" + temp)
                    .close())
        .hasStackTraceContaining("memory.server.testing.enabled");
    assertThatThrownBy(
            () ->
                boot(
                        "memory.server.testing.enabled=true",
                        "memory.server.testing.chat-replay.mode=replay")
                    .close())
        .hasStackTraceContaining("memory.server.testing.chat-replay.dir");
  }

  @Test
  void offByDefaultAndReportedAsOff() throws Exception {
    try (var app = boot()) {
      var config = config(app);
      assertThat(config.path("testing").asText()).isEqualTo("false");
      assertThat(config.path("chatReplay").asText()).isEqualTo("off");
      assertThat(config.path("chatReplayDir").asText()).isEmpty();
      assertThat(remember(app, "Ada works at Initech.").statusCode()).isEqualTo(201);
      assertThat(config(app).path("factsRoute").asText()).doesNotStartWith("replay");
    }
    assertThat(LIVE_CALLS).as("off: the live model answered").hasValue(1);
  }
}
