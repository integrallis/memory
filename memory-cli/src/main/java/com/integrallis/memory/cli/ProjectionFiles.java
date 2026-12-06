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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * A projection directory on this machine, as {@code memory sync} reads and writes it in remote mode
 * (#15), held to the rules the embedded write path holds it to ({@code Projection.scan}): the files
 * a projection holds are the {@code .md} files at its root and under {@code history/}; hidden
 * entries (a name starting with {@code .}, such as {@code .DS_Store} or a swap file) are ignored;
 * anything else refuses a sync. A symbolic link is never read, written through or followed (review
 * of #606): a sync with one is refused naming it, and a write lands only inside the directory.
 */
final class ProjectionFiles {

  private ProjectionFiles() {}

  /**
   * What the directory holds, read without following a link.
   *
   * @param files the projection's files, relative path to text
   * @param links symbolic links, relative paths
   * @param strays entries a projection does not write, relative paths
   */
  private record Listing(
      SortedMap<String, String> files, List<String> links, List<String> strays) {}

  private static Listing list(Path dir) {
    var files = new TreeMap<String, String>();
    var links = new ArrayList<String>();
    var strays = new ArrayList<String>();
    if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
      return new Listing(files, links, strays);
    }
    try {
      var real = dir.toRealPath();
      if (!Files.isDirectory(real)) {
        throw new CliException(ExitCode.CONFLICT, dir + " is not a directory");
      }
      Files.walkFileTree(
          real,
          new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
              if (path.equals(real)) {
                return FileVisitResult.CONTINUE;
              }
              var rel = rel(real, path);
              if (name(rel).startsWith(".")) {
                return FileVisitResult.SKIP_SUBTREE;
              }
              if (!rel.equals("history")) {
                strays.add(rel);
                return FileVisitResult.SKIP_SUBTREE;
              }
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes)
                throws IOException {
              var rel = rel(real, path);
              var name = name(rel);
              if (name.startsWith(".")) {
                return FileVisitResult.CONTINUE;
              }
              if (attributes.isSymbolicLink()) {
                links.add(rel);
              } else if (!attributes.isRegularFile() || !inFormat(rel)) {
                strays.add(rel);
              } else {
                files.put(rel, Files.readString(path, StandardCharsets.UTF_8));
              }
              return FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the projection at " + dir, e);
    }
    return new Listing(files, links, strays);
  }

  /**
   * The projection's files, relative path to text; empty when {@code dir} does not exist.
   *
   * @throws CliException conflict when {@code dir} holds a symbolic link, or a file or directory a
   *     projection does not write
   */
  static SortedMap<String, String> read(Path dir) {
    var listing = list(dir);
    if (!listing.links().isEmpty()) {
      throw new CliException(
          ExitCode.CONFLICT,
          dir
              + " holds a symbolic link, which a projection never reads or follows: "
              + String.join(", ", listing.links()));
    }
    if (!listing.strays().isEmpty()) {
      throw new CliException(
          ExitCode.CONFLICT,
          dir + " holds what a projection does not write: " + String.join(", ", listing.strays()));
    }
    return listing.files();
  }

  /**
   * Makes {@code dir} hold the server's answer {@code files}, file by file, where nothing changed
   * locally since {@code sent} was read: a file is written, or a projection file the answer does
   * not hold removed, only while it still holds what was sent (absent if nothing was). A file
   * edited, added or removed during the request is left for the next sync. Nothing is written
   * through or onto a symbolic link, and nothing lands outside {@code dir}.
   *
   * @throws CliException conflict when {@code history} is a symbolic link or resolves elsewhere
   */
  static void mirror(Path dir, SortedMap<String, String> files, SortedMap<String, String> sent) {
    try {
      Files.createDirectories(dir);
      var real = dir.toRealPath();
      var history = real.resolve("history");
      if (Files.isSymbolicLink(history)) {
        throw new CliException(
            ExitCode.CONFLICT,
            dir + "/history is a symbolic link; a projection never writes through one");
      }
      Files.createDirectories(history);
      if (!history.toRealPath().equals(history)) {
        throw new CliException(ExitCode.CONFLICT, dir + "/history resolves outside the projection");
      }
      var local = list(dir).files();
      for (var stale : local.keySet()) {
        if (!files.containsKey(stale) && local.get(stale).equals(sent.get(stale))) {
          Files.delete(real.resolve(stale));
        }
      }
      for (var file : files.entrySet()) {
        var key = file.getKey();
        if (!inFormat(key)) {
          throw new CliException(
              ExitCode.ERROR, "the server answered a path outside the projection: " + key);
        }
        var target = real.resolve(key);
        if (Files.isSymbolicLink(target)) {
          continue;
        }
        var now =
            Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                ? Files.readString(target, StandardCharsets.UTF_8)
                : null;
        if (!Objects.equals(now, sent.get(key))) {
          // Changed (or created, or removed) while the request was in flight: the next sync's.
          continue;
        }
        if (file.getValue().equals(now)) {
          continue;
        }
        Files.writeString(target, file.getValue(), StandardCharsets.UTF_8);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the projection at " + dir, e);
    }
  }

  /**
   * A digest of the directory, the state a watcher compares (#26): the projection's files with
   * their text, and the names of links and stray entries, so adding or removing either is a change
   * too. Never refuses: a stray file makes the next sync fail and be reported, it does not stop the
   * watcher. Hidden entries are not part of it.
   */
  static String state(Path dir) {
    var listing = list(dir);
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var file : listing.files().entrySet()) {
        update(digest, "f " + file.getKey());
        update(digest, file.getValue());
      }
      for (var link : listing.links()) {
        update(digest, "l " + link);
      }
      for (var stray : listing.strays()) {
        update(digest, "s " + stray);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required of every JVM", e);
    }
  }

  private static void update(MessageDigest digest, String text) {
    digest.update(text.getBytes(StandardCharsets.UTF_8));
    digest.update((byte) 0);
  }

  /** A root {@code .md} file, or one directly under {@code history/}, not hidden. */
  private static boolean inFormat(String rel) {
    var parts = rel.split("/", -1);
    var name = parts[parts.length - 1];
    var placed = parts.length == 1 || (parts.length == 2 && parts[0].equals("history"));
    return placed
        && name.endsWith(".md")
        && !name.startsWith(".")
        && !name.equals(".md")
        && !List.of(parts).contains("..");
  }

  private static String rel(Path root, Path path) {
    return root.relativize(path).toString().replace('\\', '/');
  }

  private static String name(String rel) {
    return rel.substring(rel.lastIndexOf('/') + 1);
  }
}
