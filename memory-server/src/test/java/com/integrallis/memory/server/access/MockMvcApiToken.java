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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;

/**
 * Every {@code @AutoConfigureMockMvc} test sends the API token (#187), as every real client must.
 * Registered through {@code META-INF/spring/...AutoConfigureMockMvc.imports} on the test classpath,
 * Spring Boot's extension point for that annotation, so the feature tests written before the token
 * existed keep testing their features through the same filter chain the packaged server runs.
 *
 * <p>The authentication itself is tested over a real socket, without this default, in {@link
 * ApiAuthHttpTest} and {@code ApiRouteCoverageTest}.
 */
@AutoConfiguration
public class MockMvcApiToken {

  @Bean
  MockMvcBuilderCustomizer apiTokenByDefault(@Value("${memory.server.token}") String token) {
    return builder ->
        builder.defaultRequest(get("/").header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
  }
}
