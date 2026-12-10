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

import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.server.extraction.LlmFactExtractor;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.ObjectMapper;

/**
 * Hosted models are named with a provider prefix, and the server refuses to start otherwise (#201);
 * a prefixed hosted model must still be a dated snapshot.
 *
 * <p>Through the real wiring, not the classes alone: the beans read {@code memory.server.*.model}
 * and hand it on, and this is the path a benchmark box takes. A unit test on the parser says the
 * rule exists; this says the deployment cannot get around it.
 */
class HostedModelPinningTest {

  private static SpringApplicationBuilder server(Class<?>... extra) {
    var sources = new java.util.ArrayList<Class<?>>();
    sources.add(MemoryServerApplication.class);
    sources.add(StructuredServerIntegrationTest.DeterministicInference.class);
    sources.addAll(java.util.List.of(extra));
    return new SpringApplicationBuilder(sources.toArray(Class<?>[]::new)).profiles("test");
  }

  private static final String[] BASE = {
    "--server.port=0", "--server.address=127.0.0.1", "--memory.server.index=brute"
  };

  private static String[] args(String... more) {
    var all = new java.util.ArrayList<>(java.util.List.of(BASE));
    all.addAll(java.util.List.of(more));
    return all.toArray(String[]::new);
  }

  @Test
  void aBareModelIdIsAStartupRefusalNamingTheSettingAndThePrefix() {
    assertThatThrownBy(
            () ->
                server()
                    .run(
                        args(
                            "--memory.server.facts.enabled=true",
                            "--memory.server.facts.model=gpt-4o-mini-2024-07-18"))
                    .close())
        .hasRootCauseInstanceOf(IllegalArgumentException.class)
        .rootCause()
        .hasMessageContaining("memory.server.facts.model")
        .hasMessageContaining("openai:gpt-4o-mini-2024-07-18");
  }

  @Test
  void aBareModelIdIsRefusedEvenWhenItsStageIsOff() {
    // Refused at startup, not on the day the stage is enabled: the summarizer is off here.
    assertThatThrownBy(
            () ->
                server()
                    .run(args("--memory.server.summarizer.model=gpt-4o-mini-2024-07-18"))
                    .close())
        .hasRootCauseInstanceOf(IllegalArgumentException.class)
        .rootCause()
        .hasMessageContaining("memory.server.summarizer.model")
        .hasMessageContaining("names no provider");
  }

  @Test
  void factExtractionEnabledUnderAPrefixedAliasIsAStartupRefusalNamingTheRule() {
    assertThatThrownBy(
            () ->
                server()
                    .run(
                        args(
                            "--memory.server.facts.enabled=true",
                            "--memory.server.facts.model=openai:gpt-4o-mini"))
                    .close())
        .hasRootCauseInstanceOf(IllegalArgumentException.class)
        .rootCause()
        .hasMessageContaining("memory.server.facts.model")
        .hasMessageContaining("'gpt-4o-mini' is an alias");
  }

  /**
   * A dated, prefixed id gets past both rules and takes the hosted route: the server boots and
   * constructs exactly one hosted client. The test JVM holds a dummy key and an unroutable base URL
   * (#680), and nothing is sent at boot. Without a key the same client refuses to construct, naming
   * {@code OPENAI_API_KEY}; {@code LlmFactExtractorTest} pins that with an explicit empty
   * environment.
   */
  @Test
  void aPrefixedDatedSnapshotPassesTheRulesAndTakesTheHostedRoute() {
    assertThat(System.getenv("OPENAI_API_KEY"))
        .as("set for every memory-server test JVM by its build (#680)")
        .isNotBlank();
    var before = HostedModels.constructed();
    server()
        .run(
            args(
                "--memory.server.facts.enabled=true",
                "--memory.server.facts.model=openai:gpt-4o-mini-2024-07-18"))
        .close();
    assertThat(HostedModels.constructed() - before)
        .as("hosted clients constructed for an openai: fact model")
        .isEqualTo(1);
  }

  /** The OpenAI-compatible endpoint, stubbed on loopback. */
  static final class Stub implements AutoCloseable {
    final HttpServer server;
    final AtomicInteger calls = new AtomicInteger();
    final AtomicReference<String> model = new AtomicReference<>();

    Stub() throws Exception {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/v1/chat/completions",
          exchange -> {
            calls.incrementAndGet();
            var sent = new ObjectMapper().readTree(exchange.getRequestBody().readAllBytes());
            model.set(sent.path("model").asString());
            var body =
                ("{\"model\":\"gpt-4o-mini-2024-07-18\",\"choices\":[{\"finish_reason\":\"stop\","
                        + "\"message\":{\"content\":\"Ada | employer | one | Initech |"
                        + " Ada works at Initech.\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
          });
      server.start();
    }

    String base() {
      return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }

  static final AtomicReference<String> STUB_BASE = new AtomicReference<>();

  /** The production hosted extractor, pointed at the stub with a placeholder key. */
  @TestConfiguration
  public static class StubbedHosted {
    @Bean
    @Primary
    HostedModels stubbedHostedModels() {
      return new HostedModels() {
        @Override
        public FactExtractor factExtractor(String model, PredicateResolver resolver) {
          var properties = new Properties();
          properties.setProperty("memory.facts.base-url", STUB_BASE.get());
          return new LlmFactExtractor(
              model, resolver, properties, Map.of("OPENAI_API_KEY", "stub-key"));
        }

        @Override
        public Summarizer summarizer(String model) {
          throw new AssertionError("not configured in this test");
        }

        @Override
        public Reranker reranker(String model) {
          throw new AssertionError("not configured in this test");
        }
      };
    }
  }

  @Test
  void aPrefixedHostedModelRunsTheHostedRouteAndAsksTheVendorForTheUnprefixedId() throws Exception {
    try (var stub = new Stub()) {
      STUB_BASE.set(stub.base());
      var before = HostedModels.constructed();
      try (var context =
          server(StubbedHosted.class)
              .run(
                  args(
                      "--memory.server.facts.enabled=true",
                      "--memory.server.facts.model=openai:gpt-4o-mini-2024-07-18"))) {
        assertThat(HostedModels.constructed()).isEqualTo(before + 1);
        var port = context.getEnvironment().getProperty("local.server.port");
        try (var http = HttpClient.newHttpClient()) {
          var stored =
              http.send(
                  HttpRequest.newBuilder(
                          URI.create("http://127.0.0.1:" + port + "/api/v1/memories"))
                      .header("Content-Type", "application/json")
                      .header(
                          "Authorization",
                          "Bearer " + context.getEnvironment().getProperty("memory.server.token"))
                      .POST(
                          HttpRequest.BodyPublishers.ofString(
                              "{\"text\":\"Ada works at Initech.\",\"memoryType\":\"semantic\","
                                  + "\"userId\":\"u\",\"authority\":\"AGENT\"}"))
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
          assertThat(stored.statusCode()).isEqualTo(201);
          assertThat(stub.calls.get()).isEqualTo(1);
          assertThat(stub.model.get()).isEqualTo("gpt-4o-mini-2024-07-18");

          var config =
              new ObjectMapper()
                  .readTree(
                      http.send(
                              HttpRequest.newBuilder(
                                      URI.create("http://127.0.0.1:" + port + "/api/v1/config"))
                                  .header(
                                      "Authorization",
                                      "Bearer "
                                          + context
                                              .getEnvironment()
                                              .getProperty("memory.server.token"))
                                  .build(),
                              HttpResponse.BodyHandlers.ofString())
                          .body())
                  .path("data");
          assertThat(config.path("factsRoute").asString()).isEqualTo("hosted");
          assertThat(config.path("factsModel").asString()).isEqualTo("gpt-4o-mini-2024-07-18");
          assertThat(config.path("factsModelResolved").asString())
              .isEqualTo("gpt-4o-mini-2024-07-18");
          assertThat(config.path("factsEvidence").asString())
              .isEqualTo(StageModels.OPERATOR_CHOSEN);
        }
      }
    }
  }
}
