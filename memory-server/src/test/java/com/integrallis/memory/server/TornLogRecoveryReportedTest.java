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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * A torn tail repaired when the server opened its data directory is reported on {@code
 * /api/v1/config}, byte for byte (#229, #234), and a clean log reports zero: the repair is never
 * silent.
 */
class TornLogRecoveryReportedTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final String TOKEN = "memory-server-test-token-0123456789abcdef";

  @TempDir Path temp;

  private static ConfigurableApplicationContext boot(Path data, String... more) {
    var all =
        new ArrayList<>(
            List.of(
                "--server.port=0",
                "--memory.server.index=brute",
                "--memory.server.data-dir=" + data));
    all.addAll(List.of(more));
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(all.toArray(String[]::new));
  }

  private static tools.jackson.databind.JsonNode config(ConfigurableApplicationContext app)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/config"))
            .header("Authorization", "Bearer " + TOKEN)
            .GET()
            .build();
    var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    return JSON.readTree(response.body()).get("data");
  }

  @Test
  void aTornMemoriesLogTailIsReportedOnConfig() throws Exception {
    var data = temp.resolve("data");
    try (var app = boot(data)) {
      var clean = config(app);
      assertThat(clean.get("recovery.memories.tornBytesDropped").asString()).isEqualTo("0");
      assertThat(clean.get("recovery.sessions.tornBytesDropped").asString()).isEqualTo("0");
    }
    var torn = "1:P 2:k3 0: 99:trunc";
    Files.writeString(
        data.resolve("memories.log"),
        torn,
        StandardCharsets.UTF_8,
        java.nio.file.StandardOpenOption.CREATE,
        java.nio.file.StandardOpenOption.APPEND);

    try (var app = boot(data)) {
      var repaired = config(app);
      assertThat(repaired.get("recovery.memories.tornBytesDropped").asString())
          .isEqualTo(String.valueOf(torn.length()));
      assertThat(repaired.get("recovery.sessions.tornBytesDropped").asString()).isEqualTo("0");
    }
    try (var app = boot(data)) {
      assertThat(config(app).get("recovery.memories.tornBytesDropped").asString()).isEqualTo("0");
    }
  }

  @Test
  void aTornJournalLineIsReportedOnConfig() throws Exception {
    var data = temp.resolve("data");
    var journal = temp.resolve("journal.ndjson");
    var torn = "{\"v\":1,\"seq\":";
    Files.writeString(journal, torn, StandardCharsets.UTF_8);
    try (var app = boot(data, "--memory.server.audit.journal=" + journal)) {
      assertThat(config(app).get("recovery.journal.tornBytesDropped").asString())
          .isEqualTo(String.valueOf(torn.length()));
    }
    assertThat(Files.size(journal)).isZero();
    try (var app = boot(data)) {
      assertThat(config(app).get("recovery.journal.tornBytesDropped")).isNull();
    }
  }
}
