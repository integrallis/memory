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
 * <p>{@link #init} prepares a repository: the projection directory, the {@code .gitignore} lines
 * that keep a render's temporary files and this machine's render state ({@link RenderState}) out of
 * commits, and an instruction block in {@code AGENTS.md} that points the agent at the directory.
 * The block is generated from the projection's own rules by {@link #agentInstructions}, so it
 * cannot describe a different format from the one the write path enforces; {@code
 * docs/projection-format.md} quotes it and a test holds the two equal. The command that calls this
 * is the CLI's {@code memory init} (#128).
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
    // Both files are checked before anything is written (review round 3 of #606): either may be
    // committed as a link to a file outside the repository, which init must never write through.
    var existing = new java.util.HashMap<String, String>();
    for (var name : List.of(GITIGNORE, AGENTS)) {
      var text = plainFileText(repo, name);
      if (text != null) {
        existing.put(name, text);
      }
    }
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
    var ignoreText = existing.get(GITIGNORE);
    var missing = new StringBuilder();
    for (var line : gitignoreLines(relative)) {
      if (ignoreText == null || ignoreText.lines().noneMatch(line::equals)) {
        missing.append(line).append('\n');
      }
    }
    if (ignoreText == null) {
      write(ignore, GITIGNORE, missing.toString());
      created.add(GITIGNORE);
    } else if (missing.isEmpty()) {
      unchanged.add(GITIGNORE);
    } else {
      write(
          ignore,
          GITIGNORE,
          ignoreText + (ignoreText.isEmpty() || ignoreText.endsWith("\n") ? "" : "\n") + missing);
      updated.add(GITIGNORE);
    }

    var agents = repo.resolve(AGENTS);
    var block = BEGIN + "\n" + agentInstructions(relative) + END + "\n";
    var agentsText = existing.get(AGENTS);
    if (agentsText == null) {
      write(agents, AGENTS, block);
      created.add(AGENTS);
    } else {
      var next = withBlock(agentsText, block);
      if (next.equals(agentsText)) {
        unchanged.add(AGENTS);
      } else {
        write(agents, AGENTS, next);
        updated.add(AGENTS);
      }
    }
    return new InitReport(created, updated, unchanged);
  }

  /**
   * The text of the regular file {@code name} at the repository's root, read without following a
   * link; null when there is none.
   *
   * @throws IllegalStateException naming the file when it is a symbolic link, a hard link, anything
   *     but a regular file, or resolves outside the repository
   */
  private static String plainFileText(Path repo, String name) throws IOException {
    var file = repo.resolve(name);
    if (!Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    String problem = null;
    if (Files.isSymbolicLink(file)) {
      problem = "a symbolic link";
    } else if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      problem = "not a regular file";
    } else if (Projection.linkCount(file) > 1) {
      problem = "a hard link, sharing its contents with another file";
    } else if (!repo.toRealPath().equals(file.toRealPath().getParent())) {
      problem = "outside the repository";
    }
    var text = problem == null ? Projection.readRegular(file) : null;
    if (problem == null && text == null) {
      problem = "changed while it was read";
    }
    if (problem != null) {
      throw new IllegalStateException(
          repo.resolve(name)
              + " is "
              + problem
              + "; memory init never writes through one. Replace it with a regular file.");
    }
    return text;
  }

  /** Writes {@code text} as a temporary file moved over {@code file}, keeping its mode. */
  private static void write(Path file, String name, String text) throws IOException {
    Projection.replace(file, name, text.getBytes(StandardCharsets.UTF_8));
  }

  /** The {@code .gitignore} line for a render's temporary files. */
  public static String gitignoreLine(String dir) {
    return requireRelative(dir) + "/**/.*.~memory-*.tmp";
  }

  /**
   * The {@code .gitignore} line for this machine's render state (#623, {@link RenderState#FILE}):
   * what the local write path counts deletions against, so it must never arrive in a commit.
   */
  public static String renderStateGitignoreLine(String dir) {
    return requireRelative(dir) + "/" + RenderState.FILE;
  }

  /**
   * Every {@code .gitignore} line {@link #init} writes: a render's temporary files and the local
   * render state; everything else in the projection is committed.
   */
  public static List<String> gitignoreLines(String dir) {
    return List.of(gitignoreLine(dir), renderStateGitignoreLine(dir));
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
