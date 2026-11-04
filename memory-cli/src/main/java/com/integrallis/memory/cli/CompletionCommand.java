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

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import picocli.AutoComplete;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

/**
 * {@code memory completion bash|zsh}: a completion script generated from the parser, so it offers
 * exactly the commands and options that exist. zsh is served the same script, which enables {@code
 * bashcompinit} when sourced by zsh. fish and PowerShell are refused with a usage error rather than
 * served a script that would not work.
 */
@Command(
    name = "completion",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = {
      "Print a shell completion script, generated from the parser.",
      "bash: source <(memory completion bash)   zsh: source <(memory completion zsh)"
    })
final class CompletionCommand extends SubCommand {

  private static final List<String> SHELLS = List.of("bash", "zsh");

  @Parameters(
      index = "0",
      paramLabel = "SHELL",
      completionCandidates = Shells.class,
      description = "The shell: ${COMPLETION-CANDIDATES}.")
  String shell;

  @Override
  CliDocument execute(Invocation invocation) {
    var named = shell.toLowerCase(Locale.ROOT);
    if (!SHELLS.contains(named)) {
      throw CliException.usage(
          "no completion script for '" + shell + "'; this build generates " + SHELLS);
    }
    // One script serves both: under zsh it loads bashcompinit itself, and runs compinit only when
    // completion is not already initialised, so it does not unregister the user's completions.
    var script = AutoComplete.bash("memory", spec.root().commandLine());
    var fields = new LinkedHashMap<String, Object>();
    fields.put("shell", named);
    fields.put("script", script);
    return CliDocument.of("completion", fields, script);
  }

  /** The shells a script is generated for, as completion candidates. */
  static final class Shells implements Iterable<String> {
    @Override
    public Iterator<String> iterator() {
      return SHELLS.iterator();
    }
  }
}
