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
package com.integrallis.memory.bench.reader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

/**
 * The local reader's HTTP contract, against a stand-in model so it runs in every build: what the
 * harness sends is served with usage counts, what it does not implement is a 400 naming the field,
 * JSON mode is validated, and the server binds loopback only.
 */
class LocalReaderServerTest {

  static final String MODEL = "org.example.models:tiny-chat:1.0.0";
  static final String EMBED = "org.example.models:tiny-embed:1.0.0";

  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<ChatRequest> seen = new ArrayList<>();
  private String reply = "Paris";
  private LocalReaderServer server;

  @BeforeEach
  void start() throws Exception {
    ReaderBackend chat =
        new ReaderBackend() {
          @Override
          public String id() {
            return MODEL;
          }

          @Override
          public Map<String, Object> describe() {
            return Map.of("coordinate", MODEL, "runtime", "modeljars/test template=chatml");
          }

          @Override
          public Completion complete(ChatRequest request) {
            seen.add(request);
            return new Completion(reply, 17, 3, "stop", "EOS", false);
          }
        };
    ReaderBackend.Embeddings embeddings =
        new ReaderBackend.Embeddings() {
          @Override
          public String id() {
            return EMBED;
          }

          @Override
          public Map<String, Object> describe() {
            return Map.of("coordinate", EMBED, "kind", "embedding");
          }

          @Override
          public List<float[]> embedAll(List<String> inputs) {
            return inputs.stream().map(t -> new float[] {t.length(), 0.5f, -1.25f}).toList();
          }
        };
    server = LocalReaderServer.start("127.0.0.1", 0, chat, embeddings, 1024);
  }

  @AfterEach
  void stop() {
    server.close();
  }

  private HttpResponse<String> post(String path, Object body) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create(server.baseUrl() + path))
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    body instanceof String text ? text : json.writeValueAsString(body)))
            .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private Map<?, ?> parse(HttpResponse<String> response) {
    return (Map<?, ?>) json.readValue(response.body(), Object.class);
  }

  private static Map<String, Object> userAsks(String text) {
    return Map.of("role", "user", "content", text);
  }

  @Test
  void aCompletionCarriesTheTextTheModelAndTheRuntimesTokenCounts() throws Exception {
    var response =
        post(
            "/chat/completions",
            Map.of(
                "model",
                MODEL,
                "messages",
                List.of(Map.of("role", "system", "content", "Be brief."), userAsks("Capital?")),
                "temperature",
                0,
                "max_tokens",
                10,
                "n",
                1,
                "seed",
                7));
    assertThat(response.statusCode()).isEqualTo(200);
    var body = parse(response);
    assertThat(body.get("model")).isEqualTo(MODEL);
    assertThat(body.get("object")).isEqualTo("chat.completion");
    var choice = (Map<?, ?>) ((List<?>) body.get("choices")).get(0);
    assertThat(((Map<?, ?>) choice.get("message")).get("content")).isEqualTo("Paris");
    assertThat(choice.get("finish_reason")).isEqualTo("stop");
    assertThat(body.get("usage"))
        .isEqualTo(Map.of("prompt_tokens", 17, "completion_tokens", 3, "total_tokens", 20));
    assertThat(body.get("system_fingerprint")).isEqualTo("modeljars/test template=chatml");

    var request = seen.getFirst();
    assertThat(request.messages())
        .containsExactly(
            new ChatRequest.Turn("system", "Be brief."), new ChatRequest.Turn("user", "Capital?"));
    assertThat(request.temperature()).isZero();
    assertThat(request.maxTokens()).isEqualTo(10);
    assertThat(request.maxTokensDefaulted()).isFalse();
    assertThat(request.seed()).isEqualTo(7L);
    assertThat(request.topP()).isEqualTo(1.0);
  }

  @Test
  void theModelPrefixIsAcceptedAndAnUnsetBudgetIsTheServersDefaultAndSaysSo() throws Exception {
    var response =
        post(
            "/chat/completions",
            Map.of(
                "model",
                "modeljars:" + MODEL,
                "messages",
                List.of(userAsks("hi")),
                "max_completion_tokens",
                5));
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(seen.getLast().maxTokens()).isEqualTo(5);

    response =
        post("/chat/completions", Map.of("model", MODEL, "messages", List.of(userAsks("x"))));
    var detail = (Map<?, ?>) parse(response).get("modeljars");
    assertThat(detail.get("max_tokens")).isEqualTo(1024);
    assertThat(detail.get("max_tokens_defaulted")).isEqualTo(true);
    assertThat(seen.getLast().temperature()).isEqualTo(1.0);
  }

  @Test
  void anotherModelIsA404NamingWhatIsServed() throws Exception {
    var response =
        post(
            "/chat/completions",
            Map.of("model", "gpt-4o-mini-2024-07-18", "messages", List.of(userAsks("x"))));
    assertThat(response.statusCode()).isEqualTo(404);
    var error = (Map<?, ?>) parse(response).get("error");
    assertThat(error.get("code")).isEqualTo("model_not_found");
    assertThat((String) error.get("message")).contains(MODEL);
    assertThat(seen).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "tools",
        "logprobs",
        "presence_penalty",
        "frequency_penalty",
        "logit_bias",
        "user",
        "top_k"
      })
  void aFieldTheReaderDoesNotImplementIsA400NamingItNeverIgnored(String field) throws Exception {
    var response =
        post(
            "/chat/completions",
            Map.of("model", MODEL, "messages", List.of(userAsks("x")), field, 1));
    assertThat(response.statusCode()).isEqualTo(400);
    var error = (Map<?, ?>) parse(response).get("error");
    assertThat(error.get("param")).isEqualTo(field);
    assertThat(error.get("code")).isEqualTo("unsupported_parameter");
    assertThat(seen).isEmpty();
  }

  @Test
  void malformedOrUnsupportedValuesAre400sNamingTheField() throws Exception {
    Map<String, Object> base = Map.of("model", MODEL, "messages", List.of(userAsks("x")));
    var cases =
        List.<Map.Entry<Map<String, Object>, String>>of(
            Map.entry(with(base, "n", 2), "n"),
            Map.entry(with(base, "stream", true), "stream"),
            Map.entry(with(base, "temperature", 3), "temperature"),
            Map.entry(with(base, "max_tokens", 0), "max_tokens"),
            Map.entry(with(base, "max_tokens", 2.5), "max_tokens"),
            Map.entry(
                with(with(base, "max_tokens", 4), "max_completion_tokens", 4),
                "max_completion_tokens"),
            Map.entry(
                with(base, "response_format", Map.of("type", "json_schema")),
                "response_format.type"),
            Map.entry(
                with(base, "messages", List.of(Map.of("role", "tool", "content", "x"))),
                "messages[0].role"),
            Map.entry(
                with(
                    base,
                    "messages",
                    List.of(Map.of("role", "user", "content", "x", "name", "bob"))),
                "messages[0].name"),
            Map.entry(
                with(
                    base,
                    "messages",
                    List.of(Map.of("role", "user", "content", List.of(Map.of("type", "text"))))),
                "messages[0].content"),
            Map.entry(with(base, "messages", List.of()), "messages"),
            Map.entry(with(base, "stop", List.of("a", "b", "c", "d", "e")), "stop"));
    for (var entry : cases) {
      var response = post("/chat/completions", entry.getKey());
      assertThat(response.statusCode()).as(entry.getKey().toString()).isEqualTo(400);
      var param = ((Map<?, ?>) parse(response).get("error")).get("param");
      if (entry.getValue() != null) {
        assertThat(param).as(entry.getKey().toString()).isEqualTo(entry.getValue());
      }
    }
    assertThat(post("/chat/completions", "{not json").statusCode()).isEqualTo(400);
    assertThat(seen).isEmpty();
  }

  @Test
  void jsonModeIsValidatedAndAnOutputThatIsNotAnObjectIsRefusedNotRepaired() throws Exception {
    Map<String, Object> body =
        Map.of(
            "model",
            MODEL,
            "messages",
            List.of(userAsks("label it")),
            "response_format",
            Map.of("type", "json_object"),
            "temperature",
            0.0);
    reply = "{\"label\": \"CORRECT\"}";
    var ok = post("/chat/completions", body);
    assertThat(ok.statusCode()).isEqualTo(200);
    assertThat(((Map<?, ?>) parse(ok).get("modeljars")).get("json_mode")).isEqualTo("validated");

    for (var bad : List.of("```json\n{\"label\": \"CORRECT\"}\n```", "CORRECT", "[1, 2]")) {
      reply = bad;
      var refused = post("/chat/completions", body);
      assertThat(refused.statusCode()).as(bad).isEqualTo(500);
      var error = (Map<?, ?>) parse(refused).get("error");
      assertThat(error.get("code")).isEqualTo("json_mode_unsatisfied");
      assertThat(error.get("param")).isEqualTo("response_format");
    }
  }

  @Test
  void embeddingsAnswerAsFloatsAndAsTheBase64TheClientAsksForByDefault() throws Exception {
    var floats = parse(post("/embeddings", Map.of("model", EMBED, "input", List.of("ab", "abcd"))));
    var data = (List<?>) floats.get("data");
    assertThat(data).hasSize(2);
    assertThat(((Map<?, ?>) data.get(1)).get("embedding")).isEqualTo(List.of(4.0, 0.5, -1.25));
    assertThat(floats.get("model")).isEqualTo(EMBED);

    var encoded =
        parse(
            post(
                "/embeddings",
                Map.of("model", EMBED, "input", "abc", "encoding_format", "base64")));
    var text = (String) ((Map<?, ?>) ((List<?>) encoded.get("data")).get(0)).get("embedding");
    var buffer = ByteBuffer.wrap(Base64.getDecoder().decode(text)).order(ByteOrder.LITTLE_ENDIAN);
    assertThat(new float[] {buffer.getFloat(), buffer.getFloat(), buffer.getFloat()})
        .containsExactly(3.0f, 0.5f, -1.25f);

    assertThat(
            post("/embeddings", Map.of("model", EMBED, "input", "x", "dimensions", 2)).statusCode())
        .isEqualTo(400);
    assertThat(post("/embeddings", Map.of("model", MODEL, "input", "x")).statusCode())
        .isEqualTo(404);
    assertThat(post("/embeddings", Map.of("model", EMBED, "input", List.of(1, 2))).statusCode())
        .isEqualTo(400);
  }

  @Test
  void modelsListsEachServedIdWithWhatTheHarnessRecords() throws Exception {
    var response =
        http.send(
            HttpRequest.newBuilder(URI.create(server.baseUrl() + "/models")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    var data = (List<?>) parse(response).get("data");
    assertThat(data).hasSize(2);
    var chat = (Map<?, ?>) data.getFirst();
    assertThat(chat.get("id")).isEqualTo(MODEL);
    assertThat(((Map<?, ?>) chat.get("modeljars")).get("runtime"))
        .isEqualTo("modeljars/test template=chatml");
  }

  @Test
  void wrongMethodsAndUnknownRoutesAreRefused() throws Exception {
    var get =
        http.send(
            HttpRequest.newBuilder(URI.create(server.baseUrl() + "/chat/completions"))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(get.statusCode()).isEqualTo(405);
    assertThat(post("/completions", Map.of()).statusCode()).isEqualTo(404);
  }

  @Test
  void theBaseUrlIsLoopback() {
    assertThat(server.baseUrl().toString()).startsWith("http://127.0.0.1:").endsWith("/v1");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"0.0.0.0", "::", "192.168.1.10", "10.0.0.5", "localhost", "example.com", ""})
  void anyBindButALoopbackLiteralIsRefused(String host) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> LocalReaderServer.start(host, 0, null, null, 1024))
        .withMessageContaining("loopback");
  }

  @Test
  void bothLoopbackLiteralsAreAccepted() {
    assertThat(LocalReaderServer.loopback("127.0.0.1").isLoopbackAddress()).isTrue();
    assertThat(LocalReaderServer.loopback("::1").isLoopbackAddress()).isTrue();
  }

  private static Map<String, Object> with(Map<String, Object> base, String key, Object value) {
    var out = new java.util.LinkedHashMap<>(base);
    out.put(key, value);
    return out;
  }
}
