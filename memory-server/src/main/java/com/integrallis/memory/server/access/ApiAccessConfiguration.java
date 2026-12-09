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

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.ConfigurableWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Secure by default (#187): the API token and the filter that requires it.
 *
 * <ul>
 *   <li>{@code memory.server.auth} ({@code MEMORY_AUTH}): {@code token}, the default; {@code none},
 *       which serves every endpoint to anyone and logs a warning at every start; or {@code
 *       principals}, a per-principal token from {@code memory.server.principals.file} ({@code
 *       MEMORY_PRINCIPALS_FILE}) on every request, identity bound to the credential (#458 S1).
 *   <li>{@code memory.server.identity} ({@code MEMORY_IDENTITY}): {@code asserted} or {@code
 *       credential}, checked against the mode ({@link #identityResolver}).
 *   <li>{@code memory.server.token} ({@code MEMORY_TOKEN}): the token, when supplied; otherwise
 *       {@link ApiTokens} reads or generates {@code <data-dir>/token} or {@code ~/.memory/token}.
 *   <li>{@code memory.server.bind} ({@code MEMORY_BIND}): the address the server listens on, {@code
 *       127.0.0.1} unless set, and also when set but empty (#251); application.yml passes it to
 *       {@code server.address}.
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

  /** The address a blank bind means: the secure default, never every interface (#251). */
  static final String LOOPBACK = "127.0.0.1";

  @Bean
  Bind apiBind(@Value("${server.address:}") String address) {
    if (address == null || address.isBlank()) {
      // An empty MEMORY_BIND is most often a variable passed through unset, not a choice. Every
      // interface is the explicit 0.0.0.0; blank keeps the default, as a blank MEMORY_AUTH fails
      // closed rather than open.
      log.warn("memory.server.bind is empty: listening on {} only", LOOPBACK);
      return new Bind(LOOPBACK);
    }
    return new Bind(address.strip());
  }

  /**
   * Listens on the address {@link Bind} reports. Boot leaves a blank {@code server.address} unset,
   * which binds every interface; applied last, this makes the reported address the one served.
   */
  @Bean
  WebServerFactoryCustomizer<ConfigurableWebServerFactory> apiBindAddress(Bind bind) {
    return new BindCustomizer(bind);
  }

  private record BindCustomizer(Bind bind)
      implements WebServerFactoryCustomizer<ConfigurableWebServerFactory>, Ordered {
    @Override
    public void customize(ConfigurableWebServerFactory factory) {
      try {
        factory.setAddress(InetAddress.getByName(bind.address()));
      } catch (UnknownHostException e) {
        throw new IllegalArgumentException("memory.server.bind: unknown address " + bind, e);
      }
    }

    @Override
    public int getOrder() {
      return Ordered.LOWEST_PRECEDENCE;
    }
  }

  @Bean
  ApiAccess apiAccess(
      @Value("${memory.server.auth:token}") String auth,
      @Value("${memory.server.token:}") String token,
      @Value("${memory.server.data-dir:}") String dataDir,
      Bind bind) {
    var mode = ApiAccess.Mode.parse(auth);
    if (mode == ApiAccess.Mode.PRINCIPALS) {
      if (token != null && !token.isBlank()) {
        throw new IllegalArgumentException(
            "memory.server.auth=principals and memory.server.token are both set: choose one. The"
                + " server token is not a credential when identity comes from the principals"
                + " file, and a token that is configured and then refused reads as access that is"
                + " not there.");
      }
      return ApiAccess.principals();
    }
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

  /**
   * Who a credential names (#458 S1): the bootstrap token's asserted identity under {@code token}
   * and {@code none}, or the principals file's entries under {@code principals}.
   *
   * <p>{@code memory.server.identity} ({@code MEMORY_IDENTITY}) records which, and is checked
   * against the mode: {@code asserted} with {@code token} or {@code none}, {@code credential} with
   * {@code principals}; unset means the mode's own. A contradiction stops the server, as does a
   * principals file named in a mode that would not read it. In {@code token} mode on an address
   * other than loopback the server warns at every start that identity is asserted (owner decision
   * D1).
   */
  @Bean
  IdentityResolver identityResolver(
      ApiAccess access,
      @Value("${memory.server.principals.file:}") String principalsFile,
      @Value("${memory.server.identity:}") String identity,
      Bind bind) {
    var mode = ApiAccess.Mode.parse(access.mode());
    var declared = identity == null ? "" : identity.strip().toLowerCase(java.util.Locale.ROOT);
    if (!declared.isEmpty() && !declared.equals("asserted") && !declared.equals("credential")) {
      throw new IllegalArgumentException(
          "memory.server.identity must be 'asserted' or 'credential', not '" + identity + "'");
    }
    if (mode == ApiAccess.Mode.PRINCIPALS) {
      if (declared.equals("asserted")) {
        throw new IllegalArgumentException(
            "memory.server.identity=asserted contradicts memory.server.auth=principals, whose"
                + " identity is the credential's");
      }
      if (principalsFile == null || principalsFile.isBlank()) {
        throw new IllegalArgumentException(
            "memory.server.auth=principals needs memory.server.principals.file: the file of"
                + " per-principal tokens");
      }
      var file = PrincipalsFile.open(Path.of(principalsFile.strip()), java.time.Clock.systemUTC());
      log.info(
          "Credential identity: {} entries in {} (send 'Authorization: Bearer mem_<keyId>_<secret>')",
          file.size(),
          file.file());
      return IdentityResolver.principals(file);
    }
    if (declared.equals("credential")) {
      throw new IllegalArgumentException(
          "memory.server.identity=credential needs memory.server.auth=principals; under "
              + access.mode()
              + " the request names its own principal");
    }
    if (principalsFile != null && !principalsFile.isBlank()) {
      throw new IllegalArgumentException(
          "memory.server.principals.file is set but memory.server.auth is "
              + access.mode()
              + ", which does not read it: set memory.server.auth=principals or remove the file"
              + " setting");
    }
    if (mode == ApiAccess.Mode.TOKEN && !loopback(bind.address())) {
      log.warn(
          "memory.server.auth=token on {}, which is not loopback: identity is asserted, so whoever"
              + " holds the server token may name any user, agent and namespace. Issue"
              + " per-principal credentials with memory.server.auth=principals"
              + " (docs/rest-api.md, Credential identity).",
          bind.address());
    }
    return IdentityResolver.bootstrap(access);
  }

  private static boolean loopback(String address) {
    try {
      return InetAddress.getByName(address).isLoopbackAddress();
    } catch (UnknownHostException e) {
      return false;
    }
  }

  /**
   * The DNS rebinding check on every route (#678), ahead of the credential: {@code
   * memory.server.allowed-origins} ({@code MEMORY_ALLOWED_ORIGINS}) and {@code
   * memory.server.allowed-hosts} ({@code MEMORY_ALLOWED_HOSTS}), comma-separated, allow origins and
   * {@code Host} names besides the loopback ones and the bind address ({@link HostOriginFilter}).
   * The MCP endpoint reads the same filter. Refused at start under {@code auth=none} on a wildcard
   * bind with no {@code allowed-hosts}.
   */
  @Bean
  HostOriginFilter hostOriginFilter(
      Bind bind,
      ApiAccess access,
      @Value("${memory.server.allowed-origins:}") String allowedOrigins,
      @Value("${memory.server.allowed-hosts:}") String allowedHosts) {
    var hosts = list(allowedHosts);
    if (ApiAccess.Mode.parse(access.mode()) == ApiAccess.Mode.NONE
        && HostOriginFilter.wildcard(bind.address())
        && hosts.isEmpty()) {
      // Owner decision 2026-12-08: no credential and no Host check would leave DNS rebinding open.
      throw new IllegalArgumentException(
          "memory.server.auth=none on "
              + bind.address()
              + " with no memory.server.allowed-hosts: nothing would stop a web page reaching the"
              + " server by DNS rebinding. List the names clients use in"
              + " memory.server.allowed-hosts (MEMORY_ALLOWED_HOSTS), bind to loopback, or"
              + " require a credential.");
    }
    return HostOriginFilter.forBind(bind.address(), list(allowedOrigins), hosts);
  }

  private static java.util.List<String> list(String value) {
    return value == null || value.isBlank()
        ? java.util.List.of()
        : java.util.Arrays.stream(value.split(","))
            .map(String::strip)
            .filter(s -> !s.isEmpty())
            .toList();
  }

  @Bean
  ApiTokenFilter apiTokenFilter(
      IdentityResolver identity,
      ObjectProvider<RouteCredentials> delegated,
      ObjectProvider<com.integrallis.memory.security.PartitionAcls> acls) {
    // Without ACLs (a context that wires no memory) no partition has one, and the gate applies the
    // closed default (#459 S3, owner decision D2).
    return new ApiTokenFilter(identity, delegated.orderedStream().toList(), acls::getIfAvailable);
  }
}
