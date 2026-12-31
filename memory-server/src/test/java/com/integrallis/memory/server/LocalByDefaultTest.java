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

import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.inference.ChatModel;
import com.integrallis.memory.server.consolidation.ConsolidationService;
import com.integrallis.memory.server.consolidation.LocalSummarizer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Local models are the default and hosted models an explicit opt-in (#201).
 *
 * <p>Every stage is switched on with no model setting, and each must open its local default through
 * {@link LocalModels} (a stub here, so no weights load) and construct no hosted client. The guard
 * is {@link HostedModels#constructed()}, counted by the hosted clients' own constructors, so a code
 * path that bypassed the {@link HostedModels} seam and built a client directly still fails it. The
 * application is booted by hand rather than through a cached test context, so the count before and
 * after brackets exactly this boot.
 */
class LocalByDefaultTest {

  static final List<String> OPENED = new CopyOnWriteArrayList<>();

  /** When set, every local chat call fails, as a local model that cannot answer does. */
  static volatile boolean localChatFails;

  /** When set, opening any local model fails, as a model whose weights cannot load does (#680). */
  static volatile boolean localOpenFails;

  /** Every request that reached the hosted seam, recorded before it fails the test (#680). */
  static final List<String> HOSTED_ASKED = new CopyOnWriteArrayList<>();

  /** A stub for every local model, and a hosted seam that fails the test if it is reached. */
  @TestConfiguration
  public static class LocalStubs {

    @Bean
    @Primary
    LocalModels localStubModels() {
      return stubLocalModels();
    }

    @Bean
    @Primary
    HostedModels failingHostedModels() {
      return failingHosted();
    }
  }

  static LocalModels stubLocalModels() {
    return new LocalModels() {
      @Override
      public ChatModel chat(String configured, int maxContextLength) {
        OPENED.add(configured);
        failToOpen(configured);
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
            if (localChatFails) {
              throw new IllegalStateException("local model unavailable");
            }
            return "Ada | employer | one | Initech | Ada works at Initech.";
          }
        };
      }

      @Override
      public Reranker reranker(String configured) {
        OPENED.add(configured);
        failToOpen(configured);
        return (query, documents) ->
            java.util.stream.IntStream.range(0, documents.size()).boxed().toList();
      }
    };
  }

  private static void failToOpen(String configured) {
    if (localOpenFails) {
      throw new IllegalStateException("local model failed to open: " + configured);
    }
  }

  static HostedModels failingHosted() {
    return new HostedModels() {
      @Override
      public FactExtractor factExtractor(String model, PredicateResolver resolver) {
        HOSTED_ASKED.add("extractor " + model);
        throw new AssertionError("a hosted extractor was requested for " + model);
      }

      @Override
      public Summarizer summarizer(String model) {
        HOSTED_ASKED.add("summarizer " + model);
        throw new AssertionError("a hosted summarizer was requested for " + model);
      }

      @Override
      public Reranker reranker(String model) {
        HOSTED_ASKED.add("reranker " + model);
        throw new AssertionError("a hosted reranker was requested for " + model);
      }
    };
  }

  @BeforeEach
  void reset() {
    OPENED.clear();
    HOSTED_ASKED.clear();
    localChatFails = false;
    localOpenFails = false;
  }

  private static ConfigurableApplicationContext boot(String... properties) {
    var args = new java.util.ArrayList<>(List.of("--server.port=0", "--server.address=127.0.0.1"));
    args.add("--memory.server.index=brute");
    args.addAll(List.of(properties));
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class,
            LocalStubs.class)
        .profiles("test")
        .run(args.toArray(String[]::new));
  }

  private static HttpResponse<String> send(
      ConfigurableApplicationContext context, String method, String path, String body)
      throws Exception {
    var port = context.getEnvironment().getProperty("local.server.port");
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiToken(context))
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body))
            .build();
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  /** The API token the booted server requires on every /api route (#187). */
  private static String apiToken(ConfigurableApplicationContext context) {
    return java.util.Objects.requireNonNull(
        context.getEnvironment().getProperty("memory.server.token"), "memory.server.token");
  }

  private static JsonNode config(ConfigurableApplicationContext context) throws Exception {
    return new ObjectMapper()
        .readTree(send(context, "GET", "/api/v1/config", null).body())
        .path("data");
  }

  @Test
  void factsSwitchedOnWithNoModelRunsTheLocalDefaultAndConstructsNoHostedClient() throws Exception {
    var before = HostedModels.constructed();
    try (var context = boot("--memory.server.facts.enabled=true")) {
      assertThat(OPENED).containsExactly(StageModels.DEFAULT_FACTS);

      var stored =
          send(
              context,
              "POST",
              "/api/v1/memories",
              "{\"text\":\"Ada works at Initech.\",\"memoryType\":\"semantic\","
                  + "\"userId\":\"u\",\"authority\":\"AGENT\"}");
      assertThat(stored.statusCode()).isEqualTo(201);

      var config = config(context);
      assertThat(config.path("factsModel").asString()).isEqualTo(StageModels.DEFAULT_FACTS);
      assertThat(config.path("factsModelResolved").asString()).isEqualTo(StageModels.DEFAULT_FACTS);
      assertThat(config.path("factsRoute").asString()).isEqualTo("modeljars/stub template=stub");
      assertThat(config.path("factsCalls").asString()).isEqualTo("1");
      assertThat(config.path("factsEvidence").asString())
          .isEqualTo("measured " + StageModels.FACTS_EVIDENCE);
    }
    assertThat(HostedModels.constructed())
        .as("hosted clients constructed while facts ran on its default")
        .isEqualTo(before);
  }

  /**
   * #394: hosted extraction is an explicit opt-in through {@code memory.server.facts.model}, and a
   * local extractor that fails never falls back to a hosted one. Which extractor runs is decided
   * once, in {@code MemoryServerConfig.factExtractor}: a local model gets a {@code
   * LocalFactExtractor} and nothing else, and only a model named with a provider prefix reaches
   * {@link HostedModels}. Both answers to a failed call are covered: extract nothing, or (with
   * {@code memory.facts.fail-on-error}) refuse the write.
   */
  @Test
  void aFailingLocalExtractorNeverReachesAHostedProvider() throws Exception {
    for (var failOnError : List.of(false, true)) {
      OPENED.clear();
      localChatFails = true;
      var before = HostedModels.constructed();
      try (var context =
          boot(
              "--memory.server.facts.enabled=true",
              "--memory.server.facts.model=" + StageModels.DEFAULT_FACTS,
              "--memory.facts.fail-on-error=" + failOnError)) {
        var stored =
            send(
                context,
                "POST",
                "/api/v1/memories",
                "{\"text\":\"Ada works at Initech.\",\"memoryType\":\"semantic\","
                    + "\"userId\":\"u\",\"authority\":\"AGENT\"}");
        if (failOnError) {
          assertThat(stored.statusCode()).as("fail-on-error refuses the write").isNotEqualTo(201);
        } else {
          assertThat(stored.statusCode()).isEqualTo(201);
        }
        var config = config(context);
        assertThat(config.path("factsRoute").asString()).isEqualTo("modeljars/stub template=stub");
        assertThat(config.path("factsCalls").asString())
            .as("the local extractor was called and failed")
            .isEqualTo("1");
        assertThat(OPENED).containsExactly(StageModels.DEFAULT_FACTS);
      }
      assertThat(HostedModels.constructed())
          .as(
              "hosted clients constructed after local extraction failed (fail-on-error=%s)",
              failOnError)
          .isEqualTo(before);
    }
  }

  /**
   * #680: a local fact model that fails to open stops the boot with its own failure; the hosted
   * seam is never asked, and no hosted client is constructed. Hosted keys are in the test JVM's
   * environment, so a fallback gated on one would run here.
   */
  @Test
  void aLocalFactModelThatFailsToOpenStopsTheBootAndNeverReachesAHostedProvider() {
    localOpenFails = true;
    var before = HostedModels.constructed();
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> boot("--memory.server.facts.enabled=true").close())
        .rootCause()
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("local model failed to open: " + StageModels.DEFAULT_FACTS);
    assertThat(OPENED).containsExactly(StageModels.DEFAULT_FACTS);
    assertThat(HOSTED_ASKED).as("requests that reached the hosted seam").isEmpty();
    assertThat(HostedModels.constructed())
        .as("hosted clients constructed after the local fact model failed to open")
        .isEqualTo(before);
  }

  /**
   * #680, the summarizer and reranker stages: their factory methods and consolidation's fallback,
   * driven directly as the default-configuration test drives them, each fail with the local model's
   * own failure and never ask the hosted seam.
   */
  @Test
  void aLocalSummarizerOrRerankerThatFailsToOpenNeverReachesAHostedProvider() {
    localOpenFails = true;
    var before = HostedModels.constructed();
    var defaults = StageModels.defaults();
    var wiring = new MemoryServerConfig();
    var local = stubLocalModels();
    var hosted = failingHosted();
    var none = new StaticListableBeanFactory();
    var failures =
        java.util.Map.<String, org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
            "summarizerFor",
            () ->
                MemoryServerConfig.summarizerFor(
                    defaults.summarizer(), LocalContextBounds.defaults(), local, hosted),
            "summarizer bean",
            () -> wiring.summarizer(defaults, LocalContextBounds.defaults(), local, hosted),
            "reranker bean",
            () -> wiring.reranker(defaults, local, hosted),
            "consolidation fallback",
            () ->
                new ConsolidationService(
                    none.getBeanProvider(com.integrallis.memory.facade.Memory.class),
                    none.getBeanProvider(Summarizer.class),
                    true,
                    8,
                    6,
                    "arrival",
                    "",
                    defaults,
                    LocalContextBounds.defaults(),
                    local,
                    hosted));
    failures.forEach(
        (path, call) ->
            org.assertj.core.api.Assertions.assertThatThrownBy(call)
                .as(path)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("local model failed to open: "));
    assertThat(HOSTED_ASKED).as("requests that reached the hosted seam").isEmpty();
    assertThat(HostedModels.constructed())
        .as("hosted clients constructed after a local model failed to open")
        .isEqualTo(before);
  }

  @Test
  void theDefaultConfigurationConstructsNoHostedClientOnAnyPath() throws Exception {
    var before = HostedModels.constructed();
    try (var context = boot()) {
      var config = config(context);
      assertThat(config.path("factsRoute").asString()).isEqualTo("modeljars (off)");
      assertThat(config.path("summarizerRoute").asString()).isEqualTo("modeljars (off)");
      assertThat(config.path("rerankRoute").asString()).isEqualTo("modeljars (off)");
    }
    // The summarizer and reranker beans are not built under the test profile, so their factory
    // methods, and consolidation's fallback, are driven directly with the shipped defaults.
    var defaults = StageModels.defaults();
    var wiring = new MemoryServerConfig();
    var local = stubLocalModels();
    var hosted = failingHosted();
    assertThat(wiring.summarizer(defaults, LocalContextBounds.defaults(), local, hosted))
        .isInstanceOf(LocalSummarizer.class);
    wiring.reranker(defaults, local, hosted);
    var none = new StaticListableBeanFactory();
    var consolidation =
        new ConsolidationService(
            none.getBeanProvider(com.integrallis.memory.facade.Memory.class),
            none.getBeanProvider(Summarizer.class),
            true,
            8,
            6,
            "arrival",
            "",
            defaults,
            LocalContextBounds.defaults(),
            local,
            hosted);
    assertThat(consolidation.enabled()).isTrue();
    assertThat(OPENED)
        .containsExactly(
            StageModels.DEFAULT_SUMMARIZER,
            StageModels.DEFAULT_RERANK,
            StageModels.DEFAULT_SUMMARIZER);
    assertThat(HostedModels.constructed())
        .as("hosted clients constructed under the default configuration")
        .isEqualTo(before);
  }
}
