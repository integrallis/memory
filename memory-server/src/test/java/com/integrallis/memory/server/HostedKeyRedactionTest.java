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

import com.integrallis.memory.server.consolidation.OpenAiSummarizer;
import com.integrallis.memory.server.extraction.LlmFactExtractor;
import com.sun.net.httpserver.HttpServer;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Keys are never printed, not even partially. A hosted endpoint that refuses a call can answer with
 * the key in its body: a masked tail ({@code sk-****abcd}), a masked prefix and tail, the whole
 * key, an echoed {@code Bearer <key>} header. Whatever a hosted stage puts into the exception it
 * throws ends up in the server's log, so the message, its causes and the printed stack trace must
 * carry no substring of the configured key four characters or longer.
 */
class HostedKeyRedactionTest {

  static final String KEY = "sk-" + "Q7xZ9vKp2LmW8rTy4NbHjD3fGs6Ua1CeR5tY0wIo";
  static final String MODEL = "gpt-4o-mini-2024-07-18";

  /** Every shape of key fragment a refusal has been seen to carry, in one vendor-style body. */
  static String refusal() {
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

  private HttpServer stub;
  private final AtomicInteger calls = new AtomicInteger();

  private String start(int status) throws Exception {
    stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    stub.createContext(
        "/",
        exchange -> {
          calls.incrementAndGet();
          exchange.getRequestBody().readAllBytes();
          var bytes = refusal().getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    stub.start();
    return "http://127.0.0.1:" + stub.getAddress().getPort() + "/v1";
  }

  @AfterEach
  void stop() {
    if (stub != null) {
      stub.stop(0);
    }
  }

  /** Offsets of key fragments in {@code text}; reported by position, never by the text itself. */
  static List<Integer> leaks(String text) {
    var found = new ArrayList<Integer>();
    for (var i = 0; i + 4 <= KEY.length(); i++) {
      var at = text.indexOf(KEY.substring(i, i + 4));
      if (at >= 0) {
        found.add(at);
      }
    }
    return found;
  }

  /** The message of every exception in the chain, and the stack trace as a log would print it. */
  static String printed(Throwable thrown) {
    var out = new StringWriter();
    for (var t = thrown; t != null; t = t.getCause()) {
      out.append(String.valueOf(t.getMessage())).append('\n');
    }
    thrown.printStackTrace(new PrintWriter(out));
    return out.toString();
  }

  @ParameterizedTest
  @ValueSource(ints = {401, 429})
  void theSummarizerThrowsNoPartOfTheKey(int status) throws Exception {
    var base = start(status);
    var summarizer =
        new OpenAiSummarizer(MODEL, Map.of("OPENAI_API_KEY", KEY, "OPENAI_BASE_URL", base));

    Throwable thrown = null;
    try {
      summarizer.summarize(List.of("a fact"), "Summarize.");
    } catch (IllegalStateException e) {
      thrown = e;
    }

    assertThat(thrown).as("the summarizer gave up on a refusing endpoint").isNotNull();
    assertThat(calls.get()).as("calls that reached the stub").isPositive();
    var text = printed(thrown);
    assertThat(leaks(text)).as("offsets of key fragments in what the summarizer threw").isEmpty();
    assertThat(text).as("the refusal reached the message, redacted").contains("[redacted]");
  }

  @ParameterizedTest
  @ValueSource(ints = {401, 429})
  void factExtractionThrowsNoPartOfTheKey(int status) throws Exception {
    var base = start(status);
    var properties = new Properties();
    properties.setProperty("memory.facts.fail-on-error", "true");
    var extractor =
        new LlmFactExtractor(
            MODEL,
            com.integrallis.memory.api.inference.PredicateResolver.passthrough(),
            properties,
            Map.of("OPENAI_API_KEY", KEY, "OPENAI_BASE_URL", base));

    Throwable thrown = null;
    try {
      extractor.extract("Alice lives in Paris.");
    } catch (IllegalStateException e) {
      thrown = e;
    }

    assertThat(thrown).as("fact extraction failed on a refusing endpoint").isNotNull();
    assertThat(calls.get()).as("calls that reached the stub").isPositive();
    assertThat(leaks(printed(thrown)))
        .as("offsets of key fragments in what fact extraction threw")
        .isEmpty();
  }

  @Test
  void redactionRemovesEveryShapeOfTheKeyAndNothingElse() {
    var redacted = KeyRedaction.redact(refusal(), KEY);
    assertThat(leaks(redacted)).isEmpty();
    assertThat(redacted).contains("Incorrect API key provided: [redacted]");
    assertThat(redacted).contains("Header Bearer [redacted]");
    assertThat(KeyRedaction.redact(redacted, KEY)).isEqualTo(redacted);

    var plain = "{\"error\":{\"message\":\"The server had an error at task-run 12\"}}";
    assertThat(KeyRedaction.redact(plain, KEY)).isEqualTo(plain);

    // A key without the vendor's prefix: its ends, as a mask shows them, are redacted too.
    var local = "loc4Ld8Mn2Bv6Cx9Zq";
    var masked = KeyRedaction.redact("key loc4****x9Zq and ...Cx9Zq", local);
    assertThat(masked).doesNotContain("loc4").doesNotContain("x9Zq");
    assertThat(KeyRedaction.redact(null, KEY)).isEqualTo("null");
    // No configured key: the vendor-shaped patterns still apply.
    assertThat(KeyRedaction.redact("x sk-abc****wxyz Bearer t0k3n", null))
        .isEqualTo("x [redacted] Bearer [redacted]");
  }
}
