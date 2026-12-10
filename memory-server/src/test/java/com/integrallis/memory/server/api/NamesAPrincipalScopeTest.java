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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;

/**
 * #681 item 4: {@link NamesAPrincipal} exempts a route from the {@code scope}/{@code actingFor}
 * aliases only when it marks the route's {@code userId} query parameter. On any other parameter it
 * changes nothing, so the route keeps the partition checks.
 */
class NamesAPrincipalScopeTest {

  @SuppressWarnings("unused")
  static final class Routes {
    public void onUserId(@NamesAPrincipal @RequestParam(required = false) String userId) {}

    public void onNamedUserId(@NamesAPrincipal @RequestParam("userId") String who) {}

    public void onAnotherParameter(
        @RequestParam(required = false) String userId,
        @NamesAPrincipal @RequestParam(required = false) String namespace) {}

    public void onANonQueryParameter(
        @RequestParam(required = false) String userId, @NamesAPrincipal String body) {}
  }

  private static HandlerMethod handler(String name) throws NoSuchMethodException {
    for (var method : Routes.class.getMethods()) {
      if (method.getName().equals(name)) {
        return new HandlerMethod(new Routes(), method);
      }
    }
    throw new NoSuchMethodException(name);
  }

  @Test
  void theMarkOnTheUserIdParameterNamesAPrincipal() throws Exception {
    assertThat(QueryParametersGate.namesAPrincipal(handler("onUserId"))).isTrue();
    assertThat(QueryParametersGate.namesAPrincipal(handler("onNamedUserId"))).isTrue();
  }

  @Test
  void theMarkOnAnyOtherParameterDoesNot() throws Exception {
    assertThat(QueryParametersGate.namesAPrincipal(handler("onAnotherParameter"))).isFalse();
    assertThat(QueryParametersGate.namesAPrincipal(handler("onANonQueryParameter"))).isFalse();
  }

  /**
   * Every use of the mark across the server's controllers is on a {@code userId} query parameter,
   * so none is placed where it does nothing; today the attachment list is the only one.
   */
  @Test
  void everyMarkInTheServerIsOnAUserIdQueryParameter() throws Exception {
    var scanner = new ClassPathScanningCandidateComponentProvider(false);
    scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
    var marked = new ArrayList<String>();
    for (var candidate : scanner.findCandidateComponents("com.integrallis.memory.server")) {
      var type = Class.forName(candidate.getBeanClassName());
      for (var method : type.getDeclaredMethods()) {
        for (var parameter : method.getParameters()) {
          if (parameter.isAnnotationPresent(NamesAPrincipal.class)) {
            var handler = new HandlerMethod(new Object(), method);
            assertThat(QueryParametersGate.namesAPrincipal(handler))
                .as(type.getSimpleName() + "." + method.getName() + " marks " + parameter.getName())
                .isTrue();
            marked.add(type.getSimpleName() + "." + method.getName());
          }
        }
      }
    }
    assertThat(marked).containsExactly("AttachmentController.list");
  }
}
