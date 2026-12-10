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

import com.integrallis.memory.server.access.HostOriginFilter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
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

  private static final String TOKEN = "host-origin-check-token-0123456789abcdef";

  /** Boots under {@code auth=none} unless {@code args} set a key again, which then wins. */
  private static ConfigurableApplicationContext boot(String... args) {
    var settings = new java.util.LinkedHashMap<String, String>();
    for (var arg :
        List.of(
            "--server.port=0",
            "--memory.server.index=brute",
            "--memory.server.token=",
            "--memory.server.auth=none")) {
      settings.put(arg.substring(0, arg.indexOf('=')), arg);
    }
    for (var arg : args) {
      settings.put(arg.substring(0, arg.indexOf('=')), arg);
    }
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(settings.values().toArray(String[]::new));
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
      var response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      return Integer.parseInt(response.substring(0, response.indexOf('\r')).split(" ")[1]);
    }
  }

  /** {@code /api/v1/config}'s data, fetched from loopback with the token when one is given. */
  private static tools.jackson.databind.JsonNode config(int port, String token) throws Exception {
    var request =
        java.net.http.HttpRequest.newBuilder(
            java.net.URI.create("http://127.0.0.1:" + port + "/api/v1/config"));
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    var response =
        java.net.http.HttpClient.newHttpClient()
            .send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return tools.jackson.databind.json.JsonMapper.builder()
        .build()
        .readTree(response.body())
        .get("data");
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

  /**
   * With a credential, a wildcard bind may leave the names unlisted: the server cannot know the
   * names it is reached by, so the {@code Host} is not checked, but the {@code Origin} still is.
   */
  @Test
  void onAWildcardBindWithACredentialAndNoListedHostsTheHostIsNotCheckedButTheOriginIs()
      throws Exception {
    try (var app =
        boot(
            "--memory.server.bind=0.0.0.0",
            "--memory.server.auth=token",
            "--memory.server.token=" + TOKEN)) {
      var port = port(app);
      var config = "/api/v1/config";
      var bearer = "Authorization: Bearer " + TOKEN;
      assertThat(get(port, config, "memory.lan:" + port, bearer)).isEqualTo(200);
      assertThat(get(port, config, "memory.lan:" + port, bearer, "Origin: http://evil.example"))
          .isEqualTo(403);
      assertThat(config(port, TOKEN).get("allowedHosts").asString()).isEqualTo("unchecked");
    }
  }

  /**
   * Without a credential and on every interface, nothing would stand between a rebinding page and
   * the partitions, so the server refuses to start until the names clients use are listed (owner
   * decision 2026-12-08). A loopback bind, or listed names, start as before.
   */
  @Test
  void authNoneOnAWildcardBindWithoutListedHostsRefusesToStart() {
    for (var wildcard : List.of("0.0.0.0", "::")) {
      assertThatThrownBy(() -> boot("--memory.server.bind=" + wildcard).close())
          .as(wildcard)
          .hasStackTraceContaining("memory.server.allowed-hosts")
          .hasStackTraceContaining("memory.server.auth=none");
    }
  }

  @Test
  void configReportsTheOriginsAndHostsTheServerAdmits() throws Exception {
    try (var app =
        boot(
            "--memory.server.allowed-hosts=memory.internal:*",
            "--memory.server.allowed-origins=https://app.example")) {
      var port = port(app);
      var data = config(port, null);
      assertThat(data.get("allowedOrigins").asString())
          .isEqualTo(
              "http://localhost:*,https://localhost:*,http://127.0.0.1:*,https://127.0.0.1:*,"
                  + "http://[::1]:*,https://[::1]:*,https://app.example");
      assertThat(data.get("allowedHosts").asString())
          .isEqualTo("localhost:*,127.0.0.1:*,[::1]:*,memory.internal:*");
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

  /**
   * A specific bind address is a name the server answers to (#702, M3): a client on the LAN reaches
   * it by that address, so it is admitted on any port, and a neighbouring address is not.
   */
  @Test
  void aSpecificBindAddressIsAnAllowedHost() {
    var v4 = HostOriginFilter.forBind("192.168.1.5", List.of(), List.of());
    assertThat(v4.allowedHosts()).contains("192.168.1.5:*");
    assertThat(v4.admits(null, "192.168.1.5:8080")).isTrue();
    assertThat(v4.admits(null, "192.168.1.5")).isTrue();
    assertThat(v4.admits(null, "192.168.1.6:8080")).isFalse();
    assertThat(v4.admits(null, "evil.example:8080")).isFalse();

    var v6 = HostOriginFilter.forBind("fd00::5", List.of(), List.of());
    assertThat(v6.allowedHosts()).contains("[fd00::5]:*");
    assertThat(v6.admits(null, "[fd00::5]:8080")).isTrue();
    assertThat(v6.admits(null, "[fd00::6]:8080")).isFalse();
  }

  /**
   * The check runs before the credential check (#702, M5): a rebinding request without a credential
   * is refused 403 for its {@code Host}, not 401 for its missing token, so the filter order is
   * observable. A loopback request without a credential still reaches the credential check.
   */
  @Test
  void underTokenAuthAForeignHostWithoutACredentialIsRefused403Not401() throws Exception {
    try (var app = boot("--memory.server.auth=token", "--memory.server.token=" + TOKEN)) {
      var port = port(app);
      var route = "/api/v1/config";
      assertThat(get(port, route, "evil.example:" + port)).as("evil Host, no token").isEqualTo(403);
      assertThat(get(port, route, "localhost:" + port)).as("loopback, no token").isEqualTo(401);
      assertThat(get(port, route, "localhost:" + port, "Authorization: Bearer " + TOKEN))
          .as("loopback, token")
          .isEqualTo(200);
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
