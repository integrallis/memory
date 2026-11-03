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
package com.integrallis.memory.server.extraction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.PredicateResolver;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class LlmFactExtractorTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String KEY = "local-cr-cantor-ingest-history-authored";
  private static final String PINNED = "gpt-4o-mini-2024-07-18";
  private static final String RESPONSE =
      "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"Ada Lovelace | employer | one | Analytical Lab | Ada works at Analytical Lab.\"}}]}";

  @Test
  void explicitTransportUsesTheProxyAndOutputCapWithoutChangingExtraction() throws Exception {
    try (var stub = new Stub()) {
      var properties = new Properties();
      properties.setProperty("memory.facts.base-url", stub.base() + "/");
      properties.setProperty("memory.facts.max-output-tokens", "4096");
      properties.setProperty("memory.facts.fail-on-error", "true");
      var extractor =
          new LlmFactExtractor(
              "openai/gpt-4o-2024-08-06",
              PredicateResolver.morphologyOnly(),
              properties,
              Map.of("OPENAI_API_KEY", KEY, "OPENAI_BASE_URL", "https://unused.invalid/v1"));
      var facts = extractor.extract("Ada works at Analytical Lab.", List.of("employer"));
      assertThat(facts).hasSize(1);
      assertThat(facts.getFirst().subject()).isEqualTo("ada-lovelace");
      assertThat(facts.getFirst().predicate()).isEqualTo("employer");
      assertThat(facts.getFirst().singleValued()).isTrue();
      assertThat(stub.path.get()).isEqualTo("/v1/chat/completions");
      assertThat(stub.authorization.get()).isEqualTo("Bearer " + KEY);
      var sent = stub.request.get();
      assertThat(sent.path("model").asString()).isEqualTo("openai/gpt-4o-2024-08-06");
      assertThat(sent.path("temperature").asDouble()).isZero();
      assertThat(sent.path("max_tokens").asInt()).isEqualTo(4096);
      assertThat(sent.path("messages").get(0).path("content").asString())
          .contains("Extract every factual claim", "already uses these relation names: employer");
      assertThat(sent.path("messages").get(1).path("content").asString())
          .isEqualTo("Ada works at Analytical Lab.");
      assertThat(stub.calls.get()).isEqualTo(1);
    }
  }

  @Test
  void namesItsModelAndHashesItsInstructionTemplateForTheConstructionRecord() {
    // #55: no call is made; the construction record needs only the pinned id and the template.
    var extractor =
        new LlmFactExtractor(
            PINNED,
            PredicateResolver.morphologyOnly(),
            new Properties(),
            Map.of("OPENAI_API_KEY", KEY, "OPENAI_BASE_URL", "https://unused.invalid/v1"));
    assertThat(extractor.modelId()).isEqualTo(PINNED);
    assertThat(extractor.promptHashes()).containsOnlyKeys("extractor");
    assertThat(extractor.promptHashes().get("extractor"))
        .matches("[0-9a-f]{64}")
        .isEqualTo(LlmFactExtractor.INSTRUCTION_SHA256);
  }

  @Test
  void environmentBaseRetainsUncappedLegacyRequestAndBlankInputMakesNoCall() throws Exception {
    try (var stub = new Stub()) {
      var extractor = extractor(stub, new Properties());
      assertThat(extractor.extract(null)).isEmpty();
      assertThat(extractor.extract(" ")).isEmpty();
      assertThat(stub.calls.get()).isZero();
      assertThat(extractor.extract("Ada works at Analytical Lab.")).hasSize(1);
      assertThat(stub.request.get().has("max_tokens")).isFalse();
      assertThat(stub.request.get().path("messages").get(0).path("content").asString())
          .doesNotContain("already uses these relation names");
    }
  }

  @Test
  void benchmarkModeMakesTransportAndMalformedResponseFailuresVisible() throws Exception {
    try (var stub = new Stub()) {
      var properties = new Properties();
      properties.setProperty("memory.facts.fail-on-error", "true");
      var extractor = extractor(stub, properties);
      stub.status.set(503);
      assertThatThrownBy(() -> extractor.extract("Authored text"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("HTTP 503");
      stub.status.set(200);
      for (String response : List.of("not-json", "{}", "{\"choices\":[]}")) {
        stub.response.set(response);
        assertThatThrownBy(() -> extractor.extract("Authored text"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Fact extraction failed");
      }
      stub.response.set(RESPONSE.replace("\"stop\"", "\"length\""));
      assertThatThrownBy(() -> extractor.extract("Authored text"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("output limit");
    }
  }

  @Test
  void legacyFailurePolicyStillFallsBackWithoutChangingLineParsing() throws Exception {
    try (var stub = new Stub()) {
      var extractor = extractor(stub, new Properties());
      stub.status.set(429);
      assertThat(extractor.extract("Authored text")).isEmpty();
      stub.status.set(200);
      stub.response.set("not-json");
      assertThat(extractor.extract("Authored text")).isEmpty();
      stub.response.set(
          JSON.writeValueAsString(
              Map.of(
                  "choices",
                  List.of(
                      Map.of(
                          "message",
                          Map.of(
                              "content",
                              "malformed\n | employer | one | Lab | No subject.\nAda | language | many | Java | Ada uses Java.\nAda | skill | many | C++ | Ada uses C++ | fluently."))))));
      var facts = extractor.extract("Authored text");
      assertThat(facts).hasSize(2);
      assertThat(facts).allMatch(fact -> !fact.singleValued());
      assertThat(facts.getLast().text()).isEqualTo("Ada uses C++ | fluently.");
    }
  }

  @Test
  void invalidExplicitConfigurationFailsBeforeAnyRequest() {
    assertThatThrownBy(
            () ->
                new LlmFactExtractor(
                    PINNED, PredicateResolver.morphologyOnly(), new Properties(), Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("OPENAI_API_KEY");
    for (String url :
        List.of(
            "relative",
            "file:///tmp/model",
            "https://user:secret@example.com/v1",
            "https://example.com/v1?key=secret",
            "https://example.com/v1#fragment")) {
      var properties = new Properties();
      properties.setProperty("memory.facts.base-url", url);
      assertThatThrownBy(() -> configured(properties)).isInstanceOf(IllegalArgumentException.class);
    }
    for (String cap : List.of("0", "-1", "many", "2147483648")) {
      var properties = new Properties();
      properties.setProperty("memory.facts.max-output-tokens", cap);
      assertThatThrownBy(() -> configured(properties)).isInstanceOf(IllegalArgumentException.class);
    }
    var properties = new Properties();
    properties.setProperty("memory.facts.fail-on-error", "sometimes");
    assertThatThrownBy(() -> configured(properties)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void anAliasIsRefusedBeforeTheEnvironmentIsEvenLookedAt() {
    // The campaign's frozen build moved three points between September and October with nothing
    // in it changed (E110), because both the reader and this extractor addressed the vendor by
    // alias. The refusal comes first, ahead of the credential check, so that a misconfigured arm
    // is told what is wrong with its configuration rather than with its environment.
    for (String alias : List.of("gpt-4o-mini", "gpt-4o", "openai/gpt-4o-mini", "model")) {
      assertThatThrownBy(
              () ->
                  new LlmFactExtractor(
                      alias, PredicateResolver.morphologyOnly(), new Properties(), Map.of()))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("memory.server.facts.model")
          .hasMessageContaining("dated model snapshot")
          .hasMessageContaining("'" + alias + "' is an alias");
      assertThatThrownBy(() -> new LlmFactExtractor(alias))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("dated model snapshot");
    }
  }

  @Test
  void theModelTheVendorReportsIsRecordedBesideThePinAndADifferenceIsCounted() throws Exception {
    try (var stub = new Stub()) {
      var extractor = extractor(stub, new Properties());
      assertThat(extractor.model()).isEqualTo(PINNED);
      assertThat(extractor.resolvedModel()).as("nothing resolved before the first call").isEmpty();
      assertThat(extractor.responseModelMismatches()).isZero();
      assertThat(extractor.callFailures()).isZero();

      stub.response.set(RESPONSE.replaceFirst("\\{", "{\"model\":\"" + PINNED + "\","));
      assertThat(extractor.extract("Ada works at Analytical Lab.")).hasSize(1);
      assertThat(extractor.resolvedModel()).isEqualTo(PINNED);
      assertThat(extractor.responseModelMismatches()).isZero();

      // The vendor answering with a different snapshot than the one pinned is exactly the drift
      // this rule exists to make visible: recorded, counted, and the extraction still used.
      stub.response.set(RESPONSE.replaceFirst("\\{", "{\"model\":\"gpt-4o-mini-2025-01-01\","));
      assertThat(extractor.extract("Ada works at Analytical Lab.")).hasSize(1);
      assertThat(extractor.extract("Ada works at Analytical Lab.")).hasSize(1);
      assertThat(extractor.resolvedModel()).isEqualTo("gpt-4o-mini-2025-01-01");
      assertThat(extractor.responseModelMismatches()).isEqualTo(2);

      // A failed call under the default policy yields no facts and no exception; the count is
      // the only trace it leaves, and /config reports it so a misspelled id cannot run for hours
      // as a chunks arm that says facts=true.
      stub.status.set(404);
      assertThat(extractor.extract("Ada works at Analytical Lab.")).isEmpty();
      assertThat(extractor.callFailures()).isEqualTo(1);
      assertThat(extractor.resolvedModel()).isEqualTo("gpt-4o-mini-2025-01-01");
    }
  }

  private static LlmFactExtractor configured(Properties properties) {
    return new LlmFactExtractor(
        PINNED, PredicateResolver.morphologyOnly(), properties, Map.of("OPENAI_API_KEY", KEY));
  }

  private static LlmFactExtractor extractor(Stub stub, Properties properties) {
    return new LlmFactExtractor(
        PINNED,
        PredicateResolver.morphologyOnly(),
        properties,
        Map.of("OPENAI_API_KEY", KEY, "OPENAI_BASE_URL", stub.base()));
  }

  private static final class Stub implements AutoCloseable {
    final HttpServer server;
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger status = new AtomicInteger(200);
    final AtomicReference<String> response = new AtomicReference<>(RESPONSE);
    final AtomicReference<String> path = new AtomicReference<>();
    final AtomicReference<String> authorization = new AtomicReference<>();
    final AtomicReference<JsonNode> request = new AtomicReference<>();

    Stub() throws Exception {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/",
          exchange -> {
            calls.incrementAndGet();
            path.set(exchange.getRequestURI().toString());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            request.set(JSON.readTree(exchange.getRequestBody().readAllBytes()));
            var bytes = response.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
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
}
