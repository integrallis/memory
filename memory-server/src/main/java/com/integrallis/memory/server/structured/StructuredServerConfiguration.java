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
package com.integrallis.memory.server.structured;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.server.access.RouteCredentials;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** Explicit opt-in; missing/invalid deployment policy or storage is a startup failure. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "memory.server.structured.enabled", havingValue = "true")
public class StructuredServerConfiguration {
  @Bean
  StructuredServerSettings structuredSettings(
      @Value("${memory.server.structured.config:}") String file, ObjectMapper json)
      throws IOException {
    if (file.isBlank())
      throw new IllegalArgumentException("Structured memory requires a deployment config file");
    return json.readValue(Files.readString(Path.of(file)), StructuredServerSettings.class);
  }

  @Bean
  StructuredAccess structuredAccess(StructuredServerSettings settings) {
    return new StructuredAccess(settings);
  }

  /** The structured routes authenticate with these accounts, not the server's token (#187). */
  @Bean
  RouteCredentials structuredRouteCredentials(StructuredAccess access) {
    return new RouteCredentials(
        "/api/v1/structured/", "structured deployment credentials", access::admits);
  }

  @Bean(destroyMethod = "close")
  StructuredSessions structuredSessions(
      StructuredServerSettings settings,
      Embedder embedder,
      com.integrallis.memory.facade.Memory memory)
      throws IOException {
    var sessions = new StructuredSessions(settings, embedder);
    // structured.log is rewritten in the erasure purge pass, with the other stores (#317).
    memory.erasurePurge().addStep("structured.log", sessions::purge);
    memory
        .erasurePurge()
        .addRestoreGuard(
            erasure -> sessions.eraseRestored(erasure.segment(), erasure.segmentEpoch()));
    return sessions;
  }
}
