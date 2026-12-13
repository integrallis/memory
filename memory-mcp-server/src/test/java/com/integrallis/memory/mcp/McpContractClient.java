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
package com.integrallis.memory.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.facade.Memory;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Both pinned SDK transports, real newline-delimited JSON-RPC, and the shipped server binding. A
 * child JVM relays bytes between client stdio and a loopback socket. That leaves the host's memory
 * in this JVM so contract fixtures can inspect durable effects and change attachments, without
 * replacing either MCP transport or implementing a mock protocol.
 */
final class McpContractClient implements AutoCloseable {
  private final ServerSocket listener;
  private final AtomicReference<Socket> connection = new AtomicReference<>();
  private final CompletableFuture<com.integrallis.memory.mcp.server.McpMemoryServer> server =
      new CompletableFuture<>();
  private McpSyncClient client;

  McpContractClient(Memory memory, String tenant, String user, List<MemoryToolSpec> extra)
      throws Exception {
    listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
    listener.setSoTimeout(15_000);
    Thread.startVirtualThread(
        () -> {
          try {
            var socket = listener.accept();
            connection.set(socket);
            socket.setTcpNoDelay(true);
            var transport =
                new StdioServerTransportProvider(
                    McpJsonDefaults.getMapper(), socket.getInputStream(), socket.getOutputStream());
            server.complete(
                com.integrallis.memory.mcp.server.McpMemoryServer.builder(memory, tenant, user)
                    .tools(extra)
                    .build(transport));
          } catch (Exception failed) {
            server.completeExceptionally(failed);
          }
        });
    try {
      var parameters =
          ServerParameters.builder(
                  Path.of(System.getProperty("java.home"), "bin", "java").toString())
              .args(
                  "-cp",
                  System.getProperty("java.class.path"),
                  Relay.class.getName(),
                  Integer.toString(listener.getLocalPort()))
              .build();
      var transport = new StdioClientTransport(parameters, McpJsonDefaults.getMapper());
      client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(15)).build();
      client.initialize();
      server.get(15, TimeUnit.SECONDS);
    } catch (Exception failed) {
      try {
        close();
      } catch (Exception cleanup) {
        failed.addSuppressed(cleanup);
      }
      throw failed;
    }
  }

  McpSyncClient client() {
    return client;
  }

  McpSchema.CallToolResult call(String name, Map<String, Object> arguments) {
    return client.callTool(McpSchema.CallToolRequest.builder(name).arguments(arguments).build());
  }

  String success(String name, Map<String, Object> arguments) {
    var result = call(name, arguments);
    assertThat(result.isError()).as(text(result)).isFalse();
    return text(result);
  }

  String failure(String name, Map<String, Object> arguments) {
    // A transport exception escapes this call and fails the test. A denial must be a tool result.
    var result = call(name, arguments);
    assertThat(result.isError()).as(text(result)).isTrue();
    return text(result);
  }

  static String text(McpSchema.CallToolResult result) {
    assertThat(result.content()).hasSize(1);
    assertThat(result.content().getFirst()).isInstanceOf(McpSchema.TextContent.class);
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }

  @Override
  public void close() throws IOException {
    try {
      if (client != null) client.close();
    } finally {
      try {
        var socket = connection.get();
        if (socket != null) socket.close();
      } finally {
        listener.close();
        var running = server.getNow(null);
        if (running != null) running.close();
      }
    }
  }

  /** Only copies bytes; the SDK at either end handles every protocol message. */
  public static final class Relay {
    public static void main(String[] arguments) throws IOException {
      var socket = new Socket();
      try {
        socket.connect(new InetSocketAddress("127.0.0.1", Integer.parseInt(arguments[0])), 15_000);
        socket.setTcpNoDelay(true);
        Thread.startVirtualThread(
            () -> {
              try {
                System.in.transferTo(socket.getOutputStream());
                socket.shutdownOutput();
              } catch (IOException closed) {
                try {
                  socket.close();
                } catch (IOException ignored) {
                  /* Already disconnected. */
                }
              }
            });
        socket.getInputStream().transferTo(System.out);
        System.out.flush();
      } finally {
        socket.close();
      }
    }
  }
}
