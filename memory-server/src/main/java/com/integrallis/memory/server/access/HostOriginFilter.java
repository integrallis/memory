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
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * DNS rebinding (#678): a request whose {@code Host} is not a name this server answers to, or whose
 * {@code Origin}, when it has one, is not an allowed origin, is refused 403 with an empty body
 * before any other filter, credential check or route sees it. Every path and every auth mode: a
 * command-line or SDK client sends no {@code Origin} and a loopback {@code Host}, so the check
 * costs it nothing, and under {@code auth=none} it is the only thing between a page in a browser
 * and the partitions.
 *
 * <p>The MCP endpoint's transport validator applies {@link #admits} too, so the two surfaces share
 * one rule and one pair of settings:
 *
 * <ul>
 *   <li>{@code Origin}: {@code http} or {@code https} on {@code localhost}, {@code 127.0.0.1} or
 *       {@code [::1]}, any port, or one of {@code memory.server.allowed-origins}. A request without
 *       an {@code Origin} is not checked; an {@code Origin} of {@code null} is not allowed.
 *   <li>{@code Host}: one of those loopback names, the bind address, or one of {@code
 *       memory.server.allowed-hosts}, any port. On a wildcard bind ({@code 0.0.0.0}, as the
 *       container image sets) the server cannot know the names it is reached by, so the {@code
 *       Host} is checked only when {@code allowed-hosts} lists them, and that is logged at start;
 *       with {@code memory.server.auth=none} as well, the server refuses to start instead ({@link
 *       ApiAccessConfiguration}).
 * </ul>
 *
 * <p>A pattern ending in {@code :*} matches its name bare or on any numeric port; any other pattern
 * matches exactly. Matching ignores case, as host names do. A request with no {@code Host} header
 * (HTTP/1.0, which no browser sends) is checked by the name the container resolved for it instead.
 */
public final class HostOriginFilter extends OncePerRequestFilter implements Ordered {

  private static final Logger log = LoggerFactory.getLogger(HostOriginFilter.class);

  /** The loopback names a browser or a local client reaches the server by. */
  static final List<String> LOOPBACK_HOSTS = List.of("localhost", "127.0.0.1", "[::1]");

  private final List<String> origins;

  /** Empty when the {@code Host} is not checked (a wildcard bind with no listed hosts). */
  private final List<String> hosts;

  private HostOriginFilter(List<String> origins, List<String> hosts) {
    this.origins = List.copyOf(new LinkedHashSet<>(origins));
    this.hosts = List.copyOf(new LinkedHashSet<>(hosts));
  }

  /** The origin patterns admitted, loopback ones first. */
  public List<String> allowedOrigins() {
    return origins;
  }

  /** The {@code Host} patterns admitted; empty when the {@code Host} is not checked. */
  public List<String> allowedHosts() {
    return hosts;
  }

  /**
   * Whether a request with this {@code Origin} and {@code Host} is admitted. The one rule, which
   * this filter applies to every route and the MCP endpoint's transport validator reuses (#678).
   *
   * @param origin the {@code Origin} header, or null when the request has none
   * @param host the {@code Host} header
   */
  public boolean admits(String origin, String host) {
    if (origin != null && !matches(origins, origin)) {
      return false;
    }
    return hosts.isEmpty() || (host != null && matches(hosts, host));
  }

  /**
   * The check for a server bound to {@code bind}, allowing {@code extraOrigins} and {@code
   * extraHosts} besides the loopback ones.
   */
  public static HostOriginFilter forBind(
      String bind, List<String> extraOrigins, List<String> extraHosts) {
    var origins = new ArrayList<String>();
    for (var host : LOOPBACK_HOSTS) {
      origins.add("http://" + host + ":*");
      origins.add("https://" + host + ":*");
    }
    origins.addAll(extraOrigins);
    var hosts = new ArrayList<String>();
    if (wildcard(bind) && extraHosts.isEmpty()) {
      log.warn(
          "memory.server: bound to {}, so the Host header of requests is not checked against DNS"
              + " rebinding; list the names clients use in memory.server.allowed-hosts to check it",
          bind);
    } else {
      LOOPBACK_HOSTS.forEach(h -> hosts.add(h + ":*"));
      if (!wildcard(bind)) {
        var named = bind.contains(":") && !bind.startsWith("[") ? "[" + bind + "]" : bind;
        hosts.add(named + ":*");
      }
      hosts.addAll(extraHosts);
    }
    return new HostOriginFilter(origins, hosts);
  }

  @Override
  public int getOrder() {
    return Ordered.HIGHEST_PRECEDENCE;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    if (admits(request.getHeader(HttpHeaders.ORIGIN), host(request))) {
      chain.doFilter(request, response);
    } else {
      refuse(response);
    }
  }

  private static String host(HttpServletRequest request) {
    var header = request.getHeader(HttpHeaders.HOST);
    if (header != null) {
      return header;
    }
    var name = request.getServerName();
    var bracketed = name.contains(":") && !name.startsWith("[") ? "[" + name + "]" : name;
    return bracketed + ":" + request.getServerPort();
  }

  /**
   * Exact, or a {@code name:*} pattern and {@code value} that name, bare or with a numeric port.
   */
  private static boolean matches(List<String> patterns, String value) {
    var candidate = value.strip().toLowerCase(Locale.ROOT);
    if (candidate.isEmpty()) {
      return false;
    }
    for (var pattern : patterns) {
      var p = pattern.toLowerCase(Locale.ROOT);
      if (p.equals(candidate)) {
        return true;
      }
      if (p.endsWith(":*")) {
        var base = p.substring(0, p.length() - 2);
        if (candidate.equals(base)
            || (candidate.startsWith(base + ":") && port(candidate.substring(base.length() + 1)))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean port(String value) {
    return !value.isEmpty() && value.chars().allMatch(c -> c >= '0' && c <= '9');
  }

  private static void refuse(HttpServletResponse response) {
    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
    response.setContentLength(0);
  }

  /** Whether {@code bind} is every interface ({@code 0.0.0.0}, {@code ::}). */
  static boolean wildcard(String bind) {
    try {
      return InetAddress.getByName(bind).isAnyLocalAddress();
    } catch (UnknownHostException e) {
      return false;
    }
  }
}
