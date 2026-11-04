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
package com.integrallis.memory.workbench;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Every key the workbench's {@code application.yml} ships is read by something on its classpath.
 * Keys carried over from the reference system (working-memory TTL, index prefix, a security switch,
 * an MCP SSE server, actuator exposure) were accepted and did nothing: the comment on {@code
 * memory.security.enabled} told a user to set {@code MEMORY_SECURITY_ENABLED=true} for the
 * hierarchy scenarios, and that changed nothing.
 */
class WorkbenchYamlKeysTest {

  /** Each prefix, with the consumer that reads it. */
  private static final Map<String, String> CONSUMED =
      Map.of(
          "spring.application.name", "Spring Boot",
          "spring.thymeleaf.", "spring-boot-starter-thymeleaf",
          "server.port", "Spring Boot's embedded server",
          "server.address", "Spring Boot's embedded server",
          "logging.level.", "Spring Boot logging");

  @Test
  void everyShippedKeyHasAConsumer() throws Exception {
    Map<String, Object> root;
    try (InputStream in = getClass().getResourceAsStream("/application.yml")) {
      root = new Yaml().load(in);
    }
    var keys = new TreeSet<String>();
    flatten("", root, keys);

    assertThat(keys)
        .allSatisfy(
            key ->
                assertThat(CONSUMED.keySet().stream().anyMatch(key::startsWith))
                    .as("a consumer for " + key)
                    .isTrue());
  }

  private static void flatten(String prefix, Object node, TreeSet<String> out) {
    if (node instanceof Map<?, ?> map) {
      map.forEach(
          (key, value) ->
              flatten(prefix.isEmpty() ? key.toString() : prefix + "." + key, value, out));
    } else {
      out.add(prefix);
    }
  }
}
