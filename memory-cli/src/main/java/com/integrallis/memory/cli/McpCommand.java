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

import com.integrallis.memory.mcp.server.McpMemoryServerMain;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

/**
 * {@code memory mcp} (#46): the MCP server over stdio on the embedded store, as an agent's MCP host
 * launches it. The tools, resources and guards are memory-mcp-server's ({@link
 * McpMemoryServerMain#serve}); this command opens the store the way every other embedded command
 * does (its write policy, isolation and persisted vector index, from the same settings) and serves
 * it until the client closes stdin.
 *
 * <p>Stdout is the protocol channel, so this command writes no document there: {@code System.out}
 * is pointed at stderr while it serves, and an error is reported on stderr with its exit code as
 * for any command. It serves an embedded store only; a server is reached over REST, and an MCP host
 * needing memory-server's data runs this command on a store of its own.
 */
@Command(
    name = "mcp",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = {
      "Serve the store over the Model Context Protocol on stdin and stdout: the memory tools"
          + " (memory_store, memory_search, ...), the task tools and the projection's files as"
          + " resources, acting for --user in --tenant. An MCP host launches it, for example"
          + " `memory --store DIR --user jordan mcp`, and it runs until the host closes stdin.",
      "Embedded only (--store): against --server it exits 2. Stdout carries only the protocol;"
          + " diagnostics go to stderr."
    })
final class McpCommand implements Callable<Integer> {

  @Spec CommandSpec spec;

  @Option(
      names = "--read-only",
      description = "Serve read-only: every write tool is refused, and reads write nothing.")
  boolean readOnly;

  @Override
  public Integer call() throws InterruptedException {
    var invocation = ((MemoryCommand) spec.root().userObject()).invocation();
    var settings = invocation.settings();
    if (!settings.mode().equals("embedded")) {
      throw CliException.usage(
          "memory mcp serves an embedded store: give --store DIR (a server is reached over REST)");
    }
    if (settings.agent().isPresent()) {
      throw CliException.usage(
          "memory mcp acts for the user; an agent names itself in each tool call, not with --agent");
    }
    var env = invocation.env();
    var backend = new EmbeddedBackend(settings, env);
    var protocolOut = env.out();
    var previous = System.out;
    try {
      var memory = backend.openForServing();
      // A library that prints to stdout lands on stderr instead of corrupting the session.
      System.setOut(new PrintStream(env.err(), true, StandardCharsets.UTF_8));
      McpMemoryServerMain.serve(
          new McpMemoryServerMain.Options(
              settings.tenant(),
              settings.user(),
              settings.store(),
              env.embedders().name(),
              readOnly),
          memory,
          List.of(),
          System.in,
          protocolOut,
          // The backend is closed once, below: its embedder and the store's writer lock.
          () -> {});
    } finally {
      System.setOut(previous);
      backend.close();
    }
    return ExitCode.OK.code();
  }
}
