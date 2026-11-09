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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Keys are never printed, not even partially. The oracle embedder puts a refused call's body into
 * the exception it throws, and that body can carry the key: a masked tail, a masked prefix and
 * tail, the whole key, an echoed {@code Bearer <key>} header. Only a 401 is driven: a 429 is
 * retried with a minute of backoff before the same message is built.
 */
class OpenAiEmbedderRedactionTest {

  private static final String KEY = "sk-" + "Q7xZ9vKp2LmW8rTy4NbHjD3fGs6Ua1CeR5tY0wIo";

  private static String refusal() {
    var message =
        "Incorrect API key provided: sk-****"
            + KEY.substring(KEY.length() - 4)
            + ". Key "
            + KEY.substring(0, 7)
            + "*".repeat(20)
            + KEY.substring(KEY.length() - 4)
            + ". Provided: "
            + KEY
            + ". Header Bearer "
            + KEY
            + ". The key ending in "
            + KEY.substring(KEY.length() - 8)
            + " was revoked.";
    return "{\"error\":{\"message\":\"" + message + "\",\"type\":\"invalid_request_error\"}}";
  }

  private static List<Integer> leaks(String text) {
    var found = new ArrayList<Integer>();
    for (var i = 0; i + 4 <= KEY.length(); i++) {
      var at = text.indexOf(KEY.substring(i, i + 4));
      if (at >= 0) {
        found.add(at);
      }
    }
    return found;
  }

  @Test
  void aRefusedCallThrowsNoPartOfTheKey() throws Exception {
    var calls = new AtomicInteger();
    var stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    stub.createContext(
        "/",
        exchange -> {
          calls.incrementAndGet();
          exchange.getRequestBody().readAllBytes();
          var bytes = refusal().getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(401, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    stub.start();
    try {
      var endpoint =
          URI.create("http://127.0.0.1:" + stub.getAddress().getPort() + "/v1/embeddings");
      var embedder = OpenAiEmbedder.at("text-embedding-3-small", KEY, endpoint);
      Throwable thrown = null;
      try {
        embedder.embed("x");
      } catch (IllegalStateException e) {
        thrown = e;
      }
      assertThat(thrown).as("the embedder gave up on a refusing endpoint").isNotNull();
      assertThat(calls.get()).as("calls that reached the stub").isEqualTo(1);
      var printed = new StringWriter();
      thrown.printStackTrace(new PrintWriter(printed));
      assertThat(leaks(printed.toString()))
          .as("offsets of key fragments in what the embedder threw")
          .isEmpty();
      assertThat(thrown.getMessage()).contains("HTTP 401").contains("[redacted]");
    } finally {
      stub.stop(0);
    }
  }
}
