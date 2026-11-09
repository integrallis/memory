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

import com.integrallis.memory.api.admission.StaleWriteException;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.review.ResolutionRefusedException;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.nio.file.Path;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/** The machine contract: exit codes, where errors go, help, version, schema and completion. */
class ContractTest {

  @TempDir Path home;

  @Test
  void exitCodesAreTheDocumentedOnes() {
    assertThat(ExitCode.values())
        .extracting(ExitCode::code)
        .containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8);
    assertThat(ExitCode.values())
        .extracting(ExitCode::name)
        .containsExactly(
            "OK",
            "ERROR",
            "USAGE",
            "REFUSED",
            "CONFLICT",
            "GATE_FAILED",
            "NOT_FOUND",
            "BUSY",
            "INSECURE_TRANSPORT");
  }

  @Test
  void policyRefusalsConflictsAndMisuseMapToTheirCodes() {
    var who = Principal.user("jordan", "acme");
    var scope = MemoryScope.of("acme", "jordan");
    assertThat(ExitCode.of(new SecuredMemoryStore.AccessDeniedException(who, "read")))
        .isEqualTo(ExitCode.REFUSED);
    assertThat(ExitCode.of(new SecuredMemoryStore.ReadOnlyAttachmentException(who, scope)))
        .isEqualTo(ExitCode.REFUSED);
    assertThat(ExitCode.of(new SecuredMemoryStore.AttachmentWideningException(who, scope)))
        .isEqualTo(ExitCode.REFUSED);
    assertThat(ExitCode.of(new SecuredMemoryStore.MissingWriteAuthorityException("m-1")))
        .isEqualTo(ExitCode.REFUSED);
    assertThat(ExitCode.of(new SecuredMemoryStore.MissingScopeComponentException("m-1", "agent")))
        .isEqualTo(ExitCode.REFUSED);
    assertThat(ExitCode.of(new ResolutionRefusedException("no"))).isEqualTo(ExitCode.REFUSED);
    assertThat(ExitCode.of(new StaleWriteException("m-1", "aa", "bb", "m-2")))
        .isEqualTo(ExitCode.CONFLICT);
    assertThat(ExitCode.of(new CliException(ExitCode.NOT_FOUND, "x")))
        .isEqualTo(ExitCode.NOT_FOUND);
    assertThat(
            ExitCode.of(
                new CommandLine.ParameterException(
                    MemoryCli.commandLine(CliEnvironment.system()), "bad")))
        .isEqualTo(ExitCode.USAGE);
    assertThat(ExitCode.of(new IllegalStateException("boom"))).isEqualTo(ExitCode.ERROR);
  }

  @Test
  void usageErrorsExitTwoAndWriteNothingToStdout() {
    for (var args :
        new String[][] {{"--bogus"}, {"nonsense"}, {"config", "--bogus"}, {"profile", "create"}}) {
      var run = CliRun.in(home, args);
      assertThat(run.exit()).as(String.join(" ", args)).isEqualTo(ExitCode.USAGE.code());
      assertThat(run.out()).as(String.join(" ", args)).isEmpty();
      assertThat(run.err()).as(String.join(" ", args)).isNotBlank();
    }
  }

  @Test
  void noCommandPrintsUsageToStderrAndExitsTwo() {
    var run = CliRun.in(home);
    assertThat(run.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(run.out()).isEmpty();
    assertThat(run.err()).contains("Usage: memory");
  }

  @Test
  void errorsAreJsonOnStderrWhenOutputIsMachineReadable() {
    var run = CliRun.in(home, "profile", "show", "nope", "-o", "json");
    assertThat(run.exit()).isEqualTo(ExitCode.NOT_FOUND.code());
    assertThat(run.out()).isEmpty();
    var error = run.errorJson();
    assertThat(error.get("v").asInt()).isEqualTo(1);
    assertThat(error.get("kind").asString()).isEqualTo("error");
    assertThat(error.get("exit").asInt()).isEqualTo(6);
    assertThat(error.get("code").asString()).isEqualTo("NOT_FOUND");
    assertThat(error.get("message").asString()).contains("nope");

    var usage = CliRun.in(home, "-o", "json", "config", "--bogus");
    assertThat(usage.exit()).isEqualTo(2);
    assertThat(usage.errorJson().get("code").asString()).isEqualTo("USAGE");
  }

  @Test
  void helpAndVersionGoToStdoutAndExitZero() {
    var help = CliRun.in(home, "--help");
    assertThat(help.exit()).isZero();
    assertThat(help.out()).contains("Usage: memory").contains("config").contains("profile");
    assertThat(help.out()).contains("Exit codes:").contains("6").contains("not found");

    var subHelp = CliRun.in(home, "profile", "create", "--help");
    assertThat(subHelp.exit()).isZero();
    assertThat(subHelp.out()).contains("Usage: memory profile create");

    var version = CliRun.in(home, "--version");
    assertThat(version.exit()).isZero();
    assertThat(version.out()).startsWith("memory ");
  }

  @Test
  void theSchemaIsGeneratedFromTheParserAndCoversEveryCommand() {
    var run = CliRun.in(home, "schema");
    assertThat(run.exit()).isZero();
    var schema = run.json();
    assertThat(schema.get("v").asInt()).isEqualTo(1);
    assertThat(schema.get("kind").asString()).isEqualTo("schema");
    assertThat(schema.get("outputFormats").toString())
        .isEqualTo("[\"human\",\"json\",\"ndjson\",\"yaml\"]");
    assertThat(schema.get("exitCodes")).hasSize(9);
    assertThat(schema.get("exitCodes").get(6).get("code").asInt()).isEqualTo(6);

    var paths = new ArrayList<String>();
    schema.get("commands").forEach(c -> paths.add(c.get("path").asString()));
    var parser = MemoryCli.commandLine(CliEnvironment.system());
    var expected = new ArrayList<String>();
    collect(parser, expected);
    assertThat(paths).containsExactlyElementsOf(expected);
    assertThat(paths)
        .contains(
            "memory",
            "memory config",
            "memory profile create",
            "memory profile use",
            "memory profile list",
            "memory profile show",
            "memory schema",
            "memory completion");

    var root = schema.get("commands").get(0);
    var names = new ArrayList<String>();
    root.get("options").forEach(o -> o.get("names").forEach(n -> names.add(n.asString())));
    assertThat(names).contains("--store", "--server", "--profile", "-o", "--output", "--tenant");
  }

  @Test
  void completionIsGeneratedForBashAndZshAndRefusedForShellsItCannotServe() {
    var bash = CliRun.in(home, "completion", "bash");
    assertThat(bash.exit()).isZero();
    assertThat(bash.out()).contains("profile").contains("config").contains("--store");

    var zsh = CliRun.in(home, "completion", "zsh");
    assertThat(zsh.exit()).isZero();
    assertThat(zsh.out()).contains("bashcompinit");

    var fish = CliRun.in(home, "completion", "fish");
    assertThat(fish.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(fish.err()).contains("bash").contains("zsh");
  }

  private static void collect(CommandLine line, java.util.List<String> into) {
    into.add(line.getCommandSpec().qualifiedName(" "));
    line.getSubcommands().values().stream().distinct().forEach(sub -> collect(sub, into));
  }
}
