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
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The token files the CLI finds without being told ({@code $MEMORY_HOME/token}, {@code
 * ~/.memory/token}) are a local server's credential. Sent to whatever {@code --server} names, they
 * leave the machine, in cleartext over {@code http://} (#253). This stand-in server listens on one
 * of the machine's non-loopback addresses, as a remote server would.
 */
class RemoteTokenScopeTest {

  @TempDir Path home;

  private static final String TOKEN = "local-server-token-0123456789abcdef0123";

  @Test
  @Disabled("#253: which token sources may go to a non-loopback server is an owner decision")
  void anUnnamedLocalTokenFileIsNotSentToANonLoopbackServer() throws Exception {
    var address =
        NetworkInterface.networkInterfaces()
            .filter(nic -> isUp(nic) && !isLoopback(nic))
            .flatMap(NetworkInterface::inetAddresses)
            .filter(a -> a instanceof Inet4Address && !a.isLoopbackAddress())
            .findFirst();
    assumeThat(address).as("a non-loopback IPv4 address to listen on").isPresent();
    var seen = new AtomicReference<String>();
    var server = HttpServer.create(new InetSocketAddress(address.get(), 0), 0);
    server.createContext(
        "/api/v1/",
        exchange -> {
          seen.set(exchange.getRequestHeaders().getFirst("Authorization"));
          var bytes =
              "{\"success\":true,\"data\":{\"build\":\"0.0.1\",\"persistence\":\"off\"}}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          try (var out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    try {
      Files.createDirectories(home.resolve(".memory"));
      Files.writeString(home.resolve(".memory").resolve("token"), TOKEN);
      var url = "http://" + hostOf(address.get()) + ":" + server.getAddress().getPort();
      CliRun.in(home, "--server", url, "config");
      assertThat(seen.get()).as("Authorization sent to %s", url).isNull();
    } finally {
      server.stop(0);
    }
  }

  private static String hostOf(InetAddress address) {
    return address.getHostAddress();
  }

  private static boolean isUp(NetworkInterface nic) {
    try {
      return nic.isUp();
    } catch (java.net.SocketException e) {
      return false;
    }
  }

  private static boolean isLoopback(NetworkInterface nic) {
    try {
      return nic.isLoopback();
    } catch (java.net.SocketException e) {
      return true;
    }
  }
}
