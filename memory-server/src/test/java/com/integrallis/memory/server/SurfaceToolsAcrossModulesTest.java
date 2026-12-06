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

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Review of #588: {@code surfaces.tools=false} turns off every agent tool route the server serves,
 * not only the memory API's. The structured and guarded-structured modules each serve their own
 * tool catalog; with the switch off both answer 404 naming it, so {@code /config}'s {@code
 * surfaces.tools=false} is true of the whole server. With the switch at its default both are
 * served. Real servers on real ports, with each module enabled as an operator enables it.
 */
class SurfaceToolsAcrossModulesTest {

  @TempDir Path directory;

  private static ConfigurableApplicationContext boot(String... args) {
    var all = new java.util.ArrayList<>(java.util.List.of(args));
    all.add("--server.port=0");
    all.add("--server.address=127.0.0.1");
    all.add("--memory.server.index=brute");
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(all.toArray(String[]::new));
  }

  private ConfigurableApplicationContext structured(boolean tools) throws Exception {
    return boot(
        "--memory.server.structured.enabled=true",
        "--memory.server.structured.config=" + StructuredServerIntegrationTest.config(directory),
        "--memory.server.surfaces.tools=" + tools);
  }

  private ConfigurableApplicationContext guarded(boolean tools) throws Exception {
    return boot(
        "--memory.server.structured.enabled=false",
        "--memory.server.guarded.enabled=true",
        "--memory.server.guarded.config=" + GuardedServerIntegrationTest.config(directory),
        "--memory.server.surfaces.tools=" + tools);
  }

  @Test
  void structuredToolRoutesAreOffWithTheSwitch() throws Exception {
    try (var app = structured(false)) {
      var port = StructuredServerIntegrationTest.port(app);
      var list =
          StructuredServerIntegrationTest.call(
              port, "tenant/subject/tools", StructuredServerIntegrationTest.OWNER, null);
      assertThat(list.statusCode()).isEqualTo(404);
      assertThat(list.body()).contains("surfaces.tools");
      var invoke =
          StructuredServerIntegrationTest.call(
              port,
              "tenant/subject/tools/anything",
              StructuredServerIntegrationTest.OWNER,
              java.util.Map.of());
      assertThat(invoke.statusCode()).isEqualTo(404);
      assertThat(invoke.body()).contains("surfaces.tools");
    }
  }

  @Test
  void structuredToolRoutesAreServedByDefault() throws Exception {
    try (var app = structured(true)) {
      var list =
          StructuredServerIntegrationTest.call(
              StructuredServerIntegrationTest.port(app),
              "tenant/subject/tools",
              StructuredServerIntegrationTest.OWNER,
              null);
      assertThat(list.statusCode()).isEqualTo(200);
      assertThat(list.body()).doesNotContain("surfaces.tools");
    }
  }

  @Test
  void guardedToolRoutesAreOffWithTheSwitch() throws Exception {
    try (var app = guarded(false)) {
      var port = GuardedServerIntegrationTest.port(app);
      var list =
          GuardedServerIntegrationTest.call(
              port, "tenant/subject/bindings/db/tools", GuardedServerIntegrationTest.OWNER, null);
      assertThat(list.statusCode()).isEqualTo(404);
      assertThat(list.body()).contains("surfaces.tools");
      var invoke =
          GuardedServerIntegrationTest.call(
              port,
              "tenant/subject/bindings/db/tools/anything",
              GuardedServerIntegrationTest.OWNER,
              java.util.Map.of());
      assertThat(invoke.statusCode()).isEqualTo(404);
      assertThat(invoke.body()).contains("surfaces.tools");
    }
  }

  @Test
  void guardedToolRoutesAreServedByDefault() throws Exception {
    try (var app = guarded(true)) {
      var list =
          GuardedServerIntegrationTest.call(
              GuardedServerIntegrationTest.port(app),
              "tenant/subject/bindings/db/tools",
              GuardedServerIntegrationTest.OWNER,
              null);
      assertThat(list.body()).doesNotContain("surfaces.tools");
      assertThat(list.statusCode()).isNotEqualTo(404);
    }
  }
}
