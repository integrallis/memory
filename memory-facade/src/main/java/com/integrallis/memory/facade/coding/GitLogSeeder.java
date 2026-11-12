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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Seeds a memory scope from a Git repository's commit history (#74).
 *
 * <p>Each commit message becomes a {@link MemoryRecord} of type {@link MemoryType#SEMANTIC} with
 * the commit SHA as its id and the commit subject as its content. Merge commits are skipped. The
 * records are admitted as {@link Principal#pipeline} since they are derived from the repository,
 * not authored by a person during the session.
 */
public final class GitLogSeeder {

  private static final int TIMEOUT_SECONDS = 30;

  /**
   * Reads the last {@code maxCommits} non-merge commits from {@code repoPath} and persists them
   * into the segment {@code scope}.
   *
   * @param memory the memory facade to write into
   * @param scope the segment to seed
   * @param repoPath a directory containing a {@code .git} folder
   * @param maxCommits how many commits to read; 0 means all
   * @return the ids of the records created
   * @throws IllegalArgumentException if {@code repoPath} is not a git repository
   * @throws IllegalStateException if {@code git log} exits non-zero or times out
   */
  public static List<String> seed(Memory memory, MemoryScope scope, Path repoPath, int maxCommits) {
    Objects.requireNonNull(memory, "memory");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(repoPath, "repoPath");
    if (!Files.isDirectory(repoPath.resolve(".git"))) {
      throw new IllegalArgumentException(repoPath + " is not a git repository (no .git directory)");
    }
    var limit = maxCommits > 0 ? String.valueOf(maxCommits) : "all";
    var args =
        new ArrayList<>(
            List.of(
                "git",
                "-C",
                repoPath.toAbsolutePath().toString(),
                "log",
                "--no-merges",
                "--format=%H|%s|%aI"));
    if (!"all".equals(limit)) {
      args.add("-n");
      args.add(limit);
    }
    var command = args.toArray(new String[0]);
    Process process;
    try {
      process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
      if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        throw new IllegalStateException("git log timed out after " + TIMEOUT_SECONDS + " seconds");
      }
      if (process.exitValue() != 0) {
        throw new IllegalStateException(
            "git log exited with " + process.exitValue() + " in " + repoPath);
      }
    } catch (IOException | InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("git log failed in " + repoPath + ": " + e.getMessage(), e);
    }
    var ids = new ArrayList<String>();
    try (var reader =
        new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        var parts = line.split("\\|", 3);
        if (parts.length < 2) {
          continue;
        }
        var sha = parts[0];
        var subject = parts[1];
        var timestamp = parts.length > 2 ? Instant.parse(parts[2]) : Instant.now();
        var record =
            MemoryRecord.create(
                "git:" + sha,
                scope,
                MemoryType.SEMANTIC,
                subject,
                Map.of("authority", "PIPELINE", "source", "git-log", "sha", sha),
                timestamp);
        memory.remember(
            com.integrallis.memory.api.security.Principal.user("git", scope.tenantId()), record);
        ids.add(record.id());
      }
    } catch (IOException e) {
      throw new IllegalStateException("failed reading git log output: " + e.getMessage(), e);
    }
    return ids;
  }

  private GitLogSeeder() {}
}
