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

import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.profile.MemoryProfile;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.ObjectMapper;

/**
 * Serves the optional HTTP surfaces only when they are on (#36): the agent tool routes ({@code
 * surfaces.tools}: the memory API's catalog at {@code /api/v1/memories/tools} and the structured
 * and guarded-structured modules' tool routes, {@link #TOOL_ROUTES}) and the file projection at
 * {@code /api/v1/projection} ({@code surfaces.projection}). A surface that is off answers every
 * route under it with a 404 naming its switch, before the route runs. Both are on unless the
 * profile or {@code memory.server.surfaces.*} turns them off.
 */
@Configuration
public class SurfaceGate implements WebMvcConfigurer {

  /**
   * Every agent tool route the server serves (review of #588): the memory API's catalog, and the
   * structured and guarded-structured modules' own, each only present when its module is on. One
   * switch covers all of them, so {@code surfaces.tools=false} on {@code /config} is true of the
   * whole server.
   */
  static final String[] TOOL_ROUTES = {
    "/api/v1/memories/tools",
    "/api/v1/memories/tools/**",
    "/api/v1/structured/*/*/tools",
    "/api/v1/structured/*/*/tools/**",
    "/api/v1/guarded-structured/*/*/bindings/*/tools",
    "/api/v1/guarded-structured/*/*/bindings/*/tools/**"
  };

  private final MemoryProfile.Surfaces surfaces;
  private final ObjectMapper json;

  public SurfaceGate(MemoryProfile.Surfaces surfaces, ObjectMapper json) {
    this.surfaces = surfaces;
    this.json = json;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    if (!surfaces.tools()) {
      registry
          .addInterceptor(off("tools"))
          .order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
          .addPathPatterns(TOOL_ROUTES);
    }
    if (!surfaces.projection()) {
      registry
          .addInterceptor(off("projection"))
          .order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
          .addPathPatterns("/api/v1/projection", "/api/v1/projection/**");
    }
  }

  private HandlerInterceptor off(String surface) {
    return new HandlerInterceptor() {
      @Override
      public boolean preHandle(
          HttpServletRequest request, HttpServletResponse response, Object handler)
          throws IOException {
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(
            response.getOutputStream(),
            ApiResponse.error(
                "the "
                    + surface
                    + " surface is not served by this deployment (surfaces."
                    + surface
                    + "=false)"));
        return false;
      }
    };
  }
}
