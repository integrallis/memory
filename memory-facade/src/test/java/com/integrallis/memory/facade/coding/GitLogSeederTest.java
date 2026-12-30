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
package com.integrallis.memory.facade.coding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class GitLogSeederTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "git");
  private static final Principal WHO = Principal.user("git", "acme");
  @TempDir Path root;

  @Test
  void subjectPipesAreDataNotFieldDelimiters() throws Exception {
    var repo = repository();
    commit(repo, "Support A | B | C");
    try (var memory = memory()) {
      var ids = GitLogSeeder.seed(memory, WHO, SCOPE, repo, 1);
      assertThat(ids).hasSize(1);
      assertThat(memory.get(WHO, SCOPE, ids.getFirst().candidate().id()).orElseThrow().content())
          .isEqualTo("Support A | B | C");
    }
  }

  @Test
  void linkedWorktreesAreRepositories() throws Exception {
    var repo = repository();
    commit(repo, "first commit");
    var worktree = root.resolve("linked");
    git(repo, "worktree", "add", "--detach", worktree.toString());
    assertThat(Files.isRegularFile(worktree.resolve(".git"))).isTrue();
    try (var memory = memory()) {
      assertThat(GitLogSeeder.seed(memory, WHO, SCOPE, worktree, 1)).hasSize(1);
    }
  }

  @Test
  @Timeout(60)
  void outputLargerThanAPipeIsDrainedWhileGitRuns() throws Exception {
    var repo = repository();
    for (int i = 0; i < 40; i++) commit(repo, "commit " + i + " " + "details ".repeat(800));
    try (var memory = memory()) {
      assertThat(GitLogSeeder.seed(memory, WHO, SCOPE, repo, 40)).hasSize(40);
    }
  }

  @Test
  void negativeLimitsDoNotMeanUnlimitedHistory() throws Exception {
    var repo = repository();
    commit(repo, "first commit");
    try (var memory = memory()) {
      assertThatThrownBy(() -> GitLogSeeder.seed(memory, WHO, SCOPE, repo, -1))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void theActualCallerOwnsTheWriteAndUnauthorizedScopesStayEmpty() throws Exception {
    var repo = repository();
    commit(repo, "first commit");
    var scope = MemoryScope.of("acme", "jordan");
    var jordan = Principal.user("jordan", "acme");
    try (var memory = memory()) {
      assertThatThrownBy(() -> GitLogSeeder.seed(memory, WHO, scope, repo, 1))
          .isInstanceOf(
              com.integrallis.memory.security.SecuredMemoryStore.AccessDeniedException.class);
      var decisions = GitLogSeeder.seed(memory, jordan, scope, repo, 1);
      var record = memory.get(jordan, scope, decisions.getFirst().candidate().id()).orElseThrow();
      assertThat(record.metadata()).containsEntry("author", "jordan");
      assertThat(decisions.getFirst())
          .isInstanceOf(com.integrallis.memory.api.admission.AdmissionDecision.Admitted.class);
      assertThat(GitLogSeeder.seed(memory, jordan, scope, repo, 1).getFirst())
          .isInstanceOf(
              com.integrallis.memory.api.admission.AdmissionDecision.ExactDuplicate.class);
    }
  }

  @Test
  void credentialsAreRedactedBeforeStorage() throws Exception {
    var repo = repository();
    commit(repo, "Rotate password=fixture-secret now");
    try (var memory = memory()) {
      var decisions = GitLogSeeder.seed(memory, WHO, SCOPE, repo, 1);
      var stored = memory.get(WHO, SCOPE, decisions.getFirst().candidate().id()).orElseThrow();
      assertThat(stored.content()).doesNotContain("fixture-secret").contains("***");
    }
  }

  @Test
  void oversizedHistoryIsRefusedBeforeAnyAdmission() throws Exception {
    var repo = repository();
    var message = root.resolve("large-message");
    Files.writeString(message, "x".repeat(8 * 1024 * 1024 + 1));
    git(
        repo,
        "-c",
        "user.name=Fixture",
        "-c",
        "user.email=fixture@example.invalid",
        "-c",
        "commit.gpgsign=false",
        "commit",
        "--quiet",
        "--allow-empty",
        "-F",
        message.toString());
    var id = "git:" + git(repo, "rev-parse", "HEAD").strip();
    try (var memory = memory()) {
      assertThatThrownBy(() -> GitLogSeeder.seed(memory, WHO, SCOPE, repo, 1))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("8 MiB");
      assertThat(memory.get(WHO, SCOPE, id)).isEmpty();
    }
  }

  @Test
  void failedGitDoesNotInterruptTheCallingThread() throws Exception {
    var repo = repository(); // An unborn HEAD makes git log fail.
    try (var memory = memory()) {
      assertThatThrownBy(() -> GitLogSeeder.seed(memory, WHO, SCOPE, repo, 1))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("exited");
      assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }
  }

  @Test
  void admissionRefusalsAreReportedAndDoNotPretendToCreateARecord() throws Exception {
    var repo = repository();
    commit(repo, "first commit");
    try (var memory = memory()) {
      memory
          .engine()
          .writePolicies(
              com.integrallis.memory.api.admission.WritePolicies.parse("HUMAN", "HUMAN", ""));
      var decisions = GitLogSeeder.seed(memory, WHO, SCOPE, repo, 1);
      assertThat(decisions).hasSize(1);
      assertThat(decisions.getFirst())
          .isInstanceOf(com.integrallis.memory.api.admission.AdmissionDecision.Refused.class);
      assertThat(memory.get(WHO, SCOPE, decisions.getFirst().candidate().id())).isEmpty();
    }
  }

  @Test
  void inheritedGitDirectoryCannotRedirectTheRequestedRepository() throws Exception {
    var requested = repository();
    commit(requested, "requested repository history");
    var foreign = Files.createDirectory(root.resolve("foreign"));
    git(foreign, "init", "--quiet");
    commit(foreign, "foreign repository history");
    var output = root.resolve("child.log");
    var command =
        new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            EnvironmentProbe.class.getName(),
            requested.toString());
    command.environment().put("GIT_DIR", foreign.resolve(".git").toString());
    command.environment().put("GIT_WORK_TREE", foreign.toString());
    var child = command.redirectErrorStream(true).redirectOutput(output.toFile()).start();
    try {
      assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
      assertThat(child.exitValue()).as(Files.readString(output)).isZero();
      assertThat(Files.readString(output))
          .contains("requested repository history")
          .doesNotContain("foreign repository history");
    } finally {
      if (child.isAlive()) child.destroyForcibly();
    }
  }

  /** Executes the real public importer in a JVM with an inherited Git-hook environment. */
  public static final class EnvironmentProbe {
    public static void main(String[] args) {
      try (var memory = memory()) {
        for (var decision : GitLogSeeder.seed(memory, WHO, SCOPE, Path.of(args[0]), 1)) {
          System.out.println(decision.candidate().content());
        }
      }
    }
  }

  private Path repository() throws Exception {
    var repo = Files.createDirectory(root.resolve("repo"));
    git(repo, "init", "--quiet");
    return repo;
  }

  private static void commit(Path repo, String message) throws Exception {
    git(
        repo,
        "-c",
        "user.name=Fixture",
        "-c",
        "user.email=fixture@example.invalid",
        "-c",
        "commit.gpgsign=false",
        "commit",
        "--quiet",
        "--allow-empty",
        "-m",
        message);
  }

  private static String git(Path repo, String... arguments) throws Exception {
    var command = new ArrayList<>(List.of("git", "-C", repo.toString()));
    command.addAll(List.of(arguments));
    var process = new ProcessBuilder(command).redirectErrorStream(true).start();
    var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).as(output).isZero();
    return output;
  }

  private static Memory memory() {
    return Memory.builder().embedder(text -> new float[] {1, 0}).build();
  }
}
