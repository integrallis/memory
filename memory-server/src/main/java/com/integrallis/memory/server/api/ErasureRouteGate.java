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
package com.integrallis.memory.server.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Keeps a disabled erasure route indistinguishable from one this build does not have, whatever the
 * request.
 *
 * <p>{@link ErasureController} answers 404 when {@code memory.server.erasure.enabled} is off, but
 * only once its handler runs, and a handler runs after its arguments are bound and validated. A
 * body the route would refuse (one missing {@code dryRun}, a malformed one, another media type) was
 * answered 400 first, which told a scan the route exists. This interceptor runs before argument
 * resolution and answers every request to {@code /api/v1/admin/erasure} and below with a bare 404,
 * no body, exactly what the controller answers. The token filter still runs first, so a caller
 * without the token gets 401 as on every other route.
 */
@Configuration
public class ErasureRouteGate implements WebMvcConfigurer {

  private final boolean enabled;

  public ErasureRouteGate(@Value("${memory.server.erasure.enabled:false}") boolean enabled) {
    this.enabled = enabled;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    if (enabled) {
      return;
    }
    registry
        .addInterceptor(
            new HandlerInterceptor() {
              @Override
              public boolean preHandle(
                  HttpServletRequest request, HttpServletResponse response, Object handler) {
                // setStatus, not sendError: an error dispatch would render a body the controller's
                // own 404 does not have.
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return false;
              }
            })
        .addPathPatterns("/api/v1/admin/erasure", "/api/v1/admin/erasure/**");
  }
}
