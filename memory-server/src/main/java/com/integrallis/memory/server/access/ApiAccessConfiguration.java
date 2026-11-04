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
package com.integrallis.memory.server.access;

import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Secure by default (#187): the API token and the filter that requires it.
 *
 * <ul>
 *   <li>{@code memory.server.auth} ({@code MEMORY_AUTH}): {@code token}, the default, or {@code
 *       none}, which serves every endpoint to anyone and logs a warning at every start.
 *   <li>{@code memory.server.token} ({@code MEMORY_TOKEN}): the token, when supplied; otherwise
 *       {@link ApiTokens} reads or generates {@code <data-dir>/token} or {@code ~/.memory/token}.
 *   <li>{@code memory.server.bind} ({@code MEMORY_BIND}): the address the server listens on, {@code
 *       127.0.0.1} unless set; application.yml passes it to {@code server.address}.
 * </ul>
 *
 * <p>A servlet filter rather than Spring Security: the whole policy is "one bearer token, compared
 * in constant time, on every path but the probes", which a short filter states completely, against
 * a framework whose defaults (form login, sessions, CSRF, a generated password logged at start)
 * would each need switching off before the server behaved as specified.
 */
@Configuration(proxyBeanMethods = false)
public class ApiAccessConfiguration {

  private static final Logger log = LoggerFactory.getLogger(ApiAccessConfiguration.class);

  /** The listen address as {@code /api/v1/config} reports it. */
  public record Bind(String address) {}

  @Bean
  Bind apiBind(@Value("${server.address:}") String address) {
    return new Bind(address == null || address.isBlank() ? "all interfaces" : address.strip());
  }

  @Bean
  ApiAccess apiAccess(
      @Value("${memory.server.auth:token}") String auth,
      @Value("${memory.server.token:}") String token,
      @Value("${memory.server.data-dir:}") String dataDir,
      Bind bind) {
    var mode = ApiAccess.Mode.parse(auth);
    if (mode == ApiAccess.Mode.NONE) {
      if (token != null && !token.isBlank()) {
        throw new IllegalArgumentException(
            "memory.server.auth=none and memory.server.token are both set: choose one. A token"
                + " that is configured and then not required reads as protection that is absent.");
      }
      log.warn(
          "memory.server.auth=none: every endpoint is served without authentication, to anyone"
              + " who can reach {}. Remove the setting to require the API token.",
          bind.address());
      return ApiAccess.none();
    }
    var resolved =
        ApiTokens.resolve(
            token, ApiTokens.location(dataDir, Path.of(System.getProperty("user.home"))));
    log.info("API token: {} (send it as 'Authorization: Bearer <token>')", resolved.source());
    return ApiAccess.token(resolved.token(), resolved.source());
  }

  @Bean
  ApiTokenFilter apiTokenFilter(ApiAccess access, ObjectProvider<RouteCredentials> delegated) {
    return new ApiTokenFilter(access, delegated.orderedStream().toList());
  }
}
