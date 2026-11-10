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
package com.integrallis.memory.mcp.server;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.memory.mcp.MemoryToolSpec;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs {@link McpMemoryServer} over stdio: an MCP client launches this process and speaks JSON-RPC
 * on its stdin and stdout.
 *
 * <pre>
 * memory-mcp-server --tenant acme --user jordan [--data-dir DIR] [--embedder COORDINATE]
 *                   [--read-only]
 * </pre>
 *
 * <p>Without {@code --data-dir} memories live only as long as the process. The embedder is a
 * modeljars marker coordinate resolved from the classpath and loaded in process; the default is the
 * one this module ships as a runtime dependency.
 *
 * <p>Stdout is the protocol channel, so before anything else runs, {@code System.out} is pointed at
 * stderr and the transport keeps the original stream: a library that prints to stdout lands in the
 * client's log instead of corrupting the session. Output written by native code straight to file
 * descriptor 1 is not covered by this.
 */
public final class McpMemoryServerMain {

  /** The embedder used when {@code --embedder} is not given. */
  public static final String DEFAULT_EMBEDDER =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";

  private static final String USAGE =
      "usage: memory-mcp-server --tenant TENANT --user USER [--data-dir DIR]"
          + " [--embedder COORDINATE] [--read-only]";

  private McpMemoryServerMain() {}

  /**
   * Parses the command line, opens the embedder and the memory, and serves until stdin ends (the
   * client closed it) or the process is stopped.
   *
   * @param args the command line
   * @throws InterruptedException if the serving thread is interrupted
   */
  public static void main(String[] args) throws InterruptedException {
    var protocolOut = System.out;
    System.setOut(new PrintStream(System.err, true, StandardCharsets.UTF_8));
    Options options;
    try {
      options = Options.parse(args);
    } catch (IllegalArgumentException invalid) {
      System.err.println(invalid.getMessage());
      System.err.println(USAGE);
      System.exit(2);
      return;
    }
    var embedder = ModelJarsEmbedder.open(options.embedder());
    var memory = open(options, embedder);
    serve(options, memory, List.of(), System.in, protocolOut, embedder::close);
    System.exit(0);
  }

  /**
   * Opens the memory {@link #main} serves: in process, or persisted under the options' data
   * directory. A persisted memory is re-indexed before it is returned (#217): the logs replay the
   * records, but search and duplicate and contradiction detection read indexes that only {@link
   * Memory#reindexAll()} rebuilds, re-embedding every record as memory-server does at startup.
   *
   * @param options the parsed command line
   * @param embedder the embedder the memory embeds with
   * @return the memory, ready to serve
   */
  public static Memory open(Options options, Embedder embedder) {
    var builder = Memory.builder().embedder(embedder);
    options.dataDir().ifPresent(builder::persistentIn);
    // This server keeps no admission journal, and says so (#317): a persistent memory's purge
    // otherwise waits for a journal to be attached before it certifies an erasure.
    builder.admissionJournal(com.integrallis.memory.api.admission.AdmissionJournal.none());
    var memory = builder.build();
    if (options.dataDir().isPresent()) {
      var restored = memory.reindexAll();
      if (restored > 0) {
        System.err.println("[memory-mcp-server] reindexed " + restored + " restored memories");
      }
    }
    return memory;
  }

  /**
   * Serves {@code memory} over the given streams until {@code in} ends, then closes the server, the
   * memory and {@code alsoClose}. The same cleanup runs from a shutdown hook if the process is
   * stopped first, and runs once either way.
   *
   * @param options the parsed command line
   * @param memory the memory to serve
   * @param extraTools host-bound specs registered after the catalog, such as guarded tools
   * @param in the protocol input
   * @param out the protocol output
   * @param alsoClose released after the memory, for resources the caller opened for it
   * @throws InterruptedException if interrupted while waiting for the input to end
   */
  public static void serve(
      Options options,
      Memory memory,
      List<MemoryToolSpec> extraTools,
      InputStream in,
      OutputStream out,
      Runnable alsoClose)
      throws InterruptedException {
    var input = new EndSignallingInputStream(in);
    var server = start(options, memory, extraTools, input, out);
    var closed = new AtomicBoolean();
    Runnable cleanup =
        () -> {
          if (closed.compareAndSet(false, true)) {
            server.close();
            memory.close();
            alsoClose.run();
          }
        };
    var hook = new Thread(cleanup, "memory-mcp-server-shutdown");
    Runtime.getRuntime().addShutdownHook(hook);
    input.awaitEnd();
    cleanup.run();
    Runtime.getRuntime().removeShutdownHook(hook);
  }

  /**
   * Starts a stdio server over {@code memory} for the options' tenant and user: the startup path of
   * {@link #main}, minus opening the embedder and the store.
   *
   * @param options the parsed command line
   * @param memory the memory to serve
   * @param extraTools host-bound specs registered after the catalog, such as guarded tools
   * @param in the protocol input
   * @param out the protocol output
   * @return the running server
   */
  public static McpMemoryServer start(
      Options options,
      Memory memory,
      List<MemoryToolSpec> extraTools,
      InputStream in,
      OutputStream out) {
    var transport = new StdioServerTransportProvider(McpJsonDefaults.getMapper(), in, out);
    var version =
        Optional.ofNullable(McpMemoryServer.class.getPackage().getImplementationVersion())
            .orElse("dev");
    return McpMemoryServer.builder(memory, options.tenant(), options.user())
        .readOnly(options.readOnly())
        .tools(extraTools)
        .version(version)
        .build(transport);
  }

  /**
   * The command line.
   *
   * @param tenant the tenant every scope carries
   * @param user the user the server acts for
   * @param dataDir where memories persist, if anywhere
   * @param embedder the embedding model's marker coordinate
   * @param readOnly whether the user is attached read-only to their scope
   */
  public record Options(
      String tenant, String user, Optional<Path> dataDir, String embedder, boolean readOnly) {

    public Options {
      Objects.requireNonNull(tenant, "tenant");
      Objects.requireNonNull(user, "user");
      Objects.requireNonNull(dataDir, "dataDir");
      Objects.requireNonNull(embedder, "embedder");
    }

    /**
     * Parses {@code args}, refusing a missing required option, an option without its value, and any
     * option it does not know.
     *
     * @param args the command line
     * @return the options
     * @throws IllegalArgumentException naming what is wrong
     */
    public static Options parse(String[] args) {
      String tenant = null;
      String user = null;
      Path dataDir = null;
      var embedder = DEFAULT_EMBEDDER;
      var readOnly = false;
      for (var i = 0; i < args.length; i++) {
        var option = args[i];
        switch (option) {
          case "--tenant" -> tenant = value(args, ++i, option);
          case "--user" -> user = value(args, ++i, option);
          case "--data-dir" -> dataDir = Path.of(value(args, ++i, option));
          case "--embedder" -> embedder = value(args, ++i, option);
          case "--read-only" -> readOnly = true;
          default -> throw new IllegalArgumentException("unknown option " + option);
        }
      }
      if (tenant == null) {
        throw new IllegalArgumentException("--tenant is required");
      }
      if (user == null) {
        throw new IllegalArgumentException("--user is required");
      }
      return new Options(tenant, user, Optional.ofNullable(dataDir), embedder, readOnly);
    }

    private static String value(String[] args, int at, String option) {
      if (at >= args.length || args[at].isBlank() || args[at].startsWith("--")) {
        throw new IllegalArgumentException(option + " needs a value");
      }
      return args[at];
    }
  }

  /**
   * Stdin that says when it has ended. The SDK's stdio transport closes its session on end of input
   * but exposes no hook for it, and a stdio server is expected to exit when its client closes the
   * stream.
   */
  private static final class EndSignallingInputStream extends FilterInputStream {
    private final CountDownLatch ended = new CountDownLatch(1);

    EndSignallingInputStream(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      return signal(super.read());
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      return signal(super.read(buffer, offset, length));
    }

    private int signal(int result) {
      if (result < 0) {
        ended.countDown();
      }
      return result;
    }

    void awaitEnd() throws InterruptedException {
      ended.await();
    }
  }
}
