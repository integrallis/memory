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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * In remote mode the CLI sends a trust credential (#515 review) from {@code
 * MEMORY_TRUST_CREDENTIAL} as {@code X-Trust-Credential} on the writes a server may raise trust
 * for: remember, update and import. It is read from the environment, never from the command line,
 * so it does not land in shell history or a process listing; without it nothing is sent.
 */
class RemoteTrustCredentialTest {

  @TempDir Path home;

  private HttpServer server;
  private final Map<String, String> credentialByPath = new ConcurrentHashMap<>();

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/",
        exchange -> {
          var presented = exchange.getRequestHeaders().getFirst("X-Trust-Credential");
          credentialByPath.put(
              exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath(),
              presented == null ? "<none>" : presented);
          var path = exchange.getRequestURI().getRawPath();
          var record =
              "{\"id\":\"m1\",\"text\":\"t\",\"memoryType\":\"semantic\",\"userId\":\"jordan\","
                  + "\"namespace\":\"default\",\"metadata\":{}}";
          var reply =
              path.endsWith("/okf/import")
                  ? "{\"success\":true,\"data\":{\"counts\":{}}}"
                  : "{\"success\":true,\"data\":" + record + "}";
          var bytes = reply.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(path.endsWith("/memories") ? 201 : 200, bytes.length);
          try (var out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Test
  void rememberAndImportSendTheCredentialFromTheEnvironment() throws Exception {
    var env = Map.of("MEMORY_TRUST_CREDENTIAL", "crm-secret");
    CliRun.in(home, env, "--server", url(), "remember", "The CRM says so.");
    var bundle = Files.createDirectories(home.resolve("bundle"));
    Files.writeString(bundle.resolve("note.md"), "---\ntype: Note\ntitle: Note\n---\n\nBody.\n");
    CliRun.in(home, env, "--server", url(), "import", "--okf", bundle.toString());

    assertThat(credentialByPath)
        .containsEntry("POST /api/v1/memories", "crm-secret")
        .containsEntry("POST /api/v1/okf/import", "crm-secret");
  }

  @Test
  void withoutTheVariableNothingIsSent() {
    CliRun.in(home, Map.of(), "--server", url(), "remember", "A plain note.");
    assertThat(credentialByPath).containsEntry("POST /api/v1/memories", "<none>");
  }
}
