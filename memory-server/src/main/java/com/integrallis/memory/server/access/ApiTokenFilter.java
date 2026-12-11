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

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The server's front door (#187). Every request needs the API token except the readiness and
 * liveness probes; a request without it, or with any other value, gets 401 with an empty body and a
 * {@code WWW-Authenticate: Bearer} header, and never reaches a controller, a body parser or a
 * validator. Route families with their own credentials ({@link RouteCredentials}) are checked
 * against those instead. Who the credential names is the {@link IdentityResolver}'s answer, put on
 * the request as its {@link CallerBinding} (#458 S1).
 *
 * <p>Deny by default rather than "protect /api/**": a path is open only when it is exactly one of
 * the {@link #OPEN} probes, in the raw request URI and in the container's decoded, normalized form
 * alike. An encoded or dot-segment path that one reading would place under a probe and the other
 * would not is therefore not open, and is checked like any other.
 */
public final class ApiTokenFilter extends OncePerRequestFilter {

  /** What answers without a credential: the readiness and liveness probes, nothing else. */
  public static final Set<String> OPEN =
      Set.of("/actuator/health", "/actuator/health/readiness", "/actuator/health/liveness");

  private final IdentityResolver identity;
  private final List<RouteCredentials> delegated;
  private final java.util.function.Supplier<com.integrallis.memory.security.PartitionAcls> acls;

  /**
   * @param identity who a credential names (#458 S1): the bootstrap token or the principals file
   * @param delegated route families that check their own credentials instead
   * @param acls the deployment's partition ACLs (#459 S3), put on every request it resolves for the
   *     partition gate; asked per request, so the store's current ACLs are the ones consulted
   */
  public ApiTokenFilter(
      IdentityResolver identity,
      List<RouteCredentials> delegated,
      java.util.function.Supplier<com.integrallis.memory.security.PartitionAcls> acls) {
    this.identity = identity;
    this.delegated = List.copyOf(delegated);
    this.acls = java.util.Objects.requireNonNull(acls, "acls");
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var raw = rawPath(request);
    var normalized = normalizedPath(request, raw);
    if (OPEN.contains(raw) && OPEN.contains(normalized)) {
      chain.doFilter(request, response);
      return;
    }
    var authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
    for (var family : delegated) {
      if (raw.startsWith(family.prefix()) && normalized.startsWith(family.prefix())) {
        // The family's own account decides, and the route builds its principal from it; no
        // binding is put on the request, so nothing on these routes can read one.
        if (family.admits().test(authorization)) {
          chain.doFilter(request, response);
        } else {
          refuse(response);
        }
        return;
      }
    }
    var binding = identity.resolve(authorization);
    if (binding.isPresent()) {
      // The only place a credential is read (#458 S1): what it resolved to travels with the
      // request, for RequestIdentity to narrow the request's fields against.
      request.setAttribute(CallerBinding.ATTRIBUTE, binding.get());
      var held = acls.get();
      if (held != null) {
        request.setAttribute(RequestIdentity.ACLS_ATTRIBUTE, held);
      }
      // #460: the roles of a user a connector acts for come from that user's own entries.
      identity
          .principals()
          .ifPresent(file -> request.setAttribute(RequestIdentity.PRINCIPALS_ATTRIBUTE, file));
      // #457: a scope query parameter reaches the routes that bind userId as that userId.
      chain.doFilter(IdentityFields.aliasingQuery(request), response);
    } else {
      refuse(response);
    }
  }

  /** 401, the scheme, and nothing else: no body says why, or what exists behind the door. */
  private static void refuse(HttpServletResponse response) {
    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
    response.setContentLength(0);
  }

  /** The request URI as sent, without the context path: encoded, unnormalized. */
  private static String rawPath(HttpServletRequest request) {
    var uri = request.getRequestURI();
    var context = request.getContextPath();
    return context != null && !context.isEmpty() && uri.startsWith(context)
        ? uri.substring(context.length())
        : uri;
  }

  /** The path the container decoded and normalized, which is what selects a servlet. */
  private static String normalizedPath(HttpServletRequest request, String raw) {
    var servletPath = request.getServletPath();
    var pathInfo = request.getPathInfo();
    var path = (servletPath == null ? "" : servletPath) + (pathInfo == null ? "" : pathInfo);
    return path.isEmpty() ? raw : path;
  }
}
