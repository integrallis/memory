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
package com.integrallis.memory.server.cantor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class RecordedCantorModelTest {
  @TempDir Path directory;
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void completedResumeMakesNoRequestAndUnknownStageIsRejected() throws Exception {
    var calls = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          calls.incrementAndGet();
          assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
          String body =
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          assertThat(body).contains("frozen-local-model", "max_tokens", "plan");
          try (var paths = Files.list(directory.resolve("new/nested"))) {
            var receipt = paths.findFirst().orElseThrow();
            assertThat(Files.readString(receipt.resolve("request.json"))).isEqualTo(body);
            assertThat(Files.readString(receipt.resolve("operation.json")))
                .contains("requestSha256");
          }
          byte[] response = reply("stop", "{\"entity\":\"book\",\"relations\":[\"author\"]}");
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    server.start();
    URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
    try {
      var model =
          new RecordedCantorModel(
              base, "frozen-local-model", directory.resolve("new/nested"), 256, json);
      var input = Map.<String, Object>of("question", "plan a question");
      var result = model.complete("plan", input);
      assertThat(result.get("entity")).isEqualTo("book");
      assertThat(
              new RecordedCantorModel(
                      base, "frozen-local-model", directory.resolve("new/nested"), 256, json)
                  .complete("plan", input))
          .isEqualTo(result);
      assertThat(calls.get()).isEqualTo(1);
      assertThatThrownBy(() -> model.complete("unknown", input))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(calls.get()).isEqualTo(1);
      try (var paths = Files.walk(directory)) {
        assertThat(paths.filter(p -> p.getFileName().toString().equals("response.json")).count())
            .isEqualTo(1);
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void localRoutingHeaderAndDurableReceiptsAreIsolatedByScope() throws Exception {
    var calls = new AtomicInteger();
    var headers = new ConcurrentLinkedQueue<String>();
    var bodies = new ConcurrentLinkedQueue<String>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          calls.incrementAndGet();
          headers.add(exchange.getRequestHeaders().getFirst("Authorization"));
          bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          byte[] response = reply("stop", "{\"entity\":\"book\",\"relations\":[\"author\"]}");
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    server.start();
    try {
      var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
      var input = Map.<String, Object>of("question", "Who wrote the book?");
      var one = new RecordedCantorModel(base, "frozen-model", directory, 256, "local-cr-one", json);
      var result = one.complete("plan", input);
      assertThat(
              new RecordedCantorModel(base, "frozen-model", directory, 256, "local-cr-one", json)
                  .complete("plan", input))
          .isEqualTo(result);
      assertThat(calls.get()).isEqualTo(1);
      assertThat(
              new RecordedCantorModel(base, "frozen-model", directory, 256, "local-cr-two", json)
                  .complete("plan", input))
          .isEqualTo(result);
      assertThat(calls.get()).isEqualTo(2);
      assertThat(headers).containsExactly("Bearer local-cr-one", "Bearer local-cr-two");
      assertThat(bodies).hasSize(2);
      assertThat(bodies.stream().distinct()).hasSize(1);
      try (var paths = Files.list(directory)) {
        var receipts = paths.toList();
        assertThat(receipts).hasSize(2);
        var scopes = new java.util.ArrayList<String>();
        for (var receipt : receipts) {
          String operation = Files.readString(receipt.resolve("operation.json"));
          scopes.add(json.readTree(operation).path("routingScope").asString());
          if (operation.contains("local-cr-one"))
            Files.writeString(
                receipt.resolve("operation.json"),
                operation.replace("local-cr-one", "local-cr-forged"));
        }
        assertThat(scopes).containsExactlyInAnyOrder("local-cr-one", "local-cr-two");
      }
      assertThatThrownBy(() -> one.complete("plan", input))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("operation identity mismatch");
      assertThat(calls.get()).isEqualTo(2);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void routingScopeAcceptsOnlyExplicitNonsecretLocalIdentifiers() {
    for (String scope :
        List.of(
            "",
            "sk-provider-secret",
            "Bearer local-cr-one",
            "local-cr-",
            "local-cr-a\nb",
            "local-cr-a b"))
      assertThatThrownBy(
              () ->
                  new RecordedCantorModel(
                      URI.create("http://127.0.0.1/v1"), "fixture", directory, 256, scope, json))
          .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void extractionPromptCopiesSuppliedSegmentOffsetsAndPreservesNumberedAssertions()
      throws Exception {
    var body = new AtomicReference<String>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          byte[] response = reply("stop", "{\"claims\":[]}");
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    server.start();
    try {
      var model =
          new RecordedCantorModel(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"),
              "fixture",
              directory,
              2048,
              json);
      var source =
          Map.<String, Object>of(
              "text",
              "1. The book was written by Ada.",
              "segments",
              List.of(Map.of("start", 0, "end", 31, "text", "1. The book was written by Ada.")));
      model.complete("extract", Map.of("source", source));
      var request = json.readTree(body.get());
      assertThat(request.path("max_tokens").asInt()).isEqualTo(2048);
      assertThat(request.path("messages").get(0).path("content").asString())
          .contains(
              "source.segments",
              "start/end",
              "all numbered assertions",
              "declared admission policy",
              "Never invent keys");
      var supplied = json.readTree(request.path("messages").get(1).path("content").asString());
      assertThat(supplied.path("source").path("segments").get(0).path("start").asInt()).isZero();
      assertThat(supplied.path("source").path("segments").get(0).path("end").asInt()).isEqualTo(31);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void failedRepliesAreRetainedAndUncertainOnesRedeliveredOnce() throws Exception {
    for (int status : List.of(503, 200)) {
      var calls = new AtomicInteger();
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/v1/chat/completions",
          exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] response = reply(status == 503 ? "stop" : "length", "{}");
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
          });
      server.start();
      try {
        var model =
            new RecordedCantorModel(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"),
                "fixture",
                directory.resolve("status-" + status),
                128,
                json);
        for (int i = 0; i < 3; i++)
          assertThatThrownBy(() -> model.complete("extract", Map.of("text", "data")))
              .isInstanceOf(IllegalStateException.class);
        // A 503 marks an uncertain delivery: exactly one recorded redelivery, then no more.
        assertThat(calls.get()).isEqualTo(status == 503 ? 2 : 1);
      } finally {
        server.stop(0);
      }
    }
  }

  @Test
  void failedRepliesAreRecordedRedactedAndSuccessfulOnesVerbatim() throws Exception {
    String scope = "local-cr-bench-route.7f3a9c";
    String key = "sk-" + "proj-Zr8Qw2Lx5Nv1Bt7Hk4Pm9Ds6";
    String echo =
        "{\"error\":{\"message\":\"refused Bearer "
            + scope
            + " scope="
            + scope
            + " masked=local-cr-****9c upstream="
            + key
            + " sk-****Ds6x\"}}";
    for (int status : List.of(401, 503, 200)) {
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/v1/chat/completions",
          exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response =
                status == 200
                    ? json.writeValueAsBytes(
                        Map.of(
                            "note",
                            echo,
                            "choices",
                            List.of(
                                Map.of(
                                    "finish_reason", "stop", "message", Map.of("content", "{}")))))
                    : echo.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
          });
      server.start();
      Path receipts = directory.resolve("redaction-" + status);
      try {
        var model =
            new RecordedCantorModel(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"),
                "fixture",
                receipts,
                128,
                scope,
                json);
        if (status == 200) model.complete("plan", Map.of("question", "q"));
        else
          assertThatThrownBy(() -> model.complete("plan", Map.of("question", "q")))
              .isInstanceOf(IllegalStateException.class);
      } finally {
        server.stop(0);
      }
      try (var paths = Files.list(receipts)) {
        String recorded =
            Files.readString(paths.findFirst().orElseThrow().resolve("response.json"));
        if (status == 200) {
          // A successful reply is what a resume decodes: it is recorded exactly as received.
          assertThat(recorded).contains(scope, key);
        } else {
          assertThat(recorded)
              .as("recorded %d body", status)
              .doesNotContain("local-cr-", "7f3a9c", "Ds6", "Zr8Qw2", "sk-")
              .contains("refused Bearer [redacted]", "scope=[redacted]", "upstream=[redacted]");
        }
      }
    }
  }

  @Test
  void receiptFailureStopsBeforeDeliveryAndUncertainDeliveryIsRedeliveredOnce() throws Exception {
    var calls = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          calls.incrementAndGet();
          exchange.getRequestBody().readAllBytes();
          var response = reply("stop", "{}");
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    server.start();
    try {
      var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
      Path blocked = directory.resolve("not-a-directory");
      Files.writeString(blocked, "occupied");
      var model = new RecordedCantorModel(endpoint, "fixture", blocked, 128, json);
      assertThatThrownBy(() -> model.complete("plan", Map.of("question", "q")))
          .isInstanceOf(IllegalStateException.class);
      assertThat(calls.get()).isZero();
      var working = directory.resolve("working");
      var completed = new RecordedCantorModel(endpoint, "fixture", working, 128, json);
      completed.complete("plan", Map.of("question", "q"));
      try (var paths = Files.list(working)) {
        // Simulate a delivery whose terminal response did not survive; request remains durable.
        Files.delete(paths.findFirst().orElseThrow().resolve("response.json"));
      }
      var reopened = new RecordedCantorModel(endpoint, "fixture", working, 128, json);
      // One recorded redelivery is allowed; the first attempt is retained under attempt-1.
      reopened.complete("plan", Map.of("question", "q"));
      assertThat(calls.get()).isEqualTo(2);
      try (var paths = Files.list(working)) {
        var receipt = paths.findFirst().orElseThrow();
        assertThat(Files.exists(receipt.resolve("attempt-1/request.json"))).isTrue();
        Files.delete(receipt.resolve("response.json"));
      }
      var again = new RecordedCantorModel(endpoint, "fixture", working, 128, json);
      assertThatThrownBy(() -> again.complete("plan", Map.of("question", "q")))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("automatic retry is forbidden");
      assertThat(calls.get()).isEqualTo(2);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void externalEndpointsAndUnboundedCapsFailBeforeInference() {
    for (String url :
        List.of(
            "https://api.openai.com/v1",
            "http://example.com/v1",
            "http://localhost/v1",
            "http://127.0.0.1/v1?x=y",
            "http://user@127.0.0.1/v1"))
      assertThatThrownBy(
              () -> new RecordedCantorModel(URI.create(url), "fixture", directory, 256, json))
          .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new RecordedCantorModel(
                    URI.create("http://127.0.0.1/v1"), "fixture", directory, 99999, json))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private byte[] reply(String finish, String content) {
    return json.writeValueAsBytes(
        Map.of(
            "choices",
            List.of(Map.of("finish_reason", finish, "message", Map.of("content", content)))));
  }
}
