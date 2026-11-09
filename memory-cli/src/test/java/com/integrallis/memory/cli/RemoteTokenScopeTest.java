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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Which credential goes to which server (#253). The token files the CLI finds without being told
 * ({@code $MEMORY_HOME/token}, {@code ~/.memory/token}) are a local server's credential: they go to
 * a loopback server only. A token the caller names ({@code MEMORY_TOKEN}, {@code
 * MEMORY_TOKEN_FILE}) goes to the server named, but never over plain {@code http://} to a
 * non-loopback host unless {@code --insecure-token} says so, and never along a redirect.
 *
 * <p>Every case observes the request headers a stand-in server actually received. The "remote"
 * stand-ins listen on one of the machine's non-loopback IPv4 addresses, as another host would; the
 * HTTPS one serves a certificate generated for that address with the JDK's keytool, trusted for the
 * duration of this class through the default {@link SSLContext}.
 */
class RemoteTokenScopeTest {

  @TempDir Path home;

  private static final String LOCAL_TOKEN = "local-server-token-0123456789abcdef0123";
  private static final String NAMED_TOKEN = "named-remote-token-0123456789abcdef0123";
  private static final String NONE = "<no Authorization header>";
  private static final String OK_BODY =
      "{\"success\":true,\"data\":{\"build\":\"0.0.1\",\"persistence\":\"off\"}}";

  private static SSLContext originalDefault;
  private static SSLContext trusting;

  @AfterAll
  static void restoreTheDefaultSslContext() {
    if (originalDefault != null) {
      SSLContext.setDefault(originalDefault);
    }
  }

  // ------------------------------------------------------------------ the local token file

  @Test
  void theLocalTokenFileGoesToALoopbackServer() throws Exception {
    writeLocalTokenFile();
    try (var local = StandIn.http(InetAddress.getLoopbackAddress())) {
      var byAddress = CliRun.in(home, "--server", local.url(), "config");
      assertThat(byAddress.exit()).as(byAddress.err()).isZero();
      var byName =
          CliRun.in(
              home, "--server", "http://localhost:" + local.port() + "/", "config", "-o", "json");
      assertThat(byName.exit()).as(byName.err()).isZero();
      assertThat(local.authorizations())
          .as("Authorization seen by %s", local.url())
          .isNotEmpty()
          .containsOnly("Bearer " + LOCAL_TOKEN);
    }
  }

  @Test
  void theLocalTokenFileIsNotSentToANonLoopbackServerOverHttp() throws Exception {
    writeLocalTokenFile();
    try (var remote = StandIn.http(remoteAddress())) {
      var run = CliRun.in(home, "--server", remote.url(), "config");
      assertThat(run.exit()).as(run.err()).isZero();
      assertThat(remote.authorizations())
          .as("Authorization seen by %s", remote.url())
          .isNotEmpty()
          .containsOnly(NONE);
    }
  }

  @Test
  void theLocalTokenFileIsNotSentToANonLoopbackServerOverHttps() throws Exception {
    writeLocalTokenFile();
    Files.writeString(home.resolve("token"), LOCAL_TOKEN);
    try (var remote = StandIn.https(remoteAddress())) {
      var run = CliRun.in(home, "--server", remote.url(), "config");
      assertThat(run.exit()).as(run.err()).isZero();
      assertThat(remote.authorizations())
          .as("Authorization seen by %s", remote.url())
          .isNotEmpty()
          .containsOnly(NONE);
    }
  }

  @Test
  void a401FromANonLoopbackServerSaysWhyTheLocalTokenFileWasNotSent() throws Exception {
    writeLocalTokenFile();
    try (var remote = StandIn.https(remoteAddress())) {
      remote.status = 401;
      var run = CliRun.in(home, "--server", remote.url(), "config", "-o", "json");
      assertThat(run.exit()).isEqualTo(ExitCode.ERROR.code());
      assertThat(run.errorJson().get("message").asString())
          .contains("401")
          .contains(home.resolve(".memory").resolve("token").toString())
          .contains("not loopback")
          .contains("MEMORY_TOKEN");
      assertThat(run.out() + run.err()).doesNotContain(LOCAL_TOKEN);
      assertThat(remote.authorizations()).containsOnly(NONE);
    }
  }

  // ------------------------------------------------------------------ a token the caller names

  @Test
  void aNamedTokenGoesToANonLoopbackServerOverHttps() throws Exception {
    writeLocalTokenFile();
    var file = Files.writeString(home.resolve("remote-token"), NAMED_TOKEN + "\n");
    try (var remote = StandIn.https(remoteAddress())) {
      var fromVariable =
          CliRun.in(home, Map.of("MEMORY_TOKEN", NAMED_TOKEN), "--server", remote.url(), "config");
      assertThat(fromVariable.exit()).as(fromVariable.err()).isZero();
      var fromFile =
          CliRun.in(
              home,
              Map.of("MEMORY_TOKEN_FILE", file.toString()),
              "--server",
              remote.url(),
              "config");
      assertThat(fromFile.exit()).as(fromFile.err()).isZero();
      assertThat(remote.authorizations())
          .as("Authorization seen by %s", remote.url())
          .hasSize(2)
          .containsOnly("Bearer " + NAMED_TOKEN);
    }
  }

  @Test
  void aNamedTokenIsNeverSentOverPlainHttpToANonLoopbackServer() throws Exception {
    try (var remote = StandIn.http(remoteAddress())) {
      var run =
          CliRun.in(
              home,
              Map.of("MEMORY_TOKEN", NAMED_TOKEN),
              "--server",
              remote.url(),
              "config",
              "-o",
              "json");
      assertThat(run.exit()).isEqualTo(ExitCode.INSECURE_TRANSPORT.code());
      assertThat(run.errorJson().get("code").asString()).isEqualTo("INSECURE_TRANSPORT");
      assertThat(run.errorJson().get("message").asString())
          .contains(remote.url())
          .contains("https")
          .contains("--insecure-token")
          .contains("env MEMORY_TOKEN");
      assertThat(run.out() + run.err()).doesNotContain(NAMED_TOKEN);
      assertThat(remote.authorizations()).as("requests that reached %s", remote.url()).isEmpty();
    }
  }

  @Test
  void insecureTokenSendsANamedTokenOverPlainHttpWhenAsked() throws Exception {
    try (var remote = StandIn.http(remoteAddress())) {
      var run =
          CliRun.in(
              home,
              Map.of("MEMORY_TOKEN", NAMED_TOKEN),
              "--server",
              remote.url(),
              "--insecure-token",
              "config");
      assertThat(run.exit()).as(run.err()).isZero();
      assertThat(remote.authorizations()).isNotEmpty().containsOnly("Bearer " + NAMED_TOKEN);
    }
  }

  @Test
  void insecureTokenDoesNotWidenTheLocalTokenFile() throws Exception {
    writeLocalTokenFile();
    try (var remote = StandIn.http(remoteAddress())) {
      var run = CliRun.in(home, "--server", remote.url(), "--insecure-token", "config");
      assertThat(run.exit()).as(run.err()).isZero();
      assertThat(remote.authorizations()).isNotEmpty().containsOnly(NONE);
    }
  }

  // ------------------------------------------------------------------ redirects

  @Test
  void aRedirectNeverCarriesTheTokenToAnotherOrigin() throws Exception {
    writeLocalTokenFile();
    try (var target = StandIn.http(InetAddress.getLoopbackAddress());
        var local = StandIn.http(InetAddress.getLoopbackAddress())) {
      local.status = 307;
      local.location = target.url() + "/api/v1/config";
      for (var variables : List.of(Map.<String, String>of(), Map.of("MEMORY_TOKEN", NAMED_TOKEN))) {
        var run = CliRun.in(home, variables, "--server", local.url(), "config", "-o", "json");
        assertThat(run.exit()).isEqualTo(ExitCode.ERROR.code());
        assertThat(run.errorJson().get("message").asString())
            .contains("307")
            .contains("redirect")
            .contains(target.url());
      }
      assertThat(local.authorizations())
          .containsExactly("Bearer " + LOCAL_TOKEN, "Bearer " + NAMED_TOKEN);
      assertThat(target.authorizations())
          .as("requests that followed the redirect to %s", target.url())
          .isEmpty();
    }
  }

  /** Loopback is decided from the URL alone: no DNS lookup, so no name can resolve its way in. */
  @Test
  void loopbackIsLocalhostOrALoopbackLiteralAndNothingElse() {
    for (var url :
        List.of(
            "http://localhost:8080",
            "http://LOCALHOST",
            "http://127.0.0.1:1",
            "http://127.1.2.3",
            "http://[::1]:8080")) {
      assertThat(ServerToken.isLoopback(java.net.URI.create(url))).as(url).isTrue();
    }
    for (var url :
        List.of(
            "http://localhost.example.com",
            "http://127.0.0.1.example.com",
            "http://10.0.0.1",
            "http://0.0.0.0",
            "http://[::]",
            "http://[fe80::1]",
            "https://memory.example.com")) {
      assertThat(ServerToken.isLoopback(java.net.URI.create(url))).as(url).isFalse();
    }
  }

  // ------------------------------------------------------------------ fixtures

  private void writeLocalTokenFile() throws Exception {
    // CliRun's user home is `home`, so this is ~/.memory/token: where a server run by this user
    // without a data directory writes its generated token.
    Files.createDirectories(home.resolve(".memory"));
    Files.writeString(home.resolve(".memory").resolve("token"), LOCAL_TOKEN);
  }

  private static InetAddress remoteAddress() throws SocketException {
    var address =
        NetworkInterface.networkInterfaces()
            .filter(nic -> isUp(nic) && !isLoopback(nic))
            .flatMap(NetworkInterface::inetAddresses)
            .filter(a -> a instanceof Inet4Address && !a.isLoopbackAddress())
            .findFirst();
    assumeThat(address).as("a non-loopback IPv4 address to listen on").isPresent();
    return address.get();
  }

  private static boolean isUp(NetworkInterface nic) {
    try {
      return nic.isUp();
    } catch (SocketException e) {
      return false;
    }
  }

  private static boolean isLoopback(NetworkInterface nic) {
    try {
      return nic.isLoopback();
    } catch (SocketException e) {
      return true;
    }
  }

  /**
   * A context serving a self-signed certificate for {@code address} and trusting only it, made the
   * JVM default so the CLI's HTTP client, which takes the default, verifies against it.
   */
  private static synchronized SSLContext trustingContextFor(InetAddress address) throws Exception {
    if (trusting != null) {
      return trusting;
    }
    var dir = Files.createTempDirectory("remote-token-scope-tls");
    var keystore = dir.resolve("server.p12");
    var password = "changeit";
    var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
    var process =
        new ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias",
                "server",
                "-keyalg",
                "EC",
                "-groupname",
                "secp256r1",
                "-dname",
                "CN=remote-token-scope",
                "-ext",
                "SAN=ip:" + address.getHostAddress(),
                "-validity",
                "2",
                "-storetype",
                "PKCS12",
                "-keystore",
                keystore.toString(),
                "-storepass",
                password)
            .redirectErrorStream(true)
            .start();
    String output;
    try (InputStream in = process.getInputStream()) {
      output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("keytool finished").isTrue();
    assertThat(process.exitValue()).as("keytool: %s", output).isZero();

    var keys = KeyStore.getInstance("PKCS12");
    try (var in = Files.newInputStream(keystore)) {
      keys.load(in, password.toCharArray());
    }
    var trusted = KeyStore.getInstance(KeyStore.getDefaultType());
    trusted.load(null, null);
    trusted.setCertificateEntry("server", keys.getCertificate("server"));
    var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keyManagers.init(keys, password.toCharArray());
    var trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trustManagers.init(trusted);
    var context = SSLContext.getInstance("TLS");
    context.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
    originalDefault = SSLContext.getDefault();
    SSLContext.setDefault(context);
    trusting = context;
    return context;
  }

  /** A stand-in memory-server that records the Authorization header of every request it gets. */
  private static final class StandIn implements AutoCloseable {
    private final HttpServer server;
    private final String scheme;
    private final List<String> seen = Collections.synchronizedList(new ArrayList<>());
    volatile int status = 200;
    volatile String location;

    private StandIn(HttpServer server, String scheme) {
      this.server = server;
      this.scheme = scheme;
      server.createContext(
          "/",
          exchange -> {
            seen.add(
                Optional.ofNullable(exchange.getRequestHeaders().getFirst("Authorization"))
                    .orElse(NONE));
            if (location != null) {
              exchange.getResponseHeaders().add("Location", location);
            }
            if (status != 200) {
              exchange.sendResponseHeaders(status, -1);
              exchange.close();
              return;
            }
            var bytes = OK_BODY.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
              out.write(bytes);
            }
          });
      server.start();
    }

    static StandIn http(InetAddress address) throws Exception {
      return new StandIn(HttpServer.create(new InetSocketAddress(address, 0), 0), "http");
    }

    static StandIn https(InetAddress address) throws Exception {
      var server = HttpsServer.create(new InetSocketAddress(address, 0), 0);
      server.setHttpsConfigurator(new HttpsConfigurator(trustingContextFor(address)));
      return new StandIn(server, "https");
    }

    int port() {
      return server.getAddress().getPort();
    }

    String url() {
      return scheme + "://" + server.getAddress().getAddress().getHostAddress() + ":" + port();
    }

    /** One entry per request received: its Authorization header, or {@link #NONE}. */
    List<String> authorizations() {
      synchronized (seen) {
        return List.copyOf(seen);
      }
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }
}
