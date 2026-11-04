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

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Every opted-in hosted stage sends its requests where {@code OPENAI_BASE_URL} points (#252), as
 * fact extraction already does. An operator who points it at a local OpenAI-compatible server must
 * not have the summarizer and reranker send memory text and the key to the vendor regardless.
 *
 * <p>Each stage runs in a child JVM, because the base URL and key come from the environment. The
 * child's HTTPS traffic goes to a closed local proxy port, so a stage that ignores the base URL
 * fails locally and nothing leaves the machine.
 */
class HostedBaseUrlTest {

  private HttpServer stub;
  private final ConcurrentLinkedQueue<String> paths = new ConcurrentLinkedQueue<>();

  @BeforeEach
  void start() throws Exception {
    stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    stub.createContext(
        "/",
        exchange -> {
          paths.add(exchange.getRequestURI().getPath());
          var body =
              "{\"model\":\"gpt-4o-mini-2024-07-18\",\"choices\":[{\"message\":"
                  + "{\"content\":\"[0]\"}}]}";
          var bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    stub.start();
  }

  @AfterEach
  void stop() {
    stub.stop(0);
  }

  @ParameterizedTest
  @ValueSource(strings = {"summarizer", "reranker", "facts"})
  void theStageCallsTheConfiguredBaseUrl(String stage) throws Exception {
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var command = new ArrayList<String>();
    command.add(java);
    command.add("-Dhttps.proxyHost=127.0.0.1");
    command.add("-Dhttps.proxyPort=9");
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(HostedStageProbe.class.getName());
    command.add(stage);
    var builder = new ProcessBuilder(command).redirectErrorStream(true);
    builder.environment().put("OPENAI_API_KEY", "test-key-not-a-real-one");
    builder
        .environment()
        .put("OPENAI_BASE_URL", "http://127.0.0.1:" + stub.getAddress().getPort() + "/v1");
    var process = builder.start();
    var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(120, TimeUnit.SECONDS)).isTrue();

    assertThat(List.copyOf(paths))
        .as("requests the %s sent to OPENAI_BASE_URL; child said: %s", stage, output)
        .contains("/v1/chat/completions");
  }
}
