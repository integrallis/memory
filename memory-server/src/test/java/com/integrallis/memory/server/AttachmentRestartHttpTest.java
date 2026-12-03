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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * #222: a read-only attachment made over REST survives a restart of the server on the same data
 * directory. Before, attachments lived only in memory, so a restart silently widened it and the
 * principal could write again.
 */
class AttachmentRestartHttpTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final String TOKEN = "memory-server-test-token-0123456789abcdef";

  @TempDir Path temp;

  private static ConfigurableApplicationContext boot(Path data) {
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(
            List.of(
                    "--server.port=0",
                    "--memory.server.index=brute",
                    "--memory.server.data-dir=" + data)
                .toArray(String[]::new));
  }

  private static HttpResponse<String> send(
      ConfigurableApplicationContext app, String method, String path, Map<String, String> body)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Authorization", "Bearer " + TOKEN)
            .header("Content-Type", "application/json")
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
            .build();
    return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static Map<String, String> note(String text) {
    return Map.of(
        "userId", "att-reader", "memoryType", "semantic", "text", text, "authority", "AGENT");
  }

  @Test
  void aReadOnlyAttachmentStillRefusesWritesAfterARestart() throws Exception {
    var data = temp.resolve("data");
    try (var app = boot(data)) {
      assertThat(
              send(
                      app,
                      "POST",
                      "/api/v1/attachments",
                      Map.of("userId", "att-reader", "scope", "att-reader", "mode", "READ_ONLY"))
                  .statusCode())
          .isEqualTo(200);
      assertThat(send(app, "POST", "/api/v1/memories", note("Before.")).statusCode())
          .isEqualTo(403);
    }

    try (var app = boot(data)) {
      assertThat(send(app, "GET", "/api/v1/attachments?userId=att-reader", null).body())
          .contains("default/att-reader -> default/att-reader: READ_ONLY");
      assertThat(send(app, "POST", "/api/v1/memories", note("After.")).statusCode())
          .as("a write by the read-only principal after the restart")
          .isEqualTo(403);
      assertThat(
              send(
                      app,
                      "POST",
                      "/api/v1/attachments",
                      Map.of("userId", "att-reader", "scope", "att-reader", "mode", "READ_WRITE"))
                  .statusCode())
          .as("widening after the restart")
          .isEqualTo(409);
    }
  }
}
