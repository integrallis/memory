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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * DNS rebinding against the REST routes (#678). Under {@code auth=none} nothing but the request's
 * own headers tells a page in a browser from a local client, so a request whose {@code Host} is not
 * a loopback name or the bind address, or whose {@code Origin} is not a loopback origin or a listed
 * one, is refused 403 before any route sees it. Requests go over a raw socket because a browser
 * under rebinding sends exactly these headers, and {@code java.net.http} will not set {@code Host}.
 */
class HostOriginCheckTest {

  private static ConfigurableApplicationContext boot(String... args) {
    var all =
        new ArrayList<>(
            List.of(
                "--server.port=0",
                "--memory.server.index=brute",
                "--memory.server.token=",
                "--memory.server.auth=none"));
    all.addAll(List.of(args));
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(all.toArray(String[]::new));
  }

  private static int port(ConfigurableApplicationContext app) {
    return ((WebServerApplicationContext) app).getWebServer().getPort();
  }

  /** The status line's code for a GET of {@code path} with exactly these extra header lines. */
  private static int get(int port, String path, String host, String... headers) throws Exception {
    try (var socket = new Socket("127.0.0.1", port)) {
      var request = new StringBuilder("GET " + path + " HTTP/1.1\r\n");
      request.append("Host: ").append(host).append("\r\n");
      for (var header : headers) {
        request.append(header).append("\r\n");
      }
      request.append("Connection: close\r\n\r\n");
      socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      var status =
          new BufferedReader(
                  new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
              .readLine();
      return Integer.parseInt(status.split(" ")[1]);
    }
  }

  @Test
  void underAuthNoneAForeignHostOrOriginIsRefusedAndLoopbackIsServed() throws Exception {
    try (var app = boot()) {
      var port = port(app);
      var config = "/api/v1/config";
      assertThat(get(port, config, "evil.example")).as("Host: evil.example").isEqualTo(403);
      assertThat(get(port, config, "evil.example:" + port)).as("rebound name").isEqualTo(403);
      assertThat(get(port, config, "127.0.0.1:" + port, "Origin: http://evil.example"))
          .as("Origin: http://evil.example")
          .isEqualTo(403);
      assertThat(get(port, config, "localhost:" + port, "Origin: null"))
          .as("an opaque origin")
          .isEqualTo(403);
      assertThat(get(port, "/api/v1/memories?userId=u", "evil.example:" + port))
          .as("a data route, not only config")
          .isEqualTo(403);

      assertThat(get(port, config, "127.0.0.1:" + port))
          .as("CLI/SDK: loopback, no Origin")
          .isEqualTo(200);
      assertThat(get(port, config, "localhost:" + port)).isEqualTo(200);
      assertThat(get(port, config, "[::1]:" + port)).isEqualTo(200);
      assertThat(get(port, config, "LocalHost:" + port))
          .as("names are case-insensitive")
          .isEqualTo(200);
      assertThat(get(port, config, "localhost:" + port, "Origin: http://localhost:3000"))
          .as("a loopback origin on any port")
          .isEqualTo(200);
      assertThat(get(port, config, "127.0.0.1:" + port, "Origin: https://127.0.0.1"))
          .isEqualTo(200);
    }
  }

  @Test
  void listedHostsAndOriginsAreServedAndOnlyThose() throws Exception {
    try (var app =
        boot(
            "--memory.server.allowed-hosts=memory.internal:*",
            "--memory.server.allowed-origins=https://app.example")) {
      var port = port(app);
      var config = "/api/v1/config";
      assertThat(get(port, config, "memory.internal:" + port)).isEqualTo(200);
      assertThat(get(port, config, "localhost:" + port, "Origin: https://app.example"))
          .isEqualTo(200);
      assertThat(get(port, config, "localhost:" + port, "Origin: https://app.example:8443"))
          .as("an origin without :* matches its exact port only")
          .isEqualTo(403);
      assertThat(get(port, config, "memory.internal.evil.example:" + port)).isEqualTo(403);
      assertThat(get(port, config, "localhost:" + port, "Origin: https://app.example.evil"))
          .isEqualTo(403);
    }
  }

  @Test
  void onAWildcardBindWithoutListedHostsTheHostIsNotCheckedButTheOriginIs() throws Exception {
    try (var app = boot("--memory.server.bind=0.0.0.0")) {
      var port = port(app);
      var config = "/api/v1/config";
      assertThat(get(port, config, "memory.lan:" + port))
          .as("the server cannot know the names it is reached by")
          .isEqualTo(200);
      assertThat(get(port, config, "memory.lan:" + port, "Origin: http://evil.example"))
          .isEqualTo(403);
    }
  }

  @Test
  void onAWildcardBindListedHostsAreChecked() throws Exception {
    try (var app =
        boot("--memory.server.bind=0.0.0.0", "--memory.server.allowed-hosts=memory.lan:*")) {
      var port = port(app);
      assertThat(get(port, "/api/v1/config", "memory.lan:" + port)).isEqualTo(200);
      assertThat(get(port, "/api/v1/config", "localhost:" + port)).isEqualTo(200);
      assertThat(get(port, "/api/v1/config", "evil.example:" + port)).isEqualTo(403);
    }
  }

  @Test
  void theHealthProbesAreCheckedToo() throws Exception {
    try (var app = boot()) {
      var port = port(app);
      assertThat(get(port, "/actuator/health/liveness", "localhost:" + port)).isEqualTo(200);
      assertThat(get(port, "/actuator/health/liveness", "evil.example:" + port)).isEqualTo(403);
    }
  }
}
