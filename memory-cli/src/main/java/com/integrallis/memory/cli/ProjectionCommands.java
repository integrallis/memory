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

import com.integrallis.memory.core.projection.RepositoryMode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * The projection's write surface on the command line: {@code memory init} prepares a repository for
 * in-repository memory (#18), and {@code memory sync} turns edits to the projection's files into
 * admissions (#15), once or, with {@code --watch}, whenever the files change (#26).
 */
final class ProjectionCommands {

  private ProjectionCommands() {}

  /** {@code memory sync [DIR] [--watch]}: the projection directory synced with the scope. */
  @Command(
      name = "sync",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Sync the projection directory DIR (default .memory) with your memory: every change made"
            + " to its files since the last sync becomes an admission with the authority FILE_EDIT"
            + " and the file's path as its writer, then DIR is rendered again. An edited body"
            + " supersedes the memory (the old reading moves to history/); a new file at the root"
            + " is a new memory; a deleted file retires its memory as RETRACTED, when this"
            + " machine's last sync wrote it (recorded in DIR/.~memory-rendered, which memory init"
            + " git-ignores; a repository prepared before this needs memory init run again) and the"
            + " index.md on disk lists it, so a file git removed on checkout or pull is not a"
            + " deletion. A fresh clone counts no deletion until its first sync. A file the store"
            + " refuses is reported with the reason and kept as you left it, except an edit or"
            + " deletion of a pinned or more trusted memory, whose file is restored. A directory"
            + " not yet rendered is rendered.",
        "With --watch it keeps running, syncing again whenever a file changes (compared every"
            + " --interval milliseconds), and prints one document per sync that changed something."
            + " Against a server, the server must enable memory.server.projection.write-back"
            + " (exit 4 otherwise), and refuses a sync that would retract more than 10 memories"
            + " (exit 4) unless --allow-mass-retract is given."
      })
  static final class Sync extends SubCommand {

    @Parameters(
        index = "0",
        arity = "0..1",
        paramLabel = "DIR",
        description = "The projection directory (default .memory).")
    Path dir;

    @Option(names = "--watch", description = "Keep running, and sync whenever a file changes.")
    boolean watch;

    @Option(
        names = "--allow-mass-retract",
        description =
            "Against a server: let a sync retract more than 10 memories, which the server"
                + " otherwise refuses (exit 4). Has no effect on an embedded store, where a"
                + " deletion counts only if this machine's last sync wrote the file.")
    boolean allowMassRetract;

    @Option(
        names = "--interval",
        paramLabel = "MILLIS",
        defaultValue = "1000",
        description = "With --watch: how often the files are compared, in ms (default 1000).")
    long interval;

    @Override
    CliDocument execute(Invocation invocation) {
      if (interval < 1) {
        throw CliException.usage("--interval must be at least 1 millisecond, not " + interval);
      }
      var target =
          (dir == null ? Path.of(RepositoryMode.DEFAULT_DIR) : dir).toAbsolutePath().normalize();
      var first = once(invocation, target, allowMassRetract);
      if (!watch) {
        return document(target, first);
      }
      // The state is taken as soon as the sync returns, before anything is printed, so an edit
      // made once the document is out is always seen as a change.
      var last = ProjectionFiles.state(target);
      invocation.write(document(target, first));
      var syncs = 1;
      while (!Thread.currentThread().isInterrupted()) {
        try {
          Thread.sleep(interval);
        } catch (InterruptedException stopped) {
          Thread.currentThread().interrupt();
          break;
        }
        String now;
        try {
          now = ProjectionFiles.state(target);
        } catch (java.io.UncheckedIOException | CliException unreadable) {
          // The directory itself cannot be read just now (review round 2): reported, not fatal.
          CliDocument.writeError(
              ExitCode.ERROR,
              String.valueOf(unreadable.getMessage()),
              invocation.outputFormat(),
              invocation.env().err());
          continue;
        }
        if (now.equals(last)) {
          continue;
        }
        syncs++;
        Map<String, Object> result;
        try {
          result = once(invocation, target, allowMassRetract);
        } catch (java.io.UncheckedIOException ioFailure) {
          // An I/O error during the sync (a file that cannot be read, one removed mid-read) fails
          // this sync, not the watcher (review round 2 of #606).
          last = now;
          CliDocument.writeError(
              ExitCode.ERROR,
              ioFailure.getMessage()
                  + (ioFailure.getCause() == null ? "" : ": " + ioFailure.getCause().getMessage()),
              invocation.outputFormat(),
              invocation.env().err());
          continue;
        } catch (CliException failed) {
          // A stray file or a refusal fails this sync, not the watcher (review of #606): it is
          // reported, and the next change to the directory is synced again.
          last = now;
          CliDocument.writeError(
              failed.exitCode(),
              failed.getMessage(),
              invocation.outputFormat(),
              invocation.env().err());
          continue;
        }
        last = ProjectionFiles.state(target);
        if (!changes(result).isEmpty()) {
          invocation.write(document(target, result));
        }
      }
      var fields = new LinkedHashMap<String, Object>();
      fields.put("directory", target.toString());
      fields.put("syncs", syncs);
      return CliDocument.of(
          "sync-stopped", fields, "stopped watching " + target + " after " + syncs + " syncs\n");
    }

    /**
     * One sync, through a backend opened for it alone: a watcher holds no store lock between syncs,
     * so other commands run on the store meanwhile.
     */
    private static Map<String, Object> once(
        Invocation invocation, Path target, boolean allowMassRetract) {
      try (var backend = Backend.open(invocation)) {
        return backend.syncProjection(target, allowMassRetract);
      }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> changes(Map<String, Object> result) {
      return result.get("changes") instanceof List<?> list
          ? (List<Map<String, Object>>) list
          : List.of();
    }

    private static CliDocument document(Path target, Map<String, Object> result) {
      var changes = changes(result);
      var counts = new TreeMap<String, Integer>();
      changes.forEach(change -> counts.merge(String.valueOf(change.get("kind")), 1, Integer::sum));
      var fields = new LinkedHashMap<String, Object>();
      fields.put("directory", target.toString());
      fields.put("counts", counts);
      fields.put("changes", changes);
      var text = new StringBuilder();
      text.append("synced ").append(target).append(": ");
      text.append(changes.isEmpty() ? "no changes" : counts.toString()).append('\n');
      for (var change : changes) {
        text.append(change.get("kind"))
            .append("  ")
            .append(change.get("path"))
            .append("  ")
            .append(change.get("detail"))
            .append('\n');
      }
      return CliDocument.of("synced", fields, text.toString());
    }
  }

  /** {@code memory init}: a repository prepared for in-repository memory (#18). */
  @Command(
      name = "init",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Prepare a repository for in-repository memory: create the projection directory (default"
            + " .memory), add the .gitignore lines that keep a render's temporary files and this"
            + " machine's render state (.~memory-rendered, what sync counts deletions against)"
            + " out of commits, and write the AGENTS.md block that tells a coding agent where its memory"
            + " lives and how edits to it are admitted. The block is generated from the"
            + " projection's own rules and replaced, never duplicated, on a second run; text outside"
            + " its markers is kept.",
        "Touches only files in the repository; run `memory sync DIR` to render the memory into"
            + " the directory."
      })
  static final class Init extends SubCommand {

    @Option(
        names = "--repo",
        paramLabel = "DIR",
        description = "The repository's root (default: the current directory).")
    Path repo;

    @Option(
        names = "--dir",
        paramLabel = "PATH",
        defaultValue = RepositoryMode.DEFAULT_DIR,
        description = "The projection directory, relative to the repository (default .memory).")
    String dir;

    @Override
    CliDocument execute(Invocation invocation) {
      var root = (repo == null ? Path.of("") : repo).toAbsolutePath().normalize();
      RepositoryMode.InitReport report;
      try {
        report = RepositoryMode.init(root, dir);
      } catch (IllegalArgumentException invalid) {
        throw CliException.usage(invalid.getMessage());
      } catch (IllegalStateException linked) {
        // AGENTS.md or .gitignore is a link (review round 3 of #606): nothing was written.
        throw new CliException(ExitCode.CONFLICT, linked.getMessage(), linked);
      } catch (IOException e) {
        throw new UncheckedIOException("cannot prepare " + root, e);
      }
      var projection = dir.replace('\\', '/').replaceAll("/+$", "");
      var fields = new LinkedHashMap<String, Object>();
      fields.put("repository", root.toString());
      fields.put("directory", projection);
      fields.put("created", report.created());
      fields.put("updated", report.updated());
      fields.put("unchanged", report.unchanged());
      fields.put("gitignore", RepositoryMode.gitignoreLine(projection));
      fields.put("gitignoreRenderState", RepositoryMode.renderStateGitignoreLine(projection));
      var text = new StringBuilder();
      text.append("prepared ").append(root).append(" for in-repository memory in ");
      text.append(projection).append("/\n");
      report.created().forEach(path -> text.append("created    ").append(path).append('\n'));
      report.updated().forEach(path -> text.append("updated    ").append(path).append('\n'));
      report.unchanged().forEach(path -> text.append("unchanged  ").append(path).append('\n'));
      text.append("next: memory sync ").append(projection).append('\n');
      return CliDocument.of("initialized", fields, text.toString());
    }
  }
}
