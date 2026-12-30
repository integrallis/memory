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

import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.facade.coding.CredentialRedactor;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/** Explicit capture and bounded context for coding-agent hook scripts, in both backend modes. */
@Command(
    name = "hook",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description =
        "Capture a selected fact through admission, or recall labelled context for a coding agent.",
    subcommands = {HookCommand.Capture.class, HookCommand.Context.class})
final class HookCommand implements Callable<Integer> {
  @Spec CommandSpec spec;

  @Override
  public Integer call() {
    throw new CommandLine.ParameterException(
        spec.commandLine(), "a hook subcommand is required: capture or context");
  }

  @Command(
      name = "capture",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Credential-redact one selected fact and submit it with HOOK authority through admission.",
        "Prints the decision and id, without echoing memory content; backend admission settings apply."
      })
  static final class Capture extends BackendCommand {
    @Parameters(
        index = "0",
        paramLabel = "TEXT",
        description = "Selected fact (1..65536 characters), not the whole tool transcript.")
    String text;

    @Override
    CliDocument run(Backend backend) {
      if (text.isBlank() || text.length() > 65536) {
        throw CliException.usage("hook capture requires nonblank text of at most 65536 characters");
      }
      var written =
          backend.remember(
              new Backend.Remember(
                  CredentialRedactor.redact(text),
                  "semantic",
                  WriteAuthority.HOOK,
                  Optional.empty(),
                  Optional.empty(),
                  Optional.empty()));
      return CliDocument.of(
          "hook-captured",
          Map.of("decision", written.decision(), "id", written.record().id()),
          written.decision() + "  " + written.record().id());
    }
  }

  @Command(
      name = "context",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Recall accessible memories as labelled, credential-redacted data, capped including the label.",
        "Does not record access counts. A data label is not a prompt-injection guarantee."
      })
  static final class Context extends BackendCommand {
    @Parameters(
        index = "0",
        paramLabel = "QUERY",
        description = "What the coding agent needs to recall.")
    String query;

    @Option(
        names = "--max-chars",
        defaultValue = "2000",
        description = "Maximum context characters, including framing (30..65536).")
    int maxChars;

    @Option(
        names = {"-k", "--limit"},
        defaultValue = "10",
        description = "Maximum memories to recall before formatting.")
    int limit;

    @Override
    CliDocument run(Backend backend) {
      var recall = new ReadCommands.Recall();
      recall.query = query;
      recall.limit = limit;
      recall.contextChars = maxChars;
      return recall.run(backend);
    }
  }
}
