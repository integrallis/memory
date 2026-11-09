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
package com.integrallis.memory.server.guarded;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.server.access.RouteCredentials;
import com.integrallis.memory.server.structured.StructuredAccess;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** Explicit opt-in; missing/invalid deployment policy or storage is a startup failure. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "memory.server.guarded.enabled", havingValue = "true")
public class GuardedServerConfiguration {
  @Bean
  GuardedServerSettings guardedSettings(
      @Value("${memory.server.guarded.config:}") String file,
      @Value("${memory.server.structured.enabled:false}") boolean legacyEnabled,
      ObjectMapper json)
      throws IOException {
    if (legacyEnabled)
      throw new IllegalArgumentException("Choose one structured deployment contract per process");
    if (file.isBlank())
      throw new IllegalArgumentException("Guarded memory requires a deployment config file");
    return json.readValue(Files.readString(Path.of(file)), GuardedServerSettings.class);
  }

  @Bean
  StructuredAccess guardedAccess(GuardedServerSettings settings) {
    return new StructuredAccess(settings.authenticationSettings());
  }

  /** The guarded routes authenticate with these accounts, not the server's token (#187). */
  @Bean
  RouteCredentials guardedRouteCredentials(@Qualifier("guardedAccess") StructuredAccess access) {
    return new RouteCredentials(
        "/api/v1/guarded-structured/", "guarded deployment credentials", access::admits);
  }

  @Bean(destroyMethod = "close")
  GuardedSessions guardedSessions(
      GuardedServerSettings settings,
      Embedder embedder,
      com.integrallis.memory.facade.Memory memory)
      throws IOException {
    var sessions = new GuardedSessions(settings, embedder);
    // structured.log is rewritten in the erasure purge pass, with the other stores (#317).
    memory.erasurePurge().addStep("structured.log", sessions::purge);
    memory
        .erasurePurge()
        .addRestoreGuard(
            erasure -> sessions.eraseRestored(erasure.segment(), erasure.segmentEpoch()));
    return sessions;
  }
}
