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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Imports non-merge Git commit subjects through the caller's normal admission and access checks.
 * Subjects are credential-redacted before admission; the commit SHA remains source metadata, not an
 * authentication claim. A linked worktree is supported. Import is sequential, not atomic: a later
 * admission failure does not roll back earlier writes.
 */
public final class GitLogSeeder {
  private static final int TIMEOUT_SECONDS = 30;
  private static final int MAX_OUTPUT_BYTES = 8 * 1024 * 1024;

  /**
   * Reads Git history before writing anything, then admits each redacted subject as {@code who}.
   * Returned decisions distinguish writes, duplicates and refusals; they are not a list of created
   * ids. No identity is inferred from a repository or a commit author.
   *
   * @param memory the memory facade to write into
   * @param who the actual caller, subject to the scope's write policy
   * @param scope the destination scope (choose a separate scope per repository)
   * @param repoPath repository or linked-worktree root containing a {@code .git} entry
   * @param maxCommits maximum non-merge commits to read; zero means all, within the output bound
   * @return every admission decision, newest commit first
   * @throws IllegalArgumentException for an invalid root or negative limit
   * @throws IllegalStateException when Git fails, exceeds 30 seconds or produces over 8 MiB
   */
  public static List<AdmissionDecision> seed(
      Memory memory, Principal who, MemoryScope scope, Path repoPath, int maxCommits) {
    Objects.requireNonNull(memory, "memory");
    Objects.requireNonNull(who, "who");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(repoPath, "repoPath");
    if (maxCommits < 0) throw new IllegalArgumentException("maxCommits must not be negative");
    if (!Files.isDirectory(repoPath.resolve(".git"))
        && !Files.isRegularFile(repoPath.resolve(".git"))) {
      throw new IllegalArgumentException("not a git repository root (no .git entry)");
    }
    // Bind the read to erasure before starting Git, as for other imports derived from sources.
    var readEpoch = memory.engine().erasureEpoch(scope);
    var records = read(scope, repoPath, maxCommits);
    var decisions = new ArrayList<AdmissionDecision>(records.size());
    for (var record : records) decisions.add(memory.remember(who, record, readEpoch));
    return List.copyOf(decisions);
  }

  private static List<MemoryRecord> read(MemoryScope scope, Path repoPath, int maxCommits) {
    var args =
        new ArrayList<>(
            List.of(
                "git",
                "--no-pager",
                "-C",
                repoPath.toAbsolutePath().toString(),
                "log",
                "--no-merges",
                "--no-show-signature",
                "--no-notes",
                "--no-decorate",
                "-z",
                "--format=%H%x00%s%x00%aI"));
    if (maxCommits > 0) args.add("--max-count=" + maxCommits);
    var output = gitOutput(args);
    if (output.isEmpty()) return List.of();
    var fields = output.split("\\x00", -1);
    if ((fields.length - 1) % 3 != 0 || !fields[fields.length - 1].isEmpty()) {
      throw new IllegalStateException("malformed git log output");
    }
    var records = new ArrayList<MemoryRecord>();
    for (int i = 0; i < fields.length - 1; i += 3) {
      var sha = fields[i];
      if (!sha.matches("[0-9a-f]{40}|[0-9a-f]{64}")) {
        throw new IllegalStateException("malformed git commit id");
      }
      var subject = CredentialRedactor.redact(fields[i + 1]);
      var timestamp = Instant.parse(fields[i + 2]);
      records.add(
          MemoryRecord.create(
              "git:" + sha,
              scope,
              MemoryType.SEMANTIC,
              subject,
              Map.of("authority", "PIPELINE", "source", "git-log", "sha", sha),
              timestamp));
    }
    return List.copyOf(records);
  }

  private static String gitOutput(List<String> args) {
    final Process process;
    try {
      var builder = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
      // A hook inherits GIT_DIR/GIT_WORK_TREE, which override -C and can select a different repo.
      // The import names its own root and needs no ambient Git configuration or routing.
      builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
      process = builder.start();
    } catch (IOException e) {
      throw new IllegalStateException("cannot start git log", e);
    }
    // Drain concurrently: waiting for exit before reading deadlocks once the OS pipe fills.
    var reader =
        new FutureTask<byte[]>(
            () -> {
              try (var in = process.getInputStream()) {
                return in.readNBytes(MAX_OUTPUT_BYTES + 1);
              }
            });
    Thread.ofVirtual().name("memory-git-log-reader").start(reader);
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
    try {
      var bytes = reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      if (bytes.length > MAX_OUTPUT_BYTES) {
        throw new IllegalStateException(
            "git log exceeds the 8 MiB import bound; use fewer commits");
      }
      var remaining = Math.max(0L, deadline - System.nanoTime());
      if (!process.waitFor(remaining, TimeUnit.NANOSECONDS)) throw new TimeoutException();
      if (process.exitValue() != 0) {
        throw new IllegalStateException("git log exited with " + process.exitValue());
      }
      return new String(bytes, StandardCharsets.UTF_8);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("git log interrupted", e);
    } catch (TimeoutException e) {
      throw new IllegalStateException("git log timed out after " + TIMEOUT_SECONDS + " seconds", e);
    } catch (ExecutionException e) {
      throw new IllegalStateException("cannot read git log output", e.getCause());
    } finally {
      if (process.isAlive()) process.destroyForcibly();
      reader.cancel(true);
    }
  }

  private GitLogSeeder() {}
}
