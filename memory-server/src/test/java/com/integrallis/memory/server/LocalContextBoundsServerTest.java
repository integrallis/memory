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

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * models#392 (owner decision 2026-12-30): {@code
 * memory.server.local-models.facts.max-context-length} and {@code
 * memory.server.local-models.summarizer.max-context-length}, each on and off, through a booted
 * server. The local-model seam records the bound each stage's load was given; the server opens the
 * facts stage and consolidation's summarizer, and {@code /api/v1/config} reports each bound and who
 * chose it. The real ModelJars route under that seam is LocalModelsContextBoundTest.
 */
class LocalContextBoundsServerTest {

  private static final String FACTS = "modeljars:org.example:stub-facts:1.0.0";
  private static final String SUMMARY = "modeljars:org.example:stub-summary:1.0.0";

  /** The bound each coordinate was opened with. */
  static final Map<String, Integer> OPENED_WITH = new ConcurrentHashMap<>();

  @BeforeEach
  void clear() {
    OPENED_WITH.clear();
  }

  @TestConfiguration
  public static class RecordingModels {
    @Bean
    @Primary
    LocalModels recordingLocalModels() {
      return new LocalModels() {
        @Override
        public ChatModel chat(String configured, int maxContextLength) {
          OPENED_WITH.put(configured, maxContextLength);
          return new ChatModel() {
            @Override
            public String id() {
              return configured;
            }

            @Override
            public String route() {
              return "modeljars/stub template=stub";
            }

            @Override
            public String complete(String system, String user, int maxTokens) {
              return "A summary.";
            }
          };
        }

        @Override
        public Reranker reranker(String configured) {
          throw new AssertionError("no reranker is configured in this test");
        }
      };
    }

    @Bean
    @Primary
    HostedModels failingHostedModels() {
      return LocalByDefaultTest.failingHosted();
    }
  }

  @Test
  void unsetEachStageOpensAtTheDefaultAndConfigSaysSo() throws Exception {
    try (var context = boot()) {
      assertThat(OPENED_WITH)
          .containsEntry(FACTS, LocalModels.CHAT_MAX_CONTEXT_LENGTH)
          .containsEntry(SUMMARY, LocalModels.CHAT_MAX_CONTEXT_LENGTH);
      var config = config(context);
      assertThat(config.path("factsMaxContextLength").asString()).isEqualTo("8192");
      assertThat(config.path("factsMaxContextLengthSource").asString()).isEqualTo("default");
      assertThat(config.path("summarizerMaxContextLength").asString()).isEqualTo("8192");
      assertThat(config.path("summarizerMaxContextLengthSource").asString()).isEqualTo("default");
    }
  }

  @Test
  void setEachStageOpensAtItsOwnBoundAndConfigSaysTheOperatorChoseIt() throws Exception {
    try (var context =
        boot(
            "--memory.server.local-models.facts.max-context-length=4096",
            "--memory.server.local-models.summarizer.max-context-length=16384")) {
      assertThat(OPENED_WITH).containsEntry(FACTS, 4096).containsEntry(SUMMARY, 16384);
      var config = config(context);
      assertThat(config.path("factsMaxContextLength").asString()).isEqualTo("4096");
      assertThat(config.path("factsMaxContextLengthSource").asString()).isEqualTo("operator");
      assertThat(config.path("summarizerMaxContextLength").asString()).isEqualTo("16384");
      assertThat(config.path("summarizerMaxContextLengthSource").asString()).isEqualTo("operator");
    }
  }

  @Test
  void settingOneStageLeavesTheOtherAtTheDefault() throws Exception {
    try (var context = boot("--memory.server.local-models.summarizer.max-context-length=2048")) {
      assertThat(OPENED_WITH)
          .containsEntry(FACTS, LocalModels.CHAT_MAX_CONTEXT_LENGTH)
          .containsEntry(SUMMARY, 2048);
      var config = config(context);
      assertThat(config.path("factsMaxContextLengthSource").asString()).isEqualTo("default");
      assertThat(config.path("summarizerMaxContextLengthSource").asString()).isEqualTo("operator");
    }
  }

  @Test
  void aBoundThatIsNotAPositiveNumberStopsTheServerNamingItsProperty() {
    for (var bad : List.of("0", "-1", "lots")) {
      assertThatThrownBy(
              () -> boot("--memory.server.local-models.facts.max-context-length=" + bad).close())
          .as(bad)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .rootCause()
          .hasMessageContaining(LocalContextBounds.FACTS_PROPERTY);
    }
  }

  private static ConfigurableApplicationContext boot(String... properties) {
    var args =
        new ArrayList<>(
            List.of(
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--memory.server.index=brute",
                "--memory.server.facts.enabled=true",
                "--memory.server.facts.model=" + FACTS,
                "--memory.server.consolidation.enabled=true",
                "--memory.server.summarizer.model=" + SUMMARY));
    args.addAll(List.of(properties));
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class,
            RecordingModels.class)
        .profiles("test")
        .run(args.toArray(String[]::new));
  }

  private static JsonNode config(ConfigurableApplicationContext context) throws Exception {
    var port = context.getEnvironment().getProperty("local.server.port");
    var token = context.getEnvironment().getProperty("memory.server.token");
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/config"))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build();
    try (var client = HttpClient.newHttpClient()) {
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).isEqualTo(200);
      return new ObjectMapper().readTree(response.body()).path("data");
    }
  }
}
