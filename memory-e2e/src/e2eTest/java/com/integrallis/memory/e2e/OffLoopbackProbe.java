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
package com.integrallis.memory.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;

/**
 * Whether the server answers on this machine's own non-loopback addresses (#187).
 *
 * <p>A server bound to 127.0.0.1 accepts only connections addressed to 127.0.0.1, so a connection
 * to one of the host's other addresses -- a LAN or VPN address, which another machine could reach
 * -- is refused. Every such address that is up is tried, IPv4 and IPv6 alike; link-local IPv6
 * addresses are left out, because reaching them needs a scope and they say nothing more. With no
 * such address on the machine there is nothing to try, and the scenario is skipped with that reason
 * rather than passed.
 */
final class OffLoopbackProbe {

  private static final int CONNECT_TIMEOUT_MS = 2000;

  private OffLoopbackProbe() {}

  static void assertNotListening(int port) {
    var addresses = candidates();
    Assumptions.assumeFalse(
        addresses.isEmpty(),
        "this machine has no non-loopback address that is up, so there is nothing to probe");
    var accepted = new ArrayList<String>();
    var refused = new ArrayList<String>();
    for (var address : addresses) {
      var target = new InetSocketAddress(address, port);
      try (var socket = new Socket()) {
        socket.connect(target, CONNECT_TIMEOUT_MS);
        accepted.add(target.toString());
      } catch (IOException expected) {
        refused.add(target + " (" + expected.getClass().getSimpleName() + ")");
      }
    }
    System.out.printf("[e2e] off-loopback probe on port %d: refused at %s%n", port, refused);
    if (!accepted.isEmpty()) {
      throw new AssertionError(
          "the server accepted connections on non-loopback addresses " + accepted);
    }
  }

  private static List<InetAddress> candidates() {
    var out = new ArrayList<InetAddress>();
    try {
      for (var nic : NetworkInterface.networkInterfaces().toList()) {
        if (!nic.isUp() || nic.isLoopback()) {
          continue;
        }
        for (var address : nic.inetAddresses().toList()) {
          if (address.isLoopbackAddress()
              || address.isAnyLocalAddress()
              || (address instanceof Inet6Address && address.isLinkLocalAddress())) {
            continue;
          }
          out.add(address);
        }
      }
    } catch (SocketException e) {
      throw new UncheckedIOException("cannot list this machine's network interfaces", e);
    }
    return out;
  }
}
