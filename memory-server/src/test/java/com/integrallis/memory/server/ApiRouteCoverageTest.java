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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;

/**
 * #187's guard against a route shipping unauthenticated. Every handler method mapped in the running
 * application -- read from Spring's own {@link RequestMappingInfoHandlerMapping}s, so the list
 * cannot drift from the code -- is called over a real socket with no {@code Authorization} header
 * and with a wrong one, and must answer 401. A new controller is in the mapping the moment it is
 * written; if it is reachable without a credential, this fails and names it.
 *
 * <p>Three deployments, because three route families are mapped only when switched on: the default
 * server; the structured interface; and the guarded interface with CANTOR. The last two
 * authenticate with their own deployment credentials (docs/structured-server.md), which the token
 * filter checks before the request reaches the controller.
 *
 * <p>The one open family is readiness, {@code /actuator/health} and its probe groups, which is
 * listed here exactly so that opening anything else is a visible change to this test.
 */
class ApiRouteCoverageTest {

  /** What may answer without a credential: the readiness and liveness probes, nothing else. */
  private static final Set<String> OPEN = Set.of("/actuator/health", "/actuator/health/**");

  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @TempDir Path temp;

  /** One mapped route: a method and a pattern, and the controller that declares it. */
  record Route(String method, String pattern, String handler) implements Comparable<Route> {
    @Override
    public int compareTo(Route other) {
      return toString().compareTo(other.toString());
    }

    @Override
    public String toString() {
      return method + " " + pattern + " (" + handler + ")";
    }

    /** A concrete path for the pattern: each variable and wildcard becomes a plain segment. */
    String path() {
      return pattern.replaceAll("\\{[^}]+}", "x").replace("/**", "/x").replace("/*", "/x");
    }
  }

  @Test
  void everyRouteOfTheDefaultServerRefusesWithoutTheToken() {
    try (var app =
        new org.springframework.boot.builder.SpringApplicationBuilder(
                MemoryServerApplication.class,
                StructuredServerIntegrationTest.DeterministicInference.class)
            .profiles("test")
            .run("--server.port=0", "--memory.server.index=brute")) {
      var routes = assertEveryRouteRefuses(app);
      assertThat(routes.stream().filter(r -> r.pattern().startsWith("/api/")))
          .as("the default server's /api routes")
          .hasSizeGreaterThanOrEqualTo(41);
      // The CLI's read routes (#128 C1), named so that their coverage is visible here.
      assertThat(routes.stream().map(Route::pattern))
          .contains(
              "/api/v1/records",
              "/api/v1/records/{id}",
              "/api/v1/records/{id}/versions",
              "/api/v1/journal");
    }
  }

  @Test
  void everyRouteOfTheStructuredDeploymentRefusesWithoutItsCredential() throws Exception {
    try (var app =
        StructuredServerIntegrationTest.boot(StructuredServerIntegrationTest.config(temp))) {
      var routes = assertEveryRouteRefuses(app);
      assertThat(routes).anyMatch(r -> r.pattern().startsWith("/api/v1/structured/"));
    }
  }

  @Test
  void everyRouteOfTheGuardedAndCantorDeploymentRefusesWithoutItsCredential() throws Exception {
    try (var app =
        new org.springframework.boot.builder.SpringApplicationBuilder(
                MemoryServerApplication.class,
                StructuredServerIntegrationTest.DeterministicInference.class)
            .profiles("test")
            .run(
                "--server.port=0",
                "--memory.server.index=brute",
                "--memory.server.guarded.enabled=true",
                "--memory.server.guarded.config=" + GuardedServerIntegrationTest.config(temp),
                "--memory.server.cantor.enabled=true")) {
      var routes = assertEveryRouteRefuses(app);
      assertThat(routes).anyMatch(r -> r.pattern().startsWith("/api/v1/guarded-structured/"));
      assertThat(routes).anyMatch(r -> r.pattern().startsWith("/api/v1/cantor/"));
    }
  }

  /**
   * Calls every mapped route without a credential and with a wrong one, and asserts 401; returns
   * the routes, so a caller can also assert that the enumeration found what it should.
   */
  private static Set<Route> assertEveryRouteRefuses(ConfigurableApplicationContext app) {
    var port = ((WebServerApplicationContext) app).getWebServer().getPort();
    var routes = routes(app);
    // Every @RestController the application holds contributed at least one route: an enumeration
    // that silently missed a handler mapping would otherwise pass with nothing checked.
    var controllers = new TreeSet<String>();
    app.getBeansWithAnnotation(RestController.class)
        .values()
        .forEach(
            bean ->
                controllers.add(
                    org.springframework.aop.support.AopUtils.getTargetClass(bean).getName()));
    var covered = new TreeSet<String>();
    routes.forEach(r -> covered.add(r.handler()));
    assertThat(covered).as("controllers with a checked route").containsAll(controllers);

    var open = new ArrayList<Route>();
    var unauthenticated = new ArrayList<String>();
    for (var route : routes) {
      if (OPEN.contains(route.pattern())) {
        open.add(route);
        continue;
      }
      for (var authorization : List.of("", "Bearer not-the-token-" + "0".repeat(40))) {
        var status = call(port, route, authorization);
        if (status != 401) {
          unauthenticated.add(
              route
                  + " answered "
                  + status
                  + (authorization.isEmpty() ? " without a token" : " to a wrong token"));
        }
      }
    }
    assertThat(unauthenticated).as("routes reachable without a credential").isEmpty();
    assertThat(open.stream().map(Route::pattern).distinct())
        .as("the open routes are the readiness probes")
        .containsExactlyInAnyOrderElementsOf(OPEN);
    return new TreeSet<>(routes);
  }

  private static List<Route> routes(ConfigurableApplicationContext app) {
    var routes = new ArrayList<Route>();
    app.getBeansOfType(RequestMappingInfoHandlerMapping.class)
        .values()
        .forEach(
            mapping ->
                mapping
                    .getHandlerMethods()
                    .forEach(
                        (info, method) -> {
                          var methods = info.getMethodsCondition().getMethods();
                          var verbs =
                              methods.isEmpty()
                                  ? Set.of(RequestMethod.GET, RequestMethod.POST)
                                  : methods;
                          for (var pattern : info.getPatternValues()) {
                            for (var verb : verbs) {
                              routes.add(
                                  new Route(verb.name(), pattern, method.getBeanType().getName()));
                            }
                          }
                        }));
    assertThat(routes).as("mapped routes").isNotEmpty();
    return routes;
  }

  private static int call(int port, Route route, String authorization) {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + route.path()))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .method(route.method(), HttpRequest.BodyPublishers.ofString("{}"));
    if (!authorization.isEmpty()) {
      builder.header("Authorization", authorization);
    }
    try {
      return HTTP.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(route + " failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
