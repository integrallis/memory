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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * #61 through the server: {@code memory.server.storage.backend} set, a memory and an attachment
 * written over REST, the server stopped; a second server on an <em>empty</em> data directory and
 * the same bucket answers with them, its logs and vector generation byte-identical to the first's,
 * and {@code /api/v1/config} reports the floor (and that this boot restored from it). With the
 * backend off, the same second boot finds nothing: the switch is observable.
 */
class ObjectStorageRestoreHttpTest {

  static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final String TOKEN = "memory-server-test-token-0123456789abcdef";

  @TempDir Path temp;

  static ConfigurableApplicationContext boot(Path data, String... storage) {
    var args = new ArrayList<>(List.of("--server.port=0", "--memory.server.index=vectors"));
    args.add("--memory.server.data-dir=" + data);
    args.addAll(List.of(storage));
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(args.toArray(String[]::new));
  }

  static HttpResponse<String> send(
      ConfigurableApplicationContext app, String method, String path, Object body)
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

  @SuppressWarnings("unchecked")
  static Map<String, String> config(ConfigurableApplicationContext app) throws Exception {
    var response = send(app, "GET", "/api/v1/config", null);
    assertThat(response.statusCode()).isEqualTo(200);
    return (Map<String, String>) JSON.readValue(response.body(), Map.class).get("data");
  }

  static String search(ConfigurableApplicationContext app, String user, String query)
      throws Exception {
    var response =
        send(
            app,
            "POST",
            "/api/v1/memories/search",
            Map.of("userId", user, "query", query, "limit", 5));
    assertThat(response.statusCode()).isEqualTo(200);
    return response.body();
  }

  static Map<String, String> hashes(Path root) throws Exception {
    var out = new TreeMap<String, String>();
    try (var files = Files.walk(root)) {
      for (var file : files.filter(Files::isRegularFile).toList()) {
        var name = root.relativize(file).toString();
        if (name.endsWith(".log") || name.startsWith("vectors/")) {
          out.put(
              name,
              HexFormat.of()
                  .formatHex(
                      MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
        }
      }
    }
    return out;
  }

  private String[] storage(Path bucket) {
    return new String[] {
      "--memory.server.storage.backend=local-file",
      "--memory.server.storage.path=" + bucket,
      "--memory.server.storage.prefix=tenants/acme/",
      "--memory.server.storage.commit-interval=PT0.2S"
    };
  }

  @Test
  void aServerOnAnEmptyDataDirectoryRestoresTheScopeFromTheBucket() throws Exception {
    var bucket = temp.resolve("bucket");
    var first = temp.resolve("first");
    try (var app = boot(first, storage(bucket))) {
      var stored =
          send(
              app,
              "POST",
              "/api/v1/memories",
              Map.of(
                  "userId",
                  "floor-user",
                  "memoryType",
                  "semantic",
                  "text",
                  "Jordan keeps bees on the roof in Lisbon.",
                  "authority",
                  "AGENT"));
      assertThat(stored.statusCode()).isEqualTo(201);
      assertThat(
              send(
                      app,
                      "POST",
                      "/api/v1/attachments",
                      Map.of("userId", "floor-user", "scope", "floor-user", "mode", "READ_ONLY"))
                  .statusCode())
          .isEqualTo(200);
      var config = config(app);
      assertThat(config)
          .containsEntry("storage.backend", "local-file")
          .containsEntry("storage.prefix", "tenants/acme/")
          .containsEntry("storage.path", bucket.toString())
          .containsEntry("storage.restoredFromBucket", "false")
          .containsEntry("storage.vectors", "shipped to tenants/acme/vectors/");
      assertThat(config.keySet()).noneMatch(key -> key.toLowerCase().contains("secret"));
    }
    var written = hashes(first);
    assertThat(written).containsKeys("memories.log", "attachments.log");

    var second = temp.resolve("second");
    try (var app = boot(second, storage(bucket))) {
      var config = config(app);
      assertThat(config).containsEntry("storage.restoredFromBucket", "true");
      System.out.println(
          "[ObjectStorageRestoreHttpTest] restore took "
              + config.get("storage.restoreMillis")
              + " ms (generation "
              + config.get("storage.restoredGeneration")
              + ")");
      var restored = hashes(second);
      for (var log : List.of("memories.log", "sessions.log", "attachments.log", "erasures.log")) {
        assertThat(restored.get(log)).as(log).isEqualTo(written.get(log));
      }
      var currentVectors =
          restored.keySet().stream()
              .filter(name -> name.startsWith("vectors/gen-"))
              .map(name -> name.substring(0, name.indexOf('/', "vectors/".length())))
              .max(String::compareTo)
              .orElseThrow();
      restored.entrySet().stream()
          .filter(e -> e.getKey().startsWith(currentVectors + "/"))
          .forEach(e -> assertThat(e.getValue()).as(e.getKey()).isEqualTo(written.get(e.getKey())));

      assertThat(search(app, "floor-user", "bees on the roof"))
          .contains("Jordan keeps bees on the roof in Lisbon.");
      assertThat(send(app, "GET", "/api/v1/attachments", null).body())
          .contains("default/floor-user -> default/floor-user: READ_ONLY");
    }
  }

  @Test
  void withTheBackendOffNothingIsShippedAndAnEmptyDirectoryStartsEmpty() throws Exception {
    var bucket = temp.resolve("bucket");
    try (var app = boot(temp.resolve("first"))) {
      send(
          app,
          "POST",
          "/api/v1/memories",
          Map.of(
              "userId",
              "floor-user",
              "memoryType",
              "semantic",
              "text",
              "Jordan keeps bees on the roof in Lisbon.",
              "authority",
              "AGENT"));
      assertThat(config(app)).containsEntry("storage.backend", "none");
    }
    assertThat(Files.exists(bucket)).isFalse();
    try (var app = boot(temp.resolve("second"), storage(bucket))) {
      assertThat(config(app)).containsEntry("storage.restoredFromBucket", "false");
      assertThat(search(app, "floor-user", "bees on the roof")).doesNotContain("Jordan keeps bees");
    }
  }

  @Test
  void anUnknownOrUnavailableBackendRefusesToBoot() {
    assertThatThrownBy(() -> boot(temp.resolve("a"), "--memory.server.storage.backend=gcs").close())
        .hasStackTraceContaining("unknown memory.server.storage.backend 'gcs'");
    assertThatThrownBy(
            () ->
                boot(
                        temp.resolve("b"),
                        "--memory.server.storage.backend=azure",
                        "--memory.server.storage.bucket=c")
                    .close())
        .hasStackTraceContaining("vectors 0.1.37");
  }
}
