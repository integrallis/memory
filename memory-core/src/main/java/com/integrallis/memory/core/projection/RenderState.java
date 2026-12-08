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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * What this machine's last render of a projection directory wrote (#623): the record files, in a
 * hidden state file at the directory's root that {@code memory init} adds to {@code .gitignore}.
 *
 * <p>The projection is committed (owner decision 2026-12-06), so the {@code index.md} on disk is
 * not evidence of what was rendered here: a teammate's commit, or a forged line, can list any
 * record, and a sync would read "listed, file missing" as a deletion. The local write path ({@link
 * ProjectionWriteBack.DeletionEvidence#RENDER_STATE}) counts a missing file as deleted only when
 * this file lists it and the {@code index.md} on disk does too: this file survives a git checkout,
 * reset or pull (it is ignored) while the committed files and index change under it. A directory
 * with no state file (a fresh clone, or one rendered before #623) counts no deletion until its
 * first local render writes one.
 *
 * <p>The file names the projection directory it was written for, by its absolute real path. A state
 * file whose recorded directory is not the one being synced (copied, committed from another
 * checkout, or the directory moved) is ignored and counts no deletion, as a missing one does.
 *
 * <p>Hidden, so the scans ignore it like any other hidden entry; written as every render file is,
 * through a fresh temporary file moved over it, never through a link; read without following one.
 */
public final class RenderState {

  /** The state file's name at the projection root: hidden, and marked as the store's. */
  public static final String FILE = ".~memory-rendered";

  private static final String HEADER =
      "# Record files this machine's last render of the projection wrote (#623). Local state:"
          + " git-ignored, never committed.\n";

  /** The line naming the directory the state was written for: this prefix, then its real path. */
  private static final String DIRECTORY = "directory: ";

  /** A listed record in {@code index.md} or {@code history/index.md}, as the renderer writes it. */
  private static final Pattern LISTED = Pattern.compile("^- \\[[^\\]]+\\]\\(([^)\\s/]+\\.md)\\)");

  private static final Set<String> NAVIGATION =
      Set.of(
          Projection.INDEX,
          Projection.MEMORY_INDEX,
          Projection.LOG,
          Projection.HISTORY + Projection.INDEX,
          Projection.HISTORY + Projection.CLOSED);

  private RenderState() {}

  /**
   * The record files the state file lists, or empty when {@code dir} holds none, it is not a
   * regular file, or it was written for another directory (its recorded real path is not {@code
   * dir}'s): then nothing was rendered here, and no missing file is a deletion.
   */
  public static Optional<Set<String>> read(Path dir) throws IOException {
    var text = Projection.readRegular(dir.resolve(FILE));
    if (text == null) {
      return Optional.empty();
    }
    var here = dir.toRealPath().toString();
    String recorded = null;
    var out = new TreeSet<String>();
    for (var line : text.split("\n", -1)) {
      if (line.startsWith(DIRECTORY)) {
        recorded = line.substring(DIRECTORY.length());
      } else if (!line.isBlank() && !line.startsWith("#")) {
        out.add(line.strip());
      }
    }
    if (!here.equals(recorded)) {
      return Optional.empty();
    }
    return Optional.of(java.util.Collections.unmodifiableSet(out));
  }

  /**
   * Records what a render of {@code tree} into {@code dir} left there: each record file of the tree
   * that is now a regular file in {@code dir}, or that {@code seen} says was there when the sync
   * read the directory (a file removed while the sync ran stays a deletion for the next sync to
   * read).
   *
   * @param tree the paths the render produced, navigation files included (they are left out)
   * @param seen relative path to text as the sync read it, or null for a plain render
   */
  public static void record(Path dir, Collection<String> tree, Map<String, String> seen)
      throws IOException {
    var files = new TreeSet<String>();
    for (var path : recordFiles(tree)) {
      if (Files.isRegularFile(dir.resolve(path), LinkOption.NOFOLLOW_LINKS)
          || (seen != null && seen.containsKey(path))) {
        files.add(path);
      }
    }
    var text = new StringBuilder(HEADER);
    text.append(DIRECTORY).append(dir.toRealPath()).append('\n');
    files.forEach(file -> text.append(file).append('\n'));
    Projection.replace(dir.resolve(FILE), FILE, text.toString().getBytes(StandardCharsets.UTF_8));
  }

  /** The record files among {@code paths}: everything but the navigation files. */
  public static Set<String> recordFiles(Collection<String> paths) {
    var out = new TreeSet<String>();
    for (var path : paths) {
      if (!NAVIGATION.contains(path)) {
        out.add(path);
      }
    }
    return out;
  }

  /**
   * The record files {@code index.md} and {@code history/index.md} list, among {@code files}
   * (relative path to text): the evidence the REST route reads ({@link
   * ProjectionWriteBack.DeletionEvidence#INDEX}), where the directory is a temporary copy of the
   * caller's.
   */
  public static Set<String> listed(Map<String, String> files) {
    var out = new java.util.HashSet<String>();
    for (var prefix : java.util.List.of("", Projection.HISTORY)) {
      var index = files.get(prefix + Projection.INDEX);
      if (index == null) {
        continue;
      }
      for (var line : index.split("\n", -1)) {
        var matcher = LISTED.matcher(line);
        if (matcher.find()) {
          out.add(prefix + matcher.group(1));
        }
      }
    }
    return out;
  }

  /**
   * The projection files {@code files} with every index line naming a record file outside {@code
   * rendered} removed: what a remote {@code memory sync} sends, so the server, which reads the
   * index as its evidence, counts as deleted only what this machine's last render wrote. Every
   * other file, and every other line, is sent unchanged.
   *
   * @param rendered the local state ({@link #read}), or empty when there is none: then no line
   *     naming a record file is sent, and no deletion is counted
   */
  public static java.util.SortedMap<String, String> restrictIndexes(
      java.util.SortedMap<String, String> files, Optional<Set<String>> rendered) {
    var out = new java.util.TreeMap<>(files);
    var allowed = rendered.orElse(Set.of());
    for (var prefix : java.util.List.of("", Projection.HISTORY)) {
      var key = prefix + Projection.INDEX;
      var index = out.get(key);
      if (index == null) {
        continue;
      }
      var kept = new StringBuilder();
      var parts = index.split("\n", -1);
      for (var i = 0; i < parts.length; i++) {
        var matcher = LISTED.matcher(parts[i]);
        if (matcher.find() && !allowed.contains(prefix + matcher.group(1))) {
          continue;
        }
        kept.append(parts[i]);
        if (i < parts.length - 1) {
          kept.append('\n');
        }
      }
      out.put(key, kept.toString());
    }
    return out;
  }
}
