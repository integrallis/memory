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

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;

/**
 * The {@code memory} command: the global options, inherited by every subcommand so they may be
 * given before or after it, and the subcommands.
 */
@Command(
    name = "memory",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = "Long-term memory from the command line, embedded or against a memory-server.",
    subcommands = {
      WriteCommands.Remember.class,
      ReadCommands.Recall.class,
      ReadCommands.Get.class,
      ReadCommands.ListMemories.class,
      WriteCommands.Update.class,
      WriteCommands.Retract.class,
      ReadCommands.History.class,
      ReadCommands.Log.class,
      ReadCommands.Blame.class,
      InterchangeCommands.Forget.class,
      InterchangeCommands.Export.class,
      InterchangeCommands.Import.class,
      InterchangeCommands.Erase.class,
      ProjectionCommands.Sync.class,
      ProjectionCommands.Init.class,
      TaskCommand.class,
      HookCommand.class,
      ConfigCommand.class,
      ProfileCommand.class,
      UpCommand.class,
      DownCommand.class,
      RestoreFloorCommand.class,
      SchemaCommand.class,
      McpCommand.class,
      ShellCommand.class,
      CompletionCommand.class
    })
final class MemoryCommand implements Callable<Integer> {

  @Spec CommandSpec spec;

  @Option(
      names = "--store",
      paramLabel = "DIR",
      scope = ScopeType.INHERIT,
      description = "Run embedded over the store in DIR (env MEMORY_STORE).")
  String store;

  @Option(
      names = "--server",
      paramLabel = "URL",
      scope = ScopeType.INHERIT,
      description = "Run against the memory-server at URL (env MEMORY_SERVER).")
  String server;

  @Option(
      names = "--profile",
      paramLabel = "NAME",
      scope = ScopeType.INHERIT,
      description = "Use the named profile (env MEMORY_PROFILE; else the current profile).")
  String profile;

  @Option(
      names = {"-o", "--output"},
      paramLabel = "FORMAT",
      scope = ScopeType.INHERIT,
      completionCandidates = OutputFormat.Candidates.class,
      description = "Output format: ${COMPLETION-CANDIDATES} (env MEMORY_OUTPUT; default human).")
  String output;

  @Option(
      names = "--tenant",
      paramLabel = "TENANT",
      scope = ScopeType.INHERIT,
      description = "The tenant (env MEMORY_TENANT; default 'default').")
  String tenant;

  @Option(
      names = "--user",
      paramLabel = "USER",
      scope = ScopeType.INHERIT,
      description = "The user to act for (env MEMORY_USER; default the OS user).")
  String user;

  @Option(
      names = "--agent",
      paramLabel = "AGENT",
      scope = ScopeType.INHERIT,
      description = "Act as this agent on the user's behalf (env MEMORY_AGENT).")
  String agent;

  @Option(
      names = "--insecure-token",
      scope = ScopeType.INHERIT,
      description =
          "Send a token named by MEMORY_TOKEN or MEMORY_TOKEN_FILE over plain http to a"
              + " non-loopback server, which is refused otherwise (#253). A flag only: no profile"
              + " or environment variable sets it.")
  boolean insecureToken;

  @Option(
      names = "--fusion",
      paramLabel = "FUSION",
      scope = ScopeType.INHERIT,
      completionCandidates = RetrievalOptions.FusionCandidates.class,
      description =
          "Embedded recall: fuse the semantic and lexical rankings by ${COMPLETION-CANDIDATES}"
              + " (env MEMORY_RETRIEVAL_FUSION, profile key retrieval.fusion; default rrf).")
  String fusion;

  @Option(
      names = "--rerank",
      paramLabel = "BOOL",
      arity = "0..1",
      fallbackValue = "true",
      converter = RetrievalOptions.RerankConverter.class,
      preprocessor = RetrievalOptions.RerankPreprocessor.class,
      scope = ScopeType.INHERIT,
      description =
          "Embedded recall: rerank after fusion with the MS MARCO MiniLM-L6 cross-encoder, fetched"
              + " and verified on first use; --rerank=false turns it off, and BOOL takes the server's"
              + " spellings, true/false, on/off, yes/no, 1/0 (env MEMORY_RERANK,"
              + " profile key rerank.enabled; default off). The native memory binary refuses it"
              + " (exit 1) on commands that recall; use the JVM build.")
  Boolean rerank;

  @Option(
      names = "--rerank-difficulty-gate",
      paramLabel = "COSINE",
      scope = ScopeType.INHERIT,
      description =
          "Embedded recall: skip the reranker when the best semantic score served is at or above"
              + " COSINE, in [0, 1]; 0 is off and needs --rerank otherwise (env"
              + " MEMORY_RERANK_DIFFICULTY_GATE, profile key rerank.difficulty-gate; default 0).")
  String difficultyGate;

  @Option(
      names = "--intent-gate",
      paramLabel = "GATE",
      scope = ScopeType.INHERIT,
      completionCandidates = RetrievalOptions.IntentCandidates.class,
      description =
          "Embedded recall: ${COMPLETION-CANDIDATES}; heuristic skips the reranker on a temporal"
              + " or contradiction query and needs --rerank (env MEMORY_RETRIEVAL_INTENT_GATE,"
              + " profile key retrieval.intent-gate; default off).")
  String intentGate;

  private final CliEnvironment env;
  private final Optional<HeldBackend> held;
  private Invocation invocation;

  MemoryCommand(CliEnvironment env) {
    this(env, Optional.empty());
  }

  /**
   * The root command of one line inside {@code memory shell}, whose commands run on {@code held}.
   */
  MemoryCommand(CliEnvironment env, Optional<HeldBackend> held) {
    this.env = Objects.requireNonNull(env, "env");
    this.held = Objects.requireNonNull(held, "held");
  }

  /** The invocation the parsed flags describe; built once, after parsing. */
  Invocation invocation() {
    if (invocation == null) {
      var typed =
          new Settings.Flags(
              profile,
              store,
              server,
              tenant,
              user,
              agent,
              output,
              insecureToken,
              fusion,
              rerank == null ? null : rerank.toString(),
              difficultyGate,
              intentGate);
      // Inside the shell, the shell's own global options are the line's defaults.
      invocation = new Invocation(env, held.map(h -> h.inherit(typed)).orElse(typed), held);
    }
    return invocation;
  }

  /** {@code memory} alone: the usage on stderr, and a usage exit. */
  @Override
  public Integer call() {
    var format = invocation().outputFormatOrHuman();
    if (format.machineReadable()) {
      CliDocument.writeError(ExitCode.USAGE, "a command is required", format, env.err());
    } else {
      // Coloured for stderr, where it goes, not for stdout (review of #665).
      spec.commandLine().usage(env.err(), MemoryCli.stderrColours(env));
    }
    return ExitCode.USAGE.code();
  }
}
