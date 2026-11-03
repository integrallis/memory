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
package com.integrallis.memory.core.projection;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Repository mode (#18): a projection rooted inside a code repository, where a coding agent can
 * {@code grep}, read and edit its memory as files, and every edit still goes through admission
 * ({@link ProjectionWriteBack}).
 *
 * <p>{@link #init} prepares a repository: the projection directory, the {@code .gitignore} line
 * that keeps a render's temporary files out of commits, and an instruction block in {@code
 * AGENTS.md} that points the agent at the directory. The block is generated from the projection's
 * own rules by {@link #agentInstructions}, so it cannot describe a different format from the one
 * the write path enforces; {@code docs/projection-format.md} quotes it and a test holds the two
 * equal. The command that calls this is the CLI's {@code memory init} (#128).
 */
public final class RepositoryMode {

  /** The projection directory's default name, relative to the repository root. */
  public static final String DEFAULT_DIR = ".memory";

  /** The markers around the generated block in {@code AGENTS.md}; text outside them is kept. */
  public static final String BEGIN =
      "<!-- memory:begin (generated; edit outside these markers) -->";

  public static final String END = "<!-- memory:end -->";

  private static final String AGENTS = "AGENTS.md";
  private static final String GITIGNORE = ".gitignore";

  /**
   * What {@link #init} did, as paths relative to the repository root.
   *
   * @param created files and directories that did not exist
   * @param updated files that existed and changed
   * @param unchanged files that already held what init would write
   */
  public record InitReport(List<String> created, List<String> updated, List<String> unchanged) {
    public InitReport {
      created = List.copyOf(created);
      updated = List.copyOf(updated);
      unchanged = List.copyOf(unchanged);
    }
  }

  private RepositoryMode() {}

  /**
   * Prepares {@code repo} for repository mode with the projection at {@code dir}. Idempotent: a
   * second run reports everything unchanged. The directory stays empty; the first sync renders into
   * it.
   *
   * @param dir relative to {@code repo}, without {@code ..}
   */
  public static InitReport init(Path repo, String dir) throws IOException {
    Objects.requireNonNull(repo, "repo");
    var relative = requireRelative(dir);
    var created = new ArrayList<String>();
    var updated = new ArrayList<String>();
    var unchanged = new ArrayList<String>();

    var projection = repo.resolve(relative);
    if (Files.isDirectory(projection)) {
      unchanged.add(relative + "/");
    } else {
      Files.createDirectories(projection);
      created.add(relative + "/");
    }

    var ignore = repo.resolve(GITIGNORE);
    var line = gitignoreLine(relative);
    if (!Files.exists(ignore)) {
      Files.writeString(ignore, line + "\n", StandardCharsets.UTF_8);
      created.add(GITIGNORE);
    } else {
      var text = Files.readString(ignore, StandardCharsets.UTF_8);
      if (text.lines().anyMatch(line::equals)) {
        unchanged.add(GITIGNORE);
      } else {
        Files.writeString(
            ignore,
            text + (text.isEmpty() || text.endsWith("\n") ? "" : "\n") + line + "\n",
            StandardCharsets.UTF_8);
        updated.add(GITIGNORE);
      }
    }

    var agents = repo.resolve(AGENTS);
    var block = BEGIN + "\n" + agentInstructions(relative) + END + "\n";
    if (!Files.exists(agents)) {
      Files.writeString(agents, block, StandardCharsets.UTF_8);
      created.add(AGENTS);
    } else {
      var text = Files.readString(agents, StandardCharsets.UTF_8);
      var next = withBlock(text, block);
      if (next.equals(text)) {
        unchanged.add(AGENTS);
      } else {
        Files.writeString(agents, next, StandardCharsets.UTF_8);
        updated.add(AGENTS);
      }
    }
    return new InitReport(created, updated, unchanged);
  }

  /** The {@code .gitignore} line: a render's temporary files; everything else is committed. */
  public static String gitignoreLine(String dir) {
    return requireRelative(dir) + "/**/.*.md.tmp";
  }

  /**
   * The instructions an agent reads, generated from the projection's rules: the file names {@link
   * Projection} writes, the file-name rule a new memory must meet, and what the write path accepts.
   */
  public static String agentInstructions(String dir) {
    var d = requireRelative(dir);
    return "## Memory\n\n"
        + "Long-term memory for this repository lives in `"
        + d
        + "/`, a projection of a memory store. Every\n"
        + "change you make there is admitted by the store, or refused with a reason; nothing you\n"
        + "write bypasses it.\n\n"
        + "- Read `"
        + d
        + "/"
        + Projection.MEMORY_INDEX
        + "` first: one line per current memory. `grep` the directory freely.\n"
        + "- To remember something, create `"
        + d
        + "/<name>.md` whose body is the memory. The name must match\n"
        + "  `"
        + Projection.VERBATIM_NAME_RULE
        + "`. An optional header may give `type:`.\n"
        + "- To change a memory, edit its body (or `memory.metadata`). The old reading is kept under\n"
        + "  `"
        + d
        + "/"
        + Projection.HISTORY
        + "`, never overwritten.\n"
        + "- To retire a memory, delete its file. It is retracted, not destroyed.\n"
        + "- Everything else is the store's: other front-matter keys, `"
        + Projection.MEMORY_INDEX
        + "`, `"
        + Projection.INDEX
        + "`,\n  `"
        + Projection.LOG
        + "` and everything under `"
        + Projection.HISTORY
        + "` are regenerated, and edits to them are refused.\n"
        + "- Changes reach the store when the projection is synced; until then they are only files.\n";
  }

  /** {@code text} with the generated block replaced, or appended when it has none. */
  static String withBlock(String text, String block) {
    var start = text.indexOf(BEGIN);
    var end = start < 0 ? -1 : text.indexOf(END, start);
    if (start >= 0 && end >= 0) {
      var after = end + END.length();
      if (after < text.length() && text.charAt(after) == '\n') {
        after++;
      }
      return text.substring(0, start) + block + text.substring(after);
    }
    var separator =
        text.isEmpty() ? "" : text.endsWith("\n\n") ? "" : text.endsWith("\n") ? "\n" : "\n\n";
    return text + separator + block;
  }

  private static String requireRelative(String dir) {
    Objects.requireNonNull(dir, "dir");
    var normal = dir.replace('\\', '/').replaceAll("/+$", "");
    if (normal.isBlank()
        || normal.startsWith("/")
        || Path.of(normal).isAbsolute()
        || List.of(normal.split("/")).contains("..")) {
      throw new IllegalArgumentException(
          "the projection directory must be relative to the repository, without '..': " + dir);
    }
    return normal;
  }
}
