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
package com.integrallis.memory.server.profile;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.api.SurfaceGate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;
import tools.jackson.databind.ObjectMapper;

/**
 * A memory built from a profile the way the server builds it (#36): retrieval and dreaming from the
 * profile's sections where it sets them, otherwise the properties at their defaults, through the
 * same {@link MemoryProfile#retrievalOr} and {@link MemoryProfile#dreamingOr} the server's beans
 * call; then {@link ProfileApplier} for every policy field.
 */
final class BuiltWithProfile {

  private BuiltWithProfile() {}

  static Memory build(Embedder embedder, MemoryProfile profile) {
    var defaults = MemoryProfile.PropertySettings.defaults();
    var dreaming = profile.dreamingOr(defaults);
    var builder =
        Memory.builder()
            .embedder(embedder)
            .retrieval(profile.retrievalOr(defaults).settings())
            .dreaming(dreaming.triggers());
    if (!dreaming.stages().isEmpty()) {
      builder.dreamStages(dreaming.stages());
    }
    return ProfileApplier.afterBuild(ProfileApplier.beforeBuild(builder, profile).build(), profile);
  }

  /**
   * What the server's {@link SurfaceGate}, built for this profile, answers a GET on the tool
   * catalog and on the projection: {@code tools=200 projection=200} when both are served (the gate
   * lets the request through to the route), 404 for one that is off.
   */
  static String surfaceStatuses(MemoryProfile profile) throws Exception {
    var gate =
        new SurfaceGate(
            profile.surfacesOr(MemoryProfile.PropertySettings.defaults()), new ObjectMapper());
    var registry =
        new InterceptorRegistry() {
          java.util.List<Object> registered() {
            return getInterceptors();
          }
        };
    gate.addInterceptors(registry);
    return "tools="
        + status(registry.registered(), "/api/v1/memories/tools")
        + " projection="
        + status(registry.registered(), "/api/v1/projection");
  }

  private static int status(java.util.List<Object> interceptors, String path) throws Exception {
    var request = new MockHttpServletRequest("GET", path);
    // The path as the dispatcher parses it before it consults a mapped interceptor.
    org.springframework.web.util.ServletRequestPathUtils.parseAndCache(request);
    var response = new MockHttpServletResponse();
    for (var interceptor : interceptors) {
      var mapped = (MappedInterceptor) interceptor;
      if (mapped.matches(request) && !mapped.preHandle(request, response, new Object())) {
        return response.getStatus();
      }
    }
    return 200;
  }
}
