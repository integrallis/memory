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
package com.integrallis.memory.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code corpus} step's plumbing against a stand-in server (a JDK HttpServer that stores what
 * it is sent and answers a search with a user's documents in text order: the step ingests on four
 * threads, so arrival order is not fixed). The file here has the HotpotQA shape and is written by
 * the test: it checks ingestion, the SHA-256 pin and the outcome comparison, never retrieval
 * quality, which only a published corpus may assert.
 */
class CorpusStepTest {

  @TempDir Path cache;

  private HttpServer server;
  private final Map<String, List<String>> stored = new LinkedHashMap<>();
  private final List<JsonNode> bodies = new ArrayList<>();

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/memories",
        exchange -> {
          var body = ServerClient.JSON.readTree(exchange.getRequestBody());
          String answer;
          int status;
          synchronized (stored) {
            if (exchange.getRequestURI().getPath().endsWith("/search")) {
              var texts = stored.getOrDefault(body.path("userId").asText(), List.of());
              var data = ServerClient.JSON.createArrayNode();
              texts.stream()
                  .sorted()
                  .limit(body.path("limit").asInt())
                  .forEach(t -> data.addObject().put("text", t).putNull("sessionId"));
              answer = "{\"data\":" + data + "}";
              status = 200;
            } else {
              bodies.add(body);
              stored
                  .computeIfAbsent(body.path("userId").asText(), u -> new ArrayList<>())
                  .add(body.path("text").asText());
              answer = "{}";
              status = 201;
            }
          }
          var bytes = answer.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private ServerClient client() {
    return new ServerClient("http://127.0.0.1:" + server.getAddress().getPort(), Optional.empty());
  }

  /** Two items of three paragraphs; q1's evidence is its first two, q2's its last. */
  private String writeDataset() throws Exception {
    var json =
        "[{\"_id\":\"q1\",\"question\":\"Who?\",\"supporting_facts\":[[\"A\",0],[\"B\",0]],"
            + "\"context\":[[\"A\",[\"Alpha one.\",\" Alpha two.\"]],[\"B\",[\"Beta.\"]],"
            + "[\"C\",[\"Gamma.\"]]]},"
            + "{\"_id\":\"q2\",\"question\":\"What?\",\"supporting_facts\":[[\"F\",1]],"
            + "\"context\":[[\"D\",[\"Delta.\"]],[\"E\",[\"Epsilon.\"]],[\"F\",[\"Phi.\"]]]}]";
    var file = cache.resolve("toy.json");
    Files.writeString(file, json);
    return HexFormat.of()
        .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
  }

  private JsonNode step(String sha256, String q1, String q2) throws Exception {
    var args = (ObjectNode) ServerClient.JSON.createObjectNode();
    var dataset = args.putObject("dataset");
    dataset.put("name", "toy");
    if (sha256 != null) {
      dataset.put("sha256", sha256);
    }
    dataset.put("license", "written by this test; plumbing only");
    args.put("format", "hotpotqa");
    args.put("k", 2);
    var items = args.putArray("items");
    items.addObject().put("id", "q1").put("expect", q1);
    items.addObject().put("id", "q2").put("expect", q2);
    return args;
  }

  @Test
  void eachItemIsIngestedIntoItsOwnUserAndItsOutcomeMatchesThePin() throws Exception {
    var sha = writeDataset();

    new CorpusStep(step(sha, "2/2", "0/1"), client(), cache).run();

    assertThat(stored.get("toy-q1"))
        .containsExactlyInAnyOrder("A: Alpha one. Alpha two.", "B: Beta.", "C: Gamma.");
    assertThat(stored.get("toy-q2")).hasSize(3);
    assertThat(bodies)
        .allSatisfy(
            b -> {
              assertThat(b.path("authority").asText()).isEqualTo("IMPORT");
              assertThat(b.path("source").asText()).isEqualTo("toy");
              assertThat(b.path("namespace").asText()).isEqualTo("corpus");
            });
  }

  @Test
  void anOutcomeOtherThanThePinFailsInEitherDirection() throws Exception {
    var sha = writeDataset();

    assertThatThrownBy(() -> new CorpusStep(step(sha, "1/2", "0/1"), client(), cache).run())
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("q1 documents=3 outcome=2/2 pinned=1/2");
  }

  @Test
  void aCorpusWithoutASha256IsRefusedBeforeAnythingIsRead() throws Exception {
    writeDataset();

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new CorpusStep(step(null, "2/2", "0/1"), client(), cache).run())
        .withMessageContaining("names no sha256");
    assertThat(bodies).isEmpty();
  }

  @Test
  void aFileWhoseBytesHashDifferentlyIsRefused() throws Exception {
    writeDataset();

    assertThatIllegalStateException()
        .isThrownBy(() -> new CorpusStep(step("0".repeat(64), "2/2", "0/1"), client(), cache).run())
        .withMessageContaining("not the pinned dataset");
    assertThat(bodies).isEmpty();
  }

  @Test
  void anUnknownFormatIsRefused() throws Exception {
    var args = (ObjectNode) step(writeDataset(), "2/2", "0/1");
    args.put("format", "csv");

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new CorpusStep(args, client(), cache).run())
        .withMessageContaining("hotpotqa or longmemeval");
  }
}
