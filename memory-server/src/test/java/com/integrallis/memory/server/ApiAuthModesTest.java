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

import com.integrallis.memory.server.access.ApiTokens;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * #187's two start-up paths, each booted as the packaged server boots: the generated token, which
 * lives in the data directory and survives a restart, and the explicit opt-out, which warns at
 * every start and says so on {@code /api/v1/config}.
 *
 * <p>The test classpath supplies {@code memory.server.token} (src/test/resources/config); each boot
 * here clears it, so the path under test is the one an install without that property takes.
 */
@ExtendWith(OutputCaptureExtension.class)
class ApiAuthModesTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @TempDir Path temp;

  private static ConfigurableApplicationContext boot(String... args) {
    var all = new ArrayList<>(List.of("--server.port=0", "--memory.server.index=brute"));
    all.addAll(List.of(args));
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(all.toArray(String[]::new));
  }

  private static HttpResponse<String> config(ConfigurableApplicationContext app, String token)
      throws Exception {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/config"));
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    return HTTP.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void aGeneratedTokenIsWrittenOwnerOnlyToTheDataDirectoryAndReusedOnRestart(CapturedOutput output)
      throws Exception {
    var data = temp.resolve("data");
    var file = data.resolve(ApiTokens.FILE_NAME);
    String token;
    try (var app = boot("--memory.server.token=", "--memory.server.data-dir=" + data)) {
      assertThat(file).exists();
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
          .isEqualTo("rw-------");
      token = Files.readString(file).strip();
      assertThat(config(app, null).statusCode()).isEqualTo(401);
      var served = config(app, token);
      assertThat(served.statusCode()).isEqualTo(200);
      var data1 = JSON.readTree(served.body()).get("data");
      assertThat(data1.get("auth").asString()).isEqualTo("token");
      assertThat(data1.get("authTokenSource").asString()).isEqualTo("generated " + file);
      assertThat(served.body()).doesNotContain(token);
    }
    try (var app = boot("--memory.server.token=", "--memory.server.data-dir=" + data)) {
      assertThat(Files.readString(file).strip()).isEqualTo(token);
      var served = config(app, token);
      assertThat(served.statusCode()).as("the same token after a restart").isEqualTo(200);
      assertThat(JSON.readTree(served.body()).get("data").get("authTokenSource").asString())
          .isEqualTo("file " + file);
    }
    assertThat(output.getAll()).as("the token is never logged").doesNotContain(token);
    assertThat(output.getAll()).contains("API token: generated " + file);
  }

  @Test
  void authNoneServesWithoutATokenWarnsAtEveryStartAndReportsIt(CapturedOutput output)
      throws Exception {
    for (var start = 1; start <= 2; start++) {
      var before = count(output.getAll());
      try (var app = boot("--memory.server.token=", "--memory.server.auth=none")) {
        assertThat(count(output.getAll())).as("warning at start " + start).isEqualTo(before + 1);
        var served = config(app, null);
        assertThat(served.statusCode()).isEqualTo(200);
        var data = JSON.readTree(served.body()).get("data");
        assertThat(data.get("auth").asString()).isEqualTo("none");
        assertThat(data.get("authTokenSource").asString()).isEqualTo("none");
        assertThat(data.get("bind").asString()).isEqualTo("127.0.0.1");
      }
    }
    assertThat(output.getAll()).contains("WARN");
  }

  private static int count(String log) {
    var marker = "memory.server.auth=none: every endpoint is served without authentication";
    var n = 0;
    for (var i = log.indexOf(marker); i >= 0; i = log.indexOf(marker, i + 1)) {
      n++;
    }
    return n;
  }

  @Test
  void authNoneWithATokenAlsoSetIsAStartupFailure() {
    assertThatThrownBy(() -> boot("--memory.server.auth=none").close())
        .hasStackTraceContaining("memory.server.auth=none")
        .hasStackTraceContaining("memory.server.token");
  }

  @Test
  void anUnknownAuthModeIsAStartupFailure() {
    assertThatThrownBy(() -> boot("--memory.server.auth=off").close())
        .hasStackTraceContaining("memory.server.auth");
  }
}
