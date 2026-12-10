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

import com.integrallis.memory.server.access.IdentityFields;
import com.integrallis.memory.server.access.RequestIdentity;
import com.integrallis.memory.server.api.dto.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.ObjectMapper;

/**
 * Refuses a query parameter a route does not declare, with a 400 naming it (review of #477, the
 * query-string side of #471). A misspelt {@code agentid} was dropped and the request read as the
 * user, a confident answer for a different principal than the one asked about.
 *
 * <p>Runs before argument binding on every {@code /api/**} handler method. The route's parameters
 * are its {@code @RequestParam}s, by their declared name or, unnamed, by the Java parameter name. A
 * route that binds the whole parameter map takes anything and is not checked. A route that takes
 * {@code userId} also takes {@code scope} and {@code actingFor} (#457, {@link IdentityFields}),
 * which are checked here: a {@code scope} that disagrees with {@code userId} is a 400, and {@code
 * actingFor} is checked against the credential.
 */
@Configuration
public class QueryParametersGate implements WebMvcConfigurer {

  private final ObjectMapper json;
  private final Map<java.lang.reflect.Method, Set<String>> declared = new ConcurrentHashMap<>();

  public QueryParametersGate(ObjectMapper json) {
    this.json = json;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry
        .addInterceptor(
            new HandlerInterceptor() {
              @Override
              public boolean preHandle(
                  HttpServletRequest request, HttpServletResponse response, Object handler)
                  throws IOException {
                if (!(handler instanceof HandlerMethod method)) {
                  return true;
                }
                var takes = declared.computeIfAbsent(method.getMethod(), m -> paramsOf(method));
                if (takes == null || takes.contains(ANY)) {
                  return true;
                }
                var partition =
                    takes.contains(IdentityFields.USER_ID)
                        && !takes.contains(IdentityFields.SCOPE)
                        && !namesAPrincipal(method);
                if (partition) {
                  // #457: a route that takes userId takes scope, its alias, and actingFor. Checked
                  // before anything else, form fields included (review of #673): a form body's
                  // fields are parameters too, and the aliasing already read them.
                  IdentityFields.requireSingle(request);
                  IdentityFields.partition(
                      request.getParameter(IdentityFields.USER_ID),
                      request.getParameter(IdentityFields.SCOPE));
                  RequestIdentity.current()
                      .actingFor(request.getParameter(IdentityFields.ACTING_FOR));
                }
                // A form body's fields are parameters too; this API takes JSON bodies, so a form
                // post is otherwise left to the route, which refuses the media type.
                var type = request.getContentType();
                if (type != null && type.startsWith(MediaType.APPLICATION_FORM_URLENCODED_VALUE)) {
                  return true;
                }
                var unknown = new TreeSet<>(request.getParameterMap().keySet());
                if (partition) {
                  unknown.removeAll(IdentityFields.ALIASES);
                } else if (request.getAttribute(IdentityFields.QUERY_USER_ID_FROM_SCOPE) != null) {
                  // The userId this route was shown was the scope the request sent; name that.
                  unknown.remove(IdentityFields.USER_ID);
                }
                unknown.removeAll(takes);
                if (unknown.isEmpty()) {
                  return true;
                }
                response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                var takesSorted = new TreeSet<>(takes);
                json.writeValue(
                    response.getOutputStream(),
                    ApiResponse.error(
                        "unknown query parameters "
                            + unknown
                            + "; this route takes "
                            + takesSorted));
                return false;
              }
            })
        .addPathPatterns("/api/**");
  }

  private static final String ANY = "\0any";

  /**
   * Whether the handler's {@code userId} query parameter is marked {@link NamesAPrincipal}. The
   * mark on any other parameter does not count (#681): it exempts the route from the partition
   * checks only where it says which {@code userId} names a principal.
   */
  static boolean namesAPrincipal(HandlerMethod method) {
    for (MethodParameter parameter : method.getMethodParameters()) {
      if (parameter.hasParameterAnnotation(NamesAPrincipal.class)
          && IdentityFields.USER_ID.equals(queryName(parameter))) {
        return true;
      }
    }
    return false;
  }

  /** The query parameter names a handler declares; {@link #ANY} when it binds the whole map. */
  static Set<String> paramsOf(HandlerMethod method) {
    var names = new TreeSet<String>();
    for (MethodParameter parameter : method.getMethodParameters()) {
      if (!parameter.hasParameterAnnotation(RequestParam.class)) {
        continue;
      }
      if (Map.class.isAssignableFrom(parameter.getParameterType())) {
        return Set.of(ANY);
      }
      var name = queryName(parameter);
      if (name != null) {
        names.add(name);
      }
    }
    return Set.copyOf(names);
  }

  /**
   * The query parameter {@code parameter} binds: its {@code @RequestParam} name or, unnamed, the
   * Java parameter name; null when it binds none.
   */
  private static String queryName(MethodParameter parameter) {
    var param = parameter.getParameterAnnotation(RequestParam.class);
    if (param == null) {
      return null;
    }
    var name = param.name().isEmpty() ? param.value() : param.name();
    if (name.isEmpty()) {
      parameter.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
      name = parameter.getParameterName();
    }
    return name;
  }
}
